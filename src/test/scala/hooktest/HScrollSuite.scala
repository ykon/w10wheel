package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// H-Scroll Compatibility (Windows.initHScroll): the horizontal scroll in a program of its list
// (Context.hScrollPrograms) posted to a scroll bar as WM_HSCROLL, else sent as WM_MOUSEHWHEEL. As
// W10Wheel.NET's HScrollTests.

import com.sun.jna.platform.win32.WinUser.INPUT

import win32ex.User32Ex._

import Harness._
import Harness.Button._

class HScrollSuite extends munit.FunSuite {
    // The deltas of the horizontal wheel sent
    private def hWheels(inputs: List[INPUT]): List[Int] =
        inputs.filter(i => (i.input.mi.dwFlags.intValue & MOUSEEVENTF_HWHEEL) != 0).map(_.input.mi.mouseData.intValue)

    // A scroll of the middle trigger at a point, with the moves (as RawInput gives them) to the
    // right (dx > 0) or to the left
    private def scroll(x: Int, y: Int, moves: Seq[Int]): Unit = {
        down(Middle, x, y, 100)
        assert(isScrolling)
        moves.foreach(dx => rawMove(dx, 0))
        up(Middle, x, y, 1000)
        assert(!isScrolling)
    }

    // The delta sent for a move to the right out of the list (with the settings running: e.g. the
    // acceleration), and no message posted
    private def deltaOfMove(x: Int, y: Int, dx: Int): Int = {
        scroll(x, y, Seq(dx))
        val deltas = hWheels(takeSent(1, 500))
        assertEquals(deltas.length, 1)
        assertEquals(takePosted(), Nil)
        deltas.head
    }

    private def requests(code: Int, posts: List[(Int, Int, Int)]): Int =
        posts.count(_._2 == code)

    private def setPrograms(entries: String*): Unit = Context.ForTests.setHScrollPrograms(entries)

    // The lines of a scroll posted to the window of a scroll bar, then the end of the scroll
    private def linesPosted(hWnd: Int, code: Int, lines: Int, bar: Int): List[(Int, Int, Int)] =
        List.fill(lines)((hWnd, code, bar)) :+ ((hWnd, SB_ENDSCROLL, bar))

    test("the horizontal scroll in a program of the list is posted to the ScrollBar in its window") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        val d = deltaOfMove(100, 100, 100)

