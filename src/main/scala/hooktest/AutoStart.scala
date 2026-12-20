package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.io.{ File, IOException }
import java.nio.file.Paths
import java.time.{ Instant, LocalDateTime, OffsetDateTime, ZoneId }
import java.util.concurrent.{ Callable, ExecutionException, Executors }

import scala.util.{ Try, Using }

import com.sun.jna.Memory
import com.sun.jna.platform.win32.{ Advapi32, Advapi32Util, Kernel32, Kernel32Util, KnownFolders, Ole32, Shell32,
                                    Shell32Util, ShellAPI, Variant, Win32Exception, WinError, WinNT, WinReg }
import com.sun.jna.platform.win32.ShellAPI.SHFILEOPSTRUCT
import com.sun.jna.platform.win32.COM.COMException
import com.sun.jna.platform.win32.COM.COMInvokeException
import com.sun.jna.platform.win32.COM.util.{ IDispatch, ObjectFactory, ProxyObject }
import com.sun.jna.platform.win32.COM.util.annotation.ComObject
import com.sun.jna.ptr.IntByReference

import win32ex.Advapi32Ex

// Task Scheduler 2.0 and WScript.Shell by late binding (IDispatch, the dynamic calls of JNA)
@ComObject(progId = "Schedule.Service")
private[hooktest] trait TaskService extends IDispatch

@ComObject(progId = "WScript.Shell")
private[hooktest] trait WshShell extends IDispatch

// The auto start at sign-in as administrator (as W10Wheel.NET does): a task of Task Scheduler,
// registered and deleted from the settings dialog (General page). A shortcut in the Startup folder
// or a Run value, even set to run as administrator, is not started at sign-in: Windows skips the
// items that need elevation. The task runs with the highest privileges of the user (no UAC prompt).
// The other auto starts of a W10Wheel.exe (tasks, shortcuts in the Startup folders, Run values) are
// found, to be deleted: with two, W10Wheel would be started twice (the second exits as a double
// launch).
object AutoStart {
    private val logger = Logger.getLogger()

    // The calls to COM (Task Scheduler, WScript.Shell, the shell's file operation) are made on a
    // thread of their own, in a single-threaded apartment (as the UI thread of W10Wheel.NET): the
    // threads of Swing have no COM, and some calls take long (findOthers). One at a time, in order.
    @volatile private var comThread: Thread = null

    private val executor = Executors.newSingleThreadExecutor(r => {
        val t = new Thread(() => {
            Ole32.INSTANCE.CoInitializeEx(null, Ole32.COINIT_APARTMENTTHREADED)
            try r.run()
            finally Ole32.INSTANCE.CoUninitialize()
        }, "W10Wheel auto start")
        t.setDaemon(true)
        comThread = t
        t
    })

    // Run on the COM thread, waited for (at once if called from it)
    private def onCom[A](f: => A): A = {
        if (Thread.currentThread eq comThread) f
        else {
            try executor.submit(new Callable[A] { def call(): A = f }).get()
            catch {
                case e: ExecutionException if e.getCause != null => throw e.getCause
            }
        }
    }

    // Run on the COM thread, later: done is called there with the result (e.g. it posts it to Swing)
    def inBackground[A](f: => A)(done: Try[A] => Unit): Unit =
        executor.execute(() => done(Try(f)))

    // The COM objects of a call, released at its end
    private def withFactory[A](f: ObjectFactory => A): A = onCom {
        val factory = new HeldFactory()
        try f(factory) finally factory.disposeAll()
    }

    // The proxies of the COM objects kept until the end of the call, then released on the COM thread
    // (disposeAll): the factory holds them weakly, and one collected meanwhile (e.g. while all the
    // tasks are read) would be released by the finalizer, on another thread than its apartment's
    private final class HeldFactory extends ObjectFactory {
        private val held = scala.collection.mutable.ArrayBuffer.empty[ProxyObject]

        override def register(proxy: ProxyObject): Unit = {
            super.register(proxy)
            held += proxy
        }

        override def disposeAll(): Unit = {
            super.disposeAll()
            held.clear()
        }
    }

    private def prop[T](o: IDispatch, cls: Class[T], name: String, args: AnyRef*): T =
        o.getProperty(cls, name, args*)

    private def obj(o: IDispatch, name: String): IDispatch =
        prop(o, classOf[IDispatch], name)

    // "" if none (an empty BSTR may be null)
    private def str(o: IDispatch, name: String): String =
        Option(prop(o, classOf[String], name)).getOrElse("")

    private def int(o: IDispatch, name: String): Int =
        prop(o, classOf[Integer], name).intValue

    private def bool(o: IDispatch, name: String): Boolean =
        prop(o, classOf[java.lang.Boolean], name).booleanValue

    private def call[T](o: IDispatch, cls: Class[T], name: String, args: AnyRef*): T =
        o.invokeMethod(cls, name, args*)

