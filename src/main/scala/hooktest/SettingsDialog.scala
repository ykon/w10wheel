package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.awt._
import java.awt.event.{ InputMethodEvent, InputMethodListener, MouseEvent, WindowAdapter, WindowEvent }
import java.util.concurrent.{ LinkedBlockingQueue, ThreadPoolExecutor, TimeUnit }
import javax.swing._
import javax.swing.event.{ DocumentEvent, DocumentListener, PopupMenuEvent, PopupMenuListener }

import scala.collection.mutable.ArrayBuffer

import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.util.{ ScaledEmptyBorder, UIScale }
import com.sun.jna.Native
import com.sun.jna.platform.win32.{ User32, WinUser }
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinUser.GUITHREADINFO

// The settings dialog (Swing), built in code as in W10Wheel.NET (SettingsForm). A control changes
// its setting at once (then the dialog's changed is called, e.g. to store the properties), and
// shows the setting again when the dialog is refreshed. The texts are English (as in the menu)
// converted by conv to the current language. On the Swing thread.

// The kind of a note of a page (AddNote, AddStatus): its icon and its color. Warning: a setting
// does not work as it is set (e.g. no trigger), in the color of the texts; Info: an explanation
// (e.g. what a setting depends on), in gray; Plain: in gray without an icon (e.g. the state of the
// custom table, under the choices of the table).
enum NoteKind {
    case Info, Warning, Plain
}

// What a control does when the dialog is refreshed (show its setting) and retexted (set its texts
// in the current language)
private final case class Binding(refresh: () => Unit, retext: () => Unit)

private[hooktest] object SettingsUI {
    def ignore(): Unit = ()

    // The icon of the message boxes of the look and feel, as high as a line of text
    final class NoteIcon(var kind: NoteKind, sizeOf: () => Int) extends Icon {
        private def icon: Option[Icon] = kind match {
            case NoteKind.Warning => Option(UIManager.getIcon("OptionPane.warningIcon"))
            case NoteKind.Info => Option(UIManager.getIcon("OptionPane.informationIcon"))
            case NoteKind.Plain => None
        }

        def getIconWidth: Int = if (icon.isEmpty) 0 else sizeOf()
        def getIconHeight: Int = if (icon.isEmpty) 0 else sizeOf()

        def paintIcon(c: Component, g: Graphics, x: Int, y: Int): Unit = {
            icon.foreach(i => {
                val g2 = g.create().asInstanceOf[Graphics2D]
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                    g2.translate(x, y)
                    val s = sizeOf().toDouble / i.getIconHeight
                    g2.scale(s, s)
                    i.paintIcon(c, g2, 0, 0)
                }
                finally {
                    g2.dispose()
                }
            })
        }
    }

    // The headings of the cards, and the result of an action (addButton): larger than the names
    val HEADING_STYLE = "font: bold 140%"

    // A note with the icon of its kind before it (getNote: its kind and its text, already converted;
    // None: empty). It keeps the height of a line when empty: the page does not change its size.
    // indent: in the units of the UI (not scaled).
    // wrap: the text wraps to the width given (WrapLabel: in a card, on a page), else on one line
    def noteRow(getNote: () => Option[(NoteKind, String)], indent: Int, wrap: Boolean = false): (JComponent, Binding) = {
        val label = if (wrap) new WrapLabel(secondary = false) else new PlainLabel()
        Theme.setSmall(label)
        label.setText(" ")
        val icon = new NoteIcon(NoteKind.Plain, () => label.getFontMetrics(label.getFont).getHeight)
        label.setIcon(icon)
        label.setBorder(new ScaledEmptyBorder(0, indent, 0, 0))

        val show = () => {
            val note = getNote()
            label.setText(note.map(_._2).filter(_.nonEmpty).getOrElse(" "))
            icon.kind = note.map(_._1).getOrElse(NoteKind.Plain)
            // No gap without an icon: the text where the other texts start
            label.setIconTextGap(if (icon.getIconWidth == 0) 0 else UIScale.scale(4))
            label.setForeground(note match {
                case Some((NoteKind.Warning, _)) => Theme.color("Label.foreground", Color.BLACK)
                case _ => Theme.color("Label.disabledForeground", Color.GRAY)
            })
            label.revalidate()
            label.repaint()
        }
        (label, Binding(show, show))
    }

    // The shield of UAC at size (in the units of the UI) for each scale of the displays: the one of
    // the display is drawn (not a smaller one scaled up)
    def shieldIcon(size: Int): Option[Icon] = {
        val scales = Seq(1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0)
        val images = scales.flatMap(s => Admin.shieldImage(math.round(size * s).toInt))
        if (images.isEmpty) None
        else Some(new ImageIcon(new java.awt.image.BaseMultiResolutionImage(images*)))
    }

    // The working area of the display of a window (without the taskbar)
    def workingArea(w: Window): Rectangle = {
        val gc = w.getGraphicsConfiguration
        val b = gc.getBounds
        val in = Toolkit.getDefaultToolkit.getScreenInsets(gc)
        new Rectangle(b.x + in.left, b.y + in.top, b.width - in.left - in.right, b.height - in.top - in.bottom)
    }

    // A window moved into the working area of its display (as far as it fits)
    def moveIntoWorkingArea(w: Window): Unit = {
        val a = workingArea(w)
        val x = math.max(a.x, math.min(w.getX, a.x + a.width - w.getWidth))
        val y = math.max(a.y, math.min(w.getY, a.y + a.height - w.getHeight))
        if (x != w.getX || y != w.getY) w.setLocation(x, y)
    }

    // A window fitted to its contents (a text may have become wider or narrower, e.g. another
    // language), and kept on the screen
    def fit(w: Window): Unit = {
        if (w.isDisplayable && w.getPreferredSize != w.getSize) {
            w.pack()
            if (w.isVisible) moveIntoWorkingArea(w)
        }
    }

    // A window of a fixed size (packed) fitted to its contents, its list (scroll) as high as height,
    // or lower if the window would be higher than available (the height of the working area, e.g. at
    // 175% on a display of 1080 lines): the buttons under the list are not off the screen
    def fitList(w: Window, scroll: JScrollPane, height: Int, available: Int): Unit = {
        val d = scroll.getPreferredSize
        val others = w.getPreferredSize.height - d.height
        val h = math.max(UIScale.scale(100), math.min(height, available - others))
        if (h != d.height) {
            scroll.setPreferredSize(new Dimension(d.width, h))
            scroll.invalidate()
        }
        fit(w)
        // Not packed if its size is the same (e.g. the list lower for a text higher): laid out again
        w.validate()
    }

    // A window at the center of the display of the cursor
    def centerOnCursorDisplay(w: Window): Unit = {
        val pt = Option(MouseInfo.getPointerInfo).map(_.getLocation).getOrElse(new Point(0, 0))
        val gc = GraphicsEnvironment.getLocalGraphicsEnvironment.getScreenDevices
            .map(_.getDefaultConfiguration).find(_.getBounds.contains(pt))
            .getOrElse(w.getGraphicsConfiguration)
        val b = gc.getBounds
        w.setLocation(b.x + (b.width - w.getWidth) / 2, b.y + (b.height - w.getHeight) / 2)
    }

    // A button that opens a page in the browser (e.g. GitHub in About); url: read when clicked (the
    // README in the language then)
    def linkButton(url: () => String): JButton = {
        val b = new JButton()
        b.addActionListener(_ => {
            try Desktop.getDesktop.browse(new java.net.URI(url()))
            catch { case e: Exception => Logger.getLogger().warn(s"browse: $e") }
        })
        b
    }

    // A tooltip in HTML: the lines of the text, and the key on a line of its own
    def tipText(text: String, key: Option[String]): String = {
        def esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val lines = esc(text).replace("\n", "<br>")
        key match {
            case Some(k) => s"<html>$lines<br>($k)</html>"
            case None => s"<html>$lines</html>"
        }
    }
}

import SettingsUI._

// An item of the list of SettingsPage.addList: its text as it is shown now (toString: the text read
// by the accessibility of the list, searched by SearchedList), and whether it is found
private final case class ListRow(item: String, text: String, found: Boolean) {
    override def toString: String = text
}

// The list of SettingsPage.addList. A key typed selects the next item whose text shown starts with
// the keys typed within a second, as the list of Swing does, and as W10Wheel.NET's: a prefix, or the
// last key alone if no item starts with it (Swing's would then select nothing); the same key again:
// its next item. The search ends when the caret is moved otherwise (the arrow keys, Home..., a
// click) or the list loses the focus: Space then selects, not a search with a space.
private final class SearchedList(model: DefaultListModel[ListRow]) extends JList[ListRow](model) {
    import java.awt.event.KeyEvent

    private var typed = ""
    private var typedAt = 0L

    private def endSearch(): Unit = typed = ""

    addKeyListener(new java.awt.event.KeyAdapter {
        override def keyPressed(e: KeyEvent): Unit = e.getKeyCode match {
            case KeyEvent.VK_UP | KeyEvent.VK_DOWN | KeyEvent.VK_LEFT | KeyEvent.VK_RIGHT | KeyEvent.VK_PAGE_UP |
                 KeyEvent.VK_PAGE_DOWN | KeyEvent.VK_HOME | KeyEvent.VK_END | KeyEvent.VK_DELETE => endSearch()
            case _ => ()
        }
    })
    addMouseListener(new java.awt.event.MouseAdapter {
        override def mousePressed(e: java.awt.event.MouseEvent): Unit = endSearch()
    })
    addFocusListener(new java.awt.event.FocusAdapter {
        override def focusLost(e: java.awt.event.FocusEvent): Unit = endSearch()
    })

    private def isSearching(when: Long): Boolean = typed.nonEmpty && when - typedAt <= 1000

    // The keys typed are searched here, not by the search of the list's UI (they do not reach it).
    // Space pressed in a search is a key of the search, not the selection of the caret's item (the
    // caret may be on an item not selected, after a key that found none).
    override def processKeyEvent(e: KeyEvent): Unit = {
        val spaceInSearch = e.getID == KeyEvent.KEY_PRESSED && e.getKeyCode == KeyEvent.VK_SPACE &&
                            e.getModifiersEx == 0 && isSearching(e.getWhen)
        if (spaceInSearch || (e.getID == KeyEvent.KEY_TYPED && search(e)))
            e.consume()
        else
            super.processKeyEvent(e)
    }

