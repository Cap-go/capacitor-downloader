package ee.forgr.capacitor.plugin.downloader;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DownloadBatchProgressTest {

    @Test
    public void overallProgressAveragesFiles() {
        float[] progress = { 1f, 0.5f, 0f };
        assertEquals(0.5f, DownloadBatchProgress.overallProgress(progress, 3), 0.0001f);
    }

    @Test
    public void parseFileTaskIdExtractsBatchParts() {
        DownloadBatchState.BatchIdParts parts = DownloadBatchState.parseFileTaskId("bundle#3:2");
        assertEquals("bundle", parts.batchId);
        assertEquals(3L, parts.generation);
        assertEquals(2, parts.fileIndex);
    }

    @Test
    public void markFileCompletedIsIdempotent() {
        DownloadBatchState batch = new DownloadBatchState("bundle", 2, 1L, "hidden");
        assertEquals(false, batch.markFileCompleted(0));
        assertEquals(false, batch.markFileCompleted(0));
        assertEquals(true, batch.markFileCompleted(1));
        assertEquals(true, batch.markFileCompleted(1));
    }

    @Test
    public void batchStateScalesWithLargeFileCount() {
        DownloadBatchState batch = new DownloadBatchState("bundle", 40, 1L, "hidden");
        assertEquals(40, batch.fileCount);
        batch.updateFileProgress(39, 0.5f);
        assertEquals(0.5f, batch.fileProgressAt(39), 0.0001f);
    }

    @Test
    public void overallProgressCountsFailedFilesAsSettled() {
        float[] progress = { 1f, 0f, 0.5f };
        boolean[] failed = { false, true, false };
        assertEquals((1f + 1f + 0.5f) / 3f, DownloadBatchProgress.overallProgress(progress, failed, 3), 0.0001f);
    }

    @Test
    public void markFileFailedIsIdempotentAndTracksSettlement() {
        DownloadBatchState batch = new DownloadBatchState("bundle", 2, 1L, "progress", true);
        assertTrue(batch.continueOnHttpError);
        batch.updateFileProgress(0, 0.5f);
        assertFalse(batch.markFileFailed(0));
        assertTrue(batch.isFileFailed(0));
        assertFalse(batch.isFileCompleted(0));
        assertEquals(1, batch.failedCount());
        assertEquals(0f, batch.fileProgressAt(0), 0.0001f);
        assertEquals(0.5f, batch.overallProgress(), 0.0001f);

        // Progress updates and duplicate completion/failure calls are ignored after failure.
        batch.updateFileProgress(0, 0.8f);
        assertEquals(0f, batch.fileProgressAt(0), 0.0001f);
        assertFalse(batch.markFileFailed(0));
        assertEquals(1, batch.failedCount());
        assertFalse(batch.markFileCompleted(0));
        assertTrue(batch.isFileFailed(0));

        assertTrue(batch.markFileCompleted(1));
        assertEquals(1f, batch.overallProgress(), 0.0001f);
    }

    @Test
    public void markFileFailedSettlesBatchWhenLastFileFails() {
        DownloadBatchState batch = new DownloadBatchState("bundle", 2, 1L, "progress", true);
        assertFalse(batch.markFileCompleted(0));
        assertTrue(batch.markFileFailed(1));
        assertEquals(1, batch.failedCount());
        assertEquals(1f, batch.overallProgress(), 0.0001f);
    }
}
