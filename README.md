# TV Remote Sample

Two Android apps that talk to each other directly over the same Wi-Fi. No cloud, no TLS.

```
 TV app  ──UDP broadcast every 2s──▶  Phone app      "I'm here: name, port 9000"
 TV app  ◀──TCP 9000: "OPEN <pkg>"──  Phone app      → TV opens the app, replies OK
```

- `tv/`: Android TV app. Background service that broadcasts a beacon and runs the command listener.
- `phone/`: phone app. Listens for the beacon, lists the TVs it finds, and has buttons to open YouTube, Netflix and JioHotstar.

## Run it

1. Open the `TvRemoteSample` folder in Android Studio and let Gradle sync.
2. **TV:** with the TV connected over adb (`adb connect <TV_IP>:5555`), pick the **tv** run configuration and run it on the TV.
3. **Allow the TV app to open other apps.** This is a one-time step, needed because Android 10+ blocks background apps from opening screens:
   ```bash
   adb -s <TV_IP>:5555 shell appops set com.jigin.tvremote.tv SYSTEM_ALERT_WINDOW allow
   ```
4. **Phone:** pick the **phone** run configuration and run it on your phone. The phone must be on the same Wi-Fi as the TV.
5. The TV appears in the phone app within about 2 seconds. Tap **Open YouTube**.

## Protocol

| Direction | Transport | Message |
|---|---|---|
| TV → all | UDP broadcast, port 9999 | `{"app":"tvremote","name":"Xiaomi ...","port":9000}` |
| Phone → TV | TCP, port 9000, one line per command | `PING` → `PONG` |
| | | `OPEN <package>` → `OK` or `ERR <reason>` |

## Not included yet (sample only)

- Pairing code: right now, any phone on the same Wi-Fi can send commands.
- Mouse pointer, clicks and typing (these need an AccessibilityService on the TV).
- Reconnect handling and showing the app list on the phone.

## Troubleshooting

- **Phone finds no TV:** the router may block broadcast packets (guest network or "AP isolation"). Make sure both devices are on the main Wi-Fi.
- **Phone shows `OK` but nothing opens on the TV:** the step 3 permission is missing. The TV app's screen shows whether it's granted.
- **Logs:** `adb logcat -s TvRemote`
