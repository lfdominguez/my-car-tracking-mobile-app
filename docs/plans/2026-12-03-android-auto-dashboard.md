# Android Auto cockpit dashboard

## Goal

Show a live cockpit on the car's screen while driving: gauge, energy flow and trip numbers, with a
variant per fuel class. No map and no route; Waze or Google Maps handle navigation.

## Approach

- AndroidX Car App Library (`androidx.car.app:app` 1.7.0). The app is declared as a
  **navigation** app because that is the only category that gets a raw `Surface`. It draws the
  dashboard on that surface with `android.graphics.Canvas`. The library never shows a map.
- One consequence: Android Auto keeps only one navigation app in the foreground. Opening our
  cockpit replaces Waze or Maps on the main screen, and the other way round. Their turn-by-turn
  guidance still shows in the rail and the cluster.
- The design is concept A (digital cockpit) combined with concept C (energy flow), drawn on a
  1208×600 logical board and scaled to the surface:
  - Left: a 270° gauge. ICE and hybrid get a tachometer; the red zone starts at 6k for gasoline
    and 4.5k for diesel. EV gets pack power from −60 to 150 kW. Under the gauge is an engine-load
    bar, or a regen bar for EV.
  - Centre: GPS, OBD and upload chips, then the energy-flow diagram and its mode badge, then the
    ECO/POWER bar. Battery cars use a CHARGE/ECO/POWER bar instead.
  - Right: speed, a fuel chip, four trip metrics, the fuel-tank or SoC bar, and the odometer.
- The host's action strip has one button, **Start trip / Stop trip**. It sends the existing
  `ForegroundTrackingService` actions.

## Code

| File | Role |
| --- | --- |
| `composeApp/src/commonMain/kotlin/com/domivega/gps_car/ui/MainViewModel.kt` | `dashboardStates()`, the state flow extracted from the ViewModel so the car screen can collect it without the Activity. |
| `composeApp/src/commonMain/kotlin/com/domivega/gps_car/ui/state/DashboardState.kt` | Adds `hvSocPct` (PID 5B) and `fuelRateLph` (`ff125a`). |
| `composeApp/src/androidMain/kotlin/com/domivega/gps_car/car/CockpitModel.kt` | `CockpitPresenter` (pure; applies the fuel-class rules) and `TripAccumulator`. |
| `composeApp/src/androidMain/kotlin/com/domivega/gps_car/car/CockpitRenderer.kt` | Canvas drawing. |
| `composeApp/src/androidMain/kotlin/com/domivega/gps_car/car/CockpitCarAppService.kt` | `CarAppService`, `Session` and `Screen`: the surface callback, a 2 Hz frame loop and the action strip. |
| `composeApp/src/androidUnitTest/kotlin/com/domivega/gps_car/car/CockpitPresenterTest.kt` | Tests for the invariants and the trip integration. |

## Fuel invariants enforced in `CockpitPresenter`

- Hybrid: RPM 0 with the ECU connected means the car is on. The screen shows "Engine stopped · car on".
  Liquid fuel counts only while RPM > 0.
- Electric: there is no RPM gauge and no litres anywhere. The screen uses kW, kWh/100, trip kWh and SoC.
- Diesel: the fuel chip shows the grade (e.g. `Diesel · B7`), and the red zone starts earlier.

## Trip totals and manual stop

- `ForegroundTrackingService` owns the trip totals (`liveTrip` in `CockpitModel.kt`). It resets them
  on trip start and adds to them on every 1 Hz sample. The car screen only reads them, so the numbers
  cover the whole trip whenever Android Auto connects. Trip time is wall time since the trip started.
- A Stop from the car screen or the notification goes through `EcuConnectionController.stopTripByUser`.
  That sets a latch which keeps auto-start off until the vehicle has been off for the normal stop grace
  (`EcuTrackingGate.manualStopLatch`), so the next drive starts by itself again. A manual Start clears
  the latch. The latch lives in memory only, so a process restart re-arms auto-start.

## Known limits

- This is a platform rule and cannot be fixed in the app: Android Auto shows one navigation app at a
  time, so the cockpit and Waze/Maps take turns on the main screen.
- The host validator allows every host in debug builds. Release builds use the library's allowlist of
  Google hosts.

## Install (no Play Store)

Android Auto hides apps from unknown sources. Installing with the Play Store as the recorded
installer gets around this:

```bash
adb install -r -i com.android.vending composeApp/build/outputs/apk/release/composeApp-release.apk
```

Also enable Android Auto developer mode: tap the version 10 times, then turn on
**Unknown sources** in developer settings.

## Test on the Desktop Head Unit

1. In Android Auto's developer menu, choose **Start head unit server**.
2. Run `adb forward tcp:5277 tcp:5277`.
3. Run `$ANDROID_SDK/extras/google/auto/desktop-head-unit` (SDK Manager → *Android Auto Desktop Head Unit*).
4. Open *GPSCarTracking* from the launcher. Change the fuel class in the phone Settings to see each variant.
