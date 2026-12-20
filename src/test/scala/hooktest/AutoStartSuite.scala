package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The auto start (AutoStart): the commands of the other auto starts, and the definition of the
// task. Nothing is registered nor deleted (that needs W10Wheel running as administrator and changes
// Task Scheduler): checked by hand. As W10Wheel.NET's AutoStartTests.

import java.io.{ File, StringReader, StringWriter }
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.{ OutputKeys, TransformerFactory }
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

import org.w3c.dom.{ Document, Element }
import org.xml.sax.InputSource

import com.sun.jna.platform.win32.Kernel32Util

import AutoStart.{ Found, Hive, SignInScope, Status, View }

class AutoStartSuite extends munit.FunSuite {
    test("a program of a W10Wheel.exe is found") {
        Seq("C:\\Tools\\W10Wheel.exe", "\"C:\\Program Files\\W10Wheel\\W10Wheel.exe\"", "C:\\Tools\\w10wheel.EXE",
            "W10Wheel.exe", "C:/Tools/W10Wheel.exe")
            .foreach(p => assert(AutoStart.isW10WheelProgram(p), p))
    }

    test("another program is not") {
        Seq("C:\\Tools\\MyW10Wheel.exe", "C:\\Tools\\W10Wheel.exe.bak", "C:\\Tools\\W10Wheel.jar",
            "C:\\W10Wheel.exe\\other.exe", "", null)
            .foreach(p => assert(!AutoStart.isW10WheelProgram(p), p))
    }

    private def isW10WheelCommand(command: String): Boolean =
        AutoStart.commandProgram(command).exists(AutoStart.isW10WheelProgram)

    // A quoted program is read without the file; ".exe" added, as Windows does
    test("a quoted command line that runs a W10Wheel.exe is found") {
        Seq("\"C:\\Program Files\\W10Wheel\\W10Wheel.exe\"", "\"C:\\Program Files\\W10Wheel\\W10Wheel.exe\" Left",
            "\"C:\\Program Files\\W10Wheel\\W10Wheel\" Left")
            .foreach(c => assert(isW10WheelCommand(c), c))
    }

    // An unquoted program is the file found as Windows finds it (a path with spaces may be unquoted)
    test("an unquoted command line that runs a W10Wheel.exe is found") {
        val dir = Files.createTempDirectory("W10Wheel Tests ").toFile
        try {
            val exe = new File(dir, "W10Wheel.exe").getPath
            Files.write(new File(exe).toPath, Array.emptyByteArray)
            assertEquals(AutoStart.commandProgram(exe), Some(exe))
            assertEquals(AutoStart.commandProgram(exe + " --sendExit"), Some(exe))
            assertEquals(AutoStart.commandProgram(new File(dir, "W10Wheel").getPath + " Left"), Some(exe))
            assert(isW10WheelCommand(exe + " Left"))
        }
        finally {
            dir.listFiles.foreach(_.delete())
            dir.delete()
        }
    }

    // Given to another program: not an auto start of W10Wheel
    test("a W10Wheel.exe in the arguments is not") {
        Seq("notepad.exe \"C:\\Tools\\W10Wheel.exe\"", "notepad C:\\Tools\\W10Wheel.exe",
            "\"C:\\Tools\\notepad.exe\" C:\\Tools\\W10Wheel.exe", "cmd /c echo C:\\Tools\\W10Wheel.exe")
            .foreach(c => assert(!isW10WheelCommand(c), c))
    }

    // A command to the W10Wheel running (or an unknown one): W10Wheel exits at once, not started twice
    test("arguments that make W10Wheel exit at once are a command") {
        Seq("--sendPause true", "--sendExit", "  --sendReloadProp", "\"--sendInitState\"", "--unknown")
            .foreach(a => assert(AutoStart.isCommandArguments(a), a))
    }

    // Restarted as administrator: W10Wheel starts (as W10Wheel.main reads it)
    test("no arguments, properties or a restart as administrator start W10Wheel") {
        Seq("", "Left", "\"My Properties\"", null, "--restartAdmin", "--restartAdmin --openSettings Left",
            "\"--restartAdmin\" Left")
            .foreach(a => assert(!AutoStart.isCommandArguments(a), a))
    }

