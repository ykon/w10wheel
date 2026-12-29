package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The dialog of the open windows (OpenWindowsDialog): its filter, and the entry of the window
// chosen shown under the list. The dialog is built, not shown: the keys of the list are its actions
// (those of its keys in the look and feel), run on the event dispatch thread.

import java.awt.event.ActionEvent
import javax.swing.{ JComponent, JScrollPane, JTable, KeyStroke, SwingUtilities }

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

    private def entry(d: OpenWindowsDialog.Parts): String = onEdt(d.entry.getText)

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

    test("Enter chooses only the windows the filter shows") {
        val windows = Seq(window("Google Chrome"), window("Notepad"))
        withDialog(windows) { d =>
            typeFilter(d, "Google")
            press(d, "ctrl HOME")
            assertEquals(selectedTitles(d), Seq("Google Chrome"))

            // The window selected filtered out: none chosen, the dialog still open
            typeFilter(d, "Notepad")
            onEdt(d.dialog.getRootPane.getDefaultButton.doClick())
            assertEquals(d.chosen(), Seq.empty[String])
            assert(onEdt(d.dialog.isDisplayable))
            assertEquals(selectedTitles(d), Seq.empty[String])
        }
        // Both selected, one filtered out: the other chosen
        withDialog(windows) { d =>
            press(d, "ctrl HOME")
            press(d, "shift DOWN")
            assertEquals(selectedTitles(d), Seq("Google Chrome", "Notepad"))
            typeFilter(d, "Google")
            onEdt(d.dialog.getRootPane.getDefaultButton.doClick())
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

    // The mouse not moved: another window under it
    test("the tooltip of a window ends when the list scrolls by a key, or changes by the filter") {
        withDialog((1 to 100).map(i => window(s"window $i"))) { d =>
            // To be shown without waiting for its end
            onEdt(d.dialog.setModalityType(java.awt.Dialog.ModalityType.MODELESS))
            def key(name: String): Unit = {
                val action = d.table.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(KeyStroke.getKeyStroke(name))
                d.table.getActionMap.get(action).actionPerformed(new ActionEvent(d.table, ActionEvent.ACTION_PERFORMED, ""))
            }
            def scrolls(name: String): Unit = {
                val before = d.table.getVisibleRect.y
                key(name)
                assertNotEquals(d.table.getVisibleRect.y, before)
            }
            ToolTips.assertEnds(d.dialog, d.table)(scrolls("ctrl END"))
            // Not shown yet: it would be that of the window that was under the mouse
            ToolTips.assertNotShownAfter(d.dialog, d.table)(scrolls("ctrl HOME"))
            ToolTips.assertEnds(d.dialog, d.table)(d.filter.setText("window 1"))
            ToolTips.assertNotShownAfter(d.dialog, d.table)(d.filter.setText("window 2"))
        }
    }

    test("the list is lower only if the dialog would be higher than the working area") {
        def heights(available: Int): (Int, Int) = onEdt {
            val d = OpenWindowsDialog.build(null, identity, "Test", () => Seq.empty, _ => None, _ => available)
            try (d.dialog.getHeight, SwingUtilities.getAncestorOfClass(classOf[JScrollPane], d.table).getHeight)
            finally d.dialog.dispose()
        }
        val (full, list) = heights(10000)
        assertEquals(heights(full), (full, list))
        assertEquals(heights(full - 50), (full - 50, list - 50))
    }
}
