package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The mouse triggers (EventHandler, EventWaiter, the checks of Windows), as W10Wheel.NET tests them
// (W10Wheel.Tests, MouseTests.fs), ported from the Rust version (w10wheel.rs, trigger.rs). The
// code as it is. The LR trigger's wait is decided in the hook (EventWaiter): its scroll starts at
// once, and its timeout resends when the tests tick its timer (waitTimesOut).

import com.sun.jna.platform.win32.BaseTSD.ULONG_PTR
import com.sun.jna.platform.win32.WinUser.INPUT

import Harness._
import Harness.Button._
import Harness.Decision._

class MouseSuite extends munit.FunSuite {
    private def notScrolling(): Unit = assert(!isScrolling, "not scrolling")

    // Scroll mode starts in the hook (the LR trigger's too): at once
    private def scrolling(): Unit = assert(isScrolling, "scrolling")

    // The LR trigger's wait times out (its timer ticks): its down resent
    private def timesOut(): Unit = assert(waitTimesOut(), "a wait timed out")

    // The sent inputs within 1 s, count of them
    private def sentInputs(count: Int): List[INPUT] = takeSent(count, 1000)

    private def buttonsOf(inputs: List[INPUT]): List[(Button, Boolean)] = inputs.flatMap(buttonOfInput)

    private def isClick(inputs: List[INPUT], b: Button): Boolean =
        buttonsOf(inputs) == List((b, true), (b, false))

    test("a single or drag trigger pressed again with its up missed ends the scroll") {
        // The second down ends the scroll, suppressed with its up; the next press is the trigger
        // again
        for ((trigger, b) <- List((DataID.Middle, Middle), (DataID.RightDrag, Right))) {
            reset(trigger, DataID.None)
            assertEquals(down(b, 0, 0, 100), Suppress)
            scrolling()
            assertEquals(down(b, 0, 0, 300), Suppress)
            notScrolling()
            assertEquals(up(b, 0, 0, 400), Suppress)
            assert(noneSent(50))
            assertEquals(down(b, 0, 0, 500), Suppress)
            scrolling()
        }
    }

    test("a single or drag trigger whose scroll cannot start passes its down and up") {
        // RawInput refused: the button works as if it were not the trigger, its click not lost
        for ((trigger, b) <- List((DataID.Middle, Middle), (DataID.RightDrag, Right))) {
            reset(trigger, DataID.None)
            rawInputFails = true
            try {
                assertEquals(down(b, 10, 10, 100), Pass)
                notScrolling()
                assertEquals(up(b, 10, 10, 150), Pass)
                assert(noneSent(50))
            }
            finally {
                rawInputFails = false
            }
            // RawInput registered again: the trigger
            assertEquals(down(b, 10, 10, 200), Suppress)
            scrolling()
        }
    }

    test("the LR pair whose scroll cannot start resends both downs, their ups pass") {
        // RawInput refused: both clicks reach the application in their order, as the other
        // triggers pass theirs
        reset(DataID.LR, DataID.None)
        rawInputFails = true
        try {
            assertEquals(down(Left, 10, 10, 100), Suppress)
            assertEquals(down(Right, 10, 10, 120), Suppress)
            notScrolling()
            val downs = sentInputs(2)
            assertEquals(buttonsOf(downs), List((Left, true), (Right, true)))
            assertEquals(downs.map(receive), List(Pass, Pass))
            assertEquals(up(Right, 10, 10, 200), Pass)
            assertEquals(up(Left, 10, 10, 220), Pass)
            notScrolling()
            assert(noneSent(50))
        }
        finally {
            rawInputFails = false
        }
        // RawInput registered again: the pair starts the scroll
        assertEquals(down(Left, 10, 10, 300), Suppress)
        assertEquals(down(Right, 10, 10, 320), Suppress)
        scrolling()
    }

    test("a button of the LR pair pressed again with its up missed ends the scroll") {
        reset(DataID.LR, DataID.None)
        assertEquals(down(Left, 0, 0, 100), Suppress)
        assertEquals(down(Right, 0, 0, 150), Suppress)
        scrolling()
        assertEquals(down(Left, 0, 0, 300), Suppress)
        notScrolling()
        // The other button's up is still suppressed
        assertEquals(up(Left, 0, 0, 350), Suppress)
        assertEquals(up(Right, 0, 0, 400), Suppress)
        assert(noneSent(50))
        // The next press waits for its pair again
        assertEquals(down(Left, 0, 0, 500), Suppress)
        assertEquals(down(Right, 0, 0, 520), Suppress)
        scrolling()
    }

    test("the LR pair ends or releases at its second up by the locktime") {
        reset(DataID.LR, DataID.None)

        // The first up keeps the scroll; the second, later than the locktime after the start,
        // ends it
        down(Left, 0, 0, 100)
        down(Right, 0, 0, 150)
        scrolling()
        assertEquals(up(Left, 0, 0, 200), Suppress)
        scrolling()
        assertEquals(up(Right, 0, 0, 500), Suppress)
        notScrolling()

        // Within the locktime: released, the next down ends it
        down(Left, 0, 0, 1000)
        down(Right, 0, 0, 1050)
        scrolling()
        up(Right, 0, 0, 1100)
        up(Left, 0, 0, 1200)
        scrolling()
        assertEquals(down(Middle, 0, 0, 1500), Suppress)
        notScrolling()
        assertEquals(up(Middle, 0, 0, 1550), Suppress)

        // A button other than the pair's up does not count as the pair's: the ups of the pair,
        // later than the locktime, are the first (the scroll goes on) and the second (it ends)
        down(Left, 0, 0, 2000)
        down(Right, 0, 0, 2050)
        scrolling()
        assertEquals(down(X1, 0, 0, 2060), Pass)
        assertEquals(up(X1, 0, 0, 2070), Pass)
        up(Left, 0, 0, 2400)
        scrolling()
        up(Right, 0, 0, 2450)
        notScrolling()
    }

