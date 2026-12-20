package com.margelo.nitro.visioncameraanvil.capture

import android.content.Context
import android.media.MediaFormat
import android.os.SystemClock
import android.system.Os
import com.margelo.nitro.visioncameraanvil.AnvilPaths
import io.github.thibaultbee.streampack.core.configuration.mediadescriptor.MediaDescriptor
import io.github.thibaultbee.streampack.core.configuration.mediadescriptor.createDefaultTsServiceInfo
import io.github.thibaultbee.streampack.core.elements.data.Frame
import io.github.thibaultbee.streampack.core.elements.encoders.CodecConfig
import io.github.thibaultbee.streampack.core.elements.encoders.VideoCodecConfig
import io.github.thibaultbee.streampack.core.elements.endpoints.IEndpoint
import io.github.thibaultbee.streampack.core.elements.endpoints.IEndpointInternal
import io.github.thibaultbee.streampack.core.elements.endpoints.composites.CompositeEndpoint
import io.github.thibaultbee.streampack.core.elements.endpoints.composites.data.Packet
import io.github.thibaultbee.streampack.core.elements.endpoints.composites.muxers.IMuxerInternal
import io.github.thibaultbee.streampack.core.elements.endpoints.composites.muxers.ts.TsMuxer
import io.github.thibaultbee.streampack.core.pipelines.IDispatcherProvider
import io.github.thibaultbee.streampack.core.utils.InternalStreamPackApi
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A StreamPack endpoint that writes the encoded stream as a sequence of MPEG-TS files.
 *
 * It wraps StreamPack's [TsMuxer] and decides where one file ends and the next begins.
 * A cut happens right before a video key frame is muxed, once the open segment is long
 * enough. The muxer sends the program tables (PAT, PMT) and the codec parameters in
 * front of every key frame, so each file starts with everything a player needs and no
 * frame is lost or duplicated at a cut.
 *
 * The open segment is written under a `.part` name and renamed when it is closed.
 */
@OptIn(InternalStreamPackApi::class)
internal class AnvilSegmentEndpoint : IEndpointInternal {
  interface Listener {
    /** The encoder's output size, known from the first key frame. */
    fun onFormat(width: Int, height: Int)

    /** A segment was closed and renamed to its final name. Called on an encoder thread. */
    fun onSegmentClosed(file: File, index: Int, durationMs: Int)

    fun onWriteError(error: Throwable)
  }

  private val lock = Any()
  private val muxer = TsMuxer().apply { addService(createDefaultTsServiceInfo()) }

  // Guarded by lock.
  private var listener: Listener? = null
  private var folder: File? = null
  private var nextIndex = 0
  private var segmentDurationUs = 6_000_000L
  private var frameDurationUs = 33_333L
  private var videoPid = -1
  private var channel: FileChannel? = null
  private var partFile: File? = null
  private var partIndex = 0
  private var segmentStartPtsUs = -1L
  private var lastVideoPtsUs = -1L
  private var cutRequested = false
  private var formatReported = false
  private var failed = false

  /** `SystemClock.elapsedRealtime()` of the last video frame, or -1 before the first. */
  @Volatile var lastVideoFrameAt = -1L
    private set

  private val isOpen = MutableStateFlow(false)
  override val isOpenFlow: StateFlow<Boolean> = isOpen.asStateFlow()

  private val throwable = MutableStateFlow<Throwable?>(null)
  override val throwableFlow: StateFlow<Throwable?> = throwable.asStateFlow()

  override val info: IEndpoint.IEndpointInfo by lazy { CompositeEndpoint.EndpointInfo(muxer.info) }

  override fun getInfo(type: MediaDescriptor.Type): IEndpoint.IEndpointInfo = info

  init {
    muxer.listener =
      object : IMuxerInternal.IMuxerListener {
        // Called synchronously from muxer.write(), so `lock` is held.
        override fun onOutputFrame(packet: Packet) {
          val target = channel ?: return
          val buffer = packet.buffer
          while (buffer.hasRemaining()) {
            target.write(buffer)
          }
        }
      }
  }

  /**
   * Sets where the next stretch of recording goes. Call before the output is started.
   *
   * @param firstIndex number of the first segment this stretch writes
   */
  fun prepare(folder: File, firstIndex: Int, segmentDurationMs: Long, frameRate: Int, listener: Listener) {
    synchronized(lock) {
      this.folder = folder
      this.nextIndex = firstIndex
      this.segmentDurationUs = segmentDurationMs * 1000L
      this.frameDurationUs = 1_000_000L / max(1, frameRate)
      this.listener = listener
      this.failed = false
    }
  }

