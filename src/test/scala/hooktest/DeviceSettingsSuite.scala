package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The file of the settings of the devices (DeviceSettings). As W10Wheel.NET tests it (W10Wheel.Tests,
// DeviceSettingsTests.fs).

import java.nio.file.Files

import DeviceFiles._
import DeviceSettings._

class DeviceSettingsSuite extends munit.FunSuite {
    private val A = """HID\VID_260D&PID_1001&REV_0200&MI_01&Col01"""
    private val B = """HID\VID_046D&PID_C52B&REV_1201"""

    // In an empty folder of the tests; nothing left after: no device set, no file
    private def inFolder(test: => Unit): Unit = {
        def setup(): Unit = {
            Harness.reset(DataID.Middle, DataID.None)
            deleteFiles()
        }
        setup()
        try test
        finally {
            setup()
            DeviceSettings.load()
        }
    }

    test("a device is used for scrolling unless its scroll is false") {
        def scrolls(lines: String*) = parse(section(A) +: lines).forall(isScroll)
        assert(!scrolls("scroll=false"))
        assert(!scrolls(" scroll = FALSE "))
        assert(!scrolls("scroll=true", "scroll=false"))
        for (lines <- Seq(Seq(""), Seq("scroll=true"), Seq("scroll=no"), Seq("scroll="), Seq("scroll"), Seq("Scroll=false"),
                          Seq("remap=none"), Seq("scroll=false", "scroll=x")))
            assert(scrolls(lines*), lines)
    }

    test("the lines after a device already in or a line not valid are not given to another device") {
        for (bad <- Seq("[]", "[ ]", "[", "[" + B, section(A.toLowerCase))) {
            val entries = parse(Seq("scroll=false", section(A), "remap=none", bad, "scroll=false"))
            assertEquals(entries, Vector(Entry(A, Vector("remap=none"))), bad)
        }
    }

    test("only the scroll of the device changed is written, the other lines as they were read") {
        val ofA = Vector("remap=own", "right=Midle", "new=1", "")
        val ofB = Vector("scroll=maybe", "remap=none")
        val text = (section(A) +: ofA) ++ (section(B) +: ofB)
        val entries = parse(text)
        assertEquals(toLines(entries), text)
        val off = withScroll(A.toLowerCase, false, entries)
        assertEquals(toLines(off), Vector(section(A), "scroll=false") ++ ofA ++ (section(B) +: ofB))
        // On again: as it was
        assertEquals(toLines(withScroll(A, true, off)), text)
        // Not changed: a value not valid stays
        assertEquals(toLines(withScroll(B, true, entries)), text)
        // Changed: replaced
        assertEquals(toLines(withScroll(B, false, entries)).drop(5), Vector(section(B), "scroll=false", "remap=none"))
    }

    test("a device is removed with all its lines, the others as they were read") {
        val entries = parse(Seq(section(A), "scroll=false", "remap=own", "new=1", "", section(B), "scroll=maybe"))
        assertEquals(toLines(without(A.toLowerCase, entries)), Vector(section(B), "scroll=maybe"))
        assert(without(B, without(A, entries)).isEmpty)
        assert(without(A, Vector.empty).isEmpty)
    }

    test("a device with nothing set is not kept") {
        assert(withScroll(A, true, Vector.empty).isEmpty)
        assert(withScroll(A, true, withScroll(A, false, Vector.empty)).isEmpty)
        // Nor read: it would be listed, and its deletion would change nothing to store
        assertEquals(parse(Seq(section(A), section(B))), Vector.empty)
        // The lines of the same device after it are dropped still
        assertEquals(parse(Seq(section(A), section(B), section(A), "scroll=false")), Vector.empty)
    }

    test("the file is written when a device is changed, and deleted when none is set") {
        inFolder {
            DeviceSettings.load()
            assert(isLoaded)
            assert(!hasExcluded)
            setScroll(A, false)
            assert(isUnstored)
            assert(isExcluded(A.toUpperCase))
            assert(!isExcluded(B))
            store()
            assert(!isUnstored)
            assertEquals(devicesFile, List(section(A), "scroll=false"))
            DeviceSettings.load()
            assert(isExcluded(A))
            setScroll(A, true)
            store()
            assert(!hasExcluded)
            assert(!Files.exists(devicesPath))
        }
    }

    test("nothing is stored if the file could not be read") {
        inFolder {
            writeLines(devicesPath, Seq(section(A), "scroll=false"))
            locked(devicesPath)(DeviceSettings.load())
            assert(!isLoaded)
            assert(!hasExcluded)
            setScroll(B, false)
            store()
            assertEquals(devicesFile, List(section(A), "scroll=false"))
        }
    }

    test("a change that could not be stored stays, and is stored the next time") {
        inFolder {
            writeLines(devicesPath, Seq(section(A), "remap=none"))
            DeviceSettings.load()
            setReadOnly(devicesPath, true)
            setScroll(A, false)
            store()
            assert(getStoreError.isDefined)
            assert(isUnstored)
            assert(isExcluded(A))
            setReadOnly(devicesPath, false)
            store()
            assert(getStoreError.isEmpty)
            assertEquals(devicesFile, List(section(A), "scroll=false", "remap=none"))
        }
    }
}
