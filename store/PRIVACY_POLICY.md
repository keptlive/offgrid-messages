# Privacy Policy — OffGrid Messages

**Effective date:** December 19, 2026

**OffGrid Messages** (`com.iwearlink.messages`) is a standalone Wear OS Bluetooth Low Energy (BLE) off-grid LoRa messaging app designed to communicate directly with nearby Heltec V4 and RNode hardware without a phone, cell network, or cloud service.

## 1. Zero Data Collection
- OffGrid Messages **does not collect, transmit to any server, sell, or share any personal data**.
- The app requests **zero Internet permission** (`android.permission.INTERNET` is not declared).
- All messages travel solely over your local Bluetooth Low Energy link between your watch and your off-grid LoRa radio hardware.

## 2. Permissions Used
- **Bluetooth (`BLUETOOTH_SCAN` with `neverForLocation`, `BLUETOOTH_CONNECT`):** Required solely to scan for and reconnect to your local BLE LoRa transceiver (Nordic UART / Heltec V4 / RNode). On legacy Wear OS 3.0 (API 30) only, Android requires `ACCESS_FINE_LOCATION` (`maxSdkVersion="30"`) for BLE scanning; location data is never read, stored, or shared.
- **Notifications (`POST_NOTIFICATIONS`) & Vibration (`VIBRATE`):** Used to alert you on your wrist when new off-grid messages arrive.
- **Foreground Service (`FOREGROUND_SERVICE_CONNECTED_DEVICE`):** Optional user-enabled background alerts mode to keep your local BLE LoRa link alive while your watch screen sleeps.

## 3. Local On-Watch Storage
Your saved contacts, conversation history, saved radio address, group channel, and callsign are stored exclusively on your watch inside private app storage (`filesDir/messages/` and `SharedPreferences`) and are permanently deleted when you clear app storage or uninstall OffGrid Messages.

## 4. Contact
Questions or support requests: update with your support email prior to Google Play publication.
