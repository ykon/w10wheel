package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The mappings of the devices: a trackball with its own, a mouse with the common one, and what is in
// the file of the devices (Remap, DeviceSettings). As W10Wheel.NET tests it (W10Wheel.Tests,
// DeviceRemapTests.fs).

import java.nio.file.Files

import win32ex.User32Ex._

import DeviceFiles._
import Harness._
import Harness.Button._
import Harness.Decision._

class DeviceRemapSuite extends munit.FunSuite {
    private val always = RIDEV_INPUTSINK | RIDEV_DEVNOTIFY

    private def is(expected: Decision, actual: Decision)(using munit.Location): Unit = assertEquals(actual, expected)
    private def setCommon(enabled: Boolean, pairs: (Int, Remap.Target)*): Unit =
        Remap.ForTests.setConfig(Remap.Config(enabled, targets(pairs*)))
    private def setDevices(lines: String*): Unit = {
        DeviceSettings.ForTests.setLines(lines)
        Remap.devicesChanged()
    }

    // X1 a right click by the common mapping
    private def setup(trigger: String, lines: Seq[String]): Unit = {
        reset(trigger, DataID.None)
        connect(BALL, BALL_ID)
        connect(MOUSE, MOUSE_ID)
        setCommon(true, 3 -> to(1))
        setDevices(lines*)
    }

    private def assertSent(expected: List[(Button, Boolean)])(using munit.Location): Unit = {
        val sent = takeSent(expected.length, 2000) ++ takeSent(Int.MaxValue, 40)
        assertEquals(sent.flatMap(buttonOfInput), expected)
        // Back to the hook: they pass
        for (i <- sent) is(Pass, receive(i))
    }

    private def deviceMap(id: String): Remap.DeviceMap = Remap.getDevices.find(d => DeviceSettings.sameId(d.id, id)).get
    private def stopped(id: String): Option[Remap.Stopped] = deviceMap(id).stopped

    // The input

    test("RawInput is received always while a device does not use the common mapping, only when a mapping works") {
        reset(DataID.LR, DataID.None)
        connect(BALL, BALL_ID)
        setCommon(true, 3 -> to(1))
        assertEquals(rawRegistered, RIDEV_REMOVE)
        setDevices(ballOwn*)
        assertEquals(rawRegistered, always)
        setPaused(true)
        assertEquals(rawRegistered, RIDEV_REMOVE)
        setPaused(false)
        assertEquals(rawRegistered, always)
        setCommon(false, 3 -> to(1))
        assertEquals(rawRegistered, RIDEV_REMOVE)
        setCommon(true)
        assertEquals(rawRegistered, always)
        setAdmin(false)
        Remap.devicesChanged()
        assertEquals(rawRegistered, RIDEV_REMOVE)
        // The device that is not remapped, and nothing else is
        setAdmin(true)
        setDevices(section(BALL_ID), "remap=none")
        assertEquals(rawRegistered, RIDEV_REMOVE)
        setCommon(true, 3 -> to(1))
        assertEquals(rawRegistered, always)
    }

    test("each device has its mapping, used in turn") {
        setup(DataID.None, ballOwn)
        for (t <- List(1000, 3000)) {
            is(Suppress, downBy(BALL, Right, 10, 10, t))
            is(Suppress, upBy(BALL, Right, 10, 10, t + 50))
            assertSent(List((Middle, true), (Middle, false)))
            // The common mapping: only X1
            is(Pass, downBy(MOUSE, Right, 10, 10, t + 500))
            is(Pass, upBy(MOUSE, Right, 10, 10, t + 550))
            is(Suppress, downBy(MOUSE, X1, 10, 10, t + 600))
            is(Suppress, upBy(MOUSE, X1, 10, 10, t + 650))
            assertSent(List((Right, true), (Right, false)))
            // Not mixed with the common one
            is(Pass, downBy(BALL, X1, 10, 10, t + 1000))
            is(Pass, upBy(BALL, X1, 10, 10, t + 1050))
            assertSent(Nil)
        }
    }

