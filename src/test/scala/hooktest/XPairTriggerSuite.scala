package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The double triggers of a left or right button and an X button (LX1, LX2, RX1, RX2): they work
// as the LR trigger does, with the X button in place of the other of the left and right buttons.
// Each test runs for the four of them. The resent inputs are taken back through the hook
// (receive), as Windows sends them. As W10Wheel.NET's XPairTriggerTests.

import com.sun.jna.platform.win32.WinUser.INPUT

import Harness._
import Harness.Button._
import Harness.Decision._
import Remap.Target

class XPairTriggerSuite extends munit.FunSuite {
    private def notScrolling(): Unit = assert(!isScrolling, "not scrolling")
    private def scrolling(): Unit = assert(isScrolling, "scrolling")

    private def sentInputs(count: Int): List[INPUT] = takeSent(count, 1000)
    private def buttonsOf(inputs: List[INPUT]): List[(Button, Boolean)] = inputs.flatMap(buttonOfInput)
    private def sentButtons(count: Int): List[(Button, Boolean)] = buttonsOf(sentInputs(count))

    // The inputs sent (count of them) are those, and pass the hook when they come back
    private def sentAndPassed(expected: List[(Button, Boolean)]): Unit = {
        val inputs = sentInputs(expected.length)
        assertEquals(buttonsOf(inputs), expected)
        for (i <- inputs)
            assertEquals(receive(i), Pass)
    }

    // (the trigger, its left or right button, its X button, the other of the left and right
    // buttons, the other X button)
    private case class Case(trigger: String, lr: Button, x: Button, other: Button, otherX: Button)

    private val cases = List(
        Case(DataID.LX1, Left, X1, Right, X2),
        Case(DataID.LX2, Left, X2, Right, X1),
        Case(DataID.RX1, Right, X1, Left, X2),
        Case(DataID.RX2, Right, X2, Left, X1))

    // The two buttons of the pair in both orders: (first, second)
    private def orders(c: Case) = List((c.lr, c.x), (c.x, c.lr))

    private def mkTargets(pairs: (Int, Target)*): Vector[Target] = {
        val m = pairs.toMap
        Vector.tabulate(Remap.BUTTON_COUNT)(i => m.getOrElse(i, Target.NoChange))
    }

    private def setRemap(enabled: Boolean, pairs: (Int, Target)*): Unit =
        Remap.ForTests.setConfig(Remap.Config(enabled, mkTargets(pairs*)))

    // The button index of Remap (Mouse.buttonOf)
    private def indexOf(b: Button): Int = b.ordinal

    test("N1 the pair pressed in either order starts the scroll") {
        for (c <- cases; (first, second) <- orders(c)) {
            reset(c.trigger, DataID.None)
            assertEquals(down(first, 10, 10, 100), Suppress)
            notScrolling()
            assertEquals(down(second, 10, 10, 150), Suppress)
            scrolling()
            assert(!waitTimesOut())
            assertEquals(up(first, 10, 10, 200), Suppress)
            assertEquals(up(second, 10, 10, 500), Suppress)
            notScrolling()
            assert(noneSent(50))
        }
    }

