package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// For the tests of the dialogs: a tooltip shown by Swing (ToolTipManager), as by the mouse over a
// component. The window is shown outside the screen without the focus, the popup only noted.

import java.awt.{ Component, Window }
import java.awt.event.MouseEvent
import javax.swing.{ JComponent, Popup, PopupFactory, SwingUtilities, ToolTipManager, UIManager }

object ToolTips extends munit.Assertions {
    private val MODE = "ToolTipManager.enableToolTipMode"

    private def onEdt[A](f: => A): A = {
        var res: Option[scala.util.Try[A]] = None
        SwingUtilities.invokeAndWait(() => res = Some(scala.util.Try(f)))
        res.get.get
    }

    // The tooltip of c (in w) is shown, and not any more after act (run on the event dispatch thread)
    def assertEnds(w: Window, c: JComponent)(act: => Unit): Unit =
        withPopups(w, delay = 0) { popups =>
            onEdt(moveOver(c))
            val until = System.nanoTime() + 5_000_000_000L
            while (!popups.shown && System.nanoTime() < until) Thread.sleep(10)
            assert(popups.shown, "no tooltip")
            onEdt(act)
            assert(!popups.shown, "the tooltip stays")
        }

    // The tooltip of c (in w) is not shown if act is run before its time
    def assertNotShownAfter(w: Window, c: JComponent)(act: => Unit): Unit =
        withPopups(w, delay = 200) { popups =>
            // At once: before the timer of the tooltip in any case
            onEdt {
                moveOver(c)
                act
            }
            Thread.sleep(500)
            assertEquals(onEdt(popups.count), 0, "the tooltip is shown later")
        }

    private final class Popups extends PopupFactory {
        @volatile var shown = false
        @volatile var count = 0

        override def getPopup(owner: Component, contents: Component, x: Int, y: Int): Popup = new Popup {
            override def show(): Unit = {
                shown = true
                count += 1
            }
            override def hide(): Unit = shown = false
        }
    }

    private def moveOver(c: JComponent): Unit =
        for (id <- Seq(MouseEvent.MOUSE_ENTERED, MouseEvent.MOUSE_MOVED))
            c.dispatchEvent(new MouseEvent(c, id, System.currentTimeMillis, 0, 2, 2, 0, false))

    private def withPopups(w: Window, delay: Int)(test: Popups => Unit): Unit = {
        val tips = ToolTipManager.sharedInstance
        val factory = onEdt(PopupFactory.getSharedInstance)
        val delayBefore = tips.getInitialDelay
        val popups = new Popups
        try {
            onEdt {
                PopupFactory.setSharedInstance(popups)
                // Also with no window of the tests active
                UIManager.put(MODE, "allWindows")
                tips.setInitialDelay(delay)
                w.setFocusableWindowState(false)
                w.setLocation(-20000, -20000)
                w.setVisible(true)
            }
            // What showing it has left for later (e.g. its layout, which may end a tooltip)
            onEdt(())
            test(popups)
        }
        finally onEdt {
            hideToolTip()
            tips.setInitialDelay(delayBefore)
            UIManager.put(MODE, null)
            PopupFactory.setSharedInstance(factory)
            w.setVisible(false)
        }
    }
}
