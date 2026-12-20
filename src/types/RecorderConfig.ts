import type { InterruptionPolicy } from './InterruptionPolicy';

/**
 * Configuration for one recording.
 *
 * Picture and sound settings belong to the Anvil output (see `AnvilOutputOptions`).
 * This config says where the recording goes and how it is cut into segments.
 *
 * The recorder writes to `${outputDirectory}/${recordingId}/`. The folder is the
 * recording: all state Anvil keeps about it lives inside that folder.
 */
export interface RecorderConfig {
  /**
   * Absolute directory path (or `file://` URL) that holds every recording folder.
   * It is created if it does not exist. The recording folder itself is created on
   * `start()`, so a rejected `createRecorder` leaves nothing behind.
   */
  outputDirectory: string;
  /**
   * The recording's id, chosen by the caller. It becomes the folder name under
   * `outputDirectory`. It must be a single path component: not empty, not `.` or `..`,
   * and without `/` or `\`.
   */
  recordingId: string;
  /**
   * Continue an existing, unsealed recording folder.
   *
   * When `true`, Anvil repairs the folder the same way `discoverOrphanedRecordings`
   * does, keeps the segments already listed in its manifest, and numbers new segments
   * after the highest existing one. A `#EXT-X-DISCONTINUITY` is written before the
   * first new segment.
   *
   * `createRecorder` rejects when this is `false` (or absent) and the folder already
   * has a manifest, and when it is `true` but the manifest is sealed or missing.
   *
   * @default false
   */
  resume?: boolean;
  /**
   * Target length of one segment in milliseconds: a multiple of 1000 between 1000 and
   * 60000. HLS segment targets are whole seconds.
   *
   * Segments are cut on video key frames, so the real length can differ slightly and
   * the manifest records the measured length.
   *
   * On iOS this is also the most a crash can lose, because the encoder hands over a
   * segment only when it is complete. On Android the open segment is written to disk
   * continuously and recovery keeps what was written.
   */
  segmentDurationMs: number;
  /**
   * What the recorder does after capture was taken away by the system.
   */
  onInterruption: InterruptionPolicy;
  /**
   * Emit a storage warning when free space on the volume of `outputDirectory` drops
   * below this many bytes. Checked whenever a segment is finished. `0` disables it.
   */
  storageWarningBytes: number;
}
