package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The settings of the scroll by program (Context.programSettings): for each program (an entry of
// Apps), only those set for it, used instead of the settings of all the programs, and what a scroll
// uses with them (ScrollSettings).
object ProgramSettings {
    // The range of the scroll speeds (%), as those of all the programs
    val SPEED_LOW = 10
    val SPEED_UP = 200

    // The settings set for a program: None, as for all the programs. Never changed, but replaced.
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
