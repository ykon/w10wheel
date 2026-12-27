package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// What Context knows of the properties files (loaded, the errors of a load and of a store), as
// W10Wheel.NET tests it (W10Wheel.Tests, StoreTests.fs), ported from the Rust version (w10wheel.rs,
// properties.rs). In a folder of the tests (Harness.USER_DIR), not the user's. The code as it is.

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{ AccessDeniedException, Files, Path }
import java.nio.file.attribute.{ AclEntry, AclEntryPermission, AclEntryType, AclFileAttributeView }

import javax.swing.SwingUtilities

import scala.util.Using

import com.sun.jna.platform.win32.{ Kernel32, WinBase, WinNT }
import com.sun.jna.ptr.IntByReference

import Harness._

class StoreSuite extends munit.FunSuite {
    private def propertiesPath: Path = Properties.getPath(Properties.DEFAULT_DEF)
    private def exclusionsPath: Path = Properties.getExclusionsPath(Properties.DEFAULT_DEF)

    // The folder emptied, the Default properties loaded from it (none: the default values)
    private def loadEmpty(): Unit = {
        reset(DataID.RightDrag, DataID.None)
        Option(new File(Properties.USER_DIR).listFiles()).getOrElse(Array.empty[File]).foreach { f =>
            f.setWritable(true)
            f.delete()
        }
        Context.setSelectedProperties(Properties.DEFAULT_DEF)
        Context.loadProperties
    }

