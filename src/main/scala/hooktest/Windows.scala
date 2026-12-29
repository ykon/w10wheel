package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

//import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent._

import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.Memory;
import com.sun.jna.ptr.IntByReference
import com.sun.jna.platform.win32._
import com.sun.jna.platform.win32.BaseTSD.ULONG_PTR
import com.sun.jna.platform.win32.WinDef._
import com.sun.jna.platform.win32.WinUser._

import win32ex._
import win32ex.User32Ex._

import com.sun.jna.platform.win32.WinUser.{ KBDLLHOOKSTRUCT => KHookInfo }
import com.sun.jna.platform.win32.WinUser.{ MSLLHOOKSTRUCT => HookInfo }

import java.util.Random

import ProgramSettings.ScrollSettings

object Windows {
    private val ctx = Context
    private val logger = Logger.getLogger()
    private val u32 = User32.INSTANCE
    private val u32ex = User32Ex.INSTANCE
    private val k32 = Kernel32.INSTANCE
    //private val shcore = Shcore.INSTANCE


    private val rawInputSize = new RAWINPUT().size()

    private def procRawInput(lParam: LPARAM): Boolean = {
        val pcbSize = new IntByReference
        val cbSizeHeader = new RAWINPUTHEADER().size()

        def getRawInputData(data: Pointer) =
            u32ex.GetRawInputData(lParam.toPointer(), RID_INPUT, data, pcbSize, cbSizeHeader)

        // usFlags can have other bits with a relative move (e.g. MOUSE_MOVE_NOCOALESCE)
        def isMouseMoveRelative(ri: RAWINPUT) =
            ri.header.dwType == RIM_TYPEMOUSE && (ri.mouse.usFlags & MOUSE_MOVE_ABSOLUTE) == 0

        // Not smaller than RAWINPUT (a mouse input, the only device registered): it is read whole
        // from the buffer, which would be read past otherwise
        if (getRawInputData(null) == 0 && pcbSize.getValue >= rawInputSize) {
            // Freed after each WM_INPUT (as W10Wheel.NET does), not left to the GC (Cleaner):
            // there is one for each mouse report while scrolling
            val buf = new Memory(pcbSize.getValue)
            try {
                if (getRawInputData(buf) == pcbSize.getValue) {
                    val ri = new RAWINPUT(buf)

                    if (isMouseMoveRelative(ri)) {
                        val rm = ri.mouse
                        sendWheelRaw(u32ex.GetMessageTime(), rm.lLastX, rm.lLastY)
                        return true
                    }
                }
            }
            finally {
                buf.close()
            }
        }

        false
    }

    // The window that receives RawInput (WM_INPUT while scrolling), the timers of the double
    // trigger's wait and of the inertial scroll (WM_TIMER), the close by the Restart Manager, and the
    // suspend and resume, the lock and unlock (SessionEvents). On the hook thread (as in the SWT version and W10Wheel.NET): WM_INPUT is handled between the hook
    // procedures, never while one changes the state of scroll mode (e.g. the scroll ended: no wheel
    // sent nor cursor changed after it). (The mode of the apps is watched in the registry: Theme.)
    private val windowProc = new WindowProc {
        override def callback(hwnd: HWND, uMsg: Int, wParam: WPARAM, lParam: LPARAM): LRESULT = {
            uMsg match {
                // Then DefWindowProc, also when handled: for RIM_INPUT (input in the foreground) the
                // system needs it to clean up (see WM_INPUT)
                case WM_INPUT =>
                    procRawInput(lParam)
                // W10Wheel alone asked to close, the session going on (WM_ENDSESSION with wParam TRUE
                // and ENDSESSION_CLOSEAPP, sent by the Restart Manager, e.g. for an update of files
                // it uses): it exits as by Exit (the message loop ends, and the exit is done after
                // it, W10Wheel.main). Mostly the JVM has been ended by then: AWT ends it at the
                // query (see W10Wheel.procExit). wParam FALSE: canceled after the query. The end of
                // the session is not handled: the process is ended with it.
                case WM_ENDSESSION =>
                    if (wParam.intValue != 0 && (lParam.longValue & ENDSESSION_CLOSEAPP) != 0) {
                        logger.debug("WM_ENDSESSION: close app (Restart Manager)")
                        ctx.exitAction()
                    }
                    return new LRESULT(0)
                // The timers of the double trigger's wait (Host.startWaitTimer) and of the inertial
                // scroll (Host.startGlideTimer)
                case WM_TIMER =>
                    Host.timerTicked(wParam.longValue)
                    return new LRESULT(0)
                // The suspend and resume, the lock and unlock (see SessionEvents.procMessage)
                case WM_POWERBROADCAST | WM_SESSION_CHANGE =>
                    SessionEvents.procMessage(uMsg, wParam.intValue)
                case _ => {}
            }

            u32.DefWindowProc(hwnd, uMsg, wParam, lParam)
        }
    }
    
    private val CLASS_NAME = Context.PROGRAM_NAME + "_WM"

    // Explorer started again: the tray icon is added again by AWT (its hidden window)
    private val TaskbarCreated = u32.RegisterWindowMessage("TaskbarCreated")

    @volatile private var messageHwnd: HWND = null
    // null if it could not be made
    def getMessageWindow: HWND = messageHwnd

    // A top-level window (not message-only): WM_ENDSESSION, WM_POWERBROADCAST and
    // WM_WTSSESSION_CHANGE are sent to the top-level windows only.
    // Made on the hook thread before the hooks (W10Wheel.init): its messages are dispatched by the
    // loop of that thread (HookThread).
    //
    // As administrator, TaskbarCreated (sent by Explorer, not as administrator) is blocked by
    // Windows (UIPI) unless allowed: for the process (AWT does not allow it for its window, and the
    // tray icon would not come back after Explorer restarts).
    def createMessageWindow(): Unit = {
        if (!u32ex.ChangeWindowMessageFilter(TaskbarCreated, MSGFLT_ADD))
            logger.warn("ChangeWindowMessageFilter (TaskbarCreated): " + getLastErrorMessage)

        val wx = new WNDCLASSEX
        wx.lpszClassName = CLASS_NAME
        wx.lpfnWndProc = windowProc

        val hwnd =
            if (u32.RegisterClassEx(wx).intValue() != 0)
                u32.CreateWindowEx(0, CLASS_NAME, null, 0, 0, 0, 0, 0, null, null, null, null)
            else
                null

        if (hwnd == null)
            logger.warn("Failed create the message window: " + getLastErrorMessage)
        messageHwnd = hwnd
    }

    // false if the hook was not installed any more (e.g. removed by Windows for a timeout)
    def unhook(hhk: HHOOK): Boolean =
        u32.UnhookWindowsHookEx(hhk)

    def setHook(proc: LowLevelMouseProc) = {
        val hMod = k32.GetModuleHandle(null)
        u32.SetWindowsHookEx(WH_MOUSE_LL, proc, hMod, 0)
    }

    def setHook(proc: LowLevelKeyboardProc) = {
        val hMod = k32.GetModuleHandle(null)
        u32.SetWindowsHookEx(WH_KEYBOARD_LL, proc, hMod, 0)
    }

    def createInputArray(size: Int) =
        new INPUT().toArray(size).asInstanceOf[Array[INPUT]]

    private val rand = new Random

    // Positive (not zero): dwExtraInfo is pointer-sized, and a negative Int would be sign-extended
    private def createRandomNumber: Int =
        1 + rand.nextInt(Int.MaxValue - 1)

    private val resendTag = createRandomNumber
    // Not the same as resendTag: a click would be taken for another resend
    private val resendClickTag = {
        var res = createRandomNumber
        while (res == resendTag)
            res = createRandomNumber
        res
    }

    // LLMHF_INJECTED, LLMHF_LOWER_IL_INJECTED
    // https://msdn.microsoft.com/en-ca/library/windows/desktop/ms644970(v=vs.85).aspx
    // Events injected from a lower integrity level process have both bits set (flags = 3),
    // so test the bits instead of comparing the whole value.
    def isInjectedEvent(me: MouseEvent): Boolean =
        isInjected(me.info)

    // Not the inputs of the test agent in the E2E test build (E2E.isInput)
    private def isInjected(info: HookInfo): Boolean =
        (info.flags & 0x3) != 0 && !E2E.isInput(info.dwExtraInfo.longValue())

    // Not the same as resendTag and resendClickTag: the buttons sent for a remapped button (see
    // applyDirectRemap), passed by the triggers and not remapped again
    private val remapTag = {
        var res = createRandomNumber
        while (res == resendTag || res == resendClickTag)
            res = createRandomNumber
        res
    }

    // The kind of a resent (or remapped) input, the physical button it is for (its source: the
    // button sent may be another one, Remap), and the ID of the physical press it is for, in the
    // upper half of dwExtraInfo (resendTag or remapTag in the lower half): see dropResent. W10Wheel
    // runs as a 64-bit process only (x64), so dwExtraInfo has 64 bits.
    private enum ResendKind(val bits: Long) {
        case Plain extends ResendKind(0)   // passed as is (e.g. a down and up pair)
        case Down extends ResendKind(1)    // a down resent alone (its up comes later)
        case Release extends ResendKind(2) // the up resent for a down resent alone
    }

    private val PRESS_ID_MASK = 0xFFFFF

