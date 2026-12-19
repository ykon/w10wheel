package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.util.concurrent.{ CountDownLatch, LinkedBlockingQueue, TimeUnit }
import java.util.concurrent.locks.ReentrantLock

import com.sun.jna.platform.win32.WinUser.INPUT

// Sends the inputs made by W10Wheel (wheel events, resent clicks, downs and ups) on its own
// thread, one SendInput call per input, in the order they are queued.
// Ported from Windows.fs of W10Wheel.NET (2.8.1 - 2.8.4).
object InputSender {
    private val logger = Logger.getLogger()

    // What a queued input is for: decides whether and how it is sent (see sendNow)
    sealed trait Kind
    // A wheel event: not sent while paused, nor if Pause has been turned on (or the state
    // initialized) since it was queued: W10Wheel does not scroll then
    case object Wheel extends Kind
    // A click, or a down and up pair of the same button: the down first, the rest after
    // BATCH_INPUT_INTERVAL_MS. Sent even if Pause has been turned on since it was queued: it
    // cannot leave the button pressed, and the user clicked before.
    case object Click extends Kind
    // A down resent alone (its up comes later) for a press of a button of the double trigger's
    // pair, or the down sent for a remapped button (0..4, Remap): button is the physical button of
    // the press (the button sent may be another one). Sent even if the state has been initialized
    // since it was queued: the hook drops it if its physical up has passed, and lets it pass if its
    // up has been queued (Windows.dropResent), so that a press whose up is queued already is not
    // lost. Not sent while paused (as at the exit, see closing): the mouse hook is removed then, it
    // would not drop it, and nothing would release it.
    case class Down(button: Int, press: Int) extends Kind
    // The up for that down: sent only if that down was sent, or it would be an up without a down
    // (e.g. a right up opens a context menu)
    case class Release(button: Int, press: Int) extends Kind

    // What the sender thread takes from the queue
    private sealed trait Item
    private case class Batch(generation: Int, kind: Kind, inputs: Array[INPUT]) extends Item
    // Queued by close: every item before it has been handled (also the one taken already when
    // close is called) when the sender thread gets it; done is counted down after the last retry
    private case class CloseMark(done: CountDownLatch) extends Item

    // Interval between the inputs of one batch (the down and up of a click). If they are sent in
    // a single SendInput call, they arrive at the same moment, and tools that remap injected
    // input (e.g. X-Mouse Button Control) may miss the up, leaving the remapped button pressed.
    private val BATCH_INPUT_INTERVAL_MS = 10L

    // While ups are unsent, they are tried again at this interval even if nothing is queued
    // (e.g. SendInput fails while the secure desktop is shown)
    private val UNSENT_RETRY_INTERVAL_MS = 100L

    private val queue = new LinkedBlockingQueue[Item]()

    // Held while a batch is being sent (by the sender thread only, see close)
    private val sendLock = new ReentrantLock()

    // Set at exit (beginClose): nothing is sent any more but the ups, so that no button is left
    // pressed by a down sent before
    @volatile private var closing = false

    // The ups that could not be sent even with retries, in order. They are tried again before
    // the next batch, periodically while nothing is queued and at exit, so that no button is
    // left pressed. Written under sendLock.
    @volatile private var unsent: Vector[INPUT] = Vector.empty

    // The latest presses of a button, in their order: the oldest forgotten past MAX_PRESSES (more
    // than a sender held back that long could have queued)
    private final class Presses {
        private val ids = Latest.set[Int](MAX_PRESSES)

        def contains(id: Int): Boolean = ids.contains(id)

        def add(id: Int): Unit = {
            ids -= id
            ids += id
        }

        def remove(id: Int): Boolean = ids.remove(id)
    }

    private val MAX_PRESSES = 16

