import Foundation

/// Brings a recording folder back to a consistent state after a crash. Used by
/// `discoverOrphanedRecordings` and by `createRecorder` with `resume: true`.
///
/// Segment files are written to a temp name and renamed into place, so a file with a
/// segment name is always complete. Its length is in its name. Repair therefore never
/// has to open a media file.
enum AnvilFolderRepair {
  struct Result {
    var manifest: AnvilManifest
    var segments: [RecordingSegment]
    var totalDurationMs: Double
    /// Highest segment index in the manifest, or -1.
    var highestIndex: Int
  }

  /// Returns nil when the folder has no manifest. A sealed manifest is returned
  /// untouched with an empty segment list. Hashes files, so call from a background
  /// queue.
  static func repair(folder: URL) throws -> Result? {
    let manifestURL = folder.appendingPathComponent(AnvilPaths.manifestName)
    guard var manifest = try AnvilManifest.read(from: manifestURL) else { return nil }
    if manifest.sealed {
      return Result(manifest: manifest, segments: [], totalDurationMs: 0, highestIndex: -1)
    }

    let fileManager = FileManager.default
    let names = Set((try? fileManager.contentsOfDirectory(atPath: folder.path)) ?? [])
    var changed = false

    // 1. Keep only entries whose segment file, and initialization segment, exist.
    var kept: [AnvilManifest.Entry] = []
    var listed = Set<String>()
    var carriedDiscontinuity = false
    for var entry in manifest.entries {
      let valid =
        AnvilPaths.parseSegmentName(entry.filename) != nil && names.contains(entry.filename)
        && !listed.contains(entry.filename) && (entry.map == nil || names.contains(entry.map!))
      guard valid else {
        // Dropped. What follows no longer continues what came before.
        carriedDiscontinuity = true
        changed = true
        continue
      }
      if carriedDiscontinuity {
        entry.discontinuityBefore = true
        carriedDiscontinuity = false
      }
      listed.insert(entry.filename)
      kept.append(entry)
    }
    if carriedDiscontinuity { manifest.trailingDiscontinuity = true }

    // 2. Add finished segments the manifest does not list: the app died after the
    //    file was renamed into place and before the manifest was rewritten.
    let initIndexes = names.compactMap { AnvilPaths.parseInitName($0) }.sorted()
    let highestListed = kept.compactMap { AnvilPaths.parseSegmentName($0.filename)?.index }.max() ?? -1
    let unlisted = names
      .filter { !listed.contains($0) }
      .compactMap { name -> (AnvilPaths.SegmentName, String)? in
        guard let parsed = AnvilPaths.parseSegmentName(name) else { return nil }
        return (parsed, name)
      }
      .sorted { $0.0.index < $1.0.index }
    for (parsed, name) in unlisted {
      let url = folder.appendingPathComponent(name)
      // Only segments after the listed ones can be appended to a playlist.
      let initIndex = initIndexes.last { $0 <= parsed.index }
      guard parsed.index > highestListed, parsed.durationMs > 0, AnvilFileIO.fileSize(url) > 0,
        name.hasSuffix(".ts") || initIndex != nil
      else {
        try? fileManager.removeItem(at: url)
        try? fileManager.removeItem(at: AnvilUploadSentinels.sentinelURL(folder: folder, filename: name))
        changed = true
        continue
      }
      let map = name.hasSuffix(".ts") ? nil : initIndex.map { AnvilPaths.initName(firstSegmentIndex: $0) }
      kept.append(
        AnvilManifest.Entry(
          filename: name, durationSeconds: Double(parsed.durationMs) / 1000,
          discontinuityBefore: manifest.trailingDiscontinuity, map: map))
      manifest.trailingDiscontinuity = false
      changed = true
    }

    // 3. Temp files of interrupted writes.
    for name in names where name.hasSuffix(AnvilPaths.tempSuffix) {
      try? fileManager.removeItem(at: folder.appendingPathComponent(name))
    }

    manifest.entries = kept
    if changed {
      try manifest.write(to: manifestURL)
    }

    let segments = describe(manifest: manifest, folder: folder)
    let total = segments.reduce(0) { $0 + $1.durationMs }
    let highest = segments.map { Int($0.index) }.max() ?? -1
    return Result(manifest: manifest, segments: segments, totalDurationMs: total, highestIndex: highest)
  }

  /// Builds the JS-facing segment list from manifest entries.
  static func describe(manifest: AnvilManifest, folder: URL) -> [RecordingSegment] {
    var segments: [RecordingSegment] = []
    var runningMs: Double = 0
    for (position, entry) in manifest.entries.enumerated() {
      guard let parsed = AnvilPaths.parseSegmentName(entry.filename) else { continue }
      let url = folder.appendingPathComponent(entry.filename)
      let durationMs = (entry.durationSeconds * 1000).rounded()
      let followedByDiscontinuity =
        position + 1 < manifest.entries.count
        ? manifest.entries[position + 1].discontinuityBefore : manifest.trailingDiscontinuity
      segments.append(
        RecordingSegment(
          index: Double(parsed.index),
          filename: entry.filename,
          filePath: url.path,
          initFilename: entry.map ?? "",
          width: Double(manifest.format.width),
          height: Double(manifest.format.height),
          fps: Double(manifest.format.fps),
          hasAudio: manifest.format.hasAudio,
          durationMs: durationMs,
          fileSize: AnvilFileIO.fileSize(url),
          mediaStartMs: runningMs,
          endedAt: 0,
          wasInterrupted: followedByDiscontinuity,
          sha256: (try? AnvilFileIO.sha256Hex(url)) ?? ""))
      runningMs += durationMs
    }
    return segments
  }

  /// Every unsealed, inactive recording folder directly under `outputDirectory`.
  static func discover(outputDirectory: URL) throws -> [RecoveredRecording] {
    let fileManager = FileManager.default
    var isDirectory: ObjCBool = false
    guard fileManager.fileExists(atPath: outputDirectory.path, isDirectory: &isDirectory), isDirectory.boolValue
    else { return [] }
    var recovered: [RecoveredRecording] = []
    for name in try fileManager.contentsOfDirectory(atPath: outputDirectory.path).sorted() {
      let folder = outputDirectory.appendingPathComponent(name, isDirectory: true)
      var isFolder: ObjCBool = false
      guard fileManager.fileExists(atPath: folder.path, isDirectory: &isFolder), isFolder.boolValue else { continue }
      if AnvilActiveRecordings.contains(folder) { continue }
      // One unreadable folder must not hide the others.
      guard let result = try? repair(folder: folder), !result.manifest.sealed else { continue }
      recovered.append(
        RecoveredRecording(
          recordingId: name,
          folderPath: folder.path,
          manifestPath: folder.appendingPathComponent(AnvilPaths.manifestName).path,
          segments: result.segments,
          totalDurationMs: result.totalDurationMs,
          wasInterrupted: result.manifest.trailingDiscontinuity))
    }
    return recovered
  }
}
