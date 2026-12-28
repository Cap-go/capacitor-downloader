package ee.forgr.capacitor.plugin.downloader;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.app.DownloadManager;
import android.content.Context;
import android.database.MatrixCursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Looper;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.io.File;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class CapacitorDownloaderPluginBatchEntryTest {

    private static final class RecordedEvent {

        final String name;
        final JSObject data;

        RecordedEvent(String name, JSObject data) {
            this.name = name;
            this.data = data;
        }
    }

    private static class RecordingDownloaderPlugin extends CapacitorDownloaderPlugin {

        final List<RecordedEvent> events = Collections.synchronizedList(new ArrayList<>());

        @Override
        protected void notifyListeners(String eventName, JSObject data) {
            events.add(new RecordedEvent(eventName, data));
        }

        List<RecordedEvent> eventsNamed(String eventName) {
            List<RecordedEvent> matches = new ArrayList<>();
            synchronized (events) {
                for (RecordedEvent event : events) {
                    if (eventName.equals(event.name)) {
                        matches.add(event);
                    }
                }
            }
            return matches;
        }
    }

    private RecordingDownloaderPlugin plugin;
    private DownloadManager downloadManager;
    private ExecutorService downloadManagerExecutor;
    private ExecutorService okHttpTransferExecutor;
    private Context context;

    @Before
    public void setUp() throws Exception {
        OkHttpDownloadForegroundService.resetLifecycleStateForTests();
        context = RuntimeEnvironment.getApplication();
        plugin = spy(new RecordingDownloaderPlugin());
        downloadManager = Mockito.mock(DownloadManager.class);
        downloadManagerExecutor = Executors.newSingleThreadExecutor((runnable) -> new Thread(runnable, "download-manager-worker"));
        okHttpTransferExecutor = Executors.newFixedThreadPool(4);
        doReturn(context).when(plugin).getContext();

        setField(plugin, "downloadManager", downloadManager);
        setField(plugin, "downloadManagerExecutor", downloadManagerExecutor);
        setField(plugin, "okHttpTransferExecutor", okHttpTransferExecutor);
        setField(plugin, "okHttpDownloadExecutor", new OkHttpDownloadExecutor(context));
        setField(plugin, "okHttpProgressNotifier", new OkHttpDownloadProgressNotifier(context));
        setField(plugin, "completedNotificationStore", new DownloadCompletedNotificationStore(context));
        setField(plugin, "failedNotificationStore", new DownloadFailedNotificationStore(context));
        setField(plugin, "handler", new android.os.Handler(Looper.getMainLooper()));
    }

    @After
    public void tearDown() throws Exception {
        if (okHttpTransferExecutor != null) {
            okHttpTransferExecutor.shutdownNow();
            okHttpTransferExecutor.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (downloadManagerExecutor != null) {
            downloadManagerExecutor.shutdown();
            downloadManagerExecutor.awaitTermination(5, TimeUnit.SECONDS);
        }
        OkHttpDownloadForegroundService.resetLifecycleStateForTests();
    }

    @Test
    public void downloadBatchRejectsMixedHttpEngines() throws Exception {
        PluginCall call = buildBatchCallWithDestinations("mixed-engine-batch", new String[] { "files/a.bin", "offline/b.bin" }, "auto");
        plugin.download(call);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        verify(call, timeout(5000)).reject(Mockito.eq("All files of a batch must resolve to the same Android HTTP engine"));
        verify(downloadManager, never()).enqueue(any(DownloadManager.Request.class));
    }

    @Test
    public void downloadOkHttpBatchDoesNotEnqueueDownloadManager() throws Exception {
        PluginCall call = buildBatchCallWithDestinations("okhttp-batch", new String[] { "files/a.bin", "files/b.bin" }, "okhttp");
        plugin.download(call);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        verify(call, timeout(5000)).resolve(any());
        verify(downloadManager, never()).enqueue(any(DownloadManager.Request.class));
    }

    @Test
    public void downloadBatchEnqueuesThirtyThreeFilesFromPluginEntry() throws Exception {
        AtomicLong nextSystemId = new AtomicLong(2000L);
        when(downloadManager.enqueue(any(DownloadManager.Request.class))).thenAnswer((invocation) -> nextSystemId.getAndIncrement());

        PluginCall call = buildBatchCall("thirty-three-batch", 33);
        plugin.download(call);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        verify(call, timeout(5000)).resolve(any());
        verify(downloadManager, times(33)).enqueue(any(DownloadManager.Request.class));
    }

    @Test
    public void downloadBatchStartsSingleProgressPollerForHundredFiles() throws Exception {
        AtomicLong nextSystemId = new AtomicLong(3000L);
        when(downloadManager.enqueue(any(DownloadManager.Request.class))).thenAnswer((invocation) -> nextSystemId.getAndIncrement());

        when(downloadManager.query(any())).thenAnswer((invocation) -> {
            MatrixCursor cursor = new MatrixCursor(new String[] {
                DownloadManager.COLUMN_ID,
                DownloadManager.COLUMN_STATUS,
                DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR,
                DownloadManager.COLUMN_TOTAL_SIZE_BYTES
            });
            for (long id = 3000L; id < 3100L; id++) {
                cursor.addRow(new Object[] { id, DownloadManager.STATUS_RUNNING, 10L, 100L });
            }
            return cursor;
        });

        PluginCall call = buildBatchCall("hundred-batch", 100);
        plugin.download(call);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        verify(call, timeout(5000)).resolve(any());
        verify(downloadManager, times(100)).enqueue(any(DownloadManager.Request.class));

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1100, TimeUnit.MILLISECONDS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        verify(downloadManager, timeout(5000).atLeastOnce()).query(any());
        // One poll can tick twice inside the advanced second; a poller per file would query a hundred times.
        verify(downloadManager, atMost(2)).query(any());
    }

    @Test
    public void downloadBatchFailsWhenItsDownloadManagerRowDisappears() throws Exception {
        AtomicLong nextSystemId = new AtomicLong(4000L);
        when(downloadManager.enqueue(any(DownloadManager.Request.class))).thenAnswer((invocation) -> nextSystemId.getAndIncrement());
        AtomicInteger queries = new AtomicInteger();
        // Only the first, unfiltered poll query returns rows; the single-id query that confirms 4002 finds nothing.
        when(downloadManager.query(any())).thenAnswer((invocation) ->
            queries.getAndIncrement() == 0 ? runningRows(4000L, 4001L) : runningRows()
        );

        PluginCall call = buildBatchCall("missing-row-batch", 3);
        plugin.download(call);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        verify(call, timeout(5000)).resolve(any());

        @SuppressWarnings("unchecked")
        Map<String, DownloadBatchState> batches = (Map<String, DownloadBatchState>) getField(plugin, "batches").get(plugin);
        DownloadBatchState batch = batches.get("missing-row-batch");
        assertNotNull(batch);

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1100, TimeUnit.MILLISECONDS);
        verify(downloadManager, timeout(5000).atLeastOnce()).query(any());
        for (int attempt = 0; attempt < 50 && !batch.failed.get(); attempt++) {
            Thread.sleep(100);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }

        assertTrue(batch.failed.get());
    }

    @Test
    public void downloadBatchKeepsRunningWhenTheConfirmationQueryFindsTheSkippedRow() throws Exception {
        AtomicLong nextSystemId = new AtomicLong(5000L);
        when(downloadManager.enqueue(any(DownloadManager.Request.class))).thenAnswer((invocation) -> nextSystemId.getAndIncrement());
        AtomicInteger queries = new AtomicInteger();
        // The unfiltered poll query skips 5002, as a cursor read in windows can; the single-id query finds it running.
        when(downloadManager.query(any())).thenAnswer((invocation) ->
            queries.getAndIncrement() == 0 ? runningRows(5000L, 5001L) : runningRows(5002L)
        );

        PluginCall call = buildBatchCall("skipped-row-batch", 3);
        plugin.download(call);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        verify(call, timeout(5000)).resolve(any());

        @SuppressWarnings("unchecked")
        Map<String, DownloadBatchState> batches = (Map<String, DownloadBatchState>) getField(plugin, "batches").get(plugin);
        DownloadBatchState batch = batches.get("skipped-row-batch");
        assertNotNull(batch);

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1100, TimeUnit.MILLISECONDS);
        verify(downloadManager, timeout(5000).atLeast(2)).query(any());
        for (int attempt = 0; attempt < 5; attempt++) {
            Thread.sleep(100);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }

        assertFalse(batch.failed.get());
        assertSame(batch, batches.get("skipped-row-batch"));
    }

    @Test
    public void downloadBatchEnqueuesFortyFilesFromPluginEntry() throws Exception {
        AtomicLong nextSystemId = new AtomicLong(1000L);
        when(downloadManager.enqueue(any(DownloadManager.Request.class))).thenAnswer((invocation) -> nextSystemId.getAndIncrement());

        PluginCall call = buildBatchCall("large-batch", 40);
        plugin.download(call);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        verify(call, timeout(5000)).resolve(any());
        verify(downloadManager, times(40)).enqueue(any(DownloadManager.Request.class));

        @SuppressWarnings("unchecked")
        Map<String, DownloadBatchState> batches = (Map<String, DownloadBatchState>) getField(plugin, "batches").get(plugin);
        DownloadBatchState batch = batches.get("large-batch");
        assertNotNull(batch);
        assertEquals(40, batch.fileCount);
        assertEquals(40, batch.ownedChildIds.size());
    }

    @Test(timeout = 15_000)
    public void okHttpBatchContinueOnHttpErrorReportsFailedFileAndCompletesRemaining() throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if ("/f1".equals(request.getPath())) {
                        return new MockResponse().setResponseCode(404);
                    }
                    byte[] body = ("ok-" + request.getPath()).getBytes(StandardCharsets.UTF_8);
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(body))
                        .addHeader("Content-Length", String.valueOf(body.length));
                }
            }
        );
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        try {
            String[] urls = { server.url("/f0").toString(), server.url("/f1").toString(), server.url("/f2").toString() };
            String[] destinations = { "files/continue-0.bin", "files/continue-1.bin", "files/continue-2.bin" };
            File file0 = new File(context.getFilesDir(), "continue-0.bin");
            File file1 = new File(context.getFilesDir(), "continue-1.bin");
            File file2 = new File(context.getFilesDir(), "continue-2.bin");
            file0.delete();
            file1.delete();
            file2.delete();

            PluginCall call = buildBatchCallWithUrlsAndDestinations("continue-http-batch", urls, destinations, "okhttp", "progress");
            when(call.getBoolean("continueOnHttpError")).thenReturn(true);

            plugin.download(call);
            verify(call, timeout(5000)).resolve(any());
            waitForEvents(() -> !plugin.eventsNamed("downloadCompleted").isEmpty());

            List<RecordedEvent> fileFailedEvents = plugin.eventsNamed("downloadFileFailed");
            assertEquals(1, fileFailedEvents.size());
            assertEquals("continue-http-batch", fileFailedEvents.get(0).data.getString("id"));
            assertEquals(1, fileFailedEvents.get(0).data.getInt("fileIndex"));
            assertEquals(404, fileFailedEvents.get(0).data.getInt("statusCode"));
            assertEquals("HTTP 404", fileFailedEvents.get(0).data.getString("error"));

            assertTrue(plugin.eventsNamed("downloadFailed").isEmpty());
            List<RecordedEvent> completedEvents = plugin.eventsNamed("downloadCompleted");
            assertEquals(1, completedEvents.size());
            assertEquals("continue-http-batch", completedEvents.get(0).data.getString("id"));
            assertEquals(1, completedEvents.get(0).data.getInt("failedCount"));

            assertTrue(file0.exists());
            assertFalse(file1.exists());
            assertTrue(file2.exists());
            assertEquals(0, OkHttpDownloadForegroundService.peekLastKnownActiveDownloadsForTests());

            file0.delete();
            file2.delete();
        } finally {
            server.shutdown();
        }
    }

    @Test(timeout = 15_000)
    public void okHttpBatchDefaultContinueOnHttpErrorFalseFailsBatchOn404() throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if ("/f1".equals(request.getPath())) {
                        return new MockResponse().setResponseCode(404);
                    }
                    byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(body))
                        .addHeader("Content-Length", String.valueOf(body.length));
                }
            }
        );
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        try {
            PluginCall call = buildBatchCallWithUrlsAndDestinations(
                "default-fail-batch",
                new String[] { server.url("/f0").toString(), server.url("/f1").toString() },
                new String[] { "files/fail-0.bin", "files/fail-1.bin" },
                "okhttp",
                "progress"
            );

            plugin.download(call);
            verify(call, timeout(5000)).resolve(any());
            waitForEvents(() -> !plugin.eventsNamed("downloadFailed").isEmpty());

            assertTrue(plugin.eventsNamed("downloadFileFailed").isEmpty());
            assertTrue(plugin.eventsNamed("downloadCompleted").isEmpty());
            List<RecordedEvent> failedEvents = plugin.eventsNamed("downloadFailed");
            assertEquals(1, failedEvents.size());
            assertEquals("default-fail-batch", failedEvents.get(0).data.getString("id"));
            assertEquals("HTTP 404", failedEvents.get(0).data.getString("error"));
            assertEquals(1, failedEvents.get(0).data.getInt("fileIndex"));
            new File(context.getFilesDir(), "fail-0.bin").delete();
            new File(context.getFilesDir(), "fail-1.bin").delete();
        } finally {
            server.shutdown();
        }
    }

    @Test(timeout = 15_000)
    public void okHttpBatchContinueOnHttpErrorLastFile404StillCompletesBatch() throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if ("/last".equals(request.getPath())) {
                        return new MockResponse().setResponseCode(404).setBodyDelay(150, TimeUnit.MILLISECONDS);
                    }
                    byte[] body = "first".getBytes(StandardCharsets.UTF_8);
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(body))
                        .addHeader("Content-Length", String.valueOf(body.length));
                }
            }
        );
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        try {
            File first = new File(context.getFilesDir(), "last-0.bin");
            File second = new File(context.getFilesDir(), "last-1.bin");
            first.delete();
            second.delete();

            PluginCall call = buildBatchCallWithUrlsAndDestinations(
                "last-404-batch",
                new String[] { server.url("/first").toString(), server.url("/last").toString() },
                new String[] { "files/last-0.bin", "files/last-1.bin" },
                "okhttp",
                "progress"
            );
            when(call.getBoolean("continueOnHttpError")).thenReturn(true);

            plugin.download(call);
            verify(call, timeout(5000)).resolve(any());
            waitForEvents(() -> !plugin.eventsNamed("downloadCompleted").isEmpty());

            List<RecordedEvent> fileFailedEvents = plugin.eventsNamed("downloadFileFailed");
            assertEquals(1, fileFailedEvents.size());
            assertEquals(1, fileFailedEvents.get(0).data.getInt("fileIndex"));
            assertEquals(404, fileFailedEvents.get(0).data.getInt("statusCode"));
            assertTrue(plugin.eventsNamed("downloadFailed").isEmpty());
            List<RecordedEvent> completedEvents = plugin.eventsNamed("downloadCompleted");
            assertEquals(1, completedEvents.size());
            assertEquals(1, completedEvents.get(0).data.getInt("failedCount"));
            assertTrue(first.exists());
            assertFalse(second.exists());
            first.delete();
        } finally {
            server.shutdown();
        }
    }

    @Test(timeout = 15_000)
    public void okHttpBatchWifiDropWithRetriesRecoversInBackgroundAndCompletes() throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    byte[] body = ("wifi-" + request.getPath()).getBytes(StandardCharsets.UTF_8);
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(body))
                        .addHeader("Content-Length", String.valueOf(body.length));
                }
            }
        );
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        OkHttpDownloadExecutor wifiExecutor = null;
        try {
            Context mockedContext = Mockito.mock(Context.class);
            ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
            Network cellular = Mockito.mock(Network.class);
            Network wifi = Mockito.mock(Network.class);
            NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
            NetworkCapabilities wifiCaps = Mockito.mock(NetworkCapabilities.class);
            AtomicReference<Network> activeNetwork = new AtomicReference<>(cellular);

            when(mockedContext.getApplicationContext()).thenReturn(mockedContext);
            when(mockedContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
            when(connectivityManager.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
            when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
            when(connectivityManager.getNetworkCapabilities(wifi)).thenReturn(wifiCaps);
            when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
            when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
            when(wifiCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
            when(wifiCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
            Mockito.doAnswer((invocation) -> null)
                .when(wifi)
                .bindSocket(ArgumentMatchers.any(Socket.class));

            wifiExecutor = new OkHttpDownloadExecutor(mockedContext);
            setField(plugin, "okHttpDownloadExecutor", wifiExecutor);

            File file0 = new File(context.getFilesDir(), "wifi-batch-0.bin");
            File file1 = new File(context.getFilesDir(), "wifi-batch-1.bin");
            file0.delete();
            file1.delete();

            PluginCall call = buildBatchCallWithUrlsAndDestinations(
                "wifi-recover-batch",
                new String[] { server.url("/w0").toString(), server.url("/w1").toString() },
                new String[] { "files/wifi-batch-0.bin", "files/wifi-batch-1.bin" },
                "okhttp",
                "progress"
            );
            when(call.getString("network")).thenReturn("wifi-only");
            when(call.getInt("retries")).thenReturn(2);
            when(call.getLong("networkWaitTimeoutMs")).thenReturn(3_000L);

            plugin.download(call);
            verify(call, timeout(5000)).resolve(any());
            assertEquals(1, OkHttpDownloadForegroundService.peekLastKnownActiveDownloadsForTests());

            Thread restorer = new Thread(() -> {
                try {
                    Thread.sleep(150L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                activeNetwork.set(wifi);
            });
            restorer.start();

            waitForEvents(() -> !plugin.eventsNamed("downloadCompleted").isEmpty());
            restorer.join(2_000L);

            assertTrue(plugin.eventsNamed("downloadFailed").isEmpty());
            assertEquals(1, plugin.eventsNamed("downloadCompleted").size());
            assertTrue(file0.exists());
            assertTrue(file1.exists());
            assertEquals(0, OkHttpDownloadForegroundService.peekLastKnownActiveDownloadsForTests());

            file0.delete();
            file1.delete();
        } finally {
            if (wifiExecutor != null) {
                wifiExecutor.shutdown();
            }
            server.shutdown();
        }
    }

    @Test
    public void okHttpBatchRejectsNegativeNetworkWaitTimeoutMs() throws Exception {
        PluginCall call = buildBatchCallWithDestinations("neg-timeout-batch", new String[] { "files/a.bin" }, "okhttp");
        when(call.getLong("networkWaitTimeoutMs")).thenReturn(-5L);

        plugin.download(call);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        verify(call, timeout(5000)).reject(Mockito.eq("networkWaitTimeoutMs must be >= 0"), any(IllegalArgumentException.class));
    }

    private void waitForEvents(java.util.function.BooleanSupplier condition) throws InterruptedException {
        for (int attempt = 0; attempt < 100; attempt++) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50L);
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue("timed out waiting for expected batch events", condition.getAsBoolean());
    }

    private static MatrixCursor runningRows(long... systemDownloadIds) {
        MatrixCursor cursor = new MatrixCursor(new String[] {
            DownloadManager.COLUMN_ID,
            DownloadManager.COLUMN_STATUS,
            DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR,
            DownloadManager.COLUMN_TOTAL_SIZE_BYTES
        });
        for (long systemDownloadId : systemDownloadIds) {
            cursor.addRow(new Object[] { systemDownloadId, DownloadManager.STATUS_RUNNING, 10L, 100L });
        }
        return cursor;
    }

    private static PluginCall buildBatchCallWithUrlsAndDestinations(
        String batchId,
        String[] urls,
        String[] destinations,
        String androidHttpEngine,
        String notification
    ) throws Exception {
        JSArray filesArray = Mockito.mock(JSArray.class);
        when(filesArray.length()).thenReturn(destinations.length);
        when(filesArray.getJSONObject(Mockito.anyInt())).thenAnswer((invocation) -> {
            int index = invocation.getArgument(0);
            JSONObject file = new JSONObject();
            file.put("url", urls[index]);
            file.put("destination", destinations[index]);
            return file;
        });
        PluginCall call = Mockito.mock(PluginCall.class);
        when(call.getString("id")).thenReturn(batchId);
        when(call.getArray("files")).thenReturn(filesArray);
        when(call.getString("url")).thenReturn(null);
        when(call.getString("androidHttpEngine")).thenReturn(androidHttpEngine);
        when(call.getString("notification")).thenReturn(notification);
        return call;
    }

    private static PluginCall buildBatchCallWithDestinations(String batchId, String[] destinations, String androidHttpEngine)
        throws Exception {
        JSArray filesArray = Mockito.mock(JSArray.class);
        when(filesArray.length()).thenReturn(destinations.length);
        when(filesArray.getJSONObject(Mockito.anyInt())).thenAnswer((invocation) -> {
            int index = invocation.getArgument(0);
            JSONObject file = new JSONObject();
            file.put("url", "https://example.com/" + index + ".bin");
            file.put("destination", destinations[index]);
            return file;
        });
        PluginCall call = Mockito.mock(PluginCall.class);
        when(call.getString("id")).thenReturn(batchId);
        when(call.getArray("files")).thenReturn(filesArray);
        when(call.getString("url")).thenReturn(null);
        when(call.getString("androidHttpEngine")).thenReturn(androidHttpEngine);
        when(call.getString("notification")).thenReturn("hidden");
        return call;
    }

    private static PluginCall buildBatchCall(String batchId, int fileCount) throws Exception {
        JSArray filesArray = Mockito.mock(JSArray.class);
        when(filesArray.length()).thenReturn(fileCount);
        when(filesArray.getJSONObject(Mockito.anyInt())).thenAnswer((invocation) -> {
            int index = invocation.getArgument(0);
            JSONObject file = new JSONObject();
            file.put("url", "https://example.com/" + index + ".bin");
            file.put("destination", "large-" + index + ".bin");
            return file;
        });
        PluginCall call = Mockito.mock(PluginCall.class);
        when(call.getString("id")).thenReturn(batchId);
        when(call.getArray("files")).thenReturn(filesArray);
        when(call.getString("url")).thenReturn(null);
        when(call.getString("androidHttpEngine")).thenReturn("downloadManager");
        return call;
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
}
