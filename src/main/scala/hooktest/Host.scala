package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import scala.util.Using

import com.sun.jna.{ Native, Pointer, WString }
import com.sun.jna.platform.win32.{ BaseTSD, Guid, Kernel32, Kernel32Util, User32, Win32Exception, WinBase, WinNT, WinUser }
import com.sun.jna.platform.win32.COM.Unknown
import com.sun.jna.platform.win32.WinDef._
import com.sun.jna.platform.win32.WinUser.{ HHOOK, INPUT, LowLevelKeyboardProc, MSG, WINDOWINFO }
import com.sun.jna.platform.win32.WinUser.{ KBDLLHOOKSTRUCT => KHookInfo }
import com.sun.jna.platform.win32.WinUser.{ MSLLHOOKSTRUCT => HookInfo }
import com.sun.jna.ptr.{ IntByReference, PointerByReference }

import win32ex._

// The calls to Windows of the triggers' handlers that act on the desktop (the input sent, the
// cursor changed, RawInput registered, the next hook called) or read its state (the keys down, the
// cursor, the window under a point and its program). The program uses them as they are; the tests
// replace them, so that they neither send input nor change the cursor, and tell what the handlers
// did. As W10Wheel.NET's Host.
object Host {
    private val u32 = User32.INSTANCE
    private val u32ex = User32Ex.INSTANCE
    private val k32 = Kernel32.INSTANCE
    private val logger = Logger.getLogger()

    // One input sent (SendInput): whether it was
    @volatile var sendInput: INPUT => Boolean =
        input => u32.SendInput(new DWORD(1), Array(input), input.size()).intValue() == 1

    // The clicks of the notches sent in Real Wheel Mode, when the notch sound is enabled (NotchSound)
    @volatile var playNotches: Int => Unit =
        n => NotchSound.play(n)

    // The state of a key now (GetAsyncKeyState)
    @volatile var getAsyncKeyState: Int => Short =
        vk => u32.GetAsyncKeyState(vk)

    // A system cursor (id) set to a copy of the cursor (SetSystemCursor destroys the copy only if
    // it succeeds: destroyed here otherwise)
    @volatile var setSystemCursor: (HICON, Int) => Unit = (icon, id) => {
        val copy = u32.CopyIcon(icon)
        val h = if (copy == null) null else copy.getPointer
        if (h != null && !u32ex.SetSystemCursor(h, id))
            u32ex.DestroyCursor(h)
    }

    // The system cursors reloaded (SPI_SETCURSORS): whether it succeeded
    @volatile var restoreSystemCursors: () => Boolean =
        () => u32ex.SystemParametersInfoW(User32Ex.SPI_SETCURSORS, 0, null, 0)

    // RegisterRawInputDevices
    @volatile var registerRawInputDevices: Array[RAWINPUTDEVICE] => Boolean =
        rid => u32ex.RegisterRawInputDevices(rid, rid.length, rid(0).size)

    // A mouse input of WM_INPUT: its device (hDevice; 0: of other software, or a touchpad), whether its
    // move is a position (absolute), its buttons (RI_MOUSE_BUTTON_1_DOWN...), and its move
    final case class RawMouse(device: Long, absolute: Boolean, buttons: Int, x: Int, y: Int)

    // The buffer of readRawInput (the hook thread only) and the input in it, kept: made larger if an
    // input needs it. The memory left is freed by the GC (Cleaner).
    private lazy val rawInputSize = new RAWINPUT().size()
    private lazy val rawHeaderSize = new RAWINPUTHEADER().size()
    private var rawBuffer: com.sun.jna.Memory = null
    private var rawInput: RAWINPUT = null

    private def growRawBuffer(size: Int): Unit = {
        rawBuffer = new com.sun.jna.Memory(size)
        rawInput = new RAWINPUT(rawBuffer)
    }

