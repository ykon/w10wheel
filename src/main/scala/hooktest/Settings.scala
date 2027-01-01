package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.io.{ IOException, StringReader }
import java.nio.charset.StandardCharsets
import java.nio.file.{ Path, Paths }

import scala.collection.mutable
import scala.jdk.CollectionConverters._

import com.google.gson.{ FormattingStyle, GsonBuilder, JsonArray, JsonElement, JsonNull, JsonObject, JsonPrimitive, Strictness }
import com.google.gson.stream.{ JsonReader, JsonToken }

import Context.ProgramList.keyOf

// All the settings in one file (.W10Wheel.json), shared with W10Wheel.NET and W10Wheel.rs: the profiles,
// each with its settings and its three lists of programs, and the button remapping and the settings of the
// devices, common to them. Read whole into a document (JsonObject), in which only what the user changes is
// written: what is not known here (e.g. of a newer version), or not valid, stays as it was read. What is
// not in it has its default value.
//
// The document is used on the Swing thread only (on the main one at startup, before there is another): the
// hooks have the values made of it.
//
// How the values are read must be the same in the three versions: they share the samples of the tests
// (src/test/settings-samples).
object Settings {
    private val logger = Logger.getLogger()

    val VERSION = 1

    // Why the file cannot be read: nothing is stored until it can (it would lose what the file has). path:
    // the file, or that of an older version (OldSettings).
    enum LoadError {
        case NewerVersion
        case NotRead(path: Path, error: Throwable)
    }

    // JSON values

    // None: not there. null is a value (JsonNull, not valid for any setting): it is kept as another one.
    private def get(o: JsonObject, name: String): Option[JsonElement] = Option(o.get(name))

    private def primitive(e: JsonElement): Option[JsonPrimitive] = e match {
        case p: JsonPrimitive => Some(p)
        case _ => None
    }

    private def tryBool(e: JsonElement): Option[Boolean] = primitive(e).filter(_.isBoolean).map(_.getAsBoolean)

    // The numbers from their JSON text: getAsInt reads "1.5" as 1
    private def tryNumber(e: JsonElement): Option[String] = primitive(e).filter(_.isNumber).map(_.getAsString)
    // Neither "1.0" nor "1e2"
    private def tryInt(e: JsonElement): Option[Int] = tryNumber(e).flatMap(_.toIntOption)
    private def tryDouble(e: JsonElement): Option[Double] = tryNumber(e).flatMap(_.toDoubleOption).filter(_.isFinite)

    private def tryText(e: JsonElement): Option[String] = primitive(e).filter(_.isString).map(_.getAsString)

    // A string as it is, another value as in the file: for the names looked up in a list, in which the
    // latter never is
    private def anyText(e: JsonElement): String = tryText(e).getOrElse(e.toString)

    private def asObject(e: JsonElement): Option[JsonObject] = e match {
        case o: JsonObject => Some(o)
        case _ => None
    }

    private def asArray(e: JsonElement): Option[JsonArray] = e match {
        case a: JsonArray => Some(a)
        case _ => None
    }

    // The object of a name, made if it is not there
    private def objectIn(parent: JsonObject, name: String): JsonObject =
        get(parent, name).flatMap(asObject).getOrElse {
            val o = new JsonObject
            parent.add(name, o)
            o
        }

    private def arrayOf(elements: Iterable[JsonElement]): JsonArray = {
        val a = new JsonArray
        elements.foreach(a.add)
        a
    }

    // Not JsonArray.remove(element), which removes the first one of the same contents
    private def removeElements(a: JsonArray, isRemoved: JsonElement => Boolean): Unit = {
        val it = a.iterator
        while (it.hasNext)
            if (isRemoved(it.next())) it.remove()
    }

    // The spaces of W10Wheel.NET (String.isBlank and strip do not have U+00A0)
    private def isSpace(c: Char): Boolean =
        Character.isSpaceChar(c) || (c >= 0x09 && c <= 0x0D) || c == 0x85

    // Empty, or only spaces
    private[hooktest] def isBlank(s: String): Boolean = s.forall(isSpace)

    // Without the spaces at its ends
    private[hooktest] def strip(s: String): String =
        s.dropWhile(isSpace).reverse.dropWhile(isSpace).reverse

    // The settings of a profile

    enum Value {
        case Bool(b: Boolean)
        case Num(n: Int)
        case Text(s: String)
    }