    private def taggedExtra(tag: Int, kind: ResendKind, srcButton: Int, press: Int): Long = {
        val upper = (kind.bits << 24) | ((srcButton & 0xF).toLong << 20) | (press & PRESS_ID_MASK).toLong
        (upper << 32) | tag.toLong
    }

    private def resendExtra(kind: ResendKind, srcButton: Int, press: Int): Long =
        taggedExtra(resendTag, kind, srcButton, press)

    private def remapExtra(kind: ResendKind, srcButton: Int, press: Int): Long =
        taggedExtra(remapTag, kind, srcButton, press)

    // The kind, the source button and the press in the upper half of dwExtraInfo (see taggedExtra):
    // None for kind bits of none or a source that is not a button (not W10Wheel's: passed as the
    // others)
    private def decodeKind(extra: Long): Option[(ResendKind, Int, Int)] = {
        val upper = extra >>> 32
        val press = (upper & PRESS_ID_MASK).toInt
        val srcButton = ((upper >>> 20) & 0xF).toInt
        // The bits of each kind (ResendKind.bits), matched: not looked up in ResendKind.values (a
        // new array at each call), in the hook
        val kind = (upper >>> 24) match {
            case 0L => Some(ResendKind.Plain)
            case 1L => Some(ResendKind.Down)
            case 2L => Some(ResendKind.Release)
            case _ => None
        }
        if (srcButton >= Remap.BUTTON_COUNT) None
        else kind.map(k => (k, srcButton, press))
    }

    // dwExtraInfo is pointer-sized: compare all of it (the tag in the lower half for resends)
    private def isResendInfo(info: HookInfo): Boolean =
        (info.dwExtraInfo.longValue() & 0xFFFFFFFFL) == resendTag.toLong

    private def isRemapInfo(info: HookInfo): Boolean =
        (info.dwExtraInfo.longValue() & 0xFFFFFFFFL) == remapTag.toLong

    def isResendEvent(me: MouseEvent): Boolean =
        isResendInfo(me.info)

    def isRemapEvent(me: MouseEvent): Boolean =
        isRemapInfo(me.info)

    def isResendClickEvent(me: MouseEvent): Boolean =
        me.info.dwExtraInfo.longValue() == resendClickTag.toLong

    // (kind, source button, press) of a resent or remapped input
    private def resendKind(info: HookInfo): Option[(ResendKind, Int, Int)] = {
        if (isInjected(info) && (isResendInfo(info) || isRemapInfo(info)))
            decodeKind(info.dwExtraInfo.longValue())
        else
            None
    }

    private val NO_PRESS = 0 // the IDs are 1 to PRESS_ID_MASK - 1

    // The latest physical press of a button and the downs resent (double trigger) or remapped for
    // it, as the hook sees them: in the order the target application gets the inputs, whenever
    // SendInput returns. What reached the application, not what the triggers do with the up
    // (Context.LastFlags).
    private class Press {
        // The ID of the last physical down (see handlingButton); the waits and resends for it carry
        // it (pressIdOf)
        var id = NO_PRESS
        // The physical up of that press has passed W10Wheel (e.g. while paused, or after initState
        // reset the flags)
        var upPassed = false
        // The press whose down (physical, resent alone, or remapped) has reached the application,
        // with no up since (NO_PRESS if none)
        var downPassedId = NO_PRESS
        // The button (0..4, -1 if none) of that down as it reached the application (another one if
        // it was remapped)
        var downPassedButton = -1
        // The physical down of that press did not pass (W10Wheel suppressed it)
        var downSuppressed = false
        // The presses whose up has been queued (see resendUp, applyDirectRemap,
        // releaseRemappedDowns) for their down resent or remapped, until that up reaches the hook,
        // with whether it was remapped: their down is not dropped if a later press has started
        // before it is sent (e.g. the sender busy with a click), it is released by that up.
        // Several, in their order: a press can follow before the sender has sent the earlier one's
        // (e.g. slow, while each double trigger's wait is ended by another button). The oldest are
        // forgotten past MAX_RELEASES_QUEUED (an up that never comes: its down was not sent either,
        // InputSender).
        // The resent ones (not remapped) are cleared if a later physical down passes directly to
        // the application, so a stale resent click cannot break a held press or fire out of order
        // after it.
        val releasesQueued = Latest.map[Int, Boolean](MAX_RELEASES_QUEUED)
        // The downs resent or remapped as another button (press, the button sent) that have passed
        // the hook, and whose up has not yet.
        val remappedDownsPassed = Latest.map[Int, Int](MAX_RELEASES_QUEUED)

        def isReleaseQueued(id: Int): Boolean =
            releasesQueued.contains(id)

        def queueRelease(id: Int, isRemapped: Boolean): Unit = {
            releasesQueued -= id
            releasesQueued += (id -> isRemapped)
        }
    }

    // More presses than a sender held back that long could have queued
    private val MAX_RELEASES_QUEUED = 16

    // By button (0: left, 1: right, 2: middle, 3: X1, 4: X2). Used on the hook thread only, the exit
    // included (W10Wheel.procExit: releaseRemappedDowns): no lock.
    private val presses = Array.fill(Remap.BUTTON_COUNT)(new Press)
    private var lastPressId = 0

    // The press and the button sent (packDirect) of the down held by direct remapping
    // (applyDirectRemap), by physical button: -1 if none
    private val remappedDirect = new java.util.concurrent.atomic.AtomicIntegerArray(Array.fill(Remap.BUTTON_COUNT)(-1))

    private def packDirect(press: Int, targetButton: Int): Int =
        (press << 4) | (targetButton & 0xF)

    private def unpackDirect(packed: Int): Option[(Int, Int)] =
        if (packed < 0) None else Some((packed >>> 4, packed & 0xF))

    // The press and the target of the down resent alone (resendDown), by physical button (those of
    // the double trigger's pair are resent): its up (resendUp, releaseRemappedDowns) releases the
    // same button, even if the mapping changes while it is held. On the hook thread (resendDown:
    // the double trigger's wait, EventWaiter).
    private val NO_RESENT_TARGET = (NO_PRESS, Remap.Target.NoChange)
    private val resentTargets =
        new java.util.concurrent.atomic.AtomicReferenceArray[(Int, Remap.Target)](
            Array.fill(Remap.BUTTON_COUNT)(NO_RESENT_TARGET))

    // A down resent as another button released before its up (releaseRemappedDowns, handlingButton):
    // its up, when it comes, sends nothing (resendUp), as for Disabled: the button it was sent as has
    // been released already
    private def markResentReleased(srcButton: Int, id: Int): Unit = {
        if (srcButton >= 0 && srcButton < resentTargets.length) {
            val cur = resentTargets.get(srcButton)
            if (cur._1 == id)
                resentTargets.compareAndSet(srcButton, cur, (id, Remap.Target.Disabled))
        }
    }

    private def clearResentTargetIf(srcButton: Int, expectedId: Int): Unit = {
        if (srcButton >= 0 && srcButton < resentTargets.length) {
            val cur = resentTargets.get(srcButton)
            if (cur._1 == expectedId)
                resentTargets.compareAndSet(srcButton, cur, NO_RESENT_TARGET)
        }
    }

    // Called by the mouse hook for a button down or up before it is handled (also while paused, if
    // one comes: Hook.procMouseEvent): true to drop it.
    // - A down resent or remapped for a press whose physical up has passed (or for an earlier press)
    //   would leave the button pressed. Not if its up has been queued (releasesQueued): it comes
    //   after, and the press would be lost.
    // - The up queued for a down that did not reach the application (dropped above, or not sent)
    //   would be an up without a down (e.g. a right up opens a context menu).
    // The up queued ends its press's wait for its down (releasesQueued), dropped or passed.
    def dropResent(button: Int, isDown: Boolean, info: HookInfo): Boolean = {
        resendKind(info) match {
            case Some((ResendKind.Down, srcButton, id)) if isDown =>
                val p = presses(srcButton)
                if ((id != p.id || p.upPassed) && !p.isReleaseQueued(id)) {
                    logger.debug("dropResent: a down after its physical up")
                    // Its target forgotten: it did not reach the application, nothing is released
                    // for it (releaseRemappedDowns, e.g. at exit with the hooks removed: the up
                    // would pass alone)
                    clearResentTargetIf(srcButton, id)
                    true
                }
                else
                    false
            case Some((ResendKind.Release, srcButton, id)) if !isDown =>
                val p = presses(srcButton)
                p.releasesQueued -= id
                val allow = id == p.downPassedId || p.remappedDownsPassed.contains(id)
                if (!allow) {
                    logger.debug("dropResent: an up for a down not passed")
                    true
                }
                else
                    false
            case _ =>
                false
        }
    }

