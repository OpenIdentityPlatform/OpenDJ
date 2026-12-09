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
 * Copyright 2006-2008 Sun Microsystems, Inc.
 * Portions Copyright 2013-2015 ForgeRock AS.
 * Portions Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.core;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.HashMap;
import java.util.Map;

import org.opends.server.api.Backend;
import org.forgerock.i18n.slf4j.LocalizedLogger;

import static org.opends.messages.CoreMessages.*;
import static org.opends.server.util.ServerConstants.*;
import static org.opends.server.util.StaticUtils.*;

/**
 * This class provides a mechanism for allowing the Directory Server to utilize
 * file locks as provided by the underlying OS.  File locks may be exclusive or
 * shared, and will be visible between different processes on the same system.
 */
public class LockFileManager
{
  private static final LocalizedLogger logger = LocalizedLogger.getLoggerForThisClass();

  // The native Windows service checks the first byte. Leave it free for offline tools and probes.
  private static final long OFFLINE_CRYPTO_LOCK_POSITION = 1L;
  private static final long SERVER_LOCK_PROBE_POSITION = 2L;

  enum ServerLockResult
  {
    ACQUIRED, AVAILABLE, SERVER_BUSY, OFFLINE_CRYPTO_BUSY, LOCK_ERROR
  }

  private enum LockRequest
  {
    EXCLUSIVE, OFFLINE_CRYPTO, START_SERVER, PROBE_SERVER
  }

  /** A map between the filenames and the lock files for exclusive locks. */
  private static Map<String, FileLock> exclusiveLocks = new HashMap<>();
  /** A map between the filenames and the lock files for shared locks. */
  private static Map<String, FileLock> sharedLocks = new HashMap<>();
  /** A map between the filenames and reference counts for shared locks. */
  private static Map<String, Integer> sharedLockReferences = new HashMap<>();

  /** The lock providing threadsafe access to the lock map data. */
  private static Object mapLock = new Object();



  /**
   * Attempts to acquire a shared lock on the specified file.
   *
   * @param  lockFile       The file for which to obtain the shared lock.
   * @param  failureReason  A buffer that can be used to hold a reason that the
   *                        lock could not be acquired.
   *
   * @return  <CODE>true</CODE> if the lock was obtained successfully, or
   *          <CODE>false</CODE> if it could not be obtained.
   */
  public static boolean acquireSharedLock(String lockFile,
                                          StringBuilder failureReason)
  {
    synchronized (mapLock)
    {
      // Check to see if there's already an exclusive lock on the file.  If so,
      // then we can't get a shared lock on it.
      if (exclusiveLocks.containsKey(lockFile))
      {
        failureReason.append(
                ERR_FILELOCKER_LOCK_SHARED_REJECTED_BY_EXCLUSIVE.get(lockFile));
        return false;
      }


      // Check to see if we already hold a shared lock on the file.  If so, then
      // increase its refcount and return true.
      FileLock sharedLock = sharedLocks.get(lockFile);
      if (sharedLock != null)
      {
        int numReferences = sharedLockReferences.get(lockFile);
        numReferences++;
        sharedLockReferences.put(lockFile, numReferences);
        return true;
      }


      // We don't hold a lock on the file so we need to create it.  First,
      // create the file only if it doesn't already exist.
      File f = getFileForPath(lockFile);
      try
      {
        if (! f.createNewFile())
        {
          logger.trace("Lock file %s already exists", lockFile);
        }
      }
      catch (Exception e)
      {
        logger.traceException(e);

        failureReason.append(
                ERR_FILELOCKER_LOCK_SHARED_FAILED_CREATE.get(lockFile,
                                        getExceptionMessage(e)));
        return false;
      }


      // Open the file for reading and get the corresponding file channel.
      FileChannel channel = null;
      RandomAccessFile raf = null;
      try
      {
        raf = new RandomAccessFile(lockFile, "r");
        channel = raf.getChannel();
      }
      catch (Exception e)
      {
        logger.traceException(e);

        failureReason.append(ERR_FILELOCKER_LOCK_SHARED_FAILED_OPEN.get(
                lockFile, getExceptionMessage(e)));
        close(raf);
        return false;
      }


      // Try to obtain a shared lock on the file channel.
      FileLock fileLock;
      try
      {
        fileLock = channel.tryLock(0L, Long.MAX_VALUE, true);
      }
      catch (Exception e)
      {
        logger.traceException(e);

        failureReason.append(
                ERR_FILELOCKER_LOCK_SHARED_FAILED_LOCK.get(
                        lockFile, getExceptionMessage(e)));
        close(channel, raf);
        return false;
      }


      // If we could not get the lock, then return false.  Otherwise, put it in
      // the shared lock table with a reference count of 1 and return true.
      if (fileLock == null)
      {
        failureReason.append(
                ERR_FILELOCKER_LOCK_SHARED_NOT_GRANTED.get(lockFile));
        close(channel, raf);
        return false;
      }
      else
      {
        sharedLocks.put(lockFile, fileLock);
        sharedLockReferences.put(lockFile, 1);
        return true;
      }
    }
  }



