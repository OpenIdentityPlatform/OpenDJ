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
 * Copyright 2024-2026 3A Systems, LLC.
 */
package org.openidentityplatform.opendj;

import org.forgerock.opendj.config.client.ManagementContext;
import org.forgerock.opendj.ldap.*;
import org.forgerock.opendj.ldap.controls.PersistentSearchChangeType;
import org.forgerock.opendj.ldap.controls.PersistentSearchRequestControl;
import org.forgerock.opendj.ldap.requests.Requests;
import org.forgerock.opendj.ldap.requests.SearchRequest;
import org.forgerock.opendj.ldap.responses.Result;
import org.forgerock.opendj.ldap.responses.SearchResultEntry;
import org.forgerock.opendj.ldap.responses.SearchResultReference;
import org.forgerock.opendj.ldif.ConnectionEntryReader;
import org.forgerock.opendj.server.config.client.GlobalCfgClient;
import org.forgerock.opendj.server.config.meta.GlobalCfgDefn;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;

import org.opends.server.api.ClientConnection;
import org.opends.server.api.LocalBackend;
import org.opends.server.backends.ConfigurationBackend;
import org.opends.server.backends.MemoryBackend;
import org.opends.server.core.BackendConfigManager;
import org.opends.server.core.DirectoryServer;
import org.opends.server.core.PersistentSearch;
import org.opends.server.protocols.internal.InternalClientConnection;
import org.opends.server.protocols.internal.InternalSearchOperation;
import org.opends.server.types.AcceptRejectWarn;
import org.opends.server.types.AuthenticationInfo;
import org.opends.server.types.Entry;
import org.opends.server.types.Privilege;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.util.HashMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Test(sequential = true)
public class AliasTestCase extends DirectoryServerTestCase {
    /** Backend holding a naming context other than o=test, to check aliases crossing a backend boundary. */
    static final String OTHER_BACKEND_ID = "test2";

    Connection connection;

    @BeforeClass
    public void startServer() throws Exception {
        TestCaseUtils.startServer();
        TestCaseUtils.initializeTestBackend(true);
        TestCaseUtils.initializeMemoryBackend(OTHER_BACKEND_ID, "o=test2", true);

        TestCaseUtils.addEntries(
                 "dn: o=MyCompany, o=test",
                        "o: MyCompany",
                        "objectclass:organization",
                        "",
                        "dn: ou=Area1, o=test",
                        "objectclass: alias",
                        "objectclass: extensibleobject",
                        "ou: Area1",
                        "aliasedObjectName: o=MyCompany, o=test",
                        "",
                        "dn: cn=John Doe, o=MyCompany, o=test",
                        "cn: John Doe",
                        "sn: Doe",
                        "objectclass: person",
                        "",
                        "dn: cn=President, o=MyCompany, o=test",
                        "objectclass: alias",
                        "objectclass: extensibleobject",
                        "cn: President",
                        "aliasedobjectname: cn=John Doe, o=MyCompany, o=test",
                        "",

                        "dn: ou=employees,o=test",
                        "objectClass: top",
                        "objectClass: organizationalUnit",
                        "ou: employees",
                        "description: All employees",
                        "",
                        "dn: uid=jdoe,ou=employees,o=test",
                        "objectClass: alias",
                        "objectClass: top",
                        "objectClass: extensibleObject",
                        "aliasedObjectName: uid=jdoe,ou=researchers,o=test",
                        "uid: jdoe",
                        "",
                        "dn: ou=researchers,o=test",
                        "objectClass: top",
                        "objectClass: organizationalUnit",
                        "ou: researchers",
                        "description: All reasearchers",
                        "",
                        "dn: uid=jdoe,ou=researchers,o=test",
                        "objectClass: alias",
                        "objectClass: top",
                        "objectClass: extensibleObject",
                        "aliasedObjectName: uid=jdoe,ou=employees,o=test",
                        "uid: jdoe",

                        "",
                        "dn: ou=students,o=test",
                        "objectClass: top",
                        "objectClass: organizationalUnit",
                        "ou: students",
                        "description: All students",
                        "",
                        "dn: uid=janedoe,ou=students,o=test",
                        "objectClass: alias",
                        "objectClass: top",
                        "objectClass: extensibleObject",
                        "aliasedObjectName: uid=janedoe,ou=researchers,o=test",
                        "uid: janedoe",
                        "",
                        "dn: uid=janedoe,ou=researchers,o=test",
                        "objectClass: alias",
                        "objectClass: top",
                        "objectClass: extensibleObject",
                        "aliasedObjectName: uid=janedoe,ou=employees,o=test",
                        "uid: janedoe",
                        "",
                        "dn: uid=janedoe,ou=employees,o=test",
                        "objectClass: alias",
                        "objectClass: top",
                        "objectClass: extensibleObject",
                        "aliasedObjectName: uid=janedoe,ou=students,o=test",
                        "uid: janedoe",
                        "",

                        //an alias pointing into the o=test2 backend, and one pointing nowhere at all
                        "dn: ou=people,o=test2",
                        "objectClass: top",
                        "objectClass: organizationalUnit",
                        "ou: people",
                        "",
                        "dn: cn=Jane Roe,ou=people,o=test2",
                        "cn: Jane Roe",
                        "sn: Roe",
                        "objectclass: person",
                        "",
                        "dn: ou=external,o=test",
                        "objectClass: alias",
                        "objectClass: top",
                        "objectClass: extensibleObject",
                        "ou: external",
                        "aliasedObjectName: ou=people,o=test2",
                        "",
                        "dn: ou=nowhere,o=test",
                        "objectClass: alias",
                        "objectClass: top",
                        "objectClass: extensibleObject",
                        "ou: nowhere",
                        "aliasedObjectName: ou=people,o=missing",
                        ""
        );

        final LDAPConnectionFactory factory =new LDAPConnectionFactory("localhost", TestCaseUtils.getServerLdapPort());
        connection = factory.getConnection();
        connection.bind("cn=Directory Manager", "password".toCharArray());
        assertThat(connection.isValid()).isTrue();
    }

