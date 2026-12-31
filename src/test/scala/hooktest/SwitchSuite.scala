package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The profiles switched while W10Wheel runs (the settings dialog, the tray menu, --sendLoadProp), the
// Reload, and the errors of a load, as W10Wheel.NET tests them (SwitchTests.fs). In the folder of the
// tests (Harness.USER_DIR), with the errors and the questions not shown, and the Swing thread as the hook
// thread too. No command is sent: it would reach the W10Wheel running.

import java.awt.{ Component, Container, Dimension }
import java.nio.file.Files
import javax.swing._

import scala.collection.mutable.ListBuffer

import com.formdev.flatlaf.FlatLightLaf
import com.google.gson.JsonObject
import com.sun.jna.Native
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.{ HWND, LPARAM, WPARAM }

import Harness._
import SettingsFiles._

private trait EnableWindowTrait extends com.sun.jna.win32.StdCallLibrary {
    def EnableWindow(hWnd: HWND, enable: Boolean): Boolean
}

class SwitchSuite extends munit.FunSuite {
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

    // The errors and the questions shown, and what is done while an error is
    private val errors = ListBuffer.empty[String]
    private val dialogs = ListBuffer.empty[String]
    private var whileErrorShown: () => Unit = () => ()

    private def take(shown: ListBuffer[String]): List[String] = {
        val res = shown.toList
        shown.clear()
        res
    }

    private val HOOK_ERROR = "Failed keyboard hook install"
    private val KEYBOARD_ON = List(EN, "keyboardHook=true", "targetVKCode=VK_PAUSE", "pollTimeout=400")

