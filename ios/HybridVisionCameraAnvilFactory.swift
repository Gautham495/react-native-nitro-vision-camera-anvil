import AVFoundation
import Foundation
import NitroModules
import VisionCamera

/// Autolinked root object, exported to JS as `VisionCameraAnvil`.
final class HybridVisionCameraAnvilFactory: HybridVisionCameraAnvilFactorySpec {
  private static let queue = DispatchQueue(label: "com.margelo.nitro.visioncameraanvil.factory")

  var defaultOutputDirectory: String {
    let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
    return documents.appendingPathComponent("anvil-recordings", isDirectory: true).path
  }

  func createOutput(options: AnvilOutputOptions) throws -> any HybridCameraOutputSpec {
    if let width = options.targetWidth, let height = options.targetHeight {
      guard width >= 16, height >= 16, width.isFinite, height.isFinite else {
        throw VisionCameraAnvilError(.state, "targetWidth and targetHeight must be at least 16")
      }
    }
    if let frameRate = options.frameRate {
      guard frameRate >= 1, frameRate <= 240 else {
        throw VisionCameraAnvilError(.state, "frameRate must be between 1 and 240")
      }
    }
    return HybridAnvilCameraOutput(options: options)
  }

  func createRecorder(output: any HybridCameraOutputSpec, config: RecorderConfig) throws
    -> Promise<any HybridVisionCameraAnvilRecorderSpec>
  {
    return Promise.parallel(Self.queue) { () throws -> any HybridVisionCameraAnvilRecorderSpec in
      guard let source = output as? any AnvilCaptureSource else {
        throw VisionCameraAnvilError(.state, "output must come from VisionCameraAnvil.createOutput()")
      }
      try RecorderConfigValidator.validate(config)
      let folder = try AnvilPaths.folderURL(
        outputDirectory: config.outputDirectory, recordingId: config.recordingId)
      let manifestURL = folder.appendingPathComponent(AnvilPaths.manifestName)
      let resume = config.resume ?? false
      let targetSeconds = Int((config.segmentDurationMs / 1000).rounded(.up))

      guard AnvilActiveRecordings.claim(folder) else {
        throw VisionCameraAnvilError(.state, "\(config.recordingId) is in use by another recorder")
      }
      do {
        var manifest = AnvilManifest()
        manifest.targetDurationSeconds = targetSeconds
        var segments: [RecordingSegment] = []
        var nextIndex = 0
        var mediaMs: Double = 0

        if resume {
          guard let repaired = try AnvilFolderRepair.repair(folder: folder) else {
            throw VisionCameraAnvilError(.state, "\(config.recordingId) has no manifest to resume from")
          }
          guard !repaired.manifest.sealed else {
            throw VisionCameraAnvilError(.state, "\(config.recordingId) is sealed; use a new recordingId")
          }
          manifest = repaired.manifest
          manifest.targetDurationSeconds = max(manifest.targetDurationSeconds, targetSeconds)
          // New segments follow a gap in time, whatever the reason the old run ended.
          manifest.trailingDiscontinuity = !manifest.entries.isEmpty
          segments = repaired.segments
          nextIndex = repaired.highestIndex + 1
          mediaMs = repaired.totalDurationMs
        } else if FileManager.default.fileExists(atPath: manifestURL.path) {
          throw VisionCameraAnvilError(
            .state,
            "\(config.recordingId) already exists; pass resume: true, or call deleteRecording first")
        }

        return HybridVisionCameraAnvilRecorder(
          source: source,
          config: config,
          folder: folder,
          manifest: manifest,
          manifestOnDisk: resume,
          segments: segments,
          nextIndex: nextIndex,
          mediaMs: mediaMs)
      } catch {
        AnvilActiveRecordings.release(folder)
        throw error
      }
    }
  }

  func getCameraPermissionStatus() throws -> VisionCameraAnvilPermissionStatus {
    return Self.status(for: .video)
  }

  func getMicrophonePermissionStatus() throws -> VisionCameraAnvilPermissionStatus {
    return Self.status(for: .audio)
  }

