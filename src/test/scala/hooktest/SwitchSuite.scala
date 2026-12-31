package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The properties switched while W10Wheel runs (the settings dialog, the tray menu, --sendLoadProp),
// and the errors of a load, as W10Wheel.NET tests them (SwitchTests.fs). In the folder of the tests
// (Harness.USER_DIR), with the errors and the questions not shown, and the Swing thread as the hook
// thread too. No command is sent: it would reach the W10Wheel running.

import java.awt.{ Component, Container, Dimension }
import java.io.File
import java.nio.file.{ Files, Path }
import javax.swing._

import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters._

import com.formdev.flatlaf.FlatLightLaf
import com.sun.jna.Native
import com.sun.jna.platform.win32.{ Kernel32, User32, WinBase, WinNT }
import com.sun.jna.platform.win32.WinDef.{ HWND, LPARAM, WPARAM }

import Harness._

private trait EnableWindowTrait extends com.sun.jna.win32.StdCallLibrary {
    def EnableWindow(hWnd: HWND, enable: Boolean): Boolean
}

class SwitchSuite extends munit.FunSuite {
    // Not Properties.DEFAULT_DEF: Properties would be initialized before Context (Harness.initialized)
    private val DEFAULT = "Default"
    private val GAME = "Game"
    private val TEST = "Test"
    private val EN = "uiLanguage=en"

    private var lafBefore: LookAndFeel = null

    override def beforeAll(): Unit = {
        lafBefore = UIManager.getLookAndFeel
        SwingUtilities.invokeAndWait(() => FlatLightLaf.setup())
    }

    override def afterAll(): Unit =
        SwingUtilities.invokeAndWait(() => UIManager.setLookAndFeel(lafBefore))

    private def onEdt[A](f: => A): A = {
        var res: Option[scala.util.Try[A]] = None
        SwingUtilities.invokeAndWait(() => res = Some(scala.util.Try(f)))
        res.get.get
    }

    // What has been left for later on the Swing thread, and what that leaves
    private def flush(): Unit = for (_ <- 1 to 4) onEdt(())

    // The changes waiting to be stored too (300 ms)
    private def settle(): Unit = {
        Thread.sleep(450)
        flush()
    }

    private def fileOf(name: String): Path = Properties.getPath(name)
    private def write(name: String, lines: String*): Unit = Files.write(fileOf(name), lines.asJava)
    private def read(name: String): String = Files.readString(fileOf(name))
    private def linesOf(name: String): Seq[String] = Files.readAllLines(fileOf(name)).asScala.toSeq

    private def deleteFiles(): Unit =
        Option(new File(Properties.USER_DIR).listFiles()).getOrElse(Array.empty[File]).foreach { f =>
            f.setWritable(true)
            f.delete()
        }

    // The errors and the questions shown (what they start with), and what is done while they are
    private val errors = ListBuffer.empty[String]
    private val dialogs = ListBuffer.empty[String]
    private var whileErrorShown: () => Unit = () => ()
    private var whileDialogShown: () => Unit = () => ()
    // The answer of the questions: their action, else canceled
    private var answer = true

    private def take(shown: ListBuffer[String]): List[String] = {
        val res = shown.toList
        shown.clear()
        res
    }

    private val NOT_SAVED = "The changes could not be saved"
    private val NOT_READ = "The properties file could not be read"
    private val HOOK_ERROR = "Failed keyboard hook install"
    private val KEYBOARD_ON = Seq(EN, "keyboardHook=true", "targetVKCode=VK_PAUSE", "pollTimeout=400")

    // The properties files (name, lines), those of the first selected and loaded; none left after test
    private def withFiles(files: (String, Seq[String])*)(test: => Unit): Unit = {
        reset(DataID.RightDrag, DataID.None)
        val language = Context.getUILanguage
        val (showError, showPane) = (Dialog.showErrorMessage, Dialog.showPane)
        def load(name: String): Unit = {
            Context.setSelectedProperties(name)
            Context.loadProperties
        }
        deleteFiles()
        take(errors)
        take(dialogs)
        whileErrorShown = () => ()
        whileDialogShown = () => ()
        answer = true
        HookThread.ForTests.dropPosted()
        Dialog.showErrorMessage = (msg, _) => {
            errors += msg
            whileErrorShown()
        }
        Dialog.showPane = (_, pane, _) => {
            dialogs += Seq(NOT_SAVED, NOT_READ).find(pane.getMessage.toString.contains).getOrElse(pane.getMessage.toString)
            whileDialogShown()
            pane.setValue(if (answer) pane.getOptions.head else pane.getOptions.last)
        }
        try {
            files.foreach { case (name, lines) => write(name, lines*) }
            load(files.head._1)
            HookThread.ForTests.asSwing(test)
            flush()
            assert(!Context.isSwitchHeld)
        }
        finally {
            Dialog.showErrorMessage = showError
            Dialog.showPane = showPane
            deleteFiles()
            write(DEFAULT, s"uiLanguage=$language")
            load(DEFAULT)
            deleteFiles()
            reset(DataID.RightDrag, DataID.None)
        }
    }

