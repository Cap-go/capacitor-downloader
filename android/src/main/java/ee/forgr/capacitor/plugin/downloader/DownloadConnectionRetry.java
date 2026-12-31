package ee.forgr.capacitor.plugin.downloader;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;
import javax.net.ssl.SSLException;

final class DownloadConnectionRetry {

    static final long MAX_RETRY_DELAY_MS = 600_000L;
    static final long DEFAULT_NETWORK_WAIT_TIMEOUT_MS = 300_000L;
    // 30 minutes cap (explicitly requested in PR #172); default remains 5 minutes.
    static final long MAX_NETWORK_WAIT_TIMEOUT_MS = 1_800_000L;

    private DownloadConnectionRetry() {}

    static int normalizeRetries(Integer raw) {
        if (raw == null) {
            return 0;
        }
        if (raw < 0) {
            throw new IllegalArgumentException("retries must be >= 0");
        }
        return raw;
    }

    static long normalizeNetworkWaitTimeoutMs(Long raw) {
        if (raw == null) {
            return DEFAULT_NETWORK_WAIT_TIMEOUT_MS;
        }
        if (raw < 0L) {
            throw new IllegalArgumentException("networkWaitTimeoutMs must be >= 0");
        }
        return Math.min(raw, MAX_NETWORK_WAIT_TIMEOUT_MS);
    }

    static long delayMillisForAttempt(int connectionFailureAttempt) {
        long delay = 5_000L * (long) connectionFailureAttempt;
        return Math.min(delay, MAX_RETRY_DELAY_MS);
    }

    static boolean isRetryableConnectionFailure(IOException error) {
        if (error == null) {
            return false;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean retryable = false;
        Throwable current = error;
        while (current != null && visited.add(current)) {
            if (isFilesystemIoMessage(current.getMessage())) {
                return false;
            }
            if (!retryable && current instanceof IOException ioError && isDirectRetryableConnectionFailure(ioError)) {
                retryable = true;
            }
            current = current.getCause();
        }
        return retryable;
    }

    private static boolean isDirectRetryableConnectionFailure(IOException error) {
        if (error instanceof EOFException) {
            return true;
        }
        if (error instanceof SocketTimeoutException) {
            return true;
        }
        if (error instanceof SocketException) {
            return true;
        }
        if (error instanceof UnknownHostException) {
            return true;
        }
        if (error instanceof ConnectException) {
            return true;
        }
        if (error instanceof SSLException) {
            return true;
        }
        String message = error.getMessage();
        if (message != null) {
            String lower = message.toLowerCase(Locale.ROOT);
            if (
                lower.contains("stream was reset") ||
                lower.contains("connection reset") ||
                lower.contains("unexpected end of stream") ||
                lower.contains("failed to connect") ||
                lower.contains("broken pipe") ||
                lower.contains("network is unreachable") ||
                lower.contains("network is down") ||
                lower.contains("software caused connection abort") ||
                lower.contains("bindsocket failed")
            ) {
                return true;
            }
        }
        return false;
    }

    static boolean isFilesystemIoMessage(String message) {
        if (message == null) {
            return false;
        }
        return (
            message.startsWith("Could not create destination directory") ||
            message.startsWith("Could not replace existing destination file") ||
            message.startsWith("Could not move downloaded file into place")
        );
    }
}
