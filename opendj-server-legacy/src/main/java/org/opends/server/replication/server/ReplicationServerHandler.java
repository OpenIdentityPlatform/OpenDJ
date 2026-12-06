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
 * Copyright 2006-2010 Sun Microsystems, Inc.
 * Portions Copyright 2011-2016 ForgeRock AS.
 * Portions Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.replication.server;

import static org.opends.messages.ReplicationMessages.*;
import static org.opends.server.replication.protocol.ProtocolVersion.*;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.concurrent.locks.ReentrantLock;

import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.i18n.slf4j.LocalizedLogger;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.server.config.server.ReplicationServerCfg;
import org.opends.server.api.MonitorData;
import org.opends.server.replication.common.DSInfo;
import org.opends.server.replication.common.CSN;
import org.opends.server.replication.common.RSInfo;
import org.opends.server.replication.common.ServerState;
import org.opends.server.replication.common.ServerStatus;
import org.opends.server.replication.protocol.ChangelogCoverageMsg;
import org.opends.server.replication.protocol.PacketTooLargeException;
import org.opends.server.replication.protocol.ProtocolVersion;
import org.opends.server.replication.protocol.ReplServerStartMsg;
import org.opends.server.replication.protocol.ReplicationMsg;
import org.opends.server.replication.protocol.Session;
import org.opends.server.replication.protocol.StopMsg;
import org.opends.server.replication.protocol.TopologyMsg;
import org.opends.server.replication.protocol.UpdateMsg;
import org.opends.server.replication.server.changelog.api.ChangelogException;
import org.opends.server.types.DirectoryException;
import org.opends.server.types.HostPort;

/**
 * This class defines a server handler, which handles all interaction with a
 * peer replication server.
 */
