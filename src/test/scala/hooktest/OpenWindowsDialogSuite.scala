package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The dialog of the open windows (OpenWindowsDialog): its filter, and the entry of the window
// chosen shown under the list. The dialog is built, not shown: the keys of the list are its actions
// (those of its keys in the look and feel), run on the event dispatch thread.

import java.awt.event.ActionEvent
import javax.swing.{ JComponent, JTable, KeyStroke, SwingUtilities }

class OpenWindowsDialogSuite extends munit.FunSuite {
    private def window(title: String): Apps.OpenWindow = {
        val name = title.replace(" ", "")
        Apps.OpenWindow(title, s"C:\\W10WheelTests\\$name.exe", s"$name.exe")
    }

    private def onEdt[A](f: => A): A = {
        var res: Option[A] = None
        SwingUtilities.invokeAndWait(() => res = Some(f))
        res.get
    }

    private def rowCount(d: OpenWindowsDialog.Parts): Int = onEdt(d.table.getRowCount)

    // Until the list has count rows (listed on a thread of its own)
    private def waitListed(d: OpenWindowsDialog.Parts, count: Int): Unit = {
        val until = System.nanoTime() + 10_000_000_000L
        while (rowCount(d) != count && System.nanoTime() < until)
            Thread.sleep(10)
        assertEquals(rowCount(d), count)
    }

    // The dialog built, its windows given by listWindows (first: count)
    private def withListing(listWindows: () => Seq[Apps.OpenWindow], count: Int)(test: OpenWindowsDialog.Parts => Unit): Unit = {
        val d = onEdt(OpenWindowsDialog.build(null, identity, "Test", listWindows, _ => None))
        try {
            onEdt(d.load())
            waitListed(d, count)
            test(d)
        }
        finally onEdt(d.dialog.dispose())
    }

    private def withDialog(windows: Seq[Apps.OpenWindow])(test: OpenWindowsDialog.Parts => Unit): Unit =
        withListing(() => windows, windows.length)(test)

    // A key of the list (e.g. "shift DOWN"): its action run
    private def press(d: OpenWindowsDialog.Parts, key: String, times: Int = 1): Unit = onEdt {
        val t: JTable = d.table
        val name = t.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(KeyStroke.getKeyStroke(key))
        assert(name != null, s"no action for $key")
        for (_ <- 1 to times)
            t.getActionMap.get(name).actionPerformed(new ActionEvent(t, ActionEvent.ACTION_PERFORMED, ""))
    }

    private def typeFilter(d: OpenWindowsDialog.Parts, text: String): Unit = onEdt(d.filter.setText(text))

    private def selectedTitles(d: OpenWindowsDialog.Parts): Seq[String] =
        onEdt(d.table.getSelectedRows.toSeq.map(r => d.table.getValueAt(r, 0).toString))

    // The title of the window with the focus (the lead)
    private def focused(d: OpenWindowsDialog.Parts): String = onEdt {
        val lead = d.table.getSelectionModel.getLeadSelectionIndex
        if (lead < 0) "" else d.table.getValueAt(lead, 0).toString
    }

    private def focusedInView(d: OpenWindowsDialog.Parts): Boolean = onEdt {
        val lead = d.table.getSelectionModel.getLeadSelectionIndex
        lead >= 0 && d.table.getVisibleRect.intersects(d.table.getCellRect(lead, 0, true))
    }

    private def entry(d: OpenWindowsDialog.Parts): String = onEdt(d.entry.getText)

    // Every other one kept by the filter "keep", more than the list shows
    private val many = (1 to 95).map(i => window(f"${if (i % 2 == 1) "keep" else "drop"} $i%02d"))

    test("the filter keeps a window by its title, program or entry, in any case") {
        val w = Apps.OpenWindow("The Scala Programming Language - Mozilla Firefox",
            "C:\\Program Files\\Mozilla Firefox\\firefox.exe", "firefox.exe")
        val app = Apps.OpenWindow("Calculator", "aumid:Microsoft.WindowsCalculator_8wekyb3d8bbwe!App", "Calculator")
        def kept(filter: String) = Seq(w, app).filter(OpenWindowsDialog.windowMatches(filter, _)).map(_.title)
        assertEquals(kept(""), Seq(w.title, app.title))
        assertEquals(kept("   "), Seq(w.title, app.title))
        // In any case, trimmed
        assertEquals(kept(" SCALA "), Seq(w.title))
        // An ideographic space (typed with an IME) stripped too
        assertEquals(kept("　scala　"), Seq(w.title))
        assertEquals(kept("FireFox.EXE"), Seq(w.title))
        // The entry: a folder of the path, the AUMID
        assertEquals(kept("program files\\mozilla"), Seq(w.title))
        assertEquals(kept("8wekyb3d8bbwe"), Seq(app.title))
        assertEquals(kept("notepad"), Seq.empty[String])
    }

