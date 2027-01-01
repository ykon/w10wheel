package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import scala.collection.immutable.TreeMap

import com.google.gson.JsonObject

// The mouse buttons replaced with other buttons (as X-Mouse Button Control assigns them), as in
// W10Wheel.NET (Remap.fs). The buttons: 0 left, 1 right, 2 middle, 3 X1, 4 X2. The mapping common to the
// devices is in the settings file (Settings), common to all the profiles too, and written by Apply in the
// dialog of the devices. A device can have its own mapping, or none (DeviceSettings). It works only as
// administrator (isActive): otherwise a button replaced over the window of a program running as
// administrator would be lost (Windows does not pass the input sent to it).
object Remap {
    private val logger = Logger.getLogger()

    val BUTTON_COUNT = 5

    enum Target {
        case NoChange
        case Button(button: Int)
        case Disabled
    }

    // targets: one for each button (BUTTON_COUNT)
    final case class Config(enabled: Boolean, targets: Vector[Target])

    // The mapping that a device uses: that common to all, its own, or none (its buttons as they are)
    enum Choice {
        case Common, Own, Off
    }

    // Why the mapping of a device does not work: the trigger takes one of its buttons (it works again
    // with another trigger), it leaves no left or right button (applied while it was not checked, or
    // changed in the file: the message of validate), or a value of it in the file is not valid (both until
    // it is applied again)
    enum Stopped {
        case ByTrigger(button: Int)
        case NoButton(msg: String)
        case InvalidFile
    }

    // A device that does not use the common mapping (DeviceSettings), by its hardware ID. targets: its
    // own mapping (NoChange if it has none), a value not valid as NoChange.
    final case class DeviceMap(id: String, choice: Choice, targets: Vector[Target], hasInvalidValue: Boolean,
                               stopped: Option[Stopped], isActive: Boolean)

    // A change of the mapping of a device, to be applied (targets: only for its own)
    final case class DeviceChange(id: String, choice: Choice, targets: Vector[Target])

    // Why nothing was applied: refused (validateChanges), or the settings file could not be written
    enum ApplyError {
        case Refused(msg: String)
        case NotStored(e: Throwable)
    }

    private val buttonKeys = Settings.BUTTONS
    private val buttonNames = Vector("Left", "Right", "Middle", "X1", "X2")
    private val buttonLabels = Vector("Left Button", "Right Button", "Middle Button", "X1 Button", "X2 Button")
    private val targetLabels = Vector("Left", "Right", "Middle", "X1 (Back)", "X2 (Forward)")

    private def checkButton(button: Int, name: String): Unit =
        if (button < 0 || button >= BUTTON_COUNT)
            throw new IndexOutOfBoundsException(s"$name: $button")

    def buttonKey(button: Int): String = {
        checkButton(button, "button")
        buttonKeys(button)
    }

    // The name of a button as the rows of the dialog show it (an English text: converted)
    def buttonLabel(button: Int): String = {
        checkButton(button, "button")
        buttonLabels(button)
    }

    // The value of a target in the file
    def targetValue(target: Target): String = target match {
        case Target.NoChange => "NoChange"
        case Target.Button(b) =>
            checkButton(b, "target")
            buttonNames(b)
        case Target.Disabled => "Disabled"
    }

    // The text of a target in the boxes of the dialog (converted by Locale.convRemapTarget)
    def targetLabel(target: Target): String = target match {
        case Target.NoChange => ""
        case Target.Button(b) =>
            checkButton(b, "target")
            targetLabels(b)
        case Target.Disabled => "Disable"
    }

    // Not valid with spaces at its ends (the files of an older version are read without them: OldSettings)
    private def tryParseTarget(s: String): Option[Target] = {
        if (s.equalsIgnoreCase("NoChange")) Some(Target.NoChange)
        else if (s.equalsIgnoreCase("Disabled")) Some(Target.Disabled)
        else buttonNames.indexWhere(_.equalsIgnoreCase(s)) match {
            case -1 => None
            case b => Some(Target.Button(b))
        }
    }

    // A button mapped to itself is not changed
    def normalizeTarget(physButton: Int, target: Target): Target = target match {
        case Target.Button(b) if b == physButton => Target.NoChange
        case _ => target
    }

