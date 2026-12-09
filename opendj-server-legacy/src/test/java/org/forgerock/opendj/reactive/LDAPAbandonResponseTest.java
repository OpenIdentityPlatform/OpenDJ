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

import static org.forgerock.opendj.ldap.spi.LdapMessages.newRequestEnvelope;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.reactivex.rxjava3.subscribers.TestSubscriber;
import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.opendj.io.ASN1;
import org.forgerock.opendj.ldap.ByteString;
import org.forgerock.opendj.ldap.ByteStringBuilder;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.DereferenceAliasesPolicy;
import org.forgerock.opendj.ldap.LDAPClientContext;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.SearchScope;
import org.forgerock.opendj.ldap.responses.BindResult;
import org.forgerock.opendj.ldap.responses.Response;
import org.forgerock.opendj.ldap.responses.Result;
import org.forgerock.opendj.ldap.responses.SearchResultEntry;
import org.forgerock.opendj.ldap.spi.LdapMessages.LdapRequestEnvelope;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.api.LocalBackend;
import org.opends.server.api.plugin.InternalDirectoryServerPlugin;
import org.opends.server.api.plugin.PluginResult;
import org.opends.server.api.plugin.PluginType;
import org.opends.server.controls.PersistentSearchChangeType;
import org.opends.server.controls.PersistentSearchControl;
import org.opends.server.core.DirectoryServer;
import org.opends.server.core.PersistentSearch;
import org.opends.server.core.SearchOperation;
import org.opends.server.protocols.ldap.AbandonRequestProtocolOp;
import org.opends.server.protocols.ldap.BindRequestProtocolOp;
import org.opends.server.protocols.ldap.LDAPFilter;
import org.opends.server.protocols.ldap.LDAPMessage;
import org.opends.server.protocols.ldap.ProtocolOp;
import org.opends.server.protocols.ldap.SearchRequestProtocolOp;
import org.opends.server.types.CancelRequest;
import org.opends.server.types.CanceledOperationException;
import org.opends.server.types.Control;
import org.opends.server.types.DirectoryException;
import org.opends.server.types.DisconnectReason;
import org.opends.server.types.LDAPException;
import org.opends.server.types.Operation;
import org.opends.server.types.operation.PostResponseBindOperation;
import org.opends.server.workflowelement.localbackend.LocalBackendSearchOperation;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Exercises the request publishers with a controlled work queue and no socket. */
@Test(groups = { "precommit" }, sequential = true)
public class LDAPAbandonResponseTest extends DirectoryServerTestCase {
    private LDAPClientConnection2 connection;

    @BeforeClass
    public void startServer() throws Exception {
        TestCaseUtils.startServer();
    }

    @Test
    public void searchCancelledByRejectedBindDoesNotKeepALatePersistentRegistration() throws Exception {
        final TestSubscriber<Response> searchResponses = new TestSubscriber<>();
        final Control persistent = new PersistentSearchControl(
                EnumSet.allOf(PersistentSearchChangeType.class), true, false);
        final SearchOperation search = submitSearch(searchResponses, TestCaseUtils.TEST_ROOT_DN_STRING,
                Collections.singletonList(persistent));
        final LocalBackend<?> backend = mock(LocalBackend.class);
        doAnswer(invocation -> {
            final TestSubscriber<Response> bindResponses = new TestSubscriber<>();
            submitBind(true, bindResponses, () -> { });
            assertBindResult(bindResponses, ResultCode.BUSY);
            return null;
        }).when(backend).registerPersistentSearch(any(PersistentSearch.class));

        final LocalBackendSearchOperation localSearch = new LocalBackendSearchOperation(search);
        expectThrows(CanceledOperationException.class, () -> localSearch.processLocalSearch(backend));

        assertTrue(connection.getPersistentSearches().isEmpty(),
                "A Search cancelled by Bind retained its late registration");
        searchResponses.assertResult();
    }

