import { NitroModules } from 'react-native-nitro-modules';
import type { NitroVisionCameraAnvil } from './NitroVisionCameraAnvil.nitro';

const NitroVisionCameraAnvilHybridObject =
  NitroModules.createHybridObject<NitroVisionCameraAnvil>('NitroVisionCameraAnvil');

export function multiply(a: number, b: number): number {
  return NitroVisionCameraAnvilHybridObject.multiply(a, b);
}
