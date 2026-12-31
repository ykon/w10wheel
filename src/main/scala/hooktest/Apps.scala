package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.awt.image.BufferedImage

import scala.util.Using

import com.sun.jna.{ Memory, Native, Pointer, WString }
import com.sun.jna.platform.win32.{ Kernel32, Ole32, User32, WinError, WinUser }
import com.sun.jna.platform.win32.WinDef.{ DWORD, HICON, HWND }
import com.sun.jna.ptr.{ IntByReference, PointerByReference }

import win32ex._

// The excluded programs (Context.exclusions) as the settings dialog shows and adds them:
// the full path of a program (.exe), or an app (UWP, or a packaged program such as the Notepad of
// Windows 11) by its AUMID, written "aumid:<AUMID>" (the path of a packaged program changes at
// each of its updates, and the window of a UWP app is often of ApplicationFrameHost.exe, the same
// for all of them). The same lines as W10Wheel.NET's. An older version keeps such a line as a
// path, which matches no program.
object Apps {
    private val logger = Logger.getLogger()
    private val u32 = User32.INSTANCE
    private val u32ex = User32Ex.INSTANCE
    private val shell = Shell32Ex.INSTANCE

    private val APP_PREFIX = "aumid:"

    def entryOfApp(appId: String): String = APP_PREFIX + appId

    // The AUMID of an entry of an app (its prefix in any case, the spaces after it ignored)
    def appIdOfEntry(entry: String): Option[String] = {
        if (entry.regionMatches(true, 0, APP_PREFIX, 0, APP_PREFIX.length)) {
            val id = Settings.strip(entry.substring(APP_PREFIX.length))
            if (id.isEmpty) None else Some(id)
        }
        else
            None
    }

    // An entry as it is kept: an app's with the prefix as written by entryOfApp
    def normalizeAppEntry(entry: String): Option[String] =
        appIdOfEntry(entry).map(entryOfApp)

    // An entry as the lists of programs keep it ("" if it is empty). A full path is written as Windows
    // gives the path of a process (e.g. "/" as "\", ".."): a relative one (e.g. written in the file by
    // hand) is kept as it is, it would be taken from the current folder. The quotes around a path are
    // dropped (e.g. pasted from Copy as path of Explorer): no path can have one.
    def normalizeEntry(entry: String): String = {
        val p = Settings.strip(Settings.strip(entry).dropWhile(_ == '"').reverse.dropWhile(_ == '"').reverse)
        normalizeAppEntry(p).getOrElse {
            try {
                val fp = java.nio.file.Paths.get(p)
                if (fp.isAbsolute) fp.normalize.toString else p
            }
            catch {
                case _: java.nio.file.InvalidPathException => p
            }
        }
    }

    // f called with COM initialized on the thread (STA), as the shell needs it: on a thread of its
    // own (e.g. a lookup of the settings dialog), not the Swing thread
    def withCom[A](f: => A): A = {
        val hr = Ole32.INSTANCE.CoInitializeEx(null, Ole32.COINIT_APARTMENTTHREADED)
        try f
        finally if (hr.intValue >= 0) Ole32.INSTANCE.CoUninitialize()
    }

    // The shell item of an app (shell:AppsFolder\<AUMID>, as the Start menu lists them): None if
    // it is not installed (for this user)
    private def withAppItem[A](appId: String)(f: Pointer => Option[A]): Option[A] = {
        val ref = new PointerByReference
        if (shell.SHParseDisplayName(new WString("shell:AppsFolder\\" + appId), null, ref, 0, null) != 0 ||
            ref.getValue == null)
            None
        else
            try f(ref.getValue)
            finally Ole32.INSTANCE.CoTaskMemFree(ref.getValue)
    }

    // The name of an installed app (e.g. Calculator, in the language of Windows): None if it is
    // not installed (e.g. uninstalled)
    def appName(appId: String): Option[String] =
        withAppItem(appId) { pidl =>
            val info = new SHFILEINFO
            if (shell.SHGetFileInfoW(pidl, 0, info, info.size, Shell32Ex.SHGFI_PIDL | Shell32Ex.SHGFI_DISPLAYNAME) == null)
                None
            else
                Some(Native.toString(info.szDisplayName)).filter(_.nonEmpty)
        }

    // A small icon got by SHGetFileInfo, as an image at its own size (the icon destroyed): drawn at
    // the size of the list (ScaledImageIcon of FlatLaf)
    private def imageOfIcon(hIcon: Pointer): Option[BufferedImage] = {
        if (hIcon == null)
            None
        else {
            val icon = new HICON(hIcon)
            try Admin.iconToImage(icon)
            finally u32.DestroyIcon(icon)
        }
    }

