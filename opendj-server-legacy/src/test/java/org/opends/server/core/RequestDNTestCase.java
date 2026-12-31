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
 * Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.core;

import static org.forgerock.opendj.ldap.requests.Requests.newCompareRequest;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.opends.server.schema.SchemaConstants.SYNTAX_DIRECTORY_STRING_OID;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertThrows;

import org.forgerock.opendj.ldap.ByteString;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.SearchScope;
import org.forgerock.opendj.ldap.schema.MatchingRuleImpl;
import org.forgerock.opendj.ldap.schema.Schema;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.protocols.internal.InternalClientConnection;
import org.opends.server.schema.SchemaHandler;
import org.opends.server.tools.RemoteConnection;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Checks the DN limits through the server operation entry points. */
public class RequestDNTestCase extends DirectoryServerTestCase
{
  private static final String SUFFIX = "dc=example,dc=com";
  private static final String AT_NORMALIZED_LIMIT = "testId=a,testId=b";
  private static final String ABOVE_NORMALIZED_LIMIT = AT_NORMALIZED_LIMIT + "," + SUFFIX;
  private Schema originalSchema;

  @BeforeClass
  public void setUp() throws Exception
  {
    TestCaseUtils.startServer();
    TestCaseUtils.clearBackend("userRoot", SUFFIX);

    // Give each testId RDN a fixed encoded size of 512 KiB, including the separator and "testid=".
    final MatchingRuleImpl rule = mock(MatchingRuleImpl.class);
    when(rule.normalizeAttributeValue(any(), any())).thenReturn(ByteString.valueOfUtf8("a".repeat(512 * 1024 - 8)));
    final SchemaHandler handler = DirectoryServer.getInstance().getServerContext().getSchemaHandler();
    originalSchema = handler.getSchema();
    handler.updateSchema(builder -> builder
        .buildMatchingRule("1.3.6.1.4.1.32473.1").names("testIdMatch")
        .syntaxOID(SYNTAX_DIRECTORY_STRING_OID).implementation(rule).addToSchema()
        .buildAttributeType("1.3.6.1.4.1.32473.2").names("testId")
        .syntax(SYNTAX_DIRECTORY_STRING_OID).equalityMatchingRule("testIdMatch").addToSchema());
  }

  @AfterClass(alwaysRun = true)
  public void restoreSchema() throws Exception
  {
    if (originalSchema != null)
    {
      DirectoryServer.getInstance().getServerContext().getSchemaHandler().updateSchema(originalSchema);
    }
  }

  @Test
  public void requestDNUsesNonStrictServerSchema()
  {
    assertEquals(RequestDN.decodeBeforeAuthentication("unregisteredId=abc").toString(), "unregisteredId=abc");
    assertEquals(RequestDN.decodeBeforeAuthentication(AT_NORMALIZED_LIMIT).toNormalizedByteString().length(), 1 << 20);
  }

  @Test
  public void searchRejectsCombinedNormalizedSize() throws Exception
  {
    try (RemoteConnection connection = new RemoteConnection("127.0.0.1", TestCaseUtils.getServerLdapPort()))
    {
      assertSearchRejected(connection, ABOVE_NORMALIZED_LIMIT);
      connection.bind("cn=Directory Manager", "password");
      assertSearchRejected(connection, ABOVE_NORMALIZED_LIMIT);
    }
  }

  private void assertSearchRejected(RemoteConnection connection, String baseDN) throws Exception
  {
    connection.search(baseDN, SearchScope.BASE_OBJECT, "(objectClass=*)");
    assertEquals(connection.readMessage().getSearchResultDoneProtocolOp().getResultCode(),
        ResultCode.INVALID_DN_SYNTAX.intValue());
  }

  @Test
  public void bindRejectsCombinedNormalizedSize()
  {
    final BindOperation bind = InternalClientConnection.getRootConnection()
        .processSimpleBind(ABOVE_NORMALIZED_LIMIT, "unused");
    assertEquals(bind.getResultCode(), ResultCode.INVALID_CREDENTIALS);
    assertNull(bind.getBindDN());
  }

  @Test
  public void modifyDNDestinationChecksCombinedNormalizedSize()
  {
    RequestDN.checkModifyDNDestination(DN.valueOf(AT_NORMALIZED_LIMIT));
    final DN rejected = DN.valueOf(ABOVE_NORMALIZED_LIMIT);
    // A previously computed key must not exempt the destination from the limit.
    rejected.toNormalizedByteString();
    assertThrows(RequestDN.LimitExceededException.class, () -> RequestDN.checkModifyDNDestination(rejected));
  }

