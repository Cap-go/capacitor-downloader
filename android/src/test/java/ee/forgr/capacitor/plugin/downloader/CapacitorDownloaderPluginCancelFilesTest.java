package ee.forgr.capacitor.plugin.downloader;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.app.DownloadManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class CapacitorDownloaderPluginCancelFilesTest {

    private CapacitorDownloaderPlugin plugin;
    private MockWebServer server;
    private Context context;
    private ExecutorService downloadManagerExecutor;
    private ExecutorService okHttpTransferExecutor;
    private OkHttpDownloadExecutor okHttpDownloadExecutor;
    private OkHttpDownloadProgressNotifier okHttpProgressNotifier;
    private List<String> completedEvents;
    private volatile List<String> completedEventsWhenCancelFilesResolved;
    private List<String> failedEvents;
    private List<Boolean> progressEventHeldHandoffLock;
    private List<File> createdDirs;
    private List<CountDownLatch> latchesToRelease;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        server = new MockWebServer();
        server.start(InetAddress.getByName("127.0.0.1"), 0);

        completedEvents = Collections.synchronizedList(new ArrayList<>());
        failedEvents = Collections.synchronizedList(new ArrayList<>());
        progressEventHeldHandoffLock = Collections.synchronizedList(new ArrayList<>());
        createdDirs = new ArrayList<>();
        latchesToRelease = Collections.synchronizedList(new ArrayList<>());

        plugin = spy(
            new CapacitorDownloaderPlugin() {
                @Override
                protected void notifyListeners(String eventName, JSObject data) {
                    if ("downloadProgress".equals(eventName)) {
                        progressEventHeldHandoffLock.add(holdsHandoffLock());
                    } else if ("downloadCompleted".equals(eventName)) {
                        completedEvents.add(data.getString("id"));
                    } else if ("downloadFailed".equals(eventName)) {
                        failedEvents.add(data.getString("id") + ":" + data.getString("error"));
                    }
                }
            }
        );
        downloadManagerExecutor = Executors.newSingleThreadExecutor();
        okHttpTransferExecutor = Executors.newFixedThreadPool(4);
        okHttpDownloadExecutor = new OkHttpDownloadExecutor(context);
        okHttpProgressNotifier = new OkHttpDownloadProgressNotifier(context);

        doReturn(context).when(plugin).getContext();

        setField(plugin, "downloadManager", Mockito.mock(DownloadManager.class));
        setField(plugin, "downloadManagerExecutor", downloadManagerExecutor);
        setField(plugin, "okHttpTransferExecutor", okHttpTransferExecutor);
        setField(plugin, "okHttpDownloadExecutor", okHttpDownloadExecutor);
        setField(plugin, "okHttpProgressNotifier", okHttpProgressNotifier);
        setField(plugin, "completedNotificationStore", new DownloadCompletedNotificationStore(context));
        setField(plugin, "failedNotificationStore", new DownloadFailedNotificationStore(context));
        setField(plugin, "handler", new Handler(Looper.getMainLooper()));
    }

    @After
    public void tearDown() throws Exception {
        if (latchesToRelease != null) {
            for (CountDownLatch latch : latchesToRelease) {
                latch.countDown();
            }
        }
        if (okHttpDownloadExecutor != null) {
            okHttpDownloadExecutor.shutdown();
        }
        if (okHttpProgressNotifier != null) {
            okHttpProgressNotifier.shutdown();
        }
        if (okHttpTransferExecutor != null) {
            okHttpTransferExecutor.shutdownNow();
            okHttpTransferExecutor.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (downloadManagerExecutor != null) {
            downloadManagerExecutor.shutdownNow();
            downloadManagerExecutor.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (server != null) {
            server.shutdown();
        }
        for (File dir : createdDirs) {
            deleteRecursively(dir);
        }
    }

    @Test(timeout = 20_000)
    public void cancelFilesOnlyWaitingDropsOnlyQueuedIndexesAndFinishesActive() throws Exception {
        String batchId = "waiting-explicit";
        byte[] payload = "file-content".getBytes(StandardCharsets.UTF_8);
        CountDownLatch slotsOccupied = new CountDownLatch(4);
        CountDownLatch releaseActive = trackLatch(new CountDownLatch(1));
        Set<String> requestedPaths = ConcurrentHashMap.newKeySet();
        installSlotControlledDispatcher(payload, slotsOccupied, releaseActive, requestedPaths);

        String[] destinations = registerDestinations(batchId, 6);
        startBatch(batchId, destinations);
        assertTrue(slotsOccupied.await(10, TimeUnit.SECONDS));

        List<Integer> activeIndexes = indexesMatchingState(6, requestedPaths, true);
        List<Integer> waitingIndexes = indexesMatchingState(6, requestedPaths, false);
        assertEquals(4, activeIndexes.size());
        assertEquals(2, waitingIndexes.size());

        // Request two active indexes plus both waiting indexes; only waiting indexes should drop.
        List<Integer> dropped = invokeCancelFiles(
            batchId,
            new JSONArray(Arrays.asList(waitingIndexes.get(1), activeIndexes.get(0), activeIndexes.get(1), waitingIndexes.get(0))),
            true
        );
        assertEquals(waitingIndexes, dropped);

        releaseActive.countDown();
        waitForCompletedEvent(batchId);

        for (int index : waitingIndexes) {
            assertFalse(requestedPaths.contains("/file-" + index));
            assertFalse(destinationFile(destinations[index]).exists());
        }
        for (int index : activeIndexes) {
            File file = destinationFile(destinations[index]);
            assertTrue("expected active file " + index + " on disk", file.exists());
            assertEquals(payload.length, file.length());
        }
        assertTrue(failedEvents.isEmpty());
        assertEquals(1, completedEvents.size());
        assertFalse(getBatchesMap().containsKey(batchId));
    }

    @Test(timeout = 20_000)
    public void cancelFilesOnlyWaitingWithoutFileIndexesDropsAllQueuedFiles() throws Exception {
        String batchId = "waiting-omitted";
        byte[] payload = "ok-data".getBytes(StandardCharsets.UTF_8);
        CountDownLatch slotsOccupied = new CountDownLatch(4);
        CountDownLatch releaseActive = trackLatch(new CountDownLatch(1));
        Set<String> requestedPaths = ConcurrentHashMap.newKeySet();
        installSlotControlledDispatcher(payload, slotsOccupied, releaseActive, requestedPaths);

        String[] destinations = registerDestinations(batchId, 6);
        startBatch(batchId, destinations);
        assertTrue(slotsOccupied.await(10, TimeUnit.SECONDS));

        List<Integer> waitingIndexes = indexesMatchingState(6, requestedPaths, false);
        assertEquals(2, waitingIndexes.size());

        List<Integer> dropped = invokeCancelFiles(batchId, null, true);
        assertEquals(waitingIndexes, dropped);

        releaseActive.countDown();
        waitForCompletedEvent(batchId);

        for (int index : waitingIndexes) {
            assertFalse(requestedPaths.contains("/file-" + index));
        }
        assertTrue(failedEvents.isEmpty());
        assertEquals(1, completedEvents.size());
    }

    @Test(timeout = 20_000)
    public void cancelFilesActiveAndWaitingCancelsTargetedAndCleansTempFiles() throws Exception {
        String batchId = "cancel-active";
        byte[] payload = "remaining".getBytes(StandardCharsets.UTF_8);
        CountDownLatch activeStarted = new CountDownLatch(4);
        CountDownLatch releaseActive = trackLatch(new CountDownLatch(1));
        Set<String> requestedPaths = ConcurrentHashMap.newKeySet();
        installSlotControlledDispatcher(payload, activeStarted, releaseActive, requestedPaths);

        String[] destinations = registerDestinations(batchId, 5);
        startBatch(batchId, destinations);
        assertTrue(activeStarted.await(10, TimeUnit.SECONDS));

        List<Integer> activeIndexes = indexesMatchingState(5, requestedPaths, true);
        List<Integer> waitingIndexes = indexesMatchingState(5, requestedPaths, false);
        assertEquals(4, activeIndexes.size());
        assertEquals(1, waitingIndexes.size());

        int activeToCancel = activeIndexes.get(0);
        int waitingToCancel = waitingIndexes.get(0);
        List<Integer> expected = Arrays.asList(Math.min(activeToCancel, waitingToCancel), Math.max(activeToCancel, waitingToCancel));

        // Cancel one active file and the queued file.
        List<Integer> dropped = invokeCancelFiles(batchId, new JSONArray(Arrays.asList(waitingToCancel, activeToCancel)), false);
        assertEquals(expected, dropped);

        // Calling again for already-cancelled indexes returns empty.
        List<Integer> repeat = invokeCancelFiles(batchId, new JSONArray(Arrays.asList(activeToCancel, waitingToCancel)), false);
        assertTrue(repeat.isEmpty());

        DownloadBatchState activeBatch = getBatchesMap().get(batchId);
        assertNotNull(activeBatch);
        String cancelledChildId = DownloadBatchState.fileTaskId(batchId, activeBatch.generation, activeToCancel);
        PluginCall cancelledChildStatusCall = Mockito.mock(PluginCall.class);
        when(cancelledChildStatusCall.getString("id")).thenReturn(cancelledChildId);
        plugin.checkStatus(cancelledChildStatusCall);
        verify(cancelledChildStatusCall).reject("Download not found");

        PluginCall batchStatusCall = Mockito.mock(PluginCall.class);
        AtomicReference<JSObject> batchStatusResult = new AtomicReference<>();
        when(batchStatusCall.getString("id")).thenReturn(batchId);
        doAnswer((invocation) -> {
            batchStatusResult.set(invocation.getArgument(0));
            return null;
        })
            .when(batchStatusCall)
            .resolve(any(JSObject.class));
        plugin.checkStatus(batchStatusCall);
        assertNotNull(batchStatusResult.get());
        assertEquals("RUNNING", batchStatusResult.get().getString("state"));

        releaseActive.countDown();
        waitForCompletedEvent(batchId);

        assertFalse(requestedPaths.contains("/file-" + waitingToCancel));
        File batchDir = destinationFile(destinations[0]).getParentFile();
        File[] leftoverTemps = batchDir.listFiles((dir, name) -> name.endsWith(".capgo-download"));
        assertTrue(leftoverTemps == null || leftoverTemps.length == 0);
        assertFalse(destinationFile(destinations[activeToCancel]).exists());
        assertFalse(destinationFile(destinations[waitingToCancel]).exists());
        for (int index : activeIndexes) {
            if (index != activeToCancel) {
                assertTrue("expected file " + index + " on disk", destinationFile(destinations[index]).exists());
            }
        }
        assertTrue(failedEvents.isEmpty());
        assertEquals(1, completedEvents.size());
    }

    @Test(timeout = 20_000)
    public void cancelFilesIgnoresInvalidOutOfRangeNonIntegerAndDuplicatesAndRejectsNonArray() throws Exception {
        String batchId = "invalid-indexes";
        byte[] payload = "body".getBytes(StandardCharsets.UTF_8);
        CountDownLatch activeStarted = new CountDownLatch(4);
        CountDownLatch releaseActive = trackLatch(new CountDownLatch(1));
        Set<String> requestedPaths = ConcurrentHashMap.newKeySet();
        installSlotControlledDispatcher(payload, activeStarted, releaseActive, requestedPaths);

        String[] destinations = registerDestinations(batchId, 6);
        startBatch(batchId, destinations);
        assertTrue(activeStarted.await(10, TimeUnit.SECONDS));

        List<Integer> waitingIndexes = indexesMatchingState(6, requestedPaths, false);
        assertEquals(2, waitingIndexes.size());
        int w0 = waitingIndexes.get(0);
        int w1 = waitingIndexes.get(1);

        // Non-array fileIndexes rejects.
        PluginCall badCall = Mockito.mock(PluginCall.class);
        JSObject badData = new JSObject();
        badData.put("id", batchId);
        badData.put("fileIndexes", "not-an-array");
        when(badCall.getString("id")).thenReturn(batchId);
        when(badCall.getData()).thenReturn(badData);
        when(badCall.getArray("fileIndexes")).thenReturn(null);
        plugin.cancelFiles(badCall);
        verify(badCall).reject("Invalid fileIndexes parameter");

        // Explicit null fileIndexes also rejects instead of targeting every file.
        PluginCall nullCall = Mockito.mock(PluginCall.class);
        JSObject nullData = new JSObject();
        nullData.put("id", batchId);
        nullData.put("fileIndexes", JSONObject.NULL);
        when(nullCall.getString("id")).thenReturn(batchId);
        when(nullCall.getData()).thenReturn(nullData);
        when(nullCall.getArray("fileIndexes")).thenReturn(null);
        plugin.cancelFiles(nullCall);
        verify(nullCall).reject("Invalid fileIndexes parameter");

        // Empty array and all-invalid array leave batch untouched.
        assertTrue(invokeCancelFiles(batchId, new JSONArray(), true).isEmpty());
        assertTrue(invokeCancelFiles(batchId, new JSONArray(Arrays.asList(-1, 6, 99, 4.5, "4", JSONObject.NULL)), true).isEmpty());
        assertTrue(getBatchesMap().containsKey(batchId));

        // Mixed valid/duplicate/invalid drops only deduplicated valid sorted waiting indexes.
        List<Integer> dropped = invokeCancelFiles(batchId, new JSONArray(Arrays.asList(w1, -2, 4.2, "bad", w0, w1, 10, w0)), true);
        assertEquals(Arrays.asList(w0, w1), dropped);

        releaseActive.countDown();
        waitForCompletedEvent(batchId);
        assertTrue(failedEvents.isEmpty());
    }

    @Test(timeout = 20_000)
    public void cancelFilesWhenAllRemainingUncompletedAfterOneFinishedEmitsCompleted() throws Exception {
        String batchId = "remaining-complete";
        byte[] payload = "first".getBytes(StandardCharsets.UTF_8);
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch releaseSlow = trackLatch(new CountDownLatch(1));
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if ("/file-0".equals(request.getPath())) {
                        return new MockResponse()
                            .setBody(new okio.Buffer().write(payload))
                            .addHeader("Content-Length", String.valueOf(payload.length));
                    }
                    slowStarted.countDown();
                    try {
                        releaseSlow.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(payload))
                        .addHeader("Content-Length", String.valueOf(payload.length));
                }
            }
        );

        String[] destinations = registerDestinations(batchId, 2);
        startBatch(batchId, destinations);
        assertTrue(slowStarted.await(10, TimeUnit.SECONDS));

        DownloadBatchState batch = getBatchesMap().get(batchId);
        assertNotNull(batch);
        long deadline = System.currentTimeMillis() + 5_000L;
        while (!batch.isFileCompleted(0) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }
        assertTrue(batch.isFileCompleted(0));

        // Targeting both 0 (completed) and 1 (active) should drop only 1 and complete the batch.
        List<Integer> dropped = invokeCancelFiles(batchId, new JSONArray(Arrays.asList(0, 1)), false);
        assertEquals(Collections.singletonList(1), dropped);
        // downloadCompleted must reach the app before the call resolves, so that reusing the batch id afterwards
        // never receives the previous batch's completion event.
        assertEquals(Collections.singletonList(batchId), completedEventsWhenCancelFilesResolved);

        releaseSlow.countDown();
        assertTrue(completedEvents.contains(batchId));
        assertTrue(failedEvents.isEmpty());
        assertFalse(getBatchesMap().containsKey(batchId));
        assertTrue(destinationFile(destinations[0]).exists());
    }

    @Test(timeout = 20_000)
    public void cancelFilesWhenAllFilesCancelledWithNoneCompletedEmitsNoTerminalEvent() throws Exception {
        String batchId = "all-cancelled";
        byte[] payload = "unused".getBytes(StandardCharsets.UTF_8);
        CountDownLatch slotsOccupied = new CountDownLatch(2);
        CountDownLatch releaseActive = trackLatch(new CountDownLatch(1));
        Set<String> requestedPaths = ConcurrentHashMap.newKeySet();
        installSlotControlledDispatcher(payload, slotsOccupied, releaseActive, requestedPaths);

        String[] destinations = registerDestinations(batchId, 2);
        startBatch(batchId, destinations);
        assertTrue(slotsOccupied.await(10, TimeUnit.SECONDS));

        List<Integer> dropped = invokeCancelFiles(batchId, null, false);
        assertEquals(Arrays.asList(0, 1), dropped);

        releaseActive.countDown();
        Thread.sleep(200);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertFalse(getBatchesMap().containsKey(batchId));
        assertTrue(completedEvents.isEmpty());
        assertTrue(failedEvents.isEmpty());
    }

    @Test(timeout = 20_000)
    public void cancelFilesOnLargeBatchEmitsNoTerminalEventWhenServerSucceeds() throws Exception {
        assertCancellingWholeLargeBatchEmitsNoTerminalEvent("large-all-cancelled-ok", 200);
    }

    @Test(timeout = 20_000)
    public void cancelFilesOnLargeBatchEmitsNoTerminalEventWhenServerReturnsHttpError() throws Exception {
        assertCancellingWholeLargeBatchEmitsNoTerminalEvent("large-all-cancelled-404", 404);
    }

    @Test(timeout = 20_000)
    public void batchProgressEventsAreEmittedUnderTheLockThatGuardsCancelFiles() throws Exception {
        String batchId = "progress-lock";
        byte[] payload = "progress".getBytes(StandardCharsets.UTF_8);
        CountDownLatch slotsOccupied = new CountDownLatch(2);
        CountDownLatch releaseActive = trackLatch(new CountDownLatch(1));
        installSlotControlledDispatcher(payload, slotsOccupied, releaseActive, ConcurrentHashMap.newKeySet());

        startBatch(batchId, registerDestinations(batchId, 2));
        releaseActive.countDown();
        waitForCompletedEvent(batchId);

        // cancelFiles marks files and resolves under this lock, so no progress event can slip out after it resolved.
        assertFalse(progressEventHeldHandoffLock.isEmpty());
        assertFalse("downloadProgress emitted without the handoff lock", progressEventHeldHandoffLock.contains(false));
    }

    @Test(timeout = 20_000)
    public void cancelFilesLeavesQueuedDownloadThatReusedAStoppedChildId() throws Exception {
        assertCancelFilesLeavesReusedChildId("reused-queued", 5, 4, false);
    }

    @Test(timeout = 20_000)
    public void cancelFilesLeavesRunningDownloadThatReusedAStoppedChildId() throws Exception {
        assertCancelFilesLeavesReusedChildId("reused-running", 2, 0, true);
    }

    @Test(timeout = 20_000)
    public void cancelFilesRejectsNonBooleanOnlyWaitingWithoutCancellingAnything() throws Exception {
        String batchId = "invalid-only-waiting";
        byte[] payload = "kept".getBytes(StandardCharsets.UTF_8);
        CountDownLatch slotsOccupied = new CountDownLatch(2);
        CountDownLatch releaseActive = trackLatch(new CountDownLatch(1));
        installSlotControlledDispatcher(payload, slotsOccupied, releaseActive, ConcurrentHashMap.newKeySet());

        String[] destinations = registerDestinations(batchId, 2);
        startBatch(batchId, destinations);
        assertTrue(slotsOccupied.await(10, TimeUnit.SECONDS));

        for (Object invalid : new Object[] { "true", "false", 1, JSONObject.NULL }) {
            JSObject data = new JSObject();
            data.put("id", batchId);
            data.put("onlyWaiting", invalid);
            // A real call, so that the bridge's own type handling is covered.
            PluginCall call = spy(new PluginCall(null, "CapacitorDownloader", "callback", "cancelFiles", data));
            doNothing().when(call).reject(any(String.class));
            doNothing().when(call).resolve(any(JSObject.class));
            plugin.cancelFiles(call);
            verify(call).reject("Invalid onlyWaiting parameter");
            verify(call, never()).resolve(any(JSObject.class));
        }

        releaseActive.countDown();
        waitForCompletedEvent(batchId);
        assertTrue(failedEvents.isEmpty());
        for (String destination : destinations) {
            assertEquals(payload.length, destinationFile(destination).length());
        }
    }

    @Test(timeout = 20_000)
    public void cancelFilesAcceptsAnEmptyBatchIdLikeDownloadDoes() throws Exception {
        PluginCall unknownCall = mockCancelCall("", null, false);
        plugin.cancelFiles(unknownCall);
        verify(unknownCall).reject("Download not found");

        byte[] payload = "empty-id".getBytes(StandardCharsets.UTF_8);
        CountDownLatch slotsOccupied = new CountDownLatch(2);
        CountDownLatch releaseActive = trackLatch(new CountDownLatch(1));
        installSlotControlledDispatcher(payload, slotsOccupied, releaseActive, ConcurrentHashMap.newKeySet());

        String[] destinations = registerDestinations("empty-id-files", 2);
        startBatch("", destinations);
        assertTrue(slotsOccupied.await(10, TimeUnit.SECONDS));

        assertEquals(Collections.singletonList(0), invokeCancelFiles("", new JSONArray(Collections.singletonList(0)), false));

        releaseActive.countDown();
        waitForCompletedEvent("");
        assertFalse(destinationFile(destinations[0]).exists());
        assertEquals(payload.length, destinationFile(destinations[1]).length());
    }

    @Test(timeout = 20_000)
    public void failOkHttpBatchIgnoresAlreadyCancelledFileUnderLock() throws Exception {
        String batchId = "fail-cancelled-race";
        byte[] payload = "survive".getBytes(StandardCharsets.UTF_8);
        CountDownLatch slotsOccupied = new CountDownLatch(2);
        CountDownLatch releaseActive = trackLatch(new CountDownLatch(1));
        Set<String> requestedPaths = ConcurrentHashMap.newKeySet();
        installSlotControlledDispatcher(payload, slotsOccupied, releaseActive, requestedPaths);

        String[] destinations = registerDestinations(batchId, 2);
        startBatch(batchId, destinations);
        assertTrue(slotsOccupied.await(10, TimeUnit.SECONDS));

        DownloadBatchState batch = getBatchesMap().get(batchId);
        assertNotNull(batch);

        List<Integer> dropped = invokeCancelFiles(batchId, new JSONArray(Collections.singletonList(0)), false);
        assertEquals(Collections.singletonList(0), dropped);

        Method failOkHttpBatch = CapacitorDownloaderPlugin.class.getDeclaredMethod(
            "failOkHttpBatch",
            DownloadBatchState.class,
            String.class,
            int.class
        );
        failOkHttpBatch.setAccessible(true);
        failOkHttpBatch.invoke(plugin, batch, "HTTP 404", 0);

        assertTrue(getBatchesMap().containsKey(batchId));
        assertTrue(failedEvents.isEmpty());

        releaseActive.countDown();
        waitForCompletedEvent(batchId);
        assertTrue(failedEvents.isEmpty());
        assertEquals(1, completedEvents.size());
        assertTrue(destinationFile(destinations[1]).exists());
    }

    @Test
    public void cancelFilesRejectsUnknownSingleAndDownloadManagerBatchIds() throws Exception {
        PluginCall missing = mockCancelCall("missing-id", null, false);
        plugin.cancelFiles(missing);
        verify(missing).reject("Download not found");

        getDownloadsMap().put("single-id", 100L);
        PluginCall single = mockCancelCall("single-id", null, false);
        plugin.cancelFiles(single);
        verify(single).reject("Cancelling individual files is only supported for batch downloads");

        DownloadBatchState dmBatch = new DownloadBatchState("dm-batch", 2, 1L, "hidden");
        getBatchesMap().put("dm-batch", dmBatch);
        PluginCall dmCall = mockCancelCall("dm-batch", null, false);
        plugin.cancelFiles(dmCall);
        verify(dmCall).reject("Cancelling individual files is only supported for OkHttp batches on Android");
    }

    /** Stops one batch file by its child id, reuses that id for a standalone download and targets the old index. */
    private void assertCancelFilesLeavesReusedChildId(String batchId, int fileCount, int reusedIndex, boolean replacementRuns)
        throws Exception {
        byte[] payload = "replacement".getBytes(StandardCharsets.UTF_8);
        CountDownLatch batchRunning = new CountDownLatch(Math.min(4, fileCount));
        CountDownLatch replacementRunning = new CountDownLatch(1);
        CountDownLatch releaseAll = trackLatch(new CountDownLatch(1));
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    ("/replacement".equals(request.getPath()) ? replacementRunning : batchRunning).countDown();
                    try {
                        releaseAll.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(payload))
                        .addHeader("Content-Length", String.valueOf(payload.length));
                }
            }
        );

        startBatch(batchId, registerDestinations(batchId, fileCount));
        assertTrue(batchRunning.await(10, TimeUnit.SECONDS));
        String childId = DownloadBatchState.fileTaskId(batchId, getBatchesMap().get(batchId).generation, reusedIndex);

        PluginCall stopCall = Mockito.mock(PluginCall.class);
        when(stopCall.getString("id")).thenReturn(childId);
        plugin.stop(stopCall);
        verify(stopCall).resolve(any(JSObject.class));

        String replacementDestination = "files/" + batchId + "/replacement.bin";
        PluginCall replacementCall = Mockito.mock(PluginCall.class);
        when(replacementCall.getString("id")).thenReturn(childId);
        when(replacementCall.getString("url")).thenReturn(server.url("/replacement").toString());
        when(replacementCall.getString("destination")).thenReturn(replacementDestination);
        when(replacementCall.getString("androidHttpEngine")).thenReturn("okhttp");
        when(replacementCall.getString("notification")).thenReturn("hidden");
        plugin.download(replacementCall);
        verify(replacementCall, timeout(5000)).resolve(any(JSObject.class));
        if (replacementRuns) {
            assertTrue(replacementRunning.await(10, TimeUnit.SECONDS));
        }
        OkHttpDownloadExecutor.ActiveDownload replacement = okHttpDownloadExecutor.getActive(childId);
        assertNotNull(replacement);
        assertEquals(replacementRuns ? OkHttpDownloadExecutor.State.RUNNING : OkHttpDownloadExecutor.State.PENDING, replacement.state);

        JSONArray reused = new JSONArray(Collections.singletonList(reusedIndex));
        assertEquals(Collections.emptyList(), invokeCancelFiles(batchId, reused, true));
        assertEquals(Collections.emptyList(), invokeCancelFiles(batchId, reused, false));
        assertFalse(replacement.cancelled.get());
        assertTrue(getDownloadsMap().containsKey(childId));

        releaseAll.countDown();
        waitForCompletedEvent(childId);
        assertEquals(payload.length, destinationFile(replacementDestination).length());
        assertTrue(failedEvents.isEmpty());
    }

    /**
     * Cancels a whole batch whose first four files hold every transfer slot. If a running file were cancelled while
     * targets are still queued, the freed worker would start those targets. The executor below then holds the cancel call
     * until one of them has settled, so a wrong cancellation order always emits a terminal event instead of racing.
     */
    private void assertCancellingWholeLargeBatchEmitsNoTerminalEvent(String batchId, int queuedStatusCode) throws Exception {
        int fileCount = 200;
        int activeCount = 4;
        byte[] payload = "large-batch".getBytes(StandardCharsets.UTF_8);
        CountDownLatch slotsOccupied = new CountDownLatch(activeCount);
        CountDownLatch releaseActive = trackLatch(new CountDownLatch(1));
        // The single freed worker only sends a second queued request once its first queued file has settled.
        CountDownLatch queuedFileSettled = trackLatch(new CountDownLatch(2));
        Set<String> requestedPaths = ConcurrentHashMap.newKeySet();
        Set<String> activePaths = new HashSet<>();
        for (int index = 0; index < activeCount; index++) {
            activePaths.add("/file-" + index);
        }
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    requestedPaths.add(path);
                    if (activePaths.contains(path)) {
                        slotsOccupied.countDown();
                        try {
                            releaseActive.await(15, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    } else {
                        queuedFileSettled.countDown();
                    }
                    return new MockResponse()
                        .setResponseCode(queuedStatusCode)
                        .setBody(new okio.Buffer().write(payload))
                        .addHeader("Content-Length", String.valueOf(payload.length));
                }
            }
        );

        List<String> childIds = new ArrayList<>();
        AtomicBoolean cancelledRunningBeforeQueued = new AtomicBoolean(false);
        okHttpDownloadExecutor.shutdown();
        okHttpDownloadExecutor = new OkHttpDownloadExecutor(context) {
            @Override
            public boolean cancelUnlessCommitted(String id, File destinationFile) {
                boolean cancelled = super.cancelUnlessCommitted(id, destinationFile);
                if (!cancelledRunningBeforeQueued.get() && hasWaitingTransfer(this, childIds)) {
                    cancelledRunningBeforeQueued.set(true);
                    try {
                        queuedFileSettled.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                return cancelled;
            }
        };
        setField(plugin, "okHttpDownloadExecutor", okHttpDownloadExecutor);

        String[] destinations = registerDestinations(batchId, fileCount);
        startBatch(batchId, destinations);
        assertTrue(slotsOccupied.await(10, TimeUnit.SECONDS));

        DownloadBatchState batch = getBatchesMap().get(batchId);
        assertNotNull(batch);
        List<Integer> allIndexes = new ArrayList<>();
        for (int index = 0; index < fileCount; index++) {
            allIndexes.add(index);
            childIds.add(DownloadBatchState.fileTaskId(batchId, batch.generation, index));
        }
        assertTrue(hasWaitingTransfer(okHttpDownloadExecutor, childIds));

        List<Integer> dropped = invokeCancelFiles(batchId, null, false);

        // Drain every worker, then deliver all callbacks they posted, before looking at the events.
        releaseActive.countDown();
        okHttpTransferExecutor.shutdown();
        assertTrue(okHttpTransferExecutor.awaitTermination(10, TimeUnit.SECONDS));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("downloadFailed events", Collections.emptyList(), failedEvents);
        assertEquals("downloadCompleted events", Collections.emptyList(), completedEvents);
        assertEquals(allIndexes, dropped);
        assertFalse("running files must be cancelled after queued ones", cancelledRunningBeforeQueued.get());
        assertEquals("queued files must never reach the server", activePaths, requestedPaths);
        assertFalse(getBatchesMap().containsKey(batchId));
        for (String destination : destinations) {
            assertFalse(destinationFile(destination).exists());
        }
    }

    private static boolean hasWaitingTransfer(OkHttpDownloadExecutor transferExecutor, List<String> childIds) {
        for (String childId : childIds) {
            OkHttpDownloadExecutor.ActiveDownload active = transferExecutor.getActive(childId);
            if (active != null && active.state == OkHttpDownloadExecutor.State.PENDING) {
                return true;
            }
        }
        return false;
    }

    private void installSlotControlledDispatcher(
        byte[] payload,
        CountDownLatch slotsOccupied,
        CountDownLatch releaseActive,
        Set<String> requestedPaths
    ) {
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path != null) {
                        requestedPaths.add(path);
                    }
                    slotsOccupied.countDown();
                    try {
                        releaseActive.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(payload))
                        .addHeader("Content-Length", String.valueOf(payload.length));
                }
            }
        );
    }

    private String[] registerDestinations(String batchId, int count) {
        File dir = new File(context.getFilesDir(), batchId);
        createdDirs.add(dir);
        String[] destinations = new String[count];
        for (int index = 0; index < count; index++) {
            destinations[index] = "files/" + batchId + "/file-" + index + ".bin";
        }
        return destinations;
    }

    private File destinationFile(String destination) {
        return new File(context.getFilesDir(), destination.substring("files/".length()));
    }

    private void startBatch(String batchId, String[] destinations) throws Exception {
        JSArray filesArray = Mockito.mock(JSArray.class);
        when(filesArray.length()).thenReturn(destinations.length);
        when(filesArray.getJSONObject(Mockito.anyInt())).thenAnswer((invocation) -> {
            int index = invocation.getArgument(0);
            JSONObject file = new JSONObject();
            file.put("url", server.url("/file-" + index).toString());
            file.put("destination", destinations[index]);
            return file;
        });
        PluginCall call = Mockito.mock(PluginCall.class);
        when(call.getString("id")).thenReturn(batchId);
        when(call.getArray("files")).thenReturn(filesArray);
        when(call.getString("url")).thenReturn(null);
        when(call.getString("androidHttpEngine")).thenReturn("okhttp");
        when(call.getString("notification")).thenReturn("hidden");
        plugin.download(call);
        verify(call, timeout(5000)).resolve(any(JSObject.class));
    }

    private boolean holdsHandoffLock() {
        try {
            return Thread.holdsLock(getField(plugin, "okHttpBatchHandoffLock").get(plugin));
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
    }

    private CountDownLatch trackLatch(CountDownLatch latch) {
        latchesToRelease.add(latch);
        return latch;
    }

    private static List<Integer> indexesMatchingState(int fileCount, Set<String> requestedPaths, boolean wantRequested) {
        List<Integer> result = new ArrayList<>();
        for (int index = 0; index < fileCount; index++) {
            boolean requested = requestedPaths.contains("/file-" + index);
            if (requested == wantRequested) {
                result.add(index);
            }
        }
        return result;
    }

    private void waitForCompletedEvent(String batchId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (!completedEvents.contains(batchId) && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }
        assertTrue("Expected downloadCompleted for " + batchId, completedEvents.contains(batchId));
    }

    private List<Integer> invokeCancelFiles(String id, JSONArray fileIndexes, boolean onlyWaiting) throws Exception {
        PluginCall call = mockCancelCall(id, fileIndexes, onlyWaiting);
        AtomicReference<JSObject> resolved = new AtomicReference<>();
        doAnswer((invocation) -> {
            completedEventsWhenCancelFilesResolved = new ArrayList<>(completedEvents);
            resolved.set(invocation.getArgument(0));
            return null;
        })
            .when(call)
            .resolve(any(JSObject.class));

        plugin.cancelFiles(call);
        ArgumentCaptor<JSObject> captor = ArgumentCaptor.forClass(JSObject.class);
        verify(call, timeout(5000)).resolve(captor.capture());

        JSObject payload = resolved.get() != null ? resolved.get() : captor.getValue();
        JSONArray array = payload.getJSONArray("cancelledIndexes");
        List<Integer> result = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            result.add(array.getInt(i));
        }
        return result;
    }

    private static PluginCall mockCancelCall(String id, JSONArray fileIndexes, boolean onlyWaiting) throws Exception {
        PluginCall call = Mockito.mock(PluginCall.class);
        JSObject data = new JSObject();
        data.put("id", id);
        if (fileIndexes != null) {
            data.put("fileIndexes", fileIndexes);
        }
        data.put("onlyWaiting", onlyWaiting);
        when(call.getString("id")).thenReturn(id);
        when(call.getData()).thenReturn(data);
        when(call.getArray("fileIndexes")).thenReturn(fileIndexes != null ? JSArray.from(toObjectArray(fileIndexes)) : null);
        when(call.getBoolean("onlyWaiting")).thenReturn(onlyWaiting);
        return call;
    }

    private static Object[] toObjectArray(JSONArray array) throws Exception {
        Object[] values = new Object[array.length()];
        for (int i = 0; i < array.length(); i++) {
            values[i] = array.get(i);
        }
        return values;
    }

    @SuppressWarnings("unchecked")
    private Map<String, DownloadBatchState> getBatchesMap() throws Exception {
        return (Map<String, DownloadBatchState>) getField(plugin, "batches").get(plugin);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Long> getDownloadsMap() throws Exception {
        return (Map<String, Long>) getField(plugin, "downloads").get(plugin);
    }

    private static Field getField(Object target, String fieldName) throws Exception {
        Class<?> current = target.getClass();
        while (current != null) {
            try {
                Field field = current.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName);
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        getField(target, fieldName).set(target, value);
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }
}
