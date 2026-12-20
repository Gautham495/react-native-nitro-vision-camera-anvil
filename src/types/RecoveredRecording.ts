import type { RecordingSegment } from './RecordingSegment';

/**
 * A recording folder whose `manifest.m3u8` is not sealed: the previous run of the app
 * ended before `stop()` finished.
 *
 * Before this object is returned Anvil has already repaired the folder: missing files
 * are dropped from the manifest, finished segments the manifest did not list yet are
 * added, and temporary files are removed.
 *
 * Next, do exactly one of:
 * - Resume: `createRecorder(output, { recordingId, resume: true, ... })`, then `start()`.
 * - Keep as it is: upload what `retryPendingUploads` lists, or `concatenate(...)`.
 * - Discard: `deleteRecording(...)`.
 */
export interface RecoveredRecording {
  recordingId: string;
  /**
   * Absolute path of the recording folder.
   */
  folderPath: string;
  /**
   * Absolute path of `manifest.m3u8` inside `folderPath`.
   */
  manifestPath: string;
  /**
   * Every segment in the repaired manifest, in order.
   */
  segments: RecordingSegment[];
  /**
   * Sum of the segment lengths.
   */
  totalDurationMs: number;
  /**
   * `true` when the manifest ends with a `#EXT-X-DISCONTINUITY`: the recording was in
   * the `interrupted` state when the app ended.
   */
  wasInterrupted: boolean;
}
