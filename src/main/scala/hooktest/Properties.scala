package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.io._
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file._

import scala.jdk.CollectionConverters._
import scala.util.Using

import com.sun.jna.{ Memory, Native, WString }
import com.sun.jna.platform.win32.{ Kernel32, Kernel32Util, WinBase, WinError, WinNT }
import com.sun.jna.platform.win32.WinDef.DWORD
import com.sun.jna.ptr.IntByReference

import win32ex.Kernel32Ex
import win32ex.Kernel32Ex.win32Path

object Properties {
    private val logger = Logger.getLogger()

    // The properties files, read and written as W10Wheel.NET does (they are shared with it): a line
    // "key=value" (the value can have spaces, e.g. "1, 2, 3" as in the custom table, and "="; the key
    // cannot be empty nor have "=" or spaces), a comment from "#" to the end of the line (also after
    // a value), other lines ignored (the encoding: TextFile). Not java.util.Properties, which read
    // "value # comment" as the value, ":" and spaces as separators, and "\" as an escape.
    final class SProperties {
        // Sorted (by ordinal): a new file is written in the order of the keys, as W10Wheel.NET does
        private val map = new java.util.TreeMap[String, String]()

        def clear(): Unit = synchronized {
            map.clear()
        }

        // The keys and the values of p instead of these
        def copyFrom(p: SProperties): Unit = {
            val entries = p.synchronized { new java.util.TreeMap[String, String](p.map) }
            synchronized {
                map.clear()
                map.putAll(entries)
            }
        }

        def keys: List[String] = synchronized {
            map.keySet.asScala.toList
        }

        def containsKey(key: String): Boolean = synchronized {
            map.containsKey(key)
        }

        def getOption(key: String): Option[String] = synchronized {
            Option(map.get(key))
        }

        // A missing file throws NoSuchFileException, and only it: a file locked by another process
        // or not readable throws another IOException. The keys already set are kept (clear first
        // to read only the file).
        def load(path: Path): Unit =
            loadLines(TextFile.read(path))

        // The keys of lines, as load reads them from a file (e.g. the lines of a file just written)
        def loadLines(lines: Seq[String]): Unit = synchronized {
            lines.foreach(l => parseLine(l).foreach { case (k, v) => map.put(k, v) })
        }

        // A new file with all the keys (e.g. Default written the first time)
        def store(path: Path): Unit =
            TextFile.write(path, storedLines)

        // The lines of a file of these properties alone (all the keys, in order)
        private[Properties] def storedLines: List[String] = synchronized {
            map.asScala.map { case (k, v) => s"$k=$v" }.toList
        }

        // Writes the values of keys to the file (path) as it is now (see updatedLines)
        def update(path: Path, keys: Seq[String]): Unit =
            TextFile.write(path, updatedLines(TextFile.read(path), keys))

        // The lines of a file (lines) with the values of keys: the lines of these keys get their
        // values (a comment after a value is kept), the other lines stay as they are (the other keys,
        // the comments, the empty lines, their order), and the keys not in it are added at the end
        private[Properties] def updatedLines(lines: List[String], keys: Seq[String]): List[String] = {
            val toWrite = keys.toSet
            val written = scala.collection.mutable.Set.empty[String]
            val values = synchronized { keys.map(k => k -> getString(k)).toMap }

            val updated = lines.map(l =>
                parseLine(l) match {
                    case Some((k, _)) if toWrite.contains(k) =>
                        written += k
                        val comment = l.indexOf('#') match {
                            case -1 => ""
                            case n => " " + l.substring(n)
                        }
                        s"$k=${values(k)}$comment"
                    case _ => l
                })
            val added = keys.filterNot(written.contains).distinct.map(k => s"$k=${values(k)}")
            updated ++ added
        }

        def getProperty(key: String): String = synchronized {
            Option(map.get(key)).getOrElse(throw new NoSuchElementException(key))
        }

        def setProperty(key: String, value: String): Unit = synchronized {
            map.put(key, value)
        }

        def getString(key: String): String =
            getProperty(key)

