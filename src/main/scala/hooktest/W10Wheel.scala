package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import scala.collection.immutable.List

object W10Wheel {
    private val ctx = Context
    private val logger = Logger.getLogger()

    private lazy val convLang: String => String = ctx.convLang

    // The exit is done when the message loop ends (Exit, --sendExit, a restart as administrator,
    // W10Wheel closed by the Restart Manager: Windows), on the hook thread (the main thread): the
    // input closed (closeInput), then the Swing thread's part (main), then procExit. Done once: the
    // loop ends once. Not when the session ends: AWT ends the JVM at WM_QUERYENDSESSION already
    // (SIGTERM, awt_Toolkit.cpp), and nothing of the exit matters then (the buttons, the cursor and
    // the lock end with the session, and the settings are stored as they change). The query of the
    // Restart Manager ends the JVM so too: only the cursor is restored then (see init).

    // The input closed, at the end of the message loop on the hook thread (HookThread.run: atEnd),
    // before the main thread waits for the Swing thread (procExit): the hooks are not left installed
    // with no message handled, and a change asked by the Swing thread meanwhile (HookThread.call)
    // runs after it, on the hook thread, not beside it.
    private def closeInput(): Unit = {
        logger.debug("closeInput")

        // First: no command is taken while exiting (one taken now would not run: the loop has ended)
        W10Message.destroyWindow()

        // The buttons sent for remapped buttons still held are released, before input sending stops
        // and the hooks are removed
        Windows.releaseRemappedDowns()

        // No more downs are resent: the hooks are removed next (see InputSender.beginClose)
        InputSender.beginClose()
        Hook.unhook

        // Cancel a double trigger's wait: after its timeout it would resend a down whose up does
        // not come any more (the hook is removed)
        EventWaiter.cancel()

        // Exiting while scrolling (e.g. --sendExit): restore the cursor and unregister RawInput.
        // This also refuses later scroll starts.
        try {
            ctx.closeScrollMode
            Devices.close()
        }
        catch {
            case e: Exception => logger.warn(s"closeInput: $e")
        }
    }

    private def procExit(): Unit = {
        logger.debug("procExit")

        // Wait for a resent click being sent (so that its up is sent), send the ups still queued
        // and stop sending
        InputSender.close()

        // The settings are not stored: the settings dialog stores each change at once (a number
        // 300 ms after its last change, or at exit: commitSettingsDialog), and one that could not
        // be stored then would mostly fail again
        PreventMultiInstance.unlock
    }

    private def messageDoubleLaunch: Unit = {
        Dialog.errorMessage(convLang("W10Wheel is already running. This instance will exit."))
    }

    private def getBool(sl: List[String]) = {
        try {
            sl match {
                case s :: _ => s.toBoolean
                case _ => true
            }
        }
        catch {
            case e: IllegalArgumentException => {
                Dialog.errorMessageE(e)
                System.exit(1)
                false
            }
        }
    }

    // The errors of the arguments are shown in the language of the properties (Default: no other
    // is selected then)
    private def setSelectedProperties(name: String): Unit = {
        // Selected by the name of their file (the case may differ)
        Properties.findName(name) match {
            case Some(n) => Context.setSelectedProperties(n)
            case None =>
                ctx.readStartupProperties()
                Dialog.errorMessage(s"${convLang("Properties does not exist")}: $name")
        }
    }

    private def unknownCommand(name: String): Unit = {
        ctx.readStartupProperties()
        Dialog.errorMessage(s"${convLang("Unknown Command")}: $name", "Command Error")
        System.exit(1)
    }

    // --sendLoadProp without a name: not taken for Default (an argument forgotten would not be noticed)
    private def noPropertiesName(): Unit = {
        ctx.readStartupProperties()
        Dialog.errorMessage(convLang("Specify the name of the properties"), "Command Error")
        System.exit(1)
    }

    // Started by a restart as administrator (Admin.RESTART_ADMIN_ARG): the old instance is exiting
    private var waitForLock = false
    // Restarted from the settings dialog (Admin.OPEN_SETTINGS_ARG): it is opened again once running
    private var openSettings = false
    // Restarted from the remapping in the dialog of the devices (Admin.OPEN_REMAPPING_ARG): it is opened
    // again once running
    private var openRemapping = false

    private def procArgs(args: Array[String]): Unit = {
        logger.debug("procArgs")
        
        // Some(false) if no W10Wheel running has taken the command (none running: nothing is shown,
        // the exit code tells it). Sent as a window message (see W10Message), answered once taken.
        val sent = args.toList match {
            case "--sendExit" :: _ => Some(W10Message.sendExit())
            // In any case, as true and false are read
            case "--sendPause" :: arg :: _ if arg.equalsIgnoreCase("toggle") => Some(W10Message.sendPauseToggle())
            case "--sendPause" :: rest => Some(W10Message.sendPause(getBool(rest)))
            case "--sendReloadProp" :: _ => Some(W10Message.sendReloadProp)
            case "--sendInitState" :: _ => Some(W10Message.sendInitState)
            case "--sendLoadProp" :: name :: _ if !name.isBlank => Some(W10Message.sendLoadProp(name))
            case "--sendLoadProp" :: _ => noPropertiesName(); None
            // Not a command for the users: the old instance is exiting (see lockInstance)
            case Admin.RESTART_ADMIN_ARG :: rest =>
                waitForLock = true
                val names = rest match {
                    case Admin.OPEN_SETTINGS_ARG :: r =>
                        openSettings = true
                        r
                    case Admin.OPEN_REMAPPING_ARG :: r =>
                        openRemapping = true
                        r
                    case r => r
                }
                names.headOption.foreach(setSelectedProperties)
                None
            case name :: _ if name.startsWith("--") => unknownCommand(name); None
            case name :: _ => setSelectedProperties(name); None
            case _ => None
        }

        sent.foreach(ok => System.exit(if (ok) 0 else 1))
    }

