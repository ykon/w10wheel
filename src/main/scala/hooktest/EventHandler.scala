package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import com.sun.jna.platform.win32.WinDef.LRESULT
import com.sun.jna.platform.win32.WinUser.{ MSLLHOOKSTRUCT => HookInfo }

object EventHandler {
    private val ctx = Context
    private val logger = Logger.getLogger()

    private var lastEvent: MouseEvent = NonEvent(null)

    private var secondTriggerUp = false
    private var dragged = false

    // The press of the drag trigger that has not been a drag yet (dragPending): its moves are added
    // up (dragMoveX, dragMoveY: see addDragMove). Reset when it is a drag, or its scroll has ended.
    private var dragPending = false
    private var dragMoveX = 0
    private var dragMoveY = 0
    // The cursor has not been changed yet for the scroll of the drag trigger (changeDragCursor)
    private var dragCursorLeft = false

    private def resetDrag(): Unit = {
        dragPending = false
        dragCursorLeft = false
        dragMoveX = 0
        dragMoveY = 0
    }

    // The down of the single or drag trigger that started scroll mode (and was suppressed). Reset
    // by its up, or by the next down of its button (the up was missed, see checkSameLastEvent). An
    // up of another button (e.g. the trigger was changed by Reload while pressed), or without it,
    // has its down passed W10Wheel (e.g. pressed while paused), so the up passes.
    private var triggerStarted: MouseEvent = NonEvent(null)

    // The earlier down of the button of the down handled was suppressed, and no up of the button
    // has come since (the flag before procDown resets it for this down): the up was missed, the
    // buttons do not repeat (see checkSameLastEvent)
    private var earlierDownSuppressed = false

    // The downs that started scroll mode of a trigger before it was changed (changeTrigger), by
    // button (Mouse.buttonOf): changed again while pressed, there can be several. Their up is
    // suppressed before the handlers of the current trigger, which would handle it as their own
    // (e.g. the double trigger's wait would resend it). Reset by the up or the next down of the
    // button.
    private val canceledDowns = Array.fill(Remap.BUTTON_COUNT)(false)

    // The downs resent alone (the double trigger's pair: the wait timed out or was ended by a move)
    // whose up had not come when the trigger was changed (changeTrigger), by button: their up is
    // handled as theirs (endResentDown) before the handlers of the current trigger, which do not
    // know it (e.g. the middle trigger's would pass it: if the resent down has not reached the hook
    // yet, the up is dropped as alone, then the down as late, a lost click). Reset by the up or the
    // next down of the button.
    private val resentDowns = Array.fill(Remap.BUTTON_COUNT)(false)

    def initState: Unit = {
        lastEvent = NonEvent(null)
        secondTriggerUp = false
        dragged = false
        resetDrag()
        triggerStarted = NonEvent(null)
        java.util.Arrays.fill(canceledDowns, false)
        java.util.Arrays.fill(resentDowns, false)
    }

    private var __callNextHook: () => LRESULT = null

    def setCallNextHook(f: () => LRESULT) =
        __callNextHook = f

    def getCallNextHook: () => LRESULT = __callNextHook

    private def callNextHook: Option[LRESULT] = Some(__callNextHook())
    private def suppress: Option[LRESULT] = Some(new LRESULT(1))

    private def debug(msg: String, me: MouseEvent): Unit = {
        logger.debug(msg + ": " + me.name)
    }

    // The injected events pass: W10Wheel's own resends (checked by the hook before, see
    // Windows.dropResent) and those of other software. The resent downs and ups are sent in order by
    // InputSender (an up only after its down was sent), so they are passed as they come. The same
    // for all the handlers: the log only tells which kind passed.
    private def skipInjectedEvent(me: MouseEvent): Option[LRESULT] = {
        if (!Windows.isInjectedEvent(me)) {
            None
        }
        else if (Windows.isResendClickEvent(me)) {
            debug("pass resendClick event", me)
            callNextHook
        }
        else if (Windows.isResendEvent(me)) {
            debug("pass resend event", me)
            callNextHook
        }
        else if (Windows.isRemapEvent(me)) {
            debug("pass remap event", me)
            callNextHook
        }
        else {
            logger.info(s"pass other software event: ${me.name}")
            callNextHook
        }
    }

    private def checkEscape(me: MouseEvent): Option[LRESULT] = {
        if (Windows.getEscState) {
            debug("Esc: init state and exit scroll", me)
            ctx.initState
            callNextHook
        }
        else
            None
    }

    private def skipFirstUp(me: MouseEvent): Option[LRESULT] = {
        if (lastEvent == NonEvent(null)) {
            debug("skip first Up", me)
            callNextHook
        }
        else
            None
    }

