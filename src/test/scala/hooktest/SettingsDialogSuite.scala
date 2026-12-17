package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The search of the settings dialog (SettingsDialog), as W10Wheel.NET tests it
// (SettingsDialogTests.fs). The dialog is built and laid out, not shown: the text of its search box
// set in code, on the event dispatch thread.

import java.awt.{ Component, Container, Dimension, Window }
import java.awt.event.{ InputMethodEvent, KeyEvent }
import java.awt.font.TextHitInfo
import java.text.AttributedString
import javax.swing._
import javax.swing.event.{ ListDataEvent, ListDataListener }

import com.formdev.flatlaf.{ FlatClientProperties, FlatLightLaf }

class SettingsDialogSuite extends munit.FunSuite {
    private var before: LookAndFeel = null

    override def beforeAll(): Unit = {
        before = UIManager.getLookAndFeel
        SwingUtilities.invokeAndWait(() => FlatLightLaf.setup())
    }

    override def afterAll(): Unit =
        SwingUtilities.invokeAndWait(() => UIManager.setLookAndFeel(before))

    private def onEdt[A](f: => A): A = {
        var res: Option[A] = None
        SwingUtilities.invokeAndWait(() => res = Some(f))
        res.get
    }

    private def all(c: Component): Seq[Component] = c match {
        case parent: Container => c +: parent.getComponents.toSeq.flatMap(all)
        case _ => Seq(c)
    }

    private final class Dialog(val d: SettingsDialog) {
        def components: Seq[Component] = all(d.frame.getContentPane)

        // Shown if the dialog were: the component and what it is in visible
        def isShown(c: Component): Boolean =
            c.isVisible && (c.getParent == null || c.getParent.isInstanceOf[Window] || isShown(c.getParent))

        val box: JTextField = components.collectFirst {
            case t: JTextField if t.getClientProperty(FlatClientProperties.PLACEHOLDER_TEXT) != null => t
        }.get
        val nav: JList[?] = components.collectFirst { case l: JList[?] if !l.isInstanceOf[SearchedList] => l }.get

        def search(text: String): Unit = {
            onEdt(box.setText(text))
            // Searched later
            onEdt(d.frame.validate())
        }
        def listed: Seq[String] = onEdt((0 until nav.getModel.getSize).map(i => nav.getModel.getElementAt(i).toString))
        def selected: Option[String] = onEdt(Option(nav.getSelectedValue).map(_.toString))
        def choose(i: Int): Unit = onEdt(nav.setSelectedIndex(i))
        def shows(text: String): Boolean =
            onEdt(components.exists { case l: JLabel => l.getText == text && isShown(l); case _ => false })
        def showsList: Boolean = onEdt(components.exists(c => c.isInstanceOf[SearchedList] && isShown(c)))
        def cards: Seq[Card] = components.collect { case c: Card => c }
        def spinner: JSpinner = components.collectFirst { case s: JSpinner => s }.get
    }

    private def withDialog(conv: String => String)(make: SettingsDialog => Unit)(test: Dialog => Unit): Unit = {
        val dialog = onEdt {
            val d = new SettingsDialog(conv)
            make(d)
            d.frame.addNotify()
            d.frame.setSize(new Dimension(940, 700))
            d.retext()
            d.frame.validate()
            new Dialog(d)
        }
        try test(dialog)
        finally onEdt(dialog.d.frame.dispose())
    }

    private val EXPLANATION = "W10Wheel starts when you sign in\nRegistered as a task"
    private val TABLE = "アクセルテーブル"
    private val PAGES = Seq("General", "Real Wheel Mode", TABLE, "Excluded Programs")

