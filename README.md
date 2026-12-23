# Gentai Monitor for Android

An Android version of the Gentai dashboard. The phone reads the battery over Bluetooth, keeps the 30-minute history on the phone, and can share a password-protected, read-only view with anyone on your **Tailscale** network. You don't need the PC, a cloud server or a tunnel.

It shows the **same dashboard page** as the PC version. The build packs [`../index.html`](../index.html) into the app, so a change to the page applies to both.

## How it works

```
 Battery ──Bluetooth LE──▶ BatteryService (foreground service on the phone)
                            │  HumsiENK / JBD drivers, polling, auto-reconnect, energy totals
                            ├──▶ history.db (SQLite, one row per 30 min)
                            └──▶ built-in web server, port 8766
                                  ├── 127.0.0.1 ──▶ the app's own window (full controls)
                                  └── Tailscale ──▶ other phones / PCs (read-only, password)
```

- **BatteryService** does the work that the Edge/Chrome window and `serve.js` share on the PC. It runs as a foreground service with a notification, so it keeps reading with the screen off.
- **The app's window** is a WebView showing the dashboard page. Android's WebView has no Web Bluetooth, so the page's buttons call the service through a small JavaScript bridge (`window.GentaiApp`).
- **Remote viewers** open `http://<phone's Tailscale IP>:8766` and enter the password. They see the same live, read-only view as viewers of the PC version. The server answers only Tailscale addresses (`100.64.0.0/10`, `fd7a:115c:a1e0::/48`), plus private Wi-Fi addresses if you allow them in Settings. A phone on mobile data can have a public IPv6 address, so this filter matters.

## Build and install

You need [Android Studio](https://developer.android.com/studio) (any recent version) and a phone with Android 8.0 or newer and Bluetooth LE.

1. In Android Studio, choose **File → Open** and pick this `android-app` folder. Let Gradle sync; the first sync downloads Gradle 8.10.2 and the Android build tools.
2. On the phone, turn on **Developer options → USB debugging**, then connect it by USB.
3. Press **Run ▶**. Android Studio builds the app and installs it on the phone.

To make an APK you can copy to other phones, choose **Build → Build App Bundle(s) / APK(s) → Build APK(s)**. The file appears in `app/build/outputs/apk/debug/`.

> The project has no `gradlew` script yet, because it was created on a PC without Gradle. Android Studio doesn't need one. If you want to build from the command line, open the project in Android Studio once and run `gradle wrapper` in the Terminal tab, or use any installed Gradle 8.10+.

## First run

1. Open **Gentai Monitor**. Allow **Nearby devices** (Bluetooth) and **Notifications**.
2. Press **Connect battery** and pick your pack from the list (names like `DCH…`, `SP…`, `JBD…`). Tick **Show all devices** if it isn't listed.
3. Close the battery maker's own phone app first, and disconnect the PC dashboard if it is running: the BMS accepts only one Bluetooth connection at a time.

The app then reconnects to that battery on its own: when it starts, when the battery comes back in range, and after a dropped link. A notification shows the state of charge, voltage and current while it runs. Use **Stop** in the notification, or **Settings → Stop monitoring and exit**, to stop it.

## Remote viewing with Tailscale

1. Install [Tailscale](https://tailscale.com/download) on the phone and sign in. Install it on each device that should watch too, signed in to the **same tailnet**.
2. In Gentai Monitor, open **Settings**, enter a **remote password**, and press **Save**. Remote viewing stays off until a password is set.
3. Settings now shows the address to share, for example `http://100.101.102.103:8766`. With MagicDNS on, `http://<phone name>:8766` works too.
4. On a viewer's device, open that address in a browser and enter the password (any user name works).

Viewers get the live readings, the trend chart and the history. They can't connect, disconnect or change settings, and they never see the Bluetooth log.

## Keep it running

Android pauses background apps to save power, which leaves gaps in the history and stops remote viewers' updates. For a phone that stays next to the battery:

- In **Settings**, press **Allow background running** and accept.
- On Samsung, Xiaomi, Huawei, OnePlus and similar phones, also set the app to **Unrestricted** in the phone's own battery settings. See [dontkillmyapp.com](https://dontkillmyapp.com) for your model.
- Turn on **Start monitoring when the phone restarts** if the phone may reboot unattended.
- Keep the phone on a charger. The app holds a wake lock while it runs, and a Wi-Fi lock while remote viewing is on.

## Differences from the PC version

| | PC (`serve.js` + browser) | Android app |
| --- | --- | --- |
| Bluetooth | Web Bluetooth in Edge/Chrome | Android Bluetooth API, in a foreground service |
| Remote access | Cloudflare / ngrok tunnel, password | Tailscale only (or local Wi-Fi if allowed), password |
| Saved battery | Browser device id | Bluetooth MAC address |
| Settings file | `config.json` next to `serve.js` | `config.json` in the app's private storage |
| History | `history.db` next to `serve.js` | `history.db` in the app's private storage (same schema) |
| CSV export | Browser download | Android "Save as" dialog |

The protocol drivers are ported from the page's JavaScript to Kotlin ([`Drivers.kt`](app/src/main/java/com/gentai/monitor/Drivers.kt)). If you change how a BMS is decoded in `index.html`, make the same change there.

## Code map

| File | What it does |
| --- | --- |
| `BatteryService.kt` | Foreground service: connect, auto-reconnect, polling, energy totals, demo mode, notification |
| `BleLink.kt` | Coroutine wrapper around Android GATT; frame reassembly and request/reply matching |
| `Drivers.kt` | HumsiENK and JBD protocol drivers (port of the page's drivers) |
| `WebServer.kt` | Built-in HTTP server: the page, `/api/session`, `/api/config`, `/api/stream`, `/api/history`, Tailscale filter, password |
| `Live.kt` | Live data relay to every open stream (Server-Sent Events) |
| `History.kt` | 30-minute summary database (port of `serve.js`) |
| `MainActivity.kt` | WebView window and the `GentaiApp` JavaScript bridge |
| `DevicePicker.kt` | Bluetooth scan and device chooser |
| `SettingsActivity.kt` | Remote password, Tailscale address, background running, start on boot |
| `BootReceiver.kt` | Starts the monitor after a reboot (if enabled) |
