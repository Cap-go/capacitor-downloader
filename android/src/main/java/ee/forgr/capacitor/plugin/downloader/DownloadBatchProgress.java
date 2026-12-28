package ee.forgr.capacitor.plugin.downloader;

final class DownloadBatchProgress {

    private DownloadBatchProgress() {}

    static float overallProgress(float[] fileProgress, int fileCount) {
        return overallProgress(fileProgress, null, fileCount);
    }

    static float overallProgress(float[] fileProgress, boolean[] fileCancelled, int fileCount) {
        if (fileCount <= 0 || fileProgress == null || fileProgress.length == 0) {
            return 0f;
        }

        float total = 0f;
        int activeCount = 0;
        int counted = Math.min(fileCount, fileProgress.length);
        for (int index = 0; index < counted; index++) {
            if (fileCancelled != null && index < fileCancelled.length && fileCancelled[index]) {
                continue;
            }
            activeCount++;
            total += Math.max(0f, Math.min(1f, fileProgress[index]));
        }
        for (int index = counted; index < fileCount; index++) {
            if (fileCancelled != null && index < fileCancelled.length && fileCancelled[index]) {
                continue;
            }
            activeCount++;
        }
        if (activeCount <= 0) {
            return 0f;
        }
        return total / activeCount;
    }
}