    @BeforeMethod
    public void openConnection() {
        final LDAPConnectionHandler2 handler = DirectoryServer.getConnectionHandlers().stream()
                .filter(LDAPConnectionHandler2.class::isInstance)
                .map(LDAPConnectionHandler2.class::cast)
                .findFirst().orElseThrow();
        final LDAPClientContext client = mock(LDAPClientContext.class);
        final InetSocketAddress address = new InetSocketAddress("127.0.0.1", 389);
        when(client.getPeerAddress()).thenReturn(address);
        when(client.getLocalAddress()).thenReturn(address);
        connection = new LDAPClientConnection2(handler, client, "LDAP", false);
    }

    @AfterMethod
    public void closeConnection() {
        connection.disconnect(DisconnectReason.CLIENT_DISCONNECT, false, null);
    }

    @Test
    public void queuedAbandonCompletesWithoutResponse() throws Exception {
        final TestSubscriber<Response> response = new TestSubscriber<>();
        final Operation operation = queueAbandon(response);

        response.assertEmpty();
        operation.run();
        operation.operationCompleted();

        response.assertResult();
    }

    @Test
    public void abandonRemovedByBindCompletesWithoutResponse() throws Exception {
        final TestSubscriber<Response> response = new TestSubscriber<>();
        connection.handle(operation -> { }, request(2, new AbandonRequestProtocolOp(1))).subscribe(response);

        connection.cancelAllOperationsExcept(new CancelRequest(true, LocalizableMessage.raw("Bind")), 3);

        response.assertResult();
    }

    @DataProvider
    public Object[][] persistence() {
        return new Object[][] { { false }, { true } };
    }

    @Test(dataProvider = "persistence")
    public void rejectedAbandonStopsActiveSearchAndCompletesBothStreams(boolean persistent) throws Exception {
        final boolean notify = DirectoryServer.getCoreConfigManager().isNotifyAbandonedOperations();
        setNotifyAbandonedOperations(false);
        try {
            final AtomicReference<Operation> operation = new AtomicReference<>();
            final TestSubscriber<Response> entries = new TestSubscriber<>(1);
            final SearchRequestProtocolOp searchRequest = new SearchRequestProtocolOp(ByteString.empty(),
                    SearchScope.BASE_OBJECT, DereferenceAliasesPolicy.NEVER, 0, 0, false,
                    LDAPFilter.decode("(objectClass=*)"), Collections.emptySet());
            connection.handle(operation::set, request(1, searchRequest)).subscribe(entries);
            final SearchOperation search = (SearchOperation) operation.get();
            final PersistentSearch persistentSearch =
                    persistent ? new PersistentSearch(search, Collections.emptySet(), false, false) : null;
            if (persistentSearch != null) {
                persistentSearch.enable();
            }
            final org.opends.server.types.SearchResultEntry entry = new org.opends.server.types.SearchResultEntry(
                    TestCaseUtils.makeEntry("dn: cn=test", "objectClass: top", "cn: test"));
            connection.sendSearchEntry(search, entry);
            entries.assertValueCount(1).assertValueAt(0, SearchResultEntry.class::isInstance);
            connection.sendSearchEntry(search, entry);

            final TestSubscriber<Response> abandon = new TestSubscriber<>();
            try {
                final LdapRequestEnvelope abandonRequest = request(2, new AbandonRequestProtocolOp(1));
                final CompletableFuture<Void> submitted = CompletableFuture.runAsync(() -> connection.handle(
                        rejected -> {
                            throw new DirectoryException(ResultCode.BUSY, ResultCode.BUSY.getName());
                        }, abandonRequest).subscribe(abandon));
                // The Search worker can finish only after this submission returns.
                submitted.get(3, TimeUnit.SECONDS);

                entries.awaitDone(5, TimeUnit.SECONDS).assertComplete();
                assertNotNull(search.getCancelRequest());
                abandon.awaitDone(3, TimeUnit.SECONDS).assertResult();
                assertTrue(connection.getPersistentSearches().isEmpty());

                connection.sendSearchEntry(search, entry);
                search.run();
                entries.request(Long.MAX_VALUE);
                entries.assertValueCount(1).assertNoErrors();
            } finally {
                if (persistentSearch != null) {
                    persistentSearch.cancel();
                }
                search.operationCompleted();
            }
        } finally {
            setNotifyAbandonedOperations(notify);
        }
    }

