package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import javax.swing.JFrame

import com.sun.jna.Native
import com.sun.jna.platform.win32.{ User32, WinUser }
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinUser.GUITHREADINFO

// The window of the settings dialog and of the dialog of the devices: whether something is being done in
// it can be asked from any thread
class DialogFrame extends JFrame {
    private val u32 = User32.INSTANCE
    // The window for Windows, null while it has none
    @volatile private var hwnd: HWND = null

    override def addNotify(): Unit = {
        super.addNotify()
        hwnd = new HWND(Native.getWindowPointer(this))
    }

    override def removeNotify(): Unit = {
        hwnd = null
        super.removeNotify()
    }

    // Whether another window is open over the dialog (a question, an error, the choice of a file...:
    // Windows has the dialog disabled then, not Swing), or a mouse button is held in it (it has
    // captured the mouse, e.g. the drag of a slider, a button of a number). Not a list open (e.g. that
    // of the languages: a window of its own). Any thread: does not wait for the Swing thread.
    def isBusy: Boolean = {
        val h = hwnd
        h != null && (!u32.IsWindowEnabled(h) || isMouseHeld(h))
    }

    // GetCapture tells only of the thread that calls it: the window is of another (that of AWT)
    private def isMouseHeld(h: HWND): Boolean = {
        val info = new GUITHREADINFO
        info.cbSize = info.size
        u32.GetGUIThreadInfo(u32.GetWindowThreadProcessId(h, null), info) &&
        info.hwndCapture != null && u32.GetAncestor(info.hwndCapture, WinUser.GA_ROOT) == h
    }

    // What is open over the dialog (e.g. a question) brought to the front. On the Swing thread.
    def showPopup(): Unit =
        getOwnedWindows.filter(w => w.isShowing && w.isInstanceOf[java.awt.Dialog]).lastOption.foreach(_.toFront())
}
