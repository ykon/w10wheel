package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The settings of the scroll by program (ProgramSettings, Context.programSettings): their file, and
// the scroll of a program with settings of its own (Windows.initScroll). As W10Wheel.NET's
// ProgramSettingsTests.

import java.io.File
import java.nio.file.{ Files, Path }

import scala.jdk.CollectionConverters._

import com.sun.jna.platform.win32.{ Kernel32, WinBase, WinNT }
import com.sun.jna.platform.win32.WinUser.INPUT

import win32ex.User32Ex._

import Harness._
import Harness.Button._
import Harness.Decision._
import ProgramSettings._

class ProgramSettingsSuite extends munit.FunSuite {
    private val APP = """C:\Apps\one.exe"""
    private val OTHER_APP = """C:\Apps\two.exe"""
    private def set(programs: (String, Overrides)*): Unit = Context.ForTests.setProgramSettings(programs*)
    private def programs: Programs = Context.programSettings.programs

    private val ALL = Overrides(horizontalScroll = Some(false), verticalScrollSpeed = Some(50),
                                horizontalScrollSpeed = Some(200), inertialScroll = Some(true), realWheelMode = Some(false))

    // The file

    test("the lines written are read back as the same programs, in their order") {
        val written = Vector(
            APP -> ALL,
            """C:\Apps\a#b [x]\c=d].exe""" -> Overrides(realWheelMode = Some(true)),
            Apps.entryOfApp(UWP_APP) -> NoOverrides,
            // Not an .exe (LibreOffice)
            """C:\Program Files\LibreOffice\program\soffice.bin""" -> Overrides(verticalScrollSpeed = Some(55)))
        val lines = toLines(written)
        assertEquals(parse(lines), written)
        assertEquals(lines.take(6), Vector(s"[$APP]", "horizontalScroll=false", "verticalScrollSpeed=50",
                                           "horizontalScrollSpeed=200", "inertialScroll=true", "realWheelMode=false"))
        assertEquals(toLines(Vector.empty), Vector.empty)
        assertEquals(parse(Nil), Vector.empty)
    }

    test("a setting not valid or not known is as not set, the last of a name is read") {
        def read(lines: String*): Overrides = parse(s"[$APP]" +: lines) match {
            case Vector((APP, o)) => o
            case other => fail(s"$other")
        }
        assertEquals(read("verticalScrollSpeed=9", "horizontalScrollSpeed=201", "realWheelMode=yes", "inertialScroll=",
                          "horizontalScroll", "swapScroll=true", "# memo"), NoOverrides)
        assertEquals(read(" verticalScrollSpeed = 10 ", "horizontalScroll=True", "realWheelMode=FALSE"),
                     Overrides(verticalScrollSpeed = Some(10), horizontalScroll = Some(true), realWheelMode = Some(false)))
        assertEquals(read("verticalScrollSpeed=50", "verticalScrollSpeed=60"), Overrides(verticalScrollSpeed = Some(60)))
        assertEquals(read("verticalScrollSpeed=50", "verticalScrollSpeed=x"), NoOverrides)
    }

    test("the settings after a program already in or a line not valid are not given to another program") {
        for (bad <- Seq("[]", "[ ]", "[", s"[$OTHER_APP", s"[${APP.toUpperCase}]", "[C:/Apps/x/../one.exe]", s"[\"$APP\"]")) {
            val lines = Seq("realWheelMode=true", s"[$APP]", "verticalScrollSpeed=50", bad, "verticalScrollSpeed=100",
                            "realWheelMode=true")
            assertEquals(parse(lines), Vector(APP -> Overrides(verticalScrollSpeed = Some(50))), bad)
        }
    }

    test("the programs of the list keep their settings, those added have none") {
        val before = Vector(APP -> ALL, OTHER_APP -> Overrides(realWheelMode = Some(true)))
        // Added again (in another case), one added, one removed
        assertEquals(withEntries(Seq(APP, "AUMID: " + UWP_APP, APP.toUpperCase), before),
                     Vector(APP -> ALL, Apps.entryOfApp(UWP_APP) -> NoOverrides))
        assertEquals(update(APP.toUpperCase, _ => NoOverrides, before), Vector(APP -> NoOverrides, before(1)))
    }