    test("N2 the pair's scroll ends at the second up, is locked by quick ups, and ended by a down") {
        for (c <- cases) {
            reset(c.trigger, DataID.None)

            // The first up keeps the scroll; the second, later than the locktime, ends it
            down(c.lr, 0, 0, 100)
            down(c.x, 0, 0, 150)
            assertEquals(up(c.lr, 0, 0, 200), Suppress)
            scrolling()
            assertEquals(up(c.x, 0, 0, 500), Suppress)
            notScrolling()

            // Within the locktime: locked, the other button's down ends it
            down(c.lr, 0, 0, 1000)
            down(c.x, 0, 0, 1050)
            up(c.x, 0, 0, 1100)
            up(c.lr, 0, 0, 1150)
            scrolling()
            assertEquals(down(c.other, 0, 0, 1500), Suppress)
            notScrolling()
            assertEquals(up(c.other, 0, 0, 1550), Suppress)
            assert(noneSent(50))

            // Locked, the pair pressed again: the first down ends the scroll, the second waits,
            // and its click is resent (the first's up suppressed as an up without its down), as
            // the LR trigger does
            down(c.lr, 0, 0, 2000)
            down(c.x, 0, 0, 2050)
            up(c.x, 0, 0, 2100)
            up(c.lr, 0, 0, 2150)
            scrolling()
            assertEquals(down(c.lr, 0, 0, 2500), Suppress)
            notScrolling()
            assertEquals(down(c.x, 0, 0, 2550), Suppress)
            assertEquals(up(c.lr, 0, 0, 2600), Suppress)
            assertEquals(up(c.x, 0, 0, 2650), Suppress)
            sentAndPassed(List((c.x, true), (c.x, false)))
            notScrolling()
        }
    }

    test("N3 a timed out wait resends its down, its up passes, of the X button too") {
        // The X button sent with its mouseData (buttonOfInput fails on a wrong one)
        for (c <- cases; b <- List(c.lr, c.x)) {
            reset(c.trigger, DataID.None)
            assertEquals(down(b, 50, 60, 100), Suppress)
            assert(waitTimesOut())
            sentAndPassed(List((b, true)))
            assertEquals(up(b, 50, 60, 400), Pass)
            notScrolling()
            assert(noneSent(50))
        }
    }

    test("N4 a button of the pair released at its point resends its click") {
        for (c <- cases; b <- List(c.lr, c.x)) {
            reset(c.trigger, DataID.None)
            assertEquals(down(b, 10, 10, 100), Suppress)
            assertEquals(up(b, 10, 10, 150), Suppress)
            sentAndPassed(List((b, true), (b, false)))
            assert(!waitTimesOut())
            notScrolling()
        }
    }

    test("N5 a move ends the wait: the down resent, its up passes") {
        for (c <- cases; b <- List(c.lr, c.x)) {
            reset(c.trigger, DataID.None)
            assertEquals(down(b, 10, 10, 100), Suppress)
            assertEquals(move(12, 10, 120), Suppress)
            sentAndPassed(List((b, true)))
            assertEquals(move(14, 10, 130), Pass)
            assertEquals(up(b, 14, 10, 200), Pass)
            assert(noneSent(50))
            notScrolling()
        }
    }

    test("N6 a button not of the pair passes and ends the wait") {
        // The waiting down is resent at once, its up passes. Which of the resent down and the other
        // button's down the application gets first is not checked.
        for (c <- cases; b <- List(c.lr, c.x); n <- List(c.other, Middle, c.otherX)) {
            reset(c.trigger, DataID.None)
            Context.ForTests.setNumber(DataID.pollTimeout, 3000)
            assertEquals(down(b, 10, 10, 100), Suppress)
            assertEquals(down(n, 10, 10, 120), Pass)
            sentAndPassed(List((b, true)))
            assertEquals(up(n, 10, 10, 150), Pass)
            assertEquals(up(b, 10, 10, 200), Pass)
            assert(noneSent(50))
            notScrolling()
        }
    }

    test("N7 the buttons not of the pair pass during the pressed scroll") {
        for (c <- cases; n <- List(c.other, Middle, c.otherX)) {
            reset(c.trigger, DataID.None)
            down(c.lr, 0, 0, 100)
            down(c.x, 0, 0, 150)
            scrolling()
            assertEquals(down(n, 0, 0, 200), Pass)
            assertEquals(up(n, 0, 0, 250), Pass)
            scrolling()
            assert(noneSent(50))
            assertEquals(up(c.lr, 0, 0, 300), Suppress)
            assertEquals(up(c.x, 0, 0, 600), Suppress)
            notScrolling()
        }
    }

