# PhoneBridge

An Android app that lets an AI agent (Claude, or any MCP client) control the phone remotely: take
screenshots, read the UI, tap, type, open apps, read notifications and unlock the screen. Root, ADB and a
PC are not needed. Everything runs on the phone, and it works over mobile data too.

## How it works

```
AI agent ──HTTPS──▶ Cloudflare quick tunnel ──▶ local MCP server (on the phone) ──▶ Accessibility service
                         (bundled cloudflared)        /mcp/<secret token>             taps, text, screenshots
```

1. **Accessibility service** (`ControlService`) performs gestures, reads the UI tree, types text and takes screenshots.
2. **Local MCP server** (`Http`, `Mcp`) speaks MCP JSON-RPC over HTTP on a random secret path.
3. **Tunnel** (`Tunnel`) exposes it through a Cloudflare quick tunnel using a bundled `cloudflared`, falling back to localtunnel.
4. Each time the tunnel URL changes, it's **published to a private ntfy.sh topic**. The client polls that topic, so it always knows the current address.

Also included: a quick-settings tile, autostart after reboot, a notification listener and a one-tap
"copy link" button.

## MCP tools

| Tool | What it does |
|---|---|
| `screenshot` | Screenshot of the screen |
| `ui_elements` | Visible UI elements with text, ids, flags and centre coordinates |
| `tap`, `long_press`, `swipe` | Gestures at coordinates |
| `tap_text` | Tap the element whose text or description matches |
| `type_text` | Type into the focused field (any language, emoji) |
| `key` | back, home, recents, notifications, quick settings, lock, power dialog, screenshot, … |
| `open_app`, `open_url`, `list_apps` | Launch apps, URLs and deep links |
| `status` | Foreground app, screen on/off, locked, orientation, battery |
| `notifications` | Current notifications |
| `wake`, `unlock`, `wait` | Screen on, unlock with the saved PIN, pause |

## Security

Anyone who has the tunnel URL (or the ntfy topic) can control the phone, so treat both like a password.
The token and topic are random and generated on the device. If either may have leaked, tap
«🔄 Новая ссылка и код» to replace both; the old ones stop working and the old topic gets a `revoked` message.

The unlock PIN is encrypted with an AES key kept in the Android Keystore. Typed text and the PIN are never
written to the log.

The Cloudflare tunnel decrypts traffic on Cloudflare's side, and the current URL is stored on ntfy.sh. The
localtunnel.me fallback is **off by default**, because that third-party relay would see everything (screenshots,
notifications, typed text); turn it on in the app only if you accept that.

This is a personal tool, so only install it on your own device.

## Install a build

1. Build the APK (below), copy it to the phone, open it and allow installs from that source.
2. Open PhoneBridge (the interface is in Russian) and grant the three permissions marked ❌:
   - **Accessibility → PhoneBridge.** If the switch is greyed out, tap «Разрешить ограниченные настройки», then on the app's info page → ⋮ → **Allow restricted settings** (Android blocks this for apps from outside the Play Store).
   - **Notification access.**
   - **Battery: unrestricted**, so Android doesn't kill the server.
3. Enter the PIN (optional) and tap «Сохранить PIN» (Save PIN).
4. Tap «▶ Запустить» (Start). The status changes to «🟢 Работает (cloudflare)». Use «Скопировать ссылку» (copy link) or «Скопировать код» (copy the ntfy topic) to give the address to your client.

## Build from source

### Requirements

- JDK 17
- Android SDK with platform 35 (`ANDROID_HOME` set)
- Gradle 8.9+ (no wrapper is included)
- An arm64 Android phone running Android 11 or newer

### 1. Add cloudflared

Download `cloudflared-linux-arm64` from
[cloudflare/cloudflared releases](https://github.com/cloudflare/cloudflared/releases) and save it as:

```
app/src/main/jniLibs/arm64-v8a/libcloudflared.so
```

### 2. Signing key

The keystore isn't in the repo. Create one once and keep it safe, because Android only installs updates
signed with the same key:

```bash
keytool -genkeypair -v -keystore keystore.jks -alias pb -keyalg RSA -keysize 2048 -validity 10000
```

Put `keystore.jks` in the project root, then add the passwords to `~/.gradle/gradle.properties`
(or set them as environment variables):

```
PB_STORE_PASSWORD=...
PB_KEY_PASSWORD=...
```

### 3. Build

```bash
gradle assembleRelease
```

The APK is in `app/build/outputs/apk/release/`.

## Calling it from a client

```bash
curl -s https://<tunnel>/mcp/<token> \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"status","arguments":{}}}'
```

Latest URL from the ntfy topic:

```bash
curl -s "https://ntfy.sh/<topic>/json?poll=1&since=48h" | tail -1
```

## Stack

Plain Java Android app (no AndroidX, no third-party libraries). Min SDK 30, target SDK 33. Hand-written
HTTP server and MCP handler, plus the Cloudflare quick-tunnel handshake implemented in Java.