    test("a path too long is cut in its middle, its file name kept") {
        val path = "C:\\Program Files\\Mozilla Firefox\\firefox.exe"
        def fit(text: String, width: Int) = OpenWindowsDialog.ellipsizePath(text, width, _.length)
        assertEquals(fit(path, path.length), path)
        assertEquals(fit(path, 30), "C:\\Program File...\\firefox.exe")
        // The file name too long: cut at the end
        assertEquals(fit(path, 14), "C:\\Program ...")
        assertEquals(fit("aumid:Microsoft.WindowsCalculator_8wekyb3d8bbwe!App", 15), "aumid:Micros...")
        // Not in a surrogate pair
        assertEquals(fit("ab\uD83D\uDE00cdef", 6), "ab...")
        assertEquals(fit("abc", 2), "...")
        // Nothing: nothing, with no width
        assertEquals(fit("", -1), "")
    }

    test("the program's column is as wide as its header before the windows are found") {
        val d = onEdt(OpenWindowsDialog.build(null, identity, "Test", () => Seq.empty, _ => None))
        try {
            val (program, half) = onEdt {
                val scroll = SwingUtilities.getAncestorOfClass(classOf[javax.swing.JScrollPane], d.table)
                    .asInstanceOf[javax.swing.JScrollPane]
                (d.table.getColumnModel.getColumn(1).getWidth, scroll.getViewport.getExtentSize.width / 2)
            }
            assert(program > 0 && program < half, s"program: $program, half of the list: $half")
        }
        finally onEdt(d.dialog.dispose())
    }

    test("a Shift selection goes on from its start after the filter changes") {
        withDialog(Seq(window("keep a"), window("keep b"), window("keep c"), window("drop x"), window("keep d"))) { d =>
            press(d, "ctrl HOME")
            press(d, "shift DOWN", 2)
            assertEquals(selectedTitles(d), Seq("keep a", "keep b", "keep c"))

            // The windows selected all kept
            typeFilter(d, "keep")
            assertEquals(selectedTitles(d), Seq("keep a", "keep b", "keep c"))

            press(d, "shift DOWN")
            assertEquals(selectedTitles(d), Seq("keep a", "keep b", "keep c", "keep d"))
        }
    }

    test("the window with the focus stays in view after the filter changes") {
        withDialog(many) { d =>
            press(d, "ctrl END")
            assertEquals(focused(d), "keep 95")
            assert(focusedInView(d))

            typeFilter(d, "keep")
            assertEquals(selectedTitles(d), Seq("keep 95"))
            assertEquals(focused(d), "keep 95")
            assert(focusedInView(d))
        }
    }

    test("the focus goes to the window selected when its own window is filtered out") {
        withDialog(many) { d =>
            press(d, "ctrl END")
            // The focus alone moved to a window the filter drops
            press(d, "ctrl UP")
            assertEquals(focused(d), "drop 94")
            assertEquals(selectedTitles(d), Seq("keep 95"))

            typeFilter(d, "keep")
            assertEquals(focused(d), "keep 95")
            assert(focusedInView(d))

            // Shift goes on from the window selected (the last): nothing more selected
            press(d, "shift DOWN")
            assertEquals(selectedTitles(d), Seq("keep 95"))
        }
    }

    test("the focus goes to the start of the selection when its own window is filtered out") {
        withDialog(many) { d =>
            // The first and the last selected, the last added (Ctrl+Space): the selection starts
            // from it
            press(d, "ctrl HOME")
            press(d, "ctrl DOWN", 94)
            press(d, "ctrl SPACE")
            assertEquals(selectedTitles(d), Seq("keep 01", "keep 95"))
            // The focus alone moved to a window the filter drops
            press(d, "ctrl UP")
            assertEquals(focused(d), "drop 94")

            typeFilter(d, "keep")
            assertEquals(selectedTitles(d), Seq("keep 01", "keep 95"))
            assertEquals(focused(d), "keep 95")

            // Shift goes on from it: the window above it added, the others not selected any more
            press(d, "shift UP")
            assertEquals(selectedTitles(d), Seq("keep 93", "keep 95"))
        }
    }