  /**
   * Attempts to acquire an exclusive lock on the specified file.
   *
   * @param  lockFile       The file for which to obtain the exclusive lock.
   * @param  failureReason  A buffer that can be used to hold a reason that the
   *                        lock could not be acquired.
   *
   * @return  <CODE>true</CODE> if the lock was obtained successfully, or
   *          <CODE>false</CODE> if it could not be obtained.
   */
  public static boolean acquireExclusiveLock(String lockFile,
                                             StringBuilder failureReason)
  {
    return requestLock(lockFile, failureReason, LockRequest.EXCLUSIVE) == ServerLockResult.ACQUIRED;
  }

  /** Acquires the exclusive lock needed to read and update the ADS during offline crypto initialization. */
  static boolean acquireOfflineCryptoLock(String lockFile, StringBuilder failureReason)
  {
    return requestLock(lockFile, failureReason, LockRequest.OFFLINE_CRYPTO) == ServerLockResult.ACQUIRED;
  }

  /** Acquires the daemon's whole-file lock and distinguishes offline crypto lock contention. */
  static ServerLockResult acquireServerLock(String lockFile, StringBuilder failureReason)
  {
    return requestLock(lockFile, failureReason, LockRequest.START_SERVER);
  }

  /** Probes the server lock without taking the daemon's whole-file lock. */
  static ServerLockResult getServerLockState(String lockFile, StringBuilder failureReason)
  {
    return requestLock(lockFile, failureReason, LockRequest.PROBE_SERVER);
  }

  /**
   * Checks whether the daemon may be running. An inaccessible lock file is treated conservatively.
   *
   * @param lockFile The path to the server lock file.
   * @return Whether the server may be running.
   */
  public static boolean isServerRunning(String lockFile)
  {
    ServerLockResult result = getServerLockState(lockFile, new StringBuilder());
    return result == ServerLockResult.SERVER_BUSY || result == ServerLockResult.LOCK_ERROR;
  }

