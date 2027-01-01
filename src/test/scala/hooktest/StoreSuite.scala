package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The settings of the selected profile loaded from the settings file, and stored in it (Context, on
// Settings), as W10Wheel.NET tests it (StoreTests.fs): in the folder of the tests (Harness.USER_DIR), not
// the user's. The file itself: SettingsFileSuite.

import java.nio.file.{ Files, Path, Paths }
import javax.swing.SwingUtilities

import scala.collection.mutable.ListBuffer

import com.google.gson.JsonParser

import Harness._
import SettingsFiles._

class StoreSuite extends munit.FunSuite {
    private def start(): Unit = {
        reset(DataID.RightDrag, DataID.None)
        loadEmpty()
    }

    override def afterEach(context: AfterEach): Unit = start()

    private def status: Option[String] = Context.ForTests.storeStatus
    private def reason: Option[String] = Context.ForTests.unstoredReason
    private def reload(): Boolean = Context.ForTests.reloadProperties()
    private def store(): Unit = Context.storeProperties
    private def fileText: String = Files.readString(settingsPath)

    private val NOT_SAVED = Some("The changes could not be saved to the settings file")
    private val NOT_READ = Some("The settings file could not be read: changes are not saved")

    private def load(lines: String*): Unit = {
        writeProfile(DEFAULT, lines*)
        assert(reload())
    }

    private def setTimeout(ms: Int): Unit = Context.ForTests.setNumber(DataID.pollTimeout, ms)
    private def setExcludedPrograms(entries: String*): Unit = Context.ForTests.setExcludedPrograms(entries)
    private def setHScrollPrograms(entries: String*): Unit = Context.ForTests.setHScrollPrograms(entries)

    // The errors shown, and the boxes, all answered by their action
    private def withShown(test: (ListBuffer[String], ListBuffer[String]) => Unit): Unit = {
        val errors = ListBuffer.empty[String]
        val boxes = ListBuffer.empty[String]
        val (showError, showPane) = (Dialog.showErrorMessage, Dialog.showPane)
        Dialog.showErrorMessage = (msg, _) => errors += msg
        Dialog.showPane = (_, pane, _) => {
            boxes += pane.getMessage.toString
            pane.setValue(pane.getOptions.head)
        }
        try test(errors, boxes)
        finally {
            Dialog.showErrorMessage = showError
            Dialog.showPane = showPane
        }
    }

    // As once the message loop runs
    private def showStartupErrors(): Unit = {
        HookThread.ForTests.dropPosted()
        Context.showStartupErrors()
        HookThread.ForTests.runPosted()
        SwingUtilities.invokeAndWait(() => ())
    }

    test("after a Reload that fails the settings stay, and nothing is stored until one succeeds") {
        start()
        setTimeout(300)
        store()
        assertEquals(status, None)
        val before = fileText
        locked(settingsPath)(assert(!reload()))
        assertEquals(status, NOT_READ)
        assertEquals(Context.getPollTimeout, 300)

        // Changed: in use only
        setTimeout(350)
        setExcludedPrograms(EXCLUDED_PROGRAM)
        store()
        assertEquals(fileText, before)
        assertEquals(Context.getPollTimeout, 350)
        assert(reason.get.contains(settingsPath.toString), reason)

        // Read again: the changes are lost, the next ones are stored
        assert(reload())
        assertEquals(status, None)
        assertEquals(reason, None)
        assertEquals(Context.getPollTimeout, 300)
        assertEquals(Context.getExcludedPrograms, Vector.empty)
        setTimeout(360)
        store()
        assertEquals(storedSettings(DEFAULT), List("pollTimeout=360"))
    }

    test("the settings not read at startup are the default values, their changes not stored") {
        start()
        load("pollTimeout=300", "firstTrigger=MiddleTrigger")
        writeList(DEFAULT, Settings.EXCLUSIONS, EXCLUDED_PROGRAM)
        val before = fileText
        // As at a start: nothing read yet
        Context.ForTests.forgetLoaded()
        locked(settingsPath)(loadProfile(DEFAULT))
        assertEquals(status, NOT_READ)
        assertEquals(Context.getPollTimeout, 200)
        assert(Context.isTrigger(RightDragTrigger))
        assertEquals(Context.getExcludedPrograms, Vector.empty)
        assertEquals(Context.getHScrollPrograms.length, 1)
        assertEquals(reason, None)
        setTimeout(400)
        Context.storeNoAdminCheck()
        store()
        assert(reason.isDefined)
        assertEquals(fileText, before)
        assert(reload())
        assertEquals(Context.getPollTimeout, 300)
        assertEquals(Context.getExcludedPrograms, Vector(EXCLUDED_PROGRAM))
    }

    test("a file of a newer version is told as such, and left as it is") {
        start()
        val newer = """{ "version": 2, "profiles": { "Default": { "settings": { "pollTimeout": 300 } } } }"""
        Files.writeString(settingsPath, newer)
        Context.ForTests.forgetLoaded()
        loadProfile(DEFAULT)
        assertEquals(status, Some("The settings file is of a newer version: changes are not saved"))
        assertEquals(Context.getPollTimeout, 200)
        setTimeout(400)
        store()
        assertEquals(fileText, newer)
        withShown { (errors, _) =>
            showStartupErrors()
            assertEquals(errors.length, 1)
            assert(errors.head.startsWith(Context.convLang("The settings file is of a newer version")), errors)
            assert(errors.head.contains(settingsPath.toString), errors)
        }
    }

    test("a file that is not valid is told at startup and by the Reload button, with its path and why") {
        start()
        Files.writeString(settingsPath, "{ broken")
        Context.ForTests.forgetLoaded()
        loadProfile(DEFAULT)
        withShown { (errors, _) =>
            showStartupErrors()
            assertEquals(errors.length, 1)
            assert(errors.head.startsWith(Context.convLang("The settings file could not be read")), errors)
            assert(errors.head.contains(settingsPath.toString), errors)
            // Longer than these two: why
            assert(errors.head.split("\n").length >= 4, errors)

            // Not by --sendReloadProp: the dialogs tell it
            Context.reloadProperties()
            assertEquals(errors.length, 1)
            // The change waiting is to be stored again before the error is shown
            var shownBefore = List.empty[Int]
            Context.ForTests.reloadFromDialog(() => shownBefore :+= errors.length)
            assertEquals(shownBefore, List(1))
            assertEquals(errors.toList, List(errors.head, errors.head))
        }
    }

    test("the error of the settings at startup is not shown once Exit is asked") {
        start()
        Files.writeString(settingsPath, "{ broken")
        Context.ForTests.forgetLoaded()
        loadProfile(DEFAULT)
        withShown { (errors, _) =>
            // Asked after the error was passed to the Swing thread, before it is shown there
            try {
                SwingUtilities.invokeAndWait { () =>
                    HookThread.ForTests.dropPosted()
                    Context.showStartupErrors()
                    HookThread.ForTests.runPosted()
                    Context.ForTests.setExitRequested(true)
                }
                SwingUtilities.invokeAndWait(() => ())
                assertEquals(errors.toList, Nil)
                assert(!Context.isSwitchHeld)
            }
            finally Context.ForTests.setExitRequested(false)
        }
    }

    test("the profile of the argument is that of the file, else Default") {
        start()
        for (name <- Seq("Game", "\u00dcn\u00ef")) writeProfile(name, "pollTimeout=400")
        editSettings(_.getAsJsonObject("profiles")
            .add("default", JsonParser.parseString("""{ "settings": { "pollTimeout": 450 } }""")))
        def selected(name: Option[String]): (Boolean, String) = {
            val found = Context.readSettings(name)
            (found, Context.getSelectedProperties)
        }
        assertEquals(selected(None), (true, DEFAULT))
        for ((name, expected) <- Seq("Game" -> (true, "Game"), "gAME" -> (true, "Game"),
                                     "\u00fcn\u00cf" -> (true, "\u00dcn\u00ef"),
                                     "DEFAULT" -> (true, DEFAULT), "default" -> (true, DEFAULT),
                                     "Missing" -> (false, DEFAULT), "" -> (false, DEFAULT), "a|b" -> (false, DEFAULT)))
            assertEquals(selected(Some(name)), expected, name)
        // Not read: there is no telling, but for the names that no profile can have
        Context.ForTests.forgetLoaded()
        locked(settingsPath) {
            for ((name, expected) <- Seq("Game" -> (true, "Game"), "gAME" -> (true, "gAME"), "default" -> (true, DEFAULT),
                                         "a|b" -> (false, DEFAULT), " " -> (false, DEFAULT), "Missing" -> (true, "Missing")))
                assertEquals(selected(Some(name)), expected, name)
            Context.applySettings()
            // Neither switched nor listed
            assertEquals(Context.findProperties("Game"), None)
            Context.switchPropertiesTo("Game")
            assertEquals(Context.getSelectedProperties, "Missing")
        }
        // Once it is read
        assert(reload())
        assertEquals(Context.getSelectedProperties, DEFAULT)
        assertEquals(Context.findProperties("game"), Some("Game"))
    }

    test("the language of the errors before the lock is read without writing anything") {
        start()
        def shown: String = Context.convLang("Error")
        val JA = "\u30a8\u30e9\u30fc"
        Files.writeString(OldSettings.propertiesPath(DEFAULT), "uiLanguage=en")
        Files.writeString(OldSettings.propertiesPath("Game"), "uiLanguage=ja")
        for ((profile, expected) <- Seq(None -> "Error", Some("game") -> JA, Some("Missing") -> "Error")) {
            Context.peekLanguage(profile)
            assertEquals(shown, expected, profile)
        }
        assert(!Files.exists(settingsPath))
        // Then migrated
        assert(Context.readSettings(Some("Game")))
        assertEquals(shown, JA)
        assertEquals(storedProfiles, List(DEFAULT, "Game"))
        Context.applySettings()
        assertEquals(Context.getUILanguage, DataID.Japanese)
    }

    test("do not ask again is stored at once in the profile selected") {
        start()
        writeProfile("Game", "pollTimeout=400")
        assert(Context.readSettings(Some("Game")))
        assert(Context.isAdminCheckStored)
        Context.storeNoAdminCheck()
        assertEquals(storedSettings("Game"), List("pollTimeout=400", "adminCheck=false"))
        assert(!Context.isAdminCheckStored)
        Context.applySettings()
        store()
        assertEquals(storedProfiles, List("Game"))
        // Without a file
        start()
        Context.storeNoAdminCheck()
        assertEquals(storedSettings(DEFAULT), List("adminCheck=false"))
    }

    test("what cannot be stored is told, in use, and stored with the next change") {
        start()
        setTimeout(300)
        store()
        setSettingsReadOnly(true)
        try {
            setTimeout(350)
            setExcludedPrograms(EXCLUDED_PROGRAM)
            setHScrollPrograms()
            store()
            assertEquals(status, NOT_SAVED)
            assert(reason.get.contains(settingsPath.toString), reason)
            assertEquals(storedSettings(DEFAULT), List("pollTimeout=300"))
            // Undone: nothing is left
            Context.ForTests.resetToDefaults()
            setTimeout(300)
            store()
            assertEquals(status, None)
            assertEquals(reason, None)
            setTimeout(350)
            setExcludedPrograms(EXCLUDED_PROGRAM)
            store()
        }
        finally setSettingsReadOnly(false)
        setHScrollPrograms()
        store()
        assertEquals(status, None)
        assertEquals(storedSettings(DEFAULT), List("pollTimeout=350"))
        assertEquals(storedList(DEFAULT, Settings.EXCLUSIONS), List(EXCLUDED_PROGRAM))
        assert(isListStored(DEFAULT, Settings.HSCROLL))
        assertEquals(storedList(DEFAULT, Settings.HSCROLL), Nil)
    }

    test("only the settings changed are written, what is not valid or not known stays") {
        start()
        val lines = List("future=1", "firstTrigger=RightDrag", "pollTimeout=9999", "cursorChange=yes", "targetVKCode=null")
        writeProfile(DEFAULT, lines*)
        writeList(DEFAULT, Settings.EXCLUSIONS, EXCLUDED_PROGRAM)
        editSettings(root => Settings.getProfile(root, DEFAULT).get.getAsJsonArray(Settings.EXCLUSIONS).add(5))
        assert(reload())
        val text = fileText
        store()
        assertEquals(fileText, text)
        Context.ForTests.setNumber(DataID.scrollLocktime, 250)
        setExcludedPrograms(EXCLUDED_PROGRAM, """C:\Games\other.exe""")
        store()
        assertEquals(storedSettings(DEFAULT), lines :+ "scrollLocktime=250")
        val profile = Settings.getProfile(JsonParser.parseString(fileText).getAsJsonObject, DEFAULT).get
        assertEquals(profile.getAsJsonArray(Settings.EXCLUSIONS).size, 3)
        // Changed, and back to the value it had been read as
        setTimeout(210)
        store()
        setTimeout(200)
        store()
        assert(storedSettings(DEFAULT).contains("pollTimeout=200"))
    }

    test("the keyboard hook that cannot be installed stays on in the file") {
        start()
        val ON = Seq("uiLanguage=en", "targetVKCode=VK_PAUSE", "keyboardHook=true")
        def stored: List[String] = storedSettings(DEFAULT).filter(_.startsWith(DataID.keyboardHook + "="))
        withShown { (errors, _) =>
            keyboardHookFails = true
            load(ON*)
            assert(!Context.isKeyboardHook)
            setTimeout(300)
            store()
            assertEquals(stored, List("keyboardHook=true"))
            // Copied so by an Add
            Context.ForTests.addProperties("Test")
            assert(storedSettings("Test").contains("keyboardHook=true"))
            SwingUtilities.invokeAndWait(() => ())
            Context.switchPropertiesTo(DEFAULT)
            SwingUtilities.invokeAndWait(() => ())
            assertEquals(Context.getSelectedProperties, DEFAULT)

            // Turned on by the user, then off
            keyboardHookFails = false
            Context.ForTests.setBoolean(DataID.keyboardHook, true)
            store()
            assertEquals(stored, List("keyboardHook=true"))
            Context.ForTests.setBoolean(DataID.keyboardHook, false)
            store()
            assertEquals(stored, List("keyboardHook=false"))
            // Tried again by a load
            load(ON*)
            assert(Context.isKeyboardHook)
            // One for each load that failed: the Reload, the Add and the switch
            assertEquals(errors.length, 3)
        }
    }

    test("dragThreshold is loaded in 0 - 500, else it is its default 3") {
        start()
        assertEquals(Context.ForTests.defaultSetting(DataID.dragThreshold), Settings.Value.Num(3))
        def loaded(line: String): Int = {
            load(line)
            Context.getDragThreshold
        }
        // 0 stored (the default before 3) is kept
        for ((line, expected) <- Seq("dragThreshold=500" -> 500, "dragThreshold=0" -> 0, "dragThreshold=501" -> 3,
                                     "dragThreshold=7" -> 7, "dragThreshold=-1" -> 3, "dragThreshold=7" -> 7,
                                     "dragThreshold=x" -> 3, "dragThreshold=7" -> 7,
                                     // Missing (the properties of 2.16.0 and before)
                                     "cursorChange=true" -> 3))
            assertEquals(loaded(line), expected, line)
    }

    test("the modifier keys of the drag triggers and reinstallHooks are loaded, else their defaults") {
        start()
        val modifiers = List(
            DataID.ignoreDragWithShift -> (() => Context.isIgnoreDragWithShift),
            DataID.ignoreDragWithCtrl -> (() => Context.isIgnoreDragWithCtrl),
            DataID.ignoreDragWithAlt -> (() => Context.isIgnoreDragWithAlt),
            DataID.ignoreDragWithWin -> (() => Context.isIgnoreDragWithWin))
        for ((id, _) <- modifiers)
            assertEquals(Context.ForTests.defaultSetting(id), Settings.Value.Bool(false))
        assertEquals(Context.ForTests.defaultSetting(DataID.reinstallHooks), Settings.Value.Bool(true))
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

    test("the new double triggers are read by both names, stored by the long one when changed") {
        start()
        load("pollTimeout=250")
        Context.ForTests.setTrigger(DataID.LX1)
        store()
        assertEquals(storedSettings(DEFAULT), List("pollTimeout=250", "firstTrigger=LX1Trigger"))
        assert(reload())
        assert(Context.isTrigger(LX1Trigger))
        for ((name, t) <- List(DataID.LX1 -> LX1Trigger, DataID.LX2 -> LX2Trigger,
                               DataID.RX1 -> RX1Trigger, DataID.RX2 -> RX2Trigger)) {
            load(s"firstTrigger=$name")
            assert(Context.isTrigger(t), name)
            load(s"firstTrigger=${name}Trigger")
            assert(Context.isTrigger(t), name)
        }
    }

    test("a Reload that excludes the program under a waiting LR trigger ends its wait") {
        // The LR trigger waits over a program, then a Reload excludes it (e.g. --sendReloadProp
        // with the trigger held): the wait ends as by a move, its down resent (the trigger pressed
        // there passes), and the other button pressed there does not start scroll mode
        import Harness.Button.{ Left, Right }
        import Harness.Decision.{ Pass, Suppress }
        start()
        Context.ForTests.setTrigger(DataID.LR)
        store()
        addExcludedPoint(100, 100)
        assertEquals(down(Left, 100, 100, 1000), Suppress)
        writeList(DEFAULT, Settings.EXCLUSIONS, EXCLUDED_PROGRAM)
        assert(reload())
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

    test("a Reload applies the devices and the profile in one step: no press is handled with a part of them") {
        // A device used for scrolling from now on, and no LR trigger any more: a left press in between
        // would wait for the LR trigger, and be lost with it
        import DeviceFiles._
        import Harness.Button.Left
        import Harness.Decision.Pass
        start()
        connect(BALL, BALL_ID)
        writeProfile(DEFAULT, "firstTrigger=LRTrigger")
        writeDevices(section(BALL_ID), "scroll=false")
        assert(reload())
        writeProfile(DEFAULT, "firstTrigger=RightDragTrigger")
        writeDevices()
        var pressed = List.empty[Harness.Decision]
        HookThread.ForTests.afterCall = () =>
            if (pressed.isEmpty) pressed = List(downBy(BALL, Left, 100, 100, 1000))
        try assert(reload())
        finally HookThread.ForTests.afterCall = () => ()
        assertEquals(pressed, List(Pass))
        assertEquals(upBy(BALL, Left, 100, 100, 1100), Pass)
        assert(noneSent(50))
    }

    test("the spaces around a program are dropped as W10Wheel.NET does, one of only spaces is ignored") {
        start()
        val spaces = List(" ", "\t", "\u00a0", "\u3000", "\u0085", "\u2007")
        for (s <- spaces) {
            assertEquals(Apps.normalizeEntry(s), "")
            assertEquals(Apps.normalizeEntry(s + "\"" + s + EXCLUDED_PROGRAM + s + "\"" + s), EXCLUDED_PROGRAM)
            assertEquals(Apps.normalizeEntry(s"aumid:$s$UWP_APP$s"), Apps.entryOfApp(UWP_APP))
            assertEquals(Apps.appIdOfEntry(s"aumid:$s"), None)
        }
        // Not a space there
        assertEquals(Apps.normalizeEntry("\u001f"), "\u001f")
        writeProfile(DEFAULT)
        editSettings { root =>
            val p = Settings.getProfile(root, DEFAULT).get
            p.add("programs", JsonParser.parseString("""[{ "program": "\u00a0", "verticalScrollSpeed": 5 }]"""))
            p.add("exclusions", JsonParser.parseString("""["\u00a0"]"""))
        }
        assert(reload())
        assertEquals(Context.programSettings.programs, Vector.empty)
        assertEquals(Context.getExcludedPrograms, Vector.empty)
        // Ignored, but kept
        setExcludedPrograms(EXCLUDED_PROGRAM)
        store()
        val list = JsonParser.parseString(fileText).getAsJsonObject.getAsJsonObject("profiles")
            .getAsJsonObject(DEFAULT).getAsJsonArray("exclusions")
        assertEquals(list.size, 2)
        assertEquals(list.get(0).getAsString, "\u00a0")
    }

    test("H-Scroll Compatibility has Explorer by default, keeps an empty list, and Reset sets it back") {
        val explorer = Vector(Paths.get(System.getenv("SystemRoot"), "explorer.exe").toString.toLowerCase)
        def programs: Vector[String] = Context.getHScrollPrograms.map(_.toLowerCase)
        start()
        assertEquals(programs, explorer)
        store()
        assert(!Files.exists(settingsPath))

        // Explorer removed: an empty list
        setHScrollPrograms()
        store()
        assert(isListStored(DEFAULT, Settings.HSCROLL))
        assert(reload())
        assertEquals(programs, Vector.empty)

        // Reset to defaults: Explorer again, the list removed; the excluded programs none
        setExcludedPrograms(EXCLUDED_PROGRAM)
        Context.ForTests.resetToDefaults()
        assertEquals(programs, explorer)
        assertEquals(Context.getExcludedPrograms, Vector.empty)
        assert(!isListStored(DEFAULT, Settings.HSCROLL))
        assert(!isListStored(DEFAULT, Settings.EXCLUSIONS))
        assertEquals(status, None)
    }

    test("a list is that of the defaults only if Windows takes the paths as the same") {
        start()
        val machine = Settings.Machine("en", """C:\Windows""")
        def isStoredFor(entry: String): Boolean = {
            val root = Settings.newDocument()
            Settings.setEntries(machine, root, DEFAULT, Settings.HSCROLL, Seq(entry))
            Settings.getProfile(root, DEFAULT).exists(_.has(Settings.HSCROLL))
        }
        assert(!isStoredFor("""c:\WINDOWS\Explorer.EXE"""))
        // Another folder, the dotless i (U+0131): "I" in upper case for Java, not for Windows
        for (entry <- Seq("C:\\W\u0131ndows\\explorer.exe", """C:\Other\explorer.exe"""))
            assert(isStoredFor(entry), entry)
    }

    test("a custom table set is stored, and read back as the same") {
        start()
        val multipliers = List(1.0, 2.5, 9.222222222222221)
        Context.ForTests.setCustomTable(Seq(1, 5, 10), multipliers)
        Context.ForTests.setBoolean(DataID.customAccelTable, true)
        store()
        assertEquals(storedSettings(DEFAULT).map(_.replace("1.0,", "1,")),
                     List("customAccelThreshold=[1,5,10]", "customAccelMultiplier=[1,2.5,9.222222222222221]",
                          "customAccelTable=true"))
        assert(reload())
        assertEquals(Context.getAccelThreshold.toList, List(1, 5, 10))
        assertEquals(Context.getAccelMultiplier.toList, multipliers)

        // Not valid: not used, and left as it is until another is set
        load("customAccelThreshold=[10,5,1]", "customAccelMultiplier=[1.0,2.5,4.0]", "customAccelTable=true")
        assertNotEquals(Context.getAccelThreshold.length, 3)
        setTimeout(300)
        store()
        assert(storedSettings(DEFAULT).contains("customAccelThreshold=[10,5,1]"))
        assert(storedSettings(DEFAULT).contains("customAccelMultiplier=[1.0,2.5,4.0]"))
        Context.ForTests.setCustomTable(Seq(0, 20), Seq(0.5, 3.25))
        assertEquals(Context.getAccelThreshold.toList, List(0, 20))
        store()
        assert(storedSettings(DEFAULT).contains("customAccelThreshold=[0,20]"))
        assert(storedSettings(DEFAULT).contains("customAccelMultiplier=[0.5,3.25]"))
        // That of the profile before is not kept
        load("customAccelTable=true")
        assertEquals(Context.getAccelThreshold.length, 12)
    }

    test("Reset to defaults removes the settings, but the language, the custom table and what is not known") {
        start()
        load("future=1", "uiLanguage=ja", "customAccelThreshold=[1,3]", "customAccelMultiplier=[1.0,2.0]",
             "customAccelTable=true", "pollTimeout=9999", "cursorChange=false", "firstTrigger=MiddleTrigger")
        Context.ForTests.setCustomTable(Seq(2, 4), Seq(1.5, 2.5))
        Context.ForTests.setUILanguage(DataID.English)
        Context.ForTests.resetToDefaults()
        assertEquals(storedSettings(DEFAULT),
                     List("future=1", "uiLanguage=en", "customAccelThreshold=[2,4]", "customAccelMultiplier=[1.5,2.5]"))
        for (item <- Settings.items if item.name != DataID.uiLanguage)
            assertEquals(Context.ForTests.currentSetting(item), Context.ForTests.defaultSetting(item.name), item.name)
        assertEquals(Context.getUILanguage, DataID.English)
        assertEquals(status, None)
    }

    test("the defaults are those of a start, not the settings of a test") {
        import Settings.Value
        start()
        assertEquals(Context.ForTests.defaultSetting(DataID.firstTrigger), Value.Text("RightDragTrigger"))
        assertEquals(Context.ForTests.defaultSetting(DataID.targetVKCode), Value.Text(DataID.VK_NONCONVERT))
        assertEquals(Context.ForTests.defaultSetting(DataID.pollTimeout), Value.Num(200))
    }

    // The profiles

    test("Add copies the profile selected with what is not known, Default without a file too") {
        start()
        withShown { (errors, boxes) =>
            Context.ForTests.addProperties("Empty")
            assertEquals(Context.getSelectedProperties, "Empty")
            // Default is not written
            assertEquals(storedProfiles, List("Empty"))
            assertEquals(storedSettings("Empty"), Nil)
            writeProfile("Game", "future=1", "pollTimeout=9999")
            assert(reload())
            Context.switchPropertiesTo("Game")
            // Changed, not stored yet
            Context.ForTests.setNumber(DataID.scrollLocktime, 250)
            Context.ForTests.addProperties("Copy")
            val expected = List("future=1", "pollTimeout=9999", "scrollLocktime=250")
            assertEquals(storedSettings("Copy"), expected)
            assertEquals(storedSettings("Game"), expected)
            assertEquals((errors ++ boxes).toList, Nil)
        }
    }

    test("a name that is there, or that cannot be one, is not added") {
        start()
        withShown { (errors, _) =>
            Context.ForTests.addProperties("Game")
            Context.ForTests.addProperties("x" * 255)
            assertEquals(errors.toList, Nil)
            for (name <- Seq("Game", "gAME", "default", "--x", " x", "a/b", "y" * 256)) {
                Context.ForTests.addProperties(name)
                assertEquals(errors.length, 1, name)
                assert(errors.head.contains(name), errors)
                errors.clear()
            }
        }
        assertEquals(storedProfiles, List("Game", "x" * 255))
    }

    test("Add and Delete change nothing if they cannot be stored") {
        start()
        writeProfile("Game", "pollTimeout=400")
        loadProfile("Game")
        val before = fileText
        def unchanged(): Unit = {
            assertEquals(Context.getSelectedProperties, "Game")
            assertEquals(Context.getPollTimeout, 400)
            assertEquals(fileText, before)
            assertEquals(Context.findProperties("Game"), Some("Game"))
            assertEquals(Context.findProperties("Test"), None)
        }
        withShown { (_, boxes) =>
            setSettingsReadOnly(true)
            try {
                Context.ForTests.addProperties("Test")
                assertEquals(boxes.length, 1)
                unchanged()
                boxes.clear()
                Context.ForTests.deleteProperties()
                // The confirmation, then the error
                assertEquals(boxes.length, 2)
                unchanged()
            }
            finally setSettingsReadOnly(false)
            assertEquals(status, None)
            Context.ForTests.deleteProperties()
        }
        assertEquals(Context.getSelectedProperties, DEFAULT)
        assertEquals(storedProfiles, Nil)
    }

    // The files of an older version (OldSettings)

    test("an old file of the name Default is not a profile, whatever its case") {
        start()
        for (name <- Seq("default", "Defaults")) Files.writeString(OldSettings.propertiesPath(name), "")
        assertEquals(OldSettings.profileNames(), Vector("Defaults"))
    }

    test("the profiles of the old files are in the order of their names without case, not those of another file") {
        start()
        val names = Seq("_x", "Delta", "apple", "Banana", "a", "a b", "x.y")
        val others = Seq(".W10Wheel.--a.properties", "W10Wheel.b.properties", ".W10Wheel.c.properties.bak",
                         ".W10Wheel.d.programs")
        val files: Seq[Path] = names.map(OldSettings.propertiesPath) ++ others.map(Paths.get(Settings.USER_DIR, _))
        files.foreach(Files.writeString(_, ""))
        assertEquals(OldSettings.profileNames(), Vector("a", "a b", "apple", "Banana", "Delta", "x.y", "_x"))
    }

    test("the names of the profiles are listed without case, as Windows compares them") {
        assertEquals(Settings.sortNames(Seq("cherry", "Banana", "apple", "a_b", "aZ", "a", "A")),
                     Vector("A", "a", "apple", "aZ", "a_b", "Banana", "cherry"))
        // U+00E9 (e acute) sorts as its upper case, U+0131 (dotless i) as itself
        assertEquals(Settings.sortNames(Seq("\u00e9b", "\u00c9a", "\u0131", "j")),
                     Vector("j", "\u00c9a", "\u00e9b", "\u0131"))
        // The small mu is the Greek capital mu for Windows, not the micro sign as for Java
        // (equalsIgnoreCase)
        val names = Seq("\u00b5", "\u039c")
        assertEquals(Settings.findProfileIn(names, "\u03bc"), Some("\u039c"))
        for (name <- names) assertEquals(Settings.findProfileIn(names, name), Some(name))
    }

    test("the lines of old properties are read as before") {
        assertEquals(OldSettings.parseProperties(Seq("a=1", " b = 1, 2 # memo", "c=x=y", "#d=1", "e=", "=1", "f g=1", "h", "",
                                                     "poll\u00adTimeout=300", "a=2")),
                     Map("a" -> "2", "b" -> "1, 2", "c" -> "x=y", "poll\u00adTimeout" -> "300"))
    }
}
