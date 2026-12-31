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

import static org.forgerock.opendj.ldap.ModificationType.ADD;
import static org.forgerock.opendj.ldap.ModificationType.REPLACE;
import static org.forgerock.opendj.ldap.ResultCode.*;
import static org.forgerock.opendj.ldap.requests.Requests.*;
import static org.opends.server.TestCaseUtils.*;
import static org.opends.server.protocols.internal.InternalClientConnection.*;
import static org.opends.server.types.OperationType.MODIFY_DN;
import static org.testng.Assert.*;

import java.util.Collections;

import org.forgerock.opendj.ldap.AVA;
import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.LDAPConnectionFactory;
import org.forgerock.opendj.ldap.LdapException;
import org.forgerock.opendj.ldap.RDN;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.controls.Control;
import org.forgerock.opendj.ldap.controls.ProxiedAuthV1RequestControl;
import org.forgerock.opendj.ldap.controls.ProxiedAuthV2RequestControl;
import org.forgerock.opendj.ldap.requests.ModifyDNRequest;
import org.opends.server.plugins.ShortCircuitPlugin;
import org.opends.server.schema.SchemaHandler;
import org.opends.server.types.Entry;
import org.opends.server.types.operation.PreOperationModifyDNOperation;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Checks the privileges required in addition to write access for implicit RDN changes. */
@SuppressWarnings("javadoc")
public class ModifyDNPrivilegeTest extends CoreTestCase
{
  private static final String WRITER = "cn=writer,o=test";
  private static final String ADMIN = "cn=admin,o=test";
  private static final DN TARGET = DN.valueOf("cn=target,ou=people,o=test");
  private static final String ACI = "(targetattr=\"description\")(version 3.0; acl \"Test\"; "
      + "allow(read) userdn=\"ldap:///self\";)";
  private LDAPConnectionFactory factory;

  @BeforeClass
  public void setUp() throws Exception
  {
    startServer();
    factory = new LDAPConnectionFactory("localhost", getServerLdapPort());
  }

  @BeforeMethod
  public void createEntries() throws Exception
  {
    initializeTestBackend(true);
    addEntries(
        "dn: " + WRITER,
        "objectClass: person",
        "cn: writer",
        "sn: Writer",
        "userPassword: password",
        "aci: (targetattr=\"*||+\")(version 3.0; acl \"Proxy\"; allow(proxy) userdn=\"ldap:///" + ADMIN + "\";)",
        "",
        "dn: " + ADMIN,
        "objectClass: person",
        "cn: admin",
        "sn: Admin",
        "userPassword: password",
        "ds-privilege-name: privilege-change",
        "ds-privilege-name: password-reset",
        "ds-privilege-name: proxied-auth",
        "",
        "dn: ou=people,o=test",
        "objectClass: organizationalUnit",
        "ou: people",
        "aci: (targetattr=\"*||+\")(version 3.0; acl \"Write\"; allow(write,read,search) userdn=\"ldap:///all\";)",
        "",
        "dn: " + TARGET,
        "objectClass: inetOrgPerson",
        "objectClass: authPasswordObject",
        "objectClass: extensibleObject",
        "cn: target",
        "sn: Target");
  }

  @AfterClass
  public void tearDown() throws Exception
  {
    factory.close();
    clearMemoryBackend(TEST_BACKEND_ID);
  }

  @DataProvider
  public Object[][] administrativeAttributes()
  {
    return new Object[][] {
      { "ds-privilege-name", "config-read", "privilege-change" },
      { "aci", ACI, "modify-acl" }
    };
  }

