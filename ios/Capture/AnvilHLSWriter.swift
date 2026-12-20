import AVFoundation
import CoreMedia
import Foundation
import UniformTypeIdentifiers

/// One continuous encode that hands out HLS fragmented-MP4 segments.
///
/// `AVAssetWriter` in the Apple HLS profile encodes video and audio and calls its
/// delegate with an initialization segment once and then with one media segment per
/// interval. It forces a key frame at each boundary, so no frame is dropped between
/// segments. (WWDC 2020, session 10011.)
///
/// A writer is single-use: one writer is one uninterrupted stretch of recording.
final class AnvilHLSWriter: NSObject, AVAssetWriterDelegate, AnvilSampleConsumer {
  struct Configuration {
    var videoSettings: [String: Any]
    /// nil records video only.
    var audioSettings: [String: Any]?
    var segmentSeconds: Int
    var movieTimeScale: CMTimeScale?
  }

  /// The first frame was accepted. Carries the frame size.
  var onStarted: ((CMVideoDimensions) -> Void)?
  /// The initialization segment (file type and movie boxes). Delivered once, before
  /// the first media segment.
  var onInitializationSegment: ((Data) -> Void)?
  /// A media segment and its length in seconds.
  var onMediaSegment: ((Data, Double) -> Void)?
  /// The writer failed and will not produce anything more.
  var onFailure: ((Error) -> Void)?

  let wantsAudio: Bool

  private let configuration: Configuration
  private let queue = DispatchQueue(label: "com.margelo.nitro.visioncameraanvil.writer", qos: .userInitiated)

  // Owned by `queue`.
  private var writer: AVAssetWriter?
  private var videoInput: AVAssetWriterInput?
  private var audioInput: AVAssetWriterInput?
  private var startTime = CMTime.invalid
  private var isFinishing = false
  private var hasFailed = false

  private let lock = NSLock()
  private var lockedLastVideoAt: Date?

  init(configuration: Configuration) {
    self.configuration = configuration
    self.wantsAudio = configuration.audioSettings != nil
    super.init()
  }

  /// When the last camera frame arrived, or nil when none has arrived yet.
  var lastVideoFrameAt: Date? {
    lock.lock()
    defer { lock.unlock() }
    return lockedLastVideoAt
  }

  // MARK: - AnvilSampleConsumer

  func anvilCapture(didOutputVideo sampleBuffer: CMSampleBuffer) {
    lock.lock()
    lockedLastVideoAt = Date()
    lock.unlock()
    queue.async { self.appendVideo(sampleBuffer) }
  }

  func anvilCapture(didOutputAudio sampleBuffer: CMSampleBuffer) {
    queue.async { self.appendAudio(sampleBuffer) }
  }

  // MARK: - Writing (on `queue`)

  private func appendVideo(_ buffer: CMSampleBuffer) {
    guard !isFinishing, !hasFailed else { return }
    if writer == nil {
      startWriter(firstFrame: buffer)
    }
    guard let writer, let videoInput, writer.status == .writing else {
      checkForFailure()
      return
    }
    // A real-time input that is not ready means the encoder is behind. Dropping the
    // frame is the only option that does not stall capture.
    if videoInput.isReadyForMoreMediaData {
      if !videoInput.append(buffer) { checkForFailure() }
    }
  }

  private func appendAudio(_ buffer: CMSampleBuffer) {
    guard !isFinishing, !hasFailed, let writer, let audioInput, writer.status == .writing else { return }
    // Audio from before the first video frame has no place on the timeline.
    guard CMSampleBufferGetPresentationTimeStamp(buffer) >= startTime else { return }
    if audioInput.isReadyForMoreMediaData {
      if !audioInput.append(buffer) { checkForFailure() }
    }
  }

