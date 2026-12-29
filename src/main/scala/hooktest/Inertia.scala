package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import scala.collection.mutable
import scala.util.control.NonFatal

// Inertial scroll (an option): in scroll mode, not in Real Wheel Mode, the scroll goes on after a
// flick of the ball, slower and slower. It only fills the time after the ball has stopped: the
// wheel events of the moves are sent as without it. It ends with the scroll mode (reset), at a
// button (stop) or at a move of the ball back. As W10Wheel.NET's Inertia.
//
// What the ball does is told by all its moves (moved), before the thresholds and the accel table
// decide what they scroll: a move too small to scroll is the ball moving too. The speed it goes on
// at is that of what was sent (record).
//
// The speeds and the stops of the ball are told by the times the moves were made, not when they are
// handled, which may be later and together (madeAt).
//
// All on the hook thread (HookThread): the moves (record), the timer (Host.startGlideTimer) and the
// stops, but the settings, read by the Swing thread too.
object Inertia {
    private val logger = Logger.getLogger()

    enum Axis {
        case Vertical, Horizontal
    }
    import Axis._

    // The time in which the speed falls to 1/e (seconds): the scroll that goes on is the speed times
    // it. Of the strength (1 to 10): 0.15 for 5, twice as long each 3 more, so each step is the same
    // proportion (about 1.26 times).
    private def decayTime: Double =
        0.15 * Math.pow(2.0, (strength - 5) / 3.0)

    // The speed of the ball (counts of RawInput a second) of a flick: a slower scroll ends with the
    // ball, as without inertia
    private val FLICK_SPEED = 1000.0
    // The time over which a speed is measured (ms), and the moves in it for a flick: not one move
    // alone
    private val WINDOW_MS = 60.0
    private val FLICK_MOVES = 3
    // No move for this long (ms): the ball has stopped
    private val GAP_MS = 40.0
    // The ball stops within this (ms) after a flick: after a longer slow move it was slowed down to
    // stop where wanted
    private val FAST_AGE_MS = 100.0
    // The speed of the flick is the highest of this long (ms) before the ball stopped
    private val PEAK_MS = 200.0
    // The wheel delta a second at which it ends
    private val MIN_SPEED = 60.0
    // The tick count and the message times go up by this at most at a time (ms)
    private val TICK_STEP_MS = 16.0
    // How long the place of the steps is kept (ms): their clock and that of the speeds go slowly
    // apart
    private val STEP_AGE_MS = 10000.0
    // Moves handled within this (ms) of each other came together: they had waited
    private val TOGETHER_MS = 2.0
    // A tick longer after the last one (ms, e.g. the thread was busy) ends it: no jump
    private val MAX_TICK_MS = 100.0
    // The most a wheel message holds (16 bits): a larger delta could turn the other way
    private val DELTA_MAX = 32767

    @volatile private var enabled = false // default
    @volatile private var strength = 5 // default

    def isEnabled: Boolean = enabled
    def setEnabled(b: Boolean): Unit = enabled = b
    def getStrength: Int = strength
    def setStrength(n: Int): Unit = strength = n

    // The time (Host.milliseconds) of something not done yet: long before any other
    private val NEVER = Double.NegativeInfinity

    // Something (counts, a wheel delta, a speed) at a time (Host.milliseconds)
    private final case class At(time: Double, value: Double)

    // The values of the last WINDOW_MS, and their speed (a second)
    private final class Recent {
        private val values = mutable.Queue.empty[At]
        // Of whole numbers: exact
        private var sum = 0.0

        def clear(): Unit = {
            values.clear()
            sum = 0.0
        }

        def add(now: Double, value: Double): Unit = {
            values.enqueue(At(now, value))
            sum += value
            while (now - values.head.time > WINDOW_MS)
                sum -= values.dequeue().value
        }

        def size: Int = values.size
        def speed: Double = sum * 1000.0 / WINDOW_MS
    }

    // The recent moves of an axis, all of one direction, and what they tell
    private final class Track {
        // The counts of the moves (their size), and the wheel deltas sent
        private val moves = new Recent
        private val sent = new Recent
        // The wheel deltas a second of the last PEAK_MS
        private val speeds = mutable.Queue.empty[At]
        private var dir = 0
        private var isFast = false
        private var fastAt = NEVER

        def clear(): Unit = {
            moves.clear()
            sent.clear()
            speeds.clear()
            dir = 0
            isFast = false
            fastAt = NEVER
        }

        // The sign of the counts of the moves (0: no move yet)
        def direction: Int = dir
        // Whether the move at last was as fast as a flick
        def fast: Boolean = isFast