    // The file opened by another program (to read it) that shares with the others what share tells
    // (FILE_SHARE_*). Java opens its files sharing them all. f: given its handle.
    private def held[T](path: Path, share: Int)(f: WinNT.HANDLE => T): T = {
        val k32 = Kernel32.INSTANCE
        val full = path.toString
        val h = k32.CreateFile(if (full.length < 248) full else """\\?\""" + full, WinNT.GENERIC_READ, share, null,
                               WinNT.OPEN_EXISTING, WinNT.FILE_ATTRIBUTE_NORMAL, null)
        assert(h != WinBase.INVALID_HANDLE_VALUE, s"not opened: $path")
        try f(h) finally k32.CloseHandle(h)
    }

    // Sharing nothing (e.g. an editor writing it): it can be neither read nor written (nor replaced)
    private def locked[T](path: Path)(f: => T): T = held(path, 0)(_ => f)

    private def readOnly(path: Path, b: Boolean): Unit =
        Files.setAttribute(path, "dos:readonly", b)

    private def status: Option[String] = Context.ForTests.storeStatus

    private val NOT_SAVED = Some("The changes could not be saved to the properties file")
    private val NOT_READ = Some("The properties file could not be read")
    private val EXCLUSIONS_NOT_SAVED = Some("The changes could not be saved to the exclusions file")
    private val EXCLUSIONS_NOT_READ = Some("The exclusions file could not be read: changes are not saved")

    private val OTHER_PROGRAM = """C:\Other\other.exe"""

    test("a Reload that fails keeps the properties loaded, and the stores after it") {
        loadEmpty()
        assertEquals(status, None)
        Context.ForTests.setNumber(DataID.pollTimeout, 300)
        Context.storeProperties
        assert(Files.exists(propertiesPath))
        assertEquals(status, None)

        // The file cannot be read: the settings stay, still stored, with why
        locked(propertiesPath) {
            assert(!Context.ForTests.reloadProperties())
            assertEquals(status, NOT_READ)

            // A change while it cannot be written: not stored, told before the error of the load
            Context.ForTests.setNumber(DataID.pollTimeout, 350)
            Context.storeProperties
            assertEquals(status, NOT_SAVED)
        }

        // Stored when it can be written again; the error of the load is kept until a load succeeds
        Context.storeProperties
        assertEquals(status, NOT_READ)
        assert(Files.readString(propertiesPath).contains("pollTimeout=350"))
        assert(Context.ForTests.reloadProperties())
        assertEquals(status, None)
    }

    test("the properties not read at startup are not stored") {
        loadEmpty()
        Context.ForTests.setNumber(DataID.pollTimeout, 300)
        Context.storeProperties
        val before = Files.readString(propertiesPath)
        locked(propertiesPath) {
            // As at startup: nothing loaded yet
            Context.ForTests.forgetLoaded()
            Context.loadProperties
            assertEquals(status, Some("The properties file could not be read: changes are not saved"))
        }
        Context.ForTests.setNumber(DataID.pollTimeout, 400)
        Context.storeProperties
        assertEquals(Files.readString(propertiesPath), before)
    }

    test("the lists of programs are read and stored at startup without the properties file, each on its own") {
        val hScrollPath = Properties.getListPath(Properties.HSCROLL_EXT, Properties.DEFAULT_DEF)
        val NOT_LOADED = Some("The properties file could not be read: changes are not saved")
        loadEmpty()
        Context.ForTests.setNumber(DataID.pollTimeout, 300)
        Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM))
        Context.ForTests.setHScrollPrograms(Seq(HSCROLL_PROGRAM, OTHER_PROGRAM))
        Context.storeProperties
        val before = Files.readString(propertiesPath)

        // The properties file cannot be read: both lists are, and their changes are stored
        Context.ForTests.forgetLoaded()
        locked(propertiesPath) {
            Context.loadProperties
            assertEquals(status, NOT_LOADED)
            assertEquals(Context.getExcludedPrograms, Vector(EXCLUDED_PROGRAM))
            assertEquals(Context.getHScrollPrograms, Vector(HSCROLL_PROGRAM, OTHER_PROGRAM))
            Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM, OTHER_PROGRAM))
            Context.storeProperties
        }
        assertEquals(Files.readString(exclusionsPath), s"$EXCLUDED_PROGRAM\r\n$OTHER_PROGRAM\r\n")
        assertEquals(Files.readString(propertiesPath), before)

        // Nor one of the lists: the other is read, and only that one is stored
        Context.ForTests.forgetLoaded()
        locked(propertiesPath) {
            locked(exclusionsPath) {
                Context.loadProperties
            }
            assertEquals(Context.getExcludedPrograms, Vector.empty)
            assertEquals(Context.getHScrollPrograms, Vector(HSCROLL_PROGRAM, OTHER_PROGRAM))
            Context.ForTests.setExcludedPrograms(Seq(OTHER_PROGRAM))
            Context.ForTests.setHScrollPrograms(Seq(OTHER_PROGRAM))
            Context.storeProperties
        }
        assertEquals(Files.readString(exclusionsPath), s"$EXCLUDED_PROGRAM\r\n$OTHER_PROGRAM\r\n")
        assertEquals(Files.readString(hScrollPath), s"$OTHER_PROGRAM\r\n")

        // A Reload that fails changes nothing: the lists are not read again
        Context.ForTests.forgetLoaded()
        locked(propertiesPath) {
            Context.loadProperties
            Files.writeString(hScrollPath, s"$HSCROLL_PROGRAM\r\n")
            assert(!Context.ForTests.reloadProperties())
            assertEquals(Context.getHScrollPrograms, Vector(OTHER_PROGRAM))
        }
        assert(Context.ForTests.reloadProperties())
        assertEquals(status, None)
        assertEquals(Context.getHScrollPrograms, Vector(HSCROLL_PROGRAM))
    }

    test("do not ask again is stored in the properties selected, not in a new file of other than Default") {
        loadEmpty()
        val game = Properties.getPath("Game")
        def files: List[String] = new File(Properties.USER_DIR).list().toList
        Context.setSelectedProperties("Game")
        try {
            // Its other lines are kept
            Files.writeString(game, "# mine\r\npollTimeout=400\r\n")
            Context.storeNoAdminCheck()
            assertEquals(Files.readString(game), "# mine\r\npollTimeout=400\r\nadminCheck=false\r\n")

            // Deleted during the question of the administrator: not written again, nor by the load
            // after it (which fails, and tells it), nor by a store
            Files.delete(game)
            Context.storeNoAdminCheck()
            assertEquals(files, Nil)
            Context.ForTests.forgetLoaded()
            assert(Context.loadProperties.exists(_.contains("Game")))
            Context.ForTests.setNumber(DataID.pollTimeout, 300)
            Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM))
            Context.storeProperties
            assertEquals(files, Nil)
        }
        finally {
            loadEmpty()
        }

        // Default may have no file yet: a new one with all the settings
        Context.storeNoAdminCheck()
        val text = Files.readString(propertiesPath)
        assert(text.contains("adminCheck=false\r\n"), text)
        assert(text.contains("pollTimeout=200\r\n"), text)
        loadEmpty()
    }

    test("a properties file not read is told at startup (returned) and by the Reload button, not by --sendReloadProp") {
        loadEmpty()
        Files.write(propertiesPath, utf8("pollTimeout=300"))
        assertEquals(Context.loadProperties, None)
        val shown = scala.collection.mutable.ListBuffer.empty[String]
        val show = Dialog.showErrorMessage
        Dialog.showErrorMessage = (msg, _) => shown += msg
        try {
            locked(propertiesPath) {
                // At startup: for W10Wheel.init to show it once the hooks are installed
                Context.ForTests.forgetLoaded()
                val err = Context.loadProperties
                assert(err.exists(_.contains(Properties.DEFAULT_DEF)), s"$err")
                assertEquals(shown.toList, Nil)

                Context.reloadProperties
                assertEquals(shown.toList, Nil)

                assert(!Context.ForTests.reloadFromDialog())
                assertEquals(shown.toList, err.toList)
            }
            assert(Context.ForTests.reloadProperties())
            locked(propertiesPath) {
                // The settings dialog tells it
                Context.reloadProperties
                assertEquals(status, NOT_READ)
            }
            assertEquals(shown.length, 1)
        }
        finally Dialog.showErrorMessage = show
    }

    test("the error of the properties at startup is not shown once Exit is asked") {
        val shown = scala.collection.mutable.ListBuffer.empty[String]
        val show = Dialog.showErrorMessage
        Dialog.showErrorMessage = (msg, _) => shown += msg
        def flush(): Unit = SwingUtilities.invokeAndWait(() => ())
        // As once the message loop runs
        def showAtStartup(msg: String): Unit = {
            Context.showStartupLoadError(msg)
            HookThread.ForTests.runPosted()
        }
        HookThread.ForTests.dropPosted()
        try {
            showAtStartup("one")
            flush()
            assertEquals(shown.toList, List("one"))

            // Asked after the error was passed to the Swing thread, before it is shown there
            SwingUtilities.invokeAndWait { () =>
                showAtStartup("two")
                Context.ForTests.setExitRequested(true)
            }
            flush()
            assertEquals(shown.toList, List("one"))
            assert(!Context.isSwitchHeld)
        }
        finally {
            Context.ForTests.setExitRequested(false)
            Dialog.showErrorMessage = show
        }
    }

    test("the exclusions' store error is kept through a Reload that cannot read them") {
        loadEmpty()
        Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM))
        Context.storeProperties
        assert(Files.exists(exclusionsPath))

        // Read-only: their change is not stored
        readOnly(exclusionsPath, true)
        try {
            Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM, OTHER_PROGRAM))
            Context.storeProperties
            assertEquals(status, EXCLUSIONS_NOT_SAVED)

            // A Reload that cannot read them keeps the list running and the error of its store
            locked(exclusionsPath) {
                assert(Context.ForTests.reloadProperties())
                assertEquals(status, EXCLUSIONS_NOT_READ)
                assertEquals(Context.getExcludedPrograms, Vector(EXCLUDED_PROGRAM, OTHER_PROGRAM))
                Context.ForTests.unstoredReason(false) match {
                    case Some(_: AccessDeniedException) => ()
                    case other => fail(s"not the error of the store: $other")
                }
            }
        }
        finally {
            readOnly(exclusionsPath, false)
        }

        // Read again: the list of the file, nothing left not stored
        assert(Context.ForTests.reloadProperties())
        assertEquals(status, None)
        assertEquals(Context.getExcludedPrograms, Vector(EXCLUDED_PROGRAM))
    }

    test("the reason of the changes not stored, of both files") {
        loadEmpty()
        Context.ForTests.setNumber(DataID.pollTimeout, 300)
        Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM))
        Context.storeProperties

        readOnly(propertiesPath, true)
        readOnly(exclusionsPath, true)
        try {
            Context.ForTests.setNumber(DataID.pollTimeout, 350)
            Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM, OTHER_PROGRAM))
            Context.storeProperties
            def reason(settings: Boolean): String =
                Context.ForTests.unstoredReason(settings).map(e => String.valueOf(e.getMessage)).getOrElse("")
            // Of the settings if some are left, else of the excluded programs
            assert(reason(true).contains(propertiesPath.getFileName.toString), reason(true))
            assert(reason(false).contains(exclusionsPath.getFileName.toString), reason(false))
        }
        finally {
            readOnly(propertiesPath, false)
            readOnly(exclusionsPath, false)
        }
    }

    test("the reason of the changes not stored is of the list changed, not of another not read") {
        loadEmpty()
        val hScrollPath = Properties.getListPath(Properties.HSCROLL_EXT, Properties.DEFAULT_DEF)
        Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM))
        Context.ForTests.setHScrollPrograms(Seq("""C:\Apps\one.exe"""))
        Context.storeProperties
        // The excluded programs not read at a Reload (not changed), H-Scroll Compatibility changed
        // and not written (read-only)
        locked(exclusionsPath) {
            assert(Context.ForTests.reloadProperties())
        }
        readOnly(hScrollPath, true)
        try {
            Context.ForTests.setHScrollPrograms(Seq("""C:\Apps\one.exe""", """C:\Apps\two.exe"""))
            Context.storeProperties
            Context.ForTests.unstoredReason(false) match {
                case Some(e: AccessDeniedException) => assert(e.getMessage.contains(hScrollPath.getFileName.toString), e.getMessage)
                case other => fail(s"not the error of the H-Scroll Compatibility file: $other")
            }
            // And the warning of the settings dialog
            assertEquals(status, Some("The changes could not be saved to the H-Scroll Compatibility file"))
        }
        finally {
            readOnly(hScrollPath, false)
        }
    }

    test("H-Scroll Compatibility has Explorer by default, keeps an empty list, and Reset sets it back") {
        val path = Properties.getListPath(Properties.HSCROLL_EXT, Properties.DEFAULT_DEF)
        val explorer = java.nio.file.Paths.get(System.getenv("SystemRoot"), "explorer.exe").toString
        // Its file not found: Explorer, and no file written for it
        loadEmpty()
        assertEquals(Context.getHScrollPrograms.map(_.toLowerCase), Vector(explorer.toLowerCase))
        Context.storeProperties
        assert(!Files.exists(path))

        // Explorer removed: an empty file, read as none
        Context.ForTests.setHScrollPrograms(Nil)
        Context.storeProperties
        assert(Files.exists(path))
        assertEquals(Files.readString(path), "")
        assert(Context.ForTests.reloadProperties())
        assertEquals(Context.getHScrollPrograms, Vector.empty)

        // Reset to defaults: Explorer again, the file deleted; the excluded programs none
        Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM))
        Context.ForTests.resetToDefaults()
        assertEquals(Context.getHScrollPrograms.map(_.toLowerCase), Vector(explorer.toLowerCase))
        assertEquals(Context.getExcludedPrograms, Vector.empty)
        assert(!Files.exists(path))
        assert(!Files.exists(exclusionsPath))
        assertEquals(status, None)
    }

    test("a list is deleted as its defaults only if Windows takes the paths as the same") {
        withFile { path =>
            val list = path.resolveSibling("a.hscroll")
            val defaults = Array("C:\\Windows\\explorer.exe")
            def write(entry: String): Unit = {
                Files.writeString(list, "old\r\n")
                Properties.writeList(list, defaults, Array(entry))
            }
            // In another case: the defaults, deleted
            write("c:\\WINDOWS\\Explorer.EXE")
            assert(!Files.exists(list))
            // Another folder, the dotless i (U+0131): "I" in upper case for Java, not for Windows
            for (entry <- Seq("C:\\W\u0131ndows\\explorer.exe", "C:\\Other\\explorer.exe")) {
                write(entry)
                assert(Files.exists(list), entry)
                assertEquals(Properties.readList(list, defaults).toList, List(entry))
                Files.delete(list)
            }
        }
    }

    test("dragThreshold is loaded in 0 - 500, else it is its default 3") {
        loadEmpty()
        assertEquals(Context.ForTests.defaultSetting(DataID.dragThreshold), Some("3"))
        def load(lines: String*): Int = {
            Files.writeString(propertiesPath, lines.mkString("", "\r\n", "\r\n"))
            assert(Context.ForTests.reloadProperties())
            Context.getDragThreshold
        }
        assertEquals(load("dragThreshold=500"), 500)
        // 0 stored (the default before 3) is kept
        assertEquals(load("dragThreshold=0"), 0)
        assertEquals(load("dragThreshold=501"), 3)
        assertEquals(load("dragThreshold=7"), 7)
        assertEquals(load("dragThreshold=-1"), 3)
        assertEquals(load("dragThreshold=7"), 7)
        assertEquals(load("dragThreshold=x"), 3)
        // Missing (the properties of 2.16.0 and before)
        assertEquals(load("dragThreshold=7"), 7)
        assertEquals(load("cursorChange=true"), 3)
        Context.ForTests.setNumber(DataID.dragThreshold, 0)
    }

    test("the modifier keys of the drag triggers and reinstallHooks are loaded, else their defaults") {
        loadEmpty()
        val modifiers = List(
            DataID.ignoreDragWithShift -> (() => Context.isIgnoreDragWithShift),
            DataID.ignoreDragWithCtrl -> (() => Context.isIgnoreDragWithCtrl),
            DataID.ignoreDragWithAlt -> (() => Context.isIgnoreDragWithAlt),
            DataID.ignoreDragWithWin -> (() => Context.isIgnoreDragWithWin))
        for ((id, _) <- modifiers)
            assertEquals(Context.ForTests.defaultSetting(id), Some("false"))
        assertEquals(Context.ForTests.defaultSetting(DataID.reinstallHooks), Some("true"))
        def load(lines: String*): Unit = {
            Files.writeString(propertiesPath, lines.mkString("", "\r\n", "\r\n"))
            assert(Context.ForTests.reloadProperties())
        }
        for ((id, isSet) <- modifiers) {
            load(s"$id=true")
            assert(isSet())
            // Missing (the properties of 2.17.0 and before)
            load("cursorChange=true")
            assert(!isSet())
        }
        load("reinstallHooks=false")
        assert(!Context.isReinstallHooksAfterResume)
        load("cursorChange=true")
        assert(Context.isReinstallHooksAfterResume)
    }

    test("the new double triggers are read by both names, stored by the long one") {
        loadEmpty()
        Context.ForTests.setTrigger(DataID.LX1)
        Context.storeProperties
        assert(Files.readString(propertiesPath).contains("firstTrigger=LX1Trigger\r\n"))
        assert(Context.ForTests.reloadProperties())
        assert(Context.isTrigger(LX1Trigger))

        def load(line: String): Unit = {
            Files.writeString(propertiesPath, line + "\r\n")
            assert(Context.ForTests.reloadProperties())
        }
        for ((name, t) <- List(DataID.LX1 -> LX1Trigger, DataID.LX2 -> LX2Trigger,
                               DataID.RX1 -> RX1Trigger, DataID.RX2 -> RX2Trigger)) {
            load(s"firstTrigger=$name")
            assert(Context.isTrigger(t), name)
            load(s"firstTrigger=${name}Trigger")
            assert(Context.isTrigger(t), name)
        }
    }

    test("the defaults are those of a start, not the settings of a test") {
        // Reset to defaults sets them back (resetSettings): kept before the tests changed any
        // setting
        loadEmpty()
        assertEquals(Context.ForTests.defaultSetting(DataID.firstTrigger), Some("RightDragTrigger"))
        assertEquals(Context.ForTests.defaultSetting(DataID.targetVKCode), Some(DataID.VK_NONCONVERT))
        assertEquals(Context.ForTests.defaultSetting(DataID.pollTimeout), Some("200"))
    }

    test("a Reload that excludes the program under a waiting LR trigger ends its wait") {
        // The LR trigger waits over a program, then a Reload excludes it (e.g. --sendReloadProp
        // with the trigger held): the wait ends as by a move, its down resent (the trigger pressed
        // there passes), and the other button pressed there does not start scroll mode
        import Harness.Button.{ Left, Right }
        import Harness.Decision.{ Pass, Suppress }
        loadEmpty()
        Context.ForTests.setTrigger(DataID.LR)
        Context.storeProperties
        addExcludedPoint(100, 100)
        assertEquals(down(Left, 100, 100, 1000), Suppress)
        Properties.writeExclusions(exclusionsPath, Array(EXCLUDED_PROGRAM))
        assert(Context.ForTests.reloadProperties())
        val downs = takeSent(1, 1000)
        assertEquals(downs.flatMap(buttonOfInput), List((Left, true)))
        assertEquals(receive(downs.head), Pass)
        assert(!waitTimesOut())
        assertEquals(down(Right, 100, 100, 1050), Pass)
        assert(!isScrolling)
        // The up of the resent down passes, and the other button's
        assertEquals(up(Left, 100, 100, 1100), Pass)
        assert(noneSent(50))
        assertEquals(up(Right, 100, 100, 1150), Pass)
    }

    // The file edited outside W10Wheel and not reloaded
    private def editFile(lines: String*): Unit =
        Files.writeString(propertiesPath, lines.mkString("\r\n") + "\r\n")

    private def propertiesText: String = Files.readString(propertiesPath)

    private def utf8(lines: String*): Array[Byte] =
        lines.map(_ + "\r\n").mkString.getBytes(StandardCharsets.UTF_8)

    private def assertBytes(path: Path, expected: Array[Byte], clue: String): Unit = {
        val bytes = Files.readAllBytes(path)
        assert(bytes.sameElements(expected), s"$clue: ${new String(bytes, StandardCharsets.ISO_8859_1)}")
    }

    // A text of these lines in the encodings and with the line breaks a file can have (what it is,
    // its bytes)
    private def formatsOf(lines: String*): List[(String, Array[Byte])] = {
        def bytes(newline: String, charset: String, bom: Boolean): Array[Byte] =
            ((if (bom) 0xFEFF.toChar.toString else "") + lines.map(_ + newline).mkString).getBytes(charset)
        List("UTF-8", "UTF-16LE", "UTF-16BE", "UTF-32LE", "UTF-32BE").map(cs => s"$cs BOM" -> bytes("\r\n", cs, true)) ++
            List("UTF-16LE BOM LF" -> bytes("\n", "UTF-16LE", true), "LF" -> bytes("\n", "UTF-8", false),
                 "CR" -> bytes("\r", "UTF-8", false), "CRLF" -> bytes("\r\n", "UTF-8", false))
    }

    test("a file of any encoding and line break is read, and written in UTF-8 without a BOM, with CRLF") {
        loadEmpty()
        for ((format, bytes) <- formatsOf("# \u8a2d\u5b9a", "", "unknownKey=\u5024 # \u6ce8", "pollTimeout=300 # mine", "not a property")) {
            Files.write(propertiesPath, bytes)
            assert(Context.ForTests.reloadProperties())
            assertEquals(Context.getPollTimeout, 300, format)

            // Not written again when nothing has changed
            Context.storeProperties
            assertBytes(propertiesPath, bytes, format)

            // The line of the setting changed only
            Context.ForTests.setNumber(DataID.pollTimeout, 350)
            Context.storeProperties
            assertEquals(status, None)
            assertBytes(propertiesPath,
                        utf8("# \u8a2d\u5b9a", "", "unknownKey=\u5024 # \u6ce8", "pollTimeout=350 # mine", "not a property"), format)
        }

        // An invalid byte (a comment in another encoding) is replaced, not an error
        Files.write(propertiesPath, "# \u00e9\npollTimeout=300\n".getBytes(StandardCharsets.ISO_8859_1))
        assert(Context.ForTests.reloadProperties())
        Context.ForTests.setNumber(DataID.pollTimeout, 350)
        Context.storeProperties
        assertBytes(propertiesPath, utf8("# \ufffd", "pollTimeout=350"), "invalid")

        // The first store (no file): all the settings, once one has changed
        loadEmpty()
        Context.storeProperties
        assert(!Files.exists(propertiesPath))
        Context.ForTests.setNumber(DataID.pollTimeout, 250)
        Context.storeProperties
        val first = Files.readAllBytes(propertiesPath)
        val lines = new String(first, StandardCharsets.UTF_8).split("\r\n").toSeq
        assert(lines.contains("pollTimeout=250"))
        assert(lines.contains("verticalThreshold=0"), lines)
        assertBytes(propertiesPath, utf8(lines*), "first")
        assert(lines.forall(l => !l.contains("\n") && !l.contains("\r")))
    }

    test("new properties are written in UTF-8 without a BOM, with CRLF, whatever the file copied") {
        loadEmpty()
        val path = Properties.getPath("Added")
        val p = new Properties.SProperties
        p.setProperty("a", "1")
        p.setProperty("b", "\u5024")
        def add(): Unit = {
            Properties.NewFile.create(path, Properties.newLines(propertiesPath, p)).close()
        }
        for ((format, bytes) <- formatsOf("# \u8a2d\u5b9a", "unknownKey=\u5024", "a=0 # mine")) {
            Files.write(propertiesPath, bytes)
            add()
            assertBytes(path, utf8("# \u8a2d\u5b9a", "unknownKey=\u5024", "a=1 # mine", "b=\u5024"), format)
            // The file copied stays as it is
            assertBytes(propertiesPath, bytes, format)
            Files.delete(path)
        }
        // No file to copy
        Files.delete(propertiesPath)
        add()
        assertBytes(path, utf8("a=1", "b=\u5024"), "none")
    }

    test("the lists of programs are read in any encoding, and written in UTF-8 without a BOM, with CRLF") {
        val one = "C:\\\u30b2\u30fc\u30e0\\one.exe"
        val two = "C:\\Apps\\two.exe"
        loadEmpty()
        // The file of Default, for its lists to be stored with
        Context.storeProperties
        val hScrollPath = Properties.getListPath(Properties.HSCROLL_EXT, Properties.DEFAULT_DEF)
        for ((format, bytes) <- formatsOf(one, "")) {
            Files.write(exclusionsPath, bytes)
            Files.write(hScrollPath, bytes)
            assert(Context.ForTests.reloadProperties())
            assertEquals(Context.getExcludedPrograms, Vector(one), format)
            assertEquals(Context.getHScrollPrograms, Vector(one), format)

            // Not written again when nothing has changed
            Context.storeProperties
            assertBytes(exclusionsPath, bytes, format)
            assertBytes(hScrollPath, bytes, format)

            Context.ForTests.setExcludedPrograms(Seq(one, two))
            Context.ForTests.setHScrollPrograms(Seq(two, one))
            Context.storeProperties
            assertEquals(status, None)
            assertBytes(exclusionsPath, utf8(one, two), format)
            assertBytes(hScrollPath, utf8(two, one), format)
        }
    }

    // The folder with all in it
    private def deleteAll(dir: Path): Unit =
        Using.resource(Files.walk(dir)) { paths =>
            paths.sorted(java.util.Comparator.reverseOrder[Path]).forEach(p => Files.delete(p))
        }

    // The file written (a list of one program) in a folder of its own, given to f with its folder: no
    // other file is left there
    private def withFile(f: Path => Unit): Unit = {
        val dir = Files.createTempDirectory("W10Wheel.Tests-")
        try {
            val path = dir.resolve("a.exclusions")
            Properties.writeExclusions(path, Array("one"))
            f(path)
            assertEquals(dir.toFile.list().toList, List("a.exclusions"))
        }
        finally {
            deleteAll(dir)
        }
    }

    // What the program that has the file open reads from it
    private def readHeld(h: WinNT.HANDLE): String = {
        val buf = new Array[Byte](100)
        val n = new IntByReference
        assert(Kernel32.INSTANCE.ReadFile(h, buf, buf.length, n, null))
        new String(buf, 0, n.getValue, StandardCharsets.UTF_8)
    }

    private val SHARE_READ_WRITE = WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE
    private val SHARE_ALL = SHARE_READ_WRITE | WinNT.FILE_SHARE_DELETE

    private def isHidden(path: Path): Boolean = Files.getAttribute(path, "dos:hidden") == true

    test("a file open in another program is replaced if it shares its deletion, else written directly") {
        withFile { path =>
            // Replaced: the other program still has the old file
            held(path, SHARE_ALL) { h =>
                Properties.writeExclusions(path, Array("two"))
                assertEquals(readHeld(h), "one\r\n")
            }
            assertEquals(Files.readString(path), "two\r\n")

            // Written directly: it sees the file written (shorter than it was: truncated)
            held(path, SHARE_READ_WRITE) { h =>
                Properties.writeExclusions(path, Array("3"))
                assertEquals(readHeld(h), "3\r\n")
            }
            assertEquals(Files.readString(path), "3\r\n")

            // Neither: an error, after 3 tries 10 ms apart, the file left as it was
            for (share <- Seq(WinNT.FILE_SHARE_READ, 0)) {
                held(path, share) { _ =>
                    val start = System.nanoTime
                    val e = intercept[java.io.IOException](Properties.writeExclusions(path, Array("four")))
                    val ms = (System.nanoTime - start) / 1e6
                    assert(ms >= 15, ms)
                    assert(e.getMessage.contains("a.exclusions"), e.getMessage)
                }
                assertEquals(Files.readString(path), "3\r\n")
            }
        }
    }

    test("a file written keeps its attributes and its permissions, replaced or written directly") {
        withFile { path =>
            Files.setAttribute(path, "dos:hidden", true)
            // A permission of its own (not of its folder): Everyone (S-1-1-0) can read it
            val everyone = com.sun.jna.platform.win32.Advapi32Util.getAccountBySid("S-1-1-0").name
            val view = Files.getFileAttributeView(path, classOf[AclFileAttributeView])
            val entry = AclEntry.newBuilder.setType(AclEntryType.ALLOW)
                .setPrincipal(path.getFileSystem.getUserPrincipalLookupService.lookupPrincipalByName(everyone))
                .setPermissions(AclEntryPermission.READ_DATA, AclEntryPermission.READ_ATTRIBUTES).build()
            val acl = new java.util.ArrayList(view.getAcl)
            acl.add(0, entry)
            view.setAcl(acl)
            assert(view.getAcl.contains(entry))

            Properties.writeExclusions(path, Array("two"))
            assertEquals(Files.readString(path), "two\r\n")
            assert(isHidden(path))
            assert(view.getAcl.contains(entry), view.getAcl)

            held(path, SHARE_READ_WRITE)(_ => Properties.writeExclusions(path, Array("three")))
            assertEquals(Files.readString(path), "three\r\n")
            assert(isHidden(path))
            assert(view.getAcl.contains(entry), view.getAcl)
        }
    }

    test("a file of a long path is replaced too") {
        withFile { path =>
            val top = path.resolveSibling("d" * 50)
            val dir = (1 to 5).foldLeft(top)((d, i) => d.resolve(i.toString * 50))
            Files.createDirectories(dir)
            val long = dir.resolve("long.exclusions")
            assert(long.toString.length > 300)
            Properties.writeExclusions(long, Array("one"))
            // Replaced, not written directly
            held(long, SHARE_ALL) { h =>
                Properties.writeExclusions(long, Array("two"))
                assertEquals(readHeld(h), "one\r\n")
            }
            assertEquals(Files.readString(long), "two\r\n")
            assertEquals(dir.toFile.list().toList, List("long.exclusions"))
            deleteAll(top)
        }
    }

    test("a file of the longest name (255 characters) is made and replaced") {
        withFile { path =>
            // The second: the name of the file written first would be cut within a surrogate pair
            // (at 242 characters, an even number: the pairs start at an odd one)
            for (chars <- Seq("n" * 244, "n" + "\ud83d\ude00" * 121 + "n")) {
                val long = path.resolveSibling(chars + ".exclusions")
                assertEquals(long.getFileName.toString.length, 255)
                def files: Set[String] = path.getParent.toFile.list().toSet
                val expected = Set(path, long).map(_.getFileName.toString)

                Properties.writeExclusions(long, Array("one"))
                assertEquals(Files.readString(long), "one\r\n")
                assertEquals(files, expected)

                // Replaced, not written directly
                held(long, SHARE_ALL) { h =>
                    Properties.writeExclusions(long, Array("two"))
                    assertEquals(readHeld(h), "one\r\n")
                }
                assertEquals(Files.readString(long), "two\r\n")
                assertEquals(files, expected)
                Files.delete(long)
            }
        }
    }

    test("properties of the longest name are stored") {
        loadEmpty()
        val name = "n" * (255 - ".W10Wheel.".length - ".properties".length)
        val path = Properties.getPath(name)
        assertEquals(path.getFileName.toString.length, 255)
        def files: List[String] = new File(Properties.USER_DIR).list().toList
        val p = new Properties.SProperties
        p.setProperty("a", "1")
        p.store(path)
        assertBytes(path, utf8("a=1"), "new")
        assertEquals(files, List(path.getFileName.toString))
        p.setProperty("a", "2")
        p.update(path, Seq("a"))
        assertBytes(path, utf8("a=2"), "updated")
        assertEquals(files, List(path.getFileName.toString))
        Files.delete(path)
    }

    test("the name of the file written first is cut to 255 characters, not within a surrogate pair") {
        val suffix = "-01234567.tmp"
        val max = 255 - suffix.length
        val pair = "\ud83d\ude00"
        assertEquals(Properties.tempName("a.properties", suffix), "a.properties" + suffix)
        assertEquals(Properties.tempName("n" * max, suffix), "n" * max + suffix)
        assertEquals(Properties.tempName("n" * (max + 1), suffix), "n" * max + suffix)
        // The pair fits whole, or is left out whole
        assertEquals(Properties.tempName("n" * (max - 2) + pair + "n", suffix), "n" * (max - 2) + pair + suffix)
        assertEquals(Properties.tempName("n" * (max - 1) + pair, suffix), "n" * (max - 1) + suffix)
    }

    test("the names of the properties are listed without case, as Windows compares them") {
        assertEquals(Properties.sortNames(Seq("cherry", "Banana", "apple", "a_b", "aZ", "a", "A")),
                     Seq("A", "a", "apple", "aZ", "a_b", "Banana", "cherry"))
        // U+00E9 (e acute) sorts as its upper case, U+0131 (dotless i) as itself
        assertEquals(Properties.sortNames(Seq("\u00e9b", "\u00c9a", "\u0131", "j")),
                     Seq("j", "\u00c9a", "\u00e9b", "\u0131"))

        loadEmpty()
        for (n <- Seq("cherry", "Banana", "apple"))
            Files.writeString(Properties.getPath(n), "pollTimeout=300\r\n")
        assertEquals(Properties.getUserDefNames, Some(Seq("apple", "Banana", "cherry")))
    }

    test("properties are found by name in any case, Default never as a file of its name") {
        loadEmpty()
        val other = Properties.getPath("Other")
        val bad = Properties.getPath("default")
        assertEquals(bad.getFileName.toString, ".W10Wheel.default.properties")
        try {
            for (path <- Seq(other, bad))
                Files.writeString(path, "pollTimeout=300\r\n")
            for (name <- Seq("default", "DEFAULT", "Default"))
                assertEquals(Properties.findName(name), Some("Default"), name)
            for (name <- Seq("Other", "other", "OTHER"))
                assertEquals(Properties.findName(name), Some("Other"), name)
            assertEquals(Properties.findName("none"), None)
        }
        finally {
            Files.deleteIfExists(other)
            Files.deleteIfExists(bad)
        }
    }

    test("properties are found by name in another case as Windows compares the names of files") {
        loadEmpty()
        // The micro sign and the Greek capital mu: two files. The small mu is the second for
        // Windows, both for Java (equalsIgnoreCase).
        val micro = Properties.getPath("\u00b5")
        val capital = Properties.getPath("\u039c")
        try {
            // Told apart by what they have (Files.isSameFile compares the paths as Java does)
            Files.writeString(micro, "pollTimeout=300\r\n")
            Files.writeString(capital, "pollTimeout=350\r\n")
            assertEquals(Files.readString(micro), "pollTimeout=300\r\n")
            assertEquals(Files.readString(Properties.getPath("\u03bc")), "pollTimeout=350\r\n")
            assertEquals(Properties.findName("\u03bc"), Some("\u039c"))
            for (name <- Seq("\u00b5", "\u039c"))
                assertEquals(Properties.findName(name), Some(name))
        }
        finally {
            Files.deleteIfExists(micro)
            Files.deleteIfExists(capital)
        }
    }

    test("a symbolic link stays a link, the file it points to is written, made if there is none") {
        withFile { path =>
            val link = path.resolveSibling("link.exclusions")
            // Needs the developer mode of Windows, or an administrator
            val made =
                try {
                    Files.createSymbolicLink(link, path.getFileName)
                    true
                }
                catch { case _: java.io.IOException => false }
            assume(made, "no symbolic link can be made")
            Properties.writeExclusions(link, Array("two"))
            assert(Files.isSymbolicLink(link))
            assertEquals(Files.readString(path), "two\r\n")

            Files.delete(path)
            Properties.writeExclusions(link, Array("three"))
            assert(Files.isSymbolicLink(link))
            assertEquals(Files.readString(path), "three\r\n")
            Files.delete(link)
        }
    }

    test("a custom table set is stored, and its lines read are not written again") {
        loadEmpty()
        Context.ForTests.setCustomTable(Array(1, 5, 10), Array(1.0, 2.5, 4.0))
        Context.ForTests.setBoolean(DataID.customAccelTable, true)
        Context.storeProperties
        assert(propertiesText.contains("customAccelThreshold=1, 5, 10"))
        assert(propertiesText.contains("customAccelMultiplier=1.0, 2.5, 4.0"))

        // Read back as the same table
        assert(Context.ForTests.reloadProperties())
        assertEquals(Context.getAccelThreshold.toList, List(1, 5, 10))
        assertEquals(Context.getAccelMultiplier.toList, List(1.0, 2.5, 4.0))

        // The lines as written in the file (their spaces, a comment) stay when another setting is
        // stored, valid or not
        for (threshold <- Seq("1,5,10 # mine", "10,5,1 # mine")) {
            editFile(s"customAccelThreshold=$threshold", "customAccelMultiplier=1.0,2.5,4.0")
            assert(Context.ForTests.reloadProperties())
            Context.ForTests.setNumber(DataID.pollTimeout, 300)
            Context.storeProperties
            val text = propertiesText
            assert(text.contains(s"customAccelThreshold=$threshold\r\n"), text)
            assert(text.contains("customAccelMultiplier=1.0,2.5,4.0\r\n"), text)
            assert(text.contains("pollTimeout=300"), text)
        }

        // Set again: written in place of the lines (the comment kept)
        Context.ForTests.setCustomTable(Array(0, 20), Array(0.5, 3.25))
        Context.storeProperties
        assert(propertiesText.contains("customAccelThreshold=0, 20 # mine"), propertiesText)
        assert(propertiesText.contains("customAccelMultiplier=0.5, 3.25"), propertiesText)
        assertEquals(status, None)
    }

    test("the thresholds and the multipliers of the custom table are written together") {
        loadEmpty()
        editFile("customAccelThreshold=1,3", "customAccelMultiplier=1.0,2.0")
        assert(Context.ForTests.reloadProperties())
        // A row added in the file, then the multipliers only changed in the dialog
        editFile("customAccelThreshold=1,3,5", "customAccelMultiplier=1.0,2.0")
        Context.ForTests.setCustomTable(Array(1, 3), Array(1.0, 4.0))
        Context.storeProperties
        assert(propertiesText.contains("customAccelThreshold=1, 3\r\n"), propertiesText)
        assert(propertiesText.contains("customAccelMultiplier=1.0, 4.0\r\n"), propertiesText)
    }

    test("Reset to defaults keeps the custom table of the file") {
        loadEmpty()
        editFile("customAccelThreshold=1,3", "customAccelMultiplier=1.0,2.0")
        assert(Context.ForTests.reloadProperties())
        // Edited in the file and not reloaded: kept, as the other keys that are not settings
        editFile("customAccelThreshold=1,3,5 # mine", "customAccelMultiplier=1.0,2.0,3.0")
        Context.ForTests.resetToDefaults()
        assert(propertiesText.contains("customAccelThreshold=1,3,5 # mine\r\n"), propertiesText)
        assert(propertiesText.contains("customAccelMultiplier=1.0,2.0,3.0\r\n"), propertiesText)
        assert(propertiesText.contains("pollTimeout="), propertiesText)

        // Set and not stored yet (e.g. the file could not be written): written by the reset
        assert(Context.ForTests.reloadProperties())
        locked(propertiesPath) {
            Context.ForTests.setCustomTable(Array(2, 4), Array(1.5, 2.5))
            Context.storeProperties
        }
        Context.ForTests.resetToDefaults()
        assert(propertiesText.contains("customAccelThreshold=2, 4 # mine\r\n"), propertiesText)
        assert(propertiesText.contains("customAccelMultiplier=1.5, 2.5\r\n"), propertiesText)
        assertEquals(status, None)
    }
}