  func getPermissionStatus() throws -> CombinedPermissionStatus {
    return CombinedPermissionStatus(camera: Self.status(for: .video), microphone: Self.status(for: .audio))
  }

  func requestCameraPermission() throws -> Promise<VisionCameraAnvilPermissionStatus> {
    return Self.request(.video, plistKey: "NSCameraUsageDescription")
  }

  func requestMicrophonePermission() throws -> Promise<VisionCameraAnvilPermissionStatus> {
    return Self.request(.audio, plistKey: "NSMicrophoneUsageDescription")
  }

  func discoverOrphanedRecordings(outputDirectory: String) throws -> Promise<[RecoveredRecording]> {
    return Promise.parallel(Self.queue) {
      try AnvilFolderRepair.discover(outputDirectory: try AnvilPaths.directoryURL(outputDirectory))
    }
  }

  func concatenate(outputDirectory: String, recordingId: String, outputPath: String) throws -> Promise<String> {
    return Promise.async {
      let folder = try AnvilPaths.folderURL(outputDirectory: outputDirectory, recordingId: recordingId)
      let output = try AnvilPaths.fileURL(outputPath)
      return try await AnvilConcatenator.concatenate(folder: folder, output: output)
    }
  }

  func deleteRecording(outputDirectory: String, recordingId: String) throws -> Promise<Bool> {
    return Promise.parallel(Self.queue) {
      let folder = try AnvilPaths.folderURL(outputDirectory: outputDirectory, recordingId: recordingId)
      guard !AnvilActiveRecordings.contains(folder) else {
        throw VisionCameraAnvilError(.state, "\(recordingId) is in use by a recorder; call stop() first")
      }
      guard FileManager.default.fileExists(atPath: folder.path) else { return false }
      try FileManager.default.removeItem(at: folder)
      return true
    }
  }

  func retryPendingUploads(outputDirectory: String) throws -> Promise<[PendingUpload]> {
    return Promise.parallel(Self.queue) {
      let root = try AnvilPaths.directoryURL(outputDirectory)
      let fileManager = FileManager.default
      guard fileManager.fileExists(atPath: root.path) else { return [] }
      var pending: [PendingUpload] = []
      for name in try fileManager.contentsOfDirectory(atPath: root.path).sorted() {
        let folder = root.appendingPathComponent(name, isDirectory: true)
        var isDirectory: ObjCBool = false
        guard fileManager.fileExists(atPath: folder.path, isDirectory: &isDirectory), isDirectory.boolValue
        else { continue }
        if let found = try? AnvilUploadSentinels.pending(folder: folder, recordingId: name) {
          pending.append(contentsOf: found)
        }
      }
      return pending
    }
  }

  func markSegmentUploaded(outputDirectory: String, recordingId: String, filename: String) throws
    -> Promise<Void>
  {
    return Promise.parallel(Self.queue) {
      let folder = try AnvilPaths.folderURL(outputDirectory: outputDirectory, recordingId: recordingId)
      try AnvilUploadSentinels.mark(folder: folder, filename: filename)
    }
  }

  // MARK: - Permissions

  private static func status(for mediaType: AVMediaType) -> VisionCameraAnvilPermissionStatus {
    switch AVCaptureDevice.authorizationStatus(for: mediaType) {
    case .authorized: return .granted
    case .notDetermined: return .undetermined
    case .denied, .restricted: return .denied
    @unknown default: return .denied
    }
  }

  private static func request(_ mediaType: AVMediaType, plistKey: String)
    -> Promise<VisionCameraAnvilPermissionStatus>
  {
    return Promise.async {
      // Requesting access without the usage string makes iOS kill the app.
      guard Bundle.main.object(forInfoDictionaryKey: plistKey) != nil else {
        throw VisionCameraAnvilError(.permission, "Info.plist has no \(plistKey) entry")
      }
      _ = await AVCaptureDevice.requestAccess(for: mediaType)
      return status(for: mediaType)
    }
  }
}