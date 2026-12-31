package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.io.IOException
import java.nio.file.{ Path, Paths }

import scala.collection.immutable.{ TreeMap, TreeSet }

// The settings of the devices (mice, trackballs...), common to all the properties: which ones are not
// used for scrolling. Only those that differ from the default are in the file (.W10Wheel.devices, the
// same as W10Wheel.NET's), each by its hardware ID in brackets, then its settings (key=value). A device
// is that of an entry if its first hardware ID is the same text (not parsed), in any case.
//
// What is not known here, or not valid, is written back as it was read (e.g. the settings of a newer
// version): only the lines of a setting that is changed are.
object DeviceSettings {
    private val logger = Logger.getLogger()

    // The lines of a device as they are in the file (trimmed)
    final case class Entry(id: String, lines: Vector[String])

    type Entries = Vector[Entry]

    private val SCROLL = "scroll"

    // The hardware IDs, in any case
    val idOrder: Ordering[String] = Ordering.comparatorToOrdering(using String.CASE_INSENSITIVE_ORDER)

    def sameId(a: String, b: String): Boolean = a.equalsIgnoreCase(b)

    def idSet(ids: Iterable[String]): TreeSet[String] = TreeSet.from(ids)(using idOrder)
    def idMap[V](entries: Iterable[(String, V)]): TreeMap[String, V] = TreeMap.from(entries)(using idOrder)

    // The name and the value of a line (key=value)
    private def settingOf(line: String): Option[(String, String)] = line.split("=", 2) match {
        case Array(k, v) => Some((k.strip, v.strip))
        case _ => None
    }

    private def isLineOf(name: String, line: String): Boolean =
        settingOf(line).exists(_._1 == name)

    // The sections as those of the programs (ProgramSettings.parse): the lines after a device already
    // in, a line in brackets that is not valid, or before the first device, are dropped. A device with
    // nothing set is not kept.
    def parse(lines: Seq[String]): Entries = {
        import scala.collection.mutable
        val entries = mutable.ArrayBuffer.empty[(String, mutable.ArrayBuffer[String])]
        val known = mutable.TreeSet.empty[String](using idOrder)
        var current: Option[mutable.ArrayBuffer[String]] = None
        lines.map(_.strip).foreach { l =>
            if (l.startsWith("[")) {
                val id = if (l.length > 2 && l.endsWith("]")) l.substring(1, l.length - 1).strip else ""
                current =
                    if (id.nonEmpty && known.add(id)) {
                        val ls = mutable.ArrayBuffer.empty[String]
                        entries += ((id, ls))
                        Some(ls)
                    }
                    else
                        None
            }
            else if (l.nonEmpty)
                current.foreach(_ += l)
        }
        entries.collect { case (id, ls) if ls.nonEmpty => Entry(id, ls.toVector) }.toVector
    }

    // An empty line between the devices. A device with nothing set is not written.
    def toLines(entries: Entries): Vector[String] =
        entries.filter(_.lines.nonEmpty).zipWithIndex.flatMap { case (e, i) =>
            (if (i > 0) Vector("") else Vector.empty) ++ Vector(s"[${e.id}]") ++ e.lines
        }

    // The value of a setting of a device: the last one of a name, as in the properties file
    def valueOf(name: String, e: Entry): Option[String] =
        e.lines.flatMap(settingOf).filter(_._1 == name).lastOption.map(_._2)

    // Whether a device is used for scrolling: true if it is not set, or not valid
    def isScroll(e: Entry): Boolean =
        valueOf(SCROLL, e).flatMap(_.toBooleanOption).getOrElse(true)

    // The entries with that of a device changed (one with nothing set if it is not in, added at the
    // end), without those with nothing set
    private def changed(id: String, change: Entry => Entry, entries: Entries): Entries = {
        val res =
            if (entries.exists(e => sameId(e.id, id))) entries.map(e => if (sameId(e.id, id)) change(e) else e)
            else entries :+ change(Entry(id, Vector.empty))
        res.filter(_.lines.nonEmpty)
    }

    // The entries with whether a device is used for scrolling: the default is not written
    def withScroll(id: String, b: Boolean, entries: Entries): Entries =
        changed(id, e =>
            if (isScroll(e) == b) e
            else {
                val others = e.lines.filterNot(isLineOf(SCROLL, _))
                e.copy(lines = if (b) others else s"$SCROLL=false" +: others)
            }, entries)

