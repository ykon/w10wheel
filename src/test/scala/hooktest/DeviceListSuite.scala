package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The list of the devices turned on and off in the dialog of the devices (DeviceDialog, DeviceList), that
// of the menu (Context). As W10Wheel.NET tests it (W10Wheel.Tests, DeviceListTests.fs), but for what is of
// its windows.

import java.awt.{ Point, Rectangle }
import java.nio.file.Files
import javax.swing.{ JButton, JLabel, SwingUtilities }

import win32ex.User32Ex._

import DeviceDialog.Tab
import DeviceDialogs._
import DeviceFiles._
import Harness._
import Harness.Button._
import Harness.Decision._
import SettingsFiles._

class DeviceListSuite extends munit.FunSuite {
    private val always = RIDEV_INPUTSINK | RIDEV_DEVNOTIFY
    private val AT_ONCE = "Changes are applied and saved at once"

    private def loadLanguage(lang: String): Unit = {
        writeProfile(DEFAULT, s"uiLanguage=$lang")
        loadProfile(DEFAULT)
    }

    private def both(): Unit = {
        connectNamed(BALL, Some(BALL_ID), "Track & Ball")
        connectNamed(MOUSE, Some(MOUSE_ID), "USB Mouse")
    }
    private val mouseOff = List(section(MOUSE_ID), "scroll=false")

    // The dialog of the menu in English, on its first tab, in the folder of the tests, with the devices
    // connected by prepare (and the file of their settings); its files deleted after
    private def withList(prepare: => Unit)(test: Driver => Unit): Unit = {
        reset(DataID.Middle, DataID.None)
        val language = Context.getUILanguage
        deleteFiles()
        try {
            loadLanguage("en")
            reset(DataID.Middle, DataID.None)
            deleteFiles()
            prepare
            Context.ForTests.loadDevices()
            withFlatLaf(run(onEdt(Context.ForTests.deviceDialog), Tab.Devices)(test))
            assertEquals(rawRegistered != RIDEV_REMOVE, DeviceSettings.hasExcluded)
        }
        finally {
            loadLanguage(language)
            deleteFiles()
            reset(DataID.Middle, DataID.None)
        }
    }

    test("the devices are listed on the first tab while the dialog is shown, the last one used told") {
        withList(both()) { d =>
            val ball = List("Track & Ball", BALL_ID)
            val mouse = List("USB Mouse", MOUSE_ID)
            assertEquals(d.listStatus, AT_ONCE)
            assertEquals(rawRegistered, always)
            assertEquals(d.listed, Seq((ball, true), (mouse, true)))
            moveOf(d, MOUSE)
            assertEquals(d.listed, Seq((ball, true), (mouse :+ "In use", true)))
            moveOf(d, BALL)
            assertEquals(d.listed, Seq((ball :+ "In use", true), (mouse, true)))
            // The dialog as large with either tab
            val size = onEdt(d.d.frame.getSize)
            d.selectTab(Tab.Remapping)
            assertEquals(onEdt(d.d.frame.getSize), size)
            assertEquals(rawRegistered, always)
            // Closed and shown again: on the tab it was left on
            d.close()
            assertEquals(rawRegistered, RIDEV_REMOVE)
            d.open()
            assertEquals(rawRegistered, always)
            assertEquals(d.selectedTab, Tab.Remapping)
            assertEquals(d.listed.length, 2)
        }
    }

    test("a device turned off is stored and not a trigger, turned on not set any more") {
        withList(both()) { d =>
            d.flip(MOUSE_ID)
            assertEquals(storedDevices, mouseOff)
            assertEquals(d.switches, Seq(true, false))
            assertEquals(downBy(MOUSE, Middle, 10, 10, 1000), Pass)
            assertEquals(upBy(MOUSE, Middle, 10, 10, 1100), Pass)
            assertEquals(downBy(BALL, Middle, 10, 10, 1200), Suppress)
            // Changed in scroll mode: it ends
            d.flip(MOUSE_ID)
            assert(!isScrolling)
            assertEquals(upBy(BALL, Middle, 10, 10, 1300), Suppress)
            assertEquals(storedDevices, Nil)
            // All of them off
            d.flip(BALL_ID)
            d.flip(MOUSE_ID)
            assertEquals(d.switches, Seq(false, false))
            assertEquals(storedDevices.length, 4)
        }
    }