    test("the LR wait timed out resends its down, and the up before it has passed") {
        reset(DataID.LR, DataID.None)
        assertEquals(down(Left, 50, 60, 100), Suppress)
        timesOut()
        val downs = sentInputs(1)
        assertEquals(buttonsOf(downs), List((Left, true)))

        // The physical up before the resent down reaches the hook: the up is resent (and the
        // physical one suppressed), both pass the hook after
        assertEquals(up(Left, 50, 60, 310), Suppress)
        val ups = sentInputs(1)
        assertEquals(buttonsOf(ups), List((Left, false)))
        assertEquals(receive(downs.head), Pass)
        assertEquals(receive(ups.head), Pass)
        notScrolling()
    }

    test("a second down later than the timeout is not the pair, whether the timer has ticked or not") {
        // The timer late (WM_TIMER waits for the other messages): Right's down 300 ms after Left's
        // ends the wait as the timeout (Left's down resent first), and waits itself
        reset(DataID.LR, DataID.None)
        assertEquals(down(Left, 10, 10, 100), Suppress)
        assertEquals(down(Right, 10, 10, 400), Suppress)
        notScrolling()
        val downs = sentInputs(1)
        assertEquals(buttonsOf(downs), List((Left, true)))
        assertEquals(receive(downs.head), Pass)
        // Right's wait times out in its turn: its down resent, both ups pass
        timesOut()
        val rDown = sentInputs(1)
        assertEquals(buttonsOf(rDown), List((Right, true)))
        assertEquals(receive(rDown.head), Pass)
        assertEquals(up(Left, 10, 10, 700), Pass)
        assertEquals(up(Right, 10, 10, 720), Pass)
        assert(noneSent(50))

        // Exactly at the timeout: still the pair (as the Rust version, later than it is not)
        reset(DataID.LR, DataID.None)
        assertEquals(down(Left, 10, 10, 100), Suppress)
        assertEquals(down(Right, 10, 10, 300), Suppress)
        scrolling()
        assert(noneSent(50))
    }

    test("the LR wait whose timer cannot be started times out at once") {
        // No message window (or SetTimer failed): the down is resent at once, as at the timeout,
        // so that a button held still reaches the application; its up passes
        reset(DataID.LR, DataID.None)
        setWaitTimerFails(true)
        assertEquals(down(Left, 10, 10, 100), Suppress)
        assert(!waitTimesOut())
        val downs = sentInputs(1)
        assertEquals(buttonsOf(downs), List((Left, true)))
        assertEquals(receive(downs.head), Pass)
        // No pair: the other button is not taken for it
        assertEquals(down(Right, 10, 10, 150), Suppress)
        notScrolling()
        assertEquals(up(Left, 10, 10, 1000), Pass)
        assertEquals(buttonsOf(sentInputs(1)), List((Right, true)))
        assert(noneSent(50))
    }

    test("the LR pair stops the timer of the wait") {
        // Scroll mode starts in the hook (no thread of its own): at once, and no timeout follows
        reset(DataID.LR, DataID.None)
        assertEquals(down(Left, 10, 10, 100), Suppress)
        assertEquals(down(Right, 10, 10, 150), Suppress)
        scrolling()
        assert(!waitTimesOut())
        assert(noneSent(50))
    }

    test("a move later than the timeout before the timer ticks ends the wait as a move does") {
        // The timer late: the move would pass before the down resent for the timeout. It ends the
        // wait as a move in it does: this first move is suppressed (the cursor not moved by it) and
        // the down resent, with no timeout left for the timer. (Whether the moves after it come
        // before the down depends on the sender, as for a move in the wait: not checked here.)
        reset(DataID.LR, DataID.None)
        assertEquals(down(Left, 10, 10, 100), Suppress)
        assertEquals(move(12, 10, 400), Suppress)
        assert(!waitTimesOut())
        val downs = sentInputs(1)
        assertEquals(buttonsOf(downs), List((Left, true)))
        assertEquals(receive(downs.head), Pass)
        assertEquals(move(14, 10, 410), Pass)
        assertEquals(up(Left, 14, 10, 500), Pass)
        assert(noneSent(50))
    }

    test("an up resent just after its down is sent 10 ms after it") {
        // Released later than pollTimeout, before the timer ticks: the down and the up are queued
        // together
        reset(DataID.LR, DataID.None)
        val times = timesOfSends {
            assertEquals(down(Left, 10, 10, 100), Suppress)
            assertEquals(up(Left, 10, 10, 305), Suppress)
            assertEquals(buttonsOf(sentInputs(2)), List((Left, true), (Left, false)))
        }
        assertEquals(times.length, 2)
        val ms = (times(1) - times(0)) / 1e6
        assert(ms >= 10 && ms < 1000, ms)
    }

    test("a waiting down resent by a move passes, and its up") {
        reset(DataID.LR, DataID.None)
        down(Left, 10, 10, 100)
        assertEquals(move(12, 10, 120), Suppress)
        val downs = sentInputs(1)
        assertEquals(buttonsOf(downs), List((Left, true)))
        assertEquals(receive(downs.head), Pass)
        // Its up passes as it is (not resent)
        assertEquals(up(Left, 12, 10, 200), Pass)
        assert(noneSent(50))
        notScrolling()
    }

    test("a button whose down was resent, released and pressed again keeps its order") {
        // The resent down has passed. Released, then pressed again over an excluded window (passed)
        // before the sender could send anything: the application gets down, up, down and up. An up
        // resent would come after the second down, and be dropped (down, down, up).
        for ((trigger, b) <- List((DataID.LR, Left), (DataID.LR, Right), (DataID.LX1, X1), (DataID.RX2, X2))) {
            reset(trigger, DataID.None)
            exclude()
            addExcludedPoint(100, 100)
            assertEquals(down(b, 10, 10, 100), Suppress)
            timesOut()
            assertEquals(receive(sentInputs(1).head), Pass)
            holdSender()
            assertEquals(up(b, 10, 10, 400), Pass)
            assertEquals(down(b, 100, 100, 450), Pass)
            releaseSender()
            assert(noneSent(50))
            assertEquals(up(b, 100, 100, 500), Pass)
            assertEquals(takeAppLog(), List((b, true), (b, false), (b, true), (b, false)))
        }
    }

