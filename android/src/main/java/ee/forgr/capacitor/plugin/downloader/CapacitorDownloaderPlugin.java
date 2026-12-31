package ee.forgr.capacitor.plugin.downloader;

import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import androidx.core.content.ContextCompat;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONException;
import org.json.JSONObject;

@CapacitorPlugin(name = "CapacitorDownloader")
public class CapacitorDownloaderPlugin extends Plugin {

    private final String pluginVersion = "9.0.6";

    private DownloadManager downloadManager;
    private final Map<String, Long> downloads = new ConcurrentHashMap<>();
    private final Map<String, DownloadBatchState> batches = new ConcurrentHashMap<>();
    private final Map<String, String> batchChildOwners = new ConcurrentHashMap<>();
    private final Map<String, File> okHttpDestinationFiles = new ConcurrentHashMap<>();

    private static final int OKHTTP_BATCH_MAX_IN_FLIGHT = 4;

    private static final class OkHttpBatchOwnership {

        final long generation;
        final List<BatchFileRequest> fileRequests;
        final List<OkHttpDownloadExecutor.ActiveDownload> reservations;
        final JSObject headers;
        final String network;
        final int retries;
        final long networkWaitTimeoutMs;
        final String lengthHeader;
        int nextDispatchIndex;

        OkHttpBatchOwnership(
            long generation,
            List<BatchFileRequest> fileRequests,
            List<OkHttpDownloadExecutor.ActiveDownload> reservations,
            JSObject headers,
            String network,
            int retries,
            long networkWaitTimeoutMs,
            String lengthHeader
        ) {
            this.generation = generation;
            this.fileRequests = fileRequests;
            this.reservations = reservations;
            this.headers = headers;
            this.network = network;
            this.retries = retries;
            this.networkWaitTimeoutMs = networkWaitTimeoutMs;
            this.lengthHeader = lengthHeader;
        }
    }

    private final Map<String, OkHttpBatchOwnership> okHttpBatches = new ConcurrentHashMap<>();
    private final Map<String, Long> downloadGenerations = new ConcurrentHashMap<>();
    private final AtomicLong pendingDownloadSequence = new AtomicLong(0);
    private ExecutorService downloadManagerExecutor;
    private ExecutorService okHttpTransferExecutor;
    private final Map<String, BatchProgressPoll> batchProgressPolls = new ConcurrentHashMap<>();
    private final Object batchPollRegistrationLock = new Object();
    private final Object taskIdReservationLock = new Object();
    private final Object okHttpBatchHandoffLock = new Object();
    private OkHttpDownloadExecutor okHttpDownloadExecutor;
    private OkHttpDownloadProgressNotifier okHttpProgressNotifier;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BroadcastReceiver downloadReceiver;
    private DownloadCompletedNotificationStore completedNotificationStore;
    private DownloadFailedNotificationStore failedNotificationStore;

    @Override
    public void load() {
        downloadManager = (DownloadManager) getContext().getSystemService(Context.DOWNLOAD_SERVICE);
        downloadManagerExecutor = Executors.newCachedThreadPool();
        okHttpTransferExecutor = Executors.newFixedThreadPool(4);
        okHttpDownloadExecutor = new OkHttpDownloadExecutor(getContext());
        okHttpProgressNotifier = new OkHttpDownloadProgressNotifier(getContext());
        completedNotificationStore = new DownloadCompletedNotificationStore(getContext());
        failedNotificationStore = new DownloadFailedNotificationStore(getContext());
        registerDownloadReceiver();
    }

    private void setDownloadNotificationTexts(String downloadId, String completionText, String failedText, long generation) {
        completedNotificationStore.setText(downloadId, completionText, generation);
        failedNotificationStore.setText(downloadId, failedText, generation);
    }

    private void removeDownloadNotificationTexts(String downloadId, long generation) {
        completedNotificationStore.remove(downloadId, generation);
        failedNotificationStore.remove(downloadId, generation);
    }

    private void presentFailedDownloadNotification(String downloadId, long generation) {
        String failedText = failedNotificationStore.takeText(downloadId, generation);
        if (failedText != null) {
            DownloadCompletedNotificationPresenter.showIfAllowed(
                getContext(),
                downloadId,
                failedText,
                android.R.drawable.stat_notify_error
            );
        }
    }

    private void discardFailedNotificationText(String downloadId, long generation) {
        failedNotificationStore.remove(downloadId, generation);
    }