    // The mouse input of a WM_INPUT (its lParam): None if it cannot be read, or is not of a mouse
    @volatile var readRawInput: Long => Option[RawMouse] = hRawInput => {
        if (rawBuffer == null)
            growRawBuffer(256)
        val size = new IntByReference
        // -1 if it failed, size the one needed if the buffer is too small
        def read(): Int = {
            size.setValue(rawBuffer.size.toInt)
            u32ex.GetRawInputData(new Pointer(hRawInput), User32Ex.RID_INPUT, rawBuffer, size, rawHeaderSize)
        }
        var n = read()
        if (n < 0 && size.getValue > rawBuffer.size) {
            growRawBuffer(size.getValue)
            n = read()
        }
        // Not smaller than RAWINPUT: it is read whole from the buffer
        if (n < rawInputSize)
            None
        else {
            rawInput.read()
            val header = rawInput.header
            val mouse = rawInput.mouse
            if (header.dwType != WinUser.RIM_TYPEMOUSE)
                None
            else
                // usFlags can have other bits with a relative move (e.g. MOUSE_MOVE_NOCOALESCE)
                Some(RawMouse(device = if (header.hDevice == null) 0L else Pointer.nativeValue(header.hDevice.getPointer),
                              absolute = (mouse.usFlags & User32Ex.MOUSE_MOVE_ABSOLUTE) != 0,
                              buttons = mouse.usButtonFlags & 0xFFFF,
                              x = mouse.lLastX, y = mouse.lLastY))
        }
    }

    // The next WM_INPUT of a window taken from the queue, None if there is none. Only this message: no
    // timer nor other message is handled. PeekMessage can give WM_QUIT whatever the message asked:
    // posted again (it ends the loop of the hook thread: HookThread.quit).
    @volatile var takeRawInput: HWND => Option[MSG] = hWnd => {
        val msg = new MSG
        if (!u32.PeekMessage(msg, hWnd, User32Ex.WM_INPUT, User32Ex.WM_INPUT, User32Ex.PM_REMOVE_RAWINPUT))
            None
        else if (msg.message == User32Ex.WM_INPUT)
            Some(msg)
        else {
            if (msg.message == WinUser.WM_QUIT)
                u32.PostQuitMessage(msg.wParam.intValue)
            None
        }
    }

    // Once a WM_INPUT taken has been read: Windows frees it (DefWindowProc)
    @volatile var releaseRawInput: MSG => Unit =
        msg => u32.DefWindowProc(msg.hWnd, msg.message, msg.wParam, msg.lParam)

    // Whether the left and the right button are exchanged in Windows
    @volatile var areButtonsSwapped: () => Boolean =
        () => u32.GetSystemMetrics(WinUser.SM_SWAPBUTTON) != 0

    // The mice connected (their hDevice): None if the list cannot be read
    @volatile var rawMice: () => Option[Seq[Long]] = () => {
        // RAWINPUTDEVICELIST: hDevice (a pointer), dwType, padded
        val itemSize = 16
        // Again if one has been connected between the two calls
        @scala.annotation.tailrec
        def read(tries: Int): Option[Seq[Long]] = {
            val count = new IntByReference
            if (u32ex.GetRawInputDeviceList(null, count, itemSize) < 0)
                None
            else if (count.getValue == 0)
                Some(Seq.empty)
            else {
                val mice = Using.resource(new com.sun.jna.Memory(count.getValue.toLong * itemSize)) { list =>
                    val n = u32ex.GetRawInputDeviceList(list, count, itemSize)
                    Option.when(n >= 0)((0 until n).map(_.toLong * itemSize)
                        .filter(at => list.getInt(at + 8) == WinUser.RIM_TYPEMOUSE).map(list.getLong))
                }
                if (mice.isEmpty && tries > 1) read(tries - 1)
                else mice
            }
        }
        read(3)
    }

    // The path of a device (its interface), None if it cannot be read (e.g. removed)
    @volatile var devicePath: Long => Option[String] = hDevice => {
        val buffer = new Array[Char](1024)
        val n = u32ex.GetRawInputDeviceInfoW(new Pointer(hDevice), User32Ex.RIDI_DEVICENAME, buffer,
                                             new IntByReference(buffer.length))
        Option.when(n > 0)(Native.toString(buffer)).filter(_.nonEmpty)
    }

    // A DEVPROPKEY: a GUID and a number
    private def devPropKey(guid: String, pid: Int): Pointer = {
        val m = new com.sun.jna.Memory(20)
        m.write(0, guidBytes(guid), 0, 16)
        m.setInt(16, pid)
        m
    }
    private lazy val DEVPKEY_Device_InstanceId = devPropKey("{78C34FC8-104A-4ACA-9EA4-524D52996E57}", 256)
    private lazy val DEVPKEY_Device_HardwareIds = devPropKey("{A45C254E-DF1C-4EFD-8020-67D146A850E0}", 3)

