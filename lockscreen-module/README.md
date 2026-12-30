# Face ID Lock Screen — LSPosed module

Replaces the stock face-unlock feedback on the **PixelOS (Android 17)** lock screen
with the Liquid Glass Face ID glyph from this repository.

- **Download APK:** [`face-id-lockscreen-module-debug.apk`](https://github.com/notankit404-dev/face-id-liquid-glass/releases/download/module-v1.1.0/face-id-lockscreen-module-debug.apk)
- **Package:** `com.ankit.faceid.lockscreen`
- **Scope:** `com.android.systemui` (static, set by the module)
- **Requirements:** rooted PixelOS Android 17 device with **LSPosed** (modern libxposed API 101+), face unlock enrolled, and a PIN/pattern/password fallback.

The demo app APK at the repository root is **not** required for the module to work; the module
contains its own pure-Android `Canvas` port of the glyph so Compose is never loaded into SystemUI.

## What changes on the lock screen

| Stock PixelOS behaviour | With this module |
|---|---|
| Camera-cutout scanning rim drawn by `FaceScanningOverlay.drawFaceScanningRim()` | Hidden. The camera privacy indicator dot (`drawCameraProtection()`) still works. |
| “Recognizing face…” text from `KeyguardIndicationController.showFaceUnlockRecognizingMessage()` | Hidden. |
| Face auth running | Liquid Glass glyph fades in at the centre of the lock screen and scans with the comet, diagonal liquid-lens band and breathing scale. |
| Face authenticated | Glyph morphs to a green circle with a checkmark, pop and ripple. |
| Face not recognized / error | Glyph flashes red, shakes and desaturates, then returns to scanning if auth is still running. |

Still handled by stock SystemUI: PIN/pattern bouncer, fingerprint, camera privacy dot, “Too many
attempts” / lockout messages, “Face not recognized” help text and the rest of the lock screen.

## Install

1. Download `face-id-lockscreen-module-debug.apk` from the [release](https://github.com/notankit404-dev/face-id-liquid-glass/releases/tag/module-v1.1.0) and install it.
2. Open **LSPosed → Modules**, enable **Face ID Lock Screen**.
3. Check the scope: `com.android.systemui` (System UI) is listed and enabled by default.
4. Reboot, or use LSPosed’s “Restart SystemUI” action.
5. After a reboot, unlock once with your PIN/pattern (Android does not allow face unlock before the
   first primary unlock). Lock the phone and look at it — the glyph should appear.

The module’s launcher screen shows a live preview with **Scan / Success / Failure** buttons and these
instructions, so you can check the animation before rebooting.

## How it works

All hooks live in `MainModule.kt` inside `com.android.systemui`; every class/method is resolved by
name and every hook is optional. If a future PixelOS build renames something, that hook is logged as
`Skipping …` and stock behaviour remains.

| Hook | Purpose |
|---|---|
| `KeyguardRootViewBinder.bind(...)` | Attaches the overlay to `KeyguardRootView` (legacy keyguard). |
| `SceneWindowRootView.init(...)` | Attaches the overlay to `SceneWindowRootView` (Android 17 scene-container keyguard, `SceneContainerFlag`). |
| `KeyguardUpdateMonitor.notifyFaceRunningStateChanged()` | Reads `isFaceAuthOrDetectionRunning()`: starts scanning, or fades an in-progress scan. |
| `KeyguardUpdateMonitor.onFaceAuthenticated(int, boolean)` | Plays the success choreography. |
| `KeyguardUpdateMonitor.handleFaceAuthFailed()` | Plays the failure choreography. |
| `KeyguardUpdateMonitor.handleFaceError(int, String)` | Red shake for hardware/lockout errors; fade-out for `TIMEOUT` and `CANCELED`. |
| `KeyguardIndicationController.showFaceUnlockRecognizingMessage()` | Swallowed (hides “Recognizing face…”). |
| `FaceScanningOverlay.drawFaceScanningRim(Canvas)` | Swallowed (hides the cutout rim, keeps camera protection). |

Two root views are hooked because Android 17 SystemUI can run the lock screen either in the legacy
`KeyguardRootView` or in the scene container’s `SceneWindowRootView`. Both live in the same shade
window; the overlay is added to whichever is actually shown:

- The overlay is a full-screen, non-clickable, non-focusable `FrameLayout` given a high `translationZ`
  so it draws above the keyguard without re-ordering the root's children.
- The glyph itself is a fixed 200 dp `Canvas` view centred inside. **No `RenderEffect` / AGSL shader is
  attached to SystemUI views** (v1.1.0): the lens band is drawn purely with gradients, removing the
  shader-compilation failure mode inside SystemUI.
- Motion is a direct port of the Compose spring choreography (`FaceIdScanAnimation`) using
  `Choreographer` and a 4× omega sub-stepped spring integrator, so transitions stay interruptible.
- When keyguard fades out, the overlay disappears with its parent; in scene-container mode the scene
  window root itself is made invisible on the home scene. A `Choreographer` loop stops itself once
  the glyph has faded to `GONE`.

## Fixes in v1.1.0 (after LSPosed Safe Mode on v1.0.0)

After installing v1.0.0, LSPosed 2.2.3 entered Safe Mode. LSPosed's SystemUI Safe Mode is triggered by
repeated SystemUI crashes, and this module is the only module installed and is scoped to SystemUI.
No device crash log was available, so v1.1.0 removes the most likely crash vectors and makes the
module fail-safe:

- **Removed the AGSL `RuntimeShader` / `RenderEffect`** from the SystemUI overlay. The glyph now draws
  entirely with `Canvas`, `Path` and gradient shaders. A runtime shader failure can no longer happen in
  SystemUI.
- **Every callback that runs inside SystemUI is exception-guarded**: `Choreographer.FrameCallback.doFrame`,
  `onDraw`, `onDetachedFromWindow`, visibility changes, every `post`ed runnable, every main-handler
  block, and every hook body. Errors are logged under `FaceIdLockScreen` and can never escape to
  SystemUI's main thread.
- **Self-disabling**: an overlay that throws is hidden and removed; after 3 errors the controller
  disables itself for the rest of the SystemUI process.
- **No `bringToFront()` / child re-ordering**; external `translationX/Y` written by
  `KeyguardRootViewBinder` is ignored so the overlay stays centred.
- Root injection is limited to known SystemUI root view types; hookers that swallow a call verify that
  the target method really returns `void`; the reflected face-running getter is made accessible safely.
- `exceptionMode=protective` is also declared explicitly in `META-INF/xposed/module.prop`.

If you are reading this while LSPosed is in Safe Mode: **reboot the phone first** (Safe Mode only lasts
until the next reboot), open LSPosed and disable **Face ID Lock Screen** (or use *Disable all modules*),
or uninstall the v1.0.0 APK, and only then install v1.1.0. Have a PIN/pattern ready and keep a root
shell available in case you need to disable the module again.

## Troubleshooting

```bash
adb shell su -c "logcat -s FaceIdLockScreen"
```

On module load into SystemUI you should see `Preparing hooks for com.android.systemui`,
`Hooked …` lines, `Hook installation finished`, and then `Overlay attached to …`.

- **Nothing appears and no `Overlay attached` line:** check that the module is enabled, scoped to
  `com.android.systemui`, and that SystemUI was restarted/rebooted. Check the LSPosed log for module
  load errors.
- **`Skipping …` lines:** your ROM’s SystemUI differs from the PixelOS-AOSP `seventeen` sources this
  module was written against. The remaining hooks still work.
- **Glyph appears but a stock indicator is still visible:** report the logcat output; another
  callback is drawing it.

## Build

```bash
cd lockscreen-module
./gradlew :app:assembleDebug
# Termux/Android needs the native aapt2 override:
./gradlew :app:assembleDebug -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2
```

The result is `app/build/outputs/apk/debug/app-debug.apk`. The build uses AGP 8.7.3, Gradle 8.9,
Kotlin 2.0.21, `compileSdk 35`, `minSdk 33` and only the compile-only
`io.github.libxposed:api:102.0.0` dependency (plus `androidx.annotation` for its signatures).
Kotlin stdlib is packaged because the module launcher activity runs in the module’s own app process.

## Verification status

The module was written against the PixelOS-AOSP `seventeen` sources
(`KeyguardUpdateMonitor`, `KeyguardIndicationController`, `FaceScanningOverlay`,
`KeyguardRootViewBinder`, `SceneWindowRootView`) and compiled cleanly, but the build environment has
no Android device or emulator attached, so it has **not** been runtime-tested on a live PixelOS 17
system. The hooks are defensive by design; if something differs on your build, the logcat tag above
will say which hook was skipped.