    // The lock of the old instance is waited for after a restart (30 s at most): it is released when
    // the old one has exited (it stored the properties before starting this one, which then loads
    // them: Context.restartAsAdmin). Another error is told as it is, at once: no other instance may be
    // running.
    private def lockInstance(): Unit = {
        import PreventMultiInstance.Result
        PreventMultiInstance.tryLock(if (waitForLock) 30000 else 0) match {
            case Result.Locked => ()
            case Result.Running =>
                messageDoubleLaunch
                System.exit(1)
            case Result.Failed(reason) =>
                Dialog.errorMessage(s"${convLang("The lock file could not be opened")}\n\n$reason")
                System.exit(1)
        }
    }

    // Not as administrator: asked whether to restart as administrator (unless "Do not ask again"
    // was chosen, adminCheck). Before the hooks and the tray icon: this instance exits at once if
    // the new one has been started (it waits for the lock). Not without the launcher (sbt run).
    private def checkAdmin(): Unit = {
        if (!Admin.isAdmin && Admin.canRestart && ctx.isAdminCheckAtStartup) {
            val (restart, dontAsk) = Dialog.askRestartAsAdmin()
            if (dontAsk)
                ctx.storeNoAdminCheck()
            if (restart) {
                Admin.startAsAdmin(ctx.getSelectedProperties, None) match {
                    case Admin.AdminStart.Started =>
                        PreventMultiInstance.unlock
                        System.exit(0)
                    case Admin.AdminStart.Canceled => ()
                    case Admin.AdminStart.Failed(e) =>
                        Dialog.errorMessage(Option(e.getMessage).getOrElse(e.toString), "Error")
                }
            }
        }
    }

    // On the hook thread (the main thread), before its message loop: the hooks are installed on
    // the thread that runs it (Windows calls them from it)
    private def init(): Unit = {
        // First: RawInput is sent to it once scrolling (it would fail without it)
        Windows.createMessageWindow()

        // The JVM ended without the exit (procExit), e.g. by AWT at WM_QUERYENDSESSION (SIGTERM) for
        // the end of the session or the close by the Restart Manager: the cursor of scroll mode
        // would stay changed. Restored then, and not changed after it (after the exit it has been
        // restored already: nothing done).
        Runtime.getRuntime.addShutdownHook(new Thread(() => Windows.closeCursor(), "W10Wheel cursor"))

        // If the file cannot be read, the default settings are used, and not stored
        // (Context.storeProperties). The error (or that of the keyboard hook) is shown from the
        // message loop, once the hooks are installed: they do not wait for the user to close it.
        ctx.loadProperties.foreach(err => ctx.showStartupLoadError(err))
        // The mapping of the buttons (a file of its own, for all the properties): after the trigger
        // (a conflict with it pauses remapping), before the mouse hook
        Remap.load()
        // The devices: which are used for scrolling, and their mappings
        ctx.loadDevices()

        Hook.setMouseHook match {
            case Some(err) =>
                // The keyboard hook first: it would wait while the error is shown
                Hook.unhook
                Dialog.errorMessage(s"${convLang("Failed mouse hook install")}: $err")
                System.exit(1)
            case None => ()
        }

        logger.debug("Mouse hook installed")
        // The hooks are installed again after a resume or an unlock (see Context.reinstallHooks)
        SessionEvents.start()

        // The UI runs on the Swing thread from now on
        javax.swing.SwingUtilities.invokeLater(() => {
            Tray.setup()
            // Restarted from the settings dialog: opened again. Not if Exit was asked already (e.g.
            // by the Restart Manager while starting): they would only be shown for the exit.
            if (!ctx.isExitRequested) {
                if (openSettings) ctx.showSettingsDialog()
                if (openRemapping) ctx.showRemapping()
            }
        })

        // The commands (--sendExit...) taken once all is ready: they run from the message loop. Not
        // if Exit was asked already (e.g. by the Restart Manager while starting): they would not run.
        if (!ctx.isExitRequested)
            W10Message.createWindow().foreach(err => logger.warn(s"W10Message.createWindow: $err"))
    }

    def main(args: Array[String]): Unit = {
        procArgs(args)

        // Before the first component (a dialog, the tray icon)
        Theme.setup()
        // The mode of the apps followed while running
        Theme.watch()
        // The language of the dialogs before the load, and whether to ask for administrator rights
        ctx.readStartupProperties()

        lockInstance()
        checkAdmin()

        HookThread.run(() => init(), () => closeInput())
        logger.debug("Exit message loop")
        SessionEvents.stop()

        // A number being typed in the settings dialog, or a change waiting to be stored, is set and
        // stored as the dialog stores it, and the icon removed from the tray (it would remain after
        // the exit). The input has been closed (closeInput): the model is changed on the Swing
        // thread from now on (HookThread.call runs at once after the loop), the hooks removed.
        Dialog.runOnUIAndWait(3000)(() => {
            ctx.commitSettingsDialog()
            Tray.remove()
        })

        procExit()
        // The Swing thread is not a daemon
        System.exit(0)
    }
}
