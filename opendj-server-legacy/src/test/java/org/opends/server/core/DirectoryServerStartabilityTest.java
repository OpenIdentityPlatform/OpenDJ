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
package org.opends.server.core;

import static org.opends.server.util.ServerConstants.PROPERTY_LOCK_DIRECTORY;
import static org.opends.server.util.ServerConstants.PROPERTY_SERVER_ROOT;
import static org.testng.Assert.*;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.forgerock.opendj.util.OperatingSystem;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.tools.StopDS;
import org.testng.annotations.Test;

/** Verifies the startup command's response to server.lock owners in other processes. */
@SuppressWarnings("javadoc")
public class DirectoryServerStartabilityTest extends DirectoryServerTestCase
{
  @Test
  public void startupDistinguishesAnOfflineToolFromTheServer() throws Exception
  {
    final Path directory = Files.createTempDirectory("opendj-startability");
    final Path lockFile = directory.resolve("server.lock");
    final Path output = directory.resolve("start.out");
    try
    {
      assertStartResult(99, directory, output, "--checkStartability");

      try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE);
           FileLock lock = channel.tryLock())
      {
        assertNotNull(lock);
        assertStartResult(98, directory, output, "--checkStartability");
      }

      final StringBuilder failureReason = new StringBuilder();
      assertTrue(LockFileManager.acquireOfflineCryptoLock(lockFile.toString(), failureReason), failureReason.toString());
      try
      {
        assertStartResult(105, directory, output, "--checkStartability");
        assertStartResult(105, directory, output, "--nodetach");
        assertCommandResult(98, directory, output, StopDS.class, "--checkStoppability");
      }
      finally
      {
        assertTrue(LockFileManager.releaseLock(lockFile.toString(), failureReason), failureReason.toString());
      }
      assertStartResult(99, directory, output, "--checkStartability");
    }
    finally
    {
      Files.deleteIfExists(output);
      Files.deleteIfExists(lockFile);
      Files.delete(directory);
    }
  }

  private static void assertStartResult(int expected, Path directory, Path output, String... args) throws Exception
  {
    final List<String> serverArgs = new ArrayList<>(List.of("--configFile", directory.resolve("config.ldif").toString()));
    Collections.addAll(serverArgs, args);
    assertCommandResult(expected, directory, output, DirectoryServer.class, serverArgs.toArray(new String[0]));
  }

  private static void assertCommandResult(int expected, Path directory, Path output, Class<?> tool, String... args)
      throws Exception
  {
    final String javaBinary = OperatingSystem.isWindows() ? "java.exe" : "java";
    final List<String> command = new ArrayList<>(List.of(
        Path.of(System.getProperty("java.home"), "bin", javaBinary).toString(),
        "-classpath", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
        "-D" + PROPERTY_LOCK_DIRECTORY + "=" + directory,
        "-D" + PROPERTY_SERVER_ROOT + "=" + directory,
        tool.getName()));
    Collections.addAll(command, args);
    final Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile())
        .start();
    if (!process.waitFor(30, TimeUnit.SECONDS))
    {
      process.destroyForcibly();
      fail(tool.getSimpleName() + " did not exit within 30 seconds");
    }
    assertEquals(process.exitValue(), expected, Files.readString(output));
  }
}
