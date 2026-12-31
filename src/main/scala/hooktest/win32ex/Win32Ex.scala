package hooktest.win32ex

import com.sun.jna.{ Native, Pointer, WString }
import com.sun.jna.ptr.{ ByReference, IntByReference, PointerByReference }
import com.sun.jna.platform.win32.{ BaseTSD, User32 }
import com.sun.jna.platform.win32.WinDef._

object User32Ex {
    // https://msdn.microsoft.com/library/ff468877.aspx
    val WM_MOUSEMOVE = 0x0200
    val WM_LBUTTONDOWN = 0x0201
    val WM_LBUTTONUP = 0x0202
    val WM_LBUTTONDBLCLK = 0x0203
    val WM_RBUTTONDOWN = 0x0204
    val WM_RBUTTONUP = 0x0205
    val WM_RBUTTONDBLCLK = 0x0206
    val WM_MBUTTONDOWN = 0x0207
    val WM_MBUTTONUP = 0x0208
    val WM_MBUTTONDBLCLK = 0x0209
    val WM_MOUSEWHEEL = 0x020A
    val WM_XBUTTONDOWN = 0x020B
    val WM_XBUTTONUP = 0x020C
    val WM_XBUTTONDBLCLK = 0x020D
    val WM_MOUSEHWHEEL = 0x020E

    // https://msdn.microsoft.com/library/ms646245.aspx
    // low-order
    val MK_LBUTTON = 0x0001
    val MK_RBUTTON = 0x0002
    val MK_SHIFT = 0x0004
    val MK_CONTROL = 0x0008
    val MK_MBUTTON = 0x0010
    val MK_XBUTTON1 = 0x0020
    val MK_XBUTTON2 = 0x0040

    // high-order
    val XBUTTON1 = 0x0001
    val XBUTTON2 = 0x0002

    // https://msdn.microsoft.com/library/ms646273.aspx
    val WHEEL_DELTA = 120
    val MOUSEEVENTF_ABSOLUTE = 0x8000
    val MOUSEEVENTF_HWHEEL = 0x01000
    val MOUSEEVENTF_MOVE = 0x0001
    val MOUSEEVENTF_LEFTDOWN = 0x0002
    val MOUSEEVENTF_LEFTUP = 0x0004
    val MOUSEEVENTF_RIGHTDOWN = 0x0008
    val MOUSEEVENTF_RIGHTUP = 0x0010
    val MOUSEEVENTF_MIDDLEDOWN = 0x0020
    val MOUSEEVENTF_MIDDLEUP = 0x0040
    val MOUSEEVENTF_WHEEL = 0x0800
    val MOUSEEVENTF_XDOWN = 0x0080
    val MOUSEEVENTF_XUP = 0x0100

    // https://msdn.microsoft.com/library/windows/desktop/ms648395.aspx
    val OCR_APPSTARTING = 32650
    val OCR_NORMAL = 32512
    val OCR_CROSS = 32515
    val OCR_HAND = 32649
    val OCR_HELP = 32651
    val OCR_IBEAM = 32513
    val OCR_NO = 32648
    val OCR_SIZEALL = 32646
    val OCR_SIZENESW = 32643
    val OCR_SIZENS = 32645
    val OCR_SIZENWSE = 32642
    val OCR_SIZEWE = 32644
    val OCR_UP = 32516
    val OCR_WAIT = 32514

    // https://msdn.microsoft.com/library/windows/desktop/ms724947.aspx
    val SPI_SETCURSORS = 0x0057
    // The characters scrolled by a notch of the horizontal wheel (a UINT; WHEEL_PAGESCROLL: a page)
    val SPI_GETWHEELSCROLLCHARS = 0x006C
    val WHEEL_PAGESCROLL = 0xFFFFFFFF

    // WM_HSCROLL and its requests (SB_LINELEFT, SB_LINERIGHT, SB_PAGELEFT, SB_PAGERIGHT,
    // SB_ENDSCROLL)
    val WM_HSCROLL = 0x0114
    val SB_LINELEFT = 0
    val SB_LINERIGHT = 1
    val SB_PAGELEFT = 2
    val SB_PAGERIGHT = 3
    val SB_ENDSCROLL = 8

