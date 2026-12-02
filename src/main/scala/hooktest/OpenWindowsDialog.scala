package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.awt._
import java.awt.event.{ MouseAdapter, MouseEvent }
import java.awt.image.BufferedImage
import javax.swing._
import javax.swing.event.{ DocumentEvent, DocumentListener }
import javax.swing.plaf.basic.BasicGraphicsUtils
import javax.swing.table.{ AbstractTableModel, DefaultTableCellRenderer }

import scala.collection.mutable

import com.formdev.flatlaf.util.UIScale

// An image (e.g. a small icon of Windows, at the scale of the main display) drawn as an icon of size
// (in the units of the UI): on a display of that scale, at its own pixels
final class ScaledImageIcon(image: BufferedImage, size: () => Int) extends Icon {
    def getIconWidth: Int = size()
    def getIconHeight: Int = size()

    def paintIcon(c: Component, g: Graphics, x: Int, y: Int): Unit = {
        val g2 = g.create().asInstanceOf[Graphics2D]
        try {
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g2.drawImage(image, x, y, size(), size(), null)
        }
        finally {
            g2.dispose()
        }
    }
}

// A label of a path on a line, cut in its middle when it is too long (OpenWindowsDialog.ellipsizePath,
// as Explorer does: the file name kept). Its text, read by a screen reader, is the whole path. As
// narrow as its insets: it takes the width it is given, not widening the dialog to a long path.
final class PathLabel extends JLabel {
    override def getPreferredSize: Dimension = {
        val insets = getInsets
        new Dimension(insets.left + insets.right, getFontMetrics(getFont).getHeight + insets.top + insets.bottom)
    }

    override def getMinimumSize: Dimension = getPreferredSize

    override protected def paintComponent(g: Graphics): Unit = {
        val insets = getInsets
        val fm = getFontMetrics(getFont)
        val width = getWidth - insets.left - insets.right
        val text = OpenWindowsDialog.ellipsizePath(Option(getText).getOrElse(""), width,
            s => math.ceil(BasicGraphicsUtils.getStringWidth(this, fm, s)).toInt)
        val g2 = g.create().asInstanceOf[Graphics2D]
        try {
            g2.setFont(getFont)
            g2.setColor(getForeground)
            val y = insets.top + (getHeight - insets.top - insets.bottom - fm.getHeight) / 2 + fm.getAscent
            BasicGraphicsUtils.drawString(this, g2, text, insets.left.toFloat, y.toFloat)
        }
        finally {
            g2.dispose()
        }
    }
}

// The programs of open windows chosen in a dialog modal to owner (e.g. the programs to exclude):
// their entries (Apps), none if canceled. A window by its icon, its title and its program (an
// app's name, or the file name of the .exe; the entry in its tooltip); several can be chosen (as
// the file dialog does). The windows are filtered by a text typed above the list (windowMatches): a
// window is found without the keys of the list. The entry of the window chosen is shown under the
// list: two windows of the same title and program can be told apart. Listed again by Refresh, e.g.
// after the window of a program not listed is opened. The windows and the icons are looked up on a
// thread of their own (with COM, for the shell), not to stop the dialog: listed once found (Refresh
// disabled meanwhile).
object OpenWindowsDialog {
    private val logger = Logger.getLogger()

    // Whether a window is kept by the filter (a text typed, stripped: an ideographic space typed
    // with an IME too): its title, its program or its entry has it, in any case (as
    // String.equalsIgnoreCase compares). An empty filter keeps them all.
    def windowMatches(filter: String, w: Apps.OpenWindow): Boolean = {
        val f = filter.strip
        f.isEmpty || Seq(w.title, w.program, w.entry).exists(text =>
            (0 to text.length - f.length).exists(i => text.regionMatches(true, i, f, 0, f.length)))
    }

    // A path fitted in width (measured by widthOf): whole if it fits, else cut in its middle and its
    // file name kept (from its last \, as Explorer does), else cut at its end. Not cut in a surrogate
    // pair.
    def ellipsizePath(text: String, width: Int, widthOf: String => Int): String = {
        val dots = "..."
        def fits(s: String) = widthOf(s) <= width
        // The longest start of text (up to end) that fits followed by tail
        def cut(end: Int, tail: String): String = {
            val n = (end to 1 by -1).find(n =>
                !Character.isHighSurrogate(text.charAt(n - 1)) && fits(text.substring(0, n) + tail)).getOrElse(0)
            text.substring(0, n) + tail
        }
        if (text.isEmpty || fits(text)) text
        else {
            val sep = text.lastIndexOf('\\')
            if (sep > 0 && fits(dots + text.substring(sep))) cut(sep - 1, dots + text.substring(sep))
            else cut(text.length - 1, dots)
        }
    }

