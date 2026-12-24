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

import static java.nio.charset.StandardCharsets.UTF_8;

import static org.forgerock.http.protocol.Response.newResponsePromise;
import static org.forgerock.http.protocol.Status.OK;
import static org.forgerock.http.protocol.Status.UNAUTHORIZED;
import static org.forgerock.opendj.adapter.server3x.Adapters.newConnection;
import static org.forgerock.opendj.adapter.server3x.Adapters.newRootConnectionFactory;
import static org.forgerock.opendj.ldap.requests.Requests.newPasswordModifyExtendedRequest;
import static org.mockito.Matchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.util.Base64;

import org.forgerock.http.Handler;
import org.forgerock.http.protocol.Request;
import org.forgerock.http.protocol.Response;
import org.forgerock.http.protocol.Status;
import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.LinkedHashMapEntry;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.services.context.ClientContext;
import org.forgerock.services.context.Context;
import org.forgerock.services.context.RootContext;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.core.ServerContext;
import org.opends.server.protocols.http.LDAPContext.InternalConnectionFactory;
import org.opends.server.protocols.http.authz.HttpAuthorizationMechanism;
import org.opends.server.protocols.http.authz.HttpAuthorizationMechanismFactory;
import org.opends.server.protocols.internal.InternalClientConnection;
import org.opends.server.types.Entry;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Tests HTTP Basic configuration changes and password policy enforcement. */
@Test(groups = { "precommit", "http" }, sequential = true)
public class HttpBasicAuthorizationMechanismTestCase extends DirectoryServerTestCase
{
  private static final String USERNAME = "http-basic-policy";

  private HttpAuthorizationMechanism<?> basicAuthentication;

  @BeforeClass
  public void startServer() throws Exception
  {
    TestCaseUtils.startServer();
    ServerContext serverContext = TestCaseUtils.getServerContext();
    basicAuthentication = new HttpAuthorizationMechanismFactory(serverContext)
        .newInstance(serverContext.getRootConfig().getHTTPAuthorizationMechanism("HTTP Basic"));
  }

  @DataProvider
  public Object[][] runtimeChanges()
  {
    return new Object[][] { { false, ResultCode.SUCCESS }, { true, ResultCode.UNWILLING_TO_PERFORM } };
  }