    // Whether the key typed is one of the search (a Space out of a search is not: Space selects)
    private def search(e: KeyEvent): Boolean = {
        val c = e.getKeyChar
        if (c == KeyEvent.CHAR_UNDEFINED || Character.isISOControl(c) || e.isControlDown || e.isAltDown || e.isMetaDown)
            false
        else {
            val now = e.getWhen
            val searching = isSearching(now)
            if (c == ' ' && !searching)
                // Consumed: the list's own search would search a space
                true
            else {
                val key = c.toString
                typed = if (searching) typed + key else key
                typedAt = now
                // The same key repeated (in any case, as searched): its next item, as with a single key
                val repeated = typed.length > 1 && typed.forall(_.toString.equalsIgnoreCase(key))
                val prefix = if (repeated) key else typed
                val count = model.size
                if (count > 0) {
                    // The caret: the item with the focus
                    val lead = getLeadSelectionIndex
                    val current = if (lead >= 0 && lead < count) lead else 0
                    // From the next item for a search of one key if the caret's is selected, else
                    // from the caret's (e.g. the list just focused with none selected)
                    def find(p: String): Option[Int] = {
                        val start = if (p.length == 1 && isSelectedIndex(current)) current + 1 else current
                        (0 until count).map(k => (start + k) % count)
                            .find(i => model.get(i).text.regionMatches(true, 0, p, 0, p.length))
                    }
                    val found = find(prefix) match {
                        case None if prefix.length > 1 =>
                            // No item starts with the keys typed: a new search from the last key
                            typed = key
                            find(key)
                        case found => found
                    }
                    found.foreach(i => {
                        setSelectedIndex(i)
                        ensureIndexIsVisible(i)
                    })
                }
                true
            }
        }
    }
}

// The text typed in the search of the dialog
private[hooktest] final class SettingsSearch(typed: String) {
    import SettingsSearch.fold

    private val query = fold(typed.strip)

    def isEmpty: Boolean = query.isEmpty

    def matches(text: String): Boolean = fold(text).contains(query)
}

private[hooktest] object SettingsSearch {
    // A text as it is compared: in any case, full or half width (NFKC), hiragana or katakana
    private def fold(text: String): String =
        java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
            .toLowerCase(java.util.Locale.ROOT)
            .map(c => if (c >= '\u30a1' && c <= '\u30f6') (c - 0x60).toChar else c)
}

// The tooltip shown ends, and one about to be shown is not (until the mouse moves again): as by a press
// of a mouse button (setEnabled leaves the latter, which would be of where the mouse was). Swing ends it
// as the mouse leaves what it is of, not when that is hidden or moved under the mouse (e.g. by a key):
// it would stay over something else.
private[hooktest] def hideToolTip(): Unit =
    ToolTipManager.sharedInstance.mousePressed(toolTipPress)

// The press given by hideToolTip, of no component of W10Wheel: ToolTipManager does not look at it. Made
// once (hideToolTip is called for each move of a scroll).
private lazy val toolTipPress = new MouseEvent(new JPanel, MouseEvent.MOUSE_PRESSED, 0, 0, 0, 0, 1, false)

// The tooltip of c (null: none) changed: that shown until now ends, it would stay as it was
private[hooktest] def changeToolTip(c: JComponent, tip: String): Unit = {
    val before = c.getToolTipText
    if (before != tip) {
        c.setToolTipText(tip)
        if (before != null) hideToolTip()
    }
}

// The tooltip ends when what is in scroll moves (by a key, the wheel...)
private[hooktest] def hideToolTipByScroll(scroll: JScrollPane): Unit =
    scroll.getViewport.addChangeListener(_ => hideToolTip())

// The settings of the item selected in a list (SettingsPage.addList), under it. title: that of an item
// (from the item and its text in the list), already converted; hint: the text while none or several are
// selected (English); add: adds the settings to the page, those of the item it is given (None while they
// are not shown).
final class ListDetails(val title: (String, String) => String, val hint: String,
                        val add: (SettingsPage, () => Option[String]) => Unit)