    test("the passed up of a resent down does not end the wait of the other button") {
        // Left's down resent and passed, then Right (X1 after a trigger change) waits: Left's up
        // passes, and the wait goes on, as in the Rust version. (The up of a down that passed as
        // it was ends it: see "the passed up of the other button of the pair ends the LR wait".)
        def resentLeft(): Unit = {
            reset(DataID.LR, DataID.None)
            assertEquals(down(Left, 10, 10, 100), Suppress)
            timesOut()
            val downs = sentInputs(1)
            assertEquals(buttonsOf(downs), List((Left, true)))
            assertEquals(receive(downs.head), Pass)
        }

        // The wait times out in its turn
        resentLeft()
        assertEquals(down(Right, 10, 10, 1000), Suppress)
        assertEquals(up(Left, 10, 10, 1050), Pass)
        assert(noneSent(50))
        timesOut()
        assertEquals(buttonsOf(sentInputs(1)), List((Right, true)))
        notScrolling()

        // Left pressed again within it makes the pair
        resentLeft()
        assertEquals(down(Right, 10, 10, 1000), Suppress)
        assertEquals(up(Left, 10, 10, 1050), Pass)
        assertEquals(down(Left, 10, 10, 1100), Suppress)
        scrolling()
        assert(noneSent(50))

        // The trigger changed after the resend: Left is not of the new pair
        resentLeft()
        Context.ForTests.setTrigger(DataID.RX1)
        assertEquals(down(X1, 10, 10, 1000), Suppress)
        assertEquals(up(Left, 10, 10, 1050), Pass)
        assert(noneSent(50))
        timesOut()
        assertEquals(buttonsOf(sentInputs(1)), List((X1, true)))
        notScrolling()
    }

    test("a move at the point of the waiting down does not end the wait") {
        reset(DataID.LR, DataID.None)
        down(Left, 10, 10, 100)
        assertEquals(move(10, 10, 110), Pass)
        assertEquals(down(Right, 10, 10, 150), Suppress)
        scrolling()
    }

    test("the waiting down released at its point: a click resent") {
        reset(DataID.LR, DataID.None)
        down(Left, 10, 10, 100)
        assertEquals(up(Left, 10, 10, 150), Suppress)
        assert(isClick(sentInputs(2), Left))
        notScrolling()
    }

    test("a reset ends the LR wait, and the lost input forgets its press") {
        // initState: the wait is ended (its down not resent), and the up of that press, whose
        // down reached no application, is suppressed alone
        reset(DataID.LR, DataID.None)
        down(Left, 10, 10, 100)
        Context.initState
        assert(noneSent(400))
        assertEquals(up(Left, 10, 10, 200), Suppress)

        // inputLost: the press is forgotten too (its up may have been missed, and the up of a
        // press made meanwhile reached the application with its down): the up passes
        reset(DataID.LR, DataID.None)
        down(Left, 10, 10, 100)
        Context.inputLost()
        assert(noneSent(400))
        assertEquals(up(Left, 10, 10, 200), Pass)
    }

    test("the keyboard hook's changes keep the mouse triggers") {
        reset(DataID.LR, DataID.VK_LMENU)

        // The wait of the LR trigger goes on: the other button makes the pair
        down(Left, 10, 10, 100)
        Context.ForTests.keyboardHookLost()
        Context.ForTests.keyboardHookRemoved()
        assertEquals(down(Right, 10, 10, 150), Suppress)
        scrolling()

        // The mouse scroll goes on
        Context.ForTests.keyboardHookLost()
        Context.ForTests.keyboardHookRemoved()
        assert(isScrolling)
        assert(noneSent(50))
    }

    test("the lost mouse hook ends the mouse scroll, the trigger's up passes") {
        reset(DataID.RightDrag, DataID.None)
        down(Right, 10, 10, 100)
        scrolling()
        Context.ForTests.mouseHookLost()
        notScrolling()
        assertEquals(up(Right, 10, 10, 800), Pass)
        assert(noneSent(50))
    }

    test("the lost input ends a drag scroll, its up passes") {
        // A drag scroll whose trigger was released and pressed again while locked: ended, and the
        // up after the unlock passes
        reset(DataID.RightDrag, DataID.None)
        down(Right, 10, 10, 100)
        scrolling()
        Context.inputLost()
        notScrolling()
        assertEquals(up(Right, 10, 10, 800), Pass)
    }

    test("a physical up ends what the triggers kept of its press") {
        // LR: a released scroll ended by Right's down (its up the trigger's), Left waits, then
        // Right's up comes: dropped as a lone up, the wait goes on, and nothing of Right's press
        // is kept after its up
        reset(DataID.LR, DataID.None)
        down(Left, 0, 0, 100)
        down(Right, 0, 0, 150)
        scrolling()
        up(Left, 0, 0, 200)
        up(Right, 0, 0, 250)
        scrolling()
        assertEquals(down(Right, 0, 0, 1000), Suppress)
        notScrolling()
        down(Left, 0, 0, 1050)
        assertEquals(up(Right, 0, 0, 1100), Suppress)
        assert(takeSent(0, 0).isEmpty)
        assert(!Context.LastFlags.isSuppressedDown(RightUp(mouseInfo(0, 0, 0, 0, 0, 0))))
        // The wait goes on: Right again makes the pair
        assertEquals(down(Right, 0, 0, 1150), Suppress)
        scrolling()
    }

    test("a new press forgets a resent down whose up was missed") {
        // LR: the wait of Left timed out (resent), its up missed, another button between; Left
        // pressed again over an excluded window (passed), then Right waits: Left's up passes as
        // that of the passed press, not resent as the up of the old resent down, and ends the wait
        // (Right's down resent, as the Rust version does)
        reset(DataID.LR, DataID.None)
        exclude()
        addExcludedPoint(100, 100)
        down(Left, 10, 10, 100)
        timesOut()
        val downs = sentInputs(1)
        assertEquals(receive(downs.head), Pass)
        // Longer from now: only Left's up can end Right's wait
        Context.ForTests.setNumber(DataID.pollTimeout, 3000)
        assertEquals(down(Middle, 10, 10, 400), Pass)
        assertEquals(up(Middle, 10, 10, 450), Pass)
        assertEquals(down(Left, 100, 100, 500), Pass)
        assertEquals(down(Right, 20, 20, 600), Suppress)
        assertEquals(up(Left, 20, 20, 650), Pass)
        assertEquals(buttonsOf(sentInputs(1)), List((Right, true)))
        assert(noneSent(300))
    }

