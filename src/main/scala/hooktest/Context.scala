package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.nio.file.NoSuchFileException
import java.io.File

import com.sun.jna.platform.win32.WinUser.{ MSLLHOOKSTRUCT => HookInfo }
import com.sun.jna.platform.win32.WinUser.{ KBDLLHOOKSTRUCT => KHookInfo }

import com.formdev.flatlaf.util.SystemFileChooser

import java.util.NoSuchElementException
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReferenceArray }

object Context {
    val PROGRAM_NAME = "W10Wheel"
    // Single source of truth is `version` in build.sbt (written to the jar manifest as Implementation-Version)
    val PROGRAM_VERSION: String =
        Option(getClass.getPackage).flatMap(p => Option(p.getImplementationVersion)).getOrElse("dev")
    val PROJECT_URL = "https://github.com/ykon/w10wheel"
    // Redirected by GitHub to the page of the latest release (UpdateCheck)
    val LATEST_RELEASE_URL = PROJECT_URL + "/releases/latest"
    val README_URL = PROJECT_URL + "/blob/master/README.md"
    val README_JA_URL = PROJECT_URL + "/blob/master/README.ja.md"
    private val logger = Logger.getLogger()

    @volatile private var selectedProperties = Properties.DEFAULT_DEF // default

    // The default mouse trigger: RightDrag (easy to tell, and the left button is left as it is), as
    // in W10Wheel.NET. LR until 2.8.1: a trigger stored in the properties file is kept.
    @volatile private var firstTrigger: Trigger = RightDragTrigger // default
    @volatile private var pollTimeout = 200 // default
    @volatile private var processPriority: Windows.Priority = Windows.Priority.AboveNormal //default
    @volatile private var sendMiddleClick = false // default
    // The modifier keys that, pressed with a drag trigger, keep it from being one (e.g. Alt with
    // RightDrag for a window tool's Alt + right drag): Shift, Ctrl, Alt, Win
    // (EventHandler.passModifierKeys)
    @volatile private var ignoreDragWithShift = false // default
    @volatile private var ignoreDragWithCtrl = false // default
    @volatile private var ignoreDragWithAlt = false // default
    @volatile private var ignoreDragWithWin = false // default
    // Whether the hooks are installed again after a resume or an unlock (SessionEvents), first in
    // the chain again: ahead of the mouse software that installs its hook again then (e.g. X-Mouse
    // Button Control). Off, the software installed after W10Wheel keeps the input first (e.g.
    // PowerToys Grab and Move, which needs its Alt + right drag).
    @volatile private var reinstallHooksAfterResume = true // default

    @volatile private var keyboardHook = false // default
    @volatile private var targetVKCode = Keyboard.getVKCode(DataID.VK_NONCONVERT) // default
    @volatile private var uiLanguage = Locale.getLanguage() // default
    // Asked at startup to restart as administrator when not running as administrator
    @volatile private var adminCheck = true // default

    // Incremented whenever Pause is turned on and the state is initialized. A wheel event queued
    // before is not sent (InputSender), even if Pause has been turned off again by then. (The
    // resent downs and ups are checked by the hook: Windows.dropResent. The double trigger's wait
    // is canceled then: EventWaiter.) Changed on the hook thread, read by the sender too.
    private val pauseGeneration = new AtomicInteger(0)
    def getPauseGeneration: Int = pauseGeneration.get

    private def newPauseGeneration(): Unit =
        pauseGeneration.incrementAndGet()

    private object Pause {
        @volatile private var __mode = false
        def mode = __mode
        // Without the tray and the hooks (also for the tests)
        def setModeCore(b: Boolean): Unit = {
            if (b) newPauseGeneration()
            __mode = b

            // The mouse hook is removed while paused, so nothing the handlers wait for completes
            // (e.g. the double trigger's wait would resend a down after its up has passed), and
            // scroll mode could not be left: leave it, cancel the wait and reset their state, as at
            // the exit
            Scroll.setPaused(b)
            if (b) onPauseOn()
            // The devices are not told apart while paused
            Devices.setPaused(b)
        }

        // On the hook thread (the tray menu and icon, and --sendPause, posted to it). The mouse
        // hook is removed while paused (pauseSet), as at the exit: nothing of the input goes
        // through W10Wheel. It is installed again before the pause ends (resumeMouseHook): if it
        // cannot be, the pause goes on (the menu item, unchecked by its click, checked again).
        def mode_= (b: Boolean): Unit = {
            (if (b) None else resumeMouseHook()) match {
                case Some(err) =>
                    // Before the message box (both shown on the Swing thread, in this order): the
                    // menu shows the pause meanwhile
                    Tray.update()
                    Dialog.errorMessage(s"${convLang("Failed mouse hook install")}: $err", "Error")
                case None =>
                    setModeCore(b)

                    // The icon and the menu of the tray
                    Tray.update()
                    // The hooks follow it
                    pauseSet(b)
            }
        }

        def toggleMode: Unit = {
            mode = !mode
        }
    }

    // The handlers' state reset as Pause is turned on (its scroll ended by Scroll.setPaused).
    // A down resent by W10Wheel (double trigger) that has passed the hook as the button itself is
    // released by the physical up, which passes while paused too. One sent as another button is
    // released now (Windows.forgetPresses), and one not sent yet is not sent (InputSender.
    // sendDown).
    private def onPauseOn(): Unit =
        resetState(RESET_PAUSE_ON)

    def isPaused = Pause.mode
    def setPaused(b: Boolean) = Pause.mode = b
    def togglePaused(): Unit = Pause.toggleMode

    // What programs have in a list (e.g. their settings), looked up by their paths and by their AUMIDs,
    // without case (as the file system and Windows compare them). entries: each program once
    // (ProgramList.distinct). Never changed: replaced as a whole by its list, the hooks read it as it is
    // when they read it.
    final class ProgramLookup[A](entries: Seq[(String, A)]) {
        import ProgramList.keyOf

        private val apps: Map[String, A] = entries.flatMap { case (e, a) => Apps.appIdOfEntry(e).map(id => keyOf(id) -> a) }.toMap
        private val paths: Map[String, A] = entries.collect { case (e, a) if Apps.appIdOfEntry(e).isEmpty => keyOf(e) -> a }.toMap

        // None (e.g. no program excluded, the default): nothing is looked up
        def hasAny: Boolean = hasPaths || hasApps

        // No path (only apps): the paths of the windows are not looked up
        def hasPaths: Boolean = paths.nonEmpty

        def ofPath(path: String): Option[A] = paths.get(keyOf(path))

        // No app: the AUMIDs of the windows are not looked up (only the paths)
        def hasApps: Boolean = apps.nonEmpty

        def ofApp(appId: String): Option[A] = apps.get(keyOf(appId))
    }

    // A list of programs (e.g. those in whose windows the triggers do nothing), each in a file of
    // its own (see ProgramListFile): their entries (Apps: the full paths of their .exe, and the apps
    // by their AUMID) in the order they were added (as the settings dialog shows them). Replaced as a
    // whole. Set on the hook thread, which looks them up (onHook).
    final class ProgramList(name: String) {
        @volatile private var __programs = Vector.empty[String]
        @volatile private var __lookup = new ProgramLookup[Unit](Nil)

        def programs: Vector[String] = __programs

        private[Context] def setPrograms(entries: Seq[String]): Unit = {
            logger.debug(s"set $name: $entries")
            val programs = ProgramList.distinct(entries)
            __programs = programs
            __lookup = new ProgramLookup(programs.map(_ -> ()))
        }

        def lookup: ProgramLookup[Unit] = __lookup
    }

    object ProgramList {
        // The upper case of the chars as Windows gives it (RtlUpcaseUnicodeChar), asked once for
        // each char not ASCII (0: not asked yet). Read and written by the hook thread and the
        // Swing thread: a char is written whole, and always the same.
        private val upcase = new Array[Char](0x10000)

        private def upcaseOf(c: Char): Char = {
            if (c < 0x80)
                if (c >= 'a' && c <= 'z') (c - 0x20).toChar else c
            else {
                val u = upcase(c)
                if (u != 0) u
                else {
                    val v = win32ex.NtDllEx.INSTANCE.RtlUpcaseUnicodeChar(c)
                    upcase(c) = v
                    v
                }
            }
        }

        // Without case, char by char as Windows compares the names of files (two files can be
        // named "fıx.exe" and "fix.exe"): not Character.toUpperCase, which differs (e.g. "ı",
        // "ſ", "µ"), nor toUpperCase, which can change the length (e.g. "ß" to "SS")
        def keyOf(path: String): String = path.map(upcaseOf)

        // The entries as Apps.normalizeEntry writes them, the empty ones and those already in dropped
        def distinct(entries: Seq[String]): Vector[String] =
            entries.map(Apps.normalizeEntry).filter(_.nonEmpty).distinctBy(keyOf).toVector
    }

    // The programs in whose windows the triggers do nothing
    val exclusions = new ProgramList("exclusions")

    def getExcludedPrograms: Vector[String] = exclusions.programs

    // The programs sent the horizontal scroll as WM_HSCROLL (H-Scroll Compatibility), which ignore
    // WM_MOUSEHWHEEL (e.g. Explorer): see Windows.initHScroll
    val hScrollPrograms = new ProgramList("hscroll")

    def getHScrollPrograms: Vector[String] = hScrollPrograms.programs

    // The programs with settings of their own (ProgramSettings), in the order they were added, looked
    // up when scroll mode starts (Windows.initScroll). Replaced as a whole, as ProgramList.
    final class ProgramSettingsList {
        @volatile private var __programs: ProgramSettings.Programs = Vector.empty
        @volatile private var __lookup = new ProgramLookup[ProgramSettings.Overrides](Nil)

        def programs: ProgramSettings.Programs = __programs

        private[Context] def setPrograms(programs: ProgramSettings.Programs): Unit = {
            logger.debug(s"set programs: $programs")
            __programs = programs
            __lookup = new ProgramLookup(programs)
        }

        def lookup: ProgramLookup[ProgramSettings.Overrides] = __lookup
    }

    val programSettings = new ProgramSettingsList

    // Two entries of the same program, as the lists compare them (the settings dialog)
    private def isSameProgram(a: String, b: String): Boolean = ProgramList.keyOf(a) == ProgramList.keyOf(b)

    def setSelectedProperties(name: String) =
        selectedProperties = name

    def isKeyboardHook = keyboardHook
    def getTargetVKCode = targetVKCode
    def isTriggerKey(ke: KeyboardEvent) = ke.vkCode == targetVKCode
    def isNoneTriggerKey = targetVKCode == 0
    // A key that starts scroll mode: the setting on and a key (not None, from old properties:
    // Keyboard is shown unchecked then, and checking it sets the default key)
    def isKeyboardTrigger = keyboardHook && !isNoneTriggerKey

    def isSendMiddleClick = sendMiddleClick

    def isIgnoreDragWithShift = ignoreDragWithShift
    def isIgnoreDragWithCtrl = ignoreDragWithCtrl
    def isIgnoreDragWithAlt = ignoreDragWithAlt
    def isIgnoreDragWithWin = ignoreDragWithWin

    def isReinstallHooksAfterResume = reinstallHooksAfterResume
    
    def getUILanguage = uiLanguage
    
    private def setUILanguage(lang: String): Unit = {
        logger.debug(s"setUILanguage: $lang")
        val reset = uiLanguage != lang
        uiLanguage = lang

        if (reset) {
            Tray.retext()
            retextSettingsDialog()
            retextDeviceDialog()
        }
    }

    def convLang(msg: String): String = {
        logger.debug(s"convLang: msg = $msg")
        Locale.convLang(getUILanguage, msg)
    }

    enum VHAdjusterMethod {
        case Fixed, Switching

        def name: String = toString
    }
    import VHAdjusterMethod._

    private object VHAdjuster {
        @volatile var mode = false // default
        @volatile var method: VHAdjusterMethod = Switching // default
        @volatile var firstPreferVertical = true // default
        @volatile var firstMinThreshold = 5 // default
        @volatile var switchingThreshold = 50 // default
    }

    // Whether a scroll with these settings uses VH Adjuster: with the horizontal scroll only. For the
    // scroll in progress: Windows.isVhAdjusting.
    def usesVhAdjuster(settings: ProgramSettings.ScrollSettings): Boolean =
        settings.horizontal && VHAdjuster.mode

    // The settings of the scroll of all the programs, those that a program can have of its own
    def commonScrollSettings: ProgramSettings.ScrollSettings =
        ProgramSettings.ScrollSettings(horizontal = isHorizontalScroll, verticalSpeed = getVerticalScrollSpeed,
                                       horizontalSpeed = getHorizontalScrollSpeed, inertial = Inertia.isEnabled,
                                       realWheel = isRealWheelMode)

    def isVhAdjusterSwitching = VHAdjuster.method == Switching
    def isFirstPreferVertical = VHAdjuster.firstPreferVertical
    def getFirstMinThreshold = VHAdjuster.firstMinThreshold
    def getSwitchingThreshold = VHAdjuster.switchingThreshold

    private object Accel {
        // MouseWorks by Kensington (TD, M5, M6, M7, M8, M9)
        // http://www.nanayojapan.co.jp/support/help/tmh00017.htm

        val TD = Array(1, 2, 3, 5, 7, 10, 14, 20, 30, 43, 63, 91)

        abstract class Multiplier(val name: String, val dArray: Array[Double])

        case class M5() extends Multiplier(DataID.M5, Array(1.0, 1.3, 1.7, 2.0, 2.4, 2.7, 3.1, 3.4, 3.8, 4.1, 4.5, 4.8))
        case class M6() extends Multiplier(DataID.M6, Array(1.2, 1.6, 2.0, 2.4, 2.8, 3.3, 3.7, 4.1, 4.5, 4.9, 5.4, 5.8))
        case class M7() extends Multiplier(DataID.M7, Array(1.4, 1.8, 2.3, 2.8, 3.3, 3.8, 4.3, 4.8, 5.3, 5.8, 6.3, 6.7))
        case class M8() extends Multiplier(DataID.M8, Array(1.6, 2.1, 2.7, 3.2, 3.8, 4.4, 4.9, 5.5, 6.0, 6.6, 7.2, 7.7))
        case class M9() extends Multiplier(DataID.M9, Array(1.8, 2.4, 3.0, 3.6, 4.3, 4.9, 5.5, 6.2, 6.8, 7.4, 8.1, 8.7))

        @volatile var customDisabled = true
        @volatile var customTable = false
        @volatile var customThreshold: Array[Int] = null
        @volatile var customMultiplier: Array[Double] = null

        @volatile var table = true // default
        @volatile var threshold: Array[Int] = TD // default
        @volatile var multiplier: Multiplier = M5() // default

        def getMultiplier(name: String) = name match {
            case DataID.M5 => M5()
            case DataID.M6 => M6()
            case DataID.M7 => M7()
            case DataID.M8 => M8()
            case DataID.M9 => M9()
        }
    }

    def isAccelTable: Boolean =
        Accel.table

    def getAccelThreshold: Array[Int] = {
        if (!Accel.customDisabled && Accel.customTable)
            Accel.customThreshold
        else
            Accel.threshold
    }

    def getAccelMultiplier: Array[Double] = {
        if (!Accel.customDisabled && Accel.customTable)
            Accel.customMultiplier
        else
            Accel.multiplier.dArray
    }

    private object Threshold {
        @volatile var vertical = 0 // default
        @volatile var horizontal = 75 // default
    }

    def getVerticalThreshold = Threshold.vertical
    def getHorizontalThreshold = Threshold.horizontal

    // The speed of the scroll in percent (not in Real Wheel Mode, see Windows.bySpeed)
    private object Speed {
        @volatile var vertical = 100 // default
        @volatile var horizontal = 100 // default
    }

    def getVerticalScrollSpeed = Speed.vertical
    def getHorizontalScrollSpeed = Speed.horizontal

    // Changed on the hook thread only (the hooks, RawInput, the exit): no lock. Read by the Swing
    // thread too (volatile).
    private object Scroll {
        @volatile private var mode = false
        @volatile private var stime = 0
        @volatile private var sx = 0
        @volatile private var sy = 0
        @volatile var locktime = 200 // default
        @volatile var draggedLock = false // default

        @volatile var cursorChange = true // default
        @volatile var horizontal = true // default
        @volatile var reverse = false // default (of the vertical scroll)
        @volatile var reverseHorizontal = false // default

        // Vertical <-> Horizontall
        @volatile var swap = false // default
        @volatile var releasedMode = false // not pressed

        @volatile private var closed = false // set at exit: no more scroll mode
        @volatile private var paused = false // paused: no scroll mode
        @volatile private var byKeyboard = false // started by the keyboard trigger
        // A wheel event has been sent since scroll mode started (Windows.sendInput): the press of
        // the drag trigger is a drag then, even if the cursor would not have moved
        @volatile var scrolled = false
        // The move (pixels, each axis) that the press of a drag trigger must pass to be a drag: 0,
        // any move. The default lets a click with a slight move (e.g. a quick one) be a click.
        // Within it, the scroll is held (no wheel event sent, see Windows.sendWheelRaw) until the
        // move passes it (EventHandler.addDragMove), so that its up resends the click as for no move.
        @volatile var dragThreshold = 3 // default
        @volatile var held = false
        // The scroll modes started: that of now is known by it (id)
        private var starts = 0

        private def setStartPoint(x: Int, y: Int): Unit = {
            sx = x;
            sy = y;
        }

        // Also called when not in scroll mode (e.g. initState, or the drag trigger clicked): only
        // what was done is undone (RawInput is registered for it in scroll mode only, the cursor is
        // restored only if it was changed, whatever the setting is now: see Windows.restoreCursor)
        private def exitMode(): Unit = {
            if (mode) Devices.endScroll()

            mode = false
            releasedMode = false
            held = false
            Inertia.reset()

            Windows.restoreCursor
        }

        private def canStart: Boolean =
            !closed && !paused

        def start(info: HookInfo) = {
            // Not while in scroll mode: the handlers end it before, another trigger's included (for
            // the double trigger, EventWaiter.fromDown). Without RawInput, the moves would be
            // suppressed with no scroll: refused.
            if (canStart && !mode && Devices.startScroll()) {
                stime = info.time
                setStartPoint(info.pt.x, info.pt.y)
                Windows.initScroll()

                if (cursorChange && !firstTrigger.isDrag)
                    Windows.changeCursorV

                byKeyboard = false
                scrolled = false
                held = firstTrigger.isDrag && dragThreshold > 0
                starts += 1
                mode = true
            }
        }

        def start(kinfo: KHookInfo) = {
            if (canStart && !mode && Devices.startScroll()) {
                stime = kinfo.time
                // Scrolls without it too: the wheel goes where the cursor is, whatever its point
                val pt = Windows.getCursorPos
                setStartPoint(pt.fold(0)(_.x), pt.fold(0)(_.y))
                Windows.initScroll(pt.isDefined)

                if (cursorChange)
                    Windows.changeCursorV

                byKeyboard = true
                scrolled = false
                held = false
                starts += 1
                mode = true
            }
        }

        def exit =
            exitMode()

        // At exit: leaves scroll mode and refuses later starts, so that the cursor is restored and
        // RawInput is not registered again afterwards
        def close = {
            closed = true
            exitMode()
        }

        // While paused the event handlers see nothing (the mouse hook is removed), so scroll mode
        // could not be left.
        // Turning it on leaves scroll mode and refuses starts until it is turned off.
        def setPaused(b: Boolean) = {
            paused = b
            if (b) exitMode()
        }

        def checkExit(time: Int) = {
            val dt = time - stime
            logger.debug(s"scroll time: $dt ms")
            dt > locktime
        }

        def isMode = mode
        // 0 if not in scroll mode
        def id: Int = if (mode) starts else 0
        def isByKeyboard = byKeyboard
        def getStartTime = stime
        def getStartPoint = (sx, sy)
    }

    def startScrollMode(info: HookInfo) = Scroll.start(info)
    def startScrollMode(kinfo: KHookInfo) = Scroll.start(kinfo)

    def exitScrollMode = Scroll.exit
    def closeScrollMode = Scroll.close
    def isScrollMode = Scroll.isMode
    def getScrollId: Int = Scroll.id
    def getScrollStartPoint = Scroll.getStartPoint
    def getScrollStartTime = Scroll.getStartTime
    // Whether a time (of an event) is before the start of the scroll: by the sign of the difference,
    // as the time wraps around
    def isBeforeScrollStart(time: Int): Boolean = time - Scroll.getStartTime < 0
    def checkExitScroll(time: Int) = Scroll.checkExit(time)
    def isReverseVerticalScroll = Scroll.reverse
    def isReverseHorizontalScroll = Scroll.reverseHorizontal
    def isHorizontalScroll = Scroll.horizontal
    def isDraggedLock = Scroll.draggedLock
    def isSwapScroll = Scroll.swap

