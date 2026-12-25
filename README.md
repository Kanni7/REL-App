# rc-ble-sandbox: Bluetooth link for an RC car app

A prototype for driving an RC car from an Android phone over Bluetooth Low Energy. The connection code is a separate
module (`rclink`) that can be added to another app; `app` is a small demo for trying it.

Started 2026-12-10. Status: **BLE link written, not yet tested on hardware.** Connection interface, RC controller
logic and a simulated car work and are unit-tested. `BleLink` (scan, connect, service/characteristic discovery,
write, loss detection) and the permission handling compile and pass Lint, but have **not run against a real
car yet**. Bluetooth Classic is not written.

## Modules

| Module | What | Reusable? |
|---|---|---|
| `rclink/` | Connection + RC command logic. Plain Kotlin + coroutines, **no UI**, minSdk 28 | Yes |
| `app/` | Demo app (Jetpack Compose) to try `rclink`: simulated car or Bluetooth LE, scan list, services view, joystick | No |

`rclink` has no UI, so it works with apps built on XML Views or on Compose.

### rclink

| File | Purpose |
|---|---|
| `RcLink.kt` | `RcLink` interface (connect / disconnect / send / `state`), `LinkState`, `RcTarget`, `LinkKind` |
| `DriveCommand.kt` | `DriveCommand` (throttle, steering -100..100), joystick mapping, `CommandEncoder`, **placeholder** text format |
| `RcController.kt` | Streams the current command, rate limit, keep-alive re-send, safe stop, automatic reconnect |
| `FakeLink.kt` | Simulated car for the emulator and tests (records frames, can drop or refuse connections) |
| `ble/BleLink.kt` | `RcLink` over BLE GATT: connect (retries Android error 133), discover services, pick a `BleProfile`, ask for MTU 247, write (without response when allowed), report `Lost` on unexpected disconnect or 3 failed writes in a row |
| `ble/BleScanner.kt` | `scan()` flow of nearby devices (name, address, signal, advertised services), strongest first |
| `ble/BleSupport.kt` | Which permissions to request per Android version, `readiness()` (no BLE / permission / Bluetooth off / Location off / ready), intents to fix each |
| `ble/BleGatt.kt` | `BleProfile` (where commands go), discovered service/characteristic info, readable UUID names and GATT error texts |

Possible next step: `ClassicLink` (SPP) for cars that use Bluetooth Classic.

### Where commands go on the car (`BleProfile`)

The target car's service/characteristic UUIDs are not known yet. Until then `BleLink` looks for the
two common "serial over BLE" layouts and uses the first one the car has:

| Profile | Service | Write characteristic | Typical hardware |
|---|---|---|---|
| `NORDIC_UART` | `6e400001-b5a3-f393-e0a9-e50e24dcca9e` | `6e400002-…` | ESP32, nRF52 |
| `HM10` | `0xFFE0` | `0xFFE1` | HM-10, JDY-08/-23, BT05, AT-09 |

If neither is found, connect fails and the message lists the services the device does have. Once the real
UUIDs are known: `BleLink(context, profiles = listOf(BleProfile("My car", serviceUuid, writeUuid)))`.

## Adding rclink to an app (draft integration guide)

1. Add the module: `implementation(project(":rclink"))`. It needs only kotlinx-coroutines and minSdk 28.
2. Permissions: `rclink`'s manifest adds BLUETOOTH/BLUETOOTH_ADMIN (Android 9–11), BLUETOOTH_SCAN
   (`neverForLocation`) and BLUETOOTH_CONNECT (Android 12+), and marks Bluetooth hardware as optional so
   Google Play still lists the app on phones without Bluetooth.
   **ACCESS_FINE_LOCATION is not added by the module:** scanning on Android 9–11 needs it, so the app must
   declare it. A library copy with `maxSdkVersion="30"` could be merged into an app's own declaration and take
   location away on Android 12+, so the module leaves it to the app.
3. Before scanning: `BleSupport.readiness(context)`. Request `BleSupport.requiredPermissions()` with the
   app's own `ActivityResultLauncher`, then `BleSupport.enableBluetoothIntent()` /
   `locationSettingsIntent()` as needed. Check again in `onResume` (permission changes send no broadcast).
4. Scan with `BleScanner(context).scan()` (collect for ~15 s, cancel when connecting), then
   `RcController(BleLink(context), encoder, viewModelScope).connect(device.target)`.
5. Call `controller.stopNow()` in the screen's `onStop`, `controller.disconnect()` when leaving, and
   `bleLink.close()` in `ViewModel.onCleared()`.

## Safety behaviour

Phone side (implemented in `RcController`):
- Every connect, deliberate disconnect and connection loss resets the command to STOP, so a reconnect never
  resumes the last movement by itself.
- A STOP frame is sent before a deliberate disconnect.
- Releasing the joystick sends (0, 0); the demo stops the car when the app goes to the background.
- The current command is re-sent every 200 ms (at most 20 frames/s while the stick moves).

**What the car must do:** when the link really drops, the phone cannot send anything, so the
reliable stop has to be in the car firmware: stop the motors if no frame has arrived for ~500 ms.

## Run it

1. Open this folder (`rc-ble-sandbox`) in Android Studio. Let Gradle sync.
2. Run the `app` configuration on the emulator or a phone.
3. **Simulated car** (works on the emulator): Connect → drag the joystick → watch "Frames received by the
   car". Try "Simulate drop" and the "Car reachable" switch to see the stop + reconnect behaviour.
   Rotate for landscape.
4. **Bluetooth LE** (needs a real Android phone and a BLE car or test board): pick "Bluetooth LE" → allow
   Nearby devices (or Location on Android 9–11) → Scan → tap the car → the services list shows what the
   car offers and which characteristic receives commands → drive. Turning the car off should show
   "Connection lost", stop, and try to reconnect 3 times.

Command line (from this folder, Windows):

```
gradlew :rclink:testDebugUnitTest      unit tests for rclink
gradlew :app:assembleDebug             builds app/build/outputs/apk/debug/app-debug.apk
```

## Versions

Gradle 9.9.3, Android Gradle Plugin 9.5.3 (compiles Kotlin itself), Kotlin 2.4.21, Compose BOM 2026.12.00,
coroutines 1.11.0. `app` compiles against API 37.2 (needed by Compose), targetSdk 35 and minSdk 28.
`rclink` compiles against 37 and has no Compose dependency.

## Still to find out

- The target car's command format (`PlaceholderTextEncoder` must be replaced) and its service/characteristic UUIDs.
- Whether the car sends anything back, such as acknowledgements or battery level. `BleLink` only writes for now.
