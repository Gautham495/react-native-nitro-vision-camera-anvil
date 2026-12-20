package com.margelo.nitro.visioncameraanvil.capture

import android.content.Context
import android.util.Size
import android.view.Surface
import androidx.camera.core.SurfaceRequest
import io.github.thibaultbee.streampack.core.elements.processing.video.source.ISourceInfoProvider
import io.github.thibaultbee.streampack.core.elements.sources.video.ISurfaceSourceInternal
import io.github.thibaultbee.streampack.core.elements.sources.video.IVideoSource
import io.github.thibaultbee.streampack.core.elements.sources.video.IVideoSourceInternal
import io.github.thibaultbee.streampack.core.elements.sources.video.VideoSourceConfig
import io.github.thibaultbee.streampack.core.elements.utils.time.Timebase
import io.github.thibaultbee.streampack.core.pipelines.IVideoDispatcherProvider
import io.github.thibaultbee.streampack.core.utils.InternalStreamPackApi
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tells StreamPack how the frames on the surface are oriented.
 *
 * StreamPack's renderer is a port of CameraX's own: it predicts the transform the camera
 * wrote into the `SurfaceTexture` from the sensor orientation ([rotationDegrees]) and the
 * lens facing ([isMirror]), and it rotates by [getRelativeRotationDegrees].
 *
 * CameraX reports whether the surface carries the camera's transform at all:
 * - It does when the surface is fed by the camera directly. Anvil sets the mirror mode to
 *   "front camera only", which makes CameraX insert its own processing step for front
 *   cameras, so a direct feed means a back camera: no mirroring, and the sensor
 *   orientation is the reported rotation plus the target rotation.
 * - It does not when CameraX processed the frames first (front camera, or a device
 *   quirk). Then there is nothing to undo, and the reported rotation is all that is left.
 */
internal class AnvilSourceInfoProvider(
  private val surfaceSize: Size,
  private val hasCameraTransform: Boolean,
  private val relativeRotationDegrees: Int,
  targetRotationDegrees: Int,
) : ISourceInfoProvider {
  override val rotationDegrees: Int =
    if (hasCameraTransform) (relativeRotationDegrees + targetRotationDegrees) % 360 else 0

  override val isMirror: Boolean = false

  // CameraX already computed this for the rotation Anvil set on the use case, which is
  // the same rotation Anvil gives StreamPack.
  override fun getRelativeRotationDegrees(targetRotation: Int, requiredMirroring: Boolean): Int =
    relativeRotationDegrees

  // The camera writes buffers of exactly the size CameraX negotiated.
  override fun getSurfaceSize(targetResolution: Size): Size = surfaceSize
}

/**
 * A StreamPack video source that is fed by CameraX.
 *
 * StreamPack hands the source the surface it renders from ([setOutput]). The source
 * answers the CameraX [SurfaceRequest] with that surface, and from then on the camera
 * writes straight into StreamPack's pipeline.
 *
 * One source serves one request. A new request (camera switch, rebind) gets a new source,
 * because StreamPack sizes the surface once per source.
 */
@OptIn(InternalStreamPackApi::class)
internal class AnvilSurfaceSource(
  private val request: SurfaceRequest,
  private val targetRotationDegrees: () -> Int,
  private val onSurfaceProvided: () -> Unit,
) : IVideoSourceInternal, ISurfaceSourceInternal {
  // CameraX stamps frames on the uptime clock, or on the realtime clock for some
  // sensors. StreamPack detects the latter from the first frame when the two differ.
  override val timebase = Timebase.UPTIME

  private val infoProvider =
    MutableStateFlow<ISourceInfoProvider>(
      AnvilSourceInfoProvider(request.resolution, hasCameraTransform = false, 0, 0),
    )
  override val infoProviderFlow: StateFlow<ISourceInfoProvider> = infoProvider.asStateFlow()

  private val streaming = MutableStateFlow(false)
  override val isStreamingFlow: StateFlow<Boolean> = streaming.asStateFlow()

  @Volatile private var output: Surface? = null

  init {
    request.setTransformationInfoListener(DIRECT) { info ->
      infoProvider.value =
        AnvilSourceInfoProvider(
          request.resolution,
          info.hasCameraTransform(),
          info.rotationDegrees,
          targetRotationDegrees(),
        )
    }
  }

  override suspend fun configure(config: VideoSourceConfig) = Unit

  override suspend fun getOutput(): Surface? = output

  override suspend fun setOutput(surface: Surface) {
    output = surface
    // CameraX accepts a surface for a request once. The listener fires when CameraX no
    // longer uses the surface; StreamPack owns it, so there is nothing to release here.
    request.provideSurface(surface, DIRECT) { }
    onSurfaceProvided()
  }

  override suspend fun resetOutput() {
    output = null
  }

  // CameraX drives the camera. Starting and stopping only tells StreamPack that frames
  // are (or are no longer) expected.
  override suspend fun startStream() {
    streaming.value = true
  }

  override suspend fun stopStream() {
    streaming.value = false
  }

  override suspend fun release() {
    request.clearTransformationInfoListener()
    // If StreamPack never asked for a surface, do not leave CameraX waiting for one.
    if (output == null) request.willNotProvideSurface()
  }

  private companion object {
    val DIRECT = Executor { it.run() }
  }
}

@OptIn(InternalStreamPackApi::class)
internal class AnvilSurfaceSourceFactory(
  private val request: SurfaceRequest,
  private val targetRotationDegrees: () -> Int,
  private val onSurfaceProvided: () -> Unit,
) : IVideoSource.Factory {
  @Volatile private var created: AnvilSurfaceSource? = null

  override suspend fun create(context: Context, dispatcherProvider: IVideoDispatcherProvider): IVideoSourceInternal {
    return AnvilSurfaceSource(request, targetRotationDegrees, onSurfaceProvided).also { created = it }
  }

  // Every request needs its own source, so only the source this factory made is "equal".
  override fun isSourceEquals(source: IVideoSourceInternal?): Boolean = source != null && source === created
}