    // The first hardware ID of a device, from its path. About 1 ms, more for some: not on the hook
    // thread.
    @volatile var hardwareId: String => Option[String] = path => {
        val cm = CfgMgr32Ex.INSTANCE
        val BUFFER_SIZE = 4096
        Using.resource(new com.sun.jna.Memory(BUFFER_SIZE + 2)) { buffer =>
            val kind = new IntByReference
            val size = new IntByReference
            // The first text read by f (the hardware IDs are a list of them), size its bytes. An empty
            // ID would be that of the root of all the devices.
            def textBy(f: => Int): Option[String] = {
                size.setValue(BUFFER_SIZE)
                if (f != 0) None
                else {
                    buffer.setShort(size.getValue, 0)
                    Some(buffer.getWideString(0)).filter(_.nonEmpty)
                }
            }
            textBy(cm.CM_Get_Device_Interface_PropertyW(new WString(path), DEVPKEY_Device_InstanceId, kind, buffer, size, 0))
                .flatMap(instanceId => {
                    val node = new IntByReference
                    if (cm.CM_Locate_DevNodeW(node, new WString(instanceId), 0) != 0) None
                    else textBy(cm.CM_Get_DevNode_PropertyW(node.getValue, DEVPKEY_Device_HardwareIds, kind, buffer, size, 0))
                })
        }
    }

    // The name of the product of a device, as the device tells it (often that of its receiver), from
    // its path. None if it has none (e.g. PS/2). Opened with no access: a mouse cannot be opened for
    // reading.
    @volatile var productName: String => Option[String] = path => {
        val handle = k32.CreateFile(path, 0, WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE, null, WinNT.OPEN_EXISTING, 0, null)
        if (handle == null || handle == WinBase.INVALID_HANDLE_VALUE)
            None
        else {
            try {
                val SIZE = 254
                Using.resource(new com.sun.jna.Memory(SIZE + 2)) { buffer =>
                    buffer.clear()
                    if (HidEx.INSTANCE.HidD_GetProductString(handle, buffer, SIZE) == 0) None
                    else Some(buffer.getWideString(0).strip).filter(_.nonEmpty)
                }
            }
            finally {
                k32.CloseHandle(handle)
            }
        }
    }

    // Run on another thread, not waited for
    @volatile var runApart: (() => Unit) => Unit = f => {
        val t = new Thread(() => {
            try f()
            catch { case e: Exception => logger.warn(s"runApart: $e") }
        }, "W10Wheel lookup")
        t.setDaemon(true)
        t.start()
    }

    // CallNextHookEx of the mouse and keyboard hooks
    @volatile var callNextMouseHook: (HHOOK, Int, WPARAM, HookInfo) => LRESULT =
        (hhk, nCode, wParam, info) => callNextHook(hhk, nCode, wParam, info.getPointer)

    @volatile var callNextKeyboardHook: (HHOOK, Int, WPARAM, KHookInfo) => LRESULT =
        (hhk, nCode, wParam, info) => callNextHook(hhk, nCode, wParam, info.getPointer)

    private def callNextHook(hhk: HHOOK, nCode: Int, wParam: WPARAM, ptr: Pointer): LRESULT =
        u32.CallNextHookEx(hhk, nCode, wParam, new LPARAM(Pointer.nativeValue(ptr)))

    // The keyboard hook installed (SetWindowsHookEx): null if it could not be
    @volatile var installKeyboardHook: LowLevelKeyboardProc => HHOOK =
        proc => Windows.setHook(proc)

    // A keyboard hook removed (UnhookWindowsHookEx): whether it was
    @volatile var removeKeyboardHook: HHOOK => Boolean =
        hhk => Windows.unhook(hhk)

    // The cursor position (GetCursorPos): None if it cannot be read
    @volatile var getCursorPos: () => Option[POINT] = () => {
        val pt = new POINT
        if (u32.GetCursorPos(pt)) Some(pt) else None
    }

    // The window at a point (WindowFromPoint: null if none), its top-level window (GetAncestor
    // GA_ROOT), the process of a window (GetWindowThreadProcessId: 0 if the window is gone) and the
    // full path of a process (None if it cannot be read)
    @volatile var windowFromPoint: POINT => HWND =
        pt => u32ex.WindowFromPoint(new POINT.ByValue(pt.x, pt.y))