    test("a device not remapped, one not known, and the clicks of other software") {
        setup(DataID.None, List(section(BALL_ID), "remap=none"))
        is(Pass, downBy(BALL, X1, 10, 10, 1000))
        is(Pass, upBy(BALL, X1, 10, 10, 1050))
        // As a precision touchpad (0): the common mapping
        is(Suppress, downBy(0L, X1, 10, 10, 2000))
        is(Suppress, upBy(0L, X1, 10, 10, 2050))
        assertSent(List((Right, true), (Right, false)))
        val info = mouseInfo(10, 10, 0x10000, 1, 3000, 0)
        is(Pass, mouse(WM_XBUTTONDOWN, info))
        assertSent(Nil)
    }

    test("the up releases what the down sent, whichever device it is taken for") {
        setup(DataID.None, ballOwn)
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        assertSent(List((Right, true)))
        is(Suppress, upBy(MOUSE, Middle, 10, 10, 1200))
        assertSent(List((Right, false)))
        // The other device presses the same button meanwhile: the target held is released first
        is(Suppress, downBy(BALL, Middle, 10, 10, 2000))
        assertSent(List((Right, true)))
        is(Pass, downBy(MOUSE, Middle, 10, 10, 2200))
        assertSent(List((Right, false)))
        is(Pass, upBy(MOUSE, Middle, 10, 10, 2300))
    }

    test("a click held back by the double trigger is resent by the mapping of its device") {
        setup(DataID.LR, List(section(BALL_ID), "remap=own", "left=Right", "right=Left"))
        // By a move, of the other one too
        is(Suppress, downBy(BALL, Left, 10, 10, 1000))
        is(Suppress, moveBy(MOUSE, (11, 10), (1, 0), 1010))
        assertSent(List((Right, true)))
        is(Suppress, upBy(BALL, Left, 10, 10, 1400))
        assertSent(List((Right, false)))
        // By the timeout
        is(Suppress, downBy(BALL, Left, 10, 10, 2000))
        assert(waitTimesOut())
        assertSent(List((Right, true)))
        is(Suppress, upBy(BALL, Left, 10, 10, 2400))
        assertSent(List((Right, false)))
        // The whole click
        is(Suppress, downBy(BALL, Left, 10, 10, 3000))
        is(Suppress, upBy(BALL, Left, 10, 10, 3050))
        assertSent(List((Right, true), (Right, false)))
        is(Suppress, downBy(MOUSE, Left, 10, 10, 4000))
        is(Suppress, upBy(MOUSE, Left, 10, 10, 4050))
        assertSent(List((Left, true), (Left, false)))
        // Its up elsewhere
        is(Suppress, downBy(BALL, Left, 10, 10, 5000))
        is(Suppress, upBy(BALL, Left, 12, 10, 5050))
        assertSent(List((Right, true), (Right, false)))
    }

    test("a click held back follows the mapping applied meanwhile") {
        setup(DataID.LR, List(section(BALL_ID), "remap=own", "left=Right", "right=Left"))
        is(Suppress, downBy(BALL, Left, 10, 10, 1000))
        setDevices(section(BALL_ID), "remap=own", "left=Middle", "x1=Left")
        assert(waitTimesOut())
        assertSent(List((Middle, true)))
        // Sent: what was sent is released, whatever the mapping is
        setDevices()
        assertSent(List((Middle, false)))
        is(Suppress, upBy(BALL, Left, 10, 10, 1400))
        assertSent(Nil)
    }

    test("a click held back follows the mapping turned on meanwhile in the dialog") {
        setup("LRTrigger", List(section(BALL_ID), "remap=own", "left=Right", "right=Left"))
        setCommon(false)
        Devices.setShown(true)
        is(Suppress, downBy(BALL, Left, 10, 10, 1000))
        setCommon(true)
        is(Suppress, upBy(BALL, Left, 10, 10, 1050))
        assertSent(List((Right, true), (Right, false)))
        Devices.setShown(false)
    }

    test("the click of a drag trigger is resent by the mapping of its device") {
        setup(DataID.MiddleDrag, ballOwn)
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        assert(isScrolling)
        is(Suppress, upBy(BALL, Middle, 10, 10, 1100))
        assertSent(List((Right, true), (Right, false)))
        is(Suppress, downBy(MOUSE, Middle, 10, 10, 2000))
        is(Suppress, upBy(MOUSE, Middle, 10, 10, 2100))
        assertSent(List((Middle, true), (Middle, false)))
    }

