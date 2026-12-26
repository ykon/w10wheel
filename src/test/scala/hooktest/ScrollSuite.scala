package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The deltas sent for the moves (Windows.sendVWheel, sendHWheel): the scroll speeds. As
// W10Wheel.NET's ScrollTests.

import java.io.File
import java.nio.file.{ Files, Path }

import com.sun.jna.platform.win32.WinUser.INPUT

import win32ex.User32Ex._

import Harness._
import Harness.Button._

class ScrollSuite extends munit.FunSuite {
    private def deltasOf(flag: Int, inputs: List[INPUT]): List[Int] =
        inputs.filter(i => (i.input.mi.dwFlags.intValue & flag) != 0).map(_.input.mi.mouseData.intValue)

    // A scroll of the middle trigger with these moves (right and down are positive): the deltas sent
    // of the vertical and of the horizontal wheel
    private def scroll(moves: (Int, Int)*): (List[Int], List[Int]) = {
        takeAllSent()
        down(Middle, 100, 100, 100)
        assert(isScrolling)
        moves.foreach(rawMove(_, _))
        up(Middle, 100, 100, 1000)
        assert(!isScrolling)
        val sent = takeAllSent()
        (deltasOf(MOUSEEVENTF_WHEEL, sent), deltasOf(MOUSEEVENTF_HWHEEL, sent))
    }

    // Down is negative (as a wheel turned toward the user), right is positive
    private def scrollDown(moves: Seq[Int]): List[Int] = scroll(moves.map(d => (0, d))*)._1.map(-_)
    private def scrollRight(moves: Seq[Int]): List[Int] = scroll(moves.map(d => (d, 0))*)._2
    private val ways: Seq[Seq[Int] => List[Int]] = Seq(scrollDown, scrollRight)

    private def start(): Unit = {
        reset(DataID.Middle, DataID.None)
        Context.ForTests.setNumber(DataID.horizontalThreshold, 0)
    }

    private def setSpeeds(vertical: Int, horizontal: Int): Unit = {
        Context.ForTests.setNumber(DataID.verticalScrollSpeed, vertical)
        Context.ForTests.setNumber(DataID.horizontalScrollSpeed, horizontal)
    }

    private def setAccel(b: Boolean): Unit = Context.ForTests.setBoolean(DataID.accelTable, b)

    test("at a speed of 100 the deltas are those of the accel table, or of the moves") {
        start()
        val moves = List(1, 2, 2, 3, 5, 7, 10, 50, -2, -7)
        // M5: whole numbers, what is over is dropped
        val accelerated = List(1, 2, 2, 5, 10, 16, 27, 204, -2, -16)
        for (way <- ways) assertEquals(way(moves), accelerated)
        setAccel(false)
        for (way <- ways) assertEquals(way(moves), moves)
    }

    test("a slow scroll at a low speed sends what its moves add up to") {
        start()
        setSpeeds(50, 10)
        assertEquals(scrollDown(Seq.fill(6)(1)), List(1, 1, 1))
        assertEquals(scrollRight(Seq.fill(20)(1)), List(1, 1))
    }

    test("at any speed the deltas add up to the moves by it, also turning back") {
        start()
        setAccel(false)
        val random = new scala.util.Random(1)
        for (speed <- 75 +: (10 to 300 by 10)) {
            setSpeeds(speed, speed)
            val moves = Seq.fill(200)(random.between(-6, 9))
            val expected = moves.sum * speed
            for (way <- ways) {
                val sent = way(moves).sum
                assert(Math.abs(sent * 100 - expected) < 100, s"$speed: $sent for $expected")
            }
        }
    }

    test("a higher speed sends more") {
        start()
        // 2.6 by the accel table, sent as 2: a speed of 90 must not send more than 100 does
        val totals = (10 to 300 by 10).map { speed =>
            setSpeeds(speed, 100)
            scrollDown(Seq.fill(50)(2)).sum
        }
        assertEquals(totals(9), 100)
        assertEquals(totals(8), 90)
        assert(totals.zip(totals.tail).forall(_ < _), totals)
    }

    test("each speed is of its own direction, that of the scroll when they are swapped") {
        start()
        setAccel(false)
        setSpeeds(50, 200)
        // The half left of the vertical scroll is not kept for the next one
        for (_ <- 1 to 2)
            assertEquals(scroll((1, 1), (1, 1), (1, 1)), (List(-1), List(2, 2, 2)))
        Context.ForTests.setBoolean(DataID.swapScroll, true)
        // Moves down: to the right
        assertEquals(scroll((0, 10)), (Nil, List(20)))
        assertEquals(scroll((10, 0)), (List(-5), Nil))
    }

