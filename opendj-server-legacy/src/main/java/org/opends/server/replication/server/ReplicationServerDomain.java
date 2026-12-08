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

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;

import net.jcip.annotations.GuardedBy;

import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.i18n.LocalizableMessageBuilder;
import org.forgerock.i18n.slf4j.LocalizedLogger;
import org.forgerock.opendj.ldap.ResultCode;
import org.opends.server.api.MonitorData;
import org.forgerock.opendj.server.config.server.MonitorProviderCfg;
import org.forgerock.opendj.ldap.DN;
import org.opends.server.api.MonitorProvider;
import org.opends.server.core.DirectoryServer;
import org.opends.server.replication.common.CSN;
import org.opends.server.replication.common.DSInfo;
import org.opends.server.replication.common.RSInfo;
import org.opends.server.replication.common.ServerState;
import org.opends.server.replication.common.ServerStatus;
import org.opends.server.replication.common.StatusMachineEvent;
import org.opends.server.replication.protocol.AckMsg;
import org.opends.server.replication.protocol.ChangeStatusMsg;
import org.opends.server.replication.protocol.ChangeTimeHeartbeatMsg;
import org.opends.server.replication.protocol.ErrorMsg;
import org.opends.server.replication.protocol.InitializeRcvAckMsg;
import org.opends.server.replication.protocol.MonitorMsg;
import org.opends.server.replication.protocol.MonitorRequestMsg;
import org.opends.server.replication.protocol.ReplicaOfflineMsg;
import org.opends.server.replication.protocol.ResetGenerationIdMsg;
import org.opends.server.replication.protocol.RoutableMsg;
import org.opends.server.replication.protocol.TopologyMsg;
import org.opends.server.replication.protocol.UpdateMsg;
import org.opends.server.replication.server.changelog.api.ChangelogException;
import org.opends.server.replication.server.changelog.api.DBCursor;
import org.opends.server.replication.server.changelog.api.DBCursor.CursorOptions;
import org.opends.server.replication.server.changelog.api.ReplicationDomainDB;
import org.opends.server.replication.service.DSRSShutdownSync.ForwardingPeer;
import org.opends.server.types.DirectoryException;
import org.opends.server.types.HostPort;

import static org.opends.messages.ReplicationMessages.*;
import static org.opends.server.replication.common.ServerStatus.*;
import static org.opends.server.replication.common.StatusMachineEvent.*;
import static org.opends.server.replication.protocol.ProtocolVersion.*;
import static org.opends.server.replication.server.changelog.api.DBCursor.KeyMatchingStrategy.*;
import static org.opends.server.replication.server.changelog.api.DBCursor.PositionStrategy.*;
import static org.opends.server.util.CollectionUtils.*;
import static org.opends.server.util.StaticUtils.*;

/**
 * This class define an in-memory cache that will be used to store
 * the messages that have been received from an LDAP server or
 * from another replication server and that should be forwarded to
 * other servers.
 *
 * The size of the cache is set by configuration.
 * If the cache becomes bigger than the configured size, the older messages
 * are removed and should they be needed again must be read from the backing
 * file
 *
 * it runs a thread that is responsible for saving the messages
 * received to the disk and for trimming them
 * Decision to trim can be based on disk space or age of the message
 */
public class ReplicationServerDomain extends MonitorProvider<MonitorProviderCfg>
{
  private final DN baseDN;

  /**
   * Periodically verifies whether the connected DSs are late and publishes any
   * pending status messages.
   */
  private final StatusAnalyzer statusAnalyzer;

  /**
   * The monitoring publisher that periodically sends monitoring messages to the
   * topology. Using an AtomicReference to avoid leaking references to costly
   * threads.
   */
  private final AtomicReference<MonitoringPublisher> monitoringPublisher = new AtomicReference<>();
  /** Maintains monitor data for the current domain. */
  private final ReplicationDomainMonitor domainMonitor = new ReplicationDomainMonitor(this);

  /**
   * The following map contains one balanced tree for each replica ID to which
   * we are currently publishing the first update in the balanced tree is the
   * next change that we must push to this particular server.
   */
  private final Map<Integer, DataServerHandler> connectedDSs = new ConcurrentHashMap<>();

  /**
   * This map contains one ServerHandler for each replication servers with which
   * we are connected (so normally all the replication servers) the first update
   * in the balanced tree is the next change that we must push to this
   * particular server.
   */
  private final Map<Integer, ReplicationServerHandler> connectedRSs = new ConcurrentHashMap<>();

  private final ReplicationDomainDB domainDB;
  /** Covers catch-up and monitoring reads, including those of handlers already unregistered. */
  private final ReentrantReadWriteLock changelogReadLock = new ReentrantReadWriteLock(true);
  @GuardedBy("changelogReadLock")
  private boolean acceptChangelogReads = true;

  /** The ReplicationServer that created the current instance. */
  private final ReplicationServer localReplicationServer;

  /**
   * The generationId of the current replication domain. The generationId is
   * computed by hashing the first 1000 entries in the DB.
   */
  private volatile long generationId = -1;

  /** Identifies the changelog even when a reset is followed by adoption of the same generation ID. */
  @GuardedBy("generationIDLock")
  private long changelogRevision;
  /**
   * JNR, this is legacy code, hard to follow logic. I think what this field
   * tries to say is: "is the generationId in use anywhere?", i.e. is there a
   * replication topology in place? As soon as an answer to any of these
   * question comes true, then it is set to true.
   * <p>
   * It looks like the only use of this field is to prevent the
   * {@link #generationId} from being reset by
   * {@link #resetGenerationIdIfPossible()}.
   */
  private volatile boolean generationIdSavedStatus;

  /** The tracer object for the debug logger. */
  private static final LocalizedLogger logger = LocalizedLogger.getLoggerForThisClass();

  /**
   * The id of the message of the warning a peer replication server sends when the generation ids
   * differ, in the form an ErrorMsg carries it on the wire since OpenDJ 3.0.
   */
  private static final String GENERATION_ID_WARNING_MSG_ID =
      WARN_BAD_GENERATION_ID_FROM_RS.resourceName() + "-" + WARN_BAD_GENERATION_ID_FROM_RS.ordinal();

  /**
   * The id an OpenDJ 2.6 replication server gives the same warning: the numeric id of its message
   * descriptor, category SYNC (0x00E00000), severity SEVERE_WARNING (0x00020000), ordinal 77.
   */
  private static final String GENERATION_ID_WARNING_MSG_ID_2X = String.valueOf(0x00E00000 | 0x00020000 | 77);

  /**
   * The needed info for each received assured update message we are waiting
   * acks for.
   * <p>
   * Key: a CSN matching a received update message which requested
   * assured mode usage (either safe read or safe data mode)
   * <p>
   * Value: The object holding every info needed about the already received acks
   * as well as the acks to be received.
   *
   * @see ExpectedAcksInfo For more details, see ExpectedAcksInfo and its sub
   *      classes javadoc.
   */
  private final Map<CSN, ExpectedAcksInfo> waitingAcks = new ConcurrentHashMap<>();

  /**
   * The timer used to run the timeout code (timer tasks) for the assured update
   * messages we are waiting acks for.
   */
  private final Timer assuredTimeoutTimer;
  /**
   * Counter used to purge the timer tasks references in assuredTimeoutTimer,
   * every n number of treated assured messages.
   */
  private int assuredTimeoutTimerPurgeCounter;

  /**
   * Stores pending status messages such as DS change time heartbeats for future
   * forwarding to the rest of the topology. This class is required in order to
   * decouple inbound IO processing from outbound IO processing and avoid
   * potential inter-process deadlocks. In particular, the {@code ServerReader}
   * thread must not send messages.
   */
  private static class PendingStatusMessages
  {
    private final Map<Integer, ChangeTimeHeartbeatMsg> pendingHeartbeats = new HashMap<>(1);
    private final Map<Integer, MonitorMsg> pendingDSMonitorMsgs = new HashMap<>(1);
    private final Map<Integer, MonitorMsg> pendingRSMonitorMsgs = new HashMap<>(1);
    private boolean sendRSTopologyMsg;
    private boolean sendDSTopologyMsg;
    private int excludedDSForTopologyMsg = -1;

    /**
     * Enqueues a TopologyMsg for all the connected directory servers in order
     * to let them know the topology (every known DSs and RSs).
     *
     * @param excludedDS
     *          If not null, the topology message will not be sent to this DS.
     */
    private void enqueueTopoInfoToAllDSsExcept(DataServerHandler excludedDS)
    {
      int excludedServerId = excludedDS != null ? excludedDS.getServerId() : -1;
      if (sendDSTopologyMsg)
      {
        if (excludedServerId != excludedDSForTopologyMsg)
        {
          excludedDSForTopologyMsg = -1;
        }
      }
      else
      {
        sendDSTopologyMsg = true;
        excludedDSForTopologyMsg = excludedServerId;
      }
    }

    /**
     * Enqueues a TopologyMsg for all the connected replication servers in order
     * to let them know our connected LDAP servers.
     */
    private void enqueueTopoInfoToAllRSs()
    {
      sendRSTopologyMsg = true;
    }

    /**
     * Enqueues a ChangeTimeHeartbeatMsg received from a DS for forwarding to
     * all other RS instances.
     *
     * @param msg
     *          The heartbeat message.
     */
    private void enqueueChangeTimeHeartbeatMsg(ChangeTimeHeartbeatMsg msg)
    {
      pendingHeartbeats.put(msg.getCSN().getServerId(), msg);
    }

    private void enqueueDSMonitorMsg(int dsServerId, MonitorMsg msg)
    {
      pendingDSMonitorMsgs.put(dsServerId, msg);
    }

    private void enqueueRSMonitorMsg(int rsServerId, MonitorMsg msg)
    {
      pendingRSMonitorMsgs.put(rsServerId, msg);
    }

    @Override
    public String toString()
    {
      return getClass().getSimpleName()
          + " pendingHeartbeats=" + pendingHeartbeats
          + ", pendingDSMonitorMsgs=" + pendingDSMonitorMsgs
          + ", pendingRSMonitorMsgs=" + pendingRSMonitorMsgs
          + ", sendRSTopologyMsg=" + sendRSTopologyMsg
          + ", sendDSTopologyMsg=" + sendDSTopologyMsg
          + ", excludedDSForTopologyMsg=" + excludedDSForTopologyMsg;
    }
  }

  private final Object pendingStatusMessagesLock = new Object();
  @GuardedBy("pendingStatusMessagesLock")
  private long rsTopologyVersion;

  /** Changes accepted directly from DSs, which this RS owes to every peer in the mesh. */
  private final ServerState directUpdates = new ServerState();
  /** Peer history persisted without being queued to other RSs, including ones registering meanwhile. */
  private final ServerState peerUpdates = new ServerState();
  /** Covers puts whose DS handler may already have been removed by concurrent teardown. */
  private final ReentrantReadWriteLock directUpdateLock = new ReentrantReadWriteLock();
  private volatile boolean acceptDirectUpdates = true;

  @GuardedBy("pendingStatusMessagesLock")
  private PendingStatusMessages pendingStatusMessages = new PendingStatusMessages();

  /**
   * Creates a new ReplicationServerDomain associated to the baseDN.
   *
   * @param baseDN
   *          The baseDN associated to the ReplicationServerDomain.
   * @param localReplicationServer
   *          the ReplicationServer that created this instance.
   */
  public ReplicationServerDomain(DN baseDN,
      ReplicationServer localReplicationServer)
  {
    this.baseDN = baseDN;
    this.localReplicationServer = localReplicationServer;
    this.assuredTimeoutTimer = new Timer("Replication server RS("
        + localReplicationServer.getServerId()
        + ") assured timer for domain \"" + baseDN + "\"", true);
    this.domainDB =
        localReplicationServer.getChangelogDB().getReplicationDomainDB();
    this.statusAnalyzer = new StatusAnalyzer(this);
    DirectoryServer.registerMonitorProvider(this);
  }

  /**
   * Starts the status analyzer of this domain.
   * <p>
   * The analyzer is not started by the constructor so that {@code this} is not published to its
   * thread before construction has completed.
   *
   * @return this domain
   */
  ReplicationServerDomain start()
  {
    statusAnalyzer.start();
    return this;
  }

  /**
   * Add an update that has been received to the list of
   * updates that must be forwarded to all other servers.
   *
   * @param updateMsg  The update that has been received.
   * @param sourceHandler The ServerHandler for the server from which the
   *        update was received
   * @throws IOException When an IO exception happens during the update
   *         processing.
   */
  public void put(UpdateMsg updateMsg, ServerHandler sourceHandler) throws IOException
  {
    try
    {
      if (sourceHandler.isDataServer())
      {
        putDirectUpdate(updateMsg, sourceHandler);
      }
      else
      {
        putUpdate(updateMsg, sourceHandler);
      }
    }
    catch (ChangelogException e)
    {
      // A fatal changelog failure closes every connection. The shutdown drain needs
      // the write lock on this domain, so the publisher must release its read lock first.
      logger.error(ERR_CHANGELOG_SHUTDOWN_DATABASE_ERROR, stackTraceToSingleLineString(e));
      localReplicationServer.shutdown();
    }
  }

  private void putDirectUpdate(UpdateMsg updateMsg, ServerHandler sourceHandler) throws IOException, ChangelogException
  {
    directUpdateLock.readLock().lock();
    try
    {
      if (!acceptDirectUpdates)
      {
        // Do not advance the source state or accept a late read after the shutdown fence.
        throw new IOException("Replication server is closing its directory connections");
      }
      putUpdate(updateMsg, sourceHandler);
    }
    finally
    {
      directUpdateLock.readLock().unlock();
    }
  }