    @DataProvider
    public Object[][] queueRejection() {
        return new Object[][] { { false }, { true } };
    }

    @Test(dataProvider = "queueRejection")
    public void abandonDiscardsOrdinarySearchResponsesAfterOperationCompletion(boolean rejected) throws Exception {
        final boolean notify = DirectoryServer.getCoreConfigManager().isNotifyAbandonedOperations();
        setNotifyAbandonedOperations(false);
        try {
            final TestSubscriber<Response> entries = new TestSubscriber<>(1);
            final SearchOperation search = submitSearch(entries, "", Collections.emptyList());
            final org.opends.server.types.SearchResultEntry entry = new org.opends.server.types.SearchResultEntry(
                    TestCaseUtils.makeEntry("dn: cn=test", "objectClass: top", "cn: test"));
            connection.sendSearchEntry(search, entry);
            connection.sendSearchEntry(search, entry);
            search.setResultCode(ResultCode.SUCCESS);
            search.sendSearchResultDone();
            search.operationCompleted();
            assertNull(connection.getOperationInProgress(1));
            entries.assertValueCount(1).assertNotComplete();

            abandonSearch(rejected);

            entries.request(Long.MAX_VALUE);
            entries.assertValueCount(1).assertValueAt(0, SearchResultEntry.class::isInstance)
                    .assertComplete().assertNoErrors();
        } finally {
            setNotifyAbandonedOperations(notify);
        }
    }

    @DataProvider
    public Object[][] persistentAbandon() {
        return new Object[][] {
            { false, false, false }, { false, true, false }, { true, false, false }, { true, true, false },
            { false, false, true }, { false, true, true }, { true, false, true }, { true, true, true }
        };
    }

    @Test(dataProvider = "persistentAbandon")
    public void abandonCancelsPersistentSearchAfterInitialPhase(boolean rejected, boolean notify,
            boolean operationRemoved) throws Exception {
        final boolean previousNotify = DirectoryServer.getCoreConfigManager().isNotifyAbandonedOperations();
        setNotifyAbandonedOperations(notify);
        try {
            final TestSubscriber<Response> entries = new TestSubscriber<>(0);
            final Control persistent = new PersistentSearchControl(
                    EnumSet.allOf(PersistentSearchChangeType.class), true, false);
            final SearchOperation search = submitSearch(entries, TestCaseUtils.TEST_ROOT_DN_STRING,
                    Collections.singletonList(persistent));
            try {
                search.run();
                assertEquals(search.getCancelResult().getResultCode(), ResultCode.TOO_LATE);
                assertEquals(connection.getOperationInProgress(1), search, String.valueOf(search.getErrorMessage()));
                assertEquals(connection.getPersistentSearches().size(), 1);
                if (operationRemoved) {
                    search.operationCompleted();
                    assertNull(connection.getOperationInProgress(1));
                }
                final org.opends.server.types.SearchResultEntry entry = new org.opends.server.types.SearchResultEntry(
                        TestCaseUtils.makeEntry("dn: cn=test", "objectClass: top", "cn: test"));
                for (int i = 0; i < 32; i++) {
                    connection.sendSearchEntry(search, entry);
                }
                entries.assertEmpty();

                abandonSearch(rejected);

                assertTrue(connection.getPersistentSearches().isEmpty());
                entries.request(Long.MAX_VALUE);
                if (notify) {
                    entries.assertValue(response -> response instanceof Result
                            && ((Result) response).getResultCode() == ResultCode.CANCELLED)
                            .assertComplete().assertNoErrors();
                    if (!operationRemoved) {
                        assertReplacementSurvivesCompletion(search);
                    }
                } else {
                    entries.assertResult();
                }
            } finally {
                connection.getPersistentSearches().forEach(PersistentSearch::cancel);
                search.operationCompleted();
            }
        } finally {
            setNotifyAbandonedOperations(previousNotify);
        }
    }

