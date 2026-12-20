import AVFoundation
import CoreMedia
import Foundation
import NitroModules
import VisionCamera

/// The camera output Anvil records from.
///
/// For Vision Camera it is an ordinary custom output (`NativeCameraOutput`) wrapping an
/// `AVCaptureVideoDataOutput`. For Anvil and for other native libraries it is an
/// `AnvilCaptureSource`: it fans camera frames and microphone buffers out to consumers.
final class HybridAnvilCameraOutput: HybridCameraOutputSpec, NativeCameraOutput, AnvilCaptureSource {
  // MARK: - Vision Camera

  let output = AVCaptureVideoDataOutput()
  let requiresAudioInput = false
  let requiresDepthFormat = false
  let mediaType: MediaType = .video
  let streamType: StreamType = .video

  var outputOrientation: CameraOrientation = .up {
    didSet { applyOrientation() }
  }

  var currentResolution: Size? {
    return output.connection(with: .video)?.inputStreamResolution
  }

  var targetResolution: ResolutionRule {
    // Vision Camera states resolutions with the short side first (1080 x 1920).
    return .closestTo(Size(width: min(targetWidth, targetHeight), height: max(targetWidth, targetHeight)))
  }

  // MARK: - Options

  let frameRate: Int
  let isAudioEnabled: Bool
  let videoBitRate: Int
  let audioBitRate: Int
  let videoCodec: AVVideoCodecType
  private let targetWidth: Double
  private let targetHeight: Double

  // MARK: - State

  private let videoQueue = DispatchQueue(label: "com.margelo.nitro.visioncameraanvil.video", qos: .userInitiated)
  private let lock = NSLock()
  private var consumers: [any AnvilSampleConsumer] = []
  private var audioCapture: AnvilAudioCapture?
  private var audioFailed = false
  private var videoDelegate: VideoDelegate?

  init(options: AnvilOutputOptions) {
    self.targetWidth = options.targetWidth ?? 1920
    self.targetHeight = options.targetHeight ?? 1080
    self.frameRate = Int(options.frameRate ?? 30)
    self.videoBitRate = Int(options.videoBitRate ?? 6_000_000)
    self.audioBitRate = Int(options.audioBitRate ?? 128_000)
    self.isAudioEnabled = options.enableAudio ?? true
    self.videoCodec = (options.videoCodec ?? .h264) == .hevc ? .hevc : .h264
    super.init()

    let delegate = VideoDelegate { [weak self] buffer in
      self?.fanOutVideo(buffer)
    }
    videoDelegate = delegate
    output.setSampleBufferDelegate(delegate, queue: videoQueue)
    // Empty settings mean the camera's native pixel format, which the encoder takes
    // without a conversion.
    output.videoSettings = [:]
    // A recording must not silently lose frames when the encoder is briefly slow.
    output.alwaysDiscardsLateVideoFrames = false
    // Keep the resolution Vision Camera negotiated.
    output.automaticallyConfiguresOutputBufferDimensions = false
  }

  func configure(config: OutputConfiguration) {
    applyOrientation()
  }

  /// Rotates the buffers so the encoded video is upright for the given orientation.
  private func applyOrientation() {
    guard let connection = output.connection(with: .video), connection.isVideoOrientationSupported else { return }
    switch outputOrientation {
    case .up: connection.videoOrientation = .portrait
    case .down: connection.videoOrientation = .portraitUpsideDown
    case .left: connection.videoOrientation = .landscapeRight
    case .right: connection.videoOrientation = .landscapeLeft
    @unknown default: connection.videoOrientation = .portrait
    }
  }

  // MARK: - AnvilCaptureSource

  func addConsumer(_ consumer: any AnvilSampleConsumer) {
    lock.lock()
    if !consumers.contains(where: { $0 === consumer }) {
      consumers.append(consumer)
    }
    lock.unlock()
    updateAudioCapture()
  }

  func removeConsumer(_ consumer: any AnvilSampleConsumer) {
    lock.lock()
    consumers.removeAll { $0 === consumer }
    lock.unlock()
    updateAudioCapture()
  }

  func replaceConsumer(_ old: any AnvilSampleConsumer, with new: any AnvilSampleConsumer) {
    lock.lock()
    if let position = consumers.firstIndex(where: { $0 === old }) {
      consumers[position] = new
    } else {
      consumers.append(new)
    }
    lock.unlock()
    updateAudioCapture()
  }

  func recommendedVideoSettings(fileType: AVFileType) -> [String: Any]? {
    guard output.connection(with: .video) != nil else { return nil }
    let forCodec =
      output.recommendedVideoSettings(forVideoCodecType: videoCodec, assetWriterOutputFileType: fileType)
      as? [String: Any]
    let general = output.recommendedVideoSettingsForAssetWriter(writingTo: fileType) as? [String: Any]
    guard var settings = forCodec ?? general else { return nil }
    var compression = settings[AVVideoCompressionPropertiesKey] as? [String: Any] ?? [:]
    compression[AVVideoAverageBitRateKey] = videoBitRate
    compression[AVVideoExpectedSourceFrameRateKey] = frameRate
    settings[AVVideoCompressionPropertiesKey] = compression
    return settings
  }

