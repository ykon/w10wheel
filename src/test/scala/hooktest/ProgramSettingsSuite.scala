package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The settings of the scroll by program (ProgramSettings, Context.programSettings): those in the
// file of an older version (OldSettings), and the scroll of a program with settings of its own
// (Windows.initScroll). As W10Wheel.NET's ProgramSettingsTests.

import com.sun.jna.platform.win32.WinUser.INPUT

import win32ex.User32Ex._

import Harness._
import Harness.Button._
import Harness.Decision._
import ProgramSettings._
import SettingsFiles._

class ProgramSettingsSuite extends munit.FunSuite {
    private val APP = """C:\Apps\one.exe"""
    private val OTHER_APP = """C:\Apps\two.exe"""
    private def set(programs: (String, Overrides)*): Unit = Context.ForTests.setProgramSettings(programs*)
    private def programs: Programs = Context.programSettings.programs

    private val ALL = Overrides(horizontalScroll = Some(false), verticalScrollSpeed = Some(50),
                                horizontalScrollSpeed = Some(200), inertialScroll = Some(true), realWheelMode = Some(false))

    // The file of an older version

    private def parse(lines: Seq[String]): Programs = OldSettings.parsePrograms(lines)

    test("the programs of an old file are read in their order") {
        assertEquals(parse(Seq(s"[$APP]", "horizontalScroll=false", "verticalScrollSpeed=50", "horizontalScrollSpeed=200",
                               "inertialScroll=true", "realWheelMode=false", "",
                               """[C:\Apps\a#b [x]\c=d].exe]""", "realWheelMode=true", "",
                               s"[${Apps.entryOfApp(UWP_APP)}]", "",
                               """[C:\Program Files\LibreOffice\program\soffice.bin]""", "verticalScrollSpeed=55")),
                     Vector(APP -> ALL,
                            """C:\Apps\a#b [x]\c=d].exe""" -> Overrides(realWheelMode = Some(true)),
                            Apps.entryOfApp(UWP_APP) -> NoOverrides,
                            // Not an .exe (LibreOffice)
                            """C:\Program Files\LibreOffice\program\soffice.bin""" -> Overrides(verticalScrollSpeed = Some(55))))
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

    // Default loaded from an empty folder; nothing left after the test. On the Swing thread, the hook thread
    // too (HookThread.ForTests.asSwing); no box shown: canceled.
    private def withFiles(test: => Unit): Unit = {
        val (showError, showPane) = (Dialog.showErrorMessage, Dialog.showPane)
        Dialog.showErrorMessage = (_, _) => ()
        Dialog.showPane = (_, pane, _) => pane.setValue(pane.getOptions.last)
        reset(DataID.Middle, DataID.None)
        loadEmpty()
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
            loadEmpty()
            reset(DataID.RightDrag, DataID.None)
        }
    }

    private def isStored(name: String): Boolean = isListStored(name, Settings.PROGRAMS)

    test("the settings of the programs are stored, their list removed with the last program") {
        withFiles {
            Context.storeProperties
            assert(!isStored(DEFAULT))
            set(APP -> ALL, OTHER_APP -> NoOverrides)
            Context.storeProperties
            assertEquals(storedPrograms(DEFAULT), Vector(APP -> ALL, OTHER_APP -> NoOverrides))
            // A setting changed alone is stored too
            val changed = Vector(APP -> ALL, OTHER_APP -> Overrides(inertialScroll = Some(true)))
            set(changed*)
            Context.storeProperties
            assertEquals(storedPrograms(DEFAULT), changed)
            set()
            assert(Context.ForTests.reloadProperties())
            assertEquals(programs, changed)
            set()
            Context.storeProperties
            assert(!isStored(DEFAULT))
        }
    }

    test("Add copies the programs to the new profile, Delete deletes them") {
        withFiles {
            val copied = Vector(APP -> ALL, OTHER_APP -> NoOverrides)
            set(copied*)
            Context.ForTests.addProperties("Test")
            assertEquals(Context.getSelectedProperties, "Test")
            assertEquals(programs, copied)
            assertEquals(storedPrograms("Test"), copied)
            // Its own: those copied stay as they are
            set(OTHER_APP -> ALL)
            Context.storeProperties
            assertEquals(storedPrograms("Test"), Vector(OTHER_APP -> ALL))
            assertEquals(storedPrograms(DEFAULT), copied)

            // Canceled, then confirmed
            Context.ForTests.deleteProperties()
            assertEquals(Context.getSelectedProperties, "Test")
            assert(isStored("Test"))
            Dialog.showPane = (_, pane, _) => pane.setValue(pane.getOptions.head)
            Context.ForTests.deleteProperties()
            assertEquals(Context.getSelectedProperties, DEFAULT)
            assertEquals(storedProfiles, List(DEFAULT))
            assertEquals(programs, copied)
            assertEquals(storedPrograms(DEFAULT), copied)
        }
    }

    test("Reset to defaults removes the programs, also what is ignored in their list") {
        withFiles {
            set(APP -> ALL)
            Context.storeProperties
            editSettings(Settings.getProfile(_, DEFAULT).get.getAsJsonArray(Settings.PROGRAMS).add(1))
            assert(Context.ForTests.reloadProperties())
            assertEquals(programs.length, 1)
            Context.ForTests.resetToDefaults()
            assertEquals(programs, Vector.empty)
            assert(!isStored(DEFAULT))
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
            set(path.toLowerCase -> Overrides(verticalScrollSpeed = Some(50)))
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
            def speed(n: Int) = writePrograms(DEFAULT, PROGRAM -> Overrides(verticalScrollSpeed = Some(n)))
            def pressIn(): Unit = {
                addExcludedPoint(100, 100)
                down(Middle, 100, 100, 100)
                assert(isScrolling)
            }
            writeProfile(DEFAULT, "firstTrigger=MiddleTrigger", "accelTable=false")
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