  private void putUpdate(UpdateMsg updateMsg, ServerHandler sourceHandler) throws IOException, ChangelogException
  {
    final long sourceGenerationId = sourceHandler.getGenerationId();
    sourceHandler.recordReceivedUpdate(updateMsg);
    sourceHandler.incrementInCount();
    /*
     * A directory server which already has changes does not give its generation id at the handshake to a
     * replication server which has none (DataServerHandler.waitAndProcessStartSessionFromRemoteDS()): its first
     * update does. The peers learn it only from a TopologyMsg, and forward no update to this replication server
     * while they hold -1 for it, so it is told to them, as in receiveTopoInfoFromRS() (issue #1240).
     */
    if (setGenerationIdIfUnset(sourceHandler.getGenerationId()))
    {
      sendTopoInfoToAll();
    }

    /**
     * If this is an assured message (a message requesting ack), we must
     * construct the ExpectedAcksInfo object with the right number of expected
     * acks before posting message to the writers. Otherwise some writers may
     * have time to post, receive the ack and increment received ack counter
     * (kept in ExpectedAcksInfo object) and we could think the acknowledgment
     * is fully processed although it may be not (some other acks from other
     * servers are not yet arrived). So for that purpose we do a pre-loop
     * to determine to who we will post an assured message.
     * Whether the assured mode is safe read or safe data, we anyway do not
     * support the assured replication feature across topologies with different
     * group ids. The assured feature insures assured replication based on the
     * same locality (group id). For instance in double data center deployment
     * (2 group id usage) with assured replication enabled, an assured message
     * sent from data center 1 (group id = 1) will be sent to servers of both
     * data centers, but one will request and wait acks only from servers of the
     * data center 1.
     */
    final PreparedAssuredInfo preparedAssuredInfo = getPreparedAssuredInfo(updateMsg, sourceHandler);

    if (!sourceHandler.isDataServer() && updateMsg.contributesToDomainState())
    {
      // Record before publication, independently of the current handler set:
      // a peer can register while this update is being written to the changelog.
      synchronized (generationIDLock)
      {
        if (generationId == sourceGenerationId)
        {
          peerUpdates.update(updateMsg.getCSN());
        }
      }
    }

    publishUpdateMsg(updateMsg);

    final List<Integer> assuredServers = getAssuredServers(updateMsg, preparedAssuredInfo);

    /**
     * The update message equivalent to the originally received update message,
     * but with assured flag disabled. This message is the one that should be
     * sent to non eligible servers for assured mode.
     * We need a clone like of the original message with assured flag off, to be
     * posted to servers we don't want to wait the ack from (not normal status
     * servers or servers with different group id). This must be done because
     * the posted message is a reference so each writer queue gets the same
     * reference, thus, changing the assured flag of an object is done for every
     * references posted on every writer queues. That is why we need a message
     * version with assured flag on and another one with assured flag off.
     */
    final NotAssuredUpdateMsg notAssuredUpdateMsg =
        preparedAssuredInfo != null ? new NotAssuredUpdateMsg(updateMsg) : null;

    // Push the message to the replication servers
    if (sourceHandler.isDataServer())
    {
      if (updateMsg.contributesToDomainState())
      {
        synchronized (generationIDLock)
        {
          if (generationId == sourceGenerationId)
          {
            directUpdates.update(updateMsg.getCSN());
          }
        }
      }
      if (updateMsg instanceof ReplicaOfflineMsg)
      {
        pushReplicaOfflineMsgToReplicationServers(
            updateMsg, notAssuredUpdateMsg, assuredServers);
      }
      else
      {
        for (ReplicationServerHandler rsHandler : connectedRSs.values())
        {
          /**
           * Ignore updates to RS with bad gen id
           * (no system managed status for a RS)
           */
          if (!isDifferentGenerationId(rsHandler, updateMsg))
          {
            addUpdate(rsHandler, updateMsg, notAssuredUpdateMsg, assuredServers);
          }
        }
      }
    }

    // Push the message to the LDAP servers
    for (DataServerHandler dsHandler : connectedDSs.values())
    {
      // Do not forward the change to the server that just sent it
      if (dsHandler != sourceHandler
          && !isUpdateMsgFiltered(updateMsg, dsHandler))
      {
        addUpdate(dsHandler, updateMsg, notAssuredUpdateMsg, assuredServers);
      }
    }
  }

  /**
   * Pushes a ReplicaOfflineMsg to the replication servers which have to relay it, recording
   * which of them it goes to before any of them can forward it.
   * <p>
   * Each of them is served by its own writer, and the shutdown of a collocated directory server
   * waits for every one of them to have forwarded the message before it stops the handlers - see
   * DSRSShutdownSync. The recipients are recorded first because a forward reported before they
   * are known ends that wait at once.
   */
  private void pushReplicaOfflineMsgToReplicationServers(UpdateMsg offlineMsg,
      NotAssuredUpdateMsg notAssuredUpdateMsg, List<Integer> assuredServers)
  {
    final List<ReplicationServerHandler> recipients = new ArrayList<>(connectedRSs.size());
    final List<ForwardingPeer> forwarders = new ArrayList<>(connectedRSs.size());
    for (ReplicationServerHandler rsHandler : connectedRSs.values())
    {
      // Ignore updates to RS with bad gen id (no system managed status for a RS)
      if (!isDifferentGenerationId(rsHandler, offlineMsg))
      {
        recipients.add(rsHandler);
        forwarders.add(rsHandler.offlineForwarder());
      }
    }
    localReplicationServer.getDSRSShutdownSync()
        .replicaOfflineMsgDispatched(baseDN, offlineMsg.getCSN(), forwarders);
    for (ReplicationServerHandler rsHandler : recipients)
    {
      /*
       * A recipient whose teardown started while the list was being built has had its message
       * queue cleared already, and its own give-up ran before it was recorded here: queueing for
       * it would only leave the shutdown waiting for a forward which can no longer happen.
       * <p>
       * This is read after the recipients were recorded, and every teardown - stopServer() and
       * unregisterFailedHandshake() - raises the flag before it gives up. So of the two, at
       * least one always sees the other: a teardown whose give-up came too early to find this
       * recipient has necessarily raised the flag this reads.
       */
      if (rsHandler.shuttingDown())
      {
        noLongerAwaitTheForwardOf(rsHandler);
      }
      else
      {
        addUpdate(rsHandler, offlineMsg, notAssuredUpdateMsg, assuredServers);
      }
    }
  }

  private boolean isDifferentGenerationId(ReplicationServerHandler rsHandler,
      UpdateMsg updateMsg)
  {
    final boolean isDifferent = isDifferentGenerationId(rsHandler.getGenerationId());
    if (isDifferent && logger.isTraceEnabled())
    {
      debug("updateMsg " + updateMsg.getCSN()
          + " will not be sent to replication server "
          + rsHandler.getServerId() + " with generation id "
          + rsHandler.getGenerationId() + " different from local "
          + "generation id " + generationId);
    }
    return isDifferent;
  }

  /**
   * Ignore updates to DS in bad BAD_GENID_STATUS or FULL_UPDATE_STATUS.
   * <p>
   * The RSD lock should not be taken here as it is acceptable to have a delay
   * between the time the server has a wrong status and the fact we detect it:
   * the updates that succeed to pass during this time will have no impact on
   * remote server. But it is interesting to not saturate uselessly the network
   * if the updates are not necessary so this check to stop sending updates is
   * interesting anyway. Not taking the RSD lock allows to have better
   * performances in normal mode (most of the time).
   */
  private boolean isUpdateMsgFiltered(UpdateMsg updateMsg, DataServerHandler dsHandler)
  {
    final ServerStatus dsStatus = dsHandler.getStatus();
    if (dsStatus == ServerStatus.BAD_GEN_ID_STATUS)
    {
      if (logger.isTraceEnabled())
      {
        debug("updateMsg " + updateMsg.getCSN()
            + " will not be sent to directory server "
            + dsHandler.getServerId() + " with generation id "
            + dsHandler.getGenerationId() + " different from local "
            + "generation id " + generationId);
      }
      return true;
    }
    else if (dsStatus == ServerStatus.FULL_UPDATE_STATUS)
    {
      if (logger.isTraceEnabled())
      {
        debug("updateMsg " + updateMsg.getCSN()
            + " will not be sent to directory server "
            + dsHandler.getServerId() + " as it is in full update");
      }
      return true;
    }
    // Replica offline messages should not get to a connected DS, they are meant to be
    // exchanged only between RSes
    return updateMsg instanceof ReplicaOfflineMsg;
  }

  private PreparedAssuredInfo getPreparedAssuredInfo(UpdateMsg updateMsg,
      ServerHandler sourceHandler) throws IOException
  {
    // Assured feature is supported starting from replication protocol V2
    if (!updateMsg.isAssured()
        || sourceHandler.getProtocolVersion() < REPLICATION_PROTOCOL_V2)
    {
      return null;
    }

    // According to assured sub-mode, prepare structures to keep track of
    // the acks we are interested in.
    switch (updateMsg.getAssuredMode())
    {
    case SAFE_DATA_MODE:
      sourceHandler.incrementAssuredSdReceivedUpdates();
      return processSafeDataUpdateMsg(updateMsg, sourceHandler);

    case SAFE_READ_MODE:
      sourceHandler.incrementAssuredSrReceivedUpdates();
      return processSafeReadUpdateMsg(updateMsg, sourceHandler);

    default:
      // Unknown assured mode: should never happen
      logger.error(ERR_RS_UNKNOWN_ASSURED_MODE,
          localReplicationServer.getServerId(), updateMsg.getAssuredMode(), baseDN, updateMsg);
      return null;
    }
  }

  private List<Integer> getAssuredServers(UpdateMsg updateMsg, PreparedAssuredInfo preparedAssuredInfo)
  {
    List<Integer> expectedServers = null;
    if (preparedAssuredInfo != null && preparedAssuredInfo.expectedServers != null)
    {
      expectedServers = preparedAssuredInfo.expectedServers;
      // Store the expected acks info into the global map.
      // The code for processing reception of acks for this update will update
      // info kept in this object and if enough acks received, it will send
      // back the final ack to the requester and remove the object from this map
      // OR
      // The following timer will time out and send an timeout ack to the
      // requester if the acks are not received in time. The timer will also
      // remove the object from this map.
      final CSN csn = updateMsg.getCSN();
      waitingAcks.put(csn, preparedAssuredInfo.expectedAcksInfo);

      // Arm timer for this assured update message (wait for acks until it times out)
      final AssuredTimeoutTask assuredTimeoutTask = new AssuredTimeoutTask(csn);
      assuredTimeoutTimer.schedule(assuredTimeoutTask, localReplicationServer.getAssuredTimeout());
      // Purge timer every 100 treated messages
      assuredTimeoutTimerPurgeCounter++;
      if ((assuredTimeoutTimerPurgeCounter % 100) == 0)
      {
        assuredTimeoutTimer.purge();
      }
    }

    return expectedServers != null ? expectedServers : Collections.<Integer> emptyList();
  }

  private void publishUpdateMsg(UpdateMsg updateMsg) throws ChangelogException
  {
    if (updateMsg instanceof ReplicaOfflineMsg)
    {
      final ReplicaOfflineMsg offlineMsg = (ReplicaOfflineMsg) updateMsg;
      this.domainDB.notifyReplicaOffline(baseDN, offlineMsg.getCSN());
      return;
    }

    if (this.domainDB.publishUpdateMsg(baseDN, updateMsg))
    {
      /*
       * JNR: Matt and I had a hard time figuring out where to put this
       * synchronized block. We elected to put it here, but without a strong
       * conviction.
       */
      synchronized (generationIDLock)
      {
        /*
         * JNR: I think the generationIdSavedStatus is set to true because
         * method above created a ReplicaDB which assumes the generationId was
         * communicated to another server. Hence setting true on this field
         * prevent the generationId from being reset.
         */
        generationIdSavedStatus = true;
      }
    }
  }

  private void addUpdate(ServerHandler sHandler, UpdateMsg updateMsg,
      NotAssuredUpdateMsg notAssuredUpdateMsg, List<Integer> assuredServers)
  {
    // Assured mode: post an assured or not assured matching update message
    // according to what has been computed for the destination server
    if (notAssuredUpdateMsg != null
        && !assuredServers.contains(sHandler.getServerId()))
    {
      sHandler.add(notAssuredUpdateMsg);
    }
    else
    {
      sHandler.add(updateMsg);
    }
  }

  /**
   * Helper class to be the return type of a method that processes a just
   * received assured update message:
   * - processSafeReadUpdateMsg
   * - processSafeDataUpdateMsg
   * This is a facility to pack many interesting returned object.
   */
  private static class PreparedAssuredInfo
  {
      /**
       * The list of servers identified as servers we are interested in
       * receiving acks from. If this list is not null, then expectedAcksInfo
       * should be not null.
       * Servers that are not in this list are servers not eligible for an ack
       * request.
       */
      public List<Integer> expectedServers;

      /**
       * The constructed ExpectedAcksInfo object to be used when acks will be
       * received. Null if expectedServers is null.
       */
      public ExpectedAcksInfo expectedAcksInfo;
  }

