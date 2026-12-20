package com.margelo.nitro.nitrovisioncameraanvil

internal object RecorderConfigValidator {
  fun validate(config: RecorderConfig) {
    AnvilPaths.file(config.outputDirectory, "outputDirectory")
    AnvilPaths.validateComponent(config.recordingId, "recordingId")
    val duration = config.segmentDurationMs
    if (duration.isNaN() || duration < 1000.0 || duration > 60_000.0 || duration % 1000.0 != 0.0) {
      throw VisionCameraAnvilException(
        RecorderErrorCode.STATE,
        "segmentDurationMs must be a multiple of 1000 between 1000 and 60000",
      )
    }
    val threshold = config.storageWarningBytes
    if (threshold.isNaN() || threshold.isInfinite() || threshold < 0.0) {
      throw VisionCameraAnvilException(RecorderErrorCode.STATE, "storageWarningBytes must be 0 or greater")
    }
  }
}
