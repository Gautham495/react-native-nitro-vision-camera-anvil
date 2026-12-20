package com.margelo.nitro.nitrovisioncameraanvil

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.system.Os
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.max

/**
 * Joins the segments of a recording into one MP4 file without re-encoding.
 *
 * MPEG-TS segments join by appending their bytes. The joined stream is then read with
 * [MediaExtractor] and its encoded samples are copied into a [MediaMuxer]. Where the
 * recording was paused or interrupted the timestamps jump; the jump is removed so the
 * file does not show a frozen frame for the length of the pause.
 */
internal object AnvilConcatenator {
  private const val DEFAULT_BUFFER_BYTES = 4 shl 20

  /** A step between two video frames longer than this is a pause, not a slow frame. */
  private const val GAP_THRESHOLD_US = 1_000_000L
  private const val FRAME_STEP_US = 33_333L

  fun concatenate(folder: File, output: File): String {
    val manifest =
      AnvilManifest.read(File(folder, AnvilPaths.MANIFEST_NAME))
        ?: throw VisionCameraAnvilException(RecorderErrorCode.STATE, "${folder.name} has no manifest")
    if (manifest.entries.isEmpty()) {
      throw VisionCameraAnvilException(RecorderErrorCode.STATE, "${folder.name} has no segments")
    }
    if (!output.name.endsWith(".mp4", ignoreCase = true)) {
      throw VisionCameraAnvilException(RecorderErrorCode.STATE, "outputPath must end in .mp4")
    }
    val files =
      manifest.entries.map { entry ->
        AnvilPaths.validateComponent(entry.filename, "manifest entry")
        if (!entry.filename.endsWith(".ts")) {
          throw VisionCameraAnvilException(RecorderErrorCode.STATE, "${entry.filename} is not an MPEG-TS segment")
        }
        File(folder, entry.filename)
      }

    output.parentFile?.mkdirs()
    val id = UUID.randomUUID().toString()
    val joined = File(output.parentFile, ".anvil-concat-$id.ts")
    val temp = File(output.parentFile, ".anvil-concat-$id.mp4")
    var muxer: MediaMuxer? = null
    var muxerStarted = false
    val extractor = MediaExtractor()
    try {
      // 1. Append the segments.
      FileOutputStream(joined).use { out ->
        val target = out.channel
        for (file in files) {
          FileInputStream(file).use { input ->
            val source = input.channel
            var position = 0L
            val size = source.size()
            while (position < size) {
              position += source.transferTo(position, size - position, target)
            }
          }
        }
      }

      // 2. Copy the samples into an MP4.
      extractor.setDataSource(joined.absolutePath)
      var videoIn = -1
      var audioIn = -1
      var videoFormat: MediaFormat? = null
      var audioFormat: MediaFormat? = null
      var bufferBytes = DEFAULT_BUFFER_BYTES
      for (track in 0 until extractor.trackCount) {
        val format = extractor.getTrackFormat(track)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
        if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
          bufferBytes = max(bufferBytes, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
        }
        if (mime.startsWith("video/") && videoIn < 0) {
          videoIn = track
          videoFormat = format
        } else if (mime.startsWith("audio/") && audioIn < 0) {
          audioIn = track
          audioFormat = format
        }
      }
      val video = videoFormat ?: throw VisionCameraAnvilException(RecorderErrorCode.IO, "the segments have no video track")
      extractor.selectTrack(videoIn)
      if (audioIn >= 0) extractor.selectTrack(audioIn)

      val createdMuxer = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
      muxer = createdMuxer
      val videoOut = createdMuxer.addTrack(video)
      val audioOut = audioFormat?.let { createdMuxer.addTrack(it) } ?: -1
      createdMuxer.start()
      muxerStarted = true

      var buffer = ByteBuffer.allocateDirect(bufferBytes)
      val info = MediaCodec.BufferInfo()
      var firstUs = -1L
      var removedUs = 0L
      var lastVideoInUs = -1L
      var lastAudioOutUs = -1L
      while (true) {
        val track = extractor.sampleTrackIndex
        if (track < 0) break
        if (Build.VERSION.SDK_INT >= 28) {
          val needed = extractor.sampleSize
          if (needed > buffer.capacity()) buffer = ByteBuffer.allocateDirect(needed.toInt())
        }
        buffer.clear()
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) break
        val sampleUs = extractor.sampleTime
        if (firstUs < 0) firstUs = sampleUs
        val isVideo = track == videoIn
        if (isVideo) {
          // A pause shows as a jump between consecutive video frames. Take it out, for
          // video and for the audio that follows.
          if (lastVideoInUs >= 0 && sampleUs - lastVideoInUs > GAP_THRESHOLD_US) {
            removedUs += sampleUs - lastVideoInUs - FRAME_STEP_US
          }
          if (sampleUs > lastVideoInUs) lastVideoInUs = sampleUs
        }
        var presentationUs = max(0L, sampleUs - firstUs - removedUs)
        if (!isVideo) {
          // The muxer rejects audio timestamps that do not move forward.
          if (presentationUs <= lastAudioOutUs) presentationUs = lastAudioOutUs + 1
          lastAudioOutUs = presentationUs
        }
        val keyFrame = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
        info.set(0, size, presentationUs, if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        if (isVideo) {
          createdMuxer.writeSampleData(videoOut, buffer, info)
        } else if (audioOut >= 0) {
          createdMuxer.writeSampleData(audioOut, buffer, info)
        }
        extractor.advance()
      }

      createdMuxer.stop()
      muxerStarted = false
      createdMuxer.release()
      muxer = null
      AnvilFileIO.syncFile(temp)
      Os.rename(temp.absolutePath, output.absolutePath)
      return output.absolutePath
    } catch (error: VisionCameraAnvilException) {
      throw error
    } catch (error: Exception) {
      throw VisionCameraAnvilException(RecorderErrorCode.IO, "could not join the segments: ${error.message}", error)
    } finally {
      try {
        if (muxerStarted) muxer?.stop()
      } catch (_: Exception) {
        // stop() throws when nothing was written.
      }
      try {
        muxer?.release()
      } catch (_: Exception) {
      }
      extractor.release()
      joined.delete()
      temp.delete()
    }
  }
}