        def getInt(key: String): Int =
            getString(key).toInt

        def getDouble(key: String): Double =
            getString(key).toDouble

        // "true" or "false" in any case (W10Wheel.NET writes "True")
        def getBoolean(key: String): Boolean =
            getString(key).toBoolean

        def getArray(key: String): Array[String] =
            getString(key).split(",").map(_.strip).filter(!_.isEmpty)

        def getIntArray(key: String): Array[Int] =
            getArray(key).map(_.toInt)

        def getDoubleArray(key: String): Array[Double] =
            getArray(key).map(_.toDouble)

        def setInt(key: String, n: Int): Unit =
            setProperty(key, n.toString)

        def setBoolean(key: String, b: Boolean): Unit =
            setProperty(key, b.toString)

        private def entries = synchronized { new java.util.TreeMap[String, String](map) }

        override def equals(o: Any): Boolean = o match {
            case p: SProperties => (p eq this) || entries == p.entries
            case _ => false
        }

        override def hashCode: Int = entries.hashCode
    }

    // key=value, after the comment is removed and the line trimmed
    private val propLineReg = """^[^\s=]+\s*=\s*\S.*$""".r

    // The key and the value of a line (at the first "=": the value can have "="), None if it is not a
    // property (a comment, an empty line or anything else)
    private def parseLine(line: String): Option[(String, String)] = {
        val l = (line.indexOf('#') match {
            case -1 => line
            case n => line.substring(0, n)
        }).strip
        if (propLineReg.matches(l)) {
            val i = l.indexOf('=')
            Some((l.substring(0, i).strip, l.substring(i + 1).strip))
        }
        else
            None
    }

    // The characters (UTF-16) a file name can have
    private val FILE_NAME_MAX = 255

    // The name of the file written before it replaces the file of name: name and suffix, name cut if
    // it would be too long (the names of properties have no limit of their own), not within a
    // surrogate pair
    private[hooktest] def tempName(name: String, suffix: String): String = {
        val max = FILE_NAME_MAX - suffix.length
        val end =
            if (name.length <= max) name.length
            else if (Character.isSurrogatePair(name.charAt(max - 1), name.charAt(max))) max - 1
            else max
        name.substring(0, end) + suffix
    }

    // The lines of a text file (the properties, the lists of programs), read and written as
    // W10Wheel.NET does (File.ReadAllLines, File.WriteAllLines): read in the encoding its BOM tells,
    // with any line break, always written in UTF-8 without a BOM, with CRLF, whatever it was before
    private object TextFile {
        private val NEWLINE = "\r\n"

        // The encodings a BOM tells: the longer BOMs first (that of UTF-32LE starts with that of
        // UTF-16LE)
        private val BOMS = List(
            Array(0xEF, 0xBB, 0xBF) -> StandardCharsets.UTF_8,
            Array(0xFF, 0xFE, 0x00, 0x00) -> java.nio.charset.Charset.forName("UTF-32LE"),
            Array(0x00, 0x00, 0xFE, 0xFF) -> java.nio.charset.Charset.forName("UTF-32BE"),
            Array(0xFF, 0xFE) -> StandardCharsets.UTF_16LE,
            Array(0xFE, 0xFF) -> StandardCharsets.UTF_16BE)

        // UTF-8 without a BOM: an invalid byte (e.g. a comment in another encoding) is replaced,
        // not an error
        def read(path: Path): List[String] = {
            val bytes = Files.readAllBytes(path)
            val (skip, charset) = BOMS
                .collectFirst { case (b, cs) if bytes.length >= b.length && b.indices.forall(i => (bytes(i) & 0xFF) == b(i)) => (b.length, cs) }
                .getOrElse((0, StandardCharsets.UTF_8))
            // The line break at the end does not start another line
            new String(bytes, skip, bytes.length - skip, charset).lines.iterator.asScala.toList
        }

        // The bytes of a file of lines as written, each with its line break
        def bytesOf(lines: Seq[String]): Array[Byte] =
            lines.map(_ + NEWLINE).mkString.getBytes(StandardCharsets.UTF_8)