    private val ICON_FLAGS = Shell32Ex.SHGFI_ICON | Shell32Ex.SHGFI_SMALLICON

    // The small icon of an entry: None if it is not found. On a thread with COM (withCom).
    def entryIcon(entry: String): Option[BufferedImage] = {
        appIdOfEntry(entry) match {
            case Some(id) =>
                withAppItem(id) { pidl =>
                    val info = new SHFILEINFO
                    if (shell.SHGetFileInfoW(pidl, 0, info, info.size, Shell32Ex.SHGFI_PIDL | ICON_FLAGS) == null) None
                    else imageOfIcon(info.hIcon)
                }
            case None =>
                val info = new SHFILEINFO
                if (shell.SHGetFileInfoW(new WString(entry), 0, info, info.size, ICON_FLAGS) == null) None
                else imageOfIcon(info.hIcon)
        }
    }

    // The full names of the packages of a family installed (for this user)
    private def packagesOfFamily(family: String): Seq[String] = {
        val k32 = Kernel32Ex.INSTANCE
        val count = new IntByReference(0)
        val length = new IntByReference(0)
        // ERROR_INSUFFICIENT_BUFFER with the sizes, as no buffer is given
        if (k32.GetPackagesByPackageFamily(new WString(family), count, null, length, null) != WinError.ERROR_INSUFFICIENT_BUFFER ||
            count.getValue == 0 || length.getValue == 0)
            Seq.empty
        else {
            // The names point into the buffer
            Using.resources(new Memory(count.getValue.toLong * Native.POINTER_SIZE),
                            new Memory(length.getValue.toLong * 2)) { (names, buffer) =>
                if (k32.GetPackagesByPackageFamily(new WString(family), count, names, length, buffer) != 0) Seq.empty
                else (0 until count.getValue).map(i => names.getPointer(i.toLong * Native.POINTER_SIZE).getWideString(0))
            }
        }
    }

    // The IDs of the apps of a package (its manifest: the Id of each Application)
    private def appsOfPackage(fullName: String): Seq[String] = {
        val k32 = Kernel32Ex.INSTANCE
        val length = new IntByReference(0)
        // ERROR_INSUFFICIENT_BUFFER with the length, as no buffer is given: else no path
        if (k32.GetPackagePathByFullName(new WString(fullName), length, null) != WinError.ERROR_INSUFFICIENT_BUFFER ||
            length.getValue == 0)
            Seq.empty
        else {
            val path = new Array[Char](length.getValue + 1)
            length.setValue(path.length)
            if (k32.GetPackagePathByFullName(new WString(fullName), length, path) != 0)
                Seq.empty
            else {
                try {
                    val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                    factory.setNamespaceAware(true)
                    factory.setExpandEntityReferences(false)
                    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                    val manifest = java.nio.file.Paths.get(Native.toString(path), "AppxManifest.xml").toFile
                    val apps = factory.newDocumentBuilder().parse(manifest).getElementsByTagNameNS("*", "Application")
                    (0 until apps.getLength).map(i => apps.item(i).asInstanceOf[org.w3c.dom.Element])
                        .filter(_.hasAttribute("Id")).map(_.getAttribute("Id"))
                }
                catch {
                    case e: Exception =>
                        logger.debug(s"appsOfPackage: $fullName: $e")
                        Seq.empty
                }
            }
        }
    }

    // An app installed (for this user): a package of its family (the AUMID before "!") has it (the
    // ID after "!", as the AUMID is matched whole). For an app not in shell:AppsFolder (an app
    // hidden from the Start menu, e.g. AppListEntry="none" in its manifest), found then, by its
    // AUMID only.
    private def isAppInstalled(appId: String): Boolean = {
        val i = appId.indexOf('!')
        // Not an AUMID (no family, or no app after "!", e.g. written by hand): not found
        if (i <= 0 || i == appId.length - 1)
            false
        else {
            val app = appId.substring(i + 1)
            packagesOfFamily(appId.substring(0, i)).exists(p => appsOfPackage(p).exists(_.equalsIgnoreCase(app)))
        }
    }

    // An entry as the settings dialog shows it: an app by its name and AUMID, a program by its
    // path; and whether it is found (an app installed, a program's file there: else e.g.
    // uninstalled, or the path of an older version of a packaged program). A path that is not full
    // (e.g. written in the file by hand) is never matched, as not found. On a thread with COM
    // (withCom).
    def describeEntry(entry: String): (String, Boolean) = {
        appIdOfEntry(entry) match {
            case Some(id) =>
                appName(id) match {
                    case Some(name) => (s"$name ($id)", true)
                    case None => (id, isAppInstalled(id))
                }
            case None =>
                val found =
                    try {
                        val p = java.nio.file.Paths.get(entry)
                        p.isAbsolute && java.nio.file.Files.isRegularFile(p)
                    }
                    catch {
                        case _: Exception => false
                    }
                (entry, found)
        }
    }

