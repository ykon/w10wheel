package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The check for a newer version (UpdateCheck), as W10Wheel.NET tests it (UpdateCheckTests.fs): GitHub
// is never asked, the answers are given by the tests. The dialog is built and laid out, not shown.

import java.awt.{ Component, Container, Dimension, Window }
import java.net.URI
import java.util.concurrent.{ CompletableFuture, CountDownLatch, ExecutionException, LinkedBlockingQueue, TimeoutException, TimeUnit }
import javax.swing._

import com.formdev.flatlaf.{ FlatClientProperties, FlatLightLaf }

import UpdateCheck.{ Checker, State, Version }

class UpdateCheckSuite extends munit.FunSuite {
    private var before: LookAndFeel = null

    override def beforeAll(): Unit = {
        before = UIManager.getLookAndFeel
        SwingUtilities.invokeAndWait(() => FlatLightLaf.setup())
    }

    override def afterAll(): Unit =
        SwingUtilities.invokeAndWait(() => UIManager.setLookAndFeel(before))

    private val RELEASE = "https://github.com/ykon/w10wheel/releases/tag/"

    private def versionAt(url: String): Option[String] =
        UpdateCheck.releasedVersion(200, URI.create(url)).map(_.toString)

    test("the version is read from the address of the release") {
        assertEquals(versionAt(RELEASE + "v2.23.0"), Some("2.23.0"))
        // A renamed repository: GitHub redirects to its new name
        assertEquals(versionAt("https://github.com/someone/wheel/releases/tag/v3.0.10"), Some("3.0.10"))
        assertEquals(versionAt("https://github.com:443/ykon/w10wheel/releases/tag/v2.23.0"), Some("2.23.0"))
        assertEquals(versionAt(RELEASE + "v02.24.0"), Some("2.24.0"))
        assertEquals(versionAt("HTTPS://GitHub.com/ykon/w10wheel/releases/tag/v2.23.0"), Some("2.23.0"))
    }

    test("another address has no version") {
        for (url <- Seq(
            // No release, not redirected
            "https://github.com/ykon/w10wheel/releases",
            "https://github.com/ykon/w10wheel/releases/latest",
            // Not GitHub
            "https://example.com/ykon/w10wheel/releases/tag/v2.24.0",
            "https://github.com.example.com/ykon/w10wheel/releases/tag/v2.24.0",
            "https://github.com@example.com/ykon/w10wheel/releases/tag/v2.24.0",
            "https://user@github.com/ykon/w10wheel/releases/tag/v2.24.0",
            "http://github.com/ykon/w10wheel/releases/tag/v2.24.0",
            "https://github.com:8443/ykon/w10wheel/releases/tag/v2.24.0",
            // Not the whole path
            "https://github.com/login/ykon/w10wheel/releases/tag/v2.24.0",
            "https://github.com/ykon/w10wheel/releases/tag/v2.24.0/more",
            "https://github.com/login?return_to=/ykon/w10wheel/releases/tag/v2.24.0"
        )) assertEquals(versionAt(url), None, url)
    }

    test("another form of the tag has no version") {
        for (tag <- Seq("2.24.0", "v2.7", "v2.24.0-beta", "v2.24.0.1", "v+2.24.0", "v2.24.99999999999"))
            assertEquals(versionAt(RELEASE + tag), None, tag)
    }

    test("an error has no version, also at the address of a release") {
        for (status <- Seq(302, 403, 404, 500))
            assertEquals(UpdateCheck.releasedVersion(status, URI.create(RELEASE + "v2.24.0")), None, status)
    }

    test("the time of a request is limited also while it takes no interrupt") {
        assertEquals(UpdateCheck.within(10000)("done"), "done")
        // As the choice of the proxy by Windows: it goes on until the test ends it
        def withStuck(test: Asked => Unit): Unit = {
            val stuck = new Asked
            try test(stuck) finally stuck.answer.complete(None)
        }
        withStuck { stuck =>
            intercept[TimeoutException](UpdateCheck.within(500)(stuck.await()))
            assert(stuck.isInterrupted)
        }
        // Ended by clear (an interrupt of the thread that waits)
        withStuck { stuck =>
            val ended = new CompletableFuture[Throwable]
            val waiting = new Thread(() => {
                try {
                    UpdateCheck.within(60000)(stuck.await())
                    ended.complete(null)
                }
                catch { case e: Throwable => ended.complete(e) }
                ()
            })
            waiting.setDaemon(true)
            waiting.start()
            assert(stuck.isAwaited)
            waiting.interrupt()
            assert(ended.get(10, TimeUnit.SECONDS).isInstanceOf[InterruptedException])
            assert(stuck.isInterrupted)
        }
    }

