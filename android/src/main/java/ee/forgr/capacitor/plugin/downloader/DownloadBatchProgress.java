package ee.forgr.capacitor.plugin.downloader;

final class DownloadBatchProgress {

    private DownloadBatchProgress() {}

    static float overallProgress(float[] fileProgress, int fileCount) {
        return overallProgress(fileProgress, null, fileCount);
    }

    static float overallProgress(float[] fileProgress, boolean[] fileFailed, int fileCount) {
        if (fileCount <= 0 || fileProgress == null || fileProgress.length == 0) {
            return 0f;
        }

        float total = 0f;
        int counted = Math.min(fileCount, fileProgress.length);
        for (int index = 0; index < counted; index++) {
            if (fileFailed != null && index < fileFailed.length && fileFailed[index]) {
                total += 1f;
            } else {
                total += Math.max(0f, Math.min(1f, fileProgress[index]));
            }
        }
        return total / fileCount;
    }
}
