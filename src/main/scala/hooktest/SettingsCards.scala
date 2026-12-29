package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.awt._
import java.awt.event.{ ActionEvent, FocusEvent, FocusListener, ItemEvent, MouseAdapter, MouseEvent,
                        MouseWheelEvent, MouseWheelListener }
import javax.swing._
import javax.swing.border.Border

import scala.collection.mutable

import com.formdev.flatlaf.{ FlatClientProperties, FlatLaf }
import com.formdev.flatlaf.util.{ Animator, ColorFunctions, CubicBezierEasing, UIScale }

// The parts of the settings dialog drawn as the settings of Windows 11 are: a setting is a card (its
// name and its explanation on the left, its control on the right), the cards one under another on a
// page that scrolls, an on/off setting a switch. The colors are read from the look and feel when
// they are painted: they follow a change of the theme.

// A component whose height depends on the width it is given (a text that wraps): the layouts below
// ask it for the width they give it
private[hooktest] trait HeightForWidth {
    def heightFor(width: Int): Int
}

private[hooktest] object Cards {
    def scale(n: Int): Int = UIScale.scale(n)

    def uiColor(key: String, fallback: Color): Color = Theme.color(key, fallback)

    // The background of the pages, and of the cards on them: lighter than the page in the light
    // theme (white, as the cards of Windows), lighter too in the dark one
    def pageBackground: Color = uiColor("Panel.background", new Color(0xf2f2f2))

    def cardBackground: Color = {
        val bg = pageBackground
        if (FlatLaf.isLafDark) ColorFunctions.lighten(bg, 0.045f)
        else uiColor("TextField.background", Color.WHITE)
    }

    // Darker than the page in both themes, as Windows (hardly seen in the dark one)
    def cardBorder: Color =
        ColorFunctions.darken(pageBackground, if (FlatLaf.isLafDark) 0.012f else 0.05f)

    // A component (not opaque) painted as a card: a rounded box
    def paintCard(g: Graphics, c: Component): Unit = {
        val g2 = g.create().asInstanceOf[Graphics2D]
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            val arc = scale(8).toFloat
            g2.setColor(cardBackground)
            g2.fill(new java.awt.geom.RoundRectangle2D.Float(0f, 0f, c.getWidth.toFloat, c.getHeight.toFloat, arc, arc))
            g2.setColor(cardBorder)
            g2.draw(new java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, c.getWidth - 1f, c.getHeight - 1f, arc, arc))
        }
        finally {
            g2.dispose()
        }
    }

    // The color of the explanations: between the texts and the cards (gray), and of the disabled
    // texts when the setting is disabled
    def secondaryForeground(enabled: Boolean): Color = {
        val fg = uiColor("Label.foreground", Color.BLACK)
        if (enabled) ColorFunctions.mix(fg, cardBackground, 0.62f)
        else uiColor("Label.disabledForeground", Color.GRAY)
    }

    // The height of a child of a layout below at the width given
    def heightOf(c: Component, width: Int): Int = c match {
        case h: HeightForWidth => h.heightFor(width)
        case _ => c.getPreferredSize.height
    }

    // The width a layout of a viewport (a page) has: the viewport's, else its own
    def widthIn(c: Component): Int =
        Option(SwingUtilities.getAncestorOfClass(classOf[JViewport], c)).map(_.getWidth).filter(_ > 0)
            .getOrElse(c.getWidth)
}

import Cards._

