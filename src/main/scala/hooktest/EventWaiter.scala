package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The wait of the LR trigger (and of the Left and Right triggers) for the second button: started by
// the mouse hook at the trigger's down (suppressed), ended by the event that decides it (the other
// button's down starts scroll mode, the same button's up resends a click, a move or another button
// resends the down) or by the timeout (the down resent). All on the hook thread (HookThread): an
// event is decided while the hook handles it, the timeout by a timer (Host.startWaitTimer, WM_TIMER)
// or by the time of a later event (expireIfDue), whichever comes first. Nothing else changes the
// state between the hook's calls, so it needs no lock. As W10Wheel.NET's EventWaiter.
import com.sun.jna.platform.win32.WinUser.{ MSLLHOOKSTRUCT => HookInfo }

object EventWaiter {
    private val ctx = Context
    private val logger = Logger.getLogger()

    // down: the physical down waited for, with its press (Windows.pressIdOf, for the hook: Windows.
    // dropResent), whether the keyboard trigger's scroll mode was on then (see fromDown), and the
    // timeout
    private case class Wait(id: Int, down: MouseEvent, press: Int, keyboardScroll: Boolean, timeout: Int)

    private var waiting: Option[Wait] = None
    // The ID of the last wait: a tick of the timer of an earlier one does nothing
    private var lastId = 0

    private def endWait(): Unit = {
        waiting = None
        Host.stopWaitTimer()
    }

    private def fromMove(w: Wait): Unit = {
        val down = w.down
        logger.debug(s"wait Trigger (${down.name} -->> Move): resend ${down.name}")
        // The down first, then its flag: the up of the press resends its up after it (EventHandler.
        // checkResentDown)
        Windows.resendDown(w.press, down)
        ctx.LastFlags.setResent(down)
    }

    // The same button's up (the other's is not offered: EventHandler.offerEventWaiter): resent with
    // the down, the click is done
    private def fromUp(w: Wait, up: MouseEvent): Unit = {
        val down = w.down

        def resendC(mc: MouseClick) = {
            logger.debug(s"wait Trigger (${down.name} -->> ${up.name}): resend ${mc.name}")
            Windows.resendClick(mc)
        }

        def resendUD = {
            logger.debug(s"wait Trigger (${down.name} -->> ${up.name}): resend ${down.name}, ${up.name}")
            Windows.resendDownUp(down, up)
        }

        (down, up) match {
            case (LeftDown(_), LeftUp(_)) => {
                if (Mouse.samePoint(down, up))
                    resendC(LeftClick(down.info))
                else
                    resendUD
            }
            case (RightDown(_), RightUp(_)) => {
                if (Mouse.samePoint(down, up))
                    resendC(RightClick(down.info))
                else
                    resendUD
            }
            case x => {
                throw new IllegalStateException("Not matched: " + x);
            }
        }
    }

    // The other button's down: both downs are suppressed (their ups too, EventHandler.
    // checkExitScrollUpLR, checkSuppressedDown), and scroll mode starts. Started in the hook, as the
    // other triggers start it.
    private def fromDown(w: Wait, d2: MouseEvent): Unit = {
        ctx.LastFlags.setSuppressed(w.down)
        ctx.LastFlags.setSuppressed(d2)

        // The keyboard trigger's scroll mode is on (see EventHandler.passPressedScrollMode): the LR
        // trigger ends it instead of starting one, as another trigger does. Neither started if it
        // was on when the wait started and has ended since (the keyboard trigger released in
        // between): the trigger was pressed to end it.
        if (w.keyboardScroll || ctx.isKeyboardScrollMode) {
            logger.debug(s"wait Trigger (${w.down.name} -->> ${d2.name}): exit scroll mode (keyboard)")
            if (ctx.isKeyboardScrollMode)
                ctx.exitScrollMode
        }
        else {
            logger.debug(s"wait Trigger (${w.down.name} -->> ${d2.name}): start scroll mode")
            ctx.startScrollMode(d2.info)
            if (!ctx.isScrollMode)
                resendNotStarted(w, d2)
        }
    }

    // Scroll mode could not start (RawInput could not be registered, see Context.Scroll.start, or
    // W10Wheel is exiting): both downs are resent in their order, as a timeout resends the first
    // (fromTimeout), and their ups at their physical ups (EventHandler.checkResentDown), as the
    // other triggers pass their down and up then (EventHandler.passNotStartedScroll). Suppressed,
    // both clicks would be lost.
    private def resendNotStarted(w: Wait, d2: MouseEvent): Unit = {
        logger.debug(s"wait Trigger (${w.down.name} -->> ${d2.name}): scroll mode not started, resend both")
        Windows.resendDown(w.press, w.down)
        ctx.LastFlags.setResent(w.down)
        Windows.resendDown(Windows.pressIdOf(d2), d2)
        ctx.LastFlags.setResent(d2)
    }

