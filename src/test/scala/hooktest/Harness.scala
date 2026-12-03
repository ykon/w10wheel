package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The handlers called as the hooks call them (Hook.procMouse, procKeyboard), with the calls to
// Windows replaced (Host): no input is sent, no cursor changed. The state of the handlers is in
// objects, one of each: the tests run one at a time (build.sbt), each from a reset (Harness.reset).
// As W10Wheel.NET's W10Wheel.Tests.

import java.io.File
import java.nio.file.{ Files, Path }
import java.util.concurrent.{ ConcurrentHashMap, ConcurrentLinkedQueue, CountDownLatch, TimeUnit }

import scala.collection.mutable.ListBuffer

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.BaseTSD.ULONG_PTR
import com.sun.jna.platform.win32.WinDef.{ HWND, LRESULT, WPARAM }
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.platform.win32.WinUser.{ INPUT, WM_KEYDOWN, WM_KEYUP }
import com.sun.jna.platform.win32.WinUser.{ KBDLLHOOKSTRUCT => KHookInfo }
import com.sun.jna.platform.win32.WinUser.{ MSLLHOOKSTRUCT => HookInfo }

import win32ex.User32Ex._

object Harness {
    enum Decision {
        case Pass, Suppress
    }
    import Decision._

    // What the fake Host returns for a passed event (CallNextHookEx): the handlers suppress with 1
    private val PASSED = 0x5A5AL
    private def decisionOf(res: LRESULT): Decision = res.longValue match {
        case PASSED => Pass
        case 1L => Suppress
        case n => throw new IllegalStateException(s"unexpected hook result: $n")
    }

    // The fake state of the desktop
    private val keysDown = ConcurrentHashMap.newKeySet[Int]()
    @volatile private var cursor = (500, 400)
    private val excludedPoints = ConcurrentHashMap.newKeySet[(Int, Int)]()
    @volatile var rawInputFails = false
    private val sent = new ConcurrentLinkedQueue[INPUT]()

    // The inputs SendInput fails to send (setFailSendInput)
    @volatile private var failSendInput: INPUT => Boolean = _ => false

    // The sender held (holdSender): SendInput waits, as when it is slow or busy
    @volatile private var senderGate = new CountDownLatch(0)
    // Counted down when the sender comes to the gate (SendInput called): an input is being sent
    @volatile private var senderAtGate = new CountDownLatch(0)

    // What the application gets, in its order: the physical events passed (their message and
    // mouseData) and the inputs sent (they pass the hook after, injected)
    private val appLog = new ConcurrentLinkedQueue[Either[(Int, Int), INPUT]]()

    val EXCLUDED_PROGRAM = """C:\Games\game.exe"""
    private val OTHER_PROGRAM = """C:\Apps\app.exe"""
    private val EXCLUDED_WINDOW = 2
    private val OTHER_WINDOW = 1

    // The apps (Apps): a UWP app, its frame (of ApplicationFrameHost.exe, the top-level window)
    // with its CoreWindow in it (of the app's process), and a packaged program (its path in
    // WindowsApps, changed at its updates). A window's process is its handle.
    val UWP_APP = "Microsoft.WindowsCalculator_8wekyb3d8bbwe!App"
    val PACKAGED_APP = "Microsoft.WindowsNotepad_8wekyb3d8bbwe!App"
    private val FRAME_HOST = """C:\Windows\System32\ApplicationFrameHost.exe"""
    private val APP_FRAME = 3
    private val PACKAGED_WINDOW = 4
    private val APP_CORE = 5
    private val pointWindows = new ConcurrentHashMap[(Int, Int), Integer]()

