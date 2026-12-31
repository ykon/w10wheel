package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import javax.swing._

import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.util.UIScale

import scala.collection.mutable

// A text on one line, its middle left out (…) if it is longer than the label is wide (e.g. a hardware
// ID: its last part tells the devices of a receiver apart), whole in its tooltip then. format: the text
// shown with it (what is before it is not shortened). fills: its layout gives it a width, whatever its
// text (nothing asked for: a GridBagLayout too narrow for the text would give it no place).
private[hooktest] final class ShortLabel(fills: Boolean = false) extends PlainLabel {
    private var whole = ""
    private var format: String => String = identity

    def show(text: String, format: String => String = identity): Unit = {
        this.format = format
        whole = text
        fitText()
    }

    // As wide as the whole text (fills: 0)
    override def getPreferredSize: java.awt.Dimension = {
        val d = super.getPreferredSize
        if (isPreferredSizeSet || whole == null) d
        else if (fills) new java.awt.Dimension(0, d.height)
        else {
            val in = getInsets
            new java.awt.Dimension(getFontMetrics(getFont).stringWidth(format(whole)) + in.left + in.right, d.height)
        }
    }

    override def setBounds(x: Int, y: Int, w: Int, h: Int): Unit = {
        super.setBounds(x, y, w, h)
        fitText()
    }

    private def fitText(): Unit = {
        val in = getInsets
        val width = getWidth - in.left - in.right
        val shown =
            if (getWidth <= 0) whole
            else {
                val fm = getFontMetrics(getFont)
                ShortLabel.shortenMiddle(fm.stringWidth, width - fm.stringWidth(format("")), whole)
            }
        val text = format(shown)
        if (getText != text) setText(text)
        val tip = if (shown == whole) null else SettingsUI.tipText(format(whole), None)
        if (getToolTipText != tip) setToolTipText(tip)
    }
}

private[hooktest] object ShortLabel {
    // The text in width at most (measure: the width of a text)
    def shortenMiddle(measure: String => Int, width: Int, text: String): String = {
        def kept(n: Int): String = {
            val head = (n + 1) / 2
            val tail = text.length - (n - head)
            // Not between the halves of a surrogate pair
            val h = if (head > 0 && text.charAt(head - 1).isHighSurrogate) head - 1 else head
            val t = if (tail < text.length && text.charAt(tail).isLowSurrogate) tail + 1 else tail
            text.substring(0, h) + "…" + text.substring(t)
        }
        if (measure(text) <= width) text
        else {
            // The most characters kept that fit
            var lo = 0
            var hi = text.length
            while (hi - lo > 1) {
                val mid = (lo + hi) / 2
                if (measure(kept(mid)) <= width) lo = mid else hi = mid
            }
            kept(lo)
        }
    }
}

