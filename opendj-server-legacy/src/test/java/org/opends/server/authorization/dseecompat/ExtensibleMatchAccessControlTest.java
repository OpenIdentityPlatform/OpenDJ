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

import static org.opends.server.protocols.internal.Requests.*;
import static org.opends.server.util.CollectionUtils.*;
import static org.testng.Assert.*;

import org.forgerock.opendj.ldap.ByteString;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.SearchScope;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.controls.LDAPAssertionRequestControl;
import org.opends.server.protocols.internal.InternalClientConnection;
import org.opends.server.protocols.internal.InternalSearchOperation;
import org.opends.server.protocols.ldap.LDAPFilter;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Checks authorization independently of which attribute satisfies an extensible match. */
@SuppressWarnings("javadoc")
public class ExtensibleMatchAccessControlTest extends DirectoryServerTestCase
{
  private static final String BASE = "dc=example,dc=com";
  private static final String ACTOR = "cn=Reader," + BASE;
  private static final String UNNAMED = "(:caseIgnoreMatch:=Sample)";
  private static final String NAMED = "(description:caseIgnoreMatch:=Sample)";
  private InternalClientConnection reader;

  @BeforeClass
  public void setUp() throws Exception
  {
    TestCaseUtils.startServer();
    TestCaseUtils.clearBackend("userRoot");
    TestCaseUtils.addEntries(
        "dn: " + BASE,
        "objectClass: domain",
        "dc: example",
        "aci: (targetattr=\"*||+\")(version 3.0; acl \"Reader\"; "
            + "allow(read,search,compare) userdn=\"ldap:///" + ACTOR + "\";)",
        "aci: (targetattr=\"description\")(version 3.0; acl \"Edit descriptions\"; "
            + "allow(read,search,write) userdn=\"ldap:///" + ACTOR + "\";)",
        "",
        "dn: " + ACTOR,
        "objectClass: person",
        "cn: Reader",
        "sn: Reader");
    addUnit("noSearch", "l", "search");
    addUnit("noRead", "l", "read");
    addUnit("operational", "entryUUID", "search");
    addUnit("classes", "objectClass", "search");
    addUnit("parent", "dc", "search");
    addUnit("parentRead", "dc", "read");
    reader = new InternalClientConnection(DN.valueOf(ACTOR));
  }

  private static void addUnit(String name, String attribute, String right) throws Exception
  {
    TestCaseUtils.addEntries(
        "dn: " + unitDN(name),
        "objectClass: organizationalUnit",
        "ou: " + name,
        "description: Sample",
        "l: Paris",
        "aci: (targetattr=\"" + attribute + "\")(version 3.0; acl \"Restricted attribute\"; "
            + "deny(" + right + ") userdn=\"ldap:///" + ACTOR + "\";)");
  }

  private static String unitDN(String name)
  {
    return "ou=" + name + "," + BASE;
  }

  @AfterClass(alwaysRun = true)
  public void tearDown() throws Exception
  {
    TestCaseUtils.clearBackend("userRoot", BASE);
  }

  @DataProvider
  public Object[][] searches()
  {
    // The match is always on the readable description. Only the set of required permissions changes.
    return new Object[][] {
      { "noSearch", UNNAMED, 0 },
      { "noSearch", "(&(ou=noSearch)" + UNNAMED + ")", 0 },
      { "noSearch", "(|(ou=noSearch)" + UNNAMED + ")", 0 },
      { "noSearch", "(!(!" + UNNAMED + "))", 0 },
      { "noSearch", NAMED, 1 },
      { "noSearch", "(description=Sample)", 1 },
      { "noRead", UNNAMED, 1 },
      { "operational", UNNAMED, 0 },
      { "classes", UNNAMED, 0 },
      { "parent", UNNAMED, 1 },
      { "noRead", "(:dn:caseIgnoreMatch:=Sample)", 1 },
      { "parent", "(:dn:caseIgnoreMatch:=Sample)", 0 },
    };
  }

  @Test(dataProvider = "searches")
  public void checkEverySearchAttribute(String unit, String filter, int expected) throws Exception
  {
    InternalSearchOperation search = reader.processSearch(
        newSearchRequest(unitDN(unit), SearchScope.BASE_OBJECT, filter).addAttribute("description"));
    assertEquals(search.getResultCode(), ResultCode.SUCCESS, String.valueOf(search.getErrorMessage()));
    assertEquals(search.getSearchEntries().size(), expected);
  }

  @Test
  public void checkEachEntryIndependently() throws Exception
  {
    InternalSearchOperation search = reader.processSearch(newSearchRequest(BASE, SearchScope.SINGLE_LEVEL,
        "(&(|(ou=noSearch)(ou=noRead))" + UNNAMED + ")"));
    assertEquals(search.getResultCode(), ResultCode.SUCCESS);
    assertEquals(search.getSearchEntries().size(), 1);
    assertEquals(search.getSearchEntries().getFirst().getName(), DN.valueOf(unitDN("noRead")));
  }

  @Test
  public void preserveAccessControlBypass() throws Exception
  {
    InternalSearchOperation search = InternalClientConnection.getRootConnection().processSearch(
        newSearchRequest(unitDN("noSearch"), SearchScope.BASE_OBJECT, UNNAMED));
    assertEquals(search.getResultCode(), ResultCode.SUCCESS);
    assertEquals(search.getSearchEntries().size(), 1);
  }

  @DataProvider
  public Object[][] assertions()
  {
    return new Object[][] {
      { "noRead", UNNAMED, false },
      { "noRead", NAMED, true },
      { "noSearch", UNNAMED, true },
      { "parentRead", UNNAMED, true },
      { "parentRead", "(:dn:caseIgnoreMatch:=Sample)", false },
    };
  }

  @Test(dataProvider = "assertions")
  public void searchAssertionRequiresReadAccess(String unit, String filter, boolean allowed) throws Exception
  {
    LDAPAssertionRequestControl control = new LDAPAssertionRequestControl(true, LDAPFilter.decode(filter));
    InternalSearchOperation search = reader.processSearch(
        newSearchRequest(unitDN(unit), SearchScope.BASE_OBJECT, NAMED).addControl(control));
    assertEquals(search.getResultCode(), allowed ? ResultCode.SUCCESS : ResultCode.INSUFFICIENT_ACCESS_RIGHTS);
    assertEquals(search.getSearchEntries().size(), allowed ? 1 : 0);
  }

  @Test(dataProvider = "assertions")
  public void compareAssertionRequiresReadAccess(String unit, String filter, boolean allowed) throws Exception
  {
    LDAPAssertionRequestControl control = new LDAPAssertionRequestControl(true, LDAPFilter.decode(filter));
    assertEquals(reader.processCompare(ByteString.valueOfUtf8(unitDN(unit)), "description",
        ByteString.valueOfUtf8("Sample"), newArrayList(control)).getResultCode(),
        allowed ? ResultCode.COMPARE_TRUE : ResultCode.INSUFFICIENT_ACCESS_RIGHTS);
  }
}
