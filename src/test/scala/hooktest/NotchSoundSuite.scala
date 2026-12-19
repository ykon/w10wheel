package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The notch sound (NotchSound): its clicks as synthesized, and the notches of Real Wheel Mode played
// (Host.playNotches, recorded by the harness: nothing is played). As W10Wheel.NET's NotchSoundTests.

import java.io.File
import java.nio.{ ByteBuffer, ByteOrder }
import java.nio.charset.StandardCharsets
import java.nio.file.Files

import com.sun.jna.platform.win32.WinUser.INPUT

import win32ex.User32Ex._

import Harness._
import Harness.Button._
import NotchSound.Kind

class NotchSoundSuite extends munit.FunSuite {
    private val kinds = Kind.values.toSeq

    private def wheels(flag: Int, inputs: List[INPUT]): Int =
        inputs.count(i => (i.input.mi.dwFlags.intValue & flag) != 0)

    // A scroll of the middle trigger with the moves (as RawInput gives them): the vertical and the
    // horizontal wheel inputs sent
    private def scroll(moves: Seq[(Int, Int)]): (Int, Int) = {
        down(Middle, 100, 100, 100)
        assert(isScrolling)
        moves.foreach((dx, dy) => rawMove(dx, dy))
        up(Middle, 100, 100, 1000)
        assert(!isScrolling)
        val sent = takeSent(Int.MaxValue, 200)
        (wheels(MOUSEEVENTF_WHEEL, sent), wheels(MOUSEEVENTF_HWHEEL, sent))
    }

    test("each click is synthesized the same every time, its peak at the full scale") {
        for (k <- kinds) {
            val click = NotchSound.synthesize(k)
            assert(click.sameElements(NotchSound.synthesize(k)))
            assertEqualsDouble(click.map(Math.abs).max, 1.0, 1e-9)
            // No more than 20 ms (a notch of a fast move is not cut much by the next one)
            assert(click.length >= 1 && click.length <= NotchSound.SAMPLE_RATE / 50, click.length)
        }
        assert(!NotchSound.synthesize(Kind.Ratchet).sameElements(NotchSound.synthesize(Kind.Click)))
    }

    test("the clicks of the notches of a move are CLICK_INTERVAL_MS apart in one sound") {
        val click = NotchSound.synthesize(Kind.Click)
        val interval = (NotchSound.SAMPLE_RATE * NotchSound.CLICK_INTERVAL_MS / 1000.0).toInt
        val three = NotchSound.clicks(click, 3)
        assertEquals(three.length, 2 * interval + click.length)
        assert(NotchSound.clicks(click, 1).sameElements(click))
        assert(three.drop(2 * interval).sameElements(click))
    }