    private def all(c: Component): Seq[Component] = c match {
        case parent: Container => c +: parent.getComponents.toSeq.flatMap(all)
        case _ => Seq(c)
    }

    // The settings dialog of W10Wheel, laid out, not shown
    private def withDialog(test: SettingsDialog => Unit): Unit = {
        val d = onEdt {
            val d = Context.ForTests.newSettingsDialog()
            d.frame.addNotify()
            d.frame.setSize(new Dimension(940, 700))
            d.retext()
            d.frame.validate()
            d
        }
        try Context.ForTests.withSettingsDialog(d) {
            test(d)
            flush()
        }
        finally onEdt {
            try d.close() finally d.frame.dispose()
        }
    }

    private def spinners(d: SettingsDialog): Seq[JSpinner] =
        all(d.frame.getContentPane).collect { case s: JSpinner => s }
    // The box of pollTimeout: the only one from 50
    private def timeoutBox(d: SettingsDialog): JSpinner =
        spinners(d).find(_.getModel.asInstanceOf[SpinnerNumberModel].getMinimum == Integer.valueOf(50)).get
    private def languageBox(d: SettingsDialog): JComboBox[?] =
        all(d.frame.getContentPane).collectFirst {
            case b: JComboBox[?] if b.getItemCount == 2 && b.getItemAt(0) == "English" => b
        }.get
    private def swapBox(d: SettingsDialog): JCheckBox =
        all(d.frame.getContentPane).collectFirst {
            case b: JCheckBox if b.getAccessibleContext.getAccessibleName == Context.convLang("Swap Scroll (V.H)") => b
        }.get
    private def typeIn(s: JSpinner, text: String): Unit =
        s.getEditor.asInstanceOf[JSpinner.DefaultEditor].getTextField.setText(text)
    private def numberOf(s: JSpinner): Int = s.getValue.asInstanceOf[Number].intValue
    // A message box takes the focus from the dialog: the number being typed is set
    private def loseFocus(d: SettingsDialog): Unit = spinners(d).foreach(_.commitEdit())

    // A file opened by another program that shares nothing: neither read nor written
    private def locked[T](path: Path)(f: => T): T = {
        val k32 = Kernel32.INSTANCE
        val h = k32.CreateFile(path.toString, WinNT.GENERIC_READ, 0, null, WinNT.OPEN_EXISTING,
                               WinNT.FILE_ATTRIBUTE_NORMAL, null)
        assert(h != WinBase.INVALID_HANDLE_VALUE, s"not opened: $path")
        try f finally k32.CloseHandle(h)
    }

    private def selected: String = Context.getSelectedProperties
    private def switchTo(name: String): Unit = onEdt(Context.switchPropertiesTo(name))

    test("the error of the keyboard hook of a reload is shown once all is applied and the dialog refreshed") {
        withFiles(DEFAULT -> Seq(EN, "keyboardHook=false", "pollTimeout=250")) {
            withDialog { d =>
                write(DEFAULT, KEYBOARD_ON*)
                keyboardHookFails = true
                var seen: Option[(Int, Int)] = None
                whileErrorShown = () => {
                    loseFocus(d)
                    seen = Some((Context.getPollTimeout, numberOf(timeoutBox(d))))
                }
                onEdt {
                    // Being typed when the file is read again: dropped, not stored in it
                    typeIn(timeoutBox(d), "123")
                    Context.reloadProperties
                    // Not in the middle of the load, nor before the dialog is refreshed
                    assertEquals(seen, None)
                    assert(Context.isSwitchHeld)
                }
                settle()
                assertEquals(seen, Some((400, 400)))
                assertEquals(errors.length, 1)
                assert(take(errors).head.startsWith(HOOK_ERROR))
                assert(!Context.isKeyboardHook)
                assertEquals(linesOf(DEFAULT), KEYBOARD_ON)
            }
        }
    }

