package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The lock of one instance (PreventMultiInstance), on files of the tests: not the one of a
// W10Wheel running

import java.io.RandomAccessFile
import java.nio.file.{ Files, Path }

import com.sun.jna.platform.win32.{ Kernel32, WinBase, WinError, WinNT }

import PreventMultiInstance.{ acquire, isConflict }

class LockSuite extends munit.FunSuite {
    private def withFile(f: Path => Unit): Unit = {
        val dir = Files.createTempDirectory("W10Wheel.Tests-")
        val path = dir.resolve("a.lock")
        try f(path)
        finally {
            if (Files.exists(path)) Files.setAttribute(path, "dos:readonly", false)
            Files.deleteIfExists(path)
            Files.delete(dir)
        }
    }

    private def assertConflict(path: Path, code: Int)(using munit.Location): Unit = {
        assertEquals(acquire(path.toString, 0).left.toOption, Some(code))
        assert(isConflict(code))
    }

    test("the lock is of one at a time, taken again once released") {
        withFile { path =>
            val first = acquire(path.toString, 0).toOption.get
            assertConflict(path, WinError.ERROR_LOCK_VIOLATION)
            first.release()
            acquire(path.toString, 0).toOption.get.release()
        }
    }

    test("the lock of the older versions, and of those that open the file sharing nothing, is a conflict") {
        withFile { path =>
            val file = new RandomAccessFile(path.toFile, "rw")
            try {
                assert(file.getChannel.tryLock() != null)
                assertConflict(path, WinError.ERROR_LOCK_VIOLATION)
            }
            finally file.close()

            val k32 = Kernel32.INSTANCE
            val h = k32.CreateFile(path.toString, WinNT.GENERIC_READ | WinNT.GENERIC_WRITE, 0, null,
                                   WinNT.OPEN_EXISTING, WinNT.FILE_ATTRIBUTE_NORMAL, null)
            assert(h != WinBase.INVALID_HANDLE_VALUE)
            try assertConflict(path, WinError.ERROR_SHARING_VIOLATION) finally k32.CloseHandle(h)

            // And theirs fail while it is held
            val lock = acquire(path.toString, 0).toOption.get
            try {
                val other = new RandomAccessFile(path.toFile, "rw")
                try assertEquals(other.getChannel.tryLock(), null) finally other.close()
                assertEquals(k32.CreateFile(path.toString, WinNT.GENERIC_READ, 0, null, WinNT.OPEN_EXISTING,
                                            WinNT.FILE_ATTRIBUTE_NORMAL, null), WinBase.INVALID_HANDLE_VALUE)
            }
            finally lock.release()
        }
    }

    // A long temp folder: up to 260 characters, the file in it longer than CreateFile takes as it is
    test("a file of a long path is locked, as by the older versions") {
        withFile { path =>
            val top = path.resolveSibling("d" * 60)
            val dir = (1 to 3).foldLeft(top)((d, i) => d.resolve(i.toString * 60))
            val long = dir.resolve("a.lock")
            assert(long.toString.length > 260, long.toString)
            Files.createDirectories(dir)
            try {
                val lock = acquire(long.toString, 0) match {
                    case Right(l) => l
                    case Left(code) => fail(s"error $code")
                }
                try {
                    assertConflict(long, WinError.ERROR_LOCK_VIOLATION)
                    val older = new RandomAccessFile(long.toFile, "rw")
                    try assertEquals(older.getChannel.tryLock(), null) finally older.close()
                }
                finally lock.release()
            }
            finally {
                Files.deleteIfExists(long)
                Iterator.iterate(dir)(_.getParent).take(4).foreach(Files.delete)
            }
        }
    }

    test("a file that denies the access is a conflict") {
        withFile { path =>
            Files.createFile(path)
            Files.setAttribute(path, "dos:readonly", true)
            assertConflict(path, WinError.ERROR_ACCESS_DENIED)
        }
    }

    test("the lock of an instance exiting is waited for") {
        withFile { path =>
            val first = acquire(path.toString, 0).toOption.get
            val exiting = new Thread(() => {
                Thread.sleep(300)
                first.release()
            })
            exiting.start()
            val second = acquire(path.toString, 10000)
            exiting.join()
            second.toOption.get.release()
        }
    }

    test("another error is not a conflict, and not waited for") {
        withFile { path =>
            val start = System.nanoTime
            val res = acquire(path.resolveSibling("missing").resolve("a.lock").toString, 10000)
            assertEquals(res.left.toOption, Some(WinError.ERROR_PATH_NOT_FOUND))
            assert(!isConflict(WinError.ERROR_PATH_NOT_FOUND))
            assert(System.nanoTime - start < 5000000000L)
        }
    }
}
