package com.margelo.nitro.visioncameraanvil.capture

import io.github.thibaultbee.streampack.core.elements.encoders.AudioCodecConfig
import io.github.thibaultbee.streampack.core.elements.encoders.VideoCodecConfig
import io.github.thibaultbee.streampack.core.pipelines.StreamerPipeline
import io.github.thibaultbee.streampack.core.utils.InternalStreamPackApi

/**
 * What an Anvil camera output offers to other native libraries. Cast the `CameraOutput`
 * you get from JS to this interface.
 *
 * The output owns one StreamPack [StreamerPipeline]: the camera frames (from Vision
 * Camera, through CameraX) and the microphone go in, and every consumer adds its own
 * encoding output with `pipeline.createEncodingOutput(...)`. Anvil's recorder is one such
 * output; `react-native-nitro-media-live-stream` adds another for RTMP or SRT.
 */
@OptIn(InternalStreamPackApi::class)
interface AnvilCaptureProvider {
  /** Suspends until the pipeline is built. Throws when building it failed. */
  suspend fun awaitPipeline(): StreamerPipeline

  /**
   * Opens the microphone source. Call it before starting an output that has audio. It
   * does nothing when the Anvil output was created without audio, and it throws when the
   * microphone permission is missing.
   */
  suspend fun prepareAudio()

  /**
   * The video settings Anvil's recorder encodes with. A second output on the same
   * pipeline must use the same resolution and frame rate, because StreamPack cannot
   * change the source configuration while another output is streaming. The bit rate can
   * differ.
   */
  val videoCodecConfig: VideoCodecConfig

  /** The audio settings Anvil's recorder encodes with, or null when audio is disabled. */
  val audioCodecConfig: AudioCodecConfig?

  /**
   * The rotation (`Surface.ROTATION_*`) the output currently encodes for. Pass it to
   * `createEncodingOutput(targetRotation = ...)` so every output agrees.
   */
  val targetRotation: Int

  /** True once CameraX has been given a surface, that is, the output is on a camera. */
  val isAttachedToCamera: Boolean
}