    test("a command without the name of W10Wheel is not looked for, the others are") {
        val read = scala.collection.mutable.ListBuffer.empty[String]
        def starts(command: String): Boolean =
            AutoStart.startsW10Wheel(command, c => { read += c; AutoStart.commandParts(c) })
        for (c <- Seq("""\\server\share\tool.exe /start""", "notepad.exe", ""))
            assert(!starts(c), c)
        assertEquals(read.toList, Nil)

        val commands = List("\"C:\\Tools\\w10wheel\" Left", "\"C:\\Tools\\W10WHEEL.EXE\"",
                            "\"C:\\W10Wheel\\tool.exe\"", "\"C:\\Tools\\W10Wheel.exe\" --sendExit")
        assertEquals(commands.map(starts), List(true, true, false, false))
        assertEquals(read.toList, commands)
    }

    private def cmdExe = new File(AutoStart.systemDirectory, "cmd.exe").getPath

    private def assertSamePath(found: Option[String], expected: String)(using munit.Location): Unit =
        assert(found.exists(_.equalsIgnoreCase(expected)), s"$found, $expected")

    test("the arguments of a command line are read after its program") {
        assertEquals(AutoStart.commandParts("\"C:\\Program Files\\W10Wheel\\W10Wheel.exe\"  --sendPause true"),
                     Some(("C:\\Program Files\\W10Wheel\\W10Wheel.exe", "--sendPause true")))
        assertEquals(AutoStart.commandParts("\"C:\\Tools\\W10Wheel.exe\""), Some(("C:\\Tools\\W10Wheel.exe", "")))
        val parts = AutoStart.commandParts("cmd /c echo")
        assertSamePath(parts.map(_._1), cmdExe)
        assertEquals(parts.map(_._2), Some("/c echo"))
    }

    test("a task that only sends commands to W10Wheel is not offered") {
        val exe = "C:\\Tools\\W10Wheel.exe"
        assert(AutoStart.startsW10WheelOnly(Seq(Some((exe, "")))))
        assert(AutoStart.startsW10WheelOnly(Seq(Some((exe, "Left")))))
        assert(!AutoStart.startsW10WheelOnly(Seq(Some((exe, "--sendPause true")))))
        assert(!AutoStart.startsW10WheelOnly(Seq(Some((exe, "--sendPause true")), Some((exe, "--sendExit")))))
        // One starts it: started twice
        assert(AutoStart.startsW10WheelOnly(Seq(Some((exe, "--sendExit")), Some((exe, "")))))
        // Another program or an action that runs none (e.g. a message): not deleted with the task
        assert(!AutoStart.startsW10WheelOnly(Seq(Some((exe, "")), Some(("C:\\Tools\\notepad.exe", "")))))
        assert(!AutoStart.startsW10WheelOnly(Seq(Some((exe, "")), None)))
        assert(!AutoStart.startsW10WheelOnly(Nil))
    }

    test("a name alone is found in the folders of Windows, as Windows finds it") {
        assertSamePath(AutoStart.commandProgram("cmd /c echo C:\\Tools\\W10Wheel.exe"), cmdExe)
    }

    // What it would run cannot be told (e.g. W10Wheel moved): it starts nothing, nothing is offered
    test("an unquoted program not found is none") {
        assertEquals(AutoStart.commandProgram("C:\\No Such Folder\\W10Wheel.exe Left"), None)
    }

    test("the program of a task is compared as a full path, quoted or not, in any case") {
        val exe = "C:\\Program Files\\W10Wheel\\W10Wheel.exe"
        assert(AutoStart.isSameProgram("\"C:\\Program Files\\W10Wheel\\W10Wheel.exe\"", exe))
        assert(AutoStart.isSameProgram("c:\\program files\\w10wheel\\w10wheel.exe", exe))
        assert(AutoStart.isSameProgram("C:\\Program Files\\W10Wheel\\..\\W10Wheel\\W10Wheel.exe", exe))
        assert(!AutoStart.isSameProgram("C:\\Tools\\W10Wheel.exe", exe))
    }

