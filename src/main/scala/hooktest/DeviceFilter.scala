package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import com.sun.jna.platform.win32.WinDef.LRESULT
import com.sun.jna.platform.win32.WinUser.{ MSLLHOOKSTRUCT => HookInfo }

// The input of the devices not used for scrolling (DeviceSettings), told apart by Devices: it does not
// reach the triggers. Their buttons and their moves pass, but in scroll mode and during the double
// trigger's wait, where they are dropped: the cursor would move away from the start of the scroll. The
// wheel always passes. Called by the mouse hook (Hook) and by RawInput, on the hook thread. As
// W10Wheel.NET's DeviceFilter.
object DeviceFilter {
    private val ctx = Context
    private val logger = Logger.getLogger()

    // What the hook does with a button: as without the devices, passed (remapped, not seen by the
    // triggers), or dropped
    enum Action {
        case Handle, Pass, Drop
    }

    // Which device has each button pressed, on either side: one used for scrolling, or one that is not,
    // whose down passed or was dropped. An up is that of its down, whatever has changed since: a dropped
    // down with its up passed would release a button not pressed in the application. Kept when the state
    // is initialized (Esc), forgotten with the presses of the hook (forgetPresses).
    private enum Press {
        case NotPressed
        case Pressed(device: Long)
        case Dropped(device: Long)
    }
    import Press._

    private val ofScrolling = Array.fill[Press](Remap.BUTTON_COUNT)(NotPressed)
    private val ofOthers = Array.fill[Press](Remap.BUTTON_COUNT)(NotPressed)

    // The device that started the wait in progress, and those that started the scroll mode (none by the
    // keyboard), with the one they started (EventWaiter.waitId, Context.getScrollId): the double trigger
    // may be pressed on two, each of which holds it
    private var waitStarter = (0, 0L)
    private var scrollStarters = (0, 0L, 0L)

    def forgetPresses(): Unit =
        for (i <- 0 until Remap.BUTTON_COUNT) {
            ofScrolling(i) = NotPressed
            ofOthers(i) = NotPressed
        }

    private def isInjected(info: HookInfo): Boolean = Windows.isInjectedEvent(Move(info))

    // Before anything else is done for a button: its device (0 if not known, or not told apart). The
    // moves held back came before it: they are decided first (e.g. a drag, before the up of its trigger).
    def deviceOfButton(button: Int, isDown: Boolean, info: HookInfo): Long = {
        if (!Devices.isMatching)
            0
        else if (isInjected(info)) {
            Devices.dropSentButton(button, isDown, info.time)
            0
        }
        else {
            val device = Devices.deviceOfButton(button, isDown, info.time)
            // Those whose WM_INPUT has not come
            EventHandler.judgeHeldMoves(!Devices.isExcluded(Devices.getLastMoved))
            device
        }
    }

    private def down(button: Int, device: Long): Action = {
        if (!Devices.isExcluded(device)) {
            ofOthers(button) = NotPressed
            ofScrolling(button) = Pressed(device)
            Action.Handle
        }
        else if (ctx.isScrollMode || EventWaiter.waitId != 0) {
            // The locked scroll mode ends by any button: else this device could not be used
            if (ctx.isReleasedScrollMode) {
                logger.debug("DeviceFilter: exit scroll mode (Released)")
                ctx.exitScrollMode
            }
            ofOthers(button) = Dropped(device)
            Action.Drop
        }
        else {
            ofScrolling(button) = NotPressed
            ofOthers(button) = Pressed(device)
            Action.Pass
        }
    }

