package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import scala.collection.immutable.{ TreeMap, TreeSet }

import com.google.gson.JsonObject

// The settings of the devices (mice, trackballs...), common to all the profiles: which ones are
// turned off, W10Wheel not used with them (neither their triggers nor their mappings work), and their
// mappings (Remap). Those in use, made of the settings file (Settings.getDevices: only the devices with
// some settings are in it).
object DeviceSettings {
    // remap: the texts of its mapping (Settings.DEVICE_REMAP_KEYS), only those that are set
    final case class Device(id: String, isScroll: Boolean, remap: Map[String, String])

    // The hardware IDs, in any case
    val idOrder: Ordering[String] = Ordering.comparatorToOrdering(using String.CASE_INSENSITIVE_ORDER)

    def sameId(a: String, b: String): Boolean = a.equalsIgnoreCase(b)

    def idSet(ids: Iterable[String]): TreeSet[String] = TreeSet.from(ids)(using idOrder)
    def idMap[V](entries: Iterable[(String, V)]): TreeMap[String, V] = TreeMap.from(entries)(using idOrder)

    // Those of the document (Settings), on the Swing thread
    def read(root: JsonObject): Vector[Device] =
        Settings.getDevices(root).map { case (id, d) =>
            Device(id, Settings.isScroll(d),
                   Settings.DEVICE_REMAP_KEYS.flatMap(key => Settings.getDeviceText(d, key).map(key -> _)).toMap)
        }

    // The settings in use: replaced whole, on the hook thread (HookThread), which reads them for each
    // event; the Swing thread reads them too. The IDs of the devices that W10Wheel is not used
    // with, kept with them.
    @volatile private var current: Vector[Device] = Vector.empty
    @volatile private var excluded: TreeSet[String] = idSet(Nil)

    // On the hook thread
    def apply(devices: Vector[Device]): Unit = {
        excluded = idSet(devices.filterNot(_.isScroll).map(_.id))
        current = devices
    }

    def getDevices: Vector[Device] = current

    // Whether there is a device that W10Wheel is not used with, and whether that of an ID is one
    def hasExcluded: Boolean = excluded.nonEmpty
    def isExcluded(id: String): Boolean = excluded.contains(id)
}