  @DataProvider
  public Object[][] dnLimits()
  {
    return dnLimits(16 * 1024, 128);
  }

  @DataProvider
  public Object[][] authenticatedDnLimits()
  {
    return dnLimits(128 * 1024, 1024);
  }

  private Object[][] dnLimits(int maxBytes, int maxRdns)
  {
    final String depthBoundary = "ou=unit,".repeat(maxRdns - 2) + SUFFIX;
    final String lengthBoundary = "cn=x" + "é".repeat((maxBytes - 5 - SUFFIX.length()) / 2) + "," + SUFFIX;
    return new Object[][] {
        {depthBoundary, "ou=child," + depthBoundary},
        {lengthBoundary, "cn=x" + lengthBoundary.substring(3)}
    };
  }

  @Test(dataProvider = "dnLimits")
  public void searchChecksBaseDNLimits(String allowedDN, String rejectedDN) throws Exception
  {
    try (RemoteConnection connection = new RemoteConnection("127.0.0.1", TestCaseUtils.getServerLdapPort()))
    {
      connection.search(allowedDN, SearchScope.BASE_OBJECT, "(objectClass=*)");
      assertEquals(connection.readMessage().getSearchResultDoneProtocolOp().getResultCode(),
          ResultCode.NO_SUCH_OBJECT.intValue());

      assertSearchRejected(connection, rejectedDN);
    }
  }

  @Test(dataProvider = "dnLimits")
  public void authenticatedSearchCanAddressDNsAboveTheUnauthenticatedLimits(String allowedDN, String longerDN)
      throws Exception
  {
    try (RemoteConnection connection = new RemoteConnection("127.0.0.1", TestCaseUtils.getServerLdapPort()))
    {
      connection.bind("cn=Directory Manager", "password");
      connection.search(longerDN, SearchScope.BASE_OBJECT, "(objectClass=*)");
      assertEquals(connection.readMessage().getSearchResultDoneProtocolOp().getResultCode(),
          ResultCode.NO_SUCH_OBJECT.intValue());
    }
  }

  @Test(dataProvider = "authenticatedDnLimits")
  public void authenticatedSearchChecksBaseDNLimits(String allowedDN, String rejectedDN) throws Exception
  {
    try (RemoteConnection connection = new RemoteConnection("127.0.0.1", TestCaseUtils.getServerLdapPort()))
    {
      connection.bind("cn=Directory Manager", "password");
      connection.search(allowedDN, SearchScope.BASE_OBJECT, "(objectClass=*)");
      assertEquals(connection.readMessage().getSearchResultDoneProtocolOp().getResultCode(),
          ResultCode.NO_SUCH_OBJECT.intValue());

      assertSearchRejected(connection, rejectedDN);
    }
  }

  @Test(dataProvider = "authenticatedDnLimits")
  public void modifyDNDestinationChecksAuthenticatedLimits(String allowedDN, String rejectedDN)
  {
    RequestDN.checkModifyDNDestination(DN.valueOf(allowedDN));

    final DN rejected = DN.valueOf(rejectedDN);
    assertThrows(RequestDN.LimitExceededException.class, () -> RequestDN.checkModifyDNDestination(rejected));
  }

  @Test(dataProvider = "dnLimits")
  public void bindChecksBindDNLimits(String allowedDN, String rejectedDN)
  {
    final InternalClientConnection connection = InternalClientConnection.getRootConnection();
    final BindOperation allowed = connection.processSimpleBind(allowedDN, "unused");
    assertEquals(allowed.getResultCode(), ResultCode.INVALID_CREDENTIALS);
    assertNotNull(allowed.getBindDN());

    final BindOperation rejected = connection.processSimpleBind(rejectedDN, "unused");
    assertEquals(rejected.getResultCode(), ResultCode.INVALID_CREDENTIALS);
    assertNull(rejected.getBindDN());
  }

  @Test(dataProvider = "dnLimits")
  public void compareChecksEntryDNLimits(String allowedDN, String rejectedDN) throws Exception
  {
    try (RemoteConnection connection = new RemoteConnection("127.0.0.1", TestCaseUtils.getServerLdapPort()))
    {
      assertEquals(connection.compare(newCompareRequest(allowedDN, "cn", "unused"), false)
          .getCompareResponseProtocolOp().getResultCode(), ResultCode.NO_SUCH_OBJECT.intValue());

      assertEquals(connection.compare(newCompareRequest(rejectedDN, "cn", "unused"), false)
          .getCompareResponseProtocolOp().getResultCode(), ResultCode.INVALID_DN_SYNTAX.intValue());
    }
  }
}