    // A check asked by a Checker, on its thread: answered by the test
    private final class Asked {
        val answer = new CompletableFuture[Option[Version]]
        val awaited = new CountDownLatch(1)
        val interrupted = new CountDownLatch(1)

        // An interrupt is only told: a late answer comes all the same
        def await(): Option[Version] = {
            awaited.countDown()
            try {
                try answer.get()
                catch {
                    case _: InterruptedException =>
                        interrupted.countDown()
                        answer.get()
                }
            }
            catch { case e: ExecutionException => throw e.getCause }
        }

        def isAwaited: Boolean = awaited.await(10, TimeUnit.SECONDS)
        def isInterrupted: Boolean = interrupted.await(10, TimeUnit.SECONDS)
    }

    // The checks of a Checker, answered by the test in any order; what is posted runs in run, on the
    // Swing thread
    private final class Answers {
        private val posted = new LinkedBlockingQueue[() => Unit]
        private val asked = new LinkedBlockingQueue[Asked]

        def fetch(): Option[Version] = {
            val a = new Asked
            asked.put(a)
            a.await()
        }
        def post(f: () => Unit): Unit = posted.put(f)

        private def take[A](queue: LinkedBlockingQueue[A], what: String): A =
            Option(queue.poll(10, TimeUnit.SECONDS)).getOrElse(fail(what))

        def next(): Asked = take(asked, "Not asked")
        def run(): Unit = {
            val f = take(posted, "Not posted")
            onEdt(f())
        }
        def answer(latest: Option[Version]): Unit = {
            next().answer.complete(latest)
            run()
        }
        def isAsked: Boolean = !asked.isEmpty
    }

    private def onEdt[A](f: => A): A = {
        var res: Option[A] = None
        SwingUtilities.invokeAndWait(() => res = Some(f))
        res.get
    }

    private def version(text: String): Version = Version.parse(text).get

    // The Checker, used on the Swing thread, and how many times it has told a change
    private final class Checked(current: String, answers: Answers) {
        var changes = 0
        private val checker = new Checker(version(current), () => answers.fetch(), answers.post, () => changes += 1)
        def start(): Unit = onEdt(checker.start())
        def clear(): Unit = onEdt(checker.clear())
        def state: State = onEdt(checker.state)
    }

    test("the versions are compared as numbers") {
        def stateFor(current: String, latest: String): State = {
            val answers = new Answers
            val c = new Checked(current, answers)
            c.start()
            answers.answer(Some(version(latest)))
            c.state
        }
        assertEquals(stateFor("2.9.0", "2.23.0"), State.Newer(version("2.23.0")))
        assertEquals(stateFor("2.23.0", "2.9.0"), State.NoNewer)
        assertEquals(stateFor("2.23.0", "2.23.0"), State.NoNewer)
        assertEquals(stateFor("2.23.0", "2.23.1"), State.Newer(version("2.23.1")))
        assertEquals(stateFor("2.23.0", "3.0.0"), State.Newer(version("3.0.0")))
    }

    test("the version of W10Wheel can be compared") {
        // As in build.sbt: the classes of the tests may have none (dev)
        val build = java.nio.file.Files.readString(java.nio.file.Path.of("build.sbt"))
        val inBuild = "(?m)^\\s*version := \"([^\"]*)\"".r.findFirstMatchIn(build).map(_.group(1))
        assert(inBuild.isDefined)
        assertEquals(inBuild.flatMap(Version.parse).map(_.toString), inBuild)
    }

    test("a check in progress is not started again") {
        val answers = new Answers
        val c = new Checked("2.23.0", answers)
        assertEquals(c.state, State.NotChecked)
        c.start()
        val asked = answers.next()
        assertEquals(c.state, State.Checking)
        c.start()
        assertEquals(c.changes, 1)
        asked.answer.complete(Some(version("2.24.0")))
        answers.run()
        assertEquals(c.state, State.Newer(version("2.24.0")))
        assertEquals(c.changes, 2)
        assert(!answers.isAsked)
    }