// A page: a card for each setting (Card), one under another: its name and its explanation (tip: an
// English text, converted as the other texts) on the left, its control on the right (a switch for
// an on/off setting). A change by the user sets the setting and calls changed (changedLater for a
// number); a change by refresh (isRefreshing) does not. isReloading: the settings have been loaded
// (Reload, a switch of the properties): a number being typed is dropped. key: the name of the
// setting in the properties file, shown as the tooltip of the card (to find it in the file and the
// Readme). grid: the panel of the page (its layout is set here). withRefreshing: runs what sets the
// controls from the settings (isRefreshing meanwhile).
final class SettingsPage private[hooktest] (conv: String => String, grid: JPanel, register: Binding => Unit,
                                            isRefreshing: () => Boolean, changed: () => Unit,
                                            changedLater: () => Unit, setTip: (JComponent, String, Option[String]) => Unit,
                                            isReloading: () => Boolean, spinners: ArrayBuffer[JSpinner],
                                            beforeAction: () => Unit, withRefreshing: (() => Unit) => Unit) {
    private val layout = grid.getLayout match {
        case l: StackLayout => l
        case _ =>
            val l = new StackLayout
            grid.setLayout(l)
            l
    }

    private var gap = false
    // The card added last: a status follows its setting in it (addStatus), a list its heading
    private var lastCard: Option[CardParts] = None
    private val cards = ArrayBuffer.empty[CardParts]
    // The notes out of the cards that are of some settings (addNote), with the cards of these
    private val notes = ArrayBuffer.empty[(JComponent, Seq[CardParts])]
    // The other rows out of the cards that are not always shown, with when they are (addTitle, addHint)
    private val rowsShownIf = ArrayBuffer.empty[(JComponent, () => Boolean)]
    // The pages in this one (addDetails): not found by the search setting by setting, shown with the
    // list they are of, by the uses of their own settings
    private val inner = ArrayBuffer.empty[SettingsPage]

    // In the units of the UI (not scaled): the indent of an option of the setting above, the spaces
    // between the cards, and between the groups of settings (addGap)
    private val INDENT = 28
    private val CARD_GAP = 4
    private val GROUP_GAP = 20

    private def addRow(c: JComponent, indent: Boolean = false, top: Int = CARD_GAP): Unit = {
        grid.add(c, RowPlace(top, if (indent) INDENT else 0, if (gap) Some(GROUP_GAP) else None))
        gap = false
    }

    // The search of the dialog: the cards found listed, the others not (all listed if the search is
    // empty, or has found the page by its name: pageFound). Whether any is: if none, the page is left
    // as it is (it is not shown). The notes of the page are shown with any of them, those of some
    // settings with these only (showUsed).
    private[hooktest] def search(query: SettingsSearch, pageFound: Boolean): Boolean = {
        val found = cards.map(c => !query.isEmpty &&
                                   (c.words.exists(w => query.matches(conv(w))) || c.keys.exists(query.matches)))
        val whole = query.isEmpty || pageFound
        val any = whole || found.contains(true)
        if (any) {
            cards.zip(found).foreach { case (c, b) =>
                c.found = b
                c.listed = whole || b
            }
            showUsed()
        }
        any
    }

    // Shows the cards listed that have a use (CardParts.used) or were found, and the others not, and
    // the notes of some settings with any of these: after a search, and after the controls have been
    // refreshed. Whether a card shown, or its body, is not any more.
    private[hooktest] def showUsed(): Boolean = {
        def parts = cards.flatMap(c => c.card +: c.body.map(_._1).toSeq)
        val before = parts.filter(_.isVisible)
        cards.foreach(c => {
            c.card.setVisible(c.listed && (c.found || c.used()))
            c.body.foreach { case (body, used) => body.setVisible(c.found || used()) }
        })
        notes.foreach { case (note, of) => note.setVisible(of.exists(_.card.isVisible)) }
        rowsShownIf.foreach { case (row, shownIf) => row.setVisible(shownIf()) }
        val hiddenInside = inner.map(_.showUsed()).contains(true)
        val grouped = cards.forall(_.listed)
        if (layout.grouped != grouped) {
            layout.grouped = grouped
            grid.revalidate()
            grid.repaint()
        }
        hiddenInside || before.exists(!_.isVisible)
    }

    private def keyTip(cs: Seq[JComponent], key: Option[String]): Unit =
        key.foreach(k => cs.foreach(_.setToolTipText(k)))

    // A card and its parts that are enabled and disabled with its setting (texts). What the search
    // finds it by: words, its texts (English, converted when they are searched); keys, its names in
    // the properties file.
    private final class CardParts(val card: Card, val title: Option[JLabel], val desc: Option[WrapLabel]) {
        val words = ArrayBuffer.empty[String]
        val keys = ArrayBuffer.empty[String]

        // Whether the setting has a use with the others of its page (shownIf of the add methods), and
        // the body of the card that has one only with it (e.g. the keys of the keyboard trigger while
        // it is on): else not shown
        var used: () => Boolean = () => true
        var body: Option[(JComponent, () => Boolean)] = None
        // Set by the search: whether it is one of those listed, and whether it was found itself (not
        // only the name of its page): shown then also without a use (disabled), as it was looked for
        var listed = true
        var found = false

        def texts: Seq[JComponent] = title.toSeq ++ desc.toSeq
    }

    // A card added to the page: its name (none: the explanation alone, e.g. of a button), its
    // explanation in gray under it, smaller. heading: the name larger and bold (what a list is for);
    // titleIcon: the icon of a note before the name (e.g. a warning that the button answers);
    // beside: controls after the name, on its line (the explanation as wide as the card).
    private def addCard(title: Option[String], tip: Option[String], key: Option[String], indent: Boolean,
                        heading: Boolean = false, titleIcon: Option[NoteKind] = None,
                        beside: Option[JComponent] = None): CardParts = {
        val card = new Card
        val t = title.map(engText => {
            // Wrapped as the explanation: a long name (e.g. a warning before a button) is not cut
            val l = if (beside.isEmpty) new WrapLabel(secondary = false) else new PlainLabel()
            if (heading) l.putClientProperty(FlatClientProperties.STYLE, HEADING_STYLE)
            titleIcon.foreach(kind => {
                l.setIcon(new NoteIcon(kind, () => l.getFontMetrics(l.getFont).getHeight))
                l.setIconTextGap(UIScale.scale(4))
            })
            register(Binding(ignore, () => l.setText(conv(engText))))
            card.addText(beside.map(c => row(Seq(l, c), 16)).getOrElse(l))
            l
        })
        val d = tip.map(engText => {
            val l = new WrapLabel(secondary = true)
            Theme.setSmall(l)
            register(Binding(ignore, () => l.setText(conv(engText))))
            card.addText(l)
            l
        })
        keyTip(Seq(card) ++ t.toSeq ++ d.toSeq, key)
        addRow(card, indent)
        val parts = new CardParts(card, t, d)
        parts.words ++= title ++ tip
        parts.keys ++= key
        cards += parts
        lastCard = Some(parts)
        parts
    }

    // The control of a card: on its right, named by the card's name (the accessibility reads it) and
    // explained by its explanation
    private def setControl(parts: CardParts, control: JComponent, named: Option[JComponent] = None,
                           tip: Option[String] = None): Unit = {
        parts.card.setControl(control)
        describe(parts, named.getOrElse(control), tip)
        keyTip(Seq(control), Option(parts.card.getToolTipText))
    }

    // The control that the name and the explanation of a card are of (for the accessibility)
    private def describe(parts: CardParts, target: JComponent, tip: Option[String]): Unit = {
        parts.title.foreach(_.setLabelFor(target))
        tip.foreach(engText => register(Binding(ignore,
            () => target.getAccessibleContext.setAccessibleDescription(conv(engText)))))
    }

    // The card shown only while its setting has a use with the others of its page (shownIf: e.g. Dragged
    // Lock for a drag trigger), and what is returned: whether the setting can be changed (also enabled:
    // what does not depend on its page, e.g. a setting of another page); None: always. The search shows
    // it also without a use, disabled.
    private def usedIf(parts: CardParts, shownIf: Option[() => Boolean],
                       enabled: Option[() => Boolean]): Option[() => Boolean] = {
        shownIf.foreach(f => parts.used = f)
        val conditions = shownIf.toSeq ++ enabled
        if (conditions.isEmpty) None else Some(() => conditions.forall(_()))
    }

    private def enableWith(cs: Seq[JComponent], enabled: Option[() => Boolean]): Unit =
        enabled.foreach(f => register(Binding(() => {
            val b = f()
            cs.foreach(_.setEnabled(b))
        }, ignore)))

    private def onChange(set: () => Unit): Unit = {
        if (!isRefreshing()) {
            set()
            changed()
        }
    }

    // items: the IDs of the choices and their texts; isCurrent: whether the ID is the setting
    private def comboBox(items: Seq[(String, String)], isCurrent: String => Boolean, set: String => Unit) =
        comboBoxOf(items.map { case (id, engText) => id -> (() => conv(engText)) }, None, isCurrent, set)

    // The same with texts already converted, read again at each refresh (they may follow the settings).
    // widest: the other texts that the items may have (its width does not change with them), None if
    // they have no other.
    private def comboBoxOf(items: Seq[(String, () => String)], widest: Option[() => Seq[String]],
                           isCurrent: String => Boolean, set: String => Unit) = {
        val ids = items.map(_._1)
        val cb = new PlainComboBox[String]
        cb.addActionListener(_ => {
            val i = cb.getSelectedIndex
            // Also when the current choice is chosen again (e.g. to hear the notch sound again)
            if (i >= 0) onChange(() => set(ids(i)))
        })
        def texts = items.map(_._2())
        def fill(): Unit = {
            cb.removeAllItems()
            texts.foreach(cb.addItem)
        }
        register(Binding(
            () => {
                if (widest.isDefined && texts != (0 until cb.getItemCount).map(cb.getItemAt)) fill()
                cb.setSelectedIndex(ids.indexWhere(isCurrent))
            },
            () => {
                fill()
                widest.foreach(others => {
                    val fm = cb.getFontMetrics(cb.getFont)
                    cb.setPrototypeDisplayValue((texts ++ others()).maxBy(fm.stringWidth))
                })
            }))
        cb
    }

    private def checkBox(engText: String, get: () => Boolean, set: Boolean => Unit) = {
        val cb = new JCheckBox()
        // Only by the user (not setSelected)
        cb.addActionListener(_ => onChange(() => set(cb.isSelected)))
        register(Binding(() => cb.setSelected(get()), () => cb.setText(conv(engText))))
        cb
    }

    private def toggle(get: () => Boolean, set: Boolean => Unit) = {
        val sw = new ToggleSwitch()
        // Only by the user (not setSelected)
        sw.addActionListener(_ => onChange(() => set(sw.isSelected)))
        register(Binding(() => sw.setSelected(get()), ignore))
        sw
    }

    private def row(cs: Seq[JComponent], gap: Int = 6): JPanel = {
        val panel = new JPanel()
        panel.setLayout(new BoxLayout(panel, BoxLayout.X_AXIS))
        panel.setOpaque(false)
        cs.zipWithIndex.foreach { case (c, i) =>
            if (i > 0) panel.add(Box.createHorizontalStrut(UIScale.scale(gap)))
            c.setAlignmentY(Component.CENTER_ALIGNMENT)
            panel.add(c)
        }
        panel
    }

    // A note out of the cards (e.g. what the settings of the page depend on). settings: as below.
    private def addNote(getNote: () => Option[(NoteKind, String)], indent: Boolean, settings: Int): Unit = {
        val (c, binding) = noteRow(getNote, if (indent) INDENT else 0, wrap = true)
        register(binding)
        c.setBorder(BorderFactory.createCompoundBorder(c.getBorder, new ScaledEmptyBorder(0, 4, 0, 0)))
        addRow(c, top = 10)
        if (settings > 0) notes += ((c, cards.takeRight(settings).toSeq))
        lastCard = None
    }

    def addGap(): Unit =
        gap = true

    // A title in the page, out of the cards, on one line (its end left out if it is longer than it).
    // getText: the text, already converted, that follows the settings. Returns what shows it again
    // alone.
    private def addTitle(getText: () => String, shownIf: () => Boolean): () => Unit = {
        val l = new PlainLabel()
        l.putClientProperty(FlatClientProperties.STYLE, HEADING_STYLE)
        l.setBorder(new ScaledEmptyBorder(0, 4, 4, 4))
        val show = () => l.setText(getText())
        register(Binding(show, ignore))
        addRow(l)
        rowsShownIf += ((l, shownIf))
        show
    }

    // A text of the page, out of the cards, while it has a use (e.g. what to do to see the settings)
    private def addHint(engText: String, shownIf: () => Boolean): Unit = {
        val (c, binding) = noteRow(() => Some((NoteKind.Plain, conv(engText))), 4, wrap = true)
        register(binding)
        addRow(c)
        rowsShownIf += ((c, shownIf))
    }

    // The settings of the item selected in a list (ListDetails), under its card (list), in a page in this
    // one. chosen: the item whose settings are shown; textOf: its text in the list. Returns what shows
    // them again (another item chosen), and what shows their title alone.
    private def addDetails(list: CardParts, details: ListDetails, chosen: () => Option[String],
                           textOf: String => String): (() => Unit, () => Unit) = {
        val panel = new RowsPanel
        val bindings = ArrayBuffer.empty[Binding]
        val page = new SettingsPage(conv, panel, b => { bindings += b; register(b) }, isRefreshing, changed, changedLater,
                                    setTip, isReloading, spinners, beforeAction, withRefreshing)
        val showTitle = page.addTitle(() => chosen().map(item => details.title(item, textOf(item))).getOrElse(" "),
                                      () => chosen().isDefined)
        details.add(page, chosen)
        page.cards.foreach(c => {
            val used = c.used
            c.used = () => chosen().isDefined && used()
        })
        page.addHint(details.hint, () => chosen().isEmpty)
        inner += page
        addRow(panel, top = GROUP_GAP)
        notes += ((panel, Seq(list)))
        lastCard = None
        (() => {
            withRefreshing(() => bindings.foreach(_.refresh()))
            if (page.showUsed()) hideToolTip()
        }, showTitle)
    }

    // A heading at the top of the page, larger and bold (e.g. what a list of programs is for, to
    // tell the pages of the lists apart), with its explanation (tip) under it: the card of a list
    // added next (addList)
    def addHeading(engText: String, tip: Option[String] = None): Unit =
        addCard(Some(engText), tip, None, indent = false, heading = true)

    // shownIf: whether it has a use with the other settings of its page (e.g. Dragged Lock for a drag
    // trigger only), else its card is not shown; enabled: whether it can be changed, for a reason not
    // on its page (e.g. a setting of another page), else its card is grayed, a text of the page telling
    // why; indent: an option of the setting above (e.g. of the mouse trigger)
    def addCheck(engText: String, get: () => Boolean, set: Boolean => Unit, enabled: Option[() => Boolean] = None,
                 shownIf: Option[() => Boolean] = None, indent: Boolean = false, tip: Option[String] = None,
                 key: Option[String] = None): Unit = {
        val parts = addCard(Some(engText), tip, key, indent)
        val sw = toggle(get, set)
        setControl(parts, sw, tip = tip)
        enableWith(parts.texts :+ sw, usedIf(parts, shownIf, enabled))
    }

    // A switch of an action, not of a setting (e.g. the auto start, registered when it is turned
    // on): get, what it shows (e.g. registered); toggled, called with what the user turned it to
    // (nothing stored: the action refreshes the dialog when it is done). enabled: as addCheck.
    def addSwitch(engText: String, get: () => Boolean, toggled: Boolean => Unit,
                  enabled: Option[() => Boolean] = None, tip: Option[String] = None): Unit = {
        val parts = addCard(Some(engText), tip, None, indent = false)
        val sw = new ToggleSwitch()
        sw.addActionListener(_ => if (!isRefreshing()) {
            beforeAction()
            toggled(sw.isSelected)
        })
        register(Binding(() => sw.setSelected(get()), ignore))
        setControl(parts, sw, tip = tip)
        enableWith(parts.texts :+ sw, enabled)
    }

    // A card of facts (e.g. About): its heading, then each name (converted) and its value (read
    // when the texts are set, e.g. Yes or No in the language); links: a text and the page it opens
    // in the browser, the buttons on the right of the heading
    def addInfo(heading: String, rows: Seq[(String, () => String)], links: Seq[(String, () => String)] = Nil): Unit = {
        val parts = addCard(Some(heading), None, None, indent = false, heading = true)
        val grid = new JPanel(new GridBagLayout())
        grid.setOpaque(false)
        rows.zipWithIndex.foreach { case ((name, value), i) =>
            val n = new PlainLabel()
            n.putClientProperty(FlatClientProperties.STYLE, "foreground: $Label.disabledForeground")
            val v = new PlainLabel()
            register(Binding(ignore, () => {
                n.setText(conv(name))
                v.setText(value())
            }))
            val gc = new GridBagConstraints()
            gc.gridy = i
            gc.anchor = GridBagConstraints.LINE_START
            gc.insets = new Insets(UIScale.scale(2), 0, UIScale.scale(2), UIScale.scale(24))
            grid.add(n, gc)
            val gv = new GridBagConstraints()
            gv.gridy = i
            gv.gridx = 1
            gv.weightx = 1
            gv.anchor = GridBagConstraints.LINE_START
            gv.insets = new Insets(UIScale.scale(2), 0, UIScale.scale(2), 0)
            grid.add(v, gv)
        }
        parts.words ++= rows.map(_._1)
        if (links.nonEmpty) parts.card.setControl(side(linkButtons(parts, links)))
        parts.card.setBody(grid)
    }

    // The buttons of links on a card (each a text and the page it opens in the browser), found by
    // the search
    private def linkButtons(parts: CardParts, links: Seq[(String, () => String)]): Seq[JButton] =
        links.map { case (engText, url) =>
            val b = linkButton(url)
            register(Binding(ignore, () => b.setText(conv(engText))))
            parts.words += engText
            b
        }

    // The buttons on the right of a card, side by side, as wide as each other
    private def side(buttons: Seq[JButton]): JPanel = {
        val panel = new JPanel(new GridLayout(1, 0, UIScale.scale(6), 0))
        panel.setOpaque(false)
        buttons.foreach(panel.add(_))
        panel
    }

    // Check boxes side by side after the label, on its line in its card (e.g. the modifier keys of
    // the drag triggers; the explanation under them as wide as the card): each its text, how it is
    // read and set. enabled, shownIf, indent: as addCheck, for all.
    def addChecks(labelText: String, checks: Seq[(String, () => Boolean, Boolean => Unit)],
                  enabled: Option[() => Boolean] = None, shownIf: Option[() => Boolean] = None,
                  indent: Boolean = false, tip: Option[String] = None, key: Option[String] = None): Unit = {
        val made = checks.map { case (engText, get, set) =>
            val cb = checkBox(engText, get, set)
            cb.setOpaque(false)
            keyTip(Seq(cb), key)
            cb
        }
        val parts = addCard(Some(labelText), tip, key, indent, beside = Some(row(made, 12)))
        parts.words ++= checks.map(_._1)
        made.headOption.foreach(describe(parts, _, tip))
        enableWith(parts.texts ++ made, usedIf(parts, shownIf, enabled))
    }

    // A setting (main: its control, e.g. a switch) with the control of a choice of it (input), shown while
    // it has a use (choiceShown, e.g. the switch is on): main on the right of the name and the
    // explanation, input on a line under them after choiceText, its name (as in the settings of Windows:
    // the explanation is not narrowed by input). value: what input is set to, if it does not show it,
    // before it. choices: their texts, for the search. choiceEnabled: whether input can be changed; None:
    // as main, while it has a use. enabled, shownIf: as addCheck.
    private def addChoiceWith(engText: String, main: JComponent, choiceText: String,
                              choices: Seq[String], value: Option[JLabel], input: JComponent,
                              choiceShown: () => Boolean, choiceEnabled: Option[() => Boolean],
                              enabled: Option[() => Boolean], shownIf: Option[() => Boolean],
                              tip: Option[String], key: Option[String]): Unit = {
        val parts = addCard(Some(engText), tip, key, indent = false)
        val usable = usedIf(parts, shownIf, enabled)
        parts.words ++= choiceText +: choices
        val choice = new PlainLabel()
        choice.setLabelFor(input)
        val made = Seq[JComponent](choice) ++ value ++ Seq(input)
        // The input enabled while it has a use: the search shows it also when it has none
        register(Binding(() => {
            val b = usable.forall(_())
            parts.texts.foreach(_.setEnabled(b))
            main.setEnabled(b)
            val c = choiceEnabled.map(_()).getOrElse(b && choiceShown())
            made.foreach(_.setEnabled(c))
        }, () => choice.setText(conv(choiceText))))
        setControl(parts, main, tip = tip)
        val body = new JPanel(new BorderLayout(UIScale.scale(16), 0))
        body.setOpaque(false)
        body.add(choice, BorderLayout.CENTER)
        body.add(value.map(v => row(Seq(v, input), 8)).getOrElse(input), BorderLayout.EAST)
        keyTip(made, key)
        parts.card.setBody(body)
        parts.body = Some((body, choiceShown))
    }

    // A setting turned on and off, with the control of its choice (addChoiceWith), shown while it is on
    // (e.g. the keyboard trigger and its key)
    private def addCheckWith(engText: String, get: () => Boolean, set: Boolean => Unit, choiceText: String,
                             choices: Seq[String], value: Option[JLabel], input: JComponent,
                             choiceShown: Option[() => Boolean], choiceEnabled: Option[() => Boolean],
                             enabled: Option[() => Boolean], shownIf: Option[() => Boolean],
                             tip: Option[String], key: Option[String]): Unit = {
        val sw = toggle(get, set)
        addChoiceWith(engText, sw, choiceText, choices, value, input, choiceShown.getOrElse(() => sw.isSelected),
                      choiceEnabled, enabled, shownIf, tip, key)
    }

    // A setting turned on and off, with the box of its choice (addCheckWith)
    def addCheckComboBox(engText: String, get: () => Boolean, set: Boolean => Unit, choiceText: String,
                         items: Seq[(String, String)], isCurrent: String => Boolean, setItem: String => Unit,
                         enabled: Option[() => Boolean] = None, shownIf: Option[() => Boolean] = None,
                         tip: Option[String] = None, key: Option[String] = None): Unit = {
        val cb = comboBox(items, isCurrent, setItem)
        cb.putClientProperty(FlatClientProperties.MINIMUM_WIDTH, Integer.valueOf(160))
        addCheckWith(engText, get, set, choiceText, items.map(_._2), None, cb, None, None, enabled, shownIf, tip, key)
    }

    // A slider of a number from low to up by step, and the label of its number with its unit (e.g. %),
    // to be shown before it: for a number that means little by itself (e.g. a strength, a volume). For
    // the others: addNumber.
    // chosen: called when the user has chosen a number, at each change by the keys or the wheel, but
    // once at the end of a drag (e.g. to play it).
    private def slider(low: Int, up: Int, step: Int, unit: String, get: () => Int, set: Int => Unit,
                       chosen: () => Unit): (NumberSlider, JLabel) = {
        val s = new NumberSlider(low, up, step)
        def textOf(n: Int) = s"$n$unit"
        val value = new NumberLabel(textOf(up))
        value.setText(textOf(s.getValue))
        s.addChangeListener(_ => {
            value.setText(textOf(s.getValue))
            if (!isRefreshing()) {
                // Applied at once, stored a little later: a drag changes it many times (as addNumber)
                if (s.getValue != get()) {
                    set(s.getValue)
                    changedLater()
                }
                // Told also at the end of a drag, the number not changed since its last move
                if (!s.getValueIsAdjusting) chosen()
            }
        })
        register(Binding(() => s.setValue(get()), ignore))
        (s, value)
    }

    // A setting turned on and off, with the slider of its number (addCheckWith, slider). choiceShown,
    // choiceEnabled: whether the number has a use and can be changed, if not only by the switch
    // (addChoiceWith).
    def addCheckSlider(engText: String, get: () => Boolean, set: Boolean => Unit, choiceText: String,
                       low: Int, up: Int, getNumber: () => Int, setNumber: Int => Unit,
                       choiceShown: Option[() => Boolean] = None, choiceEnabled: Option[() => Boolean] = None,
                       enabled: Option[() => Boolean] = None, shownIf: Option[() => Boolean] = None,
                       tip: Option[String] = None, key: Option[String] = None): Unit = {
        val (s, value) = slider(low, up, 1, "", getNumber, setNumber, ignore)
        addCheckWith(engText, get, set, choiceText, Nil, Some(value), s, choiceShown, choiceEnabled, enabled, shownIf,
                     tip, key)
    }

    // A box of choices whose texts follow the settings (comboBoxOf). enabled, shownIf: as addCheck.
    def addChoice(engText: String, items: Seq[(String, () => String)], widest: () => Seq[String],
                  isCurrent: String => Boolean, set: String => Unit,
                  enabled: Option[() => Boolean] = None, shownIf: Option[() => Boolean] = None,
                  key: Option[String] = None): Unit = {
        val parts = addCard(Some(engText), None, key, indent = false)
        val cb = comboBoxOf(items, Some(widest), isCurrent, set)
        enableWith(parts.texts :+ cb, usedIf(parts, shownIf, enabled))
        setControl(parts, cb)
    }

    // As addChoice, with the slider of a number shown with one of the choices (choiceShown)
    def addChoiceSlider(engText: String, items: Seq[(String, () => String)], widest: () => Seq[String],
                        isCurrent: String => Boolean, set: String => Unit,
                        choiceText: String, low: Int, up: Int, step: Int, unit: String,
                        getNumber: () => Int, setNumber: Int => Unit, choiceShown: () => Boolean,
                        enabled: Option[() => Boolean] = None, shownIf: Option[() => Boolean] = None,
                        key: Option[String] = None): Unit = {
        val cb = comboBoxOf(items, Some(widest), isCurrent, set)
        val (s, value) = slider(low, up, step, unit, getNumber, setNumber, ignore)
        addChoiceWith(engText, cb, choiceText, Nil, Some(value), s, choiceShown, None, enabled, shownIf, None, key)
    }

    // A number set with a slider in its card (slider), by step, with its unit (e.g. %). enabled,
    // shownIf: as addCheck.
    def addSlider(name: String, low: Int, up: Int, get: () => Int, set: Int => Unit,
                  step: Int = 1, unit: String = "", chosen: () => Unit = ignore, enabled: Option[() => Boolean] = None,
                  shownIf: Option[() => Boolean] = None, tip: Option[String] = None,
                  key: Option[String] = None): Unit = {
        val parts = addCard(Some(name), tip, key, indent = false)
        val (s, value) = slider(low, up, step, unit, get, set, chosen)
        enableWith(parts.texts ++ Seq[JComponent](value, s), usedIf(parts, shownIf, enabled))
        keyTip(Seq(value, s), key)
        setControl(parts, row(Seq(value, s), 8), named = Some(s), tip = tip)
    }

    // A button of an action (e.g. Restart as administrator), with the shield of UAC before its text
    // if shield (as high as a line of its text, drawn by Windows at the scale of the display), on a
    // card with its explanation (tip). enabled: as addCheck (e.g. not while the action is in
    // progress); shownIf: as addCheck; indent: as addCheck (e.g. an action of the choice above).
    // warning: the name of the card, after the warning icon (what the button is for, e.g. not running as administrator),
    // shown as it is while the button is disabled. links: more buttons after it, as those of addInfo.
    // result: what the action has come to (its kind and its text, already converted; None if none), in
    // place of the explanation, bold and larger: seen when it comes. key: the settings that the action
    // makes (e.g. those of the custom table).
    def addButton(engText: String, onClick: () => Unit, shield: Boolean = false,
                  enabled: Option[() => Boolean] = None, shownIf: Option[() => Boolean] = None,
                  tip: Option[String] = None, indent: Boolean = false,
                  warning: Option[String] = None, links: Seq[(String, () => String)] = Nil,
                  result: Option[() => Option[(NoteKind, String)]] = None, key: Option[String] = None): Unit = {
        val parts = addCard(warning, tip, key, indent, titleIcon = warning.map(_ => NoteKind.Warning))
        val usable = usedIf(parts, shownIf, enabled)
        parts.words += engText
        val b = new JButton()
        // A number waiting to be stored first, as the buttons of the dialog do
        b.addActionListener(_ => {
            beforeAction()
            onClick()
        })
        register(Binding(
            () => usable.foreach(f => {
                val e = f()
                b.setEnabled(e)
                parts.desc.foreach(_.setEnabled(e))
            }),
            () => {
                b.setText(conv(engText))
                if (shield) shieldIcon(b.getFontMetrics(b.getFont).getHeight).foreach(b.setIcon)
            }))
        result.foreach(addResult(parts, _))
        if (links.isEmpty) setControl(parts, b, tip = tip)
        else setControl(parts, side(b +: linkButtons(parts, links)), named = Some(b), tip = tip)
    }

    // The result of the action of a card (addButton), in place of its explanation while there is one
    private def addResult(parts: CardParts, get: () => Option[(NoteKind, String)]): Unit = {
        val l = new WrapLabel(secondary = false)
        l.putClientProperty(FlatClientProperties.STYLE, HEADING_STYLE)
        val icon = new NoteIcon(NoteKind.Plain, () => l.getFontMetrics(l.getFont).getHeight)
        l.setIcon(icon)
        l.setIconTextGap(UIScale.scale(4))
        parts.card.addText(l)
        register(Binding(() => {
            val res = get()
            res.foreach { case (kind, text) =>
                icon.kind = kind
                l.setText(text)
            }
            l.setVisible(res.isDefined)
            parts.desc.foreach(_.setVisible(res.isEmpty))
            // The icon may have changed alone
            l.revalidate()
            l.repaint()
        }, ignore))
    }

    // A short note (e.g. what a setting of the page depends on), out of the cards. settings: of how
    // many settings above it, shown with any of them (e.g. found by the search); 0: of the page,
    // always shown.
    def addNote(engText: String, kind: NoteKind = NoteKind.Info, settings: Int = 0): Unit =
        addNote(() => Some((kind, conv(engText))), false, settings)

    // A note that follows the settings (its kind and its text, already converted; None if none):
    // e.g. the state of the custom table. inCard: in the card of the setting above (not shown when
    // there is none, nor while the card is not), else out of the cards (e.g. why the page's settings do nothing).
    def addStatus(getNote: () => Option[(NoteKind, String)], indent: Boolean = false, inCard: Boolean = true): Unit =
        lastCard match {
            case Some(parts) if inCard =>
                val (c, binding) = noteRow(getNote, 0, wrap = true)
                register(binding)
                register(Binding(() => c.setVisible(getNote().exists(_._2.nonEmpty)), ignore))
                parts.card.addText(c)
            case _ =>
                addNote(getNote, indent, 0)
        }

    // A number out of its range cannot be entered (the box goes back to the number). enabled, shownIf:
    // as addCheck; unit: shown after the range (e.g. ms), under the box.
    def addNumber(name: String, low: Int, up: Int, get: () => Int, set: Int => Unit,
                  enabled: Option[() => Boolean] = None, shownIf: Option[() => Boolean] = None,
                  unit: Option[String] = None, tip: Option[String] = None, key: Option[String] = None): Unit = {
        val parts = addCard(Some(name), tip, key, indent = false)
        val model = new SpinnerNumberModel(low, low, up, 1)
        val sp = new JSpinner(model)
        // No thousands separator
        val editor = new JSpinner.NumberEditor(sp, "#")
        sp.setEditor(editor)
        val field = editor.getTextField
        field.setColumns(5)
        field.setHorizontalAlignment(SwingConstants.CENTER)
        // Esc is the dialog's, which sets the number being typed (SettingsDialog.escape): the box would
        // drop it, and take the key ("none": no action)
        field.getInputMap.put(KeyStroke.getKeyStroke("ESCAPE"), "none")
        // Wider than the boxes of the forms: the number is the setting
        sp.putClientProperty(FlatClientProperties.MINIMUM_WIDTH, Integer.valueOf(120))
        spinners += sp

        sp.addChangeListener(_ => {
            // Applied at once, stored a little later: holding a button of the box changes it many
            // times
            if (!isRefreshing()) {
                set(model.getNumber.intValue)
                changedLater()
            }
        })
        register(Binding(
            () => {
                val v = Math.clamp(get().toLong, low, up)
                // Only if the setting has changed, or the settings have been loaded (Reload,
                // --sendReloadProp: the file is taken, even if its number is the same): a number
                // being typed is dropped. Otherwise it is left as typed, set when it is entered.
                if (v != model.getNumber.intValue || isReloading()) {
                    model.setValue(Integer.valueOf(v))
                    field.setValue(Integer.valueOf(v))
                }
            },
            ignore))

        // The range under the box, smaller
        val rangeText = unit match {
            case Some(u) => s"$low - $up $u"
            case None => s"$low - $up"
        }
        val range = new PlainLabel(rangeText, SwingConstants.CENTER)
        Theme.setSmall(range)
        range.putClientProperty(FlatClientProperties.STYLE, "foreground: $Label.disabledForeground")
        val box = new JPanel(new BorderLayout(0, UIScale.scale(3)))
        box.setOpaque(false)
        box.add(sp, BorderLayout.CENTER)
        box.add(range, BorderLayout.SOUTH)
        enableWith(parts.texts ++ Seq[JComponent](sp, range), usedIf(parts, shownIf, enabled))
        keyTip(Seq(sp, field), key)
        setControl(parts, box, named = Some(field), tip = tip)
    }

    def addComboBox(engText: String, items: Seq[(String, String)], isCurrent: String => Boolean, set: String => Unit,
                    tip: Option[String] = None, key: Option[String] = None): Unit = {
        val parts = addCard(Some(engText), tip, key, indent = false)
        parts.words ++= items.map(_._2)
        val cb = comboBox(items, isCurrent, set)
        cb.putClientProperty(FlatClientProperties.MINIMUM_WIDTH, Integer.valueOf(160))
        setControl(parts, cb, tip = tip)
    }

    // A list of items (e.g. the entries of the excluded programs) with the Add buttons and Remove
    // under it. get: the items; set: the items as they are to be (a change by the user). adds: the
    // text of each Add button and its ask: the items to add (e.g. chosen in a dialog), none if
    // canceled; they are selected once added. sameItem: whether two items are the same, as set
    // compares them (an item added that is already in is selected where it is). Remove (or the
    // Delete key) removes the selected items. A long item scrolls horizontally: the list keeps its
    // width.
    // describe: an item as it is shown, and whether it is found (else it is gray after a warning
    // icon, e.g. an uninstalled program), looked up when the items change, and again when the list
    // is shown (its page, or the dialog shown again: a program may have been uninstalled
    // meanwhile). It is called for each item on a thread of its own, not to stop the dialog (e.g.
    // a network share that does not answer), nor the other items (up to 4 at a time, the others
    // waiting): each is shown once looked up, meanwhile as it was, or as it is written and found.
    // An item still being looked up (or waiting) is not looked up again. A key typed selects the
    // next item whose text shown starts with the keys typed (SearchedList).
    // details: the settings of an item, under the list while one is selected (ListDetails): the list is
    // lower, for more of them to be seen with it.
    def addList(get: () => Seq[String], set: Seq[String] => Unit, adds: Seq[(String, () => Seq[String])],
                removeText: String, sameItem: (String, String) => Boolean, describe: String => (String, Boolean),
                tip: Option[String] = None, key: Option[String] = None, missingNote: Option[String] = None,
                details: Option[ListDetails] = None): Unit = {
        val model = new DefaultListModel[ListRow]()
        val list = new SearchedList(model)
        list.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
        val scroll = new JScrollPane(list, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                                     ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED)
        scroll.setPreferredSize(new Dimension(UIScale.scale(380), UIScale.scale(if (details.isEmpty) 260 else 150)))
        // The items shown (set by refresh)
        var shown = Seq.empty[String]

        val addButtons = adds.map { case (text, ask) => (text, ask, new JButton()) }
        // Nothing selected: also when there is no item
        val remove = new JButton()
        remove.setEnabled(false)
        val buttons = new JPanel()
        buttons.setLayout(new BoxLayout(buttons, BoxLayout.X_AXIS))
        buttons.setOpaque(false)
        addButtons.foreach { case (_, _, add) =>
            buttons.add(add)
            buttons.add(Box.createHorizontalStrut(UIScale.scale(6)))
        }
        buttons.add(remove)

        // The warning icon of the items not found (as on the notes), as high as the text: while some
        // are not found, the texts of all the items start after its place (else at the left)
        val warning = new NoteIcon(NoteKind.Warning, () => list.getFontMetrics(list.getFont).getHeight)
        val blank = new Icon {
            def getIconWidth: Int = warning.getIconWidth
            def getIconHeight: Int = warning.getIconHeight
            def paintIcon(c: Component, g: Graphics, x: Int, y: Int): Unit = ()
        }
        var someNotFound = false
        // What the warning icon means (missingNote), under the list while some items are not found
        val (missingRow, missingBinding) = noteRow(() => missingNote.map(t => (NoteKind.Plain, conv(t))), 0)
        register(missingBinding)
        missingRow.setVisible(false)
        def showMissing(): Unit = missingRow.setVisible(missingNote.isDefined && someNotFound)
        list.setCellRenderer(new DefaultListCellRenderer {
            PlainText.of(this)

            override def getListCellRendererComponent(l: JList[?], value: Any, index: Int,
                                                      isSelected: Boolean, cellHasFocus: Boolean): Component = {
                super.getListCellRendererComponent(l, value, index, isSelected, cellHasFocus)
                val found = value match {
                    case row: ListRow => row.found
                    case _ => true
                }
                setIcon(if (!someNotFound) null else if (found) blank else warning)
                setIconTextGap(UIScale.scale(4))
                // Gray also when selected while the list has not the focus (on the light selection
                // color, as W10Wheel.NET keeps it), not on the strong one of the focus
                if (!found && (!isSelected || !l.hasFocus))
                    setForeground(Theme.color("Label.disabledForeground", Color.GRAY))
                this
            }
        })

        // The items being looked up or waiting for it (only read and changed on the Swing thread),
        // looked up by MAX_LOOKUPS threads at most (one that does not return keeps its own). The
        // threads end when they are idle.
        val MAX_LOOKUPS = 4
        val lookups = new ThreadPoolExecutor(MAX_LOOKUPS, MAX_LOOKUPS, 1, TimeUnit.SECONDS,
                                             new LinkedBlockingQueue[Runnable](), r => {
            val t = new Thread(r, "Describe item")
            t.setDaemon(true)
            t
        })
        lookups.allowCoreThreadTimeOut(true)
        val lookingUp = scala.collection.mutable.Set.empty[String]
        // The items shown, read by the lookups: one removed while it waits is not looked up (a
        // lookup that takes long, e.g. of a network path, would keep a thread from the others)
        @volatile var showing = Set.empty[String]

        def rows = (0 until model.size).map(model.get)
        def updateRemove(): Unit = remove.setEnabled(!list.isSelectionEmpty)
        // The item whose settings are shown (details), None if none or several are selected: set as they
        // are refreshed, so that their controls set the item they show
        var chosen: Option[String] = None
        def choose(): Unit = chosen = list.getSelectedIndices match {
            case Array(i) => shown.lift(i)
            case _ => None
        }
        var showDetails: () => Unit = ignore
        var showTitle: () => Unit = ignore
        // The details once the click or the key that has changed the selection is handled (it may change
        // in steps, e.g. none selected for a moment)
        var detailsLater = false
        def showDetailsLater(): Unit =
            if (details.isDefined && !detailsLater) {
                detailsLater = true
                SwingUtilities.invokeLater(() => {
                    detailsLater = false
                    choose()
                    showDetails()
                })
            }
        def show(items: Seq[String]): Unit = {
            // An item already shown keeps its text until it is looked up again
            val known = rows.map(r => r.item -> r).toMap
            model.clear()
            items.foreach(item => model.addElement(known.getOrElse(item, ListRow(item, item, found = true))))
            shown = items
            showing = items.toSet
            someNotFound = rows.exists(!_.found)
            showMissing()
            updateRemove()
            describeLater()
        }

        // An item looked up: shown where it is still (the items may have changed meanwhile), its row
        // changed in place (the selection and the scroll are kept)
        def showLookedUp(item: String, text: String, found: Boolean): Unit = {
            val row = ListRow(item, text, found)
            val changed = (0 until model.size).filter(i => model.get(i).item == item && model.get(i) != row)
            if (changed.nonEmpty) {
                someNotFound = rows.exists(r => if (r.item == item) !found else !r.found)
                showMissing()
                changed.foreach(i => model.set(i, row))
                list.repaint()
                // The title of the details alone (the selection has not changed): refreshed too, a
                // choice open would lose the item highlighted in its list
                if (chosen.contains(item)) showTitle()
            }
        }

        // An item looked up, unless it is being looked up or waiting for it
        def lookUp(item: String): Unit =
            if (lookingUp.add(item)) lookups.execute(() => {
                val skipped = !showing.contains(item)
                val text =
                    if (skipped) None
                    else
                        try Some(describe(item))
                        catch {
                            case e: Exception =>
                                Logger.getLogger().warn(s"describe: $item: $e")
                                None
                        }
                SwingUtilities.invokeLater(() => {
                    lookingUp -= item
                    text.foreach { case (t, found) => showLookedUp(item, t, found) }
                    // Added again since it was skipped: looked up now (it alone)
                    if (skipped && shown.contains(item)) lookUp(item)
                })
            })
        def describeLater(): Unit =
            shown.distinct.foreach(lookUp)
        // Looked up again when the list is shown (its page, or the dialog shown again)
        list.addHierarchyListener(e => {
            if ((e.getChangeFlags & java.awt.event.HierarchyEvent.SHOWING_CHANGED) != 0 && list.isShowing)
                describeLater()
        })

        list.addListSelectionListener(_ => {
            updateRemove()
            showDetailsLater()
        })
        // The change shows the items again (changed refreshes the dialog)
        def setItems(items: Seq[String]): Unit = onChange(() => set(items))
        def removeSelected(): Unit = {
            val selected = list.getSelectedIndices.toSet
            if (selected.nonEmpty) {
                val index = selected.min
                setItems(shown.zipWithIndex.collect { case (item, i) if !selected.contains(i) => item })
                // The item after the removed ones selected, as Explorer does: Delete again goes on
                if (model.size > 0) {
                    val i = math.min(index, model.size - 1)
                    list.setSelectedIndex(i)
                    list.ensureIndexIsVisible(i)
                }
            }
        }

        addButtons.foreach { case (_, ask, add) =>
            add.addActionListener(_ => {
                // A number waiting to be stored first, as the buttons of the dialog do
                beforeAction()
                val added = ask()
                if (added.nonEmpty) {
                    setItems(shown ++ added)
                    // The items chosen selected: the new ones, and those already in the list (where
                    // they were), which shows them
                    val indices = shown.indices.filter(i => added.exists(sameItem(_, shown(i)))).toArray
                    list.setSelectedIndices(indices)
                    indices.headOption.foreach(list.ensureIndexIsVisible)
                    list.requestFocusInWindow()
                }
            })
        }
        remove.addActionListener(_ => {
            beforeAction()
            removeSelected()
            list.requestFocusInWindow()
        })
        list.addKeyListener(new java.awt.event.KeyAdapter {
            override def keyPressed(e: java.awt.event.KeyEvent): Unit = {
                if (e.getKeyCode == java.awt.event.KeyEvent.VK_DELETE) {
                    beforeAction()
                    removeSelected()
                    e.consume()
                }
            }
        })
        register(Binding(
            // Only if they have changed: the selection is kept. The details refreshed after it (their
            // bindings), also if the items have not changed (e.g. their settings: other properties).
            () => {
                val items = get()
                if (items != shown) show(items)
                choose()
            },
            () => {
                addButtons.foreach { case (text, _, add) => add.setText(conv(text)) }
                remove.setText(conv(removeText))
            }))
        // On the card of its heading (addHeading), else on a card of its own
        val parts = lastCard.filter(_.card.isOpen).getOrElse(addCard(None, tip, key, indent = false))
        parts.words ++= adds.map(_._1) :+ removeText
        parts.keys ++= key
        keyTip(Seq(list), key)
        val body = new JPanel(new BorderLayout(0, UIScale.scale(8)))
        body.setOpaque(false)
        body.add(scroll, BorderLayout.CENTER)
        val under = new JPanel(new BorderLayout(0, UIScale.scale(8)))
        under.setOpaque(false)
        under.add(missingRow, BorderLayout.NORTH)
        under.add(buttons, BorderLayout.SOUTH)
        body.add(under, BorderLayout.SOUTH)
        parts.card.setBody(body)
        details.foreach(d => {
            val (all, title) = addDetails(parts, d, () => chosen,
                                          item => rows.find(_.item == item).map(_.text).getOrElse(item))
            showDetails = all
            showTitle = title
        })
    }

    // A group of its own: the other radio buttons of the page are not unchecked. enabled, shownIf: as
    // addCheck. itemEnabled: whether a choice (its ID) can be chosen (e.g. the custom table only if it is
    // valid). itemTip: the tip and the key of a choice instead of tip and key (e.g. the custom table,
    // of another setting).
    def addRadioButtons(items: Seq[(String, String)], isCurrent: String => Boolean, set: String => Unit,
                        enabled: Option[() => Boolean] = None, shownIf: Option[() => Boolean] = None,
                        tip: Option[String] = None, key: Option[String] = None, itemEnabled: Option[String => Boolean] = None,
                        itemTip: Option[String => Option[(String, String)]] = None): Unit = {
        val parts = addCard(None, tip, key, indent = true)
        val usable = usedIf(parts, shownIf, enabled)
        parts.words ++= items.map(_._2)
        // The tooltips of the choices too
        for ((id, _) <- items; (t, k) <- itemTip.flatMap(_(id))) {
            parts.words += t
            parts.keys += k
        }
        val panel = new JPanel()
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS))
        panel.setOpaque(false)
        val group = new ButtonGroup()
        val buttons = items.map { case (id, engText) =>
            val rb = new JRadioButton()
            rb.setOpaque(false)
            rb.addActionListener(_ => if (rb.isSelected) onChange(() => set(id)))
            register(Binding(() => rb.setSelected(isCurrent(id)), () => rb.setText(conv(engText))))
            // A choice of its own explanation (e.g. the custom table): as a tooltip
            itemTip.flatMap(_(id)) match {
                case Some((t, k)) => setTip(rb, t, Some(k))
                case None => keyTip(Seq(rb), key)
            }
            group.add(rb)
            panel.add(rb)
            id -> rb
        }
        if (usable.isDefined || itemEnabled.isDefined)
            register(Binding(() => {
                val b = usable.forall(_())
                parts.texts.foreach(_.setEnabled(b))
                buttons.foreach { case (id, rb) => rb.setEnabled(b && itemEnabled.forall(_(id))) }
            }, ignore))
        parts.card.setBody(panel)
    }
}

