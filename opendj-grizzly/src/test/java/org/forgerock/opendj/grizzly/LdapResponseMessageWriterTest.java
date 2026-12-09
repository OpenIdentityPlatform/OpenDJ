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
package org.forgerock.opendj.grizzly;

import static org.forgerock.opendj.io.LDAP.OP_TYPE_BIND_RESPONSE;
import static org.forgerock.opendj.io.LDAP.OP_TYPE_INTERMEDIATE_RESPONSE;
import static org.forgerock.opendj.ldap.responses.Responses.newBindResult;
import static org.forgerock.opendj.ldap.responses.Responses.newGenericIntermediateResponse;
import static org.forgerock.opendj.ldap.spi.LdapMessages.newResponseMessage;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.nio.channels.ClosedChannelException;

import com.forgerock.reactive.Completable;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.spi.LdapMessages.LdapResponseMessage;
import org.forgerock.testng.ForgeRockTestCase;
import org.glassfish.grizzly.Connection;
import org.mockito.InOrder;
import org.reactivestreams.Subscription;
import org.testng.annotations.Test;

/** Tests how the response writer handles a failed response stream. */
@Test(groups = { "precommit" })
public class LdapResponseMessageWriterTest extends ForgeRockTestCase {
    @Test
    public void abortsTransportOnClosedChannelError() {
        final Connection<?> connection = mock(Connection.class);
        final Completable.Subscriber downstream = mock(Completable.Subscriber.class);
        final LdapResponseMessageWriter writer = new LdapResponseMessageWriter(connection, downstream, null);
        final ClosedChannelException failure = new ClosedChannelException();
        writer.onSubscribe(mock(Subscription.class));

        writer.onError(failure);

        final InOrder events = inOrder(downstream, connection);
        events.verify(downstream).onError(failure);
        events.verify(connection).terminateSilently();
    }

    @Test
    public void signalsBindHandoffOnlyAtTheFinalWrite() {
        final Connection<?> connection = mock(Connection.class);
        final Completable.Subscriber downstream = mock(Completable.Subscriber.class);
        final Runnable handoff = mock(Runnable.class);
        final LdapResponseMessageWriter writer = new LdapResponseMessageWriter(connection, downstream, handoff);
        final LdapResponseMessage intermediate = newResponseMessage(OP_TYPE_INTERMEDIATE_RESPONSE, 1,
                newGenericIntermediateResponse());
        final LdapResponseMessage result = newResponseMessage(OP_TYPE_BIND_RESPONSE, 1,
                newBindResult(ResultCode.SUCCESS));

        writer.onNext(intermediate);
        verify(handoff, never()).run();
        writer.onNext(result);

        final InOrder events = inOrder(connection, handoff);
        events.verify(connection).write(intermediate, writer);
        events.verify(handoff).run();
        events.verify(connection).write(result, writer);
    }
}