    test("the error of the keyboard hook of a load is shown without the settings dialog, at startup once the loop runs") {
        withFiles(DEFAULT -> Seq(EN)) {
            write(DEFAULT, KEYBOARD_ON*)
            keyboardHookFails = true
            Context.reloadProperties
            flush()
            assertEquals(errors.length, 1)
            assert(take(errors).head.startsWith(HOOK_ERROR))
            assertEquals(Context.getPollTimeout, 400)

            // At startup: returned, for W10Wheel.init
            val err = Context.loadProperties
            flush()
            assertEquals(take(errors), Nil)
            assert(err.exists(_.startsWith(HOOK_ERROR)), s"$err")
            var blocked = false
            whileErrorShown = () => blocked = Context.isSwitchBlocked
            Context.showStartupLoadError(err.get)
            // Before it is shown too
            assert(Context.isSwitchBlocked)
            assertEquals(errors.toList, Nil)
            HookThread.ForTests.runPosted()
            flush()
            assertEquals(take(errors), err.toList)
            assert(blocked)
            assert(!Context.isSwitchBlocked)
        }
    }

    test("Reset to defaults removes the keyboard hook, with no error") {
        withFiles(DEFAULT -> KEYBOARD_ON) {
            assert(keyboardHooked)
            keyboardHookFails = true
            Context.ForTests.resetToDefaults()
            flush()
            assert(!keyboardHooked)
            assert(!Context.isKeyboardHook)
            assertEquals(take(errors), Nil)
        }
    }

    test("no switch until the error of the keyboard hook is closed") {
        withFiles(DEFAULT -> Seq(EN, "keyboardHook=false", "pollTimeout=250"), GAME -> KEYBOARD_ON, TEST -> Seq(EN)) {
            Files.write(Properties.getExclusionsPath(GAME), Seq(EXCLUDED_PROGRAM).asJava)
            withDialog { d =>
                keyboardHookFails = true
                var seen: Option[(String, Int, Int, Seq[String], Boolean)] = None
                whileErrorShown = () => {
                    Context.switchPropertiesTo(TEST)
                    seen = Some((selected, Context.getPollTimeout, numberOf(timeoutBox(d)), Context.getExcludedPrograms,
                                 Context.isSwitchBlocked))
                }
                onEdt {
                    Context.switchPropertiesTo(GAME)
                    // From the end of the load, the error not shown yet
                    assertEquals(seen, None)
                    assert(Context.isSwitchBlocked)
                }
                flush()
                assertEquals(seen, Some((GAME, 400, 400, Vector(EXCLUDED_PROGRAM), true)))
                assertEquals(take(errors).length, 1)

                // Closed
                whileErrorShown = () => ()
                assert(!Context.isSwitchBlocked)
                switchTo(TEST)
                assertEquals(selected, TEST)
            }
        }
    }

    test("a switch loads the settings and the lists of the properties, the changes stored in those before") {
        withFiles(DEFAULT -> Seq(EN, "pollTimeout=250"),
                  GAME -> Seq("uiLanguage=ja", "pollTimeout=400", "firstTrigger=MiddleTrigger")) {
            Files.write(Properties.getExclusionsPath(GAME), Seq(EXCLUDED_PROGRAM).asJava)
            Files.write(Properties.getListPath(Properties.HSCROLL_EXT, GAME), Seq(HSCROLL_PROGRAM, EXCLUDED_PROGRAM).asJava)
            Context.ForTests.setNumber(DataID.pollTimeout, 300)
            switchTo(GAME)
            assertEquals(selected, GAME)
            assertEquals(Context.getPollTimeout, 400)
            assertEquals(Context.getUILanguage, DataID.Japanese)
            assertEquals(Context.getExcludedPrograms, Vector(EXCLUDED_PROGRAM))
            assertEquals(Context.getHScrollPrograms, Vector(HSCROLL_PROGRAM, EXCLUDED_PROGRAM))
            assert(read(DEFAULT).contains("pollTimeout=300"))
            assert(read(GAME).contains("pollTimeout=400"))
            assertEquals(take(dialogs), Nil)
        }
    }

    test("nothing changes if the properties cannot be read, Default needs no file") {
        withFiles(GAME -> Seq(EN, "pollTimeout=400"), TEST -> Seq(EN, "pollTimeout=250")) {
            def unchanged(): Unit = {
                assertEquals(selected, GAME)
                assertEquals(Context.getPollTimeout, 400)
                assertEquals(take(dialogs), List(NOT_READ))
                assert(!Context.isSwitchBlocked)
            }
            locked(fileOf(TEST))(switchTo(TEST))
            unchanged()
            // Deleted since it was in the list
            switchTo("Gone")
            unchanged()

            // A list that cannot be read: switched, with a warning
            val exclusions = Properties.getExclusionsPath(TEST)
            Files.write(exclusions, Seq(EXCLUDED_PROGRAM).asJava)
            locked(exclusions)(switchTo(TEST))
            assertEquals(selected, TEST)
            assertEquals(Context.getExcludedPrograms, Vector.empty)
            assertEquals(Context.ForTests.storeStatus, Some("The exclusions file could not be read: changes are not saved"))
            assertEquals(take(dialogs), Nil)

            switchTo(DEFAULT)
            assertEquals(selected, DEFAULT)
            assert(!Files.exists(fileOf(DEFAULT)))
        }
    }

