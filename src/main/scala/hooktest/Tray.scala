package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.awt.{ Font, Image, MouseInfo, SystemTray, TrayIcon }
import java.awt.event.{ MouseAdapter, MouseEvent => AwtMouseEvent }
import java.awt.image.BaseMultiResolutionImage
import javax.imageio.ImageIO
import javax.swing._
import javax.swing.event.{ PopupMenuEvent, PopupMenuListener }

import scala.jdk.CollectionConverters._

// The icon in the tray (AWT) and its menu (Swing, in the look and feel of the settings dialog):
// Settings..., Device Settings..., Properties (their submenu), Pause (also switched by a double click on the icon, as in
// W10Wheel.NET), About and Exit. On the Swing thread; update and retext can be called from any
// thread.
object Tray {
    private val logger = Logger.getLogger()
    private lazy val convLang: String => String = Context.convLang

    private def readImage(name: String): Image =
        ImageIO.read(getClass.getResource(s"/icons/$name"))

    // The sizes of the icon files: the tray takes the one for the scale of the display (16 at 100%,
    // 24 at 150%...), not 16 scaled up
    private val TRAY_SIZES = Seq(16, 20, 24, 28, 32, 36, 40, 48)
    private val APP_SIZES = Seq(16, 20, 24, 32, 40, 48, 64, 128, 256)

    private def multiResolution(prefix: String, sizes: Seq[Int]): Image = {
        val images = sizes.map(s => readImage(s"$prefix-$s.png"))
        new BaseMultiResolutionImage(images*)
    }

    // Made once: a new image for every switch of Pause would not be released
    private lazy val iconRun = multiResolution("TrayIcon-Run", TRAY_SIZES)
    private lazy val iconStop = multiResolution("TrayIcon-Stop", TRAY_SIZES)

    // The icon of the windows (the taskbar and Alt+Tab take the size they need)
    lazy val appIcons: java.util.List[Image] =
        APP_SIZES.map(s => readImage(s"AppIcon-$s.png")).asJava

    def appIcon(size: Int): Image =
        readImage(s"AppIcon-${APP_SIZES.find(_ >= size).getOrElse(APP_SIZES.last)}.png")

    private var trayIcon: TrayIcon = null
    private var menu: JPopupMenu = null
    // The menu is shown from a window of its own (the tray icon is not a component): hidden with it
    private var invoker: JDialog = null
    private var pauseItem: JCheckBoxMenuItem = null
    private var settingsItem: JMenuItem = null
    private var propertiesItem: JMenu = null
    private var aboutItem: JMenuItem = null

    // The English texts of the items (retext)
    private val items = scala.collection.mutable.ArrayBuffer.empty[(JMenuItem, String)]

    // With the name of the selected properties if not Default (e.g. "W10Wheel - 実行中 (Left)"), at
    // most 127 characters (as W10Wheel.NET: the tip of the tray is cut above)
    private def getTrayText(pause: Boolean): String = {
        val text = s"${Context.PROGRAM_NAME} - ${convLang(if (pause) "Stopped" else "Runnable")}"
        val name = Context.getSelectedProperties
        val full = if (name == Properties.DEFAULT_DEF) text else s"$text ($name)"
        if (full.length > 127) full.substring(0, 124) + "..." else full
    }

    private def menuItem(engText: String, action: () => Unit): JMenuItem = {
        val item = new JMenuItem(convLang(engText))
        item.addActionListener(_ => action())
        items += ((item, engText))
        item
    }

    // The items of the submenu of the properties, those selected checked: made again each time the
    // menu opens (the files may have been added or deleted). Not shown while there is only Default to
    // choose. Only Default is translated: the names are the user's.
    private def updateProperties(): Unit = {
        val names = Context.propertiesNames
        val selected = Context.getSelectedProperties
        propertiesItem.removeAll()
        names.foreach(name => {
            val item = PlainText.of(new JCheckBoxMenuItem())
            item.setText(Context.shownPropertiesName(name))
            item.setSelected(name == selected)
            // Once the menu has closed: a question may be shown until it is answered
            item.addActionListener(_ => SwingUtilities.invokeLater(() => Context.switchPropertiesTo(name)))
            propertiesItem.add(item)
        })
        propertiesItem.setVisible(names != Seq(Properties.DEFAULT_DEF) || selected != Properties.DEFAULT_DEF)
        propertiesItem.setEnabled(!Context.isSwitchBlocked)
    }

    // Before the menu opens
    private[hooktest] def updateMenu(): Unit = {
        pauseItem.setSelected(Context.isPaused)
        updateProperties()
        // Not opened during a question or an error of a switch, or the error of a load: they have no
        // owner if the settings dialog is not shown, and a setting could be changed meanwhile
        settingsItem.setEnabled(!Context.isSwitchHeld)
        aboutItem.setEnabled(!Context.isSwitchHeld)
    }

