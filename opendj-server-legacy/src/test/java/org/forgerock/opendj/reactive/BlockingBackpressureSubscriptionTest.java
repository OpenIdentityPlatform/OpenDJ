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

import static org.forgerock.opendj.ldap.responses.Responses.newResult;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.nio.channels.ClosedChannelException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import io.reactivex.rxjava3.subscribers.TestSubscriber;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.responses.Response;
import org.forgerock.opendj.reactive.LDAPClientConnection2.BlockingBackpressureSubscription;
import org.forgerock.opendj.reactive.LDAPClientConnection2.WriteWaitBudget;
import org.opends.server.DirectoryServerTestCase;
import org.testng.annotations.Test;

/** Tests response buffering independently of the LDAP transport. */
@Test(groups = { "precommit" }, sequential = true)
public class BlockingBackpressureSubscriptionTest extends DirectoryServerTestCase {
    private static final int BUFFER_CAPACITY = 32;
    private static final Response RESPONSE = newResult(ResultCode.SUCCESS);

    @Test
    public void reportsWriteTimeoutWithoutDownstreamDemand() {
        final TestSubscriber<Response> downstream = new TestSubscriber<>(0);
        final BlockingBackpressureSubscription responses = subscribe(downstream, 1, new Semaphore(1));

        fillBuffer(responses);
        responses.onNext(RESPONSE);

        downstream.assertNoValues().assertError(ClosedChannelException.class);
    }

    @Test
    public void deliversBufferedResponsesBeforeNormalCompletion() {
        final TestSubscriber<Response> downstream = new TestSubscriber<>(0);
        final BlockingBackpressureSubscription responses = subscribe(downstream, 1, new Semaphore(1));
        responses.onNext(RESPONSE);
        responses.onComplete();

        downstream.assertEmpty();
        downstream.request(1);
        downstream.assertResult(RESPONSE);
    }

    @Test
    public void discardingResponsesPreservesARecordedWriteError() throws Exception {
        final CompletableFuture<Void> responseStarted = new CompletableFuture<>();
        final CompletableFuture<Void> finishResponse = new CompletableFuture<>();
        final TestSubscriber<Response> downstream = new TestSubscriber<Response>() {
            @Override
            public void onNext(Response response) {
                responseStarted.complete(null);
                finishResponse.join();
                super.onNext(response);
            }
        };
        final BlockingBackpressureSubscription responses = subscribe(downstream, 1, new Semaphore(1));
        final ClosedChannelException failure = new ClosedChannelException();

        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            final Future<?> writer = executor.submit(() -> responses.onNext(RESPONSE));
            responseStarted.get(5, TimeUnit.SECONDS);

            responses.onError(failure);
            responses.discardAndComplete();

            finishResponse.complete(null);
            writer.get(5, TimeUnit.SECONDS);
            downstream.assertValue(RESPONSE).assertError(failure).assertNotComplete();
        } finally {
            finishResponse.complete(null);
            downstream.cancel();
            executor.shutdownNow();
        }
    }

    @Test
    public void discardsBufferedResponsesAfterNormalCompletion() {
        final TestSubscriber<Response> downstream = new TestSubscriber<>(0);
        final BlockingBackpressureSubscription responses = subscribe(downstream, 1, new Semaphore(1));
        responses.complete(RESPONSE);
        downstream.assertEmpty();

        responses.discardAndComplete();

        downstream.request(1);
        downstream.assertResult();
    }

    @Test(timeOut = 5000)
    public void doesNotWaitWhenConnectionWriteSlotsAreExhausted() {
        final TestSubscriber<Response> downstream = new TestSubscriber<>(0);
        final BlockingBackpressureSubscription responses = subscribe(downstream, 30000, new Semaphore(0));

        fillBuffer(responses);
        responses.onNext(RESPONSE);

        downstream.assertNoValues().assertError(ClosedChannelException.class);
    }

    @Test(timeOut = 5000)
    public void doesNotWaitWhenServerWriteWaitBudgetIsExhausted() {
        final WriteWaitBudget budget = new WriteWaitBudget(() -> 1);
        assertTrue(budget.tryAcquire());
        try {
            final Semaphore connectionPermit = new Semaphore(1);
            final TestSubscriber<Response> downstream = new TestSubscriber<>(0);
            final BlockingBackpressureSubscription responses = subscribe(downstream, 30000, connectionPermit, budget);

            fillBuffer(responses);
            responses.onNext(RESPONSE);

            downstream.assertNoValues().assertError(ClosedChannelException.class);
            assertEquals(connectionPermit.availablePermits(), 1);
        } finally {
            budget.release();
        }
    }

    @Test
    public void cancellationReleasesWaitingWriter() throws Exception {
        final CountDownLatch tryingToWait = new CountDownLatch(1);
        final Semaphore permit = new Semaphore(1) {
            @Override
            public boolean tryAcquire() {
                final boolean acquired = super.tryAcquire();
                tryingToWait.countDown();
                return acquired;
            }
        };
        final WriteWaitBudget budget = new WriteWaitBudget(() -> 1);
        final TestSubscriber<Response> downstream = new TestSubscriber<>(0);
        final BlockingBackpressureSubscription responses = subscribe(downstream, 30000, permit, budget);
        fillBuffer(responses);

        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            final Future<?> writer = executor.submit(() -> responses.onNext(RESPONSE));
            assertTrue(tryingToWait.await(5, TimeUnit.SECONDS));
            downstream.cancel();
            writer.get(5, TimeUnit.SECONDS);
            assertEquals(permit.availablePermits(), 1);
            assertTrue(budget.tryAcquire());
            budget.release();
            downstream.assertEmpty();
        } finally {
            downstream.cancel();
            executor.shutdownNow();
        }
    }

    private static void fillBuffer(BlockingBackpressureSubscription responses) {
        for (int i = 0; i < BUFFER_CAPACITY; i++) {
            responses.onNext(RESPONSE);
        }
    }

    private static BlockingBackpressureSubscription subscribe(TestSubscriber<Response> downstream, long timeout,
            Semaphore permit) {
        return subscribe(downstream, timeout, permit, new WriteWaitBudget(() -> 1));
    }

    private static BlockingBackpressureSubscription subscribe(TestSubscriber<Response> downstream, long timeout,
            Semaphore permit, WriteWaitBudget budget) {
        final BlockingBackpressureSubscription responses =
                new BlockingBackpressureSubscription(timeout, permit, budget, ignored -> { });
        responses.subscribe(downstream);
        return responses;
    }
}
