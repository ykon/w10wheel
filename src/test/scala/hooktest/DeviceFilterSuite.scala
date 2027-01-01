package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The input of two devices, a trackball that W10Wheel is used with and a mouse turned off
// (Devices, DeviceFilter), as it comes from the hook and from RawInput. As W10Wheel.NET tests it
// (W10Wheel.Tests, DeviceFilterTests.fs).

import com.sun.jna.platform.win32.WinUser.INPUT

import win32ex.User32Ex._

import DeviceFiles._
import Harness._
import Harness.Button._
import Harness.Decision._
import SettingsFiles._

class DeviceFilterSuite extends munit.FunSuite {
    private val MIDDLE = "MiddleTrigger"
    private val LR = "LRTrigger"

    // Both connected, the mouse turned off
    private def setup(trigger: String): Unit = {
        reset(trigger, DataID.None)
        connect(BALL, BALL_ID)
        connect(MOUSE, MOUSE_ID)
        setExcluded(MOUSE_ID)
    }

    // Both used, still told apart: by a third one that is not
    private def useBoth(): Unit = {
        connect(303, """HID\VID_0003&PID_0003&REV_0100""")
        setExcluded("""HID\VID_0003&PID_0003&REV_0100""")
    }

    private def is(expected: Decision, actual: Decision)(using munit.Location): Unit = assertEquals(actual, expected)
    private def wheelsOf(sent: List[INPUT]): Int =
        sent.count(i => (i.input.mi.dwFlags.intValue & (MOUSEEVENTF_WHEEL | MOUSEEVENTF_HWHEEL)) != 0)
    // The wheel events and the buttons sent, all of them
    private def takeAll(): List[INPUT] = takeSent(Int.MaxValue, 60)
    // At least count of them waited for (the sender thread may be late), and those after them
    private def takeFrom(count: Int): List[INPUT] = takeSent(count, 2000) ++ takeAll()
    private def scrolled(): Boolean = wheelsOf(takeAll()) > 0
    private def assertButtonsSent(expected: List[(Button, Boolean)])(using munit.Location): Unit =
        assertEquals(takeFrom(expected.length).flatMap(buttonOfInput), expected)
    private def assertScrolled()(using munit.Location): Unit = assert(wheelsOf(takeFrom(1)) > 0, "scrolled")
    private def noButtonSent()(using munit.Location): Unit = assertEquals(takeAll().flatMap(buttonOfInput), Nil)
    private def scrolling()(using munit.Location): Unit = assert(isScrolling, "scrolling")
    private def notScrolling()(using munit.Location): Unit = assert(!isScrolling, "not scrolling")
    private val always = RIDEV_INPUTSINK | RIDEV_DEVNOTIFY

    // The registration

    test("with no device set, RawInput is registered in scroll mode only, and the hook does not look in the queue") {
        reset(MIDDLE, DataID.None)
        connect(BALL, BALL_ID)
        is(Suppress, down(Middle, 10, 10, 1000))
        assertEquals(rawRegistered, RIDEV_INPUTSINK)
        is(Suppress, up(Middle, 10, 10, 2000))
        assertEquals(rawRegistered, RIDEV_REMOVE)
        assertEquals(rawTaken, 0)
    }

    test("RawInput is received always while a device is turned off, not while paused") {
        setup(MIDDLE)
        assertEquals(rawRegistered, always)
        // Scroll mode does not change it
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        scrolling()
        assertEquals(rawRegistered, always)
        is(Suppress, upBy(BALL, Middle, 10, 10, 2000))
        assertEquals(rawRegistered, always)
        setPaused(true)
        assertEquals(rawRegistered, RIDEV_REMOVE)
        setPaused(false)
        assertEquals(rawRegistered, always)
        setExcluded()
        assertEquals(rawRegistered, RIDEV_REMOVE)
    }

    test("RawInput is received always while the devices are shown, also in scroll mode and while paused") {
        reset(MIDDLE, DataID.None)
        Devices.setShown(true)
        assertEquals(rawRegistered, always)
        setPaused(true)
        assertEquals(rawRegistered, always)
        setPaused(false)
        is(Suppress, down(Middle, 10, 10, 1000))
        // Closed in scroll mode: still received for it
        Devices.setShown(false)
        assertEquals(rawRegistered, RIDEV_INPUTSINK)
        Devices.setShown(true)
        assertEquals(rawRegistered, always)
        Devices.setShown(false)
        is(Suppress, up(Middle, 10, 10, 2000))
        assertEquals(rawRegistered, RIDEV_REMOVE)
    }

    test("if RawInput cannot be registered, the devices are not told apart") {
        reset(MIDDLE, DataID.None)
        connect(MOUSE, MOUSE_ID)
        rawInputFails = true
        setExcluded(MOUSE_ID)
        assert(!Devices.isFiltering)
        // As without the devices: the trigger passes (scroll mode does not start)
        is(Pass, downBy(MOUSE, Middle, 10, 10, 1000))
        is(Pass, upBy(MOUSE, Middle, 10, 10, 1050))
        rawInputFails = false
        // Registered again at the next change
        is(Suppress, down(Middle, 10, 10, 2000))
        assert(Devices.isFiltering)
        is(Suppress, up(Middle, 10, 10, 3000))
    }

