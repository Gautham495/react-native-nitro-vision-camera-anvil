import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Button, StyleSheet, Text, View } from 'react-native';
import { Camera, useCameraDevice } from 'react-native-vision-camera';
import {
  VisionCameraAnvil,
  type RecorderState,
  type RecoveredRecording,
  type VisionCameraAnvilListenerSubscription,
  type VisionCameraAnvilRecorder,
} from 'react-native-nitro-vision-camera-anvil';
import { recorderService } from './recorderService';
import {
  attachHlsSync,
  drainPendingUploads,
  type HlsSyncEvent,
} from './hlsSyncAgent';

/**
 * 1. Ask for camera and microphone permission.
 * 2. On launch, list recordings a previous run did not stop.
 * 3. Record through the Anvil output: one continuous encode, cut into HLS segments.
 * 4. Upload each file as it lands, and whatever a previous run did not get to.
 */
export default function App() {
  const device = useCameraDevice('back');
  // The Anvil output replaces useVideoOutput. It owns the encoder, so create it once.
  const videoOutput = useMemo(() => recorderService.createOutput(), []);
  const [hasPermission, setHasPermission] = useState(false);
  const [state, setState] = useState<RecorderState>('idle');
  const [segmentCount, setSegmentCount] = useState(0);
  const [uploadedCount, setUploadedCount] = useState(0);
  const [orphans, setOrphans] = useState<RecoveredRecording[]>([]);
  const [message, setMessage] = useState('');
  const recorderRef = useRef<VisionCameraAnvilRecorder | null>(null);
  const subscriptionsRef = useRef<VisionCameraAnvilListenerSubscription[]>([]);
  const detachSyncRef = useRef<(() => void) | null>(null);

  function onSync(event: HlsSyncEvent) {
    if (event.error != null) {
      setMessage(`Upload failed for ${event.filename}: ${event.error}`);
      return;
    }
    if (event.kind === 'segment') setUploadedCount((count) => count + 1);
    console.log('[uploaded]', event.kind, event.filename, event.url);
  }

  useEffect(() => {
    (async () => {
      const camera = await VisionCameraAnvil.requestCameraPermission();
      const microphone = await VisionCameraAnvil.requestMicrophonePermission();
      setHasPermission(camera === 'granted' && microphone === 'granted');
      setOrphans(
        await VisionCameraAnvil.discoverOrphanedRecordings(
          recorderService.outputDir()
        )
      );
      // Upload whatever a previous run wrote but did not get to send.
      await drainPendingUploads(onSync);
    })().catch((error) => setMessage(String(error)));
    return () => {
      subscriptionsRef.current.forEach((subscription) => subscription.remove());
      // Seals the manifest if the screen goes away while recording.
      recorderRef.current?.stop().catch(() => {});
    };
  }, []);

  function attach(recorder: VisionCameraAnvilRecorder) {
    recorderRef.current = recorder;
    // Uploads every segment, initialization segment and manifest update as it lands.
    detachSyncRef.current = attachHlsSync(recorder, onSync);
    subscriptionsRef.current = [
      recorder.addSegmentCompletedListener((segment) => {
        setSegmentCount((count) => count + 1);
        console.log('[segment]', segment.filename, segment.durationMs);
      }),
      recorder.addInterruptionListener((event) => {
        setState(recorder.state);
        console.log('[interruption]', event.phase, event.message);
      }),
      recorder.addStorageWarningListener((event) => {
        setMessage(`Low storage: ${Math.round(event.freeBytes / 1e6)} MB free`);
      }),
      recorder.addErrorListener((error) => {
        setState(recorder.state);
        setMessage(`${error.code}: ${error.message}`);
      }),
    ];
  }

  async function run(action: () => Promise<unknown>) {
    try {
      setMessage('');
      await action();
    } catch (error) {
      setMessage(String(error));
    } finally {
      setState(recorderRef.current?.state ?? 'idle');
    }
  }

  const start = () =>
    run(async () => {
      const recorder = await recorderService.createRecorder(videoOutput);
      attach(recorder);
      setSegmentCount(0);
      setUploadedCount(0);
      await recorder.start();
    });

  const resumeOrphan = (orphan: RecoveredRecording) =>
    run(async () => {
      const recorder = await recorderService.resumeRecorder(
        videoOutput,
        orphan.recordingId
      );
      attach(recorder);
      setSegmentCount(orphan.segments.length);
      setOrphans((list) => list.filter((item) => item !== orphan));
      await recorder.start();
    });

  const stop = () =>
    run(async () => {
      const recorder = recorderRef.current;
      if (recorder == null) return;
      const segments = await recorder.stop();
      subscriptionsRef.current.forEach((subscription) => subscription.remove());
      subscriptionsRef.current = [];
      // Stops listening, but the uploads already queued (the last segment and the
      // sealed manifest) still finish.
      detachSyncRef.current?.();
      detachSyncRef.current = null;
      recorderRef.current = null;
      setMessage(`Saved ${segments.length} segments`);
    });

  if (device == null || !hasPermission) {
    return (
      <View style={styles.center}>
        <Text>{message || 'Waiting for camera and permissions'}</Text>
      </View>
    );
  }

  const isActive = state === 'recording' || state === 'interrupted';
  return (
    <View style={styles.container}>
      <Camera
        style={styles.camera}
        device={device}
        isActive={true}
        outputs={[videoOutput]}
      />
      <View style={styles.panel}>
        <Text>
          State: {state} | Segments: {segmentCount} | Uploaded: {uploadedCount}
        </Text>
        {message !== '' && <Text>{message}</Text>}
        <View style={styles.row}>
          <Button title="Start" onPress={start} disabled={state !== 'idle'} />
          <Button
            title="Pause"
            onPress={() => run(() => recorderRef.current!.pause())}
            disabled={!isActive}
          />
          <Button
            title="Resume"
            onPress={() => run(() => recorderRef.current!.resume())}
            disabled={state !== 'paused' && state !== 'interrupted'}
          />
          <Button title="Stop" onPress={stop} disabled={state === 'idle'} />
        </View>
        {state === 'idle' &&
          orphans.map((orphan) => (
            <Button
              key={orphan.recordingId}
              title={`Resume ${orphan.recordingId} (${orphan.segments.length} segments)`}
              onPress={() => resumeOrphan(orphan)}
            />
          ))}
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  container: { flex: 1 },
  center: { flex: 1, alignItems: 'center', justifyContent: 'center' },
  camera: { flex: 1 },
  panel: { padding: 16, gap: 8 },
  row: { flexDirection: 'row', justifyContent: 'space-around' },
});
