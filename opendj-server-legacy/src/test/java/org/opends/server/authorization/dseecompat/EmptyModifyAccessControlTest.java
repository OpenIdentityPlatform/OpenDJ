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
package org.opends.server.authorization.dseecompat;

import static org.forgerock.opendj.ldap.ModificationType.*;
import static org.forgerock.opendj.ldap.ResultCode.*;
import static org.forgerock.opendj.ldap.controls.GenericControl.newControl;
import static org.forgerock.opendj.ldap.requests.Requests.newModifyRequest;
import static org.opends.server.types.OperationType.MODIFY;
import static org.opends.server.util.ServerConstants.OID_PERMISSIVE_MODIFY_CONTROL;
import static org.testng.Assert.*;

import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.Entry;
import org.forgerock.opendj.ldap.LDAPConnectionFactory;
import org.forgerock.opendj.ldap.LdapException;
import org.forgerock.opendj.ldap.ModificationType;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.requests.ModifyRequest;
import org.opends.server.TestCaseUtils;
import org.opends.server.plugins.ShortCircuitPlugin;
import org.opends.server.types.operation.PreOperationModifyOperation;
import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Checks authorization when a modification has no old or new values to evaluate. */
@SuppressWarnings("javadoc")
public class EmptyModifyAccessControlTest extends AciTestCase
{
  private static final DN TARGET = DN.valueOf("cn=target,o=test");
  private static final String WRITER = "cn=writer,o=test";
  private static final String READER = "cn=reader,o=test";
  private LDAPConnectionFactory factory;
  private Connection admin;

  @BeforeClass
  public void connect() throws Exception
  {
    factory = new LDAPConnectionFactory("localhost", TestCaseUtils.getServerLdapPort());
    admin = factory.getConnection();
    admin.bind(DIR_MGR_DN, PWD.toCharArray());
    TestCaseUtils.initializeTestBackend(true);
    TestCaseUtils.addEntries(
        "dn: " + READER,
        "objectClass: person",
        "cn: reader",
        "sn: Reader",
        "userPassword: password",
        "",
        "dn: " + WRITER,
        "objectClass: person",
        "cn: writer",
        "sn: Writer",
        "userPassword: password");
  }

  @AfterClass(alwaysRun = true)
  public void disconnect()
  {
    if (admin != null)
    {
      admin.close();
    }
    if (factory != null)
    {
      factory.close();
    }
  }

  @BeforeMethod
  public void createTarget() throws Exception
  {
    TestCaseUtils.addEntry(
        "dn: " + TARGET,
        "objectClass: inetOrgPerson",
        "cn: target",
        "sn: Target",
        "description: Original",
        "aci: (targetattr=\"mail||description\")(version 3.0; acl \"Writer\"; "
            + "allow(write) userdn=\"ldap:///" + WRITER + "\";)");
    // Seed the operational attributes with a different modifier before checking for changes.
    admin.modify(newModifyRequest(TARGET).addModification(REPLACE, "sn", "Updated"));
  }

  @AfterMethod(alwaysRun = true)
  public void deleteTarget() throws Exception
  {
    // An LDAP delete also removes the cached ACIs for this DN.
    admin.delete(TARGET.toString());
  }

  private Entry snapshot() throws LdapException
  {
    Entry entry = admin.readEntry(TARGET, "*", "modifiersName", "modifyTimestamp", "etag");
    assertNotNull(entry.getAttribute("modifiersName"));
    assertNotNull(entry.getAttribute("modifyTimestamp"));
    assertNotNull(entry.getAttribute("etag"));
    return entry;
  }

  private void assertRejected(Connection client, ModifyRequest request, ResultCode expected) throws Exception
  {
    Entry before = snapshot();
    LdapException failure = expectThrows(LdapException.class, () -> client.modify(request));
    assertEquals(failure.getResult().getResultCode(), expected);
    assertEquals(snapshot(), before);
  }

  @DataProvider
  public Object[][] emptyChanges()
  {
    return new Object[][] {
      { REPLACE, "mail" },
      { REPLACE, "description;lang-en" },
      { DELETE, "mail" }
    };
  }

  private static ModifyRequest emptyChange(ModificationType type, String attribute)
  {
    ModifyRequest request = newModifyRequest(TARGET).addModification(type, attribute);
    if (type == DELETE)
    {
      request.addControl(newControl(OID_PERMISSIVE_MODIFY_CONTROL));
    }
    return request;
  }

  @Test(dataProvider = "emptyChanges")
  public void emptyChangeRequiresWrite(ModificationType type, String attribute) throws Exception
  {
    try (Connection client = factory.getConnection())
    {
      assertRejected(client, emptyChange(type, attribute), INSUFFICIENT_ACCESS_RIGHTS);
      client.bind(READER, PWD.toCharArray());
      assertRejected(client, emptyChange(type, attribute), INSUFFICIENT_ACCESS_RIGHTS);
    }
  }

  @Test(dataProvider = "emptyChanges")
  public void authorizedEmptyChangesStillSucceed(ModificationType type, String attribute) throws Exception
  {
    try (Connection client = factory.getConnection())
    {
      client.bind(WRITER, PWD.toCharArray());
      assertEquals(client.modify(emptyChange(type, attribute)).getResultCode(), SUCCESS);
      assertEquals(admin.modify(emptyChange(type, attribute)).getResultCode(), SUCCESS);
    }
  }

