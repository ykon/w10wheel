package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The search of the settings dialog (SettingsDialog), as W10Wheel.NET tests it
// (SettingsDialogTests.fs). The dialog is built and laid out, not shown: the text of its search box
// set in code, on the event dispatch thread.

import java.awt.{ Component, Container, Dimension, Rectangle, Window }
import java.awt.event.{ ActionEvent, FocusEvent, InputEvent, InputMethodEvent, KeyEvent, MouseEvent, MouseWheelEvent }
import java.awt.font.TextHitInfo
import java.nio.file.Files
import java.text.AttributedString
import javax.swing._
import javax.swing.event.{ ListDataEvent, ListDataListener }

import com.formdev.flatlaf.{ FlatClientProperties, FlatLaf, FlatLightLaf }
import com.formdev.flatlaf.util.UIScale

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
        def slider: NumberSlider = components.collectFirst { case s: NumberSlider => s }.get
    }

    private def withDialog(conv: String => String)(make: SettingsDialog => Unit)(test: Dialog => Unit): Unit =
        withDialogOf({
            val d = new SettingsDialog(conv)
            make(d)
            d
        })(test)

    // make: on the event dispatch thread
    private def withDialogOf(make: => SettingsDialog)(test: Dialog => Unit): Unit = {
        val dialog = onEdt {
            val d = make
            d.frame.addNotify()
            d.frame.setSize(new Dimension(940, 700))
            d.retext()
            d.frame.validate()
            new Dialog(d)
        }
        try test(dialog)
        finally onEdt {
            // Closed first: a number changed is stored then, not by its timer after the test (dispose does
            // not stop it), e.g. in a properties file the test has deleted
            try dialog.d.close()
            finally dialog.d.frame.dispose()
        }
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

    // To hear the notch sound again
    test("the current choice chosen again is set again, not by a refresh") {
        var kind = "a"
        val set = scala.collection.mutable.ArrayBuffer.empty[String]
        withDialog(identity)(_.addPage("Page").addCheckComboBox("Sound", () => true, _ => (), "Kind",
                Seq("a" -> "Ratchet", "b" -> "Click"), _ == kind, id => { kind = id; set += id })) { d =>
            val box = onEdt(d.components.collectFirst { case c: JComboBox[?] => c }.get)
            for (i <- Seq(0, 1, 1)) onEdt(box.setSelectedIndex(i))
            refresh(d)
            assertEquals(set.toSeq, Seq("a", "b", "b"))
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

    private def withToolTips(test: Dialog => Unit): Unit =
        withDialog(identity)(d => {
            val page = d.addPage("Page")
            // Higher than the dialog
            for (i <- 1 to 30) page.addCheck(s"Setting $i", () => false, _ => (), key = Some(s"setting$i"))
            d.addPage("Other")
        })(test)

    private def withToolTip(d: Dialog): JComponent =
        d.components.collectFirst { case s: ToggleSwitch => s }.get

    // By the keyboard: the mouse does not leave the setting
    test("the tooltip of a setting ends when another page is chosen by a key") {
        withToolTips { d =>
            ToolTips.assertEnds(d.d.frame, withToolTip(d)) {
                d.nav.getActionMap.get("selectNextRow").actionPerformed(new ActionEvent(d.nav, ActionEvent.ACTION_PERFORMED, ""))
                assertEquals(d.nav.getSelectedIndex, 1)
            }
        }
    }

    test("the tooltip of a setting ends when another page is selected (About from the tray menu)") {
        withToolTips { d => ToolTips.assertEnds(d.d.frame, withToolTip(d))(d.d.selectPage("Other")) }
    }

    // Also by the wheel, the mouse not moved
    test("the tooltip of a setting ends when its page scrolls") {
        withToolTips { d =>
            def scrolls(name: String): Unit = {
                val scroll = SwingUtilities.getAncestorOfClass(classOf[JScrollPane], withToolTip(d)).asInstanceOf[JScrollPane]
                val before = scroll.getVerticalScrollBar.getValue
                scroll.getActionMap.get(name).actionPerformed(new ActionEvent(scroll, ActionEvent.ACTION_PERFORMED, ""))
                assertNotEquals(scroll.getVerticalScrollBar.getValue, before)
            }
            ToolTips.assertEnds(d.d.frame, withToolTip(d))(scrolls("scrollDown"))
            // Not shown yet
            ToolTips.assertNotShownAfter(d.d.frame, withToolTip(d))(scrolls("scrollUp"))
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

    // The slider (NumberSlider): what the mouse, the wheel and the keys do, given to it as Swing does
    // (the cursor and the keyboard are the user's). On the event dispatch thread.

    private def mouse(s: JSlider, id: Int, x: Int): Unit = {
        val held = if (id == MouseEvent.MOUSE_RELEASED) 0 else InputEvent.BUTTON1_DOWN_MASK
        val button = if (id == MouseEvent.MOUSE_DRAGGED) MouseEvent.NOBUTTON else MouseEvent.BUTTON1
        s.dispatchEvent(new MouseEvent(s, id, 0, held, x, s.getHeight / 2, 1, false, button))
    }
    private def press(s: JSlider, x: Int): Unit = mouse(s, MouseEvent.MOUSE_PRESSED, x)
    private def drag(s: JSlider, x: Int): Unit = mouse(s, MouseEvent.MOUSE_DRAGGED, x)
    private def release(s: JSlider, x: Int): Unit = mouse(s, MouseEvent.MOUSE_RELEASED, x)

    // Turned up by notches (a part of one: a precise wheel), over it
    private def wheel(s: JSlider, notches: Double): Unit =
        s.dispatchEvent(new MouseWheelEvent(s, MouseEvent.MOUSE_WHEEL, 0, 0, s.getWidth / 2, s.getHeight / 2, 0, 0, 0,
                                            false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, -notches.toInt, -notches))

    // As when it gets or loses the focus (the dialog is not shown: it cannot have it)
    private def focus(s: JSlider, gained: Boolean): Unit = {
        val e = new FocusEvent(s, if (gained) FocusEvent.FOCUS_GAINED else FocusEvent.FOCUS_LOST)
        s.getFocusListeners.foreach(l => if (gained) l.focusGained(e) else l.focusLost(e))
    }

    private def key(s: JSlider, name: String): Unit = {
        val action = s.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(name))
        s.getActionMap.get(action).actionPerformed(new ActionEvent(s, ActionEvent.ACTION_PERFORMED, ""))
    }

    // Where the middle of the thumb is for a number: between those next to the ends, whose places
    // go on to the edges
    private def thumbAt(s: JSlider, n: Int): Int = {
        val ui = s.getUI.asInstanceOf[javax.swing.plaf.basic.BasicSliderUI]
        def middle(v: Int): Double = {
            val xs = (0 until s.getWidth).filter(x => ui.valueForXPosition(x) == v)
            (xs.head + xs.last) / 2.0
        }
        val (low, up) = (s.getMinimum + 1, s.getMaximum - 1)
        Math.round(middle(low) + (middle(up) - middle(low)) * (n - low) / (up - low)).toInt
    }

    private val chosen = scala.collection.mutable.ArrayBuffer.empty[Int]
    private val numbers = scala.collection.mutable.ArrayBuffer.empty[Int]

    // A page with the slider of a number from 1 to up: the numbers set by the user and those chosen
    private def withSlider(up: Int, first: Int)(test: (Dialog, NumberSlider) => Unit): Unit = {
        var number = first
        chosen.clear()
        numbers.clear()
        withDialog(identity)(_.addPage("Page").addSlider("Volume", 1, up, () => number, n => {
            number = n
            numbers += n
        }, chosen = () => chosen += number, tip = Some("Explanation"), key = Some("volume"))) { d =>
            test(d, onEdt(d.slider))
        }
    }

    private def take(values: scala.collection.mutable.ArrayBuffer[Int]): Seq[Int] = {
        val res = values.toList
        values.clear()
        res
    }

    test("the thumb of a slider goes to the mouse, the number chosen told once at the end of a drag") {
        withSlider(10, 5) { (d, s) =>
            onEdt {
                assertEquals(s.getValue, 5)
                // Shown and refreshed: nothing set nor chosen
                assertEquals((take(numbers), take(chosen)), (Nil, Nil))
                // Pressed: at once, not a step toward it. Dragged, also out of the slider: to its ends.
                press(s, thumbAt(s, 9))
                assertEquals(s.getValue, 9)
                for (x <- Seq(thumbAt(s, 3), thumbAt(s, 3) + 1, s.getWidth + 500, -500)) drag(s, x)
                // Each number set once, at once; none chosen yet
                assertEquals((take(numbers), take(chosen)), (Seq(9, 3, 10, 1), Nil))
                release(s, -500)
                assertEquals((take(numbers), take(chosen)), (Nil, Seq(1)))
            }
            assert(d.shows("1"))
        }
    }

    // Pressed on its thumb, it is held there: a click to hear the volume does not change it
    test("a click on the thumb of a slider keeps its number") {
        withSlider(100, 50) { (d, s) =>
            onEdt {
                for (n <- 1 to 100; on <- Seq(-5, 0, 5)) {
                    s.setValue(n)
                    val x = thumbAt(s, n) + on
                    take(numbers)
                    take(chosen)
                    press(s, x)
                    release(s, x)
                    assertEquals((take(numbers), take(chosen)), (Nil, Seq(n)), s"$n clicked $on from its middle")
                }
            }
        }
    }

    test("the keys of a slider set its number") {
        withSlider(10, 5) { (d, s) =>
            onEdt {
                for (name <- Seq("RIGHT", "UP", "LEFT", "DOWN", "PAGE_UP", "PAGE_DOWN", "END", "RIGHT", "HOME")) key(s, name)
                // Not further than the end
                assertEquals(take(numbers), Seq(6, 7, 6, 5, 7, 5, 10, 1))
                assertEquals(take(chosen), Seq(6, 7, 6, 5, 7, 5, 10, 1))
            }
        }
        withSlider(100, 50) { (d, s) =>
            onEdt {
                for (name <- Seq("PAGE_UP", "PAGE_DOWN")) key(s, name)
                assertEquals(take(numbers), Seq(60, 50))
            }
        }
    }

    // The wheel turned over it without the focus is for the page: the setting is not changed in passing
    test("the wheel moves a slider with the focus only, else it scrolls the page") {
        var number = 5
        withDialog(identity)(d => {
            val page = d.addPage("Page")
            page.addCheckSlider("Inertia", () => true, _ => (), "Strength", 1, 10, () => number, number = _)
            // Higher than the dialog
            for (i <- 1 to 30) page.addCheck(s"Setting $i", () => false, _ => (), tip = Some("Explanation"))
        }) { d =>
            onEdt {
                val s = d.slider
                val bar = SwingUtilities.getAncestorOfClass(classOf[JScrollPane], s).asInstanceOf[JScrollPane].getVerticalScrollBar
                wheel(s, -1)
                assertEquals(number, 5)
                val scrolled = bar.getValue
                assert(scrolled > 0)
                focus(s, gained = true)
                // A step a notch, also a notch in parts
                for ((notches, expected) <- Seq((1.0, 6), (2.0, 8), (-1.0, 7), (1.0 / 3, 7), (1.0 / 3, 7), (1.0 / 3, 8),
                                                (10.0, 10), (1.0, 10), (-1.0, 9))) {
                    wheel(s, notches)
                    assertEquals(number, expected, s"$notches")
                }
                assertEquals(bar.getValue, scrolled)
                focus(s, gained = false)
                wheel(s, -1)
                assertEquals(number, 9)
                assert(bar.getValue > scrolled)
            }
        }
    }

    // Stored once, a little after the last change (a drag changes it many times)
    test("a number set with a slider is shown at once and stored a little later") {
        var number = 5
        var on = true
        stored.clear()
        withDialog(identity)(d => {
            d.addPage("Page").addCheckSlider("Inertia", () => on, _ => (), "Strength", 1, 10, () => number, number = _,
                                             key = Some("strength"))
            d.changed = () => stored += s"stored $number"
        }) { d =>
            val s = onEdt(d.slider)
            assert(d.shows("5"))
            assertEquals(onEdt(s.getAccessibleContext.getAccessibleName), "Strength")
            onEdt {
                for (n <- 6 to 8) s.setValue(n)
                assertEquals(number, 8)
                assertEquals(stored.toSeq, Nil)
            }
            assert(d.shows("8"))
            Thread.sleep(600)
            assertEquals(onEdt(stored.toSeq), Seq("stored 8"))
            // A change of the setting elsewhere (e.g. Reload): shown, not set again
            number = 2
            refresh(d)
            assertEquals(onEdt(s.getValue), 2)
            assert(d.shows("2"))
            // Closed before it is stored: stored then
            onEdt {
                s.setValue(4)
                d.d.close()
                assertEquals(stored.toSeq, Seq("stored 8", "stored 4"))
            }
            // Turned off: the slider not shown; looked for, it is there: disabled
            on = false
            refresh(d)
            assert(!d.shows("Strength"))
            assert(!d.shows("4"))
            assertEquals(number, 4)
            d.search("strength")
            assert(d.shows("Strength"))
            assert(d.shows("4"))
            assert(!onEdt(s.isEnabled))
        }
    }

    test("the number of a slider has the name of its setting too") {
        withSlider(100, 50) { (d, s) =>
            val number = onEdt(d.components.collectFirst { case l: NumberLabel => l }.get)
            assertEquals(onEdt((number.getToolTipText, s.getToolTipText)), ("volume", "volume"))
            assertEquals(onEdt(s.getAccessibleContext.getAccessibleName), "Volume")
        }
    }

    // As wide with a digit as with three
    test("the number of a slider does not move what is beside it") {
        withSlider(100, 1) { (d, s) =>
            def bounds: Seq[java.awt.Rectangle] = onEdt {
                d.d.frame.validate()
                d.components.filter(c => c.isInstanceOf[NumberSlider] || c.isInstanceOf[NumberLabel] || c.isInstanceOf[WrapLabel])
                    .map(c => SwingUtilities.convertRectangle(c.getParent, c.getBounds, d.d.frame))
            }
            val before = bounds
            for (n <- Seq(10, 100)) {
                onEdt(s.setValue(n))
                assert(d.shows(n.toString))
                assertEquals(bounds, before)
            }
        }
    }

    // The slider of a speed: from 10 to 200 by 10, in percent. A speed between the steps (set in the
    // file) is kept until it is moved.
    private def withSpeedSlider(first: Int)(test: (Dialog, NumberSlider) => Unit): Unit = {
        var number = first
        chosen.clear()
        numbers.clear()
        withDialog(identity)(_.addPage("Page").addSlider("Speed", 10, 200, () => number, n => {
            number = n
            numbers += n
        }, step = 10, unit = "%", chosen = () => chosen += number)) { d =>
            test(d, onEdt(d.slider))
        }
    }

    test("the keys and the wheel move a slider by its step, also from between two") {
        for ((name, expected) <- Seq("RIGHT" -> 85, "UP" -> 85, "LEFT" -> 65, "DOWN" -> 65, "PAGE_UP" -> 95,
                                     "PAGE_DOWN" -> 55, "HOME" -> 10, "END" -> 200))
            withSpeedSlider(75) { (d, s) =>
                assert(d.shows("75%"))
                onEdt(key(s, name))
                assertEquals(take(numbers), Seq(expected), name)
                assert(d.shows(s"$expected%"), name)
            }
        withSpeedSlider(75) { (d, s) =>
            onEdt {
                focus(s, gained = true)
                for (notches <- Seq(1.0, -2.0, 25.0, -50.0)) wheel(s, notches)
                assertEquals(take(numbers), Seq(85, 65, 200, 10))
            }
        }
    }

    // As thumbAt, of a slider with more numbers than places: the place of the nearest one
    private def placeOf(s: JSlider, n: Int): Int = {
        val ui = s.getUI.asInstanceOf[javax.swing.plaf.basic.BasicSliderUI]
        (0 until s.getWidth).minBy(x => Math.abs(ui.valueForXPosition(x) - n))
    }

    test("the mouse sets a slider to its steps, a click on the thumb leaves a number between two") {
        withSpeedSlider(75) { (d, s) =>
            onEdt {
                // Pressed on the thumb and released, the mouse moved up or down only: nothing set
                for (on <- Seq(-5, 0, 5)) {
                    val x = placeOf(s, 75) + on
                    press(s, x)
                    drag(s, x)
                    drag(s, x)
                    release(s, x)
                    assertEquals((s.getValue, take(numbers), take(chosen)), (75, Nil, Seq(75)), s"$on from its middle")
                }
                // Pressed beside the thumb: to the nearest step. Dragged: to the steps.
                press(s, placeOf(s, 163))
                assertEquals(s.getValue, 160)
                for (x <- s.getWidth + 500 to -500 by -3) drag(s, x)
                release(s, -500)
                val set = take(numbers)
                assertEquals(set, 160 +: (200 to 10 by -10))
                assertEquals(take(chosen), Seq(10))
            }
        }
        // Dragged by the thumb: to the steps, back at the place of the press too
        withSpeedSlider(75) { (d, s) =>
            onEdt {
                val x = placeOf(s, 75)
                press(s, x)
                drag(s, x + 40)
                assert(s.getValue > 100 && s.getValue % 10 == 0, s.getValue)
                drag(s, x)
                assert(Set(70, 80)(s.getValue), s.getValue)
                release(s, x)
                // The keys are not of the mouse: by a step from any number
                s.setValue(75)
                key(s, "RIGHT")
                assertEquals(s.getValue, 85)
            }
        }
    }

    test("the number of a slider is as wide with any number, its unit too") {
        withSpeedSlider(10) { (d, s) =>
            val widths = Seq(20, 200, 10).map { n =>
                onEdt(s.setValue(n))
                assert(d.shows(s"$n%"))
                onEdt {
                    d.d.frame.validate()
                    val l = d.components.collectFirst { case l: NumberLabel => l }.get
                    assert(l.getWidth >= l.getFontMetrics(l.getFont).stringWidth(l.getText))
                    l.getWidth
                }
            }
            assertEquals(widths.distinct.size, 1)
        }
    }

    test("the note of several settings is shown with any of them") {
        var used = true
        withDialog(identity)(d => {
            val page = d.addPage("Page")
            page.addCheck("Before", () => true, _ => ())
            for (name <- Seq("One", "Two", "Three"))
                page.addCheck(name, () => true, _ => (), shownIf = Some(() => used))
            page.addNote("The note", settings = 3)
            page.addCheck("After", () => true, _ => ())
            page.addNote("Of the page")
        }) { d =>
            val texts = Seq("Before", "One", "Two", "Three", "The note", "After", "Of the page")
            def shown = texts.filter(d.shows)
            assertEquals(shown, texts)
            for ((text, expected) <- Seq("one" -> Seq("One", "The note"), "two" -> Seq("Two", "The note"),
                                         "three" -> Seq("Three", "The note"), "before" -> Seq("Before"),
                                         "after" -> Seq("After"))) {
                d.search(text)
                assertEquals(shown, expected :+ "Of the page", text)
            }
            // The page found by its name: all of it
            for (text <- Seq("page", "")) {
                d.search(text)
                assertEquals(shown, texts, text)
            }
            // None of its settings has a use: not shown, but with one found by the search
            used = false
            refresh(d)
            assertEquals(shown, Seq("Before", "After", "Of the page"))
            d.search("two")
            assertEquals(shown, Seq("Two", "The note", "Of the page"))
        }
    }

    // The settings dialog of W10Wheel itself: its Scroll page
    test("the speeds and the reverse scrolls in the Scroll page") {
        // First: it sets the folder of the tests, or the file written would be the user's
        Harness.reset(DataID.Middle, DataID.None)
        val path = Properties.getPath(Properties.DEFAULT_DEF)
        val language = Context.getUILanguage
        def load(language: String): Unit = {
            Files.writeString(path, s"uiLanguage=$language\n")
            Context.setSelectedProperties(Properties.DEFAULT_DEF)
            Context.loadProperties
            Harness.reset(DataID.Middle, DataID.None)
        }
        load(DataID.English)
        try withDialogOf {
            val d = Context.ForTests.newSettingsDialog()
            d.selectPage("Scroll")
            d
        } { d =>
            val note = "The scroll speed and Inertial Scroll are not used while Real Wheel Mode is enabled"
            val thresholdNote = "The thresholds are not used while VH Adjuster is enabled"
            val texts = Seq("Horizontal Scroll", "Reverse Vertical Scroll", "Reverse Horizontal Scroll", "Swap Scroll (V.H)",
                            "Vertical scroll speed", "Horizontal scroll speed", "Inertial Scroll", note,
                            "Vertical scroll threshold", "Horizontal scroll threshold", thresholdNote)
            def shown = texts.filter(d.shows)
            def named[A <: JComponent](name: String)(pick: PartialFunction[Component, A]): A =
                onEdt(d.components.collect(pick).find(_.getAccessibleContext.getAccessibleName == name).get)
            val sliders = Seq("Vertical scroll speed", "Horizontal scroll speed").map(named(_) { case s: NumberSlider => s })
            def enabled = onEdt(sliders.map(_.isEnabled))
            assertEquals(shown, texts)
            // In this order
            assertEquals(onEdt {
                d.components.collect { case l: JLabel if texts.contains(l.getText) && d.isShown(l) => l }
                    .sortBy(l => SwingUtilities.convertPoint(l, 0, 0, d.d.frame).y).map(_.getText)
            }, texts)

            // The settings are set on the hook thread
            def byUser(f: => Unit): Unit = onEdt(HookThread.ForTests.asCurrent(f))
            // Each its own, the other as it was
            def speeds = (Context.getVerticalScrollSpeed, Context.getHorizontalScrollSpeed)
            assertEquals(enabled, Seq(true, true))
            for ((s, expected) <- sliders.zip(Seq((120, 100), (100, 120)))) {
                byUser(key(s, "PAGE_UP"))
                assertEquals(speeds, expected)
                byUser(key(s, "PAGE_DOWN"))
                assertEquals(speeds, (100, 100))
            }
            def reverses = (Context.isReverseVerticalScroll, Context.isReverseHorizontalScroll)
            for ((name, expected) <- Seq("Reverse Vertical Scroll" -> (true, false), "Reverse Horizontal Scroll" -> (false, true))) {
                val sw = named(name) { case t: ToggleSwitch => t }
                byUser(sw.doClick(0))
                assertEquals(reverses, expected)
                byUser(sw.doClick(0))
                assertEquals(reverses, (false, false))
            }

            // Without the horizontal scroll: not its settings, but found by the search, disabled
            Context.ForTests.setBoolean(DataID.horizontalScroll, false)
            refresh(d)
            assertEquals(shown, texts.diff(Seq("Reverse Horizontal Scroll", "Horizontal scroll speed",
                                               "Horizontal scroll threshold")))
            // Each note with the settings it is of only
            for ((text, expected) <- Seq("verticalScrollSpeed" -> Seq("Vertical scroll speed", note),
                                         "inertialScroll" -> Seq("Inertial Scroll", note),
                                         "reverseScroll" -> Seq("Reverse Vertical Scroll"),
                                         "verticalThreshold" -> Seq("Vertical scroll threshold", thresholdNote),
                                         "horizontalThreshold" -> Seq("Horizontal scroll threshold", thresholdNote),
                                         "horizontalScrollSpeed" -> Seq("Horizontal scroll speed", note))) {
                d.search(text)
                assertEquals(shown, expected, text)
            }
            assertEquals(enabled(1), false)
            d.search("reverseHorizontalScroll")
            assertEquals(shown, Seq("Reverse Horizontal Scroll"))
            val reverseH = named("Reverse Horizontal Scroll") { case t: ToggleSwitch => t }
            assert(!onEdt(reverseH.isEnabled))
            d.search("")
            Context.ForTests.setBoolean(DataID.horizontalScroll, true)

            // In Real Wheel Mode: shown, the speeds disabled, not the reverse scrolls (used in it too)
            Context.ForTests.setBoolean(DataID.realWheelMode, true)
            refresh(d)
            assertEquals(shown, texts)
            assertEquals(enabled, Seq(false, false))
            for (name <- Seq("Reverse Vertical Scroll", "Reverse Horizontal Scroll")) {
                val sw = named(name) { case t: ToggleSwitch => t }
                assert(onEdt(sw.isEnabled), name)
            }
            Context.ForTests.setBoolean(DataID.realWheelMode, false)
            refresh(d)
            assertEquals(enabled, Seq(true, true))

            // In Japanese too: each text has its translation
            for (text <- texts) assert(Locale.convLang(DataID.Japanese, text) != text, text)
        }
        finally {
            // The language as before for the other tests, and no file left: the dialog may have stored
            // the settings of this test in it (e.g. the trigger), which another test would load
            load(language)
            Files.deleteIfExists(path)
        }
    }

    private def setLaf(sizes: java.util.Map[String, String], laf: FlatLaf): Unit = onEdt {
        FlatLaf.setGlobalExtraDefaults(sizes)
        FlatLaf.setup(laf)
    }

    test("the buttons at the top do not overlap in a narrow dialog with a long name of properties") {
        val name = "A long name of the properties of the user, wider than its box"
        try {
            setLaf(Theme.sizes, new FlatLightLaf)
            for (conv <- Seq[String => String](identity, s => Locale.convLang(DataID.Japanese, s))) {
                withDialog(conv) { d =>
                    d.addPage("Page")
                    d.addPropertiesLabel("Properties")
                    d.addPropertiesComboBox(() => Seq((name, name)), _ => true, _ => ())
                    for (text <- Seq("Add", "Delete")) d.addPropertiesButton(text, () => ())
                    for (text <- Seq("Open Dir", "Reload")) d.addPropertiesButton(text, () => (), right = true)
                } { t =>
                    // The box, then the buttons: from left to right in the bar
                    def bounds(): Seq[Rectangle] = onEdt {
                        val content = t.d.frame.getContentPane
                        val shown = t.components.collect {
                            case b: JButton if Seq("Add", "Delete", "Open Dir", "Reload").map(conv).contains(b.getText) => b
                            case c: JComboBox[?] => c
                        }
                        shown.map(c => SwingUtilities.convertRectangle(c.getParent, c.getBounds, content)).sortBy(_.x)
                    }
                    def setWidth(width: Int): Unit = onEdt {
                        t.d.frame.setSize(width, 480)
                        t.d.frame.validate()
                        assertEquals(t.d.frame.getWidth, width)
                    }
                    val wide = bounds()
                    assertEquals(wide.length, 5)
                    assertEquals(wide.head.width, UIScale.scale(240))

                    // Narrower than its minimum too (as with larger texts): the box alone is narrower.
                    // Without its minimum: setSize would not go under it.
                    val minimum = onEdt(t.d.frame.getMinimumSize.width)
                    onEdt(t.d.frame.setMinimumSize(null))
                    for (width <- Seq(minimum, minimum - 60)) {
                        setWidth(width)
                        val narrow = bounds()
                        for ((a, b) <- narrow.zip(narrow.tail)) assert(a.x + a.width <= b.x, s"$width: $narrow")
                        assertEquals(narrow.tail.map(_.width), wide.tail.map(_.width))
                    }
                    setWidth(940)
                    assertEquals(bounds(), wide)
                }
            }
        }
        finally setLaf(null, new FlatLightLaf)
    }

    // As in the settings of Windows: 14 and 12 (Theme.sizes), in both themes
    test("the names and the controls are larger than the font of Windows, the explanations are not") {
        try {
            for (laf <- Seq[() => FlatLaf](() => new FlatLightLaf, () => Theme.darkLaf)) {
                setLaf(Theme.sizes, laf())
                // Not scaled by the larger font (the margins)
                assertEquals(UIScale.scale(100), Math.round(100 * UIScale.computeFontScaleFactor(UIManager.getFont("defaultFont"))))
                val normal = onEdt(UIManager.getFont("defaultFont").getSize)
                val larger = Math.round(normal * 1.17f)
                withDialog(identity) { d =>
                    val page = d.addPage("Page")
                    page.addHeading("Heading", tip = Some("Heading tip"))
                    page.addCheck("Name", () => true, _ => (), tip = Some("Explanation"))
                    page.addNumber("Number", 0, 500, () => 3, _ => ())
                    page.addButton("Button", () => (), result = Some(() => Some((NoteKind.Plain, "Result"))))
                    page.addNote("Note")
                } { t =>
                    def sizeOf(text: String): Int = onEdt(t.components.collectFirst {
                        case l: JLabel if l.getText == text => l.getFont.getSize
                        case b: JButton if b.getText == text => b.getFont.getSize
                    }.getOrElse(fail(text)))
                    for (text <- Seq("Name", "Number", "Button", "Close")) assertEquals(sizeOf(text), larger, text)
                    assertEquals(onEdt(t.nav.getFont.getSize), larger)
                    assertEquals(onEdt(t.box.getFont.getSize), larger)
                    assertEquals(onEdt(t.spinner.getEditor.asInstanceOf[JSpinner.DefaultEditor].getTextField.getFont.getSize), larger)
                    for (text <- Seq("Heading tip", "Explanation", "0 - 500", "Note")) assertEquals(sizeOf(text), normal, text)
                    assert(sizeOf("Heading") > sizeOf("Name"))
                    assertEquals(sizeOf("Result"), sizeOf("Heading"))
                }
            }
        }
        finally setLaf(null, new FlatLightLaf)
    }
}
