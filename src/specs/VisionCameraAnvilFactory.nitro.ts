import type { HybridObject } from 'react-native-nitro-modules';
import type { CameraOutput } from 'react-native-vision-camera';
import type { VisionCameraAnvilRecorder } from './VisionCameraAnvilRecorder.nitro';
import type { AnvilOutputOptions } from '../types/AnvilOutputOptions';
import type { RecorderConfig } from '../types/RecorderConfig';
import type {
  VisionCameraAnvilPermissionStatus,
  CombinedPermissionStatus,
} from '../types/VisionCameraAnvilPermissionStatus';
import type { RecoveredRecording } from '../types/RecoveredRecording';
import type { PendingUpload } from '../types/PendingUpload';

/**
 * Root object of `react-native-nitro-vision-camera-anvil`. Exported from the package as
 * `VisionCameraAnvil`.
 *
 * Layout on disk: one folder per recording under `outputDirectory`. Each folder holds
 * `manifest.m3u8`, numbered media segments and, on iOS, initialization segments.
 *
 * The manifest is a real HLS media playlist. iOS writes fragmented MP4 segments with
 * `#EXT-X-MAP`, Android writes MPEG-TS segments. Upload the folder as it is and any
 * HLS player can play it.
 */
export interface VisionCameraAnvilFactory extends HybridObject<{
  ios: 'swift';
  android: 'kotlin';
}> {
  /**
   * An absolute path to a folder that survives app restarts and that the system does not
   * clean: `Documents/anvil-recordings` on iOS, `files/anvil-recordings` in the app's
   * private storage on Android. Use it as `outputDirectory` when you have no folder of
   * your own. The folder is created when the first recording starts.
   */
  readonly defaultOutputDirectory: string;

  /**
   * Creates the camera output Anvil records from. Pass it to Vision Camera:
   * `<Camera outputs={[output]} />`. Use it instead of `useVideoOutput(...)`, not next
   * to it.
   *
   * The output owns the encoder pipeline. Create it once (for example with `useMemo`)
   * and reuse it for every recording on that camera.
   *
   * It is typed as Vision Camera's `CameraOutput` because Nitro cannot yet extend a
   * hybrid object from another library. Only objects returned by this method are
   * accepted by `createRecorder`.
   */
  createOutput(options: AnvilOutputOptions): CameraOutput;

  /**
   * Checks the config and returns a recorder in the `idle` state. Call `start()` on it.
   *
   * `output` must come from {@linkcode createOutput}. It has to be attached to a
   * running camera before `start()` is called. One output records one recording at a
   * time.
   *
   * Rejects when the config is invalid, when `output` is not an Anvil output, when the
   * folder is in use by another recorder in this process, or when `resume` does not
   * match what is on disk (see `RecorderConfig.resume`).
   */
  createRecorder(
    output: CameraOutput,
    config: RecorderConfig
  ): Promise<VisionCameraAnvilRecorder>;

  /**
   * Current camera permission, without prompting.
   */
  getCameraPermissionStatus(): VisionCameraAnvilPermissionStatus;
  /**
   * Current microphone permission, without prompting.
   */
  getMicrophonePermissionStatus(): VisionCameraAnvilPermissionStatus;
  /**
   * Shows the system prompt for camera permission when it can still be shown, and
   * resolves with the resulting status.
   */
  requestCameraPermission(): Promise<VisionCameraAnvilPermissionStatus>;
  /**
   * Shows the system prompt for microphone permission when it can still be shown, and
   * resolves with the resulting status.
   */
  requestMicrophonePermission(): Promise<VisionCameraAnvilPermissionStatus>;
  /**
   * Camera and microphone status in one call.
   */
  getPermissionStatus(): CombinedPermissionStatus;

  /**
   * Lists every recording folder under `outputDirectory` whose manifest is not sealed.
   * Each one is a recording that a previous run of the app did not `stop()`.
   *
   * For each folder, before returning:
   * 1. Entries whose segment file (or initialization segment) is missing are dropped.
   * 2. Finished segment files the manifest does not list are added in number order.
   * 3. Android only: the segment that was being written is kept, with its length taken
   *    from the file's timestamps. iOS has no such file, because the encoder holds a
   *    segment in memory until it is complete.
   * 4. Leftover temporary files are deleted.
   * 5. If anything changed, the manifest is rewritten atomically.
   *
   * Sealed folders and folders that belong to a live recorder in this process are
   * skipped. Resolves with an empty array when `outputDirectory` does not exist.
   */
  discoverOrphanedRecordings(
    outputDirectory: string
  ): Promise<RecoveredRecording[]>;

  /**
   * Joins every segment in the recording's manifest into one MP4 file at `outputPath`,
   * without re-encoding. `outputPath` must end in `.mp4`. An existing file is replaced.
   *
   * Pauses and interruptions are closed up, so the file plays without frozen stretches.
   *
   * Resolves with the absolute path of the file.
   */
  concatenate(
    outputDirectory: string,
    recordingId: string,
    outputPath: string
  ): Promise<string>;

  /**
   * Deletes the whole recording folder. Resolves with `false` when the folder does not
   * exist. Rejects when the folder belongs to a live recorder in this process.
   */
  deleteRecording(
    outputDirectory: string,
    recordingId: string
  ): Promise<boolean>;

  /**
   * Lists every file under `outputDirectory` that still needs to be uploaded: each
   * initialization segment and media segment in a manifest without a `.uploaded`
   * sentinel, and each manifest without one. Files are listed in the order a player
   * needs them. Call it on launch and after the device was offline.
   */
  retryPendingUploads(outputDirectory: string): Promise<PendingUpload[]>;

  /**
   * Writes the `${filename}.uploaded` sentinel in the recording folder. Safe to call
   * more than once. Rejects when the file it refers to does not exist.
   */
  markSegmentUploaded(
    outputDirectory: string,
    recordingId: string,
    filename: string
  ): Promise<void>;
}
