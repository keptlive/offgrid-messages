# OffGrid Messages (Wear OS)

**OffGrid Messages** (`com.iwearlink.messages`) is an ultra-clean, standalone Wear OS messaging app for off-grid LoRa communication over Bluetooth Low Energy — built to look and feel like a traditional wrist Messages app, with **zero phone, zero internet, zero cell service, and zero RF jargon on the home screen**.

Connects directly from a Galaxy Watch or Pixel Watch to a **Heltec WiFi LoRa 32 V4** (`0.4.1-mesh` / Croton Mesh) or standard **RNode** BLE transceiver, and pairs seamlessly with **OffGrid Radio** (`com.iwearlink.offgrid`).

## Features

- **Traditional Wear OS Messages Experience:** Minimal `"Messages"` inbox with `"Start chat"`, circular monogram avatars, unread badges, and classic right-aligned blue outgoing / left-aligned dark incoming chat bubbles.
- **Contacts & 1-on-1 Direct Messages:** Save contacts with display names, radio callsigns, and pinned favorites; 1-tap **"Nearby"** chips automatically appear when off-grid radios are heard nearby.
- **Town Channel Group Chat:** Built-in community group channel (`#croton` by default, auto-synced from your Heltec V4 board) alongside 1-on-1 DM threads.
- **Fast Wrist Replies:** Voice dictation / Wear OS keyboard compose box plus 1-tap Smart Reply pills (`OK`, `On my way!`, `Yes`, `Here`, `Call me`, `Check in`, `Need help`).
- **Silent BLE Auto-Connect & OffGrid Suite Handoff:** Reconnects silently to your saved Heltec V4 radio on launch and hands off cleanly (releasing BLE first) to **OffGrid Radio Manager** (`com.iwearlink.offgrid`).
- **Native Wear OS Tile & Background Alerts:** Jump straight into **Town Channel** or your top 2 pinned contacts from your Tile carousel, with an optional Android 14/15-safe `connectedDevice` background alert service.
- **Built-In Demo Mode:** Test contacts, group chats, and live 1-on-1 replies immediately without LoRa hardware.
- **100% Offline & Private:** Zero `INTERNET` permission, zero `LOCATION` permission on Wear OS 3.5+ (API 31+), and atomic on-watch JSON storage.

## Build & Test (Zero Gradle)

```bash
# 1. Run pure-Java host JVM unit tests (LoraKissCodec + MessageStore)
./scripts/run-tests.sh

# 2. Render Play Store 512x512 icon & Wear OS Tile preview
python3 scripts/render-assets.py

# 3. Build signed standalone Wear OS APK
KEYSTORE=/path/to/upload.keystore KEY_PASS=... ./build-apk.sh

# 4. Build & validate Google Play Android App Bundle (.aab)
KEYSTORE=/path/to/upload.keystore KEY_PASS=... ./build-aab.sh
```

`KEYSTORE` and `KEY_PASS` are required; `KEY_ALIAS` defaults to `offgrid-msg-upload`. The scripts never create a key.
`UNSIGNED=1 ./build-apk.sh` builds without one.

## Cross-App Handoff Contract

- **Incoming extras** (`MainActivity` `onCreate` & `onNewIntent`):
  - `com.iwearlink.messages.EXTRA_RADIO_ADDR` — Heltec V4 BLE MAC address (persisted + immediate auto-connect)
  - `com.iwearlink.messages.EXTRA_RADIO_NAME` — friendly radio name
  - `com.iwearlink.messages.EXTRA_CALLSIGN` — user callsign
  - `com.iwearlink.messages.EXTRA_CHANNEL` — group channel (default `croton`)
  - `com.iwearlink.messages.EXTRA_OPEN_THREAD` — `"#group"` or uppercase contact callsign
  - `com.iwearlink.messages.EXTRA_FROM_SUITE` — calling app package name
- **Outgoing handoff** to `com.iwearlink.offgrid`:
  - Cleanly stops background alerts and closes BLE GATT before launching `com.iwearlink.offgrid` with `com.iwearlink.offgrid.EXTRA_FROM_SUITE="com.iwearlink.messages"` and `com.iwearlink.offgrid.EXTRA_OPEN_TAB="radio"`.

## License

MIT License — see [LICENSE](LICENSE).