    // The style (GWL_STYLE) of a ScrollBar control: vertical (SBS_VERT), a size box or grip
    // (SBS_SIZEBOX, SBS_SIZEGRIP: at the corner of a window, no scroll bar), else horizontal. Of a
    // window: WS_HSCROLL, WS_DISABLED (WinUser).
    val SBS_VERT = 0x0001
    val SBS_SIZEBOX = 0x0008
    val SBS_SIZEGRIP = 0x0010

    // ChangeWindowMessageFilter (for the process)
    val MSGFLT_ADD = 1

    val WM_QUERYENDSESSION = 0x0011
    val WM_ENDSESSION = 0x0016
    // WM_ENDSESSION (lParam): the application alone is closed, the session going on (the Restart
    // Manager)
    val ENDSESSION_CLOSEAPP = 0x1L
    // https://learn.microsoft.com/windows/win32/winmsg/wm-timer (wParam: the ID of the timer)
    val WM_TIMER = 0x0113
    val WM_INPUT = 0x00ff
    val RIM_INPUT = 0
    val RIM_INPUTSINK = 1

    val HID_USAGE_PAGE_GENERIC: Short  = 0x01
    val HID_USAGE_GENERIC_MOUSE: Short = 0x02

    val RIDEV_INPUTSINK = 0x00000100
    val RIDEV_REMOVE = 0x00000001
    // The arrivals and the removals of the devices too (WM_INPUT_DEVICE_CHANGE), also of those already
    // connected when it is registered
    val RIDEV_DEVNOTIFY = 0x00002000
    val WM_INPUT_DEVICE_CHANGE = 0x00fe
    val GIDC_ARRIVAL = 1
    val GIDC_REMOVAL = 2
    val RIDI_DEVICENAME = 0x20000007
    // PM_REMOVE, and the messages of QS_RAWINPUT (0x0400) only (WinUser.h has a name for the other
    // kinds, not for this one)
    val PM_REMOVE_RAWINPUT = 1 | (0x0400 << 16)
    // usButtonFlags: the down of the left, right, middle, X1 and X2 buttons, each followed by its up
    val RI_MOUSE_BUTTON_1_DOWN = 0x0001

    val RID_INPUT = 0x10000003
    val MOUSE_MOVE_RELATIVE = 0
    val MOUSE_MOVE_ABSOLUTE = 1
    //val RIM_TYPEMOUSE = 0

    val INSTANCE = Native.load("user32", classOf[User32ExTrait])
}

object NtDllEx {
    val INSTANCE = Native.load("ntdll", classOf[NtDllExTrait])
}

trait NtDllExTrait extends com.sun.jna.win32.StdCallLibrary {
    // The upper case of a char as the file system of Windows compares the names of files (not as
    // Java or .NET do: e.g. "ı" (U+0131) stays, not "I")
    def RtlUpcaseUnicodeChar(c: Char): Char
}

trait User32ExTrait extends User32
{
    // https://msdn.microsoft.com/library/windows/desktop/aa383751.aspx
    def LoadImageW(hinst: HINSTANCE, ptr: Pointer, uType: Int, xDesired: Int, yDesired: Int, load: Int): Pointer
    def SystemParametersInfoW(uiAction: Int, uiParam: Int, pvParam: Pointer, fWinIni: Int): Boolean
    def SetSystemCursor(hcur: Pointer, id: Int): Boolean
    def DestroyCursor(hCursor: Pointer): Boolean
    // For the process (all its windows, also those of AWT)
    def ChangeWindowMessageFilter(msg: Int, flag: Int): Boolean

    // Not in User32 of jna-platform. The point by value, as the API takes it.
    def WindowFromPoint(pt: POINT.ByValue): HWND

    def RegisterRawInputDevices(pRawInputDevices: Array[RAWINPUTDEVICE], uiNumDevices: Int, cbSize: Int): Boolean
    def GetRawInputData(hRawInput: Pointer, uiCommand: Int, pData: Pointer, pcbSize: ByReference, cbSizeHeader: Int): Int

