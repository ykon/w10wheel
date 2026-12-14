package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The dialog of the custom accel table (CustomTableDialog), as W10Wheel.NET tests it
// (CustomTableDialogTests.fs). The dialog is built, not shown: its cells set and its buttons clicked
// in code, on the event dispatch thread.

import javax.swing.SwingUtilities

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

    test("OK closes the dialog only with a table that can be used") {
        withDialog((Array("1", "2"), Array("1.0", "x"))) { d =>
            d.ok.doClick()
            assertEquals(d.chosen(), None)
            setCell(d, 1, 1, "1.5")
            d.ok.doClick()
            assertEquals(d.chosen().map { case (t, m) => (t.toList, m.toList) }, Some((List(1, 2), List(1.0, 1.5))))
        }
    }

    test("a multiplier is written with its decimal point, read back as the same number") {
        assertEquals(CustomTableDialog.multiplierText(1.0), "1.0")
        assertEquals(CustomTableDialog.multiplierText(3.25), "3.25")
        assertEquals(CustomTableDialog.multiplierText(0.1 + 0.2).toDouble, 0.1 + 0.2)
        assertEquals(Context.formatCustomTable(Array(1, 5), Array(1.0, 2.5)), ("1, 5", "1.0, 2.5"))
    }
}
