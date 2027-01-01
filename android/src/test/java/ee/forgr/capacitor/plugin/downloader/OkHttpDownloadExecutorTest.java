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

import android.content.Context;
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
import java.nio.file.Files;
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
        tempDir = new File(System.getProperty("java.io.tmpdir"), "okhttp-download-test");
        tempDir.mkdirs();
    }

    @After
    public void tearDown() throws Exception {
        server.shutdown();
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
    public void retriesHttp408WithBackoffAndSucceeds() throws Exception {
        byte[] payload = "recovered-408".getBytes(StandardCharsets.UTF_8);
        List<Long> backoffsWithRetryAfter = new ArrayList<>();
        OkHttpDownloadExecutor retryAfterExecutor = createFastRetryExecutor(backoffsWithRetryAfter);
        File testDir = Files.createTempDirectory(tempDir.toPath(), "retry-408-header-").toFile();
        try {
            server.enqueue(new MockResponse().setResponseCode(408).addHeader("Retry-After", "1"));
            server.enqueue(
                new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
            );

            File destination = new File(testDir, "file.bin");
            List<Float> progressSamples = Collections.synchronizedList(new ArrayList<>());
            TransferResult result = runTransfer(
                retryAfterExecutor,
                "retry-408-header",
                server.url("/retry-408-header").toString(),
                destination,
                1,
                progressSamples
            );

            assertTrue(result.success);
            assertFalse(result.cancelled);
            assertNull(result.errorMessage);
            assertEquals(2, server.getRequestCount());
            assertEquals(Collections.singletonList(5_000L), backoffsWithRetryAfter);
            assertTrue("expected progress reset to 0f", progressSamples.contains(0f));
            assertArrayEquals(payload, Files.readAllBytes(destination.toPath()));
            assertNoTempFiles(testDir);
            assertEquals(4, retryAfterExecutor.availableTransferSlots());
        } finally {
            deleteRecursively(testDir);
        }

        // Without Retry-After, OkHttp internally retries a single 408 before surfacing the second 408 to the executor.
        int requestsBefore = server.getRequestCount();
        List<Long> backoffsNoHeader = new ArrayList<>();
        OkHttpDownloadExecutor noHeaderExecutor = createFastRetryExecutor(backoffsNoHeader);
        File noHeaderDir = Files.createTempDirectory(tempDir.toPath(), "retry-408-plain-").toFile();
        try {
            server.enqueue(new MockResponse().setResponseCode(408));
            server.enqueue(new MockResponse().setResponseCode(408));
            server.enqueue(
                new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
            );

            File destination = new File(noHeaderDir, "file.bin");
            List<Float> progressSamples = Collections.synchronizedList(new ArrayList<>());
            TransferResult result = runTransfer(
                noHeaderExecutor,
                "retry-408-plain",
                server.url("/retry-408-plain").toString(),
                destination,
                1,
                progressSamples
            );

            assertTrue(result.success);
            assertFalse(result.cancelled);
            assertNull(result.errorMessage);
            assertEquals(3, server.getRequestCount() - requestsBefore);
            assertEquals(Collections.singletonList(5_000L), backoffsNoHeader);
            assertTrue("expected progress reset to 0f", progressSamples.contains(0f));
            assertArrayEquals(payload, Files.readAllBytes(destination.toPath()));
            assertNoTempFiles(noHeaderDir);
            assertEquals(4, noHeaderExecutor.availableTransferSlots());
        } finally {
            deleteRecursively(noHeaderDir);
        }
    }

    @Test(timeout = 10_000)
    public void internalFollowUpsAreSeparateFromPluginRetryBudget() throws Exception {
        File dir = Files.createTempDirectory(tempDir.toPath(), "follow-ups-").toFile();
        try {
            for (int status : new int[] { 408, 503 }) {
                for (int retries : new int[] { 0, 1 }) {
                    int before = server.getRequestCount();
                    List<Long> backoffs = new ArrayList<>();
                    OkHttpDownloadExecutor target = createFastRetryExecutor(backoffs);
                    for (int i = 0; i < 2; i++) {
                        MockResponse response = new MockResponse().setResponseCode(status);
                        if (status == 503) {
                            response.addHeader("Retry-After", "0");
                        }
                        server.enqueue(response);
                    }
                    if (retries == 1) {
                        server.enqueue(new MockResponse().setBody("ok"));
                    }
                    File destination = new File(dir, "follow-up-" + status + "-" + retries);
                    TransferResult result = runTransfer(
                        target,
                        "follow-up",
                        server.url("/").toString(),
                        destination,
                        retries,
                        new ArrayList<>()
                    );

                    assertEquals(2 + retries, server.getRequestCount() - before);
                    assertEquals(retries == 1, result.success);
                    assertEquals(retries == 1 ? null : "HTTP " + status, result.errorMessage);
                    assertEquals(retries == 1 ? Collections.singletonList(5_000L) : Collections.emptyList(), backoffs);
                    assertEquals(retries == 1, destination.exists());
                }
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test(timeout = 10_000)
    public void retriesHttp429WithBackoffAndSucceeds() throws Exception {
        byte[] payload = "recovered-429".getBytes(StandardCharsets.UTF_8);
        List<Long> backoffs = new ArrayList<>();
        OkHttpDownloadExecutor fastExecutor = createFastRetryExecutor(backoffs);
        File testDir = Files.createTempDirectory(tempDir.toPath(), "retry-429-").toFile();
        try {
            server.enqueue(new MockResponse().setResponseCode(429).setBody("slow down"));
            server.enqueue(new MockResponse().setResponseCode(429).setBody("still limited"));
            server.enqueue(
                new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
            );

            File destination = new File(testDir, "file.bin");
            List<Float> progressSamples = Collections.synchronizedList(new ArrayList<>());
            TransferResult result = runTransfer(
                fastExecutor,
                "retry-429",
                server.url("/retry-429").toString(),
                destination,
                2,
                progressSamples
            );

            assertTrue(result.success);
            assertFalse(result.cancelled);
            assertNull(result.errorMessage);
            assertEquals(3, server.getRequestCount());
            assertEquals(Arrays.asList(5_000L, 10_000L), backoffs);
            assertEquals(2, Collections.frequency(progressSamples, 0f));
            assertArrayEquals(payload, Files.readAllBytes(destination.toPath()));
            assertNoTempFiles(testDir);
            assertEquals(4, fastExecutor.availableTransferSlots());
        } finally {
            deleteRecursively(testDir);
        }
    }

    @Test(timeout = 10_000)
    public void retriesHttp5xxWithBackoffAndSucceeds() throws Exception {
        byte[] payload = "recovered-5xx".getBytes(StandardCharsets.UTF_8);
        List<Long> backoffs = new ArrayList<>();
        OkHttpDownloadExecutor fastExecutor = createFastRetryExecutor(backoffs);
        File testDir = Files.createTempDirectory(tempDir.toPath(), "retry-5xx-").toFile();
        try {
            server.enqueue(new MockResponse().setResponseCode(500));
            server.enqueue(new MockResponse().setResponseCode(502));
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(
                new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
            );

            File destination = new File(testDir, "file.bin");
            List<Float> progressSamples = Collections.synchronizedList(new ArrayList<>());
            TransferResult result = runTransfer(
                fastExecutor,
                "retry-5xx",
                server.url("/retry-5xx").toString(),
                destination,
                3,
                progressSamples
            );

            assertTrue(result.success);
            assertFalse(result.cancelled);
            assertNull(result.errorMessage);
            assertEquals(4, server.getRequestCount());
            assertEquals(Arrays.asList(5_000L, 10_000L, 15_000L), backoffs);
            assertEquals(3, Collections.frequency(progressSamples, 0f));
            assertArrayEquals(payload, Files.readAllBytes(destination.toPath()));
            assertNoTempFiles(testDir);
            assertEquals(4, fastExecutor.availableTransferSlots());
        } finally {
            deleteRecursively(testDir);
        }
    }

    @Test(timeout = 10_000)
    public void exhaustsRetriesOnRetryableHttpStatusesAndPreservesExistingDestination() throws Exception {
        byte[] preexisting = "keep-existing".getBytes(StandardCharsets.UTF_8);
        int[][] cases = { { 503, 503, 504 }, { 429, 429, 429 }, { 408, 408, 408 } };
        for (int[] statuses : cases) {
            int expectedFinalStatus = statuses[statuses.length - 1];
            int requestsBefore = server.getRequestCount();
            List<Long> backoffs = new ArrayList<>();
            OkHttpDownloadExecutor fastExecutor = createFastRetryExecutor(backoffs);
            File testDir = Files.createTempDirectory(tempDir.toPath(), "exhaust-" + expectedFinalStatus + "-").toFile();
            try {
                for (int status : statuses) {
                    MockResponse response = new MockResponse().setResponseCode(status);
                    if (status == 408) {
                        response.addHeader("Retry-After", "1");
                    }
                    server.enqueue(response);
                }

                File destination = new File(testDir, "existing.bin");
                Files.write(destination.toPath(), preexisting);
                TransferResult result = runTransfer(
                    fastExecutor,
                    "exhaust-" + expectedFinalStatus,
                    server.url("/exhaust-" + expectedFinalStatus).toString(),
                    destination,
                    2,
                    new ArrayList<>()
                );

                assertFalse(result.success);
                assertFalse(result.cancelled);
                assertEquals("HTTP " + expectedFinalStatus, result.errorMessage);
                assertEquals(statuses.length, server.getRequestCount() - requestsBefore);
                assertEquals(Arrays.asList(5_000L, 10_000L), backoffs);
                assertArrayEquals(preexisting, Files.readAllBytes(destination.toPath()));
                assertNoTempFiles(testDir);
                assertEquals(4, fastExecutor.availableTransferSlots());
            } finally {
                deleteRecursively(testDir);
            }
        }
    }

    @Test(timeout = 10_000)
    public void failsImmediatelyWithoutRetryingNonRetryable4xx() throws Exception {
        byte[] trailingPayload = "must-not-fetch".getBytes(StandardCharsets.UTF_8);
        int[] statuses = { 400, 401, 403, 404 };
        for (int status : statuses) {
            int requestsBefore = server.getRequestCount();
            List<Long> backoffs = new ArrayList<>();
            OkHttpDownloadExecutor fastExecutor = createFastRetryExecutor(backoffs);
            File testDir = Files.createTempDirectory(tempDir.toPath(), "fail-" + status + "-").toFile();
            try {
                server.enqueue(new MockResponse().setResponseCode(status));
                server.enqueue(
                    new MockResponse()
                        .setBody(new okio.Buffer().write(trailingPayload))
                        .addHeader("Content-Length", String.valueOf(trailingPayload.length))
                );

                File destination = new File(testDir, "file.bin");
                TransferResult result = runTransfer(
                    fastExecutor,
                    "fail-" + status,
                    server.url("/fail-" + status).toString(),
                    destination,
                    3,
                    new ArrayList<>()
                );

                assertFalse(result.success);
                assertFalse(result.cancelled);
                assertEquals("HTTP " + status, result.errorMessage);
                assertEquals(1, server.getRequestCount() - requestsBefore);
                assertTrue("expected no backoff sleep for status " + status, backoffs.isEmpty());
                assertFalse(destination.exists());
                assertNoTempFiles(testDir);
                assertEquals(4, fastExecutor.availableTransferSlots());
                // Drain the unused trailing 200 response so the next status case starts with a clean queue.
                server.takeRequest(1, TimeUnit.SECONDS);
                OkHttpClient drainClient = new OkHttpClient();
                try (Response ignored = drainClient.newCall(new Request.Builder().url(server.url("/drain")).build()).execute()) {
                    assertEquals(200, ignored.code());
                }
                server.takeRequest(1, TimeUnit.SECONDS);
            } finally {
                deleteRecursively(testDir);
            }
        }
    }

    @Test(timeout = 10_000)
    public void closesRetryableErrorResponseBodyBeforeBackoffAndReusesConnection() throws Exception {
        byte[] errorBody = "temporary-unavailable".getBytes(StandardCharsets.UTF_8);
        byte[] payload = "reused-connection".getBytes(StandardCharsets.UTF_8);
        AtomicInteger idleConnectionsDuringBackoff = new AtomicInteger(-1);
        AtomicReference<OkHttpDownloadExecutor> executorRef = new AtomicReference<>();
        OkHttpDownloadExecutor fastExecutor = createTestExecutor((millis) -> {
            if (idleConnectionsDuringBackoff.get() == -1) {
                try {
                    Field field = OkHttpDownloadExecutor.class.getDeclaredField("defaultClient");
                    field.setAccessible(true);
                    OkHttpClient client = (OkHttpClient) field.get(executorRef.get());
                    idleConnectionsDuringBackoff.set(client.connectionPool().idleConnectionCount());
                } catch (ReflectiveOperationException reflectionError) {
                    throw new RuntimeException(reflectionError);
                }
            }
        });
        executorRef.set(fastExecutor);

        File testDir = Files.createTempDirectory(tempDir.toPath(), "close-body-").toFile();
        try {
            server.enqueue(
                new MockResponse()
                    .setResponseCode(503)
                    .setBody(new okio.Buffer().write(errorBody))
                    .addHeader("Content-Length", String.valueOf(errorBody.length))
            );
            server.enqueue(
                new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
            );

            File destination = new File(testDir, "file.bin");
            TransferResult result = runTransfer(
                fastExecutor,
                "close-body",
                server.url("/close-body").toString(),
                destination,
                1,
                new ArrayList<>()
            );

            assertTrue(result.success);
            assertTrue(
                "expected pooled idle connection before backoff sleep, got " + idleConnectionsDuringBackoff.get(),
                idleConnectionsDuringBackoff.get() >= 1
            );
            RecordedRequest first = server.takeRequest(5, TimeUnit.SECONDS);
            RecordedRequest second = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(first);
            assertNotNull(second);
            assertEquals(0, first.getSequenceNumber());
            assertTrue("expected keep-alive reuse, got sequence " + second.getSequenceNumber(), second.getSequenceNumber() >= 1);
            assertArrayEquals(payload, Files.readAllBytes(destination.toPath()));
            assertNoTempFiles(testDir);
            assertEquals(4, fastExecutor.availableTransferSlots());
        } finally {
            deleteRecursively(testDir);
        }
    }

    @Test(timeout = 10_000)
    public void cancelDuringRetryableHttpStatusBackoffStopsWithoutRetrying() throws Exception {
        byte[] payload = "must-not-retry".getBytes(StandardCharsets.UTF_8);
        CountDownLatch enteredBackoff = new CountDownLatch(1);
        CountDownLatch allowSleepToProceed = new CountDownLatch(1);
        OkHttpDownloadExecutor fastExecutor = createTestExecutor((millis) -> {
            enteredBackoff.countDown();
            allowSleepToProceed.await(5, TimeUnit.SECONDS);
        });
        File testDir = Files.createTempDirectory(tempDir.toPath(), "cancel-backoff-").toFile();
        Thread worker = null;
        try {
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(
                new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
            );

            String taskId = "cancel-backoff";
            File destination = new File(testDir, "file.bin");
            CountDownLatch finished = new CountDownLatch(1);
            AtomicBoolean success = new AtomicBoolean(true);
            AtomicBoolean cancelled = new AtomicBoolean(false);
            OkHttpDownloadExecutor.ActiveDownload reservation = fastExecutor.beginTransfer(taskId);
            assertNotNull(reservation);

            worker = new Thread(() ->
                fastExecutor.start(
                    reservation,
                    server.url("/cancel-backoff").toString(),
                    destination,
                    new JSObject(),
                    "cellular",
                    2,
                    null,
                    (id, progress) -> {},
                    (id, ok, cancelledFlag, errorMessage) -> {
                        success.set(ok);
                        cancelled.set(cancelledFlag);
                        finished.countDown();
                    }
                )
            );
            worker.start();

            assertTrue(enteredBackoff.await(5, TimeUnit.SECONDS));
            assertTrue(fastExecutor.cancel(taskId, destination));
            allowSleepToProceed.countDown();

            assertTrue(finished.await(5, TimeUnit.SECONDS));
            worker.join(5_000L);
            assertFalse("worker thread should have terminated", worker.isAlive());
            assertFalse(success.get());
            assertTrue(cancelled.get());
            assertEquals(1, server.getRequestCount());
            assertNoTempFiles(testDir);
            assertEquals(4, fastExecutor.availableTransferSlots());
        } finally {
            allowSleepToProceed.countDown();
            if (worker != null) {
                worker.join(5_000L);
            }
            deleteRecursively(testDir);
        }
    }

    @Test(timeout = 10_000)
    public void mixedRetryableHttpStatusAndConnectionFailureShareRetryBudget() throws Exception {
        byte[] payload = "mixed-recovery".getBytes(StandardCharsets.UTF_8);
        List<Long> backoffs = new ArrayList<>();
        OkHttpDownloadExecutor fastExecutor = createFastRetryExecutor(backoffs);
        File testDir = Files.createTempDirectory(tempDir.toPath(), "mixed-retry-").toFile();
        try {
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(
                new MockResponse()
                    .setBody(new okio.Buffer().write(payload))
                    .addHeader("Content-Length", String.valueOf(payload.length))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            );
            server.enqueue(
                new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
            );

            File destination = new File(testDir, "file.bin");
            TransferResult result = runTransfer(
                fastExecutor,
                "mixed-retry",
                server.url("/mixed-retry").toString(),
                destination,
                2,
                new ArrayList<>()
            );

            assertTrue(result.success);
            assertFalse(result.cancelled);
            assertNull(result.errorMessage);
            assertEquals(3, server.getRequestCount());
            assertEquals(Arrays.asList(5_000L, 10_000L), backoffs);
            assertArrayEquals(payload, Files.readAllBytes(destination.toPath()));
            assertNoTempFiles(testDir);
            assertEquals(4, fastExecutor.availableTransferSlots());
        } finally {
            deleteRecursively(testDir);
        }
    }

    @Test(timeout = 10_000)
    public void httpRetryExhaustsBudgetBeforeConnectionFailure() throws Exception {
        List<Long> backoffs = new ArrayList<>();
        OkHttpDownloadExecutor target = createFastRetryExecutor(backoffs);
        File dir = Files.createTempDirectory(tempDir.toPath(), "mixed-exhaustion-").toFile();
        try {
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(new MockResponse().setBody("truncated-response").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));
            server.enqueue(new MockResponse().setBody("unexpected recovery"));
            File destination = new File(dir, "file.bin");
            Files.writeString(destination.toPath(), "original");

            TransferResult result = runTransfer(target, "mixed-exhaustion", server.url("/").toString(), destination, 1, new ArrayList<>());

            assertFalse(result.success);
            assertFalse(result.cancelled);
            assertNotNull(result.errorMessage);
            assertEquals(2, server.getRequestCount());
            assertEquals(Collections.singletonList(5_000L), backoffs);
            assertEquals("original", Files.readString(destination.toPath()));
            assertNoTempFiles(dir);
            assertEquals(4, target.availableTransferSlots());
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test(timeout = 10_000)
    public void failedTempDeletionStopsHttpAndConnectionRetries() throws Exception {
        for (boolean connectionFailure : new boolean[] { false, true }) {
            File dir = Files.createTempDirectory(tempDir.toPath(), "failed-delete-").toFile();
            try {
                Context context = Mockito.mock(Context.class);
                when(context.getApplicationContext()).thenReturn(context);
                AtomicInteger attempts = new AtomicInteger();
                OkHttpClient client = new OkHttpClient.Builder()
                    .addInterceptor((chain) -> {
                        attempts.incrementAndGet();
                        File[] files = dir.listFiles((parent, name) -> name.endsWith(".capgo-download"));
                        assertNotNull(files);
                        assertEquals(1, files.length);
                        // A nonempty directory makes delete() fail even when tests run as root.
                        assertTrue(files[0].delete());
                        assertTrue(files[0].mkdir());
                        assertTrue(new File(files[0], "child").createNewFile());
                        if (connectionFailure) {
                            throw new EOFException();
                        }
                        return chain.proceed(chain.request());
                    })
                    .build();
                if (!connectionFailure) {
                    server.enqueue(new MockResponse().setResponseCode(503));
                }
                OkHttpDownloadExecutor target = new OkHttpDownloadExecutor(context, client, System::nanoTime, (millis) -> {
                    throw new AssertionError("Unexpected backoff after failed cleanup");
                });
                File destination = new File(dir, "file.bin");
                Files.writeString(destination.toPath(), "original");
                TransferResult result = runTransfer(target, "cleanup", server.url("/").toString(), destination, 1, new ArrayList<>());

                assertFalse(result.success);
                assertFalse(result.cancelled);
                assertEquals("Could not delete temporary download file", result.errorMessage);
                assertEquals(1, attempts.get());
                assertTrue(target.getActive("cleanup").tempFile.exists());
                assertEquals("original", Files.readString(destination.toPath()));
                assertEquals(4, target.availableTransferSlots());
            } finally {
                deleteRecursively(dir);
            }
        }
    }

    @Test(timeout = 20_000)
    public void retriesHttp503WithDefaultConstructorBackoff() throws Exception {
        byte[] payload = "real-backoff".getBytes(StandardCharsets.UTF_8);
        File testDir = Files.createTempDirectory(tempDir.toPath(), "default-backoff-").toFile();
        try {
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(
                new MockResponse().setBody(new okio.Buffer().write(payload)).addHeader("Content-Length", String.valueOf(payload.length))
            );

            File destination = new File(testDir, "file.bin");
            long startMs = System.currentTimeMillis();
            TransferResult result = runTransfer(
                executor,
                "default-backoff",
                server.url("/default-backoff").toString(),
                destination,
                1,
                new ArrayList<>()
            );
            long elapsedMs = System.currentTimeMillis() - startMs;

            assertTrue(result.success);
            assertEquals(2, server.getRequestCount());
            assertTrue("expected >= 4500ms backoff elapsed, got " + elapsedMs + "ms", elapsedMs >= 4_500L);
            assertArrayEquals(payload, Files.readAllBytes(destination.toPath()));
            assertNoTempFiles(testDir);
            assertEquals(4, executor.availableTransferSlots());
        } finally {
            deleteRecursively(testDir);
        }
    }

    private OkHttpDownloadExecutor createTestExecutor(OkHttpDownloadExecutor.RetrySleeper sleeper) {
        Context context = Mockito.mock(Context.class);
        Mockito.when(context.getApplicationContext()).thenReturn(context);
        return new OkHttpDownloadExecutor(context, sleeper);
    }

    private OkHttpDownloadExecutor createFastRetryExecutor(List<Long> backoffTotals) {
        final int[] lastRequestCount = { -1 };
        return createTestExecutor((millis) -> {
            int requestCount = server.getRequestCount();
            synchronized (backoffTotals) {
                if (backoffTotals.isEmpty() || requestCount != lastRequestCount[0]) {
                    lastRequestCount[0] = requestCount;
                    backoffTotals.add(millis);
                } else {
                    int lastIndex = backoffTotals.size() - 1;
                    backoffTotals.set(lastIndex, backoffTotals.get(lastIndex) + millis);
                }
            }
        });
    }

    private TransferResult runTransfer(
        OkHttpDownloadExecutor targetExecutor,
        String taskId,
        String url,
        File destination,
        int retries,
        List<Float> progressSamples
    ) throws InterruptedException {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicReference<String> errorMessage = new AtomicReference<>();

        OkHttpDownloadExecutor.ActiveDownload reservation = targetExecutor.beginTransfer(taskId);
        assertNotNull(reservation);
        targetExecutor.start(
            reservation,
            url,
            destination,
            new JSObject(),
            "cellular",
            retries,
            null,
            (id, progress) -> progressSamples.add(progress),
            (id, ok, cancelledFlag, error) -> {
                success.set(ok);
                cancelled.set(cancelledFlag);
                errorMessage.set(error);
                finished.countDown();
            }
        );

        assertTrue(finished.await(15, TimeUnit.SECONDS));
        return new TransferResult(success.get(), cancelled.get(), errorMessage.get());
    }

    private static void assertNoTempFiles(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            assertFalse("leftover temp file: " + file.getName(), file.getName().endsWith(".capgo-download"));
        }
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

    private static final class TransferResult {

        final boolean success;
        final boolean cancelled;
        final String errorMessage;

        TransferResult(boolean success, boolean cancelled, String errorMessage) {
            this.success = success;
            this.cancelled = cancelled;
            this.errorMessage = errorMessage;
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