    private def searchPages(d: SettingsDialog): Unit = {
        val general = d.addPage("General")
        general.addComboBox("Language", Seq("en" -> "English", "ja" -> "Japanese"), _ == "en", _ => (),
                            tip = Some("The language of the menu"), key = Some("uiLanguage"))
        general.addSwitch("Auto start", () => false, _ => (), tip = Some(EXPLANATION))
        general.addStatus(() => Some((NoteKind.Plain, "Not registered")))
        val real = d.addPage("Real Wheel Mode")
        real.addCheck("Enabled", () => true, _ => (), tip = Some("Scrolls a notch at a time"), key = Some("realWheelMode"))
        real.addNumber("Wheel delta", 10, 500, () => 120, _ => (), tip = Some("The value of a notch"), key = Some("wheelDelta"))
        real.addNote("A note of the page")
        val table = d.addPage(TABLE)
        table.addRadioButtons(Seq("a" -> "Table A", "c" -> "Custom Table"), _ == "a", _ => (), key = Some("accelMultiplier"),
                              itemTip = Some(id => if (id == "c") Some(("Made with Edit", "customAccelTable")) else None))
        table.addButton("Edit...", () => (), tip = Some("Makes it"), key = Some("customAccelThreshold"))
        val list = d.addPage("Excluded Programs")
        list.addHeading("Scrolling Disabled", tip = Some("The programs to exclude"))
        list.addList(() => Seq.empty, _ => (), Seq("Browse..." -> (() => Seq.empty)), "Remove", _ == _, s => (s, true))
    }

    test("the texts are compared in any case, width and kana") {
        def matches(typed: String, text: String) = new SettingsSearch(typed).matches(text)
        assert(matches("WHEELdelta", "wheelDelta"))
        assert(matches("ｗｈｅｅｌ", "wheelDelta"))
        for (typed <- Seq("アクセル", "あくせる", "ｱｸｾﾙ", "　あくせる "))
            assert(matches(typed, TABLE), typed)
        assert(matches("ﾎﾞﾀﾝ", "マウスのボタン"))
        assert(!matches("ハタン", "マウスのボタン"))
        assert(new SettingsSearch(" 　").isEmpty)
    }

    test("the search shows the settings found and their pages only") {
        withDialog(identity)(searchPages) { d =>
            assertEquals(d.listed, PAGES)
            // By a key: the page of the setting shown, the other settings of it not, the note of the
            // page with it
            d.search("WHEELdelta")
            assertEquals(d.listed, Seq("Real Wheel Mode"))
            assertEquals(d.selected, Some("Real Wheel Mode"))
            assert(d.shows("Wheel delta"))
            assert(!d.shows("Enabled"))
            assert(d.shows("A note of the page"))
            // By the name of the page: all of it
            d.search(" real wheel mode ")
            assert(d.shows("Wheel delta"))
            assert(d.shows("Enabled"))
            // By the explanation; the state of the setting with it
            d.search("as a TASK")
            assertEquals(d.listed, Seq("General"))
            assert(d.shows("Auto start"))
            assert(d.shows("Not registered"))
            assert(!d.shows("Language"))
            // By a choice of a box
            d.search("japanese")
            assert(d.shows("Language"))
            assert(!d.shows("Not registered"))
            // By the key of a choice and of a button, and the name of a page in another kana
            for (text <- Seq("customAccelTable", "customAccelThreshold", "あくせる", "ｱｸｾﾙ")) {
                d.search(text)
                assertEquals(d.listed, Seq(TABLE), text)
            }
            // A list with its heading
            d.search("browse")
            assertEquals(d.listed, Seq("Excluded Programs"))
            assert(d.shows("Scrolling Disabled"))
            assert(d.showsList)
            // Nothing found, then all again: the first page, the one chosen before the search
            d.search("no such setting")
            assertEquals(d.listed, Seq.empty)
            assertEquals(d.selected, None)
            assert(d.shows("No settings found"))
            assert(!d.shows("Scrolling Disabled"))
            d.search("")
            assertEquals(d.listed, PAGES)
            assertEquals(d.selected, Some("General"))
            assert(!d.shows("No settings found"))
            for (text <- Seq("Language", "Auto start", "Not registered")) assert(d.shows(text), text)
            d.choose(1)
            for (text <- Seq("Enabled", "Wheel delta", "A note of the page")) assert(d.shows(text), text)
            d.choose(3)
            assert(d.shows("Scrolling Disabled"))
        }
    }