// A text that wraps to the width it is given, at the spaces and between the phrases of Japanese
// (LineBreak; a line break of the text: a new line), within its border, after its icon (in the
// middle of the first line, e.g. of a note). secondary: an explanation, in gray. A label: its text
// is read by the accessibility, and its font is the theme's.
private[hooktest] final class WrapLabel(secondary: Boolean) extends PlainLabel with HeightForWidth {
    setVerticalAlignment(SwingConstants.TOP)

    private def lineHeight: Int = getFontMetrics(getFont).getHeight

    // The lines of the text at a width
    private def linesAt(width: Int): Seq[String] = {
        val text = Option(getText).getOrElse("")
        if (text.isEmpty) Seq.empty
        else {
            val fm = getFontMetrics(getFont)
            val w = math.max(1, width)
            text.split("\n", -1).toSeq.flatMap(LineBreak.breakLines(fm.stringWidth, w, _))
        }
    }

    // The width of the icon and its gap before the text
    private def iconSpace: Int =
        Option(getIcon).map(_.getIconWidth).filter(_ > 0).map(_ + getIconTextGap).getOrElse(0)

    private def textWidth(width: Int): Int = {
        val in = getInsets
        width - in.left - in.right - iconSpace
    }

    def heightFor(width: Int): Int = {
        val in = getInsets
        val icon = Option(getIcon).map(_.getIconHeight).getOrElse(0)
        in.top + in.bottom + math.max(linesAt(textWidth(width)).length * lineHeight, icon)
    }

    override def getPreferredSize: Dimension = {
        if (isPreferredSizeSet) super.getPreferredSize
        else {
            val fm = getFontMetrics(getFont)
            val lines = Option(getText).getOrElse("").split("\n", -1)
            val in = getInsets
            val w = in.left + in.right + iconSpace + lines.map(fm.stringWidth).maxOption.getOrElse(0)
            new Dimension(w, heightFor(if (getWidth > 0) getWidth else w))
        }
    }

    override def getMinimumSize: Dimension = new Dimension(0, getPreferredSize.height)

    override def paintComponent(g: Graphics): Unit = {
        val g2 = g.create().asInstanceOf[Graphics2D]
        try {
            com.formdev.flatlaf.ui.FlatUIUtils.setRenderingHints(g2)
            g2.setFont(getFont)
            g2.setColor(
                if (secondary) secondaryForeground(isEnabled)
                else if (isEnabled) getForeground
                else uiColor("Label.disabledForeground", Color.GRAY))
            val fm = g2.getFontMetrics
            val in = getInsets
            Option(getIcon).foreach(i => i.paintIcon(this, g2, in.left, in.top + (fm.getHeight - i.getIconHeight) / 2))
            val x = in.left + iconSpace
            var y = in.top + fm.getAscent
            linesAt(textWidth(getWidth)).foreach(line => {
                com.formdev.flatlaf.ui.FlatUIUtils.drawString(this, g2, line, x, y)
                y += fm.getHeight
            })
        }
        finally {
            g2.dispose()
        }
    }
}

