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
 * information: "Portions Copyright [year] [name of copyright owner]".
 *
 * Copyright 2010 Sun Microsystems, Inc.
 * Portions Copyright 2012-2016 ForgeRock AS.
 * Portions Copyright 2017-2026 3A Systems, LLC.
 */
package org.forgerock.opendj.grizzly;

import static com.forgerock.reactive.RxJavaStreams.*;
import static org.forgerock.opendj.grizzly.GrizzlyUtils.configureConnection;
import static org.forgerock.opendj.grizzly.GrizzlyUtils.getLongProperty;
import static org.forgerock.opendj.io.LDAP.*;
import static org.forgerock.opendj.ldap.responses.Responses.newGenericExtendedResult;
import static org.forgerock.opendj.ldap.spi.LdapMessages.newResponseMessage;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLSession;
import javax.security.sasl.Sasl;
import javax.security.sasl.SaslServer;

import org.forgerock.i18n.slf4j.LocalizedLogger;
import org.forgerock.opendj.io.AbstractLDAPMessageHandler;
import org.forgerock.opendj.io.LDAP;
import org.forgerock.opendj.io.ProxyProtocolHeader;
import org.forgerock.opendj.ldap.DecodeException;
import org.forgerock.opendj.ldap.DecodeOptions;
import org.forgerock.opendj.ldap.LDAPClientContext;
import org.forgerock.opendj.ldap.LDAPClientContextEventListener;
import org.forgerock.opendj.ldap.LDAPListener;
import org.forgerock.opendj.ldap.LdapException;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.requests.UnbindRequest;
import org.forgerock.opendj.ldap.responses.ExtendedResult;
import org.forgerock.opendj.ldap.responses.IntermediateResponse;
import org.forgerock.opendj.ldap.responses.Response;
import org.forgerock.opendj.ldap.responses.Result;
import org.forgerock.opendj.ldap.responses.SearchResultEntry;
import org.forgerock.opendj.ldap.responses.SearchResultReference;
import org.forgerock.opendj.ldap.spi.LdapMessages.LdapRequestEnvelope;
import org.forgerock.opendj.ldap.spi.LdapMessages.LdapResponseMessage;
import org.forgerock.util.Function;
import org.forgerock.util.Options;
import org.forgerock.util.Reject;
import org.forgerock.util.promise.ExceptionHandler;
import org.forgerock.util.promise.PromiseImpl;
import org.forgerock.util.promise.ResultHandler;
import org.forgerock.util.promise.RuntimeExceptionHandler;
import org.glassfish.grizzly.Buffer;
import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.EmptyCompletionHandler;
import org.glassfish.grizzly.filterchain.BaseFilter;
import org.glassfish.grizzly.filterchain.Filter;
import org.glassfish.grizzly.filterchain.FilterChain;
import org.glassfish.grizzly.filterchain.FilterChainBuilder;
import org.glassfish.grizzly.filterchain.FilterChainContext;
import org.glassfish.grizzly.filterchain.NextAction;
import org.glassfish.grizzly.ssl.SSLBaseFilter.HandshakeListener;
import org.glassfish.grizzly.ssl.SSLContextConfigurator;
import org.glassfish.grizzly.ssl.SSLFilter;
import org.glassfish.grizzly.ssl.SSLUtils;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import com.forgerock.reactive.Action;
import com.forgerock.reactive.Completable;
import com.forgerock.reactive.Consumer;
import com.forgerock.reactive.ReactiveHandler;
import com.forgerock.reactive.Stream;

import org.openidentityplatform.rxjava3.internal.util.BackpressureHelper;

/**
 * Grizzly filter implementation for decoding LDAP requests and handling server side logic for SSL and SASL operations
 * over LDAP.
 */
public final class LDAPServerFilter extends BaseFilter {
    private final Function<LDAPClientContext,
                           ReactiveHandler<LDAPClientContext, LdapRequestEnvelope, Stream<Response>>,
                           LdapException> connectionHandlerFactory;