    private void assertReplacementSurvivesCompletion(SearchOperation original) throws IOException, LDAPException {
        final TestSubscriber<Response> responses = new TestSubscriber<>();
        final SearchOperation replacement = submitSearch(responses, "", Collections.emptyList());
        try {
            original.operationCompleted();
            assertSame(connection.getOperationInProgress(1), replacement);
        } finally {
            replacement.operationCompleted();
            responses.cancel();
        }
    }

    @Test(dataProvider = "queueRejection")
    public void bindRetiresPendingSearchCancellation(boolean rejected) throws Exception {
        final boolean previousNotify = DirectoryServer.getCoreConfigManager().isNotifyAbandonedOperations();
        setNotifyAbandonedOperations(true);
        final TestSubscriber<Response> searchResponses = new TestSubscriber<>(0);
        try {
            startPersistentSearch(searchResponses);
            abandonSearch(false);
            searchResponses.assertEmpty();

            final TestSubscriber<Response> bindResponses = new TestSubscriber<>();
            submitBind(rejected, bindResponses, () -> searchResponses.request(1));
            assertBindResult(bindResponses, rejected ? ResultCode.BUSY : ResultCode.SUCCESS);

            final TestSubscriber<Response> replacementResponses = new TestSubscriber<>();
            final SearchOperation replacement = submitSearch(replacementResponses, "", Collections.emptyList());
            replacement.run();
            replacement.operationCompleted();
            replacementResponses.assertValueAt(replacementResponses.values().size() - 1,
                    response -> response instanceof Result && ((Result) response).getResultCode() == ResultCode.SUCCESS)
                    .assertComplete().assertNoErrors();
            searchResponses.request(Long.MAX_VALUE);
            searchResponses.assertResult();
        } finally {
            connection.getPersistentSearches().forEach(PersistentSearch::cancel);
            searchResponses.cancel();
            setNotifyAbandonedOperations(previousNotify);
        }
    }

    @Test
    public void rejectedBindCancelsOutstandingSearchBeforeResponding() throws Exception {
        final boolean previousNotify = DirectoryServer.getCoreConfigManager().isNotifyAbandonedOperations();
        setNotifyAbandonedOperations(true);
        final TestSubscriber<Response> searchResponses = new TestSubscriber<>();
        try {
            startPersistentSearch(searchResponses);
            final TestSubscriber<Response> bindResponses = new TestSubscriber<>();
            submitBind(true, bindResponses, () -> {
                assertTrue(connection.getPersistentSearches().isEmpty());
                searchResponses.assertResult();
            });
            assertBindResult(bindResponses, ResultCode.BUSY);
        } finally {
            connection.getPersistentSearches().forEach(PersistentSearch::cancel);
            searchResponses.cancel();
            setNotifyAbandonedOperations(previousNotify);
        }
    }

