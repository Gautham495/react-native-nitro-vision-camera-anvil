/**
 * - `began`: capture was taken away. The recorder is now `interrupted`.
 * - `ended`: the recorder is recording again, after an automatic or a manual resume.
 */
export type VisionCameraAnvilInterruptionPhase = 'began' | 'ended';

/**
 * Emitted by `addInterruptionListener`.
 *
 * Anvil only sees that frames stopped arriving, not the camera session, so it cannot
 * say why capture stopped. For the reason, listen to Vision Camera's
 * `CameraSession.addOnInterruptionStartedListener`.
 */
export interface VisionCameraAnvilInterruptionEvent {
  phase: VisionCameraAnvilInterruptionPhase;
  /**
   * On `began`: path of the last segment finished before the interruption, or `''`
   * when the encoder held nothing. On `ended`: `''`.
   */
  segmentPath: string;
  /**
   * Position on the recording timeline in milliseconds.
   */
  timestampMs: number;
  /**
   * What the platform reported, for logs. May be empty.
   */
  message: string;
}