    // Called by the mouse hook before handling a button down or up that is not dropped: a physical
    // down starts a new press
    // A button still held by direct remapping has had its up missed (e.g. Windows skipped the hook):
    // the button sent for it is released now, before the triggers, which may take this down
    // (applyDirectRemap would not see it, e.g. the scroll trigger pressed out of an excluded
    // program). So is a down resent as another button that has passed the hook (the double
    // trigger's, remappedDownsPassed) with no up queued for it: its up was missed too, the other
    // button would stay pressed. One not passed yet is dropped when it comes (dropResent: not of
    // this press).
    def handlingButton(button: Int, isDown: Boolean, info: HookInfo): Unit = {
        if (isDown && !isInjected(info)) {
            val p = presses(button)
            unpackDirect(remappedDirect.getAndSet(button, -1)).foreach { case (oldId, oldTarget) =>
                logger.debug("handlingButton: a remapped down whose up was missed")
                p.queueRelease(oldId, true)
                sendRemapUp(button, oldId, oldTarget, info.pt)
            }
            for ((oldId, target) <- p.remappedDownsPassed.toList if !p.releasesQueued.contains(oldId)) {
                logger.debug("handlingButton: a down resent as another button whose up was missed")
                p.queueRelease(oldId, true)
                markResentReleased(button, oldId)
                sendResentUp(button, oldId, target, info.pt)
            }
            lastPressId = lastPressId % (PRESS_ID_MASK - 1) + 1
            p.id = lastPressId
            p.upPassed = false
            p.downSuppressed = false
        }
    }

    // Called by the mouse hook after handling a button down or up (passed: passed on)
    def handledButton(button: Int, isDown: Boolean, info: HookInfo, passed: Boolean): Unit = {
        val p = presses(button)
        if (isDown && !passed && !isInjected(info))
            p.downSuppressed = true

        if (passed) {
            if (isDown) {
                resendKind(info) match {
                    case Some((ResendKind.Down, srcButton, id)) =>
                        val src = presses(srcButton)
                        src.downPassedId = id
                        src.downPassedButton = button
                        if (button != srcButton) {
                            src.remappedDownsPassed -= id
                            src.remappedDownsPassed += (id -> button)
                        }
                    case _ if !isInjected(info) =>
                        p.downPassedId = p.id
                        p.downPassedButton = button
                        // The remapped ones are kept: their up releases another button
                        p.releasesQueued.filterInPlace((_, isRemapped) => isRemapped)
                    case _ => ()
                }
            }
            else {
                resendKind(info) match {
                    case Some((ResendKind.Release, srcButton, id)) =>
                        val src = presses(srcButton)
                        src.remappedDownsPassed -= id
                        if (src.downPassedId == id) {
                            src.downPassedId = NO_PRESS
                            src.downPassedButton = -1
                        }
                    case _ if !isInjected(info) =>
                        if (p.downPassedButton == button || p.downPassedButton < 0) {
                            p.downPassedId = NO_PRESS
                            p.downPassedButton = -1
                        }
                        p.upPassed = true
                    case _ => ()
                }
            }
        }

        // The physical up of the press is handled (suppressed or passed): the press is over. A
        // later up whose down the hook did not see (e.g. pressed on another desktop) is not taken
        // for an up without its down (dropLoneUp).
        if (!isDown && !isInjected(info))
            p.downSuppressed = false
    }

    // Whether the physical up of the button's press has no down in the application to release: its
    // physical down was suppressed, and no down was resent for it, or one sent as another button
    // whose up is queued already (e.g. a remapped down sent late, after the mapping was turned off:
    // the up queued releases it, the physical up would pass alone). A down sent as another button
    // whose up is not queued is still held: the physical up releases it (applyDirectRemap), also
    // after ending the double trigger's wait of the other button.
    private def hasNoDownPassed(button: Int, info: HookInfo): Boolean = {
        val p = presses(button)
        def downPassed =
            p.downPassedId == p.id && (p.downPassedButton == button || !p.isReleaseQueued(p.id))
        !isInjected(info) && p.downSuppressed && !downPassed
    }

    // Called by the mouse hook when a button up is about to be passed on (by the handlers, or while
    // paused if one comes): true to suppress it instead. If the physical down of its press was suppressed
    // and no down resent alone for it reached the application, the application has the button
    // released (or got a whole click instead): the up alone would be an up without a down (e.g. a
    // right up opens a context menu). The press is ended then: a down resent late for it is
    // dropped (dropResent).
    // Not for a button held by direct remapping (its up releases the button sent, applyDirectRemap).
    def dropLoneUp(button: Int, info: HookInfo): Boolean = {
        if (remappedDirect.get(button) >= 0)
            false
        else {
            val p = presses(button)
            if (hasNoDownPassed(button, info)) {
                logger.debug("dropLoneUp: an up whose down did not reach the application")
                p.upPassed = true
                true
            }
            else
                false
        }
    }

    // Whether an up would be dropped as an up without its down (as dropLoneUp tells, without ending
    // its press): before it is offered to the double trigger's wait (on the hook thread)
    def isLoneUp(up: MouseEvent): Boolean = {
        if (!up.isUp)
            throw new IllegalArgumentException(s"Not an up: ${up.name}")
        val button = Mouse.buttonOf(up)
        remappedDirect.get(button) < 0 && hasNoDownPassed(button, up.info)
    }

    // For the physical up of a press whose down was resent alone (on the hook thread): whether that
    // down has reached the application as the button itself. The up passes as it is then (the
    // target of the resent down is forgotten: it is released). Not resent (resendUp): the button
    // pressed again before the sender has sent the up, its down passed (e.g. over an excluded
    // window), would drop that up as of an earlier press (dropResent): down, down, up. Nor would
    // the up come while SendInput fails. Not one sent as another button (the negation of
    // hasNoDownPassed holds for it too).
    def takeResentDownPassed(up: MouseEvent): Boolean = {
        if (!up.isUp)
            throw new IllegalArgumentException(s"Not an up: ${up.name}")
        val button = Mouse.buttonOf(up)
        val p = presses(button)
        val passed = p.downPassedId == p.id && p.downPassedButton == button
        if (passed)
            clearResentTargetIf(button, p.id)
        passed
    }

    // dropLoneUp for an up of the double trigger's pair (on the hook thread); false for another
    // event
    def dropLoneUpOf(up: MouseEvent): Boolean =
        up.isUp && dropLoneUp(Mouse.buttonOf(up), up.info)

    // The ID of the current press of the button of an event (on the hook thread)
    def pressIdOf(me: MouseEvent): Int =
        presses(Mouse.buttonOf(me)).id

    def setInput(msg: INPUT, pt: POINT, data: Int, flags: Int, time: Int, extra: Long): Unit = {
        msg.`type` = new DWORD(INPUT.INPUT_MOUSE)
        msg.input.setType("mi")

        val mi = msg.input.mi
        mi.dx = new LONG(pt.x)
        mi.dy = new LONG(pt.y)
        mi.mouseData = new DWORD(data)
        mi.dwFlags = new DWORD(flags)
        mi.time = new DWORD(time)
        mi.dwExtraInfo = new ULONG_PTR(extra)
    }

    private def createInput(pt: POINT, data: Int, flags: Int, time: Int, extra: Long): INPUT = {
        val input = createInputArray(1)(0)
        setInput(input, pt, data, flags, time, extra)
        input
    }

    // A down or an up of a button (0..4)
    private def createButtonInput(pt: POINT, button: Int, isDown: Boolean, extra: Long): INPUT = {
        val (data, flags) = button match {
            case 0 => (0, if (isDown) MOUSEEVENTF_LEFTDOWN else MOUSEEVENTF_LEFTUP)
            case 1 => (0, if (isDown) MOUSEEVENTF_RIGHTDOWN else MOUSEEVENTF_RIGHTUP)
            case 2 => (0, if (isDown) MOUSEEVENTF_MIDDLEDOWN else MOUSEEVENTF_MIDDLEUP)
            case 3 => (XBUTTON1, if (isDown) MOUSEEVENTF_XDOWN else MOUSEEVENTF_XUP)
            case 4 => (XBUTTON2, if (isDown) MOUSEEVENTF_XDOWN else MOUSEEVENTF_XUP)
            case _ => throw new IndexOutOfBoundsException(s"button: $button")
        }
        createInput(pt, data, flags, 0, extra)
    }

    // The down of the button sent for a remapped button (srcButton), and its up: matched by the press
    // (InputSender.Down, Release)
    private def sendRemapDown(srcButton: Int, press: Int, targetButton: Int, pt: POINT): Unit =
        InputSender.enqueue(InputSender.Down(srcButton, press),
            Array(createButtonInput(pt, targetButton, true, remapExtra(ResendKind.Down, srcButton, press))))

    private def sendRemapUp(srcButton: Int, press: Int, targetButton: Int, pt: POINT): Unit =
        InputSender.enqueue(InputSender.Release(srcButton, press),
            Array(createButtonInput(pt, targetButton, false, remapExtra(ResendKind.Release, srcButton, press))))

    // The up of a down resent alone as another button (resendDown), sent for srcButton
    private def sendResentUp(srcButton: Int, press: Int, targetButton: Int, pt: POINT): Unit =
        InputSender.enqueue(InputSender.Release(srcButton, press),
            Array(createButtonInput(pt, targetButton, false, resendExtra(ResendKind.Release, srcButton, press))))

