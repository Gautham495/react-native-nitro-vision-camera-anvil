package com.margelo.nitro.nitrovisioncameraanvil

import android.system.Os
import java.io.File
import kotlin.math.roundToLong

/**
 * Brings a recording folder back to a consistent state after a crash. Used by
 * `discoverOrphanedRecordings` and by `createRecorder` with `resume: true`.
 *
 * A file with a segment name is always complete, because the open segment has a
 * different name (`.part`) and is renamed when it is closed. The length is in the
 * name. Repair therefore never has to parse a media file.
 */
internal object AnvilFolderRepair {
  class Result(
    val manifest: AnvilManifest,
    val segments: List<RecordingSegment>,
    val totalDurationMs: Double,
    /** Highest segment index in the manifest, or -1. */
    val highestIndex: Int,
  )

  /** A salvaged open segment shorter than this is not worth a playlist entry. */
  private const val MIN_SALVAGE_MS = 300L
  private const val MAX_SALVAGE_MS = 120_000L

  /**
   * Returns null when the folder has no manifest. A sealed manifest is returned untouched
   * with an empty segment list. Hashes files, so call from a background thread.
   */
  fun repair(folder: File): Result? {
    val manifestFile = File(folder, AnvilPaths.MANIFEST_NAME)
    val manifest = AnvilManifest.read(manifestFile) ?: return null
    if (manifest.sealed) return Result(manifest, emptyList(), 0.0, -1)

    var changed = false

    // 1. The segment that was being written when the app died. MPEG-TS needs no closing
    //    index, so the bytes on disk play. Its length is the time between opening the
    //    file (in its name) and the last write (the file's modification time).
    for (name in folder.list() ?: emptyArray()) {
      val part = AnvilPaths.parsePartName(name) ?: continue
      val file = File(folder, name)
      val durationMs = file.lastModified() - part.startedAtMs
      if (file.length() > 0 && durationMs in MIN_SALVAGE_MS..MAX_SALVAGE_MS) {
        val target = File(folder, AnvilPaths.segmentName(part.index, durationMs.toInt()))
        try {
          AnvilFileIO.syncFile(file)
          Os.rename(file.absolutePath, target.absolutePath)
        } catch (_: Exception) {
          file.delete()
        }
      } else {
        file.delete()
      }
    }

    val names = (folder.list() ?: emptyArray()).toSet()

    // 2. Keep only entries whose segment file exists.
    val kept = ArrayList<AnvilManifest.Entry>()
    val listed = HashSet<String>()
    var carriedDiscontinuity = false
    for (entry in manifest.entries) {
      val valid =
        AnvilPaths.parseSegmentName(entry.filename) != null && entry.filename in names &&
          entry.filename !in listed && (entry.map == null || entry.map in names)
      if (!valid) {
        // Dropped. What follows no longer continues what came before.
        carriedDiscontinuity = true
        changed = true
        continue
      }
      if (carriedDiscontinuity) {
        entry.discontinuityBefore = true
        carriedDiscontinuity = false
      }
      listed.add(entry.filename)
      kept.add(entry)
    }
    if (carriedDiscontinuity) manifest.trailingDiscontinuity = true

    // 3. Add finished segments the manifest does not list, in number order.
    val highestListed = kept.mapNotNull { AnvilPaths.parseSegmentName(it.filename)?.index }.maxOrNull() ?: -1
    val unlisted =
      names
        .filter { it !in listed }
        .mapNotNull { name -> AnvilPaths.parseSegmentName(name)?.let { Pair(it, name) } }
        .sortedBy { it.first.index }
    for ((parsed, name) in unlisted) {
      val file = File(folder, name)
      // Only MPEG-TS segments after the listed ones can be appended to the playlist.
      if (parsed.index > highestListed && parsed.durationMs > 0 && file.length() > 0 && name.endsWith(".ts")) {
        kept.add(AnvilManifest.Entry(name, parsed.durationMs / 1000.0, manifest.trailingDiscontinuity, null))
        manifest.trailingDiscontinuity = false
      } else {
        file.delete()
        AnvilUploadSentinels.sentinel(folder, name).delete()
      }
      changed = true
    }

    // 4. Temp files of interrupted writes.
    names.filter { it.endsWith(AnvilPaths.TEMP_SUFFIX) }.forEach { File(folder, it).delete() }

    manifest.entries = kept
    if (changed) manifest.write(manifestFile)

    val segments = describe(manifest, folder)
    val total = segments.sumOf { it.durationMs }
    val highest = segments.maxOfOrNull { it.index.toInt() } ?: -1
    return Result(manifest, segments, total, highest)
  }

  /** Builds the JS-facing segment list from manifest entries. */
  fun describe(manifest: AnvilManifest, folder: File): List<RecordingSegment> {
    val segments = ArrayList<RecordingSegment>()
    var runningMs = 0.0
    val entries = manifest.entries
    for ((position, entry) in entries.withIndex()) {
      val parsed = AnvilPaths.parseSegmentName(entry.filename) ?: continue
      val file = File(folder, entry.filename)
      val durationMs = (entry.durationSeconds * 1000.0).roundToLong().toDouble()
      val followedByDiscontinuity =
        if (position + 1 < entries.size) entries[position + 1].discontinuityBefore else manifest.trailingDiscontinuity
      val sha =
        try {
          AnvilFileIO.sha256Hex(file)
        } catch (_: Exception) {
          ""
        }
      segments.add(
        RecordingSegment(
          parsed.index.toDouble(),
          entry.filename,
          file.absolutePath,
          entry.map ?: "",
          manifest.format.width.toDouble(),
          manifest.format.height.toDouble(),
          manifest.format.fps.toDouble(),
          manifest.format.hasAudio,
          durationMs,
          file.length().toDouble(),
          runningMs,
          0.0,
          followedByDiscontinuity,
          sha,
        ),
      )
      runningMs += durationMs
    }
    return segments
  }

  /** Every unsealed, inactive recording folder directly under [outputDirectory]. */
  fun discover(outputDirectory: File): List<RecoveredRecording> {
    if (!outputDirectory.isDirectory) return emptyList()
    val recovered = ArrayList<RecoveredRecording>()
    val folders = (outputDirectory.listFiles() ?: emptyArray()).filter { it.isDirectory }.sortedBy { it.name }
    for (folder in folders) {
      if (AnvilActiveRecordings.contains(folder)) continue
      // One unreadable folder must not hide the others.
      val result =
        (try {
          repair(folder)
        } catch (_: Exception) {
          null
        }) ?: continue
      if (result.manifest.sealed) continue
      recovered.add(
        RecoveredRecording(
          folder.name,
          folder.absolutePath,
          File(folder, AnvilPaths.MANIFEST_NAME).absolutePath,
          result.segments.toTypedArray(),
          result.totalDurationMs,
          result.manifest.trailingDiscontinuity,
        ),
      )
    }
    return recovered
  }
}
