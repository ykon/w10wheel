package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.awt.{ Dialog => _, _ }
import java.awt.event.{ WindowAdapter, WindowEvent }
import javax.swing._

import com.formdev.flatlaf.util.UIScale

import SettingsUI._

// The remap settings dialog (Swing), apart from the settings dialog, as in W10Wheel.NET
// (RemapForm): a box of its target for each button. Unlike the settings dialog, the changes are
// saved and applied only by Apply (Remap.applyAndSave); closing with changes asks whether to apply
// them. Closing hides it: it is made once, and shown again (show). On the Swing thread; its refresh
// methods can be called from any thread.
//
// conv: the English texts converted to the current language; convTarget: the texts of the targets
// (Locale.convRemapTarget); isAdmin: remapping works only as administrator (else the restart is
// offered: restartAsAdmin, enabled while canRestart); onApplied: after Apply (e.g. the trigger's
// paused status in the settings dialog).
final class RemapDialog(conv: String => String, convTarget: String => String, isAdmin: () => Boolean,
                        restartAsAdmin: Window => Unit, canRestart: () => Boolean,
                        onApplied: () => Unit) {
    private val BUTTON_COUNT = Remap.BUTTON_COUNT

    val frame = new JFrame()
    private var refreshing = false

    // The choices of each button: no change (empty), the other buttons, and Disable
    private val choices: Vector[Vector[Remap.Target]] = Vector.tabulate(BUTTON_COUNT)(b =>
        (Remap.Target.NoChange +: (0 until BUTTON_COUNT).filter(_ != b).map(Remap.Target.Button(_)).toVector) :+
            Remap.Target.Disabled)

    private val adminNote = new JLabel()
    private val restartButton = new JButton()
    private val enabledCheck = new JCheckBox()
    private val buttonLabels = Vector.fill(BUTTON_COUNT)(new JLabel())
    private val combos = Vector.fill(BUTTON_COUNT)(new JComboBox[String]())
    // In the color of the lists, as the pages of the settings dialog
    private val card = new JPanel(new GridBagLayout()) {
        override def updateUI(): Unit = {
            super.updateUI()
            setBackground(Theme.color("List.background", Color.WHITE))
        }
    }
    private val clearButton = new JButton()
    private val applyButton = new JButton()
    private val closeButton = new JButton()

    // The status under the buttons (its kind and its text, converted), shown by updateState
    private var status: (NoteKind, String) = (NoteKind.Plain, "")
    private val (statusRow, statusBinding) = noteRow(() => Some(status), 0)

    private def withRefreshing(f: () => Unit): Unit = {
        refreshing = true
        try f() finally refreshing = false
    }

    private def draftTargets: Vector[Remap.Target] =
        Vector.tabulate(BUTTON_COUNT)(i => {
            val idx = combos(i).getSelectedIndex
            if (idx >= 0 && idx < choices(i).length) choices(i)(idx) else Remap.Target.NoChange
        })

    private def draftConfig: Remap.Config =
        Remap.Config(enabledCheck.isSelected, draftTargets)

    private def isDirty: Boolean = {
        val current = Remap.getConfig
        val draft = draftConfig
        draft.enabled != current.enabled || draft.targets != current.targets
    }

    // The statuses the dialog can show (English): it is as wide as the widest, so that it does not
    // widen when one is shown
    private val statusTexts: Seq[String] = Seq(
        "Click Apply to save and activate changes",
        "No Left or Right button",
        "No Left button",
        "No Right button",
        "The changes could not be saved to the remap file",
        "The remap file could not be read: remapping is disabled",
        "The remap file contains invalid settings: remapping is disabled") ++
        Remap.triggerButtons.flatMap(b => Seq(Remap.conflictMessage(b), Remap.pausedMessage(b)))

    private def statusOf(err: Option[String]): (NoteKind, String) = {
        val paused = if (isDirty) None else Remap.getPausedMessage
        paused.map(msg => (NoteKind.Warning, conv(msg))).getOrElse(err match {
            case Some(msg) => (NoteKind.Warning, conv(msg))
            case None =>
                if (Remap.getStoreError.isDefined)
                    (NoteKind.Warning, conv("The changes could not be saved to the remap file"))
                else Remap.getLoadError match {
                    case Some(Remap.LoadError.ReadError(_)) =>
                        (NoteKind.Warning, conv("The remap file could not be read: remapping is disabled"))
                    case Some(Remap.LoadError.InvalidFile(_)) =>
                        (NoteKind.Warning, conv("The remap file contains invalid settings: remapping is disabled"))
                    case None =>
                        (NoteKind.Plain, conv("Click Apply to save and activate changes"))
                }
        })
    }

    private def updateState(): Unit = {
        val admin = isAdmin()
        enabledCheck.setEnabled(admin)
        val editable = admin && enabledCheck.isSelected
        combos.foreach(_.setEnabled(editable))
        buttonLabels.foreach(_.setEnabled(editable))
        clearButton.setEnabled(editable)

        val err = Remap.validateConfig(draftConfig)
        applyButton.setEnabled(admin && isDirty && err.isEmpty)
        restartButton.setEnabled(canRestart())

        status = statusOf(err)
        statusBinding.refresh()
    }

    // The controls as the mapping applied
    private def loadFromApplied(): Unit = {
        withRefreshing(() => {
            val cfg = Remap.getConfig
            enabledCheck.setSelected(cfg.enabled)
            for (i <- 0 until BUTTON_COUNT) {
                val target = Remap.normalizeTarget(i, cfg.targets(i))
                combos(i).setSelectedIndex(math.max(0, choices(i).indexOf(target)))
            }
        })
        updateState()
    }

    // The boxes as wide as the widest of their texts
    private def fitComboBoxes(): Unit = {
        combos.foreach(_.setPreferredSize(null))
        val w = math.max(combos.map(_.getPreferredSize.width).max, UIScale.scale(160))
        combos.foreach(cb => cb.setPreferredSize(new Dimension(w, cb.getPreferredSize.height)))
    }

    // The status row as wide as its widest text (with its icon): see statusTexts
    private def fitStatus(): Unit = {
        val fm = statusRow.getFontMetrics(statusRow.getFont)
        val icon = fm.getHeight + UIScale.scale(4)
        val texts = statusTexts.map(conv) :+ conv("Available only as administrator")
        val w = texts.map(fm.stringWidth).max + icon + UIScale.scale(2)
        statusRow.setPreferredSize(null)
        statusRow.setPreferredSize(new Dimension(w, statusRow.getPreferredSize.height))
    }

    private def retext(): Unit = {
        withRefreshing(() => {
            frame.setTitle(s"${Context.PROGRAM_NAME} - ${conv("Remap Settings")}")
            adminNote.setText(conv("Available only as administrator"))
            restartButton.setText(conv("Restart as administrator"))
            restartButton.setToolTipText(conv("Windows asks for permission (User Account Control)"))
            shieldIcon(restartButton.getFontMetrics(restartButton.getFont).getHeight).foreach(restartButton.setIcon)
            enabledCheck.setText(conv("Enable button remapping"))
            for (i <- 0 until BUTTON_COUNT) {
                buttonLabels(i).setText(conv(Remap.buttonLabel(i)))
                val cb = combos(i)
                val sel = cb.getSelectedIndex
                cb.removeAllItems()
                // A space for no change: an empty text would make the row of the list lower
                choices(i).foreach(t => {
                    val text = convTarget(Remap.targetLabel(t))
                    cb.addItem(if (text.isEmpty) " " else text)
                })
                cb.setSelectedIndex(math.max(0, sel))
            }
            clearButton.setText(conv("Clear"))
            applyButton.setText(conv("Apply"))
            closeButton.setText(conv("Close"))
            fitComboBoxes()
            fitStatus()
        })
        updateState()
        fit()
    }

    // Fitted to its contents (e.g. another language), and kept on the screen
    private def fit(): Unit = {
        if (frame.isDisplayable && frame.getPreferredSize != frame.getSize) {
            frame.pack()
            if (frame.isVisible) moveIntoWorkingArea()
        }
    }

    private def moveIntoWorkingArea(): Unit = {
        val gc = frame.getGraphicsConfiguration
        val b = gc.getBounds
        val in = Toolkit.getDefaultToolkit.getScreenInsets(gc)
        val (l, t) = (b.x + in.left, b.y + in.top)
        val (r, btm) = (b.x + b.width - in.right, b.y + b.height - in.bottom)
        val x = math.max(l, math.min(frame.getX, r - frame.getWidth))
        val y = math.max(t, math.min(frame.getY, btm - frame.getHeight))
        if (x != frame.getX || y != frame.getY) frame.setLocation(x, y)
    }

    // Apply: saved and applied, or why not shown
    private def tryApply(): Boolean = {
        Remap.applyAndSave(draftConfig) match {
            case Right(()) =>
                loadFromApplied()
                onApplied()
                true
            case Left(e) =>
                updateState()
                Dialog.showError(frame, conv("The changes could not be saved to the remap file"), e)
                false
        }
    }

    private def clearSelections(): Unit = {
        withRefreshing(() => combos.foreach(_.setSelectedIndex(0)))
        updateState()
    }

    // Closed with changes: applied, discarded, or kept open (Cancel, Esc). Changes that cannot be
    // applied are only discarded.
    private def confirmAndClose(): Unit = {
        Remap.validateConfig(draftConfig) match {
            case None =>
                Dialog.choose(frame, conv("Do you want to save your changes?"), None,
                              Seq(conv("Apply and Close"), conv("Discard and Close"), conv("Cancel")), 0) match {
                    case Some(0) => if (tryApply()) frame.setVisible(false)
                    case Some(1) =>
                        loadFromApplied()
                        frame.setVisible(false)
                    case _ => ()
                }
            case Some(_) =>
                Dialog.choose(frame, conv("Discard changes and close?"),
                              Some(conv("This configuration cannot be saved. Your changes will be lost.")),
                              Seq(conv("Discard and Close"), conv("Cancel")), 1) match {
                    case Some(0) =>
                        loadFromApplied()
                        frame.setVisible(false)
                    case _ => ()
                }
        }
    }

    // However the dialog is closed (Esc, Close, the close box)
    private def close(): Unit = {
        if (isAdmin() && isDirty) confirmAndClose()
        else frame.setVisible(false)
    }

    locally {
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE)
        frame.addWindowListener(new WindowAdapter {
            override def windowClosing(e: WindowEvent): Unit = close()
        })
        frame.setResizable(false)
        frame.setIconImages(Tray.appIcons)
        frame.getRootPane.registerKeyboardAction(_ => close(), KeyStroke.getKeyStroke("ESCAPE"),
                                                 JComponent.WHEN_IN_FOCUSED_WINDOW)

        val gap = UIScale.scale(8)
        val root = new JPanel(new GridBagLayout())
        val margin = UIScale.scale(12)
        root.setBorder(BorderFactory.createEmptyBorder(margin, margin, margin, margin))
        var row = 0
        def addRow(c: JComponent, top: Int, fill: Boolean = false): Unit = {
            val gc = new GridBagConstraints()
            gc.gridx = 0
            gc.gridy = row
            gc.anchor = GridBagConstraints.LINE_START
            gc.fill = if (fill) GridBagConstraints.HORIZONTAL else GridBagConstraints.NONE
            gc.weightx = 1
            gc.insets = new Insets(top, 0, 0, 0)
            root.add(c, gc)
            row += 1
        }

        // Not as administrator: said, and the restart offered (as in the settings dialog)
        if (!isAdmin()) {
            val lineHeight = () => adminNote.getFontMetrics(adminNote.getFont).getHeight
            adminNote.setIcon(new NoteIcon(NoteKind.Warning, lineHeight))
            adminNote.setIconTextGap(UIScale.scale(4))
            addRow(adminNote, 0)
            restartButton.addActionListener(_ => restartAsAdmin(frame))
            addRow(restartButton, UIScale.scale(6))
            addRow(enabledCheck, gap)
        }
        else
            addRow(enabledCheck, 0)

        enabledCheck.addActionListener(_ => if (!refreshing) updateState())

        for (i <- 0 until BUTTON_COUNT) {
            val l = new GridBagConstraints()
            l.gridx = 0
            l.gridy = i
            l.anchor = GridBagConstraints.LINE_START
            l.weightx = 1
            l.insets = new Insets(if (i == 0) 0 else UIScale.scale(6), 0, 0, UIScale.scale(16))
            card.add(buttonLabels(i), l)

            val c = new GridBagConstraints()
            c.gridx = 1
            c.gridy = i
            c.anchor = GridBagConstraints.LINE_END
            c.insets = new Insets(if (i == 0) 0 else UIScale.scale(6), 0, 0, 0)
            val cb = combos(i)
            cb.addActionListener(_ => if (!refreshing) updateState())
            card.add(cb, c)
        }
        card.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(Theme.color("Component.borderColor", Color.LIGHT_GRAY)),
            BorderFactory.createEmptyBorder(margin, UIScale.scale(16), margin, UIScale.scale(16))))
        addRow(card, UIScale.scale(4), fill = true)

        addRow(statusRow, gap, fill = true)

        clearButton.addActionListener(_ => clearSelections())
        applyButton.addActionListener(_ => tryApply())
        closeButton.addActionListener(_ => close())
        val right = new JPanel(new GridLayout(1, 2, UIScale.scale(6), 0))
        right.add(applyButton)
        right.add(closeButton)
        val bottom = new JPanel(new BorderLayout(UIScale.scale(12), 0))
        bottom.add(clearButton, BorderLayout.WEST)
        bottom.add(right, BorderLayout.EAST)
        addRow(bottom, gap, fill = true)

        frame.setContentPane(root)

        // The colors set from the look and feel (the notes, the border of the card): set again
        Theme.addListener(() => {
            card.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Theme.color("Component.borderColor", Color.LIGHT_GRAY)),
                card.getBorder.asInstanceOf[javax.swing.border.CompoundBorder].getInsideBorder))
            if (frame.isDisplayable) {
                statusBinding.refresh()
                fit()
            }
        })
    }

    def isVisible: Boolean = frame.isVisible

    def show(): Unit = {
        if (!frame.isVisible) {
            val first = !frame.isDisplayable
            // The mapping applied, and the language, may have changed since it was shown
            retext()
            loadFromApplied()
            frame.pack()
            if (first) {
                // On the display of the cursor
                val pt = Option(MouseInfo.getPointerInfo).map(_.getLocation).getOrElse(new Point(0, 0))
                val gc = GraphicsEnvironment.getLocalGraphicsEnvironment.getScreenDevices
                    .map(_.getDefaultConfiguration).find(_.getBounds.contains(pt))
                    .getOrElse(frame.getGraphicsConfiguration)
                val b = gc.getBounds
                frame.setLocation(b.x + (b.width - frame.getWidth) / 2, b.y + (b.height - frame.getHeight) / 2)
            }
            moveIntoWorkingArea()
            frame.setVisible(true)
        }

        if ((frame.getExtendedState & Frame.ICONIFIED) != 0)
            frame.setExtendedState(frame.getExtendedState & ~Frame.ICONIFIED)
        frame.toFront()
        frame.requestFocus()
    }

    // The state shown again (e.g. the trigger changed: paused or not; the restart grayed). The
    // edits are kept. Any thread.
    def refreshLater(): Unit =
        SwingUtilities.invokeLater(() => updateState())

    // The language has changed (the edits kept). Any thread.
    def retextLater(): Unit =
        SwingUtilities.invokeLater(() => retext())

    // For the tests (on the Swing thread)
    private[hooktest] object ForTests {
        def loadFromApplied(): Unit = RemapDialog.this.loadFromApplied()
        def retext(): Unit = RemapDialog.this.retext()
        def select(button: Int, target: Remap.Target): Unit =
            combos(button).setSelectedIndex(choices(button).indexOf(target))
        def setEnabled(b: Boolean): Unit = if (enabledCheck.isSelected != b) enabledCheck.doClick()
        def applyEnabled: Boolean = applyButton.isEnabled
        def statusText: String = status._2
        def comboTexts: Seq[String] = combos.map(cb => Option(cb.getSelectedItem).map(_.toString).getOrElse(""))
        def itemTexts(button: Int): Seq[String] = (0 until combos(button).getItemCount).map(combos(button).getItemAt)
        def apply(): Boolean = tryApply()
    }
}