    test("N8 the trigger changed while waiting or after the resend") {
        for (c <- cases) {
            // Waiting: the wait is canceled, its down not resent, its up suppressed
            reset(c.trigger, DataID.None)
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            Context.ForTests.setTrigger(DataID.LR)
            assert(!waitTimesOut())
            assert(noneSent(50))
            assertEquals(up(c.x, 10, 10, 500), Suppress)
            assert(noneSent(50))

            // The down resent (timed out), and passed: its up passes
            reset(c.trigger, DataID.None)
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            assert(waitTimesOut())
            sentAndPassed(List((c.x, true)))
            Context.ForTests.setTrigger(DataID.LR)
            assertEquals(up(c.x, 10, 10, 400), Pass)
            assert(noneSent(50))

            // The down resent, not passed yet: its up is resent after it
            reset(c.trigger, DataID.None)
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            assert(waitTimesOut())
            Context.ForTests.setTrigger(DataID.LR)
            assertEquals(up(c.x, 10, 10, 400), Suppress)
            sentAndPassed(List((c.x, true), (c.x, false)))
            assert(noneSent(50))

            // The pair's scroll: ended, both ups suppressed
            reset(c.trigger, DataID.None)
            down(c.lr, 0, 0, 100)
            down(c.x, 0, 0, 150)
            Context.ForTests.setTrigger(DataID.Middle)
            notScrolling()
            assertEquals(up(c.lr, 0, 0, 200), Suppress)
            assertEquals(up(c.x, 0, 0, 250), Suppress)
            assert(noneSent(50))
        }
    }

    test("N9 a button of the pair pressed again with its up missed") {
        for (c <- cases; (b, partner) <- List((c.lr, c.x), (c.x, c.lr))) {
            // In the scroll: it ends it, both ups suppressed, the next press waits again
            reset(c.trigger, DataID.None)
            down(c.lr, 0, 0, 100)
            down(c.x, 0, 0, 150)
            scrolling()
            assertEquals(down(b, 0, 0, 300), Suppress)
            notScrolling()
            assertEquals(up(b, 0, 0, 350), Suppress)
            assertEquals(up(partner, 0, 0, 400), Suppress)
            assert(noneSent(50))
            assertEquals(down(b, 0, 0, 500), Suppress)
            assertEquals(down(partner, 0, 0, 520), Suppress)
            scrolling()

            // In the wait: the wait starts again from it (the first down not resent)
            reset(c.trigger, DataID.None)
            assertEquals(down(b, 0, 0, 100), Suppress)
            assertEquals(down(b, 0, 0, 150), Suppress)
            assert(noneSent(50))
            assertEquals(down(partner, 0, 0, 200), Suppress)
            scrolling()
        }
    }

    test("N10 a button of the pair on an excluded window passes") {
        for (c <- cases; b <- List(c.lr, c.x)) {
            reset(c.trigger, DataID.None)
            exclude()
            addExcludedPoint(100, 100)
            assertEquals(down(b, 100, 100, 100), Pass)
            assertEquals(up(b, 100, 100, 150), Pass)
            notScrolling()
            assert(noneSent(50))
            // Out of it: the trigger
            assertEquals(down(c.lr, 10, 10, 200), Suppress)
            assertEquals(down(c.x, 10, 10, 220), Suppress)
            scrolling()
        }
    }

    test("N11 Esc, Pause or the input lost while waiting cancels the wait") {
        for (c <- cases) {
            // Esc (initState): the up, whose down reached no application, suppressed alone
            reset(c.trigger, DataID.None)
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            Context.initState
            assert(!waitTimesOut())
            assert(noneSent(50))
            assertEquals(up(c.x, 10, 10, 200), Suppress)

            // Pause: the up passes (the mouse hook is removed while paused)
            reset(c.trigger, DataID.None)
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            Context.ForTests.pauseOn()
            assert(!waitTimesOut())
            assert(noneSent(50))
            assertEquals(up(c.x, 10, 10, 200), Pass)

            // The input lost: the press forgotten, its up passes
            reset(c.trigger, DataID.None)
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            Context.inputLost()
            assert(!waitTimesOut())
            assert(noneSent(50))
            assertEquals(up(c.x, 10, 10, 200), Pass)
        }
    }