    private def up(button: Int, device: Long): Action = {
        // Of the side of its device, or of the other if the button is not pressed on it (the device was
        // mistaken, or its setting changed)
        val isOther = (ofScrolling(button), ofOthers(button)) match {
            case (NotPressed, NotPressed) => Devices.isExcluded(device)
            case (_, NotPressed) => false
            case (NotPressed, _) => true
            case _ => Devices.isExcluded(device)
        }
        if (!isOther) {
            ofScrolling(button) = NotPressed
            Action.Handle
        }
        else {
            val press = ofOthers(button)
            ofOthers(button) = NotPressed
            // As the triggers do for their buttons (EventHandler.checkEscape)
            if (Windows.getEscState) {
                logger.debug("DeviceFilter: init state and exit scroll")
                ctx.initState
            }
            press match {
                case Dropped(_) => Action.Drop
                case _ => Action.Pass
            }
        }
    }

    // Also with no device told apart any more, while a button of one that was not used is pressed
    def actionOfButton(button: Int, isDown: Boolean, info: HookInfo, device: Long): Action = {
        def isPressedByOthers = ofOthers.exists(_ != NotPressed)
        if (isInjected(info))
            Action.Handle
        else if (ctx.isPaused || !(Devices.isMatching || isPressedByOthers)) {
            // The press before is over, whichever device it is of: the button would be released with that
            // device removed later, also pressed on another one then
            ofScrolling(button) = NotPressed
            Action.Handle
        }
        else if (isDown) down(button, device)
        else up(button, device)
    }

    // After the triggers have handled a button of a device (0 if not told apart): whether it started a
    // wait or scroll mode
    def handledButton(device: Long): Unit = {
        val wait = EventWaiter.waitId
        val (knownWait, first) = waitStarter
        if (wait != 0 && wait != knownWait) waitStarter = (wait, device)
        val scroll = ctx.getScrollId
        if (scroll != 0 && scroll != scrollStarters._1 && !ctx.isKeyboardScrollMode)
            // The double trigger starts it from the last wait
            scrollStarters = (scroll, if (ctx.isDoubleTrigger) first else device, device)
    }

    // A move in the hook: held back where it matters whose it is. Those that pass there pass (of other
    // software, or at the point of the waiting down), and those of other software in scroll mode are
    // handled as without the devices.
    def move(info: HookInfo): LRESULT = {
        if (Devices.isFiltering && !isInjected(info) &&
            (ctx.isScrollMode || (EventWaiter.waitId != 0 && !EventWaiter.isWaitingAt(Move(info))))) {
            EventHandler.holdMove(info)
            new LRESULT(1)
        }
        else
            EventHandler.move(info)
    }

    // An input of RawInput: whether its move scrolls. The moves held back are decided by the device of a
    // move, before it scrolls.
    def received(time: Int, m: Host.RawMouse): Boolean = {
        if (!RawInput.isAlways)
            true
        else {
            Devices.received(time, m)
            if (Devices.isFiltering && Devices.isMove(m)) {
                val scrolls = !Devices.isExcluded(m.device)
                EventHandler.judgeHeldMoves(scrolls)
                scrolls
            }
            else
                true
        }
    }

    // A device removed while its buttons are pressed: their ups do not come. What they hold would stay
    // (the moves suppressed, a button sent for them pressed), and the other devices could not end it.
    def deviceRemoved(device: Long): Unit = {
        EventHandler.discardHeldMoves()
        val (wait, starter) = waitStarter
        if (wait != 0 && wait == EventWaiter.waitId && starter == device)
            EventWaiter.cancel()
        val (scroll, first, second) = scrollStarters
        if (scroll != 0 && scroll == ctx.getScrollId && (first == device || second == device))
            ctx.exitScrollMode
        for (button <- 0 until Remap.BUTTON_COUNT) {
            if (ofScrolling(button) == Pressed(device)) {
                ofScrolling(button) = NotPressed
                EventHandler.forgetButton(button)
                Windows.releaseButton(button)
            }
            if (ofOthers(button) == Pressed(device))
                Windows.releaseButton(button)
            if (ofOthers(button) == Pressed(device) || ofOthers(button) == Dropped(device))
                ofOthers(button) = NotPressed
        }
    }
}