  @Test(dataProvider = "administrativeAttributes")
  public void requireSamePrivilegeForModifyAndRename(String type, String value, String privilege)
      throws Exception
  {
    String delegate = "cn=delegate,o=test";
    addEntry("dn: " + delegate, "objectClass: person", "cn: delegate", "sn: Delegate",
        "userPassword: password", "ds-privilege-name: " + privilege);
    RDN rdn = new RDN(new AVA("uid", "renamed"), new AVA(type, value));
    DN renamed = TARGET.parent().child(rdn);
    try (Connection connection = factory.getConnection())
    {
      connection.bind(WRITER, "password".toCharArray());
      LdapException failure = expectThrows(LdapException.class,
          () -> connection.modify(newModifyRequest(TARGET).addModification(ADD, type, value)));
      assertEquals(failure.getResult().getResultCode(), INSUFFICIENT_ACCESS_RIGHTS);

      ModifyDNRequest rename = newModifyDNRequest(TARGET, rdn).setDeleteOldRDN(false);
      String preOperation = "PreOperation";
      // A zero limit counts calls without interrupting the rename.
      ShortCircuitPlugin.registerShortCircuit(MODIFY_DN, preOperation, OTHER.intValue(), 0, 0,
          op -> TARGET.equals(((PreOperationModifyDNOperation) op).getEntryDN()));
      try
      {
        assertDenied(connection, rename, INSUFFICIENT_ACCESS_RIGHTS);
        assertEquals(ShortCircuitPlugin.getShortCircuitCount(MODIFY_DN, preOperation), 0);

        connection.bind(delegate, "password".toCharArray());
        connection.modifyDN(rename);
        assertEquals(ShortCircuitPlugin.getShortCircuitCount(MODIFY_DN, preOperation), 1);
      }
      finally
      {
        ShortCircuitPlugin.deregisterShortCircuit(MODIFY_DN, preOperation);
      }

      ModifyDNRequest restore = newModifyDNRequest(renamed, TARGET.rdn()).setDeleteOldRDN(true);
      connection.bind(WRITER, "password".toCharArray());
      assertDenied(connection, restore, INSUFFICIENT_ACCESS_RIGHTS);
      connection.bind(delegate, "password".toCharArray());
      connection.modifyDN(restore);
      assertTrue(DirectoryServer.entryExists(TARGET));
    }
  }

  @Test
  public void privilegeDoesNotReplaceWriteAccess() throws Exception
  {
    DN outside = DN.valueOf("cn=outside,o=test");
    addEntry("dn: " + outside, "objectClass: person", "cn: outside", "sn: Outside",
        "aci: (targetattr=\"*||+\")(version 3.0; acl \"Read only\"; allow(read,search) userdn=\"ldap:///all\";)");
    try (Connection connection = factory.getConnection())
    {
      connection.bind(ADMIN, "password".toCharArray());
      assertDenied(connection, newModifyDNRequest(outside, new RDN("ds-privilege-name", "config-read"))
          .setDeleteOldRDN(false), INSUFFICIENT_ACCESS_RIGHTS);
    }
  }

  @Test
  public void passwordValuesMustGoThroughPasswordProcessing() throws Exception
  {
    try (Connection connection = factory.getConnection())
    {
      for (String user : new String[] { WRITER, ADMIN })
      {
        connection.bind(user, "password".toCharArray());
        for (String type : new String[] { "userPassword", "2.5.4.35", "authPassword" })
        {
          assertDenied(connection, newModifyDNRequest(TARGET, new RDN(type, "test$fixture$value"))
              .setDeleteOldRDN(false), CONSTRAINT_VIOLATION);
        }
      }
      connection.modify(newModifyRequest(TARGET).addModification(REPLACE, "userPassword", "updated"));
    }
  }

  @Test
  public void rejectCustomPasswordAttribute() throws Exception
  {
    SchemaHandler schema = DirectoryServer.getInstance().getServerContext().getSchemaHandler();
    String oid = "1.3.6.1.4.1.32473.1.5";
    schema.updateSchema(builder -> builder.addAttributeType("( " + oid
        + " NAME 'renameTestPassword' SYNTAX 1.3.6.1.4.1.26027.1.3.1 )", false));
    try (Connection connection = factory.getConnection())
    {
      connection.bind(ADMIN, "password".toCharArray());
      assertDenied(connection, newModifyDNRequest(TARGET, new RDN("renameTestPassword", "fixture"))
          .setDeleteOldRDN(false), CONSTRAINT_VIOLATION);
    }
    finally
    {
      schema.updateSchema(builder -> builder.removeAttributeType(oid));
    }
  }

