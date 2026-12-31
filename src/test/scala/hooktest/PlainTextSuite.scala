package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The texts from outside W10Wheel that start with <html> are shown as they are (PlainText): in the list
// of the open windows, the lists of programs, the boxes of choices, the message boxes and the menu

import java.awt.{ Component, Container }
import javax.swing._
import javax.swing.plaf.basic.BasicHTML

import scala.collection.mutable.ArrayBuffer

import com.formdev.flatlaf.{ FlatDarkLaf, FlatLightLaf }

class PlainTextSuite extends munit.FunSuite {
    private val HTML = "<html><b>bold</b> text"

    private var before: LookAndFeel = null

    override def beforeAll(): Unit = {
        before = UIManager.getLookAndFeel
        SwingUtilities.invokeAndWait(() => FlatLightLaf.setup())
    }

    override def afterAll(): Unit =
        SwingUtilities.invokeAndWait(() => UIManager.setLookAndFeel(before))

    private def onEdt[A](f: => A): A = {
        var res: Option[scala.util.Try[A]] = None
        SwingUtilities.invokeAndWait(() => res = Some(scala.util.Try(f)))
        res.get.get
    }

    private def all(c: Component): Seq[Component] = c match {
        case parent: Container => c +: parent.getComponents.toSeq.flatMap(all)
        case _ => Seq(c)
    }

    private def isHtml(c: Component): Boolean =
        c.asInstanceOf[JComponent].getClientProperty(BasicHTML.propertyKey) != null

    test("a label does not take its text for HTML, first or later, also after a change of the theme") {
        onEdt {
            // As it would be
            assert(isHtml(new JLabel(HTML)))
            val path = new PathLabel
            path.setText(HTML)
            val wrapped = new WrapLabel(secondary = false)
            wrapped.setText(HTML)
            for (l <- Seq(new PlainLabel(HTML), path, wrapped)) {
                assert(!isHtml(l))
                assertEquals(l.getText, HTML)
                FlatDarkLaf.setup()
                l.updateUI()
                assert(!isHtml(l))
                FlatLightLaf.setup()
            }
        }
    }

    test("a box of choices does not take its items for HTML, also after a change of the theme") {
        onEdt {
            val cb = new PlainComboBox[String]
            cb.addItem(HTML)
            def shown = cb.getRenderer.getListCellRendererComponent(new JList[String](), HTML, 0, false, false)
            assertEquals(shown.asInstanceOf[JLabel].getText, HTML)
            assert(!isHtml(shown))
            val renderer = cb.getRenderer
            FlatDarkLaf.setup()
            cb.updateUI()
            assert(cb.getRenderer ne renderer)
            assert(!isHtml(shown))
            FlatLightLaf.setup()
        }
    }

    // That of a browser is chosen by the web page
    test("the title of an open window is not HTML, nor its program and its entry") {
        val d = onEdt(OpenWindowsDialog.build(null, identity, "Test", () => Seq(Apps.OpenWindow(HTML, HTML, HTML)), _ => None))
        try {
            onEdt(d.load())
            val until = System.nanoTime() + 10_000_000_000L
            while (onEdt(d.table.getRowCount) == 0 && System.nanoTime() < until)
                Thread.sleep(10)
            onEdt {
                for (col <- 0 to 1) {
                    val c = d.table.prepareRenderer(d.table.getCellRenderer(0, col), 0, col)
                    assertEquals(c.asInstanceOf[JLabel].getText, HTML)
                    assert(!isHtml(c), s"$col")
                }
                d.table.setRowSelectionInterval(0, 0)
                assertEquals(d.entry.getText, HTML)
                assert(!isHtml(d.entry))
                val tip = d.table.createToolTip()
                tip.setTipText(HTML)
                assert(!isHtml(tip))
            }
        }
        finally onEdt(d.dialog.dispose())
    }

    test("the name of an app is not HTML in the list of programs, nor in the title of its settings") {
        val panel = new JPanel(new java.awt.GridBagLayout)
        val bindings = ArrayBuffer.empty[Binding]
        def list = all(panel).collectFirst { case l: SearchedList => l }.get
        onEdt {
            val page = new SettingsPage(identity, panel, b => bindings += b,
                                        () => false, () => (), () => (), (_, _, _) => (), () => false,
                                        ArrayBuffer.empty[JSpinner], () => (), f => f())
            page.addList(() => Seq(HTML), _ => (), Seq.empty, "Remove", _ == _, s => (s, true),
                         details = Some(new ListDetails((_, text) => text, "Select one", (_, _) => ())))
            bindings.foreach(_.refresh())
            list.setSelectedIndex(0)
        }
        // What the selection has left for later
        onEdt(())
        onEdt {
            val cell = list.getCellRenderer.getListCellRendererComponent(list, list.getModel.getElementAt(0), 0, false, false)
            assertEquals(cell.asInstanceOf[JLabel].getText, HTML)
            assert(!isHtml(cell))
            // Not that of the cells, in the list too
            val titles = all(panel).collect {
                case l: JLabel if l.getText == HTML && !SwingUtilities.isDescendingFrom(l, list) => l
            }
            assertEquals(titles.size, 1)
            assert(!isHtml(titles.head))
        }
    }

    // Each line of a message is a label
    test("a message box does not take a line of its message for HTML, folded or not") {
        val (showPane, long) = (Dialog.showPane, HTML + " word" * 200)
        val panes = ArrayBuffer.empty[JOptionPane]
        Dialog.showPane = (_, pane, _) => panes += pane
        try onEdt {
            Dialog.showError(null, "Heading", new Exception(s"Error\n$HTML"))
            Dialog.showWarning(null, "Heading", HTML)
            Dialog.confirm(null, "Heading", HTML, "Do it")
            Dialog.choose(null, "Heading", Some(HTML), Seq("Do it"), 0)
            assertEquals(panes.size, 4)
            for (p <- panes) {
                val labels = all(p).collect { case l: JLabel => l }
                assert(labels.exists(_.getText == HTML))
                assert(!labels.exists(isHtml))
            }
            // Folded: the HTML of W10Wheel, the message in it as it is
            panes.clear()
            Dialog.confirm(null, "Heading", long, "Do it")
            val folded = all(panes.head).collect { case l: JLabel if isHtml(l) => l }
            assertEquals(folded.size, 1)
            assert(folded.head.getText.contains("&lt;html&gt;&lt;b&gt;bold&lt;/b&gt; text"))
        }
        finally Dialog.showPane = showPane
    }

    test("all the labels and the boxes of the settings dialog are plain") {
        Harness.reset(DataID.RightDrag, DataID.None)
        def isPlain(c: Component) = c.asInstanceOf[JComponent].getClientProperty("html.disable") == java.lang.Boolean.TRUE
        onEdt {
            val d = Context.ForTests.newSettingsDialog()
            try {
                val cs = all(d.frame.getContentPane)
                val labels = cs.collect { case l: JLabel => l }
                val boxes = cs.collect { case c: JComboBox[?] => c }
                assert(labels.size > 50 && boxes.size > 5)
                assertEquals(labels.filterNot(isPlain).map(_.getText), Nil)
                assertEquals(boxes.count(c => !c.getRenderer.asInstanceOf[Component].isInstanceOf[JComponent]
                                              || !isPlain(c.getRenderer.asInstanceOf[Component])), 0)
            }
            finally d.frame.dispose()
        }
    }
}