    // The earlier press of the button of a down held scroll mode, and its up was missed: the press
    // of the single or drag trigger (triggerStarted), or one of the pair of the double trigger
    // (both downs suppressed, see EventWaiter.fromDown; earlierDownSuppressed). Not e.g. the middle
    // trigger's for an X1 down, nor a down passed in the double trigger's scroll mode after the
    // first up (the other button still holds it). By button, whatever the other buttons have done
    // since (lastEvent).
    private def isHeldByEarlierPress(down: MouseEvent): Boolean =
        triggerStarted.sameEvent(down) || (ctx.isPairButton(down) && earlierDownSuppressed)

    private def checkSameLastEvent(me: MouseEvent): Option[LRESULT] = {
        val held = me.isDown && isHeldByEarlierPress(me)
        if (me.isDown && (me.sameEvent(lastEvent) || held)) {
            // A down again with no up of the button between (the buttons do not repeat): the up of
            // the earlier press was missed (e.g. released on the secure desktop or over a window of
            // a higher integrity level). A new press: passed, its up would be handled by the state
            // of the earlier one (e.g. suppressed as the trigger's), leaving the button pressed. The
            // scroll mode that press held could not end by its up any more: it is taken for locked,
            // so that this down ends it (checkExitScrollDown, its up suppressed too). Only the
            // scroll mode of this button (isHeldByEarlierPress), also if other buttons were pressed
            // since.
            debug("down again (the up was missed)", me)
            if (held && ctx.isPressedMouseScrollMode)
                ctx.setReleasedScrollMode

            if (triggerStarted.sameEvent(me))
                triggerStarted = NonEvent(null)

            lastEvent = me
            None
        }
        else if (me.sameEvent(lastEvent)) {
            logger.warn(s"same last event: ${me.name}")
            callNextHook
        }
        else {
            lastEvent = me
            None
        }
    }

    private def checkExitScrollDown(me: MouseEvent): Option[LRESULT] = {
        if (ctx.isReleasedScrollMode) {
            debug("exit scroll mode (Released)", me)
            ctx.exitScrollMode
            ctx.LastFlags.setSuppressed(me)
            suppress
        }
        else
            None
    }

    // The scroll mode of the keyboard trigger is held: pressing a mouse trigger ends it. Its down is
    // suppressed, and so is its up (checkSuppressedDown). For the double triggers, see
    // passPressedScrollMode.
    private def checkExitOtherScroll(down: MouseEvent): Option[LRESULT] = {
        if (ctx.isPressedKeyboardScrollMode) {
            debug("exit scroll mode (other trigger)", down)
            ctx.exitScrollMode
            ctx.LastFlags.setSuppressed(down)
            suppress
        }
        else
            None
    }

    // While the keyboard trigger's scroll mode is held, the buttons that start the double
    // trigger's wait are handled as when not scrolling: if the trigger is pressed (the second down,
    // offered to the wait before, whichever button it is), it ends that scroll mode instead of
    // starting one (EventWaiter.fromDown), as another trigger does; otherwise the down is resent
    // (or the click) as usual
    private def passPressedScrollMode(down: MouseEvent): Option[LRESULT] = {
        val isTriggerButton = ctx.isWaitStartEvent(down)
        if (ctx.isPressedScrollMode && !(ctx.isPressedKeyboardScrollMode && isTriggerButton)) {
            debug("pass scroll mode (Pressed)", down)
            ctx.LastFlags.setPassed(down)
            callNextHook
        }
        else
            None
    }

    // The trigger pressed on the window of an excluded program (under the cursor, see
    // Windows.isExcludedWindowAt): its down passes, and its up (checkPassedDown), as when it is not
    // the trigger. Only where a wait would start: a scroll mode (and a wait) in progress gets the
    // down as before (e.g. the locked scroll mode ends). Not looked up for the other button of the
    // Left and Right triggers, which passes anyway (endNotTrigger). Nor while the keyboard trigger
    // holds scroll mode: its wait ends it (passPressedScrollMode), as the other triggers end it on
    // an excluded window (checkExitOtherScroll before passExcludedWindow).
    private def passExcludedWindowDouble(down: MouseEvent): Option[LRESULT] = {
        if (ctx.isWaitStartEvent(down) && !ctx.isPressedKeyboardScrollMode &&
            Windows.isExcludedWindowAt(down.info.pt)) {
            debug("pass (excluded program)", down)
            ctx.LastFlags.setPassed(down)
            callNextHook
        }
        else
            None
    }

    // As passExcludedWindowDouble for the single and drag triggers, where scroll mode would start: their
    // up passes as the up of a down that did not start it (passNotStartedTrigger)
    private def passExcludedWindow(down: MouseEvent): Option[LRESULT] = {
        if (Windows.isExcludedWindowAt(down.info.pt)) {
            debug("pass (excluded program)", down)
            callNextHook
        }
        else
            None
    }