    // The dialog built (not shown) and its parts, for the tests. load: the windows listed (again);
    // chosen: the entries chosen by OK, none before.
    final class Parts(val dialog: JDialog, val filter: JTextField, val table: JTable, val entry: JLabel,
                      val refresh: JButton, val load: () => Unit, val chosen: () => Seq[String])

    // The dialog of ask. entryIcon: the icon of an entry (Apps.entryIcon).
    def build(owner: Window, conv: String => String, title: String, listWindows: () => Seq[Apps.OpenWindow],
              entryIcon: String => Option[BufferedImage]): Parts = {
        val dialog = new JDialog(owner, title, java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        // Closed by its close box as by Cancel: disposed (not hidden), a listing still running then
        // fills nothing (see load)
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE)
        // The windows found (all of them, the filter aside), and those shown: their indices in
        // windows, a row each
        var windows = IndexedSeq.empty[Apps.OpenWindow]
        var shown = IndexedSeq.empty[Int]
        def windowAt(row: Int) = windows(shown(row))
        // The icons of the entries (None: none found), kept through Refresh
        val icons = mutable.Map.empty[String, Option[Icon]]
        def iconSize = UIScale.scale(16)

        val columns = Seq(conv("Window"), conv("Program"))
        val model = new AbstractTableModel {
            def getRowCount: Int = shown.length
            def getColumnCount: Int = 2
            def getValueAt(row: Int, col: Int): AnyRef = if (col == 0) windowAt(row).title else windowAt(row).program
            override def getColumnName(col: Int): String = columns(col)
        }
        val table = new JTable(model)
        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
        table.setShowGrid(false)
        table.setFillsViewportHeight(true)
        table.getTableHeader.setReorderingAllowed(false)
        table.getTableHeader.setResizingAllowed(false)
        // Enter chooses (the default button), not the next row
        table.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke("ENTER"), "none")
        // Tab leaves the table (to the buttons), as in the other dialogs
        table.setFocusTraversalKeys(KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS, null)
        table.setFocusTraversalKeys(KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS, null)

        // The window with the icon of its program, the entry in the tooltips
        val renderer = new DefaultTableCellRenderer {
            override def getTableCellRendererComponent(t: JTable, value: Any, isSelected: Boolean, hasFocus: Boolean,
                                                       row: Int, col: Int): Component = {
                super.getTableCellRendererComponent(t, value, isSelected, hasFocus, row, col)
                val w = windowAt(row)
                setIcon(if (col == 0) icons.get(w.entry).flatten.orNull else null)
                setIconTextGap(UIScale.scale(6))
                setToolTipText(w.entry)
                this
            }
        }
        table.setDefaultRenderer(classOf[Object], renderer)
        table.setRowHeight(math.max(table.getFontMetrics(table.getFont).getHeight, iconSize) + UIScale.scale(6))

        val scroll = new JScrollPane(table)
        scroll.setPreferredSize(new Dimension(UIScale.scale(560), UIScale.scale(300)))

        // The filter: its label on the left, the box the rest of the width
        val filterLabel = new JLabel(conv("Filter:"))
        val filter = new JTextField()
        filterLabel.setLabelFor(filter)
        val entry = new PathLabel
        val note = new JLabel(conv("A program not listed: open its window, then Refresh"))
        note.setForeground(Theme.color("Label.disabledForeground", Color.GRAY))
        val refresh = new JButton(conv("Refresh"))
        val ok = new JButton(conv("OK"))
        val cancel = new JButton(conv("Cancel"))
        ok.setEnabled(false)

        // The program as wide as the programs of all the windows found and its header (at most half
        // of the list: not moving as the filter is typed), the window's title the rest. The list
        // laid out first: the vertical scroll bar shown or hidden for the windows shown. Its limits
        // set free first: setMinWidth keeps it under the last maxWidth (a longer name listed by
        // Refresh would not widen it).
        def fitColumns(): Unit = {
            scroll.validate()
            val fm = table.getFontMetrics(table.getFont)
            val header = table.getTableHeader
            val texts = windows.map(w => fm.stringWidth(w.program)) :+
                header.getFontMetrics(header.getFont).stringWidth(columns(1))
            val width = math.min(texts.max + UIScale.scale(24), scroll.getViewport.getExtentSize.width / 2)
            val column = table.getColumnModel.getColumn(1)
            column.setMinWidth(0)
            column.setMaxWidth(Int.MaxValue)
            column.setMinWidth(width)
            column.setMaxWidth(width)
            column.setPreferredWidth(width)
        }