    test("N12 the pair ends the keyboard trigger's scroll") {
        for (c <- cases; (first, second) <- orders(c)) {
            reset(c.trigger, DataID.VK_LMENU)
            assertEquals(keyDown(VK_LMENU, 100), Suppress)
            scrolling()
            assertEquals(down(first, 10, 10, 150), Suppress)
            assertEquals(down(second, 10, 10, 200), Suppress)
            notScrolling()
            assertEquals(up(first, 10, 10, 250), Suppress)
            assertEquals(up(second, 10, 10, 300), Suppress)
            assertEquals(keyUp(VK_LMENU, 350), Suppress)
            assert(noneSent(50))
        }
    }

    test("N13 a button of the pair released at another point with no move resends its down and up") {
        for (c <- cases; b <- List(c.lr, c.x)) {
            reset(c.trigger, DataID.None)
            assertEquals(down(b, 10, 10, 100), Suppress)
            assertEquals(up(b, 20, 20, 150), Suppress)
            sentAndPassed(List((b, true), (b, false)))
            notScrolling()
        }
    }

    test("N14 the partner exactly at pollTimeout is the pair, 1 ms later is not") {
        // The timer not ticked yet in both
        for (c <- cases; (first, second) <- orders(c)) {
            reset(c.trigger, DataID.None)
            assertEquals(down(first, 10, 10, 100), Suppress)
            assertEquals(down(second, 10, 10, 300), Suppress)
            scrolling()
            assert(noneSent(50))

            // Later: the first's wait timed out (its down resent), the second waits itself
            reset(c.trigger, DataID.None)
            assertEquals(down(first, 10, 10, 100), Suppress)
            assertEquals(down(second, 10, 10, 301), Suppress)
            notScrolling()
            sentAndPassed(List((first, true)))
            assert(waitTimesOut())
            sentAndPassed(List((second, true)))
            assertEquals(up(first, 10, 10, 700), Pass)
            assertEquals(up(second, 10, 10, 720), Pass)
            assert(noneSent(50))
        }
    }

    test("N15 the locked scroll ended by a button of the pair: its up does not end the partner's wait") {
        // Its down ended the scroll (suppressed), the partner waits: its up is suppressed as an up
        // without its down, and the wait goes on (it makes the pair again)
        for (c <- cases; (b, partner) <- List((c.x, c.lr), (c.lr, c.x))) {
            reset(c.trigger, DataID.None)
            down(c.lr, 0, 0, 100)
            down(c.x, 0, 0, 150)
            up(c.lr, 0, 0, 200)
            up(c.x, 0, 0, 250)
            scrolling()
            assertEquals(down(b, 0, 0, 1000), Suppress)
            notScrolling()
            assertEquals(down(partner, 0, 0, 1050), Suppress)
            assertEquals(up(b, 0, 0, 1100), Suppress)
            assert(noneSent(50))
            assertEquals(down(b, 0, 0, 1150), Suppress)
            scrolling()
        }
    }

    test("N16 the pair whose scroll cannot start resends both downs, their ups pass") {
        // RawInput refused: as the LR trigger, both clicks reach the application in their order
        for (c <- cases; (first, second) <- orders(c)) {
            reset(c.trigger, DataID.None)
            rawInputFails = true
            try {
                assertEquals(down(first, 10, 10, 100), Suppress)
                assertEquals(down(second, 10, 10, 120), Suppress)
                notScrolling()
                sentAndPassed(List((first, true), (second, true)))
                assertEquals(up(second, 10, 10, 200), Pass)
                assertEquals(up(first, 10, 10, 220), Pass)
                notScrolling()
                assert(noneSent(50))
            }
            finally {
                rawInputFails = false
            }
            // RawInput registered again: the pair starts the scroll
            assertEquals(down(first, 10, 10, 300), Suppress)
            assertEquals(down(second, 10, 10, 320), Suppress)
            scrolling()
        }
    }

