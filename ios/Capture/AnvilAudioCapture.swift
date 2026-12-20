import AVFoundation
import CoreMedia
import Foundation

/// Captures the microphone in its own `AVCaptureSession`.
///
/// Vision Camera connects a microphone only to outputs that can take audio, and a
/// video data output cannot. Vision Camera's own persistent recorder solves that the
/// same way: a second capture session just for audio.
final class AnvilAudioCapture: NSObject, AVCaptureAudioDataOutputSampleBufferDelegate {
  let session = AVCaptureSession()
  let output = AVCaptureAudioDataOutput()
  private let queue = DispatchQueue(label: "com.margelo.nitro.nitrovisioncameraanvil.audio", qos: .userInitiated)
  private var isRunning = false

  /// Called on the audio queue with the buffer as the microphone delivered it.
  var onBuffer: ((CMSampleBuffer) -> Void)?

  override init() {
    super.init()
  }

  /// Adds the default microphone. Throws when there is none or it cannot be used
  /// (for example because permission is missing).
  func configure() throws {
    guard let microphone = AVCaptureDevice.default(for: .audio) else {
      throw VisionCameraAnvilError(.camera, "no microphone is available")
    }
    let input = try AVCaptureDeviceInput(device: microphone)
    session.beginConfiguration()
    defer { session.commitConfiguration() }
    guard session.canAddInput(input), session.canAddOutput(output) else {
      throw VisionCameraAnvilError(.camera, "the microphone cannot be added to a capture session")
    }
    session.addInput(input)
    session.addOutput(output)
    output.setSampleBufferDelegate(self, queue: queue)
  }

  /// The clock the audio buffers are stamped on.
  var clock: CMClock? {
    if #available(iOS 15.4, *) {
      return session.synchronizationClock
    } else {
      return session.masterClock
    }
  }

  func start() {
    queue.async {
      guard !self.isRunning else { return }
      self.isRunning = true
      self.session.startRunning()
    }
  }

  func stop() {
    queue.async {
      guard self.isRunning else { return }
      self.isRunning = false
      self.session.stopRunning()
    }
  }

  func captureOutput(
    _ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection
  ) {
    onBuffer?(sampleBuffer)
  }
}
