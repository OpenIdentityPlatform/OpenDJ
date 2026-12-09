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
package org.opends.server.protocols.ldap;

import static java.util.Collections.singletonList;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.forgerock.opendj.ldap.LDAPConnectionFactory.SSL_CONTEXT;
import static org.forgerock.opendj.ldap.ModificationType.REPLACE;
import static org.forgerock.opendj.ldap.SearchScope.BASE_OBJECT;
import static org.forgerock.opendj.ldap.controls.PersistentSearchChangeType.MODIFY;
import static org.forgerock.opendj.ldap.requests.Requests.*;
import static org.mockito.Mockito.*;
import static org.opends.messages.CoreMessages.INFO_CONNHANDLER_CLOSED_BY_SHUTDOWN;
import static org.opends.server.protocols.ldap.LDAPConstants.OP_TYPE_SEARCH_RESULT_ENTRY;
import static org.opends.server.util.ServerConstants.OID_START_TLS_REQUEST;
import static org.opends.server.util.ServerConstants.OID_WHO_AM_I_REQUEST;
import static org.testng.Assert.*;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.reactivex.rxjava3.subjects.CompletableSubject;
import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.opendj.ldap.ByteString;
import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.DereferenceAliasesPolicy;
import org.forgerock.opendj.ldap.LDAPConnectionFactory;
import org.forgerock.opendj.ldap.LdapException;
import org.forgerock.opendj.ldap.LdapPromise;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.SSLContextBuilder;
import org.forgerock.opendj.ldap.SearchResultHandler;
import org.forgerock.opendj.ldap.SearchScope;
import org.forgerock.opendj.ldap.controls.PersistentSearchRequestControl;
import org.forgerock.opendj.ldap.responses.Result;
import org.forgerock.opendj.ldap.responses.SearchResultEntry;
import org.forgerock.opendj.ldap.responses.SearchResultReference;
import org.forgerock.opendj.ldif.LDIFEntryReader;
import org.forgerock.opendj.reactive.LDAPConnectionHandler2;
import org.forgerock.opendj.server.config.meta.LDAPConnectionHandlerCfgDefn;
import org.forgerock.opendj.server.config.server.LDAPConnectionHandlerCfg;
import org.forgerock.opendj.server.config.server.TraditionalWorkQueueCfg;
import org.forgerock.util.Options;
import org.glassfish.grizzly.Buffer;
import org.glassfish.grizzly.CompletionHandler;
import org.glassfish.grizzly.ConnectionProbe;
import org.glassfish.grizzly.filterchain.BaseFilter;
import org.glassfish.grizzly.filterchain.FilterChain;
import org.glassfish.grizzly.filterchain.FilterChainBuilder;
import org.glassfish.grizzly.filterchain.FilterChainContext;
import org.glassfish.grizzly.filterchain.NextAction;
import org.glassfish.grizzly.memory.Buffers;
import org.glassfish.grizzly.nio.transport.TCPNIOConnection;
import org.glassfish.grizzly.nio.transport.TCPNIOServerConnection;
import org.glassfish.grizzly.nio.transport.TCPNIOTransport;
import org.glassfish.grizzly.utils.CompletionHandlerAdapter;
import org.opends.admin.ads.util.BlindTrustManager;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.api.ClientConnection;
import org.opends.server.api.ConnectionHandler;
import org.opends.server.api.ServerShutdownListener;
import org.opends.server.core.DirectoryServer;
import org.opends.server.extensions.InitializationUtils;
import org.opends.server.extensions.TraditionalWorkQueue;
import org.opends.server.protocols.internal.InternalClientConnection;
import org.opends.server.tools.LDAPReader;
import org.opends.server.tools.LDAPWriter;
import org.opends.server.types.DirectoryException;
import org.opends.server.types.Entry;
import org.opends.server.types.Operation;
import org.opends.server.util.TestTimer;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * {@link LDAPConnectionHandler2} serves its connections with a transport of its own, built from its configuration:
 * {@code use-tcp-keep-alive} and {@code use-tcp-no-delay} reach every accepted socket, {@code buffer-size} is the write
 * buffer of every connection, {@code allow-tcp-reuse-address} reaches the listen socket and {@code num-request-handlers}
 * is the number of selector threads. Stopping the handler leaves its connections open until they are closed, or until
 * the server shuts down, which ends them with a notice of disconnection; then its threads stop.
 */
@SuppressWarnings("javadoc")
@Test(groups = { "precommit" }, sequential = true)
public class LDAPConnectionHandler2TransportTestCase extends DirectoryServerTestCase
{
  private static final LocalizableMessage STOP_REASON = LocalizableMessage.raw("Stopped by the transport test.");
  private static final String NOTICE_OF_DISCONNECTION_OID = "1.3.6.1.4.1.1466.20036";
  private static final String SELECTORS_PROPERTY = "org.forgerock.opendj.transport.selectors";
  /** Unlike any socket buffer size a system would choose. */
  private static final int WRITE_BUFFER_SIZE = 12345;
  private static final long TIMEOUT_MS = 10000;
  /** How long the connection of a stopped handler must stay open. */
  private static final long KEEPS_OPEN_MS = 3000;
  /** What is written at a time to fill the socket buffers of both ends and then the write queue of the server. */
  private static final int UNREAD_CHUNK = 64 * 1024;
  /** Far more than any socket buffers hold. */
  private static final int MAX_UNREAD_BYTES = 64 * 1024 * 1024;
  /**
   * How soon a drain ends once its last connection is closed: well below the 2 s it waits at most for connections to
   * close, which the notice queued behind unread data takes about 1.3 s to reach.
   */
  private static final long CLOSED_DRAIN_ENDS_MS = 1000;
  /** The response publisher buffers 32 entries and Grizzly requests two writes ahead. */
  private static final int ENTRIES_PER_CONCURRENT_SEARCH = 35;

  @BeforeClass
  public void setUp() throws Exception
  {
    TestCaseUtils.startServer();
  }