  private static ServerLockResult requestLock(String lockFile, StringBuilder failureReason, LockRequest request)
  {
    synchronized (mapLock)
    {
      // Check to see if there's already an exclusive lock on the file.  If so,
      // then we can't get another exclusive lock on it.
      FileLock existingLock = exclusiveLocks.get(lockFile);
      if (existingLock != null)
      {
        failureReason.append(
                ERR_FILELOCKER_LOCK_EXCLUSIVE_REJECTED_BY_EXCLUSIVE.get(
                        lockFile));
        return existingLock.position() == OFFLINE_CRYPTO_LOCK_POSITION
            ? ServerLockResult.OFFLINE_CRYPTO_BUSY : ServerLockResult.SERVER_BUSY;
      }


      // Check to see if we already hold a shared lock on the file.  If so, then
      // we can't get an exclusive lock on it.
      if (sharedLocks.containsKey(lockFile))
      {
        failureReason.append(
                ERR_FILELOCKER_LOCK_EXCLUSIVE_REJECTED_BY_SHARED.get(lockFile));
        return ServerLockResult.SERVER_BUSY;
      }


      // We don't hold a lock on the file so we need to create it.  First,
      // create the file only if it doesn't already exist.
      File f = getFileForPath(lockFile);
      try
      {
        if (! f.createNewFile())
        {
          logger.trace("Lock file %s already exists", lockFile);
        }
      }
      catch (Exception e)
      {
        logger.traceException(e);
        failureReason.append(
                ERR_FILELOCKER_LOCK_EXCLUSIVE_FAILED_CREATE.get(lockFile,
                                        getExceptionMessage(e)));
        return ServerLockResult.LOCK_ERROR;
      }


      // Open the file read+write and get the corresponding file channel.
      FileChannel channel = null;
      RandomAccessFile raf = null;
      try
      {
        raf = new RandomAccessFile(lockFile, "rw");
        channel = raf.getChannel();
      }
      catch (Exception e)
      {
        logger.traceException(e);

        failureReason.append(ERR_FILELOCKER_LOCK_EXCLUSIVE_FAILED_OPEN.get(
                lockFile, getExceptionMessage(e)));
        close(raf);
        return ServerLockResult.LOCK_ERROR;
      }


      FileLock fileLock = null;
      try
      {
        ServerLockResult state = ServerLockResult.SERVER_BUSY;
        if (request != LockRequest.PROBE_SERVER)
        {
          fileLock = request == LockRequest.OFFLINE_CRYPTO
              ? channel.tryLock(OFFLINE_CRYPTO_LOCK_POSITION, 1L, false)
              : channel.tryLock();
        }
        if (fileLock == null && (request == LockRequest.PROBE_SERVER || request == LockRequest.START_SERVER))
        {
          state = probeServerLock(channel);
          if (request == LockRequest.START_SERVER && state == ServerLockResult.AVAILABLE)
          {
            // The previous owner may have released its lock, or another process may be probing.
            fileLock = channel.tryLock();
            state = ServerLockResult.LOCK_ERROR;
          }
        }
        if (fileLock != null)
        {
          exclusiveLocks.put(lockFile, fileLock);
          return ServerLockResult.ACQUIRED;
        }
        if (state != ServerLockResult.AVAILABLE)
        {
          failureReason.append(ERR_FILELOCKER_LOCK_EXCLUSIVE_NOT_GRANTED.get(lockFile));
        }
        return state;
      }
      catch (Exception e)
      {
        logger.traceException(e);
        failureReason.append(ERR_FILELOCKER_LOCK_EXCLUSIVE_FAILED_LOCK.get(lockFile, getExceptionMessage(e)));
        return ServerLockResult.LOCK_ERROR;
      }
      finally
      {
        if (fileLock == null)
        {
          close(channel, raf);
        }
      }
    }
  }

  private static ServerLockResult probeServerLock(FileChannel channel) throws IOException
  {
    // Keep the probe lock while checking the offline tool's byte so a whole-file owner cannot
    // appear between the checks. Shared locks allow checks in different processes to coexist.
    try (FileLock daemonProbe = channel.tryLock(SERVER_LOCK_PROBE_POSITION, 1L, true))
    {
      if (daemonProbe == null)
      {
        return ServerLockResult.SERVER_BUSY;
      }
      try (FileLock offlineProbe = channel.tryLock(OFFLINE_CRYPTO_LOCK_POSITION, 1L, true))
      {
        return offlineProbe == null ? ServerLockResult.OFFLINE_CRYPTO_BUSY : ServerLockResult.AVAILABLE;
      }
    }
  }



