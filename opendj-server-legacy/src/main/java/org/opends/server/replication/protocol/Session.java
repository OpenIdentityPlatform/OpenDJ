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
 * Copyright 2006-2009 Sun Microsystems, Inc.
 * Portions Copyright 2011-2016 ForgeRock AS.
 * Portions Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.replication.protocol;

import static org.opends.server.util.StaticUtils.*;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.DataFormatException;

import javax.net.ssl.SSLSocket;

import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.i18n.slf4j.LocalizedLogger;
import org.forgerock.util.annotations.VisibleForTesting;
import org.opends.server.api.DirectoryThread;
import org.opends.server.types.HostPort;
import org.opends.server.util.StaticUtils;

/**
 * This class defines a replication session using TLS.
 */
public final class Session extends DirectoryThread implements Closeable
{
  private static final LocalizedLogger logger = LocalizedLogger.getLoggerForThisClass();

  /**
   * How long a close spends sending what the publisher thread left queued in {@code sendQueue},
   * in milliseconds.
   * <p>
   * The same 5 s as {@code DSRSShutdownSync.REPLICA_OFFLINE_GRACE_PERIOD}, which is how long a
   * shutdown is already willing to wait for one of these messages - the announcement that a
   * replica went offline - to be forwarded. A close has no reason to wait longer for it than the
   * shutdown which is waiting on the close. It is a budget per close, though, not per shutdown:
   * a shutdown closes its sessions one after another, so it can pay this once for each peer which
   * is alive and not reading.
   */
  private static final long DRAIN_BUDGET_MS = 5000;

  private final Socket plainSocket;
  private final SSLSocket secureSocket;
  private final InputStream plainInput;
  private final OutputStream plainOutput;
  private final byte[] rcvLengthBuf = new byte[8];
  private final String readableRemoteAddress;
  private final HostPort remoteAddress;
  private final HostPort localUrl;

  /** The time the last message published to this session. */
  private volatile long lastPublishTime;
  /** The time the last message was received on this session. */
  private volatile long lastReceiveTime;

  /**
   * Close and error guarded by stateLock: use a different lock to publish since
   * publishing can block, and we don't want to block while closing failed
   * connections.
   */
  private final Object stateLock = new Object();
  private volatile boolean closeInitiated;
  /** A planned switch can leave the socket open for reads after its last write. */
  private volatile boolean closingForSwitch;
  private volatile ShutdownExchange shutdownExchange;
  /** A peer RS has sent its final frame. */
  private volatile boolean peerStopReceived;
  /** Set under publishLock before the switch writes its final frames. */
  private volatile boolean switchWritesEnded;
  private volatile boolean socketCloseRequested;
  private volatile boolean acceptingPublications = true;
  private Throwable sessionError;

  private static final class ShutdownExchange
  {
    private final CompletableFuture<Void> finalWrite = new CompletableFuture<>();
    private final CountDownLatch closed = new CountDownLatch(1);
    private volatile boolean stopSent;
  }

  /**
   * Publish guarded by publishLock: use a full lock here so that we can
   * optionally publish StopMsg during close.
   */
  private final Lock publishLock = new ReentrantLock();

  /**
   * These do not need synchronization because they are only modified during the
   * initial single threaded handshake.
   */
  private short protocolVersion = ProtocolVersion.getCurrentVersion();
  /** Initially encrypted. */
  private boolean isEncrypted = true;

  /**
   * Use a buffered input stream to avoid too many system calls.
   */
  private BufferedInputStream input;

  /**
   * Use a buffered output stream in order to combine message length and content
   * into a single TCP packet if possible.
   */
  private BufferedOutputStream output;

  /** A message queued for the thread of this session, and what to run once it is written. */
  private static final class Outgoing
  {
    private final byte[] buffer;
    private final Runnable whenWritten;

    private Outgoing(byte[] buffer, Runnable whenWritten)
    {
      this.buffer = buffer;
      this.whenWritten = whenWritten;
    }
  }

  private final LinkedBlockingQueue<Outgoing> sendQueue = new LinkedBlockingQueue<>(4000);
  private AtomicBoolean isRunning = new AtomicBoolean(false);
  /**
   * What {@link #publish(ReplicationMsg, Runnable)} runs between its check that no close has
   * begun and the offer of the message to {@code sendQueue}, or null. Only the tests set it - see
   * {@link #beforeQueueing(Runnable)}.
   */
  private volatile Runnable beforeQueueing;
  private final CountDownLatch latch = new CountDownLatch(1);

