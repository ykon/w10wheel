package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.awt.{ Dialog => _, _ }
import java.awt.event.{ WindowAdapter, WindowEvent }
import javax.swing._
import javax.swing.event.{ PopupMenuEvent, PopupMenuListener }

import com.formdev.flatlaf.util.{ ScaledEmptyBorder, UIScale }

import scala.collection.mutable

import SettingsUI._

// The dialog of what belongs to the devices (Swing), common to all the properties, apart from the
// settings dialog, as in W10Wheel.NET (DeviceForm): a tab for which of them scroll (set and stored at
// once), and one for the remapping of their buttons, saved and applied only by Apply (Remap.apply);
// closing with changes of it asks whether to apply them. Closing hides it: it is made once, and shown
// again (show). On the Swing thread; its refresh methods can be called from any thread.
//
// conv: the English texts converted to the current language; convTarget: the texts of the targets
// (Locale.convRemapTarget); isAdmin: remapping works only as administrator (else the restart is
// offered: restartAsAdmin, enabled while canRestart); setScroll: whether the device of an ID is used for
// scrolling, set by the user; onApplied: after Apply (e.g. the trigger's paused status in the settings
// dialog); removeDevice: the settings of a device not connected removed by the user, whether they were
// (asked first, over the dialog).
final class DeviceDialog(conv: String => String, convTarget: String => String, isAdmin: () => Boolean,
                         restartAsAdmin: Window => Unit, canRestart: () => Boolean,
                         setScroll: (String, Boolean) => Unit = (_, _) => (), onApplied: () => Unit = () => (),
                         removeDevice: (Window, String) => Boolean = (_, _) => false) {
    import DeviceDialog._

    private val BUTTON_COUNT = Remap.BUTTON_COUNT

    val frame = new JFrame()
    private var refreshing = false

    // The choices of each button: no change (empty), the other buttons, and Disable
    private val choices: Vector[Vector[Remap.Target]] = Vector.tabulate(BUTTON_COUNT)(b =>
        (Remap.Target.NoChange +: (0 until BUTTON_COUNT).filter(_ != b).map(Remap.Target.Button(_)).toVector) :+
            Remap.Target.Disabled)

    // Both tabs as large as the second one needs (fitTabs): the dialog keeps its size
    private val tabs = new JTabbedPane()
    private val closeButton = new JButton()

    // The first tab: the list of the devices, scrolled if there are many
    private val headingLabel = new PlainLabel()
    private val explanationLabel = new WrapLabel(secondary = true)
    private val sameLabel = new WrapLabel(secondary = true)
    private var listStatus: (NoteKind, String) = (NoteKind.Plain, "")
    private val (listStatusRow, listStatusBinding) = noteRow(() => Some(listStatus), 0, wrap = true)

    // The second tab
    private val adminNote = new PlainLabel()
    private val restartButton = new JButton()
    private val enabledCheck = new JCheckBox()
    // The device whose mapping is shown, and which it uses: the second row only for a device
    private val deviceCard = cardPanel()
    private val deviceLabel = new PlainLabel()
    private val mappingLabel = new PlainLabel()
    private val deviceCombo = new PlainComboBox[ListedDevice]
    private val mappingCombo = new PlainComboBox[String]
    private val lastUsedLabel = new ShortLabel(fills = true)
    private val card = cardPanel()
    private val buttonLabels = Vector.fill(BUTTON_COUNT)(new PlainLabel())
    private val combos = Vector.fill(BUTTON_COUNT)(new PlainComboBox[String])
    private val clearButton = new JButton()
    private val applyButton = new JButton()
    // The status under the buttons (its kind and its text, converted), shown by updateState
    private var status: (NoteKind, String) = (NoteKind.Plain, "")
    private val (statusRow, statusBinding) = noteRow(() => Some(status), 0, wrap = true)

    // As the cards of the settings dialog
    private def cardPanel(): JPanel = new JPanel(new GridBagLayout()) {
        setOpaque(false)
        override def paintComponent(g: Graphics): Unit = Cards.paintCard(g, this)
    }

    private val REMAP_NOT_SAVED = "The changes could not be saved to the remap file"
    private val DEVICES_NOT_SAVED = "The changes could not be saved to the devices file"
    // What the last Apply could not write, while there are changes left for that file
    private var notSaved: Option[String] = None
    // The writes of the file of the devices then (DeviceSettings.getWrites)
    private var writesThen = 0

    private val deviceList = new DeviceList(setScroll, removeRow)

    private def withRefreshing(f: => Unit): Unit = {
        val before = refreshing
        refreshing = true
        try f finally refreshing = before
    }

    // The mappings as edited: the common one, and those of the devices touched
    private var common: Vector[Remap.Target] = noTargets
    private val drafts = mutable.TreeMap.empty[String, Draft](using DeviceSettings.idOrder)
    // The devices listed, and the one shown
    private var items: Vector[DeviceItem] = Vector(DeviceItem(None, ""))
    private var selected: Option[String] = None
    // What the list shows, to be made again only if it changes
    private var listed: Vector[ListedDevice] = Vector.empty

    private def appliedOf(id: String): Option[Remap.DeviceMap] =
        Remap.getDevices.find(d => DeviceSettings.sameId(d.id, id))

    private def draftOf(id: String): Draft = drafts.getOrElse(id, appliedOf(id) match {
        case Some(d) => Draft(d.choice, Option.when(d.choice == Remap.Choice.Own)(d.targets))
        case None => Draft(Remap.Choice.Common, None)
    })

    // Whether the mapping of a device is not as applied. One whose values in the file are not valid is
    // changed once a value is set or cleared, whatever is shown.
    private def isChanged(id: String): Boolean = drafts.get(id).exists(draft => appliedOf(id) match {
        case Some(d) =>
            d.hasInvalidValue || draft.choice != d.choice ||
                (d.choice == Remap.Choice.Own && !draft.own.contains(d.targets))
        case None => draft.choice != Remap.Choice.Common
    })
    private def changedDevices: Vector[String] = drafts.keys.filter(isChanged).toVector

    private def shownChoice: Remap.Choice =
        selected.map(draftOf(_).choice).getOrElse(Remap.Choice.Common)

    // What the rows of the buttons show
    private def shownTargets: Vector[Remap.Target] = selected.map(draftOf) match {
        case Some(Draft(Remap.Choice.Own, own)) => own.getOrElse(noTargets)
        case Some(Draft(Remap.Choice.Off, _)) => noTargets
        case _ => common
    }

    private def draftConfig: Remap.Config = Remap.Config(enabledCheck.isSelected, common)

    private def draftChanges: Vector[Remap.DeviceChange] = changedDevices.map(id => {
        val draft = drafts(id)
        Remap.DeviceChange(id, draft.choice, draft.own.getOrElse(noTargets))
    })

    private def isCommonDirty: Boolean = common != Remap.getConfig.targets
    private def isEnabledDirty: Boolean = enabledCheck.isSelected != Remap.getConfig.enabled
    private def isDirty: Boolean = isEnabledDirty || isCommonDirty || changedDevices.nonEmpty

    // Why the changes cannot be applied
    private def draftErrors: Seq[(Option[String], String)] =
        if (isDirty) Remap.validateChanges(draftConfig, draftChanges) else Seq.empty

    private def setTip(c: JComponent, whole: Option[String]): Unit = {
        val tip = whole.map(tipText(_, None)).orNull
        if (c.getToolTipText != tip) c.setToolTipText(tip)
    }

    private def nameOf(id: String): String =
        items.find(_.id.exists(DeviceSettings.sameId(_, id))).map(_.name).getOrElse(id)

    // The size of the tabs

    // The page as wide as its controls and the texts of its status that can be shown need (statusTexts),
    // the longer ones wrapped: the dialog does not widen when one is shown. Set by fitWidth.
    private var pageWidth = 0
    private var pageHeight = 0

    private def widthOf(c: JComponent, text: String): Int = c.getFontMetrics(c.getFont).stringWidth(text)

    private def fitWidth(): Unit = {
        val statusTexts = Seq(
            "Click Apply to save and activate changes",
            "No Left or Right button",
            "No Left button",
            "No Right button",
            REMAP_NOT_SAVED,
            "The remap file could not be read: remapping is disabled",
            "The remap file contains invalid settings: remapping is disabled",
            "Available only as administrator") ++
            Remap.triggerButtons.flatMap(b => Seq(Remap.conflictMessage(b), Remap.pausedMessage(b)))
        val icon = statusRow.getFontMetrics(statusRow.getFont).getHeight + UIScale.scale(4)
        val texts = statusTexts.map(t => widthOf(statusRow, conv(t))).max + icon + UIScale.scale(2)
        // Wide enough for the ID of most of the devices (the first tab)
        pageWidth = Seq(UIScale.scale(450), texts, card.getPreferredSize.width).max

        // The boxes of the device: what the card leaves to them, whatever the names (the dialog does not
        // widen for them)
        val in = deviceCard.getInsets
        val labels = math.max(deviceLabel.getPreferredSize.width, mappingLabel.getPreferredSize.width)
        val w = pageWidth - in.left - in.right - labels - UIScale.scale(FIELD_GAP)
        Seq(deviceCombo, mappingCombo).foreach(cb => {
            cb.setPreferredSize(null)
            cb.setPreferredSize(new Dimension(w, combos.head.getPreferredSize.height))
        })
    }

    // The tabs as large as the second one needs with all its rows, or grown for a longer text. The first
    // one has that place for its list. Lower if the dialog would be higher than the display (e.g. at 175%
    // on one of 1080 lines): the page scrolls then, beside its bar.
    private def fitTabs(): Unit = {
        val in = remapPage.getInsets
        val width = pageWidth + in.left + in.right
        val shown = mappingLabel.isVisible
        Seq(mappingLabel, mappingCombo).foreach(_.setVisible(true))
        pageHeight = math.max(pageHeight, remapPage.getLayout.asInstanceOf[StackLayout].heightFor(remapPage, width))
        Seq(mappingLabel, mappingCombo).foreach(_.setVisible(shown))

        if (frame.isDisplayable) {
            val scrolls = Seq(deviceScroll, remapScroll)
            scrolls.foreach(_.setPreferredSize(new Dimension(width, pageHeight)))
            tabs.invalidate()
            val over = frame.getPreferredSize.height - workingArea(frame).height
            if (over > 0) {
                val bar = remapScroll.getVerticalScrollBar.getPreferredSize.width
                scrolls.foreach(_.setPreferredSize(
                    new Dimension(width + bar, math.max(UIScale.scale(100), pageHeight - over))))
                tabs.invalidate()
            }
            fit(frame)
        }
    }

    // The state of the mapping shown, if it is as applied: why it does not work
    private def stoppedText: Option[String] = {
        if (isEnabledDirty) None
        else selected.filter(_ => shownChoice != Remap.Choice.Common) match {
            case Some(id) =>
                if (isChanged(id)) None
                else appliedOf(id).flatMap(_.stopped).map {
                    case Remap.Stopped.ByTrigger(b) => Remap.pausedMessage(b)
                    case Remap.Stopped.InvalidFile =>
                        "The devices file contains invalid settings: this device is not remapped"
                }
            case None => if (isCommonDirty) None else Remap.getPausedMessage
        }
    }

    // An error is that of the mapping shown first, else with the name of its device
    private def errorText(errors: Seq[(Option[String], String)]): Option[(String, Option[String])] = {
        def isShown(id: Option[String]) = (id, selected) match {
            case (None, None) => true
            case (Some(a), Some(b)) => DeviceSettings.sameId(a, b)
            case _ => false
        }
        errors.find(e => isShown(e._1)).map { case (_, msg) => (conv(msg), None) }.orElse(
            errors.headOption.map { case (id, msg) =>
                val name = id.map(nameOf).getOrElse(conv("Common mapping"))
                val shown = ShortLabel.shortenMiddle(widthOf(statusRow, _), pageWidth * 2 / 3, name)
                (s"$shown: ${conv(msg)}", Option.when(shown != name)(s"$name: ${conv(msg)}"))
            })
    }

    private def updateState(): Unit = {
        val admin = isAdmin()
        enabledCheck.setEnabled(admin)
        val changeable = admin && enabledCheck.isSelected
        // Also to look at the settings while they cannot be changed
        deviceCombo.setEnabled(DeviceSettings.isLoaded)
        mappingCombo.setEnabled(changeable)
        val editable = changeable && (selected.isEmpty || shownChoice == Remap.Choice.Own)
        combos.foreach(_.setEnabled(editable))
        buttonLabels.foreach(_.setEnabled(editable))
        clearButton.setEnabled(editable)

        val errors = draftErrors

        // Nothing left to be saved in that file, or it has been written since (by the first tab)
        if ((notSaved.contains(DEVICES_NOT_SAVED) && (changedDevices.isEmpty || DeviceSettings.getWrites != writesThen)) ||
            (notSaved.contains(REMAP_NOT_SAVED) && !(isEnabledDirty || isCommonDirty)))
            notSaved = None
        applyButton.setEnabled(admin && isDirty && errors.isEmpty)
        restartButton.setEnabled(canRestart())

        val warning = errorText(errors)
            .orElse(stoppedText.map(t => (conv(t), None)))
            .orElse(notSaved.orElse(
                if (!DeviceSettings.isLoaded)
                    Some("The devices file could not be read: only the common mapping can be changed")
                else Remap.getLoadError.map {
                    case Remap.LoadError.ReadError(_) => "The remap file could not be read: remapping is disabled"
                    case Remap.LoadError.InvalidFile(_) => "The remap file contains invalid settings: remapping is disabled"
                }).map(t => (conv(t), None)))
        status = warning match {
            case Some((text, _)) => (NoteKind.Warning, text)
            case None => (NoteKind.Plain, conv("Click Apply to save and activate changes"))
        }
        setTip(statusRow, warning.flatMap(_._2))
        statusBinding.refresh()
        fitTabs()
    }

    // The state of the first tab: the changes of its switches are stored at once, and may stop a mapping
    private def updateListState(): Unit = {
        val warning =
            if (!DeviceSettings.isLoaded) Some("The devices file could not be read: the devices cannot be changed")
            else if (DeviceSettings.getStoreError.isDefined) Some(DEVICES_NOT_SAVED)
            // A device used for scrolling again: the trigger takes a button of its mapping
            else if (isAdmin()) Remap.getDevicePausedMessage
            else None
        listStatus = warning match {
            case Some(text) => (NoteKind.Warning, conv(text))
            case None => (NoteKind.Plain, conv("Changes are applied and saved at once"))
        }
        listStatusBinding.refresh()
    }

    // The mapping of the device selected, in the rows
    private def showSelected(): Unit = {
        withRefreshing {
            if (mappingCombo.isVisible != selected.isDefined) {
                Seq(mappingLabel, mappingCombo).foreach(_.setVisible(selected.isDefined))
                // What is under them moves
                hideToolTip()
            }
            if (mappingCombo.getItemCount > 0)
                mappingCombo.setSelectedIndex(mappingChoices.indexWhere(_._1 == shownChoice))
            val targets = shownTargets
            for (i <- 0 until BUTTON_COUNT if combos(i).getItemCount > 0)
                combos(i).setSelectedIndex(math.max(0, choices(i).indexOf(Remap.normalizeTarget(i, targets(i)))))
        }
        updateState()
    }

    // The width of a box that is not for its text
    private def comboFrame(): Int = {
        val sample = new PlainComboBox[String]
        val text = "W" * 40
        sample.setPrototypeDisplayValue(text)
        sample.getPreferredSize.width - widthOf(sample, text)
    }

    // The names in the width of the list, and the tooltip of the one selected
    private def showNames(): Unit = {
        val width = deviceCombo.getPreferredSize.width - comboFrame()
        val shown = items.map(d =>
            ListedDevice(d.id, ShortLabel.shortenMiddle(widthOf(deviceCombo, _), width, d.name)))
        val index = math.max(0, items.indexWhere(_.id == selected))
        withRefreshing {
            if (shown != listed || deviceCombo.getItemCount != shown.length) {
                listed = shown
                deviceCombo.removeAllItems()
                shown.foreach(deviceCombo.addItem)
            }
            if (deviceCombo.getSelectedIndex != index) deviceCombo.setSelectedIndex(index)
        }
        setTip(deviceCombo, Option.when(shown(index).text != items(index).name)(items(index).name))
    }

    private def showLastUsed(name: Option[String]): Unit = {
        val format = conv("Last used device: {0}")
        // Not MessageFormat: a name with an apostrophe or a brace stays as it is
        lastUsedLabel.show(name.getOrElse("-"), n => format.replace("{0}", n))
    }

    // What has changed is shown a little later, once for several changes: two devices moved together
    // would show it again without end
    private val later = new Timer(100, _ => refreshDevices())
    later.setRepeats(false)

    // From the start of show until the dialog is closed: the devices are known only then (Devices.setShown)
    private var isOpen = false

    // The devices connected or set, and those edited, also removed meanwhile. Not while the list is
    // open: when it is closed. Nor while the dialog is closed: the device selected and the cards are
    // those of the next time.
    private def refreshDevices(): Unit = {
        if (isOpen && !deviceCombo.isPopupVisible) {
            val devices = Devices.list
            def isListed(id: String) = devices.exists(d => DeviceSettings.sameId(d.id, id))
            val removed = changedDevices.filterNot(isListed).map(Devices.Info(_, None, false))
            val named = (devices ++ removed).map(d => (d, DeviceNames.find(d)))
            def shownName(d: Devices.Info, name: Option[String]): String = name match {
                case Some(n) if named.count(_._2 == name) > 1 => s"$n - ${d.id}"
                case Some(n) => n
                case None => d.id
            }
            items = DeviceItem(None, conv("Common mapping")) +:
                (if (DeviceSettings.isLoaded)
                    named.map { case (d, name) =>
                        val n = shownName(d, name)
                        DeviceItem(Some(d.id), if (d.path.isDefined) n else s"$n (${conv("Not connected")})")
                    }
                 else Vector.empty)
            // Its ID as it is listed now (another case); the common mapping if it is not any more
            selected = selected.flatMap(id => items.flatMap(_.id).find(DeviceSettings.sameId(_, id)))
            val rows = devices.map(d => {
                val connected = d.path.isDefined
                // One not connected is told on the line of its name: its ID, maybe all that tells it
                // from another, has the width beside its button
                val (name, detail) = DeviceNames.find(d) match {
                    case Some(n) => (if (connected) n else s"$n (${conv("Not connected")})", d.id)
                    case None => if (connected) (d.id, "") else (conv("Not connected"), d.id)
                }
                DeviceList.Row(d.id, name, detail,
                               state = if (d.isLastUsed) conv("In use") else "",
                               isOn = !DeviceSettings.isExcluded(d.id),
                               removeText = if (connected) "" else conv("Delete"))
            })
            deviceList.show(rows, DeviceSettings.isLoaded)
            updateListState()
            showNames()
            showLastUsed(named.find(_._1.isLastUsed).map { case (d, name) => shownName(d, name) })
            showSelected()
        }
    }

    // A row of the list whose button was pressed
    private def removeRow(id: String): Unit = {
        if (removeDevice(frame, id))
            // With what was not applied: it would be listed still on the second tab
            drafts -= id
        // Also if it was connected meanwhile
        refreshDevices()
    }

    // The rows changed by the user: the mapping shown is edited
    private def targetsEdited(): Unit = {
        val targets = Vector.tabulate(BUTTON_COUNT)(i =>
            choices(i).lift(combos(i).getSelectedIndex).getOrElse(Remap.Target.NoChange))
        selected match {
            case None => common = targets
            case Some(id) => drafts(id) = draftOf(id).copy(own = Some(targets))
        }
        updateState()
    }

    private def mappingEdited(): Unit =
        for (id <- selected; (choice, _) <- mappingChoices.lift(mappingCombo.getSelectedIndex)) {
            val draft = draftOf(id)
            if (choice != draft.choice) {
                // Its own starts as the common one is now
                val own = if (choice == Remap.Choice.Own) draft.own.orElse(Some(common)) else draft.own
                drafts(id) = Draft(choice, own)
                showSelected()
            }
        }

    private def deviceSelected(): Unit =
        items.lift(deviceCombo.getSelectedIndex).foreach(item => {
            selected = item.id
            showNames()
            showSelected()
        })

    // Shown by refreshDevices after
    private def loadFromApplied(): Unit = {
        val cfg = Remap.getConfig
        withRefreshing(enabledCheck.setSelected(cfg.enabled))
        common = cfg.targets
        drafts.clear()
    }

    // The devices are read, and their changes told, while the dialog is open
    private def setOpen(b: Boolean): Unit = {
        isOpen = b
        if (b) {
            DeviceNames.askAgain()
            Devices.setChanged(Some(() => SwingUtilities.invokeLater(() =>
                if (isOpen && !later.isRunning) later.start())))
        }
        else {
            Devices.setChanged(None)
            later.stop()
        }
        Devices.setShown(b)
    }

    // The boxes as wide as the widest of their texts
    private def fitComboBoxes(): Unit = {
        combos.foreach(_.setPreferredSize(null))
        val w = math.max(combos.map(_.getPreferredSize.width).max, UIScale.scale(160))
        combos.foreach(cb => cb.setPreferredSize(new Dimension(w, cb.getPreferredSize.height)))
    }

    private def retext(): Unit = {
        withRefreshing {
            frame.setTitle(s"${Context.PROGRAM_NAME} - ${conv("Device Settings")}")
            tabs.setTitleAt(Tab.Devices.ordinal, conv("Target Devices"))
            tabs.setTitleAt(Tab.Remapping.ordinal, conv("Remapping"))
            headingLabel.setText(conv("Devices Used for Scrolling"))
            explanationLabel.setText(
                conv("Mice, trackballs and other pointing devices\nThe buttons of a device turned off are not triggers"))
            sameLabel.setText(conv("Devices of the same model are shown as one"))
            adminNote.setText(conv("Available only as administrator"))
            restartButton.setText(conv("Restart as administrator"))
            restartButton.setToolTipText(conv("Windows asks for permission (User Account Control)"))
            // Its button is not shown as administrator
            if (!isAdmin())
                shieldIcon(restartButton.getFontMetrics(restartButton.getFont).getHeight).foreach(restartButton.setIcon)
            enabledCheck.setText(conv("Enable button remapping"))
            deviceLabel.setText(conv("Device"))
            mappingLabel.setText(conv("Remapping"))
            // The texts of a box again, the one selected kept
            def setItems(cb: PlainComboBox[String], texts: Seq[String]): Unit = {
                val sel = cb.getSelectedIndex
                cb.removeAllItems()
                texts.foreach(cb.addItem)
                cb.setSelectedIndex(math.max(0, sel))
            }
            setItems(mappingCombo, mappingChoices.map(c => conv(c._2)))
            for (i <- 0 until BUTTON_COUNT) {
                buttonLabels(i).setText(conv(Remap.buttonLabel(i)))
                // A space for no change: an empty text would make the row of the list lower
                setItems(combos(i), choices(i).map(t => Some(convTarget(Remap.targetLabel(t))).filter(_.nonEmpty).getOrElse(" ")))
            }
            clearButton.setText(conv("Clear"))
            applyButton.setText(conv("Apply"))
            closeButton.setText(conv("Close"))
            fitComboBoxes()
            fitWidth()
            pageHeight = 0
        }
        updateState()
        refreshDevices()
    }

    // Apply: saved and applied, or why not shown
    private def tryApply(): Boolean = {
        def showError(heading: String, e: Throwable, what: String): Unit = {
            val why = Option(e.getMessage).getOrElse(e.toString)
            Dialog.showError(frame, conv(heading), new Exception(s"$why\n${conv(what)}", e))
        }
        Remap(draftConfig, draftChanges) match {
            case Right(()) =>
                loadFromApplied()
                refreshDevices()
                onApplied()
                true
            case Left(error) =>
                error match {
                    case Remap.ApplyError.Refused(_) => updateState()
                    case Remap.ApplyError.DevicesNotStored(e) =>
                        notSaved = Some(DEVICES_NOT_SAVED)
                        writesThen = DeviceSettings.getWrites
                        updateState()
                        showError(DEVICES_NOT_SAVED, e, "Nothing was applied.")
                    case Remap.ApplyError.CommonNotStored(e, hasAppliedDevices) =>
                        notSaved = Some(REMAP_NOT_SAVED)
                        // Those of the devices are done: what is left is the common mapping, and the switch
                        if (hasAppliedDevices) drafts.clear()
                        updateState()
                        refreshDevices()
                        showError(REMAP_NOT_SAVED, e,
                            if (hasAppliedDevices)
                                "The mappings of the devices were saved and applied, but not the common mapping nor whether remapping is enabled."
                            else "Nothing was applied.")
                        if (hasAppliedDevices) onApplied()
                }
                false
        }
    }

    private def clearSelections(): Unit = {
        withRefreshing(combos.foreach(_.setSelectedIndex(0)))
        targetsEdited()
    }

    private def hide(): Unit = {
        frame.setVisible(false)
        setOpen(false)
    }

    // Closed with changes: applied, discarded, or kept open (Cancel, Esc). Changes that cannot be
    // applied are only discarded.
    private def confirmAndClose(): Unit = {
        // What is asked about
        tabs.setSelectedIndex(Tab.Remapping.ordinal)
        if (draftErrors.isEmpty)
            Dialog.choose(frame, conv("Do you want to save your changes?"), None,
                          Seq(conv("Apply and Close"), conv("Discard and Close"), conv("Cancel")), 0) match {
                case Some(0) => if (tryApply()) hide()
                case Some(1) =>
                    loadFromApplied()
                    hide()
                case _ => ()
            }
        else
            Dialog.choose(frame, conv("Discard changes and close?"),
                          Some(conv("This configuration cannot be saved. Your changes will be lost.")),
                          Seq(conv("Discard and Close"), conv("Cancel")), 1) match {
                case Some(0) =>
                    loadFromApplied()
                    hide()
                case _ => ()
            }
    }

    // However the dialog is closed (Esc, Close, the close box)
    private def close(): Unit = {
        if (isAdmin() && isDirty) confirmAndClose()
        else hide()
    }

    // A tab: its rows one under another, scrolled if they are higher than it
    private def scrollOf(page: PagePanel): JScrollPane = {
        val scroll = new JScrollPane(page, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                                     ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER)
        scroll.setBorder(BorderFactory.createEmptyBorder())
        scroll.setOpaque(false)
        scroll.getViewport.setOpaque(false)
        hideToolTipByScroll(scroll)
        // Laid out again at the width beside the bar (as the pages of the settings dialog)
        var viewportWidth = -1
        scroll.getViewport.addComponentListener(new java.awt.event.ComponentAdapter {
            override def componentResized(e: java.awt.event.ComponentEvent): Unit = {
                val w = scroll.getViewport.getWidth
                if (w != viewportWidth) {
                    viewportWidth = w
                    page.revalidate()
                }
            }
        })
        scroll
    }

    // At its own width in a row as wide as the page
    private def leading(c: JComponent): JPanel = {
        val p = new JPanel(new FlowLayout(FlowLayout.LEADING, 0, 0))
        p.setOpaque(false)
        p.add(c)
        p
    }

    private val devicePage = new PagePanel
    private val deviceScroll = scrollOf(devicePage)
    private val remapPage = new PagePanel
    private val remapScroll = scrollOf(remapPage)

    // The first tab
    locally {
        devicePage.setBorder(new ScaledEmptyBorder(12, 12, 12, 12))
        Seq(explanationLabel, sameLabel).foreach(Theme.setSmall)
        devicePage.add(headingLabel, RowPlace())
        devicePage.add(explanationLabel, RowPlace(top = 2))
        devicePage.add(deviceList.panel, RowPlace(top = 8))
        devicePage.add(sameLabel, RowPlace(top = 8))
        devicePage.add(listStatusRow, RowPlace(top = 8))
    }

    // The second tab
    locally {
        def addField(p: JPanel, c: JComponent, x: Int, y: Int, fill: Boolean = false, columns: Int = 1, top: Int = 6): Unit = {
            val gc = new GridBagConstraints()
            gc.gridx = x
            gc.gridy = y
            gc.gridwidth = columns
            gc.anchor = if (x == 0) GridBagConstraints.LINE_START else GridBagConstraints.LINE_END
            gc.fill = if (fill) GridBagConstraints.HORIZONTAL else GridBagConstraints.NONE
            gc.weightx = if (fill) 1 else 0
            gc.insets = new Insets(if (y == 0) 0 else UIScale.scale(top), 0, 0,
                                   if (x == 0 && columns == 1) UIScale.scale(FIELD_GAP) else 0)
            p.add(c, gc)
        }

        remapPage.setBorder(new ScaledEmptyBorder(12, 12, 12, 12))
        // Not as administrator: said, and the restart offered (as in the settings dialog)
        if (!isAdmin()) {
            val lineHeight = () => adminNote.getFontMetrics(adminNote.getFont).getHeight
            adminNote.setIcon(new NoteIcon(NoteKind.Warning, lineHeight))
            adminNote.setIconTextGap(UIScale.scale(4))
            Theme.setSmall(adminNote)
            remapPage.add(adminNote, RowPlace())
            restartButton.addActionListener(_ => restartAsAdmin(frame))
            remapPage.add(leading(restartButton), RowPlace(top = 6))
        }
        enabledCheck.addActionListener(_ => if (!refreshing) updateState())
        remapPage.add(leading(enabledCheck), RowPlace(top = 8))

        deviceCard.setBorder(new ScaledEmptyBorder(12, 16, 12, 16))
        addField(deviceCard, deviceLabel, 0, 0)
        addField(deviceCard, deviceCombo, 1, 0, fill = true)
        Theme.setSmall(lastUsedLabel)
        lastUsedLabel.putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE,
                                        "foreground: $Label.disabledForeground")
        // As wide as the card leaves: the dialog does not widen for a name
        addField(deviceCard, lastUsedLabel, 0, 1, fill = true, columns = 2, top = 4)
        addField(deviceCard, mappingLabel, 0, 2)
        addField(deviceCard, mappingCombo, 1, 2, fill = true)
        deviceCombo.addActionListener(_ => if (!refreshing) deviceSelected())
        // What changed while the list was open: after its choice is handled
        deviceCombo.addPopupMenuListener(new PopupMenuListener {
            def popupMenuWillBecomeVisible(e: PopupMenuEvent): Unit = ()
            def popupMenuWillBecomeInvisible(e: PopupMenuEvent): Unit =
                SwingUtilities.invokeLater(() => refreshDevices())
            def popupMenuCanceled(e: PopupMenuEvent): Unit = ()
        })
        mappingCombo.addActionListener(_ => if (!refreshing) mappingEdited())
        remapPage.add(deviceCard, RowPlace(top = 4))

        card.setBorder(new ScaledEmptyBorder(12, 16, 12, 16))
        for (i <- 0 until BUTTON_COUNT) {
            addField(card, buttonLabels(i), 0, i)
            card.getLayout.asInstanceOf[GridBagLayout].setConstraints(buttonLabels(i), {
                val gc = card.getLayout.asInstanceOf[GridBagLayout].getConstraints(buttonLabels(i))
                gc.weightx = 1
                gc
            })
            combos(i).addActionListener(_ => if (!refreshing) targetsEdited())
            addField(card, combos(i), 1, i)
        }
        remapPage.add(card, RowPlace(top = 8))
        remapPage.add(statusRow, RowPlace(top = 8))

        clearButton.addActionListener(_ => clearSelections())
        applyButton.addActionListener(_ => tryApply())
        val bottom = new JPanel(new BorderLayout())
        bottom.setOpaque(false)
        bottom.add(clearButton, BorderLayout.WEST)
        bottom.add(applyButton, BorderLayout.EAST)
        remapPage.add(bottom, RowPlace(top = 8))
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

        // In the order of Tab
        tabs.addTab("", deviceScroll)
        tabs.addTab("", remapScroll)
        // Also by a key
        tabs.addChangeListener(_ => hideToolTip())

        closeButton.addActionListener(_ => close())
        val bottom = new JPanel(new FlowLayout(FlowLayout.TRAILING, 0, 0))
        bottom.add(closeButton)
        val root = new JPanel(new BorderLayout(0, UIScale.scale(8)))
        root.setBorder(new ScaledEmptyBorder(8, 12, 12, 12))
        root.add(tabs, BorderLayout.CENTER)
        root.add(bottom, BorderLayout.SOUTH)
        frame.setContentPane(root)

        // The colors set from the look and feel (the notes): set again
        Theme.addListener(() => {
            if (frame.isDisplayable) {
                statusBinding.refresh()
                listStatusBinding.refresh()
                fit(frame)
            }
        })
    }

    def isVisible: Boolean = frame.isVisible

    // With the devices as they are now: they are read first
    private def open(): Unit = {
        val first = !frame.isDisplayable
        // Its insets and the display are known (fitTabs)
        if (first) frame.addNotify()
        setOpen(true)
        loadFromApplied()
        // The mapping applied, and the language, may have changed since it was shown
        retext()
        frame.pack()
        if (first) centerOnCursorDisplay(frame)
        moveIntoWorkingArea(frame)
    }

    // On a tab, if it is given, else on the last one shown
    def show(tab: Option[Tab] = None): Unit = {
        tab.foreach(t => tabs.setSelectedIndex(t.ordinal))
        if (!frame.isVisible) {
            open()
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
        SwingUtilities.invokeLater(() => {
            restartButton.setEnabled(canRestart())
            refreshDevices()
        })

    // The language has changed (the edits kept). Any thread.
    def retextLater(): Unit =
        SwingUtilities.invokeLater(() => if (isOpen) retext())

    // For the tests (on the Swing thread)
    private[hooktest] object ForTests {
        // As show, the window not shown, and closed with the changes discarded
        def open(): Unit = DeviceDialog.this.open()
        def close(): Unit = hide()
        def isOpen: Boolean = DeviceDialog.this.isOpen
        def retext(): Unit = DeviceDialog.this.retext()
        def refresh(): Unit = refreshDevices()
        def isRefreshPending: Boolean = later.isRunning
        def select(button: Int, target: Remap.Target): Unit =
            combos(button).setSelectedIndex(choices(button).indexOf(target))
        def setEnabled(b: Boolean): Unit = if (enabledCheck.isSelected != b) enabledCheck.doClick()
        def selectDevice(id: Option[String]): Unit = deviceCombo.setSelectedIndex(items.indexWhere(_.id == id))
        def selectChoice(choice: Remap.Choice): Unit =
            mappingCombo.setSelectedIndex(mappingChoices.indexWhere(_._1 == choice))
        def selectedDevice: Option[String] = selected
        def shownChoice: Option[Remap.Choice] = Option.when(mappingCombo.isVisible)(DeviceDialog.this.shownChoice)
        def deviceNames: Seq[String] = items.map(_.name)
        def deviceTexts: Seq[String] = (0 until deviceCombo.getItemCount).map(deviceCombo.getItemAt(_).text)
        def deviceTip: Option[String] = Option(deviceCombo.getToolTipText)
        def selectedTab: Tab = Tab.fromOrdinal(tabs.getSelectedIndex)
        def selectTab(tab: Tab): Unit = tabs.setSelectedIndex(tab.ordinal)
        def deviceComboEnabled: Boolean = deviceCombo.isEnabled
        def mappingComboEnabled: Boolean = mappingCombo.isEnabled
        def combosEnabled: Seq[Boolean] = combos.map(_.isEnabled)
        def enabledCheckEnabled: Boolean = enabledCheck.isEnabled
        def clear(): Unit = clearButton.doClick()
        def clearEnabled: Boolean = clearButton.isEnabled
        def applyEnabled: Boolean = applyButton.isEnabled
        def statusText: String = status._2
        def statusTip: Option[String] = Option(statusRow.getToolTipText)
        def listStatusText: String = listStatus._2
        def lastUsedText: String = lastUsedLabel.getText
        def comboTexts: Seq[String] = combos.map(cb => Option(cb.getSelectedItem).map(_.toString).getOrElse(""))
        def itemTexts(button: Int): Seq[String] = (0 until combos(button).getItemCount).map(combos(button).getItemAt)
        def apply(): Boolean = tryApply()
        def isDirty: Boolean = DeviceDialog.this.isDirty
        def list: DeviceList = deviceList
    }
}

object DeviceDialog {
    // The tabs, in their order
    enum Tab {
        case Devices, Remapping
    }

    // Between a label and its box, in the units of the UI (not scaled)
    private val FIELD_GAP = 16

    // The mapping of a device as edited in the dialog: its own is kept while another choice is selected
    private final case class Draft(choice: Remap.Choice, own: Option[Vector[Remap.Target]])

    // An item of the list of the devices: the common mapping (None), or a device
    private final case class DeviceItem(id: Option[String], name: String)

    // It as it is in the box, its name shortened: two devices may have the same text, told apart by the ID
    private final case class ListedDevice(id: Option[String], text: String) {
        override def toString: String = text
    }

    private val mappingChoices = Vector(
        Remap.Choice.Common -> "Common mapping", Remap.Choice.Own -> "Own mapping", Remap.Choice.Off -> "No remapping")

    private val noTargets: Vector[Remap.Target] = Vector.fill(Remap.BUTTON_COUNT)(Remap.Target.NoChange)
}
