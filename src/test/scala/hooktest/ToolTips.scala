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

object ToolTips {
    private val MODE = "ToolTipManager.enableToolTipMode"

    private def onEdt[A](f: => A): A = {
        var res: Option[scala.util.Try[A]] = None
        SwingUtilities.invokeAndWait(() => res = Some(scala.util.Try(f)))
        res.get.get
    }

    // The tooltip of c (in w) is shown, and not any more after act (run on the event dispatch thread)
    def assertEnds(w: Window, c: JComponent)(act: => Unit): Unit = {
        val tips = ToolTipManager.sharedInstance
        @volatile var shown = false
        val factory = onEdt(PopupFactory.getSharedInstance)
        val delay = tips.getInitialDelay
        try {
            onEdt {
                PopupFactory.setSharedInstance(new PopupFactory {
                    override def getPopup(owner: Component, contents: Component, x: Int, y: Int): Popup = new Popup {
                        override def show(): Unit = shown = true
                        override def hide(): Unit = shown = false
                    }
                })
                // Also with no window of the tests active
                UIManager.put(MODE, "allWindows")
                tips.setInitialDelay(0)
                w.setFocusableWindowState(false)
                w.setLocation(-20000, -20000)
                w.setVisible(true)
                for (id <- Seq(MouseEvent.MOUSE_ENTERED, MouseEvent.MOUSE_MOVED))
                    c.dispatchEvent(new MouseEvent(c, id, System.currentTimeMillis, 0, 2, 2, 0, false))
            }
            val until = System.nanoTime() + 5_000_000_000L
            while (!shown && System.nanoTime() < until) Thread.sleep(10)
            assert(shown, "no tooltip")
            onEdt(act)
            assert(!shown, "the tooltip stays")
        }
        finally onEdt {
            tips.setEnabled(false)
            tips.setEnabled(true)
            tips.setInitialDelay(delay)
            UIManager.put(MODE, null)
            PopupFactory.setSharedInstance(factory)
            w.setVisible(false)
        }
    }
}