    test("a check that fails replaces the result before it") {
        val answers = new Answers
        val c = new Checked("2.23.0", answers)
        def check(set: CompletableFuture[Option[Version]] => Unit): State = {
            c.start()
            assertEquals(c.state, State.Checking)
            set(answers.next().answer)
            answers.run()
            c.state
        }
        val newer = State.Newer(version("2.24.0"))
        assertEquals(check(_.complete(Some(version("2.24.0")))), newer)
        // An answer not as expected, an error (e.g. no connection), the timeout, not loaded (e.g. a
        // runtime without java.net.http)
        assertEquals(check(_.complete(None)), State.Failed)
        for (e <- Seq(new java.net.ConnectException("No such host"), new java.util.concurrent.TimeoutException,
                      new NoClassDefFoundError("java/net/http/HttpClient"))) {
            assertEquals(check(_.complete(Some(version("2.24.0")))), newer)
            assertEquals(check(_.completeExceptionally(e)), State.Failed, e)
        }
    }

    test("a check cleared is interrupted, and its late answer dropped") {
        val answers = new Answers
        val c = new Checked("2.23.0", answers)
        c.start()
        val first = answers.next()
        c.clear()
        assert(first.isInterrupted)
        assertEquals(c.state, State.NotChecked)
        // Another at once, not waiting for the first
        c.start()
        val second = answers.next()
        assertEquals(c.changes, 2)
        first.answer.complete(Some(version("9.0.0")))
        answers.run()
        assertEquals(c.state, State.Checking)
        assertEquals(c.changes, 2)
        second.answer.complete(Some(version("2.23.0")))
        answers.run()
        assertEquals(c.state, State.NoNewer)
        // Nothing in progress: the result only
        c.clear()
        assertEquals(c.state, State.NotChecked)
    }

    // The card of the check in the settings dialog (Context.addUpdateCheck)

    private val CHECK = "Check for updates"
    private val PAGE = "Release page"
    private val EXPLANATION = "Asks GitHub for the latest version"
    private val CHECKING = "Checking for updates..."
    private val UP_TO_DATE = "W10Wheel is up to date"
    private val NEWER = "Version {0} is available"
    private val NEWER_2_24 = "Version 2.24.0 is available"
    private val FAILED = "Could not check for updates"

    private def all(c: Component): Seq[Component] = c match {
        case parent: Container => c +: parent.getComponents.toSeq.flatMap(all)
        case _ => Seq(c)
    }

    private final class Dialog(val d: SettingsDialog, val answers: Answers) {
        def components: Seq[Component] = all(d.frame.getContentPane)

        // Shown if the dialog were: the component and what it is in visible
        def isShown(c: Component): Boolean =
            c.isVisible && (c.getParent == null || c.getParent.isInstanceOf[Window] || isShown(c.getParent))

        def label(text: String): Option[JLabel] =
            onEdt(components.collectFirst { case l: JLabel if l.getText == text && isShown(l) => l })
        def shows(text: String): Boolean = label(text).isDefined
        def button(text: String): JButton =
            onEdt(components.collectFirst { case b: JButton if b.getText == text => b }.get)
        def press(text: String): Unit = {
            val b = button(text)
            onEdt(b.doClick(0))
            settle()
        }
        def answer(latest: Option[String]): Unit = {
            answers.answer(latest.map(version))
            settle()
        }
        // What is done later on the Swing thread
        def settle(): Unit = {
            onEdt(())
            onEdt(d.frame.validate())
        }
        def cardOf(c: Component): Component = SwingUtilities.getAncestorOfClass(classOf[Card], c)
        // Of the texts of the card on the left of the button
        def shown: Seq[String] = Seq(EXPLANATION, CHECKING, UP_TO_DATE, NEWER_2_24, FAILED).filter(shows)
    }

    // A dialog with the check on its second page, as About. conv: the language.
    private def withCheck(conv: String => String = identity)(test: Dialog => Unit): Unit = {
        val answers = new Answers
        val dialog = onEdt {
            val d = new SettingsDialog(conv)
            d.addPage("General").addCheck("Setting", () => true, _ => ())
            val about = d.addPage("About")
            about.addInfo("W10Wheel", Seq("Version" -> (() => "2.23.0")))
            Context.addUpdateCheck(d, about, conv, version("2.23.0"), () => answers.fetch(), answers.post)
            about.addInfo("Libraries", Seq("Library" -> (() => "MIT")))
            d.selectPage("About")
            d.frame.addNotify()
            d.frame.setSize(new Dimension(940, 700))
            d.retext()
            d.frame.validate()
            new Dialog(d, answers)
        }
        try test(dialog)
        finally onEdt {
            try dialog.d.close()
            finally dialog.d.frame.dispose()
        }
    }