// The dialog: the properties at the top (addPropertiesComboBox, addPropertiesButton), the pages
// (addPage) with their list and the search of the settings on the left, and Close. Closing hides it:
// it is made once, and shown again (show).
final class SettingsDialog(conv: String => String) {
    private val u32 = User32.INSTANCE
    private val bindings = ArrayBuffer.empty[Binding]
    private var refreshing = false
    // Set by refreshAll: the list of the properties is read again (the files may have been added or
    // deleted), not at every change of a setting; a number being typed is dropped
    private var readLists = false
    private val spinners = ArrayBuffer.empty[JSpinner]
    // Set by refreshAllLater (from the thread that has loaded the settings) until they are shown
    @volatile private var loadWaiting = false
    // The window of frame for Windows, null while it has none: read from any thread (isBusy)
    @volatile private var hwnd: HWND = null

    // Called to store after a setting has been changed in the dialog (not after a properties switch),
    // once the dialog shows it
    var changed: () => Unit = () => ()
    // Why the changes are not stored (its kind and its text, converted), None if they are: shown at
    // the bottom instead of the hint that they are
    var status: () => Option[(NoteKind, String)] = () => None
    // Called when the dialog is activated (shown, or back from another window or a message box): to
    // read again what may have changed outside W10Wheel (e.g. the task of the auto start)
    var activated: () => Unit = () => ()
    // Called when the dialog is closed: to end what was only for the time it was open (e.g. the check
    // for updates)
    var closed: () => Unit = () => ()

