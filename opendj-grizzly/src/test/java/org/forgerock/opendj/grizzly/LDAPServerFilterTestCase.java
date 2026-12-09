/*
 * The contents of this file are subject to the terms of the Common Development and
 * Distribution License (the License). You may not use this file except in compliance with the
 * License.
 *
 * You can obtain a copy of the License at legal/CDDLv1.0.txt. See the License for the
 * specific language governing permission and limitations under the License.
 *
 * When distributing Covered Software, include this CDDL Header Notice in each file and include
 * the License file at legal/CDDLv1.0.txt. If applicable, add the following below the CDDL
 * Header, with the fields enclosed by brackets [] replaced by your own identifying
 * information: "Portions copyright [year] [name of copyright owner]".
 *
 * Copyright 2026 3A Systems, LLC.
 */
package org.forgerock.opendj.grizzly;

import static com.forgerock.reactive.RxJavaStreams.streamFrom;
import static javax.net.ssl.SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;
import static org.forgerock.opendj.ldap.responses.Responses.newGenericExtendedResult;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.testng.Assert.*;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Date;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.security.auth.x500.X500Principal;

import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jcajce.provider.BouncyCastleFipsProvider;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.forgerock.opendj.io.ASN1;
import org.forgerock.opendj.io.ASN1Reader;
import org.forgerock.opendj.ldap.DecodeOptions;
import org.forgerock.opendj.ldap.LDAPClientContext;
import org.forgerock.opendj.ldap.LDAPClientContextEventListener;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.SSLContextBuilder;
import org.forgerock.opendj.ldap.SdkTestCase;
import org.forgerock.opendj.ldap.TrustManagers;
import org.forgerock.opendj.ldap.requests.UnbindRequest;
import org.forgerock.util.Options;
import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.IOEvent;
import org.glassfish.grizzly.filterchain.BaseFilter;
import org.glassfish.grizzly.filterchain.FilterChain;
import org.glassfish.grizzly.filterchain.FilterChainBuilder;
import org.glassfish.grizzly.filterchain.FilterChainContext;
import org.glassfish.grizzly.filterchain.NextAction;
import org.glassfish.grizzly.filterchain.TransportFilter;
import org.glassfish.grizzly.nio.transport.TCPNIOTransport;
import org.glassfish.grizzly.nio.transport.TCPNIOTransportBuilder;
import org.glassfish.grizzly.ssl.SSLBaseFilter;
import org.glassfish.grizzly.ssl.SSLFilter;
import org.glassfish.grizzly.ssl.SSLUtils;
import org.glassfish.grizzly.threadpool.ThreadPoolConfig;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Tests disconnect notifications across the TLS handshake boundary. */
@SuppressWarnings("javadoc")
public class LDAPServerFilterTestCase extends SdkTestCase {
    private static final int TIMEOUT_MS = 10000;
    private static final String REASON = "first request timed out";
    // LDAP message 1, StartTLS request with OID 1.3.6.1.4.1.1466.20037.
    private static final byte[] START_TLS = {
        0x30, 0x1d, 0x02, 0x01, 0x01, 0x77, 0x18, (byte) 0x80, 0x16,
        0x31, 0x2e, 0x33, 0x2e, 0x36, 0x2e, 0x31, 0x2e, 0x34, 0x2e, 0x31,
        0x2e, 0x31, 0x34, 0x36, 0x36, 0x2e, 0x32, 0x30, 0x30, 0x33, 0x37 };

    private SSLContext serverTLS;
    private SSLContext clientTLS;

