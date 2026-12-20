# What was verified, and what was not (2026-12-13)

Nothing in this package was compiled or run. `nitrogen`, Xcode and Gradle could not be
used where it was written (no access to the npm registry). The TypeScript API was
type-checked against stub declarations of the peer libraries.

## Read in source before writing against it

| Dependency                 | Version                            | Where from                                         | What was read                                                                                                                                                                                                                                                                     |
| -------------------------- | ---------------------------------- | -------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| react-native-vision-camera | 5.2.5 (commit d54fc48, 2026-11-25) | GitHub                                             | `NativeCameraOutput` on both platforms, the barcode-scanner package as the model for a third-party output, the frame output that uses `AVAssetWriter`, the audio session, how the Android session calls `createUseCase`                                                           |
| Nitro Modules              | 0.37.2 (tag)                       | GitHub                                             | `Promise` API in Swift and Kotlin, `HybridObject.dispose`                                                                                                                                                                                                                         |
| StreamPack                 | 3.2.1 (commit 04f9ba3, 2026-12-03) | GitHub                                             | `StreamerPipeline`, `VideoInput` (when the input surface is created), source and endpoint interfaces, `TsMuxer` (tables and parameters before each key frame), `Frame`, codec configs, the renderer's use of the source info provider, timebase conversion, microphone timestamps |
| CameraX                    | main branch, 2026-12-05            | GitHub                                             | `VideoOutput`, `VideoCapture` (surface request, when it inserts its own processing step, mirror handling), `SurfaceRequest` and `TransformationInfo` public methods                                                                                                               |
| AVAssetWriter HLS mode     |                                    | Apple, WWDC 2020 session 10011 and class reference | Initializer, profile, segment interval (whole seconds), delegate method, forced key frames when encoding                                                                                                                                                                          |

Vision Camera 5.2.5 uses CameraX 1.7.0-rc02; the CameraX sources read were the main
branch, which may differ in details.

## Not verified

- That any of it compiles.
- `AVAssetSegmentReport.trackReports` and the track report's `mediaType` and `duration`: written from memory of Apple's sample, not re-read.
- Audio priming with the Apple HLS profile: Apple's talk describes an offset technique this code does not apply.
- That `AVURLAsset` and passthrough export accept the fragmented MP4 that `concatenate` builds on iOS.
- Android rotation and mirroring: the mapping from CameraX's transformation info to StreamPack's source info provider is derived from reading both renderers, not from a run.
- Android resolution: CameraX picks it; what it picks for a custom output was not observed.
- That the app's Kotlin compiler can read StreamPack 3.2.1 (built with Kotlin 2.4.10).
- That releasing StreamPack's surface on a camera switch does not upset CameraX.
- A/V sync on either platform.
- Every `devDependencies` version in `package.json` other than Nitro and Vision Camera.

## Where the built design differs from the Dec 6 plan

1. **Two encoders on Android when recording and streaming, not one.** The plan was a
   second StreamPack endpoint on the same encoder. StreamPack has that (`DualEndpoint`),
   but it ties both to one bit rate and one lifecycle. Each consumer now adds its own
   encoding output to the shared pipeline, which is also how iOS works.
2. **The muxer is wrapped, not followed by a sink.** The plan had a sink that looks for
   the program tables to find cut points. The tables are also re-sent periodically, so
   that is not a reliable signal. Anvil's endpoint sees each frame before it is muxed
   and cuts when a video key frame arrives.
3. **Segment file names carry the length** (`00012-6006.ts`). That removes the need to
   parse media files during recovery.
4. **The open segment on Android is kept by recovery** (`.part` file). The plan only
   said a kill loses the unfinished part.
5. **`rotateSegment()` on iOS restarts the encoder**, because `AVAssetWriter` cannot
   flush a segment on request while it is encoding.
6. **Interruptions are detected by missing frames**, because Vision Camera does not
   notify custom outputs.
7. **`concatenate` writes `.mp4` on both platforms** (remux on Android, export on iOS)
   instead of a `.ts` byte-append on Android.
8. **Microphone setup on Android happens at the first `start()`**, not when the output
   is created, because the permission may not be granted yet.
