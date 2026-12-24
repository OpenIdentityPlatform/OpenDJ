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
import static org.forgerock.opendj.ldap.ModificationType.REPLACE;
import static org.forgerock.opendj.ldap.requests.Requests.newModifyRequest;
import static org.opends.server.config.ConfigConstants.CONFIG_CHANGES_NAME;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.forgerock.http.HttpApplication;
import org.forgerock.http.protocol.Request;
import org.forgerock.http.protocol.Response;
import org.forgerock.http.protocol.Status;
import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.Entry;
import org.forgerock.opendj.ldap.LdapException;
import org.forgerock.opendj.ldap.LinkedHashMapEntry;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.server.config.server.AdminEndpointCfg;
import org.forgerock.services.context.RootContext;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.api.HttpEndpoint;
import org.opends.server.core.ServerContext;
import org.opends.server.protocols.http.rest2ldap.AdminEndpoint;
import org.opends.server.types.InitializationException;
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
      assertEquals(listenerCount(dn), 0);
    }
  }

  /** Passes validation but fails when the server tries to activate the saved configuration. */
  public static final class FailingEndpoint extends HttpEndpoint<AdminEndpointCfg>
  {
    public FailingEndpoint(AdminEndpointCfg configuration, ServerContext serverContext)
    {
      super(configuration, serverContext);
    }

    @Override
    public boolean isConfigurationValid(List<LocalizableMessage> unacceptableReasons)
    {
      return true;
    }

    @Override
    public HttpApplication newHttpApplication() throws InitializationException
    {
      throw new InitializationException(LocalizableMessage.raw("Endpoint activation failed"));
    }
  }

  @Test(dataProvider = "initialStates")
  public void failedActivationProtectsTheSavedMechanism(boolean initiallyEnabled) throws Exception
  {
    String path = "/failed-activation";
    DN endpoint = endpointDN(path);
    DN basic = DN.valueOf("cn=HTTP Basic,cn=HTTP Authorization Mechanisms,cn=config");
    DN target = DN.valueOf("cn=Test Basic,cn=HTTP Authorization Mechanisms,cn=config");
    String mechanism = "ds-cfg-http-authorization-mechanism";
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      // Give the endpoint a dedicated mechanism so no other reference can prevent disabling it.
      admin.add(new LinkedHashMapEntry(admin.readEntry(basic)).setName(target).replaceAttribute("cn", "Test Basic"));
      try
      {
        int basicListeners = listenerCount(basic);
        int targetListeners = listenerCount(target);
        admin.add(new LinkedHashMapEntry(admin.readEntry(endpointDN("/admin"))).setName(endpoint)
            .replaceAttribute("ds-cfg-base-path", path)
            .replaceAttribute("ds-cfg-enabled", initiallyEnabled)
            .replaceAttribute(mechanism, initiallyEnabled ? basic : target));
        try
        {
          // Either enable a disabled endpoint or switch a running endpoint to the new mechanism.
          assertEquals(listenerCount(basic), basicListeners + (initiallyEnabled ? 1 : 0));
          assertEquals(listenerCount(target), targetListeners);
          LdapException failure = expectThrows(LdapException.class, () -> admin.modify(newModifyRequest(endpoint)
              .addModification(REPLACE, "ds-cfg-java-class", FailingEndpoint.class.getName())
              .addModification(REPLACE, "ds-cfg-enabled", true)
              .addModification(REPLACE, mechanism, target)));
          assertEquals(failure.getResult().getResultCode(), ResultCode.OTHER);
          Entry saved = admin.readEntry(endpoint);
          assertTrue(saved.parseAttribute("ds-cfg-enabled").asBoolean());
          assertEquals(saved.parseAttribute(mechanism).asDN(), target);
          assertEndpoint(path, Status.INTERNAL_SERVER_ERROR);
          assertEquals(listenerCount(basic), basicListeners);
          assertEquals(listenerCount(target), targetListeners + 1);
          LdapException rejected = expectThrows(LdapException.class, () -> admin.modify(newModifyRequest(target)
              .addModification(REPLACE, "ds-cfg-enabled", false)));
          assertEquals(rejected.getResult().getResultCode(), ResultCode.UNWILLING_TO_PERFORM);

          admin.modify(newModifyRequest(endpoint)
              .addModification(REPLACE, "ds-cfg-java-class", AdminEndpoint.class.getName()));
          assertEndpoint(path, Status.UNAUTHORIZED);
          assertEquals(listenerCount(target), targetListeners + 1);
        }
        finally
        {
          admin.delete(endpoint.toString());
        }
        assertEquals(listenerCount(endpoint), 0);
        assertEquals(listenerCount(basic), basicListeners);
        assertEquals(listenerCount(target), targetListeners);
      }
      finally
      {
        admin.delete(target.toString());
      }
    }
  }

  private static int listenerCount(DN dn)
  {
    return TestCaseUtils.getServerContext().getConfigurationHandler().getChangeListeners(dn).size();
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
    assertEquals(listenerCount(endpointDN(path)), 1, path);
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
