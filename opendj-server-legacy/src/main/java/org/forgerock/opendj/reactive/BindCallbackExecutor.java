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

import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounds LDAP Bind callbacks from reservation through completion. */
final class BindCallbackExecutor {
    private final Executor executor;
    private final Semaphore slots;

    BindCallbackExecutor(int capacity, Executor executor) {
        this.executor = executor;
        this.slots = new Semaphore(capacity);
    }

    Reservation tryReserve() {
        return slots.tryAcquire() ? new Reservation() : null;
    }

    final class Reservation implements AutoCloseable {
        private final AtomicBoolean released = new AtomicBoolean();

        void executeAfter(Runnable submitResponse, Runnable callback) {
            boolean queued = false;
            try {
                submitResponse.run();
                executor.execute(() -> {
                    try {
                        callback.run();
                    } finally {
                        close();
                    }
                });
                queued = true;
            } finally {
                if (!queued) {
                    close();
                }
            }
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                slots.release();
            }
        }
    }
}