    test("the passed up of the other button of the pair ends the LR wait") {
        // Right passed over an excluded window, Left waits out of it: Right's up passes and ends
        // the wait (Left's down resent at once); Right pressed again is not taken for the pair
        reset(DataID.LR, DataID.None)
        Context.ForTests.setNumber(DataID.pollTimeout, 3000)
        exclude()
        addExcludedPoint(100, 100)
        assertEquals(down(Right, 100, 100, 50), Pass)
        assertEquals(down(Left, 10, 10, 100), Suppress)
        assertEquals(up(Right, 100, 100, 150), Pass)
        val downs = sentInputs(1)
        assertEquals(buttonsOf(downs), List((Left, true)))
        assertEquals(receive(downs.head), Pass)
        down(Right, 10, 10, 200)
        notScrolling()
    }

    test("the drag trigger: a click is resent unless it was dragged") {
        // Released at the point of its down: the scroll ends and the click is resent
        reset(DataID.RightDrag, DataID.None)
        Context.ForTests.setDraggedLock(true)
        assertEquals(down(Right, 10, 10, 100), Suppress)
        scrolling()
        assertEquals(up(Right, 10, 10, 150), Suppress)
        notScrolling()
        assert(isClick(sentInputs(2), Right))

        // Moved: dragged, released (draggedLock), no click
        assertEquals(down(Right, 10, 10, 200), Suppress)
        assertEquals(move(11, 10, 210), Suppress)
        assertEquals(up(Right, 11, 10, 250), Suppress)
        scrolling()
        assert(noneSent(50))

        // Released, the moves are suppressed and the next down ends it, with no click
        assertEquals(move(40, 40, 300), Suppress)
        assertEquals(down(Right, 40, 40, 400), Suppress)
        notScrolling()
        assertEquals(up(Right, 40, 40, 450), Suppress)
        assert(noneSent(50))
    }

    test("the drag trigger takes a scroll or a real move as dragged") {
        // Scrolled with no move seen by the hook: dragged, released (draggedLock)
        reset(DataID.RightDrag, DataID.None)
        Context.ForTests.setDraggedLock(true)
        down(Right, 10, 10, 100)
        scrolling()
        Context.setScrolled()
        assertEquals(up(Right, 10, 10, 200), Suppress)
        scrolling()
        assert(noneSent(50))

        // Dragged with draggedLock off: its up ends the scroll, with no click
        reset(DataID.RightDrag, DataID.None)
        down(Right, 10, 10, 100)
        assertEquals(move(12, 10, 120), Suppress)
        assertEquals(up(Right, 12, 10, 200), Suppress)
        notScrolling()
        assert(noneSent(50))

        // A move to the same point and an injected move are not a drag: the up ends the scroll
        // and the click is resent
        reset(DataID.RightDrag, DataID.None)
        Context.ForTests.setDraggedLock(true)
        down(Right, 10, 10, 1000)
        assertEquals(move(10, 10, 1010), Suppress)
        assertEquals(moveInjected(30, 30, 1020), Suppress)
        assertEquals(up(Right, 10, 10, 1100), Suppress)
        notScrolling()
        assert(isClick(sentInputs(2), Right))
    }

    private def wheelsOf(inputs: List[INPUT]): Int =
        inputs.count(i => (i.input.mi.dwFlags.intValue & win32ex.User32Ex.MOUSEEVENTF_WHEEL) != 0)

    test("a move of RawInput before the start of the scroll is dropped, and the click is resent") {
        reset(DataID.RightDrag, DataID.None)
        // Also with the time wrapped around (0xFFFFFFFE before 5, Int.MaxValue before Int.MinValue)
        for ((start, before) <- List((1000, 999), (5, -2), (Int.MinValue, Int.MaxValue))) {
            assertEquals(down(Right, 10, 10, start), Suppress)
            scrolling()
            rawMoveAt(before, 0, 30)
            assertEquals(up(Right, 10, 10, start + 50), Suppress)
            notScrolling()
            val sent = sentInputs(2)
            assertEquals(wheelsOf(sent), 0)
            assert(isClick(sent, Right))
        }

        // One at the same time scrolls: a drag
        assertEquals(down(Right, 10, 10, 2000), Suppress)
        rawMoveAt(2000, 0, 30)
        assertEquals(up(Right, 10, 10, 2050), Suppress)
        val sent = takeSent(3, 100)
        assertEquals(wheelsOf(sent), 1)
        assertEquals(buttonsOf(sent), Nil)
    }

    test("the drag trigger: a move within dragThreshold is not a drag, nothing scrolled") {
        // The moves added up by axis (x: 2 + 3, y: 1) are within it: the scroll is held (the move
        // of RawInput dropped), the up ends the scroll and the click is resent
        reset(DataID.MiddleDrag, DataID.None)
        Context.ForTests.setDraggedLock(true)
        Context.ForTests.setNumber(DataID.dragThreshold, 5)
        assertEquals(down(Middle, 10, 10, 100), Suppress)
        scrolling()
        assertEquals(move(12, 10, 110), Suppress)
        rawMove(0, 30)
        assertEquals(move(13, 11, 120), Suppress)
        rawMove(0, 30)
        assertEquals(up(Middle, 10, 10, 200), Suppress)
        notScrolling()
        val clicked = sentInputs(2)
        assertEquals(wheelsOf(clicked), 0)
        assert(isClick(clicked, Middle))

        // A move back and forth adds up too (x: 3 + 3 = 6): past it, a drag, it scrolls from then,
        // released (draggedLock) with no click
        assertEquals(down(Middle, 10, 10, 300), Suppress)
        assertEquals(move(13, 10, 310), Suppress)
        rawMove(0, 30)
        assertEquals(move(7, 10, 320), Suppress)
        rawMove(0, 30)
        assertEquals(up(Middle, 10, 10, 400), Suppress)
        scrolling()
        assertEquals(down(Middle, 10, 10, 500), Suppress)
        notScrolling()
        assertEquals(up(Middle, 10, 10, 550), Suppress)
        val sent = takeSent(Int.MaxValue, 200)
        assert(wheelsOf(sent) > 0)
        assertEquals(buttonsOf(sent), Nil)
    }

