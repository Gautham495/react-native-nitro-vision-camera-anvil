# react-native-nitro-vision-camera-anvil

Long video recording for [react-native-vision-camera](https://github.com/mrousavy/react-native-vision-camera) v5 that survives crashes, written as real HLS.

Vision Camera's recorder writes one file that only becomes playable when the recording
is stopped cleanly. If the app crashes three minutes in, the three minutes are gone.
Anvil records the same camera through its own output: one continuous encode, cut into
HLS segments on key frames with no frame lost between them. Each segment is on disk and
in the playlist seconds after it was captured.

It is the video sibling of
[react-native-nitro-audio-anvil](https://github.com/Gautham495/react-native-nitro-audio-anvil)
and keeps its recovery calls and upload sentinels.

> **Status: not compiled yet.** The native code was written against the sources of
> Vision Camera 5.2.5, Nitro Modules 0.37.2, StreamPack 3.2.1 and CameraX, and against
> Apple's documentation. It has not been built or run. Run `nitrogen`, build both
> platforms, and go through [Testing checklist](#testing-checklist) before relying on it.

## How it works

```
Vision Camera session
        |
   Anvil output  (a custom Vision Camera output; replaces useVideoOutput)
        |
   iOS:      AVCaptureVideoDataOutput + own mic session -> AVAssetWriter (Apple HLS profile)
   Android:  CameraX VideoCapture -> StreamPack surface -> MediaCodec -> StreamPack TS muxer
        |
   <outputDirectory>/<recordingId>/
     manifest.m3u8          HLS media playlist, rewritten atomically after every segment
     init-00000.mp4         iOS only: initialization segment (#EXT-X-MAP)
     00000-6006.m4s         iOS: fragmented MP4 media segment (index, length in ms)
     00000-6000.ts          Android: MPEG-TS segment
     00000-6000.ts.uploaded marker you create with markSegmentUploaded
```

Anvil does not implement an encoder or a muxer. On iOS both are `AVAssetWriter`. On
Android the encoder is `MediaCodec` driven by
[StreamPack](https://github.com/ThibaultBee/StreamPack) and the muxer is StreamPack's.
Anvil's own code is the bridge from Vision Camera to those, the file cutting, and the
journal.

## What you get and what you do not

| | |
| --- | --- |
| Gap between segments | None. One encoder runs for the whole stretch; a segment boundary is a key frame. |
| Crash or kill | iOS: you lose the segment the encoder was holding (up to `segmentDurationMs`). Android: the open segment is on disk and recovery keeps it. |
| Playback | `manifest.m3u8` is a real HLS playlist. Upload the folder and point a player at it. |
| Pause, interruption | The encoder is flushed and restarted. The playlist gets `#EXT-X-DISCONTINUITY`. |
| Background recording | Not possible. iOS and Android stop camera capture when the app leaves the foreground. The recorder becomes `interrupted` and, with `onInterruption: 'resume'`, continues when frames return. |
| Live streaming | Not here. See `react-native-nitro-media-live-stream`, which adds an RTMP/SRT publisher to the same output. |

## Requirements

- React Native 0.75 or newer with the New Architecture
- `react-native-nitro-modules` 0.37.2 or newer
- `react-native-vision-camera` 5.2.5 or newer
- iOS 15.1 or newer, Android API 24 or newer
- Android: StreamPack 3.2.1 is built with Kotlin 2.4 and Java 18. If your app's Kotlin
  is older than 2.3 the build may refuse to read it. This is untested.

## Installation

```sh
yarn add react-native-nitro-vision-camera-anvil react-native-vision-camera react-native-nitro-modules
cd ios && pod install
```

Camera and microphone permissions are declared by your app, as Vision Camera's
installation guide describes. This library adds none.

## Usage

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
      outputDirectory: recordingsDirectory, // an absolute path that survives restarts
      recordingId: `rec-${Date.now()}`,
      segmentDurationMs: 6000,
      onInterruption: 'resume',
      storageWarningBytes: 500 * 1024 * 1024,
    });

    const uploadedInits = new Set<string>();
    recorder.addSegmentCompletedListener(async (segment) => {
      if (segment.initFilename !== '' && !uploadedInits.has(segment.initFilename)) {
        uploadedInits.add(segment.initFilename);
        await upload(`${recorder.folderPath}/${segment.initFilename}`);
        await recorder.markSegmentUploaded(segment.initFilename);
      }
      await upload(segment.filePath);
      await recorder.markSegmentUploaded(segment.filename);
    });
    recorder.addManifestUpdatedListener(async (manifestPath) => {
      await upload(manifestPath);
      await recorder.markSegmentUploaded('manifest.m3u8');
    });

    await recorder.start();
    // later
    const segments = await recorder.stop();
  }

  return <Camera device={device} isActive={true} outputs={[output]} style={{ flex: 1 }} />;
}
```

Use the Anvil output instead of `useVideoOutput(...)`, not next to it. On Android both
are CameraX video-capture use cases and a camera takes only one.

Ask for the microphone permission before the first `start()` when `enableAudio` is on.

### After a crash

```ts
const orphans = await VisionCameraAnvil.discoverOrphanedRecordings(recordingsDirectory);
for (const orphan of orphans) {
  // Continue it:
  const recorder = await VisionCameraAnvil.createRecorder(output, {
    ...config,
    recordingId: orphan.recordingId,
    resume: true,
  });
  await recorder.start();
}
// And upload whatever did not make it:
const pending = await VisionCameraAnvil.retryPendingUploads(recordingsDirectory);
```

See [recovery.md](./recovery.md) for what exactly is repaired and why it is safe.

## API

### `VisionCameraAnvil`

| Method | |
| --- | --- |
| `createOutput(options)` | The camera output to pass to `<Camera outputs>`. |
| `createRecorder(output, config)` | Returns a recorder in the `idle` state. |
| `discoverOrphanedRecordings(outputDirectory)` | Repairs and lists recordings that were not stopped. |
| `retryPendingUploads(outputDirectory)` | Lists files without an `.uploaded` marker, in the order a player needs them. |
| `markSegmentUploaded(outputDirectory, recordingId, filename)` | Creates the marker. |
| `concatenate(outputDirectory, recordingId, outputPath)` | Joins all segments into one `.mp4` without re-encoding. |
| `deleteRecording(outputDirectory, recordingId)` | Deletes the recording folder. |
| `getCameraPermissionStatus()` and friends | Same information as Vision Camera's permission API, kept for parity with audio-anvil. |

### `AnvilOutputOptions`

| Field | Default | |
| --- | --- | --- |
| `targetWidth`, `targetHeight` | 1920, 1080 | Landscape size. iOS records what the camera delivers closest to it; Android scales to exactly this. |
| `frameRate` | 30 | |
| `videoBitRate` | 6000000 | |
| `videoCodec` | `'h264'` | Or `'hevc'`. |
| `enableAudio` | `true` | Anvil captures the microphone itself. |
| `audioBitRate` | 128000 | AAC. |

### `RecorderConfig`

| Field | |
| --- | --- |
| `outputDirectory` | Absolute path or `file://` URL holding all recording folders. |
| `recordingId` | Folder name. One path component. |
| `resume` | `true` to continue an unsealed recording. |
| `segmentDurationMs` | A multiple of 1000 between 1000 and 60000. |
| `onInterruption` | `'resume'` to continue when frames return, `'hold'` to wait for `resume()`. |
| `storageWarningBytes` | Free-space threshold for the storage warning. `0` turns it off. |