    test("a switch to the properties selected does not read them again") {
        withFiles(GAME -> Seq(EN, "pollTimeout=400")) {
            write(GAME, EN, "pollTimeout=250")
            switchTo(GAME)
            assertEquals(Context.getPollTimeout, 400)
        }
    }

    test("the names are looked up in the list of the files only") {
        withFiles(GAME -> Nil, "a b" -> Nil, " " -> Nil, "default" -> Nil) {
            val found = Properties.findListed
            assertEquals(found("Game"), Some(GAME))
            assertEquals(found("gAME"), Some(GAME))
            assertEquals(found("A b"), Some("a b"))
            // Never the file of that name
            for (name <- Seq("Default", "default", "DEFAULT")) assertEquals(found(name), Some("Default"), name)
            for (name <- Seq("Missing", "", " ", "  ", "\t", "Gam", "Game ", ".W10Wheel.Game.properties", "Game\u0000"))
                assertEquals(found(name), None, name)

            // The files these would be the paths of exist
            val dir = Files.createDirectory(Path.of(Properties.USER_DIR, ".W10Wheel.x"))
            try {
                Files.writeString(fileOf("""x\y"""), "")
                for (name <- Seq("""x\..\.W10Wheel.Game""", "x/../.W10Wheel.Game", """x\y""")) {
                    assert(Files.exists(fileOf(name)), name)
                    assertEquals(found(name), None, name)
                }
            }
            finally {
                Files.deleteIfExists(fileOf("""x\y"""))
                Files.delete(dir)
            }

            // The list not read: Default only
            val userDir = Properties.USER_DIR
            Properties.USER_DIR = Path.of(userDir, "missing").toString
            try {
                assertEquals(found(GAME), None)
                assertEquals(found("default"), Some("Default"))
            }
            finally Properties.USER_DIR = userDir
        }
    }

    test("the changes that cannot be stored are asked about, nothing else switches meanwhile") {
        withFiles(GAME -> Seq(EN, "pollTimeout=400"), TEST -> Seq(EN, "pollTimeout=250")) {
            fileOf(GAME).toFile.setWritable(false)
            Context.ForTests.setNumber(DataID.pollTimeout, 300)
            val blocked = ListBuffer.empty[Boolean]
            whileDialogShown = () => {
                blocked += Context.isSwitchBlocked
                Context.switchPropertiesTo(DEFAULT)
                assertEquals(selected, GAME)
            }
            answer = false
            switchTo(TEST)
            assertEquals(selected, GAME)
            assertEquals(Context.getPollTimeout, 300)
            assertEquals(take(dialogs), List(NOT_SAVED))
            assert(!Context.isSwitchBlocked)

            // While the error of the load is shown too
            answer = true
            locked(fileOf(TEST))(switchTo(TEST))
            assertEquals(selected, GAME)
            assertEquals(take(dialogs), List(NOT_SAVED, NOT_READ))
            assertEquals(blocked.toList, List(true, true, true))
            assert(!Context.isSwitchBlocked)

            // Ended by an exception
            whileDialogShown = () => throw new IllegalStateException("shown")
            intercept[IllegalStateException](switchTo(TEST))
            assert(!Context.isSwitchBlocked)

            // Exit asked during the question
            whileDialogShown = () => Context.ForTests.setExitRequested(true)
            try switchTo(TEST) finally Context.ForTests.setExitRequested(false)
            assertEquals(selected, GAME)

            whileDialogShown = () => ()
            switchTo(TEST)
            assertEquals(selected, TEST)
            assertEquals(Context.getPollTimeout, 250)
            assert(read(GAME).contains("pollTimeout=400"))
        }
    }