    test("the program of a task can have environment variables") {
        val exe = Kernel32Util.expandEnvironmentStrings("%LOCALAPPDATA%\\W10Wheel\\W10Wheel.exe")
        assert(AutoStart.isSameProgram("%LOCALAPPDATA%\\W10Wheel\\W10Wheel.exe", exe))
    }

    private val TASK_NS = "http://schemas.microsoft.com/windows/2004/02/mit/task"

    private def parse(xml: String): Document = {
        val f = DocumentBuilderFactory.newInstance()
        f.setNamespaceAware(true)
        f.newDocumentBuilder().parse(new InputSource(new StringReader(xml)))
    }

    private def toXml(doc: Document): String = {
        val t = TransformerFactory.newInstance().newTransformer()
        t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
        val w = new StringWriter()
        t.transform(new DOMSource(doc), new StreamResult(w))
        w.toString
    }

    // The element under e at path (each name the first child of that name), null if none
    private def child(path: Seq[String])(e: Element): Element =
        path.foldLeft(e)((parent, name) => {
            if (parent == null) null
            else {
                val nodes = parent.getChildNodes
                (0 until nodes.getLength).map(nodes.item).collectFirst {
                    case c: Element if c.getLocalName == name => c
                }.orNull
            }
        })

    private def remove(e: Element): Unit =
        e.getParentNode.removeChild(e)

    private def element(doc: Document, name: String, text: String): Element = {
        val e = doc.createElementNS(TASK_NS, name)
        e.setTextContent(text)
        e
    }

    test("the task runs the program as administrator at sign-in, unlike the defaults of Task Scheduler") {
        val exe = "C:\\Program Files\\W10Wheel\\W10Wheel.exe"
        // The user as a SID (userSid)
        val sid = "S-1-5-21-1-2-3-1001"
        val root = parse(AutoStart.taskXml(sid, exe)).getDocumentElement
        assertEquals(root.getNamespaceURI, TASK_NS)
        def value(path: String*) = child(path)(root).getTextContent
        assertEquals(value("Triggers", "LogonTrigger", "UserId"), sid)
        assertEquals(value("Triggers", "LogonTrigger", "Delay"), "PT10S")
        assertEquals(value("Principals", "Principal", "UserId"), sid)
        assertEquals(value("Principals", "Principal", "RunLevel"), "HighestAvailable")
        assertEquals(value("Principals", "Principal", "LogonType"), "InteractiveToken")
        assertEquals(value("Settings", "DisallowStartIfOnBatteries"), "false")
        assertEquals(value("Settings", "StopIfGoingOnBatteries"), "false")
        assertEquals(value("Settings", "ExecutionTimeLimit"), "PT0S")
        assertEquals(value("Settings", "Priority"), "4")
        assertEquals(value("Settings", "MultipleInstancesPolicy"), "IgnoreNew")
        assertEquals(value("Actions", "Exec", "Command"), "\"" + exe + "\"")
        assertEquals(value("Actions", "Exec", "WorkingDirectory"), "C:\\Program Files\\W10Wheel")
        // No arguments: the Default properties
        assertEquals(child(Seq("Actions", "Exec", "Arguments"))(root), null)
    }

    test("a program with the characters of XML is written as it is") {
        val exe = "C:\\R&D <Tools>\\W10Wheel.exe"
        val root = parse(AutoStart.taskXml("S-1-5-21-1-2-3-1001", exe)).getDocumentElement
        assertEquals(child(Seq("Actions", "Exec", "Command"))(root).getTextContent, "\"" + exe + "\"")
    }

    test("the task is named with the SID of the account") {
        val sid = AutoStart.userSid
        assert(sid.startsWith("S-1-5-"), sid)
        assertEquals(AutoStart.taskName, "W10Wheel-" + sid)
    }

