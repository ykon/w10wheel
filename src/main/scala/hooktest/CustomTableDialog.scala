package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.awt._
import java.text.{ NumberFormat, ParsePosition }
import java.util.Locale
import javax.swing._
import javax.swing.table.{ DefaultTableCellRenderer, DefaultTableModel }

import scala.collection.mutable

import com.formdev.flatlaf.util.{ ScaledEmptyBorder, UIScale }

import SettingsUI.NoteIcon

// The custom accel table edited in a dialog modal to owner (ask): a row for each step, its threshold
// and its multiplier, in the order of the file (the thresholds ascending). Started from the texts of
// initial (the cells of the rows, e.g. the numbers of a table in the file that is not valid, to be
// fixed), or from one of tables (its text, its thresholds, its multipliers) copied into it. The last
// row is always empty: a number entered there adds a row (another empty one after it). Insert Row
// inserts an empty row before the selected one; Delete Row deletes the rows selected. A row left
// empty is not a step. The numbers are checked as they are entered: why they cannot be used is shown
// under the grid (validate: as the file is checked, an English text), the cells that are not numbers
// marked (why in their tooltips), and checked again by OK. A number is read as in the file, else in
// the format of the user's locale (e.g. a decimal comma).
object CustomTableDialog {
    // A multiplier of an accel table as it is shown and written in the settings file: with its decimal
    // point (1.0, as the tables in the Readme), read back as the same number
    def multiplierText(d: Double): String =
        java.lang.Double.toString(d)

    // The rows of the grid (texts), the last one kept empty (the row of a new step)
    private final class Rows(columns: Array[AnyRef]) extends DefaultTableModel(columns, 0) {
        private def text(row: Int, col: Int): String =
            Option(getValueAt(row, col)).map(_.toString.strip).getOrElse("")

        def cellText(row: Int, col: Int): String = text(row, col)

        def isEmptyRow(row: Int): Boolean =
            text(row, 0).isEmpty && text(row, 1).isEmpty

        def addNewRow(): Unit =
            addRow(Array[AnyRef]("", ""))

        def ensureNewRow(): Unit =
            if (getRowCount == 0 || !isEmptyRow(getRowCount - 1)) addNewRow()

        override def setValueAt(value: AnyRef, row: Int, col: Int): Unit = {
            super.setValueAt(value, row, col)
            ensureNewRow()
        }
    }

    // The dialog built (not shown) and its parts, for the tests. rowCount: the rows but the empty
    // last one; error: why the table cannot be used (converted), "" if it can; cellError: why a cell
    // is marked, "" if it is not; table: the steps of the rows, None if they cannot be used; chosen:
    // the table set by OK, None before.
    final class Parts(val dialog: JDialog, val grid: JTable, val tables: JComboBox[String], val copy: JButton,
                      val insert: JButton, val delete: JButton, val ok: JButton, val rowCount: () => Int,
                      val error: () => String, val cellError: (Int, Int) => String,
                      val table: () => Option[(Array[Int], Array[Double])],
                      val chosen: () => Option[(Array[Int], Array[Double])])

    // A number as in the file, else in the format of the user's locale (the whole text)
    private def parseLocal(s: String): Option[Number] = {
        val f = NumberFormat.getNumberInstance(Locale.getDefault(Locale.Category.FORMAT))
        f.setGroupingUsed(false)
        val pos = new ParsePosition(0)
        Option(f.parse(s, pos)).filter(_ => pos.getIndex == s.length)
    }

    private def parseInt(s: String): Option[Int] =
        s.toIntOption

    private def parseDouble(s: String): Option[Double] =
        s.toDoubleOption.orElse(parseLocal(s).map(_.doubleValue))