    // The drag trigger pressed with one of the modifier keys chosen (ignoreDragWithShift...): as on an
    // excluded window, its down passes, and its up as the up of a down that did not start scroll
    // mode (passNotStartedTrigger), so that the press works as it does without W10Wheel (e.g. Alt +
    // right drag of a window tool). Only the keys down at the down: a key pressed or released after
    // it does not change the press.
    private def passModifierKeys(down: MouseEvent): Option[LRESULT] = {
        val pressed =
            (ctx.isIgnoreDragWithShift && Windows.getShiftState) ||
            (ctx.isIgnoreDragWithCtrl && Windows.getCtrlState) ||
            (ctx.isIgnoreDragWithAlt && Windows.getAltState) ||
            (ctx.isIgnoreDragWithWin && Windows.getWinState)
        if (pressed) {
            debug("pass (modifier key)", down)
            callNextHook
        }
        else
            None
    }

    private def checkExitScrollUp(me: MouseEvent): Option[LRESULT] = {
        if (ctx.isPressedMouseScrollMode) {
            if (ctx.checkExitScroll(me.info.time)) {
                debug("exit scroll mode (Pressed)", me)
                ctx.exitScrollMode
            }
            else {
                debug("continue scroll mode (Released)", me)
                ctx.setReleasedScrollMode
            }

            suppress
        }
        else
            None
    }

    private def checkExitScrollUpDouble(up: MouseEvent): Option[LRESULT] = {
        if (ctx.isPressedMouseScrollMode) {
            if (!secondTriggerUp) {
                debug("ignore first up", up)
            }
            else if (ctx.checkExitScroll(up.info.time)) {
                debug("exit scroll mode (Pressed)", up)
                ctx.exitScrollMode
            }
            else {
                debug("continue scroll mode (Released)", up)
                ctx.setReleasedScrollMode
            }

            // Its down was suppressed (EventWaiter.fromDown): handled
            ctx.LastFlags.getAndReset_SuppressedDown(up)
            secondTriggerUp = !secondTriggerUp
            suppress
        }
        else
            None
    }

    private def offerEventWaiter(me: MouseEvent): Option[LRESULT] = {
        // The up of the other button than the waiting down, whose own down did not reach the
        // application (e.g. suppressed by a wait canceled when Pause was turned on): an up
        // without a down, dropped (Windows.dropLoneUpOf, as the hook would drop it passed).
        // Suppressed here, before the next case, which would end the wait: the wait goes on.
        if (me.isUp && EventWaiter.isWaitingOtherThan(me) && Windows.dropLoneUpOf(me)) {
            debug("suppress (up without its down, other button)", me)
            suppress
        }
        // The up of the other button than the waiting down, whose down passed with no record of it
        // (the other button of the Left or Right trigger, not the trigger's; or pressed while
        // paused): the wait ends, the waiting down resent at once, and the up passes as it is (as
        // checkPassedDown, endNotTrigger). Not resent after that down: pressed again at once
        // (passed, not the trigger's), the button would have its down before that up (down, down,
        // up).
        else if (me.isUp && EventWaiter.isWaitingOtherThan(me)) {
            if (EventWaiter.endByResend(me))
                debug("the wait ended (its down resent)", me)
            None
        }
        // A down of the button whose down is waiting (the up was missed, or of another mouse): not
        // the second down of the trigger (the same button would start scroll mode). A new press,
        // as for checkSameLastEvent: the wait is canceled (its down is not resent: the hook would
        // drop it, its press is not the current one, see Windows.dropResent), this down is handled
        // after.
        else if (me.isDown && EventWaiter.isWaitingFor(me)) {
            debug("cancel the wait (down of the waiting button)", me)
            EventWaiter.cancel()
            None
        }
        else if (EventWaiter.offer(me)) {
            debug("success to offer", me)
            // The second down starts the double trigger's scroll mode: no up of the pair counted
            // yet (the count of an earlier one may remain, e.g. when the keyboard trigger took over
            // its scroll)
            if (me.isDown) secondTriggerUp = false
            suppress
        }
        else
            None
    }

    private def checkSuppressedDown(up: MouseEvent): Option[LRESULT] = {
        if (ctx.LastFlags.getAndReset_SuppressedDown(up)) {
            debug(s"suppress (checkSuppressedDown)", up)
            suppress
        }
        else
            None
    }

    // The physical up of a down resent alone: it passes if that down has passed the hook as the
    // button itself (Windows.takeResentDownPassed). If not (still queued, or sent as another
    // button), the up of the button sent is resent after it, and this one suppressed. The last
    // event is this up, as checkSameLastEvent would set it.
    private def endResentDown(up: MouseEvent): Option[LRESULT] = {
        lastEvent = up
        if (Windows.takeResentDownPassed(up)) {
            debug("pass (the resent down has passed)", up)
            callNextHook
        }
        else {
            debug("resendUp and suppress (endResentDown)", up)
            Windows.resendUp(up)
            suppress
        }
    }

