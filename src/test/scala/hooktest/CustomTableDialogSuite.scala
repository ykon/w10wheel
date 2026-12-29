package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The dialog of the custom accel table (CustomTableDialog), as W10Wheel.NET tests it
// (CustomTableDialogTests.fs). The dialog is built, not shown: its cells set and its buttons clicked
// in code, on the event dispatch thread.

import javax.swing.{ JScrollPane, LookAndFeel, SwingUtilities, UIManager }

import com.formdev.flatlaf.FlatLightLaf

class CustomTableDialogSuite extends munit.FunSuite {
    private def onEdt[A](f: => A): A = {
        var res: Option[A] = None
        SwingUtilities.invokeAndWait(() => res = Some(f))
        res.get
    }

    private val M5 = ("M5 (1.0 ... 4.8)", Array(1, 2, 3), Array(1.0, 1.3, 1.7))

    // As Context checks the numbers (Context.checkCustomTable)
    private def validate(t: Array[Int], m: Array[Double]): Option[String] =
        Context.checkCustomTable(t, m).map {
            case Context.CustomTableError.ThresholdsInvalid => "thresholds"
            case Context.CustomTableError.MultipliersInvalid => "multipliers"
            case Context.CustomTableError.LengthsDiffer => "lengths"
        }

    // The dialog built from initial, the test run on the event dispatch thread
    private def withDialog(initial: (Array[String], Array[String]))(test: CustomTableDialog.Parts => Unit): Unit =
        onEdt {
            val d = CustomTableDialog.build(null, identity, "Test", initial, Seq(M5), validate)
            try test(d)
            finally d.dialog.dispose()
        }

    private def setCell(d: CustomTableDialog.Parts, row: Int, col: Int, text: String): Unit =
        d.grid.setValueAt(text, row, col)

    private def table(d: CustomTableDialog.Parts): Option[(List[Int], List[Double])] =
        d.table().map { case (t, m) => (t.toList, m.toList) }

    test("the table is read from the rows, an empty row skipped") {
        withDialog((Array("1", "10", ""), Array("1.0", "2.5", ""))) { d =>
            assertEquals(d.rowCount(), 3)
            assertEquals(d.error(), "")
            assertEquals(table(d), Some((List(1, 10), List(1.0, 2.5))))
        }
    }

    test("the numbers of an invalid table are shown, with why") {
        // As read from a file: more thresholds than multipliers, not ascending
        withDialog((Array("5", "1", "x"), Array("1.0", "2.0"))) { d =>
            assertEquals(d.rowCount(), 3)
            assertEquals(d.error(), "The thresholds must be whole numbers")
            assertEquals(d.cellError(2, 0), "The thresholds must be whole numbers")
            assertEquals(d.cellError(2, 1), "The multipliers must be numbers")
            assertEquals(table(d), None)

            // The row fixed: the thresholds are not ascending
            setCell(d, 2, 0, "10")
            setCell(d, 2, 1, "3.0")
            assertEquals(d.cellError(2, 0), "")
            assertEquals(d.error(), "thresholds")
            setCell(d, 0, 0, "0")
            assertEquals(d.error(), "")
            assertEquals(table(d), Some((List(0, 1, 10), List(1.0, 2.0, 3.0))))
        }
    }

    test("a number entered in the last row adds a row after it") {
        withDialog((Array("1"), Array("1.0"))) { d =>
            assertEquals(d.rowCount(), 1)
            setCell(d, 1, 0, "5")
            assertEquals(d.rowCount(), 2)
            assertEquals(d.error(), "The multipliers must be numbers")
            setCell(d, 1, 1, "2,5")
            // A decimal comma is not a decimal point here (the locale of the tests)
            if (java.text.DecimalFormatSymbols.getInstance.getDecimalSeparator == '.')
                assertEquals(d.error(), "The multipliers must be numbers")
            setCell(d, 1, 1, "2.5")
            assertEquals(table(d), Some((List(1, 5), List(1.0, 2.5))))
        }
    }

    test("Copy replaces the rows, Insert Row and Delete Row change them") {
        withDialog((Array.empty, Array.empty)) { d =>
            assertEquals(d.rowCount(), 0)
            assertEquals(d.error(), "Enter at least one row")

            d.copy.doClick()
            assertEquals(table(d), Some((List(1, 2, 3), List(1.0, 1.3, 1.7))))
            assertEquals(d.grid.getValueAt(0, 1), "1.0")

            // Inserted before the selected row (the second), empty: not a step yet
            d.grid.changeSelection(1, 0, false, false)
            d.insert.doClick()
            assertEquals(d.rowCount(), 4)
            assertEquals(table(d), Some((List(1, 2, 3), List(1.0, 1.3, 1.7))))

            // The rows selected deleted
            d.grid.setRowSelectionInterval(0, 0)
            d.grid.addRowSelectionInterval(3, 3)
            d.delete.doClick()
            assertEquals(d.rowCount(), 2)
            assertEquals(table(d), Some((List(2), List(1.3))))

            // A negative multiplier (of the row of 2)
            setCell(d, 1, 1, "-1")
            assertEquals(d.error(), "multipliers")
            assertEquals(table(d), None)
        }
    }

