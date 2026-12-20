/**
 * Lifecycle state of a recorder.
 *
 * - `idle`: created, `start()` not called yet
 * - `recording`: the encoder is running
 * - `paused`: paused by the app via `pause()`
 * - `interrupted`: capture was taken away by the system. What was recorded up to that
 *   point is already on disk as finished segments.
 * - `stopped`: `stop()` was called and the manifest is sealed. Terminal.
 */
export type RecorderState =
  | 'idle'
  | 'recording'
  | 'paused'
  | 'interrupted'
  | 'stopped';