    test("no switch while something is being done in the settings dialog, or UAC is answered") {
        withFiles(DEFAULT -> Seq(EN), GAME -> Seq(EN)) {
            def refused(): Unit = {
                assert(Context.isSwitchBlocked)
                switchTo(GAME)
                assertEquals(selected, DEFAULT)
            }
            Context.ForTests.setRestarting(true)
            try refused() finally Context.ForTests.setRestarting(false)
            assert(!Context.isSwitchBlocked)

            withDialog { d =>
                // Only open
                assert(!Context.isSwitchBlocked)

                // Disabled by Windows, as while a dialog is open over it
                val hwnd = new HWND(Native.getWindowPointer(d.frame))
                val enable = Native.load("user32", classOf[EnableWindowTrait]).EnableWindow
                enable(hwnd, false)
                try refused() finally enable(hwnd, true)
                assert(!Context.isSwitchBlocked)

                // A mouse button held in it: the window has captured the mouse
                def button(msg: Int, held: Int): Unit =
                    User32.INSTANCE.SendMessage(hwnd, msg, new WPARAM(held), new LPARAM((5 << 16) | 5))
                button(0x0201, 1)
                try refused() finally button(0x0202, 0)
                assert(!Context.isSwitchBlocked)

                switchTo(GAME)
                assertEquals(selected, GAME)
            }
        }
    }

    test("a number being typed or not stored yet goes to the properties before the switch") {
        withFiles(GAME -> Seq(EN, "pollTimeout=400"), TEST -> Seq(EN, "pollTimeout=250")) {
            withDialog { d =>
                val box = timeoutBox(d)
                onEdt(typeIn(box, "123"))
                switchTo(TEST)
                assert(read(GAME).contains("pollTimeout=123"))
                settle()
                assertEquals(onEdt(numberOf(box)), 250)
                assertEquals(Context.getPollTimeout, 250)
                assertEquals(linesOf(TEST), Seq(EN, "pollTimeout=250"))

                // Changed, its store waiting, to Default without a file: it is not made
                onEdt {
                    box.setValue(260)
                    assert(read(TEST).contains("pollTimeout=250"))
                    Context.switchPropertiesTo(DEFAULT)
                }
                assert(read(TEST).contains("pollTimeout=260"))
                settle()
                assertEquals(selected, DEFAULT)
                assert(!Files.exists(fileOf(DEFAULT)))

                // A switch that fails: set and stored all the same
                switchTo(TEST)
                flush()
                locked(fileOf(GAME)) {
                    onEdt {
                        typeIn(box, "270")
                        Context.switchPropertiesTo(GAME)
                        loseFocus(d)
                    }
                }
                settle()
                assertEquals(take(dialogs), List(NOT_READ))
                assertEquals(selected, TEST)
                assertEquals(Context.getPollTimeout, 270)
                assertEquals(onEdt(numberOf(box)), 270)
                assert(read(TEST).contains("pollTimeout=270"))
            }
        }
    }

    test("a number being typed is dropped by a reload at once, not stored by what comes before the refresh") {
        withFiles(GAME -> Seq(EN, "pollTimeout=400"), TEST -> Seq(EN, "pollTimeout=250")) {
            withDialog { d =>
                val box = timeoutBox(d)
                // The file edited, read again (--sendReloadProp) with a number typed in the dialog
                def reload(): Unit = {
                    typeIn(box, "123")
                    write(GAME, EN, "pollTimeout=350")
                    Context.reloadProperties
                }
                def kept(): Unit = assertEquals(linesOf(GAME), Seq(EN, "pollTimeout=350"))

                // A switch run before the dialog is refreshed
                onEdt {
                    reload()
                    Context.switchPropertiesTo(TEST)
                    kept()
                }
                settle()
                kept()
                assertEquals(selected, TEST)
                assertEquals(onEdt(numberOf(box)), 250)
                assert(read(TEST).contains("pollTimeout=250"))

                // The dialog closed
                switchTo(GAME)
                flush()
                onEdt {
                    reload()
                    d.close()
                    kept()
                }
                settle()
                kept()
                assertEquals(Context.getPollTimeout, 350)
                assertEquals(onEdt(numberOf(box)), 350)

                // Nothing is dropped if the file cannot be read
                locked(fileOf(GAME))(onEdt {
                    typeIn(box, "123")
                    Context.reloadProperties
                })
                switchTo(TEST)
                assert(read(GAME).contains("pollTimeout=123"))
            }
        }
    }