  private func startWriter(firstFrame: CMSampleBuffer) {
    guard let mp4 = UTType(AVFileType.mp4.rawValue) else {
      fail(VisionCameraAnvilError(.camera, "the MPEG-4 content type is unavailable"))
      return
    }
    let newWriter = AVAssetWriter(contentType: mp4)
    newWriter.outputFileTypeProfile = .mpeg4AppleHLS
    // HLS segment targets are whole seconds.
    newWriter.preferredOutputSegmentInterval = CMTime(seconds: Double(configuration.segmentSeconds), preferredTimescale: 1)
    let pts = CMSampleBufferGetPresentationTimeStamp(firstFrame)
    newWriter.initialSegmentStartTime = pts
    newWriter.delegate = self
    if let timescale = configuration.movieTimeScale {
      newWriter.movieTimeScale = timescale
    }

    // Same reason as for audio below: the initializer raises instead of throwing.
    guard newWriter.canApply(outputSettings: configuration.videoSettings, forMediaType: .video) else {
      fail(VisionCameraAnvilError(.camera, "the encoder does not accept the video settings"))
      return
    }
    let video = AVAssetWriterInput(mediaType: .video, outputSettings: configuration.videoSettings)
    video.expectsMediaDataInRealTime = true
    guard newWriter.canAdd(video) else {
      fail(VisionCameraAnvilError(.camera, "the encoder does not accept the video settings"))
      return
    }
    newWriter.add(video)

    var audio: AVAssetWriterInput?
    if let audioSettings = configuration.audioSettings {
      // `AVAssetWriterInput.init` raises an Objective-C exception for settings it does
      // not accept, and Swift cannot catch that. `canApply` answers the same question
      // without raising. When it says no, the recording continues without sound.
      if newWriter.canApply(outputSettings: audioSettings, forMediaType: .audio) {
        let input = AVAssetWriterInput(mediaType: .audio, outputSettings: audioSettings)
        input.expectsMediaDataInRealTime = true
        if newWriter.canAdd(input) {
          newWriter.add(input)
          audio = input
        }
      } else {
        NSLog("[VisionCameraAnvil] The encoder rejected the audio settings %@. Recording video only.", "\(audioSettings)")
      }
    }

    guard newWriter.startWriting() else {
      fail(newWriter.error ?? VisionCameraAnvilError(.camera, "the encoder could not start"))
      return
    }
    newWriter.startSession(atSourceTime: pts)
    writer = newWriter
    videoInput = video
    audioInput = audio
    startTime = pts

    var dimensions = CMVideoDimensions(width: 0, height: 0)
    if let format = CMSampleBufferGetFormatDescription(firstFrame) {
      dimensions = CMVideoFormatDescriptionGetDimensions(format)
    }
    onStarted?(dimensions)
  }

  private func checkForFailure() {
    guard let writer, writer.status == .failed else { return }
    fail(writer.error ?? VisionCameraAnvilError(.camera, "the encoder failed"))
  }

  private func fail(_ error: Error) {
    guard !hasFailed else { return }
    hasFailed = true
    onFailure?(error)
  }

  /// Flushes the encoder. The remaining media arrives as a last segment before
  /// `completion` is called. Safe to call when the writer never started or failed.
  func finish(completion: @escaping () -> Void) {
    queue.async {
      guard !self.isFinishing else {
        completion()
        return
      }
      self.isFinishing = true
      guard let writer = self.writer, writer.status == .writing else {
        completion()
        self.clearCallbacks()
        return
      }
      self.videoInput?.markAsFinished()
      self.audioInput?.markAsFinished()
      writer.finishWriting {
        completion()
        self.queue.async { self.clearCallbacks() }
      }
    }
  }

  /// The callbacks capture their owner. Dropping them once nothing more can arrive
  /// breaks that reference cycle.
  private func clearCallbacks() {
    onStarted = nil
    onInitializationSegment = nil
    onMediaSegment = nil
    onFailure = nil
  }

  // MARK: - AVAssetWriterDelegate

  func assetWriter(
    _ writer: AVAssetWriter, didOutputSegmentData segmentData: Data, segmentType: AVAssetSegmentType,
    segmentReport: AVAssetSegmentReport?
  ) {
    switch segmentType {
    case .initialization:
      onInitializationSegment?(segmentData)
    case .separable:
      // The report describes each track. The video track's length is the length of
      // the segment on the timeline.
      let reports = segmentReport?.trackReports ?? []
      let track = reports.first { $0.mediaType == .video } ?? reports.first
      var seconds = track?.duration.seconds ?? Double(configuration.segmentSeconds)
      if !seconds.isFinite || seconds <= 0 { seconds = Double(configuration.segmentSeconds) }
      onMediaSegment?(segmentData, seconds)
    @unknown default:
      break
    }
  }
}