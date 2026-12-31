package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.util.concurrent.{ CompletableFuture, ConcurrentLinkedQueue, ExecutionException, TimeUnit, TimeoutException }

import com.sun.jna.platform.win32.{ Kernel32, User32 }
import com.sun.jna.platform.win32.WinDef.{ LPARAM, WPARAM }
import com.sun.jna.platform.win32.WinUser.MSG

// The thread of the low-level hooks: the main thread (as in W10Wheel 0.6 and before, with AWT and
// Swing). It installs the hooks and runs the Win32 message loop in which Windows calls them, and
// that of the message window (Windows.createMessageWindow: RawInput, the timers of the double
// trigger's wait and of the inertial scroll, the close by the Restart Manager, the resume and the unlock: SessionEvents).
//
// The settings and the state of the event handlers are changed on this thread only (post, call):
// the hook procedures read and change them without locks, as they did when the menu ran on the
// same thread (SWT). The UI (the tray icon and the settings dialog) runs on the Swing thread: it
// reads the settings (volatile), and changes them through call. Nothing on this thread waits for
// the Swing thread while the loop runs (the hooks would wait, and time out): it uses invokeLater.
object HookThread {
    private val logger = Logger.getLogger()
    private val u32 = User32.INSTANCE

    // WM_APP + 1: the tasks posted (post)
    private val WM_TASK = 0x8000 + 1
    private val PM_NOREMOVE = 0

    private val tasks = new ConcurrentLinkedQueue[Runnable]()

    // running is set and the tasks are queued under it: a task queued while running is run, before
    // the loop or after it (the last ones at its end, see run)
    private val lock = new Object

    @volatile private var thread: Thread = null
    @volatile private var threadId = 0
    // Until the end of the loop: the tasks are queued for this thread (also before run: they are run
    // after init)
    @volatile private var running = true
    // In the loop (after init): the hooks may be called, nothing must wait for the Swing thread
    @volatile private var looping = false

    def isCurrent: Boolean = Thread.currentThread eq thread
    def isLooping: Boolean = looping

    // Tells the loop that tasks are queued. PostThreadMessage fails while the queue of the thread is
    // full (e.g. it is busy and takes no message): the tasks then wait for the next wake (see call).
    private def wake(): Unit = {
        val id = threadId
        if (id != 0 && u32.PostThreadMessage(id, WM_TASK, new WPARAM(0), new LPARAM(0)) == 0)
            logger.debug(s"HookThread: wake not posted: ${Windows.getLastErrorMessage}")
    }

    // Queued if this thread runs the tasks (false after the loop)
    private def enqueue(task: Runnable): Boolean = {
        val queued = lock.synchronized {
            if (running) tasks.add(task)
            running
        }
        if (queued)
            wake()
        queued
    }

    // While call waits, the wake is posted again this often until the task has run: one lost (see
    // wake) would leave it waiting until another task came. The wait is not canceled: a change half
    // made would not be undone.
    private val WAKE_AGAIN_MS = 100L

    // Runs task on this thread, after the hook procedure or the message being handled (in the order
    // posted). Dropped after the loop (W10Wheel is exiting).
    def post(task: () => Unit): Unit = {
        if (!enqueue(() => task()))
            logger.debug("HookThread.post: dropped (the loop has ended)")
    }

    // For the tests: no thread runs the tasks (ForTests.callAtOnce)
    @volatile private var callsAtOnce = false

    // Runs f on this thread and returns its result (its exception thrown again). At once on this
    // thread, and after the loop and atEnd (on the calling thread: e.g. at exit, the Swing thread
    // storing a number being typed, while the main thread waits for it).
    def call[T](f: => T): T = {
        if (isCurrent)
            f
        else if (callsAtOnce)
            ForTests.runHere(f)
        else {
            val res = new CompletableFuture[T]()
            val queued = enqueue(() => {
                try {
                    res.complete(f)
                }
                catch {
                    case e: Throwable => res.completeExceptionally(e)
                }
            })

            if (!queued)
                f
            else {
                // A loop, not a recursion in the catch (not a tail call: a frame each time)
                def await(): T = {
                    var result: Option[T] = None
                    while (result.isEmpty) {
                        try {
                            result = Some(res.get(WAKE_AGAIN_MS, TimeUnit.MILLISECONDS))
                        }
                        catch {
                            case _: TimeoutException => wake()
                        }
                    }
                    result.get
                }

                try {
                    await()
                }
                catch {
                    case e: ExecutionException => throw e.getCause
                }
            }
        }
    }

    private def runTasks(): Unit = {
        var t = tasks.poll()
        while (t != null) {
            try {
                t.run()
            }
            catch {
                case e: Exception => logger.warn(s"HookThread task: $e")
            }
            t = tasks.poll()
        }
    }

    // Runs init (e.g. installs the hooks), then the message loop until quit, then atEnd (e.g. removes
    // the hooks), on this thread while the tasks are still queued for it: a task queued meanwhile
    // (e.g. a change of the settings dialog, see call) waits, and runs after atEnd, not beside it. On
    // the main thread.
    def run(init: () => Unit, atEnd: () => Unit): Unit = {
        thread = Thread.currentThread
        val msg = new MSG
        // The message queue of the thread is made before its ID is published: PostThreadMessage fails
        // for a thread without one
        u32.PeekMessage(msg, null, 0, 0, PM_NOREMOVE)
        threadId = Kernel32.INSTANCE.GetCurrentThreadId()
        try {
            init()
            looping = true
            runTasks()

            while (u32.GetMessage(msg, null, 0, 0) > 0) {
                if (msg.hWnd == null && msg.message == WM_TASK)
                    runTasks()
                else {
                    u32.TranslateMessage(msg)
                    u32.DispatchMessage(msg)
                }
            }
        }
        finally {
            try {
                atEnd()
            }
            catch {
                case e: Exception => logger.warn(s"HookThread atEnd: $e")
            }
            lock.synchronized {
                running = false
            }
            threadId = 0
            // Those queued meanwhile (none can be queued from now on: see call). Still looping: the
            // Swing thread may wait for one of them (call), so a dialog it shows (e.g. the keyboard
            // hook not installed) must not wait for the Swing thread (see Dialog.onUI)
            runTasks()
            looping = false
        }
    }

    // Ends the message loop (run returns)
    def quit(): Unit =
        post(() => u32.PostQuitMessage(0))

    private[hooktest] object ForTests {
        // f with the calling thread as this one, not run by the tests: what it calls is run at once
        def asCurrent[T](f: => T): T = {
            val before = thread
            thread = Thread.currentThread
            try f finally thread = before
        }

        // f with the Swing thread as this one: what it calls during f (the settings dialog, a switch
        // of the profile) is run at once
        def asSwing[T](f: => T): T = {
            val before = thread
            javax.swing.SwingUtilities.invokeAndWait(() => thread = Thread.currentThread)
            try f finally thread = before
        }

        // What is called (call) is run at once on the calling thread from now on
        def callAtOnce(): Unit = callsAtOnce = true

        // Run after each call from another thread (not one made during a call): when this thread could
        // handle an input
        @volatile var afterCall: () => Unit = () => ()
        private val depth = ThreadLocal.withInitial[Int](() => 0)

        private[HookThread] def runHere[T](f: => T): T = {
            depth.set(depth.get + 1)
            val res = try f finally depth.set(depth.get - 1)
            if (depth.get == 0) afterCall()
            res
        }

        // The tasks posted run on the calling thread, or dropped
        def runPosted(): Unit = runTasks()
        def dropPosted(): Unit = tasks.clear()
    }
}