    test("the page chosen is shown again after the search") {
        withDialog(identity)(searchPages) { d =>
            d.choose(1)
            // Found on another page only, then also on the page chosen
            d.search("uiLanguage")
            assertEquals(d.selected, Some("General"))
            d.search("e")
            assertEquals(d.selected, Some("Real Wheel Mode"))
            // Another page chosen among those found: kept
            d.choose(d.listed.indexOf("Excluded Programs"))
            assert(d.shows("Scrolling Disabled"))
            d.search("")
            assertEquals(d.selected, Some("Excluded Programs"))
            // Also the page selected by the search, clicked
            d.search("customAccel")
            assertEquals(d.selected, Some(TABLE))
            onEdt(d.nav.dispatchEvent(new java.awt.event.MouseEvent(d.nav, java.awt.event.MouseEvent.MOUSE_RELEASED, 0,
                                                                   0, 5, 5, 1, false, java.awt.event.MouseEvent.BUTTON1)))
            d.search("")
            assertEquals(d.selected, Some(TABLE))
        }
    }

    // Also the first of a group of settings (addGap)
    test("the setting found is at the top of its page") {
        withDialog(identity)(d => {
            val page = d.addPage("Page")
            for (name <- Seq("First", "Second", "Third")) {
                page.addGap()
                page.addCheck(name, () => true, _ => (), tip = Some("Explanation"), key = Some(name))
            }
        }) { d =>
            def tops = onEdt(d.cards.map(_.getY))
            val all = tops
            assertEquals(all.distinct.size, 3)
            for ((name, i) <- Seq("second" -> 1, "third" -> 2, "first" -> 0)) {
                d.search(name)
                assertEquals(onEdt(d.cards.map(_.isVisible)), Seq(0, 1, 2).map(_ == i))
                assertEquals(tops(i), all.head)
            }
            d.search("")
            assertEquals(tops, all)
        }
    }

    test("the list of the pages keeps its width") {
        withDialog(identity)(searchPages) { d =>
            def widths = onEdt((d.nav.getWidth, d.box.getWidth))
            val all = widths
            for (text <- Seq("uiLanguage", "no such setting", "")) {
                d.search(text)
                assertEquals(widths, all, text)
            }
        }
    }

    test("Esc ends the search, then closes the dialog") {
        withDialog(identity)(searchPages) { d =>
            d.search("uiLanguage")
            onEdt(d.d.escape())
            assertEquals(onEdt(d.box.getText), "")
            assertEquals(d.listed, PAGES)
            // Closed with a search: opened again without it
            d.search("wheelDelta")
            onEdt(d.d.close())
            assertEquals(onEdt(d.box.getText), "")
            assertEquals(d.listed, PAGES)
        }
    }

    test("Esc on a setting found keeps the number typed") {
        var delta = 120
        withDialog(identity)(d => {
            d.addPage("General").addCheck("Setting", () => true, _ => ())
            d.addPage("Wheel").addNumber("Wheel delta", 10, 500, () => delta, delta = _, key = Some("wheelDelta"))
        }) { d =>
            d.search("wheelDelta")
            onEdt {
                d.spinner.getEditor.asInstanceOf[JSpinner.DefaultEditor].getTextField.setText("200")
                d.d.escape()
            }
            assertEquals(onEdt(delta), 200)
            assertEquals(d.selected, Some("General"))
        }
    }

    // The box of a number has a key binding of its own for Esc (the number typed dropped), before that
    // of the dialog, which is not called here (the dialog is not shown)
    test("Esc in the box of a number is left to the dialog") {
        withDialog(identity)(searchPages) { d =>
            val taken = onEdt {
                val field = d.spinner.getEditor.asInstanceOf[JSpinner.DefaultEditor].getTextField
                field.setText("200")
                SwingUtilities.processKeyBindings(new KeyEvent(field, KeyEvent.KEY_PRESSED, 0, 0, KeyEvent.VK_ESCAPE,
                                                               KeyEvent.VK_ESCAPE.toChar))
            }
            assert(!taken)
        }
    }

    test("a page selected (About from the tray menu) ends the search") {
        withDialog(identity)(searchPages) { d =>
            d.search("uiLanguage")
            onEdt(d.d.selectPage("Excluded Programs"))
            assertEquals(onEdt(d.box.getText), "")
            assertEquals(d.listed, PAGES)
            assertEquals(d.selected, Some("Excluded Programs"))
            assert(d.shows("Scrolling Disabled"))
        }
    }