    // Releases the buttons sent for remapped buttons that are still held: held by direct remapping,
    // a down resent as another button that has passed the hook, or one still queued (resendDown).
    // Their ups are queued (InputSender sends each only if its down was sent). At exit (before the
    // hooks are removed), and by forgetPresses and resetRemapState (on the hook thread).
    def releaseRemappedDowns(): Unit = {
        // (The point of a button sent is not used: it goes where the cursor is)
        val pt = getCursorPos.getOrElse(new POINT(0, 0))
        // (source button, press, button sent, remapped directly)
        val toRelease = scala.collection.mutable.ArrayBuffer.empty[(Int, Int, Int, Boolean)]

        for (i <- 0 until Remap.BUTTON_COUNT) {
            unpackDirect(remappedDirect.getAndSet(i, -1)).foreach { case (id, target) =>
                presses(i).queueRelease(id, true)
                toRelease += ((i, id, target, true))
            }
        }

        for (i <- 0 until Remap.BUTTON_COUNT) {
            val p = presses(i)
            for ((id, target) <- p.remappedDownsPassed.toList if !p.releasesQueued.contains(id)) {
                p.queueRelease(id, true)
                toRelease += ((i, id, target, false))
            }
        }

        // Only those resent as another button: the others keep their target for their up (resendUp:
        // e.g. Disabled sends nothing), which would be taken for the button itself without it
        for (i <- 0 until resentTargets.length) {
            resentTargets.get(i) match {
                case (id, Remap.Target.Button(dst)) if id != NO_PRESS && dst != i =>
                    markResentReleased(i, id)
                    val p = presses(i)
                    if (!p.releasesQueued.contains(id)) {
                        p.queueRelease(id, true)
                        toRelease += ((i, id, dst, false))
                    }
                case _ => ()
            }
        }

        toRelease.foreach { case (src, id, target, direct) =>
            if (direct) sendRemapUp(src, id, target, pt)
            else sendResentUp(src, id, target, pt)
        }
    }

    // The buttons' ups may have been missed (no hook saw them; the physical up reached the
    // application then): the session was locked or the system suspended (Context.inputLost), or
    // Windows had removed the mouse hook. The buttons sent for remapped buttons are released
    // (releaseRemappedDowns). The suppressed downs are forgotten, so that the up of a press made
    // meanwhile (which reached the application too) is not taken for an up without its down
    // (dropLoneUp). A down resent alone still queued for a press whose up has not been resent
    // (releasesQueued) is dropped when it comes (as after a passed up, dropResent), or it would
    // reach the application alone and the button stay pressed (e.g. the double trigger's wait timed
    // out, then the up missed); one whose up is queued passes with it (the click is whole). The
    // press IDs are kept (resent events in flight are still told). On the hook thread.
    def forgetPresses(): Unit = {
        releaseRemappedDowns()
        for (i <- 0 until Remap.BUTTON_COUNT) {
            val p = presses(i)
            p.downSuppressed = false
            if (p.downPassedButton == i)
                p.downPassedButton = -1
            if (!p.isReleaseQueued(p.id))
                p.upPassed = true
        }
    }

    // The mapping applied, or turned on or off by a trigger change (Remap.resetHeld): the presses
    // held as remapped are not continued. Their targets are released now, and the physical up of
    // their button, which comes later, is dropped as an up whose down did not reach the application
    // (dropLoneUp; the double trigger's up resent for it sends nothing, its down's release sent
    // first: markResentReleased). Nothing is held as remapped after it, so an inactive mapping
    // passes the buttons as before remapping existed (Hook.procMouse). On the hook thread.
    def resetRemapState(): Unit = {
        val held = Array.tabulate(Remap.BUTTON_COUNT)(i => {
            val p = presses(i)
            remappedDirect.get(i) >= 0 ||
            (p.id != NO_PRESS && p.downPassedId == p.id && p.downPassedButton >= 0 && p.downPassedButton != i) ||
            // The double trigger's down resent as another button only (as releaseRemappedDowns):
            // one resent as it is (not remapped) is kept, its up passes later
            (p.id != NO_PRESS && (resentTargets.get(i) match {
                case (id, Remap.Target.Button(dst)) => id == p.id && dst != i
                case _ => false
            }))
        })
        releaseRemappedDowns()
        for (i <- 0 until Remap.BUTTON_COUNT if held(i)) {
            val p = presses(i)
            p.downSuppressed = true
            p.downPassedId = NO_PRESS
            p.downPassedButton = -1
        }
    }

    // A button event that is about to pass to the application (after the triggers) while a mapping
    // is active (Hook.procMouse): the down of a remapped button is replaced with the target's (or
    // dropped if Disabled), and its up with the target's up. passOriginal: passes the event as it is.
    // The injected events pass as they are (the buttons of other software, and W10Wheel's own).
    def applyDirectRemap(button: Int, isDown: Boolean, info: HookInfo, passOriginal: () => LRESULT): LRESULT = {
        if (isInjected(info))
            passOriginal()
        else if (!isDown) {
            unpackDirect(remappedDirect.getAndSet(button, -1)) match {
                case Some((id, target)) =>
                    presses(button).queueRelease(id, true)
                    sendRemapUp(button, id, target, info.pt)
                    new LRESULT(1)
                case None =>
                    val p = presses(button)
                    if (p.downPassedId == p.id && p.downPassedButton >= 0 && p.downPassedButton != button &&
                        !p.isReleaseQueued(p.downPassedId)) {
                        // The physical up of a down resent as another button (e.g. the double
                        // trigger's wait ended while paused): the button sent is released instead
                        val id = p.downPassedId
                        val target = p.downPassedButton
                        p.queueRelease(id, true)
                        clearResentTargetIf(button, id)
                        p.upPassed = true
                        sendResentUp(button, id, target, info.pt)
                        new LRESULT(1)
                    }
                    else if (dropLoneUp(button, info))
                        new LRESULT(1)
                    else
                        passOriginal()
            }
        }
        else {
            // (A remapped down whose up was missed has been released by handlingButton)
            if (ctx.isPaused || !Remap.isActive)
                passOriginal()
            else Remap.getTarget(button) match {
                case Remap.Target.NoChange => passOriginal()
                case Remap.Target.Disabled => new LRESULT(1)
                case Remap.Target.Button(target) =>
                    val id = presses(button).id
                    remappedDirect.set(button, packDirect(id, target))
                    sendRemapDown(button, id, target, info.pt)
                    new LRESULT(1)
            }
        }
    }

    // A wheel event of scroll mode (see InputSender.Wheel)
    def sendInput(pt: POINT, data: Int, flags: Int, time: Int, extra: Int): Unit = {
        // It has scrolled: the press of the drag trigger is a drag (see EventHandler.dragStart)
        ctx.setScrolled()
        InputSender.enqueue(InputSender.Wheel, Array(createInput(pt, data, flags, time, extra)))
    }

    // H-Scroll Compatibility: the horizontal scroll of a program that ignores WM_MOUSEHWHEEL (e.g.
    // the file list of Explorer), in its list (Context.hScrollPrograms), is sent to a scroll bar as
    // WM_HSCROLL, posted to the window that has it (hWnd): its own (bar null), or a ScrollBar
    // control (bar, its parent getting it). Found when scroll mode starts (initHScroll), None to
    // send WM_MOUSEHWHEEL. On the hook thread, as the scroll.
    private final case class HScrollTarget(hWnd: HWND, bar: HWND)

    private var hScrollTarget: Option[HScrollTarget] = None
    // The characters (lines) scrolled by a notch (WHEEL_DELTA), as set in Windows, and the delta
    // times them not scrolled yet (less than a line): as a window scrolls for WM_MOUSEHWHEEL. A page
    // a notch instead (hScrollPage) if Windows is set so (WHEEL_PAGESCROLL), and no more than 100
    // characters (more: many messages posted by a move, on the hook thread)
    private val HSCROLL_CHARS_MAX = 100
    private var hScrollChars = 3
    private var hScrollPage = false
    // In Long: a large delta (e.g. of a large multiplier of the custom table) times the characters
    // is more than an Int (its sign would turn)
    private var hScrollRest = 0L
    // The lines (pages) posted for a delta (a move: Real Wheel Mode sends its notches as one): no
    // more than 100, the others dropped (a large delta would post thousands, filling the queue of
    // the window, SB_ENDSCROLL not posted, on the hook thread)
    private val HSCROLL_LINES_MAX = 100L

    private def handleOf(hWnd: HWND): Long =
        if (hWnd == null) 0L else Pointer.nativeValue(hWnd.getPointer)

    // Deltas of the horizontal wheel as WM_MOUSEHWHEEL, each an input (as Real Wheel Mode sends a
    // notch: the delta of a message is 16 bits)
    private def sendHWheels(pt: POINT, delta: Int, count: Int): Unit =
        for (_ <- 1 to count)
            sendInput(pt, delta, MOUSEEVENTF_HWHEEL, 0, 0)