    private def checkTargets(targets: Seq[Target]): Unit =
        if (targets == null || targets.length != BUTTON_COUNT)
            throw new IllegalArgumentException(s"targets must have $BUTTON_COUNT entries")

    def normalizeTargets(targets: Seq[Target]): Vector[Target] = {
        checkTargets(targets)
        Vector.tabulate(BUTTON_COUNT)(i => normalizeTarget(i, targets(i)))
    }

    private val noTargets: Vector[Target] = Vector.fill(BUTTON_COUNT)(Target.NoChange)

    def defaultConfig: Config =
        Config(false, noTargets)

    def consumedButtonOfTrigger(trigger: Trigger): Option[Int] = trigger match {
        case MiddleTrigger => Some(2)
        case X1Trigger => Some(3)
        case X2Trigger => Some(4)
        case _ => None
    }

    // The buttons a scroll trigger can take (consumedButtonOfTrigger)
    val triggerButtons: Vector[Int] = Vector(2, 3, 4)

    // The button the scroll trigger takes is named: each button has its own text in LocaleData
    def conflictMessage(button: Int): String =
        s"${buttonLabel(button)} conflicts with the trigger"

    private def pausedFor(reason: String): String = s"Remapping is paused: $reason"
    def pausedMessage(button: Int): String = pausedFor(conflictMessage(button))

    // The same for the mapping of a device, not that of which
    private def devicePausedFor(reason: String): String = s"The mapping of a device is paused: $reason"

    // Why the mapping of the device shown does not work
    def stoppedMessage(stopped: Stopped): String = stopped match {
        case Stopped.ByTrigger(button) => pausedMessage(button)
        case Stopped.NoButton(msg) => pausedFor(msg)
        case Stopped.InvalidFile => "The settings file contains invalid settings: this device is not remapped"
    }

    // Why the targets cannot be applied (an English text), None if they can: Left and Right must
    // each come from some button. consumed: the button the scroll trigger takes (it scrolls, it is
    // neither Left nor Right): if the targets are valid without it, the conflict is said.
    private def validateWithConsumed(consumed: Option[Int], targets: Seq[Target]): Option[String] = {
        checkTargets(targets)
        var hasLeft = false
        var hasRight = false
        for (i <- 0 until BUTTON_COUNT if !consumed.contains(i)) {
            val effective = normalizeTarget(i, targets(i)) match {
                case Target.NoChange => Some(i)
                case Target.Button(b) => Some(b)
                case Target.Disabled => None
            }
            effective match {
                case Some(0) => hasLeft = true
                case Some(1) => hasRight = true
                case _ => ()
            }
        }
        (hasLeft, hasRight) match {
            case (true, true) => None
            case _ if consumed.isDefined && validateWithConsumed(None, targets).isEmpty =>
                Some(conflictMessage(consumed.get))
            case (false, false) => Some("No Left or Right button")
            case (false, true) => Some("No Left button")
            case (true, false) => Some("No Right button")
        }
    }

    def validateForTrigger(trigger: Trigger, targets: Seq[Target]): Option[String] =
        validateWithConsumed(consumedButtonOfTrigger(trigger), targets)

    // The setting of a device (DeviceSettings) that is the choice of its mapping
    private val KEY_REMAP = "remap"

    // The mapping of a device: its choice, its targets, and whether a value is not valid. The common one if
    // it is not set, or not valid.
    private def readDevice(d: DeviceSettings.Device): (Choice, Vector[Target], Boolean) = {
        val choice = d.remap.get(KEY_REMAP) match {
            case Some(v) if v.equalsIgnoreCase("own") => Choice.Own
            case Some(v) if v.equalsIgnoreCase("none") => Choice.Off
            case _ => Choice.Common
        }
        if (choice != Choice.Own)
            (choice, noTargets, false)
        else {
            // None: not set, Some(None): not valid
            val read = buttonKeys.map(k => d.remap.get(k).map(tryParseTarget))
            (choice, normalizeTargets(read.map(_.flatten.getOrElse(Target.NoChange))), read.contains(Some(None)))
        }
    }

    private def valuesOfDevice(c: DeviceChange): Vector[(String, String)] = c.choice match {
        case Choice.Common => Vector.empty
        case Choice.Off => Vector(KEY_REMAP -> "none")
        case Choice.Own =>
            (KEY_REMAP -> "own") +: normalizeTargets(c.targets).zipWithIndex.collect {
                case (t, i) if t != Target.NoChange => buttonKey(i) -> targetValue(t)
            }
    }

