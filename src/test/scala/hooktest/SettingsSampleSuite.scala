package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The settings document (Settings, OldSettings) with the samples shared with the .NET and Rust versions
// (src/test/settings-samples: see its README.md)

import java.nio.file.{ Files, Path, Paths }

import scala.jdk.CollectionConverters._

import com.google.gson.{ JsonArray, JsonElement, JsonNull, JsonObject, JsonParser, JsonPrimitive }

import SettingsFiles.filesIn

object SettingsSamples {
    // The working directory of the tests is that of the project
    private val DIR = Paths.get("src", "test", "settings-samples").toAbsolutePath

    def fileOf(kind: String, sample: String, name: String): Path = DIR.resolve(kind).resolve(sample).resolve(name)

    def samplesOf(kind: String): List[String] = filesIn(DIR.resolve(kind).toString)

    // The files of an older version copied to a folder: their names
    def copyOld(sample: String, dir: Path): List[String] = {
        val old = fileOf("migrate", sample, "old")
        val names = filesIn(old.toString)
        names.foreach(name => Files.copy(old.resolve(name), dir.resolve(name)))
        names
    }
}

class SettingsSampleSuite extends munit.FunSuite {
    import SettingsSamples._

    private val MACHINE = Settings.Machine("en", """C:\Windows""")

    private def jsonOf(path: Path): JsonElement = JsonParser.parseString(Files.readString(path))

    // The first difference of two JSON values, by their contents: a number by its text, but those of the
    // multipliers by their value
    private def difference(path: String, expected: JsonElement, actual: JsonElement): Option[String] = {
        def differ = Some(s"$path: expected $expected, got $actual")
        def isNumber(e: JsonElement) = e.isJsonPrimitive && e.getAsJsonPrimitive.isNumber
        (expected, actual) match {
            case (e: JsonObject, a: JsonObject) =>
                if (e.keySet != a.keySet) differ
                else e.keySet.asScala.view.flatMap(k => difference(s"$path/$k", e.get(k), a.get(k))).headOption
            case (e: JsonArray, a: JsonArray) =>
                if (e.size != a.size) differ
                else e.asScala.zip(a.asScala).zipWithIndex.view
                    .flatMap { case ((x, y), i) => difference(s"$path/$i", x, y) }.headOption
            case (e, a) if isNumber(e) && isNumber(a) =>
                val isSame =
                    if (path.contains("ultiplier")) e.getAsDouble == a.getAsDouble else e.getAsString == a.getAsString
                if (isSame) None else differ
            case (e, a) => if (e == a) None else differ
        }
    }

    private def assertSame(expected: JsonElement, actual: JsonElement, path: String = ""): Unit =
        difference(path, expected, actual).foreach(fail(_))

    private def parse(text: String): JsonObject =
        Settings.parse(Paths.get("sample"), text).fold(e => fail(s"not read: $e"), identity)

    private def readSample(kind: String, sample: String): String =
        AtomicFile.decode(Files.readAllBytes(fileOf(kind, sample, ".W10Wheel.json")))

    private def get(o: JsonObject, name: String): Option[JsonElement] = Option(o.get(name))

    private def str(s: String): JsonElement = new JsonPrimitive(s)
    private def bool(b: Boolean): JsonElement = new JsonPrimitive(b)
    private def num(n: Number): JsonElement = new JsonPrimitive(n)
    private def array(elements: Iterable[JsonElement]): JsonArray = {
        val a = new JsonArray
        elements.foreach(a.add)
        a
    }
    private def strs(ss: Iterable[String]): JsonArray = array(ss.map(str))
    private def obj(items: (String, JsonElement)*): JsonObject = {
        val o = new JsonObject
        items.foreach { case (k, v) => o.add(k, v) }
        o
    }

    for (sample <- samplesOf("migrate")) test(s"the files of an older version are migrated as in the sample $sample") {
        SettingsFileSuite.inFolder { dir =>
            val old = copyOld(sample, dir)
            assert(old.nonEmpty)
            val expected = fileOf("migrate", sample, ".W10Wheel.json")
            OldSettings.migrate(MACHINE) match {
                case Left(e) => fail(s"$e")
                case Right(None) => assert(!Files.exists(expected))
                case Right(Some(root)) =>
                    assert(Files.exists(expected))
                    assertSame(jsonOf(expected), parse(Settings.toText(root)))
            }
            // The old ones are only read
            for (name <- old)
                assertEquals(Files.mismatch(fileOf("migrate", sample, "old").resolve(name), dir.resolve(name)), -1L, name)
            assertEquals(filesIn(dir.toString), old)
        }
    }