    // The windows of H-Scroll Compatibility, of HSCROLL_PROGRAM: a file list (as that of Explorer)
    // with a horizontal ScrollBar control in a window in it (LIST_SINK), and a vertical one; a tree
    // view with its own horizontal scroll bar (WS_HSCROLL); a window with neither
    val HSCROLL_PROGRAM = """C:\Windows\explorer.exe"""
    val LIST_VIEW = 6
    val LIST_SINK = 7
    val LIST_HBAR = 8
    private val LIST_VSINK = 9
    private val LIST_VBAR = 10
    val TREE_VIEW = 11
    private val NO_BAR_VIEW = 12
    // A window (PANES) with a content area (CONTENT, over x 0 to 300) and its horizontal ScrollBar
    // under it (CONTENT_HBAR: 0, 300 to 300, 320) side by side
    val PANES = 13
    val CONTENT = 14
    val CONTENT_HBAR = 15
    // Two panes one above the other in a window (STACK), each with its horizontal ScrollBar under
    // it: UPPER (y 400 to 500) and UPPER_HBAR, LOWER (520 to 620) and LOWER_HBAR (found first). And
    // in another (STACK_NO_UPPER_BAR), the upper pane (TOP: 700 to 800) has none, the lower one
    // (BOTTOM: 800 to 900) has BOTTOM_HBAR.
    val STACK = 16
    val UPPER = 17
    val UPPER_HBAR = 18
    val LOWER = 19
    val LOWER_HBAR = 20
    val STACK_NO_UPPER_BAR = 21
    val TOP = 22
    val BOTTOM = 23
    val BOTTOM_HBAR = 24
    // And one (STACK_THIN) like that, the lower pane lower than its scroll bar: TOP_OF_THIN (1000
    // to 1100, no bar), THIN (1100 to 1114), THIN_HBAR (1114 to 1131)
    val STACK_THIN = 25
    val TOP_OF_THIN = 26
    val THIN = 27
    val THIN_HBAR = 28
    // And one (DIVIDED) with a line of 1 pixel between a pane and its scroll bar: DIVIDED_PANE
    // (1200 to 1300), DIVIDER (1300 to 1301), DIVIDED_HBAR (1301 to 1318)
    val DIVIDED = 29
    val DIVIDED_PANE = 30
    val DIVIDER = 31
    val DIVIDED_HBAR = 32
    // A window (GRIP_VIEW) with a size grip (GRIP: a ScrollBar of SBS_SIZEGRIP), no horizontal
    // scroll bar
    val GRIP_VIEW = 33
    val GRIP = 34
    // A ScrollBar with no parent (ORPHAN_BAR: e.g. a top-level one, or one just destroyed)
    val ORPHAN_BAR = 35
    // A pane (FOLDED_PANE: 1400 to 1500) and a ScrollBar folded to no height under it
    // (FOLDED_HBAR) in a window (FOLDED)
    val FOLDED = 36
    val FOLDED_PANE = 37
    val FOLDED_HBAR = 38
    // A window (ZEROS_VIEW) with two ScrollBars: one of no height (ZERO_BAR, found first), and
    // LIVE_BAR
    val ZEROS_VIEW = 39
    val ZERO_BAR = 40
    val LIVE_BAR = 41
    // A window (SPLIT) that draws left and right panes itself (x 0 to 150, 150 to 300), each with
    // its horizontal ScrollBar under it in the window (LEFT_HBAR, found first, and RIGHT_HBAR)
    val SPLIT = 42
    val LEFT_HBAR = 43
    val RIGHT_HBAR = 44
    // A window of another program (not HSCROLL_PROGRAM) with its own horizontal scroll bar
    val OTHER_TREE = 45
    // A window (SINKS) whose upper and lower panes (y 1500 to 1600, 1620 to 1720) have each their
    // horizontal ScrollBar under them in a child window of their own: UPPER_SINK_HBAR (1600 to 1620)
    // in UPPER_SINK, LOWER_SINK_HBAR (1720 to 1740) in LOWER_SINK (found first)
    val SINKS = 46
    val UPPER_SINK = 47
    val LOWER_SINK = 48
    val UPPER_SINK_HBAR = 49
    val LOWER_SINK_HBAR = 50
    // A window (TOP_BAR_VIEW) with one horizontal ScrollBar at its top (TOP_HBAR: 1800 to 1820)
    val TOP_BAR_VIEW = 51
    val TOP_HBAR = 52
    // A window (MIXED) whose upper pane (1900 to 2000) has its ScrollBar in it (MIXED_UPPER_HBAR: 2000
    // to 2020), and its lower pane (2020 to 2120) in a child window (MIXED_SINK: MIXED_LOWER_HBAR,
    // 2120 to 2140)
    val MIXED = 53
    val MIXED_UPPER_HBAR = 54
    val MIXED_SINK = 55
    val MIXED_LOWER_HBAR = 56
    // A window (ROWS) that draws three rows itself, the two upper ones with their ScrollBars under
    // them (ROW1_HBAR: 2300 to 2320, ROW2_HBAR: 2420 to 2440), the lowest one (2440 to 2540) none
    val ROWS = 57
    val ROW1_HBAR = 58
    val ROW2_HBAR = 59
    // A window (UPPER_ONLY: its client area from 2600) that draws an upper pane (2600 to 2700) with
    // its ScrollBar under it (UPPER_ONLY_HBAR: 2700 to 2720) and a lower pane (2720 to 2820) with none
    val UPPER_ONLY = 60
    val UPPER_ONLY_HBAR = 61
    // The same, with the ScrollBar of the upper pane (WRAPPED_HBAR: 3000 to 3020) in a thin child
    // window around it (BAR_WRAPPER: its client area from 3000) of the window (WRAPPED_PANES: its
    // client area from 2900)
    val WRAPPED_PANES = 62
    val BAR_WRAPPER = 63
    val WRAPPED_HBAR = 64
    // A window (BAR_CUT_OFF: its client area from 3200) with its ScrollBar above its client area
    // (CUT_OFF_HBAR: 3100 to 3120, e.g. scrolled out of it), not under the cursor
    val BAR_CUT_OFF = 65
    val CUT_OFF_HBAR = 66
    private val hScrollWindows = (LIST_VIEW to RIGHT_HBAR).toSet ++ (SINKS to CUT_OFF_HBAR)
    private val scrollBars =
        Set(LIST_HBAR, LIST_VBAR, CONTENT_HBAR, UPPER_HBAR, LOWER_HBAR, BOTTOM_HBAR, THIN_HBAR, DIVIDED_HBAR, GRIP,
            ORPHAN_BAR, FOLDED_HBAR, ZERO_BAR, LIVE_BAR, LEFT_HBAR, RIGHT_HBAR, UPPER_SINK_HBAR, LOWER_SINK_HBAR,
            TOP_HBAR, MIXED_UPPER_HBAR, MIXED_LOWER_HBAR, ROW1_HBAR, ROW2_HBAR, UPPER_ONLY_HBAR, WRAPPED_HBAR, CUT_OFF_HBAR)
    // The tops of the client areas (TOP_BAR_VIEW: its bar at its top)
    private val clientTops: Map[Int, Int] = Map(TOP_BAR_VIEW -> 1800, UPPER_ONLY -> 2600, WRAPPED_PANES -> 2900, BAR_WRAPPER -> 3000,
        BAR_CUT_OFF -> 3200)
    private val windowStyles: Map[Int, Long] =
        Map(LIST_VBAR -> SBS_VERT.toLong, TREE_VIEW -> WinUser.WS_HSCROLL.toLong, GRIP -> SBS_SIZEGRIP.toLong,
            OTHER_TREE -> WinUser.WS_HSCROLL.toLong)
    // In the order of the children of a window (FindWindowEx)
    private val windowParents: Seq[(Int, Int)] = Seq(
        LIST_SINK -> LIST_VIEW, LIST_HBAR -> LIST_SINK, LIST_VSINK -> LIST_VIEW, LIST_VBAR -> LIST_VSINK,
        CONTENT -> PANES, CONTENT_HBAR -> PANES,
        LOWER_HBAR -> STACK, UPPER -> STACK, UPPER_HBAR -> STACK, LOWER -> STACK,
        BOTTOM_HBAR -> STACK_NO_UPPER_BAR, TOP -> STACK_NO_UPPER_BAR, BOTTOM -> STACK_NO_UPPER_BAR,
        THIN_HBAR -> STACK_THIN, TOP_OF_THIN -> STACK_THIN, THIN -> STACK_THIN,
        DIVIDED_HBAR -> DIVIDED, DIVIDER -> DIVIDED, DIVIDED_PANE -> DIVIDED,
        GRIP -> GRIP_VIEW, FOLDED_PANE -> FOLDED, FOLDED_HBAR -> FOLDED,
        ZERO_BAR -> ZEROS_VIEW, LIVE_BAR -> ZEROS_VIEW,
        LEFT_HBAR -> SPLIT, RIGHT_HBAR -> SPLIT,
        LOWER_SINK -> SINKS, UPPER_SINK -> SINKS, UPPER_SINK_HBAR -> UPPER_SINK, LOWER_SINK_HBAR -> LOWER_SINK,
        TOP_HBAR -> TOP_BAR_VIEW,
        MIXED_UPPER_HBAR -> MIXED, MIXED_SINK -> MIXED, MIXED_LOWER_HBAR -> MIXED_SINK,
        ROW1_HBAR -> ROWS, ROW2_HBAR -> ROWS,
        UPPER_ONLY_HBAR -> UPPER_ONLY,
        BAR_WRAPPER -> WRAPPED_PANES, WRAPPED_HBAR -> BAR_WRAPPER,
        CUT_OFF_HBAR -> BAR_CUT_OFF)
    private val parentOf = windowParents.toMap
    private val windowRects: Map[Int, (Int, Int, Int, Int)] = Map(
        CONTENT -> (0, 100, 300, 300), CONTENT_HBAR -> (0, 300, 300, 320),
        UPPER -> (0, 400, 300, 500), UPPER_HBAR -> (0, 500, 300, 520),
        LOWER -> (0, 520, 300, 620), LOWER_HBAR -> (0, 620, 300, 640),
        TOP -> (0, 700, 300, 800), BOTTOM -> (0, 800, 300, 900), BOTTOM_HBAR -> (0, 900, 300, 920),
        TOP_OF_THIN -> (0, 1000, 300, 1100), THIN -> (0, 1100, 300, 1114), THIN_HBAR -> (0, 1114, 300, 1131),
        DIVIDED_PANE -> (0, 1200, 300, 1300), DIVIDER -> (0, 1300, 300, 1301), DIVIDED_HBAR -> (0, 1301, 300, 1318),
        FOLDED_PANE -> (0, 1400, 300, 1500), FOLDED_HBAR -> (0, 1500, 300, 1500),
        LIST_HBAR -> (0, 180, 300, 200), ORPHAN_BAR -> (0, 90, 300, 110),
        ZERO_BAR -> (0, 200, 300, 200), LIVE_BAR -> (0, 180, 300, 200),
        LEFT_HBAR -> (0, 300, 150, 320), RIGHT_HBAR -> (150, 300, 300, 320),
        UPPER_SINK_HBAR -> (0, 1600, 300, 1620), LOWER_SINK_HBAR -> (0, 1720, 300, 1740),
        TOP_HBAR -> (0, 1800, 300, 1820),
        MIXED_UPPER_HBAR -> (0, 2000, 300, 2020), MIXED_LOWER_HBAR -> (0, 2120, 300, 2140),
        ROW1_HBAR -> (0, 2300, 300, 2320), ROW2_HBAR -> (0, 2420, 300, 2440),
        UPPER_ONLY_HBAR -> (0, 2700, 300, 2720),
        BAR_WRAPPER -> (0, 3000, 300, 3020), WRAPPED_HBAR -> (0, 3000, 300, 3020),
        CUT_OFF_HBAR -> (0, 3100, 300, 3120))