    // The buttons

    test("the trigger works on the trackball, and is a button of the mouse, one after the other") {
        setup(MIDDLE)
        for (time <- List(1000, 5000)) {
            is(Pass, downBy(MOUSE, Middle, 10, 10, time))
            notScrolling()
            is(Pass, upBy(MOUSE, Middle, 10, 10, time + 100))
            is(Suppress, downBy(BALL, Middle, 10, 10, time + 1000))
            scrolling()
            is(Suppress, moveBy(BALL, (10, 20), (0, 30), (time + 1100)))
            is(Suppress, upBy(BALL, Middle, 10, 10, time + 2000))
            notScrolling()
            assertScrolled()
        }
        assertEquals(takeAppLog().filter(_._1 == Middle), List((Middle, true), (Middle, false), (Middle, true), (Middle, false)))
    }

    test("a device not known is taken to be turned on") {
        setup(MIDDLE)
        // Its ID cannot be read, or its input has no device (a touchpad)
        connectNamed(303L, None, "")
        for (device <- List(303, 0L)) {
            is(Suppress, downBy(device, Middle, 10, 10, 1000))
            scrolling()
            is(Suppress, moveBy(device, (10, 20), (0, 30), 1100))
            is(Suppress, upBy(device, Middle, 10, 10, 2000))
            notScrolling()
            assertScrolled()
        }
    }

    test("the mouse in scroll mode: its moves and buttons are dropped, not its wheel") {
        setup(MIDDLE)
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        is(Suppress, moveBy(MOUSE, (10, 40), (0, 50), 1100))
        assert(!scrolled())
        is(Suppress, downBy(MOUSE, Left, 10, 10, 1200))
        is(Suppress, upBy(MOUSE, Left, 10, 10, 1300))
        scrolling()
        val wheel = mouseInfo(10, 10, 120 << 16, 0, 1350, 0)
        is(Pass, mouse(WM_MOUSEWHEEL, wheel))
        // A button pressed now is dropped to its end, also after the scroll
        is(Suppress, downBy(MOUSE, Right, 10, 10, 1400))
        is(Suppress, moveBy(BALL, (10, 20), (0, 30), 1500))
        assertScrolled()
        is(Suppress, upBy(BALL, Middle, 10, 10, 2000))
        notScrolling()
        is(Suppress, upBy(MOUSE, Right, 10, 10, 2100))
        // Then they pass
        is(Pass, downBy(MOUSE, Right, 10, 10, 2200))
        is(Pass, upBy(MOUSE, Right, 10, 10, 2300))
        noButtonSent()
    }

    test("a button of the mouse pressed before scroll mode is released in it") {
        setup(MIDDLE)
        is(Pass, downBy(MOUSE, Left, 10, 10, 1000))
        is(Suppress, downBy(BALL, Middle, 10, 10, 1100))
        scrolling()
        is(Pass, upBy(MOUSE, Left, 10, 10, 1200))
        scrolling()
        is(Suppress, upBy(BALL, Middle, 10, 10, 2000))
        notScrolling()
    }

    test("the locked scroll mode ends by a button of the mouse, its click dropped") {
        setup(MIDDLE)
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        is(Suppress, upBy(BALL, Middle, 10, 10, 1050))
        scrolling()
        is(Suppress, downBy(MOUSE, Left, 10, 10, 1500))
        notScrolling()
        is(Suppress, upBy(MOUSE, Left, 10, 10, 1600))
        is(Pass, downBy(MOUSE, Left, 10, 10, 1700))
        is(Pass, upBy(MOUSE, Left, 10, 10, 1800))
    }

    test("the keyboard trigger scrolls by the trackball only") {
        reset(MIDDLE, DataID.VK_LMENU)
        connect(BALL, BALL_ID)
        connect(MOUSE, MOUSE_ID)
        setExcluded(MOUSE_ID)
        is(Suppress, keyDown(VK_LMENU, 1000))
        scrolling()
        is(Suppress, moveBy(MOUSE, (10, 40), (0, 50), 1100))
        assert(!scrolled())
        is(Suppress, moveBy(BALL, (10, 40), (0, 50), 1200))
        assertScrolled()
        is(Suppress, keyUp(VK_LMENU, 2000))
        notScrolling()
        is(Pass, moveBy(MOUSE, (10, 40), (0, 50), 2100))
    }

    test("Send MiddleClick does not work with the mouse") {
        setup(MIDDLE)
        Context.ForTests.setSendMiddleClick(true)
        setKeyDown(0x10, true)
        is(Pass, downBy(MOUSE, Middle, 10, 10, 1000))
        is(Pass, upBy(MOUSE, Middle, 10, 10, 1100))
        noButtonSent()
        is(Suppress, downBy(BALL, Middle, 10, 10, 1200))
        is(Suppress, upBy(BALL, Middle, 10, 10, 1300))
        assertButtonsSent(List((Middle, true), (Middle, false)))
    }