    // Also before skipFirstUp (doubleUp): the flag is of this press (reset at its down), e.g. the
    // last event was reset by a trigger change after the down was resent
    private def checkResentDown(up: MouseEvent): Option[LRESULT] =
        if (ctx.LastFlags.getAndReset_ResentDown(up)) endResentDown(up) else None

    // The other button of the pair waiting (a down passed, e.g. over an excluded window, then the
    // other pressed out of it): its wait ends, the waiting down resent at once, as the Rust version
    // does (it would wait for the timeout, and the button pressed again within it make the pair).
    // The up passes as it is, not resent after that down (pressed again, passed over the excluded
    // window, the button would have its down before that up).
    private def checkPassedDown(up: MouseEvent): Option[LRESULT] = {
        if (ctx.LastFlags.getAndReset_PassedDown(up)) {
            if (EventWaiter.isWaitingOtherThan(up) && EventWaiter.endByResend(up))
                debug("the wait ended (its down resent)", up)
            debug("pass (checkPassedDown)", up)
            callNextHook
        }
        else
            None
    }

    private def checkTriggerWaitStart(me: MouseEvent): Option[LRESULT] = {
        if (ctx.isWaitStartEvent(me)) {
            debug("start wait trigger", me)
            EventWaiter.start(me)
            suppress
        }
        else
            None
    }

    private def checkKeySendMiddle(me: MouseEvent): Option[LRESULT] = {
        val w = Windows
        if (ctx.isSendMiddleClick && (w.getShiftState || w.getCtrlState || w.getAltState)) {
            logger.debug("send middle click")
            w.sendMiddleClick(me.info)
            ctx.LastFlags.setSuppressed(me)
            suppress
        }
        else
            None
    }

    // Scroll mode could not start (RawInput could not be registered, see Context.Scroll.start, or
    // W10Wheel is exiting): the down of the trigger passes, as if its button were not a trigger,
    // and so does its up (not the started trigger: passNotStartedTrigger). Suppressed, the click
    // would be lost (no scroll, and no click resent at the up).
    private def passNotStartedScroll(me: MouseEvent): Option[LRESULT] = {
        if (!ctx.isScrollMode) {
            debug("pass (scroll mode not started)", me)
            callNextHook
        }
        else
            None
    }

    private def checkTriggerScrollStart(me: MouseEvent): Option[LRESULT] = {
        if (ctx.isTriggerEvent(me)) {
            debug("start scroll mode", me);
            ctx.startScrollMode(me.info)
            passNotStartedScroll(me).orElse {
                triggerStarted = me
                suppress
            }
        }
        else
            None
    }

    private def passNotDragTrigger(me: MouseEvent): Option[LRESULT] = {
        if (!ctx.isDragTriggerEvent(me)) {
            debug("pass not trigger", me)
            callNextHook
        }
        else
            None
    }

    private def startScrollDrag(me: MouseEvent): Option[LRESULT] = {
        debug("start scroll mode (Drag)", me);
        ctx.startScrollMode(me.info)
        passNotStartedScroll(me).orElse {
            triggerStarted = me

            resetDrag()
            dragPending = true
            dragCursorLeft = true
            dragged = false

            suppress
        }
    }

    private def passNotStartedTrigger(up: MouseEvent): Option[LRESULT] = {
        if (triggerStarted.sameButton(up)) {
            triggerStarted = NonEvent(null)
            None
        }
        else {
            debug("pass (the down passed)", up)
            callNextHook
        }
    }

    // The drag is not the pressed scroll mode any more: the keyboard trigger has started scroll
    // mode since (maybe ended already). Its up neither continues nor ends it (nor resends a
    // click), and its down started the drag (suppressed), so the up is suppressed.
    private def suppressNotDragScroll(up: MouseEvent): Option[LRESULT] = {
        if (!ctx.isPressedMouseScrollMode) {
            debug("suppress (not drag scroll mode)", up)
            suppress
        }
        else
            None
    }

    private def continueScrollDrag(up: MouseEvent): Option[LRESULT] = {
        if (ctx.isDraggedLock && isDragged) {
            debug("continueScrollDrag (Released)", up)
            ctx.setReleasedScrollMode
            suppress
        }
        else
            None
    }

    private def exitAndResendDrag(me: MouseEvent): Option[LRESULT] = {
        debug("exit scroll mode (Drag)", me)
        val dragged = isDragged
        ctx.exitScrollMode
        resetDrag()

        if (!dragged) {
            debug("resend click", me)
            Windows.resendClick(Windows.pressOf(me), Mouse.clickOf(me))
        }

        suppress
    }