    // The deltas of the horizontal wheel (count of delta, as WM_MOUSEHWHEEL: positive to the right;
    // more than one: the notches of a move in Real Wheel Mode) sent as the lines they make together,
    // each SB_LINERIGHT or SB_LINELEFT (pages: SB_PAGERIGHT, SB_PAGELEFT), no more than
    // HSCROLL_LINES_MAX, then SB_ENDSCROLL. The rest of the other direction is dropped. If a message
    // cannot be posted (e.g. to a program of an administrator, or its queue full), the rest of the
    // scroll is sent as WM_MOUSEHWHEEL, and so are the deltas (each an input) none of whose lines was
    // posted. Not a delta some of whose were: the window would scroll twice (if it takes
    // WM_MOUSEHWHEEL too), its lines not posted are dropped.
    private def sendHScroll(pt: POINT, target: HScrollTarget, delta: Int, count: Int): Unit = {
        ctx.setScrolled()
        if ((hScrollRest > 0 && delta < 0) || (hScrollRest < 0 && delta > 0))
            hScrollRest = 0
        val restBefore = Math.abs(hScrollRest)
        hScrollRest += delta.toLong * count * hScrollChars
        val allLines = hScrollRest / WHEEL_DELTA
        hScrollRest -= allLines * WHEEL_DELTA
        val lines = Math.clamp(allLines, -HSCROLL_LINES_MAX, HSCROLL_LINES_MAX)
        if (lines != 0) {
            def post(code: Int) = Host.postMessage(target.hWnd, WM_HSCROLL, code, handleOf(target.bar))
            val code = (lines > 0, hScrollPage) match {
                case (true, false) => SB_LINERIGHT
                case (false, false) => SB_LINELEFT
                case (true, true) => SB_PAGERIGHT
                case (false, true) => SB_PAGELEFT
            }
            var posted = 0L
            while (posted < Math.abs(lines) && post(code))
                posted += 1
            if (posted < Math.abs(lines) || !post(SB_ENDSCROLL)) {
                hScrollTarget = None
                if (posted < Math.abs(lines)) {
                    // The deltas some of whose lines were posted (each making its lines, in 120ths
                    // of a line, after the rest before them), none if none was; the others as
                    // WM_MOUSEHWHEEL
                    val ofDelta = Math.abs(delta.toLong) * hScrollChars
                    val started =
                        if (posted == 0) 0L
                        else (posted * WHEEL_DELTA - restBefore + ofDelta - 1) / ofDelta
                    val left = count - started
                    logger.debug(s"sendHScroll: $posted of ${Math.abs(lines)} lines posted, $left of $count deltas as WM_MOUSEHWHEEL")
                    if (left > 0)
                        sendHWheels(pt, delta, left.toInt)
                }
            }
        }
    }

    // A ScrollBar control destroyed (e.g. made again) or moved to another window: its parent still
    // gets the messages (posted), and does nothing with them
    private def isBarGone(target: HScrollTarget): Boolean =
        target.bar != null && Host.parentWindow(target.bar) != target.hWnd

    // Deltas of the horizontal wheel (count of delta): to the scroll bar of H-Scroll Compatibility
    // if there is one (as WM_MOUSEHWHEEL from then on if it is gone)
    private def sendHWheelInputs(pt: POINT, delta: Int, count: Int): Unit = hScrollTarget match {
        case Some(target) if isBarGone(target) =>
            logger.debug("sendHWheelInputs: the scroll bar is gone, WM_MOUSEHWHEEL sent")
            hScrollTarget = None
            sendHWheels(pt, delta, count)
        case Some(target) => sendHScroll(pt, target, delta, count)
        case None => sendHWheels(pt, delta, count)
    }

    private def sendHWheelInput(pt: POINT, delta: Int): Unit = sendHWheelInputs(pt, delta, 1)

    private var vwCount = 0
    private var hwCount = 0

    enum MoveDirection {
        case Plus, Minus, Zero
    }
    import MoveDirection._

    private var vLastMove: MoveDirection = Zero
    private var hLastMove: MoveDirection = Zero

    private var vWheelMove = 0
    private var hWheelMove = 0
    private var quickTurn = false

    def startWheelCount: Unit = {
        vwCount = if (ctx.isQuickFirst) vWheelMove else vWheelMove / 2
        hwCount = if (ctx.isQuickFirst) hWheelMove else hWheelMove / 2

        vLastMove = Zero
        hLastMove = Zero
    }

    import scala.annotation.tailrec

    // d == Not Zero
    private def getNearestIndex(d: Int, thr: Array[Int]): Int = {
        val ad = Math.abs(d)

        @tailrec
        def loop(i: Int): Int = {                
            thr(i) match {
                case n if n == ad => i
                case n if n > ad =>
                    // i = 0: smaller than the first threshold (custom tables may not start with 1)
                    if (i == 0) i
                    else if (n - ad < Math.abs(thr(i - 1) - ad)) i else i - 1
                case _ =>
                    if (i != thr.length - 1) loop(i + 1) else i
            }
        }

        loop(0)
    }

    private var accelThreshold: Array[Int] = null
    private var accelMultiplier: Array[Double] = null
    private def passInt(d: Int) = d
    private var addAccelIf: Int => Int = passInt

    private def addAccel(d: Int): Int = {
        val i = getNearestIndex(d, accelThreshold)
        (d * accelMultiplier(i)).toInt
    }

    private def reverseIfFlip(d: Int) = -d
    private var reverseIfV: Int => Int = passInt
    private var reverseIfH: Int => Int = reverseIfFlip
    private var wheelDelta = 0

    // The delta of a notch, in the direction of the move
    private def notchOf(input: Int) = if (input > 0) wheelDelta else -wheelDelta

    private def getVWheelDelta(input: Int) = reverseIfV(notchOf(input))
    private def getHWheelDelta(input: Int) = reverseIfH(notchOf(input))

    private def isTurnMove(last: MoveDirection, d: Int) = last match {
        case Plus => d < 0
        case Minus => d > 0
        case _ => false
    }

    // The notches sent for a move: no more than this, the others dropped (a huge move, which no
    // mouse gives, would queue as many inputs)
    private val NOTCHES_MAX = 256

    // The notches of a count of moves (wheelMove each), and the count left
    private def takeNotches(count: Int, wheelMove: Int): (Int, Int) =
        if (wheelMove > 0) (Math.min(count / wheelMove, NOTCHES_MAX), count % wheelMove) else (0, count)

    // On a turn, the move left from the other direction does not count: start counting again as
    // at the scroll start (quickTurn sends a notch at once, like quickFirst).
    // A move larger than wheelMove sends a notch for each wheelMove. The notch sound (an option) plays
    // the clicks of the notches, of the vertical wheel only (fewer on a fast scroll: see NotchSound).
    private def sendRealVWheel(pt: POINT, d: Int): Unit = {
        def send = sendInput(pt, getVWheelDelta(d), MOUSEEVENTF_WHEEL, 0, 0)

        if (isTurnMove(vLastMove, d))
            vwCount = if (quickTurn) vWheelMove else vWheelMove / 2

        vwCount += Math.abs(d)

        val (notches, rest) = takeNotches(vwCount, vWheelMove)
        vwCount = rest
        for (_ <- 1 to notches)
            send

        if (notches > 0 && NotchSound.isEnabled)
            Host.playNotches(notches)

        vLastMove = if (d > 0) Plus else Minus
    }

    // The scroll speeds of the settings (percent), and what is left of the deltas of the moves by
    // them (hundredths of a delta, less than 1, with its sign): added to the next move, or a slow
    // scroll at a low speed would send nothing
    private var vSpeed = 100
    private var hSpeed = 100
    private var vSpeedRest = 0
    private var hSpeedRest = 0

    // The largest delta a wheel message holds (16 bits, signed): a larger one could turn the other way
    private val DELTA_MAX = 32767

    // The delta to send for a delta at a speed, and what is left. Of the delta as accelerated, a
    // whole number already: at 100 the same is sent as without a speed, and a lower speed never
    // sends more than a higher one (with the fraction the acceleration drops, 90 would send more
    // than 100). More than DELTA_MAX is dropped, not left.
    private def bySpeed(speed: Int, rest: Int, d: Int): (Int, Int) = {
        val total = d.toLong * speed + rest
        (Math.clamp(total / 100, -DELTA_MAX, DELTA_MAX), (total % 100).toInt)
    }

    // Not a delta of 0 (e.g. a small move at a low speed, or with a multiplier smaller than 1): it
    // would not scroll
    private def sendDirectVWheel(pt: POINT, d: Int): Unit = {
        //println(s"d: $d")
        val (speeded, rest) = bySpeed(vSpeed, vSpeedRest, addAccelIf(d))
        vSpeedRest = rest
        val delta = reverseIfV(speeded)
        if (delta != 0) {
            sendInput(pt, delta, MOUSEEVENTF_WHEEL, 0, 0)
            Inertia.record(Inertia.Axis.Vertical, delta)
        }
    }

    // The notches of a move sent together: each an input of the horizontal wheel, to the scroll bar
    // of H-Scroll Compatibility as one (its lines no more than HSCROLL_LINES_MAX a move, one
    // SB_ENDSCROLL)
    private def sendRealHWheel(pt: POINT, d: Int): Unit = {
        if (isTurnMove(hLastMove, d))
            hwCount = if (quickTurn) hWheelMove else hWheelMove / 2

        hwCount += Math.abs(d)

        val (notches, rest) = takeNotches(hwCount, hWheelMove)
        hwCount = rest
        if (notches > 0)
            sendHWheelInputs(pt, getHWheelDelta(d), notches)

        hLastMove = if (d > 0) Plus else Minus
    }

    private def sendDirectHWheel(pt: POINT, d: Int): Unit = {
        val (speeded, rest) = bySpeed(hSpeed, hSpeedRest, addAccelIf(d))
        hSpeedRest = rest
        val delta = reverseIfH(speeded)
        if (delta != 0) {
            sendHWheelInput(pt, delta)
            Inertia.record(Inertia.Axis.Horizontal, delta)
        }
    }

    private var sendVWheel: (POINT, Int) => Unit = sendDirectVWheel
    private var sendHWheel: (POINT, Int) => Unit = sendDirectHWheel

    enum VHDirection {
        case Vertical, Horizontal, NonDirection
    }
    import VHDirection._

    //private var vhDirection: VHDirection = NonDirection
    private var fixedVHD: VHDirection = NonDirection
    private var latestVHD: VHDirection = NonDirection