    test("the speeds are not used in Real Wheel Mode") {
        def sentAt(speed: Int) = {
            start()
            Context.ForTests.setBoolean(DataID.realWheelMode, true)
            setSpeeds(speed, speed)
            scroll(Seq.fill(20)((13, 13))*)
        }
        val usual = sentAt(100)
        assert(usual._1.nonEmpty && usual._2.nonEmpty)
        for (speed <- Seq(10, 300)) assertEquals(sentAt(speed), usual)
    }

    test("the thresholds are of the moves, whatever the speeds") {
        for (speed <- Seq(10, 300)) {
            start()
            setAccel(false)
            Context.ForTests.setNumber(DataID.verticalThreshold, 20)
            Context.ForTests.setNumber(DataID.horizontalThreshold, 30)
            setSpeeds(speed, speed)
            assertEquals(scroll((30, 20)), (Nil, Nil))
            assertEquals(scroll((31, 21)), (List(-(21 * speed / 100)), List(31 * speed / 100)))
        }
    }

    test("the direction chosen by VH Adjuster is that of the moves, whatever the speeds") {
        start()
        setAccel(false)
        Context.ForTests.setBoolean(DataID.vhAdjusterMode, true)
        setSpeeds(10, 300)
        assertEquals(scroll((10, 20)), (List(-2), Nil))
    }

    private val LARGEST = 32767

    test("no delta more than a wheel message holds, and the rest of it is not sent later") {
        start()
        for (d <- Seq(1, -1)) {
            // M5: 12000, 36000 at 300
            setSpeeds(100, 100)
            assertEquals(scrollDown(Seq(d * 2500)), List(d * 12000))
            setSpeeds(300, 300)
            for (way <- ways) assertEquals(way(Seq(d * 2500, d)), List(d * LARGEST, d * 3))
            // At 100 too, and the largest move of all
            setSpeeds(100, 100)
            for (way <- ways) assertEquals(way(Seq(d * 10000, d * Int.MaxValue)), List(d * LARGEST, d * LARGEST))
        }
    }

    test("a custom table with large multipliers keeps the direction") {
        start()
        Context.ForTests.setCustomTable(Array(1, 5), Array(100.0, 1e12))
        Context.ForTests.setBoolean(DataID.customAccelTable, true)
        setSpeeds(300, 300)
        for (d <- Seq(1, -1); way <- ways)
            assertEquals(way(Seq(d, d * 5)), List(d * 300, d * LARGEST))
    }

    // The settings: the Default properties of the folder of the tests emptied (see StoreSuite)

    private def propertiesPath: Path = Properties.getPath(Properties.DEFAULT_DEF)

    private def loadEmpty(): Unit = {
        reset(DataID.Middle, DataID.None)
        Option(new File(Properties.USER_DIR).listFiles()).getOrElse(Array.empty[File]).foreach { f =>
            f.setWritable(true)
            f.delete()
        }
        Context.setSelectedProperties(Properties.DEFAULT_DEF)
        Context.loadProperties
    }

    private def reloadLines(lines: String*): Unit = {
        Files.writeString(propertiesPath, lines.mkString("", "\r\n", "\r\n"))
        assert(Context.ForTests.reloadProperties())
    }

    private def fileText: String = Files.readString(propertiesPath)

    private def speeds = (Context.getVerticalScrollSpeed, Context.getHorizontalScrollSpeed)

    test("the speeds are loaded, an invalid one is its default, and Reset sets them back") {
        loadEmpty()
        for (id <- Seq(DataID.verticalScrollSpeed, DataID.horizontalScrollSpeed))
            assertEquals(Context.ForTests.defaultSetting(id), Some("100"))
        assertEquals(speeds, (100, 100))

        // Not only the tens of the slider
        for ((v, h) <- Seq((10, 300), (300, 10), (75, 123))) {
            reloadLines(s"verticalScrollSpeed=$v", s"horizontalScrollSpeed=$h")
            assertEquals(speeds, (v, h))
        }
        for (s <- Seq("9", "301", "fast", "-50")) {
            reloadLines(s"verticalScrollSpeed=$s", "horizontalScrollSpeed=50")
            assertEquals(speeds, (100, 50))
        }

        // Stored as set, read back
        setSpeeds(40, 250)
        Context.storeProperties
        assert(fileText.contains("verticalScrollSpeed=40"), fileText)
        assert(fileText.contains("horizontalScrollSpeed=250"), fileText)
        assert(Context.ForTests.reloadProperties())
        assertEquals(speeds, (40, 250))

        Context.ForTests.resetToDefaults()
        assertEquals(speeds, (100, 100))
    }
}
