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

import android.Manifest;
import android.app.DownloadManager;
import android.content.Context;
import android.content.pm.PackageManager;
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
import okhttp3.mockwebserver.SocketPolicy;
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

            DownloadCompletedNotificationStore completedStore = Mockito.spy(new DownloadCompletedNotificationStore(context));
            DownloadFailedNotificationStore failedStore = Mockito.spy(new DownloadFailedNotificationStore(context));
            setField(plugin, "completedNotificationStore", completedStore);
            setField(plugin, "failedNotificationStore", failedStore);

            PluginCall call = buildBatchCallWithUrlsAndDestinations("continue-http-batch", urls, destinations, "okhttp", "progress");
            when(call.getBoolean("continueOnHttpError")).thenReturn(true);
            when(call.getString("downloadCompletedNotificationText")).thenReturn("All done");
            when(call.getString("downloadFailedNotificationText")).thenReturn("Partial failure");

            plugin.download(call);
            verify(call, timeout(5000)).resolve(any());
            waitForEvents(() -> !plugin.eventsNamed("downloadCompleted").isEmpty());

            List<RecordedEvent> fileFailedEvents = plugin.eventsNamed("downloadFileFailed");
            assertEquals(1, fileFailedEvents.size());
            assertEquals("continue-http-batch", fileFailedEvents.get(0).data.getString("id"));
            assertEquals(1, fileFailedEvents.get(0).data.getInt("fileIndex"));
            assertEquals(404, fileFailedEvents.get(0).data.getInt("statusCode"));
            assertEquals("HTTP 404", fileFailedEvents.get(0).data.getString("error"));
            assertTrue(fileFailedEvents.get(0).data.has("progress"));

            assertTrue(plugin.eventsNamed("downloadFailed").isEmpty());
            List<RecordedEvent> completedEvents = plugin.eventsNamed("downloadCompleted");
            assertEquals(1, completedEvents.size());
            assertEquals("continue-http-batch", completedEvents.get(0).data.getString("id"));
            assertEquals(1, completedEvents.get(0).data.getInt("failedCount"));
            assertTrue(hasProgressAtOne(plugin.eventsNamed("downloadProgress")));

            verify(completedStore, never()).takeText(Mockito.eq("continue-http-batch"), Mockito.anyLong());
            verify(completedStore).remove(Mockito.eq("continue-http-batch"), Mockito.anyLong());
            verify(failedStore).takeText(Mockito.eq("continue-http-batch"), Mockito.anyLong());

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
        java.util.concurrent.CountDownLatch firstCompleted = new java.util.concurrent.CountDownLatch(1);
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if ("/last".equals(request.getPath())) {
                        try {
                            firstCompleted.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return new MockResponse().setResponseCode(404);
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
            waitForEvents(() -> {
                if (first.exists()) {
                    for (RecordedEvent event : plugin.eventsNamed("downloadProgress")) {
                        if (event.data.optInt("fileIndex", -1) == 0 && event.data.optDouble("fileProgress", 0.0) >= 0.9999) {
                            firstCompleted.countDown();
                            break;
                        }
                    }
                }
                return !plugin.eventsNamed("downloadCompleted").isEmpty();
            });

            List<RecordedEvent> fileFailedEvents = plugin.eventsNamed("downloadFileFailed");
            assertEquals(1, fileFailedEvents.size());
            assertEquals(1, fileFailedEvents.get(0).data.getInt("fileIndex"));
            assertEquals(404, fileFailedEvents.get(0).data.getInt("statusCode"));
            assertEquals(1.0, fileFailedEvents.get(0).data.getDouble("progress"), 0.0001);
            assertTrue(hasProgressAtOne(plugin.eventsNamed("downloadProgress")));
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

            waitForEvents(15_000L, () -> !plugin.eventsNamed("downloadCompleted").isEmpty());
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

    @Test(timeout = 15_000)
    public void okHttpWifiWaitingBatchDoesNotBlockCellularDownload() throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    byte[] body = "cellular-ok".getBytes(StandardCharsets.UTF_8);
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
            NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
            when(mockedContext.getApplicationContext()).thenReturn(mockedContext);
            when(mockedContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
            when(connectivityManager.getActiveNetwork()).thenReturn(cellular);
            when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
            when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
            when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

            wifiExecutor = new OkHttpDownloadExecutor(mockedContext);
            setField(plugin, "okHttpDownloadExecutor", wifiExecutor);

            String[] urls = {
                server.url("/w0").toString(),
                server.url("/w1").toString(),
                server.url("/w2").toString(),
                server.url("/w3").toString(),
                server.url("/w4").toString()
            };
            String[] destinations = { "files/wait-0.bin", "files/wait-1.bin", "files/wait-2.bin", "files/wait-3.bin", "files/wait-4.bin" };
            PluginCall wifiCall = buildBatchCallWithUrlsAndDestinations("parked-wifi-batch", urls, destinations, "okhttp", "progress");
            when(wifiCall.getString("network")).thenReturn("wifi-only");
            when(wifiCall.getInt("retries")).thenReturn(2);
            when(wifiCall.getLong("networkWaitTimeoutMs")).thenReturn(5_000L);

            plugin.download(wifiCall);
            verify(wifiCall, timeout(5000)).resolve(any());

            final OkHttpDownloadExecutor executorRef = wifiExecutor;
            waitForEvents(() -> executorRef.parkedTransferCount() == 4);
            assertEquals(4, wifiExecutor.availableTransferSlots());
            assertTrue(wifiExecutor.hasActiveSharedNetworkPollForTests());

            File cellularFile = new File(context.getFilesDir(), "cellular-unblocked.bin");
            cellularFile.delete();
            PluginCall cellularCall = Mockito.mock(PluginCall.class);
            when(cellularCall.getString("id")).thenReturn("cellular-unblocked");
            when(cellularCall.getString("url")).thenReturn(server.url("/cell").toString());
            when(cellularCall.getString("destination")).thenReturn("files/cellular-unblocked.bin");
            when(cellularCall.getString("androidHttpEngine")).thenReturn("okhttp");
            when(cellularCall.getString("network")).thenReturn("cellular");
            when(cellularCall.getString("notification")).thenReturn("hidden");

            long cellStartNanos = System.nanoTime();
            plugin.download(cellularCall);
            verify(cellularCall, timeout(2000)).resolve(any());
            waitForEvents(() ->
                plugin
                    .eventsNamed("downloadCompleted")
                    .stream()
                    .anyMatch((e) -> "cellular-unblocked".equals(e.data.getString("id")))
            );
            long cellElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cellStartNanos);
            assertTrue(
                "expected cellular download to complete promptly while wifi batch waits, took " + cellElapsedMs + "ms",
                cellElapsedMs < 2_000L
            );
            assertTrue(cellularFile.exists());
            assertEquals(4, wifiExecutor.parkedTransferCount());

            PluginCall stopCall = Mockito.mock(PluginCall.class);
            when(stopCall.getString("id")).thenReturn("parked-wifi-batch");
            plugin.stop(stopCall);
            verify(stopCall, timeout(2000)).resolve(any());
            assertEquals(0, wifiExecutor.parkedTransferCount());
            assertFalse(wifiExecutor.hasActiveSharedNetworkPollForTests());
            cellularFile.delete();
        } finally {
            if (wifiExecutor != null) {
                wifiExecutor.shutdown();
            }
            server.shutdown();
        }
    }

    @Test(timeout = 10_000)
    public void stoppingIndividualOkHttpBatchChildStillDispatchesQueuedFiles() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        OkHttpDownloadExecutor wifiExecutor = null;
        try {
            Context mockedContext = Mockito.mock(Context.class);
            ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
            Network cellular = Mockito.mock(Network.class);
            NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
            when(mockedContext.getApplicationContext()).thenReturn(mockedContext);
            when(mockedContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
            when(connectivityManager.getActiveNetwork()).thenReturn(cellular);
            when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
            when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
            when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

            wifiExecutor = new OkHttpDownloadExecutor(mockedContext);
            setField(plugin, "okHttpDownloadExecutor", wifiExecutor);

            String[] urls = {
                server.url("/s0").toString(),
                server.url("/s1").toString(),
                server.url("/s2").toString(),
                server.url("/s3").toString(),
                server.url("/s4").toString()
            };
            String[] destinations = {
                "files/stop-child-0.bin",
                "files/stop-child-1.bin",
                "files/stop-child-2.bin",
                "files/stop-child-3.bin",
                "files/stop-child-4.bin"
            };
            PluginCall batchCall = buildBatchCallWithUrlsAndDestinations("stop-child-batch", urls, destinations, "okhttp", "progress");
            when(batchCall.getString("network")).thenReturn("wifi-only");
            when(batchCall.getInt("retries")).thenReturn(1);
            when(batchCall.getLong("networkWaitTimeoutMs")).thenReturn(5_000L);

            plugin.download(batchCall);
            verify(batchCall, timeout(5000)).resolve(any());

            final OkHttpDownloadExecutor executorRef = wifiExecutor;
            waitForEvents(() -> executorRef.parkedTransferCount() == 4);

            @SuppressWarnings("unchecked")
            Map<String, DownloadBatchState> batches = (Map<String, DownloadBatchState>) getField(plugin, "batches").get(plugin);
            DownloadBatchState batch = batches.get("stop-child-batch");
            assertNotNull(batch);
            String child0 = DownloadBatchState.fileTaskId("stop-child-batch", batch.generation, 0);
            String child4 = DownloadBatchState.fileTaskId("stop-child-batch", batch.generation, 4);

            PluginCall stopChildCall = Mockito.mock(PluginCall.class);
            when(stopChildCall.getString("id")).thenReturn(child0);
            plugin.stop(stopChildCall);
            verify(stopChildCall, timeout(2000)).resolve(any());

            waitForEvents(() -> executorRef.parkedTransferCount() == 4 && executorRef.getActive(child4) != null);
            assertEquals(OkHttpDownloadExecutor.State.PENDING, executorRef.getActive(child4).state);

            PluginCall stopBatchCall = Mockito.mock(PluginCall.class);
            when(stopBatchCall.getString("id")).thenReturn("stop-child-batch");
            plugin.stop(stopBatchCall);
            verify(stopBatchCall, timeout(2000)).resolve(any());
            assertEquals(0, wifiExecutor.parkedTransferCount());
            assertFalse(wifiExecutor.hasActiveSharedNetworkPollForTests());
        } finally {
            if (wifiExecutor != null) {
                wifiExecutor.shutdown();
            }
            server.shutdown();
        }
    }

    @Test(timeout = 15_000)
    public void okHttpBatchQueuedFilesPreserveWifiWaitBudgetUntilDispatched() throws Exception {
        java.util.concurrent.CountDownLatch fourInitialRequestsArrived = new java.util.concurrent.CountDownLatch(4);
        java.util.concurrent.CountDownLatch releaseInitialResponses = new java.util.concurrent.CountDownLatch(1);
        java.util.Set<String> seenInitial = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path != null && !"/q4".equals(path) && seenInitial.add(path)) {
                        fourInitialRequestsArrived.countDown();
                        try {
                            releaseInitialResponses.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    byte[] body = ("queued-" + path).getBytes(StandardCharsets.UTF_8);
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
            Network wifi1 = Mockito.mock(Network.class);
            Network wifi2 = Mockito.mock(Network.class);
            NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
            NetworkCapabilities wifi1Caps = Mockito.mock(NetworkCapabilities.class);
            NetworkCapabilities wifi2Caps = Mockito.mock(NetworkCapabilities.class);
            AtomicReference<Network> activeNetwork = new AtomicReference<>(cellular);

            when(mockedContext.getApplicationContext()).thenReturn(mockedContext);
            when(mockedContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
            when(connectivityManager.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
            when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
            when(connectivityManager.getNetworkCapabilities(wifi1)).thenReturn(wifi1Caps);
            when(connectivityManager.getNetworkCapabilities(wifi2)).thenReturn(wifi2Caps);
            when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
            when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
            when(wifi1Caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
            when(wifi1Caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
            when(wifi2Caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
            when(wifi2Caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
            Mockito.doAnswer((invocation) -> null)
                .when(wifi1)
                .bindSocket(ArgumentMatchers.any(Socket.class));
            Mockito.doAnswer((invocation) -> null)
                .when(wifi2)
                .bindSocket(ArgumentMatchers.any(Socket.class));

            wifiExecutor = new OkHttpDownloadExecutor(mockedContext);
            setField(plugin, "okHttpDownloadExecutor", wifiExecutor);

            String[] urls = {
                server.url("/q0").toString(),
                server.url("/q1").toString(),
                server.url("/q2").toString(),
                server.url("/q3").toString(),
                server.url("/q4").toString()
            };
            String[] destinations = {
                "files/queued-0.bin",
                "files/queued-1.bin",
                "files/queued-2.bin",
                "files/queued-3.bin",
                "files/queued-4.bin"
            };
            for (String destination : destinations) {
                new File(context.getFilesDir(), destination.substring("files/".length())).delete();
            }

            PluginCall call = buildBatchCallWithUrlsAndDestinations("queued-budget-batch", urls, destinations, "okhttp", "progress");
            when(call.getString("network")).thenReturn("wifi-only");
            when(call.getInt("retries")).thenReturn(1);
            when(call.getLong("networkWaitTimeoutMs")).thenReturn(600L);

            plugin.download(call);
            verify(call, timeout(5000)).resolve(any());

            final OkHttpDownloadExecutor executorRef = wifiExecutor;
            waitForEvents(() -> executorRef.parkedTransferCount() == 4);
            // Files 0..3 consume 300ms of their 600ms budget; file 4 is still queued and un-started.
            Thread.sleep(300L);
            activeNetwork.set(wifi1);

            // Hold /q0../q3 responses so file 4 cannot dispatch until Wi-Fi is dropped back to cellular.
            assertTrue(fourInitialRequestsArrived.await(5, TimeUnit.SECONDS));
            activeNetwork.set(cellular);
            releaseInitialResponses.countDown();

            waitForEvents(() -> executorRef.parkedTransferCount() == 1);
            // Wait 450ms: if file 4 had burned the initial 300ms wait while queued, 300 + 450 = 750ms > 600ms.
            Thread.sleep(450L);
            assertTrue(plugin.eventsNamed("downloadFailed").isEmpty());
            assertEquals(1, executorRef.parkedTransferCount());
            activeNetwork.set(wifi2);

            waitForEvents(() -> !plugin.eventsNamed("downloadCompleted").isEmpty());
            assertTrue(plugin.eventsNamed("downloadFailed").isEmpty());
            for (String destination : destinations) {
                File f = new File(context.getFilesDir(), destination.substring("files/".length()));
                assertTrue("missing " + f.getName(), f.exists());
                f.delete();
            }
        } finally {
            releaseInitialResponses.countDown();
            if (wifiExecutor != null) {
                wifiExecutor.shutdown();
            }
            server.shutdown();
        }
    }

    @Test(timeout = 20_000)
    public void okHttpBatchMidTransferWifiDropRecoversAndCompletes() throws Exception {
        AtomicInteger f1Attempts = new AtomicInteger(0);
        java.util.concurrent.CountDownLatch allInitialArrived = new java.util.concurrent.CountDownLatch(3);
        java.util.concurrent.CountDownLatch dropReady = new java.util.concurrent.CountDownLatch(1);
        java.util.Set<String> seenInitial = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path != null && seenInitial.add(path)) {
                        allInitialArrived.countDown();
                    }
                    byte[] body = ("data-" + path).getBytes(StandardCharsets.UTF_8);
                    if ("/m1".equals(path) && f1Attempts.getAndIncrement() == 0) {
                        try {
                            dropReady.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return new MockResponse()
                            .setBody(new okio.Buffer().write(body))
                            .addHeader("Content-Length", String.valueOf(body.length))
                            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY);
                    }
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
            Network wifi1 = Mockito.mock(Network.class);
            Network cellular = Mockito.mock(Network.class);
            Network wifi2 = Mockito.mock(Network.class);
            NetworkCapabilities wifi1Caps = Mockito.mock(NetworkCapabilities.class);
            NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
            NetworkCapabilities wifi2Caps = Mockito.mock(NetworkCapabilities.class);
            AtomicReference<Network> activeNetwork = new AtomicReference<>(wifi1);
            java.util.concurrent.atomic.AtomicBoolean wifi1Usable = new java.util.concurrent.atomic.AtomicBoolean(true);

            when(mockedContext.getApplicationContext()).thenReturn(mockedContext);
            when(mockedContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
            when(connectivityManager.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
            when(connectivityManager.getNetworkCapabilities(wifi1)).thenAnswer((invocation) -> wifi1Usable.get() ? wifi1Caps : null);
            when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
            when(connectivityManager.getNetworkCapabilities(wifi2)).thenReturn(wifi2Caps);
            when(wifi1Caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
            when(wifi1Caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
            when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
            when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
            when(wifi2Caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
            when(wifi2Caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
            Mockito.doAnswer((invocation) -> null)
                .when(wifi1)
                .bindSocket(ArgumentMatchers.any(Socket.class));
            Mockito.doAnswer((invocation) -> null)
                .when(wifi2)
                .bindSocket(ArgumentMatchers.any(Socket.class));

            wifiExecutor = new OkHttpDownloadExecutor(mockedContext);
            setField(plugin, "okHttpDownloadExecutor", wifiExecutor);

            File f0 = new File(context.getFilesDir(), "mid-batch-0.bin");
            File f1 = new File(context.getFilesDir(), "mid-batch-1.bin");
            File f2 = new File(context.getFilesDir(), "mid-batch-2.bin");
            f0.delete();
            f1.delete();
            f2.delete();

            PluginCall call = buildBatchCallWithUrlsAndDestinations(
                "mid-drop-batch",
                new String[] { server.url("/m0").toString(), server.url("/m1").toString(), server.url("/m2").toString() },
                new String[] { "files/mid-batch-0.bin", "files/mid-batch-1.bin", "files/mid-batch-2.bin" },
                "okhttp",
                "progress"
            );
            when(call.getString("network")).thenReturn("wifi-only");
            when(call.getInt("retries")).thenReturn(2);
            when(call.getLong("networkWaitTimeoutMs")).thenReturn(3_000L);

            plugin.download(call);
            verify(call, timeout(5000)).resolve(any());
            assertTrue(allInitialArrived.await(5, TimeUnit.SECONDS));
            wifi1Usable.set(false);
            activeNetwork.set(cellular);
            dropReady.countDown();
            assertEquals(1, OkHttpDownloadForegroundService.peekLastKnownActiveDownloadsForTests());

            Thread restorer = new Thread(() -> {
                try {
                    Thread.sleep(5_200L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                activeNetwork.set(wifi2);
            });
            restorer.start();

            waitForEvents(15_000L, () -> !plugin.eventsNamed("downloadCompleted").isEmpty());
            restorer.join(2_000L);

            assertTrue(plugin.eventsNamed("downloadFailed").isEmpty());
            assertEquals(1, plugin.eventsNamed("downloadCompleted").size());
            assertTrue(f0.exists());
            assertTrue(f1.exists());
            assertTrue(f2.exists());
            assertEquals(0, OkHttpDownloadForegroundService.peekLastKnownActiveDownloadsForTests());

            f0.delete();
            f1.delete();
            f2.delete();
        } finally {
            dropReady.countDown();
            if (wifiExecutor != null) {
                wifiExecutor.shutdown();
            }
            server.shutdown();
        }
    }

    @Test(timeout = 20_000)
    public void okHttpBatchMidTransferCellularDropRecoversAndCompletes() throws Exception {
        AtomicInteger f1Attempts = new AtomicInteger(0);
        java.util.concurrent.CountDownLatch allInitialArrived = new java.util.concurrent.CountDownLatch(3);
        java.util.concurrent.CountDownLatch dropReady = new java.util.concurrent.CountDownLatch(1);
        java.util.Set<String> seenInitial = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path != null && seenInitial.add(path)) {
                        allInitialArrived.countDown();
                    }
                    byte[] body = ("data-" + path).getBytes(StandardCharsets.UTF_8);
                    if ("/c1".equals(path) && f1Attempts.getAndIncrement() == 0) {
                        try {
                            dropReady.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return new MockResponse()
                            .setBody(new okio.Buffer().write(body))
                            .addHeader("Content-Length", String.valueOf(body.length))
                            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY);
                    }
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(body))
                        .addHeader("Content-Length", String.valueOf(body.length));
                }
            }
        );
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        OkHttpDownloadExecutor netExecutor = null;
        try {
            Context mockedContext = Mockito.mock(Context.class);
            ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
            Network cellular1 = Mockito.mock(Network.class);
            Network cellular2 = Mockito.mock(Network.class);
            NetworkCapabilities cellular1Caps = Mockito.mock(NetworkCapabilities.class);
            NetworkCapabilities cellular2Caps = Mockito.mock(NetworkCapabilities.class);
            AtomicReference<Network> activeNetwork = new AtomicReference<>(cellular1);
            java.util.concurrent.atomic.AtomicBoolean cellular1Usable = new java.util.concurrent.atomic.AtomicBoolean(true);

            when(mockedContext.getApplicationContext()).thenReturn(mockedContext);
            when(mockedContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
            when(connectivityManager.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
            when(connectivityManager.getNetworkCapabilities(cellular1)).thenAnswer((invocation) ->
                cellular1Usable.get() ? cellular1Caps : null
            );
            when(connectivityManager.getNetworkCapabilities(cellular2)).thenReturn(cellular2Caps);
            when(cellular1Caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
            when(cellular1Caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
            when(cellular2Caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
            when(cellular2Caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

            netExecutor = new OkHttpDownloadExecutor(mockedContext);
            setField(plugin, "okHttpDownloadExecutor", netExecutor);

            File f0 = new File(context.getFilesDir(), "mid-cell-0.bin");
            File f1 = new File(context.getFilesDir(), "mid-cell-1.bin");
            File f2 = new File(context.getFilesDir(), "mid-cell-2.bin");
            f0.delete();
            f1.delete();
            f2.delete();

            PluginCall call = buildBatchCallWithUrlsAndDestinations(
                "mid-drop-cell-batch",
                new String[] { server.url("/c0").toString(), server.url("/c1").toString(), server.url("/c2").toString() },
                new String[] { "files/mid-cell-0.bin", "files/mid-cell-1.bin", "files/mid-cell-2.bin" },
                "okhttp",
                "progress"
            );
            when(call.getString("network")).thenReturn("cellular");
            when(call.getInt("retries")).thenReturn(2);
            when(call.getLong("networkWaitTimeoutMs")).thenReturn(15_000L);

            plugin.download(call);
            verify(call, timeout(5000)).resolve(any());
            assertTrue(allInitialArrived.await(5, TimeUnit.SECONDS));
            cellular1Usable.set(false);
            activeNetwork.set(null);
            dropReady.countDown();

            final OkHttpDownloadExecutor executorRef = netExecutor;
            waitForEvents(() -> executorRef.parkedTransferCount() == 1);
            assertEquals(1, OkHttpDownloadForegroundService.peekLastKnownActiveDownloadsForTests());

            activeNetwork.set(cellular2);
            waitForEvents(15_000L, () -> !plugin.eventsNamed("downloadCompleted").isEmpty());

            assertTrue(plugin.eventsNamed("downloadFailed").isEmpty());
            assertEquals(1, plugin.eventsNamed("downloadCompleted").size());
            assertTrue(f0.exists());
            assertTrue(f1.exists());
            assertTrue(f2.exists());
            assertEquals(0, OkHttpDownloadForegroundService.peekLastKnownActiveDownloadsForTests());

            f0.delete();
            f1.delete();
            f2.delete();
        } finally {
            dropReady.countDown();
            if (netExecutor != null) {
                netExecutor.shutdown();
            }
            server.shutdown();
        }
    }

    @Test(timeout = 15_000)
    public void okHttpBatchContinueOnHttpErrorAllFilesFailSkipsCompletionNotification() throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(404);
                }
            }
        );
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        try {
            DownloadCompletedNotificationStore completedStore = Mockito.spy(new DownloadCompletedNotificationStore(context));
            DownloadFailedNotificationStore failedStore = Mockito.spy(new DownloadFailedNotificationStore(context));
            setField(plugin, "completedNotificationStore", completedStore);
            setField(plugin, "failedNotificationStore", failedStore);

            PluginCall call = buildBatchCallWithUrlsAndDestinations(
                "all-404-batch",
                new String[] { server.url("/a").toString(), server.url("/b").toString() },
                new String[] { "files/all404-0.bin", "files/all404-1.bin" },
                "okhttp",
                "progress"
            );
            when(call.getBoolean("continueOnHttpError")).thenReturn(true);
            when(call.getString("downloadCompletedNotificationText")).thenReturn("All done");
            when(call.getString("downloadFailedNotificationText")).thenReturn("Batch failed");

            plugin.download(call);
            verify(call, timeout(5000)).resolve(any());
            waitForEvents(() -> !plugin.eventsNamed("downloadCompleted").isEmpty());

            List<RecordedEvent> completedEvents = plugin.eventsNamed("downloadCompleted");
            assertEquals(1, completedEvents.size());
            assertEquals(2, completedEvents.get(0).data.getInt("failedCount"));
            assertTrue(plugin.eventsNamed("downloadFailed").isEmpty());
            assertEquals(2, plugin.eventsNamed("downloadFileFailed").size());
            assertTrue(hasProgressAtOne(plugin.eventsNamed("downloadProgress")));

            verify(completedStore, never()).takeText(Mockito.eq("all-404-batch"), Mockito.anyLong());
            verify(completedStore).remove(Mockito.eq("all-404-batch"), Mockito.anyLong());
            verify(failedStore).takeText(Mockito.eq("all-404-batch"), Mockito.anyLong());
            assertEquals(0, OkHttpDownloadForegroundService.peekLastKnownActiveDownloadsForTests());
        } finally {
            server.shutdown();
        }
    }

    @Test
    public void okHttpBatchParsesRealJsonOptionsAndRejectsInvalidValues() throws Exception {
        ExecutorService originalPool = (ExecutorService) getField(plugin, "okHttpTransferExecutor").get(plugin);
        ExecutorService pausedPool = Mockito.mock(ExecutorService.class);
        setField(plugin, "okHttpTransferExecutor", pausedPool);
        try {
            // Valid integer timeout and boolean flag in JSObject.
            PluginCall validCall = buildJsonBatchCall("json-valid", "{\"networkWaitTimeoutMs\": 12000, \"continueOnHttpError\": true}");
            plugin.download(validCall);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            verify(validCall, timeout(5000)).resolve(any());
            @SuppressWarnings("unchecked")
            Map<String, DownloadBatchState> batches = (Map<String, DownloadBatchState>) getField(plugin, "batches").get(plugin);
            assertNotNull(batches.get("json-valid"));
            assertTrue(batches.get("json-valid").continueOnHttpError);

            // Oversized timeout caps cleanly at 1800000ms (30 minutes) without rejecting.
            PluginCall oversizedCall = buildJsonBatchCall("json-oversized", "{\"networkWaitTimeoutMs\": 9999999999999}");
            plugin.download(oversizedCall);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            verify(oversizedCall, timeout(5000)).resolve(any());
            @SuppressWarnings("unchecked")
            Map<String, ?> okHttpBatches = (Map<String, ?>) getField(plugin, "okHttpBatches").get(plugin);
            Object ownership = okHttpBatches.get("json-oversized");
            assertNotNull(ownership);
            assertEquals(1_800_000L, getField(ownership, "networkWaitTimeoutMs").getLong(ownership));

            // Stop paused batches so no state leaks across assertions.
            for (String id : new String[] { "json-valid", "json-oversized" }) {
                PluginCall stopCall = Mockito.mock(PluginCall.class);
                when(stopCall.getString("id")).thenReturn(id);
                plugin.stop(stopCall);
                verify(stopCall, timeout(2000)).resolve(any());
            }

            // Negative fractional number must be rejected (not truncated to 0).
            PluginCall negFractionCall = buildJsonBatchCall("json-neg-fraction", "{\"networkWaitTimeoutMs\": -0.5}");
            plugin.download(negFractionCall);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            verify(negFractionCall, timeout(5000)).reject(
                Mockito.eq("networkWaitTimeoutMs must be >= 0"),
                any(IllegalArgumentException.class)
            );

            // Non-numeric timeout must be rejected.
            PluginCall nonNumericCall = buildJsonBatchCall("json-non-numeric", "{\"networkWaitTimeoutMs\": \"fast\"}");
            plugin.download(nonNumericCall);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            verify(nonNumericCall, timeout(5000)).reject(
                Mockito.eq("networkWaitTimeoutMs must be a number"),
                any(IllegalArgumentException.class)
            );

            // Non-boolean continueOnHttpError must be rejected.
            PluginCall badBoolCall = buildJsonBatchCall("json-bad-bool", "{\"continueOnHttpError\": \"yes\"}");
            plugin.download(badBoolCall);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            verify(badBoolCall, timeout(5000)).reject(
                Mockito.eq("continueOnHttpError must be a boolean"),
                any(IllegalArgumentException.class)
            );
        } finally {
            setField(plugin, "okHttpTransferExecutor", originalPool);
        }
    }

    @Test(timeout = 15_000)
    public void okHttpBatchContinueOnHttpErrorRejectsHttp206AsBatchFailure() throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if ("/partial".equals(request.getPath())) {
                        return new MockResponse().setResponseCode(206).setBody("part").addHeader("Content-Range", "bytes 0-3/10");
                    }
                    return new MockResponse().setResponseCode(200).setBody("ok");
                }
            }
        );
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        try {
            PluginCall call = buildBatchCallWithUrlsAndDestinations(
                "http-206-batch",
                new String[] { server.url("/partial").toString(), server.url("/ok").toString() },
                new String[] { "files/p206-0.bin", "files/p206-1.bin" },
                "okhttp",
                "progress"
            );
            when(call.getBoolean("continueOnHttpError")).thenReturn(true);

            plugin.download(call);
            verify(call, timeout(5000)).resolve(any());
            waitForEvents(() -> !plugin.eventsNamed("downloadFailed").isEmpty());

            assertTrue(plugin.eventsNamed("downloadFileFailed").isEmpty());
            assertTrue(plugin.eventsNamed("downloadCompleted").isEmpty());
            assertEquals(1, plugin.eventsNamed("downloadFailed").size());
            assertTrue(plugin.eventsNamed("downloadFailed").get(0).data.getString("error").contains("206"));
            assertEquals(0, OkHttpDownloadForegroundService.peekLastKnownActiveDownloadsForTests());
            new File(context.getFilesDir(), "p206-0.bin").delete();
            new File(context.getFilesDir(), "p206-1.bin").delete();
        } finally {
            server.shutdown();
        }
    }

    @Test(timeout = 15_000)
    public void stoppingIndividualOkHttpBatchChildSettlesBatchWhenRemainingFilesComplete() throws Exception {
        java.util.concurrent.CountDownLatch file0AtServer = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch file1Release = new java.util.concurrent.CountDownLatch(1);
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if ("/c0".equals(request.getPath())) {
                        file0AtServer.countDown();
                        try {
                            file1Release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return new MockResponse().setResponseCode(200).setBody("zero");
                    }
                    try {
                        file1Release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return new MockResponse().setResponseCode(200).setBody("one");
                }
            }
        );
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        try {
            DownloadCompletedNotificationStore completedStore = Mockito.spy(new DownloadCompletedNotificationStore(context));
            DownloadFailedNotificationStore failedStore = Mockito.spy(new DownloadFailedNotificationStore(context));
            setField(plugin, "completedNotificationStore", completedStore);
            setField(plugin, "failedNotificationStore", failedStore);

            PluginCall call = buildBatchCallWithUrlsAndDestinations(
                "stop-settle-batch",
                new String[] { server.url("/c0").toString(), server.url("/c1").toString() },
                new String[] { "files/settle-0.bin", "files/settle-1.bin" },
                "okhttp",
                "progress"
            );
            when(call.getString("downloadCompletedNotificationText")).thenReturn("All done");
            when(call.getString("downloadFailedNotificationText")).thenReturn("Child stopped");

            plugin.download(call);
            verify(call, timeout(5000)).resolve(any());
            assertTrue(file0AtServer.await(5, TimeUnit.SECONDS));

            @SuppressWarnings("unchecked")
            Map<String, DownloadBatchState> batches = (Map<String, DownloadBatchState>) getField(plugin, "batches").get(plugin);
            @SuppressWarnings("unchecked")
            Map<String, ?> okHttpBatches = (Map<String, ?>) getField(plugin, "okHttpBatches").get(plugin);
            DownloadBatchState batch = batches.get("stop-settle-batch");
            assertNotNull(batch);
            String child0 = DownloadBatchState.fileTaskId("stop-settle-batch", batch.generation, 0);

            PluginCall stopChildCall = Mockito.mock(PluginCall.class);
            when(stopChildCall.getString("id")).thenReturn(child0);
            plugin.stop(stopChildCall);
            verify(stopChildCall, timeout(2000)).resolve(any());

            PluginCall replacement = Mockito.mock(PluginCall.class);
            when(replacement.getString("id")).thenReturn(child0);
            when(replacement.getString("url")).thenReturn(server.url("/replacement").toString());
            when(replacement.getString("destination")).thenReturn("files/settle-replacement.bin");
            when(replacement.getString("androidHttpEngine")).thenReturn("okhttp");
            when(replacement.getString("notification")).thenReturn("hidden");
            plugin.download(replacement);
            verify(replacement).reject("Download already exists");

            file1Release.countDown();
            waitForEvents(() -> !plugin.eventsNamed("downloadCompleted").isEmpty());

            List<RecordedEvent> completedEvents = plugin.eventsNamed("downloadCompleted");
            assertEquals(1, completedEvents.size());
            assertEquals(1, completedEvents.get(0).data.getInt("failedCount"));
            assertTrue(plugin.eventsNamed("downloadFailed").isEmpty());
            assertFalse(batches.containsKey("stop-settle-batch"));
            assertFalse(okHttpBatches.containsKey("stop-settle-batch"));
            verify(completedStore, never()).takeText(Mockito.eq("stop-settle-batch"), Mockito.anyLong());
            verify(completedStore).remove(Mockito.eq("stop-settle-batch"), Mockito.anyLong());
            verify(failedStore).takeText(Mockito.eq("stop-settle-batch"), Mockito.anyLong());
            assertEquals(0, OkHttpDownloadForegroundService.peekLastKnownActiveDownloadsForTests());

            Mockito.clearInvocations(replacement);
            plugin.download(replacement);
            verify(replacement, timeout(5000)).resolve(any());
            waitForEvents(() -> plugin.eventsNamed("downloadCompleted").size() == 2);
            assertEquals(child0, plugin.eventsNamed("downloadCompleted").get(1).data.getString("id"));

            new File(context.getFilesDir(), "settle-0.bin").delete();
            new File(context.getFilesDir(), "settle-1.bin").delete();
            new File(context.getFilesDir(), "settle-replacement.bin").delete();
        } finally {
            file1Release.countDown();
            server.shutdown();
        }
    }

    @Test
    public void okHttpWifiOnlyZeroRetriesMissingNetworkStatePermissionRejectsWithActionableError() throws Exception {
        Context deniedContext = Mockito.mock(Context.class);
        ConnectivityManager deniedCm = Mockito.mock(ConnectivityManager.class);
        when(deniedContext.getApplicationContext()).thenReturn(deniedContext);
        when(deniedContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(deniedCm);
        when(deniedContext.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE)).thenReturn(PackageManager.PERMISSION_DENIED);
        when(deniedCm.getActiveNetwork()).thenThrow(new SecurityException("Missing android.permission.ACCESS_NETWORK_STATE"));

        OkHttpDownloadExecutor originalExecutor = (OkHttpDownloadExecutor) getField(plugin, "okHttpDownloadExecutor").get(plugin);
        OkHttpDownloadExecutor deniedExecutor = new OkHttpDownloadExecutor(deniedContext);
        setField(plugin, "okHttpDownloadExecutor", deniedExecutor);
        try {
            @SuppressWarnings("unchecked")
            Map<String, DownloadBatchState> batches = (Map<String, DownloadBatchState>) getField(plugin, "batches").get(plugin);
            @SuppressWarnings("unchecked")
            Map<String, Long> downloads = (Map<String, Long>) getField(plugin, "downloads").get(plugin);

            // Case a: batch with retries = 0.
            PluginCall batchZeroRetries = buildBatchCallWithDestinations(
                "batch-perm-zero-retries",
                new String[] { "files/a.bin" },
                "okhttp"
            );
            when(batchZeroRetries.getString("network")).thenReturn("wifi-only");
            when(batchZeroRetries.getInt("retries")).thenReturn(0);
            plugin.download(batchZeroRetries);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            verify(batchZeroRetries, timeout(5000)).reject(Mockito.contains("ACCESS_NETWORK_STATE"), any(SecurityException.class));
            assertFalse(batches.containsKey("batch-perm-zero-retries"));

            // Case b: batch with retries = 2 and networkWaitTimeoutMs = 0.
            PluginCall batchZeroTimeout = buildBatchCallWithDestinations(
                "batch-perm-zero-timeout",
                new String[] { "files/b.bin" },
                "okhttp"
            );
            when(batchZeroTimeout.getString("network")).thenReturn("wifi-only");
            when(batchZeroTimeout.getInt("retries")).thenReturn(2);
            when(batchZeroTimeout.getData()).thenReturn(new JSObject("{\"networkWaitTimeoutMs\": 0}"));
            plugin.download(batchZeroTimeout);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            verify(batchZeroTimeout, timeout(5000)).reject(Mockito.contains("ACCESS_NETWORK_STATE"), any(SecurityException.class));
            assertFalse(batches.containsKey("batch-perm-zero-timeout"));

            // Case c: single OkHttp download with retries = 0.
            PluginCall singleCall = Mockito.mock(PluginCall.class);
            when(singleCall.getString("id")).thenReturn("single-perm-zero");
            when(singleCall.getString("url")).thenReturn("https://example.com/file.bin");
            when(singleCall.getString("destination")).thenReturn("files/single-perm.bin");
            when(singleCall.getString("androidHttpEngine")).thenReturn("okhttp");
            when(singleCall.getString("network")).thenReturn("wifi-only");
            when(singleCall.getString("notification")).thenReturn("hidden");
            when(singleCall.getInt("retries")).thenReturn(0);
            plugin.download(singleCall);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            verify(singleCall, timeout(5000)).reject(Mockito.contains("ACCESS_NETWORK_STATE"), any(SecurityException.class));
            assertFalse(downloads.containsKey("single-perm-zero"));
        } finally {
            setField(plugin, "okHttpDownloadExecutor", originalExecutor);
            deniedExecutor.shutdown();
        }
    }

    private static boolean hasProgressAtOne(List<RecordedEvent> progressEvents) {
        for (RecordedEvent event : progressEvents) {
            if (event.data.has("progress") && event.data.optDouble("progress", -1.0) >= 0.9999) {
                return true;
            }
        }
        return false;
    }

    private static PluginCall buildJsonBatchCall(String batchId, String extraJson) throws Exception {
        PluginCall call = buildBatchCallWithDestinations(batchId, new String[] { "files/" + batchId + ".bin" }, "okhttp");
        JSObject data = new JSObject(extraJson);
        when(call.getData()).thenReturn(data);
        return call;
    }

    private void waitForEvents(java.util.function.BooleanSupplier condition) throws InterruptedException {
        waitForEvents(10_000L, condition);
    }

    private void waitForEvents(long timeoutMs, java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            if (condition.getAsBoolean()) {
                return;
            }
            if (System.nanoTime() >= deadlineNanos) {
                break;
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