    // A change by the user is not stored yet (storeChanged). Reset by a load too (refreshAllLater).
    @volatile private var unstored = false
    // A change of the language waits for its texts to be set (retextLater, from any thread)
    @volatile private var retextWaiting = false

    // A change by the user stored (changed) once the dialog shows it: the write of the file waits for
    // the disk (some milliseconds, at times a hundred or more, e.g. while it is busy or the file is
    // scanned), and the dialog looked slow. Refreshed again only if what is told of the store has
    // changed (status, e.g. a read-only file).
    private def storeChanged(): Unit = {
        if (unstored) {
            unstored = false
            val before = status()
            changed()
            if (status() != before) refresh()
        }
    }

    // After the repaint of what has just been refreshed (an event already in the queue)
    private def storeOncePainted(): Unit =
        SwingUtilities.invokeLater(() => storeChanged())

    // After a change by the user: one of the language is stored after its texts are shown
    // (retextLater)
    private def applyChanged(): Unit = {
        unstored = true
        refresh()
        if (!retextWaiting) storeOncePainted()
    }

    // A change of a number is shown and stored 300 ms after the last one (changedLater), not each
    // time while a button of its box is held. What is not stored yet is stored at once (flushChanged)
    // before the dialog is closed and before the buttons act.
    private val changedTimer = new javax.swing.Timer(300, _ => applyChanged())
    changedTimer.setRepeats(false)