    test("the moves are not held back for the mappings only") {
        setup(DataID.LR, ballOwn)
        is(Suppress, downBy(MOUSE, Left, 10, 10, 1000))
        // In the hook, before its input: the wait ends
        is(Suppress, move(20, 10, 1020))
        assertSent(List((Left, true)))
        is(Pass, upBy(MOUSE, Left, 20, 10, 1400))
    }

    test("a device removed releases what its mapping holds") {
        setup(DataID.None, ballOwn)
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        assertSent(List((Right, true)))
        disconnect(BALL)
        assertSent(List((Right, false)))
        connect(BALL, BALL_ID)
        is(Suppress, downBy(BALL, Middle, 10, 10, 2000))
        is(Suppress, upBy(BALL, Middle, 10, 10, 2100))
        assertSent(List((Right, true), (Right, false)))
    }

    test("with RawInput that cannot be registered, all the devices have the common mapping") {
        reset(DataID.None, DataID.None)
        rawInputFails = true
        setCommon(true, 3 -> to(1))
        setDevices(ballOwn*)
        is(Suppress, down(X1, 10, 10, 1000))
        is(Suppress, up(X1, 10, 10, 1050))
        assertSent(List((Right, true), (Right, false)))
        is(Pass, down(Middle, 10, 10, 2000))
        is(Pass, up(Middle, 10, 10, 2050))
    }

    test("a device not used for scrolling is remapped too") {
        setup(DataID.Middle, List(section(MOUSE_ID), "scroll=false", "remap=own", "middle=X1"))
        is(Suppress, downBy(MOUSE, Middle, 10, 10, 1000))
        assert(!isScrolling)
        is(Suppress, upBy(MOUSE, Middle, 10, 10, 1100))
        assertSent(List((X1, true), (X1, false)))
        is(Suppress, downBy(BALL, Middle, 10, 10, 2000))
        assert(isScrolling)
        // Dropped, not remapped
        is(Suppress, downBy(MOUSE, Middle, 10, 10, 2100))
        is(Suppress, upBy(MOUSE, Middle, 10, 10, 2150))
        is(Suppress, upBy(BALL, Middle, 10, 10, 2900))
        assert(!isScrolling)
        assertSent(Nil)
    }

    // The conflicts with the trigger

    test("a trigger that takes the left button of a device stops only its mapping") {
        // The ball: Middle is its left button
        setup(DataID.None, List(section(BALL_ID), "remap=own", "left=Middle", "middle=Left"))
        is(Suppress, downBy(BALL, Left, 10, 10, 1000))
        assertSent(List((Middle, true)))
        Context.ForTests.setTrigger(DataID.Middle)
        // What it holds is released, and its up dropped
        assertSent(List((Middle, false)))
        is(Suppress, upBy(BALL, Left, 10, 10, 1100))
        assertSent(Nil)
        assertEquals(stopped(BALL_ID), Some(Remap.Stopped.ByTrigger(2)))
        assertEquals(Remap.getPausedMessage, None)
        assert(Remap.isActive)
        is(Pass, downBy(BALL, Left, 10, 10, 2000))
        is(Pass, upBy(BALL, Left, 10, 10, 2100))
        is(Suppress, downBy(MOUSE, X1, 10, 10, 2200))
        is(Suppress, upBy(MOUSE, X1, 10, 10, 2300))
        assertSent(List((Right, true), (Right, false)))
        Context.ForTests.setTrigger(DataID.LR)
        assertEquals(stopped(BALL_ID), None)
    }

    test("the common mapping stopped by the trigger does not stop that of a device") {
        setup(DataID.LR, ballOwn)
        setCommon(true, 0 -> to(3), 3 -> to(0))
        Context.ForTests.setTrigger(DataID.X1)
        assert(Remap.isSuspendedByTriggerConflict)
        assertEquals(stopped(BALL_ID), None)
        is(Pass, downBy(MOUSE, Left, 10, 10, 1000))
        is(Pass, upBy(MOUSE, Left, 10, 10, 1100))
        is(Suppress, downBy(BALL, Middle, 10, 10, 2000))
        is(Suppress, upBy(BALL, Middle, 10, 10, 2100))
        assertSent(List((Right, true), (Right, false)))
    }