    // Whether VH Adjuster is used in the scroll in progress (initScroll): the program scrolled may have
    // its own Horizontal Scroll
    private var vhAdjusting = false
    def isVhAdjusting: Boolean = vhAdjusting

    private def initFuncs(settings: ScrollSettings): Unit = {
        addAccelIf = if (ctx.isAccelTable) addAccel else passInt
        swapIf = if (ctx.isSwapScroll) swapIfOn else swapIfOff

        reverseIfV = if (ctx.isReverseVerticalScroll) passInt else reverseIfFlip
        reverseIfH = if (ctx.isReverseHorizontalScroll) reverseIfFlip else passInt

        sendVWheel = if (settings.realWheel) sendRealVWheel else sendDirectVWheel
        sendHWheel = if (settings.realWheel) sendRealHWheel else sendDirectHWheel

        sendWheelIf = if (vhAdjusting) sendWheelVHA else sendWheelStd
    }

    private def initAccelTable: Unit = {
        accelThreshold = ctx.getAccelThreshold
        accelMultiplier = ctx.getAccelMultiplier
    }

    private def initSpeed(settings: ScrollSettings): Unit = {
        vSpeed = settings.verticalSpeed
        hSpeed = settings.horizontalSpeed
        vSpeedRest = 0
        hSpeedRest = 0
    }

    private def initRealWheelMode: Unit = {
        vWheelMove = ctx.getVWheelMove
        hWheelMove = ctx.getHWheelMove
        quickTurn = ctx.isQuickTurn
        wheelDelta = ctx.getWheelDelta

        startWheelCount
    }

    private def initVhAdjusterMode: Unit = {
        //vhDirection = NonDirection
        fixedVHD = NonDirection
        latestVHD = NonDirection
        switchingThreshold = ctx.getSwitchingThreshold
        switchVHDif = if (ctx.isVhAdjusterSwitching) switchVHD else switchVHDifNone
    }

    private def initStdMode(settings: ScrollSettings): Unit = {
        verticalThreshold = ctx.getVerticalThreshold
        horizontalThreshold = ctx.getHorizontalThreshold
        sendWheelStdIfHorizontal = if (settings.horizontal) sendWheelStdHorizontal else sendWheelStdNone
    }

    // The settings of the scroll: those of all the programs, with those of the program of the window at
    // its start point, if it has some of its own (Context.programSettings). Decided here for the whole
    // scroll: nothing after it reads them again (Context), also if the cursor is over another program
    // then. hasPoint: false if the start point is not known (the keyboard trigger's, the cursor position
    // could not be read): no window then.
    def initScroll(hasPoint: Boolean = true): Unit = {
        scrollStartPoint = ctx.getScrollStartPoint
        // Found once, if it is needed: the program with settings and the one of H-Scroll Compatibility
        // are those of the window scrolled (found again, it could be another meanwhile, e.g. a popup)
        lazy val window: HWND =
            if (hasPoint) Host.windowFromPoint(new POINT(scrollStartPoint._1, scrollStartPoint._2)) else null
        val settings = {
            val common = ctx.commonScrollSettings
            val programs = ctx.programSettings.lookup
            if (programs.hasAny) findWindow(programs, window).fold(common)(common.withOverrides) else common
        }
        vhAdjusting = ctx.usesVhAdjuster(settings)
        initFuncs(settings)

        if (ctx.isAccelTable)
            initAccelTable
        initSpeed(settings)
        if (settings.realWheel)
            initRealWheelMode

        if (vhAdjusting)
            initVhAdjusterMode
        else
            initStdMode(settings)

        initHScroll(settings, window)
        Inertia.begin(on = settings.inertial && !settings.realWheel)
    }

    // A wheel delta of the inertial scroll, sent where scroll mode started as those of the moves
    def sendInertia(axis: Inertia.Axis, delta: Int): Unit = {
        if (ctx.isScrollMode) {
            val pt = new POINT(scrollStartPoint._1, scrollStartPoint._2)
            axis match {
                case Inertia.Axis.Vertical => sendInput(pt, delta, MOUSEEVENTF_WHEEL, 0, 0)
                case Inertia.Axis.Horizontal => sendHWheelInput(pt, delta)
            }
        }
    }
    
    private def changeCursorVHD(vhd: VHDirection): Unit = vhd match {
        case Vertical => {
            if (ctx.isCursorChange) changeCursorV
        }
        case Horizontal => {
            if (ctx.isCursorChange) changeCursorH
        }
        case _ => ()
    }

    private def getFirstVHD(adx: Int, ady: Int): VHDirection = {
        val mthr = ctx.getFirstMinThreshold
        if (adx > mthr || ady > mthr) {
            val y = if (ctx.isFirstPreferVertical) ady * 2 else ady
            if (y >= adx) Vertical else Horizontal
        }
        else
            NonDirection
    }

    private var switchingThreshold = 0

    private def switchVHD(adx: Int, ady: Int): VHDirection = {
        val sthr = switchingThreshold
        if (ady > sthr)
            Vertical
        else if (adx > sthr)
            Horizontal
        else
            NonDirection
    }

    private def switchVHDifNone(adx: Int, ady: Int): VHDirection = fixedVHD
    private var switchVHDif: (Int, Int) => VHDirection = switchVHD

    private def sendWheelVHA(wspt: POINT, dx: Int, dy: Int): Unit = {
        val adx = Math.abs(dx)
        val ady = Math.abs(dy)
        
        val curVHD = fixedVHD match {
            case NonDirection => {
                fixedVHD = getFirstVHD(adx, ady)
                fixedVHD
            }
            case _ => switchVHDif(adx, ady)
        }
        
        if (curVHD != NonDirection && curVHD != latestVHD) {
            changeCursorVHD(curVHD)
            latestVHD = curVHD
            Inertia.switchTo(if (curVHD == Vertical) Inertia.Axis.Vertical else Inertia.Axis.Horizontal)
        }

        latestVHD match {
            case Vertical => if (dy != 0) sendVWheel(wspt, dy)
            case Horizontal => if (dx != 0) sendHWheel(wspt, dx)
            case _ => ()
        }
    }

    private var verticalThreshold = 0
    private var horizontalThreshold = 0

    private def sendWheelStdHorizontal(wspt: POINT, dx: Int, dy: Int): Unit = {
        if (Math.abs(dx) > horizontalThreshold)
            sendHWheel(wspt, dx)
    }

    private def sendWheelStdNone(wspt: POINT, dx: Int, dy: Int): Unit = {}
    private var sendWheelStdIfHorizontal: (POINT, Int, Int) => Unit = sendWheelStdHorizontal
    private var sendWheelIf: (POINT, Int, Int) => Unit = sendWheelStd

    private def sendWheelStd(wspt: POINT, dx: Int, dy: Int): Unit = {
        if (Math.abs(dy) > verticalThreshold)
            sendVWheel(wspt, dy)

        sendWheelStdIfHorizontal(wspt, dx, dy)
    }

    private def swapIfOff(x: Int, y: Int) = (x, y)
    private def swapIfOn(x: Int, y: Int) = (y, x)
    private var swapIf: (Int, Int) => (Int, Int) = swapIfOff

    // Set by initScroll, before Context.Scroll sets scroll mode (a volatile write): read after
    // checking scroll mode, it is the one of the current scroll
    private var scrollStartPoint: (Int, Int) = (0, 0)

    def sendWheel(movePt: POINT): Unit = {
         //logger.debug("movePT: " + movePt.x + "," + movePt.y);

        val (sx, sy) = scrollStartPoint
        val (dx, dy) = swapIf(movePt.x - sx, movePt.y - sy)

        sendWheelIf(new POINT(sx, sy), dx, dy)
    }

    // A move is cut to this: its double and its sum with a count fit in an Int (and Math.abs of the
    // smallest Int is negative)
    private val MOVE_MAX = Int.MaxValue / 4

    private def cutMove(d: Int): Int = Math.clamp(d, -MOVE_MAX, MOVE_MAX)

    // A move of RawInput, with its time (of its message, as the time of the hook events)
    def sendWheelRaw(time: Int, x: Int, y: Int): Unit = {
        //logger.debug("sendWheelRaw: " + x + "," + y)

        // x and y are relative moves (they were compared with the start point, so e.g. a vertical
        // move was dropped when the scroll started at the left edge). WM_INPUT already queued is
        // still handled after scroll mode has ended (RawInput unregistered), also after another has
        // started (the hooks are called before the queued messages): a move before its start is
        // dropped, it would be taken for a drag and the click of a drag trigger lost. The start
        // point is read after checking scroll mode (see above). Dropped while the scroll of a drag
        // trigger is held (its move within dragThreshold, see EventHandler.dragStart).
        if (ctx.isScrollMode && !ctx.isScrollHeld && !ctx.isBeforeScrollStart(time) && (x != 0 || y != 0)) {
            val (sx, sy) = scrollStartPoint
            val (dx, dy) = swapIf(cutMove(x), cutMove(y))
            Inertia.moved(time, dx, dy)
            sendWheelIf(new POINT(sx, sy), dx, dy)
            Inertia.afterMove()
        }
    }

    private def buttonOfClick(mc: MouseClick): Int = mc match {
        case LeftClick(_) => 0
        case RightClick(_) => 1
        case MiddleClick(_) => 2
        case X1Click(_) => 3
        case X2Click(_) => 4
    }