// The slider of a number from low to up, by step: the keys and the wheel move it by a step, the mouse
// to the steps from low. A number between them (e.g. set in the file) is shown as it is (so not
// setSnapToTicks, which sets it to a step as soon as it is laid out). That of FlatLaf: pressed beside
// its thumb, the thumb goes to the mouse at once, as in Windows 11; pressed on it, it is held there (a
// click on it does not change the number).
private[hooktest] final class NumberSlider(low: Int, up: Int, step: Int = 1) extends JSlider(low, up, low) {
    setOpaque(false)
    // In the color of the switches (ToggleSwitch)
    putClientProperty(FlatClientProperties.STYLE,
        "thumbSize: 16,16; trackWidth: 4; trackValueColor: $Component.accentColor; thumbColor: $Component.accentColor; " +
        "hoverThumbColor: lighten($Component.accentColor,6%); pressedThumbColor: lighten($Component.accentColor,9%)")

    // The arrow keys: a step. Page Up and Page Down: a tenth of the steps, not less than 2 (the look
    // and feel's own: 1 of 10).
    private def moveBy(name: String, d: Int): Unit =
        getActionMap.put(name, new AbstractAction {
            def actionPerformed(e: ActionEvent): Unit = NumberSlider.this.setValue(NumberSlider.this.getValue + d)
        })
    private val page = step * Math.max(2, ((up - low) / step + 1) / 10)
    moveBy("positiveUnitIncrement", step)
    moveBy("negativeUnitIncrement", -step)
    moveBy("positiveBlockIncrement", page)
    moveBy("negativeBlockIncrement", -page)

    // While the look and feel handles the mouse: the number it sets is that of the place, set to the
    // nearest step
    private var byMouse = false
    // Pressed at this place, the mouse not moved from there yet: a move at the same place (e.g. up or
    // down) changes nothing, or a number between the steps would go to one
    private var still: Option[Int] = None

    private def withMouse(f: => Unit): Unit = {
        byMouse = true
        try f finally byMouse = false
    }

    override def setValue(n: Int): Unit =
        super.setValue(if (byMouse) low + Math.round((n - low).toFloat / step) * step else n)

    override protected def processMouseEvent(e: MouseEvent): Unit = {
        if (e.getID == MouseEvent.MOUSE_PRESSED) still = Some(e.getX)
        withMouse(super.processMouseEvent(e))
    }

    override protected def processMouseMotionEvent(e: MouseEvent): Unit =
        if (e.getID != MouseEvent.MOUSE_DRAGGED)
            super.processMouseMotionEvent(e)
        else if (!still.contains(e.getX)) {
            still = None
            withMouse(super.processMouseMotionEvent(e))
        }

    // Changing until the button is released also when it is pressed on the thumb: its release is told
    // to the change listeners then too (the look and feel does so only beside the thumb, or dragged)
    addMouseListener(new MouseAdapter {
        override def mousePressed(e: MouseEvent): Unit =
            if (isEnabled && SwingUtilities.isLeftMouseButton(e)) setValueIsAdjusting(true)
    })

    // The wheel, a step a notch, only with the focus: without it (nor this listener), the page is
    // scrolled as anywhere else on it, and the setting is not changed in passing
    private object Wheel extends MouseWheelListener {
        // The notches turned since the last step (less than one)
        var turned = 0.0

        def mouseWheelMoved(e: MouseWheelEvent): Unit = {
            if (isEnabled) {
                turned -= e.getPreciseWheelRotation
                // A notch in parts too, their sum not quite 1
                val steps = (turned + Math.signum(turned) * 1e-6).toInt
                turned -= steps
                setValue(getValue + steps * step)
            }
        }
    }

    addFocusListener(new FocusListener {
        def focusGained(e: FocusEvent): Unit = {
            Wheel.turned = 0.0
            removeMouseWheelListener(Wheel)
            addMouseWheelListener(Wheel)
        }
        def focusLost(e: FocusEvent): Unit = removeMouseWheelListener(Wheel)
    })
}

// The number of a slider: as wide as the widest (its text), so that what is beside it keeps its
// place
private[hooktest] final class NumberLabel(widest: String) extends PlainLabel {
    setHorizontalAlignment(SwingConstants.TRAILING)

    override def getPreferredSize: Dimension = {
        val size = super.getPreferredSize
        val width = getFontMetrics(getFont).stringWidth(widest)
        val insets = getInsets
        new Dimension(Math.max(size.width, width + insets.left + insets.right), size.height)
    }
    override def getMinimumSize: Dimension = getPreferredSize
    override def getMaximumSize: Dimension = getPreferredSize
}

