import AVFoundation
import CoreMedia
import CryptoKit
import Foundation
import NitroModules
import UIKit

/// One recording: a sequence of "runs". A run is one uninterrupted encode
/// (`AnvilHLSWriter`) attached to the camera output. Pause, interruption and
/// `rotateSegment()` end a run; resume starts the next one.
///
/// Threading:
/// - `queue` owns the state machine. JS calls, writer callbacks and timers hop onto it.
/// - `ioQueue` owns the manifest, the segment list and the segment numbering, does all
///   file work and emits every event. Being serial, it keeps files and events in order.
/// - `lock` guards the values the JS getters read.
final class HybridVisionCameraAnvilRecorder: HybridVisionCameraAnvilRecorderSpec {
  private final class Run {
    let writer: AnvilHLSWriter
    /// Owned by `queue`.
    var started = false
    /// Owned by `ioQueue`: the initialization segment until it is written to disk.
    var initData: Data?
    /// Owned by `ioQueue`: file name of the written initialization segment.
    var initName: String?
    /// Owned by `ioQueue`: the last segment this run produced.
    var lastSegment: RecordingSegment?

    init(writer: AnvilHLSWriter) {
      self.writer = writer
    }
  }

  private static let firstFrameTimeout: TimeInterval = 5
  private static let frameGapLimit: TimeInterval = 2

  // Immutable.
  private let source: any AnvilCaptureSource
  private let config: RecorderConfig
  private let folder: URL
  private let manifestURL: URL
  private let segmentSeconds: Int
  private let queue = DispatchQueue(label: "com.margelo.nitro.nitrovisioncameraanvil.recorder.state")
  private let ioQueue = DispatchQueue(label: "com.margelo.nitro.nitrovisioncameraanvil.recorder.io")

  // Owned by `queue`.
  private var run: Run?
  private var startPromise: Promise<Void>?
  private var stateBeforeStart = RecorderState.idle
  private var startTimeout: DispatchWorkItem?
  private var stopPromises: [Promise<[RecordingSegment]>] = []
  private var stopRequested = false
  private var interruptionOpen = false
  private var watchdog: DispatchSourceTimer?

  // Owned by `ioQueue`.
  private var manifest: AnvilManifest
  private var manifestOnDisk: Bool
  private var segments: [RecordingSegment]
  private var nextIndex: Int
  private var mediaMs: Double

  // Guarded by `lock`.
  private let lock = NSLock()
  private var lockedState = RecorderState.idle
  private var lockedFinishedMs: Double
  private var lockedOpenSince: Date?

  private let interruptionListeners = AnvilListeners<VisionCameraAnvilInterruptionEvent>()
  private let storageListeners = AnvilListeners<StorageWarningEvent>()
  private let segmentListeners = AnvilListeners<RecordingSegment>()
  private let manifestListeners = AnvilListeners<String>()
  private let errorListeners = AnvilListeners<RecorderError>()

  private var backgroundObserver: NSObjectProtocol?

  init(
    source: any AnvilCaptureSource,
    config: RecorderConfig,
    folder: URL,
    manifest: AnvilManifest,
    manifestOnDisk: Bool,
    segments: [RecordingSegment],
    nextIndex: Int,
    mediaMs: Double
  ) {
    self.source = source
    self.config = config
    self.folder = folder
    self.manifestURL = folder.appendingPathComponent(AnvilPaths.manifestName)
    self.segmentSeconds = max(1, Int((config.segmentDurationMs / 1000).rounded()))
    self.manifest = manifest
    self.manifestOnDisk = manifestOnDisk
    self.segments = segments
    self.nextIndex = nextIndex
    self.mediaMs = mediaMs
    self.lockedFinishedMs = mediaMs
    super.init()
    backgroundObserver = NotificationCenter.default.addObserver(
      forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: nil
    ) { [weak self] _ in
      guard let self = self else { return }
      self.queue.async { self.interrupt(message: "The app entered the background") }
    }
  }

  deinit {
    if let observer = backgroundObserver {
      NotificationCenter.default.removeObserver(observer)
    }
    watchdog?.cancel()
    AnvilActiveRecordings.release(folder)
  }

  // MARK: - Properties

  var recordingId: String { config.recordingId }
  var folderPath: String { folder.path }
  var manifestPath: String { manifestURL.path }

  var state: RecorderState {
    lock.lock()
    defer { lock.unlock() }
    return lockedState
  }

