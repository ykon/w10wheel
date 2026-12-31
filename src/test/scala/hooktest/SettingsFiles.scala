package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.nio.file.{ Files, Path, Paths }

import scala.jdk.CollectionConverters._
import scala.util.Try

import com.google.gson.{ JsonArray, JsonElement, JsonObject, JsonParser, JsonPrimitive }
import com.sun.jna.platform.win32.{ Kernel32, WinBase, WinNT }

// The settings file (Settings) in the tests, in the folder of the tests: after Harness.reset, which sets it.
// The settings and the mappings are given and read as lines, "key=value".
object SettingsFiles {
    val DEFAULT = Settings.DEFAULT_PROFILE
    private def machine: Settings.Machine = Context.ForTests.machine

    def settingsPath: Path = Settings.getPath

    def setReadOnly(path: Path, b: Boolean): Unit = Files.setAttribute(path, "dos:readonly", b)
    def setSettingsReadOnly(b: Boolean): Unit = setReadOnly(settingsPath, b)

    // The names of the files of a folder, in order
    def filesIn(dir: String): List[String] =
        Option(Paths.get(dir).toFile.list).getOrElse(Array.empty[String]).sorted.toList

    // Those of the tests: not before Harness.reset, the folder is the user's until then
    def deleteFiles(): Unit = {
        require(Settings.USER_DIR != System.getProperty("user.home"), "the folder of the user")
        Option(Paths.get(Settings.USER_DIR).toFile.listFiles).foreach(_.foreach { f =>
            f.setWritable(true)
            f.delete()
        })
    }

    // The file opened by another program, which shares nothing: it can be neither read nor written
    def locked[T](path: Path, share: Int = 0)(f: => T): T = {
        val close = open(path, share)
        try f finally close()
    }

    // What is returned closes it
    def open(path: Path, share: Int): () => Unit = {
        val k32 = Kernel32.INSTANCE
        val h = k32.CreateFile(path.toString, WinNT.GENERIC_READ, share, null, WinNT.OPEN_EXISTING,
                               WinNT.FILE_ATTRIBUTE_NORMAL, null)
        if (h == WinBase.INVALID_HANDLE_VALUE) throw new IllegalStateException(s"not opened: $path")
        () => k32.CloseHandle(h)
    }

    // As a start with this argument
    def loadProfile(name: String): Unit = {
        Context.readSettings(Some(name))
        Context.applySettings()
    }

    // The folder emptied: the default values
    def loadEmpty(): Unit = {
        deleteFiles()
        loadProfile(DEFAULT)
    }

    private def readDocument(): Option[JsonObject] =
        Option.when(Files.exists(settingsPath))(JsonParser.parseString(Files.readString(settingsPath)).getAsJsonObject)

    // The file changed outside W10Wheel, made if it is not there
    def editSettings(change: JsonObject => Unit): Unit = {
        val root = readDocument().getOrElse(Settings.newDocument())
        change(root)
        Files.writeString(settingsPath, Settings.toText(root))
    }

    // true, false, a number or an array as in JSON, else a text
    private def setLine(o: JsonObject, line: String): Unit = {
        val (key, text) = (line.takeWhile(_ != '='), line.dropWhile(_ != '=').drop(1))
        val value: JsonElement =
            if (text.isEmpty) new JsonPrimitive("")
            else Try(JsonParser.parseString(text)).getOrElse(new JsonPrimitive(text))
        o.add(key, value)
    }
    private def linesOf(o: JsonObject): List[String] =
        o.entrySet.asScala.toList.map(e => s"${e.getKey}=${e.getValue.toString.stripPrefix("\"").stripSuffix("\"")}")

    // A profile with only these settings. The other profiles stay.
    def writeProfile(name: String, lines: String*): Unit = editSettings { root =>
        Settings.removeProfile(root, name)
        Settings.addProfile(root, name, name)
        val settings = Settings.getProfile(root, name).get.getAsJsonObject("settings")
        lines.foreach(setLine(settings, _))
    }
    def writeList(name: String, list: String, entries: String*): Unit =
        editSettings(Settings.setEntries(machine, _, name, list, entries))
    def writePrograms(name: String, programs: (String, ProgramSettings.Overrides)*): Unit =
        editSettings(Settings.setPrograms(machine, _, name, programs.toVector))

    private def profileIn(name: String): Option[JsonObject] = readDocument().flatMap(Settings.getProfile(_, name))

    // The names of the profiles in the file
    def storedProfiles: List[String] =
        readDocument().flatMap(root => Option(root.getAsJsonObject("profiles"))).toList.flatMap(_.keySet.asScala).sorted
    // The settings of a profile in the file, in their order
    def storedSettings(name: String): List[String] =
        profileIn(name).flatMap(p => Option(p.getAsJsonObject("settings"))).toList.flatMap(linesOf)
    // Whether a list of a profile is in the file, and its entries
    def isListStored(name: String, list: String): Boolean = profileIn(name).exists(_.has(list))
    def storedList(name: String, list: String): List[String] = Settings.getEntries(machine, profileIn(name), list).toList
    def storedPrograms(name: String): ProgramSettings.Programs = Settings.getPrograms(machine, profileIn(name))

    // The mappings and the devices: the lines of a device after its ID (section)

    def section(id: String): String = s"[$id]"

    private def setDevicesIn(root: JsonObject, lines: Seq[String]): Unit = {
        val devices = new JsonArray
        for (line <- lines) {
            if (line.startsWith("[")) {
                val o = new JsonObject
                o.addProperty("id", line.stripPrefix("[").stripSuffix("]"))
                devices.add(o)
            }
            else
                setLine(devices.get(devices.size - 1).getAsJsonObject, line)
        }
        root.add("devices", devices)
    }

    // In the file
    def writeRemap(lines: String*): Unit = editSettings { root =>
        val remap = new JsonObject
        lines.foreach(setLine(remap, _))
        root.add("remap", remap)
    }
    def writeDevices(lines: String*): Unit = editSettings(setDevicesIn(_, lines))
    def storedRemap: List[String] =
        readDocument().flatMap(root => Option(root.getAsJsonObject("remap"))).toList.flatMap(linesOf)
    def storedDevices: List[String] =
        readDocument().flatMap(root => Option(root.getAsJsonArray("devices"))).toList.flatMap(_.asScala)
            .flatMap { e =>
                val device = e.getAsJsonObject
                linesOf(device).zip(device.keySet.asScala).map { case (line, key) =>
                    if (key == "id") section(device.get(key).getAsString) else line
                }
            }

    // In use and in the document, not in the file
    def setDevices(lines: String*): Unit = {
        setDevicesIn(Settings.getDocument, lines)
        HookThread.call {
            DeviceSettings(DeviceSettings.read(Settings.getDocument))
            Remap.devicesChanged()
        }
    }
    // The devices not used for scrolling
    def setExcluded(ids: String*): Unit = setDevices(ids.flatMap(id => Seq(section(id), "scroll=false"))*)
}
