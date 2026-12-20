import { NitroModules } from 'react-native-nitro-modules';

import type { VisionCameraAnvilFactory } from './specs/VisionCameraAnvilFactory.nitro';

/**
 * Entry point of `react-native-nitro-vision-camera-anvil`.
 *
 * Sibling of `react-native-nitro-audio-anvil`'s `Anvil`, for video recorded by
 * `react-native-vision-camera`. It keeps the same on-disk layout (one folder per
 * recording, a `manifest.m3u8` journal, numbered segment files), the same orphan
 * recovery contract and the same upload sentinel pattern.
 */
export const VisionCameraAnvil =
  NitroModules.createHybridObject<VisionCameraAnvilFactory>(
    'VisionCameraAnvilFactory'
  );
