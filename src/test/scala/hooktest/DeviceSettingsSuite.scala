package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The settings of the devices in use (DeviceSettings), made of the document of the settings file. How they
// are read and changed in it: SettingsSampleSuite. As W10Wheel.NET tests it (W10Wheel.Tests,
// DeviceSettingsTests.fs).

import com.google.gson.JsonParser

import Harness._
import SettingsFiles._

class DeviceSettingsSuite extends munit.FunSuite {
    private val A = """HID\VID_260D&PID_1001&REV_0200&MI_01&Col01"""
    private val B = """HID\VID_046D&PID_C52B&REV_1201"""

    private def read(devices: String): Vector[DeviceSettings.Device] =
        DeviceSettings.read(JsonParser.parseString(s"""{ "version": 1, "devices": $devices }""").getAsJsonObject)

    test("a device is used for scrolling unless its scroll is false") {
        def isScroll(value: String): Boolean = {
            val devices = read(s"""[ { "id": "A", "scroll": $value } ]""")
            assertEquals(devices.length, 1)
            devices.head.isScroll
        }
        assert(!isScroll("false"))
        for (value <- Seq("true", "null", "0", "\"false\"", "[]")) assert(isScroll(value), value)
    }

    test("only the texts of the mapping that are set are kept, any value as a text") {
        val devices = read("""[ { "id": "A", "remap": "own", "new": 1, "right": "Midle", "x1": 5 }, { "id": "B", "new": 1 },
                             |  { "id": "C", "scroll": false } ]""".stripMargin)
        assertEquals(devices, Vector(
            DeviceSettings.Device("A", true, Map("remap" -> "own", "right" -> "Midle", "x1" -> "5")),
            DeviceSettings.Device("C", false, Map.empty)))
    }

    test("the devices not used for scrolling are found by their ID in any case") {
        reset(DataID.Middle, DataID.None)
        assert(!DeviceSettings.hasExcluded)
        setDevices(section(A), "scroll=false", section(B), "remap=none")
        assert(DeviceSettings.hasExcluded)
        assert(DeviceSettings.isExcluded(A.toUpperCase))
        assert(!DeviceSettings.isExcluded(B))
        Context.ForTests.setDeviceScroll(A.toLowerCase, true)
        Context.ForTests.setDeviceScroll(B, false)
        assert(!DeviceSettings.isExcluded(A))
        assert(DeviceSettings.isExcluded(B))
        reset(DataID.Middle, DataID.None)
        assert(!DeviceSettings.hasExcluded)
        assertEquals(DeviceSettings.getDevices, Vector.empty)
    }
}
