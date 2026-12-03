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
        moves.foreach(dx => Windows.sendWheelRaw(dx, 0))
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

    test("a ScrollBar beside the window under the cursor gets the messages if it is under the cursor") {
        reset(DataID.Middle, DataID.None)
        // In the content area: over its scroll bar, and right of it (another pane's place)
        addHScrollPoint(100, 200, CONTENT)
        addHScrollPoint(400, 200, CONTENT)
        setPrograms(HSCROLL_PROGRAM)
        scroll(100, 200, Seq(100))
        val posts = takePosted()
        assert(posts.nonEmpty)
        posts.foreach { case (hWnd, _, bar) =>
            assertEquals(hWnd, PANES)
            assertEquals(bar, CONTENT_HBAR)
        }
        deltaOfMove(400, 200, 100)
    }

    test("of two panes one above the other, each scrolls its own ScrollBar, and one without none") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 450, UPPER)
        addHScrollPoint(100, 570, LOWER)
        addHScrollPoint(100, 750, TOP)
        addHScrollPoint(100, 850, BOTTOM)
        setPrograms(HSCROLL_PROGRAM)
        def barsPosted(x: Int, y: Int): List[Int] = {
            scroll(x, y, Seq(100))
            takePosted().map(_._3).distinct
        }
        assertEquals(barsPosted(100, 450), List(UPPER_HBAR))
        assertEquals(barsPosted(100, 570), List(LOWER_HBAR))
        assertEquals(barsPosted(100, 850), List(BOTTOM_HBAR))
        // The scroll bar under the upper pane is the lower pane's: WM_MOUSEHWHEEL
        deltaOfMove(100, 750, 100)
    }

    test("a scroll bar under a pane lower than it is that pane's, not the one above") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 1050, TOP_OF_THIN)
        addHScrollPoint(100, 1107, THIN)
        setPrograms(HSCROLL_PROGRAM)
        deltaOfMove(100, 1050, 100)
        scroll(100, 1107, Seq(100))
        val posts = takePosted()
        assert(posts.nonEmpty)
        posts.foreach(p => assertEquals(p._3, THIN_HBAR))
    }

    test("a line between a pane and its scroll bar is not taken for another pane") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 1250, DIVIDED_PANE)
        setPrograms(HSCROLL_PROGRAM)
        scroll(100, 1250, Seq(100))
        val posts = takePosted()
        assert(posts.nonEmpty)
        posts.foreach(p => assertEquals(p._3, DIVIDED_HBAR))
    }

    test("a ScrollBar of no height under a pane is not its scroll bar") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 1450, FOLDED_PANE)
        setPrograms(HSCROLL_PROGRAM)
        deltaOfMove(100, 1450, 100)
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

    test("of the panes a window draws itself, the one under the cursor scrolls its own ScrollBar") {
        reset(DataID.Middle, DataID.None)
        // Over the right pane, the left pane's bar found first among the children
        addHScrollPoint(200, 200, SPLIT)
        addHScrollPoint(50, 200, SPLIT)
        // Right of the scroll bars: none of them is in the columns of the cursor
        addHScrollPoint(400, 200, SPLIT)
        setPrograms(HSCROLL_PROGRAM)
        def barsPosted(x: Int, y: Int): List[Int] = {
            scroll(x, y, Seq(100))
            takePosted().map(_._3).distinct
        }
        assertEquals(barsPosted(200, 200), List(RIGHT_HBAR))
        assertEquals(barsPosted(50, 200), List(LEFT_HBAR))
        deltaOfMove(400, 200, 100)
    }

    test("of the bars in the children of a window, the nearest under the cursor, not the first found") {
        reset(DataID.Middle, DataID.None)
        // In the upper pane, the lower pane's bar found first; in the lower pane
        addHScrollPoint(100, 1550, SINKS)
        addHScrollPoint(100, 1670, SINKS)
        setPrograms(HSCROLL_PROGRAM)
        scroll(100, 1550, Seq(100))
        val upper = takePosted()
        assert(upper.nonEmpty)
        upper.foreach { case (hWnd, _, bar) =>
            assertEquals(hWnd, UPPER_SINK)
            assertEquals(bar, UPPER_SINK_HBAR)
        }
        scroll(100, 1670, Seq(100))
        assertEquals(takePosted().map(_._3).distinct, List(LOWER_SINK_HBAR))
    }

    test("a bar under the cursor in the children's children comes before one above it in the children") {
        reset(DataID.Middle, DataID.None)
        // In the lower pane: the upper pane's bar, above, is a child; the lower pane's a grandchild
        addHScrollPoint(100, 2070, MIXED)
        setPrograms(HSCROLL_PROGRAM)
        scroll(100, 2070, Seq(100))
        val posts = takePosted()
        assert(posts.nonEmpty)
        posts.foreach { case (hWnd, _, bar) =>
            assertEquals(hWnd, MIXED_SINK)
            assertEquals(bar, MIXED_LOWER_HBAR)
        }
    }

    test("a row with no bar under bars of rows above scrolls none of them") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 2370, ROWS)
        addHScrollPoint(100, 2490, ROWS)
        setPrograms(HSCROLL_PROGRAM)
        // The middle row: its bar
        scroll(100, 2370, Seq(100))
        assertEquals(takePosted().map(_._3).distinct, List(ROW2_HBAR))
        // The lowest row: not the bar of the middle one (nor of the upper one)
        deltaOfMove(100, 2490, 100)
    }

    test("a pane with no bar under the only bar, that of the pane above it, scrolls none") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 2650, UPPER_ONLY)
        addHScrollPoint(100, 2770, UPPER_ONLY)
        setPrograms(HSCROLL_PROGRAM)
        // The upper pane: its bar
        scroll(100, 2650, Seq(100))
        assertEquals(takePosted().map(_._3).distinct, List(UPPER_ONLY_HBAR))
        // The lower pane: not the bar of the upper one (not at the top of the window)
        deltaOfMove(100, 2770, 100)
    }

    test("a pane with no bar under the only bar, in a window at its top only, scrolls none") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 2950, WRAPPED_PANES)
        addHScrollPoint(100, 3070, WRAPPED_PANES)
        setPrograms(HSCROLL_PROGRAM)
        // The upper pane: its bar
        scroll(100, 2950, Seq(100))
        assertEquals(takePosted().map(_._3).distinct, List(WRAPPED_HBAR))
        // The lower pane: not the bar of the upper one (at the top of its thin window, not of the
        // window searched)
        deltaOfMove(100, 3070, 100)
    }

    test("a window with its only bar above its client area (cut off by it) scrolls none") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 3250, BAR_CUT_OFF)
        setPrograms(HSCROLL_PROGRAM)
        deltaOfMove(100, 3250, 100)
    }

    test("a window with one bar at its top scrolls it, none under the cursor") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 1900, TOP_BAR_VIEW)
        setPrograms(HSCROLL_PROGRAM)
        scroll(100, 1900, Seq(100))
        val posts = takePosted()
        assert(posts.nonEmpty)
        posts.foreach { case (hWnd, _, bar) =>
            assertEquals(hWnd, TOP_BAR_VIEW)
            assertEquals(bar, TOP_HBAR)
        }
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

    test("a large delta (e.g. of a large multiplier of the custom table) keeps its direction") {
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
        setPrograms(HSCROLL_PROGRAM)

        wheelScrollChars = WHEEL_PAGESCROLL
        scroll(100, 100, Seq(100))
        val pages = d / WHEEL_DELTA
        assertNotEquals(pages, 0)
        val pageCode = if (pages > 0) SB_PAGERIGHT else SB_PAGELEFT
        assertEquals(takePosted(), linesPosted(LIST_SINK, pageCode, Math.abs(pages), LIST_HBAR))

        val lines = d * 100 / WHEEL_DELTA
        val lineCode = if (lines > 0) SB_LINERIGHT else SB_LINELEFT
        // More than 100, and more than Int.MaxValue (unsigned: negative here, not WHEEL_PAGESCROLL)
        for (chars <- Seq(100000, Int.MinValue, -2)) {
            wheelScrollChars = chars
            scroll(100, 100, Seq(100))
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

    test("with an empty list, no program is looked up") {
        reset(DataID.Middle, DataID.None)
        addHScrollPoint(100, 100, LIST_VIEW)
        deltaOfMove(100, 100, 100)
        assertEquals(pathLookups.get, 0)
    }
}
