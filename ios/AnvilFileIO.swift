import CryptoKit
import Foundation

/// Durable file operations.
enum AnvilFileIO {
  /// Writes `data` to `url` so that after a crash the file holds either the old or the
  /// new content, never a mix: write a temp file, flush it to the disk, rename it over
  /// the target, flush the directory.
  static func writeAtomically(_ data: Data, to url: URL) throws {
    let tmp = url.deletingLastPathComponent().appendingPathComponent(url.lastPathComponent + ".tmp")
    let fd = open(tmp.path, O_WRONLY | O_CREAT | O_TRUNC, 0o644)
    guard fd >= 0 else { throw posixError("open \(tmp.lastPathComponent)") }
    // Set on the temp file: the protection class stays with the file through the rename.
    AnvilFileProtection.apply(to: tmp)
    do {
      try data.withUnsafeBytes { (buffer: UnsafeRawBufferPointer) in
        var offset = 0
        while offset < buffer.count {
          let written = write(fd, buffer.baseAddress! + offset, buffer.count - offset)
          if written < 0 {
            if errno == EINTR { continue }
            throw posixError("write \(tmp.lastPathComponent)")
          }
          offset += written
        }
      }
      fullSync(fd)
    } catch {
      close(fd)
      unlink(tmp.path)
      throw error
    }
    close(fd)
    guard rename(tmp.path, url.path) == 0 else {
      let error = posixError("rename \(tmp.lastPathComponent)")
      unlink(tmp.path)
      throw error
    }
    syncDirectory(url.deletingLastPathComponent())
  }

  /// `F_FULLFSYNC` asks the drive to flush its cache. Plain `fsync` on Apple platforms
  /// does not. Falls back to `fsync` on file systems that do not support it.
  static func fullSync(_ fd: Int32) {
    if fcntl(fd, F_FULLFSYNC) == -1 {
      fsync(fd)
    }
  }

  static func syncFile(_ url: URL) {
    let fd = open(url.path, O_RDONLY)
    guard fd >= 0 else { return }
    fullSync(fd)
    close(fd)
  }

  static func syncDirectory(_ url: URL) {
    let fd = open(url.path, O_RDONLY)
    guard fd >= 0 else { return }
    fsync(fd)
    close(fd)
  }

  static func fileSize(_ url: URL) -> Double {
    let attributes = try? FileManager.default.attributesOfItem(atPath: url.path)
    return (attributes?[.size] as? NSNumber)?.doubleValue ?? 0
  }

  /// Free bytes available to the app on the volume of `url`, or nil when unknown.
  static func freeBytes(at url: URL) -> Double? {
    if let values = try? url.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]),
      let capacity = values.volumeAvailableCapacityForImportantUsage
    {
      return Double(capacity)
    }
    return nil
  }

  /// Lowercase hex SHA-256 of the file, read in 1 MiB chunks.
  static func sha256Hex(_ url: URL) throws -> String {
    let handle = try FileHandle(forReadingFrom: url)
    defer { try? handle.close() }
    var hasher = SHA256()
    while true {
      let chunk = try handle.read(upToCount: 1 << 20) ?? Data()
      if chunk.isEmpty { break }
      hasher.update(data: chunk)
    }
    return hasher.finalize().map { String(format: "%02x", $0) }.joined()
  }

  private static func posixError(_ what: String) -> VisionCameraAnvilError {
    return VisionCameraAnvilError(.io, "\(what) failed: \(String(cString: strerror(errno)))")
  }
}