        private val REPLACE_TRIES = 3
        private val REPLACE_INTERVAL_MS = 10L

        // Written to a file next to it, flushed to the disk, which then replaces it: a write that
        // fails (e.g. the disk is full, W10Wheel or Windows ended meanwhile) leaves the file as it
        // was, not half written. The name of the file written is unique (e.g. W10Wheel.NET may write
        // the same properties at the same time). A link is followed (the file it points to is
        // replaced, not the link). A read-only file is not replaced (an error).
        //
        // The replacement can fail while another program has the file open (or scans the one
        // written): tried 3 times, 10 ms apart, not longer as the hook thread can be the one
        // writing. Then the file is written directly, which works if that program does not share its
        // deletion but shares its writing. The file written next to it is deleted first: the disk
        // had room for it.
        def write(path: Path, lines: Seq[String]): Unit = {
            val target = if (Files.exists(path)) path.toRealPath() else linkTarget(path)
            val existed = Files.exists(target)
            if (existed && !Files.isWritable(target))
                throw new AccessDeniedException(target.toString, null, "The file is read-only")

            val bytes = bytesOf(lines)
            val dir = Option(target.toAbsolutePath.getParent).getOrElse(Paths.get(USER_DIR))
            val tmp = createTemp(dir, target.getFileName.toString)
            val replaceError =
                try {
                    writeTo(tmp, bytes)
                    tryReplace(tmp, target, REPLACE_TRIES)
                }
                finally {
                    // Not over the error of the write
                    try Files.deleteIfExists(tmp)
                    catch { case e: IOException => () }
                }

            replaceError.foreach { e =>
                if (!existed)
                    throw e
                logger.debug(s"TextFile.write: not replaced, written directly: $e")
                try writeTo(target, bytes)
                catch {
                    case direct: IOException =>
                        direct.addSuppressed(e)
                        throw direct
                }
            }
        }

        // A new file in dir, of a name no file has. Not Files.createTempFile: the length of its random
        // part is not fixed, so how much of name fits is not known.
        @scala.annotation.tailrec
        private def createTemp(dir: Path, name: String): Path = {
            val random = java.util.UUID.randomUUID.toString.substring(0, 8)
            val path = dir.resolve(tempName(name, s"-$random.tmp"))
            val created =
                try {
                    Files.createFile(path)
                    true
                }
                catch {
                    case _: FileAlreadyExistsException => false
                }
            if (created) path else createTemp(dir, name)
        }

