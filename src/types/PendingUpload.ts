/**
 * What kind of file a `PendingUpload` refers to.
 *
 * - `initialization`: an initialization segment (iOS only). Players need it before any media
 *   segment that follows it in the manifest.
 */
export type PendingUploadKind = 'segment' | 'initialization' | 'manifest';

/**
 * One file that has no `.uploaded` sentinel next to it yet.
 *
 * After your upload succeeds, call `markSegmentUploaded(outputDirectory, recordingId,
 * filename)` for it. That works for initialization segments and the manifest too. The
 * manifest's sentinel is removed again whenever the manifest is rewritten, so a
 * manifest that changed after its upload is listed again.
 */
export interface PendingUpload {
  recordingId: string;
  kind: PendingUploadKind;
  /**
   * Name relative to the recording folder: `00007-6006.m4s`, `init-00000.mp4` or
   * `manifest.m3u8`.
   */
  filename: string;
  /**
   * Absolute path of the file.
   */
  filePath: string;
  /**
   * File size in bytes when the list was made.
   */
  fileSize: number;
}