    test("the short name of a program is its file or its name") {
        for ((entry, described, expected) <- Seq(("aumid:App!1", "Name (App!1)", "Name"), ("aumid:App!1", "aumid:App!1", "App!1"),
                                                 ("aumid:App!1", "App!1", "App!1"), (APP, APP, "one.exe")))
            assertEquals(Apps.shortName(entry, described), expected)
    }

    private def pathOf(name: String): Path = Properties.getListPath(Properties.PROGRAMS_EXT, name)
    private def path: Path = pathOf(Properties.DEFAULT_DEF)
    private def linesOf(p: Path): Vector[String] = Files.readAllLines(p).asScala.toVector

    // The Default properties loaded from an empty folder; none left after the test. On the Swing thread,
    // the hook thread too (HookThread.ForTests.asSwing); no box shown: canceled.
    private def withFiles(test: => Unit): Unit = {
        val (showError, showPane) = (Dialog.showErrorMessage, Dialog.showPane)
        Dialog.showErrorMessage = (_, _) => ()
        Dialog.showPane = (_, pane, _) => pane.setValue(pane.getOptions.last)
        def clear(): Unit = {
            Option(new File(Properties.USER_DIR).listFiles()).getOrElse(Array.empty[File]).foreach(_.delete())
            Context.setSelectedProperties(Properties.DEFAULT_DEF)
            Context.loadProperties
        }
        reset(DataID.Middle, DataID.None)
        clear()
        try {
            Context.ForTests.setTrigger(DataID.Middle)
            HookThread.ForTests.asSwing {
                var res: Option[scala.util.Try[Unit]] = None
                javax.swing.SwingUtilities.invokeAndWait(() => res = Some(scala.util.Try(test)))
                res.get.get
            }
        }
        finally {
            Dialog.showErrorMessage = showError
            Dialog.showPane = showPane
            HookThread.ForTests.dropPosted()
            clear()
            reset(DataID.RightDrag, DataID.None)
        }
    }

    // Open in another program that shares nothing
    private def locked(p: Path)(f: => Unit): Unit = {
        val h = Kernel32.INSTANCE.CreateFile(p.toString, WinNT.GENERIC_READ, 0, null, WinNT.OPEN_EXISTING,
                                             WinNT.FILE_ATTRIBUTE_NORMAL, null)
        assert(h != WinBase.INVALID_HANDLE_VALUE, s"not opened: $p")
        try f finally Kernel32.INSTANCE.CloseHandle(h)
    }

    test("the settings of the programs are stored in a file of their own, deleted with the last program") {
        withFiles {
            Context.storeProperties
            assert(!Files.exists(path))
            assertEquals(path.getFileName.toString, ".W10Wheel.programs")
            set(APP -> ALL, OTHER_APP -> NoOverrides)
            Context.storeProperties
            assertEquals(linesOf(path), toLines(Vector(APP -> ALL, OTHER_APP -> NoOverrides)))
            // A setting changed alone is stored too
            set(APP -> ALL, OTHER_APP -> Overrides(inertialScroll = Some(true)))
            Context.storeProperties
            assert(Files.readString(path).endsWith("inertialScroll=true\r\n"))
            set()
            assert(Context.ForTests.reloadProperties())
            assertEquals(programs, Vector(APP -> ALL, OTHER_APP -> Overrides(inertialScroll = Some(true))))
            set()
            Context.storeProperties
            assert(!Files.exists(path))
        }
    }

