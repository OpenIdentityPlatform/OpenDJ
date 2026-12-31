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
package com.forgerock.opendj.util;

import static com.forgerock.opendj.ldap.CoreMessages.WARN_ATTR_SYNTAX_INTEGER_TOO_LONG;

import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.opendj.ldap.ByteSequence;

/** Bounds the cost of decimal conversion to BigInteger. */
public final class IntegerLimits {
    /** Maximum number of decimal digits, excluding an optional sign. */
    public static final int MAX_DIGITS = 4096;

    private IntegerLimits() {
    }

    /**
     * Checks the length before decoding an ASCII integer. The caller validates the syntax,
     * including whether a leading plus sign is allowed.
     *
     * @param value the encoded integer
     * @return whether the value exceeds the digit limit
     */
    public static boolean exceedsDigitLimit(final ByteSequence value) {
        final int length = value.length();
        if (length <= MAX_DIGITS) {
            return false;
        }
        final byte first = value.byteAt(0);
        return length > MAX_DIGITS + 1 || (first != '-' && first != '+');
    }

    /** Returns the diagnostic without including the input value. */
    public static LocalizableMessage tooLongMessage() {
        return WARN_ATTR_SYNTAX_INTEGER_TOO_LONG.get(MAX_DIGITS);
    }
}