    // A press of the drag trigger at (x, y) with the moves of the hook (points) and of RawInput
    // (x, y) (draggedLock on): whether it was a drag (released, ended by the next down with no
    // click) or a click (the scroll ended, the click resent)
    private def isDragOf(x: Int, y: Int, hook: List[(Int, Int)], raw: List[(Int, Int)], time: Int): Boolean = {
        assertEquals(down(Right, x, y, time), Suppress)
        for ((hx, hy) <- hook) assertEquals(move(hx, hy, time + 10), Suppress)
        for ((rx, ry) <- raw) rawMove(rx, ry)
        assertEquals(up(Right, x, y, time + 100), Suppress)
        val dragged = isScrolling
        if (dragged) {
            assertEquals(down(Right, x, y, time + 200), Suppress)
            assertEquals(up(Right, x, y, time + 250), Suppress)
            assertEquals(buttonsOf(takeSent(Int.MaxValue, 200)), Nil)
        }
        else
            assert(isClick(sentInputs(2), Right))
        notScrolling()
        dragged
    }

    test("dragThreshold: a move toward the edge the cursor is at is not added up, a click") {
        reset(DataID.RightDrag, DataID.None)
        Context.ForTests.setDraggedLock(true)
        Context.ForTests.setNumber(DataID.dragThreshold, 5)
        // At the top edge: a move up (the hook's point stays there, RawInput's dropped) is a click
        assert(!isDragOf(500, 0, List((500, 0)), List((0, -30)), 1000))
        // Along it or away from it, a drag
        assert(isDragOf(500, 0, List((506, 0)), Nil, 2000))
        assert(isDragOf(500, 0, List((500, 6)), Nil, 3000))
        // 3 px below it: a move up stopped at it is 3 px (twice: 6, a drag)
        assert(!isDragOf(500, 3, List((500, 0)), Nil, 4000))
        assert(isDragOf(500, 3, List((500, 0), (500, 0)), Nil, 5000))
    }

    test("dragThreshold holds only the drag triggers' scroll") {
        // The single trigger scrolls at once, its moves seen by the hook or not
        reset(DataID.Middle, DataID.None)
        Context.ForTests.setNumber(DataID.dragThreshold, 5)
        assertEquals(down(Middle, 10, 10, 100), Suppress)
        scrolling()
        rawMove(0, 30)
        assertEquals(up(Middle, 10, 10, 1000), Suppress)
        notScrolling()
        assert(wheelsOf(takeSent(Int.MaxValue, 200)) > 0)
    }

    test("a drag changes the cursor at its first wheel event if it has not moved, once") {
        // dragThreshold 0, at the top edge: a move up scrolls with no move of the hook, and changes
        // the cursor (once: the three system cursors), not again when it moves once released
        // (draggedLock)
        reset(DataID.RightDrag, DataID.None)
        Context.ForTests.setDraggedLock(true)
        Context.ForTests.setBoolean(DataID.cursorChange, true)
        Context.ForTests.setBoolean(DataID.vhAdjusterMode, false)
        assertEquals(down(Right, 500, 0, 100), Suppress)
        assertEquals(move(500, 0, 110), Suppress)
        val changes = cursorSets.get
        rawMove(0, -30)
        assertEquals(cursorSets.get, changes + 3)
        rawMove(0, -30)
        assertEquals(up(Right, 500, 0, 200), Suppress)
        scrolling()
        assertEquals(move(500, 5, 300), Suppress)
        assertEquals(cursorSets.get, changes + 3)
        assertEquals(move(500, 9, 310), Suppress)
        assertEquals(cursorSets.get, changes + 3)
        assertEquals(down(Right, 500, 0, 400), Suppress)
        notScrolling()
        assertEquals(up(Right, 500, 0, 450), Suppress)
        assertEquals(buttonsOf(takeSent(Int.MaxValue, 200)), Nil)
    }

    test("a drag changes the cursor by the same conditions at its first move and its first wheel event") {
        def changesOf(cursorChange: Boolean, vhAdjuster: Boolean)(f: => Unit): Int = {
            reset(DataID.RightDrag, DataID.None)
            Context.ForTests.setBoolean(DataID.cursorChange, cursorChange)
            Context.ForTests.setBoolean(DataID.vhAdjusterMode, vhAdjuster)
            assertEquals(down(Right, 500, 400, 100), Suppress)
            val changes = cursorSets.get
            f
            val res = cursorSets.get - changes
            up(Right, 500, 400, 1000)
            notScrolling()
            res
        }
        def moved(): Unit = assertEquals(move(500, 405, 110), Suppress)
        def scrolled(): Unit = rawMove(0, 30)
        try {
            // Moved before it scrolls: not changed again
            assertEquals(changesOf(true, false) { moved(); scrolled(); moved() }, 3)
            assertEquals(changesOf(true, false)(scrolled()), 3)
            // A move that sends no wheel event (within verticalThreshold) does not change it
            Context.ForTests.setNumber(DataID.verticalThreshold, 50)
            assertEquals(changesOf(true, false)(scrolled()), 0)
            Context.ForTests.setNumber(DataID.verticalThreshold, 0)
            assertEquals(changesOf(false, false) { scrolled(); moved() }, 0)
            // VH Adjuster: by the direction of the scroll only
            assertEquals(changesOf(true, true)(moved()), 0)
            assertEquals(changesOf(true, true)(scrolled()), 3)
        }
        finally {
            Context.ForTests.setNumber(DataID.verticalThreshold, 0)
            Context.ForTests.setBoolean(DataID.vhAdjusterMode, false)
            Context.ForTests.setBoolean(DataID.cursorChange, true)
        }
    }

