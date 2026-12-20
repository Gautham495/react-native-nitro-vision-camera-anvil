/**
 * What the recorder does after capture was taken away by the system (the app went to
 * the background, a call came in, the camera was claimed by another app).
 *
 * - `resume`: continue by itself as soon as the camera delivers frames again. If that
 *   does not work, the recorder stays `interrupted` and reports an error.
 * - `hold`: stay `interrupted` until the app calls `resume()` or `stop()`.
 *
 * Neither platform lets an app record camera video in the background, so with either
 * policy nothing is captured while the app is not in the foreground.
 */
export type InterruptionPolicy = 'resume' | 'hold';
