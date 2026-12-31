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
package org.opends.server.protocols.http.authz;

import static java.util.Collections.singletonMap;
import static org.forgerock.opendj.adapter.server3x.Adapters.newConnection;
import static org.forgerock.opendj.adapter.server3x.Adapters.newRootConnectionFactory;
import static org.forgerock.opendj.ldap.ModificationType.REPLACE;
import static org.forgerock.opendj.ldap.requests.Requests.newModifyRequest;
import static org.forgerock.opendj.ldap.requests.Requests.newPasswordModifyExtendedRequest;
import static org.forgerock.services.context.SecurityContext.AUTHZID_DN;
import static org.forgerock.services.context.SecurityContext.AUTHZID_ID;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyZeroInteractions;
import static org.mockito.Mockito.when;
import static org.opends.server.protocols.internal.InternalClientConnection.getRootConnection;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.forgerock.http.Filter;
import org.forgerock.http.Handler;
import org.forgerock.http.protocol.Request;
import org.forgerock.http.protocol.Response;
import org.forgerock.http.protocol.Status;
import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.rest2ldap.AuthenticatedConnectionContext;
import org.forgerock.opendj.server.config.server.HTTPOauth2FileAuthorizationMechanismCfg;
import org.forgerock.services.context.ClientContext;
import org.forgerock.services.context.Context;
import org.forgerock.services.context.RootContext;
import org.forgerock.services.context.SecurityContext;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.api.IdentityMapper;
import org.opends.server.core.DirectoryServer;
import org.opends.server.core.ServerContext;
import org.opends.server.protocols.http.HttpLogContext;
import org.opends.server.protocols.http.LDAPContext;
import org.opends.server.protocols.http.LDAPContext.InternalConnectionFactory;
import org.opends.server.protocols.internal.InternalClientConnection;
import org.opends.server.schema.GeneralizedTimeSyntax;
import org.opends.server.types.DirectoryException;
import org.opends.server.types.Entry;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Tests account policy enforcement before granting a proxied REST connection. */
@Test(groups = { "precommit", "http" }, sequential = true)
public class InternalProxyAuthzFilterTestCase extends DirectoryServerTestCase
{
  private static final String USER_ID = "policy-fixture";
  private Entry policy;

  @BeforeClass
  public void setUp() throws Exception
  {
    TestCaseUtils.startServer();
    policy = TestCaseUtils.addEntry(
        "dn: cn=HTTP Proxy Policy,cn=Password Policies,cn=config",
        "objectClass: top",
        "objectClass: ds-cfg-password-policy",
        "cn: HTTP Proxy Policy",
        "ds-cfg-java-class: org.opends.server.core.PasswordPolicyFactory",
        "ds-cfg-password-attribute: userPassword",
        "ds-cfg-default-password-storage-scheme: cn=Salted SHA-1,cn=Password Storage Schemes,cn=config",
        "ds-cfg-force-change-on-reset: true",
        "ds-cfg-lockout-failure-count: 1",
        "ds-cfg-max-password-age: 5 days",
        "ds-cfg-expire-passwords-without-warning: true",
        "ds-cfg-password-expiration-warning-interval: 0 seconds");
  }

  @AfterClass(alwaysRun = true)
  public void tearDown() throws Exception
  {
    if (policy != null)
    {
      TestCaseUtils.deleteEntry(policy);
    }
  }

  @DataProvider
  public Object[][] unavailableAccounts()
  {
    String recentChange = "pwdChangedTime: " + GeneralizedTimeSyntax.format(System.currentTimeMillis());
    return new Object[][] {
        { "ds-pwp-account-disabled: true", recentChange },
        { "pwdReset: true", recentChange },
        { "pwdAccountLockedTime: 20000101000000Z", recentChange },
        { "ds-pwp-account-expiration-time: 20000101000000Z", recentChange },
        { "description: expired password", "pwdChangedTime: 20000101000000Z" } };
  }