    private[hooktest] def createMenu(): JPopupMenu = {
        val m = new JPopupMenu()
        items.clear()

        // In bold: the main item of the menu
        settingsItem = menuItem("Settings...", () => Context.showSettingsDialog())
        settingsItem.setFont(settingsItem.getFont.deriveFont(Font.BOLD))
        m.add(settingsItem)
        m.add(menuItem("Device Settings...", () => Context.showDeviceDialog()))

        propertiesItem = new JMenu(convLang("Properties"))
        items += ((propertiesItem, "Properties"))
        m.add(propertiesItem)

        // Pause (also the command --sendPause): not stored, as in W10Wheel.NET
        pauseItem = new JCheckBoxMenuItem(convLang("Pause"))
        pauseItem.addActionListener(_ => {
            val b = pauseItem.isSelected
            HookThread.post(() => Context.setPaused(b))
        })
        items += ((pauseItem, "Pause"))
        m.add(pauseItem)
        m.addSeparator()

        aboutItem = menuItem("About", () => Context.showAbout())
        m.add(aboutItem)
        m.add(menuItem("Exit", () => Context.exitAction()))

        m.addPopupMenuListener(new PopupMenuListener {
            def popupMenuWillBecomeVisible(e: PopupMenuEvent): Unit = ()
            def popupMenuWillBecomeInvisible(e: PopupMenuEvent): Unit = invoker.setVisible(false)
            def popupMenuCanceled(e: PopupMenuEvent): Unit = ()
        })
        m
    }

    private def createInvoker(): JDialog = {
        val d = new JDialog()
        d.setUndecorated(true)
        d.setType(java.awt.Window.Type.UTILITY)
        d.setAlwaysOnTop(true)
        d.setSize(1, 1)
        d
    }

    // At the cursor (where the icon was clicked), kept in the screen by the menu (above the taskbar)
    private def showMenu(): Unit = {
        val pt = Option(MouseInfo.getPointerInfo).map(_.getLocation).getOrElse(new java.awt.Point(0, 0))
        updateMenu()
        invoker.setLocation(pt.x, pt.y)
        invoker.setVisible(true)
        // Activated: the menu is closed by a click outside it (the dialog deactivated)
        invoker.toFront()
        menu.show(invoker, 0, 0)
    }

    // At startup, on the Swing thread
    def setup(): Unit = {
        if (!SystemTray.isSupported) {
            logger.warn("SystemTray is not supported")
            return
        }

        menu = createMenu()
        invoker = createInvoker()

        // Closed when another window is activated (e.g. a click on the taskbar)
        invoker.addWindowFocusListener(new java.awt.event.WindowFocusListener {
            def windowGainedFocus(e: java.awt.event.WindowEvent): Unit = ()
            def windowLostFocus(e: java.awt.event.WindowEvent): Unit = menu.setVisible(false)
        })

        val pause = Context.isPaused
        trayIcon = new TrayIcon(if (pause) iconStop else iconRun, getTrayText(pause))
        trayIcon.setImageAutoSize(true)
        trayIcon.addMouseListener(new MouseAdapter {
            // The menu where Windows shows the menus of the tray icons: at the release of the right
            // button (the popup trigger on Windows)
            override def mouseReleased(e: AwtMouseEvent): Unit = {
                if (e.isPopupTrigger) showMenu()
            }

            // A double click of the left button switches Pause (ActionEvent is also raised by the
            // keyboard: Enter on the icon, without a button)
            override def mouseClicked(e: AwtMouseEvent): Unit = {
                if (e.getButton == AwtMouseEvent.BUTTON1 && e.getClickCount == 2)
                    HookThread.post(() => Context.togglePaused())
            }
        })

        try {
            SystemTray.getSystemTray.add(trayIcon)
        }
        catch {
            case e: Exception => logger.warn(s"TrayIcon: $e")
        }

        // The menu is not in a window while it is hidden: FlatLaf.updateUI does not update it
        Theme.addListener(() => {
            SwingUtilities.updateComponentTreeUI(menu)
            items.find(_._2 == "Settings...").foreach { case (item, _) =>
                item.setFont(UIManager.getFont("MenuItem.font").deriveFont(Font.BOLD))
            }
        })
    }

    // At exit (on the Swing thread): the icon would remain in the tray
    def remove(): Unit = {
        if (trayIcon != null) {
            SystemTray.getSystemTray.remove(trayIcon)
            trayIcon = null
        }
        if (menu != null) menu.setVisible(false)
        if (invoker != null) invoker.dispose()
    }

    private def later(f: () => Unit): Unit =
        SwingUtilities.invokeLater(() => if (trayIcon != null) f())

    // Pause has been switched, or the properties (their name in the tip): from any thread
    def update(): Unit = later(() => {
        val pause = Context.isPaused
        trayIcon.setImage(if (pause) iconStop else iconRun)
        trayIcon.setToolTip(getTrayText(pause))
        pauseItem.setSelected(pause)
    })

    private[hooktest] def retextMenu(): Unit =
        items.foreach { case (item, engText) => item.setText(convLang(engText)) }

    // The language has changed: from any thread
    def retext(): Unit = later(() => {
        retextMenu()
        trayIcon.setToolTip(getTrayText(Context.isPaused))
    })
}
