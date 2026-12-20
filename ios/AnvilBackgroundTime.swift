import Foundation
#if canImport(UIKit)
import UIKit
#endif

/// A `UIApplication` background-task assertion that always gets released.
///
/// The camera stops when the app leaves the foreground, and that is exactly when the
/// encoder still has to flush its last segment and the manifest has to be rewritten.
/// iOS may suspend the app before that finishes. Holding an assertion gives the flush
/// the time it needs.
///
/// `AVAssetWriter` finishes asynchronously, so this is a token: `begin`, then `end()`
/// from the completion handler. If iOS runs out of patience first, the expiration
/// handler ends the assertion itself, so it can never leak.
///
/// Safe to call from any queue. Does nothing in app extensions.
///
/// Same approach as react-native-nitro-audio-anvil 3.0.
enum AnvilBackgroundTime {
  static func begin(_ name: String) -> Token {
    return Token(name: name)
  }

  final class Token {
    #if canImport(UIKit)
    private let lock = NSLock()
    private var identifier: UIBackgroundTaskIdentifier = .invalid
    #endif

    fileprivate init(name: String) {
      #if canImport(UIKit)
      guard let application = AnvilBackgroundTime.application else { return }
      // Held across begin, so an expiration handler that fires straight away waits for
      // the identifier to be stored and then ends this assertion.
      lock.lock()
      identifier = application.beginBackgroundTask(withName: name) { [weak self] in
        self?.end()
      }
      lock.unlock()
      #endif
    }

    /// Releases the assertion. Safe to call more than once.
    func end() {
      #if canImport(UIKit)
      lock.lock()
      let id = identifier
      identifier = .invalid
      lock.unlock()
      guard id != .invalid, let application = AnvilBackgroundTime.application else { return }
      application.endBackgroundTask(id)
      #endif
    }
  }

  #if canImport(UIKit)
  /// `UIApplication.shared` does not exist in app extensions. Resolving it dynamically
  /// lets the pod link there too.
  fileprivate static let application: UIApplication? = {
    guard !Bundle.main.bundlePath.hasSuffix(".appex") else { return nil }
    let selector = NSSelectorFromString("sharedApplication")
    guard UIApplication.responds(to: selector) else { return nil }
    return UIApplication.perform(selector)?.takeUnretainedValue() as? UIApplication
  }()
  #endif
}