    test("the button of the trigger is left to a device not used for scrolling") {
        setup(DataID.Middle, List(section(BALL_ID), "scroll=false", "remap=own", "left=Middle", "middle=Left"))
        assertEquals(stopped(BALL_ID), None)
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        assertSent(List((Left, true)))
        // Used for scrolling again
        Context.ForTests.setDeviceScroll(BALL_ID, true)
        assertSent(List((Left, false)))
        assertEquals(stopped(BALL_ID), Some(Remap.Stopped.ByTrigger(2)))
        Context.ForTests.setDeviceScroll(BALL_ID, false)
        assertEquals(stopped(BALL_ID), None)
        // The common mapping: always without the button of the trigger
        setDevices(section(BALL_ID), "scroll=false")
        Context.ForTests.setTrigger(DataID.LR)
        setCommon(true, 0 -> to(2), 2 -> to(0))
        Context.ForTests.setTrigger(DataID.Middle)
        assert(Remap.isSuspendedByTriggerConflict)
        is(Pass, downBy(BALL, Left, 10, 10, 5000))
        is(Pass, upBy(BALL, Left, 10, 10, 5100))
    }

    // The file

    private def own(id: String, pairs: (Int, Remap.Target)*) = Remap.DeviceChange(id, Remap.Choice.Own, targets(pairs*))
    private def choose(id: String, choice: Remap.Choice) = Remap.DeviceChange(id, choice, targets())
    private def ok(res: Either[Remap.ApplyError, Unit])(using munit.Location): Unit = assertEquals(res, scala.util.Right(()))

    test("the mapping of a device is read, any case, the last one of a name") {
        withFiles(DataID.LR, List("enabled=true"),
                  List(section(BALL_ID), "remap=OWN", "left=right", "right=Middle", "right = LEFT", "x1=disabled", "x2=X2",
                       section(MOUSE_ID), "remap=none", "left=Right")) {
            val ball = deviceMap(BALL_ID)
            assertEquals(ball.choice, Remap.Choice.Own)
            assertEquals(ball.targets, targets(0 -> to(1), 1 -> to(0), 3 -> Remap.Target.Disabled))
            assert(ball.isActive)
            val mouse = deviceMap(MOUSE_ID)
            assertEquals(mouse.choice, Remap.Choice.Off)
            assertEquals(mouse.targets, targets())
            assert(!mouse.isActive)
        }
    }

    test("a device whose settings are not valid is not remapped, the common mapping and the others are") {
        withFiles(DataID.None, List("enabled=true", "x1=Right"),
                  List(section(BALL_ID), "remap=own", "right=Midle", "middle=Right", section(MOUSE_ID), "remap=yes", "left=Right",
                       section("ID3"), "remap=own", "left=Right")) {
            assertEquals(stopped(BALL_ID), Some(Remap.Stopped.InvalidFile))
            assert(deviceMap(BALL_ID).hasInvalidValue)
            assertEquals(stopped("ID3"), Some(Remap.Stopped.InvalidFile))
            assert(!deviceMap("ID3").hasInvalidValue)
            // The choice not valid: as if not set
            assertEquals(Remap.getDevices.length, 2)
            is(Pass, downBy(BALL, Middle, 10, 10, 1000))
            is(Pass, upBy(BALL, Middle, 10, 10, 1050))
            is(Pass, downBy(BALL, X1, 10, 10, 1100))
            is(Pass, upBy(BALL, X1, 10, 10, 1150))
            is(Suppress, downBy(MOUSE, X1, 10, 10, 2000))
            is(Suppress, upBy(MOUSE, X1, 10, 10, 2050))
            assertSent(List((Right, true), (Right, false)))
        }
    }