    @volatile var rootWindow: HWND => HWND =
        hWnd => u32.GetAncestor(hWnd, WinUser.GA_ROOT)

    @volatile var processIdOfWindow: HWND => Int = hWnd => {
        val pid = new IntByReference
        u32.GetWindowThreadProcessId(hWnd, pid)
        pid.getValue
    }

    // The windows of H-Scroll Compatibility (Windows.hScrollTargetOf): the style of a window
    // (GWL_STYLE), whether it is visible (its parents too), its class (the real one: ScrollBar for a
    // superclass of it, e.g. the HScrollBar of WinForms), its parent (GA_PARENT: the desktop for a
    // top-level window, null if none), and its children (not theirs). None sends a message to the
    // window (it could wait for a program that does not answer).
    @volatile var windowStyle: HWND => Long =
        hWnd => u32.GetWindowLongPtr(hWnd, WinUser.GWL_STYLE).longValue

    @volatile var isWindowVisible: HWND => Boolean =
        hWnd => u32.IsWindowVisible(hWnd)

    @volatile var className: HWND => String = hWnd => {
        val name = new Array[Char](64)
        if (u32ex.RealGetWindowClassW(hWnd, name, name.length) > 0) Native.toString(name) else ""
    }

    @volatile var parentWindow: HWND => HWND =
        hWnd => u32.GetAncestor(hWnd, WinUser.GA_PARENT)

    // The children of a window (not theirs): one after another by FindWindowEx (EnumChildWindows
    // goes through all the windows in it), each once (the order may change meanwhile)
    @volatile var childWindows: HWND => List[HWND] = hWnd => {
        if (hWnd == null)
            Nil
        else {
            val seen = scala.collection.mutable.Set.empty[HWND]
            @scala.annotation.tailrec
            def loop(after: HWND, children: List[HWND]): List[HWND] = {
                val child = u32.FindWindowEx(hWnd, after, null, null)
                if (child == null || !seen.add(child)) children.reverse else loop(child, child :: children)
            }
            loop(null, Nil)
        }
    }

    // The rectangle of a window on the screen (physical coordinates, the JVM being per-monitor DPI
    // aware), None if it cannot be read
    @volatile var windowRect: HWND => Option[java.awt.Rectangle] = hWnd => {
        val r = new RECT
        if (u32.GetWindowRect(hWnd, r)) Some(r.toRectangle) else None
    }

    // The same of its client area (not its title bar and frame: its children are shown only in
    // it). By GetWindowInfo, not GetClientRect and ClientToScreen: of a right-to-left window
    // (mirrored), that gives the right edge as its left.
    @volatile var clientRect: HWND => Option[java.awt.Rectangle] = hWnd => {
        val wi = new WINDOWINFO
        if (u32.GetWindowInfo(hWnd, wi)) Some(wi.rcClient.toRectangle) else None
    }

    // A message posted to a window (WM_HSCROLL), lParam a window's handle (0: none): false if it
    // could not be (e.g. to a program of an administrator, W10Wheel not being one)
    @volatile var postMessage: (HWND, Int, Int, Long) => Boolean =
        (hWnd, msg, wParam, lParam) => u32ex.PostMessageW(hWnd, msg, new WPARAM(wParam), new LPARAM(lParam))

    // The characters scrolled by a notch (120) of the horizontal wheel, as set in Windows
    // (SPI_GETWHEELSCROLLCHARS; WHEEL_PAGESCROLL: a page): 3, its default, if it cannot be read
    @volatile var wheelScrollChars: () => Int = () => {
        val n = new IntByReference
        if (u32ex.SystemParametersInfoW(User32Ex.SPI_GETWHEELSCROLLCHARS, 0, n.getPointer, 0)) n.getValue else 3
    }

    // The timer of the double trigger's wait (EventWaiter): started for a time (ms) with what to
    // call when it ticks (once), and stopped. A timer of the message window (SetTimer: WM_TIMER,
    // see timerTicked): it ticks on the hook thread, between the hook's calls, so the wait
    // needs no thread of its own. Each start has a timer ID of its own: a tick of a timer stopped
    // or started again is not raised. Whether it was started: not without the message window, nor
    // if SetTimer fails (EventWaiter.start then times out at once). The tests tick it themselves.
    private var waitTick: () => Unit = () => ()
    private var waitTimerId = 0L