  var totalDurationMs: Double {
    lock.lock()
    defer { lock.unlock() }
    var total = lockedFinishedMs
    if let since = lockedOpenSince {
      total += max(0, Date().timeIntervalSince(since) * 1000)
    }
    return total.rounded()
  }

  private func setState(_ newState: RecorderState) {
    lock.lock()
    lockedState = newState
    if newState != .recording { lockedOpenSince = nil }
    lock.unlock()
  }

  // MARK: - JS methods

  func start() throws -> Promise<Void> {
    let promise = Promise<Void>()
    queue.async {
      guard self.state == .idle, !self.stopRequested, self.startPromise == nil else {
        promise.reject(withError: VisionCameraAnvilError(.state, "start() is only valid in the idle state"))
        return
      }
      self.startPromise = promise
      self.stateBeforeStart = .idle
      self.setState(.recording)
      self.ioQueue.async {
        do {
          try FileManager.default.createDirectory(
            at: self.folder,
            withIntermediateDirectories: true,
            attributes: AnvilFileProtection.attributes)
          // The folder may already exist (resume) with a stricter inherited class, and
          // new files inherit from it. Fix the folder too.
          AnvilFileProtection.apply(to: self.folder)
          if !self.manifestOnDisk {
            try self.manifest.write(to: self.manifestURL)
            self.manifestOnDisk = true
            self.manifestListeners.emit(self.manifestURL.path)
          }
          self.queue.async { self.beginExplicitRun() }
        } catch {
          self.queue.async { self.failStart(error) }
        }
      }
    }
    return promise
  }

  func pause() throws -> Promise<Void> {
    let promise = Promise<Void>()
    queue.async {
      guard !self.stopRequested else {
        promise.reject(withError: VisionCameraAnvilError(.state, "the recorder is stopped"))
        return
      }
      switch self.state {
      case .recording, .interrupted:
        if let pending = self.startPromise {
          self.startPromise = nil
          self.startTimeout?.cancel()
          pending.reject(withError: VisionCameraAnvilError(.state, "pause() was called before recording started"))
        }
        self.interruptionOpen = false
        self.setState(.paused)
        self.endRun { _ in
          self.markDiscontinuity()
          promise.resolve()
        }
      case .paused:
        self.ioQueue.async { promise.resolve() }
      default:
        promise.reject(withError: VisionCameraAnvilError(.state, "pause() is not valid in this state"))
      }
    }
    return promise
  }

  func resume() throws -> Promise<Void> {
    let promise = Promise<Void>()
    queue.async {
      let current = self.state
      guard !self.stopRequested, self.startPromise == nil, current == .paused || current == .interrupted
      else {
        promise.reject(
          withError: VisionCameraAnvilError(.state, "resume() is only valid when paused or interrupted"))
        return
      }
      self.stateBeforeStart = current
      self.startPromise = promise
      self.setState(.recording)
      if let waiting = self.run, !waiting.started {
        // An automatic resume is already waiting for frames. This call rides on it,
        // with a deadline.
        self.armStartTimeout()
      } else {
        self.beginExplicitRun()
      }
    }
    return promise
  }

  func stop() throws -> Promise<[RecordingSegment]> {
    let promise = Promise<[RecordingSegment]>()
    queue.async {
      if self.state == .stopped, self.stopPromises.isEmpty {
        self.ioQueue.async { promise.resolve(withResult: self.segments) }
        return
      }
      self.stopPromises.append(promise)
      if self.stopRequested { return }
      self.stopRequested = true
      self.startTimeout?.cancel()
      if let pending = self.startPromise {
        self.startPromise = nil
        pending.reject(withError: VisionCameraAnvilError(.state, "the recorder was stopped"))
      }
      self.interruptionOpen = false
      self.setState(.stopped)
      self.endRun { _ in
        if self.manifestOnDisk {
          self.manifest.sealed = true
          self.manifest.trailingDiscontinuity = false
          do {
            try self.manifest.write(to: self.manifestURL)
            self.manifestListeners.emit(self.manifestURL.path)
          } catch {
            self.emitError(.io, "could not seal the manifest: \(error.localizedDescription)")
          }
        }
        AnvilActiveRecordings.release(self.folder)
        let all = self.segments
        self.queue.async {
          let stops = self.stopPromises
          self.stopPromises = []
          stops.forEach { $0.resolve(withResult: all) }
        }
      }
    }
    return promise
  }