  /**
   * Process a just received assured update message in Safe Read mode. If the
   * ack can be sent immediately, it is done here. This will also determine to
   * which suitable servers an ack should be requested from, and which ones are
   * not eligible for an ack request.
   * This method is an helper method for the put method. Have a look at the put
   * method for a better understanding.
   * @param update The just received assured update to process.
   * @param sourceHandler The ServerHandler for the server from which the
   *        update was received
   * @return A suitable PreparedAssuredInfo object that contains every needed
   * info to proceed with post to server writers.
   * @throws IOException When an IO exception happens during the update
   *         processing.
   */
  private PreparedAssuredInfo processSafeReadUpdateMsg(
    UpdateMsg update, ServerHandler sourceHandler) throws IOException
  {
    CSN csn = update.getCSN();
    byte groupId = localReplicationServer.getGroupId();
    byte sourceGroupId = sourceHandler.getGroupId();
    List<Integer> expectedServers = new ArrayList<>();
    List<Integer> wrongStatusServers = new ArrayList<>();

    if (sourceGroupId == groupId)
      // Assured feature does not cross different group ids
    {
      if (sourceHandler.isDataServer())
      {
        collectRSsEligibleForAssuredReplication(groupId, expectedServers);
      }

      // Look for DS eligible for assured
      for (DataServerHandler dsHandler : connectedDSs.values())
      {
        // Don't forward the change to the server that just sent it
        if (dsHandler == sourceHandler)
        {
          continue;
        }
        if (dsHandler.getGroupId() == groupId)
          // No ack expected from a DS with different group id
        {
          ServerStatus serverStatus = dsHandler.getStatus();
          if (serverStatus == ServerStatus.NORMAL_STATUS)
          {
            expectedServers.add(dsHandler.getServerId());
          } else if (serverStatus == ServerStatus.DEGRADED_STATUS) {
            // No ack expected from a DS with wrong status
            wrongStatusServers.add(dsHandler.getServerId());
          }
          /*
           * else
           * BAD_GEN_ID_STATUS or FULL_UPDATE_STATUS:
           * We do not want this to be reported as an error to the update
           * maker -> no pollution or potential misunderstanding when
           * reading logs or monitoring and it was just administration (for
           * instance new server is being configured in topo: it goes in bad
           * gen then full update).
           */
        }
      }
    }

    // Return computed structures
    PreparedAssuredInfo preparedAssuredInfo = new PreparedAssuredInfo();
    if (!expectedServers.isEmpty())
    {
      // Some other acks to wait for
      preparedAssuredInfo.expectedAcksInfo = new SafeReadExpectedAcksInfo(csn,
        sourceHandler, expectedServers, wrongStatusServers);
      preparedAssuredInfo.expectedServers = expectedServers;
    }

    if (preparedAssuredInfo.expectedServers == null)
    {
      // No eligible servers found, send the ack immediately
      sourceHandler.send(new AckMsg(csn));
    }

    return preparedAssuredInfo;
  }

  /**
   * Process a just received assured update message in Safe Data mode. If the
   * ack can be sent immediately, it is done here. This will also determine to
   * which suitable servers an ack should be requested from, and which ones are
   * not eligible for an ack request.
   * This method is an helper method for the put method. Have a look at the put
   * method for a better understanding.
   * @param update The just received assured update to process.
   * @param sourceHandler The ServerHandler for the server from which the
   *        update was received
   * @return A suitable PreparedAssuredInfo object that contains every needed
   * info to proceed with post to server writers.
   * @throws IOException When an IO exception happens during the update
   *         processing.
   */
  private PreparedAssuredInfo processSafeDataUpdateMsg(
    UpdateMsg update, ServerHandler sourceHandler) throws IOException
  {
    CSN csn = update.getCSN();
    boolean interestedInAcks = false;
    byte safeDataLevel = update.getSafeDataLevel();
    byte groupId = localReplicationServer.getGroupId();
    byte sourceGroupId = sourceHandler.getGroupId();
    if (safeDataLevel < (byte) 1)
    {
      // Should never happen
      logger.error(ERR_UNKNOWN_ASSURED_SAFE_DATA_LEVEL,
          localReplicationServer.getServerId(), safeDataLevel, baseDN, update);
    } else if (sourceGroupId == groupId
    // Assured feature does not cross different group IDS
        && isSameGenerationId(sourceHandler.getGenerationId()))
    // Ignore assured updates from wrong generationId servers
    {
        if (sourceHandler.isDataServer())
        {
          if (safeDataLevel == (byte) 1)
          {
            /**
             * Immediately return the ack for an assured message in safe data
             * mode with safe data level 1, coming from a DS. No need to wait
             * for more acks
             */
            sourceHandler.send(new AckMsg(csn));
          } else
          {
            /**
             * level > 1 : We need further acks
             * The message will be posted in assured mode to eligible
             * servers. The embedded safe data level is not changed, and his
             * value will be used by a remote RS to determine if he must send
             * an ack (level > 1) or not (level = 1)
             */
            interestedInAcks = true;
          }
        } else
        { // A RS sent us the safe data message, for sure no further ack to wait
          /**
           * Level 1 has already been reached so no further acks to wait.
           * Just deal with level > 1
           */
          if (safeDataLevel > (byte) 1)
          {
            sourceHandler.send(new AckMsg(csn));
          }
        }
    }

    List<Integer> expectedServers = new ArrayList<>();
    if (interestedInAcks && sourceHandler.isDataServer())
    {
      collectRSsEligibleForAssuredReplication(groupId, expectedServers);
    }

    // Return computed structures
    PreparedAssuredInfo preparedAssuredInfo = new PreparedAssuredInfo();
    int nExpectedServers = expectedServers.size();
    if (interestedInAcks) // interestedInAcks so level > 1
    {
      if (nExpectedServers > 0)
      {
        // Some other acks to wait for
        int sdl = update.getSafeDataLevel();
        int neededAdditionalServers = sdl - 1;
        // Change the number of expected acks if not enough available eligible
        // servers: the level is a best effort thing, we do not want to timeout
        // at every assured SD update for instance if a RS has had his gen id
        // reseted
        byte finalSdl = (nExpectedServers >= neededAdditionalServers) ?
          (byte)sdl : // Keep level as it was
          (byte)(nExpectedServers+1); // Change level to match what's available
        preparedAssuredInfo.expectedAcksInfo = new SafeDataExpectedAcksInfo(csn,
          sourceHandler, finalSdl, expectedServers);
        preparedAssuredInfo.expectedServers = expectedServers;
      } else
      {
        // level > 1 and source is a DS but no eligible servers found, send the
        // ack immediately
        sourceHandler.send(new AckMsg(csn));
      }
    }

    return preparedAssuredInfo;
  }

  private void collectRSsEligibleForAssuredReplication(byte groupId,
      List<Integer> expectedServers)
  {
    for (ReplicationServerHandler rsHandler : connectedRSs.values())
    {
      if (rsHandler.getGroupId() == groupId
      // No ack expected from a RS with different group id
            && isSameGenerationId(rsHandler.getGenerationId())
        // No ack expected from a RS with bad gen id
        )
      {
        expectedServers.add(rsHandler.getServerId());
      }
    }
  }

  private boolean isSameGenerationId(long generationId)
  {
    return this.generationId > 0 && this.generationId == generationId;
  }

  private boolean isDifferentGenerationId(long generationId)
  {
    return this.generationId > 0 && this.generationId != generationId;
  }

  /**
   * Indicates whether the ack window for the provided CSN is still open and
   * the provided server is one of the servers an ack is expected from.
   *
   * @param csn The CSN of the update message.
   * @param serverId The serverId of the candidate acknowledging server.
   * @return true if an ack from the provided server would be accounted for.
   */
  boolean isExpectedAck(CSN csn, int serverId)
  {
    final ExpectedAcksInfo expectedAcksInfo = waitingAcks.get(csn);
    return expectedAcksInfo != null && expectedAcksInfo.isExpectedServer(serverId);
  }

  /**
   * Process an ack received from a given server.
   *
   * @param ack The ack message received.
   * @param ackingServer The server handler of the server that sent the ack.
   */
  void processAck(AckMsg ack, ServerHandler ackingServer)
  {
    // Retrieve the expected acks info for the update matching the original
    // sent update.
    CSN csn = ack.getCSN();
    ExpectedAcksInfo expectedAcksInfo = waitingAcks.get(csn);

    if (expectedAcksInfo != null)
    {
      // Prevent concurrent access from processAck() or AssuredTimeoutTask.run()
      synchronized (expectedAcksInfo)
      {
        if (expectedAcksInfo.isCompleted())
        {
          // Timeout code is sending a timeout ack, do nothing and let him
          // remove object from the map
          return;
        }
        /**
         *
         * If this is the last ack we were waiting from, immediately create and
         * send the final ack to the original server
         */
        if (expectedAcksInfo.processReceivedAck(ackingServer, ack))
        {
          // Remove the object from the map as no more needed
          waitingAcks.remove(csn);
          AckMsg finalAck = expectedAcksInfo.createAck(false);
          ServerHandler origServer = expectedAcksInfo.getRequesterServer();
          try
          {
            origServer.send(finalAck);
          } catch (IOException e)
          {
            /**
             * An error happened trying the send back an ack to the server.
             * Log an error and close the connection to this server.
             */
            LocalizableMessageBuilder mb = new LocalizableMessageBuilder();
            mb.append(ERR_RS_ERROR_SENDING_ACK.get(
                localReplicationServer.getServerId(), origServer.getServerId(), csn, baseDN));
            mb.append(" ");
            mb.append(stackTraceToSingleLineString(e));
            logger.error(mb.toMessage());
            stopServer(origServer, false);
          }
          // Mark the ack info object as completed to prevent potential timeout
          // code parallel run
          expectedAcksInfo.completed();
        }
      }
    }
    /* Else the timeout occurred for the update matching this CSN
     * and the ack with timeout error has probably already been sent.
     */
  }

  /**
   * The code run when the timeout occurs while waiting for acks of the
   * eligible servers. This basically sends a timeout ack (with any additional
   * error info) to the original server that sent an assured update message.
   */
  private class AssuredTimeoutTask extends TimerTask
  {
    private CSN csn;

    /**
     * Constructor for the timer task.
     * @param csn The CSN of the assured update we are waiting acks for
     */
    public AssuredTimeoutTask(CSN csn)
    {
      this.csn = csn;
    }

    /**
     * Run when the assured timeout for an assured update message we are waiting acks for occurs.
     */
    @Override
    public void run()
    {
      ExpectedAcksInfo expectedAcksInfo = waitingAcks.get(csn);

      if (expectedAcksInfo != null)
      {
        synchronized (expectedAcksInfo)
        {
          if (expectedAcksInfo.isCompleted())
          {
            // processAck() code is sending the ack, do nothing and let him
            // remove object from the map
            return;
          }
          // Remove the object from the map as no more needed
          waitingAcks.remove(csn);
          // Create the timeout ack and send him to the server the assured
          // update message came from
          AckMsg finalAck = expectedAcksInfo.createAck(true);
          ServerHandler origServer = expectedAcksInfo.getRequesterServer();
          if (logger.isTraceEnabled())
          {
            debug("sending timeout for assured update with CSN " + csn
                + " to serverId=" + origServer.getServerId());
          }
          try
          {
            origServer.send(finalAck);
          } catch (IOException e)
          {
            /**
             * An error happened trying the send back an ack to the server.
             * Log an error and close the connection to this server.
             */
            LocalizableMessageBuilder mb = new LocalizableMessageBuilder();
            mb.append(ERR_RS_ERROR_SENDING_ACK.get(
                localReplicationServer.getServerId(), origServer.getServerId(), csn, baseDN));
            mb.append(" ");
            mb.append(stackTraceToSingleLineString(e));
            logger.error(mb.toMessage());
            stopServer(origServer, false);
          }
          // Increment assured counters
          boolean safeRead =
              expectedAcksInfo instanceof SafeReadExpectedAcksInfo;
          if (safeRead)
          {
            origServer.incrementAssuredSrReceivedUpdatesTimeout();
          }
          else if (origServer.isDataServer())
          {
            origServer.incrementAssuredSdReceivedUpdatesTimeout();
          }
          //   retrieve expected servers in timeout to increment their counter
          List<Integer> serversInTimeout = expectedAcksInfo.getTimeoutServers();
          for (Integer serverId : serversInTimeout)
          {
            ServerHandler expectedDSInTimeout = connectedDSs.get(serverId);
            ServerHandler expectedRSInTimeout = connectedRSs.get(serverId);
            if (expectedDSInTimeout != null)
            {
              if (safeRead)
              {
                expectedDSInTimeout.incrementAssuredSrSentUpdatesTimeout();
              } // else no SD update sent to a DS (meaningless)
            } else if (expectedRSInTimeout != null)
            {
              if (safeRead)
              {
                expectedRSInTimeout.incrementAssuredSrSentUpdatesTimeout();
              }
              else
              {
                expectedRSInTimeout.incrementAssuredSdSentUpdatesTimeout();
              }
            }
            // else server disappeared ? Let's forget about it.
          }
          // Mark the ack info object as completed to prevent potential
          // processAck() code parallel run
          expectedAcksInfo.completed();
        }
      }
    }
  }

  /**
   * Returns whether this domain already holds a session with the replication
   * server configured at the provided address.
   * <p>
   * A connected server answers to the address its session came from and to the address it
   * named in its start message, and the second of the two is what that server says of
   * itself: a peer which names an address this configuration gives to another replication
   * server hides that one from the connect thread, which then dials nothing for it and
   * reports it connected while it is down. A replication server names itself from its own
   * configuration, or, when none of the addresses it is configured with is local to it,
   * from the host name of its machine ({@code ReplicationServer.setServerURL()}), so what
   * it takes is a named address which resolves here to one this configuration gives to
   * another replication server: two of them configured at one address -- a configuration
   * copied whole, or two sites whose private ranges overlap -- or that fall back host name
   * mapped there by the resolver of this server, which a clone host name, split DNS or a
   * stale hosts file gives. The peer it hides is still the one which dials this server.
   *
   * @param address
   *          the configured address of a replication server
   * @return {@code true} if a connected replication server answers to that
   *         address, {@code false} otherwise
   */
  public boolean isConnectedToServerAt(HostPort address)
  {
    for (ReplicationServerHandler rsHandler : connectedRSs.values())
    {
      if (rsHandler.isServerAt(address))
      {
        return true;
      }
    }
    return false;
  }