    // The physical presses of the buttons (the IDs given by the hook, see Windows.pressIdOf), by
    // physical button (0..4): a down resent alone or remapped and its up are matched by them. Under
    // sendLock:
    // - the downs sent alone and not released yet. Several: a press whose up was missed (e.g. the
    //   double trigger's down resent as another button) is still released by the up queued for it
    //   later (Windows.releaseRemappedDowns), after a later press of the button. Those released by
    //   their physical up (Windows.takeResentDownPassed) stay until forgotten (past MAX_PRESSES):
    //   no up is queued for them.
    private val sentPresses = Array.fill(Remap.BUTTON_COUNT)(new Presses)
    // - the downs sent alone or dropped
    private val handledPresses = Array.fill(Remap.BUTTON_COUNT)(new Presses)
    // - an up queued before its down was handled
    private val earlyRelease: Array[Option[Batch]] = Array.fill(Remap.BUTTON_COUNT)(None)

    // With the Pause generation now, to check a wheel event against when it is sent (the other
    // kinds are not checked: see Click and Down). On the hook thread, where the generation changes.
    def enqueue(kind: Kind, inputs: Array[INPUT]): Unit =
        queue.add(Batch(Context.getPauseGeneration, kind, inputs))

    private def sendOne(input: INPUT): Boolean =
        Host.sendInput(input)

    private def sendWithRetry(input: INPUT): Boolean = {
        def loop(n: Int): Boolean = {
            if (sendOne(input))
                true
            else if (n > 0) {
                Thread.sleep(BATCH_INPUT_INTERVAL_MS)
                loop(n - 1)
            }
            else {
                logger.warn("SendInput failed")
                false
            }
        }
        loop(3)
    }

    // Sends the inputs in order (with retries if withRetry); returns the ones that could not be sent
    private def sendInOrder(withRetry: Boolean, inputs: Seq[INPUT]): Vector[INPUT] = {
        val send: INPUT => Boolean = if (withRetry) sendWithRetry else sendOne

        def loop(i: Int): Vector[INPUT] = {
            if (i >= inputs.length)
                Vector.empty
            else {
                if (i > 0) Thread.sleep(BATCH_INPUT_INTERVAL_MS)
                if (send(inputs(i))) loop(i + 1) else inputs.drop(i).toVector
            }
        }
        loop(0)
    }

    private def retryUnsent(withRetry: Boolean): Unit = {
        if (unsent.nonEmpty)
            unsent = sendInOrder(withRetry, unsent)
    }

    // Sends ups after the unsent ones (in order, with retries); the rest stays unsent
    private def sendUps(ups: Seq[INPUT]): Unit = {
        unsent = unsent ++ ups
        retryUnsent(withRetry = true)
    }

    private def isPausedSince(generation: Int): Boolean =
        Context.isPaused || Context.getPauseGeneration != generation

    private def sendRelease(button: Int, press: Int, b: Batch): Unit = {
        sentPresses(button).remove(press)
        sendUps(b.inputs.toSeq)
    }

    private def sendDown(b: Batch, button: Int, press: Int): Unit = {
        handledPresses(button).add(press)

        val sent =
            if (unsent.nonEmpty) {
                // Not before unsent ups: they would be sent after it, releasing it
                logger.debug("InputSender: dropped a down (unsent ups)")
                false
            }
            // Paused (see Down): its up is dropped too (not sent, see Release)
            else if (Context.isPaused) {
                logger.debug("InputSender: dropped a down (Pause)")
                false
            }
            else if (sendOne(b.inputs(0)))
                true
            else {
                logger.warn("InputSender: SendInput failed (down)")
                false
            }

        if (sent) sentPresses(button).add(press)

        // The up of this press was queued before this down was (see sendNow): send it now, or
        // drop it with its down. An earlier press's up is dropped: its down was handled before.
        val early = earlyRelease(button)
        earlyRelease(button) = None
        early.foreach(r => r.kind match {
            case Release(_, p) if p == press && sent =>
                Thread.sleep(BATCH_INPUT_INTERVAL_MS)
                sendRelease(button, press, r)
            case _ =>
                logger.debug("InputSender: dropped an up (its down was not sent)")
        })
    }

