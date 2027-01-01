# Hero16 Event Recorder

Records what an Android phone is doing, with a notice showing the whole time. For Android 8.0 and newer, no root.
Starting, stopping, viewing, saving and deleting the log all need the phone's passcode.

## Full system log

Android only lets a PC switch this on, once per install. With USB debugging on:

    adb shell pm grant com.samnewman04.hero16 android.permission.READ_LOGS

Then open the app. Android 13 and newer also ask you each time the recorder reconnects, such as after a restart.

## What it doesn't do

It doesn't record typed text, passwords, screen contents or messages itself. The full system log is written by Android and
other apps, and can contain private details, so look after saved logs. The app has no internet permission.

If its notifications are turned off, recording pauses until they are back on.
