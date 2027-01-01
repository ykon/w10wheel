package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.awt.{ Component, Container }
import javax.swing.{ JOptionPane, SwingUtilities, UIManager }

import com.formdev.flatlaf.FlatLightLaf

import scala.collection.mutable.ListBuffer

import Harness._

// The dialog of the devices (DeviceDialog) in the tests, not shown: its windows are made, laid out, and
// never on the screen. The tests run on their own thread, what they do in the dialog on the Swing thread.
object DeviceDialogs {
    val COMMON = "Common mapping"
    val APPLY_TEXT = "Click Apply to save and activate changes"
    val NOT_SAVED = "The changes could not be saved to the settings file"
    val NOT_READ = "The settings file could not be read: the devices cannot be changed"

    // Its exception thrown again here
    def onEdt[A](f: => A): A = {
        var res: Option[A] = None
        try SwingUtilities.invokeAndWait(() => res = Some(f))
        catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
        res.get
    }

    def all(c: Component): Seq[Component] = c match {
        case parent: Container => c +: parent.getComponents.toSeq.flatMap(all)
        case _ => Seq(c)
    }

    // The look and feel of the program while f runs
    def withFlatLaf(f: => Unit): Unit = {
        val before = UIManager.getLookAndFeel
        onEdt(FlatLightLaf.setup())
        try f finally onEdt(UIManager.setLookAndFeel(before))
    }

    // The boxes shown while test runs (their messages), each answered by answer (its first button, or its
    // last one: Cancel)
    def withBoxes(answer: => Boolean = false)(test: ListBuffer[String] => Unit): Unit = {
        val shown = ListBuffer.empty[String]
        val show = Dialog.showPane
        Dialog.showPane = (_, pane: JOptionPane, _) => {
            shown += pane.getMessage.toString
            pane.setValue(if (answer) pane.getOptions.head else pane.getOptions.last)
        }
        try test(shown) finally Dialog.showPane = show
    }

    final class Driver(val d: DeviceDialog) {
        import d.ForTests as t

        // Until what has changed is shown (a little later)
        def pump(): Unit = {
            val limit = System.nanoTime + 5000 * 1000000L
            var quiet = 0
            while (quiet < 3) {
                onEdt(())
                if (onEdt(t.isRefreshPending)) quiet = 0 else quiet += 1
                if (System.nanoTime > limit) throw new IllegalStateException("the dialog is refreshed without end")
                Thread.sleep(3)
            }
            onEdt(d.frame.validate())
        }

        private def act(f: => Unit): Unit = {
            onEdt(f)
            pump()
        }

        def open(): Unit = act(t.open())
        def close(): Unit = act(t.close())
        def refresh(): Unit = act(d.refreshLater())
        def showLoaded(): Unit = act(d.showLoaded())
        def selectTab(tab: DeviceDialog.Tab): Unit = act(t.selectTab(tab))
        def selectedTab: DeviceDialog.Tab = onEdt(t.selectedTab)

        // The second tab
        def devices: Seq[String] = onEdt(t.deviceTexts)
        def rows: Seq[String] = onEdt(t.comboTexts.map(_.trim))
        def deviceTip: Option[String] = onEdt(t.deviceTip)
        def selectCommon(): Unit = act(t.selectDevice(None))
        def select(id: String): Unit = act(t.selectDevice(Some(id)))
        def selected: Option[String] = onEdt(t.selectedDevice)
        def choose(choice: Remap.Choice): Unit = act(t.selectChoice(choice))
        // None: the box of the choice not shown (the common mapping)
        def choice: Option[Remap.Choice] = onEdt(t.shownChoice)
        def set(button: Int, target: Remap.Target): Unit = act(t.select(button, target))
        def clear(): Unit = act(t.clear())
        def setEnabled(b: Boolean): Unit = act(t.setEnabled(b))
        def apply(): Boolean = {
            val res = onEdt(t.apply())
            pump()
            res
        }
        def areRowsEnabled: Boolean = onEdt(t.combosEnabled.forall(identity))
        def isClearEnabled: Boolean = onEdt(t.clearEnabled)
        def isChoiceEnabled: Boolean = onEdt(t.mappingComboEnabled)
        // The user closing it: asked about the changes
        def requestClose(): Unit =
            act(d.frame.dispatchEvent(new java.awt.event.WindowEvent(d.frame, java.awt.event.WindowEvent.WINDOW_CLOSING)))
        def isEnabledSelected: Boolean = onEdt(t.enabledCheckSelected)
        def isEnabledEnabled: Boolean = onEdt(t.enabledCheckEnabled)
        def applyEnabled: Boolean = onEdt(t.applyEnabled)
        def isDirty: Boolean = onEdt(t.isDirty)
        def status: String = onEdt(t.statusText)
        def statusTip: Option[String] = onEdt(t.statusTip)
        def lastUsed: String = onEdt(t.lastUsedText)
        def width: Int = onEdt(d.frame.getWidth)

        // The first tab
        private def list = t.list.ForTests
        def ids: Seq[String] = onEdt(list.ids)
        // The texts of the rows (name, ID, state), and their switches
        def listed: Seq[(List[String], Boolean)] =
            onEdt(list.ids.map(id => (List(list.nameOf(id), list.detailOf(id), list.stateOf(id)).filter(_.nonEmpty),
                                      list.switchOf(id).isSelected)))
        def switches: Seq[Boolean] = listed.map(_._2)
        def flip(id: String): Unit = act(list.switchOf(id).doClick(0))
        def switchEnabled(id: String): Boolean = onEdt(list.switchOf(id).isEnabled)
        def removeEnabled(id: String): Option[Boolean] = onEdt(list.removeButtonOf(id).map(_.isEnabled))
        def hasRemoveButton(id: String): Boolean = onEdt(list.removeButtonOf(id).isDefined)
        def remove(id: String): Unit = act(list.removeButtonOf(id).get.doClick(0))
        def cardOf(id: String): Component = onEdt(list.cardFor(id))
        def listStatus: String = onEdt(t.listStatusText)
    }

    def withDialog(tab: DeviceDialog.Tab = DeviceDialog.Tab.Remapping, lang: String = DataID.English,
                   conv: Option[String => String] = None)(test: Driver => Unit): Unit = withFlatLaf {
        val d = onEdt(new DeviceDialog(conv.getOrElse(Locale.convLang(lang, _)), Locale.convRemapTarget(lang, _),
                                       () => Host.isAdmin(), _ => (), () => false,
                                       setScroll = (id, b) => {
                                           Context.ForTests.setDeviceScroll(id, b)
                                           Settings.store()
                                       }))
        run(d, tab)(test)
        onEdt(d.frame.dispose())
    }

    def run(d: DeviceDialog, tab: DeviceDialog.Tab)(test: Driver => Unit): Unit = {
        val driver = new Driver(d)
        onEdt(d.ForTests.selectTab(tab))
        try {
            driver.open()
            test(driver)
        }
        finally driver.close()
    }

    // An input of a device received (a move by a count), shown
    def moveOf(d: Driver, device: Long): Unit = {
        queueRaw(rawOf(device, 0, 1, 1), 1000)
        deliverRaw()
        d.pump()
    }
}
