package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The page of the settings by program in the settings dialog, and the settings of the other pages that
// a program needs, as W10Wheel.NET tests them (ProgramSettingsDialogTests). The dialog is built and
// laid out, not shown (as in SettingsDialogSuite), the Swing thread the hook thread too.

import java.awt.{ Component, Container, Dimension, Window }
import java.awt.event.ActionEvent
import java.io.File
import java.nio.file.{ Files, Path }
import javax.swing._

import scala.jdk.CollectionConverters._

import com.formdev.flatlaf.{ FlatClientProperties, FlatLightLaf }

import ProgramSettings._

class ProgramSettingsDialogSuite extends munit.FunSuite {
    private var before: LookAndFeel = null

    override def beforeAll(): Unit = {
        before = UIManager.getLookAndFeel
        SwingUtilities.invokeAndWait(() => FlatLightLaf.setup())
    }

    override def afterAll(): Unit =
        SwingUtilities.invokeAndWait(() => UIManager.setLookAndFeel(before))

    // Also inside another
    private def onEdt[A](f: => A): A =
        if (SwingUtilities.isEventDispatchThread) f
        else {
            var res: Option[scala.util.Try[A]] = None
            SwingUtilities.invokeAndWait(() => res = Some(scala.util.Try(f)))
            res.get.get
        }

    private def all(c: Component): Seq[Component] = c match {
        case parent: Container => c +: parent.getComponents.toSeq.flatMap(all)
        case _ => Seq(c)
    }

    private def set(programs: (String, Overrides)*): Unit = Context.ForTests.setProgramSettings(programs*)
    private def programs: Programs = Context.programSettings.programs
    private def ownOf(entry: String): Overrides = ProgramSettings.find(entry, programs)

    private def fileOf(name: String): Path = Properties.getPath(name)
    private def programsOf(name: String): Path = Properties.getListPath(Properties.PROGRAMS_EXT, name)
    private def deleteFiles(): Unit =
        Option(new File(Properties.USER_DIR).listFiles()).getOrElse(Array.empty[File]).foreach(_.delete())

    private val PAGE = "Program Settings"
    private val HINT = "Select one program to change its settings"
    private val H = "Horizontal Scroll"
    private val V_SPEED = "Vertical scroll speed"
    private val H_SPEED = "Horizontal scroll speed"
    private val INERTIA = "Inertial Scroll"
    private val REAL = "Real Wheel Mode"
    private val NAMES = Seq(H, V_SPEED, H_SPEED, INERTIA, REAL)

    private val A = """C:\Apps\a & b.exe"""
    private val B = """C:\Apps\two.bin"""

    private final class Dialog(val d: SettingsDialog) {
        def components: Seq[Component] = all(d.frame.getContentPane)

        // Shown if the dialog were
        def isShown(c: Component): Boolean =
            c.isVisible && (c.getParent == null || c.getParent.isInstanceOf[Window] || isShown(c.getParent))
        def shown: Seq[Component] = components.filter(isShown)

        // What has been left for later, and what that leaves
        def pump(): Unit = for (_ <- 1 to 4) onEdt(d.frame.validate())

        def showPage(name: String): Unit = {
            onEdt(d.selectPage(name))
            pump()
        }
        def search(text: String): Unit = {
            onEdt(components.collectFirst {
                case t: JTextField if t.getClientProperty(FlatClientProperties.PLACEHOLDER_TEXT) != null => t
            }.get.setText(text))
            pump()
        }
        def pages: Seq[String] = onEdt {
            val nav = components.collectFirst { case l: JList[?] if !l.isInstanceOf[SearchedList] => l }.get
            (0 until nav.getModel.getSize).map(i => nav.getModel.getElementAt(i).toString)
        }

        def shows(text: String): Boolean =
            onEdt(shown.exists { case l: JLabel => l.getText == text; case _ => false })
        def names: Seq[String] = NAMES.filter(shows)

        // The list of the page shown
        def list: JList[?] = onEdt(shown.collectFirst { case l: SearchedList => l }.get)
        def select(indices: Int*): Unit = {
            onEdt(list.setSelectedIndices(indices.toArray))
            pump()
        }
        def selection: Seq[Int] = onEdt(list.getSelectedIndices.toSeq)

