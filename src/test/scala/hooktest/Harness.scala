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

import scala.collection.mutable
import scala.collection.mutable.ListBuffer

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.BaseTSD.ULONG_PTR
import com.sun.jna.platform.win32.WinDef.{ HWND, LPARAM, LRESULT, POINT, WPARAM }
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
    // The cursor position cannot be read (GetCursorPos), until the next reset
    @volatile var cursorFails = false
    private val sent = new ConcurrentLinkedQueue[INPUT]()
    // The keyboard hook cannot be installed, until the next reset; whether it is installed
    @volatile var keyboardHookFails = false
    @volatile var keyboardHooked = false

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
    // A window (PANES) with a content area (CONTENT) and its horizontal ScrollBar beside it
    // (CONTENT_HBAR), not in it
    val PANES = 13
    val CONTENT = 14
    val CONTENT_HBAR = 15
    // A window (SPLIT) with two horizontal ScrollBars (LEFT_HBAR, RIGHT_HBAR: of panes it draws
    // itself)
    val SPLIT = 16
    val LEFT_HBAR = 17
    val RIGHT_HBAR = 18
    // A window (SINKS) with two horizontal ScrollBars in its children (UPPER_SINK_HBAR in
    // UPPER_SINK, LOWER_SINK_HBAR in LOWER_SINK)
    val SINKS = 19
    val UPPER_SINK = 20
    val LOWER_SINK = 21
    val UPPER_SINK_HBAR = 22
    val LOWER_SINK_HBAR = 23
    // A window (DEEP) with a horizontal ScrollBar in the child (DEEP_INNER) of its child
    // (DEEP_OUTER): deeper than its children's children
    val DEEP = 24
    val DEEP_OUTER = 25
    val DEEP_INNER = 26
    val DEEP_HBAR = 27
    // A window (GRIP_VIEW) with a size grip (GRIP: a ScrollBar of SBS_SIZEGRIP), no horizontal
    // scroll bar
    val GRIP_VIEW = 33
    val GRIP = 34
    // A ScrollBar with no parent (ORPHAN_BAR: e.g. a top-level one, or one just destroyed)
    val ORPHAN_BAR = 35
    // A window (ZEROS_VIEW) with two ScrollBars: one of no height (ZERO_BAR, found first), and
    // LIVE_BAR
    val ZEROS_VIEW = 39
    val ZERO_BAR = 40
    val LIVE_BAR = 41
    // A window of another program (not HSCROLL_PROGRAM) with its own horizontal scroll bar
    val OTHER_TREE = 45
    // A window (OUT_VIEW) with a horizontal ScrollBar (OUT_HBAR) in a child (OUT_SINK) out of it
    // (hidden by it, shown still to IsWindowVisible)
    val OUT_VIEW = 46
    val OUT_SINK = 47
    val OUT_HBAR = 48
    // A window (SPAN_VIEW: 2200 to 2300) with a child (SPAN_SINK: 2400 to 2500) out of it, whose
    // horizontal ScrollBar (SPAN_HBAR: 2290 to 2410) overlaps both, not where they overlap (none):
    // hidden
    val SPAN_VIEW = 49
    val SPAN_SINK = 50
    val SPAN_HBAR = 51
    // A window (TITLE_VIEW) with two horizontal ScrollBars: one in its title bar (TITLE_HBAR: out
    // of its client area, hidden), one shown (SHOWN_HBAR)
    val TITLE_VIEW = 52
    val TITLE_HBAR = 53
    val SHOWN_HBAR = 54
    // A window (CLIP_VIEW) out of the client area of its parent (CLIP_TOP) in part, with two
    // horizontal ScrollBars in it: one in that part (CLIP_HIDDEN_HBAR: hidden by CLIP_TOP), one
    // shown (CLIP_SHOWN_HBAR)
    val CLIP_TOP = 55
    val CLIP_VIEW = 56
    val CLIP_SHOWN_HBAR = 57
    val CLIP_HIDDEN_HBAR = 58
    private val hScrollWindows =
        Set(LIST_VIEW, LIST_SINK, LIST_HBAR, LIST_VSINK, LIST_VBAR, TREE_VIEW, NO_BAR_VIEW, PANES, CONTENT, CONTENT_HBAR,
            SPLIT, LEFT_HBAR, RIGHT_HBAR, SINKS, UPPER_SINK, LOWER_SINK, UPPER_SINK_HBAR, LOWER_SINK_HBAR,
            DEEP, DEEP_OUTER, DEEP_INNER, DEEP_HBAR, GRIP_VIEW, GRIP, ORPHAN_BAR, ZEROS_VIEW, ZERO_BAR, LIVE_BAR,
            OUT_VIEW, OUT_SINK, OUT_HBAR, SPAN_VIEW, SPAN_SINK, SPAN_HBAR, TITLE_VIEW, TITLE_HBAR, SHOWN_HBAR,
            CLIP_TOP, CLIP_VIEW, CLIP_SHOWN_HBAR, CLIP_HIDDEN_HBAR)
    private val scrollBars =
        Set(LIST_HBAR, LIST_VBAR, CONTENT_HBAR, LEFT_HBAR, RIGHT_HBAR, UPPER_SINK_HBAR, LOWER_SINK_HBAR, DEEP_HBAR, GRIP,
            ORPHAN_BAR, ZERO_BAR, LIVE_BAR, OUT_HBAR, SPAN_HBAR, TITLE_HBAR, SHOWN_HBAR, CLIP_SHOWN_HBAR,
            CLIP_HIDDEN_HBAR)
    private val windowStyles: Map[Int, Long] =
        Map(LIST_VBAR -> SBS_VERT.toLong, TREE_VIEW -> WinUser.WS_HSCROLL.toLong, GRIP -> SBS_SIZEGRIP.toLong,
            OTHER_TREE -> WinUser.WS_HSCROLL.toLong)
    // In the order of the children of a window (FindWindowEx)
    private val windowParents: Seq[(Int, Int)] = Seq(
        LIST_SINK -> LIST_VIEW, LIST_HBAR -> LIST_SINK, LIST_VSINK -> LIST_VIEW, LIST_VBAR -> LIST_VSINK,
        CONTENT -> PANES, CONTENT_HBAR -> PANES,
        LEFT_HBAR -> SPLIT, RIGHT_HBAR -> SPLIT,
        UPPER_SINK -> SINKS, LOWER_SINK -> SINKS, UPPER_SINK_HBAR -> UPPER_SINK, LOWER_SINK_HBAR -> LOWER_SINK,
        DEEP_OUTER -> DEEP, DEEP_INNER -> DEEP_OUTER, DEEP_HBAR -> DEEP_INNER,
        GRIP -> GRIP_VIEW,
        ZERO_BAR -> ZEROS_VIEW, LIVE_BAR -> ZEROS_VIEW,
        OUT_SINK -> OUT_VIEW, OUT_HBAR -> OUT_SINK,
        SPAN_SINK -> SPAN_VIEW, SPAN_HBAR -> SPAN_SINK,
        TITLE_HBAR -> TITLE_VIEW, SHOWN_HBAR -> TITLE_VIEW,
        CLIP_VIEW -> CLIP_TOP, CLIP_SHOWN_HBAR -> CLIP_VIEW, CLIP_HIDDEN_HBAR -> CLIP_VIEW)
    private val parentOf = windowParents.toMap
    // The rectangles of the windows, (left, top, right, bottom) (a scroll bar of no height: ZERO_BAR;
    // one out of its parent: OUT_HBAR)
    private val windowRects: Map[Int, (Int, Int, Int, Int)] = Map(
        LIST_VIEW -> (0, 0, 300, 200), LIST_SINK -> (0, 180, 300, 200), LIST_HBAR -> (0, 180, 300, 200),
        CONTENT_HBAR -> (0, 300, 300, 320),
        SPLIT -> (0, 100, 300, 320), LEFT_HBAR -> (0, 300, 150, 320), RIGHT_HBAR -> (150, 300, 300, 320),
        SINKS -> (0, 1500, 300, 1740), UPPER_SINK -> (0, 1600, 300, 1620), LOWER_SINK -> (0, 1720, 300, 1740),
        UPPER_SINK_HBAR -> (0, 1600, 300, 1620), LOWER_SINK_HBAR -> (0, 1720, 300, 1740),
        DEEP_HBAR -> (0, 180, 300, 200),
        ORPHAN_BAR -> (0, 90, 300, 110),
        ZEROS_VIEW -> (0, 0, 300, 200), ZERO_BAR -> (0, 200, 300, 200), LIVE_BAR -> (0, 180, 300, 200),
        OUT_VIEW -> (0, 1900, 300, 2100), OUT_SINK -> (0, 1900, 300, 2000), OUT_HBAR -> (0, 2050, 300, 2070),
        SPAN_VIEW -> (0, 2200, 300, 2300), SPAN_SINK -> (0, 2400, 300, 2500), SPAN_HBAR -> (0, 2290, 300, 2410),
        TITLE_VIEW -> (0, 2600, 300, 2800), TITLE_HBAR -> (0, 2605, 300, 2620), SHOWN_HBAR -> (0, 2780, 300, 2800),
        CLIP_TOP -> (0, 3000, 300, 3300), CLIP_VIEW -> (0, 3000, 300, 3200),
        CLIP_SHOWN_HBAR -> (0, 3080, 300, 3095), CLIP_HIDDEN_HBAR -> (0, 3150, 300, 3170))
    // The client areas of the windows (TITLE_VIEW: under its title bar; CLIP_TOP: smaller than
    // CLIP_VIEW), as their rectangles if not given
    private val clientRects: Map[Int, (Int, Int, Int, Int)] =
        Map(TITLE_VIEW -> (0, 2630, 300, 2800), CLIP_TOP -> (0, 3000, 300, 3100))
    // (left, top, right, bottom) as a Rectangle
    private def rectangle(r: (Int, Int, Int, Int)): java.awt.Rectangle =
        new java.awt.Rectangle(r._1, r._2, r._3 - r._1, r._4 - r._2)

    // The messages posted (WM_HSCROLL): the window, the request and the scroll bar (0: none)
    private val posted = new ConcurrentLinkedQueue[(Int, Int, Int)]()
    // The messages that can still be posted (then posting fails, e.g. a queue full): all by default
    @volatile var postsLeft = Int.MaxValue
    @volatile var wheelScrollChars = 3
    // The notches played (Host.playNotches): the count of each call
    private val notchesPlayed = new ConcurrentLinkedQueue[Integer]()
    // The windows destroyed (destroyWindow): no parent from then on (GetAncestor of no window)
    private val destroyedWindows = ConcurrentHashMap.newKeySet[Int]()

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

    // The clock of the inertial scroll (advanceTime), and its timer running (glideTicks)
    private var now = 0.0
    private var glideTimer: Option[() => Unit] = None
    // The timer cannot be started (setGlideTimerFails): as without the message window
    private var glideTimerFails = false
    // The step of the time of the messages (setTickStep)
    private var tickStep = 1.0
    // How fast it goes, to the clock of the inertial scroll (setTickRate)
    private var tickRate = 1.0

    // The mice connected (their hDevice): their path and hardware ID (None: it cannot be read). The
    // inputs of RawInput in the queue (with their time), taken by the hook of a button (Devices) or by
    // the message loop (deliverRaw), known by their number (hRawInput).
    private val mice = mutable.LinkedHashMap.empty[Long, (String, Option[String])]
    private val rawQueue = mutable.Queue.empty[Int]
    private val rawInputs = mutable.Map.empty[Int, (Host.RawMouse, Int)]
    // How many times the queue has been looked in, and the flags of the last registration
    @volatile var rawTaken = 0
    @volatile var rawRegistered = 0
    @volatile var buttonsSwapped = false
    // What is run on another thread (Host.runApart), with what it posts to the hook thread: at once, or
    // kept until runKept (keepApart)
    @volatile var keepApart = false
    private val kept = mutable.Queue.empty[() => Unit]
    def runKept(): Unit =
        while (kept.nonEmpty) {
            kept.dequeue()()
            HookThread.ForTests.runPosted()
        }
    private val productNames = mutable.Map.empty[String, String]

    private def installHost(): Unit = {
        Host.milliseconds = () => now
        Host.tickCount = () => clockTime
        Host.startGlideTimer = tick => {
            if (!glideTimerFails) glideTimer = Some(tick)
            !glideTimerFails
        }
        Host.stopGlideTimer = () => glideTimer = None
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
        Host.playNotches = n => notchesPlayed.add(n)
        Host.getAsyncKeyState = vk => if (keysDown.contains(vk)) 0x8000.toShort else 0.toShort
        Host.setSystemCursor = (_, _) => cursorSets.incrementAndGet()
        Host.restoreSystemCursors = () => {
            cursorRestores.incrementAndGet()
            true
        }
        // RIDEV_REMOVE (unregister) always succeeds
        Host.registerRawInputDevices = rid => {
            val ok = !rawInputFails || rid(0).dwFlags == RIDEV_REMOVE
            if (ok) rawRegistered = rid(0).dwFlags
            ok
        }
        Host.takeRawInput = hWnd => {
            rawTaken += 1
            Option.when(rawQueue.nonEmpty) {
                val n = rawQueue.dequeue()
                val msg = new WinUser.MSG
                msg.hWnd = hWnd
                msg.message = WM_INPUT
                msg.lParam = new LPARAM(n)
                msg.time = rawInputs(n)._2
                msg
            }
        }
        Host.readRawInput = h => Some(rawInputs(h.toInt)._1)
        Host.releaseRawInput = msg => rawInputs -= msg.lParam.intValue
        Host.areButtonsSwapped = () => buttonsSwapped
        Host.rawMice = () => Some(mice.keys.toVector)
        Host.devicePath = h => mice.get(h).map(_._1)
        Host.hardwareId = path => mice.values.collectFirst { case (`path`, id) => id }.flatten
        Host.productName = productNames.get
        Host.runApart = f => {
            kept.enqueue(f)
            if (!keepApart) runKept()
        }
        Host.callNextMouseHook = (_, _, wParam, info) => {
            if ((info.flags & 1) == 0) appLog.add(scala.util.Left((wParam.intValue, info.mouseData)))
            new LRESULT(PASSED)
        }
        Host.callNextKeyboardHook = (_, _, _, _) => new LRESULT(PASSED)
        Host.getCursorPos = () => if (cursorFails) None else Some(new POINT(cursor._1, cursor._2))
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
        Host.windowRect = hWnd => windowRects.get(handleOf(hWnd)).map(rectangle)
        Host.clientRect = hWnd => clientRects.get(handleOf(hWnd)).map(rectangle).orElse(Host.windowRect(hWnd))
        Host.parentWindow = hWnd => {
            val h = handleOf(hWnd)
            if (destroyedWindows.contains(h)) null else parentOf.get(h).map(windowOf).orNull
        }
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
        // Nor a question, canceled (its last button)
        Dialog.showPane = (_, pane, _) => pane.setValue(pane.getOptions.last)
        Host.installKeyboardHook = _ => {
            if (keyboardHookFails) null
            else {
                keyboardHooked = true
                val hhk = new WinUser.HHOOK
                hhk.setPointer(Pointer.createConstant(1L))
                hhk
            }
        }
        Host.removeKeyboardHook = _ => {
            keyboardHooked = false
            true
        }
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
        // No hook thread runs the tasks: e.g. Apply of the mapping on the test's thread
        HookThread.ForTests.callAtOnce()
    }

    // A mouse connected (hDevice, its hardware ID and the name of its product), or removed, as RawInput
    // tells it (WM_INPUT_DEVICE_CHANGE) if it is registered for it
    private def toldOfDevices: Boolean = (rawRegistered & RIDEV_DEVNOTIFY) != 0
    def connectNamed(device: Long, id: Option[String], name: String): Unit = {
        val path = s"\\\\?\\HID#$device"
        mice(device) = (path, id)
        if (name.nonEmpty) productNames(path) = name
        if (toldOfDevices) Devices.arrived(device)
    }
    def connect(device: Long, id: String): Unit = connectNamed(device, Some(id), "")
    def disconnect(device: Long): Unit = {
        mice -= device
        if (toldOfDevices) Devices.removed(device)
    }
    // Not told (e.g. asleep)
    def disconnectSilently(device: Long): Unit = mice -= device

    // An input of RawInput queued, and all those queued handled by the message loop
    private var lastRaw = 0
    def queueRaw(m: Host.RawMouse, time: Int): Unit =
        // Not received while not registered
        if (rawRegistered != 0 && rawRegistered != RIDEV_REMOVE) {
            lastRaw += 1
            rawInputs(lastRaw) = (m, time)
            rawQueue.enqueue(lastRaw)
        }
    def deliverRaw(): Unit = while (RawInput.handleNext()) ()
    def rawQueued: Int = rawQueue.length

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

    // A window destroyed (e.g. a scroll bar made again)
    def destroyWindow(hWnd: Int): Unit = destroyedWindows.add(hWnd)

    // The counts of the notches played since the last call (or reset)
    def takeNotchesPlayed(): List[Int] = {
        val res = ListBuffer.empty[Int]
        var n = notchesPlayed.poll()
        while (n != null) {
            res += n.intValue
            n = notchesPlayed.poll()
        }
        res.toList
    }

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

    // All the inputs queued until now, sent: not waited for longer than the sender takes. After an
    // input of no event, queued after them (while paused, not a wheel event: it would be dropped).
    def takeAllSent(): List[INPUT] = {
        val last = new INPUT()
        InputSender.enqueue(if (Context.isPaused) InputSender.Click else InputSender.Wheel, Array(last))
        val res = ListBuffer.empty[INPUT]
        val deadline = System.nanoTime + 5000 * 1000000L
        while (!res.lastOption.exists(_ eq last)) {
            sent.poll() match {
                case null =>
                    if (System.nanoTime > deadline) throw new IllegalStateException("the sender does not send")
                    Thread.sleep(1)
                case input => res += input
            }
        }
        res.dropRightInPlace(1)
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

    // When each input is sent (SendInput called, System.nanoTime) while f runs: f waits for them
    def timesOfSends(f: => Unit): List[Long] = {
        val times = new ConcurrentLinkedQueue[java.lang.Long]()
        val send = Host.sendInput
        Host.sendInput = input => {
            times.add(System.nanoTime)
            send(input)
        }
        try {
            f
        }
        finally {
            Host.sendInput = send
        }
        times.toArray(Array.empty[java.lang.Long]).toList.map(_.longValue)
    }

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

    def advanceTime(ms: Double): Unit = now += ms
    // The time of the messages now (wrapping around, as theirs)
    def clockTime: Int = (Math.floor(now * tickRate / tickStep) * tickStep).toLong.toInt
    def setTickStep(ms: Double): Unit = tickStep = ms
    def setTickRate(rate: Double): Unit = tickRate = rate
    def glideTimerRunning: Boolean = glideTimer.isDefined
    def setGlideTimerFails(b: Boolean): Unit = glideTimerFails = b
    // A tick of the timer of the inertial scroll, if it is running
    def glideTicks(): Unit = glideTimer.foreach(_())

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
        glideTimerFails = false
        setPaused(false)
        Host.isAdmin = () => true
        // No mapping, nor a device set, as at a start (inputLost then releases what an earlier test
        // held)
        DeviceSettings.ForTests.setExcluded()
        Remap.ForTests.reset()
        Context.inputLost()
        Devices.ForTests.reset()
        DeviceNames.ForTests.reset()
        mice.clear()
        productNames.clear()
        rawQueue.clear()
        rawInputs.clear()
        kept.clear()
        keepApart = false
        buttonsSwapped = false
        rawTaken = 0
        takeSent(Int.MaxValue, 50)
        appLog.clear()
        keysDown.clear()
        excludedPoints.clear()
        pointWindows.clear()
        replacedAfterLookup.clear()
        destroyedWindows.clear()
        appIdLookups.set(0)
        pathLookups.set(0)
        cursor = (500, 400)
        rawInputFails = false
        cursorFails = false
        keyboardHookFails = false
        Context.ForTests.setExcludedPrograms(Nil)
        Context.ForTests.setHScrollPrograms(Nil)
        Context.ForTests.setProgramSettings()
        posted.clear()
        notchesPlayed.clear()
        postsLeft = Int.MaxValue
        wheelScrollChars = 3
        Context.ForTests.setSendMiddleClick(false)
        Context.ForTests.setDraggedLock(false)
        for (id <- List(DataID.ignoreDragWithShift, DataID.ignoreDragWithCtrl, DataID.ignoreDragWithAlt,
                        DataID.ignoreDragWithWin))
            Context.ForTests.setBoolean(id, false)
        Context.ForTests.setBoolean(DataID.reinstallHooks, true)
        Context.ForTests.setNumber(DataID.scrollLocktime, 200)
        Context.ForTests.setNumber(DataID.pollTimeout, 200)
        Context.ForTests.setNumber(DataID.verticalThreshold, 0)
        Context.ForTests.setNumber(DataID.horizontalThreshold, 75)
        Context.ForTests.setNumber(DataID.verticalScrollSpeed, 100)
        Context.ForTests.setNumber(DataID.horizontalScrollSpeed, 100)
        Context.ForTests.setBoolean(DataID.horizontalScroll, true)
        Context.ForTests.setBoolean(DataID.reverseScroll, false)
        Context.ForTests.setBoolean(DataID.reverseHorizontalScroll, false)
        Context.ForTests.setBoolean(DataID.swapScroll, false)
        Context.ForTests.setBoolean(DataID.accelTable, true)
        Context.ForTests.setBoolean(DataID.customAccelTable, false)
        Context.ForTests.setBoolean(DataID.vhAdjusterMode, false)
        Context.ForTests.setBoolean(DataID.realWheelMode, false)
        Context.ForTests.setNumber(DataID.wheelDelta, 120)
        Context.ForTests.setNumber(DataID.vWheelMove, 60)
        Context.ForTests.setNumber(DataID.hWheelMove, 60)
        Context.ForTests.setBoolean(DataID.quickFirst, false)
        Context.ForTests.setBoolean(DataID.quickTurn, false)
        Context.ForTests.setBoolean(DataID.notchSound, false)
        NotchSound.setKind(NotchSound.Kind.Ratchet)
        Context.ForTests.setNumber(DataID.notchSoundVolume, 50)
        now = 100.0
        tickStep = 1.0
        tickRate = 1.0
        Context.ForTests.setBoolean(DataID.inertialScroll, false)
        Context.ForTests.setNumber(DataID.inertialScrollStrength, 5)
        Context.ForTests.setNumber(DataID.dragThreshold, 0)
        Context.ForTests.setTrigger(trigger)
        Context.ForTests.setBoolean(DataID.keyboardHook, false)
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
        // As a hook gets it: the checks of injected input read it
        info.dwExtraInfo = new ULONG_PTR(0)
        info
    }

    def mouse(msg: Int, info: HookInfo): Decision =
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
    // A physical X button event with the high word of its mouseData (1: X1, 2: X2)
    def xEvent(isDown: Boolean, highWord: Int, x: Int, y: Int, time: Int): Decision =
        mouse(if (isDown) WM_XBUTTONDOWN else WM_XBUTTONUP, mouseInfo(x, y, highWord << 16, 0, time, 0))
    def move(x: Int, y: Int, time: Int): Decision = mouse(WM_MOUSEMOVE, mouseInfo(x, y, 0, 0, time, 0))
    // A move of RawInput in scroll mode (relative), at its start (or at a time)
    def rawMove(dx: Int, dy: Int): Unit = rawMoveAt(Context.getScrollStartTime, dx, dy)
    def rawMoveAt(time: Int, dx: Int, dy: Int): Unit = Windows.sendWheelRaw(time, dx, dy)
    // A move of other software (injected)
    def moveInjected(x: Int, y: Int, time: Int): Decision = mouse(WM_MOUSEMOVE, mouseInfo(x, y, 0, 1, time, 0))

    // What a sent input is (its button and whether a down), and the input as the hook gets it back
    // (injected, with its dwExtraInfo)
    private val inputEvents = List(
        (MOUSEEVENTF_LEFTDOWN, (Left, true)), (MOUSEEVENTF_LEFTUP, (Left, false)),
        (MOUSEEVENTF_RIGHTDOWN, (Right, true)), (MOUSEEVENTF_RIGHTUP, (Right, false)),
        (MOUSEEVENTF_MIDDLEDOWN, (Middle, true)), (MOUSEEVENTF_MIDDLEUP, (Middle, false)))

    // The X button of an input, from mouseData as it is sent (the value itself): another value is a
    // wrong input, not taken for X2
    private def xOfInput(mouseData: Int): Button =
        if (mouseData == XBUTTON1) X1
        else if (mouseData == XBUTTON2) X2
        else throw new IllegalStateException(s"an X button input with a wrong mouseData: $mouseData")

    def buttonOfInput(input: INPUT): Option[(Button, Boolean)] = {
        val mi = input.input.mi
        val flags = mi.dwFlags.intValue
        def x = xOfInput(mi.mouseData.intValue)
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
            // Only for an X button message (the others have no button in mouseData): in its high
            // word, as the hook gets it
            def x = xOfInput(mouseData >>> 16)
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

    // The events of a device, by its hDevice, as they were measured: the input of a button before its
    // hook (in the queue then), that of a move after its hook
    private def rawButton(b: Button, isDown: Boolean): Int = {
        val down = b match {
            case Left => 0x1
            case Right => 0x4
            case Middle => 0x10
            case X1 => 0x40
            case X2 => 0x100
        }
        if (isDown) down else down << 1
    }
    def rawOf(device: Long, buttons: Int, x: Int, y: Int): Host.RawMouse =
        Host.RawMouse(device, false, buttons, x, y)
    def queueButton(device: Long, b: Button, isDown: Boolean, time: Int): Unit =
        queueRaw(rawOf(device, rawButton(b, isDown), 0, 0), time)
    def downBy(device: Long, b: Button, x: Int, y: Int, time: Int): Decision = {
        queueButton(device, b, true, time)
        down(b, x, y, time)
    }
    def upBy(device: Long, b: Button, x: Int, y: Int, time: Int): Decision = {
        queueButton(device, b, false, time)
        up(b, x, y, time)
    }
    // A move of the cursor to a point, with the counts of RawInput
    def moveBy(device: Long, to: (Int, Int), counts: (Int, Int), time: Int): Decision = {
        val res = move(to._1, to._2, time)
        queueRaw(rawOf(device, 0, counts._1, counts._2), time)
        deliverRaw()
        res
    }

    val VK_PAUSE = 0x13
    val VK_LMENU = 0xA4
    val VK_A = 0x41
    val VK_TAB = 0x09
}