    private void registerDownloadReceiver() {
        downloadReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                long receivedDownloadId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                String downloadId = getDownloadIdByValue(receivedDownloadId);
                if (downloadId != null) {
                    checkDownloadStatus(downloadId);
                }
            }
        };
        ContextCompat.registerReceiver(
            getContext(),
            downloadReceiver,
            new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        );
    }

    private String getDownloadIdByValue(long value) {
        for (Map.Entry<String, Long> entry : downloads.entrySet()) {
            if (entry.getValue() == value && value > 0) {
                return entry.getKey();
            }
        }
        return null;
    }

    private static boolean isPendingDownload(long downloadId) {
        return downloadId < 0 && downloadId != OkHttpDownloadExecutor.TRACKED_DOWNLOAD_ID;
    }

    private long reservePendingDownload() {
        long token;
        do {
            token = -pendingDownloadSequence.incrementAndGet();
        } while (token == OkHttpDownloadExecutor.TRACKED_DOWNLOAD_ID);
        return token;
    }

    private boolean isTrackedDownload(String id, long systemDownloadId) {
        Long trackedDownloadId = downloads.get(id);
        return trackedDownloadId != null && trackedDownloadId.longValue() == systemDownloadId;
    }

    private DownloadBatchState.BatchIdParts resolveOwnedBatchChild(String taskId) {
        String batchId = batchChildOwners.get(taskId);
        if (batchId == null) {
            return null;
        }
        DownloadBatchState.BatchIdParts parts = DownloadBatchState.parseFileTaskId(taskId);
        if (parts == null || !parts.batchId.equals(batchId)) {
            return null;
        }
        DownloadBatchState batch = batches.get(batchId);
        if (batch != null && parts.generation >= 0 && parts.generation != batch.generation) {
            return null;
        }
        return parts;
    }

    private boolean isDownloadIdTaken(String id) {
        return downloads.containsKey(id) || batches.containsKey(id) || batchChildOwners.containsKey(id);
    }

    private boolean reserveBatchRootIfAvailable(String batchId, DownloadBatchState batchState) {
        synchronized (taskIdReservationLock) {
            if (isDownloadIdTaken(batchId)) {
                return false;
            }
            return batches.putIfAbsent(batchId, batchState) == null;
        }
    }

    private boolean reserveTaskIdIfAvailable(String id, long trackedDownloadId) {
        synchronized (taskIdReservationLock) {
            if (isDownloadIdTaken(id)) {
                return false;
            }
            return downloads.putIfAbsent(id, trackedDownloadId) == null;
        }
    }

    private boolean isCurrentOkHttpDownload(String id) {
        Long trackedDownloadId = downloads.get(id);
        return trackedDownloadId != null && isOkHttpDownload(trackedDownloadId);
    }

    private long nextGeneration(String id) {
        while (true) {
            Long current = downloadGenerations.get(id);
            long next = (current == null ? 0L : current.longValue()) + 1L;
            if (current == null) {
                if (downloadGenerations.putIfAbsent(id, next) == null) {
                    return next;
                }
            } else if (downloadGenerations.replace(id, current, next)) {
                return next;
            }
        }
    }

    private Long generationFor(String id) {
        return downloadGenerations.get(id);
    }

    private static Long readOptionalLongOption(PluginCall call, String key) {
        JSObject data = call.getData();
        if (data != null && data.has(key) && !data.isNull(key)) {
            Object raw = data.opt(key);
            if (raw instanceof Boolean || !(raw instanceof Number)) {
                throw new IllegalArgumentException(key + " must be a number");
            }
            if (raw instanceof Double d) {
                if (!Double.isFinite(d)) {
                    throw new IllegalArgumentException(key + " must be a finite number");
                }
                if (d < 0d) {
                    return -1L;
                }
                return d >= Long.MAX_VALUE ? Long.MAX_VALUE : d.longValue();
            }
            if (raw instanceof Float f) {
                if (!Float.isFinite(f)) {
                    throw new IllegalArgumentException(key + " must be a finite number");
                }
                if (f < 0f) {
                    return -1L;
                }
                return f >= Long.MAX_VALUE ? Long.MAX_VALUE : f.longValue();
            }
            if (raw instanceof java.math.BigDecimal bd) {
                if (bd.signum() < 0) {
                    return -1L;
                }
                return bd.compareTo(java.math.BigDecimal.valueOf(Long.MAX_VALUE)) >= 0 ? Long.MAX_VALUE : bd.longValue();
            }
            if (raw instanceof java.math.BigInteger bi) {
                if (bi.signum() < 0) {
                    return -1L;
                }
                return bi.compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE)) >= 0 ? Long.MAX_VALUE : bi.longValue();
            }
            return ((Number) raw).longValue();
        }
        Long longValue = call.getLong(key);
        if (longValue != null) {
            return longValue;
        }
        Integer intValue = call.getInt(key);
        return intValue != null ? intValue.longValue() : null;
    }

    private static boolean readOptionalBooleanOption(PluginCall call, String key) {
        JSObject data = call.getData();
        if (data != null && data.has(key) && !data.isNull(key)) {
            Object raw = data.opt(key);
            if (!(raw instanceof Boolean)) {
                throw new IllegalArgumentException(key + " must be a boolean");
            }
            return (Boolean) raw;
        }
        return Boolean.TRUE.equals(call.getBoolean(key));
    }

    private static boolean usesExtendedDestinationRoots(String androidHttpEngine) {
        if (androidHttpEngine == null || androidHttpEngine.isEmpty()) {
            return false;
        }
        if ("downloadManager".equalsIgnoreCase(androidHttpEngine) || "download_manager".equalsIgnoreCase(androidHttpEngine)) {
            return false;
        }
        return true;
    }

    private boolean isCurrentOkHttpGeneration(String id, long expectedGeneration) {
        Long current = generationFor(id);
        return current != null && current.longValue() == expectedGeneration;
    }

    void applyOkHttpStartFailureIfCurrent(String id, long storedGeneration, File destinationFile, String errorMessage) {
        if (!isCurrentOkHttpGeneration(id, storedGeneration)) {
            return;
        }
        downloads.remove(id, OkHttpDownloadExecutor.TRACKED_DOWNLOAD_ID);
        okHttpDestinationFiles.remove(id, destinationFile);
        completedNotificationStore.remove(id, storedGeneration);
        presentFailedDownloadNotification(id, storedGeneration);
        JSObject failedData = new JSObject();
        failedData.put("id", id);
        failedData.put("error", errorMessage != null ? errorMessage : "Download failed");
        notifyListeners("downloadFailed", failedData);
    }

    @PluginMethod
    public void download(PluginCall call) {
        String id = call.getString("id");
        if (id == null) {
            call.reject("Missing required parameters");
            return;
        }

        JSArray files = call.getArray("files");
        String url = call.getString("url");
        if (files != null && files.length() > 0) {
            if (url != null && !url.isEmpty()) {
                call.reject("Provide either url and destination or files, not both");
                return;
            }
            downloadBatch(call, id, files);
            return;
        }
        String destination = call.getString("destination");

        if (url == null || destination == null) {
            call.reject("Missing required parameters");
            return;
        }

        if (isDownloadIdTaken(id)) {
            call.reject("Download already exists");
            return;
        }

        final boolean extendedDestinationRoots = usesExtendedDestinationRoots(call.getString("androidHttpEngine"));

        final AndroidDownloadDestination.ResolvedDestination resolvedDestination;
        try {
            resolvedDestination = AndroidDownloadDestination.resolve(getContext(), destination, extendedDestinationRoots);
        } catch (IllegalArgumentException e) {
            call.reject(e.getMessage(), e);
            return;
        }

        final AndroidHttpEngineSelector.Engine httpEngine;
        try {
            httpEngine = AndroidHttpEngineSelector.resolve(call.getString("androidHttpEngine"), resolvedDestination.preferOkHttpInAutoMode);
        } catch (IllegalArgumentException e) {
            call.reject(e.getMessage(), e);
            return;
        }

        if (
            httpEngine == AndroidHttpEngineSelector.Engine.OKHTTP &&
            extendedDestinationRoots &&
            destination.trim().startsWith("public-downloads/")
        ) {
            call.reject("OkHttp cannot write to public-downloads/ paths. Use androidHttpEngine 'auto' or 'downloadManager'.");
            return;
        }

        final String completionNotificationText = call.getString("downloadCompletedNotificationText");
        final String failedNotificationText = call.getString("downloadFailedNotificationText");

        if (httpEngine == AndroidHttpEngineSelector.Engine.OKHTTP) {
            final int retries;
            final long networkWaitTimeoutMs;
            try {
                retries = DownloadConnectionRetry.normalizeRetries(call.getInt("retries"));
                networkWaitTimeoutMs = DownloadConnectionRetry.normalizeNetworkWaitTimeoutMs(
                    readOptionalLongOption(call, "networkWaitTimeoutMs")
                );
            } catch (IllegalArgumentException e) {
                call.reject(e.getMessage(), e);
                return;
            }
            downloadWithOkHttp(
                call,
                id,
                url,
                resolvedDestination.file,
                call.getObject("headers"),
                call.getString("network"),
                call.getString("lengthHeader"),
                call.getString("notification"),
                call.getString("title"),
                call.getString("description"),
                completionNotificationText,
                failedNotificationText,
                retries,
                networkWaitTimeoutMs
            );
            return;
        }

        downloadWithDownloadManager(
            call,
            id,
            url,
            resolvedDestination.file,
            call.getObject("headers"),
            call.getString("network"),
            call.getString("notification"),
            completionNotificationText,
            failedNotificationText
        );
    }

    private void downloadWithDownloadManager(
        PluginCall call,
        String id,
        String url,
        File destinationFile,
        JSObject headers,
        String network,
        String notification,
        String completionNotificationText,
        String failedNotificationText
    ) {
        final DownloadManager.Request request;
        try {
            request = new DownloadManager.Request(Uri.parse(url))
                .setNotificationVisibility(DownloadNotificationVisibility.resolve(notification))
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true);

            Uri destinationUri = Uri.fromFile(destinationFile);
            request.setDestinationUri(destinationUri);

            if (headers != null) {
                for (Iterator<String> it = headers.keys(); it.hasNext(); ) {
                    String key = it.next();
                    request.addRequestHeader(key, headers.getString(key));
                }
            }

            if ("wifi-only".equals(network)) {
                request.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI);
            } else {
                request.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_MOBILE | DownloadManager.Request.NETWORK_WIFI);
            }

            DownloadManagerNotificationLabels.apply(request, call.getString("title"), call.getString("description"));
        } catch (RuntimeException e) {
            call.reject("Invalid download request", e);
            return;
        }

        final long pendingToken = reservePendingDownload();
        if (!reserveTaskIdIfAvailable(id, pendingToken)) {
            call.reject("Download already exists");
            return;
        }
        final long downloadGeneration = nextGeneration(id);
        setDownloadNotificationTexts(id, completionNotificationText, failedNotificationText, downloadGeneration);
        runDownloadManagerWork(
            call,
            () -> {
                if (!isTrackedDownload(id, pendingToken)) {
                    removeDownloadNotificationTexts(id, downloadGeneration);
                    call.reject("Download was cancelled");
                    return;
                }

                long downloadId;
                try {
                    downloadId = downloadManager.enqueue(request);
                } catch (SecurityException e) {
                    downloads.remove(id, pendingToken);
                    removeDownloadNotificationTexts(id, downloadGeneration);
                    if ("hidden".equals(notification)) {
                        call.reject("Hidden downloads require android.permission.DOWNLOAD_WITHOUT_NOTIFICATION in the app manifest", e);
                    } else {
                        call.reject("Download could not be enqueued due to missing permission", e);
                    }
                    return;
                } catch (RuntimeException e) {
                    downloads.remove(id, pendingToken);
                    removeDownloadNotificationTexts(id, downloadGeneration);
                    call.reject("Download could not be enqueued", e);
                    return;
                }

                if (!downloads.replace(id, pendingToken, downloadId)) {
                    try {
                        downloadManager.remove(downloadId);
                    } catch (RuntimeException e) {
                        removeDownloadNotificationTexts(id, downloadGeneration);
                        call.reject("Download was cancelled", e);
                        return;
                    }
                    removeDownloadNotificationTexts(id, downloadGeneration);
                    call.reject("Download was cancelled");
                    return;
                }

                JSObject result = new JSObject();
                result.put("id", id);
                result.put("status", DownloadManager.STATUS_PENDING);
                call.resolve(result);

                startProgressCheck(id, downloadId);
            },
            () -> {
                downloads.remove(id, pendingToken);
                removeDownloadNotificationTexts(id, downloadGeneration);
            }
        );
    }

    private void putBatchEnqueueMetadata(JSObject result, DownloadBatchState batch, int fileCount) {
        result.put("batchGeneration", batch.generation);
        JSArray childTaskIds = new JSArray();
        for (int index = 0; index < fileCount; index++) {
            childTaskIds.put(DownloadBatchState.fileTaskId(batch.batchId, batch.generation, index));
        }
        result.put("childTaskIds", childTaskIds);
    }

    private void downloadBatch(PluginCall call, String batchId, JSArray files) {
        if (isDownloadIdTaken(batchId)) {
            call.reject("Download already exists");
            return;
        }

        final boolean continueOnHttpError;
        try {
            continueOnHttpError = readOptionalBooleanOption(call, "continueOnHttpError");
        } catch (IllegalArgumentException e) {
            call.reject(e.getMessage(), e);
            return;
        }

        final String notification = call.getString("notification");
        final long batchGeneration = nextGeneration(batchId);
        final String completionNotificationText = call.getString("downloadCompletedNotificationText");
        final String failedNotificationText = call.getString("downloadFailedNotificationText");
        setDownloadNotificationTexts(batchId, completionNotificationText, failedNotificationText, batchGeneration);

        final DownloadBatchState batchState = new DownloadBatchState(
            batchId,
            files.length(),
            batchGeneration,
            notification,
            continueOnHttpError
        );
        if (!reserveBatchRootIfAvailable(batchId, batchState)) {
            removeDownloadNotificationTexts(batchId, batchGeneration);
            call.reject("Download already exists");
            return;
        }

        final boolean extendedDestinationRoots = usesExtendedDestinationRoots(call.getString("androidHttpEngine"));
        final String androidHttpEngine = call.getString("androidHttpEngine");
        final List<BatchFileRequest> fileRequests = new ArrayList<>();
        try {
            for (int index = 0; index < files.length(); index++) {
                JSONObject fileObject = files.getJSONObject(index);
                String url = fileObject.optString("url", null);
                String destination = fileObject.optString("destination", null);
                if (url == null || destination == null) {
                    rollbackBatch(batchState);
                    call.reject("Each file entry requires url and destination");
                    return;
                }
                AndroidDownloadDestination.ResolvedDestination resolvedDestination = AndroidDownloadDestination.resolve(
                    getContext(),
                    destination,
                    extendedDestinationRoots
                );
                AndroidHttpEngineSelector.Engine httpEngine = AndroidHttpEngineSelector.resolve(
                    androidHttpEngine,
                    resolvedDestination.preferOkHttpInAutoMode
                );
                boolean okHttp = httpEngine == AndroidHttpEngineSelector.Engine.OKHTTP;
                if (okHttp && extendedDestinationRoots && destination.trim().startsWith("public-downloads/")) {
                    rollbackBatch(batchState);
                    call.reject("OkHttp cannot write to public-downloads/ paths. Use androidHttpEngine 'auto' or 'downloadManager'.");
                    return;
                }
                if (!fileRequests.isEmpty() && fileRequests.get(0).okHttp != okHttp) {
                    rollbackBatch(batchState);
                    call.reject("All files of a batch must resolve to the same Android HTTP engine");
                    return;
                }
                fileRequests.add(new BatchFileRequest(index, url, resolvedDestination.file, okHttp));
            }
        } catch (JSONException e) {
            rollbackBatch(batchState);
            call.reject("Invalid file entry", e);
            return;
        } catch (IllegalArgumentException e) {
            rollbackBatch(batchState);
            call.reject(e.getMessage(), e);
            return;
        }

        final JSObject headers = call.getObject("headers");
        final String network = call.getString("network");
        final String lengthHeader = call.getString("lengthHeader");

        if (!fileRequests.isEmpty() && fileRequests.get(0).okHttp) {
            final int batchRetries;
            final long networkWaitTimeoutMs;
            try {
                batchRetries = DownloadConnectionRetry.normalizeRetries(call.getInt("retries"));
                networkWaitTimeoutMs = DownloadConnectionRetry.normalizeNetworkWaitTimeoutMs(
                    readOptionalLongOption(call, "networkWaitTimeoutMs")
                );
            } catch (IllegalArgumentException e) {
                rollbackBatch(batchState);
                call.reject(e.getMessage(), e);
                return;
            }
            downloadBatchWithOkHttp(
                call,
                batchState,
                fileRequests,
                headers,
                network,
                notification,
                batchRetries,
                networkWaitTimeoutMs,
                lengthHeader
            );
            return;
        }

        runDownloadManagerWork(
            call,
            () -> {
                List<Long> enqueuedIds = new ArrayList<>();
                try {
                    for (BatchFileRequest fileRequest : fileRequests) {
                        if (!ownsBatch(batchId, batchState) || isBatchCancelled(batchState)) {
                            removeSystemDownloads(enqueuedIds);
                            call.reject("Download was cancelled");
                            rollbackBatch(batchState);
                            return;
                        }

                        String childId = DownloadBatchState.fileTaskId(batchId, batchState.generation, fileRequest.index);
                        final long childPendingToken = reservePendingDownload();
                        if (!reserveTaskIdIfAvailable(childId, childPendingToken)) {
                            removeSystemDownloads(enqueuedIds);
                            rollbackBatch(batchState);
                            call.reject("Download already exists");
                            return;
                        }
                        batchChildOwners.put(childId, batchId);
                        batchState.trackChildId(childId);

                        if (!ownsBatch(batchId, batchState) || isBatchCancelled(batchState)) {
                            releaseChildReservation(childId, childPendingToken, batchId);
                            clearChildOwnersForBatch(batchId);
                            removeSystemDownloads(enqueuedIds);
                            rollbackBatch(batchState);
                            removeDownloadNotificationTexts(batchId, batchState.generation);
                            call.reject("Download was cancelled");
                            return;
                        }

                        DownloadManager.Request request = buildDownloadRequest(
                            fileRequest.url,
                            fileRequest.destinationFile,
                            headers,
                            network,
                            notification
                        );
                        DownloadManagerNotificationLabels.apply(request, call.getString("title"), call.getString("description"));

                        long downloadId;
                        try {
                            downloadId = downloadManager.enqueue(request);
                        } catch (SecurityException e) {
                            releaseChildReservation(childId, childPendingToken, batchId);
                            removeSystemDownloads(enqueuedIds);
                            rollbackBatch(batchState);
                            if ("hidden".equals(notification)) {
                                call.reject(
                                    "Hidden downloads require android.permission.DOWNLOAD_WITHOUT_NOTIFICATION in the app manifest",
                                    e
                                );
                            } else {
                                call.reject("Download could not be enqueued due to missing permission", e);
                            }
                            return;
                        } catch (RuntimeException e) {
                            releaseChildReservation(childId, childPendingToken, batchId);
                            removeSystemDownloads(enqueuedIds);
                            rollbackBatch(batchState);
                            call.reject("Download could not be enqueued", e);
                            return;
                        }

                        if (!downloads.replace(childId, childPendingToken, downloadId)) {
                            try {
                                downloadManager.remove(downloadId);
                            } catch (RuntimeException ignored) {
                                // Best effort cleanup.
                            }
                            releaseChildReservation(childId, childPendingToken, batchId);
                            removeSystemDownloads(enqueuedIds);
                            rollbackBatch(batchState);
                            call.reject("Download was cancelled");
                            return;
                        }

                        enqueuedIds.add(downloadId);
                    }

                    startBatchProgressCheck(batchId, batchState);
                    batchState.committed.set(true);
                    JSObject result = new JSObject();
                    result.put("id", batchId);
                    result.put("state", "RUNNING");
                    result.put("progress", 0);
                    putBatchEnqueueMetadata(result, batchState, fileRequests.size());
                    call.resolve(result);
                } catch (RuntimeException e) {
                    removeSystemDownloads(enqueuedIds);
                    rollbackBatch(batchState);
                    call.reject("Download could not be enqueued", e);
                }
            },
            () -> rollbackBatch(batchState)
        );
    }

    private static final class BatchFileRequest {

        final int index;
        final String url;
        final File destinationFile;
        final boolean okHttp;

        BatchFileRequest(int index, String url, File destinationFile, boolean okHttp) {
            this.index = index;
            this.url = url;
            this.destinationFile = destinationFile;
            this.okHttp = okHttp;
        }
    }

    /**
     * Runs a batch whose files go to app-private storage through OkHttp, with one progress notification and
     * foreground service for the whole batch. The executor limits how many of the files transfer at once.
     */
    private void downloadBatchWithOkHttp(
        PluginCall call,
        DownloadBatchState batch,
        List<BatchFileRequest> fileRequests,
        JSObject headers,
        String network,
        String notification,
        int retries,
        long networkWaitTimeoutMs,
        String lengthHeader
    ) {
        final String batchId = batch.batchId;
        final boolean willWaitForWifi = retries > 0 && networkWaitTimeoutMs > 0L;
        if (!willWaitForWifi) {
            boolean wifiSatisfied;
            try {
                wifiSatisfied = okHttpDownloadExecutor.isWifiSatisfied(network);
            } catch (SecurityException securityException) {
                rollbackBatch(batch);
                call.reject(OkHttpDownloadExecutor.missingNetworkStatePermissionMessage(securityException), securityException);
                return;
            }
            if (!wifiSatisfied) {
                rollbackBatch(batch);
                call.reject("Wi-Fi required for this download");
                return;
            }
        }

        List<OkHttpDownloadExecutor.ActiveDownload> reservations = new ArrayList<>();
        for (BatchFileRequest fileRequest : fileRequests) {
            String childId = DownloadBatchState.fileTaskId(batchId, batch.generation, fileRequest.index);
            if (!reserveTaskIdIfAvailable(childId, OkHttpDownloadExecutor.TRACKED_DOWNLOAD_ID)) {
                releaseOkHttpBatchChildReservations(batchId, batch, reservations);
                rollbackBatch(batch);
                call.reject("Download already exists");
                return;
            }
            OkHttpDownloadExecutor.ActiveDownload reservation = okHttpDownloadExecutor.beginTransfer(childId);
            if (reservation == null) {
                downloads.remove(childId, OkHttpDownloadExecutor.TRACKED_DOWNLOAD_ID);
                releaseOkHttpBatchChildReservations(batchId, batch, reservations);
                rollbackBatch(batch);
                call.reject("Download already exists");
                return;
            }
            batchChildOwners.put(childId, batchId);
            batch.trackChildId(childId);
            reservations.add(reservation);
        }

        synchronized (okHttpBatchHandoffLock) {
            okHttpBatches.put(
                batchId,
                new OkHttpBatchOwnership(
                    batch.generation,
                    fileRequests,
                    reservations,
                    headers,
                    network,
                    retries,
                    networkWaitTimeoutMs,
                    lengthHeader
                )
            );
            batch.committed.set(true);
            okHttpProgressNotifier.started(batchId, call.getString("title"), call.getString("description"), notification);
        }

        JSObject result = new JSObject();
        result.put("id", batchId);
        result.put("state", "RUNNING");
        result.put("progress", 0);
        putBatchEnqueueMetadata(result, batch, fileRequests.size());
        call.resolve(result);

        dispatchNextOkHttpBatchFiles(batch, OKHTTP_BATCH_MAX_IN_FLIGHT);
    }

    private void dispatchNextOkHttpBatchFiles(DownloadBatchState batch, int maxCount) {
        List<BatchFileRequest> toStartRequests = new ArrayList<>();
        List<OkHttpDownloadExecutor.ActiveDownload> toStartReservations = new ArrayList<>();
        JSObject headers;
        String network;
        int retries;
        long networkWaitTimeoutMs;
        String lengthHeader;
        synchronized (okHttpBatchHandoffLock) {
            OkHttpBatchOwnership ownership = okHttpBatches.get(batch.batchId);
            if (
                ownership == null ||
                ownership.generation != batch.generation ||
                !ownsBatch(batch.batchId, batch) ||
                isBatchCancelled(batch) ||
                batch.failed.get()
            ) {
                return;
            }
            headers = ownership.headers;
            network = ownership.network;
            retries = ownership.retries;
            networkWaitTimeoutMs = ownership.networkWaitTimeoutMs;
            lengthHeader = ownership.lengthHeader;
            while (toStartRequests.size() < maxCount && ownership.nextDispatchIndex < ownership.fileRequests.size()) {
                int index = ownership.nextDispatchIndex++;
                toStartRequests.add(ownership.fileRequests.get(index));
                toStartReservations.add(ownership.reservations.get(index));
            }
        }
        for (int i = 0; i < toStartRequests.size(); i++) {
            startOkHttpBatchFile(
                batch,
                toStartRequests.get(i),
                toStartReservations.get(i),
                headers,
                network,
                retries,
                networkWaitTimeoutMs,
                lengthHeader
            );
        }
    }

    private void startOkHttpBatchFile(
        DownloadBatchState batch,
        BatchFileRequest fileRequest,
        OkHttpDownloadExecutor.ActiveDownload reservation,
        JSObject headers,
        String network,
        int retries,
        long networkWaitTimeoutMs,
        String lengthHeader
    ) {
        final String batchId = batch.batchId;
        Runnable transfer = () -> {
            if (!ownsBatch(batchId, batch) || isBatchCancelled(batch)) {
                okHttpDownloadExecutor.abandonTransfer(reservation);
                return;
            }
            try {
                okHttpDownloadExecutor.start(
                    reservation,
                    fileRequest.url,
                    fileRequest.destinationFile,
                    headers,
                    network,
                    retries,
                    networkWaitTimeoutMs,
                    lengthHeader,
                    (childId, progress) ->
                        handler.post(() -> {
                            if (!ownsBatch(batchId, batch)) {
                                return;
                            }
                            long[] bytes = okHttpDownloadExecutor.progressBytes(childId);
                            notifyBatchProgress(batchId, fileRequest.index, progress, bytes[0], bytes[1]);
                            okHttpProgressNotifier.update(batchId, batch.overallProgress());
                        }),
                    (childId, success, cancelled, errorMessage) ->
                        handler.post(() -> {
                            if (cancelled) {
                                okHttpDownloadExecutor.clearCompleted(reservation);
                                if (ownsBatch(batchId, batch) && !isBatchCancelled(batch) && !batch.failed.get()) {
                                    settleCancelledOkHttpBatchFile(batch, fileRequest.index);
                                }
                                return;
                            }
                            if (!ownsBatch(batchId, batch)) {
                                okHttpDownloadExecutor.clearCompleted(reservation);
                                return;
                            }
                            long[] bytes = okHttpDownloadExecutor.progressBytes(childId);
                            int httpStatusCode = reservation.httpStatusCode;
                            okHttpDownloadExecutor.clearCompleted(reservation);
                            if (success) {
                                completeOkHttpBatchFile(batch, fileRequest.index, bytes[0], bytes[1]);
                            } else if (batch.continueOnHttpError && httpStatusCode >= 400) {
                                failOkHttpBatchFileAndContinue(
                                    batch,
                                    fileRequest.index,
                                    errorMessage != null ? errorMessage : "HTTP " + httpStatusCode,
                                    httpStatusCode
                                );
                            } else {
                                failOkHttpBatch(batch, errorMessage != null ? errorMessage : "Download failed", fileRequest.index);
                            }
                        }),
                    okHttpTransferExecutor
                );
            } catch (RuntimeException e) {
                okHttpDownloadExecutor.abandonTransfer(reservation);
                handler.post(() -> {
                    if (ownsBatch(batchId, batch)) {
                        failOkHttpBatch(batch, e.getMessage(), fileRequest.index);
                    }
                });
            }
        };

        if (!runOkHttpTransferWork(transfer)) {
            okHttpDownloadExecutor.abandonTransfer(reservation);
            failOkHttpBatch(batch, "Download manager is shutting down", fileRequest.index);
        }
    }

    private void completeOkHttpBatchFile(DownloadBatchState batch, int fileIndex, long bytesWritten, long bytesTotal) {
        boolean dispatchNext = false;
        synchronized (okHttpBatchHandoffLock) {
            BatchFileCompletionResult completion = completeBatchFile(batch, fileIndex, bytesWritten, bytesTotal);
            if (completion.allDone) {
                finishOkHttpBatchIfCurrent(
                    batch,
                    completion.succeeded,
                    completion.succeeded && !completion.usedCustomCompletionNotification
                );
            } else {
                dispatchNext = true;
            }
        }
        if (dispatchNext) {
            dispatchNextOkHttpBatchFiles(batch, 1);
        }
    }

    private void settleCancelledOkHttpBatchFile(DownloadBatchState batch, int fileIndex) {
        boolean dispatchNext = false;
        synchronized (okHttpBatchHandoffLock) {
            DownloadBatchState current = batches.get(batch.batchId);
            if (current != batch || batch.failed.get() || batch.cancelled.get()) {
                return;
            }
            boolean allSettled = batch.markFileFailed(fileIndex);
            float overall = batch.overallProgress();
            JSObject progressData = new JSObject();
            progressData.put("id", batch.batchId);
            progressData.put("progress", overall);
            progressData.put("fileIndex", fileIndex);
            progressData.put("fileProgress", 0f);
            progressData.put("bytesWritten", 0L);
            progressData.put("bytesTotal", 0L);
            notifyListeners("downloadProgress", progressData);
            if (allSettled) {
                BatchFileCompletionResult completion = finalizeBatchCompletion(batch);
                if (completion.allDone) {
                    finishOkHttpBatchIfCurrent(
                        batch,
                        completion.succeeded,
                        completion.succeeded && !completion.usedCustomCompletionNotification
                    );
                }
            } else {
                okHttpProgressNotifier.update(batch.batchId, overall);
                dispatchNext = true;
            }
        }
        if (dispatchNext) {
            dispatchNextOkHttpBatchFiles(batch, 1);
        }
    }

    private void failOkHttpBatchFileAndContinue(DownloadBatchState batch, int fileIndex, String error, int httpStatusCode) {
        boolean dispatchNext = false;
        synchronized (okHttpBatchHandoffLock) {
            DownloadBatchState current = batches.get(batch.batchId);
            if (current != batch || batch.failed.get() || batch.cancelled.get()) {
                return;
            }
            boolean allSettled = batch.markFileFailed(fileIndex);
            float overall = batch.overallProgress();
            JSObject failedFileData = new JSObject();
            failedFileData.put("id", batch.batchId);
            failedFileData.put("fileIndex", fileIndex);
            failedFileData.put("error", error);
            failedFileData.put("statusCode", httpStatusCode);
            failedFileData.put("progress", overall);
            notifyListeners("downloadFileFailed", failedFileData);
            JSObject progressData = new JSObject();
            progressData.put("id", batch.batchId);
            progressData.put("progress", overall);
            progressData.put("fileIndex", fileIndex);
            progressData.put("fileProgress", 0f);
            progressData.put("bytesWritten", 0L);
            progressData.put("bytesTotal", 0L);
            notifyListeners("downloadProgress", progressData);
            if (allSettled) {
                BatchFileCompletionResult completion = finalizeBatchCompletion(batch);
                if (completion.allDone) {
                    finishOkHttpBatchIfCurrent(
                        batch,
                        completion.succeeded,
                        completion.succeeded && !completion.usedCustomCompletionNotification
                    );
                }
            } else {
                okHttpProgressNotifier.update(batch.batchId, overall);
                dispatchNext = true;
            }
        }
        if (dispatchNext) {
            dispatchNextOkHttpBatchFiles(batch, 1);
        }
    }

    private void failOkHttpBatch(DownloadBatchState batch, String error, int fileIndex) {
        synchronized (okHttpBatchHandoffLock) {
            OkHttpBatchOwnership ownership = takeOkHttpBatchOwnership(batch);
            if (ownership == null) {
                return;
            }
            cancelOkHttpBatchFiles(batch, ownership.fileRequests);
            okHttpProgressNotifier.finished(batch.batchId, false);
            failBatch(batch.batchId, error, fileIndex);
        }
    }

    private OkHttpBatchOwnership takeOkHttpBatchOwnership(DownloadBatchState batch) {
        OkHttpBatchOwnership ownership = okHttpBatches.get(batch.batchId);
        if (ownership == null || ownership.generation != batch.generation) {
            return null;
        }
        return okHttpBatches.remove(batch.batchId, ownership) ? ownership : null;
    }

    private void finishOkHttpBatchIfCurrent(DownloadBatchState batch, boolean success, boolean notifyDefaultCompletion) {
        OkHttpBatchOwnership ownership = takeOkHttpBatchOwnership(batch);
        if (ownership == null) {
            return;
        }
        okHttpProgressNotifier.finished(batch.batchId, success);
        if (success && notifyDefaultCompletion) {
            String notificationMode = batch.notification != null ? batch.notification : "completed";
            if (!OkHttpDownloadProgressNotifier.shouldShowProgressForMode(notificationMode)) {
                DownloadCompletionNotifier.notifyIfRequested(getContext(), batch.batchId, notificationMode, true);
            }
        }
    }

    private static final class BatchFileCompletionResult {

        final boolean allDone;
        final boolean usedCustomCompletionNotification;
        final boolean succeeded;

        BatchFileCompletionResult(boolean allDone, boolean usedCustomCompletionNotification, boolean succeeded) {
            this.allDone = allDone;
            this.usedCustomCompletionNotification = usedCustomCompletionNotification;
            this.succeeded = succeeded;
        }

        static final BatchFileCompletionResult IN_PROGRESS = new BatchFileCompletionResult(false, false, false);
    }

    private void releaseOkHttpBatchChildReservations(
        String batchId,
        DownloadBatchState batch,
        List<OkHttpDownloadExecutor.ActiveDownload> reservations
    ) {
        for (OkHttpDownloadExecutor.ActiveDownload reserved : reservations) {
            okHttpDownloadExecutor.abandonTransfer(reserved);
            unregisterBatchChild(batchId, reserved.id);
        }
        batch.ownedChildIds.clear();
    }

    /**
     * Cancels the transfers of a batch that did not finish yet, keeping the files that already completed, including
     * one whose file is in place while its completion callback is still queued.
     */
    private void cancelOkHttpBatchFiles(DownloadBatchState batch, List<BatchFileRequest> fileRequests) {
        for (BatchFileRequest fileRequest : fileRequests) {
            String childId = DownloadBatchState.fileTaskId(batch.batchId, batch.generation, fileRequest.index);
            if (!batch.isFileCompleted(fileRequest.index) && !batch.isFileFailed(fileRequest.index)) {
                okHttpDownloadExecutor.cancelUnlessCommitted(childId, fileRequest.destinationFile);
            }
        }
    }

    private void stopOkHttpBatch(PluginCall call, String batchId, List<BatchFileRequest> fileRequests) {
        DownloadBatchState batch = batches.get(batchId);
        if (batch == null) {
            call.reject("Download not found");
            return;
        }
        batch.cancelled.set(true);
        cancelOkHttpBatchFiles(batch, fileRequests);
        okHttpProgressNotifier.finished(batchId, false);
        for (String childId : new ArrayList<>(batch.ownedChildIds)) {
            unregisterBatchChild(batchId, childId);
        }
        batch.ownedChildIds.clear();
        batches.remove(batchId, batch);
        removeDownloadNotificationTexts(batchId, batch.generation);
        call.resolve(new JSObject().put("removed", true));
    }

    private DownloadManager.Request buildDownloadRequest(
        String url,
        File destinationFile,
        JSObject headers,
        String network,
        String notification
    ) {
        DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url))
            .setNotificationVisibility(DownloadNotificationVisibility.resolve(notification))
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(true);

        request.setDestinationUri(Uri.fromFile(destinationFile));

        if (headers != null) {
            for (Iterator<String> it = headers.keys(); it.hasNext(); ) {
                String key = it.next();
                request.addRequestHeader(key, headers.getString(key));
            }
        }

        if ("wifi-only".equals(network)) {
            request.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI);
        } else {
            request.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_MOBILE | DownloadManager.Request.NETWORK_WIFI);
        }

        return request;
    }

    private boolean ownsBatch(String batchId, DownloadBatchState expected) {
        return batches.get(batchId) == expected;
    }

    private boolean isBatchCancelled(DownloadBatchState batch) {
        return batch != null && batch.cancelled.get();
    }

    private void releaseChildReservation(String childId, long pendingToken, String batchId) {
        if (!downloads.remove(childId, pendingToken)) {
            batchChildOwners.remove(childId, batchId);
            return;
        }
        batchChildOwners.remove(childId, batchId);
    }

    private void clearChildOwnersForBatch(String batchId) {
        batchChildOwners.entrySet().removeIf((entry) -> batchId.equals(entry.getValue()));
    }

    private void unregisterBatchChildren(DownloadBatchState batch) {
        for (String childId : batch.ownedChildIds) {
            batchChildOwners.remove(childId, batch.batchId);
        }
        batch.ownedChildIds.clear();
    }

    private void rollbackBatch(DownloadBatchState batch) {
        if (batch == null) {
            return;
        }
        stopBatchProgressPolling(batch.batchId, batch.generation);
        batch.rolledBack.set(true);
        if (!batches.remove(batch.batchId, batch)) {
            return;
        }
        for (String childId : new ArrayList<>(batch.ownedChildIds)) {
            unregisterBatchChild(batch.batchId, childId);
        }
        batch.ownedChildIds.clear();
        removeDownloadNotificationTexts(batch.batchId, batch.generation);
    }

    private void unregisterBatchChild(String batchId, String childId) {
        synchronized (taskIdReservationLock) {
            if (!batchId.equals(batchChildOwners.get(childId))) {
                return;
            }
            Long trackedDownloadId = downloads.get(childId);
            if (trackedDownloadId != null) {
                downloads.remove(childId, trackedDownloadId);
            }
            batchChildOwners.remove(childId, batchId);
        }
    }

    boolean shouldPreserveBatchChild(DownloadBatchState batch, int fileIndex, Long systemDownloadId) {
        if (batch.isFileCompleted(fileIndex)) {
            return true;
        }
        if (systemDownloadId != null && isOkHttpDownload(systemDownloadId)) {
            return false;
        }
        if (systemDownloadId == null || isPendingDownload(systemDownloadId)) {
            return false;
        }
        return isSystemDownloadSuccessful(systemDownloadId);
    }

    boolean isSystemDownloadSuccessful(long systemDownloadId) {
        DownloadManager.Query query = new DownloadManager.Query().setFilterById(systemDownloadId);
        Cursor cursor = downloadManager.query(query);
        if (cursor == null) {
            return false;
        }
        try (cursor) {
            if (!cursor.moveToFirst()) {
                return false;
            }
            int statusColumn = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS);
            if (statusColumn < 0) {
                return false;
            }
            return cursor.getInt(statusColumn) == DownloadManager.STATUS_SUCCESSFUL;
        }
    }

    /**
     * Removes the downloads one id per call: {@link DownloadManager} turns several ids into one chain of {@code OR} terms,
     * which SQLite rejects past 1000, so a single call could not remove a large batch.
     */
    private void removeSystemDownloads(List<Long> downloadIds) {
        for (Long downloadId : downloadIds) {
            if (downloadId == null) {
                continue;
            }
            try {
                downloadManager.remove(downloadId);
            } catch (RuntimeException ignored) {
                // Best effort cleanup.
            }
        }
    }

    private void failBatch(String batchId, String error, Integer fileIndex) {
        DownloadBatchState batch = batches.get(batchId);
        if (batch == null || batch.failed.getAndSet(true)) {
            return;
        }
        stopBatchProgressPolling(batchId, batch.generation);
        if (!batches.remove(batchId, batch)) {
            return;
        }

        List<Long> childDownloadIds = new ArrayList<>();
        for (String childId : new ArrayList<>(batch.ownedChildIds)) {
            if (!batchId.equals(batchChildOwners.get(childId))) {
                continue;
            }
            Long childDownloadId = downloads.get(childId);
            DownloadBatchState.BatchIdParts parts = DownloadBatchState.parseFileTaskId(childId);
            if (parts != null && shouldPreserveBatchChild(batch, parts.fileIndex, childDownloadId)) {
                unregisterBatchChild(batchId, childId);
                continue;
            }
            batchChildOwners.remove(childId, batchId);
            if (
                childDownloadId != null &&
                downloads.remove(childId, childDownloadId) &&
                !isPendingDownload(childDownloadId) &&
                !isOkHttpDownload(childDownloadId)
            ) {
                childDownloadIds.add(childDownloadId);
            }
        }
        batch.ownedChildIds.clear();
        removeSystemDownloads(childDownloadIds);
        final long storedGeneration = batch.generation;
        completedNotificationStore.remove(batchId, storedGeneration);
        presentFailedDownloadNotification(batchId, storedGeneration);

        JSObject failedData = new JSObject();
        failedData.put("id", batchId);
        failedData.put("error", error);
        if (fileIndex != null) {
            failedData.put("fileIndex", fileIndex);
        }
        notifyListeners("downloadFailed", failedData);
    }

    private void notifyBatchProgress(String batchId, int fileIndex, float fileProgress, long bytesWritten, long bytesTotal) {
        DownloadBatchState batch = batches.get(batchId);
        if (batch == null || batch.failed.get() || batch.cancelled.get()) {
            return;
        }

        batch.updateFileProgress(fileIndex, fileProgress);
        float overall = batch.overallProgress();

        JSObject progressData = new JSObject();
        progressData.put("id", batchId);
        progressData.put("progress", overall);
        progressData.put("fileIndex", fileIndex);
        progressData.put("fileProgress", fileProgress);
        progressData.put("bytesWritten", bytesWritten);
        progressData.put("bytesTotal", bytesTotal);
        notifyListeners("downloadProgress", progressData);
    }

    private BatchFileCompletionResult completeBatchFile(
        DownloadBatchState expectedBatch,
        int fileIndex,
        long bytesDownloaded,
        long bytesTotal
    ) {
        DownloadBatchState batch = batches.get(expectedBatch.batchId);
        if (batch != expectedBatch || batch.failed.get() || batch.cancelled.get()) {
            return BatchFileCompletionResult.IN_PROGRESS;
        }

        final String batchId = batch.batchId;
        boolean allDone = batch.markFileCompleted(fileIndex);
        notifyBatchProgress(batchId, fileIndex, 1f, bytesDownloaded, bytesTotal);

        if (allDone) {
            return finalizeBatchCompletion(expectedBatch);
        }
        return BatchFileCompletionResult.IN_PROGRESS;
    }

    private BatchFileCompletionResult finalizeBatchCompletion(DownloadBatchState expectedBatch) {
        final String batchId = expectedBatch.batchId;
        final long storedGeneration = expectedBatch.generation;
        stopBatchProgressPolling(batchId, storedGeneration);
        if (!batches.remove(batchId, expectedBatch)) {
            return BatchFileCompletionResult.IN_PROGRESS;
        }
        for (String childId : new ArrayList<>(expectedBatch.ownedChildIds)) {
            unregisterBatchChild(batchId, childId);
        }
        expectedBatch.ownedChildIds.clear();

        JSObject completedData = new JSObject();
        completedData.put("id", batchId);
        int failedCount = expectedBatch.failedCount();
        boolean hasFailedFiles = failedCount > 0;
        if (failedCount > 0) {
            completedData.put("failedCount", failedCount);
        }
        notifyListeners("downloadCompleted", completedData);
        if (hasFailedFiles) {
            completedNotificationStore.remove(batchId, storedGeneration);
            presentFailedDownloadNotification(batchId, storedGeneration);
            return new BatchFileCompletionResult(true, false, false);
        }
        String completionText = completedNotificationStore.takeText(batchId, storedGeneration);
        boolean usedCustomCompletionNotification = completionText != null;
        if (usedCustomCompletionNotification) {
            DownloadCompletedNotificationPresenter.showIfAllowed(getContext(), batchId, completionText);
        }
        discardFailedNotificationText(batchId, storedGeneration);
        return new BatchFileCompletionResult(true, usedCustomCompletionNotification, true);
    }

    private void downloadWithOkHttp(
        PluginCall call,
        String id,
        String url,
        File destinationFile,
        JSObject headers,
        String network,
        String lengthHeader,
        String notification,
        String title,
        String description,
        String completionNotificationText,
        String failedNotificationText,
        int retries,
        long networkWaitTimeoutMs
    ) {
        if (notification == null) {
            notification = "completed";
        }

        final long pendingToken = reservePendingDownload();
        if (!reserveTaskIdIfAvailable(id, pendingToken)) {
            call.reject("Download already exists");
            return;
        }
        okHttpDestinationFiles.put(id, destinationFile);
        final long downloadGeneration = nextGeneration(id);
        setDownloadNotificationTexts(id, completionNotificationText, failedNotificationText, downloadGeneration);

        final String notificationMode = notification;
        final long storedGeneration = downloadGeneration;
        runDownloadManagerWork(
            call,
            () -> {
                if (!isTrackedDownload(id, pendingToken)) {
                    okHttpDestinationFiles.remove(id);
                    removeDownloadNotificationTexts(id, storedGeneration);
                    call.reject("Download was cancelled");
                    return;
                }

                final boolean willWaitForWifi = retries > 0 && networkWaitTimeoutMs > 0L;
                if (!willWaitForWifi) {
                    boolean wifiSatisfied;
                    try {
                        wifiSatisfied = okHttpDownloadExecutor.isWifiSatisfied(network);
                    } catch (SecurityException securityException) {
                        downloads.remove(id, pendingToken);
                        okHttpDestinationFiles.remove(id);
                        removeDownloadNotificationTexts(id, storedGeneration);
                        call.reject(OkHttpDownloadExecutor.missingNetworkStatePermissionMessage(securityException), securityException);
                        return;
                    }
                    if (!wifiSatisfied) {
                        downloads.remove(id, pendingToken);
                        okHttpDestinationFiles.remove(id);
                        removeDownloadNotificationTexts(id, storedGeneration);
                        call.reject("Wi-Fi required for this download");
                        return;
                    }
                }

                OkHttpDownloadExecutor.ActiveDownload okHttpReservation = okHttpDownloadExecutor.beginTransfer(id);
                if (okHttpReservation == null) {
                    downloads.remove(id, pendingToken);
                    okHttpDestinationFiles.remove(id);
                    removeDownloadNotificationTexts(id, storedGeneration);
                    call.reject("Download already exists");
                    return;
                }

                okHttpProgressNotifier.started(id, title, description, notificationMode);

                if (!downloads.replace(id, pendingToken, OkHttpDownloadExecutor.TRACKED_DOWNLOAD_ID)) {
                    okHttpProgressNotifier.abandonDownload(id);
                    okHttpDownloadExecutor.abandonTransfer(okHttpReservation);
                    okHttpDestinationFiles.remove(id, destinationFile);
                    removeDownloadNotificationTexts(id, storedGeneration);
                    call.reject("Download was cancelled");
                    return;
                }

                JSObject result = new JSObject();
                result.put("id", id);
                result.put("status", DownloadManager.STATUS_PENDING);
                call.resolve(result);

                boolean submitted = runOkHttpTransferWork(() -> {
                    try {
                        okHttpDownloadExecutor.start(
                            okHttpReservation,
                            url,
                            destinationFile,
                            headers,
                            network,
                            retries,
                            networkWaitTimeoutMs,
                            lengthHeader,
                            (downloadId, progress) ->
                                handler.post(() -> {
                                    if (!isCurrentOkHttpDownload(downloadId) || !isCurrentOkHttpGeneration(downloadId, storedGeneration)) {
                                        return;
                                    }
                                    okHttpProgressNotifier.update(downloadId, progress);
                                    JSObject progressData = new JSObject();
                                    progressData.put("id", downloadId);
                                    progressData.put("progress", progress);
                                    notifyListeners("downloadProgress", progressData);
                                }),
                            (downloadId, success, cancelled, errorMessage) ->
                                handler.post(() -> {
                                    if (!isCurrentOkHttpDownload(downloadId) || !isCurrentOkHttpGeneration(downloadId, storedGeneration)) {
                                        return;
                                    }
                                    if (cancelled) {
                                        okHttpProgressNotifier.abandonDownload(downloadId);
                                        return;
                                    }
                                    if (success) {
                                        okHttpProgressNotifier.finished(downloadId, true);
                                        JSObject completedData = new JSObject();
                                        completedData.put("id", downloadId);
                                        notifyListeners("downloadCompleted", completedData);
                                        if (!OkHttpDownloadProgressNotifier.shouldShowProgressForMode(notificationMode)) {
                                            DownloadCompletionNotifier.notifyIfRequested(getContext(), downloadId, notificationMode, true);
                                        }
                                        String completionText = completedNotificationStore.takeText(downloadId, storedGeneration);
                                        if (completionText != null) {
                                            DownloadCompletedNotificationPresenter.showIfAllowed(getContext(), downloadId, completionText);
                                        }
                                        discardFailedNotificationText(downloadId, storedGeneration);
                                    } else {
                                        okHttpProgressNotifier.finished(downloadId, false);
                                        okHttpDestinationFiles.remove(downloadId, destinationFile);
                                        completedNotificationStore.remove(downloadId, storedGeneration);
                                        presentFailedDownloadNotification(downloadId, storedGeneration);
                                        JSObject failedData = new JSObject();
                                        failedData.put("id", downloadId);
                                        failedData.put("error", errorMessage != null ? errorMessage : "Download failed");
                                        notifyListeners("downloadFailed", failedData);
                                    }
                                }),
                            okHttpTransferExecutor
                        );
                    } catch (RuntimeException e) {
                        okHttpDownloadExecutor.abandonTransfer(okHttpReservation);
                        handler.post(() -> {
                            if (!isCurrentOkHttpGeneration(id, storedGeneration)) {
                                return;
                            }
                            okHttpProgressNotifier.abandonDownload(id);
                            applyOkHttpStartFailureIfCurrent(id, storedGeneration, destinationFile, e.getMessage());
                        });
                    }
                });
                if (!submitted) {
                    okHttpDownloadExecutor.abandonTransfer(okHttpReservation);
                    handler.post(() -> {
                        if (!isCurrentOkHttpGeneration(id, storedGeneration)) {
                            return;
                        }
                        okHttpProgressNotifier.abandonDownload(id);
                        applyOkHttpStartFailureIfCurrent(id, storedGeneration, destinationFile, "Download manager is shutting down");
                    });
                }
            },
            () -> {
                downloads.remove(id, pendingToken);
                okHttpDestinationFiles.remove(id);
                removeDownloadNotificationTexts(id, storedGeneration);
            }
        );
    }

    private boolean isOkHttpDownload(long trackedDownloadId) {
        return trackedDownloadId == OkHttpDownloadExecutor.TRACKED_DOWNLOAD_ID;
    }

    private void startProgressCheck(final String id, final long downloadId) {
        if (batchChildOwners.containsKey(id)) {
            return;
        }
        runProgressQuery(id, true, downloadId);
    }

    /**
     * Polls every file of a batch with one unfiltered {@link DownloadManager} query, which only returns this app's
     * downloads, and matches the rows by id. Filtering by id would turn the ids into a chain of {@code OR} terms, which
     * SQLite rejects past 1000. A file the query did not return is queried again on its own before it fails the batch,
     * since a row that changes while the cursor is read in windows can be skipped.
     */
    private void startBatchProgressCheck(final String batchId, final DownloadBatchState batchState) {
        final long pollGeneration = batchState.generation;
        final BatchProgressPoll registration = new BatchProgressPoll(pollGeneration);
        synchronized (batchPollRegistrationLock) {
            DownloadBatchState current = batches.get(batchId);
            if (current != batchState || current.generation != pollGeneration) {
                return;
            }
            batchProgressPolls.put(batchId, registration);
        }
        final Runnable[] pollHolder = new Runnable[1];
        Runnable poll = new Runnable() {
            @Override
            public void run() {
                if (batchProgressPolls.get(batchId) != registration) {
                    return;
                }
                DownloadBatchState current = batches.get(batchId);
                if (current == null || current.generation != pollGeneration || isBatchCancelled(current) || current.failed.get()) {
                    batchProgressPolls.remove(batchId, registration);
                    return;
                }

                Map<Long, String> systemIdToChild = new HashMap<>();
                for (String childId : current.ownedChildIds) {
                    DownloadBatchState.BatchIdParts childParts = DownloadBatchState.parseFileTaskId(childId);
                    if (childParts != null && current.isFileCompleted(childParts.fileIndex)) {
                        continue;
                    }
                    Long systemDownloadId = downloads.get(childId);
                    if (
                        systemDownloadId == null ||
                        isPendingDownload(systemDownloadId) ||
                        isOkHttpDownload(systemDownloadId) ||
                        !batchId.equals(batchChildOwners.get(childId))
                    ) {
                        continue;
                    }
                    systemIdToChild.put(systemDownloadId, childId);
                }

                if (systemIdToChild.isEmpty()) {
                    if (shouldScheduleBatchPoll(batchId, registration)) {
                        handler.postDelayed(pollHolder[0], 1000);
                    }
                    return;
                }

                ExecutorService executor = downloadManagerExecutor;
                if (executor == null) {
                    return;
                }
                try {
                    executor.execute(() -> {
                        List<ProgressSnapshot> snapshots = new ArrayList<>();
                        try {
                            try (Cursor cursor = downloadManager.query(new DownloadManager.Query())) {
                                if (cursor != null) {
                                    Set<Long> missingIds = new HashSet<>(systemIdToChild.keySet());
                                    while (cursor.moveToNext()) {
                                        long systemDownloadId = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID));
                                        String childId = systemIdToChild.get(systemDownloadId);
                                        if (childId == null) {
                                            continue;
                                        }
                                        missingIds.remove(systemDownloadId);
                                        int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                                        long bytesDownloaded = cursor.getLong(
                                            cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                                        );
                                        long bytesTotal = cursor.getLong(
                                            cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                                        );
                                        float progress = bytesTotal > 0 ? (float) bytesDownloaded / bytesTotal : 0f;
                                        snapshots.add(
                                            new ProgressSnapshot(
                                                childId,
                                                systemDownloadId,
                                                progress,
                                                status,
                                                true,
                                                bytesDownloaded,
                                                bytesTotal
                                            )
                                        );
                                    }
                                    for (Long missingId : missingIds) {
                                        ProgressSnapshot confirmed = queryProgressSnapshot(systemIdToChild.get(missingId), missingId);
                                        if (confirmed != null) {
                                            snapshots.add(confirmed);
                                        }
                                    }
                                }
                            }
                        } catch (RuntimeException ignored) {
                            // Query failures are handled by scheduling the next poll.
                        }
                        handler.post(() -> {
                            deliverBatchProgressSnapshots(batchId, pollGeneration, snapshots);
                            if (shouldScheduleBatchPoll(batchId, registration)) {
                                handler.postDelayed(pollHolder[0], 1000);
                            }
                        });
                    });
                } catch (RejectedExecutionException ignored) {
                    // Plugin is shutting down; stop polling quietly.
                    batchProgressPolls.remove(batchId, registration);
                }
            }
        };
        pollHolder[0] = poll;
        handler.post(poll);
    }

    private void stopBatchProgressPolling(String batchId, long generation) {
        batchProgressPolls.computeIfPresent(batchId, (key, poll) -> poll.generation == generation ? null : poll);
    }

    private boolean shouldScheduleBatchPoll(String batchId, BatchProgressPoll registration) {
        if (batchProgressPolls.get(batchId) != registration) {
            return false;
        }
        DownloadBatchState current = batches.get(batchId);
        return current != null && current.generation == registration.generation;
    }

    /**
     * One running progress poll loop of a batch, compared by identity so that restarting the poll for the same
     * generation, after a failed stop restores the batch, ends the loop it replaces instead of running beside it.
     */
    private static final class BatchProgressPoll {

        final long generation;

        BatchProgressPoll(long generation) {
            this.generation = generation;
        }
    }

    private void deliverBatchProgressSnapshots(String batchId, long pollGeneration, List<ProgressSnapshot> snapshots) {
        DownloadBatchState batchState = batches.get(batchId);
        if (batchState == null || batchState.generation != pollGeneration) {
            return;
        }
        for (ProgressSnapshot snapshot : snapshots) {
            DownloadBatchState.BatchIdParts parts = resolveOwnedBatchChild(snapshot.id);
            if (parts != null && batchState.isFileCompleted(parts.fileIndex)) {
                continue;
            }
            Long trackedDownloadId = downloads.get(snapshot.id);
            if (
                trackedDownloadId == null ||
                trackedDownloadId.longValue() != snapshot.systemDownloadId ||
                !isTrackedDownload(snapshot.id, trackedDownloadId)
            ) {
                continue;
            }
            if (!snapshot.found) {
                if (parts == null) {
                    continue;
                }
                failBatch(batchId, "Download not found", parts.fileIndex);
                return;
            }
            deliverProgressSnapshot(snapshot.id, trackedDownloadId, false, snapshot, null);
        }
    }

    private void checkDownloadStatus(String id) {
        Long trackedDownloadId = downloads.get(id);
        if (trackedDownloadId == null || isPendingDownload(trackedDownloadId)) {
            return;
        }
        runProgressQuery(id, false, trackedDownloadId);
    }

    private void runProgressQuery(final String id, final boolean scheduleNext, final long systemDownloadId) {
        if (!isTrackedDownload(id, systemDownloadId)) {
            return;
        }

        ExecutorService executor = downloadManagerExecutor;
        if (executor == null) {
            return;
        }

        final Long capturedGeneration = generationFor(id);

        try {
            executor.execute(() -> {
                ProgressSnapshot snapshot = queryProgressSnapshot(id, systemDownloadId);
                handler.post(() -> deliverProgressSnapshot(id, systemDownloadId, scheduleNext, snapshot, capturedGeneration));
            });
        } catch (RejectedExecutionException ignored) {
            // Plugin is shutting down; stop polling quietly.
        }
    }

    private ProgressSnapshot queryProgressSnapshot(String id, long systemDownloadId) {
        if (!isTrackedDownload(id, systemDownloadId)) {
            return null;
        }

        DownloadManager.Query query = new DownloadManager.Query().setFilterById(systemDownloadId);
        Cursor cursor = downloadManager.query(query);
        if (cursor == null) {
            return ProgressSnapshot.notFound(id, systemDownloadId);
        }
        try (cursor) {
            if (!cursor.moveToFirst()) {
                return ProgressSnapshot.notFound(id, systemDownloadId);
            }

            int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
            long bytesDownloaded = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
            long bytesTotal = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
            float progress = bytesTotal > 0 ? (float) bytesDownloaded / bytesTotal : 0f;
            return new ProgressSnapshot(id, systemDownloadId, progress, status, true, bytesDownloaded, bytesTotal);
        }
    }

    private void deliverProgressSnapshot(
        String id,
        long systemDownloadId,
        boolean scheduleNext,
        ProgressSnapshot snapshot,
        Long capturedGeneration
    ) {
        if (snapshot == null || !snapshot.found || !isTrackedDownload(id, systemDownloadId)) {
            return;
        }

        DownloadBatchState.BatchIdParts batchParts = resolveOwnedBatchChild(snapshot.id);
        boolean shouldContinue = true;

        if (batchParts != null) {
            if (snapshot.status == DownloadManager.STATUS_SUCCESSFUL) {
                DownloadBatchState owningBatch = batches.get(batchParts.batchId);
                if (owningBatch != null && owningBatch.generation == batchParts.generation) {
                    completeBatchFile(owningBatch, batchParts.fileIndex, snapshot.bytesDownloaded, snapshot.bytesTotal);
                }
                shouldContinue = false;
            } else if (snapshot.status == DownloadManager.STATUS_FAILED) {
                failBatch(batchParts.batchId, "Download failed", batchParts.fileIndex);
                shouldContinue = false;
            } else {
                notifyBatchProgress(
                    batchParts.batchId,
                    batchParts.fileIndex,
                    snapshot.progress,
                    snapshot.bytesDownloaded,
                    snapshot.bytesTotal
                );
            }
        } else {
            JSObject progressData = new JSObject();
            progressData.put("id", snapshot.id);
            progressData.put("progress", snapshot.progress);
            progressData.put("bytesWritten", snapshot.bytesDownloaded);
            progressData.put("bytesTotal", snapshot.bytesTotal);
            notifyListeners("downloadProgress", progressData);

            if (snapshot.status == DownloadManager.STATUS_SUCCESSFUL) {
                JSObject completedData = new JSObject();
                completedData.put("id", snapshot.id);
                notifyListeners("downloadCompleted", completedData);
                String completionText =
                    capturedGeneration != null ? completedNotificationStore.takeText(snapshot.id, capturedGeneration) : null;
                if (completionText != null) {
                    DownloadCompletedNotificationPresenter.showIfAllowed(getContext(), snapshot.id, completionText);
                }
                if (capturedGeneration != null) {
                    discardFailedNotificationText(snapshot.id, capturedGeneration);
                }
                shouldContinue = false;
            } else if (snapshot.status == DownloadManager.STATUS_FAILED) {
                JSObject failedData = new JSObject();
                failedData.put("id", snapshot.id);
                failedData.put("error", "Download failed");
                notifyListeners("downloadFailed", failedData);
                if (capturedGeneration != null) {
                    completedNotificationStore.remove(snapshot.id, capturedGeneration);
                    presentFailedDownloadNotification(snapshot.id, capturedGeneration);
                }
                shouldContinue = false;
            }
        }

        if (scheduleNext && shouldContinue) {
            handler.postDelayed(() -> runProgressQuery(id, true, systemDownloadId), 1000);
        }
    }

    private static final class ProgressSnapshot {

        private final String id;
        private final long systemDownloadId;
        private final float progress;
        private final int status;
        private final boolean found;
        private final long bytesDownloaded;
        private final long bytesTotal;

        private ProgressSnapshot(
            String id,
            long systemDownloadId,
            float progress,
            int status,
            boolean found,
            long bytesDownloaded,
            long bytesTotal
        ) {
            this.id = id;
            this.systemDownloadId = systemDownloadId;
            this.progress = progress;
            this.status = status;
            this.found = found;
            this.bytesDownloaded = bytesDownloaded;
            this.bytesTotal = bytesTotal;
        }

        private static ProgressSnapshot notFound(String id, long systemDownloadId) {
            return new ProgressSnapshot(id, systemDownloadId, 0f, -1, false, 0, 0);
        }
    }

    @PluginMethod
    public void pause(PluginCall call) {
        String id = call.getString("id");
        if (id != null && batches.containsKey(id)) {
            call.reject("Pausing batch downloads is not supported on Android");
            return;
        }
        call.reject("Pausing individual downloads is not supported on Android");
    }

    @PluginMethod
    public void resume(PluginCall call) {
        String id = call.getString("id");
        if (id != null && batches.containsKey(id)) {
            call.reject("Resuming batch downloads is not supported on Android");
            return;
        }
        call.reject("Resuming individual downloads is not supported on Android");
    }

    @PluginMethod
    public void stop(PluginCall call) {
        String id = call.getString("id");
        if (id == null) {
            call.reject("Download not found");
            return;
        }

        if (okHttpBatches.containsKey(id)) {
            synchronized (okHttpBatchHandoffLock) {
                OkHttpBatchOwnership okHttpBatchOwnership = okHttpBatches.remove(id);
                if (okHttpBatchOwnership == null) {
                    call.reject("Download not found");
                    return;
                }
                stopOkHttpBatch(call, id, okHttpBatchOwnership.fileRequests);
            }
            return;
        }

        if (batches.containsKey(id)) {
            stopBatch(call, id);
            return;
        }

        final Long stoppedGeneration = generationFor(id);
        Long downloadId = downloads.remove(id);
        if (downloadId == null) {
            call.reject("Download not found");
            return;
        }

        if (isPendingDownload(downloadId)) {
            okHttpDestinationFiles.remove(id);
            if (stoppedGeneration != null) {
                removeDownloadNotificationTexts(id, stoppedGeneration);
            }
            call.resolve(new JSObject().put("removed", false));
            return;
        }

        if (isOkHttpDownload(downloadId)) {
            File destinationFile = okHttpDestinationFiles.remove(id);
            boolean cancelled = okHttpDownloadExecutor.cancel(id, destinationFile);
            okHttpProgressNotifier.finished(id, false);
            okHttpDownloadExecutor.clearCompleted(id);
            if (stoppedGeneration != null) {
                removeDownloadNotificationTexts(id, stoppedGeneration);
            }
            call.resolve(new JSObject().put("removed", cancelled));
            return;
        }

        final long systemDownloadId = downloadId;
        final String stoppedId = id;
        final long generation = stoppedGeneration != null ? stoppedGeneration.longValue() : 0L;
        runDownloadManagerWork(
            call,
            () -> {
                try {
                    int removedDownloads = downloadManager.remove(systemDownloadId);
                    if (stoppedGeneration != null) {
                        removeDownloadNotificationTexts(stoppedId, generation);
                    }
                    call.resolve(new JSObject().put("removed", removedDownloads > 0));
                } catch (RuntimeException e) {
                    downloads.putIfAbsent(stoppedId, systemDownloadId);
                    call.reject("Download could not be removed", e);
                }
            },
            () -> downloads.putIfAbsent(stoppedId, systemDownloadId)
        );
    }

    private void stopBatch(PluginCall call, String batchId) {
        DownloadBatchState batch = batches.get(batchId);
        if (batch == null) {
            call.reject("Download not found");
            return;
        }
        batch.cancelled.set(true);
        stopBatchProgressPolling(batchId, batch.generation);

        List<StoppedBatchChild> stoppedChildren = new ArrayList<>();
        for (String childId : new ArrayList<>(batch.ownedChildIds)) {
            if (!batchId.equals(batchChildOwners.get(childId))) {
                continue;
            }
            Long childDownloadId = downloads.get(childId);
            DownloadBatchState.BatchIdParts parts = DownloadBatchState.parseFileTaskId(childId);
            if (parts != null && shouldPreserveBatchChild(batch, parts.fileIndex, childDownloadId)) {
                unregisterBatchChild(batchId, childId);
                continue;
            }
            batchChildOwners.remove(childId, batchId);
            if (childDownloadId != null && downloads.remove(childId, childDownloadId)) {
                stoppedChildren.add(new StoppedBatchChild(childId, childDownloadId));
            }
        }

        final long storedGeneration = batch.generation;
        runDownloadManagerWork(
            call,
            () -> {
                try {
                    List<Long> systemDownloadIds = new ArrayList<>();
                    for (StoppedBatchChild stoppedChild : stoppedChildren) {
                        if (!isPendingDownload(stoppedChild.downloadId)) {
                            systemDownloadIds.add(stoppedChild.downloadId);
                        }
                    }
                    removeSystemDownloads(systemDownloadIds);
                    List<StoppedBatchChild> stillActiveChildren = new ArrayList<>();
                    for (StoppedBatchChild stoppedChild : stoppedChildren) {
                        if (isPendingDownload(stoppedChild.downloadId)) {
                            continue;
                        }
                        if (isSystemDownloadActive(stoppedChild.downloadId)) {
                            stillActiveChildren.add(stoppedChild);
                        }
                    }
                    if (!stillActiveChildren.isEmpty()) {
                        restoreStoppedBatchChildren(batch, batchId, stillActiveChildren);
                        call.reject("Download could not be removed");
                        return;
                    }
                    if (!batches.remove(batchId, batch)) {
                        call.reject("Download not found");
                        return;
                    }
                    batch.ownedChildIds.clear();
                    clearChildOwnersForBatch(batchId);
                    removeDownloadNotificationTexts(batchId, storedGeneration);
                    call.resolve(new JSObject().put("removed", !systemDownloadIds.isEmpty()));
                } catch (RuntimeException e) {
                    restoreStoppedBatchChildren(batch, batchId, stoppedChildren);
                    call.reject("Download could not be removed", e);
                }
            },
            () -> restoreStoppedBatchChildren(batch, batchId, stoppedChildren)
        );
    }

    private static final class StoppedBatchChild {

        final String childId;
        final long downloadId;

        StoppedBatchChild(String childId, long downloadId) {
            this.childId = childId;
            this.downloadId = downloadId;
        }
    }

    private void restoreStoppedBatchChildren(DownloadBatchState batch, String batchId, List<StoppedBatchChild> stoppedChildren) {
        batch.cancelled.set(false);
        boolean restoredAny = false;
        for (StoppedBatchChild stoppedChild : stoppedChildren) {
            Long currentDownloadId = downloads.get(stoppedChild.childId);
            if (currentDownloadId != null && currentDownloadId.longValue() != stoppedChild.downloadId) {
                continue;
            }
            String currentOwner = batchChildOwners.get(stoppedChild.childId);
            if (currentOwner != null && !currentOwner.equals(batchId)) {
                continue;
            }
            if (currentDownloadId == null) {
                Long displaced = downloads.putIfAbsent(stoppedChild.childId, stoppedChild.downloadId);
                if (displaced != null && displaced.longValue() != stoppedChild.downloadId) {
                    continue;
                }
            }
            batchChildOwners.put(stoppedChild.childId, batchId);
            batch.trackChildId(stoppedChild.childId);
            restoredAny = true;
        }
        if (restoredAny && batch.committed.get() && !batch.rolledBack.get() && batches.get(batchId) == null) {
            batches.putIfAbsent(batchId, batch);
        }
        if (restoredAny) {
            startBatchProgressCheck(batchId, batch);
        }
    }

    private boolean isSystemDownloadActive(long systemDownloadId) {
        DownloadManager.Query query = new DownloadManager.Query().setFilterById(systemDownloadId);
        Cursor cursor = downloadManager.query(query);
        if (cursor == null) {
            return false;
        }
        try (cursor) {
            return cursor.moveToFirst();
        }
    }

    private boolean tryResolveOwnedBatchChildCheckStatus(PluginCall call, String id) {
        DownloadBatchState.BatchIdParts parts = resolveOwnedBatchChild(id);
        if (parts == null) {
            return false;
        }
        DownloadBatchState batch = batches.get(parts.batchId);
        if (batch == null || batch.generation != parts.generation) {
            return false;
        }
        JSObject result = new JSObject();
        result.put("id", id);
        if (batch.failed.get() || batch.cancelled.get()) {
            result.put("state", "ERROR");
        } else if (batch.isFileFailed(parts.fileIndex)) {
            result.put("state", "ERROR");
            result.put("progress", 0);
        } else if (batch.isFileCompleted(parts.fileIndex)) {
            result.put("state", "DONE");
            result.put("progress", 1);
        } else {
            result.put("state", "RUNNING");
            result.put("progress", batch.fileProgressAt(parts.fileIndex));
        }
        call.resolve(result);
        return true;
    }

    @PluginMethod
    public void checkStatus(PluginCall call) {
        String id = call.getString("id");
        if (id == null) {
            call.reject("Download not found");
            return;
        }

        DownloadBatchState batch = batches.get(id);
        if (batch != null) {
            JSObject result = new JSObject();
            result.put("id", id);
            result.put("state", batch.failed.get() ? "ERROR" : "RUNNING");
            result.put("progress", batch.overallProgress());
            call.resolve(result);
            return;
        }

        Long trackedDownloadId = downloads.get(id);
        if (trackedDownloadId == null || isPendingDownload(trackedDownloadId)) {
            if (tryResolveOwnedBatchChildCheckStatus(call, id)) {
                return;
            }
            call.reject("Download not found");
            return;
        }

        if (isOkHttpDownload(trackedDownloadId)) {
            OkHttpDownloadExecutor.ActiveDownload active = okHttpDownloadExecutor.getActive(id);
            JSObject result = new JSObject();
            result.put("id", id);
            if (active == null) {
                if (tryResolveOwnedBatchChildCheckStatus(call, id)) {
                    return;
                }
                call.reject("Download not found");
                return;
            } else {
                result.put("status", mapOkHttpStateToDownloadManagerStatus(active.state));
                result.put("bytesDownloaded", active.bytesWritten);
                result.put("bytesTotal", active.bytesTotal);
                if (active.state == OkHttpDownloadExecutor.State.ERROR && active.errorMessage != null) {
                    result.put("reasonText", active.errorMessage);
                }
            }
            call.resolve(result);
            return;
        }

        final long downloadId = trackedDownloadId;
        runDownloadManagerWork(call, () -> {
            DownloadManager.Query query = new DownloadManager.Query().setFilterById(downloadId);
            try {
                Cursor cursor = downloadManager.query(query);
                if (cursor == null) {
                    call.reject("Download not found");
                    return;
                }
                try (cursor) {
                    if (cursor.moveToFirst()) {
                        call.resolve(getDownloadStatus(cursor));
                    } else {
                        call.reject("Download not found");
                    }
                }
            } catch (RuntimeException e) {
                call.reject("Download status could not be read", e);
            }
        });
    }

    private void runDownloadManagerWork(PluginCall call, Runnable work) {
        runDownloadManagerWork(call, work, null);
    }

    private void runDownloadManagerWork(PluginCall call, Runnable work, Runnable onFailure) {
        ExecutorService executor = downloadManagerExecutor;
        if (executor == null) {
            if (onFailure != null) {
                onFailure.run();
            }
            call.reject("Download manager is not available");
            return;
        }

        try {
            executor.execute(work);
        } catch (RejectedExecutionException e) {
            if (onFailure != null) {
                onFailure.run();
            }
            call.reject("Download manager is shutting down", e);
        }
    }

    private boolean runOkHttpTransferWork(Runnable work) {
        ExecutorService executor = okHttpTransferExecutor;
        if (executor == null) {
            return false;
        }
        try {
            executor.execute(work);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    private JSObject getDownloadStatus(Cursor cursor) {
        int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
        long bytesDownloaded = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
        long bytesTotal = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));

        JSObject result = new JSObject();
        result.put("status", status);
        result.put("bytesDownloaded", bytesDownloaded);
        result.put("bytesTotal", bytesTotal);

        if (status == DownloadManager.STATUS_FAILED) {
            int reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON));
            result.put("reason", reason);
            result.put("reasonText", getReasonText(status, reason));
        }

        return result;
    }

    private int mapOkHttpStateToDownloadManagerStatus(OkHttpDownloadExecutor.State state) {
        switch (state) {
            case PENDING:
                return DownloadManager.STATUS_PENDING;
            case RUNNING:
                return DownloadManager.STATUS_RUNNING;
            case DONE:
                return DownloadManager.STATUS_SUCCESSFUL;
            case ERROR:
            case CANCELLED:
                return DownloadManager.STATUS_FAILED;
            default:
                return DownloadManager.STATUS_PENDING;
        }
    }

    private String getReasonText(int status, int reason) {
        if (status == DownloadManager.STATUS_FAILED) {
            switch (reason) {
                case DownloadManager.ERROR_CANNOT_RESUME:
                    return "ERROR_CANNOT_RESUME";
                case DownloadManager.ERROR_DEVICE_NOT_FOUND:
                    return "ERROR_DEVICE_NOT_FOUND";
                case DownloadManager.ERROR_FILE_ALREADY_EXISTS:
                    return "ERROR_FILE_ALREADY_EXISTS";
                case DownloadManager.ERROR_FILE_ERROR:
                    return "ERROR_FILE_ERROR";
                case DownloadManager.ERROR_HTTP_DATA_ERROR:
                    return "ERROR_HTTP_DATA_ERROR";
                case DownloadManager.ERROR_INSUFFICIENT_SPACE:
                    return "ERROR_INSUFFICIENT_SPACE";
                case DownloadManager.ERROR_TOO_MANY_REDIRECTS:
                    return "ERROR_TOO_MANY_REDIRECTS";
                case DownloadManager.ERROR_UNHANDLED_HTTP_CODE:
                    return "ERROR_UNHANDLED_HTTP_CODE";
                default:
                    return "ERROR_UNKNOWN";
            }
        }
        return "UNKNOWN";
    }

    @PluginMethod
    public void getFileInfo(PluginCall call) {
        String path = call.getString("path");
        if (path == null) {
            call.reject("Missing path");
            return;
        }

        Uri fileUri = Uri.parse(path);
        JSObject result = new JSObject();
        result.put("size", fileUri.getPath() != null ? new java.io.File(fileUri.getPath()).length() : 0);
        result.put("type", getContext().getContentResolver().getType(fileUri));
        call.resolve(result);
    }

    @Override
    protected void handleOnDestroy() {
        super.handleOnDestroy();
        if (downloadReceiver != null) {
            getContext().unregisterReceiver(downloadReceiver);
        }
        if (downloadManagerExecutor != null) {
            downloadManagerExecutor.shutdown();
            downloadManagerExecutor = null;
        }
        if (okHttpDownloadExecutor != null) {
            okHttpDownloadExecutor.shutdown();
        }
        if (okHttpTransferExecutor != null) {
            okHttpTransferExecutor.shutdown();
            okHttpTransferExecutor = null;
        }
        if (okHttpProgressNotifier != null) {
            okHttpProgressNotifier.shutdown();
        }
    }

    @PluginMethod
    public void getPluginVersion(final PluginCall call) {
        try {
            final JSObject ret = new JSObject();
            ret.put("version", this.pluginVersion);
            call.resolve(ret);
        } catch (final Exception e) {
            call.reject("Could not get plugin version", e);
        }
    }
}
