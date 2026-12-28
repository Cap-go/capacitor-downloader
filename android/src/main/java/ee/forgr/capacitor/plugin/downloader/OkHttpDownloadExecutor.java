package ee.forgr.capacitor.plugin.downloader;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import com.getcapacitor.JSObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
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

    private static final class TransferSession {

        final ActiveDownload active;
        final String url;
        final File destinationFile;
        final JSObject headers;
        final String network;
        final int maxRetries;
        final long maxNetworkWaitNanos;
        final String lengthHeader;
        final ProgressReporter reporter;
        final CompletionListener completionListener;
        final Executor resubmitExecutor;
        final boolean shouldWaitForWifi;
        boolean parentDirEnsured;
        File parentDir;
        int retriesRemaining;
        int connectionFailureAttempt;
        long totalNetworkWaitConsumedNanos;

        TransferSession(
            ActiveDownload active,
            String url,
            File destinationFile,
            JSObject headers,
            String network,
            int maxRetries,
            long networkWaitTimeoutMs,
            String lengthHeader,
            ProgressReporter reporter,
            CompletionListener completionListener,
            Executor resubmitExecutor
        ) {
            this.active = active;
            this.url = url;
            this.destinationFile = destinationFile;
            this.headers = headers;
            this.network = network;
            this.maxRetries = Math.max(0, maxRetries);
            this.maxNetworkWaitNanos = networkWaitTimeoutMs > 0L ? TimeUnit.MILLISECONDS.toNanos(networkWaitTimeoutMs) : 0L;
            this.lengthHeader = lengthHeader;
            this.reporter = reporter;
            this.completionListener = completionListener;
            this.resubmitExecutor = resubmitExecutor;
            this.shouldWaitForWifi = "wifi-only".equals(network) && this.maxRetries > 0 && this.maxNetworkWaitNanos > 0L;
            this.retriesRemaining = this.maxRetries;
        }

        long remainingNetworkWaitNanos() {
            return Math.max(0L, maxNetworkWaitNanos - totalNetworkWaitConsumedNanos);
        }

        void addNetworkWaitNanos(long elapsedNanos) {
            if (elapsedNanos > 0L) {
                totalNetworkWaitConsumedNanos = Math.min(maxNetworkWaitNanos, totalNetworkWaitConsumedNanos + elapsedNanos);
            }
        }
    }

    private static final class ParkedTransfer {

        final TransferSession session;
        final boolean waitingForWifi;
        final long waitStartNanos;
        final AtomicBoolean claimed = new AtomicBoolean(false);
        ScheduledFuture<?> timeoutFuture;

        ParkedTransfer(TransferSession session, boolean waitingForWifi, long waitStartNanos) {
            this.session = session;
            this.waitingForWifi = waitingForWifi;
            this.waitStartNanos = waitStartNanos;
        }
    }

    private final OkHttpClient defaultClient;
    private final Map<String, ActiveDownload> activeDownloads = new ConcurrentHashMap<>();
    private final Map<String, ParkedTransfer> parkedTransfers = new ConcurrentHashMap<>();
    private final Object parkLock = new Object();
    private ScheduledFuture<?> sharedWifiPollFuture;
    private long sharedWifiPollIntervalMs;
    private final ScheduledThreadPoolExecutor wifiWaitScheduler;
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
            signalWifiStateChanged(true);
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
                signalWifiStateChanged(true);
            } else {
                if (network != null) {
                    trackedWifiNetworks.remove(network);
                }
                signalWifiStateChanged(false);
            }
        }

        @Override
        public void onLost(Network network) {
            trackedWifiNetworks.remove(network);
            signalWifiStateChanged(false);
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
        Context appContext = context.getApplicationContext();
        this.context = appContext != null ? appContext : context;
        this.connectivityManager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.defaultClient = Objects.requireNonNull(defaultClient, "defaultClient");
        this.monotonicTimeNs = monotonicTimeNs != null ? monotonicTimeNs : System::nanoTime;
        this.wifiWaitScheduler = new ScheduledThreadPoolExecutor(1, (runnable) -> {
            Thread thread = new Thread(runnable, "capgo-okhttp-wifi-wait");
            thread.setDaemon(true);
            return thread;
        });
        this.wifiWaitScheduler.setRemoveOnCancelPolicy(true);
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

    int parkedTransferCount() {
        return parkedTransfers.size();
    }

    boolean hasActiveSharedWifiPollForTests() {
        synchronized (parkLock) {
            return sharedWifiPollFuture != null;
        }
    }

    long sharedWifiPollIntervalMsForTests() {
        synchronized (parkLock) {
            return sharedWifiPollIntervalMs;
        }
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
        cancelParkedTransfer(reserved, false);
        signalWifiStateChanged(false);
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
            completionListener,
            null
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
        start(
            reserved,
            url,
            destinationFile,
            headers,
            network,
            maxRetries,
            networkWaitTimeoutMs,
            lengthHeader,
            reporter,
            completionListener,
            null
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
        CompletionListener completionListener,
        Executor resubmitExecutor
    ) {
        if (reserved == null) {
            throw new IllegalArgumentException("Download reservation required");
        }
        final String id = reserved.id;
        if (activeDownloads.get(id) != reserved) {
            completionListener.onFinished(id, false, true, null);
            return;
        }
        TransferSession session = new TransferSession(
            reserved,
            url,
            destinationFile,
            headers,
            network,
            maxRetries,
            networkWaitTimeoutMs,
            lengthHeader,
            reporter,
            completionListener,
            resubmitExecutor
        );
        runSession(session);
    }

    private void runSession(TransferSession session) {
        final ActiveDownload active = session.active;
        final String id = active.id;
        final CompletionListener completionListener = session.completionListener;

        attemptLoop: while (true) {
            if (active.cancelled.get() || activeDownloads.get(id) != active) {
                finishCancelled(active, null, id, completionListener);
                return;
            }
            if (shutdown) {
                failWithError(active, "Download manager is shutting down", completionListener);
                return;
            }

            if (!session.parentDirEnsured) {
                try {
                    ensureDestinationParentDirectory(session.destinationFile);
                    session.parentDir = session.destinationFile.getParentFile();
                    session.parentDirEnsured = true;
                } catch (IOException setupError) {
                    failWithError(active, setupError.getMessage(), completionListener);
                    return;
                }
            }

            Network wifiNetwork = null;
            if ("wifi-only".equals(session.network)) {
                try {
                    wifiNetwork = findUsableWifiNetworkImmediate();
                    if (wifiNetwork == null) {
                        if (session.shouldWaitForWifi) {
                            long remainingWaitNanos = session.remainingNetworkWaitNanos();
                            if (remainingWaitNanos <= 0L) {
                                failWithError(active, wifiTimeoutMessage(), completionListener);
                                return;
                            }
                            if (session.resubmitExecutor != null) {
                                parkForWifi(session, remainingWaitNanos);
                                return;
                            }
                            long waitStartNanos = System.nanoTime();
                            wifiNetwork = waitForWifiNetworkSync(active, remainingWaitNanos);
                            session.addNetworkWaitNanos(System.nanoTime() - waitStartNanos);
                        } else {
                            wifiNetwork = findWifiNetworkLegacyDiscovery();
                        }
                    }
                    if (active.cancelled.get() || activeDownloads.get(id) != active) {
                        finishCancelled(active, null, id, completionListener);
                        return;
                    }
                    if (Thread.currentThread().isInterrupted()) {
                        failWithError(active, "Download interrupted", completionListener);
                        return;
                    }
                    if (shutdown) {
                        failWithError(active, "Download manager is shutting down", completionListener);
                        return;
                    }
                    if (wifiNetwork == null || !isWifiNetworkUsable(wifiNetwork)) {
                        if (session.shouldWaitForWifi && session.remainingNetworkWaitNanos() > 0L) {
                            if (!pauseAfterWifiFlap(session)) {
                                return;
                            }
                            continue attemptLoop;
                        }
                        failWithError(
                            active,
                            session.shouldWaitForWifi ? wifiTimeoutMessage() : "Wi-Fi required for this download",
                            completionListener
                        );
                        return;
                    }
                } catch (SecurityException securityException) {
                    failWithError(active, missingNetworkStatePermissionMessage(securityException), completionListener);
                    return;
                }
            }

            boolean acquired = false;
            long pendingRetryDelayMs = 0L;
            boolean resumeAfterWifiFlap = false;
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
                if (shutdown) {
                    failWithError(active, "Download manager is shutting down", completionListener);
                    return;
                }

                active.httpStatusCode = 0;
                if ("wifi-only".equals(session.network)) {
                    boolean usable;
                    try {
                        usable = isWifiNetworkUsable(wifiNetwork);
                    } catch (SecurityException securityException) {
                        failWithError(active, missingNetworkStatePermissionMessage(securityException), completionListener);
                        return;
                    }
                    if (!usable) {
                        resumeAfterWifiFlap = true;
                    } else {
                        active.boundWifiNetwork = wifiNetwork;
                    }
                } else {
                    active.boundWifiNetwork = null;
                }

                if (!resumeAfterWifiFlap) {
                    File tempFile = null;
                    try {
                        OkHttpClient client = buildClientForNetwork(session.network, wifiNetwork);

                        Request.Builder requestBuilder = new Request.Builder().url(session.url);
                        if (session.headers != null) {
                            Iterator<String> it = session.headers.keys();
                            if (it != null) {
                                while (it.hasNext()) {
                                    String key = it.next();
                                    requestBuilder.addHeader(key, session.headers.getString(key));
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

                        tempFile = createTempDownloadFile(session.destinationFile, session.parentDir);
                        active.tempFile = tempFile;

                        try (Response response = call.execute()) {
                            if (active.cancelled.get()) {
                                finishCancelled(active, tempFile, id, completionListener);
                                return;
                            }

                            if (session.url.regionMatches(true, 0, "https:", 0, 6) && !response.request().url().isHttps()) {
                                tempFile.delete();
                                failWithError(active, "HTTPS to HTTP redirect is not allowed", completionListener);
                                return;
                            }

                            int code = response.code();
                            if (code == 206) {
                                active.httpStatusCode = code;
                                tempFile.delete();
                                failWithError(active, "Partial content (HTTP 206) is not supported", completionListener);
                                return;
                            }

                            if (!response.isSuccessful()) {
                                active.httpStatusCode = code;
                                tempFile.delete();
                                failWithError(active, "HTTP " + code, completionListener);
                                return;
                            }

                            ResponseBody body = response.body();
                            if (body == null) {
                                tempFile.delete();
                                failWithError(active, "Empty response body", completionListener);
                                return;
                            }

                            long total = DownloadExpectedLength.resolveTotalBytes(response, body, session.lengthHeader);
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
                                            session.reporter.reportProgress(id, active.progress);
                                        }
                                    }
                                }
                            }

                            if (!commitTempToDestination(active, tempFile, session.destinationFile)) {
                                finishCancelled(active, tempFile, id, completionListener);
                                return;
                            }
                            tempFile = null;

                            session.reporter.reportProgress(id, 1f);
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
                            failWithError(active, message, completionListener);
                            return;
                        }
                        boolean wifiDropped;
                        try {
                            wifiDropped =
                                "wifi-only".equals(session.network) &&
                                (active.boundWifiNetwork == null || !isWifiNetworkUsable(active.boundWifiNetwork));
                        } catch (SecurityException securityException) {
                            failWithError(active, missingNetworkStatePermissionMessage(securityException), completionListener);
                            return;
                        }
                        if ((DownloadConnectionRetry.isRetryableConnectionFailure(e) || wifiDropped) && session.retriesRemaining > 0) {
                            session.connectionFailureAttempt++;
                            session.retriesRemaining--;
                            active.bytesWritten = 0L;
                            active.bytesTotal = 0L;
                            active.progress = 0f;
                            session.reporter.reportProgress(id, 0f);
                            pendingRetryDelayMs = DownloadConnectionRetry.delayMillisForAttempt(session.connectionFailureAttempt);
                        } else {
                            failWithError(active, message, completionListener);
                            return;
                        }
                    } catch (RuntimeException e) {
                        activeDownloads.remove(id, active);
                        throw e;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                activeDownloads.remove(id, active);
                failWithError(active, "Download interrupted", completionListener);
                return;
            } finally {
                if (acquired) {
                    transferSlots.release();
                }
            }

            if (resumeAfterWifiFlap) {
                if (session.shouldWaitForWifi && session.remainingNetworkWaitNanos() > 0L) {
                    if (!pauseAfterWifiFlap(session)) {
                        return;
                    }
                    continue attemptLoop;
                }
                failWithError(
                    active,
                    session.shouldWaitForWifi ? wifiTimeoutMessage() : "Wi-Fi required for this download",
                    completionListener
                );
                return;
            }

            if (pendingRetryDelayMs > 0L) {
                if (session.resubmitExecutor != null) {
                    parkForRetryDelay(session, pendingRetryDelayMs);
                    return;
                }
                if (!waitForRetryDelaySync(active, pendingRetryDelayMs, completionListener)) {
                    return;
                }
            }
        }
    }

    private boolean pauseAfterWifiFlap(TransferSession session) {
        long remainingNanos = session.remainingNetworkWaitNanos();
        if (remainingNanos <= 0L) {
            failWithError(session.active, wifiTimeoutMessage(), session.completionListener);
            return false;
        }
        long pauseNanos = Math.min(TimeUnit.MILLISECONDS.toNanos(WIFI_DISCOVERY_POLL_MS), remainingNanos);
        if (session.resubmitExecutor != null) {
            parkForWifi(session, remainingNanos);
            return false;
        }
        long startNanos = System.nanoTime();
        long pauseMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(pauseNanos));
        synchronized (wifiWaitLock) {
            if (session.active.cancelled.get() || activeDownloads.get(session.active.id) != session.active) {
                finishCancelled(session.active, null, session.active.id, session.completionListener);
                return false;
            }
            if (shutdown) {
                failWithError(session.active, "Download manager is shutting down", session.completionListener);
                return false;
            }
            try {
                wifiWaitLock.wait(pauseMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                failWithError(session.active, "Download interrupted", session.completionListener);
                return false;
            }
        }
        session.addNetworkWaitNanos(System.nanoTime() - startNanos);
        return true;
    }

    private boolean waitForRetryDelaySync(ActiveDownload active, long delayMs, CompletionListener completionListener) {
        long startNanos = System.nanoTime();
        long delayNanos = TimeUnit.MILLISECONDS.toNanos(delayMs);
        while (true) {
            if (active.cancelled.get() || activeDownloads.get(active.id) != active) {
                finishCancelled(active, null, active.id, completionListener);
                return false;
            }
            if (shutdown) {
                failWithError(active, "Download manager is shutting down", completionListener);
                return false;
            }
            long remainingNanos = delayNanos - (System.nanoTime() - startNanos);
            if (remainingNanos <= 0L) {
                return true;
            }
            long sliceMs = Math.min(200L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
            synchronized (wifiWaitLock) {
                if (active.cancelled.get() || activeDownloads.get(active.id) != active) {
                    finishCancelled(active, null, active.id, completionListener);
                    return false;
                }
                if (shutdown) {
                    failWithError(active, "Download manager is shutting down", completionListener);
                    return false;
                }
                try {
                    wifiWaitLock.wait(sliceMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    failWithError(active, "Download interrupted", completionListener);
                    return false;
                }
            }
        }
    }

    private void parkForWifi(TransferSession session, long remainingWaitNanos) {
        ensureWifiNetworkCallback();
        final ActiveDownload active = session.active;
        final ParkedTransfer parked = new ParkedTransfer(session, true, System.nanoTime());
        boolean cancelledBeforePark = false;
        boolean shutdownBeforePark = false;
        boolean rejected = false;
        ScheduledFuture<?> timeoutToCancel = null;
        ScheduledFuture<?> pollToCancel = null;
        synchronized (parkLock) {
            if (active.cancelled.get() || activeDownloads.get(active.id) != active) {
                cancelledBeforePark = true;
            } else if (shutdown) {
                shutdownBeforePark = true;
            } else {
                try {
                    parked.timeoutFuture = wifiWaitScheduler.schedule(
                        () -> handleWifiWaitTimeout(parked),
                        Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingWaitNanos)),
                        TimeUnit.MILLISECONDS
                    );
                    parkedTransfers.put(active.id, parked);
                    pollToCancel = ensureSharedWifiPollLocked();
                } catch (RejectedExecutionException ignored) {
                    rejected = true;
                    parked.claimed.set(true);
                    timeoutToCancel = parked.timeoutFuture;
                    parked.timeoutFuture = null;
                    parkedTransfers.remove(active.id, parked);
                    pollToCancel = stopSharedWifiPollIfIdleLocked();
                }
            }
        }
        if (timeoutToCancel != null) {
            timeoutToCancel.cancel(false);
        }
        if (pollToCancel != null) {
            pollToCancel.cancel(false);
        }
        if (cancelledBeforePark) {
            finishCancelled(active, null, active.id, session.completionListener);
            return;
        }
        if (shutdownBeforePark || rejected) {
            failWithError(active, "Download manager is shutting down", session.completionListener);
            return;
        }
        // Handle Wi-Fi becoming available right between the initial check and callback/park registration.
        try {
            if (findUsableWifiNetworkImmediate() != null) {
                tryResumeParked(parked);
            }
        } catch (SecurityException securityException) {
            if (claimAndRemoveParked(parked)) {
                failWithError(active, missingNetworkStatePermissionMessage(securityException), session.completionListener);
            }
        }
    }

    private void parkForRetryDelay(TransferSession session, long delayMs) {
        final ActiveDownload active = session.active;
        final ParkedTransfer parked = new ParkedTransfer(session, false, System.nanoTime());
        boolean cancelledBeforePark = false;
        boolean shutdownBeforePark = false;
        boolean rejected = false;
        synchronized (parkLock) {
            if (active.cancelled.get() || activeDownloads.get(active.id) != active) {
                cancelledBeforePark = true;
            } else if (shutdown) {
                shutdownBeforePark = true;
            } else {
                try {
                    parked.timeoutFuture = wifiWaitScheduler.schedule(
                        () -> resumeParkedRetryDelay(parked),
                        Math.max(1L, delayMs),
                        TimeUnit.MILLISECONDS
                    );
                    parkedTransfers.put(active.id, parked);
                } catch (RejectedExecutionException ignored) {
                    rejected = true;
                    parked.claimed.set(true);
                    parkedTransfers.remove(active.id, parked);
                }
            }
        }
        if (cancelledBeforePark) {
            finishCancelled(active, null, active.id, session.completionListener);
            return;
        }
        if (shutdownBeforePark || rejected) {
            failWithError(active, "Download manager is shutting down", session.completionListener);
        }
    }

    private boolean hasWaitingWifiTransfersLocked() {
        for (ParkedTransfer entry : parkedTransfers.values()) {
            if (entry.waitingForWifi) {
                return true;
            }
        }
        return false;
    }

    private ScheduledFuture<?> ensureSharedWifiPollLocked() {
        if (shutdown) {
            return null;
        }
        long desiredPollMs = wifiNetworkCallbackRegistered ? WIFI_WAIT_CALLBACK_POLL_MS : WIFI_DISCOVERY_POLL_MS;
        if (sharedWifiPollFuture != null && sharedWifiPollIntervalMs == desiredPollMs) {
            return null;
        }
        ScheduledFuture<?> previous = sharedWifiPollFuture;
        sharedWifiPollIntervalMs = desiredPollMs;
        sharedWifiPollFuture = wifiWaitScheduler.scheduleWithFixedDelay(
            this::pollSharedWifi,
            desiredPollMs,
            desiredPollMs,
            TimeUnit.MILLISECONDS
        );
        return previous;
    }

    private ScheduledFuture<?> stopSharedWifiPollIfIdleLocked() {
        if (sharedWifiPollFuture == null) {
            return null;
        }
        if (hasWaitingWifiTransfersLocked()) {
            return null;
        }
        ScheduledFuture<?> toCancel = sharedWifiPollFuture;
        sharedWifiPollFuture = null;
        sharedWifiPollIntervalMs = 0L;
        return toCancel;
    }

    private boolean claimAndRemoveParked(ParkedTransfer parked) {
        ScheduledFuture<?> timeoutToCancel;
        ScheduledFuture<?> pollToCancel;
        synchronized (parkLock) {
            if (!parked.claimed.compareAndSet(false, true)) {
                return false;
            }
            parkedTransfers.remove(parked.session.active.id, parked);
            timeoutToCancel = parked.timeoutFuture;
            parked.timeoutFuture = null;
            pollToCancel = stopSharedWifiPollIfIdleLocked();
        }
        if (timeoutToCancel != null) {
            timeoutToCancel.cancel(false);
        }
        if (pollToCancel != null) {
            pollToCancel.cancel(false);
        }
        return true;
    }

    private void pollSharedWifi() {
        try {
            if (shutdown) {
                return;
            }
            List<ParkedTransfer> snapshot;
            synchronized (parkLock) {
                snapshot = new ArrayList<>(parkedTransfers.values());
            }
            for (ParkedTransfer parked : snapshot) {
                if (!parked.waitingForWifi) {
                    continue;
                }
                ActiveDownload active = parked.session.active;
                if (active.cancelled.get() || activeDownloads.get(active.id) != active) {
                    cancelParkedEntry(parked, true);
                }
            }
            if (!wifiNetworkCallbackRegistered) {
                ensureWifiNetworkCallback();
            }
            if (findUsableWifiNetworkImmediate() != null) {
                wakeParkedWifiTransfers();
            }
            ScheduledFuture<?> pollToCancel = null;
            synchronized (parkLock) {
                if (!hasWaitingWifiTransfersLocked()) {
                    pollToCancel = stopSharedWifiPollIfIdleLocked();
                } else if (!shutdown && sharedWifiPollFuture != null) {
                    pollToCancel = ensureSharedWifiPollLocked();
                }
            }
            if (pollToCancel != null) {
                pollToCancel.cancel(false);
            }
        } catch (SecurityException securityException) {
            failAllParkedWifiTransfers(missingNetworkStatePermissionMessage(securityException));
        } catch (RuntimeException ignored) {
            // Keep the shared poll alive if ConnectivityManager throws transiently.
        }
    }

    private void failAllParkedWifiTransfers(String errorMessage) {
        List<ParkedTransfer> snapshot;
        synchronized (parkLock) {
            snapshot = new ArrayList<>(parkedTransfers.values());
        }
        for (ParkedTransfer parked : snapshot) {
            if (parked.waitingForWifi && claimAndRemoveParked(parked)) {
                failWithError(parked.session.active, errorMessage, parked.session.completionListener);
            }
        }
    }

    private void handleWifiWaitTimeout(ParkedTransfer parked) {
        if (!claimAndRemoveParked(parked)) {
            return;
        }
        ActiveDownload active = parked.session.active;
        if (active.cancelled.get() || activeDownloads.get(active.id) != active) {
            finishCancelled(active, null, active.id, parked.session.completionListener);
            return;
        }
        if (shutdown) {
            failWithError(active, "Download manager is shutting down", parked.session.completionListener);
            return;
        }
        parked.session.totalNetworkWaitConsumedNanos = parked.session.maxNetworkWaitNanos;
        try {
            if (findUsableWifiNetworkImmediate() != null) {
                resubmitParkedSession(parked.session);
                return;
            }
        } catch (SecurityException securityException) {
            failWithError(active, missingNetworkStatePermissionMessage(securityException), parked.session.completionListener);
            return;
        }
        failWithError(active, wifiTimeoutMessage(), parked.session.completionListener);
    }

    private void resumeParkedRetryDelay(ParkedTransfer parked) {
        if (!claimAndRemoveParked(parked)) {
            return;
        }
        ActiveDownload active = parked.session.active;
        if (active.cancelled.get() || activeDownloads.get(active.id) != active) {
            finishCancelled(active, null, active.id, parked.session.completionListener);
            return;
        }
        if (shutdown) {
            failWithError(active, "Download manager is shutting down", parked.session.completionListener);
            return;
        }
        resubmitParkedSession(parked.session);
    }

    private void wakeParkedWifiTransfers() {
        List<ParkedTransfer> snapshot;
        synchronized (parkLock) {
            if (parkedTransfers.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<>(parkedTransfers.values());
        }
        try {
            if (findUsableWifiNetworkImmediate() == null) {
                return;
            }
        } catch (SecurityException securityException) {
            failAllParkedWifiTransfers(missingNetworkStatePermissionMessage(securityException));
            return;
        }
        for (ParkedTransfer parked : snapshot) {
            if (parked.waitingForWifi) {
                tryResumeParked(parked);
            }
        }
    }

    private void tryResumeParked(ParkedTransfer parked) {
        if (!claimAndRemoveParked(parked)) {
            return;
        }
        ActiveDownload active = parked.session.active;
        if (parked.waitingForWifi) {
            parked.session.addNetworkWaitNanos(System.nanoTime() - parked.waitStartNanos);
        }
        if (active.cancelled.get() || activeDownloads.get(active.id) != active) {
            finishCancelled(active, null, active.id, parked.session.completionListener);
            return;
        }
        if (shutdown) {
            failWithError(active, "Download manager is shutting down", parked.session.completionListener);
            return;
        }
        resubmitParkedSession(parked.session);
    }

    private void resubmitParkedSession(TransferSession session) {
        try {
            session.resubmitExecutor.execute(() -> {
                try {
                    runSession(session);
                } catch (RuntimeException error) {
                    activeDownloads.remove(session.active.id, session.active);
                    failWithError(
                        session.active,
                        error.getMessage() != null ? error.getMessage() : "Download failed",
                        session.completionListener
                    );
                }
            });
        } catch (RejectedExecutionException rejected) {
            failWithError(session.active, "Download manager is shutting down", session.completionListener);
        }
    }

    private void cancelParkedTransfer(ActiveDownload active, boolean notifyListener) {
        ParkedTransfer parked;
        synchronized (parkLock) {
            parked = parkedTransfers.get(active.id);
        }
        if (parked != null && parked.session.active == active) {
            cancelParkedEntry(parked, notifyListener);
        }
    }

    private void cancelParkedEntry(ParkedTransfer parked, boolean notifyListener) {
        if (!claimAndRemoveParked(parked)) {
            return;
        }
        ActiveDownload active = parked.session.active;
        if (notifyListener) {
            finishCancelled(active, null, active.id, parked.session.completionListener);
        } else {
            active.state = State.CANCELLED;
        }
    }

    private void failParkedShutdown(ParkedTransfer parked) {
        if (!claimAndRemoveParked(parked)) {
            return;
        }
        ActiveDownload active = parked.session.active;
        if (active.cancelled.get()) {
            finishCancelled(active, null, active.id, parked.session.completionListener);
            return;
        }
        failWithError(active, "Download manager is shutting down", parked.session.completionListener);
    }

    private static String wifiTimeoutMessage() {
        return "Wi-Fi required for this download (timed out waiting for Wi-Fi)";
    }

    private boolean isNetworkStatePermissionDenied() {
        if (context == null) {
            return false;
        }
        try {
            return context.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) == PackageManager.PERMISSION_DENIED;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static String missingNetworkStatePermissionMessage(SecurityException error) {
        String message = error != null ? error.getMessage() : null;
        if (message != null && !message.isEmpty()) {
            return "Missing ACCESS_NETWORK_STATE permission: " + message;
        }
        return "Missing android.permission.ACCESS_NETWORK_STATE permission for wifi-only downloads";
    }

    private void failWithError(ActiveDownload active, String errorMessage, CompletionListener completionListener) {
        active.state = State.ERROR;
        active.errorMessage = errorMessage != null && !errorMessage.isEmpty() ? errorMessage : "Download failed";
        completionListener.onFinished(active.id, false, false, active.errorMessage);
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

    private void signalWifiStateChanged(boolean checkWifi) {
        synchronized (wifiWaitLock) {
            wifiWaitLock.notifyAll();
        }
        if (checkWifi) {
            wakeParkedWifiTransfers();
        }
    }

    Network resolveWifiNetworkForTransfer(String network) {
        if (!"wifi-only".equals(network)) {
            return null;
        }
        Network immediate = findUsableWifiNetworkImmediate();
        return immediate != null ? immediate : findWifiNetworkLegacyDiscovery();
    }

    private Network findUsableWifiNetworkImmediate() {
        if (shutdown || connectivityManager == null) {
            return null;
        }
        try {
            Network activeNetwork = connectivityManager.getActiveNetwork();
            if (activeNetwork != null && isWifiNetworkUsable(activeNetwork)) {
                return activeNetwork;
            }
        } catch (SecurityException securityException) {
            if (isNetworkStatePermissionDenied()) {
                throw securityException;
            }
            // Android platform bugs can throw SecurityException even when ACCESS_NETWORK_STATE is granted.
        } catch (RuntimeException ignored) {
            // Treat transient ConnectivityManager failures as no usable Wi-Fi.
        }
        return firstUsableTrackedWifiNetwork();
    }

    private Network findWifiNetworkLegacyDiscovery() {
        if (shutdown || connectivityManager == null) {
            return null;
        }
        ensureWifiNetworkCallback();
        Network tracked = firstUsableTrackedWifiNetwork();
        if (tracked != null) {
            return tracked;
        }
        if (!wifiNetworkCallbackRegistered) {
            return null;
        }
        return waitForWifiNetworkSync(null, TimeUnit.MILLISECONDS.toNanos(WIFI_DISCOVERY_WAIT_MS));
    }

    private Network waitForWifiNetworkSync(ActiveDownload active, long waitTimeoutNanos) {
        if (waitTimeoutNanos <= 0L) {
            return null;
        }
        ensureWifiNetworkCallback();
        Network tracked = firstUsableTrackedWifiNetwork();
        if (tracked != null) {
            return tracked;
        }
        long startNanos = System.nanoTime();
        while (true) {
            if (shutdown || (active != null && active.cancelled.get())) {
                return null;
            }
            Network usable = findUsableWifiNetworkImmediate();
            if (usable != null) {
                return usable;
            }
            if (!wifiNetworkCallbackRegistered) {
                ensureWifiNetworkCallback();
            }
            tracked = firstUsableTrackedWifiNetwork();
            if (tracked != null) {
                return tracked;
            }
            long remainingNanos = waitTimeoutNanos - (System.nanoTime() - startNanos);
            if (remainingNanos <= 0L) {
                return null;
            }
            long pollMs = wifiNetworkCallbackRegistered ? WIFI_WAIT_CALLBACK_POLL_MS : WIFI_DISCOVERY_POLL_MS;
            long waitSliceMs = Math.min(pollMs, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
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
            } catch (SecurityException securityException) {
                if (isNetworkStatePermissionDenied()) {
                    throw securityException;
                }
                wifiCallbackBackoffActive = true;
                wifiCallbackBackoffStartNanos = nowNanos;
            } catch (RuntimeException registrationFailure) {
                wifiCallbackBackoffActive = true;
                wifiCallbackBackoffStartNanos = nowNanos;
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
        List<ParkedTransfer> drained;
        ScheduledFuture<?> pollToCancel;
        synchronized (parkLock) {
            shutdown = true;
            drained = new ArrayList<>(parkedTransfers.values());
            pollToCancel = sharedWifiPollFuture;
            sharedWifiPollFuture = null;
            sharedWifiPollIntervalMs = 0L;
        }
        if (pollToCancel != null) {
            pollToCancel.cancel(false);
        }
        synchronized (wifiNetworkCallbackLock) {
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
        wifiWaitScheduler.shutdownNow();
        signalWifiStateChanged(false);
        for (ParkedTransfer parked : drained) {
            failParkedShutdown(parked);
        }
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
        signalWifiStateChanged(false);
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
        cancelParkedTransfer(active, true);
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
        signalWifiStateChanged(false);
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
        cancelParkedTransfer(active, true);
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
        } catch (SecurityException securityException) {
            if (isNetworkStatePermissionDenied()) {
                throw securityException;
            }
            return false;
        } catch (RuntimeException discoveryFailure) {
            return false;
        }
    }

    private boolean isWifiNetworkUsable(Network network) {
        if (connectivityManager == null || network == null) {
            return false;
        }
        try {
            NetworkCapabilities capabilities = connectivityManager.getNetworkCapabilities(network);
            return (
                capabilities != null &&
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            );
        } catch (SecurityException securityException) {
            if (isNetworkStatePermissionDenied()) {
                throw securityException;
            }
            return false;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public interface ProgressReporter {
        void reportProgress(String id, float progress);
    }

    public interface CompletionListener {
        void onFinished(String id, boolean success, boolean cancelled, String errorMessage);
    }
}