    test("the list follows the devices connected and removed, its other rows kept") {
        withList {
            both()
            writeDevices(mouseOff*)
        } { d =>
            val card = d.cardOf(MOUSE_ID)
            val gone = List("USB Mouse (Not connected)", MOUSE_ID)
            disconnect(MOUSE)
            d.pump()
            // Its name is kept
            assertEquals(d.listed, Seq((List("Track & Ball", BALL_ID), true), (gone, false)))
            assert(d.cardOf(MOUSE_ID) eq card)
            disconnect(BALL)
            d.pump()
            assertEquals(d.listed, Seq((gone, false)))
            // A device with no name; the order is that of the IDs, those not connected last
            val THIRD = """HID\VID_0003"""
            connect(303L, THIRD)
            connectNamed(BALL, Some(BALL_ID), "Track & Ball")
            d.pump()
            assertEquals(d.listed.map(_._1), Seq(List("Track & Ball", BALL_ID), List(THIRD), gone))
            // From top to bottom
            val tops = onEdt(d.d.ForTests.list.ForTests.ids.map(id => d.d.ForTests.list.ForTests.cardFor(id).getY))
            assertEquals(tops, tops.sorted)
            assertEquals(tops.distinct.length, 3)
            // Not connected and turned on: nothing is set, not shown any more (removed by its own switch)
            d.flip(MOUSE_ID)
            assertEquals(d.ids, Seq(BALL_ID, THIRD))
        }
    }

    test("a device not connected at the start is shown by its ID") {
        withList(writeDevices(mouseOff*)) { d =>
            assertEquals(d.listed, Seq((List("Not connected", MOUSE_ID), false)))
        }
    }

    test("a device with nothing set in the file is not listed") {
        withList(writeDevices(section(BALL_ID) +: mouseOff*)) { d =>
            assertEquals(d.listed, Seq((List("Not connected", MOUSE_ID), false)))
        }
    }

    test("the settings of a device not connected are deleted by its button, once confirmed") {
        val ball = List(section(BALL_ID), "remap=none")
        val old = ball ++ List(section(MOUSE_ID), "scroll=false", "remap=own", "right=Middle", "middle=Right")
        val ASKED = "Delete the settings of this device?"
        var answer = false
        var meanwhile: () => Unit = () => ()
        withList {
            connectNamed(BALL, Some(BALL_ID), "Track & Ball")
            writeDevices(old*)
        } { d =>
            withBoxes({ meanwhile(); answer }) { asked =>
                def hasButtons = d.ids.map(d.hasRemoveButton)
                // Only on the row of the one not connected
                assertEquals(hasButtons, Seq(false, true))
                d.remove(MOUSE_ID)
                assertEquals(asked.toList, List(s"$ASKED\n\n$MOUSE_ID"))
                assertEquals(storedDevices, old)
                // Selected on the second tab, with a change not applied
                d.select(MOUSE_ID)
                d.set(0, Remap.Target.Button(3))
                assert(d.isDirty)
                // Connected while it is asked: kept
                answer = true
                meanwhile = () => connectNamed(MOUSE, Some(MOUSE_ID), "USB Mouse")
                d.remove(MOUSE_ID)
                assertEquals(storedDevices, old)
                assertEquals(hasButtons, Seq(false, false))
                assert(d.isDirty)
                // Also if its ID is still being read then, on another path (not known)
                disconnect(MOUSE)
                d.pump()
                val other = 303L
                keepApart = true
                meanwhile = () => connectNamed(other, Some(MOUSE_ID), "USB Mouse")
                d.remove(MOUSE_ID)
                assertEquals(storedDevices, old)
                assertEquals(hasButtons, Seq(false, true))
                assert(d.isDirty)
                runKept()
                keepApart = false
                d.pump()
                assertEquals(hasButtons, Seq(false, false))
                disconnect(other)
                // Deleted, whatever is set for it: the common mapping is shown, nothing left to apply. Not
                // kept by a device whose ID could not be read.
                connectNamed(404L, None, "")
                d.pump()
                meanwhile = () => ()
                d.remove(MOUSE_ID)
                assertEquals(asked.last, s"$ASKED\n\nUSB Mouse\n$MOUSE_ID")
                assertEquals(storedDevices, ball)
                assertEquals(d.listed, Seq((List("Track & Ball", BALL_ID), true)))
                assertEquals(d.devices.length, 2)
                assertEquals(d.selected, None)
                assert(!d.isDirty)
                assert(!DeviceSettings.hasExcluded)
                // Connected again: as a new one
                connectNamed(MOUSE, Some(MOUSE_ID), "USB Mouse")
                d.pump()
                assertEquals(d.listed(1), (List("USB Mouse", MOUSE_ID), true))
            }
        }
    }