    @Test
    public void rejectedBindCompletesEarlierQueuedAbandon() throws Exception {
        final boolean previousNotify = DirectoryServer.getCoreConfigManager().isNotifyAbandonedOperations();
        setNotifyAbandonedOperations(true);
        final TestSubscriber<Response> searchResponses = new TestSubscriber<>();
        try {
            startPersistentSearch(searchResponses);
            final TestSubscriber<Response> abandonResponses = new TestSubscriber<>();
            final Operation abandon = queueAbandon(abandonResponses);

            final TestSubscriber<Response> bindResponses = new TestSubscriber<>();
            submitBind(true, bindResponses, () -> { });
            assertBindResult(bindResponses, ResultCode.BUSY);
            assertNull(connection.getOperationInProgress(abandon.getMessageID()));
            searchResponses.assertResult();
            abandonResponses.assertResult();

            abandon.run();
            abandon.operationCompleted();

            searchResponses.assertResult();
            abandonResponses.assertResult();
            assertTrue(connection.getPersistentSearches().isEmpty());
        } finally {
            connection.getPersistentSearches().forEach(PersistentSearch::cancel);
            searchResponses.cancel();
            setNotifyAbandonedOperations(previousNotify);
        }
    }

    @Test(dataProvider = "queueRejection")
    public void bindBlocksNewRequestsUntilItsResponseIsPublished(boolean rejected) throws Exception {
        final TestSubscriber<Response> bindResponses = new TestSubscriber<>(0);
        try {
            submitBind(rejected, bindResponses, () -> { });
            bindResponses.assertEmpty();

            final TestSubscriber<Response> searchResponses = new TestSubscriber<>();
            try {
                assertNull(submitSearch(searchResponses, "", Collections.emptyList()),
                        "Search reached the worker queue before BindResponse");
            } finally {
                searchResponses.cancel();
            }
        } finally {
            bindResponses.cancel();
        }
    }

    @Test
    public void cancellingUnpublishedBindResponseReleasesRequestAdmission() throws Exception {
        final TestSubscriber<Response> bindResponses = new TestSubscriber<>(0);
        submitBind(false, bindResponses, () -> { });
        bindResponses.assertEmpty();
        bindResponses.cancel();

        final TestSubscriber<Response> searchResponses = new TestSubscriber<>();
        try {
            assertNotNull(submitSearch(searchResponses, "", Collections.emptyList()));
        } finally {
            searchResponses.cancel();
        }
    }

    @Test(dataProvider = "queueRejection")
    public void bindResponsePublicationFailureReleasesRequestAdmission(boolean rejected) throws Exception {
        final IllegalStateException failure = new IllegalStateException("response publication failed");
        final TestSubscriber<Response> bindResponses = new TestSubscriber<>();
        submitBind(rejected, bindResponses, () -> { throw failure; });
        bindResponses.assertError(failure).assertNoValues();

        final TestSubscriber<Response> searchResponses = new TestSubscriber<>();
        try {
            assertNotNull(submitSearch(searchResponses, "", Collections.emptyList()));
        } finally {
            searchResponses.cancel();
        }
    }

