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
package org.opends.server.protocols.http;

import static java.nio.file.StandardOpenOption.CREATE_NEW;

import static org.forgerock.opendj.adapter.server3x.Adapters.newRootConnectionFactory;
import static org.opends.server.config.ConfigConstants.CONFIG_CHANGES_NAME;
import static org.testng.Assert.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.forgerock.http.protocol.Request;
import org.forgerock.http.protocol.Response;
import org.forgerock.http.protocol.Status;
import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.LinkedHashMapEntry;
import org.forgerock.services.context.RootContext;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.core.ServerContext;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Checks that repeated HTTP endpoint changes keep a single listener and update the live route. */
@Test(groups = { "precommit", "http" }, sequential = true)
public class HttpEndpointConfigManagerTestCase extends DirectoryServerTestCase
{
  @BeforeClass
  public void startServer() throws Exception
  {
    TestCaseUtils.startServer();
  }

  @DataProvider
  public Object[][] initialStates()
  {
    return new Object[][] { { true }, { false } };
  }

  @Test(dataProvider = "initialStates")
  public void endpointLoadedAtStartupKeepsOneListener(boolean enabled) throws Exception
  {
    if (!enabled)
    {
      // Apply the change before the manager registers its startup listeners.
      Path config = TestCaseUtils.getServerContext().getEnvironment().getConfigFile().toPath();
      Files.writeString(config.resolveSibling(CONFIG_CHANGES_NAME), "dn: " + endpointDN("/admin")
          + "\nchangetype: modify\nreplace: ds-cfg-enabled\nds-cfg-enabled: false\n", CREATE_NEW);
      TestCaseUtils.restartServer();
    }
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      checkChanges(admin, "/admin", enabled);
    }
    finally
    {
      TestCaseUtils.restartServer();
    }
  }

  @Test(dataProvider = "initialStates")
  public void endpointAddedAtRuntimeKeepsOneListener(boolean enabled) throws Exception
  {
    String path = "/runtime-test";
    DN dn = endpointDN(path);
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      admin.add(new LinkedHashMapEntry(admin.readEntry(endpointDN("/admin"))).setName(dn)
          .replaceAttribute("ds-cfg-base-path", path)
          .replaceAttribute("ds-cfg-enabled", enabled));
      try
      {
        checkChanges(admin, path, enabled);
      }
      finally
      {
        admin.delete(dn.toString());
      }
      assertEquals(TestCaseUtils.getServerContext().getConfigurationHandler().getChangeListeners(dn).size(), 0);
    }
  }

  private static void checkChanges(Connection admin, String path, boolean enabled) throws Exception
  {
    assertEndpoint(path, enabled ? Status.UNAUTHORIZED : Status.NOT_FOUND);
    for (int i = 0; i < 4; i++)
    {
      enabled = !enabled;
      admin.modify("dn: " + endpointDN(path), "changetype: modify", "replace: ds-cfg-enabled",
          "ds-cfg-enabled: " + enabled);
      assertEndpoint(path, enabled ? Status.UNAUTHORIZED : Status.SERVICE_UNAVAILABLE);
    }
  }

  private static void assertEndpoint(String path, Status expected) throws Exception
  {
    ServerContext server = TestCaseUtils.getServerContext();
    assertEquals(server.getConfigurationHandler().getChangeListeners(endpointDN(path)).size(), 1, path);
    // A live endpoint challenges an unauthenticated request with HTTP Basic.
    Request request = new Request().setMethod("GET").setUri("http://localhost" + path + "/");
    try (Response response = server.getHTTPRouter().handle(new RootContext(), request).get(5, TimeUnit.SECONDS))
    {
      assertEquals(response.getStatus(), expected, path);
    }
  }

  private static DN endpointDN(String path)
  {
    return DN.valueOf("ds-cfg-base-path=" + path + ",cn=HTTP Endpoints,cn=config");
  }
}