    def isReleasedScrollMode = Scroll.releasedMode
    def isPressedScrollMode = Scroll.isMode && !Scroll.releasedMode

    // Pressed scroll mode started by a mouse trigger: the ups of mouse triggers end only this one.
    // The keyboard trigger can start scroll mode while their downs are handled (e.g. during the
    // double trigger's wait); their ups are then suppressed like their downs.
    def isPressedMouseScrollMode = isPressedScrollMode && !Scroll.isByKeyboard
    def isKeyboardScrollMode = Scroll.isMode && Scroll.isByKeyboard
    def isPressedKeyboardScrollMode = isPressedScrollMode && Scroll.isByKeyboard

    def setReleasedScrollMode = Scroll.releasedMode = true

    def isScrolled = Scroll.scrolled
    // Before each wheel event is sent: the first tells the drag trigger's handler
    def setScrolled(): Unit = {
        if (!Scroll.scrolled) {
            Scroll.scrolled = true
            EventHandler.dragScrolled()
        }
    }
    def getDragThreshold = Scroll.dragThreshold
    // The scroll of a drag trigger held until its move passes dragThreshold (see Scroll.start), and
    // let go (EventHandler.addDragMove)
    def isScrollHeld = Scroll.held
    def releaseScrollHeld(): Unit = Scroll.held = false

    private object RealWheel {
        @volatile var mode = false // default
        @volatile var wheelDelta = 120 // default
        @volatile var vWheelMove = 60 // default
        @volatile var hWheelMove = 60 // default
        @volatile var quickFirst = false // default
        @volatile var quickTurn = false // default
    }

    def isRealWheelMode = RealWheel.mode
    def getWheelDelta = RealWheel.wheelDelta
    def getVWheelMove = RealWheel.vWheelMove
    def getHWheelMove = RealWheel.hWheelMove
    def isQuickFirst = RealWheel.quickFirst
    def isQuickTurn = RealWheel.quickTurn

    def getPollTimeout = pollTimeout
    def isCursorChange = Scroll.cursorChange

    // What is known of a key's press whose up has not come yet: one at a time, the last set kept.
    // - Suppressed: its down was suppressed (e.g. to leave scroll mode, or the old trigger key when
    //   the trigger changed): its repeats and its up are suppressed too, whatever the trigger is now.
    // - Passed: its down passed W10Wheel (to the application): its repeats and its up pass too, even
    //   if it has become the trigger since.
    // - LoneUp: its down was suppressed when the state was initialized (resetState): its up alone
    //   is suppressed (the application did not get the down). Its next down ends it (a repeat cannot
    //   be told from a new press, it is taken for one).
    // The trigger key's own press (its down suppressed for its scroll) is not here: KEventHandler
    // keeps it (lastEvent).
    private enum KeyState {
        case Idle, Suppressed, Passed, LoneUp
    }

    // What became of the down of a button's press, for its up (whose up has not come yet): one at a
    // time, the last set kept. Reset at every physical down and up of the button
    // (EventHandler.procDown, procUp): the press is new, or over.
    // - Suppressed: its down was suppressed (e.g. to leave scroll mode, or the double trigger's
    //   pair): its up is suppressed too.
    // - Resent: its down was resent alone (the double trigger's wait timed out or was ended by a
    //   move, another button, or the other button's up): its up passes, or is resent if that down
    //   has not passed as the button itself (EventHandler.endResentDown).
    // - Passed: its down passed (in the double trigger's pressed scroll mode, or over an excluded
    //   window): its up passes.
    private enum ButtonState {
        case Idle, Suppressed, Resent, Passed
    }

    object LastFlags {
        // What became of each button's down (ButtonState): left, right, middle, X1, X2. On the hook
        // thread, the double trigger's wait included (EventWaiter).
        private val buttons = new AtomicReferenceArray[ButtonState](Array.fill(Remap.BUTTON_COUNT)(ButtonState.Idle))

        // The button of a down (set) or an up (take)
        private def indexOf(me: MouseEvent, isDown: Boolean): Int = {
            val ok = if (isDown) me.isDown else me.isUp
            if (!ok)
                throw new IllegalArgumentException(me.name)
            Mouse.buttonOf(me)
        }

        // The button is in state, which it leaves (Idle)
        private def takeButton(i: Int, state: ButtonState): Boolean =
            buttons.compareAndSet(i, state, ButtonState.Idle)

        // What is known of each key's press whose up has not come yet (KeyState), by virtual-key
        // code
        private val keys = new AtomicReferenceArray[KeyState](Array.fill(256)(KeyState.Idle))

        private def isKey(vk: Int) = vk >= 0 && vk < keys.length

        private def keyIs(vk: Int, state: KeyState): Boolean =
            isKey(vk) && keys.get(vk) == state

        private def setKey(vk: Int, state: KeyState): Unit =
            if (isKey(vk)) keys.set(vk, state)

        // The key is in state, which it leaves (Idle)
        private def takeKey(vk: Int, state: KeyState): Boolean =
            isKey(vk) && keys.compareAndSet(vk, state, KeyState.Idle)

        // The states of the buttons (ButtonState), at a reset (resetState)
        def initButtons: Unit =
            for (i <- 0 until buttons.length) buttons.set(i, ButtonState.Idle)

        // At a reset (resetState, KeysReset.LoneUp): the keys suppressed are suppressed for their
        // up alone (LoneUp), so that a key whose up was missed is not suppressed again, as the hook
        // does for the buttons (Windows.dropLoneUp). Not the keys passed (Passed), whose ups pass
        // and reset them; reset, a key still pressed would lose it (e.g. pressed over an excluded
        // program: its repeats would start scroll mode if it is the trigger, and its up would be
        // suppressed). Whether a key is still pressed cannot be told: GetAsyncKeyState may fail,
        // and a key whose down was suppressed is not pressed for it. A key whose up was missed
        // passes its next down once.
        def suppressedKeysToLoneUp: Unit = {
            for (vk <- 0 until keys.length)
                keys.compareAndSet(vk, KeyState.Suppressed, KeyState.LoneUp)
        }

        // A down of a key (LoneUp): its up is not alone any more
        def resetLoneUpKey(vk: Int): Unit =
            takeKey(vk, KeyState.LoneUp)

        // The up of a key whose down was suppressed before init (LoneUp), with no down since;
        // resets it
        def getAndReset_LoneUpKey(vk: Int): Boolean =
            takeKey(vk, KeyState.LoneUp)


        def setResent(down: MouseEvent): Unit =
            buttons.set(indexOf(down, true), ButtonState.Resent)

        def getAndReset_ResentDown(up: MouseEvent): Boolean =
            takeButton(indexOf(up, false), ButtonState.Resent)

        def setPassed(down: MouseEvent): Unit =
            buttons.set(indexOf(down, true), ButtonState.Passed)

        def getAndReset_PassedDown(up: MouseEvent): Boolean =
            takeButton(indexOf(up, false), ButtonState.Passed)

        def setSuppressed(down: MouseEvent): Unit =
            buttons.set(indexOf(down, true), ButtonState.Suppressed)

        def setSuppressed(down: KeyboardEvent): Unit = down match {
            case KeyDown(_) => setKey(down.vkCode, KeyState.Suppressed)
            case _ => throw new IllegalArgumentException()
        }

        // The key's down was suppressed and its up has not come yet: its repeats are suppressed too
        def isSuppressedKey(vk: Int): Boolean =
            keyIs(vk, KeyState.Suppressed)

        // The keyboard trigger changed while the old key was pressed (its down was suppressed)
        def setSuppressedKey(vk: Int): Unit =
            setKey(vk, KeyState.Suppressed)

        def setPassedKey(vk: Int): Unit =
            setKey(vk, KeyState.Passed)

        // The key's down passed: its repeats and its up pass too, even if it is the trigger now
        def isPassedKey(vk: Int): Boolean =
            keyIs(vk, KeyState.Passed)

        def getAndReset_PassedKey(vk: Int): Boolean =
            takeKey(vk, KeyState.Passed)

        // The keyboard hook is removed, or keys were not seen (the session locked, or the old hook
        // removed by Windows: KEventHandler.hookLost): the ups will not be seen, or were missed
        def resetKeys: Unit = {
            for (vk <- 0 until keys.length)
                keys.set(vk, KeyState.Idle)
        }

        // The downs suppressed whose up has not come yet (left, right, middle, X1, X2); resets them
        def takeSuppressedDowns: Array[Boolean] =
            Array.tabulate(buttons.length)(i => takeButton(i, ButtonState.Suppressed))

        // The downs resent alone whose up has not come yet (left, right, middle, X1, X2); resets
        // them
        def takeResentDowns: Array[Boolean] =
            Array.tabulate(buttons.length)(i => takeButton(i, ButtonState.Resent))

        def getAndReset_SuppressedDown(up: MouseEvent): Boolean =
            takeButton(indexOf(up, false), ButtonState.Suppressed)

        def getAndReset_SuppressedDown(up: KeyboardEvent): Boolean = up match {
            case KeyUp(_) => takeKey(up.vkCode, KeyState.Suppressed)
            case _ => throw new IllegalArgumentException()
        }

        // The down of the button of an event was suppressed and its up has not come yet
        def isSuppressedDown(me: MouseEvent): Boolean = me match {
            case LeftEvent(_) | RightEvent(_) | MiddleEvent(_) | X1Event(_) | X2Event(_) =>
                buttons.get(Mouse.buttonOf(me)) == ButtonState.Suppressed
            case _ => false
        }

        def resetButton(button: Int): Unit =
            buttons.set(button, ButtonState.Idle)

        // The state of the press of the button of an event (ButtonState)
        def resetFor(me: MouseEvent): Unit = me match {
            case LeftEvent(_) | RightEvent(_) | MiddleEvent(_) | X1Event(_) | X2Event(_) =>
                buttons.set(Mouse.buttonOf(me), ButtonState.Idle)
            case _ => ()
        }

        /*
        def reset(down: KeyboardEvent) = down match {
            case KeyDown(_) => keys.set(down.vkCode, KeyState.Idle)
            case _ => {}
        }
        */
    }

    def isTrigger(e: Trigger) = firstTrigger == e

    // The two buttons of the double trigger (Mouse.buttonOf), None for another trigger
    def getPair: Option[(Int, Int)] = firstTrigger.pair

    // An event of a button of the double trigger's pair
    def isPairButton(me: MouseEvent): Boolean = getPair match {
        case Some((a, b)) =>
            val i = Mouse.buttonOf(me)
            i == a || i == b
        case None => false
    }

    // A down of the button starts the double trigger's wait (Trigger.startsWait)
    def isWaitStartEvent(me: MouseEvent): Boolean =
        firstTrigger.startsWait(Mouse.buttonOf(me))

    def isTriggerEvent(e: MouseEvent): Boolean = isTrigger(Mouse.getTrigger(e))

    def isDragTriggerEvent(e: MouseEvent): Boolean = e match {
        case LeftEvent(_) => isTrigger(LeftDragTrigger)
        case RightEvent(_) => isTrigger(RightDragTrigger)
        case MiddleEvent(_) => isTrigger(MiddleDragTrigger)
        case X1Event(_) => isTrigger(X1DragTrigger)
        case X2Event(_) => isTrigger(X2DragTrigger)
        case _ => throw new IllegalArgumentException(s"Not a button event: ${e.name}")
    }

    def isSingleTrigger = firstTrigger.isSingle
    def isDoubleTrigger = firstTrigger.isDouble
    def isDragTrigger = firstTrigger.isDrag
    def isNoneTrigger = firstTrigger.isNone
    
    // The mouse trigger last set other than None: shown in the settings dialog while the trigger is
    // None (Mouse unchecked), and set again when Mouse is checked
    @volatile private var lastMouseTrigger: Trigger = firstTrigger

    private def setAccelMultiplier(name: String): Unit = {
        logger.debug(s"setAccelMultiplier: $name")
        Accel.multiplier = Accel.getMultiplier(name)
    }

    private def setPriority(name: String) = {
        val p = Windows.getPriority(name)
        logger.debug(s"setPriority: ${p.name}")
        processPriority = p
        Windows.setPriority(p)
    }

    private def getVhAdjusterMethod(name: String) = name match {
        case DataID.Fixed => Fixed
        case DataID.Switching => Switching
    }

    private def setVhAdjusterMethod(name: String) = {
        logger.debug(s"setVhAdjusterMethod: $name")
        VHAdjuster.method = getVhAdjusterMethod(name)
    }

    private def setNotchSoundType(name: String): Unit = {
        logger.debug(s"setNotchSoundType: $name")
        NotchSound.setKind(NotchSound.getKindOfName(name))
    }

    private def setTargetVKCode(name: String): Unit = {
        logger.debug(s"setTargetVKCode: $name")
        val old = targetVKCode
        val code = Keyboard.getVKCode(name)
        targetVKCode = code

        if (code != old)
            KEventHandler.changeTrigger(old, true)
    }

    // Whether the keyboard hook is to be installed for its setting (on): not without a trigger key
    // (None: the keyboard is not used then, see isKeyboardTrigger), nor while paused
    private def needsKeyboardHook(on: Boolean): Boolean =
        on && !isNoneTriggerKey && !Pause.mode

    // The keyboard hook installed (again) if the keyboard trigger is on (on, needsKeyboardHook),
    // else removed. Also removed while paused: nothing of the keyboard is seen then (the up of a
    // key held when the pause starts passes alone; the trigger key held when it ends passes until
    // its up, KEventHandler.hookInstalled, the other keys pass anyway). Installed again when the
    // pause ends (reinstallKeyboardHook). The mouse hook is removed too (see Pause.mode). The error
    // if it could not be installed, not shown here: a load shows it once all its settings are applied
    // (selectProperties).
    private def tryKeyboardHookOf(on: Boolean): Option[String] = {
        import Hook.KeyboardHookResult._
        val b = needsKeyboardHook(on)
        Hook.setOrUnsetKeyboardHook(b) match {
            case Failed(err) =>
                // Not installed (there was none): off, and the settings dialog shows it. Not stored
                // (as stored too: the file keeps it, it is tried again at the next start or load),
                // as at a load, under the lock of the stores: a store on another thread (the
                // settings dialog) sees both or neither, and does not write it off.
                storeLock.synchronized {
                    keyboardHook = false
                    val stored = new Properties.SProperties
                    stored.copyFrom(storedSettings)
                    stored.setBoolean(DataID.keyboardHook, false)
                    storedSettings = stored
                }

                KEventHandler.changeTrigger(targetVKCode, false)
                Some(keyboardHookMessage(err))
            // Replaced on every load (e.g. Reload after Windows removed it): keys may have been
            // missed only if Windows had removed the old one
            case Replaced(true) =>
                KEventHandler.hookLost()
                None
            // Installed where there was none (at startup, at the end of a pause, turned on): the
            // records of the keys were reset when it was removed or could not be installed; a
            // trigger key held now passes
            case Installed =>
                KEventHandler.hookInstalled()
                None
            // Replaced seamlessly, the old one still installed: nothing was missed, nothing is
            // changed (a keyboard scroll goes on, unless a load ends it: applyProperties). Not
            // replaced (it could not be): the old one stays.
            case _ if b => None
            case _ =>
                KEventHandler.changeTrigger(targetVKCode, false)
                None
        }
    }

    private def keyboardHookMessage(err: String): String =
        s"${convLang("Failed keyboard hook install")}: $err"

    // Not at a load: the failure shown at once
    private def setKeyboardHookOf(on: Boolean): Unit =
        tryKeyboardHookOf(on).foreach(msg => {
            refreshSettingsLater()
            Dialog.errorMessage(msg)
        })

    // Installs the hooks again, to be first in the chain again (the newest hook is called first):
    // after a resume or an unlock (SessionEvents), when mouse software can install its hook again
    // (e.g. X-Mouse Button Control). It is then called first, blocks the buttons it remaps and
    // injects others, and W10Wheel ignores injected input: no mouse trigger works any more. Also
    // when Pause is turned off: the way to do it by hand (e.g. after that software was turned
    // off and on). If the mouse hook cannot be installed now, the old one stays. None is installed
    // while paused (none to replace): it is installed when the pause ends (resumeMouseHook). Not
    // after the hooks have been removed for the exit. On the hook thread.
    def reinstallHooks(): Unit = {
        logger.debug("reinstallHooks")
        if (!Hook.isClosed) {
            reinstallMouseHook()
            reinstallKeyboardHook()
        }
    }

    private def reinstallMouseHook(): Unit =
        if (Hook.reinstallMouseHook.contains(true))
            mouseHookLost()

    // Not installed where there was none (at the end of a pause): turned off as at a load, not
    // stored, and shown by the settings dialog (setKeyboardHookOf)
    private def reinstallKeyboardHook(): Unit =
        if (isKeyboardTrigger)
            setKeyboardHookOf(true)

    // How many times the mouse hook is tried at the end of a pause, and the wait in between
    private val RESUME_HOOK_TRIES = 3
    private val RESUME_HOOK_RETRY_MS = 100L

    // Before Pause is turned off (Pause.mode): the mouse hook, removed while paused, installed
    // again (up to RESUME_HOOK_TRIES times), as a new one at startup: it sees no button held from
    // before (the buttons' records were forgotten when the pause started, see onPauseOn), their
    // ups pass. Not paused, the one installed is replaced (reinstallMouseHook: the way to be first
    // in the chain again by hand). The error if it could not be installed: the pause goes on
    // (Pause.mode shows it). Not after the hooks have been removed for the exit (nothing installed
    // then, None). On the hook thread.
    private def resumeMouseHook(): Option[String] = {
        if (Hook.isMouseHooked) {
            reinstallMouseHook()
            None
        }
        else {
            @annotation.tailrec
            def install(n: Int): Option[String] = Hook.setMouseHook match {
                case Some(err) if n > 1 =>
                    logger.warn(s"resumeMouseHook: $err")
                    Thread.sleep(RESUME_HOOK_RETRY_MS)
                    install(n - 1)
                case res => res
            }
            install(RESUME_HOOK_TRIES)
        }
    }

    // Pause has been turned on (b): the mouse hook removed after the state has been reset
    // (Pause.setModeCore), with the keyboard hook. Turned off: the mouse hook has been installed again
    // before (resumeMouseHook), the keyboard hook is.
    private def pauseSet(b: Boolean): Unit = {
        if (b) {
            Hook.unhookMouse
            setKeyboardHookOf(false)
        }
        else
            reinstallKeyboardHook()
    }

    // The mouse hook has been replaced (reinstallHooks), and Windows had removed the old one (e.g.
    // for a timeout): buttons may have been released, and pressed again, with no hook to see it, and
    // a scroll mode they started would not end (the moves suppressed). The mouse triggers' records
    // are reset (also those of the hook: Windows.forgetPresses) and that scroll mode is ended, or a
    // pending double trigger's start canceled. A keyboard scroll goes on, and the keys' records are
    // kept (the keyboard hook was not lost). A hook replaced while the old one was still installed
    // missed nothing: this is not called then.
    private def mouseHookLost(): Unit = {
        logger.debug("mouseHookLost")
        // As initState: a wait timing out meanwhile does not resend its down, nor start scroll mode
        resetState(RESET_MOUSE_HOOK_LOST)
    }

    // The keyboard hook has been removed, or replaced after Windows had removed the old one
    // (KEventHandler.changeTrigger, hookLost): the scroll mode of the trigger key (which would not
    // end) is ended, and the keys' records are forgotten
    def keyboardHookGone(): Unit =
        resetState(RESET_KEYBOARD_HOOK_GONE)

    // The session was locked or unlocked, or the system suspended or resumed (SessionEvents): the
    // hooks saw none of the input meanwhile (it went to the secure desktop, or was lost), so a
    // trigger released then would keep its scroll mode (the moves suppressed), and a key or a button
    // released then would keep its records. As initState, and the records of all keys and buttons
    // are forgotten (Windows.forgetPresses): none is still held from before (e.g. a key passed over
    // an excluded program and released while locked would pass its next press). Done at the event,
    // not when the hooks are installed again later (a scroll started after it goes on). Not after
    // the hooks have been removed for the exit. On the hook thread.
    def inputLost(): Unit = {
        logger.debug("inputLost")
        if (!Hook.isClosed)
            resetState(RESET_INPUT_LOST)
    }