    // The mappings in use, and whether each works: replaced whole. suspendedBy: the button the trigger
    // takes while it suspends the common mapping (None: not suspended), kept so that the paused message
    // names the button that suspended it. excluded: the devices that W10Wheel is not used with
    // (DeviceSettings.isExcluded), in upper case (idsOf): no mapping works on them.
    private final case class Maps(common: Config, isCommonActive: Boolean, suspendedBy: Option[Int],
                                  devices: Vector[DeviceMap], excluded: Set[String]) {
        val byId: TreeMap[String, DeviceMap] = DeviceSettings.idMap(devices.map(d => d.id -> d))
        val isAnyActive: Boolean = isCommonActive || devices.exists(_.isActive)
        // Which mappings work: the common one, and on which devices it does not, and those of the devices
        def active: (Boolean, Set[String], Set[String]) =
            (isCommonActive, if (isCommonActive) excluded else Set.empty, idsOf(devices.filter(_.isActive).map(_.id)))
    }

    private def upperId(id: String): String = id.toUpperCase(java.util.Locale.ROOT)
    private def idsOf(ids: Vector[String]): Set[String] = ids.map(upperId).toSet

    // The mappings are changed on the hook thread (applyInternal, setScrollTrigger, devicesChanged), and
    // read there by the hooks and on the Swing thread by the dialogs: with no lock (HookThread).
    private object State {
        @volatile var maps = Maps(defaultConfig, false, None, Vector.empty, Set.empty)
        @volatile var consumedButton: Option[Int] = None
    }

    def validate(targets: Seq[Target]): Option[String] =
        validateWithConsumed(State.consumedButton, targets)

    def validateConfig(config: Config): Option[String] =
        if (!config.enabled) None else validate(config.targets)

    // Whether the common mapping of the settings file is not valid: it is off then
    @volatile private var invalidConfig = false

    // Releases the targets held by remapping and ends their presses: called when a mapping is applied,
    // or is turned on or off by a change of the trigger or of the devices. The presses in progress are
    // not continued with the new mapping.
    private def resetHeld(): Unit =
        Windows.resetRemapState()

    private def hasMapping(targets: Seq[Target]): Boolean = targets.exists(_ != Target.NoChange)

    // That of a device that W10Wheel is not used with is kept, but does not work. Left and Right are looked
    // for only while remapping is on, and W10Wheel is used with the device.
    private[hooktest] def deviceMapOf(enabled: Boolean, d: DeviceSettings.Device): Option[DeviceMap] = {
        val (choice, targets, hasInvalidValue) = readDevice(d)
        if (choice == Choice.Common)
            None
        else {
            val works = enabled && d.isScroll
            val stopped =
                if (hasInvalidValue) Some(Stopped.InvalidFile)
                else if (!works) None
                else validateWithConsumed(None, targets).map(Stopped.NoButton(_)).orElse(
                    State.consumedButton.filter(_ => validate(targets).isDefined).map(Stopped.ByTrigger(_)))
            Some(DeviceMap(d.id, choice, targets, hasInvalidValue, stopped,
                           works && stopped.isEmpty && hasMapping(targets)))
        }
    }

    // The mappings made again from the common one and the settings of the devices: whether another set
    // of them works
    private def setCommon(common: Config): Boolean = {
        val hasCommon = common.enabled && hasMapping(common.targets)
        val conflict = hasCommon && validate(common.targets).isDefined
        val maps = Maps(common,
                        isCommonActive = hasCommon && !conflict,
                        suspendedBy = if (conflict) State.consumedButton else None,
                        devices = DeviceSettings.getDevices.flatMap(deviceMapOf(common.enabled, _)),
                        excluded = idsOf(DeviceSettings.getDevices.filterNot(_.isScroll).map(_.id)))
        val changed = maps.active != State.maps.active
        State.maps = maps
        changed
    }

    private def normalizeConfig(cfg: Config): Config =
        Config(cfg.enabled, normalizeTargets(cfg.targets))

    // The mappings applied, with the settings of the devices (a load, Apply in the dialog): the state of
    // remapping is reset, whatever changed. On the hook thread: no button event is handled in between.
    private def applyInternal(cfg: Config, devices: Vector[DeviceSettings.Device]): Unit = HookThread.call {
        DeviceSettings(devices)
        setCommon(normalizeConfig(cfg))
        resetHeld()
        Devices.settingsChanged()
    }