// An on/off setting (a check box drawn as a switch, as in the settings of Windows 11): the track
// filled with the accent color when on, outlined when off, the knob sliding between. The text is
// not drawn (the name of the setting is on the card, labelFor this). A change by the user (a click,
// Space) slides the knob; one by the program (refresh) does not.
private[hooktest] final class ToggleSwitch extends JCheckBox {
    private val W = 40
    private val H = 20

    // Where the knob is: 0 off, 1 on
    private var knob = 0f
    private var animator: Animator = null

    setText(null)
    setOpaque(false)
    setFocusPainted(false)
    setRolloverEnabled(true)
    setBorder(BorderFactory.createEmptyBorder())
    setIcon(SwitchIcon)
    setSelectedIcon(SwitchIcon)
    setDisabledIcon(SwitchIcon)
    setDisabledSelectedIcon(SwitchIcon)
    setRolloverIcon(SwitchIcon)
    setRolloverSelectedIcon(SwitchIcon)
    setPressedIcon(SwitchIcon)

    addItemListener((e: ItemEvent) => {
        val target = if (isSelected) 1f else 0f
        if (animator != null) animator.cancel()
        if (getModel.isArmed && Animator.useAnimation()) {
            val from = knob
            animator = new Animator(150, (f: Float) => {
                knob = from + (target - from) * f
                repaint()
            })
            animator.setInterpolator(CubicBezierEasing.STANDARD_EASING)
            animator.start()
        }
        else {
            knob = target
            repaint()
        }
    })

    // The look and feel set again: no border (the switch is the icon alone)
    override def updateUI(): Unit = {
        super.updateUI()
        setBorder(BorderFactory.createEmptyBorder())
    }

    private object SwitchIcon extends Icon {
        // The focus ring around the track
        private def pad = scale(3)

        def getIconWidth: Int = scale(W) + pad * 2
        def getIconHeight: Int = scale(H) + pad * 2

        def paintIcon(c: Component, g: Graphics, x: Int, y: Int): Unit = {
            val g2 = g.create().asInstanceOf[Graphics2D]
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
                val model = getModel
                val enabled = isEnabled
                val hover = enabled && (model.isRollover || model.isPressed)
                val w = scale(W).toFloat
                val h = scale(H).toFloat
                val x0 = x + pad.toFloat
                val y0 = y + pad.toFloat
                val accent = uiColor("Component.accentColor", uiColor("CheckBox.icon.selectedBackground", new Color(0x2675bf)))
                val off = uiColor("Label.foreground", Color.DARK_GRAY)
                val disabled = uiColor("Label.disabledForeground", Color.GRAY)
                val fill = ColorFunctions.mix(accent, cardBackground, knob)
                val outline = if (enabled) ColorFunctions.mix(cardBackground, off, 0.35f + 0.25f * knob) else disabled

                // The focus ring (as the other controls of FlatLaf have)
                if (hasFocus) {
                    g2.setColor(uiColor("Component.focusColor", accent))
                    // Within the icon: the stroke inside by half its width (not cut at a high scale)
                    val sw = scale(2).toFloat
                    val r = new java.awt.geom.RoundRectangle2D.Float(x0 - pad + sw / 2, y0 - pad + sw / 2,
                                                                    w + pad * 2 - sw, h + pad * 2 - sw,
                                                                    h + pad * 2 - sw, h + pad * 2 - sw)
                    g2.setStroke(new BasicStroke(sw))
                    g2.draw(r)
                }

                val track = new java.awt.geom.RoundRectangle2D.Float(x0, y0, w, h, h, h)
                if (enabled && knob > 0f) {
                    val on = if (hover) ColorFunctions.lighten(accent, 0.06f) else accent
                    g2.setColor(ColorFunctions.mix(on, cardBackground, knob))
                    g2.fill(track)
                }
                else if (!enabled && model.isSelected) {
                    g2.setColor(ColorFunctions.mix(disabled, cardBackground, 0.6f))
                    g2.fill(track)
                }
                else if (hover) {
                    g2.setColor(ColorFunctions.mix(off, cardBackground, 0.08f))
                    g2.fill(track)
                }
                // The outline fades as the track fills
                if (knob < 1f || !enabled) {
                    g2.setColor(if (enabled) ColorFunctions.mix(outline, fill, 1f - knob) else outline)
                    g2.setStroke(new BasicStroke(scale(1).toFloat))
                    g2.draw(new java.awt.geom.RoundRectangle2D.Float(x0 + 0.5f, y0 + 0.5f, w - 1, h - 1, h - 1, h - 1))
                }

                // The knob: larger when on (as in Windows), a little larger under the cursor
                val dOff = h * (if (hover) 0.6f else 0.5f)
                val dOn = h * (if (hover) 0.75f else 0.7f)
                val d = dOff + (dOn - dOff) * knob
                val margin = (h - d) / 2
                val kx = x0 + margin + (w - d - margin * 2) * knob
                val ky = y0 + margin
                g2.setColor(
                    if (!enabled) (if (model.isSelected) cardBackground else disabled)
                    else ColorFunctions.mix(Color.WHITE, outline, knob))
                g2.fill(new java.awt.geom.Ellipse2D.Float(kx, ky, d, d))
            }
            finally {
                g2.dispose()
            }
        }
    }
}

