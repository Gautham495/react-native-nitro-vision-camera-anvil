# Recovery

How a recording survives a crash, and what the recovery calls do.

## What is on disk at any moment

iOS:

```
<recordingId>/
  manifest.m3u8
  init-00000.mp4        initialization segment of the first stretch
  00000-6006.m4s        finished, listed
  00001-6006.m4s        finished, listed
                        (the encoder holds the next segment in memory)
```

Android:

```
<recordingId>/
  manifest.m3u8
  00000-6000.ts                 finished, listed
  00001-6000.ts                 finished, listed
  00002-s1765580000000.ts.part  being written
```

Two naming rules do most of the work:

- **A file with a segment name is complete.** iOS writes each segment to a temp name and
  renames it. Android writes the open segment under a `.part` name and renames it when
  it is closed. Either way the final name appears in one atomic step.
- **The length is in the name** (`00001-6006` is segment 1, 6006 ms). A finished segment
  can be put in the playlist without opening it.

The manifest is rewritten atomically (temp file, flush, rename, flush directory) after
every segment, so it is always either the old or the new version.

## What a crash can leave behind

| Leftover | Cause | Repair |
| --- | --- | --- |
| A finished segment the manifest does not list | Crash between the rename and the manifest write | Added to the manifest, with the length from its name |
| `*.ts.part` (Android) | Crash while a segment was open | Kept: renamed to a segment name and added. MPEG-TS has no closing index, so the bytes on disk play. Its length is the time from opening the file (in its name) to its last write. |
| `*.tmp` | Crash during an atomic write | Deleted |
| A listed segment whose file is gone | Deleted from outside | Entry removed, discontinuity marked |

On iOS there is no open file to salvage. `AVAssetWriter` hands a segment over only when
it is complete, so the most a crash loses is `segmentDurationMs`.

## `discoverOrphanedRecordings(outputDirectory)`

For every folder with a manifest that has no `#EXT-X-ENDLIST`, it applies the repairs
above and returns a `RecoveredRecording` with the repaired segment list. Folders that
belong to a recorder that is alive in this process are skipped, so calling this while
recording is safe.

## Continuing a recording

```ts
const recorder = await VisionCameraAnvil.createRecorder(output, {
  ...config,
  recordingId: orphan.recordingId,
  resume: true,
});
await recorder.start();
```

`createRecorder` with `resume: true` runs the same repair, so calling
`discoverOrphanedRecordings` first is not required. New segments are numbered after the
highest existing one and are preceded by `#EXT-X-DISCONTINUITY`.

## Interruptions

Vision Camera does not tell a custom output when its session is interrupted. Anvil
notices in two ways: no camera frame for two seconds, and (iOS) the app entering the
background. It then:

1. flushes the encoder, so what it held becomes the last segment,
2. writes `#EXT-X-DISCONTINUITY` after it,
3. sets the state to `interrupted` and emits `began`.

With `onInterruption: 'resume'`:

- iOS keeps a fresh encoder attached to the output. The first frame that arrives starts
  it, and recording continues.
- Android restarts the encoder after 0.5, 1, 2, 4 and 8 seconds while the app is in the
  foreground, and starts over each time the app returns to the foreground.

If the app is killed while `interrupted`, the folder is found by
`discoverOrphanedRecordings` with `wasInterrupted: true`.

## Uploads

Anvil does not upload. It tracks what you tell it:

- `markSegmentUploaded(filename)` creates an empty `<filename>.uploaded` file. It
  accepts media segments, initialization segments and `manifest.m3u8`.
- `retryPendingUploads(outputDirectory)` lists everything without a marker, in playback
  order: an initialization segment before the segments that need it, the manifest last.
- Each rewrite of the manifest removes `manifest.m3u8.uploaded`, so a manifest that
  changed after you uploaded it is listed again.

## Limits of the durability guarantees

iOS uses `F_FULLFSYNC`, which asks the storage to flush its cache. Android uses
`fsync`, and syncs a segment when it is closed, not while it is being written. Both
protect against app crashes and kills. Neither is a guarantee against sudden power loss
on every device.