    test("a button of the mouse released with Esc initializes the state, passed as its down was") {
        setup(MIDDLE)
        is(Pass, downBy(MOUSE, Left, 10, 10, 1000))
        is(Suppress, downBy(BALL, Middle, 10, 10, 1100))
        is(Suppress, downBy(MOUSE, Right, 10, 10, 1200))
        setKeyDown(0x1B, true)
        is(Suppress, upBy(MOUSE, Right, 10, 10, 1300))
        notScrolling()
        is(Pass, upBy(MOUSE, Left, 10, 10, 1400))
    }

    test("the mapping is not applied to the buttons of the mouse") {
        setup(MIDDLE)
        Remap.ForTests.setConfig(Remap.Config(true, Vector(Remap.Target.NoChange, Remap.Target.NoChange, Remap.Target.NoChange, Remap.Target.Button(1), Remap.Target.NoChange)))
        try {
            is(Pass, downBy(MOUSE, X1, 10, 10, 1000))
            is(Pass, upBy(MOUSE, X1, 10, 10, 1100))
            noButtonSent()
            is(Suppress, downBy(BALL, X1, 10, 10, 2000))
            is(Suppress, upBy(BALL, X1, 10, 10, 2100))
            assertButtonsSent(List((Right, true), (Right, false)))
        }
        finally {
            Remap.ForTests.reset()
        }
    }

    // The double trigger

    test("the wait of the double trigger goes on with the mouse moved and clicked") {
        setup(LR)
        is(Suppress, downBy(BALL, Left, 10, 10, 1000))
        is(Suppress, moveBy(MOUSE, (12, 14), (2, 4), 1020))
        is(Suppress, downBy(MOUSE, X1, 10, 10, 1040))
        is(Suppress, upBy(MOUSE, X1, 10, 10, 1060))
        // The other button of the pair, on the mouse
        is(Suppress, downBy(MOUSE, Right, 10, 10, 1070))
        notScrolling()
        is(Suppress, upBy(MOUSE, Right, 10, 10, 1080))
        noButtonSent()
        is(Suppress, downBy(BALL, Right, 10, 10, 1100))
        scrolling()
        is(Suppress, upBy(BALL, Left, 10, 10, 2000))
        is(Suppress, upBy(BALL, Right, 10, 10, 2010))
        notScrolling()
        noButtonSent()
    }

    test("the wait of the double trigger ends by a move of the trackball") {
        setup(LR)
        is(Suppress, downBy(BALL, Left, 10, 10, 1000))
        // Suppressed, and decided when its input comes
        is(Suppress, move(12, 14, 1020))
        assertNotEquals(EventWaiter.waitId, 0)
        queueRaw(rawOf(BALL, 0, 2, 4), 1020)
        deliverRaw()
        assertEquals(EventWaiter.waitId, 0)
        val sent = takeSent(1, 1000)
        assertEquals(sent.flatMap(buttonOfInput), List((Left, true)))
        is(Pass, receive(sent.head))
        is(Pass, moveBy(BALL, (20, 20), (8, 6), 1040))
        is(Pass, upBy(BALL, Left, 20, 20, 1100))
    }

    test("a move received with none held back does not end the wait") {
        setup(LR)
        // Moved before the down, received after its hook
        is(Suppress, downBy(BALL, Left, 10, 10, 1000))
        queueRaw(rawOf(BALL, 0, 1, 1), 999)
        deliverRaw()
        assertNotEquals(EventWaiter.waitId, 0)
        // An input with no move decides nothing
        is(Suppress, move(12, 14, 1020))
        queueRaw(rawOf(BALL, 0, 0, 0), 1020)
        deliverRaw()
        assertNotEquals(EventWaiter.waitId, 0)
        // A position is a move, whatever it is
        queueRaw(rawOf(BALL, 0, 0, 0).copy(absolute = true), 1030)
        deliverRaw()
        assertEquals(EventWaiter.waitId, 0)
    }

    test("the wait past its time is over for a button of the mouse, the timer being late") {
        setup(LR)
        is(Suppress, downBy(BALL, Left, 10, 10, 1000))
        is(Pass, downBy(MOUSE, X1, 10, 10, 1300))
        assertButtonsSent(List((Left, true)))
        is(Pass, upBy(MOUSE, X1, 10, 10, 1400))
    }

    test("the other button of the pair on the mouse starts nothing") {
        setup(LR)
        is(Pass, downBy(MOUSE, Left, 10, 10, 1000))
        is(Pass, downBy(MOUSE, Right, 10, 10, 1050))
        notScrolling()
        is(Pass, upBy(MOUSE, Left, 10, 10, 1100))
        is(Pass, upBy(MOUSE, Right, 10, 10, 1150))
    }

    // The drag triggers