    // The dialog of ask. workingHeight: the height it can have (that of the working area).
    def build(owner: Window, conv: String => String, title: String, initial: (Array[String], Array[String]),
              tables: Seq[(String, Array[Int], Array[Double])],
              validate: (Array[Int], Array[Double]) => Option[String],
              workingHeight: Window => Int = SettingsUI.workingArea(_).height): Parts = {
        val dialog = new JDialog(owner, title, java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE)

        val model = new Rows(Array[AnyRef](conv("Threshold"), conv("Multiplier")))
        val grid = new JTable(model)
        grid.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
        grid.getTableHeader.setReorderingAllowed(false)
        grid.getTableHeader.setResizingAllowed(false)
        grid.setFillsViewportHeight(true)
        // The lines between the cells (not drawn by FlatLaf by default): the empty rows and the two
        // columns seen
        grid.setShowGrid(true)
        grid.setIntercellSpacing(new Dimension(1, 1))
        grid.setRowHeight(grid.getFontMetrics(grid.getFont).getHeight + UIScale.scale(6))
        // A number being entered is set when another control is clicked (e.g. OK)
        grid.putClientProperty("terminateEditOnFocusLost", true)

        // The cells that are not numbers (row, column): why, an English text
        val errors = mutable.Map.empty[(Int, Int), String]
        def errorColor = Theme.color("Component.error.focusedBorderColor", Color.RED)
        // A quarter of c over the background
        def tint(c: Color, background: Color): Color = {
            def mix(a: Int, b: Int) = (a + 3 * b) / 4
            new Color(mix(c.getRed, background.getRed), mix(c.getGreen, background.getGreen),
                      mix(c.getBlue, background.getBlue))
        }
        grid.setDefaultRenderer(classOf[Object], new DefaultTableCellRenderer {
            PlainText.of(this)

            override def getTableCellRendererComponent(t: JTable, value: Any, isSelected: Boolean, hasFocus: Boolean,
                                                       row: Int, col: Int): Component = {
                // The background of the table (setBackground keeps the tint of the last cell)
                setBackground(null)
                super.getTableCellRendererComponent(t, value, isSelected, hasFocus, row, col)
                errors.get((row, col)) match {
                    case Some(why) =>
                        // Tinted with the color of the error (not the selection), and outlined
                        if (!isSelected) setBackground(tint(errorColor, t.getBackground))
                        setBorder(BorderFactory.createLineBorder(errorColor, math.max(1, UIScale.scale(1))))
                        setToolTipText(conv(why))
                    case None =>
                        setToolTipText(null)
                }
                this
            }
        })

        val scroll = new JScrollPane(grid)
        hideToolTipByScroll(scroll)
        val gridHeight = UIScale.scale(360)
        scroll.setPreferredSize(new Dimension(UIScale.scale(300), gridHeight))
        def fitDialog(): Unit = SettingsUI.fitList(dialog, scroll, gridHeight, workingHeight(dialog))

        // The texts above and under the grid wrapped at the width of the other controls (textWidth,
        // set once they are laid out), not to widen the dialog. In pt: a px of the HTML of Swing is
        // 1.3 pixels, a pt one pixel.
        var textWidth = scroll.getPreferredSize.width
        def html(text: String, width: Int): String = {
            def esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            s"<html><div style='width: ${width}pt'>${esc(text)}</div></html>"
        }

        // How a move is accelerated (Windows.getNearestIndex), above the grid
        val hint = new JLabel()
        Theme.setSmall(hint)
        def showHint(): Unit =
            hint.setText(html(conv("A move is multiplied by the multiplier of the nearest threshold"), textWidth))
        hint.setForeground(Theme.color("Label.disabledForeground", Color.GRAY))
        val insert = new JButton(conv("Insert Row"))
        val delete = new JButton(conv("Delete Row"))
        // Copy from: a table chosen, copied by Copy
        val copyLabel = new PlainLabel(conv("Copy from:"))
        val tablesBox = new PlainComboBox[String]
        tables.foreach { case (text, _, _) => tablesBox.addItem(conv(text)) }
        copyLabel.setLabelFor(tablesBox)
        val copy = new JButton(conv("Copy"))
        val ok = new JButton(conv("OK"))
        val cancel = new JButton(conv("Cancel"))

        // Why the table cannot be used, after the icon of a warning (wrapped as the hint); two lines
        // kept when there is none (the dialog does not change its size as the numbers are entered)
        var why: Option[String] = None
        val note = new JLabel(" ") {
            override def getPreferredSize: Dimension = {
                val d = super.getPreferredSize
                new Dimension(d.width, math.max(d.height, getFontMetrics(getFont).getHeight * 2))
            }
        }
        Theme.setSmall(note)
        val noteIcon = new NoteIcon(NoteKind.Plain, () => note.getFontMetrics(note.getFont).getHeight)
        note.setIcon(noteIcon)
        note.setIconTextGap(UIScale.scale(4))
        note.setVerticalAlignment(SwingConstants.TOP)
        note.setVerticalTextPosition(SwingConstants.TOP)
        def showWhy(): Unit = {
            val width = textWidth - note.getFontMetrics(note.getFont).getHeight - note.getIconTextGap
            note.setText(why.map(w => html(conv(w), width)).getOrElse(" "))
            noteIcon.kind = if (why.isDefined) NoteKind.Warning else NoteKind.Plain
            note.revalidate()
            note.repaint()
        }

        // The steps of the rows (Left: why not, an English text), the cells that are not numbers marked
        def read(): Either[String, (Array[Int], Array[Double])] = {
            errors.clear()
            var first: Option[String] = None
            def mark(row: Int, col: Int, ok: Boolean, engText: String): Unit =
                if (!ok) {
                    errors((row, col)) = engText
                    if (first.isEmpty) first = Some(engText)
                }
            val steps = (0 until model.getRowCount).flatMap { r =>
                if (model.isEmptyRow(r)) None
                else {
                    val t = parseInt(model.cellText(r, 0))
                    val m = parseDouble(model.cellText(r, 1))
                    mark(r, 0, t.isDefined, "The thresholds must be whole numbers")
                    mark(r, 1, m.isDefined, "The multipliers must be numbers")
                    for (a <- t; b <- m) yield (a, b)
                }
            }
            grid.repaint()
            first match {
                case Some(w) => Left(w)
                case None if steps.isEmpty => Left("Enter at least one row")
                case None =>
                    val t = steps.map(_._1).toArray
                    val m = steps.map(_._2).toArray
                    validate(t, m).toLeft((t, m))
            }
        }

        def check(): Unit = {
            why = read().left.toOption
            showWhy()
            // Of a cell that may be a number now, or not be under the mouse
            hideToolTip()
            // A reason of more lines: the dialog fitted to it, after the change of the grid
            SwingUtilities.invokeLater(() => if (dialog.isDisplayable) fitDialog())
        }

        def stopEditing(): Unit =
            if (grid.isEditing) grid.getCellEditor.stopCellEditing()

        def setRows(thresholds: Array[String], multipliers: Array[String]): Unit = {
            model.setRowCount(0)
            def at(a: Array[String], i: Int) = if (i < a.length) a(i) else ""
            (0 until math.max(thresholds.length, multipliers.length)).foreach(i =>
                model.addRow(Array[AnyRef](at(thresholds, i), at(multipliers, i))))
            model.addNewRow()
        }

        setRows(initial._1, initial._2)
        check()
        model.addTableModelListener(_ => check())

        insert.addActionListener(_ => {
            stopEditing()
            // Before the selected row, else before the empty last one
            val selected = grid.getSelectedRow
            val index = if (selected >= 0) selected else model.getRowCount - 1
            model.insertRow(index, Array[AnyRef]("", ""))
            grid.changeSelection(index, 0, false, false)
            grid.requestFocusInWindow()
        })

        delete.addActionListener(_ => {
            stopEditing()
            grid.getSelectedRows.sorted.reverse.foreach(model.removeRow)
            model.ensureNewRow()
            grid.requestFocusInWindow()
        })

        copy.addActionListener(_ => {
            val i = tablesBox.getSelectedIndex
            if (i >= 0) {
                stopEditing()
                val (_, t, m) = tables(i)
                setRows(t.map(_.toString), m.map(multiplierText))
            }
        })

        // Closed only with a table that can be used: the cell being edited first
        var res: Option[(Array[Int], Array[Double])] = None
        ok.addActionListener(_ => {
            stopEditing()
            check()
            read().toOption.foreach { t =>
                res = Some(t)
                dialog.dispose()
            }
        })
        cancel.addActionListener(_ => dialog.dispose())
        dialog.getRootPane.setDefaultButton(ok)
        dialog.getRootPane.registerKeyboardAction(_ => dialog.dispose(),
            KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW)

        val gap = UIScale.scale(6)
        // Components side by side, on the left (or on the right: right)
        def row(cs: Seq[JComponent], right: Boolean = false): JPanel = {
            val p = new JPanel()
            p.setLayout(new BoxLayout(p, BoxLayout.X_AXIS))
            if (right) p.add(Box.createHorizontalGlue())
            cs.zipWithIndex.foreach { case (c, i) =>
                if (i > 0) p.add(Box.createHorizontalStrut(gap))
                p.add(c)
            }
            if (!right) p.add(Box.createHorizontalGlue())
            p.setAlignmentX(Component.LEFT_ALIGNMENT)
            p.setMaximumSize(new Dimension(Int.MaxValue, p.getPreferredSize.height))
            p
        }
        val rowButtons = row(Seq(insert, delete))
        val copyRow = row(Seq(copyLabel, tablesBox, copy))
        val buttons = row(Seq(ok, cancel), right = true)
        textWidth = (Seq(scroll, rowButtons, copyRow, buttons).map(_.getPreferredSize.width)).max
        showHint()
        showWhy()
        val lower = new JPanel()
        lower.setLayout(new BoxLayout(lower, BoxLayout.Y_AXIS))
        note.setAlignmentX(Component.LEFT_ALIGNMENT)
        lower.add(rowButtons)
        lower.add(Box.createVerticalStrut(gap))
        lower.add(copyRow)
        lower.add(Box.createVerticalStrut(UIScale.scale(8)))
        lower.add(note)
        lower.add(Box.createVerticalStrut(UIScale.scale(8)))
        lower.add(buttons)

        val panel = new JPanel(new BorderLayout(0, gap))
        panel.setBorder(new ScaledEmptyBorder(12, 12, 12, 12))
        panel.add(hint, BorderLayout.NORTH)
        panel.add(scroll, BorderLayout.CENTER)
        panel.add(lower, BorderLayout.SOUTH)

        dialog.setContentPane(panel)
        dialog.setResizable(false)
        dialog.pack()
        fitDialog()
        dialog.setLocationRelativeTo(owner)
        SettingsUI.moveIntoWorkingArea(dialog)
        new Parts(dialog, grid, tablesBox, copy, insert, delete, ok, () => model.getRowCount - 1,
                  () => why.map(conv).getOrElse(""), (r, c) => errors.get((r, c)).map(conv).getOrElse(""),
                  () => read().toOption, () => res)
    }

    // The custom table edited (build): its thresholds and its multipliers, None if canceled. On the
    // Swing thread.
    def ask(owner: Window, conv: String => String, title: String, initial: (Array[String], Array[String]),
            tables: Seq[(String, Array[Int], Array[Double])],
            validate: (Array[Int], Array[Double]) => Option[String]): Option[(Array[Int], Array[Double])] = {
        val parts = build(owner, conv, title, initial, tables, validate)
        parts.dialog.addWindowListener(new java.awt.event.WindowAdapter {
            override def windowOpened(e: java.awt.event.WindowEvent): Unit = parts.grid.requestFocusInWindow()
        })
        parts.dialog.setVisible(true)
        parts.chosen()
    }
}