  /**
   * Stop operations with a list of replication servers.
   *
   * @param serversToDisconnect
   *          the replication servers addresses for which we want to stop
   *          operations
   */
  public void stopReplicationServers(Collection<HostPort> serversToDisconnect)
  {
    for (ReplicationServerHandler rsHandler : connectedRSs.values())
    {
      for (HostPort serverToDisconnect : serversToDisconnect)
      {
        if (rsHandler.isServerAt(serverToDisconnect))
        {
          stopServer(rsHandler, false);
          break;
        }
      }
    }
  }

  /**
   * Stop operations with all servers this domain is connected with (RS and DS).
   *
   * @param shutdown A boolean indicating if the stop is due to a
   *                 shutdown condition.
   */
  public void stopAllServers(boolean shutdown)
  {
    for (ReplicationServerHandler rsHandler : connectedRSs.values())
    {
      stopServer(rsHandler, shutdown);
    }

    for (DataServerHandler dsHandler : connectedDSs.values())
    {
      stopServer(dsHandler, shutdown);
    }
  }

  /** Stops DS readers before the peer RS writers which forward their last changes. */
  void stopDirectoryServers()
  {
    for (DataServerHandler handler : connectedDSs.values())
    {
      stopServer(handler, true);
    }
  }

  /**
   * Drains changes received directly from DSs before the peer sessions are closed. A peer
   * does not relay third-party changes, so a newer CSN received after failover cannot repair
   * a hole left here. The deadline is shared by every peer and domain of one shutdown.
   */
  void awaitDirectUpdatesForwarded(long deadline) throws InterruptedException
  {
    // A handler leaves connectedDSs before its reader finishes. Closing admission and
    // crossing this barrier includes those readers too, without serializing live DS puts.
    acceptDirectUpdates = false;
    if (!directUpdateLock.writeLock().tryLock(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS))
    {
      logger.warn(LocalizableMessage.raw("RS shutdown timed out waiting for direct DS updates for " + baseDN));
      return;
    }
    final ServerState target;
    final long targetGenerationId;
    try
    {
      synchronized (generationIDLock)
      {
        target = directUpdates.duplicate();
        targetGenerationId = generationId;
      }
    }
    finally
    {
      directUpdateLock.writeLock().unlock();
    }
    for (ReplicationServerHandler handler : connectedRSs.values())
    {
      if (targetGenerationId != getGenerationId())
      {
        break; // A reset deliberately discarded the old generation's changelog.
      }
      if (handler.getGenerationId() == targetGenerationId
          && !handler.awaitPublished(target, deadline))
      {
        logger.warn(LocalizableMessage.raw("RS shutdown could not forward all direct DS updates for "
            + baseDN + " to RS " + handler.getServerId() + "; target state: " + target));
      }
    }
  }

  /**
   * Checks whether it is already connected to a DS with same id.
   *
   * @param dsHandler
   *          the DS we want to check
   * @return true if this DS is already connected to the current server
   */
  public boolean isAlreadyConnectedToDS(DataServerHandler dsHandler)
  {
    final DataServerHandler existing = connectedDSs.get(dsHandler.getServerId());
    if (existing == null)
    {
      return false;
    }

    // A closing handler still owns its ID until teardown unregisters it. The session
    // can start closing before stopServer marks the handler as shutting down.
    if (!existing.shuttingDown() && !existing.session.closeInitiated())
    {
      logger.error(ERR_DUPLICATE_SERVER_ID, localReplicationServer.getMonitorInstanceName(),
          existing, dsHandler, dsHandler.getServerId());
    }
    return true;
  }

  /**
   * Stop operations with a given server.
   *
   * @param sHandler the server for which we want to stop operations.
   * @param shutdown A boolean indicating if the stop is due to a
   *                 shutdown condition.
   */
  public void stopServer(ServerHandler sHandler, boolean shutdown)
  {
    // TODO JNR merge with stopServer(MessageHandler)
    if (logger.isTraceEnabled())
    {
      debug("stopServer() on the server handler " + sHandler);
    }
    /*
     * We must prevent deadlock on replication server domain lock, when for
     * instance this code is called from dying ServerReader but also dying
     * ServerWriter at the same time, or from a thread that wants to shut down
     * the handler. So use a thread safe flag to know if the job must be done
     * or not (is already being processed or not).
     */
    if (!sHandler.engageShutdown())
      // Only do this once (prevent other thread to enter here again)
    {
      try
      {
        final boolean isDataServer = !sHandler.isReplicationServer();
        if (!shutdown)
        {
          if (isDataServer)
          {
            // The one-shot shutdown claim owns the DS ID and its final reply.
            // Finish unregistering it even if the teardown thread was interrupted.
            lock.lock();
          }
          else
          {
            try
            {
              lock();
            }
            catch (InterruptedException ex)
            {
              Thread.currentThread().interrupt();
              return;
            }
          }
        }

        try
        {
          // Stop useless monitoring publisher if no more RS or DS in domain
          if ( (connectedDSs.size() + connectedRSs.size() )== 1)
          {
            if (logger.isTraceEnabled())
            {
              debug("remote server " + sHandler
                  + " is the last RS/DS to be stopped:"
                  + " stopping monitoring publisher");
            }
            stopMonitoringPublisher();
          }

          // The handler, not its server id, tells which of the two maps holds it: a directory server
          // can have the server id of a replication server (issue #1207)
          final Map<Integer, ? extends ServerHandler> connectedServers = isDataServer ? connectedDSs : connectedRSs;
          if (connectedServers.get(sHandler.getServerId()) == sHandler)
          {
            unregisterServerHandler(sHandler, shutdown, isDataServer);
          }
        }
        catch(Exception e)
        {
          logger.error(LocalizableMessage.raw(stackTraceToSingleLineString(e)));
        }
        finally
        {
          if (!shutdown)
          {
            release();
          }
        }
      }
      finally
      {
        /*
         * On every exit of this block, including the interrupted lock acquisition above and an
         * unregistration which threw: the flag engageShutdown() has just set is one-shot, so no
         * later stopServer() will run for this handler and nothing else would strike it off.
         * Every caller closed the session before getting here or is stopping the handler on
         * purpose, so this peer can no longer be told anything whatever this method managed to
         * do.
         */
        if (sHandler.isReplicationServer())
        {
          noLongerAwaitTheForwardOf(sHandler);
        }
      }
    }
  }

  /**
   * A peer replication server which is gone can no longer forward the ReplicaOfflineMsg it was
   * given, so the shutdown of a collocated directory server must stop waiting for it - see
   * DSRSShutdownSync.
   */
  void noLongerAwaitTheForwardOf(ServerHandler rsHandler)
  {
    localReplicationServer.getDSRSShutdownSync()
        .replicaOfflineMsgNotForwarded(baseDN, rsHandler.offlineForwarder());
  }

  private void unregisterServerHandler(ServerHandler sHandler, boolean shutdown,
      boolean isDirectoryServer)
  {
    unregisterServerHandler(sHandler);
    if (shutdown)
    {
      sHandler.shutdown();
    }
    else
    {
      // Stop accepting work and remove name-based monitors before a replacement
      // can register. Both Session.close() and thread joins run unlocked: closing
      // may drain writes to a slow peer, and the reader may need this lock for its
      // last TopologyMsg. Neither may block another peer's failover handshake.
      sHandler.shutdownWithoutWaiting();
      release();
      try
      {
        sHandler.awaitShutdown();
      }
      finally
      {
        // Include any new DS/replacement RS in the generation and topology decisions.
        // Cleanup still owns this hold on return, including after an interrupt.
        lock.lock();
      }
    }

    resetGenerationIdIfPossible();
    if (!shutdown)
    {
      synchronized (pendingStatusMessagesLock)
      {
        if (isDirectoryServer)
        {
          // Update the remote replication servers with our list
          // of connected LDAP servers
          enqueueRSTopologyChange();
        }
        // Warn our DSs that a RS or DS has quit (does not use this
        // handler as already removed from list)
        pendingStatusMessages.enqueueTopoInfoToAllDSsExcept(null);
      }
      statusAnalyzer.notifyPendingStatusMessage();
    }
  }

  /**
   * Unregister this handler from the list of handlers registered to this
   * domain.
   * @param sHandler the provided handler to unregister.
   */
  private void unregisterServerHandler(ServerHandler sHandler)
  {
    if (sHandler.isReplicationServer())
    {
      connectedRSs.remove(sHandler.getServerId());
    }
    else
    {
      connectedDSs.remove(sHandler.getServerId());
    }
  }

  /**
   * Removes a handler registered by a handshake that subsequently failed and
   * performs the same cleanup as {@link #stopServer(ServerHandler, boolean)}
   * would have done. Without this cleanup the handler stays registered
   * forever: the reader and writer threads that normally trigger
   * {@link #stopServer(ServerHandler, boolean)} when the session dies were
   * never started, so the dead server keeps being advertised to the whole
   * topology and its server id can never reconnect.
   * <p>
   * Unlike {@link #stopServer(ServerHandler, boolean)} this method never
   * acquires the domain lock: it is called from the handshake thread, which
   * already holds the lock whenever the handler is registered, and acquiring
   * it interruptibly would silently skip the cleanup when the handshake was
   * aborted by an interrupt — the very trigger being cleaned up after.
   * <p>
   * The removal only fires when the domain still holds this very handler
   * instance, so calling it for a handshake aborted before registration never
   * evicts a legitimately connected server with the same server id.
   *
   * @param sHandler the handler whose handshake failed after registration
   */
  void unregisterFailedHandshake(ServerHandler sHandler)
  {
    final boolean isDataServer = !sHandler.isReplicationServer();
    final Map<Integer, ? extends ServerHandler> connectedServers =
        isDataServer ? connectedDSs : connectedRSs;
    if (!connectedServers.remove(sHandler.getServerId(), sHandler))
    {
      return;
    }
    /*
     * This handler is stopping, and nothing else will ever say so for it: the reader and writer
     * threads whose death normally reaches stopServer() were never started, so no teardown of
     * its own will run. The flag has to be set before the give-up below, because that is the
     * order put() reads the two in - it records the recipients of a ReplicaOfflineMsg and only
     * then asks each of them whether it is shutting down. Skip it and a message being pushed
     * concurrently slips between the two: the give-up runs while nothing is recorded yet and
     * does nothing, the recipients are then recorded with this handler among them, and the loop
     * queues the message for a handler whose queue is about to be cleared - leaving the shutdown
     * to wait out its whole grace period for a forward nobody can report.
     */
    sHandler.engageShutdown();
    if (!isDataServer)
    {
      noLongerAwaitTheForwardOf(sHandler);
    }

    if (connectedDSs.isEmpty() && connectedRSs.isEmpty())
    {
      stopMonitoringPublisher();
    }
    sHandler.shutdown();

    resetGenerationIdIfPossible();
    synchronized (pendingStatusMessagesLock)
    {
      if (isDataServer)
      {
        // Update the remote replication servers with our list
        // of connected LDAP servers
        enqueueRSTopologyChange();
      }
      // Warn our DSs that a RS or DS has quit (does not use this
      // handler as already removed from list)
      pendingStatusMessages.enqueueTopoInfoToAllDSsExcept(null);
    }
    statusAnalyzer.notifyPendingStatusMessage();
  }

  /**
   * This method resets the generationId for this domain if there is no LDAP
   * server currently connected in the whole topology on this domain and if the
   * generationId has never been saved.
   * <ul>
   * <li>test emptiness of {@link #connectedDSs} list</li>
   * <li>traverse {@link #connectedRSs} list and test for each if DS are
   * connected</li>
   * </ul>
   * So it strongly relies on the {@link #connectedDSs} list
   */
  private void resetGenerationIdIfPossible()
  {
    if (logger.isTraceEnabled())
    {
      debug("mayResetGenerationId generationIdSavedStatus="
          + generationIdSavedStatus);
    }

    // If there is no more any LDAP server connected to this domain in the
    // topology and the generationId has never been saved, then we can reset
    // it and the next LDAP server to connect will become the new reference.
    boolean ldapServersConnectedInTheTopology = false;
    if (connectedDSs.isEmpty())
    {
      for (ReplicationServerHandler rsHandler : connectedRSs.values())
      {
        if (generationId != rsHandler.getGenerationId())
        {
          if (logger.isTraceEnabled())
          {
            debug("mayResetGenerationId skip RS " + rsHandler
                + " that has different genId");
          }
        }
        else if (rsHandler.hasRemoteLDAPServers())
        {
          ldapServersConnectedInTheTopology = true;

          if (logger.isTraceEnabled())
          {
            debug("mayResetGenerationId RS " + rsHandler
                + " has ldap servers connected to it"
                + " - will not reset generationId");
          }
          break;
        }
      }
    }
    else
    {
      ldapServersConnectedInTheTopology = true;

      if (logger.isTraceEnabled())
      {
        debug("has ldap servers connected to it - will not reset generationId");
      }
    }

    if (!ldapServersConnectedInTheTopology
        && !generationIdSavedStatus
        && generationId != -1)
    {
      changeGenerationId(-1);
    }
  }

  /**
   * Checks whether a remote RS is already connected to this hosting RS.
   *
   * @param rsHandler
   *          The handler for the remote RS.
   * @return flag specifying whether the remote RS is already connected.
   * @throws DirectoryException
   *           when a problem occurs.
   */
  public boolean isAlreadyConnectedToRS(ReplicationServerHandler rsHandler)
      throws DirectoryException
  {
    ReplicationServerHandler oldRsHandler =
        connectedRSs.get(rsHandler.getServerId());
    if (oldRsHandler == null)
    {
      return false;
    }

    if (oldRsHandler.isSameServerAs(rsHandler))
    {
      // this is the same server, this means that our ServerStart messages
      // have been sent at about the same time and 2 connections
      // have been established -- or that this server reached the same peer at
      // an address other than the one that peer connected from, which is what
      // a multi homed or NATed peer gives.
      // Silently drop this connection.
      return true;
    }

    // looks like two replication servers have the same serverId
    // log an error message and drop this connection.
    LocalizableMessage message = ERR_DUPLICATE_REPLICATION_SERVER_ID.get(
        localReplicationServer.getMonitorInstanceName(),
        oldRsHandler.getServerAddressURL(), rsHandler.getServerAddressURL(),
        rsHandler.getServerId());
    throw new DirectoryException(ResultCode.OTHER, message);
  }

