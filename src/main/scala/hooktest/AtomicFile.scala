package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.{ Charset, CodingErrorAction, StandardCharsets }
import java.nio.file._
import java.nio.file.attribute.DosFileAttributes

import scala.util.Using

import com.sun.jna.{ Native, WString }
import com.sun.jna.platform.win32.Kernel32Util

import win32ex.Kernel32Ex
import win32ex.Kernel32Ex.win32Path

// The settings file read and written whole. It is never written directly: it has all the settings, and
// a write that is interrupted would leave it empty or half written. A temporary file in its folder
// replaces it instead, and what it had before stays under one of two names, the file's or the backup's,
// whatever fails.
object AtomicFile {
    private val logger = Logger.getLogger()

    // The name of the file replaced until its replacement is done (ReplaceFile), after that of the file.
    // Not that of a backup that the user could have made (.bak): it is overwritten and deleted.
    val BACKUP_SUFFIX = ".replace-backup"

    // The file that a path leads to: that of a symbolic link (through the links it points to), which
    // stays one (its file is replaced). The file may not exist.
    def targetOf(path: Path): Path = {
        @annotation.tailrec
        def follow(p: Path, n: Int): Path =
            if (!Files.isSymbolicLink(p))
                p
            else if (n == 0)
                throw new FileSystemException(path.toString, null, "Too many levels of symbolic links")
            else {
                val to = Files.readSymbolicLink(p)
                follow(Option(p.getParent).map(_.resolve(to)).getOrElse(to), n - 1)
            }
        follow(path.toAbsolutePath, 40).normalize
    }

    private def backupOfTarget(target: Path): Path =
        target.resolveSibling(target.getFileName.toString + BACKUP_SUFFIX)

    def backupOf(path: Path): Path = backupOfTarget(targetOf(path))

    private def ifFound[A](f: => A): Option[A] =
        try Some(f)
        catch { case _: NoSuchFileException => None }

    // What the file has, or its backup if only that is there (nothing renamed): None if neither is
    def read(path: Path): Option[Array[Byte]] = {
        val target = targetOf(path)
        ifFound(Files.readAllBytes(target)).orElse(ifFound(Files.readAllBytes(backupOfTarget(target))))
    }

    // The backup gets the name of the file back if only the backup is there (W10Wheel or Windows ended
    // between the two renames of a replacement). An error if it cannot.
    def recover(path: Path): Unit = {
        val target = targetOf(path)
        if (!Files.exists(target))
            ifFound(Files.move(backupOfTarget(target), target))
    }

    // Once the file is there, whole: a backup left would come back after the file is deleted (recover).
    // Not an error if it cannot be: tried again at the next load or store. Never the only one of the two.
    def deleteBackup(path: Path): Unit =
        try {
            val target = targetOf(path)
            if (Files.exists(target)) Files.deleteIfExists(backupOfTarget(target))
        }
        catch {
            case e: IOException => logger.warn(s"AtomicFile.deleteBackup: $e")
        }

    // ReplaceFile failed (code: the error of Windows)
    final class ReplaceError(val code: Int, target: Path, message: String)
        extends FileSystemException(target.toString, null, message)

    // ReplaceFile failed with the file under the name of its backup. Its other errors leave it as it was,
    // if it is given a backup.
    private[hooktest] val ERROR_UNABLE_TO_MOVE_REPLACEMENT_2 = 1177

    // By ReplaceFile (as File.Replace of .NET): the file keeps its attributes (e.g. hidden) and its
    // permissions, and can be open in another program that shares its deletion. If they cannot be merged
    // (e.g. a file system without permissions), it is replaced all the same. (source, target, backup)
    // Replaced by the tests.
    @volatile private[hooktest] var replaceFile: (Path, Path, Path) => Unit = (source, target, backup) =>
        if (!Kernel32Ex.INSTANCE.ReplaceFileW(new WString(win32Path(target)), new WString(win32Path(source)),
                                              new WString(win32Path(backup)), Kernel32Ex.REPLACEFILE_IGNORE_MERGE_ERRORS,
                                              null, null)) {
            val err = Native.getLastError()
            throw new ReplaceError(err, target, Kernel32Util.formatMessage(err).strip)
        }

    private val TRIES = 3
    private val RETRY_MS = 10L
    // The characters (UTF-16) a file name can have
    private val FILE_NAME_MAX = 255

    // The whole contents written: an error leaves what the file had. The attributes and the permissions of
    // the file are kept (ReplaceFile), and a read-only file is not replaced. Tried 3 times, for a file open
    // for a moment in another program (e.g. scanned).
    def write(path: Path, contents: Array[Byte]): Unit = {
        val target = targetOf(path)
        val backup = backupOfTarget(target)
        if (ifFound(Files.readAttributes(target, classOf[DosFileAttributes])).exists(_.isReadOnly))
            throw new AccessDeniedException(target.toString, null, "The file is read-only")

        val suffix = s"-${java.util.UUID.randomUUID.toString.substring(0, 8)}.tmp"
        val tmp = target.resolveSibling(target.getFileName.toString.take(FILE_NAME_MAX - suffix.length) + suffix)

        @annotation.tailrec
        def replace(tries: Int): Unit = {
            val error =
                try {
                    // Not there: a backup left is not the file (it may be older), and is deleted below
                    if (Files.exists(target)) replaceFile(tmp, target, backup) else Files.move(tmp, target)
                    None
                }
                catch {
                    case e: IOException => Some(e)
                }
            error match {
                case None => ()
                case Some(e) =>
                    logger.warn(s"AtomicFile.write: $e")
                    e match {
                        // An error here ends the write: recover does it at the next load
                        case r: ReplaceError if r.code == ERROR_UNABLE_TO_MOVE_REPLACEMENT_2 => Files.move(backup, target)
                        case _ => ()
                    }
                    if (tries <= 1) throw e
                    Thread.sleep(RETRY_MS)
                    replace(tries - 1)
            }
        }

        try {
            Using.resource(FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)) { ch =>
                val buf = ByteBuffer.wrap(contents)
                while (buf.hasRemaining) ch.write(buf)
                // To the disk
                ch.force(true)
            }
            replace(TRIES)
        }
        finally {
            // Not over the error of the write
            try Files.deleteIfExists(tmp)
            catch { case _: IOException => () }
        }
        deleteBackup(path)
    }

    // The encodings a BOM tells: that of UTF-32LE before that of UTF-16LE, which starts it
    private val BOMS = List(
        Array(0xEF, 0xBB, 0xBF) -> StandardCharsets.UTF_8,
        Array(0xFF, 0xFE, 0x00, 0x00) -> Charset.forName("UTF-32LE"),
        Array(0x00, 0x00, 0xFE, 0xFF) -> Charset.forName("UTF-32BE"),
        Array(0xFF, 0xFE) -> StandardCharsets.UTF_16LE,
        Array(0xFE, 0xFF) -> StandardCharsets.UTF_16BE)

    // The length of the BOM of a file, and its encoding: UTF-8 if it has none
    private[hooktest] def encodingOf(contents: Array[Byte]): (Int, Charset) =
        BOMS.collectFirst {
            case (bom, charset) if contents.length >= bom.length && bom.indices.forall(i => (contents(i) & 0xFF) == bom(i)) =>
                (bom.length, charset)
        }.getOrElse((0, StandardCharsets.UTF_8))

    // The text of a file, without its BOM. A byte not valid is an error (CharacterCodingException), not
    // replaced: the next store would lose what it was.
    def decode(contents: Array[Byte]): String = {
        val (skip, charset) = encodingOf(contents)
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(contents, skip, contents.length - skip)).toString
    }
}