    private[hooktest] def elementOf(value: Value): JsonElement = value match {
        case Value.Bool(b) => new JsonPrimitive(b)
        case Value.Num(n) => new JsonPrimitive(n)
        case Value.Text(s) => new JsonPrimitive(s)
    }

    // What some default values depend on (fixed ones in the tests)
    final case class Machine(language: String, windowsDir: String)

    enum Rule {
        case OnOff
        case Range(low: Int, up: Int)
        // The name of a choice as it is stored, None if it is not one: some have another name, which was
        // stored by older versions
        case Choice(nameOf: String => Option[String])
    }

    final case class Item(name: String, rule: Rule, defaultValue: Machine => Value)

    val items: Vector[Item] = {
        def onOff(name: String, b: Boolean) = Item(name, Rule.OnOff, _ => Value.Bool(b))
        def number(name: String, low: Int, up: Int, n: Int) = Item(name, Rule.Range(low, up), _ => Value.Num(n))
        def choice(name: String, defaultName: String)(nameOf: String => String) = {
            def tryNameOf(text: String): Option[String] =
                try Some(nameOf(text))
                catch { case _: IllegalArgumentException | _: NoSuchElementException | _: MatchError => None }
            Item(name, Rule.Choice(tryNameOf), _ => Value.Text(defaultName))
        }
        def oneOf(names: String*)(s: String): String =
            if (names.contains(s)) s else throw new IllegalArgumentException(s)

        Vector(
            choice(DataID.firstTrigger, "RightDragTrigger")(s => Mouse.getTrigger(s).name),
            choice(DataID.accelMultiplier, DataID.M5)(oneOf(DataID.M5, DataID.M6, DataID.M7, DataID.M8, DataID.M9)),
            choice(DataID.processPriority, DataID.AboveNormal)(s => Windows.getPriority(s).name),
            choice(DataID.targetVKCode, DataID.VK_NONCONVERT)(s => Keyboard.getName(Keyboard.getVKCode(s))),
            choice(DataID.vhAdjusterMethod, DataID.Switching)(oneOf(DataID.Fixed, DataID.Switching)),
            choice(DataID.uiLanguage, "")(oneOf(DataID.English, DataID.Japanese))
                .copy(defaultValue = m => Value.Text(m.language)),
            choice(DataID.notchSoundType, DataID.Ratchet)(s => NotchSound.getKindOfName(s).name),

            onOff(DataID.realWheelMode, false),
            onOff(DataID.cursorChange, true),
            onOff(DataID.horizontalScroll, true),
            onOff(DataID.reverseScroll, false),
            onOff(DataID.reverseHorizontalScroll, false),
            onOff(DataID.quickFirst, false),
            onOff(DataID.quickTurn, false),
            onOff(DataID.accelTable, true),
            onOff(DataID.customAccelTable, false),
            onOff(DataID.draggedLock, false),
            onOff(DataID.swapScroll, false),
            onOff(DataID.sendMiddleClick, false),
            onOff(DataID.keyboardHook, false),
            onOff(DataID.vhAdjusterMode, false),
            onOff(DataID.firstPreferVertical, true),
            onOff(DataID.adminCheck, true),
            onOff(DataID.notchSound, false),
            onOff(DataID.inertialScroll, false),
            onOff(DataID.ignoreDragWithShift, false),
            onOff(DataID.ignoreDragWithCtrl, false),
            onOff(DataID.ignoreDragWithAlt, false),
            onOff(DataID.ignoreDragWithWin, false),
            onOff(DataID.reinstallHooks, true),

            number(DataID.pollTimeout, 50, 500, 200),
            number(DataID.scrollLocktime, 150, 500, 200),
            number(DataID.verticalThreshold, 0, 500, 0),
            number(DataID.horizontalThreshold, 0, 500, 75),
            number(DataID.verticalScrollSpeed, ProgramSettings.SPEED_LOW, ProgramSettings.SPEED_UP, 100),
            number(DataID.horizontalScrollSpeed, ProgramSettings.SPEED_LOW, ProgramSettings.SPEED_UP, 100),
            number(DataID.wheelDelta, 10, 500, 120),
            number(DataID.vWheelMove, 10, 500, 60),
            number(DataID.hWheelMove, 10, 500, 60),
            number(DataID.firstMinThreshold, 1, 10, 5),
            number(DataID.switchingThreshold, 10, 500, 50),
            number(DataID.notchSoundVolume, 1, 100, 50),
            number(DataID.inertialScrollStrength, 1, 10, 5),
            number(DataID.dragThreshold, 0, 500, 3))
    }