    // On the hook thread: after a change of the trigger or of the devices, which may turn a mapping off
    // (or on again), only of a device too: reset as for Apply
    private def recompute(): Unit = {
        if (setCommon(State.maps.common)) resetHeld()
        // Whether the devices are to be told apart
        Devices.settingsChanged()
    }

    // A trigger that conflicts with a mapping turns it off. On the hook thread (Context.setTrigger).
    def setScrollTrigger(trigger: Trigger): Unit = {
        State.consumedButton = consumedButtonOfTrigger(trigger)
        recompute()
    }

    // W10Wheel used with a device or not any more, or its settings removed (on the hook thread)
    def devicesChanged(): Unit = recompute()

    def isSuspendedByTriggerConflict: Boolean =
        State.maps.suspendedBy.isDefined

    // The status text while the trigger suspends the common mapping (an English text)
    def getPausedMessage: Option[String] =
        State.maps.suspendedBy.map(pausedMessage)

    // The same for the mappings of the devices, not that of which: None if the trigger suspends none
    def getDevicePausedMessage: Option[String] =
        State.maps.devices.flatMap(_.stopped).collectFirst {
            case Stopped.ByTrigger(b) => devicePausedFor(conflictMessage(b))
        }

    // The same for whatever stops one of them, while remapping is on and W10Wheel is used with the device.
    // With several stopped, that of the device of an ID first.
    def getDeviceStoppedMessage(first: Option[String]): Option[String] = {
        val maps = State.maps
        def reasonOf(d: DeviceMap): Option[String] =
            d.stopped.filterNot(_ => maps.excluded.contains(upperId(d.id))).map {
                case Stopped.ByTrigger(b) => devicePausedFor(conflictMessage(b))
                case Stopped.NoButton(msg) => devicePausedFor(msg)
                case Stopped.InvalidFile => devicePausedFor("The settings file contains invalid settings")
            }
        if (!maps.common.enabled) None
        else first.flatMap(maps.byId.get).flatMap(reasonOf)
            .orElse(maps.devices.flatMap(reasonOf).headOption)
    }

    // Fast path for the hook thread: no allocation when inactive or not administrator. Any of the
    // mappings.
    def isActive: Boolean =
        State.maps.isAnyActive && Host.isAdmin()

    // Whether the devices are to be told apart for the mappings: some do not use the common one
    def needsDevices: Boolean =
        State.maps.devices.nonEmpty && isActive

    // The target of a button of a device (its ID, None if not known: the common mapping): none on one that
    // W10Wheel is not used with
    def getTargetOf(id: Option[String], button: Int): Target = {
        if (button < 0 || button >= BUTTON_COUNT || !isActive)
            Target.NoChange
        else if (id.exists(DeviceSettings.isExcluded))
            Target.NoChange
        else {
            val maps = State.maps
            id.flatMap(maps.byId.get) match {
                case Some(d) => if (d.isActive) d.targets(button) else Target.NoChange
                case None => if (maps.isCommonActive) maps.common.targets(button) else Target.NoChange
            }
        }
    }

    def getConfig: Config = State.maps.common

    // The devices that do not use the common mapping, connected or not
    def getDevices: Vector[DeviceMap] = State.maps.devices

    def isConfigInvalid: Boolean = invalidConfig

    // The common mapping of the document (Settings), or why a value of it is not valid
    private[hooktest] def readCommonIn(root: JsonObject): Either[String, Config] = {
        val targets = buttonKeys.zipWithIndex.map { case (key, i) =>
            Settings.getRemapText(root, key) match {
                case None => Right(Target.NoChange)
                case Some(s) => tryParseTarget(s).map(normalizeTarget(i, _)).toRight(s"Invalid $key value: $s")
            }
        }
        for {
            enabled <- Settings.getRemapEnabled(root).left.map(s => s"Invalid enabled value: $s")
            ts <- targets.collectFirst { case Left(msg) => msg }.toLeft(targets.collect { case Right(t) => t })
            _ <- (if (enabled) validateWithConsumed(None, ts) else None).toLeft(())
        } yield Config(enabled, ts)
    }