    // The messages posted (WM_HSCROLL): the window, the request and the scroll bar (0: none)
    private val posted = new ConcurrentLinkedQueue[(Int, Int, Int)]()
    // The messages that can still be posted (then posting fails, e.g. a queue full): all by default
    @volatile var postsLeft = Int.MaxValue
    @volatile var wheelScrollChars = 3

    // The AUMIDs looked up (of a process or a frame), and the paths of the processes, since the
    // last reset
    val appIdLookups = new java.util.concurrent.atomic.AtomicInteger
    val pathLookups = new java.util.concurrent.atomic.AtomicInteger

    private def handleOf(hWnd: HWND): Int = Pointer.nativeValue(hWnd.getPointer).toInt
    private def windowOf(handle: Int): HWND = new HWND(new Pointer(handle))

    // The system cursors set (SetSystemCursor) and restored (SPI_SETCURSORS)
    val cursorSets = new java.util.concurrent.atomic.AtomicInteger
    val cursorRestores = new java.util.concurrent.atomic.AtomicInteger

    // The timer of the LR trigger's wait running (what its tick calls): ticked by waitTimesOut
    @volatile private var waitTimer: Option[() => Unit] = None
    // The timer cannot be started (setWaitTimerFails): as without the message window
    @volatile private var waitTimerFails = false