    test("the locations of the Run values are shown as in the Registry Editor") {
        val found = Found.RunValue(Hive.LocalMachine, View.Registry32, "W10Wheel", "W10Wheel.exe")
        assertEquals(AutoStart.location(found), "HKLM\\Software\\WOW6432Node\\Microsoft\\Windows\\CurrentVersion\\Run\\W10Wheel")
    }

    // Deleting them changes the sign-in of the other users too: told in the confirmation
    test("the auto starts of all users are told apart") {
        import com.sun.jna.platform.win32.{ KnownFolders, Shell32Util }
        def run(hive: Hive) = Found.RunValue(hive, View.Default, "W10Wheel", "W10Wheel.exe")
        def shortcut(folder: com.sun.jna.platform.win32.Guid.GUID) =
            Found.Shortcut(new File(Shell32Util.getKnownFolderPath(folder), "W10Wheel.lnk").getPath, "W10Wheel.exe")
        assert(AutoStart.isForAllUsers(run(Hive.LocalMachine)))
        assert(!AutoStart.isForAllUsers(run(Hive.CurrentUser)))
        assert(AutoStart.isForAllUsers(shortcut(KnownFolders.FOLDERID_CommonStartup)))
        assert(!AutoStart.isForAllUsers(shortcut(KnownFolders.FOLDERID_Startup)))
        assert(!AutoStart.isForAllUsers(Found.ScheduledTask("\\W10Wheel", "W10Wheel.exe", false)))
        assert(AutoStart.isForAllUsers(Found.ScheduledTask("\\W10Wheel", "W10Wheel.exe", true)))
    }

    // Gone after it was found (e.g. deleted by hand while the confirmation was shown): nothing to do
    test("an auto start already gone is deleted without an error") {
        val folder = "W10Wheel Tests " + java.util.UUID.randomUUID().toString.replace("-", "")
        AutoStart.delete(Found.ScheduledTask(s"\\$folder\\W10Wheel", "W10Wheel.exe", false))
        AutoStart.delete(Found.Shortcut(new File(new File(System.getProperty("java.io.tmpdir"), folder), "W10Wheel.lnk").getPath,
                                        "W10Wheel.exe"))
        AutoStart.delete(Found.RunValue(Hive.CurrentUser, View.Default, folder, "W10Wheel.exe"))
    }

    // A shortcut is moved to the Recycle Bin by SHFileOperation (not called here: it would change the
    // Recycle Bin, or show nothing to check): the structure of jna-platform as the 64-bit shellapi.h
    // lays it out
    test("the structure of a file operation of the shell is laid out as Windows reads it") {
        class LaidOut extends com.sun.jna.platform.win32.ShellAPI.SHFILEOPSTRUCT {
            def offsetOf(field: String): Int = fieldOffset(field)
        }
        val op = new LaidOut()
        assertEquals(op.offsetOf("wFunc"), 8)
        assertEquals(op.offsetOf("pFrom"), 16)
        assertEquals(op.offsetOf("pTo"), 24)
        assertEquals(op.offsetOf("fFlags"), 32)
        assertEquals(op.offsetOf("fAnyOperationsAborted"), 36)
        assertEquals(op.offsetOf("pNameMappings"), 40)
        assertEquals(op.offsetOf("lpszProgressTitle"), 48)
        assertEquals(op.size(), 56)
    }

    // The own codes of SHFileOperation are not read as the Win32 errors of the same numbers
    test("an error of the shell is told as what it is, with its code") {
        def win32(code: Int) = Kernel32Util.formatMessage(code).strip
        // DE_ACCESSDENIEDSRC: access denied, not ERROR_CALL_NOT_IMPLEMENTED (0x78)
        assertEquals(AutoStart.shellErrorMessage(0x78), s"${win32(5)} (0x78)")
        assertEquals(AutoStart.shellErrorMessage(0x81), s"${win32(206)} (0x81)")
        // An own code that is not of a deletion: by its code only
        assertEquals(AutoStart.shellErrorMessage(0x7A), "SHFileOperation (0x7A)")
        assertEquals(AutoStart.shellErrorMessage(0x402), "SHFileOperation (0x402)")
        // A Win32 error (e.g. ERROR_SHARING_VIOLATION)
        assertEquals(AutoStart.shellErrorMessage(32), s"${win32(32)} (0x20)")
        // A code Windows has no message for (e.g. ERRORONDEST): by its code, not the error of FormatMessage
        assertEquals(AutoStart.shellErrorMessage(0x10000), "SHFileOperation (0x10000)")
    }

