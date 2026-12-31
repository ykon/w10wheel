package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import scala.collection.mutable

import win32ex.User32Ex._

// Which device (a mouse, a trackball...) an input is of. The mouse hook does not tell it, RawInput does,
// but cannot suppress the input: the two are put together. The WM_INPUT of a button is in the queue
// before its hook is called (as measured, not documented), with the same time: the hook takes the inputs
// in the queue until that of its button (deviceOfButton). If it has not come, the device is taken to be
// the last one used.
//
// Only while a device is not used for scrolling (DeviceSettings), or does not use the common mapping
// (Remap), or the devices are shown, is RawInput received always: else in scroll mode only, as without
// these settings, and nothing here is done.
//
// All on the hook thread (HookThread). A device is known by its hDevice (0: other software, or some
// touchpads), its settings are found by its hardware ID when they are used. As W10Wheel.NET's Devices.
object Devices {
    import RawInput.Registration

    private val logger = Logger.getLogger()

    // The registration of RawInput

    private var scrolling = false
    private var shown = false
    private var paused = false
    private var closed = false

    // The device of each button is looked for: some devices have settings of their own, or are given them
    // now (shown): also for a button pressed before they are
    def isMatching: Boolean =
        RawInput.isAlways && !paused

    // One of them is not used for scrolling: the moves are told apart too
    def isFiltering: Boolean =
        RawInput.isAlways && !paused && DeviceSettings.hasExcluded

    // The devices connected: their path (of their interface) and their hardware ID, None until it is
    // known, or if it could not be read (not looked up any more)
    private final class Device(val path: String, var id: Option[String]) {
        var isLookedUp = false
    }
    private val devices = mutable.LinkedHashMap.empty[Long, Device]
    // The IDs found, by path: a device connected again is known at once
    private val knownIds = mutable.Map.empty[String, String]

    // The last device used (a move, a button or the wheel), and the last moved: 0 if none
    private var lastUsed = 0L
    private var lastMoved = 0L

    // The downs and the ups received, in their order, until their hook takes them (deviceOfButton)
    private final case class Record(button: Int, isDown: Boolean, device: Long, time: Int)
    private val records = mutable.ArrayBuffer.empty[Record]
    private val MAX_RECORDS = 64
    // How far the time of a record can be from that of the hook, in ms: provisional, the same time was
    // measured. Not to take a record whose hook was not called for a later click.
    private val MATCH_MS = 50L
    // The most inputs a hook takes from the queue
    private val MAX_TAKEN = 256

    // From a time to another, in ms. Signed: the time starts again from 0 after about 50 days.
    private def elapsed(from: Int, to: Int): Long = (to - from).toLong

    // The devices, or the last one used, have changed (for the dialog, while it shows them)
    @volatile private var changed: Option[() => Unit] = None
    def tellChanged(): Unit = changed.foreach(_())
    def setChanged(f: Option[() => Unit]): Unit = changed = f

    private def idOf(device: Long): Option[String] =
        devices.get(device).flatMap(_.id)

    def isExcluded(device: Long): Boolean =
        idOf(device).exists(DeviceSettings.isExcluded)

    // What a button of a device is remapped to
    def getTarget(device: Long, button: Int): Remap.Target =
        Remap.getTargetOf(idOf(device), button)

    // What it held is released (DeviceFilter) before it is forgotten
    def removed(device: Long): Unit = {
        DeviceFilter.deviceRemoved(device)
        devices -= device
        // Its hDevice can be given to another device later
        if (lastUsed == device) lastUsed = 0
        if (lastMoved == device) lastMoved = 0
        records.filterInPlace(_.device != device)
        tellChanged()
    }

    // Its ID, read on another thread (a slow one would hold the hooks)
    private def lookUp(device: Long, d: Device): Unit = {
        d.isLookedUp = true
        Host.runApart(() => {
            val id =
                try Host.hardwareId(d.path)
                catch {
                    case e: Exception =>
                        logger.warn(s"Devices.lookUp: $e")
                        None
                }
            HookThread.post(() => {
                d.isLookedUp = false
                id.foreach(found => {
                    knownIds(d.path) = found
                    // Not if it has been removed meanwhile
                    if (devices.get(device).exists(_ eq d)) {
                        d.id = Some(found)
                        tellChanged()
                    }
                })
            })
        })
    }