    private def dispatchEvent(w: Wait, me: MouseEvent): Unit = me match {
        case Move(_) => fromMove(w)
        case LeftUp(_) | RightUp(_) => fromUp(w, me)
        case LeftDown(_) | RightDown(_) => fromDown(w, me)
        case Cancel(_) => logger.debug("dispatchEvent: cancel")
        case _ => throw new IllegalStateException(me.name)
    }

    // The wait ended by me, the event the hook is handling (Cancel: nothing resent): false if no wait
    // is in progress
    def offer(me: MouseEvent): Boolean = waiting match {
        case None => false
        case Some(w) =>
            endWait()
            dispatchEvent(w, me)
            true
    }

    private def fromTimeout(w: Wait): Unit = {
        val down = w.down
        // Pass Mode cancels the wait when it is turned on (Context.onPassModeOn): not resent in it
        // anyway
        if (ctx.isPassMode)
            logger.debug(s"wait Trigger (${down.name} -->> Timeout): dropped (Pass Mode)")
        else {
            logger.debug(s"wait Trigger (${down.name} -->> Timeout): resend ${down.name}")
            Windows.resendDown(w.press, down)
            ctx.LastFlags.setResent(down)
        }
    }

    // The timer of the wait id has ticked (on the hook thread)
    private def onTimer(id: Int): Unit = {
        try {
            waiting match {
                case Some(w) if w.id == id =>
                    endWait()
                    fromTimeout(w)
                case _ => ()
            }
        }
        catch {
            case e: Exception => logger.warn(s"EventWaiter.onTimer: $e")
        }
    }

    // Called by the mouse hook for each button event before it is handled (not for the moves, see
    // Hook.procMouse): a physical event later than the timeout after the waiting down is not its
    // pair, whether the timer has ticked yet or not (the timer can be late: WM_TIMER comes only when
    // no other message is waiting, and not while the thread is busy). The timeout is handled first,
    // as if the timer had ticked before the event. Not for the injected events, whose time is not of
    // the physical input.
    def expireIfDue(info: HookInfo): Unit = waiting match {
        case Some(w) if !Windows.isInjectedEvent(Move(info)) && info.time - w.down.info.time > w.timeout =>
            endWait()
            fromTimeout(w)
        case _ => ()
    }

    // Ends the wait in progress as a move does: its down is resent now, its up at its physical up
    // (EventHandler.checkResentDown). For an event that passes as it is (me, at whose point): another
    // button's down or up, or the up of the other button of the pair whose down passed (EventHandler.
    // endWaitByOtherButton, checkPassedDown, offerEventWaiter). False if no wait is in progress.
    def endByResend(me: MouseEvent): Boolean =
        offer(Move(me.info))

    // Cancels the wait (e.g. when the trigger changes): the down that was waiting, if a wait was
    // canceled (the down is not resent)
    def cancel(): Option[MouseEvent] = waiting match {
        case Some(w) =>
            endWait()
            Some(w.down)
        case None => None
    }

    // Whether a wait is in progress for a down of another button than me's, a down or an up
    def isWaitingOtherThan(me: MouseEvent): Boolean =
        waiting.exists(w => !w.down.ofSameButton(me))

    // Whether a wait is in progress for a down of the same button as down's
    def isWaitingFor(down: MouseEvent): Boolean =
        waiting.exists(_.down.sameEvent(down))

    // Whether a wait is in progress for a down at the point of me: a move there has not moved the
    // cursor
    def isWaitingAt(me: MouseEvent): Boolean =
        waiting.exists(w => Mouse.samePoint(w.down, me))

    // The excluded programs changed (a load: Context.selectProperties): a wait for a down at a point
    // excluded now ends as a move ends it (its down resent, its up at its physical up), as the
    // trigger pressed there would have passed (EventHandler.passExcludedWindowLR). Else the other
    // button pressed there would start scroll mode over the program excluded.
    def endIfExcluded(): Unit = waiting match {
        case Some(w) if Windows.isExcludedWindowAt(w.down.info.pt) =>
            logger.debug(s"wait Trigger (${w.down.name}): excluded now, resend")
            endByResend(w.down)
        case _ => ()
    }

    // Called by the mouse hook when the physical down (RightDown or LeftDown) is received
    // (suppressed). If the timer cannot be started (no message window, or SetTimer failed), the wait
    // times out at once (its down resent): it would last until the next event, and a button held
    // still would not reach the application (e.g. a long press). The pair cannot start scroll mode
    // then, as RawInput without the message window could not either.
    def start(down: MouseEvent): Unit = {
        if (!down.isDown)
            throw new IllegalArgumentException

        lastId += 1
        val id = lastId
        val timeout = ctx.getPollTimeout
        val w = Wait(id, down, Windows.pressIdOf(down), ctx.isKeyboardScrollMode, timeout)
        waiting = Some(w)
        if (!Host.startWaitTimer(timeout, () => onTimer(id))) {
            logger.warn("EventWaiter: no timer, timed out at once")
            endWait()
            fromTimeout(w)
        }
    }
}
