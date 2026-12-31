package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import com.sun.jna.platform.win32.WinDef.HWND

import win32ex._
import win32ex.User32Ex._

// The input of the mice (WM_INPUT), sent to the message window (Windows.createMessageWindow): the moves
// that scroll, and which device each input is of (Devices). On the hook thread.
object RawInput {
    private val logger = Logger.getLogger()

    // A WM_INPUT (its lParam and its time, as the time of the hook events): the move of a device used
    // for scrolling (DeviceFilter.received) scrolls
    def procInput(hRawInput: Long, time: Int): Unit =
        Host.readRawInput(hRawInput).foreach(m =>
            if (DeviceFilter.received(time, m) && !m.absolute)
                Windows.sendWheelRaw(time, m.x, m.y))

    // WM_INPUT_DEVICE_CHANGE: a device (hDevice) connected or removed, told while registered for them
    // (Always)
    def procDeviceChange(change: Int, device: Long): Unit = change match {
        case GIDC_ARRIVAL => Devices.arrived(device)
        case GIDC_REMOVAL => Devices.removed(device)
        case _ => ()
    }

    // The next input in the queue handled now, as it would be from the message loop (its time is that of
    // its message), false if there is none. For the hook of a button: the input of the button, which
    // tells its device, is mostly already there (Devices).
    def handleNext(): Boolean = Host.takeRawInput(Windows.getMessageWindow) match {
        case Some(msg) =>
            try procInput(msg.lParam.longValue, msg.time)
            finally Host.releaseRawInput(msg)
            true
        case None => false
    }

    // When the input is received: never, in scroll mode only, or always, with the devices connected and
    // removed (a device has settings of its own, or the devices are shown: Devices)
    enum Registration {
        case Off, Scroll, Always
    }

    private var registration = Registration.Off

    private def registerMouse(flags: Int, hwnd: HWND): Boolean = {
        val rid = new RAWINPUTDEVICE().toArray(1).asInstanceOf[Array[RAWINPUTDEVICE]]
        rid(0).usUsagePage = HID_USAGE_PAGE_GENERIC
        rid(0).usUsage = HID_USAGE_GENERIC_MOUSE
        rid(0).dwFlags = flags
        rid(0).hwndTarget = hwnd
        Host.registerRawInputDevices(rid)
    }

    // Changes the registration (nothing if it is the same): the one there is now, as before if it failed.
    // Called by the triggers starting scroll mode, in the hook: no dialog, the hook would wait for it (no
    // mouse input, the dialog could not be closed). Only Devices calls it: it knows what needs the input.
    def register(wanted: Registration): Registration = {
        if (wanted != registration) {
            val hwnd = Windows.getMessageWindow
            val ok = wanted match {
                case Registration.Off => registerMouse(RIDEV_REMOVE, null)
                case Registration.Scroll => registerMouse(RIDEV_INPUTSINK, hwnd)
                case Registration.Always => registerMouse(RIDEV_INPUTSINK | RIDEV_DEVNOTIFY, hwnd)
            }
            if (ok)
                registration = wanted
            else
                logger.warn(s"Failed RawInput registration ($wanted): ${Windows.getLastErrorMessage}")
        }
        registration
    }

    def isAlways: Boolean = registration == Registration.Always
}
