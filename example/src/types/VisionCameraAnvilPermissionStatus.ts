/**
 * Permission state for one resource (camera or microphone).
 *
 * Android cannot tell "never asked" from "denied with don't ask again". Both are
 * reported as `undetermined` there.
 */
export type VisionCameraAnvilPermissionStatus =
  | 'granted'
  | 'denied'
  | 'undetermined';

export interface CombinedPermissionStatus {
  camera: VisionCameraAnvilPermissionStatus;
  microphone: VisionCameraAnvilPermissionStatus;
}