    private def readValue(rule: Rule, e: JsonElement): Option[Value] = rule match {
        case Rule.OnOff => tryBool(e).map(Value.Bool(_))
        case Rule.Range(low, up) => tryInt(e).filter(n => n >= low && n <= up).map(Value.Num(_))
        case Rule.Choice(nameOf) => tryText(e).flatMap(nameOf).map(Value.Text(_))
    }

    private val SETTINGS = "settings"
    private val PROFILES = "profiles"

    private def settingsOf(profile: Option[JsonObject]): Option[JsonObject] =
        profile.flatMap(get(_, SETTINGS)).flatMap(asObject)

    // The value used, of an item: the default one if it is not set, or not valid
    def valueOf(machine: Machine, profile: Option[JsonObject], item: Item): Value =
        settingsOf(profile).flatMap(get(_, item.name)).flatMap(readValue(item.rule, _))
            .getOrElse(item.defaultValue(machine))

    enum CustomTableError {
        case OneMissing, NotNumbers, LengthsDiffer, ThresholdsInvalid, MultipliersInvalid
    }

    // Not an item: its two arrays are read together
    enum CustomTable {
        case NotWritten
        case Invalid(error: CustomTableError)
        case Table(thresholds: Vector[Int], multipliers: Vector[Double])
    }

    // Why a custom table cannot be used: the thresholds are looked up in ascending order
    // (Windows.getNearestIndex), and a multiplier that is not a number (NaN, Infinity) would make the delta
    // invalid
    def checkCustomTable(thresholds: Seq[Int], multipliers: Seq[Double]): Option[CustomTableError] = {
        val isAscending = thresholds.zip(thresholds.drop(1)).forall { case (a, b) => a < b }
        if (thresholds.length != multipliers.length) Some(CustomTableError.LengthsDiffer)
        else if (!thresholds.forall(_ >= 0) || !isAscending) Some(CustomTableError.ThresholdsInvalid)
        else if (!multipliers.forall(d => d.isFinite && d >= 0)) Some(CustomTableError.MultipliersInvalid)
        else None
    }

    private def customElements(profile: Option[JsonObject]): (Option[JsonElement], Option[JsonElement]) = {
        val settings = settingsOf(profile)
        (settings.flatMap(get(_, DataID.customAccelThreshold)), settings.flatMap(get(_, DataID.customAccelMultiplier)))
    }

    def getCustomTable(profile: Option[JsonObject]): CustomTable = {
        // None: not an array, or one of its values is not a number (of the type)
        def numbers[A](tryNumber: JsonElement => Option[A], e: JsonElement): Option[Vector[A]] =
            asArray(e).flatMap { a =>
                val ns = a.asScala.map(tryNumber).toVector
                Option.when(ns.forall(_.isDefined))(ns.flatten)
            }
        customElements(profile) match {
            case (Some(ts), Some(ms)) =>
                (numbers(tryInt, ts), numbers(tryDouble, ms)) match {
                    case (Some(t), Some(m)) if t.isEmpty && m.isEmpty => CustomTable.NotWritten
                    case (Some(t), Some(m)) =>
                        checkCustomTable(t, m).map(CustomTable.Invalid(_)).getOrElse(CustomTable.Table(t, m))
                    case _ => CustomTable.Invalid(CustomTableError.NotNumbers)
                }
            case (None, None) => CustomTable.NotWritten
            case _ => CustomTable.Invalid(CustomTableError.OneMissing)
        }
    }

    // What the dialog that edits the table starts from if it is not valid: the numbers and the texts as they
    // are written, another value empty
    def getCustomTexts(profile: Option[JsonObject]): (Vector[String], Vector[String]) = {
        def texts(e: Option[JsonElement]): Vector[String] =
            e.flatMap(asArray).map(_.asScala.map(n =>
                primitive(n).filterNot(_.isBoolean).map(_.getAsString).getOrElse("")).toVector).getOrElse(Vector.empty)
        val (ts, ms) = customElements(profile)
        (texts(ts), texts(ms))
    }

    // The profiles

    val DEFAULT_PROFILE = "Default"

    // The longest name that a command can send (--sendLoadProp), in UTF-16 code units
    val NAME_MAX = 255

    // The characters that a file name cannot have
    private def isBadChar(c: Char): Boolean = c < 0x20 || "\"<>|:*?\\/".indexOf(c) >= 0
    private[hooktest] def hasBadChar(name: String): Boolean = name.exists(isBadChar)

