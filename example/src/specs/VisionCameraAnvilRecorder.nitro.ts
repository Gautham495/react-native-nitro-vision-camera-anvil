import type { HybridObject } from 'react-native-nitro-modules';
import type { VisionCameraAnvilListenerSubscription } from '../types/VisionCameraAnvilListenerSubscription';
import type { RecorderState } from '../types/RecorderState';
import type { RecordingSegment } from '../types/RecordingSegment';
import type { VisionCameraAnvilInterruptionEvent } from '../types/VisionCameraAnvilInterruptionEvent';
import type { StorageWarningEvent } from '../types/StorageWarningEvent';
import type { RecorderError } from '../types/RecorderError';

/**
 * One video recording, stored as a folder of HLS segments plus a manifest.
 *
 * The camera frames go through one continuous encode. The encoder cuts a segment on a
 * key frame every `segmentDurationMs` without dropping a frame, so consecutive
 * segments play back seamlessly. Each finished segment is written to disk, added to
 * the manifest and reported to JS.
 *
 * Neither platform records camera video while the app is in the background. When
 * capture stops, the recorder becomes `interrupted` and the manifest gets a
 * `#EXT-X-DISCONTINUITY`.
 *
 * Events for one recorder are delivered in order: `segmentCompleted` for a segment
 * always comes before the `manifestUpdated` that lists it.
 *
 * Create one with `VisionCameraAnvil.createRecorder(output, config)`.
 */
export interface VisionCameraAnvilRecorder
  extends HybridObject<{
    ios: 'swift';
    android: 'kotlin';
  }> {
  /**
   * The id you passed to `createRecorder`. It is the folder name.
   */
  readonly recordingId: string;
  /**
   * Absolute path of the recording folder.
   */
  readonly folderPath: string;
  /**
   * Absolute path of `manifest.m3u8`. The file exists once `start()` has resolved.
   */
  readonly manifestPath: string;
  /**
   * Current lifecycle state.
   */
  readonly state: RecorderState;
  /**
   * Length of the recording so far in milliseconds: the finished segments plus the
   * time since the last one was finished while recording. It does not grow while
   * paused or interrupted.
   */
  readonly totalDurationMs: number;

  /**
   * Creates the folder and manifest if needed and starts encoding. Resolves when the
   * encoder has accepted the first frame.
   *
   * Rejects when the recorder is not `idle`, when the output is not attached to a
   * running camera (no frame arrives within a few seconds), or when the encoder cannot
   * start. After a rejection the recorder is `idle` again.
   */
  start(): Promise<void>;
  /**
   * Ends the current stretch of recording: the encoder is flushed and what it holds
   * becomes the last segment before the pause. Resolves when that segment is in the
   * manifest. Valid while `recording` or `interrupted`.
   */
  pause(): Promise<void>;
  /**
   * Continues recording with a fresh encoder. Valid from `paused` and `interrupted`.
   * Resolves when the encoder has accepted the first frame. After a rejection the
   * recorder is back in the state it was in.
   */
  resume(): Promise<void>;
  /**
   * Flushes the encoder, writes `#EXT-X-ENDLIST` to the manifest and resolves with
   * every segment of the recording, including those from before a resume. The
   * recorder cannot be used afterwards. Valid in every state; calling it again
   * resolves with the same list.
   *
   * It does not wait for your uploads.
   */
  stop(): Promise<RecordingSegment[]>;
  /**
   * Ends the open segment early. Resolves with the segment that was finished.
   *
   * iOS restarts the encoder to do this, without dropping frames; the manifest gets a
   * `#EXT-X-DISCONTINUITY` at that point. Android cuts at the next key frame, at most
   * one second later. Valid while `recording`.
   */
  rotateSegment(): Promise<RecordingSegment>;

  /**
   * Writes a `${filename}.uploaded` sentinel next to the file. Call it after your
   * upload of that file succeeded. `retryPendingUploads` skips files that have one.
   * Safe to call more than once.
   */
  markSegmentUploaded(filename: string): Promise<void>;

  /**
   * Capture was taken away by the system, or came back.
   */
  addInterruptionListener(
    listener: (event: VisionCameraAnvilInterruptionEvent) => void
  ): VisionCameraAnvilListenerSubscription;
  /**
   * Free disk space was below `storageWarningBytes` when a segment was finished.
   */
  addStorageWarningListener(
    listener: (event: StorageWarningEvent) => void
  ): VisionCameraAnvilListenerSubscription;
  /**
   * A segment file was finished and added to the manifest.
   */
  addSegmentCompletedListener(
    listener: (segment: RecordingSegment) => void
  ): VisionCameraAnvilListenerSubscription;
  /**
   * `manifest.m3u8` was rewritten. The listener receives its absolute path. Fires
   * after every finished segment, when a pause or interruption is recorded, and when
   * `stop()` seals the manifest.
   */
  addManifestUpdatedListener(
    listener: (manifestPath: string) => void
  ): VisionCameraAnvilListenerSubscription;
  /**
   * A failure that happened outside a method call.
   */
  addErrorListener(
    listener: (error: RecorderError) => void
  ): VisionCameraAnvilListenerSubscription;
}
