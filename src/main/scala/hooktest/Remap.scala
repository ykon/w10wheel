package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.nio.file.{ NoSuchFileException, NotDirectoryException, Path, Paths }

// The mouse buttons replaced with other buttons (as X-Mouse Button Control assigns them), as in
// W10Wheel.NET (Remap.fs). The buttons: 0 left, 1 right, 2 middle, 3 X1, 4 X2. The mapping is
// saved in a file of its own (.W10Wheel.remap in Properties.USER_DIR, shared with W10Wheel.NET and
// by all the properties), read at startup and written by Apply in the remap dialog. It works only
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

    def defaultConfig: Config =
        Config(false, Vector.fill(BUTTON_COUNT)(Target.NoChange))

    def consumedButtonOfTrigger(trigger: Trigger): Option[Int] = trigger match {
        case MiddleTrigger() => Some(2)
        case X1Trigger() => Some(3)
        case X2Trigger() => Some(4)
        case _ => None
    }

    // The buttons a scroll trigger can take (consumedButtonOfTrigger)
    val triggerButtons: Vector[Int] = Vector(2, 3, 4)

    // The button the scroll trigger takes is named: each button has its own text in LocaleData
    def conflictMessage(button: Int): String =
        s"${buttonLabel(button)} conflicts with the trigger"

    def pausedMessage(button: Int): String =
        s"Remapping is paused: ${conflictMessage(button)}"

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

    // The state of the mapping is changed on the hook thread (applyInternal, setScrollTrigger; the
    // load at startup, before the mouse hook), and read there by the hooks and on the Swing thread by
    // the dialogs: with no lock (HookThread).
    private object State {
        @volatile var currentConfig: Config = defaultConfig
        @volatile var hasActiveMapping = false
        @volatile var consumedButton = -1
        // The button the trigger takes while it suspends the mapping (-1: not suspended), kept with
        // the state so that the paused message names the button that suspended it
        @volatile var suspendedByButton = -1
    }

    private def currentConsumed: Option[Int] = {
        val b = State.consumedButton
        if (b >= 0) Some(b) else None
    }

    def validate(targets: Seq[Target]): Option[String] =
        validateWithConsumed(currentConsumed, targets)

    def validateConfig(config: Config): Option[String] =
        if (!config.enabled) None else validate(config.targets)

    @volatile private var loadError: Option[LoadError] = None
    @volatile private var storeError: Option[Throwable] = None

    // Releases the targets held by remapping and ends their presses: called when the mapping is
    // applied, or is turned on or off by a trigger change. The presses in progress are not continued
    // with the new mapping.
    private def resetHeld(): Unit =
        Windows.resetRemapState()

    // Whether the mapping is active (hasActiveMapping) changed
    private def recomputeActive(): Boolean = {
        val cfg = State.currentConfig
        val hasMapping = cfg.enabled && cfg.targets.exists(_ != Target.NoChange)
        val conflict = hasMapping && validateWithConsumed(currentConsumed, cfg.targets).isDefined
        State.suspendedByButton = if (conflict) State.consumedButton else -1
        val active = hasMapping && !conflict
        val changed = active != State.hasActiveMapping
        State.hasActiveMapping = active
        changed
    }

    private def setConfigInternal(cfg: Config): Unit = {
        State.currentConfig = Config(cfg.enabled, normalizeTargets(cfg.targets))
        recomputeActive()
    }

    // The mapping applied (Apply in the dialog): the state of remapping is reset, whatever changed.
    // On the hook thread: no button event is handled in between.
    private def applyInternal(cfg: Config): Unit = onHookThread(() => {
        setConfigInternal(cfg)
        resetHeld()
    })

    // HookThread.call; the tests (no message loop) run it on their thread, as the hook thread
    @volatile private var onHookThread: (() => Unit) => Unit = f => HookThread.call(f())

    // A trigger that conflicts with the mapping turns it off (or a change back on): reset as for
    // Apply. On the hook thread (Context.setTrigger).
    def setScrollTrigger(trigger: Trigger): Unit = {
        State.consumedButton = consumedButtonOfTrigger(trigger).getOrElse(-1)
        if (recomputeActive()) resetHeld()
    }

    def isSuspendedByTriggerConflict: Boolean =
        State.suspendedByButton >= 0

    // The status text while the trigger suspends the mapping (an English text)
    def getPausedMessage: Option[String] = {
        val b = State.suspendedByButton
        if (b >= 0) Some(pausedMessage(b)) else None
    }

    // Fast path for the hook thread: no allocation when inactive or not administrator
    def isActive: Boolean =
        State.hasActiveMapping && Host.isAdmin()

    def getTarget(button: Int): Target = {
        if (!isActive)
            Target.NoChange
        else {
            val cfg = State.currentConfig
            if (cfg.enabled && button >= 0 && button < cfg.targets.length) cfg.targets(button)
            else Target.NoChange
        }
    }

    def getConfig: Config =
        State.currentConfig

    def getLoadError: Option[LoadError] = loadError

    def getStoreError: Option[Throwable] = storeError

    private def setLoaded(cfg: Config, err: Option[LoadError]): Unit = {
        setConfigInternal(cfg)
        loadError = err
        storeError = None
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

    // Apply in the dialog (on the Swing thread): saved, then applied. Not applied if it cannot be
    // saved (the file would have another mapping at the next start).
    def applyAndSave(config: Config): Either[Throwable, Unit] = {
        val normalized = Config(config.enabled, normalizeTargets(config.targets))
        validateConfig(normalized) match {
            case Some(err) => Left(new IllegalArgumentException(err))
            case None =>
                val p = new Properties.SProperties
                p.setBoolean(KEY_ENABLED, normalized.enabled)
                for (i <- 0 until BUTTON_COUNT)
                    p.setProperty(buttonKey(i), targetValue(normalized.targets(i)))
                try {
                    p.store(getFilePath)
                    applyInternal(normalized)
                    loadError = None
                    storeError = None
                    Right(())
                }
                catch {
                    case e: Exception =>
                        logger.warn(s"Remap.applyAndSave error: $e")
                        storeError = Some(e)
                        Left(e)
                }
        }
    }

    private[hooktest] object ForTests {
        // Apply (applyAndSave) on the test's thread: no hook thread runs the tasks
        def applyOnCallingThread(): Unit = onHookThread = f => f()

        def reset(): Unit = {
            State.consumedButton = -1
            // As at a start (Harness.reset then releases what an earlier test held: inputLost)
            setConfigInternal(defaultConfig)
            loadError = None
            storeError = None
        }

        // As Apply in the dialog (applyAndSave), without the file, on the test's thread (as the hook
        // thread)
        def setConfig(config: Config): Unit = {
            val normalized = Config(config.enabled, normalizeTargets(config.targets))
            validateConfig(normalized).foreach(err => throw new IllegalArgumentException(err))
            setConfigInternal(normalized)
            resetHeld()
            loadError = None
            storeError = None
        }
    }
}
