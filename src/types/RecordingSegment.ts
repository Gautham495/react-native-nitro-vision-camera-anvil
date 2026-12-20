/**
 * One finished media segment on disk.
 *
 * On iOS a segment is a fragmented MP4 media segment (`.m4s`). It does not play by
 * itself: a player needs the initialization segment named in `initFilename` first.
 * On Android a segment is an MPEG-TS file (`.ts`) and plays by itself.
 */
export interface RecordingSegment {
  /**
   * The number at the start of the segment's file name. It grows over the lifetime of
   * the recording and continues across resumes.
   */
  index: number;
  /**
   * File name relative to the recording folder, e.g. `00003-6006.m4s`: the index, then
   * the length in milliseconds. This is the exact string in the manifest.
   */
  filename: string;
  /**
   * Absolute path of the segment file.
   */
  filePath: string;
  /**
   * File name of the initialization segment this segment needs, e.g. `init-00000.mp4`,
   * relative to the recording folder. `''` on Android. Upload it once, before the
   * first segment that names it.
   */
  initFilename: string;
  /**
   * Width of the encoded video in pixels. `0` when not known.
   */
  width: number;
  /**
   * Height of the encoded video in pixels. `0` when not known.
   */
  height: number;
  /**
   * Frame rate the encoder was configured for. `0` when not known.
   */
  fps: number;
  /**
   * `true` when the recording has an audio track.
   */
  hasAudio: boolean;
  durationMs: number;
  fileSize: number;
  /**
   * Where this segment starts on the recording timeline, in milliseconds: the sum of
   * the segment lengths before it.
   */
  mediaStartMs: number;
  /**
   * Wall-clock time the segment was finished, in Unix epoch milliseconds. `0` for
   * segments found on disk by recovery, where the time is not known.
   */
  endedAt: number;
  /**
   * `true` when capture stopped after this segment (pause, interruption, or the end of
   * a previous run of the app), so the next segment does not continue it seamlessly.
   * The manifest has a `#EXT-X-DISCONTINUITY` after it.
   */
  wasInterrupted: boolean;
  /**
   * Lowercase hex SHA-256 of the file.
   */
  sha256: string;
}