### Recorder

Properties: `recordingId`, `folderPath`, `manifestPath`, `state`, `totalDurationMs`.

Methods: `start()`, `pause()`, `resume()`, `stop()`, `rotateSegment()`,
`markSegmentUploaded(filename)`.

Listeners: `addSegmentCompletedListener`, `addManifestUpdatedListener`,
`addInterruptionListener`, `addStorageWarningListener`, `addErrorListener`. Each returns
`{ remove() }`.

States: `idle` → `recording` ⇄ `paused`, `recording` ⇄ `interrupted`, any → `stopped`.

Full descriptions are in the TypeScript doc comments under `src/`.

## Platform notes

**iOS**

- Segments are fragmented MP4 (`.m4s`) and need their initialization segment. Each
  stretch of recording (after start, resume, an interruption or `rotateSegment()`) has
  its own `init-NNNNN.mp4`.
- Segment targets are whole seconds, as HLS asks. The encoder forces a key frame at
  each boundary.
- The microphone runs in a second capture session, the way Vision Camera's own
  persistent recorder does it. Audio timestamps are converted to the camera's clock.
- Front-camera video is recorded as the camera delivers it. Anvil cannot read the
  mirror mode Vision Camera chose, because that field is internal.
- The pod ships a privacy manifest for the disk-space API (reason `E174.1`).

**Android**

- Segments are MPEG-TS and each plays by itself.
- Key frames come once per second, so a cut lands within a second of the target and
  `rotateSegment()` takes up to a second.
- CameraX chooses the camera resolution. StreamPack scales to `targetWidth` x
  `targetHeight`. CameraX's own resolution setting for custom outputs is not public.
- Front-camera video is mirrored, which is what CameraX's "front only" mirror mode does.
- The orientation is fixed while the encoder runs. A change of
  `outputOrientation` applies from the next `start()` or `resume()`.
- Anvil uses StreamPack interfaces marked internal (`StreamerPipeline`, custom source,
  custom endpoint). The StreamPack version is pinned for that reason.

## For native library authors

The output is also the shared capture core for other libraries:

- iOS: cast the `CameraOutput` to `AnvilCaptureSource` and add an `AnvilSampleConsumer`.
  You get every camera frame and microphone buffer on one clock.
- Android: cast it to `AnvilCaptureProvider`, `awaitPipeline()`, and call
  `createEncodingOutput(...)` for your own endpoint.

`react-native-nitro-media-live-stream` is built this way.

## Differences from audio-anvil

- No PCM or speaker-window listeners. On iOS a native consumer can get the microphone
  buffers; there is no JS event for them.
- No background recording and no foreground service: cameras stop in the background.
- No route-change or permission-change events.

## Testing checklist

Nothing below has been verified on a device.

1. `yarn nitrogen`, then build iOS and Android. Expect compile errors to fix.
2. Record 60 s with 6 s segments. Play `manifest.m3u8` in Safari / AVPlayer (iOS output)
   and in ExoPlayer or hls.js (Android output). There must be no stutter at boundaries.
3. **Kill test.** Kill the app mid-segment. Relaunch, call
   `discoverOrphanedRecordings`. iOS: finished segments only. Android: also the segment
   that was open, and it must play.
4. **Clap test.** Record a clap, check audio against video in the output. Repeat after
   the phone slept, after a call, and with AirPods connecting mid-recording.
5. Resume an orphan. File numbers continue; the playlist has a discontinuity.
6. Background the app while recording, wait, return. Expect `began`, then `ended`.
7. Switch the camera while recording, on both platforms.
8. `pause()` / `resume()` / `rotateSegment()` / `stop()` in quick succession.
9. `concatenate()` a recording with a pause in it. Check orientation and sync.
10. Android: check which resolution CameraX picks, and the orientation of the encoded
    video for back and front cameras in portrait and landscape.
11. Android: confirm the app's Kotlin version can consume StreamPack 3.2.1.
12. Fill the disk until the storage warning fires.

## License

MIT