    // Only read: the Run keys of this computer, whatever they hold. Read one by one: as all at once
    // (when that can read them), their string values, REG_EXPAND_SZ expanded.
    test("the string values of the Run keys are read one by one") {
        import scala.jdk.CollectionConverters._
        import com.sun.jna.platform.win32.{ Advapi32Util, WinNT, WinReg }
        val runKey = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
        for ((hive, view, root, sam) <- Seq((Hive.CurrentUser, View.Default, WinReg.HKEY_CURRENT_USER, 0),
                                            (Hive.LocalMachine, View.Registry64, WinReg.HKEY_LOCAL_MACHINE, WinNT.KEY_WOW64_64KEY),
                                            (Hive.LocalMachine, View.Registry32, WinReg.HKEY_LOCAL_MACHINE, WinNT.KEY_WOW64_32KEY))) {
            // The empty ones left out: not a command, and an empty value of 0 bytes is not a String
            // for registryGetValues (but a char array)
            val read = AutoStart.runValues(hive, view).filter(_._2.nonEmpty)
            scala.util.Try(Advapi32Util.registryGetValues(root, runKey, sam).asScala.toSeq).foreach(all => {
                val strings = all.collect { case (name, value: String) if value.nonEmpty => name }
                assertEquals(read.map(_._1).sorted, strings.sorted, s"$hive $view")
                read.filter(!_._2.contains('%')).foreach { case (name, command) =>
                    assert(all.toMap.get(name).contains(command) ||
                           all.toMap.get(name).exists(v => Kernel32Util.expandEnvironmentStrings(v.toString) == command), name)
                }
            })
        }
    }

    // An error of Task Scheduler comes as DISP_E_EXCEPTION, its own code in scode
    test("an error of Task Scheduler is told by its own code") {
        import com.sun.jna.platform.win32.COM.COMInvokeException
        import com.sun.jna.platform.win32.WinNT.HRESULT
        val accessDenied = 0x80070005
        def invokeError(description: String) =
            new COMInvokeException("Exception occurred.(HRESULT: 80020009)", new HRESULT(0x80020009), null, description,
                                   null, null, accessDenied, null, null)
        assertEquals(AutoStart.errorMessage(invokeError(null)),
                     s"${Kernel32Util.formatMessage(new HRESULT(accessDenied)).strip} (0x80070005)")
        assertEquals(AutoStart.errorMessage(invokeError("The task XML is malformed.")), "The task XML is malformed. (0x80070005)")
        assertEquals(AutoStart.hresults(invokeError(null)), Seq(0x80020009, accessDenied))
        assertEquals(AutoStart.errorMessage(new java.io.IOException("Gone")), "Gone")
    }

    // The other tasks offered to be deleted: definitions made in memory (not registered), from the
    // definition of the task of W10Wheel changed
    private def changed(change: (Document, Element) => Unit): String = {
        val doc = parse(AutoStart.taskXml(AutoStart.userSid, "C:\\Tools\\W10Wheel.exe"))
        change(doc, doc.getDocumentElement)
        toXml(doc)
    }

    private def scopeOf(change: (Document, Element) => Unit): Option[SignInScope] =
        AutoStart.signInScopeOfXml(changed(change))

    private val none: (Document, Element) => Unit = (_, _) => ()

    test("a task started at the sign-in of this user as this user is offered") {
        assertEquals(scopeOf(none), Some(SignInScope.ThisUser))
    }

    test("a task started at the sign-in of any user as this user is offered") {
        assertEquals(scopeOf((_, root) => remove(child(Seq("Triggers", "LogonTrigger", "UserId"))(root))),
                     Some(SignInScope.ThisUser))
    }

