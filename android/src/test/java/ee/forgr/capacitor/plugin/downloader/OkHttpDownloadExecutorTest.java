package ee.forgr.capacitor.plugin.downloader;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import com.getcapacitor.JSObject;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;
import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

public class OkHttpDownloadExecutorTest {

    private MockWebServer server;
    private OkHttpDownloadExecutor executor;
    private File tempDir;

    /** Released when the server receives the slow request a test cancels, so it is cancelled while in flight. */
    private final CountDownLatch slowRequestReceived = new CountDownLatch(1);

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        Context context = Mockito.mock(Context.class);
        Mockito.when(context.getApplicationContext()).thenReturn(context);
        executor = new OkHttpDownloadExecutor(context);
        tempDir = java.nio.file.Files.createTempDirectory("okhttp-download-test-").toFile();
    }

    @After
    public void tearDown() throws Exception {
        try {
            if (executor != null) {
                executor.shutdown();
            }
        } finally {
            try {
                if (server != null) {
                    server.shutdown();
                }
            } finally {
                deleteRecursively(tempDir);
            }
        }
    }

    private static void deleteRecursively(File target) {
        if (target == null || !target.exists()) {
            return;
        }
        File[] children = target.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        target.delete();
    }

    private static void awaitAllTransferSlotsAvailable(OkHttpDownloadExecutor target) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (target.availableTransferSlots() != 4 && System.nanoTime() < deadlineNanos) {
            Thread.sleep(10L);
        }
        assertEquals(4, target.availableTransferSlots());
    }

    private static void awaitTimedWaiting(Thread worker, CountDownLatch enteredWait) throws InterruptedException {
        assertTrue("worker did not enter wait", enteredWait.await(5, TimeUnit.SECONDS));
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (worker.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadlineNanos) {
            Thread.sleep(5L);
        }
        assertEquals(Thread.State.TIMED_WAITING, worker.getState());
    }

    @Test(timeout = 10_000)
    public void usesLengthHeaderWhenContentLengthMissing() throws Exception {
        byte[] payload = "gzip-style-payload".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse()
                .setChunkedBody(new okio.Buffer().write(payload), 8)
                .addHeader("X-Uncompressed-Length", String.valueOf(payload.length))
        );

        File destination = new File(tempDir, "length-header.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        java.util.List<Float> progressSamples = new java.util.ArrayList<>();
        AtomicReference<Long> lastBytesTotal = new AtomicReference<>(0L);

        OkHttpDownloadExecutor.ActiveDownload reservation = executor.beginTransfer("length-header");
        assertNotNull(reservation);
        executor.start(
            reservation,
            server.url("/file").toString(),
            destination,
            new JSObject(),
            "cellular",
            0,
            "X-Uncompressed-Length",
            (id, progress) -> {
                progressSamples.add(progress);
                OkHttpDownloadExecutor.ActiveDownload active = executor.getActive(id);
                if (active != null) {
                    lastBytesTotal.set(active.bytesTotal);
                }
            },
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertTrue(success.get());
        assertEquals(payload.length, destination.length());
        assertFalse(progressSamples.isEmpty());
        for (Float sample : progressSamples) {
            assertTrue("progress must stay <= 1 (sample=" + sample + ")", sample <= 1f);
        }
        assertEquals(Long.valueOf(payload.length), lastBytesTotal.get());
    }

    @Test(timeout = 10_000)
    public void clampsProgressWhenLengthHeaderSmallerThanDecodedBody() throws Exception {
        byte[] payload = new byte[4096];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i % 251);
        }
        server.enqueue(new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("X-Uncompressed-Length", "100"));

        File destination = new File(tempDir, "length-header-clamp.bin");
        CountDownLatch finished = new CountDownLatch(1);
        java.util.List<Float> progressSamples = new java.util.ArrayList<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = executor.beginTransfer("length-header-clamp");
        assertNotNull(reservation);
        executor.start(
            reservation,
            server.url("/clamp").toString(),
            destination,
            new JSObject(),
            "cellular",
            0,
            "X-Uncompressed-Length",
            (id, progress) -> progressSamples.add(progress),
            (id, ok, cancelled, errorMessage) -> finished.countDown()
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertEquals(payload.length, destination.length());
        assertFalse(progressSamples.isEmpty());
        for (Float sample : progressSamples) {
            assertTrue("progress must stay <= 1 (sample=" + sample + ")", sample <= 1f);
        }
    }

    @Test(timeout = 10_000)
    public void downloadsBytesToDestination() throws Exception {
        byte[] payload = "offline-package".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        File destination = new File(tempDir, "pkg.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        AtomicReference<String> error = new AtomicReference<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = executor.beginTransfer("task-1");
        assertNotNull(reservation);
        executor.start(
            reservation,
            server.url("/file").toString(),
            destination,
            new JSObject(),
            "cellular",
            0,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                error.set(errorMessage);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertTrue(success.get());
        assertEquals(payload.length, destination.length());
        byte[] onDisk = java.nio.file.Files.readAllBytes(destination.toPath());
        assertEquals(new String(payload, StandardCharsets.UTF_8), new String(onDisk, StandardCharsets.UTF_8));
    }

    @Test(timeout = 10_000)
    public void downloadsShortDestinationFileName() throws Exception {
        byte[] payload = "x".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        File destination = new File(tempDir, "a");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);

        OkHttpDownloadExecutor.ActiveDownload reservation = executor.beginTransfer("task-short");
        assertNotNull(reservation);
        executor.start(
            reservation,
            server.url("/file").toString(),
            destination,
            new JSObject(),
            "cellular",
            0,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertTrue(success.get());
        assertEquals(1, destination.length());
    }

    @Test(timeout = 10_000)
    public void rejectsHttpsToHttpRedirectBeforeFollowing() throws Exception {
        HeldCertificate heldCertificate = new HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build();
        HandshakeCertificates certificates = new HandshakeCertificates.Builder()
            .heldCertificate(heldCertificate)
            .addTrustedCertificate(heldCertificate.certificate())
            .build();
        server.shutdown();
        server = new MockWebServer();
        server.useHttps(certificates.sslSocketFactory(), false);
        server.start(InetAddress.getByName("127.0.0.1"), 0);

        HttpUrl httpsStart = server.url("/start").newBuilder().host("127.0.0.1").build();
        String httpLocation = server.url("/insecure").newBuilder().host("127.0.0.1").scheme("http").build().toString();
        server.enqueue(
            new MockResponse()
                .setResponseCode(302)
                .addHeader("Location", httpLocation)
                .addHeader("Connection", "close")
                .setBody(new okio.Buffer())
        );

        OkHttpClient client = new OkHttpClient.Builder()
            .sslSocketFactory(certificates.sslSocketFactory(), certificates.trustManager())
            .hostnameVerifier((hostname, session) -> true)
            .followRedirects(true)
            .followSslRedirects(false)
            .callTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build();

        Request request = new Request.Builder().url(httpsStart).build();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(302, response.code());
            assertTrue(response.request().url().isHttps());
        }

        assertEquals(1, server.getRequestCount());
    }

    @Test(timeout = 5_000)
    public void executorDefaultClientDisallowsSslDowngradeRedirects() throws Exception {
        Field field = OkHttpDownloadExecutor.class.getDeclaredField("defaultClient");
        field.setAccessible(true);
        OkHttpClient productionClient = (OkHttpClient) field.get(executor);

        HeldCertificate heldCertificate = new HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build();
        HandshakeCertificates certificates = new HandshakeCertificates.Builder()
            .heldCertificate(heldCertificate)
            .addTrustedCertificate(heldCertificate.certificate())
            .build();
        server.shutdown();
        server = new MockWebServer();
        server.useHttps(certificates.sslSocketFactory(), false);
        server.start(InetAddress.getByName("127.0.0.1"), 0);

        HttpUrl httpsStart = server.url("/start").newBuilder().host("127.0.0.1").build();
        String httpLocation = server.url("/insecure").newBuilder().host("127.0.0.1").scheme("http").build().toString();
        server.enqueue(
            new MockResponse()
                .setResponseCode(302)
                .addHeader("Location", httpLocation)
                .addHeader("Connection", "close")
                .setBody(new okio.Buffer())
        );

        OkHttpClient client = productionClient
            .newBuilder()
            .sslSocketFactory(certificates.sslSocketFactory(), certificates.trustManager())
            .hostnameVerifier((hostname, session) -> true)
            .callTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build();

        Request request = new Request.Builder().url(httpsStart).build();
        try (Response response = client.newCall(request).execute()) {
            assertEquals(302, response.code());
            assertTrue(response.request().url().isHttps());
        }
        assertEquals(1, server.getRequestCount());
    }

    @Test(timeout = 10_000)
    public void wifiOnlyLookupResolvesWifiNetworkOncePerTransfer() throws Exception {
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write("wifi".getBytes(StandardCharsets.UTF_8))).addHeader("Content-Length", "4")
        );

        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network wifi = Mockito.mock(Network.class);
        NetworkCapabilities capabilities = Mockito.mock(NetworkCapabilities.class);
        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
        when(connectivityManager.getActiveNetwork()).thenReturn(wifi);
        when(connectivityManager.getNetworkCapabilities(wifi)).thenReturn(capabilities);
        when(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
        when(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        Mockito.doAnswer((invocation) -> null)
            .when(wifi)
            .bindSocket(ArgumentMatchers.any(Socket.class));

        OkHttpDownloadExecutor wifiExecutor = new OkHttpDownloadExecutor(context);
        File destination = new File(tempDir, "wifi.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);

        OkHttpDownloadExecutor.ActiveDownload reservation = wifiExecutor.beginTransfer("wifi-1");
        assertNotNull(reservation);
        wifiExecutor.start(
            reservation,
            server.url("/wifi").toString(),
            destination,
            new JSObject(),
            "wifi-only",
            0,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertTrue(success.get());
        verify(connectivityManager, times(1)).getActiveNetwork();
    }

    @Test(timeout = 10_000)
    public void preservesExistingDestinationWhenConnectionFails() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(503));

        File destination = new File(tempDir, "existing-pack.bin");
        byte[] existing = "keep-me".getBytes(StandardCharsets.UTF_8);
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(destination)) {
            fos.write(existing);
        }

        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(true);

        OkHttpDownloadExecutor.ActiveDownload reservation = executor.beginTransfer("task-2");
        assertNotNull(reservation);
        executor.start(
            reservation,
            server.url("/file").toString(),
            destination,
            new JSObject(),
            "cellular",
            0,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertEquals(false, success.get());
        assertEquals(existing.length, destination.length());
        try (java.io.FileInputStream fis = new java.io.FileInputStream(destination)) {
            byte[] restored = fis.readAllBytes();
            assertEquals(new String(existing, StandardCharsets.UTF_8), new String(restored, StandardCharsets.UTF_8));
        }
    }

    @Test(timeout = 5_000)
    public void ensureDestinationParentAcceptsExistingDirectory() throws Exception {
        File parent = new File(tempDir, "mkdir-race");
        assertTrue(parent.mkdirs() || parent.isDirectory());
        File destination = new File(parent, "out.bin");
        OkHttpDownloadExecutor.ensureDestinationParentDirectory(destination);
        assertTrue(parent.isDirectory());

        File nested = new File(tempDir, "nested/deep/file.bin");
        OkHttpDownloadExecutor.ensureDestinationParentDirectory(nested);
        assertTrue(nested.getParentFile().isDirectory());
    }

    @Test(timeout = 10_000)
    public void startRejectsStaleReservationWithoutHittingNetwork() throws Exception {
        server.enqueue(
            new MockResponse()
                .setBody(new okio.Buffer().write("must-not-fetch".getBytes(StandardCharsets.UTF_8)))
                .addHeader("Content-Length", "14")
        );
        OkHttpDownloadExecutor.ActiveDownload stale = executor.beginTransfer("reuse-id");
        assertNotNull(stale);
        executor.abandonTransfer(stale);
        OkHttpDownloadExecutor.ActiveDownload current = executor.beginTransfer("reuse-id");
        assertNotNull(current);

        File destination = new File(tempDir, "stale.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(true);
        AtomicBoolean cancelled = new AtomicBoolean(false);

        executor.start(
            stale,
            server.url("/file").toString(),
            destination,
            new JSObject(),
            "cellular",
            0,
            null,
            (id, progress) -> {},
            (id, ok, cancelledFlag, errorMessage) -> {
                success.set(ok);
                cancelled.set(cancelledFlag);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertFalse(success.get());
        assertTrue(cancelled.get());
        assertEquals(0, server.getRequestCount());
        assertNotNull(executor.getActive("reuse-id"));
        assertEquals(current, executor.getActive("reuse-id"));
    }

    @Test(timeout = 20_000)
    public void retriesOnceAfterConnectionDrop() throws Exception {
        byte[] payload = "retried".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse()
                .setBody(new okio.Buffer().write(payload))
                .addHeader("Content-Length", String.valueOf(payload.length))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        );
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        File destination = new File(tempDir, "retry.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);

        OkHttpDownloadExecutor.ActiveDownload reservation = executor.beginTransfer("retry-task");
        assertNotNull(reservation);
        executor.start(
            reservation,
            server.url("/file").toString(),
            destination,
            new JSObject(),
            "cellular",
            1,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                finished.countDown();
            }
        );

        assertTrue(finished.await(15, TimeUnit.SECONDS));
        assertTrue(success.get());
        assertEquals(2, server.getRequestCount());
        assertEquals(payload.length, destination.length());
    }

    @Test(timeout = 20_000)
    public void retriesAfterMidStreamEofExceptionWithNullMessage() throws Exception {
        assertMidStreamEofRetriesAndSucceeds("eof-null", new EOFException());
    }

    @Test(timeout = 20_000)
    public void retriesAfterMidStreamEofExceptionWithEmptyMessage() throws Exception {
        assertMidStreamEofRetriesAndSucceeds("eof-empty", new EOFException(""));
    }

    @Test(timeout = 20_000)
    public void retriesAfterMidStreamWrappedEofException() throws Exception {
        assertMidStreamEofRetriesAndSucceeds("eof-wrapped", new IOException("stream aborted", new EOFException()));
    }

    @Test(timeout = 10_000)
    public void failsWithoutRetryingMidStreamEofExceptionWhenRetriesZero() throws Exception {
        assertFailsWithoutRetryingEof("eof-no-retry-null", new EOFException());
        assertFailsWithoutRetryingEof("eof-no-retry-empty", new EOFException(""));
    }

    @Test(timeout = 10_000)
    public void doesNotRetryNonRetryableMidStreamIoException() throws Exception {
        byte[] payload = makeTestPayload(40_000);
        byte[] preexisting = "keep-existing".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        String taskId = "non-retryable-io";
        OkHttpDownloadExecutor customExecutor = executorFailingFirstAttempt(20_000, new IOException("simulated non-retryable failure"));
        File destination = new File(tempDir, taskId + ".bin");
        java.nio.file.Files.write(destination.toPath(), preexisting);

        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(true);
        AtomicBoolean cancelled = new AtomicBoolean(true);
        AtomicReference<String> error = new AtomicReference<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = customExecutor.beginTransfer(taskId);
        assertNotNull(reservation);
        customExecutor.start(
            reservation,
            server.url("/" + taskId).toString(),
            destination,
            new JSObject(),
            "cellular",
            1,
            null,
            (id, progress) -> {},
            (id, ok, cancelledFlag, errorMessage) -> {
                success.set(ok);
                cancelled.set(cancelledFlag);
                error.set(errorMessage);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertFalse(success.get());
        assertFalse(cancelled.get());
        assertEquals("simulated non-retryable failure", error.get());
        assertEquals(1, server.getRequestCount());
        assertArrayEquals(preexisting, java.nio.file.Files.readAllBytes(destination.toPath()));
        assertNoTempFilesRemain(destination);
    }

    @Test(timeout = 25_000)
    public void retriesRealHttp2MidDataFrameCloseWithNullMessageEofException() throws Exception {
        byte[] payload = makeTestPayload(32_768);
        byte[] preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        AtomicInteger connectionsAccepted = new AtomicInteger(0);
        AtomicReference<Throwable> serverFailure = new AtomicReference<>();
        AtomicReference<IOException> firstClientFailure = new AtomicReference<>();

        try (ServerSocket http2Server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))) {
            http2Server.setSoTimeout(15_000);
            int port = http2Server.getLocalPort();
            CountDownLatch finished = new CountDownLatch(1);

            Thread serverThread = new Thread(() -> {
                for (int attempt = 0; attempt < 2; attempt++) {
                    try (Socket socket = http2Server.accept()) {
                        connectionsAccepted.incrementAndGet();
                        socket.setSoTimeout(5_000);
                        InputStream in = socket.getInputStream();
                        OutputStream out = socket.getOutputStream();

                        byte[] clientPreface = new byte[preface.length];
                        readFully(in, clientPreface);
                        if (!Arrays.equals(preface, clientPreface)) {
                            throw new IOException("Unexpected HTTP/2 client preface");
                        }

                        // Send empty server SETTINGS frame on stream 0.
                        writeHttp2Frame(out, 0x04, 0x00, 0, new byte[0]);
                        out.flush();

                        // Handle client frames until the client's request HEADERS completes.
                        int requestStreamId = -1;
                        while (requestStreamId < 0) {
                            byte[] header = new byte[9];
                            readFully(in, header);
                            int len = ((header[0] & 0xFF) << 16) | ((header[1] & 0xFF) << 8) | (header[2] & 0xFF);
                            int type = header[3] & 0xFF;
                            int flags = header[4] & 0xFF;
                            int streamId =
                                ((header[5] & 0x7F) << 24) | ((header[6] & 0xFF) << 16) | ((header[7] & 0xFF) << 8) | (header[8] & 0xFF);
                            byte[] framePayload = new byte[len];
                            readFully(in, framePayload);
                            if (type == 0x04 && (flags & 0x01) == 0) {
                                writeHttp2Frame(out, 0x04, 0x01, 0, new byte[0]);
                                out.flush();
                            } else if (type == 0x01 && streamId > 0) {
                                boolean endHeaders = (flags & 0x04) != 0;
                                while (!endHeaders) {
                                    byte[] contHeader = new byte[9];
                                    readFully(in, contHeader);
                                    int contLen = ((contHeader[0] & 0xFF) << 16) | ((contHeader[1] & 0xFF) << 8) | (contHeader[2] & 0xFF);
                                    int contFlags = contHeader[4] & 0xFF;
                                    byte[] contPayload = new byte[contLen];
                                    readFully(in, contPayload);
                                    endHeaders = (contFlags & 0x04) != 0;
                                }
                                requestStreamId = streamId;
                            }
                        }

                        // HPACK static index 8: ":status: 200"
                        writeHttp2Frame(out, 0x01, 0x04, requestStreamId, new byte[] { (byte) 0x88 });

                        if (attempt == 0) {
                            // Declare a 16,384-byte DATA frame but close after 4,096 bytes.
                            out.write(new byte[] {
                                0x00,
                                0x40,
                                0x00,
                                0x00,
                                0x00,
                                (byte) ((requestStreamId >> 24) & 0x7F),
                                (byte) ((requestStreamId >> 16) & 0xFF),
                                (byte) ((requestStreamId >> 8) & 0xFF),
                                (byte) (requestStreamId & 0xFF)
                            });
                            out.write(payload, 0, 4_096);
                            out.flush();
                            // Send a clean TCP FIN instead of RST when unread client frames remain.
                            socket.shutdownOutput();
                            socket.setSoTimeout(1_000);
                            try {
                                while (in.read() != -1) {
                                    // Drain remaining client frames until client closes.
                                }
                            } catch (IOException ignored) {
                                // Proceed after sending FIN.
                            }
                        } else {
                            writeHttp2Frame(out, 0x00, 0x00, requestStreamId, Arrays.copyOfRange(payload, 0, 16_384));
                            writeHttp2Frame(out, 0x00, 0x01, requestStreamId, Arrays.copyOfRange(payload, 16_384, 32_768));
                            out.flush();
                            // Keep connection open briefly until the client finishes reading.
                            long deadline = System.currentTimeMillis() + 5_000L;
                            while (finished.getCount() > 0 && System.currentTimeMillis() < deadline) {
                                try {
                                    if (in.read() == -1) {
                                        break;
                                    }
                                } catch (IOException ignored) {
                                    break;
                                }
                            }
                        }
                    } catch (Throwable t) {
                        serverFailure.compareAndSet(null, t);
                        break;
                    }
                }
            }, "h2-mid-frame-eof-server");
            serverThread.setDaemon(true);
            serverThread.start();

            OkHttpClient h2Client = new OkHttpClient.Builder()
                .followRedirects(true)
                .followSslRedirects(false)
                .protocols(Collections.singletonList(Protocol.H2_PRIOR_KNOWLEDGE))
                .eventListener(
                    new EventListener() {
                        @Override
                        public void responseFailed(Call call, IOException ioe) {
                            firstClientFailure.compareAndSet(null, ioe);
                        }

                        @Override
                        public void callFailed(Call call, IOException ioe) {
                            firstClientFailure.compareAndSet(null, ioe);
                        }
                    }
                )
                .build();

            Context context = Mockito.mock(Context.class);
            when(context.getApplicationContext()).thenReturn(context);
            OkHttpDownloadExecutor h2Executor = new OkHttpDownloadExecutor(context, h2Client);

            File destination = new File(tempDir, "h2-mid-frame-eof.bin");
            AtomicBoolean success = new AtomicBoolean(false);
            AtomicBoolean cancelled = new AtomicBoolean(true);
            AtomicReference<String> error = new AtomicReference<>();

            try {
                OkHttpDownloadExecutor.ActiveDownload reservation = h2Executor.beginTransfer("h2-mid-frame-eof");
                assertNotNull(reservation);
                h2Executor.start(
                    reservation,
                    "http://127.0.0.1:" + port + "/file.bin",
                    destination,
                    new JSObject(),
                    "cellular",
                    1,
                    null,
                    (id, progress) -> {},
                    (id, ok, cancelledFlag, errorMessage) -> {
                        success.set(ok);
                        cancelled.set(cancelledFlag);
                        error.set(errorMessage);
                        finished.countDown();
                    }
                );

                assertTrue(finished.await(15, TimeUnit.SECONDS));
            } finally {
                h2Client.connectionPool().evictAll();
                http2Server.close();
                serverThread.interrupt();
                serverThread.join(5_000);
            }

            assertNull("HTTP/2 server error: " + serverFailure.get(), serverFailure.get());
            assertTrue(
                "Expected first attempt to fail with EOFException, got: " + firstClientFailure.get(),
                firstClientFailure.get() instanceof EOFException
            );
            assertNull(firstClientFailure.get().getMessage());
            assertTrue("Expected download to succeed after retry, error=" + error.get(), success.get());
            assertFalse(cancelled.get());
            assertNull(error.get());
            assertEquals(2, connectionsAccepted.get());
            assertArrayEquals(payload, java.nio.file.Files.readAllBytes(destination.toPath()));
            assertNoTempFilesRemain(destination);
        }
    }

    private void assertMidStreamEofRetriesAndSucceeds(String taskId, IOException failure) throws Exception {
        byte[] payload = makeTestPayload(40_000);
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        OkHttpDownloadExecutor customExecutor = executorFailingFirstAttempt(20_000, failure);
        File destination = new File(tempDir, taskId + ".bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        AtomicBoolean cancelled = new AtomicBoolean(true);
        AtomicReference<String> error = new AtomicReference<>();
        List<Float> progressSamples = Collections.synchronizedList(new ArrayList<>());

        OkHttpDownloadExecutor.ActiveDownload reservation = customExecutor.beginTransfer(taskId);
        assertNotNull(reservation);
        customExecutor.start(
            reservation,
            server.url("/" + taskId).toString(),
            destination,
            new JSObject(),
            "cellular",
            1,
            null,
            (id, progress) -> progressSamples.add(progress),
            (id, ok, cancelledFlag, errorMessage) -> {
                success.set(ok);
                cancelled.set(cancelledFlag);
                error.set(errorMessage);
                finished.countDown();
            }
        );

        assertTrue(finished.await(15, TimeUnit.SECONDS));
        assertTrue(success.get());
        assertFalse(cancelled.get());
        assertNull(error.get());
        assertEquals(2, server.getRequestCount());
        assertArrayEquals(payload, java.nio.file.Files.readAllBytes(destination.toPath()));

        int firstPositive = -1;
        int resetIndex = -1;
        for (int i = 0; i < progressSamples.size(); i++) {
            float sample = progressSamples.get(i);
            if (firstPositive == -1 && sample > 0f) {
                firstPositive = i;
            } else if (firstPositive != -1 && resetIndex == -1 && sample == 0f) {
                resetIndex = i;
            }
        }
        assertTrue("expected positive progress before retry, samples=" + progressSamples, firstPositive >= 0);
        assertTrue("expected progress reset to 0 on retry, samples=" + progressSamples, resetIndex > firstPositive);
        assertEquals(Float.valueOf(1f), progressSamples.get(progressSamples.size() - 1));
        assertNoTempFilesRemain(destination);
    }

    private void assertFailsWithoutRetryingEof(String taskId, IOException failure) throws Exception {
        byte[] payload = makeTestPayload(40_000);
        byte[] preexisting = "preserve-me".getBytes(StandardCharsets.UTF_8);
        int requestsBefore = server.getRequestCount();
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        OkHttpDownloadExecutor customExecutor = executorFailingFirstAttempt(20_000, failure);
        File destination = new File(tempDir, taskId + ".bin");
        java.nio.file.Files.write(destination.toPath(), preexisting);

        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(true);
        AtomicBoolean cancelled = new AtomicBoolean(true);
        AtomicReference<String> error = new AtomicReference<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = customExecutor.beginTransfer(taskId);
        assertNotNull(reservation);
        customExecutor.start(
            reservation,
            server.url("/" + taskId).toString(),
            destination,
            new JSObject(),
            "cellular",
            0,
            null,
            (id, progress) -> {},
            (id, ok, cancelledFlag, errorMessage) -> {
                success.set(ok);
                cancelled.set(cancelledFlag);
                error.set(errorMessage);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertFalse(success.get());
        assertFalse(cancelled.get());
        assertEquals("Download failed", error.get());
        assertEquals(requestsBefore + 1, server.getRequestCount());
        assertArrayEquals(preexisting, java.nio.file.Files.readAllBytes(destination.toPath()));
        assertNoTempFilesRemain(destination);
    }

    private OkHttpDownloadExecutor executorFailingFirstAttempt(long failAfterBytes, IOException failure) {
        AtomicInteger attempt = new AtomicInteger(0);
        OkHttpClient client = new OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(false)
            .addNetworkInterceptor((chain) -> {
                Response response = chain.proceed(chain.request());
                if (attempt.incrementAndGet() == 1 && response.body() != null) {
                    return response
                        .newBuilder()
                        .body(failingResponseBody(response.body(), failAfterBytes, failure))
                        .build();
                }
                return response;
            })
            .build();
        Context context = Mockito.mock(Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        return new OkHttpDownloadExecutor(context, client);
    }

    private static ResponseBody failingResponseBody(ResponseBody delegate, long failAfterBytes, IOException failure) {
        okio.BufferedSource source = okio.Okio.buffer(
            new okio.ForwardingSource(delegate.source()) {
                private long bytesReadTotal;

                @Override
                public long read(okio.Buffer sink, long byteCount) throws IOException {
                    if (bytesReadTotal >= failAfterBytes) {
                        throw failure;
                    }
                    long remaining = failAfterBytes - bytesReadTotal;
                    long read = super.read(sink, Math.min(byteCount, remaining));
                    if (read == -1L) {
                        return -1L;
                    }
                    bytesReadTotal += read;
                    return read;
                }
            }
        );
        MediaType contentType = delegate.contentType();
        long contentLength = delegate.contentLength();
        return new ResponseBody() {
            @Override
            public MediaType contentType() {
                return contentType;
            }

            @Override
            public long contentLength() {
                return contentLength;
            }

            @Override
            public okio.BufferedSource source() {
                return source;
            }
        };
    }

    private static byte[] makeTestPayload(int length) {
        byte[] payload = new byte[length];
        for (int i = 0; i < length; i++) {
            payload[i] = (byte) ((i * 31 + 17) & 0xFF);
        }
        return payload;
    }

    private static void assertNoTempFilesRemain(File destination) {
        File parent = destination.getParentFile();
        String baseName = destination.getName();
        String prefix = baseName.length() >= 3 ? baseName : "dl" + baseName;
        if (prefix.length() < 3) {
            prefix = "cap";
        }
        String tempPrefix = prefix + "-";
        File[] leftovers = parent.listFiles((dir, name) -> name.startsWith(tempPrefix) && name.endsWith(".capgo-download"));
        assertTrue(
            "expected no temp files for " + baseName + ", found=" + Arrays.toString(leftovers),
            leftovers == null || leftovers.length == 0
        );
    }

    private static void readFully(InputStream in, byte[] target) throws IOException {
        int offset = 0;
        while (offset < target.length) {
            int read = in.read(target, offset, target.length - offset);
            if (read == -1) {
                throw new EOFException();
            }
            offset += read;
        }
    }

    private static void writeHttp2Frame(OutputStream out, int type, int flags, int streamId, byte[] payload) throws IOException {
        int len = payload.length;
        out.write(new byte[] {
            (byte) ((len >> 16) & 0xFF),
            (byte) ((len >> 8) & 0xFF),
            (byte) (len & 0xFF),
            (byte) (type & 0xFF),
            (byte) (flags & 0xFF),
            (byte) ((streamId >> 24) & 0x7F),
            (byte) ((streamId >> 16) & 0xFF),
            (byte) ((streamId >> 8) & 0xFF),
            (byte) (streamId & 0xFF)
        });
        if (len > 0) {
            out.write(payload);
        }
    }

    @Test(timeout = 5_000)
    public void abandonTransferOnlyRemovesMatchingReservation() {
        OkHttpDownloadExecutor.ActiveDownload current = executor.beginTransfer("shared-id");
        assertNotNull(current);

        OkHttpDownloadExecutor.ActiveDownload staleHandle = new OkHttpDownloadExecutor.ActiveDownload("shared-id");
        executor.abandonTransfer(staleHandle);
        assertSame(current, executor.getActive("shared-id"));
        assertFalse(current.cancelled.get());

        executor.abandonTransfer(current);
        assertNull(executor.getActive("shared-id"));
        assertTrue(current.cancelled.get());

        OkHttpDownloadExecutor.ActiveDownload next = executor.beginTransfer("shared-id");
        assertNotNull(next);
        assertNotSame(current, next);
    }

    @Test
    public void transferSlotsUseFairSemaphoreAndFourConcurrentCap() throws Exception {
        Field field = OkHttpDownloadExecutor.class.getDeclaredField("transferSlots");
        field.setAccessible(true);
        Semaphore semaphore = (Semaphore) field.get(executor);
        assertTrue(semaphore.isFair());
        assertEquals(4, semaphore.availablePermits());
    }

    private static boolean isBlockedOnTransferSlot(Thread worker) {
        return Arrays.stream(worker.getStackTrace()).anyMatch(
            (frame) -> Semaphore.class.getName().equals(frame.getClassName()) && "acquire".equals(frame.getMethodName())
        );
    }

    @Test(timeout = 30_000)
    public void transferSlotsReturnAfterConcurrentSuccesses() throws Exception {
        assertTransferSlotsReturnAfterOutcomes(2, 0, 0);
    }

    @Test(timeout = 30_000)
    public void transferSlotsReturnAfterConcurrentHttp500() throws Exception {
        assertTransferSlotsReturnAfterOutcomes(0, 2, 0);
    }

    @Test(timeout = 30_000)
    public void transferSlotsReturnAfterCancelDuringTransfer() throws Exception {
        assertTransferSlotsReturnAfterOutcomes(0, 0, 1);
    }

    private void assertTransferSlotsReturnAfterOutcomes(int successCount, int http500Count, int cancelCount) throws Exception {
        byte[] payload = "slot-test".getBytes(StandardCharsets.UTF_8);
        int total = successCount + http500Count + cancelCount;
        CountDownLatch finished = new CountDownLatch(total);
        List<TransferOutcome> outcomes = Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(Math.max(1, total));

        installOutcomeDispatcher(payload, successCount, http500Count);

        String cancelTaskId = "cancel-path-0";
        for (int index = 0; index < total; index++) {
            final int taskIndex = index;
            final String taskId = cancelCount > 0 && index == total - 1 ? cancelTaskId : "outcome-" + taskIndex;
            workers.submit(() -> {
                File destination = new File(tempDir, taskId + ".bin");
                OkHttpDownloadExecutor.ActiveDownload reservation = executor.beginTransfer(taskId);
                assertNotNull(reservation);
                String path = cancelCount > 0 && taskIndex == total - 1 ? "/cancel-path-0" : "/outcome-" + taskIndex;
                executor.start(
                    reservation,
                    server.url(path).toString(),
                    destination,
                    new JSObject(),
                    "cellular",
                    0,
                    null,
                    (id, progress) -> {},
                    (id, ok, cancelled, errorMessage) -> {
                        outcomes.add(new TransferOutcome(taskId, ok, cancelled, errorMessage));
                        finished.countDown();
                    }
                );
            });
        }

        if (cancelCount > 0) {
            assertTrue(slowRequestReceived.await(20, TimeUnit.SECONDS));
            executor.cancel(cancelTaskId, new File(tempDir, cancelTaskId + ".bin"));
        }

        assertTrue(finished.await(25, TimeUnit.SECONDS));
        workers.shutdown();
        assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        for (int index = 0; index < successCount; index++) {
            assertOutcomePresent(outcomes, "outcome-" + index, true, false);
        }
        for (int index = 0; index < http500Count; index++) {
            assertOutcomePresent(outcomes, "outcome-" + (successCount + index), false, false);
        }
        if (cancelCount > 0) {
            assertOutcomePresent(outcomes, cancelTaskId, false, true);
        }
        assertEquals(4, executor.availableTransferSlots());
    }

    private static void assertOutcomePresent(List<TransferOutcome> outcomes, String taskId, boolean success, boolean cancelled) {
        TransferOutcome match = null;
        for (TransferOutcome outcome : outcomes) {
            if (taskId.equals(outcome.taskId)) {
                match = outcome;
                break;
            }
        }
        assertNotNull("missing outcome for " + taskId, match);
        assertEquals(success, match.success);
        assertEquals(cancelled, match.cancelled);
    }

    private static final class TransferOutcome {

        final String taskId;
        final boolean success;
        final boolean cancelled;

        TransferOutcome(String taskId, boolean success, boolean cancelled, String errorMessage) {
            this.taskId = taskId;
            this.success = success;
            this.cancelled = cancelled;
        }
    }

    @Test(timeout = 60_000)
    public void transferSlotsReturnToFourAfterMixedOutcomes() throws Exception {
        byte[] payload = "slot-test".getBytes(StandardCharsets.UTF_8);
        CountDownLatch finished = new CountDownLatch(5);
        List<TransferOutcome> outcomes = Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(5);

        installMixedDispatcher(payload);

        for (int index = 0; index < 5; index++) {
            final int taskIndex = index;
            workers.submit(() -> {
                String taskId = "mixed-" + taskIndex;
                File destination = new File(tempDir, taskId + ".bin");
                OkHttpDownloadExecutor.ActiveDownload reservation = executor.beginTransfer(taskId);
                assertNotNull(reservation);
                executor.start(
                    reservation,
                    server.url("/mixed-" + taskIndex).toString(),
                    destination,
                    new JSObject(),
                    "cellular",
                    0,
                    null,
                    (id, progress) -> {},
                    (id, ok, cancelled, errorMessage) -> {
                        outcomes.add(new TransferOutcome(taskId, ok, cancelled, errorMessage));
                        finished.countDown();
                    }
                );
            });
        }

        assertTrue(slowRequestReceived.await(20, TimeUnit.SECONDS));
        executor.cancel("mixed-4", new File(tempDir, "mixed-4.bin"));

        assertTrue(finished.await(30, TimeUnit.SECONDS));
        workers.shutdown();
        assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        assertOutcomePresent(outcomes, "mixed-0", true, false);
        assertOutcomePresent(outcomes, "mixed-1", true, false);
        assertOutcomePresent(outcomes, "mixed-2", false, false);
        assertOutcomePresent(outcomes, "mixed-3", false, false);
        assertOutcomePresent(outcomes, "mixed-4", false, true);
        assertEquals(4, executor.availableTransferSlots());
    }

    @Test(timeout = 60_000)
    public void fifthTransferWaitsUntilSlotOpensUnderSaturation() throws Exception {
        byte[] payload = "saturation".getBytes(StandardCharsets.UTF_8);
        CountDownLatch slowTransfersHoldingSlots = new CountDownLatch(4);
        installSaturationDispatcher(payload, slowTransfersHoldingSlots);

        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(5);
        CountDownLatch finished = new CountDownLatch(5);

        for (int index = 0; index < 5; index++) {
            final int taskIndex = index;
            workers.submit(() -> {
                String taskId = "sat-" + taskIndex;
                File destination = new File(tempDir, taskId + ".bin");
                OkHttpDownloadExecutor.ActiveDownload reservation = executor.beginTransfer(taskId);
                assertNotNull(reservation);
                executor.start(
                    reservation,
                    server.url("/sat-" + taskIndex).toString(),
                    destination,
                    new JSObject(),
                    "cellular",
                    0,
                    null,
                    (id, progress) -> {},
                    (id, ok, cancelled, errorMessage) -> finished.countDown()
                );
            });
        }

        assertTrue(slowTransfersHoldingSlots.await(20, TimeUnit.SECONDS));
        assertEquals(0, executor.availableTransferSlots());

        executor.cancel("sat-0", new File(tempDir, "sat-0.bin"));

        assertTrue(finished.await(30, TimeUnit.SECONDS));
        workers.shutdown();
        assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        assertEquals(4, executor.availableTransferSlots());
    }

    @Test(timeout = 30_000)
    public void cancelUnlessCommittedPreservesPreexistingDestination() throws Exception {
        byte[] payload = new byte[512 * 1024];
        byte[] preexisting = "keep-me".getBytes(StandardCharsets.UTF_8);
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch downloadInProgress = new CountDownLatch(1);
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if ("/preserve-dest".equals(request.getPath())) {
                        requestStarted.countDown();
                        return new MockResponse()
                            .setBody(new okio.Buffer().write(payload))
                            .addHeader("Content-Length", String.valueOf(payload.length))
                            .throttleBody(1024, 500, TimeUnit.MILLISECONDS);
                    }
                    return new MockResponse().setResponseCode(404);
                }
            }
        );

        String taskId = "preserve-cancel";
        File destination = new File(tempDir, taskId + ".bin");
        java.nio.file.Files.write(destination.toPath(), preexisting);

        CountDownLatch finished = new CountDownLatch(1);
        OkHttpDownloadExecutor.ActiveDownload reservation = executor.beginTransfer(taskId);
        assertNotNull(reservation);
        Thread transfer = new Thread(() ->
            executor.start(
                reservation,
                server.url("/preserve-dest").toString(),
                destination,
                new JSObject(),
                "cellular",
                0,
                null,
                (id, progress) -> {
                    if (progress > 0f) {
                        downloadInProgress.countDown();
                    }
                },
                (id, ok, cancelled, errorMessage) -> finished.countDown()
            )
        );
        transfer.start();

        assertTrue(requestStarted.await(20, TimeUnit.SECONDS));
        assertTrue(downloadInProgress.await(20, TimeUnit.SECONDS));
        assertTrue(executor.cancelUnlessCommitted(taskId, destination));
        assertTrue(finished.await(20, TimeUnit.SECONDS));
        assertTrue(destination.exists());
        assertArrayEquals(preexisting, java.nio.file.Files.readAllBytes(destination.toPath()));
    }

    @Test(timeout = 10_000)
    public void throttlesIntermediateProgressToIntervalAndEmitsFinalProgress() throws Exception {
        byte[] payload = new byte[20 * 8192];
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        long baseNs = 1_000_000_000L;
        long stepNs = TimeUnit.MILLISECONDS.toNanos(50L);
        long intervalNs = TimeUnit.MILLISECONDS.toNanos(OkHttpDownloadExecutor.PROGRESS_REPORT_INTERVAL_MS);
        AtomicInteger clockReads = new AtomicInteger(0);
        AtomicLong currentClockNs = new AtomicLong(baseNs);
        Context context = Mockito.mock(Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        OkHttpDownloadExecutor throttledExecutor = new OkHttpDownloadExecutor(context, () -> {
            long ts = baseNs + clockReads.incrementAndGet() * stepNs;
            currentClockNs.set(ts);
            return ts;
        });

        File destination = new File(tempDir, "throttled-interval.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        List<Float> progressSamples = new ArrayList<>();
        List<Long> sampleTimestampsNs = new ArrayList<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = throttledExecutor.beginTransfer("throttled-interval");
        assertNotNull(reservation);
        throttledExecutor.start(
            reservation,
            server.url("/throttled-interval").toString(),
            destination,
            new JSObject(),
            "cellular",
            0,
            null,
            (id, progress) -> {
                progressSamples.add(progress);
                sampleTimestampsNs.add(currentClockNs.get());
            },
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertTrue(success.get());
        assertEquals(payload.length, destination.length());
        assertTrue("expected >= 19 clock evaluations, got " + clockReads.get(), clockReads.get() >= 19);

        int intermediateCount = progressSamples.size() - 1;
        assertEquals(1 + (clockReads.get() - 1) / 5, intermediateCount);

        float previous = 0f;
        for (int i = 0; i < intermediateCount; i++) {
            float sample = progressSamples.get(i);
            assertTrue("intermediate sample must be in (0, 1), got " + sample, sample > previous && sample < 1f);
            previous = sample;
            if (i > 0) {
                long deltaNs = sampleTimestampsNs.get(i) - sampleTimestampsNs.get(i - 1);
                assertTrue("expected >= 250 ms between intermediate samples, got " + deltaNs + " ns", deltaNs >= intervalNs);
            }
        }
        assertEquals(1f, progressSamples.get(progressSamples.size() - 1), 0f);
    }

    @Test(timeout = 10_000)
    public void alwaysEmitsFinalProgressWhenIntermediateUpdatesAreWithinThrottleWindow() throws Exception {
        Context context = Mockito.mock(Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        OkHttpDownloadExecutor throttledExecutor = new OkHttpDownloadExecutor(context, () -> 5_000_000_000L);

        byte[] largePayload = new byte[100 * 8192];
        server.enqueue(
            new MockResponse()
                .setBody(new okio.Buffer().write(largePayload))
                .addHeader("Content-Length", String.valueOf(largePayload.length))
        );
        List<Float> largeSamples = downloadAndCollectProgress(
            throttledExecutor,
            "frozen-large",
            "/frozen-large",
            new File(tempDir, "frozen-large.bin"),
            largePayload.length
        );
        assertEquals(2, largeSamples.size());
        assertTrue(largeSamples.get(0) > 0f && largeSamples.get(0) < 1f);
        assertEquals(1f, largeSamples.get(1), 0f);

        byte[] smallPayload = new byte[] { 42 };
        server.enqueue(
            new MockResponse()
                .setBody(new okio.Buffer().write(smallPayload))
                .addHeader("Content-Length", String.valueOf(smallPayload.length))
        );
        List<Float> smallSamples = downloadAndCollectProgress(
            throttledExecutor,
            "frozen-small",
            "/frozen-small",
            new File(tempDir, "frozen-small.bin"),
            smallPayload.length
        );
        assertEquals(Collections.singletonList(1f), smallSamples);
    }

    @Test(timeout = 10_000)
    public void respectsExact250MsBoundaryWithNegativeMonotonicClock() throws Exception {
        long startNs = TimeUnit.MILLISECONDS.toNanos(-500L);
        long[] timestampsNs = new long[] {
            startNs,
            startNs + TimeUnit.MILLISECONDS.toNanos(249L),
            startNs + TimeUnit.MILLISECONDS.toNanos(250L)
        };
        AtomicInteger clockIndex = new AtomicInteger(0);
        Context context = Mockito.mock(Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        OkHttpDownloadExecutor throttledExecutor = new OkHttpDownloadExecutor(context, () -> {
            int index = clockIndex.getAndIncrement();
            return index < timestampsNs.length ? timestampsNs[index] : timestampsNs[timestampsNs.length - 1];
        });

        byte[] payload = new byte[10 * 8192];
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        List<Float> samples = downloadAndCollectProgress(
            throttledExecutor,
            "negative-clock-boundary",
            "/negative-clock-boundary",
            new File(tempDir, "negative-clock-boundary.bin"),
            payload.length
        );
        assertEquals(3, samples.size());
        assertTrue(samples.get(0) > 0f && samples.get(0) < samples.get(1) && samples.get(1) < 1f);
        assertEquals(1f, samples.get(2), 0f);
    }

    @Test(timeout = 10_000)
    public void throttlesProgressIndependentlyPerFile() throws Exception {
        Context context = Mockito.mock(Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        OkHttpDownloadExecutor throttledExecutor = new OkHttpDownloadExecutor(context, () -> 1_000_000_000L);

        byte[] payload = new byte[10 * 8192];
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if ("/file-a".equals(path) || "/file-b".equals(path)) {
                        return new MockResponse()
                            .setBody(new okio.Buffer().write(payload))
                            .addHeader("Content-Length", String.valueOf(payload.length));
                    }
                    return new MockResponse().setResponseCode(404);
                }
            }
        );

        CountDownLatch bothReportedFirstChunk = new CountDownLatch(2);
        CountDownLatch finished = new CountDownLatch(2);
        AtomicBoolean successA = new AtomicBoolean(false);
        AtomicBoolean successB = new AtomicBoolean(false);
        AtomicBoolean overlappedA = new AtomicBoolean(false);
        AtomicBoolean overlappedB = new AtomicBoolean(false);
        List<Float> samplesA = new ArrayList<>();
        List<Float> samplesB = new ArrayList<>();
        File destA = new File(tempDir, "file-a.bin");
        File destB = new File(tempDir, "file-b.bin");

        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            workers.submit(() -> {
                OkHttpDownloadExecutor.ActiveDownload reservation = throttledExecutor.beginTransfer("file-a");
                assertNotNull(reservation);
                throttledExecutor.start(
                    reservation,
                    server.url("/file-a").toString(),
                    destA,
                    new JSObject(),
                    "cellular",
                    0,
                    null,
                    (id, progress) -> {
                        samplesA.add(progress);
                        if (samplesA.size() == 1) {
                            bothReportedFirstChunk.countDown();
                            try {
                                overlappedA.set(bothReportedFirstChunk.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    },
                    (id, ok, cancelled, errorMessage) -> {
                        successA.set(ok);
                        finished.countDown();
                    }
                );
            });
            workers.submit(() -> {
                OkHttpDownloadExecutor.ActiveDownload reservation = throttledExecutor.beginTransfer("file-b");
                assertNotNull(reservation);
                throttledExecutor.start(
                    reservation,
                    server.url("/file-b").toString(),
                    destB,
                    new JSObject(),
                    "cellular",
                    0,
                    null,
                    (id, progress) -> {
                        samplesB.add(progress);
                        if (samplesB.size() == 1) {
                            bothReportedFirstChunk.countDown();
                            try {
                                overlappedB.set(bothReportedFirstChunk.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    },
                    (id, ok, cancelled, errorMessage) -> {
                        successB.set(ok);
                        finished.countDown();
                    }
                );
            });

            assertTrue(finished.await(5, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
            workers.awaitTermination(5, TimeUnit.SECONDS);
        }

        assertTrue(overlappedA.get());
        assertTrue(overlappedB.get());
        assertTrue(successA.get());
        assertTrue(successB.get());
        assertEquals(payload.length, destA.length());
        assertEquals(payload.length, destB.length());
        assertEquals(2, samplesA.size());
        assertTrue(samplesA.get(0) > 0f && samplesA.get(0) < 1f);
        assertEquals(1f, samplesA.get(1), 0f);
        assertEquals(2, samplesB.size());
        assertTrue(samplesB.get(0) > 0f && samplesB.get(0) < 1f);
        assertEquals(1f, samplesB.get(1), 0f);
    }

    @Test(timeout = 10_000)
    public void unknownLengthEmitsInitialZeroAndFinalOneWhenThrottled() throws Exception {
        byte[] payload = new byte[5 * 8192];
        server.enqueue(new MockResponse().setChunkedBody(new okio.Buffer().write(payload), 8192));

        AtomicLong clockNs = new AtomicLong(1_000_000_000L);
        long stepNs = TimeUnit.MILLISECONDS.toNanos(300L);
        Context context = Mockito.mock(Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        OkHttpDownloadExecutor throttledExecutor = new OkHttpDownloadExecutor(context, () -> clockNs.addAndGet(stepNs));

        List<Float> samples = downloadAndCollectProgress(
            throttledExecutor,
            "unknown-length-throttled",
            "/unknown-length-throttled",
            new File(tempDir, "unknown-length-throttled.bin"),
            payload.length
        );
        assertEquals(Arrays.asList(0f, 1f), samples);
    }

    @Test(timeout = 20_000)
    public void retryResetsProgressToZeroAndThrottlesNextAttemptFreshly() throws Exception {
        byte[] payload = new byte[10 * 8192];
        server.enqueue(
            new MockResponse()
                .setBody(new okio.Buffer().write(payload))
                .addHeader("Content-Length", String.valueOf(payload.length))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        );
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        Context context = Mockito.mock(Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        OkHttpDownloadExecutor throttledExecutor = new OkHttpDownloadExecutor(context, () -> 5_000_000_000L);

        File destination = new File(tempDir, "retry-progress.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        List<Float> samples = new ArrayList<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = throttledExecutor.beginTransfer("retry-progress");
        assertNotNull(reservation);
        throttledExecutor.start(
            reservation,
            server.url("/retry-progress").toString(),
            destination,
            new JSObject(),
            "cellular",
            1,
            null,
            (id, progress) -> samples.add(progress),
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                finished.countDown();
            }
        );

        assertTrue(finished.await(15, TimeUnit.SECONDS));
        assertTrue(success.get());
        assertEquals(2, server.getRequestCount());
        assertEquals(payload.length, destination.length());
        assertEquals("expected [attempt1, 0, attempt2, 1], got " + samples, 4, samples.size());
        assertTrue(samples.get(0) > 0f && samples.get(0) < 1f);
        assertEquals(0f, samples.get(1), 0f);
        assertTrue(samples.get(2) > 0f && samples.get(2) < 1f);
        assertEquals(1f, samples.get(3), 0f);
    }

    @Test(timeout = 10_000)
    public void cancelledTransferDoesNotEmitFinalOneProgress() throws Exception {
        byte[] payload = new byte[20 * 8192];
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        Context context = Mockito.mock(Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        OkHttpDownloadExecutor throttledExecutor = new OkHttpDownloadExecutor(context, () -> 5_000_000_000L);

        File destination = new File(tempDir, "cancel-progress.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(true);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<Float> samples = new ArrayList<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = throttledExecutor.beginTransfer("cancel-progress");
        assertNotNull(reservation);
        throttledExecutor.start(
            reservation,
            server.url("/cancel-progress").toString(),
            destination,
            new JSObject(),
            "cellular",
            0,
            null,
            (id, progress) -> {
                samples.add(progress);
                if (progress > 0f && progress < 1f) {
                    throttledExecutor.cancel("cancel-progress", destination);
                }
            },
            (id, ok, wasCancelled, errorMessage) -> {
                success.set(ok);
                cancelled.set(wasCancelled);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertFalse(success.get());
        assertTrue(cancelled.get());
        assertEquals(1, samples.size());
        assertTrue(samples.get(0) > 0f && samples.get(0) < 1f);
    }

    private List<Float> downloadAndCollectProgress(
        OkHttpDownloadExecutor targetExecutor,
        String taskId,
        String path,
        File destination,
        int expectedLength
    ) throws Exception {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        List<Float> samples = new ArrayList<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = targetExecutor.beginTransfer(taskId);
        assertNotNull(reservation);
        targetExecutor.start(
            reservation,
            server.url(path).toString(),
            destination,
            new JSObject(),
            "cellular",
            0,
            null,
            (id, progress) -> samples.add(progress),
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertTrue(success.get());
        assertEquals(expectedLength, destination.length());
        return samples;
    }

    @Test(timeout = 10_000)
    public void recordsHttpStatusCodeOnHttpError() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(404));

        File destination = new File(tempDir, "missing.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(true);
        AtomicReference<String> error = new AtomicReference<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = executor.beginTransfer("http-404");
        assertNotNull(reservation);
        executor.start(
            reservation,
            server.url("/missing").toString(),
            destination,
            new JSObject(),
            "cellular",
            0,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                error.set(errorMessage);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertFalse(success.get());
        assertEquals("HTTP 404", error.get());
        assertEquals(404, reservation.httpStatusCode);
        assertEquals(OkHttpDownloadExecutor.State.ERROR, reservation.state);
    }

    @Test(timeout = 10_000)
    public void wifiOnlyWithRetriesWaitsForWifiRecoveryAndSucceeds() throws Exception {
        byte[] payload = "wifi-recovered".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        Network wifi = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
        NetworkCapabilities wifiCaps = Mockito.mock(NetworkCapabilities.class);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(cellular);
        java.util.concurrent.atomic.AtomicInteger lookupCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        CountDownLatch enteredWait = new CountDownLatch(1);

        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
        when(connectivityManager.getActiveNetwork()).thenAnswer((invocation) -> {
            Network current = activeNetwork.get();
            if (current == cellular && lookupCalls.incrementAndGet() >= 2) {
                enteredWait.countDown();
            }
            return current;
        });
        when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(connectivityManager.getNetworkCapabilities(wifi)).thenReturn(wifiCaps);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        when(wifiCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
        when(wifiCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        Mockito.doAnswer((invocation) -> null)
            .when(wifi)
            .bindSocket(ArgumentMatchers.any(Socket.class));

        OkHttpDownloadExecutor wifiExecutor = new OkHttpDownloadExecutor(context);
        File destination = new File(tempDir, "wifi-wait-recover.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        AtomicReference<String> error = new AtomicReference<>();

        Thread restorer = new Thread(() -> {
            try {
                enteredWait.await(5, TimeUnit.SECONDS);
                Thread.sleep(50L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            activeNetwork.set(wifi);
        });
        restorer.start();

        OkHttpDownloadExecutor.ActiveDownload reservation = wifiExecutor.beginTransfer("wifi-wait-recover");
        assertNotNull(reservation);
        wifiExecutor.start(
            reservation,
            server.url("/wifi-recover").toString(),
            destination,
            new JSObject(),
            "wifi-only",
            1,
            3_000L,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                error.set(errorMessage);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        restorer.join(2_000L);
        assertEquals("expected wait entry latch to fire before recovery", 0, enteredWait.getCount());
        assertTrue("expected wait loop to execute before Wi-Fi recovery", lookupCalls.get() >= 2);
        assertTrue("expected Wi-Fi recovery to succeed, error=" + error.get(), success.get());
        assertEquals(payload.length, destination.length());
        assertEquals(1, server.getRequestCount());
        wifiExecutor.shutdown();
    }

    @Test(timeout = 10_000)
    public void wifiOnlyWithRetriesTimesOutWhenWifiDoesNotReturn() throws Exception {
        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);

        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
        when(connectivityManager.getActiveNetwork()).thenReturn(cellular);
        when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

        OkHttpDownloadExecutor wifiExecutor = new OkHttpDownloadExecutor(context);
        File destination = new File(tempDir, "wifi-wait-timeout.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(true);
        AtomicReference<String> error = new AtomicReference<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = wifiExecutor.beginTransfer("wifi-wait-timeout");
        assertNotNull(reservation);
        long startNanos = System.nanoTime();
        wifiExecutor.start(
            reservation,
            server.url("/wifi-timeout").toString(),
            destination,
            new JSObject(),
            "wifi-only",
            1,
            200L,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                error.set(errorMessage);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertFalse(success.get());
        assertEquals("Wi-Fi required for this download (timed out waiting for Wi-Fi)", error.get());
        assertEquals(0, reservation.httpStatusCode);
        assertEquals(0, server.getRequestCount());
        assertTrue("expected wait of at least 150ms, got " + elapsedMs + "ms", elapsedMs >= 150L);
        assertEquals(4, wifiExecutor.availableTransferSlots());
        wifiExecutor.shutdown();
    }

    @Test(timeout = 10_000)
    public void wifiOnlyWithZeroRetriesFailsImmediatelyWithoutWaiting() throws Exception {
        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);

        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
        when(connectivityManager.getActiveNetwork()).thenReturn(cellular);
        when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

        OkHttpDownloadExecutor wifiExecutor = new OkHttpDownloadExecutor(context);
        File destination = new File(tempDir, "wifi-no-retry.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(true);
        AtomicReference<String> error = new AtomicReference<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = wifiExecutor.beginTransfer("wifi-no-retry");
        assertNotNull(reservation);
        long startNanos = System.nanoTime();
        wifiExecutor.start(
            reservation,
            server.url("/wifi-no-retry").toString(),
            destination,
            new JSObject(),
            "wifi-only",
            0,
            5_000L,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                error.set(errorMessage);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertFalse(success.get());
        assertEquals("Wi-Fi required for this download", error.get());
        assertTrue("expected immediate failure without waiting, got " + elapsedMs + "ms", elapsedMs < 1_000L);
        assertEquals(0, server.getRequestCount());
        wifiExecutor.shutdown();
    }

    @Test(timeout = 10_000)
    public void wifiOnlyWaitingForWifiCancelsPromptlyWhenStopped() throws Exception {
        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);

        java.util.concurrent.atomic.AtomicInteger lookupCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        CountDownLatch enteredWait = new CountDownLatch(1);
        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
        when(connectivityManager.getActiveNetwork()).thenAnswer((invocation) -> {
            if (lookupCalls.incrementAndGet() >= 2) {
                enteredWait.countDown();
            }
            return cellular;
        });
        when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

        OkHttpDownloadExecutor wifiExecutor = new OkHttpDownloadExecutor(context);
        // Simulate a registered NetworkCallback so the poll interval is 500ms; prompt cancel must rely on wakeup signalling.
        Field callbackRegisteredField = OkHttpDownloadExecutor.class.getDeclaredField("networkCallbackRegistered");
        callbackRegisteredField.setAccessible(true);
        callbackRegisteredField.setBoolean(wifiExecutor, true);

        File destination = new File(tempDir, "wifi-wait-cancel.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(true);
        AtomicBoolean cancelledFlag = new AtomicBoolean(false);

        OkHttpDownloadExecutor.ActiveDownload reservation = wifiExecutor.beginTransfer("wifi-wait-cancel");
        assertNotNull(reservation);
        Thread worker = new Thread(() ->
            wifiExecutor.start(
                reservation,
                server.url("/wifi-cancel").toString(),
                destination,
                new JSObject(),
                "wifi-only",
                1,
                10_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    success.set(ok);
                    cancelledFlag.set(cancelled);
                    finished.countDown();
                }
            )
        );
        worker.start();

        awaitTimedWaiting(worker, enteredWait);
        long cancelStartNanos = System.nanoTime();
        assertTrue(wifiExecutor.cancel("wifi-wait-cancel", destination));
        assertTrue(finished.await(5, TimeUnit.SECONDS));
        long cancelWakeupMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNanos);
        assertFalse(success.get());
        assertTrue(cancelledFlag.get());
        assertTrue("expected immediate cancel wakeup (<200ms), got " + cancelWakeupMs + "ms", cancelWakeupMs < 200L);
        assertEquals(4, wifiExecutor.availableTransferSlots());
        worker.join(2_000L);
        wifiExecutor.shutdown();
    }

    @Test(timeout = 20_000)
    public void wifiOnlyMidTransferDropRecoversWhenWifiReturns() throws Exception {
        byte[] payload = "wifi-mid-drop".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse()
                .setBody(new okio.Buffer().write(payload))
                .addHeader("Content-Length", String.valueOf(payload.length))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        );
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network wifi1 = Mockito.mock(Network.class);
        Network cellular = Mockito.mock(Network.class);
        Network wifi2 = Mockito.mock(Network.class);
        NetworkCapabilities wifi1Caps = Mockito.mock(NetworkCapabilities.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
        NetworkCapabilities wifi2Caps = Mockito.mock(NetworkCapabilities.class);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(wifi1);
        AtomicBoolean wifi1Usable = new AtomicBoolean(true);

        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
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
        Mockito.doAnswer((invocation) -> {
            wifi1Usable.set(false);
            activeNetwork.set(cellular);
            return null;
        })
            .when(wifi1)
            .bindSocket(ArgumentMatchers.any(Socket.class));
        Mockito.doAnswer((invocation) -> null)
            .when(wifi2)
            .bindSocket(ArgumentMatchers.any(Socket.class));

        OkHttpDownloadExecutor wifiExecutor = new OkHttpDownloadExecutor(context);
        File destination = new File(tempDir, "wifi-mid-drop.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        AtomicReference<String> error = new AtomicReference<>();

        Thread restorer = new Thread(() -> {
            try {
                Thread.sleep(5_500L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            activeNetwork.set(wifi2);
        });
        restorer.start();

        OkHttpDownloadExecutor.ActiveDownload reservation = wifiExecutor.beginTransfer("wifi-mid-drop");
        assertNotNull(reservation);
        wifiExecutor.start(
            reservation,
            server.url("/wifi-mid-drop").toString(),
            destination,
            new JSObject(),
            "wifi-only",
            1,
            3_000L,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                error.set(errorMessage);
                finished.countDown();
            }
        );

        assertTrue(finished.await(15, TimeUnit.SECONDS));
        restorer.join(2_000L);
        assertTrue("expected mid-transfer Wi-Fi drop recovery, error=" + error.get(), success.get());
        assertEquals(2, server.getRequestCount());
        assertEquals(payload.length, destination.length());
        wifiExecutor.shutdown();
    }

    @Test(timeout = 10_000)
    public void wifiOnlyFlapBetweenLookupAndRecheckResumesWaitingInsteadOfFailing() throws Exception {
        byte[] payload = "wifi-flap-recovered".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network wifi1 = Mockito.mock(Network.class);
        Network cellular = Mockito.mock(Network.class);
        Network wifi2 = Mockito.mock(Network.class);
        NetworkCapabilities wifi1Caps = Mockito.mock(NetworkCapabilities.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
        NetworkCapabilities wifi2Caps = Mockito.mock(NetworkCapabilities.class);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(wifi1);
        java.util.concurrent.atomic.AtomicInteger wifi1CapChecks = new java.util.concurrent.atomic.AtomicInteger(0);

        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
        when(connectivityManager.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
        CountDownLatch flapped = new CountDownLatch(1);
        when(connectivityManager.getNetworkCapabilities(wifi1)).thenAnswer((invocation) -> {
            // First check succeeds (lookup), second check fails (flap right before binding socket).
            if (wifi1CapChecks.getAndIncrement() == 0) {
                return wifi1Caps;
            }
            activeNetwork.set(cellular);
            flapped.countDown();
            return null;
        });
        when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(connectivityManager.getNetworkCapabilities(wifi2)).thenReturn(wifi2Caps);
        when(wifi1Caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
        when(wifi1Caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        when(wifi2Caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
        when(wifi2Caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        Mockito.doAnswer((invocation) -> null)
            .when(wifi2)
            .bindSocket(ArgumentMatchers.any(Socket.class));

        OkHttpDownloadExecutor wifiExecutor = new OkHttpDownloadExecutor(context);
        File destination = new File(tempDir, "wifi-flap.bin");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        AtomicReference<String> error = new AtomicReference<>();

        Thread restorer = new Thread(() -> {
            try {
                flapped.await(5, TimeUnit.SECONDS);
                Thread.sleep(50L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            activeNetwork.set(wifi2);
        });
        restorer.start();

        OkHttpDownloadExecutor.ActiveDownload reservation = wifiExecutor.beginTransfer("wifi-flap");
        assertNotNull(reservation);
        wifiExecutor.start(
            reservation,
            server.url("/wifi-flap").toString(),
            destination,
            new JSObject(),
            "wifi-only",
            1,
            2_000L,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                error.set(errorMessage);
                finished.countDown();
            }
        );

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        restorer.join(2_000L);
        assertEquals("expected Wi-Fi flap between lookup and recheck", 0, flapped.getCount());
        assertTrue("expected flap recovery to succeed, error=" + error.get(), success.get());
        assertEquals(payload.length, destination.length());
        assertEquals(1, server.getRequestCount());
        assertEquals(4, wifiExecutor.availableTransferSlots());
        wifiExecutor.shutdown();
    }

    @Test(timeout = 20_000)
    public void wifiOnlySharedBudgetAcrossRetriesCapsTotalWaitTime() throws Exception {
        byte[] payload = "shared-budget".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse()
                .setBody(new okio.Buffer().write(payload))
                .addHeader("Content-Length", String.valueOf(payload.length))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        );

        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        Network wifi = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
        NetworkCapabilities wifiCaps = Mockito.mock(NetworkCapabilities.class);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(cellular);
        AtomicBoolean wifiUsable = new AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger firstWaitLookups = new java.util.concurrent.atomic.AtomicInteger(0);
        CountDownLatch enteredFirstWait = new CountDownLatch(1);

        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
        when(connectivityManager.getActiveNetwork()).thenAnswer((invocation) -> {
            Network current = activeNetwork.get();
            if (current == cellular && firstWaitLookups.incrementAndGet() >= 2) {
                enteredFirstWait.countDown();
            }
            return current;
        });
        when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(connectivityManager.getNetworkCapabilities(wifi)).thenAnswer((invocation) -> wifiUsable.get() ? wifiCaps : null);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        when(wifiCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
        when(wifiCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        Mockito.doAnswer((invocation) -> null)
            .when(wifi)
            .bindSocket(ArgumentMatchers.any(Socket.class));

        OkHttpDownloadExecutor wifiExecutor = new OkHttpDownloadExecutor(context);
        File destination = new File(tempDir, "wifi-shared-budget.bin");
        CountDownLatch finished = new CountDownLatch(1);
        CountDownLatch retryReset = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(true);
        AtomicReference<String> error = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicLong finishNanos = new java.util.concurrent.atomic.AtomicLong(0L);

        Thread networkFlapper = new Thread(() -> {
            try {
                enteredFirstWait.await(5, TimeUnit.SECONDS);
                Thread.sleep(600L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            activeNetwork.set(wifi);
        });
        networkFlapper.start();

        OkHttpDownloadExecutor.ActiveDownload reservation = wifiExecutor.beginTransfer("wifi-shared-budget");
        assertNotNull(reservation);
        java.util.concurrent.atomic.AtomicLong retryResetNanos = new java.util.concurrent.atomic.AtomicLong(0L);
        wifiExecutor.start(
            reservation,
            server.url("/shared-budget").toString(),
            destination,
            new JSObject(),
            "wifi-only",
            1,
            900L,
            null,
            (id, progress) -> {
                if (progress == 0f && retryReset.getCount() > 0) {
                    wifiUsable.set(false);
                    activeNetwork.set(cellular);
                    retryResetNanos.set(System.nanoTime());
                    retryReset.countDown();
                }
            },
            (id, ok, cancelled, errorMessage) -> {
                finishNanos.set(System.nanoTime());
                success.set(ok);
                error.set(errorMessage);
                finished.countDown();
            }
        );

        assertTrue(retryReset.await(5, TimeUnit.SECONDS));
        assertTrue(finished.await(10, TimeUnit.SECONDS));
        networkFlapper.join(2_000L);
        assertEquals("expected first Wi-Fi wait latch to fire", 0, enteredFirstWait.getCount());
        long elapsedFromRetryResetMs = TimeUnit.NANOSECONDS.toMillis(finishNanos.get() - retryResetNanos.get());
        assertFalse(success.get());
        assertEquals("Wi-Fi required for this download (timed out waiting for Wi-Fi)", error.get());
        // 5000ms retry backoff + ~300ms remaining budget (not a fresh 900ms budget -> >= 5900ms).
        assertTrue(
            "expected retry backoff (~5000ms) + shared remaining budget (~300ms), got " + elapsedFromRetryResetMs + "ms",
            elapsedFromRetryResetMs >= 5_000L && elapsedFromRetryResetMs < 5_650L
        );
        wifiExecutor.shutdown();
    }

    @Test(timeout = 10_000)
    public void wifiOnlyWaitingForWifiWakesPromptlyOnShutdown() throws Exception {
        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);

        java.util.concurrent.atomic.AtomicInteger syncWaitCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        CountDownLatch enteredSyncWait = new CountDownLatch(1);
        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
        when(connectivityManager.getActiveNetwork()).thenAnswer((invocation) -> {
            if (syncWaitCalls.incrementAndGet() >= 2) {
                enteredSyncWait.countDown();
            }
            return cellular;
        });
        when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

        // Synchronous waiter path.
        OkHttpDownloadExecutor syncExecutor = new OkHttpDownloadExecutor(context);
        Field callbackRegisteredField = OkHttpDownloadExecutor.class.getDeclaredField("networkCallbackRegistered");
        callbackRegisteredField.setAccessible(true);
        callbackRegisteredField.setBoolean(syncExecutor, true);

        CountDownLatch syncFinished = new CountDownLatch(1);
        AtomicReference<String> syncError = new AtomicReference<>();
        OkHttpDownloadExecutor.ActiveDownload syncReservation = syncExecutor.beginTransfer("wifi-shutdown-sync");
        assertNotNull(syncReservation);
        Thread syncWorker = new Thread(() ->
            syncExecutor.start(
                syncReservation,
                server.url("/shutdown-sync").toString(),
                new File(tempDir, "shutdown-sync.bin"),
                new JSObject(),
                "wifi-only",
                1,
                10_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    syncError.set(errorMessage);
                    syncFinished.countDown();
                }
            )
        );
        syncWorker.start();
        awaitTimedWaiting(syncWorker, enteredSyncWait);
        long syncShutdownStart = System.nanoTime();
        syncExecutor.shutdown();
        assertTrue(syncFinished.await(5, TimeUnit.SECONDS));
        long syncWakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - syncShutdownStart);
        assertEquals("Download manager is shutting down", syncError.get());
        assertTrue("expected prompt sync shutdown (<500ms), got " + syncWakeMs + "ms", syncWakeMs < 500L);
        assertEquals(4, syncExecutor.availableTransferSlots());
        syncWorker.join(2_000L);

        // Parked waiter path (with resubmitExecutor).
        OkHttpDownloadExecutor parkedExecutor = new OkHttpDownloadExecutor(context);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        CountDownLatch parkedFinished = new CountDownLatch(1);
        AtomicReference<String> parkedError = new AtomicReference<>();
        OkHttpDownloadExecutor.ActiveDownload parkedReservation = parkedExecutor.beginTransfer("wifi-shutdown-parked");
        assertNotNull(parkedReservation);
        parkedExecutor.start(
            parkedReservation,
            server.url("/shutdown-parked").toString(),
            new File(tempDir, "shutdown-parked.bin"),
            new JSObject(),
            "wifi-only",
            1,
            10_000L,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                parkedError.set(errorMessage);
                parkedFinished.countDown();
            },
            pool
        );
        assertEquals(1, parkedExecutor.parkedTransferCount());
        assertEquals(4, parkedExecutor.availableTransferSlots());
        long parkedShutdownStart = System.nanoTime();
        parkedExecutor.shutdown();
        assertTrue(parkedFinished.await(5, TimeUnit.SECONDS));
        long parkedWakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - parkedShutdownStart);
        assertEquals("Download manager is shutting down", parkedError.get());
        assertTrue("expected prompt parked shutdown (<500ms), got " + parkedWakeMs + "ms", parkedWakeMs < 500L);
        assertEquals(0, parkedExecutor.parkedTransferCount());
        assertEquals(4, parkedExecutor.availableTransferSlots());
        pool.shutdownNow();
    }

    @Test(timeout = 10_000)
    public void wifiOnlyResubmittedInvalidUrlReportsErrorThroughCompletionListener() throws Exception {
        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        Network wifi = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
        NetworkCapabilities wifiCaps = Mockito.mock(NetworkCapabilities.class);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(cellular);

        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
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

        OkHttpDownloadExecutor wifiExecutor = new OkHttpDownloadExecutor(context);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(true);
        AtomicBoolean cancelledFlag = new AtomicBoolean(true);
        AtomicReference<String> error = new AtomicReference<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = wifiExecutor.beginTransfer("invalid-resubmitted");
        assertNotNull(reservation);
        wifiExecutor.start(
            reservation,
            "not-a-valid-url",
            new File(tempDir, "invalid-resubmitted.bin"),
            new JSObject(),
            "wifi-only",
            1,
            2_000L,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                success.set(ok);
                cancelledFlag.set(cancelled);
                error.set(errorMessage);
                finished.countDown();
            },
            pool
        );

        assertEquals(1, wifiExecutor.parkedTransferCount());
        Thread.sleep(100L);
        activeNetwork.set(wifi);

        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertFalse(success.get());
        assertFalse(cancelledFlag.get());
        assertNotNull(error.get());
        assertSame(reservation, wifiExecutor.getActive("invalid-resubmitted"));
        assertEquals(OkHttpDownloadExecutor.State.ERROR, reservation.state);
        assertEquals(error.get(), reservation.errorMessage);
        wifiExecutor.clearCompleted(reservation);
        assertNotNull(wifiExecutor.beginTransfer("invalid-resubmitted"));
        assertEquals(0, wifiExecutor.parkedTransferCount());
        assertEquals(4, wifiExecutor.availableTransferSlots());
        pool.shutdownNow();
        wifiExecutor.shutdown();
    }

    @Test(timeout = 10_000)
    public void manyParkedWifiTransfersShareSinglePollAndStopCleanly() throws Exception {
        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
        java.util.concurrent.atomic.AtomicInteger activeNetworkCalls = new java.util.concurrent.atomic.AtomicInteger(0);

        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
        when(connectivityManager.getActiveNetwork()).thenAnswer((invocation) -> {
            activeNetworkCalls.incrementAndGet();
            return cellular;
        });
        when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

        OkHttpDownloadExecutor wifiExecutor = new OkHttpDownloadExecutor(context);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        int count = 20;
        CountDownLatch cancelledLatch = new CountDownLatch(count);

        for (int i = 0; i < count; i++) {
            String taskId = "shared-poll-" + i;
            OkHttpDownloadExecutor.ActiveDownload reservation = wifiExecutor.beginTransfer(taskId);
            assertNotNull(reservation);
            wifiExecutor.start(
                reservation,
                server.url("/shared-" + i).toString(),
                new File(tempDir, taskId + ".bin"),
                new JSObject(),
                "wifi-only",
                1,
                5_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    if (cancelled) {
                        cancelledLatch.countDown();
                    }
                },
                pool
            );
        }

        assertEquals(count, wifiExecutor.parkedTransferCount());
        assertEquals(4, wifiExecutor.availableTransferSlots());
        assertTrue(wifiExecutor.hasActiveSharedNetworkPollForTests());
        int callsAfterParking = activeNetworkCalls.get();

        Thread.sleep(250L);
        int pollsDuringWait = activeNetworkCalls.get() - callsAfterParking;
        // Single shared poll (50ms interval without callback) makes ~5 checks over 250ms, not 20x5=100+.
        assertTrue("expected shared poll calls (< 25), got " + pollsDuringWait, pollsDuringWait < 25);

        for (int i = 0; i < count; i++) {
            String taskId = "shared-poll-" + i;
            assertTrue(wifiExecutor.cancel(taskId, new File(tempDir, taskId + ".bin")));
        }

        assertTrue(cancelledLatch.await(5, TimeUnit.SECONDS));
        assertEquals(0, wifiExecutor.parkedTransferCount());
        assertFalse(wifiExecutor.hasActiveSharedNetworkPollForTests());
        pool.shutdownNow();
        wifiExecutor.shutdown();
    }

    @Test(timeout = 10_000)
    public void sharedWifiPollAndTimeoutSurviveConnectivityManagerRuntimeException() throws Exception {
        byte[] payload = "cm-recovered".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        // Part 1: transient RuntimeException recovers when ConnectivityManager returns usable Wi-Fi.
        Context recoveringContext = Mockito.mock(Context.class);
        ConnectivityManager recoveringCm = Mockito.mock(ConnectivityManager.class);
        Network wifi = Mockito.mock(Network.class);
        NetworkCapabilities wifiCaps = Mockito.mock(NetworkCapabilities.class);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger(0);
        when(recoveringContext.getApplicationContext()).thenReturn(recoveringContext);
        when(recoveringContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(recoveringCm);
        when(recoveringCm.getActiveNetwork()).thenAnswer((invocation) -> {
            if (calls.incrementAndGet() <= 3) {
                throw new RuntimeException("binder dead");
            }
            return wifi;
        });
        when(recoveringCm.getNetworkCapabilities(wifi)).thenReturn(wifiCaps);
        when(wifiCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
        when(wifiCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        Mockito.doAnswer((invocation) -> null)
            .when(wifi)
            .bindSocket(ArgumentMatchers.any(Socket.class));

        OkHttpDownloadExecutor recoveringExecutor = new OkHttpDownloadExecutor(recoveringContext);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        CountDownLatch recovered = new CountDownLatch(1);
        AtomicBoolean recoverOk = new AtomicBoolean(false);
        OkHttpDownloadExecutor.ActiveDownload recoverRes = recoveringExecutor.beginTransfer("cm-recover");
        assertNotNull(recoverRes);
        recoveringExecutor.start(
            recoverRes,
            server.url("/cm-recover").toString(),
            new File(tempDir, "cm-recover.bin"),
            new JSObject(),
            "wifi-only",
            1,
            3_000L,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                recoverOk.set(ok);
                recovered.countDown();
            },
            pool
        );
        assertTrue(recovered.await(5, TimeUnit.SECONDS));
        assertTrue(recoverOk.get());
        assertEquals(0, recoveringExecutor.parkedTransferCount());
        assertFalse(recoveringExecutor.hasActiveSharedNetworkPollForTests());
        recoveringExecutor.shutdown();

        // Part 2: persistent RuntimeException times out cleanly instead of hanging.
        Context failingContext = Mockito.mock(Context.class);
        ConnectivityManager failingCm = Mockito.mock(ConnectivityManager.class);
        when(failingContext.getApplicationContext()).thenReturn(failingContext);
        when(failingContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(failingCm);
        when(failingCm.getActiveNetwork()).thenThrow(new RuntimeException("binder dead"));

        OkHttpDownloadExecutor failingExecutor = new OkHttpDownloadExecutor(failingContext);
        CountDownLatch timedOut = new CountDownLatch(1);
        AtomicBoolean timeoutOk = new AtomicBoolean(true);
        AtomicReference<String> timeoutError = new AtomicReference<>();
        OkHttpDownloadExecutor.ActiveDownload timeoutRes = failingExecutor.beginTransfer("cm-timeout");
        assertNotNull(timeoutRes);
        failingExecutor.start(
            timeoutRes,
            server.url("/cm-timeout").toString(),
            new File(tempDir, "cm-timeout.bin"),
            new JSObject(),
            "wifi-only",
            1,
            150L,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                timeoutOk.set(ok);
                timeoutError.set(errorMessage);
                timedOut.countDown();
            },
            pool
        );
        assertTrue(timedOut.await(5, TimeUnit.SECONDS));
        assertFalse(timeoutOk.get());
        assertEquals("Wi-Fi required for this download (timed out waiting for Wi-Fi)", timeoutError.get());
        assertEquals(0, failingExecutor.parkedTransferCount());
        assertFalse(failingExecutor.hasActiveSharedNetworkPollForTests());
        failingExecutor.shutdown();
        pool.shutdownNow();
    }

    @Test(timeout = 10_000)
    public void sharedWifiPollSlowsDownWhenNetworkCallbackRegistersLate() throws Exception {
        Context context = Mockito.mock(Context.class);
        ConnectivityManager connectivityManager = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
        when(context.getApplicationContext()).thenReturn(context);
        when(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivityManager);
        when(connectivityManager.getActiveNetwork()).thenReturn(cellular);
        when(connectivityManager.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

        OkHttpDownloadExecutor wifiExecutor = new OkHttpDownloadExecutor(context);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        CountDownLatch cancelledLatch = new CountDownLatch(1);
        OkHttpDownloadExecutor.ActiveDownload reservation = wifiExecutor.beginTransfer("late-callback-poll");
        assertNotNull(reservation);
        wifiExecutor.start(
            reservation,
            server.url("/late-callback").toString(),
            new File(tempDir, "late-callback.bin"),
            new JSObject(),
            "wifi-only",
            1,
            5_000L,
            null,
            (id, progress) -> {},
            (id, ok, cancelled, errorMessage) -> {
                if (cancelled) {
                    cancelledLatch.countDown();
                }
            },
            pool
        );

        assertEquals(50L, wifiExecutor.sharedNetworkPollIntervalMsForTests());
        Field callbackRegisteredField = OkHttpDownloadExecutor.class.getDeclaredField("networkCallbackRegistered");
        callbackRegisteredField.setAccessible(true);
        callbackRegisteredField.setBoolean(wifiExecutor, true);

        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (wifiExecutor.sharedNetworkPollIntervalMsForTests() != 500L && System.nanoTime() < deadlineNanos) {
            Thread.sleep(25L);
        }
        assertEquals(500L, wifiExecutor.sharedNetworkPollIntervalMsForTests());

        assertTrue(wifiExecutor.cancel("late-callback-poll", new File(tempDir, "late-callback.bin")));
        assertTrue(cancelledLatch.await(5, TimeUnit.SECONDS));
        assertEquals(0L, wifiExecutor.sharedNetworkPollIntervalMsForTests());
        pool.shutdownNow();
        wifiExecutor.shutdown();
    }

    @Test(timeout = 10_000)
    public void wifiOnlyMissingNetworkStatePermissionFailsImmediately() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            // Part 1: immediate SecurityException at start (both sync and parked/async callers).
            Context immediateContext = Mockito.mock(Context.class);
            ConnectivityManager immediateCm = Mockito.mock(ConnectivityManager.class);
            when(immediateContext.getApplicationContext()).thenReturn(immediateContext);
            when(immediateContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(immediateCm);
            when(immediateContext.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE)).thenReturn(
                PackageManager.PERMISSION_DENIED
            );
            when(immediateCm.getActiveNetwork()).thenThrow(new SecurityException("Missing android.permission.ACCESS_NETWORK_STATE"));

            OkHttpDownloadExecutor immediateExecutor = new OkHttpDownloadExecutor(immediateContext);
            boolean isWifiSatisfiedThrew = false;
            try {
                immediateExecutor.isWifiSatisfied("wifi-only");
            } catch (SecurityException expected) {
                isWifiSatisfiedThrew = true;
            }
            assertTrue("expected isWifiSatisfied to rethrow SecurityException when permission denied", isWifiSatisfiedThrew);
            for (boolean usePool : new boolean[] { false, true }) {
                String taskId = usePool ? "perm-fail-async" : "perm-fail-sync";
                CountDownLatch finished = new CountDownLatch(1);
                AtomicBoolean okFlag = new AtomicBoolean(true);
                AtomicReference<String> error = new AtomicReference<>();
                OkHttpDownloadExecutor.ActiveDownload res = immediateExecutor.beginTransfer(taskId);
                assertNotNull(res);
                long startNanos = System.nanoTime();
                immediateExecutor.start(
                    res,
                    server.url("/" + taskId).toString(),
                    new File(tempDir, taskId + ".bin"),
                    new JSObject(),
                    "wifi-only",
                    2,
                    5_000L,
                    null,
                    (id, progress) -> {},
                    (id, ok, cancelled, errorMessage) -> {
                        okFlag.set(ok);
                        error.set(errorMessage);
                        finished.countDown();
                    },
                    usePool ? pool : null
                );
                assertTrue(finished.await(5, TimeUnit.SECONDS));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                assertFalse(okFlag.get());
                assertNotNull(error.get());
                assertTrue("expected ACCESS_NETWORK_STATE error, got " + error.get(), error.get().contains("ACCESS_NETWORK_STATE"));
                assertTrue("expected immediate failure (<500ms), got " + elapsedMs + "ms", elapsedMs < 500L);
                assertEquals(0, immediateExecutor.parkedTransferCount());
                assertFalse(immediateExecutor.hasActiveSharedNetworkPollForTests());
                awaitAllTransferSlotsAvailable(immediateExecutor);
            }
            immediateExecutor.shutdown();

            // Part 2: SecurityException thrown during shared poll after transfer has parked.
            Context pollContext = Mockito.mock(Context.class);
            ConnectivityManager pollCm = Mockito.mock(ConnectivityManager.class);
            Network cellular = Mockito.mock(Network.class);
            NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
            java.util.concurrent.atomic.AtomicInteger pollCalls = new java.util.concurrent.atomic.AtomicInteger(0);
            when(pollContext.getApplicationContext()).thenReturn(pollContext);
            when(pollContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(pollCm);
            when(pollContext.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE)).thenReturn(PackageManager.PERMISSION_DENIED);
            when(pollCm.getActiveNetwork()).thenAnswer((invocation) -> {
                if (pollCalls.incrementAndGet() <= 2) {
                    return cellular;
                }
                throw new SecurityException("Missing android.permission.ACCESS_NETWORK_STATE");
            });
            when(pollCm.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
            when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
            when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

            OkHttpDownloadExecutor pollExecutor = new OkHttpDownloadExecutor(pollContext);
            CountDownLatch pollFinished = new CountDownLatch(1);
            AtomicBoolean pollOk = new AtomicBoolean(true);
            AtomicReference<String> pollError = new AtomicReference<>();
            OkHttpDownloadExecutor.ActiveDownload pollRes = pollExecutor.beginTransfer("perm-fail-poll");
            assertNotNull(pollRes);
            long pollStartNanos = System.nanoTime();
            pollExecutor.start(
                pollRes,
                server.url("/perm-fail-poll").toString(),
                new File(tempDir, "perm-fail-poll.bin"),
                new JSObject(),
                "wifi-only",
                2,
                5_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    pollOk.set(ok);
                    pollError.set(errorMessage);
                    pollFinished.countDown();
                },
                pool
            );
            assertTrue(pollFinished.await(5, TimeUnit.SECONDS));
            long pollElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pollStartNanos);
            assertFalse(pollOk.get());
            assertNotNull(pollError.get());
            assertTrue("expected ACCESS_NETWORK_STATE error, got " + pollError.get(), pollError.get().contains("ACCESS_NETWORK_STATE"));
            assertTrue("expected prompt poll failure (<500ms), got " + pollElapsedMs + "ms", pollElapsedMs < 500L);
            assertEquals(0, pollExecutor.parkedTransferCount());
            assertFalse(pollExecutor.hasActiveSharedNetworkPollForTests());
            pollExecutor.shutdown();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void wifiOnlyTransientSecurityExceptionWhenPermissionGrantedRecovers() throws Exception {
        byte[] payload = "recovered-after-platform-security-exception".getBytes(StandardCharsets.UTF_8);
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setResponseCode(200).setBody(new okio.Buffer().write(payload));
                }
            }
        );

        Context grantedContext = Mockito.mock(Context.class);
        ConnectivityManager grantedCm = Mockito.mock(ConnectivityManager.class);
        Network wifi = Mockito.mock(Network.class);
        NetworkCapabilities wifiCaps = Mockito.mock(NetworkCapabilities.class);
        java.util.concurrent.atomic.AtomicInteger activeNetworkCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger capCalls = new java.util.concurrent.atomic.AtomicInteger(0);

        when(grantedContext.getApplicationContext()).thenReturn(grantedContext);
        when(grantedContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(grantedCm);
        when(grantedContext.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE)).thenReturn(PackageManager.PERMISSION_GRANTED);
        when(grantedCm.getActiveNetwork()).thenAnswer((invocation) -> {
            if (activeNetworkCalls.incrementAndGet() <= 3) {
                throw new SecurityException("Package android does not belong to uid");
            }
            return wifi;
        });
        when(grantedCm.getNetworkCapabilities(wifi)).thenAnswer((invocation) -> {
            if (capCalls.incrementAndGet() == 1) {
                throw new SecurityException("Package android does not belong to uid");
            }
            return wifiCaps;
        });
        when(wifiCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
        when(wifiCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        Mockito.doAnswer((invocation) -> null)
            .when(wifi)
            .bindSocket(ArgumentMatchers.any(Socket.class));

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        OkHttpDownloadExecutor grantedExecutor = new OkHttpDownloadExecutor(grantedContext);
        try {
            assertFalse(grantedExecutor.isWifiSatisfied("wifi-only"));

            File destination = new File(tempDir, "granted-sec-exc.bin");
            CountDownLatch finished = new CountDownLatch(1);
            AtomicBoolean okFlag = new AtomicBoolean(false);
            AtomicReference<String> error = new AtomicReference<>();
            OkHttpDownloadExecutor.ActiveDownload res = grantedExecutor.beginTransfer("granted-sec-exc");
            assertNotNull(res);
            grantedExecutor.start(
                res,
                server.url("/granted-sec-exc").toString(),
                destination,
                new JSObject(),
                "wifi-only",
                2,
                5_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    okFlag.set(ok);
                    error.set(errorMessage);
                    finished.countDown();
                },
                pool
            );

            assertTrue(finished.await(5, TimeUnit.SECONDS));
            assertTrue("expected transient SecurityException recovery, error=" + error.get(), okFlag.get());
            assertNull(error.get());
            assertArrayEquals(payload, java.nio.file.Files.readAllBytes(destination.toPath()));
            assertEquals(0, grantedExecutor.parkedTransferCount());
            assertFalse(grantedExecutor.hasActiveSharedNetworkPollForTests());
            awaitAllTransferSlotsAvailable(grantedExecutor);
        } finally {
            grantedExecutor.shutdown();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void anyNetworkOfflineWaitsAndRecoversOnCellularAndDefaultNetwork() throws Exception {
        byte[] payload = "cellular-and-default-recovered".getBytes(StandardCharsets.UTF_8);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(null);
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (activeNetwork.get() == null) {
                        // Return partial body so active.bytesWritten > 0 consumes the single retry (retriesRemaining 1 -> 0).
                        return new MockResponse()
                            .setBody("partial")
                            .addHeader("Content-Length", "1024")
                            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY);
                    }
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(payload))
                        .addHeader("Content-Length", String.valueOf(payload.length));
                }
            }
        );

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            for (String networkOption : new String[] { "cellular", null }) {
                activeNetwork.set(null);
                String taskId = networkOption != null ? "any-net-cellular" : "any-net-default";
                Context netContext = Mockito.mock(Context.class);
                ConnectivityManager cm = Mockito.mock(ConnectivityManager.class);
                Network cellular = Mockito.mock(Network.class);
                NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
                when(netContext.getApplicationContext()).thenReturn(netContext);
                when(netContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(cm);
                when(cm.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
                when(cm.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
                when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
                when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

                OkHttpDownloadExecutor netExecutor = new OkHttpDownloadExecutor(netContext);
                try {
                    File destination = new File(tempDir, taskId + ".bin");
                    CountDownLatch finished = new CountDownLatch(1);
                    AtomicBoolean okFlag = new AtomicBoolean(false);
                    AtomicReference<String> error = new AtomicReference<>();
                    OkHttpDownloadExecutor.ActiveDownload res = netExecutor.beginTransfer(taskId);
                    assertNotNull(res);
                    netExecutor.start(
                        res,
                        server.url("/" + taskId).toString(),
                        destination,
                        new JSObject(),
                        networkOption,
                        2,
                        5_000L,
                        null,
                        (id, progress) -> {},
                        (id, ok, cancelled, errorMessage) -> {
                            okFlag.set(ok);
                            error.set(errorMessage);
                            finished.countDown();
                        },
                        pool
                    );

                    assertEquals(1, netExecutor.parkedTransferCount());
                    assertEquals(4, netExecutor.availableTransferSlots());
                    assertTrue(netExecutor.hasActiveSharedNetworkPollForTests());

                    activeNetwork.set(cellular);
                    assertTrue(finished.await(5, TimeUnit.SECONDS));
                    assertTrue("expected recovery for network=" + networkOption + ", error=" + error.get(), okFlag.get());
                    assertNull(error.get());
                    assertArrayEquals(payload, java.nio.file.Files.readAllBytes(destination.toPath()));
                    assertEquals(0, netExecutor.parkedTransferCount());
                    assertFalse(netExecutor.hasActiveSharedNetworkPollForTests());
                    awaitAllTransferSlotsAvailable(netExecutor);
                } finally {
                    netExecutor.shutdown();
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void anyNetworkOfflineTimesOutWhenSignalNeverReturns() throws Exception {
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
                }
            }
        );
        Context netContext = Mockito.mock(Context.class);
        ConnectivityManager cm = Mockito.mock(ConnectivityManager.class);
        when(netContext.getApplicationContext()).thenReturn(netContext);
        when(netContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(cm);
        when(cm.getActiveNetwork()).thenReturn(null);

        OkHttpDownloadExecutor netExecutor = new OkHttpDownloadExecutor(netContext);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            CountDownLatch finished = new CountDownLatch(1);
            AtomicBoolean okFlag = new AtomicBoolean(true);
            AtomicReference<String> error = new AtomicReference<>();
            OkHttpDownloadExecutor.ActiveDownload res = netExecutor.beginTransfer("any-net-timeout");
            assertNotNull(res);
            netExecutor.start(
                res,
                server.url("/any-net-timeout").toString(),
                new File(tempDir, "any-net-timeout.bin"),
                new JSObject(),
                "cellular",
                2,
                150L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    okFlag.set(ok);
                    error.set(errorMessage);
                    finished.countDown();
                },
                pool
            );

            assertTrue(finished.await(5, TimeUnit.SECONDS));
            assertFalse(okFlag.get());
            assertEquals("No network connection available for this download (timed out waiting for network)", error.get());
            assertEquals(0, netExecutor.parkedTransferCount());
            assertFalse(netExecutor.hasActiveSharedNetworkPollForTests());
            awaitAllTransferSlotsAvailable(netExecutor);
        } finally {
            netExecutor.shutdown();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void mixedWifiOnlyAndCellularParkedWakesOnlyCellularWhenMobileReturns() throws Exception {
        byte[] payload = "mixed-network-ok".getBytes(StandardCharsets.UTF_8);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(null);
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (activeNetwork.get() == null) {
                        // Return partial body so active.bytesWritten > 0 consumes the single retry (retriesRemaining 1 -> 0).
                        return new MockResponse()
                            .setBody("partial")
                            .addHeader("Content-Length", "1024")
                            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY);
                    }
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(payload))
                        .addHeader("Content-Length", String.valueOf(payload.length));
                }
            }
        );

        Context netContext = Mockito.mock(Context.class);
        ConnectivityManager cm = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        Network wifi = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
        NetworkCapabilities wifiCaps = Mockito.mock(NetworkCapabilities.class);
        when(netContext.getApplicationContext()).thenReturn(netContext);
        when(netContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(cm);
        when(cm.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
        when(cm.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(cm.getNetworkCapabilities(wifi)).thenReturn(wifiCaps);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        when(wifiCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true);
        when(wifiCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);
        Mockito.doAnswer((invocation) -> null)
            .when(wifi)
            .bindSocket(ArgumentMatchers.any(Socket.class));

        OkHttpDownloadExecutor netExecutor = new OkHttpDownloadExecutor(netContext);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            CountDownLatch cellDone = new CountDownLatch(1);
            CountDownLatch wifiDone = new CountDownLatch(1);
            AtomicBoolean cellOk = new AtomicBoolean(false);
            AtomicBoolean wifiOk = new AtomicBoolean(false);
            AtomicReference<String> cellError = new AtomicReference<>();
            AtomicReference<String> wifiError = new AtomicReference<>();

            OkHttpDownloadExecutor.ActiveDownload wifiRes = netExecutor.beginTransfer("mixed-wifi");
            OkHttpDownloadExecutor.ActiveDownload cellRes = netExecutor.beginTransfer("mixed-cell");
            assertNotNull(wifiRes);
            assertNotNull(cellRes);

            netExecutor.start(
                wifiRes,
                server.url("/mixed-wifi").toString(),
                new File(tempDir, "mixed-wifi.bin"),
                new JSObject(),
                "wifi-only",
                2,
                5_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    wifiOk.set(ok);
                    wifiError.set(errorMessage);
                    wifiDone.countDown();
                },
                pool
            );
            netExecutor.start(
                cellRes,
                server.url("/mixed-cell").toString(),
                new File(tempDir, "mixed-cell.bin"),
                new JSObject(),
                "cellular",
                2,
                5_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    cellOk.set(ok);
                    cellError.set(errorMessage);
                    cellDone.countDown();
                },
                pool
            );

            assertEquals(2, netExecutor.parkedTransferCount());
            assertTrue(netExecutor.hasActiveSharedNetworkPollForTests());

            activeNetwork.set(cellular);
            assertTrue(cellDone.await(5, TimeUnit.SECONDS));
            assertTrue("expected cellular transfer to succeed, error=" + cellError.get(), cellOk.get());
            assertEquals(1, netExecutor.parkedTransferCount());
            assertTrue(netExecutor.hasActiveSharedNetworkPollForTests());
            assertFalse("wifi-only transfer should stay parked on cellular", wifiDone.await(200, TimeUnit.MILLISECONDS));

            activeNetwork.set(wifi);
            assertTrue(wifiDone.await(5, TimeUnit.SECONDS));
            assertTrue("expected wifi-only transfer to succeed, error=" + wifiError.get(), wifiOk.get());
            assertEquals(0, netExecutor.parkedTransferCount());
            assertFalse(netExecutor.hasActiveSharedNetworkPollForTests());
            awaitAllTransferSlotsAvailable(netExecutor);
        } finally {
            netExecutor.shutdown();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void anyNetworkPermissionDeniedFallsThroughInsteadOfFailing() throws Exception {
        byte[] payload = "fallthrough-ok".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        Context deniedContext = Mockito.mock(Context.class);
        ConnectivityManager deniedCm = Mockito.mock(ConnectivityManager.class);
        when(deniedContext.getApplicationContext()).thenReturn(deniedContext);
        when(deniedContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(deniedCm);
        when(deniedContext.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE)).thenReturn(PackageManager.PERMISSION_DENIED);
        when(deniedCm.getActiveNetwork()).thenThrow(new SecurityException("Missing android.permission.ACCESS_NETWORK_STATE"));

        OkHttpDownloadExecutor netExecutor = new OkHttpDownloadExecutor(deniedContext);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            File destination = new File(tempDir, "any-net-perm-fallthrough.bin");
            CountDownLatch finished = new CountDownLatch(1);
            AtomicBoolean okFlag = new AtomicBoolean(false);
            AtomicReference<String> error = new AtomicReference<>();
            OkHttpDownloadExecutor.ActiveDownload res = netExecutor.beginTransfer("any-net-perm-fallthrough");
            assertNotNull(res);
            netExecutor.start(
                res,
                server.url("/any-net-perm-fallthrough").toString(),
                destination,
                new JSObject(),
                "cellular",
                2,
                5_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    okFlag.set(ok);
                    error.set(errorMessage);
                    finished.countDown();
                },
                pool
            );

            assertTrue(finished.await(5, TimeUnit.SECONDS));
            assertTrue("expected non-wifi-only transfer to fall through, error=" + error.get(), okFlag.get());
            assertNull(error.get());
            assertArrayEquals(payload, java.nio.file.Files.readAllBytes(destination.toPath()));
            assertEquals(0, netExecutor.parkedTransferCount());
            assertFalse(netExecutor.hasActiveSharedNetworkPollForTests());
            awaitAllTransferSlotsAvailable(netExecutor);
        } finally {
            netExecutor.shutdown();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void anyNetworkLoopbackSucceedsWhileOffline() throws Exception {
        byte[] payload = "loopback-offline-ok".getBytes(StandardCharsets.UTF_8);
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(payload))
                        .addHeader("Content-Length", String.valueOf(payload.length));
                }
            }
        );

        Context offlineContext = Mockito.mock(Context.class);
        ConnectivityManager offlineCm = Mockito.mock(ConnectivityManager.class);
        when(offlineContext.getApplicationContext()).thenReturn(offlineContext);
        when(offlineContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(offlineCm);
        when(offlineCm.getActiveNetwork()).thenReturn(null);

        OkHttpDownloadExecutor netExecutor = new OkHttpDownloadExecutor(offlineContext);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            for (String networkOption : new String[] { "cellular", null }) {
                String taskId = networkOption != null ? "loopback-cellular" : "loopback-default";
                File destination = new File(tempDir, taskId + ".bin");
                CountDownLatch finished = new CountDownLatch(1);
                AtomicBoolean okFlag = new AtomicBoolean(false);
                AtomicReference<String> error = new AtomicReference<>();
                OkHttpDownloadExecutor.ActiveDownload res = netExecutor.beginTransfer(taskId);
                assertNotNull(res);
                long startNanos = System.nanoTime();
                netExecutor.start(
                    res,
                    server.url("/" + taskId).toString(),
                    destination,
                    new JSObject(),
                    networkOption,
                    2,
                    5_000L,
                    null,
                    (id, progress) -> {},
                    (id, ok, cancelled, errorMessage) -> {
                        okFlag.set(ok);
                        error.set(errorMessage);
                        finished.countDown();
                    },
                    pool
                );
                assertTrue(finished.await(5, TimeUnit.SECONDS));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                assertTrue("expected offline loopback download to succeed, error=" + error.get(), okFlag.get());
                assertTrue("expected immediate completion (<1000ms), got " + elapsedMs + "ms", elapsedMs < 1_000L);
                assertArrayEquals(payload, java.nio.file.Files.readAllBytes(destination.toPath()));
                assertEquals(0, netExecutor.parkedTransferCount());
                assertFalse(netExecutor.hasActiveSharedNetworkPollForTests());
                awaitAllTransferSlotsAvailable(netExecutor);
            }
        } finally {
            netExecutor.shutdown();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void localFileWriteIoExceptionDoesNotRetryEvenWhenNetworkDropped() throws Exception {
        byte[] payload = "disk-full-test".getBytes(StandardCharsets.UTF_8);
        server.enqueue(
            new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
        );

        Context netContext = Mockito.mock(Context.class);
        ConnectivityManager cm = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(cellular);
        when(netContext.getApplicationContext()).thenReturn(netContext);
        when(netContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(cm);
        when(cm.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
        when(cm.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

        OkHttpDownloadExecutor diskFailExecutor = new OkHttpDownloadExecutor(netContext) {
            @Override
            java.io.OutputStream openTempOutputStream(File tempFile) {
                return new java.io.OutputStream() {
                    @Override
                    public void write(int b) throws java.io.IOException {
                        activeNetwork.set(null);
                        throw new java.io.IOException("No space left on device");
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws java.io.IOException {
                        activeNetwork.set(null);
                        throw new java.io.IOException("No space left on device");
                    }
                };
            }
        };
        try {
            CountDownLatch finished = new CountDownLatch(1);
            AtomicBoolean okFlag = new AtomicBoolean(true);
            AtomicReference<String> error = new AtomicReference<>();
            OkHttpDownloadExecutor.ActiveDownload res = diskFailExecutor.beginTransfer("disk-full");
            assertNotNull(res);
            diskFailExecutor.start(
                res,
                server.url("/disk-full").toString(),
                new File(tempDir, "disk-full.bin"),
                new JSObject(),
                "cellular",
                2,
                5_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    okFlag.set(ok);
                    error.set(errorMessage);
                    finished.countDown();
                }
            );
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            assertFalse(okFlag.get());
            assertEquals("No space left on device", error.get());
            assertEquals(1, server.getRequestCount());
            assertEquals(0, diskFailExecutor.parkedTransferCount());
            assertFalse(diskFailExecutor.hasActiveSharedNetworkPollForTests());
            awaitAllTransferSlotsAvailable(diskFailExecutor);
        } finally {
            diskFailExecutor.shutdown();
        }
    }

    @Test(timeout = 10_000)
    public void anyNetworkPermissionRevokedWhileParkedFallsThroughAndSucceeds() throws Exception {
        byte[] payload = "revoked-mid-wait-ok".getBytes(StandardCharsets.UTF_8);
        java.util.concurrent.atomic.AtomicInteger permissionState = new java.util.concurrent.atomic.AtomicInteger(
            PackageManager.PERMISSION_GRANTED
        );
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger(0);
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (attempts.getAndIncrement() == 0) {
                        return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
                    }
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(payload))
                        .addHeader("Content-Length", String.valueOf(payload.length));
                }
            }
        );

        Context netContext = Mockito.mock(Context.class);
        ConnectivityManager cm = Mockito.mock(ConnectivityManager.class);
        when(netContext.getApplicationContext()).thenReturn(netContext);
        when(netContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(cm);
        when(netContext.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE)).thenAnswer((invocation) -> permissionState.get());
        when(cm.getActiveNetwork()).thenAnswer((invocation) -> {
            if (permissionState.get() == PackageManager.PERMISSION_DENIED) {
                throw new SecurityException("Missing android.permission.ACCESS_NETWORK_STATE");
            }
            return null;
        });

        OkHttpDownloadExecutor netExecutor = new OkHttpDownloadExecutor(netContext);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            File destination = new File(tempDir, "revoked-mid-wait.bin");
            CountDownLatch finished = new CountDownLatch(1);
            AtomicBoolean okFlag = new AtomicBoolean(false);
            AtomicReference<String> error = new AtomicReference<>();
            OkHttpDownloadExecutor.ActiveDownload res = netExecutor.beginTransfer("revoked-mid-wait");
            assertNotNull(res);
            netExecutor.start(
                res,
                server.url("/revoked-mid-wait").toString(),
                destination,
                new JSObject(),
                "cellular",
                2,
                5_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    okFlag.set(ok);
                    error.set(errorMessage);
                    finished.countDown();
                },
                pool
            );

            assertEquals(1, netExecutor.parkedTransferCount());
            permissionState.set(PackageManager.PERMISSION_DENIED);

            assertTrue(finished.await(5, TimeUnit.SECONDS));
            assertTrue("expected revoked-permission cellular transfer to succeed, error=" + error.get(), okFlag.get());
            assertNull(error.get());
            assertArrayEquals(payload, java.nio.file.Files.readAllBytes(destination.toPath()));
            assertEquals(0, netExecutor.parkedTransferCount());
            assertFalse(netExecutor.hasActiveSharedNetworkPollForTests());
            awaitAllTransferSlotsAvailable(netExecutor);
        } finally {
            netExecutor.shutdown();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 15_000)
    public void anyNetworkDroppedWhileQueuedForTransferSlotReparksWithoutConsumingExtraRetry() throws Exception {
        byte[] payload = "slot-drop-ok".getBytes(StandardCharsets.UTF_8);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(null);
        CountDownLatch holdersAtServer = new CountDownLatch(4);
        CountDownLatch releaseHolders = new CountDownLatch(1);
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path != null && path.startsWith("/hold-")) {
                        holdersAtServer.countDown();
                        try {
                            releaseHolders.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return new MockResponse()
                            .setBody(new okio.Buffer().write(payload))
                            .addHeader("Content-Length", String.valueOf(payload.length));
                    }
                    if (activeNetwork.get() == null) {
                        // Return partial body so active.bytesWritten > 0 consumes the single retry (retriesRemaining 1 -> 0).
                        return new MockResponse()
                            .setBody("partial")
                            .addHeader("Content-Length", "1024")
                            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY);
                    }
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(payload))
                        .addHeader("Content-Length", String.valueOf(payload.length));
                }
            }
        );

        Context netContext = Mockito.mock(Context.class);
        ConnectivityManager cm = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        NetworkCapabilities cellularCaps = Mockito.mock(NetworkCapabilities.class);
        when(netContext.getApplicationContext()).thenReturn(netContext);
        when(netContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(cm);
        when(cm.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
        when(cm.getNetworkCapabilities(cellular)).thenReturn(cellularCaps);
        when(cellularCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(cellularCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

        OkHttpDownloadExecutor netExecutor = new OkHttpDownloadExecutor(netContext);
        java.util.concurrent.ExecutorService holderPool = java.util.concurrent.Executors.newFixedThreadPool(4);
        java.util.concurrent.ExecutorService targetPool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            File destination = new File(tempDir, "slot-drop.bin");
            CountDownLatch targetDone = new CountDownLatch(1);
            AtomicBoolean targetOk = new AtomicBoolean(false);
            AtomicReference<String> targetError = new AtomicReference<>();
            OkHttpDownloadExecutor.ActiveDownload targetRes = netExecutor.beginTransfer("slot-drop-target");
            assertNotNull(targetRes);

            // Attempt 0 fails offline (retriesRemaining 1 -> 0) and parks.
            netExecutor.start(
                targetRes,
                server.url("/slot-drop").toString(),
                destination,
                new JSObject(),
                "cellular",
                1,
                5_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    targetOk.set(ok);
                    targetError.set(errorMessage);
                    targetDone.countDown();
                },
                targetPool
            );
            assertEquals(1, netExecutor.parkedTransferCount());

            // Fill all 4 transfer slots with blocking transfers.
            CountDownLatch holdersDone = new CountDownLatch(4);
            for (int i = 0; i < 4; i++) {
                final int idx = i;
                holderPool.execute(() -> {
                    OkHttpDownloadExecutor.ActiveDownload holdRes = netExecutor.beginTransfer("hold-" + idx);
                    netExecutor.start(
                        holdRes,
                        server.url("/hold-" + idx).toString(),
                        new File(tempDir, "hold-" + idx + ".bin"),
                        new JSObject(),
                        "cellular",
                        0,
                        0L,
                        null,
                        (id, progress) -> {},
                        (id, ok, cancelled, errorMessage) -> holdersDone.countDown()
                    );
                });
            }
            assertTrue(holdersAtServer.await(5, TimeUnit.SECONDS));
            assertEquals(0, netExecutor.availableTransferSlots());

            // Track the target worker thread so we know when it blocks on transferSlots.acquire().
            AtomicReference<Thread> targetWorkerRef = new AtomicReference<>();
            targetPool.submit(() -> targetWorkerRef.set(Thread.currentThread())).get(2, TimeUnit.SECONDS);

            // Restore cellular so target wakes and blocks waiting for a transfer slot.
            activeNetwork.set(cellular);
            long waitBlockedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (netExecutor.parkedTransferCount() != 0 && System.nanoTime() < waitBlockedDeadline) {
                Thread.sleep(10L);
            }
            assertEquals(0, netExecutor.parkedTransferCount());
            long waitAcquireDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!isBlockedOnTransferSlot(targetWorkerRef.get()) && System.nanoTime() < waitAcquireDeadline) {
                Thread.sleep(10L);
            }
            assertTrue("target must block in transferSlots.acquire()", isBlockedOnTransferSlot(targetWorkerRef.get()));

            // Drop cellular while target is queued for a slot, then release the 4 holders.
            activeNetwork.set(null);
            releaseHolders.countDown();
            assertTrue(holdersDone.await(5, TimeUnit.SECONDS));

            // Target must re-park instead of failing with retriesRemaining == 0.
            long reparkDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (netExecutor.parkedTransferCount() != 1 && System.nanoTime() < reparkDeadline) {
                Thread.sleep(10L);
            }
            assertEquals(1, netExecutor.parkedTransferCount());
            assertEquals(1, targetDone.getCount());

            activeNetwork.set(cellular);
            assertTrue(targetDone.await(5, TimeUnit.SECONDS));
            assertTrue("expected target to succeed after slot-queue drop, error=" + targetError.get(), targetOk.get());
            assertNull(targetError.get());
            assertArrayEquals(payload, java.nio.file.Files.readAllBytes(destination.toPath()));
            assertEquals(0, netExecutor.parkedTransferCount());
            assertFalse(netExecutor.hasActiveSharedNetworkPollForTests());
            awaitAllTransferSlotsAvailable(netExecutor);
        } finally {
            releaseHolders.countDown();
            netExecutor.shutdown();
            holderPool.shutdownNow();
            targetPool.shutdownNow();
        }
    }

    @Test(timeout = 20_000)
    public void anyNetworkLostDuringRetryDelayWaitsAndRecoversWithSingleRetry() throws Exception {
        byte[] payload = "retry-delay-drop-recovered".getBytes(StandardCharsets.UTF_8);
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger(0);
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (attempts.getAndIncrement() == 0) {
                        return new MockResponse()
                            .setBody("partial")
                            .addHeader("Content-Length", "1024")
                            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY);
                    }
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(payload))
                        .addHeader("Content-Length", String.valueOf(payload.length));
                }
            }
        );

        Context netContext = Mockito.mock(Context.class);
        ConnectivityManager cm = Mockito.mock(ConnectivityManager.class);
        Network cellular1 = Mockito.mock(Network.class);
        Network cellular2 = Mockito.mock(Network.class);
        NetworkCapabilities caps = Mockito.mock(NetworkCapabilities.class);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(cellular1);
        when(netContext.getApplicationContext()).thenReturn(netContext);
        when(netContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(cm);
        when(cm.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
        when(cm.getNetworkCapabilities(cellular1)).thenReturn(caps);
        when(cm.getNetworkCapabilities(cellular2)).thenReturn(caps);
        when(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

        OkHttpDownloadExecutor netExecutor = new OkHttpDownloadExecutor(netContext);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            File destination = new File(tempDir, "retry-delay-loss.bin");
            CountDownLatch finished = new CountDownLatch(1);
            CountDownLatch droppedDuringBackoff = new CountDownLatch(1);
            AtomicBoolean okFlag = new AtomicBoolean(false);
            AtomicReference<String> error = new AtomicReference<>();
            OkHttpDownloadExecutor.ActiveDownload res = netExecutor.beginTransfer("retry-delay-loss");
            assertNotNull(res);
            netExecutor.start(
                res,
                server.url("/retry-delay-loss").toString(),
                destination,
                new JSObject(),
                "cellular",
                1,
                5_000L,
                null,
                (id, progress) -> {
                    if (progress == 0f && droppedDuringBackoff.getCount() > 0) {
                        // Simulate network loss during the 5s retry delay.
                        activeNetwork.set(null);
                        droppedDuringBackoff.countDown();
                    }
                },
                (id, ok, cancelled, errorMessage) -> {
                    okFlag.set(ok);
                    error.set(errorMessage);
                    finished.countDown();
                },
                pool
            );

            assertTrue(droppedDuringBackoff.await(5, TimeUnit.SECONDS));
            // Wait until the 5s retry delay elapses and the transfer parks waiting for network instead of failing offline.
            long parkDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!netExecutor.hasActiveSharedNetworkPollForTests() && System.nanoTime() < parkDeadline) {
                Thread.sleep(25L);
            }
            assertTrue(netExecutor.hasActiveSharedNetworkPollForTests());
            assertEquals(1, netExecutor.parkedTransferCount());
            assertEquals(1, finished.getCount());

            activeNetwork.set(cellular2);
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            assertTrue("expected recovery after retry-delay drop, error=" + error.get(), okFlag.get());
            assertNull(error.get());
            assertEquals(2, server.getRequestCount());
            assertArrayEquals(payload, java.nio.file.Files.readAllBytes(destination.toPath()));
            assertEquals(0, netExecutor.parkedTransferCount());
            assertFalse(netExecutor.hasActiveSharedNetworkPollForTests());
            awaitAllTransferSlotsAvailable(netExecutor);
        } finally {
            netExecutor.shutdown();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 20_000)
    public void anyNetworkStartingOfflinePreservesRetryForFirstOnlineAttemptDrop() throws Exception {
        byte[] payload = "offline-start-retry-preserved".getBytes(StandardCharsets.UTF_8);
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger(0);
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    int attempt = attempts.getAndIncrement();
                    if (attempt == 0) {
                        return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
                    }
                    if (attempt == 1) {
                        return new MockResponse()
                            .setBody("partial")
                            .addHeader("Content-Length", "1024")
                            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY);
                    }
                    return new MockResponse()
                        .setBody(new okio.Buffer().write(payload))
                        .addHeader("Content-Length", String.valueOf(payload.length));
                }
            }
        );

        Context netContext = Mockito.mock(Context.class);
        ConnectivityManager cm = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        NetworkCapabilities caps = Mockito.mock(NetworkCapabilities.class);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(null);
        when(netContext.getApplicationContext()).thenReturn(netContext);
        when(netContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(cm);
        when(cm.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
        when(cm.getNetworkCapabilities(cellular)).thenReturn(caps);
        when(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

        OkHttpDownloadExecutor netExecutor = new OkHttpDownloadExecutor(netContext);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            File destination = new File(tempDir, "offline-start-retry.bin");
            CountDownLatch finished = new CountDownLatch(1);
            AtomicBoolean okFlag = new AtomicBoolean(false);
            AtomicReference<String> error = new AtomicReference<>();
            OkHttpDownloadExecutor.ActiveDownload res = netExecutor.beginTransfer("offline-start-retry");
            assertNotNull(res);
            netExecutor.start(
                res,
                server.url("/offline-start-retry").toString(),
                destination,
                new JSObject(),
                "cellular",
                1,
                5_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    okFlag.set(ok);
                    error.set(errorMessage);
                    finished.countDown();
                },
                pool
            );

            assertEquals(1, netExecutor.parkedTransferCount());
            activeNetwork.set(cellular);

            assertTrue(finished.await(12, TimeUnit.SECONDS));
            assertTrue("expected retry preserved after offline start, error=" + error.get(), okFlag.get());
            assertNull(error.get());
            assertEquals(3, server.getRequestCount());
            assertArrayEquals(payload, java.nio.file.Files.readAllBytes(destination.toPath()));
            assertEquals(0, netExecutor.parkedTransferCount());
            assertFalse(netExecutor.hasActiveSharedNetworkPollForTests());
            awaitAllTransferSlotsAvailable(netExecutor);
        } finally {
            netExecutor.shutdown();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 10_000)
    public void anyNetworkInitialOfflineFreeWaitAppliesOnlyOnce() throws Exception {
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger(0);
        AtomicReference<Network> activeNetwork = new AtomicReference<>(null);
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    attempts.incrementAndGet();
                    activeNetwork.set(null);
                    return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
                }
            }
        );

        Context netContext = Mockito.mock(Context.class);
        ConnectivityManager cm = Mockito.mock(ConnectivityManager.class);
        Network cellular = Mockito.mock(Network.class);
        NetworkCapabilities caps = Mockito.mock(NetworkCapabilities.class);
        when(netContext.getApplicationContext()).thenReturn(netContext);
        when(netContext.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(cm);
        when(cm.getActiveNetwork()).thenAnswer((invocation) -> activeNetwork.get());
        when(cm.getNetworkCapabilities(cellular)).thenReturn(caps);
        when(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(false);
        when(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true);

        OkHttpDownloadExecutor netExecutor = new OkHttpDownloadExecutor(netContext);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            CountDownLatch finished = new CountDownLatch(1);
            AtomicBoolean okFlag = new AtomicBoolean(true);
            AtomicReference<String> error = new AtomicReference<>();
            OkHttpDownloadExecutor.ActiveDownload res = netExecutor.beginTransfer("offline-free-once");
            assertNotNull(res);
            netExecutor.start(
                res,
                server.url("/offline-free-once").toString(),
                new File(tempDir, "offline-free-once.bin"),
                new JSObject(),
                "cellular",
                1,
                60_000L,
                null,
                (id, progress) -> {},
                (id, ok, cancelled, errorMessage) -> {
                    okFlag.set(ok);
                    error.set(errorMessage);
                    finished.countDown();
                },
                pool
            );

            // Attempt 0 failed offline and parked using the single free offline wait.
            assertEquals(1, attempts.get());
            assertEquals(1, netExecutor.parkedTransferCount());
            assertEquals(1, finished.getCount());

            // Attempt 1 fails offline, consumes the 1 retry, and parks again.
            activeNetwork.set(cellular);
            long secondParkDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((attempts.get() < 2 || netExecutor.parkedTransferCount() != 1) && System.nanoTime() < secondParkDeadline) {
                Thread.sleep(20L);
            }
            assertEquals(2, attempts.get());
            assertEquals(1, netExecutor.parkedTransferCount());
            assertEquals(1, finished.getCount());

            // Attempt 2 fails offline with 0 retries left and no second free wait: must fail promptly.
            long failStartNanos = System.nanoTime();
            activeNetwork.set(cellular);
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            long failElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - failStartNanos);
            assertFalse(okFlag.get());
            assertNotNull(error.get());
            assertFalse(
                "expected connection failure, not network wait timeout: " + error.get(),
                error.get().contains("timed out waiting for network")
            );
            assertTrue("expected prompt failure without waiting (<1000ms), got " + failElapsedMs + "ms", failElapsedMs < 1_000L);
            assertEquals(3, server.getRequestCount());
            assertEquals(0, netExecutor.parkedTransferCount());
            assertFalse(netExecutor.hasActiveSharedNetworkPollForTests());
            awaitAllTransferSlotsAvailable(netExecutor);
        } finally {
            netExecutor.shutdown();
            pool.shutdownNow();
        }
    }

    private void installOutcomeDispatcher(byte[] payload, int successCount, int http500Count) {
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path == null) {
                        return new MockResponse().setResponseCode(404);
                    }
                    if ("/cancel-path-0".equals(path)) {
                        slowRequestReceived.countDown();
                        return new MockResponse()
                            .setBody(new okio.Buffer().write(payload))
                            .addHeader("Content-Length", String.valueOf(payload.length))
                            .setBodyDelay(3, TimeUnit.SECONDS);
                    }
                    if (path.startsWith("/outcome-")) {
                        int index = Integer.parseInt(path.substring("/outcome-".length()));
                        if (index < successCount) {
                            return new MockResponse()
                                .setBody(new okio.Buffer().write(payload))
                                .addHeader("Content-Length", String.valueOf(payload.length));
                        }
                        if (index < successCount + http500Count) {
                            return new MockResponse().setResponseCode(500);
                        }
                    }
                    return new MockResponse().setResponseCode(404);
                }
            }
        );
    }

    private void installMixedDispatcher(byte[] payload) {
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path == null) {
                        return new MockResponse().setResponseCode(404);
                    }
                    switch (path) {
                        case "/mixed-0":
                        case "/mixed-1":
                            return new MockResponse()
                                .setBody(new okio.Buffer().write(payload))
                                .addHeader("Content-Length", String.valueOf(payload.length));
                        case "/mixed-2":
                        case "/mixed-3":
                            return new MockResponse().setResponseCode(500);
                        case "/mixed-4":
                            slowRequestReceived.countDown();
                            return new MockResponse()
                                .setBody(new okio.Buffer().write(payload))
                                .addHeader("Content-Length", String.valueOf(payload.length))
                                .setBodyDelay(3, TimeUnit.SECONDS);
                        default:
                            return new MockResponse().setResponseCode(404);
                    }
                }
            }
        );
    }

    private void installSaturationDispatcher(byte[] payload, CountDownLatch slowTransfersHoldingSlots) {
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    if (path == null) {
                        return new MockResponse().setResponseCode(404);
                    }
                    if (path.matches("/sat-[0-3]")) {
                        slowTransfersHoldingSlots.countDown();
                        return new MockResponse()
                            .setBody(new okio.Buffer().write(payload))
                            .addHeader("Content-Length", String.valueOf(payload.length))
                            .setBodyDelay(8, TimeUnit.SECONDS);
                    }
                    if ("/sat-4".equals(path)) {
                        return new MockResponse()
                            .setBody(new okio.Buffer().write(payload))
                            .addHeader("Content-Length", String.valueOf(payload.length));
                    }
                    return new MockResponse().setResponseCode(404);
                }
            }
        );
    }
}
