package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The settings file (AtomicFile, and the state of Settings), as W10Wheel.NET tests it
// (SettingsFileTests.fs): when it is written, and what is left of it when it cannot be. In a folder of its
// own (Settings.USER_DIR), not the user's.

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.{ AccessDeniedException, Files, Path, StandardCopyOption }
import java.nio.file.attribute.{ AclEntry, AclEntryPermission, AclEntryType, AclFileAttributeView }

import scala.util.Using

import com.google.gson.JsonObject
import com.sun.jna.platform.win32.{ Kernel32, WinBase, WinNT }
import com.sun.jna.ptr.IntByReference

import SettingsFiles._

object SettingsFileSuite {
    private val realReplace = AtomicFile.replaceFile

    // The folder with all in it
    private def deleteAll(dir: Path): Unit =
        Using.resource(Files.walk(dir)) { paths =>
            paths.sorted(java.util.Comparator.reverseOrder[Path]).forEach { p =>
                if (!Files.isSymbolicLink(p)) p.toFile.setWritable(true)
                Files.delete(p)
            }
        }

    // In a folder of its own (Settings.USER_DIR), nothing loaded
    def inFolder(test: Path => Unit): Unit = {
        Harness.reset(DataID.RightDrag, DataID.None)
        val dir = Files.createTempDirectory("W10Wheel.Tests-settings-")
        val before = Settings.USER_DIR
        Settings.USER_DIR = dir.toString
        Context.ForTests.forgetLoaded()
        try test(dir)
        finally {
            AtomicFile.replaceFile = realReplace
            Context.ForTests.forgetLoaded()
            Settings.USER_DIR = before
            deleteAll(dir)
        }
    }
}

class SettingsFileSuite extends munit.FunSuite {
    import SettingsFileSuite._

    private val MACHINE = Settings.Machine("en", """C:\Windows""")
    private val NAME = ".W10Wheel.json"
    private val SHARE_READ_WRITE = WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE

    private def path: Path = Settings.getPath
    private def backup: Path = AtomicFile.backupOf(path)
    private def oldPath: Path = OldSettings.propertiesPath(DEFAULT)
    private def files(dir: Path): List[String] = filesIn(dir.toString)
    private def load(): Either[Settings.LoadError, Unit] = Settings.load(() => OldSettings.migrate(MACHINE))
    private def peek(): Either[Settings.LoadError, JsonObject] = Settings.peek(() => OldSettings.migrate(MACHINE))
    private def write(path: Path, text: String): Unit = Files.writeString(path, text)
    private def read(path: Path): String = Files.readString(path)

    private def withTimeout(ms: Int): String =
        s"""{ "version": 1, "profiles": { "Default": { "settings": { "pollTimeout": $ms } } } }"""

    private def timeoutOf(root: JsonObject): Int =
        Settings.valueOf(MACHINE, Settings.getProfile(root, DEFAULT),
                         Settings.items.find(_.name == DataID.pollTimeout).get) match {
            case Settings.Value.Num(n) => n
            case v => fail(s"$v")
        }

    private def timeout: Int = timeoutOf(Settings.getDocument)
    private def timeoutIn(path: Path): Int =
        Settings.parse(path, read(path)).fold(e => fail(s"$e"), timeoutOf)
    private def setTimeout(ms: Int): Unit =
        Settings.setValue(Settings.getDocument, DEFAULT, DataID.pollTimeout, Settings.Value.Num(ms))

    private def assertLoaded(result: Either[Settings.LoadError, Unit]): Unit = {
        assertEquals(result, Right(()))
        assertEquals(Settings.getLoadError, None)
    }

    private def assertNotRead(path: Path, result: Either[Settings.LoadError, Unit]): Unit = {
        result match {
            case Left(Settings.LoadError.NotRead(p, _)) => assertEquals(p, path)
            case r => fail(s"$r")
        }
        assert(Settings.getLoadError.isDefined)
    }

