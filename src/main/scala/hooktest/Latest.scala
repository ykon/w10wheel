package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import scala.collection.mutable
import scala.jdk.CollectionConverters._

// The latest keys put, in their order (the insertion order of LinkedHashMap): the oldest forgotten
// past max (removeEldestEntry). A key put again keeps its place: removed first, it is the latest.
object Latest {
    private final class Bounded[K, V](max: Int) extends java.util.LinkedHashMap[K, V] {
        override protected def removeEldestEntry(eldest: java.util.Map.Entry[K, V]): Boolean = size > max
    }

    def map[K, V](max: Int): mutable.Map[K, V] =
        new Bounded[K, V](max).asScala

    def set[A](max: Int): mutable.Set[A] =
        java.util.Collections.newSetFromMap(new Bounded[A, java.lang.Boolean](max)).asScala
}