public class ReplicationServerHandler extends ServerHandler
{
  private static final LocalizedLogger logger = LocalizedLogger.getLoggerForThisClass();
  private static final long CHANGELOG_COVERAGE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15);

  private static final class PendingChangelogCoverage
  {
    private final int requestId;
    private final long generation;
    private final CSN through;
    private final long deadline = System.nanoTime() + CHANGELOG_COVERAGE_TIMEOUT_NANOS;
    private final CompletableFuture<byte[]> reply = new CompletableFuture<>();
    private final CompletableFuture<Long> verifiedRevision = new CompletableFuture<>();

    private PendingChangelogCoverage(int requestId, long generation, CSN through)
    {
      this.requestId = requestId;
      this.generation = generation;
      this.through = through;
    }

    private boolean expired()
    {
      return System.nanoTime() - deadline >= 0;
    }
  }

  /** One check can be pending per outgoing writer. The session reader delivers the reply. */
  private volatile PendingChangelogCoverage pendingChangelogCoverage;
  private int nextChangelogCoverageId;
  private volatile boolean peerSupportsChangelogCoverage;

  /** Properties filled only if remote server is a RS. */
  private String serverAddressURL;
  /**
   * The addresses the remote replication server is known by, built once, when its start
   * message names it: the connect thread compares them on every one of its passes, and
   * {@link HostPort} logs a name it cannot resolve each time it is built from one -- which
   * the fall back of {@code ReplicationServer.serverURLFor()} to the host name of the
   * machine makes an ordinary thing for a peer to name. What the comparison of two of them
   * resolves is reported nowhere above trace, so building them once is what keeps that name
   * out of the error log rather than what keeps it out of the resolver.
   */
  private List<HostPort> addresses = Collections.emptyList();
  /**
   * This collection will contain as many elements as there are
   * LDAP servers connected to the remote replication server.
   */
  private final Map<Integer, LightweightServerHandler> remoteDirectoryServers = new ConcurrentHashMap<>();

  /** Incoming peer knowledge is useful to monitors, but cannot advance the outgoing cursor. */
  private final ServerState receivedState = new ServerState();

  /** Exact recent receipts, bounded like the message queue. Guarded by publishedState. */
  private final Set<CSN> receivedUpdates = new LinkedHashSet<>();
  /** Selected updates and their local generation, awaiting a socket write. Guarded by publishedState. */
  private final Map<CSN, Long> pendingWrites = new HashMap<>();
  /** Filtered writes still awaiting an exact receipt. Guarded by publishedState. */
  private final Set<CSN> discardedWrites = new HashSet<>();
  /** Earliest discard per origin beyond the exact tracking capacity. Guarded by publishedState. */
  private final Map<Integer, CSN> firstOverflowDiscards = new HashMap<>();
  /** Origins with multiple distinct overflow discards whose individual CSNs were forgotten. */
  private final Set<Integer> ambiguousDiscardOrigins = new HashSet<>();
  /** Local changelog generation of the discarded writes. Guarded by publishedState. */
  private long discardedGenerationId = -1;

  @Override
  void recordReceivedUpdate(UpdateMsg update)
  {
    // A DS may have moved to this peer while older updates are still queued here.
    // Its newer CSN does not prove that this peer received that older history.
    if (update.contributesToDomainState())
    {
      synchronized (publishedState)
      {
        final CSN csn = update.getCSN();
        receivedState.update(csn);
        final long localGenerationId = replicationServerDomain.getGenerationId();
        if (generationId != -1 && generationId == localGenerationId)
        {
          // The reader can confirm an exact CSN before or after the writer reports its drop.
          final boolean confirmedDiscard = discardedGenerationId == localGenerationId && confirmDiscard(csn);
          if (pendingWrites.remove(csn, localGenerationId) || confirmedDiscard)
          {
            publishedState.notifyAll();
          }
        }
        receivedUpdates.remove(csn);
        receivedUpdates.add(csn);
        if (receivedUpdates.size() > Math.max(1, maxQueueSize))
        {
          // Forgetting a receipt may resend that record during a later catch-up.
          // It must never turn an incoming maximum into proof of an older prefix.
          receivedUpdates.remove(receivedUpdates.iterator().next());
        }
      }
    }
  }

  @Override
  protected CSN getLatestUnqueuedUpdate(int serverId)
  {
    return replicationServerDomain.getLatestPeerUpdate(serverId);
  }

  @Override
  void requestChangelogCoverage(CSN after, CSN through)
  {
    if (!peerSupportsChangelogCoverage || !canCheckChangelogCoverage())
    {
      return;
    }

    final PendingChangelogCoverage pending;
    synchronized (publishedState)
    {
      if (pendingChangelogCoverage != null || !canCheckChangelogCoverage())
      {
        return;
      }
      pending = new PendingChangelogCoverage(++nextChangelogCoverageId, getGenerationId(), through);
      pendingChangelogCoverage = pending;
    }
    if (!replicationServer.tryCheckChangelogCoverage(() -> verifyLocalChangelogCoverage(pending, after)))
    {
      pendingChangelogCoverage = null;
    }
  }

  private void verifyLocalChangelogCoverage(PendingChangelogCoverage pending, CSN after)
  {
    final long revision = replicationServerDomain.getChangelogRevision(pending.generation);
    if (revision < 0 || !isPending(pending) || pending.expired()
        || !session.tryPublish(new ChangelogCoverageMsg(pending.requestId, pending.generation, after, pending.through)))
    {
      pending.verifiedRevision.complete(null);
      return;
    }
    try
    {
      final byte[] localDigest = replicationServerDomain.digestChangelogInterval(
          after, pending.through, pending.deadline, () -> isPending(pending));
      if (localDigest != null)
      {
        // This continuation runs on the reader or coverage worker, and never occupies a worker waiting for a reply.
        pending.reply.thenAccept(peerDigest ->
            pending.verifiedRevision.complete(Arrays.equals(localDigest, peerDigest) ? revision : null));
        return;
      }
    }
    catch (ChangelogException e)
    {
      logger.traceException(e);
    }
    pending.verifiedRevision.complete(null);
  }

  @Override
  void applyChangelogCoverage()
  {
    final PendingChangelogCoverage pending = pendingChangelogCoverage;
    if (pending == null)
    {
      return;
    }

    if (pending.expired() || super.getServerState().cover(pending.through))
    {
      pendingChangelogCoverage = null;
    }
    else if (pending.verifiedRevision.isDone())
    {
      final Long revision = pending.verifiedRevision.getNow(null);
      if (revision != null)
      {
        resumeAfterConfirmedHistory(pending.through, () -> replicationServerDomain.withCurrentChangelog(
            pending.generation, revision, () -> advanceConfirmedHistory(pending)));
      }
      pendingChangelogCoverage = null;
    }
  }

  private boolean advanceConfirmedHistory(PendingChangelogCoverage pending)
  {
    synchronized (publishedState)
    {
      if (!isPending(pending) || pending.expired())
      {
        return false;
      }
      super.getServerState().update(pending.through);
      publishedState.notifyAll();
      return true;
    }
  }

  private boolean isPending(PendingChangelogCoverage pending)
  {
    return pendingChangelogCoverage == pending && canCheckChangelogCoverage();
  }

  void receiveChangelogCoverage(ChangelogCoverageMsg msg)
  {
    if (msg.isRequest())
    {
      final long deadline = System.nanoTime() + CHANGELOG_COVERAGE_TIMEOUT_NANOS;
      if (!canCheckChangelogCoverage() || getGenerationId() != msg.getGenerationId()
          || !replicationServer.tryCheckChangelogCoverage(() -> sendChangelogCoverage(msg, deadline)))
      {
        session.tryPublish(new ChangelogCoverageMsg(msg.getRequestId(), null));
      }
    }
    else
    {
      final PendingChangelogCoverage pending = pendingChangelogCoverage;
      if (pending != null && pending.requestId == msg.getRequestId())
      {
        pending.reply.complete(msg.getDigest());
      }
    }
  }

  private void sendChangelogCoverage(ChangelogCoverageMsg request, long deadline)
  {
    final long generation = request.getGenerationId();
    final long revision = replicationServerDomain.getChangelogRevision(generation);
    if (revision >= 0)
    {
      try
      {
        final byte[] digest = replicationServerDomain.digestChangelogInterval(
            request.getAfter(), request.getThrough(), deadline,
            () -> canCheckChangelogCoverage() && !Thread.currentThread().isInterrupted());
        if (digest != null && replicationServerDomain.withCurrentChangelog(generation, revision,
            () -> System.nanoTime() - deadline < 0 && canCheckChangelogCoverage()
                && getGenerationId() == generation
                && session.tryPublish(new ChangelogCoverageMsg(request.getRequestId(), digest))))
        {
          return;
        }
      }
      catch (ChangelogException e)
      {
        logger.traceException(e);
      }
    }
    session.tryPublish(new ChangelogCoverageMsg(request.getRequestId(), null));
  }

  private boolean canCheckChangelogCoverage()
  {
    return !shuttingDown() && !replicationServer.isShuttingDown();
  }

  void cancelChangelogCoverage()
  {
    synchronized (publishedState)
    {
      final PendingChangelogCoverage pending = pendingChangelogCoverage;
      if (pending != null)
      {
        pendingChangelogCoverage = null;
        pending.reply.complete(null);
      }
    }
  }

  @Override
  boolean updateServerState(UpdateMsg update)
  {
    synchronized (publishedState)
    {
      if (!super.updateServerState(update))
      {
        return false;
      }
      if (update.contributesToDomainState())
      {
        final CSN csn = update.getCSN();
        if (receivedUpdates.remove(csn))
        {
          // Only the ordered reader advances the cursor. Every older unknown
          // record has been selected, and pendingWrites still fences its delivery.
          publishedState.notifyAll();
          return false;
        }
        pendingWrites.put(csn, replicationServerDomain.getGenerationId());
      }
      return true;
    }
  }

  @Override
  public ServerState getServerState()
  {
    final ServerState knownState = super.getServerState().duplicate();
    knownState.update(receivedState);
    return knownState;
  }

  /** Peer handshake state plus updates actually written, rather than merely dequeued. */
  private final ServerState publishedState = new ServerState();

  @Override
  public void setInitialServerState(ServerState state) throws DirectoryException
  {
    synchronized (publishedState)
    {
      super.setInitialServerState(state);
      receivedState.clear();
      receivedUpdates.clear();
      pendingWrites.clear();
      clearDiscardedWrites(-1);
      publishedState.clear();
      publishedState.update(state);
    }
  }

  /** Records a successful socket write to this peer. */
  void updatePublishedState(CSN csn)
  {
    synchronized (publishedState)
    {
      pendingWrites.remove(csn);
      publishedState.update(csn);
      publishedState.notifyAll();
    }
  }

  /** Releases bookkeeping for a selected update which the writer filters out. */
  void updateDiscardedState(CSN csn)
  {
    synchronized (publishedState)
    {
      final Long selectedGenerationId = pendingWrites.remove(csn);
      final long localGenerationId = replicationServerDomain.getGenerationId();
      // A reset may occur between selection, filtering and reporting the drop.
      // An old selection must not create a barrier in the new local generation.
      if (selectedGenerationId != null && selectedGenerationId == localGenerationId)
      {
        if (discardedGenerationId != localGenerationId)
        {
          clearDiscardedWrites(localGenerationId);
        }
        if (discardedWrites.size() < Math.max(1, maxQueueSize))
        {
          discardedWrites.add(csn);
        }
        else
        {
          // One overflow CSN per origin is still exact. After a second distinct one,
          // retain the earliest barrier until reset: its receipt alone cannot prove the rest.
          final int origin = csn.getServerId();
          final CSN first = firstOverflowDiscards.putIfAbsent(origin, csn);
          if (first != null && !first.equals(csn))
          {
            ambiguousDiscardOrigins.add(origin);
            if (first.isNewerThan(csn))
            {
              firstOverflowDiscards.put(origin, csn);
            }
          }
        }
      }
      publishedState.notifyAll();
    }
  }

  private void clearDiscardedWrites(long localGenerationId)
  {
    discardedWrites.clear();
    firstOverflowDiscards.clear();
    ambiguousDiscardOrigins.clear();
    discardedGenerationId = localGenerationId;
  }

  /** Called under publishedState for a receipt in the generation of the discarded writes. */
  private boolean confirmDiscard(CSN csn)
  {
    final int origin = csn.getServerId();
    return discardedWrites.remove(csn)
        || (!ambiguousDiscardOrigins.contains(origin) && firstOverflowDiscards.remove(origin, csn));
  }

  /** Must be called under publishedState, like selecting a record and completing its write. */
  private boolean delivered(ServerState target)
  {
    for (CSN csn : target)
    {
      if (discardedGenerationId == replicationServerDomain.getGenerationId())
      {
        final CSN firstOverflow = firstOverflowDiscards.get(csn.getServerId());
        if ((firstOverflow != null && !firstOverflow.isNewerThan(csn)) || blocksDelivery(discardedWrites, csn))
        {
          return false;
        }
      }
      if (blocksDelivery(pendingWrites.keySet(), csn))
      {
        return false;
      }
      if (!publishedState.cover(csn) && !super.getServerState().cover(csn))
      {
        return false;
      }
    }
    return true;
  }

  private static boolean blocksDelivery(Set<CSN> outstanding, CSN target)
  {
    for (CSN csn : outstanding)
    {
      if (csn.getServerId() == target.getServerId() && !csn.isNewerThan(target))
      {
        return true;
      }
    }
    return false;
  }

  /** Waits within a shared monotonic deadline for this peer's outstanding direct updates. */
  boolean awaitPublished(ServerState target, long deadline) throws InterruptedException
  {
    synchronized (publishedState)
    {
      while (!delivered(target) && !shuttingDown())
      {
        final long remaining = deadline - System.nanoTime();
        if (remaining <= 0)
        {
          break;
        }
        TimeUnit.NANOSECONDS.timedWait(publishedState, remaining);
      }
      return delivered(target);
    }
  }

  @Override
  public void setGenerationId(long generationId)
  {
    synchronized (publishedState)
    {
      if (this.generationId != generationId)
      {
        cancelChangelogCoverage();
        receivedUpdates.clear();
        receivedState.clear();
        // Changing only the peer's generation does not deliver previously filtered history.
      }
      super.setGenerationId(generationId);
    }
  }

  /**
   * Starts this handler based on a start message received from remote server.
   * @param inReplServerStartMsg The start msg provided by the remote server.
   * @return Whether the remote server requires encryption or not.
   * @throws DirectoryException When a problem occurs.
   */
  private boolean processStartFromRemote(
        ReplServerStartMsg inReplServerStartMsg)
        throws DirectoryException
  {
    try
    {
      short protocolVersion = getCompatibleVersion(inReplServerStartMsg
          .getVersion());
      session.setProtocolVersion(protocolVersion);
      generationId = inReplServerStartMsg.getGenerationId();
      serverId = inReplServerStartMsg.getServerId();
      serverURL = inReplServerStartMsg.getServerURL();
      setServerAddresses(serverURL);
      setBaseDNAndDomain(inReplServerStartMsg.getBaseDN(), false);
      setInitialServerState(inReplServerStartMsg.getServerState());
      setSendWindowSize(inReplServerStartMsg.getWindowSize());
      if (protocolVersion > ProtocolVersion.REPLICATION_PROTOCOL_V1)
      {
        // We support connection from a V1 RS
        // Only V2 protocol has the group id in repl server start message
        this.groupId = inReplServerStartMsg.getGroupId();
      }
    }
    catch(Exception e)
    {
      LocalizableMessage message = LocalizableMessage.raw(e.getLocalizedMessage());
      throw new DirectoryException(ResultCode.OTHER, message);
    }
    return inReplServerStartMsg.getSSLEncryption();
  }

  /**
   * Takes the addresses the remote replication server is known by from the URL its start
   * message named: that URL, which is the address it is configured under, and the address
   * of the connection this session is held on, which is the interface that connection
   * happened to use rather than an identity.
   */
  private void setServerAddresses(String serverURL)
  {
    final HostPort namedAddress = HostPort.valueOf(serverURL);
    // Ensure correct formatting of IPv6 addresses by using a HostPort instance.
    final HostPort connectedAddress =
        new HostPort(session.getRemoteAddress().getHost(), namedAddress.getPort());
    serverAddressURL = connectedAddress.toString();
    addresses = Arrays.asList(namedAddress, connectedAddress);
  }

  /**
   * Creates a new handler object to a remote replication server.
   * @param session The session with the remote RS.
   * @param queueSize The queue size to manage updates to that RS.
   * @param replicationServer The hosting local RS object.
   * @param rcvWindowSize The receiving window size.
   */
  public ReplicationServerHandler(
      Session session,
      int queueSize,
      ReplicationServer replicationServer,
      int rcvWindowSize)
  {
    super(session, queueSize, replicationServer, rcvWindowSize);
  }

  /**
   * Connect the hosting RS to the RS represented by THIS handler
   * on an outgoing connection.
   * <p>
   * A handshake which does not complete is aborted rather than thrown out of here.
   * A peer may stop the handshake with a {@link StopMsg}, and {@link #abortStart}
   * logs nothing when the reason is null. The caller distinguishes a completed
   * connection from an attempt that reached the peer's replication port.
   *
   * @param baseDN The baseDN
   * @param sslEncryption The sslEncryption requested to the remote RS.
   * @return {@code true} when the handshake completed and this handler is started,
   *         {@code false} when it was aborted.
   * @throws DirectoryException when an error occurs.
   */
  public boolean connect(DN baseDN, boolean sslEncryption)
      throws DirectoryException
  {
    return connect(baseDN, sslEncryption, replicationServer.getHandshakeConfiguration());
  }

  boolean connect(DN baseDN, boolean sslEncryption, ReplicationServerCfg dialConfiguration)
      throws DirectoryException
  {
    final BooleanSupplier configurationIsCurrent = () -> !replicationServer.isShuttingDown()
        && replicationServer.getHandshakeConfiguration() == dialConfiguration;
    if (!configurationIsCurrent.getAsBoolean())
    {
      session.close();
      return false;
    }
    // we are the initiator and decides of the encryption
    this.sslEncryption = sslEncryption;

    setBaseDNAndDomain(baseDN, false);
    final ReentrantLock peerLock = replicationServerDomain.peerHandshakeLock();

    try
    {
      peerLock.lockInterruptibly();
      final ReplServerStartMsg outReplServerStartMsg;
      lockDomainNoTimeout();
      try
      {
        localGenerationId = replicationServerDomain.getGenerationId();
        outReplServerStartMsg = createReplServerStartMsg();
      }
      finally
      {
        releaseDomainLock();
      }

      // The peer lock still arbitrates crossed RS connections. DS handshakes can
      // use the domain while this peer has yet to answer the start message.
      if (!configurationIsCurrent.getAsBoolean())
      {
        abortStart(null);
        return false;
      }
      send(outReplServerStartMsg);
      ReplicationMsg msg = session.receive();

      // Reject bad responses
      if (!(msg instanceof ReplServerStartMsg))
      {
        if (msg instanceof StopMsg)
        {
          // Remote replication server is probably shutting down or simultaneous
          // cross-connect detected.
          abortStart(null);
        }
        else
        {
          LocalizableMessage message = ERR_REPLICATION_PROTOCOL_MESSAGE_TYPE.get(msg
              .getClass().getCanonicalName(), "ReplServerStartMsg");
          abortStart(message);
        }
        return false;
      }

      processStartFromRemote((ReplServerStartMsg) msg);
      logStartHandshakeSNDandRCV(outReplServerStartMsg,(ReplServerStartMsg)msg);

      // Until here session is encrypted then it depends on the negotiation
      // The session initiator decides whether to use SSL.
      if (!this.sslEncryption)
      {
        session.stopEncryption();
      }

      if (!lockCurrentHandshake(configurationIsCurrent))
      {
        abortStart(null);
        return false;
      }

      final boolean advertisePeerGeneration = localGenerationId < 0 && generationId > 0;
      boolean refreshTopology = false;
      if (getProtocolVersion() > ProtocolVersion.REPLICATION_PROTOCOL_V1)
      {
        // Advertise the peer's generation when ours is unset (OpenDJ-121).
        // It becomes live only once the peer completes the topology exchange.
        final long advertisedGenerationId = advertisePeerGeneration ? generationId : localGenerationId;
        final long topologyVersion;
        final TopologyMsg outTopoMsg;
        try
        {
          topologyVersion = replicationServerDomain.getRSTopologyVersion();
          outTopoMsg = replicationServerDomain.createTopologyMsgForRS(advertisedGenerationId);
        }
        finally
        {
          releaseDomainLock();
        }

        sendTopoInfo(outTopoMsg);
        final TopologyMsg inTopoMsg = waitForTopoFromRemoteRS();
        if (inTopoMsg == null)
        {
          abortStart(null);
          return false;
        }

        logTopoHandshakeSNDandRCV(outTopoMsg, inTopoMsg);
        if (!lockCurrentHandshake(configurationIsCurrent))
        {
          abortStart(null);
          return false;
        }

        final long committedGenerationId = generationIdAfterHandshake();
        checkGenerationId();
        if (!registerCurrentHandshake(configurationIsCurrent, committedGenerationId))
        {
          abortStart(null);
          return false;
        }
        // A live configuration change can broadcast without taking the domain lock.
        // Compare after registration so a broadcast cannot miss the peer after this check.
        refreshTopology = topologyVersion != replicationServerDomain.getRSTopologyVersion()
            || advertisedGenerationId != committedGenerationId;
        replicationServerDomain.receiveTopoInfoFromRS(inTopoMsg, this, false);
      }
      else if (advertisePeerGeneration)
      {
        // V1 has no topology exchange or registration on this side of the handshake.
        setDomainGenerationIdOnStart(generationId);
      }

      logger.debug(INFO_REPLICATION_SERVER_CONNECTION_TO_RS, getReplicationServerId(), getServerId(),
          replicationServerDomain.getBaseDN(), session.getReadableRemoteAddress());

      super.finalizeStart();
      if (refreshTopology)
      {
        replicationServerDomain.enqueueRSTopologyAfterHandshake();
      }
      return true;
    }
    catch (PacketTooLargeException e)
    {
      // Not the peer going away, see PacketTooLargeException.
      logger.traceException(e);
      abortStart(LocalizableMessage.raw(
          e.getLocalizedMessage() + " Peer: " + session.getReadableRemoteAddress()));
      return false;
    }
    catch (IOException e)
    {
      logger.traceException(e);
      abortStartWithWarning(WARN_RS_DISCONNECTED_DURING_HANDSHAKE.get(
          getReplicationServerId(),
          session.getReadableRemoteAddress()));
      return false;
    }
    catch (DirectoryException e)
    {
      logger.traceException(e);
      abortStart(e.getMessageObject());
      return false;
    }
    catch (Exception e)
    {
      logger.traceException(e);
      abortStart(LocalizableMessage.raw(e.getLocalizedMessage()));
      return false;
    }
    finally
    {
      releaseDomainLock();
      if (peerLock.isHeldByCurrentThread())
      {
        peerLock.unlock();
      }
    }
  }

  /**
   * Starts the handler from a remote ReplServerStart message received from
   * the remote replication server.
   * @param inReplServerStartMsg The provided ReplServerStart message received.
   */
  public void startFromRemoteRS(ReplServerStartMsg inReplServerStartMsg)
  {
    startFromRemoteRS(inReplServerStartMsg, replicationServer.getHandshakeConfiguration());
  }

  void startFromRemoteRS(ReplServerStartMsg inReplServerStartMsg, ReplicationServerCfg handshakeConfiguration)
  {
    localGenerationId = -1;
    ReentrantLock peerLock = null;
    try
    {
      // The initiator decides if the session is encrypted
      sslEncryption = processStartFromRemote(inReplServerStartMsg);
      peerLock = replicationServerDomain.peerHandshakeLock();

      if (!lockDomainWithTimeout(peerLock))
      {
        abortStartWithWarning(WARN_TIMEOUT_WHEN_CROSS_CONNECTION.get(getBaseDN(), serverId,
            session.getReadableRemoteAddress(), getReplicationServerId()));
        return;
      }

      final ReplServerStartMsg outReplServerStartMsg;
      final long committedGenerationId;
      final long topologyVersion;
      final TopologyMsg outTopoMsg;
      try
      {
        if (replicationServerDomain.isAlreadyConnectedToRS(this))
        {
          releaseDomainLock();
          abortStart(null);
          return;
        }

        localGenerationId = replicationServerDomain.getGenerationId();
        outReplServerStartMsg = createReplServerStartMsg();
        committedGenerationId = generationIdAfterHandshake();
        topologyVersion = replicationServerDomain.getRSTopologyVersion();
        outTopoMsg = getProtocolVersion() > ProtocolVersion.REPLICATION_PROTOCOL_V1
            ? replicationServerDomain.createTopologyMsgForRS(committedGenerationId) : null;
      }
      finally
      {
        releaseDomainLock();
      }

      final BooleanSupplier configurationIsCurrent = () -> !replicationServer.incomingHandshakesStopped()
          && replicationServer.getHandshakeConfiguration() == handshakeConfiguration;
      if (!configurationIsCurrent.getAsBoolean())
      {
        abortStart(null);
        return;
      }
      send(outReplServerStartMsg);
      logStartHandshakeRCVandSND(inReplServerStartMsg, outReplServerStartMsg);

      /*
      until here session is encrypted then it depends on the negotiation
      The session initiator decides whether to use SSL.
      */
      if (!sslEncryption)
      {
        session.stopEncryption();
      }

      TopologyMsg inTopoMsg = null;
      if (outTopoMsg != null)
      {
        // The initiator sends the first TopologyMsg. Neither wire operation needs the domain lock.
        inTopoMsg = waitForTopoFromRemoteRS();
        if (inTopoMsg == null || !isHandshakeStateCurrent(configurationIsCurrent, localGenerationId))
        {
          abortStart(null);
          return;
        }

        sendTopoInfo(outTopoMsg);
        logTopoHandshakeRCVandSND(inTopoMsg, outTopoMsg);
      }

      if (!lockCurrentHandshake(configurationIsCurrent))
      {
        abortStart(null);
        return;
      }

      if (inTopoMsg != null || generationId != localGenerationId)
      {
        checkGenerationId();
      }
      else if (logger.isTraceEnabled())
      {
        logger.trace("In " + replicationServer.getMonitorInstanceName()
            + " " + this + " RS V1 with serverID=" + serverId
            + " is connected with the right generation ID");
      }

      if (!registerCurrentHandshake(configurationIsCurrent, committedGenerationId))
      {
        abortStart(null);
        return;
      }

      // Compare after registration because a configuration broadcast does not take the domain lock.
      final boolean refreshTopology = inTopoMsg != null
          && topologyVersion != replicationServerDomain.getRSTopologyVersion();

      // Process TopologyMsg sent by remote RS: store matching new info
      // (this will also warn our connected DSs of the new received info)
      if (inTopoMsg != null)
      {
        replicationServerDomain.receiveTopoInfoFromRS(inTopoMsg, this, false);
      }

      logger.debug(INFO_REPLICATION_SERVER_CONNECTION_FROM_RS, getReplicationServerId(), getServerId(),
          replicationServerDomain.getBaseDN(), session.getReadableRemoteAddress());

      super.finalizeStart();
      if (refreshTopology)
      {
        replicationServerDomain.enqueueRSTopologyAfterHandshake();
      }
    }
    catch (PacketTooLargeException e)
    {
      // Not the peer going away, see PacketTooLargeException.
      logger.traceException(e);
      abortStart(LocalizableMessage.raw(
          e.getLocalizedMessage() + " Peer: " + session.getReadableRemoteAddress()));
    }
    catch (IOException e)
    {
      logger.traceException(e);
      abortStartWithWarning(WARN_RS_DISCONNECTED_DURING_HANDSHAKE.get(
          inReplServerStartMsg.getServerId(), replicationServer.getServerId()));
    }
    catch (DirectoryException e)
    {
      logger.traceException(e);
      abortStart(e.getMessageObject());
    }
    catch (Exception e)
    {
      logger.traceException(e);
      abortStart(LocalizableMessage.raw(e.getLocalizedMessage()));
    }
    finally
    {
      releaseDomainLock();
      if (peerLock != null && peerLock.isHeldByCurrentThread())
      {
        peerLock.unlock();
      }
    }
  }

  /**
   * Acquire both locks within one randomized deadline. If two RSs dial each other,
   * one incoming handshake can give way first so the other connection can finish.
   */
  private boolean lockDomainWithTimeout(ReentrantLock peerLock) throws InterruptedException
  {
    final long timeout = ThreadLocalRandom.current().nextInt(3, 9) * 1000L;
    final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
    return peerLock.tryLock(timeout, TimeUnit.MILLISECONDS)
        && replicationServerDomain.tryLock(Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
  }

  /** Locks the domain only if this handshake still describes the current state. */
  private boolean lockCurrentHandshake(BooleanSupplier configurationIsCurrent)
      throws DirectoryException, InterruptedException
  {
    lockDomainNoTimeout();
    boolean current = false;
    try
    {
      current = isHandshakeStateCurrent(configurationIsCurrent, localGenerationId)
          && !replicationServerDomain.isAlreadyConnectedToRS(this);
      return current;
    }
    finally
    {
      if (!current)
      {
        releaseDomainLock();
      }
    }
  }

  private boolean isHandshakeStateCurrent(BooleanSupplier configurationIsCurrent, long expectedGenerationId)
  {
    return replicationServerDomain.getGenerationId() == expectedGenerationId && configurationIsCurrent.getAsBoolean();
  }

  private boolean registerCurrentHandshake(BooleanSupplier configurationIsCurrent, long committedGenerationId)
  {
    if (!isHandshakeStateCurrent(configurationIsCurrent, committedGenerationId))
    {
      return false;
    }
    replicationServerDomain.register(this);
    // A configuration change can scan the registered handlers without the domain lock.
    return isHandshakeStateCurrent(configurationIsCurrent, committedGenerationId);
  }

  private long generationIdAfterHandshake()
  {
    // Match setDomainGenerationIdOnStart(), which rejects invalid wire values below -1.
    return localGenerationId <= 0 && generationId >= -1 ? generationId : localGenerationId;
  }

  /**
   * Wait for the TopologyMsg from the remote RS.
   * @return the topologyMsg received or {@code null} if stop was received.
   * @throws DirectoryException
   * @throws IOException
   *           If the session failed, which the caller reports as it does a
   *           failure of the session in the first phase of the handshake.
   */
  private TopologyMsg waitForTopoFromRemoteRS()
      throws DirectoryException, IOException
  {
    ReplicationMsg msg;
    try
    {
      msg = session.receive();
    }
    catch (IOException e)
    {
      throw e;
    }
    catch(Exception e)
    {
      LocalizableMessage message = LocalizableMessage.raw(e.getLocalizedMessage());
      throw new DirectoryException(ResultCode.OTHER, message);
    }

    if (!(msg instanceof TopologyMsg))
    {
      if (msg instanceof StopMsg)
      {
        // Remote replication server is probably shutting down, or cross
        // connection attempt.
        return null;
      }

      LocalizableMessage message = ERR_REPLICATION_PROTOCOL_MESSAGE_TYPE.get(
          msg.getClass().getCanonicalName(), "TopologyMsg");
      throw new DirectoryException(ResultCode.OTHER, message);
    }

    // Remote RS sent his topo msg
    TopologyMsg inTopoMsg = (TopologyMsg) msg;

    /* Store remote RS weight if it has one.
     * For protocol version < 4, use default value of 1 for weight
     */
    if (getProtocolVersion() >= ProtocolVersion.REPLICATION_PROTOCOL_V4)
    {
      // List should only contain RS info for sender
      RSInfo rsInfo = inTopoMsg.getRsInfos().get(0);
      weight = rsInfo.getWeight();
    }

    return inTopoMsg;
  }

  /** Applies a generation learned during the handshake or warns about incompatible generations. */
  private void checkGenerationId()
  {
    if (generationId == localGenerationId)
    {
      if (logger.isTraceEnabled())
      {
        logger.trace("In " + replicationServer.getMonitorInstanceName()
            + " RS with serverID=" + serverId
            + " is connected with the right generation ID, same as local ="
            + generationId);
      }
      return;
    }
    if (localGenerationId <= 0)
    {
      // The handshake already advertised this generation where the protocol requires it.
      setDomainGenerationIdOnStart(generationId);
      return;
    }

    // the local RS is initialized
    if (generationId > 0)
    {
      /* Either:
       *
       * 1) The 2 RS have different generationID
       * replicationServerDomain.getGenerationIdSavedStatus() == true
       *
       * if the present RS has received changes regarding its gen ID and so will
       * not change without a reset then we are just degrading the peer.
       *
       * 2) This RS has never received any changes for the current gen ID.
       *
       * Example case:
       * - we are in RS1
       * - RS2 has genId2 from LS2 (genId2 <=> no data in LS2)
       * - RS1 has genId1 from LS1 /genId1 comes from data in suffix
       * - we are in RS1 and we receive a START msg from RS2
       * - Each RS keeps its genID / is degraded and when LS2
       * will be populated from LS1 everything will become ok.
       *
       * Issue:
       * FIXME : Would it be a good idea in some cases to just set the gen ID
       * received from the peer RS specially if the peer has a non null state
       * and we have a null state ?
       * replicationServerDomain.setGenerationId(generationId, false);
       */
      logger.warn(WARN_BAD_GENERATION_ID_FROM_RS, serverId, session.getReadableRemoteAddress(), generationId,
          getBaseDN(), getReplicationServerId(), localGenerationId);
    }
  }

  /** {@inheritDoc} */
  @Override
  public boolean isDataServer()
  {
    return false;
  }

  /**
   * Add the DSinfos of the connected Directory Servers
   * to the List of DSInfo provided as a parameter.
   *
   * @param dsInfos The List of DSInfo that should be updated
   *                with the DSInfo for the remoteDirectoryServers
   *                connected to this ServerHandler.
   */
  public void addDSInfos(List<DSInfo> dsInfos)
  {
    synchronized (remoteDirectoryServers)
    {
      for (LightweightServerHandler ls : remoteDirectoryServers.values())
      {
        dsInfos.add(ls.toDSInfo());
      }
    }
  }

  @Override
  void shutdownWithoutWaiting()
  {
    super.shutdownWithoutWaiting();
    cancelChangelogCoverage();
    // These monitors share their names with a replacement session's monitors.
    // Remove them while the domain lock still excludes that replacement.
    clearRemoteLSHandlers();
  }

  @Override
  void awaitShutdown()
  {
    super.awaitShutdown();
    clearReceivedUpdates();
  }

  private void clearReceivedUpdates()
  {
    synchronized (publishedState)
    {
      receivedUpdates.clear();
      publishedState.notifyAll();
    }
  }

  private void clearRemoteLSHandlers()
  {
    synchronized (remoteDirectoryServers)
    {
      for (LightweightServerHandler lsh : remoteDirectoryServers.values())
      {
        lsh.stopHandler();
      }
      remoteDirectoryServers.clear();
    }
  }

  /**
   * Stores topology information received from a peer RS and that must be kept
   * in RS handler.
   *
   * @param topoMsg The received topology message
   */
  public void processTopoInfoFromRS(TopologyMsg topoMsg)
  {
    // List should only contain RS info for sender
    final RSInfo rsInfo = topoMsg.getRsInfos().get(0);
    peerSupportsChangelogCoverage = topoMsg.supportsChangelogCoverage();
    setGenerationId(rsInfo.getGenerationId());
    groupId = rsInfo.getGroupId();
    weight = rsInfo.getWeight();

    synchronized (remoteDirectoryServers)
    {
      clearRemoteLSHandlers();

      // Creates the new structure according to the message received.
      for (DSInfo dsInfo : topoMsg.getReplicaInfos().values())
      {
        // For each DS connected to the peer RS
        DSInfo clonedDSInfo = dsInfo.cloneWithReplicationServerId(serverId);
        LightweightServerHandler lsh =
            new LightweightServerHandler(this, clonedDSInfo);
        lsh.startHandler();
        remoteDirectoryServers.put(lsh.getServerId(), lsh);
      }
    }
  }

  /**
   * When this handler is connected to a replication server, specifies if
   * a wanted server is connected to this replication server.
   *
   * @param serverId The server we want to know if it is connected
   * to the replication server represented by this handler.
   * @return boolean True is the wanted server is connected to the server
   * represented by this handler.
   */
  public boolean isRemoteLDAPServer(int serverId)
  {
    synchronized (remoteDirectoryServers)
    {
      for (LightweightServerHandler server : remoteDirectoryServers.values())
      {
        if (serverId == server.getServerId())
        {
          return true;
        }
      }
      return false;
    }
  }

  /**
   * When the handler is connected to a replication server, specifies the
   * replication server has remote LDAP servers connected to it.
   *
   * @return boolean True is the replication server has remote LDAP servers
   * connected to it.
   */
  public boolean hasRemoteLDAPServers()
  {
    return !remoteDirectoryServers.isEmpty();
  }

  /**
   * Return a Set containing the servers known by this replicationServer.
   * @return a set containing the servers known by this replicationServer.
   */
  public Set<Integer> getConnectedDirectoryServerIds()
  {
    return remoteDirectoryServers.keySet();
  }

  /** {@inheritDoc} */
  @Override
  public String getMonitorInstanceName()
  {
    return "Connected replication server RS(" + serverId + ") " + serverURL
        + ",cn=" + replicationServerDomain.getMonitorInstanceName();
  }

  @Override
  public MonitorData getMonitorData()
  {
    MonitorData attributes = super.getMonitorData();

    ReplicationDomainMonitorData md = replicationServerDomain.getDomainMonitorData();
    attributes.add("Replication-Server", serverURL);
    attributes.add("missing-changes", md.getMissingChangesRS(serverId));

    ServerState state = md.getRSStates(serverId);
    if (state != null)
    {
      attributes.add("server-state", state.toStringSet());
    }

    return attributes;
  }

  /** {@inheritDoc} */
  @Override
  public String toString()
  {
    if (serverId != 0)
    {
      return "Replication server RS(" + serverId + ") for domain \""
          + replicationServerDomain.getBaseDN() + "\"";
    }
    return "Unknown server";
  }

  /**
   * Gets the status of the connected DS.
   * @return The status of the connected DS.
   */
  @Override
  public ServerStatus getStatus()
  {
    return ServerStatus.INVALID_STATUS;
  }

  /**
   * Retrieves the Address URL for this server handler.
   *
   * @return  The Address URL for this server handler,
   *          in the form of an IP address and port separated by a colon.
   */
  public String getServerAddressURL()
  {
    return serverAddressURL;
  }

  /**
   * Returns whether the remote replication server of this handler is the one the provided
   * handler holds a session with.
   * <p>
   * Either of the two addresses a remote server is known by identifies it, and the one
   * which does depends on where its connection came from: a server reachable at more than
   * one address -- a multi homed host, or a NAT where the address a peer connects
   * <i>from</i> is not the address it is configured <i>as</i> -- is registered under the
   * address of whichever interface the session used, so two sessions with one such server
   * carry two different addresses. What both of them do carry is the address that server
   * names in its start messages, which is the address it is configured under.
   *
   * @param other
   *          the handler to compare the remote server of this one with
   * @return {@code true} if both handlers hold a session with the same replication server
   */
  boolean isSameServerAs(ReplicationServerHandler other)
  {
    for (HostPort address : other.addresses)
    {
      if (isServerAt(address))
      {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns whether the remote replication server of this handler is the one configured at
   * the provided address.
   * <p>
   * Both addresses it is known by are compared, because either of them may be the
   * configured one: the address the remote server names is the address it is configured
   * under in its own configuration, which is the one the rest of the topology configures it
   * at as well, while the address its session came from is the only one known of a server
   * which names an address this configuration does not use.
   * <p>
   * A name neither end can resolve is compared as the name it is, which is what
   * {@link HostPort#equals(Object)} does with it: {@link HostPort#isEquivalentTo(HostPort)}
   * resolves both hosts and answers {@code false} for a name it cannot resolve, even
   * against that same name. The peer which names one is the peer of the fall back of
   * {@code ReplicationServer.serverURLFor()}, whose own host name the rest of the topology
   * has no reason to resolve, and it is the peer the addresses are there for. What that
   * gives up is two servers which share a server id and both name one unresolvable name on
   * one port: they are read as one, as two servers which name the same resolvable address
   * are under the other arm.
   * <p>
   * A pair the names alone do not answer is resolved on every call, and the handshake road
   * makes those calls under the domain lock: both {@code startFromRemoteRS()} and the
   * connect road hold that lock across
   * {@link ReplicationServerDomain#isAlreadyConnectedToRS(ReplicationServerHandler)}, so a
   * resolver which does not answer holds the domain for its own timeout on the road where
   * two handlers of one server id name different hosts. Only replication servers reach it:
   * the handshake of a data server makes no such comparison.
   *
   * @param address
   *          a configured address of a replication server
   * @return {@code true} if the remote server of this handler answers to that address
   */
  boolean isServerAt(HostPort address)
  {
    for (HostPort known : addresses)
    {
      if (address.equals(known) || address.isEquivalentTo(known))
      {
        return true;
      }
    }
    return false;
  }

  /**
   * Receives a topology msg.
   * @param topoMsg The message received.
   * @throws DirectoryException when it occurs.
   * @throws IOException when it occurs.
   */
  public void receiveTopoInfoFromRS(TopologyMsg topoMsg)
  throws DirectoryException, IOException
  {
    replicationServerDomain.receiveTopoInfoFromRS(topoMsg, this, true);
  }

}
