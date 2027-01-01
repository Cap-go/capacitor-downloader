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
    final int fileCount;
    final float[] fileProgress;
    final boolean[] fileCompleted;
    final boolean[] fileCancelled;
    final Set<String> ownedChildIds = ConcurrentHashMap.newKeySet();
    final AtomicBoolean failed = new AtomicBoolean(false);
    final AtomicBoolean cancelled = new AtomicBoolean(false);
    final AtomicBoolean committed = new AtomicBoolean(false);
    final AtomicBoolean rolledBack = new AtomicBoolean(false);
    int completedCount;
    int cancelledCount;

    DownloadBatchState(String batchId, int fileCount, long generation, String notification) {
        this.batchId = batchId;
        this.generation = generation;
        this.notification = notification;
        this.fileCount = fileCount;
        this.fileProgress = new float[fileCount];
        this.fileCompleted = new boolean[fileCount];
        this.fileCancelled = new boolean[fileCount];
        Arrays.fill(this.fileProgress, 0f);
        this.completedCount = 0;
        this.cancelledCount = 0;
    }

    void trackChildId(String childId) {
        ownedChildIds.add(childId);
    }

    synchronized float overallProgress() {
        return DownloadBatchProgress.overallProgress(fileProgress, fileCancelled, fileCount);
    }

    synchronized boolean markFileCompleted(int fileIndex) {
        if (fileIndex < 0 || fileIndex >= fileCount) {
            return false;
        }
        if (fileCancelled[fileIndex]) {
            return completedCount > 0 && completedCount + cancelledCount >= fileCount;
        }
        if (fileCompleted[fileIndex]) {
            return completedCount + cancelledCount >= fileCount;
        }
        fileCompleted[fileIndex] = true;
        fileProgress[fileIndex] = 1f;
        completedCount++;
        return completedCount + cancelledCount >= fileCount;
    }

    synchronized boolean markFileCancelled(int fileIndex) {
        if (fileIndex < 0 || fileIndex >= fileCount) {
            return false;
        }
        if (fileCompleted[fileIndex] || fileCancelled[fileIndex]) {
            return false;
        }
        fileCancelled[fileIndex] = true;
        fileProgress[fileIndex] = 0f;
        cancelledCount++;
        return true;
    }

    synchronized boolean isFileCancelled(int fileIndex) {
        if (fileIndex < 0 || fileIndex >= fileCount) {
            return false;
        }
        return fileCancelled[fileIndex];
    }

    synchronized boolean isAllFilesCancelled() {
        return fileCount > 0 && cancelledCount >= fileCount;
    }

    synchronized boolean isAllRemainingFilesCompleted() {
        return completedCount > 0 && completedCount + cancelledCount >= fileCount;
    }

    synchronized void updateFileProgress(int fileIndex, float progress) {
        if (fileIndex < 0 || fileIndex >= fileCount) {
            return;
        }
        if (fileCompleted[fileIndex] || fileCancelled[fileIndex]) {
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
}
