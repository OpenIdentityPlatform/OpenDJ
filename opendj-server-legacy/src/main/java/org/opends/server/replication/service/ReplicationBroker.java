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
 * Portions Copyright 2023-2026 3A Systems, LLC.
 * Portions Copyright 2025 Wren Security.
 */
package org.opends.server.replication.service;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import net.jcip.annotations.GuardedBy;

import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.i18n.slf4j.LocalizedLogger;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.server.config.server.ReplicationDomainCfg;
import org.forgerock.util.Utils;
import org.opends.server.api.DirectoryThread;
import org.opends.server.core.DirectoryServer;
import org.opends.server.replication.common.AssuredMode;
import org.opends.server.replication.common.CSN;
import org.opends.server.replication.common.DSInfo;
import org.opends.server.replication.common.RSInfo;
import org.opends.server.replication.common.ServerState;
import org.opends.server.replication.common.ServerStatus;
import org.opends.server.replication.plugin.MultimasterReplication;
import org.opends.server.replication.protocol.ChangeStatusMsg;
import org.opends.server.replication.protocol.ErrorMsg;
import org.opends.server.replication.protocol.InitializeTargetMsg;
import org.opends.server.replication.protocol.MonitorMsg;
import org.opends.server.replication.protocol.MonitorRequestMsg;
import org.opends.server.replication.protocol.ProtocolVersion;
import org.opends.server.replication.protocol.ReplServerStartDSMsg;
import org.opends.server.replication.protocol.ReplServerStartMsg;
import org.opends.server.replication.protocol.ReplSessionSecurity;
import org.opends.server.replication.protocol.ReplicaOfflineMsg;
import org.opends.server.replication.protocol.ReplicationMsg;
import org.opends.server.replication.protocol.ServerStartMsg;
import org.opends.server.replication.protocol.Session;
import org.opends.server.replication.protocol.StartMsg;
import org.opends.server.replication.protocol.StartSessionMsg;
import org.opends.server.replication.protocol.StopMsg;
import org.opends.server.replication.protocol.TopologyMsg;
import org.opends.server.replication.protocol.UpdateMsg;
import org.opends.server.replication.protocol.WindowMsg;
import org.opends.server.replication.protocol.WindowProbeMsg;
import org.opends.server.types.HostPort;
import org.opends.server.util.StaticUtils;

import static org.opends.messages.ReplicationMessages.*;
import static org.opends.server.replication.protocol.ProtocolVersion.*;
import static org.opends.server.replication.server.ReplicationServer.*;
import static org.opends.server.util.StaticUtils.*;

/** The broker for Multi-master Replication. */
public class ReplicationBroker
{
  private static final int MAX_DISCOVERY_PROBES = 4;
  /** Give a fast probe time to finish before opening more handshakes on the other RSs. */
  private static final long DISCOVERY_PROBE_DELAY_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
  /** Bound discovery rounds even when the full session handshake has no configured timeout. */
  private static final int DEFAULT_DISCOVERY_TIMEOUT_MILLIS = 5_000;
  /** Allow other candidates to reply once a compatible RS in the preferred group is available. */
  private static final long DISCOVERY_REPLY_GRACE_NANOS = TimeUnit.SECONDS.toNanos(1);
  /** Space out probes of a former RS whose DS registration may still exist. */
  private static final long PREFERRED_SERVER_RETRY_DELAY_NANOS = TimeUnit.SECONDS.toNanos(1);

  /** A connection to an RS and its negotiated receive window. */
  private static final class ConnectedRS
  {
    private static final ConnectedRS NO_CONNECTED_RS = new ConnectedRS(NO_CONNECTED_SERVER);
    private static final ConnectedRS CONNECTION_REFUSED = new ConnectedRS(NO_CONNECTED_SERVER);
    /** Handshake result only. Never installed as the broker's current RS. */
    private static final ConnectedRS START_REPLY_TIMED_OUT = new ConnectedRS(NO_CONNECTED_SERVER);

    /** The info of the RS we are connected to. */
    private final ReplicationServerInfo rsInfo;
    /** Contains a connected session to the RS if any exist, null otherwise. */
    private final Session session;
    private final HostPort replicationServer;
    private final int receiveWindowSize;
    /** Updated under this connection's lock and read by the replication monitor. */
    private volatile int receiveCredits;
    @GuardedBy("this")
    private int completedUpdates;

    private ConnectedRS(HostPort replicationServer)
    {
      this.rsInfo = null;
      this.session = null;
      this.replicationServer = replicationServer;
      this.receiveWindowSize = 0;
    }

    private ConnectedRS(ReplicationServerInfo rsInfo, Session session, int receiveWindowSize)
    {
      this.rsInfo = rsInfo;
      this.session = session;
      this.receiveWindowSize = receiveWindowSize;
      this.receiveCredits = receiveWindowSize;
      this.replicationServer = session != null
          ? session.getRemoteAddress()
          : NO_CONNECTED_SERVER;
    }

    private synchronized void recordReceivedUpdate()
    {
      receiveCredits--;
    }

    private synchronized void returnReceiveWindowCredit()
    {
      if (session != null && ++completedUpdates >= receiveWindowSize / 2)
      {
        try
        {
          session.publish(new WindowMsg(completedUpdates));
          receiveCredits += completedUpdates;
          completedUpdates = 0;
        }
        catch (IOException e)
        {
          // The receiver handles socket failures.
        }
      }
    }

    private static ConnectedRS stopped()
    {
      return NO_CONNECTED_RS;
    }

    private static ConnectedRS noConnectedRS()
    {
      return NO_CONNECTED_RS;
    }

    public int getServerId()
    {
      return rsInfo != null ? rsInfo.getServerId() : -1;
    }

    private byte getGroupId()
    {
      return rsInfo != null ? rsInfo.getGroupId() : -1;
    }

    private boolean isConnected()
    {
      return session != null;
    }

    @Override
    public String toString()
    {
      final StringBuilder sb = new StringBuilder();
      toString(sb);
      return sb.toString();
    }

    public void toString(StringBuilder sb)
    {
      sb.append("connected=").append(isConnected()).append(", ");
      if (!isConnected())
      {
        sb.append("no connectedRS");
      }
      else
      {
        sb.append("connectedRS(serverId=").append(rsInfo.getServerId())
          .append(", serverUrl=").append(rsInfo.getServerURL())
          .append(", groupId=").append(rsInfo.getGroupId())
          .append(")");
      }
    }
  }

  /**
   * A registered stop of the broker, kept until {@link #start()} clears it.
   * <p>
   * What a publish gives up for the stop is marked on the stop, and not on the broker: a publish
   * which found the stop past its deadline may mark it only after start() cleared it, and then the
   * mark lands on a stop which is over, rather than on the broker started again.
   */
  private static final class StopInProgress
  {
    /**
     * The {@link System#nanoTime()} until which a publish waits for credit. The replication server
     * gets as long to give the credit as it gets to accept a connection: one which is only slow
     * takes the changes and the replica offline message as before, and only one which takes
     * nothing for that long costs them.
     */
    private final long creditDeadline;
    /**
     * The {@link System#nanoTime()} past which a stop still held is ended by the close of the
     * session - see {@link ReplicationBroker#endWhatStillHoldsTheStop(StopInProgress)}. It comes as
     * long after {@link #creditDeadline} as that comes after the start of the stop: a replication
     * server which reads slowly gets as long to read what was written as it got to give credit.
     */
    private final long writeDeadline;
    /**
     * Whether the stop has a deadline: a connection timeout of 0 lets a connection wait for as
     * long as it takes, and the stop as well, as it did before it had any deadline.
     */
    private final boolean bounded;
    /**
     * Set when a publish gave its message up because of this stop, or when the stop closed its
     * session: from then on publish() writes nothing, and the broker opens no session again, until
     * start() clears the stop. The change time heartbeats and the window and status messages
     * written straight to the session are not held back. A message published after one given up
     * would reach the replication server ahead of an older one - the replica offline message,
     * which carries the newest CSN of the replica, would tell it that nothing older is to come.
     */
    private volatile boolean gaveUp;
    /**
     * Set once stop() is over, by {@link #end()}. Guarded by this object, which the stop holds
     * while it closes the session, so that the close never comes after the end of the stop.
     */
    private boolean ended;
    /** Socket of the replacement handshake, before it becomes the broker's published session. */
    @GuardedBy("this")
    private Socket replacementSocket;
    /** The connection timeout the deadlines were set from, in milliseconds. */
    private final long connectionTimeoutMS;

    private StopInProgress(long connectionTimeoutMS)
    {
      final long timeout = TimeUnit.MILLISECONDS.toNanos(connectionTimeoutMS);
      this.creditDeadline = System.nanoTime() + timeout;
      this.writeDeadline = creditDeadline + timeout;
      this.bounded = connectionTimeoutMS > 0;
      this.connectionTimeoutMS = connectionTimeoutMS;
    }

    private boolean isPastTheCreditDeadline()
    {
      return bounded && System.nanoTime() - creditDeadline >= 0;
    }

    /** Ends the stop, once a close of its session in progress is done; none comes after it. */
    private synchronized void end()
    {
      ended = true;
      notifyAll();
    }
  }

  private static final LocalizedLogger logger = LocalizedLogger.getLoggerForThisClass();
  private volatile boolean shutdown;
  /** A backend whose state could not be restored must never reconnect through this broker. */
  private volatile boolean permanentlyStopped;
  /**
   * The stop in progress, registered under {@link #startStopLock} and cleared to {@code null}
   * by {@link #start()}. While it is set, a publish which finds no window credit by its deadline
   * gives its message up instead of waiting on.
   * <p>
   * stop() publishes the replica offline message before it sets {@link #shutdown}, the flag which
   * ends the wait for credit, and that message needs credit too, and the lock of the pending
   * changes a local change waits for credit under. Credit comes only as the replication server
   * takes the updates of the session, while its heartbeats keep the session up: without a bound a
   * replication server which takes no update holds the stop - and the disable, the restart or the
   * shutdown of the domain behind it - for as long as it does. A replication server which reads
   * nothing holds it as well, through a write which blocks in the socket once its buffers are full,
   * with the locks the write is made under: that one only the close of the socket ends, and the
   * stop closes the session past a second deadline.
   */
  private volatile StopInProgress stopping;
  private final Object startStopLock = new Object();
  /** Stop requests waiting for the lock are visible to the reconnect that holds it. */
  private final AtomicInteger pendingStopRequests = new AtomicInteger();
  private volatile ReplicationDomainCfg config;
  /** The preferred RS whose configured address was retained by a configuration change. */
  private final AtomicReference<ReplicationServerInfo> preferredServerOnRestart = new AtomicReference<>();
  /** Retained after a configuration restart until the first session succeeds. */
  @GuardedBy("startStopLock")
  private ReplicationServerInfo preferredServerAwaitingConnection;
  private volatile PreferredServerRetry preferredServerRetry;
  /** String reported under CSN=monitor when there is no connected RS. */
  static final HostPort NO_CONNECTED_SERVER = new HostPort(null, 0);
  private final ServerState state;
  private Semaphore sendWindow;
  private int maxSendWindow;
  private int timeout;
  private final ReplSessionSecurity replSessionSecurity;
  private final ThreadPoolExecutor discoveryExecutor;
  @GuardedBy("connectPhaseLock")
  private int nextDiscoveryProbe;
  /**
   * The RS this DS is currently connected to.
   * <p>
   * Always use {@link #setConnectedRS(ConnectedRS)} to set a new
   * connected RS.
   */
  // @NotNull // for the reference
  private final AtomicReference<ConnectedRS> connectedRS = new AtomicReference<>(ConnectedRS.noConnectedRS());

  /** Preparation refusals awaiting a route to the exporter, owned by the receiver thread. */
  private final Map<Integer, PendingInitializationRefusal> pendingInitializationRefusals = new HashMap<>();

  private static final class PendingInitializationRefusal
  {
    private final ErrorMsg message;
    private final long createdNanos = System.nanoTime();
    private Session lastSession;

    private PendingInitializationRefusal(ErrorMsg message)
    {
      this.message = message;
    }
  }
  /** Our replication domain. */
  private final ReplicationDomain domain;
  /**
   * This object is used as a conditional event to be notified about
   * the reception of monitor information from the Replication Server.
   */
  private final AtomicBoolean monitorResponse = new AtomicBoolean(false);
  /**
   * A Map containing the ServerStates of all the replicas in the topology
   * as seen by the ReplicationServer the last time it was polled or the last
   * time it published monitoring information.
   */
  private Map<Integer, ServerState> replicaStates = new HashMap<>();
  /** A thread to monitor heartbeats on the session. */
  private HeartbeatMonitor heartbeatMonitor;
  /** The number of times the connection was lost. */
  private int numLostConnections;
  /**
   * When the broker cannot connect to any replication server
   * it log an error and keeps continuing every second.
   * This boolean is set when the first failure happens and is used
   * to avoid repeating the error message for further failure to connect
   * and to know that it is necessary to print a new message when the broker
   * finally succeed to connect.
   */
  private volatile boolean connectionError;
  private final Object connectPhaseLock = new Object();
  /** The thread that publishes messages to the RS containing the current change time of this DS. */
  private CTHeartbeatPublisherThread ctHeartbeatPublisherThread;
  /* Properties for the last topology info received from the network. */
  /** Contains the last known state of the replication topology. */
  private final AtomicReference<Topology> topology = new AtomicReference<>(new Topology());
  private enum RecoveryState { READY, RUNNING, ABORTED }

  private final Object recoveryMonitor = new Object();
  private volatile RecoveryState recoveryState = RecoveryState.READY;

  /**
   * This integer defines when the best replication server checking algorithm
   * should be engaged.
   * Every time a monitoring message (each monitoring publisher period) is
   * received, it is incremented. When it reaches 2, we run the checking
   * algorithm to see if we must reconnect to another best replication server.
   * Then we reset the value to 0. But when a topology message is received, the
   * integer is reset to 0. This ensures that we wait at least one monitoring
   * publisher period before running the algorithm, but also that we wait at
   * least for a monitoring period after the last received topology message
   * (topology stabilization).
   */
  private int mustRunBestServerCheckingAlgorithm;

  /** Owned by the receiver, which continues replay while the old session finishes writing. */
  private PlannedSwitch plannedSwitch;

  private static final class PlannedSwitch
  {
    private final Session session;
    /** The working RS to restore if a switch started by a preferred-server retry fails. */
    private final String fallbackURL;
    private final AtomicBoolean completed = new AtomicBoolean();
    private DirectoryThread watchdog;

    PlannedSwitch(Session session, String fallbackURL)
    {
      this.session = session;
      this.fallbackURL = fallbackURL;
    }
  }

  /**
   * The monitor provider for this replication domain.
   * <p>
   * The name of the monitor includes the local address and must therefore be
   * re-registered every time the session is re-established or destroyed. The
   * monitor provider can only be created (i.e. non-null) if there is a
   * replication domain, which is not the case in unit tests.
   */
  private final ReplicationMonitor monitor;

  /**
   * Creates a new ReplicationServer Broker for a particular ReplicationDomain.
   *
   * @param replicationDomain The replication domain that is creating us.
   * @param state The ServerState that should be used by this broker
   *        when negotiating the session with the replicationServer.
   * @param config The configuration to use.
   * @param replSessionSecurity The session security configuration.
   */
  public ReplicationBroker(ReplicationDomain replicationDomain,
      ServerState state, ReplicationDomainCfg config,
      ReplSessionSecurity replSessionSecurity)
  {
    this.domain = replicationDomain;
    this.state = state;
    this.config = config;
    this.replSessionSecurity = replSessionSecurity;
    this.discoveryExecutor = new ThreadPoolExecutor(MAX_DISCOVERY_PROBES, MAX_DISCOVERY_PROBES, 30, TimeUnit.SECONDS,
        new LinkedBlockingQueue<>(), task -> {
          final DirectoryThread thread = new DirectoryThread(task,
              "Replica DS(" + getServerId() + ") discovering replication servers for " + getBaseDN());
          thread.setDaemon(true);
          return thread;
        });
    this.discoveryExecutor.allowCoreThreadTimeOut(true);
    this.shutdown = true;

    /*
     * Only create a monitor if there is a replication domain (this is not the
     * case in some unit tests).
     */
    this.monitor = replicationDomain != null ? new ReplicationMonitor(
        replicationDomain) : null;
    registerReplicationMonitor();
  }

  /** Start the ReplicationBroker. */
  public void start()
  {
    synchronized (startStopLock)
    {
      if (!shutdown || permanentlyStopped)
      {
        return;
      }
      shutdown = false;
      stopping = null;
      preferredServerAwaitingConnection = preferredServerOnRestart.getAndSet(null);
      connectAsDataServer(null, false, null);
    }
  }

  /**
   * Gets the group id of the RS we are connected to.
   * @return The group id of the RS we are connected to
   */
  public byte getRsGroupId()
  {
    return connectedRS.get().getGroupId();
  }

  /**
   * Gets the server id of the RS we are connected to.
   * @return The server id of the RS we are connected to
   */
  public int getRsServerId()
  {
    return connectedRS.get().getServerId();
  }

  /**
   * Gets the server id.
   * @return The server id
   */
  public int getServerId()
  {
    return config.getServerId();
  }

  private DN getBaseDN()
  {
    return config.getBaseDN();
  }

  private Set<String> getReplicationServerUrls()
  {
    return config.getReplicationServer();
  }

  private byte getGroupId()
  {
    return (byte) config.getGroupId();
  }

  /**
   * Gets the server id.
   * @return The server id
   */
  private long getGenerationID()
  {
    return domain.getGenerationID();
  }

  /**
   * Set the generation id - for test purpose.
   * @param generationID The generation id
   */
  public void setGenerationID(long generationID)
  {
    domain.setGenerationID(generationID);
  }

  /**
   * Compares 2 replication servers addresses and returns true if they both
   * represent the same replication server instance.
   * @param rs1Url Replication server 1 address
   * @param rs2Url Replication server 2 address
   * @return True if both replication server addresses represent the same
   * replication server instance, false otherwise.
   */
  private static boolean isSameReplicationServerUrl(String rs1Url,
      String rs2Url)
  {
    try
    {
      final HostPort hp1 = HostPort.valueOf(rs1Url);
      final HostPort hp2 = HostPort.valueOf(rs2Url);
      return hp1.isEquivalentTo(hp2);
    }
    catch (RuntimeException ex)
    {
      // Not a RS url or not a valid port number: should not happen
      return false;
    }
  }

  /**
   * Bag class for keeping info we get from a replication server in order to
   * compute the best one to connect to. This is in fact a wrapper to a
   * ReplServerStartMsg (V3) or a ReplServerStartDSMsg (V4). This can also be
   * updated with a info coming from received topology messages or monitoring
   * messages.
   */
  static class ReplicationServerInfo
  {
    private RSInfo rsInfo;
    private final short protocolVersion;
    private final DN baseDN;
    private final int windowSize;
    /** @NotNull */
    private final ServerState serverState;
    private final boolean sslEncryption;
    private final int degradedStatusThreshold;
    /** Keeps the 0 value if created with a ReplServerStartMsg. */
    private int connectedDSNumber;
    /** @NotNull */
    private Set<Integer> connectedDSs;
    /** Is this RS locally configured? (the RS is recognized as a usable server). */
    private boolean locallyConfigured = true;

    /**
     * Create a new instance of ReplicationServerInfo wrapping the passed
     * message.
     * @param msg LocalizableMessage to wrap.
     * @param newServerURL Override serverURL.
     * @return The new instance wrapping the passed message.
     * @throws IllegalArgumentException If the passed message has an unexpected
     *                                  type.
     */
    private static ReplicationServerInfo newInstance(
      ReplicationMsg msg, String newServerURL) throws IllegalArgumentException
    {
      final ReplicationServerInfo rsInfo = newInstance(msg);
      rsInfo.setServerURL(newServerURL);
      return rsInfo;
    }

