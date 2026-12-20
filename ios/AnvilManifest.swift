import Foundation

/// The content of `manifest.m3u8`: an HLS media playlist that doubles as the journal
/// of the recording.
struct AnvilManifest {
  struct Entry {
    var filename: String
    var durationSeconds: Double
    /// A `#EXT-X-DISCONTINUITY` stands before this entry.
    var discontinuityBefore: Bool
    /// File name of the initialization segment (`#EXT-X-MAP`) this entry needs, or
    /// nil for MPEG-TS segments.
    var map: String?
  }

  /// What the encoder produced, kept in a comment line so that recovery can describe
  /// segments without opening them.
  struct Format: Equatable {
    var width = 0
    var height = 0
    var fps = 0
    var hasAudio = false
  }

  var entries: [Entry] = []
  /// A `#EXT-X-DISCONTINUITY` stands after the last entry: capture stopped (pause or
  /// interruption) and nothing was recorded since.
  var trailingDiscontinuity = false
  var sealed = false
  var targetDurationSeconds = 1
  var format = Format()

  private static let formatPrefix = "#ANVIL-FORMAT:"

  /// Parses manifest text. Unknown lines are ignored.
  static func parse(_ text: String) -> AnvilManifest {
    var manifest = AnvilManifest()
    var pendingDuration: Double?
    var pendingDiscontinuity = false
    var currentMap: String?
    for rawLine in text.split(whereSeparator: { $0 == "\n" || $0 == "\r" }) {
      let line = rawLine.trimmingCharacters(in: .whitespaces)
      if line.isEmpty { continue }
      if line.hasPrefix("#EXTINF:") {
        let value = line.dropFirst("#EXTINF:".count).split(separator: ",", omittingEmptySubsequences: false).first ?? ""
        pendingDuration = Double(value.trimmingCharacters(in: .whitespaces))
      } else if line == "#EXT-X-DISCONTINUITY" {
        pendingDiscontinuity = true
      } else if line == "#EXT-X-ENDLIST" {
        manifest.sealed = true
      } else if line.hasPrefix("#EXT-X-TARGETDURATION:") {
        manifest.targetDurationSeconds = Int(line.dropFirst("#EXT-X-TARGETDURATION:".count)) ?? 1
      } else if line.hasPrefix("#EXT-X-MAP:") {
        currentMap = quotedValue(of: "URI", in: line)
      } else if line.hasPrefix(formatPrefix) {
        manifest.format = parseFormat(String(line.dropFirst(formatPrefix.count)))
      } else if line.hasPrefix("#") {
        continue
      } else if let duration = pendingDuration {
        manifest.entries.append(
          Entry(filename: line, durationSeconds: duration, discontinuityBefore: pendingDiscontinuity, map: currentMap))
        pendingDuration = nil
        pendingDiscontinuity = false
      }
    }
    manifest.trailingDiscontinuity = pendingDiscontinuity
    return manifest
  }

  private static func quotedValue(of key: String, in line: String) -> String? {
    guard let start = line.range(of: key + "=\"") else { return nil }
    let rest = line[start.upperBound...]
    guard let end = rest.firstIndex(of: "\"") else { return nil }
    return String(rest[..<end])
  }

  private static func parseFormat(_ text: String) -> Format {
    var format = Format()
    for pair in text.split(separator: ",") {
      let keyValue = pair.split(separator: "=", omittingEmptySubsequences: false)
      guard keyValue.count == 2, let value = Int(keyValue[1]) else { continue }
      switch keyValue[0] {
      case "WIDTH": format.width = value
      case "HEIGHT": format.height = value
      case "FPS": format.fps = value
      case "AUDIO": format.hasAudio = value != 0
      default: break
      }
    }
    return format
  }

  /// Reads and parses the manifest, or returns nil when the file does not exist.
  static func read(from url: URL) throws -> AnvilManifest? {
    guard FileManager.default.fileExists(atPath: url.path) else { return nil }
    let data = try Data(contentsOf: url)
    return parse(String(decoding: data, as: UTF8.self))
  }

  func render() -> String {
    let longest = entries.map { $0.durationSeconds }.max() ?? 0
    let target = max(targetDurationSeconds, Int(longest.rounded(.up)), 1)
    // EXT-X-MAP in a media playlist needs protocol version 6 or later.
    let usesMap = entries.contains { $0.map != nil }
    var lines = [
      "#EXTM3U",
      "#EXT-X-VERSION:\(usesMap ? 7 : 3)",
      "#EXT-X-TARGETDURATION:\(target)",
      "#EXT-X-MEDIA-SEQUENCE:0",
      "#EXT-X-PLAYLIST-TYPE:\(sealed ? "VOD" : "EVENT")",
      "#EXT-X-INDEPENDENT-SEGMENTS",
      Self.formatPrefix
        + "WIDTH=\(format.width),HEIGHT=\(format.height),FPS=\(format.fps),AUDIO=\(format.hasAudio ? 1 : 0)",
    ]
    var currentMap: String?
    for entry in entries {
      if entry.discontinuityBefore { lines.append("#EXT-X-DISCONTINUITY") }
      if let map = entry.map, map != currentMap {
        lines.append("#EXT-X-MAP:URI=\"\(map)\"")
        currentMap = map
      }
      // String(format:) without a locale always uses "." as the decimal separator.
      lines.append("#EXTINF:" + String(format: "%.3f", entry.durationSeconds) + ",")
      lines.append(entry.filename)
    }
    if sealed {
      lines.append("#EXT-X-ENDLIST")
    } else if trailingDiscontinuity {
      lines.append("#EXT-X-DISCONTINUITY")
    }
    return lines.joined(separator: "\n") + "\n"
  }

  /// Writes the manifest atomically and removes its upload sentinel, because the
  /// uploaded copy is now out of date.
  func write(to url: URL) throws {
    try AnvilFileIO.writeAtomically(Data(render().utf8), to: url)
    let sentinel = url.deletingLastPathComponent()
      .appendingPathComponent(url.lastPathComponent + AnvilPaths.uploadedSuffix)
    try? FileManager.default.removeItem(at: sentinel)
  }
}