  @Test(dataProvider = "runtimeChanges")
  public void endpointUsesUpdatedMechanismAddedAtRuntime(boolean initiallyEnabled, ResultCode expected) throws Exception
  {
    String suffix = ",cn=HTTP Authorization Mechanisms,cn=config";
    DN dn = DN.valueOf("cn=Runtime Basic" + suffix);
    String endpointDN = "ds-cfg-base-path=/runtime-test,cn=HTTP Endpoints,cn=config";
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      admin.add(new LinkedHashMapEntry(admin.readEntry("cn=HTTP Basic" + suffix))
          .setName(dn)
          .replaceAttribute("cn", "Runtime Basic")
          .replaceAttribute("ds-cfg-enabled", initiallyEnabled));
      try
      {
        admin.modify("dn: " + dn, "changetype: modify", "replace: ds-cfg-enabled",
            "ds-cfg-enabled: " + !initiallyEnabled);
        // A disabled endpoint still checks the mechanism against the active filters.
        ResultCode result = TestCaseUtils.addEntryOperation("dn: " + endpointDN,
            "objectClass: top", "objectClass: ds-cfg-http-endpoint", "objectClass: ds-cfg-admin-endpoint",
            "ds-cfg-base-path: /runtime-test", "ds-cfg-enabled: false",
            "ds-cfg-java-class: org.opends.server.protocols.http.rest2ldap.AdminEndpoint",
            "ds-cfg-http-authorization-mechanism: " + dn);
        if (result == ResultCode.SUCCESS)
        {
          admin.delete(endpointDN);
        }
        assertEquals(result, expected);

        admin.modify("dn: " + dn, "changetype: modify", "replace: ds-cfg-enabled",
            "ds-cfg-enabled: " + initiallyEnabled);
        assertEquals(TestCaseUtils.getServerContext().getConfigurationHandler().getChangeListeners(dn).size(), 1);
      }
      finally
      {
        admin.delete(dn.toString());
      }
    }
  }

  @DataProvider
  public Object[][] passwordChangePolicies()
  {
    return new Object[][] { { "force-change-on-add" }, { "force-change-on-reset" } };
  }

  @Test(dataProvider = "passwordChangePolicies")
  public void requiresPasswordChangeBeforeBasicAuthentication(String policy) throws Exception
  {
    String policyName = "HTTP Basic " + policy;
    DN policyDN = DN.valueOf("cn=" + policyName + ",cn=Password Policies,cn=config");
    DN userDN = DN.valueOf("uid=" + USERNAME + ",o=test");
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      admin.add("dn: " + policyDN, "objectClass: ds-cfg-password-policy", "cn: " + policyName,
          "ds-cfg-java-class: org.opends.server.core.PasswordPolicyFactory",
          "ds-cfg-password-attribute: userPassword",
          "ds-cfg-default-password-storage-scheme: cn=Salted SHA-512,cn=Password Storage Schemes,cn=config",
          "ds-cfg-" + policy + ": true");
      try
      {
        admin.add("dn: " + userDN, "objectClass: inetOrgPerson", "uid: " + USERNAME,
            "cn: HTTP Basic", "sn: Policy", "ds-pwp-password-policy-dn: " + policyDN, "userPassword: initial");
        try
        {
          String temporaryPassword = "initial";
          if ("force-change-on-reset".equals(policy))
          {
            assertAuthentication("initial", OK, 1);
            temporaryPassword = "temporary";
            admin.extendedRequest(newPasswordModifyExtendedRequest().setUserIdentity("dn:" + userDN)
                .setNewPassword(temporaryPassword.toCharArray()));
          }
          assertAuthentication(temporaryPassword, UNAUTHORIZED, 0);
          try (Connection user = newConnection(new InternalClientConnection(userDN)))
          {
            user.extendedRequest(newPasswordModifyExtendedRequest().setOldPassword(temporaryPassword.toCharArray())
                .setNewPassword("changed".toCharArray()));
          }
          assertAuthentication("changed", OK, 1);
          assertAuthentication(temporaryPassword, UNAUTHORIZED, 0);
        }
        finally
        {
          admin.delete(userDN.toString());
        }
      }
      finally
      {
        admin.delete(policyDN.toString());
      }
    }
  }

  private void assertAuthentication(String password, Status expectedStatus, int expectedDispatches) throws Exception
  {
    Connection connection = mock(Connection.class);
    InternalConnectionFactory connectionFactory = mock(InternalConnectionFactory.class);
    when(connectionFactory.getAuthenticatedConnection(any(Entry.class))).thenReturn(connection);
    Handler handler = mock(Handler.class);
    when(handler.handle(any(Context.class), any(Request.class))).thenReturn(newResponsePromise(new Response(OK)));

    Request request = new Request().setMethod("GET").setUri("http://localhost/");
    String credentials = Base64.getEncoder().encodeToString((USERNAME + ":" + password).getBytes(UTF_8));
    request.getHeaders().put("Authorization", "Basic " + credentials);
    ClientContext clientContext = ClientContext.buildExternalClientContext(new RootContext()).build();
    HttpLogContext logContext = new HttpLogContext(clientContext, TestCaseUtils.getServerContext(), request);
    Context context = new LDAPContext(logContext, connectionFactory);

    assertTrue(basicAuthentication.getCondition().canApplyFilter(context, request));
    Response response = basicAuthentication.getFilter().filter(context, request, handler).get();
    assertEquals(response.getStatus(), expectedStatus);
    verify(connectionFactory, times(expectedDispatches)).getAuthenticatedConnection(any(Entry.class));
    verify(handler, times(expectedDispatches)).handle(any(Context.class), any(Request.class));
  }
}