    /**
     * Create a new instance of ReplicationServerInfo wrapping the passed
     * message.
     * @param msg LocalizableMessage to wrap.
     * @return The new instance wrapping the passed message.
     * @throws IllegalArgumentException If the passed message has an unexpected
     *                                  type.
     */
    static ReplicationServerInfo newInstance(ReplicationMsg msg)
        throws IllegalArgumentException
    {
      if (msg instanceof ReplServerStartMsg)
      {
        // RS uses protocol V3 or lower
        return new ReplicationServerInfo((ReplServerStartMsg) msg);
      }
      else if (msg instanceof ReplServerStartDSMsg)
      {
        // RS uses protocol V4 or higher
        return new ReplicationServerInfo((ReplServerStartDSMsg) msg);
      }

      // Unsupported message type: should not happen
      throw new IllegalArgumentException("Unexpected PDU type: "
          + msg.getClass().getName() + ":\n" + msg);
    }

    /**
     * Constructs a ReplicationServerInfo object wrapping a
     * {@link ReplServerStartMsg}.
     *
     * @param msg
     *          The {@link ReplServerStartMsg} this object will wrap.
     */
    private ReplicationServerInfo(ReplServerStartMsg msg)
    {
      this.protocolVersion = msg.getVersion();
      this.rsInfo = new RSInfo(msg.getServerId(), msg.getServerURL(),
          msg.getGenerationId(), msg.getGroupId(), 1);
      this.baseDN = msg.getBaseDN();
      this.windowSize = msg.getWindowSize();
      final ServerState ss = msg.getServerState();
      this.serverState = ss != null ? ss : new ServerState();
      this.sslEncryption = msg.getSSLEncryption();
      this.degradedStatusThreshold = msg.getDegradedStatusThreshold();
    }

    /**
     * Constructs a ReplicationServerInfo object wrapping a
     * {@link ReplServerStartDSMsg}.
     *
     * @param msg
     *          The {@link ReplServerStartDSMsg} this object will wrap.
     */
    private ReplicationServerInfo(ReplServerStartDSMsg msg)
    {
      this.rsInfo = new RSInfo(msg.getServerId(), msg.getServerURL(),
          msg.getGenerationId(), msg.getGroupId(), msg.getWeight());
      this.protocolVersion = msg.getVersion();
      this.baseDN = msg.getBaseDN();
      this.windowSize = msg.getWindowSize();
      final ServerState ss = msg.getServerState();
      this.serverState = ss != null ? ss : new ServerState();
      this.sslEncryption = msg.getSSLEncryption();
      this.degradedStatusThreshold = msg.getDegradedStatusThreshold();
      this.connectedDSNumber = msg.getConnectedDSNumber();
    }

    /**
     * Constructs a new replication server info with the passed RSInfo internal
     * values and the passed connected DSs.
     *
     * @param rsInfo
     *          The RSinfo to use for the update
     * @param connectedDSs
     *          The new connected DSs
     */
    ReplicationServerInfo(RSInfo rsInfo, Set<Integer> connectedDSs)
    {
      this.rsInfo =
          new RSInfo(rsInfo.getId(), rsInfo.getServerUrl(), rsInfo
              .getGenerationId(), rsInfo.getGroupId(), rsInfo.getWeight());
      this.protocolVersion = 0;
      this.baseDN = null;
      this.windowSize = 0;
      this.connectedDSs = connectedDSs;
      this.connectedDSNumber = connectedDSs.size();
      this.sslEncryption = false;
      this.degradedStatusThreshold = -1;
      this.serverState = new ServerState();
    }

    /**
     * Get the server state.
     * @return The server state
     */
    public ServerState getServerState()
    {
      return serverState;
    }

    /**
     * Get the group id.
     * @return The group id
     */
    public byte getGroupId()
    {
      return rsInfo.getGroupId();
    }

    /**
     * Get the server protocol version.
     * @return the protocolVersion
     */
    public short getProtocolVersion()
    {
      return protocolVersion;
    }

    /**
     * Get the generation id.
     * @return the generationId
     */
    public long getGenerationId()
    {
      return rsInfo.getGenerationId();
    }

    /**
     * Get the server id.
     * @return the serverId
     */
    public int getServerId()
    {
      return rsInfo.getId();
    }

    /**
     * Get the server URL.
     * @return the serverURL
     */
    public String getServerURL()
    {
      return rsInfo.getServerUrl();
    }

    /**
     * Get the base DN.
     *
     * @return the base DN
     */
    public DN getBaseDN()
    {
      return baseDN;
    }

    /**
     * Get the window size.
     * @return the windowSize
     */
    public int getWindowSize()
    {
      return windowSize;
    }

    /**
     * Get the ssl encryption.
     * @return the sslEncryption
     */
    public boolean isSslEncryption()
    {
      return sslEncryption;
    }

    /**
     * Get the degraded status threshold.
     * @return the degradedStatusThreshold
     */
    public int getDegradedStatusThreshold()
    {
      return degradedStatusThreshold;
    }

    /**
     * Get the weight.
     * @return the weight. Null if this object is a wrapper for
     * a ReplServerStartMsg.
     */
    public int getWeight()
    {
      return rsInfo.getWeight();
    }

    /**
     * Get the connected DS number.
     * @return the connectedDSNumber. Null if this object is a wrapper for
     * a ReplServerStartMsg.
     */
    public int getConnectedDSNumber()
    {
      return connectedDSNumber;
    }

    /**
     * Converts the object to a RSInfo object.
     * @return The RSInfo object matching this object.
     */
    RSInfo toRSInfo()
    {
      return rsInfo;
    }

    /**
     * Updates replication server info with the passed RSInfo internal values
     * and the passed connected DSs.
     * @param rsInfo The RSinfo to use for the update
     * @param connectedDSs The new connected DSs
     */
    private void update(RSInfo rsInfo, Set<Integer> connectedDSs)
    {
      this.rsInfo = new RSInfo(this.rsInfo.getId(), this.rsInfo.getServerUrl(),
          rsInfo.getGenerationId(), rsInfo.getGroupId(), rsInfo.getWeight());
      this.connectedDSs = connectedDSs;
      this.connectedDSNumber = connectedDSs.size();
    }

    private void setServerURL(String newServerURL)
    {
      rsInfo = new RSInfo(rsInfo.getId(), newServerURL,
          rsInfo.getGenerationId(), rsInfo.getGroupId(), rsInfo.getWeight());
    }

    /**
     * Updates replication server info with the passed server state.
     * @param serverState The ServerState to use for the update
     */
    private void update(ServerState serverState)
    {
      this.serverState.update(serverState);
    }

    /**
     * Get the getConnectedDSs.
     * @return the getConnectedDSs
     */
    public Set<Integer> getConnectedDSs()
    {
      return connectedDSs;
    }

    /**
     * Gets the locally configured status for this RS.
     * @return the locallyConfigured
     */
    public boolean isLocallyConfigured()
    {
      return locallyConfigured;
    }

    /**
     * Sets the locally configured status for this RS.
     * @param locallyConfigured the locallyConfigured to set
     */
    public void setLocallyConfigured(boolean locallyConfigured)
    {
      this.locallyConfigured = locallyConfigured;
    }

    /**
     * Returns a string representation of this object.
     * @return A string representation of this object.
     */
    @Override
    public String toString()
    {
      return "ReplServerInfo Url:" + getServerURL()
          + " ServerId:" + getServerId()
          + " GroupId:" + getGroupId()
          + " connectedDSs:" + connectedDSs;
    }
  }

  private static final class DiscoveryProbe
  {
    private final String url;
    private final Socket socket = new Socket();
    private final long deadline;
    private volatile boolean started;
    private volatile boolean awaitingStartReply;
    private volatile boolean cancelled;
    private ConnectedRS result;
    private LocalizableMessage failure;
    private boolean collected;

    private DiscoveryProbe(String url, long deadline)
    {
      this.url = url;
      this.deadline = deadline;
    }

    private int remainingTimeoutMillis() throws SocketTimeoutException
    {
      final long remaining = deadline - System.nanoTime();
      if (remaining <= 0)
      {
        throw new SocketTimeoutException("Replication server discovery deadline expired");
      }
      return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
    }
  }