    private def changedLater(): Unit =
        changedTimer.restart()

    def flushChanged(): Unit = {
        if (changedTimer.isRunning) {
            changedTimer.stop()
            applyChanged()
        }
        storeChanged()
    }

    // A change waiting to be stored, dropped by the button being clicked (dropPending): it waits
    // again if restorePending is called (e.g. Reload could not read the file)
    private var dropped = false

    val frame = new JFrame() {
        override def addNotify(): Unit = {
            super.addNotify()
            hwnd = new HWND(Native.getWindowPointer(this))
        }

        override def removeNotify(): Unit = {
            hwnd = null
            super.removeNotify()
        }
    }
    // The properties on the left of the bar (addTop): the box of their names is narrower if there is
    // not the width for all (a long name in a narrow dialog), the others keep theirs
    private val top = new JPanel()
    // The buttons of the properties on the right of the bar (Open Dir, Reload)
    private val topRight = new JPanel(new FlowLayout(FlowLayout.TRAILING, UIScale.scale(6), 0))
    private val navModel = new DefaultListModel[String]()
    // In the color of the window (not of the lists): the pages are chosen as in the settings of Windows
    private val nav = new JList[String](navModel) {
        override def updateUI(): Unit = {
            super.updateUI()
            setBackground(Theme.color("Panel.background", getBackground))
        }

        // As wide as all the pages need, also while the search lists some of them
        override def getPreferredSize: Dimension = {
            val d = super.getPreferredSize
            // Measured in the list, as the list does: a text may be a pixel narrower out of it
            val pane = getComponents.collectFirst { case p: CellRendererPane => p }
            val widths = pageNames.map(n => {
                val c = getCellRenderer.getListCellRendererComponent(this, conv(n), 0, false, false)
                pane.foreach(_.add(c))
                c.getPreferredSize.width
            })
            new Dimension(math.max(d.width, widths.maxOption.getOrElse(0)), d.height)
        }
    }
    private val cards = new CardLayout()
    private val content = new JPanel(cards)
    private val pageNames = ArrayBuffer.empty[String]
    private val pages = ArrayBuffer.empty[(SettingsPage, JScrollPane)]
    // The pages in the list (their indices): all of them, or those the search has found
    private var listedPages = Seq.empty[Int]
    // The page shown: None if the search has found nothing
    private var shownPage: Option[Int] = Some(0)
    // The page chosen in the list (or by selectPage): shown again once the search finds it, or ends
    private var chosenPage = 0
    // Set while listPages fills the list: the selection is not the user's
    private var listing = false
    // The name (in cards) of what is shown instead of a page when the search has found nothing
    private val NOTHING_FOUND = "nothing found"
    // The search of the settings, above the list
    private val searchBox = new JTextField(1)
    // Whether a text of an input method is being composed in the search box: searched once committed
    private var composing = false
    // The text searched last (what the pages show)
    private var searched = ""
    private val bottomLeft = new JPanel(new FlowLayout(FlowLayout.LEADING, 0, 0))
    private val closeButton = new JButton()