  @Test
  public void checkEffectiveIdentityForProxiedRenames() throws Exception
  {
    try (Connection connection = factory.getConnection())
    {
      connection.bind(ADMIN, "password".toCharArray());
      for (Control proxy : new Control[] {
          ProxiedAuthV1RequestControl.newControl(WRITER), ProxiedAuthV2RequestControl.newControl("dn:" + WRITER) })
      {
        assertDenied(connection, newModifyDNRequest(TARGET, new RDN("ds-privilege-name", "config-read"))
            .setDeleteOldRDN(false).addControl(proxy), INSUFFICIENT_ACCESS_RIGHTS);
        // A denial caused by the proxy control itself would also prevent this ordinary rename.
        RDN ordinary = new RDN("uid", "renamed");
        connection.modifyDN(newModifyDNRequest(TARGET, ordinary).setDeleteOldRDN(false).addControl(proxy));
        connection.modifyDN(newModifyDNRequest(TARGET.parent().child(ordinary), TARGET.rdn())
            .setDeleteOldRDN(true).addControl(proxy));
      }
    }
  }

  @Test
  public void retainedPrivilegeIsNotAChange() throws Exception
  {
    try (Connection connection = factory.getConnection())
    {
      connection.bind(ADMIN, "password".toCharArray());
      RDN first = RDN.valueOf("uid=first+ds-privilege-name=config-read");
      connection.modifyDN(newModifyDNRequest(TARGET, first).setDeleteOldRDN(false));
      connection.bind(WRITER, "password".toCharArray());
      RDN second = RDN.valueOf("uid=second+ds-privilege-name=config-read");
      connection.modifyDN(newModifyDNRequest(TARGET.parent().child(first), second).setDeleteOldRDN(true));
      assertTrue(DirectoryServer.entryExists(TARGET.parent().child(second)));
    }
  }

  @Test
  public void replayIsPreservedAndPasswordRemovalRequiresResetPrivilege() throws Exception
  {
    RDN legacy = new RDN("userPassword", "fixture");
    ModifyDNOperationBasis replay = new ModifyDNOperationBasis(getRootConnection(), nextOperationID(),
        nextMessageID(), Collections.emptyList(), TARGET, legacy, false, null);
    replay.setSynchronizationOperation(true);
    replay.run();
    assertEquals(replay.getResultCode(), SUCCESS);
    ModifyDNRequest restore = newModifyDNRequest(TARGET.parent().child(legacy), TARGET.rdn()).setDeleteOldRDN(true);
    try (Connection connection = factory.getConnection())
    {
      connection.bind(WRITER, "password".toCharArray());
      assertDenied(connection, restore, INSUFFICIENT_ACCESS_RIGHTS);
      connection.bind(ADMIN, "password".toCharArray());
      connection.modifyDN(restore);
      assertTrue(DirectoryServer.entryExists(TARGET));
    }
  }

  private void assertDenied(Connection connection, ModifyDNRequest request, ResultCode code) throws Exception
  {
    // Exclude virtual attributes when comparing stored values.
    Entry original = DirectoryServer.getEntry(request.getName()).duplicate(false);
    LdapException failure = expectThrows(LdapException.class, () -> connection.modifyDN(request));
    assertEquals(failure.getResult().getResultCode(), code, failure.getMessage());
    assertEquals(DirectoryServer.getEntry(request.getName()).duplicate(false), original);
    assertFalse(DirectoryServer.entryExists(request.getName().parent().child(request.getNewRDN())));
  }
}
