package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.nio.file.{ Files, NoSuchFileException, NotDirectoryException, Path, Paths }

import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.Using

import com.google.gson.JsonObject

import Settings.{ LoadError, Machine, Rule, Value }

// The settings files of the versions before .W10Wheel.json, made a document of (Settings) if it is not
// there: a .properties file and three lists of programs for each profile, and the button remapping. They
// are only read: an older version can still use them.
//
// The settings must work as before: only what is in the files is written in the document, and what is not
// valid there is as not set.
object OldSettings {
    // The files: .W10Wheel.<ext> (Default, and the remapping), .W10Wheel.<name>.<ext>

    private val PREFIX = s".${Context.PROGRAM_NAME}"

    private def pathOf(ext: String, name: String): Path =
        Paths.get(Settings.USER_DIR, PREFIX + (if (name == Settings.DEFAULT_PROFILE) "" else s".$name") + s".$ext")

    def propertiesPath(name: String): Path = pathOf("properties", name)
    def programsPath(name: String): Path = pathOf("programs", name)
    def exclusionsPath(name: String): Path = pathOf("exclusions", name)
    def hscrollPath(name: String): Path = pathOf("hscroll", name)
    def remapPath: Path = pathOf("remap", Settings.DEFAULT_PROFILE)

    private val nameReg = s"^${java.util.regex.Pattern.quote(PREFIX)}\\.(.+)\\.properties$$".r

    // Those of the files but Default, in the order of their names without case. Not those that cannot be the
    // name of a profile (e.g. only spaces), nor Default, whatever its case: a file of this name was never one
    // of a profile.
    def profileNames(): Vector[String] = {
        val names = Using.resource(Files.newDirectoryStream(Paths.get(Settings.USER_DIR)))(
            _.asScala.map(p => (p, p.getFileName.toString)).collect {
                case (p, nameReg(name)) if !Files.isDirectory(p) => name
            }.toVector)
        Settings.sortNames(names.filter(name => name != Settings.DEFAULT_PROFILE && Settings.isProfileName(name)))
    }

    // The lines of a file, in the encoding its BOM tells: a byte not valid (e.g. a comment in another
    // encoding) is replaced
    private def readLines(path: Path): Vector[String] = {
        val bytes = Files.readAllBytes(path)
        val (skip, charset) = AtomicFile.encodingOf(bytes)
        new String(bytes, skip, bytes.length - skip, charset).lines.iterator.asScala.toVector
    }

    // key=value: the value can have spaces and "=", the key cannot. The last one of a key; "#" starts a
    // comment. The spaces are those of W10Wheel.NET (Settings.strip, (?U)).
    private val lineReg = """(?U)^([^\s=]+)\s*=\s*(\S.*)$""".r

    def parseProperties(lines: Seq[String]): Map[String, String] =
        lines.map(l => Settings.strip(l.takeWhile(_ != '#'))).collect { case lineReg(k, v) => k -> v }.toMap

    // Each program in brackets (the first and the last of its line: a path can have some), then its settings
    // (key=value). Not lines of the properties: a path can have "#". A setting not valid (e.g. out of its
    // range) is as not set. The settings after a program already in, a line in brackets that is not valid, or
    // before the first program, are dropped: never given to another program.
    def parsePrograms(lines: Seq[String]): ProgramSettings.Programs = {
        import Context.ProgramList.keyOf
        val programs = mutable.LinkedHashMap.empty[String, (String, mutable.Map[String, String])]
        var current: Option[mutable.Map[String, String]] = None
        lines.map(Settings.strip).foreach { l =>
            if (l.startsWith("[")) {
                val entry = if (l.length > 2 && l.endsWith("]")) Apps.normalizeEntry(l.substring(1, l.length - 1)) else ""
                val key = keyOf(entry)
                current =
                    if (entry.isEmpty || programs.contains(key)) None
                    else {
                        val values = mutable.Map.empty[String, String]
                        programs(key) = (entry, values)
                        Some(values)
                    }
            }
            else
                l.split("=", 2) match {
                    // The last one of a name
                    case Array(k, v) => current.foreach(_(Settings.strip(k)) = Settings.strip(v))
                    case _ => ()
                }
        }
        programs.values.map { case (entry, values) =>
            def boolOf(name: String) = values.get(name).flatMap(_.toBooleanOption)
            def speedOf(name: String) = values.get(name).flatMap(_.toIntOption)
                .filter(n => n >= ProgramSettings.SPEED_LOW && n <= ProgramSettings.SPEED_UP)
            entry -> ProgramSettings.Overrides(horizontalScroll = boolOf(DataID.horizontalScroll),
                                               verticalScrollSpeed = speedOf(DataID.verticalScrollSpeed),
                                               horizontalScrollSpeed = speedOf(DataID.horizontalScrollSpeed),
                                               inertialScroll = boolOf(DataID.inertialScroll),
                                               realWheelMode = boolOf(DataID.realWheelMode))
        }.toVector
    }

    private final class NotReadable(val path: Path, val error: Exception) extends Exception(error)

