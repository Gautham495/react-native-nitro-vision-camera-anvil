import Foundation

/// File names and path rules of a recording folder.
///
/// - Media segment: `00012-6006.m4s` (index, then length in milliseconds). The length
///   is part of the name so that a finished segment the manifest does not list yet
///   can be journaled after a crash without parsing the file.
/// - Initialization segment: `init-00012.mp4`, where the number is the index of the
///   first media segment that uses it.
enum AnvilPaths {
  static let manifestName = "manifest.m3u8"
  static let uploadedSuffix = ".uploaded"
  static let tempSuffix = ".tmp"
  static let segmentExtension = "m4s"

  struct SegmentName {
    let index: Int
    let durationMs: Int
  }

  /// Accepts an absolute path or a `file://` URL.
  static func directoryURL(_ value: String) throws -> URL {
    return try url(value, what: "outputDirectory", isDirectory: true)
  }

  /// Accepts an absolute path or a `file://` URL of a file.
  static func fileURL(_ value: String) throws -> URL {
    return try url(value, what: "path", isDirectory: false)
  }

  private static func url(_ value: String, what: String, isDirectory: Bool) throws -> URL {
    if value.hasPrefix("file://") {
      guard let url = URL(string: value), url.isFileURL, !url.path.isEmpty else {
        throw VisionCameraAnvilError(.state, "\(what) is not a valid file URL")
      }
      return url.standardizedFileURL
    }
    guard value.hasPrefix("/") else {
      throw VisionCameraAnvilError(.state, "\(what) must be an absolute path or a file:// URL")
    }
    return URL(fileURLWithPath: value, isDirectory: isDirectory).standardizedFileURL
  }

  /// A recording id or a file name must be exactly one path component.
  static func validateComponent(_ value: String, what: String) throws {
    if value.isEmpty || value == "." || value == ".." || value.contains("/") || value.contains("\\")
      || value.contains("\0")
    {
      throw VisionCameraAnvilError(.state, "\(what) must be a single path component, got '\(value)'")
    }
  }

  static func folderURL(outputDirectory: String, recordingId: String) throws -> URL {
    try validateComponent(recordingId, what: "recordingId")
    return try directoryURL(outputDirectory).appendingPathComponent(recordingId, isDirectory: true)
  }

  // String(format:) with %d never localizes digits.
  static func segmentName(index: Int, durationMs: Int) -> String {
    return String(format: "%05d-%d.", index, durationMs) + segmentExtension
  }

  static func initName(firstSegmentIndex: Int) -> String {
    return String(format: "init-%05d.mp4", firstSegmentIndex)
  }

  /// Parses `00012-6006.m4s` (or `.ts`). Returns nil for any other name.
  static func parseSegmentName(_ filename: String) -> SegmentName? {
    let dot = filename.split(separator: ".", omittingEmptySubsequences: false)
    guard dot.count == 2, dot[1] == "m4s" || dot[1] == "ts" else { return nil }
    let parts = dot[0].split(separator: "-", omittingEmptySubsequences: false)
    guard parts.count == 2, let index = number(parts[0]), let duration = number(parts[1]) else { return nil }
    return SegmentName(index: index, durationMs: duration)
  }

  /// Parses `init-00012.mp4` and returns 12. Returns nil for any other name.
  static func parseInitName(_ filename: String) -> Int? {
    guard filename.hasPrefix("init-"), filename.hasSuffix(".mp4") else { return nil }
    return number(filename.dropFirst(5).dropLast(4))
  }

  private static func number(_ text: Substring) -> Int? {
    guard !text.isEmpty, text.count <= 9, text.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
    return Int(text)
  }
}