    private def register(b: Binding): Unit = bindings += b

    private def setTip(c: JComponent, engText: String, key: Option[String]): Unit =
        register(Binding(ignore, () => c.setToolTipText(tipText(conv(engText), key))))

    // The controls set from the settings do not change them (see SettingsPage.onChange). Also inside
    // another: refreshing until the outer one ends.
    private def withRefreshing(f: () => Unit): Unit = {
        val outer = refreshing
        refreshing = true
        try f() finally refreshing = outer
    }

    // The controls set from the settings, then the cards that have a use now shown, the others not
    private def refreshControls(): Unit = {
        bindings.foreach(_.refresh())
        // All the pages, not up to the first one with something hidden
        if (pages.map(_._1.showUsed()).contains(true)) hideToolTip()
    }

    // Not while a change of the language waits (retextLater): all is refreshed with its texts, not
    // twice (but if the lists are to be read again)
    private def refresh(): Unit =
        if (readLists || !retextWaiting) withRefreshing(() => refreshControls())

    private[hooktest] def retext(): Unit = {
        withRefreshing(() => {
            frame.setTitle(s"${Context.PROGRAM_NAME} - ${conv("Settings")}")
            listPages(listedPages, shownPage)
            bindings.foreach(_.retext())
            refreshControls()
        })
    }

    // The pages (their indices) in the list, and the one shown (None: nothing found)
    private def listPages(listed: Seq[Int], shown: Option[Int]): Unit = {
        listing = true
        try {
            listedPages = listed
            navModel.clear()
            listed.foreach(i => navModel.addElement(conv(pageNames(i))))
            shown.map(listed.indexOf(_)).filter(_ >= 0).foreach(i => {
                nav.setSelectedIndex(i)
                nav.ensureIndexIsVisible(i)
            })
        }
        finally {
            listing = false
        }
        showPage(shown)
    }

    private def showPage(page: Option[Int]): Unit = {
        shownPage = page
        cards.show(content, page.map(_.toString).getOrElse(NOTHING_FOUND))
        hideToolTip()
    }

    // The page selected in the list by the user
    private def choosePage(): Unit = {
        val i = nav.getSelectedIndex
        if (!listing && i >= 0) {
            chosenPage = listedPages(i)
            showPage(Some(chosenPage))
        }
    }

    // The settings found by the text of the search box (SettingsSearch), and the pages that have some
    // in the list; all of them if it is empty (those that have a use: SettingsPage.showUsed). A page
    // found by its name is shown as without a search (e.g. Real Wheel Mode: the name of its switch is
    // only Enabled), a setting found also if it has no use now (disabled). The page chosen is shown if
    // it is found, else the first found, from its top. Only when the text changes: a setting found
    // stays shown while it is changed (e.g. the language).
    private def search(): Unit = {
        searched = searchBox.getText
        val query = new SettingsSearch(searched)
        val found = pages.indices.filter(i =>
            pages(i)._1.search(query, pageFound = query.matches(conv(pageNames(i)))))
        found.foreach(i => pages(i)._2.getViewport.setViewPosition(new Point(0, 0)))
        listPages(found, if (found.contains(chosenPage)) Some(chosenPage) else found.headOption)
    }

    // All the settings shown again (nothing if there is no search)
    private def endSearch(): Unit = {
        if (!searchBox.getText.isEmpty) {
            searchBox.setText("")
            search()
        }
    }

    // Esc: ends the search, also from a setting found; with no search, closes the dialog. A number
    // being typed is set first, as when the dialog is closed. The focus goes to the search box (the
    // control that has it may be hidden), after the pages have changed: a control hidden gives its
    // focus to the next one.
    private[hooktest] def escape(): Unit = {
        if (searchBox.getText.isEmpty) close()
        else {
            commitNumbers()
            endSearch()
            searchBox.requestFocusInWindow()
        }
    }

    // Ctrl+F: the text of the last search selected, to be typed over
    private def goToSearch(): Unit = {
        searchBox.requestFocusInWindow()
        searchBox.selectAll()
    }

    // The numbers being typed are set (as leaving their box would)
    private def commitNumbers(): Unit = {
        spinners.foreach(sp => {
            try {
                sp.commitEdit()
            }
            catch {
                case _: java.text.ParseException =>
                    sp.getEditor match {
                        case e: JSpinner.DefaultEditor => e.getTextField.setValue(sp.getValue)
                        case _ => ()
                    }
            }
        })
    }

    // However the dialog is closed (Esc, Close, the close box, the exit of W10Wheel): the changes are
    // not canceled
    def close(): Unit = {
        commitNumbers()
        flushChanged()
        closed()
        frame.setVisible(false)
        // Opened again with all the settings
        endSearch()
    }

    // At exit: a number being typed, or waiting to be stored, is stored
    def commitAll(): Unit = {
        commitNumbers()
        flushChanged()
    }

    locally {
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE)
        frame.addWindowListener(new WindowAdapter {
            override def windowClosing(e: WindowEvent): Unit = close()
            override def windowActivated(e: WindowEvent): Unit = activated()
        })
        frame.setResizable(true)
        frame.setIconImages(Tray.appIcons)
        frame.getRootPane.registerKeyboardAction(_ => escape(), KeyStroke.getKeyStroke("ESCAPE"),
                                                 JComponent.WHEN_IN_FOCUSED_WINDOW)
        frame.getRootPane.registerKeyboardAction(_ => goToSearch(), KeyStroke.getKeyStroke("ctrl F"),
                                                 JComponent.WHEN_IN_FOCUSED_WINDOW)

        val (hint, hintBinding) = noteRow(() => status() match {
            case Some(note) => Some(note)
            case None => Some((NoteKind.Plain, conv("Changes are applied and saved at once")))
        }, 0)
        register(hintBinding)
        register(Binding(ignore, () => closeButton.setText(conv("Close"))))
        closeButton.addActionListener(_ => close())

        // The bars at the top (the properties) and at the bottom, lines between them and the pages
        val bottom = new JPanel(new BorderLayout(UIScale.scale(12), 0))
        bottom.add(bottomLeft, BorderLayout.WEST)
        bottom.add(hint, BorderLayout.CENTER)
        bottom.add(closeButton, BorderLayout.EAST)
        bottom.setBorder(new SideLine(true, false, false, false, new Insets(10, 14, 10, 14)))

        val topBar = new JPanel(new BorderLayout())
        top.setLayout(new BoxLayout(top, BoxLayout.X_AXIS))
        top.setBorder(new ScaledEmptyBorder(0, 6, 0, 6))
        topBar.add(top, BorderLayout.CENTER)
        topBar.add(topRight, BorderLayout.EAST)
        topBar.setBorder(new SideLine(false, false, true, false, new Insets(10, 8, 10, 8)))

        // The pages are chosen in a list on the left (as in the settings of Windows and of the
        // browsers), and shown on the right, one at a time
        nav.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        nav.setOpaque(false)
        nav.setFixedCellHeight(-1)
        // The selection rounded, inside the list (as in the settings of Windows)
        nav.putClientProperty(FlatClientProperties.STYLE, "selectionArc: 8; selectionInsets: 1,0,1,0")
        nav.setCellRenderer(new DefaultListCellRenderer {
            PlainText.of(this)

            // Set again for each cell: the renderer sets its own border (of the focus) each time
            private val cellBorder = new ScaledEmptyBorder(8, 12, 8, 24)

            override def getListCellRendererComponent(list: JList[?], value: Any, index: Int,
                                                      isSelected: Boolean, cellHasFocus: Boolean): Component = {
                val c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                setBorder(cellBorder)
                c
            }
        })
        nav.addListSelectionListener(_ => choosePage())
        // Also a click on the page selected by the search (the selection does not change)
        nav.addMouseListener(new java.awt.event.MouseAdapter {
            override def mouseReleased(e: java.awt.event.MouseEvent): Unit = choosePage()
        })