  func rotateSegment() throws -> Promise<RecordingSegment> {
    let promise = Promise<RecordingSegment>()
    queue.async {
      guard !self.stopRequested, self.state == .recording, let old = self.run, old.started else {
        promise.reject(withError: VisionCameraAnvilError(.state, "rotateSegment() needs a running recording"))
        return
      }
      guard let next = self.makeRun() else {
        promise.reject(withError: VisionCameraAnvilError(.camera, "the output is not attached to a camera"))
        return
      }
      // Swap between two frames: every frame goes to exactly one of the two encoders.
      self.source.replaceConsumer(old.writer, with: next.writer)
      self.run = next
      old.writer.finish {
        self.ioQueue.async {
          self.markDiscontinuity()
          if let segment = old.lastSegment {
            promise.resolve(withResult: segment)
          } else {
            promise.reject(withError: VisionCameraAnvilError(.camera, "the encoder had nothing to flush"))
          }
        }
      }
    }
    return promise
  }

  func markSegmentUploaded(filename: String) throws -> Promise<Void> {
    let folder = self.folder
    return Promise.parallel(ioQueue) {
      try AnvilUploadSentinels.mark(folder: folder, filename: filename)
    }
  }

  func addInterruptionListener(listener: @escaping (VisionCameraAnvilInterruptionEvent) -> Void) throws
    -> VisionCameraAnvilListenerSubscription
  {
    return interruptionListeners.add(listener)
  }

  func addStorageWarningListener(listener: @escaping (StorageWarningEvent) -> Void) throws
    -> VisionCameraAnvilListenerSubscription
  {
    return storageListeners.add(listener)
  }

  func addSegmentCompletedListener(listener: @escaping (RecordingSegment) -> Void) throws
    -> VisionCameraAnvilListenerSubscription
  {
    return segmentListeners.add(listener)
  }

  func addManifestUpdatedListener(listener: @escaping (String) -> Void) throws
    -> VisionCameraAnvilListenerSubscription
  {
    return manifestListeners.add(listener)
  }

  func addErrorListener(listener: @escaping (RecorderError) -> Void) throws
    -> VisionCameraAnvilListenerSubscription
  {
    return errorListeners.add(listener)
  }

  // MARK: - Runs (all on `queue`)

  /// Builds a run with a fresh encoder. Returns nil while the output is not connected
  /// to a camera, because the encoder settings come from the connection.
  private func makeRun() -> Run? {
    guard let videoSettings = source.recommendedVideoSettings(fileType: .mp4) else { return nil }
    let audioSettings = source.isAudioEnabled ? source.recommendedAudioSettings(fileType: .mp4) : nil
    let writer = AnvilHLSWriter(
      configuration: AnvilHLSWriter.Configuration(
        videoSettings: videoSettings,
        audioSettings: audioSettings,
        segmentSeconds: segmentSeconds,
        movieTimeScale: source.recommendedMovieTimeScale))
    let run = Run(writer: writer)
    writer.onStarted = { [weak self] dimensions in
      guard let self = self else { return }
      self.queue.async { self.runStarted(run, dimensions) }
    }
    writer.onInitializationSegment = { [weak self] data in
      self?.ioQueue.async { run.initData = data }
    }
    writer.onMediaSegment = { [weak self] data, seconds in
      guard let self = self else { return }
      self.ioQueue.async { self.finalizeSegment(run, data: data, seconds: seconds) }
    }
    writer.onFailure = { [weak self] error in
      guard let self = self else { return }
      self.queue.async { self.runFailed(run, error) }
    }
    return run
  }

  /// Starts a run for `start()` or `resume()`. The caller's promise settles when the
  /// first frame is encoded or the deadline passes.
  private func beginExplicitRun() {
    guard startPromise != nil, !stopRequested else { return }
    guard let newRun = makeRun() else {
      failStart(VisionCameraAnvilError(.camera, "the output is not attached to a camera"))
      return
    }
    run = newRun
    source.addConsumer(newRun.writer)
    armStartTimeout()
  }

  private func armStartTimeout() {
    startTimeout?.cancel()
    let item = DispatchWorkItem { [weak self] in
      guard let self = self, self.startPromise != nil else { return }
      self.failStart(
        VisionCameraAnvilError(
          .camera, "no camera frame arrived; is the output attached to an active Camera?"))
    }
    startTimeout = item
    queue.asyncAfter(deadline: .now() + Self.firstFrameTimeout, execute: item)
  }

