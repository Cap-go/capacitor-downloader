package ee.forgr.capacitor.plugin.downloader;

import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

final class DownloadBatchState {

    static String fileTaskId(String batchId, long generation, int fileIndex) {
        return batchId + "#" + generation + ":" + fileIndex;
    }

    static BatchIdParts parseFileTaskId(String taskId) {
        int hashIndex = taskId.lastIndexOf('#');
        if (hashIndex < 0) {
            return null;
        }
        int colonIndex = taskId.lastIndexOf(':');
        String batchId = taskId.substring(0, hashIndex);
        if (colonIndex > hashIndex) {
            String generationPart = taskId.substring(hashIndex + 1, colonIndex);
            String indexPart = taskId.substring(colonIndex + 1);
            try {
                long generation = Long.parseLong(generationPart);
                int fileIndex = Integer.parseInt(indexPart);
                return new BatchIdParts(batchId, generation, fileIndex);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        try {
            int fileIndex = Integer.parseInt(taskId.substring(hashIndex + 1));
            return new BatchIdParts(batchId, -1L, fileIndex);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static final class BatchIdParts {

        final String batchId;
        final long generation;
        final int fileIndex;

        BatchIdParts(String batchId, long generation, int fileIndex) {
            this.batchId = batchId;
            this.generation = generation;
            this.fileIndex = fileIndex;
        }
    }

    final String batchId;
    final long generation;
    final String notification;
    final boolean continueOnHttpError;
    final int fileCount;
    final float[] fileProgress;
    final boolean[] fileCompleted;
    final boolean[] fileFailed;
    final Set<String> ownedChildIds = ConcurrentHashMap.newKeySet();
    final AtomicBoolean failed = new AtomicBoolean(false);
    final AtomicBoolean cancelled = new AtomicBoolean(false);
    final AtomicBoolean committed = new AtomicBoolean(false);
    final AtomicBoolean rolledBack = new AtomicBoolean(false);
    int completedCount;
    int failedCount;

    DownloadBatchState(String batchId, int fileCount, long generation, String notification) {
        this(batchId, fileCount, generation, notification, false);
    }

    DownloadBatchState(String batchId, int fileCount, long generation, String notification, boolean continueOnHttpError) {
        this.batchId = batchId;
        this.generation = generation;
        this.notification = notification;
        this.continueOnHttpError = continueOnHttpError;
        this.fileCount = fileCount;
        this.fileProgress = new float[fileCount];
        this.fileCompleted = new boolean[fileCount];
        this.fileFailed = new boolean[fileCount];
        Arrays.fill(this.fileProgress, 0f);
        this.completedCount = 0;
        this.failedCount = 0;
    }

    void trackChildId(String childId) {
        ownedChildIds.add(childId);
    }

    synchronized float overallProgress() {
        return DownloadBatchProgress.overallProgress(fileProgress, fileFailed, fileCount);
    }

    synchronized boolean markFileCompleted(int fileIndex) {
        if (fileIndex < 0 || fileIndex >= fileCount) {
            return false;
        }
        if (fileCompleted[fileIndex] || fileFailed[fileIndex]) {
            return completedCount + failedCount >= fileCount;
        }
        fileCompleted[fileIndex] = true;
        fileProgress[fileIndex] = 1f;
        completedCount++;
        return completedCount + failedCount >= fileCount;
    }

    synchronized boolean markFileFailed(int fileIndex) {
        if (fileIndex < 0 || fileIndex >= fileCount) {
            return false;
        }
        if (fileCompleted[fileIndex] || fileFailed[fileIndex]) {
            return completedCount + failedCount >= fileCount;
        }
        fileFailed[fileIndex] = true;
        fileProgress[fileIndex] = 0f;
        failedCount++;
        return completedCount + failedCount >= fileCount;
    }

    synchronized void updateFileProgress(int fileIndex, float progress) {
        if (fileIndex < 0 || fileIndex >= fileCount) {
            return;
        }
        if (fileCompleted[fileIndex] || fileFailed[fileIndex]) {
            return;
        }
        fileProgress[fileIndex] = Math.max(0f, Math.min(1f, progress));
    }

    synchronized float fileProgressAt(int fileIndex) {
        if (fileIndex < 0 || fileIndex >= fileCount) {
            return 0f;
        }
        return fileProgress[fileIndex];
    }

    synchronized boolean isFileCompleted(int fileIndex) {
        if (fileIndex < 0 || fileIndex >= fileCount) {
            return false;
        }
        return fileCompleted[fileIndex];
    }

    synchronized boolean isFileFailed(int fileIndex) {
        if (fileIndex < 0 || fileIndex >= fileCount) {
            return false;
        }
        return fileFailed[fileIndex];
    }

    synchronized int failedCount() {
        return failedCount;
    }
}
