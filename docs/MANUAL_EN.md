# MemoMuse Connect & MemoMuse HUD User Manual (English)

Run Muse AI on **MemoMind One smart glasses using only your Android smartphone** — no external ESP32 hardware required.

---

## 1. Prerequisites
1. **Primary Smartphone (Android 13 / API 33+)**:
   - `MemoMuse Connect` Android app (built from `android-app/`)
   - MemoMind companion app
2. **MemoMind One Smart Glasses**
3. **Helper Device for One-Time Pairing (choose one)**:
   - A spare Android phone or tablet running the official Muse app
   - *(Only needed once during initial gadget registration; never needed afterward.)*
4. **Your Muse Gadget SDK Token (`mgst_...`)**

---

## 2. Installation

### A. Build & Install `MemoMuse Connect` (Android)
```bash
cd android-app
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
Open the app and grant **Bluetooth (Scan / Advertise)** and **Microphone** permissions.

### B. Load `MemoMuse HUD` Plugin (`.mmpkg`)
1. Copy `releases/muse-memomind-hud-1.0.0.mmpkg` to your smartphone's `Download` folder.
2. Open the MemoMind app, import `muse-memomind-hud-1.0.0.mmpkg`, and launch it.

---

## 3. One-Time Muse Gadget Registration
1. On your **primary phone**, open `MemoMuse Connect`, enter your **`SDK Token (mgst_...)`** under **기기 등록 관리 (Device Registration)**, and tap **`1회 BLE 페어링 대기 시작`** (starts `MuseGadgetXXXXXX` BLE advertising).
2. On your **helper tablet/phone**, open the **official Muse app**, sign in, and add **`MuseGadgetXXXXXX`** to complete BLE pairing v5.
3. Once your primary phone shows **`등록: 완료`**, you no longer need the helper device.

---

## 4. Daily Usage (Ultra-Lightweight Standby ↔ Auto-Activate)
- **Standby**: `MemoMuse Connect` stays in ultra-lightweight standby (local bridge `127.0.0.1:18790` open, Muse WebSocket & mic OFF; auto-starts on boot).
- **Auto-Activate**: Launching `MemoMuse HUD` in MemoMind automatically activates the encrypted `Noise_XX` Muse VM connection.
- **Auto-Deactivate**: Closing `MemoMuse HUD` automatically disconnects the Muse VM, mic, and TTS back to standby.

### Glasses & Phone Controls
| Control | Action |
| :--- | :--- |
| **Glasses Single Tap** | Next page for multi-page replies |
| **Glasses Double Tap** | Start / stop single voice query (auto-sends after ~0.9s silence) |
| **Glasses Long Press (`long`)** | **Toggle Live Conversation Mode ON/OFF** (continuous voice turn-taking) |
| **Phone `음성 안내 ON/OFF`** | Toggle spoken TTS voice replies ON/OFF |
| **Phone `안경 화면 밝기`** | Adjust glasses optical `gray4` brightness (`20% ~ 100%`, default `50%`) |
| **Phone Text Input** | Type and send text queries directly |
