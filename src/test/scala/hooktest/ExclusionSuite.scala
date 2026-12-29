package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The excluded programs by their AUMID (Apps, Windows.isExcludedWindowAt): a UWP app, whose
// top-level window is a frame of ApplicationFrameHost.exe, and a packaged program, whose path
// changes at its updates

import com.sun.jna.platform.win32.WinDef.POINT

import Harness._
import Harness.Button._
import Harness.Decision._

class ExclusionSuite extends munit.FunSuite {
    private def isExcludedAt(x: Int, y: Int): Boolean = Windows.isExcludedWindowAt(new POINT(x, y))

    test("a UWP app is excluded by its AUMID, on its frame and in its CoreWindow") {
        reset(DataID.Middle, DataID.None)
        addAppFramePoint(100, 100)
        addAppCorePoint(200, 200)
        // The path of ApplicationFrameHost.exe is not that of the app
        exclude()
        assert(!isExcludedAt(100, 100))
        assert(!isExcludedAt(200, 200))

        Context.ForTests.setExcludedPrograms(Seq(EXCLUDED_PROGRAM, Apps.entryOfApp(UWP_APP)))
        assert(isExcludedAt(100, 100))
        assert(isExcludedAt(200, 200))
        assert(!isExcludedAt(300, 300))

        // The trigger passes there, its up too, as over an excluded program
        assertEquals(down(Middle, 200, 200, 100), Pass)
        assert(!isScrolling)
        assertEquals(up(Middle, 200, 200, 150), Pass)
    }

    test("a packaged program is excluded by its AUMID, not by another app's") {
        reset(DataID.Middle, DataID.None)
        addPackagedPoint(100, 100)
        Context.ForTests.setExcludedPrograms(Seq(Apps.entryOfApp(UWP_APP)))
        assert(!isExcludedAt(100, 100))
        Context.ForTests.setExcludedPrograms(Seq(Apps.entryOfApp(PACKAGED_APP)))
        assert(isExcludedAt(100, 100))
    }

    test("with no app excluded, no AUMID is looked up") {
        reset(DataID.Middle, DataID.None)
        addAppFramePoint(100, 100)
        addPackagedPoint(200, 200)
        exclude()
        assert(!isExcludedAt(100, 100))
        assert(!isExcludedAt(200, 200))
        assertEquals(appIdLookups.get, 0)
    }

    test("with only apps excluded, no path is looked up") {
        reset(DataID.Middle, DataID.None)
        addAppCorePoint(100, 100)
        Context.ForTests.setExcludedPrograms(Seq(Apps.entryOfApp(UWP_APP)))
        assert(isExcludedAt(100, 100))
        assert(!isExcludedAt(300, 300))
        assertEquals(pathLookups.get, 0)
    }

    test("the entries of the apps are kept as written, once, beside the paths") {
        reset(DataID.Middle, DataID.None)
        val app = Apps.entryOfApp(UWP_APP)
        Context.ForTests.setExcludedPrograms(Seq(" AUMID: " + UWP_APP + " ", EXCLUDED_PROGRAM,
                                                 app.toUpperCase(java.util.Locale.ROOT), "aumid:"))
        // "aumid:" alone has no AUMID: kept as a path (never matched), as an older version keeps it
        assertEquals(Context.getExcludedPrograms, Vector(app, EXCLUDED_PROGRAM, "aumid:"))
        assert(Context.exclusions.lookup.ofApp(UWP_APP.toLowerCase(java.util.Locale.ROOT)).isDefined)
        assert(Context.exclusions.lookup.ofPath(app).isEmpty)
    }

    test("an entry is an app's only with its prefix") {
        assertEquals(Apps.appIdOfEntry("aumid:" + UWP_APP), Some(UWP_APP))
        assertEquals(Apps.appIdOfEntry(EXCLUDED_PROGRAM), None)
        assertEquals(Apps.appIdOfEntry("""C:\aumid:""" + UWP_APP), None)
    }
}
