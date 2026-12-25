package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.nio.{ ByteBuffer, ByteOrder }
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

import scala.util.chaining.scalaUtilChainingOps

import com.sun.jna.Memory

import win32ex.WinmmEx

// The notch sound: a click played for each notch of the vertical wheel sent in Real Wheel Mode (an
// option, with its sound and its volume). Synthesized, no sound file: the same samples in each
// version of W10Wheel (the noise made by xorshift32, not by Random). Played as a WAV in memory by
// PlaySound (winmm) on a thread of its own: the hook thread only counts the notches (play), it never
// waits for the sound. PlaySound plays one sound at a time, a new one stops the one playing: the
// notches of a move are one sound, a click each, CLICK_INTERVAL_MS apart (no more than MAX_CLICKS).
// Sounds started faster than it can play them are queued by Windows instead, and go on after the
// scroll (for seconds): the player starts them SOUND_INTERVAL_MS apart at least.
// So a fast scroll plays fewer clicks than its notches (those over MAX_CLICKS, and those of a sound
// stopped by the next): not heard as wrong, the clicks need not match the notches exactly.
// As W10Wheel.NET's NotchSound.
object NotchSound {
    private val logger = Logger.getLogger()

    enum Kind(val name: String) {
        case Ratchet extends Kind(DataID.Ratchet) // two ticks: the detent left, then entered
        case Click extends Kind(DataID.Click)     // one click
        case Plastic extends Kind(DataID.Plastic) // a click with the resonances of a plastic body
    }

    def getKindOfName(name: String): Kind =
        Kind.values.find(_.name == name).getOrElse(throw new IllegalArgumentException(s"Unknown notch sound: $name"))

    val SAMPLE_RATE = 48000
    val MAX_CLICKS = 4
    val CLICK_INTERVAL_MS = 15.0
    // Measured: sounds started every 20 ms are not queued, every 8 ms they are
    val SOUND_INTERVAL_MS = 30

    private def samples(ms: Double): Int = (SAMPLE_RATE * ms / 1000.0).toInt

    // White noise (-1 to 1) of xorshift32 from seed (not 0)
    private def noise(seed: Int, n: Int): Array[Double] = {
        val res = new Array[Double](n)
        var s = seed
        for (i <- 0 until n) {
            s ^= s << 13
            s ^= s >>> 17
            s ^= s << 5
            res(i) = Integer.toUnsignedLong(s).toDouble / 4294967295.0 * 2.0 - 1.0
        }
        res
    }

    // A band-pass filter (biquad, 0 dB at its center f0)
    private def bandPass(f0: Double, q: Double)(x: Array[Double]): Array[Double] = {
        val w0 = 2.0 * Math.PI * f0 / SAMPLE_RATE
        val alpha = Math.sin(w0) / (2.0 * q)
        val a0 = 1.0 + alpha
        val b0 = alpha / a0
        val b2 = -alpha / a0
        val a1 = -2.0 * Math.cos(w0) / a0
        val a2 = (1.0 - alpha) / a0
        val y = new Array[Double](x.length)
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0
        for (i <- x.indices) {
            val v = b0 * x(i) + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x(i)
            y2 = y1
            y1 = v
            y(i) = v
        }
        y
    }

    // An attack of 0.15 ms, then an exponential decay of the time constant tau (ms)
    private def decay(tau: Double)(x: Array[Double]): Array[Double] =
        x.zipWithIndex.map { (v, i) =>
            val t = i * 1000.0 / SAMPLE_RATE
            v * Math.min(1.0, t / 0.15) * Math.exp(-t / tau)
        }

    private def scale(k: Double)(x: Array[Double]): Array[Double] = x.map(_ * k)

    private def delay(n: Int)(x: Array[Double]): Array[Double] = new Array[Double](n) ++ x

    private def add(a: Array[Double], b: Array[Double]): Array[Double] =
        Array.tabulate(Math.max(a.length, b.length)) { i =>
            (if (i < a.length) a(i) else 0.0) + (if (i < b.length) b(i) else 0.0)
        }

    // One click of the kind: its peak 1, its end faded out over 1 ms
    def synthesize(kind: Kind): Array[Double] = {
        val raw = kind match {
            case Kind.Ratchet =>
                add(noise(4, samples(4.0)).pipe(bandPass(3200.0, 2.0)).pipe(decay(0.5)),
                    noise(5, samples(6.0)).pipe(bandPass(3200.0, 2.0)).pipe(decay(0.7)).pipe(scale(0.6))
                        .pipe(delay(samples(2.5))))
            case Kind.Click =>
                noise(2, samples(12.0)).pipe(bandPass(2500.0, 1.0)).pipe(decay(1.5))
            case Kind.Plastic =>
                val n = decay(2.0)(noise(6, samples(15.0)))
                add(bandPass(2200.0, 8.0)(n), scale(0.7)(bandPass(5500.0, 6.0)(n)))
        }
        val peak = raw.map(Math.abs).max
        val fade = samples(1.0)
        raw.zipWithIndex.map { (v, i) =>
            val f = if (i >= raw.length - fade) (raw.length - i).toDouble / fade else 1.0
            v / peak * f
        }
    }

    // n clicks, CLICK_INTERVAL_MS apart
    def clicks(click: Array[Double], n: Int): Array[Double] = {
        val interval = samples(CLICK_INTERVAL_MS)
        val res = new Array[Double]((n - 1) * interval + click.length)
        for (k <- 0 until n; i <- click.indices)
            res(k * interval + i) += click(i)
        res
    }