    @Test(dataProvider = "queueRejection")
    public void bindDefersResponseDuringSearchCancellationHandoff(boolean rejected) throws Exception {
        final boolean previousNotify = DirectoryServer.getCoreConfigManager().isNotifyAbandonedOperations();
        setNotifyAbandonedOperations(true);
        final CompletableFuture<Void> handoffStarted = new CompletableFuture<>();
        final CompletableFuture<Void> finishHandoff = new CompletableFuture<>();
        final TestSubscriber<Response> bindResponses = new TestSubscriber<>();
        final CompletableFuture<Integer> responsesAtPostResponse = new CompletableFuture<>();
        final InternalDirectoryServerPlugin plugin =
                new InternalDirectoryServerPlugin(DN.valueOf("cn=Bind Response Ordering Test"),
                        EnumSet.of(PluginType.POST_RESPONSE_BIND), false) {
                    @Override
                    public PluginResult.PostResponse doPostResponse(PostResponseBindOperation bind) {
                        if (bind.getClientConnection() == connection) {
                            responsesAtPostResponse.complete(bindResponses.values().size());
                        }
                        return PluginResult.PostResponse.continueOperationProcessing();
                    }
                };
        final TestSubscriber<Response> searchResponses = new TestSubscriber<Response>(0) {
            @Override
            public void onNext(Response response) {
                handoffStarted.complete(null);
                finishHandoff.join();
                super.onNext(response);
            }
        };
        DirectoryServer.registerInternalPlugin(plugin);
        try {
            startPersistentSearch(searchResponses);
            abandonSearch(false);
            final CompletableFuture<Void> drain = CompletableFuture.runAsync(() -> searchResponses.request(1));
            handoffStarted.get(5, TimeUnit.SECONDS);

            CompletableFuture.runAsync(() -> {
                try {
                    submitBind(rejected, bindResponses, () -> searchResponses.assertValueCount(1));
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            }).get(5, TimeUnit.SECONDS);
            bindResponses.assertEmpty();
            assertFalse(responsesAtPostResponse.isDone(), "Bind post-response plugin ran before the handoff finished");
            finishHandoff.complete(null);
            drain.get(5, TimeUnit.SECONDS);

            bindResponses.awaitDone(5, TimeUnit.SECONDS);
            assertBindResult(bindResponses, rejected ? ResultCode.BUSY : ResultCode.SUCCESS);
            if (rejected) {
                assertFalse(responsesAtPostResponse.isDone());
            } else {
                assertEquals(responsesAtPostResponse.get(5, TimeUnit.SECONDS).intValue(), 1);
            }
            searchResponses.assertValue(response -> response instanceof Result
                    && ((Result) response).getResultCode() == ResultCode.CANCELLED).assertComplete().assertNoErrors();
        } finally {
            finishHandoff.complete(null);
            DirectoryServer.deregisterInternalPlugin(plugin);
            connection.getPersistentSearches().forEach(PersistentSearch::cancel);
            searchResponses.cancel();
            setNotifyAbandonedOperations(previousNotify);
        }
    }

    private void startPersistentSearch(TestSubscriber<Response> responses) throws IOException, LDAPException {
        final Control persistent = new PersistentSearchControl(
                EnumSet.allOf(PersistentSearchChangeType.class), true, false);
        final SearchOperation search = submitSearch(responses, TestCaseUtils.TEST_ROOT_DN_STRING,
                Collections.singletonList(persistent));
        search.run();
        search.operationCompleted();
    }

    private void submitBind(boolean rejected, TestSubscriber<Response> responses, Runnable onResponse)
            throws IOException {
        final BindRequestProtocolOp bind = new BindRequestProtocolOp(ByteString.empty(), 3, ByteString.empty());
        final LdapRequestEnvelope envelope = request(3, bind);
        connection.handle(operation -> {
            if (rejected) {
                throw new DirectoryException(ResultCode.BUSY, ResultCode.BUSY.getName());
            }
            operation.run();
            operation.operationCompleted();
        }, envelope).onNext(response -> {
            onResponse.run();
            if (response instanceof BindResult) {
                envelope.notifyBindResponseHandoff();
            }
        }).subscribe(responses);
    }

    private void assertBindResult(TestSubscriber<Response> responses, ResultCode expected) {
        responses.awaitDone(5, TimeUnit.SECONDS).assertValue(response -> response instanceof BindResult
                && ((BindResult) response).getResultCode() == expected).assertComplete().assertNoErrors();
    }

    @Test
    public void queuedAbandonKeepsNewSearchWithReusedMessageId() throws Exception {
        final TestSubscriber<Response> originalResponses = new TestSubscriber<>();
        final SearchOperation original = submitSearch(originalResponses, "", Collections.emptyList());
        final TestSubscriber<Response> abandonResponses = new TestSubscriber<>();
        final Operation abandon = queueAbandon(abandonResponses);
        original.operationCompleted();
        final TestSubscriber<Response> replacementResponses = new TestSubscriber<>();
        final SearchOperation replacement = submitSearch(replacementResponses, "", Collections.emptyList());
        try {
            abandon.run();
            abandon.operationCompleted();

            abandonResponses.assertResult();
            assertNull(replacement.getCancelRequest());
        } finally {
            replacement.operationCompleted();
            originalResponses.cancel();
            replacementResponses.cancel();
        }
    }

    @Test
    public void persistentCancellationKeepsNewSearchWithReusedMessageId() throws Exception {
        final TestSubscriber<Response> originalResponses = new TestSubscriber<>();
        final SearchOperation original = submitSearch(originalResponses, "", Collections.emptyList());
        original.operationCompleted();
        final TestSubscriber<Response> replacementResponses = new TestSubscriber<>();
        final SearchOperation replacement = submitSearch(replacementResponses, "", Collections.emptyList());

        final PersistentSearch first = new PersistentSearch(original, Collections.emptySet(), false, false);
        final PersistentSearch sibling = new PersistentSearch(original, Collections.emptySet(), false, false);
        final PersistentSearch newSearch = new PersistentSearch(replacement, Collections.emptySet(), false, false);
        first.enable();
        sibling.enable();
        // The callback runs after the old registration is removed and before its siblings are canceled.
        first.registerCancellationCallback(ignored -> newSearch.enable());
        try {
            first.cancel();

            assertEquals(connection.getPersistentSearches(), Collections.singletonList(newSearch));
        } finally {
            connection.getPersistentSearches().forEach(PersistentSearch::cancel);
            replacement.operationCompleted();
            originalResponses.cancel();
            replacementResponses.cancel();
        }
    }

    private SearchOperation submitSearch(TestSubscriber<Response> entries, String baseDn, List<Control> controls)
            throws IOException, LDAPException {
        final AtomicReference<Operation> operation = new AtomicReference<>();
        final SearchRequestProtocolOp searchRequest = new SearchRequestProtocolOp(ByteString.valueOfUtf8(baseDn),
                SearchScope.BASE_OBJECT, DereferenceAliasesPolicy.NEVER, 0, 0, false,
                LDAPFilter.decode("(objectClass=*)"), Collections.emptySet());
        connection.handle(operation::set, request(1, searchRequest, controls)).subscribe(entries);
        return (SearchOperation) operation.get();
    }

    private Operation queueAbandon(TestSubscriber<Response> responses) throws IOException {
        final AtomicReference<Operation> operation = new AtomicReference<>();
        connection.handle(operation::set, request(2, new AbandonRequestProtocolOp(1))).subscribe(responses);
        return operation.get();
    }

    private void abandonSearch(boolean rejected) throws IOException {
        final TestSubscriber<Response> abandon = new TestSubscriber<>();
        if (rejected) {
            connection.handle(operation -> {
                throw new DirectoryException(ResultCode.BUSY, ResultCode.BUSY.getName());
            }, request(2, new AbandonRequestProtocolOp(1))).subscribe(abandon);
        } else {
            final Operation operation = queueAbandon(abandon);
            operation.run();
            operation.operationCompleted();
        }
        abandon.awaitDone(3, TimeUnit.SECONDS).assertResult();
    }

    private static LdapRequestEnvelope request(int messageId, ProtocolOp protocolOp) throws IOException {
        return request(messageId, protocolOp, Collections.emptyList());
    }

    private static LdapRequestEnvelope request(int messageId, ProtocolOp protocolOp, List<Control> controls)
            throws IOException {
        final ByteStringBuilder encoded = new ByteStringBuilder();
        new LDAPMessage(messageId, protocolOp, controls).write(ASN1.getWriter(encoded));
        return newRequestEnvelope(protocolOp.getType(), messageId, 3, null, ASN1.getReader(encoded.toByteString()));
    }

    private static void setNotifyAbandonedOperations(boolean notify) throws Exception {
        assertEquals(TestCaseUtils.applyModifications(false, "dn: cn=config", "changetype: modify",
                "replace: ds-cfg-notify-abandoned-operations", "ds-cfg-notify-abandoned-operations: " + notify), 0);
    }
}