    private def passNotTrigger(me: MouseEvent): Option[LRESULT] = {
        if (!ctx.isTriggerEvent(me)) {
            debug("pass not trigger", me)
            callNextHook
        }
        else
            None
    }

    private def endCallNextHook(me: MouseEvent, msg: String): Option[LRESULT] = {
        logger.debug(msg)
        callNextHook
    }

    private def endNotTrigger(me: MouseEvent): Option[LRESULT] = {
        endCallNextHook(me, s"endNotTrigger: ${me.name}")
    }

    private def endPass(me: MouseEvent): Option[LRESULT] = {
        endCallNextHook(me, s"endPass: ${me.name}")
    }

    private def endIllegalState(me: MouseEvent): Option[LRESULT] = {
        logger.warn(s"illegal state: ${me.name}")
        suppress
    }

    type Checkers = List[MouseEvent => Option[LRESULT]]

    // The result of the first checker that decides
    private def getResult(cs: Checkers, me: MouseEvent): LRESULT =
        cs.iterator.flatMap(_(me)).next()

    private def doubleDown(me: MouseEvent): LRESULT = {
        //logger.debug("doubleDown")
        val cs: Checkers = List(
            skipInjectedEvent,
            checkSameLastEvent,
            // (the flags of the earlier press are reset by procDown)
            // A wait in progress gets the down first, whatever the scroll mode: started during the
            // keyboard trigger's scroll mode, the second down ends it (see EventWaiter.fromDown),
            // also if it is locked now (the keyboard trigger released quickly in between); it would
            // not be offered after checkExitScrollDown, and the wait would resend its down
            offerEventWaiter,
            checkExitScrollDown,
            passPressedScrollMode,
            // Only to start a wait: scroll mode is left, and a wait in progress gets the down,
            // also on the excluded window (or the wait would resend its down after this one)
            passExcludedWindowDouble,
            checkTriggerWaitStart,
            endNotTrigger
        )

        getResult(cs, me)
    }

    private def doubleUp(me: MouseEvent): LRESULT = {
        //logger.debug("doubleUp")
        val cs: Checkers = List(
            skipInjectedEvent,
            checkEscape,
            // The down was resent: if it is not sent yet, its up must be resent after it, even
            // without a last event (skipFirstUp would pass this up, and the hook drop the down)
            checkResentDown,
            skipFirstUp,
            checkSameLastEvent,
            checkPassedDown,
            checkExitScrollUpDouble,
            offerEventWaiter,
            checkSuppressedDown,
            endNotTrigger
        )

        getResult(cs, me)
    }

    private def singleDown(me: MouseEvent): LRESULT = {
        //logger.debug("singleDown")
        val cs: Checkers = List(
            skipInjectedEvent,
            checkSameLastEvent,
            checkExitScrollDown,
            passNotTrigger,
            checkExitOtherScroll,
            // Also before the middle click it would send (Send MiddleClick): the button as it is
            passExcludedWindow,
            checkKeySendMiddle,
            checkTriggerScrollStart,
            endIllegalState
        )

        getResult(cs, me)
    }

    private def singleUp(me: MouseEvent): LRESULT = {
        //logger.debug("singleUp")
        val cs: Checkers = List(
            skipInjectedEvent,
            checkEscape,
            skipFirstUp,
            checkSameLastEvent,
            checkSuppressedDown,
            passNotTrigger,
            passNotStartedTrigger,
            checkExitScrollUp,
            endIllegalState
        )

        getResult(cs, me)
    }

    private def dragDown(me: MouseEvent): LRESULT = {
        //logger.debug("dragDown")
        val cs: Checkers = List(
            skipInjectedEvent,
            checkSameLastEvent,
            checkExitScrollDown,
            passNotDragTrigger,
            checkExitOtherScroll,
            // Before passExcludedWindow, which it passes as: no window looked up with a modifier key
            passModifierKeys,
            passExcludedWindow,
            startScrollDrag
        )

        getResult(cs, me)
    }

    private def dragUp(me: MouseEvent): LRESULT = {
        //logger.debug("dragUp")
        val cs: Checkers = List(
            skipInjectedEvent,
            checkEscape,
            skipFirstUp,
            checkSameLastEvent,
            checkSuppressedDown,
            passNotDragTrigger,
            passNotStartedTrigger,
            suppressNotDragScroll,
            continueScrollDrag,
            exitAndResendDrag
        )

        getResult(cs, me)
    }