    // Where a component is in the dialog
    private def boundsOf(d: Driver, c: java.awt.Component): Rectangle =
        new Rectangle(SwingUtilities.convertPoint(c, new Point(0, 0), d.d.frame), c.getSize)

    test("the ID of a device not connected is whole beside its button: all that tells it from another") {
        val usb = Seq("1001", "1002").map(pid => s"""HID\\VID_260D&PID_$pid&REV_0200&MI_01&Col01""")
        // Bluetooth: longer than a line
        val bluetooth = Seq("046D", "045E").map(vid =>
            s"""HID\\{00001812-0000-1000-8000-00805F9B34FB}_DEV_VID&02${vid}_PID&B034_REV&0012&Col01""")
        val ids = (usb ++ bluetooth).sorted
        withList(writeDevices(ids.flatMap(id => Seq(section(id), "scroll=false"))*)) { d =>
            assertEquals(d.listed.map(_._1(1)).sorted, ids)
            onEdt {
                for (id <- ids) {
                    val card = d.d.ForTests.list.ForTests.cardFor(id)
                    val text = all(card).find { case w: WrapLabel => w.isVisible; case _ => false }.get
                    val line = text.getFontMetrics(text.getFont).getHeight
                    assertEquals(Math.round(text.getHeight.toFloat / line), if (bluetooth.contains(id)) 2 else 1, id)
                    // In its card, left of the button
                    val button = all(card).collectFirst { case b: JButton => b }.get
                    assert(boundsOf(d, card).contains(boundsOf(d, text)), id)
                    assert(boundsOf(d, text).getMaxX <= boundsOf(d, button).getX, id)
                }
            }
            // On one line again once connected
            connectNamed(MOUSE, Some(bluetooth.head), "Mouse")
            d.pump()
            val shown = d.listed.map(_._1).find(_.head == "Mouse").get
            assert(shown(1).contains("…"), shown)
        }
    }

