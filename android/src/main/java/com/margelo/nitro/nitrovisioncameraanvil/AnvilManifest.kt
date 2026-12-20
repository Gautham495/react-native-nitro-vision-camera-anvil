package com.margelo.nitro.nitrovisioncameraanvil

import java.io.File
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

/**
 * The content of `manifest.m3u8`: an HLS media playlist that doubles as the journal of
 * the recording.
 */
internal class AnvilManifest {
  data class Entry(
    val filename: String,
    var durationSeconds: Double,
    /** A `#EXT-X-DISCONTINUITY` stands before this entry. */
    var discontinuityBefore: Boolean,
    /** Initialization segment (`#EXT-X-MAP`), or null for MPEG-TS segments. */
    val map: String? = null,
  )

  /**
   * What the encoder produced, kept in a comment line so that recovery can describe
   * segments without opening them.
   */
  data class Format(val width: Int = 0, val height: Int = 0, val fps: Int = 0, val hasAudio: Boolean = false)

  var entries: MutableList<Entry> = mutableListOf()

  /**
   * A `#EXT-X-DISCONTINUITY` stands after the last entry: capture stopped (pause or
   * interruption) and nothing was recorded since.
   */
  var trailingDiscontinuity = false
  var sealed = false
  var targetDurationSeconds = 1
  var format = Format()

  fun render(): String {
    val longest = entries.maxOfOrNull { it.durationSeconds } ?: 0.0
    val target = max(max(targetDurationSeconds, ceil(longest).toInt()), 1)
    // EXT-X-MAP in a media playlist needs protocol version 6 or later.
    val usesMap = entries.any { it.map != null }
    val builder = StringBuilder()
    builder.append("#EXTM3U\n")
    builder.append("#EXT-X-VERSION:").append(if (usesMap) 7 else 3).append('\n')
    builder.append("#EXT-X-TARGETDURATION:").append(target).append('\n')
    builder.append("#EXT-X-MEDIA-SEQUENCE:0\n")
    builder.append("#EXT-X-PLAYLIST-TYPE:").append(if (sealed) "VOD" else "EVENT").append('\n')
    builder.append("#EXT-X-INDEPENDENT-SEGMENTS\n")
    builder.append(FORMAT_PREFIX)
      .append("WIDTH=").append(format.width)
      .append(",HEIGHT=").append(format.height)
      .append(",FPS=").append(format.fps)
      .append(",AUDIO=").append(if (format.hasAudio) 1 else 0)
      .append('\n')
    var currentMap: String? = null
    for (entry in entries) {
      if (entry.discontinuityBefore) builder.append("#EXT-X-DISCONTINUITY\n")
      if (entry.map != null && entry.map != currentMap) {
        builder.append("#EXT-X-MAP:URI=\"").append(entry.map).append("\"\n")
        currentMap = entry.map
      }
      // Locale.US: the default locale can use "," as the decimal separator.
      builder.append(String.format(Locale.US, "#EXTINF:%.3f,\n", entry.durationSeconds))
      builder.append(entry.filename).append('\n')
    }
    if (sealed) {
      builder.append("#EXT-X-ENDLIST\n")
    } else if (trailingDiscontinuity) {
      builder.append("#EXT-X-DISCONTINUITY\n")
    }
    return builder.toString()
  }

  /**
   * Writes the manifest atomically and removes its upload sentinel, because the uploaded
   * copy is now out of date.
   */
  fun write(target: File) {
    AnvilFileIO.writeAtomically(render().toByteArray(Charsets.UTF_8), target)
    File(target.parentFile, target.name + AnvilPaths.UPLOADED_SUFFIX).delete()
  }

  companion object {
    private const val FORMAT_PREFIX = "#ANVIL-FORMAT:"

    /** Parses manifest text. Unknown lines are ignored. */
    fun parse(text: String): AnvilManifest {
      val manifest = AnvilManifest()
      var pendingDuration: Double? = null
      var pendingDiscontinuity = false
      var currentMap: String? = null
      for (rawLine in text.split('\n', '\r')) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        when {
          line.startsWith("#EXTINF:") ->
            pendingDuration = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull()
          line == "#EXT-X-DISCONTINUITY" -> pendingDiscontinuity = true
          line == "#EXT-X-ENDLIST" -> manifest.sealed = true
          line.startsWith("#EXT-X-TARGETDURATION:") ->
            manifest.targetDurationSeconds = line.removePrefix("#EXT-X-TARGETDURATION:").trim().toIntOrNull() ?: 1
          line.startsWith("#EXT-X-MAP:") ->
            currentMap = line.substringAfter("URI=\"", "").substringBefore('"').ifEmpty { null }
          line.startsWith(FORMAT_PREFIX) -> manifest.format = parseFormat(line.removePrefix(FORMAT_PREFIX))
          line.startsWith("#") -> Unit
          else -> {
            val duration = pendingDuration
            if (duration != null) {
              manifest.entries.add(Entry(line, duration, pendingDiscontinuity, currentMap))
              pendingDuration = null
              pendingDiscontinuity = false
            }
          }
        }
      }
      manifest.trailingDiscontinuity = pendingDiscontinuity
      return manifest
    }

    private fun parseFormat(text: String): Format {
      var width = 0
      var height = 0
      var fps = 0
      var audio = false
      for (pair in text.split(',')) {
        val value = pair.substringAfter('=', "").toIntOrNull() ?: continue
        when (pair.substringBefore('=')) {
          "WIDTH" -> width = value
          "HEIGHT" -> height = value
          "FPS" -> fps = value
          "AUDIO" -> audio = value != 0
        }
      }
      return Format(width, height, fps, audio)
    }

    /** Reads and parses the manifest, or returns null when the file does not exist. */
    fun read(file: File): AnvilManifest? {
      if (!file.isFile) return null
      return parse(file.readText(Charsets.UTF_8))
    }
  }
}