    test("nothing is written before the first change, then only what is changed") {
        inFolder { dir =>
            // Not loaded: a change is not stored
            setTimeout(300)
            Settings.store()
            assertLoaded(load())
            Settings.store()
            assertEquals(files(dir), Nil)
            assertEquals(timeout, 200)
            setTimeout(300)
            assert(Settings.isUnstored)
            Settings.store()
            assert(!Settings.isUnstored)
            assertEquals(files(dir), List(NAME))
            // UTF-8 without a BOM, with the line breaks of Windows
            val lines = List("{", "  \"version\": 1,", "  \"profiles\": {", "    \"Default\": {", "      \"settings\": {",
                             "        \"pollTimeout\": 300", "      }", "    }", "  }", "}")
            assertEquals(new String(Files.readAllBytes(path), StandardCharsets.ISO_8859_1), lines.mkString("\r\n"))
        }
    }

    test("a file read and not changed is not written again") {
        inFolder { _ =>
            val text = withTimeout(300).replace("\"settings\"", "\"future\": [ 1.50, \"\u65e5\u672c & <a>\" ], \"settings\"")
            write(path, text)
            assertLoaded(load())
            Settings.store()
            assertEquals(read(path), text)
            // The order is kept, and the texts are written as they are
            setTimeout(400)
            Settings.store()
            val stored = read(path)
            assert(stored.contains("1.50"), stored)
            assert(stored.contains("\u65e5\u672c & <a>"), stored)
            assert(stored.indexOf("future") < stored.indexOf("settings"), stored)
        }
    }

    test("a store that fails leaves the file, and is done with the next change") {
        inFolder { dir =>
            write(path, withTimeout(300))
            assertLoaded(load())
            locked(path, SHARE_READ_WRITE) {
                setTimeout(400)
                Settings.store()
                assert(Settings.getStoreError.isDefined)
                assert(Settings.isUnstored)
            }
            assertEquals(read(path), withTimeout(300))
            assertEquals(files(dir), List(NAME))
            // Undone: nothing is left to store
            setTimeout(300)
            Settings.store()
            assertEquals(Settings.getStoreError, None)
            assertEquals(read(path), withTimeout(300))
            setTimeout(400)
            Settings.setScroll(Settings.getDocument, "A", false)
            Settings.store()
            assertEquals(Settings.getStoreError, None)
            assertEquals(timeoutIn(path), 400)
            assert(read(path).contains("\"scroll\": false"))
        }
    }

    test("a change of tryStore is made only if it is stored, with those not stored before") {
        inFolder { _ =>
            def names: Vector[String] = Settings.profileNames(Settings.getDocument)
            def add(): Either[Throwable, Unit] = Settings.tryStore(Settings.addProfile(_, DEFAULT, "a"))
            write(path, withTimeout(300))
            assertLoaded(load())
            locked(path, SHARE_READ_WRITE) {
                setTimeout(400)
                Settings.store()
                assert(add().isLeft)
                assertEquals(names, Vector(DEFAULT))
                assertEquals(timeout, 400)
            }
            assert(add().isRight)
            assertEquals(names, Vector(DEFAULT, "a"))
            assert(!Settings.isUnstored)
            assertEquals(timeoutIn(path), 400)
            Settings.ForTests.reset()
            assertLoaded(load())
            assertEquals(names, Vector(DEFAULT, "a"))
        }
    }

    test("a read-only file is not replaced, and stays read-only") {
        inFolder { dir =>
            write(path, withTimeout(300))
            setReadOnly(path, true)
            assertLoaded(load())
            setTimeout(400)
            Settings.store()
            assert(Settings.getStoreError.exists(_.isInstanceOf[AccessDeniedException]), Settings.getStoreError)
            assertEquals(read(path), withTimeout(300))
            assert(Files.getAttribute(path, "dos:readonly") == true)
            assertEquals(files(dir), List(NAME))
        }
    }

    test("a file replaced keeps its attributes and its permissions") {
        inFolder { _ =>
            write(path, "one")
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

            AtomicFile.write(path, "two".getBytes)
            assertEquals(read(path), "two")
            assert(Files.getAttribute(path, "dos:hidden") == true)
            assert(view.getAcl.contains(entry), view.getAcl)
        }
    }