    test("a click of the drag trigger is a click with the mouse moved") {
        setup("RightDragTrigger")
        Context.ForTests.setNumber(DataID.dragThreshold, 3)
        is(Suppress, downBy(BALL, Right, 10, 10, 1000))
        is(Suppress, moveBy(MOUSE, (60, 60), (50, 50), 1050))
        is(Suppress, upBy(BALL, Right, 10, 10, 1100))
        assertButtonsSent(List((Right, true), (Right, false)))
        // A move within the threshold of the trackball, one past it of the mouse
        is(Suppress, downBy(BALL, Right, 10, 10, 2000))
        is(Suppress, moveBy(BALL, (12, 10), (2, 0), 2010))
        is(Suppress, moveBy(MOUSE, (60, 60), (50, 50), 2020))
        is(Suppress, upBy(BALL, Right, 10, 10, 2100))
        assertButtonsSent(List((Right, true), (Right, false)))
    }

    test("a drag of the trackball scrolls from the move that passes the threshold") {
        setup("RightDragTrigger")
        Context.ForTests.setNumber(DataID.dragThreshold, 3)
        is(Suppress, downBy(BALL, Right, 10, 10, 1000))
        is(Suppress, moveBy(BALL, (10, 12), (0, 20), 1010))
        assert(!scrolled())
        is(Suppress, moveBy(BALL, (10, 12), (0, 20), 1020))
        assertScrolled()
        is(Suppress, upBy(BALL, Right, 10, 10, 2000))
        noButtonSent()
    }

    test("several moves held back are decided by one input, added up") {
        setup("RightDragTrigger")
        Context.ForTests.setNumber(DataID.dragThreshold, 5)
        is(Suppress, downBy(BALL, Right, 10, 10, 1000))
        for (i <- 1 to 3) is(Suppress, move(12, 10, 1000 + i))
        queueRaw(rawOf(BALL, 0, 6, 0), 1003)
        deliverRaw()
        is(Suppress, upBy(BALL, Right, 10, 10, 1100))
        noButtonSent()
    }

    test("a drag released before the input of its move is a drag, not a click") {
        setup("RightDragTrigger")
        // Its move in the queue at the up: taken before it
        is(Suppress, downBy(BALL, Right, 10, 10, 1000))
        is(Suppress, move(10, 40, 1050))
        queueRaw(rawOf(BALL, 0, 0, 30), 1050)
        is(Suppress, upBy(BALL, Right, 10, 10, 1060))
        notScrolling()
        assertScrolled()
        // Not come at all: of the last device moved
        is(Suppress, downBy(BALL, Right, 10, 10, 2000))
        is(Suppress, move(10, 40, 2050))
        is(Suppress, upBy(BALL, Right, 10, 10, 2060))
        noButtonSent()
        // The mouse, the last moved
        is(Pass, moveBy(MOUSE, (10, 10), (1, 1), 2900))
        is(Suppress, downBy(BALL, Right, 10, 10, 3000))
        is(Suppress, move(10, 40, 3050))
        is(Suppress, upBy(BALL, Right, 10, 10, 3060))
        assertButtonsSent(List((Right, true), (Right, false)))
    }

    test("the moves held back in a scroll are not those of the next") {
        setup("RightDragTrigger")
        is(Suppress, downBy(BALL, Right, 10, 10, 1000))
        is(Suppress, move(10, 40, 1050))
        Context.initState
        is(Suppress, downBy(BALL, Right, 10, 10, 2000))
        is(Suppress, upBy(BALL, Right, 10, 10, 2060))
        assertButtonsSent(List((Right, true), (Right, false)))
    }

    test("the moves before the trigger do not scroll, those before its up do") {
        setup(MIDDLE)
        queueRaw(rawOf(BALL, 0, 0, 30), 999)
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        assert(!scrolled())
        queueRaw(rawOf(BALL, 0, 0, 30), 1500)
        is(Suppress, upBy(BALL, Middle, 10, 10, 2000))
        assertScrolled()
        // One after it stays in the queue
        queueButton(BALL, Middle, true, 3000)
        queueRaw(rawOf(BALL, 0, 0, 30), 3001)
        is(Suppress, down(Middle, 10, 10, 3000))
        assertEquals(rawQueued, 1)
        deliverRaw()
        assertScrolled()
    }

    test("a move sent by other software in scroll mode is not held back") {
        setup("RightDragTrigger")
        is(Suppress, downBy(BALL, Right, 10, 10, 1000))
        is(Suppress, moveInjected(10, 60, 1050))
        queueRaw(rawOf(BALL, 0, 0, 0), 1050)
        is(Suppress, upBy(BALL, Right, 10, 10, 1100))
        assertButtonsSent(List((Right, true), (Right, false)))
    }

    // Which device a button is of

    test("a button is of its device, not of the last one moved") {
        setup(MIDDLE)
        // The mouse shaken just after the trackball's button was pressed, both in the queue
        queueButton(BALL, Middle, true, 1000)
        queueRaw(rawOf(MOUSE, 0, 1, 1), 1000)
        deliverRaw()
        is(Suppress, down(Middle, 10, 10, 1000))
        scrolling()
        is(Suppress, upBy(BALL, Middle, 10, 10, 2000))
        // And the other way
        is(Pass, moveBy(BALL, (10, 20), (0, 10), 2900))
        is(Pass, downBy(MOUSE, Middle, 10, 10, 3000))
        is(Pass, upBy(MOUSE, Middle, 10, 10, 3100))
    }