  /** The number the next opened segment gets. */
  fun peekNextIndex(): Int = synchronized(lock) { nextIndex }

  /** Ends the open segment at the next video key frame, whatever its length. */
  fun requestCut() {
    synchronized(lock) { cutRequested = true }
  }

  override suspend fun open(descriptor: MediaDescriptor) {
    isOpen.value = true
  }

  override suspend fun close() {
    isOpen.value = false
  }

  override suspend fun addStreams(streamConfigs: List<CodecConfig>): Map<CodecConfig, Int> =
    synchronized(lock) {
      val pids = muxer.addStreams(streamConfigs)
      pids.forEach { (config, pid) -> if (config is VideoCodecConfig) videoPid = pid }
      pids
    }

  override suspend fun addStream(streamConfig: CodecConfig): Int =
    synchronized(lock) {
      val pid = muxer.addStream(streamConfig)
      if (streamConfig is VideoCodecConfig) videoPid = pid
      pid
    }

  override suspend fun startStream() {
    synchronized(lock) {
      segmentStartPtsUs = -1L
      lastVideoPtsUs = -1L
      lastVideoFrameAt = -1L
      cutRequested = false
      formatReported = false
      muxer.startStream()
    }
  }

  override suspend fun stopStream() {
    synchronized(lock) {
      muxer.stopStream()
      videoPid = -1
      // The last frame lasts one frame interval.
      if (lastVideoPtsUs >= 0) closeSegment(lastVideoPtsUs + frameDurationUs)
      segmentStartPtsUs = -1L
    }
  }

  override suspend fun write(frame: Frame, streamPid: Int) {
    synchronized(lock) {
      if (failed) {
        frame.close()
        return
      }
      try {
        val isVideo = streamPid == videoPid
        if (isVideo) {
          lastVideoFrameAt = SystemClock.elapsedRealtime()
          if (frame.isKeyFrame) {
            reportFormat(frame.format)
            val pts = frame.ptsInUs
            if (segmentStartPtsUs < 0) {
              openSegment(pts)
            } else if (cutRequested || pts - segmentStartPtsUs >= segmentDurationUs) {
              closeSegment(pts)
              openSegment(pts)
            }
          }
          if (frame.ptsInUs > lastVideoPtsUs) lastVideoPtsUs = frame.ptsInUs
        }
        if (segmentStartPtsUs < 0) {
          // Nothing is written before the first video key frame, so that every stretch
          // of recording starts with a frame a player can decode.
          frame.close()
          return
        }
        // Closes the frame. Output arrives in onOutputFrame() before this returns.
        muxer.write(frame, streamPid)
      } catch (error: Throwable) {
        failed = true
        throwable.value = error
        listener?.onWriteError(error)
      }
    }
  }

  private fun reportFormat(format: MediaFormat) {
    if (formatReported) return
    formatReported = true
    val width = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
    val height = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
    listener?.onFormat(width, height)
  }

  private fun openSegment(startPtsUs: Long) {
    val directory = folder ?: throw IllegalStateException("prepare() was not called")
    val index = nextIndex
    nextIndex += 1
    val file = File(directory, AnvilPaths.partName(index, System.currentTimeMillis()))
    channel = FileOutputStream(file).channel
    partFile = file
    partIndex = index
    segmentStartPtsUs = startPtsUs
    cutRequested = false
  }

  /** Flushes the open segment to disk and gives it its final name. */
  private fun closeSegment(endPtsUs: Long) {
    val target = channel ?: return
    val part = partFile ?: return
    channel = null
    partFile = null
    val durationMs = max(1L, (endPtsUs - segmentStartPtsUs) / 1000L).toInt()
    // The data must be on the disk before the name says the segment is complete.
    target.force(false)
    target.close()
    val finished = File(part.parentFile, AnvilPaths.segmentName(partIndex, durationMs))
    Os.rename(part.absolutePath, finished.absolutePath)
    listener?.onSegmentClosed(finished, partIndex, durationMs)
  }

  override suspend fun release() {
    stopStream()
    close()
    synchronized(lock) { muxer.release() }
  }
}

/** Creates the endpoint and keeps a reference, so the recorder can reach it. */
@OptIn(InternalStreamPackApi::class)
internal class AnvilSegmentEndpointFactory : IEndpoint.Factory {
  val endpoint = AnvilSegmentEndpoint()

  override fun create(context: Context, dispatcherProvider: IDispatcherProvider): IEndpointInternal = endpoint
}