  @Test
  public void hiddenEntryStaysHidden() throws Exception
  {
    admin.modify(newModifyRequest(TARGET).addModification(ADD, "aci",
        "(targetattr=\"*||+\")(version 3.0; acl \"Hidden\"; deny(all) userdn=\"ldap:///anyone\";)"));
    try (Connection client = factory.getConnection())
    {
      assertRejected(client, emptyChange(REPLACE, "mail"), NO_SUCH_OBJECT);
    }
  }

  @Test
  public void mixedModifyIsAtomic() throws Exception
  {
    try (Connection client = factory.getConnection())
    {
      client.bind(WRITER, PWD.toCharArray());
      assertRejected(client, newModifyRequest(TARGET)
          .addModification(REPLACE, "description", "Changed")
          .addModification(REPLACE, "employeeNumber"), INSUFFICIENT_ACCESS_RIGHTS);
      assertRejected(client, newModifyRequest(TARGET)
          .addModification(REPLACE, "employeeNumber")
          .addModification(REPLACE, "description", "Changed"), INSUFFICIENT_ACCESS_RIGHTS);
      assertEquals(client.modify(newModifyRequest(TARGET)
          .addModification(REPLACE, "description", "Changed")).getResultCode(), SUCCESS);
    }
  }

  @Test
  public void denialPrecedesPlugins() throws Exception
  {
    String phase = "PreOperation";
    try (Connection client = factory.getConnection())
    {
      // Count only modifications to this entry without interrupting them.
      ShortCircuitPlugin.registerShortCircuit(MODIFY, phase, OTHER.intValue(), 0, 0,
          op -> TARGET.equals(((PreOperationModifyOperation) op).getEntryDN()));
      try
      {
        assertRejected(client, emptyChange(REPLACE, "mail"), INSUFFICIENT_ACCESS_RIGHTS);
        assertEquals(ShortCircuitPlugin.getShortCircuitCount(MODIFY, phase), 0);
        client.bind(WRITER, PWD.toCharArray());
        client.modify(emptyChange(REPLACE, "mail"));
        assertEquals(ShortCircuitPlugin.getShortCircuitCount(MODIFY, phase), 1);
      }
      finally
      {
        ShortCircuitPlugin.deregisterShortCircuit(MODIFY, phase);
      }
    }
  }

  @Test
  public void selfWriteStillApplies() throws Exception
  {
    try (Connection client = factory.getConnection())
    {
      client.bind(READER, PWD.toCharArray());
      assertEquals(client.modify(newModifyRequest(READER)
          .addModification(REPLACE, "telephoneNumber")).getResultCode(), SUCCESS);
    }
  }

  private void grantFilteredWrite() throws LdapException
  {
    admin.modify(newModifyRequest(TARGET).addModification(ADD, "aci",
        "(targattrfilters=\"add=mail:(mail=allowed@example.com),del=mail:(mail=allowed@example.com)\")"
            + "(version 3.0; acl \"Filtered write\"; allow(write) userdn=\"ldap:///" + READER + "\";)"));
  }

  @Test
  public void existingValuesKeepTheirChecks() throws Exception
  {
    grantFilteredWrite();
    admin.modify(newModifyRequest(TARGET)
        .addModification(REPLACE, "mail", "allowed@example.com", "other@example.com"));
    try (Connection client = factory.getConnection())
    {
      client.bind(READER, PWD.toCharArray());
      assertRejected(client, emptyChange(REPLACE, "mail"), INSUFFICIENT_ACCESS_RIGHTS);
      assertRejected(client, emptyChange(DELETE, "mail"), INSUFFICIENT_ACCESS_RIGHTS);
    }
  }

  @Test
  public void valueFiltersRetainTheirScope() throws Exception
  {
    grantFilteredWrite();
    try (Connection client = factory.getConnection())
    {
      client.bind(READER, PWD.toCharArray());
      assertRejected(client, newModifyRequest(TARGET)
          .addModification(REPLACE, "mail", "other@example.com"), INSUFFICIENT_ACCESS_RIGHTS);
      client.modify(newModifyRequest(TARGET).addModification(REPLACE, "mail", "allowed@example.com"));
      // The existing value matches the delete filter. Only the second request needs attribute access.
      client.modify(emptyChange(REPLACE, "mail"));
      assertRejected(client, emptyChange(REPLACE, "mail"), INSUFFICIENT_ACCESS_RIGHTS);
      admin.modify(newModifyRequest(TARGET).addModification(ADD, "aci",
          "(targetattr=\"mail\")(version 3.0; acl \"Mail writer\"; allow(write) userdn=\"ldap:///" + READER + "\";)"));
      assertEquals(client.modify(emptyChange(REPLACE, "mail")).getResultCode(), SUCCESS);
    }
  }

  @Test
  public void preparationErrorsRemainUnchanged() throws Exception
  {
    assertRejected(admin, newModifyRequest(TARGET).addModification(DELETE, "mail"), NO_SUCH_ATTRIBUTE);
    assertRejected(admin, newModifyRequest(TARGET)
        .addModification(INCREMENT, "employeeNumber", "1"), CONSTRAINT_VIOLATION);
  }
}
