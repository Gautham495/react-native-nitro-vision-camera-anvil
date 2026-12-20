package com.margelo.nitro.nitrovisioncameraanvil

import android.Manifest
import android.content.pm.PackageManager
import androidx.annotation.Keep
import com.facebook.proguard.annotations.DoNotStrip
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.UiThreadUtil
import com.facebook.react.modules.core.PermissionAwareActivity
import com.facebook.react.modules.core.PermissionListener
import com.margelo.nitro.NitroModules
import com.margelo.nitro.camera.HybridCameraOutputSpec
import com.margelo.nitro.core.Promise
import com.margelo.nitro.nitrovisioncameraanvil.capture.HybridAnvilCameraOutput
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.max

/** Autolinked root object, exported to JS as `VisionCameraAnvil`. */
@Keep
@DoNotStrip
class HybridVisionCameraAnvilFactory : HybridVisionCameraAnvilFactorySpec() {
  private val context: ReactApplicationContext
    get() =
      NitroModules.applicationContext
        ?: throw VisionCameraAnvilException(RecorderErrorCode.STATE, "React Native is not initialized yet")

  override val defaultOutputDirectory: String
    get() = File(context.filesDir, "anvil-recordings").absolutePath

  override fun createOutput(options: AnvilOutputOptions): HybridCameraOutputSpec {
    val width = options.targetWidth
    val height = options.targetHeight
    if ((width != null && (width.isNaN() || width < 16.0)) || (height != null && (height.isNaN() || height < 16.0))) {
      throw VisionCameraAnvilException(RecorderErrorCode.STATE, "targetWidth and targetHeight must be at least 16")
    }
    val frameRate = options.frameRate
    if (frameRate != null && (frameRate.isNaN() || frameRate < 1.0 || frameRate > 240.0)) {
      throw VisionCameraAnvilException(RecorderErrorCode.STATE, "frameRate must be between 1 and 240")
    }
    return HybridAnvilCameraOutput(options)
  }

  override fun createRecorder(
    output: HybridCameraOutputSpec,
    config: RecorderConfig,
  ): Promise<HybridVisionCameraAnvilRecorderSpec> {
    return Promise.parallel<HybridVisionCameraAnvilRecorderSpec> {
      val anvilOutput =
        output as? HybridAnvilCameraOutput
          ?: throw VisionCameraAnvilException(
            RecorderErrorCode.STATE,
            "output must come from VisionCameraAnvil.createOutput()",
          )
      RecorderConfigValidator.validate(config)
      val folder = AnvilPaths.folder(config.outputDirectory, config.recordingId)
      val manifestFile = File(folder, AnvilPaths.MANIFEST_NAME)
      val resume = config.resume ?: false
      val targetSeconds = ceil(config.segmentDurationMs / 1000.0).toInt()

      if (!AnvilActiveRecordings.claim(folder)) {
        throw VisionCameraAnvilException(RecorderErrorCode.STATE, "${config.recordingId} is in use by another recorder")
      }
      try {
        var manifest = AnvilManifest()
        manifest.targetDurationSeconds = targetSeconds
        var segments: List<RecordingSegment> = emptyList()
        var nextIndex = 0
        var mediaMs = 0.0

        if (resume) {
          val repaired =
            AnvilFolderRepair.repair(folder)
              ?: throw VisionCameraAnvilException(
                RecorderErrorCode.STATE,
                "${config.recordingId} has no manifest to resume from",
              )
          if (repaired.manifest.sealed) {
            throw VisionCameraAnvilException(
              RecorderErrorCode.STATE,
              "${config.recordingId} is sealed; use a new recordingId",
            )
          }
          manifest = repaired.manifest
          manifest.targetDurationSeconds = max(manifest.targetDurationSeconds, targetSeconds)
          // New segments follow a gap in time, whatever the reason the old run ended.
          manifest.trailingDiscontinuity = manifest.entries.isNotEmpty()
          segments = repaired.segments
          nextIndex = repaired.highestIndex + 1
          mediaMs = repaired.totalDurationMs
        } else if (manifestFile.exists()) {
          throw VisionCameraAnvilException(
            RecorderErrorCode.STATE,
            "${config.recordingId} already exists; pass resume: true, or call deleteRecording first",
          )
        }

        HybridVisionCameraAnvilRecorder(anvilOutput, config, folder, manifest, resume, segments, nextIndex, mediaMs)
      } catch (error: Throwable) {
        AnvilActiveRecordings.release(folder)
        throw error
      }
    }
  }

  override fun getCameraPermissionStatus(): VisionCameraAnvilPermissionStatus = status(Manifest.permission.CAMERA)

  override fun getMicrophonePermissionStatus(): VisionCameraAnvilPermissionStatus =
    status(Manifest.permission.RECORD_AUDIO)

