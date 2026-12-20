import { Paths } from './paths';
import type { CameraOutput } from 'react-native-vision-camera';
import {
  VisionCameraAnvil,
  type RecorderConfig,
  type VisionCameraAnvilRecorder,
} from 'react-native-nitro-vision-camera-anvil';

/**
 * Builds the recorder config in one place, so the screen that records and the code
 * that recovers after a crash agree on the directory and the settings.
 */
export const recorderService = {
  outputDir(): string {
    return Paths.recordings;
  },

  /** The camera output to pass to `<Camera outputs>`. Create it once. */
  createOutput(): CameraOutput {
    return VisionCameraAnvil.createOutput({
      targetWidth: 1920,
      targetHeight: 1080,
      frameRate: 30,
      videoBitRate: 6_000_000,
      enableAudio: true,
    });
  },

  baseConfig(recordingId: string): RecorderConfig {
    return {
      outputDirectory: Paths.recordings,
      recordingId,
      segmentDurationMs: 6000,
      onInterruption: 'resume',
      storageWarningBytes: 500 * 1024 * 1024,
    };
  },

  createRecorder(output: CameraOutput): Promise<VisionCameraAnvilRecorder> {
    return VisionCameraAnvil.createRecorder(
      output,
      this.baseConfig(`rec-${Date.now()}`)
    );
  },

  /** Continues a recording that `discoverOrphanedRecordings` returned. */
  resumeRecorder(
    output: CameraOutput,
    recordingId: string
  ): Promise<VisionCameraAnvilRecorder> {
    return VisionCameraAnvil.createRecorder(output, {
      ...this.baseConfig(recordingId),
      resume: true,
    });
  },
};