  /**
   * Creates and returns a cursor across this replication domain.
   * <p>
   * Client code must call {@link DBCursor#next()} to advance the cursor to the
   * next available record.
   * <p>
   * When the cursor is not used anymore, client code MUST call the
   * {@link DBCursor#close()} method to free the resources and locks used by the
   * cursor.
   *
   * @param startAfterServerState
   *          Starting point for the replicaDB cursors. If null, start from the
   *          oldest CSN
   * @return a non null {@link DBCursor} going from oldest to newest CSN
   * @throws ChangelogException
   *           If a database problem happened
   * @see ReplicationDomainDB#getCursorFrom(DN, ServerState, CursorOptions)
   */
  public DBCursor<UpdateMsg> getCursorFrom(ServerState startAfterServerState)
      throws ChangelogException
  {
    CursorOptions options = new CursorOptions(GREATER_THAN_OR_EQUAL_TO_KEY, AFTER_MATCHING_KEY);
    return domainDB.getCursorFrom(baseDN, startAfterServerState, options);
  }

  @FunctionalInterface
  interface ChangelogRead<T>
  {
    T read(DBCursor<UpdateMsg> cursor) throws ChangelogException;
  }

  /** Reads and closes the cursor on its owning thread before releasing the shutdown barrier. */
  <T> T readChangelog(ServerState startState, T resultWhenStopped, ChangelogRead<T> read) throws ChangelogException
  {
    changelogReadLock.readLock().lock();
    try
    {
      if (!acceptChangelogReads)
      {
        return resultWhenStopped;
      }
      try (DBCursor<UpdateMsg> cursor = getCursorFrom(startState))
      {
        return read.read(cursor);
      }
    }
    finally
    {
      changelogReadLock.readLock().unlock();
    }
  }

  /** Returns the current changelog revision if it belongs to the expected generation. */
  long getChangelogRevision(long expectedGenerationId)
  {
    synchronized (generationIDLock)
    {
      return expectedGenerationId >= 0 && generationId == expectedGenerationId ? changelogRevision : -1;
    }
  }

  /** Applies a verified result while a reset cannot replace the changelog it covers. */
  boolean withCurrentChangelog(long expectedGenerationId, long revision, BooleanSupplier action)
  {
    synchronized (generationIDLock)
    {
      return revision >= 0 && generationId == expectedGenerationId && changelogRevision == revision
          && action.getAsBoolean();
    }
  }

  /**
   * Digests the persisted changes of an origin from after the lower bound through the exact
   * upper bound. Offline notices are not persisted updates and do not advance the replay cursor.
   */
  byte[] digestChangelogInterval(CSN after, CSN through, long deadline, BooleanSupplier checkActive)
      throws ChangelogException
  {
    if (!changelogReadLock.readLock().tryLock())
    {
      return null;
    }

    byte[] result = null;
    try
    {
      if (!acceptChangelogReads || System.nanoTime() - deadline >= 0 || !checkActive.getAsBoolean())
      {
        return null;
      }
      final MessageDigest digest = MessageDigest.getInstance("SHA-256");
      final CursorOptions options = new CursorOptions(GREATER_THAN_OR_EQUAL_TO_KEY, ON_MATCHING_KEY);
      try (DBCursor<UpdateMsg> cursor = domainDB.getCursorFrom(baseDN, through.getServerId(), after, options))
      {
        while (System.nanoTime() - deadline < 0 && checkActive.getAsBoolean() && cursor.next())
        {
          final UpdateMsg update = cursor.getRecord();
          final CSN csn = update.getCSN();
          if (csn.isNewerThan(through))
          {
            break;
          }
          if (update.contributesToDomainState() && (after == null || csn.isNewerThan(after)))
          {
            digest.update(csn.toByteString().toByteArray());
            if (csn.equals(through))
            {
              result = digest.digest();
              break;
            }
          }
        }
      }
    }
    catch (NoSuchAlgorithmException e)
    {
      throw new IllegalStateException(e);
    }
    finally
    {
      changelogReadLock.readLock().unlock();
    }
    return result;
  }

  /**
   * Get the baseDN.
   *
   * @return Returns the baseDN.
   */
  public DN getBaseDN()
  {
    return baseDN;
  }

  /**
   * Retrieves the destination handlers for a routable message.
   *
   * @param msg The message to route.
   * @param senderHandler The handler of the server that published this message.
   * @return The list of destination handlers.
   */
  private List<ServerHandler> getDestinationServers(RoutableMsg msg,
    ServerHandler senderHandler)
  {
    List<ServerHandler> servers = new ArrayList<>();

    if (msg.getDestination() == RoutableMsg.THE_CLOSEST_SERVER)
    {
      // TODO Import from the "closest server" to be implemented
    } else if (msg.getDestination() == RoutableMsg.ALL_SERVERS)
    {
      if (!senderHandler.isReplicationServer())
      {
        // Send to all replication servers with a least one remote
        // server connected
        for (ReplicationServerHandler rsh : connectedRSs.values())
        {
          if (rsh.hasRemoteLDAPServers())
          {
            servers.add(rsh);
          }
        }
      }

      // Sends to all connected LDAP servers
      for (DataServerHandler destinationHandler : connectedDSs.values())
      {
        // Don't loop on the sender
        if (destinationHandler == senderHandler)
        {
          continue;
        }
        servers.add(destinationHandler);
      }
    } else
    {
      // Destination is one server
      DataServerHandler destinationHandler =
        connectedDSs.get(msg.getDestination());
      if (destinationHandler != null)
      {
        servers.add(destinationHandler);
      } else
      {
        // the targeted server is NOT connected
        // Let's search for the replication server that MAY
        // have the targeted server connected.
        if (senderHandler.isDataServer())
        {
          for (ReplicationServerHandler rsHandler : connectedRSs.values())
          {
            // Send to all replication servers with a least one remote
            // server connected
            if (rsHandler.isRemoteLDAPServer(msg.getDestination()))
            {
              servers.add(rsHandler);
            }
          }
        }
      }
    }
    return servers;
  }

  /**
   * Processes a message coming from one server in the topology and potentially
   * forwards it to one or all other servers.
   * <p>
   * A directory server that has the server id of this replication server gets the messages sent to
   * that id: a replication server holds no data to export or import, so the total update messages
   * routed by id are for the directory server. Only the warning of a peer replication server about
   * the generation id, and a message no directory server with the id can get, are for this
   * replication server.
   *
   * @param msg
   *          The message received and to be processed.
   * @param sender
   *          The server handler of the server that sent the message.
   */
  void process(RoutableMsg msg, ServerHandler sender)
  {
    if (isGenerationIdWarningOfAPeer(msg, sender))
    {
      logger.error(ERR_ERROR_MSG_RECEIVED, ((ErrorMsg) msg).getDetails());
      return;
    }

    List<ServerHandler> servers = getDestinationServers(msg, sender);
    if (!servers.isEmpty())
    {
      forwardMsgToAllServers(msg, servers, sender);
    }
    else if (msg.getDestination() == localReplicationServer.getServerId())
    {
      // Handle routable messages targeted at this RS.
      if (msg instanceof ErrorMsg)
      {
        ErrorMsg errorMsg = (ErrorMsg) msg;
        logger.error(ERR_ERROR_MSG_RECEIVED, errorMsg.getDetails());
      }
      else
      {
        replyWithUnroutableMsgType(sender, msg);
      }
    }
    else
    {
      replyWithUnreachablePeerMsg(sender, msg);
    }
  }

  /**
   * Returns whether the message is the warning a peer replication server sends this one when their
   * generation ids differ (see {@link #receiveTopoInfoFromRS}). A directory server with the server id
   * of this replication server must not get it: it would take it for the end of the total update it
   * is in. The warning is told from the other messages a peer replication server sends to that id by
   * the id of its message (see {@link #isGenerationIdWarningMsgID(String)}).
   */
  private boolean isGenerationIdWarningOfAPeer(RoutableMsg msg, ServerHandler sender)
  {
    return sender.isReplicationServer()
        && msg.getDestination() == localReplicationServer.getServerId()
        && msg instanceof ErrorMsg
        && isGenerationIdWarningMsgID(((ErrorMsg) msg).getMsgID());
  }

  /**
   * Returns whether the id of the message an ErrorMsg carries is the one of the warning about the
   * generation id: {@code <resource name>-<ordinal>} as replication servers send it since OpenDJ 3.0,
   * or the numeric id of the message descriptor as an OpenDJ 2.6 replication server sends it.
   */
  static boolean isGenerationIdWarningMsgID(String msgID)
  {
    return GENERATION_ID_WARNING_MSG_ID.equals(msgID) || GENERATION_ID_WARNING_MSG_ID_2X.equals(msgID);
  }

  /**
   * Responds to a monitor request message.
   *
   * @param msg
   *          The monitor request message.
   * @param sender
   *          The DS/RS which sent the monitor request.
   */
  void processMonitorRequestMsg(MonitorRequestMsg msg, ServerHandler sender)
  {
    enqueueMonitorMsg(msg, sender);
  }

  /**
   * Responds to a monitor message.
   *
   * @param msg
   *          The monitor message
   * @param sender
   *          The DS/RS which sent the monitor.
   */
  void processMonitorMsg(MonitorMsg msg, ServerHandler sender)
  {
    domainMonitor.receiveMonitorDataResponse(msg, sender.getServerId());
  }

  private void replyWithUnroutableMsgType(ServerHandler msgEmitter,
      RoutableMsg msg)
  {
    String msgClassname = msg.getClass().getCanonicalName();
    logger.info(NOTE_ERR_ROUTING_TO_SERVER, msgClassname);

    LocalizableMessageBuilder mb = new LocalizableMessageBuilder();
    mb.append(NOTE_ERR_ROUTING_TO_SERVER.get(msgClassname));
    mb.append("serverID:").append(msg.getDestination());
    ErrorMsg errMsg = new ErrorMsg(msg.getSenderID(), mb.toMessage());
    try
    {
      msgEmitter.send(errMsg);
    }
    catch (IOException ignored)
    {
      // an error happened on the sender session trying to recover
      // from an error on the receiver session.
      // Not much more we can do at this point.
    }
  }

  private void replyWithUnreachablePeerMsg(ServerHandler msgEmitter,
      RoutableMsg msg)
  {
    LocalizableMessageBuilder mb = new LocalizableMessageBuilder();
    mb.append(ERR_NO_REACHABLE_PEER_IN_THE_DOMAIN.get(baseDN, msg.getDestination()));
    mb.append(" In Replication Server=").append(
      this.localReplicationServer.getMonitorInstanceName());
    mb.append(" unroutable message =").append(msg.getClass().getSimpleName());
    mb.append(" Details:routing table is empty");
    final LocalizableMessage message = mb.toMessage();
    logger.error(message);

    if (isScopedInitializationReply(msg))
    {
      // An unscoped routing error could reach the importer during another initialization.
      return;
    }
    ErrorMsg errMsg = new ErrorMsg(this.localReplicationServer.getServerId(),
        msg.getSenderID(), message);
    try
    {
      msgEmitter.send(errMsg);
    }
    catch (IOException ignored)
    {
      // TODO Handle error properly (sender timeout in addition)
      /*
       * An error happened trying to send an error msg to this server.
       * Log an error and close the connection to this server.
       */
      logger.error(ERR_CHANGELOG_ERROR_SENDING_ERROR, this, ignored);
      stopServer(msgEmitter, false);
    }
  }

  private void forwardMsgToAllServers(RoutableMsg msg,
      List<ServerHandler> servers, ServerHandler sender)
  {
    for (ServerHandler targetHandler : servers)
    {
      try
      {
        targetHandler.send(msg);
      } catch (IOException ioe)
      {
        /*
         * An error happened trying to send a routable message to its
         * destination server.
         * Send back an error to the originator of the message.
         */
        LocalizableMessageBuilder mb = new LocalizableMessageBuilder();
        mb.append(ERR_NO_REACHABLE_PEER_IN_THE_DOMAIN.get(baseDN, msg.getDestination()));
        mb.append(" unroutable message =").append(msg.getClass().getSimpleName());
        mb.append(" Details: ").append(ioe.getLocalizedMessage());
        final LocalizableMessage message = mb.toMessage();
        logger.error(message);

        if (isScopedInitializationReply(msg))
        {
          continue;
        }
        ErrorMsg errMsg = new ErrorMsg(msg.getSenderID(), message);
        try
        {
          sender.send(errMsg);
        } catch (IOException ioe1)
        {
          // an error happened on the sender session trying to recover
          // from an error on the receiver session.
          // We don't have much solution left beside closing the sessions.
          stopServer(sender, false);
          stopServer(targetHandler, false);
        }
      // TODO Handle error properly (sender timeout in addition)
      }
    }
  }

  private boolean isScopedInitializationReply(RoutableMsg msg)
  {
    return (msg instanceof ErrorMsg && ((ErrorMsg) msg).getInitializationAttemptId() != null)
        || (msg instanceof InitializeRcvAckMsg && ((InitializeRcvAckMsg) msg).getInitializationAttemptId() != null);
  }

  /**
   * Creates a new monitor message including monitoring information for the
   * whole topology.
   *
   * @param sender
   *          The sender of this message.
   * @param destination
   *          The destination of this message.
   * @return The newly created and filled MonitorMsg. Null if a problem occurred
   *         during message creation.
   * @throws InterruptedException
   *           if this thread is interrupted while waiting for a response
   */
  public MonitorMsg createGlobalTopologyMonitorMsg(int sender, int destination)
      throws InterruptedException
  {
    return createGlobalTopologyMonitorMsg(sender, destination,
        domainMonitor.recomputeMonitorData());
  }

