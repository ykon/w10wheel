package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.platform.win32.{ BaseTSD, Kernel32, User32, WinBase, WinNT, WinUser }
import com.sun.jna.platform.win32.WinNT.HANDLE
import com.sun.jna.platform.win32.WinDef.{ HWND, LPARAM, LRESULT, WPARAM }
import com.sun.jna.platform.win32.WinUser.{ WNDCLASSEX, WindowProc }

import win32ex.User32Ex

// The commands (--sendExit, --sendPause, --sendReloadProp, --sendInitState) are sent by another
// instance of W10Wheel, started with the command, to the one running, as window messages (no hook
// is needed to receive them). The protocol is shared by W10Wheel.NET, W10Wheel (Java) and
// W10Wheel.rs, so that the command of any of them reaches any of them running: keep it the same in
// all three.
//
// Protocol (version 1):
// - The window: a message-only window (its parent HWND_MESSAGE) of the class "W10Wheel.Command",
//   the same in all three. Made by the running instance once it is ready (its hooks and tray icon
//   made, before its message loop), not if it is exiting already, and destroyed at its exit.
//   From the exit asked (Exit, a command, the Restart Manager...) until it is destroyed, the
//   commands are refused (they would not run), but EXIT (taken: it is exiting).
// - The sender finds every such window with FindWindowEx(HWND_MESSAGE, after, "W10Wheel.Command",
//   NULL), after = the window found before (NULL first): FindWindow does not find message-only
//   windows. Only those of its own session (desktop). It finds them all first, then sends the
//   command to each (e.g. two implementations running at once): a window destroyed by the command
//   (EXIT) would end the search from it.
// - The message: RegisterWindowMessage("W10Wheel.Command"), the same number in all the processes
//   of the session. Not a WM_APP number (those are each program's own), and a window of another
//   program with the same class name does not take it for a command (it returns 0).
// - wParam: the command, as the values of the commands of before (sent as a wheel event to the
//   mouse hook, W10Wheel 2.12 and before):
//     EXIT        0x0FC8C5BC
//     PAUSE       0x0FC8C5BD (off), 0x1FC8C5BD (on: 0x10000000 set; any of the top 4 bits read)
//   The others are read as they are: no bit of the top 4 set.
//     RELOAD_PROP 0x0FC8C5BE
//     INIT_STATE  0x0FC8C5BF
//   lParam: 0 (reserved: a message with another lParam, or another wParam, is refused).
// - Sent with SendMessageTimeout (SMTO_ABORTIFHUNG | SMTO_ERRORONEXIT, 5000 ms). The receiver
//   returns 1 if it has taken the command, else 0. It does not run it while answering: it runs it
//   later on its own thread, the commands in the order they are received. The sender exits with 0
//   if a window has taken it, else 1 (also if none is running: nothing is shown).
// - EXIT: the sender waits for the processes that have taken it to end (5000 ms at most each,
//   opened with SYNCHRONIZE before it is sent), so that W10Wheel can be started again right after
//   (its lock released). 1000 ms if one could not be opened. The exit code stays 0 (taken) if one
//   has not ended in time: it may still hold its lock then.
// - The receiver allows the message from the processes of a lower integrity
//   (ChangeWindowMessageFilterEx, MSGFLT_ALLOW): a command started as a user reaches W10Wheel
//   running as administrator (UIPI would drop it).
object W10Message {
    private val logger = Logger.getLogger()
    private val u32 = User32.INSTANCE
    private val u32ex = User32Ex.INSTANCE
    private val k32 = Kernel32.INSTANCE

    private val W10_MESSAGE_BASE = 264816059 & 0x0FFFFFFF
    val W10_MESSAGE_EXIT = W10_MESSAGE_BASE + 1
    val W10_MESSAGE_PAUSE = W10_MESSAGE_BASE + 2
    val W10_MESSAGE_RELOAD_PROP = W10_MESSAGE_BASE + 3
    val W10_MESSAGE_INIT_STATE = W10_MESSAGE_BASE + 4

    private val CLASS_NAME = "W10Wheel.Command"
    private val MESSAGE_NAME = "W10Wheel.Command"

    // (HWND)-3, sign-extended: not WinUser.HWND_MESSAGE of jna-platform (Pointer.createConstant(-3)
    // of an int, 0xFFFFFFFD on 64-bit: no window, ERROR_INVALID_WINDOW_HANDLE)
    private[hooktest] val HWND_MESSAGE = new HWND(Pointer.createConstant(-3L))
    private val MSGFLT_ALLOW = 1
    private val SEND_TIMEOUT_MS = 5000
    private val EXIT_WAIT_MS = 5000
    private val EXIT_WAIT_UNOPENED_MS = 1000L

