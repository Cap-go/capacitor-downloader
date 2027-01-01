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
    public void overallProgressExcludesCancelledFiles() {
        float[] progress = { 1f, 0.5f, 0f };
        boolean[] cancelled = { false, false, true };
        assertEquals(0.75f, DownloadBatchProgress.overallProgress(progress, cancelled, 3), 0.0001f);

        boolean[] allCancelled = { true, true, true };
        assertEquals(0f, DownloadBatchProgress.overallProgress(progress, allCancelled, 3), 0.0001f);
    }

    @Test
    public void overallProgressHandlesShortProgressArrayWithCancelledTail() {
        float[] progress = { 1f };
        boolean[] cancelled = { false, true, false };
        assertEquals(0.5f, DownloadBatchProgress.overallProgress(progress, cancelled, 3), 0.0001f);
    }

    @Test
    public void markFileCancelledIsIdempotentAndIgnoresCompletedFiles() {
        DownloadBatchState batch = new DownloadBatchState("bundle", 3, 1L, "hidden");
        assertFalse(batch.markFileCancelled(-1));
        assertFalse(batch.markFileCancelled(3));
        assertFalse(batch.markFileCompleted(0));
        assertFalse(batch.markFileCancelled(0));
        assertTrue(batch.isFileCompleted(0));
        assertFalse(batch.isFileCancelled(0));

        assertTrue(batch.markFileCancelled(1));
        assertFalse(batch.markFileCancelled(1));
        assertTrue(batch.isFileCancelled(1));
        batch.updateFileProgress(1, 0.8f);
        assertEquals(0f, batch.fileProgressAt(1), 0.0001f);
        assertFalse(batch.isAllFilesCancelled());
        assertFalse(batch.isAllRemainingFilesCompleted());

        assertTrue(batch.markFileCancelled(2));
        assertFalse(batch.isAllFilesCancelled());
        assertTrue(batch.isAllRemainingFilesCompleted());
        assertTrue(batch.markFileCompleted(2));
        assertEquals(1f, batch.overallProgress(), 0.0001f);
    }

    @Test
    public void isAllFilesCancelledDistinguishesFromRemainingCompleted() {
        DownloadBatchState batch = new DownloadBatchState("bundle", 2, 1L, "hidden");
        assertTrue(batch.markFileCancelled(0));
        assertTrue(batch.markFileCancelled(1));
        assertTrue(batch.isAllFilesCancelled());
        assertFalse(batch.isAllRemainingFilesCompleted());
        assertFalse(batch.markFileCompleted(0));
        assertEquals(0f, batch.overallProgress(), 0.0001f);
    }
}