    test("a button with no input of its own is of the last device used") {
        setup(MIDDLE)
        is(Pass, moveBy(MOUSE, (10, 20), (0, 10), 1000))
        is(Pass, down(Middle, 10, 10, 1100))
        is(Pass, up(Middle, 10, 10, 1200))
        // Used by a button, not moved
        is(Pass, downBy(BALL, Left, 10, 10, 1300))
        is(Pass, upBy(BALL, Left, 10, 10, 1400))
        is(Suppress, down(Middle, 10, 10, 1500))
        is(Suppress, up(Middle, 10, 10, 2500))
        // The wheel (0x400)
        queueRaw(rawOf(MOUSE, 0x400, 0, 0), 2600)
        deliverRaw()
        is(Pass, down(Middle, 10, 10, 2700))
        is(Pass, up(Middle, 10, 10, 2800))
    }

    test("an old input is not taken for a later button") {
        setup(MIDDLE)
        // The hook was not called for it (e.g. on the secure desktop)
        queueButton(MOUSE, Middle, true, 1000)
        deliverRaw()
        is(Pass, moveBy(BALL, (10, 20), (0, 10), 1500))
        is(Suppress, down(Middle, 10, 10, 2000))
        scrolling()
        is(Suppress, upBy(BALL, Middle, 10, 10, 3000))
        // One at the same time received before the one taken goes with it
        queueButton(BALL, Middle, true, 4000)
        queueButton(BALL, Middle, false, 4000)
        queueButton(BALL, Middle, true, 4010)
        deliverRaw()
        is(Suppress, down(Middle, 10, 10, 4010))
        assertEquals(Devices.ForTests.recordCount, 1)
    }

    test("the time of the events starting again from 0 is followed") {
        setup(MIDDLE)
        queueButton(MOUSE, Middle, true, -3)
        deliverRaw()
        queueRaw(rawOf(BALL, 0, 1, 1), -2)
        deliverRaw()
        is(Pass, down(Middle, 10, 10, 4))
        is(Pass, upBy(MOUSE, Middle, 10, 10, 100))
    }

    test("a click sent by other software is not taken for one of a device") {
        setup(MIDDLE)
        def sentBy(msg: Int, time: Int): Unit = mouse(msg, mouseInfo(10, 10, 0, 1, time, 0))
        // Its own hook takes its input away
        queueButton(0L, Middle, true, 1000)
        sentBy(WM_MBUTTONDOWN, 1000)
        assertEquals(Devices.ForTests.recordCount, 0)
        // Still there: the hook of the mouse takes the input of the mouse, after it in the queue
        queueButton(0L, Middle, false, 1010)
        queueButton(MOUSE, Middle, true, 1010)
        queueButton(0L, Middle, true, 1010)
        is(Pass, down(Middle, 10, 10, 1010))
        is(Pass, upBy(MOUSE, Middle, 10, 10, 1100))
        notScrolling()
    }

    test("the buttons exchanged in Windows are those of the hook") {
        setup("RightDragTrigger")
        buttonsSwapped = true
        // The left button of the device is the right one of Windows
        queueButton(BALL, Left, true, 1000)
        is(Suppress, down(Right, 10, 10, 1000))
        scrolling()
        queueButton(BALL, Left, false, 2000)
        is(Suppress, up(Right, 10, 10, 2000))
        takeAll()
        queueButton(MOUSE, Left, true, 3000)
        is(Pass, down(Right, 10, 10, 3000))
        queueButton(MOUSE, Left, false, 3100)
        is(Pass, up(Right, 10, 10, 3100))
        // Sent by other software: either of the two is taken away
        for (b <- List(Left, Right)) {
            queueButton(0L, b, true, 4000)
            mouse(WM_RBUTTONDOWN, mouseInfo(10, 10, 0, 1, 4000, 0))
            assertEquals(Devices.ForTests.recordCount, 0)
        }
    }

    test("the click resent by the trigger does not disturb the next button") {
        setup(LR)
        is(Suppress, downBy(BALL, Left, 10, 10, 1000))
        is(Suppress, upBy(BALL, Left, 10, 10, 1050))
        val sent = takeSent(2, 1000)
        assertEquals(sent.flatMap(buttonOfInput), List((Left, true), (Left, false)))
        for ((input, isDown) <- sent.zip(List(true, false))) {
            // Its time is not that of the harness (0)
            queueButton(0L, Left, isDown, 0)
            is(Pass, receive(input))
        }
        assertEquals(Devices.ForTests.recordCount, 0)
        is(Pass, downBy(MOUSE, Left, 10, 10, 1100))
        is(Pass, upBy(MOUSE, Left, 10, 10, 1150))
    }

    // Both at the same time

