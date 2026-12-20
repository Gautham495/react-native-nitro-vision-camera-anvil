/**
 * Where a failure came from.
 *
 * - `camera`: no frames arrived, or the encoder could not start or failed
 * - `io`: reading or writing a file in the recording folder failed
 * - `storage`: reserved for disk-full conditions reported by the file system
 * - `permission`: camera or microphone permission could not be requested
 * - `state`: a method was called in a state that does not allow it, or with bad input
 */
export type RecorderErrorCode =
  | 'camera'
  | 'io'
  | 'storage'
  | 'permission'
  | 'state';

/**
 * Emitted by `addErrorListener` for failures that happen outside a method call.
 * Failures of a method call reject that method's promise instead.
 */
export interface RecorderError {
  code: RecorderErrorCode;
  message: string;
  /**
   * Position on the recording timeline in milliseconds.
   */
  timestampMs: number;
}
