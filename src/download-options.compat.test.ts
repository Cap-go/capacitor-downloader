/**
 * Type-level compatibility checks for DownloadOptions and DownloadBatchOptions.
 * Compiled via `bun run check:types`.
 */
import type { CancelFilesOptions, CancelFilesResult, DownloadBatchOptions, DownloadOptions } from './definitions';

type SingleWithoutId = Omit<DownloadOptions, 'id'>;

const readDestination = (options: DownloadOptions): string => options.destination;
const readUrl = (options: SingleWithoutId): string => options.url;

interface ClientDownloadPayload extends DownloadOptions {
  clientTag?: string;
}

interface BatchOnlyPayload extends DownloadBatchOptions {
  clientTag?: string;
}

const singleOk: ClientDownloadPayload = {
  id: 'single',
  url: 'https://example.com/file',
  destination: 'pack/file.zip',
};

const batchOk: BatchOnlyPayload = {
  id: 'batch',
  files: [{ url: 'https://example.com/a.zip', destination: 'a.zip' }],
};

const mixedSingleShape = {
  id: 'bad',
  url: 'https://example.com/x',
  destination: 'x.zip',
  // @ts-expect-error single options cannot include files
  files: [{ url: 'https://example.com/a.zip', destination: 'a.zip' }],
} satisfies DownloadOptions;

const mixedBatchShape = {
  id: 'bad',
  // @ts-expect-error batch options cannot include top-level url
  url: 'https://example.com/x',
  files: [{ url: 'https://example.com/a.zip', destination: 'a.zip' }],
} satisfies DownloadBatchOptions;

const cancelAllOk: CancelFilesOptions = {
  id: 'batch',
};

const cancelWaitingOnlyOk: CancelFilesOptions = {
  id: 'batch',
  onlyWaiting: true,
};

const cancelSelectedOk: CancelFilesOptions = {
  id: 'batch',
  fileIndexes: [0, 2],
  onlyWaiting: false,
};

const cancelResultOk: CancelFilesResult = {
  cancelledIndexes: [0, 2],
};

void mixedSingleShape;
void mixedBatchShape;
void readDestination;
void readUrl;
void singleOk;
void batchOk;
void cancelAllOk;
void cancelWaitingOnlyOk;
void cancelSelectedOk;
void cancelResultOk;