    private val DEFAULT_DEF = Properties.DEFAULT_DEF

    def getSelectedProperties: String = selectedProperties

    // The characters not allowed in a Windows file name (as .NET's Path.GetInvalidFileNameChars)
    private val InvalidFileNameChars: Set[Char] = "\"<>|:*?\\/".toSet ++ (0 until 32).map(_.toChar)

    // Why a name cannot be a part of a file name (see Properties.getPath), None if it can: one
    // reason, on a line under the box of Dialog.askText. Not Default whatever its case (a name only
    // differing in case would be confused with it), nor a command (--). An empty name too.
    private def whyNotFileName(name: String): Option[String] = {
        if (name.isBlank || name.strip != name)
            Some("Spaces at either end cannot be used")
        else if (name.startsWith("--"))
            Some("Cannot start with --")
        else if (name.equalsIgnoreCase(DEFAULT_DEF))
            Some("Default cannot be used")
        else if (name.exists(InvalidFileNameChars.contains))
            Some("Contains characters not allowed in file names")
        else
            None
    }

    private def isValidPropertiesName(name: String) =
        whyNotFileName(name).isEmpty

    // Why a name cannot be used for new properties, checked as it is typed (and again after OK)
    private def whyInvalidPropertiesName(name: String): Option[String] =
        whyNotFileName(name).orElse(
            if (Properties.exists(name)) Some("Properties of this name already exist") else None)

    // --sendReloadProp: the file of the selected properties read again (true if it has been). If it
    // cannot be (e.g. locked), nothing changes: the settings stay as they are (still stored, if they
    // were loaded). No box is shown (it would come over the program of the user, e.g. for a command
    // of a script): the settings dialog tells it (storeStatus).
    private def tryReloadProperties(): Boolean =
        loadPropertiesOf(selectedProperties, startup = false).isRight

    def reloadProperties: Unit =
        tryReloadProperties()

    // The settings dialog: made when it is opened first, then kept (closing hides it). On the Swing
    // thread; the settings are changed on the hook thread (HookThread.call), which refreshes it
    // later (its refresh methods can be called from any thread).
    @volatile private var settingsDialog: SettingsDialog = null

    private def refreshSettingsDialog(): Unit =
        Option(settingsDialog).foreach(_.refreshAllLater())

    // The same, then after is run on the Swing thread (also if the dialog is not made yet)
    private def refreshSettingsDialogThen(after: () => Unit): Unit =
        Option(settingsDialog) match {
            case Some(d) => d.refreshAllLater(after)
            case None => javax.swing.SwingUtilities.invokeLater(() => after())
        }

    private def refreshSettingsLater(): Unit =
        Option(settingsDialog).foreach(_.refreshLater())

    private def retextSettingsDialog(): Unit =
        Option(settingsDialog).foreach(_.retextLater())

    // The questions and the errors of a switch of the properties being shown, and the errors of a load
    // (the keyboard hook, the file not read at startup) shown or to be: the properties are not
    // switched from outside the settings dialog meanwhile (isSwitchBlocked). Counted: they may
    // overlap (e.g. the errors of two loads). Not the switch itself: the Swing thread does nothing
    // else during it, and a command received meanwhile (on the hook thread) is run after it.
    private val switchHolds = new AtomicInteger(0)

    // Held from now until what is returned is called (once: again does nothing). Any thread.
    private def holdSwitch(): () => Unit = {
        switchHolds.incrementAndGet()
        val held = new java.util.concurrent.atomic.AtomicBoolean(true)
        () => if (held.getAndSet(false)) switchHolds.decrementAndGet()
    }

    private def holdingSwitch[T](f: => T): T = {
        val release = holdSwitch()
        try f finally release()
    }

    // The error of a load (msg) shown by show, which runs it on the Swing thread later (e.g. once the
    // settings dialog is refreshed): the switches held from now until it is closed. Not shown once
    // Exit is asked (e.g. by the Restart Manager): the exit would wait for its answer.
    private def showLoadError(msg: String)(show: (() => Unit) => Unit): Unit = {
        val release = holdSwitch()
        try {
            show(() => {
                try {
                    if (!isExitRequested) Dialog.errorMessage(msg)
                }
                finally {
                    release()
                }
            })
        }
        catch {
            case e: Throwable =>
                release()
                throw e
        }
    }

    // The error of the load at startup (loadProperties): shown from the message loop, once the hooks
    // are installed (W10Wheel.init)
    def showStartupLoadError(msg: String): Unit =
        showLoadError(msg)(run => HookThread.post(() => javax.swing.SwingUtilities.invokeLater(() => run())))

    // A question or an error of a switch, or the error of a load, is shown (switchHolds)
    def isSwitchHeld: Boolean = switchHolds.get > 0

    // Whether the properties cannot be switched from outside the settings dialog now (the tray menu,
    // --sendLoadProp): something is being done with the selected ones, which would go on with the
    // others (e.g. the question of Reset to defaults, the drag of a slider). Also while UAC is
    // answered: the new instance is started with their name. Any thread: does not wait for the Swing
    // thread.
    def isSwitchBlocked: Boolean =
        isSwitchHeld || restarting || Option(settingsDialog).exists(_.isBusy)

    // The dialog of the devices: as the settings dialog, made when it is opened first, then kept
    @volatile private var deviceDialog: DeviceDialog = null

    private def refreshDeviceDialog(): Unit =
        Option(deviceDialog).foreach(_.refreshLater())

    private def retextDeviceDialog(): Unit =
        Option(deviceDialog).foreach(_.retextLater())

    // The settings of the devices (DeviceSettings), common to all the properties: at startup only, not
    // by a load of the properties
    def loadDevices(): Unit = {
        DeviceSettings.load()
        HookThread.call(Remap.devicesChanged())
    }

    // The devices connected read again, after a resume or an unlock (SessionEvents, on the hook thread)
    def refreshDevices(): Unit = Devices.refresh()

    // A change of the settings of the devices by their dialog. Scroll mode and the double trigger's wait
    // end: they were started with the devices as they were.
    private def changeDevices(change: => Unit): Unit = HookThread.call {
        EventWaiter.endNow()
        exitScrollMode
        change
        // The trigger takes the button of a device or not any more: its mapping may stop or work again
        // (the dialog is told: Devices.setChanged)
        Remap.devicesChanged()
    }

    // Whether the device of an ID is used for scrolling
    private def setDeviceScroll(id: String, b: Boolean): Unit =
        changeDevices(DeviceSettings.setScroll(id, b))

    // The settings of a device not connected, deleted if the user says so: whether they were. Not if it
    // was connected meanwhile, nor if one was whose ID is not known yet: its button is still there then.
    private def removeDevice(owner: java.awt.Window, id: String): Boolean = {
        val shown = DeviceNames.find(Devices.Info(id, None, false)).map(name => s"$name\n$id").getOrElse(id)
        // In one step: no device arrives in between
        def remove(): Boolean = HookThread.call {
            val canRemove = !Devices.mayBeConnected(id)
            if (canRemove) changeDevices(DeviceSettings.remove(id))
            canRemove
        }
        val removed = Dialog.confirm(owner, convLang("Delete the settings of this device?"), shown, convLang("Delete")) &&
            remove()
        if (removed) {
            DeviceSettings.store()
            refreshSettingsLater()
        }
        removed
    }

    // On the hook thread, from the Swing thread (waits for it). Not for reading or writing a file:
    // the hook thread would wait for it (e.g. a slow network drive), and Windows removes the hooks
    // that do not return in time. The settings dialog reads and writes the properties files on the
    // Swing thread (storeProperties, readProperties: they take no setting being changed), then
    // applies what it has read on the hook thread (loadRead).
    private def onHook[T](f: => T): T =
        HookThread.call(f)

    // The properties of name, read in p, selected and applied on the hook thread (their lists of
    // programs read here first, as p)
    private def loadRead(name: String, p: Properties.SProperties): Unit = {
        val lists = readLists(name)
        onHook(selectProperties(name, p, lists))
    }

    // Reload from the settings dialog (the file read on the Swing thread, see onHook): false if it
    // could not be read (nothing changes, why is shown)
    private def reloadFromDialog(): Boolean = {
        val name = selectedProperties
        readProperties(name) match {
            case Right(p) =>
                loadRead(name, p)
                true
            case Left(e) =>
                propertiesFile.loadError = Some(e)
                refreshSettingsLater()
                Dialog.errorMessage(notReadMessage(name, e))
                false
        }
    }

    private def notReadMessage(name: String, e: Throwable): String =
        s"${convLang("The properties file could not be read")}: $name\n\n${messageOf(e)}"

    // The names of the properties to choose from (the settings dialog, the tray menu), Default first.
    // Only it and the selected ones if the folder cannot be read. Not the selected ones if their file
    // has been deleted outside W10Wheel.
    def propertiesNames: Seq[String] =
        DEFAULT_DEF +: Properties.getUserDefNames.getOrElse(Seq(selectedProperties).filter(_ != DEFAULT_DEF))

    // The name of properties as shown: only Default is translated (the other names are the user's)
    def shownPropertiesName(name: String) =
        if (name == DEFAULT_DEF) convLang(name) else name

    private def openPropertiesDir(): Unit = {
        try {
            java.awt.Desktop.getDesktop.open(new File(Properties.USER_DIR))
        }
        catch {
            case e: Exception => Dialog.errorMessageE(e)
        }
    }

    // The new properties: a copy of the file of the selected ones (their other keys, e.g. the custom
    // table) with the settings running (also those not stored), then selected and loaded as by a
    // switch. From the settings dialog (owner), on the Swing thread (the files written there, see
    // onHook).
    private def addProperties(owner: java.awt.Window): Unit = {
        Dialog.askText(owner, convLang("Add Properties"), convLang("Properties Name"), whyInvalidPropertiesName)
            .foreach(addPropertiesOf(owner, _))
    }

    private def addPropertiesOf(owner: java.awt.Window, name: String): Unit = {
        if (!isValidPropertiesName(name))
            Dialog.errorMessage(s"${convLang("Invalid Name")}: $name", "Name Error")
        else {
            val err: Option[Throwable] = {
                try {
                    storeProperties
                    // A copy of the file (its comments, its other keys) with the settings
                    // running, those shown: also those not stored (e.g. a read-only file,
                    // properties not loaded), or edited in the file and not reloaded (the file's
                    // would be copied); all the settings if the selected properties have no file
                    // (e.g. Default not stored yet). Complete before the new file is made, which
                    // is held until the Add is done (see Properties.NewFile): made by another
                    // program since the name was checked, it is not replaced, and the Add fails
                    // as for a name that exists.
                    val lines = Properties.newLines(getSelectedPropertiesPath, currentSettings)
                    val newFile =
                        try Properties.NewFile.create(Properties.getPath(name), lines)
                        catch {
                            case _: java.nio.file.FileAlreadyExistsException =>
                                throw new java.io.IOException(s"${convLang("Properties of this name already exist")}: $name")
                        }
                    val lists = programListFiles.map(_.lines.toArray)
                    try {
                        // The lists of programs running too (the defaults: the file of earlier
                        // properties of this name, deleted outside W10Wheel, is deleted)
                        programListFiles.zip(lists).foreach { case (f, l) =>
                            Properties.writeList(f.path(name), f.defaults.toArray, l)
                        }
                    }
                    catch {
                        case e: Exception =>
                            // Not left half made (e.g. a list could not be written): the
                            // properties file made by this Add is deleted (that file, held
                            // since: nothing else can be at its path), they can be added again.
                            // A list written is left: it is replaced if properties of this name
                            // are added again.
                            newFile.discard()
                            throw e
                    }
                    newFile.close()

                    // Loaded from what was written, not read again from the files (released
                    // now: another program could have them open meanwhile, e.g. scanning the
                    // exclusions file), as by a switch: the same settings, and the other keys of
                    // the file (e.g. the custom table) applied
                    val p = new Properties.SProperties
                    p.loadLines(lines)
                    onHook(selectProperties(name, p, lists.map(Right(_))))
                    None
                }
                catch {
                    case e: Exception => Some(e)
                }
            }
            err.foreach(e => Dialog.showError(owner, convLang("Add Properties"), e))
        }
    }

    // The selected properties (not Default) deleted, then Default selected. Default is read first:
    // if it cannot be (e.g. locked), these properties are not deleted (their settings would run as
    // Default, and be written again as these properties). From the settings dialog (owner).
    private def deleteProperties(owner: java.awt.Window): Unit = {
        val name = selectedProperties
        if (Dialog.confirm(owner, convLang("Delete these properties?"), s"${convLang("Properties")}: $name",
                           convLang("Delete"))) {
            val err: Option[(String, Throwable)] = {
                readProperties(DEFAULT_DEF) match {
                    case Left(e) => Some((convLang("The properties file could not be read"), e))
                    case Right(p) =>
                        try {
                            Properties.delete(name)
                            // Not an error if one cannot be: a list left without its properties is
                            // replaced if properties of this name are added again (addProperties)
                            programListFiles.foreach { f =>
                                try java.nio.file.Files.deleteIfExists(f.path(name))
                                catch { case e: Exception => logger.warn(s"delete ${f.ext}: $e") }
                            }
                            loadRead(DEFAULT_DEF, p)
                            None
                        }
                        catch {
                            case e: Exception => Some((convLang("Delete"), e))
                        }
                }
            }
            err.foreach { case (heading, e) => Dialog.showError(owner, heading, e) }
        }
    }

    // The settings of the selected properties back to their default values (defaultProp), except the
    // language: written into prop (the keys that are not settings stay, e.g. the custom accel table),
    // applied as a load does, and stored. The lists of programs back to their defaults too.
    private def resetToDefaults(): Unit = {
        onHook(setDefaults())
        storeProperties
        refreshSettingsDialog()
    }

    // The settings and the lists set to their defaults (resetToDefaults), not stored yet: on the
    // hook thread
    private def setDefaults(): Unit = {
        // prop has the values of the last load: the current settings first, or the language changed
        // since would be set back
        setSettings(prop)
        val keys = Seq(DataID.firstTrigger, DataID.accelMultiplier, DataID.processPriority,
                       DataID.targetVKCode, DataID.vhAdjusterMethod, DataID.notchSoundType) ++
                   BooleanNames ++ NumberNames
        keys.foreach(k => prop.setProperty(k, defaultProp.getProperty(k)))

        try {
            // No error of the keyboard hook: it is off by default, only removed
            applyProperties()
        }
        catch {
            case e: Exception => logger.warn(s"reset: $e")
        }
        // All the settings written (not only those changed in W10Wheel: one edited in the file and
        // not reloaded would stay), the other lines of the file kept. Not the custom table, which is
        // kept (not a setting reset): written only if it has been set since it was stored, else the
        // lines of the file stay (e.g. edited there and not reloaded).
        val stored = new Properties.SProperties
        CustomTableKeys.foreach(k => storedSettings.getOption(k).foreach(v => stored.setProperty(k, v)))
        storedSettings = stored
        // The lists of programs back to their defaults (no program excluded): their files deleted,
        // also if a list was as its defaults (the file may have been made since it was read)
        programListFiles.foreach { f =>
            f.setLines(f.defaults)
            f.rewrite = true
        }
    }

    private def resetSettings(owner: java.awt.Window): Unit = {
        val text = s"${convLang("The language and the custom table are kept.")}\n${convLang("Properties")}: ${shownPropertiesName(selectedProperties)}"
        if (Dialog.confirm(owner, convLang("Reset all the settings to their defaults?"), text,
                           convLang("Reset to defaults")))
            resetToDefaults()
    }

    // At startup, before the lock and the load (W10Wheel.main): the file of the selected properties
    // read for the language of the dialogs shown before the load and for adminCheck (None if it
    // cannot be read: the load tells why)
    private var startupProps: Option[Properties.SProperties] = None

    def readStartupProperties(): Unit = {
        // The settings are still the default values (see saveDefaultsOnce)
        saveDefaultsOnce()
        startupProps = readProperties(selectedProperties).toOption
        startupProps.flatMap(_.getOption(DataID.uiLanguage)).foreach(lang =>
            if (lang == DataID.English || lang == DataID.Japanese) uiLanguage = lang)
    }

    // Whether to ask at startup to restart as administrator: true if missing or invalid (the default)
    def isAdminCheckAtStartup: Boolean =
        startupProps.flatMap(_.getOption(DataID.adminCheck)).forall(s => !s.equalsIgnoreCase("false"))

    // Do not ask again (at startup, before the load): adminCheck false written in the file of the
    // selected properties at once, its other lines kept. A new file of Default has all the settings,
    // as at a first store (their default values). That of other properties, deleted during the
    // question, is not written again (see storeProperties): the load after it fails, and tells it.
    // Not stored then, nor if the file cannot be written: asked again at the next startup.
    def storeNoAdminCheck(): Unit = storeLock.synchronized {
        try {
            val path = getSelectedPropertiesPath
            if (java.nio.file.Files.exists(path)) {
                val file = new Properties.SProperties
                file.setBoolean(DataID.adminCheck, false)
                file.update(path, List(DataID.adminCheck))
            }
            else if (selectedProperties == DEFAULT_DEF) {
                val file = currentSettings
                file.setBoolean(DataID.adminCheck, false)
                file.store(path)
            }
        }
        catch {
            case e: Exception => logger.warn(s"storeNoAdminCheck: $e")
        }
    }

    // Set while UAC is answered (on the Swing thread; read by isSwitchBlocked on any): the button is grayed (pressed again, it would
    // start a second instance as administrator, which would wait for the lock and then fail)
    @volatile private var restarting = false

    // The dialogs that show the restart (grayed while restarting)
    private def refreshRestart(): Unit = {
        refreshSettingsLater()
        refreshDeviceDialog()
    }

    // From the settings dialog or the dialog of the devices (owner; openArg: the dialog to open
    // again, Admin.OPEN_SETTINGS_ARG or OPEN_REMAPPING_ARG): W10Wheel started as administrator (with the
    // dialog opened again), then this one exits as by Exit (the hooks removed, the lock released: the
    // new one waits for it). The properties are stored before it starts. UAC is waited for on another thread: the
    // dialog is not frozen meanwhile.
    private def restartAsAdmin(owner: java.awt.Window, openArg: String): Unit = {
        if (!restarting) {
            restarting = true
            refreshRestart()
            // A number being typed in the settings dialog, or a change waiting to be stored, is set
            // first (also from the dialog of the devices: the settings dialog's buttons set it
            // before they act)
            commitSettingsDialog()
            // Stored before the new instance starts: it loads them once this one has exited (no
            // store at exit). If some could not be (e.g. a read-only file), the new one would load
            // the file without them: asked as when switching.
            val unstored = storeAndCheckUnstored(withDevices = true)
            val go = !unstored || {
                Dialog.confirm(owner, convLang("The changes could not be saved"),
                               whyUnstored(withDevices = true) + convLang("Restarting loses the changes that could not be saved."),
                               convLang("Restart as administrator"))
            }

            if (!go) {
                restarting = false
                refreshRestart()
            }
            else {
                val name = selectedProperties
                val t = new Thread(() => {
                    val res = Admin.startAsAdmin(name, Some(openArg))
                    javax.swing.SwingUtilities.invokeLater(() => res match {
                        case Admin.AdminStart.Started => exitAction()
                        case Admin.AdminStart.Canceled =>
                            restarting = false
                            refreshRestart()
                        case Admin.AdminStart.Failed(e) =>
                            restarting = false
                            refreshRestart()
                            Dialog.showError(owner, convLang("Restart as administrator"), e)
                    })
                }, "W10Wheel restart as administrator")
                t.setDaemon(true)
                t.start()
            }
        }
    }

    // The auto start (AutoStart) as shown in the General page: read when the settings dialog is
    // activated (shown, or back from another window: it may have been changed in Task Scheduler)
    // and after a change, not at each refresh (Task Scheduler is asked, some milliseconds); on the
    // thread of AutoStart, not to stop the dialog. Not read when W10Wheel is not running as
    // administrator (nothing can be changed then, and the task may not be readable), nor without
    // its launcher (e.g. sbt run: no W10Wheel.exe to register). On the Swing thread.
    private var autoStartStatus: Option[scala.util.Try[AutoStart.Status]] = None

    // The state compared: an error as any error (its exception is new each time)
    private def autoStartKey(status: Option[scala.util.Try[AutoStart.Status]]): Option[Option[AutoStart.Status]] =
        status.map(_.toOption)