    // The items of a collection of Task Scheduler (indexed from 1)
    private def items(collection: IDispatch): Seq[IDispatch] =
        (1 to int(collection, "Count")).map(i => prop(collection, classOf[IDispatch], "Item", Int.box(i)))

    // An optional argument not given
    private def empty: Variant.VARIANT = new Variant.VARIANT()

    private val TASK_ENUM_HIDDEN = 1
    private val TASK_CREATE_OR_UPDATE = 6
    private val TASK_LOGON_INTERACTIVE_TOKEN = 3
    private val TASK_ACTION_EXEC = 0
    private val TASK_TRIGGER_LOGON = 9
    private val TASK_RUNLEVEL_HIGHEST = 1

    // The HRESULTs of an error of COM: of the call, and of the exception the object raised (an
    // error of Task Scheduler comes as DISP_E_EXCEPTION, with its own code in scode)
    private[hooktest] def hresults(e: Throwable): Seq[Int] = e match {
        case c: COMInvokeException => Option(c.getHresult).map(_.intValue).toSeq ++ Option(c.getScode).map(_.intValue)
        case c: COMException => Option(c.getHresult).map(_.intValue).toSeq
        case _ => Nil
    }

    // An error as told to the user. One of Task Scheduler comes as DISP_E_EXCEPTION, its own code in
    // scode, which the message of JNA leaves out (e.g. "Exception occurred. (HRESULT: 80020009)"):
    // told by its description, else by the message of Windows for its code, with the code.
    def errorMessage(e: Throwable): String = e match {
        case c: COMInvokeException if c.getScode != null && c.getScode.intValue != 0 =>
            val code = c.getScode.intValue
            Option(c.getDescription).map(_.strip).filter(_.nonEmpty)
                .orElse(Try(Kernel32Util.formatMessage(new WinNT.HRESULT(code)).strip).toOption.filter(_.nonEmpty))
                .map(text => f"$text (0x$code%08X)")
                .getOrElse(f"0x$code%08X")
        case _ => Option(e.getMessage).getOrElse(e.toString)
    }

    // The task (or its folder) does not exist
    private def isNotFound(e: Throwable): Boolean =
        hresults(e).exists(h => h == 0x80070002 || h == 0x80070003)

    private def connect(factory: ObjectFactory): IDispatch = {
        val service = factory.createObject(classOf[TaskService])
        call(service, classOf[Object], "Connect")
        service
    }

    private def getFolder(factory: ObjectFactory, path: String): IDispatch =
        call(connect(factory), classOf[IDispatch], "GetFolder", path)

    // The account of this process (its user), read once: it does not change
    private lazy val account: Advapi32Util.Account = {
        val token = new WinNT.HANDLEByReference()
        if (!Advapi32.INSTANCE.OpenProcessToken(Kernel32.INSTANCE.GetCurrentProcess(), WinNT.TOKEN_QUERY, token))
            throw new Win32Exception(Kernel32.INSTANCE.GetLastError())
        try Advapi32Util.getTokenAccount(token.getValue)
        finally Kernel32.INSTANCE.CloseHandle(token.getValue)
    }

    // The user who signs in: with the domain (or the computer), as Task Scheduler takes it
    def userName: String = account.fqn

    // Without the domain (or the computer, maybe long): as shown to the user
    def shortUserName: String = account.name

    // The SID of the user (e.g. "S-1-5-21-..."): the user of the task, as the name may not be
    // resolved (e.g. an account of Microsoft Entra ID: 0x80070534) and changes with a rename
    private[hooktest] def userSid: String = account.sidString

    // The task of W10Wheel in the root folder: one per user (each user of the computer can have one),
    // named W10Wheel: the auto start of W10Wheel, whatever its version (W10Wheel.NET's is the same
    // task). With the SID of the account, as other programs name their tasks of a user (e.g.
    // "OneDrive Startup Task-S-1-5-21-..."): two accounts can have the same name (e.g. a local and a
    // domain account).
    def taskName: String =
        s"${Context.PROGRAM_NAME}-$userSid"

    // The paths as .NET reads them (Path.GetFileName, GetExtension, Trim('"')): the separators of
    // Windows, both
    private def fileName(path: String): String =
        path.substring(path.lastIndexWhere(c => c == '\\' || c == '/' || c == ':') + 1)

    private def extension(path: String): String = {
        val name = fileName(path)
        val i = name.lastIndexOf('.')
        if (i < 0 || i == name.length - 1) "" else name.substring(i)
    }

    private def trimQuotes(s: String): String =
        s.dropWhile(_ == '"').reverse.dropWhile(_ == '"').reverse

    private def expand(s: String): String =
        if (s.contains('%')) Try(Kernel32Util.expandEnvironmentStrings(s)).getOrElse(s) else s

    // A folder and a name (Path.Combine of a name without a folder)
    private def combine(dir: String, name: String): String =
        if (dir.endsWith("\\") || dir.endsWith("/")) dir + name else dir + "\\" + name