    // The settings file with these profiles (name, settings), the first one selected; nothing left after
    // test
    private def withFiles(profiles: (String, Seq[String])*)(test: => Unit): Unit = {
        reset(DataID.RightDrag, DataID.None)
        val (showError, showPane) = (Dialog.showErrorMessage, Dialog.showPane)
        deleteFiles()
        take(errors)
        take(dialogs)
        whileErrorShown = () => ()
        HookThread.ForTests.dropPosted()
        Dialog.showErrorMessage = (msg, _) => {
            errors += msg
            whileErrorShown()
        }
        Dialog.showPane = (_, pane, _) => {
            dialogs += pane.getMessage.toString
            pane.setValue(pane.getOptions.head)
        }
        try {
            profiles.foreach { case (name, lines) => writeProfile(name, lines*) }
            loadProfile(profiles.head._1)
            HookThread.ForTests.asSwing(test)
            flush()
            assert(!Context.isSwitchHeld)
        }
        finally {
            Dialog.showErrorMessage = showError
            Dialog.showPane = showPane
            loadEmpty()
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

    private def buttonOf(d: SettingsDialog, text: String): JButton =
        all(d.frame.getContentPane).collectFirst { case b: JButton if b.getText == text => b }.get

    private def selected: String = Context.getSelectedProperties
    private def switchTo(name: String): Unit = onEdt(Context.switchPropertiesTo(name))
    private def reload(): Unit = onEdt(Context.reloadProperties())

    private val enableWindow = Native.load("user32", classOf[EnableWindowTrait]).EnableWindow
    private def hwndOf(f: JFrame): HWND = new HWND(Native.getWindowPointer(f))
    // During f the window is disabled by Windows, as while a dialog is open over it
    private def disabled(f: JFrame)(test: => Unit): Unit = {
        enableWindow(hwndOf(f), false)
        try test finally enableWindow(hwndOf(f), true)
    }

    test("the error of the keyboard hook of a reload is shown once all is applied and the dialog refreshed") {
        withFiles(DEFAULT -> Seq(EN, "keyboardHook=false", "pollTimeout=250")) {
            withDialog { d =>
                writeProfile(DEFAULT, KEYBOARD_ON*)
                keyboardHookFails = true
                var seen: Option[(Int, Int)] = None
                whileErrorShown = () => {
                    loseFocus(d)
                    seen = Some((Context.getPollTimeout, numberOf(timeoutBox(d))))
                }
                onEdt {
                    // Being typed when the file is read again: dropped, not stored in it
                    typeIn(timeoutBox(d), "123")
                    Context.reloadProperties()
                    // Not in the middle of the load, nor before the dialog is refreshed
                    assertEquals(seen, None)
                    assert(Context.isSwitchHeld)
                }
                settle()
                assertEquals(seen, Some((400, 400)))
                assertEquals(errors.length, 1)
                assert(take(errors).head.startsWith(HOOK_ERROR))
                assert(!Context.isKeyboardHook)
                assertEquals(storedSettings(DEFAULT), KEYBOARD_ON)
            }
        }
    }

    test("the error of the keyboard hook of a load is shown without the settings dialog, at startup once the loop runs") {
        withFiles(DEFAULT -> Seq(EN)) {
            writeProfile(DEFAULT, KEYBOARD_ON*)
            keyboardHookFails = true
            reload()
            flush()
            assertEquals(errors.length, 1)
            assert(take(errors).head.startsWith(HOOK_ERROR))
            assertEquals(Context.getPollTimeout, 400)

            // At startup: kept until the message loop runs
            loadProfile(DEFAULT)
            flush()
            assertEquals(take(errors), Nil)
            assert(!Context.isSwitchBlocked)
            var blocked = false
            whileErrorShown = () => blocked = Context.isSwitchBlocked
            Context.showStartupErrors()
            // Before it is shown too
            assert(Context.isSwitchBlocked)
            assertEquals(errors.toList, Nil)
            HookThread.ForTests.runPosted()
            flush()
            assertEquals(errors.length, 1)
            assert(take(errors).head.startsWith(HOOK_ERROR))
            assert(blocked)
            assert(!Context.isSwitchBlocked)
            // Once
            Context.showStartupErrors()
            HookThread.ForTests.runPosted()
            flush()
            assertEquals(take(errors), Nil)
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
            writeList(GAME, Settings.EXCLUSIONS, EXCLUDED_PROGRAM)
            loadProfile(DEFAULT)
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
    test("a switch loads the settings and the lists of the profile, the changes stored in the one before") {
        withFiles(DEFAULT -> Seq(EN, "pollTimeout=250"),
                  GAME -> Seq("uiLanguage=ja", "pollTimeout=400", "firstTrigger=MiddleTrigger")) {
            writeList(GAME, Settings.EXCLUSIONS, EXCLUDED_PROGRAM)
            writeList(GAME, Settings.HSCROLL, HSCROLL_PROGRAM, EXCLUDED_PROGRAM)
            loadProfile(DEFAULT)
            Context.ForTests.setNumber(DataID.pollTimeout, 300)
            switchTo(GAME)
            assertEquals(selected, GAME)
            assertEquals(Context.getPollTimeout, 400)
            assertEquals(Context.getUILanguage, DataID.Japanese)
            assertEquals(Context.getExcludedPrograms, Vector(EXCLUDED_PROGRAM))
            // Whatever the case of the folder of Windows
            assertEquals(Context.getHScrollPrograms.map(_.toLowerCase),
                         Vector(HSCROLL_PROGRAM, EXCLUDED_PROGRAM).map(_.toLowerCase))
            assert(storedSettings(DEFAULT).contains("pollTimeout=300"))
            assert(storedSettings(GAME).contains("pollTimeout=400"))
            assertEquals(take(dialogs), Nil)
        }
    }

    test("a switch reads no file, not even one that has changed or cannot be read") {
        withFiles(GAME -> Seq(EN, "pollTimeout=400"), TEST -> Seq(EN, "pollTimeout=250")) {
            locked(settingsPath)(switchTo(TEST))
            assertEquals(selected, TEST)
            assertEquals(Context.getPollTimeout, 250)
            // Default is not in the file
            switchTo(DEFAULT)
            assertEquals(selected, DEFAULT)
            assertEquals(Context.getPollTimeout, 200)
            writeProfile(GAME, EN, "pollTimeout=300")
            switchTo(GAME)
            assertEquals(Context.getPollTimeout, 400)

            // One that is not there any more (e.g. chosen in a list made before a reload)
            for (name <- Seq("Gone", "test")) {
                switchTo(name)
                assertEquals(selected, GAME)
            }
            // After a Reload that failed too
            locked(settingsPath)(assert(!onEdt(Context.ForTests.reloadProperties())))
            switchTo(TEST)
            assertEquals(selected, TEST)
            assertEquals(take(dialogs), Nil)
            assertEquals(take(errors), Nil)
            assert(!Context.isSwitchBlocked)
        }
    }

    test("a reload selects the profile as it is in the file, Default if it is not there any more") {
        withFiles(GAME -> Seq(EN, "pollTimeout=400")) {
            deleteFiles()
            writeProfile("GAME", EN, "pollTimeout=350")
            reload()
            assertEquals(selected, "GAME")
            assertEquals(Context.getPollTimeout, 350)
            deleteFiles()
            writeProfile(TEST, "pollTimeout=300")
            reload()
            assertEquals(selected, DEFAULT)
            assertEquals(Context.getPollTimeout, 200)
        }
    }

    test("the names are looked up in the profiles of the file only") {
        withFiles(GAME -> Nil, "a b" -> Nil) {
            editSettings { root =>
                for (name <- Seq(" ", "default", """x\y""")) root.getAsJsonObject("profiles").add(name, new JsonObject)
            }
            loadProfile(GAME)
            def found(name: String) = Context.findProperties(name)
            assertEquals(found("Game"), Some(GAME))
            assertEquals(found("gAME"), Some(GAME))
            assertEquals(found("A b"), Some("a b"))
            for (name <- Seq("Default", "default", "DEFAULT")) assertEquals(found(name), Some(DEFAULT), name)
            for (name <- Seq("Missing", "", " ", "  ", "\t", "Gam", "Game ", """x\y""", """x\..\Game""", "Game\u0000"))
                assertEquals(found(name), None, name)
        }
    }

    test("the changes that cannot be stored are kept by a switch, with no question, and stored later") {
        withFiles(GAME -> Seq(EN, "pollTimeout=400"), TEST -> Seq(EN, "pollTimeout=250")) {
            setSettingsReadOnly(true)
            Context.ForTests.setNumber(DataID.pollTimeout, 300)
            Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM))
            switchTo(TEST)
            assertEquals(selected, TEST)
            assertEquals(Context.getPollTimeout, 250)
            assertEquals(Context.getExcludedPrograms, Vector.empty)
            assertEquals(take(dialogs), Nil)
            assert(Context.ForTests.storeStatus.isDefined)
            assert(storedSettings(GAME).contains("pollTimeout=400"))
            switchTo(GAME)
            assertEquals(Context.getPollTimeout, 300)
            assertEquals(Context.getExcludedPrograms, Vector(EXCLUDED_PROGRAM))
            switchTo(TEST)
            setSettingsReadOnly(false)
            // With any change
            Context.ForTests.setNumber(DataID.pollTimeout, 260)
            Context.storeProperties
            assertEquals(Context.ForTests.storeStatus, None)
            assert(storedSettings(GAME).contains("pollTimeout=300"))
            assertEquals(storedList(GAME, Settings.EXCLUSIONS), List(EXCLUDED_PROGRAM))
            assert(storedSettings(TEST).contains("pollTimeout=260"))
        }
    }

    // A mouse button held in the window, which has captured the mouse, during test
    private def mouseHeldIn(f: JFrame)(test: => Unit): Unit = {
        def button(msg: Int, held: Int): Unit =
            User32.INSTANCE.SendMessage(hwndOf(f), msg, new WPARAM(held), new LPARAM((5 << 16) | 5))
        button(0x0201, 1)
        try test finally button(0x0202, 0)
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
                disabled(d.frame)(refused())
                assert(!Context.isSwitchBlocked)
                mouseHeldIn(d.frame)(refused())
                assert(!Context.isSwitchBlocked)

                switchTo(GAME)
                assertEquals(selected, GAME)
            }
        }
    }