  override fun getPermissionStatus(): CombinedPermissionStatus =
    CombinedPermissionStatus(status(Manifest.permission.CAMERA), status(Manifest.permission.RECORD_AUDIO))

  override fun requestCameraPermission(): Promise<VisionCameraAnvilPermissionStatus> =
    request(Manifest.permission.CAMERA)

  override fun requestMicrophonePermission(): Promise<VisionCameraAnvilPermissionStatus> =
    request(Manifest.permission.RECORD_AUDIO)

  override fun discoverOrphanedRecordings(outputDirectory: String): Promise<Array<RecoveredRecording>> {
    return Promise.parallel {
      AnvilFolderRepair.discover(AnvilPaths.file(outputDirectory, "outputDirectory")).toTypedArray()
    }
  }

  override fun concatenate(outputDirectory: String, recordingId: String, outputPath: String): Promise<String> {
    return Promise.parallel {
      val folder = AnvilPaths.folder(outputDirectory, recordingId)
      AnvilConcatenator.concatenate(folder, AnvilPaths.file(outputPath, "outputPath"))
    }
  }

  override fun deleteRecording(outputDirectory: String, recordingId: String): Promise<Boolean> {
    return Promise.parallel {
      val folder = AnvilPaths.folder(outputDirectory, recordingId)
      if (AnvilActiveRecordings.contains(folder)) {
        throw VisionCameraAnvilException(RecorderErrorCode.STATE, "$recordingId is in use by a recorder; call stop() first")
      }
      if (!folder.exists()) {
        false
      } else if (!folder.deleteRecursively()) {
        throw VisionCameraAnvilException(RecorderErrorCode.IO, "could not delete $recordingId")
      } else {
        true
      }
    }
  }

  override fun retryPendingUploads(outputDirectory: String): Promise<Array<PendingUpload>> {
    return Promise.parallel {
      val root = AnvilPaths.file(outputDirectory, "outputDirectory")
      val pending = ArrayList<PendingUpload>()
      val folders = (root.listFiles() ?: emptyArray()).filter { it.isDirectory }.sortedBy { it.name }
      for (folder in folders) {
        try {
          pending.addAll(AnvilUploadSentinels.pending(folder, folder.name))
        } catch (_: Exception) {
          // One unreadable folder must not hide the others.
        }
      }
      pending.toTypedArray()
    }
  }

  override fun markSegmentUploaded(outputDirectory: String, recordingId: String, filename: String): Promise<Unit> {
    return Promise.parallel {
      AnvilUploadSentinels.mark(AnvilPaths.folder(outputDirectory, recordingId), filename)
    }
  }

  // Permissions

  /**
   * Android does not say whether a permission was never asked for or was denied for good.
   * `DENIED` is only reported when the system says a rationale should be shown, which
   * means the user denied it once and can still be asked.
   */
  private fun status(permission: String): VisionCameraAnvilPermissionStatus {
    val reactContext = context
    if (reactContext.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
      return VisionCameraAnvilPermissionStatus.GRANTED
    }
    val activity = reactContext.currentActivity
    if (activity != null && activity.shouldShowRequestPermissionRationale(permission)) {
      return VisionCameraAnvilPermissionStatus.DENIED
    }
    return VisionCameraAnvilPermissionStatus.UNDETERMINED
  }

  private fun request(permission: String): Promise<VisionCameraAnvilPermissionStatus> {
    val promise = Promise<VisionCameraAnvilPermissionStatus>()
    val reactContext =
      try {
        context
      } catch (error: Throwable) {
        promise.reject(error)
        return promise
      }
    if (reactContext.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
      promise.resolve(VisionCameraAnvilPermissionStatus.GRANTED)
      return promise
    }
    val activity = reactContext.currentActivity
    if (activity !is PermissionAwareActivity) {
      promise.reject(
        VisionCameraAnvilException(RecorderErrorCode.PERMISSION, "no activity is available to show the permission prompt"),
      )
      return promise
    }
    val requestCode = nextRequestCode.getAndIncrement()
    val listener =
      PermissionListener { code, _, grantResults ->
        if (code != requestCode) {
          false
        } else {
          val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
          promise.resolve(
            if (granted) VisionCameraAnvilPermissionStatus.GRANTED else VisionCameraAnvilPermissionStatus.DENIED,
          )
          true
        }
      }
    UiThreadUtil.runOnUiThread {
      try {
        activity.requestPermissions(arrayOf(permission), requestCode, listener)
      } catch (error: Throwable) {
        promise.reject(error)
      }
    }
    return promise
  }

  private companion object {
    val nextRequestCode = AtomicInteger(48150)
  }
}