  /// Starts a run that waits for frames for as long as it takes. Used after an
  /// interruption with the `resume` policy: when the camera delivers again, recording
  /// continues by itself.
  private func beginWaitingRun() {
    guard state == .interrupted, run == nil, !stopRequested, config.onInterruption == .resume else { return }
    guard let newRun = makeRun() else {
      queue.asyncAfter(deadline: .now() + 1) { [weak self] in self?.beginWaitingRun() }
      return
    }
    run = newRun
    source.addConsumer(newRun.writer)
  }

  private func runStarted(_ startedRun: Run, _ dimensions: CMVideoDimensions) {
    guard startedRun === run else { return }
    startedRun.started = true
    startTimeout?.cancel()
    let format = AnvilManifest.Format(
      width: Int(dimensions.width), height: Int(dimensions.height), fps: source.frameRate,
      hasAudio: startedRun.writer.wantsAudio)
    ioQueue.async { self.manifest.format = format }

    if state == .interrupted { setState(.recording) }
    lock.lock()
    lockedOpenSince = Date()
    lock.unlock()
    if let promise = startPromise {
      startPromise = nil
      promise.resolve()
    }
    if interruptionOpen {
      interruptionOpen = false
      ioQueue.async {
        self.interruptionListeners.emit(
          VisionCameraAnvilInterruptionEvent(
            phase: .ended, segmentPath: "", timestampMs: self.mediaMs, message: ""))
      }
    }
    startWatchdog()
  }

  private func runFailed(_ failedRun: Run, _ error: Error) {
    guard failedRun === run else { return }
    if !failedRun.started {
      if startPromise != nil {
        failStart(VisionCameraAnvilError(.camera, "the encoder could not start: \(error.localizedDescription)"))
      } else {
        // A waiting run failed. Drop it and wait again.
        run = nil
        source.removeConsumer(failedRun.writer)
        queue.asyncAfter(deadline: .now() + 1) { [weak self] in self?.beginWaitingRun() }
      }
      return
    }
    interrupt(message: error.localizedDescription)
  }

  /// A `start()` or `resume()` did not get going: put everything back.
  private func failStart(_ error: Error) {
    startTimeout?.cancel()
    if let pending = run {
      run = nil
      source.removeConsumer(pending.writer)
      pending.writer.finish {}
    }
    stopWatchdog()
    guard let promise = startPromise else { return }
    startPromise = nil
    setState(stateBeforeStart)
    if stateBeforeStart == .idle {
      // Do not leave an empty recording folder behind after a failed first start.
      ioQueue.async {
        if self.manifest.entries.isEmpty, self.segments.isEmpty {
          try? FileManager.default.removeItem(at: self.folder)
          self.manifestOnDisk = false
        }
      }
    } else if stateBeforeStart == .interrupted {
      beginWaitingRun()
    }
    promise.reject(withError: error)
  }

  /// Detaches and flushes the current run. `completion` runs on `ioQueue` after the
  /// run's last segment was written, with that segment (or nil).
  private func endRun(_ completion: @escaping (RecordingSegment?) -> Void) {
    stopWatchdog()
    lock.lock()
    lockedOpenSince = nil
    lock.unlock()
    guard let ending = run else {
      ioQueue.async { completion(nil) }
      return
    }
    run = nil
    source.removeConsumer(ending.writer)
    // Flushing takes a moment, and the camera usually stops because the app is leaving
    // the foreground. Hold a background-task assertion until the last segment and the
    // manifest are on disk. It releases itself if iOS runs out of patience first.
    let backgroundTime = AnvilBackgroundTime.begin("VisionCameraAnvil.flush")
    ending.writer.finish {
      self.ioQueue.async {
        completion(ending.lastSegment)
        backgroundTime.end()
      }
    }
  }

  /// Capture stopped without the app asking for it.
  private func interrupt(message: String) {
    guard state == .recording, !stopRequested, let current = run, current.started else { return }
    setState(.interrupted)
    interruptionOpen = true
    endRun { last in
      self.markDiscontinuity()
      self.interruptionListeners.emit(
        VisionCameraAnvilInterruptionEvent(
          phase: .began, segmentPath: last?.filePath ?? "", timestampMs: self.mediaMs, message: message))
      self.queue.async { self.beginWaitingRun() }
    }
  }

  // MARK: - Watchdog (on `queue`)

  /// Vision Camera does not tell a custom output when the session is interrupted. The
  /// only signal is that frames stop, so check for that.
  private func startWatchdog() {
    stopWatchdog()
    let timer = DispatchSource.makeTimerSource(queue: queue)
    timer.schedule(deadline: .now() + 0.5, repeating: 0.5)
    timer.setEventHandler { [weak self] in
      guard let self = self, let current = self.run, current.started,
        let last = current.writer.lastVideoFrameAt
      else { return }
      if Date().timeIntervalSince(last) > Self.frameGapLimit {
        self.interrupt(message: "No camera frames for \(Int(Self.frameGapLimit)) seconds")
      }
    }
    watchdog = timer
    timer.resume()
  }

