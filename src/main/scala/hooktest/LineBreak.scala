package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import scala.collection.mutable

// The lines of a text broken between its phrases: java.text.BreakIterator breaks a Japanese text
// between any characters (e.g. inside a word of katakana). Not at the start of a line: the marks
// that end a phrase (、。), the small kana, the long vowel; not at its end: an opening parenthesis.
private[hooktest] object LineBreak {
    private val NO_START = "、。，．,.)）」』ー・ぁぃぅぇぉっゃゅょゎァィゥェォッャュョヮ!?！？:：;；%％"
    private val NO_END = "(（「『"

    private def isHiragana(c: Char) = c >= 'ぁ' && c <= 'ゟ'
    private def isKatakana(c: Char) = (c >= '゠' && c <= 'ヿ') || (c >= 'ㇰ' && c <= 'ㇿ')
    private def isKanji(c: Char) = (c >= '一' && c <= '\u9fff') || (c >= '㐀' && c <= '\u4dbf') || c == '々'

    // Japanese (and the full width forms): no spaces between its words
    private def isJapanese(c: Char) =
        isHiragana(c) || isKatakana(c) || isKanji(c) || (c >= '\u3000' && c <= '\u303f') || (c >= '\uff00' && c <= '\uffef')

    private def allowed(a: Char, b: Char) = !NO_START.contains(b) && !NO_END.contains(a)

    // Whether a line may break between a and b at the end of a phrase: after a space, after 、 or 。,
    // after the hiragana that ends a Japanese phrase (its particle or its inflection) before the
    // kanji or katakana of the next, before a parenthesis after Japanese
    private def phraseBreak(a: Char, b: Char): Boolean =
        allowed(a, b) &&
            (a == ' ' || a == '、' || a == '。' || (isHiragana(a) && (isKanji(b) || isKatakana(b))) ||
                ((b == '(' || b == '（' || b == '「') && isJapanese(a)))

    // Whether a line may break between a and b inside a phrase longer than a line: not inside a word
    // of a language with spaces
    private def charBreak(a: Char, b: Char): Boolean =
        allowed(a, b) && (a == ' ' || isJapanese(a) || isJapanese(b))

    // The parts of s that a line may end after (breakAt: between two characters)
    private def pieces(s: String, breakAt: (Char, Char) => Boolean): Seq[String] = {
        val ends = (1 until s.length).filter(i => breakAt(s(i - 1), s(i))) :+ s.length
        (0 +: ends).zip(ends).map { case (from, to) => s.substring(from, to) }.filter(_.nonEmpty)
    }

    // The lines of a paragraph (no line break) at most width wide (measure: the width of a text),
    // broken between phrases (phraseBreak); a phrase longer than a line inside it (charBreak); a word
    // longer than a line (e.g. a path) between any characters. The spaces at the end of a line dropped.
    def breakLines(measure: String => Int, width: Int, paragraph: String): Seq[String] = {
        def fits(s: String) = measure(s.stripTrailing()) <= width
        // How a piece wider than a line is broken, in turn
        val inside = Seq[String => Seq[String]](pieces(_, charBreak), _.map(_.toString))

        val lines = mutable.ArrayBuffer.empty[String]
        var line = ""
        def add(piece: String, finer: Seq[String => Seq[String]]): Unit =
            if (fits(line + piece)) line += piece
            else if (finer.nonEmpty && !fits(piece)) finer.head(piece).foreach(add(_, finer.tail))
            else {
                if (line.nonEmpty) lines += line.stripTrailing()
                line = piece
            }

        if (fits(paragraph)) Seq(paragraph)
        else {
            pieces(paragraph, phraseBreak).foreach(add(_, inside))
            lines += line.stripTrailing()
            lines.toSeq
        }
    }
}