    private def createClickFor(pt: POINT, button: Int, extra: Long): Array[INPUT] =
        Array(createButtonInput(pt, button, true, extra), createButtonInput(pt, button, false, extra))

    // The button sent for a physical button resent (a click, or a down and up pair): its target
    // while a mapping is active, None if Disabled. Not while paused.
    private def resolveResendButton(physButton: Int): Option[Int] = {
        if (ctx.isPaused || !Remap.isActive)
            Some(physButton)
        else Remap.getTarget(physButton) match {
            case Remap.Target.NoChange => Some(physButton)
            case Remap.Target.Button(dst) => Some(dst)
            case Remap.Target.Disabled => None
        }
    }

    // The click of a physical button (e.g. a drag trigger released without dragging): its target
    // while a mapping is active
    def resendClick(mc: MouseClick): Unit = {
        resolveResendButton(buttonOfClick(mc)).foreach(dst =>
            InputSender.enqueue(InputSender.Click, createClickFor(mc.info.pt, dst, resendClickTag.toLong)))
    }

    // Send MiddleClick: a middle click of its own, never remapped
    def sendMiddleClick(info: HookInfo): Unit =
        InputSender.enqueue(InputSender.Click, createClickFor(info.pt, 2, resendClickTag.toLong))

    // The resent downs and ups are checked by the hook (dropResent), the generation of Pause is
    // checked by the sender for the wheel events only (InputSender)

    // A down resent alone: its up comes later (passed, or resent by resendUp: EventHandler.
    // endResentDown). As its target while a mapping is active (nothing if Disabled), kept for its
    // up (resentTargets). press: the press of the physical down (pressIdOf, recorded when the
    // double trigger's wait started: EventWaiter.start).
    def resendDown(press: Int, me: MouseEvent): Unit = {
        if (!me.isDown)
            throw new IllegalArgumentException(s"Not a down: ${me.name}")
        val src = Mouse.buttonOf(me)
        val target =
            if (ctx.isPaused || !Remap.isActive) Remap.Target.NoChange
            else Remap.getTarget(src)
        resentTargets.set(src, (press, target))
        val dst = target match {
            case Remap.Target.Disabled => None
            case Remap.Target.NoChange => Some(src)
            case Remap.Target.Button(b) => Some(b)
        }
        dst.foreach(b =>
            InputSender.enqueue(InputSender.Down(src, press),
                Array(createButtonInput(me.info.pt, b, true, resendExtra(ResendKind.Down, src, press)))))
    }

    // The up of a down resent alone (resendDown) that has not reached the hook yet, or was sent as
    // another button (not one passed as the button itself: takeResentDownPassed), for the physical
    // up (suppressed) of the current press: called on the hook thread. Of the button its down was
    // sent as. Sent only if that down was sent (InputSender), and passed only if it reached the
    // application (dropResent).
    def resendUp(me: MouseEvent): Unit = {
        if (!me.isUp)
            throw new IllegalArgumentException(s"Not an up: ${me.name}")
        val src = Mouse.buttonOf(me)
        val press = pressIdOf(me)
        val (recordedId, target) = resentTargets.get(src)
        val dst =
            if (recordedId == press) {
                clearResentTargetIf(src, press)
                target match {
                    case Remap.Target.Disabled => None
                    case Remap.Target.NoChange => Some(src)
                    case Remap.Target.Button(b) => Some(b)
                }
            }
            else
                Some(src)
        dst.foreach(b => {
            presses(src).queueRelease(press, b != src)
            InputSender.enqueue(InputSender.Release(src, press),
                Array(createButtonInput(me.info.pt, b, false, resendExtra(ResendKind.Release, src, press))))
        })
    }

    // Resends a down and an up (at different points), as their target while a mapping is active.
    // The same button's down and up are sent as one batch, like resendClick: 10 ms apart, the up
    // with retries.
    def resendDownUp(down: MouseEvent, up: MouseEvent): Unit = {
        // Not of different buttons: the other button's up passes as it is (EventHandler.
        // offerEventWaiter). sameButton is also true for an up and a down: both checked.
        if (!(down.isDown && up.isUp && down.sameButton(up)))
            throw new IllegalArgumentException(s"Not a pair: ${down.name}, ${up.name}")
        val src = Mouse.buttonOf(down)
        resolveResendButton(src).foreach(dst => {
            val plain = resendExtra(ResendKind.Plain, src, NO_PRESS)
            InputSender.enqueue(InputSender.Click,
                Array(createButtonInput(down.info.pt, dst, true, plain),
                      createButtonInput(up.info.pt, dst, false, plain)))
        })
    }

    // https://github.com/java-native-access/jna/blob/master/contrib/platform/src/com/sun/jna/platform/win32/Kernel32Util.java
    private def loadCursor(id: Int) = {
        val id_ptr = new Pointer(id)
        u32ex.LoadImageW(null, id_ptr, IMAGE_CURSOR, 0, 0, LR_DEFAULTSIZE | LR_SHARED)
    }

    private val CURSOR_V = loadCursor(IDC_SIZENS)
    private val CURSOR_H = loadCursor(IDC_SIZEWE)

    // Whether the system cursors have been changed since they were restored: restoring reloads
    // them all (SPI_SETCURSORS), so only when they have been changed (e.g. not for a click of the
    // drag trigger), and whatever the setting is now (it may have been changed while scrolling)
    @volatile private var cursorChanged = false

    // The cursors are changed and restored under it: the hook thread changes them, the shutdown hook
    // restores them at the end of the JVM (closeCursor), maybe at the same time. Held for the calls
    // that set the cursors only (no message is waited for).
    private val cursorLock = new Object
    // Set at the end of the JVM (closeCursor): the cursors are not changed any more, they would stay
    // changed after it
    private var cursorClosed = false

    def changeCursor(hCur: Pointer) = cursorLock.synchronized {
        if (!cursorClosed) {
            cursorChanged = true
            val icon = new HICON(hCur)
            Host.setSystemCursor(icon, OCR_NORMAL)
            Host.setSystemCursor(icon, OCR_IBEAM)
            Host.setSystemCursor(icon, OCR_HAND)
        }
    }

    def changeCursorV: Unit =
        changeCursor(CURSOR_V)

    def changeCursorH: Unit =
        changeCursor(CURSOR_H)

    //val SPIF_UPDATEINIFILE = 0x01;
    //val SPIF_SENDCHANGE = 0x02;
    //val SPIF_SENDWININICHANGE = 0x02;

    def restoreCursor: Boolean = cursorLock.synchronized {
        //val fWinIni = if (!sendChange) 0 else (SPIF_UPDATEINIFILE | SPIF_SENDWININICHANGE)
        if (cursorChanged) {
            val res = Host.restoreSystemCursors()
            if (res) cursorChanged = false
            res
        }
        else
            true
    }

    // At the end of the JVM (the shutdown hook, W10Wheel.init): the cursors restored if changed, and
    // not changed any more (e.g. by a scroll starting on the hook thread meanwhile)
    def closeCursor(): Unit = cursorLock.synchronized {
        cursorClosed = true
        restoreCursor
    }

    // For the tests: the cursors changed again after closeCursor (the JVM goes on)
    private[hooktest] def reopenCursorForTests(): Unit = cursorLock.synchronized {
        cursorClosed = false
    }

    // For the tests: the presses of a button whose up has been queued and not come back to the hook
    // yet (releasesQueued). An up the sender drops (its down not sent) stays there.
    private[hooktest] def releasesQueuedForTests(button: Int): List[Int] =
        presses(button).releasesQueued.keys.toList

    private def getAsyncKeyState(vKey: Int) =
        (Host.getAsyncKeyState(vKey) & 0x8000) != 0  // most significant bit: the key is down

    def getShiftState = getAsyncKeyState(VK_SHIFT)
    def getCtrlState = getAsyncKeyState(VK_CONTROL)
    def getAltState = getAsyncKeyState(VK_MENU)
    def getWinState = getAsyncKeyState(Win32VK.VK_LWIN.code) || getAsyncKeyState(Win32VK.VK_RWIN.code)
    def getLeftState = getAsyncKeyState(Win32VK.VK_LBUTTON.code)
    def getRightState = getAsyncKeyState(Win32VK.VK_RBUTTON.code)
    def getEscState = getAsyncKeyState(Win32VK.VK_ESCAPE.code)
    // Whether the key is down now (the state of the keyboard, not of the messages taken so far)
    def isKeyDown(vk: Int) = getAsyncKeyState(vk)

    enum Priority {
        case Normal, AboveNormal, High

        def name: String = toString
    }
    import Priority._

    def getPriority(name: String) = name match {
        case DataID.High => High
        case DataID.AboveNormal | "Above Normal" => AboveNormal
        case DataID.Normal => Normal
    }

    def setPriority(p: Priority): Unit = {
        val pc = p match {
            case Normal => Kernel32.NORMAL_PRIORITY_CLASS
            case AboveNormal => Kernel32.ABOVE_NORMAL_PRIORITY_CLASS
            case High => Kernel32.HIGH_PRIORITY_CLASS
        }
        try Kernel32Util.setCurrentProcessPriority(pc)
        catch {
            case e: Win32Exception => logger.warn(s"setPriority: $e")
        }
    }

    // None if it cannot be read (e.g. the desktop of the input is another one)
    def getCursorPos: Option[POINT] =
        Host.getCursorPos()