    test("a page selected before the dialog is first shown is shown") {
        withDialog(identity)(d => { searchPages(d); d.selectPage("Excluded Programs") }) { d =>
            assertEquals(d.selected, Some("Excluded Programs"))
            assert(d.shows("Scrolling Disabled"))
        }
    }

    test("the language changed on a setting found keeps it shown") {
        var ja = false
        withDialog(s => if (ja) s"ja:$s" else s)(searchPages) { d =>
            d.search("the language of")
            onEdt {
                ja = true
                d.d.retext()
            }
            assertEquals(d.listed, Seq("ja:General"))
            assertEquals(d.selected, Some("ja:General"))
            assert(d.shows("ja:Language"))
            assert(!d.shows("ja:Auto start"))
            // Searched in the language
            d.search("ja:wheel delta")
            assertEquals(d.listed, Seq("ja:Real Wheel Mode"))
        }
    }

    // A text of an input method in the search box, the first characters of it committed
    private def compose(d: Dialog, text: String, committed: Int): Unit = {
        onEdt(d.box.dispatchEvent(new InputMethodEvent(d.box, InputMethodEvent.INPUT_METHOD_TEXT_CHANGED,
                                                       new AttributedString(text).getIterator, committed,
                                                       TextHitInfo.leading(0), null)))
        // Searched later
        onEdt(())
    }

    test("a text being composed by an input method is searched once committed") {
        withDialog(identity)(searchPages) { d =>
            compose(d, "あk", 0)
            assertEquals(onEdt(d.box.getText), "あk")
            assertEquals(d.listed, PAGES)
            compose(d, "あくせる", 4)
            assertEquals(onEdt(d.box.getText), "あくせる")
            assertEquals(d.listed, Seq(TABLE))
        }
    }

    // The input method tells nothing then
    test("the clear button ends the search while a text is being composed") {
        withDialog(identity)(searchPages) { d =>
            d.search("wheelDelta")
            compose(d, "あk", 0)
            assertEquals(d.listed, Seq("Real Wheel Mode"))
            onEdt(d.box.getComponents.collectFirst { case b: JButton => b }.get.doClick())
            assertEquals(onEdt(d.box.getText), "")
            assertEquals(d.listed, PAGES)
            // A text typed without the input method after it
            d.search("uiLanguage")
            assertEquals(d.listed, Seq("General"))
        }
    }

    test("the settings are searched once for a change of the text") {
        withDialog(identity)(searchPages) { d =>
            // The list of the pages is filled again by each search
            var count = 0
            onEdt(d.nav.getModel.addListDataListener(new ListDataListener {
                def intervalAdded(e: ListDataEvent): Unit = ()
                def intervalRemoved(e: ListDataEvent): Unit = count += 1
                def contentsChanged(e: ListDataEvent): Unit = ()
            }))
            def searches(f: => Unit): Int = {
                onEdt { count = 0 }
                onEdt(f)
                onEdt(count)
            }
            assertEquals(searches(d.box.setText("e")), 1)
            // Typed over: a removal, then an insertion
            assertEquals(searches(d.box.setText("wheel")), 1)
            assertEquals(searches(d.d.escape()), 1)
            d.search("e")
            assertEquals(searches(d.d.close()), 1)
        }
    }

    // The settings without a use (shownIf: e.g. Dragged Lock for a drag trigger only): a page with a mode
    // (a setting turned on elsewhere in it), what depends on it between and after the settings always
    // shown, each group apart (addGap)
    private def modePage(mode: () => Boolean, sound: () => Boolean)(d: SettingsDialog): Unit = {
        val page = d.addPage("Page")
        page.addCheck("Mode", mode, _ => (), key = Some("mode"))
        page.addGap()
        page.addNumber("Move", 10, 500, () => 120, _ => (), shownIf = Some(mode), enabled = Some(() => false), key = Some("move"))
        page.addStatus(() => Some((NoteKind.Plain, "State of the move")))
        page.addGap()
        page.addCheckComboBox("Sound", sound, _ => (), "Kind", Seq("a" -> "Ratchet", "b" -> "Click"), _ == "a", _ => (),
                              shownIf = Some(mode), key = Some("sound"))
        page.addGap()
        page.addCheck("Last", () => true, _ => (), key = Some("last"))
        page.addGap()
        page.addCheck("Option", () => true, _ => (), shownIf = Some(mode), key = Some("option"))
        page.addNote("Note")
    }

