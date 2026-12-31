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
 * Copyright 2009 Sun Microsystems, Inc.
 * Portions copyright 2014-2016 ForgeRock AS.
 * Portions Copyright 2026 3A Systems, LLC.
 */
package org.forgerock.opendj.ldap.schema;

import static com.forgerock.opendj.ldap.CoreMessages.WARN_ATTR_SYNTAX_INTEGER_TOO_LONG;
import static org.forgerock.opendj.ldap.schema.SchemaConstants.SYNTAX_INTEGER_OID;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.expectThrows;

import java.util.List;

import org.forgerock.i18n.LocalizableMessageBuilder;
import org.forgerock.opendj.ldap.ByteSequence;
import org.forgerock.opendj.ldap.ByteString;
import org.forgerock.opendj.ldap.DecodeException;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Integer syntax tests. */
@Test
public class IntegerSyntaxTest extends AbstractSyntaxTestCase {
    @Override
    @DataProvider(name = "acceptableValues")
    public Object[][] createAcceptableValues() {
        return new Object [][] {
            {"9".repeat(4096), true},
            {"-" + "9".repeat(4096), true},
            {"9".repeat(4097), false},
            {"-" + "9".repeat(4097), false},
            {"123", true},
            {"987654321", true},
            {"-1", true},
            {"10001", true},
            {"001", false},
            {"-01", false},
            {"12345678\u2163", false},
            {" 123", false},
            {"123 ", false}
        };
    }

    @Test
    public void rejectOversizedIntegerBeforeDecoding() {
        final ByteSequence value = mock(ByteSequence.class, delegatesTo(ByteString.valueOfUtf8("9".repeat(4097))));
        doThrow(new AssertionError("Oversized integer must not be decoded")).when(value).toString();
        final String expected = WARN_ATTR_SYNTAX_INTEGER_TOO_LONG.get(4096).toString();

        final Syntax syntax = getRule();
        final LocalizableMessageBuilder reason = new LocalizableMessageBuilder();
        assertFalse(syntax.valueIsAcceptable(value, reason));
        assertEquals(reason.toString(), expected);

        for (MatchingRule rule : List.of(syntax.getEqualityMatchingRule(), syntax.getOrderingMatchingRule())) {
            final DecodeException error = expectThrows(DecodeException.class, () -> rule.getAssertion(value));
            assertEquals(error.getMessage(), expected);
        }
    }

    @Override
    protected Syntax getRule() {
        return Schema.getCoreSchema().getSyntax(SYNTAX_INTEGER_OID);
    }
}
