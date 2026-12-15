package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The lines of the explanations of the settings dialog (LineBreak)
class LineBreakSuite extends munit.FunSuite {
    // Each character 10 wide
    private def lines(width: Int, text: String) = LineBreak.breakLines(_.length * 10, width, text)

    test("a Japanese text is broken between its phrases") {
        assertEquals(lines(120, "マクロ、キー割り当てツールなど"), Seq("マクロ、キー割り当て", "ツールなど"))
        assertEquals(lines(100, "オフにすると (キーボード)"), Seq("オフにすると", "(キーボード)"))
        assertEquals(lines(80, "トリガーにせずボタンを"), Seq("トリガーにせず", "ボタンを"))
    }

    test("not before a particle after a space, but after a colon") {
        assertEquals(lines(100, "キー (ツールなど) はトリガーです"), Seq("キー", "(ツールなど) は", "トリガーです"))
        assertEquals(lines(120, "管理者の W10Wheel の優先度です"), Seq("管理者の", "W10Wheel の", "優先度です"))
        assertEquals(lines(80, "切り替え: さらに移動で"), Seq("切り替え:", "さらに移動で"))
    }

    test("not inside a compound word of two kanji, but after a particle between them") {
        assertEquals(lines(60, "キー 割り当て"), Seq("キー", "割り当て"))
        assertEquals(lines(80, "移動で方向を切り替えます"), Seq("移動で方向を", "切り替えます"))
        assertEquals(lines(50, "初回に移動した"), Seq("初回に", "移動した"))
    }

    test("a phrase longer than a line is broken inside it, not before a long vowel") {
        assertEquals(lines(30, "スクロールモード"), Seq("スク", "ロール", "モード"))
    }

    test("no mark at the wrong end of a line, at any width, and nothing lost") {
        val text = "他のソフトが送ったキー (自動入力、マクロ、キー割り当てツールなど) はトリガーになりません"
        for (width <- 60 to 400 by 10) {
            val ls = lines(width, text)
            assertEquals(ls.mkString.replace(" ", ""), text.replace(" ", ""))
            assert(ls.forall(_.length * 10 <= width), s"$width: $ls")
            assert(ls.tail.forall(l => !"、。)ーっ".contains(l.head)), s"$width: $ls")
            assert(ls.forall(!_.endsWith("(")), s"$width: $ls")
        }
    }

    test("an English text is broken at its spaces, a word longer than a line inside it") {
        assertEquals(lines(110, "The key that starts"), Seq("The key", "that starts"))
        assertEquals(lines(40, "a abcdefghij"), Seq("a ab", "cdef", "ghij"))
        assertEquals(lines(0, "ab"), Seq("a", "b"))
        assertEquals(lines(100, ""), Seq(""))
    }
}