        // The file opened and truncated (made if there is none), not made again: its attributes stay,
        // and a hidden one can be opened so (not by CREATE_ALWAYS). Flushed to the disk.
        private def writeTo(path: Path, bytes: Array[Byte]): Unit =
            Using.resource(FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.CREATE,
                                            StandardOpenOption.TRUNCATE_EXISTING)) { ch =>
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining)
                    ch.write(buf)
                ch.force(true)
            }

        // The error of the last try, None if replaced
        @scala.annotation.tailrec
        private def tryReplace(tmp: Path, target: Path, tries: Int): Option[IOException] = {
            val error =
                try {
                    replace(tmp, target)
                    None
                }
                catch {
                    case e: IOException => Some(e)
                }
            if (error.isEmpty || tries <= 1)
                error
            else {
                Thread.sleep(REPLACE_INTERVAL_MS)
                tryReplace(tmp, target, tries - 1)
            }
        }

        // By ReplaceFile (as File.Replace of .NET): the file keeps its attributes (e.g. hidden) and its
        // permissions, and can be open in another program that shares its deletion. A move over it
        // does neither. If they cannot be merged (e.g. a file system without permissions), it is
        // replaced all the same. Moved if there is no file (checked at each try: ReplaceFile can
        // fail with the file gone already, ERROR_UNABLE_TO_MOVE_REPLACEMENT), atomically if it can be
        // (e.g. not on some network drives).
        private def replace(tmp: Path, target: Path): Unit = {
            if (Files.exists(target)) {
                if (!Kernel32Ex.INSTANCE.ReplaceFileW(new WString(win32Path(target)), new WString(win32Path(tmp)), null,
                                                      Kernel32Ex.REPLACEFILE_IGNORE_MERGE_ERRORS, null, null)) {
                    val err = Native.getLastError()
                    throw new FileSystemException(target.toString, null, Kernel32Util.formatMessage(err).strip)
                }
            }
            else {
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                }
                catch {
                    case _: AtomicMoveNotSupportedException =>
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }

        // The file a symbolic link to no file points to (made there, as W10Wheel.NET writes it:
        // the link is not replaced by the file), through the links it points to; path if it is
        // not a link
        private def linkTarget(path: Path): Path = {
            var p = path
            var n = 0
            while (Files.isSymbolicLink(p)) {
                n += 1
                if (n > 40)
                    throw new FileSystemException(path.toString, null, "Too many levels of symbolic links")
                val to = Files.readSymbolicLink(p)
                p = Option(p.getParent).map(_.resolve(to)).getOrElse(to)
            }
            p
        }
    }

    val PROGRAM_NAME = Context.PROGRAM_NAME
    val PROP_NAME = s".$PROGRAM_NAME"
    val PROP_EXT = "properties"
    val DEFAULT_PROP_NAME = s"$PROP_NAME.$PROP_EXT" 
    // The folder of the properties files: the user's profile (the tests use a folder of their own)
    @volatile var USER_DIR: String = System.getProperty("user.home")
    
    val DEFAULT_DEF = "Default"
    
    private val BAD_DEFAULT_NAME = s"$PROP_NAME.$DEFAULT_DEF.$PROP_EXT"
    private val userDefReg = s"^\\.$PROGRAM_NAME\\.(?!--)(.+)\\.$PROP_EXT$$".r
    
    // Files only. Not the file of Default whatever its case (Default cannot be a name of
    // properties: Context.whyNotFileName). The name first: the folder is the user's profile, and
    // only the files of W10Wheel in it are asked for.
    private def isPropFile(f: File): Boolean = {
        val name = f.getName
        !name.equalsIgnoreCase(BAD_DEFAULT_NAME) && userDefReg.findFirstIn(name).isDefined && f.isFile
    }
    
    def getUserDefName(file: File) = {
        file.getName match {
            case userDefReg(uname) => uname
            case s => throw new MatchError(s)
        }
    }
    
    // The names of the properties (not Default) in the order of the list of the settings dialog:
    // without case, as Windows compares the names of files (those that differ in case only, in a
    // folder made case-sensitive: by their chars). None if the folder cannot be listed.
    def getUserDefNames: Option[Seq[String]] =
        Option(new File(USER_DIR).listFiles())
            .map(files => sortNames(files.toSeq.filter(isPropFile).map(getUserDefName)))

    private[hooktest] def sortNames(names: Seq[String]): Seq[String] =
        names.sortBy(n => (Context.ProgramList.keyOf(n), n))

    def getDefaultPath =
        Paths.get(USER_DIR, DEFAULT_PROP_NAME)
    
    def getPath(name: String): Path = {
        if (name == DEFAULT_DEF)
            getDefaultPath
        else
            Paths.get(USER_DIR, s"$PROP_NAME.$name.$PROP_EXT")
    }
    
    def exists(name: String): Boolean =
        Files.exists(getPath(name))

    // Default, whatever its case: no other properties can have this name (isPropFile,
    // Context.whyNotFileName)
    private def isDefaultName(name: String): Boolean =
        name.equalsIgnoreCase(DEFAULT_DEF)

    // The name in the list of the files that is name: as it is, else in another case. Compared as
    // Windows does: equalsIgnoreCase takes some names of different files as the same (e.g. U+00B5,
    // the micro sign, and U+039C, the Greek capital mu).
    private def pickName(name: String): Option[String] = {
        import Context.ProgramList.keyOf
        val key = keyOf(name)
        val names = getUserDefNames.getOrElse(Seq.empty)
        names.find(_ == name).orElse(names.find(keyOf(_) == key))
    }

    // The name of properties as in the list of their files (None if it is not in it): for a name got
    // from another program (--sendLoadProp), which may be less trusted than W10Wheel run as
    // administrator. No path is made of it: one with ..\ in it would be that of a file elsewhere.
    // Default always exists (as findName).
    def findListed(name: String): Option[String] =
        if (isDefaultName(name)) Some(DEFAULT_DEF)
        else if (name.isBlank) None
        else pickName(name)

    // The name of existing properties as in their file name (None if they do not exist, as the file
    // system tells): name may differ in case (e.g. typed as an argument), which Windows ignores, but
    // not the list of the settings dialog, which compares the names (the selected properties would
    // not be shown). The same name if it is listed (only a folder made case-sensitive can have both
    // cases). Default always exists (its file is not written until a setting is changed), and is
    // found in any case too: never a file of that name (.W10Wheel.default.properties), which is not
    // listed (isPropFile).
    def findName(name: String): Option[String] =
        if (isDefaultName(name)) Some(DEFAULT_DEF)
        else if (!exists(name)) None
        else pickName(name).orElse(Some(name))
    
    // The lines of the file of new properties (Context.addProperties), made complete in memory
    // before the file is created: a copy of the file of src (its comments, its other keys, e.g. the
    // custom table) with the values of all the keys of p, or p alone if src has no file (e.g.
    // Default not stored yet). The new properties are loaded from them. Another error than a missing
    // file (e.g. locked) is thrown.
    def newLines(src: Path, p: SProperties): List[String] = {
        val read = try Some(TextFile.read(src)) catch { case _: NoSuchFileException => None }
        read match {
            case Some(lines) => p.updatedLines(lines, p.keys)
            case None => p.storedLines
        }
    }

    // The properties file of new properties (Context.addProperties), held open from its creation
    // until the Add is done. Created only if there is none (CREATE_NEW): a file made there by
    // another program since the name was checked is not replaced (FileAlreadyExistsException).
    // Written whole at once with its final content (newLines), through this handle, which shares
    // nothing: while it is held, no other program can open the file at all, so none can write,
    // replace, rename or delete it, and the file written, and the one deleted if the Add fails
    // (discard), is always this one. Not even reading is shared (nothing needs it: the Add loads
    // what it wrote from memory): a program reading it could map it into memory, and Windows does
    // not delete a file mapped so, which would leave the file of a failed Add behind, its name
    // taken. Through Kernel32 (JNA): Java opens its files sharing reading and writing, and cannot
    // delete a file through its handle.
    final class NewFile private (handle: WinNT.HANDLE) {
        private var open = true

        // The Add failed: this file (not whatever is at its path) is deleted when the handle closes,
        // which it is now. An error is not thrown (over the error of the Add): there is none to
        // expect, nothing else can have the file open. The handle is closed whatever happens here:
        // the file is not left held.
        def discard(): Unit = {
            if (open) {
                val delete = new Memory(1)
                try {
                    delete.setByte(0, 1.toByte)
                    if (!NewFile.k32.SetFileInformationByHandle(handle, NewFile.FileDispositionInfo, delete, new DWORD(1)))
                        logger.warn(s"NewFile.discard: ${NewFile.lastError}")
                }
                catch {
                    case e: Exception => logger.warn(s"NewFile.discard: $e")
                }
                finally {
                    delete.close()
                    close()
                }
            }
        }

        // The Add is done: the file is released
        def close(): Unit = {
            if (open) {
                open = false
                try {
                    if (!NewFile.k32.CloseHandle(handle))
                        logger.warn(s"NewFile.close: ${NewFile.lastError}")
                }
                catch {
                    case e: Exception => logger.warn(s"NewFile.close: $e")
                }
            }
        }
    }

    object NewFile {
        private val k32 = Kernel32.INSTANCE
        // FILE_INFO_BY_HANDLE_CLASS: FileDispositionInfo (FILE_DISPOSITION_INFO, a BOOLEAN DeleteFile)
        private val FileDispositionInfo = 4

        private def lastError: String = Kernel32Util.formatMessage(Native.getLastError()).strip

        def create(path: Path, lines: Seq[String]): NewFile = {
            val handle = k32.CreateFile(win32Path(path), WinNT.GENERIC_WRITE | WinNT.DELETE, 0, null,
                                        WinNT.CREATE_NEW, WinNT.FILE_ATTRIBUTE_NORMAL, null)
            if (handle == null || WinBase.INVALID_HANDLE_VALUE.equals(handle)) {
                val err = Native.getLastError()
                if (err == WinError.ERROR_FILE_EXISTS || err == WinError.ERROR_ALREADY_EXISTS)
                    throw new FileAlreadyExistsException(path.toString)
                else
                    throw new IOException(s"${Kernel32Util.formatMessage(err).strip}: $path")
            }

            val file = new NewFile(handle)
            try {
                val bytes = TextFile.bytesOf(lines)
                val written = new IntByReference
                var offset = 0
                while (offset < bytes.length) {
                    val rest = java.util.Arrays.copyOfRange(bytes, offset, bytes.length)
                    if (!k32.WriteFile(handle, rest, rest.length, written, null) || written.getValue <= 0)
                        throw new IOException(s"$lastError: $path")
                    offset += written.getValue
                }
                if (!k32.FlushFileBuffers(handle))
                    throw new IOException(s"$lastError: $path")
            }
            catch {
                case e: Throwable =>
                    // Not left half written
                    file.discard()
                    throw e
            }
            file
        }
    }

    def delete(name: String) = {
        Files.delete(getPath(name))
    }

    // The lists of programs of the properties of name (the excluded programs, those sent the horizontal
    // scroll as WM_HSCROLL, and those with settings of their own) are in files of their own, beside
    // theirs (as W10Wheel.NET keeps them), one of each extension: .W10Wheel.<ext> (Default), .W10Wheel.<name>.<ext>. Not
    // keys of the properties: a path can have "#", which starts a comment there. Not .txt files,
    // which could be edited by mistake.
    val EXCLUSIONS_EXT = "exclusions"
    val HSCROLL_EXT = "hscroll"
    val PROGRAMS_EXT = "programs"

    def getListPath(ext: String, name: String): Path = {
        if (name == DEFAULT_DEF)
            Paths.get(USER_DIR, s"$PROP_NAME.$ext")
        else
            Paths.get(USER_DIR, s"$PROP_NAME.$name.$ext")
    }

    def getExclusionsPath(name: String): Path = getListPath(EXCLUSIONS_EXT, name)

    // The same entries as the defaults (a path without case, as the lists look them up)
    private def isDefaultList(defaults: Array[String], entries: Array[String]): Boolean =
        entries.map(Context.ProgramList.keyOf).sameElements(defaults.map(Context.ProgramList.keyOf))

    // A path on each line (no comments; the settings of the programs: see ProgramSettings.parse), the
    // spaces at the ends and the empty lines ignored. Not found: the defaults of the list (an empty file: none). Another error (e.g. locked) is thrown.
    def readList(path: Path, defaults: Array[String]): Array[String] = {
        try {
            TextFile.read(path).map(_.strip).filter(_.nonEmpty).toArray
        }
        catch {
            case _: NoSuchFileException => defaults
        }
    }

    // Written whole (as the properties: a write that fails leaves the file as it was), or deleted
    // when they are the defaults of the list (not found: the defaults; none for the excluded
    // programs). A symbolic link is written instead: it stays a link, as the write keeps it (the
    // file it points to is written).
    def writeList(path: Path, defaults: Array[String], paths: Array[String]): Unit = {
        if (isDefaultList(defaults, paths) && !Files.isSymbolicLink(path))
            Files.deleteIfExists(path)
        else
            TextFile.write(path, paths.toSeq)
    }

    def writeExclusions(path: Path, paths: Array[String]): Unit = writeList(path, Array.empty, paths)
}