    test("a file that cannot be read is told and not written, a Reload keeps the settings running") {
        withFiles {
            set(APP -> ALL)
            Context.storeProperties
            locked(path) {
                assert(Context.ForTests.reloadProperties())
                assertEquals(Context.ForTests.storeStatus,
                             Some("The program settings file could not be read: changes are not saved"))
                assertEquals(programs, Vector(APP -> ALL))
                // Other properties: not those running
                Files.writeString(Properties.getPath("Test"), "")
                Files.writeString(pathOf("Test"), s"[$OTHER_APP]\r\n")
                Context.switchPropertiesTo("Test")
                assertEquals(programs, Vector(OTHER_APP -> NoOverrides))
                Context.switchPropertiesTo(Properties.DEFAULT_DEF)
                assertEquals(programs, Vector.empty)
                set(OTHER_APP -> NoOverrides)
                Context.storeProperties
            }
            assertEquals(linesOf(path), toLines(Vector(APP -> ALL)))
        }
    }

    test("Add copies the programs to the new properties, Delete deletes their file") {
        withFiles {
            val copied = Vector(APP -> ALL, OTHER_APP -> NoOverrides)
            set(copied*)
            Context.ForTests.addProperties("Test")
            assertEquals(Context.getSelectedProperties, "Test")
            assertEquals(programs, copied)
            assertEquals(linesOf(pathOf("Test")), toLines(copied))
            // Its own: those copied stay as they are
            set(OTHER_APP -> ALL)
            Context.storeProperties
            assertEquals(linesOf(pathOf("Test")), toLines(Vector(OTHER_APP -> ALL)))
            assertEquals(linesOf(path), toLines(copied))

            // Canceled, then confirmed
            Context.ForTests.deleteProperties()
            assertEquals(Context.getSelectedProperties, "Test")
            assert(Files.exists(pathOf("Test")))
            Dialog.showPane = (_, pane, _) => pane.setValue(pane.getOptions.head)
            Context.ForTests.deleteProperties()
            assertEquals(Context.getSelectedProperties, Properties.DEFAULT_DEF)
            assert(!Files.exists(pathOf("Test")))
            assertEquals(programs, copied)
            assertEquals(linesOf(path), toLines(copied))

            // With no program: not those of a file left of earlier properties of the name
            set()
            Files.write(pathOf("Test"), toLines(copied).asJava)
            Context.ForTests.addProperties("Test")
            assertEquals(programs, Vector.empty)
            assert(!Files.exists(pathOf("Test")))
        }
    }

    test("Reset to defaults removes the programs, also those only in the file") {
        withFiles {
            set(APP -> ALL)
            Context.storeProperties
            Context.ForTests.resetToDefaults()
            assertEquals(programs, Vector.empty)
            assert(!Files.exists(path))
            Files.writeString(path, s"[$APP]\r\n")
            Context.ForTests.resetToDefaults()
            assert(!Files.exists(path))
        }
    }

    // The scroll: (100, 100) is in a window of PROGRAM, (300, 300) in one of another program

    private val PROGRAM = EXCLUDED_PROGRAM

    private def start(trigger: String, key: String = DataID.None): Unit = {
        reset(trigger, key)
        addExcludedPoint(100, 100)
        Context.ForTests.setNumber(DataID.horizontalThreshold, 0)
        Context.ForTests.setBoolean(DataID.accelTable, false)
    }

    // The deltas sent of the vertical and of the horizontal wheel
    private def takeDeltas(): (List[Int], List[Int]) = {
        val sent = takeAllSent()
        def of(flag: Int) =
            sent.map(_.input.mi).filter(mi => (mi.dwFlags.intValue & flag) != 0).map(_.mouseData.intValue)
        (of(MOUSEEVENTF_WHEEL), of(MOUSEEVENTF_HWHEEL))
    }

    // A scroll of the middle trigger from a point with these moves (right and down are positive)
    private def scrollAt(x: Int, y: Int, moves: (Int, Int)*): (List[Int], List[Int]) = {
        down(Middle, x, y, 100)
        assert(isScrolling)
        moves.foreach { case (dx, dy) => rawMove(dx, dy) }
        up(Middle, x, y, 1000)
        assert(!isScrolling)
        takeDeltas()
    }
    private def inProgram(moves: (Int, Int)*) = scrollAt(100, 100, moves*)
    private def inOther(moves: (Int, Int)*) = scrollAt(300, 300, moves*)

