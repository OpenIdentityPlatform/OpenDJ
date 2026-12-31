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
package com.forgerock.opendj.ldap;

import static com.forgerock.opendj.ldap.CoreMessages.ERR_DN_NORMALIZATION_LIMIT;

import java.util.function.Supplier;

import org.forgerock.i18n.LocalizedIllegalArgumentException;
import org.forgerock.opendj.ldap.ByteSequence;
import org.forgerock.opendj.ldap.ByteString;
import org.forgerock.opendj.ldap.DecodeException;

/**
 * Bounds a single DN matching rule invocation, including all nested DN and name-and-UID values.
 * MatchingRule.normalizeAttributeValue has no context parameter. The scope exists only while
 * synchronously computing the outer value and never retains a DN or the input on the worker.
 */
public final class DNNormalization {
    private static final int MAX_BYTES = 1 << 20;
    // Allow a full-size input and output plus the same amount for embedded names.
    private static final int MAX_WORK = 4 * MAX_BYTES;
    private static final int MAX_DEPTH = 16;
    private static final ThreadLocal<DNNormalization> CURRENT = new ThreadLocal<>();

    private int remaining = MAX_WORK;
    private int depth;

    private DNNormalization() {
    }

    /** Returns whether a matching rule is computing a bounded, private representation. */
    public static boolean isActive() {
        return CURRENT.get() != null;
    }

    /** Checks the input before conversion to text and shares the byte budget across both rules. */
    public static ByteString normalize(final ByteSequence input, final Supplier<ByteString> action)
            throws DecodeException {
        DNNormalization budget = CURRENT.get();
        if (budget == null) {
            budget = new DNNormalization();
            CURRENT.set(budget);
        }
        if (budget.depth == MAX_DEPTH) {
            // As for an undecodable AVA, keep the remaining nested value opaque.
            throw DecodeException.error(ERR_DN_NORMALIZATION_LIMIT.get());
        }
        budget.depth++;
        try {
            budget.reserve(0, input.length());
            return action.get();
        } catch (final LimitExceeded e) {
            // AVA handles DecodeException locally. Abort the entire computation before converting
            // a resource failure, otherwise a sibling could continue with a depleted budget.
            if (budget.depth > 1) {
                throw e;
            }
            throw DecodeException.error(ERR_DN_NORMALIZATION_LIMIT.get());
        } catch (final LocalizedIllegalArgumentException e) {
            throw DecodeException.error(e.getMessageObject());
        } finally {
            if (--budget.depth == 0) {
                CURRENT.remove();
            }
        }
    }

    /** Charges emitted bytes before growing the destination, including escaping and optional UIDs. */
    public static void reserveOutput(final int offset, final int count) {
        final DNNormalization budget = CURRENT.get();
        if (budget != null) {
            budget.reserve(offset, count);
        }
    }

    private void reserve(final int offset, final int count) {
        if (count > MAX_BYTES - offset || count > remaining) {
            throw new LimitExceeded();
        }
        remaining -= count;
    }

    private static final class LimitExceeded extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
