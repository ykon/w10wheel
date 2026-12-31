package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import javax.swing.{ JComboBox, JComponent, JLabel, ListCellRenderer, SwingConstants }

// Swing takes a text that starts with <html> for HTML, whose images are read (also from the network). The
// texts from outside W10Wheel may be made so on purpose: the title of a window (that of a browser is
// chosen by the web page), the name of an app, a message of an error. As Guideline 3-7 of the Secure
// Coding Guidelines for Java SE: not taken for HTML, in all the labels (PlainLabel, and the renderers of
// the lists and of the tables), the boxes of choices and the message boxes. JLabel only for a HTML
// made by W10Wheel, the texts in it escaped.
private[hooktest] object PlainText {
    // Before the text of c is set: it is taken for HTML then
    def of[C <: JComponent](c: C): C = {
        c.putClientProperty("html.disable", java.lang.Boolean.TRUE)
        c
    }
}

private[hooktest] class PlainLabel(text: String = "", alignment: Int = SwingConstants.LEADING)
    extends JLabel(null, null, alignment) {
    PlainText.of(this)
    setText(text)
}

// The item selected is found by equals: items that may have the same text are not Strings (their text:
// toString)
private[hooktest] final class PlainComboBox[A] extends JComboBox[A] {
    // Also that of another look and feel (a change of the theme)
    override def setRenderer(r: ListCellRenderer[? >: A]): Unit = {
        (r: Any) match {
            case c: JComponent => PlainText.of(c)
            case _ =>
        }
        super.setRenderer(r)
    }
}