    test("no reload while something is being done in a dialog, the change waiting kept, nor from its button") {
        withFiles(GAME -> Seq(EN, "pollTimeout=400")) {
            withDialog { d =>
                val devices = onEdt {
                    val devices = Context.ForTests.deviceDialog
                    devices.frame.addNotify()
                    devices
                }
                def send(): Long = W10Message.receive(W10Message.W10_MESSAGE_RELOAD_PROP)
                // Refused, and not run if it was taken before
                def refused(busy: JFrame): Unit = disabled(busy) {
                    assert(Context.isReloadBlocked)
                    assertEquals(send(), 0L)
                    reload()
                    assertEquals(Context.getPollTimeout, 400)
                }
                val reloadButton = buttonOf(d, "Reload")
                def click(): Unit = onEdt(reloadButton.doClick(0))
                try {
                    writeProfile(GAME, EN, "pollTimeout=350")
                    refused(d.frame)
                    refused(devices.frame)
                    disabled(devices.frame) {
                        // Only that of the settings dialog keeps the profile from being switched
                        assert(!Context.isSwitchBlocked)

                        // The button, with a number just changed: stored as if it had not been pressed
                        onEdt(timeoutBox(d).setValue(321))
                        click()
                        assertEquals(Context.getPollTimeout, 321)
                        settle()
                        assert(storedSettings(GAME).contains("pollTimeout=321"))
                    }

                    // Refused after one that failed: still not stored
                    locked(settingsPath)(reload())
                    disabled(devices.frame)(click())
                    Context.ForTests.setNumber(DataID.pollTimeout, 322)
                    onEdt(Context.storeProperties)
                    assert(storedSettings(GAME).contains("pollTimeout=321"))

                    // UAC answered: nothing to be shown either
                    Context.ForTests.setRestarting(true)
                    try assert(!onEdt(Context.ForTests.canReloadFromDialog()))
                    finally Context.ForTests.setRestarting(false)
                    assert(!Context.isReloadBlocked)
                    // Its own button holds the mouse while it is clicked
                    mouseHeldIn(d.frame) {
                        assert(Context.isReloadBlocked)
                        assert(onEdt(Context.ForTests.canReloadFromDialog()))
                    }
                    writeProfile(GAME, EN, "pollTimeout=360")
                    assertEquals(send(), 1L)
                    HookThread.ForTests.runPosted()
                    flush()
                    assertEquals(Context.getPollTimeout, 360)
                    writeProfile(GAME, EN, "pollTimeout=370")
                    click()
                    assertEquals(Context.getPollTimeout, 370)
                    // One that fails: the change waiting waits again, not stored
                    onEdt(timeoutBox(d).setValue(380))
                    locked(settingsPath)(click())
                    assertEquals(take(errors).length, 1)
                    settle()
                    assertEquals(Context.getPollTimeout, 380)
                    assert(storedSettings(GAME).contains("pollTimeout=370"))
                }
                finally onEdt(devices.frame.dispose())
            }
        }
    }