    test("with no program, no window is looked up") {
        start(DataID.Middle)
        var found = 0
        val windowFromPoint = Host.windowFromPoint
        Host.windowFromPoint = pt => {
            found += 1
            windowFromPoint(pt)
        }
        try {
            assertEquals(inProgram((10, 10)), (List(-10), List(10)))
            assertEquals(found, 0)
            // Once for H-Scroll Compatibility, also with a program with settings
            Context.ForTests.setHScrollPrograms(Seq(HSCROLL_PROGRAM))
            inProgram((10, 10))
            assertEquals(found, 1)
            set(PROGRAM -> ALL.copy(horizontalScroll = None))
            inProgram((10, 10))
            assertEquals(found, 2)
        }
        finally Host.windowFromPoint = windowFromPoint
    }

    test("the speeds of a program are instead of those of all, in its windows only") {
        start(DataID.Middle)
        Context.ForTests.setNumber(DataID.verticalScrollSpeed, 50)
        set(PROGRAM -> Overrides(verticalScrollSpeed = Some(200)))
        assertEquals(inProgram((10, 10)), (List(-20), List(10)))
        assertEquals(inOther((10, 10)), (List(-5), List(10)))
        // One not set follows that of all
        Context.ForTests.setNumber(DataID.horizontalScrollSpeed, 30)
        assertEquals(inProgram((10, 10)), (List(-20), List(3)))
        // Nothing left of a scroll in the other
        set(PROGRAM -> Overrides(verticalScrollSpeed = Some(10)))
        assertEquals(inProgram((0, 9)), (Nil, Nil))
        assertEquals(inOther((0, 1)), (Nil, Nil))
        assertEquals(inProgram((0, 1)), (Nil, Nil))
    }

    test("the horizontal scroll is turned off, or on, in a program") {
        for (common <- Seq(true, false)) {
            start(DataID.Middle)
            Context.ForTests.setBoolean(DataID.horizontalScroll, common)
            set(PROGRAM -> Overrides(horizontalScroll = Some(!common)))
            def expected(horizontal: Boolean) = (List(-10), if (horizontal) List(10) else Nil)
            assertEquals(inProgram((10, 10)), expected(!common))
            assertEquals(inOther((10, 10)), expected(common))
            // Swapped: that of the scroll, a move to the right scrolls vertically
            Context.ForTests.setBoolean(DataID.swapScroll, true)
            assertEquals(inProgram((10, 7)), (List(-10), if (common) Nil else List(7)))
            Context.ForTests.setBoolean(DataID.swapScroll, false)
        }
    }

    test("VH Adjuster is used in a program by its horizontal scroll") {
        for (common <- Seq(true, false)) {
            start(DataID.Middle)
            Context.ForTests.setBoolean(DataID.vhAdjusterMode, true)
            Context.ForTests.setBoolean(DataID.horizontalScroll, common)
            Context.ForTests.setNumber(DataID.verticalThreshold, 15)
            set(PROGRAM -> Overrides(horizontalScroll = Some(!common)))
            // Without it: both directions, over the thresholds. With it: the larger move first.
            def adjusted(move: (Int, Int)) = if (common) inOther(move) else inProgram(move)
            def notAdjusted(move: (Int, Int)) = if (common) inProgram(move) else inOther(move)
            assertEquals(adjusted((20, 9)), (Nil, List(20)))
            assertEquals(notAdjusted((20, 9)), (Nil, Nil))
            assertEquals(notAdjusted((40, 16)), (List(-16), Nil))
        }
    }

    test("the cursor of a drag is by the VH Adjuster of the program") {
        // With VH Adjuster the cursor is changed once the direction is known, else as the drag starts
        for ((x, horizontal, changed) <- Seq((100, false, true), (300, false, false), (100, true, false), (300, true, true))) {
            start(DataID.RightDrag)
            Context.ForTests.setBoolean(DataID.cursorChange, true)
            Context.ForTests.setBoolean(DataID.vhAdjusterMode, true)
            Context.ForTests.setBoolean(DataID.horizontalScroll, !horizontal)
            set(PROGRAM -> Overrides(horizontalScroll = Some(horizontal)))
            down(Right, x, x, 100)
            val before = cursorSets.get
            move(x + 10, x, 110)
            assertEquals(cursorSets.get > before, changed, s"$x, $horizontal")
            up(Right, x + 10, x, 200)
        }
    }