    test("a change waiting to be stored is dropped by a reload, not one after it") {
        withFiles(GAME -> Seq(EN)) {
            switchTo(DEFAULT)
            val before = Context.getPollTimeout
            val language = Context.getUILanguage
            withDialog { d =>
                // The stores counted: one with nothing changed writes nothing, the file would not tell it
                val store = d.changed
                var stores = 0
                d.changed = () => {
                    stores += 1
                    store()
                }
                val box = timeoutBox(d)
                onEdt {
                    box.setValue(321)
                    Context.reloadProperties
                }
                settle()
                assertEquals(stores, 0)
                assertEquals(Context.getPollTimeout, before)
                assertEquals(onEdt(numberOf(box)), before)

                // Switched before the dialog is refreshed
                onEdt {
                    box.setValue(322)
                    Context.reloadProperties
                    Context.switchPropertiesTo(GAME)
                }
                settle()
                assertEquals(stores, 0)
                assertEquals(selected, GAME)
                assert(!Files.exists(fileOf(DEFAULT)))
                assertEquals(linesOf(GAME), Seq(EN))
                switchTo(DEFAULT)
                flush()

                // Not a number: stored once painted (the language: once its texts are shown)
                onEdt {
                    val languages = languageBox(d)
                    languages.setSelectedIndex(1 - languages.getSelectedIndex)
                    assertNotEquals(Context.getUILanguage, language)
                    Context.reloadProperties
                }
                settle()
                assertEquals(stores, 0)
                assertEquals(Context.getUILanguage, language)

                // Changed after the reload: stored
                onEdt(box.setValue(323))
                settle()
                assertEquals(stores, 1)
                assert(read(DEFAULT).contains("pollTimeout=323"))

                // Also before the dialog is refreshed
                val swap = Context.isSwapScroll
                onEdt {
                    Context.reloadProperties
                    swapBox(d).doClick(0)
                }
                settle()
                assertEquals(stores, 2)
                assertEquals(Context.isSwapScroll, !swap)
                assert(read(DEFAULT).contains(s"swapScroll=${!swap}"))
            }
        }
    }

    test("Default without a file is not made by leaving it unchanged") {
        withFiles(GAME -> Seq(EN)) {
            def noFile(): Unit = assert(!Files.exists(fileOf(DEFAULT)))
            switchTo(DEFAULT)
            switchTo(GAME)
            noFile()

            // The lists have files of their own
            switchTo(DEFAULT)
            Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM))
            switchTo(GAME)
            assertEquals(Files.readAllLines(Properties.getExclusionsPath(DEFAULT)).asScala.toSeq, Seq(EXCLUDED_PROGRAM))
            noFile()

