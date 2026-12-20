import AVFoundation
import Foundation

/// Joins the segments of a recording into one MP4 file without re-encoding.
///
/// Segments are fragmented MP4. Each run of consecutive segments that share an
/// initialization segment is first glued together byte for byte (initialization
/// segment, then its media segments), which gives a valid fragmented MP4 file per run.
/// The runs are then placed back to back in a composition and exported with the
/// passthrough preset, which also turns the result into an ordinary MP4.
enum AnvilConcatenator {
  static func concatenate(folder: URL, output: URL) async throws -> String {
    let manifestURL = folder.appendingPathComponent(AnvilPaths.manifestName)
    guard let manifest = try AnvilManifest.read(from: manifestURL) else {
      throw VisionCameraAnvilError(.state, "\(folder.lastPathComponent) has no manifest")
    }
    guard !manifest.entries.isEmpty else {
      throw VisionCameraAnvilError(.state, "\(folder.lastPathComponent) has no segments")
    }
    guard output.pathExtension.lowercased() == "mp4" else {
      throw VisionCameraAnvilError(.state, "outputPath must end in .mp4")
    }

    // Group consecutive entries by initialization segment.
    var runs: [(map: String, files: [String])] = []
    for entry in manifest.entries {
      try AnvilPaths.validateComponent(entry.filename, what: "manifest entry")
      guard let map = entry.map else {
        throw VisionCameraAnvilError(.state, "\(entry.filename) has no initialization segment")
      }
      try AnvilPaths.validateComponent(map, what: "initialization segment")
      if let last = runs.last, last.map == map {
        runs[runs.count - 1].files.append(entry.filename)
      } else {
        runs.append((map: map, files: [entry.filename]))
      }
    }

    let fileManager = FileManager.default
    let workDirectory = fileManager.temporaryDirectory
      .appendingPathComponent("anvil-concat-\(UUID().uuidString)", isDirectory: true)
    try fileManager.createDirectory(at: workDirectory, withIntermediateDirectories: true)
    defer { try? fileManager.removeItem(at: workDirectory) }

    // 1. One fragmented MP4 per run.
    var runFiles: [URL] = []
    for (position, run) in runs.enumerated() {
      let runURL = workDirectory.appendingPathComponent("run-\(position).mp4")
      guard fileManager.createFile(atPath: runURL.path, contents: nil) else {
        throw VisionCameraAnvilError(.io, "could not create a temporary file")
      }
      let handle = try FileHandle(forWritingTo: runURL)
      defer { try? handle.close() }
      for name in [run.map] + run.files {
        let input = try FileHandle(forReadingFrom: folder.appendingPathComponent(name))
        defer { try? input.close() }
        while true {
          let chunk = try input.read(upToCount: 1 << 20) ?? Data()
          if chunk.isEmpty { break }
          try handle.write(contentsOf: chunk)
        }
      }
      runFiles.append(runURL)
    }

    // 2. Put the runs back to back and export.
    let composition = AVMutableComposition()
    guard
      let videoTarget = composition.addMutableTrack(
        withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid)
    else {
      throw VisionCameraAnvilError(.io, "could not create the video track")
    }
    var audioTarget: AVMutableCompositionTrack?
    var cursor = CMTime.zero
    for (position, runURL) in runFiles.enumerated() {
      let asset = AVURLAsset(url: runURL, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
      guard let video = try await asset.loadTracks(withMediaType: .video).first else {
        throw VisionCameraAnvilError(.io, "run \(position) has no video track")
      }
      let videoRange = try await video.load(.timeRange)
      try videoTarget.insertTimeRange(videoRange, of: video, at: cursor)
      if position == 0 {
        videoTarget.preferredTransform = try await video.load(.preferredTransform)
      }
      if let audio = try await asset.loadTracks(withMediaType: .audio).first {
        if audioTarget == nil {
          audioTarget = composition.addMutableTrack(
            withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid)
        }
        let audioRange = try await audio.load(.timeRange)
        // Keep the audio's offset against the video inside the run.
        let offset = audioRange.start - videoRange.start
        try audioTarget?.insertTimeRange(audioRange, of: audio, at: cursor + offset)
      }
      cursor = cursor + videoRange.duration
    }

    guard
      let session = AVAssetExportSession(asset: composition, presetName: AVAssetExportPresetPassthrough)
    else {
      throw VisionCameraAnvilError(.io, "could not create the export session")
    }
    try fileManager.createDirectory(at: output.deletingLastPathComponent(), withIntermediateDirectories: true)
    let exported = workDirectory.appendingPathComponent("out.mp4")
    session.outputURL = exported
    session.outputFileType = .mp4
    session.shouldOptimizeForNetworkUse = true
    await session.export()
    guard session.status == .completed else {
      let reason = session.error?.localizedDescription ?? "status \(session.status.rawValue)"
      throw VisionCameraAnvilError(.io, "export failed: \(reason)")
    }
    if fileManager.fileExists(atPath: output.path) {
      _ = try fileManager.replaceItemAt(output, withItemAt: exported)
    } else {
      try fileManager.moveItem(at: exported, to: output)
    }
    return output.path
  }
}