    private val MODE_TEXTS = Seq("Mode", "Move", "State of the move", "Sound", "Kind", "Last", "Option", "Note")

    private def refresh(d: Dialog): Unit = onEdt {
        d.d.refreshValues()
        d.d.frame.validate()
    }

    test("a setting without a use is not shown until it has one") {
        var mode = false
        var sound = false
        withDialog(identity)(modePage(() => mode, () => sound)) { d =>
            def shown = MODE_TEXTS.filter(d.shows)
            val cards = onEdt(d.cards)
            val note = onEdt(d.components.collectFirst { case l: JLabel if l.getText == "Note" => l }.get)
            def space(a: Component, b: Component) = onEdt(b.getY - a.getY - a.getHeight)
            assertEquals(shown, Seq("Mode", "Last", "Note"))
            // The spaces of the groups not shown are not added up, nor left before the note
            val apart = space(cards(0), cards(3))
            val beforeNote = space(cards(3), note)
            assert(beforeNote < apart)
            mode = true
            refresh(d)
            // The choice of the sound only while its switch is on
            assertEquals(shown, MODE_TEXTS.filter(_ != "Kind"))
            for (i <- 0 to 3) assertEquals(space(cards(i), cards(i + 1)), apart)
            assertEquals(space(cards(4), note), beforeNote)
            val low = onEdt(cards(2).getHeight)
            sound = true
            refresh(d)
            assertEquals(shown, MODE_TEXTS)
            assert(onEdt(cards(2).getHeight) > low)
            // Shown, but disabled for another reason
            assert(!onEdt(d.spinner.isEnabled))
            assert(onEdt(d.components.collectFirst { case c: JComboBox[?] => c }.get.isEnabled))
            mode = false
            refresh(d)
            assertEquals(shown, Seq("Mode", "Last", "Note"))
            assertEquals(space(cards(0), cards(3)), apart)
        }
    }

    // Looked for, it is there: disabled, not missing. With the name of its page, as without a search.
    test("the search shows also a setting without a use, disabled") {
        withDialog(identity)(modePage(() => false, () => false)) { d =>
            def shown = MODE_TEXTS.filter(d.shows)
            def enabled = onEdt(d.components.filter(c => (c.isInstanceOf[JComboBox[?]] || c.isInstanceOf[ToggleSwitch]) &&
                                                         d.isShown(c) && c.isEnabled).size)
            d.search("move")
            assertEquals(shown, Seq("Move", "State of the move", "Note"))
            d.search("ratchet")
            assertEquals(shown, Seq("Sound", "Kind", "Note"))
            assertEquals(enabled, 0)
            // Refreshed (e.g. another setting changed): still shown
            refresh(d)
            assertEquals(shown, Seq("Sound", "Kind", "Note"))
            for (text <- Seq("page", "")) {
                d.search(text)
                assertEquals(shown, Seq("Mode", "Last", "Note"), text)
            }
        }
    }

    // What the dialog has stored (its changed), and how many before the click
    private val stored = scala.collection.mutable.ArrayBuffer.empty[String]
    private var storedBefore = 0

    // The first switch of the dialog clicked
    private def click(d: Dialog): Unit = onEdt {
        d.components.collectFirst { case s: ToggleSwitch => s }.get.doClick()
        // Not yet: after the repaint
        assertEquals(stored.size, storedBefore)
    }

