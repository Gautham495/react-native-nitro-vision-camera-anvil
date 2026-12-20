/**
 * Video codec of the recording.
 *
 * `h264` plays everywhere. `hevc` gives smaller files at the same quality but is not
 * accepted by every player or RTMP server.
 */
export type AnvilVideoCodec = 'h264' | 'hevc';

/**
 * Encoder settings of an Anvil camera output. They are fixed for the lifetime of the
 * output, because the encoder is configured once.
 */
export interface AnvilOutputOptions {
  /**
   * Width of the encoded video in pixels, for a landscape frame. With `targetHeight`
   * it is the resolution Anvil asks the camera for.
   *
   * iOS records at the resolution the camera delivers, which is the closest format to
   * this target. Android scales the camera frames to exactly this size.
   *
   * @default 1920
   */
  targetWidth?: number;
  /**
   * Height of the encoded video in pixels, for a landscape frame.
   *
   * @default 1080
   */
  targetHeight?: number;
  /**
   * Frames per second the encoder is configured for.
   *
   * @default 30
   */
  frameRate?: number;
  /**
   * Video bit rate in bits per second.
   *
   * @default 6000000
   */
  videoBitRate?: number;
  /**
   * @default 'h264'
   */
  videoCodec?: AnvilVideoCodec;
  /**
   * Record the microphone. Anvil captures it itself, because Vision Camera does not
   * hand audio to custom outputs. The app needs microphone permission.
   *
   * @default true
   */
  enableAudio?: boolean;
  /**
   * AAC bit rate in bits per second.
   *
   * @default 128000
   */
  audioBitRate?: number;
}