    // The state as the dialog last showed it (autoStartNote, at each refresh): compared to what is
    // read, the dialog refreshed only if it does not show it
    private var autoStartShown: Option[Option[AutoStart.Status]] = None

    // What the switch was turned to, shown until the state is read again after it (the search of the
    // other auto starts, a second or so, the questions, the read): it does not go back meanwhile,
    // and is grayed (turned again before the read, it would ask about a state that is not the one)
    private var autoStartTurning: Option[Boolean] = None

    private def turnAutoStart(owner: java.awt.Window, on: Boolean): Unit = {
        autoStartTurning = Some(on)
        Option(settingsDialog).foreach(_.refreshValues())
        if (on) registerAutoStart(owner) else unregisterAutoStart(owner)
    }

    private def autoStartExe: Option[String] =
        Admin.appPath.filter(_ => Admin.isAdmin)

    private def canChangeAutoStart: Boolean =
        autoStartExe.isDefined && !restarting && autoStartTurning.isEmpty

    private def refreshIfAutoStartNotShown(): Unit =
        if (autoStartKey(autoStartStatus) != autoStartShown) Option(settingsDialog).foreach(_.refreshValues())

    // Read again (later), and the dialog refreshed if it does not show it. turned: at the end of
    // turning the switch (registerAutoStart, unregisterAutoStart), which then shows the state again;
    // not by the other reads meanwhile (e.g. the dialog activated between two questions).
    private def readAutoStartStatus(turned: Boolean = false): Unit = {
        def refresh(): Unit =
            if (turned) {
                autoStartTurning = None
                Option(settingsDialog).foreach(_.refreshValues())
            }
            else refreshIfAutoStartNotShown()
        autoStartExe match {
            case None =>
                autoStartStatus = None
                refresh()
            case Some(exe) =>
                AutoStart.inBackground(AutoStart.getStatus(exe))(res => javax.swing.SwingUtilities.invokeLater(() => {
                    res.failed.foreach(e => logger.warn(s"readAutoStartStatus: $e"))
                    autoStartStatus = Some(res)
                    refresh()
                }))
        }
    }

    // Registered for this program and started at sign-in (else turning it on repairs or updates it)
    // Not until it is read (e.g. the dialog just shown): the switch would be off a moment, also when
    // it is registered
    private def isAutoStartRead: Boolean =
        autoStartStatus.isDefined

    private def isAutoStartHere: Boolean =
        autoStartStatus.exists(_.toOption.contains(AutoStart.Status.Registered))

    // The note under the switch, only when needed: the state is told by the switch (on while
    // registered here). Why the switch is grayed first (not administrator: the state is not read),
    // else a warning.
    private def autoStartNote(): Option[(NoteKind, String)] = {
        // Called at each refresh: what the dialog shows now (refreshIfAutoStartNotShown)
        autoStartShown = autoStartKey(autoStartStatus)
        val note = autoStartStatus match {
            case _ if !Admin.isAdmin => Some((NoteKind.Info, "Available when W10Wheel is running as administrator"))
            case Some(scala.util.Success(AutoStart.Status.OtherW10Wheel(_))) =>
                Some((NoteKind.Warning, "Registered for another W10Wheel.exe (turned on, it is replaced)"))
            case Some(scala.util.Success(AutoStart.Status.Disabled)) =>
                Some((NoteKind.Warning, "Disabled in Task Scheduler (turned on, it is enabled)"))
            case Some(scala.util.Success(AutoStart.Status.Changed)) =>
                Some((NoteKind.Warning, "Changed in Task Scheduler (turned on, it is repaired)"))
            case Some(scala.util.Failure(_)) => Some((NoteKind.Warning, "The task could not be read"))
            case _ => None
        }
        note.map((kind, text) => (kind, convLang(text)))
    }

    // The other auto starts of W10Wheel found, before the confirmation of the registration (a box of
    // its own: a warning, apart from what is registered), deleted as soon as Delete is pressed (the
    // user has confirmed it). True if they are all deleted. Not registered without deleting them:
    // W10Wheel would be started twice at sign-in (the second one only fails, as a double launch). If
    // some cannot be deleted, it is told and nothing is registered (Register again lists those left).
    private def deleteExisting(owner: java.awt.Window, others: Seq[AutoStart.Found]): Boolean = {
        def kind(found: AutoStart.Found): String = {
            val all = AutoStart.isForAllUsers(found)
            found match {
                case _: AutoStart.Found.ScheduledTask => if (all) "Task Scheduler (all users)" else "Task Scheduler"
                case _: AutoStart.Found.Shortcut => if (all) "Startup folder (all users)" else "Startup folder"
                case _: AutoStart.Found.RunValue => if (all) "Registry (Run, all users)" else "Registry (Run)"
            }
        }
        val lines = others.map(f => s"${convLang(kind(f))}: ${AutoStart.location(f)}\n    ${AutoStart.command(f)}")
        if (Dialog.confirm(owner, convLang("Existing auto starts were found"),
                           convLang("W10Wheel cannot run twice: the existing ones are deleted.") + "\n\n" + lines.mkString("\n"),
                           convLang("Delete"))) {
            val failed = others.flatMap(f => {
                try {
                    AutoStart.delete(f)
                    None
                }
                catch {
                    case e: Exception =>
                        logger.warn(s"deleteExisting: $e")
                        Some(s"${AutoStart.location(f)}: ${AutoStart.errorMessage(e)}")
                }
            })
            if (failed.nonEmpty)
                Dialog.showError(owner, convLang("Some auto starts could not be deleted"), new Exception(failed.mkString("\n")))
            failed.isEmpty
        }
        else false
    }