    test("a click of the drag trigger leaves nothing to the keyboard trigger's scroll") {
        // Clicked (no move, and a move within dragThreshold), then the keyboard trigger's scroll:
        // its moves are not taken as the drag of the click (the cursor is not changed again)
        for ((threshold, (x, y)) <- List((0, (10, 10)), (5, (12, 10)))) {
            reset(DataID.RightDrag, DataID.VK_LMENU)
            Context.ForTests.setBoolean(DataID.cursorChange, true)
            Context.ForTests.setNumber(DataID.dragThreshold, threshold)
            assertEquals(down(Right, 10, 10, 100), Suppress)
            assertEquals(move(x, y, 110), Suppress)
            assertEquals(up(Right, 10, 10, 200), Suppress)
            assert(isClick(sentInputs(2), Right))
            assertEquals(keyDown(VK_LMENU, 300), Suppress)
            scrolling()
            val changes = cursorSets.get
            assertEquals(move(14, 10, 310), Suppress)
            assertEquals(move(40, 40, 320), Suppress)
            assertEquals(cursorSets.get, changes)
            assertEquals(keyUp(VK_LMENU, 1000), Suppress)
            notScrolling()
        }
    }

    test("an X button that is neither X1 nor X2 is passed, not taken as X2") {
        def pass(time: Int)(using munit.Location): Unit = for (n <- Seq(0, 3, 0x8000)) {
            assertEquals(xEvent(true, n, 10, 10, time), Pass, s"$n")
            assertEquals(xEvent(false, n, 10, 10, time + 1), Pass, s"$n")
        }
        reset(DataID.X2, DataID.None)
        pass(100)
        notScrolling()
        // It does not end the scroll of X2, held as its up is not X2's
        assertEquals(down(X2, 10, 10, 200), Suppress)
        scrolling()
        pass(1000)
        scrolling()
        assertEquals(up(X2, 10, 10, 1100), Suppress)
        notScrolling()
    }

    test("the Left trigger passes the right button alone") {
        reset(DataID.Left, DataID.None)
        assertEquals(down(Right, 10, 10, 100), Pass)
        assertEquals(up(Right, 10, 10, 110), Pass)
        notScrolling()
        assertEquals(down(Left, 10, 10, 200), Suppress)
        assertEquals(down(Right, 10, 10, 220), Suppress)
        scrolling()
    }

    test("the trigger changed while the LR pair holds its scroll: the pair's ups are suppressed") {
        reset(DataID.LR, DataID.None)
        down(Left, 0, 0, 100)
        down(Right, 0, 0, 150)
        scrolling()
        Context.ForTests.setTrigger(DataID.Middle)
        notScrolling()
        assertEquals(up(Left, 0, 0, 200), Suppress)
        assertEquals(up(Right, 0, 0, 250), Suppress)
        assert(noneSent(50))
        // The buttons as the new trigger takes them
        assertEquals(down(Left, 0, 0, 300), Pass)
        assertEquals(up(Left, 0, 0, 350), Pass)
    }

    test("the trigger changed after the LR wait resent its down: the click is whole") {
        // The resent down has passed: its up passes
        reset(DataID.LR, DataID.None)
        down(Left, 10, 10, 100)
        timesOut()
        val downs = sentInputs(1)
        assertEquals(receive(downs.head), Pass)
        Context.ForTests.setTrigger(DataID.Middle)
        assertEquals(up(Left, 10, 10, 400), Pass)
        assert(noneSent(50))

        // It has not passed yet (the sender slow): its up is resent after it
        reset(DataID.LR, DataID.None)
        down(Left, 10, 10, 100)
        holdSender()
        timesOut()
        Context.ForTests.setTrigger(DataID.Middle)
        assertEquals(up(Left, 10, 10, 400), Suppress)
        releaseSender()
        val inputs = sentInputs(2)
        assertEquals(buttonsOf(inputs), List((Left, true), (Left, false)))
        assertEquals(inputs.map(receive), List(Pass, Pass))
    }

    test("the trigger changed while the LR wait is pending: the wait is canceled, the up suppressed") {
        reset(DataID.LR, DataID.None)
        down(Left, 10, 10, 100)
        Context.ForTests.setTrigger(DataID.Middle)
        assert(!waitTimesOut())
        assert(noneSent(50))
        assertEquals(up(Left, 10, 10, 500), Suppress)
    }

    test("a down resent for a press forgotten is dropped, one of an unknown kind passes") {
        reset(DataID.LR, DataID.None)
        down(Left, 10, 10, 100)
        timesOut()
        val d = sentInputs(1).head
        // The press forgotten (e.g. the session locked) before the resent down reaches the hook:
        // the down would leave the button pressed
        Context.inputLost()
        assertEquals(receive(d), Suppress)

        // The kind bits of none (3): not W10Wheel's, passed as the input of other software
        val mi = d.input.mi
        mi.dwExtraInfo = new ULONG_PTR(mi.dwExtraInfo.longValue | (3L << 56))
        assertEquals(receive(d), Pass)
    }

    test("Pause turned on ends the LR wait, the key's up is suppressed alone") {
        reset(DataID.LR, DataID.VK_LMENU)
        down(Left, 10, 10, 100)
        assertEquals(keyDown(VK_LMENU, 110), Suppress)
        Context.ForTests.pauseOn()
        // The wait's down is not resent
        assert(!waitTimesOut())
        assert(noneSent(50))
        // The up of the key suppressed in its scroll is suppressed alone, as its down was
        assertEquals(keyUp(VK_LMENU, 600), Suppress)
        assertEquals(keyUp(VK_LMENU, 650), Pass)
        Context.exitScrollMode
    }

    test("a resent down still queued when Pause is turned on is not sent") {
        // The mouse hook is removed while paused: it would not drop the down if its physical up
        // has passed already (dropResent), and nothing would release it. The sender is held by the
        // click of a first press (it sends a click whole), the down of the second queued behind it.
        reset(DataID.LR, DataID.None)
        holdSender()
        down(Left, 10, 10, 100)
        up(Left, 10, 10, 150)
        down(Left, 10, 10, 300)
        assert(waitTimesOut())
        setPaused(true)
        releaseSender()
        assertEquals(buttonsOf(sentInputs(2)), List((Left, true), (Left, false)))
        assert(noneSent(50))
    }

    // The virtual keys of the modifiers as GetAsyncKeyState is asked (Shift, Ctrl, Alt; Win by side)
    private val VK_SHIFT = 0x10
    private val VK_CONTROL = 0x11
    private val VK_MENU = 0x12
    private val VK_LWIN = 0x5B
    private val VK_RWIN = 0x5C

