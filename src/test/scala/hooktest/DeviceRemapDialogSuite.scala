package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The remapping in the dialog of the devices (DeviceDialog). As W10Wheel.NET tests it (W10Wheel.Tests,
// DeviceRemapDialogTests.fs), but for what is of its windows.

import java.awt.Component
import javax.swing.{ JComponent, JTabbedPane }

import win32ex.User32Ex._

import DeviceDialog.Tab
import DeviceDialogs._
import DeviceFiles._
import Harness._
import Harness.Button._
import SettingsFiles._

class DeviceRemapDialogSuite extends munit.FunSuite {
    private val Seq(left, right, middle, x1) = Seq(0, 1, 2, 3): @unchecked
    private val OWN = Remap.Choice.Own
    private val OFF = Remap.Choice.Off
    private val ON = List("enabled=true")
    private val X1_RIGHT = List("enabled=true", "x1=Right")
    private val TURNED_OFF = "Turned off in Target Devices"
    private val CONFLICT = "Middle Button conflicts with the trigger"

    test("the devices are listed after the common mapping, and the last one used is told while the dialog is shown") {
        withFiles(DataID.LR, X1_RIGHT, Nil) {
            withDialog() { d =>
                assertEquals(d.devices, Seq(COMMON, "Track & Ball", "USB Mouse"))
                // As without the devices
                assertEquals(d.selected, None)
                assertEquals(d.choice, None)
                assertEquals(d.rows, Seq("", "", "", "Right", ""))
                assertEquals(d.lastUsed, "Last used device: -")
                moveOf(d, MOUSE)
                assertEquals(d.lastUsed, "Last used device: USB Mouse")
                // Also while paused, the hook not looking for the devices
                setPaused(true)
                moveOf(d, BALL)
                assertEquals(d.lastUsed, "Last used device: Track & Ball")
                val taken = rawTaken
                down(Middle, 10, 10, 1200)
                up(Middle, 10, 10, 1250)
                assertEquals(rawTaken, taken)
                setPaused(false)
                assertNotEquals(rawRegistered, RIDEV_REMOVE)
                d.close()
                assertEquals(rawRegistered, RIDEV_REMOVE)
                d.open()
                assertEquals(d.devices.length, 3)
            }
            assertEquals(rawRegistered, RIDEV_REMOVE)
        }
    }

    test("the mapping of each device is shown and edited, all applied together") {
        withFiles(DataID.LR, X1_RIGHT, Nil) {
            withDialog() { d =>
                d.set(middle, to(left))
                d.select(BALL_ID)
                // The common one, as edited, in gray
                assertEquals(d.choice, Some(Remap.Choice.Common))
                assertEquals(d.rows, Seq("", "", "Left", "Right", ""))
                assert(!d.areRowsEnabled)
                assert(!d.isClearEnabled)
                // Its own starts as the common one
                d.choose(OWN)
                assertEquals(d.rows, Seq("", "", "Left", "Right", ""))
                assert(d.areRowsEnabled)
                d.set(x1, to(middle))
                d.select(MOUSE_ID)
                d.choose(OFF)
                assertEquals(d.rows, Seq("", "", "", "", ""))
                assert(!d.areRowsEnabled)
                // What was edited is kept, Clear is for the one shown
                d.select(BALL_ID)
                assertEquals(d.rows, Seq("", "", "Left", "Middle", ""))
                d.selectCommon()
                assertEquals(d.rows, Seq("", "", "Left", "Right", ""))
                d.clear()
                assertEquals(d.rows, Seq("", "", "", "", ""))
                d.select(BALL_ID)
                assertEquals(d.rows, Seq("", "", "Left", "Middle", ""))
                assert(Remap.getDevices.isEmpty)
                assert(d.applyEnabled)
                assert(d.apply())
                assert(!d.applyEnabled)
                assert(!d.isDirty)
                // Still shown
                assertEquals(d.rows, Seq("", "", "Left", "Middle", ""))
                assertEquals(storedDevices, List(section(BALL_ID), "remap=own", "middle=Left", "x1=Middle",
                                                 section(MOUSE_ID), "remap=none"))
                assertEquals(Remap.getConfig.targets, targets())
                // Its own is kept while another is selected, and dropped once applied
                d.choose(Remap.Choice.Common)
                d.choose(OWN)
                assertEquals(d.rows, Seq("", "", "Left", "Middle", ""))
                assert(!d.isDirty)
                d.choose(Remap.Choice.Common)
                d.select(MOUSE_ID)
                d.choose(Remap.Choice.Common)
                assert(d.apply())
                assertEquals(storedDevices, Nil)
            }
        }
    }

    test("changes back to what is applied are none") {
        withFiles(DataID.LR, ON, ballOwn) {
            withDialog() { d =>
                d.select(BALL_ID)
                assertEquals(d.choice, Some(OWN))
                assertEquals(d.rows, Seq("", "Middle", "Right", "", ""))
                d.set(x1, to(left))
                assert(d.applyEnabled)
                d.set(x1, Remap.Target.NoChange)
                assert(!d.isDirty)
                d.choose(OFF)
                assert(d.isDirty)
                // Closed with the changes discarded
                d.close()
                d.open()
                assert(!d.isDirty)
                assertEquals(d.choice, Some(OWN))
            }
        }
    }

    test("an error of a device not shown is told with its name, in the width of the dialog") {
        withFiles(DataID.Middle, ON, Nil) {
            val other = 303L
            disconnect(BALL)
            connectNamed(other, Some(BALL_ID), "Wireless Trackball with a Long Name and a Longer Description of the Receiver")
            withDialog() { d =>
                val width = d.width
                d.select(BALL_ID)
                d.choose(OWN)
                d.set(left, to(middle))
                assertEquals(d.status, "No Left button")
                d.set(middle, to(left))
                assertEquals(d.status, CONFLICT)
                assert(!d.applyEnabled)
                d.select(MOUSE_ID)
                assert(d.status.startsWith("Wireless"), d.status)
                assert(d.status.contains("…"), d.status)
                assert(d.status.endsWith(s": $CONFLICT"), d.status)
                assert(!d.applyEnabled)
                // The names in the list too
                assert(d.devices(1).contains("…"), d.devices)
                moveOf(d, other)
                assert(d.lastUsed.contains("…"), d.lastUsed)
                assertEquals(d.width, width)
                // The common mapping has its name too
                d.selectCommon()
                d.set(right, Remap.Target.Disabled)
                assertEquals(d.status, "No Right button")
                // Not looked for while remapping is off
                d.setEnabled(false)
                assertEquals(d.status, APPLY_TEXT)
                assert(d.applyEnabled)
                assertEquals(d.width, width)
            }
        }
    }

    test("a device stopped by the trigger does not hold back the changes of the others") {
        withFiles(DataID.LR, X1_RIGHT, List(section(BALL_ID), "remap=own", "left=Middle", "middle=Left")) {
            withDialog() { d =>
                d.select(BALL_ID)
                assertEquals(d.status, APPLY_TEXT)
                Context.ForTests.setTrigger(DataID.Middle)
                d.d.refreshLater()
                d.pump()
                assertEquals(d.status, s"Remapping is paused: $CONFLICT")
                d.select(MOUSE_ID)
                assertEquals(d.status, APPLY_TEXT)
                d.choose(OFF)
                assert(d.applyEnabled)
                assert(d.apply())
                assert(Remap.getDevices.exists(_.stopped.contains(Remap.Stopped.ByTrigger(2))))
                // Turned off, then on: it is looked at
                d.setEnabled(false)
                assert(d.apply())
                d.setEnabled(true)
                assertEquals(d.status, s"Track & Ball: $CONFLICT")
                assert(!d.applyEnabled)
            }
        }
    }

    private val INVALID = "The settings file contains invalid settings: this device is not remapped"

    test("a device not valid in the file is changed once a value is set or cleared, not when it is shown") {
        val lines = List(section(BALL_ID), "remap=own", "right=Midle", "middle=Right")
        withFiles(DataID.LR, ON, lines) {
            withDialog() { d =>
                val width = d.width
                d.select(BALL_ID)
                // The value not valid blank
                assertEquals(d.rows, Seq("", "", "Right", "", ""))
                assertEquals(d.status, INVALID)
                assertEquals(d.width, width)
                assert(!d.isDirty)
                // Another device applied: its lines stay
                d.select(MOUSE_ID)
                d.choose(OFF)
                assert(d.apply())
                assertEquals(storedDevices, lines ++ List(section(MOUSE_ID), "remap=none"))
                d.select(BALL_ID)
                assertEquals(d.status, INVALID)
                // As shown, but changed
                d.set(middle, Remap.Target.NoChange)
                d.set(middle, to(right))
                assertEquals(d.status, APPLY_TEXT)
                assert(d.apply())
                assertEquals(storedDevices.take(3), List(section(BALL_ID), "remap=own", "middle=Right"))
                assert(Remap.getDevices.head.isActive)
            }
        }
        withFiles(DataID.LR, List("enabled=false"), List(section(BALL_ID), "remap=own", "right=Midle")) {
            withDialog() { d =>
                // Turned on: it stays stopped, and does not hold it back
                d.setEnabled(true)
                assert(d.apply())
                assert(storedDevices.contains("right=Midle"))
                d.select(BALL_ID)
                assertEquals(d.status, INVALID)
                d.clear()
                assert(d.apply())
                assertEquals(storedDevices, List(section(BALL_ID), "remap=own"))
            }
        }
    }

    test("a device with changes stays in the list when it is removed, until they are applied") {
        withFiles(DataID.LR, ON, Nil) {
            withDialog() { d =>
                d.select(BALL_ID)
                d.choose(OWN)
                disconnect(BALL)
                d.pump()
                assertEquals(d.devices, Seq(COMMON, "USB Mouse", "Track & Ball (Not connected)"))
                assertEquals(d.selected, Some(BALL_ID))
                assertEquals(d.choice, Some(OWN))
                disconnect(MOUSE)
                d.pump()
                assertEquals(d.devices, Seq(COMMON, "Track & Ball (Not connected)"))
                // Applied: set, so listed
                assert(d.apply())
                assertEquals(d.devices, Seq(COMMON, "Track & Ball (Not connected)"))
                d.choose(Remap.Choice.Common)
                assert(d.apply())
                assertEquals(d.devices, Seq(COMMON))
                assertEquals(d.selected, None)
                assertEquals(d.choice, None)
            }
        }
    }

    test("devices of the same name have their ID after it") {
        withFiles(DataID.LR, ON, Nil) {
            disconnect(MOUSE)
            connectNamed(303L, Some("""HID\A"""), "Track & Ball")
            connectNamed(404L, Some("""HID\B"""), "")
            withDialog() { d =>
                val names = d.devices
                assertEquals(names.length, 4)
                assertEquals(names(1), """Track & Ball - HID\A""")
                assertEquals(names(2), """HID\B""")
                assert(names(3).startsWith("Track & Ball - "), names)
            }
        }
    }

    test("not as administrator, the mappings of the devices can only be looked at") {
        withFiles(DataID.LR, ON, ballOwn) {
            setAdmin(false)
            withDialog() { d =>
                d.select(BALL_ID)
                assertEquals(d.rows, Seq("", "Middle", "Right", "", ""))
                assert(!(d.isChoiceEnabled || d.areRowsEnabled || d.isClearEnabled || d.applyEnabled))
            }
        }
    }

    // The buttons of the questions asked (their texts), answered with the last one (Cancel)
    private def asked(test: scala.collection.mutable.ListBuffer[List[String]] => Unit): Unit = {
        val questions = scala.collection.mutable.ListBuffer.empty[List[String]]
        val show = Dialog.showPane
        Dialog.showPane = (_, pane, _) => {
            questions += pane.getOptions.map {
                case b: javax.swing.AbstractButton => b.getText
                case o => o.toString
            }.toList
            pane.setValue(pane.getOptions.last)
        }
        try test(questions) finally Dialog.showPane = show
    }

    test("nothing can be changed or applied while the file cannot be read, what was not applied is kept") {
        withFiles(DataID.LR, ON, ballOwn) {
            withDialog() { d =>
                d.set(x1, to(right))
                assert(d.applyEnabled)
                locked(settingsPath)(onEdt(Context.ForTests.loadDevices()))
                d.refresh()
                assertEquals(d.status, NOT_READ)
                assert(d.isDirty)
                assertEquals(d.rows(x1), "Right")
                assert(!(d.applyEnabled || d.isEnabledEnabled || d.areRowsEnabled || d.isClearEnabled))
                // The devices can be looked at
                d.select(BALL_ID)
                assertEquals(d.rows, Seq("", "Middle", "Right", "", ""))
                assert(!(d.isChoiceEnabled || d.areRowsEnabled))
                // Closed: nothing to be saved with
                asked { questions =>
                    d.requestClose()
                    assertEquals(questions.toList, List(List("Discard and Close", "Cancel")))
                    onEdt(Context.ForTests.loadDevices())
                    d.refresh()
                    assert(d.applyEnabled)
                    d.requestClose()
                    assertEquals(questions(1), List("Apply and Close", "Discard and Close", "Cancel"))
                }
            }
        }
    }

    test("what was read again is shown, what was not applied dropped with its error") {
        withFiles(DataID.LR, ON, ballOwn) {
            withBoxes() { _ =>
                withDialog() { d =>
                    d.select(BALL_ID)
                    d.choose(OFF)
                    d.selectCommon()
                    d.set(x1, to(right))
                    setSettingsReadOnly(true)
                    assert(!d.apply())
                    setSettingsReadOnly(false)
                    assertEquals(d.status, NOT_SAVED)
                    writeRemap("enabled=true", "x1=Middle")
                    writeDevices(section(MOUSE_ID), "remap=none")
                    onEdt(Context.ForTests.loadDevices())
                    d.showLoaded()
                    assert(!d.isDirty)
                    assertEquals(d.status, APPLY_TEXT)
                    assertEquals(d.rows, Seq("", "", "", "Middle", ""))
                    d.select(BALL_ID)
                    assertEquals(d.choice, Some(Remap.Choice.Common))
                    d.select(MOUSE_ID)
                    assertEquals(d.choice, Some(OFF))
                }
            }
        }
    }

    test("a common mapping that is not valid is told until it is applied again") {
        withFiles(DataID.LR, List("enabled=true", "x1=Rihgt"), List(section(BALL_ID), "remap=own", "x1=what")) {
            withDialog() { d =>
                val INVALID_COMMON = "Invalid remapping in the settings file: remapping is disabled"
                assert(!d.isEnabledSelected)
                assertEquals(d.status, INVALID_COMMON)
                d.select(BALL_ID)
                assertEquals(d.status, INVALID)
                d.choose(Remap.Choice.Common)
                assert(d.apply())
                d.selectCommon()
                assertEquals(d.status, INVALID_COMMON)
                d.setEnabled(true)
                assert(d.apply())
                assertEquals(d.status, APPLY_TEXT)
                assert(storedRemap.contains("x1=NoChange"))
            }
        }
    }

    test("what could not be saved is told, and stays changed") {
        withFiles(DataID.LR, ON, ballOwn) {
            withBoxes() { shown =>
                withDialog() { d =>
                    d.set(x1, to(right))
                    d.select(BALL_ID)
                    d.choose(OFF)
                    setSettingsReadOnly(true)
                    assert(!d.apply())
                    assert(shown(0).startsWith(NOT_SAVED), shown)
                    assert(shown(0).endsWith("Nothing was applied."), shown)
                    assertEquals(d.status, NOT_SAVED)
                    assertEquals(d.choice, Some(OFF))
                    assertEquals(Remap.getDevices.head.choice, OWN)
                    assertEquals(Remap.getConfig.targets(x1), Remap.Target.NoChange)
                    assert(d.applyEnabled)
                    setSettingsReadOnly(false)
                    assert(d.apply())
                    assertEquals(d.status, APPLY_TEXT)
                    assertEquals(Remap.getDevices.head.choice, OFF)
                    assertEquals(shown.length, 1)
                }
            }
        }
    }

    private def turn(d: Driver, isOn: Boolean): Unit = {
        Context.ForTests.setDeviceScroll(BALL_ID, isOn)
        d.pump()
    }

    test("a device turned off is told at once, its mapping only looked at") {
        withFiles(DataID.Middle, ON, List(section(BALL_ID), "remap=own", "left=Middle", "middle=Left")) {
            withDialog() { d =>
                d.select(BALL_ID)
                assert(d.status.startsWith("Remapping is paused"), d.status)
                assert(d.areRowsEnabled)
                turn(d, false)
                def assertOff()(using munit.Location): Unit = {
                    assertEquals(d.status, TURNED_OFF)
                    assert(!d.isChoiceEnabled)
                    assert(!d.isClearEnabled)
                    assert(onEdt(d.d.ForTests.combosEnabled.forall(!_)))
                }
                assertOff()
                // Its mapping is kept
                assertEquals(d.choice, Some(OWN))
                assertEquals(d.rows, Seq("Middle", "", "Left", "", ""))
                // The others are changed
                d.select(MOUSE_ID)
                assertEquals(d.status, APPLY_TEXT)
                assert(d.isChoiceEnabled)
                d.select(BALL_ID)
                assertOff()
                turn(d, true)
                assert(d.status.startsWith("Remapping is paused"), d.status)
                assert(d.isChoiceEnabled && d.areRowsEnabled)
                turn(d, false)
                Settings.store()
                assertEquals(storedDevices, List(section(BALL_ID), "remap=own", "left=Middle", "middle=Left", "scroll=false"))
            }
        }
    }

    test("an error of a device turned off does not hold back the changes of the others") {
        withFiles(DataID.LR, ON, Nil) {
            withDialog() { d =>
                d.select(BALL_ID)
                d.choose(OWN)
                d.set(left, to(right))
                assertEquals(d.status, "No Left button")
                assert(!d.applyEnabled)
                turn(d, false)
                assertEquals(d.status, TURNED_OFF)
                assert(d.applyEnabled)
                turn(d, true)
                assertEquals(d.status, "No Left button")
                assert(!d.applyEnabled)
            }
        }
    }

    test("why the mapping of a device turned on does not work is told on both tabs") {
        val HINT = "Changes are applied and saved at once"
        def check(common: List[String], lines: String*)(apply: Driver => Unit)(inList: String, inRemap: String)
                 (using munit.Location): Unit =
            withFiles(DataID.LR, common, section(BALL_ID) +: lines) {
                withDialog() { d =>
                    d.select(BALL_ID)
                    turn(d, false)
                    apply(d)
                    assertEquals(d.status, TURNED_OFF)
                    assertEquals(d.listStatus, HINT)
                    turn(d, true)
                    for (text <- Seq(inList, inRemap)) assertNotEquals(Locale.convLang(DataID.Japanese, text), text)
                    assertEquals(d.status, inRemap)
                    assertEquals(d.listStatus, inList)
                    turn(d, false)
                    assertEquals(d.listStatus, HINT)
                }
            }
        // Applied while it is off
        withFiles(DataID.LR, ON, Nil) {
            withDialog() { d =>
                d.select(BALL_ID)
                d.choose(OWN)
                d.set(left, to(right))
                turn(d, false)
                assert(d.apply())
                turn(d, true)
                assertEquals(d.listStatus, "The mapping of a device is paused: No Left button")
                assertEquals(d.status, "Remapping is paused: No Left button")
            }
        }
        for ((target, missing) <- Seq("left=Right" -> "No Left button", "right=Left" -> "No Right button"))
            check(List("enabled=false"), "remap=own", target) { d =>
                d.setEnabled(true)
                assert(d.apply())
            }(s"The mapping of a device is paused: $missing", s"Remapping is paused: $missing")
        check(ON, "remap=own", "left=Disabled", "right=Disabled")(_ => ())(
            "The mapping of a device is paused: No Left or Right button", "Remapping is paused: No Left or Right button")
        check(ON, "remap=own", "right=Midle")(_ => ())(
            "The mapping of a device is paused: The settings file contains invalid settings",
            "The settings file contains invalid settings: this device is not remapped")
        // Nothing is remapped
        check(List("enabled=false"), "remap=own", "left=Right")(_ => ())(HINT, APPLY_TEXT)
    }

    test("the texts are changed with the language, the dialog as wide whatever is shown") {
        withFiles(DataID.LR, ON, ballOwn) {
            withDialog(lang = DataID.Japanese) { d =>
                val width = d.width
                assertEquals(d.devices.head, "共通のリマップ")
                d.select(BALL_ID)
                d.d.retextLater()
                d.pump()
                assertEquals(d.choice, Some(OWN))
                assertEquals(d.rows, Seq("", "中", "右", "", ""))
                assertEquals(d.width, width)
            }
        }
    }

    test("the last device used while the other tab was shown is told in the width there is") {
        withFiles(DataID.LR, ON, Nil) {
            disconnect(MOUSE)
            connectNamed(MOUSE, Some(MOUSE_ID), "Wireless" + "-" * 100 + "Receiver")
            for (lang <- Seq(DataID.English, DataID.Japanese)) {
                def toldOn(tab: Tab): (String, String) = {
                    var told = ("", "")
                    withDialog(tab, lang) { d =>
                        def use(device: Long): String = {
                            d.selectTab(tab)
                            moveOf(d, device)
                            d.selectTab(Tab.Remapping)
                            d.lastUsed
                        }
                        val short = use(BALL)
                        told = (short, use(MOUSE))
                    }
                    told
                }
                val (short, long) = toldOn(Tab.Devices)
                assert(short.endsWith(": Track & Ball"), short)
                assert(long.contains("…"), long)
                assert(long.length > 40, long)
                assertEquals(toldOn(Tab.Remapping), (short, long))
            }
        }
    }

    test("the dialog is as wide in a language chosen later as opened in it") {
        withFiles(DataID.LR, ON, Nil) {
            def long(msg: String) = if (msg.startsWith("Invalid remapping")) msg + "x" * 60 else msg
            var width = 0
            withDialog(conv = Some(long))(d => width = d.width)
            var conv: String => String = identity
            withDialog(conv = Some(msg => conv(msg))) { d =>
                assert(d.width < width)
                conv = long
                d.d.retextLater()
                d.pump()
                assertEquals(d.width, width)
            }
        }
    }

    test("an error is told no more once nothing is left to be saved, or the file was written") {
        withFiles(DataID.LR, Nil, Nil) {
            withBoxes() { _ =>
                withDialog() { d =>
                    setSettingsReadOnly(true)
                    // Changed back
                    d.setEnabled(true)
                    d.set(x1, to(right))
                    assert(!d.apply())
                    assertEquals(d.status, NOT_SAVED)
                    d.set(x1, Remap.Target.NoChange)
                    assertEquals(d.status, NOT_SAVED)
                    d.setEnabled(false)
                    assert(!d.isDirty)
                    assertEquals(d.status, APPLY_TEXT)
                    d.select(BALL_ID)
                    d.setEnabled(true)
                    d.choose(OFF)
                    assert(!d.apply())
                    // Switched off and on again by the other tab: as stored, but nothing was written
                    d.selectTab(Tab.Devices)
                    for (isOn <- Seq(false, true)) {
                        d.flip(BALL_ID)
                        assertEquals(d.listed.head._2, isOn)
                        assertEquals(d.status, NOT_SAVED)
                    }
                    // Not applied yet, but the file can be written: by the other tab
                    setSettingsReadOnly(false)
                    d.flip(BALL_ID)
                    assertEquals(storedDevices, List(section(BALL_ID), "scroll=false"))
                    assert(d.isDirty)
                    assertEquals(d.status, TURNED_OFF)
                }
            }
        }
    }

    test("the device selected and its card are kept while the dialog is closed") {
        withFiles(DataID.LR, ON, Nil) {
            withDialog() { d =>
                // Nothing set for any device: RawInput is not received while the dialog is closed
                for (isRetexted <- Seq(false, true)) {
                    d.select(MOUSE_ID)
                    val before = Seq(BALL_ID, MOUSE_ID).map(d.cardOf)
                    assert(Devices.ForTests.isChangeTold)
                    d.close()
                    assert(!Devices.ForTests.isChangeTold)
                    if (isRetexted) {
                        d.d.retextLater()
                        d.pump()
                    }
                    d.open()
                    assertEquals(d.selected, Some(MOUSE_ID))
                    assert(d.choice.isDefined)
                    for ((id, card) <- Seq(BALL_ID, MOUSE_ID).zip(before)) assert(d.cardOf(id) eq card)
                }
            }
            assert(!Devices.ForTests.isChangeTold)
        }
    }

    test("an error of a device not shown is told with its name, whole in the tooltip if it is shortened") {
        withFiles(DataID.LR, ON, Nil) {
            val longName = "Wireless" + "-" * 100 + "Receiver"
            disconnect(MOUSE)
            connectNamed(MOUSE, Some(MOUSE_ID), longName)
            withDialog() { d =>
                def error(id: String): (String, Option[String]) = {
                    d.select(id)
                    d.choose(OWN)
                    d.set(left, to(right))
                    assertEquals(d.status, "No Left button")
                    assertEquals(d.statusTip, None)
                    d.selectCommon()
                    val told = (d.status, d.statusTip)
                    d.select(id)
                    d.choose(Remap.Choice.Common)
                    assertEquals(d.status, APPLY_TEXT)
                    assertEquals(d.statusTip, None)
                    told
                }
                assertEquals(error(BALL_ID), ("Track & Ball: No Left button", None))
                val (shown, whole) = error(MOUSE_ID)
                assert(shown.contains("…"), shown)
                assert(shown.endsWith(": No Left button"), shown)
                assert(whole.exists(_.contains(s"$longName: No Left button")), whole)
            }
        }
    }

    test("each of the devices listed with the same shortened name can be selected and edited") {
        withFiles(DataID.LR, ON, Nil) {
            // Told apart by the middle of the ID only, which is left out
            def idOf(n: Int) = """HID\VID_0003&PID_000""" + n + "&REV_0100" + "&MI_01&Col01" * 5
            val ids = Seq(idOf(1), idOf(2))
            for ((device, id) <- Seq(BALL, MOUSE).zip(ids)) {
                disconnect(device)
                connectNamed(device, Some(id), "2.4G Wireless Receiver with a Long Name")
            }
            withDialog() { d =>
                val shown = d.devices
                assertEquals(shown.length, 3)
                assert(shown(1).contains("…"), shown)
                assertEquals(shown(1), shown(2))
                // From the common mapping, and from one to the other
                for (id <- ids.reverse ++ ids.reverse) {
                    d.select(id)
                    assertEquals(d.selected, Some(id))
                    assert(d.deviceTip.exists(_.contains(id.replace("&", "&amp;"))), d.deviceTip)
                }
                d.select(ids(1))
                d.choose(OWN)
                d.set(x1, to(right))
                // Shown again with the one selected
                moveOf(d, BALL)
                assertEquals(d.selected, Some(ids(1)))
                assertEquals(d.rows, Seq("", "", "", "Right", ""))
                d.select(ids(0))
                assertEquals(d.choice, Some(Remap.Choice.Common))
                assertEquals(d.rows, Seq("", "", "", "", ""))
                d.select(ids(1))
                assertEquals(d.choice, Some(OWN))
                assert(d.apply())
                assertEquals(storedDevices.filter(_.startsWith("[")), List(section(ids(1))))
            }
        }
    }

    // By a key, or the device removed: the mouse does not leave what the tooltip is of
    test("the tooltip ends when the tab, the devices listed or the device selected change") {
        withFiles(DataID.LR, ON, ballOwn) {
            disconnect(MOUSE)
            connectNamed(MOUSE, Some(MOUSE_ID), "Wireless" + "-" * 100 + "Receiver")
            withDialog(Tab.Devices) { d =>
                val t = d.d.ForTests
                def labelIn(c: Component): JComponent =
                    onEdt(all(c).collectFirst { case l: ShortLabel if l.isShowing || l.getToolTipText != null => l }.get)

                ToolTips.assertEnds(d.d.frame, labelIn(d.cardOf(MOUSE_ID)))(t.selectTab(Tab.Remapping))
                d.selectTab(Tab.Devices)
                ToolTips.assertEnds(d.d.frame, labelIn(d.cardOf(MOUSE_ID))) {
                    disconnect(MOUSE)
                    t.refresh()
                    assertEquals(t.list.ForTests.ids, Seq(BALL_ID))
                }
                connect(MOUSE, MOUSE_ID)
                d.selectTab(Tab.Remapping)
                moveOf(d, MOUSE)
                ToolTips.assertEnds(d.d.frame, labelIn(d.d.frame.getContentPane.getComponent(0).asInstanceOf[JTabbedPane]
                                                       .getComponentAt(Tab.Remapping.ordinal)))(t.selectDevice(Some(BALL_ID)))
            }
        }
    }

    // The mouse stays on it: the tooltip would tell the device before
    private def withLongNames(test: Driver => Unit): Unit =
        withFiles(DataID.LR, ON, Nil) {
            for ((device, id) <- Seq(BALL -> BALL_ID, MOUSE -> MOUSE_ID)) {
                disconnect(device)
                connectNamed(device, Some(id), s"Wireless $device" + "-" * 100 + "Receiver")
            }
            withDialog()(test)
        }

    test("the tooltip of the box of the devices ends when another device is selected") {
        withLongNames { d =>
            d.select(BALL_ID)
            val box = onEdt(all(d.d.frame).collectFirst {
                case c: PlainComboBox[?] if c.getToolTipText != null => c
            }.get)
            ToolTips.assertEnds(d.d.frame, box)(d.d.ForTests.selectDevice(Some(MOUSE_ID)))
            assert(d.deviceTip.exists(_.contains(s"Wireless $MOUSE")), d.deviceTip)
        }
    }

    test("the tooltip of the last device used ends when another one is used") {
        withLongNames { d =>
            moveOf(d, BALL)
            val label = onEdt(all(d.d.frame).collectFirst {
                case l: ShortLabel if l.getText.startsWith("Last used") => l
            }.get)
            ToolTips.assertEnds(d.d.frame, label) {
                queueRaw(rawOf(MOUSE, 0, 1, 1), 2000)
                deliverRaw()
                d.d.ForTests.refresh()
                assert(label.getToolTipText.contains(s"Wireless $MOUSE"), label.getToolTipText)
            }
        }
    }

    test("a mapping of the mouse of Remote Desktop in conflict with the trigger can be changed") {
        val RDP = """ROOT\RDP_MOU"""
        withFiles(DataID.Middle, List("enabled=false", "x1=Right"),
                  List(section(RDP), "remap=own", "left=Middle", "middle=Left")) {
            for (isConnected <- Seq(false, true)) {
                if (isConnected) connect(303L, RDP)
                withDialog() { d =>
                    d.setEnabled(true)
                    assert(!d.applyEnabled)
                    assert(d.status.endsWith(s": $CONFLICT"), d.status)
                    val shown = if (isConnected) RDP else s"$RDP (Not connected)"
                    assert(d.devices.contains(shown), d.devices)
                    if (isConnected) {
                        d.select(RDP)
                        d.choose(Remap.Choice.Common)
                        assert(d.apply())
                        assert(Remap.isActive)
                        // Nothing is set for it any more
                        assert(!d.devices.contains(shown), d.devices)
                    }
                }
            }
        }
    }
}
