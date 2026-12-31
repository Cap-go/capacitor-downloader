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

    @Test
    public void normalizeNetworkWaitTimeoutDefaultsCapsAndAcceptsZero() {
        assertEquals(300_000L, DownloadConnectionRetry.DEFAULT_NETWORK_WAIT_TIMEOUT_MS);
        assertEquals(1_800_000L, DownloadConnectionRetry.MAX_NETWORK_WAIT_TIMEOUT_MS);
        assertEquals(DownloadConnectionRetry.DEFAULT_NETWORK_WAIT_TIMEOUT_MS, DownloadConnectionRetry.normalizeNetworkWaitTimeoutMs(null));
        assertEquals(0L, DownloadConnectionRetry.normalizeNetworkWaitTimeoutMs(0L));
        assertEquals(15_000L, DownloadConnectionRetry.normalizeNetworkWaitTimeoutMs(15_000L));
        assertEquals(1_800_000L, DownloadConnectionRetry.normalizeNetworkWaitTimeoutMs(1_800_000L));
        assertEquals(1_800_000L, DownloadConnectionRetry.normalizeNetworkWaitTimeoutMs(1_800_001L));
        assertEquals(1_800_000L, DownloadConnectionRetry.normalizeNetworkWaitTimeoutMs(3_600_000L));
    }

    @Test(expected = IllegalArgumentException.class)
    public void normalizeNetworkWaitTimeoutRejectsNegative() {
        DownloadConnectionRetry.normalizeNetworkWaitTimeoutMs(-1L);
    }

    @Test
    public void detectsWifiDropIoMessagesAsRetryable() {
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new IOException("Network is unreachable")));
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new IOException("Network is down")));
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new IOException("Software caused connection abort")));
        assertTrue(DownloadConnectionRetry.isRetryableConnectionFailure(new IOException("bindSocket failed: ENONET")));
        assertFalse(
            DownloadConnectionRetry.isRetryableConnectionFailure(new IOException("Could not create destination directory: Network is down"))
        );
    }
}
