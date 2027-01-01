# Pocket Tools

Torch, spirit level, phone info and System Event Recorder for Windows 10 Mobile. Runs on build 14393 and newer.

System Event Recorder logs battery, charging, network, screen and restart events, plus a snapshot every 15 minutes.
It only sees what Windows shows to apps, not the internal Windows logs. Logs stay on the phone until you save them somewhere.

## Build it on GitHub

1. Make a new **public** repository on GitHub.
2. Choose **uploading an existing file**, then drag in everything from inside this folder.
   Check that `.github` is in the list before you commit. Without it nothing gets built.
3. Open the **Actions** tab and wait for the green tick.
4. Click the finished run and download **PocketTools-ARM-sideload** at the bottom.

Every change you commit builds a new copy. Raise `Version` in `PocketTools/Package.appxmanifest` each time so the phone accepts it as an update.

## Put it on the phone

1. On the phone: Settings > Update & security > For developers > **Developer mode**.
2. Unzip the download and copy the `.appx` files to the phone over USB.
3. In File Explorer on the phone, tap each file from `Dependencies/ARM` first, then `PocketTools_..._ARM.appx`.
   The phone shows little or no progress. Give it a minute, then check the app list.

## Where things are

- `PocketTools/MainPage.xaml`: the layout. Each `PivotItem` is a tab.
- `PocketTools/MainPage.xaml.cs`: what the tabs do.
- `PocketTools/EventRecorder.cs`: System Event Recorder.
- `PocketTools/Package.appxmanifest`: name, version and permissions.

Keep `Microsoft.NETCore.UniversalWindowsPlatform` on 5.4.x. Version 6 won't run on Windows 10 Mobile.

`PocketTools_TemporaryKey.pfx` is a throwaway test key with no password. Don't use it for anything else.