    test("a drag trigger pressed with a modifier key chosen passes its down and up") {
        for ((id, vk) <- List((DataID.ignoreDragWithShift, VK_SHIFT), (DataID.ignoreDragWithCtrl, VK_CONTROL),
                              (DataID.ignoreDragWithAlt, VK_MENU), (DataID.ignoreDragWithWin, VK_LWIN),
                              (DataID.ignoreDragWithWin, VK_RWIN))) {
            reset(DataID.RightDrag, DataID.None)
            Context.ForTests.setBoolean(id, true)
            setKeyDown(vk, true)
            assertEquals(down(Right, 10, 10, 100), Pass)
            notScrolling()
            assertEquals(move(40, 40, 120), Pass)
            assertEquals(up(Right, 40, 40, 150), Pass)
            assert(noneSent(50))

            // Without the key: the trigger
            setKeyDown(vk, false)
            assertEquals(down(Right, 10, 10, 200), Suppress)
            scrolling()
            assertEquals(up(Right, 10, 10, 250), Suppress)
            notScrolling()
            assert(isClick(sentInputs(2), Right))
        }
    }

    test("a modifier key not chosen keeps the drag trigger") {
        // Alt chosen: Ctrl + drag still scrolls (e.g. to zoom); none chosen (the default): Alt too
        for (chosen <- List(true, false)) {
            reset(DataID.RightDrag, DataID.None)
            Context.ForTests.setBoolean(DataID.ignoreDragWithAlt, chosen)
            setKeyDown(if (chosen) VK_CONTROL else VK_MENU, true)
            assertEquals(down(Right, 10, 10, 100), Suppress)
            scrolling()
            assertEquals(move(12, 10, 120), Suppress)
            assertEquals(up(Right, 12, 10, 200), Suppress)
            notScrolling()
            assert(noneSent(50))
        }
    }

    test("the modifier keys are taken at the down of the drag trigger only") {
        // Released before the up: the press passed, its up passes too
        reset(DataID.LeftDrag, DataID.None)
        Context.ForTests.setBoolean(DataID.ignoreDragWithShift, true)
        setKeyDown(VK_SHIFT, true)
        assertEquals(down(Left, 10, 10, 100), Pass)
        setKeyDown(VK_SHIFT, false)
        assertEquals(up(Left, 10, 10, 150), Pass)
        assert(noneSent(50))

        // Pressed after the down: the scroll goes on, and the click is resent at the up
        assertEquals(down(Left, 10, 10, 200), Suppress)
        scrolling()
        setKeyDown(VK_SHIFT, true)
        assertEquals(up(Left, 10, 10, 250), Suppress)
        notScrolling()
        assert(isClick(sentInputs(2), Left))
    }

    test("a drag trigger pressed with a modifier key chosen still ends a locked scroll") {
        // As any down: the released scroll (draggedLock) ends, the down and its up suppressed
        reset(DataID.MiddleDrag, DataID.None)
        Context.ForTests.setDraggedLock(true)
        Context.ForTests.setBoolean(DataID.ignoreDragWithAlt, true)
        assertEquals(down(Middle, 10, 10, 100), Suppress)
        assertEquals(move(12, 10, 110), Suppress)
        assertEquals(up(Middle, 12, 10, 200), Suppress)
        scrolling()
        setKeyDown(VK_MENU, true)
        assertEquals(down(Middle, 12, 10, 300), Suppress)
        notScrolling()
        assertEquals(up(Middle, 12, 10, 350), Suppress)
        assert(noneSent(50))

        // The next press with Alt passes
        assertEquals(down(Middle, 12, 10, 400), Pass)
        notScrolling()
        assertEquals(up(Middle, 12, 10, 450), Pass)
    }

    test("the modifier keys chosen do not change the single triggers") {
        reset(DataID.Middle, DataID.None)
        Context.ForTests.setBoolean(DataID.ignoreDragWithAlt, true)
        setKeyDown(VK_MENU, true)
        assertEquals(down(Middle, 10, 10, 100), Suppress)
        scrolling()
        assertEquals(up(Middle, 10, 10, 1000), Suppress)
        notScrolling()
    }

    test("another button's down ends the LR wait: the waiting down is resent, and its up passes") {
        // As the Rust version: the waiting down is resent at once (not after the timeout, nor after
        // the other button's whole click), and its up passes
        for (b <- List(Middle, X1, X2)) {
            reset(DataID.LR, DataID.None)
            // Longer than the waits below: the timeout does not resend the down
            Context.ForTests.setNumber(DataID.pollTimeout, 3000)
            assertEquals(down(Left, 10, 10, 100), Suppress)
            assertEquals(down(b, 10, 10, 120), Pass)
            val downs = sentInputs(1)
            assertEquals(buttonsOf(downs), List((Left, true)))
            assertEquals(receive(downs.head), Pass)
            assertEquals(up(b, 10, 10, 150), Pass)
            assertEquals(up(Left, 10, 10, 200), Pass)
            assert(noneSent(300))
            notScrolling()
        }
    }

    test("another button's up ends the LR wait, and passes") {
        // Pressed before the wait (passed), released while it goes on: its up passes as it is, and
        // the waiting down is resent
        for (b <- List(Middle, X1)) {
            reset(DataID.LR, DataID.None)
            Context.ForTests.setNumber(DataID.pollTimeout, 3000)
            assertEquals(down(b, 10, 10, 50), Pass)
            assertEquals(down(Left, 10, 10, 100), Suppress)
            assertEquals(up(b, 10, 10, 150), Pass)
            val inputs = sentInputs(1)
            assertEquals(buttonsOf(inputs), List((Left, true)))
            assertEquals(receive(inputs.head), Pass)
            assertEquals(up(Left, 10, 10, 200), Pass)
            assert(noneSent(50))
            notScrolling()
        }
    }

    test("the up of another button's suppressed down does not end the LR wait") {
        // The middle button ends a released scroll (its down suppressed), then Left waits: the
        // middle's up is suppressed, and the wait goes on (Right makes the pair)
        reset(DataID.LR, DataID.None)
        down(Left, 0, 0, 100)
        down(Right, 0, 0, 150)
        scrolling()
        up(Left, 0, 0, 200)
        up(Right, 0, 0, 250)
        assertEquals(down(Middle, 0, 0, 1000), Suppress)
        notScrolling()
        assertEquals(down(Left, 0, 0, 1050), Suppress)
        assertEquals(up(Middle, 0, 0, 1100), Suppress)
        assert(takeSent(0, 0).isEmpty)
        assertEquals(down(Right, 0, 0, 1150), Suppress)
        scrolling()
    }