    private def killWaitTimer(): Unit = {
        if (waitTimerId != 0) {
            u32ex.KillTimer(Windows.getMessageWindow, new BaseTSD.ULONG_PTR(waitTimerId))
            waitTimerId = 0
        }
    }

    // The timers of the message window (the wait's and the inertial scroll's): their IDs any but 0,
    // each start another one
    private var lastTimerId = 0L

    // A timer of the message window, ticking each ms until KillTimer: its ID, None if it could not
    // be started
    private def startTimer(ms: Int): Option[Long] = {
        val hwnd = Windows.getMessageWindow
        if (hwnd == null)
            None
        else {
            lastTimerId = lastTimerId % 0x7FFFFFFFL + 1
            if (u32ex.SetTimer(hwnd, new BaseTSD.ULONG_PTR(lastTimerId), math.max(ms, 10), null).longValue != 0)
                Some(lastTimerId)
            else {
                logger.warn(s"SetTimer: ${Windows.getLastErrorMessage}")
                None
            }
        }
    }

    @volatile var startWaitTimer: (Int, () => Unit) => Boolean = (ms, tick) => {
        killWaitTimer()
        waitTick = tick
        waitTimerId = startTimer(ms).getOrElse(0)
        waitTimerId != 0
    }

    @volatile var stopWaitTimer: () => Unit = () => killWaitTimer()

    // The time now of the messages (GetMessageTime, the time of a move) and of the hook events, in ms
    @volatile var tickCount: () => Int =
        () => k32.GetTickCount()

    // The clock of the inertial scroll (Inertia), in ms from any point
    @volatile var milliseconds: () => Double =
        () => System.nanoTime / 1000000.0

    // The timer of the inertial scroll (Inertia): started with what to call at each tick, until
    // stopped. As the wait's, it ticks on the hook thread; as often as Windows gives the ticks (about
    // 16 ms). Whether it was started (as startWaitTimer).
    private var glideTick: () => Unit = () => ()
    private var glideTimerId = 0L

    private def killGlideTimer(): Unit = {
        if (glideTimerId != 0) {
            u32ex.KillTimer(Windows.getMessageWindow, new BaseTSD.ULONG_PTR(glideTimerId))
            glideTimerId = 0
        }
    }

    @volatile var startGlideTimer: (() => Unit) => Boolean = tick => {
        killGlideTimer()
        glideTick = tick
        glideTimerId = startTimer(10).getOrElse(0)
        glideTimerId != 0
    }

    @volatile var stopGlideTimer: () => Unit = () => killGlideTimer()

    // WM_TIMER of the message window (Windows), on the hook thread: the tick of the wait (once) or of
    // the inertial scroll, if it is the timer running
    def timerTicked(id: Long): Unit = {
        if (id != 0) {
            if (id == waitTimerId) {
                killWaitTimer()
                waitTick()
            }
            else if (id == glideTimerId)
                glideTick()
        }
    }

    // Whether W10Wheel runs as administrator (Admin.isAdmin, read once): remapping works only then
    // (Remap.isActive). The tests replace it.
    @volatile var isAdmin: () => Boolean =
        () => Admin.isAdmin

    // PROCESS_QUERY_LIMITED_INFORMATION is enough for QueryFullProcessImageName (also a process
    // running as administrator, or of another user, when W10Wheel is not)
    @volatile var fullPathOfProcess: Int => Option[String] = processId => {
        val hProcess = k32.OpenProcess(WinNT.PROCESS_QUERY_LIMITED_INFORMATION, false, processId)
        if (hProcess == null)
            None
        else {
            try {
                Some(Kernel32Util.QueryFullProcessImageName(hProcess, 0))
            }
            catch {
                case _: Win32Exception => None
            }
            finally {
                k32.CloseHandle(hProcess)
            }
        }
    }

    // The AUMID of a process (GetApplicationUserModelId): None if it is not of a packaged app (UWP,
    // or a packaged program such as the Notepad of Windows 11) or cannot be read
    @volatile var appIdOfProcess: Int => Option[String] = processId => {
        val hProcess = k32.OpenProcess(WinNT.PROCESS_QUERY_LIMITED_INFORMATION, false, processId)
        if (hProcess == null)
            None
        else {
            try {
                val buffer = new Array[Char](Kernel32Ex.AUMID_MAX_LENGTH + 1)
                val length = new IntByReference(buffer.length)
                if (Kernel32Ex.INSTANCE.GetApplicationUserModelId(hProcess, length, buffer) == 0) {
                    val id = Native.toString(buffer)
                    if (id.isEmpty) None else Some(id)
                }
                else
                    None
            }
            finally {
                k32.CloseHandle(hProcess)
            }
        }
    }

