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
import io.pipelite.core.flow.execution.deadletter.DeadLetterFilter;
import io.pipelite.core.flow.execution.deadletter.FileDeadLetterQueueRepository;
import io.pipelite.core.flow.execution.inbox.SegmentedLogDurableInboxProvider;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.definition.SourceConcurrencyConfigurer;
import io.pipelite.dsl.definition.SourceConfigurer;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

public class ExchangeSubmissionTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    private final List<String> seen = new CopyOnWriteArrayList<>();

    @Before
    public void setup() throws Exception {
        context.setDeadLetterQueueRepository(new FileDeadLetterQueueRepository(folder.newFolder("dlq").toPath()));
        context.setDurableInboxProvider(new SegmentedLogDurableInboxProvider(folder.newFolder("inbox").toPath(),
            new DistributedIdentityGeneratorImpl()));
    }

    @After
    public void tearDown() {
        context.stop();
    }

    @Test
    public void theFlowReceivesThePayloadAndTheHeaders_andTheIdsAreReturned() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) ->
                seen.add(exchange.getInputPayload() + " " + exchange.expectHeader("tenant")))
            .build());
        final ExecutionJournal journal = subject.recordExecutions(RecordingOptions.defaults());
        context.start();
        final Exchange order = order("order-1");

        final ExchangeLineage first = subject.submitExchange("orders", order);
        final ExchangeLineage second = subject.submitExchange("orders", order);

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> journal.eventsAfter(0, 10).events().size() == 4);
        Assert.assertEquals(List.of("order-1 acme", "order-1 acme"), seen);
        Assert.assertEquals(first, journal.eventsAfter(0, 10).events().get(0).lineage());
        Assert.assertNotNull(first.executionId());
        Assert.assertNotEquals(first.executionId(), second.executionId());
    }

    @Test
    public void aFlowThatPollsReceivesItAtItsNextPoll() {
        context.registerFlowDefinition(Pipelite.defineFlow("ticks")
            .fromSource("time://ticks?period=50&timeUnit=MILLISECONDS")
            .process("look", (exchange, contribution) -> {
                if ("order-1".equals(exchange.getInputPayload())) {
                    seen.add(exchange.expectHeader("tenant"));
                }
            })
            .build());
        context.start();

        subject.submitExchange("ticks", order("order-1"));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> !seen.isEmpty());
        Assert.assertEquals(List.of("acme"), seen);
    }

    @Test
    public void theIdempotencyKeyAndTheErrorHandlingAreThoseOfTheFlow() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders", (SourceConfigurer c) -> c.idempotencyKey(k -> k.headerName("tenant")))
            .process("charge", (exchange, contribution) -> {
                seen.add(exchange.getIdempotencyKey());
                throw new IllegalStateException("no credit");
            })
            .withErrorChannel(errors -> errors.toDLQ())
            .build());
        context.start();

        final ExchangeLineage submitted = subject.submitExchange("orders", order("order-1"));

        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).total() == 1);
        Assert.assertEquals(List.of("acme"), seen);
        final String id = subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).items().get(0).id();
        Assert.assertEquals(submitted, subject.findDeadLetter(id).orElseThrow().lineage());
    }

    @Test
    public void anOrderedFlowTakesItInItsTurn() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders", (SourceConcurrencyConfigurer c) -> c
                .concurrency(4)
                .orderedBy(k -> k.headerName("tenant")))
            .process("charge", (exchange, contribution) -> seen.add(exchange.getInputPayloadAs(String.class)))
            .build());
        context.start();

        for (int i = 0; i < 20; i++) {
            subject.submitExchange("orders", order("order-" + i));
        }

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> seen.size() == 20);
        for (int i = 0; i < 20; i++) {
            Assert.assertEquals("order-" + i, seen.get(i));
        }
    }

    @Test
    public void whatCannotBeSubmittedIsRefused() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> seen.add("charge"))
            .build());
        Assert.assertThrows(IllegalStateException.class,
            () -> subject.submitExchange("orders", order("order-1")));
        context.start();

        Assert.assertThrows(IllegalArgumentException.class,
            () -> subject.submitExchange("invoices", order("order-1")));
        // what the durable inbox cannot write does not enter the flow, and the caller is told
        Assert.assertThrows(RuntimeException.class,
            () -> subject.submitExchange("orders", context.createExchange(new Object())));
        Assert.assertEquals(List.of(), seen);
    }

    private Exchange order(String payload) {
        final Exchange exchange = context.createExchange(payload);
        exchange.putHeader("tenant", "acme");
        return exchange;
    }

}