  private func stopWatchdog() {
    watchdog?.cancel()
    watchdog = nil
  }

  // MARK: - File work (all on `ioQueue`)

  /// Writes a media segment (and, for the first segment of a run, its initialization
  /// segment) to disk, journals it and emits the events.
  private func finalizeSegment(_ run: Run, data: Data, seconds: Double) {
    let index = nextIndex
    let durationMs = max(1, Int((seconds * 1000).rounded()))
    do {
      if run.initName == nil {
        guard let initData = run.initData else {
          emitError(.camera, "segment \(index) arrived without an initialization segment and was dropped")
          return
        }
        let name = AnvilPaths.initName(firstSegmentIndex: index)
        try AnvilFileIO.writeAtomically(initData, to: folder.appendingPathComponent(name))
        run.initName = name
        run.initData = nil
      }
      let filename = AnvilPaths.segmentName(index: index, durationMs: durationMs)
      let url = folder.appendingPathComponent(filename)
      // Atomic: after a crash the file is either complete under its final name or absent.
      try AnvilFileIO.writeAtomically(data, to: url)
      nextIndex += 1

      let segment = RecordingSegment(
        index: Double(index),
        filename: filename,
        filePath: url.path,
        initFilename: run.initName ?? "",
        width: Double(manifest.format.width),
        height: Double(manifest.format.height),
        fps: Double(manifest.format.fps),
        hasAudio: manifest.format.hasAudio,
        durationMs: Double(durationMs),
        fileSize: Double(data.count),
        mediaStartMs: mediaMs,
        endedAt: (Date().timeIntervalSince1970 * 1000).rounded(),
        wasInterrupted: false,
        sha256: SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined())

      manifest.entries.append(
        AnvilManifest.Entry(
          filename: filename, durationSeconds: Double(durationMs) / 1000,
          discontinuityBefore: manifest.trailingDiscontinuity, map: run.initName))
      manifest.trailingDiscontinuity = false
      segments.append(segment)
      mediaMs += Double(durationMs)
      run.lastSegment = segment

      lock.lock()
      lockedFinishedMs = mediaMs
      if lockedOpenSince != nil { lockedOpenSince = Date() }
      lock.unlock()

      var manifestWritten = false
      do {
        try manifest.write(to: manifestURL)
        manifestOnDisk = true
        manifestWritten = true
      } catch {
        // The segment is on disk; folder repair adds it to the manifest on next launch.
        emitError(.io, "could not update the manifest: \(error.localizedDescription)")
      }
      segmentListeners.emit(segment)
      if manifestWritten {
        manifestListeners.emit(manifestURL.path)
      }
    } catch {
      emitError(.io, "could not write segment \(index): \(error.localizedDescription)")
    }

    let threshold = config.storageWarningBytes
    if threshold > 0, let free = AnvilFileIO.freeBytes(at: folder), free < threshold {
      storageListeners.emit(StorageWarningEvent(freeBytes: free, thresholdBytes: threshold))
    }
  }

  /// Records that the next segment will not continue the previous one, and marks the
  /// last segment in the list handed to JS.
  private func markDiscontinuity() {
    guard manifestOnDisk, !manifest.entries.isEmpty, !manifest.trailingDiscontinuity else { return }
    manifest.trailingDiscontinuity = true
    if let last = segments.last {
      segments[segments.count - 1] = RecordingSegment(
        index: last.index, filename: last.filename, filePath: last.filePath, initFilename: last.initFilename,
        width: last.width, height: last.height, fps: last.fps, hasAudio: last.hasAudio,
        durationMs: last.durationMs, fileSize: last.fileSize, mediaStartMs: last.mediaStartMs,
        endedAt: last.endedAt, wasInterrupted: true, sha256: last.sha256)
    }
    do {
      try manifest.write(to: manifestURL)
      manifestListeners.emit(manifestURL.path)
    } catch {
      emitError(.io, "could not update the manifest: \(error.localizedDescription)")
    }
  }

  /// Call on `ioQueue`.
  private func emitError(_ code: RecorderErrorCode, _ message: String) {
    errorListeners.emit(RecorderError(code: code, message: message, timestampMs: mediaMs))
  }
}