    // While the double trigger waits (a down of the pair), another button (not of the pair) ends
    // the wait, as the Rust version does: the waiting down is resent at once (EventWaiter), not
    // after the timeout nor after the other button's whole click, and its up comes at its
    // physical up (checkResentDown). The other button's down and up pass as they are (as the hook
    // returns: the application gets them just before the resent down). Not resent after the waiting
    // down: the button pressed again before the sender has sent its up would have its down before
    // that up (X1 down, down, up). Not an up whose down reached no application (Windows.isLoneUp):
    // dropped (Hook), and the wait goes on, as for the other button of the pair (offerEventWaiter).
    // Then the event is handled as when no wait is in progress: a down before the end of a released
    // scroll (it ends the wait too, as in the Rust version, and the scroll, suppressed).
    private def endWaitByOtherButton(me: MouseEvent): Option[LRESULT] = {
        val isOther = !ctx.isPairButton(me)
        if (isOther && EventWaiter.isWaitingOtherThan(me) && !(me.isUp && Windows.isLoneUp(me)) &&
            EventWaiter.endByResend(me))
            debug("the wait ended (its down resent)", me)
        None
    }

    // As the other handlers, the injected events (of other software, or resent by W10Wheel) pass
    // first: they neither end the locked scroll mode nor initialize the state (Escape)
    private def noneDown(me: MouseEvent): LRESULT = {
        //logger.debug("noneDown")
        val cs: Checkers = List(
            skipInjectedEvent,
            endWaitByOtherButton,
            checkExitScrollDown,
            endPass
        )

        getResult(cs, me)
    }

    private def noneUp(me: MouseEvent): LRESULT = {
        //logger.debug("noneUp")
        val cs: Checkers = List(
            skipInjectedEvent,
            checkEscape,
            checkSuppressedDown,
            endWaitByOtherButton,
            endPass
        )

        getResult(cs, me)
    }

    private type Handler = MouseEvent => LRESULT

    // The handlers (down, up) of the trigger, by button (Mouse.buttonOf): the double trigger's for
    // the buttons of its pair, the single trigger's for the middle and X buttons (a single
    // trigger's handlers pass the buttons that are not it), the drag trigger's for all
    private def handlersOfTrigger: Array[(Handler, Handler)] = {
        def handlersOf(button: Int): (Handler, Handler) = ctx.getPair match {
            case Some((a, b)) =>
                if (button == a || button == b) (doubleDown, doubleUp) else (noneDown, noneUp)
            case None if ctx.isSingleTrigger =>
                if (button >= 2) (singleDown, singleUp) else (noneDown, noneUp)
            case None if ctx.isDragTrigger => (dragDown, dragUp)
            case None => (noneDown, noneUp)
        }
        logger.debug("set the handlers of the trigger")
        Array.tabulate(Remap.BUTTON_COUNT)(handlersOf)
    }

    // Those of the default trigger at first: also used if the properties cannot be read at startup
    // (nothing is applied then, see Context.loadProperties), then set by changeTrigger (the whole
    // table at once)
    @volatile private var handlers: Array[(Handler, Handler)] = handlersOfTrigger

    // Before the handlers of the trigger (see canceledDowns)
    private def procDown(d: MouseEvent): LRESULT = {
        val i = Mouse.buttonOf(d)
        earlierDownSuppressed = false
        if (!Windows.isInjectedEvent(d)) {
            canceledDowns(i) = false
            resentDowns(i) = false

            // Before the reset (see checkSameLastEvent)
            earlierDownSuppressed = ctx.LastFlags.isSuppressedDown(d)

            // A new press: the state of the earlier one (resent, suppressed, passed) is reset
            // whatever the trigger, for all the buttons (only the double trigger's handlers did, so
            // after changing the trigger they could take e.g. the next up for that of a resent or
            // suppressed down, and the missed up of a suppressed middle down would make the up of
            // the next middle click suppressed)
            ctx.LastFlags.resetFor(d)

            // A button pressed stops the inertial scroll, and acts as always
            Inertia.stop(d.info.time)
        }

        handlers(i)._1(d)
    }

    private def procUpBody(u: MouseEvent): LRESULT = {
        val i = Mouse.buttonOf(u)
        val physical = !Windows.isInjectedEvent(u)
        if (physical && canceledDowns(i)) {
            canceledDowns(i) = false

            // As the handlers do for an up: Esc initializes the state (and passes the up), and the
            // up is the last event (or the next down of the button would be taken as the same)
            checkEscape(u) match {
                case Some(res) => res
                case None =>
                    debug("suppress (the down was canceled by changing the trigger)", u)
                    lastEvent = u
                    suppress.get
            }
        }
        else if (physical && resentDowns(i)) {
            resentDowns(i) = false

            // As checkResentDown does (after Esc, as doubleUp)
            checkEscape(u).orElse(endResentDown(u)).get
        }
        else
            handlers(i)._2(u)
    }