    private def installHost(): Unit = {
        Host.startWaitTimer = (_, tick) => {
            if (!waitTimerFails) waitTimer = Some(tick)
            !waitTimerFails
        }
        Host.stopWaitTimer = () => waitTimer = None
        Host.sendInput = input => {
            senderAtGate.countDown()
            senderGate.await()
            if (failSendInput(input))
                false
            else {
                sent.add(input)
                appLog.add(scala.util.Right(input))
                true
            }
        }
        Host.getAsyncKeyState = vk => if (keysDown.contains(vk)) 0x8000.toShort else 0.toShort
        Host.setSystemCursor = (_, _) => cursorSets.incrementAndGet()
        Host.restoreSystemCursors = () => {
            cursorRestores.incrementAndGet()
            true
        }
        // RIDEV_REMOVE (unregister) always succeeds
        Host.registerRawInputDevices = rid => !rawInputFails || rid(0).dwFlags == RIDEV_REMOVE
        Host.callNextMouseHook = (_, _, wParam, info) => {
            if ((info.flags & 1) == 0) appLog.add(scala.util.Left((wParam.intValue, info.mouseData)))
            new LRESULT(PASSED)
        }
        Host.callNextKeyboardHook = (_, _, _, _) => new LRESULT(PASSED)
        Host.getCursorPos = pt => {
            pt.x = cursor._1
            pt.y = cursor._2
            true
        }
        Host.windowFromPoint = pt => {
            val found = windowOf(Option(pointWindows.get((pt.x, pt.y))).map(_.intValue).getOrElse(
                if (excludedPoints.contains((pt.x, pt.y))) EXCLUDED_WINDOW else OTHER_WINDOW))
            // Another window there from now on (replaceAfterLookup)
            Option(replacedAfterLookup.remove((pt.x, pt.y))).foreach(h => pointWindows.put((pt.x, pt.y), h))
            found
        }
        Host.rootWindow = hWnd => {
            @scala.annotation.tailrec
            def root(w: Int): Int = parentOf.get(w) match {
                case Some(p) => root(p)
                case None => w
            }
            val h = handleOf(hWnd)
            if (h == APP_CORE) windowOf(APP_FRAME) else windowOf(root(h))
        }
        Host.processIdOfWindow = hWnd => handleOf(hWnd)
        Host.fullPathOfProcess = pid => {
            pathLookups.incrementAndGet()
            Some(pid match {
                case EXCLUDED_WINDOW => EXCLUDED_PROGRAM
                case APP_FRAME => FRAME_HOST
                case PACKAGED_WINDOW =>
                    """C:\Program Files\WindowsApps\Microsoft.WindowsNotepad_11.2609.11.0_x64__8wekyb3d8bbwe\Notepad\Notepad.exe"""
                case APP_CORE =>
                    """C:\Program Files\WindowsApps\Microsoft.WindowsCalculator_11.2607.0.0_x64__8wekyb3d8bbwe\CalculatorApp.exe"""
                case h if hScrollWindows.contains(h) => HSCROLL_PROGRAM
                case _ => OTHER_PROGRAM
            })
        }
        Host.appIdOfProcess = pid => {
            appIdLookups.incrementAndGet()
            pid match {
                case APP_CORE => Some(UWP_APP)
                case PACKAGED_WINDOW => Some(PACKAGED_APP)
                case _ => None
            }
        }
        Host.appIdOfFrame = hWnd => {
            appIdLookups.incrementAndGet()
            if (handleOf(hWnd) == APP_FRAME) Some(UWP_APP) else None
        }
        // As administrator: remapping works (setAdmin)
        Host.isAdmin = () => true
        Host.windowStyle = hWnd => windowStyles.getOrElse(handleOf(hWnd), 0L)
        Host.isWindowVisible = _ => true
        Host.className = hWnd => if (scrollBars.contains(handleOf(hWnd))) "ScrollBar" else ""
        Host.windowRect = hWnd => windowRects.get(handleOf(hWnd))
        Host.clientTop = hWnd => clientTops.get(handleOf(hWnd))
        Host.parentWindow = hWnd => parentOf.get(handleOf(hWnd)).map(windowOf).orNull
        Host.childWindows = hWnd => {
            val h = handleOf(hWnd)
            windowParents.collect { case (c, p) if p == h => windowOf(c) }.toList
        }
        Host.postMessage = (hWnd, msg, wParam, lParam) => {
            if (postsLeft <= 0 || msg != WM_HSCROLL)
                false
            else {
                postsLeft -= 1
                posted.add((handleOf(hWnd), wParam, lParam.toInt))
                true
            }
        }
        Host.wheelScrollChars = () => wheelScrollChars
        // No box waiting for a click (e.g. a load of a file a test locks): the message is logged
        Dialog.showErrorMessage = (_, _) => ()
    }