        // OK enabled with a window selected, and the entry it adds shown: of the window with the
        // focus (the lead, the last clicked) if it is selected, else of the first selected
        def updateChoice(): Unit = {
            ok.setEnabled(table.getSelectedRowCount > 0)
            val selection = table.getSelectionModel
            val lead = selection.getLeadSelectionIndex
            val row = if (lead >= 0 && lead < shown.length && selection.isSelectedIndex(lead)) lead else table.getSelectedRow
            entry.setText(if (row >= 0 && row < shown.length) windowAt(row).entry else "")
        }

        // While the list is made again (show): the changes of its selection are not followed one by
        // one, the list is followed once made
        var showing = false
        // A change of the filter not shown yet (filterChanged)
        var showLater = false

        // The windows kept by the filter shown. keep: those selected still selected if kept (the
        // filter changed), the focus on the same window, and a Shift selection still from the same
        // window (the anchor); else none (other windows found). The window with the focus filtered
        // out, the focus goes to the anchor if it is selected, else to the first selected, and the
        // selection starts from it (not from a window shown no more).
        def show(keep: Boolean): Unit = {
            // Made with the filter as it is now: a change of it pending is shown by this one
            showLater = false
            val selection = table.getSelectionModel
            def windowOf(row: Int) = if (keep && row >= 0 && row < shown.length) Some(shown(row)) else None
            val selected = table.getSelectedRows.toSeq.flatMap(windowOf).toSet
            val lead = windowOf(selection.getLeadSelectionIndex)
            val anchor = windowOf(selection.getAnchorSelectionIndex)
            // Read once (not for each window)
            val text = filter.getText
            shown = windows.indices.filter(i => windowMatches(text, windows(i)))
            showing = true
            try {
                // The selection, the lead and the anchor cleared (the rows are all changed)
                model.fireTableDataChanged()
                val rowOf = shown.zipWithIndex.toMap
                selected.toSeq.flatMap(rowOf.get).sorted.foreach(row => selection.addSelectionInterval(row, row))
                val leadRow = lead.flatMap(rowOf.get)
                val anchorRow = anchor.flatMap(rowOf.get)
                val focus = leadRow
                    .orElse(anchorRow.filter(selection.isSelectedIndex))
                    .orElse(Some(table.getSelectedRow).filter(_ >= 0))
                val mark = if (leadRow.isDefined) anchorRow.orElse(focus) else focus
                // The anchor first: a lead of -1 is kept only with an anchor of -1. The lead moved
                // alone, as Ctrl with an arrow key moves it (that of JTable).
                mark.foreach(selection.setAnchorSelectionIndex)
                selection match {
                    case s: DefaultListSelectionModel => focus.foreach(s.moveLeadSelectionIndex)
                    case _ =>
                }
            }
            finally {
                showing = false
            }
            fitColumns()
            // The list made again is scrolled to its top: the window with the focus scrolled back
            // into view
            val focused = selection.getLeadSelectionIndex
            if (focused >= 0 && focused < shown.length)
                table.scrollRectToVisible(table.getCellRect(focused, 0, true))
            updateChoice()
        }

        def fill(found: Seq[Apps.OpenWindow], newIcons: Map[String, Option[BufferedImage]]): Unit = {
            newIcons.foreach { case (entry, image) =>
                icons(entry) = image.map(i => new ScaledImageIcon(i, () => iconSize))
            }
            windows = found.toIndexedSeq
            show(keep = false)
        }

        // The last listing started: an earlier one is dropped
        var listing = 0
        def load(): Unit = {
            listing += 1
            val id = listing
            refresh.setEnabled(false)
            val known = icons.keySet.toSet
            val t = new Thread(() => {
                val (found, newIcons) = Apps.withCom {
                    val found =
                        try listWindows()
                        catch {
                            case e: Exception =>
                                logger.warn(s"listWindows: $e")
                                Seq.empty
                        }
                    val newIcons = found.map(_.entry).distinct.filterNot(known.contains).map(entry =>
                        entry -> (try entryIcon(entry) catch { case _: Exception => None })).toMap
                    (found, newIcons)
                }
                SwingUtilities.invokeLater(() => {
                    if (id == listing && dialog.isDisplayable) {
                        fill(found, newIcons)
                        refresh.setEnabled(true)
                    }
                })
            }, "List windows")
            t.setDaemon(true)
            t.start()
        }