  /**
   * Attempts to release the lock on the specified file.  If an exclusive lock
   * is held, then it will be released.  If a shared lock is held, then its
   * reference count will be reduced, and the lock will be released if the
   * resulting reference count is zero.  If we don't know anything about the
   * requested file, then don't do anything.
   *
   * @param  lockFile       The file for which to release the associated lock.
   * @param  failureReason  A buffer that can be used to hold information about
   *                        a problem that occurred preventing the successful
   *                        release.
   *
   * @return  <CODE>true</CODE> if the lock was found and released successfully,
   *          or <CODE>false</CODE> if a problem occurred that might have
   *          prevented the lock from being released.
   */
  public static boolean releaseLock(String lockFile,
                                    StringBuilder failureReason)
  {
    synchronized (mapLock)
    {
      // See if we hold an exclusive lock on the file.  If so, then release it
      // and get remove it from the lock table.
      FileLock lock = exclusiveLocks.remove(lockFile);
      if (lock != null)
      {
        try
        {
          lock.release();
        }
        catch (Exception e)
        {
          logger.traceException(e);

          failureReason.append(
                  ERR_FILELOCKER_UNLOCK_EXCLUSIVE_FAILED_RELEASE.get(lockFile,
                                          getExceptionMessage(e)));
          return false;
        }

        try
        {
          lock.channel().close();
        }
        catch (Exception e)
        {
          logger.traceException(e);

          // Even though we couldn't close the channel for some reason, this
          // should still be OK because we released the lock above.
        }

        return true;
      }


      // See if we hold a shared lock on the file.  If so, then reduce its
      // refcount and release only if the resulting count is zero.
      lock = sharedLocks.get(lockFile);
      if (lock != null)
      {
        int refCount = sharedLockReferences.get(lockFile);
        refCount--;
        if (refCount <= 0)
        {
          sharedLocks.remove(lockFile);
          sharedLockReferences.remove(lockFile);

          try
          {
            lock.release();
          }
          catch (Exception e)
          {
            logger.traceException(e);

            failureReason.append(ERR_FILELOCKER_UNLOCK_SHARED_FAILED_RELEASE
                    .get(lockFile, getExceptionMessage(e)));
            return false;
          }

          try
          {
            lock.channel().close();
          }
          catch (Exception e)
          {
            logger.traceException(e);

            // Even though we couldn't close the channel for some reason, this
            // should still be OK because we released the lock above.
          }
        }
        else
        {
          sharedLockReferences.put(lockFile, refCount);
        }

        return true;
      }


      // We didn't find a reference to the file.  We'll have to return false
      // since either we lost the reference or we're trying to release a lock
      // we never had.  Both of them are bad.
      failureReason.append(ERR_FILELOCKER_UNLOCK_UNKNOWN_FILE.get(lockFile));
      return false;
    }
  }



  /**
   * Retrieves the path to the directory that should be used to hold the lock
   * files.
   *
   * @return  The path to the directory that should be used to hold the lock
   *          files.
   */
  public static String getLockDirectoryPath()
  {
    File lockDirectory =
              DirectoryServer.getEnvironmentConfig().getLockDirectory();
    return lockDirectory.getAbsolutePath();
  }



  /**
   * Retrieves the filename that should be used for the lock file for the
   * Directory Server instance.
   *
   * @return  The filename that should be used for the lock file for the
   *          Directory Server instance.
   */
  public static String getServerLockFileName()
  {
    StringBuilder buffer = new StringBuilder();
    buffer.append(getLockDirectoryPath());
    buffer.append(File.separator);
    buffer.append(SERVER_LOCK_FILE_NAME);
    buffer.append(LOCK_FILE_SUFFIX);

    return buffer.toString();
  }



  /**
   * Retrieves the filename that should be used for the lock file for the
   * specified backend.
   *
   * @param  backend  The backend for which to retrieve the filename for the
   *                  lock file.
   *
   * @return  The filename that should be used for the lock file for the
   *          specified backend.
   */
  public static String getBackendLockFileName(Backend backend)
  {
    StringBuilder buffer = new StringBuilder();
    buffer.append(getLockDirectoryPath());
    buffer.append(File.separator);
    buffer.append(BACKEND_LOCK_FILE_PREFIX);
    buffer.append(backend.getBackendID());
    buffer.append(LOCK_FILE_SUFFIX);

    return buffer.toString();
  }
}

