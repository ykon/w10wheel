package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.nio.file.{ Files, Path, Paths }

import scala.jdk.CollectionConverters._

import com.sun.jna.platform.win32.{ Kernel32, WinBase, WinNT }

import Harness._

// A trackball and a mouse, and the files of the tests of their settings (in Properties.USER_DIR)
object DeviceFiles {
    val BALL = 101L
    val MOUSE = 202L
    val BALL_ID = """HID\VID_0001&PID_0001&REV_0100"""
    val MOUSE_ID = """HID\VID_0002&PID_0002&REV_0100"""

    def section(id: String): String = s"[$id]"

    // Right and Middle exchanged on the ball
    val ballOwn: List[String] = List(section(BALL_ID), "remap=own", "right=Middle", "middle=Right")

    def to(button: Int): Remap.Target = Remap.Target.Button(button)
    def targets(pairs: (Int, Remap.Target)*): Vector[Remap.Target] = {
        val m = pairs.toMap
        Vector.tabulate(Remap.BUTTON_COUNT)(i => m.getOrElse(i, Remap.Target.NoChange))
    }

    def setReadOnly(path: Path, b: Boolean): Unit = Files.setAttribute(path, "dos:readonly", b)

    def deleteFiles(): Unit =
        Option(Paths.get(Properties.USER_DIR).toFile.listFiles).foreach(_.foreach(f => {
            f.setWritable(true)
            f.delete()
        }))

    def linesOf(path: Path): List[String] = Files.readAllLines(path).asScala.toList
    def writeLines(path: Path, lines: Seq[String]): Unit = Files.write(path, lines.asJava)
    def devicesPath: Path = DeviceSettings.getFilePath
    def devicesFile: List[String] = linesOf(devicesPath)

    // The file opened by another program that shares nothing: it cannot be read
    def locked[T](path: Path)(f: => T): T = {
        val k32 = Kernel32.INSTANCE
        val h = k32.CreateFile(path.toString, WinNT.GENERIC_READ, 0, null, WinNT.OPEN_EXISTING,
                               WinNT.FILE_ATTRIBUTE_NORMAL, null)
        if (h == WinBase.INVALID_HANDLE_VALUE) throw new IllegalStateException(s"not opened: $path")
        try f finally k32.CloseHandle(h)
    }

    // The files in the folder of the tests, loaded as at a start, both devices connected
    def withFiles(trigger: String, common: Seq[String], devices: Seq[String])(test: => Unit): Unit = {
        reset(trigger, DataID.None)
        deleteFiles()
        try {
            if (common.nonEmpty) writeLines(Remap.getFilePath, common)
            if (devices.nonEmpty) writeLines(devicesPath, devices)
            connectNamed(BALL, Some(BALL_ID), "Track & Ball")
            connectNamed(MOUSE, Some(MOUSE_ID), "USB Mouse")
            Remap.load()
            Context.loadDevices()
            test
        }
        finally {
            deleteFiles()
            reset(DataID.Middle, DataID.None)
        }
    }
}
