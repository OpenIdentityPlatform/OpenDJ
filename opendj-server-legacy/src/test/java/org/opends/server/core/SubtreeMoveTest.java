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

import static org.forgerock.opendj.ldap.ModificationType.REPLACE;
import static org.forgerock.opendj.ldap.requests.Requests.newModifyDNRequest;
import static org.forgerock.opendj.ldap.requests.Requests.newModifyRequest;
import static org.opends.messages.CoreMessages.ERR_MODDN_AUTHZ_INSUFFICIENT_ACCESS_RIGHTS;
import static org.opends.server.TestCaseUtils.*;
import static org.opends.server.protocols.internal.InternalClientConnection.*;
import static org.opends.server.types.OperationType.MODIFY_DN;
import static org.testng.Assert.*;

import java.util.ArrayList;
import java.util.List;

import org.forgerock.opendj.ldap.ByteString;
import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.LDAPConnectionFactory;
import org.forgerock.opendj.ldap.LdapException;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.controls.ProxiedAuthV2RequestControl;
import org.forgerock.opendj.ldap.requests.ModifyDNRequest;
import org.forgerock.opendj.ldap.requests.ModifyRequest;
import org.forgerock.opendj.ldap.schema.CoreSchema;
import org.opends.server.api.LocalBackend;
import org.opends.server.plugins.ShortCircuitPlugin;
import org.opends.server.types.DirectoryException;
import org.opends.server.types.Entry;
import org.opends.server.types.operation.PreOperationModifyDNOperation;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Checks authorization of subtree moves on the pluggable and LDIF backends. */
public class SubtreeMoveTest extends CoreTestCase
{
  private static final String LIMITED = "cn=limited,o=test";
  private static final String DELEGATE = "cn=delegate,o=test";
  private static final String PROXY = "cn=proxy,o=test";

  @BeforeClass
  public void setUp() throws Exception
  {
    startServer();
    initializeTestBackend(true);
    clearBackend("userRoot", "dc=example,dc=com");
    addEntries(
        "dn: o=ldif",
        "objectClass: organization",
        "o: ldif",
        "",
        "dn: " + LIMITED,
        "objectClass: inetOrgPerson",
        "cn: limited",
        "sn: limited",
        // Isolate the export check from the separate privilege required to administer subentries.
        "ds-privilege-name: subentry-write",
        "userPassword: password",
        "",
        "dn: " + DELEGATE,
        "objectClass: inetOrgPerson",
        "cn: delegate",
        "sn: delegate",
        "",
        "dn: " + PROXY,
        "objectClass: inetOrgPerson",
        "cn: proxy",
        "sn: proxy",
        "userPassword: password",
        "ds-privilege-name: proxied-auth",
        "ds-privilege-name: bypass-acl");
  }

  @DataProvider
  public Object[][] backends()
  {
    return new Object[][] { { "dc=example,dc=com" }, { "o=ldif" } };
  }