    test("Left and Right are not looked for in the file while remapping is off") {
        withFiles(DataID.None, Nil, List(section(BALL_ID), "remap=own", "left=Right")) {
            assertEquals(stopped(BALL_ID), None)
            // Turned on: all are looked at
            val config = Remap.Config(true, targets())
            assertEquals(Remap.validateChanges(config, Nil).toList, List((Some(BALL_ID), "No Left button")))
            assert(Remap(config, Nil).isLeft)
            assert(!Files.exists(Remap.getFilePath))
            ok(Remap(config, List(own(BALL_ID, 0 -> to(1), 1 -> to(0)))))
            assert(deviceMap(BALL_ID).isActive)
        }
    }

    test("only the changes of a mapping are written") {
        val others = List(section("ID3"), "remap=own", "left=what", "new=1", "")
        withFiles(DataID.LR, List("enabled=true", "x1=Right"),
                  others ++ List(section(BALL_ID), "scroll=false", "x2=what", "new=2")) {
            val common = linesOf(Remap.getFilePath)
            val config = Remap.getConfig
            ok(Remap(config, List(own(BALL_ID, 1 -> to(2), 2 -> to(1), 3 -> to(3)), own(MOUSE_ID))))
            assertEquals(devicesFile, others ++ List(section(BALL_ID), "scroll=false", "new=2", "remap=own", "right=Middle",
                                                     "middle=Right", "", section(MOUSE_ID), "remap=own"))
            // The common one has not changed: not written
            assertEquals(linesOf(Remap.getFilePath), common)
            // No own mapping any more: its targets are not kept
            ok(Remap(config, List(choose(BALL_ID, Remap.Choice.Off), choose(MOUSE_ID, Remap.Choice.Common))))
            assertEquals(devicesFile, others ++ List(section(BALL_ID), "scroll=false", "new=2", "remap=none"))
            // As read at a start
            val before = Remap.getDevices
            Remap.load()
            Context.loadDevices()
            assertEquals(Remap.getDevices, before)
        }
    }

    test("the file is deleted when no device is set any more") {
        withFiles(DataID.LR, Nil, ballOwn) {
            ok(Remap(Remap.getConfig, List(choose(BALL_ID, Remap.Choice.Common))))
            assert(!Files.exists(devicesPath))
            assert(Remap.getDevices.isEmpty)
        }
    }

    test("a switch of a device keeps its mapping, and a mapping its switch") {
        withFiles(DataID.LR, List("enabled=true"), ballOwn) {
            Context.ForTests.setDeviceScroll(BALL_ID, false)
            DeviceSettings.store()
            assertEquals(devicesFile, section(BALL_ID) :: "scroll=false" :: ballOwn.tail)
            ok(Remap(Remap.getConfig, List(choose(BALL_ID, Remap.Choice.Off))))
            assert(DeviceSettings.isExcluded(BALL_ID))
            assertEquals(devicesFile, List(section(BALL_ID), "scroll=false", "remap=none"))
        }
    }

    test("nothing is applied if the file of the devices cannot be written") {
        withFiles(DataID.LR, List("enabled=false"), ballOwn) {
            setReadOnly(devicesPath, true)
            val before = linesOf(Remap.getFilePath)
            Remap(Remap.Config(true, targets(3 -> to(1))), List(own(BALL_ID, 2 -> to(3)))) match {
                case scala.util.Left(Remap.ApplyError.DevicesNotStored(_)) => ()
                case res => fail(s"$res")
            }
            assert(!Remap.getConfig.enabled)
            assertEquals(deviceMap(BALL_ID).targets, targets(1 -> to(2), 2 -> to(1)))
            assertEquals(linesOf(Remap.getFilePath), before)
            setReadOnly(devicesPath, false)
            ok(Remap(Remap.getConfig.copy(enabled = true), Nil))
            assert(Remap.getConfig.enabled)
        }
    }

    test("if only the common mapping cannot be written, those of the devices are used with it as it was") {
        withFiles(DataID.LR, List("enabled=true", "x1=Right"), Nil) {
            setReadOnly(Remap.getFilePath, true)
            val off = Remap.Config(false, targets())
            // To be turned off, with a mapping valid only then
            Remap(off, List(own(BALL_ID, 0 -> to(1)), own(MOUSE_ID, 3 -> to(2)))) match {
                case scala.util.Left(Remap.ApplyError.CommonNotStored(_, true)) => ()
                case res => fail(s"$res")
            }
            assert(Remap.getConfig.enabled)
            assertEquals(Remap.getConfig.targets(3), to(1))
            // By the same rules as at a load
            assertEquals(stopped(BALL_ID), Some(Remap.Stopped.InvalidFile))
            assert(deviceMap(MOUSE_ID).isActive)
            assert(devicesFile.contains("left=Right"))
            // Only the common one: nothing applied
            Remap(off, Nil) match {
                case scala.util.Left(Remap.ApplyError.CommonNotStored(_, false)) => ()
                case res => fail(s"$res")
            }
            // The common one as it was after all
            ok(Remap(Remap.getConfig, List(choose(BALL_ID, Remap.Choice.Off))))
        }
    }

