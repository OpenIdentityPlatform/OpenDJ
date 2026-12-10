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
package org.opends.server.replication.plugin;

import static org.forgerock.opendj.ldap.ResultCode.*;
import static org.opends.messages.ReplicationMessages.*;
import static org.opends.messages.ToolMessages.*;
import static org.opends.server.config.ConfigConstants.*;
import static org.opends.server.protocols.internal.InternalClientConnection.*;
import static org.opends.server.protocols.internal.Requests.*;
import static org.opends.server.replication.plugin.EntryHistorical.*;
import static org.opends.server.replication.protocol.OperationContext.*;
import static org.opends.server.util.CollectionUtils.*;
import static org.opends.server.util.ServerConstants.*;
import static org.opends.server.util.StaticUtils.*;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.TreeMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

import net.jcip.annotations.GuardedBy;

import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.i18n.LocalizedIllegalArgumentException;
import org.forgerock.i18n.slf4j.LocalizedLogger;
import org.forgerock.opendj.adapter.server3x.Converters;
import org.forgerock.opendj.config.server.ConfigChangeResult;
import org.forgerock.opendj.config.server.ConfigException;
import org.forgerock.opendj.config.server.ConfigurationChangeListener;
import org.forgerock.opendj.ldap.AVA;
import org.forgerock.opendj.ldap.ByteString;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.ModificationType;
import org.forgerock.opendj.ldap.RDN;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.SearchScope;
import org.forgerock.opendj.ldap.schema.AttributeType;
import org.forgerock.opendj.ldap.schema.ObjectClass;
import org.forgerock.opendj.ldap.schema.Schema;
import org.forgerock.opendj.server.config.meta.ReplicationDomainCfgDefn.IsolationPolicy;
import org.forgerock.opendj.server.config.server.ExternalChangelogDomainCfg;
import org.forgerock.opendj.server.config.server.ReplicationDomainCfg;
import org.forgerock.util.annotations.VisibleForTesting;
import org.opends.server.api.AlertGenerator;
import org.opends.server.api.DirectoryThread;
import org.opends.server.api.LocalBackend;
import org.opends.server.api.LocalBackend.BackendOperation;
import org.opends.server.api.LocalBackendInitializationListener;
import org.opends.server.api.MonitorData;
import org.opends.server.api.ServerShutdownListener;
import org.opends.server.api.SynchronizationProvider;
import org.opends.server.backends.task.Task;
import org.opends.server.config.ConfigConstants;
import org.opends.server.config.ConfigurationHandler;
import org.opends.server.controls.PagedResultsControl;
import org.opends.server.core.AddOperation;
import org.opends.server.core.DeleteOperation;
import org.opends.server.core.DirectoryServer;
import org.opends.server.core.LockFileManager;
import org.opends.server.core.ModifyDNOperation;
import org.opends.server.core.ModifyDNOperationBasis;
import org.opends.server.core.ModifyOperation;
import org.opends.server.core.ModifyOperationBasis;
import org.opends.server.core.ServerContext;
import org.opends.server.protocols.internal.InternalClientConnection;
import org.opends.server.protocols.internal.InternalSearchListener;
import org.opends.server.protocols.internal.InternalSearchOperation;
import org.opends.server.protocols.internal.Requests;
import org.opends.server.protocols.internal.SearchRequest;
import org.opends.server.protocols.ldap.LDAPAttribute;
import org.opends.server.protocols.ldap.LDAPControl;
import org.opends.server.protocols.ldap.LDAPFilter;
import org.opends.server.protocols.ldap.LDAPModification;
import org.opends.server.replication.common.CSN;
import org.opends.server.replication.common.ServerState;
import org.opends.server.replication.common.ServerStatus;
import org.opends.server.replication.common.StatusMachineEvent;
import org.opends.server.replication.plugin.SessionRestartRequests.SessionRestart;
import org.opends.server.replication.protocol.AddContext;
import org.opends.server.replication.protocol.AddMsg;
import org.opends.server.replication.protocol.DeleteContext;
import org.opends.server.replication.protocol.DeleteMsg;
import org.opends.server.replication.protocol.LDAPUpdateMsg;
import org.opends.server.replication.protocol.ModifyContext;
import org.opends.server.replication.protocol.ModifyDNMsg;
import org.opends.server.replication.protocol.ModifyDnContext;
import org.opends.server.replication.protocol.ModifyMsg;
import org.opends.server.replication.protocol.OperationContext;
import org.opends.server.replication.protocol.ProtocolVersion;
import org.opends.server.replication.protocol.ReplicationMsg;
import org.opends.server.replication.protocol.RoutableMsg;
import org.opends.server.replication.protocol.Session;
import org.opends.server.replication.protocol.UpdateMsg;
import org.opends.server.replication.service.DSRSShutdownSync;
import org.opends.server.replication.service.ReplicationBroker;
import org.opends.server.replication.service.ReplicationDomain;
import org.opends.server.tasks.PurgeConflictsHistoricalTask;
import org.opends.server.tasks.TaskUtils;
import org.opends.server.types.AdditionalLogItem;
import org.opends.server.types.Attribute;
import org.opends.server.types.AttributeBuilder;
import org.opends.server.types.Attributes;
import org.opends.server.types.Control;
import org.opends.server.types.DirectoryException;
import org.opends.server.types.Entry;
import org.opends.server.types.ExistingFileBehavior;
import org.opends.server.types.LDIFExportConfig;
import org.opends.server.types.LDIFImportConfig;
import org.opends.server.types.LockManager;
import org.opends.server.types.Modification;
import org.opends.server.types.Operation;
import org.opends.server.types.OperationType;
import org.opends.server.types.RawModification;
import org.opends.server.types.SearchFilter;
import org.opends.server.types.SearchResultEntry;
import org.opends.server.types.SearchResultReference;
import org.opends.server.types.SynchronizationProviderResult;
import org.opends.server.types.operation.PluginOperation;
import org.opends.server.types.operation.PostOperationAddOperation;
import org.opends.server.types.operation.PostOperationDeleteOperation;
import org.opends.server.types.operation.PostOperationModifyDNOperation;
import org.opends.server.types.operation.PostOperationModifyOperation;
import org.opends.server.types.operation.PostOperationOperation;
import org.opends.server.types.operation.PreOperationAddOperation;
import org.opends.server.types.operation.PreOperationDeleteOperation;
import org.opends.server.types.operation.PreOperationModifyDNOperation;
import org.opends.server.types.operation.PreOperationModifyOperation;
import org.opends.server.util.LDIFReader;
import org.opends.server.util.TimeThread;
import org.opends.server.workflowelement.localbackend.LocalBackendModifyOperation;

/**
 *  This class implements the bulk part of the Directory Server side
 *  of the replication code.
 *  It contains the root method for publishing a change,
 *  processing a change received from the replicationServer service,
 *  handle conflict resolution,
 *  handle protocol messages from the replicationServer.
 * <p>
 * FIXME Move this class to org.opends.server.replication.service
 * or the equivalent package once this code is moved to a maven module.
 */
public final class LDAPReplicationDomain extends ReplicationDomain
       implements ConfigurationChangeListener<ReplicationDomainCfg>,
                  AlertGenerator, LocalBackendInitializationListener, ServerShutdownListener
{
  /**
   * Set of attributes that will return all the user attributes and the
   * replication related operational attributes when used in a search operation.
   */
  private static final Set<String> USER_AND_REPL_OPERATIONAL_ATTRS =
      newHashSet(HISTORICAL_ATTRIBUTE_NAME, ENTRYUUID_ATTRIBUTE_NAME, "*");

  /**
   * Initializing replication for the domain initiates backend finalization/initialization
   * This flag prevents the Replication Domain to disable/enable itself when
   * it is the event initiator
   */
  private volatile boolean ignoreBackendInitializationEvent;
  /** Exact backend whose enable may have been ignored while an aborted import was stopping. */
  private volatile String backendAwaitingInitialization;
  /** This domain must not resume against data whose post-import state could not be loaded. */
  private volatile boolean failedImportCleanup;

  private volatile boolean  serverShutdownRequested;

  @Override
  public String getShutdownListenerName() {
    return "LDAPReplicationDomain " + getBaseDN();
  }

  @Override
  public void processServerShutdown(LocalizableMessage reason) {
    serverShutdownRequested = true;
  }


  /**
   * This class is used in the session establishment phase
   * when no Replication Server with all the local changes has been found
   * and we therefore need to recover them.
   * A search is then performed on the database using this
   * internalSearchListener.
   */
  private class ScanSearchListener implements InternalSearchListener
  {
    private final CSN startCSN;
    private final CSN endCSN;
    /** What the search found, for the round which runs it alone: see {@link #replayOperations}. */
    private final NavigableMap<CSN, FakeOperation> found;

    public ScanSearchListener(CSN startCSN, CSN endCSN, NavigableMap<CSN, FakeOperation> found)
    {
      this.startCSN = startCSN;
      this.endCSN = endCSN;
      this.found = found;
    }

    @Override
    public void handleInternalSearchEntry(
        InternalSearchOperation searchOperation, SearchResultEntry searchEntry)
        throws DirectoryException
    {
      // Build the list of Operations that happened on this entry after startCSN
      // and up to endCSN and add them to the list of the round.
      // CSNs are ordered by time first, so the changes of the other replicas which this one
      // replayed fall in the range as well: they are left out, it is not for this replica to
      // publish them.
      // The end is part of the range, as it is of the search: the next range starts after it, so
      // a change numbered exactly the end would be in neither.
      Iterable<FakeOperation> updates =
        EntryHistorical.generateFakeOperations(searchEntry);

      for (FakeOperation op : updates)
      {
        CSN csn = op.getCSN();
        if (csn.getServerId() == getServerId()
            && csn.isNewerThan(startCSN) && !csn.isNewerThan(endCSN))
        {
          found.put(csn, op);
        }
      }
    }

    @Override
    public void handleInternalSearchReference(
        InternalSearchOperation searchOperation,
        SearchResultReference searchReference) throws DirectoryException
    {
       // Nothing to do.
    }
  }

  @Override
  public void performBackendPreInitializationProcessing(LocalBackend<?> backend) {
    // Nothing to do
  }

  @Override
  public void performBackendPostFinalizationProcessing(LocalBackend<?> backend) {
    // Nothing to do
  }

  @Override
  public void performBackendPostInitializationProcessing(LocalBackend<?> backend) {
    // The import invokes this callback on its listener. A concurrent disable may hold
    // serviceStateLock while joining that listener, so the outside guard is essential.
    // Backend configuration also holds a global lock: skip foreign domains before locking.
    if (!ignoreBackendInitializationEvent && isBackendForInitialization(backend))
    {
      synchronized (serviceStateLock)
      {
        if (!ignoreBackendInitializationEvent && disabled && isBackendForInitialization(backend))
        {
          enable();
        }
      }
    }
  }

  private boolean isBackendForInitialization(LocalBackend<?> backend)
  {
    final String awaiting = backendAwaitingInitialization;
    if (awaiting != null)
    {
      // A disabled nested suffix can resolve to its parent until its own backend reopens.
      return awaiting.equals(backend.getBackendID());
    }
    final LocalBackend<?> current = getBackend();
    return current != null && current.getBackendID().equals(backend.getBackendID());
  }

  @Override
  public void performBackendPreFinalizationProcessing(LocalBackend<?> backend) {
    // Do not disable itself during a shutdown
    // And ignore the event if this replica is the event trigger (e.g. importing).
    if (!ignoreBackendInitializationEvent
            && !serverShutdownRequested
            && isBackendForInitialization(backend)) {
      disable();
    }
  }

  /** The fully-qualified name of this class. */
  private static final String CLASS_NAME = LDAPReplicationDomain.class.getName();

  /**
   * The attribute used to mark conflicting entries.
   * The value of this attribute should be the dn that this entry was
   * supposed to have when it was marked as conflicting.
   */
  public static final String DS_SYNC_CONFLICT = "ds-sync-conflict";
  private static final LocalizedLogger logger = LocalizedLogger.getLoggerForThisClass();

  private final DSRSShutdownSync dsrsShutdownSync;
  /**
   * The update to replay message queue where the listener thread is going to
   * push incoming update messages.
   */
  private final BlockingQueue<UpdateToReplay> updateToReplayQueue;
  /** The number of naming conflicts successfully resolved. */
  private final AtomicInteger numResolvedNamingConflicts = new AtomicInteger();
  /** The number of modify conflicts successfully resolved. */
  private final AtomicInteger numResolvedModifyConflicts = new AtomicInteger();
  /** The number of unresolved naming conflicts. */
  private final AtomicInteger numUnresolvedNamingConflicts =
      new AtomicInteger();
  /** The number of updates replayed successfully by the replication. */
  private final AtomicInteger numReplayedPostOpCalled = new AtomicInteger();
  /**
   * How many times the replay of a change is attempted straight away, before the session
   * to the replication server is restarted and the change is asked for again: a lock or
   * a storage which is busy for a moment (OPENDJ-885) is waited out here.
   */
  public static final int IN_PLACE_REPLAY_ATTEMPTS = 10;
  /**
   * How long the session is left down before the change is asked for again, multiplied
   * by the number of attempts already made: a backend which keeps failing must not be
   * hammered with a session restart per failed change.
   */
  private static final long REPLAY_RETRY_DELAY_IN_MS = 1000;
  /**
   * The longest the session is left down between two attempts. The wait runs on one of
   * the replay threads, which are shared by every domain of this server, so it is kept
   * short enough not to starve the domains which are healthy.
   */
  private static final long MAX_REPLAY_RETRY_DELAY_IN_MS = 10000;
  /**
   * How long the alert telling that this replica diverges is not sent again. A single
   * cause - a schema which does not match, a backend which is gone - makes every change
   * in flight unreplayable, and one alert per change would be a storm.
   */
  private static final long UNREPLAYED_CHANGE_ALERT_INTERVAL_IN_MS = 60000;
  /**
   * How long the warning telling that a change is being asked for again is not logged
   * again, for the reason the alert above is not sent again and for one more: a change
   * which keeps failing is asked for again every {@link #MAX_REPLAY_RETRY_DELAY_IN_MS}
   * at the slowest, for as long as its give-up budget lasts - and how long that is has
   * been the administrator's to set since issue #901.
   */
  private static final long REPLAY_RETRY_WARNING_INTERVAL_IN_MS = 60000;
  /**
   * What the ack of a delivery whose replay ran out of memory says did not apply the
   * change.
   * <p>
   * A constant rather than a message built from the change, because this is read on the
   * road out of an {@code OutOfMemoryError}: formatting one asks the JVM for the memory
   * it has just refused, and what {@code processUpdateDone()} needs of this string is
   * that there is one - it sets {@code hasReplayError} on the ack and never sends the
   * text, which is why no ordinal is spent on it either.
   */
  private static final String REPLAY_RAN_OUT_OF_MEMORY = "the replay of this change ran out of memory";
  /** The number of updates this replica gave up replaying. */
  private final AtomicInteger numFailedReplayedUpdates = new AtomicInteger();
  /** Set while a replay thread is restarting the session after a failed replay. */
  private final AtomicBoolean replayFailureRecovery = new AtomicBoolean();
  /**
   * The session restart a change whose replay failed is waiting for, asked for by the
   * thread which released the change and taken by the thread which runs it. A change
   * released while the session was being restarted has to be asked for over yet another
   * session: the delivery this one makes is turned down as a duplicate while a replay
   * thread still owns it.
   * <p>
   * The request outlives the thread which made it and the restart which could not run it,
   * so that no change is left waiting for a delivery nobody asks for: the restart is run
   * by whichever thread takes the request, and by {@link ServerStateFlush} when no thread
   * comes back for it.
   */
  private final SessionRestartRequests sessionRestarts = new SessionRestartRequests();
  /**
   * Woken when a session restart which is sitting through its backoff has nothing left to
   * wait for: the domain it would start a session for is going away or is being disabled.
   */
  private final Object sessionRestartBackoff = new Object();
  /**
   * How many times {@link #sessionRestartBackoff} has been woken, so that a wake is never
   * missed.
   * <p>
   * The wake is given after the flag it stands for is set, and the wait checks the flag
   * again once woken - but {@code disabled} does not stay set: an {@link #enable()} which
   * runs between the wake and that check puts it back, and the wait would go on for the
   * rest of the backoff, with the session {@code enable()} started left to be found gone
   * at its end. The count only grows, so a restart which took it where it stopped the
   * session sees every wake given since, whether it was waiting yet or not.
   */
  @GuardedBy("sessionRestartBackoff")
  private long sessionRestartBackoffWakes;
  /**
   * How many times in a row the session was restarted since this replica last replayed a
   * change while nothing was failing, or was last disabled or imported into. A replay of
   * another change while one still fails does not reset it, and neither does giving up on
   * the last one failing: see {@link #resetReplayFailureTracking()} and
   * {@link #skipUnreplayableChange(CSN, LocalizableMessage)}. The backoff is computed from
   * this rather than from the failures of the change which happens to open the recovery:
   * an outage fails every change in flight, and the ones which are sent for the first time
   * would otherwise keep the wait at its shortest for as long as the outage lasts.
   */
  private final AtomicInteger consecutiveSessionRestarts = new AtomicInteger();
  /**
   * How many of the next session restarts must fail rather than start the session again.
   * <p>
   * Only there for the tests, which have no other way to fail a restart: see {@link
   * #failNextSessionRestarts(int)}. It is zero in production, where nothing ever sets it.
   */
  private final AtomicInteger sessionRestartFailuresToInject = new AtomicInteger();
  /**
   * Set by {@link #restartService()} when it left the session of this domain alone, so
   * that the configuration change which asked for the restart can say so.
   * <p>
   * Cleared by that change before it applies anything, and read by it once it is done -
   * both under {@link #serviceStateLock}, the lock every restart of the session runs
   * under, so what it reads is what its own steps asked for. A restart which is
   * suppressed outside a configuration change leaves it set for the next one to clear.
   */
  @GuardedBy("serviceStateLock")
  private boolean sessionRestartSuppressed;
  /**
   * Held while a replay thread applies a change of this domain, and taken exclusively by
   * this domain on its way down.
   * <p>
   * A change which reached the backend has to be recorded in the ServerState which is saved
   * when the domain is disabled or shut down, or it ends up in the data and in no
   * ServerState: the replication server sends it again and a change which is already
   * applied is replayed a second time (issue #908). The flags which stop the replay -
   * {@link #disabled}, {@link #shutdown} - are read under this lock as well, so a domain on
   * its way down sets one of them and then takes this lock: what it waits for is the
   * changes which were already being applied, and no attempt starts after that.
   * <p>
   * What this closes is the window between an operation reaching the backend and its
   * {@code commit()}, which is the one issue #908 reports. It is not every road by which a
   * change can be in the data and in no saved ServerState: {@code commit()} only advances
   * the state over the changes which are committed from the head of the pending list, so a
   * change applied while an older one is still to be replayed is forgotten by the
   * {@code clear()} on the way down and sent again - the barrier of issue #889 seen from
   * the other side, and a thing to fix where that barrier is rather than here. A change
   * this replica made itself is a third road, and the one the ServerState recovery in
   * {@code PersistentServerState.loadState()} already repairs, since it only looks for the
   * CSNs of this server.
   * <p>
   * Deliberately not the fair kind. The read lock is taken for every attempt made on the
   * backend, and a queued writer blocks the readers which come after it even without
   * fairness; the readers which do barge past it are the ones which see the flag and leave
   * without applying anything. The flag is read once before the lock for that reason too -
   * the replay threads are a pool shared by every domain, and a thread which parks on the
   * lock of a domain going down is a thread no other domain gets its changes replayed by.
   * <p>
   * The lock is released at the end of every attempt, so a domain going down waits for one
   * attempt and the short backoff which follows it inside the loop, rather than for all
   * the attempts a delivery is given. The backoff between two attempts is a Thread.sleep()
   * of tens of milliseconds; the one between two session restarts, which is counted in
   * seconds, is outside every lock and stays there.
   */
  private final ReentrantReadWriteLock replayLock = new ReentrantReadWriteLock();
  private final ReentrantReadWriteLock.ReadLock replayReadLock = replayLock.readLock();
  private final ReentrantReadWriteLock.WriteLock replayWriteLock = replayLock.writeLock();
  /**
   * How long this domain waits for the replay threads which are applying one of its changes
   * before it saves its ServerState and goes down.
   * <p>
   * Derived from the ceiling the server itself puts on an operation which is waiting for an
   * entry rather than picked: {@link LockManager} gives the subtree lock and the entry lock
   * {@link LockManager#DEFAULT_LOCK_TIMEOUT} each, so a replayed change whose target is held
   * by a concurrent local operation - a client deleting the subtree above it, say - is
   * inside its attempt for twice that before it gives up with BUSY. A bound under that
   * ceiling would be spent by ordinary lock contention, and the change which is applied
   * after it would be the one this whole barrier exists to keep out of that window: no
   * import, no index rebuild and no wedged backend needed.
   * <p>
   * A ceiling rather than a guarantee: an operation also waits for the subtree lock of every
   * entry above its target, one timeout each, so a deep contended chain outlasts this. What
   * it buys is that the wait is not lost to the contention a serving backend has anyway.
   * <p>
   * It is paid in three places - held under serviceStateLock, inside BackendConfigManager's
   * write lock when a backend is being deregistered, and once per domain by a server going
   * down - which is why it is bounded at all. It is only ever spent in full by a replay
   * which is genuinely stuck: the wait ends the moment the attempt does.
   */
  private static final long REPLAY_DRAIN_TIMEOUT_IN_MS =
      2 * LockManager.DEFAULT_LOCK_TIMEOUT_UNITS.toMillis(LockManager.DEFAULT_LOCK_TIMEOUT) + 1000;
  /**
   * How long this domain waits for the replay of its changes on its way down. Only the
   * tests, which can not hold a replay thread for {@link #REPLAY_DRAIN_TIMEOUT_IN_MS}, set
   * another value.
   */
  private volatile long replayDrainTimeoutInMs = REPLAY_DRAIN_TIMEOUT_IN_MS;
  /**
   * How long this domain does not warn again about a change it asks for again. Only the
   * tests, which can not wait out {@link #REPLAY_RETRY_WARNING_INTERVAL_IN_MS} between two
   * warnings, set another value.
   */
  private volatile long replayRetryWarningIntervalInMs = REPLAY_RETRY_WARNING_INTERVAL_IN_MS;
  /**
   * Stands for "a replay failure was never reported yet", whether by the alert about a
   * change this replica gave up on or by the warning about a change it asks for again.
   * The time it is compared with only moves forward from an origin which is arbitrary,
   * so zero is not far enough in the past to say it.
   */
  private static final long REPLAY_FAILURE_NEVER_REPORTED = Long.MIN_VALUE / 2;
  /** When the alert about a change this replica gave up on was last sent. */
  private final AtomicLong lastUnreplayedChangeAlertTime =
      new AtomicLong(REPLAY_FAILURE_NEVER_REPORTED);
  /** When the warning about a change this replica asks for again was last logged. */
  private final AtomicLong lastReplayRetryWarningTime =
      new AtomicLong(REPLAY_FAILURE_NEVER_REPORTED);
  /**
   * How many failed deliveries were folded into no warning since the last one was logged,
   * or since this replica last stopped failing: the next warning says how many it stands
   * for. Forgotten when a change is replayed or given up on and nothing is failing anymore
   * - see {@link #resetReplayFailureTracking()} and
   * {@link #skipUnreplayableChange(CSN, LocalizableMessage)}, only the first of which
   * forgets the session restart backoff with it - and with the pending changes when this
   * domain is disabled or imported into, and once more when it is enabled back, for the
   * delivery whose failure was being recorded while the domain went down: it is folded
   * after {@link #disable()} forgot the count, see {@link #enable()}. A delivery which
   * fails while the domain is shutting down, disabled or imported into is not counted: it
   * is not warned about either, see {@link #sessionHasAnOwner()}.
   */
  private final AtomicInteger foldedReplayRetryWarnings = new AtomicInteger();
  /**
   * The result codes conflict resolution knows how to solve. The result code the server
   * puts on an internal error is configurable, and every one of these reports a failure -
   * which is all the configuration asks of it - so it can be set to one of them: it must
   * never take a change away from {@code solveNamingConflict()}, which is the only thing
   * which can solve them.
   */
  private static final Set<ResultCode> CONFLICT_RESULT_CODES = Collections.unmodifiableSet(
      newHashSet(
          ResultCode.NO_SUCH_OBJECT, ResultCode.ENTRY_ALREADY_EXISTS,
          ResultCode.NOT_ALLOWED_ON_RDN, ResultCode.NOT_ALLOWED_ON_NONLEAF,
          // solveNamingConflict(ModifyDNOperation) solves these two as well
          ResultCode.UNWILLING_TO_PERFORM, ResultCode.OBJECTCLASS_VIOLATION));

  /**
   * The attachment which says that conflict resolution turned this operation into a
   * no-op, so that {@link #replay} reads that decision rather than the result code which
   * reports it.
   * <p>
   * The code conflict resolution reports for a no-op is {@code NO_OPERATION}, and the
   * code this server puts on an internal error is a configuration knob: while nothing
   * validated it, the two could be the same code, and every change an internal error kept
   * out of the backend was then read as a change conflict resolution had found already
   * applied and recorded in the ServerState - the silent divergence of issue #889, one
   * branch earlier (issue #953). The configuration refuses a code which does not report a
   * failure now, so they can not be the same code anymore; the decision travels on the
   * operation all the same, so that what the replay acts on is what conflict resolution
   * decided rather than a value an administrator owns.
   */
  private static final String CONFLICT_RESOLUTION_NO_OP = "replicationConflictResolutionNoOp";

  private final PersistentServerState state;
  private volatile boolean generationIdSavedStatus;

  /**
   * This object is used to store the list of update currently being done on the local database.
   * It is useful to make sure that the local operations are sent in a correct order to the
   * replication server and that the ServerState is not updated too early.
   */
  private final PendingChanges pendingChanges;
  /**
   * Guards {@link #rsUpdater} and the start a session hands over to it, and is held as a recovery
   * starts, ends, and as its publisher leaves: a session which needs a recovery either hands its
   * start to the publisher which runs - which then neither ends the recovery nor leaves before it
   * has run from it - or finds none and starts one. Nothing is done under it which takes another
   * lock: a session starts under the lock of the connect phase of the broker, and a recovery ends
   * under the lock of the pending changes.
   */
  private final Object recoveryLock = new Object();
  /** The missing change publisher which runs, if any: under {@link #recoveryLock}. */
  private RSUpdater rsUpdater;
  /**
   * How many missing change publishers in a row failed - their search did not go through, or they
   * threw - since a recovery last ended: the wait before the session restart each of them asks for
   * is computed from it. It is a count of its own rather than the one of the session restarts a
   * failed replay asks for, which a change replayed resets: the replication of the other replicas
   * into this one goes on while a recovery keeps failing.
   */
  private final AtomicInteger consecutiveRecoveryFailures = new AtomicInteger();

  /**
   * It contain the updates that were done on other servers, transmitted by the
   * replication server and that are currently replayed.
   * <p>
   * It is useful to make sure that dependencies between operations are
   * correctly fulfilled and to make sure that the ServerState is not updated
   * too early.
   */
  private final RemotePendingChanges remotePendingChanges;
  /** Published by a configuration change, read by the replay threads without the lock. */
  private volatile boolean solveConflictFlag = true;

  private final InternalClientConnection conn = getRootConnection();
  private final AtomicBoolean shutdown = new AtomicBoolean();
  private volatile boolean disabled;
  /**
   * Whether the data of this domain is being replaced by a total update into this replica:
   * the import streams over the session of this domain, on its listener thread, and the
   * backend the replay would apply a change to is deregistered for the length of it.
   * <p>
   * It is what {@link #disabled} is for an import or a restore run on this server, on the
   * one road which does not set that flag: {@link #preBackendImport(LocalBackend, BackendImportState)} takes
   * the backend away without disabling the domain, because the domain can not stop the
   * session it is importing over. The replay threads read it where they read
   * {@link #disabled}: an attempt made meanwhile is made into no backend, and whatever it
   * decided is overwritten by the import, so the change is given back instead - without a
   * session restart, which {@link #sessionHasAnOwner()} refuses for the whole of the total
   * update. It is set for the length of {@link #importBackend(InputStream)}, so it covers
   * the reload of the ServerState and the reset of the pending changes which follow the
   * import.
   */
  private volatile boolean importingData;

  /**
   * The local deletes, kept aside for the recoveries: a deleted entry leaves no historical
   * information to publish the delete again from.
   * <p>
   * A delete stays here once it is published, and once a recovery is over: the replication server
   * of a later session may miss it. The list holds the last {@link #MAX_DELETES_KEPT_ASIDE} deletes,
   * and a delete which no replication server has taken yet is not dropped without a trace. What the
   * search of a round of a recovery finds is the round's own, so that it neither takes room here
   * nor stays after the round.
   */
  private final NavigableMap<CSN, FakeDelOperation> replayOperations = new TreeMap<>();
  /** How many local deletes {@link #replayOperations} keeps at most. */
  private static final int MAX_DELETES_KEPT_ASIDE = 10000;
  /** How many local deletes {@link #replayOperations} keeps at most: fewer in the tests which fill it. */
  private volatile int maxDeletesKeptAside = MAX_DELETES_KEPT_ASIDE;

  /**
   * Run by {@link #buildAndPublishMissingChanges(CSN, ReplicationBroker)} after the search of
   * each of its rounds, before it chooses what the round publishes. Only there for the tests,
   * which do local changes there - a change done while a round searches is one the search may or
   * may not have seen, and nothing else puts a change in that gap on cue - or fail the search,
   * which a local backend which works does not do on cue either.
   */
  private volatile Consumer<InternalSearchOperation> missingChangesSearchHook;
  /**
   * Run by the missing change publisher after each of its runs, before it takes the start a session
   * handed over or leaves. Only there for the tests which start a session at that point - once a run
   * has ended the recovery and before its publisher has left - where nothing else holds it on cue.
   */
  private volatile Runnable missingChangesPublisherRunHook;
  /**
   * Run by a round of a recovery which publishes the local changes the recovery kept, once it has
   * published them and before it ends the recovery, handed whether the round holds the local changes
   * back. Only there for the tests which do local changes at that point, or start a session there -
   * one which hands its start over while the round holds the local changes back - where nothing else
   * holds the round on cue: it searches nothing.
   */
  private volatile Consumer<Boolean> keptChangesPublishedHook;

  /** Published by a configuration change, read by the changelog threads without a lock. */
  private volatile ExternalChangelogDomain eclDomain;

  private final ServerStateFlush flushThread;

  /**
   * How long {@link #shutdown()} waits for the state checkpointer to stop before it goes on
   * without it. The checkpointer has one last state to write when it is asked to stop, so it
   * normally stops within a modify: a checkpointer which is still writing after this went to
   * a backend which is not answering, and waiting for it any longer would hang the shutdown
   * of the whole server. This is the budget {@code ServerShutdownMonitor} gives a thread
   * before it starts interrupting them. It is spent by every call of {@link #shutdown()}:
   * once per domain when the server goes down, which shuts the domains down one after
   * another, and again by a second caller of a domain whose checkpointer is stuck. It bounds
   * the shutdown of this domain, not of the server: a write which ignores the interrupt
   * still holds the quiescence of a pluggable backend, so the server shutdown waits for it
   * again when it closes that backend; {@code SchemaBackend} has no such wait.
   */
  private static final long FLUSH_THREAD_SHUTDOWN_TIMEOUT_IN_MS = 30000;

  /** The attribute name used to store the generation id in the backend. */
  private static final String REPLICATION_GENERATION_ID = "ds-sync-generation-id";
  /** The attribute name used to store the fractional include configuration in the backend. */
  static final String REPLICATION_FRACTIONAL_INCLUDE = "ds-sync-fractional-include";
  /** The attribute name used to store the fractional exclude configuration in the backend. */
  static final String REPLICATION_FRACTIONAL_EXCLUDE = "ds-sync-fractional-exclude";

  /**
   * Fractional replication variables.
   */

  /** Holds the fractional configuration for this domain, if any. */
  private final FractionalConfig fractionalConfig;

  /** The list of attributes that cannot be used in fractional replication configuration. */
  private static final String[] FRACTIONAL_PROHIBITED_ATTRIBUTES = new String[]
  {
    "objectClass",
    "2.5.4.0" // objectClass OID
  };

  private static final DN SET_PERMISSIVE_MODIFY_FOR_DN = DN.valueOf(DN_DEFAULT_SCHEMA_ROOT);

  /**
   * When true, this flag is used to force the domain status to be put in bad
   * data set just after the connection to the replication server.
   * This must be used when fractional replication is enabled with a
   * configuration different from the previous one (or at the very first
   * fractional usage time) : after connection, a ChangeStatusMsg is sent
   * requesting the bad data set status. Then none of the update messages
   * received from the replication server are taken into account until the
   * backend is synchronized with brand new data set compliant with the new
   * fractional configuration (i.e with compliant fractional configuration in
   * domain root entry).
   */
  private boolean forceBadDataSet;

  /**
   * The message id to be used when an import is stopped with error by
   * the fractional replication ldif import plugin.
   */
  private int importErrorMessageId = -1;
  /** LocalizableMessage type for ERR_FULL_UPDATE_IMPORT_FRACTIONAL_BAD_REMOTE. */
  static final int IMPORT_ERROR_MESSAGE_BAD_REMOTE = 1;
  /** LocalizableMessage type for ERR_FULL_UPDATE_IMPORT_FRACTIONAL_REMOTE_IS_FRACTIONAL. */
  static final int IMPORT_ERROR_MESSAGE_REMOTE_IS_FRACTIONAL = 2;

  /*
   * Definitions for the return codes of the
   * fractionalFilterOperation(PreOperationModifyOperation
   *  modifyOperation, boolean performFiltering) method
   */
  /**
   * The operation contains attributes subject to fractional filtering according
   * to the fractional configuration.
   */
  private static final int FRACTIONAL_HAS_FRACTIONAL_FILTERED_ATTRIBUTES = 1;
  /**
   * The operation contains no attributes subject to fractional filtering
   * according to the fractional configuration.
   */
  private static final int FRACTIONAL_HAS_NO_FRACTIONAL_FILTERED_ATTRIBUTES = 2;
  /** The operation should become a no-op. */
  private static final int FRACTIONAL_BECOME_NO_OP = 3;

  /**
   * The last CSN purged in this domain. Allows to have a continuous purging
   * process from one purge processing (task run) to the next one. Values 0 when
   * the server starts.
   */
  private CSN lastCSNPurgedFromHist = new CSN(0,0,0);

  /**
   * The thread that periodically saves the ServerState of this
   * LDAPReplicationDomain in the database, and runs the session restart this domain has
   * been asked for when the threads which asked for it are gone or could not run it.
   */
  private class ServerStateFlush extends DirectoryThread
  {
    protected ServerStateFlush()
    {
      super("Replica DS(" + getServerId() + ") state checkpointer for domain \"" + getBaseDN() + "\"");
    }

    @Override
    public void run()
    {
      while (!isShutdownInitiated())
      {
        try
        {
          synchronized (this)
          {
            wait(1000);
          }
          restoreBackendAfterAbortedImport();
          if (!disabled && !ieRunning())
          {
            saveState();
          }
          /*
           * Run outside the monitor above, as the save is: a session restart holds the
           * backoff a failing backend is owed, and shutdown() takes that monitor to wake
           * this thread up.
           */
          runPendingSessionRestart();
        }
        catch (InterruptedException e)
        {
          // Thread interrupted: check for shutdown.
          Thread.currentThread().interrupt();
        }
      }
      /*
       * A disabled domain saved its ServerState and cleared it from memory, and an import
       * or a restore is about to replace the data: saving here would write that empty state
       * over the saved one, which is a REPLACE of ds-sync-state with no value at all - the
       * replica would come back with no ServerState rather than with the one it saved on
       * its way down. The disabled flag does not catch the total update this replica is the
       * target of: preBackendImport() sets ignoreBackendInitializationEvent, so disable() is
       * not called on that road and only the import says the data is being replaced.
       *
       * The direction is asked for rather than ieRunning(), which the save in the loop above
       * settles for: an export leaves the data and the ServerState of this domain alone, and
       * the replay of this domain keeps running for the whole of it - a remote-requested
       * export is dispatched to a thread pool for that very reason. Since the save in the
       * loop is skipped for either direction, this is the only one which persists the
       * changes replayed since the export began, and there is no repair for them afterwards:
       * checkAndUpdateServerState() only repairs the CSNs of this server.
       */
      if (!disabled && !importInProgress())
      {
        saveState();
      }
    }

    /**
     * Writes the state of the domain to the backend, keeping a failure to itself.
     * <p>
     * A checkpoint which throws is not a reason to stop checkpointing: the state is still
     * marked as unsaved, so the next checkpoint writes it again. The exit save has no next
     * checkpoint: a domain whose last write failed comes back with the last state it did
     * write - its own CSNs repaired from ds-sync-hist by checkAndUpdateServerState(), those
     * of the other replicas as they were - and replays the changes since. Letting the
     * exception out would end this thread - and with it the checkpointing of this domain for
     * the rest of the life of the server, and the {@link LDAPReplicationDomain#shutdown()}
     * which waits for the thread to stop.
     * <p>
     * The write is run outside the monitor of this thread, which
     * {@link LDAPReplicationDomain#shutdown()} takes to wake it up: holding the monitor
     * across a write which does not come back would block a shutdown before it ever reaches
     * the bounded wait it does for this thread.
     */
    private void saveState()
    {
      try
      {
        state.save();
      }
      catch (RuntimeException e)
      {
        logger.error(ERR_CHECKPOINTING_STATE_FAILED, getBaseDN(), stackTraceToSingleLineString(e));
      }
    }
  }

  /** Where a missing change publisher starts, and the session it publishes on. */
  private static final class RecoveryStart
  {
    /** The newest change of this replica the replication server of the session holds, or less. */
    private final CSN csn;
    /** The session the publisher publishes on: its broker refuses the messages for another one. */
    private final Session session;

    private RecoveryStart(CSN csn, Session session)
    {
      this.csn = csn;
      this.session = session;
    }
  }

  /**
   * The thread that is responsible to update the RS to which this domain is
   * connected in case it is late and there is no RS which is up to date.
   * <p>
   * One runs at a time. A session which starts while it runs hands it its start, and the publisher
   * goes back there and publishes on that session from it: its broker refuses what it publishes for
   * the session before, and the replication server of the new one - which may hold less than the one
   * before - gets each change it misses, in order. The recovery is not ended while a start is handed
   * over, and the publisher does not leave before it has run from it.
   */
  private class RSUpdater extends DirectoryThread
  {
    /** Where the next run of this publisher starts: under {@link #recoveryLock}, {@code null} once taken. */
    private RecoveryStart nextStart;

    protected RSUpdater(RecoveryStart start)
    {
      super("Replica DS(" + getServerId() + ") missing change publisher for domain \"" + getBaseDN() + "\"");
      this.nextStart = start;
    }

    /**
     * Hands over the start of a session which started while this publisher runs, and ends the wait of
     * a failed run for the session restart: this session is the next one. Under {@link #recoveryLock}.
     */
    private void handOver(RecoveryStart start)
    {
      nextStart = start;
      recoveryLock.notifyAll();
    }

    /** Whether a session which started while this publisher runs handed it its start: under {@link #recoveryLock}. */
    private boolean hasAStartHandedOver()
    {
      return nextStart != null;
    }

    @Override
    public void run()
    {
      // Replication server is missing some of our changes:
      // let's send them to him.
      logger.trace(DEBUG_GOING_TO_SEARCH_FOR_CHANGES);

      boolean startTheSessionAgain = false;
      try
      {
        for (RecoveryStart start = takeStart(); start != null; start = takeStart())
        {
          startTheSessionAgain = false;
          try
          {
            /*
             * Get all the changes that have not been seen by this
             * replication server and publish them.
             * The deletes kept aside are not dropped once the recovery is over: a later session may
             * reach a replication server which misses some of them, and they have nothing else to be
             * published from.
             */
            if (buildAndPublishMissingChanges(start.csn, broker, start.session, this))
            {
              logger.trace(DEBUG_CHANGES_SENT);
              consecutiveRecoveryFailures.set(0);
            }
            // Otherwise the broker refused a change - it reaches no replication server, its session
            // was replaced, or it was stopped - and the publisher runs from the start the session
            // which replaced it handed over, or the recovery of the session it opens next publishes
            // the change; or this domain is going away.
          }
          catch (Exception e)
          {
            /*
             * The search of a round did not go through, or the round threw. Nothing it did not
             * publish is lost - a round whose search failed publishes nothing, and the deletes kept
             * aside and the local changes the recovery keeps stay where they are - and the recovery
             * is not over: the local changes are still left to it. No recovery of this session would
             * publish them, as a session which stays up starts no other, so the session is started
             * again, and the recovery of the next one publishes them. A domain which is going away
             * needs none, and one which is disabled starts a session of its own when it is enabled
             * back.
             *
             * The backend is left some time to recover first, with the session up meanwhile, so that
             * the replication of the other replicas into this one goes on: the restart is asked for
             * once the wait is over, and not with the backoff of the restart a failed replay asks
             * for, which stops the session before it waits. This publisher waits registered: a
             * session which comes meanwhile hands it its start, which ends the wait, and is the next
             * session the publisher runs from, with no restart.
             */
            if (!shutdown.get() && !disabled)
            {
              final int failures = consecutiveRecoveryFailures.incrementAndGet();
              logger.error(ERR_MISSING_CHANGES_NOT_PUBLISHED, getBaseDN(),
                  e instanceof MissingChangesSearchFailedException ? e.getMessage() : stackTraceToSingleLineString(e),
                  sessionRestartBackoffInMs(failures));
              waitForAStartOrTheBackoff(failures);
              startTheSessionAgain = true;
            }
          }
          final Runnable runHook = missingChangesPublisherRunHook;
          if (runHook != null)
          {
            runHook.run();
          }
        }
      }
      finally
      {
        /*
         * Left without taking a start only on an error, which goes on up from here: the recovery is
         * not over, and no session would start another - the start a session handed over meanwhile
         * included - so the session is started again, as after a run which failed.
         */
        synchronized (recoveryLock)
        {
          if (rsUpdater == this)
          {
            releasePublisher();
            startTheSessionAgain = true;
          }
        }
        if (startTheSessionAgain && !shutdown.get() && !disabled)
        {
          /*
           * Asked for once this publisher is gone, so that the session the restart brings up starts a
           * publisher of its own. The state checkpointer runs it within a second, or once a total
           * update is over. The domain is checked again, as it may have been disabled or shut down
           * during the wait.
           */
          sessionRestarts.request(SessionRestart.NOW);
        }
      }
    }

    /** Called under recoveryLock. Leaving the publisher does not prove delivery. */
    private void releasePublisher()
    {
      rsUpdater = null;
      if (pendingChanges.isRecovering())
      {
        broker.recoveryAborted();
      }
    }

    /**
     * Waits before the session restart a failed run asks for: one second more for each failure in a
     * row, up to ten. A session which hands its start over meanwhile ends the wait, as it is the next
     * session; so does the domain as it is shut down or disabled.
     */
    private void waitForAStartOrTheBackoff(int failures)
    {
      final long until = monotonicNowInMs() + sessionRestartBackoffInMs(failures);
      synchronized (recoveryLock)
      {
        for (long left = until - monotonicNowInMs();
            left > 0 && !hasAStartHandedOver() && !shutdown.get() && !disabled;
            left = until - monotonicNowInMs())
        {
          try
          {
            recoveryLock.wait(left);
          }
          catch (InterruptedException e)
          {
            Thread.currentThread().interrupt();
            return;
          }
        }
      }
    }

    /**
     * Takes the start of the next run of this publisher, or has it leave if there is none - under
     * the lock a session hands its start over under, so that a session either finds this publisher
     * still to run from its start, or finds none and starts one.
     *
     * @return the start of the next run, or {@code null} once this publisher has left
     */
    private RecoveryStart takeStart()
    {
      synchronized (recoveryLock)
      {
        final RecoveryStart start = nextStart;
        nextStart = null;
        if (start == null || stopRecoveryForShutdown())
        {
          // RSUpdater thread has finished its work, let's remove it from memory
          // so another RSUpdater thread can be started if needed.
          releasePublisher();
          return null;
        }
        return start;
      }
    }
  }

  /**
   * Creates a new ReplicationDomain using configuration from configEntry.
   *
   * @param configuration    The configuration of this ReplicationDomain.
   * @param updateToReplayQueue The queue for update messages to replay.
   * @param dsrsShutdownSync Synchronization object for shutdown of combined DS/RS instances.
   * @throws ConfigException In case of invalid configuration.
   */
  LDAPReplicationDomain(ReplicationDomainCfg configuration,
      BlockingQueue<UpdateToReplay> updateToReplayQueue,
      DSRSShutdownSync dsrsShutdownSync) throws ConfigException
  {
    super(configuration, -1);
    final LocalizableMessage failure = LocalBackend.getWriteFailure(getBaseDN());
    if (failure != null)
    {
      throw new ConfigException(failure);
    }

    this.updateToReplayQueue = updateToReplayQueue;
    this.dsrsShutdownSync = dsrsShutdownSync;

    // Get assured configuration
    readAssuredConfig(configuration, false);

    // Get fractional configuration
    fractionalConfig = new FractionalConfig(getBaseDN());
    readFractionalConfig(configuration, false);

    // Checked before the ECL configuration, which reads the backend to create its default
    // entry: a domain on a backend of its own reports that rather than what it made of it.
    LocalBackend<?> backend = getBackend();
    if (backend == null)
    {
      throw new ConfigException(ERR_SEARCHING_DOMAIN_BACKEND.get(getBaseDN()));
    }

    // The ECL domain is created here rather than handed a change it could refuse, so its
    // result can only be a success.
    createECLConfigurationEntryIfMissing(configuration);
    applyECLConfiguration(requireECLConfiguration(configuration));
    solveConflictFlag = isSolveConflict(configuration);

    try
    {
      generationId = loadGenerationId();
    }
    catch (DirectoryException e)
    {
      logger.error(ERR_LOADING_GENERATION_ID, getBaseDN(), stackTraceToSingleLineString(e));
    }

    /*
     * Create a new Persistent Server State that will be used to store
     * the last CSN seen from all LDAP servers in the topology.
     */
    state = new PersistentServerState(getBaseDN(), getServerId(),
        getServerState());
    flushThread = new ServerStateFlush();

    /*
     * CSNGenerator is used to create new unique CSNs for each operation done on
     * this replication domain.
     *
     * The generator time is adjusted to the time of the last CSN received from
     * remote other servers.
     */
    pendingChanges = new PendingChanges(getGenerator(), this,
        new ShutdownSyncAnnouncer(dsrsShutdownSync, getBaseDN()));
    remotePendingChanges = new RemotePendingChanges(getServerState(), getServerId());

    // listen for changes on the configuration
    configuration.addChangeListener(this);

    // register as an AlertGenerator
    DirectoryServer.registerAlertGenerator(this);

    getServerContext().getBackendConfigManager()
      .registerLocalBackendInitializationListener(this);
    DirectoryServer.registerShutdownListener(this);

    startPublishService();
  }

  /**
   * Modify conflicts are solved for all suffixes but the schema suffix because
   * we don't want to store extra information in the schema ldif files. This has
   * no negative impact because the changes on schema should not produce
   * conflicts.
   */
  private boolean isSolveConflict(ReplicationDomainCfg cfg)
  {
    return !getBaseDN().equals(DirectoryServer.getSchemaDN())
        && cfg.isSolveConflicts();
  }

  /**
   * Sets the error message id to be used when online import is stopped with
   * error by the fractional replication ldif import plugin.
   * @param importErrorMessageId The message to use.
   */
  void setImportErrorMessageId(int importErrorMessageId)
  {
    this.importErrorMessageId = importErrorMessageId;
  }

  /**
   * This flag is used by the fractional replication ldif import plugin to stop
   * the (online) import process if a fractional configuration inconsistency is
   * detected by it.
   *
   * @return true if the online import currently in progress should continue,
   *         false otherwise.
   */
  private boolean isFollowImport()
  {
    return importErrorMessageId == -1;
  }

  /**
   * Gets and stores the fractional replication configuration parameters.
   * @param configuration The configuration object
   * @param allowReconnection Tells if one must reconnect if significant changes
   *        occurred
   */
  private void readFractionalConfig(ReplicationDomainCfg configuration,
    boolean allowReconnection)
  {
    // Read the configuration entry
    FractionalConfig newFractionalConfig;
    try
    {
      newFractionalConfig = FractionalConfig.toFractionalConfig(configuration);
    }
    catch(ConfigException e)
    {
      // Should not happen as normally already called without problem in
      // isConfigurationChangeAcceptable or isConfigurationAcceptable
      // if we come up to this method
      logger.info(NOTE_ERR_FRACTIONAL, getBaseDN(), stackTraceToSingleLineString(e));
      return;
    }

    /**
     * Is there any change in fractional configuration ?
     */

    // Compute current configuration
    boolean needReconnection;
     try
    {
      needReconnection = !FractionalConfig.
        isFractionalConfigEquivalent(fractionalConfig, newFractionalConfig);
    }
    catch  (ConfigException e)
    {
      // Should not happen
      logger.info(NOTE_ERR_FRACTIONAL, getBaseDN(), stackTraceToSingleLineString(e));
      return;
    }

    /*
     * The session is stopped, the configuration it depends on is changed and the session
     * is started again under the lock which the replay thread restarting the session after
     * a failed replay holds too: a session brought up in the middle of this would be
     * reading a fractional configuration which is half way through being changed. The
     * stop, the change and the start have to be atomic together, which taking the lock
     * inside each of disableService()/enableService() does not make them.
     */
    synchronized (serviceStateLock)
    {
      // Disable service if configuration changed
      final boolean needRestart = needReconnection && allowReconnection;
      if (needRestart)
      {
        disableService();
      }
      else if (needReconnection)
      {
        onSessionRestartSuppressed();
      }
      // Set new configuration
      int newFractionalMode = newFractionalConfig.fractionalConfigToInt();
      fractionalConfig.setFractional(newFractionalMode !=
        FractionalConfig.NOT_FRACTIONAL);
      if (fractionalConfig.isFractional())
      {
        // Set new fractional configuration values
        fractionalConfig.setFractionalExclusive(
            newFractionalMode == FractionalConfig.EXCLUSIVE_FRACTIONAL);
        fractionalConfig.setFractionalSpecificClassesAttributes(
          newFractionalConfig.getFractionalSpecificClassesAttributes());
        fractionalConfig.setFractionalAllClassesAttributes(
          newFractionalConfig.fractionalAllClassesAttributes);
      } else
      {
        // Reset default values
        fractionalConfig.setFractionalExclusive(true);
        fractionalConfig.setFractionalSpecificClassesAttributes(
          new HashMap<String, Set<String>>());
        fractionalConfig.setFractionalAllClassesAttributes(new HashSet<String>());
      }

      // Reconnect if required
      if (needRestart)
      {
        enableService();
      }
    }
  }

  /**
   * Return true if the fractional configuration stored in the domain root
   * entry of the backend is equivalent to the fractional configuration stored
   * in the local variables.
   */
  private boolean isBackendFractionalConfigConsistent()
  {
    // Read config stored in domain root entry
    if (logger.isTraceEnabled())
    {
      logger.trace("Attempt to read the potential fractional config in domain root entry " + getBaseDN());
    }

    // Search the domain root entry that is used to save the generation id
    SearchRequest request = newSearchRequest(getBaseDN(), SearchScope.BASE_OBJECT)
        .addAttribute(REPLICATION_GENERATION_ID, REPLICATION_FRACTIONAL_EXCLUDE, REPLICATION_FRACTIONAL_INCLUDE);
    InternalSearchOperation search = conn.processSearch(request);

    if (search.getResultCode() != ResultCode.SUCCESS
        && search.getResultCode() != ResultCode.NO_SUCH_OBJECT)
    {
      String errorMsg = search.getResultCode().getName() + " " + search.getErrorMessage();
      logger.error(ERR_SEARCHING_GENERATION_ID, getBaseDN(), errorMsg);
      return false;
    }

    SearchResultEntry resultEntry = findReplicationSearchResultEntry(search);
    if (resultEntry == null)
    {
      /*
       * The backend is probably empty: if there is some fractional
       * configuration in memory, we do not let the domain being connected,
       * otherwise, it's ok
       */
      return !fractionalConfig.isFractional();
    }

    // Now extract fractional configuration if any
    Iterator<ByteString> exclIt = getAttributeValueIterator(resultEntry, REPLICATION_FRACTIONAL_EXCLUDE);
    Iterator<ByteString> inclIt = getAttributeValueIterator(resultEntry, REPLICATION_FRACTIONAL_INCLUDE);

    // Compare backend and local fractional configuration
    return isFractionalConfigConsistent(fractionalConfig, exclIt, inclIt);
  }

  private SearchResultEntry findReplicationSearchResultEntry(
      InternalSearchOperation searchOperation)
  {
    final SearchResultEntry resultEntry = getFirstResult(searchOperation);
    if (resultEntry != null)
    {
      Iterator<Attribute> attrs = resultEntry.getAllAttributes(REPLICATION_GENERATION_ID).iterator();
      if (attrs.hasNext())
      {
        Attribute attr = attrs.next();
        if (attr.size() == 1)
        {
          return resultEntry;
        }
        if (attr.size() > 1)
        {
          String errorMsg = "#Values=" + attr.size() + " Must be exactly 1 in entry " + resultEntry.toLDIFString();
          logger.error(ERR_LOADING_GENERATION_ID, getBaseDN(), errorMsg);
        }
      }
    }
    return null;
  }

  private static ServerContext getServerContext()
  {
    return DirectoryServer.getInstance().getServerContext();
  }

  private Iterator<ByteString> getAttributeValueIterator(SearchResultEntry resultEntry, String attrName)
  {
    AttributeType attrType = getServerContext().getSchema().getAttributeType(attrName);
    List<Attribute> exclAttrs = resultEntry.getAllAttributes(attrType);
    if (!exclAttrs.isEmpty())
    {
      Attribute exclAttr = exclAttrs.get(0);
      if (exclAttr != null)
      {
        return exclAttr.iterator();
      }
    }
    return null;
  }

  /**
   * Return true if the fractional configuration passed as fractional
   * configuration attribute values is equivalent to the fractional
   * configuration stored in the local variables.
   * @param fractionalConfig The local fractional configuration
   * @param exclIt Fractional exclude mode configuration attribute values to
   * analyze.
   * @param inclIt Fractional include mode configuration attribute values to
   * analyze.
   * @return True if the fractional configuration passed as fractional
   * configuration attribute values is equivalent to the fractional
   * configuration stored in the local variables.
   */
  static boolean isFractionalConfigConsistent(
      FractionalConfig fractionalConfig, Iterator<ByteString> exclIt, Iterator<ByteString> inclIt)
  {
    // Parse fractional configuration stored in passed fractional configuration attributes values
    Map<String, Set<String>> storedFractionalSpecificClassesAttributes = new HashMap<>();
    Set<String> storedFractionalAllClassesAttributes = new HashSet<>();

    int storedFractionalMode;
    try
    {
      storedFractionalMode = FractionalConfig.parseFractionalConfig(exclIt,
        inclIt, storedFractionalSpecificClassesAttributes,
        storedFractionalAllClassesAttributes);
    } catch (ConfigException e)
    {
      // Should not happen as configuration in domain root entry is flushed
      // from valid configuration in local variables
      logger.info(NOTE_ERR_FRACTIONAL, fractionalConfig.getBaseDn(), stackTraceToSingleLineString(e));
      return false;
    }

    FractionalConfig storedFractionalConfig = new FractionalConfig(
      fractionalConfig.getBaseDn());
    storedFractionalConfig.setFractional(storedFractionalMode !=
      FractionalConfig.NOT_FRACTIONAL);
    // Set stored fractional configuration values
    if (storedFractionalConfig.isFractional())
    {
      storedFractionalConfig.setFractionalExclusive(
          storedFractionalMode == FractionalConfig.EXCLUSIVE_FRACTIONAL);
    }
    storedFractionalConfig.setFractionalSpecificClassesAttributes(
      storedFractionalSpecificClassesAttributes);
    storedFractionalConfig.setFractionalAllClassesAttributes(
      storedFractionalAllClassesAttributes);

    /*
     * Compare configuration stored in passed fractional configuration
     * attributes with local variable one
     */
    try
    {
      return FractionalConfig.
        isFractionalConfigEquivalent(fractionalConfig, storedFractionalConfig);
    } catch (ConfigException e)
    {
      // Should not happen as configuration in domain root entry is flushed
      // from valid configuration in local variables so both should have already
      // been checked
      logger.info(NOTE_ERR_FRACTIONAL, fractionalConfig.getBaseDn(), stackTraceToSingleLineString(e));
      return false;
    }
  }

  /**
   * Compare 2 attribute collections and returns true if they are equivalent.
   *
   * @param attributes1
   *          First attribute collection to compare.
   * @param attributes2
   *          Second attribute collection to compare.
   * @return True if both attribute collection are equivalent.
   * @throws ConfigException
   *           If some attributes could not be retrieved from the schema.
   */
  private static boolean areAttributesEquivalent(
      Collection<String> attributes1, Collection<String> attributes2)
      throws ConfigException
  {
    // Compare all classes attributes
    if (attributes1.size() != attributes2.size())
    {
      return false;
    }

    // Check consistency of all classes attributes
    Schema schema = getServerContext().getSchema();
    /*
     * For each attribute in attributes1, check there is the matching
     * one in attributes2.
     */
    for (String attrName1 : attributes1)
    {
      // Get attribute from attributes1
      AttributeType attributeType1 = schema.getAttributeType(attrName1);
      if (attributeType1.isPlaceHolder())
      {
        throw new ConfigException(
          NOTE_ERR_FRACTIONAL_CONFIG_UNKNOWN_ATTRIBUTE_TYPE.get(attrName1));
      }
      // Look for matching one in attributes2
      boolean foundAttribute = false;
      for (String attrName2 : attributes2)
      {
        AttributeType attributeType2 = schema.getAttributeType(attrName2);
        if (attributeType2.isPlaceHolder())
        {
          throw new ConfigException(
            NOTE_ERR_FRACTIONAL_CONFIG_UNKNOWN_ATTRIBUTE_TYPE.get(attrName2));
        }
        if (attributeType1.equals(attributeType2))
        {
          foundAttribute = true;
          break;
        }
      }
      // Found matching attribute ?
      if (!foundAttribute)
      {
        return false;
      }
    }

    return true;
  }

  /**
   * Check that the passed fractional configuration is acceptable
   * regarding configuration syntax, schema constraints...
   * Throws an exception if the configuration is not acceptable.
   * @param configuration The configuration to analyze.
   * @throws org.opends.server.config.ConfigException if the configuration is
   * not acceptable.
   */
  private static void isFractionalConfigAcceptable(
    ReplicationDomainCfg configuration) throws ConfigException
  {
    /*
     * Parse fractional configuration
     */

    // Read the configuration entry
    FractionalConfig newFractionalConfig = FractionalConfig.toFractionalConfig(
        configuration);

    if (!newFractionalConfig.isFractional())
    {
      // Nothing to check
      return;
    }

    // Prepare variables to be filled with config
    Map<String, Set<String>> newFractionalSpecificClassesAttributes =
      newFractionalConfig.getFractionalSpecificClassesAttributes();
    Set<String> newFractionalAllClassesAttributes =
      newFractionalConfig.getFractionalAllClassesAttributes();

    /*
     * Check attributes consistency : we only allow to filter MAY (optional)
     * attributes of a class : to be compliant with the schema, no MUST
     * (mandatory) attribute can be filtered by fractional replication.
     */

    // Check consistency of specific classes attributes
    Schema schema = getServerContext().getSchema();
    int fractionalMode = newFractionalConfig.fractionalConfigToInt();
    for (Map.Entry<String, Set<String>> entry : newFractionalSpecificClassesAttributes.entrySet())
    {
      String className = entry.getKey();
      // Does the class exist ?
      ObjectClass fractionalClass = schema.getObjectClass(className);
      if (fractionalClass.isPlaceHolder())
      {
        throw new ConfigException(
          NOTE_ERR_FRACTIONAL_CONFIG_UNKNOWN_OBJECT_CLASS.get(className));
      }

      boolean isExtensibleObjectClass = fractionalClass.isExtensible();

      Set<String> attributes = entry.getValue();
      for (String attrName : attributes)
      {
        // Not a prohibited attribute ?
        if (isFractionalProhibitedAttr(attrName))
        {
          throw new ConfigException(
            NOTE_ERR_FRACTIONAL_CONFIG_PROHIBITED_ATTRIBUTE.get(attrName));
        }

        // Does the attribute exist ?
        AttributeType attributeType = schema.getAttributeType(attrName);
        if (!attributeType.isPlaceHolder())
        {
          // No more checking for the extensibleObject class
          if (!isExtensibleObjectClass
              && fractionalMode == FractionalConfig.EXCLUSIVE_FRACTIONAL
              // Exclusive mode : the attribute must be optional
              && !fractionalClass.isOptional(attributeType))
          {
            throw new ConfigException(
                NOTE_ERR_FRACTIONAL_CONFIG_NOT_OPTIONAL_ATTRIBUTE.get(attrName,
                    className));
          }
        }
        else
        {
          throw new ConfigException(
            NOTE_ERR_FRACTIONAL_CONFIG_UNKNOWN_ATTRIBUTE_TYPE.get(attrName));
        }
      }
    }

    // Check consistency of all classes attributes
    for (String attrName : newFractionalAllClassesAttributes)
    {
      // Not a prohibited attribute ?
      if (isFractionalProhibitedAttr(attrName))
      {
        throw new ConfigException(
          NOTE_ERR_FRACTIONAL_CONFIG_PROHIBITED_ATTRIBUTE.get(attrName));
      }

      // Does the attribute exist ?
      if (schema.getAttributeType(attrName) == null)
      {
        throw new ConfigException(
          NOTE_ERR_FRACTIONAL_CONFIG_UNKNOWN_ATTRIBUTE_TYPE.get(attrName));
      }
    }
  }

  /**
   * Test if the passed attribute is not allowed to be used in configuration of
   * fractional replication.
   * @param attr Attribute to test.
   * @return true if the attribute is prohibited.
   */
  private static boolean isFractionalProhibitedAttr(String attr)
  {
    for (String forbiddenAttr : FRACTIONAL_PROHIBITED_ATTRIBUTES)
    {
      if (forbiddenAttr.equalsIgnoreCase(attr))
      {
        return true;
      }
    }
    return false;
  }

  /**
   * If fractional replication is enabled, this analyzes the operation and
   * suppresses the forbidden attributes in it so that they are not added in
   * the local backend.
   *
   * @param addOperation The operation to modify based on fractional
   * replication configuration
   * @param performFiltering Tells if the effective attribute filtering should
   * be performed or if the call is just to analyze if there are some
   * attributes filtered by fractional configuration
   * @return true if the operation contains some attributes subject to filtering
   * by the fractional configuration
   */
  private boolean fractionalFilterOperation(
    PreOperationAddOperation addOperation, boolean performFiltering)
  {
    return fractionalRemoveAttributesFromEntry(fractionalConfig,
      addOperation.getEntryDN().rdn(), addOperation.getObjectClasses(),
      addOperation.getUserAttributes(), performFiltering);
  }

  /**
   * If fractional replication is enabled, this analyzes the operation and
   * suppresses the forbidden attributes in it so that they are not added in
   * the local backend.
   *
   * @param modifyDNOperation The operation to modify based on fractional
   * replication configuration
   * @param performFiltering Tells if the effective modifications should
   * be performed or if the call is just to analyze if there are some
   * inconsistency with fractional configuration
   * @return true if the operation is inconsistent with fractional
   * configuration
   */
  private boolean fractionalFilterOperation(
    PreOperationModifyDNOperation modifyDNOperation, boolean performFiltering)
  {
    // Quick exit if not called for analyze and
    if (performFiltering && modifyDNOperation.deleteOldRDN())
    {
      // The core will remove any occurrence of attribute that was part of the
      // old RDN, nothing more to do.
      return true; // Will not be used as analyze was not requested
    }

    // Create a list of filtered attributes for this entry
    Entry concernedEntry = modifyDNOperation.getOriginalEntry();
    Set<AttributeType> fractionalConcernedAttributes =
      createFractionalConcernedAttrList(fractionalConfig,
      concernedEntry.getObjectClasses().keySet());

    boolean fractionalExclusive = fractionalConfig.isFractionalExclusive();
    if (fractionalExclusive && fractionalConcernedAttributes.isEmpty())
    {
      // No attributes to filter
      return false;
    }

    /*
     * Analyze the old and new rdn to see if they are some attributes to be
     * removed: if the oldRDN contains some forbidden attributes (for instance
     * it is possible if the entry was created with an add operation and the
     * RDN used contains a forbidden attribute: in this case the attribute value
     * has been kept to be consistent with the dn of the entry.) that are no
     * more part of the new RDN, we must remove any attribute of this type by
     * putting a modification to delete the attribute.
     */

    boolean inconsistentOperation = false;
    RDN rdn = modifyDNOperation.getEntryDN().rdn();
    RDN newRdn = modifyDNOperation.getNewRDN();

    // Go through each attribute of the old RDN
    for (AVA ava : rdn)
    {
      AttributeType attributeType = ava.getAttributeType();
      // Is it present in the fractional attributes established list ?
      boolean foundAttribute =
          fractionalConcernedAttributes.contains(attributeType);
      if (canRemoveAttribute(fractionalExclusive, foundAttribute)
          && !newRdn.hasAttributeType(attributeType)
          && !modifyDNOperation.deleteOldRDN())
      {
        /*
         * A forbidden attribute is in the old RDN and no more in the new RDN,
         * and it has not been requested to remove attributes from old RDN:
         * let's remove the attribute from the entry to stay consistent with
         * fractional configuration
         */
        Modification modification = new Modification(ModificationType.DELETE,
          Attributes.empty(attributeType));
        modifyDNOperation.addModification(modification);
        inconsistentOperation = true;
      }
    }

    return inconsistentOperation;
  }

  /**
   * Remove attributes from an entry, according to the passed fractional
   * configuration. The entry is represented by the 2 passed parameters.
   * The attributes to be removed are removed using the remove method on the
   * passed iterator for the attributes in the entry.
   * @param fractionalConfig The fractional configuration to use
   * @param entryRdn The rdn of the entry to add
   * @param classes The object classes representing the entry to modify
   * @param attributesMap The map of attributes/values to be potentially removed
   * from the entry.
   * @param performFiltering Tells if the effective attribute filtering should
   * be performed or if the call is just an analyze to see if there are some
   * attributes filtered by fractional configuration
   * @return true if the operation contains some attributes subject to filtering
   * by the fractional configuration
   */
   static boolean fractionalRemoveAttributesFromEntry(
    FractionalConfig fractionalConfig, RDN entryRdn,
    Map<ObjectClass,String> classes, Map<AttributeType,
    List<Attribute>> attributesMap, boolean performFiltering)
  {
    boolean hasSomeAttributesToFilter = false;
    /*
     * Prepare a list of attributes to be included/excluded according to the
     * fractional replication configuration
     */

    Set<AttributeType> fractionalConcernedAttributes =
      createFractionalConcernedAttrList(fractionalConfig, classes.keySet());
    boolean fractionalExclusive = fractionalConfig.isFractionalExclusive();
    if (fractionalExclusive && fractionalConcernedAttributes.isEmpty())
    {
      return false; // No attributes to filter
    }

    // Prepare list of object classes of the added entry
    Set<ObjectClass> entryClasses = classes.keySet();

    /*
     * Go through the user attributes and remove those that match filtered one
     * - exclude mode : remove only attributes that are in
     * fractionalConcernedAttributes
     * - include mode : remove any attribute that is not in
     * fractionalConcernedAttributes
     */
    List<List<Attribute>> newRdnAttrLists = new ArrayList<>();
    List<AttributeType> rdnAttrTypes = new ArrayList<>();
    final Set<AttributeType> attrTypes = attributesMap.keySet();
    for (Iterator<AttributeType> iter = attrTypes.iterator(); iter.hasNext();)
    {
      AttributeType attributeType = iter.next();

      // Only optional attributes may be removed
      if (isMandatoryAttribute(entryClasses, attributeType)
      // Do not remove an attribute if it is a prohibited one
          || isFractionalProhibited(attributeType)
          || !canRemoveAttribute(attributeType, fractionalExclusive, fractionalConcernedAttributes))
      {
        continue;
      }

      if (!performFiltering)
      {
        // The call was just to check : at least one attribute to filter
        // found, return immediately the answer;
        return true;
      }

      // Do not remove an attribute/value that is part of the RDN of the
      // entry as it is forbidden
      if (entryRdn.hasAttributeType(attributeType))
      {
        /*
        We must remove all values of the attributes map for this
        attribute type but the one that has the value which is in the RDN
        of the entry. In fact the (underlying )attribute list does not
        support remove so we have to create a new list, keeping only the
        attribute value which is the same as in the RDN
        */
        ByteString rdnAttributeValue =
          entryRdn.getAttributeValue(attributeType);
        List<Attribute> attrList = attributesMap.get(attributeType);
        ByteString sameAttrValue = null;
        // Locate the attribute value identical to the one in the RDN
        for (Attribute attr : attrList)
        {
          if (attr.contains(rdnAttributeValue))
          {
            for (ByteString attrValue : attr) {
              if (rdnAttributeValue.equals(attrValue)) {
                // Keep the value we want
                sameAttrValue = attrValue;
              } else {
                hasSomeAttributesToFilter = true;
              }
            }
          }
          else
          {
            hasSomeAttributesToFilter = true;
          }
        }
        //    Recreate the attribute list with only the RDN attribute value
        if (sameAttrValue != null)
          // Paranoia check: should never be the case as we should always
          // find the attribute/value pair matching the pair in the RDN
        {
          // Construct and store new attribute list
          newRdnAttrLists.add(Attributes.createAsList(attributeType, sameAttrValue));
          /*
          Store matching attribute type
          The mapping will be done using object from rdnAttrTypes as key
          and object from newRdnAttrLists (at same index) as value in
          the user attribute map to be modified
          */
          rdnAttrTypes.add(attributeType);
        }
      }
      else
      {
        // Found an attribute to remove, remove it from the list.
        iter.remove();
        hasSomeAttributesToFilter = true;
      }
    }
    // Now overwrite the attribute values for the attribute types present in the
    // RDN, if there are some filtered attributes in the RDN
    for (int index = 0 ; index < rdnAttrTypes.size() ; index++)
    {
      attributesMap.put(rdnAttrTypes.get(index), newRdnAttrLists.get(index));
    }
    return hasSomeAttributesToFilter;
  }

   private static boolean isMandatoryAttribute(Set<ObjectClass> entryClasses, AttributeType attributeType)
   {
     for (ObjectClass objectClass : entryClasses)
     {
       if (objectClass.isRequired(attributeType))
       {
         return true;
       }
     }
     return false;
   }

   private static boolean isFractionalProhibited(AttributeType attrType)
   {
     String attributeName = attrType.getNameOrOID();
     return (attributeName != null && isFractionalProhibitedAttr(attributeName))
         || isFractionalProhibitedAttr(attrType.getOID());
   }

  private static boolean canRemoveAttribute(AttributeType attributeType,
      boolean fractionalExclusive, Set<AttributeType> fractionalConcernedAttributes)
  {
    // Now remove the attribute or modification if:
    // - exclusive mode and attribute is in configuration
    // - inclusive mode and attribute is not in configuration
    return canRemoveAttribute(fractionalExclusive,
        fractionalConcernedAttributes.contains(attributeType));
  }

  private static boolean canRemoveAttribute(boolean fractionalExclusive, boolean foundAttribute)
  {
    return (foundAttribute && fractionalExclusive)
        || (!foundAttribute && !fractionalExclusive);
  }

  /**
   * Prepares a list of attributes of interest for the fractional feature.
   * @param fractionalConfig The fractional configuration to use
   * @param entryObjectClasses The object classes of an entry on which an
   * operation is going to be performed.
   * @return The list of attributes of the entry to be excluded/included
   * when the operation will be performed.
   */
  private static Set<AttributeType> createFractionalConcernedAttrList(
    FractionalConfig fractionalConfig, Set<ObjectClass> entryObjectClasses)
  {
    /*
     * Is the concerned entry of a type concerned by fractional replication configuration ?
     * If yes, add the matching attribute names to a set of attributes
     * to take into account for filtering (inclusive or exclusive mode).
     * Using a Set to avoid duplicate attributes (from 2 inheriting classes for instance)
     */
    Set<String> fractionalConcernedAttributes = new HashSet<>();

    // Get object classes the entry matches
    Set<String> fractionalAllClassesAttributes =
      fractionalConfig.getFractionalAllClassesAttributes();
    Map<String, Set<String>> fractionalSpecificClassesAttributes =
      fractionalConfig.getFractionalSpecificClassesAttributes();

    Set<String> fractionalClasses =
        fractionalSpecificClassesAttributes.keySet();
    for (ObjectClass entryObjectClass : entryObjectClasses)
    {
      for(String fractionalClass : fractionalClasses)
      {
        if (entryObjectClass.hasNameOrOID(fractionalClass.toLowerCase()))
        {
          fractionalConcernedAttributes.addAll(
              fractionalSpecificClassesAttributes.get(fractionalClass));
        }
      }
    }

    // Add to the set any attribute which is class independent
    fractionalConcernedAttributes.addAll(fractionalAllClassesAttributes);

    Set<AttributeType> results = new HashSet<>();
    for (String attrName : fractionalConcernedAttributes)
    {
      results.add(getServerContext().getSchema().getAttributeType(attrName));
    }
    return results;
  }

  /**
   * If fractional replication is enabled, this analyzes the operation and
   * suppresses the forbidden attributes in it so that they are not added/
   * deleted/modified in the local backend.
   *
   * @param modifyOperation The operation to modify based on fractional
   * replication configuration
   * @param performFiltering Tells if the effective attribute filtering should
   * be performed or if the call is just to analyze if there are some
   * attributes filtered by fractional configuration
   * @return FRACTIONAL_HAS_FRACTIONAL_FILTERED_ATTRIBUTES,
   * FRACTIONAL_HAS_NO_FRACTIONAL_FILTERED_ATTRIBUTES or FRACTIONAL_BECOME_NO_OP
   */
  private int fractionalFilterOperation(PreOperationModifyOperation
    modifyOperation, boolean performFiltering)
  {
    /*
     * Prepare a list of attributes to be included/excluded according to the
     * fractional replication configuration
     */

    Entry modifiedEntry = modifyOperation.getCurrentEntry();
    Set<AttributeType> fractionalConcernedAttributes =
        createFractionalConcernedAttrList(fractionalConfig, modifiedEntry.getObjectClasses().keySet());
    boolean fractionalExclusive = fractionalConfig.isFractionalExclusive();
    if (fractionalExclusive && fractionalConcernedAttributes.isEmpty())
    {
      // No attributes to filter
      return FRACTIONAL_HAS_NO_FRACTIONAL_FILTERED_ATTRIBUTES;
    }

    // Prepare list of object classes of the modified entry
    DN entryToModifyDn = modifyOperation.getEntryDN();
    Entry entryToModify;
    try
    {
      entryToModify = DirectoryServer.getEntry(entryToModifyDn);
    }
    catch(DirectoryException e)
    {
      logger.info(NOTE_ERR_FRACTIONAL, getBaseDN(), stackTraceToSingleLineString(e));
      return FRACTIONAL_HAS_NO_FRACTIONAL_FILTERED_ATTRIBUTES;
    }
    Set<ObjectClass> entryClasses = entryToModify.getObjectClasses().keySet();

    /*
     * Now go through the attribute modifications and filter the mods according
     * to the fractional configuration (using the just established concerned
     * attributes list):
     * - delete attributes: remove them if regarding a filtered attribute
     * - add attributes: remove them if regarding a filtered attribute
     * - modify attributes: remove them if regarding a filtered attribute
     */

    int result = FRACTIONAL_HAS_NO_FRACTIONAL_FILTERED_ATTRIBUTES;
    List<Modification> mods = modifyOperation.getModifications();
    Iterator<Modification> modsIt = mods.iterator();
    while (modsIt.hasNext())
    {
      Modification mod = modsIt.next();
      Attribute attr = mod.getAttribute();
      AttributeType attrType = attr.getAttributeDescription().getAttributeType();
      // Fractional replication ignores operational attributes
      if (attrType.isOperational()
          || isMandatoryAttribute(entryClasses, attrType)
          || isFractionalProhibited(attrType)
          || !canRemoveAttribute(attrType, fractionalExclusive,
              fractionalConcernedAttributes))
      {
        continue;
      }

      if (!performFiltering)
      {
        // The call was just to check : at least one attribute to filter
        // found, return immediately the answer;
        return FRACTIONAL_HAS_FRACTIONAL_FILTERED_ATTRIBUTES;
      }

      // Found a modification to remove, remove it from the list.
      modsIt.remove();
      result = FRACTIONAL_HAS_FRACTIONAL_FILTERED_ATTRIBUTES;
      if (mods.isEmpty())
      {
        // This operation must become a no-op as no more modification in it
        return FRACTIONAL_BECOME_NO_OP;
      }
    }

    return result;
  }

  /**
   * This is overwritten to allow stopping the (online) import process by the
   * fractional ldif import plugin when it detects that the (imported) remote
   * data set is not consistent with the local fractional configuration.
   * {@inheritDoc}
   */
  @Override
  protected byte[] receiveEntryBytes()
  {
    if (isFollowImport())
    {
      // Ok, next entry is allowed to be received
      return super.receiveEntryBytes();
    }

    // Fractional ldif import plugin detected inconsistency between local and
    // remote server fractional configuration and is stopping the import
    // process:
    // This is an error termination during the import
    // The error is stored and the import is ended by returning null
    final ImportExportContext ieCtx = getImportExportContext();
    LocalizableMessage msg = null;
    switch (importErrorMessageId)
    {
    case IMPORT_ERROR_MESSAGE_BAD_REMOTE:
      msg = NOTE_ERR_FULL_UPDATE_IMPORT_FRACTIONAL_BAD_REMOTE.get(getBaseDN(), ieCtx.getImportSource());
      break;
    case IMPORT_ERROR_MESSAGE_REMOTE_IS_FRACTIONAL:
      msg = NOTE_ERR_FULL_UPDATE_IMPORT_FRACTIONAL_REMOTE_IS_FRACTIONAL.get(getBaseDN(), ieCtx.getImportSource());
      break;
    }
    ieCtx.setException(new DirectoryException(UNWILLING_TO_PERFORM, msg));
    return null;
  }

  /**
   * This is overwritten to allow stopping the (online) export process if the
   * local domain is fractional and the destination is all other servers:
   * This make no sense to have only fractional servers in a replicated
   * topology. This prevents from administrator manipulation error that would
   * lead to whole topology data corruption.
   * {@inheritDoc}
   */
  @Override
  protected void initializeRemote(int target, int requestorID,
    Task initTask, int initWindow) throws DirectoryException
  {
    if (target == RoutableMsg.ALL_SERVERS && fractionalConfig.isFractional())
    {
      LocalizableMessage msg = NOTE_ERR_FRACTIONAL_FORBIDDEN_FULL_UPDATE_FRACTIONAL.get(getBaseDN(), getServerId());
      throw new DirectoryException(ResultCode.UNWILLING_TO_PERFORM, msg);
    }

    super.initializeRemote(target, requestorID, initTask, initWindow);
  }

  /**
   * Implement the  handleConflictResolution phase of the deleteOperation.
   *
   * @param deleteOperation The deleteOperation.
   * @return A SynchronizationProviderResult indicating if the operation
   *         can continue.
   */
  SynchronizationProviderResult handleConflictResolution(
         PreOperationDeleteOperation deleteOperation)
  {
    if (!deleteOperation.isSynchronizationOperation() && !brokerIsConnected())
    {
      LocalizableMessage msg = ERR_REPLICATION_COULD_NOT_CONNECT.get(getBaseDN());
      return new SynchronizationProviderResult.StopProcessing(
          ResultCode.UNWILLING_TO_PERFORM, msg);
    }

    DeleteContext ctx =
      (DeleteContext) deleteOperation.getAttachment(SYNCHROCONTEXT);
    Entry deletedEntry = deleteOperation.getEntryToDelete();

    if (ctx != null)
    {
      /*
       * This is a replication operation
       * Check that the modified entry has the same entryuuid
       * as it was in the original message.
       */
      String operationEntryUUID = ctx.getEntryUUID();
      String deletedEntryUUID = getEntryUUID(deletedEntry);
      if (!operationEntryUUID.equals(deletedEntryUUID))
      {
        /*
         * The changes entry is not the same entry as the one on
         * the original change was performed.
         * Probably the original entry was renamed and replaced with
         * another entry.
         * We must not let the change proceed, return a negative
         * result and set the result code to NO_SUCH_OBJECT.
         * When the operation will return, the thread that started the operation
         * will try to find the correct entry and restart a new operation.
         */
        return new SynchronizationProviderResult.StopProcessing(
            ResultCode.NO_SUCH_OBJECT, null);
      }
    }
    else
    {
      // There is no replication context attached to the operation
      // so this is not a replication operation.
      CSN csn = generateCSN(deleteOperation);
      String modifiedEntryUUID = getEntryUUID(deletedEntry);
      ctx = new DeleteContext(csn, modifiedEntryUUID);
      deleteOperation.setAttachment(SYNCHROCONTEXT, ctx);

      final int maxDeletes = maxDeletesKeptAside;
      FakeDelOperation dropped = null;
      synchronized (replayOperations)
      {
        if (maxDeletes > 0)
        {
          if (replayOperations.size() >= maxDeletes)
          {
            dropped = replayOperations.pollFirstEntry().getValue();
          }
          replayOperations.put(csn, new FakeDelOperation(deleteOperation.getEntryDN(), csn, modifiedEntryUUID));
        }
      }
      /*
       * The oldest delete goes first: it is the least likely one to be missed by a replication server.
       * One which no replication server has taken - done while none took the changes, or while a
       * recovery which kept too many of them runs - is published by nobody from now on, and the
       * replicas which miss it keep the entry.
       */
      if (dropped != null && !dropped.isPublished())
      {
        logger.error(ERR_UNPUBLISHED_DELETE_DROPPED, getBaseDN(), dropped.getDN(), dropped.getCSN(), maxDeletes);
      }
    }

    return new SynchronizationProviderResult.ContinueProcessing();
  }

  /**
   * Implement the  handleConflictResolution phase of the addOperation.
   *
   * @param addOperation The AddOperation.
   * @return A SynchronizationProviderResult indicating if the operation
   *         can continue.
   */
  SynchronizationProviderResult handleConflictResolution(
      PreOperationAddOperation addOperation)
  {
    if (!addOperation.isSynchronizationOperation() && !brokerIsConnected())
    {
      LocalizableMessage msg = ERR_REPLICATION_COULD_NOT_CONNECT.get(getBaseDN());
      return new SynchronizationProviderResult.StopProcessing(
          ResultCode.UNWILLING_TO_PERFORM, msg);
    }

    if (fractionalConfig.isFractional())
    {
      if (addOperation.isSynchronizationOperation())
      {
        /*
         * Filter attributes here for fractional replication. If fractional
         * replication is enabled, we analyze the operation to suppress the
         * forbidden attributes in it so that they are not added in the local
         * backend. This must be called before any other plugin is called, to
         * keep coherency across plugin calls.
         */
        fractionalFilterOperation(addOperation, true);
      }
      else
      {
        /*
         * Direct access from an LDAP client : if some attributes are to be
         * removed according to the fractional configuration, simply forbid
         * the operation
         */
        if (fractionalFilterOperation(addOperation, false))
        {
          LocalizableMessage msg = NOTE_ERR_FRACTIONAL_FORBIDDEN_OPERATION.get(getBaseDN(), addOperation);
          return new SynchronizationProviderResult.StopProcessing(
            ResultCode.UNWILLING_TO_PERFORM, msg);
        }
      }
    }

    if (addOperation.isSynchronizationOperation())
    {
      AddContext ctx = (AddContext) addOperation.getAttachment(SYNCHROCONTEXT);
      /*
       * If an entry with the same entry uniqueID already exist then
       * this operation has already been replayed in the past.
       */
      String uuid = ctx.getEntryUUID();
      final DN replayedEntryDN;
      try
      {
        replayedEntryDN = findEntryDN(uuid);
      }
      catch (SearchFailedException e)
      {
        return searchDidNotRun(ctx.getCSN(), e);
      }
      if (replayedEntryDN != null)
      {
        return conflictResolutionFoundNothingToDo(addOperation);
      }

      /* The parent entry may have been renamed here since the change was done
       * on the first server, and another entry have taken the former dn
       * of the parent entry
       */

      String parentEntryUUID = ctx.getParentEntryUUID();
      // root entry have no parent, there is no need to check for it.
      if (parentEntryUUID != null)
      {
        // There is a potential of perfs improvement here
        // if we could avoid the following parent entry retrieval
        final DN parentDnFromCtx;
        try
        {
          parentDnFromCtx = findEntryDN(ctx.getParentEntryUUID());
        }
        catch (SearchFailedException e)
        {
          return searchDidNotRun(ctx.getCSN(), e);
        }
        if (parentDnFromCtx == null)
        {
          // The parent does not exist with the specified unique id
          // stop the operation with NO_SUCH_OBJECT and let the
          // conflict resolution or the dependency resolution solve this.
          return new SynchronizationProviderResult.StopProcessing(
              ResultCode.NO_SUCH_OBJECT, null);
        }

        DN entryDN = addOperation.getEntryDN();
        DN parentDnFromEntryDn = getServerContext().getBackendConfigManager()
            .getParentDNInSuffix(entryDN);
        if (parentDnFromEntryDn != null
            && !parentDnFromCtx.equals(parentDnFromEntryDn))
        {
          // parentEntry has been renamed
          // replication name conflict resolution is expected to fix that
          // later in the flow
          return new SynchronizationProviderResult.StopProcessing(
              ResultCode.NO_SUCH_OBJECT, null);
        }
      }
    }
    return new SynchronizationProviderResult.ContinueProcessing();
  }

  /**
   * Turns down an operation being replayed whose conflict resolution could not read the
   * data, so that the change is attempted again rather than applied on what a search
   * which did not run seemed to say.
   * <p>
   * The operation is reported as unavailable, which is what it is, and the search which
   * did not run is its error message: the change is retried in place, and left out of
   * the ServerState and asked for again if this server keeps failing to serve the
   * searches this phase reads the data with (issue #956). Nothing is logged here: this
   * hook runs on every attempt in place, and the error is reported once, with the
   * attempt which ended them, where a storage which failed to serve the operation is.
   *
   * @param csn the CSN of the change being replayed
   * @param e the search which did not run
   * @return the result which stops the operation
   */
  private SynchronizationProviderResult searchDidNotRun(CSN csn, SearchFailedException e)
  {
    return new SynchronizationProviderResult.StopProcessing(
        ResultCode.UNAVAILABLE, e.report(csn, getBaseDN()));
  }

  /**
   * Check that the broker associated to this ReplicationDomain has found
   * a Replication Server and that this LDAP server is therefore able to
   * process operations.
   * If not, set the ResultCode, the response message,
   * interrupt the operation, and return false
   *
   * @return  true when it OK to process the Operation, false otherwise.
   *          When false is returned the resultCode and the response message
   *          is also set in the Operation.
   */
  private boolean brokerIsConnected()
  {
    final IsolationPolicy isolationPolicy = config.getIsolationPolicy();
    if (isolationPolicy.equals(IsolationPolicy.ACCEPT_ALL_UPDATES))
    {
      // this policy imply that we always accept updates.
      return true;
    }
    if (isolationPolicy.equals(IsolationPolicy.REJECT_ALL_UPDATES))
    {
      // this isolation policy specifies that the updates are denied
      // when the broker had problems during the connection phase
      // Updates are still accepted if the broker is currently connecting..
      return !hasConnectionError();
    }
    // we should never get there as the only possible policies are
    // ACCEPT_ALL_UPDATES and REJECT_ALL_UPDATES
    return true;
  }

  /**
   * Implement the  handleConflictResolution phase of the ModifyDNOperation.
   *
   * @param modifyDNOperation The ModifyDNOperation.
   * @return A SynchronizationProviderResult indicating if the operation
   *         can continue.
   */
  SynchronizationProviderResult handleConflictResolution(
      PreOperationModifyDNOperation modifyDNOperation)
  {
    if (!modifyDNOperation.isSynchronizationOperation() && !brokerIsConnected())
    {
      LocalizableMessage msg = ERR_REPLICATION_COULD_NOT_CONNECT.get(getBaseDN());
      return new SynchronizationProviderResult.StopProcessing(
          ResultCode.UNWILLING_TO_PERFORM, msg);
    }

    if (fractionalConfig.isFractional())
    {
      if (modifyDNOperation.isSynchronizationOperation())
      {
        /*
         * Filter operation here for fractional replication. If fractional
         * replication is enabled, we analyze the operation and modify it if
         * necessary to stay consistent with what is defined in fractional
         * configuration.
         */
        fractionalFilterOperation(modifyDNOperation, true);
      }
      else
      {
        /*
         * Direct access from an LDAP client : something is inconsistent with
         * the fractional configuration, forbid the operation.
         */
        if (fractionalFilterOperation(modifyDNOperation, false))
        {
          LocalizableMessage msg = NOTE_ERR_FRACTIONAL_FORBIDDEN_OPERATION.get(getBaseDN(), modifyDNOperation);
          return new SynchronizationProviderResult.StopProcessing(
            ResultCode.UNWILLING_TO_PERFORM, msg);
        }
      }
    }

    ModifyDnContext ctx =
      (ModifyDnContext) modifyDNOperation.getAttachment(SYNCHROCONTEXT);
    if (ctx != null)
    {
      /*
       * This is a replication operation
       * Check that the modified entry has the same entryuuid
       * as was in the original message.
       */
      final String modifiedEntryUUID =
          getEntryUUID(modifyDNOperation.getOriginalEntry());
      if (!modifiedEntryUUID.equals(ctx.getEntryUUID()))
      {
        /*
         * The modified entry is not the same entry as the one on
         * the original change was performed.
         * Probably the original entry was renamed and replaced with
         * another entry.
         * We must not let the change proceed, return a negative
         * result and set the result code to NO_SUCH_OBJECT.
         * When the operation will return, the thread that started the operation
         * will try to find the correct entry and restart a new operation.
         */
        return new SynchronizationProviderResult.StopProcessing(
            ResultCode.NO_SUCH_OBJECT, null);
      }

      if (modifyDNOperation.getNewSuperior() != null)
      {
        /*
         * Also check that the current id of the
         * parent is the same as when the operation was performed.
         */
        String newParentId = findEntryUUID(modifyDNOperation.getNewSuperior());
        if (newParentId != null && ctx.getNewSuperiorEntryUUID() != null
            && !newParentId.equals(ctx.getNewSuperiorEntryUUID()))
        {
        return new SynchronizationProviderResult.StopProcessing(
            ResultCode.NO_SUCH_OBJECT, null);
        }
      }

      /*
       * If the object has been renamed more recently than this
       * operation, cancel the operation.
       */
      EntryHistorical hist = EntryHistorical.newInstanceFromEntry(
          modifyDNOperation.getOriginalEntry());
      if (hist.addedOrRenamedAfter(ctx.getCSN()))
      {
        return conflictResolutionFoundNothingToDo(modifyDNOperation);
      }
    }
    else
    {
      // There is no replication context attached to the operation
      // so this is not a replication operation.
      CSN csn = generateCSN(modifyDNOperation);
      String newParentId = null;
      if (modifyDNOperation.getNewSuperior() != null)
      {
        newParentId = findEntryUUID(modifyDNOperation.getNewSuperior());
      }

      Entry modifiedEntry = modifyDNOperation.getOriginalEntry();
      String modifiedEntryUUID = getEntryUUID(modifiedEntry);
      ctx = new ModifyDnContext(csn, modifiedEntryUUID, newParentId);
      modifyDNOperation.setAttachment(SYNCHROCONTEXT, ctx);
    }
    return new SynchronizationProviderResult.ContinueProcessing();
  }

  /**
   * Handle the conflict resolution.
   * Called by the core server after locking the entry and before
   * starting the actual modification.
   * @param modifyOperation the operation
   * @return code indicating is operation must proceed
   */
  SynchronizationProviderResult handleConflictResolution(
         PreOperationModifyOperation modifyOperation)
  {
    if (!modifyOperation.isSynchronizationOperation() && !brokerIsConnected())
    {
      LocalizableMessage msg = ERR_REPLICATION_COULD_NOT_CONNECT.get(getBaseDN());
      return new SynchronizationProviderResult.StopProcessing(
          ResultCode.UNWILLING_TO_PERFORM, msg);
    }

    if (fractionalConfig.isFractional())
    {
      if  (modifyOperation.isSynchronizationOperation())
      {
        /*
         * Filter attributes here for fractional replication. If fractional
         * replication is enabled, we analyze the operation and modify it so
         * that no forbidden attribute is added/modified/deleted in the local
         * backend. This must be called before any other plugin is called, to
         * keep coherency across plugin calls.
         */
        if (fractionalFilterOperation(modifyOperation, true) ==
          FRACTIONAL_BECOME_NO_OP)
        {
          // Every modifications filtered in this operation: the operation
          // becomes a no-op
          return conflictResolutionFoundNothingToDo(modifyOperation);
        }
      }
      else
      {
        /*
         * Direct access from an LDAP client : if some attributes are to be
         * removed according to the fractional configuration, simply forbid
         * the operation
         */
        switch(fractionalFilterOperation(modifyOperation, false))
        {
          case FRACTIONAL_HAS_NO_FRACTIONAL_FILTERED_ATTRIBUTES:
            // Ok, let the operation happen
            break;
          case FRACTIONAL_HAS_FRACTIONAL_FILTERED_ATTRIBUTES:
            // Some attributes not compliant with fractional configuration :
            // forbid the operation
            LocalizableMessage msg = NOTE_ERR_FRACTIONAL_FORBIDDEN_OPERATION.get(getBaseDN(), modifyOperation);
            return new SynchronizationProviderResult.StopProcessing(
              ResultCode.UNWILLING_TO_PERFORM, msg);
        }
      }
    }

    ModifyContext ctx =
      (ModifyContext) modifyOperation.getAttachment(SYNCHROCONTEXT);

    Entry modifiedEntry = modifyOperation.getModifiedEntry();
    if (ctx == null)
    {
      // No replication ctx attached => not a replicated operation
      // - create a ctx with : CSN, entryUUID
      // - attach the context to the op

      CSN csn = generateCSN(modifyOperation);
      ctx = new ModifyContext(csn, getEntryUUID(modifiedEntry));

      modifyOperation.setAttachment(SYNCHROCONTEXT, ctx);
    }
    else
    {
      // Replication ctx attached => this is a replicated operation being
      // replayed here, it is necessary to
      // - check if the entry has been renamed
      // - check for conflicts
      String modifiedEntryUUID = ctx.getEntryUUID();
      String currentEntryUUID = getEntryUUID(modifiedEntry);
      if (currentEntryUUID != null
          && !currentEntryUUID.equals(modifiedEntryUUID))
      {
        /*
         * The current modified entry is not the same entry as the one on
         * the original modification was performed.
         * Probably the original entry was renamed and replaced with
         * another entry.
         * We must not let the modification proceed, return a negative
         * result and set the result code to NO_SUCH_OBJECT.
         * When the operation will return, the thread that started the
         * operation will try to find the correct entry and restart a new
         * operation.
         */
         return new SynchronizationProviderResult.StopProcessing(
              ResultCode.NO_SUCH_OBJECT, null);
      }

      // Solve the conflicts between modify operations
      EntryHistorical historicalInformation =
        EntryHistorical.newInstanceFromEntry(modifiedEntry);
      modifyOperation.setAttachment(EntryHistorical.HISTORICAL,
                                    historicalInformation);

      if (historicalInformation.replayOperation(modifyOperation, modifiedEntry))
      {
        numResolvedModifyConflicts.incrementAndGet();
      }
    }
    return new SynchronizationProviderResult.ContinueProcessing();
  }

  /**
   * The preOperation phase for the add Operation.
   * Its job is to generate the replication context associated to the
   * operation. It is necessary to do it in this phase because contrary to
   * the other operations, the entry UUID is not set when the handleConflict
   * phase is called.
   *
   * @param addOperation The Add Operation.
   */
  void doPreOperation(PreOperationAddOperation addOperation)
  {
    final CSN csn = generateCSN(addOperation);
    final String entryUUID = getEntryUUID(addOperation);
    final AddContext ctx = new AddContext(csn, entryUUID,
        findEntryUUID(getServerContext().getBackendConfigManager()
            .getParentDNInSuffix(addOperation.getEntryDN())));
    addOperation.setAttachment(SYNCHROCONTEXT, ctx);
  }

  @Override
  public void publishReplicaOfflineMsg()
  {
    final CSN offlineCSN = pendingChanges.putReplicaOfflineMsg();
    if (offlineCSN == null && logger.isTraceEnabled())
    {
      /*
       * The announcement itself is made where the message is published, so nothing has to be
       * reported here: a message a change in flight held back was never announced, and the
       * announcement of one the broker refused has been withdrawn.
       */
      logger.trace("Replica " + getServerId() + " of domain baseDN=" + getBaseDN()
          + " could not announce itself offline: the message was not published - a change which"
          + " is still in flight holds it back, the broker had no session to write it to, or it"
          + " got no window credit for it, or for a change before it, or the replication server"
          + " did not read what was written to it, in the time the stop gives the replication server"
          + " - and " + pendingChanges.size() + " change(s) are pending");
    }
  }

  /**
   * {@inheritDoc}
   * <p>
   * A local delete the broker wrote is marked as published among the deletes kept aside: dropping
   * it from there later loses nothing a replication server has not taken.
   */
  @Override
  public boolean publish(UpdateMsg msg)
  {
    final boolean published = super.publish(msg);
    if (published && msg instanceof DeleteMsg)
    {
      deleteKeptAsidePublished(msg.getCSN());
    }
    return published;
  }

  /** Marks the delete kept aside with the provided CSN, if there is one, as taken by a replication server. */
  private void deleteKeptAsidePublished(CSN csn)
  {
    synchronized (replayOperations)
    {
      final FakeDelOperation delete = replayOperations.get(csn);
      if (delete != null)
      {
        delete.published();
      }
    }
  }

  /**
   * Check if an operation must be synchronized.
   * Also update the list of pending changes and the server RUV
   * @param op the operation
   */
  void synchronize(PostOperationOperation op)
  {
    ResultCode result = op.getResultCode();
    // Note that a failed non-replication operation might not have a change
    // number.
    CSN curCSN = OperationContext.getCSN(op);
    if (curCSN != null && config.isLogChangenumber())
    {
      op.addAdditionalLogItem(AdditionalLogItem.unquotedKeyValue(getClass(),
          "replicationCSN", curCSN));
    }

    if (result == ResultCode.SUCCESS)
    {
      if (op.isSynchronizationOperation())
      { // Replaying a sync operation
        numReplayedPostOpCalled.incrementAndGet();
        try
        {
          remotePendingChanges.commit(curCSN);
        }
        catch (NoSuchElementException e)
        {
          logger.error(ERR_OPERATION_NOT_FOUND_IN_PENDING, op, curCSN);
          return;
        }
        resetReplayFailureTracking();
      }
      else
      {
        // Generate a replication message for a successful non-replication
        // operation.
        LDAPUpdateMsg msg = LDAPUpdateMsg.generateMsg(op);

        if (msg == null)
        {
          /*
          * This is an operation type that we do not know about
          * It should never happen.
          */
          pendingChanges.remove(curCSN);
          logger.error(ERR_UNKNOWN_TYPE, op.getOperationType());
          return;
        }

        addEntryAttributesForCL(msg,op);

        // If assured replication is configured, this will prepare blocking
        // mechanism. If assured replication is disabled, this returns
        // immediately
        prepareWaitForAckIfAssuredEnabled(msg);
        try
        {
          msg.encode();
          pendingChanges.commitAndPushCommittedChanges(curCSN, msg);
        }
        catch (NoSuchElementException e)
        {
          logger.error(ERR_OPERATION_NOT_FOUND_IN_PENDING, op, curCSN);
          return;
        }
        // If assured replication is enabled, this will wait for the matching
        // ack or time out. If assured replication is disabled, this returns
        // immediately
        try
        {
          waitForAckIfAssuredEnabled(msg);
        } catch (TimeoutException ex)
        {
          // This exception may only be raised if assured replication is enabled
          logger.info(NOTE_DS_ACK_TIMEOUT, getBaseDN(), getAssuredTimeout(), msg);
        }
      }

      /*
       * If the operation is a DELETE on the base entry of the suffix
       * that is replicated, the generation is now lost because the
       * DB is empty. We need to save it again the next time we add an entry.
       */
      if (OperationType.DELETE.equals(op.getOperationType())
          && ((PostOperationDeleteOperation) op)
                .getEntryDN().equals(getBaseDN()))
      {
        generationIdSavedStatus = false;
      }

      if (!generationIdSavedStatus)
      {
        saveGenerationId(generationId);
      }
    }
    else if (!op.isSynchronizationOperation() && curCSN != null)
    {
      /*
       * A delete is kept aside as its conflicts are resolved, before the access control, the plugins
       * and the backend have had their say: one which did not go through is no change, and a
       * recovery would publish it as one - the replicas it reached would delete an entry this one
       * keeps.
       */
      if (op.getOperationType() == OperationType.DELETE)
      {
        synchronized (replayOperations)
        {
          replayOperations.remove(curCSN);
        }
      }
      // Remove an unsuccessful non-replication operation from the pending
      // changes list.
      pendingChanges.remove(curCSN);
      pendingChanges.pushCommittedChanges();
    }

    checkForClearedConflict(op);
  }

  /**
   * Check if the operation that just happened has cleared a conflict :
   * Clearing a conflict happens if the operation has free a DN that
   * for which an other entry was in conflict.
   * Steps:
   * - get the DN freed by a DELETE or MODRDN op
   * - search for entries put in the conflict space (dn=entryUUID'+'....)
   *   because the expected DN was not available (ds-sync-conflict=expected DN)
   * - retain the entry with the oldest conflict
   * - rename this entry with the freedDN as it was expected originally
   */
   private void checkForClearedConflict(PostOperationOperation op)
   {
     OperationType type = op.getOperationType();
     if (op.getResultCode() != ResultCode.SUCCESS)
     {
       // those operations cannot have cleared a conflict
       return;
     }

     DN freedDN;
     if (type == OperationType.DELETE)
     {
       freedDN = ((PostOperationDeleteOperation) op).getEntryDN();
     }
     else if (type == OperationType.MODIFY_DN)
     {
       freedDN = ((PostOperationModifyDNOperation) op).getEntryDN();
     }
     else
     {
       return;
     }

    SearchFilter filter;
    try
    {
      filter = LDAPFilter.createEqualityFilter(DS_SYNC_CONFLICT,
          ByteString.valueOfUtf8(freedDN.toString())).toSearchFilter();
    }
    catch (DirectoryException e)
    {
      // can not happen?
      logger.traceException(e);
      return;
    }

    SearchRequest request = newSearchRequest(getBaseDN(), SearchScope.WHOLE_SUBTREE, filter)
        .addAttribute(USER_AND_REPL_OPERATIONAL_ATTRS);
    InternalSearchOperation searchOp =  conn.processSearch(request);

     Entry entryToRename = null;
     CSN entryToRenameCSN = null;
     for (SearchResultEntry entry : searchOp.getSearchEntries())
     {
       EntryHistorical history = EntryHistorical.newInstanceFromEntry(entry);
       if (entryToRename == null)
       {
         entryToRename = entry;
         entryToRenameCSN = history.getDNDate();
       }
       else if (!history.addedOrRenamedAfter(entryToRenameCSN))
       {
         // this conflict is older than the previous, keep it.
         entryToRename = entry;
         entryToRenameCSN = history.getDNDate();
       }
     }

     if (entryToRename != null)
     {
       DN entryDN = entryToRename.getName();
       ModifyDNOperation newOp = renameEntry(
           entryDN, freedDN.rdn(), freedDN.parent(), false);

       ResultCode res = newOp.getResultCode();
       if (res != ResultCode.SUCCESS)
       {
        logger.error(ERR_COULD_NOT_SOLVE_CONFLICT, entryDN, res);
       }
     }
   }

  /**
   * Rename an Entry Using a synchronization, non-replicated operation.
   * This method should be used instead of the InternalConnection methods
   * when the operation that need to be run must be local only and therefore
   * not replicated to the RS.
   *
   * @param targetDN     The DN of the entry to rename.
   * @param newRDN       The new RDN to be used.
   * @param parentDN     The parentDN to be used.
   * @param markConflict A boolean indicating is this entry should be marked
   *                     as a conflicting entry. In such case the
   *                     DS_SYNC_CONFLICT attribute will be added to the entry
   *                     with the value of its original DN.
   *                     If false, the DS_SYNC_CONFLICT attribute will be
   *                     cleared.
   *
   * @return The operation that was run to rename the entry.
   */
  private ModifyDNOperation renameEntry(DN targetDN, RDN newRDN, DN parentDN,
      boolean markConflict)
  {
    ModifyDNOperation newOp = new ModifyDNOperationBasis(
        conn, nextOperationID(), nextMessageID(), new ArrayList<Control>(0),
        targetDN, newRDN, false, parentDN);

    if (markConflict)
    {
      Attribute attr = Attributes.create(DS_SYNC_CONFLICT, targetDN.toString());
      newOp.addModification(new Modification(ModificationType.REPLACE, attr));
    }
    else
    {
      Attribute attr = Attributes.empty(DS_SYNC_CONFLICT);
      newOp.addModification(new Modification(ModificationType.DELETE, attr));
    }

    runAsSynchronizedOperation(newOp);
    return newOp;
  }

  private void runAsSynchronizedOperation(Operation op)
  {
    op.setInternalOperation(true);
    op.setSynchronizationOperation(true);
    op.setDontSynchronize(true);
    op.run();
  }

  /** Delete this ReplicationDomain. */
  void delete()
  {
    shutdown();
    removeECLDomainCfg();
  }

  /** Shutdown this ReplicationDomain. */
  public void shutdown()
  {
    if (shutdown.compareAndSet(false, true))
    {
      /*
       * Wait for the changes which are being applied before the ServerState is flushed for
       * the last time: the flush thread stopped below is the last thing which saves it, so a
       * change which reaches the backend after that save is in the data and in no
       * ServerState (issue #908). The flag was just set, so this waits for the attempts
       * which had started already and no new one begins.
       */
      awaitReplayDrained();

      synchronized (recoveryLock)
      {
        if (rsUpdater != null)
        {
          rsUpdater.initiateShutdown();
        }
        // A publisher which waits to have the session started again has nothing left to wait for.
        recoveryLock.notifyAll();
      }

      // stop the thread in charge of flushing the ServerState.
      flushThread.initiateShutdown();
      synchronized (flushThread)
      {
        flushThread.notifyAll();
      }
      /*
       * A session restart which is sitting through its backoff has nothing left to wait
       * for either, and this thread waits for the checkpointer below: a restart left to
       * wait out a backend which is not what is going away would hold this shutdown for
       * as long as the backoff it had climbed to.
       */
      wakeSessionRestartBackoff();

      DirectoryServer.deregisterAlertGenerator(this);
      getServerContext().getBackendConfigManager()
        .deregisterLocalBackendInitializationListener(this);
      DirectoryServer.deregisterShutdownListener(this);

      // stop the ReplicationDomain, under the lock which the replay thread restarting the
      // session after a failed replay holds: it must not bring a broker and a listener
      // thread back up on a domain whose alert generator, flush thread and RSUpdater have
      // just been taken away.
      synchronized (serviceStateLock)
      {
        disableService();
      }
    }

    /*
     * Wait for completion of the ServerStateFlush thread, but not for longer than the budget
     * it is given: a thread which is gone - killed by an Error on its way to the backend, say
     * - is never going to report that it is done, and a shutdown which waits for it forever
     * takes the shutdown of the server down with it. join() covers both, and a thread which
     * was never started as well.
     *
     * Every caller waits, the one which lost the race above included: returning at once would
     * let it go on while the checkpointer is still writing. What the loser gets is the budget
     * from its own arrival, which starts before the winner has asked the checkpointer to stop
     * - the winner may still be in awaitReplayDrained() - so its wait may end, and log the
     * whole budget as spent, while the winner is still waiting: a second shutdown() of a
     * domain whose checkpointer is stuck can return before the first one.
     */
    try
    {
      flushThread.join(FLUSH_THREAD_SHUTDOWN_TIMEOUT_IN_MS);
      if (flushThread.isAlive())
      {
        logger.error(ERR_STATE_CHECKPOINTER_NOT_STOPPED, getBaseDN(), FLUSH_THREAD_SHUTDOWN_TIMEOUT_IN_MS);
      }
    } catch (InterruptedException e)
    {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Marks the specified message as the one currently processed by a replay thread.
   *
   * @param msg the message being processed
   * @return {@code false} if the change is already committed, the domain has forgotten
   *         it, the delivery was cancelled, or a retry has replaced this stale delivery
   */
  boolean markInProgress(LDAPUpdateMsg msg)
  {
    if (remotePendingChanges.markInProgress(msg))
    {
      return true;
    }
    /*
     * This delivery is not replayed, but it was taken off the replay queue all the same:
     * count it as processed, or replication-processed-updates would drift away from what
     * the session delivered - that attribute counts the deliveries this replica took off
     * the session, not the ones which reached the replay. No ack is owed for it either
     * way, though not always for the same reason. When the change was taken over, this
     * copy came over a session which has been torn down since and the delivery which took
     * over from it carries the ack. When a disabled domain forgot the change, no delivery
     * takes over and none is acked: the session that one came over is gone as well, so an
     * ack would reach nobody, and a server waiting on an assured write times it out the
     * way it does for every change in flight when a domain is taken out of the topology
     * for an import or a restore.
     */
    incProcessedUpdates();
    return false;
  }

  /**
   * Create and replay a synchronized Operation from an UpdateMsg.
   * <p>
   * The change is given back on the way out of a replay which was unwound before it
   * reached one of the roads which give it back: a change which stays owned by a thread
   * which is not replaying it anymore is refused as a duplicate on every later delivery,
   * so this domain's ServerState would never move past it (issue #922).
   *
   * @param msg
   *          The UpdateMsg to be replayed.
   * @param replayThreadShutdown
   *          whether the replay thread was asked to stop
   */
  void replay(LDAPUpdateMsg msg, AtomicBoolean replayThreadShutdown)
  {
    try
    {
      replayChangeAndTheChangesWaitingForIt(msg, replayThreadShutdown);
    }
    catch (Throwable t)
    {
      /*
       * The roads which run to their end give the change back themselves, so what is left
       * to give back here is a change whose replay was unwound over them: by an
       * OutOfMemoryError, which is left to end this thread, or by a throw from what the
       * replay runs once the ack of the delivery has been published - the give-back of the
       * change and the hand-out of the changes which were waiting for it are on that road.
       *
       * It takes the road of a failed replay rather than being handed back on the spot, so
       * that a change which keeps unwinding the replays it is given to is counted as
       * failing and is eventually given up on: handing it back bare would have this domain
       * ask for it, and restart its session for it, for as long as the server is up.
       *
       * The changes this thread parked as waiting for another change are given back too,
       * and before the road above runs: that road restarts the session, and a change which
       * is still owned when the replication server sends it again over it is turned down as
       * a duplicate - the one delivery which could have taken it over (issue #954).
       *
       * Which change this thread owns is read first of all, and that read takes no lock and
       * allocates nothing: everything below is gated on the answer, so a lookup which threw
       * in its turn - on the road out of a JVM which has just refused an allocation - would
       * leave the change listed, uncommitted and owned by a thread which is about to end,
       * which is the state this whole issue is about. It is read before the parked changes
       * are given back rather than after, because that give-back allocates and can throw on
       * the same road, and the last resort below can only hand back a change it was told
       * about.
       */
      CSN owned = null;
      try
      {
        owned = remotePendingChanges.getChangeOwnedByCurrentThread();
        /*
         * Asked for without the backoff on the two roads recoverFromReplayFailure() asks
         * for it without on: a thread which is stopping, and one which an OutOfMemoryError
         * is ending - the backend is not what is going away. What is asked for is not what
         * is run: a request is never answered by less than it asked for, so a restart
         * another road asked for with the backoff, or one given back with it, keeps its
         * wait whichever thread runs it.
         */
        final List<CSN> parkedGivenBack = giveBackParkedChanges(
            replayThreadShutdown.get() || t instanceof OutOfMemoryError
                ? SessionRestart.NOW : SessionRestart.AFTER_BACKOFF);
        if (owned != null)
        {
          if (replayThreadShutdown.get() || shutdown.get() || disabled)
          {
            /*
             * The replay was not failing, it was being abandoned: this thread is stopping
             * because their number is being changed, or the domain is going away or is
             * being imported into. The change is handed back without being counted against
             * its give-up budget, which is the road a replay abandoned that way takes.
             */
            abandonReplay(owned);
          }
          else
          {
            /*
             * A JVM which has run out of memory is told apart here rather than reported on
             * its own road: the change is given back counted, the way every other unwound
             * replay gives it back, but the line which says it is being asked for again is
             * not built - that asks the JVM for the memory it has just refused - and the
             * restart is asked for without the backoff, since the thread which runs it is
             * on its way out. That holds for the restart as first run: one which throws is
             * given back with the backoff, as any restart which could not run is, and the
             * last resort below runs what is standing - the given-back request, merged with
             * its own - on this same thread, backoff and all. Only a restart which throws
             * there as well is left to the state checkpointer.
             *
             * A change whose budget is spent is still reported and still raises its alert
             * on this road: it is the one line which says this replica has diverged, and an
             * operator who is not told would be left with a replica which is silently
             * behind. That is the deliberate exception to the rule above.
             */
            recoverFromReplayFailure(owned, replayThreadShutdown, t instanceof OutOfMemoryError);
          }
          /*
           * The change is handed back and counted as the road it took counts it: the last
           * resort below speaks for a give-back which did not run, and a throw out of what
           * follows - the restart the parked changes are run with, or the line which says it
           * is held - is not one. Left set, that throw would have the last resort report the
           * change as "released without its failure being counted", which is the one line an
           * operator acts on, and it would be false.
           */
          owned = null;
        }
        if (!parkedGivenBack.isEmpty() && !replayThreadShutdown.get() && !sessionHasAnOwner())
        {
          /*
           * The road the change this thread was replaying took may have run the restart the
           * give-back asked for - they ask for the same one - and it may have had none to
           * run: this thread owned no change, or the change it owned was given up on. What
           * is still requested is run here rather than left standing: the state
           * checkpointer would run it within its tick, so this is the latency of the
           * delivery the changes which were handed back wait for, and nothing more - a
           * request this thread leaves is not lost.
           *
           * A thread which is stopping leaves it standing, the way abandonReplay() does:
           * the state checkpointer runs one restart for every change the threads of the
           * pool hand back on their way out, rather than each of them running one while
           * the configuration change which is stopping them waits. A domain whose session
           * has an owner is left alone the way the give-back left it - its request there
           * stands for the state checkpointer to run once the owner is gone, which is why it
           * handed back no change to run a restart for (see sessionHasAnOwner()) - and a
           * request another thread left standing is not this one's to spend on a restart
           * which is refused where it runs.
           */
          if (!runRequestedSessionRestarts())
          {
            /*
             * The changes above were reported as given back to a replication server which
             * "still owns it and sends it again", and it does not send them yet: a total
             * update is being processed over the session, the restart which brings them back
             * waits for it, and the state checkpointer runs it once it is over - the same
             * hold, and the same line, a change whose replay failed is reported with. One
             * line per change, the way the give-back reports them: these are the changes
             * this one is about, and nothing else says they wait.
             *
             * Built on the road out of a JVM which has run out of memory too, where the line
             * of a failed replay is not: the give-back has already built one line per change
             * on that road, so what this asks the JVM for is not memory it was spared.
             */
            for (CSN csn : parkedGivenBack)
            {
              logger.info(NOTE_REPLAY_SESSION_RESTART_HELD_BY_TOTAL_UPDATE, csn, getBaseDN());
            }
          }
        }
      }
      catch (Throwable recoveryFailure)
      {
        /*
         * The give-back is the road which hands the change over, so a throw out of it - an
         * allocation which fails in its turn, where what unwound the replay was a JVM out
         * of memory - would leave the change owned by this thread after all. Hand it back
         * bare, without the failure count that road did not reach, and restart the session
         * so that it is delivered again: this is the last resort, the throwable is rethrown
         * whatever happens here, and the thread this runs on may well be ending on it. A
         * restart which can not run here leaves its request standing, and the state
         * checkpointer of this domain runs it: one which threw asks for itself again on
         * its way out, one a total update is being processed over the session is not run
         * while it lasts, and one a domain whose session has an owner would refuse is not
         * run at all rather than spent on the refusal.
         *
         * The restart is asked for once the change is released and not before, the way
         * every road which releases one asks: asked for first, it could be taken and run
         * by another thread while this one still owned the change, and the delivery the
         * new session brought would be turned down as the duplicate of a change a replay
         * thread owns, with nothing left standing to ask for it again.
         */
        if (owned != null)
        {
          remotePendingChanges.replayFailed(owned);
          sessionRestarts.request(SessionRestart.NOW);
          /*
           * Reported and restarted under guards of their own, and in that order: the report
           * is the line an operator acts on, and the restart is what has the change
           * delivered again - so a report which can not be formatted, on a road an
           * OutOfMemoryError leads to, must not cost the restart.
           */
          try
          {
            logger.error(ERR_REPLAY_GIVE_BACK_FAILED, owned, getBaseDN(),
                stackTraceToSingleLineString(recoveryFailure));
          }
          catch (Throwable reportFailure)
          {
            suppress(recoveryFailure, reportFailure);
          }
        }
        try
        {
          /*
           * Outside the guard above: three roads reach here with a request standing and no
           * change of this thread's to hand back, and all are the parked changes' - the
           * give-back which released them asks for the restart before it reports them, and
           * a throw out of the report - the JVM which unwound this replay is out of memory
           * - leaves the request standing; a restart the parked road ran and which threw
           * has asked for one again on its way out; and a throw out of the line which says
           * a total update holds that restart leaves the request standing too, where it is
           * refused until the total update is over. The changes it released are
           * listed, uncommitted and unowned, so the request is what brings them back, and
           * this thread is the one there to run it (issue #954). A give-back which threw
           * before it released anything left the parked changes as they were, owned by this
           * thread and handed out by getNextUpdate() to whichever thread calls it first once
           * what they wait for is gone: nothing here can do better for those.
           *
           * Not run on a domain whose session has an owner, the way no road of a failed
           * replay runs it there: the restart is refused where it runs and the request
           * would be spent on the refusal, while a request left standing is run by the
           * state checkpointer once the owner is gone - or forgotten with the pending
           * changes it was made for, when the owner forgets them on its way out.
           */
          if (!sessionHasAnOwner())
          {
            runRequestedSessionRestarts();
          }
        }
        catch (Throwable restartFailure)
        {
          /*
           * Nothing is left to try here: the changes are listed, uncommitted and unowned,
           * and the restart which threw has asked for one again, so the session restart
           * the state checkpointer runs delivers them again. This goes with the throwable
           * which is rethrown below rather than being reported on its own.
           */
          suppress(recoveryFailure, restartFailure);
        }
        // The error which unwound the replay is the one reported, whatever the give-back
        // ran into on top of it.
        suppress(t, recoveryFailure);
      }
      throw t;
    }
  }

  /**
   * Records the second throwable as one the first suppressed, unless the two are one and
   * the same.
   * <p>
   * A JVM which has run out of memory hands out the error it prepared before it ran out as
   * often as it is asked for one, so the roads out of a replay can carry the same instance
   * twice - and a throwable can not suppress itself.
   *
   * @param thrown the throwable which is reported
   * @param alsoThrown what was met on the way out of it
   */
  private static void suppress(Throwable thrown, Throwable alsoThrown)
  {
    if (thrown != alsoThrown)
    {
      thrown.addSuppressed(alsoThrown);
    }
  }

  /**
   * Replays the change of the provided message, then the changes which were waiting for
   * it, for as long as there are some.
   *
   * @param msg
   *          The UpdateMsg to be replayed.
   * @param replayThreadShutdown
   *          whether the replay thread was asked to stop
   */
  private void replayChangeAndTheChangesWaitingForIt(
      LDAPUpdateMsg msg, AtomicBoolean replayThreadShutdown)
  {
    // Try replay the operation, then flush (replaying) any pending operation
    // whose dependency has been replayed until no more left.
    do
    {
      Operation op = null; // the last operation on which replay was attempted
      boolean dependency = false;
      boolean replayFailed = false;
      boolean replayAbandoned = false;
      String replayErrorMsg = null;
      CSN csn = null;
      /*
       * Read once, before anything of this delivery has run, so that the report of an ack
       * which could not be published names the change even when reading it off the message
       * is what threw: that report is written on the way out of a road which is already
       * failing, and it must not be the throw which unwinds the replay.
       */
      final CSN delivered = msg.getCSN();
      try
      {
        // The next operation for which to attempt replay.
        // This local variable allow to keep error messages in the "op" local
        // variable until the next loop iteration starts.
        // "op" is already initialized to the next Operation because of the
        // error handling paths.
        Operation nextOp = op = msg.createOperation(conn);
        /*
         * The code this server puts on an internal error is a configuration knob: it is
         * read once here so that every attempt of this delivery, and the verdict which
         * follows them, are judged against the same one. Read inside the try - the ack of
         * a delivery is published in the finally below, whatever the delivery ran into -
         * and once the operation is built, so that a failure of the read is a failure of
         * an attempt rather than a message no operation could be built from.
         */
        final ResultCode serverErrorResultCode =
            getServerContext().getCoreConfigManager().getServerErrorResultCode();
        dependency = remotePendingChanges.checkDependencies(op, msg);
        boolean replayDone = false;
        boolean firstAttempt = true;
        /*
         * The search conflict resolution could not run on the last attempt, when it ended
         * on one: the result code of the operation says nothing of it - it is the conflict
         * the operation failed on - so the failure of the server below the loop is told
         * here, and reported there once the attempts are spent.
         */
        SearchFailedException searchFailedResolvingConflict = null;
        int retryCount = IN_PLACE_REPLAY_ATTEMPTS;
        while (!dependency && !replayDone && retryCount-- > 0)
        {
          /*
           * What this attempt ends on, not what an earlier one did: an attempt the server
           * refuses before it reaches the data makes no search, and the verdict below the
           * loop reads the attempt which spent the last of them.
           */
          searchFailedResolvingConflict = null;
          /*
           * The flags which say this domain is going down, or that its data is being
           * replaced, are read before the lock as well as under it. The replay threads are
           * a pool shared by every domain of this server, so a thread which took a change
           * of a domain which is going down should not queue behind the wait for that
           * domain: the changes of every other domain are behind it in the same pool.
           *
           * The read under the lock is the one which decides; the one above it is a
           * scheduling optimisation for the common case and nothing more. It cannot keep
           * this thread out of the queue: the flag can be set and the writer can queue
           * between the two reads, and a reader which arrives behind a queued writer blocks
           * even on a lock which is not the fair kind.
           */
          boolean goingDown = replayThreadShutdown.get() || shutdown.get() || disabled || importingData;
          if (!goingDown)
          {
            /*
             * Every attempt made on the backend is under this lock, and so is the decision
             * to make one: a domain on its way down takes it exclusively once it has set
             * the flag read here, so a change which reaches the backend is recorded in the
             * ServerState which is saved on the way down, or is not applied at all
             * (issue #908).
             */
            replayReadLock.lock();
            try
            {
              goingDown = replayThreadShutdown.get() || shutdown.get() || disabled || importingData;
              if (!goingDown)
              {
                if (!firstAttempt)
                {
                  /*
                   * Every attempt runs an operation of its own. An Operation which already ran
                   * carries the request controls and the access log items of that run, so
                   * re-running the same one stacks one ManageDsaIT control - and one access log
                   * record - per attempt. It also picks up the new state of the UpdateMsg when
                   * conflict resolution rewrote it.
                   *  Note: When msg is a DeleteMsg, the DeleteOperation is properly created
                   *  with subtreeDelete request control when needed.
                   */
                  nextOp = msg.createOperation(conn);
                }
                firstAttempt = false;

                // Try replay the operation
                op = nextOp;
                op.setInternalOperation(true);
                op.setSynchronizationOperation(true);

                // Always add the ManageDSAIT control so that updates to referrals
                // are processed locally.
                op.addRequestControl(new LDAPControl(OID_MANAGE_DSAIT_CONTROL));

                // Warning: specific processing ahead. See OPENDJ-2792
                if (op instanceof ModifyOperation)
                {
                  ModifyOperation modifyOperation = (ModifyOperation) op;
                  /*
                   * The DN this looks for is compared with what the operation reports rather
                   * than the other way round: getEntryDN() returns null - and reports
                   * INVALID_DN_SYNTAX - for an operation whose raw DN does not parse, and the
                   * replay must report that once and step over the change rather than throw
                   * before the CSN of the operation has been read, which would keep the change
                   * out of the ServerState and have it asked for again for the whole give-up
                   * window (issue #928).
                   */
                  if (SET_PERMISSIVE_MODIFY_FOR_DN.equals(modifyOperation.getEntryDN()))
                  {
                    op.addRequestControl(new LDAPControl(OID_PERMISSIVE_MODIFY_CONTROL));
                  }
                }

                csn = OperationContext.getCSN(op);
                op.run();

                ResultCode result = op.getResultCode();

                if (result != ResultCode.SUCCESS)
                {
                  if (isConflictResolutionNoOp(op))
                  {
                    // Pre-operation conflict resolution detected that the operation
                    // was a no-op. For example, an add which has already been
                    // replayed, or a modify DN operation on an entry which has been
                    // renamed by a more recent modify DN.
                    // The change is in the data: push it to the serverState.
                    replayDone = true;
                    recordChangeResolved(csn);
                  }
                  else if (result == ResultCode.BUSY)
                  {
                    /*
                     * We probably could not get a lock (OPENDJ-885). Give the server
                     * another chance to process this operation immediately.
                     */
                    Thread.yield();
                    continue;
                  }
                  else if (isServerFailure(result, serverErrorResultCode))
                  {
                    /*
                     * It can happen when a rebuild is performed or the backend is
                     * offline (OPENDJ-49), or when the storage failed to serve the
                     * operation. Give the server another chance to process this
                     * operation after some time.
                     */
                    Thread.sleep(50);
                    continue;
                  }
                  else
                  {
                    ConflictResolution resolution = ConflictResolution.NOTHING_TO_DO;
                    try
                    {
                      if (op instanceof ModifyOperation)
                      {
                        ModifyOperation castOp = (ModifyOperation) op;
                        dependency = remotePendingChanges.checkDependencies(castOp);
                        ModifyMsg modifyMsg = (ModifyMsg) msg;
                        resolution = dependency ? resolution : solveNamingConflict(castOp, modifyMsg);
                      }
                      else if (op instanceof DeleteOperation)
                      {
                        DeleteOperation castOp = (DeleteOperation) op;
                        dependency = remotePendingChanges.checkDependencies(castOp);
                        resolution = dependency ? resolution : solveNamingConflict(castOp, msg);
                      }
                      else if (op instanceof AddOperation)
                      {
                        AddOperation castOp = (AddOperation) op;
                        AddMsg addMsg = (AddMsg) msg;
                        dependency = remotePendingChanges.checkDependencies(castOp);
                        resolution = dependency ? resolution : solveNamingConflict(castOp, addMsg);
                      }
                      else if (op instanceof ModifyDNOperation)
                      {
                        ModifyDNOperation castOp = (ModifyDNOperation) op;
                        ModifyDNMsg modifyDNMsg = (ModifyDNMsg) msg;
                        dependency = remotePendingChanges.checkDependencies(modifyDNMsg);
                        resolution = dependency ? resolution : solveNamingConflict(castOp, modifyDNMsg);
                      }
                      // else: unknown type of operation ?! there is nothing to replay
                    }
                    catch (SearchFailedException e)
                    {
                      /*
                       * Conflict resolution reads the data with a search of the entryUUID, and
                       * that search did not run: nothing was decided here, and whether the entry
                       * is still in the data is not known. Report the failure of the server it
                       * is rather than let a caller read "no entry" out of a search which never
                       * answered. It is logged once the attempts in place are spent rather than
                       * on every one of them, as a storage which failed to serve the operation
                       * is: a backend which is down for a while fails every attempt of every
                       * change delivered meanwhile.
                       */
                      searchFailedResolvingConflict = e;
                      resolution = ConflictResolution.SEARCH_FAILED;
                    }

                    if (!dependency)
                    {
                      switch (resolution)
                      {
                      case NOTHING_TO_DO:
                        // the update became a dummy update and the result
                        // of the conflict resolution phase is to do nothing.
                        // however we still need to push this change to the serverState
                        replayDone = true;
                        recordChangeResolved(csn);
                        break;

                      case SEARCH_FAILED:
                        /*
                         * Conflict resolution could not read the data, so the change is not in
                         * it and nothing was concluded about the entry it targets. Give it the
                         * in-place attempts a storage which failed gets - a storage busy for a
                         * moment must not cost a session restart - and leave it out of the
                         * ServerState once they are spent, which the failure of the server
                         * below the loop reports and acts on. A change which is not in the data
                         * must not advance the ServerState (issue #889).
                         */
                        Thread.sleep(50);
                        break;

                      case FAILED:
                        if (serverErrorResultCode.equals(result))
                        {
                          /*
                           * The result code is the one this server puts on an internal error and is
                           * one conflict resolution knows how to solve, so the change was left to it
                           * rather than treated as a failure of the server: it had its chance and
                           * could not solve it, so the storage failing is what is left. Give it the
                           * in-place attempts an UNAVAILABLE gets - a storage busy for a moment must
                           * not cost a session restart - and leave the change out of the ServerState
                           * once they are spent, which the failure of the server below the loop
                           * reports and acts on, reading the result of the attempt which spent the
                           * last of them. A change which is not in the data must not advance the
                           * ServerState (issue #889).
                           */
                          Thread.sleep(50);
                          break;
                        }
                        /*
                         * The operation did not fail on a naming conflict and not on the server
                         * either: the change can not be applied on this replica. Skip it so that the
                         * replica keeps replaying the changes which follow, but report the error in
                         * the ack and tell the administrator that the data now diverge.
                         */
                        final LocalizableMessage errorMsg = ERR_ERROR_REPLAYING_OPERATION.get(
                            op, csn, result, op.getErrorMessage());
                        logger.error(errorMsg);
                        replayErrorMsg = errorMsg.toString();
                        replayDone = true;
                        skipUnreplayableChange(csn, errorMsg);
                        break;

                      default:
                        /*
                         * Try replaying the change again: the next attempt creates an operation
                         * reflecting the new state of the UpdateMsg after conflict resolution
                         * modified it, and dependencies might have been replayed by now.
                         */
                        break;
                      }
                    }
                  }
                }
                else
                {
                  replayDone = true;
                }
              }
            }
            finally
            {
              replayReadLock.unlock();
            }
          }
          if (goingDown)
          {
            /*
             * Either this replay thread or this domain is going away, or the domain is
             * being imported into or restored, so let's leave. The change was never
             * applied, so the ack says so - an assured write must not be told that a
             * change this replica is asking for again is in the data here - and the change
             * is given back to the replication server rather than left listed as being
             * replayed by a thread which is gone. Handing it back stops and starts the
             * session, so it waits until the ack has been published on the session this
             * delivery came over.
             *
             * A disabled domain saved its ServerState, cleared it from memory and forgot
             * its pending changes: a thread which kept applying changes into the backend
             * being imported into would have every one of its commits fail on a map which
             * is empty, one ERR_OPERATION_NOT_FOUND_IN_PENDING per change in flight, and
             * would be writing into a backend the import owns. abandonReplay() knows there
             * is nothing left to hand back in that case.
             */
            replayErrorMsg =
                NOTE_REPLAY_ABANDONED_CHANGE.get(msg.getCSN(), getBaseDN()).toString();
            replayAbandoned = true;
            replayDone = true;
            break;
          }
        }

        if (!replayDone && !dependency)
        {
          final ResultCode lastResult = op.getResultCode();
          /*
           * BUSY is a lock which could not be taken (OPENDJ-885): the in-place attempts
           * only yield to the thread which holds it, so a lock held for a while burns
           * every one of them in no time. It is as transient as a storage which failed,
           * and the change is just as absent from the data. So is a change whose last
           * attempt came back with the configured server-error-result-code, whether or
           * not conflict resolution owns that code: it had its chance, and what is left
           * is the storage failing to serve the operation. The result of that attempt is
           * what decides, so that this branch reports the failure it is acting on: an
           * attempt which ended on something conflict resolution kept rewriting is the
           * loop below, however the attempts before it ended. So is an attempt whose
           * conflict resolution could not read the data, which the attempt itself says
           * rather than its result code: that one is the conflict the operation failed
           * on, not the search which did not run (issue #956).
           */
          if (isServerFailure(lastResult, serverErrorResultCode)
              || ResultCode.BUSY.equals(lastResult)
              || serverErrorResultCode.equals(lastResult)
              || searchFailedResolvingConflict != null)
          {
            /*
             * The server kept failing to apply the change, so the change is not in the data.
             * Leave it out of the ServerState, otherwise the replication server would never
             * send it again and this replica would silently diverge while reporting itself
             * up to date.
             *
             * The error reported is the operation's, unless the attempt ended on a search
             * conflict resolution could not run: the operation then only says which conflict
             * it failed on, and the search is what failed.
             */
            final Object error = searchFailedResolvingConflict != null
                ? searchFailedResolvingConflict.report(csn, getBaseDN())
                : op.getErrorMessage();
            final LocalizableMessage message = ERR_ERROR_REPLAYING_OPERATION.get(
                op, csn, lastResult, error);
            logger.error(message);
            replayErrorMsg = message.toString();
            replayFailed = true;
          }
          else
          {
            // Conflict resolution kept rewriting an operation which kept failing.
            // Continue with the next change but the servers could now become inconsistent.
            // Let the repair tool know about this.
            final LocalizableMessage message = ERR_LOOP_REPLAYING_OPERATION.get(
                op, op.getErrorMessage());
            logger.error(message);
            numUnresolvedNamingConflicts.incrementAndGet();
            replayErrorMsg = message.toString();
            skipUnreplayableChange(csn, message);
          }
        }
      } catch (Exception e)
      {
        if (op == null)
        {
          /*
           * No operation could be built from this message: createOperation() threw,
           * whether it said so with a decoding exception or with an unchecked one. There
           * is nothing to retry and no delivery which would build one any better.
           *
           * The decoding exceptions are caught here rather than in a catch of their
           * own because such a catch would span the whole replay, including what runs
           * after the operation did - solveNamingConflict() calls addConflict() there -
           * and a change whose operation ran must never be given up on where it failed.
           */
          replayErrorMsg = giveUpOnUndecodableChange(msg, e);
        }
        else
        {
          /*
           * An Exception happened during the replay process: the change is not in the
           * data, so it must not be recorded as replayed.
           * Let the repair tool know about this.
           *
           * The operation was built, so whatever failed is a failure of this attempt
           * rather than a verdict on every delivery of the change - including a failure
           * before the CSN of the operation was read, such as the entry DN of a
           * ModifyMsg which does not parse leaving getEntryDN() null. Giving up on it
           * where it is reported would record a change which never reached the backend
           * in the ServerState, which is issue #889 by another route; it is left out of
           * the ServerState and asked for again instead, and the give-up budget bounds
           * how long this replica keeps asking.
           */
          final LocalizableMessage message =
              ERR_EXCEPTION_REPLAYING_OPERATION.get(op, stackTraceToSingleLineString(e));
          logger.error(message);
          replayErrorMsg = message.toString();
          replayFailed = true;
        }
      }
      catch (OutOfMemoryError e)
      {
        /*
         * The JVM is out of memory, which is not something to carry on replaying from: the
         * error is left to unwind the replay thread, which ends on it (issue #923). It is
         * not turned into a report of its own here either - the stack trace of an error
         * which can be raised anywhere says little, and the uncaught exception handler of
         * DirectoryThread writes the one line this is worth, with an alert.
         *
         * The other errors of the JVM take the road below. A StackOverflowError is met by
         * the thread which recursed and is gone once the stack has unwound, and the entry
         * being replayed is what raises it rather than the state of this server: ending a
         * thread on it would have one change this replica can not replay cost it a replay
         * thread per delivery, and nothing creates a replay thread to replace one which
         * ends.
         *
         * The change is given back, counted as failing and asked for again on the way out
         * (issue #922). The one thing done here is to make the ack this delivery publishes
         * below say that the change was not applied: a replica which is asking for a change
         * again must not have told an assured write that it is in the data here. It is a
         * constant rather than a message built from the change, because building one asks
         * the JVM for the memory it has just refused.
         */
        replayErrorMsg = REPLAY_RAN_OUT_OF_MEMORY;
        throw e;
      }
      catch (Error e)
      {
        /*
         * An Error out of the replay - a LinkageError met where a plugin or a backend class
         * is loaded, an AssertionError - unwinds every road this replay has out of here, the
         * ones which give the change back among them. The change is not in the data, so it
         * is reported and given back here, on the road every other failed replay takes: the
         * ack below says it was not applied, the failure counts against the give-up budget
         * of the change, the session is restarted for it to be delivered again (issue #922)
         * and the changes which were waiting for this one are replayed rather than left
         * waiting for a thread to hand them out.
         *
         * It is not given up on where no operation could be built from the message, which is
         * what an Exception at that point means: an Error says that this server could not run
         * the replay, not that the message is one no delivery could ever build an operation
         * from.
         */
        final LocalizableMessage message = ERR_ERROR_REPLAYING_CHANGE.get(
            msg.getCSN(), getBaseDN(), stackTraceToSingleLineString(e));
        logger.error(message);
        replayErrorMsg = message.toString();
        replayFailed = true;
      }
      finally
      {
        if (!dependency)
        {
          /*
           * The ack is per delivery, and it says what this delivery did: a change which
           * failed is not in the data now, whether or not the delivery which follows
           * manages to apply it. Holding the ack back until the change is resolved would
           * not tell the truth any better - the session it came over is about to be torn
           * down, so nothing would reach the server which is waiting for it, and an
           * assured write would wait out its timeout rather than be told what happened.
           */
          try
          {
            processUpdateDone(msg, replayErrorMsg);
          }
          catch (OutOfMemoryError e)
          {
            /*
             * The one throw from here which is not caught, on the same terms as the arm
             * above: a JVM which has run out of memory is not something to carry on
             * replaying from, the error is left to end this replay thread, and the uncaught
             * exception handler of DirectoryThread raises the alert #923 is about. Swallowed
             * here instead, it would have this thread go on to the roads below and to the
             * next change of the loop on an exhausted heap, with nothing reported anywhere.
             *
             * What the give-back on the way out of replay() then finds depends on the road
             * the replay took to get here. A replay which failed, or which was unwinding on
             * an OutOfMemoryError of its own, still owns its change: it is given back
             * counted, and the thread ends on this error rather than on the one it stepped
             * over. A replay which committed owns nothing anymore - commit() cleared the
             * owner, and the index the give-back reads, in the same step - so the change it
             * was replaying is not given back, and rightly so: a change which is in the data
             * is not one to ask for again. What that road steps over is getNextUpdate()
             * below, which hands out the changes parked behind the committed change: the
             * ones this thread parked are given back on the way out of replay() and the
             * session is restarted for them (issue #954), the ones other threads parked wait
             * for the next replay of this domain to hand them out. That is the trade #923
             * asks for: a thread which met this error is not to carry on, not even for them.
             */
            throw e;
          }
          catch (Throwable ackFailure)
          {
            /*
             * Publishing the ack says nothing about whether the change was applied, so a
             * throw here must not be a road out of the replay. It would step over the
             * give-back of the change and, where the change was committed, over the
             * getNextUpdate() below - the one drain of the changes this thread parked as
             * waiting for it - leaving them waiting for a thread which is not replaying
             * anything anymore.
             *
             * A master which is waiting for the ack waits out its assured timeout either
             * way - and there is one only for an assured write in safe-read mode, which is
             * the one delivery a replica acknowledges. processUpdateDone() runs for every
             * delivery all the same: it accounts for the delivery in the receive window and
             * in the processed-updates counter, and a throw from there is a throw from this
             * bookkeeping, with no ack owed to anybody. Either way it is reported and the
             * replay carries on to the road the change itself decided: applied, failed and
             * asked for again, or given up on.
             *
             * Every step of processUpdateDone() catches what it can meet - the broker keeps
             * a failure to publish to itself and retries it - so what reaches here is what
             * no code of the replication protocol expected: an Error, and the tests drive
             * it as one.
             */
            try
            {
              logger.error(ERR_ACK_NOT_PUBLISHED, delivered, getBaseDN(),
                  stackTraceToSingleLineString(ackFailure));
            }
            catch (Throwable reportFailure)
            {
              /*
               * Guarded like the report of a give-back which failed: this one runs on the
               * same kind of road - the stack of the throwable is walked to build the line -
               * and a report which can not be built must not become the throw which unwinds
               * the replay past the give-back and past getNextUpdate().
               *
               * The line is tried once more with the name of the error alone, which walks no
               * stack. Nothing rethrows what was caught here, so an error recorded as
               * suppressed on it would be recorded nowhere, and this is the road on which an
               * operator has the least to go on. A second refusal leaves nothing to say it
               * with, and the replay carries on with what the change decided.
               */
              try
              {
                logger.error(ERR_ACK_NOT_PUBLISHED, delivered, getBaseDN(),
                    ackFailure.getClass().getName());
              }
              catch (Throwable secondReportFailure)
              {
                // Nothing is left to say it with.
              }
            }
          }
        }
      }

      if (replayAbandoned)
      {
        /*
         * The ack has been published, so the change can be handed back now and the session
         * restarted for it: this thread is on its way out either way.
         */
        abandonReplay(msg.getCSN());
        return;
      }

      /*
       * The CSN of the change is read off the message rather than off the operation: the
       * two are the same - the operation carries the CSN of the message it was built from
       * - but a failure which happened before the operation was built, or before its CSN
       * was read, has a change to ask for again all the same.
       */
      if (replayFailed && recoverFromReplayFailure(msg.getCSN(), replayThreadShutdown))
      {
        // The ack has been published and the change is given back: the replication server
        // delivers it again, now or - while a total update is being processed over the
        // session - once it is over, when the restart which was held runs or, on the import
        // direction, when the session is started from the reloaded state, or the one the
        // state checkpointer restarts once a total update which never began lets go of it.
        // There is nothing left to replay here.
        return;
      }

      // Now replay any pending update that had a dependency and whose
      // dependency has been replayed, do that until no more updates of that
      // type left...
      msg = remotePendingChanges.getNextUpdate();
    } while (msg != null);
  }

  /**
   * Reports a message this replica can not turn into an operation, and gives up on the
   * change it carries.
   * <p>
   * There is no operation to retry and no delivery which would decode any better, so the
   * change is skipped rather than left out of the ServerState: a change which stays
   * listed and uncommitted is the barrier which holds this domain's ServerState - and
   * every change which follows it, from every master - back for good, since nothing asks
   * for it again and the delivery which would is turned down while a replay thread still
   * owns it. Skipping it says out loud what a wedged domain would only have implied: this
   * replica has diverged and must be reinitialized.
   * <p>
   * Only a message which no operation could be built from comes here, and it is the
   * {@code op == null} of its single caller which says so rather than the type of the
   * exception: the replay throws past the point where the operation ran as well -
   * addConflict() does, once solveNamingConflict() has seen the result - so a catch which
   * read the type would give up on a change the backend may well have applied. A failure
   * of the replay of an operation which was built, whenever it happens, keeps its change
   * out of the ServerState and has it delivered again instead: that one is a failure of an
   * attempt, not of every delivery of the change.
   *
   * @param msg the message which could not be decoded
   * @param e the failure to decode it
   * @return the error to report in the ack of this delivery
   */
  private String giveUpOnUndecodableChange(LDAPUpdateMsg msg, Exception e)
  {
    LocalizableMessage message =
        ERR_EXCEPTION_DECODING_OPERATION.get(msg + " " + stackTraceToSingleLineString(e));
    logger.error(message);
    skipUnreplayableChange(msg.getCSN(), message);
    return message.toString();
  }

  /**
   * This method is called when an error happens while replaying
   * an operation.
   * It is necessary because the postOperation does not always get
   * called when error or Exceptions happen during the operation replay.
   *
   * @param csn the CSN of the operation with error.
   * @return {@code false} if the change was not listed in the pending changes anymore,
   *         so that it has not been recorded as replayed: the replication server sends
   *         it again.
   */
  private boolean updateError(CSN csn)
  {
    try
    {
      remotePendingChanges.commit(csn);
      return true;
    }
    catch (NoSuchElementException e)
    {
      // A failure occurred after the change had been removed from the pending
      // changes table.
      if (logger.isTraceEnabled())
      {
        logger.trace(
            "LDAPReplicationDomain.updateError: Unable to find remote "
                + "pending change for CSN %s", csn);
      }
      return false;
    }
  }

  /**
   * Stops an operation conflict resolution found nothing left to do for, and marks it so
   * that the replay reads that decision off the operation rather than off the result code
   * this answer carries.
   *
   * @param op the operation conflict resolution turned into a no-op
   * @return the answer which stops the operation
   */
  private static SynchronizationProviderResult conflictResolutionFoundNothingToDo(PluginOperation op)
  {
    op.setAttachment(CONFLICT_RESOLUTION_NO_OP, Boolean.TRUE);
    return new SynchronizationProviderResult.StopProcessing(ResultCode.NO_OPERATION, null);
  }

  /**
   * Returns whether conflict resolution turned the replayed operation into a no-op, which
   * says that the change it carries is in the data and can be recorded as replayed.
   * <p>
   * Only {@link #conflictResolutionFoundNothingToDo} answers {@code true} here. The
   * result code that answer carries says the same thing, but it is a code the
   * configuration can name as well - see {@link #CONFLICT_RESOLUTION_NO_OP} - and a
   * change which failed must never be read as one which was already applied.
   *
   * @param op the operation which was replayed
   * @return {@code true} if conflict resolution found nothing left to do for the change
   */
  private static boolean isConflictResolutionNoOp(Operation op)
  {
    return Boolean.TRUE.equals(op.getAttachment(CONFLICT_RESOLUTION_NO_OP));
  }

  /**
   * Returns whether the provided result code reports a failure of this server rather
   * than a change which can not be applied: the backend being offline or rebuilt
   * (OPENDJ-49), or the storage failing to serve the operation.
   * <p>
   * Package private for the tests, which pin what it answers for every registered result
   * code directly rather than through a running server.
   *
   * @param result the result code of a replayed operation
   * @param serverErrorResultCode the result code this server puts on an internal error
   * @return {@code true} if the operation failed on the server itself
   */
  @VisibleForTesting
  static boolean isServerFailure(ResultCode result, ResultCode serverErrorResultCode)
  {
    /*
     * The result code the server puts on an internal error is configurable and only has
     * to report a failure, so it may well be one conflict resolution knows how to solve:
     * such a setting must not take a change away from solveNamingConflict(), which is
     * the only thing which can solve them. A change it could not solve either is a
     * failure of the server all the same, which replay() acts on once conflict resolution
     * has reported it.
     */
    return ResultCode.UNAVAILABLE.equals(result)
        || (serverErrorResultCode.equals(result) && !CONFLICT_RESULT_CODES.contains(result));
  }

  /**
   * Returns a time which only ever moves forward, in milliseconds.
   * <p>
   * How long a change has been failing and how long ago the last alert was sent are
   * durations rather than dates: the wall clock stepping backwards must not have this
   * replica retry a change for good, and stepping forwards must not have it give up on a
   * change it had only just started to retry.
   *
   * @return the number of milliseconds since an arbitrary origin
   */
  private static long monotonicNowInMs()
  {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
  }

  /**
   * Records a change which conflict resolution found nothing left to do for: the change
   * is in the data, so it is recorded as replayed and the failures it went through - and
   * the session restarts they caused - are history.
   *
   * @param csn the CSN of the change
   */
  private void recordChangeResolved(CSN csn)
  {
    updateError(csn);
    resetReplayFailureTracking();
  }

  /**
   * Has the change which fails next start the backoff between the session restarts over,
   * and the warning about it count the deliveries it stands for from zero, if this
   * replica is not failing any change anymore.
   * <p>
   * A change made it and nothing is failing anymore, so the backend is serving again and
   * the session is not being restarted in a row. While something is still failing, a
   * change which was replayed says nothing of the kind - a change which can never be
   * applied here fails alone, among changes which replay perfectly well, and letting
   * those reset the wait would have this domain tear its session down every second for as
   * long as that one change takes to be given up on.
   * <p>
   * The deliveries which were folded into no warning go with the backoff rather than into
   * the next warning: a line logged when this domain fails again - a day later, over
   * another change - would have them read as deliveries of that failure. How long the
   * warning is not logged again is deliberately left alone, so that a backend which fails
   * and recovers in turn is not one warning per failure again.
   */
  private void resetReplayFailureTracking()
  {
    if (!remotePendingChanges.hasFailingChanges())
    {
      consecutiveSessionRestarts.set(0);
      foldedReplayRetryWarnings.set(0);
    }
  }

  /**
   * Records a change which could not be replayed as replayed anyway, so that this replica
   * keeps replaying the changes which follow it, and warns that the data now diverge.
   * <p>
   * The backoff between the session restarts is deliberately left alone: giving up on a
   * change is not a change being replayed, and whatever made this one unreplayable is
   * still failing the ones which are in flight with it. Restarting it from its shortest
   * wait would have a replica which gives up on a change now and then ask for every
   * change of an outage as fast as the replication server can send them, which is what
   * {@link #consecutiveSessionRestarts} is there to prevent.
   * <p>
   * The deliveries folded into no warning are not: a warning logged over the next failure
   * - a day later, on the default budget - would otherwise read as counting them. What is
   * forgotten is a count, of deliveries which each had their trace line: the line which
   * says the change is being skipped reports every delivery of this change when its
   * budget was spent, and nothing reports the folded deliveries of the changes which were
   * replayed meanwhile. They are forgotten when this was the last change failing, as they
   * are when a change is replayed: while another change is still failing, they are
   * deliveries of the outage the next warning is about.
   *
   * @param csn the CSN of the change which could not be replayed
   * @param cause the message describing why it could not be replayed
   */
  private void skipUnreplayableChange(CSN csn, LocalizableMessage cause)
  {
    if (updateError(csn))
    {
      numFailedReplayedUpdates.incrementAndGet();
      sendUnreplayedChangeAlert(cause);
      if (!remotePendingChanges.hasFailingChanges())
      {
        foldedReplayRetryWarnings.set(0);
      }
    }
    // Otherwise the change is not listed as pending anymore - the domain was disabled
    // while it was being replayed - so it has not been skipped: the replication server
    // sends it again and this replica gives up on it then.
  }

  /**
   * Tells the administrator that this replica gave up on a change and now diverges from
   * the rest of the topology.
   * <p>
   * Whatever makes a change unreplayable - a schema which does not match, a backend
   * which is gone - makes every change in flight unreplayable too, so the alert is not
   * sent again for {@link #UNREPLAYED_CHANGE_ALERT_INTERVAL_IN_MS}: each skipped change
   * is logged, the alert is there to have the administrator look at the log.
   *
   * @param cause the message describing why the change could not be replayed
   */
  private void sendUnreplayedChangeAlert(LocalizableMessage cause)
  {
    final long now = monotonicNowInMs();
    final long lastSent = lastUnreplayedChangeAlertTime.get();
    if (now - lastSent >= UNREPLAYED_CHANGE_ALERT_INTERVAL_IN_MS
        && lastUnreplayedChangeAlertTime.compareAndSet(lastSent, now))
    {
      DirectoryServer.sendAlertNotification(
          this, ALERT_TYPE_REPLICATION_UNREPLAYED_CHANGE, cause);
    }
  }

  /**
   * Lets the next change this replica gives up on raise its alert straight away.
   * <p>
   * Only there for the tests which check the alert: they must not be at the mercy of the
   * alert another test raised less than
   * {@link #UNREPLAYED_CHANGE_ALERT_INTERVAL_IN_MS} ago.
   */
  @VisibleForTesting
  public void resetUnreplayedChangeAlertThrottle()
  {
    lastUnreplayedChangeAlertTime.set(REPLAY_FAILURE_NEVER_REPORTED);
  }

  /**
   * Warns that this replica could not replay a change and is asking for it again.
   * <p>
   * The warning is not logged again for {@link #REPLAY_RETRY_WARNING_INTERVAL_IN_MS},
   * for the reason the alert above is not sent again and for one more: a change which
   * keeps failing is delivered again every {@link #MAX_REPLAY_RETRY_DELAY_IN_MS} at the
   * slowest, so one line per delivery is the same warning every ten seconds, for as long
   * as the give-up budget of the change lasts - a budget the administrator sets, and
   * which can be unlimited (issue #942).
   * <p>
   * The deliveries which are not warned about are counted, so that the line which is
   * logged next says how many of them it stands for, and they are traced for whoever
   * turns the replication debug logging on.
   *
   * @param csn the CSN of the change which could not be replayed
   * @param failure how long, and over how many deliveries, its replay has been failing
   * @return whether the warning was written, so that a line which qualifies it - the one
   *         which says the restart it announced is held - is written with it and folded
   *         with it
   */
  private boolean logReplayRetryWarning(CSN csn, RemotePendingChanges.ReplayFailure failure)
  {
    final long now = monotonicNowInMs();
    final long lastLogged = lastReplayRetryWarningTime.get();
    if (now - lastLogged >= replayRetryWarningIntervalInMs
        && lastReplayRetryWarningTime.compareAndSet(lastLogged, now))
    {
      logger.warn(WARN_REPLAY_RETRYING_CHANGE, csn, getBaseDN(), failure.getAttempts(),
          failure.getFailingForMs(), foldedReplayRetryWarnings.getAndSet(0));
      return true;
    }
    else
    {
      /*
       * A failure which loses the race against the thread which is logging right now is
       * counted for the line being written when its increment lands before that thread
       * takes the count, and for the next line otherwise. It is counted once either way:
       * what the count says is how many deliveries went without a warning of their own,
       * and which of two lines a minute apart says it says nothing else.
       */
      foldedReplayRetryWarnings.incrementAndGet();
      logger.trace("Could not replay change %s in domain %s: delivery %d, failing for %d ms",
          csn, getBaseDN(), failure.getAttempts(), failure.getFailingForMs());
      return false;
    }
  }

  /**
   * Lets the next change whose replay fails be warned about straight away.
   * <p>
   * Only there for the tests which check the warning: they must not be at the mercy of
   * the warning another test logged less than
   * {@link #REPLAY_RETRY_WARNING_INTERVAL_IN_MS} ago. The deliveries folded into no
   * warning are left alone: when they are forgotten is this domain's to decide, and the
   * tests check that it does.
   */
  @VisibleForTesting
  public void resetReplayRetryWarningThrottle()
  {
    lastReplayRetryWarningTime.set(REPLAY_FAILURE_NEVER_REPORTED);
  }

  /**
   * Returns how long this domain does not warn again about a change it asks for again.
   *
   * @return the interval in milliseconds
   */
  @VisibleForTesting
  public long getReplayRetryWarningInterval()
  {
    return replayRetryWarningIntervalInMs;
  }

  /**
   * Sets how long this domain does not warn again about a change it asks for again.
   * <p>
   * Only there for the tests which check the warning: they can not wait out
   * {@link #REPLAY_RETRY_WARNING_INTERVAL_IN_MS} between two of them.
   *
   * @param intervalInMs the interval in milliseconds
   */
  @VisibleForTesting
  public void setReplayRetryWarningInterval(long intervalInMs)
  {
    replayRetryWarningIntervalInMs = intervalInMs;
  }

  /**
   * Recovers from a change which could not be replayed.
   * <p>
   * The change has deliberately been left out of the ServerState, so the replication
   * server still owns it: restart the session so that it is sent again and replayed on
   * a backend which has hopefully recovered in the meantime. Give up once its replay has
   * been failing for the {@code replay-give-up-delay} of this domain and record it as
   * replayed, so that a change which can never be applied here does not stop this replica
   * for good: the administrator is told that this replica has diverged and must be
   * reinitialized.
   *
   * @param csn
   *          the CSN of the change which could not be replayed
   * @param replayThreadShutdown
   *          whether the replay thread was asked to stop
   * @return {@code true} when the caller must stop replaying because the session is
   *         being restarted or is going away, {@code false} when it may carry on with
   *         the changes which follow
   */
  private boolean recoverFromReplayFailure(CSN csn, AtomicBoolean replayThreadShutdown)
  {
    return recoverFromReplayFailure(csn, replayThreadShutdown, false);
  }

  /**
   * Recovers from a change which could not be replayed, telling apart the replay which was
   * unwound by a JVM out of memory.
   *
   * @param csn
   *          the CSN of the change which could not be replayed
   * @param replayThreadShutdown
   *          whether the replay thread was asked to stop
   * @param outOfMemory
   *          whether what unwound the replay was the JVM running out of memory, in which
   *          case the line which says the change is being asked for again is not built -
   *          the report of a change which is given up on is, since it is what says this
   *          replica has diverged - and the session is restarted without the backoff
   * @return {@code true} when the caller must stop replaying because the session is
   *         being restarted or is going away, {@code false} when it may carry on with
   *         the changes which follow
   */
  private boolean recoverFromReplayFailure(
      CSN csn, AtomicBoolean replayThreadShutdown, boolean outOfMemory)
  {
    /*
     * The failure is recorded, and the change given up on, while this thread still owns
     * it: a change which is listed, uncommitted and unowned is what putRemoteUpdate()
     * takes over, so releasing it before the decision is made would let another delivery
     * be replayed by another thread while this one goes on to record the change as
     * skipped.
     */
    final long now = monotonicNowInMs();
    final RemotePendingChanges.ReplayFailure failure =
        remotePendingChanges.recordReplayFailure(csn, now);
    if (failure == null)
    {
      /*
       * There is no uncommitted change left to give up on or to ask for again: the domain
       * was disabled while this one was being replayed - its ServerState was saved and is
       * read again from the backend when the domain is enabled back - or the change had
       * already been recorded when this failure was reported. Carry on with the changes
       * which were waiting for it; a domain on its way down lists none.
       */
      return false;
    }
    /*
     * The budget is read from the configuration at every decision rather than kept in a
     * field of its own: an administrator who raises it because a maintenance window is
     * going to outlast it is not made to restart this server for that, and
     * applyConfigurationChange() replaces the configuration object as a whole. A negative
     * value is the "unlimited" of the duration syntax - this replica then keeps asking for
     * the change rather than ever recording one it did not apply, which is the choice of
     * an operator who would rather have the replication of this domain stop than have it
     * diverge. The generated getter yields the value in the base unit the property is
     * declared with, which is milliseconds here, so it is comparable to what the failure
     * reports as it is.
     */
    final long giveUpDelayInMs = config.getReplayGiveUpDelay();
    if (giveUpDelayInMs >= 0 && failure.getFailingForMs() >= giveUpDelayInMs)
    {
      final LocalizableMessage message = ERR_REPLAY_SKIPPING_CHANGE.get(
          csn, getBaseDN(), failure.getFailingForMs(), failure.getAttempts());
      logger.error(message);
      skipUnreplayableChange(csn, message);
      return false;
    }

    /*
     * The change stays listed as pending and uncommitted - it holds the ServerState back
     * so that the replication server sends it again - but this thread does not own it
     * anymore: the next delivery is the one which is replayed, and the copy which may
     * still wait in the shared replay queue is dropped when a replay thread takes it out,
     * because markInProgress() only accepts the delivery which is listed as pending.
     */
    remotePendingChanges.replayFailed(csn);

    /*
     * This change is not owned by anyone anymore, so the session has to be restarted for
     * the replication server to deliver it again. Ask for the restart before trying to
     * run it: a restart which is already under way may have started before this change
     * was released, and the delivery it asked for would then have been turned down as a
     * duplicate of a change a replay thread still owned.
     *
     * A replay thread which is stopping - the number of them is being changed - asks for
     * the restart all the same: nothing else would ask for the change it just released,
     * and the ServerState would stay behind it for good. What it asks for is not owed the
     * backoff, though: the backend is not what is going away. Neither is what the thread
     * an OutOfMemoryError is ending asks for, for the same reason. The wait belongs to the
     * request rather than to the thread which runs it, or a hand-back which is owed none
     * would spend the wait another request is owed - and the other way around.
     */
    sessionRestarts.request(replayThreadShutdown.get() || outOfMemory
        ? SessionRestart.NOW : SessionRestart.AFTER_BACKOFF);

    if (sessionHasAnOwner())
    {
      /*
       * This whole domain is going away or is being imported into: there is no session of
       * this thread's to restart. Restarting the one which is being stopped would leave a
       * broker and a listener thread behind on a domain whose alert generator, flush
       * thread and RSUpdater are already gone; restarting the one an import streams over
       * would end the import on the entries which had arrived. The request made above is
       * left standing, the way it is on every road which releases a change under an owner
       * (see sessionHasAnOwner()): the owners which forget the pending changes forget the
       * request with them, and the one which does not - a total update which never begins
       * - leaves it to the state checkpointer, which runs it once the owner is gone and
       * has the replication server send the change again. The line which says the change
       * is being asked for again is not logged here: a server which is shutting down
       * abandons every change in flight, and none of them is asked for again before it is
       * started back.
       */
      return true;
    }

    boolean warned = false;
    if (!outOfMemory)
    {
      /*
       * Not on the road out of a JVM which has run out of memory: building this line asks
       * it for the memory it has just refused, and the ack of the delivery already says
       * that the change was not applied. The constant that ack carries exists for the same
       * reason. The throttle is left alone as well - the trace line a folded delivery is
       * written to asks for that memory too, and this delivery is not one which goes
       * unlogged: the error ends the replay thread, and the uncaught exception handler of
       * DirectoryThread writes the line and raises the alert for it.
       */
      warned = logReplayRetryWarning(csn, failure);
    }
    if (!runRequestedSessionRestarts() && warned)
    {
      /*
       * The warning above said the session is being restarted for the change, and it is not
       * yet: a total update is being processed over that session - almost always an export
       * from this replica, since a total update into it owns the session and is refused
       * above, except by an import which claims its context between that read and this one
       * (issue #1041) - and the restart waits for it, for as long as the total update takes.
       * Said on its own, so that a change which is not delivered again for minutes is not a
       * change nobody asked for.
       *
       * Written where that warning was written and nowhere else: it qualifies that line, so
       * a backend which fails every delivery of a long export would otherwise be one of
       * these per delivery while the warnings they qualify are folded into a count - the
       * very repetition the throttle is there to fold. It is not built at all on the road
       * out of a JVM which has run out of memory, for the reason the warning is not built
       * there: warned is false on it.
       *
       * On the import road of the window above the request is cleared by importBackend()
       * rather than run, so the restart this line announces never runs there. The change is
       * delivered again all the same, which is what an operator reads this for: the import
       * loads the ServerState of the exporter, and the session started at its end asks for
       * everything that state does not cover.
       */
      logger.info(NOTE_REPLAY_SESSION_RESTART_HELD_BY_TOTAL_UPDATE, csn, getBaseDN());
    }
    return true;
  }

  /**
   * Gives back the changes a replay thread which is stopping parked in this domain.
   * <p>
   * Called by that thread on its way out (issue #986). The restart which brings them back
   * is asked for and left standing, the way the thread leaves the request it makes for the
   * change it abandons: the threads of the pool are stopped one after the other and joined,
   * and each running a restart on its way out would have the configuration change which is
   * stopping them wait for one restart per thread. The state checkpointer of this domain
   * runs one restart for the lot within its tick, and holds it while a total update runs
   * over the session, in either direction - a change delivered again before the pool which
   * replaces this thread is up waits in the replay queue for it. Asked for without the
   * backoff: what went away is a replay thread, not the backend, and these changes were
   * never applied here.
   */
  void giveBackChangesParkedByStoppingThread()
  {
    // What it handed back is not read here: this road runs no restart for them, so it has
    // nothing to say about one which waits.
    giveBackParkedChanges(SessionRestart.NOW);
  }

  /**
   * Restarts the session as long as changes which could not be replayed are waiting to be
   * delivered again - unless a total update is being processed, in which case the requests
   * are left standing for the state checkpointer to run once it is over.
   * <p>
   * A restart stops the session the total update runs over, in either direction. An import
   * into this replica reads its entries from that session and would end on the ones which
   * had arrived - and {@code disabled} does not say an import is running, since
   * {@code preBackendImport()} keeps the backend events this domain is the cause of from
   * disabling it. An export from this replica publishes its entries over it, and
   * {@code exportLDIFEntry()} gives the export up as
   * {@code ERR_INIT_RS_DISCONNECTION_DURING_EXPORT} once the broker has been stopped under
   * it, which leaves the replica it was initializing to be initialized again: minutes on a
   * large backend, spent for a change which would have waited. So the change waits: the
   * request stays standing, the state checkpointer comes for it once a second and runs it
   * as soon as the total update is over ({@link #runPendingSessionRestart()}), and the
   * replication server delivers the change again then. The ServerState waits with it, and
   * the replay of this domain keeps running in the meantime.
   * <p>
   * A total update which begins between this read and any of the stops this call makes is
   * not seen here, and is cut by it: the read and the claim of the import/export context
   * share no lock, which is issue #1041 on the import side. The window is the call rather
   * than a few statements of it: {@code restartSession()} stops the session before it waits
   * its backoff out, so a request taken later in the loop stops the session a backoff wait
   * after the read - up to {@link #MAX_REPLAY_RETRY_DELAY_IN_MS}, and the restart of a
   * request another thread has just been told is held is one of those. Before this the whole
   * of the total update was that window.
   *
   * @return {@code false} when a total update is being processed and the requests were left
   *         standing for the state checkpointer, {@code true} otherwise
   */
  private boolean runRequestedSessionRestarts()
  {
    if (ieRunning())
    {
      return false;
    }
    /*
     * The outer loop is what makes a request which was made while this thread was giving
     * up the recovery its own: the thread which made it found the recovery taken and left
     * it to this one.
     */
    while (sessionRestarts.isPending() && replayFailureRecovery.compareAndSet(false, true))
    {
      try
      {
        for (SessionRestart restart = sessionRestarts.take();
             restart != SessionRestart.NONE;
             restart = sessionRestarts.take())
        {
          try
          {
            restartSession(restart == SessionRestart.AFTER_BACKOFF);
          }
          catch (Throwable t)
          {
            /*
             * The request is taken before the restart runs, so a restart which could not
             * run - the session is stopped first, and starting it again creates a listener
             * thread, which the operating system can refuse - has to ask for one again:
             * the session has been stopped and was not started back, and nothing else
             * would ask - no change is delivered over a session which is down, so no
             * replay fails and no thread comes back here. The request is asked for with
             * the backoff whatever it was made with, since a session which can not be
             * started is the very thing that wait is for.
             */
            sessionRestarts.giveBack(SessionRestart.AFTER_BACKOFF);
            throw t;
          }
        }
      }
      finally
      {
        replayFailureRecovery.set(false);
      }
    }
    return true;
  }

  /**
   * Runs the session restart this domain was asked for and which no thread of its own
   * ran.
   * <p>
   * A restart is asked for by the thread which released the change it could not replay,
   * and that thread usually runs it. It does not always: a replay thread on its way out
   * hands its change back and leaves, and a restart which threw where it starts the
   * session again asks for one anew rather than take the request away with it. Nothing
   * would run what is left standing - a session which is down delivers no change, so no
   * replay fails and no thread comes back for it - and this domain would sit out of the
   * topology, with the changes it did not replay owned by the replication server and its
   * ServerState stopped behind them.
   * <p>
   * While a total update is being processed, in either direction, the restart is not run -
   * no restart asked for by a released change is, see {@link #runRequestedSessionRestarts()}
   * - and this thread is the one which can afford to wait for it: the request stays
   * standing, and it comes back here once a second, so the restart is run as soon as the
   * total update is over.
   */
  private void runPendingSessionRestart()
  {
    if (ownsItsSession())
    {
      return;
    }
    try
    {
      restartServiceIfPending();
      if (sessionRestarts.isPending())
      {
        runRequestedSessionRestarts();
      }
    }
    catch (Throwable t)
    {
      /*
       * The restart which threw has asked for one again, so this thread runs it again
       * once the backoff has been waited out. It must not end on it: nothing would save
       * the ServerState of this domain anymore, and shutdown() waits for this thread.
       *
       * The report is guarded on its own, the way the report of a give-back which failed
       * is: building the line walks the stack of the throwable, and on the road out of a
       * JVM which has just refused an allocation that is a throw of its own, which would
       * end this thread all the same. The restart is asked for again already, and the next
       * run of it reports again if it fails again.
       */
      try
      {
        logger.error(ERR_REPLAY_SESSION_RESTART_FAILED,
            getBaseDN(), stackTraceToSingleLineString(t));
      }
      catch (Throwable reportFailure)
      {
        // Nothing is left to say it with, and the report must not end this thread.
      }
    }
  }

  /**
   * Gives back the changes this replay thread parked as waiting for another change, on the
   * way out of a replay which was unwound.
   * <p>
   * A parked change is handed out again by {@code getNextUpdate()} alone, which every
   * replay loop of this domain runs once it is done with a change: a parked change is
   * replayed by whichever thread calls it first once the change it was waiting for is
   * gone - the thread which cleared it, as a rule. A thread whose
   * replay was unwound is not on that road anymore - it takes the next delivery off the
   * replay queue - so a change it parked would be left owned by a thread which is not
   * coming back to it, while every redelivery of it is refused as a duplicate. On a domain
   * which then goes quiet that change is where this replica's ServerState, and every change
   * behind it from every master, stops (issue #954).
   * <p>
   * They are handed back without a failure being counted against them: they were never
   * applied here, so the give-up budget which decides when this replica skips a change it
   * can not apply is not this delivery's to spend, the way it is not for a change abandoned
   * by a replay thread which is stopping.
   * <p>
   * The delivery which carried one published no ack - the ack of a parked change is
   * published by the delivery which replays it - so it is counted as processed here, the
   * way a delivery which is dropped rather than replayed is: that count is of the
   * deliveries this replica took off the session, and these are over. The window they hold
   * is not given back either, and does not need to be: the session they came over is about
   * to be restarted, and a session which starts is given its receive window anew.
   * <p>
   * On a domain whose session has an owner - the domain itself, going away, or a total
   * update into it, from the moment it is asked for - they are released and asked for, and
   * nothing more, the way {@code abandonReplay()} hands a change back on that road (see
   * {@link #sessionHasAnOwner()}): there is no session of this thread's to restart, so the
   * request is left standing for the state checkpointer, which runs it once the owner is
   * gone - or finds it forgotten, with the pending changes it was made for, by the domain
   * on its way down or by the import at its end. A line which says the replication server
   * sends the change again would not hold on every one of these - a server which is
   * shutting down abandons every change in flight, and none of them is delivered again
   * before it is started back - so none is logged, and the deliveries are not counted.
   * <p>
   * A replay thread which is stopping calls this through
   * {@link #giveBackChangesParkedByStoppingThread()}, for every domain of this server: what
   * it parked would be left owned by a thread which does not exist anymore, and every
   * redelivery of a change a replay thread owns is refused as a duplicate (issue #986). The
   * request it makes here is left standing for the state checkpointer, the way that thread
   * leaves the request it makes for the change it abandons.
   *
   * @param restart what the session restart is asked for as: with the backoff a failing
   *          backend is owed, or without it on a thread which is stopping or which an
   *          OutOfMemoryError is ending
   * @return the changes it handed back and asked the restart for, oldest first: a change
   *         which nobody owns is one only a new delivery brings back, so the caller runs the
   *         restart asked for them - on a thread which is not stopping, and on a domain whose
   *         session has no owner - and reports what that restart did for them. Empty when
   *         this thread had parked none, and empty on a domain whose session has an owner,
   *         where the request is left standing for the state checkpointer. The list is the one the release allocated: nothing is
   *         allocated for the answer on the road out of a JVM which has run out of memory
   */
  private List<CSN> giveBackParkedChanges(SessionRestart restart)
  {
    final List<CSN> parked = remotePendingChanges.releaseParkedChangesOwnedByCurrentThread();
    if (parked.isEmpty())
    {
      return parked;
    }
    /*
     * Asked for before the changes are reported: a throw out of the report - the JVM which
     * unwound this replay is out of memory - must not lose the restart which is what brings
     * them back.
     */
    sessionRestarts.request(restart);
    if (sessionHasAnOwner())
    {
      // The domain owns its session, or a total update does: neither leaves a session for
      // this thread to restart, and the request stands for the state checkpointer. The
      // caller has nothing of this road's to run or to report.
      return Collections.emptyList();
    }
    for (CSN csn : parked)
    {
      incProcessedUpdates();
      logger.info(NOTE_REPLAY_PARKED_CHANGE_GIVEN_BACK, csn, getBaseDN());
    }
    return parked;
  }

  /**
   * Gives a change back to the replication server when this replay thread stops before it
   * could apply it.
   * <p>
   * The change is not owned by anyone anymore and it was never applied, so a session
   * restart is asked for to have it delivered again: it is left out of the ServerState,
   * and the changes which follow it are held back until it is replayed. A change which
   * this thread did not give back - it is not listed anymore, or another thread owns it -
   * is asked for by nobody here.
   *
   * @param csn the CSN of the change this thread was replaying
   */
  private void abandonReplay(CSN csn)
  {
    if (!remotePendingChanges.replayFailed(csn))
    {
      /*
       * Not listed anymore: the owner which forgot the pending changes - disable() with
       * enable(), or the import at its end - did it while this thread was on its way here,
       * and it starts the session again from the ServerState it loaded, which asks for
       * everything that state does not cover. A request made now would outlive the clear
       * of that owner and have the state checkpointer stop and start the session it has
       * just started, for a change which is gone. The other road to false - the change is
       * owned by another thread, which took it over since - needs no restart either: that
       * thread is the one which replays it or gives it back.
       */
      return;
    }
    /*
     * Asked for rather than run here. The threads of the pool are stopped one after the
     * other and joined, so every one of them which was replaying a change would stop and
     * start the session on its way out, one restart per change abandoned and none of them
     * waiting - while the configuration change which is stopping them waits for all of
     * them. The state checkpointer runs one restart for the lot a moment later, which is
     * all the replication server needs to send every change which was handed back.
     *
     * Asked for whether or not the session has an owner, the way every road which releases
     * a change asks (see sessionHasAnOwner()): the domain on its way down and the import at
     * its end forget the request with the pending changes, and a total update which never
     * begins leaves it to the state checkpointer. Asked for once the change is released and
     * not before: asked for first, it could be taken and run by another thread while this
     * one still owned the change, and the delivery the new session brought would be turned
     * down as the duplicate of a change a replay thread owns.
     */
    sessionRestarts.request(SessionRestart.NOW);
    if (sessionHasAnOwner())
    {
      // The domain, or the import into it, owns its session: a server which is shutting
      // down abandons every change in flight, and none of them is delivered again before
      // it is started back, so the line below would not hold.
      return;
    }
    /*
     * Logged here rather than where the change is abandoned: a server which is shutting
     * down abandons every change in flight, and none of them is asked for again before it
     * is started back - one line per change would say otherwise.
     */
    logger.info(NOTE_REPLAY_ABANDONED_CHANGE, csn, getBaseDN());
  }

  /**
   * Stops the session to the replication server and starts it again, so that the changes
   * this replica could not replay are delivered again.
   */
  private void restartSession(boolean wait)
  {
    final long stoppedSession;
    final long wakes;
    synchronized (serviceStateLock)
    {
      /*
       * The domain is going away or is being imported into: the session is not this
       * thread's to stop. The total update is claimed against rather than read (issue
       * #1041): the listener thread claims one this replica did not ask for under no lock,
       * and a read here a few statements before that claim would stop the session the
       * import is about to read.
       */
      if (ownsItsSession() || !disableServiceUnlessImportInProgress())
      {
        return;
      }
      stoppedSession = getSessionGeneration();
      wakes = sessionRestartBackoffWakes();
    }
    if (wait)
    {
      /*
       * Leave the backend some time to recover rather than ask for the change straight
       * away: a session restart is not free for the replication server either. The wait
       * is not held under the lock, or a domain being disabled for an import would wait
       * it out.
       */
      waitBeforeSessionRestart(consecutiveSessionRestarts.incrementAndGet(), wakes);
    }
    synchronized (serviceStateLock)
    {
      if (ownsItsSession() || getSessionGeneration() != stoppedSession)
      {
        /*
         * The domain went away while this thread was waiting, or the session was stopped
         * and started again by something else - a configuration change, the end of an
         * import - in the meantime: the session this thread stopped is gone, so it has
         * nothing left to start. Every stop and every start of a session is counted, so
         * the generation alone tells one session from another.
         *
         * An import is not asked about here: the session it would stream over is the one
         * this thread stopped, so none is streaming, and a total update which was asked
         * for meanwhile needs the session started back to be answered at all - its
         * request is what fails, and loudly, when no answer comes.
         */
        return;
      }
      failSessionRestartIfATestAskedFor();
      enableService();
    }
  }

  /**
   * Waits for a while before the session to the replication server is started again, so
   * that a backend which keeps failing is not asked for every change it can not apply as
   * fast as the replication server can send them.
   *
   * @param restarts how many times in a row the session was restarted already
   * @param wakes how many times the backoff had been woken when the session was stopped,
   *          so that a wake given since ends the wait whether it found the wait under way
   *          or not
   */
  private void waitBeforeSessionRestart(int restarts, long wakes)
  {
    final long until = monotonicNowInMs() + sessionRestartBackoffInMs(restarts);
    try
    {
      /*
       * Waited on a monitor rather than slept through, so that a domain which is going
       * away or is being disabled is not waited out: the thread which holds this wait is
       * a replay thread the shutdown of the pool joins, or the state checkpointer the
       * shutdown of the domain waits for - or a missing change publisher whose recovery
       * failed. The session it would start back is one the domain is stopping anyway.
       *
       * The wake is counted rather than only checked for by its flag: a domain which was
       * disabled and enabled back has its flag cleared again, and a wait which read the
       * flag only would go on for a session the restart has nothing left to start.
       */
      synchronized (sessionRestartBackoff)
      {
        for (long left = until - monotonicNowInMs();
             left > 0 && !shutdown.get() && !disabled && wakes == sessionRestartBackoffWakes;
             left = until - monotonicNowInMs())
        {
          sessionRestartBackoff.wait(left);
        }
      }
    }
    catch (InterruptedException e)
    {
      /*
       * Do not wait, but do start the session again all the same: the session is down
       * because this thread stopped it, and leaving it down would take this domain out of
       * the topology until the server is restarted. The interrupt is left set for whoever
       * asked this thread to stop.
       */
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Returns how long the session is left before it is started again, after the provided number
   * of restarts in a row.
   *
   * @param restarts how many times in a row the session was restarted already
   * @return the wait, in milliseconds
   */
  private static long sessionRestartBackoffInMs(int restarts)
  {
    return Math.min(REPLAY_RETRY_DELAY_IN_MS * restarts, MAX_REPLAY_RETRY_DELAY_IN_MS);
  }

  /**
   * Has the next session restarts of this domain fail where they would start the session
   * again.
   * <p>
   * Only there for the tests: nothing asks a restart to fail in production, and what this
   * stands in for - anything thrown out of {@link #enableService()}, which stops at no
   * failure the callers of {@link ReplicationBroker#start()} report - can not be provoked
   * from the outside.
   *
   * @param failures how many session restarts must fail before one is allowed to run
   */
  @VisibleForTesting
  public void failNextSessionRestarts(int failures)
  {
    sessionRestartFailuresToInject.set(failures);
  }

  /**
   * Returns how many of the session restart failures {@link #failNextSessionRestarts(int)}
   * asked for have not been spent yet.
   * <p>
   * Only there for the tests, which read it to tell a restart which failed from one which
   * was never run.
   *
   * @return how many session restarts are still to fail
   */
  @VisibleForTesting
  public int getSessionRestartFailuresLeft()
  {
    return sessionRestartFailuresToInject.get();
  }

  /**
   * Asks for a session restart the way a replay thread on its way out does, without
   * running it.
   * <p>
   * Also used when a queue hand-off fails: the listener or replay thread must not
   * synchronously restart the session from its failure cleanup.
   */
  public void requestSessionRestart()
  {
    sessionRestarts.request(SessionRestart.NOW);
  }

  /**
   * Returns how many times in a row the session was restarted while this replica kept
   * failing - see {@link #consecutiveSessionRestarts} for what does and does not reset it:
   * the count the backoff of the next restart is computed from.
   * <p>
   * Only there for the tests, which read it to see a restart reach its backoff rather than
   * wait a delay out and hope it began: the count is bumped on the way into the wait, so
   * the restart of {@code n} restarts in a row is at its backoff, or a few instructions
   * short of it, once this returns {@code n} - and a wake given in those instructions is
   * counted, so the wait sees it all the same.
   *
   * @return how many session restarts in a row the domain has run
   */
  @VisibleForTesting
  public int getConsecutiveSessionRestarts()
  {
    return consecutiveSessionRestarts.get();
  }

  /**
   * Fails this session restart when a test asked for it, and does nothing at all
   * otherwise.
   */
  private void failSessionRestartIfATestAskedFor()
  {
    if (sessionRestartFailuresToInject.getAndUpdate(left -> Math.max(left - 1, 0)) > 0)
    {
      throw new IllegalStateException("the session of domain " + getBaseDN()
          + " could not be started again, as a test asked");
    }
  }

  /**
   * Generate a new CSN and insert it in the pending list.
   *
   * @param operation
   *          The operation for which the CSN must be generated.
   * @return The new CSN.
   */
  private CSN generateCSN(PluginOperation operation)
  {
    return pendingChanges.putLocalOperation(operation);
  }

  /**
   * Find the Unique Id of the entry with the provided DN by doing a
   * search of the entry and extracting its entryUUID from its attributes.
   *
   * @param dn The dn of the entry for which the unique Id is searched.
   *
   * @return The unique Id of the entry with the provided DN.
   */
  static String findEntryUUID(DN dn)
  {
    if (dn == null)
    {
      return null;
    }
    final SearchRequest request = newSearchRequest(dn, SearchScope.BASE_OBJECT)
        .addAttribute(ENTRYUUID_ATTRIBUTE_NAME);
    final InternalSearchOperation search = getRootConnection().processSearch(request);
    final SearchResultEntry resultEntry = getFirstResult(search);
    if (resultEntry != null)
    {
      return getEntryUUID(resultEntry);
    }
    return null;
  }

  private static SearchResultEntry getFirstResult(InternalSearchOperation search)
  {
    if (search.getResultCode() == ResultCode.SUCCESS)
    {
      final LinkedList<SearchResultEntry> results = search.getSearchEntries();
      if (!results.isEmpty())
      {
        return results.getFirst();
      }
    }
    return null;
  }

  /**
   * Find the current DN of an entry from its entry UUID.
   *
   * @param uuid the Entry Unique ID.
   * @return The current DN of the entry or null if there is no entry with
   *         the specified UUID.
   * @throws SearchFailedException if the search did not run, so that whether there is
   *         such an entry is not known
   */
  private DN findEntryDN(String uuid) throws SearchFailedException
  {
    if (uuid == null)
    {
      // A change which carries no entryUUID names no entry.
      return null;
    }
    /*
     * The entryUUID comes off the wire and nothing validates it as one, so it is looked up
     * as the value it is rather than read as part of a filter string: a value which
     * carried a wildcard would be read as a substring filter, and one which did not parse
     * - a dangling escape - would be a search which never runs, for as long as the change
     * is asked for.
     */
    final SearchFilter filter = SearchFilter.createEqualityFilter(
        getServerContext().getSchema().getAttributeType(ENTRYUUID_ATTRIBUTE_NAME),
        ByteString.valueOfUtf8(uuid));
    final InternalSearchOperation search =
        conn.processSearch(newSearchRequest(getBaseDN(), SearchScope.WHOLE_SUBTREE, filter));
    if (search.getResultCode() != ResultCode.SUCCESS)
    {
      if (search.getResultCode() == ResultCode.NO_SUCH_OBJECT && baseEntryIsAbsentFromALiveBackend())
      {
        /*
         * The backend serves the base DN and has no base entry yet: the search ran, and
         * nothing is below a base entry which is not there. This is the empty replica
         * about to receive it.
         */
        return null;
      }
      /*
       * The search did not run - the backend is offline or being rebuilt, or the storage
       * failed to serve it - so it read nothing of the data: an entry it did not report
       * is not an entry which is not there.
       */
      throw new SearchFailedException(uuid, search.getResultCode().getName() + " " + search.getErrorMessage());
    }
    final SearchResultEntry resultEntry = getFirstResult(search);
    return resultEntry != null ? resultEntry.getName() : null;
  }

  /**
   * Returns whether the backend which serves the base DN of this domain is there and
   * holds no base entry, which is the state of an empty replica.
   * <p>
   * A search under the base DN of such a backend answers NO_SUCH_OBJECT, which is the
   * answer of a backend which is offline or being rebuilt as well - and no backend
   * answers SUCCESS with no entry for a base which is not there. The backend itself
   * tells the two apart: the search ran over a backend which is there and empty, and it
   * did not run over one which is gone or fails to answer.
   *
   * @return {@code true} if the backend is there and holds no base entry
   */
  private boolean baseEntryIsAbsentFromALiveBackend()
  {
    final LocalBackend<?> backend = getBackend();
    if (backend == null)
    {
      // Nothing serves the base DN: the backend is offline or being rebuilt.
      return false;
    }
    try
    {
      return !backend.entryExists(getBaseDN());
    }
    catch (DirectoryException e)
    {
      // The storage did not answer this any more than it answered the search.
      return false;
    }
  }

  /** Outcome of the conflict resolution attempted after a replayed operation failed. */
  private enum ConflictResolution
  {
    /** The update message was adjusted: the operation must be replayed again. */
    REPLAY_AGAIN,
    /** The change is already reflected in the data: there is nothing left to replay. */
    NOTHING_TO_DO,
    /**
     * The search conflict resolution reads the data with did not run: nothing was
     * decided, and the operation has to be attempted again.
     */
    SEARCH_FAILED,
    /** The operation failed for a reason which is not a naming conflict. */
    FAILED
  }

  /**
   * Reports a search conflict resolution reads the data with and which did not run: it
   * read nothing, so its result is no evidence about the data.
   * <p>
   * A search which failed and a search which found nothing look the same to a caller
   * which only reads the entries it returned, and every caller here reads "no entry" as
   * "the entry has been deleted": that answers {@link ConflictResolution#NOTHING_TO_DO},
   * which records a change that was never applied as replayed, and the replication server
   * never sends a change again which this replica reports itself past (issue #956).
   */
  private static final class SearchFailedException extends Exception
  {
    private static final long serialVersionUID = 1L;

    /** The entryUUID the search which did not run was looking for. */
    private final String entryUUID;

    private SearchFailedException(String entryUUID, String cause)
    {
      super(cause);
      this.entryUUID = entryUUID;
    }

    /**
     * Describes the search which did not run for the change it was made for.
     *
     * @param csn the CSN of the change being replayed
     * @param baseDN the base DN of the domain the change belongs to
     * @return the error to report the change with
     */
    private LocalizableMessage report(CSN csn, DN baseDN)
    {
      return ERR_REPLAY_ENTRYUUID_SEARCH_FAILED.get(csn, baseDN, entryUUID, getMessage());
    }
  }

  /**
   * Solve a conflict detected when replaying a modify operation.
   *
   * @param op The operation that triggered the conflict detection.
   * @param msg The operation that triggered the conflict detection.
   * @return the outcome of the conflict resolution
   * @throws SearchFailedException if the data could not be read
   */
  private ConflictResolution solveNamingConflict(ModifyOperation op, ModifyMsg msg)
      throws SearchFailedException
  {
    ResultCode result = op.getResultCode();
    ModifyContext ctx = (ModifyContext) op.getAttachment(SYNCHROCONTEXT);
    String entryUUID = ctx.getEntryUUID();

    if (result == ResultCode.NO_SUCH_OBJECT)
    {
      /*
       * The operation is a modification but
       * the entry has been renamed on a different master in the same time.
       * search if the entry has been renamed, and return the new dn
       * of the entry.
       */
      DN newDN = findEntryDN(entryUUID);
      if (newDN != null)
      {
        // There is an entry with the same unique id as this modify operation
        // replay the modify using the current dn of this entry.
        msg.setDN(newDN);
        numResolvedNamingConflicts.incrementAndGet();
        return ConflictResolution.REPLAY_AGAIN;
      }
      else
      {
        // This entry does not exist anymore.
        // It has probably been deleted, stop the processing of this operation
        numResolvedNamingConflicts.incrementAndGet();
        return ConflictResolution.NOTHING_TO_DO;
      }
    }
    else if (result == ResultCode.NOT_ALLOWED_ON_RDN)
    {
      DN currentDN = findEntryDN(entryUUID);
      RDN currentRDN;
      if (currentDN != null)
      {
        currentRDN = currentDN.rdn();
      }
      else
      {
        // The entry does not exist anymore.
        numResolvedNamingConflicts.incrementAndGet();
        return ConflictResolution.NOTHING_TO_DO;
      }

      // The modify operation is trying to delete the value that is
      // currently used in the RDN. We need to alter the modify so that it does
      // not remove the current RDN value(s).

      List<Modification> mods = op.getModifications();
      for (Modification mod : mods)
      {
        AttributeType modAttrType = mod.getAttribute().getAttributeDescription().getAttributeType();
        if ((mod.getModificationType() == ModificationType.DELETE
              || mod.getModificationType() == ModificationType.REPLACE)
            && currentRDN.hasAttributeType(modAttrType))
        {
          // the attribute can't be deleted because it is used in the RDN,
          // turn this operation is a replace with the current RDN value(s);
          mod.setModificationType(ModificationType.REPLACE);
          Attribute newAttribute = mod.getAttribute();
          AttributeBuilder attrBuilder = new AttributeBuilder(newAttribute);
          attrBuilder.add(currentRDN.getAttributeValue(modAttrType));
          mod.setAttribute(attrBuilder.toAttribute());
        }
      }
      msg.setMods(mods);
      numResolvedNamingConflicts.incrementAndGet();
      return ConflictResolution.REPLAY_AGAIN;
    }
    else
    {
      // The other type of errors can not be caused by naming conflicts:
      // the operation simply failed, replay() reports it.
      return ConflictResolution.FAILED;
    }
  }

 /**
  * Solve a conflict detected when replaying a delete operation.
  *
  * @param op The operation that triggered the conflict detection.
  * @param msg The operation that triggered the conflict detection.
  * @return the outcome of the conflict resolution
  * @throws SearchFailedException if the data could not be read
  */
 private ConflictResolution solveNamingConflict(DeleteOperation op, LDAPUpdateMsg msg)
     throws SearchFailedException
 {
   ResultCode result = op.getResultCode();
   DeleteContext ctx = (DeleteContext) op.getAttachment(SYNCHROCONTEXT);
   String entryUUID = ctx.getEntryUUID();

   if (result == ResultCode.NO_SUCH_OBJECT)
   {
     /* Find if the entry is still in the database. */
     DN currentDN = findEntryDN(entryUUID);
     if (currentDN == null)
     {
       /*
        * The entry has already been deleted, either because this delete
        * has already been replayed or because another concurrent delete
        * has already done the job.
        * In any case, there is nothing more to do.
        */
       numResolvedNamingConflicts.incrementAndGet();
       return ConflictResolution.NOTHING_TO_DO;
     }
     else
     {
       // This entry has been renamed, replay the delete using its new DN.
       msg.setDN(currentDN);
       numResolvedNamingConflicts.incrementAndGet();
       return ConflictResolution.REPLAY_AGAIN;
     }
   }
   else if (result == ResultCode.NOT_ALLOWED_ON_NONLEAF)
   {
     /*
      * This may happen when we replay a DELETE done on a master
      * but children of this entry have been added on another master.
      *
      * Rename all the children by adding entryuuid in dn and delete this entry.
      *
      * The action taken here must be consistent with the actions
      * done in the solveNamingConflict(AddOperation) method
      * when we are adding an entry whose parent entry has already been deleted.
      */
     if (findAndRenameChild(op.getEntryDN(), op))
     {
       numUnresolvedNamingConflicts.incrementAndGet();
     }

     return ConflictResolution.REPLAY_AGAIN;
   }
   else
   {
     // The other type of errors can not be caused by naming conflicts:
     // the operation simply failed, replay() reports it.
     return ConflictResolution.FAILED;
   }
 }

/**
 * Solve a conflict detected when replaying a Modify DN operation.
 *
 * @param op The operation that triggered the conflict detection.
 * @param msg The operation that triggered the conflict detection.
 * @return the outcome of the conflict resolution
 * @throws Exception When the operation is not valid.
 */
private ConflictResolution solveNamingConflict(ModifyDNOperation op, LDAPUpdateMsg msg)
    throws Exception
{
  ResultCode result = op.getResultCode();
  ModifyDnContext ctx = (ModifyDnContext) op.getAttachment(SYNCHROCONTEXT);
  String entryUUID = ctx.getEntryUUID();
  String newSuperiorID = ctx.getNewSuperiorEntryUUID();

  /*
   * four possible cases :
   * - the modified entry has been renamed
   * - the new parent has been renamed
   * - the operation is replayed for the second time.
   * - the entry has been deleted
   * action :
   *  - change the target dn and the new parent dn and
   *        restart the operation,
   *  - don't do anything if the operation is replayed.
   */

  // get the current DN of this entry in the database.
  DN currentDN = findEntryDN(entryUUID);

  if (currentDN == null)
  {
    /*
     * The entry targeted by the Modify DN is not in the database anymore.
     * This is a conflict between a delete and this modify DN.
     * The entry has been deleted, we can safely assume that the operation is completed.
     *
     * This is answered before the new superior is looked up, and before the branch which
     * marks the entry as conflicting: an entry which is not in the database can not be
     * marked, and the delete has already settled what this Modify DN was trying to do.
     */
    numResolvedNamingConflicts.incrementAndGet();
    return ConflictResolution.NOTHING_TO_DO;
  }

  // Construct the new DN to use for the entry.
  DN entryDN = op.getEntryDN();
  DN newSuperior;
  RDN newRDN = op.getNewRDN();

  if (newSuperiorID != null)
  {
    newSuperior = findEntryDN(newSuperiorID);
  }
  else
  {
    newSuperior = entryDN.parent();
  }

  //If we could not find the new parent entry, we missed this entry
  // earlier or it has disappeared from the database
  // Log this information for the repair tool and mark the entry
  // as conflicting.
  // stop the processing.
  if (newSuperior == null)
  {
    markConflictEntry(op, currentDN, currentDN.parent().child(newRDN));
    numUnresolvedNamingConflicts.incrementAndGet();
    return ConflictResolution.NOTHING_TO_DO;
  }

  DN newDN = newSuperior.child(newRDN);

  // if the newDN and the current DN match then the operation
  // is a no-op (this was probably a second replay)
  // don't do anything.
  if (newDN.equals(currentDN))
  {
    numResolvedNamingConflicts.incrementAndGet();
    return ConflictResolution.NOTHING_TO_DO;
  }

  if (result == ResultCode.NO_SUCH_OBJECT
      || result == ResultCode.UNWILLING_TO_PERFORM
      || result == ResultCode.OBJECTCLASS_VIOLATION)
  {
    /*
     * The entry or it's new parent has not been found
     * reconstruct the operation with the DN we just built
     */
    ModifyDNMsg modifyDnMsg = (ModifyDNMsg) msg;
    modifyDnMsg.setDN(currentDN);
    modifyDnMsg.setNewSuperior(newSuperior.toString());
    numResolvedNamingConflicts.incrementAndGet();
    return ConflictResolution.REPLAY_AGAIN;
  }
  else if (result == ResultCode.ENTRY_ALREADY_EXISTS)
  {
    /*
     * This may happen when two modifyDn operation
     * are done on different servers but with the same target DN
     * add the conflict object class to the entry
     * and rename it using its entryuuid.
     */
    ModifyDNMsg modifyDnMsg = (ModifyDNMsg) msg;
    markConflictEntry(op, op.getEntryDN(), newDN);
    modifyDnMsg.setNewRDN(generateConflictRDN(entryUUID,
                          modifyDnMsg.getNewRDN()));
    modifyDnMsg.setNewSuperior(newSuperior.toString());
    numUnresolvedNamingConflicts.incrementAndGet();
    return ConflictResolution.REPLAY_AGAIN;
  }
  else
  {
    // The other type of errors can not be caused by naming conflicts:
    // the operation simply failed, replay() reports it.
    return ConflictResolution.FAILED;
  }
}

  /**
   * Solve a conflict detected when replaying a ADD operation.
   *
   * @param op The operation that triggered the conflict detection.
   * @param msg The message that triggered the conflict detection.
   * @return the outcome of the conflict resolution
   * @throws Exception When the operation is not valid.
   */
  private ConflictResolution solveNamingConflict(AddOperation op, AddMsg msg)
      throws Exception
  {
    ResultCode result = op.getResultCode();
    AddContext ctx = (AddContext) op.getAttachment(SYNCHROCONTEXT);
    String entryUUID = ctx.getEntryUUID();
    String parentUniqueId = ctx.getParentEntryUUID();

    if (result == ResultCode.NO_SUCH_OBJECT)
    {
      /*
       * This can happen if the parent has been renamed or deleted
       * find the parent dn and calculate a new dn for the entry
       */
      if (parentUniqueId == null)
      {
        /*
         * This entry is the base dn of the backend.
         * It is quite surprising that the operation result be NO_SUCH_OBJECT.
         * There is nothing more we can do except log a
         * message for the repair tool to look at this problem.
         * TODO : Log the message
         */
        return ConflictResolution.NOTHING_TO_DO;
      }
      DN parentDn = findEntryDN(parentUniqueId);
      if (parentDn == null)
      {
        /*
         * The parent has been deleted
         * rename the entry as a conflicting entry.
         * The action taken here must be consistent with the actions
         * done when in the solveNamingConflict(DeleteOperation) method
         * when we are deleting an entry that have some child entries.
         */
        addConflict(msg);

        String conflictRDN =
            generateConflictRDN(entryUUID, op.getEntryDN().rdn().toString());
        msg.setDN(DN.valueOf(conflictRDN + "," + getBaseDN()));
        // reset the parent entryUUID so that the check done is the
        // handleConflict phase does not fail.
        msg.setParentEntryUUID(null);
        numUnresolvedNamingConflicts.incrementAndGet();
      }
      else
      {
        msg.setDN(DN.valueOf(msg.getDN().rdn() + "," + parentDn));
        numResolvedNamingConflicts.incrementAndGet();
      }
      return ConflictResolution.REPLAY_AGAIN;
    }
    else if (result == ResultCode.ENTRY_ALREADY_EXISTS)
    {
      /*
       * This can happen if
       *  - two adds are done on different servers but with the
       *    same target DN.
       *  - the same ADD is being replayed for the second time on this server.
       * if the entryUUID already exist, assume this is a replay and
       *        don't do anything
       * if the entry unique id do not exist, generate conflict.
       */
      if (findEntryDN(entryUUID) != null)
      {
        // entry already exist : this is a replay
        return ConflictResolution.NOTHING_TO_DO;
      }
      else
      {
        addConflict(msg);
        String conflictRDN =
            generateConflictRDN(entryUUID, msg.getDN().toString());
        msg.setDN(DN.valueOf(conflictRDN));
        numUnresolvedNamingConflicts.incrementAndGet();
        return ConflictResolution.REPLAY_AGAIN;
      }
    }
    else
    {
      // The other type of errors can not be caused by naming conflicts:
      // the operation simply failed, replay() reports it.
      return ConflictResolution.FAILED;
    }
  }

  /**
   * Find all the entries below the provided DN and rename them
   * so that they stay below the baseDN of this replicationDomain and
   * use the conflicting name and attribute.
   *
   * @param entryDN    The DN of the entry whose child must be renamed.
   * @param conflictOp The Operation that generated the conflict.
   */
  private boolean findAndRenameChild(DN entryDN, Operation conflictOp)
  {
    /*
     * TODO JNR Ludo thinks that: "Ideally, the operation should verify that the
     * entryUUID has not changed or try to use the entryUUID rather than the
     * DN.". entryUUID can be obtained from the caller of the current method.
     */
    boolean conflict = false;

    // Find and rename child entries.
    final SearchRequest request = newSearchRequest(entryDN, SearchScope.SINGLE_LEVEL)
        .addAttribute(ENTRYUUID_ATTRIBUTE_NAME, HISTORICAL_ATTRIBUTE_NAME);
    InternalSearchOperation op = conn.processSearch(request);
    if (op.getResultCode() == ResultCode.SUCCESS)
    {
      for (SearchResultEntry entry : op.getSearchEntries())
      {
        /*
         * Check the ADD and ModRDN date of the child entry
         * (All of them, not only the one that are newer than the DEL op)
         * and keep the entry as a conflicting entry.
         */
        conflict = true;
        renameConflictEntry(conflictOp, entry.getName(), getEntryUUID(entry));
      }
    }
    else
    {
      // log error and information for the REPAIR tool.
      logger.error(ERR_CANNOT_RENAME_CONFLICT_ENTRY, entryDN, conflictOp, op.getResultCode());
    }

    return conflict;
  }

  /**
   * Rename an entry that was conflicting so that it stays below the
   * baseDN of the replicationDomain.
   *
   * @param conflictOp The Operation that caused the conflict.
   * @param dn         The DN of the entry to be renamed.
   * @param entryUUID        The uniqueID of the entry to be renamed.
   */
  private void renameConflictEntry(Operation conflictOp, DN dn,
      String entryUUID)
  {
    LocalizableMessage alertMessage = NOTE_UNRESOLVED_CONFLICT.get(dn);
    DirectoryServer.sendAlertNotification(this,
        ALERT_TYPE_REPLICATION_UNRESOLVED_CONFLICT, alertMessage);

    RDN newRDN = generateDeleteConflictDn(entryUUID, dn);
    ModifyDNOperation newOp = renameEntry(dn, newRDN, getBaseDN(), true);

    if (newOp.getResultCode() != ResultCode.SUCCESS)
    {
      // log information for the repair tool.
      logger.error(ERR_CANNOT_RENAME_CONFLICT_ENTRY,
          dn, conflictOp, newOp.getResultCode());
    }
  }

  /**
   * Generate a modification to add the conflict attribute to an entry
   * whose Dn is now conflicting with another entry.
   *
   * @param op        The operation causing the conflict.
   * @param currentDN The current DN of the operation to mark as conflicting.
   * @param conflictDN     The newDn on which the conflict happened.
   */
  private void markConflictEntry(Operation op, DN currentDN, DN conflictDN)
  {
    // create new internal modify operation and run it.
    Attribute attr = Attributes.create(DS_SYNC_CONFLICT, conflictDN.toString());
    List<Modification> mods = newArrayList(new Modification(ModificationType.REPLACE, attr));

    ModifyOperation newOp = new ModifyOperationBasis(
          conn, nextOperationID(), nextMessageID(), new ArrayList<Control>(0),
          currentDN, mods);
    runAsSynchronizedOperation(newOp);

    if (newOp.getResultCode() != ResultCode.SUCCESS)
    {
      // Log information for the repair tool.
      logger.error(ERR_CANNOT_ADD_CONFLICT_ATTRIBUTE, op, newOp.getResultCode());
    }

    // Generate an alert to let the administration know that some
    // conflict could not be solved.
    LocalizableMessage alertMessage = NOTE_UNRESOLVED_CONFLICT.get(conflictDN);
    DirectoryServer.sendAlertNotification(this,
        ALERT_TYPE_REPLICATION_UNRESOLVED_CONFLICT, alertMessage);
  }

  /**
   * Add the conflict attribute to an entry that could
   * not be added because it is conflicting with another entry.
   *
   * @param msg            The conflicting Add Operation.
   *
   * @throws IOException When the conflict marker could not be added to the msg.
   */
  private void addConflict(AddMsg msg) throws IOException
  {
    String normalizedDN = msg.getDN().toString();

    // Generate an alert to let the administrator know that some
    // conflict could not be solved.
    LocalizableMessage alertMessage = NOTE_UNRESOLVED_CONFLICT.get(normalizedDN);
    DirectoryServer.sendAlertNotification(this,
        ALERT_TYPE_REPLICATION_UNRESOLVED_CONFLICT, alertMessage);

    // Add the conflict attribute
    msg.addAttribute(DS_SYNC_CONFLICT, normalizedDN);
  }

  /**
   * Generate the Dn to use for a conflicting entry.
   *
   * @param entryUUID The unique identifier of the entry involved in the
   * conflict.
   * @param rdn Original rdn.
   * @return The generated RDN for a conflicting entry.
   */
  private String generateConflictRDN(String entryUUID, String rdn)
  {
    return "entryuuid=" + entryUUID + "+" + rdn;
  }

  /**
   * Generate the RDN to use for a conflicting entry whose father was deleted.
   *
   * @param entryUUID The unique identifier of the entry involved in the
   *                 conflict.
   * @param dn       The original DN of the entry.
   *
   * @return The generated RDN for a conflicting entry.
   */
  private RDN generateDeleteConflictDn(String entryUUID, DN dn)
  {
    String newRDN =  "entryuuid=" + entryUUID + "+" + dn.rdn();
    try
    {
      return RDN.valueOf(newRDN);
    }
    catch (LocalizedIllegalArgumentException e)
    {
      // cannot happen
      return null;
    }
  }

  /**
   * Check if the domain solve conflicts.
   *
   * @return a boolean indicating if the domain should solve conflicts.
   */
  boolean solveConflict()
  {
    return solveConflictFlag;
  }

  /**
   * Disable the replication on this domain.
   * The session to the replication server will be stopped.
   * The domain will not be destroyed but call to the pre-operation
   * methods will result in failure.
   * The listener thread will be destroyed.
   * The monitor informations will still be accessible.
   */
  public void disable()
  {
    synchronized (serviceStateLock)
    {
      /*
       * The replay is stopped before the ServerState is saved, and not the other way round:
       * a change a replay thread is applying has to be either recorded in the state which
       * is about to be saved or not applied at all, or it ends up in the data and in no
       * ServerState (issue #908). The flag keeps the attempts which have not started from
       * starting - it is read under the same lock as the attempt it guards - and the wait
       * below is for the ones which had started already.
       *
       * All of it stays under serviceStateLock, so that this and enable() remain the
       * mutually exclusive pair they have always been: an enable() which ran in the middle
       * of this would clear the flag and bring a session up, and this would then go on to
       * cut that session and clear a ServerState which the flush thread - reading a flag
       * which says the domain is enabled - would write back empty. That is what bounds
       * REPLAY_DRAIN_TIMEOUT_IN_MS: the wait is held under a lock which a session restart,
       * a configuration change and the shutdown of this domain take, and it runs inside
       * BackendConfigManager's write lock when a backend is being deregistered.
       */
      disabled = true;
      // A missing change publisher which waits to have the session started again has nothing left
      // to wait for: the domain starts a session of its own when it is enabled back.
      synchronized (recoveryLock)
      {
        recoveryLock.notifyAll();
      }
      disableService(); // This will cut the session and wake up the listener
      awaitReplayDrained();
      state.save();
      state.clearInMemory();
      /*
       * The ServerState this bookkeeping goes with is now gone from memory and is loaded
       * again from the backend when the domain is enabled back, so the changes listed as
       * pending must not outlive it: one which stayed would be discarded as a duplicate
       * when the replication server sends it again, and nothing would ever replay it or
       * record it in the ServerState. The listener thread is stopped first, or a change
       * it lists after this would be the one left behind.
       */
      remotePendingChanges.clear();
      // An explicit disable wins over a recovery requested by the listener we just joined.
      backendAwaitingInitialization = null;
      /*
       * The recovery from a failed replay is over as well: the change it was asking for
       * is gone with the pending changes, so a leftover request would have a replay thread
       * stop and start the session once for a delivery which can not come. The deliveries
       * folded into no warning go with it, or the first warning over the data loaded back
       * would read as counting the deliveries of a change which is not listed anymore. A
       * delivery whose failure is being recorded right now is folded after this, and is
       * forgotten by enable() instead.
       */
      sessionRestarts.clear();
      consecutiveSessionRestarts.set(0);
      foldedReplayRetryWarnings.set(0);
    }
    // Woken outside the lock it does not hold: a restart which is waiting has nothing
    // left to wait for, the session it would start being one this domain is not serving.
    wakeSessionRestartBackoff();
  }

  /**
   * Has a session restart which is sitting through its backoff stop waiting, and one which
   * is about to sit through it not wait at all: the wake is counted (see
   * {@link #sessionRestartBackoffWakes}).
   */
  private void wakeSessionRestartBackoff()
  {
    synchronized (sessionRestartBackoff)
    {
      sessionRestartBackoffWakes++;
      sessionRestartBackoff.notifyAll();
    }
  }

  /**
   * Returns how many times the backoff has been woken so far, for a session restart to
   * take under the lock it stops the session under: the wake of a {@link #disable()} which
   * has yet to take that lock is then one the restart sees, whether it is waiting by then
   * or not, and one which took it already has left the restart nothing to stop - unless an
   * {@link #enable()} took it since as well. The restart then stops the session
   * {@code enable()} started and sits the whole backoff for it, as it is owed: its request
   * was taken before either clear could reach it, and the wake it would have ended on is
   * spent. It costs one restart of a session which delivers the change anyway, in a window
   * between the take and the block a {@code disable()} and an {@code enable()} would both
   * have to fit in. The wake of {@link #shutdown()} needs no counting - the flag it stands
   * for never comes back.
   */
  private long sessionRestartBackoffWakes()
  {
    synchronized (sessionRestartBackoff)
    {
      return sessionRestartBackoffWakes;
    }
  }

  /**
   * Waits for the replay threads which are applying a change of this domain to be done
   * with it.
   * <p>
   * Called once {@link #disabled}, {@link #shutdown} or {@link #importingData} has been
   * set, which is what bounds the wait: a replay thread reads those under
   * {@link #replayReadLock}, the lock this takes exclusively, so no attempt starts once
   * this returns and what it waits for is the attempts which were running already. The
   * lock is released before returning for the same reason - what keeps the replay out is
   * the flag, not the lock.
   */
  private boolean awaitReplayDrained()
  {
    return awaitReplayDrained(true);
  }

  /** Waits for replay, optionally reporting the consequences of taking the domain down. */
  private boolean awaitReplayDrained(boolean goingDown)
  {
    boolean drained = false;
    boolean interrupted = false;
    try
    {
      drained = replayWriteLock.tryLock(replayDrainTimeoutInMs, TimeUnit.MILLISECONDS);
    }
    catch (InterruptedException e)
    {
      /*
       * Give up waiting, and put the interrupt back rather than swallow it: whoever
       * interrupted this thread - the server going down, a thread pool taking its threads
       * away - is still waiting for it to stop, and this is not the last thing it does.
       * The cost is on the shutdown road, whose wait for the last ServerState flush is a
       * Thread.sleep() which ends on its first call once the flag is set: the flush thread
       * still runs that save, this one just stops waiting for it.
       */
      interrupted = true;
      Thread.currentThread().interrupt();
    }
    if (drained)
    {
      replayWriteLock.unlock();
      return true;
    }
    /*
     * The change which is being applied may reach the backend without being recorded in the
     * ServerState which is saved next, so the replication server sends it again and it is
     * replayed a second time. Better than holding an administrative task - an import, a
     * restore, a backend being taken offline - for as long as a backend which stopped
     * answering takes to answer.
     *
     * On shutdown an interrupted wait is reported as what it is; an import reports its own
     * preparation failure instead. An interruption says nothing about how long the
     * replay of this domain takes, and the timeout it never spent would have an operator
     * reading a backend which is slow into it.
     */
    if (goingDown && interrupted)
    {
      logger.warn(WARN_REPLAY_DRAIN_INTERRUPTED, getBaseDN());
    }
    else if (goingDown)
    {
      logger.warn(WARN_REPLAY_NOT_DRAINED, getBaseDN(), replayDrainTimeoutInMs);
    }
    return false;
  }

  /**
   * Returns how long this domain waits for the replay threads which are applying one of
   * its changes before it saves its ServerState and goes down.
   *
   * @return the timeout in milliseconds
   */
  @VisibleForTesting
  public long getReplayDrainTimeout()
  {
    return replayDrainTimeoutInMs;
  }

  /**
   * Sets how long this domain waits for the replay threads which are applying one of its
   * changes before it saves its ServerState and goes down.
   * <p>
   * Only there for the tests which check what a domain does when that wait runs out: they
   * can not hold a replay thread for {@link #REPLAY_DRAIN_TIMEOUT_IN_MS}.
   *
   * @param timeoutInMs the timeout in milliseconds
   */
  @VisibleForTesting
  public void setReplayDrainTimeout(long timeoutInMs)
  {
    replayDrainTimeoutInMs = timeoutInMs;
  }

  /**
   * Do what necessary when the data have changed : load state, load
   * generation Id.
   * If there is no such information check if there is a
   * ReplicaUpdateVector entry and translate it into a state
   * and generationId.
   * <p>
   * The messages kept of the last local changes are forgotten first, whether the state is read or not:
   * the data was replaced, by a restore, an import or a total update, and a later recovery would
   * publish changes done on the data it replaced - see {@link #forgetTheLocalChangesTheDataLacks()}.
   * @exception DirectoryException Thrown when an error occurs.
   */
  private void loadDataState() throws DirectoryException
  {
    loadDataState(false);
  }

  /** Loads state after a replacement, optionally refusing every failed read. */
  private void loadDataState(boolean strict) throws DirectoryException
  {
    // Which of them the data lacks is not looked up: the read of the state may fail, and this needs none.
    // A total update also forgets before enabling the backend. This second forget can mark operations
    // on the new data, sending their range back to the historical rebuild. It also covers operations
    // still pending as the state is reloaded.
    pendingChanges.forgetRecentChanges();
    state.clearInMemory();
    state.loadState(strict);
    bringAStateWithNoChangeOfThisReplicaUpToTheData(strict);
    remotePendingChanges.resetReplayState();
    getGenerator().adjust(state.getMaxCSN(getServerId()));
    forgetTheLocalChangesTheDataLacks(strict);

    // Retrieves the generation ID associated with the data imported
    generationId = loadGenerationId(strict);
  }

  /**
   * Drops the deletes kept aside, and the local changes a recovery kept, which the data the
   * ServerState was just read from does not reflect (issue #1221): it was restored from a backup, or
   * imported, since they were done, and a recovery which published them would have the other
   * replicas delete or change entries which this one holds as they were. The messages kept of the
   * last local changes are forgotten for the same reason, by {@link #loadDataState()}.
   * <p>
   * What comes after the newest change of this replica the state holds is not in the data: the state
   * read back covers the changes the historical information of the entries holds, whether the save
   * which was to write them wrote or not (see {@link #bringAStateWithNoChangeOfThisReplicaUpToTheData(boolean)})
   * - except for a delete, which leaves no historical information, and which the state misses too when
   * it could not be saved: a delete of the base entry takes the saved state away with it. A delete is
   * therefore dropped only if its entry is in the data. A domain enabled back on its own data loses
   * none of them, unless the search which brings its state up to the data does not go through, which
   * {@code ERR_CANNOT_RECOVER_CHANGES} tells.
   */
  private void forgetTheLocalChangesTheDataLacks(boolean strict) throws DirectoryException
  {
    final CSN newest = state.getMaxCSN(getServerId());

    // Looked up without the locks of the lists: a local operation holds the lock of its entry, which
    // the lookup may need, while it waits for the lock of the pending changes.
    final List<FakeDelOperation> deletes;
    synchronized (replayOperations)
    {
      deletes = new ArrayList<>((newest != null ? replayOperations.tailMap(newest, false) : replayOperations).values());
    }
    final List<CSN> deletesTheDataLacks = new ArrayList<>();
    for (FakeDelOperation delete : deletes)
    {
      if (holdsTheEntry(delete.getEntryUUID(), strict))
      {
        deletesTheDataLacks.add(delete.getCSN());
      }
    }
    synchronized (replayOperations)
    {
      replayOperations.keySet().removeAll(deletesTheDataLacks);
    }

    final List<CSN> keptChangesTheDataLacks = new ArrayList<>();
    for (LDAPUpdateMsg kept : pendingChanges.keptChangesNewerThan(newest))
    {
      if (!(kept instanceof DeleteMsg) || holdsTheEntry(kept.getEntryUUID(), strict))
      {
        keptChangesTheDataLacks.add(kept.getCSN());
      }
    }
    pendingChanges.dropKeptChanges(keptChangesTheDataLacks);
  }

  /**
   * Brings a ServerState just read back which holds no change of this replica up to the changes of
   * this replica the data holds, from the first local change the recovery which runs kept.
   * <p>
   * The state read back may miss the last changes of this replica: the save which was to write them
   * did not - a save gives its turn up to the one in flight, and a write may fail. The state is
   * brought up to the changes the historical information of the entries holds past the newest change
   * of this replica it read as it is loaded, but one which read none is left as it is, as that search
   * would go through every entry this replica ever changed. Such a state is read back once the base
   * entry, which holds the saved state, was deleted and added back, and no save wrote the state into it
   * since: the local changes a recovery kept meanwhile would all be taken for changes the data does not
   * reflect, and the add of the base entry dropped, while the deletes which removed the suffix are
   * published. The search here starts at the first change the recovery kept, which bounds it.
   */
  private void bringAStateWithNoChangeOfThisReplicaUpToTheData(boolean strict) throws DirectoryException
  {
    if (state.getMaxCSN(getServerId()) != null)
    {
      return;
    }
    final List<LDAPUpdateMsg> kept = pendingChanges.keptChangesNewerThan(null);
    if (kept.isEmpty())
    {
      return;
    }
    final CSN newest = newestChangeOfThisReplicaInTheDataFrom(kept.get(0).getCSN(), strict);
    if (newest != null)
    {
      state.update(newest);
    }
  }

  /**
   * Returns the newest change of this replica the historical information of the entries holds, among
   * the changes from the provided one on.
   *
   * @return the change, or {@code null} if the data holds none, or the search did not go through: the
   *         changes are then taken for changes the data does not hold, as they are when the search which
   *         brings the state up to them as it is loaded does not go through
   */
  private CSN newestChangeOfThisReplicaInTheDataFrom(CSN from, boolean strict) throws DirectoryException
  {
    final InternalSearchOperation op;
    try
    {
      op = searchForChangedEntries(getBaseDN(), from, null);
    }
    catch (Exception e)
    {
      if (strict)
      {
        throw new DirectoryException(ResultCode.OTHER, ERR_CANNOT_RECOVER_CHANGES.get(getBaseDN()), e);
      }
      logger.traceException(e);
      logger.error(ERR_CANNOT_RECOVER_CHANGES, getBaseDN());
      return null;
    }
    if (op.getResultCode() != ResultCode.SUCCESS)
    {
      // A suffix whose base entry is gone holds no change.
      if (op.getResultCode() != ResultCode.NO_SUCH_OBJECT)
      {
        if (strict)
        {
          throw new DirectoryException(op.getResultCode(), ERR_CANNOT_RECOVER_CHANGES.get(getBaseDN()));
        }
        logger.error(ERR_CANNOT_RECOVER_CHANGES, getBaseDN());
      }
      return null;
    }
    CSN newest = null;
    for (SearchResultEntry entry : op.getSearchEntries())
    {
      for (FakeOperation change : EntryHistorical.generateFakeOperations(entry))
      {
        final CSN csn = change.getCSN();
        if (csn.getServerId() == getServerId() && (newest == null || csn.isNewerThan(newest)))
        {
          newest = csn;
        }
      }
    }
    return newest;
  }

  /**
   * Tells whether the data of this domain holds the entry with the provided entryUUID. A lookup
   * which did not go through counts as one which found it: a delete then is not published, rather
   * than published over an entry which may be there.
   */
  private boolean holdsTheEntry(String entryUUID, boolean strict) throws DirectoryException
  {
    try
    {
      return findEntryDN(entryUUID) != null;
    }
    catch (SearchFailedException e)
    {
      if (strict)
      {
        throw new DirectoryException(ResultCode.OTHER, ERR_CANNOT_RECOVER_CHANGES.get(getBaseDN()), e);
      }
      return true;
    }
  }

  /** Rechecks an enable which cleanup may have ignored, from a thread that can join the listener. */
  private void restoreBackendAfterAbortedImport()
  {
    if (backendAwaitingInitialization == null || ignoreBackendInitializationEvent || ieRunning())
    {
      return;
    }
    synchronized (serviceStateLock)
    {
      final String backendID = backendAwaitingInitialization;
      if (backendID != null && disabled && !shutdown.get() && !serverShutdownRequested
          && !failedImportCleanup && !ignoreBackendInitializationEvent && !ieRunning()
          && getServerContext().getBackendConfigManager().hasLocalBackend(backendID))
      {
        try
        {
          enable();
        }
        catch (Exception e)
        {
          // An unsuccessful restart must not terminate the state checkpointer.
          logger.error(ERR_INIT_DOMAIN_RESTORE_FAILED, getBaseDN(), backendID, stackTraceToSingleLineString(e));
        }
      }
    }
  }

  /**
   * Enable back the domain after a previous disable.
   * The domain will connect back to a replication Server and
   * will recreate threads to listen for messages from the Synchronization
   * server.
   * The generationId will be retrieved or computed if necessary.
   * The ServerState will also be read again from the local database.
   */
  public void enable()
  {
    synchronized (serviceStateLock)
    {
      if (failedImportCleanup)
      {
        return;
      }
      // Consume the missed event before a new listener can request another recovery.
      backendAwaitingInitialization = null;
      /*
       * Cleared here as well as by disable(): a request made after disable()'s own clear -
       * every road which releases a change asks for the restart, whether or not the domain
       * owns its session, and a replay which outlasted the drain disable() waits for
       * releases its change under the flag - survives the whole of the disabled span, and
       * the state checkpointer would restart the session started below within the second
       * for a change which is gone with the pending changes. Every request standing here
       * is that one: the domain has been disabled since anything could ask, and the
       * session started below asks for everything the ServerState loaded below does not
       * cover.
       *
       * The deliveries folded into no warning are forgotten here for a window of the same
       * kind: a thread which is recording a failed replay asks, then reads the flag, then
       * folds the delivery and runs what it asked for, which restartSession() turns down
       * on a domain which owns its session. A read which found the domain enabled a moment
       * before disable() set the flag leaves a fold which outlives disable()'s clear, and
       * the first warning over the data loaded back would count a delivery of a change
       * which went with the pending changes. What reads the count is a warning, and none
       * is logged between disable() and here short of that thread's own, so a test tells
       * this zeroing and disable()'s apart by nothing: they stand or fall together.
       */
      sessionRestarts.clear();
      foldedReplayRetryWarnings.set(0);
      try
      {
        loadDataState();
      }
      catch (Exception e)
      {
        /* TODO should mark that replicationServer service is
         * not available, log an error and retry upon timeout
         * should we stop the modifications ?
         */
        logger.error(ERR_LOADING_GENERATION_ID, getBaseDN(), stackTraceToSingleLineString(e));
        return;
      }

      /*
       * The flag is cleared before the session is started, where disable() sets it before
       * stopping one: enableService() ends with startListenService(), so the listener it
       * starts can list a delivery and hand it to a replay thread while this method is
       * still running. A replay thread which reads a flag that still says "disabled"
       * gives the change up at the top of its replay loop, and abandonReplay() releases it
       * with a request standing - made after the clear above, so nothing clears it - which
       * the state checkpointer runs within its tick: the change would be delivered again,
       * but over a restart of the session just started rather than to the replay it had
       * been handed to.
       */
      disabled = false;
      boolean started = false;
      try
      {
        enableService();
        started = true;
      }
      finally
      {
        if (!started)
        {
          /*
           * The other half of the same invariant: a domain whose session could not be
           * started owns that session the way a disabled one does, so the flag goes back
           * where it was rather than leave the replay threads believing there is a session
           * of theirs to restart.
           */
          disabled = true;
        }
      }
    }
  }

  /**
   * Compute the data generationId associated with the current data present
   * in the backend for this domain.
   * @return The computed generationId.
   * @throws DirectoryException When an error occurs.
   */
  private long computeGenerationId() throws DirectoryException
  {
    final long genId = exportBackend(null, true);
    if (logger.isTraceEnabled())
    {
      logger.trace("Computed generationId: generationId=" + genId);
    }
    return genId;
  }

  /**
   * Run a modify operation to update the entry whose DN is given as
   * a parameter with the generationID information.
   *
   * @param entryDN       The DN of the entry to be updated.
   * @param generationId  The value of the generationID to be saved.
   *
   * @return A ResultCode indicating if the operation was successful.
   */
  private ResultCode runSaveGenerationId(DN entryDN, long generationId)
  {
    // The generationId is stored in the root entry of the domain.
    final ByteString asn1BaseDn = ByteString.valueOfUtf8(entryDN.toString());

    LDAPAttribute attr = new LDAPAttribute(REPLICATION_GENERATION_ID, Long.toString(generationId));
    List<RawModification> mods = new ArrayList<>(1);
    mods.add(new LDAPModification(ModificationType.REPLACE, attr));

    ModifyOperation op = new ModifyOperationBasis(
          conn, nextOperationID(), nextMessageID(), new ArrayList<Control>(0),
          asn1BaseDn, mods);
    runAsSynchronizedOperation(op);
    return op.getResultCode();
  }

  /**
   * Stores the value of the generationId.
   * <p>
   * A base entry which is not in the backend leaves the generationId unstored until the
   * entry appears, and is not an error - it is what a suffix waiting to be initialized by
   * an import looks like. The generationId used to be stored on the domain configuration
   * entry instead, and must not be again: that write reaches
   * {@link #applyConfigurationChange(ReplicationDomainCfg)} with the configuration
   * backend's update lock held, and so takes {@link #serviceStateLock} in the order
   * opposite to the one {@link #disable()} takes the two in. The generationId of a suffix
   * with no entry is a constant which {@code loadGenerationId()} computes again for free,
   * and a value a former version left on the configuration entry is still read back.
   *
   * @param generationId The value of the generationId.
   * @return a ResultCode indicating if the method was successful.
   */
  private ResultCode saveGenerationId(long generationId)
  {
    ResultCode result = runSaveGenerationId(getBaseDN(), generationId);
    if (result != ResultCode.SUCCESS)
    {
      generationIdSavedStatus = false;
      if (result != ResultCode.NO_SUCH_OBJECT)
      {
        logger.error(ERR_UPDATING_GENERATION_ID, getBaseDN(), result.getName());
      }
    }
    else
    {
      generationIdSavedStatus = true;
    }
    return result;
  }

  /** Saves a recomputed ID, making a failed write fatal after an import. */
  private void saveGenerationId(long id, boolean strict) throws DirectoryException
  {
    final ResultCode result = saveGenerationId(id);
    if (strict && result != ResultCode.SUCCESS && result != ResultCode.NO_SUCH_OBJECT)
    {
      throw new DirectoryException(result, ERR_UPDATING_GENERATION_ID.get(getBaseDN(), result.getName()));
    }
  }

  /**
   * Load the GenerationId from the root entry of the domain
   * from the REPLICATION_GENERATION_ID attribute in database
   * to memory, or compute it if not found.
   *
   * @return generationId The retrieved value of generationId
   * @throws DirectoryException When an error occurs.
   */
  private long loadGenerationId() throws DirectoryException
  {
    return loadGenerationId(false);
  }

  /** Loads the generation ID, refusing read or persistence failures after an online import. */
  private long loadGenerationId(boolean strict) throws DirectoryException
  {
    if (logger.isTraceEnabled())
    {
      logger.trace("Attempt to read generation ID from DB " + getBaseDN());
    }

    // Search the database entry that is used to periodically save the generation id
    final SearchRequest request = newSearchRequest(getBaseDN(), SearchScope.BASE_OBJECT)
        .addAttribute(REPLICATION_GENERATION_ID);
    InternalSearchOperation search = conn.processSearch(request);
    if (search.getResultCode() == ResultCode.NO_SUCH_OBJECT)
    {
      // if the base entry does not exist look for the generationID
      // in the config entry.
      request.setName(config.dn());
      search = conn.processSearch(request);
    }

    boolean found = false;
    long aGenerationId = -1;
    if (search.getResultCode() != ResultCode.SUCCESS)
    {
      if (search.getResultCode() != ResultCode.NO_SUCH_OBJECT)
      {
        String errorMsg = search.getResultCode().getName() + " " + search.getErrorMessage();
        if (strict)
        {
          throw new DirectoryException(search.getResultCode(), ERR_SEARCHING_GENERATION_ID.get(getBaseDN(), errorMsg));
        }
        logger.error(ERR_SEARCHING_GENERATION_ID, getBaseDN(), errorMsg);
      }
    }
    else
    {
      List<SearchResultEntry> result = search.getSearchEntries();
      SearchResultEntry resultEntry = result.get(0);
      if (resultEntry != null)
      {
        Iterator<Attribute> attrs = resultEntry.getAllAttributes(REPLICATION_GENERATION_ID).iterator();
        if (attrs.hasNext())
        {
          Attribute attr = attrs.next();
          if (attr.size()>1)
          {
            String errorMsg = "#Values=" + attr.size() + " Must be exactly 1 in entry " + resultEntry.toLDIFString();
            if (strict)
            {
              throw new DirectoryException(ResultCode.OTHER, ERR_LOADING_GENERATION_ID.get(getBaseDN(), errorMsg));
            }
            logger.error(ERR_LOADING_GENERATION_ID, getBaseDN(), errorMsg);
          }
          else if (attr.size() == 1)
          {
            found = true;
            try
            {
              aGenerationId = Long.decode(attr.iterator().next().toString());
            }
            catch(Exception e)
            {
              if (strict)
              {
                throw new DirectoryException(ResultCode.OTHER,
                    ERR_LOADING_GENERATION_ID.get(getBaseDN(), stackTraceToSingleLineString(e)), e);
              }
              logger.error(ERR_LOADING_GENERATION_ID, getBaseDN(), stackTraceToSingleLineString(e));
            }
          }
        }
      }
    }

    if (!found)
    {
      aGenerationId = computeGenerationId();
      saveGenerationId(aGenerationId, strict);

      if (logger.isTraceEnabled())
      {
        logger.trace("Generation ID created for domain baseDN=" + getBaseDN() + " generationId=" + aGenerationId);
      }
    }
    else
    {
      generationIdSavedStatus = true;
      if (logger.isTraceEnabled())
      {
        logger.trace("Generation ID successfully read from domain baseDN=" + getBaseDN()
            + " generationId=" + aGenerationId);
      }
    }
    return aGenerationId;
  }

  /**
   * Do whatever is needed when a backup is started.
   * We need to make sure that the serverState is correctly save.
   */
  void backupStart()
  {
    state.save();
  }

  /** Do whatever is needed when a backup is finished. */
  void backupEnd()
  {
    // Nothing is needed at the moment
  }

  /*
   * Total Update >>
   */

  /**
   * This method trigger an export of the replicated data.
   *
   * @param output               The OutputStream where the export should
   *                             be produced.
   * @throws DirectoryException  When needed.
   */
  @Override
  protected void exportBackend(OutputStream output) throws DirectoryException
  {
    exportBackend(output, false);
  }

  /**
   * Export the entries from the backend and/or compute the generation ID.
   * The ieContext must have been set before calling.
   *
   * @param output              The OutputStream where the export should
   *                            be produced.
   * @param checksumOutput      A boolean indicating if this export is
   *                            invoked to perform a checksum only
   *
   * @return The computed       GenerationID.
   *
   * @throws DirectoryException when an error occurred
   */
  private long exportBackend(OutputStream output, boolean checksumOutput)
      throws DirectoryException
  {
    LocalBackend<?> backend = getBackend();

    //  Acquire a shared lock for the backend.
    try
    {
      String lockFile = LockFileManager.getBackendLockFileName(backend);
      StringBuilder failureReason = new StringBuilder();
      if (! LockFileManager.acquireSharedLock(lockFile, failureReason))
      {
        LocalizableMessage message =
            ERR_LDIFEXPORT_CANNOT_LOCK_BACKEND.get(backend.getBackendID(), failureReason);
        logger.error(message);
        throw new DirectoryException(ResultCode.OTHER, message);
      }
    }
    catch (Exception e)
    {
      LocalizableMessage message =
          ERR_LDIFEXPORT_CANNOT_LOCK_BACKEND.get(backend.getBackendID(),
              stackTraceToSingleLineString(e));
      logger.error(message);
      throw new DirectoryException(ResultCode.OTHER, message);
    }

    long numberOfEntries = backend.getNumberOfEntriesInBaseDN(getBaseDN());
    long entryCount = Math.min(numberOfEntries, 1000);
    OutputStream os;
    ReplLDIFOutputStream ros = null;
    if (checksumOutput)
    {
      ros = new ReplLDIFOutputStream(entryCount);
      os = ros;
      try
      {
        os.write(Long.toString(numberOfEntries).getBytes());
      }
      catch(Exception e)
      {
        // Should never happen
      }
    }
    else
    {
      os = output;
    }

    // baseDN branch is the only one included in the export
    LDIFExportConfig exportConfig = new LDIFExportConfig(os);
    exportConfig.setIncludeBranches(newArrayList(getBaseDN()));

    // For the checksum computing mode, only consider the 'stable' attributes
    if (checksumOutput)
    {
      String includeAttributeStrings[] = { "objectclass", "sn", "cn", "entryuuid" };
      Set<AttributeType> includeAttributes = new HashSet<>();
      for (String attrName : includeAttributeStrings)
      {
        includeAttributes.add(getServerContext().getSchema().getAttributeType(attrName));
      }
      exportConfig.setIncludeAttributes(includeAttributes);
    }

    //  Launch the export.
    long genID = 0;
    try
    {
      backend.exportLDIF(exportConfig);
    }
    catch (DirectoryException de)
    {
      if (ros == null || ros.getNumExportedEntries() < entryCount)
      {
        LocalizableMessage message = ERR_LDIFEXPORT_ERROR_DURING_EXPORT.get(de.getMessageObject());
        logger.error(message);
        throw new DirectoryException(ResultCode.OTHER, message);
      }
    }
    catch (Exception e)
    {
      LocalizableMessage message = ERR_LDIFEXPORT_ERROR_DURING_EXPORT.get(stackTraceToSingleLineString(e));
      logger.error(message);
      throw new DirectoryException(ResultCode.OTHER, message);
    }
    finally
    {
      // Clean up after the export by closing the export config.
      // Will also flush the export and export the remaining entries.
      exportConfig.close();

      if (checksumOutput)
      {
        genID = ros.getChecksumValue();
      }

      //  Release the shared lock on the backend.
      try
      {
        String lockFile = LockFileManager.getBackendLockFileName(backend);
        StringBuilder failureReason = new StringBuilder();
        if (! LockFileManager.releaseLock(lockFile, failureReason))
        {
          LocalizableMessage message =
              WARN_LDIFEXPORT_CANNOT_UNLOCK_BACKEND.get(backend.getBackendID(), failureReason);
          logger.warn(message);
          throw new DirectoryException(ResultCode.OTHER, message);
        }
      }
      catch (Exception e)
      {
        LocalizableMessage message =
            WARN_LDIFEXPORT_CANNOT_UNLOCK_BACKEND.get(backend.getBackendID(),
                stackTraceToSingleLineString(e));
        logger.warn(message);
        throw new DirectoryException(ResultCode.OTHER, message);
      }
    }
    return genID;
  }

  /**
   * Process backend before import.
   *
   * @param backend
   *          The backend.
   * @throws DirectoryException
   *           If the backend could not be disabled or locked exclusively.
   */
  private void preBackendImport(LocalBackend<?> backend, BackendImportState progress) throws DirectoryException
  {
    // Prevent the processing of the backend finalisation event as the import will disable the attached backend
    ignoreBackendInitializationEvent = true;

    // FIXME setBackendEnabled should be part of TaskUtils ?
    progress.backendDisabled = true;
    TaskUtils.disableBackend(backend.getBackendID());

    // Acquire an exclusive lock for the backend.
    String lockFile = LockFileManager.getBackendLockFileName(backend);
    StringBuilder failureReason = new StringBuilder();
    if (! LockFileManager.acquireExclusiveLock(lockFile, failureReason))
    {
      LocalizableMessage message = ERR_INIT_CANNOT_LOCK_BACKEND.get(backend.getBackendID(), failureReason);
      logger.error(message);
      throw new DirectoryException(ResultCode.OTHER, message);
    }
    progress.lockHeld = true;
  }

  /**
   * This method triggers an import of the replicated data.
   *
   * @param input                The InputStream from which the data are read.
   * @throws DirectoryException  When needed.
   */
  @Override
  protected void importBackend(InputStream input) throws DirectoryException
  {
    importBackend(input, () -> { });
  }

  @Override
  protected void importBackend(InputStream input, ImportPreparation onPrepared) throws DirectoryException
  {
    LocalBackend<?> backend = getBackend();

    LDIFImportConfig importConfig = null;
    final BackendImportState progress = new BackendImportState();
    ImportExportContext ieCtx = getImportExportContext();
    try
    {
      /*
       * The replay of this domain is held off before the backend is taken away, the way
       * disable() holds it off before the backend is taken away for an import run on this
       * server: the flag keeps the attempts which have not started from starting, and the
       * wait is for the ones which had. What this road can not do is stop the session -
       * it is the session the entries are about to stream over, on this very thread.
       */
      importingData = true;
      boolean drained;
      try
      {
        drained = awaitReplayDrained(false) && state.suspendSaves(replayDrainTimeoutInMs);
      }
      catch (InterruptedException e)
      {
        Thread.currentThread().interrupt();
        drained = false;
      }
      if (!drained)
      {
        final LocalizableMessage reason = Thread.currentThread().isInterrupted()
            ? ERR_INIT_PREPARATION_INTERRUPTED.get(getBaseDN())
            : ERR_INIT_OPERATIONS_NOT_DRAINED.get(getBaseDN());
        logger.error(reason);
        ieCtx.failImportPreparation(new DirectoryException(ResultCode.UNAVAILABLE, reason));
        return;
      }
      onPrepared.reportReady();

      if (!backend.supports(BackendOperation.LDIF_IMPORT))
      {
        ieCtx.setExceptionIfNoneSet(new DirectoryException(OTHER,
            ERR_INIT_IMPORT_NOT_SUPPORTED.get(backend.getBackendID())));
        return;
      }

      importConfig = new LDIFImportConfig(input);
      importConfig.setIncludeBranches(newLinkedHashSet(getBaseDN()));
      // We should not validate schema for replication
      importConfig.setValidateSchema(false);
      // Allow fractional replication ldif import plugin to be called
      importConfig.setInvokeImportPlugins(true);
      // Reset the follow import flag and message before starting the import
      importErrorMessageId = -1;

      // TODO How to deal with rejected entries during the import
      File rejectsFile =
          getFileForPath("logs" + File.separator + "replInitRejectedEntries");
      importConfig.writeRejectedEntries(rejectsFile.getAbsolutePath(),
          ExistingFileBehavior.OVERWRITE);

      // Process import
      preBackendImport(backend, progress);
      progress.replacingData = true;
      backend.importLDIF(importConfig, getServerContext());
    }
    catch(Exception e)
    {
      if (e instanceof InterruptedException)
      {
        Thread.currentThread().interrupt();
      }
      ieCtx.setExceptionIfNoneSet(new DirectoryException(ResultCode.OTHER,
          ERR_INIT_IMPORT_FAILURE.get(stackTraceToSingleLineString(e))));
    }
    finally
    {
      if (progress.replacingData)
      {
        // No message of the replaced data may survive a failed cleanup or state reload.
        pendingChanges.forgetRecentChanges();
      }
      try
      {
        // Cleanup
        if (importConfig != null)
        {
          importConfig.close();
        }
        if (progress.backendDisabled)
        {
          closeBackendImport(backend, progress);
        }
        else
        {
          ignoreBackendInitializationEvent = false;
        }

        if (progress.replacingData)
        {
          loadDataState(true);
        }

        if (progress.replacingData && ieCtx.getException() != null)
        {
          // When an error occurred during an import, most of times
          // the generationId coming in the root entry of the imported data,
          // is not valid anymore (partial data in the backend).
          generationId = computeGenerationId();
          saveGenerationId(generationId, true);
        }
      }
      catch (Exception fe)
      {
        if (!progress.replacingData)
        {
          // Preparation changed no data: neither a refused disable nor a refused lock warrants
          // a process-lifetime quarantine. Report cleanup too, preserving the original failure.
          final LocalizableMessage reason = ERR_INIT_IMPORT_FAILURE.get(stackTraceToSingleLineString(fe));
          logger.error(reason);
          ieCtx.setExceptionIfNoneSet(new DirectoryException(ResultCode.OTHER, reason, fe));
          // A DN lookup could find the parent backend of a disabled nested suffix.
          if (!getServerContext().getBackendConfigManager().hasLocalBackend(backend.getBackendID()))
          {
            // The backend could not be enabled back. Keep the domain stopped until a later backend
            // enable reloads its state. This runs on the listener: it cannot join itself, nor take
            // serviceStateLock while a concurrent disable may hold it and wait for this listener.
            disabled = true;
            stopServiceAfterAbortedImport();
            remotePendingChanges.clear();
            // A backend enable between the availability check and the final flag clear is
            // deliberately ignored by the callback. Recheck it after import completion.
            backendAwaitingInitialization = backend.getBackendID();
            logger.error(ERR_INIT_DOMAIN_AWAITING_BACKEND, getBaseDN(), backend.getBackendID());
          }
        }
        else
        {
          // A successful import and a failed import both need trustworthy cleanup before reuse.
          // Preserve an earlier import error in the terminal reason, rather than hiding this failure.
          final LocalizableMessage reason = ERR_INIT_DOMAIN_STOPPED.get(getBaseDN(),
              ieCtx.getException() == null ? "" : ieCtx.getException().getLocalizedMessage(),
              stackTraceToSingleLineString(fe));
          failedImportCleanup = true;
          disabled = true;
          LocalBackend.quarantineWrites(getBaseDN(), reason);
          logger.error(reason);
          ieCtx.setException(new DirectoryException(ResultCode.OTHER, reason));
          stopServicePermanently();
        }
      }
      finally
      {
        /*
         * Once replacement has begun, the changes listed as pending must not outlive their data,
         * as they do not when the domain is disabled: a change given back while the import ran would stay
         * listed, uncommitted and owned by nobody, and a commit stops at the first
         * uncommitted change - the state would never move past it, and the replication
         * server does not send a change again which the state it is given covers. Nothing
         * listed a change meanwhile: the listener thread is the one running this import,
         * and the replay threads gave up every attempt while the flag was set. A replay thread
         * which reaches its give-up after this clear finds its change unlisted and
         * asks for nothing.
         */
        if (progress.replacingData)
        {
          remotePendingChanges.clear();
        }
        // The caller reconnects even after abandoning replacement, unless the service was stopped
        // above. That reconnect satisfies requests already made during the drain; if the backend
        // is unavailable, its later enable does so instead. A request made later is a new request.
        sessionRestarts.clear();
        consecutiveSessionRestarts.set(0);
        foldedReplayRetryWarnings.set(0);
        if (!failedImportCleanup)
        {
          state.resumeSaves();
        }
        importingData = false;
        // In particular, an enable refused during preparation must not suppress the later event
        // which restores a temporarily stopped domain. All import bookkeeping is settled first.
        ignoreBackendInitializationEvent = false;
      }
    }

    if (ieCtx.getException() != null)
    {
      throw ieCtx.getException();
    }
  }

  /** Tracks the resources actually acquired by this import, including failed preparation. */
  private static final class BackendImportState
  {
    private boolean backendDisabled;
    private boolean lockHeld;
    private boolean replacingData;
  }

  /**
   * Releases the import's lock and enables its backend.
   * @param backend the backend being imported
   * @param progress resources acquired by this import
   * @throws DirectoryException if the lock cannot be released or the backend cannot be enabled
   */
  private void closeBackendImport(LocalBackend<?> backend, BackendImportState progress) throws DirectoryException
  {
    String lockFile = LockFileManager.getBackendLockFileName(backend);
    StringBuilder failureReason = new StringBuilder();
    if (progress.lockHeld && !LockFileManager.releaseLock(lockFile, failureReason))
    {
      LocalizableMessage message =
          WARN_LDIFIMPORT_CANNOT_UNLOCK_BACKEND.get(backend.getBackendID(), failureReason);
      logger.warn(message);
      throw new DirectoryException(ResultCode.OTHER, message);
    }

    progress.lockHeld = false;
    TaskUtils.enableBackend(backend.getBackendID());
    progress.backendDisabled = false;
    ignoreBackendInitializationEvent = false;
  }

  /**
   * Retrieves a replication domain based on the baseDN.
   *
   * @param baseDN The baseDN of the domain to retrieve
   * @return The domain retrieved
   * @throws DirectoryException When an error occurred or no domain
   * match the provided baseDN.
   */
  public static LDAPReplicationDomain retrievesReplicationDomain(DN baseDN)
      throws DirectoryException
  {
    LDAPReplicationDomain replicationDomain = null;

    // Retrieves the domain
    for (SynchronizationProvider<?> provider :
      DirectoryServer.getSynchronizationProviders())
    {
      if (!(provider instanceof MultimasterReplication))
      {
        LocalizableMessage message = ERR_INVALID_PROVIDER.get();
        throw new DirectoryException(ResultCode.OTHER, message);
      }

      // From the domainDN retrieves the replication domain
      LDAPReplicationDomain domain =
        MultimasterReplication.findDomain(baseDN, null);
      if (domain == null)
      {
        break;
      }
      if (replicationDomain != null)
      {
        // Should never happen
        LocalizableMessage message = ERR_MULTIPLE_MATCHING_DOMAIN.get();
        throw new DirectoryException(ResultCode.OTHER, message);
      }
      replicationDomain = domain;
    }

    if (replicationDomain == null)
    {
      throw new DirectoryException(ResultCode.OTHER, ERR_NO_MATCHING_DOMAIN.get(baseDN));
    }
    return replicationDomain;
  }

  /**
   * Returns the backend associated to this domain.
   * @return The associated backend.
   */
  private LocalBackend<?> getBackend()
  {
    return getServerContext().getBackendConfigManager()
        .findLocalBackendForEntry(getBaseDN());
  }

  /*
   * <<Total Update
   */

  /**
   * Push the schema modifications contained in the given parameter as a
   * modification that would happen on a local server. The modifications are not
   * applied to the local schema backend and historical information is not
   * updated; but a CSN is generated and the ServerState associated to the
   * schema domain is updated.
   *
   * @param modifications
   *          The schema modifications to push
   */
  void synchronizeSchemaModifications(List<Modification> modifications)
  {
    ModifyOperation op = new ModifyOperationBasis(
        conn, nextOperationID(), nextMessageID(), null,
        DirectoryServer.getSchemaDN(), modifications);

    final Entry schema;
    try
    {
      schema = DirectoryServer.getEntry(DirectoryServer.getSchemaDN());
    }
    catch (DirectoryException e)
    {
      logger.traceException(e);
      logger.error(ERR_BACKEND_SEARCH_ENTRY.get(DirectoryServer.getSchemaDN().toString(),
              stackTraceToSingleLineString(e)));
      return;
    }

    LocalBackendModifyOperation localOp = new LocalBackendModifyOperation(op);
    CSN csn = generateCSN(localOp);
    OperationContext ctx = new ModifyContext(csn, getEntryUUID(schema));
    localOp.setAttachment(SYNCHROCONTEXT, ctx);
    localOp.setResultCode(ResultCode.SUCCESS);
    synchronize(localOp);
  }

  /**
   * Check if the provided configuration is acceptable for add.
   *
   * @param configuration The configuration to check.
   * @param unacceptableReasons When the configuration is not acceptable, this
   *                            table is use to return the reasons why this
   *                            configuration is not acceptable.
   *
   * @return true if the configuration is acceptable, false other wise.
   */
  static boolean isConfigurationAcceptable(ReplicationDomainCfg configuration,
      List<LocalizableMessage> unacceptableReasons)
  {
    // Check that there is not already a domain with the same DN
    final DN dn = configuration.getBaseDN();
    final LocalizableMessage failure = LocalBackend.getWriteFailure(dn);
    if (failure != null)
    {
      unacceptableReasons.add(failure);
      return false;
    }
    LDAPReplicationDomain domain = MultimasterReplication.findDomain(dn, null);
    if (domain != null && domain.getBaseDN().equals(dn))
    {
      unacceptableReasons.add(ERR_SYNC_INVALID_DN.get());
      return false;
    }

    // Check that the base DN is configured as a base-dn of the directory server
    if (getServerContext().getBackendConfigManager().findLocalBackendForEntry(dn) == null)
    {
      unacceptableReasons.add(ERR_UNKNOWN_DN.get(dn));
      return false;
    }

    // Check fractional configuration
    try
    {
      isFractionalConfigAcceptable(configuration);
    } catch (ConfigException e)
    {
      unacceptableReasons.add(e.getMessageObject());
      return false;
    }

    return true;
  }

  @Override
  public ConfigChangeResult applyConfigurationChange(
         ReplicationDomainCfg configuration)
  {
    final ConfigChangeResult ccr = new ConfigChangeResult();
    /*
     * The step which can fail comes first, so that none of the domain configuration is
     * published before it succeeded. It is not free of writes of its own: a domain
     * without an external changelog configuration is given the default entry here, and
     * that entry stays written whether or not the rest of this succeeds. Refusing a
     * change before anything at all is written is what isConfigurationChangeAcceptable()
     * is for, and it is where a change carrying an unreadable configuration is refused
     * for good - the modified entry is written to the server configuration between that
     * method and this one, and it is not rolled back when this one reports an error. What
     * this reads is read again under the lock, so that a change of that entry which lands
     * in between is applied rather than reverted by this snapshot of it.
     */
    try
    {
      createECLConfigurationEntryIfMissing(configuration);
      // Read once here so that a configuration which cannot be read fails before any of
      // this change is published, and once more under the lock so that what is applied is
      // not an outdated snapshot of it.
      requireECLConfiguration(configuration);
    }
    catch (Exception e)
    {
      ccr.setResultCode(ResultCode.OTHER);
      ccr.addMessage(configChangeFailed(configuration, e));
      return ccr;
    }

    /*
     * Each of these stops and starts the session when what it changes calls for it, and
     * the configuration they change is read as the session comes up: hold the lock the
     * replay thread restarting the session after a failed replay takes, so that none of
     * them is interleaved with a session it did not start itself.
     */
    synchronized (serviceStateLock)
    {
      // Whatever a restart was suppressed for before this change is none of its business.
      sessionRestartSuppressed = false;
      /*
       * Reported rather than thrown, all of it: this listener runs on an entry which is
       * already written, and an exception leaving it would abort the listeners after it
       * as well. What is applied when one of these fails stays applied - which is what
       * the framework says of a listener of an entry written before it runs.
       */
      try
      {
        this.config = configuration;
        changeConfig(configuration);

        // Read assured + fractional configuration and each time reconnect if needed. A
        // session which has an owner - the domain itself, or a total update into this
        // replica - gets none of those reconnections.
        final boolean allowReconnection = !sessionHasAnOwner();
        readAssuredConfig(configuration, allowReconnection);
        readFractionalConfig(configuration, allowReconnection);
        solveConflictFlag = isSolveConflict(configuration);

        /*
         * Applied last, and still under the lock: this one restarts the session as well
         * when the attributes published to the external changelog changed, and the
         * session it starts replays on everything set above. It is read again here, so
         * that a change of that entry which landed in between is applied rather than
         * reverted by an older snapshot of it.
         */
        ccr.aggregate(applyECLConfiguration(requireECLConfiguration(configuration)));
      }
      catch (Exception e)
      {
        ccr.setResultCode(ResultCode.OTHER);
        ccr.addMessage(configChangeFailed(configuration, e));
      }

      /*
       * Read here rather than reported by restartService() itself, which has no result to
       * report through and is called from the external changelog configuration above as
       * well: what a change needed a session for, and did not get, is one thing to the
       * administrator whichever step of it asked. Left out of the failure path on purpose
       * - a change which could not be applied has a reason of its own to carry, and the
       * session it did not restart is not what the administrator has to act on.
       */
      if (sessionRestartSuppressed && ccr.getResultCode() == ResultCode.SUCCESS)
      {
        ccr.setAdminActionRequired(true);
        ccr.addMessage(NOTE_REPLICATION_DOMAIN_SESSION_NOT_RESTARTED.get(getBaseDN()));
      }
    }

    return ccr;
  }

  /**
   * Whether this domain, rather than a configuration change, decides when its session
   * runs: it is shutting down, or it is disabled for the length of a total update.
   */
  private boolean ownsItsSession()
  {
    return shutdown.get() || disabled;
  }

  /**
   * Whether the session of this domain has an owner other than the thread which would
   * restart it - a replay thread after a failed replay, or a configuration change for what
   * it carries: the domain itself, when it is shutting down or disabled
   * ({@link #ownsItsSession()}), or a total update into this replica.
   * <p>
   * What this reads, {@link #restartSession(boolean)} claims: a total update the listener
   * thread is about to claim is not visible to a read, and the restart must not stop the
   * session such a total update reads (issue #1041). This is the early exit of the roads
   * which lead to that restart, and the answer for the ones which never restart anything.
   * <p>
   * The total update owns the session from the moment it is asked for, not from the
   * moment its entries stream: the {@code InitializeTargetMsg} which answers the request
   * arrives over that session, so a restart made while it is on its way loses it, and the
   * import which follows reads its entries over the same session - stopping it ends the
   * import on the entries which had arrived. The import starts the next session itself,
   * from the state it loaded.
   * <p>
   * A change released while the session has an owner is asked for again all the same - every
   * road which releases one asks, owner or not - and the request is what is left to the
   * owner: none of the roads runs the restart it asks for under an owner, since
   * {@link #restartSession(boolean)} refuses it and the request would be spent on the
   * refusal, and the state checkpointer holds every request for as long as the session has
   * an owner. Two owners forget the pending changes and the request with them, when the
   * ServerState they went with is replaced: {@link #disable()} and {@link #enable()}, and
   * the import at its end - the session started then asks for everything the state it
   * loaded does not cover. The third does not: a total update which is asked for and never
   * begins - the request refused, or given up as unanswered - replaces nothing, and the
   * request left standing under it is run by the checkpointer within its tick of the owner
   * letting go, which has the replication server send the change again with everything
   * after it. Left listed and asked for by nobody, the change would hold the ServerState
   * back for good on a domain which then goes quiet: a commit moves the state no further
   * than the oldest uncommitted change, so the state in memory, and the one persisted from
   * it, would stop at the change until the next failed replay of this domain restarted
   * the session (issue #1061).
   * <p>
   * A configuration change is refused while a total update runs - by the listener of the
   * domain entry and by the one of its external changelog entry - so what reaches the
   * domain all the same is a change accepted before the total update was asked for. The
   * restart it asks for is refused on this predicate too, and the session the import
   * starts when it ends reads the configuration stored meanwhile. Made through the server
   * configuration, that restart would not end: it waits for the listener thread, which is
   * the import, and the import waits for the lock of the configuration the change holds,
   * to enable the backend back once the stream it was reading ends.
   */
  private boolean sessionHasAnOwner()
  {
    return ownsItsSession() || importInProgress();
  }

  @Override
  protected void restartService()
  {
    synchronized (serviceStateLock)
    {
      if (sessionHasAnOwner())
      {
        /*
         * The domain is going away or is disabled: a restart here would bring a session,
         * and the listener thread which goes with it, back up on a domain whose
         * ServerState is gone from memory. The session started when the domain is enabled
         * again reads the configuration this restart was asked for.
         *
         * Or a total update into this replica is reading the session: the import streams
         * over it, on the listener thread a restart would stop and wait for. Stopped, the
         * broker ends the stream on the entries which had arrived; waited for, the listener
         * thread ends the import and enables the backend back through the server
         * configuration - whose lock a change made through it holds while it waits. The
         * import starts the next session itself when it ends, from the state it loaded,
         * and that session reads the configuration this restart was asked for.
         *
         * Recorded rather than passed over in silence: the configuration a restart was
         * asked for is stored, and it is the session which is not brought up on it, so a
         * change which reports plain success would have the administrator believe the
         * domain is running on it already. A domain disabled for a total update comes up
         * on it when the total update ends, and so does one being imported into; one which
         * stays disabled - enable() gives up when the data state it reads cannot be
         * loaded, and nothing calls it again - never does, and that is what the
         * administrator is told to act on.
         */
        onSessionRestartSuppressed();
        return;
      }
      super.restartService();
    }
  }

  /**
   * {@inheritDoc}
   * <p>
   * Every restart this domain leaves alone comes through here, whichever step of the
   * change asked for it: the broker properties which are renegotiated, the assured
   * configuration the replication server is told about as the session comes up, the
   * fractional configuration the session filters on, and the attributes the external
   * changelog publishes.
   */
  @Override
  protected void onSessionRestartSuppressed()
  {
    synchronized (serviceStateLock)
    {
      sessionRestartSuppressed = true;
    }
  }

  /**
   * What the administrator is told a configuration change failed with.
   * <p>
   * The reason a {@link ConfigException} carries is passed on as it is: it names the step
   * which raised it, the external changelog configuration this listener reads included.
   * Anything else comes out of applying the domain configuration - the broker, the
   * assured and the fractional configuration - and is reported as such rather than as a
   * failure of the external changelog, which most of what this listener does has nothing
   * to do with.
   */
  private LocalizableMessage configChangeFailed(ReplicationDomainCfg domCfg, Exception e)
  {
    if (e instanceof ConfigException)
    {
      return ((ConfigException) e).getMessageObject();
    }
    return ERR_REPLICATION_DOMAIN_CONFIG_CHANGE_FAILED.get(
        domCfg.getBaseDN(), stackTraceToSingleLineString(e));
  }

  @Override
  public boolean isConfigurationChangeAcceptable(
         ReplicationDomainCfg configuration, List<LocalizableMessage> unacceptableReasons)
  {
    /*
     * Check that a import/export is not in progress. The listener of the external
     * changelog entry of this domain refuses its change for the same reason: what either
     * change restarts the session for, an import into this replica is reading over that
     * session. One which starts between this check and the change being applied meets
     * the restart guard instead (see sessionHasAnOwner()).
     */
    if (ieRunning())
    {
      unacceptableReasons.add(
          NOTE_ERR_CANNOT_CHANGE_CONFIG_DURING_TOTAL_UPDATE.get());
      return false;
    }

    /*
     * Check the external changelog configuration can be read. This is the one thing
     * applying the change can fail on, and this is where refusing it means something: the
     * modified entry is written to the server configuration between this method and
     * applyConfigurationChange(), and it is not rolled back when the latter reports an
     * error. Refused here, the entry is never written at all.
     * <p>
     * A domain whose external changelog configuration cannot be read therefore refuses
     * every change of its own entry until that configuration is repaired. What repairs
     * it is a change of the "cn=external changelog" entry, or its removal, neither of
     * which comes through here.
     */
    try
    {
      readECLConfiguration(configuration);
    }
    catch (ConfigException e)
    {
      unacceptableReasons.add(e.getMessageObject());
      return false;
    }

    // Check fractional configuration
    try
    {
      isFractionalConfigAcceptable(configuration);
      return true;
    }
    catch (ConfigException e)
    {
      unacceptableReasons.add(e.getMessageObject());
      return false;
    }
  }

  @Override
  public Map<String, String> getAlerts()
  {
    Map<String, String> alerts = new LinkedHashMap<>();

    alerts.put(ALERT_TYPE_REPLICATION_UNRESOLVED_CONFLICT,
               ALERT_DESCRIPTION_REPLICATION_UNRESOLVED_CONFLICT);
    alerts.put(ALERT_TYPE_REPLICATION_UNREPLAYED_CHANGE,
               ALERT_DESCRIPTION_REPLICATION_UNREPLAYED_CHANGE);
    return alerts;
  }

  @Override
  public String getClassName()
  {
    return CLASS_NAME;
  }

  @Override
  public DN getComponentEntryDN()
  {
    return config.dn();
  }

  /** Starts the Replication Domain. */
  public void start()
  {
    // Create the ServerStateFlush thread
    flushThread.start();

    startListenService();
  }

  /** Remove the configuration of the external changelog from this domain configuration. */
  private void removeECLDomainCfg()
  {
    try
    {
      DN eclConfigEntryDN = eclConfigurationEntryDN(config);
      if (getServerContext().getConfigurationHandler().hasEntry(eclConfigEntryDN))
      {
        getServerContext().getConfigurationHandler().deleteEntry(eclConfigEntryDN);
      }
    }
    catch(Exception e)
    {
      logger.traceException(e);
      logger.error(ERR_CHECK_CREATE_REPL_BACKEND_FAILED, stackTraceToSingleLineString(e));
    }
  }

  /**
   * Reads the ECL configuration of the domain, changing nothing.
   * <p>
   * This is what {@link #isConfigurationChangeAcceptable} checks, so it leaves the server
   * configuration as it found it - the entry the domain is missing is created by
   * {@link #createECLConfigurationEntryIfMissing} once the change is accepted. It is read
   * off the provided configuration rather than off {@link #config}, which the caller of
   * the latter has not published yet.
   *
   * @param  domCfg       The provided configuration.
   * @return The ECL configuration, or {@code null} when the domain has none yet.
   * @throws ConfigException When it exists but could not be read.
   */
  private ExternalChangelogDomainCfg readECLConfiguration(ReplicationDomainCfg domCfg)
      throws ConfigException
  {
    try
    {
      return domCfg.getExternalChangelogDomain();
    }
    catch (Exception e)
    {
      if (!Boolean.TRUE.equals(hasECLConfigurationEntry(domCfg)))
      {
        /*
         * There is none to read - a default one is created when the change is applied -
         * or whether there is one could not be told, and a domain is not held back from
         * every change of its own by a failure which never reached its entry.
         */
        return null;
      }
      throw new ConfigException(NOTE_ERR_UNABLE_TO_ENABLE_ECL.get(
          "Replication Domain on " + domCfg.getBaseDN(), stackTraceToSingleLineString(e)), e);
    }
  }

  /** Reads the ECL configuration which must be there, as the caller has just created it. */
  private ExternalChangelogDomainCfg requireECLConfiguration(ReplicationDomainCfg domCfg)
      throws ConfigException
  {
    final ExternalChangelogDomainCfg eclDomCfg = readECLConfiguration(domCfg);
    if (eclDomCfg == null)
    {
      throw new ConfigException(NOTE_ERR_UNABLE_TO_ENABLE_ECL.get(
          "Replication Domain on " + domCfg.getBaseDN(),
          "its external changelog configuration is gone"));
    }
    return eclDomCfg;
  }

  private static DN eclConfigurationEntryDN(ReplicationDomainCfg domCfg)
  {
    return DN.valueOf("cn=external changelog," + domCfg.dn());
  }

  /** Whether the ECL configuration entry is there, or {@code null} when it cannot be told. */
  private Boolean hasECLConfigurationEntry(ReplicationDomainCfg domCfg)
  {
    try
    {
      final ConfigurationHandler configHandler = getServerContext().getConfigurationHandler();
      // There may not be any config entry related to this domain in some unit test cases
      return configHandler.hasEntry(domCfg.dn())
          && configHandler.hasEntry(eclConfigurationEntryDN(domCfg));
    }
    catch (Exception e)
    {
      logger.traceException(e);
      return null;
    }
  }

  /**
   * Creates the entry the ECL configuration of the domain is stored in, with its default
   * values, when the server configuration does not carry one yet.
   *
   * @param  domCfg       The provided configuration.
   * @throws ConfigException When an error occurred.
   */
  private void createECLConfigurationEntryIfMissing(ReplicationDomainCfg domCfg)
      throws ConfigException
  {
    if (readECLConfiguration(domCfg) != null)
    {
      return;
    }
    // create the ecl config if it does not exist
    try
    {
      DN configDn = domCfg.dn();
      ConfigurationHandler configHandler = getServerContext().getConfigurationHandler();
      // domain with no config entry only when running unit tests
      if (configHandler.hasEntry(configDn))
      {
        if (!configHandler.hasEntry(eclConfigurationEntryDN(domCfg)))
        {
          if (getBackend() == null)
          {
            // Read to tell a private backend from a public one just below.
            throw new ConfigException(ERR_SEARCHING_DOMAIN_BACKEND.get(domCfg.getBaseDN()));
          }
          // no entry exist yet for the ECL config for this domain
          // create it
          String ldif = makeLdif(
              "dn: cn=external changelog," + configDn,
              "objectClass: top",
              "objectClass: ds-cfg-external-changelog-domain",
              "cn: external changelog",
              "ds-cfg-enabled: " + !getBackend().isPrivateBackend());
          LDIFImportConfig ldifImportConfig = new LDIFImportConfig(
              new StringReader(ldif));
          // No need to validate schema in replication
          ldifImportConfig.setValidateSchema(false);
          try (LDIFReader reader = new LDIFReader(ldifImportConfig))
          {
            Entry eclEntry = reader.readEntry();
            configHandler.addEntry(Converters.from(eclEntry));
          }
        }
      }
    }
    catch (ConfigException e)
    {
      throw e;
    }
    catch (Exception e)
    {
      throw new ConfigException(NOTE_ERR_UNABLE_TO_ENABLE_ECL.get(
          "Replication Domain on " + domCfg.getBaseDN(), stackTraceToSingleLineString(e)), e);
    }
  }

  /**
   * Applies the provided ECL configuration to this domain.
   * <p>
   * This restarts the session when the attributes published to the external changelog
   * changed, so the configuration it is applied along must be in place already.
   *
   * @param eclDomCfg The ECL configuration read by {@link #requireECLConfiguration}.
   * @return What the ECL domain made of the change: it reports a change it cannot apply
   *         rather than throwing it.
   * @throws ConfigException When applying it failed, the session it restarts included.
   */
  private ConfigChangeResult applyECLConfiguration(ExternalChangelogDomainCfg eclDomCfg)
      throws ConfigException
  {
    try
    {
      if (eclDomain != null)
      {
        return eclDomain.applyConfigurationChange(eclDomCfg);
      }
      // Create the ECL domain object
      eclDomain = new ExternalChangelogDomain(this, eclDomCfg);
      return new ConfigChangeResult();
    }
    catch (Exception e)
    {
      throw new ConfigException(NOTE_ERR_UNABLE_TO_ENABLE_ECL.get(
          "Replication Domain on " + getBaseDN(), stackTraceToSingleLineString(e)), e);
    }
  }

  private static String makeLdif(String... lines)
  {
    final StringBuilder buffer = new StringBuilder();
    for (String line : lines) {
      buffer.append(line).append(EOL);
    }
    // Append an extra line so we can append LDIF Strings.
    buffer.append(EOL);
    return buffer.toString();
  }

  @Override
  public void sessionInitiated(ServerStatus initStatus, ServerState rsState)
  {
    // Check domain fractional configuration consistency with local
    // configuration variables
    forceBadDataSet = !isBackendFractionalConfigConsistent();

    super.sessionInitiated(initStatus, rsState);

    // Now for bad data set status if needed
    if (forceBadDataSet)
    {
      signalNewStatus(StatusMachineEvent.TO_BAD_GEN_ID_STATUS_EVENT);
      logger.info(NOTE_FRACTIONAL_BAD_DATA_SET_NEED_RESYNC, getBaseDN());
      return; // Do not send changes to the replication server
    }

    try
    {
      /*
       * We must not publish changes to a replicationServer that has
       * not seen all our previous changes because this could cause
       * some other ldap servers to miss those changes.
       * Check that the ReplicationServer has seen all our previous
       * changes.
       */
      CSN replServerMaxCSN = rsState.getCSN(getServerId());
      final CSN ourMaxCSN = state.getMaxCSN(getServerId());

      // we don't want to update from here (a DS) an empty RS because
      // normally the RS should have been updated by other RSes except for
      // very last changes lost if the local connection was broken
      // ... hence the RS we are connected to should not be empty
      // ... or if it is empty, it is due to a voluntary reset
      // and we don't want to update it with our changes that could be huge.
      final boolean replServerHoldsChanges = replServerMaxCSN != null && replServerMaxCSN.getSeqnum() != 0;
      if (replServerHoldsChanges
          && ourMaxCSN != null
          && !ourMaxCSN.isOlderThanOrEqualTo(replServerMaxCSN))
      {
        startMissingChangesPublisher(replServerMaxCSN, true);
      }
      else if (pendingChanges.isRecovering())
      {
        /*
         * A missing change publisher which failed - its broker reached no replication server, or
         * was stopped, or its search failed and it had the session started again - left the
         * pending changes in recovery, and no recovery of this session would end it, as this
         * replication server misses no change of this replica: the local changes would be
         * recorded in the state and published by nobody. A publisher is started all the same,
         * from what the replication server holds: it finds nothing to publish, or the changes
         * done since this check, and ends the recovery under the lock the local changes are
         * pushed under. The recovery is not ended here, as this runs under the lock of the
         * connect phase of the broker, which a change being pushed waits for holding the lock of
         * the pending changes.
         *
         * A publisher of the previous session which still runs is handed this start: it publishes
         * on this session from there, and ends the recovery then.
         */
        startMissingChangesPublisher(replServerHoldsChanges ? replServerMaxCSN
            : ourMaxCSN != null ? ourMaxCSN : new CSN(TimeThread.getTime(), 0, getServerId()), false);
      }
    } catch (Exception e)
    {
      logger.error(ERR_PUBLISHING_FAKE_OPS, getBaseDN(), stackTraceToSingleLineString(e));
    }
  }

  /** A shutdown still announcing this replica may drain the replacement within the broker stop deadline. */
  private boolean stopRecoveryForShutdown()
  {
    return shutdown.get() && !pendingChanges.isPublishingOffline();
  }

  /**
   * Has the changes of this replica which come after the provided CSN published on the session
   * which starts: starts the thread which publishes them, or hands the start over to the one which
   * runs, which then publishes on this session from there - a publisher which kept going from where
   * it had got to on the session before would leave the replication server of this one without the
   * changes it misses before that point, and it would take none of them once it had a later one.
   * <p>
   * Decided under the lock a recovery ends under, and its publisher leaves under: a publisher which
   * was about to end the recovery or to leave runs from this start instead.
   *
   * @param startCSN
   *          the newest change of this replica the replication server of the session holds, or the
   *          CSN after which a recovery left by an earlier session is to be ended
   * @param replServerMisses
   *          whether the replication server misses changes of this replica: the recovery starts,
   *          rather than only being ended if a failed publisher left one
   */
  private void startMissingChangesPublisher(CSN startCSN, boolean replServerMisses)
  {
    final RecoveryStart start = new RecoveryStart(startCSN, broker.getSession());
    synchronized (recoveryLock)
    {
      if (replServerMisses)
      {
        pendingChanges.setRecovering(true);
      }
      else if (!pendingChanges.isRecovering())
      {
        // The publisher of an earlier session ended it since it was checked.
        return;
      }
      broker.setRecoveryRequired(true);
      if (rsUpdater == null)
      {
        rsUpdater = new RSUpdater(start);
        rsUpdater.start();
      }
      else
      {
        rsUpdater.handOver(start);
      }
    }
  }

  /**
   * Build the list of changes that have been processed by this server after the
   * CSN given as a parameter and publish them using the given session.
   * <p>
   * The changes done before the recovery began are published from the messages the domain kept of its
   * last local changes, as they were done; the ones done before the first of those are rebuilt from
   * the historical information of their entries, in rounds, each one from where the round before it
   * stopped, up to there: each of them has its entry written by then, so the search of a round finds
   * it, or a later change of the same values, which supersedes it - and the replication server never
   * holds the change superseded (issue #1246). The local changes pushed since the recovery began
   * are kept by the pending changes, with their messages, and they are published next, in order. The
   * recovery ends with the round which publishes up to the last local change, no change having been
   * pushed meanwhile; once a round has caught up with the local changes and some were pushed while it
   * ran, the round after it holds them back, so that the recovery ends with it. The local changes
   * wait for as long as publishing the ones pushed during the round before takes, and for no search.
   * <p>
   * A recovery which kept too many of the local changes keeps none, and searches for them as well,
   * from where it has got to: a round then publishes up to the last change done when it began, or up
   * to the end of its search window, and a change done while it runs is left to the round after it.
   * The search may have missed it, and publishing a later change in its place would have the next
   * round search past it - while a replication server takes no change older than the newest one it
   * holds of this replica. Once such a round has caught up with the local changes and some were done
   * while it ran, the rounds after it hold them back up to the last one.
   * <p>
   * A round counts as published only what the broker did not refuse: when it refuses a change - it
   * reaches no replication server, its session is not the one the recovery publishes on anymore, or
   * it was stopped - the recovery fails, and the changes are left to the start the session which
   * replaced it hands over, or to the next session, which starts a publisher whether its
   * replication server misses changes of this replica or not, so that the recovery ends.
   * <p>
   * A round whose search does not go through publishes nothing, and the recovery fails with it: what
   * the search found may be some of the changes only, and a replication server which took them would
   * take none of the ones it missed, which are older. The caller has the session started again, for
   * the recovery of the next one to publish them.
   * <p>
   * The deletes kept aside are left where they are, the ones a round publishes included: the
   * replication server of a later session may miss them.
   *
   * @param startCSN
   *          The CSN where we need to start the search
   * @param session
   *          The broker to publish the changes with
   * @param recoverySession
   *          The session to publish the changes on: the broker refuses them for another one
   * @param publisher
   *          The missing change publisher which runs the recovery, which a session which starts
   *          meanwhile hands its start over to, or {@code null} if none does
   * @return {@code true} once the recovery is over, {@code false} if the broker refused a change, a
   *         session which started meanwhile handed its start over, or the domain was shut down
   * @throws Exception
   *           if the search of a round did not go through, or a round threw: the changes the round
   *           did not publish are left to the next recovery
   */
  private boolean buildAndPublishMissingChanges(CSN startCSN, ReplicationBroker session,
      Session recoverySession, RSUpdater publisher) throws Exception
  {
    final MissingChanges missingChanges = new MissingChanges(session, recoverySession, publisher);
    CSN currentStartCSN = startCSN;
    boolean holdBackLocalChanges = false;
    while (true)
    {
      if (stopRecoveryForShutdown() || missingChanges.startHandedOver())
      {
        return false;
      }
      final CSN fromCSN = currentStartCSN;
      final MissingChangesRound round = holdBackLocalChanges
          ? pendingChanges.holdBackLocalChangesWhile(() -> missingChanges.publishUntilCaughtUp(fromCSN))
          : missingChanges.publish(fromCSN, false);
      if (round == null || !round.succeeded)
      {
        return false;
      }
      if (round.endedRecovery)
      {
        return true;
      }
      holdBackLocalChanges = round.caughtUp;
      currentStartCSN = round.publishedUpTo;
    }
  }

  /**
   * Publishes the changes of this replica which come after the provided CSN, as
   * {@link #buildAndPublishMissingChanges(CSN, ReplicationBroker, Session, RSUpdater)} does, on the
   * session the provided broker publishes on, and with no missing change publisher a session could
   * hand a start over to.
   *
   * @param startCSN
   *          The CSN where we need to start the search
   * @param session
   *          The broker to publish the changes with
   * @return {@code true} once the recovery is over, {@code false} if the broker refused a change or
   *         the domain was shut down
   * @throws Exception
   *           if the search of a round did not go through, or a round threw
   */
  @VisibleForTesting
  boolean buildAndPublishMissingChanges(CSN startCSN, ReplicationBroker session) throws Exception
  {
    return buildAndPublishMissingChanges(startCSN, session, session.getSession(), null);
  }

  /** What one round of {@link LDAPReplicationDomain#buildAndPublishMissingChanges(CSN, ReplicationBroker)} did. */
  private static final class MissingChangesRound
  {
    /** Every change of this replica up to this CSN is published, or has nothing left to publish it from. */
    private final CSN publishedUpTo;
    /** Whether the round went as far as the last local change: neither its search window nor the search of the recovery ended before. */
    private final boolean caughtUp;
    /** Whether the broker refused none of the changes the round published: a failed search throws. */
    private final boolean succeeded;
    /** Whether the round ended the recovery: it caught up, and no change was done while it ran. */
    private final boolean endedRecovery;

    private MissingChangesRound(CSN publishedUpTo, boolean caughtUp, boolean succeeded,
        boolean endedRecovery)
    {
      this.publishedUpTo = publishedUpTo;
      this.caughtUp = caughtUp;
      this.succeeded = succeeded;
      this.endedRecovery = endedRecovery;
    }
  }

  /** One run of {@link LDAPReplicationDomain#buildAndPublishMissingChanges(CSN, ReplicationBroker, Session, RSUpdater)}. */
  private final class MissingChanges
  {
    private final ReplicationBroker recoveryBroker;
    private final Session recoverySession;
    private final RSUpdater publisher;
    /** Whether this run said it rebuilds changes from the historical information: it says so once. */
    private boolean rebuildingReported;

    private MissingChanges(ReplicationBroker recoveryBroker, Session recoverySession, RSUpdater publisher)
    {
      this.recoveryBroker = recoveryBroker;
      this.recoverySession = recoverySession;
      this.publisher = publisher;
    }

    /** Whether a session which started meanwhile handed its start over to the publisher of this run. */
    private boolean startHandedOver()
    {
      if (publisher == null)
      {
        return false;
      }
      synchronized (recoveryLock)
      {
        return publisher.hasAStartHandedOver();
      }
    }

    /**
     * Ends the recovery, under the lock a session starts one under, unless a session which started
     * meanwhile handed its start over: its replication server may miss changes this run published to
     * the one before, and the recovery goes on from that start.
     */
    private void endRecovery(Runnable recovered)
    {
      synchronized (recoveryLock)
      {
        if (publisher == null || !publisher.hasAStartHandedOver())
        {
          recovered.run();
          broker.setRecoveryRequired(false);
        }
      }
    }

    /**
     * Runs the rounds of a recovery which holds the local changes back, up to the last local change.
     * <p>
     * The changes done while the round before ran may go further than one search window: a round
     * which stopped at the end of its window and let the local changes go again would leave the next
     * one as far behind. Nothing is done while these rounds run, so the last of them ends the
     * recovery.
     *
     * @return the last round, or {@code null} if the domain was shut down meanwhile
     */
    private MissingChangesRound publishUntilCaughtUp(CSN fromCSN) throws Exception
    {
      MissingChangesRound round = publish(fromCSN, true);
      while (round != null && round.succeeded && !round.caughtUp)
      {
        if (stopRecoveryForShutdown())
        {
          return null;
        }
        round = publish(round.publishedUpTo, true);
      }
      return round;
    }

    /**
     * Runs one round: publishes the changes done before the recovery began which come after
     * {@code fromCSN} - see {@link #publishChangesDone(CSN, CSN)}; past them, the local changes the
     * recovery kept; or, if it kept too many to keep any, the changes done up to the last local change.
     *
     * @param heldBack
     *          whether the round runs while the local changes are held back
     * @return the round, or {@code null} if the domain was shut down meanwhile
     * @throws MissingChangesSearchFailedException
     *           if the search did not go through: the round published nothing
     */
    private MissingChangesRound publish(CSN fromCSN, boolean heldBack) throws Exception
    {
      if (importingData)
      {
        return refusedForTheImport(fromCSN);
      }
      final PendingChanges.KeptChanges keeping = pendingChanges.keptChanges();
      if (keeping == null)
      {
        return publishChangesDone(fromCSN, null);
      }
      if (keeping.searchUpTo != null && fromCSN.isOlderThan(keeping.searchUpTo))
      {
        return publishChangesDone(fromCSN, keeping.searchUpTo);
      }
      final List<LDAPUpdateMsg> kept = pendingChanges.keptChangesAfter(fromCSN);
      if (kept == null)
      {
        // It kept too many since.
        return publishChangesDone(fromCSN, null);
      }
      return publishKeptChanges(fromCSN, kept, heldBack);
    }

    /**
     * Runs a round which publishes the changes of this replica which come after {@code fromCSN}, up to
     * {@code upTo} - where the search of the recovery ends - or, if it is {@code null}, up to the last
     * local change: the messages the domain kept of them, as they were done, or - for the changes done
     * before the first of those - the changes rebuilt from the historical information, up to there.
     * <p>
     * Rebuilt, a change whose values a later one replaced is published as the later one, and the add of
     * an entry deleted since not at all, and the replication server of the session, which takes no change
     * older than the newest one it holds of this replica, never holds them (issue #1246). The domain says
     * so, once per run, in the first round which finds a change or a kept delete - see
     * {@link #publishMissingChanges(CSN, CSN)}: its replication server is further behind than the messages
     * it keeps go back.
     *
     * @return the round, or {@code null} if the domain was shut down meanwhile
     * @throws MissingChangesSearchFailedException
     *           if the search did not go through: the round published nothing
     */
    private MissingChangesRound publishChangesDone(CSN fromCSN, CSN upTo) throws Exception
    {
      final PendingChanges.RecentChanges recent = pendingChanges.recentChangesAfter(fromCSN, upTo);
      if (recent.messages != null)
      {
        return publishRecentChanges(fromCSN, recent, upTo == null);
      }
      // The messages kept go on from where the ones the domain kept begin, if they begin before the end.
      final CSN rebuiltUpTo = recent.keptAfter != null && (upTo == null || recent.keptAfter.isOlderThan(upTo))
          ? recent.keptAfter : upTo;
      return publishMissingChanges(fromCSN, rebuiltUpTo);
    }

    /**
     * Runs a round which publishes the messages the domain kept of its local changes after
     * {@code fromCSN}, in order and as they were done, up to the end the domain read them up to; a round
     * which went up to the last local change ends the recovery if no change was pushed since.
     *
     * @param reachesLastChange
     *          whether the messages go up to the last local change, rather than to where the search of
     *          the recovery ends
     * @return the round, or {@code null} if the domain was shut down meanwhile
     */
    private MissingChangesRound publishRecentChanges(CSN fromCSN, PendingChanges.RecentChanges recent,
        boolean reachesLastChange) throws Exception
    {
      for (LDAPUpdateMsg msg : recent.messages)
      {
        if (stopRecoveryForShutdown())
        {
          return null;
        }
        if (importingData)
        {
          return refusedForTheImport(fromCSN);
        }
        if (!recoveryBroker.publishRecovery(notAssured(msg), recoverySession))
        {
          return refused(fromCSN, msg.getCSN());
        }
        if (msg instanceof DeleteMsg)
        {
          deleteKeptAsidePublished(msg.getCSN());
        }
      }
      final CSN publishedUpTo = recent.upTo != null && recent.upTo.isNewerThan(fromCSN) ? recent.upTo : fromCSN;
      if (logger.isDebugEnabled())
      {
        logger.debug(LocalizableMessage.raw("publish loop of the recent changes >" + fromCSN
            + " published=" + recent.messages.size() + " upTo=" + publishedUpTo));
      }
      final boolean endedRecovery =
          reachesLastChange && !pendingChanges.recoveryUntil(publishedUpTo, this::endRecovery);
      return new MissingChangesRound(publishedUpTo, reachesLastChange, true, endedRecovery);
    }

    /**
     * Returns the message to publish for a local change the domain kept: itself, or - if it was
     * published assured - a copy which is not, as a recovery publishes the changes it rebuilds and the
     * ones it kept: an operation which still waits for the acknowledgement of one gets none, and times
     * out. The message kept was handed to the broker already, so it is not changed in its place: the
     * operation which published it may still wait for its acknowledgement.
     */
    private LDAPUpdateMsg notAssured(LDAPUpdateMsg msg) throws Exception
    {
      if (!msg.isAssured())
      {
        return msg;
      }
      final short version = ProtocolVersion.getCurrentVersion();
      final LDAPUpdateMsg copy = (LDAPUpdateMsg) ReplicationMsg.generateMsg(msg.getBytes(version), version);
      copy.setNotAssured();
      return copy;
    }

    /**
     * A total update replaces the data of this replica: what a recovery would publish meanwhile was
     * done on the data it replaces, and the changes it kept which the new data does not reflect are
     * dropped once the import is over. The round is refused, and the session started again after the
     * import has a recovery of its own, from the state the new data holds.
     */
    private MissingChangesRound refusedForTheImport(CSN fromCSN)
    {
      if (logger.isDebugEnabled())
      {
        logger.debug(LocalizableMessage.raw("publish loop from " + fromCSN
            + " stopped: a total update replaces the data of this replica"));
      }
      return new MissingChangesRound(fromCSN, false, false, false);
    }

    /**
     * Runs a round which publishes the changes of this replica which come after {@code fromCSN},
     * rebuilt from the historical information: up to {@code searchUpTo}, where the search of the
     * recovery ends, or - if it is {@code null} - up to the last change done when the round begins,
     * and in either case up to the end of the search window of the round if that comes first. A
     * round which went up to the last change done ends the recovery if no change was done since.
     *
     * @return the round, or {@code null} if the domain was shut down meanwhile
     * @throws MissingChangesSearchFailedException
     *           if the search did not go through: the round published nothing
     */
    private MissingChangesRound publishMissingChanges(CSN fromCSN, CSN searchUpTo) throws Exception
    {
      // Read before the search: every change up to it has its entry written, so the search sees it.
      final CSN lastChange = searchUpTo != null ? searchUpTo : getLastLocalChange();
      // We can't do the search in one go because we need to store the results
      // so that we are sure we send the operations in order and because the
      // list might be large.
      // So we search by interval of 10 seconds and store the results in a
      // list of the round so that they are sorted before sending them.
      // The greatest sequence number reads as the greatest both as a CSN and as the text the index
      // of the historical information compares, where 0xffffffff would read as -1 and as the
      // greatest: the changes of the last millisecond fell then out of this window and of the next.
      final CSN endCSN = new CSN(fromCSN.getTime() + 10000, Integer.MAX_VALUE, getServerId());
      final boolean reachesLastChange = lastChange == null || !lastChange.isNewerThan(endCSN);
      final CSN bound = !reachesLastChange ? endCSN : lastChange != null ? lastChange : fromCSN;
      // Where the search of the recovery ends, the local changes it kept come next: only a round which
      // went up to the last local change catches up with them.
      final boolean caughtUp = reachesLastChange && searchUpTo == null;

      final NavigableMap<CSN, FakeOperation> found = new TreeMap<>();
      final InternalSearchOperation op =
          searchForChangedEntries(getBaseDN(), fromCSN, endCSN, new ScanSearchListener(fromCSN, endCSN, found));
      final Consumer<InternalSearchOperation> searchHook = missingChangesSearchHook;
      if (searchHook != null)
      {
        searchHook.accept(op);
      }
      /*
       * A search which did not go through may have found some of the changes only, and a replication
       * server which took them would take none of the ones it missed, which are older: the round
       * publishes nothing. A search which found no base entry went through: the base entry of the
       * domain is gone, and no entry is left below it to hold a change, so the deletes kept aside are
       * all there is - and they go out as in any other round, or the deletes which removed the suffix
       * would wait for it to come back. The same result comes for a base DN with no backend - one an
       * import has taken away - and that search found nothing of what is there.
       */
      final ResultCode resultCode = op.getResultCode();
      if (!resultCode.equals(ResultCode.SUCCESS)
          && !(resultCode.equals(ResultCode.NO_SUCH_OBJECT) && baseEntryIsAbsentFromALiveBackend()))
      {
        throw new MissingChangesSearchFailedException(fromCSN, op);
      }

      /*
       * Publish what the search found and the deletes kept aside which come after fromCSN, up to the
       * bound, in order. The deletes stay kept aside, the ones before fromCSN as well: the replication
       * server of this session has them, but the one of a later session may not, and a delete has
       * nothing else to be published from.
       */
      final NavigableMap<CSN, FakeOperation> opsToSend = new TreeMap<>(found.headMap(bound, true));
      if (bound.isNewerThan(fromCSN))
      {
        synchronized (replayOperations)
        {
          opsToSend.putAll(replayOperations.subMap(fromCSN, false, bound, true));
        }
      }
      /*
       * A delete is published whole, but its entry may have held earlier changes which the search
       * cannot find. A value replaced by a later kept message may leave no trace here at all. An
       * empty window alone does not warrant a warning: after a restart it can precede the first
       * message kept without containing any change.
       */
      if (!rebuildingReported && !opsToSend.isEmpty())
      {
        rebuildingReported = true;
        logger.warn(WARN_LOCAL_CHANGES_REBUILT_FROM_HISTORICAL_INFORMATION, getBaseDN(), fromCSN, lastChange);
      }

      for (FakeOperation opToSend : opsToSend.values())
      {
        if (stopRecoveryForShutdown())
        {
          return null;
        }
        if (importingData)
        {
          return refusedForTheImport(fromCSN);
        }
        if (!recoveryBroker.publishRecovery(opToSend.generateMessage(), recoverySession))
        {
          return refused(fromCSN, opToSend.getCSN());
        }
        if (opToSend instanceof FakeDelOperation)
        {
          ((FakeDelOperation) opToSend).published();
        }
      }

      final CSN publishedUpTo = bound.isNewerThan(fromCSN) ? bound : fromCSN;
      if (logger.isDebugEnabled())
      {
        logger.debug(LocalizableMessage.raw("publish loop"
                + " >=" + fromCSN + " <=" + endCSN
                + " nentries=" + op.getEntriesSent()
                + " result=" + op.getResultCode()
                + " published=" + opsToSend.size()
                + " upTo=" + publishedUpTo));
      }
      final boolean endedRecovery = caughtUp && !pendingChanges.recoveryUntil(publishedUpTo, this::endRecovery);
      return new MissingChangesRound(publishedUpTo, caughtUp, true, endedRecovery);
    }

    /**
     * Runs a round which publishes the local changes the recovery kept after {@code fromCSN}, in
     * order, and ends the recovery if no change was pushed since it took them.
     *
     * @param heldBack
     *          whether the round runs while the local changes are held back
     * @return the round, or {@code null} if the domain was shut down meanwhile
     */
    private MissingChangesRound publishKeptChanges(CSN fromCSN, List<LDAPUpdateMsg> kept, boolean heldBack)
    {
      CSN publishedUpTo = fromCSN;
      for (LDAPUpdateMsg msg : kept)
      {
        if (stopRecoveryForShutdown())
        {
          return null;
        }
        if (importingData)
        {
          return refusedForTheImport(fromCSN);
        }
        if (!recoveryBroker.publishRecovery(msg, recoverySession))
        {
          return refused(fromCSN, msg.getCSN());
        }
        publishedUpTo = msg.getCSN();
        if (msg instanceof DeleteMsg)
        {
          deleteKeptAsidePublished(msg.getCSN());
        }
      }
      if (logger.isDebugEnabled())
      {
        logger.debug(LocalizableMessage.raw("publish loop of the kept changes >" + fromCSN
            + " published=" + kept.size() + " upTo=" + publishedUpTo));
      }
      final Consumer<Boolean> publishedHook = keptChangesPublishedHook;
      if (publishedHook != null)
      {
        publishedHook.accept(heldBack);
      }
      final boolean endedRecovery = !pendingChanges.recoveryUntil(publishedUpTo, this::endRecovery);
      if (!endedRecovery && heldBack && !startHandedOver())
      {
        /*
         * Nothing is pushed while the local changes are held back, so the changes kept reach the last
         * local change - unless one which should have been kept is not there. Rather than go round
         * for ever under the lock every local change waits for, the recovery keeps none from here on,
         * and searches for them in the historical information.
         */
        if (logger.isDebugEnabled())
        {
          logger.debug(LocalizableMessage.raw("the changes kept up to " + publishedUpTo
              + " do not reach the last local change: the recovery searches for the ones after them"));
        }
        pendingChanges.keepNoMoreChanges();
        return new MissingChangesRound(publishedUpTo, false, true, false);
      }
      return new MissingChangesRound(publishedUpTo, true, true, endedRecovery);
    }

    /**
     * The broker refused a change - it reaches no replication server, its session is not the one
     * of this run anymore, or it was stopped: the changes from it are left where they are, to the
     * start a session which replaced it hands over, or to the recovery of the next session.
     */
    private MissingChangesRound refused(CSN fromCSN, CSN csn)
    {
      if (logger.isDebugEnabled())
      {
        logger.debug(LocalizableMessage.raw("publish loop refused " + csn
            + ": the changes from it are left to the start a session hands over, or to the recovery of the next one"));
      }
      return new MissingChangesRound(fromCSN, false, false, false);
    }
  }

  /**
   * Thrown by a round of {@link LDAPReplicationDomain#buildAndPublishMissingChanges(CSN, ReplicationBroker)}
   * whose search did not go through.
   */
  private static final class MissingChangesSearchFailedException extends Exception
  {
    private static final long serialVersionUID = 1L;

    private MissingChangesSearchFailedException(CSN fromCSN, InternalSearchOperation search)
    {
      super("the search of the changes after " + fromCSN + " ended with "
          + search.getResultCode().getName() + " " + search.getErrorMessage());
    }
  }

  /**
   * Sets what {@link #buildAndPublishMissingChanges(CSN, ReplicationBroker)} runs after the search
   * of each of its rounds, before it chooses what the round publishes.
   * <p>
   * Only there for the tests which do local changes in that gap - the changes a round may publish
   * are bounded by what was done when its search began, and a change done in between is the one
   * a bound taken any later lets through without the search having found it - or which fail the
   * search, by setting its result code or by throwing.
   *
   * @param hook what to run there, handed the search of the round, or {@code null} to run nothing
   */
  @VisibleForTesting
  void setMissingChangesSearchHook(Consumer<InternalSearchOperation> hook)
  {
    missingChangesSearchHook = hook;
  }

  /**
   * Sets how many local deletes this domain keeps aside for its recoveries at most.
   *
   * @param maxDeletes
   *          how many local deletes are kept aside at most
   */
  @VisibleForTesting
  void setMaxDeletesKeptAside(int maxDeletes)
  {
    maxDeletesKeptAside = maxDeletes;
  }

  /**
   * Sets what the missing change publisher runs after each of its runs, before it takes the start a
   * session handed over or leaves.
   *
   * @param hook what to run there, or {@code null} to run nothing
   */
  @VisibleForTesting
  void setMissingChangesPublisherRunHook(Runnable hook)
  {
    missingChangesPublisherRunHook = hook;
  }

  /**
   * Sets what a round of a recovery which publishes the local changes the recovery kept runs once it
   * has published them, before it ends the recovery.
   *
   * @param hook what to run there, handed whether the round holds the local changes back, or
   *          {@code null} to run nothing
   */
  @VisibleForTesting
  void setKeptChangesPublishedHook(Consumer<Boolean> hook)
  {
    keptChangesPublishedHook = hook;
  }

  /**
   * Search for the changes that happened since fromCSN based on the historical
   * attribute. The only changes that will be send will be the one generated on
   * the serverId provided in fromCSN.
   *
   * @param baseDN
   *          the base DN
   * @param fromCSN
   *          The CSN from which we want the changes
   * @param lastCSN
   *          The max CSN that the search should return
   * @param resultListener
   *          The listener that will process the entries returned
   * @return the internal search operation
   * @throws Exception
   *           when raised.
   */
  private static InternalSearchOperation searchForChangedEntries(DN baseDN,
      CSN fromCSN, CSN lastCSN, InternalSearchListener resultListener)
      throws Exception
  {
    String maxValueForId;
    if (lastCSN == null)
    {
      final Integer serverId = fromCSN.getServerId();
      maxValueForId = "ffffffffffffffff" + String.format("%04x", serverId)
                      + "ffffffff";
    }
    else
    {
      maxValueForId = lastCSN.toString();
    }

    String filter =
        "(&(" + HISTORICAL_ATTRIBUTE_NAME + ">=dummy:" + fromCSN + ")" +
          "(" + HISTORICAL_ATTRIBUTE_NAME + "<=dummy:" + maxValueForId + "))";
    SearchRequest request = Requests.newSearchRequest(baseDN, SearchScope.WHOLE_SUBTREE, filter)
        .addAttribute(USER_AND_REPL_OPERATIONAL_ATTRS);
    return getRootConnection().processSearch(request, resultListener);
  }

  /**
   * Search for the changes that happened since fromCSN based on the historical
   * attribute. The only changes that will be send will be the one generated on
   * the serverId provided in fromCSN.
   *
   * @param baseDN
   *          the base DN
   * @param fromCSN
   *          The CSN from which we want the changes
   * @param resultListener
   *          that will process the entries returned.
   * @return the internal search operation
   * @throws Exception
   *           when raised.
   */
  static InternalSearchOperation searchForChangedEntries(DN baseDN,
      CSN fromCSN, InternalSearchListener resultListener) throws Exception
  {
    return searchForChangedEntries(baseDN, fromCSN, null, resultListener);
  }

  /**
   * This method should return the total number of objects in the
   * replicated domain.
   * This count will be used for reporting.
   *
   * @throws DirectoryException when needed.
   *
   * @return The number of objects in the replication domain.
   */
  @Override
  public long countEntries() throws DirectoryException
  {
    LocalBackend<?> backend = getBackend();
    if (!backend.supports(BackendOperation.LDIF_EXPORT))
    {
      LocalizableMessage msg = ERR_INIT_EXPORT_NOT_SUPPORTED.get(backend.getBackendID());
      logger.error(msg);
      throw new DirectoryException(ResultCode.OTHER, msg);
    }

    return backend.getNumberOfEntriesInBaseDN(getBaseDN());
  }

  @Override
  public boolean processUpdate(UpdateMsg updateMsg)
  {
    // Ignore message if fractional configuration is inconsistent and
    // we have been passed into bad data set status
    if (forceBadDataSet)
    {
      return false;
    }

    if (updateMsg instanceof LDAPUpdateMsg)
    {
      LDAPUpdateMsg msg = (LDAPUpdateMsg) updateMsg;

      final UpdateToReplay updateToReplay = new UpdateToReplay(msg, this);
      final RemotePendingChanges.Admission admission = remotePendingChanges.putRemoteUpdate(updateToReplay);
      if (admission == RemotePendingChanges.Admission.QUEUED_DUPLICATE)
      {
        // The queued copy completes the current session's delivery after replay, including
        // its error. An immediate completion here would grant extra credit and an early ack.
        incProcessedUpdates();
        return false;
      }
      if (admission == RemotePendingChanges.Admission.DUPLICATE)
      {
        /*
         * This change is already applied, owned by a replay thread, or committed
         * behind another pending change. Session failover can deliver any of these again
         * (OPENDJ-1115 and issue #1269).
         *
         * The accepted copy is the one which records the change in the ServerState once
         * it really has been replayed, if it has not already done so. Report this delivery
         * as done - the window and the ack are per delivery - but as handled
         * asynchronously, so that the listener does not push the CSN to the ServerState
         * over a change which is still being replayed or is failing (issue #889).
         *
         * A released change has neither an owner nor a queued delivery, so this is not
         * the path it takes: putRemoteUpdate() accepts its next delivery for replay.
         */
        if (logger.isTraceEnabled())
        {
          logger.trace(
                  "LDAPReplicationDomain.processUpdate: ignoring "
                  + "duplicate change %s", msg.getCSN());
        }
        processUpdateDone(msg, null);
        return false;
      }

      // Put update message into the replay queue
      // (block until some place in the queue is available)
      boolean queued = false;
      boolean handoffFailed = true;
      try
      {
        while (!isListenerShuttingDown())
        {
          // loop until we can offer to the queue or shutdown was initiated
          try
          {
            if (updateToReplayQueue.offer(updateToReplay, 1, TimeUnit.SECONDS))
            {
              queued = true;
              synchronized (updateToReplayQueue)
              {
                updateToReplayQueue.notifyAll();
              }
              break;
            }
          }
          catch (InterruptedException e)
          {
            // Thread interrupted: check for shutdown.
            Thread.currentThread().interrupt();
          }
        }
        handoffFailed = false;
      }
      finally
      {
        if (!queued)
        {
          // Cancel before comparing listener identity. If join completes, the next session
          // starts after this cancellation and can redeliver without an extra restart. If
          // join was interrupted, a newer session may already have refused the delivery.
          updateToReplay.cancel(false);
          if (handoffFailed || !isCurrentListenerThread())
          {
            requestSessionRestart();
          }
        }
      }

      return false;
    }

    // unknown message type, this should not happen, just ignore it.
    return true;
  }

  @Override
  public void addAdditionalMonitoring(MonitorData attributes)
  {
    attributes.add("pending-updates", pendingChanges.size());
    attributes.add("replayed-updates-ok", numReplayedPostOpCalled);
    attributes.add("replayed-updates-failed", numFailedReplayedUpdates);
    attributes.add("resolved-modify-conflicts", numResolvedModifyConflicts);
    attributes.add("resolved-naming-conflicts", numResolvedNamingConflicts);
    attributes.add("unresolved-naming-conflicts", numUnresolvedNamingConflicts);
    attributes.add("remote-pending-changes-size", remotePendingChanges.getQueueSize());
    attributes.add("dependent-changes-size", remotePendingChanges.getDependentChangesSize());
    attributes.add("changes-in-progress-size", remotePendingChanges.changesInProgressSize());
    attributes.add("changes-with-failed-replay", remotePendingChanges.getFailingChangesSize());
  }

  /**
   * Verifies that the given string represents a valid source
   * from which this server can be initialized.
   * @param sourceString The string representing the source
   * @return The source as a integer value
   * @throws DirectoryException if the string is not valid
   */
  public int decodeSource(String sourceString) throws DirectoryException
  {
    int source = 0;
    try
    {
      source = Integer.decode(sourceString);
      if (source >= -1 && source != getServerId())
      {
        // TODO Verifies serverID is in the domain
        // We should check here that this is a server implied
        // in the current domain.
        return source;
      }
    }
    catch (Exception e)
    {
      LocalizableMessage message = ERR_INVALID_IMPORT_SOURCE.get(
          getBaseDN(), getServerId(), sourceString, stackTraceToSingleLineString(e));
      throw new DirectoryException(ResultCode.OTHER, message, e);
    }

    LocalizableMessage message = ERR_INVALID_IMPORT_SOURCE.get(getBaseDN(), getServerId(), source, "");
    throw new DirectoryException(ResultCode.OTHER, message);
  }

  /**
   * Called by synchronize post op plugin in order to add the entry historical
   * attributes to the UpdateMsg.
   * @param msg an replication update message
   * @param op  the operation in progress
   */
  private void addEntryAttributesForCL(UpdateMsg msg,
      PostOperationOperation op)
  {
    if (op instanceof PostOperationDeleteOperation)
    {
      PostOperationDeleteOperation delOp = (PostOperationDeleteOperation) op;
      final Set<String> names = getEclIncludesForDeletes();
      Entry entry = delOp.getEntryToDelete();
      final DeleteMsg deleteMsg = (DeleteMsg) msg;
      deleteMsg.setEclIncludes(getIncludedAttributes(entry, names));

      // For delete only, add the Authorized DN since it's required in the
      // ECL entry but is not part of rest of the message.
      DN deleterDN = delOp.getAuthorizationDN();
      if (deleterDN != null)
      {
        deleteMsg.setInitiatorsName(deleterDN.toString());
      }
    }
    else if (op instanceof PostOperationModifyOperation)
    {
      PostOperationModifyOperation modOp = (PostOperationModifyOperation) op;
      Set<String> names = getEclIncludes();
      Entry entry = modOp.getCurrentEntry();
      ((ModifyMsg) msg).setEclIncludes(getIncludedAttributes(entry, names));
    }
    else if (op instanceof PostOperationModifyDNOperation)
    {
      PostOperationModifyDNOperation modDNOp =
        (PostOperationModifyDNOperation) op;
      Set<String> names = getEclIncludes();
      Entry entry = modDNOp.getOriginalEntry();
      ((ModifyDNMsg) msg).setEclIncludes(getIncludedAttributes(entry, names));
    }
    else if (op instanceof PostOperationAddOperation)
    {
      PostOperationAddOperation addOp = (PostOperationAddOperation) op;
      Set<String> names = getEclIncludes();
      Entry entry = addOp.getEntryToAdd();
      ((AddMsg) msg).setEclIncludes(getIncludedAttributes(entry, names));
    }
  }

  private Collection<Attribute> getIncludedAttributes(Entry entry,
      Set<String> names)
  {
    if (names.isEmpty())
    {
      // Fast-path.
      return Collections.emptySet();
    }
    else if (names.size() == 1 && names.contains("*"))
    {
      // Potential fast-path for delete operations.
      List<Attribute> attributes = new LinkedList<>();
      for (List<Attribute> attributeList : entry.getUserAttributes().values())
      {
        attributes.addAll(attributeList);
      }
      Attribute objectClassAttribute = entry.getObjectClassAttribute();
      if (objectClassAttribute != null)
      {
        attributes.add(objectClassAttribute);
      }
      return attributes;
    }
    else
    {
      // Expand @objectclass references in attribute list if needed.
      // We do this now in order to take into account dynamic schema changes.
      final Set<String> expandedNames = getExpandedNames(names);
      final Entry filteredEntry =
          entry.filterEntry(expandedNames, false, false, false);
      return collect(filteredEntry.getAllAttributes(), new ArrayList<Attribute>());
    }
  }

  private Set<String> getExpandedNames(Set<String> names)
  {
    // Only rebuild the attribute set if necessary.
    if (!needsExpanding(names))
    {
      return names;
    }

    final Set<String> expandedNames = new HashSet<>(names.size());
    for (String name : names)
    {
      if (name.startsWith("@"))
      {
        String ocName = name.substring(1);
        ObjectClass objectClass = getServerContext().getSchema().getObjectClass(ocName);
        if (!objectClass.isPlaceHolder())
        {
          for (AttributeType at : objectClass.getRequiredAttributes())
          {
            expandedNames.add(at.getNameOrOID());
          }
          for (AttributeType at : objectClass.getOptionalAttributes())
          {
            expandedNames.add(at.getNameOrOID());
          }
        }
      }
      else
      {
        expandedNames.add(name);
      }
    }
    return expandedNames;
  }

  private boolean needsExpanding(Set<String> names)
  {
    for (String name : names)
    {
      if (name.startsWith("@"))
      {
        return true;
      }
    }
    return false;
  }

  /**
   * Gets the fractional configuration of this domain.
   * @return The fractional configuration of this domain.
   */
  FractionalConfig getFractionalConfig()
  {
    return fractionalConfig;
  }

  /**
   * This bean is a utility class used for holding the parsing
   * result of a fractional configuration. It also contains some facility
   * methods like fractional configuration comparison...
   */
  static class FractionalConfig
  {
    /**
     * Tells if fractional replication is enabled or not (some fractional
     * constraints have been put in place). If this is true then
     * fractionalExclusive explains the configuration mode and either
     * fractionalSpecificClassesAttributes or fractionalAllClassesAttributes or
     * both should be filled with something.
     */
    private boolean fractional;

    /**
     * - If true, tells that the configured fractional replication is exclusive:
     * Every attributes contained in fractionalSpecificClassesAttributes and
     * fractionalAllClassesAttributes should be ignored when replaying operation
     * in local backend.
     * - If false, tells that the configured fractional replication is
     * inclusive:
     * Only attributes contained in fractionalSpecificClassesAttributes and
     * fractionalAllClassesAttributes should be taken into account in local
     * backend.
     */
    private boolean fractionalExclusive = true;

    /**
     * Used in fractional replication: holds attributes of a specific object class.
     * - key = object class (name or OID of the class)
     * - value = the attributes of that class that should be taken into account
     * (inclusive or exclusive fractional replication) (name or OID of the
     * attribute)
     * When an operation coming from the network is to be locally replayed, if
     * the concerned entry has an objectClass attribute equals to 'key':
     * - inclusive mode: only the attributes in 'value' will be added/deleted/modified
     * - exclusive mode: the attributes in 'value' will not be added/deleted/modified
     */
    private Map<String, Set<String>> fractionalSpecificClassesAttributes = new HashMap<>();

    /**
     * Used in fractional replication: holds attributes of any object class.
     * When an operation coming from the network is to be locally replayed:
     * - inclusive mode: only attributes of the matching entry not present in
     * fractionalAllClassesAttributes will be added/deleted/modified
     * - exclusive mode: attributes of the matching entry present in
     * fractionalAllClassesAttributes will not be added/deleted/modified
     * The attributes may be in human readable form of OID form.
     */
    private Set<String> fractionalAllClassesAttributes = new HashSet<>();

    /** Base DN the fractional configuration is for. */
    private final DN baseDN;

    /**
     * Constructs a new fractional configuration object.
     * @param baseDN The base DN the object is for.
     */
    private FractionalConfig(DN baseDN)
    {
      this.baseDN = baseDN;
    }

    /**
     * Getter for fractional.
     * @return True if the configuration has fractional enabled
     */
    boolean isFractional()
    {
      return fractional;
    }

    /**
     * Set the fractional parameter.
     * @param fractional The fractional parameter
     */
    private void setFractional(boolean fractional)
    {
      this.fractional = fractional;
    }

    /**
     * Getter for fractionalExclusive.
     * @return True if the configuration has fractional exclusive enabled
     */
    boolean isFractionalExclusive()
    {
      return fractionalExclusive;
    }

    /**
     * Set the fractionalExclusive parameter.
     * @param fractionalExclusive The fractionalExclusive parameter
     */
    private void setFractionalExclusive(boolean fractionalExclusive)
    {
      this.fractionalExclusive = fractionalExclusive;
    }

    /**
     * Getter for fractionalSpecificClassesAttributes attribute.
     * @return The fractionalSpecificClassesAttributes attribute.
     */
    Map<String, Set<String>> getFractionalSpecificClassesAttributes()
    {
      return fractionalSpecificClassesAttributes;
    }

    /**
     * Set the fractionalSpecificClassesAttributes parameter.
     * @param fractionalSpecificClassesAttributes The
     * fractionalSpecificClassesAttributes parameter to set.
     */
    private void setFractionalSpecificClassesAttributes(
        Map<String, Set<String>> fractionalSpecificClassesAttributes)
    {
      this.fractionalSpecificClassesAttributes =
        fractionalSpecificClassesAttributes;
    }

    /**
     * Getter for fractionalSpecificClassesAttributes attribute.
     * @return The fractionalSpecificClassesAttributes attribute.
     */
    Set<String> getFractionalAllClassesAttributes()
    {
      return fractionalAllClassesAttributes;
    }

    /**
     * Set the fractionalAllClassesAttributes parameter.
     * @param fractionalAllClassesAttributes The
     * fractionalSpecificClassesAttributes parameter to set.
     */
    private void setFractionalAllClassesAttributes(
        Set<String> fractionalAllClassesAttributes)
    {
      this.fractionalAllClassesAttributes = fractionalAllClassesAttributes;
    }

    /**
     * Getter for the base baseDN.
     * @return The baseDN attribute.
     */
    DN getBaseDn()
    {
      return baseDN;
    }

    /**
     * Extract the fractional configuration from the passed domain configuration
     * entry.
     * @param configuration The configuration object
     * @return The fractional replication configuration.
     * @throws ConfigException If an error occurred.
     */
    static FractionalConfig toFractionalConfig(
      ReplicationDomainCfg configuration) throws ConfigException
    {
      // Prepare fractional configuration variables to parse
      Iterator<String> exclIt = configuration.getFractionalExclude().iterator();
      Iterator<String> inclIt = configuration.getFractionalInclude().iterator();

      // Get potentially new fractional configuration
      Map<String, Set<String>> newFractionalSpecificClassesAttributes = new HashMap<>();
      Set<String> newFractionalAllClassesAttributes = new HashSet<>();

      int newFractionalMode = parseFractionalConfig(exclIt, inclIt,
        newFractionalSpecificClassesAttributes,
        newFractionalAllClassesAttributes);

      // Create matching parsed config object
      FractionalConfig result = new FractionalConfig(configuration.getBaseDN());
      switch (newFractionalMode)
      {
        case NOT_FRACTIONAL:
          result.setFractional(false);
          result.setFractionalExclusive(true);
          break;
        case EXCLUSIVE_FRACTIONAL:
        case INCLUSIVE_FRACTIONAL:
          result.setFractional(true);
          result.setFractionalExclusive(
              newFractionalMode == EXCLUSIVE_FRACTIONAL);
          break;
      }
      result.setFractionalSpecificClassesAttributes(
        newFractionalSpecificClassesAttributes);
      result.setFractionalAllClassesAttributes(
        newFractionalAllClassesAttributes);
      return result;
    }

    /**
     * Parses a fractional replication configuration, filling the empty passed
     * variables and returning the used fractional mode. The 2 passed variables
     * to fill should be initialized (not null) and empty.
     * @param exclIt The list of fractional exclude configuration values (may be
     *               null)
     * @param inclIt The list of fractional include configuration values (may be
     *               null)
     * @param fractionalSpecificClassesAttributes An empty map to be filled with
     *        what is read from the fractional configuration properties.
     * @param fractionalAllClassesAttributes An empty list to be filled with
     *        what is read from the fractional configuration properties.
     * @return the fractional mode deduced from the passed configuration:
     *         not fractional, exclusive fractional or inclusive fractional
     *         modes
     */
    private static int parseFractionalConfig(
      Iterator<?> exclIt, Iterator<?> inclIt,
      Map<String, Set<String>> fractionalSpecificClassesAttributes,
      Set<String> fractionalAllClassesAttributes) throws ConfigException
    {
      // Determine if fractional-exclude or fractional-include property is used:
      // only one of them is allowed
      int fractionalMode;
      Iterator<?> iterator;
      if (exclIt != null && exclIt.hasNext())
      {
        if (inclIt != null && inclIt.hasNext())
        {
          throw new ConfigException(
            NOTE_ERR_FRACTIONAL_CONFIG_BOTH_MODES.get());
        }

        fractionalMode = EXCLUSIVE_FRACTIONAL;
        iterator = exclIt;
      }
      else
      {
        if (inclIt != null && inclIt.hasNext())
        {
          fractionalMode = INCLUSIVE_FRACTIONAL;
          iterator = inclIt;
        }
        else
        {
          return NOT_FRACTIONAL;
        }
      }

      while (iterator.hasNext())
      {
        // Parse a value with the form class:attr1,attr2...
        // or *:attr1,attr2...
        String fractCfgStr = iterator.next().toString();
        StringTokenizer st = new StringTokenizer(fractCfgStr, ":");
        int nTokens = st.countTokens();
        if (nTokens < 2)
        {
          throw new ConfigException(NOTE_ERR_FRACTIONAL_CONFIG_WRONG_FORMAT.get(fractCfgStr));
        }
        // Get the class name
        String classNameLower = st.nextToken().toLowerCase();
        boolean allClasses = "*".equals(classNameLower);
        // Get the attributes
        String attributes = st.nextToken();
        st = new StringTokenizer(attributes, ",");
        while (st.hasMoreTokens())
        {
          String attrNameLower = st.nextToken().toLowerCase();
          // Store attribute in the appropriate variable
          if (allClasses)
          {
            fractionalAllClassesAttributes.add(attrNameLower);
          }
          else
          {
            Set<String> attrList = fractionalSpecificClassesAttributes.get(classNameLower);
            if (attrList == null)
            {
              attrList = new LinkedHashSet<>();
              fractionalSpecificClassesAttributes.put(classNameLower, attrList);
            }
            attrList.add(attrNameLower);
          }
        }
      }
      return fractionalMode;
    }

    /** Return type of the parseFractionalConfig method. */
    private static final int NOT_FRACTIONAL = 0;
    private static final int EXCLUSIVE_FRACTIONAL = 1;
    private static final int INCLUSIVE_FRACTIONAL = 2;

    /**
     * Get an integer representation of the domain fractional configuration.
     * @return An integer representation of the domain fractional configuration.
     */
    private int fractionalConfigToInt()
    {
      if (!fractional)
      {
        return NOT_FRACTIONAL;
      }
      else if (fractionalExclusive)
      {
        return EXCLUSIVE_FRACTIONAL;
      }
      return INCLUSIVE_FRACTIONAL;
    }

    /**
     * Compare 2 fractional replication configurations and returns true if they
     * are equivalent.
     * @param cfg1 First fractional configuration
     * @param cfg2 Second fractional configuration
     * @return True if both configurations are equivalent.
     * @throws ConfigException If some classes or attributes could not be
     * retrieved from the schema.
     */
    private static boolean isFractionalConfigEquivalent(FractionalConfig cfg1,
        FractionalConfig cfg2) throws ConfigException
    {
      // Compare base DNs just to be consistent
      if (!cfg1.getBaseDn().equals(cfg2.getBaseDn()))
      {
        return false;
      }

      // Compare modes
      if (cfg1.isFractional() != cfg2.isFractional()
          || cfg1.isFractionalExclusive() != cfg2.isFractionalExclusive())
      {
        return false;
      }

      // Compare all classes attributes
      Set<String> allClassesAttrs1 = cfg1.getFractionalAllClassesAttributes();
      Set<String> allClassesAttrs2 = cfg2.getFractionalAllClassesAttributes();
      if (!areAttributesEquivalent(allClassesAttrs1, allClassesAttrs2))
      {
        return false;
      }

      // Compare specific classes attributes
      Map<String, Set<String>> specificClassesAttrs1 =
          cfg1.getFractionalSpecificClassesAttributes();
      Map<String, Set<String>> specificClassesAttrs2 =
          cfg2.getFractionalSpecificClassesAttributes();
      if (specificClassesAttrs1.size() != specificClassesAttrs2.size())
      {
        return false;
      }

      /*
       * Check consistency of specific classes attributes
       *
       * For each class in specificClassesAttributes1, check that the attribute
       * list is equivalent to specificClassesAttributes2 attribute list
       */
      Schema schema = getServerContext().getSchema();
      for (Map.Entry<String, Set<String>> entry : specificClassesAttrs1.entrySet())
      {
        String className1 = entry.getKey();
        // Get class from specificClassesAttributes1
        ObjectClass objectClass1 = schema.getObjectClass(className1);
        if (objectClass1.isPlaceHolder())
        {
          throw new ConfigException(
            NOTE_ERR_FRACTIONAL_CONFIG_UNKNOWN_OBJECT_CLASS.get(className1));
        }

        // Look for matching one in specificClassesAttributes2
        boolean foundClass = false;
        for (Map.Entry<String, Set<String>> mapEntry : specificClassesAttrs2.entrySet())
        {
          String className2 = mapEntry.getKey();
          ObjectClass objectClass2 = schema.getObjectClass(className2);
          if (objectClass2.isPlaceHolder())
          {
            throw new ConfigException(
              NOTE_ERR_FRACTIONAL_CONFIG_UNKNOWN_OBJECT_CLASS.get(className2));
          }
          if (objectClass1.equals(objectClass2))
          {
            foundClass = true;
            // Now compare the 2 attribute lists
            Set<String> attributes1 = entry.getValue();
            Set<String> attributes2 = mapEntry.getValue();
            if (!areAttributesEquivalent(attributes1, attributes2))
            {
              return false;
            }
            break;
          }
        }
        // Found matching class ?
        if (!foundClass)
        {
          return false;
        }
      }

      return true;
    }
  }

  /**
   * Specifies whether this domain is enabled/disabled regarding the ECL.
   * @return enabled/disabled for the ECL.
   */
  boolean isECLEnabled()
  {
    return this.eclDomain.isEnabled();
  }

  /**
   * Return the minimum time (in ms) that the domain keeps the historical
   * information necessary to solve conflicts.
   *
   * @return the purge delay.
   */
  long getHistoricalPurgeDelay()
  {
    return config.getConflictsHistoricalPurgeDelay() * 60 * 1000;
  }

  /**
   * Check and purge the historical attribute on all eligible entries under this domain.
   *
   * The purging logic is the same applied to individual entries during modify operations. This
   * task may be useful in scenarios where a large number of changes are made as a one-off occurrence.
   * Running a purge-historical after the 'ds-cfg-conflicts-historical-purge-delay' period has elapsed
   * would clear out obsolete historical data from all the modified entries reducing the overall
   * database size.
   *
   * @param task
   *          the task raising this purge.
   * @param endDate
   *          the date to stop this task whether the job is done or not.
   * @throws DirectoryException
   *           when an exception happens.
   */
  public void purgeConflictsHistorical(PurgeConflictsHistoricalTask task,
      long endDate) throws DirectoryException
  {
    logger.trace("[PURGE] purgeConflictsHistorical "
         + "on domain: " + getBaseDN()
         + "endDate:" + new Date(endDate)
         + "lastCSNPurgedFromHist: "
         + lastCSNPurgedFromHist.toStringUI());


    // It would be nice to have an upper bound on this filter to eliminate results that don't have a purgeable
    // csn in them. However, historicalCsnOrderingMatch keys start with serverid rather than timestamp so this
    // isn't possible.
    String filter = "(" + HISTORICAL_ATTRIBUTE_NAME + ">=dummy:" + lastCSNPurgedFromHist + ")";

    int count = 0;
    boolean finished = false;
    ByteString pagingCookie = null;

    while(!finished)
    {
      if (task != null)
      {
        task.setProgressStats(lastCSNPurgedFromHist, count);
      }

      finished = true;


      SearchRequest request = Requests.newSearchRequest(getBaseDN(), SearchScope.WHOLE_SUBTREE, filter)
          .addAttribute(USER_AND_REPL_OPERATIONAL_ATTRS)
          .addControl(new PagedResultsControl(false, ConfigConstants.DEFAULT_SIZE_LIMIT, pagingCookie))
          .setSizeLimit(ConfigConstants.DEFAULT_SIZE_LIMIT + 1);

      InternalSearchOperation searchOp = conn.processSearch(request);

      for (Control c : searchOp.getResponseControls())
      {
        if (c.getOID().equals(OID_PAGED_RESULTS_CONTROL))
        {
          ByteString newPagingCookie = ((PagedResultsControl)c).getCookie();

          if( newPagingCookie != null &&
              newPagingCookie.length() > 0 &&
              !newPagingCookie.equals(pagingCookie))
          {
            pagingCookie = newPagingCookie;
            finished = false;
          }
        }
      }

      for (SearchResultEntry entry : searchOp.getSearchEntries())
      {
        long maxTimeToRun = endDate - TimeThread.getTime();
        if (maxTimeToRun < 0) {
          throw new DirectoryException(ResultCode.ADMIN_LIMIT_EXCEEDED,
              LocalizableMessage.raw(" end date reached"));
        }

        EntryHistorical entryHist = EntryHistorical.newInstanceFromEntry(entry);

        CSN latestOldCSN = entryHist.getOldestCSN();
        entryHist.setPurgeDelay(getHistoricalPurgeDelay());
        Attribute attr = entryHist.encodeAndPurge();

        if(entryHist.getLastPurgedValuesCount() > 0)
        {
          lastCSNPurgedFromHist = latestOldCSN;
          List<Modification> mods = newArrayList(new Modification(ModificationType.REPLACE, attr));
          count += entryHist.getLastPurgedValuesCount();
          ModifyOperation newOp = new ModifyOperationBasis(
              conn, nextOperationID(), nextMessageID(), new ArrayList<Control>(0),
              entry.getName(), mods);
          runAsSynchronizedOperation(newOp);

          if (newOp.getResultCode() != ResultCode.SUCCESS)
          {
            // Log information for the repair tool.
            logger.error(ERR_CANNOT_ADD_CONFLICT_ATTRIBUTE, newOp, newOp.getResultCode());
          }
          else if (task != null)
          {
            task.setProgressStats(lastCSNPurgedFromHist, count);
          }
        }
      }
    }
    // If a full sweep was completed, the lastCSNPurgedFromHist must be reset so that the next
    // run-through starts from the beginning. Otherwise, subsequent runs of the task would only
    // pick up purgeable changes for the last server id.
    lastCSNPurgedFromHist = new CSN(0,0,0);
  }
}