        // The list made again once the filter is changed (posted, once): a text replaced (e.g. a
        // selection typed over) is removed, then inserted, and the windows selected would be dropped
        // by the text between (none kept), not shown again after it. Made at once if still pending
        // when a window is chosen (e.g. Enter queued before the post), nothing more if the list has
        // been made since (e.g. the windows found meanwhile).
        def showPending(): Unit = if (showLater) show(keep = true)
        def filterChanged(): Unit =
            if (!showLater) {
                showLater = true
                SwingUtilities.invokeLater(() => if (dialog.isDisplayable) showPending())
            }

        // The windows selected as the filter shows them now: those filtered out are not chosen
        var res = Seq.empty[String]
        def choose(): Unit = {
            showPending()
            val rows = table.getSelectedRows.toSeq
            if (rows.nonEmpty) {
                res = rows.map(r => windowAt(r).entry).distinct
                dialog.dispose()
            }
        }

        table.getSelectionModel.addListSelectionListener(_ => if (!showing) updateChoice())
        table.addMouseListener(new MouseAdapter {
            override def mouseClicked(e: MouseEvent): Unit =
                if (e.getClickCount == 2 && SwingUtilities.isLeftMouseButton(e) && table.rowAtPoint(e.getPoint) >= 0) choose()
        })
        filter.getDocument.addDocumentListener(new DocumentListener {
            def insertUpdate(e: DocumentEvent): Unit = filterChanged()
            def removeUpdate(e: DocumentEvent): Unit = filterChanged()
            def changedUpdate(e: DocumentEvent): Unit = ()
        })
        refresh.addActionListener(_ => {
            load()
            table.requestFocusInWindow()
        })
        ok.addActionListener(_ => choose())
        cancel.addActionListener(_ => dialog.dispose())
        // Enter chooses, in the filter too (a text field with no action of its own)
        dialog.getRootPane.setDefaultButton(ok)
        dialog.getRootPane.registerKeyboardAction(_ => dialog.dispose(),
            KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW)

        val gap = UIScale.scale(6)
        val top = new JPanel(new BorderLayout(UIScale.scale(8), 0))
        top.add(filterLabel, BorderLayout.WEST)
        top.add(filter, BorderLayout.CENTER)
        top.setBorder(BorderFactory.createEmptyBorder(0, 0, UIScale.scale(2), 0))

        // Refresh on the left, OK and Cancel on the right
        val right = new JPanel(new GridLayout(1, 2, gap, 0))
        right.add(ok)
        right.add(cancel)
        val bottom = new JPanel(new BorderLayout(UIScale.scale(12), 0))
        bottom.add(refresh, BorderLayout.WEST)
        bottom.add(right, BorderLayout.EAST)
        bottom.setBorder(BorderFactory.createEmptyBorder(UIScale.scale(8), 0, 0, 0))

        val lower = new JPanel(new BorderLayout(0, gap))
        lower.add(entry, BorderLayout.NORTH)
        lower.add(note, BorderLayout.CENTER)
        lower.add(bottom, BorderLayout.SOUTH)

        val panel = new JPanel(new BorderLayout(0, gap))
        panel.setBorder(BorderFactory.createEmptyBorder(UIScale.scale(12), UIScale.scale(12), UIScale.scale(12), UIScale.scale(12)))
        panel.add(top, BorderLayout.NORTH)
        panel.add(scroll, BorderLayout.CENTER)
        panel.add(lower, BorderLayout.SOUTH)

        dialog.setContentPane(panel)
        dialog.setResizable(false)
        dialog.pack()
        // The program as wide as its header until the windows are found (e.g. a filter typed
        // meanwhile), not half of the list
        fitColumns()
        dialog.setLocationRelativeTo(owner)
        new Parts(dialog, filter, table, entry, refresh, () => load(), () => res)
    }

    def ask(owner: Window, conv: String => String, title: String, listWindows: () => Seq[Apps.OpenWindow]): Seq[String] = {
        val parts = build(owner, conv, title, listWindows, Apps.entryIcon)
        // The filter typed first (Tab goes on to the list)
        parts.dialog.addWindowListener(new java.awt.event.WindowAdapter {
            override def windowOpened(e: java.awt.event.WindowEvent): Unit = {
                parts.filter.requestFocusInWindow()
                parts.load()
            }
        })
        parts.dialog.setVisible(true)
        parts.chosen()
    }
}