  func recommendedAudioSettings(fileType: AVFileType) -> [String: Any]? {
    guard isAudioEnabled, let capture = makeAudioCaptureIfNeeded() else { return nil }
    // The system's recommendation is only a starting point. Before the audio session
    // has run it can hold values `AVAssetWriterInput` rejects by raising an Objective-C
    // exception, which Swift cannot catch. So the settings are rebuilt from checked values.
    let recommended =
      capture.output.recommendedAudioSettingsForAssetWriter(writingTo: fileType) as? [String: Any] ?? [:]

    let aacSampleRates: [Double] = [8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000]
    var sampleRate = (recommended[AVSampleRateKey] as? NSNumber)?.doubleValue ?? 0
    if !aacSampleRates.contains(sampleRate) { sampleRate = 44_100 }

    var channels = (recommended[AVNumberOfChannelsKey] as? NSNumber)?.intValue ?? 0
    if channels < 1 || channels > 2 { channels = 1 }

    var settings: [String: Any] = [
      AVFormatIDKey: kAudioFormatMPEG4AAC,
      AVSampleRateKey: sampleRate,
      AVNumberOfChannelsKey: channels,
    ]
    // AAC accepts only certain bit rates for a given sample rate and channel count.
    // Ask the encoder which, and take the closest one at or below the requested rate.
    if let bitRate = Self.applicableAACBitRate(requested: audioBitRate, sampleRate: sampleRate, channels: channels) {
      settings[AVEncoderBitRateKey] = bitRate
    }
    return settings
  }

  private static func applicableAACBitRate(requested: Int, sampleRate: Double, channels: Int) -> Int? {
    guard
      let pcm = AVAudioFormat(standardFormatWithSampleRate: sampleRate, channels: AVAudioChannelCount(channels))
    else { return nil }
    var description = AudioStreamBasicDescription(
      mSampleRate: sampleRate,
      mFormatID: kAudioFormatMPEG4AAC,
      mFormatFlags: 0,
      mBytesPerPacket: 0,
      mFramesPerPacket: 1024,
      mBytesPerFrame: 0,
      mChannelsPerFrame: UInt32(channels),
      mBitsPerChannel: 0,
      mReserved: 0)
    guard
      let aac = AVAudioFormat(streamDescription: &description),
      let converter = AVAudioConverter(from: pcm, to: aac)
    else { return nil }
    let rates = (converter.applicableEncodeBitRates ?? []).map { $0.intValue }.sorted()
    guard !rates.isEmpty else { return nil }
    return rates.last(where: { $0 <= requested }) ?? rates.first
  }

  var recommendedMovieTimeScale: CMTimeScale? {
    if #available(iOS 26.0, *) {
      return output.recommendedMediaTimeScaleForAssetWriter
    }
    return nil
  }

  // MARK: - Fan-out

  private func snapshot() -> [any AnvilSampleConsumer] {
    lock.lock()
    defer { lock.unlock() }
    return consumers
  }

  private func fanOutVideo(_ buffer: CMSampleBuffer) {
    for consumer in snapshot() {
      consumer.anvilCapture(didOutputVideo: buffer)
    }
  }

  private func fanOutAudio(_ buffer: CMSampleBuffer) {
    guard let retimed = convertToVideoClock(buffer) else { return }
    for consumer in snapshot() where consumer.wantsAudio {
      consumer.anvilCapture(didOutputAudio: retimed)
    }
  }

  /// The audio session and the camera session each stamp buffers on their own clock.
  /// This moves the audio timestamp onto the camera's clock, so both tracks share one
  /// timeline. When the clocks are the same, the conversion changes nothing.
  private func convertToVideoClock(_ buffer: CMSampleBuffer) -> CMSampleBuffer? {
    guard let audioClock = audioCapture?.clock else { return buffer }
    let videoClock =
      output.connection(with: .video)?.inputPorts.first?.clock ?? CMClockGetHostTimeClock()
    if CFEqual(audioClock, videoClock) { return buffer }
    let original = CMSampleBufferGetPresentationTimeStamp(buffer)
    let converted = CMSyncConvertTime(original, from: audioClock, to: videoClock)
    guard converted.isValid, converted != original else { return buffer }
    // Keep the per-sample duration of the original and change only the start time.
    var timing = CMSampleTimingInfo()
    guard CMSampleBufferGetSampleTimingInfo(buffer, at: 0, timingInfoOut: &timing) == noErr else { return buffer }
    timing.presentationTimeStamp = converted
    timing.decodeTimeStamp = .invalid
    var copy: CMSampleBuffer?
    let status = CMSampleBufferCreateCopyWithNewTiming(
      allocator: kCFAllocatorDefault, sampleBuffer: buffer, sampleTimingEntryCount: 1,
      sampleTimingArray: &timing, sampleBufferOut: &copy)
    return status == noErr ? copy : nil
  }

  // MARK: - Audio

  private func makeAudioCaptureIfNeeded() -> AnvilAudioCapture? {
    lock.lock()
    defer { lock.unlock() }
    if let audioCapture { return audioCapture }
    if audioFailed { return nil }
    let capture = AnvilAudioCapture()
    do {
      try capture.configure()
    } catch {
      // No microphone or no permission: record video only.
      audioFailed = true
      return nil
    }
    capture.onBuffer = { [weak self] buffer in
      self?.fanOutAudio(buffer)
    }
    audioCapture = capture
    return capture
  }

  /// Runs the microphone exactly while a consumer wants audio.
  private func updateAudioCapture() {
    guard isAudioEnabled else { return }
    let wanted = snapshot().contains { $0.wantsAudio }
    if wanted {
      makeAudioCaptureIfNeeded()?.start()
    } else {
      lock.lock()
      let capture = audioCapture
      lock.unlock()
      capture?.stop()
    }
  }

  private final class VideoDelegate: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    private let onBuffer: (CMSampleBuffer) -> Void

    init(onBuffer: @escaping (CMSampleBuffer) -> Void) {
      self.onBuffer = onBuffer
    }

    func captureOutput(
      _ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection
    ) {
      onBuffer(sampleBuffer)
    }
  }
}