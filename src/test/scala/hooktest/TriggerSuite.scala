package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// Which buttons each mouse trigger takes and how (the handlers of each button, EventHandler), and
// the names of the triggers (Mouse.getTrigger): what they do now, for all the triggers and buttons,
// so that the handlers can be rewritten without changing it. As W10Wheel.NET's TriggerTests.

import Harness._
import Harness.Button._
import Harness.Decision._

class TriggerSuite extends munit.FunSuite {
    // What a short click of a button (down and up at one point, no move) does under a trigger, told
    // apart by the decisions, the scroll state after the down and after the up, and what is sent
    private enum Kind {
        // The wait of a double trigger: nothing at the down, the click resent at the up
        case Waits
        // Not taken: the down and the up pass
        case Passes
        // A single trigger: scroll mode from the down, locked by the quick up
        case Scrolls
        // A drag trigger: scroll mode from the down, ended by the up with no drag, the click resent
        case Drags
    }
    import Kind._

    private val buttons = List(Left, Right, Middle, X1, X2)

    // The kinds of the buttons (left, right, middle, X1, X2) of each trigger
    private val triggerTable = List(
        DataID.LR -> List(Waits, Waits, Passes, Passes, Passes),
        DataID.Left -> List(Waits, Passes, Passes, Passes, Passes),
        DataID.Right -> List(Passes, Waits, Passes, Passes, Passes),
        DataID.LX1 -> List(Waits, Passes, Passes, Waits, Passes),
        DataID.LX2 -> List(Waits, Passes, Passes, Passes, Waits),
        DataID.RX1 -> List(Passes, Waits, Passes, Waits, Passes),
        DataID.RX2 -> List(Passes, Waits, Passes, Passes, Waits),
        DataID.Middle -> List(Passes, Passes, Scrolls, Passes, Passes),
        DataID.X1 -> List(Passes, Passes, Passes, Scrolls, Passes),
        DataID.X2 -> List(Passes, Passes, Passes, Passes, Scrolls),
        DataID.LeftDrag -> List(Drags, Passes, Passes, Passes, Passes),
        DataID.RightDrag -> List(Passes, Drags, Passes, Passes, Passes),
        DataID.MiddleDrag -> List(Passes, Passes, Drags, Passes, Passes),
        DataID.X1Drag -> List(Passes, Passes, Passes, Drags, Passes),
        DataID.X2Drag -> List(Passes, Passes, Passes, Passes, Drags),
        DataID.None -> List(Passes, Passes, Passes, Passes, Passes))

    // (down, scrolling after it, up, scrolling after it, the buttons sent)
    private type Observed = (Decision, Boolean, Decision, Boolean, List[(Button, Boolean)])

    private def expected(kind: Kind, b: Button): Observed = {
        val click = List((b, true), (b, false))
        kind match {
            case Waits => (Suppress, false, Suppress, false, click)
            case Passes => (Pass, false, Pass, false, Nil)
            case Scrolls => (Suppress, true, Suppress, true, Nil)
            case Drags => (Suppress, true, Suppress, false, click)
        }
    }

    private def observe(trigger: String, b: Button, sentCount: Int): Observed = {
        reset(trigger, DataID.None)
        val d = down(b, 10, 10, 100)
        val scrollingAfterDown = isScrolling
        val u = up(b, 10, 10, 150)
        val scrollingAfterUp = isScrolling
        // A click sent is waited for; nothing sent is looked for a while
        val sent = if (sentCount > 0) takeSent(sentCount, 1000) else takeSent(Int.MaxValue, 50)
        (d, scrollingAfterDown, u, scrollingAfterUp, sent.flatMap(buttonOfInput))
    }

    test("a click of each button does under each trigger what its handlers do") {
        for ((trigger, kinds) <- triggerTable; (b, kind) <- buttons.zip(kinds)) {
            val exp = expected(kind, b)
            assertEquals(observe(trigger, b, exp._5.length), exp, s"$trigger, $b")
        }
    }

    // What pressing the two buttons of a double trigger in an order does: (first down, second
    // down, scrolling after them)
    private enum PairResult {
        // The pair: both suppressed, scroll mode
        case Pair
        // The first is not the trigger's own button (Left, Right triggers): it passes, the second
        // waits
        case FirstPasses
    }
    import PairResult._

    private def pairExpected(r: PairResult): (Decision, Decision, Boolean) = r match {
        case Pair => (Suppress, Suppress, true)
        case FirstPasses => (Pass, Suppress, false)
    }

    test("the double triggers take their two buttons pressed in either order as they do now") {
        val table = List(
            (DataID.LR, Left, Right, Pair),
            (DataID.LR, Right, Left, Pair),
            (DataID.Left, Left, Right, Pair),
            (DataID.Left, Right, Left, FirstPasses),
            (DataID.Right, Right, Left, Pair),
            (DataID.Right, Left, Right, FirstPasses),
            (DataID.LX1, Left, X1, Pair),
            (DataID.LX1, X1, Left, Pair),
            (DataID.LX2, Left, X2, Pair),
            (DataID.LX2, X2, Left, Pair),
            (DataID.RX1, Right, X1, Pair),
            (DataID.RX1, X1, Right, Pair),
            (DataID.RX2, Right, X2, Pair),
            (DataID.RX2, X2, Right, Pair))
        for ((trigger, first, second, result) <- table) {
            reset(trigger, DataID.None)
            val d1 = down(first, 10, 10, 100)
            val d2 = down(second, 10, 10, 150)
            assertEquals((d1, d2, isScrolling), pairExpected(result), s"$trigger, $first then $second")
        }
    }

    test("every trigger is read by its short and its stored name, and nothing else") {
        for (t <- Trigger.values) {
            val name = t.toString
            assertEquals(Mouse.getTrigger(name), t)
            assert(name.endsWith("Trigger"), name)
            assertEquals(Mouse.getTrigger(name.stripSuffix("Trigger")), t)
        }
        for (s <- List("", "Trigger", "lr", "LRtrigger", "lrTrigger", "Foo"))
            intercept[IllegalArgumentException](Mouse.getTrigger(s))
    }
}
