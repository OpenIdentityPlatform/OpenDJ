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
package org.forgerock.opendj.ldap.schema;

import static org.forgerock.opendj.ldap.schema.SchemaConstants.SYNTAX_DIRECTORY_STRING_OID;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.util.ArrayList;
import java.util.List;

import org.forgerock.i18n.LocalizableMessageBuilder;
import org.forgerock.opendj.ldap.ByteSequence;
import org.forgerock.opendj.ldap.ByteString;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.DecodeException;
import org.forgerock.opendj.ldap.spi.Indexer;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.forgerock.opendj.ldap.DNNormalization;

/** Common normalization limits and index key compatibility for the two DN matching rules. */
public class DNNormalizationTest extends AbstractSchemaTestCase {
    private static final int MAX_BYTES = 1 << 20;

    @DataProvider
    public Object[][] dnRules() {
        return new Object[][] {
            { CoreSchema.getDistinguishedNameMatchingRule(), "" },
            { CoreSchema.getUniqueMemberMatchingRule(), "#'0101'B" }
        };
    }

    @Test(dataProvider = "dnRules")
    public void rejectOversizedInputBeforeDecoding(final MatchingRule rule, final String uid) {
        final ByteSequence value = mock(ByteSequence.class);
        when(value.length()).thenReturn(MAX_BYTES + 1);
        doThrow(new AssertionError("Oversized input must not be decoded")).when(value).toString();
        expectThrows(DecodeException.class, () -> rule.getAssertion(value));
        assertFalse(rule.getSyntax().valueIsAcceptable(value, new LocalizableMessageBuilder()));
    }

    @Test(dataProvider = "dnRules")
    public void countSeparatorsAndUidInResultLimit(final MatchingRule rule, final String uid) throws Exception {
        final String prefix = "cn=";
        final String text = "a".repeat(MAX_BYTES - prefix.length() - uid.length() - 1);
        final ByteString atLimit = ByteString.valueOfUtf8(prefix + text + uid);
        final ByteString aboveLimit = ByteString.valueOfUtf8(prefix + text + "a" + uid);
        assertEquals(rule.normalizeAttributeValue(atLimit).length(), MAX_BYTES);
        assertTrue(rule.getSyntax().valueIsAcceptable(atLimit, new LocalizableMessageBuilder()));
        assertFalse(rule.getSyntax().valueIsAcceptable(aboveLimit, new LocalizableMessageBuilder()));
        expectThrows(DecodeException.class, () -> rule.normalizeAttributeValue(aboveLimit));
        assertEquals(rule.normalizeAttributeValue(ByteString.valueOfUtf8("CN=Alice" + uid)),
                ByteString.valueOfUtf8("\0cn=alice" + uid));
    }

    @Test(dataProvider = "dnRules")
    public void preserveNestedKeys(final MatchingRule rule, final String uid) throws Exception {
        final ByteString expected = ByteString.valueOfUtf8("\0member=\2\0cn=alice" + uid);
        assertEquals(rule.normalizeAttributeValue(ByteString.valueOfUtf8("member=CN=Alice" + uid)), expected);
        assertEquals(rule.normalizeAttributeValue(ByteString.valueOfUtf8("MEMBER=cn=ALICE" + uid)), expected);
    }

    @Test(dataProvider = "dnRules")
    public void compareLeafBytesOnlyBeyondDepthLimit(final MatchingRule rule, final String uid) throws Exception {
        final Indexer indexer = rule.createIndexers(null).iterator().next();
        // The outer rule counts as call 1, so 15 nested DNs put the leaf cn at call 16.
        final String atLimit = "member=uniqueMember=".repeat(7) + "member=";
        assertTrue(caseVariantsHaveEqualKeys(indexer, atLimit, uid), "Call 16 must normalize the leaf cn");
        assertFalse(caseVariantsHaveEqualKeys(indexer, atLimit + "uniqueMember=", uid),
                "The leaf cn must retain its case when it would require call 17");
    }

