import Foundation

/// `.uploaded` sentinel files: an empty file `<name>.uploaded` next to `<name>` means
/// the app reported that `<name>` was uploaded.
enum AnvilUploadSentinels {
  static func sentinelURL(folder: URL, filename: String) -> URL {
    return folder.appendingPathComponent(filename + AnvilPaths.uploadedSuffix)
  }

  static func isUploaded(folder: URL, filename: String) -> Bool {
    return FileManager.default.fileExists(atPath: sentinelURL(folder: folder, filename: filename).path)
  }

  static func mark(folder: URL, filename: String) throws {
    try AnvilPaths.validateComponent(filename, what: "filename")
    guard
      filename == AnvilPaths.manifestName || AnvilPaths.parseSegmentName(filename) != nil
        || AnvilPaths.parseInitName(filename) != nil
    else {
      throw VisionCameraAnvilError(.state, "'\(filename)' is not a segment, an initialization segment or the manifest")
    }
    let target = folder.appendingPathComponent(filename)
    guard FileManager.default.fileExists(atPath: target.path) else {
      throw VisionCameraAnvilError(.io, "\(filename) does not exist in \(folder.lastPathComponent)")
    }
    let sentinel = sentinelURL(folder: folder, filename: filename)
    let fd = open(sentinel.path, O_WRONLY | O_CREAT, 0o644)
    guard fd >= 0 else {
      throw VisionCameraAnvilError(.io, "could not create \(sentinel.lastPathComponent): \(String(cString: strerror(errno)))")
    }
    fsync(fd)
    close(fd)
    AnvilFileProtection.apply(to: sentinel)
    AnvilFileIO.syncDirectory(folder)
  }

  /// Files without a sentinel, in the order a player needs them: each initialization
  /// segment before the first media segment that uses it, and the manifest last.
  static func pending(folder: URL, recordingId: String) throws -> [PendingUpload] {
    let manifestURL = folder.appendingPathComponent(AnvilPaths.manifestName)
    guard let manifest = try AnvilManifest.read(from: manifestURL) else { return [] }
    var result: [PendingUpload] = []
    var seenMaps = Set<String>()
    func add(_ filename: String, _ kind: PendingUploadKind) {
      let url = folder.appendingPathComponent(filename)
      guard FileManager.default.fileExists(atPath: url.path), !isUploaded(folder: folder, filename: filename)
      else { return }
      result.append(
        PendingUpload(
          recordingId: recordingId, kind: kind, filename: filename, filePath: url.path,
          fileSize: AnvilFileIO.fileSize(url)))
    }
    for entry in manifest.entries {
      if let map = entry.map, seenMaps.insert(map).inserted {
        add(map, .initialization)
      }
      add(entry.filename, .segment)
    }
    add(AnvilPaths.manifestName, .manifest)
    return result
  }
}