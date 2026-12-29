package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The settings of the scroll by program (Context.programSettings): for each program (an entry of
// Apps), only those set for it, used instead of the settings of all the programs. How they are
// written in their file (the same as W10Wheel.NET's), and what a scroll uses with them
// (ScrollSettings).
object ProgramSettings {
    // The range of the scroll speeds (%), as those of all the programs
    val SPEED_LOW = 10
    val SPEED_UP = 200

    // The settings set for a program: None, as for all the programs. Never changed, but replaced (the
    // store compares them with those stored).
    final case class Overrides(horizontalScroll: Option[Boolean] = None,
                               verticalScrollSpeed: Option[Int] = None,
                               horizontalScrollSpeed: Option[Int] = None,
                               inertialScroll: Option[Boolean] = None,
                               realWheelMode: Option[Boolean] = None)

    val NoOverrides = Overrides()

    // The programs in the order they were added, each once
    type Programs = Vector[(String, Overrides)]

    // The settings that a program can have of its own, as a scroll uses them: decided when scroll
    // mode starts (Windows.initScroll), kept until it ends
    final case class ScrollSettings(horizontal: Boolean, verticalSpeed: Int, horizontalSpeed: Int,
                                    inertial: Boolean, realWheel: Boolean) {
        // These (of all the programs) with those of a program
        def withOverrides(o: Overrides): ScrollSettings =
            ScrollSettings(horizontal = o.horizontalScroll.getOrElse(horizontal),
                           verticalSpeed = o.verticalScrollSpeed.getOrElse(verticalSpeed),
                           horizontalSpeed = o.horizontalScrollSpeed.getOrElse(horizontalSpeed),
                           inertial = o.inertialScroll.getOrElse(inertial),
                           realWheel = o.realWheelMode.getOrElse(realWheel))
    }

    import Context.ProgramList.keyOf

    // The lines of a file: each program in brackets (the first and the last of its line: a path can
    // have some), then its settings, by their names in the properties file (key=value). Not lines of
    // the properties file: a path can have "#", which starts a comment there. A setting not valid (e.g.
    // out of its range) is as not set. The settings after a program already in, a line in brackets that
    // is not valid, or before the first program, are dropped: never given to another program.
    def parse(lines: Seq[String]): Programs = {
        import scala.collection.mutable
        val programs = mutable.LinkedHashMap.empty[String, (String, mutable.Map[String, String])]
        var current: Option[mutable.Map[String, String]] = None
        lines.map(_.strip).foreach { l =>
            if (l.startsWith("[")) {
                val entry = if (l.length > 2 && l.endsWith("]")) Apps.normalizeEntry(l.substring(1, l.length - 1)) else ""
                val key = keyOf(entry)
                current =
                    if (entry.isEmpty || programs.contains(key)) None
                    else {
                        val values = mutable.Map.empty[String, String]
                        programs(key) = (entry, values)
                        Some(values)
                    }
            }
            else
                l.split("=", 2) match {
                    // The last one of a name, as in the properties file
                    case Array(k, v) => current.foreach(_(k.strip) = v.strip)
                    case _ => ()
                }
        }
        programs.values.map { case (entry, values) =>
            def boolOf(name: String) = values.get(name).flatMap(_.toBooleanOption)
            def speedOf(name: String) = values.get(name).flatMap(_.toIntOption).filter(n => n >= SPEED_LOW && n <= SPEED_UP)
            entry -> Overrides(horizontalScroll = boolOf(DataID.horizontalScroll),
                               verticalScrollSpeed = speedOf(DataID.verticalScrollSpeed),
                               horizontalScrollSpeed = speedOf(DataID.horizontalScrollSpeed),
                               inertialScroll = boolOf(DataID.inertialScroll),
                               realWheelMode = boolOf(DataID.realWheelMode))
        }.toVector
    }

    // The lines written for programs, an empty line between them: a program with none set too (it stays
    // in the list)
    def toLines(programs: Programs): Vector[String] =
        programs.zipWithIndex.flatMap { case ((entry, o), i) =>
            val settings = Seq(DataID.horizontalScroll -> o.horizontalScroll,
                               DataID.verticalScrollSpeed -> o.verticalScrollSpeed,
                               DataID.horizontalScrollSpeed -> o.horizontalScrollSpeed,
                               DataID.inertialScroll -> o.inertialScroll,
                               DataID.realWheelMode -> o.realWheelMode)
            Option.when(i > 0)("").toSeq ++ Seq(s"[$entry]") ++
            settings.collect { case (name, Some(value)) => s"$name=$value" }
        }

    // The settings of an entry (of a program not in, none set)
    def find(entry: String, programs: Programs): Overrides = {
        val key = keyOf(entry)
        programs.collectFirst { case (e, o) if keyOf(e) == key => o }.getOrElse(NoOverrides)
    }

    // The programs as the list of the settings dialog has them now (entries: some added or removed):
    // those that stay keep their settings, those added have none set
    def withEntries(entries: Seq[String], programs: Programs): Programs =
        Context.ProgramList.distinct(entries).map(e => e -> find(e, programs))

    // The settings of an entry changed
    def update(entry: String, change: Overrides => Overrides, programs: Programs): Programs = {
        val key = keyOf(entry)
        programs.map { case (e, o) => e -> (if (keyOf(e) == key) change(o) else o) }
    }
}
