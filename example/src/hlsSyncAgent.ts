import {
  VisionCameraAnvil,
  type PendingUpload,
  type RecordingSegment,
  type VisionCameraAnvilListenerSubscription,
  type VisionCameraAnvilRecorder,
} from 'react-native-nitro-vision-camera-anvil';

import { putHlsFile } from './uploaderBridge';
import { Paths } from './paths';

export interface HlsSyncEvent {
  kind: 'segment' | 'initialization' | 'manifest';
  filename: string;
  url?: string;
  error?: string;
}

/**
 * Uploads a recording while it is being made.
 *
 * Order matters to an HLS player: a segment is only playable once the manifest that
 * lists it has landed, and on iOS a fragmented MP4 segment also needs its
 * initialization segment (`init-NNNNN.mp4`, one per stretch of recording). So the
 * queue is sequential and each segment job uploads, in order:
 *   1. the initialization segment, if this is the first segment that names it
 *   2. the segment itself
 * and the manifest update that follows it is queued behind.
 *
 * On success a `.uploaded` sentinel is written, so `retryPendingUploads` skips the file
 * on the next launch. A failure writes none, and the next launch picks the file up.
 *
 * The returned function stops listening for new files but lets queued uploads finish.
 * `recorder.stop()` emits the last segment and the sealed manifest (`#EXT-X-ENDLIST`)
 * just before it resolves. Dropping those would leave the copy in the bucket looking
 * like a live stream that never ends.
 */
export function attachHlsSync(
  recorder: VisionCameraAnvilRecorder,
  onEvent: (event: HlsSyncEvent) => void
): () => void {
  const recordingId = recorder.recordingId;
  const folderPath = recorder.folderPath;
  const uploadedInits = new Set<string>();
  const queue: Array<() => Promise<void>> = [];
  let draining = false;

  const drain = async () => {
    if (draining) return;
    draining = true;
    try {
      while (queue.length > 0) {
        const job = queue.shift()!;
        await job();
      }
    } finally {
      draining = false;
    }
  };

  const enqueue = (job: () => Promise<void>) => {
    queue.push(job);
    void drain();
  };

  const segmentSub: VisionCameraAnvilListenerSubscription =
    recorder.addSegmentCompletedListener((segment: RecordingSegment) => {
      enqueue(async () => {
        const init = segment.initFilename;
        if (init !== '' && !uploadedInits.has(init)) {
          try {
            const { url } = await putHlsFile({
              recordingId,
              filename: init,
              filePath: `${folderPath}/${init}`,
            });
            await recorder.markSegmentUploaded(init);
            uploadedInits.add(init);
            onEvent({ kind: 'initialization', filename: init, url });
          } catch (error) {
            onEvent({ kind: 'initialization', filename: init, error: String(error) });
            // Without its initialization segment this segment is not playable.
            // Leave both without a sentinel; the next launch retries them in order.
            return;
          }
        }
        try {
          const { url } = await putHlsFile({
            recordingId,
            filename: segment.filename,
            filePath: segment.filePath,
          });
          await recorder.markSegmentUploaded(segment.filename);
          onEvent({ kind: 'segment', filename: segment.filename, url });
        } catch (error) {
          onEvent({ kind: 'segment', filename: segment.filename, error: String(error) });
        }
      });
    });

  const manifestSub: VisionCameraAnvilListenerSubscription =
    recorder.addManifestUpdatedListener((manifestPath: string) => {
      enqueue(async () => {
        try {
          const { url } = await putHlsFile({
            recordingId,
            filename: 'manifest.m3u8',
            filePath: manifestPath,
          });
          await recorder.markSegmentUploaded('manifest.m3u8');
          onEvent({ kind: 'manifest', filename: 'manifest.m3u8', url });
        } catch (error) {
          onEvent({ kind: 'manifest', filename: 'manifest.m3u8', error: String(error) });
        }
      });
    });

  return () => {
    segmentSub.remove();
    manifestSub.remove();
  };
}

/**
 * On launch, upload every file a previous run left without a sentinel.
 * `retryPendingUploads` already returns them in the order a player needs them:
 * initialization segments before the segments that use them, the manifest last.
 */
export async function drainPendingUploads(
  onEvent: (event: HlsSyncEvent) => void
): Promise<void> {
  const pending: PendingUpload[] = await VisionCameraAnvil.retryPendingUploads(
    Paths.recordings
  );
  for (const item of pending) {
    try {
      const { url } = await putHlsFile({
        recordingId: item.recordingId,
        filename: item.filename,
        filePath: item.filePath,
      });
      await VisionCameraAnvil.markSegmentUploaded(
        Paths.recordings,
        item.recordingId,
        item.filename
      );
      onEvent({ kind: item.kind, filename: item.filename, url });
    } catch (error) {
      onEvent({ kind: item.kind, filename: item.filename, error: String(error) });
    }
  }
}