    // By the keyboard, the mouse not moved from the cell
    test("the tooltip of a cell, why it is not a number, ends when the cells change") {
        val d = onEdt(CustomTableDialog.build(null, identity, "Test", (Array("x"), Array("1.0")), Seq(M5), validate))
        try {
            // To be shown without waiting for its end
            onEdt(d.dialog.setModalityType(java.awt.Dialog.ModalityType.MODELESS))
            // Another row under the mouse
            ToolTips.assertEnds(d.dialog, d.grid) {
                d.grid.changeSelection(0, 0, false, false)
                d.insert.doClick()
                assertEquals(d.cellError(0, 0), "")
            }
            onEdt(setCell(d, 0, 0, "y"))
            ToolTips.assertEnds(d.dialog, d.grid) {
                setCell(d, 0, 0, "1")
                assertEquals(d.cellError(0, 0), "")
            }
        }
        finally onEdt(d.dialog.dispose())
    }

    test("OK closes the dialog only with a table that can be used") {
        withDialog((Array("1", "2"), Array("1.0", "x"))) { d =>
            d.ok.doClick()
            assertEquals(d.chosen(), None)
            setCell(d, 1, 1, "1.5")
            d.ok.doClick()
            assertEquals(d.chosen().map { case (t, m) => (t.toList, m.toList) }, Some((List(1, 2), List(1.0, 1.5))))
        }
    }

    test("the dialog keeps its width whatever the reason shown under the grid") {
        // As Context checks the numbers (editCustomTable), its texts
        def validateAsContext(t: Array[Int], m: Array[Double]): Option[String] =
            Context.checkCustomTable(t, m).map {
                case Context.CustomTableError.ThresholdsInvalid => "The thresholds must be ascending numbers of 0 or more"
                case Context.CustomTableError.MultipliersInvalid => "The multipliers must be numbers of 0 or more"
                case Context.CustomTableError.LengthsDiffer => "Not used: the numbers of thresholds and multipliers differ"
            }
        val rows = Seq(
            (Array("1", "2"), Array("1.0", "2.0")), // none
            (Array("1", "x"), Array("1.0", "2.0")), // a threshold not a number
            (Array("1", "2"), Array("1.0", "")),    // a multiplier not a number
            (Array.empty[String], Array.empty[String]), // no row
            (Array("2", "1"), Array("1.0", "2.0")), // not ascending
            (Array("1", "2"), Array("1.0", "-1")))  // a negative multiplier
        // In the look and feel of the tests, and in those of W10Wheel (Theme), set back after
        val lafs = Seq[Option[() => LookAndFeel]](None, Some(() => new FlatLightLaf), Some(() => Theme.darkLaf))
        val original = onEdt(UIManager.getLookAndFeel)
        try {
            for (laf <- lafs; conv <- Seq[String => String](identity, s => Locale.convLang(DataID.Japanese, s))) onEdt {
                laf.foreach(f => UIManager.setLookAndFeel(f()))
                val widths = rows.map { initial =>
                    val d = CustomTableDialog.build(null, conv, "Test", initial, Seq(M5), validateAsContext)
                    try {
                        d.dialog.pack()
                        (d.error(), d.dialog.getWidth)
                    }
                    finally d.dialog.dispose()
                }
                val lafName = UIManager.getLookAndFeel.getName
                assertEquals(widths.map(_._1).distinct.length, rows.length, s"$lafName: $widths")
                assertEquals(widths.map(_._2).distinct.length, 1, s"$lafName: $widths")
            }
        }
        finally onEdt(UIManager.setLookAndFeel(original))
    }

    test("the grid is lower only if the dialog would be higher than the working area") {
        // A reason of a few lines: more than the two kept for it
        val reason = "a long reason " * 15
        def built(available: Int): CustomTableDialog.Parts = onEdt(CustomTableDialog.build(null, identity, "Test",
            (Array("1", "2"), Array("1.0", "2.0")), Seq(M5), (t, _) => Option.when(t(0) != 1)(reason), _ => available))
        // Once the dialog has been fitted (later, on the event dispatch thread): its height, that of the grid
        def heights(d: CustomTableDialog.Parts): (Int, Int) = {
            onEdt(())
            onEdt((d.dialog.getHeight,
                   SwingUtilities.getAncestorOfClass(classOf[JScrollPane], d.grid).getHeight))
        }

        val high = built(10000)
        val (full, grid) = try heights(high) finally onEdt(high.dialog.dispose())
        // As high as it needs exactly: not lower
        val same = built(full)
        try assertEquals(heights(same), (full, grid)) finally onEdt(same.dialog.dispose())

        val low = built(full - 50)
        try {
            assertEquals(heights(low), (full - 50, grid - 50))
            onEdt(setCell(low, 0, 0, "0"))
            val (h, g) = heights(low)
            assertEquals(h, full - 50, s"the grid: $g")
            assert(g < grid - 50, s"$g")
            // The reason gone: as before
            onEdt(setCell(low, 0, 0, "1"))
            assertEquals(heights(low), (full - 50, grid - 50))
        }
        finally onEdt(low.dialog.dispose())
    }

    test("a multiplier is written with its decimal point, read back as the same number") {
        assertEquals(CustomTableDialog.multiplierText(1.0), "1.0")
        assertEquals(CustomTableDialog.multiplierText(3.25), "3.25")
        assertEquals(CustomTableDialog.multiplierText(0.1 + 0.2).toDouble, 0.1 + 0.2)
        assertEquals(Context.formatCustomTable(Array(1, 5), Array(1.0, 2.5)), ("1, 5", "1.0, 2.5"))
    }
}
