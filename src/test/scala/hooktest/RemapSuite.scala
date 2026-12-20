package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The remapping of the buttons (Remap, Windows.applyDirectRemap, the resends as their targets), as
// W10Wheel.NET tests it (W10Wheel.Tests, RemapTests.fs). The code as it is. The dialog is made on
// the Swing thread, not shown.

import java.nio.file.{ Files, Path }
import javax.swing.SwingUtilities

import com.sun.jna.platform.win32.{ Kernel32, Win32VK, WinBase, WinNT }
import com.sun.jna.platform.win32.WinUser.INPUT

import win32ex.User32Ex._

import Harness._
import Harness.Button._
import Harness.Decision._

class RemapSuite extends munit.FunSuite {
    import Remap.Target

    private def notScrolling(): Unit = assert(!isScrolling, "not scrolling")

    // Scroll mode starts in the hook (the LR trigger's too): at once
    private def scrolling(): Unit = assert(isScrolling, "scrolling")

    // The LR trigger's wait times out (its timer ticks): its down resent
    private def waitTimesOut(): Unit = assert(Harness.waitTimesOut(), "a wait timed out")

    private def sentInputs(count: Int): List[INPUT] = takeSent(count, 1000)

    private def buttonsOf(inputs: List[INPUT]): List[(Button, Boolean)] = inputs.flatMap(buttonOfInput)

    private def sentButtons(count: Int): List[(Button, Boolean)] = buttonsOf(sentInputs(count))

    private def receiveAll(inputs: List[INPUT]): Unit = inputs.foreach(i => assertEquals(receive(i), Pass))

    private def mkTargets(pairs: (Int, Target)*): Vector[Target] = {
        val m = pairs.toMap
        Vector.tabulate(Remap.BUTTON_COUNT)(i => m.getOrElse(i, Target.NoChange))
    }

    private def setRemap(enabled: Boolean, pairs: (Int, Target)*): Unit =
        Remap.ForTests.setConfig(Remap.Config(enabled, mkTargets(pairs*)))

    private def remapPath: Path = Remap.getFilePath

    private def cleanRemapFile(): Unit = {
        val f = remapPath.toFile
        if (f.exists) {
            f.setWritable(true)
            f.delete()
        }
    }

    // The file opened by another program that shares nothing: it cannot be read
    private def locked[T](path: Path)(f: => T): T = {
        val k32 = Kernel32.INSTANCE
        val h = k32.CreateFile(path.toString, WinNT.GENERIC_READ, 0, null, WinNT.OPEN_EXISTING,
                               WinNT.FILE_ATTRIBUTE_NORMAL, null)
        assert(h != WinBase.INVALID_HANDLE_VALUE, s"not opened: $path")
        try f finally k32.CloseHandle(h)
    }

    // On the Swing thread, its exception thrown again here
    private def onEdt(f: => Unit): Unit = {
        try SwingUtilities.invokeAndWait(() => f)
        catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
    }

    // What has been posted to the Swing thread (refreshLater, retextLater) done
    private def flushEdt(): Unit = onEdt(())

    test("remap target texts do not translate the trigger names") {
        // The Middle trigger's name stays English in the trigger list
        assertEquals(Locale.convLang(DataID.Japanese, "Middle"), "Middle")
        assertEquals(Locale.convRemapTarget(DataID.Japanese, "Middle"), "中")
        assertEquals(Locale.convRemapTarget(DataID.Japanese, "Left"), "左")
        assertEquals(Locale.convRemapTarget(DataID.Japanese, "Right"), "右")
        assertEquals(Locale.convRemapTarget(DataID.Japanese, "X1 (Back)"), "X1 (戻る)")
        assertEquals(Locale.convRemapTarget(DataID.English, "Middle"), "Middle")
    }

    test("validation requires Left and Right buttons to be assigned") {
        Remap.ForTests.reset()
        assertEquals(Remap.validate(mkTargets()), None)
        assertEquals(Remap.validate(mkTargets(1 -> Target.Button(2), 2 -> Target.Button(1))), None)
        assertEquals(Remap.validate(mkTargets(1 -> Target.Disabled, 3 -> Target.Button(1))), None)
        assertEquals(Remap.validate(mkTargets(0 -> Target.Disabled, 4 -> Target.Button(0))), None)
        assertEquals(Remap.validate(mkTargets(0 -> Target.Button(0), 1 -> Target.Button(1))), None)

        assertEquals(Remap.validate(mkTargets(0 -> Target.Button(2))), Some("No Left button"))
        assertEquals(Remap.validate(mkTargets(1 -> Target.Button(2))), Some("No Right button"))
        assertEquals(Remap.validate(mkTargets(1 -> Target.Disabled)), Some("No Right button"))
        assertEquals(Remap.validate(mkTargets(0 -> Target.Disabled, 1 -> Target.Disabled)), Some("No Left or Right button"))

        // The single scroll triggers take their button: only that button giving Left or Right is
        // invalid
        val leftViaMiddle = mkTargets(0 -> Target.Disabled, 2 -> Target.Button(0))
        val rightViaX1 = mkTargets(1 -> Target.Disabled, 3 -> Target.Button(1))
        val leftViaX2 = mkTargets(0 -> Target.Disabled, 4 -> Target.Button(0))
        val leftViaX1 = mkTargets(0 -> Target.Disabled, 3 -> Target.Button(0))
        assertEquals(Remap.validateForTrigger(MiddleTrigger, leftViaMiddle), Some("Middle Button conflicts with the trigger"))
        assertEquals(Remap.validateForTrigger(X1Trigger, rightViaX1), Some("X1 Button conflicts with the trigger"))
        assertEquals(Remap.validateForTrigger(X2Trigger, leftViaX2), Some("X2 Button conflicts with the trigger"))
        assertEquals(Remap.validateForTrigger(MiddleTrigger, leftViaX1), None)
        assertEquals(Remap.validateForTrigger(MiddleDragTrigger, leftViaMiddle), None)
        assertEquals(Remap.validateForTrigger(LRTrigger, leftViaMiddle), None)

        // Off: Left and Right are not checked; on, they are
        val disabledBoth = Remap.Config(false, mkTargets(0 -> Target.Disabled, 1 -> Target.Disabled))
        assertEquals(Remap.validateConfig(disabledBoth), None)
        assertEquals(Remap.validateConfig(disabledBoth.copy(enabled = true)), Some("No Left or Right button"))
    }

