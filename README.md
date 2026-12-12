# BlurLite

**Private, fully on-device blur for photos and videos.**

BlurLite automatically finds and hides faces, license plates, and whole people
in your media. Detection, tracking, editing, and exporting all run locally on
your phone — there are no accounts, no cloud processing, no ads, and no
analytics. The app does not even request the `INTERNET` permission.

[**Download the latest APK**](../../releases/latest) · [Report an issue](../../issues)

![Platform](https://img.shields.io/badge/platform-Android%208.0%2B-3DDC84)
![Language](https://img.shields.io/badge/language-Java%2017-ED8B00)
![License](https://img.shields.io/badge/license-MIT-047857)

---

## Highlights

- **Automatic detection** — faces with ML Kit, license plates with ML Kit text
  recognition plus heuristics, and whole people with MediaPipe Pose
  segmentation.
- **Fast and Precise scans** — Fast mode is tuned for quick multi-face recall;
  Precise mode adds tiled and zoomed passes for small or distant faces, plus a
  landmark second opinion that rejects look-alike detections such as a
  thumbs-up hand.
- **Batch photo scanning** — scan every photo in a project in one pass, then
  review detected faces grouped and labelled by photo.
- **Video tracking** — Hungarian matching and Kalman smoothing keep boxes
  stable across frames, with keyframed tracks and frame-accurate scrubbing.
- **Flexible hiding styles** — Gaussian blur, pixelate, black & white, solid
  colour, or emoji. Rectangle, oval, or mask shapes, adjustable intensity and
  face-box scale, per-box colour/emoji overrides, and a keep-selected-sharp
  inversion mode.
- **Manual control** — draw extra areas with a brush, erase with a reveal tool,
  or move and resize any detected box.
- **Local projects** — poster thumbnails, rename, delete, and start over.
  Exports go to `Pictures/BlurLite` or `Movies/BlurLite` only when you tap
  Export.
- **No watermark. No uploads. No network permission.**

## Download

Grab the signed APK from the [latest release](../../releases/latest).

| | |
|---|---|
| Package | `com.blurify.lite` |
| Version | `1.2.0` |
| Minimum Android | 8.0 (API 26) |
| Architecture | `arm64-v8a` |
| Size | ~45 MB |

> The release APK is signed with a local development key so it can be installed
> directly. Build from source if you prefer to verify or sign it yourself.

## What's new in 1.2.0

- **Video export audio fixed** — exported videos reliably keep their audio
  track, including sources whose audio codec has to be re-encoded.
- **Blur follows faces** — video scans now sample exact frames rather than
  snapping to keyframes, so boxes track motion instead of staying still.
- **Fewer missed faces** — single-pass video frames no longer get restricted to
  only the most prominent face.
- **More robust video export** — byte-buffer decoding replaces the Surface /
  ImageReader handoff, with a clear message if a device encoder cannot finish.
- **Removed the voice-change option** and the in-app "Rate this app" prompt.

## Privacy

BlurLite is built around a simple rule: **your media never leaves your device.**

- No `INTERNET` permission is declared in the manifest.
- Imported media is copied into app-private storage for editing.
- Project files and edits stay in that same private storage.
- The originals in your gallery are never modified or deleted.
- There are no accounts, ads, analytics SDKs, or crash-reporting services.

You can remove every project copy and edit from the **About → Your data &
deletion** screen, or by uninstalling the app.

## How it works

1. **Import** a photo, a batch of photos, or a video (up to 10 minutes).
2. **Scan** with Fast or Precise mode. Large images are tiled so small faces
   become a larger fraction of each detector input; overlapping results are
   de-duplicated, and boxes are expanded to cover the whole face.
3. **Review** the detected faces in the picker, adjust selections, resize or
   move boxes, and add manual areas where needed.
4. **Export** a full-resolution photo or a re-encoded video locally.

The detection pipeline is implemented in
[`detection/`](app/src/main/java/com/blurify/lite/detection):

- `Detectors.java` — ML Kit face and plate detection, tiling, de-duplication,
  and threshold tuning for Fast/Precise modes.
- `FaceVerifier.java` — a conservative landmark recheck for large Precise-mode
  candidates, used to reject hand-like false positives without dropping real
  faces.
- `PersonDetector.java` — MediaPipe Pose segmentation masks for whole-person
  hiding.
- `ScanService.java` — photo and video scan orchestration, tracking, and
  progress reporting.

## Build from source

**Requirements**

- JDK 17
- Android SDK Platform 35 and Build Tools 35
- Android Studio (recommended) or the command-line SDK tools

**Clone and build**

```bash
git clone https://github.com/notXciting/BlurLite.git
cd BlurLite

export JAVA_HOME=/path/to/jdk-17      # Windows: set JAVA_HOME=C:\path\to\jdk-17
./gradlew assembleDebug               # Windows: gradlew.bat assembleDebug
./gradlew testDebugUnitTest
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

**Release build**

Gradle produces an unsigned release APK; sign it with your own key before
distributing:

```bash
./gradlew assembleRelease

$ANDROID_HOME/build-tools/35.0.0/zipalign -f -p 4 \
  app/build/outputs/apk/release/app-release-unsigned.apk app-release-aligned.apk

$ANDROID_HOME/build-tools/35.0.0/apksigner sign \
  --ks my-release-key.jks --out BlurLite-release.apk app-release-aligned.apk
```

## Project structure

```text
app/src/main/java/com/blurify/lite/
├── core/        Project model, rectangle math, Hungarian matching, Kalman smoothing
├── detection/   ML Kit face/plate detection, pose segmentation, scan orchestration
├── media/       Import, decoding, video export, audio handling
├── render/      Blur, pixelate, monochrome, solid, emoji and mask rendering
├── storage/     Project persistence and preferences
└── ui/          Main, editor, export, legal, about and share screens

app/src/test/java/com/blurify/lite/
└── ...          JVM unit tests for cores, tracking, detectors and face geometry
```

## Tech stack

- Java 17 and Android framework views (no Compose, no Material Components)
- Android Gradle Plugin 8.13
- ML Kit face detection and text recognition (bundled models)
- MediaPipe Tasks Vision pose landmarker
- JUnit 4 for unit tests

## Testing

```bash
./gradlew testDebugUnitTest
./gradlew lintDebug
```

The test suite covers rectangle math, track grouping, clipped-box
de-duplication, face-landmark plausibility, and blur/effect helpers.

## Compatibility and limitations

- `arm64-v8a` devices only.
- Detection is automatic but imperfect. Always review the preview before
  sharing an export; add manual areas if something is missed.
- Video export is re-encoded with MediaCodec. Very long or unusual codecs may
  take longer to process.
- The release APK is a development-signed build, not a Play Store submission.

## License

BlurLite is open source under the [MIT License](LICENSE).

## Author

Designed and developed by **Jee** ([@notXciting](https://github.com/notXciting)).
