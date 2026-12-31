package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import javax.swing.SwingUtilities

import scala.collection.mutable

// The names of the products of the devices (Devices.list), for the dialog that shows them: on the Swing
// thread. Looked up on another thread, by hardware ID, and kept, also of a device removed meanwhile.
object DeviceNames {
    private val names = mutable.TreeMap.empty[String, String](using DeviceSettings.idOrder)
    private val asked = mutable.TreeSet.empty[String](using DeviceSettings.idOrder)

    // The name of a device, None if it has none, or is not known yet: the dialog is told when it is
    // (Devices.setChanged)
    def find(d: Devices.Info): Option[String] = {
        d.path.foreach(path =>
            if (asked.add(d.id))
                Host.runApart(() =>
                    Host.productName(path).foreach(name =>
                        SwingUtilities.invokeLater(() => {
                            names(d.id) = name
                            Devices.tellChanged()
                        }))))
        names.get(d.id)
    }

    // The dialog is shown: a name that could not be read is asked again
    def askAgain(): Unit = asked.filterInPlace(names.contains)

    private[hooktest] object ForTests {
        def reset(): Unit = {
            names.clear()
            asked.clear()
        }
    }
}