    private[hooktest] def isDefaultName(name: String): Boolean = name.equalsIgnoreCase(DEFAULT_PROFILE)

    // Whether a name is that of a profile: another one in the file (e.g. not possible as an argument) is kept
    // as what is not known here
    def isProfileName(name: String): Boolean =
        name == DEFAULT_PROFILE ||
            !(isBlank(name) || name.startsWith("--") || isDefaultName(name) || name.length > NAME_MAX || hasBadChar(name))

    private def profilesIn(root: JsonObject): Vector[(String, JsonElement)] =
        get(root, PROFILES).flatMap(asObject)
            .map(_.entrySet.asScala.map(p => p.getKey -> p.getValue).filter(p => isProfileName(p._1)).toVector)
            .getOrElse(Vector.empty)

    // The names in their order: without case, those only differing in case by their characters
    private[hooktest] def sortNames(names: Seq[String]): Vector[String] = names.sortBy(n => (keyOf(n), n)).toVector

    // Default first (always: with its default values if it is not in the file), then the others in the order
    // of their names
    def profileNames(root: JsonObject): Vector[String] =
        DEFAULT_PROFILE +: sortNames(profilesIn(root).map(_._1).filter(_ != DEFAULT_PROFILE))

    // The name of a profile as it is in names, whatever the case of the one given: the same one first
    def findProfileIn(names: Seq[String], name: String): Option[String] =
        if (isDefaultName(name)) Some(DEFAULT_PROFILE)
        else {
            val key = keyOf(name)
            names.find(_ == name).orElse(names.find(keyOf(_) == key))
        }

    def findProfile(root: JsonObject, name: String): Option[String] = findProfileIn(profileNames(root), name)

    // None: a profile with nothing set (Default not in the file)
    def getProfile(root: JsonObject, name: String): Option[JsonObject] =
        get(root, PROFILES).flatMap(asObject).flatMap(get(_, name)).flatMap(asObject)

    private def profileToChange(root: JsonObject, name: String): JsonObject =
        objectIn(objectIn(root, PROFILES), name)

    private def settingsToChange(root: JsonObject, profile: String): JsonObject =
        objectIn(profileToChange(root, profile), SETTINGS)

    def setValue(root: JsonObject, profile: String, name: String, value: Value): Unit =
        settingsToChange(root, profile).add(name, elementOf(value))

    private[hooktest] def setCustomThresholds(root: JsonObject, profile: String, thresholds: Seq[Int]): Unit =
        settingsToChange(root, profile).add(DataID.customAccelThreshold, arrayOf(thresholds.map(n => new JsonPrimitive(n))))

    private[hooktest] def setCustomMultipliers(root: JsonObject, profile: String, multipliers: Seq[Double]): Unit =
        settingsToChange(root, profile).add(DataID.customAccelMultiplier, arrayOf(multipliers.map(d => new JsonPrimitive(d))))

    def setCustomTable(root: JsonObject, profile: String, thresholds: Seq[Int], multipliers: Seq[Double]): Unit = {
        setCustomThresholds(root, profile, thresholds)
        setCustomMultipliers(root, profile, multipliers)
    }

    // A copy of another one, with what is not known here
    def addProfile(root: JsonObject, source: String, name: String): Unit = {
        val copy = getProfile(root, source).map(_.deepCopy()).getOrElse {
            val p = new JsonObject
            p.add(SETTINGS, new JsonObject)
            p
        }
        objectIn(root, PROFILES).add(name, copy)
    }

    def removeProfile(root: JsonObject, name: String): Unit =
        get(root, PROFILES).flatMap(asObject).foreach(_.remove(name))

    // The lists of programs of a profile

    val PROGRAMS = "programs"
    val EXCLUSIONS = "exclusions"
    val HSCROLL = "hscroll"

    private val LISTS = List(PROGRAMS, EXCLUSIONS, HSCROLL)
    private val PROGRAM = "program"

    private def defaultEntries(machine: Machine, list: String): Vector[String] =
        if (list == HSCROLL) Vector(Paths.get(machine.windowsDir, "explorer.exe").toString) else Vector.empty

    // The entry (Apps) of an element of a list, None if it is not one: ignored, but kept
    private def entryOf(list: String, element: JsonElement): Option[String] =
        (if (list == PROGRAMS) asObject(element).flatMap(get(_, PROGRAM)) else Some(element))
            .flatMap(tryText).map(Apps.normalizeEntry).filter(_.nonEmpty)

