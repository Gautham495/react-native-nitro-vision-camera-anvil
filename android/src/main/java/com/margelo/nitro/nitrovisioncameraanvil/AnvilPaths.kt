package com.margelo.nitro.nitrovisioncameraanvil

import android.net.Uri
import java.io.File
import java.util.Locale

/**
 * File names and path rules of a recording folder.
 *
 * - Finished segment: `00012-6006.ts` (index, then length in milliseconds). The length is
 *   part of the name so that a finished segment the manifest does not list yet can be
 *   journaled after a crash without parsing the file.
 * - Segment being written: `00012-s1765580000000.ts.part` (index, then the wall-clock
 *   time it was opened). MPEG-TS has no index to finish, so what is in this file is
 *   playable, and recovery keeps it.
 */
internal object AnvilPaths {
  const val MANIFEST_NAME = "manifest.m3u8"
  const val UPLOADED_SUFFIX = ".uploaded"
  const val TEMP_SUFFIX = ".tmp"
  const val PART_SUFFIX = ".part"
  const val SEGMENT_EXTENSION = "ts"
  private val SEGMENT_NAME = Regex("^([0-9]{1,9})-([0-9]{1,9})\\.(ts|m4s)$")
  private val PART_NAME = Regex("^([0-9]{1,9})-s([0-9]{1,15})\\.ts\\.part$")
  private val INIT_NAME = Regex("^init-([0-9]{1,9})\\.mp4$")

  class SegmentName(val index: Int, val durationMs: Int)

  class PartName(val index: Int, val startedAtMs: Long)

  /** Accepts an absolute path or a `file://` URL. */
  fun file(value: String, what: String): File {
    val path =
      if (value.startsWith("file://")) {
        Uri.parse(value).path ?: throw VisionCameraAnvilException(RecorderErrorCode.STATE, "$what is not a valid file URL")
      } else {
        value
      }
    if (!path.startsWith("/")) {
      throw VisionCameraAnvilException(RecorderErrorCode.STATE, "$what must be an absolute path or a file:// URL")
    }
    return File(path)
  }

  /** A recording id or a file name must be exactly one path component. */
  fun validateComponent(value: String, what: String) {
    if (value.isEmpty() || value == "." || value == ".." || value.contains('/') || value.contains('\\') ||
      value.contains('\u0000')
    ) {
      throw VisionCameraAnvilException(RecorderErrorCode.STATE, "$what must be a single path component, got '$value'")
    }
  }

  fun folder(outputDirectory: String, recordingId: String): File {
    validateComponent(recordingId, "recordingId")
    return File(file(outputDirectory, "outputDirectory"), recordingId)
  }

  // Locale.US: the default locale can format digits in another script.
  fun segmentName(index: Int, durationMs: Int): String =
    String.format(Locale.US, "%05d-%d.%s", index, durationMs, SEGMENT_EXTENSION)

  fun partName(index: Int, startedAtMs: Long): String =
    String.format(Locale.US, "%05d-s%d.%s%s", index, startedAtMs, SEGMENT_EXTENSION, PART_SUFFIX)

  fun parseSegmentName(filename: String): SegmentName? {
    val groups = SEGMENT_NAME.matchEntire(filename)?.groupValues ?: return null
    return SegmentName(groups[1].toIntOrNull() ?: return null, groups[2].toIntOrNull() ?: return null)
  }

  fun parsePartName(filename: String): PartName? {
    val groups = PART_NAME.matchEntire(filename)?.groupValues ?: return null
    return PartName(groups[1].toIntOrNull() ?: return null, groups[2].toLongOrNull() ?: return null)
  }

  fun isInitName(filename: String): Boolean = INIT_NAME.matches(filename)
}
