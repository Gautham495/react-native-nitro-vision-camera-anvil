package com.margelo.nitro.nitrovisioncameraanvil

import java.io.File
import java.io.FileOutputStream

/**
 * `.uploaded` sentinel files: an empty file `<name>.uploaded` next to `<name>` means the
 * app reported that `<name>` was uploaded.
 */
internal object AnvilUploadSentinels {
  fun sentinel(folder: File, filename: String): File = File(folder, filename + AnvilPaths.UPLOADED_SUFFIX)

  fun mark(folder: File, filename: String) {
    AnvilPaths.validateComponent(filename, "filename")
    val known =
      filename == AnvilPaths.MANIFEST_NAME || AnvilPaths.parseSegmentName(filename) != null ||
        AnvilPaths.isInitName(filename)
    if (!known) {
      throw VisionCameraAnvilException(
        RecorderErrorCode.STATE,
        "'$filename' is not a segment, an initialization segment or the manifest",
      )
    }
    if (!File(folder, filename).isFile) {
      throw VisionCameraAnvilException(RecorderErrorCode.IO, "$filename does not exist in ${folder.name}")
    }
    try {
      // Opening for append creates the file if needed and succeeds if it exists.
      FileOutputStream(sentinel(folder, filename), true).use { it.fd.sync() }
    } catch (error: Exception) {
      throw VisionCameraAnvilException(RecorderErrorCode.IO, "could not create the sentinel: ${error.message}", error)
    }
    AnvilFileIO.syncDirectory(folder)
  }

  /**
   * Files without a sentinel, in the order a player needs them: each initialization
   * segment before the first media segment that uses it, and the manifest last.
   */
  fun pending(folder: File, recordingId: String): List<PendingUpload> {
    val manifestFile = File(folder, AnvilPaths.MANIFEST_NAME)
    val manifest = AnvilManifest.read(manifestFile) ?: return emptyList()
    val result = ArrayList<PendingUpload>()
    val seenMaps = HashSet<String>()

    fun add(filename: String, kind: PendingUploadKind) {
      val file = File(folder, filename)
      if (!file.isFile || sentinel(folder, filename).exists()) return
      result.add(PendingUpload(recordingId, kind, filename, file.absolutePath, file.length().toDouble()))
    }

    for (entry in manifest.entries) {
      val map = entry.map
      if (map != null && seenMaps.add(map)) add(map, PendingUploadKind.INITIALIZATION)
      add(entry.filename, PendingUploadKind.SEGMENT)
    }
    add(AnvilPaths.MANIFEST_NAME, PendingUploadKind.MANIFEST)
    return result
  }
}
