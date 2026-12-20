import { VisionCameraAnvil } from 'react-native-nitro-vision-camera-anvil';

/**
 * Where recordings live. `defaultOutputDirectory` is a folder that survives app
 * restarts and is not cleaned by the system. Any absolute path of your own works too.
 */
export const Paths = {
  recordings: VisionCameraAnvil.defaultOutputDirectory,
};