    // The folder of the properties files: one of this run of the tests (in the temp folder), not
    // the user's profile, nor another run's (the tests empty it, StoreSuite). Deleted at the end.
    lazy val USER_DIR: String = {
        val dir = Files.createTempDirectory("W10Wheel.Tests-")
        Runtime.getRuntime.addShutdownHook(new Thread(() => deleteFolder(dir)))
        dir.toString
    }

    private def deleteFolder(dir: Path): Unit = {
        Option(dir.toFile.listFiles()).getOrElse(Array.empty[File]).foreach { f =>
            f.setWritable(true)
            f.delete()
        }
        dir.toFile.delete()
    }

    private lazy val initialized: Unit = {
        // Context first, as the program does: Properties first would initialize Context while it is
        // initialized itself (PROGRAM_NAME), and Context would read its DEFAULT_DEF as null
        Context.PROGRAM_NAME
        Properties.USER_DIR = USER_DIR
        // Before any test changes a setting: the defaults (Reset to defaults) are those of a start
        Context.ForTests.saveDefaults()
        installHost()
        // No hook thread runs the tasks: Apply of the mapping on the test's thread
        Remap.ForTests.applyOnCallingThread()
    }

    def setKeyDown(vk: Int, down: Boolean): Unit =
        if (down) keysDown.add(vk) else keysDown.remove(vk)

