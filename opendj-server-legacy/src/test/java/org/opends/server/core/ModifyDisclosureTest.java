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

import static org.forgerock.json.resource.PatchOperation.increment;
import static org.forgerock.json.resource.Requests.newPatchRequest;
import static org.forgerock.json.resource.Resources.newInternalConnection;
import static org.forgerock.opendj.ldap.ModificationType.*;
import static org.forgerock.opendj.ldap.ResultCode.*;
import static org.forgerock.opendj.ldap.requests.Requests.newModifyRequest;
import static org.forgerock.opendj.rest2ldap.Rest2Ldap.*;
import static org.forgerock.util.Options.defaultOptions;
import static org.opends.server.TestCaseUtils.*;
import static org.opends.server.protocols.internal.InternalClientConnection.getRootConnection;
import static org.testng.Assert.*;

import org.forgerock.json.resource.ForbiddenException;
import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.LDAPConnectionFactory;
import org.forgerock.opendj.ldap.LdapException;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.requests.ModifyRequest;
import org.forgerock.opendj.ldap.responses.Result;
import org.forgerock.opendj.rest2ldap.AuthenticatedConnectionContext;
import org.forgerock.opendj.rest2ldap.Rest2Ldap;
import org.forgerock.services.context.RootContext;
import org.opends.server.protocols.internal.InternalClientConnection;
import org.opends.server.types.AuthenticationInfo;
import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Access control for errors raised while preparing a Modify operation. */
@SuppressWarnings("javadoc")
public class ModifyDisclosureTest extends CoreTestCase
{
  private static final String TARGET = "cn=target,o=test";
  private static final String WRITER = "cn=writer,o=test";
  private static final String HIDDEN = "cn=hidden,o=test";
  private static final String VALUE = "private-text";
  private LDAPConnectionFactory factory;
  private Connection connection;

  @BeforeClass
  public void setUp() throws Exception
  {
    initializeTestBackend(true);
    addEntries(
        "dn: " + WRITER,
        "objectClass: person",
        "cn: writer",
        "sn: Writer",
        "userPassword: password",
        "",
        "dn: " + TARGET,
        "objectClass: inetOrgPerson",
        "cn: target",
        "sn: Target",
        "employeeType: private",
        "description: " + VALUE,
        "aci: (targetattr=\"description||employeeNumber\")(targetfilter=\"(employeeType=private)\")"
            + "(version 3.0; acl \"Hidden attributes\"; deny(read) userdn=\"ldap:///anyone\";)",
        "aci: (targetattr=\"description||employeeType||sn||employeeNumber||telephoneNumber\")"
            + "(version 3.0; acl \"Writer\"; allow(write) userdn=\"ldap:///" + WRITER + "\";)",
        "",
        "dn: " + HIDDEN,
        "objectClass: person",
        "cn: hidden",
        "sn: Hidden",
        "description: " + VALUE,
        "aci: (targetattr=\"*||+\")(targetfilter=\"(sn=Hidden)\")"
            + "(version 3.0; acl \"Hidden entry\"; deny(all) userdn=\"ldap:///anyone\";)");
    factory = new LDAPConnectionFactory("localhost", getServerLdapPort());
  }

  @AfterClass
  public void tearDown() throws Exception
  {
    factory.close();
    clearMemoryBackend(TEST_BACKEND_ID);
  }

  @BeforeMethod
  public void connect() throws Exception
  {
    connection = factory.getConnection();
  }

  @AfterMethod
  public void disconnect()
  {
    connection.close();
  }

  private String assertRejected(ModifyRequest request, ResultCode expected)
  {
    Result result = expectThrows(LdapException.class, () -> connection.modify(request)).getResult();
    assertEquals(result.getResultCode(), expected);
    assertFalse(result.getDiagnosticMessage().contains(VALUE));
    return result.getDiagnosticMessage();
  }

  @Test
  public void deniedChangesHaveTheSameResponse() throws Exception
  {
    assertNull(connection.readEntry(TARGET, "description").getAttribute("description"));
    String denied = assertRejected(newModifyRequest(TARGET).addModification(REPLACE, "description", "other"),
        INSUFFICIENT_ACCESS_RIGHTS);
    assertEquals(assertRejected(newModifyRequest(TARGET).addModification(INCREMENT, "description", "1"),
        INSUFFICIENT_ACCESS_RIGHTS), denied);
    assertEquals(assertRejected(newModifyRequest(TARGET).addModification(ADD, "description", VALUE),
        INSUFFICIENT_ACCESS_RIGHTS), denied);
    assertEquals(assertRejected(newModifyRequest(TARGET).addModification(DELETE, "description", VALUE),
        INSUFFICIENT_ACCESS_RIGHTS), denied);
    assertEquals(assertRejected(newModifyRequest(TARGET).addModification(DELETE, "description", "other"),
        INSUFFICIENT_ACCESS_RIGHTS), denied);
    assertEquals(assertRejected(newModifyRequest(TARGET).addModification(DELETE, "employeeNumber"),
        INSUFFICIENT_ACCESS_RIGHTS), denied);
  }

  @Test
  public void hiddenEntryRemainsHidden()
  {
    assertRejected(newModifyRequest(HIDDEN).addModification(INCREMENT, "description", "1"), NO_SUCH_OBJECT);
  }