    test("a task also started at other times is not") {
        assertEquals(scopeOf((doc, root) => {
            val time = doc.createElementNS(TASK_NS, "TimeTrigger")
            time.appendChild(element(doc, "StartBoundary", "2026-01-01T00:00:00"))
            time.appendChild(element(doc, "Enabled", "true"))
            child(Seq("Triggers"))(root).appendChild(time)
        }), None)
    }

    test("a task started at the sign-in of another user is not") {
        assertEquals(scopeOf((_, root) => child(Seq("Triggers", "LogonTrigger", "UserId"))(root).setTextContent("S-1-5-18")),
                     None)
    }

    test("a task run as another user is not") {
        assertEquals(scopeOf((_, root) => child(Seq("Principals", "Principal", "UserId"))(root).setTextContent("S-1-5-18")),
                     None)
    }

    // Run as a group (as the user who signs in) instead of this user
    private def asGroup(group: String)(doc: Document, root: Element): Unit = {
        val principal = child(Seq("Principals", "Principal"))(root)
        remove(child(Seq("UserId"))(principal))
        remove(child(Seq("LogonType"))(principal))
        principal.insertBefore(element(doc, "GroupId", group), principal.getFirstChild)
    }

    // Users (S-1-5-32-545): this user is in it
    test("a task started at the sign-in of any user as a group of this user is offered, for all users") {
        assertEquals(scopeOf((doc, root) => {
            asGroup("S-1-5-32-545")(doc, root)
            remove(child(Seq("Triggers", "LogonTrigger", "UserId"))(root))
        }), Some(SignInScope.AllUsers))
    }

    test("a task started at the sign-in of this user as a group of this user is offered, for this user") {
        assertEquals(scopeOf(asGroup("S-1-5-32-545")), Some(SignInScope.ThisUser))
    }

    // A group of another domain: this user is not in it
    test("a task run as a group without this user is not") {
        assertEquals(scopeOf((doc, root) => {
            asGroup("S-1-5-21-1-2-3-513")(doc, root)
            remove(child(Seq("Triggers", "LogonTrigger", "UserId"))(root))
        }), None)
    }

    // The state of the task of W10Wheel: its definition made in memory (not registered)
    private def statusOf(exe: String, change: (Document, Element) => Unit): Status =
        AutoStart.statusOfXml(true, changed(change), exe)

    // After Command, as the schema orders them (Command, Arguments, WorkingDirectory)
    private def withArguments(args: String)(doc: Document, root: Element): Unit = {
        val command = child(Seq("Actions", "Exec", "Command"))(root)
        command.getParentNode.insertBefore(element(doc, "Arguments", args), command.getNextSibling)
    }

    test("the task of W10Wheel is registered for this program") {
        assertEquals(statusOf("C:\\Tools\\W10Wheel.exe", none), Status.Registered)
        assertEquals(statusOf("C:\\Tools\\W10Wheel.exe", withArguments("Left")), Status.Registered)
        assertEquals(statusOf("C:\\Tools\\W10Wheel.exe",
                              (_, root) => child(Seq("Triggers", "LogonTrigger", "Enabled"))(root).setTextContent("false")),
                     Status.Disabled)
        assertEquals(statusOf("C:\\Other\\W10Wheel.exe", none), Status.OtherW10Wheel("C:\\Tools\\W10Wheel.exe"))
    }