  @Test
  public void concurrentSearchesCompleteAfterWriteBackpressureClears() throws Exception
  {
    // A memory backend serializes its searches, so give the two operations separate backends.
    final String firstBackend = "transport-search-a";
    final String secondBackend = "transport-search-b";
    final SearchRequestProtocolOp firstSearch = populateSearchBackend(firstBackend);
    final SearchRequestProtocolOp secondSearch = populateSearchBackend(secondBackend);

    final int port = TestCaseUtils.findFreePort();
    final LDAPConnectionHandler2 handler = start(configuration(port, true, true, true, 2));
    final CompletableSubject allowWriteCompletions = CompletableSubject.create();

    try (Socket client = new Socket("127.0.0.1", port))
    {
      client.setSoTimeout((int) TIMEOUT_MS);
      final LDAPReader reader = new LDAPReader(client);
      final LDAPWriter writer = new LDAPWriter(client);
      writer.writeMessage(new LDAPMessage(1, new BindRequestProtocolOp(
          ByteString.valueOfUtf8("cn=Directory Manager"), 3, ByteString.valueOfUtf8("password"))));
      assertEquals(reader.readMessage().getBindResponseProtocolOp().getResultCode(), ResultCode.SUCCESS.intValue());

      deferWriteCompletions(acceptedConnection(handler), allowWriteCompletions);
      final ClientConnection connection = handler.getClientConnections().iterator().next();
      final Semaphore writeSlots = (Semaphore) field(connection, "blockedResponseWriter");
      final CountDownLatch bufferFull = new CountDownLatch(2);
      setField(connection, "blockedResponseWriter", new Semaphore(writeSlots.availablePermits())
      {
        @Override
        public boolean tryAcquire()
        {
          final boolean acquired = super.tryAcquire();
          bufferFull.countDown();
          return acquired;
        }
      });

      writer.writeMessage(new LDAPMessage(2, firstSearch));
      writer.writeMessage(new LDAPMessage(3, secondSearch));
      assertTrue(bufferFull.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "both response buffers should fill");
      allowWriteCompletions.onComplete();

      final int[] receivedEntries = new int[2];
      final Set<Integer> completed = new HashSet<>();
      for (int i = 0; i < 2 * (ENTRIES_PER_CONCURRENT_SEARCH + 1); i++)
      {
        final LDAPMessage response = reader.readMessage();
        assertNotNull(response, "connection closed before both Search results arrived");
        final int messageId = response.getMessageID();
        assertTrue(messageId >= 2 && messageId <= 3, "unexpected Search message ID: " + messageId);
        if (response.getProtocolOpType() == OP_TYPE_SEARCH_RESULT_ENTRY)
        {
          receivedEntries[messageId - 2]++;
        }
        else
        {
          assertEquals(response.getSearchResultDoneProtocolOp().getResultCode(), ResultCode.SUCCESS.intValue());
          assertEquals(receivedEntries[messageId - 2], ENTRIES_PER_CONCURRENT_SEARCH);
          assertTrue(completed.add(messageId), "duplicate SearchResultDone: " + messageId);
        }
      }
      assertEquals(completed.size(), 2);

      writer.writeMessage(new LDAPMessage(4, new ExtendedRequestProtocolOp(OID_WHO_AM_I_REQUEST)));
      assertEquals(reader.readMessage().getExtendedResponseProtocolOp().getResultCode(), ResultCode.SUCCESS.intValue());
    }
    finally
    {
      allowWriteCompletions.onComplete();
      stop(handler);
      TestCaseUtils.clearMemoryBackend(firstBackend);
      TestCaseUtils.clearMemoryBackend(secondBackend);
    }
  }

  private static SearchRequestProtocolOp populateSearchBackend(String backendId) throws Exception
  {
    final String base = "o=" + backendId;
    TestCaseUtils.initializeMemoryBackend(backendId, base, true);
    final List<Entry> entries = new ArrayList<>();
    for (int i = 0; i < ENTRIES_PER_CONCURRENT_SEARCH; i++)
    {
      entries.add(TestCaseUtils.makeEntry("dn: cn=result-" + i + "," + base,
          "objectClass: top", "objectClass: organizationalRole", "cn: result-" + i));
    }
    TestCaseUtils.addEntries(entries);
    return new SearchRequestProtocolOp(ByteString.valueOfUtf8(base), SearchScope.SINGLE_LEVEL,
        DereferenceAliasesPolicy.NEVER, 0, 0, false, LDAPFilter.decode("(objectClass=*)"), Collections.emptySet());
  }

  /** Controls publisher demand independently of the operating system's socket buffers. */
  private static void deferWriteCompletions(TCPNIOConnection connection, CompletableSubject allowWriteCompletions)
  {
    final FilterChain chain = (FilterChain) connection.getProcessor();
    connection.setProcessor(FilterChainBuilder.stateless().addAll(chain).add(chain.size() - 1, new BaseFilter()
    {
      @Override
      @SuppressWarnings("unchecked")
      public NextAction handleWrite(FilterChainContext context)
      {
        final CompletionHandler<Object> completion = context.getTransportContext().getCompletionHandler();
        if (completion != null && !allowWriteCompletions.hasComplete())
        {
          context.getTransportContext().setCompletionHandler(new CompletionHandlerAdapter<Object, Object>(null, completion)
          {
            @Override
            public void completed(Object ignored)
            {
              // Grizzly can recycle the write result as soon as this callback returns.
              allowWriteCompletions.subscribe(() -> super.completed(null));
            }
          });
        }
        return context.getInvokeAction();
      }
    }).build());
  }

  @Test
  public void rejectedBindAndStartTlsAllowAnotherRequest() throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final AtomicBoolean reject = new AtomicBoolean();
    final LDAPConnectionHandler2 handler = start(new LDAPConnectionHandler2(operation -> {
      if (reject.getAndSet(false))
      {
        throw new DirectoryException(ResultCode.BUSY, ResultCode.BUSY.getName());
      }
      DirectoryServer.enqueueRequest(operation);
    }, "Queue Rejection Test Handler"), configuration(port, true, true, true, 2));