    /**
     * Map of cipher phrases to effective key size (bits). Taken from the
     * following RFCs: 5289, 4346, 3268,4132 and 4162.
     */
    private static final Object[][] CIPHER_KEY_SIZES = {
        { "_WITH_AES_256_CBC_",      256 },
        { "_WITH_CAMELLIA_256_CBC_", 256 },
        { "_WITH_AES_256_GCM_",      256 },
        { "_WITH_3DES_EDE_CBC_",     112 },
        { "_WITH_AES_128_GCM_",      128 },
        { "_WITH_SEED_CBC_",         128 },
        { "_WITH_CAMELLIA_128_CBC_", 128 },
        { "_WITH_AES_128_CBC_",      128 },
        { "_WITH_IDEA_CBC_",         128 },
        { "_WITH_RC4_128_",          128 },
        { "_WITH_FORTEZZA_CBC_",     96 },
        { "_WITH_DES_CBC_",          56 },
        { "_WITH_RC4_56_",           56 },
        { "_WITH_RC2_CBC_40_",       40 },
        { "_WITH_DES_CBC_40_",       40 },
        { "_WITH_RC4_40_",           40 },
        { "_WITH_DES40_CBC_",        40 },
        { "_WITH_NULL_",             0 },
    };

    private static final LocalizedLogger logger = LocalizedLogger.getLoggerForThisClass();

    /** One daemon timer for handshakes on all listeners; completed connections leave its queue immediately. */
    private static final ScheduledThreadPoolExecutor HANDSHAKE_TIMER = newHandshakeTimer();