    // The peak of a volume (1 to 100): its square, as the loudness heard follows it better than the
    // volume itself (50: a quarter of the full scale)
    def amplitudeOfVolume(volume: Int): Double = {
        val v = Math.clamp(volume.toLong, 1, 100) / 100.0
        v * v
    }

    // A WAV file image (PCM, 16 bits, mono) of x at the amplitude. Rounded half to even, as
    // W10Wheel.NET (Math.Round): the same samples.
    def wavImage(x: Array[Double], amplitude: Double): Array[Byte] = {
        val data = x.length * 2
        val buf = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        def ascii(s: String) = buf.put(s.getBytes("US-ASCII"))
        ascii("RIFF")
        buf.putInt(36 + data)
        ascii("WAVE")
        ascii("fmt ")
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(1)
        buf.putInt(SAMPLE_RATE)
        buf.putInt(SAMPLE_RATE * 2)
        buf.putShort(2)
        buf.putShort(16)
        ascii("data")
        buf.putInt(data)
        for (v <- x)
            buf.putShort(Math.rint(Math.clamp(v * amplitude, -1.0, 1.0) * 32767.0).toShort)
        buf.array
    }

    // The settings (of the properties, set by Context), read by the player when it plays
    @volatile private var enabled = false
    @volatile private var kind = Kind.Ratchet
    @volatile private var volume = 50

    def isEnabled: Boolean = enabled
    def setEnabled(b: Boolean): Unit = enabled = b
    def getKind: Kind = kind
    def setKind(k: Kind): Unit = kind = k
    def getVolume: Int = volume
    def setVolume(v: Int): Unit = volume = v

    // The notches not played yet: added by play, taken by the player
    private val pending = new AtomicInteger(0)
    // Released to wake the player: its permits drained when it wakes (once for all the releases)
    private val wake = new Semaphore(0)

    // The sounds of 1 to MAX_CLICKS clicks of a kind at a volume, as WAV images in native memory
    // (PlaySound reads them while it plays: kept referenced, else the GC would free them)
    private case class Sounds(kind: Kind, volume: Int, images: Array[Memory])

    // Made as they are kept (Some: nothing to make when they are switched to). If anything cannot be
    // made (e.g. out of memory), the memory of the images made is freed.
    private def makeSounds(k: Kind, v: Int): Some[Sounds] = {
        val images = new Array[Memory](MAX_CLICKS)
        try {
            val click = synthesize(k)
            val amplitude = amplitudeOfVolume(v)
            for (i <- 0 until MAX_CLICKS) {
                val image = wavImage(clicks(click, i + 1), amplitude)
                images(i) = new Memory(image.length)
                images(i).write(0, image, 0, image.length)
            }
            Some(Sounds(k, v, images))
        }
        catch {
            case e: Throwable =>
                images.foreach(m => if (m != null) m.close())
                throw e
        }
    }

    private def freeSounds(s: Sounds): Unit =
        s.images.foreach(_.close())

    private def playerLoop(): Unit = {
        var current: Option[Sounds] = None
        // The sounds before current: freed when the next are made (stopped before current was made,
        // their memory no longer read)
        var previous: Option[Sounds] = None
        while (true) {
            wake.acquireUninterruptibly()
            wake.drainPermits()
            try {
                val n = pending.getAndSet(0)
                if (n > 0) {
                    val k = getKind
                    val v = getVolume
                    val sounds = current match {
                        case Some(s) if s.kind == k && s.volume == v => s
                        case _ =>
                            // The sound playing stopped (its memory may be freed at the next change),
                            // before the new sounds are made: nothing can fail between their making
                            // and their switch (they would not be freed)
                            WinmmEx.INSTANCE.PlaySoundW(null, null, 0)
                            // Made ready to be kept: if they cannot be, nothing has changed (but the
                            // sound stopped)
                            val next = makeSounds(k, v)
                            // Switched with nothing made (current and previous never the same sounds,
                            // freed twice), then the oldest freed
                            val oldest = previous
                            previous = current
                            current = next
                            oldest.foreach(freeSounds)
                            next.value
                    }
                    val flags = WinmmEx.SND_MEMORY | WinmmEx.SND_ASYNC | WinmmEx.SND_NODEFAULT
                    WinmmEx.INSTANCE.PlaySoundW(sounds.images(Math.min(n, MAX_CLICKS) - 1), null, flags)
                    // The notches meanwhile are played as one sound, next
                    Thread.sleep(SOUND_INTERVAL_MS)
                }
            }
            catch {
                // Not to end the thread: the next notches are played
                case e: Throwable => logger.warn(s"NotchSound: $e")
            }
        }
    }

    // Started at the first sound. Of the normal priority, as the threads of the hooks and of the
    // sender: never above them. Set, not inherited: the first sound may be a preview, on the Swing
    // thread (of a higher priority).
    private lazy val player: Thread = {
        val t = new Thread(() => playerLoop(), "NotchSound")
        t.setDaemon(true)
        t.setPriority(Thread.NORM_PRIORITY)
        t.start()
        t
    }

    // The clicks of n notches (on the hook thread: only counted, played on the player's thread).
    // Those not played yet are played with them, as one sound.
    def play(n: Int): Unit = {
        if (n > 0) {
            pending.addAndGet(n)
            player
            wake.release()
        }
    }

    // One click of the sound and the volume set, also when the notch sound is disabled (a change of
    // them in the settings dialog). Not added to the clicks not played yet: changes faster than the
    // player (e.g. a key of the volume held) play one click, not several (those not played yet are
    // played with the sound and the volume set when they are)
    def preview(): Unit = {
        pending.compareAndSet(0, 1)
        player
        wake.release()
    }
}