  /**
   * How many buffers the publisher thread took off {@code sendQueue} and failed to write. After a
   * failed write that thread goes on taking the queue until the session is closed, and every
   * write after the first fails as well, so these are messages the peer was not told about just
   * as much as what is still queued - see {@link #close()}.
   */
  private final AtomicInteger publisherFailedWrites = new AtomicInteger();

  /**
   * Creates a new Session.
   *
   * @param socket
   *          The regular Socket on which the SocketSession will be based.
   * @param secureSocket
   *          The secure Socket on which the SocketSession will be based.
   * @throws IOException
   *           When an IException happens on the socket.
   */
  public Session(final Socket socket,
                 final SSLSocket secureSocket) throws IOException
  {
    super("Replication Session from "+ socket.getLocalSocketAddress() +
        " to " + socket.getRemoteSocketAddress());
    if (logger.isTraceEnabled())
    {
      logger.trace(
          "Creating Session from %s to %s in %s",
          socket.getLocalSocketAddress(),
          socket.getRemoteSocketAddress(),
          stackTraceToSingleLineString(new Exception()));
    }

    this.plainSocket = socket;
    this.secureSocket = secureSocket;
    this.plainInput = plainSocket.getInputStream();
    this.plainOutput = plainSocket.getOutputStream();
    this.input = new BufferedInputStream(secureSocket.getInputStream());
    this.output = new BufferedOutputStream(secureSocket.getOutputStream());
    this.readableRemoteAddress = plainSocket.getRemoteSocketAddress().toString();
    this.remoteAddress = new HostPort(plainSocket.getInetAddress().getHostAddress(), plainSocket.getPort());
    this.localUrl = new HostPort(plainSocket.getLocalAddress().getHostName(), plainSocket.getLocalPort());
  }



  /**
   * This method is called when the session with the remote must be closed.
   * This object won't be used anymore after this method is called.
   * <p>
   * A message which was published on this session but which its publisher thread had not sent yet
   * is sent here rather than dropped, within the budget of {@link #DRAIN_BUDGET_MS}, and its
   * callback runs here once it is written. See {@link #sendWhatThePublisherLeftQueued()}. What the
   * close gives up on is not written, and the callbacks of those messages never run - see
   * {@link #publish(ReplicationMsg, Runnable)}.
   */
  @Override
  public void close()
  {
    close(false, null, false);
  }

  /**
   * A planned switch allows time for the stop exchange and for the peer's queue to drain.
   *
   * @param connectionTimeoutMillis the configured connection timeout
   * @return the maximum time to wait for the old session to finish
   */
  public static long plannedSwitchTimeoutMillis(int connectionTimeoutMillis)
  {
    final long timeout = connectionTimeoutMillis > 0 ? connectionTimeoutMillis : DRAIN_BUDGET_MS;
    return 2 * timeout + DRAIN_BUDGET_MS;
  }

  /**
   * Stops admitting ordinary publications before scheduling the final write. The broker
   * stays on the receiver and closes this session on the peer's reply or aborts
   * it at its deadline.
   *
   * @param sender executor for the remaining writes and the StopMsg
   * @return whether the session entered the switch
   */
  public boolean closeForSwitch(Executor sender)
  {
    return beginStopExchange(sender, true);
  }

  /**
   * Sends the final frames of an established session while its reader remains active.
   * A shutdown can take over an exchange already started by a planned switch.
   *
   * @param sender runs the final writes without blocking the reader or the shutdown thread
   * @return whether the shutdown owns the exchange
   */
  public boolean closeForShutdown(Executor sender)
  {
    return beginStopExchange(sender, false);
  }

  private boolean beginStopExchange(Executor sender, boolean forSwitch)
  {
    final ShutdownExchange exchange;
    synchronized (stateLock)
    {
      if (!forSwitch && closingForSwitch && !socketCloseRequested && !peerStopReceived)
      {
        // The outstanding final write and reply still belong to this session.
        closingForSwitch = false;
        return true;
      }
      if (closeInitiated || peerStopReceived)
      {
        return false;
      }
      exchange = new ShutdownExchange();
      closingForSwitch = forSwitch;
      shutdownExchange = exchange;
      closeInitiated = true;
    }
    sender.execute(() -> {
      try
      {
        finishClose(true);
      }
      finally
      {
        exchange.finalWrite.complete(null);
      }
    });
    return true;
  }

  /** Returns whether shutdown or a restart owns the stop exchange for this session. */
  public boolean isClosingForShutdown()
  {
    return shutdownExchange != null && !closingForSwitch;
  }

  /**
   * Records the peer's final frame. The reader waits for the local final write
   * before closing the socket during a stop exchange.
   */
  public void replicationPeerStopped()
  {
    final ShutdownExchange exchange;
    synchronized (stateLock)
    {
      peerStopReceived = true;
      exchange = shutdownExchange;
    }
    if (exchange != null)
    {
      exchange.finalWrite.join();
    }
  }

