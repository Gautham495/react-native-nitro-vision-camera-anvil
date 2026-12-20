package com.margelo.nitro.nitrovisioncameraanvil

import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/** Durable file operations. */
internal object AnvilFileIO {
  /**
   * Writes [bytes] to [target] so that after a crash the file holds either the old or the
   * new content, never a mix: write a temp file, flush it to the disk, rename it over the
   * target, flush the directory.
   */
  fun writeAtomically(bytes: ByteArray, target: File) {
    val tmp = File(target.parentFile, target.name + ".tmp")
    try {
      FileOutputStream(tmp).use { stream ->
        stream.write(bytes)
        stream.flush()
        stream.fd.sync()
      }
      Os.rename(tmp.absolutePath, target.absolutePath)
    } catch (error: Exception) {
      tmp.delete()
      throw VisionCameraAnvilException(RecorderErrorCode.IO, "could not write ${target.name}: ${error.message}", error)
    }
    target.parentFile?.let { syncDirectory(it) }
  }

  fun syncFile(file: File) {
    try {
      FileInputStream(file).use { it.fd.sync() }
    } catch (_: Exception) {
      // Best effort.
    }
  }

  fun syncDirectory(directory: File) {
    try {
      val fd = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
      try {
        Os.fsync(fd)
      } finally {
        Os.close(fd)
      }
    } catch (_: Exception) {
      // Some file systems do not allow fsync on a directory.
    }
  }

  /** Free bytes available to the app on the volume of [directory], or null when unknown. */
  fun freeBytes(directory: File): Double? =
    try {
      StatFs(directory.absolutePath).availableBytes.toDouble()
    } catch (_: Exception) {
      null
    }

  /** Lowercase hex SHA-256 of the file. */
  fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(1 shl 20)
    FileInputStream(file).use { stream ->
      while (true) {
        val read = stream.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
      }
    }
    val hex = "0123456789abcdef"
    val bytes = digest.digest()
    val builder = StringBuilder(bytes.size * 2)
    for (byte in bytes) {
      val value = byte.toInt() and 0xff
      builder.append(hex[value ushr 4]).append(hex[value and 0x0f])
    }
    return builder.toString()
  }

  fun deleteRecursively(file: File): Boolean = file.deleteRecursively()
}