// A line on sides of a component (the bars of the dialog), in the color of the borders of the theme
private[hooktest] final class SideLine(top: Boolean, left: Boolean, bottom: Boolean, right: Boolean,
                                       pad: Insets) extends Border {
    def getBorderInsets(c: Component): Insets = {
        val p = UIScale.scale(pad)
        new Insets(p.top + (if (top) 1 else 0), p.left + (if (left) 1 else 0),
                   p.bottom + (if (bottom) 1 else 0), p.right + (if (right) 1 else 0))
    }

    def isBorderOpaque: Boolean = false

    def paintBorder(c: Component, g: Graphics, x: Int, y: Int, w: Int, h: Int): Unit = {
        g.setColor(uiColor("Component.borderColor", Color.LIGHT_GRAY))
        if (top) g.fillRect(x, y, w, 1)
        if (bottom) g.fillRect(x, y + h - 1, w, 1)
        if (left) g.fillRect(x, y, 1, h)
        if (right) g.fillRect(x + w - 1, y, 1, h)
    }
}

// A setting on a page: its texts (the name, the explanation, a status) one under another on the
// left, its control on the right (in the middle of the height), and a body under them that takes
// the whole width (e.g. the choices, the list of programs). A rounded box in the color of the cards.
private[hooktest] final class Card extends JPanel(null) with HeightForWidth {
    private val texts = mutable.ArrayBuffer.empty[Component]
    private var control: Option[Component] = None
    private var body: Option[Component] = None

    setOpaque(false)

    private def padX = scale(16)
    private def padY = scale(12)
    private def gap = scale(16)
    private def textGap = scale(2)
    private def bodyGap = scale(10)

    def addText(c: Component): Unit = {
        texts += c
        add(c)
    }

    def setControl(c: Component): Unit = {
        control = Some(c)
        add(c)
    }

    def setBody(c: Component): Unit = {
        body = Some(c)
        add(c)
    }

    // No control nor body yet (e.g. a heading, its list to come)
    def isOpen: Boolean = control.isEmpty && body.isEmpty

    private def shownTexts = texts.filter(_.isVisible)
    // Not while it has no use (e.g. the keys of the keyboard trigger while it is off)
    private def shownBody = body.filter(_.isVisible)

    private def textWidth(width: Int): Int =
        width - padX * 2 - control.map(_.getPreferredSize.width + gap).getOrElse(0)

    private def textsHeight(width: Int): Int = {
        val ts = shownTexts
        if (ts.isEmpty) 0
        else ts.map(heightOf(_, math.max(0, textWidth(width)))).sum + textGap * (ts.length - 1)
    }

    def heightFor(width: Int): Int = {
        val top = math.max(textsHeight(width), control.map(_.getPreferredSize.height).getOrElse(0))
        val b = shownBody.map(c => heightOf(c, math.max(0, width - padX * 2)) + (if (top > 0) bodyGap else 0)).getOrElse(0)
        padY * 2 + top + b
    }

    override def getPreferredSize: Dimension = {
        val tw = shownTexts.map(_.getPreferredSize.width).maxOption.getOrElse(0)
        val cw = control.map(_.getPreferredSize.width + gap).getOrElse(0)
        val bw = shownBody.map(_.getPreferredSize.width).getOrElse(0)
        val w = padX * 2 + math.max(tw + cw, bw)
        new Dimension(w, heightFor(if (getWidth > 0) getWidth else w))
    }

    override def doLayout(): Unit = {
        val width = getWidth
        val tw = math.max(0, textWidth(width))
        val th = textsHeight(width)
        val ch = control.map(_.getPreferredSize.height).getOrElse(0)
        val top = math.max(th, ch)

        var y = padY + (top - th) / 2
        shownTexts.foreach(c => {
            val h = heightOf(c, tw)
            c.setBounds(padX, y, tw, h)
            y += h + textGap
        })
        control.foreach(c => {
            val d = c.getPreferredSize
            c.setBounds(width - padX - d.width, padY + (top - d.height) / 2, d.width, d.height)
        })
        shownBody.foreach(c => {
            val by = padY + top + (if (top > 0) bodyGap else 0)
            val bw = math.max(0, width - padX * 2)
            c.setBounds(padX, by, bw, heightOf(c, bw))
        })
    }

    override def paintComponent(g: Graphics): Unit = paintCard(g, this)
}

// The place of a row in StackLayout: the space above it (groupTop: instead of top, the first row of a
// group), and its indent. In the units of the UI (not scaled).
private[hooktest] final case class RowPlace(top: Int = 0, indent: Int = 0, groupTop: Option[Int] = None)