    @BeforeClass
    public void createTLSContexts() throws Exception {
        final BouncyCastleFipsProvider provider = new BouncyCastleFipsProvider();
        final KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        final KeyPair keys = generator.generateKeyPair();
        final X500Principal subject = new X500Principal("CN=localhost");
        final Instant now = Instant.now();
        final X509Certificate certificate = new JcaX509CertificateConverter().setProvider(provider).getCertificate(
                new JcaX509v3CertificateBuilder(subject, BigInteger.ONE, Date.from(now.minusSeconds(60)),
                        Date.from(now.plusSeconds(3600)), subject, keys.getPublic()).build(
                        new JcaContentSignerBuilder("SHA256WithRSA").setProvider(provider).build(keys.getPrivate())));
        final char[] password = "test-only".toCharArray();
        final KeyStore keysStore = KeyStore.getInstance("JKS");
        keysStore.load(null, null);
        keysStore.setKeyEntry("server", keys.getPrivate(), password, new X509Certificate[] { certificate });
        final KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keysStore, password);
        serverTLS = new SSLContextBuilder().setKeyManager(managers.getKeyManagers()[0]).getSSLContext();
        clientTLS = new SSLContextBuilder().setTrustManager(TrustManagers.trustAll()).getSSLContext();
    }

    @DataProvider
    public Object[][] tlsModes() {
        return new Object[][] { { false }, { true } };
    }

    @Test(dataProvider = "tlsModes")
    public void disconnectBeforeHandshakeClosesWithoutWriting(boolean startTLS) throws Exception {
        try (Endpoint server = new Endpoint(true, startTLS); Socket client = server.connect()) {
            server.awaitAccept();
            if (startTLS) {
                requestStartTLS(client);
            }
            // NOT_HANDSHAKING also describes a new engine which has never handshaken.
            assertEquals(server.engine.getHandshakeStatus(), javax.net.ssl.SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
            server.rejectApplicationWrites = true;
            server.context.disconnect(ResultCode.UNAVAILABLE, REASON);
            assertEquals(client.getInputStream().read(), -1);
            assertEquals(server.rejectedWrites.get(), 0, "disconnect tried to write before TLS was ready");
            server.assertDisconnectedOnce();
        }
    }

    @Test(dataProvider = "tlsModes")
    public void disconnectDuringHandshakeClosesWithoutWriting(boolean startTLS) throws Exception {
        try (Endpoint server = new Endpoint(true, startTLS); Socket client = server.connect()) {
            server.awaitAccept();
            if (startTLS) {
                requestStartTLS(client);
            }
            final SSLEngine clientEngine = clientTLS.createSSLEngine();
            clientEngine.setUseClientMode(true);
            clientEngine.beginHandshake();
            final ByteBuffer hello = ByteBuffer.allocate(clientEngine.getSession().getPacketBufferSize());
            clientEngine.wrap(ByteBuffer.allocate(0), hello);
            client.getOutputStream().write(hello.array(), 0, hello.position());
            // Receiving server handshake bytes proves the client hello reached TLS, but we never send Finished.
            assertTrue(client.getInputStream().read() >= 0);
            server.rejectApplicationWrites = true;
            server.context.disconnect(ResultCode.UNAVAILABLE, REASON);
            while (client.getInputStream().read() != -1) {
                // Drain the server's handshake flight before the EOF.
            }
            assertEquals(server.rejectedWrites.get(), 0, "disconnect wrote application data during the handshake");
            server.assertDisconnectedOnce();
        }
    }

    @Test(dataProvider = "tlsModes")
    public void disconnectAfterHandshakeSendsNoticeWithoutAnLDAPRequest(boolean startTLS) throws Exception {
        try (Endpoint server = new Endpoint(true, startTLS); Socket plain = server.connect()) {
            server.awaitAccept();
            if (startTLS) {
                requestStartTLS(plain);
            }
            try (SSLSocket client = (SSLSocket) clientTLS.getSocketFactory().createSocket(
                    plain, "localhost", plain.getPort(), false)) {
                client.setSoTimeout(TIMEOUT_MS);
                client.startHandshake();
                assertTrue(server.handshaken.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
                server.context.disconnect(ResultCode.UNAVAILABLE, REASON);
                assertResponse(client, 0, 52, true);
                assertEquals(client.getInputStream().read(), -1);
                server.assertDisconnectedOnce();
            }
        }
    }

    @Test
    public void disconnectWithoutTLSSendsNotice() throws Exception {
        try (Endpoint server = new Endpoint(false, false); Socket client = server.connect()) {
            server.awaitAccept();
            server.context.disconnect(ResultCode.UNAVAILABLE, REASON);
            assertResponse(client, 0, 52, true);
            assertEquals(client.getInputStream().read(), -1);
            server.assertDisconnectedOnce();
        }
    }

    @Test
    public void disconnectListenerCanInstallTLSFromAnotherThread() throws Exception {
        final ExecutorService thread = Executors.newSingleThreadExecutor();
        try (Endpoint server = new Endpoint(false, false); Socket client = server.connect()) {
            server.awaitAccept();
            server.rejectApplicationWrites = true;
            server.onDisconnect = () -> {
                final Future<Boolean> tls = thread.submit(() -> server.context.enableTLS(server.engine, true));
                try {
                    assertTrue(tls.get(TIMEOUT_MS, TimeUnit.MILLISECONDS), "listener could not install TLS");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                } catch (ExecutionException | TimeoutException e) {
                    throw new AssertionError("listener could not complete TLS installation", e);
                }
            };
            server.context.disconnect(ResultCode.UNAVAILABLE, REASON);
            assertEquals(client.getInputStream().read(), -1);
            assertEquals(server.rejectedWrites.get(), 0, "disconnect wrote after the listener installed TLS");
            server.assertDisconnectedOnce();
        } finally {
            thread.shutdownNow();
            assertTrue(thread.awaitTermination(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        }
    }

    @Test
    public void enableTLSWaitsForDisconnectNoticeSubmission() throws Exception {
        final ExecutorService threads = Executors.newFixedThreadPool(2);
        final CountDownLatch release = new CountDownLatch(1);
        try (Endpoint server = new Endpoint(false, false); Socket client = server.connect()) {
            server.awaitAccept();
            final CountDownLatch writing = new CountDownLatch(1);
            final AtomicReference<Thread> disconnectThread = new AtomicReference<>();
            final AtomicReference<Thread> tlsThread = new AtomicReference<>();
            server.beforeApplicationWrite = () -> {
                disconnectThread.set(Thread.currentThread());
                writing.countDown();
                try {
                    assertTrue(release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            };
            final Future<?> disconnect = threads.submit(() -> server.context.disconnect(ResultCode.UNAVAILABLE, REASON));
            try {
                assertTrue(writing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
                final Future<Boolean> tls = threads.submit(() -> {
                    tlsThread.set(Thread.currentThread());
                    return server.context.enableTLS(server.engine, true);
                });
                // Observe actual monitor contention, not merely a task which has not been scheduled yet.
                final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
                for (;;) {
                    assertFalse(tls.isDone(), "enableTLS installed TLS during disconnect notice submission");
                    final Thread thread = tlsThread.get();
                    final ThreadInfo info = thread == null ? null
                            : ManagementFactory.getThreadMXBean().getThreadInfo(thread.getId());
                    if (info != null && info.getThreadState() == Thread.State.BLOCKED
                            && info.getLockOwnerId() == disconnectThread.get().getId()) {
                        break;
                    }
                    assertTrue(System.nanoTime() < deadline, "enableTLS did not contend with disconnect");
                    Thread.sleep(10);
                }
                release.countDown();
                disconnect.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                tls.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } finally {
                release.countDown();
            }
            assertResponse(client, 0, 52, true);
            assertEquals(client.getInputStream().read(), -1);
            server.assertDisconnectedOnce();
        } finally {
            release.countDown();
            threads.shutdownNow();
            assertTrue(threads.awaitTermination(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        }
    }

    @Test
    public void disconnectDuringRenegotiationClosesWithoutWriting() throws Exception {
        try (Endpoint server = new Endpoint(true, false); Socket client = server.connect()) {
            server.awaitAccept();
            final SSLEngine engine = clientTLS.createSSLEngine("localhost", client.getPort());
            engine.setUseClientMode(true);
            engine.setEnabledProtocols(new String[] { "TLSv1.2" });
            engine.beginHandshake();
            completeHandshake(engine, client);
            assertTrue(server.handshaken.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
            engine.beginHandshake();
            final ByteBuffer hello = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
            engine.wrap(ByteBuffer.allocate(0), hello);
            client.getOutputStream().write(hello.array(), 0, hello.position());
            // The server's flight proves that onStart ran after the first onComplete.
            assertTrue(client.getInputStream().read() >= 0);
            server.rejectApplicationWrites = true;
            server.context.disconnect(ResultCode.UNAVAILABLE, REASON);
            while (client.getInputStream().read() != -1) {
                // Drain the unfinished handshake before EOF.
            }
            assertEquals(server.rejectedWrites.get(), 0, "disconnect wrote during renegotiation");
            server.assertDisconnectedOnce();
        }
    }

    @Test
    public void disconnectAfterHandshakeFailureClosesWithoutWriting() throws Exception {
        try (Endpoint server = new Endpoint(true, false); Socket client = server.connect()) {
            server.awaitAccept();
            final SSLEngine engine = clientTLS.createSSLEngine("localhost", client.getPort());
            engine.setUseClientMode(true);
            engine.setEnabledProtocols(new String[] { "TLSv1.2" });
            engine.beginHandshake();
            completeHandshake(engine, client);
            assertTrue(server.handshaken.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
            server.disconnectOnHandshakeFailure();
            engine.beginHandshake();
            final ByteBuffer hello = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
            engine.wrap(ByteBuffer.allocate(0), hello);
            client.getOutputStream().write(hello.array(), 0, hello.position());
            assertTrue(client.getInputStream().read() >= 0);
            server.rejectApplicationWrites = true;
            // Invalid ciphertext during renegotiation forces a real TLS failure after a successful handshake.
            client.getOutputStream().write(new byte[] { 22, 3, 3, 0, 4, (byte) 255, 0, 0, 0 });
            while (client.getInputStream().read() != -1) {
                // A TLS alert may precede EOF, but no LDAP application write may occur.
            }
            assertTrue(server.failed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
            assertEquals(server.rejectedWrites.get(), 0, "disconnect wrote after handshake failure");
            server.assertDisconnectedOnce();
        }
    }

    @Test
    public void disconnectHonorsHandshakeFailureDuringStatusCheck() throws Exception {
        try (Endpoint server = new Endpoint(true, false); Socket plain = server.connect();
                SSLSocket client = (SSLSocket) clientTLS.getSocketFactory().createSocket(
                        plain, "localhost", plain.getPort(), false)) {
            server.awaitAccept();
            client.setSoTimeout(TIMEOUT_MS);
            client.startHandshake();
            assertTrue(server.handshaken.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
            server.failHandshakeWhenStatusIsRead();
            server.rejectApplicationWrites = true;

            server.context.disconnect(ResultCode.UNAVAILABLE, REASON);

            assertEquals(server.failed.getCount(), 0L, "the status read did not trigger the failure callback");
            assertEquals(server.rejectedWrites.get(), 0, "disconnect wrote despite the published handshake failure");
            assertEquals(client.getInputStream().read(), -1);
            server.assertDisconnectedOnce();
        }
    }

    @Test
    public void disconnectBeforeStartTLSSuccessClosesWithoutWriting() throws Exception {
        try (Endpoint server = new Endpoint(true, true); Socket client = server.connect()) {
            server.awaitAccept();
            server.disconnectBeforeStartTLSResponse = true;
            client.getOutputStream().write(START_TLS);
            assertEquals(client.getInputStream().read(), -1);
            assertEquals(server.rejectedWrites.get(), 0, "disconnect wrote before StartTLS SUCCESS");
            server.assertDisconnectedOnce();
        }
    }

    @Test
    public void disconnectAfterWriteSideKeyUpdateSendsNotice() throws Exception {
        try (Endpoint server = new Endpoint(true, false); Socket client = server.connect()) {
            server.awaitAccept();
            final SSLEngine engine = clientTLS.createSSLEngine("localhost", client.getPort());
            engine.setUseClientMode(true);
            engine.setEnabledProtocols(new String[] { "TLSv1.3" });
            engine.beginHandshake();
            final ByteBuffer pending = completeHandshake(engine, client);
            assertTrue(server.handshaken.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
            // Force the write-side completion before any peer response can drive the read side.
            server.connection.disableIOEvent(IOEvent.READ);
            server.engine.beginHandshake();
            assertEquals(server.engine.getHandshakeStatus(), SSLEngineResult.HandshakeStatus.NEED_WRAP);
            server.context.sendUnsolicitedNotification(newGenericExtendedResult(ResultCode.SUCCESS))
                    .subscribe(() -> { }, error -> { });
            assertEquals(server.engine.getHandshakeStatus(), SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
            server.context.disconnect(ResultCode.UNAVAILABLE, REASON);

            // Collect through EOF before processing KeyUpdate. SSLSocket would automatically reply while
            // reading the notice, risking a TCP reset with unread data on the closing server connection.
            final byte[] received = client.getInputStream().readAllBytes();
            final ByteBuffer netIn = ByteBuffer.allocate(pending.remaining() + received.length);
            netIn.put(pending).put(received).flip();
            final ByteBuffer appIn = ByteBuffer.allocate(engine.getSession().getApplicationBufferSize());
            final ByteBuffer netOut = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
            boolean keyUpdateReply = false;
            while (netIn.hasRemaining()) {
                final SSLEngineResult result = engine.unwrap(netIn, appIn);
                assertEquals(result.getStatus(), SSLEngineResult.Status.OK);
                assertTrue(result.bytesConsumed() > 0, "TLS record was not consumed");
                for (Runnable task = engine.getDelegatedTask(); task != null; task = engine.getDelegatedTask()) {
                    task.run();
                }
                if (engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                    netOut.clear();
                    final SSLEngineResult reply = engine.wrap(ByteBuffer.allocate(0), netOut);
                    assertEquals(reply.getStatus(), SSLEngineResult.Status.OK);
                    assertTrue(reply.bytesProduced() > 0, "KeyUpdate reply was not produced");
                    // Advance the client keys locally; never send this reply to the already closed server.
                    keyUpdateReply = true;
                }
            }
            assertTrue(keyUpdateReply, "the client did not process the server's KeyUpdate request");
            assertTrue(appIn.position() > 0, "disconnect notice missing after KeyUpdate");
            appIn.flip();
            final byte[] response = new byte[appIn.remaining()];
            appIn.get(response);
            final ASN1Reader reader = ASN1.getReader(response);
            assertResponse(reader, 0, 52, true);
            assertFalse(reader.hasNextElement(), "unexpected data after the disconnect notice");
            server.assertDisconnectedOnce();
        }
    }

    private static ByteBuffer completeHandshake(SSLEngine engine, Socket socket) throws Exception {
        final ByteBuffer netIn = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
        final ByteBuffer netOut = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
        final ByteBuffer appIn = ByteBuffer.allocate(engine.getSession().getApplicationBufferSize());
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        for (;;) {
            assertTrue(System.nanoTime() < deadline, "TLS handshake did not finish");
            switch (engine.getHandshakeStatus()) {
            case NEED_WRAP:
                netOut.clear();
                assertEquals(engine.wrap(ByteBuffer.allocate(0), netOut).getStatus(), SSLEngineResult.Status.OK);
                socket.getOutputStream().write(netOut.array(), 0, netOut.position());
                break;
            case NEED_UNWRAP:
                netIn.flip();
                final SSLEngineResult result = engine.unwrap(netIn, appIn);
                netIn.compact();
                if (result.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                    assertTrue(netIn.hasRemaining(), "TLS packet exceeded the input buffer");
                    final int read = socket.getInputStream().read(netIn.array(), netIn.position(), netIn.remaining());
                    assertTrue(read >= 0, "EOF during the handshake");
                    netIn.position(netIn.position() + read);
                } else {
                    assertEquals(result.getStatus(), SSLEngineResult.Status.OK);
                }
                break;
            case NEED_TASK:
                for (Runnable task = engine.getDelegatedTask(); task != null; task = engine.getDelegatedTask()) {
                    task.run();
                }
                break;
            case NOT_HANDSHAKING:
            case FINISHED:
                // Preserve records read alongside Finished, such as TLS 1.3 session tickets.
                return netIn.flip();
            default:
                fail("Unexpected TLS handshake state: " + engine.getHandshakeStatus());
            }
        }
    }

    private static void requestStartTLS(Socket client) throws Exception {
        client.getOutputStream().write(START_TLS);
        assertResponse(client, 1, 0, false);
    }

    private static void assertResponse(Socket client, int id, int result, boolean notice) throws Exception {
        assertResponse(ASN1.getReader(client.getInputStream()), id, result, notice);
    }

    private static void assertResponse(ASN1Reader reader, int id, int result, boolean notice) throws Exception {
        reader.readStartSequence();
        assertEquals(reader.readInteger(), id);
        reader.readStartSequence((byte) 0x78);
        assertEquals(reader.readEnumerated(), result);
        assertEquals(reader.readOctetStringAsString(), "");
        assertEquals(reader.readOctetStringAsString(), notice ? REASON : "");
        if (notice) {
            assertEquals(reader.readOctetStringAsString((byte) 0x8a), "1.3.6.1.4.1.1466.20036");
        }
        reader.readEndSequence();
        reader.readEndSequence();
    }

    // Mock a test-owned subclass so Mockito does not need access to the protected JDK constructor.
    public abstract static class TestStatusEngine extends SSLEngine { }

    private final class Endpoint implements AutoCloseable {
        private final TCPNIOTransport transport = TCPNIOTransportBuilder.newInstance().setSelectorRunnersCount(1)
                .setWorkerThreadPoolConfig(ThreadPoolConfig.defaultConfig().setCorePoolSize(2).setMaxPoolSize(2)).build();
        private final CountDownLatch accepted = new CountDownLatch(1);
        private final CountDownLatch handshaken = new CountDownLatch(1);
        private final CountDownLatch failed = new CountDownLatch(1);
        private final AtomicInteger rejectedWrites = new AtomicInteger();
        private final AtomicInteger disconnectEvents = new AtomicInteger();
        private final AtomicInteger otherEvents = new AtomicInteger();
        private final SSLEngine engine = serverTLS.createSSLEngine();
        private volatile boolean rejectApplicationWrites;
        private volatile boolean disconnectBeforeStartTLSResponse;
        private volatile Runnable beforeApplicationWrite = () -> { };
        private volatile Runnable onDisconnect = () -> { };
        private LDAPClientContext context;
        private Connection<?> connection;
        private ResultCode disconnectResult;
        private String disconnectMessage;
        private final InetSocketAddress address;

        Endpoint(boolean tls, boolean startTLS) throws Exception {
            engine.setUseClientMode(false);
            final LDAPServerFilter ldap = new LDAPServerFilter(clientContext -> {
                context = clientContext;
                context.addListener(new LDAPClientContextEventListener() {
                    @Override
                    public void handleConnectionDisconnected(LDAPClientContext c, ResultCode result, String message) {
                        disconnectResult = result;
                        disconnectMessage = message;
                        disconnectEvents.incrementAndGet();
                        onDisconnect.run();
                    }
                    @Override
                    public void handleConnectionClosed(LDAPClientContext c, UnbindRequest request) {
                        otherEvents.incrementAndGet();
                    }
                    @Override
                    public void handleConnectionError(LDAPClientContext c, Throwable error) {
                        otherEvents.incrementAndGet();
                    }
                });
                if (tls && !startTLS) {
                    context.enableTLS(engine, false);
                }
                // Keep an unfixed implementation from exhausting the test JVM. This guard observes writes,
                // but never changes the handshake state or the production decision whether to send a notice.
                GrizzlyUtils.addFilterToConnection(new BaseFilter() {
                    @Override
                    public NextAction handleWrite(FilterChainContext ctx) throws IOException {
                        if (rejectApplicationWrites) {
                            rejectedWrites.incrementAndGet();
                            throw new IOException("Application write before TLS handshake completion");
                        }
                        beforeApplicationWrite.run();
                        return ctx.getInvokeAction();
                    }
                }, connection);
                accepted.countDown();
                return (c, request) -> {
                    assertTrue(startTLS);
                    c.enableTLS(engine, true);
                    if (disconnectBeforeStartTLSResponse) {
                        rejectApplicationWrites = true;
                        c.disconnect(ResultCode.UNAVAILABLE, REASON);
                        return com.forgerock.reactive.RxJavaStreams.emptyStream();
                    }
                    return streamFrom(newGenericExtendedResult(ResultCode.SUCCESS));
                };
            }, Options.defaultOptions(), new DecodeOptions(), 1);
            transport.setProcessor(FilterChainBuilder.stateless().add(new TransportFilter() {
                @Override
                public NextAction handleRead(FilterChainContext ctx) throws IOException {
                    // A client may finish before the server processes Finished. Wait for that read to end,
                    // including all server handshake callbacks, without sending an LDAP request.
                    ctx.addCompletionListener(completed -> {
                        if (engine.getSession().isValid() && !SSLUtils.isHandshaking(engine)) {
                            handshaken.countDown();
                        }
                    });
                    return super.handleRead(ctx);
                }
            }).add(new BaseFilter() {
                @Override
                public NextAction handleAccept(FilterChainContext ctx) {
                    connection = ctx.getConnection();
                    return ctx.getInvokeAction();
                }
            }).add(ldap).build());
            address = (InetSocketAddress) transport.bind("127.0.0.1", 0).getLocalAddress();
            transport.start();
        }

        void disconnectOnHandshakeFailure() throws Exception {
            final SSLFilter ssl = sslFilter();
            final Set<SSLFilter.HandshakeListener> listeners = handshakeListeners(ssl);
            listeners.forEach(ssl::removeHandshakeListener);
            ssl.addHandshakeListener(new SSLFilter.HandshakeListener() {
                @Override
                public void onStart(Connection<?> c) {
                    listeners.forEach(listener -> listener.onStart(c));
                }
                @Override
                public void onComplete(Connection<?> c) {
                    listeners.forEach(listener -> listener.onComplete(c));
                }
                @Override
                public void onFailure(Connection<?> c, Throwable error) {
                    listeners.forEach(listener -> listener.onFailure(c, error));
                    // Consume the engine's pending fatal alert: a failed engine can report NOT_HANDSHAKING
                    // too. The failure callback must still prevent LDAP writes before transport close.
                    try {
                        final ByteBuffer alert = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
                        assertEquals(engine.wrap(ByteBuffer.allocate(0), alert).getStatus(), SSLEngineResult.Status.CLOSED);
                        assertEquals(engine.getHandshakeStatus(), SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING);
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                    context.disconnect(ResultCode.UNAVAILABLE, REASON);
                    failed.countDown();
                }
            });
        }

        void failHandshakeWhenStatusIsRead() throws Exception {
            final Set<SSLFilter.HandshakeListener> listeners = handshakeListeners(sslFilter());
            final SSLEngine statusEngine = mock(TestStatusEngine.class, delegatesTo(engine));
            doAnswer(invocation -> {
                final SSLException failure = new SSLException("test handshake failure");
                listeners.forEach(listener -> listener.onFailure(connection, failure));
                failed.countDown();
                return NOT_HANDSHAKING;
            }).doReturn(NOT_HANDSHAKING).when(statusEngine).getHandshakeStatus();
            SSLUtils.setSSLEngine(connection, statusEngine);
        }

        private SSLFilter sslFilter() {
            final FilterChain chain = (FilterChain) connection.getProcessor();
            return (SSLFilter) chain.get(chain.indexOfType(SSLFilter.class));
        }

        @SuppressWarnings("unchecked")
        private Set<SSLFilter.HandshakeListener> handshakeListeners(SSLFilter ssl) throws Exception {
            final Field field = SSLBaseFilter.class.getDeclaredField("handshakeListeners");
            field.setAccessible(true);
            return new HashSet<>((Set<SSLFilter.HandshakeListener>) field.get(ssl));
        }

        Socket connect() throws IOException {
            final Socket client = new Socket(address.getAddress(), address.getPort());
            client.setSoTimeout(TIMEOUT_MS);
            return client;
        }

        void awaitAccept() throws InterruptedException {
            assertTrue(accepted.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        }

        void assertDisconnectedOnce() {
            assertEquals(disconnectEvents.get(), 1);
            assertEquals(disconnectResult, ResultCode.UNAVAILABLE);
            assertEquals(disconnectMessage, REASON);
            assertEquals(otherEvents.get(), 0);
        }

        @Override
        public void close() throws IOException {
            transport.shutdownNow();
        }
    }
}