    test("another button released and pressed again while the sender is slow keeps its order") {
        // X1 held, Left waits; X1 released (it ends the wait) and pressed again before the sender
        // has sent what the wait queued: the application gets X1's down, up, down and up in their
        // order
        reset(DataID.LR, DataID.None)
        Context.ForTests.setNumber(DataID.pollTimeout, 3000)
        assertEquals(down(X1, 10, 10, 50), Pass)
        assertEquals(down(Left, 10, 10, 100), Suppress)
        holdSender()
        up(X1, 10, 10, 150)
        down(X1, 10, 10, 160)
        releaseSender()
        // The sender sends what was queued
        Thread.sleep(200)
        up(X1, 10, 10, 300)
        val x1 = takeAppLog().filter(_._1 == X1)
        assertEquals(x1, List((X1, true), (X1, false), (X1, true), (X1, false)))
    }

    test("the other button of the Left or Right trigger released and pressed again keeps its order") {
        // Left: Right held (passed, not the trigger's button: no record of it), Left waits; Right
        // released (it ends the wait) and pressed again before the sender has sent what the wait
        // queued: the application gets Right's down, up, down and up in their order. Right: the
        // same, the buttons the other way.
        for ((trigger, first, other) <- List((DataID.Left, Left, Right), (DataID.Right, Right, Left))) {
            reset(trigger, DataID.None)
            Context.ForTests.setNumber(DataID.pollTimeout, 3000)
            assertEquals(down(other, 10, 10, 50), Pass)
            assertEquals(down(first, 10, 10, 100), Suppress)
            holdSender()
            up(other, 10, 10, 150)
            down(other, 10, 10, 160)
            releaseSender()
            // The sender sends what was queued
            Thread.sleep(200)
            up(other, 10, 10, 300)
            val all = takeAppLog()
            assertEquals(all.filter(_._1 == other), List((other, true), (other, false), (other, true), (other, false)))
            // The waiting down resent (not lost)
            assert(all.contains((first, true)), all)
        }
    }

    test("the LR waits ended by another button while the sender is slow keep each click") {
        // Twice: Left waits, X1 ends the wait (Left's down resent alone), Left's up resent for
        // it, X1 released; all queued while the sender is held. Each resent down passes with its
        // up when they come: the second press's up queued does not drop the first one's down.
        reset(DataID.LR, DataID.None)
        Context.ForTests.setNumber(DataID.pollTimeout, 3000)
        holdSender()
        for (t <- List(100, 300)) {
            assertEquals(down(Left, 10, 10, t), Suppress)
            assertEquals(down(X1, 10, 10, t + 20), Pass)
            assertEquals(up(Left, 10, 10, t + 40), Suppress)
            assertEquals(up(X1, 10, 10, t + 60), Pass)
        }
        releaseSender()
        val inputs = sentInputs(4)
        assertEquals(buttonsOf(inputs), List((Left, true), (Left, false), (Left, true), (Left, false)))
        assertEquals(inputs.map(receive), List(Pass, Pass, Pass, Pass))
    }

    test("a passed physical down drops earlier queued releases so a hold is not broken") {
        def setup(): List[INPUT] = {
            reset(DataID.LR, DataID.None)
            Context.ForTests.setNumber(DataID.pollTimeout, 3000)
            exclude()
            addExcludedPoint(100, 100)
            holdSender()
            assertEquals(down(Left, 10, 10, 100), Suppress)
            assertEquals(down(X1, 10, 10, 120), Pass)
            assertEquals(up(Left, 10, 10, 140), Suppress)
            assertEquals(up(X1, 10, 10, 160), Pass)
            releaseSender()
            val inputs = sentInputs(2)
            assertEquals(buttonsOf(inputs), List((Left, true), (Left, false)))
            inputs
        }

        // 1. Resent Down and Release arrive while a later physical press on an excluded window is
        // still held: both are dropped so the hold/drag is not released early.
        val inputs1 = setup()
        assertEquals(down(Left, 100, 100, 200), Pass)
        assertEquals(inputs1.map(receive), List(Suppress, Suppress))
        assertEquals(up(Left, 100, 100, 300), Pass)

        // 2. Resent Down passed before the later physical press, then Release arrives while that
        // press is still held: Release is dropped so the hold stays intact until the physical Up.
        val inputs2 = setup()
        assertEquals(receive(inputs2.head), Pass)
        assertEquals(down(Left, 100, 100, 200), Pass)
        assertEquals(receive(inputs2(1)), Suppress)
        assertEquals(up(Left, 100, 100, 300), Pass)

        // 3. The later physical press already completed before the earlier resent Down and Release
        // arrive: both are dropped rather than replayed out of order.
        val inputs3 = setup()
        assertEquals(down(Left, 100, 100, 200), Pass)
        assertEquals(up(Left, 100, 100, 220), Pass)
        assertEquals(inputs3.map(receive), List(Suppress, Suppress))
    }

    test("another button ending a released scroll ends the LR wait too") {
        // Left waits in the keyboard trigger's scroll, the key released (the scroll locked): the
        // middle button ends the scroll (suppressed), and the wait (its down resent at once)
        reset(DataID.LR, DataID.VK_LMENU)
        Context.ForTests.setNumber(DataID.pollTimeout, 3000)
        assertEquals(keyDown(VK_LMENU, 100), Suppress)
        assertEquals(down(Left, 10, 10, 150), Suppress)
        assertEquals(keyUp(VK_LMENU, 200), Suppress)
        assert(isScrolling)
        assertEquals(down(Middle, 10, 10, 300), Suppress)
        notScrolling()
        val downs = sentInputs(1)
        assertEquals(buttonsOf(downs), List((Left, true)))
        assertEquals(receive(downs.head), Pass)
        assertEquals(up(Middle, 10, 10, 350), Suppress)
        assertEquals(up(Left, 10, 10, 400), Pass)
        assert(noneSent(50))
    }
}