    test("Real Wheel Mode is turned on, or off, in a program") {
        for (common <- Seq(true, false)) {
            start(DataID.Middle)
            Context.ForTests.setBoolean(DataID.realWheelMode, common)
            Context.ForTests.setBoolean(DataID.notchSound, true)
            set(PROGRAM -> Overrides(realWheelMode = Some(!common), verticalScrollSpeed = Some(50)))
            takeNotchesPlayed()
            // Notches of 60, the first after half; the speed not used
            assertEquals(if (common) inOther((0, 95)) else inProgram((0, 95)), (List(-120, -120), Nil))
            assertEquals(takeNotchesPlayed(), List(2))
            assertEquals(if (common) inProgram((0, 95)) else inOther((0, 95)), (List(if (common) -47 else -95), Nil))
            assertEquals(takeNotchesPlayed(), Nil)
        }
    }

    test("Inertial Scroll is turned on, or off, in a program, not used with its Real Wheel Mode") {
        // A flick held at the end: whether the scroll goes on
        def goesOn(at: Int): Boolean = {
            down(Middle, at, at, clockTime)
            for (_ <- 1 to 15) {
                advanceTime(8)
                rawMoveAt(clockTime, 0, 30)
            }
            for (_ <- 1 to 6) {
                advanceTime(16)
                glideTicks()
            }
            val running = glideTimerRunning
            up(Middle, at, at, clockTime + 1000)
            takeDeltas()
            running
        }
        for (common <- Seq(true, false)) {
            start(DataID.Middle)
            Context.ForTests.setBoolean(DataID.inertialScroll, common)
            set(PROGRAM -> Overrides(inertialScroll = Some(!common)))
            assertEquals(goesOn(100), !common)
            assertEquals(goesOn(300), common)
            // Real Wheel Mode of the program, or only out of it
            set(PROGRAM -> Overrides(inertialScroll = Some(true), realWheelMode = Some(true)))
            assert(!goesOn(100))
            Context.ForTests.setBoolean(DataID.realWheelMode, true)
            set(PROGRAM -> Overrides(inertialScroll = Some(true), realWheelMode = Some(false)))
            assert(goesOn(100))
            assert(!goesOn(300))
        }
    }

    test("the settings stay those of the start of the scroll") {
        start(DataID.Middle)
        set(PROGRAM -> Overrides(verticalScrollSpeed = Some(50), horizontalScroll = Some(false)))
        down(Middle, 100, 100, 100)
        // The window there is another now, and the settings change
        addHScrollPoint(100, 100, TREE_VIEW)
        set()
        Context.ForTests.setNumber(DataID.verticalScrollSpeed, 200)
        rawMove(10, 10)
        up(Middle, 100, 100, 1000)
        assertEquals(takeDeltas(), (List(-5), Nil))
    }

    test("no scroll in a program excluded, whatever its settings") {
        start(DataID.Middle)
        set(PROGRAM -> Overrides(verticalScrollSpeed = Some(50)))
        exclude()
        assertEquals(down(Middle, 100, 100, 100), Pass)
        assert(!isScrolling)
        up(Middle, 100, 100, 200)
    }

    test("the settings of a two-button trigger are of the point of its second button") {
        start(DataID.LR)
        set(PROGRAM -> Overrides(verticalScrollSpeed = Some(50)))
        down(Left, 300, 300, 100)
        down(Right, 100, 100, 110)
        assert(isScrolling)
        rawMove(0, 10)
        up(Left, 100, 100, 1000)
        up(Right, 100, 100, 1010)
        assertEquals(takeDeltas()._1, List(-5))
    }