    test("a long ID is shortened in the middle, whole in its tooltip") {
        val id = """HID\""" + "A" * 300 + "&Col02"
        withList(connectNamed(BALL, Some(id), "Track & Ball")) { d =>
            val width = d.width
            val shown = d.listed.head._1(1)
            assert(shown.startsWith("""HID\A"""), shown)
            assert(shown.endsWith("&Col02"), shown)
            assert(shown.contains("…"), shown)
            onEdt {
                val card = d.d.ForTests.list.ForTests.cardFor(id)
                assert(card.getX + card.getWidth <= card.getParent.getWidth)
                val label = all(card).collectFirst { case l: JLabel if l.getText == shown => l }.get
                assert(boundsOf(d, label).getMaxX <= boundsOf(d, d.d.ForTests.list.ForTests.switchOf(id)).getX)
                assert(label.getToolTipText.contains("Col02"), label.getToolTipText)
            }
            // Its state takes some of the place
            moveOf(d, BALL)
            assert(d.listed.head._1(1).length < shown.length)
            // Not wider for it
            assertEquals(d.width, width)
        }
    }

    test("many devices are scrolled, the dialog as large") {
        var size = new java.awt.Dimension
        withList(both())(d => size = onEdt(d.d.frame.getSize))
        withList(for (i <- 1 to 12) connectNamed(1000L + i, Some(f"HID\\$i%02d"), "Mouse")) { d =>
            assertEquals(d.listed.length, 12)
            onEdt {
                assertEquals(d.d.frame.getSize, size)
                val scroll = SwingUtilities.getAncestorOfClass(classOf[javax.swing.JScrollPane],
                                                               d.d.ForTests.list.panel).asInstanceOf[javax.swing.JScrollPane]
                assert(scroll.getVerticalScrollBar.isVisible)
            }
        }
    }

    test("the devices cannot be changed while the settings file cannot be read") {
        val NEWER = "The settings file is of a newer version: the devices cannot be changed"
        withList {
            both()
            writeProfile(DEFAULT, "uiLanguage=en")
            writeDevices(mouseOff*)
        } { d =>
            def reload(): Unit = {
                onEdt(Context.reloadProperties())
                d.pump()
            }
            def areEnabled = d.ids.map(d.switchEnabled)
            locked(settingsPath)(reload())
            // As they were
            assertEquals(d.switches, Seq(true, false))
            assertEquals(areEnabled, Seq(false, false))
            assertEquals(d.listStatus, NOT_READ)
            assertEquals(d.status, NOT_READ)
            // The deletion of what is not connected too
            disconnect(MOUSE)
            d.pump()
            assertEquals(d.ids.map(d.removeEnabled), Seq(None, Some(false)))
            val text = Files.readString(settingsPath)
            editSettings(_.addProperty("version", 2))
            reload()
            assertEquals(d.listStatus, NEWER)
            assertEquals(d.status, NEWER)
            Files.writeString(settingsPath, text)
            reload()
            assertEquals(d.listStatus, AT_ONCE)
            assertEquals(areEnabled, Seq(true, true))
        }
    }

    test("not read at startup, no device is set, and none can be changed") {
        var close: () => Unit = () => ()
        try withList {
            both()
            writeDevices(mouseOff*)
            close = open(settingsPath, 0)
        } { d =>
            assertEquals(d.switches, Seq(true, true))
            for (id <- d.ids) assert(!d.switchEnabled(id))
            close()
            close = () => ()
            onEdt(Context.ForTests.loadDevices())
            d.showLoaded()
            assertEquals(d.switches, Seq(true, false))
            for (id <- d.ids) assert(d.switchEnabled(id))
        }
        finally close()
    }

    // The settings dialog of the menu, not shown: whether it tells text
    private def withSettings(text: String)(test: (() => Boolean) => Unit): Unit = {
        val settings = onEdt {
            val s = Context.ForTests.newSettingsDialog()
            s.frame.addNotify()
            s.retext()
            s
        }
        def isTold(): Boolean = onEdt(all(settings.frame).exists {
            case l: JLabel => l.getText == text && l.isVisible && l.getParent.isVisible
            case _ => false
        })
        try Context.ForTests.withSettingsDialog(settings)(test(isTold))
        finally onEdt(settings.frame.dispose())
    }

    test("a change that could not be stored is told by both dialogs, in use, and stored with the next one") {
        withList(both()) { d =>
            withSettings(NOT_SAVED) { isTold =>
                // A folder in the place of the file
                Files.createDirectory(settingsPath)
                try {
                    d.flip(MOUSE_ID)
                    assertEquals(d.listStatus, NOT_SAVED)
                    assertEquals(d.status, NOT_SAVED)
                    assert(isTold())
                    assertEquals(d.switches, Seq(true, false))
                    assertEquals(downBy(MOUSE, Middle, 10, 10, 1000), Pass)
                    assertEquals(upBy(MOUSE, Middle, 10, 10, 1100), Pass)
                }
                finally Files.delete(settingsPath)
                // Stored with a change of the settings too: told no more
                onEdt(Context.storeProperties)
                d.pump()
                assertEquals(d.listStatus, AT_ONCE)
                assertEquals(storedDevices, mouseOff)
                // A change of the settings that is not stored: told here too
                setSettingsReadOnly(true)
                Context.ForTests.setNumber(DataID.pollTimeout, 321)
                onEdt(Context.storeProperties)
                d.pump()
                assertEquals(d.listStatus, NOT_SAVED)
                setSettingsReadOnly(false)
                d.flip(BALL_ID)
                assertEquals(d.listStatus, AT_ONCE)
                assert(!isTold())
                assert(storedSettings(DEFAULT).contains("pollTimeout=321"))
                assertEquals(storedDevices.length, 4)
            }
        }
    }

    test("what could not be saved is told no more once the settings file is written, by a profile added or deleted too") {
        var timeout = 300
        def change(): Unit = {
            timeout += 1
            Context.ForTests.setNumber(DataID.pollTimeout, timeout)
            onEdt(Context.storeProperties)
        }
        withList {
            both()
            writeRemap("enabled=true")
        } { d =>
            withBoxes(answer = true) { _ =>
                val failures = Seq[(String, () => Unit)](
                    "a change of the settings" -> (() => change()),
                    "a mapping" -> (() => {
                        d.set(3, Remap.Target.Button(1))
                        assert(!d.apply())
                    }))
                val writes = Seq[(String, () => Unit)](
                    "a change" -> (() => change()),
                    "Add" -> (() => onEdt(Context.ForTests.addProperties("Game"))),
                    "Delete" -> (() => onEdt(Context.ForTests.deleteProperties())))
                for ((failure, fails) <- failures; (write, stores) <- writes) {
                    setSettingsReadOnly(true)
                    fails()
                    setSettingsReadOnly(false)
                    d.pump()
                    assertEquals(d.status, NOT_SAVED, s"$failure, $write")
                    stores()
                    d.pump()
                    assertNotEquals(d.status, NOT_SAVED, s"$failure, $write")
                    assertNotEquals(d.listStatus, NOT_SAVED, s"$failure, $write")
                }
                assertEquals(Context.getSelectedProperties, DEFAULT)
            }
        }
    }

    test("the mapping of a device stopped by the trigger is told where it was stopped") {
        val PAUSED = "The mapping of a device is paused: Middle Button conflicts with the trigger"
        val own = List(section(MOUSE_ID), "remap=own", "left=Middle", "middle=Left", "scroll=false")
        withList {
            both()
            writeRemap("enabled=true")
            writeDevices(own*)
        } { d =>
            // On the page of the trigger in the settings dialog too
            withSettings(PAUSED) { isTold =>
                // Turned off: its mapping does not work, it is not told as paused
                assertEquals(d.listStatus, AT_ONCE)
                assert(!isTold())
                d.flip(MOUSE_ID)
                assertEquals(d.listStatus, PAUSED)
                assert(isTold())
                assertEquals(Remap.getDevicePausedMessage, Some(PAUSED))
                Context.ForTests.setTrigger(DataID.LR)
                d.pump()
                assertEquals(d.listStatus, AT_ONCE)
                Context.ForTests.setTrigger(DataID.Middle)
                d.pump()
                assertEquals(d.listStatus, PAUSED)
                d.flip(MOUSE_ID)
                assertEquals(d.listStatus, AT_ONCE)
                assert(!isTold())
                assertEquals(storedDevices, own)
            }
        }
    }

    test("with several mappings stopped, that of the device turned on last is told") {
        def told(reason: String) = s"The mapping of a device is paused: $reason"
        val CONFLICT = told("Middle Button conflicts with the trigger")
        val NO_RIGHT = told("No Right button")
        // The ball is stopped by the trigger, the mouse is turned off
        withList {
            both()
            writeRemap("enabled=true")
            writeDevices(section(BALL_ID), "remap=own", "left=Middle", "middle=Left",
                         section(MOUSE_ID), "remap=own", "right=Left", "scroll=false")
        } { d =>
            def flip(id: String, expected: String)(using munit.Location): Unit = {
                d.flip(id)
                assertEquals(d.listStatus, expected)
            }
            assertEquals(d.listStatus, CONFLICT)
            flip(MOUSE_ID, NO_RIGHT)
            flip(BALL_ID, NO_RIGHT)
            flip(BALL_ID, CONFLICT)
            // The one turned on last does not hide the other once it is turned off
            flip(BALL_ID, NO_RIGHT)
            flip(MOUSE_ID, AT_ONCE)
            flip(BALL_ID, CONFLICT)
            flip(MOUSE_ID, NO_RIGHT)
            flip(MOUSE_ID, CONFLICT)
        }
    }

    test("the devices are read once when the dialog is shown, whether they were told apart before or not") {
        withList(both()) { d =>
            val rawMice = Host.rawMice
            try {
                for (isAlways <- Seq(false, true)) {
                    if (isAlways) d.flip(MOUSE_ID)
                    d.close()
                    assertEquals(rawRegistered == always, isAlways)
                    var reads = 0
                    Host.rawMice = () => {
                        reads += 1
                        rawMice()
                    }
                    d.open()
                    assertEquals(reads, 1)
                    Host.rawMice = rawMice
                }
            }
            finally Host.rawMice = rawMice
        }
    }
}