            // Changed: all the settings written
            switchTo(DEFAULT)
            assertEquals(Context.getExcludedPrograms, Vector(EXCLUDED_PROGRAM))
            Context.ForTests.setNumber(DataID.pollTimeout, 321)
            switchTo(GAME)
            assert(read(DEFAULT).contains("pollTimeout=321"))
            assert(read(DEFAULT).contains("verticalThreshold="))
        }
    }

    test("the question and the error of a switch have no owner without the settings dialog, others the default one") {
        withFiles(GAME -> Seq(EN), TEST -> Seq(EN)) {
            // As the remap settings dialog shown alone
            val other = onEdt(new JFrame())
            Dialog.setDefaultOwner(() => Some(other))
            val owners = ListBuffer.empty[Option[java.awt.Window]]
            Dialog.showPane = (owner, pane, _) => {
                owners += owner
                pane.setValue(pane.getOptions.head)
            }
            try {
                fileOf(GAME).toFile.setWritable(false)
                Context.ForTests.setNumber(DataID.pollTimeout, 300)
                locked(fileOf(TEST))(switchTo(TEST))
                assertEquals(owners.toList, List(None, None))
                owners.clear()
                onEdt(Dialog.askRestartAsAdmin())
                assertEquals(owners.toList, List(Some(other)))
            }
            finally {
                Dialog.setDefaultOwner(() => None)
                onEdt(other.dispose())
            }
        }
    }

    // What --sendLoadProp has W10Wheel do later (W10Message), None if it is refused
    private def taken(name: String): Option[() => Unit] =
        W10Message.withLoadPropData(name)(W10Message.takeLoadProp)

    test("the commands taken are run in their order, the last one stays") {
        withFiles(DEFAULT -> Seq(EN), GAME -> Seq(EN), TEST -> Seq(EN)) {
            for ((names, expected) <- Seq(Seq("test", "gAME") -> GAME,
                                          // Selected now, not when it is run
                                          Seq(TEST, GAME) -> GAME, Seq(GAME) -> GAME,
                                          Seq(GAME, "default") -> DEFAULT)) {
                names.map(taken(_).get).foreach(run => run())
                flush()
                assertEquals(selected, expected)
            }
            for (name <- Seq("Missing", """..\Game""")) assertEquals(taken(name), None, name)
        }
    }

    test("a switch and a reload taken are run in their order") {
        withFiles(DEFAULT -> Seq(EN, "pollTimeout=200"), GAME -> Seq(EN, "pollTimeout=400")) {
            withDialog { d =>
                val box = timeoutBox(d)
                def load(name: String): Unit = taken(name).get()
                def reload(): Unit = W10Message.run(W10Message.Command.ReloadProp)

                // The change waiting is stored by the switch: not dropped by the reload, of the new ones
                onEdt {
                    box.setValue(321)
                    load(GAME)
                    reload()
                }
                settle()
                assertEquals(selected, GAME)
                assertEquals(Context.getPollTimeout, 400)
                assert(read(DEFAULT).contains("pollTimeout=321"))

                // The reload first: of those before the switch, the change is dropped
                onEdt {
                    box.setValue(322)
                    write(GAME, EN, "pollTimeout=350")
                    reload()
                    load(DEFAULT)
                }
                settle()
                assertEquals(selected, DEFAULT)
                assertEquals(Context.getPollTimeout, 321)
                assertEquals(linesOf(GAME), Seq(EN, "pollTimeout=350"))

                // Between two switches
                onEdt {
                    load(GAME)
                    reload()
                    load(DEFAULT)
                    box.setValue(323)
                }
                settle()
                assertEquals(selected, DEFAULT)
                assert(read(DEFAULT).contains("pollTimeout=323"))
                assertEquals(linesOf(GAME), Seq(EN, "pollTimeout=350"))

                // Exit asked: not read again
                write(DEFAULT, EN, "pollTimeout=250")
                Context.ForTests.setExitRequested(true)
                try {
                    reload()
                    flush()
                }
                finally Context.ForTests.setExitRequested(false)
                assertEquals(Context.getPollTimeout, 323)
            }
        }
    }

    test("a reload does not wait for the Swing thread, but after a switch taken") {
        withFiles(DEFAULT -> Seq(EN, "pollTimeout=200"), GAME -> Seq(EN, "pollTimeout=400")) {
            def reload(): Unit = W10Message.run(W10Message.Command.ReloadProp)
            // During f, the Swing thread is busy (e.g. at startup)
            def whileBusy(f: => Unit): Unit = {
                val end = new java.util.concurrent.CountDownLatch(1)
                SwingUtilities.invokeLater(() => end.await())
                try f finally end.countDown()
            }

            write(DEFAULT, EN, "pollTimeout=250")
            whileBusy {
                reload()
                assertEquals(Context.getPollTimeout, 250)
            }
            flush()

            write(DEFAULT, EN, "pollTimeout=300")
            whileBusy {
                taken(GAME).get()
                reload()
                assertEquals(Context.getPollTimeout, 250)
            }
            flush()
            assertEquals(selected, GAME)
            assertEquals(Context.getPollTimeout, 400)

            // The switch done, but not yet the reload after it: another one does not overtake it. Each
            // reads a value of its own: both are run.
            Context.setSelectedProperties(DEFAULT)
            val seen = scala.collection.mutable.ArrayBuffer.empty[Int]
            whileBusy {
                taken(GAME).get()
                SwingUtilities.invokeLater(() => {
                    write(GAME, EN, "pollTimeout=450")
                    // Between the two reloads
                    SwingUtilities.invokeLater(() => {
                        seen += Context.getPollTimeout
                        write(GAME, EN, "pollTimeout=475")
                    })
                    reload()
                    seen += Context.getPollTimeout
                })
                reload()
            }
            flush()
            seen += Context.getPollTimeout
            assertEquals(seen.toList, List(400, 450, 475))

            // All done, at once again
            write(GAME, EN, "pollTimeout=350")
            whileBusy {
                reload()
                assertEquals(Context.getPollTimeout, 350)
            }
        }
    }

    test("a command is refused, or does nothing once taken, while the properties cannot be switched") {
        withFiles(DEFAULT -> Seq(EN), GAME -> KEYBOARD_ON) {
            val run = taken(GAME).get
            Context.ForTests.setRestarting(true)
            try {
                assertEquals(taken(GAME), None)
                // The selected ones too
                assertEquals(taken(DEFAULT), None)
                run()
                flush()
                assertEquals(selected, DEFAULT)
            }
            finally Context.ForTests.setRestarting(false)
            // Not kept
            flush()
            assertEquals(selected, DEFAULT)

            // Exiting
            Context.ForTests.setExitRequested(true)
            try assertEquals(taken(GAME), None) finally Context.ForTests.setExitRequested(false)

            // Taken during a switch that shows nothing: it is run after it
            var during: Option[Boolean] = None
            val install = Host.installKeyboardHook
            Host.installKeyboardHook = proc => {
                during = Some(taken(DEFAULT).isDefined)
                install(proc)
            }
            try switchTo(GAME) finally Host.installKeyboardHook = install
            assertEquals(selected, GAME)
            assertEquals(during, Some(true))
        }
    }

    // The tray menu as it is when it opens, without showing it
    private def withTrayMenu(test: (JPopupMenu, () => Unit) => Unit): Unit =
        test(onEdt(Tray.createMenu()), () => onEdt(Tray.updateMenu()))

    private def itemsOf(menu: JPopupMenu): Seq[JMenuItem] =
        menu.getComponents.toSeq.collect { case i: JMenuItem => i }
    private def submenuOf(menu: JPopupMenu): JMenu = itemsOf(menu)(2).asInstanceOf[JMenu]
    private def namesOf(menu: JPopupMenu): Seq[JMenuItem] =
        submenuOf(menu).getMenuComponents.toSeq.collect { case i: JMenuItem => i }
    private def shownIn(menu: JPopupMenu): Seq[(String, Boolean)] = namesOf(menu).map(i => i.getText -> i.isSelected)

    test("the submenu of the properties lists them, those selected checked") {
        withFiles(DEFAULT -> Seq(EN)) {
            withTrayMenu { (menu, opens) =>
                val sub = submenuOf(menu)
                opens()
                // Only Default: not shown
                assert(!sub.isVisible)

                for (name <- Seq(TEST, "a & b", "Pause", GAME)) write(name, EN)
                opens()
                assert(sub.isVisible && sub.isEnabled)
                assertEquals(itemsOf(menu).map(_.getText),
                             Seq("Settings...", "Device Settings...", "Properties", "Pause", "About", "Exit"))
                assertEquals(shownIn(menu),
                             Seq(DEFAULT -> true, "a & b" -> false, GAME -> false, "Pause" -> false, TEST -> false))
                // The names never taken for HTML (PlainText)
                assert(namesOf(menu).forall(_.getClientProperty("html.disable") == java.lang.Boolean.TRUE))

                onEdt(namesOf(menu)(1).doClick(0))
                flush()
                assertEquals(selected, "a & b")
                opens()
                assertEquals(shownIn(menu),
                             Seq(DEFAULT -> false, "a & b" -> true, GAME -> false, "Pause" -> false, TEST -> false))

                // The language changed: only Default is translated, once it opens again
                Context.ForTests.setUILanguage(DataID.Japanese)
                onEdt(Tray.retextMenu())
                assertEquals(sub.getText, "\u8a2d\u5b9a\u30d5\u30a1\u30a4\u30eb")
                assertEquals(namesOf(menu)(3).getText, "Pause")
                opens()
                assertEquals(shownIn(menu).map(_._1),
                             Seq("\u30c7\u30d5\u30a9\u30eb\u30c8", "a & b", GAME, "Pause", TEST))
                Context.ForTests.setUILanguage(DataID.English)

                // The files deleted outside W10Wheel: still shown, none checked
                for (name <- Seq(TEST, "a & b", "Pause", GAME)) Files.delete(fileOf(name))
                opens()
                assert(sub.isVisible)
                assertEquals(shownIn(menu), Seq(DEFAULT -> false))

                // The list not read: Default and those selected
                val userDir = Properties.USER_DIR
                Properties.USER_DIR = Path.of(userDir, "missing").toString
                try {
                    opens()
                    assertEquals(shownIn(menu), Seq(DEFAULT -> false, "a & b" -> true))
                    Context.setSelectedProperties(DEFAULT)
                    opens()
                    assert(!sub.isVisible)
                }
                finally Properties.USER_DIR = userDir
            }
        }
    }

    test("the items that would act during a switch are grayed") {
        withFiles(GAME -> Seq(EN), TEST -> Seq(EN)) {
            withTrayMenu { (menu, opens) =>
                def enabled: Seq[Boolean] = {
                    opens()
                    itemsOf(menu).map(_.isEnabled)
                }
                val everything = Seq.fill(6)(true)
                assertEquals(enabled, everything)

                // Only the submenu; an item clicked once the switch is refused (e.g. the menu left
                // open meanwhile) does nothing
                Context.ForTests.setRestarting(true)
                try {
                    assertEquals(enabled, Seq(true, true, false, true, true, true))
                    onEdt(namesOf(menu)(2).doClick(0))
                    flush()
                }
                finally Context.ForTests.setRestarting(false)
                assertEquals(selected, GAME)

                // During the error of a switch
                var during = Seq.empty[Boolean]
                whileDialogShown = () => {
                    Tray.updateMenu()
                    during = itemsOf(menu).map(_.isEnabled)
                }
                locked(fileOf(TEST))(switchTo(TEST))
                assertEquals(during, Seq(false, true, false, true, false, true))
                assertEquals(enabled, everything)
            }
        }
    }
}
