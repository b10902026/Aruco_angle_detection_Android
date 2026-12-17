# Android Turntable ArUco

Native Android prototype for the user's Android phone. The app uses the rear camera through CameraX, detects OpenCV `DICT_4X4_50` IDs 0–5, calibrates their relative angles, measures accumulated rotation, and estimates the turntable center and axis from marker pose tracks.

## Calibration and measurement

1. Point the rear camera at the top of the turntable. Angle calibration is most reliable when you keep the camera aimed steadily while rotating the table.
2. Grant camera permission when Android asks.
3. Slowly rotate the turntable through one full revolution. All six IDs must be seen and linked. The center and axis are then calculated live from the 3D positions of at least three visible top markers in each frame, so the result follows camera movement instead of reusing an old camera-space estimate.
4. Press **Start measuring** when the app says `CALIBRATION READY`. The app starts elapsed time on button press, reports accumulated angle, and estimates angular velocity in degrees per second and RPM from camera-frame timestamps.
5. Press **Reset / recalibrate** to start over.

The black ArUco square must be 50 mm wide for metric center estimates. The live center fit assumes the marker centers lie on one flat circle around the turntable axis. At least three markers must be visible at once; otherwise the overlay is hidden until a valid current-frame fit is available. If Camera2 does not expose calibrated intrinsics on a phone, the app reports that its center scale is approximate. Angle measurement does not require metric camera calibration.

CameraX uses `STRATEGY_KEEP_ONLY_LATEST` to discard stale frames when analysis cannot keep up. Preview and analysis share one CameraX `ViewPort`; marker overlays use CameraX's image-to-preview transform so rotation and center-crop stay aligned. The screen reports measured processing FPS and per-frame detector time.

## Build on macOS

Requirements: Android SDK Platform 36, Android Build Tools, Java 17 or newer, and network access on the first build to download Gradle and Maven dependencies. Android Studio is optional if the Unity Android SDK/JDK are already installed.

From this folder:

```sh
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Install it to a USB-debugging-enabled phone with:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open this folder in Android Studio to edit or run the app from its UI.
