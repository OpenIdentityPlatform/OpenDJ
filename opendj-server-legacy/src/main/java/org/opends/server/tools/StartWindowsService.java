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
 * Copyright 2008-2009 Sun Microsystems, Inc.
 * Portions Copyright 2013-2015 ForgeRock AS.
 * Portions Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.tools;
import static org.opends.messages.ToolMessages.*;

import static com.forgerock.opendj.cli.Utils.*;
import static com.forgerock.opendj.util.OperatingSystem.*;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;

import org.opends.server.core.DirectoryServer;
import org.opends.server.loggers.JDKLogging;
import org.opends.server.types.NullOutputStream;

/**
  * This class is used to start the Windows service associated with this
  * instance on this machine.
  * This tool allows to start OpenDS and to make it run as a Windows service.
  */
public class StartWindowsService
{
  /** The service was successfully started. */
  private static final int SERVICE_START_SUCCESSFUL = 0;
  /** The service could not be found. */
  private static final int SERVICE_NOT_FOUND = 1;

  /** The service could not be started. */
  private static final int SERVICE_START_ERROR = 2;

  /**
   * Starts the Windows service corresponding to this server.
   *
   * @param  args  The command-line arguments provided to this program.
   */
  public static void main(String[] args)
  {
    final String timeout = args.length == 0 ? String.valueOf(DirectoryServer.DEFAULT_TIMEOUT) : args[0];
    System.exit(filterExitCode(startWindowsService(System.err, timeout)));
  }

  /**
   * Starts the Windows service corresponding to this server.
   *
   * @return The service startup result. Code 105 indicates temporary contention
   *         with offline cryptographic initialization.
   * @param outStream
   *          The stream to write standard output messages.
   * @param errStream
   *          The stream to write error messages.
   */
  public static int startWindowsService(OutputStream outStream, OutputStream errStream)
  {
    return startWindowsService(errStream, String.valueOf(DirectoryServer.DEFAULT_TIMEOUT));
  }

  private static int startWindowsService(OutputStream errStream, String timeout)
  {
    PrintStream err = NullOutputStream.wrapOrNullStream(errStream);
    JDKLogging.disableLogging();

    String serviceName = ConfigureWindowsService.getServiceName();
    if (serviceName == null)
    {
      printWrappedText(err, ERR_WINDOWS_SERVICE_NOT_FOUND.get());
      return SERVICE_NOT_FOUND;
    }

    List<String> command = new ArrayList<>();
    if (hasUAC())
    {
      command.add(ConfigureWindowsService.getLauncherBinaryFullPath());
      command.add("run-and-wait");
      command.add(ConfigureWindowsService.getLauncherAdministratorBinaryFullPath());
      command.add("run-and-wait");
    }
    command.add(ConfigureWindowsService.getServiceExecutablePath());
    command.add("request-start");
    command.add(serviceName);
    command.add(timeout);
    try
    {
      int result = new ProcessBuilder(command).start().waitFor();
      if (result == SERVICE_START_SUCCESSFUL || result == DirectoryServer.OFFLINE_CRYPTO_IN_PROGRESS)
      {
        return result;
      }
      printWrappedText(err, ERR_WINDOWS_SERVICE_START_ERROR.get());
      return SERVICE_START_ERROR;
    }
    catch (Throwable t)
    {
      printWrappedText(err, ERR_WINDOWS_SERVICE_START_ERROR.get());
      printWrappedText(err, "Exception:" + t);
      return SERVICE_START_ERROR;
    }
  }
}
