# Face ID · Liquid Glass

A 100% vector, 100% Compose recreation of the Liquid Glass Face ID unlock animation.
No XML drawables, no image/SVG assets, no third-party libraries.

## Download & install

- **APK:** grab `face-id-liquid-glass-debug.apk` from the [latest release](https://github.com/notankit404-dev/face-id-liquid-glass/releases/latest).
- It is debug-signed, universal (pure Kotlin, no native libraries) and runs on **Android 8.0+ (API 26+)**.
- On the phone: open the downloaded APK and allow "Install unknown apps" when prompted.
- Or via adb: `adb install face-id-liquid-glass-debug.apk`
- The full animation (AGSL refraction) is used on **Android 13+ (API 33+)**; older phones automatically use the vector lens band.

## What is inside

| File | Responsibility |
|---|---|
| `FaceIdGlyph.kt` | Pure vector renderer: 100×100 geometry, `PathMeasure` trims, glass palette, comet, lens band, optional AGSL refraction (`RuntimeShader`, API 33+). |
| `FaceIdScanAnimation.kt` | `FaceIdState`, the spring-only, interruptible motion state machine (`Animatable` per visual property) and the public `FaceIdScanAnimation` composable. |
| `FaceIdDemoScreen.kt` | Black full-screen demo: 150.dp glyph, Scan / Success / Failure / Reset, Glass and Slow-mo 0.25x toggles, 70 / 30 outcome, one-shot autoplay on first launch, and `@Preview`s. |

## Behaviour

- **Idle** – full glyph at rest, no motion.
- **Scanning** – appear choreography (scale 0.80 → 1.0, frame traced clockwise from 12 o'clock, staggered eyes / nose / mouth, glass fill last), then a looping 110° comet (0.9 s per revolution, `onScanCycle` each turn), a diagonal lens sweep (1.4 s) and a 1.2 s breathing scale.
- **Success** – comet exits, lens flashes, radius 30 → 50 morphs the square into a circle, the face collapses, a checkmark is traced with a small overshoot, the circle pops and a thin ripple expands.
- **Failure** – error tint + lens flash, damped horizontal shake, 0.97 scale dip, desaturation, 500 ms hold, then it settles back to Idle. `onSettled(FaceIdState.Failure)` fires first; the visuals then settle to Idle and report `onSettled(FaceIdState.Idle)`.
- Every property is an `Animatable`; changing `state` at any frame cancels the old choreography and retargets from the current value **and velocity**.

## Glass

- Body fill: vertical white 14 % → 4 %.
- Rim: sweep gradient (specular ≈ 90 % top-left → ≈ 10 % bottom-right), bottom-right secondary glint, inner-shadow thickness layer, inner refraction stroke.
- Scanning only: soft outer glow and a 28-unit-wide diagonal lens at 120°.
- API 33+: the lens is a real per-channel refraction (`AGSL` `RuntimeShader` on the glyph's `graphicsLayer`). Below 33, or if a driver rejects the shader, the vector lens band is used automatically.
- `glass = false` draws clean flat strokes instead.

## Demo

- Tap **Scan**: 1.6 s scan, then 70 % Success / 30 % Failure.
- **Success** / **Failure** trigger the state directly from any frame (useful for interrupt testing).
- **Reset** returns to Idle immediately.
- **Glass** switches glass ↔ flat. **Slow-mo 0.25x** slows springs, loops and the scan timer without restarting the state machine.
- First launch auto-plays one Idle → Scanning → Success cycle.

## Build

Requirements: JDK 17, Android SDK platform 35, build-tools 35.0.0, Gradle 8.9 (wrapper included) / AGP 8.7.3, Kotlin 2.0.21, Compose BOM 2024.12.01, `minSdk 26`, `targetSdk 35`.

```bash
./gradlew :app:assembleDebug
```

On Termux/Android (where the Maven `aapt2` Linux binary cannot execute), point Gradle at the native aapt2:

```bash
./gradlew :app:assembleDebug -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2
```
