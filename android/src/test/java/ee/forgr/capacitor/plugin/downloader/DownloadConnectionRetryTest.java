package ee.forgr.capacitor.plugin.downloader;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import org.junit.Test;

public class DownloadConnectionRetryTest {

    @Test
    public void normalizeRetriesDefaultsToZero() {
        assertEquals(0, DownloadConnectionRetry.normalizeRetries(null));
        assertEquals(0, DownloadConnectionRetry.normalizeRetries(0));
        assertEquals(2, DownloadConnectionRetry.normalizeRetries(2));
    }

    @Test(expected = IllegalArgumentException.class)
    public void normalizeRetriesRejectsNegative() {
        DownloadConnectionRetry.normalizeRetries(-1);
    }

    @Test
    public void delayScalesWithAttemptNumber() {
        assertEquals(5_000L, DownloadConnectionRetry.delayMillisForAttempt(1));
        assertEquals(10_000L, DownloadConnectionRetry.delayMillisForAttempt(2));
        assertEquals(DownloadConnectionRetry.MAX_RETRY_DELAY_MS, DownloadConnectionRetry.delayMillisForAttempt(121));
    }

    @Test
    public void detectsRetryableConnectionFailures() {
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new SocketTimeoutException("timeout")));
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new UnknownHostException("host")));
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new SocketException("stream was reset: INTERNAL_ERROR")));
    }

    @Test
    public void filesystemMessagesAreNotConnectionFailures() {
        assertTrue(DownloadConnectionRetry.isFilesystemIoMessage("Could not create destination directory"));
        assertFalse(DownloadConnectionRetry.isRetryableConnectionFailure(new IOException("Could not move downloaded file into place")));
    }

    @Test
    public void detectsRetryableHttpStatuses() {
        int[] retryable = { 408, 429, 500, 502, 503, 504, 599 };
        for (int status : retryable) {
            assertTrue("expected retryable status " + status, DownloadConnectionRetry.isRetryableHttpStatus(status));
        }

        int[] nonRetryable = { 200, 206, 301, 302, 400, 401, 403, 404, 407, 409, 410, 422, 428, 430, 499, 600, 0, -1 };
        for (int status : nonRetryable) {
            assertFalse("expected non-retryable status " + status, DownloadConnectionRetry.isRetryableHttpStatus(status));
        }
    }

    @Test
    public void detectsEofExceptionWithNullEmptyAndNonEmptyMessagesAsRetryable() {
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new EOFException()));
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new EOFException("")));
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new EOFException("unexpected eof")));
    }

    @Test
    public void detectsWrappedEofExceptionAsRetryable() {
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new IOException("read failed", new EOFException())));
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new IOException("read failed", new EOFException(""))));
        assertTrue(
            DownloadConnectionRetry.isRetryableConnectionFailure(new IOException("outer", new IOException("inner", new EOFException())))
        );
        assertTrue(
            DownloadConnectionRetry.isRetryableConnectionFailure(
                new IOException("read failed", new UncheckedIOException(new EOFException()))
            )
        );
    }

    @Test
    public void rejectsNonRetryableAndFilesystemErrorsEvenWithEofCause() {
        assertFalse(DownloadConnectionRetry.isRetryableConnectionFailure(null));
        assertFalse(DownloadConnectionRetry.isRetryableConnectionFailure(new IOException()));
        assertFalse(DownloadConnectionRetry.isRetryableConnectionFailure(new IOException("")));
        assertFalse(DownloadConnectionRetry.isRetryableConnectionFailure(new IOException("No space left on device")));
        assertFalse(DownloadConnectionRetry.isRetryableConnectionFailure(new FileNotFoundException("/tmp/missing")));
        assertFalse(DownloadConnectionRetry.isRetryableConnectionFailure(new EOFException("Could not move downloaded file into place")));
        assertFalse(
            DownloadConnectionRetry.isRetryableConnectionFailure(
                new IOException("Could not move downloaded file into place", new EOFException())
            )
        );
        assertFalse(
            DownloadConnectionRetry.isRetryableConnectionFailure(
                new IOException("outer", new IOException("Could not create destination directory", new EOFException()))
            )
        );
        EOFException eofWrappingFilesystem = new EOFException();
        eofWrappingFilesystem.initCause(new IOException("Could not move downloaded file into place"));
        assertFalse(DownloadConnectionRetry.isRetryableConnectionFailure(eofWrappingFilesystem));
    }

    @Test
    public void handlesCyclicCauseChainsWithoutStackOverflow() {
        IOException first = new IOException("first");
        IOException second = new IOException("second", first);
        first.initCause(second);
        assertFalse(DownloadConnectionRetry.isRetryableConnectionFailure(first));
    }
}
