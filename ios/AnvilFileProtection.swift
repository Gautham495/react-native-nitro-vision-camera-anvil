import Foundation

/// Data-protection class for everything Anvil writes.
///
/// Segments, initialization segments, the manifest and sentinels are closed files that a
/// different reader opens later: your upload code, a background `URLSession`, or
/// `retryPendingUploads` on the next launch. Under `NSFileProtectionComplete` or
/// `CompleteUnlessOpen` (the classes an app gets by enabling the Data Protection
/// capability, or by inheriting them from the folder chosen as `outputDirectory`) a
/// closed file cannot be opened while the phone is locked. The symptom is "uploads only
/// work while the phone is unlocked".
///
/// `completeUntilFirstUserAuthentication` keeps the data encrypted at rest until the
/// first unlock after boot and readable from then on, locked or not. It is the class
/// Apple recommends for files that are transferred in the background.
///
/// Same approach as react-native-nitro-audio-anvil 3.0.
enum AnvilFileProtection {
  static let attributes: [FileAttributeKey: Any] = [
    .protectionKey: FileProtectionType.completeUntilFirstUserAuthentication,
  ]

  /// Best effort: an attribute error is never a reason to lose a recording.
  static func apply(to url: URL) {
    try? FileManager.default.setAttributes(attributes, ofItemAtPath: url.path)
  }
}
