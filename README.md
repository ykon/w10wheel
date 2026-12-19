# W10Wheel
W10Wheel is the Mouse Wheel Simulator for Windows.  
Written in Scala and running on Java. [W10Wheel.NET](https://github.com/ykon/w10wheel.net) is its .NET (F#) port.  
It has also been ported to Rust: [W10Wheel.rs](https://github.com/ykon/w10wheel.rs).
## Supported
Windows 10 / 11 (x64).  
Bundled with a Java 25 runtime (separate Java installation is not required).
### Scroll inactive windows
Enable the Windows option to scroll inactive windows when hovering over them.
- Windows 11: Settings > Bluetooth & devices > Mouse > "Scroll inactive windows when hovering over them"
- Windows 10: Settings > Devices > Mouse > "Scroll inactive windows when I hover over them"
## Download
Download one of these from [Releases](https://github.com/ykon/w10wheel/releases):
- `W10Wheel-<version>-x64-setup.exe`: the installer
- `W10Wheel-<version>-x64.zip`: the zip

### Installer
Run `setup.exe`: W10Wheel is installed in Program Files and added to the Start menu (administrator rights required).
To update, run the new `setup.exe` (a running W10Wheel, the zip too, is closed).
If you registered the auto start from the zip, run the installed W10Wheel as administrator and turn the auto start on in the General page of the settings (the old registration is replaced).
Uninstall it from Settings > Apps; the auto start registered by W10Wheel is removed too.
Your settings files (`.W10Wheel.properties` etc.) stay in your user folder. To remove them, open `%USERPROFILE%` in File Explorer after uninstalling and delete the `.W10Wheel.*` files.
### Zip
Extract it to any folder and run `W10Wheel.exe`. Keep `W10Wheel.exe` together with the `app` and `runtime` folders next to it: it cannot be moved alone.
### SmartScreen
`W10Wheel.exe` and `setup.exe` are not code-signed, so Windows SmartScreen may show "Windows protected your PC" when you run it for the first time.
If you downloaded it from the Releases page above, click "More info" and then "Run anyway".
In Microsoft Edge, the download of `setup.exe` may be blocked as "not commonly downloaded": click it in the downloads list, then the arrow next to "Delete", and choose "Keep anyway" (the zip is not blocked this way).
## Upgrading from 2.7
- Exit the running W10Wheel first (tray menu > Exit).
- Extract the new zip to a new folder instead of overwriting the old version (a single `W10Wheel.exe` that needed Java to be installed).
- Your settings files (`.W10Wheel*.properties` in your user folder) are kept and used as they are.
- If you start W10Wheel from a shortcut (e.g. in the Startup folder), change its target to the new `W10Wheel.exe`.
## Usage
Right-click the tray icon and choose Settings... to open the settings dialog: a change is applied and saved at once.  
Double-click the tray icon (or choose Pause) to pause W10Wheel. The dialog and the menu follow the light or dark mode of Windows apps.  
Mouse software that installs its hook after W10Wheel (e.g. X-Mouse Button Control, which remaps buttons) stops the mouse triggers: W10Wheel installs its hooks again after a resume from sleep and an unlock (unless "Install the hooks again after a resume or an unlock" is turned off in the settings dialog, General: `reinstallHooks`). If the triggers stop otherwise (e.g. that software turned off and on), pause W10Wheel and resume it: this installs the hooks again. The keyboard hook is removed while paused.  
A Drag trigger pressed with a key checked in Not with (settings dialog, Trigger: `ignoreDragWithShift`, `ignoreDragWithCtrl`, `ignoreDragWithAlt`, `ignoreDragWithWin`) is not a trigger: the button works as it is, e.g. for the Alt + right drag of another tool.  
Not running as administrator, W10Wheel does not work in the windows of programs that run as administrator: it asks at startup to restart as administrator (also in the settings dialog, General).  
Properties file is stored in the user directory.  
Scrolling can be disabled in the windows of chosen programs in the settings dialog (Excluded Programs), as in W10Wheel.NET: the window under the cursor is checked when a trigger is pressed, and the buttons and keys work as usual there. Add from Window... adds the program of an open window: a UWP app (e.g. Calculator, Settings) or a packaged app (e.g. the Notepad of Windows 11) is added by its ID (AUMID), so it stays excluded after the app is updated. Its windows can be filtered by a text typed in Filter, and the entry of the window selected (its full path, or its AUMID) is shown under the list. Browse... adds a program (.exe). The list is kept per properties in `.W10Wheel.exclusions` (Default) or `.W10Wheel.<name>.exclusions`, one entry per line: the full path of a program, or `aumid:` followed by the AUMID of an app.  
Mouse buttons can be replaced with other buttons (e.g. Right as Middle, X1 as Right, or a button disabled) in the remap settings dialog (tray menu > Remap Settings...), as in W10Wheel.NET: the changes are saved and applied by Apply. It works only as administrator, and not while paused. The triggers are judged on the physical buttons. The mapping is shared by all properties, in `.W10Wheel.remap`.

The default trigger is RightDragTrigger: hold the right button and move to scroll, release it without moving for a right click. Change it in the settings dialog (Trigger).

* LRTrigger: Press Left to Right, or vice versa. (simultaneously)
* LeftTrigger: Press Left to Right. (simultaneously)
* RightTrigger: Press Right to Left. (simultaneously)
* MiddleTrigger: Press Middle.
* X1Trigger: Press X1.
* X2Trigger: Press X2.
* LeftDragTrigger: Press Left and Drag. (lock-free)
* RightDragTrigger: Press Right and Drag. (lock-free)
* MiddleDragTrigger: Press Middle and Drag. (lock-free)
* X1DragTrigger: Press X1 and Drag. (lock-free)
* X2DragTrigger: Press X2 and Drag. (lock-free)
* LX1Trigger: Press Left to X1, or vice versa. (simultaneously)
* LX2Trigger: Press Left to X2, or vice versa. (simultaneously)
* RX1Trigger: Press Right to X1, or vice versa. (simultaneously)
* RX2Trigger: Press Right to X2, or vice versa. (simultaneously)

While scrolling with a trigger held, pressing another trigger (a mouse trigger or the keyboard trigger) ends scroll mode.  
Keys sent by other software (e.g. the auto-type of a password manager, or macros) are not taken for the keyboard trigger.

Commands for the running W10Wheel: `W10Wheel.exe --sendExit`, `--sendPause [true | false]`, `--sendReloadProp` and `--sendInitState`.  
See `Readme.ja.txt` in the zip or the installed folder for the details (in Japanese).
## Build
Requires JDK 25 and sbt 2.1.
```
sbt run
```
The tests (`src/test`) call the hook procedures with the calls to Windows replaced: no input is sent, no cursor changed. CI runs them before the build.
```
sbt test
```
To build the distribution zip (`target/jpackage/W10Wheel-<version>-x64.zip`) and the installer (`target/jpackage/W10Wheel-<version>-x64-setup.exe`), with `JAVA_HOME` set to a JDK 25:
```
pwsh dist/build-portable-zip.ps1
```
The installer needs [Inno Setup 6](https://jrsoftware.org/isinfo.php) (e.g. `winget install JRSoftware.InnoSetup`); without it, only the zip is built.
### Log
The log is off by default. The system property `w10wheel.log` turns it on at a level (`debug`, `info` or `warn`), and `w10wheel.logFile` writes it to a file (appended) instead of stderr:
```
sbt '-Dw10wheel.log=debug' run
```
(The quotes are for PowerShell, which would split the option at the dot. In cmd: `sbt -Dw10wheel.log=debug run`.)  
For the distribution, add the options to `app\W10Wheel.cfg`, under `[JavaOptions]`:
```
java-options=-Dw10wheel.log=debug
java-options=-Dw10wheel.logFile=$ROOTDIR\W10Wheel.log
```
## Release
1. Update the version in `build.sbt` and `dist/Readme.ja.txt` (the version and the history line: the build checks that they match), and write the release notes in `dist/release-notes/v<version>.md`.
2. Commit, then push a tag that matches the version: `git tag vX.Y.Z` and `git push origin vX.Y.Z`.
3. GitHub Actions runs the tests, builds the zip and the installer and creates a draft release with them. Review and publish the draft on GitHub.

## License
The MIT License
