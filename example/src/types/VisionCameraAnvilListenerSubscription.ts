/**
 * Handle returned by every `add…Listener` method. Call `remove()` to stop receiving
 * events. Calling it more than once is safe.
 */
export interface VisionCameraAnvilListenerSubscription {
  remove: () => void;
}