    // The devices of RawInput (RAWINPUTDEVICELIST: hDevice, dwType; null: only their number), -1 if it
    // failed
    def GetRawInputDeviceList(pRawInputDeviceList: Pointer, puiNumDevices: IntByReference, cbSize: Int): Int
    // The size in characters for RIDI_DEVICENAME
    def GetRawInputDeviceInfoW(hDevice: Pointer, uiCommand: Int, pData: Array[Char], pcbSize: IntByReference): Int

    // The time of the last message got by GetMessage on this thread (as GetTickCount, the time of the
    // hook events). Not in User32 of jna-platform.
    def GetMessageTime(): Int

    // https://learn.microsoft.com/windows/win32/api/winuser/nf-winuser-registersuspendresumenotification
    // (HPOWERNOTIFY: null if it failed). Not in User32 of jna-platform.
    def RegisterSuspendResumeNotification(hRecipient: HWND, flags: Int): Pointer
    def UnregisterSuspendResumeNotification(handle: Pointer): Boolean

    // https://learn.microsoft.com/windows/win32/api/winuser/nf-winuser-settimer (nIDEvent and the
    // result: UINT_PTR, 0 if it failed; no TimerProc: WM_TIMER is sent to the window). Not in User32
    // of jna-platform.
    def SetTimer(hWnd: HWND, nIDEvent: BaseTSD.ULONG_PTR, uElapse: Int, lpTimerFunc: Pointer): BaseTSD.ULONG_PTR
    def KillTimer(hWnd: HWND, uIDEvent: BaseTSD.ULONG_PTR): Boolean

    // The desktop window of the shell (Program Manager). Not in User32 of jna-platform.
    def GetShellWindow(): HWND

    // The commands (W10Message). For one window (MSGFLT_ALLOW, 1: the message from the processes of
    // a lower integrity too, UIPI); pChangeFilterStruct may be null. Not in User32 of jna-platform.
    def ChangeWindowMessageFilterEx(hwnd: HWND, message: Int, action: Int, pChangeFilterStruct: Pointer): Boolean

    // The class a window is of (e.g. ScrollBar for a superclass of it: WindowsForms10.ScrollBar...):
    // the length of its name, 0 if it failed. Not in User32 of jna-platform.
    def RealGetWindowClassW(hwnd: HWND, ptszClassName: Array[Char], cchClassNameMax: Int): Int

    // Whether it was posted (that of User32 of jna-platform returns nothing)
    def PostMessageW(hWnd: HWND, msg: Int, wParam: WPARAM, lParam: LPARAM): Boolean

    // 0 if it failed or timed out. The result is a DWORD_PTR (that of User32 of jna-platform takes a
    // DWORD, 4 bytes: too small on 64-bit).
    def SendMessageTimeoutW(hWnd: HWND, msg: Int, wParam: WPARAM, lParam: LPARAM, fuFlags: Int, uTimeout: Int,
                            lpdwResult: BaseTSD.ULONG_PTRByReference): LRESULT
}
// The apps (UWP and the packaged programs) known by their AUMID (Application User Model ID):
// Host.appIdOfProcess, Host.appIdOfFrame, Apps. The replacement of a file: AtomicFile. The lock of
// a file: PreventMultiInstance. Not in jna-platform.
object Kernel32Ex {
    val REPLACEFILE_IGNORE_MERGE_ERRORS = 0x2

    // APPLICATION_USER_MODEL_ID_MAX_LENGTH (with the null at the end)
    val AUMID_MAX_LENGTH = 130

    val INSTANCE = Native.load("kernel32", classOf[Kernel32ExTrait])

