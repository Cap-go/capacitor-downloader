package ee.forgr.capacitor.plugin.downloader;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import com.getcapacitor.JSObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public class OkHttpDownloadExecutor {

    public static final long TRACKED_DOWNLOAD_ID = -2L;
    static final long PROGRESS_REPORT_INTERVAL_MS = 250L;
    private static final long PROGRESS_REPORT_INTERVAL_NS = TimeUnit.MILLISECONDS.toNanos(PROGRESS_REPORT_INTERVAL_MS);
    private static final int MAX_CONCURRENT_TRANSFERS = 4;
    private static final long WIFI_DISCOVERY_WAIT_MS = 1_500L;
    private static final long WIFI_DISCOVERY_POLL_MS = 50L;
    private static final long WIFI_WAIT_CALLBACK_POLL_MS = 500L;
    private static final long WIFI_CALLBACK_REGISTER_BACKOFF_MS = 5_000L;

    public enum State {
        PENDING,
        RUNNING,
        DONE,
        ERROR,
        CANCELLED
    }

    public static final class ActiveDownload {

        public final String id;
        public volatile State state = State.PENDING;
        public volatile float progress;
        public volatile long bytesWritten;
        public volatile long bytesTotal;
        public volatile String errorMessage;
        public volatile int httpStatusCode;
        public volatile Call call;
        public volatile File tempFile;
        public volatile File committedDestination;
        public volatile Network boundWifiNetwork;
        public final AtomicBoolean cancelled = new AtomicBoolean(false);

        ActiveDownload(String id) {
            this.id = id;
        }
    }

    private final OkHttpClient defaultClient;
    private final Map<String, ActiveDownload> activeDownloads = new ConcurrentHashMap<>();
    private final Semaphore transferSlots = new Semaphore(MAX_CONCURRENT_TRANSFERS, true);
    private final Context context;
    private final ConnectivityManager connectivityManager;
    private final LongSupplier monotonicTimeNs;
    private final Set<Network> trackedWifiNetworks = ConcurrentHashMap.newKeySet();
    private final Object wifiWaitLock = new Object();
    private final ConnectivityManager.NetworkCallback wifiNetworkCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            trackedWifiNetworks.add(network);
            signalWifiStateChanged();
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities networkCapabilities) {
            if (
                network != null &&
                networkCapabilities != null &&
                networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ) {
                trackedWifiNetworks.add(network);
            } else if (network != null) {
                trackedWifiNetworks.remove(network);
            }
            signalWifiStateChanged();
        }

        @Override
        public void onLost(Network network) {
            trackedWifiNetworks.remove(network);
            signalWifiStateChanged();
        }
    };
    private final Object wifiNetworkCallbackLock = new Object();
    private volatile boolean shutdown;
    private volatile boolean wifiNetworkCallbackRegistered;
    private boolean wifiCallbackBackoffActive;
    private long wifiCallbackBackoffStartNanos;
    private volatile Boolean wifiNetworkCallbackSupported;

    public OkHttpDownloadExecutor(Context context) {
        this(context, defaultHttpClient(), System::nanoTime);
    }

    OkHttpDownloadExecutor(Context context, LongSupplier monotonicTimeNs) {
        this(context, defaultHttpClient(), monotonicTimeNs);
    }

    OkHttpDownloadExecutor(Context context, OkHttpClient defaultClient) {
        this(context, defaultClient, System::nanoTime);
    }

    OkHttpDownloadExecutor(Context context, OkHttpClient defaultClient, LongSupplier monotonicTimeNs) {
        this.context = context.getApplicationContext();
        this.connectivityManager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.defaultClient = Objects.requireNonNull(defaultClient, "defaultClient");
        this.monotonicTimeNs = monotonicTimeNs != null ? monotonicTimeNs : System::nanoTime;
    }

    private static OkHttpClient defaultHttpClient() {
        return new OkHttpClient.Builder().followRedirects(true).followSslRedirects(false).build();
    }

    public ActiveDownload getActive(String id) {
        return activeDownloads.get(id);
    }

    public long[] progressBytes(String id) {
        ActiveDownload active = activeDownloads.get(id);
        if (active == null) {
            return new long[] { 0L, 0L };
        }
        return new long[] { active.bytesWritten, active.bytesTotal };
    }

    int availableTransferSlots() {
        return transferSlots.availablePermits();
    }

    /**
     * Reserve an in-memory slot before the transfer id is published to JS. Prevents a race where
     * {@code stop()} runs between marker publication and worker registration.
     */
    public ActiveDownload beginTransfer(String id) {
        ActiveDownload active = new ActiveDownload(id);
        active.state = State.PENDING;
        return activeDownloads.putIfAbsent(id, active) == null ? active : null;
    }

    public void abandonTransfer(ActiveDownload reserved) {
        if (reserved == null) {
            return;
        }
        reserved.cancelled.set(true);
        signalWifiStateChanged();
        if (activeDownloads.remove(reserved.id, reserved)) {
            Call call = reserved.call;
            if (call != null) {
                call.cancel();
            }
        }
    }

    public void start(
        ActiveDownload reserved,
        String url,
        File destinationFile,
        JSObject headers,
        String network,
        int maxRetries,
        String lengthHeader,
        ProgressReporter reporter,
        CompletionListener completionListener
    ) {
        start(
            reserved,
            url,
            destinationFile,
            headers,
            network,
            maxRetries,
            DownloadConnectionRetry.DEFAULT_NETWORK_WAIT_TIMEOUT_MS,
            lengthHeader,
            reporter,
            completionListener
        );
    }

    public void start(
        ActiveDownload reserved,
        String url,
        File destinationFile,
        JSObject headers,
        String network,
        int maxRetries,
        long networkWaitTimeoutMs,
        String lengthHeader,
        ProgressReporter reporter,
        CompletionListener completionListener
    ) {
        if (reserved == null) {
            throw new IllegalArgumentException("Download reservation required");
        }
        final String id = reserved.id;
        if (activeDownloads.get(id) != reserved) {
            completionListener.onFinished(id, false, true, null);
            return;
        }
        ActiveDownload active = reserved;

        boolean acquired = false;
        try {
            transferSlots.acquire();
            acquired = true;

            synchronized (active) {
                if (active.cancelled.get()) {
                    finishCancelled(active, null, id, completionListener);
                    return;
                }
            }
            if (activeDownloads.get(id) != active) {
                finishCancelled(active, null, id, completionListener);
                return;
            }

            try {
                ensureDestinationParentDirectory(destinationFile);
            } catch (IOException setupError) {
                active.state = State.ERROR;
                active.errorMessage =
                    setupError.getMessage() != null && !setupError.getMessage().isEmpty() ? setupError.getMessage() : "Download failed";
                completionListener.onFinished(id, false, false, active.errorMessage);
                return;
            }
            File parent = destinationFile.getParentFile();

            int retriesRemaining = Math.max(0, maxRetries);
            int connectionFailureAttempt = 0;
            final boolean shouldWaitForWifi = "wifi-only".equals(network) && maxRetries > 0 && networkWaitTimeoutMs > 0L;

            attemptLoop: while (true) {
                File tempFile = null;
                try {
                    active.httpStatusCode = 0;
                    synchronized (active) {
                        if (active.cancelled.get()) {
                            finishCancelled(active, null, id, completionListener);
                            return;
                        }
                    }

                    Network wifiNetwork = null;
                    if ("wifi-only".equals(network)) {
                        wifiNetwork = resolveWifiNetworkForTransfer(network, active, shouldWaitForWifi ? networkWaitTimeoutMs : 0L);
                        if (active.cancelled.get()) {
                            finishCancelled(active, null, id, completionListener);
                            return;
                        }
                        if (Thread.currentThread().isInterrupted()) {
                            active.state = State.ERROR;
                            active.errorMessage = "Download interrupted";
                            completionListener.onFinished(id, false, false, active.errorMessage);
                            return;
                        }
                        if (wifiNetwork == null || !isWifiNetworkUsable(wifiNetwork)) {
                            active.state = State.ERROR;
                            active.errorMessage = shutdown
                                ? "Download manager is shutting down"
                                : shouldWaitForWifi
                                  ? "Wi-Fi required for this download (timed out waiting for Wi-Fi)"
                                  : "Wi-Fi required for this download";
                            completionListener.onFinished(id, false, false, active.errorMessage);
                            return;
                        }
                        active.boundWifiNetwork = wifiNetwork;
                    } else {
                        active.boundWifiNetwork = null;
                    }
                    OkHttpClient client = buildClientForNetwork(network, wifiNetwork);

                    Request.Builder requestBuilder = new Request.Builder().url(url);
                    if (headers != null) {
                        Iterator<String> it = headers.keys();
                        if (it != null) {
                            while (it.hasNext()) {
                                String key = it.next();
                                requestBuilder.addHeader(key, headers.getString(key));
                            }
                        }
                    }

                    Request request = requestBuilder.build();
                    Call call = client.newCall(request);
                    synchronized (active) {
                        if (active.cancelled.get()) {
                            call.cancel();
                            finishCancelled(active, null, id, completionListener);
                            return;
                        }
                        active.call = call;
                    }
                    active.state = State.RUNNING;
                    active.bytesWritten = 0L;
                    active.bytesTotal = 0L;
                    active.progress = 0f;

                    tempFile = createTempDownloadFile(destinationFile, parent);
                    active.tempFile = tempFile;

                    try (Response response = call.execute()) {
                        if (active.cancelled.get()) {
                            finishCancelled(active, tempFile, id, completionListener);
                            return;
                        }

                        if (url.regionMatches(true, 0, "https:", 0, 6) && !response.request().url().isHttps()) {
                            active.state = State.ERROR;
                            active.errorMessage = "HTTPS to HTTP redirect is not allowed";
                            tempFile.delete();
                            completionListener.onFinished(id, false, false, active.errorMessage);
                            return;
                        }

                        int code = response.code();
                        if (code == 206) {
                            active.state = State.ERROR;
                            active.httpStatusCode = code;
                            active.errorMessage = "Partial content (HTTP 206) is not supported";
                            tempFile.delete();
                            completionListener.onFinished(id, false, false, active.errorMessage);
                            return;
                        }

                        if (!response.isSuccessful()) {
                            active.state = State.ERROR;
                            active.httpStatusCode = code;
                            active.errorMessage = "HTTP " + code;
                            tempFile.delete();
                            completionListener.onFinished(id, false, false, active.errorMessage);
                            return;
                        }

                        ResponseBody body = response.body();
                        if (body == null) {
                            active.state = State.ERROR;
                            active.errorMessage = "Empty response body";
                            tempFile.delete();
                            completionListener.onFinished(id, false, false, active.errorMessage);
                            return;
                        }

                        long total = DownloadExpectedLength.resolveTotalBytes(response, body, lengthHeader);
                        active.bytesTotal = total;

                        try (InputStream input = body.byteStream(); FileOutputStream output = new FileOutputStream(tempFile)) {
                            byte[] buffer = new byte[8192];
                            long written = 0L;
                            int read;
                            int lastReportedPercent = -1;
                            boolean hasReportedProgress = false;
                            long lastReportedAtNs = 0L;
                            while ((read = input.read(buffer)) != -1) {
                                if (active.cancelled.get()) {
                                    finishCancelled(active, tempFile, id, completionListener);
                                    return;
                                }
                                output.write(buffer, 0, read);
                                written += read;
                                active.bytesWritten = written;
                                if (total > 0) {
                                    active.progress = Math.min(1f, (float) written / (float) total);
                                }
                                int percent = (int) (active.progress * 100f);
                                if (percent != lastReportedPercent && percent < 100) {
                                    long nowNs = monotonicTimeNs.getAsLong();
                                    if (!hasReportedProgress || nowNs - lastReportedAtNs >= PROGRESS_REPORT_INTERVAL_NS) {
                                        lastReportedPercent = percent;
                                        lastReportedAtNs = nowNs;
                                        hasReportedProgress = true;
                                        reporter.reportProgress(id, active.progress);
                                    }
                                }
                            }
                        }

                        if (!commitTempToDestination(active, tempFile, destinationFile)) {
                            finishCancelled(active, tempFile, id, completionListener);
                            return;
                        }
                        tempFile = null;

                        reporter.reportProgress(id, 1f);
                        completionListener.onFinished(id, true, false, null);
                        return;
                    }
                } catch (IOException e) {
                    if (tempFile != null && tempFile.exists()) {
                        tempFile.delete();
                    }
                    active.tempFile = null;
                    if (active.cancelled.get()) {
                        active.state = State.CANCELLED;
                        completionListener.onFinished(id, false, true, null);
                        return;
                    }
                    String message = e.getMessage();
                    if (DownloadConnectionRetry.isFilesystemIoMessage(message)) {
                        active.state = State.ERROR;
                        active.errorMessage = message != null && !message.isEmpty() ? message : "Download failed";
                        completionListener.onFinished(id, false, false, active.errorMessage);
                        return;
                    }
                    boolean wifiDropped =
                        "wifi-only".equals(network) && (active.boundWifiNetwork == null || !isWifiNetworkUsable(active.boundWifiNetwork));
                    if ((DownloadConnectionRetry.isRetryableConnectionFailure(e) || wifiDropped) && retriesRemaining > 0) {
                        connectionFailureAttempt++;
                        active.bytesWritten = 0L;
                        active.bytesTotal = 0L;
                        active.progress = 0f;
                        reporter.reportProgress(id, 0f);
                        long delayMs = DownloadConnectionRetry.delayMillisForAttempt(connectionFailureAttempt);
                        long slept = 0L;
                        while (slept < delayMs) {
                            if (active.cancelled.get()) {
                                active.state = State.CANCELLED;
                                completionListener.onFinished(id, false, true, null);
                                return;
                            }
                            if (shutdown) {
                                active.state = State.ERROR;
                                active.errorMessage = "Download manager is shutting down";
                                completionListener.onFinished(id, false, false, active.errorMessage);
                                return;
                            }
                            long slice = Math.min(200L, delayMs - slept);
                            try {
                                Thread.sleep(slice);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                active.state = State.ERROR;
                                active.errorMessage = "Download interrupted";
                                completionListener.onFinished(id, false, false, active.errorMessage);
                                return;
                            }
                            slept += slice;
                        }
                        retriesRemaining--;
                        continue attemptLoop;
                    }
                    active.state = State.ERROR;
                    active.errorMessage = message != null && !message.isEmpty() ? message : "Download failed";
                    completionListener.onFinished(id, false, false, active.errorMessage);
                    return;
                } catch (RuntimeException e) {
                    activeDownloads.remove(id, active);
                    throw e;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            activeDownloads.remove(id, active);
            active.state = State.ERROR;
            active.errorMessage = "Download interrupted";
            completionListener.onFinished(id, false, false, active.errorMessage);
        } finally {
            if (acquired) {
                transferSlots.release();
            }
        }
    }

    private boolean commitTempToDestination(ActiveDownload active, File tempFile, File destinationFile) throws IOException {
        synchronized (active) {
            if (active.cancelled.get()) {
                tempFile.delete();
                active.state = State.CANCELLED;
                return false;
            }
            active.tempFile = null;
            if (destinationFile.exists() && !destinationFile.delete()) {
                throw new IOException("Could not replace existing destination file");
            }
            if (active.cancelled.get()) {
                tempFile.delete();
                active.state = State.CANCELLED;
                return false;
            }
            if (!tempFile.renameTo(destinationFile)) {
                throw new IOException("Could not move downloaded file into place");
            }
            if (active.cancelled.get()) {
                destinationFile.delete();
                active.state = State.CANCELLED;
                return false;
            }
            active.committedDestination = destinationFile;
            active.bytesWritten = destinationFile.length();
            active.progress = 1f;
            active.state = State.DONE;
            return true;
        }
    }

    private void finishCancelled(ActiveDownload active, File tempFile, String id, CompletionListener completionListener) {
        active.state = State.CANCELLED;
        File toDelete = tempFile;
        if (toDelete == null) {
            synchronized (active) {
                toDelete = active.tempFile;
            }
        }
        if (toDelete != null && toDelete.exists()) {
            toDelete.delete();
        }
        completionListener.onFinished(id, false, true, null);
    }

    static void ensureDestinationParentDirectory(File destinationFile) throws IOException {
        File parent = destinationFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Could not create destination directory");
        }
    }

    private static File createTempDownloadFile(File destinationFile, File parent) throws IOException {
        String baseName = destinationFile.getName();
        if (baseName.isEmpty()) {
            baseName = "download";
        }
        String prefix = baseName.length() >= 3 ? baseName : "dl" + baseName;
        if (prefix.length() < 3) {
            prefix = "cap";
        }
        return File.createTempFile(prefix + "-", ".capgo-download", parent != null ? parent : destinationFile.getParentFile());
    }

    private OkHttpClient buildClientForNetwork(String network, Network wifiNetwork) {
        if (!"wifi-only".equals(network)) {
            return defaultClient;
        }
        if (wifiNetwork == null) {
            throw new IllegalStateException("Wi-Fi required for this download");
        }
        return defaultClient.newBuilder().socketFactory(new NetworkBoundSocketFactory(wifiNetwork)).build();
    }

    private void signalWifiStateChanged() {
        synchronized (wifiWaitLock) {
            wifiWaitLock.notifyAll();
        }
    }

    Network resolveWifiNetworkForTransfer(String network) {
        return resolveWifiNetworkForTransfer(network, null, 0L);
    }

    Network resolveWifiNetworkForTransfer(String network, ActiveDownload active, long waitTimeoutMs) {
        if (!"wifi-only".equals(network)) {
            return null;
        }
        return findWifiNetwork(active, waitTimeoutMs);
    }

    private boolean wifiNetworkCallbacksSupported() {
        if (wifiNetworkCallbackSupported != null) {
            return wifiNetworkCallbackSupported;
        }
        boolean supported;
        try {
            new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
            supported = true;
        } catch (Throwable ignored) {
            supported = false;
        }
        wifiNetworkCallbackSupported = supported;
        return supported;
    }

    private void ensureWifiNetworkCallback() {
        synchronized (wifiNetworkCallbackLock) {
            if (shutdown || wifiNetworkCallbackRegistered || connectivityManager == null || !wifiNetworkCallbacksSupported()) {
                return;
            }
            long nowNanos = System.nanoTime();
            if (
                wifiCallbackBackoffActive &&
                TimeUnit.NANOSECONDS.toMillis(nowNanos - wifiCallbackBackoffStartNanos) < WIFI_CALLBACK_REGISTER_BACKOFF_MS
            ) {
                return;
            }
            try {
                NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
                connectivityManager.registerNetworkCallback(request, wifiNetworkCallback);
                wifiNetworkCallbackRegistered = true;
                wifiCallbackBackoffActive = false;
            } catch (RuntimeException registrationFailure) {
                wifiCallbackBackoffActive = true;
                wifiCallbackBackoffStartNanos = nowNanos;
            }
        }
    }

    private Network findWifiNetwork(ActiveDownload active, long waitTimeoutMs) {
        if (shutdown || connectivityManager == null) {
            return null;
        }
        Network activeNetwork = connectivityManager.getActiveNetwork();
        if (activeNetwork != null && isWifiNetworkUsable(activeNetwork)) {
            return activeNetwork;
        }
        ensureWifiNetworkCallback();
        Network tracked = firstUsableTrackedWifiNetwork();
        if (tracked != null) {
            return tracked;
        }
        long effectiveWaitMs = waitTimeoutMs > 0L ? waitTimeoutMs : wifiNetworkCallbackRegistered ? WIFI_DISCOVERY_WAIT_MS : 0L;
        if (effectiveWaitMs <= 0L) {
            return null;
        }
        long startNanos = System.nanoTime();
        while (true) {
            if (shutdown || (active != null && active.cancelled.get())) {
                return null;
            }
            activeNetwork = connectivityManager.getActiveNetwork();
            if (activeNetwork != null && isWifiNetworkUsable(activeNetwork)) {
                return activeNetwork;
            }
            if (!wifiNetworkCallbackRegistered) {
                ensureWifiNetworkCallback();
            }
            tracked = firstUsableTrackedWifiNetwork();
            if (tracked != null) {
                return tracked;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            long remainingMs = effectiveWaitMs - elapsedMs;
            if (remainingMs <= 0L) {
                return null;
            }
            long pollMs = wifiNetworkCallbackRegistered ? WIFI_WAIT_CALLBACK_POLL_MS : WIFI_DISCOVERY_POLL_MS;
            long waitSliceMs = Math.min(pollMs, remainingMs);
            synchronized (wifiWaitLock) {
                if (shutdown || (active != null && active.cancelled.get())) {
                    return null;
                }
                try {
                    wifiWaitLock.wait(waitSliceMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    private Network firstUsableTrackedWifiNetwork() {
        for (Network network : trackedWifiNetworks) {
            if (network != null && isWifiNetworkUsable(network)) {
                return network;
            }
        }
        return null;
    }

    public void shutdown() {
        synchronized (wifiNetworkCallbackLock) {
            shutdown = true;
            if (wifiNetworkCallbackRegistered && connectivityManager != null) {
                try {
                    connectivityManager.unregisterNetworkCallback(wifiNetworkCallback);
                } catch (RuntimeException ignored) {
                    // Already unregistered or process is tearing down.
                }
                wifiNetworkCallbackRegistered = false;
            }
            trackedWifiNetworks.clear();
        }
        signalWifiStateChanged();
    }

    public boolean cancelUnlessCommitted(String id, File destinationFile) {
        ActiveDownload active = activeDownloads.get(id);
        if (active == null) {
            return false;
        }
        synchronized (active) {
            if (active.state == State.DONE) {
                return false;
            }
        }
        return cancelUnlessCommittedLocked(active, id, destinationFile);
    }

    private boolean cancelUnlessCommittedLocked(ActiveDownload active, String id, File destinationFile) {
        synchronized (active) {
            if (active.state == State.DONE || active.cancelled.get()) {
                return false;
            }
            active.cancelled.set(true);
        }
        signalWifiStateChanged();
        Call call = active.call;
        if (call != null) {
            call.cancel();
        }
        synchronized (active) {
            if (active.state == State.DONE) {
                return false;
            }
            File temp = active.tempFile;
            if (temp != null && temp.exists()) {
                temp.delete();
            }
            File committed = active.committedDestination;
            if (committed != null && committed.exists()) {
                committed.delete();
            }
        }
        activeDownloads.remove(id, active);
        return true;
    }

    public boolean cancel(String id, File destinationFile) {
        ActiveDownload active = activeDownloads.get(id);
        if (active == null) {
            if (destinationFile != null && destinationFile.exists()) {
                return destinationFile.delete();
            }
            return false;
        }
        active.cancelled.set(true);
        signalWifiStateChanged();
        Call call = active.call;
        if (call != null) {
            call.cancel();
        }
        synchronized (active) {
            File temp = active.tempFile;
            if (temp != null && temp.exists()) {
                temp.delete();
            }
            File committed = active.committedDestination;
            if (committed != null && committed.exists()) {
                committed.delete();
            } else if (destinationFile != null && destinationFile.exists() && active.state == State.DONE) {
                destinationFile.delete();
            }
        }
        activeDownloads.remove(id, active);
        return true;
    }

    public void clearCompleted(String id) {
        ActiveDownload active = activeDownloads.get(id);
        if (active != null) {
            clearCompleted(active);
        }
    }

    public void clearCompleted(ActiveDownload reserved) {
        if (reserved == null) {
            return;
        }
        if (reserved.state == State.DONE || reserved.state == State.ERROR || reserved.state == State.CANCELLED) {
            activeDownloads.remove(reserved.id, reserved);
        }
    }

    public boolean isWifiSatisfied(String network) {
        if (!"wifi-only".equals(network)) {
            return true;
        }
        try {
            Network wifi = resolveWifiNetworkForTransfer(network);
            return wifi != null && isWifiNetworkUsable(wifi);
        } catch (RuntimeException discoveryFailure) {
            return false;
        }
    }

    private boolean isWifiNetworkUsable(Network network) {
        if (connectivityManager == null || network == null) {
            return false;
        }
        NetworkCapabilities capabilities = connectivityManager.getNetworkCapabilities(network);
        return (
            capabilities != null &&
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        );
    }

    public interface ProgressReporter {
        void reportProgress(String id, float progress);
    }

    public interface CompletionListener {
        void onFinished(String id, boolean success, boolean cancelled, String errorMessage);
    }
}