    private def procUp(u: MouseEvent): LRESULT = {
        val res = procUpBody(u)

        // The press is over: its state (resent, suppressed, passed) is not needed any more, reset
        // it whatever handled the up (e.g. after changing the trigger, the handlers of the new
        // one do not use it, and it would be taken for that of a later up whose down was not
        // seen)
        if (!Windows.isInjectedEvent(u))
            ctx.LastFlags.resetFor(u)

        res
    }

    def leftDown(info: HookInfo): LRESULT = {
        //logger.debug("leftDown")
        procDown(LeftDown(info))
    }

    def leftUp(info: HookInfo): LRESULT = {
        //logger.debug("leftUp");
        procUp(LeftUp(info))
    }

    def rightDown(info: HookInfo): LRESULT = {
        //logger.debug("rightDown")]
        procDown(RightDown(info))
    }

    def rightUp(info: HookInfo): LRESULT = {
        //logger.debug("rightUp")
        procUp(RightUp(info))
    }

    def middleDown(info: HookInfo): LRESULT = {
        procDown(MiddleDown(info))
    }

    def middleUp(info: HookInfo): LRESULT = {
        procUp(MiddleUp(info))
    }

    def xDown(info: HookInfo): LRESULT = {
        Mouse.xButtonOf(info.mouseData) match {
            case Some(3) => procDown(X1Down(info))
            case Some(_) => procDown(X2Down(info))
            case None => callNextHook.get
        }
    }

    def xUp(info: HookInfo): LRESULT = {
        Mouse.xButtonOf(info.mouseData) match {
            case Some(3) => procUp(X1Up(info))
            case Some(_) => procUp(X2Up(info))
            case None => callNextHook.get
        }
    }

    // The press of the drag trigger is a drag (its click is not resent at the up) if the cursor
    // would have moved from the start point (scroll mode suppresses the moves), or if it has
    // scrolled (Context.isScrolled: the scroll uses RawInput, a slight move with enhanced pointer
    // precision can scroll without moving the cursor, and so can a move toward the edge of the
    // screen from it). Not for a move of other software (injected), nor for one that neither moved
    // the cursor nor scrolled: the click is resent then, the scroll and the click never both.
    // With dragThreshold (more than 0), the moves of the cursor are added up by axis (the
    // distances of each from the start point: the cursor stays there), and it is a drag once one
    // of them is more than it (e.g. the slight drift of a pointing stick is not). Until then the
    // scroll is held (Context.isScrollHeld: nothing scrolled, the moves within it are dropped), so
    // it has not scrolled. A move toward an edge the cursor is at is not seen by the hook (its
    // point stops there): not added up, it is a click (a press at an edge is meant to click, e.g.
    // the taskbar).
    private def isDragged: Boolean =
        dragged || ctx.isScrolled

    // The distances of a move from the start point, by axis: 0 for a move of other software
    private def dragDistance(info: HookInfo): (Int, Int) =
        if (Windows.isInjectedEvent(Move(info)))
            (0, 0)
        else {
            val (sx, sy) = ctx.getScrollStartPoint
            (math.abs(info.pt.x - sx), math.abs(info.pt.y - sy))
        }

    // The distances of the moves of the drag trigger added up: a drag once one is more than
    // dragThreshold. Only for the drag trigger's own scroll, pressed or locked after it (draggedLock):
    // the keyboard trigger's is not its drag.
    private def addDragMove(x: Int, y: Int): Unit = {
        if (dragPending && !ctx.isKeyboardScrollMode && (x != 0 || y != 0)) {
            dragMoveX += x
            dragMoveY += y
            val threshold = ctx.getDragThreshold
            if (dragMoveX > threshold || dragMoveY > threshold) {
                ctx.releaseScrollHeld()
                changeDragCursor()

                dragPending = false
                dragged = true
            }
        }
    }

    // Once a drag: at its first move, or at its first wheel event if it comes before (VH Adjuster
    // changes it by the direction instead: Windows.changeCursorVHD)
    private def changeDragCursor(): Unit = {
        if (dragCursorLeft) {
            dragCursorLeft = false
            if (ctx.isCursorChange && !Windows.isVhAdjusting)
                Windows.changeCursorV
        }
    }

    // The first wheel event of a scroll is sent (Context.setScrolled): the cursor of a drag may not
    // have moved (e.g. a move toward the edge of the screen from it). Not for the keyboard trigger's
    // scroll, which changes it at its start.
    def dragScrolled(): Unit = {
        if (!ctx.isKeyboardScrollMode)
            changeDragCursor()
    }

