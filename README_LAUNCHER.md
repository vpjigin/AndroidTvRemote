# Using TV Remote as the Android TV home launcher

The `:tv` app includes a home screen (`LauncherActivity`) that can replace the stock launcher. Remote control (UDP discovery, TCP commands, open apps, trackpad) keeps working as before.

## Set as default (from the app)

1. Open **Launcher settings** from the gear menu on the home screen, or from the **Launcher settings** button on the receiver status screen (`MainActivity`).
2. Tap **Set as default**. The app tries, in order:
   - Android 10+ home role request (`RoleManager.ROLE_HOME`)
   - `Settings.ACTION_HOME_SETTINGS`
   - `Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS`
3. If the TV has no chooser UI, the app shows the adb commands below.

## Force default launcher with adb

Replace the serial if needed (`adb devices`).

```bash
# Make this app the default home
adb shell cmd package set-home-activity com.jigin.tvremote.tv/.LauncherActivity

# Older / alternate form
adb shell pm set-home-activity com.jigin.tvremote.tv/.LauncherActivity
```

Press Home on the remote afterward to confirm the new launcher opens.

## Restore the stock launcher

Package / activity names vary by device. Common Google TV / Android TV examples:

```bash
# Google TV launcher (many Chromecast / Google TV devices)
adb shell cmd package set-home-activity com.google.android.apps.tv.launcherx/com.google.android.apps.tv.launcherx.home.HomeActivity

# Older Android TV launcher
adb shell cmd package set-home-activity com.google.android.tvlauncher/.MainActivity
```

If unsure what is installed:

```bash
adb shell pm query-activities -a android.intent.action.MAIN -c android.intent.category.HOME
```

Then set the component you want with `cmd package set-home-activity <package>/<activity>`.

## Phone remote commands

| Command | Meaning |
|---|---|
| `HOME` | Bring `LauncherActivity` to the front |
| `LIST_FAVORITES` | Reply `FAVORITES pkg1,pkg2,…` |
| `PIN <package>` | Pin app to Favorites |
| `UNPIN <package>` | Remove from Favorites |

On the phone app: **Home** sends `HOME`. Long-press an app in the list to **Pin to TV home**.
