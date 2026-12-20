import Foundation

/// Folders that belong to a live recorder in this process. Recovery, deletion and a
/// second recorder must stay away from them.
enum AnvilActiveRecordings {
  private static let lock = NSLock()
  private static var folders = Set<String>()

  /// Returns false when the folder is already claimed.
  static func claim(_ folder: URL) -> Bool {
    lock.lock()
    defer { lock.unlock() }
    return folders.insert(folder.standardizedFileURL.path).inserted
  }

  static func release(_ folder: URL) {
    lock.lock()
    folders.remove(folder.standardizedFileURL.path)
    lock.unlock()
  }

  static func contains(_ folder: URL) -> Bool {
    lock.lock()
    defer { lock.unlock() }
    return folders.contains(folder.standardizedFileURL.path)
  }
}
