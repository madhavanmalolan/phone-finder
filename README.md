# Phone Finder

A Pebble smartwatch + Android companion app that helps you find your phone using Bluetooth signal strength (RSSI). The watch displays a radar-style interface showing how close you are to your phone — no GPS needed, just BLE signal strength.

> ### Download
> [📱 Android APK](dist/phone-finder.apk) · [⌚ Pebble App (.pbw)](dist/phone-finder.pbw)

![Android App](screenshots/android-app.jpg)
![Pebble Watch App](screenshots/pebble-watch.png)

## How It Works

1. **Android app** runs as a foreground service, scanning for the Pebble's Bluetooth signal via BLE advertising packets and GATT `readRemoteRssi()`. It sends signal strength (0-100) to the watch every second via PebbleKit AppMessage.

2. **Pebble watch app** displays a radar interface with:
   - Concentric rings that fill from center outward based on signal strength
   - Pulsing outer ring when signal is detected
   - Animated signal waves while searching
   - Crosshair and tick marks for directional reference
   - Vibration feedback that intensifies as you get closer (slow pulses when far, rapid pulses when very close)

3. **Find phone**: Press any button on the Pebble to trigger the phone to ring (even on silent).

## Architecture

```
phone-finder/
├── android/          # Android companion app (Kotlin)
│   └── app/src/main/java/com/hermes/phonefinder/
│       ├── MainActivity.kt    # Device picker + start/stop UI
│       ├── RssiService.kt     # Foreground service: BLE scan, GATT RSSI, PebbleKit communication
│       └── BootReceiver.kt    # Auto-start service on boot
├── pebble/           # Pebble watch app (C)
│   ├── src/main.c             # Radar UI + AppMessage receiver
│   ├── package.json           # App config, UUID, message keys
│   └── resources/images/      # App icon (radar design)
├── screenshots/      # Screenshots of both apps
└── README.md
```

## Pebble Watch App

**UI**: Minimal — just "Phone Finder" title, a centered radar circle, and a strength number (0-100) at the bottom.

**Radar features**:
- 4 concentric rings with crosshair lines (horizontal, vertical, diagonal)
- Filled circle grows from center proportional to signal strength
- Pulsing outer ring animation when signal found
- Signal wave animation while searching
- Tick marks at 30° intervals around the outer ring

**Vibration patterns**:
- Strength 0, searching: pulse every 4 seconds
- Strength 20-49 (cold): pulse every 2 seconds
- Strength 50-79 (warm): pulse every 800ms
- Strength 80-100 (burning hot): pulse every 300ms

**Platforms**: Aplite (Pebble Original/Steel), Diorite (Pebble 2 SE/HR)

## Android Companion App

**Key features**:
- Auto-starts on boot, runs as a foreground service (no manual interaction needed)
- Selects your Pebble from paired Bluetooth devices
- BLE scanning for RSSI via advertising packets
- GATT connection with `readRemoteRssi()` for continuous RSSI monitoring
- 10-second GATT timeout (falls back to BLE scan if GATT fails)
- Sends strength data to watch every 1 second via PebbleKit
- Find-phone trigger: makes the phone ring when any watch button is pressed
- Debug info panel showing connection status, RSSI, scan count

**Permissions**: BLUETOOTH_SCAN, BLUETOOTH_CONNECT, ACCESS_FINE_LOCATION, FOREGROUND_SERVICE, RECEIVE_BOOT_COMPLETED

## AppMessage Protocol

| Key | ID | Type | Description |
|-----|-----|------|-------------|
| KEY_RSSI | 0 | int16 | Raw RSSI in dBm (-100 to -40) |
| KEY_STRENGTH | 1 | int16 | Mapped strength 0-100 |
| KEY_STATUS | 2 | int16 | 0=disconnected, 1=searching, 2=found, 3=phone offline |
| KEY_DIRECTION | 3 | int16 | -1=colder, 0=stable, 1=hotter |

## Building

### Pebble app
```bash
cd pebble/
pebble build          # builds .pbw for aplite + diorite
pebble install        # install on connected watch
# or sideload via rebble.io/apps
```

### Android app
```bash
cd android/
./gradlew assembleDebug    # outputs APK to app/build/outputs/apk/debug/
```

Requires Java 17 (`JAVA_HOME=/usr/lib/jvm/java-17-openjdk`).

## App UUID

`a1b2c3d4-e5f6-7890-abcd-ef1234567890`

Both apps must use the same UUID for PebbleKit communication to work.

## Requirements

- Pebble watch (Original, Steel, or Pebble 2) running firmware 3.x
- Rebble app installed on Android phone (for PebbleKit service)
- Android 6.0+ with Bluetooth LE
- Phone paired with Pebble via Bluetooth settings

## License

MIT