    def move(info: HookInfo): LRESULT = {
        if (ctx.isScrollMode) {
            if (dragPending) {
                val (x, y) = dragDistance(info)
                addDragMove(x, y)
            }
            //Windows.sendWheel(info.pt)
            //Windows.sendWheel(info.pt.x, info.pt.y)
            suppress.get
        }
        // The moves of other software (injected) and those at the point of the waiting down (the
        // cursor has not moved) do not end the double trigger's wait (its down would be resent as
        // for a drag): they pass
        else if (Windows.isInjectedEvent(Move(info)) || EventWaiter.isWaitingAt(Move(info))) {
            callNextHook.get
        }
        else if (EventWaiter.offer(Move(info))) {
            logger.debug("success to offer: Move")
            suppress.get
        }
        else
            callNextHook.get
    }

    // While the devices are told apart (Devices.isFiltering), the moves of scroll mode and of the double
    // trigger's wait are held back in the hook (holdMove), suppressed: whose they are is known only at
    // the WM_INPUT of the next move, which comes after the hook. Decided then, all at once
    // (judgeHeldMoves): those of a device used for scrolling do what move does, the others nothing. Not
    // one by one: several moves can come as one WM_INPUT. Kept: whether there are some, their distances
    // from the start point (addDragMove), and the scroll mode or the wait they were in: they are dropped
    // once it has ended.
    private var isMoveHeld = false
    private var heldX = 0
    private var heldY = 0
    private var heldIn = (0, 0)

    def discardHeldMoves(): Unit = {
        isMoveHeld = false
        heldX = 0
        heldY = 0
    }

    private def currentScrollAndWait: (Int, Int) = (ctx.getScrollId, EventWaiter.waitId)

    def holdMove(info: HookInfo): Unit = {
        val now = currentScrollAndWait
        if (heldIn != now) {
            discardHeldMoves()
            heldIn = now
        }
        isMoveHeld = true
        if (ctx.isScrollMode) {
            val (x, y) = dragDistance(info)
            heldX += x
            heldY += y
        }
    }

    // scrolls: they are of a device used for scrolling
    def judgeHeldMoves(scrolls: Boolean): Unit = {
        if (isMoveHeld) {
            val (x, y) = (heldX, heldY)
            discardHeldMoves()
            if (scrolls && heldIn == currentScrollAndWait) {
                if (ctx.isScrollMode) addDragMove(x, y) else EventWaiter.endNow()
            }
        }
    }

    // The device that pressed a button has been removed: its up does not come. What the button did is
    // forgotten (its scroll mode has been left, see DeviceFilter). Not the last event: a button of
    // another device can still be pressed, whose up would be taken for the first one (skipFirstUp), its
    // scroll mode going on. Left a down, it changes nothing for the next down of the button
    // (checkSameLastEvent).
    def forgetButton(button: Int): Unit = {
        if (triggerStarted.isDown && Mouse.buttonOf(triggerStarted) == button)
            triggerStarted = NonEvent(null)
        canceledDowns(button) = false
        resentDowns(button) = false
        ctx.LastFlags.resetButton(button)
        if (!ctx.isScrollMode) {
            resetDrag()
            dragged = false
            secondTriggerUp = false
        }
    }

    // changed: the trigger has changed (not on every properties load)
    def changeTrigger(changed: Boolean): Unit = {
        logger.debug("changeTrigger: EventHandler")

        handlers = handlersOfTrigger

        // The handlers of the old trigger are not used any more, so its scroll mode would not end
        // (e.g. the up of the drag trigger is not handled as such). End it (not the keyboard
        // trigger's), and suppress the up of its down before the new handlers (see canceledDowns).
        if (changed) {
            // A pending double trigger's wait would still resend its down: cancel it, the down was
            // suppressed and so is its up
            EventWaiter.cancel() match {
                case Some(down) if down.isDown => canceledDowns(Mouse.buttonOf(down)) = true
                case _ => ()
            }

            if (ctx.isScrollMode && !ctx.isKeyboardScrollMode) {
                logger.debug("changeTrigger: exit scroll mode")
                ctx.exitScrollMode
            }

            if (triggerStarted.isDown)
                canceledDowns(Mouse.buttonOf(triggerStarted)) = true

            // The downs suppressed by the old trigger (e.g. the double trigger's pair) too: the new
            // handlers could take their up first (e.g. a new double trigger's wait)
            ctx.LastFlags.takeSuppressedDowns.zipWithIndex.foreach { case (b, i) =>
                if (b) canceledDowns(i) = true
            }

            // The downs resent alone (the wait timed out or was ended by a move): their up is
            // handled as theirs before the new handlers, which do not know it (see resentDowns)
            ctx.LastFlags.takeResentDowns.zipWithIndex.foreach { case (b, i) =>
                if (b) resentDowns(i) = true
            }

            triggerStarted = NonEvent(null)
            resetDrag()
            dragged = false
            secondTriggerUp = false

            // Some handlers do not record the last event (none trigger): the event recorded by the
            // old ones could stay a down after its up, so that the next down was taken as the same
            lastEvent = NonEvent(null)
        }
    }
}