    @AfterClass
    public void stopServer() throws Exception {
        if (connection != null) {
            connection.close();
        }
        final MemoryBackend otherBackend = (MemoryBackend) TestCaseUtils.getServerContext()
                .getBackendConfigManager().getLocalBackendById(OTHER_BACKEND_ID);
        if (otherBackend != null) {
            otherBackend.clearMemoryBackend();
            otherBackend.finalizeBackend();
            TestCaseUtils.getServerContext().getBackendConfigManager().deregisterLocalBackend(otherBackend);
        }
    }

    public HashMap<String,SearchResultEntry> search(SearchScope scope,DereferenceAliasesPolicy policy) throws SearchResultReferenceIOException, LdapException {
        return search("ou=Area1,o=test", scope, policy);
    }

    public HashMap<String,SearchResultEntry> search(String dn, SearchScope scope,DereferenceAliasesPolicy policy) throws SearchResultReferenceIOException, LdapException {
        final SearchRequest request =Requests.newSearchRequest(dn, scope,"(objectclass=*)")
                .setDereferenceAliasesPolicy(policy);
        System.out.println("---------------------------------------------------------------------------------------");
        System.out.println(request);

        HashMap<String,SearchResultEntry> res=new HashMap<>();
        final ConnectionEntryReader reader = connection.search(request);
        while (reader.hasNext()) {
            final SearchResultEntry srEntry = reader.readEntry();
            System.out.println(srEntry);
            assertThat(res.put(srEntry.getName().toString(),srEntry)).isNull();
        }
        return res;
    }