  private MonitorMsg createGlobalTopologyMonitorMsg(int sender,
      int destination, ReplicationDomainMonitorData monitorData)
  {
    final MonitorMsg returnMsg = new MonitorMsg(sender, destination);
    returnMsg.setReplServerDbState(getLatestServerState());

    // Add the server state for each DS and RS currently in the topology.
    for (int replicaId : toIterable(monitorData.ldapIterator()))
    {
      returnMsg.setServerState(replicaId,
          monitorData.getLDAPServerState(replicaId),
          monitorData.getApproxFirstMissingDate(replicaId), true);
    }

    for (int replicaId : toIterable(monitorData.rsIterator()))
    {
      returnMsg.setServerState(replicaId,
          monitorData.getRSStates(replicaId),
          monitorData.getRSApproxFirstMissingDate(replicaId), false);
    }

    return returnMsg;
  }

  /**
   * Creates a new monitor message including monitoring information for the
   * topology directly connected to this RS. This includes information for: -
   * local RS - all direct DSs - all direct RSs
   *
   * @param sender
   *          The sender of this message.
   * @param destination
   *          The destination of this message.
   * @return The newly created and filled MonitorMsg. Null if the current thread
   *         was interrupted while attempting to get the domain lock.
   */
  private MonitorMsg createLocalTopologyMonitorMsg(int sender, int destination)
  {
    final MonitorMsg monitorMsg = new MonitorMsg(sender, destination);
    monitorMsg.setReplServerDbState(getLatestServerState());

    // Add the server state for each connected DS and RS.
    for (DataServerHandler dsHandler : this.connectedDSs.values())
    {
      monitorMsg.setServerState(dsHandler.getServerId(),
          dsHandler.getServerState(), dsHandler.getApproxFirstMissingDate(),
          true);
    }

    for (ReplicationServerHandler rsHandler : this.connectedRSs.values())
    {
      monitorMsg.setServerState(rsHandler.getServerId(),
          rsHandler.getServerState(), rsHandler.getApproxFirstMissingDate(),
          false);
    }
    return monitorMsg;
  }

  /**
   * Shutdown this ReplicationServerDomain.
   * <p>
   * A ReplicaOfflineMsg which a collocated DS sent and which is still to be forwarded must be
   * waited for before this runs: stopping the server handlers deactivates their consumer, clears
   * their message queue and closes their session, after which the message can no longer be sent
   * - see OPENDJ-1453. ReplicationServer.shutdown() waits for the messages of all of its domains
   * before it stops any of them.
   */
  public void shutdown()
  {
    DirectoryServer.deregisterMonitorProvider(this);

    // Terminate the assured timer
    assuredTimeoutTimer.cancel();

    stopAllServers(true);
    statusAnalyzer.shutdown();

    // Connection teardown can unregister a handler before its reader or writer exits.
    // The changelog must stay open until even those untracked reads have closed their cursors.
    changelogReadLock.writeLock().lock();
    try
    {
      acceptChangelogReads = false;
    }
    finally
    {
      changelogReadLock.writeLock().unlock();
    }
  }

  /**
   * Returns the latest most current ServerState describing the newest CSNs for
   * each server in this domain.
   *
   * @return The ServerState describing the newest CSNs for each server in in
   *         this domain.
   */
  public ServerState getLatestServerState()
  {
    return domainDB.getDomainNewestCSNs(baseDN);
  }

  /**
   * Returns peer history which an outgoing RS queue may not contain.
   *
   * @param serverId the replica which produced the history
   * @return its newest peer update, or {@code null} when none is known
   */
  CSN getLatestPeerUpdate(int serverId)
  {
    return peerUpdates.getCSN(serverId);
  }

  @Override
  public String toString()
  {
    return getClass().getSimpleName() + " " + baseDN;
  }

  /**
   * Creates a TopologyMsg filled with information to be sent to a remote RS.
   * We send remote RS the info of every DS that are directly connected to us
   * plus our own info as RS.
   * @return A suitable TopologyMsg PDU to be sent to a peer RS
   */
  public TopologyMsg createTopologyMsgForRS()
  {
    return createTopologyMsgForRS(generationId);
  }

  /** Builds a handshake snapshot with the generation to advertise on the wire. */
  TopologyMsg createTopologyMsgForRS(long advertisedGenerationId)
  {
    List<DSInfo> dsInfos = new ArrayList<>();
    for (DataServerHandler dsHandler : connectedDSs.values())
    {
      dsInfos.add(dsHandler.toDSInfo());
    }

    // Create info for the local RS
    List<RSInfo> rsInfos = newArrayList(toRSInfo(localReplicationServer, advertisedGenerationId));

    return new TopologyMsg(dsInfos, rsInfos, true);
  }

  /**
   * Creates a TopologyMsg filled with information to be sent to a DS.
   * We send remote DS the info of every known DS and RS in the topology (our
   * directly connected DSs plus the DSs connected to other RSs) except himself.
   * Also put info related to local RS.
   *
   * @param destDsId The id of the DS the TopologyMsg PDU is to be sent to and
   * that we must not include in the DS list.
   * @return A suitable TopologyMsg PDU to be sent to a peer DS
   */
  public TopologyMsg createTopologyMsgForDS(int destDsId)
  {
    // Go through every DSs (except recipient of msg)
    List<DSInfo> dsInfos = new ArrayList<>();
    for (DataServerHandler dsHandler : connectedDSs.values())
    {
      if (dsHandler.getServerId() == destDsId)
      {
        continue;
      }
      dsInfos.add(dsHandler.toDSInfo());
    }


    List<RSInfo> rsInfos = new ArrayList<>();
    // Add our own info (local RS)
    rsInfos.add(toRSInfo(localReplicationServer, generationId));

    // Go through every peer RSs (and get their connected DSs), also add info
    // for RSs
    for (ReplicationServerHandler rsHandler : connectedRSs.values())
    {
      rsInfos.add(rsHandler.toRSInfo());

      rsHandler.addDSInfos(dsInfos);
    }

    return new TopologyMsg(dsInfos, rsInfos);
  }

  private RSInfo toRSInfo(ReplicationServer rs, long generationId)
  {
    return new RSInfo(rs.getServerId(), rs.getServerURL(), generationId,
        rs.getGroupId(), rs.getWeight());
  }

  /**
   * Get the generationId associated to this domain.
   *
   * @return The generationId
   */
  public long getGenerationId()
  {
    return generationId;
  }

  /**
   * Initialize the value of the generationID for this ReplicationServerDomain.
   * This method is intended to be used for initialization at startup and
   * simply stores the new value without any additional processing.
   * For example it does not clear the change-log DBs
   *
   * @param generationId The new value of generationId.
   */
  public void initGenerationID(long generationId)
  {
    synchronized (generationIDLock)
    {
      this.generationId = generationId;
      this.generationIdSavedStatus = true;
    }
  }

  /**
   * Sets the provided value as the new in memory generationId.
   * Also clear the changelog databases.
   *
   * @param generationId The new value of generationId.
   * @return The old generation id
   */
  public long changeGenerationId(long generationId)
  {
    synchronized (generationIDLock)
    {
      long oldGenerationId = this.generationId;

      if (this.generationId != generationId)
      {
        clearDbs();
        directUpdates.clear();
        peerUpdates.clear();

        this.generationId = generationId;
        this.generationIdSavedStatus = false;

        // generationId gossip is purely event-driven: it only travels in the
        // topology messages sent on connect/disconnect/status events.
        // Re-advertise on every real transition — including a reset or
        // rollback to -1 — so peers that recorded the previous value converge
        // instead of diverging until the next unrelated topology event.
        sendTopoInfoToAll();
      }
      return oldGenerationId;
    }
  }

  /**
   * Sets the provided value as the new in memory generationId, but only if the
   * current generation id still equals {@code expectedGenerationId}: a
   * decision made on a stale snapshot must never overwrite a value another
   * thread legitimately set in the meantime.
   *
   * @param expectedGenerationId The generation id the caller based its
   *        decision on.
   * @param newGenerationId The new value of generationId.
   * @return whether the generation id was changed
   */
  public boolean changeGenerationIdIfUnchanged(long expectedGenerationId,
      long newGenerationId)
  {
    synchronized (generationIDLock)
    {
      if (this.generationId != expectedGenerationId)
      {
        return false;
      }
      changeGenerationId(newGenerationId);
      return true;
    }
  }

  /**
   * Rolls the generation id back to {@code oldGenerationId}, but only if it
   * still has the {@code expectedGenerationId} value the caller previously set.
   * An aborting handshake must undo its own change without overwriting a value
   * that another thread legitimately set in the meantime (e.g. adopted from a
   * peer topology message). The rollback is also skipped once the generation
   * id has been saved to the changelog or while data servers are connected —
   * the same invariant {@link #resetGenerationIdIfPossible()} enforces —
   * because rolling back would clear a changelog that now holds real changes.
   *
   * @param expectedGenerationId The generation id the caller set and expects
   *        to still be in place.
   * @param oldGenerationId The value to restore.
   */
  public void rollbackGenerationIdIfUnchanged(long expectedGenerationId,
      long oldGenerationId)
  {
    synchronized (generationIDLock)
    {
      if (!generationIdSavedStatus && connectedDSs.isEmpty())
      {
        changeGenerationIdIfUnchanged(expectedGenerationId, oldGenerationId);
      }
    }
  }

  /**
   * Resets the generationID.
   *
   * @param senderHandler The handler associated to the server
   *        that requested to reset the generationId.
   * @param genIdMsg The reset generation ID msg received.
   */
  public void resetGenerationId(ServerHandler senderHandler,
    ResetGenerationIdMsg genIdMsg)
  {
    if (logger.isTraceEnabled())
    {
      debug("Receiving ResetGenerationIdMsg from "
          + senderHandler.getServerId() + ":\n" + genIdMsg);
    }

    try
    {
      // Acquire lock on domain (see more details in comment of start() method
      // of ServerHandler)
      lock();
    }
    catch (InterruptedException ex)
    {
      // We can't deal with this here, so re-interrupt thread so that it is
      // caught during subsequent IO.
      Thread.currentThread().interrupt();
      return;
    }

    try
    {
      final long newGenId = genIdMsg.getGenerationId();
      if (newGenId != this.generationId)
      {
        changeGenerationId(newGenId);
      }
      else
      {
        // Order to take a gen id we already have, just ignore
        if (logger.isTraceEnabled())
        {
          debug("Reset generation id requested but generationId was already "
              + this.generationId + ":\n" + genIdMsg);
        }
      }

      // If we are the first replication server warned,
      // then forwards the reset message to the remote replication servers
      for (ServerHandler rsHandler : connectedRSs.values())
      {
        try
        {
          // After we'll have sent the message , the remote RS will adopt
          // the new genId
          rsHandler.setGenerationId(newGenId);
          if (senderHandler.isDataServer())
          {
            rsHandler.send(genIdMsg);
          }
        } catch (IOException e)
        {
          logger.error(ERR_EXCEPTION_FORWARDING_RESET_GEN_ID, baseDN, e.getMessage());
        }
      }

      // Change status of the connected DSs according to the requested new
      // reference generation id
      for (DataServerHandler dsHandler : connectedDSs.values())
      {
        try
        {
          dsHandler.changeStatusForResetGenId(newGenId);
        } catch (IOException e)
        {
          logger.error(ERR_EXCEPTION_CHANGING_STATUS_AFTER_RESET_GEN_ID, baseDN,
              dsHandler.getServerId(), e.getMessage());
        }
      }

      // Update every peers (RS/DS) with potential topology changes (status
      // change). Rather than doing that each time a DS has a status change
      // (consecutive to reset gen id message), we prefer advertising once for
      // all after changes (less packet sent), here at the end of the reset msg
      // treatment.
      sendTopoInfoToAll();

      logger.info(NOTE_RESET_GENERATION_ID, baseDN, newGenId);
    }
    catch(Exception e)
    {
      logger.error(LocalizableMessage.raw(stackTraceToSingleLineString(e)));
    }
    finally
    {
      release();
    }
  }

  /**
   * Process message of a remote server changing his status.
   * @param senderHandler The handler associated to the server
   *        that changed his status.
   * @param csMsg The message containing the new status
   */
  public void processNewStatus(DataServerHandler senderHandler,
    ChangeStatusMsg csMsg)
  {
    if (logger.isTraceEnabled())
    {
      debug("receiving ChangeStatusMsg from " + senderHandler.getServerId()
          + ":\n" + csMsg);
    }

    try
    {
      // Acquire lock on domain (see more details in comment of start() method
      // of ServerHandler)
      lock();
    }
    catch (InterruptedException ex)
    {
      // We can't deal with this here, so re-interrupt thread so that it is
      // caught during subsequent IO.
      Thread.currentThread().interrupt();
      return;
    }

    try
    {
      ServerStatus newStatus = senderHandler.processNewStatus(csMsg);
      if (newStatus == ServerStatus.INVALID_STATUS)
      {
        // Already logged an error in processNewStatus()
        // just return not to forward a bad status to topology
        return;
      }

      enqueueTopoInfoToAllExcept(senderHandler);

      logger.info(NOTE_DIRECTORY_SERVER_CHANGED_STATUS,
          senderHandler.getServerId(), baseDN, newStatus);
    }
    catch(Exception e)
    {
      logger.error(LocalizableMessage.raw(stackTraceToSingleLineString(e)));
    }
    finally
    {
      release();
    }
  }

