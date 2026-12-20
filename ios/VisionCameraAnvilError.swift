import Foundation

/// Error thrown by this library. `code` matches `RecorderErrorCode` in TypeScript.
struct VisionCameraAnvilError: Error, LocalizedError, CustomStringConvertible {
  let code: RecorderErrorCode
  let message: String

  init(_ code: RecorderErrorCode, _ message: String) {
    self.code = code
    self.message = message
  }

  var description: String { "[\(code.stringValue)] \(message)" }
  var errorDescription: String? { description }
}