    private def listOf(profile: Option[JsonObject], list: String): Option[JsonArray] =
        profile.flatMap(get(_, list)).flatMap(asArray)

    // The entries of a list, in its order: the first element of each
    def getEntries(machine: Machine, profile: Option[JsonObject], list: String): Vector[String] =
        listOf(profile, list) match {
            case Some(a) => a.asScala.flatMap(entryOf(list, _)).toVector.distinctBy(keyOf)
            case None => defaultEntries(machine, list)
        }

    private def newElement(list: String, entry: String): JsonElement = {
        val text = new JsonPrimitive(entry)
        if (list == PROGRAMS) {
            val o = new JsonObject
            o.add(PROGRAM, text)
            o
        }
        else
            text
    }

    // A list with these entries: the elements of the others removed (with those ignored as they are already
    // in), and those not in it added at its end. It is not written if it has only its default entries.
    def setEntries(machine: Machine, root: JsonObject, profile: String, list: String, entries: Seq[String]): Unit = {
        val current = getEntries(machine, getProfile(root, profile), list)
        val wanted = Context.ProgramList.distinct(entries)
        val wantedKeys = wanted.map(keyOf).toSet
        if (wantedKeys != current.map(keyOf).toSet) {
            val p = profileToChange(root, profile)
            // The default entries where they are in these, which may not be the first (OldSettings)
            val a = listOf(Some(p), list).getOrElse {
                val a = new JsonArray
                p.add(list, a)
                a
            }
            removeElements(a, element => entryOf(list, element).exists(e => !wantedKeys.contains(keyOf(e))))
            val kept = a.asScala.flatMap(entryOf(list, _)).map(keyOf).toSet
            wanted.filterNot(e => kept.contains(keyOf(e))).foreach(e => a.add(newElement(list, e)))
            val isDefault = getEntries(machine, Some(p), list).map(keyOf) == defaultEntries(machine, list).map(keyOf)
            if (isDefault && a.asScala.forall(entryOf(list, _).isDefined))
                p.remove(list)
        }
    }

    private def readOverrides(o: JsonObject): ProgramSettings.Overrides = {
        def onOff(name: String) = get(o, name).flatMap(tryBool)
        def speed(name: String) =
            get(o, name).flatMap(tryInt).filter(n => n >= ProgramSettings.SPEED_LOW && n <= ProgramSettings.SPEED_UP)
        ProgramSettings.Overrides(horizontalScroll = onOff(DataID.horizontalScroll),
                                  verticalScrollSpeed = speed(DataID.verticalScrollSpeed),
                                  horizontalScrollSpeed = speed(DataID.horizontalScrollSpeed),
                                  inertialScroll = onOff(DataID.inertialScroll),
                                  realWheelMode = onOff(DataID.realWheelMode))
    }

    // The elements of each program (keyOf): the first one, and those after it. Of all of them at once: the
    // list may be long, and is looked through at each store.
    private def elementsByKey(profile: Option[JsonObject]): Map[String, Vector[JsonObject]] =
        listOf(profile, PROGRAMS).toVector.flatMap(_.asScala)
            .flatMap(element => for (e <- entryOf(PROGRAMS, element); o <- asObject(element)) yield keyOf(e) -> o)
            .groupMap(_._1)(_._2)

    // The programs of the list, each with its settings
    def getPrograms(machine: Machine, profile: Option[JsonObject]): ProgramSettings.Programs = {
        val elements = elementsByKey(profile)
        getEntries(machine, profile, PROGRAMS).map(e => e -> readOverrides(elements(keyOf(e)).head))
    }

    // Only those that change are written: whether any does
    private def setOverrides(element: JsonObject, overrides: ProgramSettings.Overrides): Boolean = {
        val current = readOverrides(element)
        def set[A](name: String, toValue: A => Value, before: Option[A], after: Option[A]): Unit =
            if (before != after)
                after match {
                    case Some(v) => element.add(name, elementOf(toValue(v)))
                    case None => element.remove(name)
                }
        set(DataID.horizontalScroll, Value.Bool(_), current.horizontalScroll, overrides.horizontalScroll)
        set(DataID.verticalScrollSpeed, Value.Num(_), current.verticalScrollSpeed, overrides.verticalScrollSpeed)
        set(DataID.horizontalScrollSpeed, Value.Num(_), current.horizontalScrollSpeed, overrides.horizontalScrollSpeed)
        set(DataID.inertialScroll, Value.Bool(_), current.inertialScroll, overrides.inertialScroll)
        set(DataID.realWheelMode, Value.Bool(_), current.realWheelMode, overrides.realWheelMode)
        overrides != current
    }