    // The file opened by another program that shares all, also its deletion: given to test, with what that
    // program reads from it
    private def heldSharingAll(path: Path)(test: (() => String) => Unit): Unit = {
        val k32 = Kernel32.INSTANCE
        val h = k32.CreateFile("""\\?\""" + path, WinNT.GENERIC_READ, SHARE_READ_WRITE | WinNT.FILE_SHARE_DELETE, null,
                               WinNT.OPEN_EXISTING, WinNT.FILE_ATTRIBUTE_NORMAL, null)
        assert(h != WinBase.INVALID_HANDLE_VALUE, s"not opened: $path")
        try test { () =>
            val buf = new Array[Byte](100)
            val n = new IntByReference
            assert(k32.ReadFile(h, buf, buf.length, n, null))
            new String(buf, 0, n.getValue, StandardCharsets.UTF_8)
        }
        finally k32.CloseHandle(h)
    }

    test("a file open in another program that shares its deletion is replaced, also with a long path or name") {
        inFolder { dir =>
            val long = (1 to 5).foldLeft(dir)((d, i) => d.resolve(i.toString * 50))
            Files.createDirectories(long)
            for (file <- Seq(path, long.resolve("settings.json"), dir.resolve("n" * (255 - AtomicFile.BACKUP_SUFFIX.length)))) {
                AtomicFile.write(file, "one".getBytes)
                heldSharingAll(file) { readHeld =>
                    AtomicFile.write(file, "two".getBytes)
                    // The other program still has the old file
                    assertEquals(readHeld(), "one")
                }
                assertEquals(read(file), "two")
                assertEquals(files(file.getParent).filter(n => n.endsWith(".tmp") || n.endsWith(AtomicFile.BACKUP_SUFFIX)), Nil)
            }
        }
    }

    test("a file is read in the encoding of its BOM, else in UTF-8, and is an error with a byte not valid") {
        val text = "\u5024 \ud83d\ude00"
        for (charset <- Seq("UTF-8", "UTF-16LE", "UTF-16BE", "UTF-32LE", "UTF-32BE"))
            assertEquals(AtomicFile.decode(("\ufeff" + text).getBytes(charset)), text, charset)
        assertEquals(AtomicFile.decode(text.getBytes("UTF-8")), text)
        assertEquals(AtomicFile.decode(Array.emptyByteArray), "")
        intercept[java.nio.charset.CharacterCodingException](AtomicFile.decode(Array('a', 0xE9.toByte)))
    }

    test("after a load that fails nothing is stored until one succeeds, and the settings stay") {
        inFolder { _ =>
            val newer = """{ "version": 2 }"""
            write(path, withTimeout(300))
            assertLoaded(load())
            write(path, "{ broken")
            assertNotRead(path, load())
            assertEquals(timeout, 300)
            setTimeout(400)
            Settings.store()
            assert(Settings.tryStore(Settings.addProfile(_, DEFAULT, "a")).isLeft)
            assertEquals(read(path), "{ broken")
            write(path, newer)
            assertEquals(load(), Left(Settings.LoadError.NewerVersion))
            Settings.store()
            assertEquals(read(path), newer)
            write(path, withTimeout(350))
            assertLoaded(load())
            assertEquals(timeout, 350)
            setTimeout(360)
            Settings.store()
            assertEquals(timeoutIn(path), 360)
        }
    }

    test("a file open in another program is not read, at startup neither migrated") {
        inFolder { dir =>
            write(path, withTimeout(300))
            write(oldPath, "pollTimeout=400")
            locked(path) {
                assertNotRead(path, load())
                assertEquals(timeout, 200)
                Settings.store()
            }
            assertEquals(read(path), withTimeout(300))
            assertEquals(files(dir).length, 2)
        }
    }

    // The backup

    // As ReplaceFile fails with ERROR_UNABLE_TO_MOVE_REPLACEMENT_2: the file has the name of its backup
    private def failRenamed(target: Path, backup: Path): Nothing = {
        Files.move(target, backup, StandardCopyOption.REPLACE_EXISTING)
        throw new AtomicFile.ReplaceError(AtomicFile.ERROR_UNABLE_TO_MOVE_REPLACEMENT_2, target,
                                          "The replacement could not be renamed")
    }

    test("a file left under the name of its backup gets its name back at once") {
        inFolder { dir =>
            val replace = AtomicFile.replaceFile
            write(path, withTimeout(300))
            assertLoaded(load())
            var calls = 0
            AtomicFile.replaceFile = (source, target, backup) => {
                calls += 1
                if (calls < 3) failRenamed(target, backup)
                assertEquals(read(target), withTimeout(300))
                replace(source, target, backup)
            }
            setTimeout(400)
            Settings.store()
            assertEquals(calls, 3)
            assertEquals(Settings.getStoreError, None)
            assertEquals(timeoutIn(path), 400)
            assertEquals(files(dir), List(NAME))
        }
    }

    test("if it cannot, the store ends there, and the next load does it, whatever the old files") {
        inFolder { dir =>
            val replace = AtomicFile.replaceFile
            val left = List(NAME + ".replace-backup", ".W10Wheel.properties")
            write(path, withTimeout(400))
            assertLoaded(load())
            write(oldPath, "pollTimeout=250")
            var close: () => Unit = () => ()
            var calls = 0
            AtomicFile.replaceFile = (_, target, backup) => {
                calls += 1
                try failRenamed(target, backup)
                finally close = open(backup, SHARE_READ_WRITE)
            }
            setTimeout(450)
            try {
                Settings.store()
                assertEquals(calls, 1)
                assert(Settings.getStoreError.isDefined)
                assertEquals(files(dir), left)

                // Read, but not renamed: not loaded, not migrated, not stored, and the backup stays
                AtomicFile.replaceFile = replace
                Settings.ForTests.reset()
                assertNotRead(path, load())
                assertEquals(timeout, 200)
                setTimeout(460)
                Settings.store()
                assertEquals(files(dir), left)
            }
            finally close()
            // Before the lock: only read
            assertEquals(peek().map(timeoutOf), Right(400))
            assert(!Files.exists(path))
            assertLoaded(load())
            assertEquals(timeout, 400)
            assertEquals(files(dir), List(NAME, ".W10Wheel.properties"))
        }
    }

    test("a backup left is deleted by a load, not needed for one, and does not come back by a store") {
        inFolder { dir =>
            write(path, withTimeout(300))
            write(backup, withTimeout(250))
            locked(backup, SHARE_READ_WRITE) {
                assertLoaded(load())
                assertEquals(timeout, 300)
                assert(Files.exists(backup))
                // It cannot be replaced by the file: not stored
                setTimeout(400)
                Settings.store()
                assert(Settings.getStoreError.isDefined)
                assertEquals(timeoutIn(path), 300)
            }
            Settings.store()
            assertEquals(files(dir), List(NAME))
            write(backup, withTimeout(250))
            assertLoaded(load())
            assertEquals(files(dir), List(NAME))

            // The file deleted meanwhile: written again, not that of the backup
            write(backup, withTimeout(250))
            Files.delete(path)
            setTimeout(410)
            Settings.store()
            assertEquals(timeoutIn(path), 410)
            assertEquals(files(dir), List(NAME))

            // Not if the file is not valid
            write(path, "{ broken")
            write(backup, withTimeout(250))
            assertNotRead(path, load())
            assertEquals(files(dir).length, 2)
        }
    }

    test("a store succeeds even if the backup cannot be deleted") {
        inFolder { _ =>
            val replace = AtomicFile.replaceFile
            write(path, withTimeout(300))
            assertLoaded(load())
            var close: () => Unit = () => ()
            AtomicFile.replaceFile = (source, target, backup) => {
                replace(source, target, backup)
                close = open(backup, SHARE_READ_WRITE)
            }
            setTimeout(400)
            try Settings.store() finally close()
            assertEquals(Settings.getStoreError, None)
            assert(!Settings.isUnstored)
            assertEquals(timeoutIn(path), 400)
            assert(Files.exists(backup))
        }
    }

    test("a symbolic link stays one, its file is replaced") {
        inFolder { dir =>
            val folder = Files.createDirectory(dir.resolve("synced"))
            val target = folder.resolve("settings.json")
            write(target, withTimeout(300))
            // Needs the developer mode of Windows, or an administrator
            val made =
                try {
                    Files.createSymbolicLink(path, target)
                    true
                }
                catch { case _: IOException => false }
            assume(made, "no symbolic link can be made")
            assertLoaded(load())
            setTimeout(400)
            Settings.store()
            assertEquals(Files.readSymbolicLink(path), target)
            assertEquals(timeoutIn(target), 400)
            assertEquals(files(folder), List("settings.json"))
            // Only the backup is left there
            Files.move(target, AtomicFile.backupOf(path))
            Settings.ForTests.reset()
            assertLoaded(load())
            assertEquals(timeout, 400)
            assertEquals(files(folder), List("settings.json"))
        }
    }

    // The files of an older version

    test("the spaces of the old files are those of W10Wheel.NET") {
        inFolder { _ =>
            val s = "\u00a0"
            assertEquals(OldSettings.parseProperties(Seq(s"${s}a$s=${s}1$s", s"b=$s", s"c=1${s}2")),
                         Map("a" -> "1", "c" -> s"1${s}2"))
            // Not a space there
            assertEquals(OldSettings.parseProperties(Seq("a=1\u001f")), Map("a" -> "1\u001f"))
            assertEquals(OldSettings.parsePrograms(Seq(s"$s[${s}C:\\a.exe$s]$s", s"${s}verticalScrollSpeed$s=${s}50$s")),
                         Vector("C:\\a.exe" -> ProgramSettings.Overrides(verticalScrollSpeed = Some(50))))
            write(oldPath, s"pollTimeout=300$s\ncustomAccelThreshold=1,${s}2\ncustomAccelMultiplier=1.5$s,2.5")
            assertLoaded(load())
            assertEquals(timeoutIn(path), 300)
            val settings = Settings.getProfile(Settings.getDocument, Settings.DEFAULT_PROFILE).get.getAsJsonObject("settings")
            assertEquals(settings.get("customAccelThreshold").toString, "[1,2]")
            assertEquals(settings.get("customAccelMultiplier").toString, "[1.5,2.5]")
        }
    }

    test("the old files are migrated once") {
        inFolder { dir =>
            write(oldPath, "pollTimeout=300")
            assertEquals(peek().map(timeoutOf), Right(300))
            assertEquals(files(dir).length, 1)
            assertLoaded(load())
            assertEquals(timeoutIn(path), 300)
            assert(!Settings.isUnstored)
            write(oldPath, "pollTimeout=350")
            assertLoaded(load())
            assertEquals(timeout, 300)
        }
    }

    test("nothing is migrated if an old file cannot be read") {
        inFolder { _ =>
            write(oldPath, "pollTimeout=300")
            for (file <- Seq(OldSettings.propertiesPath("a"), OldSettings.programsPath("a"),
                             OldSettings.exclusionsPath(DEFAULT), OldSettings.remapPath)) {
                write(OldSettings.propertiesPath("a"), "")
                write(file, "")
                locked(file) {
                    assertNotRead(file, load())
                    assertEquals(timeout, 200)
                    setTimeout(400)
                    Settings.store()
                    assert(!Files.exists(path))
                }
                Settings.ForTests.reset()
                Files.delete(file)
            }
            assertLoaded(load())
            assertEquals(timeoutIn(path), 300)
        }
    }

    test("nothing is migrated if the only file of Default cannot be read, with another profile") {
        inFolder { _ =>
            write(OldSettings.propertiesPath("a"), "pollTimeout=300")
            for (file <- Seq(oldPath, OldSettings.programsPath(DEFAULT), OldSettings.exclusionsPath(DEFAULT),
                             OldSettings.hscrollPath(DEFAULT))) {
                // A folder, as a file that cannot be accessed
                Files.createDirectory(file)
                assertNotRead(file, load())
                Settings.ForTests.reset()
                Files.delete(file)
            }
            assertLoaded(load())
            assertEquals(Settings.profileNames(Settings.getDocument), Vector(DEFAULT, "a"))
        }
    }

    test("many programs are stored without a long wait") {
        val programs = Vector.tabulate(5000) { i =>
            s"C:\\Apps\\app$i.exe" -> ProgramSettings.Overrides(verticalScrollSpeed = Some(10 + i % 190))
        }
        val root = Settings.newDocument()
        val start = System.nanoTime
        Settings.setPrograms(MACHINE, root, DEFAULT, programs)
        Settings.setPrograms(MACHINE, root, DEFAULT, programs)
        assertEquals(Settings.getPrograms(MACHINE, Settings.getProfile(root, DEFAULT)), programs)
        val ms = (System.nanoTime - start) / 1000000
        // Much longer if the whole list is looked through for each program
        assert(ms < 2000, s"$ms ms")
    }

    test("the old files migrated but not stored are with the next store, even with nothing changed") {
        inFolder { dir =>
            write(oldPath, "pollTimeout=300")
            // The file cannot be written: another one, read-only, is there once the old ones are read
            assertLoaded(Settings.load { () =>
                val res = OldSettings.migrate(MACHINE)
                write(path, "")
                setReadOnly(path, true)
                res
            })
            assertEquals(timeout, 300)
            assert(Settings.getStoreError.isDefined)
            assert(Settings.isUnstored)
            setReadOnly(path, false)
            Files.delete(path)
            setTimeout(310)
            setTimeout(300)
            Settings.store()
            assertEquals(Settings.getStoreError, None)
            assertEquals(timeoutIn(path), 300)
            assertEquals(files(dir).length, 2)
        }
    }

    // As W10Wheel runs with them (Context)

    test("without a file, W10Wheel runs with the default values") {
        inFolder { _ =>
            loadProfile(DEFAULT)
            for (item <- Settings.items)
                assertEquals(Context.ForTests.currentSetting(item), Context.ForTests.defaultSetting(item.name), item.name)
        }
        loadEmpty()
    }

    for (sample <- SettingsSamples.samplesOf("migrate"))
        test(s"the old files are migrated at startup, and W10Wheel runs with them: $sample") {
            inFolder(checkStartup(sample, _))
            // The default values again, for the tests after
            loadEmpty()
        }

    private def checkStartup(sample: String, dir: Path): Unit = {
        SettingsSamples.copyOld(sample, dir)
        val machine = Context.ForTests.machine
        for (name <- (DEFAULT +: OldSettings.profileNames()).distinct) {
            assert(Context.readSettings(Some(name)), name)
            Context.applySettings()
            assertEquals(Context.getSelectedProperties, name)
            val profile = Settings.getProfile(Settings.getDocument, name)
            for (item <- Settings.items)
                assertEquals(Context.ForTests.currentSetting(item), Settings.valueOf(machine, profile, item),
                             s"$name: ${item.name}")
            Settings.getCustomTable(profile) match {
                case Settings.CustomTable.Table(t, m) =>
                    Context.ForTests.setBoolean(DataID.customAccelTable, true)
                    assertEquals(Context.getAccelThreshold.toVector, t.toVector)
                    assertEquals(Context.getAccelMultiplier.toVector, m.toVector)
                    loadProfile(name)
                case _ => assert(Context.ForTests.isCustomTableDisabled)
            }
            assertEquals(Context.getExcludedPrograms, Settings.getEntries(machine, profile, Settings.EXCLUSIONS))
            assertEquals(Context.getHScrollPrograms, Settings.getEntries(machine, profile, Settings.HSCROLL))
            assertEquals(Context.programSettings.programs, Settings.getPrograms(machine, profile))
            // Nothing is changed by running
            Context.storeProperties
            assert(!Settings.isUnstored)
        }
        val text = Settings.toText(Settings.getDocument)
        assertLoaded(Settings.load(() => OldSettings.migrate(machine)))
        assertEquals(Settings.toText(Settings.getDocument), text)
        assertEquals(Remap.getConfig, Remap.readCommonIn(Settings.getDocument).getOrElse(Remap.defaultConfig))
    }
}
