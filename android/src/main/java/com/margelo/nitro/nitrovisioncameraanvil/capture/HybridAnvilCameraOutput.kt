package com.margelo.nitro.visioncameraanvil.capture

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.MediaFormat
import android.util.Size
import android.view.Surface
import androidx.annotation.Keep
import androidx.camera.core.SurfaceRequest
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoOutput
import com.facebook.proguard.annotations.DoNotStrip
import com.margelo.nitro.NitroModules
import com.margelo.nitro.camera.CameraOrientation
import com.margelo.nitro.camera.HybridCameraOutputSpec
import com.margelo.nitro.camera.MediaType
import com.margelo.nitro.camera.MirrorMode
import com.margelo.nitro.camera.extensions.converters.toSize
import com.margelo.nitro.camera.extensions.surfaceRotation
import com.margelo.nitro.camera.public.NativeCameraOutput
import com.margelo.nitro.visioncameraanvil.AnvilOutputOptions
import com.margelo.nitro.visioncameraanvil.AnvilVideoCodec
import com.margelo.nitro.visioncameraanvil.RecorderErrorCode
import com.margelo.nitro.visioncameraanvil.VisionCameraAnvilException
import io.github.thibaultbee.streampack.core.elements.encoders.AudioCodecConfig
import io.github.thibaultbee.streampack.core.elements.encoders.VideoCodecConfig
import io.github.thibaultbee.streampack.core.elements.sources.audio.audiorecord.MicrophoneSourceFactory
import io.github.thibaultbee.streampack.core.pipelines.StreamerPipeline
import io.github.thibaultbee.streampack.core.pipelines.outputs.encoding.IConfigurableAudioVideoEncodingPipelineOutput
import io.github.thibaultbee.streampack.core.utils.InternalStreamPackApi
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The camera output Anvil records from.
 *
 * For Vision Camera it is an ordinary custom output: it contributes a CameraX
 * [VideoCapture] use case. Instead of CameraX's own recorder, that use case is given a
 * [VideoOutput] that hands CameraX the input surface of a StreamPack pipeline. StreamPack
 * then encodes and muxes, and Anvil's endpoint cuts the stream into segments.
 */