    // Registered for another W10Wheel.exe (e.g. W10Wheel.NET): replaced by Register. Changed to run
    // another program, none or more than one (e.g. in Task Scheduler): repaired by Register, not said
    // to be of another W10Wheel.exe (who registered it cannot be told)
    test("only a task running another W10Wheel.exe alone is for another W10Wheel") {
        val exe = "C:\\Tools\\W10Wheel.exe"
        def command(path: String)(doc: Document, root: Element): Unit =
            child(Seq("Actions", "Exec", "Command"))(root).setTextContent(path)
        assertEquals(statusOf(exe, command("\"C:\\Other\\W10Wheel.exe\"")), Status.OtherW10Wheel("C:\\Other\\W10Wheel.exe"))
        assertEquals(statusOf(exe, (doc, root) => {
            command("C:\\Other\\W10Wheel.exe")(doc, root)
            withArguments("--sendPause true")(doc, root)
        }), Status.OtherW10Wheel("C:\\Other\\W10Wheel.exe"))
        assertEquals(statusOf(exe, command("C:\\Windows\\notepad.exe")), Status.Changed)
        // No program: a message instead (a task cannot be without an action)
        assertEquals(statusOf(exe, (doc, root) => {
            val exec = child(Seq("Actions", "Exec"))(root)
            val message = doc.createElementNS(TASK_NS, "ShowMessage")
            message.appendChild(element(doc, "Title", "W10Wheel"))
            message.appendChild(element(doc, "Body", "Hello"))
            exec.getParentNode.replaceChild(message, exec)
        }), Status.Changed)
        def twice(path: String)(doc: Document, root: Element): Unit = {
            val exec = child(Seq("Actions", "Exec"))(root)
            val second = doc.createElementNS(TASK_NS, "Exec")
            second.appendChild(element(doc, "Command", path))
            exec.getParentNode.insertBefore(second, exec.getNextSibling)
        }
        assertEquals(statusOf(exe, twice("C:\\Windows\\notepad.exe")), Status.Changed)
        assertEquals(statusOf(exe, twice("C:\\Other\\W10Wheel.exe")), Status.Changed)
    }

    // Changed to a command (e.g. in Task Scheduler): W10Wheel is not started, Register repairs it
    test("the task of W10Wheel changed to a command is not registered") {
        assertEquals(statusOf("C:\\Tools\\W10Wheel.exe", withArguments("--sendPause true")), Status.Changed)
        assertEquals(statusOf("C:\\Tools\\W10Wheel.exe", withArguments("--restartAdmin")), Status.Registered)
    }

    // Before Enabled, as the schema orders them (StartBoundary, EndBoundary, Enabled)
    private def withBoundary(name: String, value: String)(doc: Document, root: Element): Unit = {
        val enabled = child(Seq("Triggers", "LogonTrigger", "Enabled"))(root)
        enabled.getParentNode.insertBefore(element(doc, name, value), enabled)
    }

    private def principal(name: String, value: String)(doc: Document, root: Element): Unit =
        child(Seq("Principals", "Principal", name))(root).setTextContent(value)

    // Changed so that it does not start W10Wheel as administrator when this user signs in (e.g. in
    // Task Scheduler): Register repairs it
    test("the task of W10Wheel changed in how it starts W10Wheel is not registered") {
        val exe = "C:\\Tools\\W10Wheel.exe"
        // Not as administrator
        assertEquals(statusOf(exe, principal("RunLevel", "LeastPrivilege")), Status.Changed)
        // As another user, or without the desktop of the user (whether signed in or not)
        assertEquals(statusOf(exe, principal("UserId", "S-1-5-18")), Status.Changed)
        assertEquals(statusOf(exe, principal("LogonType", "S4U")), Status.Changed)
        // At the sign-in of another user only
        assertEquals(statusOf(exe, (_, root) => child(Seq("Triggers", "LogonTrigger", "UserId"))(root).setTextContent("S-1-5-18")),
                     Status.Changed)
        // Its trigger expired, or not active yet
        assertEquals(statusOf(exe, withBoundary("EndBoundary", "2000-01-01T00:00:00")), Status.Changed)
        assertEquals(statusOf(exe, withBoundary("StartBoundary", "2999-01-01T00:00:00")), Status.Changed)
    }