    test("a window filtered out is not selected again when it is shown again") {
        withDialog(many) { d =>
            press(d, "ctrl HOME")
            press(d, "shift DOWN")
            assertEquals(selectedTitles(d), Seq("keep 01", "drop 02"))

            typeFilter(d, "keep")
            assertEquals(selectedTitles(d), Seq("keep 01"))
            typeFilter(d, "")
            assertEquals(rowCount(d), many.length)
            assertEquals(selectedTitles(d), Seq("keep 01"))
        }
    }

    test("a window selected stays selected when a part of the filter is replaced") {
        val windows = Seq(window("Google Chrome"), window("Notepad"), window("Google Earth"))
        withDialog(windows) { d =>
            typeFilter(d, "Google")
            assertEquals(rowCount(d), 2)
            press(d, "ctrl HOME")
            assertEquals(selectedTitles(d), Seq("Google Chrome"))

            // The l typed over with an L: removed, then inserted (no window kept by "Googe")
            onEdt {
                d.filter.select(4, 5)
                d.filter.replaceSelection("L")
            }
            assertEquals(onEdt(d.filter.getText), "GoogLe")
            assertEquals(rowCount(d), 2)
            assertEquals(selectedTitles(d), Seq("Google Chrome"))
            assertEquals(entry(d), windows(0).entry)
        }
    }

    test("Enter right after the filter is replaced chooses the windows it shows") {
        val windows = Seq(window("Google Chrome"), window("Notepad"))
        def selectChrome(d: OpenWindowsDialog.Parts): Unit = {
            typeFilter(d, "Google")
            press(d, "ctrl HOME")
            assertEquals(selectedTitles(d), Seq("Google Chrome"))
        }
        // Enter (the default button) handled before the list is made again (posted)
        def replaceAndEnter(d: OpenWindowsDialog.Parts, start: Int, end: Int, text: String): Unit = onEdt {
            d.filter.select(start, end)
            d.filter.replaceSelection(text)
            d.dialog.getRootPane.getDefaultButton.doClick()
        }

        // The window selected filtered out: none chosen, the dialog still open
        withDialog(windows) { d =>
            selectChrome(d)
            replaceAndEnter(d, 0, 6, "Notepad")
            assertEquals(d.chosen(), Seq.empty[String])
            assert(onEdt(d.dialog.isDisplayable))
            assertEquals(selectedTitles(d), Seq.empty[String])
        }
        // The window selected still shown: chosen
        withDialog(windows) { d =>
            selectChrome(d)
            replaceAndEnter(d, 4, 5, "L")
            assertEquals(d.chosen(), Seq(windows(0).entry))
        }
    }

    test("the entry shown is of the window the focus has moved to") {
        val windows = Seq(window("first"), window("second"), window("third"))
        withDialog(windows) { d =>
            assertEquals(entry(d), "")
            press(d, "ctrl HOME")
            assertEquals(entry(d), windows(0).entry)

            // The selection grown by Shift: the window the focus went to
            press(d, "shift DOWN")
            assertEquals(selectedTitles(d), Seq("first", "second"))
            assertEquals(entry(d), windows(1).entry)

            // The focus moved by Ctrl, the selection kept: the selected window with the focus
            press(d, "ctrl UP")
            assertEquals(selectedTitles(d), Seq("first", "second"))
            assertEquals(entry(d), windows(0).entry)

            // The focus on a window not selected: the first selected
            press(d, "ctrl DOWN", 2)
            assertEquals(focused(d), "third")
            assertEquals(entry(d), windows(0).entry)

            // All filtered out: none
            typeFilter(d, "nothing")
            assertEquals(entry(d), "")
        }
    }

    test("Refresh with fewer windows than those selected before") {
        val first = (1 to 5).map(i => window(s"first $i"))
        val second = Seq(window("second 1"), window("second 2"))
        @volatile var listings = 0
        def listWindows(): Seq[Apps.OpenWindow] = {
            listings += 1
            if (listings == 1) first else second
        }
        withListing(() => listWindows(), first.length) { d =>
            press(d, "ctrl END")
            press(d, "shift UP")
            assertEquals(selectedTitles(d), Seq("first 4", "first 5"))

            onEdt(d.refresh.doClick())
            waitListed(d, second.length)
            assertEquals(selectedTitles(d), Seq.empty[String])
            assertEquals(entry(d), "")
        }
    }
}
