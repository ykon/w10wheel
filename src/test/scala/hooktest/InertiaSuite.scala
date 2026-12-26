package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The inertial scroll (Inertia): the harness has its clock and its timer (Host.milliseconds,
// tickCount, startGlideTimer), so a flick is moves made a given time apart. As W10Wheel.NET's
// InertiaTests.

import java.io.File
import java.nio.file.Files

import com.sun.jna.platform.win32.WinUser.INPUT

import win32ex.User32Ex._

import Harness._
import Harness.Button._
import Harness.Decision._

class InertiaSuite extends munit.FunSuite {
    private val REPORT_MS = 8.0
    private val TICK_MS = 16.0

    // The middle trigger pressed with inertia
    private def press(time: Int): Unit = {
        down(Middle, 100, 100, time)
        assert(isScrolling)
    }

    private def resetOn(): Unit = {
        reset(DataID.Middle, DataID.None)
        Context.ForTests.setBoolean(DataID.inertialScroll, true)
    }

    // A scroll of the middle trigger with inertia, its button held; the times of the messages in
    // steps (ms) from before it
    private def start(step: Double = 1.0): Unit = {
        resetOn()
        setTickStep(step)
        press(clockTime)
    }

    // Moves a report apart, as RawInput gives them
    private def roll(count: Int, dx: Int, dy: Int): Unit =
        for (_ <- 1 to count) {
            advanceTime(REPORT_MS)
            rawMoveAt(clockTime, dx, dy)
        }

    private def flick(): Unit = roll(15, 0, 30)

    // The wheel deltas of the vertical or the horizontal wheel
    private def deltasOf(flag: Int, inputs: List[INPUT]): List[Int] =
        inputs.filter(i => (i.input.mi.dwFlags.intValue & flag) != 0).map(_.input.mi.mouseData.intValue)

    // Those of the vertical wheel sent since the last call
    private def takeV(): List[Int] = deltasOf(MOUSEEVENTF_WHEEL, takeAllSent())

    private def ticks(count: Int): Unit =
        for (_ <- 1 to count) {
            advanceTime(TICK_MS)
            glideTicks()
        }

    // The timer ticks until it is stopped (at most count times): the deltas of a wheel sent then
    private def coastOf(flag: Int, count: Int): List[Int] = {
        takeAllSent()
        var n = 0
        while (n < count && glideTimerRunning) {
            ticks(1)
            n += 1
        }
        deltasOf(flag, takeAllSent())
    }

    private def coast(count: Int): List[Int] = coastOf(MOUSEEVENTF_WHEEL, count)
    private def coastH(count: Int): List[Int] = coastOf(MOUSEEVENTF_HWHEEL, count)

    // How far it goes on until it ends
    private def way(): Int = coast(1000).map(_.abs).sum

    test("after a flick the scroll goes on, slower and slower, then ends") {
        start()
        flick()
        val sent = takeV()
        assertEquals(sent.length, 15)

        val glided = coast(1000)
        assert(!glideTimerRunning)
        assert(glided.nonEmpty)
        // The same way as the moves, the last smaller than the first
        assert(glided.forall(_.sign == sent.head.sign), glided)
        assert(glided.last.abs < glided.head.abs, glided)
        // Scroll mode goes on: the button is held
        assert(isScrolling)
    }

    test("a slow scroll does not go on") {
        start()
        roll(30, 0, 3)
        assert(!glideTimerRunning)
        assertEquals(coast(100), Nil)
    }

    test("a ball slowed down before it stops does not go on") {
        start()
        flick()
        roll(30, 0, 2)
        assertEquals(coast(100), Nil)
        assert(!glideTimerRunning)
    }

    test("off, nothing goes on") {
        reset(DataID.Middle, DataID.None)
        press(100)
        flick()
        assert(!glideTimerRunning)
    }

    test("not in Real Wheel Mode") {
        resetOn()
        Context.ForTests.setBoolean(DataID.realWheelMode, true)
        press(100)
        flick()
        assert(!glideTimerRunning)
    }

    // The timer cannot be started (SetTimer): this scroll goes without inertia, the next with it
    test("without the timer the scroll ends with the ball") {
        start()
        setGlideTimerFails(true)
        flick()
        assertEquals(takeV().length, 15)
        advanceTime(60)
        setGlideTimerFails(false)
        flick()
        assertEquals(takeV().length, 15)
        assert(!glideTimerRunning)
        assert(isScrolling)

        start()
        flick()
        assert(coast(6).nonEmpty)
    }

    test("a stronger setting goes on longer") {
        // Each step goes at least a tenth farther than the one before
        val totals = (1 to 10).map { strength =>
            start()
            Inertia.setStrength(strength)
            flick()
            way()
        }
        assert(totals.zip(totals.tail).forall((shorter, longer) => longer > shorter * 1.1), totals)
    }

    test("it goes on at the speed of its direction, not taken twice") {
        def total(coastOf: Int => List[Int], dx: Int, dy: Int, strength: Int, vertical: Int, horizontal: Int): Int = {
            resetOn()
            // Read when scroll mode starts
            Context.ForTests.setNumber(DataID.horizontalThreshold, 0)
            Context.ForTests.setNumber(DataID.verticalScrollSpeed, vertical)
            Context.ForTests.setNumber(DataID.horizontalScrollSpeed, horizontal)
            Context.ForTests.setBoolean(DataID.accelTable, false)
            Inertia.setStrength(strength)
            press(clockTime)
            roll(3, dx, dy)
            coastOf(1000).map(_.abs).sum
        }
        // A little less than the proportion at a low speed: it ends at the same speed. None at all if
        // it starts below that.
        for ((strength, ways) <- Seq(1 -> Seq(0, 11, 27, 88), 5 -> Seq(2, 48, 106, 335));
             (speed, way) <- Seq(10, 50, 100, 300).zip(ways)) {
            val clue = s"strength $strength, speed $speed"
            assertEqualsDouble(total(coast, 0, 20, strength, speed, 100), way, 1, clue)
            assertEqualsDouble(total(coastH, 20, 0, strength, 100, speed), way, 1, clue)
            assert(!glideTimerRunning, clue)
        }
    }

    test("it goes on the way of the moves reversed, and a move back stops it still") {
        for ((id, coastOf, dx, dy, way) <- Seq[(String, Int => List[Int], Int, Int, Int)](
                 (DataID.reverseScroll, coast, 0, 30, 1), (DataID.reverseHorizontalScroll, coastH, 30, 0, -1))) {
            resetOn()
            Context.ForTests.setNumber(DataID.horizontalThreshold, 0)
            Context.ForTests.setBoolean(id, true)
            press(clockTime)
            roll(15, dx, dy)
            assertEquals(coastOf(6).map(_.sign).distinct, List(way), id)
            roll(1, -dx / 10, -dy / 10)
            assertEquals(coastOf(100), Nil, id)
        }
    }

    test("the release of the trigger ends it") {
        start()
        flick()
        assert(coast(6).nonEmpty)
        assertEquals(up(Middle, 100, 100, 1000), Suppress)
        assert(!isScrolling)
        assert(!glideTimerRunning)
        assertEquals(coast(100), Nil)
    }

    test("a click stops it and passes as always") {
        start()
        flick()
        assert(coast(6).nonEmpty)

        // Not the trigger's button, the trigger held: the click is the application's
        assertEquals(down(Left, 100, 100, 500), Pass)
        assertEquals(up(Left, 100, 100, 550), Pass)
        assert(!glideTimerRunning)
        assert(isScrolling)
        assertEquals(coast(100), Nil)
    }

    test("a click in the released scroll mode ends it and is suppressed") {
        start()
        // Released at once: scroll mode locked
        assertEquals(up(Middle, 100, 100, 150), Suppress)
        flick()
        assert(coast(6).nonEmpty)

        assertEquals(down(Left, 100, 100, 500), Suppress)
        assertEquals(up(Left, 100, 100, 550), Suppress)
        assert(!isScrolling)
        assert(!glideTimerRunning)
    }

    test("a move back stops it") {
        start()
        flick()
        assert(coast(6).nonEmpty)
        roll(1, 0, -3)
        assertEquals(coast(100), Nil)
        assert(!glideTimerRunning)
    }

    test("a slow move the same way leaves it going on") {
        start()
        flick()
        assert(coast(6).nonEmpty)
        roll(1, 0, 1)
        assert(coast(5).nonEmpty)
    }

    test("Pause and the reset of the state end it") {
        for (stop <- Seq(() => setPaused(true), () => Context.initState)) {
            start()
            flick()
            assert(coast(6).nonEmpty)
            stop()
            assert(!glideTimerRunning)
            assertEquals(coast(100), Nil)
        }
    }

    test("a horizontal flick goes on horizontally") {
        start()
        roll(15, 100, 0)
        takeAllSent()
        ticks(5)
        val sent = takeAllSent()
        assert(deltasOf(MOUSEEVENTF_HWHEEL, sent).nonEmpty)
        assertEquals(deltasOf(MOUSEEVENTF_WHEEL, sent), Nil)
    }

    // The thresholds decide what is scrolled, not what the ball does (here the horizontal one, 75)

    test("a move back below the threshold stops it") {
        start()
        roll(15, 100, 0)
        assert(coastH(6).nonEmpty)
        roll(5, -20, 0)
        assertEquals(coastH(100), Nil)
        assert(!glideTimerRunning)
    }

    test("a ball moved back below the threshold before it stops does not go on") {
        start()
        roll(15, 100, 0)
        roll(1, -20, 0)
        assertEquals(coastH(100), Nil)
    }

    test("a ball slowed down below the threshold does not go on") {
        start()
        roll(15, 100, 0)
        roll(30, 2, 0)
        assertEquals(coastH(100), Nil)
    }

    // VH Adjuster scrolls one way at a time: what was flicked the other way ends with the switch

    private def startVha(): Unit = {
        resetOn()
        Context.ForTests.setBoolean(DataID.vhAdjusterMode, true)
        press(100)
    }

    test("a flick before the switch of VH Adjuster does not go on") {
        startVha()
        flick()
        roll(3, 60, 0)
        assertEquals(coast(100), Nil)
    }

    test("the switch of VH Adjuster ends the scroll going on") {
        startVha()
        flick()
        assert(coast(6).nonEmpty)
        roll(1, 60, 0)
        assertEquals(coast(100), Nil)
    }

    test("the speed of long before is not what goes on") {
        start()
        roll(1, 100, 0)
        advanceTime(300)
        // Flicked, the horizontal moves too small to scroll: only the vertical ones were sent of late
        roll(10, 40, 20)
        assertEquals(coastH(100), Nil)
    }

    test("a flick whose last move is too small to scroll goes on") {
        start()
        // The third move makes it a flick
        roll(2, 100, 0)
        roll(1, 20, 0)
        assert(coastH(6).nonEmpty)
    }

    test("the first moves of a direction of VH Adjuster count for the flick") {
        startVha()
        roll(3, 0, 30)
        assert(coast(6).nonEmpty)
    }

    test("a flick just after the switch of VH Adjuster goes on") {
        startVha()
        flick()
        roll(3, 60, 0)
        assert(coastH(6).nonEmpty)
    }

    // Flicked again while it goes on, the last move of the flick too small to scroll

    test("a flick the other axis takes over also if it ends in small moves") {
        start()
        flick()
        assert(coast(6).nonEmpty)
        roll(2, 100, 0)
        roll(1, 20, 0)
        takeAllSent()
        ticks(5)
        val sent = takeAllSent()
        assertEquals(deltasOf(MOUSEEVENTF_WHEEL, sent), Nil)
        assert(deltasOf(MOUSEEVENTF_HWHEEL, sent).nonEmpty)
    }

    test("a flick the same way takes over also if it ends in small moves") {
        start()
        roll(15, 100, 0)
        val slowed = coastH(30).last
        roll(2, 100, 0)
        roll(1, 20, 0)
        // The one going on only gets slower: the last faster than before the flick is a new one
        val again = coastH(6).last
        assert(again.abs > slowed.abs, s"$again after $slowed")
    }

    test("a ball moved back right after a flick again stops it, before a tick too") {
        start()
        flick()
        assert(coast(6).nonEmpty)
        // No tick of the timer between the flick of the other axis and the move back
        roll(3, 100, 0)
        roll(1, -1, 0)
        takeAllSent()
        ticks(10)
        assertEquals(takeAllSent(), Nil)
    }

    // A diagonal flick: the ball about as fast both ways, the horizontal moves too small to scroll
    // (threshold 75) but one
    test("a diagonal flick goes on the way that was scrolled") {
        start()
        roll(14, 70, 55)
        roll(1, 78, 55)
        takeAllSent()
        ticks(6)
        val sent = takeAllSent()
        assert(deltasOf(MOUSEEVENTF_WHEEL, sent).nonEmpty)
        assertEquals(deltasOf(MOUSEEVENTF_HWHEEL, sent), Nil)
    }

    test("what goes on is the speed just before the ball stopped, not an older one as high") {
        def total(moves: (Int, Int)*): Int = {
            start()
            moves.foreach((count, dy) => roll(count, 0, dy))
            way()
        }
        val short = total((10, 30))
        assert(short > 0)
        // Longer at one speed: the same speeds kept
        assertEquals(total((40, 30)), short)
        // A little faster long before
        assertEquals(total((10, 33), (20, 30)), short)
    }

    // The settings: the Default properties of the folder of the tests emptied (see StoreSuite)

    private def loadEmpty(): Unit = {
        reset(DataID.Middle, DataID.None)
        Option(new File(Properties.USER_DIR).listFiles()).getOrElse(Array.empty[File]).foreach { f =>
            f.setWritable(true)
            f.delete()
        }
        Context.setSelectedProperties(Properties.DEFAULT_DEF)
        Context.loadProperties
    }

    private def propertiesPath = Properties.getPath(Properties.DEFAULT_DEF)

    private def reloadLines(lines: String*): Unit = {
        Files.writeString(propertiesPath, lines.mkString("\r\n") + "\r\n")
        assert(Context.ForTests.reloadProperties())
    }

    private def settings = (Inertia.isEnabled, Inertia.getStrength)

    test("the settings are loaded, an invalid one is its default, and Reset sets them back") {
        loadEmpty()
        assertEquals(Context.ForTests.defaultSetting(DataID.inertialScroll), Some("false"))
        assertEquals(Context.ForTests.defaultSetting(DataID.inertialScrollStrength), Some("5"))
        assertEquals(settings, (false, 5))

        for (s <- Seq(1, 10)) {
            reloadLines("inertialScroll=true", s"inertialScrollStrength=$s")
            assertEquals(settings, (true, s))
        }
        for (s <- Seq("0", "11", "Strong")) {
            reloadLines("inertialScroll=yes", s"inertialScrollStrength=$s")
            assertEquals(settings, (false, 5))
        }

        // Stored as set, read back
        Context.ForTests.setBoolean(DataID.inertialScroll, true)
        Context.ForTests.setNumber(DataID.inertialScrollStrength, 2)
        Context.storeProperties
        val text = Files.readString(propertiesPath)
        assert(text.contains("inertialScroll=true"), text)
        assert(text.contains("inertialScrollStrength=2"), text)
        assert(Context.ForTests.reloadProperties())
        assertEquals(settings, (true, 2))

        Context.ForTests.resetToDefaults()
        assertEquals(settings, (false, 5))
    }

    test("the moves of the next flick are kept when the one going on ends") {
        // Around the tick that ends it (a small strength, so that there are few)
        for (n <- 15 to 35) {
            start()
            Inertia.setStrength(2)
            flick()
            coast(n)
            // The next flick: two moves, a tick, the third move
            roll(2, 0, 30)
            ticks(1)
            roll(1, 0, 30)
            assert(coast(6).nonEmpty, s"after $n ticks")
        }
    }

    // The moves before a stop are not of the next flick
    test("moves long apart are not one flick") {
        start()
        roll(1, 100, 0)
        advanceTime(100)
        roll(3, 20, 0)
        assertEquals(coastH(100), Nil)

        start()
        roll(2, 0, 30)
        advanceTime(40)
        roll(1, 0, 1)
        assertEquals(coast(100), Nil)
    }

    test("moves handled late together are not a flick") {
        start()
        // A slow roll (5 counts each 8 ms), all of it handled at 300 ms
        advanceTime(200)
        for (i <- 1 to 25) rawMoveAt(100 + 8 * i, 0, 5)
        assertEquals(coast(100), Nil)
    }

    test("moves made before the click that stops it do not go on") {
        start()
        advanceTime(400)
        down(Left, 100, 100, 500)
        up(Left, 100, 100, 550)
        // Handled after the click, made before it
        for (i <- 1 to 15) rawMoveAt(100 + 8 * i, 0, 30)
        assertEquals(coast(100), Nil)

        // Those made after it do
        advanceTime(100)
        flick()
        assert(coast(6).nonEmpty)
    }

    test("a tick of the timer long after the last one ends it") {
        start()
        flick()
        assert(coast(6).nonEmpty)
        advanceTime(2000)
        assertEquals(coast(100), Nil)
        assert(!glideTimerRunning)
    }

    test("no wheel delta more than a wheel message holds") {
        start()
        // As with a large multiplier of the accel table
        roll(15, 0, 20000)
        val sent = coast(1000)
        assert(sent.nonEmpty)
        assert(sent.forall(_.abs <= 32767), sent)
    }

    // When the timer sees the stop of the ball and how often it ticks do not change how far it goes
    test("it goes as far whenever the timer ticks") {
        def total(wait: Double, tick: Double): Int = {
            start()
            Inertia.setStrength(2)
            flick()
            takeAllSent()
            advanceTime(wait)
            var n = 0
            while (n < 200 && glideTimerRunning) {
                glideTicks()
                advanceTime(tick)
                n += 1
            }
            takeV().map(_.abs).sum
        }
        val usual = total(40, 16)
        assert(usual > 0)
        for ((wait, tick) <- Seq((55.0, 16.0), (40.0, 10.0))) {
            val other = total(wait, tick)
            assert((usual - other).abs <= 3, s"$usual, first tick after $wait, then each $tick: $other")
        }
    }

    // How the moves were made tells their speed and what is one flick, not when they are handled

    test("moves handled a little late together are not a flick") {
        start()
        // 5 counts each 8 ms (625 a second), the first five handled together as the fifth is made
        advanceTime(40)
        for (i <- 1 to 5) rawMoveAt(100 + 8 * i, 0, 5)
        for (i <- 6 to 12) {
            advanceTime(REPORT_MS)
            rawMoveAt(100 + 8 * i, 0, 5)
        }
        assertEquals(coast(100), Nil)

        // The last 48 ms after the others, handled with them
        start()
        advanceTime(64)
        rawMoveAt(108, 0, 30)
        rawMoveAt(116, 0, 30)
        rawMoveAt(164, 0, 1)
        assertEquals(coast(100), Nil)
    }

    test("a small move the same way just before the timer sees the stop leaves it going on") {
        start()
        flick()
        takeAllSent()
        // 44 ms after the flick, the timer not come yet
        advanceTime(36)
        roll(1, 0, 1)
        assert(coast(6).nonEmpty)
    }

    test("a timer long late to see the stop does not start it") {
        start()
        flick()
        advanceTime(2000)
        assertEquals(coast(100), Nil)
        assert(!glideTimerRunning)
    }

    test("the time of the messages wrapping around changes nothing") {
        def glided(startAt: Double): List[Int] = {
            resetOn()
            advanceTime(startAt - 100.0)
            press(clockTime)
            flick()
            coast(1000)
        }
        val usual = glided(100.0)
        assert(usual.nonEmpty)
        // Back to 0, and from the largest Int to the smallest, in the middle of the flick
        for (wrap <- Seq(4294967296.0, 2147483648.0))
            assertEquals(glided(wrap - 60.0), usual)
    }

    test("the steps of the time of the messages do not change how far it goes") {
        def total(step: Double, phase: Int): Int = {
            start()
            setTickStep(step)
            // Past the step of the scroll start, then by 1 ms to each place in a step
            advanceTime(16 + phase)
            roll(15, 0, 20)
            way()
        }
        val exact = total(1.0, 0)
        assert(exact > 0)
        assertEquals((0 to 15).map(total(15.625, _)), Seq.fill(16)(exact))
    }

    private def assertAbout(onTime: Int, totals: Seq[Int], what: => Any): Unit = {
        assert(onTime > 0, what)
        assert(totals.forall(t => (t - onTime).abs <= onTime / 5), s"$what: on time $onTime, late $totals")
    }

    // The thread busy while the ball is flicked: its moves are handled together at the last of them,
    // their times in steps of about 16 ms. How far it goes, by the place of the flick in a step.
    private val PHASES = 0 to 15 by 3
    private def handledLate(count: Int, interval: Double, dy: Int, late: Int): Seq[Int] =
        PHASES.map { phase =>
            start()
            setTickStep(15.625)
            advanceTime(16 + phase)
            val times = (1 to count).map { i =>
                advanceTime(interval)
                val time = clockTime
                if (i <= count - late) rawMoveAt(time, 0, dy)
                time
            }
            times.takeRight(late).foreach(rawMoveAt(_, 0, dy))
            way()
        }

    test("a flick handled late goes on as if on time") {
        for ((count, interval, dy, late) <- Seq((3, 20.0, 40, 3), (15, 8.0, 20, 6), (12, 15.0, 40, 5)))
            assertAbout(handledLate(count, interval, dy, 0).head, handledLate(count, interval, dy, late),
                        s"$count moves $interval ms apart, $late late")
    }

    // The scroll started in the steps too: its start is not that of a step
    test("a flick handled late after a start within a step goes on as if on time") {
        def total(late: Boolean, phase: Int): Int = {
            start(15.625)
            advanceTime(16 + phase)
            val times = (1 to 3).map { _ =>
                advanceTime(20)
                if (!late) rawMoveAt(clockTime, 0, 40)
                clockTime
            }
            if (late) times.foreach(rawMoveAt(_, 0, 40))
            way()
        }
        assertAbout(total(late = false, 0), (0 to 15).map(total(late = true, _)), "from within a step")
    }

    // Each move handled 1 ms after it was made, at times in the next step: not taken for late, as it
    // did not come together with the one before
    test("a step ending before a move is handled changes nothing") {
        def total(step: Double, phase: Int): Int = {
            start(step)
            advanceTime(16 + phase)
            for (_ <- 1 to 15) {
                advanceTime(REPORT_MS - 1.0)
                val time = clockTime
                advanceTime(1)
                rawMoveAt(time, 0, 20)
            }
            way()
        }
        val exact = total(1.0, 0)
        assert(exact > 0)
        assertEquals((0 to 15).map(total(15.625, _)), Seq.fill(16)(exact))
    }

    // A scroll mode a minute long, the time of the messages slower or faster than the clock of the
    // speeds: a move on time is not taken for late
    test("the clocks going apart change nothing") {
        def total(rate: Double, phase: Int): Int = {
            start()
            setTickStep(15.625)
            setTickRate(rate)
            roll(1, 0, 1)
            advanceTime(60000 + phase)
            roll(15, 0, 20)
            way()
        }
        val usual = total(1.0, 0)
        assert(usual > 0)
        for (rate <- Seq(0.9997, 1.0003))
            assertEquals(PHASES.map(total(rate, _)), PHASES.map(_ => usual), rate)
    }

    // It goes on from the tick that sees the stop, not from the one after

    test("the tick that sees the stop sends what has gone since then") {
        start()
        flick()
        val sign = takeV().head.sign
        // Not taken for stopped yet
        advanceTime(32)
        glideTicks()
        assertEquals(takeV(), Nil)

        ticks(1)
        val sent = takeV()
        assert(sent.nonEmpty)
        assert(sent.forall(_.sign == sign), sent)
    }

    test("a move back that sees the stop before the timer lets nothing go on") {
        start()
        flick()
        val sign = takeV().head.sign
        advanceTime(44)
        roll(1, 0, -3)
        glideTicks()
        // That of the move only
        val sent = takeV()
        assert(sent.nonEmpty)
        assert(sent.forall(_.sign == -sign), sent)
        assertEquals(coast(100), Nil)
    }
}