    test("no switch until the error of the settings not read at startup is closed, nor after") {
        withFiles(GAME -> Seq(EN), TEST -> Seq(EN)) {
            Context.ForTests.forgetLoaded()
            locked(settingsPath)(loadProfile(GAME))
            var blocked = false
            whileErrorShown = () => {
                blocked = Context.isSwitchBlocked
                Context.switchPropertiesTo(TEST)
            }
            Context.showStartupErrors()
            HookThread.ForTests.runPosted()
            flush()
            assert(blocked)
            assertEquals(selected, GAME)
            assertEquals(errors.length, 1)
            assert(take(errors).head.contains(settingsPath.toString))
            assert(!Context.isSwitchBlocked)
            // The others are not known until it is read
            for (name <- Seq(TEST, DEFAULT)) {
                switchTo(name)
                assertEquals(selected, GAME)
            }
            reload()
            switchTo(TEST)
            assertEquals(selected, TEST)
        }
    }

    test("Add and Delete are grayed while the settings file cannot be read") {
        withFiles(GAME -> Seq(EN), DEFAULT -> Seq(EN)) {
            withDialog { d =>
                val buttons = Seq("Add", "Delete", "Reload").map(buttonOf(d, _))
                def enabled: Seq[Boolean] = {
                    flush()
                    onEdt(buttons.map(_.isEnabled))
                }
                assertEquals(enabled, Seq(true, true, true))
                locked(settingsPath)(reload())
                assertEquals(enabled, Seq(false, false, true))
                reload()
                assertEquals(enabled, Seq(true, true, true))
                switchTo(DEFAULT)
                assertEquals(enabled, Seq(true, false, true))
            }
        }
    }