        // A move of the ball (count of RawInput)
        def move(now: Double, count: Int): Unit = {
            if (dir != count.sign) {
                clear()
                dir = count.sign
            }
            moves.add(now, Math.abs(count))
            isFast = moves.speed >= FLICK_SPEED && moves.size >= FLICK_MOVES
            if (isFast) fastAt = now
        }

        // The wheel delta sent for the move
        def record(now: Double, delta: Int): Unit = {
            sent.add(now, delta)
            speeds.enqueue(At(now, sent.speed))
            while (now - speeds.head.time > PEAK_MS)
                speeds.dequeue()
        }

        // Whether the ball was flicked, if it has stopped after the move at last
        def flicked(last: Double): Boolean = last - fastAt <= FAST_AGE_MS

        // The highest wheel delta a second of PEAK_MS before the move at last, each less what it
        // would have lost by now (0: nothing was sent then): of the same speeds the latest, not an
        // older one. Those before are still kept: they are dropped at the next one sent.
        def peak(last: Double, now: Double): Double = {
            val tau = decayTime
            speeds.iterator.filter(s => last - s.time <= PEAK_MS)
                .map(s => s.value * Math.exp(-(now - s.time) / 1000.0 / tau))
                .maxByOption(Math.abs(_)).getOrElse(0.0)
        }
    }

    // What goes on: its axis, the sign of the counts of the flick, the wheel delta a second, and the
    // time of its last tick
    private final class Glide(val axis: Axis, val direction: Int, var velocity: Double, var tickAt: Double) {
        // The delta not sent yet (less than 1)
        var rest = 0.0
    }

    // Whether the scroll mode in progress has it (begin)
    private var active = false
    private val vertical = new Track
    private val horizontal = new Track
    // The time the move at last was made (Host.milliseconds)
    private var movedAt = NEVER
    // The time the move at last was handled (Host.milliseconds)
    private var handledAt = NEVER
    // The start of a step of the tick count: the time (Host.milliseconds), and the count. The nearest
    // to it of the times seen in this scroll mode (madeAt).
    private var stepAt = NEVER
    private var stepCount = 0
    private var glide: Option[Glide] = None
    private var ticking = false
    // The time of the button that stopped it in this scroll mode
    private var stoppedAt: Option[Int] = None

    private def trackOf(axis: Axis): Track = axis match {
        case Vertical => vertical
        case Horizontal => horizontal
    }

    private def stopTimer(): Unit = {
        if (ticking) {
            ticking = false
            Host.stopGlideTimer()
        }
    }

    private def clearMoves(): Unit = {
        vertical.clear()
        horizontal.clear()
    }

    private def clear(): Unit = {
        glide = None
        clearMoves()
        stopTimer()
    }

    // The axes flicked, but those nothing was sent of
    private def flickedAxes: List[Axis] =
        List(Vertical, Horizontal).filter(a => trackOf(a).flicked(movedAt) && trackOf(a).peak(movedAt, movedAt) != 0.0)

    // The ball has stopped after a flick: the scroll goes on, at the speed it had then (less what it
    // would have lost until it is taken for stopped, GAP_MS after the last move, whenever the timer
    // sees it), of the axis flicked that was sent faster: not by the speed of the ball, one as fast
    // may have been sent little of (below its threshold). The way since then is still to be sent, by
    // the tick that sees the stop (tick) or the one after the move that does.
    private def startGlide(now: Double): Unit = {
        // Seen long after (the timer or the next move handled late): going on would come out of
        // nowhere
        val late = now - movedAt > GAP_MS + MAX_TICK_MS
        val stopAt = movedAt + GAP_MS
        val flicked = if (late) Nil else flickedAxes.map(a => (a, trackOf(a).peak(movedAt, stopAt)))
        flicked.maxByOption((_, v) => Math.abs(v)) match {
            case None => clear()
            case Some((axis, v)) =>
                val direction = trackOf(axis).direction
                clearMoves()
                logger.debug(s"inertia: $axis, ${Math.round(v)} a second")
                glide = Some(new Glide(axis, direction, v, stopAt))
        }
    }

    private def tickGlide(g: Glide, now: Double): Unit = {
        val late = now - g.tickAt > MAX_TICK_MS
        val dt = (now - g.tickAt) / 1000.0
        g.tickAt = now
        if (!late) {
            // The way gone as the speed falls (its integral): the same however the ticks come
            val tau = decayTime
            val factor = Math.exp(-dt / tau)
            g.rest += g.velocity * tau * (1.0 - factor)
            g.velocity *= factor
            val whole = g.rest.toInt
            g.rest -= whole
            val delta = Math.clamp(whole, -DELTA_MAX, DELTA_MAX)
            if (delta != 0) Windows.sendInertia(g.axis, delta)
        }
        // The moves since it started are kept, those of the next flick: the timer stops at a later
        // tick if there is none (startGlide)
        if (late || Math.abs(g.velocity) < MIN_SPEED) glide = None
    }

