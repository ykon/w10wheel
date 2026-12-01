package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.awt._
import java.awt.event.{ MouseAdapter, MouseEvent }
import java.awt.image.BufferedImage
import javax.swing._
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

// The programs of open windows chosen in a dialog modal to owner (e.g. the programs to exclude):
// their entries (Apps), none if canceled. A window by its icon, its title and its program (an
// app's name, or the file name of the .exe; the entry in its tooltip); several can be chosen (as
// the file dialog does). Listed again by Refresh, e.g. after the window of a program not listed is
// opened. The windows and the icons are looked up on a thread of their own (with COM, for the
// shell), not to stop the dialog: listed once found (Refresh disabled meanwhile).
object OpenWindowsDialog {
    private val logger = Logger.getLogger()

    def ask(owner: Window, conv: String => String, title: String, listWindows: () => Seq[Apps.OpenWindow]): Seq[String] = {
        val dialog = new JDialog(owner, title, java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        // Closed by its close box as by Cancel: disposed (not hidden), a listing still running then
        // fills nothing (see load)
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE)
        var windows = IndexedSeq.empty[Apps.OpenWindow]
        // The icons of the entries (None: none found), kept through Refresh
        val icons = mutable.Map.empty[String, Option[Icon]]
        def iconSize = UIScale.scale(16)

        val columns = Seq(conv("Window"), conv("Program"))
        val model = new AbstractTableModel {
            def getRowCount: Int = windows.length
            def getColumnCount: Int = 2
            def getValueAt(row: Int, col: Int): AnyRef = if (col == 0) windows(row).title else windows(row).program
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
                val w = windows(row)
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

        val note = new JLabel(conv("A program not listed: open its window, then Refresh"))
        note.setForeground(Theme.color("Label.disabledForeground", Color.GRAY))
        val refresh = new JButton(conv("Refresh"))
        val ok = new JButton(conv("OK"))
        val cancel = new JButton(conv("Cancel"))
        ok.setEnabled(false)

        // The program as wide as its texts and its header (at most half of the list), the window's
        // title the rest. The list laid out first: the vertical scroll bar shown or hidden for the
        // windows listed. Its limits set free first: setMinWidth keeps it under the last maxWidth
        // (a longer name listed by Refresh would not widen it).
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

        def fill(found: Seq[Apps.OpenWindow], newIcons: Map[String, Option[BufferedImage]]): Unit = {
            newIcons.foreach { case (entry, image) =>
                icons(entry) = image.map(i => new ScaledImageIcon(i, () => iconSize))
            }
            windows = found.toIndexedSeq
            model.fireTableDataChanged()
            fitColumns()
            ok.setEnabled(table.getSelectedRowCount > 0)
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
                        entry -> (try Apps.entryIcon(entry) catch { case _: Exception => None })).toMap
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

        var res = Seq.empty[String]
        def choose(): Unit = {
            val rows = table.getSelectedRows.toSeq
            if (rows.nonEmpty) {
                res = rows.map(r => windows(table.convertRowIndexToModel(r)).entry).distinct
                dialog.dispose()
            }
        }

        table.getSelectionModel.addListSelectionListener(_ => ok.setEnabled(table.getSelectedRowCount > 0))
        table.addMouseListener(new MouseAdapter {
            override def mouseClicked(e: MouseEvent): Unit =
                if (e.getClickCount == 2 && SwingUtilities.isLeftMouseButton(e) && table.rowAtPoint(e.getPoint) >= 0) choose()
        })
        refresh.addActionListener(_ => {
            load()
            table.requestFocusInWindow()
        })
        ok.addActionListener(_ => choose())
        cancel.addActionListener(_ => dialog.dispose())
        dialog.getRootPane.setDefaultButton(ok)
        dialog.getRootPane.registerKeyboardAction(_ => dialog.dispose(),
            KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW)

        // Refresh on the left, OK and Cancel on the right
        val gap = UIScale.scale(6)
        val right = new JPanel(new GridLayout(1, 2, gap, 0))
        right.add(ok)
        right.add(cancel)
        val bottom = new JPanel(new BorderLayout(UIScale.scale(12), 0))
        bottom.add(refresh, BorderLayout.WEST)
        bottom.add(right, BorderLayout.EAST)
        bottom.setBorder(BorderFactory.createEmptyBorder(UIScale.scale(8), 0, 0, 0))

        val panel = new JPanel(new BorderLayout(0, gap))
        panel.setBorder(BorderFactory.createEmptyBorder(UIScale.scale(12), UIScale.scale(12), UIScale.scale(12), UIScale.scale(12)))
        panel.add(scroll, BorderLayout.NORTH)
        panel.add(note, BorderLayout.CENTER)
        panel.add(bottom, BorderLayout.SOUTH)

        dialog.setContentPane(panel)
        dialog.setResizable(false)
        dialog.pack()
        dialog.setLocationRelativeTo(owner)
        dialog.addWindowListener(new java.awt.event.WindowAdapter {
            override def windowOpened(e: java.awt.event.WindowEvent): Unit = {
                table.requestFocusInWindow()
                load()
            }
        })
        dialog.setVisible(true)
        res
    }
}
