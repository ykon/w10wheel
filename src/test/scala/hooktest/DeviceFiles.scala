package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import Harness._
import SettingsFiles._

// A trackball and a mouse, and the settings file of the tests of their settings
object DeviceFiles {
    val BALL = 101L
    val MOUSE = 202L
    val BALL_ID = """HID\VID_0001&PID_0001&REV_0100"""
    val MOUSE_ID = """HID\VID_0002&PID_0002&REV_0100"""

    // Right and Middle exchanged on the ball
    val ballOwn: List[String] = List(section(BALL_ID), "remap=own", "right=Middle", "middle=Right")

    def to(button: Int): Remap.Target = Remap.Target.Button(button)
    def targets(pairs: (Int, Remap.Target)*): Vector[Remap.Target] = {
        val m = pairs.toMap
        Vector.tabulate(Remap.BUTTON_COUNT)(i => m.getOrElse(i, Remap.Target.NoChange))
    }

    // These mappings in the settings file, loaded as at a start, both devices connected
    def withFiles(trigger: String, common: Seq[String], devices: Seq[String])(test: => Unit): Unit = {
        reset(trigger, DataID.None)
        deleteFiles()
        try {
            writeRemap(common*)
            writeDevices(devices*)
            connectNamed(BALL, Some(BALL_ID), "Track & Ball")
            connectNamed(MOUSE, Some(MOUSE_ID), "USB Mouse")
            Context.ForTests.loadDevices()
            test
        }
        finally {
            deleteFiles()
            reset(DataID.Middle, DataID.None)
        }
    }
}