  /**
   * Change the status of a directory server according to the event generated
   * from the status analyzer.
   * @param dsHandler The handler of the directory server to update
   * @param event The event to be used for new status computation
   * @return True if we have been interrupted (must stop), false otherwise
   */
  private boolean changeStatus(DataServerHandler dsHandler,
      StatusMachineEvent event)
  {
    try
    {
      // Acquire lock on domain (see ServerHandler#start() for more details)
      lock();
    }
    catch (InterruptedException ex)
    {
      // We have been interrupted for dying, from stopStatusAnalyzer
      // to prevent deadlock in this situation:
      // RS is being shutdown, and stopServer will call stopStatusAnalyzer.
      // Domain lock is taken by shutdown thread while status analyzer thread
      // is willing to change the status of a server at the same time so is
      // waiting for the domain lock at the same time. As shutdown thread is
      // waiting for analyzer thread death, a deadlock occurs. So we force
      // interruption of the status analyzer thread death after 2 seconds if
      // it has not finished (see StatusAnalyzer.waitForShutdown). This allows
      // to have the analyzer thread taking the domain lock only when the
      // status of a DS has to be changed. See more comments in run method of
      // StatusAnalyzer.
      if (logger.isTraceEnabled())
      {
        logger.trace("Status analyzer for domain " + baseDN
            + " has been interrupted when"
            + " trying to acquire domain lock for changing the status of DS "
            + dsHandler.getServerId());
      }
      return true;
    }

    try
    {
      ServerStatus newStatus = ServerStatus.INVALID_STATUS;
      ServerStatus oldStatus = dsHandler.getStatus();
      try
      {
        newStatus = dsHandler.changeStatus(event);
      }
      catch (IOException e)
      {
        logger.traceException(e);
        // The reader can close the session before removing its handler from this domain.
        if (!dsHandler.shuttingDown() && !dsHandler.session.closeInitiated())
        {
          logger.error(ERR_EXCEPTION_CHANGING_STATUS_FROM_STATUS_ANALYZER,
              baseDN, dsHandler.getServerId(), e.getMessage());
        }
      }

      if (newStatus == ServerStatus.INVALID_STATUS || newStatus == oldStatus)
      {
        // Change was impossible or already occurred (see StatusAnalyzer
        // comments)
        return false;
      }

      enqueueTopoInfoToAllExcept(dsHandler);
    }
    catch (Exception e)
    {
      logger.error(LocalizableMessage.raw(stackTraceToSingleLineString(e)));
    }
    finally
    {
      release();
    }

    return false;
  }

  /** Update every peers (RS/DS) with topology changes. */
  public void sendTopoInfoToAll()
  {
    enqueueTopoInfoToAllExcept(null);
  }

  /**
   * Update every peers (RS/DS) with topology changes but one DS.
   *
   * @param dsHandler
   *          if not null, the topology message will not be sent to this DS
   */
  private void enqueueTopoInfoToAllExcept(DataServerHandler dsHandler)
  {
    synchronized (pendingStatusMessagesLock)
    {
      pendingStatusMessages.enqueueTopoInfoToAllDSsExcept(dsHandler);
      enqueueRSTopologyChange();
    }
    statusAnalyzer.notifyPendingStatusMessage();
  }

  /** Called with pendingStatusMessagesLock held when the advertised topology changes. */
  private void enqueueRSTopologyChange()
  {
    rsTopologyVersion++;
    pendingStatusMessages.enqueueTopoInfoToAllRSs();
  }

  /** Returns the current version of the topology advertised to peer replication servers. */
  long getRSTopologyVersion()
  {
    synchronized (pendingStatusMessagesLock)
    {
      return rsTopologyVersion;
    }
  }

  /** The status analyzer may have broadcast a change before this peer was registered. */
  void enqueueRSTopologyAfterHandshake()
  {
    synchronized (pendingStatusMessagesLock)
    {
      pendingStatusMessages.enqueueTopoInfoToAllRSs();
    }
    statusAnalyzer.notifyPendingStatusMessage();
  }

  /** Clears the Db associated with that domain. */
  private void clearDbs()
  {
    changelogRevision++;
    try
    {
      domainDB.removeDomain(baseDN);
    }
    catch (ChangelogException e)
    {
      logger.error(ERR_ERROR_CLEARING_DB, baseDN, e.getMessage(), e);
    }
  }

  /**
   * Returns whether the provided server is in degraded
   * state due to the fact that the peer server has an invalid
   * generationId for this domain.
   *
   * @param serverId The serverId for which we want to know the
   *                 the state.
   * @return Whether it is degraded or not.
   */
  public boolean isDegradedDueToGenerationId(int serverId)
  {
    if (logger.isTraceEnabled())
    {
      debug("isDegraded serverId=" + serverId + " given local generation Id="
          + this.generationId);
    }

    ServerHandler sHandler = connectedRSs.get(serverId);
    if (sHandler == null)
    {
      sHandler = connectedDSs.get(serverId);
      if (sHandler == null)
      {
        return false;
      }
    }

    if (logger.isTraceEnabled())
    {
      debug("Compute degradation of serverId=" + serverId
          + " LS server generation Id=" + sHandler.getGenerationId());
    }
    return sHandler.getGenerationId() != this.generationId;
  }

  /**
   * Process topology information received from a peer RS.
   * @param topoMsg The just received topo message from remote RS
   * @param rsHandler The handler that received the message.
   * @param allowResetGenId True for allowing to reset the generation id (
   * when called after initial handshake)
   * @throws IOException If an error occurred.
   * @throws DirectoryException If an error occurred.
   */
  public void receiveTopoInfoFromRS(TopologyMsg topoMsg,
      ReplicationServerHandler rsHandler, boolean allowResetGenId)
      throws IOException, DirectoryException
  {
    if (logger.isTraceEnabled())
    {
      debug("receiving TopologyMsg from serverId=" + rsHandler.getServerId()
          + ":\n" + topoMsg);
    }

    try
    {
      // Acquire lock on domain (see more details in comment of start() method
      // of ServerHandler)
      lock();
    }
    catch (InterruptedException ex)
    {
      // We can't deal with this here, so re-interrupt thread so that it is
      // caught during subsequent IO.
      Thread.currentThread().interrupt();
      return;
    }

    try
    {
      // Teardown releases the domain lock while joining this reader. Its final
      // message must not change the topology after its handler was removed or
      // replaced by a new session with the same server id.
      if (connectedRSs.get(rsHandler.getServerId()) != rsHandler)
      {
        return;
      }
      // Store DS connected to remote RS & update information about the peer RS
      rsHandler.processTopoInfoFromRS(topoMsg);

      // Handle generation id
      if (allowResetGenId)
      {
        resetGenerationIdIfPossible();
        /*
         * The peers learn the generation id taken here only from a TopologyMsg, and forward no update to a
         * replication server while they hold another one for it, so it is told to them as changeGenerationId()
         * tells its own (issue #1236).
         *
         * It is taken only from a peer which has directory servers. A peer without any can reset the one it
         * presented on the next TopologyMsg it receives, and two replication servers taking such a generation
         * id from each other and telling each other would go on resetting it and taking it again in turn. Such
         * a peer has no update of a directory server to forward here anyway, and the handshake still takes its
         * generation id, see ReplicationServerHandler.checkGenerationId().
         *
         * Nor is it taken while this replication server has directory servers of its own. With them connected,
         * resetGenerationIdIfPossible() never resets the generation id here: this one has none because a reset
         * of the generation id asked for it, such as the one of dsreplication pre-external-initialization, or
         * because its directory servers have changes and gave none at the handshake, and put() takes the one
         * of their first update. A TopologyMsg which the peer sent before it got such a reset still presents
         * the generation id the reset cleared: taking it would undo the reset here and, told to the peers,
         * on them as well, for good while the directory servers stay connected. A replication server without
         * directory servers which takes it resets it again on the TopologyMsg the peer sends once reset.
         */
        if (connectedDSs.isEmpty() && rsHandler.hasRemoteLDAPServers()
            && setGenerationIdIfUnset(rsHandler.getGenerationId()))
        {
          sendTopoInfoToAll();
        }
      }

      /*
       * A peer which presents no generation id has none to differ from this one - the handshake already
       * holds this, see ReplicationServerHandler.checkGenerationId(). It reset its own, either seeing no
       * directory server left in the topology or told to by a reset of the generation id, such as the one
       * of dsreplication pre-external-initialization. Warning about it would ask for a re-initialization
       * every time the directory servers of a domain which had no change all stop (issue #1235).
       */
      final long peerGenerationId = rsHandler.getGenerationId();
      if (peerGenerationId > 0 && isDifferentGenerationId(peerGenerationId))
      {
        LocalizableMessage message = WARN_BAD_GENERATION_ID_FROM_RS.get(rsHandler.getServerId(),
            rsHandler.session.getReadableRemoteAddress(), peerGenerationId,
            baseDN, getLocalRSServerId(), generationId);
        logger.warn(message);

        ErrorMsg errorMsg = new ErrorMsg(getLocalRSServerId(),
            rsHandler.getServerId(), message);
        rsHandler.send(errorMsg);
      }

      /* Sends the currently known topology information to every connected DS we have. */
      synchronized (pendingStatusMessagesLock)
      {
        pendingStatusMessages.enqueueTopoInfoToAllDSsExcept(null);
      }
      statusAnalyzer.notifyPendingStatusMessage();
    }
    catch(Exception e)
    {
      logger.error(LocalizableMessage.raw(stackTraceToSingleLineString(e)));
    }
    finally
    {
      release();
    }
  }

  /** Takes the provided generation id when this domain has none, and returns whether it took it. */
  private boolean setGenerationIdIfUnset(long generationId)
  {
    synchronized (generationIDLock)
    {
      if (this.generationId < 0 && this.generationId != generationId)
      {
        this.generationId = generationId;
        return true;
      }
      return false;
    }
  }

  /**
   * Returns the latest monitor data available for this replication server
   * domain.
   *
   * @return The latest monitor data available for this replication server
   *         domain, which is never {@code null}.
   */
  ReplicationDomainMonitorData getDomainMonitorData()
  {
    return domainMonitor.getMonitorData();
  }

  /**
   * Get the map of connected DSs.
   * @return The map of connected DSs
   */
  public Map<Integer, DataServerHandler> getConnectedDSs()
  {
    return Collections.unmodifiableMap(connectedDSs);
  }

  /**
   * Whether any connected peer replication server can be forwarded a
   * {@link ReplicaOfflineMsg}: the message has no encoding below replication protocol version 8,
   * so a peer which negotiated an older one is nobody to wait for - the writer serving it drops
   * the message instead of publishing it.
   *
   * @return {@code true} if at least one connected replication server can receive a
   *         {@link ReplicaOfflineMsg}, {@code false} otherwise
   */
  public boolean hasPeerWhichCanReceiveReplicaOfflineMsgs()
  {
    for (ReplicationServerHandler rsHandler : connectedRSs.values())
    {
      if (ReplicaOfflineMsg.isSupportedBy(rsHandler.getProtocolVersion()))
      {
        return true;
      }
    }
    return false;
  }

  /**
   * Get the map of connected RSs.
   * @return The map of connected RSs
   */
  public Map<Integer, ReplicationServerHandler> getConnectedRSs()
  {
    return Collections.unmodifiableMap(connectedRSs);
  }

  /**
   * Returns the number of replication servers currently connected to this domain.
   * @return The number of connected RSs
   */
  public int getNumRSs()
  {
    return connectedRSs.size();
  }

  /**
   * A synchronization mechanism is created to insure exclusive access to the
   * domain. The goal is to have a consistent view of the topology by locking
   * the structures holding the topology view of the domain:
   * {@link #connectedDSs} and {@link #connectedRSs}. When a connection is
   * established with a peer DS or RS, the lock should be taken before updating
   * these structures, then released. The same mechanism should be used when
   * updating any data related to the view of the topology: for instance if the
   * status of a DS is changed, the lock should be taken before updating the
   * matching server handler and sending the topology messages to peers and
   * released after.... This allows every member of the topology to have a
   * consistent view of the topology and to be sure it will not miss some
   * information.
   * <p>
   * So the locking system must be called (not exhaustive list):
   * <ul>
   * <li>when connection established with a DS or RS</li>
   * <li>when connection ended with a DS or RS</li>
   * <li>when receiving a TopologyMsg and updating structures</li>
   * <li>when creating and sending a TopologyMsg</li>
   * <li>when a DS status is changing (ChangeStatusMsg received or sent)...</li>
   * </ul>
   */
  private final ReentrantLock lock = new ReentrantLock();

  private final ReentrantLock peerHandshakeLock = new ReentrantLock();

  /** Orders competing peer RS handshakes without locking out directory servers. */
  ReentrantLock peerHandshakeLock()
  {
    return peerHandshakeLock;
  }

  /** This lock is used to protect the generationId variable. */
  private final Object generationIDLock = new Object();

  /**
   * Tests if the current thread has the lock on this domain.
   * @return True if the current thread has the lock.
   */
  public boolean hasLock()
  {
    return lock.getHoldCount() > 0;
  }

  /**
   * Takes the lock on this domain (blocking until lock can be acquired) or
   * calling thread is interrupted.
   * @throws java.lang.InterruptedException If interrupted.
   */
  public void lock() throws InterruptedException
  {
    lock.lockInterruptibly();
  }

  /** Releases the lock on this domain. */
  public void release()
  {
    lock.unlock();
  }

  /**
   * Tries to acquire the lock on the domain within a given amount of time.
   * @param timeout The amount of milliseconds to wait for acquiring the lock.
   * @return True if the lock was acquired, false if timeout occurred.
   * @throws java.lang.InterruptedException When call was interrupted.
   */
  public boolean tryLock(long timeout) throws InterruptedException
  {
    return lock.tryLock(timeout, TimeUnit.MILLISECONDS);
  }

  /** Starts the monitoring publisher for the domain if not already started. */
  private void startMonitoringPublisher()
  {
    long period = localReplicationServer.getMonitoringPublisherPeriod();
    if (period > 0) // 0 means no monitoring publisher
    {
      final MonitoringPublisher thread = new MonitoringPublisher(this, period);
      if (monitoringPublisher.compareAndSet(null, thread))
      {
        thread.start();
      }
    }
  }