    //https://docs.oracle.com/cd/E21043_01/oid.1111/e10029/oid_alias_entries.htm
    //
    //    16.3.1 Searching the Base with Alias Entries
    //
    //    A base search finds the top level of the alias entry you specify.
    @Test
    public void test_base_never() throws LdapException, SearchResultReferenceIOException {
        HashMap<String,SearchResultEntry> res=search(SearchScope.BASE_OBJECT,DereferenceAliasesPolicy.NEVER);

        assertThat(res.containsKey("ou=Area1,o=test")).isTrue();
        assertThat(res.containsKey("o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isFalse();
    }
    //    Base Search with the Dereferencing Flag -a find
    //
    //    This example shows a base search of ou=Area1,o=test with a filter of "objectclass=*" with the dereferencing flag set to -a find.
    //
    //    ldapsearch -p port -h host -b "ou=Area1,o=test" -a find -s base "objectclass=*"
    //    The directory server, during the base search, looks up the base specified in the search request and returns it to the user. However, if the base is an alias entry and, as in the example, -a find is specified in the search request, then the directory server automatically dereferences the alias entry and returns the entry it points to.
    //    In this example, the search dereferences ou=Area1,o=test, which is an alias entry, and returns o=MyCompany,o=test.
    @Test
    public void test_base_find() throws SearchResultReferenceIOException, LdapException {
        HashMap<String,SearchResultEntry> res=search(SearchScope.BASE_OBJECT,DereferenceAliasesPolicy.FINDING_BASE);

        assertThat(res.containsKey("ou=Area1,o=test")).isFalse();
        assertThat(res.containsKey("o=MyCompany,o=test")).isTrue();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isFalse();
    }

    //    Base Search with the Dereferencing Flag -a search
    //
    //    This example shows a base search of ou=Area1,o=test with a filter of "objectclass=*" with the dereferencing flag set to -a search.
    //
    //    ldapsearch -p port -h host -b "ou=Area1,o=test" -a search -s base "objectclass=*"
    //    The directory server, during the base search, looks up the base specified in the search request and returns it to the user without dereferencing it.
    //    It returns ou=Area1,o=test.
    @Test
    public void test_base_search() throws SearchResultReferenceIOException, LdapException  {
        HashMap<String,SearchResultEntry> res=search(SearchScope.BASE_OBJECT, DereferenceAliasesPolicy.IN_SEARCHING);

        assertThat(res.containsKey("ou=Area1,o=test")).isTrue();
        assertThat(res.containsKey("o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isFalse();
    }

    //    Base Search with the Dereferencing Flag -a always
    //
    //    This example shows a base search of ou=Area1,o=test with a filter of "objectclass=*" with the dereferencing flag set to -a always.
    //
    //    ldapsearch -p port -h host -b "ou=Area1,o=test" -a always -s base "objectclass=*"
    //    The directory server, during the base search, looks up the base specified in the search request.
    //    If it is an alias entry, the directory server automatically dereferences the alias entry and returns the entry it points to.
    //    In this example, the search dereferences ou=Area1,o=test, which is an alias entry, and returns o=MyCompany,o=test.
    @Test
    public void test_base_always() throws SearchResultReferenceIOException, LdapException {
        HashMap<String,SearchResultEntry> res=search(SearchScope.BASE_OBJECT,DereferenceAliasesPolicy.ALWAYS);

        assertThat(res.containsKey("ou=Area1,o=test")).isFalse();
        assertThat(res.containsKey("o=MyCompany,o=test")).isTrue();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isFalse();
    }

    //16.3.2 Searching One-Level with Alias Entries
    //
    //    A one-level search finds only the children of the base level you specify.
    @Test
    public void test_one_never() throws SearchResultReferenceIOException, LdapException {
        HashMap<String,SearchResultEntry> res=search(SearchScope.SINGLE_LEVEL,DereferenceAliasesPolicy.NEVER);

        assertThat(res.containsKey("ou=Area1,o=test")).isFalse();
        assertThat(res.containsKey("o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isFalse();
    }

    //    One-Level Search with the Dereferencing Flag -a find
    //
    //    This example shows a one-level search of "ou=Area1,o=test" with a filter of "objectclass=*" with the dereferencing flag set to -a find.
    //
    //    ldapsearch -p port -h host -b "ou=Area1,o=test" -a find -s one "objectclass=*"
    //    The directory server returns one-level entries under the base that match the filter criteria. In the example, -a find is specified in the search request, and thus the directory server automatically dereferences while looking up the base (the first step), but does not dereference alias entries that are one level under the base. Therefore, the search dereferences ou=Area1,o=test, which is an alias entry, and then looks up one-level entries under o=MyCompany,o=test. One of the one-level entries is cn=President,o=MyCompany,o=test that is not dereferenced and is returned as is.
    //
    //            Thus, the search returns cn=President,o=MyCompany,o=test and cn=John Doe,o=MyCompany,o=test.
    @Test
    public void test_one_find() throws SearchResultReferenceIOException, LdapException {
        HashMap<String,SearchResultEntry> res=search(SearchScope.SINGLE_LEVEL,DereferenceAliasesPolicy.FINDING_BASE);

        assertThat(res.containsKey("ou=Area1,o=test")).isFalse();
        assertThat(res.containsKey("o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isTrue();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isTrue();
    }
    
    //            One-Level Search with the Dereferencing Flag -a search
    //
    //    This example shows a one-level search of "ou=Area1,o=test" with a filter of "objectclass=*" with the dereferencing flag set to -a search.
    //    ldapsearch -p port -h host -b "ou=Area1,o=test" -a search -s one "objectclass=*"
    //    The directory server searches for the base that is specified in the search request.
    //    If the base entry is an alias entry, it returns nothing. (Alias entries cannot have children.)
    //    Otherwise, it returns the base entry's immediate children after dereferencing them.
    //    In this example, the base entry is "ou=Area1,o=test", which is an alias entry, so the search returns nothing

    @Test
    public void test_one_search() throws SearchResultReferenceIOException, LdapException {
        HashMap<String,SearchResultEntry> res=search(SearchScope.SINGLE_LEVEL,DereferenceAliasesPolicy.IN_SEARCHING);

        assertThat(res.containsKey("ou=Area1,o=test")).isFalse();
        assertThat(res.containsKey("o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isFalse();
    }

    //    One-Level Search with the Dereferencing Flag -a always
    //
    //    This example shows a one-level search of "ou=Area1,o=test" with a filter of "objectclass=*" with the dereferencing flag set to -a always.
    //    ldapsearch -p port -h host -b "ou=Area1,o=test" -a always -s one "objectclass=*"
    //    In the example, -a always is specified in the search request, and thus the directory server automatically dereferences while looking up the base (the first step),
    //    then dereference alias entries that are one level under the base.
    //    Therefore, the search dereferences ou=Area1,o=test, which is an alias entry, and then looks up one-level entries under o=MyCompany,o=test.
    //    One of the one-level entries is cn=President,o=MyCompany,o=test. That is dereferenced and is returned as cn=John Doe,o=MyCompany,o=test.
    //    The other one-level entry is cn=John Doe,o=MyCompany,o=test, which has already been returned.
    //
    //            Thus, the search returns cn=John Doe,o=MyCompany,o=test.
    @Test
    public void test_one_always() throws SearchResultReferenceIOException, LdapException {
        HashMap<String,SearchResultEntry> res=search(SearchScope.SINGLE_LEVEL,DereferenceAliasesPolicy.ALWAYS);

        assertThat(res.containsKey("ou=Area1,o=test")).isFalse();
        assertThat(res.containsKey("o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isTrue();
    }

    //16.3.3 Searching a Subtree with Alias Entries
    //
    //    A subtree search finds the base, children, and grand children.
    @Test
    public void test_sub_never() throws SearchResultReferenceIOException, LdapException {
        HashMap<String,SearchResultEntry> res=search(SearchScope.WHOLE_SUBTREE,DereferenceAliasesPolicy.NEVER);

        assertThat(res.containsKey("ou=Area1,o=test")).isTrue();
        assertThat(res.containsKey("o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isFalse();
    }

    //    Subtree Search with the Dereferencing Flag -a find
    //
    //    This example shows a subtree search of "ou=Area1,o=test" with a filter of "objectclass=*" with the dereferencing flag set to -a find.
    //
    //    ldapsearch -p port -h host -b "ou=Area1,o=test" -a find -s sub "objectclass=*"
    //    The directory server returns all entries under the base that match the filter criteria.
    //    In the example, -a find is specified in the search request, and thus the directory server automatically dereferences while looking up the base (the first step),
    //    but does not dereference alias entries that are under the base.
    //    Therefore, the search dereferences ou=Area1,o=test, which is an alias entry, and then looks up entries under o=MyCompany,o=test.
    //    One of the entries is cn=President,o=MyCompany,o=test that is not dereferenced and is returned as is.
    //
    //    Thus, the search returns:
    //
    //    o=MyCompany,o=test
    //            cn=John doe,o=MyCompany,o=test
    //            cn=President,o=MyCompany,o=test
    @Test
    public void test_sub_find() throws SearchResultReferenceIOException, LdapException {
        HashMap<String,SearchResultEntry> res=search(SearchScope.WHOLE_SUBTREE,DereferenceAliasesPolicy.FINDING_BASE);

        assertThat(res.containsKey("ou=Area1,o=test")).isFalse();
        assertThat(res.containsKey("o=MyCompany,o=test")).isTrue();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isTrue();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isTrue();
    }

    //    Subtree Search with the Dereferencing Flag -a search
    //
    //    This example shows a subtree search of "ou=Area1,o=test" with a filter of "objectclass=*" with the dereferencing flag set to -a search.
    //
    //    ldapsearch -p port -h host -b "ou=Area1,o=test" -a search -s sub "objectclass=*"
    //    The directory searches for the base that is specified in the search request.
    //    If the base is an alias entry, then it returns the base entry without dereferencing it. (Alias entries cannot have children.)
    //    Otherwise it returns all entries under the base. If any alias entries are found, it dereferences them and returns all entries under them as well.
    //
    //    In this example, the base entry is an alias entry, ou=Area1,o=test, so the directory returns ou=Area1,o=test.
    //    In this example, the base entry is ou=Area1,o=test, which is dereferenced to o=MyCompany,o=test, which is returned.
    //    There are two entries under o=MyCompany,o=test.
    //    One is cn=President,o=MyCompany,o=test, which is returned and also dereferenced to cn=John Doe,o=MyCompany,o=test, which is returned.
    //    The other entry under o=MyCompany,o=test, which has already been returned.
    //    So the result is o=MyCompany,o=test and cn=John Doe,o=MyCompany,o=test.
    @Test
    public void test_sub_search() throws SearchResultReferenceIOException, LdapException {
        HashMap<String,SearchResultEntry> res=search(SearchScope.WHOLE_SUBTREE,DereferenceAliasesPolicy.IN_SEARCHING);

        assertThat(res.containsKey("ou=Area1,o=test")).isFalse();
        assertThat(res.containsKey("o=MyCompany,o=test")).isTrue();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isTrue();
    }

    //    Subtree Search with the Dereferencing Flag -a always
    //
    //    This example shows a subtree search of "ou=Area1,o=test" with a filter of "objectclass=*" with the dereferencing flag set to -a always.
    //
    //    ldapsearch -p port -h host -b "ou=Area1,o=test" -a always -s sub "objectclass=*"
    //    The directory server dereferences the base entry and returns it. It also returns all entries under the dereferenced base. If any alias entries are found, it dereferences them and returns all entries under them as well.
    //
    //    In this example, the base entry is ou=Area1,o=test, which is dereferenced to o=MyCompany,o=test, which is returned.
    //    There are two entries under o=MyCompany,o=test.
    //    One is cn=President,o=MyCompany,o=test, which is returned and also dereferenced to cn=John Doe,o=MyCompany,o=test, which is returned.
    //    The other entry under o=MyCompany,o=test, which has already been returned.
    //    So the result is o=MyCompany,o=test and cn=John Doe,o=MyCompany,o=test.
    @Test
    public void test_sub_always() throws SearchResultReferenceIOException, LdapException {
        HashMap<String,SearchResultEntry> res=search(SearchScope.WHOLE_SUBTREE,DereferenceAliasesPolicy.ALWAYS);

        assertThat(res.containsKey("ou=Area1,o=test")).isFalse();
        assertThat(res.containsKey("o=MyCompany,o=test")).isTrue();
        assertThat(res.containsKey("cn=President,o=MyCompany,o=test")).isFalse();
        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isTrue();
    }

    // Dereferencing recursion avoidance test.
    @Test
    public void test_alias_recursive() throws LdapException, SearchResultReferenceIOException {
        HashMap<String, SearchResultEntry> res = search("uid=jdoe,ou=employees,o=test", SearchScope.WHOLE_SUBTREE, DereferenceAliasesPolicy.ALWAYS);

        assertThat(res.containsKey("uid=jdoe,ou=employees,o=test")).isTrue();
        assertThat(res.containsKey("uid=jdoe,ou=researchers,o=test")).isFalse();
    }

    @Test
    public void test_alias_recursive_loop() throws LdapException, SearchResultReferenceIOException {
        HashMap<String, SearchResultEntry> res = search("uid=janedoe,ou=students,o=test", SearchScope.WHOLE_SUBTREE, DereferenceAliasesPolicy.ALWAYS);

        assertThat(res.containsKey("uid=janedoe,ou=students,o=test")).isTrue();
        assertThat(res.containsKey("uid=janedoe,ou=researches,o=test")).isFalse();
        assertThat(res.containsKey("uid=janedoe,ou=employees,o=test")).isFalse();
    }

    //    The alias target does not have to live in the backend holding the alias:
    //    the search must be handed over to the backend holding the target.
    @Test
    public void test_cross_backend_alias_base_always() throws LdapException, SearchResultReferenceIOException {
        HashMap<String, SearchResultEntry> res = search("ou=external,o=test", SearchScope.BASE_OBJECT, DereferenceAliasesPolicy.ALWAYS);

        assertThat(res.containsKey("ou=external,o=test")).isFalse();
        assertThat(res.containsKey("ou=people,o=test2")).isTrue();
        assertThat(res.containsKey("cn=Jane Roe,ou=people,o=test2")).isFalse();
    }

    @Test
    public void test_cross_backend_alias_sub_always() throws LdapException, SearchResultReferenceIOException {
        HashMap<String, SearchResultEntry> res = search("ou=external,o=test", SearchScope.WHOLE_SUBTREE, DereferenceAliasesPolicy.ALWAYS);

        assertThat(res.containsKey("ou=external,o=test")).isFalse();
        assertThat(res.containsKey("ou=people,o=test2")).isTrue();
        assertThat(res.containsKey("cn=Jane Roe,ou=people,o=test2")).isTrue();
    }

    //    No backend at all holds the alias target: this is a base DN that does not exist.
    @Test
    public void test_alias_target_without_backend() throws SearchResultReferenceIOException {
        try {
            search("ou=nowhere,o=test", SearchScope.BASE_OBJECT, DereferenceAliasesPolicy.ALWAYS);
            fail("dereferencing an alias whose target has no backend must fail");
        } catch (LdapException e) {
            assertThat(e.getResult().getResultCode()).isEqualTo(ResultCode.NO_SUCH_OBJECT);
        }
    }

    // An alias whose target lies outside the search scope: the target is only
    // reachable by dereferencing, so it must be returned by the search.
    @Test
    public void test_deref_target_outside_scope() throws Exception {
        TestCaseUtils.addEntries(
                "dn: ou=pointers,o=test",
                "objectClass: top",
                "objectClass: organizationalUnit",
                "ou: pointers",
                "",
                "dn: cn=ptr,ou=pointers,o=test",
                "objectClass: alias",
                "objectClass: top",
                "objectClass: extensibleObject",
                "cn: ptr",
                "aliasedObjectName: cn=John Doe,o=MyCompany,o=test",
                ""
        );
        HashMap<String, SearchResultEntry> res =
                search("ou=pointers,o=test", SearchScope.WHOLE_SUBTREE, DereferenceAliasesPolicy.ALWAYS);

        assertThat(res.containsKey("cn=John Doe,o=MyCompany,o=test")).isTrue();
    }

    // An alias pointing at an entry which does not exist is skipped, and the entries next to it are
    // still returned: aliases are not checked when they are written, so a dangling one is expected.
    @Test
    public void test_dangling_alias() throws Exception {
        TestCaseUtils.addEntries(
                "dn: ou=dangling,o=test",
                "objectClass: top",
                "objectClass: organizationalUnit",
                "ou: dangling",
                "",
                "dn: cn=broken,ou=dangling,o=test",
                "objectClass: alias",
                "objectClass: top",
                "objectClass: extensibleObject",
                "cn: broken",
                "aliasedObjectName: cn=does-not-exist,ou=dangling,o=test",
                "",
                "dn: cn=intact,ou=dangling,o=test",
                "cn: intact",
                "sn: intact",
                "objectClass: person",
                ""
        );
        HashMap<String, SearchResultEntry> res =
                search("ou=dangling,o=test", SearchScope.WHOLE_SUBTREE, DereferenceAliasesPolicy.ALWAYS);

        assertThat(res.containsKey("cn=does-not-exist,ou=dangling,o=test")).isFalse();
        assertThat(res.containsKey("ou=dangling,o=test")).isTrue();
        assertThat(res.containsKey("cn=intact,ou=dangling,o=test")).isTrue();
    }

    // A persistent search reports every change it is notified of. Dereferencing aliases must not
    // make it drop a change because the entry was notified before.
    @Test
    public void test_persistent_search_reports_repeated_changes() throws Exception {
        TestCaseUtils.addEntries(
                "dn: ou=psearch,o=test",
                "objectClass: top",
                "objectClass: organizationalUnit",
                "ou: psearch",
                "",
                "dn: cn=changing,ou=psearch,o=test",
                "cn: changing",
                "sn: changing",
                "objectClass: person",
                ""
        );

        final BlockingQueue<String> notified = new LinkedBlockingQueue<>();
        final SearchRequest request =
                Requests.newSearchRequest("ou=psearch,o=test", SearchScope.WHOLE_SUBTREE, "(objectclass=*)")
                        .setDereferenceAliasesPolicy(DereferenceAliasesPolicy.ALWAYS)
                        .addControl(PersistentSearchRequestControl.newControl(
                                true, true, false, PersistentSearchChangeType.MODIFY));

        final LDAPConnectionFactory factory =
                new LDAPConnectionFactory("localhost", TestCaseUtils.getServerLdapPort());
        try (Connection psearch = factory.getConnection()) {
            psearch.bind("cn=Directory Manager", "password".toCharArray());
            psearch.searchAsync(request, new SearchResultHandler() {
                @Override
                public boolean handleEntry(SearchResultEntry entry) {
                    // Every notification carries the same DN, so the DN alone cannot tell a lost
                    // notification from a duplicated one: record which change is being reported.
                    notified.add(entry.getName() + " " + entry.parseAttribute("description").asString());
                    return true;
                }

                @Override
                public boolean handleReference(SearchResultReference reference) {
                    return true;
                }
            });

            // searchAsync returns before the server has registered the persistent search, so wait
            // until the backend reports it; otherwise the first modification below can be notified
            // before the search is listening and be missed. A failed test is rerun in the same JVM
            // (rerunFailingTestsCount), which can leave the persistent search of the previous run
            // behind, hence the wait for a persistent search on our own base DN.
            final LocalBackend<?> backend = TestCaseUtils.getServerContext()
                    .getBackendConfigManager().getLocalBackendById(TestCaseUtils.TEST_BACKEND_ID);
            for (int i = 0; !isPersistentSearchRegistered(backend, "ou=psearch,o=test") && i < 500; i++) {
                Thread.sleep(10);
            }
            assertThat(isPersistentSearchRegistered(backend, "ou=psearch,o=test"))
                    .as("the persistent search was never registered with backend %s", backend.getBackendID())
                    .isTrue();

            // The same entry is modified repeatedly: each change must reach the persistent search.
            for (int i = 1; i <= 3; i++) {
                connection.modify(Requests.newModifyRequest("cn=changing,ou=psearch,o=test")
                        .addModification(ModificationType.REPLACE, "description", "change " + i));
                assertThat(notified.poll(30, TimeUnit.SECONDS))
                        .as("notification for change %d, persistent search still registered: %s, "
                                        + "notifications received afterwards: %s",
                                i, isPersistentSearchRegistered(backend, "ou=psearch,o=test"), notified)
                        .isEqualTo("cn=changing,ou=psearch,o=test change " + i);
            }
        }
    }

    @Test
    public void test_config_alias_requires_config_read_before_lookup() throws Exception {
        final DN targetBaseDN = DN.valueOf("o=config-alias-test");
        final DN targetDN = DN.valueOf("cn=target,o=config-alias-test");
        final ConfigurationBackend targetBackend = mock(ConfigurationBackend.class);
        targetBackend.setBackendID("config-alias-test");

        final Entry alias = mock(Entry.class);
        when(alias.getName()).thenReturn(DN.valueOf("cn=alias,o=test"));
        when(alias.isAlias()).thenReturn(true);
        when(alias.getAliasedDN()).thenReturn(targetDN);

        final ClientConnection client = mock(ClientConnection.class);
        when(client.getAuthenticationInfo()).thenReturn(new AuthenticationInfo());
        final InternalSearchOperation search = new InternalSearchOperation(
                client, InternalClientConnection.nextOperationID(), InternalClientConnection.nextMessageID(),
                org.opends.server.protocols.internal.Requests.newSearchRequest(DN.valueOf("o=test"),
                        SearchScope.WHOLE_SUBTREE).setDereferenceAliasesPolicy(DereferenceAliasesPolicy.ALWAYS));
        when(client.hasPrivilege(Privilege.CONFIG_READ, search)).thenReturn(false, true);

        final BackendConfigManager manager = TestCaseUtils.getServerContext().getBackendConfigManager();
        manager.registerBaseDN(targetBaseDN, targetBackend, true);
        try {
            assertThat(search.returnEntry(alias, null, false)).isTrue();
            verify(targetBackend, never()).getEntry(targetDN);

            assertThat(search.returnEntry(alias, null, false)).isTrue();
            verify(targetBackend).getEntry(targetDN);
        } finally {
            manager.deregisterBaseDN(targetBaseDN);
        }
    }

    // A persistent search notification is not a search result: it must be reported whether or not
    // the entry was returned before, and it is not bound by the size and time limits of the search.
    // In a real persistent search the search phase is only open for a few instructions after the
    // search is registered with the backend, so the notification path is driven directly here.
    @Test
    public void test_persistent_search_notification_ignores_search_phase_state() throws Exception {
        TestCaseUtils.addEntries(
                "dn: ou=psearch-notify,o=test",
                "objectClass: top",
                "objectClass: organizationalUnit",
                "ou: psearch-notify",
                ""
        );
        final Entry entry = DirectoryServer.getEntry(DN.valueOf("ou=psearch-notify,o=test"));

        final InternalSearchOperation search = new InternalSearchOperation(
                InternalClientConnection.getRootConnection(),
                InternalClientConnection.nextOperationID(),
                InternalClientConnection.nextMessageID(),
                org.opends.server.protocols.internal.Requests
                        .newSearchRequest(DN.valueOf("o=test"), SearchScope.WHOLE_SUBTREE)
                        .setDereferenceAliasesPolicy(DereferenceAliasesPolicy.ALWAYS));

        // The search phase returns the entry once, and drops it when it reaches it a second time
        // through an alias ...
        assertThat(search.returnEntry(entry, null)).isTrue();
        assertThat(search.returnEntry(entry, null)).isTrue();
        assertThat(search.getSearchEntries()).hasSize(1);

        // ... but a change reported to a persistent search is never a duplicate, whether the search
        // phase is still open (the entry was just returned by it) or already over.
        assertThat(search.returnPersistentSearchEntry(entry, null)).isTrue();
        search.endSearchPhase();
        assertThat(search.returnPersistentSearchEntry(entry, null)).isTrue();
        assertThat(search.getSearchEntries()).hasSize(3);

        // The size limit of the search does not bound a notification: it only bounds the search
        // phase, and is lifted for the rest of a persistent search once that phase is over.
        search.setSizeLimit(1);
        assertThat(search.returnPersistentSearchEntry(entry, null)).isTrue();
        assertThat(search.getSearchEntries()).hasSize(4);
        // The search phase itself is still bound by it.
        assertThat(search.returnEntry(entry, null)).isFalse();
        assertThat(search.getResultCode()).isEqualTo(ResultCode.SIZE_LIMIT_EXCEEDED);

        // Same for the time limit, checked on its own: with a size limit left in the way the search
        // phase would stop on that one and the time limit would never be reached.
        search.setSizeLimit(0);
        search.setTimeLimit(1);
        search.setTimeLimitExpiration(0);
        assertThat(search.returnPersistentSearchEntry(entry, null)).isTrue();
        assertThat(search.getSearchEntries()).hasSize(5);
        assertThat(search.returnEntry(entry, null)).isFalse();
        assertThat(search.getResultCode()).isEqualTo(ResultCode.TIME_LIMIT_EXCEEDED);
    }

    // A persistent search which is cancelled because its backend goes away, as happens when the
    // backend is disabled or re-initialized, must be told so: without a search result done the
    // client waits forever for changes on a search which no longer exists.
    @Test
    public void test_persistent_search_is_told_when_its_backend_goes_away() throws Exception {
        final String backendID = "psearchUnavailable";
        final String baseDN = "o=psearch-unavailable";
        TestCaseUtils.initializeMemoryBackend(backendID, baseDN, true);
        final MemoryBackend backend = (MemoryBackend) TestCaseUtils.getServerContext()
                .getBackendConfigManager().getLocalBackendById(backendID);

        final SearchRequest request =
                Requests.newSearchRequest(baseDN, SearchScope.WHOLE_SUBTREE, "(objectclass=*)")
                        .addControl(PersistentSearchRequestControl.newControl(
                                true, true, false, PersistentSearchChangeType.MODIFY));

        final LDAPConnectionFactory factory =
                new LDAPConnectionFactory("localhost", TestCaseUtils.getServerLdapPort());
        try (Connection psearch = factory.getConnection()) {
            psearch.bind("cn=Directory Manager", "password".toCharArray());
            final LdapPromise<Result> searchDone = psearch.searchAsync(request, new SearchResultHandler() {
                @Override
                public boolean handleEntry(SearchResultEntry entry) {
                    return true;
                }

                @Override
                public boolean handleReference(SearchResultReference reference) {
                    return true;
                }
            });

            for (int i = 0; !isPersistentSearchRegistered(backend, baseDN) && i < 500; i++) {
                Thread.sleep(10);
            }
            assertThat(isPersistentSearchRegistered(backend, baseDN))
                    .as("the persistent search was never registered with backend %s", backendID)
                    .isTrue();

            backend.finalizeBackend();

            try {
                final Result result = searchDone.getOrThrow(30, TimeUnit.SECONDS);
                fail("the persistent search should have been terminated, it returned " + result);
            } catch (LdapException e) {
                assertThat(e.getResult().getResultCode()).isEqualTo(ResultCode.UNAVAILABLE);
                assertThat(e.getResult().getDiagnosticMessage()).contains(backendID);
            }
        } finally {
            TestCaseUtils.getServerContext().getBackendConfigManager().deregisterLocalBackend(backend);
        }
    }

    /** Whether the provided backend has a persistent search registered for the provided base DN. */
    private static boolean isPersistentSearchRegistered(LocalBackend<?> backend, String baseDN) {
        for (PersistentSearch psearch : backend.getPersistentSearches()) {
            if (psearch.getSearchOperation().getBaseDN().equals(DN.valueOf(baseDN))) {
                return true;
            }
        }
        return false;
    }

    // An alias is dereferenced before its target is reached on its own: the target must still be
    // returned, and exactly once. The original regression was order-sensitive, dropping the target
    // when the alias reached it first, so this pins the alias-before-target order specifically. The
    // MemoryBackend serving o=test walks entries in insertion order, so listing the alias before the
    // target below guarantees the alias is visited first.
    @Test
    public void test_deref_alias_before_target_returns_target_once() throws Exception {
        TestCaseUtils.addEntries(
                "dn: ou=order,o=test",
                "objectClass: top",
                "objectClass: organizationalUnit",
                "ou: order",
                "",
                "dn: cn=aaa-alias,ou=order,o=test",
                "objectClass: alias",
                "objectClass: top",
                "objectClass: extensibleObject",
                "cn: aaa-alias",
                "aliasedObjectName: cn=zzz-target,ou=order,o=test",
                "",
                "dn: cn=zzz-target,ou=order,o=test",
                "cn: zzz-target",
                "sn: target",
                "objectClass: person",
                ""
        );
        // search() asserts every returned DN is unique, so a duplicated target would fail this call.
        HashMap<String, SearchResultEntry> res =
                search("ou=order,o=test", SearchScope.WHOLE_SUBTREE, DereferenceAliasesPolicy.ALWAYS);

        // The target is returned, reached through the alias visited before it ...
        assertThat(res.containsKey("cn=zzz-target,ou=order,o=test")).isTrue();
        // ... and the alias entry itself is replaced by its target, never returned as-is.
        assertThat(res.containsKey("cn=aaa-alias,ou=order,o=test")).isFalse();
    }

    // An alias whose aliasedObjectName is not a valid DN cannot be dereferenced. Reading it throws a
    // DirectoryException, which must be logged and the alias skipped, not turned into a failed search.
    @Test
    public void test_alias_with_malformed_target_is_skipped() throws Exception {
        // A malformed DN can only be stored while syntax enforcement is relaxed; the default REJECT
        // policy refuses the add outright.
        final AcceptRejectWarn previous = DirectoryServer.getCoreConfigManager().getSyntaxEnforcementPolicy();
        setSyntaxEnforcementPolicy(GlobalCfgDefn.InvalidAttributeSyntaxBehavior.WARN);
        try {
            TestCaseUtils.addEntries(
                    "dn: ou=malformed,o=test",
                    "objectClass: top",
                    "objectClass: organizationalUnit",
                    "ou: malformed",
                    "",
                    "dn: cn=badptr,ou=malformed,o=test",
                    "objectClass: alias",
                    "objectClass: top",
                    "objectClass: extensibleObject",
                    "cn: badptr",
                    "aliasedObjectName: not a valid dn",
                    "",
                    "dn: cn=neighbour,ou=malformed,o=test",
                    "cn: neighbour",
                    "sn: neighbour",
                    "objectClass: person",
                    ""
            );
        } finally {
            setSyntaxEnforcementPolicy(asSyntaxBehavior(previous));
        }

        // The whole search still succeeds: the broken alias is skipped, its neighbours returned.
        HashMap<String, SearchResultEntry> res =
                search("ou=malformed,o=test", SearchScope.WHOLE_SUBTREE, DereferenceAliasesPolicy.ALWAYS);

        assertThat(res.containsKey("cn=badptr,ou=malformed,o=test")).isFalse();
        assertThat(res.containsKey("ou=malformed,o=test")).isTrue();
        assertThat(res.containsKey("cn=neighbour,ou=malformed,o=test")).isTrue();
    }

    private static void setSyntaxEnforcementPolicy(GlobalCfgDefn.InvalidAttributeSyntaxBehavior value) throws Exception {
        try (ManagementContext conf = TestCaseUtils.getServer().getConfiguration()) {
            GlobalCfgClient globalCfg = conf.getRootConfiguration().getGlobalConfiguration();
            globalCfg.setInvalidAttributeSyntaxBehavior(value);
            globalCfg.commit();
        }
    }

    private static GlobalCfgDefn.InvalidAttributeSyntaxBehavior asSyntaxBehavior(AcceptRejectWarn policy) {
        switch (policy) {
        case ACCEPT:
            return GlobalCfgDefn.InvalidAttributeSyntaxBehavior.ACCEPT;
        case WARN:
            return GlobalCfgDefn.InvalidAttributeSyntaxBehavior.WARN;
        case REJECT:
        default:
            return GlobalCfgDefn.InvalidAttributeSyntaxBehavior.REJECT;
        }
    }

    @Test(expectedExceptions = LdapException.class)
    public void test_stackoverflow() throws Exception {

        String entryTemplate = "dn: uid={uid},ou=employees,o=test\n" +
                "objectClass: alias\n" +
                "objectClass: top\n" +
                "objectClass: extensibleObject\n" +
                "aliasedObjectName: uid={alias},ou=employees,o=test \n" +
                "uid: {uid}\n";
        final String firstDn = "uid=jdoe0,ou=employees,o=test";
        for(int i = 0; i < 10000; i++) {
            String entryStr = entryTemplate.replace("{uid}", "jdoe" + i).replace("{alias}", "jdoe" + (i + 1));
            Entry entry = TestCaseUtils.makeEntry(entryStr);
            TestCaseUtils.addEntry(entry);
        }
        search(firstDn, SearchScope.WHOLE_SUBTREE, DereferenceAliasesPolicy.ALWAYS);
    }
}