    test("the result is shown in the card of the button") {
        withCheck() { d =>
            val check = d.button(CHECK)
            assertEquals(d.shown, Seq(EXPLANATION))
            d.press(CHECK)
            assertEquals(d.shown, Seq(CHECKING))
            // Not grayed: the focus stays on it. Pressed again, nothing more is asked.
            assert(onEdt(check.isEnabled))
            d.press(CHECK)
            d.answer(Some("2.24.0"))
            assert(!d.answers.isAsked)
            // In place of the explanation, on the left of the button, and easier to see than it
            assertEquals(d.shown, Seq(NEWER_2_24))
            val result = d.label(NEWER_2_24).get
            assert(d.cardOf(result) eq d.cardOf(check))
            assert(onEdt(result.getFont.isBold && result.getFont.getSize2D > check.getFont.getSize2D))
            assert(onEdt(result.getHeight > 0 && result.getWidth > 0 && result.getIcon.getIconWidth > 0))
            d.press(CHECK)
            d.answer(None)
            assertEquals(d.shown, Seq(FAILED))
            d.press(CHECK)
            d.answer(Some("2.23.0"))
            assertEquals(d.shown, Seq(UP_TO_DATE))
            // The other page and back: kept
            onEdt(d.d.selectPage("General"))
            assertEquals(d.shown, Seq.empty)
            onEdt(d.d.selectPage("About"))
            assertEquals(d.shown, Seq(UP_TO_DATE))
        }
    }

    test("the check ends when the dialog is closed") {
        withCheck() { d =>
            // Shown again, as show does
            def closeAndOpen(): Unit = {
                onEdt(d.d.close())
                onEdt(d.d.retext())
                onEdt(d.d.selectPage("About"))
            }
            d.press(CHECK)
            val first = d.answers.next()
            closeAndOpen()
            assert(first.isInterrupted)
            assertEquals(d.shown, Seq(EXPLANATION))
            // The late answer of the check before
            first.answer.complete(Some(version("2.24.0")))
            d.answers.run()
            d.settle()
            assertEquals(d.shown, Seq(EXPLANATION))
            d.press(CHECK)
            d.answer(Some("2.24.0"))
            assertEquals(d.shown, Seq(NEWER_2_24))
            // A result too
            closeAndOpen()
            assertEquals(d.shown, Seq(EXPLANATION))
        }
    }

    test("the result follows the language") {
        @volatile var language = DataID.English
        withCheck(Locale.convLang(language, _)) { d =>
            def turn(to: String): Unit = {
                language = to
                d.d.retextLater()
                d.settle()
            }
            d.press(CHECK)
            turn(DataID.Japanese)
            assert(d.shows("更新を確認しています..."))
            assert(onEdt(d.components.exists { case b: JButton => b.getText == "リリースのページ"; case _ => false }))
            d.answer(Some("2.24.0"))
            assert(d.shows("新しいバージョン 2.24.0 があります"))
            turn(DataID.English)
            assert(d.shows(NEWER_2_24))
        }
    }

    // The card, its two buttons and its result are found as one, by the text of either button
    test("the search finds the check with its result") {
        for (query <- Seq("updates", "release")) withCheck() { d =>
            val box = onEdt(d.components.collectFirst {
                case t: JTextField if t.getClientProperty(FlatClientProperties.PLACEHOLDER_TEXT) != null => t
            }.get)
            onEdt(box.setText(query))
            d.settle()
            for (text <- Seq(CHECK, PAGE)) {
                val b = d.button(text)
                assert(onEdt(d.isShown(b) && b.isEnabled), s"$query: $text")
            }
            // Only it
            assert(!d.shows("Libraries"), query)
            assertEquals(d.shown, Seq(EXPLANATION))
            d.press(CHECK)
            d.answer(Some("2.24.0"))
            assertEquals(d.shown, Seq(NEWER_2_24), query)
        }
    }

    test("the texts of the check are in Japanese") {
        for (text <- Seq(CHECK, EXPLANATION, CHECKING, UP_TO_DATE, NEWER, FAILED, PAGE))
            assert(Locale.convLang(DataID.Japanese, text) != text, text)
        assert(Locale.convLang(DataID.Japanese, NEWER).contains("{0}"))
    }
}
