package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The keys typed in the list of the excluded programs (SearchedList): searched by the texts shown

import java.awt.event.KeyEvent
import javax.swing.DefaultListModel

class SearchedListSuite extends munit.FunSuite {
    private def listOf(texts: String*): SearchedList = {
        val model = new DefaultListModel[ListRow]()
        texts.foreach(t => model.addElement(ListRow("aumid:" + t, t, found = true)))
        new SearchedList(model)
    }

    private def typeKey(list: SearchedList, c: Char, when: Long): Unit =
        list.processKeyEvent(new KeyEvent(list, KeyEvent.KEY_TYPED, when, 0, KeyEvent.VK_UNDEFINED, c))

    private def press(list: SearchedList, code: Int, when: Long): Unit =
        list.processKeyEvent(new KeyEvent(list, KeyEvent.KEY_PRESSED, when, 0, code, KeyEvent.CHAR_UNDEFINED))

    test("the texts shown are searched, not the items") {
        val list = listOf("Calculator (x)", "Notepad (y)")
        typeKey(list, 'n', 1000)
        assertEquals(list.getSelectedIndex, 1)
        // A key later than a second: a new search
        typeKey(list, 'a', 3000)
        assertEquals(list.getSelectedIndex, 1)
    }

    test("the keys typed within a second are a prefix") {
        val list = listOf("Notepad", "Note", "Nothing", "Number")
        typeKey(list, 'N', 1000)
        typeKey(list, 'u', 1100)
        assertEquals(list.getSelectedIndex, 3)
        typeKey(list, 'N', 3000)
        typeKey(list, 'o', 3100)
        typeKey(list, 't', 3200)
        typeKey(list, 'h', 3300)
        assertEquals(list.getSelectedIndex, 2)
    }

    test("no item starts with the keys typed: the last key alone is searched") {
        val list = listOf("Calculator", "Notepad")
        typeKey(list, 'N', 1000)
        assertEquals(list.getSelectedIndex, 1)
        typeKey(list, 'C', 1100)
        assertEquals(list.getSelectedIndex, 0)
        // The search goes on from that key
        typeKey(list, 'a', 1200)
        assertEquals(list.getSelectedIndex, 0)
    }

    test("the same key again selects its next item") {
        val list = listOf("Alpha", "Beta", "Apple", "Avocado")
        typeKey(list, 'a', 1000)
        assertEquals(list.getSelectedIndex, 0)
        typeKey(list, 'A', 1100)
        assertEquals(list.getSelectedIndex, 2)
        typeKey(list, 'a', 1200)
        assertEquals(list.getSelectedIndex, 3)
        typeKey(list, 'a', 1300)
        assertEquals(list.getSelectedIndex, 0)
    }

    test("Space is searched only in a search, which a move of the caret ends") {
        val list = listOf("Microsoft Edge", "Microsoft.Photos", "Mery")
        typeKey(list, 'M', 1000)
        typeKey(list, 'i', 1100)
        typeKey(list, 'c', 1150)
        typeKey(list, 'r', 1200)
        typeKey(list, 'o', 1250)
        typeKey(list, 's', 1300)
        typeKey(list, 'o', 1350)
        typeKey(list, 'f', 1400)
        typeKey(list, 't', 1450)
        typeKey(list, '.', 1500)
        assertEquals(list.getSelectedIndex, 1)
        typeKey(list, 'M', 3000)
        typeKey(list, 'i', 3100)
        press(list, KeyEvent.VK_DOWN, 3150)
        list.setSelectedIndex(2)
        // Not a search (ended by the arrow key): the selection is left to Space
        typeKey(list, ' ', 3200)
        assertEquals(list.getSelectedIndex, 2)
    }

    test("Space pressed in a search is consumed, not the selection of the caret's item") {
        val list = listOf("Calculator", "Notepad")
        def pressSpace(when: Long): Unit =
            list.processKeyEvent(new KeyEvent(list, KeyEvent.KEY_PRESSED, when, 0, KeyEvent.VK_SPACE, ' '))
        typeKey(list, 'N', 1000)
        // The caret on an item not selected (as after a key that found none)
        list.getSelectionModel.asInstanceOf[javax.swing.DefaultListSelectionModel].moveLeadSelectionIndex(0)
        pressSpace(1100)
        assertEquals(list.getSelectedIndices.toSeq, Seq(1))
        // Out of a search: the list adds the caret's item
        pressSpace(3000)
        assertEquals(list.getSelectedIndices.toSeq, Seq(0, 1))
    }
}