    test("the same button pressed on both leaves nothing pressed") {
        setup(MIDDLE)
        // The trackball holds the scroll, the mouse presses the same button: each up is of its own down
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        is(Suppress, downBy(MOUSE, Middle, 10, 10, 1100))
        scrolling()
        is(Suppress, upBy(MOUSE, Middle, 10, 10, 1200))
        scrolling()
        is(Suppress, upBy(BALL, Middle, 10, 10, 2000))
        notScrolling()
        // The mouse first, then the trackball: the earlier press is over
        is(Pass, downBy(MOUSE, Middle, 10, 10, 3000))
        is(Suppress, downBy(BALL, Middle, 10, 10, 3100))
        scrolling()
        upBy(MOUSE, Middle, 10, 10, 3200)
        upBy(BALL, Middle, 10, 10, 4000)
        // Pressed again, all is as at first
        is(Suppress, downBy(BALL, Middle, 10, 10, 5000))
        is(Suppress, upBy(BALL, Middle, 10, 10, 6000))
        notScrolling()
        is(Pass, downBy(MOUSE, Middle, 10, 10, 7000))
        is(Pass, upBy(MOUSE, Middle, 10, 10, 7100))
    }

    // The settings changed

    test("a device turned off or on ends scroll mode and the wait") {
        setup(MIDDLE)
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        Context.ForTests.setDeviceScroll(BALL_ID, false)
        notScrolling()
        // Its up is that of a down suppressed
        is(Suppress, upBy(BALL, Middle, 10, 10, 1100))
        is(Pass, downBy(BALL, Middle, 10, 10, 1200))
        // Passed, and then on: its up passes too
        Context.ForTests.setDeviceScroll(BALL_ID, true)
        is(Pass, upBy(BALL, Middle, 10, 10, 1300))
        is(Suppress, downBy(BALL, Middle, 10, 10, 1400))
        is(Suppress, upBy(BALL, Middle, 10, 10, 2400))

        setup(LR)
        is(Suppress, downBy(BALL, Left, 10, 10, 1000))
        Context.ForTests.setDeviceScroll(BALL_ID, false)
        assertButtonsSent(List((Left, true)))
        Context.ForTests.setDeviceScroll(BALL_ID, true)
        Context.ForTests.setDeviceScroll(MOUSE_ID, true)
    }

    test("a down dropped has its up dropped with no device told apart any more") {
        setup(MIDDLE)
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        is(Suppress, downBy(MOUSE, Left, 10, 10, 1100))
        setExcluded()
        is(Suppress, up(Left, 10, 10, 1200))
        is(Pass, down(Left, 10, 10, 1300))
        is(Pass, up(Left, 10, 10, 1400))
    }

    // The devices

    test("the ID of a device is looked up on another thread, the device taken to be turned on until then") {
        reset(MIDDLE, DataID.None)
        keepApart = true
        connect(MOUSE, MOUSE_ID)
        setExcluded(MOUSE_ID)
        assert(!Devices.isExcluded(MOUSE))
        runKept()
        assert(Devices.isExcluded(MOUSE))
        // Connected again (another hDevice, the same path): known at once
        disconnect(MOUSE)
        assert(!Devices.isExcluded(MOUSE))
        connect(MOUSE, MOUSE_ID)
        assert(Devices.isExcluded(MOUSE))
    }

    test("the ID of a device removed while it was looked up is not used") {
        reset(MIDDLE, DataID.None)
        keepApart = true
        connect(MOUSE, MOUSE_ID)
        setExcluded(MOUSE_ID)
        disconnect(MOUSE)
        runKept()
        assert(!Devices.isExcluded(MOUSE))
        assert(!Devices.list.exists(_.path.isDefined))
    }

    test("the devices removed or connected with no notice are found again") {
        setup(MIDDLE)
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        disconnectSilently(BALL)
        scrolling()
        Context.refreshDevices()
        notScrolling()
        assertEquals(Devices.list.map(_.id), Vector(MOUSE_ID))
    }

    test("an ID that could not be read is looked up again when the devices are read again, or shown") {
        def connected = Devices.list.filter(_.path.isDefined).map(_.id).toList
        // The calls of the tests are set by the first reset
        reset(MIDDLE, DataID.None)
        val hardwareId = Host.hardwareId
        try {
            for (readAgain <- List(() => Context.refreshDevices(), () => Devices.setShown(true))) {
                reset(MIDDLE, DataID.None)
                setExcluded(MOUSE_ID)
                var lookups = 0
                Host.hardwareId = _ => {
                    lookups += 1
                    if (lookups == 2) throw new IllegalStateException("lost") else None
                }
                keepApart = true
                connect(MOUSE, MOUSE_ID)
                // Not twice while it is looked up
                Context.refreshDevices()
                runKept()
                assertEquals(lookups, 1)
                Context.refreshDevices()
                runKept()
                assertEquals(lookups, 2)
                assert(!Devices.isExcluded(MOUSE))
                assert(connected.isEmpty)
                Host.hardwareId = hardwareId
                readAgain()
                runKept()
                assert(Devices.isExcluded(MOUSE))
                assertEquals(connected, List(MOUSE_ID))
                is(Pass, downBy(MOUSE, Middle, 10, 10, 1000))
                is(Pass, upBy(MOUSE, Middle, 10, 10, 1100))
                Devices.setShown(false)
            }
        }
        finally {
            Host.hardwareId = hardwareId
        }
    }