    private def createRawInputDevice =
        new RAWINPUTDEVICE().toArray(1).asInstanceOf[Array[RAWINPUTDEVICE]]

    private def registerMouseRawInputDevice(dwFlags: Int, hwnd: HWND): Boolean = {
        val rid = createRawInputDevice

        rid(0).usUsagePage = HID_USAGE_PAGE_GENERIC
        rid(0).usUsage = HID_USAGE_GENERIC_MOUSE
        rid(0).dwFlags = dwFlags
        rid(0).hwndTarget = hwnd

        Host.registerRawInputDevices(rid)
    }
    
    // The error of the last native call on this thread, as JNA saved it right after the call
    // (GetLastError called through JNA could get the error of another call)
    def getLastErrorCode: Int =
        com.sun.jna.Native.getLastError()

    def getLastErrorMessage: String =
        Kernel32Util.formatMessage(getLastErrorCode)

    // Called by Context.Scroll in the hook: no dialog, the hook would wait for it (no mouse input,
    // the dialog could not be closed). Returns whether it succeeded: scroll mode does not start if
    // it failed.
    def registerRawInput: Boolean = {
        val res = registerMouseRawInputDevice(RIDEV_INPUTSINK, messageHwnd)
        if (!res)
            logger.warn("Failed register RawInput: " + getLastErrorMessage)
        res
    }

    def unregisterRawInput: Boolean = {
        val res = registerMouseRawInputDevice(RIDEV_REMOVE, null)
        if (!res)
            logger.warn("Failed unregister RawInput: " + getLastErrorMessage)
        res
    }

    // What the program of a process has in a list (Context.ProgramLookup): by its path, or by its app
    // (a packaged program, or the CoreWindow of a UWP app), each looked up only if one of its kind is
    // in the list
    private def findProcess[A](list: Context.ProgramLookup[A], processId: Int): Option[A] = {
        def byPath = if (list.hasPaths) Host.fullPathOfProcess(processId).flatMap(list.ofPath) else None
        def byApp = if (list.hasApps) Host.appIdOfProcess(processId).flatMap(list.ofApp) else None
        byPath.orElse(byApp)
    }

    // What the app of a frame of a UWP app (of ApplicationFrameHost.exe) has in a list
    private def findFrame[A](list: Context.ProgramLookup[A], hWnd: HWND): Option[A] =
        if (list.hasApps) Host.appIdOfFrame(hWnd).flatMap(list.ofApp) else None

    // What the program of a window has in a list (e.g. Context.exclusions), None if it is not in it.
    // The window: one found at a point (WindowFromPoint, null if none; the point of the hook: physical
    // coordinates, as WindowFromPoint takes them, the JVM being per-monitor DPI aware), the one the
    // input goes to. The program of its top-level window next, if it is another: a child window can be
    // of another process, e.g. the content of WebView2 (msedgewebview2.exe) in the window of an app. A
    // UWP app: the window found is often of ApplicationFrameHost.exe (its frame, the top-level window),
    // not of the app: the app of the frame (Host.appIdOfFrame) is looked up then. It runs in the hook
    // (e.g. at a down of a trigger only): with an empty list (e.g. no program excluded, the default),
    // nothing is looked up; with no app in it, only the paths.
    private def findWindow[A](list: Context.ProgramLookup[A], hWnd: HWND): Option[A] = {
        if (hWnd == null || !list.hasAny)
            None
        else {
            def ofProcess(pid: Int) = if (pid != 0) findProcess(list, pid) else None
            val pid = Host.processIdOfWindow(hWnd)
            ofProcess(pid).orElse {
                val root = Option(Host.rootWindow(hWnd)).getOrElse(hWnd)
                val rootPid = if (root == hWnd) pid else Host.processIdOfWindow(root)
                (if (rootPid != pid) ofProcess(rootPid) else None).orElse(findFrame(list, root))
            }
        }
    }

    // The window at pt is of an excluded program (Context.exclusions)
    def isExcludedWindowAt(pt: POINT): Boolean = {
        val list = ctx.exclusions.lookup
        list.hasAny && findWindow(list, Host.windowFromPoint(pt)).isDefined
    }

    // For the keyboard trigger: the window under the cursor, where it scrolls (not excluded if the
    // cursor position cannot be read)
    def isExcludedWindowAtCursor: Boolean =
        ctx.exclusions.lookup.hasAny && getCursorPos.exists(isExcludedWindowAt)

    // A horizontal ScrollBar control (not a size box or grip), enabled and shown, of some size (not
    // folded to none, shown still)
    private def isHScrollBar(hWnd: HWND): Boolean = {
        val style = Host.windowStyle(hWnd)
        Host.className(hWnd).equalsIgnoreCase("ScrollBar") &&
        (style & (SBS_VERT | SBS_SIZEBOX | SBS_SIZEGRIP)) == 0 &&
        (style & WS_DISABLED) == 0 && Host.isWindowVisible(hWnd) &&
        Host.windowRect(hWnd).exists(!_.isEmpty)
    }

    // The scroll bar that H-Scroll Compatibility scrolls for hWnd (the window under the cursor,
    // that it would send WM_MOUSEHWHEEL to), None if none is certain: its own horizontal scroll bar
    // (WS_HSCROLL, e.g. a tree view), the window itself if it is a horizontal ScrollBar control (the
    // cursor on it), else the only horizontal ScrollBar control in its children and theirs, not out
    // of them (e.g. the file list of Explorer: DirectUIHWND > CtrlNotifySink > ScrollBar, besides a
    // vertical one). None if there are more (e.g. panes, each with its scroll bar: which one is the
    // cursor's is not looked for), nor deeper (a window around panes), nor around it. Only the
    // styles and the windows are read: no message is sent (on the hook thread, to a program that
    // may not answer).
    private def hScrollTargetOf(hWnd: HWND): Option[HScrollTarget] = {
        // Its parent gets the messages: none if it has none (e.g. destroyed: PostMessage to no
        // window posts to the thread itself, and succeeds), or if it is a top-level window
        def barControl(bar: HWND): Option[HScrollTarget] = {
            val parent = Host.parentWindow(bar)
            if (parent == null || Host.rootWindow(bar) == bar) None else Some(HScrollTarget(parent, bar))
        }
        // Not out of the windows it is in (ws, up to the top-level window: hidden by them, shown
        // still to IsWindowVisible): its rectangle on the screen cut by their client areas (a child is shown
        // only in its parent's: not in its title bar or frame), something is left (not only
        // overlapping each, e.g. over a parent out of hWnd and hWnd, not where they overlap)
        def isIn(ws: List[HWND])(bar: HWND): Boolean = {
            def cut(rect: Option[java.awt.Rectangle], w: HWND): Option[java.awt.Rectangle] =
                for (r <- rect; c <- Host.clientRect(w); i = r.intersection(c) if !i.isEmpty) yield i
            ws.foldLeft(Host.windowRect(bar))(cut).isDefined
        }
        // In the children of hWnd, and in theirs if they are shown (in a child hidden, none is).
        // Hidden by the parents of hWnd too (e.g. a pane out of the client area of its parent).
        def onlyBarIn(): Option[HScrollTarget] = {
            val children = Host.childWindows(hWnd)
            def parentsOf(w: HWND): List[HWND] = {
                val parent = Host.parentWindow(w)
                // Up to a top-level window: not the desktop (its parent, of the primary screen only)
                if (parent == null || Host.rootWindow(w) == w) Nil else parent :: parentsOf(parent)
            }
            val up = hWnd :: parentsOf(hWnd)
            def barsOf(ws: List[HWND], windows: List[HWND]): List[HWND] =
                windows.filter(b => isHScrollBar(b) && isIn(ws)(b))
            val inChildren =
                children.filter(Host.isWindowVisible).flatMap(c => barsOf(c :: up, Host.childWindows(c)))
            barsOf(up, children) ++ inChildren match {
                case List(bar) => barControl(bar)
                case _ => None
            }
        }
        if (hWnd == null)
            None
        else if ((Host.windowStyle(hWnd) & WS_HSCROLL) != 0)
            Some(HScrollTarget(hWnd, null))
        else if (isHScrollBar(hWnd))
            barControl(hWnd)
        else
            onlyBarIn()
    }

    // When scroll mode starts: the scroll bar of H-Scroll Compatibility in the window at its start
    // point (window, found when it is asked) if the horizontal scroll is used and the window is of a
    // program in its list (looked up only then: with an empty list, nothing), else None
    // (WM_MOUSEHWHEEL)
    private def initHScroll(settings: ScrollSettings, window: => HWND): Unit = {
        hScrollRest = 0
        val programs = ctx.hScrollPrograms.lookup
        hScrollTarget =
            if (settings.horizontal && programs.hasAny && findWindow(programs, window).isDefined) hScrollTargetOf(window)
            else None
        hScrollTarget.foreach { t =>
            val chars = Host.wheelScrollChars()
            hScrollPage = chars == WHEEL_PAGESCROLL
            // An unsigned number: one above Int.MaxValue (negative here) is more than the maximum
            hScrollChars = if (hScrollPage) 1 else if (chars < 0) HSCROLL_CHARS_MAX else Math.min(chars, HSCROLL_CHARS_MAX)
            logger.debug(s"initHScroll: $t, $hScrollChars chars, page: $hScrollPage")
        }
    }
}