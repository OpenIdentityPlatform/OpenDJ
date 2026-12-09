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
package org.forgerock.opendj.reactive;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.expectThrows;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;

import org.opends.server.DirectoryServerTestCase;
import org.testng.annotations.Test;

@Test(groups = { "precommit" }, sequential = true)
public class BindCallbackExecutorTest extends DirectoryServerTestCase {
    public void reservesCapacityUntilTheCallbackFinishes() {
        final Queue<Runnable> tasks = new ArrayDeque<>();
        final BindCallbackExecutor executor = new BindCallbackExecutor(1, tasks::add);
        final List<String> events = new ArrayList<>();
        final BindCallbackExecutor.Reservation reservation = executor.tryReserve();
        assertNotNull(reservation);
        assertNull(executor.tryReserve(), "The reservation must count while the response is pending");

        reservation.executeAfter(() -> events.add("response"), () -> {
            assertNull(executor.tryReserve(), "The reservation must count while the callback is running");
            events.add("callback");
        });
        assertEquals(events, Arrays.asList("response"));
        assertNull(executor.tryReserve(), "The reservation must count while the callback is queued");

        tasks.remove().run();
        assertEquals(events, Arrays.asList("response", "callback"));
        assertNotNull(executor.tryReserve());
    }

    public void releasesCapacityWhenCallbackThrows() {
        final Queue<Runnable> tasks = new ArrayDeque<>();
        final BindCallbackExecutor executor = new BindCallbackExecutor(1, tasks::add);
        executor.tryReserve().executeAfter(() -> { }, () -> {
            throw new IllegalStateException("plugin failure");
        });

        expectThrows(IllegalStateException.class, () -> tasks.remove().run());
        assertNotNull(executor.tryReserve());
    }

    public void releasesCapacityWhenResponseSubmissionThrows() {
        final Queue<Runnable> tasks = new ArrayDeque<>();
        final BindCallbackExecutor executor = new BindCallbackExecutor(1, tasks::add);
        final BindCallbackExecutor.Reservation reservation = executor.tryReserve();

        expectThrows(IllegalStateException.class, () -> reservation.executeAfter(() -> {
            throw new IllegalStateException("response failure");
        }, () -> { }));

        assertEquals(tasks.size(), 0);
        assertNotNull(executor.tryReserve());
    }

    public void releasesAnUnusedReservationOnlyOnce() {
        final BindCallbackExecutor executor = new BindCallbackExecutor(1, Runnable::run);
        final BindCallbackExecutor.Reservation unused = executor.tryReserve();
        unused.close();
        unused.close();

        assertNotNull(executor.tryReserve());
        assertNull(executor.tryReserve());
    }
}