    try (Socket client = new Socket("127.0.0.1", port))
    {
      client.setSoTimeout((int) TIMEOUT_MS);
      final LDAPReader reader = new LDAPReader(client);
      final LDAPWriter writer = new LDAPWriter(client);
      final BindRequestProtocolOp authenticatedBind =
          new BindRequestProtocolOp(ByteString.valueOfUtf8("cn=Directory Manager"), 3, ByteString.valueOfUtf8("password"));
      final BindRequestProtocolOp anonymousBind = new BindRequestProtocolOp(ByteString.empty(), 3, ByteString.empty());

      writer.writeMessage(new LDAPMessage(1, authenticatedBind));
      assertEquals(reader.readMessage().getBindResponseProtocolOp().getResultCode(), ResultCode.SUCCESS.intValue());

      reject.set(true);
      writer.writeMessage(new LDAPMessage(2, anonymousBind));
      assertEquals(reader.readMessage().getBindResponseProtocolOp().getResultCode(), ResultCode.BUSY.intValue());
      writer.writeMessage(new LDAPMessage(3, new ExtendedRequestProtocolOp(OID_WHO_AM_I_REQUEST)));
      final ExtendedResponseProtocolOp whoAmI = reader.readMessage().getExtendedResponseProtocolOp();
      assertEquals(whoAmI.getResultCode(), ResultCode.SUCCESS.intValue());
      assertEquals(whoAmI.getValue(), ByteString.valueOfUtf8("dn:"));

      reject.set(true);
      writer.writeMessage(new LDAPMessage(4, new ExtendedRequestProtocolOp(OID_START_TLS_REQUEST)));
      assertEquals(reader.readMessage().getExtendedResponseProtocolOp().getResultCode(), ResultCode.BUSY.intValue());
      writer.writeMessage(new LDAPMessage(5, anonymousBind));
      assertEquals(reader.readMessage().getBindResponseProtocolOp().getResultCode(), ResultCode.SUCCESS.intValue());
    }
    finally
    {
      stop(handler);
    }
  }

  @DataProvider
  public Object[][] socketOptions()
  {
    return new Object[][] { { true, true }, { true, false }, { false, true }, { false, false } };
  }

  @Test(dataProvider = "socketOptions")
  public void acceptedSocketUsesTheConfiguredOptions(boolean keepAlive, boolean noDelay) throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final LDAPConnectionHandler2 handler = start(configuration(port, keepAlive, noDelay, true, 2));
    try (Socket client = new Socket("127.0.0.1", port))
    {
      final Socket accepted = ((SocketChannel) acceptedConnection(handler).getChannel()).socket();
      assertEquals(accepted.getKeepAlive(), keepAlive, "SO_KEEPALIVE");
      assertEquals(accepted.getTcpNoDelay(), noDelay, "TCP_NODELAY");
    }
    finally
    {
      stop(handler);
    }
  }

  @Test
  public void connectionIsServedByTheTransportOfItsHandlerWithTheConfiguredWriteBuffer() throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final LDAPConnectionHandler2 handler = start(configuration(port, true, true, true, 2));
    try (Socket client = new Socket("127.0.0.1", port))
    {
      final TCPNIOConnection accepted = acceptedConnection(handler);
      assertSame(accepted.getTransport(), transport(handler), "the connection is not served by its handler's transport");
      assertEquals(accepted.getWriteBufferSize(), WRITE_BUFFER_SIZE);
    }
    finally
    {
      stop(handler);
    }
  }

  @Test
  public void persistentSearchDeliversOverlappingNotifications() throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final DN dn = DN.valueOf("cn=concurrent-notifications,o=test");
    TestCaseUtils.addEntry(TestCaseUtils.makeEntry(
        "dn: " + dn,
        "objectClass: top",
        "objectClass: person",
        "cn: concurrent-notifications",
        "sn: test"));
    final LDAPConnectionHandler2 handler = start(configuration(port, true, true, true, 2));
    final ExecutorService writer = Executors.newSingleThreadExecutor();
    final CountDownLatch firstWritten = new CountDownLatch(1);
    final CountDownLatch finishFirstWrite = new CountDownLatch(1);
    final AtomicReference<Thread> firstWriter = new AtomicReference<>();
    final BlockingQueue<String> notifications = new LinkedBlockingQueue<>();
    try (LDAPConnectionFactory factory = new LDAPConnectionFactory("127.0.0.1", port);
         Connection client = factory.getConnection())
    {
      client.bind("cn=Directory Manager", "password".toCharArray());
      final TCPNIOConnection socket = acceptedConnection(handler);
      final ConnectionProbe probe = new ConnectionProbe.Adapter()
      {
        @Override
        public void onWriteEvent(org.glassfish.grizzly.Connection connection, Buffer data, long size)
        {
          if (size > 0 && firstWriter.compareAndSet(Thread.currentThread(), null))
          {
            // The bytes are already in the socket, but the first onNext has not returned.
            firstWritten.countDown();
            try
            {
              assertTrue(finishFirstWrite.await(TIMEOUT_MS, MILLISECONDS), "the first write was not released");
            }
            catch (InterruptedException e)
            {
              Thread.currentThread().interrupt();
              throw new AssertionError(e);
            }
          }
        }
      };
      socket.getMonitoringConfig().addProbes(probe);
      try
      {
        client.searchAsync(newSearchRequest(dn.toString(), BASE_OBJECT, "(objectClass=*)")
            .addControl(PersistentSearchRequestControl.newControl(true, true, false, MODIFY)),
            new SearchResultHandler()
            {
              @Override
              public boolean handleEntry(SearchResultEntry entry)
              {
                notifications.add(entry.parseAttribute("description").asString());
                return true;
              }

              @Override
              public boolean handleReference(SearchResultReference reference)
              {
                return true;
              }
            });
        final ClientConnection serverConnection = handler.getClientConnections().iterator().next();
        final TestTimer timer = new TestTimer.Builder().maxSleep(TIMEOUT_MS, MILLISECONDS)
            .sleepTimes(10, MILLISECONDS).toTimer();
        timer.repeatUntilSuccess(() -> assertFalse(serverConnection.getPersistentSearches().isEmpty(),
            "the server did not register the persistent search"));
        timer.repeatUntilSuccess(() -> assertEquals(socket.getAsyncWriteQueue().spaceInBytes(), 0,
            "the bind response write did not finish"));

        final InternalClientConnection internal = InternalClientConnection.getRootConnection();
        final Future<ResultCode> first = writer.submit(() -> {
          firstWriter.set(Thread.currentThread());
          return internal.processModify(newModifyRequest(dn)
              .addModification(REPLACE, "description", "first")).getResultCode();
        });
        assertTrue(firstWritten.await(TIMEOUT_MS, MILLISECONDS), "the first notification did not reach the socket");
        assertEquals(notifications.poll(TIMEOUT_MS, MILLISECONDS), "first");
        // Internal modify returns after the notification callback, while the first write is still held.
        assertEquals(internal.processModify(newModifyRequest(dn)
            .addModification(REPLACE, "description", "second")).getResultCode(), ResultCode.SUCCESS);
        finishFirstWrite.countDown();
        assertEquals(first.get(TIMEOUT_MS, MILLISECONDS), ResultCode.SUCCESS);
        assertEquals(notifications.poll(TIMEOUT_MS, MILLISECONDS), "second",
            "the notification from the overlapping modify was lost");
      }
      finally
      {
        finishFirstWrite.countDown();
        socket.getMonitoringConfig().removeProbes(probe);
      }
    }
    finally
    {
      writer.shutdownNow();
      stop(handler);
      TestCaseUtils.deleteEntry(dn);
    }
  }

  @Test
  public void finalizeReleasesTheListeningPortForImmediateRestart() throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final LDAPConnectionHandler2 handler = start(configuration(port, true, true, true, 2));
    try
    {
      handler.finalizeConnectionHandler(STOP_REASON);
      try (ServerSocket replacement = new ServerSocket())
      {
        replacement.setReuseAddress(true);
        replacement.bind(new InetSocketAddress("127.0.0.1", port));
      }
    }
    finally
    {
      handler.join(TIMEOUT_MS);
    }
  }

  @DataProvider
  public Object[][] liveRemovalOperations()
  {
    return new Object[][] { { false }, { true } };
  }

  @Test(dataProvider = "liveRemovalOperations")
  public void liveDisableOrDeleteCompletesAfterListenerRejectsRequestForFullQueue(boolean delete) throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final Entry entry = configurationEntry(port, true, true, true, 1);
    final DN dn = entry.getName();
    final TraditionalWorkQueue queue = (TraditionalWorkQueue) DirectoryServer.getWorkQueue();
    final TraditionalWorkQueueCfg original =
        (TraditionalWorkQueueCfg) DirectoryServer.getInstance().getServerContext().getRootConfig().getWorkQueue();
    final CountDownLatch running = new CountDownLatch(1);
    final CountDownLatch releaseWorker = new CountDownLatch(1);
    final CountDownLatch fillerDequeued = new CountDownLatch(1);
    final Operation active = mock(Operation.class);
    final Operation filler = mock(Operation.class);
    doAnswer(invocation -> {
      running.countDown();
      releaseWorker.await();
      return null;
    }).when(active).run();
    doAnswer(invocation -> {
      fillerDequeued.countDown();
      return null;
    }).when(filler).run();

    final Options tls = Options.defaultOptions()
        .set(SSL_CONTEXT, new SSLContextBuilder().setTrustManager(new BlindTrustManager()).getSSLContext());
    TestCaseUtils.addEntry(entry);
    try (LDAPConnectionFactory adminFactory =
            new LDAPConnectionFactory("localhost", TestCaseUtils.getServerAdminPort(), tls);
         Connection admin = adminFactory.getConnection();
         LDAPConnectionFactory targetFactory = new LDAPConnectionFactory("127.0.0.1", port);
         Connection target = targetFactory.getConnection())
    {
      admin.bind("cn=Directory Manager", "password".toCharArray());
      final LDAPConnectionHandler2 handler = DirectoryServer.getConnectionHandlers().stream()
          .filter(candidate -> dn.equals(candidate.getComponentEntryDN()))
          .map(LDAPConnectionHandler2.class::cast)
          .findFirst().orElseThrow();
      final TestTimer timer = new TestTimer.Builder().maxSleep(TIMEOUT_MS, MILLISECONDS)
          .sleepTimes(10, MILLISECONDS).toTimer();
      try
      {
        setWorkQueueCapacity(queue, 2);
        queue.submitOperation(active);
        assertTrue(running.await(TIMEOUT_MS, MILLISECONDS), "the worker did not start the active operation");

        final LdapPromise<Result> change = delete ? admin.deleteAsync(newDeleteRequest(dn))
            : admin.modifyAsync(newModifyRequest(dn).addModification(REPLACE, "ds-cfg-enabled", "false"));
        timer.repeatUntilSuccess(() -> assertEquals(queue.size(), 1, "the configuration operation was not queued"));
        queue.submitOperation(filler);
        // The second operation keeps the queue full even after the worker takes the configuration operation.
        setWorkQueueCapacity(queue, 1);
        final LdapPromise<?> read = target.readEntryAsync(DN.rootDN(), singletonList("objectClass"));
        final LdapException rejected = expectThrows(LdapException.class, () -> read.getOrThrow(TIMEOUT_MS, MILLISECONDS));
        assertEquals(rejected.getResult().getResultCode(), ResultCode.BUSY);

        releaseWorker.countDown();
        assertTrue(change.getOrThrow(TIMEOUT_MS, MILLISECONDS).isSuccess());
        assertTrue(fillerDequeued.await(TIMEOUT_MS, MILLISECONDS), "the queue did not resume");
        assertSavedConfiguration(dn, delete);
        assertNotNull(admin.readEntryAsync(DN.rootDN(), singletonList("objectClass"))
            .getOrThrow(TIMEOUT_MS, MILLISECONDS), "the administrative connection no longer serves requests");
        assertNotNull(target.readEntryAsync(DN.rootDN(), singletonList("objectClass"))
            .getOrThrow(TIMEOUT_MS, MILLISECONDS), "the established connection did not serve a retry");

        handler.join(TIMEOUT_MS);
        assertFalse(handler.isAlive(), "the disabled or deleted handler did not finish closing");
        try (ServerSocket replacement = new ServerSocket())
        {
          replacement.setReuseAddress(true);
          replacement.bind(new InetSocketAddress("127.0.0.1", port));
        }
      }
      finally
      {
        releaseWorker.countDown();
        queue.applyConfigurationChange(original);
      }
    }
    finally
    {
      if (DirectoryServer.getEntry(dn) != null)
      {
        TestCaseUtils.deleteEntry(dn);
      }
    }
  }

  private static void setWorkQueueCapacity(TraditionalWorkQueue queue, int capacity)
  {
    final TraditionalWorkQueueCfg config = mock(TraditionalWorkQueueCfg.class);
    when(config.getNumWorkerThreads()).thenReturn(1);
    when(config.getMaxWorkQueueCapacity()).thenReturn(capacity);
    queue.applyConfigurationChange(config);
  }

  private static void assertSavedConfiguration(DN dn, boolean delete) throws IOException
  {
    try (LDIFEntryReader reader = new LDIFEntryReader(Files.newInputStream(Paths.get(DirectoryServer.getConfigFile()))))
    {
      while (reader.hasNext())
      {
        final org.forgerock.opendj.ldap.Entry saved = reader.readEntry();
        if (dn.equals(saved.getName()))
        {
          assertFalse(delete, "the deleted handler is still in config.ldif");
          assertEquals(saved.parseAttribute("ds-cfg-enabled").asString(), "false");
          return;
        }
      }
    }
    assertTrue(delete, "the disabled handler is missing from config.ldif");
  }

  @DataProvider
  public Object[][] reuseAddress()
  {
    return new Object[][] { { true }, { false } };
  }

  @Test(dataProvider = "reuseAddress")
  public void listenSocketUsesTheConfiguredReuseAddress(boolean reuseAddress) throws Exception
  {
    final LDAPConnectionHandler2 handler =
        start(configuration(freePort(reuseAddress), true, true, reuseAddress, 2));
    try
    {
      final Collection<?> serverConnections = (Collection<?>) field(field(handler, "listener"), "serverConnections");
      assertFalse(serverConnections.isEmpty(), "the handler does not listen");
      for (Object serverConnection : serverConnections)
      {
        final ServerSocketChannel channel = (ServerSocketChannel) ((TCPNIOServerConnection) serverConnection).getChannel();
        assertEquals(channel.socket().getReuseAddress(), reuseAddress, "SO_REUSEADDR");
      }
    }
    finally
    {
      stop(handler);
    }
  }

  @Test
  public void selectorThreadsFollowNumRequestHandlers() throws Exception
  {
    assertSelectorThreads(configuration(TestCaseUtils.findFreePort(), true, true, true, 3), 3);
  }

  /** The system property that sized the transport shared by every listener still applies when nothing is set. */
  @Test
  public void selectorThreadsFollowTheSelectorsPropertyWhenNumRequestHandlersIsUnset() throws Exception
  {
    final String saved = System.getProperty(SELECTORS_PROPERTY);
    System.setProperty(SELECTORS_PROPERTY, "13");
    try
    {
      assertSelectorThreads(configuration(TestCaseUtils.findFreePort(), true, true, true, null), 13);
    }
    finally
    {
      restore(saved);
    }
  }

  @Test
  public void numRequestHandlersTakesPrecedenceOverTheSelectorsProperty() throws Exception
  {
    final String saved = System.getProperty(SELECTORS_PROPERTY);
    System.setProperty(SELECTORS_PROPERTY, "13");
    try
    {
      assertSelectorThreads(configuration(TestCaseUtils.findFreePort(), true, true, true, 3), 3);
    }
    finally
    {
      restore(saved);
    }
  }

  /**
   * Decisive only on hosts with 6 processors or more: below that the count is 2, which a constant would give too.
   */
  @Test
  public void selectorThreadsAreChosenFromTheProcessorsWhenNothingIsSet() throws Exception
  {
    final String saved = System.getProperty(SELECTORS_PROPERTY);
    System.clearProperty(SELECTORS_PROPERTY);
    try
    {
      assertSelectorThreads(configuration(TestCaseUtils.findFreePort(), true, true, true, null),
          Math.max(2, Runtime.getRuntime().availableProcessors() / 2));
    }
    finally
    {
      restore(saved);
    }
  }

  /**
   * Stopping the handler, as disabling, deleting or restarting it does, leaves the connections it has accepted open:
   * its transport keeps serving them, and is shut down once the last of them is closed.
   */
  @Test
  public void stoppedHandlerKeepsItsConnectionsUntilTheyAreClosed() throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final LDAPConnectionHandler2 handler = start(configuration(port, true, true, true, 2));
    final String threadPrefix = selectorThreadPrefix(handler);
    try (Socket client = new Socket("127.0.0.1", port))
    {
      acceptedConnection(handler);
      stop(handler);

      client.setSoTimeout((int) KEEPS_OPEN_MS);
      try
      {
        final int read = client.getInputStream().read();
        fail("the connection of the stopped handler was " + (read == -1 ? "closed" : "written to"));
      }
      catch (SocketTimeoutException expected)
      {
        // still open
      }
      assertFalse(threadsNamed(threadPrefix).isEmpty(), "the transport stopped while a connection was open");
    }
    finally
    {
      stop(handler);
    }
    assertThreadsStop(threadPrefix);
  }

  /** The server shutting down ends the connections a stopped handler left open, and shuts its transport down. */
  @Test
  public void serverShutdownEndsTheConnectionsOfAStoppedHandler() throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final LDAPConnectionHandler2 handler = start(configuration(port, true, true, true, 2));
    final String threadPrefix = selectorThreadPrefix(handler);
    try (Socket client = new Socket("127.0.0.1", port))
    {
      acceptedConnection(handler);
      stop(handler);
      final ServerShutdownListener drain = onlyDrain(handler);
      assertTrue(((Collection<?>) field(DirectoryServer.getInstance(), "shutdownListeners")).contains(drain),
          "the drain is not registered as a shutdown listener");

      drain.processServerShutdown(STOP_REASON);

      assertNoticeOfDisconnection(client, STOP_REASON);
    }
    finally
    {
      stop(handler);
    }
    assertThreadsStop(threadPrefix);
  }

  /**
   * A notice of disconnection queued behind data the client has not read yet still reaches the client: the transport
   * is not shut down before the client has read up to it.
   */
  @Test
  public void serverShutdownDeliversANoticeQueuedBehindUnreadData() throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final LDAPConnectionHandler2 handler = start(configuration(port, true, true, true, 2));
    try (Socket client = new Socket())
    {
      // Keeps what the client side holds small, so that the backlog is quick to read once the client reads.
      client.setReceiveBufferSize(8 * 1024);
      client.connect(new InetSocketAddress("127.0.0.1", port));
      final TCPNIOConnection accepted = acceptedConnection(handler);
      final TCPNIOTransport transport = transport(handler);
      // Written below the LDAP filters, as raw bytes the client will skip, until the socket buffers are full and some
      // are left waiting in the write queue.
      final byte[] chunk = new byte[UNREAD_CHUNK];
      int unread = 0;
      while (accepted.getAsyncWriteQueue().spaceInBytes() == 0)
      {
        assertTrue(unread < MAX_UNREAD_BYTES, "the socket buffers took " + unread + " bytes");
        transport.getAsyncQueueIO().getWriter().write(accepted, Buffers.wrap(transport.getMemoryManager(), chunk), null);
        unread += chunk.length;
        // Let the selector move what it can into the socket.
        Thread.sleep(50);
      }
      stop(handler);
      final ServerShutdownListener drain = onlyDrain(handler);

      final Thread shutdown = new Thread(() -> drain.processServerShutdown(STOP_REASON));
      shutdown.start();
      // Let the notice join the queue while the client reads nothing.
      Thread.sleep(300);

      client.setSoTimeout((int) TIMEOUT_MS);
      final InputStream in = client.getInputStream();
      final byte[] buffer = new byte[64 * 1024];
      for (int left = unread; left > 0;)
      {
        final int read = in.read(buffer, 0, Math.min(buffer.length, left));
        assertTrue(read > 0, "the connection ended with " + left + " unread bytes still queued");
        left -= read;
      }
      assertNoticeOfDisconnection(client, STOP_REASON);
      // The client has read everything and the server has closed: the drain must not wait out its bound.
      shutdown.join(CLOSED_DRAIN_ENDS_MS);
      assertFalse(shutdown.isAlive(), "the drain is still waiting for a closed connection");
    }
    finally
    {
      stop(handler);
    }
  }

  /**
   * The server shutting down, here for an in-core restart, ends the connections of a handler that is still listening
   * with a notice of disconnection. The handler stops listening on its own thread and then drains the transport.
   * {@link #drainEndsTheConnectionsWhenTheServerOfItsHandlerIsShuttingDown()} covers a drain against a previous server
   * instance.
   */
  @Test
  public void serverRestartEndsTheConnectionsOfAListeningHandler() throws Exception
  {
    try (Socket client = new Socket("127.0.0.1", TestCaseUtils.getServerLdapPort()))
    {
      awaitServerConnection(client.getLocalPort());
      // Read while the server restarts: macOS resets a closed loopback connection after net.inet.tcp.fin_timeout
      // (60 s), and drops what the client has not read yet.
      final ExecutorService reader = Executors.newSingleThreadExecutor();
      try
      {
        final Future<?> notice = reader.submit(() -> {
          assertNoticeOfDisconnection(client, INFO_CONNHANDLER_CLOSED_BY_SHUTDOWN.get());
          return null;
        });
        TestCaseUtils.restartServer();
        notice.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
      }
      finally
      {
        reader.shutdownNow();
      }
    }
  }

  /**
   * A handler finalized while its server runs, as disabling or deleting it does, may stop its listener after that
   * server has begun shutting down, and even after the next server instance is current. The drain then ends the
   * connections with a notice of disconnection as the server shutdown would have, and registers with no server.
   */
  @Test
  public void drainEndsTheConnectionsWhenTheServerOfItsHandlerIsShuttingDown() throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final LDAPConnectionHandler2 handler = start(configuration(port, true, true, true, 2));
    final String threadPrefix = selectorThreadPrefix(handler);
    try (Socket client = new Socket("127.0.0.1", port))
    {
      acceptedConnection(handler);
      // The server of the handler is shutting down, and the current instance is another one that is not.
      final Constructor<DirectoryServer> newServer = DirectoryServer.class.getDeclaredConstructor();
      newServer.setAccessible(true);
      final DirectoryServer previous = newServer.newInstance();
      setField(previous, "shuttingDown", true);
      setField(handler, "server", previous);

      stop(handler);

      assertNoticeOfDisconnection(client, INFO_CONNHANDLER_CLOSED_BY_SHUTDOWN.get());
      assertTrue(((Collection<?>) field(handler, "drains")).isEmpty(), "the drain is still serving the connections");
      for (Object listener : (Collection<?>) field(DirectoryServer.getInstance(), "shutdownListeners"))
      {
        assertNotEquals(((ServerShutdownListener) listener).getShutdownListenerName(),
            "Transport drain of " + handler.getConnectionHandlerName(), "the drain registered with the current server");
      }
    }
    finally
    {
      stop(handler);
    }
    assertThreadsStop(threadPrefix);
  }

  /**
   * A handler that stops listening and starts again, as it does when an SSL change it cannot use is applied and then
   * undone, runs two transports. The drained one ends with its own connections, whatever the other one serves.
   */
  @Test
  public void drainEndsWithTheConnectionsOfItsOwnTransport() throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final LDAPConnectionHandler2 handler = start(configuration(port, true, true, true, 2));
    try (Socket first = new Socket("127.0.0.1", port))
    {
      acceptedConnection(handler);
      final TCPNIOTransport drained = listenAgain(handler);
      final TCPNIOTransport live = transport(handler);
      try (Socket second = new Socket("127.0.0.1", port))
      {
        awaitClientConnections(handler, 2);

        first.close();

        awaitStopped(drained);
        assertFalse(live.isStopped(), "the transport of the listening handler stopped");
      }
    }
    finally
    {
      stop(handler);
    }
  }

  /** The server shutting down ends, through a drain, only the connections of the drained transport. */
  @Test
  public void drainEndsAtServerShutdownOnlyTheConnectionsOfItsOwnTransport() throws Exception
  {
    final int port = TestCaseUtils.findFreePort();
    final LDAPConnectionHandler2 handler = start(configuration(port, true, true, true, 2));
    try (Socket first = new Socket("127.0.0.1", port))
    {
      acceptedConnection(handler);
      final TCPNIOTransport drained = listenAgain(handler);
      try (Socket second = new Socket("127.0.0.1", port))
      {
        awaitClientConnections(handler, 2);

        onlyDrain(handler).processServerShutdown(STOP_REASON);

        assertNoticeOfDisconnection(first, STOP_REASON);
        awaitStopped(drained);
        second.setSoTimeout((int) KEEPS_OPEN_MS);
        try
        {
          final int read = second.getInputStream().read();
          fail("the connection of the listening transport was " + (read == -1 ? "closed" : "written to"));
        }
        catch (SocketTimeoutException expected)
        {
          // still open
        }
      }
    }
    finally
    {
      stop(handler);
    }
  }

  /** A listener that cannot bind leaves no transport behind: the transport it started for it is shut down. */
  @Test
  public void failedListenLeavesNoSelectorThreads() throws Exception
  {
    final int port = freePort(false);
    final LDAPConnectionHandler2 handler = new LDAPConnectionHandler2();
    // Both initialization and the configuration check verify the port first: take it only afterwards.
    handler.initializeConnectionHandler(DirectoryServer.getInstance().getServerContext(),
        configuration(port, true, true, false, 2));
    try (ServerSocket taken = new ServerSocket())
    {
      taken.bind(new InetSocketAddress("127.0.0.1", port));
      handler.start();
      final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
      while ((Boolean) field(handler, "enabled"))
      {
        assertTrue(System.currentTimeMillis() < deadline, "the handler did not give up listening");
        Thread.sleep(50);
      }
      assertThreadsStop(handler.getConnectionHandlerName() + " Request Handler");
    }
    finally
    {
      stop(handler);
    }
  }

  /**
   * Returns a free port that a listen socket with the given SO_REUSEADDR setting can bind to on 127.0.0.1.
   * {@link TestCaseUtils#findFreePort()} checks its ports with SO_REUSEADDR only, and every test class counts them down
   * from the same number in a JVM of its own: a port can still carry a connection a previous class left in TIME_WAIT,
   * which refuses only a socket without SO_REUSEADDR.
   */
  private static int freePort(boolean reuseAddress) throws IOException
  {
    while (true)
    {
      final int port = TestCaseUtils.findFreePort();
      if (reuseAddress)
      {
        return port;
      }
      try (ServerSocket probe = new ServerSocket())
      {
        probe.setReuseAddress(false);
        probe.bind(new InetSocketAddress("127.0.0.1", port));
        return port;
      }
      catch (BindException inUse)
      {
        // Try the next one: findFreePort() hands out each port once, and throws when none is left.
      }
    }
  }

  /**
   * Makes the handler stop listening and start again in the same instance, and returns the transport it stopped with.
   */
  private static TCPNIOTransport listenAgain(LDAPConnectionHandler2 handler) throws Exception
  {
    final TCPNIOTransport stopped = transport(handler);
    // What the handler does to itself when it cannot use an SSL change: its configuration still enables it.
    setField(handler, "enabled", false);
    awaitDrains(handler, 1);
    setField(handler, "enabled", true);
    final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
    // The transport starts before the listener binds: only the listener tells that the port accepts connections.
    while (field(handler, "listener") == null)
    {
      assertTrue(System.currentTimeMillis() < deadline, "the handler did not listen again");
      Thread.sleep(50);
    }
    return stopped;
  }

  private static ServerShutdownListener onlyDrain(LDAPConnectionHandler2 handler) throws Exception
  {
    final Collection<?> drains = (Collection<?>) field(handler, "drains");
    assertEquals(drains.size(), 1, "no transport is left serving the connections of the stopped listener");
    return (ServerShutdownListener) drains.iterator().next();
  }

  private static void awaitDrains(LDAPConnectionHandler2 handler, int expected) throws Exception
  {
    final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
    while (((Collection<?>) field(handler, "drains")).size() != expected)
    {
      assertTrue(System.currentTimeMillis() < deadline, "the handler did not stop listening");
      Thread.sleep(50);
    }
  }

  private static void awaitClientConnections(LDAPConnectionHandler2 handler, int expected) throws Exception
  {
    final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
    while (handler.getClientConnections().size() != expected)
    {
      assertTrue(System.currentTimeMillis() < deadline, "the handler did not accept the connections");
      Thread.sleep(50);
    }
  }

  /** Waits for a connection handler of the server to accept the connection from the given client port. */
  private static void awaitServerConnection(int clientPort) throws Exception
  {
    final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
    while (true)
    {
      for (ConnectionHandler<?> connectionHandler : DirectoryServer.getConnectionHandlers())
      {
        for (ClientConnection connection : connectionHandler.getClientConnections())
        {
          if (connection.getClientPort() == clientPort)
          {
            return;
          }
        }
      }
      assertTrue(System.currentTimeMillis() < deadline, "the server did not accept the connection");
      Thread.sleep(50);
    }
  }

  private static void awaitStopped(TCPNIOTransport transport) throws InterruptedException
  {
    final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
    while (!transport.isStopped())
    {
      assertTrue(System.currentTimeMillis() < deadline, "the drained transport is still running");
      Thread.sleep(50);
    }
  }

  /** Reads the next message from the client, checks it is the expected notice of disconnection, then the end. */
  private static void assertNoticeOfDisconnection(Socket client, LocalizableMessage reason) throws Exception
  {
    client.setSoTimeout((int) TIMEOUT_MS);
    final LDAPMessage message = new LDAPReader(client).readMessage();
    assertNotNull(message, "the connection was closed without a notice of disconnection");
    final ExtendedResponseProtocolOp notice = message.getExtendedResponseProtocolOp();
    assertEquals(notice.getOID(), NOTICE_OF_DISCONNECTION_OID);
    assertEquals(notice.getResultCode(), LDAPResultCode.UNAVAILABLE, "result code");
    assertEquals(String.valueOf(notice.getErrorMessage()), reason.toString(), "diagnostic message");
    assertEquals(client.getInputStream().read(), -1, "the connection stayed open after the notice");
  }

  /** Returns the prefix of the names of the selector threads of the handler, after checking that some run. */
  private static String selectorThreadPrefix(LDAPConnectionHandler2 handler)
  {
    final String prefix = handler.getConnectionHandlerName() + " Request Handler";
    assertFalse(threadsNamed(prefix).isEmpty(), "no thread is named after the handler: " + prefix);
    return prefix;
  }

  private static void assertThreadsStop(String prefix) throws InterruptedException
  {
    final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
    List<String> left;
    while (!(left = threadsNamed(prefix)).isEmpty())
    {
      assertTrue(System.currentTimeMillis() < deadline, "threads of the stopped handler are still alive: " + left);
      Thread.sleep(100);
    }
  }

  private static void assertSelectorThreads(LDAPConnectionHandlerCfg config, int expected) throws Exception
  {
    final LDAPConnectionHandler2 handler = start(config);
    final String threadPrefix = selectorThreadPrefix(handler);
    try
    {
      final TCPNIOTransport transport = transport(handler);
      assertEquals(transport.getSelectorRunnersCount(), expected, "selector runners");
      assertEquals(transport.getKernelThreadPoolConfig().getMaxPoolSize(), expected, "selector threads");
    }
    finally
    {
      stop(handler);
    }
    assertThreadsStop(threadPrefix);
  }

  private static void restore(String selectors)
  {
    if (selectors != null)
    {
      System.setProperty(SELECTORS_PROPERTY, selectors);
    }
    else
    {
      System.clearProperty(SELECTORS_PROPERTY);
    }
  }

  private static List<String> threadsNamed(String prefix)
  {
    final List<String> names = new ArrayList<>();
    for (Thread thread : Thread.getAllStackTraces().keySet())
    {
      if (thread.isAlive() && thread.getName().startsWith(prefix))
      {
        names.add(thread.getName());
      }
    }
    return names;
  }

  private static TCPNIOTransport transport(LDAPConnectionHandler2 handler) throws Exception
  {
    final TCPNIOTransport transport = (TCPNIOTransport) field(handler, "transport");
    assertNotNull(transport, "the handler has no transport");
    return transport;
  }

  /** Waits for the handler to accept a connection and returns the Grizzly connection behind it. */
  private static TCPNIOConnection acceptedConnection(LDAPConnectionHandler2 handler) throws Exception
  {
    final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
    while (handler.getClientConnections().isEmpty())
    {
      assertTrue(System.currentTimeMillis() < deadline, "the handler did not accept the connection");
      Thread.sleep(50);
    }
    final ClientConnection connection = handler.getClientConnections().iterator().next();
    return (TCPNIOConnection) field(connection, "clientContext", "connection");
  }

  /** Follows a chain of fields declared by the class of each object met. */
  private static Object field(Object target, String... names) throws Exception
  {
    Object value = target;
    for (String name : names)
    {
      final Field field = value.getClass().getDeclaredField(name);
      field.setAccessible(true);
      value = field.get(value);
    }
    return value;
  }

  private static void setField(Object target, String name, Object value) throws Exception
  {
    final Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static LDAPConnectionHandlerCfg configuration(int port, boolean keepAlive, boolean noDelay,
      boolean reuseAddress, Integer numRequestHandlers) throws Exception
  {
    return InitializationUtils.getConfiguration(LDAPConnectionHandlerCfgDefn.getInstance(),
        configurationEntry(port, keepAlive, noDelay, reuseAddress, numRequestHandlers));
  }

  private static Entry configurationEntry(int port, boolean keepAlive, boolean noDelay,
      boolean reuseAddress, Integer numRequestHandlers) throws Exception
  {
    final List<String> lines = new ArrayList<>();
    lines.add("dn: cn=Transport Test Handler,cn=Connection Handlers,cn=config");
    lines.add("objectClass: top");
    lines.add("objectClass: ds-cfg-connection-handler");
    lines.add("objectClass: ds-cfg-ldap-connection-handler");
    lines.add("cn: Transport Test Handler");
    lines.add("ds-cfg-java-class: " + LDAPConnectionHandler2.class.getName());
    lines.add("ds-cfg-enabled: true");
    lines.add("ds-cfg-listen-address: 127.0.0.1");
    lines.add("ds-cfg-listen-port: " + port);
    lines.add("ds-cfg-accept-backlog: 128");
    lines.add("ds-cfg-keep-stats: false");
    lines.add("ds-cfg-use-tcp-keep-alive: " + keepAlive);
    lines.add("ds-cfg-use-tcp-no-delay: " + noDelay);
    lines.add("ds-cfg-allow-tcp-reuse-address: " + reuseAddress);
    lines.add("ds-cfg-buffer-size: " + WRITE_BUFFER_SIZE + " bytes");
    lines.add("ds-cfg-use-ssl: false");
    lines.add("ds-cfg-allow-start-tls: false");
    lines.add("ds-cfg-allow-ldap-v2: false");
    lines.add("ds-cfg-send-rejection-notice: true");
    if (numRequestHandlers != null)
    {
      lines.add("ds-cfg-num-request-handlers: " + numRequestHandlers);
    }
    return TestCaseUtils.makeEntry(lines.toArray(new String[0]));
  }

  private static LDAPConnectionHandler2 start(LDAPConnectionHandlerCfg config) throws Exception
  {
    return start(new LDAPConnectionHandler2(), config);
  }

  private static LDAPConnectionHandler2 start(LDAPConnectionHandler2 handler, LDAPConnectionHandlerCfg config)
      throws Exception
  {
    handler.initializeConnectionHandler(DirectoryServer.getInstance().getServerContext(), config);
    handler.start();
    return handler;
  }

  private static void stop(LDAPConnectionHandler2 handler) throws InterruptedException
  {
    if (!handler.isAlive())
    {
      return;
    }
    handler.processServerShutdown(STOP_REASON);
    handler.finalizeConnectionHandler(STOP_REASON);
    handler.join(TIMEOUT_MS);
    assertFalse(handler.isAlive(), "the connection handler thread is still running");
  }
}