// The rows of a page one under another, each as wide as the page (less its indent), after its space
// above (none above the first one shown). A group whose first cards are not shown is apart from the one
// above by its first card shown; not a note after a group not shown.
private[hooktest] final class StackLayout extends LayoutManager2 {
    private val places = mutable.Map.empty[Component, RowPlace]

    // Whether the groups are apart (groupTop): not while the search lists some of the settings only
    var grouped = true

    def addLayoutComponent(c: Component, constraints: AnyRef): Unit = constraints match {
        case place: RowPlace => places(c) = place
        case _ => places(c) = RowPlace()
    }
    def addLayoutComponent(name: String, c: Component): Unit = places(c) = RowPlace()
    def removeLayoutComponent(c: Component): Unit = places -= c

    private def rows(parent: Container): Seq[(Component, Int, Int)] = {
        val shown = mutable.ArrayBuffer.empty[(Component, Int, Int)]
        // The groupTop of the rows not shown before the next one
        var hiddenTop: Option[Int] = None
        parent.getComponents.foreach(c => {
            val place = places.getOrElse(c, RowPlace())
            val groupTop = place.groupTop.orElse(hiddenTop.filter(_ => c.isInstanceOf[Card]))
            if (c.isVisible) {
                val top = if (shown.isEmpty) 0 else groupTop.filter(_ => grouped).getOrElse(place.top)
                shown += ((c, scale(top), scale(place.indent)))
                hiddenTop = None
            }
            else hiddenTop = groupTop
        })
        shown.toSeq
    }

    def heightFor(parent: Container, width: Int): Int = {
        val in = parent.getInsets
        val w = width - in.left - in.right
        in.top + in.bottom + rows(parent).map { case (c, top, indent) => top + heightOf(c, w - indent) }.sum
    }

    def preferredLayoutSize(parent: Container): Dimension = {
        val in = parent.getInsets
        val w = rows(parent).map { case (c, _, indent) => indent + c.getPreferredSize.width }.maxOption.getOrElse(0)
        val width = widthIn(parent)
        new Dimension(w + in.left + in.right, heightFor(parent, if (width > 0) width else w + in.left + in.right))
    }

    def minimumLayoutSize(parent: Container): Dimension = new Dimension(0, preferredLayoutSize(parent).height)
    def maximumLayoutSize(parent: Container): Dimension = new Dimension(Int.MaxValue, Int.MaxValue)
    def getLayoutAlignmentX(parent: Container): Float = 0f
    def getLayoutAlignmentY(parent: Container): Float = 0f
    def invalidateLayout(parent: Container): Unit = ()

    def layoutContainer(parent: Container): Unit = {
        val in = parent.getInsets
        val w = parent.getWidth - in.left - in.right
        var y = in.top
        rows(parent).foreach { case (c, top, indent) =>
            y += top
            val h = heightOf(c, w - indent)
            c.setBounds(in.left + indent, y, w - indent, h)
            y += h
        }
    }
}

// Rows of a page that are together (e.g. the settings of the item selected in a list): one row of the
// page, laid out as a page
private[hooktest] final class RowsPanel(rows: StackLayout) extends JPanel(rows) with HeightForWidth {
    def this() = this(new StackLayout)
    setOpaque(false)

    def heightFor(width: Int): Int = rows.heightFor(this, width)
}

// A page in its scroll pane: as wide as the pane (the texts wrap), as high as its rows (it scrolls)
// or the pane
private[hooktest] final class PagePanel extends JPanel(new StackLayout) with Scrollable {
    setOpaque(false)

    def getPreferredScrollableViewportSize: Dimension = getPreferredSize
    def getScrollableUnitIncrement(r: Rectangle, orientation: Int, direction: Int): Int = scale(24)
    def getScrollableBlockIncrement(r: Rectangle, orientation: Int, direction: Int): Int =
        if (orientation == SwingConstants.VERTICAL) r.height - scale(24) else r.width
    def getScrollableTracksViewportWidth: Boolean = true
    def getScrollableTracksViewportHeight: Boolean =
        Option(getParent).exists(p => p.getHeight > getPreferredSize.height)
}