    // The path given to a function of Windows called directly (CreateFileW, ReplaceFileW): W10Wheel is
    // not long path aware (no longPathAware in a manifest), so a long full path fails there, which
    // the file APIs of Java open (they add the prefix of an extended-length path themselves, from
    // 248 characters). The same prefix here: \\?\ (\\?\UNC\ for a network path), on the full path
    // normalized (Windows does not normalize an extended-length path).
    def win32Path(path: java.nio.file.Path): String = {
        val full = path.toAbsolutePath.normalize.toString
        if (full.length < 248 || full.startsWith("""\\?\""") || full.startsWith("""\\.\""")) full
        else if (full.startsWith("""\\""")) """\\?\UNC\""" + full.substring(2)
        else """\\?\""" + full
    }
}

trait Kernel32ExTrait extends com.sun.jna.win32.StdCallLibrary {
    // ERROR_SUCCESS (0), or e.g. APPMODEL_ERROR_NO_APPLICATION (15703: not a packaged process). The
    // length counts the null at the end. PROCESS_QUERY_LIMITED_INFORMATION is enough.
    def GetApplicationUserModelId(hProcess: com.sun.jna.platform.win32.WinNT.HANDLE, length: IntByReference,
                                  buffer: Array[Char]): Int

    // The packages of a family: with no buffers, ERROR_INSUFFICIENT_BUFFER with their count and the
    // length of the buffer of their full names (in chars). The names point into the buffer.
    def GetPackagesByPackageFamily(family: WString, count: IntByReference, names: Pointer,
                                   bufferLength: IntByReference, buffer: Pointer): Int

    // The folder of a package (its length in chars, with the null)
    def GetPackagePathByFullName(fullName: WString, length: IntByReference, path: Array[Char]): Int

    // A file replaced by another one, keeping its attributes and its permissions. No backup if null;
    // the last two are reserved (null).
    def ReplaceFileW(replaced: WString, replacement: WString, backup: WString, flags: Int, exclude: Pointer,
                     reserved: Pointer): Boolean

    // A part of a file locked (its offset and length, each in two halves), not waited for: fails with
    // ERROR_LOCK_VIOLATION if another handle has a lock in it. Released when the handle is closed.
    def LockFile(file: com.sun.jna.platform.win32.WinNT.HANDLE, offsetLow: Int, offsetHigh: Int, lengthLow: Int,
                 lengthHigh: Int): Boolean
}

object CfgMgr32Ex {
    val INSTANCE = Native.load("cfgmgr32", classOf[CfgMgr32ExTrait])
}

// The properties of a device, from the path of its interface (that of RIDI_DEVICENAME). CR_SUCCESS (0)
// if they succeeded. key: a DEVPROPKEY (a GUID and a number). The sizes in bytes.
trait CfgMgr32ExTrait extends com.sun.jna.win32.StdCallLibrary {
    def CM_Get_Device_Interface_PropertyW(deviceInterface: WString, key: Pointer, kind: IntByReference, buffer: Pointer,
                                          size: IntByReference, flags: Int): Int
    def CM_Locate_DevNodeW(node: IntByReference, deviceId: WString, flags: Int): Int
    def CM_Get_DevNode_PropertyW(node: Int, key: Pointer, kind: IntByReference, buffer: Pointer, size: IntByReference,
                                 flags: Int): Int
}

object HidEx {
    val INSTANCE = Native.load("hid", classOf[HidExTrait])
}

trait HidExTrait extends com.sun.jna.win32.StdCallLibrary {
    // The name of the product, in the device itself. The size in bytes. A BOOLEAN (a byte, not a BOOL).
    def HidD_GetProductString(device: com.sun.jna.platform.win32.WinNT.HANDLE, buffer: Pointer, size: Int): Byte
}

object Shell32Ex {
    val SHGFI_ICON = 0x100
    val SHGFI_DISPLAYNAME = 0x200
    val SHGFI_SMALLICON = 0x1
    val SHGFI_PIDL = 0x8

    val INSTANCE = Native.load("shell32", classOf[Shell32ExTrait])
}

trait Shell32ExTrait extends com.sun.jna.win32.StdCallLibrary {
    // An IPropertyStore of a window (its pointer, released by Release, the 3rd of its table)
    // riid: the 16 bytes of the IID
    def SHGetPropertyStoreForWindow(hwnd: HWND, riid: Pointer, ppv: PointerByReference): Int

    // The item of a parsing name (e.g. shell:AppsFolder\<AUMID>): a PIDL freed by CoTaskMemFree
    def SHParseDisplayName(name: WString, pbc: Pointer, ppidl: PointerByReference, sfgaoIn: Int, psfgaoOut: Pointer): Int

    // Of a PIDL (SHGFI_PIDL) or a path: null (0) if it fails. An icon got (SHGFI_ICON) is destroyed
    // by DestroyIcon.
    def SHGetFileInfoW(pidl: Pointer, attributes: Int, info: SHFILEINFO, size: Int, flags: Int): Pointer
    def SHGetFileInfoW(path: WString, attributes: Int, info: SHFILEINFO, size: Int, flags: Int): Pointer
}

object Advapi32Ex {
    val INSTANCE = Native.load("advapi32", classOf[Advapi32ExTrait])
}

trait Advapi32ExTrait extends com.sun.jna.win32.StdCallLibrary {
    // Whether the token (null: of this thread, or of the process if it does not impersonate) has the
    // SID enabled (e.g. a group, not one for deny only): isMember not 0
    def CheckTokenMembership(token: Pointer, sid: Pointer, isMember: IntByReference): Boolean
}

object Ole32Ex {
    val INSTANCE = Native.load("ole32", classOf[Ole32ExTrait])
}

trait Ole32ExTrait extends com.sun.jna.win32.StdCallLibrary {
    def PropVariantClear(pvar: Pointer): Int
}

object DwmapiEx {
    // DWMWA_CLOAKED: not 0 if the window is cloaked (e.g. a suspended UWP app, or on another
    // virtual desktop)
    val DWMWA_CLOAKED = 14

    val INSTANCE = Native.load("dwmapi", classOf[DwmapiExTrait])
}

trait DwmapiExTrait extends com.sun.jna.win32.StdCallLibrary {
    def DwmGetWindowAttribute(hwnd: HWND, attribute: Int, value: IntByReference, size: Int): Int
}

object WinmmEx {
    // A sound in memory (pszSound: a WAV file image, SND_MEMORY), played asynchronously (SND_ASYNC):
    // its memory must stay valid while it plays. With null, the sound playing is stopped.
    val SND_ASYNC = 0x0001
    val SND_NODEFAULT = 0x0002
    val SND_MEMORY = 0x0004

    val INSTANCE = Native.load("winmm", classOf[WinmmExTrait])
}

trait WinmmExTrait extends com.sun.jna.win32.StdCallLibrary {
    def PlaySoundW(pszSound: Pointer, hmod: Pointer, fdwSound: Int): Boolean
}

object WinHttpEx {
    // The proxy of the settings of Windows, a script or its detection included
    val WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY = 4
    val WINHTTP_FLAG_SECURE = 0x00800000
    val WINHTTP_QUERY_STATUS_CODE = 19
    val WINHTTP_QUERY_FLAG_NUMBER = 0x20000000
    // The address of a request: where its redirections ended, once answered
    val WINHTTP_OPTION_URL = 34
    val INTERNET_DEFAULT_HTTPS_PORT: Short = 443

    val INSTANCE = Native.load("winhttp", classOf[WinHttpExTrait])
}

// The handles (HINTERNET: null if it fails) are closed by WinHttpCloseHandle
trait WinHttpExTrait extends com.sun.jna.win32.StdCallLibrary {
    def WinHttpOpen(agent: WString, accessType: Int, proxy: WString, proxyBypass: WString, flags: Int): Pointer

    // In milliseconds, for each step: not for the whole request
    def WinHttpSetTimeouts(handle: Pointer, resolve: Int, connect: Int, send: Int, receive: Int): Boolean

    def WinHttpConnect(session: Pointer, server: WString, port: Short, reserved: Int): Pointer
    def WinHttpOpenRequest(connection: Pointer, verb: WString, path: WString, version: WString, referrer: WString,
                           acceptTypes: Pointer, flags: Int): Pointer

    // context: a DWORD_PTR (null: 0)
    def WinHttpSendRequest(request: Pointer, headers: WString, headersLength: Int, optional: Pointer,
                           optionalLength: Int, totalLength: Int, context: Pointer): Boolean
    def WinHttpReceiveResponse(request: Pointer, reserved: Pointer): Boolean

    // size, in bytes: of the buffer, then of what is written to it
    def WinHttpQueryHeaders(request: Pointer, infoLevel: Int, name: WString, buffer: IntByReference,
                            size: IntByReference, index: Pointer): Boolean
    def WinHttpQueryOption(handle: Pointer, option: Int, buffer: Pointer, size: IntByReference): Boolean

    def WinHttpCloseHandle(handle: Pointer): Boolean
}