    private def programNode(entry: String, o: ProgramSettings.Overrides): JsonElement =
        obj(("program" -> str(entry)) +:
            Seq(o.horizontalScroll.map(b => DataID.horizontalScroll -> bool(b)),
                o.verticalScrollSpeed.map(n => DataID.verticalScrollSpeed -> num(n)),
                o.horizontalScrollSpeed.map(n => DataID.horizontalScrollSpeed -> num(n)),
                o.inertialScroll.map(b => DataID.inertialScroll -> bool(b)),
                o.realWheelMode.map(b => DataID.realWheelMode -> bool(b))).flatten*)

    private def checkProfile(expected: JsonObject, profile: Option[JsonObject]): Unit = {
        import Settings.{ CustomTable, CustomTableError }
        // The names of the sample are all known
        val settings = expected.getAsJsonObject("settings")
        assertEquals(settings.keySet.asScala.toSet -- Settings.items.map(_.name), Set.empty[String])
        for (item <- Settings.items) {
            val value = get(settings, item.name).getOrElse(Settings.elementOf(item.defaultValue(MACHINE)))
            assertSame(value, Settings.elementOf(Settings.valueOf(MACHINE, profile, item)), item.name)
        }
        def listed(name: String, defaults: JsonElement) = get(expected, name).getOrElse(defaults)
        assertSame(listed("programs", new JsonArray), array(Settings.getPrograms(MACHINE, profile).map(programNode)))
        assertSame(listed("exclusions", new JsonArray), strs(Settings.getEntries(MACHINE, profile, Settings.EXCLUSIONS)))
        assertSame(listed("hscroll", strs(Seq("""C:\Windows\explorer.exe"""))),
                   strs(Settings.getEntries(MACHINE, profile, Settings.HSCROLL)))
        val table = Settings.getCustomTable(profile) match {
            case CustomTable.NotWritten => JsonNull.INSTANCE
            case CustomTable.Table(t, m) =>
                obj("thresholds" -> array(t.map(num(_))), "multipliers" -> array(m.map(num(_))))
            case CustomTable.Invalid(e) =>
                val error = e match {
                    case CustomTableError.OneMissing => "oneMissing"
                    case CustomTableError.NotNumbers => "notNumbers"
                    case CustomTableError.LengthsDiffer => "lengthsDiffer"
                    case CustomTableError.ThresholdsInvalid => "thresholdsInvalid"
                    case CustomTableError.MultipliersInvalid => "multipliersInvalid"
                }
                val (t, m) = Settings.getCustomTexts(profile)
                obj("error" -> str(error), "texts" -> array(Seq(strs(t), strs(m))))
        }
        assertSame(listed("customTable", JsonNull.INSTANCE), table, "customTable")
    }

    private def targetNodes(targets: Vector[Remap.Target]): Vector[(String, JsonElement)] =
        targets.zipWithIndex.collect {
            case (t, i) if t != Remap.Target.NoChange => Remap.buttonKey(i) -> str(Remap.targetValue(t))
        }

    for (sample <- samplesOf("read")) test(s"the values used are those of the sample $sample") {
        val expected = jsonOf(fileOf("read", sample, "expected.json")).getAsJsonObject
        val path = Paths.get("sample")
        val result =
            try Settings.parse(path, readSample("read", sample))
            catch { case e: Exception => Left(Settings.LoadError.NotRead(path, e)) }
        (get(expected, "error").map(_.getAsString), result) match {
            case (Some(error), Left(Settings.LoadError.NewerVersion)) => assertEquals(error, "newerVersion")
            case (Some(error), Left(Settings.LoadError.NotRead(_, _))) => assertEquals(error, "notRead")
            case (Some(error), Right(_)) => fail(s"read, not $error")
            case (None, Left(e)) => fail(s"$e")
            case (None, Right(root)) => checkRead(expected, root)
        }
    }