    // The entries with settings of a device (names) replaced by others (lines; its remapping: Remap)
    def withSettings(names: Seq[String], id: String, lines: Seq[String], entries: Entries): Entries =
        changed(id, e => e.copy(lines = e.lines.filterNot(l => names.exists(isLineOf(_, l))) ++ lines), entries)

    // The entries without a device, whatever is set for it
    def without(id: String, entries: Entries): Entries =
        entries.filterNot(e => sameId(e.id, id))

    def getFilePath: Path =
        Paths.get(Properties.USER_DIR, s"${Properties.PROP_NAME}.devices")

    // The settings in use: replaced whole, on the hook thread (HookThread), which reads them for each
    // event; the Swing thread reads them too. The IDs of the devices not used for scrolling, kept with
    // them.
    @volatile private var current: Entries = Vector.empty
    @volatile private var excluded: TreeSet[String] = idSet(Nil)

    // On the hook thread
    private def setEntries(entries: Entries): Unit = {
        excluded = idSet(entries.filterNot(isScroll).map(_.id))
        current = entries
    }

    def getEntries: Entries = current

    // Whether some device is not used for scrolling, and whether that of an ID is not
    def hasExcluded: Boolean = excluded.nonEmpty
    def isExcluded(id: String): Boolean = excluded.contains(id)

    // Those stored by tryStore
    def apply(entries: Entries): Unit = setEntries(entries)

    def setScroll(id: String, b: Boolean): Unit =
        setEntries(withScroll(id, b, current))

    def remove(id: String): Unit =
        setEntries(without(id, current))

    // The file, on the Swing thread (at startup and at the exit on the main one). Read at startup only,
    // whatever the properties. If it could not be read (e.g. locked), nothing is set, and nothing is
    // stored (it would replace the file).
    @volatile private var stored: Vector[String] = Vector.empty
    @volatile private var loaded = false
    @volatile private var storeError: Option[Throwable] = None
    // How many times the file was written, for the dialog: whether it could be since an error
    @volatile private var writes = 0

    def isLoaded: Boolean = loaded
    def getStoreError: Option[Throwable] = storeError
    def getWrites: Int = writes
    def isUnstored: Boolean = loaded && toLines(current) != stored

    private def write(lines: Vector[String]): Unit = {
        Properties.writeList(getFilePath, Array.empty, lines.toArray)
        stored = lines
        storeError = None
        writes += 1
    }

    // At startup, before the mouse hook
    def load(): Unit = {
        val entries =
            try {
                val res = parse(Properties.readList(getFilePath, Array.empty).toSeq)
                loaded = true
                res
            }
            catch {
                case e: Exception =>
                    logger.warn(s"DeviceSettings.load: $e")
                    loaded = false
                    Vector.empty
            }
        storeError = None
        HookThread.call(setEntries(entries))
        stored = toLines(entries)
    }

    // Only if they have changed since they were read or stored. The file is deleted when nothing is set.
    def store(): Unit = {
        if (isUnstored) {
            try write(toLines(current))
            catch {
                case e: Exception =>
                    logger.warn(s"DeviceSettings.store: $e")
                    storeError = Some(e)
            }
        }
        else if (loaded)
            // As stored (e.g. a change that could not be stored, undone)
            storeError = None
    }

    // Entries written before they are in use (apply), whole: with what could not be stored before. The
    // error if they could not be (nothing has changed then).
    def tryStore(entries: Entries): Either[Throwable, Unit] = {
        try {
            if (!loaded)
                throw new IOException("The devices file has not been read")
            write(toLines(entries))
            Right(())
        }
        catch {
            case e: Exception =>
                logger.warn(s"DeviceSettings.tryStore: $e")
                Left(e)
        }
    }

    private[hooktest] object ForTests {
        // As at a start with a file of these lines
        def setLines(lines: Seq[String]): Unit = {
            setEntries(parse(lines))
            stored = toLines(current)
            loaded = true
            storeError = None
        }

        // The devices not used for scrolling
        def setExcluded(ids: String*): Unit =
            setLines(ids.flatMap(id => Seq(s"[$id]", s"$SCROLL=false")))
    }
}