    // The ball has stopped (no move for GAP_MS), seen by the timer or by the next move, whichever
    // comes first: a flick goes on, and the moves before are not of the next one
    private def stopped(): Unit =
        if (glide.isEmpty) startGlide(Host.milliseconds()) else clearMoves()

    private def tick(): Unit = {
        try {
            val now = Host.milliseconds()
            // The way since the stop sent at once: the pause of the scroll no longer than needed
            if (glide.isEmpty && now - movedAt >= GAP_MS) startGlide(now)
            glide.foreach(g => tickGlide(g, now))
        }
        catch {
            // Not out of the callback of the window (WM_TIMER)
            case NonFatal(e) =>
                logger.warn(s"inertia: $e")
                clear()
        }
    }

    // Without the timer (not started: Host.startGlideTimer), this scroll goes without inertia
    private def startTimer(): Unit = {
        if (active && !ticking) {
            ticking = Host.startGlideTimer(() => tick())
            if (!ticking) reset()
        }
    }

    // Scroll mode starts (Windows.initScroll): with inertia if on (enabled, for all the programs or for the
    // one scrolled, and not in Real Wheel Mode)
    def begin(on: Boolean): Unit = {
        clear()
        movedAt = NEVER
        handledAt = NEVER
        stepAt = Host.milliseconds()
        stepCount = Host.tickCount()
        stoppedAt = None
        active = on
    }

    // Scroll mode has ended (Context.Scroll)
    def reset(): Unit = {
        clear()
        active = false
    }

    // A button (at time): what goes on is stopped, and what has been flicked does not go on
    def stop(time: Int): Unit = {
        if (active) {
            clear()
            stoppedAt = Some(time)
        }
    }

    // VH Adjuster has switched to an axis, one at a time: what goes on is stopped, and what has been
    // flicked the other way does not go on. The moves of the axis are kept, the one that switched
    // too.
    def switchTo(axis: Axis): Unit = {
        glide = None
        axis match {
            case Vertical => horizontal.clear()
            case Horizontal => vertical.clear()
        }
    }

    private def moveOf(axis: Axis, count: Int): Unit = {
        if (count != 0) {
            if (glide.exists(g => g.axis == axis && g.direction != count.sign)) {
                logger.debug("inertia: stopped by a move back")
                glide = None
            }

            val track = trackOf(axis)
            track.move(movedAt, count)
            // Also if this move scrolls nothing (the timer: whether anything was sent, startGlide)
            if (track.fast) startTimer()
        }
    }

    // The time a move handled now was made (Host.milliseconds), by the time of its message. That is
    // the tick count, which goes in steps of about 16 ms: a move of the step in progress is made now,
    // so that the speeds are those of the fine clock; one of a step before in the middle of it. A
    // step may end between a move and its handling on time: not late by more than a step, it is so
    // taken only if it came together with the move before.
    private def madeAt(time: Int): Double = {
        val now = Host.milliseconds()
        val count = Host.tickCount()
        // The differences of the counts as Int: they wrap around
        def since(c: Int): Double = now - stepAt - (c - stepCount)
        if (now - stepAt > STEP_AGE_MS || since(count) < 0.0) {
            stepAt = now
            stepCount = count
        }
        val together = now - handledAt < TOGETHER_MS
        handledAt = now
        // From the start of the step of the message (1 ms more than a step on time: the counts are
        // whole)
        val late = since(time)
        if (count - time <= 0 || (late <= TICK_STEP_MS + 1.0 && !together)) now
        else Math.min(now, now - late + TICK_STEP_MS / 2.0)
    }

    // A move of the ball (counts of RawInput by the axis they scroll) made at time (of its message),
    // before it scrolls
    def moved(time: Int, x: Int, y: Int): Unit = {
        // Not one made before the button that stopped it, handled after it (the hook comes first)
        if (active && stoppedAt.forall(button => time - button > 0)) {
            // Not before the move before it
            val at = Math.max(movedAt, madeAt(time))
            if (at - movedAt >= GAP_MS) stopped()
            movedAt = at
            moveOf(Vertical, y)
            moveOf(Horizontal, x)
        }
    }

    // The wheel delta (not 0) of an axis sent for the move
    def record(axis: Axis, delta: Int): Unit =
        if (active) trackOf(axis).record(movedAt, delta)

    // The move has scrolled, or not. Flicked again while it goes on (the moves were cleared as it
    // started): again from the new moves. A slower move leaves it going on (e.g. the ball coming to
    // rest). Here and not at a tick: a move back before the tick would clear the flick.
    def afterMove(): Unit =
        if (glide.isDefined && flickedAxes.nonEmpty) glide = None
}