    test("R-1 the X button remapped: its resent down and up are of the target") {
        for (c <- cases) {
            reset(c.trigger, DataID.None)
            setRemap(true, indexOf(c.x) -> Target.Button(2))
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            assert(waitTimesOut())
            sentAndPassed(List((Middle, true)))
            assertEquals(up(c.x, 10, 10, 400), Suppress)
            sentAndPassed(List((Middle, false)))
            assert(noneSent(50))

            // Its click
            assertEquals(down(c.x, 10, 10, 500), Suppress)
            assertEquals(up(c.x, 10, 10, 550), Suppress)
            sentAndPassed(List((Middle, true), (Middle, false)))
        }
    }

    test("R-2 the X button Disabled sends nothing") {
        for (c <- cases) {
            reset(c.trigger, DataID.None)
            setRemap(true, indexOf(c.x) -> Target.Disabled)
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            assert(waitTimesOut())
            assert(noneSent(50))
            assertEquals(up(c.x, 10, 10, 400), Suppress)
            assert(noneSent(50))
            assertEquals(down(c.x, 10, 10, 500), Suppress)
            assertEquals(up(c.x, 10, 10, 550), Suppress)
            assert(noneSent(50))
        }
    }

    test("R-3 the remap is checked against the new triggers as against the LR trigger") {
        // Their X button is not consumed by the trigger (resent after the wait), as the other button
        // of the LR trigger
        val targetsList = List(
            mkTargets(),
            mkTargets(0 -> Target.Disabled),
            mkTargets(1 -> Target.Disabled),
            mkTargets(3 -> Target.Disabled),
            mkTargets(4 -> Target.Disabled),
            mkTargets(0 -> Target.Disabled, 3 -> Target.Button(0)),
            mkTargets(1 -> Target.Disabled, 3 -> Target.Button(1)),
            mkTargets(0 -> Target.Disabled, 4 -> Target.Button(0)),
            mkTargets(1 -> Target.Disabled, 4 -> Target.Button(1)),
            mkTargets(0 -> Target.Disabled, 2 -> Target.Button(0)))
        for (t <- List(LX1Trigger, LX2Trigger, RX1Trigger, RX2Trigger); targets <- targetsList)
            assertEquals(Remap.validateForTrigger(t, targets), Remap.validateForTrigger(LRTrigger, targets))
    }

    test("R-4 the X button Disabled still makes the pair") {
        for (c <- cases) {
            reset(c.trigger, DataID.None)
            setRemap(true, indexOf(c.x) -> Target.Disabled)
            assertEquals(down(c.lr, 10, 10, 100), Suppress)
            assertEquals(down(c.x, 10, 10, 120), Suppress)
            scrolling()
        }
    }

    test("R-5 the remap turned off before the physical up releases the target once") {
        for (c <- cases) {
            reset(c.trigger, DataID.None)
            setRemap(true, indexOf(c.x) -> Target.Button(2))
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            assert(waitTimesOut())
            sentAndPassed(List((Middle, true)))
            // Released at the change, the physical up sends nothing
            setRemap(false)
            sentAndPassed(List((Middle, false)))
            assertEquals(up(c.x, 10, 10, 400), Suppress)
            assert(noneSent(50))
        }
    }

    test("R-6 the resent down still queued when the input is lost is released after it") {
        for (c <- cases) {
            reset(c.trigger, DataID.None)
            setRemap(true, indexOf(c.x) -> Target.Button(2))
            holdSender()
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            assert(waitTimesOut())
            Context.inputLost()
            releaseSender()
            sentAndPassed(List((Middle, true), (Middle, false)))
            assert(noneSent(50))
        }
    }