  @Test(dataProvider = "unavailableAccounts")
  public void deniesConnectionForUnavailableAccount(String accountAttribute, String passwordChangedTime) throws Exception
  {
    Entry entry = makeUser(policy.getName().toString(), accountAttribute, passwordChangedTime);
    IdentityMapper<?> mapper = mock(IdentityMapper.class);
    when(mapper.getEntryForID(USER_ID)).thenReturn(entry);
    InternalConnectionFactory connections = mock(InternalConnectionFactory.class);
    when(connections.getAuthenticatedConnection(entry)).thenReturn(mock(Connection.class));
    Request request = newRequest();
    Context context = newContext(request, connections, AUTHZID_ID, USER_ID);

    Response response = newFilter(mapper).filter(context, request,
        (ctx, req) -> Response.newResponsePromise(new Response(Status.OK))).getOrThrow();

    assertEquals(response.getStatus(), Status.FORBIDDEN);
    verifyZeroInteractions(connections);
  }

  @Test
  public void deniesAccessAfterResetUntilUserChangesPassword() throws Exception
  {
    DN userDN = DN.valueOf("uid=" + USER_ID + ",o=test");
    Path directory = Files.createTempDirectory("oauth2-policy");
    Path token = directory.resolve("policy-token");
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      admin.add("dn: " + userDN, "objectClass: inetOrgPerson", "uid: " + USER_ID,
          "cn: Policy Fixture", "sn: Fixture", "userPassword: initial",
          "ds-pwp-password-policy-dn: " + policy.getName());
      try
      {
        Files.writeString(token, "{\"uid\":\"" + USER_ID + "\",\"scope\":[\"read\",\"write\",\"uid\"],"
            + "\"expireTime\":" + (System.currentTimeMillis() + 3600000L) + "}");
        ServerContext server = TestCaseUtils.getServerContext();
        HTTPOauth2FileAuthorizationMechanismCfg config = mock(HTTPOauth2FileAuthorizationMechanismCfg.class,
            delegatesTo(server.getRootConfig().getHTTPAuthorizationMechanism("HTTP OAuth2 File")));
        when(config.getAccessTokenDirectory()).thenReturn(directory.toString());
        Filter filter = new HttpOAuth2FileAuthorizationMechanism(config, server).getFilter();
        assertAccess(filter, Status.OK);
        admin.extendedRequest(newPasswordModifyExtendedRequest().setUserIdentity("dn:" + userDN)
            .setNewPassword("temporary".toCharArray()));
        assertAccess(filter, Status.FORBIDDEN);
        try (Connection user = newConnection(new InternalClientConnection(userDN)))
        {
          user.extendedRequest(newPasswordModifyExtendedRequest().setOldPassword("temporary".toCharArray())
              .setNewPassword("changed".toCharArray()));
        }
        assertAccess(filter, Status.OK);
      }
      finally
      {
        admin.delete(userDN.toString());
      }
    }
    finally
    {
      Files.deleteIfExists(token);
      Files.delete(directory);
    }
  }

  private static void assertAccess(Filter filter, Status expected) throws Exception
  {
    Request request = newRequest();
    request.getHeaders().put("Authorization", "Bearer policy-token");
    Context context = newLdapContext(request, entry -> mock(Connection.class));
    Response response = filter.filter(context, request,
        (ctx, req) -> Response.newResponsePromise(new Response(Status.OK))).getOrThrow();
    assertEquals(response.getStatus(), expected);
  }

  @Test
  public void grantsConnectionForUsableAccount() throws Exception
  {
    Entry entry = makeUser(policy.getName().toString(), "ds-pwp-account-disabled: false",
        "pwdChangedTime: " + GeneralizedTimeSyntax.format(System.currentTimeMillis()));
    IdentityMapper<?> mapper = mock(IdentityMapper.class);
    when(mapper.getEntryForID(USER_ID)).thenReturn(entry);
    InternalConnectionFactory connections = mock(InternalConnectionFactory.class);
    Connection connection = mock(Connection.class);
    when(connections.getAuthenticatedConnection(entry)).thenReturn(connection);
    Request request = newRequest();
    Context context = newContext(request, connections, AUTHZID_ID, USER_ID);

    Response response = newFilter(mapper).filter(context, request, (ctx, req) -> {
      assertSame(ctx.asContext(AuthenticatedConnectionContext.class).getConnection(), connection);
      return Response.newResponsePromise(new Response(Status.OK));
    }).getOrThrow();

    assertEquals(response.getStatus(), Status.OK);
    verify(connection).close();
  }

  @Test
  public void deniesConnectionForMissingDn() throws Exception
  {
    InternalConnectionFactory connections = mock(InternalConnectionFactory.class);
    when(connections.getAuthenticatedConnection(null)).thenReturn(mock(Connection.class));
    Request request = newRequest();
    Context context = newContext(request, connections, AUTHZID_DN, "uid=missing-policy-fixture,dc=example,dc=invalid");

    Response response = newFilter(mock(IdentityMapper.class)).filter(context, request,
        (ctx, req) -> Response.newResponsePromise(new Response(Status.OK))).getOrThrow();

    assertEquals(response.getStatus(), Status.UNAUTHORIZED);
    verifyZeroInteractions(connections);
  }

  @DataProvider
  public Object[][] serverErrorResultCodes()
  {
    return new Object[][] { { ResultCode.OTHER }, { ResultCode.AUTHORIZATION_DENIED } };
  }

  @Test(dataProvider = "serverErrorResultCodes")
  public void returnsGenericErrorWhenPasswordPolicyIsMissing(ResultCode serverErrorResultCode) throws Exception
  {
    String policyDn = "cn=Unregistered HTTP Policy,cn=Password Policies,cn=config";
    Entry entry = makeUser(policyDn, "ds-pwp-account-disabled: false",
        "pwdChangedTime: " + GeneralizedTimeSyntax.format(System.currentTimeMillis()));
    IdentityMapper<?> mapper = mock(IdentityMapper.class);
    when(mapper.getEntryForID(USER_ID)).thenReturn(entry);
    InternalConnectionFactory connections = mock(InternalConnectionFactory.class);
    Handler next = mock(Handler.class);
    Request request = newRequest();
    Context context = newContext(request, connections, AUTHZID_ID, USER_ID);

    ResultCode originalResultCode = DirectoryServer.getCoreConfigManager().getServerErrorResultCode();
    final Response response;
    try
    {
      setServerErrorResultCode(serverErrorResultCode);
      response = newFilter(mapper).filter(context, request, next).getOrThrow();
    }
    finally
    {
      setServerErrorResultCode(originalResultCode);
    }

    assertEquals(response.getStatus(), Status.INTERNAL_SERVER_ERROR);
    verifyZeroInteractions(connections, next);
    assertTrue(response.getCause() instanceof DirectoryException, "Expected the policy-loading exception");
    DirectoryException cause = (DirectoryException) response.getCause();
    assertEquals(cause.getResultCode(), serverErrorResultCode);
    assertTrue(cause.getMessage().contains(policyDn));
    assertTrue(cause.getMessage().contains(entry.getName().toString()));
    assertEquals(response.getEntity().getJson(),
        Map.of("code", 500, "reason", "Internal Server Error", "message", "Internal Server Error"));
  }

  private static void setServerErrorResultCode(ResultCode resultCode)
  {
    assertEquals(getRootConnection().processModify(newModifyRequest("cn=config")
        .addModification(REPLACE, "ds-cfg-server-error-result-code", String.valueOf(resultCode.intValue())))
        .getResultCode(), ResultCode.SUCCESS);
  }

  private Entry makeUser(String policyDn, String firstAttribute, String secondAttribute) throws Exception
  {
    return TestCaseUtils.makeEntry(
        "dn: uid=" + USER_ID + ",o=test",
        "objectClass: inetOrgPerson",
        "uid: " + USER_ID,
        "cn: Policy Fixture",
        "sn: Fixture",
        "ds-pwp-password-policy-dn: " + policyDn,
        firstAttribute,
        secondAttribute);
  }

  private static Request newRequest() throws Exception
  {
    return new Request().setUri("http://localhost/").setMethod("GET").setVersion("HTTP/1.1");
  }

  private static InternalProxyAuthzFilter newFilter(IdentityMapper<?> mapper)
  {
    return new InternalProxyAuthzFilter(mapper, DirectoryServer.getInstance().getServerContext().getSchema());
  }

  private static Context newContext(Request request, InternalConnectionFactory connections, String authzKey,
      String authzValue) throws Exception
  {
    return new SecurityContext(newLdapContext(request, connections), USER_ID, singletonMap(authzKey, authzValue));
  }

  private static Context newLdapContext(Request request, InternalConnectionFactory connections) throws Exception
  {
    Constructor<HttpLogContext> logContextConstructor =
        HttpLogContext.class.getDeclaredConstructor(Context.class, ServerContext.class, Request.class);
    logContextConstructor.setAccessible(true);
    Context logContext = logContextConstructor.newInstance(ClientContext.newInternalClientContext(new RootContext()),
        DirectoryServer.getInstance().getServerContext(), request);
    return new LDAPContext(logContext, connections);
  }
}