@Keep
@DoNotStrip
@OptIn(InternalStreamPackApi::class)
class HybridAnvilCameraOutput(options: AnvilOutputOptions) :
  HybridCameraOutputSpec(),
  NativeCameraOutput,
  AnvilCaptureProvider {
  // Vision Camera

  override val mediaType: MediaType = MediaType.VIDEO

  // "Front camera only" makes CameraX mirror front-camera frames itself. See
  // AnvilSourceInfoProvider for why Anvil relies on that.
  override val mirrorMode: MirrorMode = MirrorMode.AUTO

  override var outputOrientation: CameraOrientation = CameraOrientation.UP
    set(value) {
      field = value
      applyOrientation()
    }

  override val currentResolution: com.margelo.nitro.camera.Size?
    get() = lastResolution?.toSize()

  // Options

  val frameRate: Int = (options.frameRate ?: 30.0).roundToInt().coerceIn(1, 240)
  val isAudioEnabled: Boolean = options.enableAudio ?: true

  override val videoCodecConfig: VideoCodecConfig =
    VideoCodecConfig(
      mimeType =
        if (options.videoCodec == AnvilVideoCodec.HEVC) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC,
      startBitrate = (options.videoBitRate ?: 6_000_000.0).roundToInt(),
      resolution =
        Size((options.targetWidth ?: 1920.0).roundToInt(), (options.targetHeight ?: 1080.0).roundToInt()),
      fps = frameRate,
      // One key frame per second: segments are cut on key frames, so this is the
      // precision of a cut.
      gopDurationInS = 1f,
    )

  override val audioCodecConfig: AudioCodecConfig? =
    if (isAudioEnabled) {
      AudioCodecConfig(
        mimeType = MediaFormat.MIMETYPE_AUDIO_AAC,
        startBitrate = (options.audioBitRate ?: 128_000.0).roundToInt(),
        sampleRate = 44_100,
        channelConfig = AudioFormat.CHANNEL_IN_MONO,
      )
    } else {
      null
    }

  // State

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  /** Serializes everything that changes the pipeline's source. */
  private val sourceMutex = Mutex()
  private val segmentEndpointFactory = AnvilSegmentEndpointFactory()

  @Volatile private var videoCapture: VideoCapture<VideoOutput>? = null

  @Volatile private var lastResolution: Size? = null

  @Volatile private var appliedRotation: Int = Surface.ROTATION_0

  override val targetRotation: Int
    get() = appliedRotation

  @Volatile override var isAttachedToCamera: Boolean = false
    private set

  // Declared before `built`, whose coroutine writes it.
  @Volatile private var pipelineOrNull: StreamerPipeline? = null

  @Volatile private var audioPrepared = false

  private class Built(
    val pipeline: StreamerPipeline,
    val recordOutput: IConfigurableAudioVideoEncodingPipelineOutput,
  )

  /** Builds the pipeline once, right away, so it is ready before the camera asks for a surface. */
  private val built: Deferred<Built> =
    scope.async {
      val context =
        NitroModules.applicationContext
          ?: throw VisionCameraAnvilException(RecorderErrorCode.STATE, "React Native is not initialized yet")
      val pipeline = StreamerPipeline(context, withAudio = isAudioEnabled, withVideo = true)
      val recordOutput =
        pipeline.createEncodingOutput(
          endpointFactory = segmentEndpointFactory,
          targetRotation = appliedRotation,
        )
      // Setting the video configuration is what makes StreamPack create its input
      // surface as soon as a source is set. Audio is configured later, in
      // prepareAudio(), because it needs the microphone permission.
      recordOutput.setVideoCodecConfig(videoCodecConfig)
      pipelineOrNull = pipeline
      Built(pipeline, recordOutput)
    }

  /**
   * Opens the microphone source and configures the audio encoder. Called before the
   * first start instead of at construction, because the app may create the output
   * before the user has granted the microphone permission.
   */
  override suspend fun prepareAudio() {
    val audioConfig = audioCodecConfig ?: return
    val ready = built.await()
    sourceMutex.withLock {
      if (audioPrepared) return
      ready.pipeline.setAudioSource(MicrophoneSourceFactory())
      ready.recordOutput.setAudioCodecConfig(audioConfig)
      audioPrepared = true
    }
  }

  override suspend fun awaitPipeline(): StreamerPipeline = built.await().pipeline

  /** The encoding output Anvil's recorder starts and stops. */
  internal suspend fun awaitRecordOutput(): IConfigurableAudioVideoEncodingPipelineOutput = built.await().recordOutput

  private var recordingOwner: Any? = null

  /** One recorder at a time may use the record output. Returns false when another one does. */
  internal fun claimRecording(owner: Any): Boolean =
    synchronized(segmentEndpointFactory) {
      if (recordingOwner == null || recordingOwner === owner) {
        recordingOwner = owner
        true
      } else {
        false
      }
    }

  internal fun releaseRecording(owner: Any) {
    synchronized(segmentEndpointFactory) {
      if (recordingOwner === owner) recordingOwner = null
    }
  }

  internal val segmentEndpoint: AnvilSegmentEndpoint
    get() = segmentEndpointFactory.endpoint

  /** True while any output of the pipeline is encoding. */
  private val isEncoding: Boolean
    get() = pipelineOrNull?.isStreamingFlow?.value ?: false

  // Vision Camera asks for the use case whenever it (re)binds the camera.
  @SuppressLint("RestrictedApi")
  override fun createUseCase(mirrorMode: MirrorMode, config: NativeCameraOutput.Config): NativeCameraOutput.PreparedUseCase {
    val videoOutput = VideoOutput { request -> onSurfaceRequested(request) }
    val builder =
      VideoCapture
        .Builder(videoOutput)
        .setMirrorMode(androidx.camera.core.MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
        .setTargetRotation(appliedRotation)
    config.fpsRange?.let { builder.setTargetFrameRate(it) }
    val capture = builder.build()
    return NativeCameraOutput.PreparedUseCase(capture) { videoCapture = capture }
  }

  /**
   * CameraX wants a surface of `request.resolution` to write camera frames into.
   *
   * StreamPack creates its input surface when a source is set, sized by that source. So
   * each request gets a new source that reports the requested size, and the source
   * answers the request once StreamPack hands it the surface.
   */
  private fun onSurfaceRequested(request: SurfaceRequest) {
    lastResolution = request.resolution
    scope.launch {
      try {
        val pipeline = built.await().pipeline
        sourceMutex.withLock {
          pipeline.setVideoSource(
            AnvilSurfaceSourceFactory(
              request,
              targetRotationDegrees = { rotationToDegrees(appliedRotation) },
              onSurfaceProvided = { isAttachedToCamera = true },
            ),
          )
        }
      } catch (error: Throwable) {
        // Without an answer CameraX would keep the whole camera waiting.
        request.willNotProvideSurface()
      }
    }
  }

  /**
   * The encoded size is fixed while an encoder runs, so a new orientation is applied
   * only between recordings. [applyPendingOrientation] is called before each start.
   */
  private fun applyOrientation() {
    if (isEncoding) return
    val rotation = outputOrientation.surfaceRotation
    if (rotation == appliedRotation) return
    appliedRotation = rotation
    videoCapture?.targetRotation = rotation
    scope.launch {
      runCatching { built.await().pipeline.setTargetRotation(rotation) }
    }
  }

  internal suspend fun applyPendingOrientation() {
    val rotation = outputOrientation.surfaceRotation
    if (rotation == appliedRotation) return
    appliedRotation = rotation
    videoCapture?.targetRotation = rotation
    built.await().pipeline.setTargetRotation(rotation)
  }

  override fun dispose() {
    super.dispose()
    scope.launch {
      runCatching { built.await().pipeline.release() }
    }
  }

  private fun rotationToDegrees(rotation: Int): Int =
    when (rotation) {
      Surface.ROTATION_90 -> 90
      Surface.ROTATION_180 -> 180
      Surface.ROTATION_270 -> 270
      else -> 0
    }
}