  @Test(dataProvider = "backends")
  public void checkGrandchildExportWithProxiedIdentity(String suffix) throws Exception
  {
    DN source = DN.valueOf("ou=source," + suffix);
    DN destination = DN.valueOf("ou=destination," + suffix);
    DN moved = destination.child(source.rdn());
    String both = " userdn=\"ldap:///" + LIMITED + " || ldap:///" + DELEGATE + "\";)";
    addEntries(
        "dn: " + destination,
        "objectClass: organizationalUnit",
        "ou: destination",
        "aci: (version 3.0; acl \"Import\"; allow(import)" + both,
        "",
        "dn: " + source,
        "objectClass: organizationalUnit",
        "ou: source",
        "aci: (targetattr=\"ou\")(version 3.0; acl \"Move\"; allow(write,export)" + both,
        "",
        "dn: ou=branch," + source,
        "objectClass: organizationalUnit",
        "ou: branch",
        "",
        "dn: ou=protected,ou=branch," + source,
        "objectClass: organizationalUnit",
        "ou: protected",
        "aci: (version 3.0; acl \"Protected\"; deny(export) userdn=\"ldap:///" + LIMITED + "\";)");

    try (LDAPConnectionFactory factory = new LDAPConnectionFactory("localhost", getServerLdapPort());
         Connection connection = factory.getConnection())
    {
      connection.bind(PROXY, "password".toCharArray());
      ModifyDNRequest request = move(source, destination)
          .addControl(ProxiedAuthV2RequestControl.newControl("dn:" + LIMITED));
      // The same proxy and plugin must observe only the authorized move.
      String phase = "PreOperation";
      ShortCircuitPlugin.registerShortCircuit(MODIFY_DN, phase, ResultCode.OTHER.intValue(), 0, 0,
          op -> source.equals(((PreOperationModifyDNOperation) op).getEntryDN()));
      try
      {
        assertDenied(connection, request);
        assertEquals(ShortCircuitPlugin.getShortCircuitCount(MODIFY_DN, phase), 0);
        assertSubtree(source, true);
        assertSubtree(moved, false);

        assertEquals(connection.modifyDN(move(source, destination)
            .addControl(ProxiedAuthV2RequestControl.newControl("dn:" + DELEGATE))).getResultCode(), ResultCode.SUCCESS);
        assertEquals(ShortCircuitPlugin.getShortCircuitCount(MODIFY_DN, phase), 1);
        assertSubtree(source, false);
        assertSubtree(moved, true);
      }
      finally
      {
        ShortCircuitPlugin.deregisterShortCircuit(MODIFY_DN, phase);
      }
    }
  }

  @Test(dataProvider = "backends")
  public void baseOnlyExportAllowsRenameButCannotMoveSubentry(String suffix) throws Exception
  {
    DN parent = DN.valueOf("ou=parent," + suffix);
    DN destination = DN.valueOf("ou=other," + suffix);
    addEntries(
        "dn: " + destination,
        "objectClass: organizationalUnit",
        "ou: other",
        "aci: (version 3.0; acl \"Import\"; allow(import) userdn=\"ldap:///" + LIMITED + "\";)",
        "",
        "dn: " + parent,
        "objectClass: organizationalUnit",
        "ou: parent",
        "aci: (targetscope=\"base\")(targetattr=\"ou\")(version 3.0; acl \"Parent only\";"
            + " allow(write,export) userdn=\"ldap:///" + LIMITED + "\";)",
        "",
        "dn: cn=protected," + parent,
        "objectClass: ldapSubentry",
        "cn: protected");

    try (LDAPConnectionFactory factory = new LDAPConnectionFactory("localhost", getServerLdapPort());
         Connection connection = factory.getConnection())
    {
      connection.bind(LIMITED, "password".toCharArray());
      assertDenied(connection, move(parent, destination));
      assertTrue(DirectoryServer.entryExists(DN.valueOf("cn=protected," + parent)));
      assertFalse(DirectoryServer.entryExists(destination.child(parent.rdn())));

      assertEquals(connection.modifyDN(parent.toString(), "ou=renamed").getResultCode(), ResultCode.SUCCESS);
      assertTrue(DirectoryServer.entryExists(DN.valueOf("cn=protected,ou=renamed," + suffix)));
    }
  }

  @Test(dataProvider = "backends")
  public void rejectNewChildBetweenAuthorizationAndWrite(String suffix) throws Exception
  {
    DN source = DN.valueOf("ou=leaf," + suffix);
    DN destination = DN.valueOf("ou=container," + suffix);
    DN moved = destination.child(source.rdn());
    addEntry("dn: " + destination, "objectClass: organizationalUnit", "ou: container",
        "aci: (version 3.0; acl \"Import\"; allow(import) userdn=\"ldap:///" + LIMITED + "\";)");
    addEntry("dn: " + source, "objectClass: organizationalUnit", "ou: leaf",
        "aci: (targetattr=\"ou\")(version 3.0; acl \"Move\"; allow(write,export) userdn=\"ldap:///" + LIMITED + "\";)");

    LocalBackend<?> backend = getServerContext().getBackendConfigManager().findLocalBackendForEntry(source);
    LocalBackend.AuthorizedMove authorized = authorizeMove(backend, source, destination);
    DN child = DN.valueOf("ou=late," + source);
    addEntry("dn: " + child, "objectClass: organizationalUnit", "ou: late");
    assertMoveBusy(backend, source, moved, authorized);
    assertTrue(backend.entryExists(child));

    deleteEntry(child);
    try (LDAPConnectionFactory factory = new LDAPConnectionFactory("localhost", getServerLdapPort());
         Connection connection = factory.getConnection())
    {
      connection.bind(LIMITED, "password".toCharArray());
      assertEquals(connection.modifyDN(move(source, destination)).getResultCode(), ResultCode.SUCCESS);
      assertTrue(backend.entryExists(moved));
    }
  }