    test("the WAV image is 16-bit mono PCM at the amplitude of the volume") {
        val click = NotchSound.synthesize(Kind.Ratchet)
        val image = NotchSound.wavImage(click, NotchSound.amplitudeOfVolume(50))
        val buf = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN)
        def ascii(i: Int) = new String(image, i, 4, StandardCharsets.US_ASCII)
        assertEquals(ascii(0), "RIFF")
        assertEquals(buf.getInt(4), 36 + click.length * 2)
        assertEquals(ascii(8), "WAVE")
        assertEquals(buf.getShort(20), 1.toShort)
        assertEquals(buf.getShort(22), 1.toShort)
        assertEquals(buf.getInt(24), NotchSound.SAMPLE_RATE)
        assertEquals(buf.getShort(34), 16.toShort)
        assertEquals(ascii(36), "data")
        assertEquals(buf.getInt(40), click.length * 2)
        assertEquals(image.length, 44 + click.length * 2)
        // 50: a quarter of the full scale (the square of the volume)
        val peak = click.indices.map(i => Math.abs(buf.getShort(44 + i * 2).toInt)).max
        assertEquals(peak, 8192)
        assertEquals(NotchSound.amplitudeOfVolume(100), 1.0)
        assertEqualsDouble(NotchSound.amplitudeOfVolume(1), 0.0001, 1e-9)
    }

    test("the sounds are named as in the properties") {
        for (k <- kinds)
            assertEquals(NotchSound.getKindOfName(k.name), k)
        intercept[IllegalArgumentException](NotchSound.getKindOfName("Bell"))
    }

    test("in Real Wheel Mode, the notch sound plays the notches of each move of the vertical wheel") {
        reset(DataID.Middle, DataID.None)
        Context.ForTests.setBoolean(DataID.realWheelMode, true)
        Context.ForTests.setNumber(DataID.vWheelMove, 10)
        Context.ForTests.setBoolean(DataID.notchSound, true)
        // Half of a notch counted at the start: 5 + 40 makes 4 notches, 5 + 5 one, 3 none
        val (v, _) = scroll(Seq((0, 40), (0, 5), (0, 3)))
        assertEquals(v, 5)
        assertEquals(takeNotchesPlayed(), List(4, 1))
    }

    test("the notch sound plays nothing when it is disabled, out of Real Wheel Mode, or for the horizontal wheel") {
        reset(DataID.Middle, DataID.None)
        Context.ForTests.setBoolean(DataID.realWheelMode, true)
        Context.ForTests.setNumber(DataID.vWheelMove, 10)
        assertEquals(scroll(Seq((0, 40)))._1, 4)
        assertEquals(takeNotchesPlayed(), Nil)

        Context.ForTests.setBoolean(DataID.notchSound, true)
        Context.ForTests.setBoolean(DataID.realWheelMode, false)
        assertEquals(scroll(Seq((0, 40)))._1, 1)
        assertEquals(takeNotchesPlayed(), Nil)

        Context.ForTests.setBoolean(DataID.realWheelMode, true)
        Context.ForTests.setNumber(DataID.horizontalThreshold, 0)
        Context.ForTests.setNumber(DataID.hWheelMove, 10)
        assertEquals(scroll(Seq((40, 0)))._2, 4)
        assertEquals(takeNotchesPlayed(), Nil)
    }

    test("a move sends no more than 256 notches, whatever it is") {
        reset(DataID.Middle, DataID.None)
        Context.ForTests.setBoolean(DataID.realWheelMode, true)
        Context.ForTests.setNumber(DataID.horizontalThreshold, 0)
        Context.ForTests.setNumber(DataID.vWheelMove, 10)
        Context.ForTests.setNumber(DataID.hWheelMove, 10)
        // Half of a notch counted at the start: 5 + 3001 leaves 6, not the notches dropped
        assertEquals(scroll(Seq((3001, 3001))), (256, 256))
        assertEquals(scroll(Seq((3001, 3001), (3, 3))), (256, 256))
        assertEquals(scroll(Seq((3001, 3001), (4, 4))), (257, 257))
        for (d <- Seq(Int.MinValue, Int.MaxValue))
            assertEquals(scroll(Seq((d, d))), (256, 256))
    }

    // The Default properties loaded from the folder of the tests emptied (see StoreSuite): the
    // default values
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

    // Their file written with these lines, then reloaded (the settings before are not reset)
    private def reloadLines(lines: Seq[String]): Unit = {
        Files.writeString(propertiesPath, lines.mkString("\r\n") + "\r\n")
        assert(Context.ForTests.reloadProperties())
    }

    private def settings = (NotchSound.isEnabled, NotchSound.getKind, NotchSound.getVolume)

    private val NOT_DEFAULTS = Seq("notchSound=true", "notchSoundType=Plastic", "notchSoundVolume=80")

    test("the notch sound settings are loaded, an invalid one is its default, and Reset sets them back") {
        loadEmpty()
        // The defaults kept at the start (Harness), before the tests changed any setting
        assertEquals(Context.ForTests.defaultSetting(DataID.notchSound), Some("false"))
        assertEquals(Context.ForTests.defaultSetting(DataID.notchSoundType), Some(DataID.Ratchet))
        assertEquals(Context.ForTests.defaultSetting(DataID.notchSoundVolume), Some("50"))
        assertEquals(settings, (false, Kind.Ratchet, 50))

        reloadLines(NOT_DEFAULTS)
        assertEquals(settings, (true, Kind.Plastic, 80))

        // Out of the range (1-100) or unknown: the default, not the value of the file before (each
        // reloaded over the values that are not the defaults)
        reloadLines(Seq("notchSound=true", "notchSoundType=Bell", "notchSoundVolume=0"))
        assertEquals(settings, (true, Kind.Ratchet, 50))
        reloadLines(NOT_DEFAULTS)
        assertEquals(settings, (true, Kind.Plastic, 80))
        reloadLines(Seq("notchSound=yes", "notchSoundType=Click", "notchSoundVolume=101"))
        assertEquals(settings, (false, Kind.Click, 50))

        // Stored as set, read back
        Context.ForTests.setBoolean(DataID.notchSound, true)
        Context.ForTests.setNumber(DataID.notchSoundVolume, 1)
        Context.storeProperties
        val text = Files.readString(propertiesPath)
        assert(text.contains("notchSound=true"), text)
        assert(text.contains("notchSoundType=Click"), text)
        assert(text.contains("notchSoundVolume=1"), text)
        assert(Context.ForTests.reloadProperties())
        assertEquals(settings, (true, Kind.Click, 1))

        Context.ForTests.resetToDefaults()
        assertEquals(settings, (false, Kind.Ratchet, 50))
    }
}