    // The short name of an entry, from its text as describeEntry gives it: the name of an app (its
    // AUMID if it has none), the file name of a program
    def shortName(entry: String, described: String): String = appIdOfEntry(entry) match {
        case Some(id) =>
            val idPart = s" ($id)"
            if (described.endsWith(idPart)) described.dropRight(idPart.length) else id
        case None =>
            entry.substring(entry.lastIndexWhere(c => c == '\\' || c == '/') + 1) match {
                case "" => entry
                case name => name
            }
    }

    // The entry that excludes the program of a top-level window, as the hooks match it
    // (Windows.isExcludedWindowAt): the app of a frame of a UWP app, else the app of its process (a
    // packaged program), else the full path of its program. None if it is not known (e.g. the
    // process of an administrator, or a frame whose app is not found: excluding
    // ApplicationFrameHost.exe would exclude all the UWP apps).
    def entryOfWindow(hWnd: HWND): Option[String] = {
        Host.appIdOfFrame(hWnd) match {
            case Some(id) => Some(entryOfApp(id))
            case None if Host.isAppFrame(hWnd) => None
            case None =>
                val processId = Host.processIdOfWindow(hWnd)
                if (processId == 0)
                    None
                else
                    Host.appIdOfProcess(processId).map(entryOfApp).orElse(Host.fullPathOfProcess(processId))
        }
    }

    // A window in the list to exclude from (the settings dialog): its title, the entry that
    // excludes its program, and what the entry is (an app's name, or the program's file name)
    final case class OpenWindow(title: String, entry: String, program: String)

    private def windowTitle(hWnd: HWND): String = {
        val length = u32.GetWindowTextLength(hWnd)
        if (length <= 0)
            ""
        else {
            val buffer = new Array[Char](length + 1)
            u32.GetWindowText(hWnd, buffer, buffer.length)
            Native.toString(buffer)
        }
    }

    private val WS_EX_TOOLWINDOW = 0x80L
    private val WS_EX_APPWINDOW = 0x40000L

    // As the windows of the taskbar and Alt+Tab: visible, not cloaked (e.g. a suspended UWP app, or
    // on another virtual desktop), shown in the taskbar (WS_EX_APPWINDOW, also with an owner: e.g.
    // the main window of an app owned by a hidden window), or with no owner (not a dialog) and not
    // a tool window. Not the desktop (the shell window, Program Manager of explorer.exe: excluding
    // it would exclude Explorer).
    private def isListedWindow(hWnd: HWND): Boolean = {
        def isCloaked = {
            val cloaked = new IntByReference(0)
            DwmapiEx.INSTANCE.DwmGetWindowAttribute(hWnd, DwmapiEx.DWMWA_CLOAKED, cloaked, 4) == 0 && cloaked.getValue != 0
        }
        val exStyle = u32.GetWindowLongPtr(hWnd, WinUser.GWL_EXSTYLE).longValue
        u32.IsWindowVisible(hWnd) &&
        hWnd != u32ex.GetShellWindow() &&
        ((exStyle & WS_EX_APPWINDOW) != 0 ||
         (u32.GetWindow(hWnd, new DWORD(WinUser.GW_OWNER)) == null && (exStyle & WS_EX_TOOLWINDOW) == 0)) &&
        !isCloaked
    }

    // The open windows (as Alt+Tab lists them, from the front), not those of W10Wheel, with a
    // title; only those whose program is known (entryOfWindow). On a thread with COM (withCom).
    def openWindows(): Seq[OpenWindow] = {
        val own = Kernel32.INSTANCE.GetCurrentProcessId()
        val found = scala.collection.mutable.ArrayBuffer.empty[OpenWindow]
        val proc: WinUser.WNDENUMPROC = (hWnd, _) => {
            try {
                if (isListedWindow(hWnd) && Host.processIdOfWindow(hWnd) != own) {
                    val title = windowTitle(hWnd)
                    if (title.nonEmpty)
                        entryOfWindow(hWnd).foreach { entry =>
                            val program = appIdOfEntry(entry) match {
                                case Some(id) => appName(id).getOrElse(id)
                                case None => java.nio.file.Paths.get(entry).getFileName.toString
                            }
                            found += OpenWindow(title, entry, program)
                        }
                }
            }
            catch {
                case e: Exception => logger.debug(s"openWindows: $e")
            }
            true
        }
        u32.EnumWindows(proc, null)
        found.toSeq
    }
}
