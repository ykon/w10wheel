package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.nio.file.{ NoSuchFileException, NotDirectoryException, Path, Paths }

import scala.collection.immutable.TreeMap

// The mouse buttons replaced with other buttons (as X-Mouse Button Control assigns them), as in
// W10Wheel.NET (Remap.fs). The buttons: 0 left, 1 right, 2 middle, 3 X1, 4 X2. The mapping common
// to the devices is saved in a file of its own (.W10Wheel.remap in Properties.USER_DIR, shared with
// W10Wheel.NET and by all the properties), read at startup and written by Apply in the dialog of the
// devices. A device can have its own mapping, or none (DeviceSettings). It works only
// as administrator (isActive): otherwise a button replaced over the window of a program running as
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

    enum LoadError {
        case ReadError(e: Throwable)
        case InvalidFile(msg: String)
    }

    // The mapping that a device uses: that common to all, its own, or none (its buttons as they are)
    enum Choice {
        case Common, Own, Off
    }

    // Why the mapping of a device does not work: the trigger takes one of its buttons (it works again
    // with another trigger), or what is in the file is not valid (until it is applied again)
    enum Stopped {
        case ByTrigger(button: Int)
        case InvalidFile
    }

    // A device that does not use the common mapping (DeviceSettings), by its hardware ID. targets: its
    // own mapping (NoChange if it has none), a value not valid as NoChange.
    final case class DeviceMap(id: String, choice: Choice, targets: Vector[Target], hasInvalidValue: Boolean,
                               stopped: Option[Stopped], isActive: Boolean)

    // A change of the mapping of a device, to be applied (targets: only for its own)
    final case class DeviceChange(id: String, choice: Choice, targets: Vector[Target])

    // What could not be applied: refused (validateChanges), nothing done as the file of the devices
    // could not be written, or only the changes of the devices done, if any (hasAppliedDevices)
    enum ApplyError {
        case Refused(msg: String)
        case DevicesNotStored(e: Throwable)
        case CommonNotStored(e: Throwable, hasAppliedDevices: Boolean)
    }

    private val KEY_ENABLED = "enabled"

    private val buttonKeys = Vector("left", "right", "middle", "x1", "x2")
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

    private def tryParseTarget(raw: String): Option[Target] = {
        val s = raw.trim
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

    def pausedMessage(button: Int): String =
        s"Remapping is paused: ${conflictMessage(button)}"

    // The same for the mapping of a device
    def devicePausedMessage(button: Int): String =
        s"The mapping of a device is paused: ${conflictMessage(button)}"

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

    def getFilePath: Path =
        Paths.get(Properties.USER_DIR, s"${Properties.PROP_NAME}.remap")

    // The settings of a device (DeviceSettings) that are its mapping
    private val KEY_REMAP = "remap"
    private val deviceKeys = KEY_REMAP +: buttonKeys

    // The mapping of a device as it is in its entry: its choice, its targets, and whether a value is not
    // valid. The common one if it is not set, or not valid.
    private def readDevice(e: DeviceSettings.Entry): (Choice, Vector[Target], Boolean) = {
        val choice = DeviceSettings.valueOf(KEY_REMAP, e) match {
            case Some(v) if v.equalsIgnoreCase("own") => Choice.Own
            case Some(v) if v.equalsIgnoreCase("none") => Choice.Off
            case _ => Choice.Common
        }
        if (choice != Choice.Own)
            (choice, noTargets, false)
        else {
            // None: not set, Some(None): not valid
            val read = buttonKeys.map(k => DeviceSettings.valueOf(k, e).map(tryParseTarget))
            (choice, normalizeTargets(read.map(_.flatten.getOrElse(Target.NoChange))), read.contains(Some(None)))
        }
    }

    private def linesOfDevice(c: DeviceChange): Vector[String] = c.choice match {
        case Choice.Common => Vector.empty
        case Choice.Off => Vector(s"$KEY_REMAP=none")
        case Choice.Own =>
            s"$KEY_REMAP=own" +: normalizeTargets(c.targets).zipWithIndex.collect {
                case (t, i) if t != Target.NoChange => s"${buttonKey(i)}=${targetValue(t)}"
            }
    }

    // The mappings in use, and whether each works: replaced whole. suspendedBy: the button the trigger
    // takes while it suspends the common mapping (None: not suspended), kept so that the paused message
    // names the button that suspended it.
    private final case class Maps(common: Config, isCommonActive: Boolean, suspendedBy: Option[Int],
                                  devices: Vector[DeviceMap]) {
        val byId: TreeMap[String, DeviceMap] = DeviceSettings.idMap(devices.map(d => d.id -> d))
        val isAnyActive: Boolean = isCommonActive || devices.exists(_.isActive)
        // Which mappings work: the common one, and those of the devices
        def active: (Boolean, Set[String]) =
            (isCommonActive, devices.filter(_.isActive).map(_.id.toUpperCase(java.util.Locale.ROOT)).toSet)
    }

    // The mappings are changed on the hook thread (applyInternal, setScrollTrigger, devicesChanged; the
    // load at startup, before the mouse hook), and read there by the hooks and on the Swing thread by
    // the dialogs: with no lock (HookThread).
    private object State {
        @volatile var maps = Maps(defaultConfig, false, None, Vector.empty)
        @volatile var consumedButton: Option[Int] = None
    }

    // The button the trigger takes on a device: none on one not used for scrolling
    private def consumedOf(id: String): Option[Int] =
        if (DeviceSettings.isExcluded(id)) None else State.consumedButton

    def validate(targets: Seq[Target]): Option[String] =
        validateWithConsumed(State.consumedButton, targets)

    def validateConfig(config: Config): Option[String] =
        if (!config.enabled) None else validate(config.targets)

    @volatile private var loadError: Option[LoadError] = None

    // Releases the targets held by remapping and ends their presses: called when a mapping is applied,
    // or is turned on or off by a change of the trigger or of the devices. The presses in progress are
    // not continued with the new mapping.
    private def resetHeld(): Unit =
        Windows.resetRemapState()

    private def hasMapping(targets: Seq[Target]): Boolean = targets.exists(_ != Target.NoChange)

    private def deviceMapOf(enabled: Boolean, e: DeviceSettings.Entry): Option[DeviceMap] = {
        val (choice, targets, hasInvalidValue) = readDevice(e)
        if (choice == Choice.Common)
            None
        else {
            // Left and Right are looked for only while remapping is on, as in the file of the common
            // mapping
            val isInvalid = hasInvalidValue || (enabled && validateWithConsumed(None, targets).isDefined)
            val stopped =
                if (isInvalid) Some(Stopped.InvalidFile)
                else consumedOf(e.id).filter(b => enabled && validateWithConsumed(Some(b), targets).isDefined)
                    .map(Stopped.ByTrigger(_))
            Some(DeviceMap(e.id, choice, targets, hasInvalidValue, stopped,
                           enabled && stopped.isEmpty && hasMapping(targets)))
        }
    }

    // The mappings made again from the common one and the entries of the devices: whether another set of
    // them works
    private def setCommon(common: Config): Boolean = {
        val hasCommon = common.enabled && hasMapping(common.targets)
        val conflict = hasCommon && validate(common.targets).isDefined
        val maps = Maps(common,
                        isCommonActive = hasCommon && !conflict,
                        suspendedBy = if (conflict) State.consumedButton else None,
                        devices = DeviceSettings.getEntries.flatMap(deviceMapOf(common.enabled, _)))
        val changed = maps.active != State.maps.active
        State.maps = maps
        changed
    }

    private def normalizeConfig(cfg: Config): Config =
        Config(cfg.enabled, normalizeTargets(cfg.targets))

    private def setConfigInternal(cfg: Config): Unit =
        setCommon(normalizeConfig(cfg))

    // The mappings applied (Apply in the dialog; entries: those of the devices, if changed): the state of
    // remapping is reset, whatever changed. On the hook thread: no button event is handled in between.
    private def applyInternal(cfg: Config, entries: Option[DeviceSettings.Entries]): Unit = HookThread.call {
        entries.foreach(DeviceSettings.apply)
        setConfigInternal(cfg)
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

    // The settings of the devices loaded, or a device used for scrolling or not any more (on the hook
    // thread)
    def devicesChanged(): Unit = recompute()

    def isSuspendedByTriggerConflict: Boolean =
        State.maps.suspendedBy.isDefined

    // The status text while the trigger suspends the common mapping (an English text)
    def getPausedMessage: Option[String] =
        State.maps.suspendedBy.map(pausedMessage)

    // The same for the mappings of the devices, not that of which: None if the trigger suspends none
    def getDevicePausedMessage: Option[String] =
        State.maps.devices.flatMap(_.stopped).collectFirst { case Stopped.ByTrigger(b) => devicePausedMessage(b) }

    // Fast path for the hook thread: no allocation when inactive or not administrator. Any of the
    // mappings.
    def isActive: Boolean =
        State.maps.isAnyActive && Host.isAdmin()

    // Whether the devices are to be told apart for the mappings: some do not use the common one
    def needsDevices: Boolean =
        State.maps.devices.nonEmpty && isActive

    // The target of a button of a device (its ID, None if not known: the common mapping)
    def getTargetOf(id: Option[String], button: Int): Target = {
        if (button < 0 || button >= BUTTON_COUNT || !isActive)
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

    def getLoadError: Option[LoadError] = loadError

    private def setLoaded(cfg: Config, err: Option[LoadError]): Unit = {
        setConfigInternal(cfg)
        loadError = err
    }

    // At startup (before the mouse hook): no file is no mapping. A file that cannot be read, or has
    // an invalid value, turns remapping off (why is shown in the dialog).
    def load(): Unit = {
        val path = getFilePath
        try {
            val p = new Properties.SProperties
            p.load(path)

            val enabled: Either[String, Boolean] = p.getOption(KEY_ENABLED) match {
                case None => Right(false)
                case Some(s) => s.trim.toLowerCase(java.util.Locale.ROOT) match {
                    case "true" => Right(true)
                    case "false" => Right(false)
                    case _ => Left(s"Invalid $KEY_ENABLED value: $s")
                }
            }

            val targets: Either[String, Vector[Target]] =
                (0 until BUTTON_COUNT).foldLeft[Either[String, Vector[Target]]](Right(Vector.empty)) { (acc, i) =>
                    acc.flatMap(ts => p.getOption(buttonKey(i)) match {
                        case None => Right(ts :+ Target.NoChange)
                        case Some(s) => tryParseTarget(s) match {
                            case Some(t) => Right(ts :+ normalizeTarget(i, t))
                            case None => Left(s"Invalid ${buttonKey(i)} value: $s")
                        }
                    })
                }

            (enabled, targets) match {
                case (Left(msg), _) =>
                    logger.warn(s"Remap.load invalid: $msg")
                    setLoaded(defaultConfig, Some(LoadError.InvalidFile(msg)))
                case (_, Left(msg)) =>
                    logger.warn(s"Remap.load invalid: $msg")
                    setLoaded(defaultConfig, Some(LoadError.InvalidFile(msg)))
                case (Right(en), Right(ts)) =>
                    (if (en) validateWithConsumed(None, ts) else None) match {
                        case Some(err) =>
                            logger.warn(s"Remap.load invalid mapping: $err")
                            setLoaded(defaultConfig, Some(LoadError.InvalidFile(err)))
                        case None =>
                            setLoaded(Config(en, ts), None)
                    }
            }
        }
        catch {
            case _: NoSuchFileException | _: NotDirectoryException =>
                setLoaded(defaultConfig, None)
            case e: Exception =>
                logger.warn(s"Remap.load error: $e")
                setLoaded(defaultConfig, Some(LoadError.ReadError(e)))
        }
    }

    // Why changes cannot be applied, each with the ID of its device (None: the common mapping). Those not
    // changed are not looked at (one may be stopped by the trigger: it stays so), but when remapping is
    // turned on: all of them then, except a device whose values in the file are not valid (it stays
    // stopped).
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
            ofCommon ++ own.flatMap { case (id, targets) =>
                validateWithConsumed(consumedOf(id), targets).map(Some(id) -> _)
            }
        }
    }

    private def storeCommon(config: Config): Either[Throwable, Unit] = {
        val p = new Properties.SProperties
        p.setBoolean(KEY_ENABLED, config.enabled)
        for (i <- 0 until BUTTON_COUNT)
            p.setProperty(buttonKey(i), targetValue(config.targets(i)))
        try {
            p.store(getFilePath)
            Right(())
        }
        catch {
            case e: Exception =>
                logger.warn(s"Remap.storeCommon error: $e")
                Left(e)
        }
    }

    // The changes stored, and in use once they are (Apply in the dialog, on the Swing thread): what is in
    // use is always what is in the files. The file of the devices first: the common one first could turn
    // remapping on with the mappings of the devices as they were before. If only it could be written, the
    // changes of the devices are used with the common mapping as it was.
    def apply(config: Config, changes: Seq[DeviceChange]): Either[ApplyError, Unit] = {
        val normalized = normalizeConfig(config)
        validateChanges(normalized, changes).headOption match {
            case Some((_, msg)) => Left(ApplyError.Refused(msg))
            case None =>
                val entries = Option.when(changes.nonEmpty)(
                    changes.foldLeft(DeviceSettings.getEntries)((entries, c) =>
                        DeviceSettings.withSettings(deviceKeys, c.id, linesOfDevice(c), entries)))
                entries.map(DeviceSettings.tryStore) match {
                    case Some(Left(e)) => Left(ApplyError.DevicesNotStored(e))
                    case _ =>
                        val current = State.maps.common
                        // Not written if only the devices have changed
                        if (entries.isDefined && normalized == current) {
                            applyInternal(current, entries)
                            Right(())
                        }
                        else storeCommon(normalized) match {
                            case Right(()) =>
                                applyInternal(normalized, entries)
                                loadError = None
                                Right(())
                            case Left(e) =>
                                if (entries.isDefined) applyInternal(current, entries)
                                Left(ApplyError.CommonNotStored(e, entries.isDefined))
                        }
                }
        }
    }

    private[hooktest] object ForTests {
        def reset(): Unit = {
            State.consumedButton = None
            // As at a start (Harness.reset then releases what an earlier test held: inputLost)
            setConfigInternal(defaultConfig)
            loadError = None
        }

        // As Apply in the dialog, without the file
        def setConfig(config: Config): Unit = {
            val normalized = normalizeConfig(config)
            validateConfig(normalized).foreach(err => throw new IllegalArgumentException(err))
            applyInternal(normalized, None)
            loadError = None
        }

        // Only the common mapping
        def applyAndSave(config: Config): Either[Throwable, Unit] = Remap(config, Nil).left.map {
            case ApplyError.Refused(msg) => new IllegalArgumentException(msg)
            case ApplyError.DevicesNotStored(e) => e
            case ApplyError.CommonNotStored(e, _) => e
        }
    }
}
