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
package org.opends.server.replication.server;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.forgerock.opendj.ldap.ModificationType.REPLACE;
import static org.opends.messages.ReplicationMessages.*;
import static org.opends.server.TestCaseUtils.*;
import static org.opends.server.protocols.internal.InternalClientConnection.getRootConnection;
import static org.opends.server.util.CollectionUtils.newArrayList;
import static org.opends.server.util.CollectionUtils.newTreeSet;
import static org.opends.server.util.StaticUtils.*;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.ResultCode;
import org.opends.server.TestCaseUtils;
import org.opends.server.replication.ReplicationTestCase;
import org.opends.server.replication.common.DSInfo;
import org.opends.server.replication.common.RSInfo;
import org.opends.server.replication.common.ServerState;
import org.opends.server.replication.plugin.DummyReplicationDomain;
import org.opends.server.replication.plugin.MultimasterReplication;
import org.opends.server.replication.protocol.MonitorMsg;
import org.opends.server.replication.protocol.MonitorRequestMsg;
import org.opends.server.replication.protocol.ReplSessionSecurity;
import org.opends.server.replication.protocol.ReplServerStartMsg;
import org.opends.server.replication.protocol.ReplicationMsg;
import org.opends.server.replication.protocol.Session;
import org.opends.server.replication.protocol.StopMsg;
import org.opends.server.replication.protocol.TopologyMsg;
import org.opends.server.replication.service.ReplicationBroker;
import org.opends.server.types.HostPort;
import org.opends.server.util.TestTimer;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * Tests what a replication server logs about the replication servers it connects to,
 * through the replication server rather than through the bookkeeping alone.
 * <p>
 * What is reported is decided in two places -- {@code connect()} and the already connected
 * branch of {@code runConnect()} -- and the decision each of them makes is only correct
 * with respect to the other: a test of {@link ReplicationServer.ConnectFailureReporter} on
 * its own passes with either of them deleted, or with any of the conditions an outage used
 * to be closed on put back in front of it.
 * <p>
 * The tests which drive a peer of their own drive one the already connected branch of
 * {@code runConnect()} cannot report anything about, so that {@code connect()} is the only
 * place a recovery can come from: a peer registered with no domain at all, and one
 * registered under an address which is not the one it is configured under. Both shapes end
 * on a session {@code abortStart} closed and on a peer which is connected for no domain,
 * which is what makes them the outages this server has to close without reading either --
 * and, being aborts, the recoveries it must not report as connections.
 * <p>
 * The one case whose peer does end up registered is
 * {@link #aSessionEstablishedAfterAnAnswerWithoutOneIsReported}, where the session is the
 * point: what it pins is that the answer without a session left something for the session
 * to close, which holds wherever the session is reported from.
 * <p>
 * Every test configures the peer it drives, and creates the domain it drives it for, before
 * anything is reported. The connect thread runs {@code retainAll} against the configured
 * peers and the domains of the pass on every pass, so a peer or a domain it does not see
 * has whatever was recorded for it cleared about once a second -- which is a record the
 * test is not allowed to rely on. Where a record is made from the test thread rather than
 * by the connect thread, one whole pass is waited for as well, so that no pass which
 * started before the domain existed is still holding a snapshot without it.
 */
@SuppressWarnings("javadoc")
public class ReplicationServerConnectFailureTest extends ReplicationTestCase
{
  private static final int SOCKET_TIMEOUT_MS = 30000;
  /** How long a peer which is down, or which came back, is waited to be reported within. */
  private static final long REPORT_TIMEOUT_MS = 30000;

  private static final int TOPOLOGY_TIMEOUT_MS = 10000;
  private static final int RS_ID = 8241;
  private static final int PEER_RS_ID = 8242;
  private static final String TRACE_TLS_FAILURES = "org.opends.server.replication.traceTlsFailures";
  private static final DN REPLICATION_PROVIDER =
      DN.valueOf("cn=Multimaster Synchronization,cn=Synchronization Providers,cn=config");

  @DataProvider
  public Object[][] abortedFirstFrames()
  {
    return new Object[][] {
        { "", false, 0 },
        { "", true, 0 },
        { "0", false, 1 },
        { "00000001", false, 1 }
    };
  }

  @Test(dataProvider = "abortedFirstFrames")
  public void logsAnAbortedFirstFrameOnlyAfterReceivingBytes(String frame, boolean reset, int expectedErrors)
      throws Exception
  {
    TestCaseUtils.startServer();
    final int port = TestCaseUtils.findFreePort();
    final DN baseDN = DN.valueOf(TEST_ROOT_DN_STRING);
    final ReplicationServer rs = new ReplicationServer(new ReplServerFakeConfiguration(
        port, "replicationServerFirstFrameDb", 0, RS_ID, 0, 100, null));
    final ReplicationBroker broker = new ReplicationBroker(
        new DummyReplicationDomain(0), new ServerState(), newFakeCfg(baseDN, 8243, port),
        getReplSessionSecurity());
    try
    {
      final String firstFrameError = "category=SYNC severity=ERROR msgID=86 ";
      final List<String> records = errorLogRecordsOf(live -> {
        abortFirstFrame(port, frame, reset);
        if (expectedErrors > 0)
        {
          waitForErrorLogRecord(live, firstFrameError, REPORT_TIMEOUT_MS);
        }
        connect(broker, 0);
        stop(broker);
        rs.shutdown();
      });
      assertThat(countRecordsOf(records, firstFrameError))
          .as("listener errors after receiving %s first-frame bytes, reset=%s", frame.length(), reset)
          .isEqualTo(expectedErrors);
    }
    finally
    {
      try
      {
        stop(broker);
      }
      finally
      {
        remove(rs);
      }
    }
  }

  private static void abortFirstFrame(int port, String frame, boolean reset) throws Exception
  {
    final SSLSocketFactory factory = getServerContext().getCryptoManager()
        .getSslContext("Replication Client", null).getSocketFactory();
    try (Socket socket = new Socket())
    {
      socket.connect(new InetSocketAddress("127.0.0.1", port), SOCKET_TIMEOUT_MS);
      try (SSLSocket tls = (SSLSocket) factory.createSocket(socket, "127.0.0.1", port, false))
      {
        tls.setSoTimeout(SOCKET_TIMEOUT_MS);
        // In a full TLS 1.2 handshake the server sends the last handshake message.
        tls.setEnabledProtocols(new String[] { "TLSv1.2" });
        tls.startHandshake();
        tls.getOutputStream().write(frame.getBytes(US_ASCII));
        tls.getOutputStream().flush();
        if (reset)
        {
          socket.setSoLinger(true, 0);
          socket.close();
        }
        else
        {
          tls.shutdownOutput();
          assertThat(tls.getInputStream().read()).isEqualTo(-1);
        }
      }
    }
  }

  @DataProvider
  public Object[][] delayedPeerReply()
  {
    return new Object[][] { { false, false }, { false, true }, { true, false }, { true, true } };
  }

  @Test(dataProvider = "delayedPeerReply")
  public void aSlowPeerReplyDoesNotDelayAnotherDirectoryServer(boolean delayTopology, boolean generationChanges)
      throws Exception
  {
    TestCaseUtils.startServer();
    final DN baseDN = DN.valueOf(TEST_ROOT_DN_STRING);
    final DN provider = REPLICATION_PROVIDER;
    final int originalTimeout = MultimasterReplication.getConnectionTimeoutMS();
    final int[] ports = TestCaseUtils.findFreePorts(3);
    final int dsId = 8243;
    final int nextDsId = 8244;
    final int observerRsId = 8245;
    final boolean expectTopologyRefresh = delayTopology && !generationChanges;
    final String db = "replicationServerSlowStartReplyDb";
    final HostPort peerAddress = HostPort.valueOf("127.0.0.1:" + ports[1]);
    final CountDownLatch replyPending = new CountDownLatch(1);
    final CountDownLatch sendReply = new CountDownLatch(1);
    final CountDownLatch checkPeerAndClose = new CountDownLatch(1);
    final ExecutorService clients = Executors.newFixedThreadPool(2);
    ReplicationServer rs = null;
    ReplicationBroker current = null;
    ReplicationBroker next = null;
    Session observer = null;
    try (ServerSocket listener = bindPeerPort(ports[1]))
    {
      setConnectionTimeout(provider, SOCKET_TIMEOUT_MS);
      listener.setSoTimeout(SOCKET_TIMEOUT_MS);
      final ReplSessionSecurity security = getReplSessionSecurity();
      rs = new ReplicationServer(new ReplServerFakeConfiguration(
          ports[0], db, 0, RS_ID, 0, 100, newTreeSet()));
      current = new ReplicationBroker(new DummyReplicationDomain(EMPTY_DN_GENID), new ServerState(),
          newFakeCfg(baseDN, dsId, ports[0]), security);
      current.start();
      assertThat(current.isConnected()).isTrue();
      final ReplicationServerDomain domain = rs.getReplicationServerDomain(baseDN);
      final TestTimer registration = new TestTimer.Builder().maxSleep(5, TimeUnit.SECONDS)
          .sleepTimes(50, TimeUnit.MILLISECONDS).toTimer();
      registration.repeatUntilSuccess(() -> assertThat(domain.getConnectedDSs()).containsKey(dsId));
      final long advertisedGeneration = domain.getGenerationId();
      assertThat(advertisedGeneration).isEqualTo(EMPTY_DN_GENID);

      if (expectTopologyRefresh)
      {
        final HostPort observerAddress = HostPort.valueOf("127.0.0.1:" + ports[2]);
        observer = registerPeerFrom(security, ports[0], observerAddress, baseDN, observerRsId);
        registration.repeatUntilSuccess(() -> assertThat(domain.getConnectedRSs()).containsKey(observerRsId));
      }

      final Future<?> peer = clients.submit(() -> {
        try (Socket socket = listener.accept();
             Session session = security.createServerSession(socket, SOCKET_TIMEOUT_MS))
        {
          final ReplicationMsg start = session.receive();
          assertThat(start).isInstanceOf(ReplServerStartMsg.class);
          assertThat(((ReplServerStartMsg) start).getGenerationId()).isEqualTo(advertisedGeneration);
          if (!delayTopology)
          {
            replyPending.countDown();
            assertThat(sendReply.await(SOCKET_TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();
          }
          session.publish(peerStartMsg(peerAddress, baseDN));
          stopEncryptionWith(session, start);
          if (!generationChanges || delayTopology)
          {
            final ReplicationMsg initialTopology = session.receive();
            assertThat(initialTopology).isInstanceOf(TopologyMsg.class);
            if (delayTopology)
            {
              assertThat(((TopologyMsg) initialTopology).getReplicaInfos()).containsKey(dsId).doesNotContainKey(nextDsId);
              replyPending.countDown();
              assertThat(sendReply.await(SOCKET_TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();
            }
            final RSInfo info = new RSInfo(PEER_RS_ID, peerAddress.toString(), -1, (byte) 1, 1);
            session.publish(new TopologyMsg(Collections.<DSInfo>emptyList(), newArrayList(info)));
          }
          if (generationChanges)
          {
            assertThat(session.receive()).isInstanceOf(StopMsg.class);
          }
          else
          {
            assertThat(checkPeerAndClose.await(SOCKET_TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();
            if (expectTopologyRefresh)
            {
              awaitPeerMessage(session, msg -> msg instanceof TopologyMsg
                  && ((TopologyMsg) msg).getReplicaInfos().containsKey(nextDsId), "the post-handshake DS join");
            }
          }
        }
        return null;
      });
      assertThat(rs.applyConfigurationChange(new ReplServerFakeConfiguration(
          ports[0], db, 0, RS_ID, 0, 100, newTreeSet(peerAddress.toString()))).getResultCode())
          .isEqualTo(ResultCode.SUCCESS);
      assertThat(replyPending.await(SOCKET_TIMEOUT_MS, TimeUnit.MILLISECONDS))
          .as("the background RS connector is waiting for the peer reply").isTrue();

      next = new ReplicationBroker(new DummyReplicationDomain(EMPTY_DN_GENID), new ServerState(),
          newFakeCfg(baseDN, nextDsId, ports[0]), security);
      final Future<?> directoryServer = clients.submit(next::start);
      try
      {
        directoryServer.get(8, TimeUnit.SECONDS);
      }
      catch (TimeoutException e)
      {
        throw new AssertionError("the DS handshake waited for the peer RS reply (topology=" + delayTopology + ")", e);
      }
      assertThat(next.isConnected()).isTrue();
      registration.repeatUntilSuccess(() -> assertThat(domain.getConnectedDSs()).containsKeys(dsId, nextDsId));

      if (observer != null)
      {
        awaitPeerMessage(observer, msg -> msg instanceof TopologyMsg
            && ((TopologyMsg) msg).getReplicaInfos().containsKey(nextDsId), "the ordinary DS join broadcast");
        awaitStatusAnalyzerAfterJoin(next.getSession(), nextDsId);
      }

      if (generationChanges)
      {
        final long newGeneration = advertisedGeneration + 1;
        domain.changeGenerationId(newGeneration);
        sendReply.countDown();
        peer.get(SOCKET_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        assertThat(domain.getConnectedRSs()).doesNotContainKey(PEER_RS_ID);
        assertThat(domain.getGenerationId()).isEqualTo(newGeneration);
      }
      else
      {
        if (!delayTopology)
        {
          try (Socket socket = new Socket("127.0.0.1", ports[0]);
               Session crossed = security.createClientSession(socket, SOCKET_TIMEOUT_MS))
          {
            crossed.publish(peerStartMsg(peerAddress, baseDN));
            assertThat(crossed.receive()).as("the incoming RS connection should give way to the outgoing one")
                .isInstanceOf(StopMsg.class);
          }
        }
        sendReply.countDown();
        waitForRegistrationUnder(rs, baseDN, peerAddress, SOCKET_TIMEOUT_MS);
        assertThat(domain.getGenerationId()).isEqualTo(advertisedGeneration);
        checkPeerAndClose.countDown();
        peer.get(SOCKET_TIMEOUT_MS, TimeUnit.MILLISECONDS);
      }
    }
    finally
    {
      sendReply.countDown();
      checkPeerAndClose.countDown();
      try
      {
        close(observer);
        stop(next, current);
        remove(rs);
      }
      finally
      {
        clients.shutdownNow();
        setConnectionTimeout(provider, originalTimeout);
      }
    }
  }

  @Test
  public void aPendingFirstMessageDoesNotDelayAnotherDirectoryServer() throws Exception
  {
    TestCaseUtils.startServer();
    final int originalTimeout = MultimasterReplication.getConnectionTimeoutMS();
    try
    {
      setConnectionTimeout(REPLICATION_PROVIDER, SOCKET_TIMEOUT_MS);
      checkPendingFirstMessage();
    }
    finally
    {
      setConnectionTimeout(REPLICATION_PROVIDER, originalTimeout);
    }
  }

  private void checkPendingFirstMessage() throws Exception
  {
    final DN baseDN = DN.valueOf(TEST_ROOT_DN_STRING);
    final int port = TestCaseUtils.findFreePort();
    final ReplSessionSecurity security = getReplSessionSecurity();
    final ReplicationServer rs = new ReplicationServer(new ReplServerFakeConfiguration(
        port, "replicationServerPendingFirstMessageDb", 0, RS_ID, 0, 100, newTreeSet()));
    final int dsId = 8244;
    final ReplicationBroker ds = new ReplicationBroker(new DummyReplicationDomain(EMPTY_DN_GENID),
        new ServerState(), newFakeCfg(baseDN, dsId, port), security);
    final ExecutorService client = Executors.newSingleThreadExecutor();
    try (Socket socket = new Socket("127.0.0.1", port);
         Session pending = security.createClientSession(socket, SOCKET_TIMEOUT_MS))
    {
      awaitDirectoryServer(ds, client, rs, baseDN, dsId, "the first message of another connection");

      rs.shutdown();
      pending.setSoTimeout(2000);
      assertThatThrownBy(pending::receive).isInstanceOf(IOException.class)
          .isNotInstanceOf(SocketTimeoutException.class);
    }
    finally
    {
      stop(ds);
      remove(rs);
      client.shutdownNow();
    }
  }

  @Test
  public void anIncomingPeerWaitingToSendTopologyDoesNotDelayAnotherDirectoryServer() throws Exception
  {
    TestCaseUtils.startServer();
    final DN baseDN = DN.valueOf(TEST_ROOT_DN_STRING);
    final int[] ports = TestCaseUtils.findFreePorts(2);
    final HostPort peerAddress = HostPort.valueOf("127.0.0.1:" + ports[1]);
    final ReplicationServer rs = new ReplicationServer(new ReplServerFakeConfiguration(
        ports[0], "replicationServerIncomingTopologyDb", 0, RS_ID, 0, 100, newTreeSet()));
    final ReplSessionSecurity security = getReplSessionSecurity();
    final int dsId = 8244;
    final ReplicationBroker ds = new ReplicationBroker(new DummyReplicationDomain(EMPTY_DN_GENID),
        new ServerState(), newFakeCfg(baseDN, dsId, ports[0]), security);
    final int originalTimeout = MultimasterReplication.getConnectionTimeoutMS();
    final ExecutorService client = Executors.newSingleThreadExecutor();
    try
    {
      setConnectionTimeout(REPLICATION_PROVIDER, SOCKET_TIMEOUT_MS);
      rs.getReplicationServerDomain(baseDN, true).changeGenerationId(EMPTY_DN_GENID);
      try (Socket socket = new Socket("127.0.0.1", ports[0]);
           Session peer = security.createClientSession(socket, SOCKET_TIMEOUT_MS))
      {
        peer.publish(peerStartMsg(peerAddress, baseDN));
        assertThat(peer.receive()).isInstanceOf(ReplServerStartMsg.class);
        peer.stopEncryption();

        awaitDirectoryServer(ds, client, rs, baseDN, dsId, "the incoming RS topology");

        final RSInfo info = new RSInfo(PEER_RS_ID, peerAddress.toString(), -1, (byte) 1, 1);
        peer.publish(new TopologyMsg(Collections.<DSInfo>emptyList(), newArrayList(info)));
        assertThat(peer.receive()).isInstanceOf(TopologyMsg.class);
        waitForRegistrationUnder(rs, baseDN, peerAddress, SOCKET_TIMEOUT_MS);
      }
    }
    finally
    {
      try
      {
        stop(ds);
        remove(rs);
      }
      finally
      {
        client.shutdownNow();
        setConnectionTimeout(REPLICATION_PROVIDER, originalTimeout);
      }
    }
  }

  @Test
  public void anIncomingPeerGetsFreshTopologyAfterAGroupChange() throws Exception
  {
    TestCaseUtils.startServer();
    final DN baseDN = DN.valueOf(TEST_ROOT_DN_STRING);
    final int[] ports = TestCaseUtils.findFreePorts(2);
    final int dsId = 8244;
    final int newGroupId = 2;
    final String db = "replicationServerGroupChangeTopologyDb";
    final HostPort peerAddress = HostPort.valueOf("127.0.0.1:" + ports[1]);
    final ReplSessionSecurity security = getReplSessionSecurity();
    final ReplicationServer rs = new ReplicationServer(new ReplServerFakeConfiguration(
        ports[0], db, 0, RS_ID, 0, 100, newTreeSet()));
    final ReplicationBroker ds = new ReplicationBroker(new DummyReplicationDomain(EMPTY_DN_GENID), new ServerState(),
        newFakeCfg(baseDN, dsId, ports[0]), security);
    final int originalTimeout = MultimasterReplication.getConnectionTimeoutMS();
    final ExecutorService configurationExecutor = Executors.newSingleThreadExecutor();
    final CountDownLatch configurationPublished = new CountDownLatch(1);
    final CountDownLatch disconnectOldGroup = new CountDownLatch(1);
    try
    {
      setConnectionTimeout(REPLICATION_PROVIDER, SOCKET_TIMEOUT_MS);
      final ReplicationServerDomain domain = rs.getReplicationServerDomain(baseDN, true);
      domain.initGenerationID(EMPTY_DN_GENID);
      ds.start();
      assertThat(ds.isConnected()).isTrue();
      new TestTimer.Builder().maxSleep(5, TimeUnit.SECONDS).sleepTimes(50, TimeUnit.MILLISECONDS).toTimer()
          .repeatUntilSuccess(() -> assertThat(domain.getConnectedDSs()).containsKey(dsId));
      awaitStatusAnalyzerAfterJoin(ds.getSession(), dsId);

      try (Socket socket = new Socket("127.0.0.1", ports[0]);
           Session peer = security.createClientSession(socket, SOCKET_TIMEOUT_MS))
      {
        final Future<ResultCode> update = configurationExecutor.submit(() -> {
          final Thread configurationThread = Thread.currentThread();
          final ReplServerFakeConfiguration configuration = new ReplServerFakeConfiguration(
              ports[0], db, 0, RS_ID, 0, 100, newTreeSet(), newGroupId, 2000, 5000)
          {
            @Override
            public int getGroupId()
            {
              if (Thread.currentThread() == configurationThread)
              {
                // applyConfigurationChange has published this configuration and is about to disconnect the old group.
                configurationPublished.countDown();
                try
                {
                  assertThat(disconnectOldGroup.await(SOCKET_TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();
                }
                catch (InterruptedException e)
                {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(e);
                }
              }
              return super.getGroupId();
            }
          };
          return rs.applyConfigurationChange(configuration).getResultCode();
        });
        assertThat(configurationPublished.await(SOCKET_TIMEOUT_MS, TimeUnit.MILLISECONDS)).isTrue();
        peer.publish(peerStartMsg(peerAddress, baseDN));
        final ReplicationMsg start = peer.receive();
        assertThat(start).isInstanceOf(ReplServerStartMsg.class);
        assertThat(((ReplServerStartMsg) start).getGroupId()).isEqualTo((byte) newGroupId);
        peer.stopEncryption();

        // The start reply was sent while the old DS was connected. Finish teardown before replying with topology.
        disconnectOldGroup.countDown();
        assertThat(update.get(SOCKET_TIMEOUT_MS, TimeUnit.MILLISECONDS)).isEqualTo(ResultCode.SUCCESS);
        assertThat(domain.getConnectedDSs()).doesNotContainKey(dsId);
        assertThat(domain.getGenerationId()).isEqualTo(EMPTY_DN_GENID);

        final RSInfo info = new RSInfo(PEER_RS_ID, peerAddress.toString(), -1, (byte) 1, 1);
        peer.publish(new TopologyMsg(Collections.<DSInfo>emptyList(), newArrayList(info)));
        awaitPeerMessage(peer, msg -> msg instanceof TopologyMsg
            && !((TopologyMsg) msg).getReplicaInfos().containsKey(dsId), "topology without the disconnected DS");
        waitForRegistrationUnder(rs, baseDN, peerAddress, SOCKET_TIMEOUT_MS);
      }
    }
    finally
    {
      disconnectOldGroup.countDown();
      configurationExecutor.shutdownNow();
      try
      {
        stop(ds);
        remove(rs);
      }
      finally
      {
        setConnectionTimeout(REPLICATION_PROVIDER, originalTimeout);
      }
    }
  }

  private static void awaitStatusAnalyzerAfterJoin(Session ds, int dsId) throws Exception
  {
    // The server starts reading this session after it queues the join. The status analyzer
    // sends the queued topology before it answers this monitor request.
    ds.publish(new MonitorRequestMsg(dsId, RS_ID));
    awaitPeerMessage(ds, msg -> msg instanceof MonitorMsg && ((MonitorMsg) msg).getDestination() == dsId,
        "the monitor reply after the DS join");
  }

  private static void awaitPeerMessage(Session peer, Predicate<ReplicationMsg> matches, String description)
      throws Exception
  {
    final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TOPOLOGY_TIMEOUT_MS);
    long remaining;
    while ((remaining = deadline - System.nanoTime()) > 0)
    {
      peer.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
      try
      {
        if (matches.test(peer.receive()))
        {
          return;
        }
      }
      catch (SocketTimeoutException e)
      {
        throw new AssertionError("Peer did not receive " + description, e);
      }
    }
    throw new AssertionError("Peer did not receive " + description);
  }

  private void awaitDirectoryServer(ReplicationBroker ds, ExecutorService client, ReplicationServer rs,
      DN baseDN, int dsId, String heldReply) throws Exception
  {
    final Future<?> directoryServer = client.submit(ds::start);
    try
    {
      directoryServer.get(8, TimeUnit.SECONDS);
    }
    catch (TimeoutException e)
    {
      throw new AssertionError("the DS handshake waited for " + heldReply, e);
    }
    assertThat(ds.isConnected()).isTrue();
    new TestTimer.Builder().maxSleep(5, TimeUnit.SECONDS).sleepTimes(50, TimeUnit.MILLISECONDS).toTimer()
        .repeatUntilSuccess(() -> assertThat(rs.getReplicationServerDomain(baseDN).getConnectedDSs()).containsKey(dsId));
  }

  @Test
  public void outgoingHandshakeStopsIfThePeerIsRemovedDuringTls() throws Exception
  {
    TestCaseUtils.startServer();
    final DN baseDN = DN.valueOf(TEST_ROOT_DN_STRING);
    final int[] ports = TestCaseUtils.findFreePorts(2);
    final HostPort peerAddress = HostPort.valueOf("127.0.0.1:" + ports[1]);
    final String db = "replicationServerPeerRemovedDuringTlsDb";
    try (ServerSocket listener = bindPeerPort(ports[1]))
    {
      listener.setSoTimeout(SOCKET_TIMEOUT_MS);
      final ReplicationServer rs = new ReplicationServer(new ReplServerFakeConfiguration(
          ports[0], db, 0, RS_ID, 0, 100, newTreeSet(peerAddress.toString())));
      try
      {
        final List<String> records = errorLogRecordsOf(() -> {
          rs.getReplicationServerDomain(baseDN, true);
          try (Socket socket = listener.accept())
          {
            // The configured peer has been selected and dialled. Do not finish TLS until it is removed.
            assertThat(rs.applyConfigurationChange(new ReplServerFakeConfiguration(
                ports[0], db, 0, RS_ID, 0, 100, newTreeSet())).getResultCode()).isEqualTo(ResultCode.SUCCESS);
            try (Session session = getReplSessionSecurity().createServerSession(socket, SOCKET_TIMEOUT_MS))
            {
              assertThat(session.receive()).isInstanceOf(StopMsg.class);
            }
          }
          rs.waitConnections();
          return null;
        });
        assertThat(rs.getReplicationServerDomain(baseDN).getConnectedRSs()).doesNotContainKey(PEER_RS_ID);
        assertThat(countRecordsOf(records, connectErrorPrefix(peerAddress, baseDN))).isZero();
      }
      finally
      {
        remove(rs);
      }
    }
  }

  private void setConnectionTimeout(DN provider, int milliseconds)
  {
    assertThat(getRootConnection().processModify(
        modifyRequest(provider, REPLACE, "ds-cfg-connection-timeout", milliseconds + " ms")).getResultCode())
        .isEqualTo(ResultCode.SUCCESS);
  }

  @Test
  public void tracesEveryFailedTlsAttemptWhenEnabled() throws Exception
  {
    TestCaseUtils.startServer();

    final DN baseDN = DN.valueOf("cn=admin data");
    final int[] ports = TestCaseUtils.findFreePorts(2);
    final HostPort peerAddress = HostPort.valueOf("127.0.0.1:" + ports[1]);
    final String previous = System.getProperty(TRACE_TLS_FAILURES);
    final ExecutorService peerThread = Executors.newSingleThreadExecutor();
    ReplicationServer rs = null;
    try (ServerSocket listener = bindPeerPort(ports[1]))
    {
      listener.setSoTimeout(SOCKET_TIMEOUT_MS);
      final Future<List<Integer>> clients = peerThread.submit(() -> rejectTlsHandshakes(listener, 3));
      rs = new ReplicationServer(new ReplServerFakeConfiguration(
          ports[0], "replicationServerTlsAttemptDb", 0, RS_ID, 0, 100, newTreeSet()));
      final ReplicationServer caller = rs;
      final List<String> records = errorLogRecordsOf(() -> {
        System.clearProperty(TRACE_TLS_FAILURES);
        assertThat(caller.connect(peerAddress, baseDN)).isFalse();
        System.setProperty(TRACE_TLS_FAILURES, "true");
        assertThat(caller.connect(peerAddress, baseDN)).isFalse();
        assertThat(caller.connect(peerAddress, baseDN)).isFalse();
        return null;
      });

      final List<Integer> sourcePorts = clients.get(SOCKET_TIMEOUT_MS, TimeUnit.MILLISECONDS);
      final String diagnostic = "Replication TLS client handshake failed for RS(" + RS_ID
          + ") for domain \"cn=admin data\" from ";
      assertThat(countRecordsOf(records, connectErrorPrefix(peerAddress, baseDN))).isEqualTo(1);
      assertThat(countRecordsOf(records, diagnostic)).isEqualTo(2);
      for (int sourcePort : sourcePorts.subList(1, 3))
      {
        assertTlsAttempt(records, diagnostic, sourcePort, ports[1]);
      }
    }
    finally
    {
      restoreTlsTracing(previous);
      peerThread.shutdownNow();
      remove(rs);
    }
  }

  @Test
  public void tracesFailedTlsAttemptThroughDirectoryServerBroker() throws Exception
  {
    final DN baseDN = DN.valueOf("dc=tls-test");
    final int dsId = 8243;
    final String previous = System.getProperty(TRACE_TLS_FAILURES);
    final ExecutorService peerThread = Executors.newSingleThreadExecutor();
    ReplicationBroker broker = null;
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")))
    {
      listener.setSoTimeout(SOCKET_TIMEOUT_MS);
      final int port = listener.getLocalPort();
      final Future<List<Integer>> clients = peerThread.submit(() -> rejectTlsHandshakes(listener, 1));
      broker = new ReplicationBroker(new DummyReplicationDomain(EMPTY_DN_GENID), new ServerState(),
          newFakeCfg(baseDN, dsId, port), getReplSessionSecurity());
      final ReplicationBroker caller = broker;
      System.setProperty(TRACE_TLS_FAILURES, "true");
      final List<String> records = errorLogRecordsOf(() -> {
        caller.start();
        assertThat(caller.isConnected()).isFalse();
        return null;
      });

      final int sourcePort = clients.get(SOCKET_TIMEOUT_MS, TimeUnit.MILLISECONDS).get(0);
      final String diagnostic = "Replication TLS client handshake failed for DS(" + dsId
          + ") for domain \"" + baseDN + "\" from ";
      assertThat(countRecordsOf(records, diagnostic)).isEqualTo(1);
      assertTlsAttempt(records, diagnostic, sourcePort, port);
    }
    finally
    {
      restoreTlsTracing(previous);
      peerThread.shutdownNow();
      stop(broker);
    }
  }

  private List<Integer> rejectTlsHandshakes(ServerSocket listener, int attempts) throws Exception
  {
    final List<Integer> sourcePorts = new ArrayList<>();
    for (int i = 0; i < attempts; i++)
    {
      try (Socket socket = listener.accept())
      {
        socket.setSoTimeout(SOCKET_TIMEOUT_MS);
        sourcePorts.add(socket.getPort());
        final DataInputStream input = new DataInputStream(socket.getInputStream());
        assertThat(input.readUnsignedByte()).isEqualTo(22); // TLS handshake record
        input.readUnsignedShort(); // TLS record version
        input.readFully(new byte[input.readUnsignedShort()]);
        // A fatal TLS alert with description bad_certificate.
        socket.getOutputStream().write(new byte[] { 21, 3, 3, 0, 2, 2, 42 });
      }
    }
    return sourcePorts;
  }

  private void assertTlsAttempt(List<String> records, String diagnostic, int sourcePort, int port)
  {
    // A dual-stack socket on macOS can render the IPv4 loopback source as IPv6-compatible.
    assertThat(records).anySatisfy(record -> {
      assertThat(record).contains("severity=NOTICE msgID=341 msg=" + diagnostic).endsWith("/127.0.0.1:" + port);
      assertThat(record).containsAnyOf(
          "/127.0.0.1:" + sourcePort + " to ", "/[0:0:0:0:0:0:7f00:1]:" + sourcePort + " to ");
    });
  }

  private void restoreTlsTracing(String previous)
  {
    if (previous == null)
    {
      System.clearProperty(TRACE_TLS_FAILURES);
    }
    else
    {
      System.setProperty(TRACE_TLS_FAILURES, previous);
    }
  }

  /**
   * Tests that a replication server reports a peer it cannot connect to once, and reports
   * the connection which ends that outage.
   * <p>
   * Both servers run their own connect thread, so this goes through {@code runConnect()}:
   * the peer is reported by the connect thread of the server under test, and the
   * connection which ends the outage is reported by whichever of {@code connect()} and the
   * already connected branch wins -- the peer dials back, and either end may connect first.
   */
  @Test
  public void aPeerWhichIsDownIsReportedOnceAndItsReturnIsReported() throws Exception
  {
    TestCaseUtils.startServer();

    final DN baseDN = DN.valueOf(TEST_ROOT_DN_STRING);
    final int[] ports = TestCaseUtils.findFreePorts(2);
    final HostPort peerAddress = HostPort.valueOf("127.0.0.1:" + ports[1]);
    final String restored = NOTE_REPLICATION_SERVER_CONNECT_RESTORED.get(RS_ID, peerAddress, baseDN).toString();

    // Held rather than returned: whatever the capture below throws, these are what the
    // listen ports, the threads and the changelogs of both servers hang on.
    final ReplicationServer[] servers = new ReplicationServer[2];
    try
    {
      final List<String> records = errorLogRecordsOf(live -> {
        /*
         * Built inside the capture: the constructor starts the connect thread, and the
         * failure to reach a peer which is down is reported once for the whole outage, so
         * a report which precedes the capture is a report which never arrives.
         */
        servers[0] = new ReplicationServer(new ReplServerFakeConfiguration(
            ports[0], "replicationServerConnectFailureDb", 0, RS_ID, 0, 100,
            newTreeSet(peerAddress.toString())));
        // The connect thread iterates the domains of this server, so it has nothing to
        // connect for, and nothing to keep a record for, until there is one.
        servers[0].getReplicationServerDomain(baseDN, true);

        waitForErrorLogRecord(live, connectErrorPrefix(peerAddress, baseDN), REPORT_TIMEOUT_MS);

        servers[1] = new ReplicationServer(new ReplServerFakeConfiguration(
            ports[1], "replicationServerConnectFailurePeerDb", 0, PEER_RS_ID, 0, 100,
            newTreeSet(HostPort.localAddress(ports[0]).toString())));
        servers[1].getReplicationServerDomain(baseDN, true);

        waitForErrorLogRecord(live, restored, REPORT_TIMEOUT_MS);
      });

      /*
       * The connect thread retries a peer which is down every second, and it stayed down
       * for as long as the wait above took: one line for the outage, one for its end.
       */
      assertThat(countRecordsOf(records, connectErrorPrefix(peerAddress, baseDN)))
          .as("a peer which stays down should be reported once, not on every retry")
          .isEqualTo(1);
      assertThat(countRecordsOf(records, restored))
          .as("the end of the outage should be reported once")
          .isEqualTo(1);
    }
    finally
    {
      remove(servers[1], servers[0]);
    }
  }

  /**
   * Tests that a peer which stops the handshake it is offered closes the outage reported
   * for it, and is reported reachable without a session rather than connected.
   * <p>
   * The outage is a failure to connect, so what closes it is the peer answering:
   * {@code WARN_REPLICATION_SERVER_CONNECT_ERROR} is reported for the socket and for the
   * session built on it, the handshake throwing nothing of its own. Holding the outage open
   * across an abort silences the peer this server never sees connected under the address it
   * dialled -- the peer registered under an address this configuration does not use, of
   * {@link #aPeerRegisteredUnderAnotherAddressStillClosesItsOutage}, and one protocol
   * version down a peer which negotiates V1, connected and never registered.
   * <p>
   * Reporting it connected instead is the other half of the same line.
   * {@code Session.close()} publishes a {@code StopMsg} for every abort its own end makes
   * and {@code abortStart(null)} logs nothing, so a peer which rejects this server -- its
   * own duplicate server id, a cross connect it resolves against this server, a shutdown
   * under way -- would have "connected" as the last thing this server ever says about it.
   */
  @Test
  public void aPeerWhichStopsTheHandshakeStillClosesItsOutage() throws Exception
  {
    aPeerWhichAnswersClosesItsOutage("replicationServerHandshakeAbortDb",
        (session, received) -> {
          session.publish(new StopMsg());
          // Read until the peer has read the StopMsg and closed its own end: closing this
          // one first would race that read, and turn the abort into a failed handshake.
          session.receive();
        });
  }

  /**
   * Tests that the session a peer establishes after it answered without one is reported.
   * <p>
   * This is the peer restarting, which is the ordinary way into the middle state: its
   * replication port answers before its domains are up, so it stops the handshake, and the
   * handshake which completes seconds later is what an operator is waiting for. The only
   * other line that session writes is
   * {@code logger.debug(INFO_REPLICATION_SERVER_CONNECTION_TO_RS)}, which is the
   * {@code information} severity: the replication log holds it and the error log does not,
   * so a recovery not reported here is a warning left standing over a connection which
   * replicates.
   * <p>
   * What that needs is a record which holds the last state <em>reported</em> rather than
   * whether an outage is open, and it is the call site rather than the bookkeeping which
   * has to hold it: reporting the answer without a session through
   * {@code recordConnected()} passes every test of
   * {@link ReplicationServer.ConnectFailureReporter} and consumes the record all the same.
   * <p>
   * The peer answers on one socket throughout, and the outage is never reopened in
   * between: a peer which stops answering is a new outage, and the session would then close
   * that one instead of the answer without a session, which is what this case is about.
   */
  @Test
  public void aSessionEstablishedAfterAnAnswerWithoutOneIsReported() throws Exception
  {
    TestCaseUtils.startServer();

    final DN baseDN = DN.valueOf(TEST_ROOT_DN_STRING);
    final int[] ports = TestCaseUtils.findFreePorts(2);
    final HostPort peerAddress = HostPort.valueOf("127.0.0.1:" + ports[1]);
    final String reachable =
        WARN_REPLICATION_SERVER_REACHABLE_NO_SESSION.get(RS_ID, peerAddress, baseDN).toString();
    final String connected = NOTE_REPLICATION_SERVER_CONNECT_RESTORED.get(RS_ID, peerAddress, baseDN).toString();

    final ReplicationServer[] servers = new ReplicationServer[1];
    final ExecutorService peerThread = Executors.newSingleThreadExecutor();
    try
    {
      final ReplSessionSecurity security = getReplSessionSecurity();
      // What the peer answers with, flipped once the answer without a session has been
      // reported: the domains of a peer whose port answers come up while it is answering.
      final AtomicBoolean domainsAreUp = new AtomicBoolean();
      final List<String> records = errorLogRecordsOf(live -> {
        servers[0] = new ReplicationServer(new ReplServerFakeConfiguration(
            ports[0], "replicationServerSessionAfterAbortDb", 0, RS_ID, 0, 100,
            newTreeSet(peerAddress.toString())));
        final ReplicationServer rs = servers[0];
        rs.getReplicationServerDomain(baseDN, true);
        // The pass a record made from this thread has to outlive, as in
        // aPeerWhichAnswersClosesItsOutage.
        rs.waitConnections();

        assertThat(rs.connect(peerAddress, baseDN))
            .as("nothing listens on " + peerAddress).isFalse();
        waitForErrorLogRecord(live, connectErrorPrefix(peerAddress, baseDN), REPORT_TIMEOUT_MS);

        final AtomicBoolean serving = new AtomicBoolean(true);
        try (ServerSocket peerSocket = bindPeerPort(ports[1]))
        {
          peerSocket.setSoTimeout(SOCKET_TIMEOUT_MS);
          peerThread.submit(() -> answerEveryHandshake(peerSocket, security, serving,
              (session, received) -> {
                if (!domainsAreUp.get())
                {
                  session.publish(new StopMsg());
                  // Read until the peer has read the StopMsg and closed its own end, as in
                  // aPeerWhichStopsTheHandshakeStillClosesItsOutage.
                  session.receive();
                  return;
                }
                answerWholeHandshake(session, received, peerAddress, baseDN);
              }));

          assertThat(rs.connect(peerAddress, baseDN))
              .as("the peer answers and stops the handshake, so this is no session").isFalse();
          waitForErrorLogRecord(live, reachable, REPORT_TIMEOUT_MS);

          domainsAreUp.set(true);
          /*
           * The return is not asserted: the connect thread dials the same peer, and a
           * session it establishes first leaves this handshake aborting on the handler that
           * session registered. Either of them is the session which ends the middle state,
           * and the record below is what has to report it.
           */
          rs.connect(peerAddress, baseDN);
          waitForErrorLogRecord(live, connected, REPORT_TIMEOUT_MS);
        }
        finally
        {
          serving.set(false);
        }
      });

      assertThat(countRecordsOf(records, connected))
          .as("the session established after the answer without one has to be reported, or the"
              + " warning about a connection which replicates nothing stays the last word about"
              + " a connection which replicates")
          .isEqualTo(1);
      assertThat(countRecordsOf(records, reachable))
          .as("the answer without a session is reported once, however many handshakes the peer"
              + " stops before its domains are up")
          .isEqualTo(1);
      /*
       * What the count above is not enough for: a failure to reach the peer between the two
       * would open an outage of its own, and the session would then be reported for closing
       * that one rather than for closing the answer without a session -- which is the state
       * a record that is merely present or absent cannot hold, and the whole of this case.
       * The peer answers on one socket throughout, so the only failure which can land here
       * is a dial of the connect thread queued behind the handshake below.
       */
      final int reachableAt = indexOfRecord(records, reachable);
      final int connectedAt = indexOfRecord(records, connected);
      assertThat(connectedAt)
          .as("the session is established after the answer without one, not before it")
          .isGreaterThan(reachableAt);
      assertThat(countRecordsOf(records.subList(reachableAt, connectedAt),
              connectErrorPrefix(peerAddress, baseDN)))
          .as("the outage was closed by the answer and not reopened before the session, so the"
              + " session is reported for the answer it follows")
          .isEqualTo(0);
    }
    finally
    {
      peerThread.shutdownNow();
      remove(servers[0]);
    }
  }

  /**
   * Tests that a peer already registered under an address other than the one it is
   * configured under still closes the outage reported for it.
   * <p>
   * This is the peer {@code runConnect()} matches by none of the addresses its handler is
   * known by, and the reason the recovery can be read neither from the address nor from the
   * session. A handler is known by the address its start message names and by the address
   * its session came from ({@code ReplicationServerHandler.setServerAddresses()}), and the
   * peer below names a port this configuration does not use, which both of those carry.
   * Two things follow, and this test drives both: the already connected branch of
   * {@code runConnect()} compares the configured address against two which never match it,
   * so it can close nothing; and the handshake this server offers that same peer runs into
   * a handler holding its server id at another address, which is
   * {@code ERR_DUPLICATE_REPLICATION_SERVER_ID}, an abort of this server rather than of the
   * peer, and a session closed at the end of {@code connect()} for as long as the peer
   * stays where it is.
   * <p>
   * Gating the recovery on either leaves the record of such a peer uncleared for good, and
   * {@code recordFailure()} returns false from then on: the next real outage of it -- the
   * second one counted below -- is not reported at all.
   */
  @Test
  public void aPeerRegisteredUnderAnotherAddressStillClosesItsOutage() throws Exception
  {
    TestCaseUtils.startServer();

    final DN baseDN = DN.valueOf(TEST_ROOT_DN_STRING);
    /*
     * Three ports: the server under test, the address the peer is configured under and
     * answers on, and the address it names and is therefore registered under. The last is
     * never bound -- what such a peer costs is that the configured address matches neither
     * of the two addresses its handler is known by, and a port nothing listens on is that,
     * without a second address to bind.
     */
    final int[] ports = TestCaseUtils.findFreePorts(3);
    final HostPort peerAddress = HostPort.valueOf("127.0.0.1:" + ports[1]);
    final HostPort registeredAs = HostPort.valueOf("127.0.0.1:" + ports[2]);
    final String reachable =
        WARN_REPLICATION_SERVER_REACHABLE_NO_SESSION.get(RS_ID, peerAddress, baseDN).toString();
    final String connected =
        NOTE_REPLICATION_SERVER_CONNECT_RESTORED.get(RS_ID, peerAddress, baseDN).toString();

    final ReplicationServer[] servers = new ReplicationServer[1];
    // Held rather than returned: the registration lasts as long as the session does, and
    // whatever the capture below throws, this is what closes it.
    final Session[] inbound = new Session[1];
    final ExecutorService peerThread = Executors.newSingleThreadExecutor();
    try
    {
      final ReplSessionSecurity security = getReplSessionSecurity();
      final List<String> records = errorLogRecordsOf(live -> {
        servers[0] = new ReplicationServer(new ReplServerFakeConfiguration(
            ports[0], "replicationServerRegisteredAddressDb", 0, RS_ID, 0, 100,
            newTreeSet(peerAddress.toString())));
        final ReplicationServer rs = servers[0];
        rs.getReplicationServerDomain(baseDN, true);
        // The pass a record made from this thread has to outlive, as in
        // aPeerWhichAnswersClosesItsOutage.
        rs.waitConnections();

        assertThat(rs.connect(peerAddress, baseDN))
            .as("nothing listens on " + peerAddress).isFalse();
        waitForErrorLogRecord(live, connectErrorPrefix(peerAddress, baseDN), REPORT_TIMEOUT_MS);

        /*
         * The peer dials this server and completes the handshake from its own side, which
         * is what registers it -- under the address its start message names, not the one it
         * is configured under. Registered before it answers on the configured address, so
         * that every handshake this server offers it from then on, the ones its connect
         * thread offers included, runs into that registration: an attempt which got in
         * before it would abort on the handshake instead, which is the other test.
         */
        inbound[0] = registerPeerFrom(security, ports[0], registeredAs, baseDN, PEER_RS_ID);
        /*
         * Waited for rather than assumed: the server registers the handler after it has
         * sent the topology message the handshake above reads, so the registration lands
         * just behind this thread -- and a handshake which ends any other way registers
         * nothing at all, which would leave this case asserting the abort of the other one.
         */
        waitForRegistrationUnder(rs, baseDN, registeredAs, REPORT_TIMEOUT_MS);

        final AtomicBoolean serving = new AtomicBoolean(true);
        try (ServerSocket peerSocket = bindPeerPort(ports[1]))
        {
          peerSocket.setSoTimeout(SOCKET_TIMEOUT_MS);
          // The peer answers every handshake with a well formed start message naming the
          // address it answers on: what aborts the handshake is the handler it already has
          // with this server, not what it answers here.
          peerThread.submit(() -> answerEveryHandshake(peerSocket, security, serving,
              (session, received) -> {
                session.publish(peerStartMsg(peerAddress, baseDN));
                stopEncryptionWith(session, received);
                session.receive();
              }));

          assertThat(rs.connect(peerAddress, baseDN))
              .as("the domain holds a handler for this server id under another address URL,"
                  + " so the handshake aborts on a duplicate server id instead of connecting")
              .isFalse();
          waitForErrorLogRecord(live, reachable, REPORT_TIMEOUT_MS);
        }
        finally
        {
          serving.set(false);
        }

        // And is gone again, which is a new outage: the previous one was closed.
        assertThat(rs.connect(peerAddress, baseDN))
            .as("nothing listens on " + peerAddress).isFalse();
      });

      assertThat(countRecordsOf(records, reachable))
          .as("the peer answered on the address it is configured under, which ends the outage"
              + " reported for it however it is registered with this server")
          .isEqualTo(1);
      assertThat(countRecordsOf(records, connected))
          .as("the handshake aborted on a duplicate server id, so this server has no session"
              + " with the peer over the address it dialled")
          .isEqualTo(0);
      assertThat(countRecordsOf(records, connectErrorPrefix(peerAddress, baseDN)))
          .as("the outage before the peer answered and the one after it went away again are"
              + " two outages, and the second is only reported because the first was closed:"
              + " a record left behind for a peer registered elsewhere silences it for good")
          .isEqualTo(2);
      /*
       * What makes this the multi homing case rather than the one next door: the three
       * counts above are those of a peer which stops the handshake as well, message 314
       * being reported for every abort. Only the registration under another address URL
       * reaches the duplicate server id, and only this server logs it -- the second phase
       * the other case ends on aborts with no message at all.
       */
      assertThat(countRecordsOf(records, ERR_DUPLICATE_REPLICATION_SERVER_ID.get(
              servers[0].getMonitorInstanceName(), registeredAs, peerAddress, PEER_RS_ID).toString()))
          .as("the outbound handshake should have aborted on the duplicate server id of the"
              + " handler registered under another address, not on an unanswered phase two")
          // Not an exact count: the connect thread dials the same peer while it is answering,
          // and every handshake that peer is offered aborts the same way. What this separates
          // is the path, which is one record against none.
          .isGreaterThanOrEqualTo(1);
    }
    finally
    {
      close(inbound[0]);
      peerThread.shutdownNow();
      remove(servers[0]);
    }
  }

  /**
   * Connects to the replication port of the server under test and completes, from the side
   * of a peer replication server, the handshake which registers that peer with the domain.
   * <p>
   * The registration is what this is for, and the handshake has to reach its end to get it:
   * {@code ReplicationServerHandler.startFromRemoteRS()} registers the handler after the
   * second phase, so the topology message of that phase has to be sent and read back.
   *
   * @param security
   *          The session security to build the client session with.
   * @param port
   *          The replication port of the server under test.
   * @param registeredAs
   *          The address this peer names in its start message, and is therefore registered
   *          under, whatever address it dialled from.
   * @param baseDN
   *          The base DN of the domain to register with.
   * @param serverId
   *          The id announced by the peer.
   * @return The session the registration hangs on, closed by the caller.
   */
  private Session registerPeerFrom(ReplSessionSecurity security, int port, HostPort registeredAs, DN baseDN,
      int serverId) throws Exception
  {
    final Socket socket = new Socket();
    Session session = null;
    try
    {
      socket.setTcpNoDelay(true);
      socket.connect(new InetSocketAddress("127.0.0.1", port), SOCKET_TIMEOUT_MS);
      session = security.createClientSession(socket, SOCKET_TIMEOUT_MS);
      session.publish(peerStartMsg(registeredAs, baseDN, serverId));
      session.receive();
      // The initiator of a session decides whether it is encrypted, and the start message
      // above asked for it not to be: both ends leave the SSL session together, right after
      // the start messages have been exchanged.
      session.stopEncryption();
      /*
       * The second phase: the server reads this one before it sends its own, and registers
       * the handler once it has sent it. The list holds this peer and nothing else --
       * waitAndProcessTopoFromRemoteRS() reads rsInfos.get(0) above protocol version 4, so
       * an empty one ends the handshake on an IndexOutOfBoundsException instead, which is
       * an abort like any other and would leave the peer unregistered.
       */
      final RSInfo peerInfo = new RSInfo(serverId, registeredAs.toString(), -1, (byte) 1, 1);
      session.publish(new TopologyMsg(Collections.<DSInfo> emptyList(), newArrayList(peerInfo)));
      session.receive();
      return session;
    }
    catch (Exception e)
    {
      close(session);
      close(socket);
      throw e;
    }
  }

  /**
   * Answers, from the side of a peer replication server, the whole of the handshake this
   * server offers it, so that {@code ReplicationServerHandler.connect()} completes.
   * <p>
   * The mirror image of {@link #registerPeerFrom}: the initiator of a handshake sends the
   * first start message and the first topology message, so a peer which answers one reads
   * what that one publishes and publishes what it reads. The topology message holds this
   * peer and nothing else, for the reason it holds one there.
   *
   * @param session
   *          The session the handshake is running on.
   * @param received
   *          The {@code ReplServerStartMsg} the server under test sent.
   * @param answersOn
   *          The address this peer answers on, which is what its start message names and
   *          what it is therefore registered under.
   * @param baseDN
   *          The base DN of the domain the handshake is for.
   */
  private void answerWholeHandshake(Session session, ReplicationMsg received, HostPort answersOn, DN baseDN)
      throws Exception
  {
    session.publish(peerStartMsg(answersOn, baseDN));
    stopEncryptionWith(session, received);
    // The second phase: the server under test sends its topology message before it waits
    // for one, so this is read before the answer to it is published.
    session.receive();
    final RSInfo peerInfo = new RSInfo(PEER_RS_ID, answersOn.toString(), -1, (byte) 1, 1);
    session.publish(new TopologyMsg(Collections.<DSInfo> emptyList(), newArrayList(peerInfo)));
    /*
     * Read once more before the session is closed under this, as every answer here does:
     * the server under test registers the handler, reads the topology message above and
     * starts the session's threads after this peer has published it, and closing this end
     * inside that would abort the handshake this case needs completed. Returning once the
     * session has something on it, rather than holding it for good, is what keeps this peer
     * answering: it serves one connection at a time, and the connect thread dials it too.
     */
    session.receive();
  }

  /**
   * Waits for the domain of the provided server to hold a handler for the fake peer under
   * the provided address URL.
   * <p>
   * That handler is what makes the outbound handshake of the case reach
   * {@code ERR_DUPLICATE_REPLICATION_SERVER_ID}: the server ids match and the address URLs
   * do not. Without it the handshake ends on the second phase instead, which is an abort as
   * well and reports the same message -- the case would pass while pinning the wrong path.
   *
   * @param rs
   *          The server under test.
   * @param baseDN
   *          The base DN of the domain the peer registered with.
   * @param registeredAs
   *          The address URL the peer is expected to be registered under.
   * @param timeoutMs
   *          How long to wait for the registration, in milliseconds.
   */
  private void waitForRegistrationUnder(ReplicationServer rs, DN baseDN, HostPort registeredAs, long timeoutMs)
      throws Exception
  {
    final long deadline = System.currentTimeMillis() + timeoutMs;
    ReplicationServerHandler registered;
    while (true)
    {
      registered = rs.getReplicationServerDomain(baseDN).getConnectedRSs().get(PEER_RS_ID);
      if (registered != null || System.currentTimeMillis() > deadline)
      {
        break;
      }
      Thread.sleep(50);
    }
    assertThat(registered).as("the peer should have registered with the domain").isNotNull();
    assertThat(registered.getServerAddressURL())
        .as("the peer should be registered under the address its start message named, which is"
            + " not the one it is configured under")
        .isEqualTo(registeredAs.toString());
  }

  /**
   * Returns the start message of a fake peer, naming the provided address.
   * <p>
   * A generation id of -1 leaves the one of the domain alone: a positive one would be
   * adopted by the handshake, which is a change none of these tests is about.
   */
  private ReplServerStartMsg peerStartMsg(HostPort address, DN baseDN)
  {
    return peerStartMsg(address, baseDN, PEER_RS_ID);
  }

  private ReplServerStartMsg peerStartMsg(HostPort address, DN baseDN, int serverId)
  {
    return new ReplServerStartMsg(serverId, address.toString(), baseDN, 100,
        new ServerState(), -1, false, (byte) 1, 5000);
  }

  /**
   * Leaves the SSL session when the sender of the provided start message does.
   * <p>
   * Both ends leave it together, and what a start message asks for is what its sender does
   * itself: reading the next message on the other stream would be reading a stream nothing
   * is written to.
   */
  private void stopEncryptionWith(Session session, ReplicationMsg startMsg) throws Exception
  {
    if (!((ReplServerStartMsg) startMsg).getSSLEncryption())
    {
      session.stopEncryption();
    }
  }

  /**
   * Reports a peer which is down, has every handshake it is offered answered by the
   * provided answer, and asserts that the outage was reported once, closed once, and
   * reported again once the peer was gone -- the last of which is only reachable because
   * the first was closed.
   * <p>
   * {@code connect()} is driven from the test thread so that each pass is one the test
   * names, but the connect thread of the server drives it too, for the same peer. What
   * makes the counts exact is not that the other thread is kept out of them: it is that
   * {@link ReplicationServer.ConnectFailureReporter} is idempotent in both directions, so
   * while the record is held every failure the connect thread adds is one the record
   * already holds, and while it is cleared every recovery it reports is one already
   * reported. The pass waited for below is what the counts do need, so that the
   * {@code retainAll} at the end of a pass which started without the domain cannot erase
   * the record they are about. The blacklist {@code runConnect()} keeps is local to it and
   * written only from its own failures, so the calls made here do not feed it.
   *
   * @param dbName
   *          The changelog directory of the server under test, which is its own.
   * @param answer
   *          How the peer answers the handshake this server offers it.
   */
  private void aPeerWhichAnswersClosesItsOutage(String dbName, PeerHandshake answer) throws Exception
  {
    TestCaseUtils.startServer();

    final DN baseDN = DN.valueOf(TEST_ROOT_DN_STRING);
    final int[] ports = TestCaseUtils.findFreePorts(2);
    final HostPort peerAddress = HostPort.valueOf("127.0.0.1:" + ports[1]);
    final String reachable =
        WARN_REPLICATION_SERVER_REACHABLE_NO_SESSION.get(RS_ID, peerAddress, baseDN).toString();
    final String connected = NOTE_REPLICATION_SERVER_CONNECT_RESTORED.get(RS_ID, peerAddress, baseDN).toString();

    final ReplicationServer[] servers = new ReplicationServer[1];
    final ExecutorService peerThread = Executors.newSingleThreadExecutor();
    try
    {
      final ReplSessionSecurity security = getReplSessionSecurity();
      final List<String> records = errorLogRecordsOf(live -> {
        servers[0] = new ReplicationServer(new ReplServerFakeConfiguration(
            ports[0], dbName, 0, RS_ID, 0, 100, newTreeSet(peerAddress.toString())));
        final ReplicationServer rs = servers[0];
        rs.getReplicationServerDomain(baseDN, true);
        /*
         * Wait for one whole pass of the connect thread before recording anything from
         * here. runConnect() snapshots the domains at the top of a pass and runs retainAll
         * against that snapshot at the bottom, so a pass which started before the domain
         * existed ends by clearing every record held for it -- including one this thread
         * would have made in between, which is the record the assertions below are about.
         */
        rs.waitConnections();

        assertThat(rs.connect(peerAddress, baseDN))
            .as("nothing listens on " + peerAddress).isFalse();
        waitForErrorLogRecord(live, connectErrorPrefix(peerAddress, baseDN), REPORT_TIMEOUT_MS);

        // The peer answers, and the handshake ends without a connection: the outage is over
        // and there is no session, which are two things rather than one.
        final AtomicBoolean serving = new AtomicBoolean(true);
        try (ServerSocket peerSocket = bindPeerPort(ports[1]))
        {
          peerSocket.setSoTimeout(SOCKET_TIMEOUT_MS);
          // Every connection is answered, not just the one below: the connect thread dials
          // the same peer, and a handshake left unanswered would time out rather than abort.
          peerThread.submit(() -> answerEveryHandshake(peerSocket, security, serving, answer));
          assertThat(rs.connect(peerAddress, baseDN))
              .as("a handshake which ends without a connection is not a connection, and a peer"
                  + " which answers with an abort every second is left alone for a few passes"
                  + " like one which does not answer at all").isFalse();
          waitForErrorLogRecord(live, reachable, REPORT_TIMEOUT_MS);
        }
        finally
        {
          serving.set(false);
        }

        // And is gone again, which is a new outage: the previous one was closed.
        assertThat(rs.connect(peerAddress, baseDN))
            .as("nothing listens on " + peerAddress).isFalse();
      });

      assertThat(countRecordsOf(records, reachable))
          .as("a peer which answers on its replication port ends the outage reported for it,"
              + " and this peer registers with no domain: the already connected branch of"
              + " runConnect() can report nothing about it, so connect() is the only place"
              + " this can have come from")
          .isEqualTo(1);
      assertThat(countRecordsOf(records, connected))
          .as("this peer has no replication session with this server, and reporting it"
              + " connected would leave that as the last thing said about a domain which"
              + " replicates nothing over it")
          .isEqualTo(0);
      assertThat(countRecordsOf(records, connectErrorPrefix(peerAddress, baseDN)))
          .as("the outage before the peer answered and the one after it went away again are"
              + " two outages, and the second is only reported because the first was closed:"
              + " a record left behind for a peer which answered silences it for good")
          .isEqualTo(2);
    }
    finally
    {
      peerThread.shutdownNow();
      remove(servers[0]);
    }
  }

  /**
   * Returns what every report of a failure to connect to the provided peer for the
   * provided domain starts with, which is the message up to the cause: the cause differs
   * between a peer which refuses a connection and one which resets it.
   */
  private String connectErrorPrefix(HostPort peer, DN baseDN)
  {
    final String message = WARN_REPLICATION_SERVER_CONNECT_ERROR.get(RS_ID, peer, baseDN, "").toString();
    return message.substring(0, message.indexOf(baseDN.toString()) + baseDN.toString().length());
  }

  /**
   * Returns where the first record holding the provided text sits in the provided error
   * log, for the assertions which are about the order of two records rather than about how
   * many there are: a count cannot tell a recovery which closed what a case is about from
   * one which closed something that happened in between.
   */
  private int indexOfRecord(List<String> records, String contained)
  {
    for (int i = 0; i < records.size(); i++)
    {
      if (records.get(i).contains(contained))
      {
        return i;
      }
    }
    throw new AssertionError(
        "the error log should hold \"" + contained + "\", but it holds: " + records);
  }

  /** Binds the provided port the way {@code TestCaseUtils} binds the ones it hands out. */
  private ServerSocket bindPeerPort(int port) throws Exception
  {
    final ServerSocket socket = new ServerSocket();
    socket.setReuseAddress(true);
    socket.bind(new InetSocketAddress(port));
    return socket;
  }

  /**
   * Answers the {@code ReplServerStartMsg} of every handshake offered to the provided
   * socket with the provided answer, until that socket is closed.
   * <p>
   * Every connection is answered rather than only the one a test drives: the connect thread
   * of the server dials the same peer, and a handshake left unanswered would end on the
   * connection timeout rather than on the answer, which is a different failure and a far
   * slower one.
   */
  private void answerEveryHandshake(ServerSocket peerSocket, ReplSessionSecurity security,
      AtomicBoolean serving, PeerHandshake answer)
  {
    while (serving.get() && !peerSocket.isClosed())
    {
      Socket accepted = null;
      Session session = null;
      try
      {
        accepted = peerSocket.accept();
        accepted.setTcpNoDelay(true);
        session = security.createServerSession(accepted, SOCKET_TIMEOUT_MS);
        answer.answer(session, session.receive());
      }
      catch (Exception ignored)
      {
        // Every answer ends by reading what the peer sends next, or does not send, and what
        // ends that read is the peer closing its own end. What ends this loop is the socket
        // being closed under the accept() above.
      }
      finally
      {
        close(session);
        close(accepted);
      }
    }
  }

  /** How a fake peer answers the {@code ReplServerStartMsg} a handshake starts with. */
  @FunctionalInterface
  private interface PeerHandshake
  {
    /**
     * Answers the provided start message on the provided session, and returns when the
     * handshake is over: the session is closed under it afterwards.
     *
     * @param session
     *          The session the handshake is running on.
     * @param received
     *          The {@code ReplServerStartMsg} the server under test sent.
     * @throws Exception
     *           When the session ends, which every answer here ends by waiting for.
     */
    void answer(Session session, ReplicationMsg received) throws Exception;
  }
}