    // Registered for this program (a task of Task Scheduler) after a confirmation. The other auto
    // starts of W10Wheel are searched first (a second or so, the switch grayed meanwhile): if any,
    // they are deleted before (deleteExisting). The state is read again with them: the
    // confirmation says what it does as it is now (e.g. a replacement, after a read that failed).
    private def registerAutoStart(owner: java.awt.Window): Unit = autoStartExe.foreach(exe => {
        owner.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.WAIT_CURSOR))
        // Not searched if it is not needed (a second or so): the state could not be read (the
        // registration stops), or it is registered here now (nothing to do)
        val read = () => {
            val status = scala.util.Try(AutoStart.getStatus(exe))
            val others = status.flatMap {
                case AutoStart.Status.Registered => scala.util.Success(Nil)
                case _ => scala.util.Try(AutoStart.findOthers())
            }
            (status, others)
        }
        AutoStart.inBackground(read())(res => javax.swing.SwingUtilities.invokeLater(() => {
            owner.setCursor(java.awt.Cursor.getDefaultCursor)
            res.foreach((status, _) => autoStartStatus = Some(status))
            Option(settingsDialog).foreach(_.refreshValues())
            // Either not read: what Register would do cannot be told (e.g. replace the task of
            // another W10Wheel), nor which ones would start W10Wheel twice. Stopped before deleting
            // or confirming anything; the switch can be turned on again, to try again.
            val found = res.flatMap((status, others) => status.flatMap(_ => others))
            found.failed.foreach(e => logger.warn(s"registerAutoStart: $e"))
            // Closed meanwhile (e.g. Esc after turning it on): no box after the dialog has gone. Not if
            // it is registered here now (e.g. by another W10Wheel meanwhile): nothing to do.
            if (owner.isVisible) found match {
                case scala.util.Failure(e) =>
                    Dialog.showError(owner, convLang("The auto start could not be registered"), new Exception(AutoStart.errorMessage(e)))
                case scala.util.Success(others) =>
                    if (!isAutoStartHere) confirmRegister(owner, exe, others)
            }
            // The switch shows the state again
            readAutoStartStatus(turned = true)
        }))
    })

    // The rest of registerAutoStart, once the other auto starts are found (others): it reads the
    // state again after it
    private def confirmRegister(owner: java.awt.Window, exe: String, others: Seq[AutoStart.Found]): Unit = {
        // Registered for another W10Wheel.exe (e.g. W10Wheel.NET, or a copy in another folder): the
        // task is the same (taskName), replaced by the registration. Said as a replacement, with
        // what it runs now before this program (not among the existing ones to be deleted: nothing
        // is left to start W10Wheel twice). A task changed to run another program is Changed:
        // repaired, as a registration.
        val replaced = autoStartStatus match {
            case Some(scala.util.Success(AutoStart.Status.OtherW10Wheel(program))) => Some(program)
            case _ => None
        }
        val (intro, current) = replaced match {
            case Some(program) =>
                (convLang("The auto start registered for another W10Wheel.exe is replaced with this program.") + "\n",
                 s"${convLang("Registered now")}: $program\n")
            case None => ("", "")
        }
        // Not needed if the program is in Program Files already (only the administrators can change it)
        val folderNote =
            if (AutoStart.isInProgramFiles(exe)) ""
            else "\n\n" + convLang("It starts without the confirmation of User Account Control: a folder that only administrators can change, such as Program Files, is recommended.")
        val text =
            s"$intro${convLang("W10Wheel starts as administrator when this user signs in (a task of Task Scheduler).")}\n\n" +
            s"$current${convLang("Program")}: $exe\n${convLang("User")}: ${AutoStart.shortUserName}$folderNote"
        val (heading, action) =
            if (replaced.isDefined) ("Replace the auto start?", "Replace")
            else ("Register the auto start?", "Register")
        val shield = SettingsUI.shieldIcon(32)
        if ((others.isEmpty || deleteExisting(owner, others)) &&
            Dialog.confirm(owner, convLang(heading), text, convLang(action), shield)) {
            try AutoStart.register(exe)
            catch {
                case e: Exception =>
                    Dialog.showError(owner, convLang("The auto start could not be registered"), new Exception(AutoStart.errorMessage(e)))
            }
        }
    }

    // The task of W10Wheel deleted after a confirmation (the other auto starts are left as they
    // are). The state read again also if it is canceled: the switch shows it.
    private def unregisterAutoStart(owner: java.awt.Window): Unit = {
        if (Dialog.confirm(owner, convLang("Unregister the auto start?"),
                           convLang("The task of W10Wheel is deleted from Task Scheduler: W10Wheel is no longer started at sign-in."),
                           convLang("Unregister"))) {
            try AutoStart.unregister()
            catch {
                case e: Exception =>
                    Dialog.showError(owner, convLang("The auto start could not be unregistered"), new Exception(AutoStart.errorMessage(e)))
            }
        }
        readAutoStartStatus(turned = true)
    }

    // Modal to owner (the settings dialog, null if it is not shown), on the Swing thread. The settings
    // of the selected properties are stored first, with a number being typed in the dialog and the
    // changes waiting in it (after the switch they would go to the other properties): if some could
    // not be (e.g. a read-only file, or properties not loaded), switching loses them, which is asked.
    // The properties switched to are loaded only if they can be read: else nothing changes, and why
    // is shown. Not switched if Exit is asked during the question.
    private def switchProperties(owner: java.awt.Window, name: String): Unit = {
        commitSettingsDialog()
        val unstored = storeAndCheckUnstored(withDevices = false)

        val go = !unstored || holdingSwitch {
            Dialog.confirm(owner, convLang("The changes could not be saved"),
                           whyUnstored(withDevices = false) + convLang("Switching loses the changes that could not be saved."), convLang("Switch"))
        }

        if (!go || isExitRequested)
            // The current properties selected again in the list
            refreshSettingsDialog()
        else {
            val err = readProperties(name) match {
                case Right(p) => loadRead(name, p); None
                case Left(e) => Some(e)
            }
            err.foreach(e => {
                refreshSettingsDialog()
                holdingSwitch(Dialog.showError(owner, convLang("The properties file could not be read"), e))
            })
        }
    }

    // The properties switched from outside the settings dialog, to a name of the list
    // (Properties.findListed), on the Swing thread. Not the selected ones: their file is not read
    // again (Reload does).
    def switchPropertiesTo(name: String): Unit =
        if (!isExitRequested && !isSwitchBlocked && name != selectedProperties)
            switchProperties(shownFrames.find(f => Option(settingsDialog).exists(_.frame eq f)).orNull, name)

    // Not None: it is Mouse unchecked in the settings dialog
    private val triggerItems = Seq(
        DataID.LR -> s"${DataID.LR} (Left <<-->> Right)",
        DataID.Left -> s"${DataID.Left} (Left -->> Right)",
        DataID.Right -> s"${DataID.Right} (Right -->> Left)",
        DataID.Middle -> DataID.Middle, DataID.X1 -> DataID.X1, DataID.X2 -> DataID.X2,
        DataID.LeftDrag -> DataID.LeftDrag, DataID.RightDrag -> DataID.RightDrag,
        DataID.MiddleDrag -> DataID.MiddleDrag, DataID.X1Drag -> DataID.X1Drag, DataID.X2Drag -> DataID.X2Drag,
        DataID.LX1 -> s"${DataID.LX1} (Left <<-->> X1)", DataID.LX2 -> s"${DataID.LX2} (Left <<-->> X2)",
        DataID.RX1 -> s"${DataID.RX1} (Right <<-->> X1)", DataID.RX2 -> s"${DataID.RX2} (Right <<-->> X2)")

    // The mouse trigger shown in the settings dialog: the last one while it is None
    private def getShownMouseTrigger: Trigger =
        if (firstTrigger.isNone) lastMouseTrigger else firstTrigger

    // Not None: Keyboard unchecked turns the keyboard trigger off. (None, no trigger key, is still
    // read from the properties: the dialog then shows no key, and the keyboard hook is not installed.)
    private val keyboardItems = Seq(
        DataID.VK_TAB -> " (Tab)", DataID.VK_PAUSE -> " (Pause)", DataID.VK_CAPITAL -> " (Caps Lock)",
        DataID.VK_CONVERT -> " (Henkan)", DataID.VK_NONCONVERT -> " (Muhenkan)",
        DataID.VK_PRIOR -> " (Page Up)", DataID.VK_NEXT -> " (Page Down)", DataID.VK_END -> " (End)",
        DataID.VK_HOME -> " (Home)", DataID.VK_SNAPSHOT -> " (Print Screen)", DataID.VK_INSERT -> " (Insert)",
        DataID.VK_DELETE -> " (Delete)", DataID.VK_LWIN -> " (Left Windows)", DataID.VK_RWIN -> " (Right Windows)",
        DataID.VK_APPS -> " (Application)", DataID.VK_NUMLOCK -> " (Number Lock)", DataID.VK_SCROLL -> " (Scroll Lock)",
        DataID.VK_LSHIFT -> " (Left Shift)", DataID.VK_RSHIFT -> " (Right Shift)",
        DataID.VK_LCONTROL -> " (Left Ctrl)", DataID.VK_RCONTROL -> " (Right Ctrl)",
        DataID.VK_LMENU -> " (Left Alt)", DataID.VK_RMENU -> " (Right Alt)"
    ).map { case (id, name) => id -> (id + name) }

    private val accelItems = Seq(
        DataID.M5 -> s"${DataID.M5} (1.0 ... 4.8)", DataID.M6 -> s"${DataID.M6} (1.2 ... 5.8)",
        DataID.M7 -> s"${DataID.M7} (1.4 ... 6.7)", DataID.M8 -> s"${DataID.M8} (1.6 ... 7.7)",
        DataID.M9 -> s"${DataID.M9} (1.8 ... 8.7)")

    // The labels of the numbers (their names in the properties file are in the tooltips)
    private def numberLabel(id: String) = id match {
        case DataID.pollTimeout => "Simultaneous press time"
        case DataID.scrollLocktime => "Scroll mode lock time"
        case DataID.verticalThreshold => "Vertical scroll threshold"
        case DataID.horizontalThreshold => "Horizontal scroll threshold"
        case DataID.verticalScrollSpeed => "Vertical scroll speed"
        case DataID.horizontalScrollSpeed => "Horizontal scroll speed"
        case DataID.wheelDelta => "Wheel delta"
        case DataID.vWheelMove => "Vertical move per notch"
        case DataID.hWheelMove => "Horizontal move per notch"
        case DataID.firstMinThreshold => "First direction threshold"
        case DataID.switchingThreshold => "Switching threshold"
        case DataID.notchSoundVolume => "Notch sound volume"
        case DataID.dragThreshold => "Drag threshold"
        case _ => id
    }

    // The ID of the custom table among the choices of the table (not a value of accelMultiplier)
    private val CustomTableItem = "Custom"

    // The custom table edited in a dialog over the settings dialog: started from the table of the
    // properties (its numbers as they are in the file if it is not valid, to be fixed), else from
    // the table chosen. Set by OK, chosen (it is made to be used), and stored as the other settings.
    // On the Swing thread.
    private def editCustomTable(dialog: SettingsDialog): Unit = {
        def texts(t: Array[Int], m: Array[Double]) =
            (t.map(_.toString), m.map(CustomTableDialog.multiplierText))
        val initial = customTableState match {
            case CustomTableState.Loaded(t, m) => texts(t, m)
            case CustomTableState.Invalid(_) =>
                def raw(key: String) = try prop.getArray(key) catch { case _: NoSuchElementException => Array.empty[String] }
                (raw(DataID.customAccelThreshold), raw(DataID.customAccelMultiplier))
            case CustomTableState.NotWritten => texts(Accel.TD, Accel.multiplier.dArray)
        }
        val tables = accelItems.map { case (id, text) => (text, Accel.TD, Accel.getMultiplier(id).dArray) }
        // As the file is checked (setCustomAccelOfProperty): the rows have both numbers
        def validate(t: Array[Int], m: Array[Double]): Option[String] = checkCustomTable(t, m).map {
            case CustomTableError.ThresholdsInvalid => "The thresholds must be ascending numbers of 0 or more"
            case CustomTableError.MultipliersInvalid => "The multipliers must be numbers of 0 or more"
            case CustomTableError.LengthsDiffer => "Not used: the numbers of thresholds and multipliers differ"
        }
        CustomTableDialog.ask(dialog.frame, convLang, convLang("Custom Table"), initial, tables, validate).foreach {
            case (t, m) =>
                onHook {
                    setCustomTable(t, m)
                    setBooleanOfName(DataID.customAccelTable, true)
                }
                storeProperties
                dialog.refreshValues()
        }
    }

    // The check for updates in the About page: a button, the page of the latest release opened beside
    // it (always shown: the search shows or hides a card as a whole), and the result in the same card
    // until the dialog is closed. current, fetch, post: as UpdateCheck.Checker.
    private[hooktest] def addUpdateCheck(dialog: SettingsDialog, page: SettingsPage, conv: String => String,
                                         current: UpdateCheck.Version, fetch: () => Option[UpdateCheck.Version],
                                         post: (() => Unit) => Unit): Unit = {
        import UpdateCheck.State
        val checker = new UpdateCheck.Checker(current, fetch, post, () => dialog.refreshLater())
        // Not grayed while checking: the focus would move to the next control
        page.addButton("Check for updates", () => checker.start(), tip = Some("Asks GitHub for the latest version"),
                       // Always this address, not one from the answer
                       links = Seq("Release page" -> (() => LATEST_RELEASE_URL)),
                       result = Some(() => checker.state match {
                           case State.NotChecked => None
                           case State.Checking => Some((NoteKind.Plain, conv("Checking for updates...")))
                           case State.NoNewer => Some((NoteKind.Info, conv("W10Wheel is up to date")))
                           case State.Newer(v) =>
                               Some((NoteKind.Info, java.text.MessageFormat.format(conv("Version {0} is available"), v.toString)))
                           case State.Failed => Some((NoteKind.Warning, conv("Could not check for updates")))
                       }))
        dialog.closed = () => checker.clear()
    }

    // The settings dialog (as in W10Wheel.NET). A change is applied and stored at once. Not for Pause
    // (in the tray menu): it is not stored.
    private def createSettingsDialog(): SettingsDialog = {
        val dialog = new SettingsDialog(convLang)
        val owner = dialog.frame
        // After the dialog has shown the settings depending on the change (e.g. Dragged Lock is shown for
        // a drag trigger only, the keyboard hook is off again if it could not be installed)
        dialog.changed = () => storeProperties

        def setBool(id: String): Boolean => Unit = b => onHook(setBooleanOfName(id, b))
        def getBool(id: String): () => Boolean = () => getBooleanOfName(id)

        // tip: the explanation of the setting (from the Readme), converted as the other texts; the
        // name of the setting in the properties file (id) is shown after it
        def addBool(page: SettingsPage, engText: String, id: String, tip: String): Unit =
            page.addCheck(engText, getBool(id), setBool(id), tip = Some(tip), key = Some(id))
        // A setting without a use (see Windows.initScroll): not shown if it depends on a setting of its
        // page (shownIf), which shows it when it is turned on or chosen; grayed if it depends on
        // something else (enabled: a setting of another page, not administrator), which a text of the
        // page tells. The options of a switch grayed (e.g. the accel table with Real Wheel Mode) are not
        // shown either.
        def addBoolIf(page: SettingsPage, engText: String, id: String, shownIf: () => Boolean, tip: String): Unit =
            page.addCheck(engText, getBool(id), setBool(id), shownIf = Some(shownIf), tip = Some(tip), key = Some(id))
        val always = () => true
        // The ranges of loadProperties
        def addNumberIf(page: SettingsPage, id: String, low: Int, up: Int, shownIf: () => Boolean,
                        enabled: () => Boolean, tip: String, unit: Option[String] = None): Unit =
            // Not a number typed before a load the dialog does not show yet: it would be stored over
            // the file just read (seen on the hook thread, which loads: not in the middle of one)
            page.addNumber(numberLabel(id), low, up, () => getNumberOfName(id),
                           n => onHook(if (!dialog.isLoadWaiting) setNumberOfName(id, n)),
                           enabled = Some(enabled), shownIf = Some(shownIf), unit = unit, tip = Some(tip), key = Some(id))
        def addTime(page: SettingsPage, id: String, low: Int, up: Int, shownIf: () => Boolean, tip: String): Unit =
            addNumberIf(page, id, low, up, shownIf, always, tip, Some("ms"))

        dialog.addPropertiesLabel("Properties")
        dialog.addPropertiesComboBox(
            () => propertiesNames.map(n => n -> shownPropertiesName(n)),
            name => name == selectedProperties,
            name => switchProperties(owner, name))
        dialog.addPropertiesButton("Add", () => addProperties(owner))
        dialog.addPropertiesButton("Delete", () => deleteProperties(owner),
                                   enabled = Some(() => selectedProperties != DEFAULT_DEF))
        dialog.addPropertiesButton("Open Dir", () => openPropertiesDir(), right = true)
        // The change waiting to be stored is dropped, and waits again if nothing could be loaded: not
        // stored at once (the file may still be locked)
        dialog.addPropertiesButton("Reload", () => if (!reloadFromDialog()) dialog.restorePending(),
                                   dropPending = true, right = true)
        dialog.addBottomButton("Reset to defaults", () => resetSettings(owner))
        // Instead of the hint that the changes are stored (storeStatus)
        dialog.status = () => storeStatus.map(text => (NoteKind.Warning, convLang(text)))
        // The task of the auto start read again: it may have been changed in Task Scheduler while the
        // dialog was not active (e.g. disabled). Refreshed only if it does not show it.
        dialog.activated = () => readAutoStartStatus()

        val general = dialog.addPage("General")
        // Each language by its own name (not translated): found by those who read only it
        general.addComboBox("Language", Seq(DataID.English -> "English", DataID.Japanese -> "日本語"),
                            id => id == getUILanguage, id => onHook(setUILanguage(id)),
                            tip = Some("The language of the menu and the dialogs"), key = Some(DataID.uiLanguage))
        general.addComboBox("Priority", Seq(DataID.High -> "High", DataID.AboveNormal -> "Above Normal", DataID.Normal -> "Normal"),
                            id => Windows.getPriority(id) == processPriority, id => onHook(setPriority(id)),
                            tip = Some("The priority of the process of W10Wheel"), key = Some(DataID.processPriority))
        general.addGap()
        // Not as administrator: said, and the restart offered (as at startup). Not without the
        // launcher (e.g. sbt run): grayed.
        if (!Admin.isAdmin) {
            general.addButton("Restart as administrator", () => restartAsAdmin(owner, Admin.OPEN_SETTINGS_ARG),
                              shield = true, enabled = Some(() => !restarting && Admin.canRestart),
                              tip = Some("Windows asks for permission (User Account Control)"),
                              warning = Some("W10Wheel is not running as administrator"))
        }
        addBool(general, "Ask to restart as administrator at startup", DataID.adminCheck,
                "Asked when W10Wheel is not running as administrator")
        // SessionEvents.scheduleReinstall
        addBool(general, "Install the hooks again after a resume or an unlock", DataID.reinstallHooks,
                "Helps prevent the triggers from stopping working after them")
        // The auto start: registered and unregistered as administrator only (the task runs with the
        // highest privileges)
        general.addGap()
        // A switch: on while registered for this program; turned on, registered (a task disabled,
        // changed or of another W10Wheel.exe repaired or replaced), turned off, unregistered
        general.addSwitch("Auto start", () => autoStartTurning.getOrElse(isAutoStartHere), on => turnAutoStart(owner, on),
                          enabled = Some(() => canChangeAutoStart && isAutoStartRead),
                          tip = Some("W10Wheel starts as administrator when you sign in, without the confirmation of User Account Control\nRegistered as a task of Task Scheduler"))
        general.addStatus(() => autoStartNote())

        val trigger = dialog.addPage("Trigger")
        // Mouse unchecked is the trigger None, as Keyboard unchecked is the keyboard hook off
        trigger.addCheckComboBox("Mouse", () => !isNoneTrigger,
                                 b => onHook(setTrigger(if (b) lastMouseTrigger.name else DataID.None)),
                                 "Mouse trigger", triggerItems, id => Mouse.getTrigger(id) == getShownMouseTrigger, id => onHook(setTrigger(id)),
                                 tip = Some("The mouse buttons that start scroll mode\nOff: no mouse trigger (the keyboard trigger only)"),
                                 key = Some(DataID.firstTrigger))
        trigger.addCheck("Send MiddleClick", getBool(DataID.sendMiddleClick), setBool(DataID.sendMiddleClick),
                         shownIf = Some(() => isSingleTrigger), indent = true,
                         tip = Some("The trigger pressed with Shift, Ctrl or Alt sends a middle click (Middle, X1, X2 only)"),
                         key = Some(DataID.sendMiddleClick))
        trigger.addCheck("Dragged Lock", getBool(DataID.draggedLock), setBool(DataID.draggedLock),
                         shownIf = Some(() => isDragTrigger), indent = true,
                         tip = Some("After a drag with a Drag trigger, scroll mode stays locked"),
                         key = Some(DataID.draggedLock))
        // The drag triggers only (EventHandler.passModifierKeys)
        def modifierCheck(text: String, id: String) = (text, getBool(id), setBool(id))
        trigger.addChecks("Not with",
                          Seq(modifierCheck("Shift", DataID.ignoreDragWithShift), modifierCheck("Ctrl", DataID.ignoreDragWithCtrl),
                              modifierCheck("Alt", DataID.ignoreDragWithAlt), modifierCheck("Win", DataID.ignoreDragWithWin)),
                          shownIf = Some(() => isDragTrigger), indent = true,
                          tip = Some("A Drag trigger pressed with a key checked is not a trigger: the button works as it is (e.g. Alt + right drag of another tool)"),
                          key = Some(Seq(DataID.ignoreDragWithShift, DataID.ignoreDragWithCtrl,
                                         DataID.ignoreDragWithAlt, DataID.ignoreDragWithWin).mkString(", ")))
        trigger.addCheckComboBox("Keyboard", () => isKeyboardTrigger, b => onHook {
                                     // Without a key (None, from old properties: not in the list), the
                                     // default key: Keyboard checked would do nothing
                                     if (b && isNoneTriggerKey) setTargetVKCode(DataID.VK_NONCONVERT)
                                     setBooleanOfName(DataID.keyboardHook, b)
                                     setKeyboardHookOf(b)
                                 },
                                 "Trigger key", keyboardItems, id => Keyboard.getVKCode(id) == targetVKCode, id => onHook(setTargetVKCode(id)),
                                 tip = Some("The key that starts scroll mode\nThe keys sent by other software (autofill, macros, key remapping tools) are not triggers"),
                                 key = Some(s"${DataID.keyboardHook}, ${DataID.targetVKCode}"))
        trigger.addGap()
        // The wait for the second button: the double triggers only (EventWaiter)
        addTime(trigger, DataID.pollTimeout, 50, 500, () => isDoubleTrigger,
                "How long the two-button triggers wait for the other button")
        // The lock by a quick release: not for the drag triggers (EventHandler.dragUp), but for the
        // keyboard trigger (KEventHandler.checkExitScrollUp)
        addTime(trigger, DataID.scrollLocktime, 150, 500,
                () => isSingleTrigger || isDoubleTrigger || isKeyboardTrigger,
                "A trigger released within this time locks scroll mode")
        // The drag triggers only (EventHandler.addDragMove)
        addNumberIf(trigger, DataID.dragThreshold, 0, 500, () => isDragTrigger, always,
                    "A move of a Drag trigger up to this is not a drag: it does not scroll, and its release sends a click")
        // Neither trigger: nothing starts scroll mode; or the mouse trigger takes a button mapped to Left
        // or Right: remapping is paused, or only the mapping of a device
        trigger.addStatus(() => {
            val message =
                if (isNoneTrigger && !isKeyboardTrigger) Some("Scrolling is disabled")
                else if (Host.isAdmin()) Remap.getPausedMessage.orElse(Remap.getDevicePausedMessage)
                else None
            message.map(msg => (NoteKind.Warning, convLang(msg)))
        }, inCard = false)

        // Whether a setting has a use (Windows.initScroll): in the scroll of all the programs, or in that of
        // one with settings of its own (e.g. the numbers of Real Wheel Mode, turned on for a program only).
        // f: whether a scroll with these settings uses it. Several conditions in one f: in the same scroll.
        // own: a setting that a program can have of its own, that of all is not used in its scroll then.
        def scrolls = {
            val common = commonScrollSettings
            (ProgramSettings.NoOverrides, common) +:
            programSettings.programs.map { case (_, own) => (own, common.withOverrides(own)) }
        }
        def usedIn(f: ProgramSettings.ScrollSettings => Boolean): () => Boolean =
            () => scrolls.exists { case (_, settings) => f(settings) }
        def commonUsedIn(own: ProgramSettings.Overrides => Option[Any])
                        (f: ProgramSettings.ScrollSettings => Boolean): () => Boolean =
            () => scrolls.exists { case (overrides, settings) => own(overrides).isEmpty && f(settings) }

        val scroll = dialog.addPage("Scroll")
        addBool(scroll, "Cursor Change", DataID.cursorChange, "Changes the cursor in scroll mode")
        addBool(scroll, "Horizontal Scroll", DataID.horizontalScroll, "Scrolls horizontally too\nDisable it if you do not use it")
        addBool(scroll, "Reverse Vertical Scroll", DataID.reverseScroll, "Reverses the direction of the vertical scroll")
        addBoolIf(scroll, "Reverse Horizontal Scroll", DataID.reverseHorizontalScroll, usedIn(_.horizontal),
                  "Reverses the direction of the horizontal scroll")
        addBool(scroll, "Swap Scroll (V.H)", DataID.swapScroll, "Swaps the vertical and the horizontal scroll")
        scroll.addGap()
        // Not with Real Wheel Mode (Windows.initScroll): a setting of another page, told by the note
        def addSpeed(id: String, shownIf: () => Boolean, enabled: () => Boolean, tip: String): Unit =
            scroll.addSlider(numberLabel(id), ProgramSettings.SPEED_LOW, ProgramSettings.SPEED_UP,
                             () => getNumberOfName(id), n => onHook(setNumberOfName(id, n)),
                             step = 10, unit = "%", enabled = Some(enabled), shownIf = Some(shownIf),
                             tip = Some(tip), key = Some(id))
        addSpeed(DataID.verticalScrollSpeed, always, commonUsedIn(_.verticalScrollSpeed)(!_.realWheel),
                 "Changes the speed of the vertical scroll")
        addSpeed(DataID.horizontalScrollSpeed, commonUsedIn(_.horizontalScrollSpeed)(_.horizontal),
                 commonUsedIn(_.horizontalScrollSpeed)(s => s.horizontal && !s.realWheel),
                 "Changes the speed of the horizontal scroll")
        scroll.addCheckSlider("Inertial Scroll", getBool(DataID.inertialScroll), setBool(DataID.inertialScroll),
                              "Strength", 1, 10, () => getNumberOfName(DataID.inertialScrollStrength),
                              n => onHook(setNumberOfName(DataID.inertialScrollStrength, n)),
                              // The strength also for a program with the inertia of its own
                              choiceShown = Some(usedIn(_.inertial)),
                              choiceEnabled = Some(usedIn(s => s.inertial && !s.realWheel)),
                              enabled = Some(commonUsedIn(_.inertialScroll)(!_.realWheel)),
                              tip = Some("Keeps scrolling after a flick of the ball"),
                              key = Some(s"${DataID.inertialScroll}, ${DataID.inertialScrollStrength}"))
        // Of the speeds and the inertial scroll: the search shows it with them only
        scroll.addNote("The scroll speed and Inertial Scroll are not used while Real Wheel Mode is enabled", settings = 3)
        scroll.addGap()
        // The thresholds of the standard scroll: not with VH Adjuster (Windows.initStdMode)
        addNumberIf(scroll, DataID.verticalThreshold, 0, 500, always, usedIn(!usesVhAdjuster(_)),
                    "A vertical move up to this does not scroll")
        addNumberIf(scroll, DataID.horizontalThreshold, 0, 500, usedIn(_.horizontal),
                    usedIn(s => s.horizontal && !usesVhAdjuster(s)),
                    "A horizontal move up to this does not scroll\nToo small, the vertical scroll becomes hard to use")
        // Of the thresholds: as the note above
        scroll.addNote("The thresholds are not used while VH Adjuster is enabled", settings = 2)

        // Not with Real Wheel Mode: its wheel events are not accelerated (Windows.sendRealVWheel)
        val accel = dialog.addPage("Accel Table")
        val accelUsed = usedIn(!_.realWheel)
        val customUsed = () => !Accel.customDisabled && Accel.customTable
        val accelOn = () => accelUsed() && Accel.table
        accel.addCheck("Enabled", getBool(DataID.accelTable), setBool(DataID.accelTable), enabled = Some(accelUsed),
                       tip = Some("Accelerates the scroll by the speed of the move, with the multipliers of the table"),
                       key = Some(DataID.accelTable))
        // The custom table is one of the choices of the table: chosen, it is used instead of the
        // multipliers (getAccelMultiplier), which are kept (customAccelTable and accelMultiplier stay
        // two settings, as in the files). Only a valid one can be chosen: if it is not (e.g. edited in
        // the file), the multipliers used are shown chosen.
        def isCurrentTable(id: String) =
            if (id == CustomTableItem) customUsed() else !customUsed() && id == Accel.multiplier.name
        def setTable(id: String): Unit = onHook {
            if (id == CustomTableItem)
                setBooleanOfName(DataID.customAccelTable, true)
            else {
                setAccelMultiplier(id)
                setBooleanOfName(DataID.customAccelTable, false)
            }
        }
        accel.addRadioButtons(accelItems :+ (CustomTableItem -> "Custom Table"), isCurrentTable, setTable,
                              shownIf = Some(accelOn),
                              tip = Some("The multipliers of the table"), key = Some(DataID.accelMultiplier),
                              itemEnabled = Some(id => id != CustomTableItem || !Accel.customDisabled),
                              itemTip = Some(id =>
                                  if (id == CustomTableItem)
                                      Some(("The table made with Edit... (only when it is valid)", DataID.customAccelTable))
                                  else None))
        // The custom table as read from the properties or set: why it cannot be chosen (a warning if
        // it is not valid, else a plain text: the info icon is for the note of the page), or its
        // range (the multipliers as the tables show them: 1.0)
        accel.addStatus(() => customTableState match {
            case CustomTableState.NotWritten => Some((NoteKind.Plain, convLang("Not made yet")))
            case CustomTableState.Invalid(why) => Some((NoteKind.Warning, convLang(why)))
            case CustomTableState.Loaded(t, m) =>
                val num = CustomTableDialog.multiplierText
                val args = Seq(t.length.toString, t.head.toString, t.last.toString, num(m.head), num(m.last))
                val text = java.text.MessageFormat.format(
                    convLang("Loaded: {0} steps (thresholds {1} ... {2}, multipliers {3} ... {4})"), args*)
                Some((NoteKind.Plain, text))
        }, indent = true)
        accel.addButton("Edit...", () => editCustomTable(dialog), shownIf = Some(accelOn),
                        tip = Some("Makes the custom table: the multiplier of each threshold of the move"), indent = true,
                        key = Some(s"${DataID.customAccelThreshold}, ${DataID.customAccelMultiplier}"))
        accel.addNote("Not used while Real Wheel Mode is enabled")

        val realWheel = dialog.addPage("Real Wheel Mode")
        addBool(realWheel, "Enabled", DataID.realWheelMode,
                "Scrolls as a real wheel does, a notch at a time\nThe accel table, the scroll speed and Inertial Scroll are not used")
        val realWheelUsed = usedIn(_.realWheel)
        realWheel.addGap()
        addNumberIf(realWheel, DataID.wheelDelta, 10, 500, realWheelUsed, always,
                    "The wheel value of a notch (a usual mouse sends 120)")
        addNumberIf(realWheel, DataID.vWheelMove, 10, 500, realWheelUsed, always,
                    "The vertical move made into a notch")
        // With Horizontal Scroll only (Windows.sendRealHWheel)
        addNumberIf(realWheel, DataID.hWheelMove, 10, 500, realWheelUsed, usedIn(s => s.realWheel && s.horizontal),
                    "The horizontal move made into a notch\nUsed when Horizontal Scroll is enabled")
        realWheel.addGap()
        addBoolIf(realWheel, "Quick first response", DataID.quickFirst, realWheelUsed,
                  "Sends the first notch whatever the move (else after half of the move)")
        addBoolIf(realWheel, "Quick turn response", DataID.quickTurn, realWheelUsed,
                  "Sends a notch at once when the move turns back, whatever the move")
        realWheel.addGap()
        // The vertical wheel only (Windows.sendRealVWheel). Checking it, choosing a sound or changing
        // the volume plays a click (NotchSound.preview), a drag of the volume at its end only.
        realWheel.addCheckComboBox("Notch Sound", getBool(DataID.notchSound),
                                   b => {
                                       setBool(DataID.notchSound)(b)
                                       if (b) NotchSound.preview()
                                   },
                                   "Sound", Seq(DataID.Ratchet -> "Ratchet", DataID.Click -> "Click", DataID.Plastic -> "Plastic"),
                                   id => NotchSound.getKindOfName(id) == NotchSound.getKind,
                                   id => {
                                       onHook(setNotchSoundType(id))
                                       NotchSound.preview()
                                   },
                                   shownIf = Some(realWheelUsed),
                                   tip = Some("Plays a click for each notch of the vertical wheel"),
                                   key = Some(s"${DataID.notchSound}, ${DataID.notchSoundType}"))
        realWheel.addSlider(numberLabel(DataID.notchSoundVolume), 1, 100, () => getNumberOfName(DataID.notchSoundVolume),
                            n => onHook(setNumberOfName(DataID.notchSoundVolume, n)),
                            chosen = () => NotchSound.preview(),
                            shownIf = Some(() => realWheelUsed() && NotchSound.isEnabled),
                            tip = Some("The volume of the notch sound (the volume mixer of Windows also sets it)"),
                            key = Some(DataID.notchSoundVolume))

        // Used with Horizontal Scroll only (usesVhAdjuster)
        val vhAdjusterUsed = usedIn(usesVhAdjuster)
        val vhAdjuster = dialog.addPage("VH Adjuster")
        vhAdjuster.addCheck("Enabled", getBool(DataID.vhAdjusterMode), setBool(DataID.vhAdjusterMode),
                            enabled = Some(usedIn(_.horizontal)),
                            tip = Some("Scrolls in one direction at a time, vertical or horizontal"),
                            key = Some(DataID.vhAdjusterMode))
        vhAdjuster.addRadioButtons(Seq(DataID.Fixed -> "Fixed", DataID.Switching -> "Switching"),
                                   id => getVhAdjusterMethod(id) == VHAdjuster.method, id => onHook(setVhAdjusterMethod(id)),
                                   shownIf = Some(vhAdjusterUsed),
                                   tip = Some("Fixed: the direction of the larger first move\nSwitching: also switched by a move above the switching threshold"),
                                   key = Some(DataID.vhAdjusterMethod))
        vhAdjuster.addGap()
        addBoolIf(vhAdjuster, "Prefer vertical first", DataID.firstPreferVertical, vhAdjusterUsed,
                  "The first direction prefers vertical")
        addNumberIf(vhAdjuster, DataID.firstMinThreshold, 1, 10, vhAdjusterUsed, always,
                    "The first direction is decided by a move above this (smaller moves are ignored)")
        // For Switching only (Windows.switchVHD)
        addNumberIf(vhAdjuster, DataID.switchingThreshold, 10, 500, () => vhAdjusterUsed() && isVhAdjusterSwitching, always,
                    "A move above this switches the direction (Switching)")
        vhAdjuster.addNote("Used when Horizontal Scroll is enabled")

        // A page of a list of programs, the same for each list with its texts: a heading (what the
        // list is for, to tell the pages apart at a glance), the list with Add from Window and
        // Browse (their dialogs titled windowsTitle and programsTitle) and Remove, tip on the
        // heading and the list. details: the settings of a program, under the list.
        def addListPage(title: String, heading: String, get: () => Seq[String], set: Seq[String] => Unit,
                        windowsTitle: String, programsTitle: String, tip: String,
                        details: Option[ListDetails] = None): Unit = {
            val page = dialog.addPage(title)
            page.addHeading(heading, tip = Some(tip))
            page.addList(get, items => onHook(set(items)),
                         Seq("Add from Window..." -> (() => askWindows(windowsTitle, owner)),
                             "Browse..." -> (() => askPrograms(programsTitle, owner))),
                         "Remove", isSameProgram, item => Apps.withCom(Apps.describeEntry(item)),
                         tip = Some(tip),
                         missingNote = Some("A warning icon: not found (e.g. uninstalled, or updated to another folder)"),
                         details = details)
        }
        def addProgramListPage(title: String, heading: String, list: ProgramList, windowsTitle: String,
                               programsTitle: String, tip: String): Unit =
            addListPage(title, heading, () => list.programs, list.setPrograms, windowsTitle, programsTitle, tip)

        addListPage("Program Settings", "Settings by Program", () => programSettings.programs.map(_._1),
                    entries => programSettings.setPrograms(ProgramSettings.withEntries(entries, programSettings.programs)),
                    "Select windows to add", "Select programs to add", PROGRAM_SETTINGS_TIP,
                    Some(new ListDetails(
                        (entry, described) => java.text.MessageFormat.format(convLang("Settings of {0}"),
                                                                             Apps.shortName(entry, described)),
                        "Select one program to change its settings", addProgramSettings)))
        addProgramListPage("Excluded Programs", "Scrolling Disabled", exclusions,
                           "Select windows to exclude", "Select programs to exclude", EXCLUDED_PROGRAMS_TIP)
        addProgramListPage("H-Scroll Compatibility", "Horizontal Scroll by Scroll Bar", hScrollPrograms,
                           "Select windows for H-Scroll Compatibility", "Select programs for H-Scroll Compatibility",
                           HSCROLL_PROGRAMS_TIP)

        // About, the last page (not a dialog of its own): the version, as administrator or not, the
        // Java runtime, the license and the links, the check for updates, and the libraries with
        // their licenses
        val about = dialog.addPage(AboutPage)
        about.addInfo(PROGRAM_NAME,
                      Seq("Version" -> (() => PROGRAM_VERSION),
                          "Running as administrator" -> (() => convLang(if (Admin.isAdmin) "Yes" else "No")),
                          "Java" -> (() => s"${System.getProperty("java.version")} (${System.getProperty("os.arch")})"),
                          "License" -> (() => "MIT")),
                      links = Seq("GitHub" -> (() => PROJECT_URL),
                                  "README" -> (() => Locale.readmeUrl(uiLanguage))))
        addUpdateCheck(dialog, about, convLang, UpdateCheck.currentVersion, () => UpdateCheck.fetchLatest(),
                       f => javax.swing.SwingUtilities.invokeLater(() => f()))
        about.addInfo("Libraries", Seq("Scala" -> (() => "Apache-2.0"),
                                       "Java Native Access (JNA)" -> (() => "Apache-2.0 / LGPL-2.1"),
                                       "FlatLaf" -> (() => "Apache-2.0")))

        dialog
    }

    // The settings of the program selected in the list (ProgramSettings): each as for all the programs (its
    // value told, e.g. On) or its own. Grayed and shown as on the page Scroll, by the settings that the
    // program has with those of all.
    private def addProgramSettings(page: SettingsPage, selected: () => Option[String]): Unit = {
        import ProgramSettings.{ Overrides, ScrollSettings }

        def own: Overrides =
            selected().map(ProgramSettings.find(_, programSettings.programs)).getOrElse(ProgramSettings.NoOverrides)
        def used: ScrollSettings = commonScrollSettings.withOverrides(own)
        def change(f: Overrides => Overrides): Unit =
            selected().foreach(entry => onHook {
                programSettings.setPrograms(ProgramSettings.update(entry, f, programSettings.programs))
            })
        val COMMON = "common"
        val OWN = "own"
        def commonText(value: String) = java.text.MessageFormat.format(convLang("Global setting ({0})"), value)
        def onOff(b: Boolean) = convLang(if (b) "On" else "Off")
        val notRealWheel = Some(() => !used.realWheel)

        def addSwitch(engText: String, id: String, common: ScrollSettings => Boolean, get: Overrides => Option[Boolean],
                      set: (Overrides, Option[Boolean]) => Overrides, enabled: Option[() => Boolean] = None): Unit = {
            val values = Seq(COMMON -> None, "on" -> Some(true), "off" -> Some(false))
            page.addChoice(engText,
                           values.map { case (choice, value) =>
                               choice -> (() => value.map(onOff).getOrElse(commonText(onOff(common(commonScrollSettings)))))
                           },
                           () => Seq(true, false).map(b => commonText(onOff(b))),
                           choice => values.contains(choice -> get(own)),
                           choice => values.find(_._1 == choice).foreach { case (_, value) => change(set(_, value)) },
                           enabled = enabled, key = Some(id))
        }
        def addSpeed(id: String, common: ScrollSettings => Int, get: Overrides => Option[Int],
                     set: (Overrides, Option[Int]) => Overrides, shownIf: Option[() => Boolean] = None): Unit = {
            def commonSpeed = common(commonScrollSettings)
            def text(n: Int) = commonText(s"$n%")
            page.addChoiceSlider(numberLabel(id),
                                 Seq(COMMON -> (() => text(commonSpeed)), OWN -> (() => convLang("Custom"))),
                                 () => Seq(text(ProgramSettings.SPEED_UP)),
                                 choice => choice == (if (get(own).isDefined) OWN else COMMON),
                                 // Its own first from that of all, kept if chosen again
                                 choice => change(o => set(o, Option.when(choice == OWN)(get(o).getOrElse(commonSpeed)))),
                                 "Speed", ProgramSettings.SPEED_LOW, ProgramSettings.SPEED_UP, 10, "%",
                                 () => get(own).getOrElse(commonSpeed), n => change(set(_, Some(n))),
                                 () => get(own).isDefined, enabled = notRealWheel, shownIf = shownIf, key = Some(id))
        }

        addSwitch("Horizontal Scroll", DataID.horizontalScroll, _.horizontal, _.horizontalScroll,
                  (o, v) => o.copy(horizontalScroll = v))
        addSpeed(DataID.verticalScrollSpeed, _.verticalSpeed, _.verticalScrollSpeed,
                 (o, v) => o.copy(verticalScrollSpeed = v))
        addSpeed(DataID.horizontalScrollSpeed, _.horizontalSpeed, _.horizontalScrollSpeed,
                 (o, v) => o.copy(horizontalScrollSpeed = v), shownIf = Some(() => used.horizontal))
        addSwitch("Inertial Scroll", DataID.inertialScroll, _.inertial, _.inertialScroll,
                  (o, v) => o.copy(inertialScroll = v), enabled = notRealWheel)
        page.addNote("The scroll speed and Inertial Scroll are not used while Real Wheel Mode is enabled", settings = 3)
        page.addGap()
        addSwitch("Real Wheel Mode", DataID.realWheelMode, _.realWheel, _.realWheelMode,
                  (o, v) => o.copy(realWheelMode = v))
    }

    private val AboutPage = "About"

    // From the tray menu: the settings dialog on its last page, About. On the Swing thread.
    def showAbout(): Unit =
        showSettingsDialog(Some(AboutPage))

    // The program (.exe) of a file chosen: its full path (normalized, as the list keeps it), a
    // shortcut the dialog has not taken for its target taken for it (through a shortcut to a
    // shortcut). None if it is not one (e.g. a shortcut to a document or to nothing, as a Store
    // app).
    private def programOf(file: java.io.File): Option[String] = {
        val fsv = javax.swing.filechooser.FileSystemView.getFileSystemView
        def isShortcut(f: java.io.File) = f.getName.toLowerCase(java.util.Locale.ROOT).endsWith(".lnk")
        def target(f: java.io.File, depth: Int): Option[java.io.File] = {
            if (!isShortcut(f))
                Some(f)
            else if (depth == 0)
                None
            else {
                // The shell only for a shortcut (not every program)
                try Option(fsv.getLinkLocation(f)).flatMap(target(_, depth - 1))
                catch {
                    case e: Exception =>
                        logger.warn(s"programOf: $f: $e")
                        None
                }
            }
        }
        target(file, 8)
            .filter(f => f.isFile && f.getName.toLowerCase(java.util.Locale.ROOT).endsWith(".exe"))
            .map(_.toPath.toAbsolutePath.normalize.toString)
    }

    private val PROGRAM_SETTINGS_TIP =
        "The programs that scroll with settings of their own\nJudged by the window under the cursor when the scroll starts"

    private val EXCLUDED_PROGRAMS_TIP =
        "The programs whose windows have scrolling disabled\nJudged by the window under the cursor when a trigger is pressed"

    private val HSCROLL_PROGRAMS_TIP =
        "The programs that do not scroll horizontally with the horizontal wheel (e.g. Explorer)\nThe horizontal scroll is sent to their scroll bars (WM_HSCROLL)"

    // The programs to add to a list chosen among the open windows (Apps.openWindows), in a dialog
    // titled title, modal to owner (the settings dialog): their entries, an app (UWP, or a packaged
    // program) by its AUMID, none if canceled
    private def askWindows(title: String, owner: java.awt.Frame): Seq[String] =
        OpenWindowsDialog.ask(owner, convLang, convLang(title), () => Apps.openWindows())

    // The programs to add to a list chosen in a file dialog titled title, modal to owner (the
    // settings dialog): their full paths, none if canceled. The dialog of Windows (SystemFileChooser
    // of FlatLaf, IFileOpenDialog): only the programs shown (and the shortcuts, as Windows shows
    // them), the filter not changed. A file chosen that is not a program anyway (e.g. its name
    // typed, or a shortcut to a document) is told and not added. A shortcut is taken for its target
    // by the dialog, and by programOf if it is not (e.g. by the dialog of Swing, used if that of
    // Windows cannot be).
    private def askPrograms(title: String, owner: java.awt.Frame): Seq[String] = {
        val chooser = new SystemFileChooser()
        chooser.setDialogTitle(convLang(title))
        chooser.setMultiSelectionEnabled(true)
        chooser.setAcceptAllFileFilterUsed(false)
        chooser.setFileFilter(new SystemFileChooser.FileNameExtensionFilter(convLang("Programs (*.exe)"), "exe"))
        // No switch meanwhile (isSwitchBlocked): Windows disables the settings dialog only while its
        // dialog is open, which it opens and closes on another thread, a little after and before
        val chosen = holdingSwitch {
            if (chooser.showOpenDialog(owner) == SystemFileChooser.APPROVE_OPTION) chooser.getSelectedFiles.toSeq
            else Seq.empty
        }

        val programs = chosen.map(f => f -> programOf(f))
        val others = programs.collect { case (f, None) => f.getAbsolutePath }
        // The first ones only: the message box would be taller than the screen (e.g. many
        // shortcuts to documents chosen)
        val shown = 10
        if (others.nonEmpty) {
            val more = others.size - shown
            val lines = others.take(shown) ++
                (if (more > 0) Seq(java.text.MessageFormat.format(convLang("... and {0} more"), more.toString)) else Seq.empty)
            Dialog.showWarning(owner, convLang("These files are not programs (.exe): they were not added"),
                               lines.mkString("\n"))
        }
        programs.flatMap(_._2).distinct
    }

    // The message boxes shown without an owner are modal to a dialog while it is shown: the one
    // focused, else the settings dialog, else the dialog of the devices
    private def setDialogOwner(): Unit =
        Dialog.setDefaultOwner(() => shownFrames.find(_.isFocused).orElse(shownFrames.headOption))

    // Not one minimized: Windows hides the windows it owns
    private def shownFrames: Seq[javax.swing.JFrame] =
        Seq(Option(settingsDialog).map(_.frame), Option(deviceDialog).map(_.frame)).flatten
            .filter(f => f.isVisible && (f.getExtendedState & java.awt.Frame.ICONIFIED) == 0)

    // From the tray menu, on the Swing thread
    // page: shown first (e.g. About), chosen before the dialog is shown (not after another one)
    def showSettingsDialog(page: Option[String] = None): Unit = {
        if (settingsDialog == null) {
            settingsDialog = createSettingsDialog()
            setDialogOwner()
        }
        page.foreach(settingsDialog.selectPage)
        settingsDialog.show()
        // Maybe changed outside W10Wheel since it was shown (e.g. in Task Scheduler): also when the
        // dialog is already active (show does not activate it again)
        readAutoStartStatus()
    }

    // From the tray menu, on the Swing thread
    def showDeviceDialog(): Unit =
        getDeviceDialog.show()

    // After a restart from its tab of the remapping (Admin.OPEN_REMAPPING_ARG), on the Swing thread
    def showRemapping(): Unit =
        getDeviceDialog.show(Some(DeviceDialog.Tab.Remapping))

    // Applied, or a device used for scrolling or not any more (stored at once): the trigger's status in
    // the settings dialog (paused or not) is shown again
    private def getDeviceDialog: DeviceDialog = {
        if (deviceDialog == null) {
            deviceDialog = new DeviceDialog(convLang, msg => Locale.convRemapTarget(getUILanguage, msg),
                                            () => Host.isAdmin(),
                                            owner => restartAsAdmin(owner, Admin.OPEN_REMAPPING_ARG),
                                            () => !restarting && Admin.canRestart,
                                            setScroll = (id, b) => {
                                                setDeviceScroll(id, b)
                                                DeviceSettings.store()
                                                refreshSettingsLater()
                                            },
                                            onApplied = () => refreshSettingsLater(),
                                            removeDevice = removeDevice)
            setDialogOwner()
        }
        deviceDialog
    }

    // On the Swing thread, at exit and before a restart as administrator: a number being typed, or a
    // change waiting to be stored, is set and stored (the dialog stores its changes itself: the exit
    // does not store)
    def commitSettingsDialog(): Unit =
        Option(settingsDialog).foreach(_.commitAll())

    // Exit (the tray menu, --sendExit, the Restart Manager: Windows): the message loop of the hook
    // thread ends, then W10Wheel exits (W10Wheel.main). From any thread, also before the loop (the
    // Restart Manager's close handled while starting: the loop ends at once, see HookThread.run).
    @volatile private var exitRequested = false
    def isExitRequested: Boolean = exitRequested

    def exitAction(): Unit = {
        exitRequested = true
        HookThread.quit()
    }

    private def isInvalidValue(e: Throwable) = e match {
        // NumberFormatException is an IllegalArgumentException (as toBoolean throws)
        case _: NoSuchElementException | _: IllegalArgumentException | _: scala.MatchError => true
        case _ => false
    }

    // Applies the value of name in prop. If it is missing or invalid, the default value is
    // applied instead: otherwise the value of the previous file would be kept (Reload,
    // switching properties).
    private def setOrDefault(name: String)(apply: Properties.SProperties => Unit): Unit = {
        try {
            apply(prop)
        }
        catch {
            case e if isInvalidValue(e) =>
                logger.warn(s"Invalid value: $name ($e): use default")
                apply(defaultProp)
        }
    }

    private def setNumberOfProperty(name: String, low: Int, up: Int): Unit = {
        setOrDefault(name)(p => {
            val n = p.getInt(name)
            if (n < low || n > up)
                throw new IllegalArgumentException(s"Number out of bounds: $name")

            setNumberOfName(name, n)
        })
    }

    private def setBooleanOfProperty(name: String): Unit = {
        setOrDefault(name)(p => setBooleanOfName(name, p.getBoolean(name)))
    }

    // Missing or invalid: as reverseScroll, set before (ReverseKeys)
    private def setReverseHorizontalOfProperty(): Unit = {
        val name = DataID.reverseHorizontalScroll
        val b = try prop.getBoolean(name) catch { case e if isInvalidValue(e) => isReverseVerticalScroll }
        setBooleanOfName(name, b)
    }

    private def setTrigger(s: String): Unit = {
        val res = Mouse.getTrigger(s)
        logger.debug("setTrigger: " + res.name);
        val changed = res != firstTrigger
        firstTrigger = res
        // A trigger that takes a button mapped to Left or Right pauses remapping
        Remap.setScrollTrigger(res)
        if (!res.isNone) lastMouseTrigger = res

        // With whether the trigger has changed (not on every properties load)
        EventHandler.changeTrigger(changed)
        // Its paused status
        if (changed) refreshDeviceDialog()
    }

    private def setStringOfProperty(name: String, setFunc: String => Unit): Unit = {
        setOrDefault(name)(p => setFunc(p.getString(name)))
    }

    private def setTriggerOfProperty: Unit = {
        setStringOfProperty(DataID.firstTrigger, setTrigger)
    }

    // The custom accel table as read from the properties, or as set in the settings dialog
    // (setCustomTable): shown there, and why it is not used
    private enum CustomTableState {
        case NotWritten
        case Invalid(why: String)
        case Loaded(threshold: Array[Int], multiplier: Array[Double])
    }

    @volatile private var customTableState: CustomTableState = CustomTableState.NotWritten

    // The keys of the custom table in the properties
    private val CustomTableKeys = List(DataID.customAccelThreshold, DataID.customAccelMultiplier)
    // reverseScroll was of both directions before reverseHorizontalScroll: a file without the
    // horizontal one has it as the vertical one (setReverseHorizontalOfProperty)
    private val ReverseKeys = List(DataID.reverseScroll, DataID.reverseHorizontalScroll)

    // Why a custom table cannot be used, as its lines are checked: the thresholds are looked up in
    // ascending order (Windows.getNearestIndex), and a multiplier that is not a number (NaN,
    // Infinity: parsed without error) would make the delta invalid
    private[hooktest] enum CustomTableError {
        case LengthsDiffer, ThresholdsInvalid, MultipliersInvalid
    }

    private[hooktest] def checkCustomTable(thresholds: Array[Int], multipliers: Array[Double]): Option[CustomTableError] = {
        val isAscending = thresholds.sliding(2).forall(p => p.length < 2 || p(0) < p(1))
        if (thresholds.length != multipliers.length) Some(CustomTableError.LengthsDiffer)
        else if (!(thresholds.forall(_ >= 0) && isAscending)) Some(CustomTableError.ThresholdsInvalid)
        else if (!multipliers.forall(d => java.lang.Double.isFinite(d) && d >= 0.0)) Some(CustomTableError.MultipliersInvalid)
        else None
    }

    // The custom table as written in the file: numbers separated by ", " (as in the Readme), a
    // multiplier as the settings dialog shows it (CustomTableDialog.multiplierText)
    private[hooktest] def formatCustomTable(thresholds: Array[Int], multipliers: Array[Double]): (String, String) =
        (thresholds.mkString(", "), multipliers.map(CustomTableDialog.multiplierText).mkString(", "))

    private def setCustomAccelOfProperty: Unit = {
        // Without a valid custom table in this file, do not keep the table of the previous file
        Accel.customDisabled = true
        customTableState = CustomTableState.NotWritten

        val hasT = prop.containsKey(DataID.customAccelThreshold)
        val hasM = prop.containsKey(DataID.customAccelMultiplier)
        if (hasT != hasM)
            customTableState = CustomTableState.Invalid("Not used: customAccelThreshold and customAccelMultiplier are both needed")
        else if (hasT) {
            try {
                val cat = prop.getIntArray(DataID.customAccelThreshold)
                val cam = prop.getDoubleArray(DataID.customAccelMultiplier)

                checkCustomTable(cat, cam) match {
                    case _ if cat.length == 0 && cam.length == 0 =>
                        // Written without values (e.g. customAccelThreshold=,): shown as not written
                        // (the state set above), not as numbers that differ
                        ()
                    case Some(CustomTableError.LengthsDiffer) =>
                        customTableState = CustomTableState.Invalid("Not used: the numbers of thresholds and multipliers differ")
                    case Some(CustomTableError.ThresholdsInvalid) =>
                        customTableState = CustomTableState.Invalid("Not used: the thresholds must be ascending numbers of 0 or more")
                    case Some(CustomTableError.MultipliersInvalid) =>
                        customTableState = CustomTableState.Invalid("Not used: the multipliers must be numbers of 0 or more")
                    case None =>
                        logger.debug(s"customAccelThreshold: ${cat.toList}")
                        logger.debug(s"customAccelMultiplier: ${cam.toList}")

                        Accel.customThreshold = cat
                        Accel.customMultiplier = cam
                        Accel.customDisabled = false
                        customTableState = CustomTableState.Loaded(cat, cam)
                }
            }
            catch {
                case e: NoSuchElementException =>
                    logger.debug(s"Not found: ${e.getMessage}")
                case e: NumberFormatException =>
                    logger.warn(s"Parse error: ${e.getMessage}")
                    customTableState = CustomTableState.Invalid("Not used: a value is not a number")
            }
        }
    }

    // The custom table set in the settings dialog (valid: checked there), in prop as its lines are
    // read, and applied as a load applies them: then stored with the settings (setSettings). On the
    // hook thread.
    private def setCustomTable(thresholds: Array[Int], multipliers: Array[Double]): Unit = {
        val (ts, ms) = formatCustomTable(thresholds, multipliers)
        prop.setProperty(DataID.customAccelThreshold, ts)
        prop.setProperty(DataID.customAccelMultiplier, ms)
        setCustomAccelOfProperty
    }

    private def setAccelOfProperty: Unit = {
        setStringOfProperty(DataID.accelMultiplier, setAccelMultiplier)
    }

    private def setPriorityOfProperty: Unit = {
        setStringOfProperty(DataID.processPriority, setPriority)
    }

    private def setVKCodeOfProperty: Unit = {
        setStringOfProperty(DataID.targetVKCode, setTargetVKCode)
    }
    
    private def setVhAdjusterMethodOfProperty: Unit = {
        setStringOfProperty(DataID.vhAdjusterMethod, setVhAdjusterMethod)
    }
    
    private def setNotchSoundTypeOfProperty: Unit = {
        setStringOfProperty(DataID.notchSoundType, setNotchSoundType)
    }

    private def setUILanguageOfProperty: Unit = {
        setStringOfProperty(DataID.uiLanguage, lang => {
            // Only the languages of the Language menu
            if (lang != DataID.English && lang != DataID.Japanese)
                throw new IllegalArgumentException(s"Unknown language: $lang")

            setUILanguage(lang)
        })
    }

    private val prop = new Properties.SProperties

    // The settings before the first load (the default values), written as in a properties file
    private val defaultProp = new Properties.SProperties

    // Write the settings to p. The custom accel table too, if it is valid: its lines as they were
    // read are not written again (the same numbers, as at the load: storedSettings), only when it is
    // set (setCustomTable). Not valid or not written: the lines of the file stay as they are.
    private def setSettings(p: Properties.SProperties): Unit = {
        val set = (n: String, v: String) => p.setProperty(n, v)

        set(DataID.firstTrigger, firstTrigger.name)
        set(DataID.accelMultiplier, Accel.multiplier.name)
        set(DataID.processPriority, processPriority.name)
        set(DataID.targetVKCode, Keyboard.getName(targetVKCode))
        set(DataID.vhAdjusterMethod, VHAdjuster.method.name)
        set(DataID.uiLanguage, this.uiLanguage)
        set(DataID.notchSoundType, NotchSound.getKind.name)

        BooleanNames.foreach(n => p.setBoolean(n, getBooleanOfName(n)))
        NumberNames.foreach(n => p.setInt(n, getNumberOfName(n)))

        customTableState match {
            case CustomTableState.Loaded(t, m) =>
                val (ts, ms) = formatCustomTable(t, m)
                set(DataID.customAccelThreshold, ts)
                set(DataID.customAccelMultiplier, ms)
            case _ => ()
        }
    }

    private def getSelectedPropertiesPath =
        Properties.getPath(selectedProperties)

    // What is known of a file of the properties (the settings, or their excluded programs): whether
    // it has been read (loaded: its changes are stored), and why it could not be read, or written,
    // the last time. Not one of loaded or not: a Reload that fails leaves the properties loaded
    // (still stored) with its error, and the excluded programs not read at a Reload keep their
    // store's error.
    private class FileState {
        @volatile var loaded = false
        @volatile var loadError: Option[Throwable] = None
        @volatile var storeError: Option[Throwable] = None

        // Why its changes are not stored: the store's error, else the load's
        def unstoredReason: Option[Throwable] = storeError.orElse(loadError)
    }

    // The properties file: not loaded if it could not be read (e.g. locked), then its settings are
    // not stored (the lists of programs, in files of their own, are). Its errors are told in the settings dialog, and cleared by a load that succeeds.
    private val propertiesFile = new FileState

    // The message of an error as shown (some have none)
    private def messageOf(e: Throwable): String =
        Option(e.getMessage).getOrElse(e.toString)

    // The settings as they were loaded, or last stored: only those changed since are stored
    // (storeProperties); those not stored (e.g. the file could not be written) are lost by a switch,
    // which is asked
    @volatile private var storedSettings = new Properties.SProperties

    // The properties files are written (storeProperties, storeNoAdminCheck), and read and selected
    // by the hook thread (loadPropertiesOf, selectProperties), under it: written on the Swing thread
    // (the settings dialog, also at exit: commitSettingsDialog) or the main thread (at startup:
    // storeNoAdminCheck). The hook thread waits for a write only if
    // a load comes during it (e.g. --sendReloadProp while a setting is stored). The settings dialog
    // reads on the Swing thread, which is the one writing: nothing is written between its read and
    // the selection.
    private val storeLock = new Object

    private def currentSettings: Properties.SProperties = {
        val p = new Properties.SProperties
        setSettings(p)
        p
    }

    // The settings changed since they were loaded or stored (current: as running). Some together, also
    // if only one has changed: the thresholds and the multipliers of the custom table, one written
    // alone could be of another length than the other in the file (e.g. a row added there, and the
    // multipliers changed in W10Wheel); the two reverse scrolls, the vertical one written alone would
    // change the horizontal one too in a file without it.
    private def changedSettings(current: Properties.SProperties): List[String] = {
        val changed = current.keys.filter(k => current.getOption(k) != storedSettings.getOption(k))
        val together = List(CustomTableKeys, ReverseKeys).filter(_.exists(changed.contains)).flatten
        changed ++ together.filter(k => !changed.contains(k) && current.containsKey(k))
    }

    private def hasUnstoredSettings: Boolean =
        changedSettings(currentSettings).nonEmpty

    // The settings, or the lists of programs
    private def hasUnstoredChanges: Boolean =
        hasUnstoredSettings || listsUnstored

    // Why the changes left are not stored: of the settings first if some are left
    // (settingsUnstored), else of the lists of programs (an error of the properties file may be
    // older, e.g. a Reload that failed). The store's error of a file, else its load's.
    private def unstoredReason(settingsUnstored: Boolean): Option[Throwable] = {
        val ofSettings = propertiesFile.unstoredReason
        val ofLists = listFilesUnstoredFirst.iterator.flatMap(_.file.unstoredReason).nextOption()
        if (settingsUnstored) ofSettings.orElse(ofLists) else ofLists.orElse(ofSettings)
    }

    // unstoredReason as a line, empty if not known. withDevices: see storeAndCheckUnstored (their
    // error if only they are left).
    private def whyUnstored(withDevices: Boolean): String = {
        val reason =
            if (withDevices && !hasUnstoredChanges) DeviceSettings.getStoreError
            else unstoredReason(hasUnstoredSettings)
        reason.map(e => s"${messageOf(e)}\n").getOrElse("")
    }

    // What the settings dialog tells (a warning, in English) instead of the hint that the changes
    // are stored: the properties could not be read (Reload again), or written (e.g. a read-only
    // file: tried again at the next change). None if all is stored.
    private def storeStatus: Option[String] = {
        val ofLists = listFilesUnstoredFirst.iterator.flatMap(listStatus).nextOption()
        if (!propertiesFile.loaded)
            Some("The properties file could not be read: changes are not saved")
        // Before a Reload that failed: the changes made after it are not stored
        else if (propertiesFile.storeError.isDefined)
            Some("The changes could not be saved to the properties file")
        // The files of the lists of programs: also seen from the other pages (e.g. Reset to
        // defaults). Before a Reload that failed too: their changes are not stored.
        else if (ofLists.isDefined)
            ofLists
        else if (propertiesFile.loadError.isDefined)
            // Reload: the settings are those before, still stored
            Some("The properties file could not be read")
        else
            None
    }

    // A list of programs of the properties (ProgramList, or ProgramSettingsList), in a file of its own
    // (Properties.getListPath with ext): getLines, the lines of the file for the list as it runs, and
    // setLines, the list set from lines. As it was read from it, or last stored: written when they differ (storeList). Its
    // file not found: the defaults. If the file could not be read (not loaded, e.g. locked by
    // another program): none (kept at a Reload, see applyList), and its changes are not stored
    // (they would replace the file), which the settings dialog tells (notRead, notSaved). Under the
    // lock of the stores (storeLock), as the settings.
    private final class ProgramListFile(getLines: () => Vector[String], val setLines: Seq[String] => Unit,
                                        val ext: String, val defaults: Vector[String],
                                        val notRead: String, val notSaved: String) {
        val file = new FileState
        @volatile var stored = Vector.empty[String]
        // Set by Reset to defaults: the file is written (deleted) even if the list is as it was
        // read, as the properties file is: it may have been edited or made outside W10Wheel since.
        // Reset when it has been, or when other properties are loaded.
        @volatile var rewrite = false
        // The properties whose list runs (applyList), None before the first load
        @volatile var name: Option[String] = None

        def path(name: String): java.nio.file.Path = Properties.getListPath(ext, name)

        def lines: Vector[String] = getLines()

        // Its changes are not stored yet (or could not be)
        def unstored: Boolean = rewrite || lines != stored
    }

    // The excluded programs: none by default
    private val exclusionsFile =
        new ProgramListFile(() => exclusions.programs, exclusions.setPrograms, Properties.EXCLUSIONS_EXT, Vector.empty,
                            "The exclusions file could not be read: changes are not saved",
                            "The changes could not be saved to the exclusions file")

    // The Windows folder (as Windows gives it, e.g. not C: on some PCs)
    private def windowsFolder: String =
        try com.sun.jna.platform.win32.Shell32Util.getKnownFolderPath(com.sun.jna.platform.win32.KnownFolders.FOLDERID_Windows)
        catch {
            case e: Exception =>
                logger.warn(s"windowsFolder: $e")
                Option(System.getenv("SystemRoot")).getOrElse("""C:\Windows""")
        }

    // The programs sent the horizontal scroll as WM_HSCROLL: Explorer by default (its file not
    // found). An empty list is written (an empty file), not deleted: Explorer removed stays
    // removed. Set as it is: the window scrolled is found when scroll mode starts
    // (Windows.initHScroll).
    private val hScrollFile =
        new ProgramListFile(() => hScrollPrograms.programs, hScrollPrograms.setPrograms, Properties.HSCROLL_EXT,
                            Vector(java.nio.file.Paths.get(windowsFolder, "explorer.exe").toString),
                            "The H-Scroll Compatibility file could not be read: changes are not saved",
                            "The changes could not be saved to the H-Scroll Compatibility file")

    // The settings of the programs: none by default. No scroll goes on with those of the list replaced:
    // set by a load, or by Reset to defaults, in the same step on the hook thread as the settings
    // (applySelected, setDefaults), which leave scroll mode (applyProperties).
    private val programSettingsFile =
        new ProgramListFile(() => ProgramSettings.toLines(programSettings.programs),
                            lines => programSettings.setPrograms(ProgramSettings.parse(lines)),
                            Properties.PROGRAMS_EXT, Vector.empty,
                            "The program settings file could not be read: changes are not saved",
                            "The changes could not be saved to the program settings file")

    // The lists of the properties, in this order (e.g. the lists read by readLists)
    private val programListFiles = Seq(exclusionsFile, hScrollFile, programSettingsFile)

    // The lists of programs of the properties name read (on the thread that reads their properties
    // file, see onHook), in the order of programListFiles: why if one cannot be
    private def readLists(name: String): Seq[Either[Throwable, Array[String]]] =
        programListFiles.map { f =>
            try {
                Right(Properties.readList(f.path(name), f.defaults.toArray))
            }
            catch {
                case e: Exception =>
                    logger.warn(s"Cannot read the ${f.ext} of $name: $e")
                    Left(e)
            }
        }

    // With the properties of name (selectProperties, or at startup if their file could not be read:
    // loadPropertiesOf), read (readLists). If the
    // file could not be read (e.g. being written by an editor, or scanned), at a Reload (the same
    // properties): the list running is kept, as Reload keeps the settings when the properties file
    // cannot be read (they were in the list until then), and its changes are not stored until the
    // file is read again (as stored: the same). Else none (startup, a switch: those running are of
    // other properties).
    private def applyList(f: ProgramListFile, name: String, read: Either[Throwable, Array[String]]): Unit = {
        read match {
            case Right(lines) =>
                f.file.storeError = None
                f.rewrite = false
                f.setLines(lines.toSeq)
                f.file.loaded = true
                f.file.loadError = None
                // As they run (e.g. the duplicates dropped): not written again until changed
                f.stored = f.lines
            case Left(e) =>
                f.file.loaded = false
                f.file.loadError = Some(e)
                if (!f.name.contains(name)) {
                    f.file.storeError = None
                    f.rewrite = false
                    f.setLines(Seq.empty)
                    f.stored = Vector.empty
                }
        }
        f.name = Some(name)
    }

    // The lists read (readLists, in the order of programListFiles)
    private def applyLists(name: String, lists: Seq[Either[Throwable, Array[String]]]): Unit =
        programListFiles.zip(lists).foreach { case (f, read) => applyList(f, name, read) }

    // The changes of a list are not stored yet (or could not be)
    private def listsUnstored: Boolean =
        programListFiles.exists(_.unstored)

    // With the settings (storeProperties), for the properties of name: only if its file has been read
    // (whether the settings have been or not) and it has changed. The whole file written, or deleted if the list is the defaults.
    private def storeList(f: ProgramListFile, name: String): Unit = {
        val current = f.lines
        if (f.file.loaded && f.unstored) {
            try {
                Properties.writeList(f.path(name), f.defaults.toArray, current.toArray)
                f.stored = current
                f.rewrite = false
                f.file.storeError = None
            }
            catch {
                case e: Exception =>
                    f.file.storeError = Some(e)
                    logger.warn(s"storeList (${f.ext}): $e")
            }
        }
        else if (f.file.loaded)
            // As stored (e.g. a change that could not be stored, undone): nothing is left not stored
            f.file.storeError = None
    }

    // The files of the lists of programs, whose errors are told: those whose changes are left first
    // (not one only not read, unchanged), each in its order
    private def listFilesUnstoredFirst: Seq[ProgramListFile] =
        programListFiles.sortBy(f => !f.unstored)

    // The warning of a list of programs: its file could not be read, or written
    private def listStatus(f: ProgramListFile): Option[String] =
        if (!f.file.loaded) Some(f.notRead)
        else if (f.file.storeError.isDefined) Some(f.notSaved)
        else None

    // Before leaving the selected properties (a switch, the restart as administrator), from the
    // settings dialog: stores the settings, then tells whether some are left not stored. Under one
    // lock: a load in between (--sendReloadProp, see loadPropertiesOf) would be taken for changes
    // not stored (the settings applied, not yet the stored ones). withDevices: also the settings of the
    // devices (not those of the properties: kept by a switch of them).
    private def storeAndCheckUnstored(withDevices: Boolean): Boolean = storeLock.synchronized {
        storeProperties
        hasUnstoredChanges || (withDevices && DeviceSettings.isUnstored)
    }

    // The default values are kept (defaultProp) once, before the first read of a properties file is
    // tried (loadPropertiesOf, at startup): the settings are the default values only then.
    // Not after the first read that succeeds: if the one at startup fails, the settings changed
    // before the next would be taken for the default values.
    private var defaultSaved = false

    private def saveDefaultsOnce(): Unit = {
        if (!defaultSaved) {
            setSettings(defaultProp)
            defaultSaved = true
        }
    }

    // Reads the file of the properties name: why if it cannot be read (e.g. locked by another
    // process, malformed, or deleted outside W10Wheel). Default may have no file yet (it is written
    // at the first store): its settings are the default values then.
    private def readProperties(name: String): Either[Throwable, Properties.SProperties] = {
        val p = new Properties.SProperties
        val path = Properties.getPath(name)
        try {
            p.load(path)
            Right(p)
        }
        catch {
            case _: NoSuchFileException if name == DEFAULT_DEF =>
                logger.debug("Properties file not found (Default)")
                Right(p)
            case _: NoSuchFileException =>
                logger.warn(s"Properties not found: $name")
                Left(new NoSuchFileException(path.toString, null, s"${convLang("Properties does not exist")}: $name"))
            case e: Exception =>
                logger.warn(s"Cannot read the properties $name: $e")
                Left(e)
        }
    }

    // Loads the selected properties at startup. If their file cannot be read, their lists of programs
    // are still read and applied, each on its own, and the error to show is returned (that of the
    // keyboard hook if they could be read): later, not here, the hooks are not installed yet
    // (showStartupLoadError).
    def loadProperties: Option[String] = {
        val name = selectedProperties
        loadPropertiesOf(name, startup = true) match {
            case Left(e) => Some(notReadMessage(name, e))
            case Right(hookError) => hookError
        }
    }

    // Loads the properties name and selects them. If their file cannot be read, nothing changes
    // (the settings, the properties selected, and whether they can be stored, see storeProperties):
    // why (Left). Otherwise a failed Reload would keep the settings but stop
    // storing them, and switching to properties deleted since would apply the default values and
    // write the file again at the next store. At startup, the lists of programs do not depend on it:
    // nothing runs yet that would be kept (e.g. a program excluded would scroll).
    //
    // On the hook thread (at startup, --sendReloadProp): the file is read and applied under the lock
    // of the stores (see storeLock). Read before, it could be read before a store in progress on the
    // Swing thread had written it, and its older settings applied after (the store's would run
    // until the next load, and be written over by the next store).
    //
    // At startup, the error of the keyboard hook is returned (Right), else it is shown (None).
    private def loadPropertiesOf(name: String, startup: Boolean): Either[Throwable, Option[String]] = storeLock.synchronized {
        saveDefaultsOnce()
        readProperties(name) match {
            case Left(e) =>
                propertiesFile.loadError = Some(e)
                if (startup) {
                    // The settings running (the default values): those changed from now on are not
                    // stored. The lists are, as their files were read (storeProperties).
                    storedSettings = currentSettings
                    applyLists(name, readLists(name))
                }
                refreshSettingsLater()
                Left(e)
            case Right(p) if startup =>
                Right(applySelected(name, p, readLists(name)))
            case Right(p) =>
                selectProperties(name, p, readLists(name))
                Right(None)
        }
    }

    // Selects the properties name, read in p, and applies them (applySelected), then shows them in the
    // settings dialog. The error of the keyboard hook is shown at the end, once the dialog is
    // refreshed: shown before, a number being typed in it would be set (its box loses the focus) and
    // stored in the properties loaded.
    private def selectProperties(name: String, p: Properties.SProperties,
                                 lists: Seq[Either[Throwable, Array[String]]]): Unit =
        applySelected(name, p, lists) match {
            case Some(msg) => showLoadError(msg)(refreshSettingsDialogThen)
            case None => refreshSettingsDialog()
        }

    // Selects the properties name, read in p (readProperties), and applies them, with their lists of
    // programs read (readLists, in the order of programListFiles, see applyList). The error of the
    // keyboard hook if it could not be installed, not shown here.
    // Under the lock of the stores: a store on the Swing thread (the settings dialog) does not write
    // the settings of other properties, or a half selected state
    private def applySelected(name: String, p: Properties.SProperties,
                              lists: Seq[Either[Throwable, Array[String]]]): Option[String] = storeLock.synchronized {
        // (the default values have been kept before p was read: see saveDefaultsOnce)
        selectedProperties = name

        // The keys of the previous file (Reload, switching properties) are not kept: they would be
        // applied. A missing or invalid value gets its default (setOrDefault).
        prop.copyFrom(p)
        propertiesFile.loaded = true
        propertiesFile.loadError = None
        propertiesFile.storeError = None

        val hookError =
            try {
                applyProperties()
            }
            catch {
                case e: Exception =>
                    logger.warn(s"load: ${e.toString}")
                    None
            }
        storedSettings = currentSettings
        applyLists(name, lists)
        // A double trigger's wait in progress for a down over a program excluded now ends (its down
        // resent), as scroll mode has ended (applyProperties): the other button pressed there would
        // start scroll mode over it
        EventWaiter.endIfExcluded()

        // The tip of the tray icon has the name of the properties
        Tray.update()
        hookError
    }

    // The error of the keyboard hook if it could not be installed (tryKeyboardHookOf)
    private def applyProperties(): Option[String] = {
        setTriggerOfProperty
        setAccelOfProperty
        setCustomAccelOfProperty
        setPriorityOfProperty
        setVKCodeOfProperty
        setVhAdjusterMethodOfProperty
        setUILanguageOfProperty
        setNotchSoundTypeOfProperty

        BooleanNames.filter(_ != DataID.reverseHorizontalScroll).foreach(n => setBooleanOfProperty(n))
        setReverseHorizontalOfProperty()
        val hookError = tryKeyboardHookOf(keyboardHook)

        val setNum = (n: String, l: Int, u: Int) => setNumberOfProperty(n, l, u)
        setNum(DataID.pollTimeout, 50, 500)
        setNum(DataID.scrollLocktime, 150, 500)
        setNum(DataID.verticalThreshold , 0, 500)
        setNum(DataID.horizontalThreshold, 0, 500)
        setNum(DataID.verticalScrollSpeed, ProgramSettings.SPEED_LOW, ProgramSettings.SPEED_UP)
        setNum(DataID.horizontalScrollSpeed, ProgramSettings.SPEED_LOW, ProgramSettings.SPEED_UP)

        setNum(DataID.wheelDelta, 10, 500)
        setNum(DataID.vWheelMove, 10, 500)
        setNum(DataID.hWheelMove, 10, 500)

        setNum(DataID.firstMinThreshold, 1, 10)
        setNum(DataID.switchingThreshold, 10, 500)

        setNum(DataID.notchSoundVolume, 1, 100)
        setNum(DataID.inertialScrollStrength, 1, 10)
        setNum(DataID.dragThreshold, 0, 500)

        // The scroll settings are read when scroll mode starts (Windows.initScroll): a scroll in
        // progress (Reload, switching properties) ends once they are set, so that the new ones
        // apply from the next. Not if the file could not be read: the settings have not changed. The
        // mouse triggers' has ended already if the trigger changed (changeTrigger), and the
        // keyboard trigger's if its key changed or its hook was turned off or lost
        // (tryKeyboardHookOf). Their trigger's up (and the trigger key's repeats) are still
        // suppressed.
        exitScrollMode
        hookError
    }

    private val NumberNames: Array[String] = {
        Array(DataID.pollTimeout, DataID.scrollLocktime,
              DataID.verticalThreshold, DataID.horizontalThreshold,
              DataID.verticalScrollSpeed, DataID.horizontalScrollSpeed,
              DataID.wheelDelta, DataID.vWheelMove, DataID.hWheelMove,
              DataID.firstMinThreshold, DataID.switchingThreshold,
              DataID.notchSoundVolume, DataID.inertialScrollStrength, DataID.dragThreshold)
    }

    private val BooleanNames: Array[String] = {
        Array(DataID.realWheelMode, DataID.cursorChange,
              DataID.horizontalScroll, DataID.reverseScroll, DataID.reverseHorizontalScroll,
              DataID.quickFirst, DataID.quickTurn,
              DataID.accelTable, DataID.customAccelTable,
              DataID.draggedLock, DataID.swapScroll,
              DataID.sendMiddleClick, DataID.keyboardHook,
              DataID.vhAdjusterMode, DataID.firstPreferVertical,
              DataID.adminCheck, DataID.notchSound, DataID.inertialScroll,
              DataID.ignoreDragWithShift, DataID.ignoreDragWithCtrl,
              DataID.ignoreDragWithAlt, DataID.ignoreDragWithWin,
              DataID.reinstallHooks
        )
    }

    private def setNumberOfName(name: String, n: Int): Unit = {
        logger.debug(s"setNumber: $name = $n")

        name match {
            case DataID.pollTimeout => pollTimeout = n
            case DataID.scrollLocktime => Scroll.locktime = n
            case DataID.verticalThreshold => Threshold.vertical = n
            case DataID.horizontalThreshold => Threshold.horizontal = n
            case DataID.verticalScrollSpeed => Speed.vertical = n
            case DataID.horizontalScrollSpeed => Speed.horizontal = n
            case DataID.wheelDelta => RealWheel.wheelDelta = n
            case DataID.vWheelMove => RealWheel.vWheelMove = n
            case DataID.hWheelMove => RealWheel.hWheelMove = n
            case DataID.firstMinThreshold => VHAdjuster.firstMinThreshold = n
            case DataID.switchingThreshold => VHAdjuster.switchingThreshold = n
            case DataID.notchSoundVolume => NotchSound.setVolume(n)
            case DataID.inertialScrollStrength => Inertia.setStrength(n)
            case DataID.dragThreshold => Scroll.dragThreshold = n
        }
    }

    private def getNumberOfName(name: String): Int = name match {
        case DataID.pollTimeout => pollTimeout
        case DataID.scrollLocktime => Scroll.locktime
        case DataID.verticalThreshold => Threshold.vertical
        case DataID.horizontalThreshold => Threshold.horizontal
        case DataID.verticalScrollSpeed => Speed.vertical
        case DataID.horizontalScrollSpeed => Speed.horizontal
        case DataID.wheelDelta => RealWheel.wheelDelta
        case DataID.vWheelMove => RealWheel.vWheelMove
        case DataID.hWheelMove => RealWheel.hWheelMove
        case DataID.firstMinThreshold => VHAdjuster.firstMinThreshold
        case DataID.switchingThreshold => VHAdjuster.switchingThreshold
        case DataID.notchSoundVolume => NotchSound.getVolume
        case DataID.inertialScrollStrength => Inertia.getStrength
        case DataID.dragThreshold => Scroll.dragThreshold
    }

    private def setBooleanOfName(name: String, b: Boolean) = {
        logger.debug(s"setBoolean: $name = ${b.toString}")
        name match {
            case DataID.realWheelMode => RealWheel.mode = b
            case DataID.cursorChange => Scroll.cursorChange = b
            case DataID.horizontalScroll => Scroll.horizontal = b
            case DataID.reverseScroll => Scroll.reverse = b
            case DataID.reverseHorizontalScroll => Scroll.reverseHorizontal = b
            case DataID.quickFirst => RealWheel.quickFirst = b
            case DataID.quickTurn => RealWheel.quickTurn = b
            case DataID.accelTable => Accel.table = b
            case DataID.customAccelTable => Accel.customTable = b
            case DataID.draggedLock => Scroll.draggedLock = b
            case DataID.swapScroll => Scroll.swap = b
            case DataID.sendMiddleClick => sendMiddleClick = b
            case DataID.keyboardHook => keyboardHook = b
            case DataID.vhAdjusterMode => VHAdjuster.mode = b
            case DataID.firstPreferVertical => VHAdjuster.firstPreferVertical = b
            case DataID.adminCheck => adminCheck = b
            case DataID.notchSound => NotchSound.setEnabled(b)
            case DataID.inertialScroll => Inertia.setEnabled(b)
            case DataID.ignoreDragWithShift => ignoreDragWithShift = b
            case DataID.ignoreDragWithCtrl => ignoreDragWithCtrl = b
            case DataID.ignoreDragWithAlt => ignoreDragWithAlt = b
            case DataID.ignoreDragWithWin => ignoreDragWithWin = b
            case DataID.reinstallHooks => reinstallHooksAfterResume = b
            case DataID.pause => Pause.mode = b
        }
    }

    private def getBooleanOfName(name: String): Boolean = name  match {
        case DataID.realWheelMode => RealWheel.mode
        case DataID.cursorChange => Scroll.cursorChange
        case DataID.horizontalScroll => Scroll.horizontal
        case DataID.reverseScroll => Scroll.reverse
        case DataID.reverseHorizontalScroll => Scroll.reverseHorizontal
        case DataID.quickFirst => RealWheel.quickFirst
        case DataID.quickTurn => RealWheel.quickTurn
        case DataID.accelTable => Accel.table
        case DataID.customAccelTable => Accel.customTable
        case DataID.draggedLock => Scroll.draggedLock
        case DataID.swapScroll => Scroll.swap
        case DataID.sendMiddleClick => sendMiddleClick
        case DataID.keyboardHook => keyboardHook
        case DataID.vhAdjusterMode => VHAdjuster.mode
        case DataID.firstPreferVertical => VHAdjuster.firstPreferVertical
        case DataID.adminCheck => adminCheck
        case DataID.notchSound => NotchSound.isEnabled
        case DataID.inertialScroll => Inertia.isEnabled
        case DataID.ignoreDragWithShift => ignoreDragWithShift
        case DataID.ignoreDragWithCtrl => ignoreDragWithCtrl
        case DataID.ignoreDragWithAlt => ignoreDragWithAlt
        case DataID.ignoreDragWithWin => ignoreDragWithWin
        case DataID.reinstallHooks => reinstallHooksAfterResume
        case DataID.pause => Pause.mode
    }

    def storeProperties: Unit = storeLock.synchronized {
        logger.debug("storeProperties")

        // The settings of the devices too, common to all the properties
        val wasUnstored = DeviceSettings.getStoreError.isDefined
        DeviceSettings.store()
        if (wasUnstored) refreshDeviceDialog()

        // Only the settings changed since they were loaded (or stored) are written, in the file as it
        // is now: what was edited in it meanwhile (other settings too), its other keys, its comments
        // and the order of its lines are kept (the custom table: its lines too, until it is set). A
        // setting changed in both is written. The file of Default not found is written with all the
        // settings once one has changed (the first store), not before (e.g. switched to other
        // properties by a command, nothing changed). Other properties not found have been renamed or deleted outside W10Wheel
        // since they were loaded: not written again (they would come back under the old name); if
        // settings have changed, they are not stored, which is told. Not stored if the properties
        // could not be loaded (the settings would be those of other properties, or defaults). The
        // lists of programs are stored too, in their files (storeList), whether the settings could
        // be read, or written, or not; not for other properties whose file is not found (their lists would
        // remain without them).
        try {
            val name = selectedProperties
            val path = getSelectedPropertiesPath
            val exists = java.nio.file.Files.exists(path)
            def notFound() =
                new NoSuchFileException(path.toString, null, s"${convLang("Properties does not exist")}: $name")

            if (exists || name == DEFAULT_DEF)
                programListFiles.foreach(storeList(_, name))
            else
                // The lists changed are not stored either (not for these properties): told as their
                // error, also if only they have changed (none if they are as stored)
                programListFiles.foreach(f => f.file.storeError = if (f.unstored) Some(notFound()) else None)

            if (!propertiesFile.loaded)
                logger.debug("Not loaded properties")
            else {
                val current = currentSettings
                val changed = changedSettings(current)

                if (changed.isEmpty)
                    logger.debug("Not changed properties")
                else if (exists)
                    current.update(path, changed)
                else if (name == DEFAULT_DEF) {
                    logger.debug("First write properties")
                    current.store(path)
                }
                else
                    throw notFound()

                storedSettings = current
                propertiesFile.storeError = None
            }
        }
        catch {
            case e: Exception =>
                propertiesFile.storeError = Some(e)
                logger.warn(s"store: ${e.toString}")
        }
    }

    // What a reset ends of the triggers' state (resetState): each event ends what it may have left
    // behind, the table below (RESET_...)
    // The scroll it ends: none, a mouse trigger's (or a pending double trigger's start), the
    // keyboard trigger's, or any
    private enum ScrollReset {
        case Keep, Mouse, Keyboard, Any
    }

    // What it does with the buttons' records: keeps them; resets those of the mouse handlers (the
    // double trigger's wait canceled, LastFlags' buttons); or also forgets the presses of the hook
    // (Windows.forgetPresses: their ups may have been missed)
    private enum ButtonsReset {
        case Keep, Reset, Forget
    }

    // What it does with the keys' records: keeps them; resets the keyboard handler's, the keys
    // suppressed having their up suppressed alone (LastFlags.suppressedKeysToLoneUp); or forgets
    // them all (their ups may have been missed, or will not be seen)
    private enum KeysReset {
        case Keep, LoneUp, Clear
    }

    private case class Reset(scroll: ScrollReset, buttons: ButtonsReset, keys: KeysReset)

    // initState (Esc, --sendInitState): the scroll ended, the triggers' state reset
    private val RESET_INIT_STATE = Reset(ScrollReset.Any, ButtonsReset.Reset, KeysReset.LoneUp)
    // Pause turned on: as initState, its scroll ended by Scroll.setPaused. The buttons'
    // records forgotten (Windows.forgetPresses, as the remapped buttons released): the mouse hook is
    // removed while paused, it sees none of their ups.
    private val RESET_PAUSE_ON =
        RESET_INIT_STATE.copy(scroll = ScrollReset.Keep, buttons = ButtonsReset.Forget)
    // The mouse hook lost (see mouseHookLost): the mouse triggers' only
    private val RESET_MOUSE_HOOK_LOST =
        Reset(ScrollReset.Mouse, ButtonsReset.Forget, KeysReset.Keep)
    // The keyboard hook lost or removed (see keyboardHookGone): the keyboard trigger's only
    private val RESET_KEYBOARD_HOOK_GONE =
        Reset(ScrollReset.Keyboard, ButtonsReset.Keep, KeysReset.Clear)
    // The input lost (see inputLost): all
    private val RESET_INPUT_LOST = Reset(ScrollReset.Any, ButtonsReset.Forget, KeysReset.Clear)

    // Those of the hook, and of which device each button is pressed
    private def forgetPresses(): Unit = {
        Windows.forgetPresses()
        DeviceFilter.forgetPresses()
    }

    private def resetState(r: Reset): Unit = {
        if (r.buttons != ButtonsReset.Keep) {
            // The physical ups now pass W10Wheel: the wheel events queued are not sent, and a down
            // resent before and sent after its physical up is dropped by the hook (Windows.
            // dropResent). As Pause does (again for it: as it is).
            newPauseGeneration()
            // The double trigger's wait canceled (its down not resent) before the buttons are reset
            EventWaiter.cancel()
            EventHandler.initState
        }

        if (r.keys != KeysReset.Keep)
            KEventHandler.initState()

        if (r.buttons != ButtonsReset.Keep)
            LastFlags.initButtons

        r.keys match {
            case KeysReset.LoneUp => LastFlags.suppressedKeysToLoneUp
            case KeysReset.Clear => LastFlags.resetKeys
            case KeysReset.Keep => ()
        }

        if (r.buttons == ButtonsReset.Forget)
            forgetPresses()

        r.scroll match {
            case ScrollReset.Any => exitScrollMode
            case ScrollReset.Mouse =>
                if (Scroll.isMode && !Scroll.isByKeyboard) exitScrollMode
            case ScrollReset.Keyboard =>
                if (Scroll.isMode && Scroll.isByKeyboard) exitScrollMode
            case ScrollReset.Keep => ()
        }
    }

    // Also the buttons held as remapped are released, as Apply releases them (Windows.
    // resetRemapState): the up of the button pressed may have been missed (e.g. released over a
    // window of a higher integrity level), and the button sent for it would stay pressed. Still
    // held, its physical up is dropped (an up whose down did not reach the application).
    def initState: Unit = {
        resetState(RESET_INIT_STATE)
        Windows.resetRemapState()
    }

    // For the tests (src/test): the settings set and the events of the hooks called as the program
    // does, without the dialogs and the files of a load
    private[hooktest] object ForTests {
        def setTrigger(name: String): Unit = Context.setTrigger(name)
        // The mouse triggers of the settings dialog (value, text shown), in their order
        def triggerItems: Seq[(String, String)] = Context.triggerItems
        def setTargetVKCode(name: String): Unit = Context.setTargetVKCode(name)
        def setNumber(name: String, n: Int): Unit = setNumberOfName(name, n)
        def setBoolean(name: String, b: Boolean): Unit = setBooleanOfName(name, b)
        def setSendMiddleClick(b: Boolean): Unit = sendMiddleClick = b
        def setDraggedLock(b: Boolean): Unit = Scroll.draggedLock = b
        def needsKeyboardHook(on: Boolean): Boolean = Context.needsKeyboardHook(on)
        def setExcludedPrograms(entries: Seq[String]): Unit = exclusions.setPrograms(entries)
        def setHScrollPrograms(entries: Seq[String]): Unit = hScrollPrograms.setPrograms(entries)
        def setProgramSettings(programs: (String, ProgramSettings.Overrides)*): Unit =
            programSettings.setPrograms(programs.toVector)
        // Add with a name, and Delete of the selected properties (its confirmation: Dialog.showPane)
        def addProperties(name: String): Unit = addPropertiesOf(null, name)
        def deleteProperties(): Unit = Context.deleteProperties(null)
        // Reset to defaults, without its confirmation (on the test's thread: no hook thread runs)
        def resetToDefaults(): Unit = {
            setDefaults()
            storeProperties
        }
        // The mouse hook replaced after Windows removed the old one (reinstallHooks)
        def mouseHookLost(): Unit = Context.mouseHookLost()
        // The keyboard hook removed (setKeyboardHookOf), replaced after Windows removed the old
        // one, or installed where there was none
        def keyboardHookRemoved(): Unit = KEventHandler.changeTrigger(targetVKCode, false)
        def keyboardHookLost(): Unit = KEventHandler.hookLost()
        def keyboardHookInstalled(): Unit = KEventHandler.hookInstalled()
        // The handlers' state reset as Pause is turned on, without the hooks and the tray
        def pauseOn(): Unit = onPauseOn()
        // Pause switched without the tray and the hooks
        def setPaused(b: Boolean): Unit = Pause.setModeCore(b)
        // The triggers' state reset as initState resets it, the buttons held as remapped kept (not
        // released: Windows.resetRemapState)
        def resetTriggers(): Unit = resetState(RESET_INIT_STATE)
        // The dialog of the devices of the menu, not shown (on the Swing thread)
        def deviceDialog: DeviceDialog = getDeviceDialog
        def setDeviceScroll(id: String, b: Boolean): Unit = Context.setDeviceScroll(id, b)
        def removeDevice(id: String): Boolean = Context.removeDevice(null, id)
        // The properties files (in Properties.USER_DIR)
        def reloadProperties(): Boolean = tryReloadProperties()
        // Reload of the settings dialog
        def reloadFromDialog(): Boolean = Context.reloadFromDialog()
        // As by Exit (exitAction), without ending the loop
        def setExitRequested(b: Boolean): Unit = exitRequested = b
        // As before the first load (at startup): the properties not loaded, nor their lists
        def forgetLoaded(): Unit = storeLock.synchronized {
            propertiesFile.loaded = false
            programListFiles.foreach { f =>
                f.setLines(Seq.empty)
                f.file.loaded = false
                f.name = None
            }
        }
        def storeStatus: Option[String] = Context.storeStatus
        def unstoredReason(settingsUnstored: Boolean): Option[Throwable] = Context.unstoredReason(settingsUnstored)
        def defaultSetting(key: String): Option[String] = defaultProp.getOption(key)
        // The default values kept as at startup, before any setting is changed (the first load
        // would keep the settings as they are then)
        def saveDefaults(): Unit = saveDefaultsOnce()
        // The custom table set as by the settings dialog
        def setCustomTable(thresholds: Array[Int], multipliers: Array[Double]): Unit =
            Context.setCustomTable(thresholds, multipliers)
        // A settings dialog of its own (not that of the menu, kept once made), on the Swing thread
        def newSettingsDialog(): SettingsDialog = createSettingsDialog()
        // d as that of the menu during f (refreshed by a load, its changes stored by a switch)
        def withSettingsDialog[T](d: SettingsDialog)(f: => T): T = {
            val before = settingsDialog
            settingsDialog = d
            try f finally settingsDialog = before
        }
        // While UAC is answered (restartAsAdmin)
        def setRestarting(b: Boolean): Unit = restarting = b
        def setUILanguage(lang: String): Unit = Context.setUILanguage(lang)
    }
}
