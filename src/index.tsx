export { VisionCameraAnvil } from './VisionCameraAnvil';

export type { VisionCameraAnvilFactory } from './specs/VisionCameraAnvilFactory.nitro';
export type { VisionCameraAnvilRecorder } from './specs/VisionCameraAnvilRecorder.nitro';

export type { RecorderConfig } from './types/RecorderConfig';
export type {
  AnvilOutputOptions,
  AnvilVideoCodec,
} from './types/AnvilOutputOptions';
export type { InterruptionPolicy } from './types/InterruptionPolicy';
export type { RecorderState } from './types/RecorderState';
export type { RecordingSegment } from './types/RecordingSegment';
export type { RecoveredRecording } from './types/RecoveredRecording';
export type { PendingUpload, PendingUploadKind } from './types/PendingUpload';

export type {
  VisionCameraAnvilPermissionStatus,
  CombinedPermissionStatus,
} from './types/VisionCameraAnvilPermissionStatus';

export type { VisionCameraAnvilListenerSubscription } from './types/VisionCameraAnvilListenerSubscription';

export type {
  VisionCameraAnvilInterruptionPhase,
  VisionCameraAnvilInterruptionEvent,
} from './types/VisionCameraAnvilInterruptionEvent';

export type { StorageWarningEvent } from './types/StorageWarningEvent';

export type { RecorderError, RecorderErrorCode } from './types/RecorderError';
