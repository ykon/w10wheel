# W10Wheel

English | [日本語](README.ja.md)

W10Wheel is a mouse wheel simulator for Windows 10 / 11. It turns the movement of a mouse or trackball into scrolling. You can choose how to scroll: hold a button and move, click a button and then move, or use the keyboard.

This is the original version, written in Scala and running on Java. There are also [.NET](https://github.com/ykon/w10wheel.net) and [Rust](https://github.com/ykon/w10wheel.rs) versions. They work in almost the same way and share the settings files.

To build from source, see [DEVELOPMENT.md](DEVELOPMENT.md).

- [Requirements](#requirements)
- [Download](#download)
- [Usage](#usage)
- [Differences from the .NET version](#differences-from-the-net-version)
- [Reporting a problem](#reporting-a-problem)
- [License](#license)

## Requirements

Windows 10 / 11 (x64).

Turn on the Windows option that scrolls inactive windows:

- Windows 11: Settings > Bluetooth & devices > Mouse > "Scroll inactive windows when hovering over them"
- Windows 10: Settings > Devices > Mouse > "Scroll inactive windows when I hover over them"

## Download

Download one of these from the [latest release](https://github.com/ykon/w10wheel/releases/latest). The changes in each version are in the [list of releases](https://github.com/ykon/w10wheel/releases). **Check for updates** on the About page of the settings tells whether there is a newer version.

| File | |
|---|---|
| `W10Wheel-<version>-x64-setup.exe` | The installer (recommended) |
| `W10Wheel-<version>-x64.zip` | The zip: runs from any folder without installing |

Both include the Java runtime, so you do not have to install Java.

Only one of the Java, .NET and Rust versions can run at a time. To switch from another version, exit it first. They also share one auto start registration: if you used **Auto start** in the other version, run the new one as administrator and turn it on again on the General page of the settings.

### Installer

Run `setup.exe`. W10Wheel is installed in Program Files and added to the Start menu (administrator rights are required).

- **Update**: run the new `setup.exe`. The running W10Wheel is closed automatically.
- **Uninstall**: use Settings > Apps in Windows. The auto start registered by W10Wheel is removed too. The settings files (`.W10Wheel.*`) are kept in your user folder (`%USERPROFILE%`).
- **Switching from the zip**: exit the zip version of W10Wheel first. If you used **Auto start** there, turn it on again on the General page of the settings in the installed W10Wheel to replace the old registration. If W10Wheel is not running as administrator, choose **Restart as administrator** on the same page first.

### Zip

Extract it to any folder and run `W10Wheel.exe`. It needs the `app` and `runtime` folders next to it, so move the whole folder if you move it.

- **Update**: exit W10Wheel, then replace the whole folder with the new one. If you use **Auto start** and extract the new version to another folder, turn it on again in the new one.
- **Uninstall**: turn off **Auto start** if you use it, exit W10Wheel, then delete the folder. The settings files (`.W10Wheel.*`) are kept in your user folder (`%USERPROFILE%`).

### SmartScreen

`W10Wheel.exe` and `setup.exe` are not code-signed, so Windows may show "Windows protected your PC" the first time you run them. If you downloaded the file from the release page above, click "More info" and then "Run anyway".

Microsoft Edge may block the download of `setup.exe` as "not commonly downloaded". In the list of downloads, choose "Keep" from the "..." menu next to the file, then click the arrow to the right of "Delete" and choose "Keep anyway". The zip is not blocked this way.

## Usage

Start W10Wheel, hold the right button and move the mouse or the ball: the window under the cursor scrolls. To change the settings, right-click the icon in the notification area of the taskbar and choose **Settings...**.

W10Wheel is used in the same way as the .NET version. For the triggers, the settings, troubleshooting and everything else, see the **[README of the .NET version](https://github.com/ykon/w10wheel.net/blob/master/README.md)**.

## Differences from the .NET version

The dialogs and the tray menu follow the dark or light mode of Windows even if you change it while W10Wheel is running. Dark mode is also available on Windows 10.

## Reporting a problem

Please open an [issue](https://github.com/ykon/w10wheel/issues). Suggestions are welcome too.

If you do not have a GitHub account, you can also use [email](mailto:ykon0x1@gmail.com) or [X](https://x.com/ykon0x1).

## License

[The MIT License](License.txt)
