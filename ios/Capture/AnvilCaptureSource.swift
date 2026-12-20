import AVFoundation
import CoreMedia
import Foundation

/// Receives the raw camera frames and microphone buffers of an Anvil output.
///
/// This is the extension point other native libraries build on. Anvil's own recorder
/// is one consumer; `react-native-nitro-media-live-stream` adds another one that feeds
/// HaishinKit. Every consumer encodes for itself.
///
/// Both methods are called on capture queues, never on the main thread. Return
/// quickly: hand the buffer to your own queue if the work is not trivial.
public protocol AnvilSampleConsumer: AnyObject {
  /// Return true to make the output run the microphone while this consumer is added.
  var wantsAudio: Bool { get }

  /// A camera frame. Its timestamp is on the camera session's clock.
  func anvilCapture(didOutputVideo sampleBuffer: CMSampleBuffer)

  /// A microphone buffer (linear PCM). Its timestamp was converted to the camera
  /// clock, so it can be compared with video timestamps directly.
  func anvilCapture(didOutputAudio sampleBuffer: CMSampleBuffer)
}

/// What an Anvil camera output offers to consumers. Cast the `CameraOutput` you get
/// from JS to this protocol: `output as? any AnvilCaptureSource`.
public protocol AnvilCaptureSource: AnyObject {
  /// Adds a consumer. It starts receiving frames with the next frame.
  func addConsumer(_ consumer: any AnvilSampleConsumer)

  func removeConsumer(_ consumer: any AnvilSampleConsumer)

  /// Swaps one consumer for another between two frames, so that every frame goes to
  /// exactly one of them.
  func replaceConsumer(_ old: any AnvilSampleConsumer, with new: any AnvilSampleConsumer)

  /// Frame rate the output was created with.
  var frameRate: Int { get }

  /// `true` when the output was created with audio enabled.
  var isAudioEnabled: Bool { get }

  /// Encoder settings for an `AVAssetWriterInput` that fit the frames this output
  /// delivers, or nil while the output is not connected to a camera.
  func recommendedVideoSettings(fileType: AVFileType) -> [String: Any]?

  /// Encoder settings for an AAC `AVAssetWriterInput`, or nil when audio is disabled
  /// or the microphone is unavailable.
  func recommendedAudioSettings(fileType: AVFileType) -> [String: Any]?

  /// Movie timescale that avoids rounding of video timestamps, when the system
  /// provides one (iOS 26 and later).
  var recommendedMovieTimeScale: CMTimeScale? { get }
}