    // Its path is read here (fast). Used for scrolling until its ID is known, looked up again when the
    // devices are read again if it could not be read (refresh).
    def arrived(device: Long): Unit =
        Host.devicePath(device).foreach(path => devices.get(device) match {
            case Some(d) if d.path == path =>
                if (d.id.isEmpty && !d.isLookedUp) lookUp(device, d)
            case known =>
                if (known.isDefined) removed(device)
                val d = new Device(path, knownIds.get(path))
                devices(device) = d
                if (d.id.isDefined) tellChanged() else lookUp(device, d)
        })

    // The devices connected read again, in case an arrival or a removal was missed (e.g. asleep)
    def refresh(): Unit =
        if (RawInput.isAlways)
            Host.rawMice().foreach(mice => {
                devices.keys.toList.filterNot(mice.contains).foreach(removed)
                mice.foreach(arrived)
            })

    private def forgetAll(): Unit = {
        devices.clear()
        records.clear()
        lastUsed = 0
        lastMoved = 0
    }

    // The one place where RawInput is registered: from all that needs it. If it cannot be always, still in
    // scroll mode, with no device told apart.
    private def update(): Registration = {
        val wasAlways = RawInput.isAlways
        val always = !closed && (shown || (!paused && (DeviceSettings.hasExcluded || Remap.needsDevices)))
        val withoutDevices = if (scrolling) Registration.Scroll else Registration.Off
        val wanted = if (always) Registration.Always else withoutDevices
        val first = RawInput.register(wanted)
        val now = if (first == wanted) first else RawInput.register(withoutDevices)
        if (RawInput.isAlways && !wasAlways) refresh()
        else if (wasAlways && !RawInput.isAlways) forgetAll()
        now
    }

    // Scroll mode starts (Context.Scroll): false if the input cannot be received, it does not then
    def startScroll(): Boolean = {
        scrolling = true
        if (update() == Registration.Off) scrolling = false
        scrolling
    }

    def endScroll(): Unit = {
        scrolling = false
        update()
    }

    def setPaused(b: Boolean): Unit = {
        paused = b
        update()
    }

    // The devices are shown (DeviceDialog), or not any more: the last one used is told, also while paused.
    // They are read again then, also if RawInput was received always before.
    def setShown(b: Boolean): Unit = HookThread.call {
        if (b != shown) {
            shown = b
            val wasAlways = RawInput.isAlways
            update()
            if (b && wasAlways) refresh()
        }
    }

    // The settings of the devices, or the mappings, have been loaded or changed (for the dialog too)
    def settingsChanged(): Unit = {
        update()
        tellChanged()
    }

    // At the exit
    def close(): Unit = {
        closed = true
        update()
    }

    // The input

    // A position is a move, whatever it is
    def isMove(m: Host.RawMouse): Boolean =
        m.absolute || m.x != 0 || m.y != 0

    private def addRecord(r: Record): Unit = {
        records.filterInPlace(old => elapsed(old.time, r.time) <= MATCH_MS)
        if (records.length >= MAX_RECORDS) records.remove(0)
        records += r
    }

    // An input received (WM_INPUT), whoever takes it from the queue
    def received(time: Int, m: Host.RawMouse): Unit = {
        val moves = isMove(m)
        // Not those of other software (0): W10Wheel's own wheel would change it
        if (m.device != 0 && (moves || m.buttons != 0)) {
            if (moves) lastMoved = m.device
            if (lastUsed != m.device) {
                lastUsed = m.device
                tellChanged()
            }
        }
        // The downs and the ups, in pairs from the first bit
        if ((m.buttons & 0x3FF) != 0) {
            // RawInput tells the physical button, the hook the one after the exchange of Windows (read
            // each time: it can be changed), of the left and the right
            val swapped = (m.buttons & 0xF) != 0 && Host.areButtonsSwapped()
            for (i <- 0 until Remap.BUTTON_COUNT) {
                val down = RI_MOUSE_BUTTON_1_DOWN << (2 * i)
                val button = if (i < 2 && swapped) 1 - i else i
                if ((m.buttons & down) != 0)
                    addRecord(Record(button, true, m.device, time))
                if ((m.buttons & (down << 1)) != 0)
                    addRecord(Record(button, false, m.device, time))
            }
        }
    }