  @Test(dataProvider = "backends")
  public void rejectChangedChildBetweenAuthorizationAndWrite(String suffix) throws Exception
  {
    DN source = DN.valueOf("ou=tree," + suffix);
    DN child = DN.valueOf("ou=child," + source);
    DN destination = DN.valueOf("ou=target," + suffix);
    DN moved = destination.child(source.rdn());
    addEntry("dn: " + destination, "objectClass: organizationalUnit", "ou: target");
    addEntry("dn: " + source, "objectClass: organizationalUnit", "ou: tree");
    addEntry("dn: " + child, "objectClass: organizationalUnit", "ou: child", "description: original");

    LocalBackend<?> backend = getServerContext().getBackendConfigManager().findLocalBackendForEntry(source);
    LocalBackend.AuthorizedMove authorized = authorizeMove(backend, source, destination, child);

    String description = "Updated after authorization";
    ModifyRequest modify = newModifyRequest(child).addModification(REPLACE, "description", description);
    assertEquals(getRootConnection().processModify(modify).getResultCode(), ResultCode.SUCCESS);

    assertMoveBusy(backend, source, moved, authorized);
    Entry remaining = backend.getEntry(child);
    assertNotNull(remaining);
    assertTrue(remaining.hasValue(CoreSchema.getDescriptionAttributeType(), ByteString.valueOfUtf8(description)));
  }

  private LocalBackend.AuthorizedMove authorizeMove(LocalBackend<?> backend, DN source, DN destination,
      DN... expectedChildren) throws Exception
  {
    ModifyDNOperation operation = new ModifyDNOperationBasis(getRootConnection(), nextOperationID(), nextMessageID(),
        List.of(), source, source.rdn(), false, destination);
    List<DN> checked = new ArrayList<>();
    LocalBackend.AuthorizedMove authorized = backend.authorizeSubtreeMove(source, operation,
        entry -> checked.add(entry.getName()));
    assertEquals(checked, List.of(expectedChildren));
    return authorized;
  }

  private void assertMoveBusy(LocalBackend<?> backend, DN source, DN moved, LocalBackend.AuthorizedMove authorized)
      throws DirectoryException
  {
    Entry updated = backend.getEntry(source).duplicate(false);
    updated.setDN(moved);
    DirectoryException denied = expectThrows(DirectoryException.class, () -> authorized.execute(updated));
    assertEquals(denied.getResultCode(), ResultCode.BUSY);
    assertTrue(backend.entryExists(source));
    assertFalse(backend.entryExists(moved));
  }

  private ModifyDNRequest move(DN source, DN destination)
  {
    return newModifyDNRequest(source, source.rdn()).setNewSuperior(destination).setDeleteOldRDN(false);
  }

  private void assertDenied(Connection connection, ModifyDNRequest request)
  {
    LdapException denied = expectThrows(LdapException.class, () -> connection.modifyDN(request));
    assertEquals(denied.getResult().getResultCode(), ResultCode.INSUFFICIENT_ACCESS_RIGHTS,
        denied.getResult().getDiagnosticMessage());
    assertEquals(denied.getResult().getDiagnosticMessage(),
        ERR_MODDN_AUTHZ_INSUFFICIENT_ACCESS_RIGHTS.get(request.getName()).toString());
  }

  private void assertSubtree(DN root, boolean exists) throws Exception
  {
    assertEquals(DirectoryServer.entryExists(root), exists);
    assertEquals(DirectoryServer.entryExists(DN.valueOf("ou=branch," + root)), exists);
    assertEquals(DirectoryServer.entryExists(DN.valueOf("ou=protected,ou=branch," + root)), exists);
  }
}