    test("the devices are listed once for each ID, those set and not connected too") {
        reset(MIDDLE, DataID.None)
        Devices.setShown(true)
        connect(BALL, BALL_ID)
        connect(MOUSE, MOUSE_ID)
        connect(203L, MOUSE_ID.toLowerCase)
        connect(204, """ROOT\RDP_MOU""")
        connectNamed(205, None, "")
        setExcluded(MOUSE_ID, """HID\GONE""")
        Devices.settingsChanged()
        queueRaw(rawOf(203, 0, 1, 1), 1000)
        deliverRaw()
        assertEquals(Devices.list.map(d => (d.id, d.path.isDefined, d.isLastUsed)).toList, List((BALL_ID, true, false), (MOUSE_ID, true, true), ("""HID\GONE""", false, false)))
        // That of Remote Desktop, set by hand in the file: as the others, connected or not
        setExcluded("""ROOT\rdp_mou""")
        for (isConnected <- List(true, false)) {
            if (!isConnected) disconnect(204)
            val rdp = Devices.list.filter(d => DeviceSettings.sameId(d.id, """ROOT\RDP_MOU"""))
            assertEquals(rdp.map(_.path.isDefined).toList, List(isConnected))
        }
        Devices.setShown(false)
    }

    // A device removed

    test("the trackball removed in its scroll mode ends it, the mouse removed does not") {
        setup(MIDDLE)
        is(Suppress, downBy(BALL, Middle, 10, 10, 1000))
        disconnect(MOUSE)
        scrolling()
        connect(MOUSE, MOUSE_ID)
        disconnect(BALL)
        notScrolling()
        is(Pass, moveBy(MOUSE, (10, 20), (0, 10), 1100))
        is(Pass, downBy(MOUSE, Middle, 10, 10, 1200))
        is(Pass, upBy(MOUSE, Middle, 10, 10, 1300))
        connect(BALL, BALL_ID)
        is(Suppress, downBy(BALL, Middle, 10, 10, 2000))
        is(Suppress, upBy(BALL, Middle, 10, 10, 2050))
        // Locked: it ends too
        scrolling()
        disconnect(BALL)
        notScrolling()
    }

    test("the scroll mode of the keyboard goes on when a device is removed") {
        reset(MIDDLE, DataID.VK_LMENU)
        connect(BALL, BALL_ID)
        connect(MOUSE, MOUSE_ID)
        setExcluded(MOUSE_ID)
        is(Suppress, keyDown(VK_LMENU, 1000))
        is(Suppress, downBy(MOUSE, X1, 10, 10, 1100))
        disconnect(BALL)
        disconnect(MOUSE)
        scrolling()
        is(Suppress, keyUp(VK_LMENU, 2000))
        notScrolling()
    }

    test("the trackball removed during the wait cancels it") {
        setup(LR)
        is(Suppress, downBy(BALL, Left, 10, 10, 1000))
        disconnect(BALL)
        assertEquals(EventWaiter.waitId, 0)
        assert(!waitTimesOut())
        noButtonSent()
        is(Pass, downBy(MOUSE, Left, 10, 10, 1100))
        is(Pass, upBy(MOUSE, Left, 10, 10, 1200))
        connect(BALL, BALL_ID)
        is(Suppress, downBy(BALL, Right, 10, 10, 1300))
        notScrolling()
    }

    test("a down resent by the wait is released when its device is removed") {
        setup(LR)
        for (received <- List(true, false)) {
            is(Suppress, downBy(BALL, Left, 10, 10, 1000))
            assert(waitTimesOut())
            val sent = takeSent(1, 1000)
            assertEquals(sent.flatMap(buttonOfInput), List((Left, true)))
            if (received) is(Pass, receive(sent.head))
            disconnect(BALL)
            val release = takeSent(1, 1000)
            assertEquals(release.flatMap(buttonOfInput), List((Left, false)))
            if (!received) is(Pass, receive(sent.head))
            is(Pass, receive(release.head))
            // Released once
            connect(BALL, BALL_ID)
            is(Suppress, downBy(BALL, Left, 10, 10, 2000))
            is(Suppress, upBy(BALL, Left, 10, 10, 2050))
            assertButtonsSent(List((Left, true), (Left, false)))
        }
    }

    test("a remapped button is released when its device is removed, those of the other are not") {
        setup(MIDDLE)
        useBoth()
        Remap.ForTests.setConfig(Remap.Config(true, Vector(Remap.Target.NoChange, Remap.Target.NoChange, Remap.Target.NoChange, Remap.Target.Button(1), Remap.Target.Button(0))))
        try {
            is(Suppress, downBy(MOUSE, X1, 10, 10, 1000))
            is(Suppress, downBy(BALL, X2, 10, 10, 1100))
            assertButtonsSent(List((Right, true), (Left, true)))
            disconnect(MOUSE)
            assertButtonsSent(List((Right, false)))
            is(Suppress, upBy(BALL, X2, 10, 10, 1200))
            assertButtonsSent(List((Left, false)))
        }
        finally {
            Remap.ForTests.reset()
        }
    }