    // None: not found. The other errors stop the migration: what is in a file that cannot be read would be
    // lost without a word.
    private def reading[A](path: Path)(f: => A): Option[A] =
        try Some(f)
        catch {
            case _: NoSuchFileException | _: NotDirectoryException => None
            case e: Exception => throw new NotReadable(path, e)
        }

    private def readProperties(path: Path): Option[Map[String, String]] =
        reading(path)(parseProperties(readLines(path)))

    private def tryValue(rule: Rule, text: String): Option[Value] = rule match {
        case Rule.OnOff => text.toBooleanOption.map(Value.Bool(_))
        case Rule.Range(low, up) => text.toIntOption.filter(n => n >= low && n <= up).map(Value.Num(_))
        // As it is written: Settings reads the same names, and ignores the others
        case Rule.Choice(_) => Some(Value.Text(text))
    }

    // The two lines of the custom table, as they are read even if they are not a valid table (the settings
    // dialog tells why). None if one has something that is not a number: it cannot be written.
    private def customTable(p: Map[String, String]): Option[(Option[Vector[Int]], Option[Vector[Double]])] = {
        def read[A](key: String, number: String => A): Option[Vector[A]] =
            p.get(key).map(_.split(",").map(Settings.strip).filter(_.nonEmpty).toVector.map(number(_)))
        try {
            val thresholds = read(DataID.customAccelThreshold, _.toInt)
            val multipliers = read(DataID.customAccelMultiplier, _.toDouble)
            Option.when(multipliers.forall(_.forall(_.isFinite)))((thresholds, multipliers))
        }
        catch {
            case _: NumberFormatException => None
        }
    }

    private def migrateProperties(root: JsonObject, name: String, p: Map[String, String]): Unit = {
        def valueOf(item: Settings.Item) = p.get(item.name).flatMap(tryValue(item.rule, _))
        for (item <- Settings.items) {
            val value = valueOf(item).orElse(
                // reverseScroll was of both directions before there was one for the horizontal scroll
                if (item.name == DataID.reverseHorizontalScroll)
                    Settings.items.find(_.name == DataID.reverseScroll).flatMap(valueOf)
                else None)
            value.foreach(Settings.setValue(root, name, item.name, _))
        }
        customTable(p).foreach { case (thresholds, multipliers) =>
            thresholds.foreach(Settings.setCustomThresholds(root, name, _))
            multipliers.foreach(Settings.setCustomMultipliers(root, name, _))
        }
    }

    // Whether there was a file of the profile: by reading them, as Files.exists does not find a file that
    // cannot be accessed either (the others would be migrated without it)
    private def migrateProfile(machine: Machine, root: JsonObject, name: String): Boolean = {
        val properties = readProperties(propertiesPath(name))
        val lists = Seq(Settings.PROGRAMS -> programsPath(name), Settings.EXCLUSIONS -> exclusionsPath(name),
                        Settings.HSCROLL -> hscrollPath(name))
            .flatMap { case (list, path) => reading(path)(readLines(path)).map(list -> _) }
        val isFound = properties.isDefined || lists.nonEmpty
        if (isFound) {
            // An empty one: there is none of its name to copy yet
            Settings.addProfile(root, name, name)
            properties.foreach(migrateProperties(root, name, _))
            lists.foreach { case (list, lines) =>
                if (list == Settings.PROGRAMS) Settings.setPrograms(machine, root, name, parsePrograms(lines))
                else Settings.setEntries(machine, root, name, list, lines)
            }
        }
        isFound
    }

    // Not if a value is not valid: remapping was off then too
    private def migrateRemap(root: JsonObject): Boolean = {
        val properties = readProperties(remapPath)
        for (p <- properties) {
            val enabled = p.get("enabled").map(_.toBooleanOption)
            def write(root: JsonObject): Unit = {
                enabled.flatten.foreach(Settings.setRemapEnabled(root, _))
                Settings.BUTTONS.foreach(button => p.get(button).foreach(Settings.setRemapText(root, button, _)))
            }
            val tried = Settings.newDocument()
            write(tried)
            if (!enabled.contains(None) && Remap.readCommonIn(tried).isRight) write(root)
        }
        properties.isDefined
    }

    // The document made of the files, None if there are none. An error if one of them cannot be read: all of
    // them are tried again at the next load. The settings of the devices are not among them: they were never
    // in a file of a released version.
    def migrate(machine: Machine): Either[LoadError, Option[JsonObject]] =
        try {
            val root = Settings.newDocument()
            val hasRemap = migrateRemap(root)
            // All of them, whatever is found first
            val found = (Settings.DEFAULT_PROFILE +: profileNames()).filter(migrateProfile(machine, root, _))
            Right(Option.when(hasRemap || found.nonEmpty)(root))
        }
        catch {
            case e: NotReadable => Left(LoadError.NotRead(e.path, e.error))
            case e: Exception => Left(LoadError.NotRead(Paths.get(Settings.USER_DIR), e))
        }
}
