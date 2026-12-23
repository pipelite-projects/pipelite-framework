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

import io.pipelite.common.support.serialization.BaseEncoding;
import io.pipelite.core.Pipelite;
import io.pipelite.core.context.ConfigurablePipeliteContext;
import io.pipelite.core.flow.execution.deadletter.DeadLetterFilter;
import io.pipelite.core.flow.execution.deadletter.DeadLetteredExchange;
import io.pipelite.core.flow.execution.deadletter.FileDeadLetterQueueRepository;
import io.pipelite.dsl.Exchange;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Optional;

public class DeadLetterTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    private FileDeadLetterQueueRepository repository;

    @Before
    public void setup() {
        repository = new FileDeadLetterQueueRepository(folder.getRoot().toPath());
        context.setDeadLetterQueueRepository(repository);
        register("orders", "charge");
        register("invoices", "print");
    }

    @After
    public void tearDown() {
        context.stop();
    }

    @Test
    public void aFailedExchangeCanBeFoundAndRead() {
        context.start();
        final Instant before = Instant.now();
        final Exchange exchange = context.createExchange("order-1");
        exchange.putHeader("tenant", "acme");
        context.supplyExchange("queue://orders", exchange);
        awaitEntries(1);

        final DeadLetterSummary summary = subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).items().get(0);
        Assert.assertEquals("orders", summary.flowName());
        Assert.assertEquals("orders", summary.source());
        Assert.assertEquals("charge", summary.failedProcessor());
        Assert.assertEquals(IllegalStateException.class.getName(), summary.exceptionType());
        Assert.assertEquals("charge failed", summary.exceptionMessage());
        Assert.assertFalse(summary.creationTime().isBefore(before));

        final DeadLetter deadLetter = subject.findDeadLetter(summary.id()).orElseThrow();
        Assert.assertEquals(summary, deadLetter.summary());
        Assert.assertEquals("java.lang.String", deadLetter.payloadType());
        Assert.assertEquals(new RenderedPayload("java.lang.String", "text/plain", "order-1", null),
            subject.findDeadLetterPayload(summary.id()).orElseThrow());
        Assert.assertEquals("acme", deadLetter.headers().get("tenant"));
        Assert.assertNotNull(deadLetter.idempotencyKey());
        Assert.assertNotNull(deadLetter.lineage().executionId());
        Assert.assertEquals(deadLetter.lineage().executionId(), deadLetter.lineage().exchangeId());
        Assert.assertNull(deadLetter.lineage().parentExchangeId());
        Assert.assertTrue(deadLetter.stackTrace().contains("charge failed"));
        Assert.assertNull(deadLetter.decodingError());
    }

    @Test
    public void thePayloadIsRenderedOnlyWhenItIsAskedFor() {
        final AtomicInteger renderings = new AtomicInteger();
        PipeliteManagement.of(context).addPayloadRenderer(payload -> {
            renderings.incrementAndGet();
            return Optional.of(new PayloadText("text/csv", "order;1"));
        });
        context.start();
        context.supplyExchange("queue://orders", context.createExchange("order-1"));
        awaitEntries(1);
        final String id = subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).items().get(0).id();

        subject.findDeadLetter(id).orElseThrow();
        Assert.assertEquals(0, renderings.get());

        Assert.assertEquals("order;1", subject.findDeadLetterPayload(id).orElseThrow().text());
        Assert.assertEquals(1, renderings.get());
    }

    @Test
    public void theEntriesAreGivenAPageAtATime_andCanBeAskedByFlow() {
        context.start();
        context.supplyExchange("queue://orders", context.createExchange("order-1"));
        context.supplyExchange("queue://orders", context.createExchange("order-2"));
        context.supplyExchange("queue://invoices", context.createExchange("invoice-1"));
        awaitEntries(3);

        final Page<DeadLetterSummary> first = subject.findDeadLetters(DeadLetterFilter.any(), 0, 2);
        final Page<DeadLetterSummary> second = subject.findDeadLetters(DeadLetterFilter.any(), 1, 2);

        Assert.assertEquals(2, first.items().size());
        Assert.assertEquals(1, second.items().size());
        Assert.assertEquals(3, first.total());
        Assert.assertEquals(1, second.page());
        Assert.assertEquals(2, second.size());
        Assert.assertEquals(List.of(), subject.findDeadLetters(DeadLetterFilter.any(), Integer.MAX_VALUE, 1000).items());
        Assert.assertEquals(2, subject.findDeadLetters(DeadLetterFilter.ofFlow("orders"), 0, 10).total());
    }

    @Test
    public void aRemovedEntryIsGone() {
        context.start();
        context.supplyExchange("queue://orders", context.createExchange("order-1"));
        awaitEntries(1);
        final String id = subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).items().get(0).id();

        Assert.assertTrue(subject.removeDeadLetter(id));

        Assert.assertFalse(subject.findDeadLetter(id).isPresent());
        Assert.assertFalse(subject.findDeadLetterPayload(id).isPresent());
        Assert.assertEquals(0, subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).total());
        Assert.assertFalse(subject.removeDeadLetter(id));
    }

    @Test
    public void anEntryWhoseExchangeCannotBeReadBackIsStillGiven_andSaysWhy() {
        final DeadLetteredExchange entry = DeadLetteredExchange.createNow("1a", "orders");
        entry.setExceptionMessage("no credit");
        entry.setExchangeData(BaseEncoding.base64().encode("not a serialized exchange".getBytes()), "base64");
        repository.save(entry);

        final DeadLetter deadLetter = subject.findDeadLetter("1a").orElseThrow();

        Assert.assertEquals("no credit", deadLetter.summary().exceptionMessage());
        Assert.assertTrue(deadLetter.decodingError().contains("StreamCorruptedException"));
        Assert.assertNull(deadLetter.payloadType());
        final RenderedPayload payload = subject.findDeadLetterPayload("1a").orElseThrow();
        Assert.assertFalse(payload.isShown());
        Assert.assertEquals(deadLetter.decodingError(), payload.notShownReason());
        Assert.assertNull(deadLetter.lineage());
        Assert.assertTrue(deadLetter.headers().isEmpty());
    }

    @Test
    public void aRepositoryThatOnlyKeepsTheEntriesCannotBeRead() {
        context.setDeadLetterQueueRepository(entry -> { });

        Assert.assertFalse(subject.canReadDeadLetters());
        Assert.assertThrows(UnsupportedOperationException.class,
            () -> subject.findDeadLetters(DeadLetterFilter.any(), 0, 10));
        Assert.assertThrows(UnsupportedOperationException.class, () -> subject.findDeadLetter("1a"));
        Assert.assertThrows(UnsupportedOperationException.class, () -> subject.findDeadLetterPayload("1a"));
        Assert.assertThrows(UnsupportedOperationException.class, () -> subject.removeDeadLetter("1a"));
    }

    @Test
    public void aPageThatCannotBeIsRefused() {
        Assert.assertTrue(subject.canReadDeadLetters());
        Assert.assertThrows(IllegalArgumentException.class,
            () -> subject.findDeadLetters(DeadLetterFilter.any(), -1, 10));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> subject.findDeadLetters(DeadLetterFilter.any(), 0, 0));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> subject.findDeadLetters(DeadLetterFilter.any(), 0, 1001));
    }

    private void register(String name, String step) {
        context.registerFlowDefinition(Pipelite.defineFlow(name)
            .fromSource("queue://" + name)
            .process(step, (exchange, contribution) -> {
                throw new IllegalStateException(step + " failed");
            })
            .withErrorChannel(errors -> errors.toDLQ())
            .build());
    }

    private void awaitEntries(int number) {
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).total() == number);
    }

}