        searchBox.putClientProperty(FlatClientProperties.TEXT_FIELD_SHOW_CLEAR_BUTTON, true)
        // The icon takes the colors of the theme when it is made
        def setSearchIcon(): Unit =
            searchBox.putClientProperty(FlatClientProperties.TEXT_FIELD_LEADING_ICON,
                                        new com.formdev.flatlaf.icons.FlatSearchIcon())
        setSearchIcon()
        Theme.addListener(() => setSearchIcon())
        // Later, and only if the text is another one: a text typed over another is a removal, then an
        // insertion, and endSearch has searched already
        def searchLater(): Unit = SwingUtilities.invokeLater(() => {
            val text = searchBox.getText
            // Nothing is being composed in an empty box: emptied by its clear button meanwhile, which
            // the input method does not tell
            if (text.isEmpty) composing = false
            if (!composing && text != searched) search()
        })
        searchBox.getDocument.addDocumentListener(new DocumentListener {
            def insertUpdate(e: DocumentEvent): Unit = searchLater()
            def removeUpdate(e: DocumentEvent): Unit = searchLater()
            def changedUpdate(e: DocumentEvent): Unit = ()
        })
        // Called before the box changes its text
        searchBox.addInputMethodListener(new InputMethodListener {
            def inputMethodTextChanged(e: InputMethodEvent): Unit = {
                val length = Option(e.getText).map(t => t.getEndIndex - t.getBeginIndex).getOrElse(0)
                composing = length > e.getCommittedCharacterCount
            }
            def caretPositionChanged(e: InputMethodEvent): Unit = ()
        })
        val nothingFound = new PlainLabel()
        nothingFound.putClientProperty(FlatClientProperties.STYLE, "foreground: $Label.disabledForeground")
        nothingFound.setVerticalAlignment(SwingConstants.TOP)
        nothingFound.setBorder(new ScaledEmptyBorder(22, 24, 12, 24))
        content.add(nothingFound, NOTHING_FOUND)
        register(Binding(ignore, () => {
            searchBox.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, conv("Find a setting"))
            searchBox.getAccessibleContext.setAccessibleName(conv("Find a setting"))
            nothingFound.setText(conv("No settings found"))
        }))

        val navPanel = new JPanel(new BorderLayout())
        navPanel.add(nav, BorderLayout.NORTH)
        navPanel.setBorder(new ScaledEmptyBorder(8, 10, 12, 10))
        val navScroll = new JScrollPane(navPanel, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                                        ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER)
        navScroll.setBorder(BorderFactory.createEmptyBorder())

        val middle = new JPanel(new BorderLayout())
        val searchPanel = new JPanel(new BorderLayout())
        searchPanel.add(searchBox, BorderLayout.CENTER)
        searchPanel.setBorder(new ScaledEmptyBorder(12, 10, 0, 10))
        val left = new JPanel(new BorderLayout())
        left.add(searchPanel, BorderLayout.NORTH)
        left.add(navScroll, BorderLayout.CENTER)
        left.setBorder(new SideLine(false, false, false, true, new Insets(0, 0, 0, 0)))
        middle.add(left, BorderLayout.WEST)
        middle.add(content, BorderLayout.CENTER)

        val root = new JPanel(new BorderLayout())
        root.add(topBar, BorderLayout.NORTH)
        root.add(middle, BorderLayout.CENTER)
        root.add(bottom, BorderLayout.SOUTH)
        frame.setContentPane(root)
        frame.setMinimumSize(new Dimension(UIScale.scale(720), UIScale.scale(480)))

        // The colors set from the look and feel (the notes): set again
        Theme.addListener(() => if (frame.isDisplayable) refresh())
    }

    def addPage(engText: String): SettingsPage = {
        val index = pageNames.length
        pageNames += engText
        listedPages :+= index

        // The name of the page above it, the cards under it (they scroll)
        val header = new PlainLabel()
        header.putClientProperty(FlatClientProperties.STYLE, "font: 175%")
        header.setBorder(new ScaledEmptyBorder(16, 24, 12, 24))
        register(Binding(ignore, () => header.setText(conv(engText))))
        val grid = new PagePanel()
        grid.setBorder(new ScaledEmptyBorder(4, 24, 20, 24))
        val scroll = new JScrollPane(grid, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                                     ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER)
        scroll.setBorder(BorderFactory.createEmptyBorder())
        scroll.setOpaque(false)
        scroll.getViewport.setOpaque(false)
        hideToolTipByScroll(scroll)
        // The height of the page depends on its width (the texts wrap), which the scroll pane
        // gives only after deciding on its scroll bar (from the height at the width it had, e.g. 0
        // when first shown, or that of the maximized window): laid out again at the new width
        var viewportWidth = -1
        scroll.getViewport.addComponentListener(new java.awt.event.ComponentAdapter {
            override def componentResized(e: java.awt.event.ComponentEvent): Unit = {
                val w = scroll.getViewport.getWidth
                if (w != viewportWidth) {
                    viewportWidth = w
                    grid.revalidate()
                }
            }
        })
        val page = new JPanel(new BorderLayout())
        page.add(header, BorderLayout.NORTH)
        page.add(scroll, BorderLayout.CENTER)
        content.add(page, index.toString)

        val added = new SettingsPage(conv, grid, register, () => refreshing, () => applyChanged(), () => changedLater(),
                                     setTip, () => readLists, spinners, () => { commitNumbers(); flushChanged() },
                                     f => withRefreshing(f))
        pages += ((added, scroll))
        added
    }

    private def addTop(c: JComponent): Unit = {
        if (top.getComponentCount > 0) top.add(Box.createHorizontalStrut(UIScale.scale(6)))
        top.add(c)
    }

    def addPropertiesLabel(engText: String): Unit = {
        val l = new PlainLabel()
        register(Binding(ignore, () => l.setText(conv(engText))))
        addTop(l)
    }

    // getItems: the names of the properties and their texts, read again when the list opens (the
    // files may have been added or deleted); switchTo: switch to the name. Not changed: no setting
    // has been changed by the user.
    def addPropertiesComboBox(getItems: () => Seq[(String, String)], isCurrent: String => Boolean,
                              switchTo: String => Unit): Unit = {
        val cb = new PlainComboBox[String]
        var ids = Seq.empty[String]

        def selectCurrent(): Unit =
            cb.setSelectedIndex(ids.indexWhere(isCurrent))

        def reload(): Unit = {
            val items = getItems()
            ids = items.map(_._1)
            cb.removeAllItems()
            items.foreach { case (_, text) => cb.addItem(text) }
            // The names are the user's: a long one would widen the dialog without a limit
            cb.setPreferredSize(null)
            val pref = cb.getPreferredSize
            val size = new Dimension(math.min(pref.width, UIScale.scale(240)), pref.height)
            cb.setPreferredSize(size)
            cb.setMaximumSize(size)
            cb.setMinimumSize(new Dimension(math.min(size.width, UIScale.scale(80)), size.height))
            cb.revalidate()
            selectCurrent()
        }

        cb.addPopupMenuListener(new PopupMenuListener {
            def popupMenuWillBecomeVisible(e: PopupMenuEvent): Unit = {
                withRefreshing(() => reload())
            }
            def popupMenuWillBecomeInvisible(e: PopupMenuEvent): Unit = ()
            def popupMenuCanceled(e: PopupMenuEvent): Unit = ()
        })
        cb.addActionListener(_ => {
            val i = cb.getSelectedIndex
            if (!refreshing && i >= 0 && !isCurrent(ids(i))) {
                // Taken first: storing a number waiting (flushChanged) refreshes the dialog, which
                // selects the current properties again
                val id = ids(i)
                flushChanged()
                switchTo(id)
            }
        })
        register(Binding(
            // Read again after a load, Add, Delete or Reload (refreshAll): a deleted name left in
            // the list could be chosen, and its file written again. After a change of a setting,
            // only for a name not in the list.
            () => if (readLists || !ids.exists(isCurrent)) reload() else selectCurrent(),
            () => reload()))
        addTop(cb)
    }

    // dropPending: the change waiting to be stored is not stored (Reload: storing would write the
    // settings over the file edited outside W10Wheel, which is about to be read); onClick makes it
    // wait again if nothing could be read (restorePending)
    // right: on the right of the bar (e.g. Open Dir, Reload: not of the properties chosen)
    def addPropertiesButton(engText: String, onClick: () => Unit, enabled: Option[() => Boolean] = None,
                            dropPending: Boolean = false, right: Boolean = false): Unit = {
        val b = new JButton()
        b.addActionListener(_ => {
            if (dropPending) {
                // Another change, still to be stored once painted, is not dropped: stored before
                storeChanged()
                commitNumbers()
                dropped = changedTimer.isRunning
                changedTimer.stop()
            }
            else {
                commitNumbers()
                flushChanged()
            }
            try onClick() finally dropped = false
        })
        register(Binding(() => enabled.foreach(f => b.setEnabled(f())), () => b.setText(conv(engText))))
        if (right) topRight.add(b) else addTop(b)
    }

    // A button at the bottom left, for the whole dialog (e.g. Reset to defaults)
    def addBottomButton(engText: String, onClick: () => Unit): Unit = {
        val b = new JButton()
        b.addActionListener(_ => {
            commitNumbers()
            flushChanged()
            onClick()
        })
        register(Binding(ignore, () => b.setText(conv(engText))))
        bottomLeft.add(b)
    }

    // Shows the settings again after a change in the dialog
    def refreshValues(): Unit =
        refresh()

    // Shows the settings and the list of the properties again (after a load, Add, Delete...): later,
    // a switch is made by the box of the properties in its handler. From any thread. after: run once
    // they are shown (also if the dialog is not made yet: show refreshes it).
    // A change waiting to be stored is dropped now (it is not the setting any more), not by the
    // refresh: one made in between, after the load, is stored.
    def refreshAllLater(after: () => Unit = () => ()): Unit = {
        loadWaiting = true
        changedTimer.stop()
        unstored = false
        SwingUtilities.invokeLater(() => {
            // First: a load made from now on waits for its own refresh
            loadWaiting = false
            try {
                if (frame.isDisplayable) {
                    readLists = true
                    try refresh() finally readLists = false
                }
            }
            finally {
                after()
            }
        })
    }

    // The settings have been loaded, and are not shown yet: a number typed before is not to be set,
    // whatever sets it before they are (e.g. the dialog closed, a switch of the properties). Its box
    // shows the setting then.
    def isLoadWaiting: Boolean = loadWaiting

    // Whether another window is open over the dialog (a question, an error, the choice of a file...:
    // Windows has the dialog disabled then, not Swing), or a mouse button is held in it (it has
    // captured the mouse, e.g. the drag of a slider, a button of a number): what is being done would
    // go on with other properties if they were switched meanwhile. Not a list open (e.g. that of the
    // languages: a window of its own). Any thread: does not wait for the Swing thread.
    def isBusy: Boolean = {
        val h = hwnd
        h != null && (!u32.IsWindowEnabled(h) || isMouseHeld(h))
    }

    // GetCapture tells only of the thread that calls it: the window is of another (that of AWT)
    private def isMouseHeld(h: HWND): Boolean = {
        val info = new GUITHREADINFO
        info.cbSize = info.size
        u32.GetGUIThreadInfo(u32.GetWindowThreadProcessId(h, null), info) &&
        info.hwndCapture != null && u32.GetAncestor(info.hwndCapture, WinUser.GA_ROOT) == h
    }

    // From the onClick of a button that drops the change waiting to be stored (dropPending): it waits
    // again, stored as it would have been (nothing if there was none)
    def restorePending(): Unit = {
        if (dropped) {
            dropped = false
            changedLater()
        }
    }

    // Shows the settings again later, without reading the list of the properties again, nor
    // dropping a number being typed (e.g. after a Reload that could not read the file). Any thread.
    def refreshLater(): Unit = SwingUtilities.invokeLater(() => if (frame.isDisplayable) refresh())

    // The language has changed. Later: maybe called from the handler of a control that retext
    // changes (the language box). Any thread.
    def retextLater(): Unit = {
        retextWaiting = true
        SwingUtilities.invokeLater(() => {
            retextWaiting = false
            if (frame.isDisplayable) retext()
            storeOncePainted()
        })
    }

    def isVisible: Boolean = frame.isVisible

    // The page of engText (as given to addPage) shown, e.g. About from the tray menu. The search is
    // ended: it may not have found the page. The focus on the list: the control that had it may be
    // hidden now (shown again by show, if the dialog is not active).
    def selectPage(engText: String): Unit = {
        val i = pageNames.indexOf(engText)
        if (i >= 0) {
            endSearch()
            chosenPage = i
            listPages(listedPages, Some(i))
            nav.requestFocusInWindow()
        }
    }

    def show(): Unit = {
        val opening = !frame.isVisible
        if (opening) {
            val first = !frame.isDisplayable
            // The settings may have been changed (e.g. Reload) or the language since it was shown
            retext()
            if (first) {
                // Large enough for the explanations of the settings, within the working area
                val a = workingArea(frame)
                frame.setSize(math.min(UIScale.scale(940), a.width), math.min(UIScale.scale(700), a.height))
                centerOnCursorDisplay(frame)
            }
            moveIntoWorkingArea(frame)
            frame.setVisible(true)
        }

        if ((frame.getExtendedState & Frame.ICONIFIED) != 0)
            frame.setExtendedState(frame.getExtendedState & ~Frame.ICONIFIED)
        frame.toFront()
        // Opened: the focus on the list of the pages, not on the properties (the first control). Shown
        // already: on the control that had it. Not on the frame itself: no control would have the
        // focus.
        val last = if (opening) None else Option(frame.getMostRecentFocusOwner).filter(_ ne frame)
        last.getOrElse(nav).requestFocus()
    }
}