    private static boolean caseVariantsHaveEqualKeys(final Indexer indexer, final String prefix, final String uid)
            throws DecodeException {
        final List<ByteString> keys = new ArrayList<>();
        indexer.createKeys(Schema.getCoreSchema(), ByteString.valueOfUtf8(prefix + "cn=Alice" + uid), keys);
        indexer.createKeys(Schema.getCoreSchema(), ByteString.valueOfUtf8(prefix + "cn=alice" + uid), keys);
        assertEquals(keys.size(), 2);
        return keys.get(0).equals(keys.get(1));
    }

    @Test(dataProvider = "dnRules")
    public void rejectNestedOutputOverflowBeforeWritingIndexKey(final MatchingRule rule, final String uid)
            throws Exception {
        // The inner DN exceeds 1 MiB once its separator and "testid=" are counted. The raw value stays small.
        final MatchingRuleImpl testIdMatch = mock(MatchingRuleImpl.class);
        when(testIdMatch.normalizeAttributeValue(any(), any()))
                .thenReturn(ByteString.valueOfUtf8("a".repeat(MAX_BYTES)));
        final Schema schema = new SchemaBuilder(Schema.getCoreSchema())
                .buildMatchingRule("1.3.6.1.4.1.32473.1").names("testIdMatch")
                .syntaxOID(SYNTAX_DIRECTORY_STRING_OID).implementation(testIdMatch).addToSchema()
                .buildAttributeType("1.3.6.1.4.1.32473.2").names("testId")
                .syntax(SYNTAX_DIRECTORY_STRING_OID).equalityMatchingRule("testIdMatch").addToSchema()
                .toSchema();
        final Indexer indexer = rule.createIndexers(null).iterator().next();
        final List<ByteString> keys = new ArrayList<>();
        final ByteString value = ByteString.valueOfUtf8("member=testId=a" + uid);
        expectThrows(DecodeException.class, () -> indexer.createKeys(schema, value, keys));
        assertTrue(keys.isEmpty());
        assertFalse(DNNormalization.isActive());

        indexer.createKeys(schema, ByteString.valueOfUtf8("member=cn=Alice" + uid), keys);
        assertEquals(keys, List.of(ByteString.valueOfUtf8("\0member=\2\0cn=alice" + uid)));
    }

    @Test
    public void shareWorkAcrossDifferentRulesAndReleaseItAfterFailure() throws Exception {
        // Three inputs and three outputs, each under 1 MiB but together over 4 MiB.
        final MatchingRule rule = CoreSchema.getDistinguishedNameMatchingRule();
        final ByteString value = ByteString.valueOfUtf8("uniqueMember=member=cn=" + "a".repeat(700 * 1024));
        final List<ByteString> keys = new ArrayList<>();
        final Indexer indexer = rule.createIndexers(null).iterator().next();
        expectThrows(DecodeException.class, () -> indexer.createKeys(Schema.getCoreSchema(), value, keys));
        assertTrue(keys.isEmpty());
        assertFalse(rule.getSyntax().valueIsAcceptable(value, new LocalizableMessageBuilder()));
        final ByteString normal = ByteString.valueOfUtf8("member=cn=Alice");
        indexer.createKeys(Schema.getCoreSchema(), normal, keys);
        assertEquals(keys, List.of(ByteString.valueOfUtf8("\0member=\2\0cn=alice")));
    }

    @Test
    public void cachedParentAndComparisonOrderDoNotChangeKeys() throws Exception {
        final Schema schema = Schema.getCoreSchema().asNonStrictSchema();
        final MatchingRule rule = CoreSchema.getDistinguishedNameMatchingRule();
        final String parent = "uniqueMember=CN=Alice";
        final String name = "cn=Team," + parent;
        final ByteString expected = ByteString.valueOfUtf8("\0uniquemember=\2\0cn=alice\0cn=team");
        assertEquals(rule.normalizeAttributeValue(ByteString.valueOfUtf8(name)), expected);
        final DN first = DN.valueOf(name, schema);
        final int hash = first.hashCode();
        DN.valueOf(parent, schema).toNormalizedByteString();
        final DN second = DN.valueOf("CN=TEAM," + parent, schema);
        assertEquals(second.toNormalizedByteString(), expected);
        assertEquals(first, second);
        assertEquals(second.compareTo(first), 0);
        assertEquals(second.hashCode(), hash);
        assertEquals(rule.normalizeAttributeValue(ByteString.valueOfUtf8(name)), expected);
    }
}