    private def checkRead(expected: JsonObject, root: JsonObject): Unit = {
        import Remap.{ Choice, Stopped }
        val before = Settings.toText(root)
        val profiles = expected.getAsJsonObject("profiles")
        val names = Settings.profileNames(root)
        assertEquals(names.toSet, profiles.keySet.asScala.toSet)
        for (name <- names) checkProfile(profiles.getAsJsonObject(name), Settings.getProfile(root, name))
        get(expected, "names").foreach(assertSame(_, strs(names)))
        for (find <- get(expected, "find"); e <- find.getAsJsonObject.entrySet.asScala)
            assertEquals(Settings.findProfile(root, e.getKey),
                         Option.when(!e.getValue.isJsonNull)(e.getValue.getAsString), e.getKey)

        val common = Remap.readCommonIn(root)
        val remap = common match {
            case Left(_) => str("invalid")
            case Right(c) => obj(("enabled" -> bool(c.enabled)) +: targetNodes(c.targets)*)
        }
        def defaultRemap = jsonOf(fileOf("read", "defaults", "expected.json")).getAsJsonObject.get("remap")
        assertSame(get(expected, "remap").getOrElse(defaultRemap), remap)
        val isOn = common.exists(_.enabled)
        val devices = DeviceSettings.read(root).map { device =>
            val (choice, targets) = Remap.deviceMapOf(isOn, device) match {
                case None => ("common", Vector.empty)
                case Some(Remap.DeviceMap(stopped = Some(Stopped.InvalidFile | Stopped.NoButton(_)))) => ("invalid", Vector.empty)
                case Some(d) if d.choice == Choice.Off => ("none", Vector.empty)
                case Some(d) => ("own", targetNodes(d.targets))
            }
            obj(Vector("id" -> str(device.id), "scroll" -> bool(device.isScroll), "remap" -> str(choice)) ++ targets*)
        }
        assertSame(get(expected, "devices").getOrElse(new JsonArray), array(devices))
        // Nothing is written in it by reading
        assertEquals(Settings.toText(root), before)
    }

    private def targetOf(text: String): Remap.Target = text match {
        case "NoChange" => Remap.Target.NoChange
        case "Disabled" => Remap.Target.Disabled
        case s =>
            val button = Seq("Left", "Right", "Middle", "X1", "X2").indexOf(s)
            assert(button >= 0, s)
            Remap.Target.Button(button)
    }

    private def make(root: JsonObject, c: JsonObject): Unit = {
        def text(name: String): String = c.get(name).getAsString
        def profile: Option[JsonObject] = Settings.getProfile(root, text("profile"))
        def entries: Vector[String] = Settings.getEntries(MACHINE, profile, text("list"))
        def setEntries(es: Seq[String]): Unit = Settings.setEntries(MACHINE, root, text("profile"), text("list"), es)
        def targets: Vector[Remap.Target] =
            Settings.BUTTONS.map(b => if (c.has(b)) targetOf(text(b)) else Remap.Target.NoChange).toVector
        text("change") match {
            case "setting" =>
                val v = c.getAsJsonPrimitive("value")
                val value =
                    if (v.isString) Settings.Value.Text(v.getAsString)
                    else if (v.isNumber) Settings.Value.Num(v.getAsInt)
                    else Settings.Value.Bool(v.getAsBoolean)
                Settings.setValue(root, text("profile"), text("name"), value)
            case "customTable" =>
                Settings.setCustomTable(root, text("profile"),
                                        c.getAsJsonArray("thresholds").asScala.map(_.getAsInt).toVector,
                                        c.getAsJsonArray("multipliers").asScala.map(_.getAsDouble).toVector)
            case "reset" => Settings.resetProfile(root, text("profile"))
            case "addProfile" => Settings.addProfile(root, text("from"), text("profile"))
            case "removeProfile" => Settings.removeProfile(root, text("profile"))
            case "addProgram" => setEntries(entries :+ text("program"))
            case "removeProgram" =>
                import Context.ProgramList.keyOf
                setEntries(entries.filter(e => keyOf(e) != keyOf(text("program"))))
            case "programSetting" =>
                assertEquals(text("name"), DataID.verticalScrollSpeed)
                val speed = get(c, "value").filterNot(_.isJsonNull).map(_.getAsInt)
                val programs = ProgramSettings.update(text("program"), _.copy(verticalScrollSpeed = speed),
                                                      Settings.getPrograms(MACHINE, profile))
                Settings.setPrograms(MACHINE, root, text("profile"), programs)
            case "scroll" => Settings.setScroll(root, text("device"), c.get("value").getAsBoolean)
            case "removeDevice" => Settings.removeDevice(root, text("device"))
            case "remap" => Remap.writeCommonIn(root, Remap.Config(c.get("enabled").getAsBoolean, targets))
            case "deviceRemap" =>
                val choice = text("remap") match {
                    case "common" => Remap.Choice.Common
                    case "own" => Remap.Choice.Own
                    case "none" => Remap.Choice.Off
                }
                Remap.writeDeviceIn(root, Remap.DeviceChange(text("device"), choice, targets))
        }
    }

    for (sample <- samplesOf("store")) test(s"only what is changed is written, as in the sample $sample") {
        val root = parse(readSample("store", sample))
        jsonOf(fileOf("store", sample, "changes.json")).getAsJsonArray.forEach(c => make(root, c.getAsJsonObject))
        assertSame(jsonOf(fileOf("store", sample, "expected.json")), parse(Settings.toText(root)))
    }
}