    // The frame of a UWP app: a top-level window of ApplicationFrameHost.exe, whose process is the
    // same for all the UWP apps (e.g. Calculator, Settings), the app in a child window (CoreWindow)
    // of its own
    def isAppFrame(hWnd: HWND): Boolean = {
        val name = new Array[Char](64)
        u32.GetClassName(hWnd, name, name.length) > 0 && Native.toString(name) == "ApplicationFrameWindow"
    }

    // The bytes of a GUID as it is in memory
    private def guidBytes(guid: String): Array[Byte] = {
        val g = new Guid.GUID(guid)
        g.write()
        g.getPointer.getByteArray(0, 16)
    }

    // IID_IPropertyStore, in memory of its own: written once, then only read (by the hook thread and
    // the lookups of the settings dialog at once), not a Structure written at each call
    private val IID_IPropertyStore = {
        val m = new com.sun.jna.Memory(16)
        m.write(0, guidBytes("{886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99}"), 0, 16)
        m
    }
    // PKEY_AppUserModel_ID: {9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3}, 5
    private val PKEY_BYTES = guidBytes("{9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3}")

    // IPropertyStore: GetValue, the 6th of its table (after the 3 of IUnknown and GetCount, GetAt)
    private class PropertyStore(p: Pointer) extends Unknown(p) {
        def GetValue(key: Pointer, pv: Pointer): Int = _invokeNativeInt(5, Array[AnyRef](getPointer, key, pv))
    }

    // The AUMID set on a window (PKEY_AppUserModel_ID of SHGetPropertyStoreForWindow):
    // ApplicationFrameHost sets the one of its app on a frame. The IPropertyStore is released
    // however GetValue ends. The buffer freed at once (it runs in the hook). Any success
    // (an HRESULT not negative) is one: GetValue gives S_FALSE (1) with the AUMID on a thread
    // without COM (the hook thread).
    private def appIdOfWindowProperty(hWnd: HWND): Option[String] = {
        val ref = new PointerByReference
        if (Shell32Ex.INSTANCE.SHGetPropertyStoreForWindow(hWnd, IID_IPropertyStore, ref) < 0 || ref.getValue == null)
            None
        else {
            val store = new PropertyStore(ref.getValue)
            try {
                // The PROPERTYKEY (20 bytes) at 0, the PROPVARIANT (16 or 24 bytes) at 32: zeroed
                // (VT_EMPTY, cleared also if GetValue fails)
                Using.resource(new com.sun.jna.Memory(64)) { buffer =>
                    buffer.clear()
                    buffer.write(0, PKEY_BYTES, 0, 16)
                    buffer.setInt(16, 5)
                    try {
                        val result = store.GetValue(buffer, buffer.share(32))
                        // VT_LPWSTR (31): a string after the type and 3 reserved words (8 bytes)
                        if (result >= 0 && buffer.getShort(32) == 31) {
                            val p = buffer.getPointer(40)
                            val s = if (p == null) "" else p.getWideString(0)
                            if (s.isEmpty) None else Some(s)
                        }
                        else
                            None
                    }
                    finally {
                        Ole32Ex.INSTANCE.PropVariantClear(buffer.share(32))
                    }
                }
            }
            finally {
                store.Release()
            }
        }
    }

    // The AUMID of the app in a frame (isAppFrame): set on the frame, else of the process of its
    // CoreWindow. None if it is not a frame, or the app is not found.
    @volatile var appIdOfFrame: HWND => Option[String] = hWnd => {
        if (!isAppFrame(hWnd))
            None
        else
            appIdOfWindowProperty(hWnd).orElse {
                val core = u32.FindWindowEx(hWnd, null, "Windows.UI.Core.CoreWindow", null)
                if (core == null)
                    None
                else {
                    val processId = processIdOfWindow(core)
                    if (processId == 0) None else appIdOfProcess(processId)
                }
            }
    }
}
