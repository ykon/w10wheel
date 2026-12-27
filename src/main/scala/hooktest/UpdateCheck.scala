package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.io.IOException
import java.net.URI
import java.util.concurrent.{ FutureTask, TimeUnit }

import scala.util.Using

import com.sun.jna.{ Memory, Native, Pointer, WString }
import com.sun.jna.ptr.IntByReference

import win32ex.WinHttpEx

// Whether a newer version of W10Wheel has been released (as W10Wheel.NET checks it): asked only when
// the user presses the button of the About page (Context.addUpdateCheck). Nothing is downloaded, and
// nothing is sent but the request (not the version in use).
private[hooktest] object UpdateCheck {
    private val logger = Logger.getLogger()
    private val TIMEOUT_MS = 10000

    // Compared as numbers: 2.9.0 is older than 2.23.0
    final case class Version(major: Int, minor: Int, patch: Int) extends Ordered[Version] {
        def compare(that: Version): Int =
            Ordering[(Int, Int, Int)].compare((major, minor, patch), (that.major, that.minor, that.patch))

        override def toString: String = s"$major.$minor.$patch"
    }

    object Version {
        private val Form = "([0-9]+)\\.([0-9]+)\\.([0-9]+)".r

        // X.Y.Z, digits only; None for another form, or a number too large
        def parse(text: String): Option[Version] = text match {
            case Form(x, y, z) =>
                for (major <- x.toIntOption; minor <- y.toIntOption; patch <- z.toIntOption)
                    yield Version(major, minor, patch)
            case _ => None
        }
    }

    // The version in use. A build without one (dev: run from the classes, not from the jar) is older
    // than any release.
    def currentVersion: Version =
        Version.parse(Context.PROGRAM_VERSION).getOrElse(Version(0, 0, 0))

    private val ReleasePath = "/[^/]+/[^/]+/releases/tag/v([^/]+)".r

    // The version of a release from the answer to releases/latest, where its redirections ended: its
    // page, /<owner>/<repository>/releases/tag/vX.Y.Z (/releases if there is no release). The status
    // too: the address of a missing page (404) has the same form. The owner and the repository are not
    // compared: GitHub redirects a renamed repository to its new name.
    def releasedVersion(status: Int, uri: URI): Option[Version] = {
        // The scheme and the host in any case: URI leaves them as they are written
        val isGitHub = "https".equalsIgnoreCase(uri.getScheme) && "github.com".equalsIgnoreCase(uri.getHost) &&
                       uri.getRawUserInfo == null && (uri.getPort == -1 || uri.getPort == 443)
        if (status != 200 || !isGitHub) None
        else uri.getRawPath match {
            case ReleasePath(version) => Version.parse(version)
            case _ => None
        }
    }

    // The result of f, run on a thread of its own and waited for no longer than ms (else a
    // TimeoutException), nor after an interrupt: f goes on then, its result dropped
    private[hooktest] def within[A](ms: Long)(f: => A): A = {
        val task = new FutureTask[A](() => f)
        // A daemon: the exit does not wait for it
        val t = new Thread(task, "W10Wheel update request")
        t.setDaemon(true)
        t.start()
        task.get(ms, TimeUnit.MILLISECONDS)
    }

    // The version of the latest release (not a draft or a pre-release), None if the answer is not as
    // expected. Waits for it, no longer than TIMEOUT_MS: an interrupt ends the wait.
    def fetchLatest(): Option[Version] =
        within(TIMEOUT_MS) {
            val (status, uri) = head(URI.create(Context.LATEST_RELEASE_URL))
            releasedVersion(status, uri)
        }

    // A handle of WinHTTP
    private final class Internet(val handle: Pointer) extends AutoCloseable {
        def close(): Unit = WinHttpEx.INSTANCE.WinHttpCloseHandle(handle)
    }

    private def failed(function: String): Nothing =
        throw new IOException(s"$function: error ${Native.getLastError()}")

    private def opened(function: String, handle: Pointer): Internet =
        if (handle == null) failed(function) else new Internet(handle)

    // The status and the address of the answer to a HEAD request of a page (https), its redirections
    // followed (not to http). By WinHTTP: with the proxy and the certificates of Windows.
    private[hooktest] def head(page: URI): (Int, URI) = {
        import WinHttpEx._
        val api = WinHttpEx.INSTANCE
        Using.Manager { use =>
            // Without a name of the program (User-Agent)
            val session = use(opened("WinHttpOpen",
                api.WinHttpOpen(null, WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY, null, null, 0))).handle
            // Of each step, for the thread to end: the whole is limited by within
            if (!api.WinHttpSetTimeouts(session, TIMEOUT_MS, TIMEOUT_MS, TIMEOUT_MS, TIMEOUT_MS))
                failed("WinHttpSetTimeouts")
            val connection = use(opened("WinHttpConnect",
                api.WinHttpConnect(session, new WString(page.getHost), INTERNET_DEFAULT_HTTPS_PORT, 0))).handle
            val request = use(opened("WinHttpOpenRequest",
                api.WinHttpOpenRequest(connection, new WString("HEAD"), new WString(page.getRawPath), null, null, null,
                                       WINHTTP_FLAG_SECURE))).handle
            if (!api.WinHttpSendRequest(request, null, 0, null, 0, 0, null)) failed("WinHttpSendRequest")
            if (!api.WinHttpReceiveResponse(request, null)) failed("WinHttpReceiveResponse")

            val status = new IntByReference
            if (!api.WinHttpQueryHeaders(request, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER, null, status,
                                         new IntByReference(4), null))
                failed("WinHttpQueryHeaders")
            // A longer address is an error: it is not that of a release
            val address = use(new Memory(2048))
            if (!api.WinHttpQueryOption(request, WINHTTP_OPTION_URL, address, new IntByReference(address.size.toInt)))
                failed("WinHttpQueryOption")
            (status.getValue, URI.create(address.getWideString(0)))
        }.get
    }

    enum State {
        case NotChecked, Checking
        // The version in use is the latest, or newer (e.g. not released yet)
        case NoNewer
        case Newer(version: Version)
        // Why is not told (e.g. no connection): the page of the release can be opened instead
        case Failed
    }

    // A check at a time, its state read and changed on the Swing thread only. fetch: fetchLatest, run
    // on another thread, interrupted by clear; post: runs a function on the Swing thread later;
    // changed: called when the state has changed (not by clear).
    final class Checker(current: Version, fetch: () => Option[Version], post: (() => Unit) => Unit,
                        changed: () => Unit) {
        private var _state: State = State.NotChecked
        // The check in progress: the answer of another one, ended by clear, is dropped
        private var running: Option[Thread] = None

        def state: State = _state

        private def finish(check: Thread, latest: Option[Version]): Unit = {
            if (running.contains(check)) {
                running = None
                _state = latest match {
                    case None => State.Failed
                    case Some(v) if v > current => State.Newer(v)
                    case Some(_) => State.NoNewer
                }
                changed()
            }
        }

        // Nothing if a check is in progress
        def start(): Unit = {
            if (running.isEmpty) {
                // A daemon: the exit does not wait for it
                val check = new Thread(() => {
                    val latest =
                        try fetch()
                        catch {
                            // Any, or the state would stay Checking
                            case e: Throwable =>
                                logger.warn(s"UpdateCheck: $e")
                                None
                        }
                    val self = Thread.currentThread
                    post(() => finish(self, latest))
                }, "W10Wheel update check")
                check.setDaemon(true)
                running = Some(check)
                _state = State.Checking
                changed()
                check.start()
            }
        }

        // As before any check, the one in progress ended: when the dialog is closed. W10Wheel runs for
        // days: an old result would be taken for that of today.
        def clear(): Unit = {
            val check = running
            running = None
            _state = State.NotChecked
            check.foreach(_.interrupt())
        }
    }
}
