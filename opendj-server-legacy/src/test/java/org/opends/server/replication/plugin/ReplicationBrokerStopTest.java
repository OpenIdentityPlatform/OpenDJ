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
package org.opends.server.replication.plugin;

import static java.util.concurrent.TimeUnit.*;

import static org.forgerock.opendj.ldap.ModificationType.*;
import static org.opends.messages.ReplicationMessages.ERR_INIT_REJECTED_SESSION_STOPPING;
import static org.opends.messages.ReplicationMessages.WARN_HEARTBEAT_FAILURE;
import static org.opends.messages.ReplicationMessages.WARN_REPLICATION_SERVER_BADLY_DISCONNECTED;
import static org.opends.messages.ReplicationMessages.WARN_TIMEOUT_CONNECTING_TO_RS;
import static org.opends.server.TestCaseUtils.*;
import static org.opends.server.protocols.internal.InternalClientConnection.*;
import static org.opends.server.protocols.internal.Requests.*;
import static org.testng.Assert.*;

import java.io.EOFException;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.forgerock.opendj.config.server.ConfigChangeResult;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.ResultCode;
import org.opends.server.TestCaseUtils;
import org.opends.server.api.LocalBackend;
import org.opends.server.core.DirectoryServer;
import org.opends.server.plugins.PausePreParsePlugin;
import org.opends.server.plugins.ShortCircuitPlugin;
import org.opends.server.replication.ReplicationTestCase;
import org.opends.server.replication.common.AssuredMode;
import org.opends.server.replication.common.CSN;
import org.opends.server.replication.common.CSNGenerator;
import org.opends.server.replication.common.DSInfo;
import org.opends.server.replication.common.RSInfo;
import org.opends.server.replication.common.ServerState;
import org.opends.server.replication.common.ServerStatus;
import org.opends.server.replication.protocol.AckMsg;
import org.opends.server.replication.protocol.DeleteMsg;
import org.opends.server.replication.protocol.DoneMsg;
import org.opends.server.replication.protocol.EntryMsg;
import org.opends.server.replication.protocol.HeartbeatMsg;
import org.opends.server.replication.protocol.InitializeRequestMsg;
import org.opends.server.replication.protocol.InitializeTargetMsg;
import org.opends.server.replication.protocol.LDAPUpdateMsg;
import org.opends.server.replication.protocol.ModifyMsg;
import org.opends.server.replication.protocol.MonitorMsg;
import org.opends.server.replication.protocol.MonitorRequestMsg;
import org.opends.server.replication.protocol.ProtocolVersion;
import org.opends.server.replication.protocol.ReplServerStartMsg;
import org.opends.server.replication.protocol.ReplSessionSecurity;
import org.opends.server.replication.protocol.ReplicaOfflineMsg;
import org.opends.server.replication.protocol.ReplicationMsg;
import org.opends.server.replication.protocol.ServerStartMsg;
import org.opends.server.replication.protocol.Session;
import org.opends.server.replication.protocol.StartSessionMsg;
import org.opends.server.replication.protocol.StopMsg;
import org.opends.server.replication.protocol.TopologyMsg;
import org.opends.server.replication.protocol.WindowMsg;
import org.opends.server.replication.protocol.WindowProbeMsg;
import org.opends.server.replication.service.DSRSShutdownSync;
import org.opends.server.replication.service.ReplicationBroker;
import org.opends.server.replication.service.ReplicationDomain;
import org.opends.server.types.OperationType;
import org.opends.server.types.operation.PreParseModifyOperation;
import org.opends.server.util.CronExecutorService;
import org.opends.server.util.TestTimer;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * Tests that the broker of a domain can be stopped while its replication server keeps the session
 * up and takes no update from it, and that the stop gives up no more than it has to.
 * <p>
 * The replication server returns window credit as its reader takes the updates of the session, and
 * the same reader answers a window probe, while its heartbeats come from a thread of their own: a
 * reader held up leaves the window closed on a session the domain sees alive. A publish then waits
 * for credit with nothing but the stop of the broker to end it, and stop() publishes the replica
 * offline message - which needs credit as well, and the lock of the pending changes a local change
 * is pushed under - before it sets the flag which ends that wait.
 * <p>
 * A replication server which reads nothing of the session holds the stop as well, once the socket
 * buffers are full: a write then blocks in the socket, with the locks it is made under, and only
 * the close of the socket ends it. A replication server which is gone altogether, heartbeats
 * included, holds that write with no stop at all: the heartbeat monitor has to close the session
 * the same way.
 * <p>
 * The stop gives the replication server the connection timeout of the replication provider to give
 * credit, and as long again to read what was written. The suite sets it to 30 seconds: the cases run
 * with {@link #SHORT_CONNECTION_TIMEOUT_MS}, and those which need another one set it for their own
 * run.
 */
@SuppressWarnings("javadoc")
public class ReplicationBrokerStopTest extends ReplicationTestCase
{
  private static final int DS_ID = 1;
  private static final int OTHER_DS_ID = 3;
  private static final DN PROVIDER_DN =
      DN.valueOf("cn=Multimaster Synchronization,cn=Synchronization Providers,cn=config");
  /** The connection timeout the cases run with, unless they set their own. */
  private static final long SHORT_CONNECTION_TIMEOUT_MS = 2000;
  /**
   * A connection timeout longer than the shipped default of 5 seconds, and far longer than what a
   * replication server which is only slow needs in these cases to give credit.
   */
  private static final long LONG_CONNECTION_TIMEOUT_MS = 6000;
  /** The window of a replication server whose cases need no wait for credit: the default one. */
  private static final int LARGE_WINDOW = 100000;
  /**
   * The size of the messages a case writes until the socket buffers are full, in bytes or in
   * characters: a few dozen of them fill the buffers a loopback connection gets on its own.
   */
  private static final int LARGE_MESSAGE_SIZE = 256 * 1024;
  /** How many of those messages a case writes at most before it reports that no write blocks. */
  private static final int MAX_LARGE_MESSAGES = 400;
  /** Heartbeat interval negotiated by the domain in the lost-server test. */
  private static final long HEARTBEAT_INTERVAL_MS = 4000;
  /** A value which makes a change of the description one of those messages. */
  private static final String LARGE_VALUE = "x".repeat(LARGE_MESSAGE_SIZE);

  private final DN baseDN = DN.valueOf(TEST_ROOT_DN_STRING);
  private long connectionTimeoutOfTheSuiteMS;

  @BeforeClass
  public void shortenTheConnectionTimeout()
  {
    connectionTimeoutOfTheSuiteMS = MultimasterReplication.getConnectionTimeoutMS();
    setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
  }

  @AfterClass(alwaysRun = true)
  public void restoreTheConnectionTimeout()
  {
    setConnectionTimeout(connectionTimeoutOfTheSuiteMS);
  }

  /**
   * With the only credit of the window spent, the replica offline message stop() publishes finds
   * none: the disable has to end all the same, and the message is given up rather than written -
   * once the replication server had the connection timeout, as it is configured, to give credit.
   * The announcement of the message is withdrawn, and the session is ended in order: a wait for
   * credit, which gives up by itself, is no reason to close it as a failed one.
   */
  @Test(timeOut = 120_000)
  public void aDisableEndsWhenTheReplicationServerGivesNoCredit() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer();
    final DSRSShutdownSync shutdownSync = shutdownSync();
    CSN previousAnnouncement = null;
    Thread disabling = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(rs);

      // The only credit of the window goes to a change of our own.
      assertEquals(replaceDescription("first"), ResultCode.SUCCESS);
      rs.waitForUpdates(1);
      final CSN firstChange = rs.receivedUpdateCSNs().get(0);
      // The previous domain used the same clock tick and had a higher sequence number.
      previousAnnouncement = new CSN(firstChange.getTime(), firstChange.getSeqnum() + 2, DS_ID);
      final CompletableFuture<CSN> announcementAtFirstProbe = new CompletableFuture<>();
      rs.onFirstWindowProbe = () -> {
        announcementAtFirstProbe.complete(offlineAnnouncementOfTheReplica());
        return null;
      };
      shutdownSync.replicaOfflineMsgSent(baseDN, previousAnnouncement);

      final long beforeTheDisable = System.nanoTime();
      disabling = startThread("disable", domain::disable);
      final CSN stopAnnouncement = announcementAtFirstProbe.get(10, SECONDS);
      assertNotNull(stopAnnouncement, "the stop must announce going offline before waiting for credit");
      assertFalse(previousAnnouncement.equals(stopAnnouncement), "the stop must announce its own CSN");
      disabling.join(stopBoundMS());
      final long disableMS = NANOSECONDS.toMillis(System.nanoTime() - beforeTheDisable);
      assertFalse(disabling.isAlive(),
          "disable() waits for window credit a replication server which takes no update does not give");
      assertTrue(disableMS >= LONG_CONNECTION_TIMEOUT_MS, "disable() gave the replication server " + disableMS
          + " ms to give credit, not the connection timeout of " + LONG_CONNECTION_TIMEOUT_MS + " ms");
      rs.waitForTheSessionToEnd();
      assertEquals(rs.count(ReplicaOfflineMsg.class), 0, "the replica offline message was written with no credit");
      assertEquals(rs.count(StopMsg.class), 1, "the session was closed as a failed one, not ended in order");

      final CSN remainingAnnouncement = offlineAnnouncementOfTheReplica();
      assertTrue(remainingAnnouncement == null || previousAnnouncement.equals(remainingAnnouncement),
          "expected the stop to withdraw " + stopAnnouncement + ", but found " + remainingAnnouncement);
    }
    finally
    {
      try
      {
        cleanUp(rs, disabling);
      }
      finally
      {
        if (previousAnnouncement != null)
        {
          shutdownSync.replicaOfflineMsgNotSent(baseDN, previousAnnouncement);
        }
        setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
      }
    }
  }

  /**
   * With no connection timeout, a connection waits for its replication server for as long as it
   * takes, and so does a stop for credit: the replica offline message waits past its first wait for
   * credit and past the deadline a stop would have with the shipped default of 5 seconds, and it
   * goes out once the credit comes.
   */
  @Test(timeOut = 120_000)
  public void withNoConnectionTimeoutAStopWaitsForTheCredit() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    setConnectionTimeout(0);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer();
    Thread disabling = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(rs);
      assertEquals(replaceDescription("first"), ResultCode.SUCCESS);
      rs.waitForUpdates(1);

      final long beforeTheDisable = System.nanoTime();
      disabling = startThread("disable", domain::disable);
      // A probe follows each wait for credit which found none, unless the publish gave up after it.
      rs.waitForWindowProbes(2);
      Thread.sleep(Math.max(0,
          LONG_CONNECTION_TIMEOUT_MS + 1000 - NANOSECONDS.toMillis(System.nanoTime() - beforeTheDisable)));
      assertTrue(disabling.isAlive(), "with no connection timeout, the stop gave the replica offline message up");

      rs.giveCredit(1);
      disabling.join(stopBoundMS());
      assertFalse(disabling.isAlive(), "disable() did not end once the replication server gave credit");
      rs.waitForTheSessionToEnd();
      assertEquals(rs.count(ReplicaOfflineMsg.class), 1, "the replica offline message was given up");
    }
    finally
    {
      cleanUp(rs, disabling);
      setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
    }
  }

  /**
   * A local change which waits for credit holds the lock of the pending changes, which stop() needs
   * to publish the replica offline message: the disable has to end the wait rather than wait for
   * it, and the change ends with it.
   */
  @Test(timeOut = 120_000)
  public void aDisableEndsWhileALocalChangeWaitsForCredit() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer();
    Thread writer = null;
    Thread disabling = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(rs);
      assertEquals(replaceDescription("first"), ResultCode.SUCCESS);
      rs.waitForUpdates(1);

      final AtomicReference<ResultCode> second = new AtomicReference<>();
      writer = startThread("writer", () -> second.set(replaceDescription("second")));
      // A probe is sent only by a publish which waited for credit and found the window closed.
      rs.waitForWindowProbes(1);

      disabling = startThread("disable", domain::disable);
      disabling.join(stopBoundMS());
      assertFalse(disabling.isAlive(),
          "disable() waits for a local change which waits for window credit under the lock it needs");
      writer.join(stopBoundMS());
      assertFalse(writer.isAlive(), "the local change still waits for credit on a stopped broker");
      assertEquals(second.get(), ResultCode.SUCCESS);
    }
    finally
    {
      cleanUp(rs, disabling, writer);
    }
  }

  /**
   * A replication server which is only slow gives the credit before the stop gives up on it: the
   * change which waited for credit under the lock goes out, and the replica offline message after
   * it, as they did before a stop could give anything up.
   */
  @Test(timeOut = 120_000)
  public void aStopPublishesWhatTheReplicationServerTakesInTime() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    // The credit comes about a second into the stop: well within the time the stop gives.
    setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer();
    Thread writer = null;
    Thread disabling = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(rs);
      assertEquals(replaceDescription("first"), ResultCode.SUCCESS);
      rs.waitForUpdates(1);

      final AtomicReference<ResultCode> second = new AtomicReference<>();
      writer = startThread("writer", () -> second.set(replaceDescription("second")));
      rs.waitForWindowProbes(1);
      disabling = startThread("disable", domain::disable);
      waitForTheOfflineMessageToWaitForTheLock(disabling);

      // The change keeps waiting for credit well into the stop: two more waits of it.
      rs.waitForWindowProbes(rs.count(WindowProbeMsg.class) + 2);
      rs.giveCredit(2);

      disabling.join(stopBoundMS());
      assertFalse(disabling.isAlive(), "disable() did not end once the replication server gave credit");
      writer.join(stopBoundMS());
      assertEquals(second.get(), ResultCode.SUCCESS);
      rs.waitForTheSessionToEnd();
      assertEquals(rs.count(LDAPUpdateMsg.class), 2, "the change which waited for credit was given up");
      assertEquals(rs.count(ReplicaOfflineMsg.class), 1, "the replica offline message was given up");
      final List<Class<?>> updates = rs.receivedUpdates();
      assertEquals(updates.get(updates.size() - 1), ReplicaOfflineMsg.class,
          "the replica offline message has to come after the changes before it: " + updates);
    }
    finally
    {
      cleanUp(rs, disabling, writer);
      setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
    }
  }

  /**
   * Once the stop gave a change up, the broker writes nothing more: the replica offline message
   * carries the newest CSN of the replica, and written after a change it gave up it tells the
   * replication server that the replica has nothing more to send up to that CSN. A broker started
   * again finds the replica ahead of its replication server, and the recovery of its session
   * publishes the change given up; then it writes as before.
   */
  @Test(timeOut = 120_000)
  public void nothingIsWrittenAfterAChangeTheStopGaveUp() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    // The stop waits for the lock until the change gives up: long enough for the case to see it.
    setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer();
    Thread writer = null;
    Thread disabling = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(rs);
      assertEquals(replaceDescription("first"), ResultCode.SUCCESS);
      rs.waitForUpdates(1);

      final AtomicReference<ResultCode> second = new AtomicReference<>();
      writer = startThread("writer", () -> second.set(replaceDescription("second")));
      rs.waitForWindowProbes(1);
      disabling = startThread("disable", domain::disable);
      waitForTheOfflineMessageToWaitForTheLock(disabling);

      /* The change is given up, and credit comes right after it: a stop which went on writing would
       * still wait for it, while one which writes nothing may have ended the session already. */
      writer.join(stopBoundMS());
      assertFalse(writer.isAlive(), "the local change still waits for credit on a stopped broker");
      rs.giveCreditIfTheSessionIsUp(1);

      disabling.join(stopBoundMS());
      assertFalse(disabling.isAlive(), "disable() waits for window credit");
      rs.waitForTheSessionToEnd();
      assertEquals(rs.count(LDAPUpdateMsg.class), 1);
      assertEquals(rs.count(ReplicaOfflineMsg.class), 0,
          "the replica offline message was written after a change the stop gave up");

      /* That is over once the broker is started again. The replication server has only the first
       * change, and the domain the second as well: the recovery of the new session republishes it,
       * with the credit of the window of that session. */
      domain.enable();
      waitForConnection(domain);
      rs.waitForUpdates(2);
      final List<CSN> csns = rs.receivedUpdateCSNs();
      assertTrue(csns.get(1).isNewerThan(csns.get(0)) && csns.get(1).getServerId() == DS_ID,
          "the change the stop gave up was not republished: " + csns);
      waitForTheRecoveryToEnd();

      rs.giveCredit(1);
      assertEquals(replaceDescription("third"), ResultCode.SUCCESS);
      rs.waitForUpdates(3);
    }
    finally
    {
      cleanUp(rs, disabling, writer);
      setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
    }
  }

  /**
   * A restart of the session stops the broker as a disable does, and the change the stop gives up
   * is republished by the recovery of the next session. Unlike enable(), which loads the state of
   * the domain again and repairs it from the historical information of the entries, a restart
   * keeps the state in memory: the change is known to be missing only if that state took it
   * although the broker did not write it.
   */
  @Test(timeOut = 120_000)
  public void aSessionRestartRepublishesTheChangeTheStopGaveUp() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer();
    Thread writer = null;
    Thread restarting = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(rs);
      assertEquals(replaceDescription("first"), ResultCode.SUCCESS);
      rs.waitForUpdates(1);

      final AtomicReference<ResultCode> second = new AtomicReference<>();
      writer = startThread("writer", () -> second.set(replaceDescription("second")));
      rs.waitForWindowProbes(1);
      restarting = startThread("restart", domain::restartService);
      restarting.join(stopBoundMS());
      assertFalse(restarting.isAlive(), "the restart of the session waits for window credit");
      writer.join(stopBoundMS());
      assertEquals(second.get(), ResultCode.SUCCESS);

      waitForConnection(domain);
      rs.waitForUpdates(2);
      final List<CSN> csns = rs.receivedUpdateCSNs();
      assertTrue(csns.get(1).isNewerThan(csns.get(0)) && csns.get(1).getServerId() == DS_ID,
          "the change the stop gave up was not republished: " + csns);
      assertEquals(rs.count(ReplicaOfflineMsg.class), 0,
          "the replica offline message was written after a change the stop gave up");
      waitForTheRecoveryToEnd();

      rs.giveCredit(1);
      assertEquals(replaceDescription("third"), ResultCode.SUCCESS);
      rs.waitForUpdates(3);
    }
    finally
    {
      cleanUp(rs, restarting, writer);
    }
  }

  @DataProvider
  public Object[][] configurationRestartReplies()
  {
    return new Object[][] { { true }, { false } };
  }

  @Test(dataProvider = "configurationRestartReplies", timeOut = 120_000)
  public void configurationRestartWaitsForPreviousSessionStopReply(boolean reply) throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final DN deletedDN = DN.valueOf("cn=before-restart," + baseDN);
    TestCaseUtils.addEntry("dn: " + deletedDN, "objectClass: top", "objectClass: person",
        "cn: before-restart", "sn: before-restart");
    final String entryUUID = getEntryUUID(deletedDN);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer other = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    final CountDownLatch nextStart = new CountDownLatch(1);
    Thread restarting = null;
    try
    {
      other.differentGroup = true;
      other.start();
      final LDAPReplicationDomain domain = startDomain(rs);
      rs.beforeStartReply = () -> {
        nextStart.countDown();
        return null;
      };
      final DomainFakeCfg cfg = new DomainFakeCfg(baseDN, DS_ID,
          new TreeSet<>(Arrays.asList(rs.getAddress(), other.getAddress())));
      cfg.setHeartbeatInterval(100000);
      final AtomicReference<ResultCode> result = new AtomicReference<>();
      restarting = startThread("restart replication after configuration change",
          () -> result.set(domain.applyConfigurationChange(cfg).getResultCode()));

      final Session previous = rs.stopReceived.get(10, SECONDS);
      assertFalse(nextStart.await(700, MILLISECONDS), "the RS received a new start before acknowledging StopMsg");
      if (reply)
      {
        final CSN remoteCSN = new CSNGenerator(OTHER_DS_ID, 0).newCSN();
        previous.publish(new DeleteMsg(deletedDN, remoteCSN, entryUUID));
        newTimer().repeatUntilSuccess(() -> {
          assertNull(DirectoryServer.getEntry(deletedDN));
          assertEquals(domain.getServerState().getCSN(OTHER_DS_ID), remoteCSN);
        });
        previous.publish(new StopMsg());
      }
      assertTrue(nextStart.await(10, SECONDS), "the broker did not reconnect");
      restarting.join(10000);
      assertEquals(result.get(), ResultCode.SUCCESS);
      waitForConnection(domain);
      assertEquals(domain.getRsServerId(), rs.serverId);
      assertEquals(rs.sessionsStarted(), 2);
      assertEquals(replaceDescription("after the configuration restart"), ResultCode.SUCCESS);
      rs.waitForUpdates(1);
    }
    finally
    {
      try
      {
        cleanUp(rs, restarting);
      }
      finally
      {
        other.shutdown();
      }
    }
  }

  @Test(timeOut = 120_000)
  public void configurationRestartWaitsUntilTheRemoteReplicaFinishesImporting() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer other = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    try
    {
      other.differentGroup = true;
      other.start();
      final LDAPReplicationDomain domain = startDomain(rs);
      newTimer().repeatUntilSuccess(() -> assertNotNull(rs.session.get()));
      final Session originalSession = rs.session.get();
      assertEquals(rs.advertisedReceiveWindow, 100);
      publishReplicaStatus(rs, domain, ServerStatus.NORMAL_STATUS);
      newTimer().repeatUntilSuccess(() -> assertTrue(domain.getReplicaInfos().containsKey(OTHER_DS_ID)));
      originalSession.publish(new InitializeRequestMsg(baseDN, OTHER_DS_ID, DS_ID, LARGE_WINDOW));
      newTimer().repeatUntilSuccess(() -> assertEquals(rs.count(InitializeTargetMsg.class), 1));

      // Model an export claiming the session between validation and application.
      final DomainFakeCfg cfg = new DomainFakeCfg(baseDN, DS_ID,
          new TreeSet<>(Arrays.asList(rs.getAddress(), other.getAddress())));
      cfg.setHeartbeatInterval(100000);
      cfg.setWindowSize(400);
      final ConfigChangeResult result = domain.applyConfigurationChange(cfg);
      assertEquals(result.getResultCode(), ResultCode.SUCCESS);
      assertFalse(result.adminActionRequired(), "the deferred restart should run automatically");
      assertFalse(rs.stopReceived.isDone(), "reconfiguration stopped the session during a full export");

      publishReplicaStatus(rs, domain, ServerStatus.FULL_UPDATE_STATUS);
      newTimer().repeatUntilSuccess(() -> assertEquals(rs.count(DoneMsg.class), 1));
      assertTrue(rs.count(EntryMsg.class) > 0, "the exporter did not stream any entries");

      final CSNGenerator generator = new CSNGenerator(OTHER_DS_ID, 0);
      final String uuid = getEntryUUID(baseDN);
      replayWindowUpdates(domain, originalSession, generator, uuid, 100);
      assertEquals(rs.returnedWindowCredits.poll(10, SECONDS), Integer.valueOf(50));
      assertEquals(rs.returnedWindowCredits.poll(10, SECONDS), Integer.valueOf(50));
      replayWindowUpdates(domain, originalSession, generator, uuid, 25);
      assertTrue(domain.ieRunning(), "the full update ended before incremental replay was verified");

      // Give the state checkpointer time to observe the pending restart while the importer is still busy.
      expectThrows(TimeoutException.class, () -> rs.stopReceived.get(2, SECONDS));
      publishReplicaStatus(rs, domain, ServerStatus.NORMAL_STATUS);
      final Session retiringSession = rs.stopReceived.get(10, SECONDS);
      assertSame(retiringSession, originalSession);
      retiringSession.publish(new StopMsg());
      newTimer().repeatUntilSuccess(() -> {
        assertEquals(rs.sessionsStarted(), 2);
        assertNotNull(rs.session.get());
        assertNotSame(rs.session.get(), originalSession);
      });
      waitForConnection(domain);
      assertEquals(domain.getRsServerId(), rs.serverId);
      assertEquals(rs.advertisedReceiveWindow, 400);
      final Session replacement = rs.session.get();
      replayWindowUpdates(domain, replacement, generator, uuid, 175);
      assertNull(rs.returnedWindowCredits.poll(1, SECONDS),
          "25 unreturned credits from the old session must not count towards the new window");
      replayWindowUpdates(domain, replacement, generator, uuid, 25);
      assertEquals(rs.returnedWindowCredits.poll(10, SECONDS), Integer.valueOf(200));
    }
    finally
    {
      try
      {
        cleanUp(rs);
      }
      finally
      {
        other.shutdown();
      }
    }
  }

  private void replayWindowUpdates(LDAPReplicationDomain domain, Session session, CSNGenerator generator,
      String uuid, int count) throws Exception
  {
    CSN last = null;
    for (int i = 0; i < count; i++)
    {
      last = generator.newCSN();
      session.publish(new ModifyMsg(last, baseDN, generatemods("description", "window update " + last), uuid));
    }
    final CSN expected = last;
    newTimer().repeatUntilSuccess(() -> assertEquals(domain.getServerState().getCSN(OTHER_DS_ID), expected));
  }

  private void publishReplicaStatus(WithholdingReplicationServer rs, LDAPReplicationDomain domain, ServerStatus status)
      throws Exception
  {
    final long generationId = domain.getGenerationID();
    final byte groupId = domain.getGroupId();
    final DSInfo replica = new DSInfo(OTHER_DS_ID, "", rs.serverId, generationId, status, false,
        AssuredMode.SAFE_DATA_MODE, (byte) 0, groupId, Collections.emptyList(), Collections.emptyList(),
        Collections.emptyList(), ProtocolVersion.getCurrentVersion());
    final RSInfo replicationServer = new RSInfo(rs.serverId, rs.getAddress(), generationId, groupId, 1);
    rs.session.get().publish(new TopologyMsg(List.of(replica), List.of(replicationServer)));
  }

  @Test(timeOut = 120_000)
  public void configurationRestartRefusesDispatchedRemoteInitialization() throws Exception
  {
    final DN importBaseDN = DN.valueOf("o=restart-import");
    final DN entryDN = DN.valueOf("cn=before-restart," + importBaseDN);
    final String backendId = "restartImport";
    final DN backendConfig = DN.valueOf("ds-cfg-backend-id=" + backendId + ",cn=Backends,cn=config");
    final DN domainConfig = DN.valueOf("cn=restart-import,cn=domains," + PROVIDER_DN);
    final Path ldifFile = Path.of(TestCaseUtils.createTempFile(
        "dn: " + importBaseDN, "objectClass: top", "objectClass: organization", "o: restart-import", ""));
    final WithholdingReplicationServer rs = new WithholdingReplicationServer(LARGE_WINDOW);
    final CountDownLatch listenerHeld = new CountDownLatch(1);
    final CountDownLatch releaseListener = new CountDownLatch(1);
    final AtomicReference<Thread> oldListener = new AtomicReference<>();
    final AtomicReference<ResultCode> result = new AtomicReference<>();
    LDAPReplicationDomain domain = null;
    Thread restarting = null;
    try
    {
      setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
      TestCaseUtils.addEntry("dn: " + backendConfig, "objectClass: top", "objectClass: ds-cfg-backend",
          "objectClass: ds-cfg-local-backend", "objectClass: ds-cfg-ldif-backend", "ds-cfg-backend-id: " + backendId,
          "ds-cfg-enabled: true", "ds-cfg-java-class: org.opends.server.backends.LDIFBackend",
          "ds-cfg-writability-mode: enabled", "ds-cfg-base-dn: " + importBaseDN, "ds-cfg-ldif-file: " + ldifFile);
      TestCaseUtils.addEntry("dn: " + entryDN, "objectClass: person", "cn: before-restart", "sn: before-restart");
      final String entryUUID = getEntryUUID(entryDN);
      final LocalBackend<?> backend = getServerContext().getBackendConfigManager().getLocalBackendById(backendId);
      rs.start();
      addSynchroServerEntry("dn: " + domainConfig + "\n"
          + "objectClass: top\n"
          + "objectClass: ds-cfg-replication-domain\n"
          + "cn: restart-import\n"
          + "ds-cfg-base-dn: " + importBaseDN + "\n"
          + "ds-cfg-replication-server: " + rs.getAddress() + "\n"
          + "ds-cfg-server-id: " + DS_ID + "\n"
          + "ds-cfg-heartbeat-interval: 100000 ms\n");
      domain = MultimasterReplication.findDomain(importBaseDN, null);
      waitForConnection(domain);
      domain.setImportClaimHook(() -> {
        oldListener.set(Thread.currentThread());
        listenerHeld.countDown();
        await(releaseListener);
      });

      // If the import reaches backend preparation, fail its internal modify before it can
      // deadlock the test process on the configuration lock held by the restart.
      ShortCircuitPlugin.registerShortCircuit(OperationType.MODIFY, "PreParse", ResultCode.UNAVAILABLE.intValue(),
          0, 2, operation -> backendConfig.equals(DN.valueOf(
              ((PreParseModifyOperation) operation).getRawEntryDN().toString())));
      final String refused = "msgID=" + ERR_INIT_REJECTED_SESSION_STOPPING.ordinal() + " ";
      final long refusals = ERROR_TEXT_WRITER.getMessages().stream().filter(line -> line.contains(refused)).count();
      rs.session.get().publish(new InitializeTargetMsg(importBaseDN, OTHER_DS_ID, DS_ID, OTHER_DS_ID, 1, 4));
      await(listenerHeld);

      restarting = startThread("modify the replication domain configuration", () -> result.set(getRootConnection()
          .processModify(modifyRequest(domainConfig, REPLACE, "ds-cfg-heartbeat-interval", "10000 ms")).getResultCode()));
      final Session retiring = rs.stopReceived.get(10, SECONDS);
      releaseListener.countDown();
      newTimer().repeatUntilSuccess(() -> assertTrue(
          ShortCircuitPlugin.getShortCircuitCount(OperationType.MODIFY, "PreParse") > 0
              || ERROR_TEXT_WRITER.getMessages().stream().filter(line -> line.contains(refused)).count() > refusals,
          "the import was neither refused nor allowed into backend preparation"));
      assertEquals(ShortCircuitPlugin.getShortCircuitCount(OperationType.MODIFY, "PreParse"), 0,
          "the dispatched import tried to disable the backend during the stop exchange");
      retiring.publish(new StopMsg());

      restarting.join(10000);
      assertFalse(restarting.isAlive(), "the configuration modify is still waiting for the old listener");
      assertEquals(result.get(), ResultCode.SUCCESS);
      assertFalse(oldListener.get().isAlive());
      assertSame(getServerContext().getBackendConfigManager().getLocalBackendById(backendId), backend);
      assertEquals(getEntryUUID(entryDN), entryUUID);
      waitForConnection(domain);
      assertEquals(rs.sessionsStarted(), 2);
    }
    finally
    {
      releaseListener.countDown();
      if (domain != null)
      {
        domain.setImportClaimHook(null);
      }
      try
      {
        rs.shutdown();
        if (restarting != null)
        {
          restarting.join(10000);
        }
        ShortCircuitPlugin.deregisterShortCircuit(OperationType.MODIFY, "PreParse");
        if (configEntriesToCleanup.contains(domainConfig))
        {
          deleteEntry(domainConfig);
          configEntriesToCleanup.remove(domainConfig);
        }
        if (DirectoryServer.getEntry(backendConfig) != null)
        {
          deleteEntry(backendConfig);
        }
      }
      finally
      {
        ShortCircuitPlugin.deregisterShortCircuit(OperationType.MODIFY, "PreParse");
        setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
        Files.deleteIfExists(ldifFile);
      }
    }
  }

  @Test(timeOut = 120_000)
  public void anInterruptedRestartWaitsForTheOldListener() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer(LARGE_WINDOW);
    final CountDownLatch listenerHeld = new CountDownLatch(1);
    final CountDownLatch releaseListener = new CountDownLatch(1);
    final CountDownLatch restarted = new CountDownLatch(1);
    LDAPReplicationDomain domain = null;
    Thread restarting = null;
    try
    {
      domain = startDomain(rs);
      final LDAPReplicationDomain testedDomain = domain;
      domain.setImportClaimHook(() -> {
        listenerHeld.countDown();
        await(releaseListener);
      });
      rs.session.get().publish(new InitializeTargetMsg(baseDN, OTHER_DS_ID, DS_ID, DS_ID, 1, 4));
      await(listenerHeld);

      final DomainFakeCfg cfg = new DomainFakeCfg(baseDN, DS_ID, new TreeSet<>(List.of(rs.getAddress())));
      cfg.setHeartbeatInterval(10_000);
      final AtomicReference<ResultCode> result = new AtomicReference<>();
      final AtomicBoolean interrupted = new AtomicBoolean();
      restarting = startThread("interrupt on replication restart", () -> {
        try
        {
          result.set(testedDomain.applyConfigurationChange(cfg).getResultCode());
          interrupted.set(Thread.currentThread().isInterrupted());
        }
        finally
        {
          restarted.countDown();
        }
      });
      rs.stopReceived.get(10, SECONDS);
      restarting.interrupt();
      assertFalse(restarted.await(700, MILLISECONDS), "the restart left a listener running on the old session");
      assertEquals(rs.sessionsStarted(), 1);

      releaseListener.countDown();
      assertTrue(restarted.await(10, SECONDS));
      assertEquals(result.get(), ResultCode.SUCCESS);
      assertTrue(interrupted.get(), "the restart swallowed the caller's interrupt");
      waitForConnection(domain);
      assertEquals(rs.sessionsStarted(), 2);
    }
    finally
    {
      releaseListener.countDown();
      if (domain != null)
      {
        domain.setImportClaimHook(null);
      }
      cleanUp(rs, restarting);
    }
  }

  /**
   * A stop gives up only what finds no credit: with the window open, the replica offline message
   * still goes out. And once started again, the broker waits for credit as it did before it was ever
   * stopped: a stop does not leave behind a broker which gives a publish up as soon as the window is
   * closed, nor one whose session is closed once the stop is past the deadline it had.
   */
  @Test(timeOut = 120_000)
  public void aBrokerStartedAgainWaitsForCredit() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer();
    Thread writer = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(rs);
      domain.disable();
      final long stopped = System.nanoTime();
      rs.waitForTheSessionToEnd();
      assertEquals(rs.count(ReplicaOfflineMsg.class), 1, "the replica offline message was given up");
      domain.enable();
      waitForConnection(domain);

      assertEquals(replaceDescription("first"), ResultCode.SUCCESS);
      rs.waitForUpdates(1);

      final AtomicReference<ResultCode> second = new AtomicReference<>();
      writer = startThread("writer", () -> second.set(replaceDescription("second")));
      // Two probes: the publish waited for credit twice, and did not give up after the first wait.
      rs.waitForWindowProbes(2);
      /* Nor past the time the stop gave the replication server to give credit and then to read: a
       * flag the stop left would end the wait by then, and a close the stop left due the session. */
      final long pastTheStopMS = 2 * MultimasterReplication.getConnectionTimeoutMS() + 1000
          - NANOSECONDS.toMillis(System.nanoTime() - stopped);
      Thread.sleep(Math.max(0, pastTheStopMS));
      assertTrue(writer.isAlive(), "a publish gave the change up while nobody stops the broker");
      assertEquals(rs.sessionsStarted(), 2, "the session of the broker started again was closed");

      rs.giveCredit(1);
      rs.waitForUpdates(2);
      writer.join(stopBoundMS());
      assertFalse(writer.isAlive(), "the local change still waits once the credit came");
      assertEquals(second.get(), ResultCode.SUCCESS);
    }
    finally
    {
      cleanUp(rs, writer);
    }
  }

  /**
   * A stop ends with the broker stopped even when publishing the replica offline message fails:
   * a broker left running as a stopping one would give up every publish which waits for credit.
   */
  @Test(timeOut = 120_000)
  public void aStopWhichCannotPublishTheOfflineMessageStillStopsTheBroker() throws Exception
  {
    final WithholdingReplicationServer rs = new WithholdingReplicationServer();
    rs.start();
    final RuntimeException failure = new IllegalStateException("cannot publish the replica offline message");
    final ReplicationBroker broker = new ReplicationBroker(new DummyReplicationDomain(getGenerationId(baseDN))
    {
      @Override
      public void publishReplicaOfflineMsg()
      {
        throw failure;
      }
    }, new ServerState(), newFakeCfg(baseDN, OTHER_DS_ID, rs.getPort()), getReplSessionSecurity());
    try
    {
      connect(broker, 0);
      try
      {
        broker.stop();
        fail("the failure of the replica offline message was swallowed");
      }
      catch (IllegalStateException e)
      {
        assertSame(e, failure);
      }
      assertFalse(broker.isConnected(), "the broker still runs its session after it was stopped");
    }
    finally
    {
      rs.shutdown();
    }
  }

  /**
   * Once a publish gave its message up for the stop, the next one is refused even with the window
   * open: the stop publishes a change which finds no credit by its deadline, then waits for the
   * credit the replication server gives right after, and publishes a second change, which a broker
   * that only gave up the first would write. Nor do the messages of a total update, which need no
   * credit, go out: an import would be told it was done with an entry missing.
   */
  @Test(timeOut = 120_000)
  public void aStopWritesNothingAfterAGiveUpEvenWithCredit() throws Exception
  {
    // The stop waits for the case to read the credit: well before the session is closed for it.
    setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer();
    rs.start();
    final CSNGenerator csns = new CSNGenerator(OTHER_DS_ID, 0);
    final AtomicReference<ReplicationBroker> brokerRef = new AtomicReference<>();
    final AtomicBoolean publishedWithCredit = new AtomicBoolean();
    final ReplicationBroker broker = new ReplicationBroker(new DummyReplicationDomain(getGenerationId(baseDN))
    {
      @Override
      public void publishReplicaOfflineMsg()
      {
        final ReplicationBroker stopping = brokerRef.get();
        stopping.publish(newDeleteMsg(csns));
        try
        {
          rs.giveCredit(1);
          readTheCredit(stopping);
        }
        catch (Exception e)
        {
          throw new IllegalStateException(e);
        }
        stopping.publish(newDeleteMsg(csns));
        stopping.publish(new EntryMsg(OTHER_DS_ID, WithholdingReplicationServer.RS_ID, new byte[16], 1));
        stopping.publish(new DoneMsg(OTHER_DS_ID, WithholdingReplicationServer.RS_ID));
        publishedWithCredit.set(true);
      }
    }, new ServerState(), newFakeCfg(baseDN, OTHER_DS_ID, rs.getPort()), getReplSessionSecurity());
    brokerRef.set(broker);
    Thread stopping = null;
    try
    {
      // A read of the session which finds nothing returns in a while rather than never.
      connect(broker, 200);
      // The only credit of the window goes to a first change.
      broker.publish(newDeleteMsg(csns));
      rs.waitForUpdates(1);

      stopping = startThread("stop", broker::stop);
      stopping.join(stopBoundMS());
      assertFalse(stopping.isAlive(), "stop() waits for window credit a replication server which takes no update does not give");
      assertTrue(publishedWithCredit.get(), "the stop did not get to publish a change with the window open");
      rs.waitForTheSessionToEnd();
      assertEquals(rs.count(LDAPUpdateMsg.class), 1, "a change was written after one the stop gave up");
      assertEquals(rs.count(EntryMsg.class) + rs.count(DoneMsg.class), 0,
          "a message of a total update was written after a change the stop gave up");
    }
    finally
    {
      cleanUp(rs, stopping);
      setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
    }
  }

  /**
   * A stop which overlaps one in progress keeps what that one gave up: once the first stop gave a
   * change up, it writes nothing more, even with the window open again, while a second stop runs
   * beside it - which a stop of its own, with no give-up yet, would let out.
   */
  @Test(timeOut = 120_000)
  public void aStopWhichOverlapsOneInProgressKeepsItsGiveUp() throws Exception
  {
    // The first stop waits for the case to read the credit: well before the session is closed for it.
    setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer();
    rs.start();
    final CSNGenerator csns = new CSNGenerator(OTHER_DS_ID, 0);
    final AtomicReference<ReplicationBroker> brokerRef = new AtomicReference<>();
    final AtomicInteger stops = new AtomicInteger();
    final CountDownLatch secondStopRuns = new CountDownLatch(1);
    final CountDownLatch firstStopIsDone = new CountDownLatch(1);
    final AtomicReference<Thread> secondStop = new AtomicReference<>();
    final AtomicBoolean publishedWithCredit = new AtomicBoolean();
    final ReplicationBroker broker = new ReplicationBroker(new DummyReplicationDomain(getGenerationId(baseDN))
    {
      @Override
      public void publishReplicaOfflineMsg()
      {
        if (stops.incrementAndGet() > 1)
        {
          // The second stop waits beside the first until that one is done.
          secondStopRuns.countDown();
          await(firstStopIsDone);
          return;
        }
        try
        {
          final ReplicationBroker stopping = brokerRef.get();
          stopping.publish(newDeleteMsg(csns));
          secondStop.set(startThread("second stop", stopping::stop));
          await(secondStopRuns);
          rs.giveCredit(1);
          readTheCredit(stopping);
          stopping.publish(newDeleteMsg(csns));
          publishedWithCredit.set(true);
        }
        catch (Exception e)
        {
          throw new IllegalStateException(e);
        }
        finally
        {
          firstStopIsDone.countDown();
        }
      }
    }, new ServerState(), newFakeCfg(baseDN, OTHER_DS_ID, rs.getPort()), getReplSessionSecurity());
    brokerRef.set(broker);
    Thread stopping = null;
    try
    {
      // A read of the session which finds nothing returns in a while rather than never.
      connect(broker, 200);
      // The only credit of the window goes to a first change.
      broker.publish(newDeleteMsg(csns));
      rs.waitForUpdates(1);

      stopping = startThread("first stop", broker::stop);
      stopping.join(stopBoundMS());
      assertFalse(stopping.isAlive(), "the first stop did not end");
      assertTrue(publishedWithCredit.get(), "the first stop did not get to publish a change with the window open");
      secondStop.get().join(stopBoundMS());
      assertFalse(secondStop.get().isAlive(), "the second stop did not end");
      rs.waitForTheSessionToEnd();
      assertEquals(rs.count(LDAPUpdateMsg.class), 1,
          "a change was written after one the stop gave up, once a second stop had begun");
    }
    finally
    {
      cleanUp(rs, stopping, secondStop.get());
      setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
    }
  }

  /**
   * A replication server which keeps the session up but reads nothing of it holds the write of a
   * local change in the socket once the buffers are full, under the lock of the pending changes
   * stop() needs, and with credit to spare there is no wait for credit for the stop to give up: the
   * disable has to end the write by closing the session - once the replication server had the
   * connection timeout twice over - and the change comes back with the recovery of the next session.
   */
  @Test(timeOut = 120_000)
  public void aDisableEndsAWriteToAReplicationServerWhichReadsNothing() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer(LARGE_WINDOW);
    final AtomicBoolean keepWriting = new AtomicBoolean(true);
    final AtomicInteger changes = new AtomicInteger();
    final AtomicReference<ResultCode> failed = new AtomicReference<>();
    Thread writer = null;
    Thread disabling = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(rs);
      // Give the replication server a CSN from which it can request recovery on reconnect.
      assertEquals(replaceDescription("before disabling"), ResultCode.SUCCESS);
      rs.waitForUpdates(1);
      TestCaseUtils.ERROR_TEXT_WRITER.clear();
      rs.stopReading();
      writer = startLargeChanges(keepWriting::get, changes, failed);
      waitForAWriteToBlock(writer, changes);
      keepWriting.set(false);

      final long beforeTheDisable = System.nanoTime();
      disabling = startThread("disable", domain::disable);
      disabling.join(stopBoundMS());
      final long disableMS = NANOSECONDS.toMillis(System.nanoTime() - beforeTheDisable);
      assertFalse(disabling.isAlive(), "disable() waits for a write the replication server does not read");
      assertTrue(disableMS >= 2 * LONG_CONNECTION_TIMEOUT_MS, "disable() gave the replication server "
          + disableMS + " ms, not twice the connection timeout of " + LONG_CONNECTION_TIMEOUT_MS + " ms");
      // Half a connection timeout above: the bound of the join leaves room for three times it.
      assertTrue(disableMS < 2 * LONG_CONNECTION_TIMEOUT_MS + LONG_CONNECTION_TIMEOUT_MS / 2,
          "disable() gave the replication server " + disableMS
          + " ms, more than two and a half times the connection timeout of " + LONG_CONNECTION_TIMEOUT_MS + " ms");
      // The disable joined the listener, whose read the close of the session ended.
      assertEquals(badDisconnectionsLogged(), 0,
          "the close of the session by the stop was reported as one by the replication server");
      writer.join(stopBoundMS());
      assertFalse(writer.isAlive(), "the local change is still blocked in its write");
      assertNull(failed.get(), "a local change failed");

      // The change cut short ends what the replication server reads, and nothing comes after it.
      rs.resumeReadingTheSessionTheDomainClosed();
      rs.waitForTheSessionToEnd();
      final List<CSN> beforeTheEnable = rs.receivedUpdateCSNs();
      assertEquals(rs.count(ReplicaOfflineMsg.class), 0,
          "the replica offline message was written after a change the stop gave up");
      assertEquals(rs.sessionsStarted(), 1, "a session was opened again while the domain was being stopped");

      /* The disable left the state of the domain in its backend only, and the enable loads it: its
       * newest change of this replica is the one the stop gave up, as no other change came after it. */
      domain.enable();
      waitForConnection(domain);
      final CSN blocked = domain.getServerState().getCSN(DS_ID);
      assertNotNull(blocked, "the domain has no change of its own in its state");
      assertFalse(beforeTheEnable.contains(blocked), "the change blocked in its write was written: " + beforeTheEnable);
      newTimer().repeatUntilSuccess(() -> assertTrue(rs.receivedUpdateCSNs().contains(blocked),
          "the change the stop gave up, " + blocked + ", was not republished: the replication server has "
          + rs.receivedUpdateCSNs()));
    }
    finally
    {
      cleanUp(rs, disabling, writer);
      setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
    }
  }

  /**
   * The write which blocks can be one of the stop itself, with no lock of the pending changes in
   * the way: the stop ends it the same way. The close of the session wakes the listener, which then
   * waits for the end of the stop rather than opens a session again: the broker writes nothing more
   * once the stop gave up, and the stop would wait for that connection.
   */
  @Test(timeOut = 120_000)
  public void aStopEndsItsOwnWriteAndOpensNoSessionAgain() throws Exception
  {
    final WithholdingReplicationServer rs = new WithholdingReplicationServer(LARGE_WINDOW);
    rs.start();
    final CSNGenerator csns = new CSNGenerator(OTHER_DS_ID, 0);
    final AtomicReference<ReplicationBroker> brokerRef = new AtomicReference<>();
    final AtomicReference<Thread> listenerRef = new AtomicReference<>();
    final AtomicInteger entries = new AtomicInteger();
    final AtomicInteger sessionsWhenTheListenerWaits = new AtomicInteger(-1);
    final ReplicationBroker broker = new ReplicationBroker(new DummyReplicationDomain(getGenerationId(baseDN))
    {
      @Override
      public void publishReplicaOfflineMsg()
      {
        final ReplicationBroker stopping = brokerRef.get();
        // Entries need no credit: they are written until one blocks, and the stop ends that one.
        long publishMS;
        do
        {
          final long beforeThePublish = System.nanoTime();
          stopping.publish(new EntryMsg(OTHER_DS_ID, WithholdingReplicationServer.RS_ID,
              new byte[LARGE_MESSAGE_SIZE], entries.incrementAndGet()));
          publishMS = NANOSECONDS.toMillis(System.nanoTime() - beforeThePublish);
        }
        while (publishMS < SHORT_CONNECTION_TIMEOUT_MS && entries.get() < MAX_LARGE_MESSAGES);
        try
        {
          newTimer().repeatUntilSuccess(() -> assertTrue(rs.sessionsStarted() > 1
              || waitsIn(listenerRef.get(), ReplicationBroker.class, "reStart"),
              "the listener neither opened a session again nor waits for the end of the stop"));
        }
        catch (Exception e)
        {
          throw new IllegalStateException(e);
        }
        sessionsWhenTheListenerWaits.set(rs.sessionsStarted());
        stopping.publish(newDeleteMsg(csns));
      }
    }, new ServerState(), newFakeCfg(baseDN, OTHER_DS_ID, rs.getPort()), getReplSessionSecurity());
    brokerRef.set(broker);
    Thread listener = null;
    Thread stopping = null;
    try
    {
      connect(broker, 0);
      TestCaseUtils.ERROR_TEXT_WRITER.clear();
      listener = startThread("listener", () -> {
        try
        {
          while (broker.receive() != null)
          {
            // What the replication server sends needs no answer here.
          }
        }
        catch (SocketTimeoutException e)
        {
          throw new IllegalStateException(e);
        }
      });
      listenerRef.set(listener);
      rs.stopReading();

      final long beforeTheStop = System.nanoTime();
      stopping = startThread("stop", broker::stop);
      stopping.join(stopBoundMS());
      final long stopMS = NANOSECONDS.toMillis(System.nanoTime() - beforeTheStop);
      assertFalse(stopping.isAlive(), "stop() waits for a write the replication server does not read");
      assertTrue(entries.get() < MAX_LARGE_MESSAGES, "no write blocked after " + entries.get() + " entries");
      assertTrue(stopMS >= 2 * SHORT_CONNECTION_TIMEOUT_MS, "stop() gave the replication server " + stopMS
          + " ms, not twice the connection timeout of " + SHORT_CONNECTION_TIMEOUT_MS + " ms");
      assertEquals(sessionsWhenTheListenerWaits.get(), 1,
          "the listener opened a session again while the broker was being stopped");
      listener.join(stopBoundMS());
      assertFalse(listener.isAlive(), "the listener did not end with the stop");
      assertEquals(badDisconnectionsLogged(), 0,
          "the close of the session by the stop was reported as one by the replication server");

      rs.resumeReadingTheSessionTheDomainClosed();
      rs.waitForTheSessionToEnd();
      assertEquals(rs.count(LDAPUpdateMsg.class), 0, "a change was written after the entry the stop gave up");
      assertFalse(broker.isConnected(), "the broker still runs its session after it was stopped");
    }
    finally
    {
      cleanUp(rs, stopping, listener);
    }
  }

  /**
   * A connection under way when the watchdog of the stop gives up leaves it no session to close: the
   * listener lost the session in the stop and connects again holding the connection phase lock.
   * The elected server holds its start reply until the watchdog acts. A publish of the stop which
   * waited for that lock must not write to the session the connection then opens: a write which
   * the replication server does not read would hold the stop, with
   * nothing left to end it. The entry here goes to a replication server which reads, and must not be
   * written at all.
   */
  @Test(timeOut = 120_000)
  public void aConnectionUnderWayWhenTheStopGivesUpGetsNothingWritten() throws Exception
  {
    final WithholdingReplicationServer rs = new WithholdingReplicationServer(LARGE_WINDOW);
    rs.start();
    final CountDownLatch electedStartReceived = new CountDownLatch(1);
    final CountDownLatch replyToElectedStart = new CountDownLatch(1);
    final SortedSet<String> urls = new TreeSet<>(Collections.singleton(rs.getAddress()));
    final DomainFakeCfg config = new DomainFakeCfg(baseDN, OTHER_DS_ID, urls);
    config.setHeartbeatInterval(100000);
    final AtomicReference<ReplicationBroker> brokerRef = new AtomicReference<>();
    final ReplicationBroker broker = new ReplicationBroker(new DummyReplicationDomain(getGenerationId(baseDN))
    {
      @Override
      public void publishReplicaOfflineMsg()
      {
        try
        {
          // The watchdog already has its short deadline. Keep the elected connection open past it.
          setConnectionTimeout(30_000);
          final AtomicInteger starts = new AtomicInteger();
          rs.beforeStartReply = () -> {
            if (starts.incrementAndGet() == 2)
            {
              electedStartReceived.countDown();
              await(replyToElectedStart);
            }
            return null;
          };
          rs.closeTheSession();
          await(electedStartReceived);
        }
        catch (Exception e)
        {
          throw new IllegalStateException(e);
        }
        // Waits for the lock the connection holds.
        brokerRef.get().publish(new EntryMsg(OTHER_DS_ID, WithholdingReplicationServer.RS_ID, new byte[16], 1));
      }
    }, new ServerState(), config, getReplSessionSecurity());
    brokerRef.set(broker);
    Thread listener = null;
    Thread stopping = null;
    try
    {
      connect(broker, 0);
      listener = startThread("listener", () -> {
        try
        {
          while (broker.receive() != null)
          {
            // What the replication server sends needs no answer here.
          }
        }
        catch (SocketTimeoutException e)
        {
          throw new IllegalStateException(e);
        }
      });
      final long beforeTheStop = System.nanoTime();
      final Thread stop = startThread("stop", broker::stop);
      stopping = stop;
      newTimer().repeatUntilSuccess(() -> assertTrue(
          stop.getState() == Thread.State.BLOCKED && isIn(stop, ReplicationBroker.class, "publish"),
          "the entry of the stop does not wait for the lock of the connection phase"));
      // Past the deadline of the watchdog, which then found the connection still under way.
      Thread.sleep(Math.max(0, 2 * SHORT_CONNECTION_TIMEOUT_MS + 500
          - NANOSECONDS.toMillis(System.nanoTime() - beforeTheStop)));
      assertFalse(watchdogRuns(), "the watchdog of the stop did not act at its deadline");
      assertTrue(isIn(listener, ReplicationBroker.class, "connectAsDataServer"),
          "the connection ended before the watchdog of the stop acted: the case tests nothing");
      replyToElectedStart.countDown();
      setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);

      stop.join(stopBoundMS());
      assertFalse(stop.isAlive(), "stop() did not end once the connection did");
      assertEquals(rs.sessionsStarted(), 2, "the connection under way did not open its session");
      rs.waitForTheSessionToEnd();
      assertEquals(rs.count(EntryMsg.class), 0,
          "the stop wrote to the session a connection opened once the stop had given up");
      listener.join(stopBoundMS());
      assertFalse(listener.isAlive(), "the listener did not end with the stop");
    }
    finally
    {
      replyToElectedStart.countDown();
      try
      {
        cleanUp(rs, stopping, listener);
      }
      finally
      {
        setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
      }
    }
  }

  /**
   * A give-up for credit closes nothing: a replication server which then drops the session is
   * reported as one which did, as it is with no stop at all. Only a close this server makes - by the
   * watchdog of a stop, or by the heartbeat monitor - is not reported, as the close is marked begun
   * before the sockets are closed.
   */
  @Test(timeOut = 120_000)
  public void aDropByTheReplicationServerAfterAGiveUpIsStillReported() throws Exception
  {
    final WithholdingReplicationServer rs = new WithholdingReplicationServer();
    rs.start();
    final CSNGenerator csns = new CSNGenerator(OTHER_DS_ID, 0);
    final AtomicReference<ReplicationBroker> brokerRef = new AtomicReference<>();
    final AtomicReference<Thread> listenerRef = new AtomicReference<>();
    final AtomicInteger reportedInTheStop = new AtomicInteger(-1);
    final ReplicationBroker broker = new ReplicationBroker(new DummyReplicationDomain(getGenerationId(baseDN))
    {
      @Override
      public void publishReplicaOfflineMsg()
      {
        // No credit: the change is given up at the credit deadline of the stop.
        brokerRef.get().publish(newDeleteMsg(csns));
        try
        {
          rs.dropTheSession();
          // The listener reports what ended its read before it waits for the end of the stop.
          newTimer().repeatUntilSuccess(() -> assertTrue(waitsIn(listenerRef.get(), ReplicationBroker.class, "reStart"),
              "the listener does not wait for the end of the stop"));
        }
        catch (Exception e)
        {
          throw new IllegalStateException(e);
        }
        reportedInTheStop.set(badDisconnectionsLogged());
      }
    }, new ServerState(), newFakeCfg(baseDN, OTHER_DS_ID, rs.getPort()), getReplSessionSecurity());
    brokerRef.set(broker);
    Thread listener = null;
    Thread stopping = null;
    try
    {
      connect(broker, 0);
      listener = startThread("listener", () -> {
        try
        {
          while (broker.receive() != null)
          {
            // What the replication server sends needs no answer here.
          }
        }
        catch (SocketTimeoutException e)
        {
          throw new IllegalStateException(e);
        }
      });
      listenerRef.set(listener);
      // The only credit of the window goes to a first change.
      broker.publish(newDeleteMsg(csns));
      rs.waitForUpdates(1);
      TestCaseUtils.ERROR_TEXT_WRITER.clear();

      stopping = startThread("stop", broker::stop);
      stopping.join(stopBoundMS());
      assertFalse(stopping.isAlive(), "stop() did not end");
      assertTrue(reportedInTheStop.get() > 0,
          "the replication server dropped the session after a give-up for credit, and nothing reported it");
      assertEquals(rs.count(LDAPUpdateMsg.class), 1, "the change was written with no credit");
    }
    finally
    {
      cleanUp(rs, stopping, listener);
    }
  }

  /**
   * A replication server which is gone without a reset reads nothing, sends no heartbeat and answers
   * no connection. Once a write to it blocks, the heartbeat monitor still has to close the session,
   * not wait for that write, which nothing but TCP would end: the change then ends, and once the
   * replication server is back, the domain connects again and its changes reach it, the one cut
   * short included.
   */
  @Test(timeOut = 120_000)
  public void theHeartbeatMonitorEndsAWriteToAReplicationServerWhichIsGone() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer(LARGE_WINDOW);
    final AtomicInteger changes = new AtomicInteger();
    final AtomicReference<ResultCode> failed = new AtomicReference<>();
    Thread writer = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(rs, HEARTBEAT_INTERVAL_MS);
      final ReplicationBroker broker = brokerOf(domain);
      final Session original = broker.getSession();
      // Give the replication server a CSN from which it can request recovery on reconnect.
      assertEquals(replaceDescription("before the heartbeat timeout"), ResultCode.SUCCESS);
      rs.waitForUpdates(1);
      TestCaseUtils.ERROR_TEXT_WRITER.clear();
      rs.stopReading();
      // A stalled write may still fit in the TCP buffers later. Keep writing until this session closes.
      writer = startLargeChanges(() -> !original.closeInitiated(), changes, failed);
      waitForAWriteToBlock(writer, changes);

      rs.giveCredit(LARGE_WINDOW);
      newTimer().repeatUntilSuccess(() -> assertTrue(broker.getCurrentSendWindow() > LARGE_WINDOW,
          "the directory server did not receive the credit on the original session"));
      rs.goAway();
      writer.join(4 * HEARTBEAT_INTERVAL_MS + 10000);
      assertFalse(writer.isAlive(), "the write still blocks once the heartbeats of the replication server stopped");
      assertTrue(original.closeInitiated(), "the writer exhausted its changes while the original session was open");
      assertNull(failed.get(), "a local change failed");
      final String timeout = WARN_HEARTBEAT_FAILURE.get(DS_ID, rs.serverId,
          original.getReadableRemoteAddress(), baseDN.toString()).toString();
      newTimer().repeatUntilSuccess(() -> assertTrue(TestCaseUtils.ERROR_TEXT_WRITER.getMessages().stream()
          .anyMatch(record -> record.contains(timeout)), "missing heartbeat timeout: " + timeout));

      // Discard any bytes queued on the old socket. Only the reconnected session can deliver the change.
      final CSN last = domain.getServerState().getCSN(DS_ID);
      assertNotNull(last, "the domain has no change of its own in its state");
      assertFalse(rs.receivedUpdateCSNs().contains(last), "the old session already delivered the blocked change");
      rs.dropTheSession();
      rs.resumeReading();
      waitForConnection(domain);
      newTimer().repeatUntilSuccess(() -> assertTrue(rs.receivedUpdateCSNs().contains(last),
          "the change cut short, " + last + ", did not reach the replication server: it has "
          + rs.receivedUpdateCSNs()));
      assertTrue(rs.sessionsStarted() > 1, "the domain kept the session whose heartbeats stopped");
      // The listener connected again: it is past what it reports of the read the close ended.
      assertEquals(badDisconnectionsLogged(), 0,
          "the close of the session by the heartbeat monitor was reported as one by the replication server");
    }
    finally
    {
      cleanUp(rs, writer);
    }
  }

  @Test(timeOut = 120_000)
  public void failoverUsesAResponderWhileAnotherProbeIsWaiting() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer former = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer survivor = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    final CountDownLatch probeStarted = new CountDownLatch(1);
    final CountDownLatch releaseProbe = new CountDownLatch(1);
    try
    {
      setConnectionTimeout(30_000);
      survivor.differentGroup = true;
      survivor.start();
      final LDAPReplicationDomain domain = startDomain(former, 100000, survivor.getAddress());
      assertEquals(domain.getRsServerId(), former.serverId);
      newTimer().repeatUntilSuccess(() -> assertNotNull(former.session.get()));

      survivor.differentGroup = false;
      former.beforeStartReply = () -> {
        probeStarted.countDown();
        releaseProbe.await();
        return null;
      };
      former.dropTheSession();

      await(probeStarted);
      newTimer().repeatUntilSuccess(() ->
          assertEquals(domain.getRsServerId(), survivor.serverId, "a pending discovery probe blocked failover"));
      assertFalse(domain.hasConnectionError());
      assertEquals(replaceDescription("replicated while the former server is silent"), ResultCode.SUCCESS);
      survivor.waitForUpdates(1);
    }
    finally
    {
      releaseProbe.countDown();
      try
      {
        survivor.shutdown();
      }
      finally
      {
        try
        {
          cleanUp(former);
        }
        finally
        {
          setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
        }
      }
    }
  }

  @Test(timeOut = 120_000)
  public void plannedSwitchReachesASlowerReplacement() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer former = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    final WithholdingReplicationServer replacement = new WithholdingReplicationServer(LARGE_WINDOW);
    try
    {
      setConnectionTimeout(5_000);
      replacement.differentGroup = true;
      replacement.start();
      final LDAPReplicationDomain domain = startDomain(former, 100000, replacement.getAddress());
      assertEquals(domain.getRsServerId(), former.serverId);
      newTimer().repeatUntilSuccess(() -> assertNotNull(former.session.get()));

      // The lower RS ID wins the balanced election once its discovery reply arrives.
      replacement.beforeStartReply = () -> {
        Thread.sleep(1_800);
        return null;
      };
      replacement.differentGroup = false;
      former.advertiseRebalance(replacement, domain);
      newTimer().repeatUntilSuccess(() -> assertEquals(former.count(StopMsg.class), 1));
      former.closeTheSession();

      newTimer().repeatUntilSuccess(() ->
          assertTrue(domain.getRsServerId() == replacement.serverId || former.sessionsStarted() > 1));
      assertEquals(domain.getRsServerId(), replacement.serverId, "the switch reconnected to the former RS");
      newTimer().repeatUntilSuccess(() -> assertNotNull(replacement.session.get()));
      final ReplicationBroker broker = brokerOf(domain);
      final Session session = broker.getSession();

      final int sendWindow = broker.getCurrentSendWindow();
      replacement.advertiseLoad(former, domain, former.serverId);
      // This credit is processed after the topology and both monitor messages.
      replacement.giveCredit(1);
      newTimer().repeatUntilSuccess(() -> assertEquals(broker.getCurrentSendWindow(), sendWindow + 1));
      assertSame(broker.getSession(), session);
      assertFalse(session.isClosingForSwitch(), "monitoring started another switch from the replacement RS");
      assertEquals(former.sessionsStarted(), 1);
      assertEquals(replaceDescription("after the planned switch"), ResultCode.SUCCESS);
      replacement.waitForUpdates(1);
    }
    finally
    {
      try
      {
        replacement.shutdown();
      }
      finally
      {
        try
        {
          cleanUp(former);
        }
        finally
        {
          setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
        }
      }
    }
  }

  private enum PreferredServerRetry
  {
    RETURNS,
    STOPPED,
    INITIAL_FALLBACK_HANDSHAKE_FAILS,
    PREFERRED_HANDSHAKE_FAILS,
    SLOW_TOPOLOGY_REPLY,
    SCHEDULER_STOPS
  }

  @DataProvider
  public Object[][] preferredServerAfterConfigurationChange()
  {
    return new Object[][] {
        { PreferredServerRetry.RETURNS },
        { PreferredServerRetry.STOPPED },
        { PreferredServerRetry.INITIAL_FALLBACK_HANDSHAKE_FAILS },
        { PreferredServerRetry.PREFERRED_HANDSHAKE_FAILS },
        { PreferredServerRetry.SLOW_TOPOLOGY_REPLY },
        { PreferredServerRetry.SCHEDULER_STOPS }
    };
  }

  @Test(dataProvider = "preferredServerAfterConfigurationChange", timeOut = 120_000)
  public void retriesThePreferredServerAfterConfigurationChange(PreferredServerRetry scenario) throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer preferred = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer fallback =
        new WithholdingReplicationServer(scenario == PreferredServerRetry.SCHEDULER_STOPS ? 1 : LARGE_WINDOW, 4);
    final AtomicBoolean available = new AtomicBoolean();
    final AtomicInteger probes = new AtomicInteger();
    final CountDownLatch retry = new CountDownLatch(1);
    final CountDownLatch retrySocketClosed = new CountDownLatch(1);
    final CountDownLatch monitorRequested = new CountDownLatch(1);
    final CountDownLatch sendMonitor = new CountDownLatch(1);
    final CountDownLatch probeAfterStop = new CountDownLatch(1);
    final AtomicBoolean stopped = new AtomicBoolean();
    final AtomicBoolean refuseFirstRestore = new AtomicBoolean(true);
    final AtomicReference<Thread> writer = new AtomicReference<>();
    try
    {
      setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
      preferred.cooperateWithRebalance = true;
      fallback.differentGroup = true;
      fallback.cooperateWithRebalance = true;
      if (scenario == PreferredServerRetry.INITIAL_FALLBACK_HANDSHAKE_FAILS)
      {
        fallback.readInsteadOfSendingTopology.set(new CompletableFuture<>());
      }
      if (scenario == PreferredServerRetry.RETURNS || scenario == PreferredServerRetry.SCHEDULER_STOPS)
      {
        fallback.beforeMonitorReply = () -> {
          monitorRequested.countDown();
          await(sendMonitor);
          return null;
        };
      }
      fallback.start();
      final LDAPReplicationDomain domain = startDomain(preferred);
      preferred.beforeStartReply = () -> {
        if (stopped.get())
        {
          probeAfterStop.countDown();
        }
        if (probes.incrementAndGet() > 1)
        {
          if (scenario == PreferredServerRetry.STOPPED)
          {
            preferred.waitForClientCloseOnStart.set(retrySocketClosed);
            retry.countDown();
            return null;
          }
          retry.countDown();
        }
        if (!available.get())
        {
          throw new IOException("the previous session still owns the directory server ID");
        }
        return null;
      };

      final DomainFakeCfg cfg = new DomainFakeCfg(baseDN, DS_ID,
          new TreeSet<>(Arrays.asList(preferred.getAddress(), fallback.getAddress())));
      cfg.setHeartbeatInterval(100000);
      assertEquals(domain.applyConfigurationChange(cfg).getResultCode(), ResultCode.SUCCESS);
      newTimer().repeatUntilSuccess(() -> assertEquals(domain.getRsServerId(), fallback.serverId));
      assertEquals(replaceDescription("published on the fallback during the preferred server retry"), ResultCode.SUCCESS);
      fallback.waitForUpdates(1);
      final CSN onFallback = domain.getLastLocalChange();
      assertEquals(fallback.receivedUpdateCSNs(), List.of(onFallback));
      assertTrue(retry.await(8, SECONDS), "the broker did not retry the preferred server");

      if (scenario != PreferredServerRetry.STOPPED)
      {
        // Pretend the preferred server received the change through a peer so this test isolates server selection.
        preferred.state.update(onFallback);
        if (scenario == PreferredServerRetry.PREFERRED_HANDSHAKE_FAILS)
        {
          // Both servers answer discovery. Only the preferred server fails to complete phase two.
          preferred.withholdTopology = true;
          setConnectionTimeout(0);
          fallback.beforeStartReply = () -> {
            if (preferred.sessionsStarted() > 1 && refuseFirstRestore.getAndSet(false))
            {
              throw new IOException("the previous fallback session is still being deregistered");
            }
            return null;
          };
        }
        else if (scenario == PreferredServerRetry.SLOW_TOPOLOGY_REPLY)
        {
          setConnectionTimeout(SECONDS.toMillis(15));
          preferred.topologyReplyDelayMillis = SECONDS.toMillis(6);
          fallback.topologyReplyDelayMillis = preferred.topologyReplyDelayMillis;
        }
        available.set(true);
        switch (scenario)
        {
        case PREFERRED_HANDSHAKE_FAILS:
          newTimer().repeatUntilSuccess(() -> assertTrue(preferred.sessionsStarted() > 1,
              "the preferred server did not receive StartSessionMsg"));
          newTimer().repeatUntilSuccess(() -> {
            assertTrue(fallback.sessionsStarted() > 1, "the failed handover did not restore the fallback");
            assertEquals(domain.getRsServerId(), fallback.serverId);
            assertTrue(domain.isConnected());
          });
          assertFalse(refuseFirstRestore.get(), "the first attempt to restore the fallback was not exercised");
          assertEquals(replaceDescription("published after the preferred handshake failed"), ResultCode.SUCCESS);
          fallback.waitForUpdates(2);
          assertEquals(fallback.receivedUpdateCSNs(), List.of(onFallback, domain.getLastLocalChange()));
          assertEquals(preferred.sessionsStarted(), 2, "the failed preferred session should only be attempted once");
          break;
        case SCHEDULER_STOPS:
          await(monitorRequested);
          verifyWindowCreditAfterSchedulerShutdown(domain, fallback, sendMonitor, writer);
          break;
        case RETURNS:
          await(monitorRequested);
          // Discovery succeeded. The receiver can process its result after the discovery deadline.
          Thread.sleep(LONG_CONNECTION_TIMEOUT_MS);
          assertEquals(domain.getRsServerId(), fallback.serverId);
          sendMonitor.countDown();
          // Fall through and verify the preferred session.
        case SLOW_TOPOLOGY_REPLY:
          newTimer().repeatUntilSuccess(() -> assertTrue(preferred.sessionsStarted() > 1,
              "the preferred server did not receive StartSessionMsg"));
          // Fall through and verify publication after the delayed topology reply.
        default:
          newTimer().repeatUntilSuccess(() -> assertEquals(domain.getRsServerId(), preferred.serverId,
              "the replication session did not return to the preferred server"));
          assertEquals(replaceDescription("published after returning to the preferred server"), ResultCode.SUCCESS);
          preferred.waitForUpdates(1);
          assertEquals(preferred.receivedUpdateCSNs(), List.of(domain.getLastLocalChange()));
          break;
        }
      }
      else
      {
        domain.disable();
        stopped.set(true);
        assertTrue(retrySocketClosed.await(1, SECONDS), "the disabled domain left its active probe open");
        assertFalse(probeAfterStop.await(1, SECONDS), "the disabled domain probed its former replication server");
        assertFalse(domain.isConnected());
      }
    }
    finally
    {
      sendMonitor.countDown();
      try
      {
        fallback.shutdown();
      }
      finally
      {
        try
        {
          cleanUp(preferred, writer.get());
        }
        finally
        {
          setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
        }
      }
    }
  }

  private void verifyWindowCreditAfterSchedulerShutdown(LDAPReplicationDomain domain,
      WithholdingReplicationServer fallback, CountDownLatch sendMonitor, AtomicReference<Thread> writer)
      throws Exception
  {
    final ReplicationBroker broker = brokerOf(domain);
    final Session session = broker.getSession();
    final AtomicReference<ResultCode> result = new AtomicReference<>();
    writer.set(startThread("write awaiting fallback credit", () ->
        result.set(replaceDescription("published with the scheduler stopped"))));
    newTimer().repeatUntilSuccess(() -> assertTrue(isIn(writer.get(), ReplicationBroker.class, "publish"),
        "the write did not reach the broker"));
    assertEquals(broker.getCurrentSendWindow(), 0);
    assertNull(result.get(), "the write should still be waiting for window credit");

    final DirectoryServer server = DirectoryServer.getInstance();
    final Field cron = DirectoryServer.class.getDeclaredField("cronExecutorService");
    cron.setAccessible(true);
    final Object original = cron.get(server);
    final CronExecutorService stoppedCron = new CronExecutorService();
    stoppedCron.shutdownNow();
    cron.set(server, stoppedCron);
    try
    {
      // The fallback puts the credit after the delayed monitor reply on the same connection.
      fallback.monitorReplyCredit = 1;
      sendMonitor.countDown();
      fallback.waitForUpdates(2);
      writer.get().join(10000);
      assertEquals(result.get(), ResultCode.SUCCESS);
      assertSame(broker.getSession(), session, "the skipped switch must keep reading the fallback session");
      assertEquals(fallback.count(StopMsg.class), 0);

      fallback.giveCredit(1);
      domain.disable();
      fallback.waitForTheSessionToEnd();
      assertNotNull(fallback.lastOffline, "normal teardown did not publish the offline change");
    }
    finally
    {
      cron.set(server, original);
    }
  }

  @Test(timeOut = 120_000)
  public void failoverContinuesAfterTheFastDiscoveryResponderDisappears() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer former = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer first = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    final WithholdingReplicationServer second = new WithholdingReplicationServer(LARGE_WINDOW, 6);
    final boolean firstSortsFirst = first.getAddress().compareTo(second.getAddress()) < 0;
    final WithholdingReplicationServer silent = firstSortsFirst ? first : second;
    final WithholdingReplicationServer survivor = firstSortsFirst ? second : first;
    final CountDownLatch releaseSilent = new CountDownLatch(1);
    final CountDownLatch survivorSessionStart = new CountDownLatch(1);
    final CountDownLatch releaseSurvivor = new CountDownLatch(1);
    final AtomicInteger silentStarts = new AtomicInteger();
    final AtomicInteger survivorStarts = new AtomicInteger();
    Thread writer = null;
    try
    {
      setConnectionTimeout(5_000);
      silent.differentGroup = true;
      survivor.differentGroup = true;
      silent.start();
      survivor.start();
      final LDAPReplicationDomain domain = startDomain(former, 100000, silent.getAddress(), survivor.getAddress());
      assertEquals(domain.getRsServerId(), former.serverId);
      newTimer().repeatUntilSuccess(() -> assertNotNull(former.session.get()));

      silent.beforeStartReply = () -> {
        silentStarts.incrementAndGet();
        releaseSilent.await();
        return null;
      };
      survivor.beforeStartReply = () -> {
        if (survivorStarts.incrementAndGet() == 1)
        {
          Thread.sleep(1_800);
        }
        else
        {
          survivorSessionStart.countDown();
          releaseSurvivor.await();
        }
        return null;
      };
      silent.differentGroup = false;
      survivor.differentGroup = false;
      former.beforeStartReply = () -> {
        former.listenSocket.close();
        return null;
      };
      former.dropTheSession();

      await(survivorSessionStart);
      assertFalse(domain.hasConnectionError(), "the broker declared isolation before using the survivor");
      assertEquals(silentStarts.get(), 1, "the broker retried a silent probe before connecting to the survivor");
      final AtomicReference<ResultCode> result = new AtomicReference<>();
      final Thread localWrite = startThread("write during continued discovery",
          () -> result.set(replaceDescription("after the elected RS disappeared")));
      writer = localWrite;
      newTimer().repeatUntilSuccess(() -> assertTrue(isIn(localWrite, ReplicationBroker.class, "publish"),
          "the write should wait for the surviving RS instead of being rejected"));
      releaseSurvivor.countDown();
      newTimer().repeatUntilSuccess(() -> assertEquals(domain.getRsServerId(), survivor.serverId));
      localWrite.join(10_000);
      assertEquals(result.get(), ResultCode.SUCCESS);
      survivor.waitForUpdates(1);
    }
    finally
    {
      releaseSilent.countDown();
      releaseSurvivor.countDown();
      try
      {
        silent.shutdown();
      }
      finally
      {
        try
        {
          survivor.shutdown();
        }
        finally
        {
          try
          {
            cleanUp(former, writer);
          }
          finally
          {
            setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
          }
        }
      }
    }
  }

  @DataProvider
  public Object[][] discoveryTimeouts()
  {
    return new Object[][] { { 0 }, { 5000 } };
  }

  @Test(dataProvider = "discoveryTimeouts", timeOut = 120_000)
  public void discoveryReachesResponsiveServersWhenThereAreMoreCandidatesThanWorkers(int timeoutMillis)
      throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final List<WithholdingReplicationServer> servers = new ArrayList<>();
    final CountDownLatch releaseReplies = new CountDownLatch(1);
    final CompletableFuture<LDAPReplicationDomain> connected = new CompletableFuture<>();
    final AtomicReference<Thread> starting = new AtomicReference<>();
    try
    {
      setConnectionTimeout(timeoutMillis);
      for (int id = 2; id <= 6; id++)
      {
        servers.add(new WithholdingReplicationServer(LARGE_WINDOW, id));
      }
      servers.sort(Comparator.comparing(WithholdingReplicationServer::getAddress));
      final WithholdingReplicationServer last = servers.get(servers.size() - 1);
      for (WithholdingReplicationServer server : servers)
      {
        if (timeoutMillis != 0)
        {
          // Each reply fits the configured connection timeout, even when discovery has two batches.
          server.beforeStartReply = () -> {
            releaseReplies.await(3, SECONDS);
            return null;
          };
        }
        else if (server != last)
        {
          // Only the last configured server can answer while the test waits.
          server.beforeStartReply = () -> {
            releaseReplies.await();
            return null;
          };
        }
        if (server != last)
        {
          server.start();
        }
      }
      final String[] otherUrls = servers.subList(0, servers.size() - 1).stream()
          .map(WithholdingReplicationServer::getAddress).toArray(String[]::new);
      final List<String> records = errorLogRecordsOf(() -> {
        starting.set(startThread("domain startup", () -> {
          try
          {
            connected.complete(startDomain(last, 100000, otherUrls));
          }
          catch (Exception | AssertionError e)
          {
            connected.completeExceptionally(e);
          }
        }));
        newTimer().repeatUntilSuccess(() ->
            assertTrue(connected.isDone(), "discovery did not connect to a responsive server"));
        return null;
      });
      final LDAPReplicationDomain domain = connected.get();
      assertTrue(domain.isConnected());
      if (timeoutMillis == 0)
      {
        assertEquals(domain.getRsServerId(), last.serverId);
        assertNotNull(recordOf(records, WARN_TIMEOUT_CONNECTING_TO_RS.get(DS_ID, otherUrls[0], baseDN)));
      }
    }
    finally
    {
      releaseReplies.countDown();
      try
      {
        if (starting.get() != null)
        {
          starting.get().join(15_000);
        }
        for (WithholdingReplicationServer server : servers)
        {
          server.shutdown();
        }
        MultimasterReplication.deleteDomain(baseDN);
      }
      finally
      {
        setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
      }
    }
  }

  @DataProvider
  public Object[][] discoveryResponderStartReplyTimeouts()
  {
    return new Object[][] { { 0 }, { 1 } };
  }

  @Test(dataProvider = "discoveryResponderStartReplyTimeouts", timeOut = 120_000)
  public void failoverTriesAnotherDiscoveryResponderWhenTheFormerRsRefusesConnection(int timedOutReplies)
      throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer former = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer survivor = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    final DelayedFailoverHandshake handshake = new DelayedFailoverHandshake(1, timedOutReplies);
    try
    {
      survivor.differentGroup = true;
      survivor.start();
      final LDAPReplicationDomain domain = startDomain(former, 100000, survivor.getAddress());
      assertEquals(domain.getRsServerId(), former.serverId);
      newTimer().repeatUntilSuccess(() -> assertNotNull(former.session.get()));
      assertEquals(replaceDescription("already on both replication servers"), ResultCode.SUCCESS);
      former.waitForUpdates(1);
      survivor.state.update(former.receivedUpdateCSNs().get(0));
      // The former RS has the latest local change, so it wins discovery even with both RSs in the same group.
      assertEquals(replaceDescription("before failover"), ResultCode.SUCCESS);
      former.waitForUpdates(2);
      final CSN beforeFailover = former.receivedUpdateCSNs().get(1);

      survivor.differentGroup = false;
      former.closeListenerAfterNextAccept = true;
      survivor.delayedFailoverHandshake = handshake;
      former.closeTheSession();

      await(handshake.nextStartReceived);
      assertFalse(domain.hasConnectionError(),
          "the broker declared isolation before connecting to the discovery responder");
      handshake.sendNextReply.countDown();
      newTimer().repeatUntilSuccess(() -> {
        assertEquals(domain.getRsServerId(), survivor.serverId);
        assertFalse(domain.hasConnectionError());
      });
      assertEquals(replaceDescription("after failover to the discovery responder"), ResultCode.SUCCESS);
      survivor.waitForUpdates(2);
      assertEquals(survivor.receivedUpdateCSNs(), List.of(beforeFailover, domain.getServerState().getCSN(DS_ID)));
      assertEquals(handshake.starts.get(), 2 + timedOutReplies,
          "the survivor must receive one discovery probe and the expected session starts");
    }
    finally
    {
      handshake.sendNextReply.countDown();
      try
      {
        survivor.shutdown();
      }
      finally
      {
        cleanUp(former);
      }
    }
  }

  @Test(timeOut = 120_000)
  public void queuedStopSkipsTheDiscoveryResponderRetry() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
    final WithholdingReplicationServer former = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer responder = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    final DelayedFailoverHandshake handshake = new DelayedFailoverHandshake(1, 1);
    Thread stopping = null;
    try
    {
      responder.differentGroup = true;
      responder.start();
      final LDAPReplicationDomain domain = startDomain(former, 100000, responder.getAddress());
      final ReplicationBroker broker = brokerOf(domain);
      assertEquals(domain.getRsServerId(), former.serverId);
      assertEquals(replaceDescription("elect the former replication server at failover"), ResultCode.SUCCESS);
      former.waitForUpdates(1);

      responder.differentGroup = false;
      former.closeListenerAfterNextAccept = true;
      responder.delayedFailoverHandshake = handshake;
      handshake.sendNextReply.countDown();
      former.closeTheSession();

      newTimer().repeatUntilSuccess(() -> assertEquals(handshake.starts.get(), 2,
          "the responder must be withholding its first session start reply"));
      final Thread stop = startThread("stop during the responder's start handshake", broker::stop);
      stopping = stop;
      newTimer().repeatUntilSuccess(() -> assertTrue(
          stop.getState() == Thread.State.BLOCKED && isIn(stop, ReplicationBroker.class, "stop"),
          "stop must be waiting for the reconnect to release its lock"));
      stop.join(stopBoundMS());
      assertFalse(stop.isAlive(), "stop did not finish after the first start reply timed out");
      assertEquals(handshake.starts.get(), 2, "the broker retried the responder with a stop queued");
    }
    finally
    {
      try
      {
        responder.shutdown();
      }
      finally
      {
        cleanUp(former, stopping);
        setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
      }
    }
  }

  @Test(timeOut = 120_000)
  public void queuedStopSkipsTheFallbackAfterContinuedDiscovery() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer former = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer responder = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    final DelayedFailoverHandshake handshake = new DelayedFailoverHandshake(0, 0);
    Thread stopping = null;
    try
    {
      setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
      responder.differentGroup = true;
      responder.start();
      final LDAPReplicationDomain domain = startDomain(former, 100000, responder.getAddress());
      final ReplicationBroker broker = brokerOf(domain);
      assertEquals(domain.getRsServerId(), former.serverId);
      newTimer().repeatUntilSuccess(() -> assertNotNull(former.session.get()));

      responder.differentGroup = false;
      responder.delayedFailoverHandshake = handshake;
      former.closeListenerAfterNextAccept = true;
      former.dropTheSession();

      await(handshake.nextStartReceived);
      newTimer().repeatUntilSuccess(() -> assertTrue(Thread.getAllStackTraces().keySet().stream()
          .anyMatch(thread -> waitsIn(thread, ReplicationBroker.class, "retryElectedConnection")),
          "the broker must be waiting for the responder in continued discovery"));
      final Thread stop = startThread("stop during continued discovery", broker::stop);
      stopping = stop;
      newTimer().repeatUntilSuccess(() -> assertTrue(
          stop.getState() == Thread.State.BLOCKED && isIn(stop, ReplicationBroker.class, "stop"),
          "stop must be waiting for the reconnect to release its lock"));

      handshake.sendNextReply.countDown();
      stop.join(stopBoundMS());
      assertFalse(stop.isAlive(), "stop did not finish after the discovery reply");
      assertEquals(handshake.starts.get(), 1, "the responder must receive only the discovery probe");
    }
    finally
    {
      handshake.sendNextReply.countDown();
      try
      {
        responder.shutdown();
      }
      finally
      {
        try
        {
          cleanUp(former, stopping);
        }
        finally
        {
          setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
        }
      }
    }
  }

  @Test(timeOut = 120_000)
  public void reconnectClosesTheSessionWhenTopologyTimesOut() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer(LARGE_WINDOW);
    try
    {
      final LDAPReplicationDomain domain = startDomain(rs);
      newTimer().repeatUntilSuccess(() -> assertNotNull(rs.session.get()));
      final Session originalSession = rs.session.get();

      final CompletableFuture<ReplicationMsg> nextRead = new CompletableFuture<>();
      rs.readInsteadOfSendingTopology.set(nextRead);
      rs.dropTheSession();

      // Observe the broker closing the provisional socket before the fixture is shut down.
      final Throwable failure = expectThrows(ExecutionException.class, () -> nextRead.get(30, SECONDS)).getCause();
      assertTrue(failure instanceof EOFException
          || (failure instanceof SocketException && String.valueOf(failure.getMessage()).startsWith("Connection reset")),
          "expected EOF or connection reset on the provisional session, got " + failure);

      newTimer().repeatUntilSuccess(() -> {
        final Session reconnected = rs.session.get();
        assertNotNull(reconnected, "the replication server did not establish a later session");
        assertNotSame(reconnected, originalSession);
        assertTrue(domain.isConnected());
        assertFalse(domain.hasConnectionError());
      });
    }
    finally
    {
      cleanUp(rs);
    }
  }

  @DataProvider
  public Object[][] assuredReplaySessions()
  {
    // A null replacement leaves the original session open until the replay completes.
    return new Object[][] { { true, null }, { true, true }, { true, false }, { false, true } };
  }

  @Test(dataProvider = "assuredReplaySessions", timeOut = 120_000)
  public void assuredReplayAcknowledgesOnlyItsOriginalSession(boolean sourceInGroup, Boolean replacementInGroup)
      throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final DN dn = DN.valueOf("cn=assured-switch," + baseDN);
    TestCaseUtils.addEntry("dn: " + dn, "objectClass: person", "cn: assured-switch", "sn: assured-switch");
    final CSN csn = new CSNGenerator(OTHER_DS_ID, 0).newCSN();
    final DeleteMsg update = new DeleteMsg(dn, csn, getEntryUUID(dn));
    update.setAssured(true);
    update.setAssuredMode(AssuredMode.SAFE_READ_MODE);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer(LARGE_WINDOW);
    final AtomicReference<Runnable> switchSender = new AtomicReference<>();
    try
    {
      rs.differentGroup = !sourceInGroup;
      final LDAPReplicationDomain domain = startDomain(rs);
      final ReplicationBroker broker = brokerOf(domain);
      assertEquals(broker.getRsGroupId() == domain.getGroupId(), sourceInGroup);
      final Session original = broker.getSession();
      PausePreParsePlugin.pause(OperationType.DELETE, dn);
      newTimer().repeatUntilSuccess(() -> assertNotNull(rs.session.get()));
      rs.session.get().publish(update);
      assertTrue(PausePreParsePlugin.awaitPaused(OperationType.DELETE, 30, SECONDS), "replay did not reach the backend");
      assertTrue(original.closeForSwitch(switchSender::set));
      if (replacementInGroup != null)
      {
        runSwitchSender(switchSender);
        newTimer().repeatUntilSuccess(() -> assertEquals(rs.count(StopMsg.class), 1));
        rs.differentGroup = !replacementInGroup;
        rs.closeTheSession();
        // The same RS ID on a new socket must not inherit the old session's ack.
        newTimer().repeatUntilSuccess(() ->
            assertTrue(domain.isConnected() && broker.getSession() != original && rs.sessionsStarted() == 2));
        assertEquals(broker.getRsGroupId() == domain.getGroupId(), replacementInGroup.booleanValue());
      }

      PausePreParsePlugin.release(OperationType.DELETE);
      assertMonitorAttrValueEventually(baseDN, "replayed-updates", 1, "the assured replay did not finish");
      assertNull(DirectoryServer.getEntry(dn));
      if (replacementInGroup != null)
      {
        assertEquals(domain.getAssuredSrReceivedUpdatesAcked(), 0, "the undelivered ack was counted as sent");
        assertEquals(domain.getAssuredSrReceivedUpdatesNotAcked(), sourceInGroup ? 1 : 0,
            "only the source session's group decides whether an ack was due");
        domain.disable();
        rs.waitForTheSessionToEnd();
        assertEquals(rs.count(AckMsg.class), 0, "the replacement session received the previous session's ack");
      }
      else
      {
        newTimer().repeatUntilSuccess(() -> assertNotNull(rs.lastAck, "the old RS did not receive its ack"));
        assertEquals(rs.lastAck.getCSN(), csn);
        assertFalse(rs.lastAck.hasReplayError());
        assertEquals(domain.getAssuredSrReceivedUpdatesAcked(), 1);
        assertEquals(domain.getAssuredSrReceivedUpdatesNotAcked(), 0);
        runSwitchSender(switchSender);
        newTimer().repeatUntilSuccess(() -> assertEquals(rs.count(StopMsg.class), 1));
        assertEquals(rs.count(AckMsg.class), 1);
      }
    }
    finally
    {
      PausePreParsePlugin.release(OperationType.DELETE);
      runSwitchSender(switchSender);
      cleanUp(rs);
    }
  }

  @Test(timeOut = 120_000)
  public void gracefulStopSendsOfflineWhileTheSwitchSenderIsPending() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer rs = new WithholdingReplicationServer(LARGE_WINDOW);
    final AtomicReference<Runnable> switchSender = new AtomicReference<>();
    Thread disabling = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(rs);
      assertTrue(brokerOf(domain).getSession().closeForSwitch(switchSender::set));
      disabling = startThread("disable during planned switch", domain::disable);
      newTimer().repeatUntilSuccess(() -> assertNotNull(rs.lastOffline, "the healthy old RS did not receive offline"));
      assertEquals(rs.lastOffline.getCSN().getServerId(), DS_ID);
      runSwitchSender(switchSender);
      disabling.join(stopBoundMS());
      assertFalse(disabling.isAlive(), "the graceful stop did not finish");
      rs.waitForTheSessionToEnd();
      assertEquals(rs.count(ReplicaOfflineMsg.class), 1);
      assertEquals(rs.sessionsStarted(), 1);
    }
    finally
    {
      runSwitchSender(switchSender);
      cleanUp(rs, disabling);
    }
  }

  private enum SwitchAtShutdown
  {
    ORDINARY, FORMER_RS_DISAPPEARS, REPLACEMENT_WITHHOLDS_TOPOLOGY, WRONG_GENERATION, CHANGED_GENERATION
  }

  @DataProvider
  public Object[][] switchesAtShutdown()
  {
    return new Object[][] { { SwitchAtShutdown.ORDINARY }, { SwitchAtShutdown.FORMER_RS_DISAPPEARS },
      { SwitchAtShutdown.REPLACEMENT_WITHHOLDS_TOPOLOGY }, { SwitchAtShutdown.WRONG_GENERATION },
      { SwitchAtShutdown.CHANGED_GENERATION } };
  }

  @Test(dataProvider = "switchesAtShutdown", timeOut = 120_000)
  public void gracefulStopSendsOfflineOnTheReplacementAfterTheOldStop(SwitchAtShutdown scenario) throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
    final WithholdingReplicationServer oldRS = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer nextRS = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    final boolean withholdTopology = scenario == SwitchAtShutdown.REPLACEMENT_WITHHOLDS_TOPOLOGY;
    final boolean wrongGeneration = scenario == SwitchAtShutdown.WRONG_GENERATION;
    final boolean changedGeneration = scenario == SwitchAtShutdown.CHANGED_GENERATION;
    final DelayedFailoverHandshake replacementHandshake = new DelayedFailoverHandshake(1, 0);
    if (wrongGeneration)
    {
      replacementHandshake.sendNextReply.countDown();
    }
    Thread disabling = null;
    try
    {
      nextRS.differentGroup = true;
      nextRS.start();
      final LDAPReplicationDomain domain = startDomain(oldRS, 100000, nextRS.getAddress());
      assertEquals(domain.getRsServerId(), oldRS.serverId);
      nextRS.differentGroup = false;
      newTimer().repeatUntilSuccess(() -> assertNotNull(oldRS.session.get()));
      oldRS.advertiseRebalance(nextRS, domain);
      newTimer().repeatUntilSuccess(() -> assertEquals(oldRS.count(StopMsg.class), 1));

      final long stopBound = stopBoundMS();
      final CSN previous = offlineAnnouncementOfTheReplica();
      final Thread stop = startThread("disable after switch StopMsg", domain::disable);
      disabling = stop;
      // Answer the old StopMsg as soon as the concurrent disable tries to publish offline.
      newTimer().repeatUntilSuccess(() -> {
        final CSN announced = offlineAnnouncementOfTheReplica();
        assertTrue(announced != null && !announced.equals(previous), "disable did not announce the offline marker");
      });
      final CSN marker = offlineAnnouncementOfTheReplica();
      if (scenario == SwitchAtShutdown.ORDINARY)
      {
        oldRS.shutdown();
      }
      else
      {
        // The former RS answers discovery, then refuses the elected connection.
        oldRS.delayedFailoverHandshake = new DelayedFailoverHandshake(1, 0, oldRS.listenSocket);
        nextRS.withholdTopology = withholdTopology;
        if (wrongGeneration || changedGeneration)
        {
          nextRS.delayedFailoverHandshake = replacementHandshake;
        }
        if (wrongGeneration)
        {
          nextRS.generationOverride = domain.getGenerationID() + 1;
        }
        if (withholdTopology)
        {
          // The stop's existing deadline leaves time to reach the topology exchange under load.
          // The much longer handshake timeout must not extend it.
          setConnectionTimeout(60_000);
        }
        oldRS.closeTheSession();
        if (changedGeneration)
        {
          await(replacementHandshake.nextStartReceived);
          nextRS.generationOverride = domain.getGenerationID() + 1;
          replacementHandshake.sendNextReply.countDown();
        }
      }

      stop.join(stopBound);
      assertFalse(stop.isAlive(), "the graceful stop did not finish within its budget");
      assertEquals(oldRS.count(ReplicaOfflineMsg.class), 0, "offline was written after the old StopMsg");
      if (withholdTopology || wrongGeneration || changedGeneration)
      {
        if (withholdTopology)
        {
          assertEquals(nextRS.sessionsStarted(), 1, "stop did not attempt to open the replacement session");
        }
        else
        {
          assertEquals(replacementHandshake.starts.get(), wrongGeneration ? 1 : 2);
          assertEquals(nextRS.sessionsStarted(), 0, "stop opened a session with a different generation");
        }
        assertFalse(marker.equals(offlineAnnouncementOfTheReplica()), "stop did not withdraw the undelivered marker");
        assertNull(nextRS.lastOffline, "offline was written before the replacement handshake finished");
      }
      else
      {
        newTimer().repeatUntilSuccess(() ->
            assertNotNull(nextRS.lastOffline, "the replacement RS did not receive offline"));
        nextRS.waitForTheSessionToEnd();
        assertEquals(nextRS.lastOffline.getCSN().getServerId(), DS_ID);
        assertEquals(nextRS.lastOffline.getCSN(), marker);
        assertTrue(nextRS.received.indexOf(ReplicaOfflineMsg.class) < nextRS.received.indexOf(StopMsg.class),
            "offline must precede the replacement session's StopMsg");
      }
    }
    finally
    {
      replacementHandshake.sendNextReply.countDown();
      setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
      try
      {
        nextRS.shutdown();
      }
      finally
      {
        cleanUp(oldRS, disabling);
      }
    }
  }

  private enum ReplacementRecovery { COMPLETE, OLD_WINDOW_EXHAUSTED, OUT_OF_CREDIT, SEARCH_FAILED }

  @DataProvider
  public Object[][] replacementRecoveries()
  {
    return new Object[][] { { ReplacementRecovery.COMPLETE }, { ReplacementRecovery.OLD_WINDOW_EXHAUSTED },
      { ReplacementRecovery.OUT_OF_CREDIT }, { ReplacementRecovery.SEARCH_FAILED } };
  }

  @Test(dataProvider = "replacementRecoveries", timeOut = 120_000)
  public void shutdownOrdersOfflineAfterMissingReplacementHistory(ReplacementRecovery recovery) throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    setConnectionTimeout(LONG_CONNECTION_TIMEOUT_MS);
    final boolean exhaustedOldWindow = recovery == ReplacementRecovery.OLD_WINDOW_EXHAUSTED;
    final WithholdingReplicationServer oldRS = new WithholdingReplicationServer(exhaustedOldWindow ? 3 : LARGE_WINDOW);
    final boolean pauseRecovery = exhaustedOldWindow || recovery == ReplacementRecovery.OUT_OF_CREDIT;
    final WithholdingReplicationServer nextRS = new WithholdingReplicationServer(pauseRecovery ? 1 : LARGE_WINDOW, 4);
    Thread shutdown = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(oldRS, 100000, nextRS.getAddress());
      assertEquals(replaceDescription("shared"), ResultCode.SUCCESS);
      oldRS.waitForUpdates(1);
      final CSN shared = oldRS.receivedUpdateCSNs().get(0);
      final AtomicBoolean searchFailed = new AtomicBoolean();
      if (recovery == ReplacementRecovery.SEARCH_FAILED)
      {
        // This RS needs history older than the in-memory messages. Fail its backend search.
        nextRS.state.update(new CSN(shared.getTime() - 1, 1, DS_ID));
        domain.setMissingChangesSearchHook(search -> {
          searchFailed.set(true);
          search.setResultCode(ResultCode.OPERATIONS_ERROR);
        });
      }
      else
      {
        nextRS.state.update(shared);
      }
      assertEquals(replaceDescription("missing one"), ResultCode.SUCCESS);
      assertEquals(replaceDescription("missing two"), ResultCode.SUCCESS);
      oldRS.waitForUpdates(3);
      final List<CSN> missing = oldRS.receivedUpdateCSNs().subList(1, 3);

      nextRS.start();
      oldRS.advertiseRebalance(nextRS, domain);
      newTimer().repeatUntilSuccess(() -> assertEquals(oldRS.count(StopMsg.class), 1));
      final CSN previous = offlineAnnouncementOfTheReplica();
      shutdown = startThread("shutdown after switch StopMsg", domain::shutdown);
      newTimer().repeatUntilSuccess(() -> {
        final CSN announced = offlineAnnouncementOfTheReplica();
        assertTrue(announced != null && !announced.equals(previous));
      });
      final CSN marker = offlineAnnouncementOfTheReplica();
      oldRS.shutdown();
      if (exhaustedOldWindow)
      {
        // The replacement needs more credit for the second missing update. The announcement
        // must remain pending until it can send both updates and then the offline marker.
        newTimer().repeatUntilSuccess(() -> assertTrue(offlineAnnouncementOfTheReplica() == null
            || nextRS.count(ModifyMsg.class) == 1 && nextRS.count(WindowProbeMsg.class) > 0));
        assertEquals(offlineAnnouncementOfTheReplica(), marker, "shutdown withdrew the marker during recovery");
        assertNull(nextRS.lastOffline);
        nextRS.giveCredit(2);
      }

      shutdown.join(stopBoundMS());
      assertFalse(shutdown.isAlive(), "shutdown exceeded its budget");
      assertEquals(nextRS.sessionsStarted(), 1);
      nextRS.waitForTheSessionToEnd();
      assertEquals(oldRS.count(ReplicaOfflineMsg.class), 0);
      if (recovery == ReplacementRecovery.COMPLETE || exhaustedOldWindow)
      {
        assertEquals(nextRS.receivedUpdateCSNs(), missing);
        assertEquals(nextRS.count(ReplicaOfflineMsg.class), 1);
        assertEquals(nextRS.lastOffline.getCSN(), marker);
        assertTrue(nextRS.received.lastIndexOf(ModifyMsg.class) < nextRS.received.indexOf(ReplicaOfflineMsg.class));
      }
      else
      {
        assertNull(nextRS.lastOffline, "a replacement missing history received the offline marker");
        if (recovery == ReplacementRecovery.SEARCH_FAILED)
        {
          assertTrue(searchFailed.get(), "recovery did not reach the history search");
          assertTrue(nextRS.receivedUpdateCSNs().isEmpty());
        }
        else
        {
          assertEquals(nextRS.receivedUpdateCSNs(), missing.subList(0, 1));
        }
        assertFalse(marker.equals(offlineAnnouncementOfTheReplica()), "the undelivered marker was not withdrawn");
      }
    }
    finally
    {
      setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
      try
      {
        nextRS.shutdown();
      }
      finally
      {
        cleanUp(oldRS, shutdown);
      }
    }
  }

  private static ReplicationBroker brokerOf(LDAPReplicationDomain domain) throws ReflectiveOperationException
  {
    final Field field = ReplicationDomain.class.getDeclaredField("broker");
    field.setAccessible(true);
    return (ReplicationBroker) field.get(domain);
  }

  private static void runSwitchSender(AtomicReference<Runnable> pending)
  {
    final Runnable sender = pending.getAndSet(null);
    if (sender != null)
    {
      sender.run();
    }
  }

  @Test(timeOut = 120_000)
  public void plannedRebalanceReplaysTheOldRsAndPublishesOnTheNewRs() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final DN deleteDN = DN.valueOf("cn=before-switch," + baseDN);
    TestCaseUtils.addEntry("dn: " + deleteDN, "objectClass: top", "objectClass: person",
        "cn: before-switch", "sn: before-switch");
    final String entryUUID = getEntryUUID(deleteDN);
    final WithholdingReplicationServer oldRS = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer nextRS = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    Thread writer = null;
    try
    {
      final LDAPReplicationDomain domain = startDomain(oldRS, 500, nextRS.getAddress());
      assertEquals(domain.getRsServerId(), oldRS.serverId);
      nextRS.start();
      oldRS.advertiseRebalance(nextRS, domain);

      newTimer().repeatUntilSuccess(() -> assertEquals(oldRS.count(StopMsg.class), 1));
      assertEquals(domain.getRsServerId(), oldRS.serverId, "the old RS has not replied yet");

      oldRS.goAway(); // A closing RS stops publishing heartbeats.
      // The RS is still draining its side. Replay this update before replacing its session.
      final CSN remoteCSN = new CSNGenerator(OTHER_DS_ID, 0).newCSN();
      oldRS.session.get().publish(new DeleteMsg(deleteDN, remoteCSN, entryUUID));
      newTimer().repeatUntilSuccess(() -> {
        assertNull(DirectoryServer.getEntry(deleteDN));
        assertEquals(domain.getServerState().getCSN(OTHER_DS_ID), remoteCSN);
      });

      final AtomicReference<ResultCode> result = new AtomicReference<>();
      final Thread localWrite = startThread("write during planned switch",
          () -> result.set(replaceDescription("during planned switch")));
      writer = localWrite;
      newTimer().repeatUntilSuccess(() -> assertTrue(Arrays.stream(localWrite.getStackTrace()).anyMatch(frame ->
          frame.getClassName().equals(ReplicationBroker.class.getName()) && frame.getMethodName().equals("publish")),
          "the local write did not wait for a session to publish on"));
      // Leave the peer draining past the configured connection timeout.
      localWrite.join(SHORT_CONNECTION_TIMEOUT_MS + 500);
      assertEquals(domain.getRsServerId(), oldRS.serverId, "the old RS is still finishing its sends");
      assertEquals(oldRS.receivedUpdateCSNs(), Collections.emptyList());
      assertNull(result.get(), "the write completed before the session could publish it");

      oldRS.closeTheSession();
      new TestTimer.Builder().maxSleep(30, SECONDS).sleepTimes(50, MILLISECONDS).toTimer()
          .repeatUntilSuccess(() -> assertEquals(domain.getRsServerId(), nextRS.serverId));
      localWrite.join(10000);
      assertEquals(result.get(), ResultCode.SUCCESS);
      final CSN localCSN = domain.getServerState().getCSN(DS_ID);
      assertNotNull(localCSN);
      nextRS.waitForUpdates(1);
      assertEquals(nextRS.receivedUpdateCSNs(), Collections.singletonList(localCSN));
    }
    finally
    {
      setConnectionTimeout(SHORT_CONNECTION_TIMEOUT_MS);
      try
      {
        nextRS.shutdown();
      }
      finally
      {
        cleanUp(oldRS, writer);
      }
    }
  }

  @Test(timeOut = 120_000)
  public void plannedRebalanceKeepsLdifDataAndReplaysUpdatesAfterAnInitializationHeader() throws Exception
  {
    final DN ldifBaseDN = DN.valueOf("o=switch-ldif");
    final DN retainedDN = DN.valueOf("cn=retain," + ldifBaseDN);
    final DN replayDN = DN.valueOf("cn=delete," + ldifBaseDN);
    final DN backendDN = DN.valueOf("ds-cfg-backend-id=switchLdif,cn=Backends,cn=config");
    final Path ldifFile = Path.of(TestCaseUtils.createTempFile(
        "dn: " + ldifBaseDN, "objectClass: top", "objectClass: organization", "o: switch-ldif", ""));
    TestCaseUtils.addEntry("dn: " + backendDN, "objectClass: top", "objectClass: ds-cfg-backend",
        "objectClass: ds-cfg-local-backend", "objectClass: ds-cfg-ldif-backend", "ds-cfg-backend-id: switchLdif",
        "ds-cfg-enabled: true", "ds-cfg-java-class: org.opends.server.backends.LDIFBackend",
        "ds-cfg-writability-mode: enabled", "ds-cfg-base-dn: " + ldifBaseDN, "ds-cfg-ldif-file: " + ldifFile);
    final WithholdingReplicationServer oldRS = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer nextRS = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    try
    {
      TestCaseUtils.addEntry("dn: " + retainedDN, "objectClass: top", "objectClass: person",
          "cn: retain", "sn: retain");
      TestCaseUtils.addEntry("dn: " + replayDN, "objectClass: top", "objectClass: person",
          "cn: delete", "sn: delete");
      final String replayUUID = getEntryUUID(replayDN);

      final LDAPReplicationDomain domain = startDomain(ldifBaseDN, oldRS, 100000, nextRS.getAddress());
      final AtomicBoolean importClaimed = new AtomicBoolean();
      domain.setImportClaimHook(() -> importClaimed.set(true));
      assertEquals(domain.getRsServerId(), oldRS.serverId);
      nextRS.start();
      oldRS.advertiseRebalance(nextRS, domain);
      newTimer().repeatUntilSuccess(() -> assertEquals(oldRS.count(StopMsg.class), 1));

      // Hold the stop reply while the DS deals with the remaining frames from the old RS.
      final Session retiring = oldRS.session.get();
      assertTrue(retiring.publish(new InitializeTargetMsg(ldifBaseDN, OTHER_DS_ID, DS_ID, OTHER_DS_ID, 1, 4), null));
      final CSN replayCSN = new CSNGenerator(OTHER_DS_ID, 0).newCSN();
      assertTrue(retiring.publish(new DeleteMsg(replayDN, replayCSN, replayUUID), null));
      newTimer().repeatUntilSuccess(() -> {
        assertFalse(importClaimed.get(), "the old session entered full initialization");
        assertEquals(domain.getServerState().getCSN(OTHER_DS_ID), replayCSN, "the update has not replayed");
      });

      assertEquals(domain.getRsServerId(), oldRS.serverId, "the replay must finish before the stop reply");
      assertNotNull(DirectoryServer.getEntry(retainedDN));
      assertNull(DirectoryServer.getEntry(replayDN));
      final String storedLdif = Files.readString(ldifFile);
      assertTrue(storedLdif.contains("dn: " + retainedDN), "the active LDIF lost an existing entry");
      assertFalse(storedLdif.contains("dn: " + replayDN), "the active LDIF did not record the incremental delete");

      oldRS.goAway();
      oldRS.closeTheSession();
      newTimer().repeatUntilSuccess(() -> assertEquals(domain.getRsServerId(), nextRS.serverId));
    }
    finally
    {
      try
      {
        nextRS.shutdown();
      }
      finally
      {
        try
        {
          oldRS.shutdown();
        }
        finally
        {
          MultimasterReplication.deleteDomain(ldifBaseDN);
          TestCaseUtils.deleteEntry(backendDN);
          Files.deleteIfExists(ldifFile);
          Files.deleteIfExists(Path.of(ldifFile + ".old"));
        }
      }
    }
  }

  @Test(timeOut = 120_000)
  public void plannedRebalanceAbortsOnlyTheOldSessionWhenItDoesNotReply() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer oldRS = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer nextRS = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    try
    {
      final LDAPReplicationDomain domain = startDomain(oldRS, 100000, nextRS.getAddress());
      assertEquals(domain.getRsServerId(), oldRS.serverId);
      nextRS.start();

      final List<String> records = errorLogRecordsOf(() -> {
        oldRS.advertiseRebalance(nextRS, domain);
        newTimer().repeatUntilSuccess(() -> assertEquals(oldRS.count(StopMsg.class), 1));
        // Keep the session open without answering the StopMsg or accepting a new connection.
        oldRS.goAway();
        new TestTimer.Builder().maxSleep(30, SECONDS).sleepTimes(50, MILLISECONDS).toTimer()
            .repeatUntilSuccess(() -> assertEquals(domain.getRsServerId(), nextRS.serverId));
        return null;
      });
      assertTrue(records.stream().anyMatch(record -> record.contains("Timed out switching from replication server")),
          "the switch completed without the expected timeout diagnostic");
      assertEquals(replaceDescription("after the old session timed out"), ResultCode.SUCCESS);
      nextRS.waitForUpdates(1);
    }
    finally
    {
      try
      {
        nextRS.shutdown();
      }
      finally
      {
        cleanUp(oldRS);
      }
    }
  }

  private enum FormerRsDuringFailover
  {
    OFFLINE,
    TIMES_OUT,
    DISAPPEARS_AFTER_PROBE
  }

  @DataProvider
  public Object[][] failoverStartReplyTimeouts()
  {
    return new Object[][] {
        { 0, 1, FormerRsDuringFailover.OFFLINE }, // The discovery probe times out.
        { 1, 1, FormerRsDuringFailover.OFFLINE }, // The elected RS times out after a successful probe.
        { 0, 2, FormerRsDuringFailover.OFFLINE }, // The discovery timeout is followed by another timeout.
        { 1, 2, FormerRsDuringFailover.OFFLINE }, // The elected RS times out again.
        { 0, 1, FormerRsDuringFailover.TIMES_OUT },
        { 0, 1, FormerRsDuringFailover.DISAPPEARS_AFTER_PROBE }
    };
  }

  @Test(dataProvider = "failoverStartReplyTimeouts", timeOut = 120_000)
  public void failoverAllowsOneRetryOfTheSurvivingRs(int successfulProbes, int timedOutReplies,
      FormerRsDuringFailover formerRs) throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer first = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer second = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    // The configured URLs are sorted, so put the original RS first.
    final boolean firstSortsFirst = first.getAddress().compareTo(second.getAddress()) < 0;
    final WithholdingReplicationServer oldRS = firstSortsFirst ? first : second;
    final WithholdingReplicationServer nextRS = firstSortsFirst ? second : first;
    final DelayedFailoverHandshake handshake = new DelayedFailoverHandshake(successfulProbes, timedOutReplies);
    final DelayedFailoverHandshake oldHandshake = new DelayedFailoverHandshake(0, 2);
    Thread writer = null;
    try
    {
      // Answer startup probes while ensuring the original RS wins the election.
      nextRS.differentGroup = true;
      nextRS.start();
      final LDAPReplicationDomain domain = startDomain(oldRS, 100000, nextRS.getAddress());
      assertEquals(domain.getRsServerId(), oldRS.serverId);
      nextRS.differentGroup = false;
      // Allow TLS to finish before exercising the broker's shorter start-reply timeout.
      nextRS.tlsHandshakeTimeoutMS = 8_000;
      nextRS.delayedFailoverHandshake = handshake;
      if (formerRs == FormerRsDuringFailover.OFFLINE)
      {
        oldRS.shutdown();
      }
      else
      {
        newTimer().repeatUntilSuccess(() -> assertNotNull(oldRS.session.get()));
        if (formerRs == FormerRsDuringFailover.TIMES_OUT)
        {
          oldRS.delayedFailoverHandshake = oldHandshake;
        }
        else
        {
          oldRS.beforeStartReply = () -> {
            // Its current discovery connection can still answer after it stops accepting new ones.
            oldRS.listenSocket.close();
            return null;
          };
        }
        oldRS.dropTheSession();
      }

      await(handshake.nextStartReceived);
      final AtomicReference<ResultCode> duringFailover = new AtomicReference<>();
      if (timedOutReplies == 1)
      {
        assertFalse(domain.hasConnectionError(), "the broker declared isolation before retrying the surviving RS");
        if (formerRs == FormerRsDuringFailover.TIMES_OUT)
        {
          assertEquals(oldHandshake.starts.get(), 1, "the broker retried the former RS before the survivor");
        }
        final Thread localWrite = startThread("write during failover retry",
            () -> duringFailover.set(replaceDescription("during failover retry")));
        writer = localWrite;
        newTimer().repeatUntilSuccess(() -> assertTrue(isIn(localWrite, ReplicationBroker.class, "publish"),
            "the write did not reach replication during failover"));
      }
      else
      {
        assertTrue(domain.hasConnectionError(), "the broker did not report isolation after the retry expired");
        assertEquals(replaceDescription("while isolated"), ResultCode.UNWILLING_TO_PERFORM);
      }
      handshake.sendNextReply.countDown();

      newTimer().repeatUntilSuccess(() -> {
        assertEquals(domain.getRsServerId(), nextRS.serverId);
        assertFalse(domain.hasConnectionError(), "the broker did not clear isolation after reconnecting");
      });
      if (writer != null)
      {
        assertEquals(handshake.starts.get(), successfulProbes + timedOutReplies + 1,
            "the surviving RS should have connected on the extra attempt");
        writer.join(10_000);
        assertEquals(duringFailover.get(), ResultCode.SUCCESS);
        final CSN firstCSN = domain.getServerState().getCSN(DS_ID);
        assertNotNull(firstCSN);
        assertEquals(replaceDescription("after failover"), ResultCode.SUCCESS);
        final CSN secondCSN = domain.getServerState().getCSN(DS_ID);
        assertTrue(firstCSN.isOlderThan(secondCSN));
        nextRS.waitForUpdates(2);
        assertEquals(nextRS.receivedUpdateCSNs(), Arrays.asList(firstCSN, secondCSN));
      }
      else
      {
        assertEquals(replaceDescription("after isolation"), ResultCode.SUCCESS);
        nextRS.waitForUpdates(1);
      }
    }
    catch (AssertionError e)
    {
      final IOException tlsFailure = nextRS.firstTlsHandshakeFailure.get();
      if (tlsFailure != null)
      {
        e.addSuppressed(tlsFailure);
      }
      throw e;
    }
    finally
    {
      handshake.sendNextReply.countDown();
      oldHandshake.sendNextReply.countDown();
      try
      {
        nextRS.shutdown();
      }
      finally
      {
        cleanUp(oldRS, writer);
      }
    }
  }

  @Test(timeOut = 120_000)
  public void failoverRetriesElectedRsAfterStartReplyTimeout() throws Exception
  {
    TestCaseUtils.initializeTestBackend(true);
    final WithholdingReplicationServer oldRS = new WithholdingReplicationServer(LARGE_WINDOW);
    final WithholdingReplicationServer otherRS = new WithholdingReplicationServer(LARGE_WINDOW, 4);
    final DelayedFailoverHandshake oldHandshake = new DelayedFailoverHandshake(1, 1);
    final DelayedFailoverHandshake otherHandshake = new DelayedFailoverHandshake(0, 2);
    try
    {
      otherRS.differentGroup = true;
      otherRS.start();
      final LDAPReplicationDomain domain = startDomain(oldRS, 100000, otherRS.getAddress());
      assertEquals(domain.getRsServerId(), oldRS.serverId);
      newTimer().repeatUntilSuccess(() -> assertNotNull(oldRS.session.get()));

      otherRS.differentGroup = false;
      otherRS.delayedFailoverHandshake = otherHandshake;
      oldRS.delayedFailoverHandshake = oldHandshake;
      oldRS.dropTheSession();

      await(oldHandshake.nextStartReceived);
      assertFalse(domain.hasConnectionError(), "the broker declared isolation before retrying the elected RS");
      assertEquals(otherHandshake.starts.get(), 1, "the other RS should only receive the discovery probe");
      oldHandshake.sendNextReply.countDown();

      waitForConnection(domain);
      assertEquals(domain.getRsServerId(), oldRS.serverId);
      assertFalse(domain.hasConnectionError());
      assertEquals(replaceDescription("after retrying the elected RS"), ResultCode.SUCCESS);
      oldRS.waitForUpdates(1);
    }
    finally
    {
      oldHandshake.sendNextReply.countDown();
      otherHandshake.sendNextReply.countDown();
      try
      {
        otherRS.shutdown();
      }
      finally
      {
        cleanUp(oldRS);
      }
    }
  }

  private LDAPReplicationDomain startDomain(WithholdingReplicationServer rs) throws Exception
  {
    // Heartbeats far apart: the session stays up whatever the replication server reads.
    return startDomain(rs, 100000);
  }

  private LDAPReplicationDomain startDomain(WithholdingReplicationServer rs, long heartbeatIntervalMS,
      String... otherServers) throws Exception
  {
    return startDomain(baseDN, rs, heartbeatIntervalMS, otherServers);
  }

  private LDAPReplicationDomain startDomain(DN domainBaseDN, WithholdingReplicationServer rs, long heartbeatIntervalMS,
      String... otherServers) throws Exception
  {
    rs.start();
    final SortedSet<String> servers = new TreeSet<>(Arrays.asList(otherServers));
    servers.add(rs.getAddress());
    final DomainFakeCfg conf = new DomainFakeCfg(domainBaseDN, DS_ID, servers);
    conf.setHeartbeatInterval(heartbeatIntervalMS);
    final LDAPReplicationDomain domain = MultimasterReplication.createNewDomain(conf);
    domain.start();
    waitForConnection(domain);
    return domain;
  }

  private void waitForConnection(final LDAPReplicationDomain domain) throws Exception
  {
    newTimer().repeatUntilSuccess(() -> assertTrue(domain.isConnected(), "the domain is not connected"));
  }

  /**
   * Waits for the thread which publishes the changes the replication server misses to end: until
   * then the domain does not push its own changes, but leaves them to that thread.
   */
  private static void waitForTheRecoveryToEnd() throws Exception
  {
    final String name = "Replica DS(" + DS_ID + ") missing change publisher";
    newTimer().repeatUntilSuccess(() -> {
      for (Thread thread : Thread.getAllStackTraces().keySet())
      {
        assertFalse(thread.isAlive() && thread.getName().startsWith(name), "the recovery still runs");
      }
    });
  }

  /** Sets the connection timeout of the replication provider, which the stop of a broker reads. */
  private static void setConnectionTimeout(long timeoutMS)
  {
    assertEquals(getRootConnection().processModify(
        modifyRequest(PROVIDER_DN, REPLACE, "ds-cfg-connection-timeout", timeoutMS + " ms")).getResultCode(),
        ResultCode.SUCCESS);
    assertEquals(MultimasterReplication.getConnectionTimeoutMS(), timeoutMS);
  }

  private DeleteMsg newDeleteMsg(CSNGenerator csns)
  {
    final CSN csn = csns.newCSN();
    return new DeleteMsg(DN.valueOf("cn=" + csn + "," + baseDN), csn, "entryUUID-" + csn);
  }

  /** No domain reads the session of the broker provided: the credit counts once the case reads it. */
  private static void readTheCredit(final ReplicationBroker broker) throws Exception
  {
    newTimer().repeatUntilSuccess(() -> {
      try
      {
        broker.receive();
      }
      catch (SocketTimeoutException e)
      {
        // Nothing more to read.
      }
      assertEquals(broker.getCurrentSendWindow(), 1, "the credit the replication server gave");
    });
  }

  private static void await(final CountDownLatch latch)
  {
    try
    {
      assertTrue(latch.await(30, SECONDS), "a thread of the case did not get where the case waits for it");
    }
    catch (InterruptedException e)
    {
      throw new IllegalStateException(e);
    }
  }

  /** Waits for stop() to wait for the lock of the pending changes, which a local change holds. */
  private static void waitForTheOfflineMessageToWaitForTheLock(final Thread disabling) throws Exception
  {
    newTimer().repeatUntilSuccess(() -> assertTrue(disabling.getState() == Thread.State.BLOCKED
        && isIn(disabling, PendingChanges.class, "putReplicaOfflineMsg"),
        "stop() does not wait for the lock of the pending changes"));
  }

  /**
   * Returns how many times the error log says, since it was cleared, that the session was closed by
   * the replication server rather than by this server: what the listener reports when a read fails
   * on a session whose close it does not find begun.
   */
  private static int badDisconnectionsLogged()
  {
    int count = 0;
    for (String record : TestCaseUtils.ERROR_TEXT_WRITER.getMessages())
    {
      count += record.contains("msgID=" + WARN_REPLICATION_SERVER_BADLY_DISCONNECTED.ordinal() + " ") ? 1 : 0;
    }
    return count;
  }

  /**
   * Starts a thread which makes changes of {@link #LARGE_MESSAGE_SIZE} until it is told to stop,
   * counting them, and keeping the first result which is no success.
   */
  private Thread startLargeChanges(final BooleanSupplier keepWriting, final AtomicInteger changes,
      final AtomicReference<ResultCode> failed)
  {
    return startThread("writer", () -> {
      while (keepWriting.getAsBoolean() && changes.get() < MAX_LARGE_MESSAGES)
      {
        final ResultCode result = replaceDescription(changes.get() + LARGE_VALUE);
        if (result != ResultCode.SUCCESS)
        {
          failed.compareAndSet(null, result);
        }
        changes.incrementAndGet();
      }
    });
  }

  /**
   * Waits for the writer to stay in a write to the session, the number of the changes it made
   * standing still: the socket buffers are full, and the replication server reads nothing.
   */
  private static void waitForAWriteToBlock(final Thread writer, final AtomicInteger changes) throws Exception
  {
    // Two seconds in a row, so that a pause of the collector in the middle of a write is not taken for it.
    new TestTimer.Builder().maxSleep(20, SECONDS).sleepTimes(50, MILLISECONDS).toTimer().repeatUntilSuccess(() -> {
      assertTrue(writer.isAlive(), "no write blocked after " + changes.get() + " changes");
      final int before = changes.get();
      for (int second = 0; second < 2; second++)
      {
        Thread.sleep(1000);
        assertTrue(changes.get() == before && isIn(writer, Session.class, "send"),
            "no write blocks after " + changes.get() + " changes");
      }
    });
  }

  /** Tells whether the watchdog of a stop of the broker of {@link #OTHER_DS_ID} runs. */
  private static boolean watchdogRuns()
  {
    final String name = "Replica DS(" + OTHER_DS_ID + ") watchdog of the stop";
    for (Thread thread : Thread.getAllStackTraces().keySet())
    {
      if (thread.isAlive() && thread.getName().startsWith(name))
      {
        return true;
      }
    }
    return false;
  }

  /** Tells whether the thread waits, for a lock or for a time, inside the method provided. */
  private static boolean waitsIn(final Thread thread, final Class<?> type, final String method)
  {
    final Thread.State state = thread.getState();
    return (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) && isIn(thread, type, method);
  }

  private static boolean isIn(final Thread thread, final Class<?> type, final String method)
  {
    for (StackTraceElement frame : thread.getStackTrace())
    {
      if (frame.getClassName().equals(type.getName()) && frame.getMethodName().equals(method))
      {
        return true;
      }
    }
    return false;
  }

  private static DSRSShutdownSync shutdownSync() throws Exception
  {
    final Field shutdownSync = MultimasterReplication.class.getDeclaredField("dsrsShutdownSync");
    shutdownSync.setAccessible(true);
    return (DSRSShutdownSync) shutdownSync.get(null);
  }

  /**
   * Returns the CSN of the announcement that the replica of the domain went offline which the
   * shutdown of a collocated replication server would wait for the forward of, if there is one.
   */
  private CSN offlineAnnouncementOfTheReplica() throws Exception
  {
    final Field announcements = DSRSShutdownSync.class.getDeclaredField("replicaOfflineMsgs");
    announcements.setAccessible(true);
    final Map<?, ?> byDomain = (Map<?, ?>) announcements.get(shutdownSync());
    final Map<?, ?> byReplica = (Map<?, ?>) byDomain.get(baseDN);
    final Object announcement = byReplica != null ? byReplica.get(DS_ID) : null;
    if (announcement == null)
    {
      return null;
    }
    final Field csn = announcement.getClass().getDeclaredField("csn");
    csn.setAccessible(true);
    return (CSN) csn.get(announcement);
  }

  private ResultCode replaceDescription(String value)
  {
    return getRootConnection().processModify(modifyRequest(baseDN, REPLACE, "description", value))
        .getResultCode();
  }

  /**
   * How long disabling the domain may take: the stop gives the replication server as long as a
   * connection to it to give credit, and as long again to read what was written, and the bound adds
   * a margin far beyond what the stop needs on top of that, and far below what a stop which waits
   * for the replication server would take: forever. It is also far below the 30 seconds of
   * connection timeout the suite runs with.
   */
  private static long stopBoundMS()
  {
    return 2 * MultimasterReplication.getConnectionTimeoutMS() + 10000;
  }

  private static Thread startThread(String name, Runnable runnable)
  {
    final Thread thread = new Thread(runnable, ReplicationBrokerStopTest.class.getSimpleName() + " " + name);
    thread.setDaemon(true);
    thread.start();
    return thread;
  }

  /**
   * Closes the replication server and then waits for the threads: on a broker which waits for credit
   * whatever happens, only the end of the session ends their wait - the broker finds no replication
   * server to connect to again and gives the publish up.
   */
  private void cleanUp(WithholdingReplicationServer rs, Thread... threads) throws Exception
  {
    rs.shutdown();
    for (Thread thread : threads)
    {
      if (thread != null)
      {
        thread.join(30000);
      }
    }
    // A no-op when no domain was registered.
    MultimasterReplication.deleteDomain(baseDN);
  }

  private static TestTimer newTimer()
  {
    return new TestTimer.Builder().maxSleep(10, SECONDS).sleepTimes(50, MILLISECONDS).toTimer();
  }

  /** Withholds start replies until the broker's read times out, then lets the test release the next reply. */
  private static final class DelayedFailoverHandshake
  {
    private final int successfulProbes;
    private final int timedOutReplies;
    private final ServerSocket formerRsListener;
    private final AtomicInteger starts = new AtomicInteger();
    private final CountDownLatch nextStartReceived = new CountDownLatch(1);
    private final CountDownLatch sendNextReply = new CountDownLatch(1);

    DelayedFailoverHandshake(int successfulProbes, int timedOutReplies)
    {
      this(successfulProbes, timedOutReplies, null);
    }

    DelayedFailoverHandshake(int successfulProbes, int timedOutReplies, ServerSocket formerRsListener)
    {
      this.successfulProbes = successfulProbes;
      this.timedOutReplies = timedOutReplies;
      this.formerRsListener = formerRsListener;
    }

    boolean respond(Session session) throws Exception
    {
      final int startNumber = starts.incrementAndGet();
      if (startNumber == 1 && formerRsListener != null)
      {
        // The former RS has accepted its discovery connection and can answer even after closing its listener.
        formerRsListener.close();
      }
      final int attempt = startNumber - successfulProbes;
      if (attempt >= 1 && attempt <= timedOutReplies)
      {
        session.setSoTimeout(2 * MultimasterReplication.getConnectionTimeoutMS());
        session.receive(); // The broker closes the session after its read deadline.
        return false;
      }
      if (attempt == timedOutReplies + 1)
      {
        nextStartReceived.countDown();
        await(sendNextReply);
      }
      return true;
    }
  }

  /**
   * A replication server which keeps the session of the domain up and reads every message of it,
   * but gives no credit beyond the window it opens the session with - of one update, unless the
   * test opens a larger one - unless the test asks it to. Like a replication server, it reports the
   * changes it received as its state: a domain which finds itself ahead of it republishes what it
   * misses. It sends the heartbeats the domain asks for, stops reading its sessions - or goes away
   * altogether, heartbeats included - when the test asks it to, and serves each connection on a
   * thread of its own, as a replication server does: a session it does not read does not keep the
   * next connection waiting.
   */
  private static final class WithholdingReplicationServer extends Thread
  {
    private static final int RS_ID = 2;

    private final int serverId;
    private final int window;
    private final ServerSocket listenSocket;
    /** The latest session started, until it ends. */
    private final AtomicReference<Session> session = new AtomicReference<>();
    /** Every session being served, the handshakes included, for the shutdown to close. */
    private final List<Session> sessions = new CopyOnWriteArrayList<>();
    private final List<Thread> servers = new CopyOnWriteArrayList<>();
    private final AtomicInteger sessionsStarted = new AtomicInteger();
    private final CompletableFuture<Session> stopReceived = new CompletableFuture<>();
    /** The kinds of the messages received on the sessions, in the order they came. */
    private final List<Class<?>> received = new CopyOnWriteArrayList<>();
    /** The CSNs of the changes received on the sessions, in the order they came. */
    private final List<CSN> updateCSNs = new CopyOnWriteArrayList<>();
    private final BlockingQueue<Integer> returnedWindowCredits = new LinkedBlockingQueue<>();
    private volatile int advertisedReceiveWindow;
    private volatile AckMsg lastAck;
    private volatile ReplicaOfflineMsg lastOffline;
    private volatile boolean differentGroup;
    private volatile boolean cooperateWithRebalance;
    private volatile boolean withholdTopology;
    private volatile long topologyReplyDelayMillis;
    private volatile Long generationOverride;
    private final ServerState state = new ServerState();
    /** Guards {@link #reading} and the changes of {@link #away}. */
    private final Object readingLock = new Object();
    /** Whether the sessions read what the domain writes: each reads one message more once it is not. */
    private boolean reading = true;
    /** Whether this server is away: it then sends no heartbeat, and answers no connection either. */
    private volatile boolean away;
    /** Accept the discovery socket, then refuse the session connection. */
    private volatile boolean closeListenerAfterNextAccept;
    private volatile Callable<Void> beforeStartReply;
    private volatile Callable<Void> beforeMonitorReply;
    private volatile int monitorReplyCredit;
    private final AtomicReference<CountDownLatch> waitForClientCloseOnStart = new AtomicReference<>();
    private volatile Callable<Void> onFirstWindowProbe;
    /** If set, read from the next session after StartSessionMsg instead of sending its topology. */
    private final AtomicReference<CompletableFuture<ReplicationMsg>> readInsteadOfSendingTopology =
        new AtomicReference<>();
    private volatile DelayedFailoverHandshake delayedFailoverHandshake;
    /** A positive timeout applies only to TLS negotiation on this server. */
    private volatile int tlsHandshakeTimeoutMS;
    private final AtomicReference<IOException> firstTlsHandshakeFailure = new AtomicReference<>();

    WithholdingReplicationServer() throws IOException
    {
      this(1);
    }

    WithholdingReplicationServer(int window) throws IOException
    {
      this(window, RS_ID);
    }

    WithholdingReplicationServer(int window, int serverId) throws IOException
    {
      super(ReplicationBrokerStopTest.class.getSimpleName() + " replication server");
      setDaemon(true);
      this.serverId = serverId;
      this.window = window;
      listenSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    }

    int getPort()
    {
      return listenSocket.getLocalPort();
    }

    String getAddress()
    {
      return "127.0.0.1:" + getPort();
    }

    void advertiseRebalance(WithholdingReplicationServer nextRS, LDAPReplicationDomain domain) throws IOException
    {
      advertiseLoad(nextRS, domain, serverId);
    }

    void advertiseLoad(WithholdingReplicationServer peer, LDAPReplicationDomain domain, int otherDsRsId)
        throws IOException
    {
      final long generationId = domain.getGenerationID();
      final byte groupId = domain.getGroupId();
      final DSInfo otherDS = new DSInfo(OTHER_DS_ID, "", otherDsRsId, generationId, ServerStatus.NORMAL_STATUS,
          false, AssuredMode.SAFE_DATA_MODE, (byte) 0, groupId, Collections.emptyList(), Collections.emptyList(),
          Collections.emptyList(), ProtocolVersion.getCurrentVersion());
      final Session current = session.get();
      current.publish(new TopologyMsg(Collections.singletonList(otherDS), Arrays.asList(
          new RSInfo(serverId, getAddress(), generationId, groupId, 1),
          new RSInfo(peer.serverId, peer.getAddress(), generationId, groupId, 1))));
      final MonitorMsg monitor = new MonitorMsg(serverId, DS_ID);
      monitor.setReplServerDbState(state.duplicate());
      assertTrue(current.publish(monitor, null));
      assertTrue(current.publish(monitor, null));
    }

    @Override
    public void run()
    {
      while (!listenSocket.isClosed())
      {
        final Socket socket;
        try
        {
          socket = listenSocket.accept();
          if (closeListenerAfterNextAccept)
          {
            listenSocket.close();
          }
        }
        catch (IOException e)
        {
          // The test closed this server.
          continue;
        }
        final Thread server = new Thread(() -> serve(socket), getName() + " session");
        server.setDaemon(true);
        servers.add(server);
        server.start();
      }
    }

    /**
     * Answers both phases of the handshake: the first connection of the domain only asks for the
     * state of this server and ends with a StopMsg, the one it keeps goes on to start a session.
     */
    private void serve(Socket socket)
    {
      Session s = null;
      int tlsTimeoutMS = 0;
      try
      {
        // A server which is away answers no connection: the connection waits for it to come back.
        waitToBeBack();
        final int readTimeoutMS = MultimasterReplication.getConnectionTimeoutMS();
        tlsTimeoutMS = tlsHandshakeTimeoutMS;
        s = new ReplSessionSecurity().createServerSessionOrThrow(socket,
            tlsTimeoutMS > 0 ? tlsTimeoutMS : readTimeoutMS);
        sessions.add(s);
        if (tlsTimeoutMS > 0)
        {
          s.setSoTimeout(readTimeoutMS);
        }
        final ServerStartMsg start = (ServerStartMsg) s.receive();
        final Callable<Void> hook = beforeStartReply;
        if (hook != null)
        {
          hook.call();
        }
        final CountDownLatch clientClosed = waitForClientCloseOnStart.getAndSet(null);
        if (clientClosed != null)
        {
          try
          {
            s.receive();
          }
          catch (EOFException | SocketException e)
          {
            clientClosed.countDown();
          }
          return;
        }
        final DelayedFailoverHandshake failoverHandshake = delayedFailoverHandshake;
        if (failoverHandshake != null && !failoverHandshake.respond(s))
        {
          return;
        }
        final String url = getAddress();
        final byte groupId = differentGroup ? (byte) (start.getGroupId() + 1) : start.getGroupId();
        final Long override = generationOverride;
        s.publish(new ReplServerStartMsg(serverId, url, start.getBaseDN(), window, state.duplicate(),
            override != null ? override : start.getGenerationId(), start.getSSLEncryption(), groupId, 5000));
        if (!start.getSSLEncryption())
        {
          s.stopEncryption();
        }
        if (!(s.receive() instanceof StartSessionMsg))
        {
          return;
        }
        sessionsStarted.incrementAndGet();
        final CompletableFuture<ReplicationMsg> nextRead = readInsteadOfSendingTopology.getAndSet(null);
        if (nextRead != null)
        {
          try
          {
            // Give the broker its handshake timeout plus time to close the socket.
            s.setSoTimeout(MultimasterReplication.getConnectionTimeoutMS() + 5_000);
            nextRead.complete(s.receive());
          }
          catch (Exception e)
          {
            nextRead.completeExceptionally(e);
          }
          return;
        }
        if (!withholdTopology)
        {
          MILLISECONDS.sleep(topologyReplyDelayMillis);
          s.publish(new TopologyMsg(new ArrayList<DSInfo>(), Collections.singletonList(
              new RSInfo(serverId, url, start.getGenerationId(), groupId, 1))));
          s.setSoTimeout(0);
          advertisedReceiveWindow = start.getWindowSize();
          session.set(s);
          startHeartbeats(s, start.getHeartbeatInterval());
        }
        while (true)
        {
          waitToRead();
          final ReplicationMsg msg = s.receive();
          if (msg instanceof LDAPUpdateMsg)
          {
            final CSN csn = ((LDAPUpdateMsg) msg).getCSN();
            updateCSNs.add(csn);
            state.update(csn);
          }
          received.add(msg.getClass());
          if (msg instanceof StopMsg)
          {
            stopReceived.complete(s);
            if (cooperateWithRebalance)
            {
              return;
            }
          }
          else if (msg instanceof AckMsg)
          {
            lastAck = (AckMsg) msg;
          }
          else if (msg instanceof WindowMsg)
          {
            returnedWindowCredits.add(((WindowMsg) msg).getNumAck());
          }
          else if (msg instanceof ReplicaOfflineMsg)
          {
            lastOffline = (ReplicaOfflineMsg) msg;
          }
          else if (msg instanceof MonitorRequestMsg && cooperateWithRebalance)
          {
            final Callable<Void> beforeReply = beforeMonitorReply;
            if (beforeReply != null)
            {
              beforeReply.call();
            }
            final MonitorMsg monitor = new MonitorMsg(serverId, DS_ID);
            monitor.setReplServerDbState(state.duplicate());
            s.publish(monitor);
            if (monitorReplyCredit > 0)
            {
              s.publish(new WindowMsg(monitorReplyCredit));
            }
          }
          else if (msg instanceof WindowProbeMsg)
          {
            final Callable<Void> onProbe = onFirstWindowProbe;
            if (onProbe != null)
            {
              onFirstWindowProbe = null;
              onProbe.call();
            }
          }
        }
      }
      catch (Exception e)
      {
        if (s == null && tlsTimeoutMS > 0)
        {
          firstTlsHandshakeFailure.compareAndSet(null, new IOException("TLS handshake on replication server "
              + getAddress() + " with peer " + socket.getRemoteSocketAddress(), e));
        }
        // An established session may end when the domain or the test closes it.
      }
      finally
      {
        if (s != null)
        {
          session.compareAndSet(s, null);
          s.close();
          sessions.remove(s);
        }
      }
    }

    private void waitToRead() throws InterruptedException
    {
      synchronized (readingLock)
      {
        while (!reading)
        {
          readingLock.wait();
        }
      }
    }

    private void waitToBeBack() throws InterruptedException
    {
      synchronized (readingLock)
      {
        while (away)
        {
          readingLock.wait();
        }
      }
    }

    /**
     * Sends heartbeats on the session at the interval the domain asked for, as a replication server
     * does from a thread of its own, until the session ends - and none while this server is away.
     */
    private void startHeartbeats(final Session s, final long intervalMS)
    {
      if (intervalMS <= 0)
      {
        return;
      }
      final Thread heartbeats = new Thread(() -> {
        try
        {
          while (!s.closeInitiated())
          {
            Thread.sleep(intervalMS / 2);
            if (!away)
            {
              s.publish(new HeartbeatMsg());
            }
          }
        }
        catch (IOException | InterruptedException e)
        {
          // The session ended.
        }
      }, getName() + " heartbeats");
      heartbeats.setDaemon(true);
      heartbeats.start();
    }

    /** Stops reading the sessions, after the message each of them is reading; the heartbeats go on. */
    void stopReading()
    {
      synchronized (readingLock)
      {
        reading = false;
      }
    }

    /**
     * Goes away as a server whose host is down does, with no reset of its connections: it reads
     * nothing more, sends no heartbeat, and answers no new connection.
     */
    void goAway()
    {
      synchronized (readingLock)
      {
        away = true;
        reading = false;
      }
    }

    /** Reads the sessions again - and, if it was away, sends heartbeats and answers connections again. */
    void resumeReading()
    {
      synchronized (readingLock)
      {
        away = false;
        reading = true;
        readingLock.notifyAll();
      }
    }

    /**
     * Reads the sessions again once the domain closed its session while this server read nothing,
     * and ends that session at once. What the domain left queued at its end goes out once its TCP
     * finds the window open again: from the update the reads here send, or else from its next window
     * probe - and after a stall of seconds the probes are seconds apart, 13 s after a stall of 14 s
     * on Linux, longer than the wait for the end of the session. A heartbeat the other way has the
     * closed end answer with a reset at once: this server reads what reached it, and the read ends.
     */
    void resumeReadingTheSessionTheDomainClosed()
    {
      final Session closed = session.get();
      resumeReading();
      if (closed != null)
      {
        try
        {
          closed.publish(new HeartbeatMsg());
        }
        catch (IOException e)
        {
          // The reset came already.
        }
      }
    }

    /** Ends the latest session in order, with a StopMsg, as a replication server which stops does. */
    void closeTheSession()
    {
      session.get().close();
    }

    /** Drops the latest session with no StopMsg, as a replication server which fails does. */
    void dropTheSession()
    {
      session.get().abort(new IOException("the replication server drops the session"));
    }

    /** Returns how many sessions were started, the connections which only ask for the state left out. */
    int sessionsStarted()
    {
      return sessionsStarted.get();
    }

    int count(Class<? extends ReplicationMsg> kind)
    {
      int count = 0;
      for (Class<?> msg : received)
      {
        count += kind.isAssignableFrom(msg) ? 1 : 0;
      }
      return count;
    }

    /** Returns the kinds of the updates received, replica offline messages included, in order. */
    List<Class<?>> receivedUpdates()
    {
      final List<Class<?>> updates = new ArrayList<>();
      for (Class<?> msg : received)
      {
        if (LDAPUpdateMsg.class.isAssignableFrom(msg) || ReplicaOfflineMsg.class.isAssignableFrom(msg))
        {
          updates.add(msg);
        }
      }
      return updates;
    }

    List<CSN> receivedUpdateCSNs()
    {
      return new ArrayList<>(updateCSNs);
    }

    void giveCredit(int credit) throws IOException
    {
      session.get().publish(new WindowMsg(credit));
    }

    /** Gives credit unless the domain ended the session, before this reads it or while this writes. */
    void giveCreditIfTheSessionIsUp(int credit)
    {
      final Session s = session.get();
      if (s != null)
      {
        try
        {
          s.publish(new WindowMsg(credit));
        }
        catch (IOException e)
        {
          // The domain closed the session in between.
        }
      }
    }

    void waitForUpdates(final int count) throws Exception
    {
      newTimer().repeatUntilSuccess(
          () -> assertEquals(count(LDAPUpdateMsg.class), count, "updates the replication server received"));
    }

    void waitForWindowProbes(final int count) throws Exception
    {
      newTimer().repeatUntilSuccess(() -> assertTrue(count(WindowProbeMsg.class) >= count,
          "window probes the replication server received"));
    }

    /**
     * Waits for the session to end: what the domain wrote to it has all been read by then - or, once
     * the session was ended by a reset, what of it reached this server.
     */
    void waitForTheSessionToEnd() throws Exception
    {
      newTimer().repeatUntilSuccess(() -> assertNull(session.get(), "the session of the domain is still up"));
    }

    void shutdown() throws Exception
    {
      listenSocket.close();
      resumeReading();
      for (Session s : sessions)
      {
        s.close();
      }
      join(30000);
      for (Thread server : servers)
      {
        server.join(30000);
      }
    }
  }
}