    // The number of the message (RegisterWindowMessage), registered once: 0 if it could not be. Its
    // error read at once, with it (the last error of a later call would be another's).
    private lazy val registered: (Int, String) = {
        val id = u32.RegisterWindowMessage(MESSAGE_NAME)
        (id, if (id == 0) s"RegisterWindowMessage: ${Windows.getLastErrorMessage}" else "")
    }
    private def messageId: Int = registered._1

    private def setBoolBit(msg: Int, b: Boolean): Int =
        msg | (if (b) 0x10000000 else 0x00000000)

    private def getBoolBit(msg: Int): Boolean =
        (msg & 0xF0000000) != 0

    private def getFlag(msg: Int): Int =
        msg & 0x0FFFFFFF

    // Every window of the commands (see the protocol), all found before any is sent to: a window
    // destroyed by the command (--sendExit) would end the search from it (FindWindowEx finds nothing
    // after a window that does not exist)
    private def findWindows(): List[HWND] = {
        @annotation.tailrec
        def loop(after: HWND, found: List[HWND]): List[HWND] = {
            val hwnd = u32.FindWindowEx(HWND_MESSAGE, after, CLASS_NAME, null)
            if (hwnd == null) found.reverse else loop(hwnd, hwnd :: found)
        }
        loop(null, Nil)
    }

    // Whether the window has taken the command
    private def sendTo(hwnd: HWND, id: Int, msg: Int): Boolean = {
        val result = new BaseTSD.ULONG_PTRByReference()
        val sent = u32ex.SendMessageTimeoutW(hwnd, id, new WPARAM(msg.toLong & 0xFFFFFFFFL), new LPARAM(0),
                                             WinUser.SMTO_ABORTIFHUNG | WinUser.SMTO_ERRORONEXIT, SEND_TIMEOUT_MS, result)
        val res = result.getValue.longValue
        val ok = sent.longValue != 0
        logger.debug(s"SendMessageTimeout: $ok, $res")
        ok && res == 1
    }

    // The process of a window, to wait for it (EXIT): None if it could not be opened
    private def openProcessOf(hwnd: HWND): Option[HANDLE] = {
        val pid = new IntByReference()
        if (u32.GetWindowThreadProcessId(hwnd, pid) == 0)
            None
        else
            Option(k32.OpenProcess(WinNT.SYNCHRONIZE, false, pid.getValue))
    }

    // To each W10Wheel running (see the protocol above): true if one has taken it. waitExit (EXIT):
    // then waits for the processes that have taken it to end.
    private def sendMessage(msg: Int, waitExit: Boolean): Boolean = {
        val id = messageId
        if (id == 0) {
            logger.warn(registered._2)
            false
        }
        else {
            // Whether it has taken it, and its process (opened before: not another one given its
            // ID after it has ended). Sent to each, also after one has taken it.
            val results = findWindows().map(hwnd => {
                val proc = if (waitExit) openProcessOf(hwnd) else None
                (sendTo(hwnd, id, msg), proc)
            })
            for ((taken, proc) <- results; h <- proc) {
                if (taken && k32.WaitForSingleObject(h, EXIT_WAIT_MS) != WinBase.WAIT_OBJECT_0)
                    logger.warn("W10Message: not ended in time")
                k32.CloseHandle(h)
            }
            if (waitExit && results.exists { case (taken, proc) => taken && proc.isEmpty })
                Thread.sleep(EXIT_WAIT_UNOPENED_MS)
            results.exists(_._1)
        }
    }

    def sendExit(): Boolean = {
        logger.debug("send W10_MESSAGE_EXIT")
        sendMessage(W10_MESSAGE_EXIT, true)
    }

    private def recvExit(): Unit = {
        logger.debug("recv W10_MESSAGE_EXIT")
        Context.exitAction()
    }

    def sendPause(b: Boolean): Boolean = {
        logger.debug("send W10_MESSAGE_PAUSE")
        val msg = setBoolBit(W10_MESSAGE_PAUSE, b)
        sendMessage(msg, false)
    }

    private def recvPause(b: Boolean): Unit = {
        logger.debug("recv W10_MESSAGE_PAUSE")
        Context.setPaused(b)
    }

    def sendReloadProp: Boolean = {
        logger.debug("send W10_MESSAGE_RELOAD_PROP")
        sendMessage(W10_MESSAGE_RELOAD_PROP, false)
    }

    private def recvReloadProp: Unit = {
        logger.debug("recv W10_MESSAGE_RELOAD_PROP")
        Context.reloadProperties
    }

    def sendInitState: Boolean = {
        logger.debug("send W10_MESSAGE_INIT_STATE")
        sendMessage(W10_MESSAGE_INIT_STATE, false)
    }