        def card(name: String): Option[Card] = onEdt(shown.collect { case c: Card => c }.find(c => all(c).exists {
            case l: JLabel => l.getText == name && isShown(l)
            case _ => false
        }))
        def in(name: String): Seq[Component] = card(name).toSeq.flatMap(c => onEdt(all(c)))
        def combo(name: String): JComboBox[?] = in(name).collectFirst { case c: JComboBox[?] => c }.get
        def texts(name: String): Seq[String] = onEdt {
            val cb = combo(name)
            (0 until cb.getItemCount).map(cb.getItemAt(_).toString)
        }
        def chosen(name: String): String = onEdt(combo(name).getSelectedItem.toString)
        def choose(name: String, i: Int): Unit = {
            onEdt(combo(name).setSelectedIndex(i))
            pump()
        }
        def enabled: Seq[String] = names.filter(n => onEdt(combo(n).isEnabled))
        def sliders: Seq[NumberSlider] = onEdt(shown.collect { case s: NumberSlider => s })
        def slider: NumberSlider = sliders match {
            case Seq(s) => s
            case other => fail(s"${other.size} sliders")
        }
        def refresh(): Unit = {
            onEdt(d.refreshValues())
            pump()
        }
    }

    // On the event dispatch thread
    private def key(c: JComponent, name: String): Unit = {
        val action = c.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(name))
        c.getActionMap.get(action).actionPerformed(new ActionEvent(c, ActionEvent.ACTION_PERFORMED, ""))
    }

    private def load(language: String): Unit = {
        Harness.reset(DataID.RightDrag, DataID.None)
        deleteFiles()
        Files.writeString(fileOf(Properties.DEFAULT_DEF), s"uiLanguage=$language\n")
        Context.setSelectedProperties(Properties.DEFAULT_DEF)
        Context.loadProperties
        deleteFiles()
        Harness.reset(DataID.RightDrag, DataID.None)
    }

    // The settings dialog in English, in the folder of the tests, with the settings made by prepare, a
    // page shown; its files deleted after
    private def withDialog(page: String)(prepare: => Unit)(test: Dialog => Unit): Unit = {
        Harness.reset(DataID.RightDrag, DataID.None)
        val language = Context.getUILanguage
        load(DataID.English)
        try {
            prepare
            HookThread.ForTests.asSwing {
                val dialog = onEdt {
                    val d = Context.ForTests.newSettingsDialog()
                    d.frame.addNotify()
                    d.frame.setSize(new Dimension(940, 700))
                    d.retext()
                    d.frame.validate()
                    new Dialog(d)
                }
                try {
                    dialog.showPage(page)
                    test(dialog)
                }
                finally onEdt {
                    try dialog.d.close()
                    finally dialog.d.frame.dispose()
                }
            }
        }
        finally load(language)
    }

    private def withPrograms(programs: (String, Overrides)*)(test: Dialog => Unit): Unit =
        withDialog(PAGE)(set(programs*))(test)

    test("the page is after VH Adjuster, before the excluded programs") {
        withPrograms() { d =>
            assertEquals(d.pages.dropWhile(_ != "VH Adjuster").take(3), Seq("VH Adjuster", PAGE, "Excluded Programs"))
            assert(d.shows(HINT))
        }
    }

    test("the settings are shown while one program is selected") {
        withPrograms(A -> NoOverrides, B -> Overrides(verticalScrollSpeed = Some(50))) { d =>
            assert(d.shows(HINT))
            assertEquals(d.names, Nil)
            d.select(0)
            assert(!d.shows(HINT))
            assertEquals(d.names, NAMES)
            assert(d.shows("Settings of a & b.exe"))
            for (name <- NAMES) assert(d.chosen(name).startsWith("Global setting ("), name)
            assertEquals(d.sliders, Nil)
            d.select(1)
            assert(d.shows("Settings of two.bin"))
            assertEquals(d.chosen(V_SPEED), "Custom")
            assertEquals(onEdt(d.slider.getValue), 50)
            d.select(0, 1)
            assert(d.shows(HINT))
            assertEquals(d.names, Nil)
            // Nothing set by showing them
            assertEquals(programs, Vector(A -> NoOverrides, B -> Overrides(verticalScrollSpeed = Some(50))))
            assert(!Files.exists(fileOf(Properties.DEFAULT_DEF)))
            // The last ones removed
            onEdt(d.components.collect { case b: JButton if b.getText == "Remove" && d.isShown(b) => b }.head.doClick(0))
            d.pump()
            assertEquals(programs, Vector.empty)
            assert(d.shows(HINT))
            assertEquals(d.names, Nil)
        }
    }

    test("a setting is chosen for the program selected, which stays selected") {
        withPrograms(A -> NoOverrides, B -> NoOverrides) { d =>
            d.select(0)
            assertEquals(d.texts(H), Seq("Global setting (On)", "On", "Off"))
            assertEquals(d.texts(V_SPEED), Seq("Global setting (100%)", "Custom"))
            assertEquals(d.texts(REAL), Seq("Global setting (Off)", "On", "Off"))
            d.choose(INERTIA, 1)
            d.choose(V_SPEED, 1)
            d.choose(H, 2)
            assertEquals(d.selection, Seq(0))
            assertEquals(ownOf(A), Overrides(inertialScroll = Some(true), verticalScrollSpeed = Some(100),
                                             horizontalScroll = Some(false)))
            assertEquals(ownOf(B), NoOverrides)
            // Stored at once
            assertEquals(parse(Files.readAllLines(programsOf(Properties.DEFAULT_DEF)).asScala.toSeq), programs)
            // Its own value until the global one is chosen
            d.choose(H, 0)
            assertEquals(ownOf(A).horizontalScroll, None)
            d.choose(V_SPEED, 0)
            assertEquals(d.sliders, Nil)
            assertEquals(ownOf(A), Overrides(inertialScroll = Some(true)))
        }
    }

    test("the global values are those of the settings, the first of a speed of its own too") {
        withDialog(PAGE) {
            Context.ForTests.setNumber(DataID.verticalScrollSpeed, 55)
            Context.ForTests.setBoolean(DataID.horizontalScroll, false)
            set(A -> NoOverrides)
        } { d =>
            d.select(0)
            assertEquals(d.chosen(V_SPEED), "Global setting (55%)")
            assertEquals(d.chosen(H), "Global setting (Off)")
            def width = onEdt(d.combo(V_SPEED).getWidth)
            val before = width
            d.choose(V_SPEED, 1)
            assertEquals(ownOf(A).verticalScrollSpeed, Some(55))
            onEdt(key(d.slider, "RIGHT"))
            assertEquals(ownOf(A).verticalScrollSpeed, Some(65))
            // The current choice chosen again: no change
            d.choose(V_SPEED, 1)
            assertEquals(ownOf(A).verticalScrollSpeed, Some(65))
            // Changed in another page (or by a command)
            Context.ForTests.setNumber(DataID.verticalScrollSpeed, 200)
            d.refresh()
            d.choose(V_SPEED, 0)
            assertEquals(d.chosen(V_SPEED), "Global setting (200%)")
            assertEquals(width, before)
        }
    }

    test("the number of a slider stays with its program when another is selected") {
        withPrograms(A -> Overrides(verticalScrollSpeed = Some(50)), B -> Overrides(verticalScrollSpeed = Some(150))) { d =>
            d.select(0)
            val slider = d.slider
            val list = d.list
            onEdt {
                // Not stored yet, the other selected
                key(slider, "RIGHT")
                list.setSelectedIndex(1)
                // Until it is shown the control is of the program it shows
                key(slider, "RIGHT")
            }
            assertEquals(programs, Vector(A -> Overrides(verticalScrollSpeed = Some(70)), B -> Overrides(verticalScrollSpeed = Some(150))))
            d.pump()
            assertEquals(onEdt(slider.getValue), 150)
            onEdt(key(slider, "LEFT"))
            assertEquals(programs, Vector(A -> Overrides(verticalScrollSpeed = Some(70)), B -> Overrides(verticalScrollSpeed = Some(140))))
        }
    }

    test("a setting of a program without a use is gray or not shown, its value kept") {
        val own = Overrides(verticalScrollSpeed = Some(50), horizontalScrollSpeed = Some(60), inertialScroll = Some(true))
        withPrograms(A -> own) { d =>
            d.select(0)
            assertEquals(d.enabled, NAMES)
            // Real Wheel Mode: the speeds and the inertia gray, the sliders too
            d.choose(REAL, 1)
            assertEquals(d.names, NAMES)
            assertEquals(d.enabled, Seq(H, REAL))
            assertEquals(onEdt(d.sliders.map(s => (s.getValue, s.isEnabled))).sorted, Seq((50, false), (60, false)))
            // Without the horizontal scroll: not its speed
            d.choose(H, 2)
            assert(!d.shows(H_SPEED))
            assertEquals(ownOf(A), own.copy(realWheelMode = Some(true), horizontalScroll = Some(false)))
            d.choose(REAL, 0)
            d.choose(H, 0)
            assertEquals(d.enabled, NAMES)
            assertEquals(ownOf(A), own)
            assertEquals(d.chosen(H_SPEED), "Custom")
            // By the settings of all, if it has none of its own
            Context.ForTests.setBoolean(DataID.realWheelMode, true)
            Context.ForTests.setBoolean(DataID.horizontalScroll, false)
            d.refresh()
            assertEquals(d.enabled, Seq(H, REAL))
            assert(!d.shows(H_SPEED))
            d.choose(REAL, 2)
            d.choose(H, 1)
            assertEquals(d.enabled, NAMES)
        }
    }

    test("the settings shown follow a load with the same programs, and change nothing") {
        withPrograms(A -> Overrides(verticalScrollSpeed = Some(50)), B -> NoOverrides) { d =>
            val other = Vector(A -> Overrides(verticalScrollSpeed = Some(150), realWheelMode = Some(true)), B -> NoOverrides)
            Files.writeString(fileOf("Test"), "uiLanguage=en\nverticalScrollSpeed=80\npollTimeout=300\n")
            Files.write(programsOf("Test"), toLines(other).asJava)
            d.select(0)
            onEdt(Context.switchPropertiesTo("Test"))
            d.refresh()
            assertEquals(d.selection, Seq(0))
            assertEquals(d.chosen(REAL), "On")
            assertEquals(onEdt(d.slider.getValue), 150)
            assertEquals(programs, other)
            // The program no longer in the list
            set(B -> NoOverrides)
            Context.ForTests.setNumber(DataID.pollTimeout, 250)
            d.refresh()
            assert(d.shows(HINT))
            assertEquals(Context.getPollTimeout, 250)
            assertEquals(programs, Vector(B -> NoOverrides))
        }
    }

    test("the search finds the page by its texts, not by the settings of a program") {
        withPrograms(A -> NoOverrides) { d =>
            for (text <- NAMES ++ Seq("inertialScroll", "horizontalScroll", "Global setting", "Custom")) {
                d.search(text)
                assert(!d.pages.contains(PAGE), text)
            }
            for (text <- Seq(PAGE, "Settings by Program", "settings of their own")) {
                d.search(text)
                assertEquals(d.pages, Seq(PAGE), text)
                assert(d.shows(HINT))
                assertEquals(d.names, Nil)
                d.select(0)
                assert(!d.shows(HINT))
                assertEquals(d.names, NAMES)
                assertEquals(d.sliders, Nil)
                d.select()
            }
        }
    }

    test("the title is on one line in the page, its end left out") {
        val long = """C:\Apps\""" + "w" * 180 + ".exe"
        withPrograms(long -> NoOverrides) { d =>
            d.select(0)
            onEdt {
                val title = d.shown.collectFirst { case l: JLabel if Option(l.getText).exists(_.startsWith("Settings of ")) => l }.get
                assert(title.getHeight < 2 * title.getFontMetrics(title.getFont).getHeight, s"${title.getHeight}")
                // Not wider than the page, nor the cards of the settings than that of the list
                val widths = d.shown.collect { case c: Card => c.getWidth }.distinct
                assertEquals(widths.size, 1, s"$widths")
                assert(title.getWidth <= widths.head)
                assert(widths.head < d.d.frame.getWidth)
            }
        }
    }

    test("each text of the page has its translation") {
        for (text <- Seq(PAGE, "Settings by Program", HINT, "Settings of {0}", "Global setting ({0})", "On", "Off", "Custom",
                         "Speed", "Select windows to add", "Select programs to add",
                         "The program settings file could not be read: changes are not saved",
                         "The changes could not be saved to the program settings file") ++ NAMES)
            assertNotEquals(Locale.convLang(DataID.Japanese, text), text)
    }

    // The settings of the other pages

    private val REVERSE_H = "Reverse Horizontal Scroll"
    private val V_THRESHOLD = "Vertical scroll threshold"
    private val H_THRESHOLD = "Horizontal scroll threshold"
    private val TABLE = "Accel Table"
    private val WHEEL_DELTA = "Wheel delta"
    private val V_MOVE = "Vertical move per notch"
    private val H_MOVE = "Horizontal move per notch"
    private val ADJUSTER = "VH Adjuster"
    private val VERTICAL_FIRST = "Prefer vertical first"
    private val FIRST_MIN = "First direction threshold"
    private val STRENGTH = "Strength"

    private val SCROLL = Seq(REVERSE_H, V_SPEED, H_SPEED, INERTIA, STRENGTH, V_THRESHOLD, H_THRESHOLD)
    private val NOTCH = Seq(WHEEL_DELTA, V_MOVE, H_MOVE, "Quick first response", "Quick turn response", "Notch Sound",
                            "Notch sound volume")

    // The settings shown in a page, and whether each can be changed
    private def stateOf(d: Dialog, page: String, names: Seq[String]): Seq[(String, Boolean)] = {
        d.showPage(page)
        for (name <- names if d.card(name).isDefined) yield {
            val inputs = d.in(name)
            // The strength of the inertia: apart from its switch, in the same card
            val input = if (name == STRENGTH) inputs.collectFirst { case s: NumberSlider => s }
                        else inputs.collectFirst { case t: ToggleSwitch => t }
                            .orElse(inputs.collectFirst { case c @ (_: NumberSlider | _: JSpinner) => c })
            name -> onEdt(input.get.isEnabled)
        }
    }

    // Of all these pages with the settings common (horizontal, real wheel, inertia, VH Adjuster) and the
    // programs: the names shown and enabled, and those shown and disabled
    private def usesWith(horizontal: Boolean, realWheel: Boolean, inertia: Boolean, adjuster: Boolean)
                        (programs: Overrides*): (Seq[String], Seq[String]) = {
        var states = Seq.empty[(String, Boolean)]
        withDialog("Scroll") {
            Context.ForTests.setBoolean(DataID.horizontalScroll, horizontal)
            Context.ForTests.setBoolean(DataID.realWheelMode, realWheel)
            Context.ForTests.setBoolean(DataID.inertialScroll, inertia)
            Context.ForTests.setBoolean(DataID.vhAdjusterMode, adjuster)
            Context.ForTests.setBoolean(DataID.notchSound, true)
            set(programs.zipWithIndex.map { case (o, i) => s"C:\\Apps\\$i.exe" -> o }*)
        } { d =>
            def named(states: Seq[(String, Boolean)], page: String) =
                states.map { case (name, b) => (if (name == "Enabled") page else name) -> b }
            states = stateOf(d, "Scroll", SCROLL) ++ named(stateOf(d, TABLE, Seq("Enabled")), TABLE) ++
                stateOf(d, REAL, NOTCH) ++ named(stateOf(d, ADJUSTER, Seq("Enabled", VERTICAL_FIRST, FIRST_MIN)), ADJUSTER)
        }
        val (on, off) = states.partition(_._2)
        (on.map(_._1), off.map(_._1))
    }

    private val REAL_ONLY = Overrides(realWheelMode = Some(true))

    test("with no program the settings of the other pages are by those of all") {
        assertEquals(usesWith(true, false, false, false)(),
                     (Seq(REVERSE_H, V_SPEED, H_SPEED, INERTIA, V_THRESHOLD, H_THRESHOLD, TABLE, ADJUSTER), Seq()))
        assertEquals(usesWith(true, true, true, false)(),
                     (Seq(REVERSE_H, V_THRESHOLD, H_THRESHOLD) ++ NOTCH ++ Seq(ADJUSTER),
                      Seq(V_SPEED, H_SPEED, INERTIA, STRENGTH, TABLE)))
        assertEquals(usesWith(false, false, false, true)(), (Seq(V_SPEED, INERTIA, V_THRESHOLD, TABLE), Seq(ADJUSTER)))
        assertEquals(usesWith(true, false, false, true)(),
                     (Seq(REVERSE_H, V_SPEED, H_SPEED, INERTIA, TABLE, ADJUSTER, VERTICAL_FIRST, FIRST_MIN),
                      Seq(V_THRESHOLD, H_THRESHOLD)))
        // A program with no setting of its own changes nothing
        assertEquals(usesWith(false, true, false, true)(NoOverrides), usesWith(false, true, false, true)())
    }

    test("a setting used only in the scroll of a program is shown and can be changed") {
        // Real Wheel Mode of a program
        assertEquals(usesWith(true, false, false, false)(REAL_ONLY),
                     (Seq(REVERSE_H, V_SPEED, H_SPEED, INERTIA, V_THRESHOLD, H_THRESHOLD, TABLE) ++ NOTCH ++ Seq(ADJUSTER), Seq()))
        // Out of it, the horizontal scroll and VH Adjuster with it
        assertEquals(usesWith(false, true, false, true)(Overrides(horizontalScroll = Some(true), realWheelMode = Some(false))),
                     (Seq(REVERSE_H, V_SPEED, H_SPEED, INERTIA, V_THRESHOLD, TABLE) ++ NOTCH.filter(_ != H_MOVE) ++
                      Seq(ADJUSTER, VERTICAL_FIRST, FIRST_MIN), Seq(H_THRESHOLD, H_MOVE)))
    }

    test("both conditions of a setting are to be of the same scroll") {
        // The horizontal scroll in one, Real Wheel Mode in another: no horizontal notch
        val (on, off) = usesWith(true, false, false, false)(REAL_ONLY.copy(horizontalScroll = Some(false)))
        assert(on.contains(V_MOVE))
        assertEquals(off, Seq(H_MOVE))
        assertEquals(usesWith(false, false, false, false)(REAL_ONLY, Overrides(horizontalScroll = Some(true)))._2, Seq(H_MOVE))
        // The horizontal speed: out of Real Wheel Mode in the scroll with the horizontal one
        val (on2, off2) = usesWith(false, false, false, false)(REAL_ONLY.copy(horizontalScroll = Some(true)))
        assert(on2.contains(V_SPEED))
        assertEquals(off2, Seq(H_SPEED))
    }

    test("the threshold of a program without the horizontal scroll can be changed, VH Adjuster not used there") {
        val (on, off) = usesWith(true, false, false, true)(Overrides(horizontalScroll = Some(false)))
        assert(on.contains(V_THRESHOLD))
        assertEquals(off, Seq(H_THRESHOLD))
    }

    test("a setting is not used by a program with its own") {
        val own = Overrides(verticalScrollSpeed = Some(50), horizontalScrollSpeed = Some(50), inertialScroll = Some(true),
                            realWheelMode = Some(false))
        // Real Wheel Mode for all: the strength of the program only, not its speeds nor the switch
        val (on, off) = usesWith(true, true, false, false)(own)
        assert(on.contains(STRENGTH))
        assert(on.contains(TABLE))
        assertEquals(off, Seq(V_SPEED, H_SPEED, INERTIA))
        // One more without them
        val (on2, off2) = usesWith(true, true, false, false)(own, Overrides(realWheelMode = Some(false)))
        for (name <- Seq(V_SPEED, H_SPEED, INERTIA, STRENGTH)) assert(on2.contains(name), name)
        assertEquals(off2, Nil)
        // The horizontal scroll only in programs with their own speed of it: that of all is not shown
        val withH = Overrides(horizontalScroll = Some(true), horizontalScrollSpeed = Some(50))
        def shown(programs: Overrides*) = {
            val (on, off) = usesWith(false, false, false, false)(programs*)
            on ++ off
        }
        assert(!shown(withH, withH).contains(H_SPEED))
        assert(shown(withH, withH).contains(REVERSE_H))
        assert(shown(withH, withH.copy(horizontalScrollSpeed = None)).contains(H_SPEED))
    }

    test("the other pages follow a setting chosen for a program") {
        withPrograms(A -> NoOverrides) { d =>
            d.select(0)
            def notch = stateOf(d, REAL, Seq(V_MOVE))
            assertEquals(notch, Nil)
            for ((choice, expected) <- Seq(1 -> Seq(V_MOVE -> true), 0 -> Nil)) {
                d.showPage(PAGE)
                d.choose(REAL, choice)
                assertEquals(notch, expected)
            }
        }
    }
}