  private static long preferredServerProbeDeadline()
  {
    final int timeoutMillis = MultimasterReplication.getConnectionTimeoutMS();
    return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis == 0
        ? DEFAULT_DISCOVERY_TIMEOUT_MILLIS : Math.min(timeoutMillis, DEFAULT_DISCOVERY_TIMEOUT_MILLIS));
  }

  /** Probes the former preferred RS while the replacement session remains available for replication. */
  private final class PreferredServerRetry implements Runnable
  {
    private final ReplicationServerInfo preferred;
    private final ConnectedRS fallback;
    private final long deadline;
    @GuardedBy("startStopLock")
    private DiscoveryProbe probe;
    @GuardedBy("startStopLock")
    private ScheduledFuture<?> expiry;
    @GuardedBy("startStopLock")
    private boolean ready;

    private PreferredServerRetry(ReplicationServerInfo preferred, ConnectedRS fallback)
    {
      this.preferred = preferred;
      this.fallback = fallback;
      deadline = preferredServerProbeDeadline();
    }

    @Override
    public void run()
    {
      try
      {
        while (true)
        {
          final DiscoveryProbe attempt;
          synchronized (startStopLock)
          {
            if (!isCurrent() || deadline - System.nanoTime() <= 0)
            {
              return;
            }
            attempt = new DiscoveryProbe(preferred.getServerURL(), deadline);
            probe = attempt;
          }
          final ReplicationServerInfo reply =
              performPhaseOneHandshake(attempt.url, false, false, attempt.socket, attempt).rsInfo;
          if (hasCompatibleGeneration(reply) && reply.getGroupId() == getGroupId()
              && reply.getServerId() == preferred.getServerId())
          {
            synchronized (startStopLock)
            {
              if (!isCurrent() || deadline - System.nanoTime() <= 0)
              {
                return;
              }
              ready = true;
              expiry.cancel(false);
            }
            // The receiver owns planned switching. Wake it even if the fallback sends no periodic monitor.
            // The DS writes synchronously, so send outside the broker locks.
            fallback.session.publish(new MonitorRequestMsg(getServerId(), fallback.getServerId()));
            return;
          }
          TimeUnit.NANOSECONDS.sleep(PREFERRED_SERVER_RETRY_DELAY_NANOS);
        }
      }
      catch (IOException e)
      {
        logger.traceException(e);
      }
      catch (InterruptedException e)
      {
        Thread.currentThread().interrupt();
      }
      finally
      {
        synchronized (startStopLock)
        {
          if (preferredServerRetry == this && !ready)
          {
            cancelPreferredServerRetry();
          }
        }
      }
    }

    @GuardedBy("startStopLock")
    private boolean isCurrent()
    {
      return preferredServerRetry == this && connectedRS.get() == fallback && canRetryFailover()
          && preferred.getGroupId() == getGroupId() && getReplicationServerUrls().contains(preferred.getServerURL());
    }
  }

  @GuardedBy("startStopLock")
  private void startPreferredServerRetry(ReplicationServerInfo preferred, ConnectedRS fallback)
  {
    final PreferredServerRetry retry = new PreferredServerRetry(preferred, fallback);
    preferredServerRetry = retry;
    try
    {
      retry.expiry = DirectoryServer.getInstance().getServerContext().getCronExecutorService().schedule(() -> {
        synchronized (startStopLock)
        {
          if (preferredServerRetry == retry && !retry.ready)
          {
            cancelPreferredServerRetry();
          }
        }
      }, Math.max(0, retry.deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      discoveryExecutor.execute(retry);
    }
    catch (RejectedExecutionException e)
    {
      // Shutdown can stop the scheduler before the replication domains are stopped.
      cancelPreferredServerRetry();
    }
  }

  @GuardedBy("startStopLock")
  private void cancelPreferredServerRetry()
  {
    final PreferredServerRetry retry = preferredServerRetry;
    preferredServerRetry = null;
    if (retry != null)
    {
      if (retry.expiry != null)
      {
        retry.expiry.cancel(false);
      }
      if (retry.probe != null)
      {
        close(retry.probe.socket);
      }
    }
  }

  private String takePreferredServerRetry(Session session)
  {
    synchronized (startStopLock)
    {
      final PreferredServerRetry retry = preferredServerRetry;
      if (retry != null && retry.ready && retry.fallback.session == session && retry.isCurrent())
      {
        cancelPreferredServerRetry();
        return retry.fallback.rsInfo.getServerURL();
      }
      return null;
    }
  }

  /** A batch of staggered probes with one deadline across discovery and any continuation. */
  private final class DiscoveryRound implements AutoCloseable
  {
    private final int connectionTimeout = MultimasterReplication.getConnectionTimeoutMS();
    private final long discoveryDeadline;
    private final ExecutorCompletionService<DiscoveryProbe> completions = new ExecutorCompletionService<>(
        discoveryExecutor);
    private final List<DiscoveryProbe> probes = new ArrayList<>();
    private final int firstProbe;
    private long nextProbeAt = System.nanoTime();
    private int submitted;
    private int inFlight;
    private boolean discoveryTimedOut;
    private boolean closed;
    private ScheduledFuture<?> expiry;

    private DiscoveryRound()
    {
      final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
          connectionTimeout == 0 ? DEFAULT_DISCOVERY_TIMEOUT_MILLIS : connectionTimeout);
      final StopInProgress stop = stopping;
      discoveryDeadline = stop != null && stop.bounded && stop.writeDeadline - deadline < 0
          ? stop.writeDeadline : deadline;
      for (String url : getReplicationServerUrls())
      {
        probes.add(new DiscoveryProbe(url, discoveryDeadline));
      }
      firstProbe = probes.isEmpty() ? 0 : nextDiscoveryProbe % probes.size();
    }

    private void collect(Map<Integer, ReplicationServerInfo> rsInfos, boolean useReplyGrace)
    {
      if (closed)
      {
        return;
      }
      long deadline = discoveryDeadline;
      try
      {
        while (inFlight > 0 || submitted < probes.size())
        {
          final long now = System.nanoTime();
          final long remaining = Math.max(0, deadline - now);
          final boolean canSubmit = submitted < probes.size() && inFlight < MAX_DISCOVERY_PROBES;
          final long untilNextProbe = Math.max(0, nextProbeAt - now);
          if (canSubmit && untilNextProbe == 0 && remaining > 0)
          {
            final DiscoveryProbe probe = probes.get((firstProbe + submitted) % probes.size());
            completions.submit(() -> {
              if (!probe.cancelled && probe.deadline - System.nanoTime() > 0)
              {
                probe.started = true;
                probe.result = performPhaseOneHandshake(probe.url, false, false, probe.socket, probe);
              }
              return probe;
            });
            submitted++;
            inFlight++;
            nextProbeAt = now + DISCOVERY_PROBE_DELAY_NANOS;
            continue;
          }

          final long wait = canSubmit ? Math.min(remaining, untilNextProbe) : remaining;
          final Future<DiscoveryProbe> next = completions.poll(wait, TimeUnit.NANOSECONDS);
          if (next == null)
          {
            if (deadline - System.nanoTime() <= 0)
            {
              break;
            }
            continue;
          }
          inFlight--;
          final DiscoveryProbe probe = next.get();
          nextProbeAt = System.nanoTime();
          if (probe.result == null)
          {
            continue;
          }
          probe.collected = true;
          final ReplicationServerInfo info = probe.result.rsInfo;
          if (useReplyGrace && hasCompatibleGeneration(info) && info.getGroupId() == getGroupId())
          {
            final long graceDeadline = System.nanoTime() + DISCOVERY_REPLY_GRACE_NANOS;
            if (graceDeadline - deadline < 0)
            {
              deadline = graceDeadline;
            }
          }
        }
      }
      catch (InterruptedException e)
      {
        Thread.currentThread().interrupt();
      }
      catch (ExecutionException e)
      {
        logger.traceException(e);
      }
      discoveryTimedOut |= deadline == discoveryDeadline && System.nanoTime() - deadline >= 0;

      // Retain the configured order even if replies arrive out of order.
      for (DiscoveryProbe probe : probes)
      {
        if (probe.collected && probe.result.rsInfo != null)
        {
          final ReplicationServerInfo info = probe.result.rsInfo;
          rsInfos.put(info.getServerId(), info);
        }
      }
    }

    private String timedOutServer(String previousRS)
    {
      // With no session timeout, retry a silent server through discovery so other candidates still get a turn.
      if (connectionTimeout == 0)
      {
        return null;
      }
      String timedOutRS = null;
      for (DiscoveryProbe probe : probes)
      {
        final boolean timedOut = probe.collected
            ? probe.result == ConnectedRS.START_REPLY_TIMED_OUT || probe.cancelled && probe.awaitingStartReply
            : probe.awaitingStartReply;
        if (timedOut && (timedOutRS == null || timedOutRS.equals(previousRS)))
        {
          timedOutRS = probe.url;
        }
      }
      return timedOutRS;
    }

    /** Keep the discovery deadline even while the elected session has its own timeout. */
    private void expirePendingProbesAtDeadline()
    {
      if (inFlight > 0)
      {
        try
        {
          expiry = DirectoryServer.getInstance().getServerContext().getCronExecutorService().schedule(
              this::closeProbeSockets, Math.max(0, discoveryDeadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        }
        catch (RejectedExecutionException e)
        {
          // Server shutdown stops the scheduler before it finalizes replication.
          close();
        }
      }
    }

    private void closeProbeSockets()
    {
      for (DiscoveryProbe probe : probes)
      {
        probe.cancelled = true;
        StaticUtils.close(probe.socket);
      }
    }

    @Override
    public void close()
    {
      if (closed)
      {
        return;
      }
      closed = true;
      if (expiry != null)
      {
        expiry.cancel(false);
      }
      // Discovery runs under connectPhaseLock, so this queue contains only this batch.
      // Closing the sockets also unblocks TLS and protocol reads in the running probes.
      discoveryExecutor.getQueue().clear();
      closeProbeSockets();
      if (submitted < probes.size())
      {
        nextDiscoveryProbe = (firstProbe + submitted) % probes.size();
      }
      else if (discoveryTimedOut && probes.size() > MAX_DISCOVERY_PROBES)
      {
        // A probe submitted just before the deadline may have had almost no time to answer.
        nextDiscoveryProbe = (firstProbe + MAX_DISCOVERY_PROBES) % probes.size();
      }
      else
      {
        nextDiscoveryProbe = 0;
      }

      for (DiscoveryProbe probe : probes)
      {
        if (probe.collected && probe.failure != null)
        {
          logPhaseOneHandshakeFailure(probe.failure, false, false);
        }
        else if (!probe.collected && probe.started && discoveryTimedOut)
        {
          logPhaseOneHandshakeFailure(WARN_TIMEOUT_CONNECTING_TO_RS.get(getServerId(), probe.url, getBaseDN()),
              false, false);
        }
      }
    }
  }

  /**
   * Connect to a ReplicationServer.
   *
   * Handshake sequences between a DS and a RS is divided into 2 logical
   * consecutive phases (phase 1 and phase 2). DS always initiates connection
   * and always sends first message:
   *
   * DS<->RS:
   * -------
   *
   * phase 1:
   * DS --- ServerStartMsg ---> RS
   * DS <--- ReplServerStartDSMsg --- RS
   * phase 2:
   * DS --- StartSessionMsg ---> RS
   * DS <--- TopologyMsg --- RS
   *
   * Before performing a full handshake sequence, DS searches for best suitable
   * RS by making only phase 1 handshake to every RS he knows then closing
   * connection. This allows to gather information on available RSs and then
   * decide with which RS the full handshake (phase 1 then phase 2) will be
   * finally performed.
   *
   * @param previousRS the RS whose established session just ended, or null outside the first failover attempt
   * @param planned whether monitoring initiated the switch from that session
   * @param fallbackURL the RS to restore after a failed preferred-server handover, or null for ordinary elections
   * @throws NumberFormatException address was invalid
   */
  @GuardedBy("startStopLock")
  private void connectAsDataServer(String previousRS, boolean planned, String fallbackURL)
  {
    /*
     * If a first connect or a connection failure occur, we go through here.
     * force status machine to NOT_CONNECTED_STATUS so that monitoring can see
     * that we are not connected.
     */
    domain.toNotConnectedStatus();

    /* Stop any existing heartbeat monitor and changeTime publisher from a previous session. */
    stopRSHeartBeatMonitoring();
    stopChangeTimeHeartBeatPublishing();
    mustRunBestServerCheckingAlgorithm = 0;

    synchronized (connectPhaseLock)
    {
      final int serverId = getServerId();
      final DN baseDN = getBaseDN();

      /*
       * Connect to each replication server and get their ServerState then find
       * out which one is the best to connect to.
       */
      if (logger.isTraceEnabled())
      {
        debugInfo("phase 1 : will perform PhaseOneH with each RS in order to elect the preferred one");
      }

      final Map<Integer, ReplicationServerInfo> rsInfos = new ConcurrentSkipListMap<>();
      try (DiscoveryRound discovery = new DiscoveryRound())
      {
        // The former RS can still answer a planned switch. Give alternatives the full budget while running.
        discovery.collect(rsInfos, !planned || stopping != null);
        if (Thread.currentThread().isInterrupted())
        {
          return;
        }
        computeNewTopology(toRSInfos(rsInfos));

        final boolean canRetry = previousRS != null && canRetryFailover();
        final boolean hasReplies = !rsInfos.isEmpty();
        String electedURL = null;
        if (fallbackURL != null && previousRS == null && rsInfos.values().stream()
            .anyMatch(info -> fallbackURL.equals(info.getServerURL()) && hasCompatibleGeneration(info)))
        {
          // A previous round failed to restore this session. Give it first choice as soon as it answers.
          electedURL = fallbackURL;
        }
        else if (hasReplies)
        {
          final RSEvaluations evals = computeBestReplicationServer(true, -1, state,
              rsInfos, serverId, getGroupId(), getGenerationID());
          if (logger.isTraceEnabled())
          {
            debugInfo("phase 2 : will perform PhaseOneH with the preferred RS=" + evals.getBestRS());
          }
          electedURL = evals.getBestRS().getServerURL();
        }
        else if (canRetry)
        {
          // A live RS can miss one start reply under load. Use the retry to establish the
          // actual session before declaring isolation and rejecting LDAP writes.
          electedURL = discovery.timedOutServer(previousRS);
        }

        if (fallbackURL != null)
        {
          discovery.close();
          connectAfterPreferredRetry(electedURL, fallbackURL, rsInfos);
        }
        else if (electedURL == null)
        {
          setConnectedRS(ConnectedRS.noConnectedRS());
        }
        else
        {
          connectToElectedServer(discovery, rsInfos, electedURL, previousRS, canRetry && hasReplies);
        }
      }

      // connectedRS has been updated by calls above, reload it
      final ConnectedRS rs = connectedRS.get();
      if (rs.isConnected())
      {
        final ReplicationServerInfo preferred = preferredServerAwaitingConnection;
        preferredServerAwaitingConnection = null;
        if (preferred != null && rs.getGroupId() != getGroupId() && canRetryFailover())
        {
          startPreferredServerRetry(preferred, rs);
        }
        connectPhaseLock.notifyAll();

        final long rsGenId = rs.rsInfo.getGenerationId();
        final int rsServerId = rs.rsInfo.getServerId();
        if (rsGenId == getGenerationID() || rsGenId == -1)
        {
          logger.info(NOTE_NOW_FOUND_SAME_GENERATION_CHANGELOG, serverId, rsServerId, baseDN,
              rs.replicationServer, getGenerationID());
        }
        else
        {
          logger.warn(WARN_NOW_FOUND_BAD_GENERATION_CHANGELOG, serverId, rsServerId, baseDN,
              rs.replicationServer, getGenerationID(), rsGenId);
        }
      }
      else if (!Thread.currentThread().isInterrupted())
      {
         // This server could not find any replicationServer.
         // It's going to start in degraded mode. Log a message.
        if (!connectionError)
        {
          connectionError = true;
          connectPhaseLock.notifyAll();

          if (!rsInfos.isEmpty())
          {
            logger.warn(WARN_COULD_NOT_FIND_CHANGELOG, serverId, baseDN,
                Utils.joinAsString(", ", rsInfos.keySet()));
          }
          else
          {
            logger.warn(WARN_NO_AVAILABLE_CHANGELOGS, serverId, baseDN);
          }
        }
      }
    }
  }

  private void connectToElectedServer(DiscoveryRound discovery, Map<Integer, ReplicationServerInfo> rsInfos,
      String electedURL, String previousRS, boolean canRetry)
  {
    if (canRetry)
    {
      discovery.expirePendingProbesAtDeadline();
    }
    else
    {
      discovery.close();
    }
    ConnectedRS electedRS = performPhaseOneHandshake(electedURL, true, canRetry);
    if (electedRS.rsInfo == null && canRetry && canRetryFailover())
    {
      electedRS = retryElectedConnection(discovery, rsInfos, electedURL, previousRS, electedRS);
    }
    discovery.close();

    final StopInProgress stop = stopping;
    if (electedRS.rsInfo != null)
    {
      finishElectedConnection(electedRS, rsInfos);
    }
    else if (stop != null && electedURL.equals(previousRS) && !Thread.currentThread().isInterrupted())
    {
      connectToReplacementForStop(stop, previousRS, rsInfos);
    }
  }

  private ConnectedRS retryElectedConnection(DiscoveryRound discovery, Map<Integer, ReplicationServerInfo> rsInfos,
      String electedURL, String previousRS, ConnectedRS failure)
  {
    if (failure == ConnectedRS.START_REPLY_TIMED_OUT)
    {
      discovery.close();
      return performPhaseOneHandshake(electedURL, true, false);
    }
    final boolean electedFormerRS = electedURL.equals(previousRS);
    if (!electedFormerRS && failure != ConnectedRS.CONNECTION_REFUSED)
    {
      return failure;
    }

    ReplicationServerInfo responder = selectDiscoveryResponder(rsInfos, electedURL);
    if (responder == null)
    {
      // Keep listening for candidates still within the original discovery budget.
      discovery.collect(rsInfos, true);
      if (Thread.currentThread().isInterrupted())
      {
        return failure;
      }
      computeNewTopology(toRSInfos(rsInfos));
      responder = selectDiscoveryResponder(rsInfos, electedURL);
    }
    final String timedOutRS = electedFormerRS && responder == null ? discovery.timedOutServer(previousRS) : null;
    discovery.close();

    if (!canRetryFailover())
    {
      return failure;
    }
    if (responder != null)
    {
      return connectToDiscoveryResponder(responder);
    }
    if (timedOutRS != null && !electedURL.equals(timedOutRS))
    {
      // The other RS can still accept a session after missing its discovery reply.
      return performPhaseOneHandshake(timedOutRS, true, false);
    }
    return failure;
  }

  private boolean canRetryFailover()
  {
    return pendingStopRequests.get() == 0 && stopping == null && !permanentlyStopped;
  }

  private void connectAfterPreferredRetry(String electedURL, String fallbackURL,
      Map<Integer, ReplicationServerInfo> rsInfos)
  {
    // A stop may need this connection for the offline marker. Go straight back to the working RS.
    final String firstURL = electedURL != null && canRetryFailover() ? electedURL : fallbackURL;
    if (connectWithHandshakeDeadline(firstURL, rsInfos))
    {
      return;
    }

    // The failed election may have taken the only working session away. Restore that RS before another election.
    if (!fallbackURL.equals(firstURL) && connectWithHandshakeDeadline(fallbackURL, rsInfos))
    {
      return;
    }

    final ReplicationServerInfo alternative = selectDiscoveryResponder(rsInfos, firstURL, fallbackURL);
    if (alternative != null)
    {
      connectWithHandshakeDeadline(alternative.getServerURL(), rsInfos);
    }
  }

  /** Bounds both handshake phases, including writes, while an optional switch restores a working session. */
  private boolean connectWithHandshakeDeadline(String url, Map<Integer, ReplicationServerInfo> rsInfos)
  {
    if (gaveUpForTheStop() || permanentlyStopped || !getReplicationServerUrls().contains(url))
    {
      return false;
    }
    final int timeoutMillis = MultimasterReplication.getConnectionTimeoutMS();
    final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
        timeoutMillis == 0 ? DEFAULT_DISCOVERY_TIMEOUT_MILLIS : timeoutMillis);
    final StopInProgress stop = stopping;
    final DiscoveryProbe attempt = new DiscoveryProbe(url,
        stop != null && stop.bounded && stop.writeDeadline - deadline < 0 ? stop.writeDeadline : deadline);
    final AtomicBoolean socketPending = new AtomicBoolean(true);
    final DirectoryThread watchdog = startSwitchWatchdog(attempt.deadline, "handshake", () -> {
      if (socketPending.compareAndSet(true, false))
      {
        close(attempt.socket);
      }
    });

    boolean connected = false;
    try
    {
      final ConnectedRS electedRS = performPhaseOneHandshake(url, true, false, attempt.socket, attempt);
      if (electedRS.rsInfo != null && !gaveUpForTheStop() && !permanentlyStopped)
      {
        finishElectedConnection(electedRS, rsInfos, attempt, socketPending);
        connected = connectedRS.get() == electedRS;
      }
      else if (attempt.failure != null)
      {
        logPhaseOneHandshakeFailure(attempt.failure, true, false);
      }
      return connected;
    }
    finally
    {
      watchdog.interrupt();
      if (!connected)
      {
        close(attempt.socket);
      }
    }
  }

  /** Opens the selected RS session using the fresh state returned by its start reply. */
  private void finishElectedConnection(ConnectedRS electedRS, Map<Integer, ReplicationServerInfo> rsInfos)
  {
    finishElectedConnection(electedRS, rsInfos, null, null);
  }

  private void finishElectedConnection(ConnectedRS electedRS, Map<Integer, ReplicationServerInfo> rsInfos,
      DiscoveryProbe attempt, AtomicBoolean socketPending)
  {
    final ReplicationServerInfo info = electedRS.rsInfo;
    rsInfos.put(info.getServerId(), info);
    final ServerStatus status = computeInitialServerStatus(info.getGenerationId(), info.getServerState(),
        info.getDegradedStatusThreshold(), getGenerationID());
    final TopologyMsg topologyMsg = performPhaseTwoHandshake(electedRS, status, attempt, socketPending);
    if (topologyMsg != null)
    {
      connectToReplicationServer(electedRS, status, topologyMsg);
    }
  }

  /** Selects a compatible discovery responder that has not already been tried. */
  private ReplicationServerInfo selectDiscoveryResponder(Map<Integer, ReplicationServerInfo> rsInfos, String... triedURLs)
  {
    final List<String> tried = List.of(triedURLs);
    final Map<Integer, ReplicationServerInfo> candidates = new TreeMap<>(rsInfos);
    candidates.values().removeIf(info -> tried.contains(info.getServerURL()) || !hasCompatibleGeneration(info));
    if (candidates.isEmpty())
    {
      return null;
    }
    return computeBestReplicationServer(true, -1, state, candidates, getServerId(), getGroupId(),
        getGenerationID()).getBestRS();
  }

  private ConnectedRS connectToDiscoveryResponder(ReplicationServerInfo responder)
  {
    final String url = responder.getServerURL();
    ConnectedRS replacement = performPhaseOneHandshake(url, true, true);
    if (replacement == ConnectedRS.START_REPLY_TIMED_OUT && canRetryFailover())
    {
      replacement = performPhaseOneHandshake(url, true, false);
    }
    // The generation may have changed since discovery.
    if (replacement.rsInfo != null && !hasCompatibleGeneration(replacement.rsInfo))
    {
      close(replacement.session);
      return ConnectedRS.noConnectedRS();
    }
    return replacement;
  }

  /** Tries one discovery responder when the former RS can no longer take the offline marker. */
  private void connectToReplacementForStop(StopInProgress stop, String formerURL,
      Map<Integer, ReplicationServerInfo> rsInfos)
  {
    final ReplicationServerInfo responder = selectDiscoveryResponder(rsInfos, formerURL);
    if (responder == null)
    {
      return;
    }

    final Socket socket = new Socket();
    synchronized (stop)
    {
      if (stop.gaveUp || stop.ended || permanentlyStopped
          || stop.bounded && System.nanoTime() - stop.writeDeadline >= 0)
      {
        close(socket);
        return;
      }
      stop.replacementSocket = socket;
    }

    boolean connected = false;
    try
    {
      final ConnectedRS replacement = performPhaseOneHandshake(responder.getServerURL(), true, false, socket);
      // A reset between discovery and the new start reply can change the RS generation.
      if (hasCompatibleGeneration(replacement.rsInfo) && !stop.gaveUp)
      {
        finishElectedConnection(replacement, rsInfos);
        connected = connectedRS.get() == replacement;
      }
    }
    finally
    {
      synchronized (stop)
      {
        stop.replacementSocket = null;
      }
      if (!connected)
      {
        close(socket);
      }
    }
  }

  private boolean hasCompatibleGeneration(ReplicationServerInfo info)
  {
    return info != null && (info.getGenerationId() == -1 || info.getGenerationId() == getGenerationID());
  }

  private void computeNewTopology(List<RSInfo> newRSInfos)
  {
    final int rsServerId = getRsServerId();

    Topology oldTopo;
    Topology newTopo;
    do
    {
      oldTopo = topology.get();
      newTopo = new Topology(oldTopo.replicaInfos, newRSInfos, getServerId(),
          rsServerId, getReplicationServerUrls(), oldTopo.rsInfos);
    }
    while (!topology.compareAndSet(oldTopo, newTopo));

    if (logger.isTraceEnabled())
    {
      debugInfo(topologyChange(rsServerId, oldTopo, newTopo));
    }
  }

  private StringBuilder topologyChange(int rsServerId, Topology oldTopo,
      Topology newTopo)
  {
    final StringBuilder sb = new StringBuilder();
    sb.append("rsServerId=").append(rsServerId);
    if (newTopo.equals(oldTopo))
    {
      sb.append(", unchangedTopology=").append(newTopo);
    }
    else
    {
      sb.append(", oldTopology=").append(oldTopo);
      sb.append(", newTopology=").append(newTopo);
    }
    return sb;
  }

  /**
   * Connects to a replication server.
   *
   * @param rs
   *          the Replication Server to connect to
   * @param initStatus
   *          The status to enter the state machine with
   * @param topologyMsg
   *          the message containing the topology information
   */
  private void connectToReplicationServer(ConnectedRS rs,
      ServerStatus initStatus, TopologyMsg topologyMsg)
  {
    final DN baseDN = getBaseDN();
    final ReplicationServerInfo rsInfo = rs.rsInfo;

    boolean connectCompleted = false;
    try
    {
      maxSendWindow = rsInfo.getWindowSize();

      receiveTopo(topologyMsg, rs.getServerId());

      /*
      Log a message to let the administrator know that the failure was resolved.
      Wake up all the thread that were waiting on the window
      on the previous connection.
      */
      connectionError = false;
      if (sendWindow != null)
      {
        /*
         * Fix (hack) for OPENDJ-401: we want to ensure that no threads holding
         * this semaphore will get blocked when they acquire it. However, we
         * also need to make sure that we don't overflow the semaphore by
         * releasing too many permits.
         */
        final int MAX_PERMITS = Integer.MAX_VALUE >>> 2;
        if (sendWindow.availablePermits() < MAX_PERMITS)
        {
          /*
           * At least 2^29 acquisitions would need to occur for this to be
           * insufficient. In addition, at least 2^30 releases would need to
           * occur for this to potentially overflow. Hopefully this is unlikely
           * to happen.
           */
          sendWindow.release(MAX_PERMITS);
        }
      }
      sendWindow = new Semaphore(maxSendWindow);

      domain.sessionInitiated(initStatus, rsInfo.getServerState());

      final byte groupId = getGroupId();
      if (rs.getGroupId() != groupId)
      {
        /*
        Connected to replication server with wrong group id:
        warn user and start heartbeat monitor to recover when a server
        with the right group id shows up.
        */
        logger.warn(WARN_CONNECTED_TO_SERVER_WITH_WRONG_GROUP_ID,
            groupId, rs.getServerId(), rsInfo.getServerURL(), rs.getGroupId(), baseDN, getServerId());
      }
      startRSHeartBeatMonitoring(rs);
      if (rsInfo.getProtocolVersion() >=
        ProtocolVersion.REPLICATION_PROTOCOL_V3)
      {
        startChangeTimeHeartBeatPublishing(rs);
      }
      connectCompleted = true;
    }
    catch (Exception e)
    {
      logger.error(ERR_COMPUTING_FAKE_OPS, baseDN, rsInfo.getServerURL(),
          e.getLocalizedMessage() + " " + stackTraceToSingleLineString(e));
    }
    finally
    {
      if (!connectCompleted)
      {
        setConnectedRS(ConnectedRS.noConnectedRS());
      }
    }
  }

  /**
   * Determines the status we are starting with according to our state and the
   * RS state.
   *
   * @param rsGenId The generation id of the RS
   * @param rsState The server state of the RS
   * @param degradedStatusThreshold The degraded status threshold of the RS
   * @param dsGenId The local generation id
   * @return The initial status
   */
  private ServerStatus computeInitialServerStatus(long rsGenId,
    ServerState rsState, int degradedStatusThreshold, long dsGenId)
  {
    if (rsGenId == -1)
    {
      // RS has no generation id
      return ServerStatus.NORMAL_STATUS;
    }
    else if (rsGenId != dsGenId)
    {
      // DS and RS do not have same generation id
      return ServerStatus.BAD_GEN_ID_STATUS;
    }
    else
    {
      /*
      DS and RS have same generation id

      Determine if we are late or not to replay changes. RS uses a
      threshold value for pending changes to be replayed by a DS to
      determine if the DS is in normal status or in degraded status.
      Let's compare the local and remote server state using  this threshold
      value to determine if we are late or not
      */

      int nChanges = ServerState.diffChanges(rsState, state);
      if (logger.isTraceEnabled())
      {
        debugInfo("computed " + nChanges + " changes late.");
      }

      /*
      Check status to know if it is relevant to change the status. Do not
      take RSD lock to test. If we attempt to change the status whereas
      we are in a status that do not allows that, this will be noticed by
      the changeStatusFromStatusAnalyzer method. This allows to take the
      lock roughly only when needed versus every sleep time timeout.
      */
      if (degradedStatusThreshold > 0 && nChanges >= degradedStatusThreshold)
      {
        return ServerStatus.DEGRADED_STATUS;
      }
      // degradedStatusThreshold value of '0' means no degrading system used
      // (no threshold): force normal status
      return ServerStatus.NORMAL_STATUS;
    }
  }

  /**
   * Connect to the provided server performing the first phase handshake (start
   * messages exchange) and return the reply message from the replication
   * server, wrapped in a ReplicationServerInfo object.
   *
   * @param serverURL
   *          Server to connect to.
   * @param keepSession
   *          Do we keep session opened or not after handshake. Use true if want
   *          to perform handshake phase 2 with the same session and keep the
   *          session to create as the current one.
   * @param retryStartTimeout whether a start reply timeout on this attempt can be retried
   * @return The result of the handshake, including whether the start reply timed out
   */
  private ConnectedRS performPhaseOneHandshake(String serverURL, boolean keepSession, boolean retryStartTimeout)
  {
    return performPhaseOneHandshake(serverURL, keepSession, retryStartTimeout, new Socket());
  }

  private ConnectedRS performPhaseOneHandshake(String serverURL, boolean keepSession, boolean retryStartTimeout,
      Socket socket)
  {
    return performPhaseOneHandshake(serverURL, keepSession, retryStartTimeout, socket, null);
  }

  private ConnectedRS performPhaseOneHandshake(String serverURL, boolean keepSession, boolean retryStartTimeout,
      Socket socket, DiscoveryProbe probe)
  {
    Session newSession = null;
    boolean hasConnected = false;
    ConnectedRS failure = ConnectedRS.noConnectedRS();
    boolean waitingForStartReply = false;
    boolean startReplyTimedOut = false;
    LocalizableMessage errorMessage = null;

    try
    {
      // Open a socket connection to the next candidate.
      socket.setReuseAddress(true);
      socket.setReceiveBufferSize(1000000);
      socket.setTcpNoDelay(true);
      if (config.getSourceAddress() != null)
      {
        InetSocketAddress local = new InetSocketAddress(config.getSourceAddress(), 0);
        socket.bind(local);
      }
      final int timeoutMS = MultimasterReplication.getConnectionTimeoutMS();
      socket.connect(HostPort.valueOf(serverURL).toInetSocketAddress(),
          probe != null ? probe.remainingTimeoutMillis() : timeoutMS);
      if (isSelfConnection(socket))
      {
        // While the RS is down, the kernel may pick the RS port as the local
        // port of this reconnecting socket (TCP simultaneous open),
        // "connecting" it to itself. Keeping such a socket open would hold
        // the RS port and prevent the RS from binding it on restart.
        throw new ConnectException("Connection to " + serverURL
            + " is a TCP self-connect, no replication server is listening");
      }
      newSession = replSessionSecurity.createClientSession(socket,
          probe != null ? probe.remainingTimeoutMillis() : timeoutMS, "DS", getServerId(), getBaseDN());
      boolean isSslEncryption = replSessionSecurity.isSslEncryption();

      // Send our ServerStartMsg.
      final HostPort hp = new HostPort(
          socket.getLocalAddress().getHostName(), socket.getLocalPort());
      final String url = hp.toString();
      final int receiveWindowSize = config.getWindowSize();
      final StartMsg serverStartMsg = new ServerStartMsg(getServerId(), url, getBaseDN(),
          receiveWindowSize, config.getHeartbeatInterval(), state,
          getGenerationID(), isSslEncryption, getGroupId());
      newSession.publish(serverStartMsg);

      // Read the ReplServerStartMsg or ReplServerStartDSMsg that should
      // come back.
      waitingForStartReply = true;
      if (probe != null)
      {
        probe.awaitingStartReply = true;
        newSession.setSoTimeout(probe.remainingTimeoutMillis());
      }
      ReplicationMsg msg = newSession.receive();
      waitingForStartReply = false;
      if (probe != null)
      {
        probe.awaitingStartReply = false;
      }
      if (logger.isTraceEnabled())
      {
        debugInfo("RB HANDSHAKE SENT:\n" + serverStartMsg + "\nAND RECEIVED:\n"
            + msg);
      }

      // Wrap received message in a server info object
      final ReplicationServerInfo replServerInfo =
          ReplicationServerInfo.newInstance(msg, serverURL);

      // Sanity check
      final DN repDN = replServerInfo.getBaseDN();
      if (!getBaseDN().equals(repDN))
      {
        errorMessage = ERR_DS_DN_DOES_NOT_MATCH.get(repDN, getBaseDN());
        return keepSession ? setConnectedRS(ConnectedRS.noConnectedRS()) : ConnectedRS.noConnectedRS();
      }

      /*
       * We have sent our own protocol version to the replication server. The
       * replication server will use the same one (or an older one if it is an
       * old replication server).
       */
      newSession.setProtocolVersion(
          getCompatibleVersion(replServerInfo.getProtocolVersion()));

      if (!isSslEncryption)
      {
        newSession.stopEncryption();
      }

      hasConnected = true;

      if (keepSession)
      {
        // cannot store it yet,
        // only store after a successful phase two handshake
        return new ConnectedRS(replServerInfo, newSession, receiveWindowSize);
      }
      return new ConnectedRS(replServerInfo, null, receiveWindowSize);
    }
    catch (ConnectException e)
    {
      logger.traceException(e);
      failure = ConnectedRS.CONNECTION_REFUSED;
      errorMessage = WARN_NO_CHANGELOG_SERVER_LISTENING.get(getServerId(), serverURL, getBaseDN());
    }
    catch (SocketTimeoutException e)
    {
      logger.traceException(e);
      startReplyTimedOut = waitingForStartReply;
      errorMessage = WARN_TIMEOUT_CONNECTING_TO_RS.get(getServerId(), serverURL, getBaseDN());
    }
    catch (Exception e)
    {
      logger.traceException(e);
      /*
       * The whole trace, on one line, for the server this broker is electing, which is
       * what this message carried before it was reported for the others as well; the
       * message alone for a server which was only contacted, whose report is not
       * throttled. An SSLException lands here, is not paced by a connect timeout the way
       * a refused connection is, and collectReplicationServersInfo() reruns over every
       * URL on each reconnection: one bad certificate among several replication servers
       * would otherwise write a full stack trace per flap cycle. The trace of those is in
       * the trace log, which traceException() above wrote it to.
       */
      errorMessage = WARN_EXCEPTION_STARTING_SESSION_PHASE.get(getServerId(), serverURL, getBaseDN(),
          keepSession ? stackTraceToSingleLineString(e) : getExceptionMessage(e));
    }
    finally
    {
      if (!hasConnected || !keepSession)
      {
        close(newSession);
        close(socket);
      }

      if (!hasConnected && errorMessage != null)
      {
        if (probe != null)
        {
          probe.failure = errorMessage;
        }
        else
        {
          logPhaseOneHandshakeFailure(errorMessage, keepSession, startReplyTimedOut && retryStartTimeout);
        }
      }
    }
    if (keepSession)
    {
      setConnectedRS(ConnectedRS.noConnectedRS());
    }
    return startReplyTimedOut ? ConnectedRS.START_REPLY_TIMED_OUT : failure;
  }

  /** Reports failure details until the broker has declared isolation. */
  private void logPhaseOneHandshakeFailure(LocalizableMessage message, boolean keepSession, boolean retrying)
  {
    if (!connectionError)
    {
      if (keepSession && !retrying)
      {
        logger.error(message);
      }
      else
      {
        logger.warn(message);
      }
    }
    logger.trace(message);
  }

  /**
   * Performs the second phase handshake (send StartSessionMsg and receive
   * TopologyMsg messages exchange) and return the reply message from the
   * replication server.
   *
   * @param electedRS Server we are connecting with.
   * @param initStatus The status we are starting with
   * @param attempt the optional handshake deadline
   * @param socketPending whether the watchdog still owns the provisional socket
   * @return The server's topology, or null if the handshake failed.
   */
  private TopologyMsg performPhaseTwoHandshake(ConnectedRS electedRS,
      ServerStatus initStatus, DiscoveryProbe attempt, AtomicBoolean socketPending)
  {
    try
    {
      // Send our StartSessionMsg.
      final StartSessionMsg startSessionMsg;
      startSessionMsg = new StartSessionMsg(
          initStatus,
          domain.getRefUrls(),
          domain.isAssured(),
          domain.getAssuredMode(),
          domain.getAssuredSdLevel());
      startSessionMsg.setEclIncludes(
          domain.getEclIncludes(domain.getServerId()),
          domain.getEclIncludesForDeletes(domain.getServerId()));
      final Session session = electedRS.session;
      if (attempt != null)
      {
        session.setSoTimeout(attempt.remainingTimeoutMillis());
      }
      session.publish(startSessionMsg);

      // Read the TopologyMsg that should come back.
      final TopologyMsg topologyMsg = (TopologyMsg) session.receive();

      if (logger.isTraceEnabled())
      {
        debugInfo("RB HANDSHAKE SENT:\n" + startSessionMsg
            + "\nAND RECEIVED:\n" + topologyMsg);
      }

      // Alright set the timeout to the desired value
      session.setSoTimeout(timeout);
      if (attempt != null && (gaveUpForTheStop() || permanentlyStopped || attempt.deadline - System.nanoTime() <= 0
          || !socketPending.compareAndSet(true, false)))
      {
        close(session);
        return null;
      }
      setConnectedRS(electedRS);
      return topologyMsg;
    }
    catch (Exception e)
    {
      logger.error(WARN_EXCEPTION_STARTING_SESSION_PHASE,
          getServerId(), electedRS.rsInfo.getServerURL(), getBaseDN(), stackTraceToSingleLineString(e));

      close(electedRS.session);
      setConnectedRS(ConnectedRS.noConnectedRS());
      return null;
    }
  }

  /**
   * Class holding evaluation results for electing the best replication server
   * for the local directory server.
   */
  static class RSEvaluations
  {
    private final int localServerId;
    private Map<Integer, ReplicationServerInfo> bestRSs;
    private final Map<Integer, LocalizableMessage> rsEvals = new HashMap<>();

    /**
     * Ctor.
     *
     * @param localServerId
     *          the serverId for the local directory server
     * @param rsInfos
     *          a Map of serverId => {@link ReplicationServerInfo} with all the
     *          candidate replication servers
     */
    RSEvaluations(int localServerId,
        Map<Integer, ReplicationServerInfo> rsInfos)
    {
      this.localServerId = localServerId;
      this.bestRSs = rsInfos;
    }

    private boolean keepBest(LocalEvaluation eval)
    {
      if (eval.hasAcceptedAny())
      {
        bestRSs = eval.getAccepted();
        rsEvals.putAll(eval.getRejected());
        return true;
      }
      return false;
    }

    /**
     * Sets the elected best replication server, rejecting all the other
     * replication servers with the supplied evaluation.
     *
     * @param bestRsId
     *          the serverId of the elected replication server
     * @param rejectedRSsEval
     *          the evaluation for all the rejected replication servers
     */
    private void setBestRS(int bestRsId, LocalizableMessage rejectedRSsEval)
    {
      for (Iterator<Entry<Integer, ReplicationServerInfo>> it =
          this.bestRSs.entrySet().iterator(); it.hasNext();)
      {
        final Entry<Integer, ReplicationServerInfo> entry = it.next();
        final Integer rsId = entry.getKey();
        final ReplicationServerInfo rsInfo = entry.getValue();
        if (rsInfo.getServerId() != bestRsId)
        {
          it.remove();
        }
        rsEvals.put(rsId, rejectedRSsEval);
      }
    }

    private void discardAll(LocalizableMessage eval)
    {
      for (Integer rsId : bestRSs.keySet())
      {
        rsEvals.put(rsId, eval);
      }
    }

    private boolean foundBestRS()
    {
      return bestRSs.size() == 1;
    }

    /**
     * Returns the {@link ReplicationServerInfo} for the best replication
     * server.
     *
     * @return the {@link ReplicationServerInfo} for the best replication server
     */
    ReplicationServerInfo getBestRS()
    {
      if (foundBestRS())
      {
        return bestRSs.values().iterator().next();
      }
      return null;
    }

    /**
     * Returns the evaluations for all the candidate replication servers.
     *
     * @return a Map of serverId => LocalizableMessage containing the evaluation for each
     *         candidate replication servers.
     */
    Map<Integer, LocalizableMessage> getEvaluations()
    {
      if (foundBestRS())
      {
        final int bestRSServerId = getBestRS().getServerId();
        if (rsEvals.get(bestRSServerId) == null)
        {
          final LocalizableMessage eval = NOTE_BEST_RS.get(bestRSServerId, localServerId);
          rsEvals.put(bestRSServerId, eval);
        }
      }
      return Collections.unmodifiableMap(rsEvals);
    }

    /**
     * Returns the evaluation for the supplied replication server Id.
     * <p>
     * Note: "unknown RS" message is returned if the supplied replication server
     * was not part of the candidate replication servers.
     *
     * @param rsServerId
     *          the supplied replication server Id
     * @return the evaluation {@link LocalizableMessage} for the supplied replication
     *         server Id
     */
    private LocalizableMessage getEvaluation(int rsServerId)
    {
      final LocalizableMessage evaluation = getEvaluations().get(rsServerId);
      if (evaluation != null)
      {
        return evaluation;
      }
      return NOTE_UNKNOWN_RS.get(rsServerId, localServerId);
    }

    @Override
    public String toString()
    {
      return "Current best replication server Ids: " + bestRSs.keySet()
          + ", Evaluation of connected replication servers"
          + " (ServerId => Evaluation): " + rsEvals.keySet()
          + ", Any replication server not appearing here"
          + " could not be contacted.";
    }
  }

  /** Evaluation local to one filter. */
  private static class LocalEvaluation
  {
    private final Map<Integer, ReplicationServerInfo> accepted = new HashMap<>();
    private final Map<ReplicationServerInfo, LocalizableMessage> rsEvals = new HashMap<>();

    private void accept(Integer rsId, ReplicationServerInfo rsInfo)
    {
      // forget previous eval, including undoing reject
      this.rsEvals.remove(rsInfo);
      this.accepted.put(rsId, rsInfo);
    }

    private void reject(ReplicationServerInfo rsInfo, LocalizableMessage reason)
    {
      this.accepted.remove(rsInfo.getServerId()); // undo accept
      this.rsEvals.put(rsInfo, reason);
    }

    private Map<Integer, ReplicationServerInfo> getAccepted()
    {
      return accepted;
    }

    private ReplicationServerInfo[] getAcceptedRSInfos()
    {
      return accepted.values().toArray(
          new ReplicationServerInfo[accepted.size()]);
    }

    public Map<Integer, LocalizableMessage> getRejected()
    {
      final Map<Integer, LocalizableMessage> result = new HashMap<>();
      for (Entry<ReplicationServerInfo, LocalizableMessage> entry : rsEvals.entrySet())
      {
        result.put(entry.getKey().getServerId(), entry.getValue());
      }
      return result;
    }

    private boolean hasAcceptedAny()
    {
      return !accepted.isEmpty();
    }
  }

  /**
   * Returns the replication server that best fits our need so that we can
   * connect to it or determine if we must disconnect from current one to
   * re-connect to best server.
   * <p>
   * Note: this method is static for test purpose (access from unit tests)
   *
   * @param firstConnection True if we run this method for the very first
   * connection of the broker. False if we run this method to determine if the
   * replication server we are currently connected to is still the best or not.
   * @param rsServerId The id of the replication server we are currently
   * connected to. Only used when firstConnection is false.
   * @param myState The local server state.
   * @param rsInfos The list of available replication servers and their
   * associated information (choice will be made among them).
   * @param localServerId The server id for the suffix we are working for.
   * @param groupId The groupId we prefer being connected to if possible
   * @param generationId The generation id we are using
   * @return The computed best replication server. If the returned value is
   * null, the best replication server is undetermined but the local server must
   * disconnect (so the best replication server is another one than the current
   * one). Null can only be returned when firstConnection is false.
   */
  static RSEvaluations computeBestReplicationServer(
      boolean firstConnection, int rsServerId, ServerState myState,
      Map<Integer, ReplicationServerInfo> rsInfos, int localServerId,
      byte groupId, long generationId)
  {
    final RSEvaluations evals = new RSEvaluations(localServerId, rsInfos);
    // Shortcut, if only one server, this is the best
    if (evals.foundBestRS())
    {
      return evals;
    }

    /**
     * Apply some filtering criteria to determine the best servers list from
     * the available ones. The ordered list of criteria is (from more important
     * to less important):
     * - replication server has the same group id as the local DS one
     * - replication server has the same generation id as the local DS one
     * - replication server is up to date regarding changes generated by the
     *   local DS
     * - replication server in the same VM as local DS one
     */
    /*
    The list of best replication servers is filtered with each criteria. At
    each criteria, the list is replaced with the filtered one if there
    are some servers from the filtering, otherwise, the list is left as is
    and the new filtering for the next criteria is applied and so on.

    Use only servers locally configured: those are servers declared in
    the local configuration. When the current method is called, for
    sure, at least one server from the list is locally configured
    */
    filterServersLocallyConfigured(evals, localServerId);
    // Some servers with same group id ?
    filterServersWithSameGroupId(evals, localServerId, groupId);
    // Some servers with same generation id ?
    final boolean rssWithSameGenerationIdExist =
        filterServersWithSameGenerationId(evals, localServerId, generationId);
    if (rssWithSameGenerationIdExist)
    {
      // If some servers with the right generation id this is useful to
      // run the local DS change criteria
      filterServersWithAllLocalDSChanges(evals, myState, localServerId);
    }
    // Some servers in the local VM or local host?
    filterServersOnSameHost(evals, localServerId);

    if (evals.foundBestRS())
    {
      return evals;
    }

    /* Now apply the choice based on the weight to the best servers list */
    if (firstConnection)
    {
      // We are not connected to a server yet
      computeBestServerForWeight(evals, -1, -1);
    }
    else
    {
      /*
       * We are already connected to a RS: compute the best RS as far as the
       * weights is concerned. If this is another one, some DS must disconnect.
       */
      computeBestServerForWeight(evals, rsServerId, localServerId);
    }
    return evals;
  }

  /**
   * Creates a new list that contains only replication servers that are locally
   * configured.
   * @param evals The evaluation object
   */
  private static void filterServersLocallyConfigured(RSEvaluations evals,
      int localServerId)
  {
    final LocalEvaluation eval = new LocalEvaluation();
    for (Entry<Integer, ReplicationServerInfo> entry : evals.bestRSs.entrySet())
    {
      final Integer rsId = entry.getKey();
      final ReplicationServerInfo rsInfo = entry.getValue();
      if (rsInfo.isLocallyConfigured())
      {
        eval.accept(rsId, rsInfo);
      }
      else
      {
        eval.reject(rsInfo,
            NOTE_RS_NOT_LOCALLY_CONFIGURED.get(rsId, localServerId));
      }
    }
    evals.keepBest(eval);
  }

  /**
   * Creates a new list that contains only replication servers that have the
   * passed group id, from a passed replication server list.
   * @param evals The evaluation object
   * @param groupId The group id that must match
   */
  private static void filterServersWithSameGroupId(RSEvaluations evals,
      int localServerId, byte groupId)
  {
    final LocalEvaluation eval = new LocalEvaluation();
    for (Entry<Integer, ReplicationServerInfo> entry : evals.bestRSs.entrySet())
    {
      final Integer rsId = entry.getKey();
      final ReplicationServerInfo rsInfo = entry.getValue();
      if (rsInfo.getGroupId() == groupId)
      {
        eval.accept(rsId, rsInfo);
      }
      else
      {
        eval.reject(rsInfo, NOTE_RS_HAS_DIFFERENT_GROUP_ID_THAN_DS.get(
            rsId, rsInfo.getGroupId(), localServerId, groupId));
      }
    }
    evals.keepBest(eval);
  }

  /**
   * Creates a new list that contains only replication servers that have the
   * provided generation id, from a provided replication server list.
   * When the selected replication servers have no change (empty serverState)
   * then the 'empty'(generationId==-1) replication servers are also included
   * in the result list.
   *
   * @param evals The evaluation object
   * @param generationId The generation id that must match
   * @return whether some replication server passed the filter
   */
  private static boolean filterServersWithSameGenerationId(
      RSEvaluations evals, long localServerId, long generationId)
  {
    final Map<Integer, ReplicationServerInfo> bestServers = evals.bestRSs;
    final LocalEvaluation eval = new LocalEvaluation();
    boolean emptyState = true;

    for (Entry<Integer, ReplicationServerInfo> entry : bestServers.entrySet())
    {
      final Integer rsId = entry.getKey();
      final ReplicationServerInfo rsInfo = entry.getValue();
      if (rsInfo.getGenerationId() == generationId)
      {
        eval.accept(rsId, rsInfo);
        if (!rsInfo.serverState.isEmpty())
        {
          emptyState = false;
        }
      }
      else if (rsInfo.getGenerationId() == -1)
      {
        eval.reject(rsInfo, NOTE_RS_HAS_NO_GENERATION_ID.get(rsId,
            generationId, localServerId));
      }
      else
      {
        eval.reject(rsInfo, NOTE_RS_HAS_DIFFERENT_GENERATION_ID_THAN_DS.get(
            rsId, rsInfo.getGenerationId(), localServerId, generationId));
      }
    }

    if (emptyState)
    {
      // If the RS with a generationId have all an empty state,
      // then the 'empty'(genId=-1) RSes are also candidate
      for (Entry<Integer, ReplicationServerInfo> entry : bestServers.entrySet())
      {
        ReplicationServerInfo rsInfo = entry.getValue();
        if (rsInfo.getGenerationId() == -1)
        {
          // will undo the reject of previously rejected RSs
          eval.accept(entry.getKey(), rsInfo);
        }
      }
    }

    return evals.keepBest(eval);
  }

  /**
   * Creates a new list that contains only replication servers that have the
   * latest changes from the passed DS, from a passed replication server list.
   * @param evals The evaluation object
   * @param localState The state of the local DS
   * @param localServerId The server id to consider for the changes
   */
  private static void filterServersWithAllLocalDSChanges(
      RSEvaluations evals, ServerState localState, int localServerId)
  {
    // Extract the CSN of the latest change generated by the local server
    final CSN localCSN = getCSN(localState, localServerId);

    /**
     * Find replication servers that are up to date (or more up to date than us,
     * if for instance we failed and restarted, having sent some changes to the
     * RS but without having time to store our own state) regarding our own
     * server id. If some servers are more up to date, prefer this list but take
     * only the latest CSN.
     */
    final LocalEvaluation mostUpToDateEval = new LocalEvaluation();
    boolean foundRSMoreUpToDateThanLocalDS = false;
    CSN latestRsCSN = null;
    for (Entry<Integer, ReplicationServerInfo> entry : evals.bestRSs.entrySet())
    {
      final Integer rsId = entry.getKey();
      final ReplicationServerInfo rsInfo = entry.getValue();
      final CSN rsCSN = getCSN(rsInfo.getServerState(), localServerId);

      // Has this replication server the latest local change ?
      if (rsCSN.isOlderThan(localCSN))
      {
        mostUpToDateEval.reject(rsInfo, NOTE_RS_LATER_THAN_LOCAL_DS.get(
            rsId, rsCSN.toStringUI(), localServerId, localCSN.toStringUI()));
      }
      else if (rsCSN.equals(localCSN))
      {
        // This replication server has exactly the latest change from the
        // local server
        if (!foundRSMoreUpToDateThanLocalDS)
        {
          mostUpToDateEval.accept(rsId, rsInfo);
        }
        else
        {
          mostUpToDateEval.reject(rsInfo,
            NOTE_RS_LATER_THAN_ANOTHER_RS_MORE_UP_TO_DATE_THAN_LOCAL_DS.get(
              rsId, rsCSN.toStringUI(), localServerId, localCSN.toStringUI()));
        }
      }
      else if (rsCSN.isNewerThan(localCSN))
      {
        // This replication server is even more up to date than the local server
        if (latestRsCSN == null)
        {
          foundRSMoreUpToDateThanLocalDS = true;
          // all previous results are now outdated, reject them all
          rejectAllWithRSIsLaterThanBestRS(mostUpToDateEval, localServerId,
              localCSN);
          // Initialize the latest CSN
          latestRsCSN = rsCSN;
        }

        if (rsCSN.equals(latestRsCSN))
        {
          mostUpToDateEval.accept(rsId, rsInfo);
        }
        else if (rsCSN.isNewerThan(latestRsCSN))
        {
          // This RS is even more up to date, reject all previously accepted RSs
          // and store this new RS
          rejectAllWithRSIsLaterThanBestRS(mostUpToDateEval, localServerId,
              localCSN);
          mostUpToDateEval.accept(rsId, rsInfo);
          latestRsCSN = rsCSN;
        }
        else
        {
          mostUpToDateEval.reject(rsInfo,
            NOTE_RS_LATER_THAN_ANOTHER_RS_MORE_UP_TO_DATE_THAN_LOCAL_DS.get(
              rsId, rsCSN.toStringUI(), localServerId, localCSN.toStringUI()));
        }
      }
    }
    evals.keepBest(mostUpToDateEval);
  }

  private static CSN getCSN(ServerState state, int serverId)
  {
    final CSN csn = state.getCSN(serverId);
    if (csn != null)
    {
      return csn;
    }
    return new CSN(0, 0, serverId);
  }

  private static void rejectAllWithRSIsLaterThanBestRS(
      final LocalEvaluation eval, int localServerId, CSN localCSN)
  {
    for (ReplicationServerInfo rsInfo : eval.getAcceptedRSInfos())
    {
      final String rsCSN =
          getCSN(rsInfo.getServerState(), localServerId).toStringUI();
      final LocalizableMessage reason =
          NOTE_RS_LATER_THAN_ANOTHER_RS_MORE_UP_TO_DATE_THAN_LOCAL_DS.get(
            rsInfo.getServerId(), rsCSN, localServerId, localCSN.toStringUI());
      eval.reject(rsInfo, reason);
    }
  }

  /**
   * Creates a new list that contains only replication servers that are on the
   * same host as the local DS, from a passed replication server list. This
   * method will gives priority to any replication server which is in the same
   * VM as this DS.
   *
   * @param evals The evaluation object
   */
  private static void filterServersOnSameHost(RSEvaluations evals,
      int localServerId)
  {
    /*
     * Initially look for all servers on the same host. If we find one in the
     * same VM, then narrow the search.
     */
    boolean foundRSInSameVM = false;
    final LocalEvaluation eval = new LocalEvaluation();
    for (Entry<Integer, ReplicationServerInfo> entry : evals.bestRSs.entrySet())
    {
      final Integer rsId = entry.getKey();
      final ReplicationServerInfo rsInfo = entry.getValue();
      final HostPort hp = HostPort.valueOf(rsInfo.getServerURL());
      if (hp.isLocalAddress())
      {
        if (isLocalReplicationServerPort(hp.getPort()))
        {
          if (!foundRSInSameVM)
          {
            // An RS in the same VM will always have priority.
            // Narrow the search to only include servers in this VM.
            rejectAllWithRSOnDifferentVMThanDS(eval, localServerId);
            foundRSInSameVM = true;
          }
          eval.accept(rsId, rsInfo);
        }
        else if (!foundRSInSameVM)
        {
          // OK, accept RSs on the same machine because we have not found an RS
          // in the same VM yet
          eval.accept(rsId, rsInfo);
        }
        else
        {
          // Skip: we have found some RSs in the same VM, but this RS is not.
          eval.reject(rsInfo, NOTE_RS_ON_DIFFERENT_VM_THAN_DS.get(rsId,
              localServerId));
        }
      }
      else
      {
        eval.reject(rsInfo, NOTE_RS_ON_DIFFERENT_HOST_THAN_DS.get(rsId,
            localServerId));
      }
    }
    evals.keepBest(eval);
  }

  private static void rejectAllWithRSOnDifferentVMThanDS(LocalEvaluation eval,
      int localServerId)
  {
    for (ReplicationServerInfo rsInfo : eval.getAcceptedRSInfos())
    {
      eval.reject(rsInfo, NOTE_RS_ON_DIFFERENT_VM_THAN_DS.get(
          rsInfo.getServerId(), localServerId));
    }
  }

  /**
   * Computes the best replication server the local server should be connected
   * to so that the load is correctly spread across the topology, following the
   * weights guidance.
   * Warning: This method is expected to be called with at least 2 servers in
   * bestServers
   * Note: this method is static for test purpose (access from unit tests)
   * @param evals The evaluation object
   * @param currentRsServerId The replication server the local server is
   *        currently connected to. -1 if the local server is not yet connected
   *        to any replication server.
   * @param localServerId The server id of the local server. This is not used
   *        when it is not connected to a replication server
   *        (currentRsServerId = -1)
   */
  static void computeBestServerForWeight(RSEvaluations evals,
      int currentRsServerId, int localServerId)
  {
    final Map<Integer, ReplicationServerInfo> bestServers = evals.bestRSs;
    /*
     * - Compute the load goal of each RS, deducing it from the weights affected
     * to them.
     * - Compute the current load of each RS, deducing it from the DSs
     * currently connected to them.
     * - Compute the differences between the load goals and the current loads of
     * the RSs.
     */
    // Sum of the weights
    int sumOfWeights = 0;
    // Sum of the connected DSs
    int sumOfConnectedDSs = 0;
    for (ReplicationServerInfo rsInfo : bestServers.values())
    {
      sumOfWeights += rsInfo.getWeight();
      sumOfConnectedDSs += rsInfo.getConnectedDSNumber();
    }

    // Distance (difference) of the current loads to the load goals of each RS:
    // key:server id, value: distance
    Map<Integer, BigDecimal> loadDistances = new HashMap<>();
    // Precision for the operations (number of digits after the dot)
    final MathContext mathContext = new MathContext(32, RoundingMode.HALF_UP);
    for (Entry<Integer, ReplicationServerInfo> entry : bestServers.entrySet())
    {
      final Integer rsId = entry.getKey();
      final ReplicationServerInfo rsInfo = entry.getValue();

      //  load goal = rs weight / sum of weights
      BigDecimal loadGoalBd = BigDecimal.valueOf(rsInfo.getWeight()).divide(
          BigDecimal.valueOf(sumOfWeights), mathContext);
      BigDecimal currentLoadBd = BigDecimal.ZERO;
      if (sumOfConnectedDSs != 0)
      {
        // current load = number of connected DSs / total number of DSs
        int connectedDSs = rsInfo.getConnectedDSNumber();
        currentLoadBd = BigDecimal.valueOf(connectedDSs).divide(
            BigDecimal.valueOf(sumOfConnectedDSs), mathContext);
      }
      // load distance = load goal - current load
      BigDecimal loadDistanceBd =
        loadGoalBd.subtract(currentLoadBd, mathContext);
      loadDistances.put(rsId, loadDistanceBd);
    }

    if (currentRsServerId == -1)
    {
      // The local server is not connected yet, find best server to connect to,
      // taking the weights into account.
      computeBestServerWhenNotConnected(evals, loadDistances, localServerId);
    }
    else
    {
      // The local server is currently connected to a RS, let's see if it must
      // disconnect or not, taking the weights into account.
      computeBestServerWhenConnected(evals, loadDistances, localServerId,
          currentRsServerId, sumOfWeights, sumOfConnectedDSs);
    }
  }

  private static void computeBestServerWhenNotConnected(RSEvaluations evals,
      Map<Integer, BigDecimal> loadDistances, int localServerId)
  {
    final Map<Integer, ReplicationServerInfo> bestServers = evals.bestRSs;
    /*
     * Find the server with the current highest distance to its load goal and
     * choose it. Make an exception if every server is correctly balanced,
     * that is every current load distances are equal to 0, in that case,
     * choose the server with the highest weight
     */
    int bestRsId = 0; // If all server equal, return the first one
    float highestDistance = Float.NEGATIVE_INFINITY;
    boolean allRsWithZeroDistance = true;
    int highestWeightRsId = -1;
    int highestWeight = -1;
    for (Entry<Integer, ReplicationServerInfo> entry : bestServers.entrySet())
    {
      Integer rsId = entry.getKey();
      float loadDistance = loadDistances.get(rsId).floatValue();
      if (loadDistance > highestDistance)
      {
        // This server is far more from its balance point
        bestRsId = rsId;
        highestDistance = loadDistance;
      }
      if (loadDistance != 0)
      {
        allRsWithZeroDistance = false;
      }
      int weight = entry.getValue().getWeight();
      if (weight > highestWeight)
      {
        // This server has a higher weight
        highestWeightRsId = rsId;
        highestWeight = weight;
      }
    }
    // All servers with a 0 distance ?
    if (allRsWithZeroDistance)
    {
      // Choose server with the highest weight
      bestRsId = highestWeightRsId;
    }
    evals.setBestRS(bestRsId, NOTE_BIGGEST_WEIGHT_RS.get(localServerId,
        bestRsId));
  }

  private static void computeBestServerWhenConnected(RSEvaluations evals,
      Map<Integer, BigDecimal> loadDistances, int localServerId,
      int currentRsServerId, int sumOfWeights, int sumOfConnectedDSs)
  {
    final Map<Integer, ReplicationServerInfo> bestServers = evals.bestRSs;
    final MathContext mathContext = new MathContext(32, RoundingMode.HALF_UP);
    float currentLoadDistance =
      loadDistances.get(currentRsServerId).floatValue();
    if (currentLoadDistance < 0)
    {
      /*
      Too much DSs connected to the current RS, compared with its load
      goal:
      Determine the potential number of DSs to disconnect from the current
      RS and see if the local DS is part of them: the DSs that must
      disconnect are those with the lowest server id.
      Compute the sum of the distances of the load goals of the other RSs
      */
      BigDecimal sumOfLoadDistancesOfOtherRSsBd = BigDecimal.ZERO;
      for (Integer rsId : bestServers.keySet())
      {
        if (rsId != currentRsServerId)
        {
          sumOfLoadDistancesOfOtherRSsBd = sumOfLoadDistancesOfOtherRSsBd.add(
            loadDistances.get(rsId), mathContext);
        }
      }

      if (sumOfLoadDistancesOfOtherRSsBd.floatValue() > 0)
      {
        /*
        The average distance of the other RSs shows a lack of DSs.
        Compute the number of DSs to disconnect from the current RS,
        rounding to the nearest integer number. Do only this if there is
        no risk of yoyo effect: when the exact balance cannot be
        established due to the current number of DSs connected, do not
        disconnect a DS. A simple example where the balance cannot be
        reached is:
        - RS1 has weight 1 and 2 DSs
        - RS2 has weight 1 and 1 DS
        => disconnecting a DS from RS1 to reconnect it to RS2 would have no
        sense as this would lead to the reverse situation. In that case,
        the perfect balance cannot be reached and we must stick to the
        current situation, otherwise the DS would keep move between the 2
        RSs
        */
        float notRoundedOverloadingDSsNumber = sumOfLoadDistancesOfOtherRSsBd.
          multiply(BigDecimal.valueOf(sumOfConnectedDSs), mathContext)
              .floatValue();
        int overloadingDSsNumber = Math.round(notRoundedOverloadingDSsNumber);

        // Avoid yoyo effect
        if (overloadingDSsNumber == 1)
        {
          // What would be the new load distance for the current RS if
          // we disconnect some DSs ?
          ReplicationServerInfo currentReplicationServerInfo =
            bestServers.get(currentRsServerId);

          int currentRsWeight = currentReplicationServerInfo.getWeight();
          BigDecimal currentRsWeightBd = BigDecimal.valueOf(currentRsWeight);
          BigDecimal sumOfWeightsBd = BigDecimal.valueOf(sumOfWeights);
          BigDecimal currentRsLoadGoalBd =
            currentRsWeightBd.divide(sumOfWeightsBd, mathContext);
          BigDecimal potentialCurrentRsNewLoadBd = BigDecimal.ZERO;
          if (sumOfConnectedDSs != 0)
          {
            int connectedDSs = currentReplicationServerInfo.
              getConnectedDSNumber();
            BigDecimal potentialNewConnectedDSsBd =
                BigDecimal.valueOf(connectedDSs - 1);
            BigDecimal sumOfConnectedDSsBd =
                BigDecimal.valueOf(sumOfConnectedDSs);
            potentialCurrentRsNewLoadBd =
              potentialNewConnectedDSsBd.divide(sumOfConnectedDSsBd,
                mathContext);
          }
          BigDecimal potentialCurrentRsNewLoadDistanceBd =
            currentRsLoadGoalBd.subtract(potentialCurrentRsNewLoadBd,
              mathContext);

          // What would be the new load distance for the other RSs ?
          BigDecimal additionalDsLoadBd =
              BigDecimal.ONE.divide(
                  BigDecimal.valueOf(sumOfConnectedDSs), mathContext);
          BigDecimal potentialNewSumOfLoadDistancesOfOtherRSsBd =
            sumOfLoadDistancesOfOtherRSsBd.subtract(additionalDsLoadBd,
                  mathContext);

          /*
          Now compare both values: we must not disconnect the DS if this
          is for going in a situation where the load distance of the other
          RSs is the opposite of the future load distance of the local RS
          or we would evaluate that we should disconnect just after being
          arrived on the new RS. But we should disconnect if we reach the
          perfect balance (both values are 0).
          */
          if (mustAvoidYoyoEffect(potentialCurrentRsNewLoadDistanceBd,
              potentialNewSumOfLoadDistancesOfOtherRSsBd))
          {
            // Avoid the yoyo effect, and keep the local DS connected to its
            // current RS
            evals.setBestRS(currentRsServerId,
                NOTE_AVOID_YOYO_EFFECT.get(localServerId, currentRsServerId));
            return;
          }
        }

        ReplicationServerInfo currentRsInfo =
            bestServers.get(currentRsServerId);
        if (isServerOverloadingRS(localServerId, currentRsInfo,
            overloadingDSsNumber))
        {
          // The local server is part of the DSs to disconnect
          evals.discardAll(NOTE_DISCONNECT_DS_FROM_OVERLOADED_RS.get(
              localServerId, currentRsServerId));
        }
        else
        {
          // The local server is not part of the servers to disconnect from the
          // current RS.
          evals.setBestRS(currentRsServerId,
              NOTE_DO_NOT_DISCONNECT_DS_FROM_OVERLOADED_RS.get(localServerId,
                  currentRsServerId));
        }
      } else {
        // The average distance of the other RSs does not show a lack of DSs:
        // no need to disconnect any DS from the current RS.
        evals.setBestRS(currentRsServerId,
            NOTE_NO_NEED_TO_REBALANCE_DSS_BETWEEN_RSS.get(localServerId,
                currentRsServerId));
      }
    } else {
      // The RS load goal is reached or there are not enough DSs connected to
      // it to reach it: do not disconnect from this RS and return rsInfo for
      // this RS
      evals.setBestRS(currentRsServerId,
          NOTE_DO_NOT_DISCONNECT_DS_FROM_ACCEPTABLE_LOAD_RS.get(localServerId,
              currentRsServerId));
    }
  }

  private static boolean mustAvoidYoyoEffect(BigDecimal rsNewLoadDistance,
      BigDecimal otherRSsNewSumOfLoadDistances)
  {
    final MathContext roundCtx = new MathContext(6, RoundingMode.DOWN);
    final BigDecimal rsLoadDistance = rsNewLoadDistance.round(roundCtx);
    final BigDecimal otherRSsSumOfLoadDistances =
        otherRSsNewSumOfLoadDistances.round(roundCtx);

    return rsLoadDistance.compareTo(BigDecimal.ZERO) != 0
        && rsLoadDistance.compareTo(otherRSsSumOfLoadDistances.negate()) == 0;
  }

  /**
   * Returns whether the local DS is overloading the RS.
   * <p>
   * There are an "overloadingDSsNumber" of DS overloading the RS. The list of
   * DSs connected to this RS is ordered by serverId to use a consistent
   * ordering across all nodes in the topology. The serverIds which index in the
   * List are lower than "overloadingDSsNumber" will be evicted first.
   * <p>
   * This ordering is unfair since nodes with the lower serverIds will be
   * evicted more often than nodes with higher serverIds. However, it is a
   * consistent and reliable ordering applicable anywhere in the topology.
   */
  private static boolean isServerOverloadingRS(int localServerId,
      ReplicationServerInfo currentRsInfo, int overloadingDSsNumber)
  {
    List<Integer> serversConnectedToCurrentRS = new ArrayList<>(currentRsInfo.getConnectedDSs());
    Collections.sort(serversConnectedToCurrentRS);

    final int idx = serversConnectedToCurrentRS.indexOf(localServerId);
    return idx != -1 && idx < overloadingDSsNumber;
  }

  /** Start the heartbeat monitor thread. */
  private void startRSHeartBeatMonitoring(ConnectedRS rs)
  {
    final long heartbeatInterval = config.getHeartbeatInterval();
    if (heartbeatInterval > 0)
    {
      heartbeatMonitor = new HeartbeatMonitor(getServerId(), rs.getServerId(),
          getBaseDN().toString(), rs.session, heartbeatInterval);
      heartbeatMonitor.start();
    }
  }

  /** Stop the heartbeat monitor thread. */
  private synchronized void stopRSHeartBeatMonitoring()
  {
    if (heartbeatMonitor != null)
    {
      heartbeatMonitor.shutdown();
      heartbeatMonitor = null;
    }
  }

  /**
   * Restart the ReplicationBroker.
   * @param infiniteTry the socket which failed
   */
  public void reStart(boolean infiniteTry)
  {
    reStart(connectedRS.get().session, infiniteTry);
  }

  /**
   * Restart the ReplicationServer broker after a failure.
   *
   * @param failingSession the socket which failed
   * @param infiniteTry the socket which failed
   */
  private void reStart(Session failingSession, boolean infiniteTry)
  {
    reStart(failingSession, infiniteTry, null);
  }

  private void reStart(Session failingSession, boolean infiniteTry, PlannedSwitch planned)
  {
    if (failingSession != null)
    {
      failingSession.close();
      numLostConnections++;
    }

    ConnectedRS rs = connectedRS.get();
    String previousRS = infiniteTry && failingSession != null && failingSession == rs.session && !connectionError
        ? rs.rsInfo.getServerURL() : null;
    final String fallbackURL = planned != null ? planned.fallbackURL : null;
    if (failingSession == rs.session && !rs.equals(ConnectedRS.noConnectedRS()))
    {
      rs = setConnectedRS(ConnectedRS.noConnectedRS());
    }

    while (true)
    {
      // Synchronize inside the loop in order to allow shutdown.
      synchronized (startStopLock)
      {
        if (preferredServerRetry != null && preferredServerRetry.fallback.session == failingSession)
        {
          cancelPreferredServerRetry();
        }
        if (rs.isConnected() || shutdown || permanentlyStopped)
        {
          break;
        }

        /*
         * Once the stop gave a message up, nothing more is published, and a session opened while the
         * stop runs would carry only its change time heartbeats - which tell the replication server
         * that nothing older is to come from this replica, while it still has the changes given up -
         * and hold the stop for as long as the connection takes: the stop waits for this lock. The
         * loop waits for the end of the stop instead - the listener gets here when the stop closes
         * the session it reads. A connection already under way when the stop gives up still opens
         * its session, which publish() then writes nothing to, and which the stop closes as it ends.
         */
        if (!gaveUpForTheStop())
        {
          try
          {
            final String failedRS = previousRS;
            previousRS = null;
            connectAsDataServer(failedRS, planned != null && failedRS != null, fallbackURL);
            rs = connectedRS.get();
          }
          catch (Exception e)
          {
            logger.error(NOTE_EXCEPTION_RESTARTING_SESSION,
                getBaseDN(), e.getLocalizedMessage() + " " + stackTraceToSingleLineString(e));
          }
        }

        if (rs.isConnected() || !infiniteTry)
        {
          break;
        }
      }
      try
      {
          Thread.sleep(500);
      }
      catch (InterruptedException ignored)
      {
        // ignore
      }
    }

    if (logger.isTraceEnabled())
    {
      debugInfo("end restart : connected=" + rs.isConnected() + " with RS("
          + rs.getServerId() + ") genId=" + getGenerationID());
    }
  }

  /**
   * Publish a message to the other servers.
   * @param msg the message to publish
   */
  public void publish(ReplicationMsg msg)
  {
    publish(msg, false, true, null);
  }

  /**
   * Publish a message to the other servers.
   * @param msg            The message to publish.
   * @param retryOnFailure Whether reconnect should automatically be done.
   * @return               Whether publish succeeded.
   */
  boolean publish(ReplicationMsg msg, boolean retryOnFailure)
  {
    return publish(msg, false, retryOnFailure, null);
  }

  /** Publishes the message on the supplied session while it is still current. */
  boolean publishOnSession(ReplicationMsg msg, Session session)
  {
    return session != null && publish(msg, false, false, session);
  }

  /** Retains a refusal if the receiver has to retry the reconnect after finishing the import. */
  void publishInitializationRefusalAfterReconnect(ErrorMsg refusal)
  {
    pendingInitializationRefusals.put(refusal.getDestination(), new PendingInitializationRefusal(refusal));
  }

  private void publishPendingInitializationRefusals(Session session, int rsServerId)
  {
    if (pendingInitializationRefusals.isEmpty())
    {
      return;
    }
    final long now = System.nanoTime();
    final Map<Integer, DSInfo> replicas = getReplicaInfos();
    final Iterator<PendingInitializationRefusal> refusals = pendingInitializationRefusals.values().iterator();
    while (refusals.hasNext())
    {
      final PendingInitializationRefusal refusal = refusals.next();
      // The exporter's wait for preparation is bounded to two minutes.
      if (now - refusal.createdNanos >= TimeUnit.MINUTES.toNanos(2))
      {
        refusals.remove();
        continue;
      }
      final DSInfo exporter = replicas.get(refusal.message.getDestination());
      if (exporter != null && session != refusal.lastSession && session.getProtocolVersion() >= REPLICATION_PROTOCOL_V9
          && publishOnSession(refusal.message, session))
      {
        refusal.lastSession = session;
        if (exporter.getRsId() == rsServerId)
        {
          refusals.remove();
        }
      }
    }
  }

  /**
   * Returns the session this broker publishes on, which a recovery started for it publishes on:
   * see {@link #publishRecovery(ReplicationMsg, Session)}.
   *
   * @return the session this broker publishes on, or {@code null} if it has none
   */
  public Session getSession()
  {
    return connectedRS.get().session;
  }

  /**
   * Publish a recovery message to the other servers, on the provided session only.
   * <p>
   * A recovery publishes what the replication server of its session misses, and that one only: the
   * replication server of a session which replaced it may miss older changes, and would take none
   * of them once it had a newer one. The message is refused rather than published on another
   * session.
   *
   * @param msg the message to publish
   * @param session the session the recovery publishes on, as {@link #getSession()} returned it
   *        when the recovery was started for it
   * @return {@code true} if the session accepted the message, or {@code false} if
   *         the broker no longer publishes on that session, was stopped, or the
   *         session refused the message.
   */
  public boolean publishRecovery(ReplicationMsg msg, Session session)
  {
    return session != null && publish(msg, true, true, session);
  }

  /**
   * Publish a message to the other servers.
   * @param msg the message to publish
   * @param recoveryMsg whether the message belongs to recovery
   * @param retryOnFailure whether retry should be done on failure
   * @param requiredSession the only session that may receive this message, or null for an unbound publication
   * @return whether the session accepted the message.
   */
  private boolean publish(ReplicationMsg msg, boolean recoveryMsg,
      boolean retryOnFailure, Session requiredSession)
  {
    while (!shutdown && !permanentlyStopped && !gaveUpForTheStop())
    {
      if (connectionError)
      {
        /*
        It was not possible to connect to any replication server.
        Since the operation was already processed, we have no other
        choice than to return without sending the ReplicationMsg
        and relying on the resend procedure of the connect phase to
        fix the problem when we finally connect.
        */

        if (logger.isTraceEnabled())
        {
          debugInfo("publish(): Publishing a message is not possible due to"
              + " existing connection error.");
        }

        return false;
      }

      try
      {
        /*
        save the session at the time when we acquire the
        sendwindow credit so that we can make sure later
        that the session did not change in between.
        This is necessary to make sure that we don't publish a message
        on a session with a credit that was acquired from a previous
        session.
        */
        Session currentSession;
        Semaphore currentWindowSemaphore;
        synchronized (connectPhaseLock)
        {
          currentSession = connectedRS.get().session;
          currentWindowSemaphore = sendWindow;
        }

        /*
        If the Replication domain has decided that there is a need to
        recover some changes then it is not allowed to send this
        change but it will be the responsibility of the recovery thread to
        do it.
        The messages which are no change of this replica - acknowledgements,
        total updates, monitoring requests, the reset of the generation ID -
        do not wait for the recovery (issue #1220): only a change, or the
        announcement that the replica goes offline, which carries its newest
        CSN, would get to the replication server ahead of the changes it misses.
        */
        if (!recoveryMsg && msg instanceof UpdateMsg && recoveryState != RecoveryState.READY)
        {
          final StopInProgress stop = stopping;
          // The old window can run out before its session ever sees the offline write.
          // This admitted marker can wait because its caller released the pending-change lock.
          if (!(msg instanceof ReplicaOfflineMsg) || !retryOnFailure || stop == null || !awaitRecoveryForStop(stop))
          {
            return false;
          }
          // A reconnect while waiting may have replaced both the session and its send window.
          continue;
        }
        // Recovery belongs to the session that requested it. A replay acknowledgement
        // likewise belongs to the RS that delivered the update, even if its ID reconnects.
        if (requiredSession != null && currentSession != requiredSession)
        {
          return false;
        }

        boolean credit;
        if (msg instanceof UpdateMsg)
        {
          /*
          Acquiring the window credit must be done outside of the
          connectPhaseLock because it can be blocking and we don't
          want to hold off reconnection in case the connection dropped.
          */
          credit =
            currentWindowSemaphore.tryAcquire(500, TimeUnit.MILLISECONDS);
        }
        else
        {
          credit = true;
        }

        final StopInProgress stop = stopping;
        if (credit)
        {
          synchronized (connectPhaseLock)
          {
            /*
            session may have been set to null in the connection phase
            when restarting the broker for example.
            Check the session. If it has changed, some disconnection or
            reconnection happened and we need to restart from scratch.
            */
            if (permanentlyStopped || gaveUpForTheStop())
            {
              /*
               * The stop gave up since the loop head, while this publish waited for this lock - for
               * a connection, say, which held it past the deadline of the watchdog of the stop, and
               * left it no session to close: the loop head decides, rather than this publish writes
               * to the session that connection opened. The watchdog marks the give-up before it
               * reads the session, and a connection sets its session before it releases this lock:
               * either the watchdog closes the session read here, or this read finds the mark.
               */
              continue;
            }
            final Session session = connectedRS.get().session;
            if (session != null && session == currentSession)
            {
              final boolean published = session.publish(msg, null);
              if (!published && msg instanceof UpdateMsg)
              {
                // A refused update cannot be acknowledged by the peer.
                currentWindowSemaphore.release();
                if (retryOnFailure && !recoveryMsg && session.isClosingForSwitch()
                    && (((UpdateMsg) msg).contributesToDomainState() || (stop != null && msg instanceof ReplicaOfflineMsg)))
                {
                  // The next RS can choose its recovery start before this publication
                  // advances the local CSN. Retry on that session to keep this change
                  // ahead of subsequent local writes. A shutdown announcement likewise
                  // needs a writable session before the stop's existing deadline.
                  connectPhaseLock.wait(100);
                  continue;
                }
              }
              return published;
            }
          }
        }
        else if (stop != null && stop.isPastTheCreditDeadline())
        {
          if (stop != stopping)
          {
            // start() ran since the read: the loop head decides, as before a stop had a deadline.
            continue;
          }
          /*
           * Only credit ends this wait on a session the replication server keeps up, and stop()
           * sets the flag of this loop only after the replica offline message, which may need the
           * lock this publish holds. What is given up here is a change which the next session
           * republishes - from the historical information of its entry, or a local delete, one the
           * recovery publishes included, from the deletes this domain keeps aside in memory, which
           * a restart of the server loses - or the replica offline message, which is then reported
           * as not sent.
           */
          stop.gaveUp = true;
          return false;
        }
        if (!credit && currentWindowSemaphore.availablePermits() == 0)
        {
          synchronized (connectPhaseLock)
          {
            /*
            the window is still closed.
            Send a WindowProbeMsg message to wake up the receiver in case the
            window update message was lost somehow...
            then loop to check again if connection was closed.
            Not once the stop gave up, which it may have done while this waited for the lock.
            */
            Session session = connectedRS.get().session;
            if (session != null && !permanentlyStopped && !gaveUpForTheStop())
            {
              session.publish(new WindowProbeMsg());
            }
          }
        }
      }
      catch (IOException e)
      {
        if (logger.isTraceEnabled())
        {
          debugInfo("publish(): IOException caught: "
              + stackTraceToSingleLineString(e));
        }
        if (!retryOnFailure)
        {
          return false;
        }

        // The receive threads should handle reconnection or
        // mark this broker in error. Just retry - unless the stop closed the session to end this
        // write: it marked the give-up first, and the loop ends on it.
        synchronized (connectPhaseLock)
        {
          try
          {
            connectPhaseLock.wait(100);
          }
          catch (InterruptedException ignored)
          {
            if (logger.isTraceEnabled())
            {
              debugInfo("publish(): InterruptedException caught 1: "
                  + stackTraceToSingleLineString(ignored));
            }
          }
        }
      }
      catch (InterruptedException ignored)
      {
        // just loop.
        if (logger.isTraceEnabled())
        {
          debugInfo("publish(): InterruptedException caught 2: "
              + stackTraceToSingleLineString(ignored));
        }
      }
    }
    return false;
  }

  /** Tells whether a publish gave its message up for the stop in progress, if there is one. */
  private boolean gaveUpForTheStop()
  {
    final StopInProgress stop = stopping;
    return stop != null && stop.gaveUp;
  }

  /**
   * Receive a message.
   * This method is not thread-safe and should either always be
   * called in a single thread or protected by a locking mechanism
   * before being called. This is a wrapper to the method with a boolean version
   * so that we do not have to modify existing tests.
   *
   * @return the received message
   * @throws SocketTimeoutException if the timeout set by setSoTimeout
   *         has expired
   */
  public ReplicationMsg receive() throws SocketTimeoutException
  {
    return receive(false, true, false);
  }

  /**
   * Receive a message.
   * This method is not thread-safe and should either always be
   * called in a single thread or protected by a locking mechanism
   * before being called.
   *
   * @param reconnectToTheBestRS Whether broker will automatically switch
   *                             to the best suitable RS.
   * @param reconnectOnFailure   Whether broker will automatically reconnect
   *                             on failure.
   * @param returnOnTopoChange   Whether broker should return TopologyMsg
   *                             received.
   * @return the received message
   *
   * @throws SocketTimeoutException if the timeout set by setSoTimeout
   *         has expired
   */
  ReplicationMsg receive(boolean reconnectToTheBestRS,
      boolean reconnectOnFailure, boolean returnOnTopoChange)
    throws SocketTimeoutException
  {
    while (!shutdown && !permanentlyStopped)
    {
      final ConnectedRS rs = connectedRS.get();
      final Session session = rs.session;
      if (plannedSwitch != null && plannedSwitch.session != session)
      {
        finishPlannedSwitch(plannedSwitch.session);
      }
      if (reconnectToTheBestRS && plannedSwitch == null && preferredServerRetry != null)
      {
        final String fallbackURL = takePreferredServerRetry(session);
        if (fallbackURL != null)
        {
          switchReplicationServer(session, fallbackURL);
          continue;
        }
      }
      if (session == null)
      {
        if (reconnectOnFailure)
        {
          // infinite try to reconnect
          reStart(null, true);
          continue;
        }
        else
        {
          // Must be shutting down.
          break;
        }
      }

      final int serverId = getServerId();
      final DN baseDN = getBaseDN();
      final int previousRsServerID = rs.getServerId();
      publishPendingInitializationRefusals(session, previousRsServerID);
      try
      {
        ReplicationMsg msg = session.receive();
        if (msg instanceof UpdateMsg)
        {
          final UpdateMsg update = (UpdateMsg) msg;
          if (update.isAssured() && update.getAssuredMode() == AssuredMode.SAFE_READ_MODE
              && rs.getGroupId() == getGroupId() && session.getProtocolVersion() >= REPLICATION_PROTOCOL_V2)
          {
            update.setAcknowledgementSender(ack -> publish(ack, false, false, session));
          }
          rs.recordReceivedUpdate();
          update.setWindowCreditReturn(() -> {
            if (connectedRS.get() == rs)
            {
              rs.returnReceiveWindowCredit();
            }
          });
        }
        if (msg instanceof WindowMsg)
        {
          final WindowMsg windowMsg = (WindowMsg) msg;
          sendWindow.release(windowMsg.getNumAck());
        }
        else if (msg instanceof TopologyMsg)
        {
          final TopologyMsg topoMsg = (TopologyMsg) msg;
          receiveTopo(topoMsg, getRsServerId());
          if (reconnectToTheBestRS)
          {
            // Reset wait time before next computation of best server
            mustRunBestServerCheckingAlgorithm = 0;
          }

          // Caller wants to check what's changed
          if (returnOnTopoChange)
          {
            return msg;
          }
        }
        else if (msg instanceof StopMsg)
        {
          final PlannedSwitch completed = finishPlannedSwitch(session);
          if (session.isClosingForShutdown())
          {
            session.replicationPeerStopped();
            session.close();
            return null;
          }
          if (completed == null)
          {
            logger.warn(WARN_REPLICATION_SERVER_PROPERLY_DISCONNECTED, previousRsServerID, rs.replicationServer,
                serverId, baseDN);
          }

          // Try to find a suitable RS
          reStart(session, true, completed);
        }
        else if (msg instanceof MonitorMsg)
        {
          // This is the response to a MonitorRequest that was sent earlier or
          // the regular message of the monitoring publisher of the RS.
          MonitorMsg monitorMsg = (MonitorMsg) msg;

          // Extract and store replicas ServerStates
          final Map<Integer, ServerState> newReplicaStates = new HashMap<>();
          for (int srvId : toIterable(monitorMsg.ldapIterator()))
          {
            newReplicaStates.put(srvId, monitorMsg.getLDAPServerState(srvId));
          }
          replicaStates = newReplicaStates;

          // Notify the sender that the response was received.
          synchronized (monitorResponse)
          {
            monitorResponse.set(true);
            monitorResponse.notifyAll();
          }

          // Update the replication servers ServerStates with new received info
          Map<Integer, ReplicationServerInfo> rsInfos = topology.get().rsInfos;
          for (int srvId : toIterable(monitorMsg.rsIterator()))
          {
            final ReplicationServerInfo rsInfo = rsInfos.get(srvId);
            if (rsInfo != null)
            {
              rsInfo.update(monitorMsg.getRSServerState(srvId));
            }
          }

          /*
          Now if it is allowed, compute the best replication server to see if
          it is still the one we are currently connected to. If not,
          disconnect properly and let the connection algorithm re-connect to
          best replication server
          */
          if (reconnectToTheBestRS && plannedSwitch == null && !session.isClosingForShutdown())
          {
            mustRunBestServerCheckingAlgorithm++;
            if (mustRunBestServerCheckingAlgorithm == 2)
            {
              // Stable topology (no topo msg since few seconds): proceed with
              // best server checking.
              final RSEvaluations evals = computeBestReplicationServer(
                  false, previousRsServerID, state,
                  rsInfos, serverId, getGroupId(), getGenerationID());
              final ReplicationServerInfo bestServerInfo = evals.getBestRS();
              if (previousRsServerID != -1
                  && (bestServerInfo == null
                      || bestServerInfo.getServerId() != previousRsServerID))
              {
                // The best replication server is no more the one we are
                // currently using. Disconnect properly then reconnect.
                LocalizableMessage message;
                if (bestServerInfo == null)
                {
                  message = NOTE_LOAD_BALANCE_REPLICATION_SERVER.get(
                      serverId, previousRsServerID, rs.replicationServer, baseDN);
                }
                else
                {
                  final int bestRsServerId = bestServerInfo.getServerId();
                  message = NOTE_NEW_BEST_REPLICATION_SERVER.get(
                      serverId, previousRsServerID, rs.replicationServer, bestRsServerId, baseDN,
                      evals.getEvaluation(previousRsServerID),
                      evals.getEvaluation(bestRsServerId));
                }
                logger.info(message);
                if (logger.isTraceEnabled())
                {
                  debugInfo("best replication servers evaluation results: " + evals);
                }
                switchReplicationServer(session, null);
              }

              // Reset wait time before next computation of best server
              mustRunBestServerCheckingAlgorithm = 0;
            }
          }
        }
        else if (msg instanceof InitializeTargetMsg && (session.isClosingForSwitch() || session.isClosingForShutdown()))
        {
          // A full import needs a session that can still publish FULL_UPDATE.
          continue;
        }
        else
        {
          return msg;
        }
      }
      catch (SocketTimeoutException e)
      {
        final PlannedSwitch completed = finishPlannedSwitch(session);
        if (session.isClosingForShutdown())
        {
          session.close();
          return null;
        }
        if (completed == null)
        {
          throw e;
        }
        abortPlannedSwitch(session, e);
        if (reconnectOnFailure)
        {
          reStart(session, true, completed);
        }
        else
        {
          break;
        }
      }
      catch (Exception e)
      {
        final PlannedSwitch completed = finishPlannedSwitch(session);
        if (session.isClosingForShutdown())
        {
          session.close();
          return null;
        }
        logger.traceException(e);

        if (!shutdown)
        {
          final boolean locallyClosed = completed != null ? session.isSocketCloseRequested() : session.closeInitiated();
          if (!locallyClosed)
          {
            // We did not initiate the close on our side, log an error message.
            logger.error(WARN_REPLICATION_SERVER_BADLY_DISCONNECTED,
                serverId, baseDN, previousRsServerID, rs.replicationServer);
          }

          if (!reconnectOnFailure)
          {
            break; // does not seem necessary to explicitly disconnect ..
          }

          reStart(session, true, completed);
        }
      }
    }
    if (plannedSwitch != null)
    {
      finishPlannedSwitch(plannedSwitch.session);
    }
    return null;
  }

  private void switchReplicationServer(Session session, String fallbackURL)
  {
    final PlannedSwitch pending = new PlannedSwitch(session, fallbackURL);
    if (session.getProtocolVersion() < REPLICATION_PROTOCOL_V4)
    {
      if (canStartPlannedSwitch(fallbackURL))
      {
        reStart(session, true, pending);
      }
      return;
    }

    final long timeout = Session.plannedSwitchTimeoutMillis(MultimasterReplication.getConnectionTimeoutMS());
    synchronized (startStopLock)
    {
      // Order an optional switch against a domain stop, which may need to publish on this session.
      if (!canStartPlannedSwitch(fallbackURL))
      {
        return;
      }
      pending.watchdog = startSwitchWatchdog(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout), "stop", () -> {
        if (pending.completed.compareAndSet(false, true))
        {
          abortPlannedSwitch(session, new SocketTimeoutException("Timed out closing the old replication session"));
        }
      });
      plannedSwitch = pending;

      // The old RS can be writing to this DS while it reads our final StopMsg.
      // Keep the receiver running even if writing the StopMsg blocks.
      if (session.closeForSwitch(send -> {
        final DirectoryThread sender = new DirectoryThread(send,
            "Replication switch from " + session.getReadableRemoteAddress());
        sender.setDaemon(true);
        sender.start();
      }))
      {
        return;
      }
      finishPlannedSwitch(session);
    }

    if (!session.isClosingForShutdown())
    {
      reStart(session, true, pending);
    }
  }

  private boolean canStartPlannedSwitch(String fallbackURL)
  {
    final DirectoryServer server = DirectoryServer.getInstance();
    return !server.isShuttingDown() && !server.getServerContext().getCronExecutorService().isShutdown()
        && (fallbackURL == null || canRetryFailover());
  }

  private DirectoryThread startSwitchWatchdog(long deadline, String stage, Runnable onTimeout)
  {
    // Both the old stop exchange and the provisional handshake can outlive cron during shutdown.
    final DirectoryThread watchdog = new DirectoryThread(() -> {
      try
      {
        TimeUnit.NANOSECONDS.sleep(deadline - System.nanoTime());
      }
      catch (InterruptedException e)
      {
        Thread.currentThread().interrupt();
        return;
      }
      onTimeout.run();
    }, "Replica DS(" + getServerId() + ") watchdog of the switch " + stage + " for " + getBaseDN());
    watchdog.setDaemon(true);
    watchdog.start();
    return watchdog;
  }

  private PlannedSwitch finishPlannedSwitch(Session session)
  {
    final PlannedSwitch completed = plannedSwitch;
    if (completed == null || completed.session != session)
    {
      return null;
    }
    completed.completed.set(true);
    completed.watchdog.interrupt();
    plannedSwitch = null;
    return completed;
  }

  private void abortPlannedSwitch(Session session, SocketTimeoutException cause)
  {
    if (session.isSocketCloseRequested())
    {
      return;
    }
    logger.warn(LocalizableMessage.raw("Timed out switching from replication server %s for domain \"%s\".",
        session.getReadableRemoteAddress(), getBaseDN()));
    session.abort(cause);
  }

  /**
   * Gets the States of all the Replicas currently in the Topology. When this
   * method is called, a Monitoring message will be sent to the Replication
   * Server to which this domain is currently connected so that it computes a
   * table containing information about all Directory Servers in the topology.
   * This Computation involves communications will all the servers currently
   * connected and
   *
   * @return The States of all Replicas in the topology (except us)
   */
  public Map<Integer, ServerState> getReplicaStates()
  {
    monitorResponse.set(false);

    // publish Monitor Request LocalizableMessage to the Replication Server
    publish(new MonitorRequestMsg(getServerId(), getRsServerId()));

    // wait for Response up to 10 seconds.
    try
    {
      synchronized (monitorResponse)
      {
        if (!monitorResponse.get())
        {
          monitorResponse.wait(10000);
        }
      }
    } catch (InterruptedException e)
    {
      Thread.currentThread().interrupt();
    }
    return replicaStates;
  }

  /** Returns credit when the caller receives and replays updates directly through this broker. */
  public void updateWindowAfterReplay()
  {
    connectedRS.get().returnReceiveWindowCredit();
  }

  /**
   * Stops a domain with untrusted data state. No offline CSN is announced and buffered messages
   * are discarded rather than drained to the peer. A later configuration change cannot restart it.
   */
  void stopPermanently()
  {
    permanentlyStopped = true;
    final Session session = connectedRS.get().session;
    if (session != null)
    {
      session.abort(new IOException("The total update could not restore its backend state"));
    }
    stop();
  }

  /** Returns whether this broker has been permanently stopped following an import failure. */
  boolean isPermanentlyStopped()
  {
    return permanentlyStopped;
  }

  /** Stop the server. */
  public void stop()
  {
    stop(true);
  }

  /**
   * Stops an aborted import on its listener without waiting for credit that only that listener
   * can receive. The next enable may start a new session; no offline CSN is announced.
   * An ECL-enabled replica therefore leaves its last known CSN in the replication server's
   * consistency point, as on an abrupt disconnect: new change-number assignment can stall across
   * its ECL-enabled domains until this replica reconnects and advances that CSN. Having send credit
   * alone would not make an offline announcement safe here: its locks or socket write can still block.
   */
  void stopAfterAbortedImport()
  {
    stop(false);
  }

  /** Stops the broker and gives the old RS time to release the DS registration before restarting. */
  void stopForRestart()
  {
    stop(true, true);
  }

  private void stop(boolean announceOffline)
  {
    stop(announceOffline, false);
  }

  private void stop(boolean announceOffline, boolean restarting)
  {
    if (logger.isTraceEnabled() && !shutdown)
    {
      debugInfo("is stopping and will close the connection to RS(" + getRsServerId() + ")");
    }
    final StopInProgress stop;
    final boolean newStop;
    pendingStopRequests.incrementAndGet();
    synchronized (startStopLock)
    {
      pendingStopRequests.decrementAndGet();
      preferredServerAwaitingConnection = null;
      cancelPreferredServerRetry();
      if (shutdown)
      {
        return;
      }
      // A stop which overlaps one in progress keeps its deadlines and what it gave up.
      newStop = stopping == null;
      if (newStop)
      {
        stopping = new StopInProgress(MultimasterReplication.getConnectionTimeoutMS());
      }
      stop = stopping;
    }

    try
    {
      // In the try: a watchdog which cannot be started must not leave the broker stopping either.
      if (newStop && stop.bounded && announceOffline)
      {
        new DirectoryThread(() -> endWhatStillHoldsTheStop(stop),
            "Replica DS(" + getServerId() + ") watchdog of the stop for domain \"" + getBaseDN() + "\"")
            .start();
      }
      if (!announceOffline)
      {
        synchronized (stop)
        {
          if (!stop.ended)
          {
            // End blocked writes too: closing in order could wait for the peer to read forever.
            // stop.end() takes this monitor, so this close cannot reach a later session.
            stop.gaveUp = true;
            close(stop.replacementSocket);
            final Session session = connectedRS.get().session;
            if (session != null)
            {
              session.abort(new IOException("The total update preparation left its backend unavailable"));
            }
          }
        }
      }
      else if (!permanentlyStopped)
      {
        domain.publishReplicaOfflineMsg();
        if (restarting && newStop && !stop.gaveUp)
        {
          awaitRestartStopReply(stop);
        }
      }
    }
    finally
    {
      // A broker left running as a stopping one would give up every publish which waits for credit.
      synchronized (startStopLock)
      {
        try
        {
          shutdown = true;
          setConnectedRS(ConnectedRS.stopped());
          stopRSHeartBeatMonitoring();
          stopChangeTimeHeartBeatPublishing();
          deregisterReplicationMonitor();
        }
        finally
        {
          // Under the lock, so that no start() opens a session which this stop could still close.
          stop.end();
        }
      }
    }
  }

  private void awaitRestartStopReply(StopInProgress stop)
  {
    final Session session = connectedRS.get().session;
    if (session == null || session.getProtocolVersion() < REPLICATION_PROTOCOL_V4)
    {
      return;
    }
    final long deadline = stop.bounded ? stop.writeDeadline : System.nanoTime()
        + TimeUnit.MILLISECONDS.toNanos(Session.plannedSwitchTimeoutMillis(0));
    // Keep the receiver running while the publisher drains and sends the final frame.
    if (deadline - System.nanoTime() > 0 && session.closeForShutdown(send -> {
      final DirectoryThread sender = new DirectoryThread(send, "Stopping " + session.getName() + " for restart");
      sender.setDaemon(true);
      sender.start();
    }))
    {
      session.awaitShutdownExchange(deadline);
    }
  }

  /**
   * Waits for the stop provided to end, and closes the session if the stop is still held once it is
   * past its {@link StopInProgress#writeDeadline}.
   * <p>
   * A publish which waits for credit gives up by itself once the stop is past its credit deadline,
   * and the stop then ends the session in order. What holds the stop long after that is a write the
   * replication server does not read - of a change which got its credit, of a window probe, of the
   * StopMsg which ends the session - or a lock which such a write holds: the lock of the pending
   * changes, which the replica offline message needs, the lock of the connection phase, or the lock
   * of the writes of the session, which a close of a session with no error takes. A socket write
   * has no timeout, and returns only once the peer reads or the socket is closed: the session is
   * closed here as a failed one, without that lock - see {@link Session#abort(IOException)}. The
   * give-up is marked first, so that a publish whose write then fails returns rather than retries,
   * and no session is opened again for the stop.
   * <p>
   * The close is made under the monitor of the stop, which {@link StopInProgress#end()} takes, and
   * stop() ends before start() can run again: the session closed here is never one of a broker
   * started again.
   */
  private void endWhatStillHoldsTheStop(final StopInProgress stop)
  {
    synchronized (stop)
    {
      long left;
      while (!stop.ended && (left = stop.writeDeadline - System.nanoTime()) > 0)
      {
        try
        {
          TimeUnit.NANOSECONDS.timedWait(stop, left);
        }
        catch (InterruptedException e)
        {
          // Only a shutdown of the server interrupts this thread: the stop is left to itself.
          Thread.currentThread().interrupt();
          return;
        }
      }
      if (stop.ended)
      {
        return;
      }

      stop.gaveUp = true;
      // The replacement's socket is still private until both handshake phases finish.
      close(stop.replacementSocket);
      /*
       * Read after the mark: a connection under way leaves no session to close here, and publish()
       * writes nothing to the one it then opens, as it reads the mark again under the lock that
       * connection holds. The stop closes that session as it ends.
       */
      final ConnectedRS rs = connectedRS.get();
      if (rs.session != null)
      {
        logger.warn(LocalizableMessage.raw("The stop of the replication domain %s of directory "
            + "server %d still waits for its replication server RS(%d) at %s after %d ms, twice "
            + "the connection timeout: its session is closed as a failed one, and nothing more is "
            + "written to it",
            getBaseDN(), getServerId(), rs.getServerId(), rs.replicationServer,
            2 * stop.connectionTimeoutMS));
        rs.session.abort(new IOException("The stop of the domain gave the replication server "
            + 2 * stop.connectionTimeoutMS + " ms to take what was written to the session"));
      }
    }
  }

  /**
   * Set a timeout value.
   * With this option set to a non-zero value, calls to the receive() method
   * block for only this amount of time after which a
   * java.net.SocketTimeoutException is raised.
   * The Broker is valid and usable even after such an Exception is raised.
   *
   * @param timeout the specified timeout, in milliseconds.
   * @throws SocketException if there is an error in the underlying protocol,
   *         such as a TCP error.
   */
  public void setSoTimeout(int timeout) throws SocketException
  {
    this.timeout = timeout;
    final Session session = connectedRS.get().session;
    if (session != null)
    {
      session.setSoTimeout(timeout);
    }
  }

  /**
   * Get the host and port of the replicationServer to which this broker is currently connected.
   *
   * @return the host and port of the replicationServer to which this domain is currently connected.
   */
  public HostPort getReplicationServer()
  {
    return connectedRS.get().replicationServer;
  }

  /**
   * Get the maximum receive window size.
   *
   * @return The maximum receive window size.
   */
  public int getMaxRcvWindow()
  {
    final ConnectedRS current = connectedRS.get();
    return current.isConnected() ? current.receiveWindowSize : config.getWindowSize();
  }

  /**
   * Get the current receive window size.
   *
   * @return The current receive window size.
   */
  public int getCurrentRcvWindow()
  {
    final ConnectedRS current = connectedRS.get();
    return current.isConnected() ? current.receiveCredits : config.getWindowSize();
  }

  /**
   * Get the maximum send window size.
   *
   * @return The maximum send window size.
   */
  public int getMaxSendWindow()
  {
    return maxSendWindow;
  }

  /**
   * Get the current send window size.
   *
   * @return The current send window size.
   */
  public int getCurrentSendWindow()
  {
    if (isConnected())
    {
      return sendWindow.availablePermits();
    }
    return 0;
  }

  /**
   * Get the number of times the connection was lost.
   * @return The number of times the connection was lost.
   */
  public int getNumLostConnections()
  {
    return numLostConnections;
  }

  /**
   * Change some configuration parameters.
   *
   * @param newConfig  The new config to use.
   * @return                    A boolean indicating if the changes
   *                            requires to restart the service.
   */
  boolean changeConfig(ReplicationDomainCfg newConfig)
  {
    // These parameters needs to be renegotiated with the ReplicationServer
    // so if they have changed, that requires restarting the session with
    // the ReplicationServer.
    // A new session is necessary only when information regarding
    // the connection is modified
    final boolean serversChanged = !newConfig.getReplicationServer().equals(config.getReplicationServer());
    final ConnectedRS current = connectedRS.get();
    if (serversChanged)
    {
      preferredServerOnRestart.set(current.isConnected() && current.getGroupId() == newConfig.getGroupId()
          && newConfig.getReplicationServer().contains(current.rsInfo.getServerURL()) ? current.rsInfo : null);
    }
    boolean needToRestartSession =
        serversChanged || newConfig.getWindowSize() != config.getWindowSize()
        || newConfig.getHeartbeatInterval() != config.getHeartbeatInterval()
        || newConfig.getGroupId() != config.getGroupId();

    this.config = newConfig;

    return needToRestartSession;
  }

  /**
   * Get the version of the replication protocol.
   * @return The version of the replication protocol.
   */
  public short getProtocolVersion()
  {
    final Session session = connectedRS.get().session;
    return session != null ? session.getProtocolVersion() : ProtocolVersion.getCurrentVersion();
  }

  /**
   * Check if the broker is connected to a ReplicationServer and therefore
   * ready to received and send Replication Messages.
   *
   * @return true if the server is connected, false if not.
   */
  public boolean isConnected()
  {
    return connectedRS.get().isConnected();
  }

  /**
   * Determine whether the connection to the replication server is encrypted.
   * @return true if the connection is encrypted, false otherwise.
   */
  public boolean isSessionEncrypted()
  {
    final Session session = connectedRS.get().session;
    return session != null ? session.isEncrypted() : false;
  }

  /**
   * Signals the RS we just entered a new status.
   * @param newStatus The status the local DS just entered
   */
  public void signalStatusChange(ServerStatus newStatus)
  {
    try
    {
      connectedRS.get().session.publish(
          new ChangeStatusMsg(ServerStatus.INVALID_STATUS, newStatus));
    } catch (IOException ex)
    {
      logger.error(ERR_EXCEPTION_SENDING_CS, getBaseDN(), getServerId(),
          ex.getLocalizedMessage() + " " + stackTraceToSingleLineString(ex));
    }
  }

  /**
   * Gets the info for DSs in the topology (except us).
   * @return The info for DSs in the topology (except us)
   */
  public Map<Integer, DSInfo> getReplicaInfos()
  {
    return topology.get().replicaInfos;
  }

  /**
   * Gets the info for RSs in the topology (except the one we are connected
   * to).
   * @return The info for RSs in the topology (except the one we are connected
   * to)
   */
  public List<RSInfo> getRsInfos()
  {
    return toRSInfos(topology.get().rsInfos);
  }

  private List<RSInfo> toRSInfos(Map<Integer, ReplicationServerInfo> rsInfos)
  {
    final List<RSInfo> result = new ArrayList<>();
    for (ReplicationServerInfo rsInfo : rsInfos.values())
    {
      result.add(rsInfo.toRSInfo());
    }
    return result;
  }

  /**
   * Processes an incoming TopologyMsg.
   * Updates the structures for the local view of the topology.
   *
   * @param topoMsg
   *          The topology information received from RS.
   * @param rsServerId
   *          the serverId to use for the connectedDS
   */
  private void receiveTopo(TopologyMsg topoMsg, int rsServerId)
  {
    final Topology newTopo = computeNewTopology(topoMsg, rsServerId);
    for (DSInfo dsInfo : newTopo.replicaInfos.values())
    {
      domain.setEclIncludes(dsInfo.getDsId(), dsInfo.getEclIncludes(), dsInfo
          .getEclIncludesForDeletes());
    }
  }

  private Topology computeNewTopology(TopologyMsg topoMsg, int rsServerId)
  {
    Topology oldTopo;
    Topology newTopo;
    do
    {
      oldTopo = topology.get();
      newTopo = new Topology(topoMsg, getServerId(), rsServerId,
              getReplicationServerUrls(), oldTopo.rsInfos);
    }
    while (!topology.compareAndSet(oldTopo, newTopo));

    if (logger.isTraceEnabled())
    {
      final StringBuilder sb = topologyChange(rsServerId, oldTopo, newTopo);
      sb.append(" received TopologyMsg=").append(topoMsg);
      debugInfo(sb);
    }
    return newTopo;
  }

  /** Contains the last known state of the replication topology. */
  static final class Topology
  {
    /** The RS's serverId that this DS was connected to when this topology state was computed. */
    private final int rsServerId;
    /**
     * Info for other DSs.
     * <p>
     * Warning: does not contain info for us (for our server id)
     */
    final Map<Integer, DSInfo> replicaInfos;
    /**
     * The map of replication server info initialized at connection time and
     * regularly updated. This is used to decide to which best suitable
     * replication server one wants to connect. Key: replication server id
     * Value: replication server info for the matching replication server id
     */
    final Map<Integer, ReplicationServerInfo> rsInfos;

    private Topology()
    {
      this.rsServerId = -1;
      this.replicaInfos = Collections.emptyMap();
      this.rsInfos = Collections.emptyMap();
    }

    /**
     * Constructor to use when only the RSInfos need to be recomputed.
     *
     * @param dsInfosToKeep
     *          the DSInfos that will be stored as is
     * @param newRSInfos
     *          the new RSInfos from which to compute the new topology
     * @param dsServerId
     *          the DS serverId
     * @param rsServerId
     *          the current connected RS serverId
     * @param configuredReplicationServerUrls
     *          the configured replication server URLs
     * @param previousRsInfos
     *          the RSInfos computed in the previous Topology object
     */
    Topology(Map<Integer, DSInfo> dsInfosToKeep, List<RSInfo> newRSInfos,
        int dsServerId, int rsServerId,
        Set<String> configuredReplicationServerUrls,
        Map<Integer, ReplicationServerInfo> previousRsInfos)
    {
      this.rsServerId = rsServerId;
      this.replicaInfos = dsInfosToKeep == null
          ? Collections.<Integer, DSInfo>emptyMap() : dsInfosToKeep;
      this.rsInfos = computeRSInfos(dsServerId, newRSInfos,
          previousRsInfos, configuredReplicationServerUrls);
    }

    /**
     * Constructor to use when a new TopologyMsg has been received.
     *
     * @param topoMsg
     *          the topology message containing the new DSInfos and RSInfos from
     *          which to compute the new topology
     * @param dsServerId
     *          the DS serverId
     * @param rsServerId
     *          the current connected RS serverId
     * @param configuredReplicationServerUrls
     *          the configured replication server URLs
     * @param previousRsInfos
     *          the RSInfos computed in the previous Topology object
     */
    Topology(TopologyMsg topoMsg, int dsServerId,
        int rsServerId, Set<String> configuredReplicationServerUrls,
        Map<Integer, ReplicationServerInfo> previousRsInfos)
    {
      this.rsServerId = rsServerId;
      this.replicaInfos = removeThisDs(topoMsg.getReplicaInfos(), dsServerId);
      this.rsInfos = computeRSInfos(dsServerId, topoMsg.getRsInfos(),
          previousRsInfos, configuredReplicationServerUrls);
    }

    private Map<Integer, DSInfo> removeThisDs(Map<Integer, DSInfo> dsInfos,
        int dsServerId)
    {
      final Map<Integer, DSInfo> copy = new HashMap<>(dsInfos);
      copy.remove(dsServerId);
      return Collections.unmodifiableMap(copy);
    }

    private Map<Integer, ReplicationServerInfo> computeRSInfos(
        int dsServerId, List<RSInfo> newRsInfos,
        Map<Integer, ReplicationServerInfo> previousRsInfos,
        Set<String> configuredReplicationServerUrls)
    {
      final Map<Integer, ReplicationServerInfo> results = new HashMap<>(previousRsInfos);

      // Update replication server info list with the received topology info
      final Set<Integer> rssToKeep = new HashSet<>();
      for (RSInfo newRSInfo : newRsInfos)
      {
        final int rsId = newRSInfo.getId();
        rssToKeep.add(rsId); // Mark this server as still existing
        Set<Integer> connectedDSs =
            computeDSsConnectedTo(rsId, dsServerId);
        ReplicationServerInfo rsInfo = results.get(rsId);
        if (rsInfo == null)
        {
          // New replication server, create info for it add it to the list
          rsInfo = new ReplicationServerInfo(newRSInfo, connectedDSs);
          setLocallyConfiguredFlag(rsInfo, configuredReplicationServerUrls);
          results.put(rsId, rsInfo);
        }
        else
        {
          // Update the existing info for the replication server
          rsInfo.update(newRSInfo, connectedDSs);
          updateLocallyConfiguredFlag(rsInfo, newRSInfo.getServerUrl(),
              configuredReplicationServerUrls, dsServerId);
        }
      }

      // Remove any replication server that may have disappeared from the
      // topology
      results.keySet().retainAll(rssToKeep);

      return Collections.unmodifiableMap(results);
    }

    /** Computes the list of DSs connected to a particular RS. */
    private Set<Integer> computeDSsConnectedTo(int rsId, int dsServerId)
    {
      final Set<Integer> connectedDSs = new HashSet<>();
      if (rsServerId == rsId)
      {
        /*
         * If we are computing connected DSs for the RS we are connected to, we
         * should count the local DS as the DSInfo of the local DS is not sent
         * by the replication server in the topology message. We must count
         * ourselves as a connected server.
         */
        connectedDSs.add(dsServerId);
      }

      for (DSInfo dsInfo : replicaInfos.values())
      {
        if (dsInfo.getRsId() == rsId)
        {
          connectedDSs.add(dsInfo.getDsId());
        }
      }

      return connectedDSs;
    }

    /**
     * Sets the locally configured flag for the passed ReplicationServerInfo
     * object, analyzing the local configuration.
     *
     * @param rsInfo
     *          the Replication server to check and update
     * @param configuredReplicationServerUrls
     */
    private void setLocallyConfiguredFlag(ReplicationServerInfo rsInfo,
        Set<String> configuredReplicationServerUrls)
    {
      // Determine if the passed ReplicationServerInfo has a URL that is present
      // in the locally configured replication servers
      String rsUrl = rsInfo.getServerURL();
      if (rsUrl == null)
      {
        // The ReplicationServerInfo has been generated from a server with
        // no URL in TopologyMsg (i.e: with replication protocol version < 4):
        // ignore this server as we do not know how to connect to it
        rsInfo.setLocallyConfigured(false);
        return;
      }
      final String serverUrl =
          findEquivalentConfiguredUrl(rsUrl, configuredReplicationServerUrls);
      if (serverUrl != null)
      {
        // This RS is locally configured, mark this
        rsInfo.setLocallyConfigured(true);
        rsInfo.setServerURL(serverUrl);
        return;
      }
      rsInfo.setLocallyConfigured(false);
    }

    /**
     * Sets the locally configured flag for a ReplicationServerInfo object the
     * previous topology already had: the configured replication servers may
     * have changed since its flag was set.
     * <p>
     * The server is locally configured when the URL it is known with, or the
     * one it now comes with, is a configured one. This needs no host name
     * resolution, unlike setLocallyConfiguredFlag(): a server found
     * locally configured is known with the configured URL, and a phase-one
     * handshake names a server with the configured URL it reached it at. So a
     * resolution failing for a moment cannot take the flag from a server known
     * with a configured URL.
     * <p>
     * A server which has the flag, but whose URL the configured ones no longer
     * have, is checked once more, resolving host names, with the URL it is known
     * with and then with the one it comes with, which is the URL a new server is
     * checked with: the configured URL may only have been written another way,
     * and the restart of the session which a change of the configuration asks
     * for is refused while a total update into this replica runs. A server found
     * so is known with the configured URL from then on; any other loses the
     * flag, keeps the URL it is known with, and is not resolved again. A
     * resolution failing at that moment takes the flag.
     *
     * @param rsInfo
     *          the Replication server to check and update
     * @param newServerUrl
     *          the URL the server comes with in the new topology
     * @param configuredReplicationServerUrls
     *          the configured replication server URLs
     * @param dsServerId
     *          the server id of the local DS, for the trace
     */
    private void updateLocallyConfiguredFlag(ReplicationServerInfo rsInfo,
        String newServerUrl, Set<String> configuredReplicationServerUrls,
        int dsServerId)
    {
      final boolean wasLocallyConfigured = rsInfo.isLocallyConfigured();
      final String knownServerUrl = rsInfo.getServerURL();
      if (isConfigured(knownServerUrl, configuredReplicationServerUrls))
      {
        rsInfo.setLocallyConfigured(true);
      }
      else if (isConfigured(newServerUrl, configuredReplicationServerUrls))
      {
        rsInfo.setLocallyConfigured(true);
        rsInfo.setServerURL(newServerUrl);
      }
      else if (wasLocallyConfigured)
      {
        String configuredUrl = findEquivalentConfiguredUrl(knownServerUrl,
            configuredReplicationServerUrls);
        if (configuredUrl == null
            && !Objects.equals(newServerUrl, knownServerUrl))
        {
          configuredUrl = findEquivalentConfiguredUrl(newServerUrl,
              configuredReplicationServerUrls);
        }
        rsInfo.setLocallyConfigured(configuredUrl != null);
        if (configuredUrl != null)
        {
          rsInfo.setServerURL(configuredUrl);
        }
      }
      else
      {
        rsInfo.setLocallyConfigured(false);
      }

      // The previous topology holds the same object, so its comparison with the
      // new one cannot show this change
      if (logger.isTraceEnabled()
          && (wasLocallyConfigured != rsInfo.isLocallyConfigured()
              || !Objects.equals(knownServerUrl, rsInfo.getServerURL())))
      {
        logger.trace("RS(%d) on DS(%d): locally configured %s -> %s, URL %s -> %s",
            rsInfo.getServerId(), dsServerId, wasLocallyConfigured,
            rsInfo.isLocallyConfigured(), knownServerUrl, rsInfo.getServerURL());
      }
    }

    private boolean isConfigured(String rsUrl,
        Set<String> configuredReplicationServerUrls)
    {
      // A server with no URL (protocol version < 4) cannot be connected to
      return rsUrl != null && configuredReplicationServerUrls.contains(rsUrl);
    }

    /**
     * Returns the configured replication server URL which names the same server
     * as the passed URL, resolving host names.
     *
     * @param rsUrl
     *          the URL of the server, or null if it has none
     * @param configuredReplicationServerUrls
     *          the configured replication server URLs
     * @return the configured URL which names the same server, or null if none
     *         does or if the server has no URL
     */
    private String findEquivalentConfiguredUrl(String rsUrl,
        Set<String> configuredReplicationServerUrls)
    {
      if (rsUrl != null)
      {
        for (String serverUrl : configuredReplicationServerUrls)
        {
          if (isSameReplicationServerUrl(serverUrl, rsUrl))
          {
            return serverUrl;
          }
        }
      }
      return null;
    }

    @Override
    public boolean equals(Object obj)
    {
      if (this == obj)
      {
        return true;
      }
      if (obj == null || getClass() != obj.getClass())
      {
        return false;
      }
      final Topology other = (Topology) obj;
      return rsServerId == other.rsServerId
          && Objects.equals(replicaInfos, other.replicaInfos)
          && Objects.equals(rsInfos, other.rsInfos)
          && urlsEqual1(replicaInfos, other.replicaInfos)
          && urlsEqual2(rsInfos, other.rsInfos);
    }

    private boolean urlsEqual1(Map<Integer, DSInfo> replicaInfos1,
        Map<Integer, DSInfo> replicaInfos2)
    {
      for (Entry<Integer, DSInfo> entry : replicaInfos1.entrySet())
      {
        DSInfo dsInfo = replicaInfos2.get(entry.getKey());
        if (!Objects.equals(entry.getValue().getDsUrl(), dsInfo.getDsUrl()))
        {
          return false;
        }
      }
      return true;
    }

    private boolean urlsEqual2(Map<Integer, ReplicationServerInfo> rsInfos1,
        Map<Integer, ReplicationServerInfo> rsInfos2)
    {
      for (Entry<Integer, ReplicationServerInfo> entry : rsInfos1.entrySet())
      {
        ReplicationServerInfo rsInfo = rsInfos2.get(entry.getKey());
        if (!Objects.equals(entry.getValue().getServerURL(), rsInfo.getServerURL()))
        {
          return false;
        }
      }
      return true;
    }

    @Override
    public int hashCode()
    {
      final int prime = 31;
      int result = 1;
      result = prime * result + rsServerId;
      result = prime * result
          + (replicaInfos == null ? 0 : replicaInfos.hashCode());
      result = prime * result + (rsInfos == null ? 0 : rsInfos.hashCode());
      return result;
    }

    @Override
    public String toString()
    {
      return getClass().getSimpleName()
          + " rsServerId=" + rsServerId
          + ", replicaInfos=" + replicaInfos.values()
          + ", rsInfos=" + rsInfos.values();
    }
  }

  /**
   * Check if the broker could not find any Replication Server and therefore
   * connection attempt failed.
   *
   * @return true if the server could not connect to any Replication Server.
   */
  boolean hasConnectionError()
  {
    return connectionError;
  }

  /** Starts publishing to the RS the current timestamp used in this server. */
  private void startChangeTimeHeartBeatPublishing(ConnectedRS rs)
  {
    // Start a CSN heartbeat thread.
    long changeTimeHeartbeatInterval = config.getChangetimeHeartbeatInterval();
    if (changeTimeHeartbeatInterval > 0)
    {
      final String threadName = "Replica DS(" + getServerId()
              + ") change time heartbeat publisher for domain \"" + getBaseDN()
              + "\" to RS(" + rs.getServerId() + ") at " + rs.replicationServer;

      ctHeartbeatPublisherThread = new CTHeartbeatPublisherThread(
          threadName, rs.session, changeTimeHeartbeatInterval, getServerId());
      ctHeartbeatPublisherThread.start();
    }
    else if (logger.isTraceEnabled())
    {
      debugInfo("is not configured to send CSN heartbeat interval");
    }
  }

  /** Stops publishing to the RS the current timestamp used in this server. */
  private synchronized void stopChangeTimeHeartBeatPublishing()
  {
    if (ctHeartbeatPublisherThread != null)
    {
      ctHeartbeatPublisherThread.shutdown();
      ctHeartbeatPublisherThread = null;
    }
  }

  /**
   * Sets the recovery state when a session requests missing changes or their publication completes.
   * @param required whether the session is waiting for its missing changes
   */
  public void setRecoveryRequired(boolean required)
  {
    setRecoveryState(required ? RecoveryState.RUNNING : RecoveryState.READY);
  }

  /** The publisher exited with changes still missing. Only a successful recovery releases the fence. */
  public void recoveryAborted()
  {
    setRecoveryState(RecoveryState.ABORTED);
  }

  private void setRecoveryState(RecoveryState state)
  {
    synchronized (recoveryMonitor)
    {
      recoveryState = state;
      recoveryMonitor.notifyAll();
    }
  }

  private boolean awaitRecoveryForStop(StopInProgress stop) throws InterruptedException
  {
    synchronized (recoveryMonitor)
    {
      while (recoveryState == RecoveryState.RUNNING && !stop.gaveUp)
      {
        if (stop.bounded)
        {
          final long left = stop.writeDeadline - System.nanoTime();
          if (left <= 0)
          {
            return false;
          }
          TimeUnit.NANOSECONDS.timedWait(recoveryMonitor, left);
        }
        else
        {
          recoveryMonitor.wait();
        }
      }
      return recoveryState == RecoveryState.READY && !stop.gaveUp;
    }
  }

  /**
   * Returns whether the broker is shutting down.
   * @return whether the broker is shutting down.
   */
  boolean shuttingDown()
  {
    return shutdown || permanentlyStopped;
  }

  /**
   * Returns the local address of this replication domain, or the empty string
   * if it is not yet connected.
   *
   * @return The local address.
   */
  HostPort getLocalUrl()
  {
    final Session session = connectedRS.get().session;
    return session != null ? session.getLocalUrl() : new HostPort(null, 0);
  }

  /**
   * Returns the replication monitor instance name associated with this broker.
   *
   * @return The replication monitor instance name.
   */
  String getReplicationMonitorInstanceName()
  {
    // Only invoked by replication domain so always non-null.
    return monitor.getMonitorInstanceName();
  }

  /**
   * Updates the currently connected replication server reference.
   * <p>
   * If the new replication server differs from the previous one, this method will:
   * <ul>
   * <li>deregister the replication monitor associated with the old server,
   * <li>close the old replication session,
   * <li>and register a replication monitor for the new server.
   *
   * @param newRS The new {@link ConnectedRS} instance to set as the currently connected replication server.
   * @return The newly set {@link ConnectedRS} instance.
   */
  private ConnectedRS setConnectedRS(final ConnectedRS newRS)
  {
    ConnectedRS oldRS = connectedRS.get();
    if (!oldRS.equals(newRS))
    {
      // monitor name is changing, deregister before registering again
      deregisterReplicationMonitor();
      if (oldRS.isConnected())
      {
        oldRS.session.close();
      }
      connectedRS.set(newRS);
      registerReplicationMonitor();
    }
    return newRS;
  }

  /**
   * Must be invoked each time the session changes because, the monitor name is
   * dynamically created with the session name, while monitor registration is
   * static.
   *
   * @see #monitor
   */
  private void registerReplicationMonitor()
  {
    // The monitor should not be registered if this is a unit test
    // because the replication domain is null.
    if (monitor != null)
    {
      DirectoryServer.registerMonitorProvider(monitor);
    }
  }

  private void deregisterReplicationMonitor()
  {
    // The monitor should not be deregistered if this is a unit test
    // because the replication domain is null.
    if (monitor != null)
    {
      DirectoryServer.deregisterMonitorProvider(monitor);
    }
  }

  @Override
  public String toString()
  {
    final StringBuilder sb = new StringBuilder();
    sb.append(getClass().getSimpleName())
      .append(" \"").append(getBaseDN()).append(" ")
      .append(getServerId()).append("\",")
      .append(" groupId=").append(getGroupId())
      .append(", genId=").append(getGenerationID())
      .append(", ");
    connectedRS.get().toString(sb);
    return sb.toString();
  }

  private void debugInfo(CharSequence message)
  {
    logger.trace(getClass().getSimpleName() + " for baseDN=" + getBaseDN()
        + " and serverId=" + getServerId() + ": " + message);
  }
}