    // The list of the programs, and the settings of each. The elements of a program changed after its first
    // one are removed: they would be used once the first one is not there any more.
    def setPrograms(machine: Machine, root: JsonObject, profile: String, programs: ProgramSettings.Programs): Unit = {
        setEntries(machine, root, profile, PROGRAMS, programs.map(_._1))
        val elements = elementsByKey(getProfile(root, profile))
        val removed = programs.flatMap { case (entry, overrides) =>
            elements.get(keyOf(entry)).filter(os => setOverrides(os.head, overrides)).toVector.flatMap(_.tail)
        }
        if (removed.nonEmpty)
            listOf(getProfile(root, profile), PROGRAMS).foreach(removeElements(_, e => removed.exists(_ eq e)))
    }

    // The settings and the lists of a profile back to their default values: the language and the numbers of
    // the custom table are kept, and what is not known here in the settings
    def resetProfile(root: JsonObject, name: String): Unit = {
        val profile = getProfile(root, name)
        settingsOf(profile).foreach(settings =>
            items.map(_.name).filter(_ != DataID.uiLanguage).foreach(settings.remove))
        profile.foreach(p => LISTS.foreach(p.remove))
    }

    // The common mapping of the buttons (Remap), and the settings of the devices

    val BUTTONS = Vector("left", "right", "middle", "x1", "x2")

    private val REMAP = "remap"
    private val ENABLED = "enabled"
    private val DEVICES = "devices"
    private val ID = "id"
    private val SCROLL = "scroll"

    // The keys of the mapping of a device
    val DEVICE_REMAP_KEYS: Vector[String] = REMAP +: BUTTONS

    // Whether the common mapping is on (its text if the value is not valid), and the text of the target of a
    // button (None: not set)
    def getRemapEnabled(root: JsonObject): Either[String, Boolean] =
        get(root, REMAP).flatMap(asObject).flatMap(get(_, ENABLED)) match {
            case None => Right(false)
            case Some(e) => tryBool(e).toRight(anyText(e))
        }

    def getRemapText(root: JsonObject, button: String): Option[String] =
        get(root, REMAP).flatMap(asObject).flatMap(get(_, button)).map(anyText)

    def setRemapEnabled(root: JsonObject, b: Boolean): Unit =
        objectIn(root, REMAP).addProperty(ENABLED, b)

    def setRemapText(root: JsonObject, button: String, target: String): Unit =
        objectIn(root, REMAP).addProperty(button, target)

    private def sameId(a: String, b: String): Boolean = a.equalsIgnoreCase(b)

    private def idOf(element: JsonElement): Option[String] =
        asObject(element).flatMap(get(_, ID)).flatMap(tryText).filterNot(isBlank)

    // A device with a setting known here: another one is ignored
    private def isUsedDevice(element: JsonElement): Boolean =
        idOf(element).isDefined && asObject(element).exists(o => (SCROLL +: DEVICE_REMAP_KEYS).exists(o.has))

    private def devicesIn(root: JsonObject): Option[JsonArray] = get(root, DEVICES).flatMap(asArray)

    // The devices with some settings, each by its hardware ID, in their order: the first element of each
    def getDevices(root: JsonObject): Vector[(String, JsonObject)] = {
        val known = mutable.TreeSet.empty[String](using Ordering.comparatorToOrdering(using String.CASE_INSENSITIVE_ORDER))
        devicesIn(root).toVector.flatMap(_.asScala).filter(isUsedDevice)
            .flatMap(e => for (id <- idOf(e); o <- asObject(e)) yield id -> o)
            .filter(d => known.add(d._1))
    }

    // Whether W10Wheel is used with a device (its triggers and its mapping work): true if it is not set, or
    // not valid
    def isScroll(device: JsonObject): Boolean = get(device, SCROLL).flatMap(tryBool).getOrElse(true)

    def getDeviceText(device: JsonObject, key: String): Option[String] = get(device, key).map(anyText)