    // The write of the file may take a while: a change is stored after the dialog shows it, and the
    // dialog is refreshed again only if what it tells of the store has changed
    test("a change is stored once the dialog shows it") {
        var on = false
        var refreshed = 0
        var fails = false
        var failed = false
        stored.clear()
        withDialog(identity)(d => {
            val page = d.addPage("Page")
            page.addCheck("Switch", () => { refreshed += 1; on }, on = _)
            page.addCheck("Option", () => false, _ => (), shownIf = Some(() => on))
            d.status = () => if (failed) Some((NoteKind.Warning, "Not stored")) else None
            d.changed = () => {
                stored += s"$on, $refreshed refreshed"
                failed = fails
            }
        }) { d =>
            def change(): Unit = {
                storedBefore = stored.size
                click(d)
                assertEquals(onEdt(stored.size), storedBefore + 1)
            }
            refreshed = 0
            change()
            assertEquals(stored.last, "true, 1 refreshed")
            assert(d.shows("Option"))
            assertEquals(refreshed, 1)
            // The store fails: told at once
            fails = true
            change()
            assertEquals(stored.last, "false, 2 refreshed")
            assertEquals(refreshed, 3)
            assert(d.shows("Not stored"))
            // Stored again: the warning ends
            fails = false
            change()
            assert(!d.shows("Not stored"))
            // Closed before: stored then, once
            storedBefore = stored.size
            onEdt {
                d.components.collectFirst { case s: ToggleSwitch => s }.get.doClick()
                d.d.close()
                assertEquals(stored.size, storedBefore + 1)
            }
            assertEquals(onEdt(stored.size), storedBefore + 1)
        }
    }

    // Clicked before the repaint (e.g. both clicks made while the dialog was busy): the change is not
    // lost by the Reload. A number waiting to be stored is dropped, as without a change before it.
    test("a change is stored before a Reload that follows it at once") {
        stored.clear()
        var on = false
        withDialog(identity)(d => {
            val page = d.addPage("Page")
            page.addCheck("Switch", () => on, on = _)
            page.addNumber("Number", 10, 500, () => 120, _ => ())
            d.changed = () => stored += s"stored $on"
            d.addPropertiesButton("Reload", () => stored += "reload", dropPending = true)
        }) { d =>
            def reload(): Unit = d.components.collectFirst { case b: JButton if b.getText == "Reload" => b }.get.doClick()
            onEdt {
                d.components.collectFirst { case s: ToggleSwitch => s }.get.doClick()
                reload()
            }
            assertEquals(onEdt(stored.toSeq), Seq("stored true", "reload"))
            onEdt {
                d.spinner.setValue(200)
                reload()
            }
            Thread.sleep(400)
            assertEquals(onEdt(stored.toSeq), Seq("stored true", "reload", "reload"))
        }
    }

    // Told to the dialog, which ends the tooltip shown: it would stay over what is hidden
    test("a page tells when a card, or the choice in one, is hidden") {
        var mode = true
        var sound = true
        var page: SettingsPage = null
        withDialog(identity)(d => {
            page = d.addPage("Page")
            page.addCheckComboBox("Sound", () => sound, sound = _, "Kind", Seq("a" -> "Ratchet"), _ == "a", _ => ())
            page.addCheck("Option", () => true, _ => (), shownIf = Some(() => mode))
        }) { d =>
            val switch = onEdt(d.components.collectFirst { case s: ToggleSwitch => s }.get)
            // Before the dialog is refreshed
            def hides: Boolean = onEdt {
                switch.setSelected(sound)
                page.showUsed()
            }
            assert(!hides)
            sound = false
            assert(hides)
            assert(!hides)
            sound = true
            assert(!hides)
            mode = false
            assert(hides)
        }
    }

    // Refreshed with its texts once (not in the language before first), then stored
    test("a change of the language is shown once, then stored, also when closed before") {
        var ja = false
        var refreshed = 0
        stored.clear()
        withDialog(s => if (ja) s"ja:$s" else s)(d => {
            d.addPage("Page").addCheck("Japanese", () => { refreshed += 1; ja }, b => {
                ja = b
                d.retextLater()
            })
            d.changed = () => stored += s"$ja, $refreshed refreshed"
        }) { d =>
            refreshed = 0
            storedBefore = 0
            click(d)
            // The texts set, then stored
            onEdt(())
            assertEquals(onEdt(stored.toSeq), Seq("true, 1 refreshed"))
            assert(d.shows("ja:Japanese"))
            onEdt {
                d.components.collectFirst { case s: ToggleSwitch => s }.get.doClick()
                d.d.close()
                assertEquals(stored.size, 2)
            }
            assert(stored.last.startsWith("false"))
            onEdt(())
            assertEquals(onEdt(stored.size), 2)
        }
    }
}