  /**
   * Waits for the reader to close this session after the stop exchange and aborts
   * a blocked read or write when the replication server's shared deadline expires.
   *
   * @param deadline absolute deadline in the clock of {@link System#nanoTime()}
   */
  public void awaitShutdownExchange(long deadline)
  {
    final ShutdownExchange exchange = shutdownExchange;
    try
    {
      if (!exchange.closed.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS))
      {
        abort(new SocketTimeoutException("Timed out during replication shutdown"));
      }
    }
    catch (InterruptedException e)
    {
      abort(new IOException("Interrupted during replication shutdown", e));
      Thread.currentThread().interrupt();
    }
    if (!exchange.stopSent || !peerStopReceived)
    {
      final Throwable cause;
      synchronized (stateLock)
      {
        cause = sessionError;
      }
      logger.warn(LocalizableMessage.raw(
          "%s did not complete the StopMsg exchange during shutdown (sent: %s, received: %s): %s",
          getName(), exchange.stopSent, peerStopReceived, cause == null ? "peer closed the session" : cause));
    }
  }

  /** Returns whether ordinary publication has ended for a planned switch. */
  public boolean isClosingForSwitch()
  {
    return closingForSwitch;
  }

  /** Returns whether the local side requested closing the socket, including an abort. */
  public boolean isSocketCloseRequested()
  {
    return socketCloseRequested;
  }

  /** Stops admitting frames before a directory server handler takes the domain lock to unregister. */
  public void stopAcceptingPublications()
  {
    synchronized (stateLock)
    {
      acceptingPublications = false;
    }
  }

  /**
   * @param abort whether to close the sockets before waiting for any writer
   * @param cause the session failure, if any
   * @param heartbeatExpired whether a planned switch can take ownership of the timeout
   * @return whether the close was accepted
   */
  private boolean close(final boolean abort, final IOException cause, final boolean heartbeatExpired)
  {
    final boolean closing;
    synchronized (stateLock)
    {
      if (heartbeatExpired && (closingForSwitch || isClosingForShutdown()))
      {
        return false;
      }
      if (cause != null && sessionError == null)
      {
        sessionError = cause;
      }
      socketCloseRequested = true;
      closing = closeInitiated;
      closeInitiated = true;
    }
    if (abort || closing && (closingForSwitch || isClosingForShutdown()))
    {
      closeSockets();
    }
    if (!closing)
    {
      finishClose(false);
    }
    return true;
  }

  private void closeSockets()
  {
    StaticUtils.close(plainSocket, secureSocket);
    final ShutdownExchange exchange = shutdownExchange;
    if (exchange != null)
    {
      exchange.finalWrite.complete(null);
      exchange.closed.countDown();
    }
  }

  private void finishClose(final boolean awaitReply)
  {
    Throwable localSessionError;

    try {
      interrupt();
      join();
    }
    catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }

    /*
     * Re-read the error rather than answer with the snapshot taken before the join: a publisher
     * whose send() failed while this thread was joining it recorded the error there, and what
     * follows - the drain and the StopMsg - is what must not be written to a socket which has
     * already failed. Reading it before the join left both writing to one, the drain naming its
     * own failure rather than the one the publisher had recorded.
     */
    synchronized (stateLock)
    {
      localSessionError = sessionError;
    }

    // Perform close outside of critical section.
    if (logger.isTraceEnabled())
    {
      if (localSessionError == null)
      {
        logger.trace(
            "Closing Session from %s to %s in %s",
            plainSocket.getLocalSocketAddress(),
            plainSocket.getRemoteSocketAddress(),
            stackTraceToSingleLineString(new Exception()));
      }
      else
      {
        logger.traceException(localSessionError,
            "Aborting Session from %s to %s in %s due to the following error",
            plainSocket.getLocalSocketAddress(),
            plainSocket.getRemoteSocketAddress(),
            stackTraceToSingleLineString(new Exception()));
      }
    }

    if (localSessionError != null)
    {
      /*
       * Nothing more is written to a session which already failed, neither what the publisher left
       * queued nor the StopMsg: writing more to it cannot work. What it gives up on is still
       * reported: what is left in the queue, and what the publisher took off it and failed to
       * write - the write which failed first, and every one it went on failing until this close
       * stopped it, which the join above makes complete. It is done without taking publishLock,
       * so that a thread blocked in a write of this socket is released by the close of the
       * sockets below rather than waited for.
       */
      isRunning.set(false);
      final int notSent = publisherFailedWrites.get() + takeWhatIsLeftQueued();
      if (notSent > 0)
      {
        reportQueueNotSent(notSent, "the session had already failed: " + localSessionError);
      }
      closeSockets();
      return;
    }

    /*
     * The publisher thread has stopped and what it had not sent is still in the queue. Send it,
     * rather than let the close drop it: nothing publishes these again, and the StopMsg which
     * follows leaves the peer reading an orderly close with no sign that anything was missing.
     *
     * This thread is not the only one which can write the socket here - a ServerWriter or a
     * HeartbeatThread outlives this close. It is this thread, not run(), which takes the session
     * off the queueing branch of publish(), and it does so under publishLock and keeps the lock
     * across the queue and the StopMsg: until then a publish() concurrent with the close takes
     * the queueing branch, and from then on it takes the synchronous branch and waits for the
     * lock. Either way nothing newer is written between two of the drained messages - see
     * sendWhatThePublisherLeftQueued() below.
     */
    publishLock.lock();
    try
    {
      switchWritesEnded = awaitReply;
      isRunning.set(false);
      sendWhatThePublisherLeftQueued();

      /*
       * Re-read again: a write of the drain which failed recorded its error, and the StopMsg must
       * not be written to a socket which has already failed either.
       */
      synchronized (stateLock)
      {
        localSessionError = sessionError;
      }

      // V4 protocol introduces a StopMsg to properly end communications.
      if (localSessionError == null
          && protocolVersion >= ProtocolVersion.REPLICATION_PROTOCOL_V4)
      {
        try
        {
          send(new StopMsg().getBytes(protocolVersion));
          if (awaitReply)
          {
            final ShutdownExchange exchange = shutdownExchange;
            if (exchange != null)
            {
              exchange.stopSent = true;
            }
            return;
          }
        }
        catch (final IOException ignored)
        {
          // Ignore errors on close.
        }
      }
    }
    finally
    {
      publishLock.unlock();
    }

    closeSockets();
  }

  /**
   * Closes this session at once, as a session which failed with the error provided: nothing more
   * is written to it - neither what its publisher thread left queued nor the StopMsg - and a write
   * blocked in its socket, because the peer reads nothing, fails rather than holds the close.
   * <p>
   * {@link #close()} of a session with no error takes {@code publishLock} before it closes the
   * sockets, and a write blocked in the socket holds that lock for as long as the peer does not
   * read, which TCP does not bound; and any close first joins the publisher thread, which may be
   * the writer. So the error is recorded first, and the close is marked begun, so that a reader
   * whose read the close of the sockets ends finds it begun - see {@link #closeInitiated()}. Then
   * the sockets are closed, before the join: that ends the write, whichever thread makes it, and
   * releases a close which had begun before, with no error, and waits for the lock - the call here
   * then returns at once. The close itself takes the branch of a session which failed, and writes
   * nothing.
   *
   * @param cause
   *          why the session is given up, which it then reports as its error
   */
  public void abort(final IOException cause)
  {
    close(true, cause, false);
  }

  /** A planned switch uses its own deadline while the peer drains and stops sending heartbeats. */
  public boolean abortOnHeartbeatTimeout(final IOException cause)
  {
    return close(true, cause, true);
  }



  /**
   * Sends the buffers the publisher thread had not sent when it stopped, so that a close of the
   * session does not drop them.
   * <p>
   * Called from {@link #close()} once the publisher has been joined, with {@code publishLock}
   * held. A queued message is already encoded for this peer's protocol version - {@link
   * #publish(ReplicationMsg)} did that before queueing it - so there is nothing to decide here
   * beyond how long to keep trying.
   * <p>
   * The whole queue goes out under {@code publishLock}, because the publisher is not the only
   * thread which writes this socket: a {@code ServerWriter} is joined only after the close which
   * gets here (ServerHandler.shutdown() closes the session before joining it, and ServerReader's
   * finally closes it before stopping the handler), and a {@code HeartbeatThread} may still be
   * publishing when its shutdown is requested. Their {@code publish()} takes the synchronous
   * branch once the session is off the queueing one, so without the lock a newer message could be
   * written between two of these older ones - which a peer replication server answers by dropping them at debug
   * level, its log file refusing a record which would break its key ordering. The close takes
   * the session off the queueing branch under the same lock it holds here, so such a
   * {@code publish()} either queues ahead of that and is drained here, or waits for the drain and
   * lands after it, or returns at the door, having seen the close. One which read the close as
   * not yet begun can still be descheduled before its buffer is queued and queue it after the
   * last poll below; it checks for that once it has, and takes the buffer back and reports it -
   * see {@link #publish(ReplicationMsg)}. The wait for the lock itself is not part of the budget
   * below, no more than it is for the {@code StopMsg} which follows.
   * <p>
   * The budget bounds how many messages a close spends on a peer which is reading slowly. A peer
   * which is reading pays none of it; a peer which answers with a reset pays one failed write. It
   * is checked between messages, so a single write which blocks past the budget still runs to
   * completion - for a peer which has stopped reading, or which vanished without a reset, that is
   * for as long as TCP keeps the connection alive: bounding it needs a non-blocking socket, which
   * this session is not. The budget is per close, and a shutdown closes its sessions one after
   * another - ReplicationServerDomain.stopAllServers() stops each handler in turn on one thread -
   * so a domain with several peers which are alive and not reading pays it once per such peer.
   * Runtime peer teardown releases the replication domain lock before closing this session,
   * so this drain does not hold up another peer's handshake on the live server.
   * What is given up on is reported rather than dropped in silence,
   * that being the part of this which cost the most to diagnose.
   */
  private void sendWhatThePublisherLeftQueued()
  {
    final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRAIN_BUDGET_MS);
    Outgoing outgoing;
    while ((outgoing = sendQueue.poll()) != null)
    {
      if (System.nanoTime() - deadline >= 0)
      {
        reportQueueNotSent(1 + takeWhatIsLeftQueued(), "the peer did not read them within "
            + DRAIN_BUDGET_MS + " ms");
        return;
      }
      try
      {
        send(outgoing.buffer);
      }
      catch (final IOException e)
      {
        /*
         * send() has recorded the error; the rest of the queue cannot go out either. The
         * exception is named rather than traced: this is reached whenever a peer which has
         * announced it is leaving closes before the drain reaches it, where what the write
         * failed with is the whole of what a reader of the log needs - a directory server
         * re-reads these from the changelog when it reconnects, a replication server does not.
         */
        reportQueueNotSent(1 + takeWhatIsLeftQueued(),
            "the write failed with " + e.getClass().getName() + ": " + e.getMessage());
        return;
      }
      written(outgoing.whenWritten);
    }
  }

  /**
   * Empties the queue a close gives up on, and answers how many buffers it held. Taking them
   * rather than counting them is what keeps a {@code publish()} which queued a buffer late from
   * reporting it a second time: it reports only a buffer it still finds in the queue.
   */
  private int takeWhatIsLeftQueued()
  {
    int taken = 0;
    while (sendQueue.poll() != null)
    {
      taken++;
    }
    return taken;
  }

  /** Says which messages a close could not hand to the peer, and why. */
  private void reportQueueNotSent(final int count, final String reason)
  {
    logger.warn(LocalizableMessage.raw(
        "The replication session %s was closed with %d message(s) which had been published on it "
        + "but not yet sent, and the peer was not told about them: %s",
        getName(), count, reason));
  }

  /**
   * This methods allows to determine if the session close was initiated
   * on this Session.
   *
   * @return A boolean allowing to determine if the session close was initiated
   * on this Session.
   */
  public boolean closeInitiated()
  {
    synchronized (stateLock)
    {
      return closeInitiated;
    }
  }



  /**
   * Gets the time the last replication message was published on this
   * session.
   * @return The timestamp in milliseconds of the last message published.
   */
  public long getLastPublishTime()
  {
    return lastPublishTime;
  }



  /**
   * Gets the time the last replication message was received on this
   * session.
   * @return The timestamp in milliseconds of the last message received.
   */
  public long getLastReceiveTime()
  {
    if (lastReceiveTime == 0)
    {
      return System.currentTimeMillis();
    }
    return lastReceiveTime;
  }



  /**
   * Retrieve the local URL in the form host:port.
   *
   * @return The local URL.
   */
  public HostPort getLocalUrl()
  {
    return localUrl;
  }



  /**
   * Retrieve the human readable address of the remote server.
   *
   * @return The human readable address of the remote server.
   */
  public String getReadableRemoteAddress()
  {
    return readableRemoteAddress;
  }



  /**
   * Retrieve the IP address and port of the remote server.
   *
   * @return The IP address and port of the remote server.
   */
  public HostPort getRemoteAddress()
  {
    return remoteAddress;
  }



  /**
   * Determine whether the session is using a security layer.
   * @return true if the connection is encrypted, false otherwise.
   */
  public boolean isEncrypted()
  {
    return isEncrypted;
  }



  /**
   * Sends a replication message to the remote peer.
   *
   * @param msg
   *          The message to be sent.
   * @throws IOException
   *           If an IO error occurred.
   */
  public void publish(final ReplicationMsg msg) throws IOException
  {
    publish(msg, null);
  }

  /**
   * Sends a replication message to the remote peer, and runs the provided callback once the
   * message has been written to the socket.
   * <p>
   * While the thread of this session runs, a message published is queued for it and written
   * later, so the return of this method says only that the message is queued. The callback is
   * the only word that the message has left this server: it runs once, on the thread which wrote
   * the message, after the write returned - the thread of the session, or the one closing it for
   * a message the close sends out of the queue - and never for a message which was not written,
   * which is what becomes of a message the write of which fails, and of what a close gives up on
   * (see {@link #close()}). It must be short and must not block: the session writes nothing else
   * until it returns.
   *
   * @param msg
   *          The message to be sent.
   * @param whenWritten
   *          What to run once the message has been written, or null.
   * @return whether the message was written or queued to be written; false when it was neither,
   *         because it has no encoding for the protocol version of the peer or because the
   *         session is being closed - the callback then never runs. A message queued after a
   *         close drained the queue is taken back, and counts as neither.
   * @throws IOException
   *           If an IO error occurred.
   */
  public boolean publish(final ReplicationMsg msg, final Runnable whenWritten) throws IOException
  {
    if (refusedDuringStopExchange(msg))
    {
      return false;
    }
    final byte[] buffer = msg.getBytes(protocolVersion);
    if (buffer == null)
    {
      // skip anything that cannot be encoded for this peer.
      return false;
    }
    if (isRunning.get())
    {
      return enqueue(new Outgoing(buffer, whenWritten));
    }
    if (send(buffer, msg))
    {
      written(whenWritten);
      return true;
    }
    return false;
  }

  /**
   * Attempts to queue an optional message on a running session without waiting for space,
   * touching the socket, or competing with the closing drain.
   *
   * @param msg
   *          the optional message
   * @return whether the message was queued
   */
  public boolean tryPublish(ReplicationMsg msg)
  {
    final byte[] buffer = msg.getBytes(protocolVersion);
    synchronized (stateLock)
    {
      // Closing and stopping admission take stateLock before draining the queue.
      return buffer != null && isRunning.get() && acceptingPublications && !closeInitiated && !peerStopReceived
          && sendQueue.offer(new Outgoing(buffer, null));
    }
  }

  private boolean enqueue(final Outgoing outgoing)
  {
    boolean interrupted = false;
    try
    {
      while (acceptingPublications && !closeInitiated && !peerStopReceived)
      {
        final Runnable hook = beforeQueueing;
        if (hook != null)
        {
          hook.run();
        }
        try
        {
          // Avoid blocking forever so that we can check for session closure.
          if (sendQueue.offer(outgoing, 100, TimeUnit.MILLISECONDS))
          {
            return isRunning.get() || !takeBackWhatWasQueuedTooLate(outgoing);
          }
        }
        catch (final InterruptedException e)
        {
          // The shutdown monitor can interrupt the caller while the session is still serving its peer.
          // Retry until the message is accepted or close begins, then restore the caller's interrupt.
          interrupted = true;
        }
      }
      return false;
    }
    finally
    {
      if (interrupted)
      {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Runs what was to run once a message is written; a callback which fails takes nothing down. */
  private void written(final Runnable whenWritten)
  {
    if (whenWritten != null)
    {
      try
      {
        whenWritten.run();
      }
      catch (final RuntimeException e)
      {
        logger.error(LocalizableMessage.raw("The callback of a message written to %s failed: %s",
            readableRemoteAddress, stackTraceToSingleLineString(e)));
      }
    }
  }

  /**
   * Takes a buffer back out of the queue if nothing is going to send it, and reports it.
   * <p>
   * {@code publish()} reads the close as not yet begun and queues the buffer after that, with no
   * lock in between: descheduled there, it can queue the buffer after a close has stopped the
   * publisher thread and drained the queue, and nothing would then send it or say so. Once the
   * session is off the queueing branch, the lock here is the one the close holds while it takes
   * the session off that branch and drains the queue, so what is still in the queue after it is
   * what nothing sends. A buffer queued before the session came off the queueing branch is left
   * to the drain - it cannot have seen the flag cleared - and a buffer the drain or the close
   * already took is not found here, so nothing is reported twice.
   *
   * @return whether the message was taken back - it is then never written, and its callback never
   *         runs
   */
  private boolean takeBackWhatWasQueuedTooLate(final Outgoing outgoing)
  {
    publishLock.lock();
    try
    {
      if (sendQueue.remove(outgoing))
      {
        reportQueueNotSent(1, "it was queued after the publisher of the session had stopped");
        return true;
      }
      return false;
    }
    finally
    {
      publishLock.unlock();
    }
  }

  /**
   * Sets what {@link #publish(ReplicationMsg, Runnable)} runs between its check that no close has
   * begun and the offer of the message to the queue.
   * <p>
   * Only there for the tests of {@link #takeBackWhatWasQueuedTooLate(Outgoing)}: a
   * {@code publish()} descheduled at that spot is the only one which can queue a message after a
   * close has drained the queue, and nothing else holds a thread there on cue while the close
   * runs to its end.
   *
   * @param hook
   *          What to run there, on the publishing thread, or null for nothing.
   */
  @VisibleForTesting
  void beforeQueueing(final Runnable hook)
  {
    beforeQueueing = hook;
  }

  /** Sends a replication message already encoded to the socket.
   *
   * @param buffer
   *          the encoded buffer
   * @throws IOException if the message could not be sent
   */
  private void send(final byte[] buffer) throws IOException
  {
    send(buffer, null);
  }

  /** Writes a frame, checking admission for a new synchronous publication under the write lock. */
  private boolean send(final byte[] buffer, final ReplicationMsg publication) throws IOException
  {
    final String str = String.format("%08x", buffer.length);
    final byte[] sendLengthBuf = str.getBytes();

    if (publication != null)
    {
      if (!lockForPublication(publication))
      {
        return false;
      }
    }
    else
    {
      publishLock.lock();
    }
    try
    {
      if (publication != null && refusedDuringStopExchange(publication))
      {
        return false;
      }
      /*
       * The buffered output stream ensures that the message is usually sent as
       * a single TCP packet.
       */
      output.write(sendLengthBuf);
      output.write(buffer);
      output.flush();
    } catch (final IOException e) {
      setSessionError(e);
      throw e;
    }
    finally
    {
      publishLock.unlock();
    }

    lastPublishTime = System.currentTimeMillis();
    return true;
  }



  private boolean refusedDuringStopExchange(ReplicationMsg msg)
  {
    // A switching DS may still send acknowledgements and its shutdown announcement.
    return !acceptingPublications || isClosingForShutdown() || peerStopReceived
        || closingForSwitch && (switchWritesEnded || socketCloseRequested
            || !(msg instanceof AckMsg || msg instanceof ReplicaOfflineMsg));
  }

  /**
   * A publication that began waiting before a switch must be able to leave
   * without acquiring the lock held by the final write. Replay can hold the
   * broker's receive-window monitor while publishing a credit.
   */
  private boolean lockForPublication(ReplicationMsg publication)
  {
    if (publishLock.tryLock())
    {
      return true;
    }
    boolean interrupted = false;
    try
    {
      while (!refusedDuringStopExchange(publication))
      {
        try
        {
          if (publishLock.tryLock(100, TimeUnit.MILLISECONDS))
          {
            return true;
          }
        }
        catch (InterruptedException e)
        {
          interrupted = true;
        }
      }
      return false;
    }
    finally
    {
      if (interrupted)
      {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Attempt to receive a ReplicationMsg.
   * This method should block the calling thread until a
   * ReplicationMsg is available or until an error condition.
   *
   * This method can only be called by a single thread and therefore does not
   * need to implement any replication.
   *
   * @return The ReplicationMsg that was received.
   * @throws IOException When error happened during IO process, a
   *         {@link PacketTooLargeException} when this server runs out of heap
   *         for the frame received.
   * @throws DataFormatException When the data received is not formatted as a
   *         ReplicationMsg.
   * @throws NotSupportedOldVersionPDUException If the received PDU is part of
   * an old protocol version and we do not support it.
   */
  public ReplicationMsg receive() throws IOException,
      DataFormatException, NotSupportedOldVersionPDUException
  {
    return receive(false);
  }

  /**
   * Receives the first message of a new connection, distinguishing a disconnect before
   * any frame bytes arrive from a frame interrupted during transmission.
   *
   * @return the first replication message
   * @throws EarlyPeerDisconnectException if the stream ends or the socket fails before the first byte
   * @throws IOException if another I/O error occurs
   * @throws DataFormatException if the frame is malformed
   * @throws NotSupportedOldVersionPDUException if the message uses an unsupported old protocol
   */
  public ReplicationMsg receiveFirstMessage() throws IOException,
      DataFormatException, NotSupportedOldVersionPDUException
  {
    return receive(true);
  }

  /** The peer disconnected before sending any bytes of its first replication frame. */
  public static final class EarlyPeerDisconnectException extends IOException
  {
    private static final long serialVersionUID = 1L;

    private EarlyPeerDisconnectException(IOException cause)
    {
      super(cause.getMessage(), cause);
    }
  }

  private ReplicationMsg receive(boolean firstMessage)
      throws IOException, DataFormatException, NotSupportedOldVersionPDUException
  {
    try
    {
      /*
       * Let's start the stop-watch before waiting on read for the heartbeat
       * check to be operational.
       */
      lastReceiveTime = System.currentTimeMillis();

      // Read the first 8 bytes containing the packet length.
      read(rcvLengthBuf, firstMessage);
      final int totalLength = Integer.parseInt(new String(rcvLengthBuf), 16);

      try
      {
        final byte[] buffer = new byte[totalLength];
        read(buffer, false);

        /*
         * We do not want the heartbeat to close the session when we are
         * processing a message even a time consuming one.
         */
        lastReceiveTime = 0;
        return ReplicationMsg.generateMsg(buffer, protocolVersion);
      }
      catch (final OutOfMemoryError e)
      {
        throw new PacketTooLargeException(totalLength);
      }
    }
    catch (final IOException | DataFormatException | NotSupportedOldVersionPDUException | RuntimeException e)
    {
      setSessionError(e);
      throw e;
    }
  }

  private void read(byte[] buffer, boolean firstFrameHeader) throws IOException
  {
    final int totalLength = buffer.length;
    int length = 0;
    while (length < totalLength)
    {
      try
      {
        final int read = input.read(buffer, length, totalLength - length);
        if (read == -1)
        {
          lastReceiveTime = 0;
          throw new EOFException("no more data");
        }
        length += read;
      }
      catch (EOFException | SocketException e)
      {
        if (firstFrameHeader && length == 0)
        {
          throw new EarlyPeerDisconnectException(e);
        }
        throw e;
      }
    }
  }

  /**
   * This method is called at the establishment of the session and can
   * be used to record the version of the protocol that is currently used.
   *
   * @param version The version of the protocol that is currently used.
   */
  public void setProtocolVersion(final short version)
  {
    protocolVersion = version;
  }


  /**
   * Returns the version of the protocol that is currently used.
   *
   * @return The version of the protocol that is currently used.
   */
  public short getProtocolVersion()
  {
    return protocolVersion;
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
  public void setSoTimeout(final int timeout) throws SocketException
  {
    plainSocket.setSoTimeout(timeout);
  }



  /**
   * Stop using the security layer, if there is any.
   */
  public void stopEncryption()
  {
    /*
     * The secure socket has been configured not to auto close the underlying
     * plain socket. We should close it here and properly tear down the SSL
     * session, but this is not compatible with the existing protocol.
     */
    if (false)
    {
      StaticUtils.close(secureSocket);
    }

    input = new BufferedInputStream(plainInput);
    output = new BufferedOutputStream(plainOutput);
    isEncrypted = false;
  }



  private void setSessionError(final Exception e)
  {
    synchronized (stateLock)
    {
      if (sessionError == null)
      {
        sessionError = e;
      }
    }
  }

  /**
   * Run method for the Session.
   * Loops waiting for buffers from the queue and sends them when available.
   */
  @Override
  public void run()
  {
    synchronized (stateLock)
    {
      /*
       * A close which came before the start has already run, and it is not coming back to clear
       * the flag - nor is the end of this method, which leaves that to the close. Set, the flag
       * would keep every later publish() on the queueing branch, which returns at once on a
       * closed session as if the message had been queued; unset, publish() stays on the
       * synchronous branch, which fails on the closed socket.
       */
      if (!closeInitiated)
      {
        isRunning.set(true);
      }
    }
    latch.countDown();
    if (logger.isTraceEnabled())
    {
      logger.trace(getName() + " starting.");
    }
    boolean needClosing = false;
    while (!closeInitiated)
    {
      Outgoing outgoing;
      try
      {
        outgoing = sendQueue.take();
      }
      catch (InterruptedException ie)
      {
        // The shutdown monitor can interrupt us before close() starts. Keep sending in FIFO
        // order while the session is healthy and let the loop recheck closeInitiated.
        if (needClosing)
        {
          break;
        }
        continue;
      }
      try
      {
        send(outgoing.buffer);
      }
      catch (IOException e)
      {
        setSessionError(e);
        publisherFailedWrites.incrementAndGet();
        needClosing = true;
        continue;
      }
      written(outgoing.whenWritten);
    }
    if (needClosing)
    {
      close();
    }
    if (logger.isTraceEnabled())
    {
      logger.trace(getName() + " stopped.");
    }
  }

  /**
   * This method can be called to wait until the session thread is
   * properly started.
   * @throws InterruptedException when interrupted
   */
  public void waitForStartup() throws InterruptedException
  {
    latch.await();
  }
}
