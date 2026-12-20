package com.margelo.nitro.visioncameraanvil

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.Keep
import com.facebook.proguard.annotations.DoNotStrip
import com.facebook.react.bridge.LifecycleEventListener
import com.facebook.react.common.LifecycleState
import com.margelo.nitro.NitroModules
import com.margelo.nitro.core.Promise
import com.margelo.nitro.visioncameraanvil.capture.AnvilSegmentEndpoint
import com.margelo.nitro.visioncameraanvil.capture.HybridAnvilCameraOutput
import io.github.thibaultbee.streampack.core.configuration.mediadescriptor.UriMediaDescriptor
import io.github.thibaultbee.streampack.core.utils.InternalStreamPackApi
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One recording: a sequence of "runs". A run is one uninterrupted stretch in which the
 * output's StreamPack encoder is streaming into Anvil's segment endpoint. Pause and
 * interruption end a run; resume starts the next one.
 *
 * Threading:
 * - [stateMutex] serializes everything that starts or stops a run.
 * - [ioExecutor] owns the manifest and the segment list, does the file work that follows
 *   a finished segment, and emits every event. Being a single thread, it keeps files and
 *   events in order.
 * - The values the JS getters read are `@Volatile`.
 */
@Keep
@DoNotStrip
@OptIn(InternalStreamPackApi::class)
class HybridVisionCameraAnvilRecorder internal constructor(
  private val output: HybridAnvilCameraOutput,
  private val config: RecorderConfig,
  private val folder: File,
  // Owned by ioExecutor from here on.
  private var manifest: AnvilManifest,
  private var manifestOnDisk: Boolean,
  seededSegments: List<RecordingSegment>,
  // Guarded by stateMutex.
  private var nextIndex: Int,
  // Owned by ioExecutor.
  private var mediaMs: Double,
) : HybridVisionCameraAnvilRecorderSpec(),
  AnvilSegmentEndpoint.Listener {
  private val manifestFile = File(folder, AnvilPaths.MANIFEST_NAME)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val stateMutex = Mutex()
  private val endpoint: AnvilSegmentEndpoint
    get() = output.segmentEndpoint

  // Guarded by stateMutex.
  private var running = false
  private var stopRequested = false
  private var interruptionOpen = false
  private var retryJob: Job? = null
  private var watchdogJob: Job? = null

  @Volatile private var firstFrame: CompletableDeferred<Unit>? = null

  // Owned by ioExecutor.
  private val segments = ArrayList<RecordingSegment>(seededSegments)
  private var lastSegmentOfRun: RecordingSegment? = null
  private val pendingRotations = ArrayList<Promise<RecordingSegment>>()

  // Read by JS getters.
  @Volatile private var currentState = RecorderState.IDLE

  @Volatile private var finishedMs = mediaMs

  /** `SystemClock.elapsedRealtime()` since which the open segment is growing, or -1. */
  @Volatile private var openSince = -1L

  private val interruptionListeners = AnvilListeners<VisionCameraAnvilInterruptionEvent>()
  private val storageListeners = AnvilListeners<StorageWarningEvent>()
  private val segmentListeners = AnvilListeners<RecordingSegment>()
  private val manifestListeners = AnvilListeners<String>()
  private val errorListeners = AnvilListeners<RecorderError>()

  /** Holds the recorder weakly so a recorder that JS dropped is not kept alive. */
  private class ForegroundListener(recorder: HybridVisionCameraAnvilRecorder) : LifecycleEventListener {
    private val reference = WeakReference(recorder)

    override fun onHostResume() {
      reference.get()?.appCameToForeground()
    }

    override fun onHostPause() = Unit

    override fun onHostDestroy() = Unit
  }

  private val foregroundListener = ForegroundListener(this)

  init {
    NitroModules.applicationContext?.addLifecycleEventListener(foregroundListener)
    // Encoder or endpoint failures that happen while recording end the run.
    scope.launch {
      runCatching {
        output.awaitRecordOutput().throwableFlow.drop(1).filterNotNull().collect { error ->
          interrupt(error.message ?: error.toString())
        }
      }
    }
  }

  // Properties

  override val recordingId: String
    get() = config.recordingId

  override val folderPath: String
    get() = folder.absolutePath

  override val manifestPath: String
    get() = manifestFile.absolutePath

  override val state: RecorderState
    get() = currentState

  override val totalDurationMs: Double
    get() {
      val since = openSince
      val open = if (since >= 0) max(0L, SystemClock.elapsedRealtime() - since).toDouble() else 0.0
      return finishedMs + open
    }

  // JS methods

  override fun start(): Promise<Unit> =
    Promise.async(scope) {
      stateMutex.withLock {
        if (currentState != RecorderState.IDLE || stopRequested) {
          throw stateError("start() is only valid in the idle state")
        }
        awaitIo {
          if (!folder.isDirectory && !folder.mkdirs()) {
            throw VisionCameraAnvilException(RecorderErrorCode.IO, "could not create ${folder.absolutePath}")
          }
          if (!manifestOnDisk) {
            manifest.write(manifestFile)
            manifestOnDisk = true
            manifestListeners.emit(manifestFile.absolutePath)
          }
        }
        try {
          startRun()
          currentState = RecorderState.RECORDING
        } catch (error: Throwable) {
          // Do not leave an empty recording folder behind after a failed first start.
          awaitIo {
            if (manifest.entries.isEmpty() && segments.isEmpty()) {
              folder.deleteRecursively()
              manifestOnDisk = false
            }
          }
          throw error
        }
        Unit
      }
    }

  override fun pause(): Promise<Unit> =
    Promise.async(scope) {
      stateMutex.withLock {
        if (stopRequested) throw stateError("the recorder is stopped")
        when (currentState) {
          RecorderState.RECORDING, RecorderState.INTERRUPTED -> {
            retryJob?.cancel()
            interruptionOpen = false
            currentState = RecorderState.PAUSED
            stopRun()
            awaitIo { markDiscontinuity() }
          }
          RecorderState.PAUSED -> Unit
          else -> throw stateError("pause() is not valid in this state")
        }
        Unit
      }
    }

  override fun resume(): Promise<Unit> =
    Promise.async(scope) {
      stateMutex.withLock {
        val previous = currentState
        if (stopRequested || (previous != RecorderState.PAUSED && previous != RecorderState.INTERRUPTED)) {
          throw stateError("resume() is only valid when paused or interrupted")
        }
        retryJob?.cancel()
        try {
          startRun()
          currentState = RecorderState.RECORDING
          announceInterruptionEnded()
        } catch (error: Throwable) {
          if (previous == RecorderState.INTERRUPTED && config.onInterruption == InterruptionPolicy.RESUME) {
            scheduleRetry()
          }
          throw error
        }
        Unit
      }
    }

  override fun stop(): Promise<Array<RecordingSegment>> =
    Promise.async(scope) {
      stateMutex.withLock {
        if (currentState != RecorderState.STOPPED) {
          stopRequested = true
          retryJob?.cancel()
          interruptionOpen = false
          currentState = RecorderState.STOPPED
          stopRun()
          awaitIo {
            if (manifestOnDisk) {
              manifest.sealed = true
              manifest.trailingDiscontinuity = false
              try {
                manifest.write(manifestFile)
                manifestListeners.emit(manifestFile.absolutePath)
              } catch (error: Throwable) {
                emitError(RecorderErrorCode.IO, "could not seal the manifest: ${error.message}")
              }
            }
            pendingRotations.forEach { it.reject(stateError("the recorder was stopped")) }
            pendingRotations.clear()
          }
          AnvilActiveRecordings.release(folder)
          NitroModules.applicationContext?.removeLifecycleEventListener(foregroundListener)
        }
        awaitIo { segments.toTypedArray() }
      }
    }

  override fun rotateSegment(): Promise<RecordingSegment> {
    val promise = Promise<RecordingSegment>()
    if (currentState != RecorderState.RECORDING || endpoint.lastVideoFrameAt < 0) {
      promise.reject(stateError("rotateSegment() needs a running recording"))
      return promise
    }
    ioExecutor.execute { pendingRotations.add(promise) }
    endpoint.requestCut()
    return promise
  }

  override fun markSegmentUploaded(filename: String): Promise<Unit> =
    Promise.async(scope) { awaitIo { AnvilUploadSentinels.mark(folder, filename) } }

  override fun addInterruptionListener(
    listener: (event: VisionCameraAnvilInterruptionEvent) -> Unit,
  ): VisionCameraAnvilListenerSubscription = interruptionListeners.add(listener)

  override fun addStorageWarningListener(
    listener: (event: StorageWarningEvent) -> Unit,
  ): VisionCameraAnvilListenerSubscription = storageListeners.add(listener)

  override fun addSegmentCompletedListener(
    listener: (segment: RecordingSegment) -> Unit,
  ): VisionCameraAnvilListenerSubscription = segmentListeners.add(listener)

  override fun addManifestUpdatedListener(
    listener: (manifestPath: String) -> Unit,
  ): VisionCameraAnvilListenerSubscription = manifestListeners.add(listener)

  override fun addErrorListener(listener: (error: RecorderError) -> Unit): VisionCameraAnvilListenerSubscription =
    errorListeners.add(listener)

  // Runs (call with stateMutex held)

  /**
   * Starts the encoder into the segment endpoint and waits for the first video key frame.
   * Throws when the output is not on a camera, when another recorder uses the output,
   * when the encoder cannot start, or when no frame arrives in time.
   */
  private suspend fun startRun() {
    if (!output.isAttachedToCamera) {
      throw VisionCameraAnvilException(RecorderErrorCode.CAMERA, "the output is not attached to an active Camera")
    }
    if (!output.claimRecording(this)) {
      throw stateError("another recorder is using this output")
    }
    try {
      output.applyPendingOrientation()
      output.prepareAudio()
      val recordOutput = output.awaitRecordOutput()
      val first = CompletableDeferred<Unit>()
      firstFrame = first
      lastSegmentOfRunReset()
      endpoint.prepare(folder, nextIndex, config.segmentDurationMs.toLong(), output.frameRate, this)
      // The endpoint ignores the descriptor's path; StreamPack only uses it to pick
      // "a file in MPEG-TS format".
      recordOutput.startStream(UriMediaDescriptor(Uri.fromFile(File(folder, "stream.ts"))))
      running = true
      val arrived = withTimeoutOrNull(FIRST_FRAME_TIMEOUT_MS) { first.await() }
      if (arrived == null) {
        stopRun()
        throw VisionCameraAnvilException(
          RecorderErrorCode.CAMERA,
          "no camera frame arrived; is the output attached to an active Camera?",
        )
      }
      openSince = SystemClock.elapsedRealtime()
      startWatchdog()
    } catch (error: Throwable) {
      if (!running) output.releaseRecording(this)
      throw if (error is VisionCameraAnvilException) {
        error
      } else {
        VisionCameraAnvilException(RecorderErrorCode.CAMERA, "could not start recording: ${error.message ?: error}", error)
      }
    }
  }

  /**
   * Stops the encoder. The endpoint closes the open segment, and this returns after that
   * last segment was journaled.
   */
  private suspend fun stopRun() {
    watchdogJob?.cancel()
    watchdogJob = null
    openSince = -1L
    firstFrame = null
    if (!running) return
    running = false
    try {
      val recordOutput = output.awaitRecordOutput()
      try {
        recordOutput.stopStream()
      } finally {
        runCatching { recordOutput.close() }
      }
    } catch (error: Throwable) {
      reportError(RecorderErrorCode.CAMERA, "could not stop the encoder cleanly: ${error.message}")
    }
    nextIndex = endpoint.peekNextIndex()
    output.releaseRecording(this)
    // Let the last segment's file work finish.
    awaitIo { }
  }

  private fun lastSegmentOfRunReset() {
    ioExecutor.execute { lastSegmentOfRun = null }
  }

  /** Capture stopped without the app asking for it. */
  private fun interrupt(message: String) {
    scope.launch {
      stateMutex.withLock {
        if (currentState != RecorderState.RECORDING || !running || stopRequested) return@withLock
        currentState = RecorderState.INTERRUPTED
        interruptionOpen = true
        stopRun()
        awaitIo {
          markDiscontinuity()
          interruptionListeners.emit(
            VisionCameraAnvilInterruptionEvent(
              VisionCameraAnvilInterruptionPhase.BEGAN,
              lastSegmentOfRun?.filePath ?: "",
              mediaMs,
              message,
            ),
          )
        }
        if (config.onInterruption == InterruptionPolicy.RESUME) scheduleRetry()
      }
    }
  }

  private fun announceInterruptionEnded() {
    if (!interruptionOpen) return
    interruptionOpen = false
    ioExecutor.execute {
      interruptionListeners.emit(
        VisionCameraAnvilInterruptionEvent(VisionCameraAnvilInterruptionPhase.ENDED, "", mediaMs, ""),
      )
    }
  }

  private fun isAppInForeground(): Boolean =
    NitroModules.applicationContext?.lifecycleState == LifecycleState.RESUMED

  /**
   * Tries to continue after growing pauses, but only while the app is in the foreground.
   * Vision Camera binds the camera to the Activity lifecycle, so there are no frames in
   * the background. Returning to the foreground starts the attempts again.
   */
  private fun scheduleRetry() {
    retryJob?.cancel()
    retryJob =
      scope.launch {
        for (pause in RETRY_DELAYS_MS) {
          delay(pause)
          if (!isAppInForeground()) return@launch
          val finished =
            stateMutex.withLock {
              if (currentState != RecorderState.INTERRUPTED || stopRequested) {
                true
              } else {
                try {
                  startRun()
                  currentState = RecorderState.RECORDING
                  announceInterruptionEnded()
                  true
                } catch (_: Throwable) {
                  false
                }
              }
            }
          if (finished) return@launch
        }
        reportError(RecorderErrorCode.CAMERA, "could not resume recording automatically; call resume() or stop()")
      }
  }

  private fun appCameToForeground() {
    scope.launch {
      stateMutex.withLock {
        if (currentState == RecorderState.INTERRUPTED && !stopRequested &&
          config.onInterruption == InterruptionPolicy.RESUME
        ) {
          scheduleRetry()
        }
      }
    }
  }

  /**
   * Vision Camera does not tell a custom output when the camera stops. The only signal
   * is that frames stop arriving, so check for that.
   */
  private fun startWatchdog() {
    watchdogJob?.cancel()
    watchdogJob =
      scope.launch {
        while (isActive) {
          delay(WATCHDOG_PERIOD_MS)
          val last = endpoint.lastVideoFrameAt
          if (last > 0 && SystemClock.elapsedRealtime() - last > FRAME_GAP_LIMIT_MS) {
            interrupt("No camera frames for ${FRAME_GAP_LIMIT_MS / 1000} seconds")
            return@launch
          }
        }
      }
  }

  // AnvilSegmentEndpoint.Listener (called on encoder threads)

  override fun onFormat(width: Int, height: Int) {
    val format = AnvilManifest.Format(width, height, output.frameRate, output.audioCodecConfig != null)
    ioExecutor.execute { manifest.format = format }
    firstFrame?.complete(Unit)
  }

  override fun onSegmentClosed(file: File, index: Int, durationMs: Int) {
    ioExecutor.execute { finalizeSegment(file, index, durationMs) }
  }

  override fun onWriteError(error: Throwable) {
    reportError(RecorderErrorCode.IO, "could not write the segment: ${error.message}")
    interrupt(error.message ?: error.toString())
  }

  // File work (all on ioExecutor)

  /** Journals a closed segment and emits the events. */
  private fun finalizeSegment(file: File, index: Int, durationMs: Int) {
    try {
      val sha =
        try {
          AnvilFileIO.sha256Hex(file)
        } catch (_: Exception) {
          ""
        }
      val segment =
        RecordingSegment(
          index.toDouble(),
          file.name,
          file.absolutePath,
          "",
          manifest.format.width.toDouble(),
          manifest.format.height.toDouble(),
          manifest.format.fps.toDouble(),
          manifest.format.hasAudio,
          durationMs.toDouble(),
          file.length().toDouble(),
          mediaMs,
          System.currentTimeMillis().toDouble(),
          false,
          sha,
        )
      manifest.entries.add(AnvilManifest.Entry(file.name, durationMs / 1000.0, manifest.trailingDiscontinuity, null))
      manifest.trailingDiscontinuity = false
      segments.add(segment)
      mediaMs += durationMs
      lastSegmentOfRun = segment
      finishedMs = mediaMs
      if (openSince >= 0) openSince = SystemClock.elapsedRealtime()

      var manifestWritten = false
      try {
        manifest.write(manifestFile)
        manifestOnDisk = true
        manifestWritten = true
      } catch (error: Throwable) {
        // The segment is on disk; folder repair adds it to the manifest on next launch.
        emitError(RecorderErrorCode.IO, "could not update the manifest: ${error.message}")
      }
      segmentListeners.emit(segment)
      if (manifestWritten) manifestListeners.emit(manifestFile.absolutePath)

      pendingRotations.forEach { it.resolve(segment) }
      pendingRotations.clear()
    } catch (error: Throwable) {
      emitError(RecorderErrorCode.IO, "could not finish segment $index: ${error.message}")
    }

    val threshold = config.storageWarningBytes
    if (threshold > 0) {
      val free = AnvilFileIO.freeBytes(folder)
      if (free != null && free < threshold) storageListeners.emit(StorageWarningEvent(free, threshold))
    }
  }

  /**
   * Records that the next segment will not continue the previous one, and marks the last
   * segment in the list handed to JS.
   */
  private fun markDiscontinuity() {
    if (!manifestOnDisk || manifest.entries.isEmpty() || manifest.trailingDiscontinuity) return
    manifest.trailingDiscontinuity = true
    segments.lastOrNull()?.let { last ->
      segments[segments.size - 1] = last.copy(wasInterrupted = true)
    }
    try {
      manifest.write(manifestFile)
      manifestListeners.emit(manifestFile.absolutePath)
    } catch (error: Throwable) {
      emitError(RecorderErrorCode.IO, "could not update the manifest: ${error.message}")
    }
  }

  /** Call on ioExecutor. */
  private fun emitError(code: RecorderErrorCode, message: String) {
    errorListeners.emit(RecorderError(code, message, mediaMs))
  }

  /** Call from any other thread. */
  private fun reportError(code: RecorderErrorCode, message: String) {
    ioExecutor.execute { emitError(code, message) }
  }

  /** Runs [block] on ioExecutor and suspends until it is done. */
  private suspend fun <T> awaitIo(block: () -> T): T {
    val result = CompletableDeferred<T>()
    ioExecutor.execute {
      try {
        result.complete(block())
      } catch (error: Throwable) {
        result.completeExceptionally(error)
      }
    }
    return result.await()
  }

  private fun stateError(message: String) = VisionCameraAnvilException(RecorderErrorCode.STATE, message)

  private companion object {
    const val FIRST_FRAME_TIMEOUT_MS = 5_000L
    const val FRAME_GAP_LIMIT_MS = 2_000L
    const val WATCHDOG_PERIOD_MS = 500L
    val RETRY_DELAYS_MS = longArrayOf(500, 1000, 2000, 4000, 8000)

    // Shared by all recorders. A daemon thread, so it never keeps the process alive.
    val ioExecutor: ExecutorService =
      Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VisionCameraAnvil-io").apply { isDaemon = true }
      }
  }
}