// The devices in the dialog of the devices (DeviceDialog), a card for each with the switch of whether it
// is used for scrolling, as the cards of the settings dialog. As W10Wheel.NET's DeviceList.
//
// set: the ID of a row and its switch, as the user sets it; remove: the ID of a row whose button is
// pressed. On the Swing thread.
private[hooktest] final class DeviceList(set: (String, Boolean) => Unit, remove: String => Unit) {
    import DeviceList.Row

    private final class RowCard(first: Row) {
        private var row = first
        val card = new Card
        val name = new ShortLabel
        // The ID: on several lines on a row to be removed, maybe all that tells it from another
        val detail = new ShortLabel
        val wrapped = new WrapLabel(secondary = true)
        val state = new PlainLabel()
        val removeButton = new JButton()
        val switch = new ToggleSwitch

        Seq(detail, wrapped, state).foreach(Theme.setSmall)
        Seq(detail, state).foreach(l => l.putClientProperty(FlatClientProperties.STYLE, "foreground: $Label.disabledForeground"))
        removeButton.putClientProperty(FlatClientProperties.STYLE, "font: $defaultFont; margin: 3,10,3,10")
        removeButton.addActionListener(_ => remove(row.id))
        switch.addActionListener(_ => set(row.id, switch.isSelected))
        card.addText(name)
        card.addText(detail)
        card.addText(wrapped)
        private val right = new JPanel(null) {
            setOpaque(false)
            // The middle of each on one line
            setLayout(new BoxLayout(this, BoxLayout.X_AXIS))
        }
        private val gaps = Seq.fill(2)(Box.createHorizontalStrut(UIScale.scale(9)))
        right.add(state)
        right.add(gaps(0))
        right.add(removeButton)
        right.add(gaps(1))
        right.add(switch)
        card.setControl(right)

        def show(r: Row, enabled: Boolean): Unit = {
            row = r
            name.show(r.name)
            val isWrapped = r.removeText.nonEmpty
            detail.show(r.detail)
            wrapped.setText(r.detail)
            detail.setVisible(r.detail.nonEmpty && !isWrapped)
            wrapped.setVisible(r.detail.nonEmpty && isWrapped)
            state.setText(r.state)
            state.setVisible(r.state.nonEmpty)
            gaps(0).setVisible(r.state.nonEmpty)
            removeButton.setText(r.removeText)
            removeButton.setVisible(r.removeText.nonEmpty)
            gaps(1).setVisible(r.removeText.nonEmpty)
            // Not a change by the user (no ActionEvent)
            if (switch.isSelected != r.isOn) switch.setSelected(r.isOn)
            Seq[JComponent](name, wrapped, removeButton, switch).foreach(_.setEnabled(enabled))
            val whole = if (r.detail.isEmpty) r.name else s"${r.name}, ${r.detail}"
            switch.getAccessibleContext.setAccessibleName(whole)
            removeButton.getAccessibleContext.setAccessibleName(s"${r.removeText}, $whole")
            card.revalidate()
            card.repaint()
        }
    }

    val panel = new RowsPanel
    private val cards = mutable.TreeMap.empty[String, RowCard](using DeviceSettings.idOrder)

    // The cards kept for the rows still there (their focus): the others removed, the new ones added.
    // enabled: whether they can be changed.
    def show(rows: Seq[Row], enabled: Boolean): Unit = {
        val ids = DeviceSettings.idSet(rows.map(_.id))
        val before = panel.getComponents.toSeq
        cards.keys.toList.filterNot(ids.contains).foreach(id => cards.remove(id).foreach(c => panel.remove(c.card)))
        rows.zipWithIndex.foreach { case (row, i) =>
            val c = cards.getOrElseUpdate(row.id, {
                val added = new RowCard(row)
                panel.add(added.card, RowPlace(top = 4))
                added
            })
            if (panel.getComponentZOrder(c.card) != i) panel.setComponentZOrder(c.card, i)
            c.show(row, enabled)
        }
        // The rows may have moved under the mouse
        if (panel.getComponents.toSeq != before) hideToolTip()
        panel.revalidate()
        panel.repaint()
    }

    private[hooktest] object ForTests {
        private def cardOf(id: String) = cards(id)
        def ids: Seq[String] = panel.getComponents.toSeq.map(c => cards.collectFirst { case (id, r) if r.card eq c => id }.get)
        def nameOf(id: String): String = cardOf(id).name.getText
        def nameTip(id: String): Option[String] = Option(cardOf(id).name.getToolTipText)
        def detailOf(id: String): String = {
            val c = cardOf(id)
            if (c.wrapped.isVisible) c.wrapped.getText else if (c.detail.isVisible) c.detail.getText else ""
        }
        def stateOf(id: String): String = cardOf(id).state.getText
        def switchOf(id: String): JCheckBox = cardOf(id).switch
        def removeButtonOf(id: String): Option[JButton] = Some(cardOf(id).removeButton).filter(_.isVisible)
        def cardFor(id: String): JComponent = cardOf(id).card
    }
}

private[hooktest] object DeviceList {
    // A row, known by its id: its texts shown as they are (already converted). detail: under its name;
    // state: before its switch ("": none); removeText: that of the button that removes it ("": none)
    final case class Row(id: String, name: String, detail: String, state: String, isOn: Boolean, removeText: String)
}