    test("an X button that is neither X1 nor X2 is passed, not remapped as X2") {
        reset(DataID.RightDrag, DataID.None)
        setRemap(true, 4 -> Target.Disabled)
        def pass(time: Int)(using munit.Location): Unit = {
            assertEquals(xEvent(true, 3, 10, 10, time), Pass)
            assertEquals(xEvent(false, 3, 10, 10, time + 1), Pass)
        }
        pass(100)
        assertEquals(down(X2, 10, 10, 200), Suppress)
        pass(210)
        assertEquals(up(X2, 10, 10, 300), Suppress)
    }

    test("the remap file: defaults, a round trip, the errors, apart from the properties") {
        reset(DataID.RightDrag, DataID.None)
        cleanRemapFile()
        try {
            // No file: the default (off), no error, no file made
            Remap.load()
            assert(!Remap.isActive)
            assertEquals(Remap.getLoadError, None)
            assertEquals(Remap.getStoreError, None)
            assert(!Files.exists(remapPath))

            // Saved and loaded again
            val cfg = Remap.Config(true, mkTargets(1 -> Target.Button(2), 2 -> Target.Button(1), 3 -> Target.Disabled))
            assert(Remap.applyAndSave(cfg).isRight)
            assert(Files.exists(remapPath))
            Remap.ForTests.reset()
            Remap.load()
            assertEquals(Remap.getConfig, cfg)
            assert(Remap.isActive)
            assertEquals(Remap.getLoadError, None)

            // The properties loaded, reloaded and stored do not change it
            Context.loadProperties
            assert(Context.ForTests.reloadProperties())
            Context.storeProperties
            assertEquals(Remap.getConfig, cfg)

            // An invalid value or mapping: off, InvalidFile
            for (text <- Seq("enabled=true\nright=Middle\n", "enabled=true\nleft=Unknown\n", "enabled=maybe\n")) {
                Files.writeString(remapPath, text)
                Remap.load()
                assert(!Remap.isActive, text)
                assert(Remap.getLoadError.exists(_.isInstanceOf[Remap.LoadError.InvalidFile]), text)
            }

            // A file that cannot be read: off, ReadError
            locked(remapPath) {
                Remap.load()
                assert(!Remap.isActive)
                assert(Remap.getLoadError.exists(_.isInstanceOf[Remap.LoadError.ReadError]))
            }

            // A read-only file: Apply fails (not applied), and says so
            Remap.ForTests.reset()
            Files.setAttribute(remapPath, "dos:readonly", true)
            assert(Remap.applyAndSave(cfg).isLeft)
            assert(Remap.getStoreError.isDefined)
            assert(!Remap.isActive)
        }
        finally {
            cleanRemapFile()
        }
    }

    test("the file as W10Wheel.NET writes it (True, any case)") {
        reset(DataID.RightDrag, DataID.None)
        cleanRemapFile()
        try {
            Files.writeString(remapPath, "enabled=True\r\nleft=NoChange\r\nmiddle=x1\r\nright=Right\r\nx1=MIDDLE\r\nx2=Disabled\r\n")
            Remap.load()
            assertEquals(Remap.getLoadError, None)
            assertEquals(Remap.getConfig, Remap.Config(true, mkTargets(2 -> Target.Button(3), 3 -> Target.Button(2), 4 -> Target.Disabled)))
        }
        finally {
            cleanRemapFile()
        }
    }

    test("direct remapping swaps, disables, and avoids loops") {
        reset(DataID.None, DataID.None)
        setRemap(true, 1 -> Target.Button(2), 2 -> Target.Button(1), 3 -> Target.Disabled, 4 -> Target.Button(1))

        // Right -> Middle
        assertEquals(down(Right, 10, 10, 100), Suppress)
        val rDown = sentInputs(1)
        assertEquals(buttonsOf(rDown), List((Middle, true)))
        assertEquals(receive(rDown.head), Pass)
        assertEquals(up(Right, 10, 10, 120), Suppress)
        val rUp = sentInputs(1)
        assertEquals(buttonsOf(rUp), List((Middle, false)))
        assertEquals(receive(rUp.head), Pass)

        // Middle -> Right
        assertEquals(down(Middle, 10, 10, 200), Suppress)
        val mDown = sentInputs(1)
        assertEquals(buttonsOf(mDown), List((Right, true)))
        assertEquals(receive(mDown.head), Pass)
        assertEquals(up(Middle, 10, 10, 220), Suppress)
        val mUp = sentInputs(1)
        assertEquals(buttonsOf(mUp), List((Right, false)))
        assertEquals(receive(mUp.head), Pass)

        // X1 -> Disabled (nothing sent)
        assertEquals(down(X1, 10, 10, 300), Suppress)
        assertEquals(up(X1, 10, 10, 320), Suppress)
        assert(noneSent(50))

        // X2 -> Right
        assertEquals(down(X2, 10, 10, 400), Suppress)
        val x2Down = sentInputs(1)
        assertEquals(buttonsOf(x2Down), List((Right, true)))
        assertEquals(receive(x2Down.head), Pass)
        assertEquals(up(X2, 10, 10, 420), Suppress)
        val x2Up = sentInputs(1)
        assertEquals(buttonsOf(x2Up), List((Right, false)))
        assertEquals(receive(x2Up.head), Pass)
    }