    // Settings of a device (keys) replaced by others (values). Written in its element: the first one used,
    // else the first of those ignored (a newer version, which knows what they have, would use it, not one
    // added after it), else a new one. The others used are removed: the next one would be used instead of
    // the first once it is not there any more. An element with nothing left but its ID is removed.
    private def setDevice(root: JsonObject, id: String, keys: Seq[String], values: Seq[(String, Value)]): Unit = {
        val elements = devicesIn(root).toVector.flatMap(_.asScala).flatMap(asObject)
            .filter(o => idOf(o).exists(sameId(_, id)))
        val (used, ignored) = elements.partition(isUsedDevice)
        if (used.nonEmpty || values.nonEmpty) {
            val a = devicesIn(root).getOrElse {
                val a = new JsonArray
                root.add(DEVICES, a)
                a
            }
            val device = (used ++ ignored).headOption.getOrElse {
                val o = new JsonObject
                o.addProperty(ID, id)
                a.add(o)
                o
            }
            keys.filterNot(key => values.exists(_._1 == key)).foreach(device.remove)
            values.foreach { case (key, value) => device.add(key, elementOf(value)) }
            val removed = used.drop(1) ++ Option.when(device.size == 1)(device)
            removeElements(a, e => removed.exists(_ eq e))
            if (a.isEmpty) root.remove(DEVICES)
        }
    }

    // The default is not written
    def setScroll(root: JsonObject, id: String, b: Boolean): Unit = {
        val current = getDevices(root).find(d => sameId(d._1, id)).forall(d => isScroll(d._2))
        if (current != b)
            setDevice(root, id, Seq(SCROLL), if (b) Nil else Seq(SCROLL -> Value.Bool(false)))
    }

    def setDeviceRemap(root: JsonObject, id: String, values: Seq[(String, String)]): Unit =
        setDevice(root, id, DEVICE_REMAP_KEYS, values.map { case (key, text) => key -> Value.Text(text) })

    // Whatever is set for it here: its elements ignored stay
    def removeDevice(root: JsonObject, id: String): Unit =
        devicesIn(root).foreach { a =>
            removeElements(a, e => isUsedDevice(e) && idOf(e).exists(sameId(_, id)))
            if (a.isEmpty) root.remove(DEVICES)
        }

    // The document

    private val VERSION_KEY = "version"

    def newDocument(): JsonObject = {
        val root = new JsonObject
        root.addProperty(VERSION_KEY, VERSION)
        root
    }

    // null is written, and the texts as they are, not as \uXXXX (e.g. "&" and "'": it is not put in HTML)
    private val gson = new GsonBuilder().serializeNulls().disableHtmlEscaping()
        .setFormattingStyle(FormattingStyle.PRETTY.withNewline("\r\n")).create()

    def toText(root: JsonObject): String = gson.toJson(root)

    private def notValid(what: String): Nothing = throw new IOException(s"Not valid: $what")

    // The parts must be objects or arrays: the whole file is not read otherwise. A profile without a name of
    // one is not looked at.
    private def checkParts(root: JsonObject): Unit = {
        def check(o: JsonObject, name: String, isPart: JsonElement => Boolean): Unit =
            if (get(o, name).exists(e => !isPart(e))) notValid(name)
        check(root, REMAP, _.isJsonObject)
        check(root, DEVICES, _.isJsonArray)
        check(root, PROFILES, _.isJsonObject)
        profilesIn(root).foreach { case (name, e) =>
            val p = asObject(e).getOrElse(notValid(name))
            check(p, SETTINGS, _.isJsonObject)
            LISTS.foreach(check(p, _, _.isJsonArray))
        }
    }