    private def sendNow(b: Batch): Unit = {
        // Without retries here: while SendInput keeps failing, retrying before every batch
        // (wheel events while scrolling) would make the queue fall behind
        retryUnsent(withRetry = false)

        b.kind match {
            case Wheel =>
                if (isPausedSince(b.generation))
                    logger.debug("InputSender: dropped a wheel event (Pause)")
                else
                    sendOne(b.inputs(0))
            case Down(button, press) =>
                sendDown(b, button, press)
            case Release(button, press) =>
                if (press != 0 && sentPresses(button).contains(press))
                    sendRelease(button, press, b)
                else if (press != 0 && !handledPresses(button).contains(press))
                    // Its down is still queued (the up came first): wait for it. (If it never
                    // comes, the up is dropped when the next down of the button is handled.)
                    earlyRelease(button) = Some(b)
                else
                    logger.debug("InputSender: dropped an up (its down was not sent)")
            case Click =>
                if (unsent.nonEmpty) {
                    // Ups are still not sent: do not press another button, it could not be
                    // released either, and the old ups would be sent after the new click
                    logger.debug("InputSender: dropped a click (unsent ups)")
                }
                else if (sendOne(b.inputs(0))) {
                    // The down was sent: the rest (the up) must be sent, or the button stays pressed
                    Thread.sleep(BATCH_INPUT_INTERVAL_MS)
                    unsent = unsent ++ sendInOrder(withRetry = true, b.inputs.toSeq.drop(1))
                }
                else
                    logger.warn("InputSender: SendInput failed (click)")
        }
    }

    // At exit only the ups for downs sent before are sent: the ups to send (empty if b is not one).
    // The hooks are removed (or about to be), and nothing drops the up of a down resent alone that
    // was not sent: it is sent only if that down was, or it would be an up without a down.
    private def upsAtExit(b: Batch): Seq[INPUT] = b.kind match {
        case Release(button, press) if press != 0 && sentPresses(button).contains(press) =>
            sentPresses(button).remove(press)
            b.inputs.toSeq
        case _ =>
            logger.debug("InputSender: dropped (closing)")
            Seq.empty
    }

    private def send(b: Batch): Unit = {
        sendLock.lock()
        try {
            if (closing)
                // Sent after the unsent ones when the mark of close comes (closeOnSender)
                unsent = unsent ++ upsAtExit(b)
            else
                sendNow(b)
        }
        finally {
            sendLock.unlock()
        }
    }

    private def retryUnsentIdle(): Unit = {
        sendLock.lock()
        try {
            if (!closing) retryUnsent(withRetry = false)
        }
        finally {
            sendLock.unlock()
        }
    }

    // Called at exit before the hooks are removed: nothing is sent any more but the ups. A down
    // resent after the hooks are removed would not be released if its physical up has come.
    def beginClose(): Unit = {
        closing = true
    }

    // Called at exit after the hooks are removed: waits for the sender thread to handle what is
    // queued, the batch it has taken already included (taken from the queue just before close, it
    // would not be seen by draining the queue here): the ups queued (for downs sent before) are
    // sent after the unsent ones, tried once with retries. The other inputs are dropped.
    def close(): Unit = {
        closing = true
        val done = new CountDownLatch(1)
        queue.add(CloseMark(done))
        if (!done.await(1, TimeUnit.SECONDS))
            logger.warn("InputSender.close: timeout")
    }

    // The sender thread gets the mark of close: everything queued before it has been handled
    private def closeOnSender(mark: CloseMark): Unit = {
        sendLock.lock()
        try {
            retryUnsent(withRetry = true)
        }
        finally {
            sendLock.unlock()
            mark.done.countDown()
        }
    }

    private val senderThread = new Thread(() =>
        while (true) {
            try {
                val retry = !closing && unsent.nonEmpty
                val item = if (retry) queue.poll(UNSENT_RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS) else queue.take()

                item match {
                    case b: Batch => send(b)
                    case mark: CloseMark => closeOnSender(mark)
                    case null => retryUnsentIdle()
                }
            }
            catch {
                case e: Exception => logger.warn(s"InputSender: $e")
            }
        }
    )
    senderThread.setDaemon(true)
    senderThread.start()
}