    // The folders of Windows, as Windows gives them (e.g. not C: on some PCs)
    private lazy val windowsDirectory: String =
        Try(Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_Windows))
            .getOrElse(Option(System.getenv("SystemRoot")).getOrElse("C:\\Windows"))

    private[hooktest] lazy val systemDirectory: String =
        Try(Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_System))
            .getOrElse(combine(windowsDirectory, "System32"))

    // Whether a program (a task's program, a shortcut's target) is a W10Wheel.exe: its file name, in
    // any case, quoted or not (e.g. W10Wheel.NET too, or a copy in another folder)
    private[hooktest] def isW10WheelProgram(program: String): Boolean =
        program != null && !program.isBlank &&
        fileName(trimQuotes(program.strip)).equalsIgnoreCase("W10Wheel.exe")

    // The program of a command line (a Run value) and its arguments (the rest, trimmed): a
    // W10Wheel.exe given to another program is not an auto start of W10Wheel. Quoted; or else, as
    // Windows reads an unquoted path with spaces, the shortest part up to a space or the end that
    // is a file (e.g. cmd in "cmd /c ..."). None if no file is found (e.g. moved: it starts nothing,
    // and what it would run cannot be told). Without an extension, ".exe" is added, as Windows does
    // (quoted too: "C:\Tools\W10Wheel" runs C:\Tools\W10Wheel.exe).
    private[hooktest] def commandParts(command: String): Option[(String, String)] = {
        val c = command.strip
        if (c.startsWith("\"")) {
            val i = c.indexOf('"', 1)
            val program = if (i < 0) c.substring(1) else c.substring(1, i)
            val args = if (i < 0) "" else c.substring(i + 1).strip
            Some((if (program.nonEmpty && extension(program).isEmpty) program + ".exe" else program, args))
        }
        else {
            // The file of a part, as CreateProcess searches it: ".exe" added if it has no extension;
            // a name alone in the folders of Windows and of PATH (e.g. cmd)
            def findFile(part: String): Option[String] = {
                val path = expand(part)
                val names = if (extension(path).isEmpty) Seq(path + ".exe", path) else Seq(path)
                val dirs =
                    if (path.exists(ch => ch == '\\' || ch == '/' || ch == ':')) Seq("")
                    else (Seq(systemDirectory, windowsDirectory) ++
                          Option(System.getenv("PATH")).getOrElse("").split(';')).filter(_.strip.nonEmpty)
                dirs.iterator.flatMap(d => names.map(n => if (d == "") n else combine(d.strip, n)))
                    .find(p => Try(new File(p).isFile).getOrElse(false))
            }
            val ends = (0 until c.length).filter(i => Character.isWhitespace(c.charAt(i))) :+ c.length
            ends.iterator.filter(_ > 0)
                .flatMap(i => findFile(c.substring(0, i)).map(p => (p, c.substring(i).strip)))
                .nextOption()
        }
    }

    private[hooktest] def commandProgram(command: String): Option[String] =
        commandParts(command).map(_._1)

    // Arguments that make W10Wheel exit at once, without starting: a command (e.g. --sendPause true,
    // to the W10Wheel running), or an unknown one (an error). Not an auto start: it does not start
    // W10Wheel twice. Their first argument (quoted or not, as the program reads it) starts with --,
    // but the argument of a restart as administrator (--restartAdmin: W10Wheel starts).
    private[hooktest] def isCommandArguments(args: String): Boolean = {
        val a = if (args == null) "" else args.stripLeading
        val first =
            if (a.startsWith("\"")) {
                val i = a.indexOf('"', 1)
                if (i < 0) a.substring(1) else a.substring(1, i)
            }
            else {
                val i = a.indexWhere(c => c == ' ' || c == '\t')
                if (i < 0) a else a.substring(0, i)
            }
        first.startsWith("--") && first != Admin.RESTART_ADMIN_ARG
    }

    // The program of a task's action as a full path (quoted or not, maybe with environment variables)
    private[hooktest] def programPath(command: String): String = {
        val path = expand(trimQuotes(command.strip))
        Try(Paths.get(path).toAbsolutePath.normalize.toString).getOrElse(path)
    }

    private[hooktest] def isSameProgram(command: String, exePath: String): Boolean =
        programPath(command).equalsIgnoreCase(programPath(exePath))

    private def escape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    // The definition of the task (the XML of Task Scheduler). Not as the defaults of Task Scheduler:
    // started on battery too (DisallowStartIfOnBatteries is true by default), never stopped (the
    // default ExecutionTimeLimit of 72 hours would end W10Wheel), at the normal priority (7 by
    // default: a lower I/O and memory priority; W10Wheel sets its CPU priority itself), and not
    // started again if it is running. No arguments: the Default properties, as W10Wheel started by
    // hand. Started 10 seconds after sign-in (about when Windows starts the Startup and Run items):
    // its hooks installed after those of the programs started at sign-in, they are called first (the
    // last installed low level hook is called first), and the taskbar is ready for the tray icon.
    // user: the SID of the user (userSid), for the trigger and the principal.
    private[hooktest] def taskXml(user: String, exePath: String): String = {
        val u = escape(user)
        val dir = escape(Option(new File(exePath).getParent).getOrElse(""))
        s"""<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
           |  <RegistrationInfo>
           |    <Author>${Context.PROGRAM_NAME}</Author>
           |    <Description>Starts W10Wheel as administrator at sign-in (registered from its settings dialog)</Description>
           |  </RegistrationInfo>
           |  <Triggers>
           |    <LogonTrigger>
           |      <Enabled>true</Enabled>
           |      <UserId>$u</UserId>
           |      <Delay>PT10S</Delay>
           |    </LogonTrigger>
           |  </Triggers>
           |  <Principals>
           |    <Principal id="Author">
           |      <UserId>$u</UserId>
           |      <LogonType>InteractiveToken</LogonType>
           |      <RunLevel>HighestAvailable</RunLevel>
           |    </Principal>
           |  </Principals>
           |  <Settings>
           |    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
           |    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
           |    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
           |    <AllowHardTerminate>true</AllowHardTerminate>
           |    <StartWhenAvailable>false</StartWhenAvailable>
           |    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>
           |    <IdleSettings>
           |      <StopOnIdleEnd>false</StopOnIdleEnd>
           |      <RestartOnIdle>false</RestartOnIdle>
           |    </IdleSettings>
           |    <AllowStartOnDemand>true</AllowStartOnDemand>
           |    <Enabled>true</Enabled>
           |    <Hidden>false</Hidden>
           |    <RunOnlyIfIdle>false</RunOnlyIfIdle>
           |    <WakeToRun>false</WakeToRun>
           |    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
           |    <Priority>4</Priority>
           |  </Settings>
           |  <Actions Context="Author">
           |    <Exec>
           |      <Command>"${escape(exePath)}"</Command>
           |      <WorkingDirectory>$dir</WorkingDirectory>
           |    </Exec>
           |  </Actions>
           |</Task>""".stripMargin
    }

    // The actions of a task: the program of each and its arguments ("" if none), None for one that
    // runs none (e.g. a message) (definition: of the task)
    private def actionPrograms(definition: IDispatch): Seq[Option[(String, String)]] =
        items(obj(definition, "Actions")).map(a =>
            if (int(a, "Type") == TASK_ACTION_EXEC) Some((str(a, "Path"), str(a, "Arguments")))
            else None)

    // The actions of a task (actionPrograms) run W10Wheel.exe only, and one starts it (not only
    // commands to the W10Wheel running, e.g. --sendPause true: they do not start it twice)
    private[hooktest] def startsW10WheelOnly(actions: Seq[Option[(String, String)]]): Boolean =
        actions.nonEmpty &&
        actions.forall(_.exists(a => isW10WheelProgram(a._1))) &&
        actions.exists(_.exists(a => !isCommandArguments(a._2)))

    // A program and its arguments as shown to the user (arguments of spaces only: none)
    private def commandLine(program: String, args: String): String = {
        val a = args.strip
        if (a.isEmpty) program else s"$program $a"
    }

    // The SID of a user or a group of Task Scheduler (a name, with the domain or not, or a SID)
    private def sidOf(id: String): String =
        if (id.regionMatches(true, 0, "S-1-", 0, 4)) id
        else Advapi32Util.getAccountByName(id).sidString

    // Whether a user of Task Scheduler is the user who runs W10Wheel. Compared by SID: the same name
    // can be of another account (e.g. a local and a domain account); by name if it cannot be
    // resolved. None (e.g. a principal that is a group): not.
    private def isCurrentUser(userId: String): Boolean = {
        if (userId == null || userId.isBlank) false
        else {
            try sidOf(userId).equalsIgnoreCase(userSid)
            catch {
                case _: Exception => userId.equalsIgnoreCase(userName)
            }
        }
    }

    // A logon trigger for this user or any user (no user)
    private def isSignInTrigger(trigger: IDispatch): Boolean =
        int(trigger, "Type") == TASK_TRIGGER_LOGON && {
            val userId = str(trigger, "UserId")
            userId.isBlank || isCurrentUser(userId)
        }

    // Run as this user, in the session where the user signs in (InteractiveToken: not as another
    // user, nor whether the user is signed in or not, without a desktop), with the highest
    // privileges (as administrator) (definition: of the task)
    private def runsAsAdminOfThisUser(definition: IDispatch): Boolean = {
        val principal = obj(definition, "Principal")
        isCurrentUser(str(principal, "UserId")) &&
        int(principal, "LogonType") == TASK_LOGON_INTERACTIVE_TOKEN &&
        int(principal, "RunLevel") == TASK_RUNLEVEL_HIGHEST
    }

    // A boundary of a trigger (StartBoundary, EndBoundary, as Task Scheduler writes it): with its
    // offset (or Z), else in the local time. None if none, or if it cannot be read (not told as
    // passed).
    private def boundary(text: String): Option[Instant] = {
        if (text.isBlank) None
        else Try(OffsetDateTime.parse(text.strip).toInstant)
            .orElse(Try(LocalDateTime.parse(text.strip).atZone(ZoneId.systemDefault).toInstant))
            .toOption
    }

    // A trigger that can start the task now: its start reached, its end not
    private[hooktest] def isActiveBetween(start: String, end: String, now: Instant): Boolean =
        boundary(start).forall(!_.isAfter(now)) && boundary(end).forall(_.isAfter(now))

    private def isActive(trigger: IDispatch): Boolean =
        isActiveBetween(str(trigger, "StartBoundary"), str(trigger, "EndBoundary"), Instant.now)

    // Whether this user is in a group of Task Scheduler (a name or a SID), as the token of W10Wheel
    // tells it (e.g. Users, or Administrators: W10Wheel is running as administrator then)
    private def isInGroup(groupId: String): Boolean = {
        groupId != null && !groupId.isBlank && {
            try {
                val sid = Advapi32Util.convertStringSidToSid(sidOf(groupId))
                Using.resource(new Memory(sid.length.toLong)) { mem =>
                    mem.write(0, sid, 0, sid.length)
                    val member = new IntByReference()
                    Advapi32Ex.INSTANCE.CheckTokenMembership(null, mem, member) && member.getValue != 0
                }
            }
            catch {
                case _: Exception => false
            }
        }
    }

    // Whom a task started at sign-in is for
    private[hooktest] enum SignInScope {
        // This user: run as this user
        case ThisUser
        // All the users: run as a group of this user (as the user who signs in), at the sign-in of
        // any user
        case AllUsers
    }

    // Started at the sign-in of this user only (all its triggers are logon triggers of this user or
    // of any user: deleting the task deletes them all, none to start it at other times nor at the
    // sign-in of another user alone), and run as this user (ThisUser), or as a group of this user at
    // the sign-in of any user (AllUsers: e.g. a task made for all the users, as the Startup folder of
    // all users); None if not (e.g. run as another user, or as a group this user is not in).
    // Enabled or not, the task and its triggers: a disabled one would start W10Wheel twice once
    // enabled again.
    private def signInScope(definition: IDispatch): Option[SignInScope] = {
        val triggers = items(obj(definition, "Triggers"))
        val principal = obj(definition, "Principal")
        if (triggers.isEmpty || !triggers.forall(isSignInTrigger)) None
        else if (isCurrentUser(str(principal, "UserId"))) Some(SignInScope.ThisUser)
        else if (isInGroup(str(principal, "GroupId"))) {
            // As a group at the sign-in of this user alone: for this user only
            if (triggers.exists(t => str(t, "UserId").isBlank)) Some(SignInScope.AllUsers)
            else Some(SignInScope.ThisUser)
        }
        else None
    }

    // A definition of a task read from its XML, not registered (for the tests)
    private def definitionOfXml(factory: ObjectFactory, xml: String): IDispatch = {
        val definition = call(connect(factory), classOf[IDispatch], "NewTask", Int.box(0))
        definition.setProperty("XmlText", xml)
        definition
    }

    // The scope of a task defined by xml, not registered (for the tests)
    private[hooktest] def signInScopeOfXml(xml: String): Option[SignInScope] =
        withFactory(f => signInScope(definitionOfXml(f, xml)))

    enum Status {
        case NotRegistered
        case Registered
        // The task runs another W10Wheel.exe alone (e.g. W10Wheel.NET, a copy in another folder, or
        // W10Wheel moved): its program. Registering replaces it.
        case OtherW10Wheel(program: String)
        // For this program, but not started at sign-in: the task or its logon triggers disabled
        // (e.g. in Task Scheduler). Registering again repairs it.
        case Disabled
        // Changed so that it does not start W10Wheel as administrator when this user signs in (e.g.
        // in Task Scheduler): to run another program than W10Wheel.exe, none or more than one (who
        // registered it cannot be told: maybe this program), or, for this program, to a command
        // (e.g. --sendPause true), not with the highest privileges, as another user or whether the
        // user is signed in or not, no logon trigger of this user, or its logon triggers expired (or
        // not active yet). Registering again repairs it. Other changes (e.g. its delay, or not on
        // battery) are left as they are: it still does what it is for.
        case Changed
    }

    // The state of a task of W10Wheel registered (enabled: the task; definition: its definition) for
    // this program (exePath)
    private def statusOf(enabled: Boolean, definition: IDispatch, exePath: String): Status =
        actionPrograms(definition) match {
            case Seq(Some((program, args))) if isSameProgram(program, exePath) =>
                // The logon triggers of this user or of any user
                val signIn = items(obj(definition, "Triggers")).filter(isSignInTrigger)
                if (isCommandArguments(args) || !runsAsAdminOfThisUser(definition) || signIn.isEmpty) Status.Changed
                else {
                    val on = signIn.filter(t => bool(t, "Enabled"))
                    if (!enabled || on.isEmpty) Status.Disabled
                    else if (on.exists(isActive)) Status.Registered
                    else Status.Changed
                }
            // Without quotes, as the program is shown (Program)
            case Seq(Some((program, _))) if isW10WheelProgram(program) => Status.OtherW10Wheel(trimQuotes(program.strip))
            case _ => Status.Changed
        }

    // The state of a task defined by xml, not registered (for the tests)
    private[hooktest] def statusOfXml(enabled: Boolean, xml: String, exePath: String): Status =
        withFactory(f => statusOf(enabled, definitionOfXml(f, xml), exePath))

    // The state of the task of W10Wheel for this program (exePath). Throws if Task Scheduler cannot
    // be read (e.g. access denied).
    def getStatus(exePath: String): Status = withFactory(factory => {
        val task =
            try Some(call(getFolder(factory, "\\"), classOf[IDispatch], "GetTask", taskName))
            catch {
                case e: Exception if isNotFound(e) => None
            }
        task match {
            case None => Status.NotRegistered
            case Some(t) => statusOf(bool(t, "Enabled"), obj(t, "Definition"), exePath)
        }
    })

    // Registered for this user, or updated (e.g. for another path). Needs W10Wheel running as
    // administrator (the highest privileges).
    def register(exePath: String): Unit = withFactory(factory => {
        val xml = taskXml(userSid, exePath)
        call(getFolder(factory, "\\"), classOf[IDispatch], "RegisterTask",
             taskName, xml, Int.box(TASK_CREATE_OR_UPDATE), empty, empty, Int.box(TASK_LOGON_INTERACTIVE_TOKEN), empty)
        ()
    })

    // Nothing if it is not registered
    def unregister(): Unit = withFactory(factory => {
        try call(getFolder(factory, "\\"), classOf[Object], "DeleteTask", taskName, Int.box(0))
        catch {
            case e: Exception if isNotFound(e) => ()
        }
        ()
    })

    // The hive of a Run key, and its view of the registry (the 32-bit programs have their own key in
    // HKLM)
    enum Hive {
        case CurrentUser, LocalMachine
    }

    enum View {
        case Default, Registry64, Registry32
    }

    // Whether this program (exePath) is in Program Files (or in that of the 32-bit programs), where
    // only the administrators can change it as Windows sets it: the note that recommends such a
    // folder is not needed then. Told by its path only, not by the permissions (the note is only a
    // recommendation).
    def isInProgramFiles(exePath: String): Boolean = Try {
        val path = Paths.get(exePath).toAbsolutePath.normalize.toString
        Seq(KnownFolders.FOLDERID_ProgramFiles, KnownFolders.FOLDERID_ProgramFilesX86)
            .flatMap(id => Try(Shell32Util.getKnownFolderPath(id)).toOption)
            .filter(_.nonEmpty)
            .exists(folder => {
                val prefix = folder.stripSuffix(File.separator) + File.separator
                path.regionMatches(true, 0, prefix, 0, prefix.length)
            })
    }.getOrElse(false)

    // Another auto start of a W10Wheel.exe
    enum Found {
        // The path of the task (with its folders), its command, and whether it is for all the users
        case ScheduledTask(path: String, command: String, allUsers: Boolean)
        // A shortcut in a Startup folder and its target (with its arguments)
        case Shortcut(file: String, target: String)
        // A value of a Run key (its hive and view), its name and its command
        case RunValue(hive: Hive, view: View, name: String, command: String)
    }

    private val RUN_KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"

    // Where it is, as shown to the user (e.g. "HKLM\Software\WOW6432Node\...\Run\W10Wheel")
    def location(found: Found): String = found match {
        case Found.ScheduledTask(path, _, _) => path
        case Found.Shortcut(file, _) => file
        case Found.RunValue(hive, view, name, _) =>
            val root = if (hive == Hive.CurrentUser) "HKCU" else "HKLM"
            val key = if (view == View.Registry32) RUN_KEY.replace("Software\\", "Software\\WOW6432Node\\") else RUN_KEY
            s"$root\\$key\\$name"
    }

    def command(found: Found): String = found match {
        case Found.ScheduledTask(_, c, _) => c
        case Found.Shortcut(_, c) => c
        case Found.RunValue(_, _, _, c) => c
    }

    private def startupFolder: String = Try(Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_Startup)).getOrElse("")
    private def commonStartupFolder: String = Try(Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_CommonStartup)).getOrElse("")

    // For all the users of the computer (a task for all the users, the Startup folder of all users,
    // a Run value of HKLM): deleting it changes their sign-in too
    def isForAllUsers(found: Found): Boolean = found match {
        case Found.ScheduledTask(_, _, allUsers) => allUsers
        case Found.Shortcut(file, _) =>
            Option(new File(file).getParent).exists(_.equalsIgnoreCase(commonStartupFolder))
        case Found.RunValue(hive, _, _, _) => hive == Hive.LocalMachine
    }

    // The tasks in all the folders (the hidden ones too) but the task of W10Wheel that start a
    // W10Wheel.exe at the sign-in of this user (enabled or not; not only a command:
    // isCommandArguments), and run nothing else: deleting a task deletes all its actions and
    // triggers (not a task run at other times, nor one of another user; one for all the users is, as
    // a Run value of HKLM: signInScope). A task or a folder that cannot be read is skipped.
    private def findTasks(factory: ObjectFactory): Seq[Found] = {
        val own = "\\" + taskName
        def walk(folder: IDispatch): Seq[Found] = {
            val tasks = Try(items(call(folder, classOf[IDispatch], "GetTasks", Int.box(TASK_ENUM_HIDDEN)))).getOrElse(Nil)
            val found = tasks.flatMap(t => {
                try {
                    val path = str(t, "Path")
                    val definition = obj(t, "Definition")
                    val programs = actionPrograms(definition)
                    if (path.equalsIgnoreCase(own) || !startsW10WheelOnly(programs)) None
                    else signInScope(definition).map(scope =>
                        Found.ScheduledTask(path, programs.flatten.map(commandLine).mkString(", "), scope == SignInScope.AllUsers))
                }
                catch {
                    case e: Exception =>
                        logger.debug(s"findTasks: $e")
                        None
                }
            })
            val folders = Try(items(call(folder, classOf[IDispatch], "GetFolders", Int.box(0)))).getOrElse(Nil)
            found ++ folders.flatMap(walk)
        }
        walk(getFolder(factory, "\\"))
    }

    // The shortcuts of the Startup folders (this user's and all users') that start W10Wheel (not a
    // command: isCommandArguments)
    private def findShortcuts(factory: ObjectFactory): Seq[Found] = {
        lazy val shell = factory.createObject(classOf[WshShell])
        for {
            dir <- Seq(startupFolder, commonStartupFolder).filter(_.nonEmpty)
            file <- Try(Option(new File(dir).listFiles((_, n) => n.toLowerCase.endsWith(".lnk"))).toSeq.flatten)
                        .getOrElse(Nil)
            (program, args) <- Try({
                val link = call(shell, classOf[IDispatch], "CreateShortcut", file.getPath)
                (str(link, "TargetPath"), str(link, "Arguments"))
            }).toOption
            if isW10WheelProgram(program) && !isCommandArguments(args)
        } yield Found.Shortcut(file.getPath, commandLine(program, args))
    }

    private def rootOf(hive: Hive): WinReg.HKEY =
        if (hive == Hive.CurrentUser) WinReg.HKEY_CURRENT_USER else WinReg.HKEY_LOCAL_MACHINE

    private def samOf(view: View): Int = view match {
        case View.Default => 0
        case View.Registry64 => WinNT.KEY_WOW64_64KEY
        case View.Registry32 => WinNT.KEY_WOW64_32KEY
    }

    // The string values of a Run key (its hive and view): their names and commands, a value of
    // REG_EXPAND_SZ expanded (as Windows runs it, and as it is shown). Read one by one, the values
    // of other types left out: Advapi32Util.registryGetValues fails on the whole key for a type it
    // does not read (e.g. REG_NONE). None if the key cannot be read.
    private[hooktest] def runValues(hive: Hive, view: View): Seq[(String, String)] = {
        Try(Advapi32Util.registryGetKey(rootOf(hive), RUN_KEY, WinNT.KEY_READ | samOf(view)).getValue).toOption match {
            case None => Nil
            case Some(key) =>
                try {
                    val values = scala.collection.mutable.ArrayBuffer.empty[(String, String)]
                    // The longest name of a value: 16383 characters
                    val name = new Array[Char](16384)
                    var i = 0
                    var more = true
                    while (more) {
                        val length = new IntByReference(name.length)
                        val kind = new IntByReference()
                        val rc = Advapi32.INSTANCE.RegEnumValue(key, i, name, length, null, kind, null: com.sun.jna.Pointer, null)
                        if (rc != WinError.ERROR_SUCCESS) more = false
                        else {
                            val n = new String(name, 0, length.getValue)
                            val command = kind.getValue match {
                                case WinNT.REG_SZ => Try(Advapi32Util.registryGetStringValue(key, n)).toOption
                                case WinNT.REG_EXPAND_SZ => Try(expand(Advapi32Util.registryGetExpandableStringValue(key, n))).toOption
                                case _ => None
                            }
                            command.foreach(c => values += ((n, c)))
                            i += 1
                        }
                    }
                    values.toSeq
                }
                finally Advapi32Util.registryCloseKey(key)
        }
    }

    // Whether a command line starts W10Wheel (not a command: isCommandArguments). One without its name
    // does not: its parts are not looked for (commandParts looks for files: those of the other
    // programs, e.g. on a network drive not connected, could take long).
    private[hooktest] def startsW10Wheel(command: String,
                                         parts: String => Option[(String, String)] = commandParts): Boolean =
        command.toLowerCase(java.util.Locale.ROOT).contains("w10wheel") &&
        parts(command).exists((program, args) => isW10WheelProgram(program) && !isCommandArguments(args))

    // The Run values of this user and of all users (also those of the 32-bit programs) that start
    // W10Wheel (not a command: isCommandArguments)
    private def findRunValues(): Seq[Found] = {
        for {
            (hive, view) <- Seq((Hive.CurrentUser, View.Default), (Hive.LocalMachine, View.Registry64),
                                (Hive.LocalMachine, View.Registry32))
            (name, c) <- runValues(hive, view)
            if startsW10Wheel(c)
        } yield Found.RunValue(hive, view, name, c)
    }

    // The other auto starts of a W10Wheel.exe (the task of W10Wheel left out: it is replaced). Each
    // place that cannot be read is skipped. Reading all the tasks takes a second or so.
    def findOthers(): Seq[Found] = withFactory(factory => {
        val tasks = try findTasks(factory)
        catch {
            case e: Exception =>
                logger.warn(s"findOthers: $e")
                Nil
        }
        tasks ++ findShortcuts(factory) ++ findRunValues()
    })

    private def win32Message(code: Int): String =
        Kernel32Util.formatMessage(code).strip

    // The message of an error of SHFileOperation (its code shown too). Some codes are its own, not
    // Win32 errors (the DE_ codes of the old shell, 0x71 to 0x88, 0xB7 and 0x402): read as Win32
    // errors, they would tell another error (e.g. 0x78, DE_ACCESSDENIEDSRC, is
    // ERROR_CALL_NOT_IMPLEMENTED). Those that can be of a deletion are told as their Win32 errors;
    // the others by their code only.
    private[hooktest] def shellErrorMessage(code: Int): String = {
        val win32 = code match {
            case 0x78 => Some(WinError.ERROR_ACCESS_DENIED) // DE_ACCESSDENIEDSRC
            case 0x79 | 0x81 | 0xB7 => Some(WinError.ERROR_FILENAME_EXCED_RANGE) // DE_PATHTOODEEP, DE_FILENAMETOOLONG, DE_ERROR_MAX
            case 0x7C => Some(WinError.ERROR_FILE_NOT_FOUND) // DE_INVALIDFILES
            case 0x75 => Some(WinError.ERROR_CANCELLED) // DE_OPCANCELLED
            case c if (c >= 0x71 && c <= 0x88) || c == 0x402 => None
            case c => Some(c)
        }
        win32 match {
            // Not a code Windows has a message for (e.g. another own code of SHFileOperation): by its
            // code only
            case Some(w) => Try(f"${win32Message(w)} (0x$code%X)").getOrElse(f"SHFileOperation (0x$code%X)")
            case None => f"SHFileOperation (0x$code%X)"
        }
    }

    // Moved to the Recycle Bin, without the dialogs of the shell, its error dialog too: the error is
    // told by W10Wheel (else told twice)
    private def recycle(file: String): Unit = {
        val op = new SHFILEOPSTRUCT()
        op.wFunc = ShellAPI.FO_DELETE
        // Ended by a null, the list by another
        op.pFrom = op.encodePaths(Array(new File(file).getAbsolutePath))
        op.fFlags = (ShellAPI.FOF_ALLOWUNDO | ShellAPI.FOF_NO_UI).toShort
        val result = Shell32.INSTANCE.SHFileOperation(op)
        if (result != 0)
            throw new IOException(shellErrorMessage(result))
        // Aborted, it may return 0: the shortcut left, W10Wheel would be started twice
        else if (op.fAnyOperationsAborted || new File(file).exists)
            throw new IOException(s"${win32Message(WinError.ERROR_CANCELLED)} (SHFileOperation)")
    }

    // A shortcut is moved to the Recycle Bin (it can be put back); a task or a Run value is deleted.
    // Nothing if it is already gone (e.g. deleted by hand after it was found).
    def delete(found: Found): Unit = found match {
        case Found.ScheduledTask(path, _, _) => withFactory(factory => {
            val i = path.lastIndexOf('\\')
            try {
                val folder = getFolder(factory, if (i <= 0) "\\" else path.substring(0, i))
                call(folder, classOf[Object], "DeleteTask", path.substring(i + 1), Int.box(0))
            }
            catch {
                case e: Exception if isNotFound(e) => ()
            }
            ()
        })
        case Found.Shortcut(file, _) =>
            if (new File(file).exists) onCom(recycle(file))
        case Found.RunValue(hive, view, name, _) =>
            try Advapi32Util.registryDeleteValue(rootOf(hive), RUN_KEY, name, samOf(view))
            catch {
                // The key or the value
                case e: Win32Exception if e.getErrorCode == WinError.ERROR_FILE_NOT_FOUND => ()
            }
    }
}