  /** Stops the monitoring publisher for the domain. */
  private void stopMonitoringPublisher()
  {
    final MonitoringPublisher thread = monitoringPublisher.get();
    if (thread != null && monitoringPublisher.compareAndSet(thread, null))
    {
      thread.shutdown();
      thread.waitForShutdown();
    }
  }

  @Override
  public void initializeMonitorProvider(MonitorProviderCfg configuraiton)
  {
    // Nothing to do for now
  }

  @Override
  public String getMonitorInstanceName()
  {
    return getMonitorInstanceName(localReplicationServer.getServerId(), localReplicationServer.getServerURL(), baseDN);
  }

  /**
   * Returns the name of the monitor of a replication server domain: the relative DN of its entry below cn=monitor.
   *
   * @param serverId
   *          the server ID of the replication server
   * @param serverURL
   *          the URL of the replication server
   * @param baseDN
   *          the base DN of the domain
   * @return the name of the monitor of the replication server domain
   */
  static String getMonitorInstanceName(int serverId, String serverURL, DN baseDN)
  {
    // The base DN, with '_' for ',' and '=', is the value of an RDN: escape what is left, such as '+'.
    return "Replication server RS(" + serverId + ") " + serverURL
        + ",cn=" + DN.escapeAttributeValue(baseDN.toString().replace(',', '_').replace('=', '_'))
        + ",cn=Replication";
  }

  @Override
  public MonitorData getMonitorData()
  {
    int serverId = localReplicationServer.getServerId();

    final MonitorData attributes = new MonitorData(5);
    attributes.add("replication-server-id", serverId);
    attributes.add("replication-server-port", localReplicationServer.getReplicationPort());
    attributes.add("domain-name", baseDN);
    attributes.add("generation-id", baseDN + " " + generationId);
    attributes.add("missing-changes", getDomainMonitorData().getMissingChangesRS(serverId));
    return attributes;
  }

  /**
   * Returns the oldest known state for the domain, made of the oldest CSN
   * stored for each serverId.
   * <p>
   * Note: Because the replication changelogDB trimming always keep one change
   * whatever its date, the CSN contained in the returned state can be very old.
   *
   * @return the start state of the domain.
   */
  public ServerState getOldestState()
  {
    return domainDB.getDomainOldestCSNs(baseDN);
  }

  private void sendTopologyMsg(String type, ServerHandler handler, TopologyMsg msg)
  {
    for (int i = 1; i <= 2; i++)
    {
      if (!handler.shuttingDown()
          && handler.getStatus() != ServerStatus.NOT_CONNECTED_STATUS)
      {
        try
        {
          handler.sendTopoInfo(msg);
          break;
        }
        catch (IOException e)
        {
          if (i == 2)
          {
            logger.error(ERR_EXCEPTION_SENDING_TOPO_INFO,
                baseDN, type, handler.getServerId(), e.getMessage());
          }
        }
      }
      sleep(100);
    }
  }

  /**
   * Processes a ChangeTimeHeartbeatMsg received, by storing the CSN (timestamp)
   * value received, and forwarding the message to the other RSes.
   * @param senderHandler The handler for the server that sent the heartbeat.
   * @param msg The message to process.
   * @throws DirectoryException
   *           if a problem occurs
   */
  void processChangeTimeHeartbeatMsg(ServerHandler senderHandler,
      ChangeTimeHeartbeatMsg msg) throws DirectoryException
  {
    try
    {
      domainDB.replicaHeartbeat(baseDN, msg.getCSN());
    }
    catch (ChangelogException e)
    {
      throw new DirectoryException(ResultCode.OPERATIONS_ERROR, e
          .getMessageObject(), e);
    }

    if (senderHandler.isDataServer())
    {
      /*
       * If we are the first replication server warned, then forward the message
       * to the remote replication servers.
       */
      synchronized (pendingStatusMessagesLock)
      {
        pendingStatusMessages.enqueueChangeTimeHeartbeatMsg(msg);
      }
      statusAnalyzer.notifyPendingStatusMessage();
    }
  }

  /**
   * Return the monitor instance name of the ReplicationServer that created the
   * current instance.
   *
   * @return the monitor instance name of the ReplicationServer that created the
   *         current instance.
   */
  String getLocalRSMonitorInstanceName()
  {
    return this.localReplicationServer.getMonitorInstanceName();
  }

  /**
   * Return the serverId of the ReplicationServer that created the current
   * instance.
   *
   * @return the serverId of the ReplicationServer that created the current
   *         instance.
   */
  int getLocalRSServerId()
  {
    return this.localReplicationServer.getServerId();
  }

  /**
   * Update the monitoring publisher with the new period value.
   *
   * @param period
   *          The new period value.
   */
  void updateMonitoringPeriod(long period)
  {
    if (period == 0)
    {
      // Requested to stop monitoring publishers
      stopMonitoringPublisher();
      return;
    }

    final MonitoringPublisher mpThread = monitoringPublisher.get();
    if (mpThread != null) // it is running
    {
      mpThread.setPeriod(period);
    }
    else if (!connectedDSs.isEmpty() || !connectedRSs.isEmpty())
    {
      // Requested to start monitoring publishers with provided period value
      startMonitoringPublisher();
    }
  }

  /**
   * Registers a DS handler into this domain and notifies the domain about the
   * new DS.
   *
   * @param dsHandler
   *          The Directory Server Handler to register
   */
  public void register(DataServerHandler dsHandler)
  {
    startMonitoringPublisher();

    final int serverId = dsHandler.getServerId();
    if (serverId == localReplicationServer.getServerId() || connectedRSs.containsKey(serverId))
    {
      warnReplicaHasTheServerIdOfAReplicationServer(serverId);
    }

    // connected with new DS: store handler.
    connectedDSs.put(serverId, dsHandler);

    // Tell peer RSs and DSs a new DS just connected to us
    // No need to re-send TopologyMsg to this just new DS
    enqueueTopoInfoToAllExcept(dsHandler);
  }

  /**
   * Registers the RS handler into this domain and notifies the domain.
   *
   * @param rsHandler
   *          The Replication Server Handler to register
   */
  public void register(ReplicationServerHandler rsHandler)
  {
    startMonitoringPublisher();

    final int serverId = rsHandler.getServerId();
    if (connectedDSs.containsKey(serverId))
    {
      warnReplicaHasTheServerIdOfAReplicationServer(serverId);
    }

    // connected with new RS (either outgoing or incoming
    // connection): store handler.
    connectedRSs.put(serverId, rsHandler);
  }

  /**
   * Reports a directory server connected to this replication server that has the server id of a
   * replication server. This replication server routes the messages sent to that id to the
   * directory server, but a replication server of an earlier version keeps those messages for itself.
   */
  private void warnReplicaHasTheServerIdOfAReplicationServer(int serverId)
  {
    logger.warn(WARN_REPLICA_HAS_THE_SERVER_ID_OF_A_REPLICATION_SERVER,
        localReplicationServer.getMonitorInstanceName(), serverId, baseDN, serverId);
  }

  private void debug(String message)
  {
    logger.trace("In ReplicationServerDomain serverId="
        + localReplicationServer.getServerId() + " for baseDN=" + baseDN
        + " and port=" + localReplicationServer.getReplicationPort()
        + ": " + message);
  }

  /**
   * Go through each connected DS, get the number of pending changes we have for
   * it and change status accordingly if threshold value is crossed/uncrossed.
   */
  void checkDSDegradedStatus()
  {
    final int degradedStatusThreshold = localReplicationServer
        .getDegradedStatusThreshold();
    // Threshold value = 0 means no status analyzer (no degrading system)
    // we should not have that as the status analyzer thread should not be
    // created if this is the case, but for sanity purpose, we add this
    // test
    if (degradedStatusThreshold > 0)
    {
      for (DataServerHandler serverHandler : connectedDSs.values())
      {
        // Get number of pending changes for this server
        final int nChanges = serverHandler.getRcvMsgQueueSize();
        if (logger.isTraceEnabled())
        {
          logger.trace("In RS " + getLocalRSServerId() + ", for baseDN="
              + getBaseDN() + ": " + "Status analyzer: DS "
              + serverHandler.getServerId() + " has " + nChanges
              + " message(s) in writer queue.");
        }

        // Check status to know if it is relevant to change the status. Do not
        // take RSD lock to test. If we attempt to change the status whereas
        // the current status does allow it, this will be noticed by
        // the changeStatusFromStatusAnalyzer() method. This allows to take the
        // lock roughly only when needed versus every sleep time timeout.
        if (nChanges >= degradedStatusThreshold)
        {
          if (serverHandler.getStatus() == NORMAL_STATUS
              && changeStatus(serverHandler, TO_DEGRADED_STATUS_EVENT))
          {
            break; // Interrupted.
          }
        }
        else
        {
          if (serverHandler.getStatus() == DEGRADED_STATUS
              && changeStatus(serverHandler, TO_NORMAL_STATUS_EVENT))
          {
            break; // Interrupted.
          }
        }
      }
    }
  }

  /** Sends any enqueued status messages to the rest of the topology. */
  void sendPendingStatusMessages()
  {
    /*
     * Take a snapshot of pending status notifications in order to avoid holding
     * the broadcast lock for too long. In addition, clear the notifications so
     * that they are not resent the next time.
     */
    final PendingStatusMessages savedState;
    synchronized (pendingStatusMessagesLock)
    {
      savedState = pendingStatusMessages;
      pendingStatusMessages = new PendingStatusMessages();
    }
    sendPendingChangeTimeHeartbeatMsgs(savedState);
    sendPendingTopologyMsgs(savedState);
    sendPendingMonitorMsgs(savedState);
  }

  private void sendPendingMonitorMsgs(final PendingStatusMessages pendingMsgs)
  {
    for (Entry<Integer, MonitorMsg> msg : pendingMsgs.pendingDSMonitorMsgs
        .entrySet())
    {
      ServerHandler ds = connectedDSs.get(msg.getKey());
      if (ds != null)
      {
        try
        {
          ds.send(msg.getValue());
        }
        catch (IOException e)
        {
          // Ignore: connection closed.
        }
      }
    }
    for (Entry<Integer, MonitorMsg> msg : pendingMsgs.pendingRSMonitorMsgs
        .entrySet())
    {
      ServerHandler rs = connectedRSs.get(msg.getKey());
      if (rs != null)
      {
        try
        {
          rs.send(msg.getValue());
        }
        catch (IOException e)
        {
          // The requestor will detect a timeout or any other failure on the connection.
          // FIXME: why do we log for RSs but not DSs?
          logger.traceException(e);
          // The reader closes its session before doStop() marks the handler as shutting down.
          // Check after the send: local close or shutdown may begin after handler selection.
          if (!rs.shuttingDown() && !rs.session.closeInitiated())
          {
            logger.error(ERR_CHANGELOG_ERROR_SENDING_MSG, msg.getValue().getDestination());
          }
        }
      }
    }
  }

  private void sendPendingChangeTimeHeartbeatMsgs(PendingStatusMessages pendingMsgs)
  {
    for (ChangeTimeHeartbeatMsg pendingHeartbeat : pendingMsgs.pendingHeartbeats.values())
    {
      for (ReplicationServerHandler rsHandler : connectedRSs.values())
      {
        try
        {
          if (rsHandler.getProtocolVersion() >= REPLICATION_PROTOCOL_V3)
          {
            rsHandler.send(pendingHeartbeat);
          }
        }
        catch (IOException e)
        {
          logger.traceException(e);
          // The reader closes its session before doStop() marks the handler as shutting down.
          // A heartbeat retaining that handler can fail on the closed socket; check after the
          // send, since a close can start after the handler was selected.
          if (!rsHandler.shuttingDown() && !rsHandler.session.closeInitiated())
          {
            logger.error(ERR_CHANGELOG_ERROR_SENDING_MSG, "Replication Server "
                + localReplicationServer.getReplicationPort() + " " + baseDN
                + " " + localReplicationServer.getServerId());
          }
          stopServer(rsHandler, false);
        }
      }
    }
  }

  private void sendPendingTopologyMsgs(PendingStatusMessages pendingMsgs)
  {
    if (pendingMsgs.sendDSTopologyMsg)
    {
      for (ServerHandler handler : connectedDSs.values())
      {
        if (handler.getServerId() != pendingMsgs.excludedDSForTopologyMsg)
        {
          final TopologyMsg topoMsg = createTopologyMsgForDS(handler
              .getServerId());
          sendTopologyMsg("directory", handler, topoMsg);
        }
      }
    }

    if (pendingMsgs.sendRSTopologyMsg && !connectedRSs.isEmpty())
    {
      final TopologyMsg topoMsg = createTopologyMsgForRS();
      for (ServerHandler handler : connectedRSs.values())
      {
        sendTopologyMsg("replication", handler, topoMsg);
      }
    }
  }

  private void enqueueMonitorMsg(MonitorRequestMsg msg, ServerHandler sender)
  {
    /*
     * If the request comes from a Directory Server we need to build the full
     * list of all servers in the topology and send back a MonitorMsg with the
     * full list of all the servers in the topology.
     */
    if (sender.isDataServer())
    {
      MonitorMsg monitorMsg = createGlobalTopologyMonitorMsg(
          msg.getDestination(), msg.getSenderID(),
          domainMonitor.getMonitorData());
      synchronized (pendingStatusMessagesLock)
      {
        pendingStatusMessages.enqueueDSMonitorMsg(sender.getServerId(),
            monitorMsg);
      }
    }
    else
    {
      MonitorMsg monitorMsg = createLocalTopologyMonitorMsg(
          msg.getDestination(), msg.getSenderID());
      synchronized (pendingStatusMessagesLock)
      {
        pendingStatusMessages.enqueueRSMonitorMsg(sender.getServerId(),
            monitorMsg);
      }
    }
    statusAnalyzer.notifyPendingStatusMessage();
  }
}
