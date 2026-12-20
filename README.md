<a href="https://gauthamvijay.com">
  <picture>
    <img alt="react-native-nitro-vision-camera-anvil" src="./docs/img/banner.png" />
  </picture>
</a>

# react-native-nitro-vision-camera-anvil

**React Native Nitro Module** for **crash-surviving, long-form video recording** on [react-native-vision-camera](https://github.com/mrousavy/react-native-vision-camera) v5 — one continuous encode, cut on key frames into HLS segments with no gap between them, journaled in a live HLS manifest as it goes. Built for recordings longer than a couple of minutes that must survive crashes, force-quits and dead batteries, and upload to your object store while they happen.

---

> [!WARNING]
>
> **Beta.** Recording works on iOS and Android. The library needs more testing across devices and long sessions before a stable release, so expect rough edges and please report what you find.

> [!NOTE]
>
> - This is the video sibling of [react-native-nitro-audio-anvil](https://github.com/Gautham495/react-native-nitro-audio-anvil). Same idea, same recovery calls, same upload sentinels, applied to a camera.
> - Vision Camera's recorder writes one `.mp4` / `.mov` that only becomes playable when the recording is stopped cleanly. If the app is killed three minutes in, the three minutes are gone. That is not a Vision Camera bug: a container that needs a finalize step is the wrong shape for a recording that can be interrupted at any second.
> - Splitting that recorder into short files does not fix it either. iOS has to stop a file before starting the next and CameraX has no split call, so every boundary drops frames.
> - Anvil plugs into Vision Camera as a **custom camera output** and records the frames itself. One encoder runs for the whole stretch and a segment boundary is just a key frame, so there is **no gap between segments**. Each segment is on disk and in `manifest.m3u8` seconds after it was captured.
> - Anvil does **not** implement an encoder or a muxer. iOS uses `AVAssetWriter` in Apple's HLS profile. Android uses `MediaCodec` driven by [StreamPack](https://github.com/ThibaultBee/StreamPack) and StreamPack's MPEG-TS muxer. Anvil's own code is the bridge from Vision Camera to those, the file cutting, and the journal.
> - Because the output is real HLS, the same segments that survive a crash also **upload live to R2 (or any object store) during recording**, and any HLS player can play the manifest.
>
> **What you get out of the box:**
>
> - A Vision Camera output (`VisionCameraAnvil.createOutput`) you pass to `<Camera outputs>` instead of `useVideoOutput`
> - `VisionCameraAnvil.defaultOutputDirectory` — a ready-made recordings folder, so no file-system library is needed
> - Gapless H.264 or HEVC video with AAC audio, cut every `segmentDurationMs`
> - Live HLS manifest rewritten atomically after every segment, sealed with `#EXT-X-ENDLIST` on `stop()`
> - **Folder-per-recording** layout under a `recordingId` you own — one folder, one manifest, one object-key prefix for uploads
> - `VisionCameraAnvil.discoverOrphanedRecordings(dir)` — folder-level recovery after a crash
> - Resume across a crash: `createRecorder(output, { recordingId, resume: true, ... })` continues in the same folder with `#EXT-X-DISCONTINUITY`
> - `VisionCameraAnvil.retryPendingUploads(dir)` — a second recovery queue for files written locally but never confirmed uploaded, via `.uploaded` sentinels
> - `VisionCameraAnvil.concatenate(dir, recordingId, out)` to join the segments into one `.mp4` without re-encoding
> - Interruption events and optional auto-resume when camera frames return
> - Storage warning below a free-space threshold you choose
>
> **What this library does NOT do** (by design):
>
> - **No background recording.** iOS and Android stop camera capture when the app leaves the foreground. The recorder becomes `interrupted` and continues when frames return.
> - **No upload transport.** Anvil emits `addSegmentCompletedListener` and `addManifestUpdatedListener` with file paths; you write the HTTP layer. The example's [`hlsSyncAgent.ts`](./example/src/hlsSyncAgent.ts) and [`uploaderBridge.ts`](./example/src/uploaderBridge.ts) are a working reference (see [Record → Upload, live](#-record--upload-live)). Anvil owns the disk; JS owns the network.
> - **No playback.** Any HLS player works.
> - **No RTMP or SRT.** That is [react-native-nitro-media-live-stream](https://github.com/Gautham495/react-native-nitro-media-live-stream), which attaches a publisher to the same output.
> - **No PCM or speaker-window events.** Use audio-anvil for audio-only work.

---

## 📦 Installation

```bash
yarn add react-native-nitro-vision-camera-anvil react-native-vision-camera react-native-nitro-image react-native-nitro-modules
cd ios && pod install
```

`react-native-nitro-image` is a peer dependency of Vision Camera v5; Vision Camera's Android build needs it.

> [!IMPORTANT]
>
> - **iOS**: working, in beta 🧪
>   - `AVCaptureVideoDataOutput` (via Vision Camera) + Anvil's own microphone session → `AVAssetWriter` with the Apple HLS profile
>   - Output: `init-NNNNN.mp4` + fragmented MP4 `.m4s` segments
>   - iOS 15.1+
> - **Android**: working, in beta 🧪
>   - CameraX `VideoCapture` → StreamPack 3.2.0 pipeline → `MediaCodec` → MPEG-TS `.ts` segments
>   - Android 7.0+ (API 24+)
>   - StreamPack is pinned to 3.2.0 on purpose. 3.2.1 requires `compileSdk` 37 and Android Gradle Plugin 9.1+, which current React Native apps (compileSdk 36, AGP 8.x) cannot consume. 3.2.0 is built with compileSdk 36 and Kotlin 2.2.21.
> - React Native 0.75+ with the New Architecture (required by Nitro Modules), `react-native-nitro-modules` 0.37.2+, `react-native-vision-camera` 5.2.5+.

---

<!-- Demo section: commented out until the demo GIFs are recorded.

## 🎥 Demo

<table>
  <tr>
    <th align="center">🍏 iOS Demo</th>
    <th align="center">🤖 Android Demo</th>
  </tr>
  <tr>
    <td align="center">
    <img src="./docs/videos/iOS.gif" width="300" alt="Demo GIF" />
    </td>
     <td align="center">
    <img src="./docs/videos/android.gif" width="300" alt="Demo GIF" />
    </td>
  </tr>
</table>

---

-->

## 📚 Documentation

| Doc                       | When to read                                                                       |
| ------------------------- | ---------------------------------------------------------------------------------- |
| [Recovery](./recovery.md) | Folder-per-recording layout, `discoverOrphanedRecordings`, resume/finalize/discard |

---

## 🧠 Overview

| Feature                     | Implementation                                                                                                      |
| --------------------------- | ------------------------------------------------------------------------------------------------------------------- |
| Integration                 | A custom Vision Camera `CameraOutput` (`HybridCameraOutputSpec` + `NativeCameraOutput`)                             |
| Format                      | iOS: fragmented MP4 (`.m4s`) + `#EXT-X-MAP` init segments. Android: MPEG-TS (`.ts`)                                 |
| Layout                      | Folder-per-recording under a caller-owned `recordingId`; one `manifest.m3u8` + numbered segments                    |
| Segmentation                | One continuous encode, cut on key frames every `segmentDurationMs`; no frame lost at a boundary                     |
| Durability                  | Manifest rewritten tmp + rename after every segment; segment names carry their length                               |
| Live upload                 | Real HLS — the same segments feed local disk and your per-file uploader                                             |
| Interruptions               | Detected when frames stop for two seconds or the app backgrounds; event emitted; optional auto-resume               |
| Crash & force-quit recovery | `discoverOrphanedRecordings` → `RecoveredRecording[]`                                                               |
| Stitching                   | `concatenate(dir, id, out)` → one `.mp4`, no re-encoding, pauses closed up                                          |
| Upload recovery             | `.uploaded` sentinels; `retryPendingUploads` returns what did not ship, in player order                             |
| Storage guard               | Warning event below a configurable free-space threshold                                                             |
| Shared capture core         | Other native libraries can attach their own consumer to the same output (see [below](#-for-native-library-authors)) |

```
Vision Camera session
        |
   Anvil output  (replaces useVideoOutput)
        |
   iOS:      AVCaptureVideoDataOutput + own mic session -> AVAssetWriter (Apple HLS profile)
   Android:  CameraX VideoCapture -> StreamPack surface -> MediaCodec -> StreamPack TS muxer
        |
   <outputDirectory>/<recordingId>/
     manifest.m3u8          HLS media playlist
     init-00000.mp4         iOS only: initialization segment
     00000-6006.m4s         iOS: media segment (index, length in ms)
     00000-6000.ts          Android: media segment
     00000-6000.ts.uploaded marker created by markSegmentUploaded
```

---

## 🛡️ Fault tolerance, in detail

| Failure                              | What Anvil does                                                                                         | What you get back                                                     |
| ------------------------------------ | ------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------- |
| App force-quit / crash / OOM kill    | Finished segments are already on disk and in the manifest. Discovery repairs the folder on next launch. | iOS: every finished segment. Android: also the segment that was open. |
| Device reboot / battery dies         | Same as force-quit                                                                                      | Same as above                                                         |
| App backgrounded / camera taken away | Frames stop → the encoder is flushed, the segment closed, the recorder becomes `interrupted`            | An `interruption` event; with `onInterruption: 'resume'`, auto-resume |
| Pause / resume                       | Encoder flushed and restarted; manifest gets `#EXT-X-DISCONTINUITY`                                     | A playable recording with the pause removed on `concatenate`          |
| Upload fails mid-recording           | Nothing — uploads are yours. Success is recorded by `.uploaded` sentinels                               | `retryPendingUploads` returns the queue to drain on next launch       |
| Free space low                       | Warning event at `start()` and at rotations                                                             | Time to prompt the user                                               |

**What a kill costs.** iOS: up to one `segmentDurationMs`, because `AVAssetWriter` holds a segment in memory until it is complete. Android: about the last second, because MPEG-TS is written as it is encoded and recovery keeps the open file.

---

## ⚙️ Basic Usage

```tsx
import { useMemo } from 'react';
import { Camera, useCameraDevice } from 'react-native-vision-camera';
import { VisionCameraAnvil } from 'react-native-nitro-vision-camera-anvil';

function Screen() {
  const device = useCameraDevice('back');

  // Create the output once. It owns the encoder pipeline.
  const output = useMemo(
    () =>
      VisionCameraAnvil.createOutput({
        targetWidth: 1920,
        targetHeight: 1080,
        frameRate: 30,
        videoBitRate: 6_000_000,
        enableAudio: true,
      }),
    []
  );

  async function record() {
    const recorder = await VisionCameraAnvil.createRecorder(output, {
      outputDirectory: VisionCameraAnvil.defaultOutputDirectory, // or any absolute path of your own
      recordingId: `rec-${Date.now()}`, // yours to own — one path segment
      segmentDurationMs: 6000, // a multiple of 1000, 1000..60000
      onInterruption: 'resume',
      storageWarningBytes: 500 * 1024 * 1024,
    });

    recorder.addSegmentCompletedListener((segment) => {
      // segment.filePath, segment.filename, segment.initFilename (iOS), segment.durationMs
      syncAgent.enqueue(segment);
    });
    recorder.addManifestUpdatedListener((manifestPath) => {
      syncAgent.enqueueManifest(manifestPath);
    });
    recorder.addInterruptionListener((e) => {
      // e.phase === 'began' | 'ended'
    });
    recorder.addErrorListener((error) =>
      console.warn(error.code, error.message)
    );

    await recorder.start();
    // ...
    const segments = await recorder.stop(); // seals manifest.m3u8 with #EXT-X-ENDLIST
  }

  return (
    <Camera
      device={device}
      isActive={true}
      outputs={[output]}
      style={{ flex: 1 }}
    />
  );
}
```

Use the Anvil output **instead of** `useVideoOutput(...)`, not next to it. On Android both are CameraX video-capture use cases and a camera takes only one.

The snippets below use `const recordingsDir = VisionCameraAnvil.defaultOutputDirectory;`.

### One file instead of segments

```ts
const mp4Path = await VisionCameraAnvil.concatenate(
  recordingsDir,
  recordingId,
  outputPath
);
```

### After a crash

```ts
const orphans =
  await VisionCameraAnvil.discoverOrphanedRecordings(recordingsDir);
for (const orphan of orphans) {
  const recorder = await VisionCameraAnvil.createRecorder(output, {
    ...config,
    recordingId: orphan.recordingId,
    resume: true,
  });
  await recorder.start();
}
```

See [Recovery](./recovery.md) for what is repaired and why it is safe.

### Resuming pending uploads

```ts
const pending = await VisionCameraAnvil.retryPendingUploads(recordingsDir);
for (const item of pending) {
  await upload(item.filePath);
  await VisionCameraAnvil.markSegmentUploaded(
    recordingsDir,
    item.recordingId,
    item.filename
  );
}
```

On iOS, upload each `init-NNNNN.mp4` before the segments that reference it; `retryPendingUploads` already returns files in that order.

---

## ☁️ Record → Upload, live

Because the folder is real HLS, uploading it file by file to an object store (R2, S3) gives you a stream that plays while it is still being recorded. The example does this with two small files:

- [`uploaderBridge.ts`](./example/src/uploaderBridge.ts) asks a backend for a presigned PUT URL and sends the file with [react-native-nitro-cloud-uploader](https://github.com/Gautham495/react-native-nitro-cloud-uploader).
- [`hlsSyncAgent.ts`](./example/src/hlsSyncAgent.ts) listens to the recorder and uploads in the order a player needs.

```ts
import { attachHlsSync, drainPendingUploads } from './hlsSyncAgent';

// On launch: send whatever a previous run wrote but did not upload.
await drainPendingUploads(onSyncEvent);

// While recording:
const detach = attachHlsSync(recorder, onSyncEvent);
await recorder.start();
// ...
await recorder.stop();
detach(); // stops listening; uploads already queued still finish
```

What the agent takes care of:

- **Order.** On iOS each stretch of recording has an initialization segment (`init-NNNNN.mp4`). It is uploaded once, before the first segment that names it in `segment.initFilename`. The manifest update follows its segment.
- **Sentinels.** Each successful upload calls `markSegmentUploaded`, so `retryPendingUploads` skips it next launch. A failed upload writes nothing and is retried then.
- **The end of the recording.** `stop()` emits the last segment and the sealed manifest (`#EXT-X-ENDLIST`) just before it resolves. Detaching keeps those queued uploads, otherwise the copy in the bucket would look like a live stream that never ends.

**Content types.** Upload and serve each file with the right type, and have your backend sign the same value into the presigned URL (S3 and R2 answer 403 `SignatureDoesNotMatch` otherwise):

| File                            | Content-Type                    |
| ------------------------------- | ------------------------------- |
| `manifest.m3u8`                 | `application/vnd.apple.mpegurl` |
| `init-NNNNN.mp4`, `*.m4s` (iOS) | `video/mp4`                     |
| `*.ts` (Android)                | `video/mp2t`                    |

**Uploads after the app leaves the foreground.** The camera stops when the app is backgrounded, and that is exactly when the last, large segments still have to go up. The cloud uploader sends them through a background `URLSession` on iOS, which keeps going after the app is suspended. It needs one hook in your `AppDelegate`; see the uploader's README.

**iOS data protection.** Anvil creates the recording folder and every file in it with `NSFileProtectionCompleteUntilFirstUserAuthentication`. Under the stricter default classes that the Data Protection capability gives an app, a closed file cannot be opened while the phone is locked, and uploads would only work while it is unlocked. You do not need to configure anything.

---

## 🔐 Permissions

This library declares no permissions. Your app declares them as Vision Camera's installation guide describes.

### iOS — `Info.plist`

```xml
<key>NSCameraUsageDescription</key>
<string>Records video</string>
<key>NSMicrophoneUsageDescription</key>
<string>Records sound with your video</string>
```

### Android — `AndroidManifest.xml`

```xml
<uses-permission android:name="android.permission.CAMERA" />
<uses-permission android:name="android.permission.RECORD_AUDIO" />
```

Ask for the microphone permission before the first `start()` when `enableAudio` is on.

---

## 🧾 API

### `VisionCameraAnvil`

| Method                                                        |                                                                                                         |
| ------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------- |
| `defaultOutputDirectory`                                      | A folder that survives restarts: `Documents/anvil-recordings` (iOS), `files/anvil-recordings` (Android) |
| `createOutput(options)`                                       | The camera output to pass to `<Camera outputs>`                                                         |
| `createRecorder(output, config)`                              | Returns a recorder in the `idle` state                                                                  |
| `discoverOrphanedRecordings(outputDirectory)`                 | Repairs and lists recordings that were not stopped                                                      |
| `retryPendingUploads(outputDirectory)`                        | Lists files without an `.uploaded` marker, in the order a player needs them                             |
| `markSegmentUploaded(outputDirectory, recordingId, filename)` | Creates the marker                                                                                      |
| `concatenate(outputDirectory, recordingId, outputPath)`       | Joins all segments into one `.mp4` without re-encoding                                                  |
| `deleteRecording(outputDirectory, recordingId)`               | Deletes the recording folder                                                                            |

### `AnvilOutputOptions`

| Field                         | Default    |                                                                                             |
| ----------------------------- | ---------- | ------------------------------------------------------------------------------------------- |
| `targetWidth`, `targetHeight` | 1920, 1080 | Landscape size. iOS records the closest the camera delivers; Android scales to exactly this |
| `frameRate`                   | 30         |                                                                                             |
| `videoBitRate`                | 6000000    |                                                                                             |
| `videoCodec`                  | `'h264'`   | Or `'hevc'`                                                                                 |
| `enableAudio`                 | `true`     | Anvil captures the microphone itself                                                        |
| `audioBitRate`                | 128000     | AAC. iOS uses the closest rate the encoder accepts at or below this                         |

### `RecorderConfig`

| Field                 |                                                                            |
| --------------------- | -------------------------------------------------------------------------- |
| `outputDirectory`     | Absolute path or `file://` URL holding all recording folders               |
| `recordingId`         | Folder name. One path component                                            |
| `resume`              | `true` to continue an unsealed recording                                   |
| `segmentDurationMs`   | A multiple of 1000 between 1000 and 60000                                  |
| `onInterruption`      | `'resume'` to continue when frames return, `'hold'` to wait for `resume()` |
| `storageWarningBytes` | Free-space threshold for the storage warning. `0` turns it off             |

---

## 📡 Events

| Listener                      | When                                                                                         |
| ----------------------------- | -------------------------------------------------------------------------------------------- |
| `addSegmentCompletedListener` | A segment was closed; contains `filename`, `filePath`, `initFilename`, `index`, `durationMs` |
| `addManifestUpdatedListener`  | `manifest.m3u8` was atomically rewritten; receives its file path                             |
| `addInterruptionListener`     | Camera frames stopped (`began`) or returned (`ended`)                                        |
| `addStorageWarningListener`   | Free space below `storageWarningBytes`                                                       |
| `addErrorListener`            | Pipeline failure; data already on disk is safe                                               |

`RecorderState`: `idle → recording ⇄ paused / interrupted → stopped`. Recorder methods: `start()`, `pause()`, `resume()`, `stop()`, `rotateSegment()`, `markSegmentUploaded(filename)`.

---

## 🧱 Platform notes

**iOS**

- Segments are fragmented MP4 and need their initialization segment. Each stretch of recording (after start, resume, an interruption or `rotateSegment()`) has its own `init-NNNNN.mp4`.
- Segment targets are whole seconds, as HLS asks. The encoder forces a key frame at each boundary.
- The microphone runs in a second capture session, as Vision Camera's own persistent recorder does. Audio timestamps are converted to the camera's clock.
- Audio settings are checked against the encoder before use. If the encoder rejects them, the recording continues video-only and a line is logged to the Xcode console.
- Front-camera video is recorded as the camera delivers it; Vision Camera's chosen mirror mode is internal and cannot be read.
- The pod ships a privacy manifest for the disk-space API.
- When the camera stops because the app is leaving the foreground, the encoder's flush and the manifest rewrite run under a background-task assertion, so iOS does not suspend the app halfway through.

**Android**

- Segments are MPEG-TS and each plays by itself.
- Key frames come once per second, so a cut lands within a second of the target and `rotateSegment()` takes up to a second.
- CameraX chooses the camera resolution; StreamPack scales to `targetWidth` x `targetHeight`.
- Front-camera video is mirrored.
- The orientation is fixed while the encoder runs; a change applies from the next `start()` or `resume()`.
- Anvil uses StreamPack interfaces marked internal. The StreamPack version is pinned exactly for that reason.

---

## 🔌 For native library authors

The output is also a shared capture core:

- iOS: cast the `CameraOutput` to `AnvilCaptureSource` and add an `AnvilSampleConsumer`. You get every camera frame and microphone buffer on one clock.
- Android: cast it to `AnvilCaptureProvider`, `awaitPipeline()`, and call `createEncodingOutput(...)` for your own endpoint.

`react-native-nitro-media-live-stream` is built this way.

---

## 🧩 Supported Platforms

| Platform             | Status                                                                 |
| -------------------- | ---------------------------------------------------------------------- |
| **iOS**              | 🧪 Beta                                                                |
| **Android**          | 🧪 Beta                                                                |
| **iOS Simulator**    | ❌ No camera                                                           |
| **Android Emulator** | ⚠️ Virtual camera only; do not trust timing, orientation or sync there |

---

## 🔧 Building the library

```sh
yarn install
yarn nitrogen        # generates nitrogen/generated from src/specs/*.nitro.ts
yarn typecheck
```

`nitrogen/generated/` must be committed and shipped in the npm package.

This library takes and returns Vision Camera's `CameraOutput` in its Nitro spec, the same way Vision Camera's own add-on packages (for example `react-native-vision-camera-barcode-scanner`) do. That needs four things to be in place:

1. **`react-native-vision-camera` installed in the library root** (it is in `devDependencies` and `peerDependencies`). Nitrogen reads the type from `node_modules`; if it is missing you get `The TypeScript type "CameraOutput" resolved to any`.
2. **Gradle**: `implementation project(":react-native-vision-camera")` in `android/build.gradle`.
3. **CMake**: `find_package(react-native-vision-camera REQUIRED)` and link `react-native-vision-camera::VisionCamera` in `android/CMakeLists.txt`.
4. **Podspec**: `s.dependency 'VisionCamera'`.

The example app must depend on `react-native-vision-camera`, `react-native-nitro-image` and `react-native-nitro-modules` itself, so that autolinking creates those Gradle projects and pods.

---

## 🤝 Contributing

Contributions are welcome!

- [Development Workflow](CONTRIBUTING.md#development-workflow)
- [Sending a Pull Request](CONTRIBUTING.md#sending-a-pull-request)
- [Code of Conduct](CODE_OF_CONDUCT.md)

---

## 🪪 License

MIT © [**Gautham Vijayan**](https://gauthamvijay.com)

---

Made with ❤️ and [**Nitro Modules**](https://nitro.margelo.com)
