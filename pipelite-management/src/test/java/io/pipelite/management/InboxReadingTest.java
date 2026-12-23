/*
 * Copyright (C) 2023-2024 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.pipelite.management;

import io.pipelite.core.Pipelite;
import io.pipelite.core.context.ConfigurablePipeliteContext;
import io.pipelite.core.exchange.internal.DistributedIdentityGeneratorImpl;
import io.pipelite.core.flow.execution.inbox.SegmentedLogDurableInboxProvider;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.definition.SourceConcurrencyConfigurer;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serializable;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class InboxReadingTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @Before
    public void setup() {
        context.setDurableInboxProvider(new SegmentedLogDurableInboxProvider(folder.getRoot().toPath(),
            new DistributedIdentityGeneratorImpl()));
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("mark", (exchange, contribution) -> exchange.putHeader("marked", "yes"))
            .process("hold", (exchange, contribution) -> {
                reached.countDown();
                await(release);
            })
            .build());
    }

    @After
    public void tearDown() {
        release.countDown();
        context.stop();
    }

    @Test
    public void whatTheFlowIsNotDoneWithCanBeRead_theOldestFirst() {
        final ExecutionJournal journal =
            subject.recordExecutions(RecordingOptions.defaults().withExchangeSnapshots(true));
        context.start();
        final Instant before = Instant.now().minusMillis(1);
        supply("orders", "order-1");
        supply("orders", "order-2");
        supply("orders", "order-3");
        await(reached);

        final Inbox inbox = subject.findInbox("orders", 0, 10).orElseThrow();
        Assert.assertTrue(inbox.durable());
        Assert.assertEquals(3, inbox.entries().total());
        final InboxEntrySummary oldest = inbox.entries().items().get(0);
        Assert.assertFalse(oldest.arrivalTime().isBefore(before));
        Assert.assertFalse(oldest.arrivalTime().isAfter(Instant.now()));
        Assert.assertTrue(oldest.storedBytes() > 0);

        final InboxEntryDetail entry = subject.findInboxEntry("orders", oldest.id()).orElseThrow();
        Assert.assertEquals(oldest, entry.summary());
        Assert.assertEquals("java.lang.String", entry.payloadType());
        Assert.assertNotNull(entry.idempotencyKey());
        Assert.assertNull(entry.decodingError());
        // as it was accepted, without what the first step did to it
        Assert.assertFalse(entry.headers().containsKey("marked"));
        // the same exchange as the one that is running
        Assert.assertEquals(journal.runningExchanges().get(0).lineage().exchangeId(), entry.lineage().exchangeId());
        Assert.assertEquals("order-1",
            subject.findInboxEntryPayload("orders", oldest.id()).orElseThrow().text());

        final Page<InboxEntrySummary> second = subject.findInbox("orders", 1, 2).orElseThrow().entries();
        Assert.assertEquals(1, second.items().size());
        Assert.assertEquals("order-3",
            subject.findInboxEntryPayload("orders", second.items().get(0).id()).orElseThrow().text());
        Assert.assertEquals(List.of(), subject.findInbox("orders", Integer.MAX_VALUE, 1000).orElseThrow()
            .entries().items());

        release.countDown();
        awaitEmpty("orders");
        Assert.assertFalse(subject.findInboxEntry("orders", oldest.id()).isPresent());
        Assert.assertFalse(subject.findInboxEntryPayload("orders", oldest.id()).isPresent());
    }

    @Test
    public void aFlowWithoutADurableInboxIsToldApartFromAnEmptyOne() {
        context.registerFlowDefinition(Pipelite.defineFlow("volatile")
            .fromSource("queue://volatile", (SourceConcurrencyConfigurer c) -> c.durableInbox(false))
            .process("nothing", (exchange, contribution) -> { })
            .build());
        context.start();
        final int files = folder.getRoot().list().length;

        final Inbox none = subject.findInbox("volatile", 0, 10).orElseThrow();
        final Inbox empty = subject.findInbox("orders", 0, 10).orElseThrow();

        Assert.assertFalse(none.durable());
        Assert.assertEquals(0, none.entries().total());
        Assert.assertTrue(empty.durable());
        Assert.assertEquals(0, empty.entries().total());
        Assert.assertFalse(subject.findInboxEntry("volatile", "1a").isPresent());
        // reading a flow that keeps none has not made it one
        Assert.assertEquals(files, folder.getRoot().list().length);
    }

    @Test
    public void whatCannotBeReadIsRefused() {
        Assert.assertThrows(IllegalStateException.class, () -> subject.findInbox("orders", 0, 10));
        context.start();

        Assert.assertFalse(subject.findInbox("unknown", 0, 10).isPresent());
        Assert.assertFalse(subject.findInboxEntry("unknown", "1a").isPresent());
        Assert.assertThrows(IllegalArgumentException.class, () -> subject.findInbox("orders", -1, 10));
        Assert.assertThrows(IllegalArgumentException.class, () -> subject.findInbox("orders", 0, 0));
        Assert.assertThrows(IllegalArgumentException.class, () -> subject.findInbox("orders", 0, 1001));
    }

    @Test
    public void theMaskAppliesToTheEntries() {
        context.start();
        final Exchange exchange = context.createExchange("card 4111");
        exchange.putHeader("card", "4111");
        context.supplyExchange("queue://orders", exchange);
        await(reached);
        final String id = subject.findInbox("orders", 0, 10).orElseThrow().entries().items().get(0).id();

        subject.setExchangeMask(new ExchangeMask() {
            @Override
            public Object header(String name, Object value) {
                return "***";
            }

            @Override
            public String payload(RenderedPayload payload) {
                return payload.text().replace("4111", "****");
            }
        });

        final InboxEntryDetail entry = subject.findInboxEntry("orders", id).orElseThrow();
        Assert.assertEquals("***", entry.headers().get("card"));
        Assert.assertEquals("***", entry.idempotencyKey());
        Assert.assertEquals("card ****", subject.findInboxEntryPayload("orders", id).orElseThrow().text());
    }

    @Test
    public void anEntryWhoseExchangeCannotBeReadBackSaysWhy() {
        context.start();
        supply("orders", new Unreadable());
        await(reached);
        final String id = subject.findInbox("orders", 0, 10).orElseThrow().entries().items().get(0).id();

        final InboxEntryDetail entry = subject.findInboxEntry("orders", id).orElseThrow();

        Assert.assertTrue(entry.decodingError(), entry.decodingError().contains("cannot be read"));
        Assert.assertNull(entry.lineage());
        Assert.assertTrue(entry.headers().isEmpty());
        Assert.assertFalse(subject.findInboxEntryPayload("orders", id).orElseThrow().isShown());
    }

    @Test
    public void theInboxCanBeReadWhileTheFlowWorksThroughIt() {
        release.countDown();
        context.start();
        for (int i = 0; i < 200; i++) {
            supply("orders", "order-" + i);
        }

        Awaitility.await().atMost(10, TimeUnit.SECONDS).pollInterval(1, TimeUnit.MILLISECONDS).until(() -> {
            final Inbox inbox = subject.findInbox("orders", 0, 1000).orElseThrow();
            inbox.entries().items().stream().findFirst()
                .ifPresent(oldest -> subject.findInboxEntry("orders", oldest.id()));
            return inbox.entries().total() == 0;
        });
    }

    private void supply(String flow, Object payload) {
        context.supplyExchange("queue://" + flow, context.createExchange(payload));
    }

    private void awaitEmpty(String flow) {
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> subject.findInbox(flow, 0, 10).orElseThrow().entries().total() == 0);
    }

    private static void await(CountDownLatch latch) {
        try {
            Assert.assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    /** Written like any other object, and refusing to come back. */
    private static final class Unreadable implements Serializable {

        private void readObject(ObjectInputStream in) throws IOException {
            throw new IOException("this cannot be read");
        }

    }

}