        setPrograms(HSCROLL_PROGRAM)
        scroll(100, 100, Seq(100))
        assertEquals(hWheels(takeSent(Int.MaxValue, 100)), Nil)
        // The lines of the delta, as a window scrolls for WM_MOUSEHWHEEL (3 characters a notch),
        // to the parent of the horizontal ScrollBar (not the vertical one), then the end of the
        // scroll
        val lines = d * 3 / WHEEL_DELTA
        assertNotEquals(lines, 0)
        val code = if (lines > 0) SB_LINERIGHT else SB_LINELEFT
        assertEquals(takePosted(), linesPosted(LIST_SINK, code, Math.abs(lines), LIST_HBAR))
    }

    test("the lines are of the delta at the horizontal scroll speed") {
        def linesAt(speed: Int): Int = {
            reset(DataID.Middle, DataID.None)
            addHScrollPoint(100, 100, LIST_VIEW)
            Context.ForTests.setBoolean(DataID.accelTable, false)
            Context.ForTests.setNumber(DataID.verticalScrollSpeed, 10)
            Context.ForTests.setNumber(DataID.horizontalScrollSpeed, speed)
            setPrograms(HSCROLL_PROGRAM)
            // A notch: 3 characters
            scroll(100, 100, Seq(120, 120))
            requests(SB_LINERIGHT, takePosted())
        }
        assertEquals(Seq(50, 100, 300).map(linesAt), Seq(3, 6, 18))
    }

    test("the reverse scroll of the horizontal direction turns the lines, not that of the vertical one") {
        for ((vertical, horizontal, code) <- Seq((true, false, SB_LINERIGHT), (false, true, SB_LINELEFT))) {
            reset(DataID.Middle, DataID.None)
            addHScrollPoint(100, 100, LIST_VIEW)
            Context.ForTests.setBoolean(DataID.reverseScroll, vertical)
            Context.ForTests.setBoolean(DataID.reverseHorizontalScroll, horizontal)
            setPrograms(HSCROLL_PROGRAM)
            scroll(100, 100, Seq(100))
            val lines = takePosted().map(_._2).filter(_ != SB_ENDSCROLL)
            assertEquals(lines.distinct, List(code))
        }
    }

    test("the keyboard trigger takes the window under the cursor, none if its position cannot be read") {
        for (fails <- Seq(false, true)) {
            reset(DataID.None, DataID.VK_LMENU)
            addHScrollPoint(0, 0, LIST_VIEW)
            setPrograms(HSCROLL_PROGRAM)
            setCursor(0, 0)
            cursorFails = fails
            keyDown(VK_LMENU, 100)
            assert(isScrolling)
            rawMove(100, 0)
            keyUp(VK_LMENU, 1000)
            assertEquals(hWheels(takeSent(if (fails) 1 else Int.MaxValue, if (fails) 500 else 100)).nonEmpty, fails)
            assertEquals(takePosted().nonEmpty, !fails)
        }
    }

    test("a window with its own horizontal scroll bar gets the messages itself") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, TREE_VIEW)
        setPrograms(HSCROLL_PROGRAM)
        scroll(100, 100, Seq(100))
        val posts = takePosted()
        assert(posts.nonEmpty)
        posts.foreach { case (hWnd, _, bar) =>
            assertEquals(hWnd, TREE_VIEW)
            assertEquals(bar, 0)
        }
    }

    test("the cursor on a horizontal ScrollBar posts to its parent") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 190, LIST_HBAR)
        setPrograms(HSCROLL_PROGRAM)
        scroll(100, 190, Seq(100))
        val posts = takePosted()
        assert(posts.nonEmpty)
        posts.foreach { case (hWnd, _, bar) =>
            assertEquals(hWnd, LIST_SINK)
            assertEquals(bar, LIST_HBAR)
        }
    }

    test("a window with more than one horizontal ScrollBar in it gets WM_MOUSEHWHEEL") {
        reset(DataID.Middle, DataID.None)
        // In the window (panes it draws itself), and in its children
        addHScrollPoint(100, 200, SPLIT)
        addHScrollPoint(100, 1550, SINKS)
        setPrograms(HSCROLL_PROGRAM)
        deltaOfMove(100, 200, 100)
        deltaOfMove(100, 1550, 100)
    }

    test("a ScrollBar out of its parent window (hidden by it) is not taken") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 1950, OUT_VIEW)
        // Over both its parent and the window, not where they overlap
        addHScrollPoint(100, 2250, SPAN_VIEW)
        setPrograms(HSCROLL_PROGRAM)
        deltaOfMove(100, 1950, 100)
        deltaOfMove(100, 2250, 100)
    }

    test("a ScrollBar in the title bar of its parent window (hidden by it) is not counted") {
        reset(DataID.Middle, DataID.None)
        // Out of the client area of the window, in its rectangle: the one shown is the only one
        addHScrollPoint(100, 2700, TITLE_VIEW)
        setPrograms(HSCROLL_PROGRAM)
        scroll(100, 2700, Seq(100))
        val posts = takePosted()
        assert(posts.nonEmpty)
        posts.foreach { case (hWnd, _, bar) =>
            assertEquals(hWnd, TITLE_VIEW)
            assertEquals(bar, SHOWN_HBAR)
        }
    }

    test("a ScrollBar hidden by a parent of the window (the window out of it) is not counted") {
        reset(DataID.Middle, DataID.None)
        // In the window, out of the client area of its parent: the one shown is the only one
        addHScrollPoint(100, 3050, CLIP_VIEW)
        setPrograms(HSCROLL_PROGRAM)
        scroll(100, 3050, Seq(100))
        val posts = takePosted()
        assert(posts.nonEmpty)
        posts.foreach { case (hWnd, _, bar) =>
            assertEquals(hWnd, CLIP_VIEW)
            assertEquals(bar, CLIP_SHOWN_HBAR)
        }
    }

    test("a ScrollBar beside the window, or deeper in it than its children's children, is not looked for") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 200, CONTENT)
        addHScrollPoint(100, 100, DEEP)
        setPrograms(HSCROLL_PROGRAM)
        deltaOfMove(100, 200, 100)
        deltaOfMove(100, 100, 100)
    }

    test("the window found in the list is the one scrolled, not another found there after it") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        setPrograms(HSCROLL_PROGRAM)
        // A window of another program with a scroll bar of its own shown there once the window
        // has been found (e.g. a popup)
        replaceAfterLookup(100, 100, OTHER_TREE)
        scroll(100, 100, Seq(100))
        val posts = takePosted()
        assert(posts.nonEmpty)
        posts.foreach { case (hWnd, _, bar) =>
            assertEquals(hWnd, LIST_SINK)
            assertEquals(bar, LIST_HBAR)
        }
    }

    test("a large delta (e.g. of a large multiplier of the custom table) keeps its direction, and posts no more than 100 lines") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        val d = deltaOfMove(100, 100, 100)
        setPrograms(HSCROLL_PROGRAM)
        // A delta (2,000,000,000 or more) times 2 characters: more than an Int, negative in an Int.
        // A few posted, then posting fails (not millions of them).
        wheelScrollChars = 2
        postsLeft = 5
        scroll(100, 100, Seq(2000000000))
        val posts = takePosted()
        assertEquals(posts.length, 5)
        val code = if (d > 0) SB_LINERIGHT else SB_LINELEFT
        posts.foreach(p => assertEquals(p._2, code))

        // No more than 100 lines posted for it (not until the queue of the window is full), then
        // SB_ENDSCROLL
        postsLeft = Int.MaxValue
        scroll(100, 100, Seq(2000000000))
        assertEquals(takePosted(), linesPosted(LIST_SINK, code, 100, LIST_HBAR))
    }

    test("in Real Wheel Mode, the notches of a move are posted as one delta (no more than 100 lines), else sent each as an input") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        Context.ForTests.setBoolean(DataID.realWheelMode, true)
        Context.ForTests.setNumber(DataID.hWheelMove, 10)
        setPrograms(HSCROLL_PROGRAM)
        // 40 notches of a notch (120) each 3 lines: 120 lines
        scroll(100, 100, Seq(400))
        val posts = takePosted()
        assertEquals(posts.count(_._2 != SB_ENDSCROLL), 100)
        assertEquals(requests(SB_ENDSCROLL, posts), 1)
        assertEquals(posts.last._2, SB_ENDSCROLL)
        assertEquals(hWheels(takeSent(Int.MaxValue, 100)), Nil)

        // Not posted: each notch an input of the horizontal wheel (a notch, 120), as out of the list
        postsLeft = 0
        scroll(100, 100, Seq(400))
        val notches = hWheels(takeSent(40, 500))
        assertEquals(notches.length, 40)
        notches.foreach(n => assertEquals(Math.abs(n), WHEEL_DELTA))

        // The scroll bar gone: the same
        postsLeft = Int.MaxValue
        down(Middle, 100, 100, 100)
        rawMove(400, 0)
        assert(takePosted().nonEmpty)
        destroyWindow(LIST_HBAR)
        rawMove(400, 0)
        up(Middle, 100, 100, 1000)
        assertEquals(takePosted(), Nil)
        val gone = hWheels(takeSent(40, 500))
        assertEquals(gone.length, 40)
        gone.foreach(n => assertEquals(Math.abs(n), WHEEL_DELTA))
    }

    test("in Real Wheel Mode, the notches of a move none of whose lines was posted are sent each as an input") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        Context.ForTests.setBoolean(DataID.realWheelMode, true)
        Context.ForTests.setNumber(DataID.horizontalThreshold, 0)
        Context.ForTests.setNumber(DataID.hWheelMove, 10)
        setPrograms(HSCROLL_PROGRAM)
        // 4 notches (from half a notch at the start), each 3 lines: posting fails after the first
        // line (the first notch's), after 4 lines (the second notch's: its others dropped)
        for ((postable, sent) <- Seq((1, 3), (4, 2))) {
            postsLeft = postable
            scroll(100, 100, Seq(35))
            assertEquals(takePosted().length, postable)
            val notches = hWheels(takeSent(sent, 500))
            assertEquals(notches.length, sent, s"postable: $postable")
            notches.foreach(n => assertEquals(Math.abs(n), WHEEL_DELTA))
        }
    }

    test("a ScrollBar of no size in the window is not taken before one shown") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, ZEROS_VIEW)
        setPrograms(HSCROLL_PROGRAM)
        scroll(100, 100, Seq(100))
        val posts = takePosted()
        assert(posts.nonEmpty)
        posts.foreach { case (hWnd, _, bar) =>
            assertEquals(hWnd, ZEROS_VIEW)
            assertEquals(bar, LIVE_BAR)
        }
    }

    test("a size grip is not a horizontal scroll bar") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, GRIP_VIEW)
        addHScrollPoint(200, 200, GRIP)
        setPrograms(HSCROLL_PROGRAM)
        deltaOfMove(100, 100, 100)
        deltaOfMove(200, 200, 100)
    }

    test("a ScrollBar with no parent window gets no message") {
        reset(DataID.Middle, DataID.None)
        // PostMessage to no window (null) posts to the thread itself, and succeeds
        addHScrollPoint(100, 100, ORPHAN_BAR)
        setPrograms(HSCROLL_PROGRAM)
        deltaOfMove(100, 100, 100)
    }

    test("the rest of a line is kept for the next move, and dropped by a turn") {
        reset(DataID.Middle, DataID.None)
        // Small moves scroll (not under the threshold of the horizontal scroll)
        Context.ForTests.setNumber(DataID.horizontalThreshold, 0)
        addHScrollPoint(100, 100, LIST_VIEW)
        val d = Math.abs(deltaOfMove(100, 100, 30))
        val right = deltaOfMove(100, 100, 30) > 0

        // A character a notch: a move scrolls less than a line
        setPrograms(HSCROLL_PROGRAM)
        wheelScrollChars = 1
        scroll(100, 100, Seq(30, 30, 30, 30, 30, -30))
        val posts = takePosted()
        val (forward, back) = if (right) (SB_LINERIGHT, SB_LINELEFT) else (SB_LINELEFT, SB_LINERIGHT)
        assertEquals(requests(forward, posts), 5 * d / WHEEL_DELTA)
        assertEquals(requests(back, posts), d / WHEEL_DELTA)
    }

    test("a page a notch if Windows is set so (WHEEL_PAGESCROLL), and no more than 100 characters") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        val d = deltaOfMove(100, 100, 100)
        // A small move (not under the threshold of the horizontal scroll): its lines not more than
        // HSCROLL_LINES_MAX at 100 characters
        Context.ForTests.setNumber(DataID.horizontalThreshold, 0)
        val small = deltaOfMove(100, 100, 30)
        setPrograms(HSCROLL_PROGRAM)

        wheelScrollChars = WHEEL_PAGESCROLL
        scroll(100, 100, Seq(100))
        val pages = d / WHEEL_DELTA
        assertNotEquals(pages, 0)
        val pageCode = if (pages > 0) SB_PAGERIGHT else SB_PAGELEFT
        assertEquals(takePosted(), linesPosted(LIST_SINK, pageCode, Math.abs(pages), LIST_HBAR))

        val lines = small * 100 / WHEEL_DELTA
        assert(Math.abs(lines) >= 1 && Math.abs(lines) <= 99, s"lines: $lines")
        val lineCode = if (lines > 0) SB_LINERIGHT else SB_LINELEFT
        // More than 100, and more than Int.MaxValue (unsigned: negative here, not WHEEL_PAGESCROLL)
        for (chars <- Seq(100000, Int.MinValue, -2)) {
            wheelScrollChars = chars
            scroll(100, 100, Seq(30))
            assertEquals(takePosted(), linesPosted(LIST_SINK, lineCode, Math.abs(lines), LIST_HBAR), s"chars: $chars")
        }
    }

    test("a program out of the list, or a window with no horizontal scroll bar, gets WM_MOUSEHWHEEL") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        addNoBarPoint(200, 200)
        setPrograms("""C:\Apps\other.exe""")
        deltaOfMove(100, 100, 100)
        setPrograms(HSCROLL_PROGRAM)
        deltaOfMove(200, 200, 100)
    }

    test("a message that cannot be posted sends WM_MOUSEHWHEEL, for the rest of the scroll too") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        val d = deltaOfMove(100, 100, 100)
        setPrograms(HSCROLL_PROGRAM)
        postsLeft = 0
        scroll(100, 100, Seq(100, 100))
        assertEquals(hWheels(takeSent(2, 500)), List(d, d))
        assertEquals(takePosted(), Nil)
    }

    test("a delta whose lines were posted in part is not sent again as WM_MOUSEHWHEEL") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        val d = deltaOfMove(100, 100, 100)
        setPrograms(HSCROLL_PROGRAM)
        // Many lines a move: 2 posted, then posting fails; the next move is sent as WM_MOUSEHWHEEL
        wheelScrollChars = 20
        assert(Math.abs(d * 20 / WHEEL_DELTA) > 2)
        postsLeft = 2
        scroll(100, 100, Seq(100, 100))
        assertEquals(takePosted().length, 2)
        assertEquals(hWheels(takeSent(2, 500)), List(d))

        // All the lines posted, SB_ENDSCROLL not: none sent again
        val lines = Math.abs(d * 20 / WHEEL_DELTA)
        postsLeft = lines
        scroll(100, 100, Seq(100))
        assertEquals(takePosted().length, lines)
        assertEquals(hWheels(takeSent(Int.MaxValue, 100)), Nil)
    }

    test("a ScrollBar destroyed while scrolling gets no message, WM_MOUSEHWHEEL is sent") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        val d = deltaOfMove(100, 100, 100)
        setPrograms(HSCROLL_PROGRAM)
        down(Middle, 100, 100, 100)
        rawMove(100, 0)
        assert(takePosted().nonEmpty)
        // Its parent still there (posting to it succeeds), e.g. the bar made again
        destroyWindow(LIST_HBAR)
        rawMove(100, 0)
        rawMove(100, 0)
        up(Middle, 100, 100, 1000)
        assertEquals(takePosted(), Nil)
        assertEquals(hWheels(takeSent(2, 500)), List(d, d))
    }

    test("with an empty list, no program is looked up") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        deltaOfMove(100, 100, 100)
        assertEquals(pathLookups.get, 0)
    }
}
