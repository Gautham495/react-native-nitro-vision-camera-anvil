import { CloudUploader } from 'react-native-nitro-cloud-uploader';

// ---------------------------- config ----------------------------

/**
 * The presigning backend. This is the same Worker the audio-anvil example uses:
 *   POST /hls-put-url { recordingId, filename, contentType }
 *   → 200 { url, publicUrl, ... }
 * `url` is a presigned PUT for `<recordingId>/<filename>` in the bucket.
 *
 * The Worker must sign the `contentType` it is sent. If it only allows audio types
 * today, add the three video types from `inferContentType` below.
 */
const BASE_URL = 'https://api.gauthamvijay.com/r2-uploader';

// Retries for one file. Backoff: 400 ms, 1200 ms, 3600 ms.
const PUT_MAX_ATTEMPTS = 4;
const PUT_BACKOFF_BASE_MS = 400;

// ---------------------------- types ----------------------------

export interface HlsPutInput {
  recordingId: string;
  filename: string;
  filePath: string;
  contentType?: string;
}

// ---------------------------- helpers ----------------------------

/**
 * The Content-Type each Anvil file is uploaded and served with.
 * iOS writes fragmented MP4 (`init-NNNNN.mp4`, `NNNNN-<ms>.m4s`); Android writes
 * MPEG-TS (`NNNNN-<ms>.ts`). The value must match what the presigned URL was signed
 * with, or S3/R2 answers 403 SignatureDoesNotMatch.
 */
export function inferContentType(filename: string): string {
  if (filename.endsWith('.m3u8')) return 'application/vnd.apple.mpegurl';
  if (filename.endsWith('.m4s') || filename.endsWith('.mp4'))
    return 'video/mp4';
  if (filename.endsWith('.ts')) return 'video/mp2t';
  return 'application/octet-stream';
}

function stripFileScheme(path: string): string {
  return path.startsWith('file://') ? path.slice('file://'.length) : path;
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function presignHlsPut(input: {
  recordingId: string;
  filename: string;
  contentType: string;
}): Promise<{ url: string; publicUrl: string }> {
  const response = await fetch(`${BASE_URL}/hls-put-url`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(input),
  });
  if (!response.ok) {
    let body = '';
    try {
      body = await response.text();
    } catch {
      // ignore
    }
    throw new Error(
      `POST /hls-put-url → ${response.status}${body ? `: ${body.slice(0, 200)}` : ''}`
    );
  }
  const parsed = (await response.json()) as { url: string; publicUrl: string };
  if (!parsed.url || !parsed.publicUrl) {
    throw new Error(
      'POST /hls-put-url → 200 but missing url/publicUrl in body'
    );
  }
  return parsed;
}

// ---------------------------- per-file upload ----------------------------

/**
 * PUT one recording file (a segment, an initialization segment or the manifest).
 *
 * The bytes are sent by react-native-nitro-cloud-uploader as a single part. On iOS that
 * is a background `URLSession`, so an upload that is in flight keeps going after the app
 * leaves the foreground. That matters for video: the camera stops when the app is
 * backgrounded, and that is exactly when the last, large segments still have to go up.
 *
 * Each attempt gets a fresh presigned URL and a fresh upload id (the uploader refuses
 * to reuse an id while iOS is still delivering a previous run for it).
 *
 * Does NOT write the `.uploaded` sentinel. The sync agent does that on success.
 */
export async function putHlsFile(input: HlsPutInput): Promise<{ url: string }> {
  const contentType = input.contentType ?? inferContentType(input.filename);
  const localPath = stripFileScheme(input.filePath);

  let lastError: unknown;
  for (let attempt = 1; attempt <= PUT_MAX_ATTEMPTS; attempt += 1) {
    try {
      const { url, publicUrl } = await presignHlsPut({
        recordingId: input.recordingId,
        filename: input.filename,
        contentType,
      });
      const uploadId = `${input.recordingId}-${input.filename}-${Date.now()}`;
      const result = await CloudUploader.startUpload(
        uploadId,
        localPath,
        [url], // one URL = one part = a plain PUT of the whole file
        1,
        false, // no notification per segment
        contentType
      );
      if (!result.success) {
        throw new Error(`upload ${uploadId} did not complete`);
      }
      return { url: publicUrl };
    } catch (error) {
      lastError = error;
      if (attempt < PUT_MAX_ATTEMPTS) {
        await sleep(PUT_BACKOFF_BASE_MS * 3 ** (attempt - 1));
      }
    }
  }
  throw new Error(
    `upload failed for ${input.filename} after ${PUT_MAX_ATTEMPTS} attempts: ${
      lastError instanceof Error ? lastError.message : String(lastError)
    }`
  );
}