    test("the devices are not written if their file could not be read") {
        withFiles(DataID.LR, Nil, ballOwn) {
            locked(devicesPath) {
                Context.loadDevices()
                assert(!DeviceSettings.isLoaded)
                assert(Remap.getDevices.isEmpty)
                ok(Remap(Remap.getConfig.copy(enabled = true), Nil))
                Remap(Remap.getConfig, List(choose(MOUSE_ID, Remap.Choice.Off))) match {
                    case scala.util.Left(Remap.ApplyError.DevicesNotStored(_)) => ()
                    case res => fail(s"$res")
                }
            }
        }
    }

    test("what stops the changes is found for each device, not what was not changed") {
        withFiles(DataID.LR, List("enabled=true", "left=X1", "x1=Left"),
                  List(section(BALL_ID), "remap=own", "left=Middle", "middle=Left", section("ID3"), "remap=own", "left=what")) {
            Context.ForTests.setTrigger(DataID.Middle)
            def check(enabled: Boolean, common: Vector[Remap.Target], changes: Remap.DeviceChange*)
                     (expected: (Option[String], String)*)(using munit.Location): Unit =
                assertEquals(Remap.validateChanges(Remap.Config(enabled, common), changes).toList, expected.toList)
            val common = Remap.getConfig.targets
            // The ball is stopped, not changed
            check(true, common, own(MOUSE_ID, 3 -> to(1)))()
            check(true, common, own(MOUSE_ID, 0 -> to(1)))(Some(MOUSE_ID) -> "No Left button")
            check(true, targets(0 -> to(1)), own(BALL_ID, 0 -> to(2), 2 -> to(0)))(
                None -> "No Left button", Some(BALL_ID) -> "Middle Button conflicts with the trigger")
            check(false, targets(0 -> to(1)), own(BALL_ID, 0 -> to(2)))()
            // The common one stopped, not changed either
            Context.ForTests.setTrigger(DataID.X1)
            assert(Remap.isSuspendedByTriggerConflict)
            check(true, common, own(MOUSE_ID, 2 -> to(1)))()
            // Turned on: all but the one not valid
            ok(Remap(Remap.getConfig.copy(enabled = false), Nil))
            check(true, common)(None -> "X1 Button conflicts with the trigger")
            Context.ForTests.setTrigger(DataID.Middle)
            check(true, common)(Some(BALL_ID) -> "Middle Button conflicts with the trigger")
            check(true, common, choose(BALL_ID, Remap.Choice.Off))()
        }
    }

    test("with no mapping working, the trigger of another device ends the scroll mode of one removed") {
        // The mapping of the device is suspended by the trigger, the common one is empty: RawInput is
        // not received always, no device is told apart, and no input is dropped
        for ((trigger, button, name) <- List((DataID.Middle, Middle, "middle"), (DataID.X1, X1, "x1"))) {
            setup(trigger, List(section(BALL_ID), "remap=own", "left=" + name, name + "=Left"))
            setCommon(true)
            assert(stopped(BALL_ID).isDefined)
            assertEquals(rawRegistered, RIDEV_REMOVE)
            is(Suppress, downBy(BALL, button, 10, 10, 1000))
            assert(Context.isScrollMode)
            disconnect(BALL)
            assert(Context.isScrollMode)
            is(Suppress, downBy(MOUSE, button, 10, 10, 3000))
            assert(!Context.isScrollMode)
            is(Suppress, upBy(MOUSE, button, 10, 10, 3100))
            is(Pass, moveBy(MOUSE, (20, 20), (10, 10), 3200))
        }
    }
}
