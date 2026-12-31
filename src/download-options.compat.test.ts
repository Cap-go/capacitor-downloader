/**
 * Type-level compatibility checks for DownloadOptions and DownloadBatchOptions.
 * Compiled via `bun run check:types`.
 */
import type { CapacitorDownloaderPlugin, DownloadBatchOptions, DownloadOptions } from './definitions';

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
  networkWaitTimeoutMs: 60000,
};

const batchOk: BatchOnlyPayload = {
  id: 'batch',
  files: [{ url: 'https://example.com/a.zip', destination: 'a.zip' }],
  networkWaitTimeoutMs: 60000,
  continueOnHttpError: true,
};

const checkListeners = (plugin: CapacitorDownloaderPlugin) => {
  void plugin.addListener('downloadCompleted', (result) => {
    const failedCount: number | undefined = result.failedCount;
    void failedCount;
  });
  void plugin.addListener('downloadFileFailed', (error) => {
    const id: string = error.id;
    const fileIndex: number = error.fileIndex;
    const message: string = error.error;
    const statusCode: number | undefined = error.statusCode;
    const progress: number | undefined = error.progress;
    void id;
    void fileIndex;
    void message;
    void statusCode;
    void progress;
  });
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

void mixedSingleShape;
void mixedBatchShape;
void readDestination;
void readUrl;
void singleOk;
void batchOk;
void checkListeners;