    test("only the button of the press now is released when its device is removed, not that of an earlier one") {
        setup("LX1Trigger")
        useBoth()
        // Resent alone, the state initialized before its up, which passes: nothing is left of it
        is(Suppress, downBy(BALL, X1, 10, 10, 1000))
        assert(waitTimesOut())
        val sent = takeSent(1, 1000)
        assertEquals(sent.flatMap(buttonOfInput), List((X1, true)))
        is(Pass, receive(sent.head))
        Context.initState
        is(Pass, upBy(BALL, X1, 10, 10, 1500))
        // The same button of the mouse, remapped (not held back by the trigger)
        Context.ForTests.setTrigger(DataID.LR)
        Remap.ForTests.setConfig(Remap.Config(true, Vector(Remap.Target.NoChange, Remap.Target.NoChange, Remap.Target.NoChange, Remap.Target.Button(1), Remap.Target.NoChange)))
        try {
            is(Suppress, downBy(MOUSE, X1, 10, 10, 2000))
            assertButtonsSent(List((Right, true)))
            disconnect(MOUSE)
            assertButtonsSent(List((Right, false)))
        }
        finally {
            Remap.ForTests.reset()
        }
    }

    test("the scroll mode of the double trigger pressed on two devices ends when either is removed") {
        for ((removed, left) <- List((BALL, MOUSE), (MOUSE, BALL))) {
            setup(LR)
            useBoth()
            is(Suppress, downBy(BALL, Left, 10, 10, 1000))
            is(Suppress, downBy(MOUSE, Right, 10, 10, 1050))
            scrolling()
            disconnect(303)
            scrolling()
            disconnect(removed)
            notScrolling()
            // The other button, still pressed, then clicks of the device that remains
            is(Suppress, upBy(left, if (left == MOUSE) Right else Left, 10, 10, 2000))
            for ((button, time) <- List((Middle, 3000), (X1, 3200))) {
                is(Pass, downBy(left, button, 10, 10, time))
                is(Pass, upBy(left, button, 10, 10, time + 50))
            }
            // The trigger works on it alone
            is(Suppress, downBy(left, Left, 10, 10, 4000))
            is(Suppress, downBy(left, Right, 10, 10, 4050))
            scrolling()
            is(Suppress, upBy(left, Left, 10, 10, 5000))
            is(Suppress, upBy(left, Right, 10, 10, 5050))
            notScrolling()
            noButtonSent()
        }
    }

    test("the scroll mode ends by its own button also after another device was removed with one pressed") {
        val OTHER = 303L
        for ((trigger, buttons) <- List((MIDDLE, List(Middle)), ("RightDragTrigger", List(Right)), (LR, List(Left, Right)))) {
            setup(trigger)
            connect(OTHER, """HID\VID_0003&PID_0003&REV_0100""")
            for ((b, i) <- buttons.zipWithIndex) is(Suppress, downBy(BALL, b, 10, 10, 1000 + 50 * i))
            scrolling()
            is(Suppress, moveBy(BALL, (40, 40), (30, 30), 1100))
            is(Pass, downBy(OTHER, X1, 10, 10, 1200))
            disconnect(OTHER)
            scrolling()
            for ((b, i) <- buttons.zipWithIndex) is(Suppress, upBy(BALL, b, 10, 10, 3000 + 50 * i))
            notScrolling()
            is(Pass, moveBy(BALL, (20, 20), (10, 10), 3200))
            noButtonSent()
        }
    }

    test("the button pressed now is not released for a press that ended while the devices were not told apart") {
        for (reopened <- List(false, true)) {
            setup(MIDDLE)
            Devices.setShown(true)
            Remap.ForTests.setConfig(Remap.Config(true, Vector(Remap.Target.NoChange, Remap.Target.NoChange, Remap.Target.NoChange, Remap.Target.Button(1), Remap.Target.NoChange)))
            try {
                is(Suppress, downBy(BALL, X1, 10, 10, 1000))
                assertButtonsSent(List((Right, true)))
                // The last device turned off is turned on
                setExcluded()
                if (reopened) Devices.setShown(false)
                is(Suppress, upBy(BALL, X1, 10, 10, 1500))
                assertButtonsSent(List((Right, false)))
                is(Suppress, downBy(MOUSE, X1, 10, 10, 2000))
                assertButtonsSent(List((Right, true)))
                Devices.setShown(true)
                disconnect(BALL)
                noButtonSent()
                is(Suppress, upBy(MOUSE, X1, 10, 10, 3000))
                assertButtonsSent(List((Right, false)))
            }
            finally {
                Remap.ForTests.reset()
                Devices.setShown(false)
            }
        }
    }
}