    private static ScheduledThreadPoolExecutor newHandshakeTimer() {
        final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, task -> {
            final Thread thread = new Thread(task, "OpenDJ LDAP TLS handshake timer");
            thread.setDaemon(true);
            return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        timer.setKeepAliveTime(30, TimeUnit.SECONDS);
        timer.allowCoreThreadTimeOut(true);
        return timer;
    }

    private final int maxConcurrentRequests;
    private final Options connectionOptions;

    private DecodeOptions decodeOptions;

    /**
     * Creates a server filter with provided listener, options and max size of ASN1 element.
     *
     * @param options
     *            control how to decode requests and responses
     */
    LDAPServerFilter(
            final Function<LDAPClientContext,
                           ReactiveHandler<LDAPClientContext, LdapRequestEnvelope, Stream<Response>>,
                           LdapException> connectionHandlerFactory,
            final Options connectionOptions, final DecodeOptions options, final int maxPendingRequests) {
        this.connectionHandlerFactory = connectionHandlerFactory;
        this.connectionOptions = connectionOptions;
        this.decodeOptions = options;
        this.maxConcurrentRequests = maxPendingRequests;
    }

    @Override
    public NextAction handleAccept(final FilterChainContext ctx) throws IOException {
        final Connection<?> connection = ctx.getConnection();
        configureConnection(connection, logger, connectionOptions);
        connection.configureBlocking(false);

        final ClientConnectionImpl clientContext = new ClientConnectionImpl(connection);
        FilterChainBuilder chain = FilterChainBuilder.stateless().addAll((FilterChain) connection.getProcessor());
        if (connectionOptions.get(LDAPListener.PROXY_PROTOCOL_ENABLED)) {
            chain.add(1, new ProxyProtocolFilter(clientContext::notifyProxyProtocolHeader,
                    clientContext::notifyConnectionError, () -> !clientContext.isClosed()));
        }
        connection.setProcessor(chain.add(new LdapCodec(connectionOptions.get(LDAPListener.REQUEST_MAX_SIZE_IN_BYTES), decodeOptions) {
                    @Override
                    protected void onLdapCodecError(final FilterChainContext ctx, final Throwable error) {
                        clientContext.exceptionOccurred(ctx, error);
                    }
                })
                .add(clientContext)
                .build());

        final ReactiveHandler<LDAPClientContext, LdapRequestEnvelope, Stream<Response>> requestHandler =
                connectionHandlerFactory.apply(clientContext);
        clientContext.read().flatMap(new Function<LdapRequestEnvelope, Publisher<Void>, Exception>() {
            @Override
            public Publisher<Void> apply(final LdapRequestEnvelope rawRequest) throws Exception {
                if (rawRequest.getMessageType() == OP_TYPE_UNBIND_REQUEST) {
                    clientContext.notifyConnectionClosedRawUnbind(rawRequest);
                    return emptyStream();
                }
                Stream<Response> response;
                try {
                    response = requestHandler.handle(clientContext, rawRequest);
                } catch (Exception e) {
                    response = streamError(e);
                }
                final Runnable bindResponseHandoff = rawRequest.getMessageType() == OP_TYPE_BIND_REQUEST
                        ? rawRequest::notifyBindResponseHandoff : null;
                return clientContext
                        .write(response.map(toLdapResponseMessage(rawRequest)), bindResponseHandoff)
                        .onErrorResumeWith(new Function<Throwable, Completable, Exception>() {
                            @Override
                            public Completable apply(final Throwable error) throws Exception {
                                if (!(error instanceof LdapException)) {
                                    // Unexpected error, propagate it.
                                    return completableError(error);
                                }
                                final LdapException exception = (LdapException) error;
                                return clientContext.write(singleFrom(toLdapResponseMessage(rawRequest,
                                        exception.getResult())), bindResponseHandoff);
                            }
                        });
            }
        }, maxConcurrentRequests).onErrorResumeWith(new Function<Throwable, Publisher<Void>, Exception>() {
            @Override
            public Publisher<Void> apply(Throwable error) throws Exception {
                clientContext.notifyConnectionError(error);
                // Swallow the error to prevent the subscribe() below to report it on the console.
                return emptyStream();
            }
        }).onComplete(new Action() {
            @Override
            public void run() throws Exception {
                connection.closeSilently();
            }
        }).subscribe();
        return ctx.getStopAction();
    }

    private final LdapResponseMessage toLdapResponseMessage(final LdapRequestEnvelope rawRequest, final Result result) {
        final byte resultType = OP_TO_RESULT_TYPE[rawRequest.getMessageType()];
        if (resultType == 0) {
            throw new IllegalArgumentException("Unknown request: " + rawRequest.getMessageType());
        }
        return newResponseMessage(resultType, rawRequest.getMessageId(), result);
    }

    private Function<Response, LdapResponseMessage, Exception> toLdapResponseMessage(
            final LdapRequestEnvelope rawRequest) {
        return new Function<Response, LdapResponseMessage, Exception>() {
            @Override
            public LdapResponseMessage apply(final Response response) {
                if (response instanceof Result) {
                    return toLdapResponseMessage(rawRequest, (Result) response);
                }
                if (response instanceof IntermediateResponse) {
                    return newResponseMessage(OP_TYPE_INTERMEDIATE_RESPONSE, rawRequest.getMessageId(), response);
                }
                if (response instanceof SearchResultEntry) {
                    return newResponseMessage(OP_TYPE_SEARCH_RESULT_ENTRY, rawRequest.getMessageId(), response);
                }
                if (response instanceof SearchResultReference) {
                    return newResponseMessage(OP_TYPE_SEARCH_RESULT_REFERENCE, rawRequest.getMessageId(), response);
                }
                throw new IllegalArgumentException(
                        "Not implemented for a response of type " + (response != null ? response.getClass() : null));
            }
        };
    }

    static final class ClientConnectionImpl extends BaseFilter implements LDAPClientContext {

        static final class GrizzlyBackpressureSubscription implements Subscription {
            private final AtomicLong pendingRequests = new AtomicLong();
            private final Subscriber<? super LdapRequestEnvelope> subscriber;
            private FilterChainContext suspendedCtx;

            GrizzlyBackpressureSubscription(final Subscriber<? super LdapRequestEnvelope> subscriber) {
                this.subscriber = subscriber;
                subscriber.onSubscribe(this);
            }

            NextAction handleRead(final FilterChainContext ctx) {
                if (pendingRequests.get() == 1) {
                    subscriber.onNext((LdapRequestEnvelope) ctx.getMessage());
                    // This synchronized ensure that the context suspend is done atomically with the fact that
                    // pendingRequests is set to 0
                    synchronized (this) {
                        // Another request() might have add some pendingRequests in the mean time
                        if (pendingRequests.compareAndSet(1, 0)) {
                            ctx.suspend();
                            this.suspendedCtx = ctx;
                            return ctx.getSuspendAction();
                        }
                    }
                    return ctx.getStopAction();
                }
                if (BackpressureHelper.producedCancel(pendingRequests, 1) == Long.MIN_VALUE) {
                    ctx.suspend();
                    return ctx.getSuspendAction();
                }
                subscriber.onNext((LdapRequestEnvelope) ctx.getMessage());
                return ctx.getStopAction();
            }

            @Override
            public void request(final long n) {
                if (BackpressureHelper.addCancel(pendingRequests, n) == 0) {
                    // This synchronized, coupled to the previous one, ensure the atomicity by "waiting" until the
                    // context has been suspended
                    synchronized (this) {
                        // On startup, pendingRequests = 0 and suspendedCtx is null
                        if (suspendedCtx != null) {
                            suspendedCtx.resume();
                            suspendedCtx = null;
                        }
                    }
                }
            }

            public void onError(final Throwable error) {
                if (pendingRequests.getAndSet(Long.MIN_VALUE) != Long.MIN_VALUE) {
                    subscriber.onError(error);
                }
            }

            public void onComplete() {
                if (pendingRequests.getAndSet(Long.MIN_VALUE) != Long.MIN_VALUE) {
                    subscriber.onComplete();
                }
            }

            @Override
            public void cancel() {
                pendingRequests.set(Long.MIN_VALUE);
            }
        }

        private final Connection<?> connection;
        private volatile boolean isClosed;
        /** Guarded by this context, including the race between handshake completion and expiry. */
        private ScheduledFuture<?> handshakeDeadline;
        private long handshakeDeadlineGeneration;
        private boolean initialHandshakePending;
        private volatile boolean tlsHandshakeComplete;
        private volatile ProxyProtocolHeader proxyHeader;
        private final List<LDAPClientContextEventListener> connectionEventListeners = new LinkedList<>();
        private GrizzlyBackpressureSubscription downstream;

        private ClientConnectionImpl(final Connection<?> connection) {
            this.connection = connection;
        }

        @Override
        public NextAction handleRead(final FilterChainContext ctx)  {
            // handleRead() is invoked only after handleAccept() completion, downstream cannot be null.
            return downstream.handleRead(ctx);
        }

        @Override
        public void exceptionOccurred(final FilterChainContext ctx, final Throwable error) {
            // downstream can be null if an error happen before handleAccept() completion.
            final GrizzlyBackpressureSubscription immutableRef = downstream;
            if (immutableRef != null) {
                immutableRef.onError(error);
            } else {
                ctx.getConnection().closeSilently();
            }
        }

        @Override
        public NextAction handleClose(final FilterChainContext ctx) {
            isClosed = true;
            cancelHandshakeDeadline();
            // downstream can be null if the connection is closed before handleAccept() completion.
            final GrizzlyBackpressureSubscription immutableRef = downstream;
            if (immutableRef != null) {
                immutableRef.onComplete();
            }
            notifyConnectionClosedRawUnbind(null);
            return ctx.getStopAction();
        }

        Stream<LdapRequestEnvelope> read() {
            return streamFromPublisher(new Publisher<LdapRequestEnvelope>() {
                @Override
                public void subscribe(final Subscriber<? super LdapRequestEnvelope> subscriber) {
                    if (downstream != null) {
                        // https://github.com/reactive-streams/reactive-streams-jvm/blob/v1.0.0/README.md#specification
                        // #1.9: ... the only legal way to signal failure (or reject the Subscriber) is by calling
                        // onError (after calling onSubscribe).
                        subscriber.onSubscribe(new Subscription() {
                            @Override
                            public void request(long n) {
                            }

                            @Override
                            public void cancel() {
                            }
                        });
                        subscriber.onError(new IllegalStateException("read() cannot be subscribed multiple times"));
                        return;
                    }
                    downstream = new GrizzlyBackpressureSubscription(subscriber);
                }
            });
        }

        Completable write(final Publisher<LdapResponseMessage> messages, final Runnable bindResponseHandoff) {
            return newCompletable(new Completable.Emitter() {
                @Override
                public void subscribe(Completable.Subscriber e) {
                    messages.subscribe(new LdapResponseMessageWriter(connection, e, bindResponseHandoff));
                }
            });
        }

        @Override
        public boolean enableTLS(final SSLEngine sslEngine, final boolean startTls) {
            Reject.ifNull(sslEngine, "sslEngine must not be null");
            synchronized (this) {
                if (!connection.isOpen() || filterExists(SSLFilter.class) || filterExists(StartTLSFilter.class)) {
                    return false;
                }
                // A new engine reports NOT_HANDSHAKING even though it cannot yet wrap application data.
                tlsHandshakeComplete = false;
                SSLUtils.setSSLEngine(connection, sslEngine);

                Properties props = System.getProperties();

                // Workaround for PKCS11
                String keyStoreFile = props.getProperty(SSLContextConfigurator.KEY_STORE_FILE);
                if ("none".equalsIgnoreCase(keyStoreFile)) {
                	System.setProperty(SSLContextConfigurator.TRUST_STORE_FILE, "NONE");
                }

                // Grizzly otherwise sees this externally supplied engine as NOT_HANDSHAKING on the first read,
                // starts it implicitly while unwrapping, and enters its blocking re-handshake path. A partial write
                // can then wait for the selector thread that is itself blocked in that handshake.
                final long timeout = getLongProperty("org.forgerock.opendj.grizzly.handshakeTimeout", 10000);
                initialHandshakePending = true;
                final SSLFilter sslFilter = new SSLFilter() {
                    private boolean firstRead = true;
                    private boolean receivedFirstRecord;

                    @Override
                    public NextAction handleRead(final FilterChainContext ctx) throws IOException {
                        if (firstRead) {
                            firstRead = false;
                            if (sslEngine.getHandshakeStatus() == HandshakeStatus.NOT_HANDSHAKING) {
                                sslEngine.beginHandshake();
                            }
                        }
                        if (timeout > 0) {
                            if (!receivedFirstRecord) {
                                final Buffer input = ctx.getMessage();
                                final int packetSize = SSLUtils.getSSLPacketSize(input);
                                receivedFirstRecord = packetSize > 0 && input.remaining() >= packetSize;
                            }
                            if (receivedFirstRecord) {
                                renewHandshakeDeadline(timeout);
                            }
                        }
                        return super.handleRead(ctx);
                    }
                };
                // A negative Grizzly timeout selects non-blocking handshake processing. Preserve its configured
                // read timeout separately, starting when the first complete TLS record arrives and renewing on reads.
                sslFilter.setHandshakeTimeout(-1, TimeUnit.MILLISECONDS);
                sslFilter.addHandshakeListener(new HandshakeListener() {
                    @Override
                    public void onStart(Connection<?> ignored) {
                        // The engine reports renegotiation while it is in progress. Preserve the established
                        // session: Grizzly may finish a write-side TLS 1.3 KeyUpdate without calling onComplete.
                    }

                    @Override
                    public void onComplete(Connection<?> ignored) {
                        tlsHandshakeComplete = true;
                        cancelHandshakeDeadline();
                        // Grizzly also uses this timeout for later re-handshakes. They still take its blocking
                        // path, so restore their read timeout once the initial, asynchronous handshake is done.
                        sslFilter.setHandshakeTimeout(timeout, TimeUnit.MILLISECONDS);
                    }

                    @Override
                    public void onFailure(Connection<?> ignored, Throwable error) {
                        tlsHandshakeComplete = false;
                        cancelHandshakeDeadline();
                    }
                });
                try {
                    installFilter(startTls ? new StartTLSFilter(sslFilter) : sslFilter);
                } catch (RuntimeException | Error e) {
                    cancelHandshakeDeadline();
                    throw e;
                }
                return true;
            }
        }

        private synchronized void renewHandshakeDeadline(final long timeout) {
            if (!initialHandshakePending) {
                return;
            }
            if (handshakeDeadline != null) {
                handshakeDeadline.cancel(false);
            }
            final long generation = ++handshakeDeadlineGeneration;
            handshakeDeadline = HANDSHAKE_TIMER.schedule(() -> {
                synchronized (ClientConnectionImpl.this) {
                    if (!initialHandshakePending || generation != handshakeDeadlineGeneration) {
                        return;
                    }
                    initialHandshakePending = false;
                    handshakeDeadline = null;
                }
                connection.terminateSilently();
            }, timeout, TimeUnit.MILLISECONDS);
        }

        private synchronized void cancelHandshakeDeadline() {
            initialHandshakePending = false;
            handshakeDeadlineGeneration++;
            if (handshakeDeadline != null) {
                handshakeDeadline.cancel(false);
                handshakeDeadline = null;
            }
        }

        @Override
        public SSLSession getSSLSession() {
            final SSLEngine sslEngine = SSLUtils.getSSLEngine(connection);
            return sslEngine != null ? sslEngine.getSession() : null;
        }

        @Override
        public boolean enableSASL(final SaslServer saslServer) {
            Reject.ifNull(saslServer, "saslServer must not be null");
            synchronized (this) {
                if (filterExists(SaslFilter.class)) {
                    // FIXME: The current saslServer must be replaced with the new one
                    return false;
                }
                SaslFilter.setSaslServer(connection, saslServer);
                installFilter(new SaslFilter());
                return true;
            }
        }

        @Override
        public SaslServer getSASLServer() {
            return SaslFilter.getSaslServer(connection);
        }

        @Override
        public InetSocketAddress getLocalAddress() {
            return (InetSocketAddress) connection.getLocalAddress();
        }

        @Override
        public InetSocketAddress getPeerAddress() {
            ProxyProtocolHeader header = proxyHeader;
            return header != null && header.getSourceAddress() != null
                    ? header.getSourceAddress() : getTcpPeerAddress();
        }

        @Override
        public InetSocketAddress getTcpPeerAddress() {
            return (InetSocketAddress) connection.getPeerAddress();
        }

        @Override
        public boolean isProxyClientSecure() {
            ProxyProtocolHeader header = proxyHeader;
            return header != null && header.isClientSsl();
        }

        private void notifyProxyProtocolHeader(ProxyProtocolHeader header) {
            proxyHeader = header;
            final List<LDAPClientContextEventListener> listeners;
            synchronized (connectionEventListeners) {
                listeners = new ArrayList<>(connectionEventListeners);
            }
            for (LDAPClientContextEventListener listener : listeners) {
                listener.handleProxyProtocolHeader(this, header);
            }
        }

        @Override
        public int getSecurityStrengthFactor() {
            return Math.max(getProxySecurityStrengthFactor(),
                    Math.max(getSSLSecurityStrengthFactor(), getSaslSecurityStrengthFactor()));
        }

        private int getProxySecurityStrengthFactor() {
            ProxyProtocolHeader header = proxyHeader;
            if (header == null || !header.isClientSsl() || header.getClientCipher() == null) {
                return 0;
            }
            switch (header.getClientCipher()) {
            case "TLS_AES_128_GCM_SHA256":
            case "TLS_AES_128_CCM_SHA256":
            case "TLS_AES_128_CCM_8_SHA256":
            case "ECDHE-RSA-AES128-GCM-SHA256":
            case "ECDHE-ECDSA-AES128-GCM-SHA256":
            case "DHE-RSA-AES128-GCM-SHA256":
            case "AES128-GCM-SHA256":
            case "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256":
            case "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256":
            case "TLS_DHE_RSA_WITH_AES_128_GCM_SHA256":
            case "TLS_RSA_WITH_AES_128_GCM_SHA256":
            case "ECDHE-RSA-AES128-SHA":
            case "ECDHE-RSA-AES128-SHA256":
            case "ECDHE-ECDSA-AES128-SHA":
            case "ECDHE-ECDSA-AES128-SHA256":
            case "DHE-RSA-AES128-SHA":
            case "DHE-RSA-AES128-SHA256":
            case "AES128-SHA":
            case "AES128-SHA256":
            case "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA":
            case "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256":
            case "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA":
            case "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256":
            case "TLS_DHE_RSA_WITH_AES_128_CBC_SHA":
            case "TLS_DHE_RSA_WITH_AES_128_CBC_SHA256":
            case "TLS_RSA_WITH_AES_128_CBC_SHA":
            case "TLS_RSA_WITH_AES_128_CBC_SHA256":
                return 128;
            case "TLS_AES_256_GCM_SHA384":
            case "TLS_CHACHA20_POLY1305_SHA256":
            case "ECDHE-RSA-AES256-GCM-SHA384":
            case "ECDHE-ECDSA-AES256-GCM-SHA384":
            case "DHE-RSA-AES256-GCM-SHA384":
            case "AES256-GCM-SHA384":
            case "ECDHE-RSA-CHACHA20-POLY1305":
            case "ECDHE-ECDSA-CHACHA20-POLY1305":
            case "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384":
            case "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384":
            case "TLS_DHE_RSA_WITH_AES_256_GCM_SHA384":
            case "TLS_RSA_WITH_AES_256_GCM_SHA384":
            case "ECDHE-RSA-AES256-SHA":
            case "ECDHE-RSA-AES256-SHA384":
            case "ECDHE-ECDSA-AES256-SHA":
            case "ECDHE-ECDSA-AES256-SHA384":
            case "DHE-RSA-AES256-SHA":
            case "DHE-RSA-AES256-SHA256":
            case "AES256-SHA":
            case "AES256-SHA256":
            case "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA":
            case "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384":
            case "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA":
            case "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA384":
            case "TLS_DHE_RSA_WITH_AES_256_CBC_SHA":
            case "TLS_DHE_RSA_WITH_AES_256_CBC_SHA256":
            case "TLS_RSA_WITH_AES_256_CBC_SHA":
            case "TLS_RSA_WITH_AES_256_CBC_SHA256":
            case "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256":
            case "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256":
                return 256;
            default:
                return 0;
            }
        }

        private int getSSLSecurityStrengthFactor() {
            final SSLSession sslSession = getSSLSession();
            if (sslSession != null) {
                final String cipherString = sslSession.getCipherSuite();
                for (final Object[] cipher : CIPHER_KEY_SIZES) {
                    if (cipherString.contains((String) cipher[0])) {
                        return (Integer) cipher[1];
                    }
                }
            }
            return 0;
        }

        private int getSaslSecurityStrengthFactor() {
            final SaslServer saslServer = getSASLServer();
            if (saslServer == null) {
                return 0;
            }
            int ssf = 0;
            final String qop = (String) saslServer.getNegotiatedProperty(Sasl.QOP);
            if (SaslFilter.SASL_AUTH_INTEGRITY.equalsIgnoreCase(qop)) {
                return 1;
            } else if (SaslFilter.SASL_AUTH_CONFIDENTIALITY.equalsIgnoreCase(qop)) {
                final String negStrength = (String) saslServer.getNegotiatedProperty(Sasl.STRENGTH);
                if ("low".equalsIgnoreCase(negStrength)) {
                    return 40;
                } else if ("medium".equalsIgnoreCase(negStrength)) {
                    return 56;
                } else if ("high".equalsIgnoreCase(negStrength)) {
                    return 128;
                }
                // Treat anything else as if no security was provided and keep the server running
            }
            return ssf;
        }

        @Override
        public String toString() {
            final StringBuilder builder = new StringBuilder();
            builder.append("LDAPClientContext(");
            builder.append(getLocalAddress());
            builder.append(',');
            builder.append(getPeerAddress());
            builder.append(')');
            return builder.toString();
        }

        /**
         * Installs a new Grizzly filter (e.g. SSL/SASL) beneath the top-level LDAP filter.
         *
         * @param filter
         *            The filter to be installed.
         */
        private void installFilter(final Filter filter) {
            GrizzlyUtils.addFilterToConnection(filter, connection);
        }

        private boolean filterExists(Class<?> filterKlass) {
            synchronized (this) {
                final FilterChain currentFilterChain = (FilterChain) connection.getProcessor();
                for (final Filter filter : currentFilterChain) {
                    if (filterKlass.isAssignableFrom(filter.getClass())) {
                        return true;
                    }
                }
                return false;
            }
        }

        @Override
        public void addListener(final LDAPClientContextEventListener listener) {
            Reject.ifNull(listener, "listener must not be null");
            synchronized (connectionEventListeners) {
                connectionEventListeners.add(listener);
            }
        }

        @Override
        public void disconnect() {
            isClosed = true;
            notifyConnectionDisconnected(null, null);
            connection.closeSilently();
        }

        @Override
        public void disconnect(final ResultCode resultCode, final String diagnosticMessage) {
            isClosed = true;
            notifyConnectionDisconnected(resultCode, diagnosticMessage);
            final Completable notice;
            synchronized (this) {
                final SSLEngine sslEngine = SSLUtils.getSSLEngine(connection);
                // Read readiness after sampling the engine so a failure published during the sample is visible.
                if (sslEngine != null && (SSLUtils.isHandshaking(sslEngine) || !tlsHandshakeComplete)) {
                    // There is no usable TLS channel for an LDAP notice yet. Writing one can make Grizzly
                    // repeatedly wrap without consuming input, exhausting the heap. Do not wait for a handshake
                    // that is already in progress when this check runs.
                    connection.closeSilently();
                    return;
                }
                // Submitting the write here keeps the TLS filter chain stable from the check to submission.
                notice = sendUnsolicitedNotification(newGenericExtendedResult(resultCode)
                        .setOID(OID_NOTICE_OF_DISCONNECTION)
                        .setDiagnosticMessage(diagnosticMessage));
            }
            notice.doAfterTerminate(new Action() {
                @Override
                public void run() throws Exception {
                    // handleClose() will be invoked once this connection has been closed.
                    connection.closeSilently();
                }
            }).subscribe(new Action() {
                @Override
                public void run() throws Exception {
                    // Nothing to do: the connection is closed on either outcome.
                }
            }, new Consumer<Throwable>() {
                @Override
                public void accept(final Throwable error) throws Exception {
                    // Expected when the client has already closed its end: the notice cannot be delivered,
                    // and the connection is closed anyway.
                    logger.traceException(error);
                }
            });
        }

        private void notifyConnectionClosedRawUnbind(final LdapRequestEnvelope rawUnbindRequest) {
            // Close this connection context.
            if (rawUnbindRequest == null) {
                notifyConnectionClosed(null);
            } else {
                try {
                    LDAP.getReader(rawUnbindRequest.getContent(), new DecodeOptions())
                            .readMessage(new AbstractLDAPMessageHandler() {
                                @Override
                                public void unbindRequest(final int messageID, final UnbindRequest unbindRequest)
                                        throws DecodeException, IOException {
                                    notifyConnectionClosed(unbindRequest);
                                }
                            });
                } catch (Exception e) {
                    notifyConnectionClosed(null);
                }
            }
        }

        private void notifyConnectionDisconnected(final ResultCode resultCode, final String diagnosticMessage) {
            for (final LDAPClientContextEventListener listener : getAndClearListeners()) {
                try {
                    listener.handleConnectionDisconnected(this, resultCode, diagnosticMessage);
                } catch (Exception e) {
                    logger.traceException(e);
                }
            }
        }

        private void notifyConnectionClosed(final UnbindRequest unbindRequest) {
            for (final LDAPClientContextEventListener listener : getAndClearListeners()) {
                try {
                    listener.handleConnectionClosed(this, unbindRequest);
                } catch (Exception e) {
                    logger.traceException(e);
                }
            }
        }

        private void notifyConnectionError(final Throwable error) {
            for (final LDAPClientContextEventListener listener : getAndClearListeners()) {
                try {
                    listener.handleConnectionError(this, error);
                } catch (Exception e) {
                    logger.traceException(e);
                }
            }
        }

        private List<LDAPClientContextEventListener> getAndClearListeners() {
            synchronized (connectionEventListeners) {
                final ArrayList<LDAPClientContextEventListener> listeners = new ArrayList<>(connectionEventListeners);
                connectionEventListeners.clear();
                return listeners;
            }
        }

        @Override
        public boolean isClosed() {
            return isClosed;
        }

        @SuppressWarnings({ "unchecked", "rawtypes" })
        @Override
        public Completable sendUnsolicitedNotification(final ExtendedResult notification) {
            // We use a promise so that the notification is sent even if the Completable is not subscribed.
            final PromiseImpl<Boolean, Exception> promise = PromiseImpl.create();
            connection.write(newResponseMessage(OP_TYPE_EXTENDED_RESPONSE, 0, notification),
                    new EmptyCompletionHandler() {
                        @Override
                        public void cancelled() {
                            promise.handleException(new CancellationException());
                        }

                        @Override
                        public void failed(Throwable throwable) {
                            if (throwable instanceof Exception) {
                                promise.handleException((Exception) throwable);
                            } else {
                                promise.handleException(new Exception(throwable));
                            }
                        }

                        @Override
                        public void completed(Object result) {
                            promise.handleResult(Boolean.TRUE);
                        }
                    });
            return newCompletable(new Completable.Emitter() {
                @Override
                public void subscribe(final Completable.Subscriber s) throws Exception {
                	promise.thenOnResult(new ResultHandler<Boolean>() {
                        @Override
                        public void handleResult(Boolean result) {
                            s.onComplete();
                        }
                    }).thenOnException(new ExceptionHandler<Exception>() {
                        @Override
                        public void handleException(Exception exception) {
                            s.onError(exception);
                        }
                    }).thenOnRuntimeException(new RuntimeExceptionHandler() {
                        @Override
                        public void handleRuntimeException(RuntimeException exception) {
                            s.onError(exception);
                        }
                    });
                }
            });

        }
    }
}
