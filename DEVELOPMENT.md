# Development

How to build, test and release W10Wheel. For using it, see the [README](README.md).

## Requirements

- Windows 10 / 11 (x64)
- JDK 25
- [sbt](https://www.scala-sbt.org/) 2.1
- PowerShell 7 (`pwsh`), for the scripts
- [Inno Setup 6](https://jrsoftware.org/isinfo.php) (`winget install JRSoftware.InnoSetup`), for the installer only
- For the [E2E tests](#e2e-tests) only:
  - [.NET 11 SDK](https://dotnet.microsoft.com/download/dotnet/11.0), to build the test agent
  - Windows Sandbox with `wsb.exe` (Windows 11 24H2 or later)

## Source

W10Wheel is written in Scala 3 with Swing ([FlatLaf](https://www.formdev.com/flatlaf/)) and calls Windows through [JNA](https://github.com/java-native-access/jna).

| Folder | |
|---|---|
| `src/main/` | The program |
| `src/test/` | The tests (MUnit) |
| `src/release/`, `src/e2e/` | What differs between a release and the E2E test build |
| `src/nolog/`, `src/log/` | What differs between a build without the log (every release) and one with it |
| `dist/` | The packaging scripts and the installer (Inno Setup) |
| `dist/release-notes/` | The release notes of each version |
| `icon/` | The program icon |
| `target/` | The output of sbt and the scripts (not in Git) |

W10Wheel also has a [.NET version](https://github.com/ykon/w10wheel.net) and a [Rust version](https://github.com/ykon/w10wheel.rs). They share the settings file (`.W10Wheel.json`; its samples in `src/test/settings-samples/` are the same in the three repositories), the commands (`--sendPause` and so on), the lock file that prevents a second instance, and the name of the auto start task, so changes to any of these must be made in all three.

How the code is organized:

- The hook thread (`HookThread.scala`, the main thread) owns the hooks and updates the settings and the state of the triggers. The Swing thread manages the tray icon and the dialogs. The sender thread (`InputSender.scala`) sends the simulated input.
- The triggers call Windows through `Host.scala`, which the tests replace.

## Run

```powershell
sbt run
```

Only one W10Wheel can run at a time, so exit the running one first.

**Restart as administrator** and **Auto start** need the packaged `W10Wheel.exe`, so they are not available with `sbt run`. To try what else needs administrator rights, such as the button remapping, use `sbt --server run` in a terminal running as administrator.

### Log

The log is for development only: a release does not contain it. The system property `w10wheel.log`, given to sbt, builds W10Wheel with the log and sets its level (`debug`, `info` or `warn`). It is written to stderr, or appended to the file given by `w10wheel.logFile`.

```powershell
sbt --server '-Dw10wheel.log=debug' run
```

`--server` starts a new sbt: without it, one already running in the background may be used, which does not get the option. PowerShell needs the quotes: it would split the option at the dot.

With the keyboard trigger on, the `debug` log includes the virtual-key codes of all the keys you press, not only the trigger. Do not type passwords while logging, and check the log before sharing it.

## Test

```powershell
sbt test
```

The tests replace the calls to Windows, so they send no input and do not move the cursor.

### E2E tests

The E2E tests are in the repository of the .NET version, which must be next to this one (`../w10wheel.net`). They run W10Wheel in Windows Sandbox, where a test agent moves the mouse and clicks:

```powershell
pwsh ../w10wheel.net/E2E/Run-E2E.ps1 -Versions java
```

See its [DEVELOPMENT.md](https://github.com/ykon/w10wheel.net/blob/master/DEVELOPMENT.md#e2e-tests) for the details. CI does not run these tests: run them before a release.

## Package

```powershell
pwsh dist/build-portable-zip.ps1
```

`JAVA_HOME` must be set to a JDK 25. This writes the distribution files to `target/jpackage/`:

- `W10Wheel-<version>-x64.zip`
- `W10Wheel-<version>-x64-setup.exe`

Without Inno Setup 6, only the zip is made.

## Documents

- `README.md` is the documentation for users. It describes the latest release: how to get W10Wheel, and what differs from the .NET version.
- `README.ja.md` is its translation, with the same sections in the same order. Update both together.
- How to use W10Wheel is only in the [README of the .NET version](https://github.com/ykon/w10wheel.net/blob/master/README.md). If this version does not work as described there, add it to the differences, and remove it when it does.
- W10Wheel opens these two files on GitHub from its About page (`Locale.readmeUrl`), so do not rename them.
- The master branch is what users read, so push documentation of new features together with their release.

## Release

1. Update the version in `build.sbt`.
2. Write the release notes in `dist/release-notes/vX.Y.Z.md` (the build of a tag fails without them), and update `README.md` and `README.ja.md` if needed.
3. Run the [E2E tests](#e2e-tests).
4. Commit to `master` and push it: `git push origin master`.
5. Push a tag that matches the version: `git tag vX.Y.Z` and `git push origin vX.Y.Z`.
6. GitHub Actions runs the tests, builds the zip and the installer, and creates a draft release with them and the release notes. Review the draft on GitHub and publish it.