    test("a number being typed or not stored yet goes to the profile before the switch") {
        withFiles(GAME -> Seq(EN, "pollTimeout=400"), TEST -> Seq(EN, "pollTimeout=250")) {
            withDialog { d =>
                val box = timeoutBox(d)
                onEdt(typeIn(box, "123"))
                switchTo(TEST)
                assert(storedSettings(GAME).contains("pollTimeout=123"))
                settle()
                assertEquals(onEdt(numberOf(box)), 250)
                assertEquals(Context.getPollTimeout, 250)
                assertEquals(storedSettings(TEST), List(EN, "pollTimeout=250"))

                // Changed, its store waiting, to Default not in the file: it is not made
                onEdt {
                    box.setValue(260)
                    assert(storedSettings(TEST).contains("pollTimeout=250"))
                    Context.switchPropertiesTo(DEFAULT)
                }
                assert(storedSettings(TEST).contains("pollTimeout=260"))
                settle()
                assertEquals(selected, DEFAULT)
                assertEquals(storedProfiles, List(GAME, TEST))
            }
        }
    }

    test("a number being typed is dropped by a reload at once, not stored by what comes before the refresh") {
        withFiles(GAME -> Seq(EN, "pollTimeout=400"), TEST -> Seq(EN, "pollTimeout=250")) {
            withDialog { d =>
                val box = timeoutBox(d)
                // The file edited, read again (--sendReloadProp) with a number typed in the dialog
                def reloadTyping(): Unit = {
                    typeIn(box, "123")
                    writeProfile(GAME, EN, "pollTimeout=350")
                    Context.reloadProperties()
                }
                def kept(): Unit = assertEquals(storedSettings(GAME), List(EN, "pollTimeout=350"))

                // A switch run before the dialog is refreshed
                onEdt {
                    reloadTyping()
                    Context.switchPropertiesTo(TEST)
                    kept()
                }
                settle()
                kept()
                assertEquals(selected, TEST)
                assertEquals(onEdt(numberOf(box)), 250)
                assert(storedSettings(TEST).contains("pollTimeout=250"))

                // The dialog closed
                switchTo(GAME)
                flush()
                onEdt {
                    reloadTyping()
                    d.close()
                    kept()
                }
                settle()
                kept()
                assertEquals(Context.getPollTimeout, 350)
                assertEquals(onEdt(numberOf(box)), 350)

                // Nothing is dropped if the file cannot be read: in use, not stored
                locked(settingsPath)(onEdt {
                    typeIn(box, "123")
                    Context.reloadProperties()
                })
                switchTo(TEST)
                kept()
                switchTo(GAME)
                assertEquals(Context.getPollTimeout, 123)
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
                    Context.reloadProperties()
                }
                settle()
                assertEquals(stores, 0)
                assertEquals(Context.getPollTimeout, before)
                assertEquals(onEdt(numberOf(box)), before)

                // Switched before the dialog is refreshed
                onEdt {
                    box.setValue(322)
                    Context.reloadProperties()
                    Context.switchPropertiesTo(GAME)
                }
                settle()
                assertEquals(stores, 0)
                assertEquals(selected, GAME)
                assertEquals(storedProfiles, List(GAME))
                assertEquals(storedSettings(GAME), List(EN))
                switchTo(DEFAULT)
                flush()

                // Not a number: stored once painted (the language: once its texts are shown)
                onEdt {
                    val languages = languageBox(d)
                    languages.setSelectedIndex(1 - languages.getSelectedIndex)
                    assertNotEquals(Context.getUILanguage, language)
                    Context.reloadProperties()
                }
                settle()
                assertEquals(stores, 0)
                assertEquals(Context.getUILanguage, language)

                // Changed after the reload: stored
                onEdt(box.setValue(323))
                settle()
                assertEquals(stores, 1)
                assert(storedSettings(DEFAULT).contains("pollTimeout=323"))

                // Also before the dialog is refreshed
                val swap = Context.isSwapScroll
                onEdt {
                    Context.reloadProperties()
                    swapBox(d).doClick(0)
                }
                settle()
                assertEquals(stores, 2)
                assertEquals(Context.isSwapScroll, !swap)
                assert(storedSettings(DEFAULT).contains(s"swapScroll=${!swap}"))
            }
        }
    }
    test("Default is not written by leaving it unchanged, then only with what has changed") {
        withFiles(GAME -> Seq(EN)) {
            val before = Files.readString(settingsPath)
            switchTo(DEFAULT)
            switchTo(GAME)
            assertEquals(selected, GAME)
            assertEquals(Files.readString(settingsPath), before)

            switchTo(DEFAULT)
            Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM))
            switchTo(GAME)
            assertEquals(storedList(DEFAULT, Settings.EXCLUSIONS), List(EXCLUDED_PROGRAM))
            assertEquals(storedSettings(DEFAULT), Nil)

            switchTo(DEFAULT)
            assertEquals(Context.getExcludedPrograms, Vector(EXCLUDED_PROGRAM))
            Context.ForTests.setNumber(DataID.pollTimeout, 321)
            switchTo(GAME)
            assertEquals(storedSettings(DEFAULT), List("pollTimeout=321"))
        }
    }

    test("the errors shown have the window shown as their owner") {
        val other = onEdt(new JFrame())
        Dialog.setDefaultOwner(() => Some(other))
        val owners = ListBuffer.empty[Option[java.awt.Window]]
        val show = Dialog.showPane
        Dialog.showPane = (owner, pane, _) => {
            owners += owner
            pane.setValue(pane.getOptions.head)
        }
        try {
            onEdt(Dialog.askRestartAsAdmin())
            assertEquals(owners.toList, List(Some(other)))
        }
        finally {
            Dialog.showPane = show
            Dialog.setDefaultOwner(() => None)
            onEdt(other.dispose())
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

                // The change waiting is stored by the switch: not dropped by the reload after it
                onEdt {
                    box.setValue(321)
                    load(GAME)
                    reload()
                }
                settle()
                assertEquals(selected, GAME)
                assertEquals(Context.getPollTimeout, 400)
                assert(storedSettings(DEFAULT).contains("pollTimeout=321"))

                // The reload first: that of the profile before the switch, the change is dropped
                onEdt {
                    box.setValue(322)
                    writeProfile(GAME, EN, "pollTimeout=350")
                    reload()
                    load(DEFAULT)
                }
                settle()
                assertEquals(selected, DEFAULT)
                assertEquals(Context.getPollTimeout, 321)
                assertEquals(storedSettings(GAME), List(EN, "pollTimeout=350"))

                // Exit asked: not read again
                writeProfile(DEFAULT, EN, "pollTimeout=250")
                Context.ForTests.setExitRequested(true)
                try {
                    reload()
                    flush()
                }
                finally Context.ForTests.setExitRequested(false)
                assertEquals(Context.getPollTimeout, 321)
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

    test("the submenu of the profiles lists them, the selected one checked") {
        withFiles(DEFAULT -> Seq(EN)) {
            withTrayMenu { (menu, opens) =>
                val sub = submenuOf(menu)
                opens()
                // Only Default: not shown
                assert(!sub.isVisible)

                for (name <- Seq(TEST, "a & b", "Pause", GAME)) writeProfile(name, EN)
                reload()
                opens()
                assert(sub.isVisible && sub.isEnabled)
                assertEquals(itemsOf(menu).map(_.getText),
                             Seq("Settings...", "Device Settings...", "Profile", "Pause", "About", "Exit"))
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
                assertEquals(sub.getText, "\u30d7\u30ed\u30d5\u30a1\u30a4\u30eb")
                assertEquals(namesOf(menu)(3).getText, "Pause")
                opens()
                assertEquals(shownIn(menu).map(_._1),
                             Seq("\u30c7\u30d5\u30a9\u30eb\u30c8", "a & b", GAME, "Pause", TEST))
                Context.ForTests.setUILanguage(DataID.English)

                // Not read at startup: only the one selected
                Context.ForTests.forgetLoaded()
                locked(settingsPath)(loadProfile("a & b"))
                Context.ForTests.setUILanguage(DataID.English)
                opens()
                assertEquals(shownIn(menu), Seq("a & b" -> true))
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

                // During the error of a load
                var during = Seq.empty[Boolean]
                whileErrorShown = () => {
                    Tray.updateMenu()
                    during = itemsOf(menu).map(_.isEnabled)
                }
                writeProfile(TEST, KEYBOARD_ON*)
                reload()
                keyboardHookFails = true
                switchTo(TEST)
                flush()
                assertEquals(during, Seq(false, true, false, true, false, true))
                assertEquals(enabled, everything)
            }
        }
    }
}
