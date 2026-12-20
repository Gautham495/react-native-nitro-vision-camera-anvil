import Foundation

enum RecorderConfigValidator {
  static func validate(_ config: RecorderConfig) throws {
    _ = try AnvilPaths.directoryURL(config.outputDirectory)
    try AnvilPaths.validateComponent(config.recordingId, what: "recordingId")
    let duration = config.segmentDurationMs
    guard duration.isFinite, duration >= 1000, duration <= 60_000, duration.truncatingRemainder(dividingBy: 1000) == 0
    else {
      throw VisionCameraAnvilError(.state, "segmentDurationMs must be a multiple of 1000 between 1000 and 60000")
    }
    guard config.storageWarningBytes.isFinite, config.storageWarningBytes >= 0 else {
      throw VisionCameraAnvilError(.state, "storageWarningBytes must be 0 or greater")
    }
  }
}