    // Not JsonParser, which reads what is not JSON too (e.g. comments)
    private def parseStrict(text: String): JsonElement = {
        val reader = new JsonReader(new StringReader(text))
        reader.setStrictness(Strictness.STRICT)
        val e = gson.getAdapter(classOf[JsonElement]).read(reader)
        if (reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("Something after the JSON object")
        e
    }

    // The document of a text: path is for its error
    def parse(path: Path, text: String): Either[LoadError, JsonObject] =
        try {
            val root = asObject(parseStrict(text)).getOrElse(throw new IOException("Not a JSON object"))
            get(root, VERSION_KEY).flatMap(tryNumber).flatMap(_.toLongOption) match {
                case Some(n) if n > VERSION => Left(LoadError.NewerVersion)
                case Some(n) if n == VERSION =>
                    checkParts(root)
                    Right(root)
                case _ => notValid(VERSION_KEY)
            }
        }
        catch {
            // e.g. IOException (also for what is not JSON), RuntimeException of Gson
            case e: Exception => Left(LoadError.NotRead(path, e))
        }

    // The file

    // The folder of the settings: the user's profile (the tests use a folder of their own)
    @volatile var USER_DIR: String = System.getProperty("user.home")

    def getPath: Path = Paths.get(USER_DIR, s".${Context.PROGRAM_NAME}.json")

    // Changed on the thread of the document only; the state is read by the others too (e.g. the hook thread)
    @volatile private var document = newDocument()
    // Read, and not failed to be since: only then it is stored
    @volatile private var loaded = false
    // Read once: the document is what the file had then (else it has the default values only)
    @volatile private var everLoaded = false
    @volatile private var loadError: Option[LoadError] = None
    @volatile private var storeError: Option[Throwable] = None
    // How many times the file was written, for the dialogs: whether it could be since an error
    @volatile private var writes = 0
    // The text of the document as it was read or stored, not that of the file (another version writes the
    // same values in another way). None: not stored yet (made of the files of an older version).
    @volatile private var stored: Option[String] = Some(toText(document))

    def getDocument: JsonObject = document
    def getLoadError: Option[LoadError] = loadError
    def getStoreError: Option[Throwable] = storeError
    def getWrites: Int = writes
    def isEverLoaded: Boolean = everLoaded
    // Also the changes made while the file cannot be read
    def isUnstored: Boolean = !stored.contains(toText(document))

    private def readWith(readBytes: Path => Option[Array[Byte]]): Either[LoadError, Option[JsonObject]] = {
        val path = getPath
        try readBytes(path) match {
            case None => Right(None)
            case Some(bytes) => parse(path, AtomicFile.decode(bytes)).map(Some(_))
        }
        catch {
            case e: Exception => Left(LoadError.NotRead(path, e))
        }
    }

    // The settings of the files of an older version, None if there are none (OldSettings.migrate)
    type Migrate = () => Either[LoadError, Option[JsonObject]]

    // The document as load would read it, but nothing is written, renamed or kept: before the lock of the
    // second instance (e.g. the language of its error)
    def peek(migrate: Migrate): Either[LoadError, JsonObject] =
        readWith(AtomicFile.read).flatMap {
            case Some(root) => Right(root)
            case None => migrate().map(_.getOrElse(newDocument()))
        }

    private def write(text: String): Unit = {
        AtomicFile.write(getPath, text.getBytes(StandardCharsets.UTF_8))
        writes += 1
    }

    // Writes the document if it has changed since it was read or stored. If it cannot be written: with the
    // next change.
    def store(): Unit =
        if (loaded) {
            val text = toText(document)
            if (!stored.contains(text))
                try {
                    write(text)
                    stored = Some(text)
                    storeError = None
                }
                catch {
                    case e: Exception =>
                        logger.warn(s"Settings.store: $e")
                        storeError = Some(e)
                }
            else
                // As stored (e.g. a change that could not be stored, undone)
                storeError = None
        }

    // A change that is made only if it can be stored, with what could not be before. The document is another
    // one then.
    def tryStore(change: JsonObject => Unit): Either[Throwable, Unit] =
        try {
            if (!loaded) throw new IOException("The settings file has not been read")
            val changed = document.deepCopy()
            change(changed)
            val text = toText(changed)
            if (!stored.contains(text)) write(text)
            document = changed
            stored = Some(text)
            storeError = None
            Right(())
        }
        catch {
            case e: Exception =>
                logger.warn(s"Settings.tryStore: $e")
                Left(e)
        }

    // At startup (after the lock) and at a Reload. If it cannot be read: the document stays (that of the
    // default values at startup), not stored until it can. None of the files: nothing is written before the
    // first change.
    def load(migrate: Migrate): Either[LoadError, Unit] = {
        def set(root: JsonObject, text: Option[String]): Unit = {
            document = root
            stored = text
            loaded = true
            everLoaded = true
            loadError = None
            storeError = None
        }
        val read = readWith { path =>
            // Before the files of an older version are looked for: the backup has the last settings
            AtomicFile.recover(path)
            AtomicFile.read(path)
        }
        val result = read.flatMap {
            case Some(root) =>
                AtomicFile.deleteBackup(getPath)
                Right(set(root, Some(toText(root))))
            case None =>
                migrate().map {
                    case Some(root) =>
                        set(root, None)
                        store()
                    case None =>
                        val root = newDocument()
                        set(root, Some(toText(root)))
                }
        }
        result.left.foreach { e =>
            logger.warn(s"Settings.load: $e")
            loaded = false
            loadError = Some(e)
        }
        result
    }

    private[hooktest] object ForTests {
        // As before the first load
        def reset(): Unit = {
            document = newDocument()
            loaded = false
            everLoaded = false
            loadError = None
            storeError = None
            stored = Some(toText(document))
        }
    }
}
