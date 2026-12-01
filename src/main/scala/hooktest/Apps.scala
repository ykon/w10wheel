package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The excluded programs (Context.setExcludedPrograms) as the settings dialog shows and adds them:
// the full path of a program (.exe), or an app (UWP, or a packaged program such as the Notepad of
// Windows 11) by its AUMID, written "aumid:<AUMID>" (the path of a packaged program changes at
// each of its updates, and the window of a UWP app is often of ApplicationFrameHost.exe, the same
// for all of them). The same lines as W10Wheel.NET's. An older version keeps such a line as a
// path, which matches no program.
object Apps {
    private val APP_PREFIX = "aumid:"

    def entryOfApp(appId: String): String = APP_PREFIX + appId

    // The AUMID of an entry of an app (its prefix in any case, the spaces after it ignored)
    def appIdOfEntry(entry: String): Option[String] = {
        if (entry.regionMatches(true, 0, APP_PREFIX, 0, APP_PREFIX.length)) {
            val id = entry.substring(APP_PREFIX.length).strip
            if (id.isEmpty) None else Some(id)
        }
        else
            None
    }

    // An entry as it is kept: an app's with the prefix as written by entryOfApp
    def normalizeAppEntry(entry: String): Option[String] =
        appIdOfEntry(entry).map(entryOfApp)
}