    def setCursor(x: Int, y: Int): Unit = cursor = (x, y)

    // A point in the window of an excluded program (EXCLUDED_PROGRAM, excluded by exclude)
    def addExcludedPoint(x: Int, y: Int): Unit = excludedPoints.add((x, y))
    def exclude(): Unit = Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM))

    // A point on the frame of the UWP app (e.g. its title bar), in its CoreWindow, and in the
    // window of the packaged program
    def addAppFramePoint(x: Int, y: Int): Unit = pointWindows.put((x, y), APP_FRAME)
    def addAppCorePoint(x: Int, y: Int): Unit = pointWindows.put((x, y), APP_CORE)
    def addPackagedPoint(x: Int, y: Int): Unit = pointWindows.put((x, y), PACKAGED_WINDOW)

    // A point in a window of H-Scroll Compatibility (e.g. LIST_VIEW, TREE_VIEW), or in one of its
    // program with no scroll bar
    def addHScrollPoint(x: Int, y: Int, hWnd: Int): Unit = pointWindows.put((x, y), hWnd)
    def addNoBarPoint(x: Int, y: Int): Unit = pointWindows.put((x, y), NO_BAR_VIEW)

    // The window at a point replaced by hWnd once it has been looked up (e.g. a popup shown there
    // meanwhile)
    private val replacedAfterLookup = new ConcurrentHashMap[(Int, Int), Integer]()
    def replaceAfterLookup(x: Int, y: Int, hWnd: Int): Unit = replacedAfterLookup.put((x, y), hWnd)

    // The messages posted since the last call: the window, the request and the scroll bar
    def takePosted(): List[(Int, Int, Int)] = {
        val res = ListBuffer.empty[(Int, Int, Int)]
        var m = posted.poll()
        while (m != null) {
            res += m
            m = posted.poll()
        }
        res.toList
    }

    // The inputs sent since the last call, waiting up to timeoutMs for count of them (the sender
    // thread sends them)
    def takeSent(count: Int, timeoutMs: Int): List[INPUT] = {
        val deadline = System.nanoTime + timeoutMs * 1000000L
        while (sent.size < count && System.nanoTime < deadline)
            Thread.sleep(5)
        val res = ListBuffer.empty[INPUT]
        var input = sent.poll()
        while (input != null) {
            res += input
            input = sent.poll()
        }
        res.toList
    }

    // The sender held, then let go: the inputs queued meanwhile are sent after the events handled
    def holdSender(): Unit = {
        senderAtGate = new CountDownLatch(1)
        senderGate = new CountDownLatch(1)
    }
    def releaseSender(): Unit = senderGate.countDown()
    // Waits for the sender held to be sending an input (in SendInput, at the gate): it has taken
    // it from the queue and passed its checks. False if it does not come within a second.
    def senderAtGateHeld(): Boolean = senderAtGate.await(1, TimeUnit.SECONDS)

    // None sent within timeoutMs
    def noneSent(timeoutMs: Int): Boolean = takeSent(Int.MaxValue, timeoutMs).isEmpty

    // The timer of the LR trigger's wait ticks, as WM_TIMER does on the hook thread (between the
    // hook's calls): whether one was running
    def waitTimesOut(): Boolean = waitTimer match {
        case Some(tick) =>
            waitTimer = None
            tick()
            true
        case None => false
    }

    def setWaitTimerFails(b: Boolean): Unit = waitTimerFails = b

    def isScrolling: Boolean = Context.isScrollMode

    def setAdmin(b: Boolean): Unit = Host.isAdmin = () => b
    def setPaused(b: Boolean): Unit = Context.ForTests.setPaused(b)
    def setFailSendInput(f: INPUT => Boolean): Unit = failSendInput = f

    // The settings and the state as at a start (the given mouse trigger, keyboard trigger and
    // locktime), the desktop as the fake one is at first. Waits for the sender to send what an
    // earlier test queued.
    def reset(trigger: String, targetVK: String): Unit = {
        initialized
        releaseSender()
        failSendInput = _ => false
        waitTimerFails = false
        setPaused(false)
        Host.isAdmin = () => true
        // No mapping, as at a start (inputLost then releases what an earlier test held)
        Remap.ForTests.reset()
        Context.inputLost()
        takeSent(Int.MaxValue, 50)
        appLog.clear()
        keysDown.clear()
        excludedPoints.clear()
        pointWindows.clear()
        replacedAfterLookup.clear()
        appIdLookups.set(0)
        pathLookups.set(0)
        cursor = (500, 400)
        rawInputFails = false
        Context.ForTests.setExcludedPrograms(Nil)
        Context.ForTests.setHScrollPrograms(Nil)
        posted.clear()
        postsLeft = Int.MaxValue
        wheelScrollChars = 3
        Context.ForTests.setSendMiddleClick(false)
        Context.ForTests.setDraggedLock(false)
        Context.ForTests.setNumber(DataID.scrollLocktime, 200)
        Context.ForTests.setNumber(DataID.pollTimeout, 200)
        Context.ForTests.setNumber(DataID.horizontalThreshold, 75)
        Context.ForTests.setTrigger(trigger)
        Context.ForTests.setTargetVKCode(targetVK)
        // Nothing kept of the trigger before (changeTrigger), nor of the presses
        Context.inputLost()
    }

    def mouseInfo(x: Int, y: Int, mouseData: Int, flags: Int, time: Int, extra: Long): HookInfo = {
        val info = new HookInfo()
        info.pt.x = x
        info.pt.y = y
        info.mouseData = mouseData
        info.flags = flags
        info.time = time
        info.dwExtraInfo = new ULONG_PTR(extra)
        info
    }

    private def keyInfo(vk: Int, time: Int): KHookInfo = {
        val info = new KHookInfo()
        info.vkCode = vk
        info.time = time
        info
    }

    private def mouse(msg: Int, info: HookInfo): Decision =
        decisionOf(Hook.procMouse(0, new WPARAM(msg), info))

    enum Button {
        case Left, Right, Middle, X1, X2
    }
    import Button._

    private def downMsg(b: Button) = b match {
        case Left => WM_LBUTTONDOWN
        case Right => WM_RBUTTONDOWN
        case Middle => WM_MBUTTONDOWN
        case X1 | X2 => WM_XBUTTONDOWN
    }

    private def upMsg(b: Button) = b match {
        case Left => WM_LBUTTONUP
        case Right => WM_RBUTTONUP
        case Middle => WM_MBUTTONUP
        case X1 | X2 => WM_XBUTTONUP
    }

    private def xData(b: Button) = b match {
        case X1 => XBUTTON1 << 16
        case X2 => XBUTTON2 << 16
        case _ => 0
    }

    // Physical events (not injected) at a point and a time
    def down(b: Button, x: Int, y: Int, time: Int): Decision = mouse(downMsg(b), mouseInfo(x, y, xData(b), 0, time, 0))
    def up(b: Button, x: Int, y: Int, time: Int): Decision = mouse(upMsg(b), mouseInfo(x, y, xData(b), 0, time, 0))
    def move(x: Int, y: Int, time: Int): Decision = mouse(WM_MOUSEMOVE, mouseInfo(x, y, 0, 0, time, 0))
    // A move of other software (injected)
    def moveInjected(x: Int, y: Int, time: Int): Decision = mouse(WM_MOUSEMOVE, mouseInfo(x, y, 0, 1, time, 0))

    // What a sent input is (its button and whether a down), and the input as the hook gets it back
    // (injected, with its dwExtraInfo)
    private val inputEvents = List(
        (MOUSEEVENTF_LEFTDOWN, (Left, true)), (MOUSEEVENTF_LEFTUP, (Left, false)),
        (MOUSEEVENTF_RIGHTDOWN, (Right, true)), (MOUSEEVENTF_RIGHTUP, (Right, false)),
        (MOUSEEVENTF_MIDDLEDOWN, (Middle, true)), (MOUSEEVENTF_MIDDLEUP, (Middle, false)))

    def buttonOfInput(input: INPUT): Option[(Button, Boolean)] = {
        val mi = input.input.mi
        val flags = mi.dwFlags.intValue
        def x = if (mi.mouseData.intValue == XBUTTON1) X1 else X2
        if ((flags & MOUSEEVENTF_XDOWN) != 0) Some((x, true))
        else if ((flags & MOUSEEVENTF_XUP) != 0) Some((x, false))
        else inputEvents.collectFirst { case (flag, e) if (flags & flag) != 0 => e }
    }

    // An injected event of other software (not W10Wheel's), its message and mouseData
    def injected(msg: Int, mouseData: Int): Decision = mouse(msg, mouseInfo(10, 10, mouseData, 1, 100, 0))

    // The sent input coming back to the hook: its decision (the hook may drop it)
    def receive(input: INPUT): Decision = buttonOfInput(input) match {
        case Some((b, isDown)) =>
            val mi = input.input.mi
            // The X button in the high word of mouseData, as the hook gets it; LLMHF_INJECTED
            val info = mouseInfo(mi.dx.intValue, mi.dy.intValue, xData(b), 1, 0, mi.dwExtraInfo.longValue)
            mouse(if (isDown) downMsg(b) else upMsg(b), info)
        case None => throw new IllegalArgumentException("not a button input")
    }

    // The buttons' downs and ups the application has got since the last call, in its order
    def takeAppLog(): List[(Button, Boolean)] = {
        def ofMsg(msg: Int, mouseData: Int): Option[(Button, Boolean)] = {
            def x = if (Mouse.isXButton1(mouseData)) X1 else X2
            msg match {
                case WM_LBUTTONDOWN => Some((Left, true))
                case WM_LBUTTONUP => Some((Left, false))
                case WM_RBUTTONDOWN => Some((Right, true))
                case WM_RBUTTONUP => Some((Right, false))
                case WM_MBUTTONDOWN => Some((Middle, true))
                case WM_MBUTTONUP => Some((Middle, false))
                case WM_XBUTTONDOWN => Some((x, true))
                case WM_XBUTTONUP => Some((x, false))
                case _ => None
            }
        }
        val res = ListBuffer.empty[(Button, Boolean)]
        var e = appLog.poll()
        while (e != null) {
            e match {
                case scala.util.Left((msg, data)) => ofMsg(msg, data).foreach(res += _)
                case scala.util.Right(input) => buttonOfInput(input).foreach(res += _)
            }
            e = appLog.poll()
        }
        res.toList
    }

    def keyDown(vk: Int, time: Int): Decision = decisionOf(Hook.procKeyboard(0, new WPARAM(WM_KEYDOWN), keyInfo(vk, time)))
    def keyUp(vk: Int, time: Int): Decision = decisionOf(Hook.procKeyboard(0, new WPARAM(WM_KEYUP), keyInfo(vk, time)))

    val VK_PAUSE = 0x13
    val VK_LMENU = 0xA4
    val VK_A = 0x41
    val VK_TAB = 0x09
}