    // The record nearest to a time (the first received of equal ones), -1 if none
    private def nearest(isMatch: Record => Boolean, time: Int): Int = {
        var found = -1
        var least = Long.MaxValue
        for (i <- records.indices) {
            val r = records(i)
            val distance = math.abs(elapsed(r.time, time))
            if (distance <= MATCH_MS && distance < least && isMatch(r)) {
                found = i
                least = distance
            }
        }
        found
    }

    // A record matching, the inputs in the queue taken one by one until it is there: those after it stay
    // for their own hooks. Each is handled as it would be from the message loop.
    @scala.annotation.tailrec
    private def take(isMatch: Record => Boolean, time: Int, left: Int): Int = nearest(isMatch, time) match {
        case -1 if left > 0 && RawInput.handleNext() => take(isMatch, time, left - 1)
        case i => i
    }

    // The device of a physical button in its hook: 0 if not known
    def deviceOfButton(button: Int, isDown: Boolean, time: Int): Long = {
        def isSame(r: Record) = r.button == button && r.isDown == isDown
        // One of a device first: that of a click sent by other software (0) may be there before it
        val found = take(r => isSame(r) && r.device != 0, time, MAX_TAKEN) match {
            case -1 => nearest(isSame, time)
            case i => i
        }
        if (found < 0) {
            logger.debug("Devices: no input of the button, the last device used")
            lastUsed
        }
        else {
            val device = records(found).device
            // With those of the same kind received before it: their hooks were not called
            for (i <- found to 0 by -1 if isSame(records(i)))
                records.remove(i)
            device
        }
    }

    // The hook of a button sent by other software (W10Wheel too): its record taken away, not to be taken
    // for a physical one. Whether the exchange of the buttons is applied to it is not known: either of
    // the left and the right.
    def dropSentButton(button: Int, isDown: Boolean, time: Int): Unit = {
        def isSame(r: Record) =
            r.device == 0 && r.isDown == isDown && (r.button == button || (r.button < 2 && button < 2))
        val i = take(isSame, time, MAX_TAKEN)
        if (i >= 0) records.remove(i)
    }

    def getLastMoved: Long = lastMoved

    // The devices for the dialog. path: that of one of its devices (its name is read from it), None if
    // none is connected.
    final case class Info(id: String, path: Option[String], isLastUsed: Boolean)

    // The virtual mouse of Remote Desktop: not one of the user. Listed only if it is set (by hand in the
    // file), to be changed: e.g. its mapping can keep remapping from being turned on.
    private def isHidden(id: String): Boolean =
        DeviceSettings.sameId(id, "ROOT\\RDP_MOU") && !DeviceSettings.getEntries.exists(e => DeviceSettings.sameId(e.id, id))

    // The devices connected whose ID is known (those of the same ID as one), then those set and not
    // connected, in the order of their IDs
    def list: Vector[Info] = HookThread.call {
        val connected = mutable.TreeMap.empty[String, Info](using DeviceSettings.idOrder)
        for ((handle, d) <- devices; id <- d.id if !isHidden(id)) {
            val isLast = handle == lastUsed
            connected(id) = connected.get(id) match {
                case Some(first) => first.copy(isLastUsed = first.isLastUsed || isLast)
                case None => Info(id, Some(d.path), isLast)
            }
        }
        val others = DeviceSettings.getEntries.map(_.id).filterNot(connected.contains)
            .sorted(using DeviceSettings.idOrder).map(Info(_, None, false))
        connected.values.toVector ++ others
    }

    // Whether a device of an ID is connected, or may be: one whose ID is being read (it has just arrived)
    def mayBeConnected(id: String): Boolean =
        devices.values.exists(d => d.id match {
            case Some(known) => DeviceSettings.sameId(known, id)
            case None => d.isLookedUp
        })

    private[hooktest] object ForTests {
        // As at the start
        def reset(): Unit = {
            shown = false
            paused = false
            scrolling = false
            closed = false
            update()
            forgetAll()
            knownIds.clear()
        }
        def recordCount: Int = records.length
        def isChangeTold: Boolean = changed.isDefined
    }
}
