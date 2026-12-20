package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.io.File
import java.nio.file.Paths

import com.sun.jna.Native
import com.sun.jna.platform.win32.{ Kernel32, Kernel32Util, WinBase, WinError, WinNT }

import win32ex.Kernel32Ex

// One W10Wheel at a time: the lock of a file in the temp folder, held while it runs (the same file
// for W10Wheel.NET and the Rust version, which open it sharing nothing)
object PreventMultiInstance {
    val LOCK_FILE_DIR = System.getProperty("java.io.tmpdir")
    val LOCK_FILE_NAME = Context.PROGRAM_NAME + ".lock"
    private def lockPath = new File(LOCK_FILE_DIR, LOCK_FILE_NAME).getPath

    private val logger = Logger.getLogger()

    enum Result {
        case Locked
        // Another instance holds the lock
        case Running
        // The file could not be opened or locked for another reason (e.g. no temp folder)
        case Failed(reason: String)
    }

    private[hooktest] final class Lock(handle: WinNT.HANDLE) {
        // Closed, its lock is released
        def release(): Unit =
            if (!Kernel32.INSTANCE.CloseHandle(handle))
                logger.warn(s"unlock: ${Kernel32Util.formatMessage(Native.getLastError()).strip}")
    }

    @volatile private var lock: Option[Lock] = None

    // Opened and locked as Java does it (RandomAccessFile, FileChannel.tryLock: the older versions,
    // which the lock must exclude too): shared to read and write, the whole file locked. Through
    // Kernel32 (JNA) for the error code (Left), which Java does not tell; a long path too, as Java
    // opens it (win32Path: the temp folder can have up to 260 characters).
    private def lockOnce(path: String): Either[Int, Lock] = {
        val k32 = Kernel32.INSTANCE
        val handle = k32.CreateFile(Kernel32Ex.win32Path(Paths.get(path)), WinNT.GENERIC_READ | WinNT.GENERIC_WRITE,
                                    WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE, null,
                                    WinNT.OPEN_ALWAYS, WinNT.FILE_ATTRIBUTE_NORMAL, null)
        if (handle == null || WinBase.INVALID_HANDLE_VALUE.equals(handle))
            Left(Native.getLastError())
        else if (!Kernel32Ex.INSTANCE.LockFile(handle, 0, 0, 0xFFFFFFFF, 0x7FFFFFFF)) {
            val err = Native.getLastError()
            k32.CloseHandle(handle)
            Left(err)
        }
        else
            Right(new Lock(handle))
    }

    // Another instance holds the lock: also denied (e.g. the file was made by an instance running as
    // another user, or with other rights)
    private[hooktest] def isConflict(code: Int): Boolean =
        code == WinError.ERROR_SHARING_VIOLATION || code == WinError.ERROR_LOCK_VIOLATION ||
        code == WinError.ERROR_ACCESS_DENIED

    // Tried again for waitMs while another instance holds the lock, not after another error
    private[hooktest] def acquire(path: String, waitMs: Long): Either[Int, Lock] = {
        val end = System.nanoTime + waitMs * 1000000
        var res = lockOnce(path)
        while (res.left.exists(isConflict) && System.nanoTime < end) {
            Thread.sleep(100)
            res = lockOnce(path)
        }
        res
    }

    // waitMs: how long to wait for the lock of another instance (after a restart as administrator:
    // the old instance is exiting, it releases its lock at the end of its exit)
    def tryLock(waitMs: Long = 0): Result = {
        logger.debug("tryLock")

        if (lock.isDefined)
            throw new IllegalStateException()

        acquire(lockPath, waitMs) match {
            case Right(l) =>
                lock = Some(l)
                Result.Locked
            case Left(code) =>
                val reason = Kernel32Util.formatMessage(code).strip
                logger.debug(s"tryLock: $reason ($code)")
                if (isConflict(code)) Result.Running
                else Result.Failed(s"$reason\n$lockPath")
        }
    }

    def unlock: Unit = {
        logger.debug("unlock")

        lock.foreach(_.release())
        lock = None
    }
}
