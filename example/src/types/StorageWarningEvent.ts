/**
 * Emitted by `addStorageWarningListener` when free disk space is below the configured
 * threshold at the moment a segment is opened.
 */
export interface StorageWarningEvent {
  freeBytes: number;
  thresholdBytes: number;
}