  @DataProvider
  public Object[][] absentIncrementAccess()
  {
    // Both attributes are absent on TARGET. Only telephoneNumber is readable. WRITER can write both.
    return new Object[][] {
      { TARGET, "employeeNumber", null, INSUFFICIENT_ACCESS_RIGHTS },
      { TARGET, "employeeNumber", WRITER, INSUFFICIENT_ACCESS_RIGHTS },
      { TARGET, "telephoneNumber", null, CONSTRAINT_VIOLATION },
      { TARGET, "telephoneNumber", WRITER, CONSTRAINT_VIOLATION },
      { HIDDEN, "telephoneNumber", null, NO_SUCH_OBJECT }
    };
  }

  @Test(dataProvider = "absentIncrementAccess")
  public void incrementOfAbsentAttributeRespectsReadAccess(String dn, String attribute, String bindDN,
      ResultCode expected) throws Exception
  {
    if (bindDN != null)
    {
      connection.bind(bindDN, "password".toCharArray());
    }
    String diagnostic = assertRejected(newModifyRequest(dn).addModification(INCREMENT, attribute, "1"), expected);
    assertEquals(diagnostic.contains(attribute), expected == CONSTRAINT_VIOLATION, diagnostic);
  }

  @Test
  public void hiddenEntryPreservesOnlyTheMaskedResultCode()
  {
    InternalClientConnection anonymous = new InternalClientConnection(new AuthenticationInfo());
    ModifyOperation result = anonymous.processModify(
        newModifyRequest(HIDDEN).addModification(DELETE, "telephoneNumber"));
    assertEquals(result.getResultCode(), NO_SUCH_OBJECT);
    assertEquals(result.getMaskedResultCode(), NO_SUCH_ATTRIBUTE);
    assertNull(result.getMaskedErrorMessage());
    assertFalse(result.getErrorMessage().toString().contains("telephoneNumber"));
  }

  @Test
  public void deniedWriteCannotChangeEntryVisibility()
  {
    assertRejected(newModifyRequest(HIDDEN).addModification(REPLACE, "sn", "Visible"), NO_SUCH_OBJECT);
  }

  @Test
  public void writeDoesNotGrantRead() throws Exception
  {
    connection.bind(WRITER, "password".toCharArray());
    assertRejected(newModifyRequest(TARGET).addModification(INCREMENT, "description", "1"),
        INSUFFICIENT_ACCESS_RIGHTS);
    assertEquals(connection.modify(newModifyRequest(TARGET).addModification(REPLACE, "description", VALUE))
        .getResultCode(), SUCCESS);
    assertRejected(newModifyRequest(TARGET).addModification(DELETE, "sn", "other"), NO_SUCH_ATTRIBUTE);
  }

  @Test
  public void disclosureUsesTheOriginalEntry() throws Exception
  {
    connection.bind(WRITER, "password".toCharArray());
    assertRejected(newModifyRequest(TARGET).addModification(REPLACE, "employeeType", "public")
        .addModification(INCREMENT, "description", "1"), INSUFFICIENT_ACCESS_RIGHTS);
    assertEquals(DirectoryServer.getEntry(DN.valueOf(TARGET)).parseAttribute("employeeType").asString(), "private");
  }

  @Test
  public void aLaterErrorCannotConfirmAnEarlierHiddenChange()
  {
    assertRejected(newModifyRequest(TARGET).addModification(DELETE, "description", VALUE)
        .addModification(DELETE, "sn", "other"), INSUFFICIENT_ACCESS_RIGHTS);
  }

  @Test
  public void restPatchRespectsReadAccess() throws Exception
  {
    connection.bind(WRITER, "password".toCharArray());
    Rest2Ldap api = rest2Ldap(defaultOptions(),
        resource("api").subResource(collectionOf("person").dnTemplate("o=test").useClientDnNaming("cn")),
        resource("person").objectClasses("top", "person")
            .property("_id", simple("cn").isRequired(true))
            .property("description", simple("description")));
    try (org.forgerock.json.resource.Connection rest = newInternalConnection(api.newRequestHandlerFor("api")))
    {
      AuthenticatedConnectionContext context = new AuthenticatedConnectionContext(new RootContext(), connection);
      ForbiddenException denied = expectThrows(ForbiddenException.class,
          () -> rest.patch(context, newPatchRequest("/target", increment("/description", 1))));
      assertFalse(denied.getMessage().contains(VALUE));
    }
  }

  @Test
  public void passThroughPolicyKeepsLocalPasswordPrivate() throws Exception
  {
    String policy = "Modify Disclosure Test";
    dsconfig("create-password-policy", "--type", "ldap-pass-through", "--policy-name", policy,
        "--set", "primary-remote-ldap-server:localhost:1", "--set", "mapping-policy:unmapped");
    try
    {
      String dn = "cn=local,o=test";
      addEntry("dn: " + dn, "objectClass: person", "cn: local", "sn: Local", "userPassword: " + VALUE,
          "ds-pwp-password-policy-dn: cn=" + policy + ",cn=Password Policies,cn=config");
      assertRejected(newModifyRequest(dn).addModification(INCREMENT, "userPassword", "1"),
          INSUFFICIENT_ACCESS_RIGHTS);
    }
    finally
    {
      dsconfig("delete-password-policy", "--policy-name", policy);
    }
  }

  @Test
  public void evenPrivilegedDiagnosticsOmitTheOperand()
  {
    ModifyOperation result = getRootConnection().processModify(
        newModifyRequest(TARGET).addModification(INCREMENT, "description", "1"));
    assertEquals(result.getResultCode(), INVALID_ATTRIBUTE_SYNTAX);
    assertTrue(result.getErrorMessage().toString().contains("description"));
    assertFalse(result.getErrorMessage().toString().contains(VALUE));
  }
}