    test("the up of a remapped button pressed and released at once is sent 10 ms after its down") {
        reset(DataID.None, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        val times = timesOfSends {
            assertEquals(down(X1, 10, 10, 100), Suppress)
            assertEquals(up(X1, 10, 10, 101), Suppress)
            assertEquals(sentButtons(2), List((Right, true), (Right, false)))
        }
        assertEquals(times.length, 2)
        val ms = (times(1) - times(0)) / 1e6
        assert(ms >= 10 && ms < 1000, ms)
    }

    test("applying the mapping ends the presses held as remapped") {
        // 1. Turned off while X1 -> Right is held: Right is released at once, the X1 up is dropped,
        //    and the buttons pass as before remapping
        reset(DataID.None, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        assertEquals(down(X1, 10, 10, 100), Suppress)
        assertEquals(receive(sentInputs(1).head), Pass)
        setRemap(false)
        assert(!Remap.isActive)
        val released = sentInputs(1)
        assertEquals(buttonsOf(released), List((Right, false)))
        receiveAll(released)
        assertEquals(up(X1, 10, 10, 150), Suppress)
        assert(noneSent(100))
        assertEquals(down(X1, 10, 10, 200), Pass)
        assertEquals(up(X1, 10, 10, 250), Pass)

        // 2. Another target applied while held: the old target is released, the press is not
        //    continued
        reset(DataID.None, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        assertEquals(down(X1, 10, 10, 100), Suppress)
        assertEquals(receive(sentInputs(1).head), Pass)
        setRemap(true, 3 -> Target.Button(2))
        val released2 = sentInputs(1)
        assertEquals(buttonsOf(released2), List((Right, false)))
        receiveAll(released2)
        assertEquals(up(X1, 10, 10, 150), Suppress)
        assert(noneSent(100))
        assertEquals(down(X1, 10, 10, 200), Suppress)
        assertEquals(sentButtons(1), List((Middle, true)))

        // 3. The LR trigger's resent down (Left -> Middle) held when turned off: Middle is
        //    released, the up resent for the Left up is dropped
        reset(DataID.LR, DataID.None)
        setRemap(true, 0 -> Target.Button(2), 2 -> Target.Button(0))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        waitTimesOut()
        val lDown = sentInputs(1)
        assertEquals(buttonsOf(lDown), List((Middle, true)))
        receiveAll(lDown)
        setRemap(false)
        val released3 = sentInputs(1)
        assertEquals(buttonsOf(released3), List((Middle, false)))
        receiveAll(released3)
        assertEquals(up(Left, 10, 10, 400), Suppress)
        assert(noneSent(100))

        // 4. Turned off by a trigger that conflicts (the X1 single trigger, the only Left): as Apply
        reset(DataID.None, DataID.None)
        setRemap(true, 0 -> Target.Button(3), 3 -> Target.Button(0))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        assertEquals(receive(sentInputs(1).head), Pass)
        Context.ForTests.setTrigger(DataID.X1)
        assert(Remap.isSuspendedByTriggerConflict)
        assertEquals(Remap.getPausedMessage, Some("Remapping is paused: X1 Button conflicts with the trigger"))
        val released4 = sentInputs(1)
        assertEquals(buttonsOf(released4), List((X1, false)))
        receiveAll(released4)
        assertEquals(up(Left, 10, 10, 150), Suppress)
        assert(noneSent(100))

        // 5. The LR trigger's resent down of a button not remapped (Left) held when another
        //    button's mapping is applied: not reset, the Left up passes
        reset(DataID.LR, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        waitTimesOut()
        val lDown5 = sentInputs(1)
        assertEquals(buttonsOf(lDown5), List((Left, true)))
        receiveAll(lDown5)
        setRemap(true, 3 -> Target.Button(2))
        assert(noneSent(100))
        assertEquals(up(Left, 10, 10, 400), Pass)
        assert(noneSent(100))
    }

    test("remap is inactive when not administrator, off, or for injected inputs") {
        reset(DataID.None, DataID.None)
        setRemap(true, 1 -> Target.Button(2), 2 -> Target.Button(1))

        // Not administrator: the buttons pass as they are
        setAdmin(false)
        assert(!Remap.isActive)
        assertEquals(down(Right, 10, 10, 100), Pass)
        assertEquals(up(Right, 10, 10, 120), Pass)
        assert(noneSent(50))

        // Administrator, off: as they are
        setAdmin(true)
        setRemap(false, 1 -> Target.Button(2), 2 -> Target.Button(1))
        assert(!Remap.isActive)
        assertEquals(down(Right, 10, 10, 200), Pass)
        assertEquals(up(Right, 10, 10, 220), Pass)
        assert(noneSent(50))

        // Active: the buttons of other software pass as they are
        setRemap(true, 1 -> Target.Button(2), 2 -> Target.Button(1))
        assertEquals(injected(WM_RBUTTONDOWN, 0), Pass)
        assertEquals(injected(WM_RBUTTONUP, 0), Pass)
        assert(noneSent(50))
    }

    test("RightDrag with Right and Middle swapped scrolls by a drag and remaps the click") {
        reset(DataID.RightDrag, DataID.None)
        setRemap(true, 1 -> Target.Button(2), 2 -> Target.Button(1))

        // A drag of Right scrolls, no click sent
        assertEquals(down(Right, 10, 10, 100), Suppress)
        scrolling()
        assertEquals(move(20, 10, 120), Suppress)
        assertEquals(up(Right, 20, 10, 150), Suppress)
        notScrolling()
        assert(noneSent(50))

        // Right clicked without a drag: the scroll ends, a Middle click is sent
        assertEquals(down(Right, 10, 10, 200), Suppress)
        scrolling()
        assertEquals(up(Right, 10, 10, 250), Suppress)
        notScrolling()
        val sent = sentInputs(2)
        assertEquals(buttonsOf(sent), List((Middle, true), (Middle, false)))
        assertEquals(sent.map(receive), List(Pass, Pass))

        // Middle (not the trigger) is sent as Right
        assertEquals(down(Middle, 10, 10, 300), Suppress)
        assertEquals(receive(sentInputs(1).head), Pass)
        assertEquals(up(Middle, 10, 10, 320), Suppress)
        val mUp = sentInputs(1)
        assertEquals(buttonsOf(mUp), List((Right, false)))
        assertEquals(receive(mUp.head), Pass)
    }

    test("the LR trigger resends its downs, ups and clicks as their targets") {
        reset(DataID.LR, DataID.None)
        setRemap(true, 1 -> Target.Button(2), 2 -> Target.Button(1))

        // Left and Right pressed together still scroll, no click sent
        assertEquals(down(Left, 10, 10, 100), Suppress)
        assertEquals(down(Right, 10, 10, 120), Suppress)
        scrolling()
        assertEquals(up(Left, 10, 10, 400), Suppress)
        assertEquals(up(Right, 10, 10, 420), Suppress)
        notScrolling()
        assert(noneSent(50))

        // The wait of Right timed out: Middle down resent, and Middle up for the Right up
        assertEquals(down(Right, 10, 10, 500), Suppress)
        waitTimesOut()
        val downs = sentInputs(1)
        assertEquals(buttonsOf(downs), List((Middle, true)))
        assertEquals(receive(downs.head), Pass)
        assertEquals(up(Right, 10, 10, 800), Suppress)
        val ups = sentInputs(1)
        assertEquals(buttonsOf(ups), List((Middle, false)))
        assertEquals(receive(ups.head), Pass)

        // A quick click of Right at another point (resendDownUp): Middle down and up
        assertEquals(down(Right, 10, 10, 900), Suppress)
        assertEquals(up(Right, 20, 20, 920), Suppress)
        val du = sentInputs(2)
        assertEquals(buttonsOf(du), List((Middle, true), (Middle, false)))
        assertEquals(du.map(receive), List(Pass, Pass))
    }

    test("the LR trigger with Right Disabled sends nothing for it, Right still a trigger") {
        reset(DataID.LR, DataID.None)
        setRemap(true, 1 -> Target.Disabled, 3 -> Target.Button(1))

        // Its wait timed out: nothing sent, nor for its up
        assertEquals(down(Right, 10, 10, 100), Suppress)
        waitTimesOut()
        assert(noneSent(50))
        assertEquals(up(Right, 10, 10, 400), Suppress)
        assert(noneSent(50))

        // Left and Right pressed together scroll
        assertEquals(down(Left, 10, 10, 500), Suppress)
        assertEquals(down(Right, 10, 10, 520), Suppress)
        scrolling()
    }

    test("the LR trigger with X1 sent as Left: the X1 up ends the wait and releases Left") {
        reset(DataID.LR, DataID.None)
        Context.ForTests.setNumber(DataID.pollTimeout, 3000)
        setRemap(true, 0 -> Target.Button(3), 3 -> Target.Button(0))

        // X1 held (sent as Left down)
        assertEquals(down(X1, 10, 10, 100), Suppress)
        val x1Down = sentInputs(1)
        assertEquals(buttonsOf(x1Down), List((Left, true)))
        assertEquals(receive(x1Down.head), Pass)

        // Right pressed (the LR wait), then X1 released: not dropped as an up without its down, it
        // ends the wait and sends Left up
        assertEquals(down(Right, 10, 10, 120), Suppress)
        assertEquals(up(X1, 10, 10, 150), Suppress)
        val sent = sentInputs(2)
        val pairs = buttonsOf(sent)
        assert(pairs.contains((Left, false)), pairs)
        assert(pairs.contains((Right, true)), pairs)
        receiveAll(sent)
        // Right, not remapped, was resent as itself: its up passes
        assertEquals(up(Right, 10, 10, 200), Pass)
        assert(noneSent(50))
    }

    test("Send MiddleClick is never remapped") {
        reset(DataID.Middle, DataID.None)
        Context.ForTests.setSendMiddleClick(true)
        setRemap(true, 2 -> Target.Button(3))
        setKeyDown(0x10, true) // VK_SHIFT

        assertEquals(down(Middle, 10, 10, 100), Suppress)
        assertEquals(up(Middle, 10, 10, 120), Suppress)
        val sent = sentInputs(2)
        assertEquals(buttonsOf(sent), List((Middle, true), (Middle, false)))
        assertEquals(sent.map(receive), List(Pass, Pass))
    }

    test("over an excluded program the buttons are still remapped") {
        reset(DataID.RightDrag, DataID.None)
        exclude()
        addExcludedPoint(100, 100)
        setRemap(true, 1 -> Target.Button(2), 2 -> Target.Button(1))

        assertEquals(down(Right, 100, 100, 100), Suppress)
        notScrolling()
        val rDown = sentInputs(1)
        assertEquals(buttonsOf(rDown), List((Middle, true)))
        assertEquals(receive(rDown.head), Pass)

        assertEquals(up(Right, 100, 100, 150), Suppress)
        val rUp = sentInputs(1)
        assertEquals(buttonsOf(rUp), List((Middle, false)))
        assertEquals(receive(rUp.head), Pass)
    }

    test("a Disabled button still ends a released scroll, nothing sent") {
        reset(DataID.Middle, DataID.None)
        setRemap(true, 3 -> Target.Disabled)

        assertEquals(down(Middle, 10, 10, 100), Suppress)
        scrolling()
        assertEquals(up(Middle, 10, 10, 120), Suppress)
        assert(isScrolling)

        assertEquals(down(X1, 10, 10, 300), Suppress)
        notScrolling()
        assertEquals(up(X1, 10, 10, 320), Suppress)
        assert(noneSent(50))
    }

    test("a held remapped button releases its target on a change, Pause, inputLost or exit") {
        // 1. The mapping changed while X1 -> Right is held: released at the change
        reset(DataID.None, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        assertEquals(down(X1, 10, 10, 100), Suppress)
        assertEquals(receive(sentInputs(1).head), Pass)
        setRemap(false)
        assertEquals(sentButtons(1), List((Right, false)))
        assertEquals(up(X1, 10, 10, 150), Suppress)

        // 2. Pause turned on while X1 -> Right is held: released at once (the mouse hook is
        //    removed while paused, it does not see the X1 up)
        reset(DataID.None, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        assertEquals(down(X1, 10, 10, 100), Suppress)
        assertEquals(receive(sentInputs(1).head), Pass)
        setPaused(true)
        assertEquals(sentButtons(1), List((Right, false)))

        // 3. Pause turned on after the LR trigger's down resent as Middle (Left -> Middle)
        //    passed: as 2
        reset(DataID.LR, DataID.None)
        setRemap(true, 0 -> Target.Button(2), 2 -> Target.Button(0))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        waitTimesOut()
        val lDown = sentInputs(1)
        assertEquals(buttonsOf(lDown), List((Middle, true)))
        assertEquals(receive(lDown.head), Pass)
        setPaused(true)
        assertEquals(sentButtons(1), List((Middle, false)))

        // 4. At exit (releaseRemappedDowns), and when the input is lost
        reset(DataID.None, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        assertEquals(down(X1, 10, 10, 100), Suppress)
        assertEquals(receive(sentInputs(1).head), Pass)
        Windows.releaseRemappedDowns()
        assertEquals(sentButtons(1), List((Right, false)))

        reset(DataID.None, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        assertEquals(down(X1, 10, 10, 100), Suppress)
        assertEquals(receive(sentInputs(1).head), Pass)
        Context.inputLost()
        assertEquals(sentButtons(1), List((Right, false)))

        // 5. Two buttons as the same target: each press of its own
        reset(DataID.None, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        assertEquals(down(Right, 10, 10, 100), Pass)
        assertEquals(down(X1, 10, 10, 110), Suppress)
        assertEquals(receive(sentInputs(1).head), Pass)
        assertEquals(up(X1, 10, 10, 120), Suppress)
        assertEquals(sentButtons(1), List((Right, false)))
        assertEquals(up(Right, 10, 10, 130), Pass)
    }

    test("Esc and a click release a remapped button, its up missed or still to come") {
        def escClick(t: Int): Unit = {
            setKeyDown(Win32VK.VK_ESCAPE.code, true)
            assertEquals(down(Left, 10, 10, t), Pass)
            assertEquals(up(Left, 10, 10, t + 50), Pass)
            setKeyDown(Win32VK.VK_ESCAPE.code, false)
        }

        // 1. X1 -> Right, the X1 up missed: Right is released; the next X1 press is remapped as
        //    usual, nothing more released for the old one
        reset(DataID.Middle, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        assertEquals(down(X1, 10, 10, 100), Suppress)
        receiveAll(sentInputs(1))
        escClick(500)
        val released = sentInputs(1)
        assertEquals(buttonsOf(released), List((Right, false)))
        receiveAll(released)
        assertEquals(down(X1, 10, 10, 700), Suppress)
        val again = sentInputs(1)
        assertEquals(buttonsOf(again), List((Right, true)))
        receiveAll(again)
        assertEquals(up(X1, 10, 10, 750), Suppress)
        assertEquals(sentButtons(1), List((Right, false)))

        // 2. X1 still held: Right is released, and the X1 up, when it comes, is dropped
        reset(DataID.Middle, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        assertEquals(down(X1, 10, 10, 100), Suppress)
        receiveAll(sentInputs(1))
        escClick(500)
        val released2 = sentInputs(1)
        assertEquals(buttonsOf(released2), List((Right, false)))
        receiveAll(released2)
        assertEquals(up(X1, 10, 10, 700), Suppress)
        assert(noneSent(100))
    }

    test("a single scroll trigger that conflicts blocks Apply, pauses remapping, and resumes it") {
        reset(DataID.Middle, DataID.None)
        cleanRemapFile()
        try {
            val conflictCfg = Remap.Config(true, mkTargets(0 -> Target.Disabled, 2 -> Target.Button(0)))

            // Not applied while the Middle trigger takes Middle (on)
            assert(Remap.applyAndSave(conflictCfg).isLeft)
            assert(!Remap.isActive)

            // Off: applied though the targets conflict; loaded again as they are
            assert(Remap.applyAndSave(conflictCfg.copy(enabled = false)).isRight)
            assert(!Remap.isActive)
            assert(!Remap.isSuspendedByTriggerConflict)
            Remap.ForTests.reset()
            Context.ForTests.setTrigger(DataID.Middle)
            Remap.load()
            assertEquals(Remap.getLoadError, None)
            assert(!Remap.getConfig.enabled)
            assertEquals(Remap.getConfig.targets(0), Target.Disabled)
            assertEquals(Remap.getConfig.targets(2), Target.Button(0))
            assert(!Remap.isActive)
            assert(!Remap.isSuspendedByTriggerConflict)
            assert(Remap.applyAndSave(conflictCfg).isLeft)

            // Applied with the LR trigger
            Context.ForTests.setTrigger(DataID.LR)
            assert(Remap.applyAndSave(conflictCfg).isRight)
            assert(Remap.isActive)
            assert(!Remap.isSuspendedByTriggerConflict)

            // The Middle trigger pauses remapping: the physical Left passes as it is
            Context.ForTests.setTrigger(DataID.Middle)
            assert(!Remap.isActive)
            assert(Remap.isSuspendedByTriggerConflict)
            assertEquals(down(Left, 10, 10, 100), Pass)
            assertEquals(up(Left, 10, 10, 120), Pass)
            assert(noneSent(50))

            // Loaded with the Middle trigger: the mapping kept, no error, still paused
            Remap.ForTests.reset()
            Context.ForTests.setTrigger(DataID.Middle)
            Remap.load()
            assertEquals(Remap.getLoadError, None)
            assert(Remap.getConfig.enabled)
            assertEquals(Remap.getConfig.targets(0), Target.Disabled)
            assertEquals(Remap.getConfig.targets(2), Target.Button(0))
            assert(!Remap.isActive)
            assert(Remap.isSuspendedByTriggerConflict)

            // The trigger changed back: resumed
            Context.ForTests.setTrigger(DataID.LR)
            assert(Remap.isActive)
            assert(!Remap.isSuspendedByTriggerConflict)
            assertEquals(Remap.getPausedMessage, None)
        }
        finally {
            cleanRemapFile()
        }
    }

    test("the LR trigger's down resent as another button is released on inputLost, at exit, and still queued") {
        // 1. Timed out, Right down passed: inputLost sends Right up, the later Left up passes once
        reset(DataID.LR, DataID.None)
        setRemap(true, 0 -> Target.Button(1), 1 -> Target.Button(0))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        waitTimesOut()
        val lDown1 = sentInputs(1)
        assertEquals(buttonsOf(lDown1), List((Right, true)))
        assertEquals(receive(lDown1.head), Pass)
        Context.inputLost()
        val rel1 = sentInputs(1)
        assertEquals(buttonsOf(rel1), List((Right, false)))
        assertEquals(receive(rel1.head), Pass)
        assertEquals(up(Left, 10, 10, 400), Pass)
        assert(noneSent(50))

        // 2. The same at exit (releaseRemappedDowns)
        reset(DataID.LR, DataID.None)
        setRemap(true, 0 -> Target.Button(1), 1 -> Target.Button(0))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        waitTimesOut()
        val lDown2 = sentInputs(1)
        assertEquals(buttonsOf(lDown2), List((Right, true)))
        assertEquals(receive(lDown2.head), Pass)
        Windows.releaseRemappedDowns()
        val rel2 = sentInputs(1)
        assertEquals(buttonsOf(rel2), List((Right, false)))
        assertEquals(receive(rel2.head), Pass)

        // 3. The sender held while the timeout queues Right down: inputLost queues Right up after it
        reset(DataID.LR, DataID.None)
        setRemap(true, 0 -> Target.Button(1), 1 -> Target.Button(0))
        holdSender()
        assertEquals(down(Left, 10, 10, 100), Suppress)
        waitTimesOut()
        Context.inputLost()
        releaseSender()
        val sent3 = sentInputs(2)
        assertEquals(buttonsOf(sent3), List((Right, true), (Right, false)))
        assertEquals(sent3.map(receive), List(Pass, Pass))

        // 4. The mapping changed while the remapped LR press is held: its target released at the
        //    change, then a new press (the up missed) uses the new one
        reset(DataID.LR, DataID.None)
        setRemap(true, 0 -> Target.Button(1), 1 -> Target.Button(0))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        waitTimesOut()
        val downR = sentInputs(1)
        assertEquals(buttonsOf(downR), List((Right, true)))
        assertEquals(receive(downR.head), Pass)
        setRemap(true, 0 -> Target.Button(2), 2 -> Target.Button(0))
        val relR = sentInputs(1)
        assertEquals(buttonsOf(relR), List((Right, false)))
        assertEquals(receive(relR.head), Pass)
        assertEquals(down(Left, 10, 10, 400), Suppress)
        waitTimesOut()
        val downM = sentInputs(1)
        assertEquals(buttonsOf(downM), List((Middle, true)))
        assertEquals(receive(downM.head), Pass)
        Context.inputLost()
        val relM = sentInputs(1)
        assertEquals(buttonsOf(relM), List((Middle, false)))
        assertEquals(receive(relM.head), Pass)
    }

    test("direct remap sends no up for a down that was not sent or did not pass the hook") {
        // 1. SendInput fails for the Right down: no Right up for the X1 up
        reset(DataID.None, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        setFailSendInput(input => buttonOfInput(input) == Some((Right, true)))
        assertEquals(down(X1, 10, 10, 100), Suppress)
        assert(noneSent(100))
        assertEquals(up(X1, 10, 10, 150), Suppress)
        assert(noneSent(100))

        // 2. The Right down did not pass the hook: its up is dropped there
        reset(DataID.None, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        assertEquals(down(X1, 10, 10, 100), Suppress)
        val rDown = sentInputs(1)
        assertEquals(buttonsOf(rDown), List((Right, true)))
        assertEquals(up(X1, 10, 10, 150), Suppress)
        val rUp = sentInputs(1)
        assertEquals(buttonsOf(rUp), List((Right, false)))
        assertEquals(receive(rUp.head), Suppress)

        // 3. A click made before Pause, its down being sent when Pause is turned on, is still sent
        //    whole after a click while paused (as at the exit: the up of a down sent is sent). A
        //    down not sent yet is not sent then (see MouseSuite).
        reset(DataID.None, DataID.None)
        setRemap(true, 3 -> Target.Button(1))
        holdSender()
        assertEquals(down(X1, 10, 10, 100), Suppress)
        assertEquals(up(X1, 10, 10, 120), Suppress)
        assert(senderAtGateHeld())
        setPaused(true)
        assertEquals(down(X1, 10, 10, 200), Pass)
        assertEquals(up(X1, 10, 10, 220), Pass)
        releaseSender()
        val delayed = sentInputs(2)
        assertEquals(buttonsOf(delayed), List((Right, true), (Right, false)))
        assertEquals(delayed.map(receive), List(Pass, Pass))
    }

    test("a button held by direct remapping whose up was missed is released by its next down, also a trigger's") {
        // X1 is the trigger and sent as Left: over an excluded program it is remapped (Left down),
        // its up missed; pressed again over another program, it starts the scroll, and Left is
        // released then
        reset(DataID.X1, DataID.None)
        exclude()
        addExcludedPoint(100, 100)
        setRemap(true, 3 -> Target.Button(0))
        assertEquals(down(X1, 100, 100, 100), Suppress)
        val lDown = sentInputs(1)
        assertEquals(buttonsOf(lDown), List((Left, true)))
        receiveAll(lDown)

        assertEquals(down(X1, 10, 10, 300), Suppress)
        scrolling()
        val released = sentInputs(1)
        assertEquals(buttonsOf(released), List((Left, false)))
        receiveAll(released)
        assertEquals(up(X1, 10, 10, 900), Suppress)
        notScrolling()
        assert(noneSent(50))
    }

    test("the LR trigger's down resent as another button whose up was missed is released by the next down") {
        // Left sent as Middle: the first resent Middle down passed, the Left up missed. The next
        // Left down releases that Middle first (as for direct remapping), also if its own resent
        // Middle down cannot be sent; nothing is left for inputLost to release.
        reset(DataID.LR, DataID.None)
        setRemap(true, 0 -> Target.Button(2), 2 -> Target.Button(0))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        waitTimesOut()
        val first = sentInputs(1)
        assertEquals(buttonsOf(first), List((Middle, true)))
        receiveAll(first)

        setFailSendInput(input => buttonOfInput(input) == Some((Middle, true)))
        assertEquals(down(Left, 10, 10, 1000), Suppress)
        val released = sentInputs(1)
        assertEquals(buttonsOf(released), List((Middle, false)))
        receiveAll(released)
        waitTimesOut()
        assert(noneSent(50))
        setFailSendInput(_ => false)

        Context.inputLost()
        assert(noneSent(50))
    }

    test("the up of an LR down resent as Disabled or released by a mapping change queues nothing") {
        // Left Disabled: its timeout sends nothing; the mapping turned off while it is held keeps
        // its target, so that its up queues nothing (not a Left up for a down never sent: the
        // sender would drop it, and it would stay queued, releasesQueued)
        reset(DataID.LR, DataID.None)
        setRemap(true, 0 -> Target.Disabled, 3 -> Target.Button(0))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        waitTimesOut()
        assert(noneSent(50))
        setRemap(false)
        // (Those left by earlier tests are kept: compared before and after)
        val before = Windows.releasesQueuedForTests(0)
        assertEquals(up(Left, 10, 10, 400), Suppress)
        assert(noneSent(50))
        assertEquals(Windows.releasesQueuedForTests(0), before)

        // Left sent as Middle, the mapping turned off while it is held: Middle released then; the
        // Left up after it queues nothing either (released already, markResentReleased)
        reset(DataID.LR, DataID.None)
        setRemap(true, 0 -> Target.Button(2), 2 -> Target.Button(0))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        waitTimesOut()
        val downs = sentInputs(1)
        assertEquals(buttonsOf(downs), List((Middle, true)))
        receiveAll(downs)
        setRemap(false)
        val released = sentInputs(1)
        assertEquals(buttonsOf(released), List((Middle, false)))
        receiveAll(released)
        val before2 = Windows.releasesQueuedForTests(0)
        assertEquals(up(Left, 10, 10, 400), Suppress)
        assert(noneSent(50))
        assertEquals(Windows.releasesQueuedForTests(0), before2)
    }

    test("a resent down dropped by the hook is not released at exit") {
        // Left sent as Right at the timeout, the Left up handled after the triggers' state was
        // reset (dropped as an up whose down did not reach the application; the reset of initState,
        // without the release of the remapped buttons) before the Right down came back: the hook
        // drops that down. Nothing of it is released afterwards (at exit
        // the hooks are removed first, the up would reach the application alone: a context menu).
        reset(DataID.LR, DataID.None)
        setRemap(true, 0 -> Target.Button(1), 1 -> Target.Button(0))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        waitTimesOut()
        val downs = sentInputs(1)
        assertEquals(buttonsOf(downs), List((Right, true)))
        Context.ForTests.resetTriggers()
        up(Left, 10, 10, 200)
        assertEquals(receive(downs.head), Suppress)
        Windows.releaseRemappedDowns()
        assert(noneSent(50))
    }

    test("remapping turned off while a remapped down is queued: the physical up does not pass alone") {
        // Right sent as Middle, its Middle down still queued when remapping is turned off: Middle
        // is released after it, and the physical Right up released between them is dropped (an up
        // whose down did not reach the application, e.g. a context menu)
        reset(DataID.None, DataID.None)
        setRemap(true, 1 -> Target.Button(2), 2 -> Target.Button(1))
        holdSender()
        assertEquals(down(Right, 10, 10, 100), Suppress)
        setRemap(false)
        releaseSender()
        val sent = sentInputs(2)
        assertEquals(buttonsOf(sent), List((Middle, true), (Middle, false)))
        assertEquals(receive(sent(0)), Pass)
        assertEquals(up(Right, 10, 10, 150), Suppress)
        assertEquals(receive(sent(1)), Pass)
        assert(noneSent(50))
        // The next press passes as it is
        assertEquals(down(Right, 10, 10, 200), Pass)
        assertEquals(up(Right, 10, 10, 250), Pass)
    }

    test("after Pause, the LR trigger's button held as another button is released and its up passes") {
        // Left sent as Middle (the wait ended by a move): Middle held. Pause turned on releases
        // Middle at once (the mouse hook is removed while paused, as at the exit). Turned off with
        // Left still held, then Right pressed (its wait) and Left released: Left is not held as
        // Middle any more (forgotten), nothing more of it is sent
        reset(DataID.LR, DataID.None)
        setRemap(true, 0 -> Target.Button(2), 2 -> Target.Button(0))
        assertEquals(down(Left, 10, 10, 100), Suppress)
        assertEquals(move(20, 10, 110), Suppress)
        val held = sentInputs(1)
        assertEquals(buttonsOf(held), List((Middle, true)))
        receiveAll(held)
        setPaused(true)
        val released = sentInputs(1)
        assertEquals(buttonsOf(released), List((Middle, false)))
        // The Middle up is not passed back to the hook: removed while paused, it does not see it
        setPaused(false)
        Context.ForTests.setNumber(DataID.pollTimeout, 500)
        assertEquals(down(Right, 20, 10, 120), Suppress)
        up(Left, 20, 10, 130)
        val sent = sentInputs(1)
        assertEquals(buttonsOf(sent), List((Right, true)))
        receiveAll(sent)
        assertEquals(up(Right, 20, 10, 150), Pass)
        assert(noneSent(50))
    }

    private def dialog(lang: String, admin: Boolean): RemapDialog =
        new RemapDialog(Locale.convLang(lang, _), Locale.convRemapTarget(lang, _), () => admin, _ => (),
                        () => false, () => ())

    test("the remap dialog shows the mapping in the language, and the paused status") {
        reset(DataID.RightDrag, DataID.None)
        onEdt {
            def texts(d: RemapDialog) = d.ForTests.comboTexts.map(_.trim)

            // Not administrator, nothing mapped: all grayed, Apply too
            val nonAdmin = dialog(DataID.Japanese, false)
            nonAdmin.ForTests.retext()
            nonAdmin.ForTests.loadFromApplied()
            assertEquals(texts(nonAdmin), Seq("", "", "", "", ""))
            assert(!nonAdmin.ForTests.applyEnabled)
            assertEquals(nonAdmin.ForTests.itemTexts(2).map(_.trim), Seq("", "左", "右", "X1 (戻る)", "X2 (進む)", "無効"))

            // A mapping applied (English and Japanese, the X1 and X2 texts)
            setRemap(true, 1 -> Target.Button(3), 2 -> Target.Button(4), 3 -> Target.Button(1), 4 -> Target.Button(2))
            val en = dialog(DataID.English, true)
            en.ForTests.retext()
            en.ForTests.loadFromApplied()
            assertEquals(texts(en), Seq("", "X1 (Back)", "X2 (Forward)", "Right", "Middle"))
            assertEquals(en.ForTests.statusText, "Click Apply to save and activate changes")
            assert(!en.ForTests.applyEnabled)

            val ja = dialog(DataID.Japanese, true)
            ja.ForTests.retext()
            ja.ForTests.loadFromApplied()
            assertEquals(texts(ja), Seq("", "X1 (戻る)", "X2 (進む)", "右", "中"))
            // Edited: Apply enabled while it can be applied, the reason shown when not
            ja.ForTests.select(0, Target.Disabled)
            assertEquals(ja.ForTests.statusText, "左ボタンが存在しません")
            assert(!ja.ForTests.applyEnabled)
            ja.ForTests.select(4, Target.Button(0))
            assert(ja.ForTests.applyEnabled)
            assertEquals(texts(ja), Seq("無効", "X1 (戻る)", "X2 (進む)", "右", "左"))
            // The language changed: the edits kept
            ja.ForTests.retext()
            assertEquals(texts(ja), Seq("無効", "X1 (戻る)", "X2 (進む)", "右", "左"))
        }

        // The trigger takes the button that gives Left: paused, and shown so (once refreshed)
        Context.ForTests.setTrigger(DataID.LR)
        setRemap(true, 0 -> Target.Disabled, 2 -> Target.Button(0))
        var d: RemapDialog = null
        onEdt {
            d = dialog(DataID.Japanese, true)
            d.ForTests.retext()
            d.ForTests.loadFromApplied()
            assertEquals(d.ForTests.statusText, "「適用」を押すと設定を保存して反映します")
        }
        Context.ForTests.setTrigger(DataID.Middle)
        d.refreshLater()
        flushEdt()
        onEdt(assertEquals(d.ForTests.statusText, "リマップ停止中: 中ボタンはトリガーと競合しています"))
        Context.ForTests.setTrigger(DataID.LR)
        d.refreshLater()
        flushEdt()
        onEdt(assertEquals(d.ForTests.statusText, "「適用」を押すと設定を保存して反映します"))
    }

    test("the dialog's Apply saves and applies the mapping") {
        reset(DataID.RightDrag, DataID.None)
        cleanRemapFile()
        try {
            onEdt {
                val d = dialog(DataID.English, true)
                d.ForTests.retext()
                d.ForTests.loadFromApplied()
                d.ForTests.setEnabled(true)
                d.ForTests.select(3, Target.Button(2))
                assert(d.ForTests.applyEnabled)
                assert(d.ForTests.apply())
                assert(!d.ForTests.applyEnabled)
            }
            assertEquals(Remap.getConfig, Remap.Config(true, mkTargets(3 -> Target.Button(2))))
            assert(Remap.isActive)
            Remap.ForTests.reset()
            Remap.load()
            assertEquals(Remap.getConfig, Remap.Config(true, mkTargets(3 -> Target.Button(2))))
        }
        finally {
            cleanRemapFile()
        }
    }

    test("a Reload updates the remap dialog: the trigger's conflict and the language, the edits kept") {
        // As --sendReloadProp: the properties file changed (the trigger and the language) and read
        // again while the remap dialog of the menu is open with an edit that conflicts with the
        // trigger
        reset(DataID.Middle, DataID.None)
        cleanRemapFile()
        val propertiesPath = Properties.getPath(Properties.DEFAULT_DEF)
        val language = Context.getUILanguage
        def writeProperties(trigger: String, lang: String): Unit =
            Files.writeString(propertiesPath, s"firstTrigger=$trigger\nuiLanguage=$lang\n")
        writeProperties("MiddleTrigger", DataID.English)
        Context.setSelectedProperties(Properties.DEFAULT_DEF)
        Context.loadProperties
        // On, nothing mapped: the edit below is the dialog's only
        setRemap(true)
        try {
            var d: RemapDialog = null
            onEdt {
                d = Context.ForTests.remapDialog
                d.ForTests.retext()
                d.ForTests.loadFromApplied()
                // Left disabled and Middle sent as Left: the Middle trigger takes Middle, no Left left
                d.ForTests.select(0, Target.Disabled)
                d.ForTests.select(2, Target.Button(0))
                assert(!d.ForTests.applyEnabled)
                assertEquals(d.ForTests.statusText, Remap.conflictMessage(2))
            }

            writeProperties("RightDragTrigger", DataID.Japanese)
            assert(Context.ForTests.reloadProperties())
            flushEdt()

            onEdt {
                // No conflict any more: Apply enabled, the status in Japanese, the edit kept
                assert(d.ForTests.applyEnabled)
                assertEquals(d.ForTests.statusText, "「適用」を押すと設定を保存して反映します")
                val texts = d.ForTests.comboTexts
                def ja(t: Target) = Locale.convRemapTarget(DataID.Japanese, Remap.targetLabel(t))
                assertEquals(texts(0), ja(Target.Disabled))
                assertEquals(texts(2), ja(Target.Button(0)))
            }
        }
        finally {
            // The language as before for the other tests, and no file left
            writeProperties("RightDragTrigger", language)
            Context.ForTests.reloadProperties()
            Files.deleteIfExists(propertiesPath)
            cleanRemapFile()
        }
    }
}