    test("R-7 Pause releases the target of the resent down") {
        for (c <- cases) {
            reset(c.trigger, DataID.None)
            setRemap(true, indexOf(c.x) -> Target.Button(2))
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            assert(waitTimesOut())
            sentAndPassed(List((Middle, true)))
            setPaused(true)
            assertEquals(sentButtons(1), List((Middle, false)))
            assert(noneSent(50))
        }
    }

    test("R-8 Esc releases the target, the physical up sends nothing") {
        // As for the LR trigger: initState releases the buttons held as remapped (Windows.
        // resetRemapState), and the physical up is dropped as an up whose down did not reach the
        // application
        // (the left button swapped with the middle one for the LR trigger: a Left button kept)
        val lr = (DataID.LR, Left, List(0 -> Target.Button(2), 2 -> Target.Button(0)))
        for ((trigger, b, targets) <- lr :: cases.map(c => (c.trigger, c.x, List(indexOf(c.x) -> Target.Button(2))))) {
            reset(trigger, DataID.None)
            setRemap(true, targets*)
            assertEquals(down(b, 10, 10, 100), Suppress)
            assert(waitTimesOut())
            sentAndPassed(List((Middle, true)))
            Context.initState
            sentAndPassed(List((Middle, false)))
            assertEquals(up(b, 10, 10, 400), Suppress)
            assert(noneSent(50), trigger)
        }
    }

    test("R-9a a trigger change with no conflict: the target released at the physical up") {
        for (c <- cases) {
            reset(c.trigger, DataID.None)
            setRemap(true, indexOf(c.x) -> Target.Button(2))
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            assert(waitTimesOut())
            sentAndPassed(List((Middle, true)))
            Context.ForTests.setTrigger(DataID.LR)
            assert(noneSent(50))
            assertEquals(up(c.x, 10, 10, 400), Suppress)
            sentAndPassed(List((Middle, false)))
            assert(noneSent(50))
        }
    }

    test("R-9b a trigger change to a conflict: the target released at the change") {
        // The X button gives the only left or right button (the other one Disabled): the single
        // trigger of the X button consumes it, the remap is suspended
        for (c <- cases) {
            reset(c.trigger, DataID.None)
            setRemap(true, indexOf(c.x) -> Target.Button(indexOf(c.other)), indexOf(c.other) -> Target.Disabled)
            assertEquals(down(c.x, 10, 10, 100), Suppress)
            assert(waitTimesOut())
            sentAndPassed(List((c.other, true)))
            Context.ForTests.setTrigger(if (c.x == X1) DataID.X1 else DataID.X2)
            sentAndPassed(List((c.other, false)))
            assertEquals(up(c.x, 10, 10, 400), Suppress)
            assert(noneSent(50))
        }
    }

    test("S-2 the new triggers are listed last, after X2Drag, named as the LR trigger") {
        val items = Context.ForTests.triggerItems
        val values = items.map(_._1)
        val i = values.indexOf(DataID.X2Drag)
        assertEquals(values.length, i + 5)
        assertEquals(values.slice(i + 1, i + 5), Seq(DataID.LX1, DataID.LX2, DataID.RX1, DataID.RX2))
        val texts = items.map(_._2).slice(i + 1, i + 5)
        assertEquals(texts, Seq("LX1 (Left <<-->> X1)", "LX2 (Left <<-->> X2)",
                                "RX1 (Right <<-->> X1)", "RX2 (Right <<-->> X2)"))
        assertEquals(texts.map(Locale.convLang(DataID.Japanese, _)),
                     Seq("LX1 (左 <<-->> X1)", "LX2 (左 <<-->> X2)", "RX1 (右 <<-->> X1)", "RX2 (右 <<-->> X2)"))
        assertEquals(Locale.convLang(DataID.Japanese, "How long the two-button triggers wait for the other button"),
                     "同時押しのトリガーで、もう一方のボタンを待つ時間です")
    }
}