    // The mappings and the settings of the devices of the document (Settings) read, on the Swing thread:
    // what is returned applies them. Remapping is off if the common mapping is not valid.
    def load(root: JsonObject): () => Unit = {
        val config = readCommonIn(root)
        val devices = DeviceSettings.read(root)
        config.left.foreach(msg => logger.warn(s"Remap.load invalid: $msg"))
        () => {
            invalidConfig = config.isLeft
            applyInternal(config.getOrElse(defaultConfig), devices)
        }
    }

    // All the values of the common mapping, and those of a device: what was not valid is replaced
    private[hooktest] def writeCommonIn(root: JsonObject, config: Config): Unit = {
        Settings.setRemapEnabled(root, config.enabled)
        normalizeTargets(config.targets).zipWithIndex.foreach { case (t, i) =>
            Settings.setRemapText(root, buttonKey(i), targetValue(t))
        }
    }

    private[hooktest] def writeDeviceIn(root: JsonObject, change: DeviceChange): Unit =
        Settings.setDeviceRemap(root, change.id, valuesOfDevice(change))

    // Why changes cannot be applied, each with the ID of its device (None: the common mapping). Those not
    // changed are not looked at (one may be stopped by the trigger: it stays so), but when remapping is
    // turned on: all of them then, except a device whose values in the file are not valid (it stays
    // stopped). Nor is a device that W10Wheel is not used with: its mapping does not work.
    def validateChanges(config: Config, changes: Seq[DeviceChange]): Seq[(Option[String], String)] = {
        if (!config.enabled)
            Seq.empty
        else {
            val maps = State.maps
            val enabling = !maps.common.enabled
            def isChanged(id: String) = changes.exists(c => DeviceSettings.sameId(c.id, id))
            val ofCommon =
                if (enabling || changes.isEmpty || normalizeTargets(config.targets) != maps.common.targets)
                    validate(config.targets).map(None -> _).toSeq
                else Seq.empty
            val own =
                changes.filter(_.choice == Choice.Own).map(c => c.id -> c.targets) ++
                (if (enabling)
                    maps.devices.filter(d => d.choice == Choice.Own && !d.hasInvalidValue && !isChanged(d.id))
                        .map(d => d.id -> d.targets)
                 else Seq.empty)
            ofCommon ++ own.filterNot(d => DeviceSettings.isExcluded(d._1)).flatMap { case (id, targets) =>
                validate(targets).map(Some(id) -> _)
            }
        }
    }

    // The changes stored in the settings file, all at once, and in use once they are (Apply in the dialog,
    // on the Swing thread): nothing is done if it cannot be written. The common mapping is not written if
    // only the devices have changed: what is not valid in it stays.
    def apply(config: Config, changes: Seq[DeviceChange]): Either[ApplyError, Unit] = {
        val normalized = normalizeConfig(config)
        validateChanges(normalized, changes).headOption match {
            case Some((_, msg)) => Left(ApplyError.Refused(msg))
            case None =>
                val isCommonChanged = changes.isEmpty || normalized != State.maps.common
                Settings.tryStore { root =>
                    if (isCommonChanged) writeCommonIn(root, normalized)
                    changes.foreach(writeDeviceIn(root, _))
                } match {
                    case Right(()) =>
                        applyInternal(normalized, DeviceSettings.read(Settings.getDocument))
                        if (isCommonChanged) invalidConfig = false
                        Right(())
                    case Left(e) => Left(ApplyError.NotStored(e))
                }
        }
    }

    private[hooktest] object ForTests {
        // As at a start (Harness.reset then releases what an earlier test held: inputLost)
        def reset(): Unit = {
            State.consumedButton = None
            DeviceSettings(Vector.empty)
            setCommon(defaultConfig)
            invalidConfig = false
        }

        // As Apply in the dialog, but in use only
        def setConfig(config: Config): Unit = {
            val normalized = normalizeConfig(config)
            validateConfig(normalized).foreach(err => throw new IllegalArgumentException(err))
            applyInternal(normalized, DeviceSettings.getDevices)
            invalidConfig = false
        }

        // Only the common mapping
        def applyAndSave(config: Config): Either[Throwable, Unit] = Remap(config, Nil).left.map {
            case ApplyError.Refused(msg) => new IllegalArgumentException(msg)
            case ApplyError.NotStored(e) => e
        }
    }
}