    // It still starts W10Wheel as administrator at sign-in: the user's choice, kept
    test("the task of W10Wheel changed otherwise is still registered") {
        val exe = "C:\\Tools\\W10Wheel.exe"
        assertEquals(statusOf(exe, withBoundary("EndBoundary", "2999-01-01T00:00:00")), Status.Registered)
        assertEquals(statusOf(exe, withBoundary("StartBoundary", "2000-01-01T00:00:00")), Status.Registered)
        assertEquals(statusOf(exe, (_, root) => child(Seq("Triggers", "LogonTrigger", "Delay"))(root).setTextContent("PT1M")),
                     Status.Registered)
        assertEquals(statusOf(exe, (_, root) => child(Seq("Settings", "DisallowStartIfOnBatteries"))(root).setTextContent("true")),
                     Status.Registered)
    }

    test("the boundaries of a trigger are read with their offset, or in the local time") {
        val now = java.time.Instant.parse("2026-12-05T00:00:00Z")
        assert(AutoStart.isActiveBetween("", "", now))
        assert(AutoStart.isActiveBetween("2026-12-04T23:00:00Z", "2026-12-05T01:00:00Z", now))
        assert(!AutoStart.isActiveBetween("", "2026-12-05T09:00:00+09:00", now))
        assert(AutoStart.isActiveBetween("", "2026-12-05T09:00:01+09:00", now))
        assert(!AutoStart.isActiveBetween("2026-12-05T00:00:01Z", "", now))
        val local = java.time.LocalDateTime.ofInstant(now, java.time.ZoneId.systemDefault)
        assert(!AutoStart.isActiveBetween("", local.toString, now))
        assert(AutoStart.isActiveBetween("", local.plusSeconds(1).toString, now))
        // Not readable: not told as passed
        assert(AutoStart.isActiveBetween("soon", "later", now))
    }

    // Disabled: it would start W10Wheel twice once enabled again
    test("a disabled task or logon trigger is offered too") {
        assertEquals(scopeOf((_, root) => child(Seq("Triggers", "LogonTrigger", "Enabled"))(root).setTextContent("false")),
                     Some(SignInScope.ThisUser))
        assertEquals(scopeOf((_, root) => child(Seq("Settings", "Enabled"))(root).setTextContent("false")),
                     Some(SignInScope.ThisUser))
    }

    // Only read: the state of the task and the other auto starts of this computer, whatever they are.
    // Not as administrator, the task of W10Wheel may not be readable (W10Wheel does not read it then).
    test("Task Scheduler and the other places can be read") {
        try AutoStart.getStatus("C:\\Tools\\W10Wheel.exe")
        catch {
            // E_ACCESSDENIED, in scode (DISP_E_EXCEPTION): not in the message of JNA, nor its text
            // in English
            case e: com.sun.jna.platform.win32.COM.COMException if AutoStart.hresults(e).contains(0x80070005) => ()
        }
        AutoStart.findOthers()
    }

    // By the path only (the program need not exist): in Program Files or in that of the 32-bit
    // programs, also in a folder of theirs, whatever the case; not in a folder whose name only starts
    // the same, nor out of it with ".."
    test("a program in Program Files is told") {
        import com.sun.jna.platform.win32.{ KnownFolders, Shell32Util }
        val programFiles = Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_ProgramFiles)
        val x86 = Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_ProgramFilesX86)
        assert(AutoStart.isInProgramFiles(programFiles + "\\W10Wheel\\W10Wheel.exe"))
        assert(AutoStart.isInProgramFiles(programFiles + "\\W10Wheel.exe"))
        assert(AutoStart.isInProgramFiles(x86 + "\\W10Wheel\\W10Wheel.exe"))
        assert(AutoStart.isInProgramFiles((programFiles + "\\W10Wheel\\W10Wheel.exe").toUpperCase(java.util.Locale.ROOT)))
        assert(!AutoStart.isInProgramFiles(programFiles + "X\\W10Wheel\\W10Wheel.exe"))
        assert(!AutoStart.isInProgramFiles(programFiles + "\\..\\Tools\\W10Wheel.exe"))
        assert(!AutoStart.isInProgramFiles("C:\\Tools\\W10Wheel.exe"))
        assert(!AutoStart.isInProgramFiles(new File(System.getProperty("java.io.tmpdir"), "W10Wheel.exe").getPath))
    }
}