    private def recvInitState: Unit = {
        logger.debug("recv W10_MESSAGE_INIT_STATE")
        Context.initState
    }

    enum Command {
        case Exit
        case Pause(on: Boolean)
        case ReloadProp
        case InitState
    }

    // The command of a message (wParam, lParam, see the protocol), None if it is not one. wParam is
    // read as unsigned: above 32 bits it is none.
    private[hooktest] def decode(wParam: Long, lParam: Long): Option[Command] = {
        if (lParam != 0 || (wParam >>> 32) != 0)
            None
        else {
            val msg = wParam.toInt
            if (msg == W10_MESSAGE_EXIT) Some(Command.Exit)
            else if (getFlag(msg) == W10_MESSAGE_PAUSE) Some(Command.Pause(getBoolBit(msg)))
            else if (msg == W10_MESSAGE_RELOAD_PROP) Some(Command.ReloadProp)
            else if (msg == W10_MESSAGE_INIT_STATE) Some(Command.InitState)
            else None
        }
    }

    private def run(command: Command): Unit = command match {
        case Command.Exit => recvExit()
        case Command.Pause(b) => recvPause(b)
        case Command.ReloadProp => recvReloadProp
        case Command.InitState => recvInitState
    }

    // Run after the message has been answered, on the hook thread (HookThread.post), in the order
    // received: the sender waits for the answer. A load reads the file and installs the keyboard
    // hook again (an error shown if it fails). After the message loop has ended (W10Wheel is
    // exiting), the command is dropped. An exception is logged, not thrown out of the task.
    private def later(f: () => Unit): Unit = {
        HookThread.post(() => {
            try {
                f()
            }
            catch {
                case e: Exception => logger.warn(s"command: $e")
            }
        })
    }

    // On the hook thread (the window is made there). An exception must not leave it (a callback of
    // Windows): the message is refused then.
    private def procMessage(wParam: WPARAM, lParam: LPARAM): LRESULT = {
        try {
            decode(wParam.longValue, lParam.longValue) match {
                // Exiting (see the protocol): the loop ends, a command posted to it would not run.
                // EXIT is taken, with nothing more to do.
                case Some(command) if Context.isExitRequested =>
                    if (command == Command.Exit)
                        new LRESULT(1)
                    else {
                        logger.debug(s"W10Message: refused (exiting): ${wParam.longValue}")
                        new LRESULT(0)
                    }
                case Some(command) =>
                    later(() => run(command))
                    new LRESULT(1)
                case None =>
                    logger.debug(s"W10Message: refused: ${wParam.longValue}, ${lParam.longValue}")
                    new LRESULT(0)
            }
        }
        catch {
            case e: Exception =>
                logger.warn(s"W10Message: $e")
                new LRESULT(0)
        }
    }

    // Kept for the life of the process: Windows calls it
    private val windowProc = new WindowProc {
        override def callback(hwnd: HWND, uMsg: Int, wParam: WPARAM, lParam: LPARAM): LRESULT = {
            if (uMsg != 0 && uMsg == messageId)
                procMessage(wParam, lParam)
            else
                u32.DefWindowProc(hwnd, uMsg, wParam, lParam)
        }
    }

    @volatile private var window: HWND = null

    // Makes the window of the commands (see the protocol), on the hook thread (its messages are
    // dispatched by the loop of that thread), once W10Wheel is ready (W10Wheel.init). None if made,
    // else the error (W10Wheel runs without the commands then).
    def createWindow(): Option[String] = {
        if (messageId == 0)
            Some(registered._2)
        else {
            val wx = new WNDCLASSEX
            wx.lpszClassName = CLASS_NAME
            wx.lpfnWndProc = windowProc

            if (u32.RegisterClassEx(wx).intValue() == 0)
                Some(s"RegisterClassEx: ${Windows.getLastErrorMessage}")
            else {
                val hwnd = u32.CreateWindowEx(0, CLASS_NAME, null, 0, 0, 0, 0, 0, HWND_MESSAGE, null, null, null)
                if (hwnd == null)
                    Some(s"CreateWindowEx: ${Windows.getLastErrorMessage}")
                else {
                    // Not fatal: only the commands from the processes of a lower integrity are dropped
                    if (!u32ex.ChangeWindowMessageFilterEx(hwnd, messageId, MSGFLT_ALLOW, null))
                        logger.warn(s"ChangeWindowMessageFilterEx: ${Windows.getLastErrorMessage}")
                    window = hwnd
                    None
                }
            }
        }
    }

    // First at the exit (the message loop has ended), on the hook thread: no command is taken while
    // W10Wheel exits
    def destroyWindow(): Unit = {
        val hwnd = window
        if (hwnd != null) {
            u32.DestroyWindow(hwnd)
            window = null
        }
    }
}