    test("the keyboard trigger takes the program under the cursor, none if its position cannot be read") {
        for (fails <- Seq(false, true)) {
            start(DataID.None, DataID.VK_LMENU)
            // (0, 0): the point taken without the position
            addExcludedPoint(0, 0)
            set(PROGRAM -> Overrides(verticalScrollSpeed = Some(50)))
            setCursor(100, 100)
            cursorFails = fails
            keyDown(VK_LMENU, 100)
            assert(isScrolling)
            rawMove(0, 10)
            keyUp(VK_LMENU, 1000)
            assertEquals(takeDeltas()._1, List(if (fails) -10 else -5))
        }
    }

    test("the program of the window first, then that of its top-level window, then the app of its frame") {
        start(DataID.Middle)
        def speed(n: Int) = Overrides(verticalScrollSpeed = Some(n))
        def sentAt(at: Int): Int = scrollAt(at, at, (0, 100))._1 match {
            case List(delta) => -delta
            case other => fail(s"$other")
        }
        addAppCorePoint(10, 10)
        addAppFramePoint(20, 20)
        addPackagedPoint(30, 30)
        val frameHost = """C:\Windows\System32\ApplicationFrameHost.exe"""
        val uwp = Apps.entryOfApp(UWP_APP)
        // The app of the CoreWindow before the program of its frame
        set(frameHost -> speed(50), uwp -> speed(20))
        assertEquals(sentAt(10), 20)
        // The frame by its path before its app
        assertEquals(sentAt(20), 50)
        set(uwp -> speed(20))
        assertEquals(sentAt(20), 20)
        // Only that of the top-level window in the list (a child window of another program)
        set(frameHost -> speed(50))
        assertEquals(sentAt(10), 50)
        set(Apps.entryOfApp(PACKAGED_APP) -> speed(30), PROGRAM -> speed(40))
        assertEquals(sentAt(30), 30)
        assertEquals(sentAt(100), 40)
        assertEquals(sentAt(300), 100)
    }

    test("a program that is not an .exe is found by its path") {
        val path = """C:\Program Files\LibreOffice\program\soffice.bin"""
        start(DataID.Middle)
        val fullPathOfProcess = Host.fullPathOfProcess
        Host.fullPathOfProcess = _ => Some(path)
        try {
            set(parse(Seq(s"[${path.toLowerCase}]", "verticalScrollSpeed=50"))*)
            assertEquals(inProgram((0, 10))._1, List(-5))
        }
        finally Host.fullPathOfProcess = fullPathOfProcess
    }

    test("H-Scroll Compatibility is by the horizontal scroll of the program") {
        for (common <- Seq(true, false)) {
            start(DataID.Middle)
            addHScrollPoint(200, 200, LIST_VIEW)
            Context.ForTests.setHScrollPrograms(Seq(HSCROLL_PROGRAM))
            Context.ForTests.setBoolean(DataID.horizontalScroll, common)
            scrollAt(200, 200, (100, 0))
            assertEquals(takePosted().nonEmpty, common)
            set(HSCROLL_PROGRAM -> Overrides(horizontalScroll = Some(!common)))
            scrollAt(200, 200, (100, 0))
            assertEquals(takePosted().nonEmpty, !common)
        }
    }

    test("a load and Reset to defaults end the scroll with the settings before") {
        withFiles {
            def speed(n: Int) = Files.writeString(path, s"[$PROGRAM]\r\nverticalScrollSpeed=$n\r\n")
            def pressIn(): Unit = {
                addExcludedPoint(100, 100)
                down(Middle, 100, 100, 100)
                assert(isScrolling)
            }
            Files.writeString(Properties.getPath(Properties.DEFAULT_DEF), "firstTrigger=MiddleTrigger\r\naccelTable=false\r\n")
            speed(50)
            assert(Context.ForTests.reloadProperties())
            pressIn()
            speed(200)
            assert(Context.ForTests.reloadProperties())
            assert(!isScrolling)
            up(Middle, 100, 100, 200)
            takeAllSent()
            assertEquals(inProgram((0, 10))._1, List(-20))
            pressIn()
            Context.ForTests.resetToDefaults()
            assert(!isScrolling)
            up(Middle, 100, 100, 200)
        }
    }
}
