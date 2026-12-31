package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import javax.swing.{ JComponent, SwingUtilities, ToolTipManager, UIManager }

import scala.jdk.CollectionConverters._

import com.formdev.flatlaf.{ FlatClientProperties, FlatDarkLaf, FlatLaf, FlatLightLaf }
import com.sun.jna.platform.win32.{ Advapi32, Advapi32Util, Kernel32, WinBase, WinError, WinNT, WinReg }

// The look and feel of the UI (FlatLaf): light or dark as the apps of Windows are (Settings >
// Personalization > Colors > "Choose your default app mode"), followed when it is changed: the
// value is watched in the registry (watch). Not WM_SETTINGCHANGE "ImmersiveColorSet": running as
// administrator, W10Wheel did not get it (sent by programs not running as administrator).
object Theme {
    private val logger = Logger.getLogger()

    private val PERSONALIZE = "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize"

    // Light if it cannot be read (e.g. Windows 10 before 1809)
    private def isWindowsDark: Boolean = {
        try {
            Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, PERSONALIZE, "AppsUseLightTheme") &&
            Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, PERSONALIZE, "AppsUseLightTheme") == 0
        }
        catch {
            case e: Exception =>
                logger.debug(s"AppsUseLightTheme: $e")
                false
        }
    }

    @volatile private var initialized = false
    private var dark = false

    // Called after the look and feel has changed (on the Swing thread): for the components that are
    // not in a window (e.g. the menu of the tray icon while it is hidden)
    private var listeners = List.empty[() => Unit]

    def isDark: Boolean = dark

    def addListener(f: () => Unit): Unit = {
        listeners = listeners :+ f
    }

    // The dark theme in the colors of Windows 11 (its settings): the colors of FlatDarkLaf, lighter
    // and bluish, are made from its background. The menus are lighter than the windows, as those of
    // Windows (FlatDarkLaf makes them darker: almost black from this background), and the tool tips
    // as the menus (with a border: they are shown on the cards, of about the same color). The
    // disabled texts are darker than those of FlatDarkLaf (#a6a6a6: lighter than the explanations
    // of the settings enabled, on this background), as readable as they are on its own.
    private[hooktest] def darkLaf: FlatLaf = {
        val laf = new FlatDarkLaf
        laf.setExtraDefaults(java.util.Map.of(
            "@background", "#202020",
            "@menuBackground", "#2c2c2c",
            "@disabledForeground", "#848484",
            "ToolTip.background", "@menuBackground",
            "ToolTip.border", "4,6,4,6,$PopupMenu.borderColor"))
        laf
    }

    // The style class of the texts as large as the font of Windows (setSmall)
    private val SMALL = "w10wheelSmall"

    // The sizes of the texts and of the controls, in both themes.
    // The texts as large as in the settings of Windows: the names, the controls and the lists larger
    // than the font of Windows (14, not 12), the explanations and the notes (setSmall) as large as it,
    // and the menu and the tool tips too. Not defaultFont made larger: FlatLaf takes its scale from it,
    // and all the margins would be larger (1.25).
    // The buttons and the boxes higher than those of FlatLaf (22), easier to click: 34 and 30.
    private[hooktest] val sizes: java.util.Map[String, String] = {
        val larger = Seq("Button", "CheckBox", "ComboBox", "FormattedTextField", "Label", "List", "RadioButton", "TabbedPane",
                         "Spinner", "Table", "TableHeader", "TextField").map(c => s"$c.font" -> "117%")
        (larger ++ Seq(
            s"[style].$SMALL" -> "font: $defaultFont",
            "Button.margin" -> "6,14,6,14",
            "ComboBox.padding" -> "4,6,4,6",
            "Spinner.padding" -> "4,6,4,6",
            "TextField.margin" -> "4,6,4,6")).toMap.asJava
    }

    // An explanation or a note: smaller than the names and the controls (see sizes)
    def setSmall(c: JComponent): Unit =
        c.putClientProperty(FlatClientProperties.STYLE_CLASS, SMALL)

    private def install(d: Boolean): Unit = {
        dark = d
        FlatLaf.setup(if (d) darkLaf else new FlatLightLaf)
    }

    // Once, before any Swing component is made (the first dialog or the tray icon). Any thread.
    def setup(): Unit = synchronized {
        if (!initialized) {
            // The settings shown on the UI are read from other threads (volatile): the components
            // are made on the Swing thread only
            val d = isWindowsDark
            val run: Runnable = () => {
                try {
                    FlatLaf.setGlobalExtraDefaults(sizes)
                    install(d)
                }
                catch {
                    case e: Exception => logger.warn(s"Theme: $e")
                }
                // The explanations of the settings are long: shown longer than the default (4 s)
                ToolTipManager.sharedInstance.setDismissDelay(20000)
            }
            if (SwingUtilities.isEventDispatchThread) run.run() else SwingUtilities.invokeAndWait(run)
            initialized = true
        }
    }

    // Watches the key of the mode of the apps on a thread of its own: started once, after setup.
    // Not if the key cannot be opened (the mode is not followed then).
    //
    // The watch is set again before the mode is read, and the change waited for after: a value
    // written while the mode is read (e.g. AppsUseLightTheme written just after
    // SystemUsesLightTheme, which ended the wait) signals the event, it is not missed. (A synchronous
    // wait ends the watch when it returns: a value written before the next would be missed.) The
    // mode is also read once at first: a change since setup is followed.
    def watch(): Unit = {
        val t = new Thread(() => {
            val ref = new WinReg.HKEYByReference()
            val opened = Advapi32.INSTANCE.RegOpenKeyEx(WinReg.HKEY_CURRENT_USER, PERSONALIZE, 0,
                                                         WinNT.KEY_NOTIFY | WinNT.KEY_READ, ref)
            if (opened != WinError.ERROR_SUCCESS)
                logger.warn(s"Theme.watch: RegOpenKeyEx: $opened")
            else {
                // Auto-reset: reset when the wait returns
                val event = Kernel32.INSTANCE.CreateEvent(null, false, false, null)
                try {
                    // The error as JNA saved it right after the call (GetLastError called
                    // through JNA could get that of another call)
                    if (event == null)
                        logger.warn(s"Theme.watch: CreateEvent: ${com.sun.jna.Native.getLastError()}")
                    else {
                        var res = WinError.ERROR_SUCCESS
                        var waiting = true
                        while (waiting) {
                            res = Advapi32.INSTANCE.RegNotifyChangeKeyValue(ref.getValue, false,
                                      WinNT.REG_NOTIFY_CHANGE_LAST_SET, event, true)
                            if (res != WinError.ERROR_SUCCESS) {
                                logger.warn(s"Theme.watch: RegNotifyChangeKeyValue: $res")
                                waiting = false
                            }
                            else {
                                windowsThemeChanged()
                                val w = Kernel32.INSTANCE.WaitForSingleObject(event, WinBase.INFINITE)
                                if (w != WinBase.WAIT_OBJECT_0) {
                                    logger.warn(s"Theme.watch: WaitForSingleObject: $w")
                                    waiting = false
                                }
                            }
                        }
                    }
                }
                finally {
                    if (event != null) Kernel32.INSTANCE.CloseHandle(event)
                    Advapi32.INSTANCE.RegCloseKey(ref.getValue)
                }
            }
        }, "W10Wheel theme watcher")
        t.setDaemon(true)
        t.start()
    }

    // A value of the key of the mode of the apps may have changed (from the watcher, watch): the look
    // and feel changed if the mode has, and the windows updated
    private def windowsThemeChanged(): Unit = {
        if (initialized) {
            val d = isWindowsDark
            SwingUtilities.invokeLater(() => {
                if (d != dark) {
                    logger.debug(s"Theme changed: dark = $d")
                    try {
                        install(d)
                        FlatLaf.updateUI()
                        listeners.foreach(f => f())
                    }
                    catch {
                        case e: Exception => logger.warn(s"Theme: $e")
                    }
                }
            })
        }
    }

    // A color of the look and feel, or the fallback if it has none
    def color(key: String, fallback: java.awt.Color): java.awt.Color =
        Option(UIManager.getColor(key)).getOrElse(fallback)
}
