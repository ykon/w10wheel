package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The items of a list of the settings dialog (SettingsPage.addList) looked up (describe) by a few
// threads: those removed while they wait are not looked up, the title of one selected follows

import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, TimeUnit }
import javax.swing.{ JLabel, JPanel, JSpinner, SwingUtilities }

import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters._

class ListLookupSuite extends munit.FunSuite {
    private def onEdt[A](f: => A): A = {
        var res: Option[A] = None
        SwingUtilities.invokeAndWait(() => res = Some(f))
        res.get
    }

    test("an item removed while it waits is not looked up: the others are, not kept waiting") {
        val busy = (1 to 4).map(i => s"busy $i")
        val removed = (1 to 4).map(i => s"removed $i")
        val released = new CountDownLatch(1)
        // Never answered while the test runs (e.g. a network path)
        val never = new CountDownLatch(1)
        val described = new ConcurrentLinkedQueue[String]()
        def describe(item: String): (String, Boolean) = {
            described.add(item)
            if (busy.contains(item)) released.await(10, TimeUnit.SECONDS)
            else if (removed.contains(item)) never.await(10, TimeUnit.SECONDS)
            (item, true)
        }

        @volatile var items: Seq[String] = busy ++ removed
        val bindings = ArrayBuffer.empty[Binding]
        onEdt {
            val page = new SettingsPage(identity, new JPanel(new java.awt.GridBagLayout), b => bindings += b,
                                        () => false, () => (), () => (), (_, _, _) => (), () => false,
                                        ArrayBuffer.empty[JSpinner], () => (), f => f())
            page.addList(() => items, items = _, Seq.empty, "Remove", _ == _, describe)
            bindings.foreach(_.refresh())
        }
        try {
            // The busy ones looked up, the others waiting for them
            val until = System.nanoTime() + 10_000_000_000L
            while (described.size < busy.length && System.nanoTime() < until)
                Thread.sleep(10)
            assertEquals(described.asScala.toSet, busy.toSet)

            items = busy :+ "added"
            onEdt(bindings.foreach(_.refresh()))
            released.countDown()

            while (!described.contains("added") && System.nanoTime() < until)
                Thread.sleep(10)
            assert(described.contains("added"), s"described: ${described.asScala.toList}")
            assertEquals(described.asScala.filter(removed.contains).toList, Nil)
        }
        finally {
            released.countDown()
            never.countDown()
        }
    }

    test("the title of the settings of an item has its name once it is looked up") {
        val released = new CountDownLatch(1)
        def describe(item: String): (String, Boolean) = {
            released.await(10, TimeUnit.SECONDS)
            (s"Name of $item", true)
        }
        val panel = new JPanel(new java.awt.GridBagLayout)
        val bindings = ArrayBuffer.empty[Binding]
        def all(c: java.awt.Component): Seq[java.awt.Component] = c match {
            case parent: java.awt.Container => c +: parent.getComponents.toSeq.flatMap(all)
            case _ => Seq(c)
        }
        def list = all(panel).collectFirst { case l: SearchedList => l }.get
        def titles = onEdt(all(panel).collect { case l: JLabel if Option(l.getText).exists(_.startsWith("Settings: ")) => l.getText })
        onEdt {
            val page = new SettingsPage(identity, panel, b => bindings += b,
                                        () => false, () => (), () => (), (_, _, _) => (), () => false,
                                        ArrayBuffer.empty[JSpinner], () => (), f => f())
            page.addList(() => Seq("a", "b"), _ => (), Seq.empty, "Remove", _ == _, describe,
                         details = Some(new ListDetails((_, text) => s"Settings: $text", "Select one", (_, _) => ())))
            bindings.foreach(_.refresh())
            list.setSelectedIndex(1)
        }
        try {
            // What the selection has left for later
            onEdt(())
            assertEquals(titles, Seq("Settings: b"))
            released.countDown()
            val until = System.nanoTime() + 10_000_000_000L
            while (titles != Seq("Settings: Name of b") && System.nanoTime() < until)
                Thread.sleep(10)
            assertEquals(titles, Seq("Settings: Name of b"))
            assertEquals(onEdt(list.getSelectedIndex), 1)
        }
        finally released.countDown()
    }
}
