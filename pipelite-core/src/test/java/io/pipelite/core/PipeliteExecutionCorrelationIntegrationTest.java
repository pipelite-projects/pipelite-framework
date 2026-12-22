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
package io.pipelite.core;

import io.pipelite.common.support.serialization.BaseEncoding;
import io.pipelite.common.support.serialization.ByteArrayToObjectConverter;
import io.pipelite.common.support.serialization.ObjectToByteArrayConverter;
import io.pipelite.core.context.impl.DefaultExchangeFactory;
import io.pipelite.core.context.impl.DefaultMessageFactory;
import io.pipelite.core.context.impl.DefaultPipeliteContext;
import io.pipelite.core.exchange.internal.DistributedIdentityGeneratorImpl;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.Lineage;
import io.pipelite.core.flow.aggregate.AggregateInMemoryRepository;
import io.pipelite.core.flow.execution.deadletter.DeadLetteredExchange;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.core.flow.execution.inbox.SegmentedLogDurableInboxProvider;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.aggregate.TimeoutAction;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.MDC;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/** Issue #194: the exchanges that are part of the same piece of work can be told apart from the others, end to end. */
public class PipeliteExecutionCorrelationIntegrationTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private DefaultPipeliteContext context;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private final List<DeadLetteredExchange> deadLetters = new CopyOnWriteArrayList<>();

    private record Seen(String step, Object payload, String logged, Lineage lineage) {
    }

    @Before
    public void setup() {
        context = new DefaultPipeliteContext();
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        context.setAggregateRepository(new AggregateInMemoryRepository());
        context.setAggregateScanPeriod(Duration.ofMillis(100));
        context.setDeadLetterQueueRepository(deadLetters::add);
    }

    @After
    public void tearDown() {
        context.stop();
    }

    @Test
    public void anExchangeFromTheApplicationBeginsAnExecution_andIsOneExchangeInEveryStep() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("read", (exchange, contribution) -> see("read", exchange))
            .process("charge", (exchange, contribution) -> see("charge", exchange))
            .build());
        context.start();

        supply("queue://orders", "order-1");
        await(2);

        final Lineage read = only("read").lineage();
        Assert.assertNotNull(read.executionId());
        Assert.assertEquals(read.executionId(), read.exchangeId());
        Assert.assertNull(read.parentExchangeId());
        Assert.assertEquals(read, only("charge").lineage());
        Assert.assertEquals("the logs name the same exchange", read.exchangeId(), only("charge").logged());
    }

    @Test
    public void eachFlowHasAnExchangeOfItsOwn_childOfTheOneThatSentIt() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("read", (exchange, contribution) -> see("read", exchange))
            .wireTap("audit", "queue://audit")
            .process("after-tap", (exchange, contribution) -> see("after-tap", exchange))
            .toSink("queue://billing")
            .build());
        register("audit");
        register("billing");
        context.start();

        supply("queue://orders", "order-1");
        await(4);

        final Lineage sender = only("read").lineage();
        Assert.assertEquals("the sender keeps its ids", sender, only("after-tap").lineage());
        for (String flow : List.of("audit", "billing")) {
            final Lineage received = only(flow).lineage();
            Assert.assertEquals(flow, sender.executionId(), received.executionId());
            Assert.assertEquals(flow, sender.exchangeId(), received.parentExchangeId());
            Assert.assertNotEquals(flow, sender.exchangeId(), received.exchangeId());
            Assert.assertEquals(flow, received.exchangeId(), only(flow).logged());
        }
        Assert.assertNotEquals(only("audit").lineage().exchangeId(), only("billing").lineage().exchangeId());
    }

    @Test
    public void aFlowWithNoStepHandsOverToANewExchangeToo() {
        context.registerFlowDefinition(Pipelite.defineFlow("relay")
            .fromSource("queue://relay-in")
            .toSink("queue://billing")
            .build());
        register("billing");
        context.start();

        final Exchange supplied = context.createExchange("order-1");
        context.supplyExchange("queue://relay-in", supplied);
        await(1);

        final Lineage received = only("billing").lineage();
        final String relayed = Lineage.of((ExchangeImpl) supplied).exchangeId();
        Assert.assertEquals(relayed, received.executionId());
        Assert.assertEquals(relayed, received.parentExchangeId());
        Assert.assertNotEquals(relayed, received.exchangeId());
    }

    @Test
    public void theElementsOfASplitAreChildrenOfTheExchangeThatWasSplit_andWhatIsAggregatedComesFromThem() {
        context.registerFlowDefinition(Pipelite.defineFlow("price-items")
            .fromSource("queue://items")
            .process("read", (exchange, contribution) -> see("read", exchange))
            .split("each-item")
            .process("price", (exchange, contribution) -> see("price", exchange))
            .aggregate("collect")
            .process("done", (exchange, contribution) -> see("done", exchange))
            .build());
        context.start();

        supply("queue://items", List.of(1, 2, 3));
        await(5);

        final Lineage read = only("read").lineage();
        final List<Lineage> elements = lineages("price");
        Assert.assertEquals(3, ids(elements).size());
        for (Lineage element : elements) {
            Assert.assertEquals(read.executionId(), element.executionId());
            Assert.assertEquals(read.exchangeId(), element.parentExchangeId());
        }

        final Lineage released = only("done").lineage();
        Assert.assertEquals(read.executionId(), released.executionId());
        Assert.assertFalse(ids(elements).contains(released.exchangeId()));
        Assert.assertEquals(elements.get(0).exchangeId(), released.parentExchangeId());
        Assert.assertEquals(List.of(elements.get(1).exchangeId(), elements.get(2).exchangeId()),
            released.relatedParentExchangeIds());
        Assert.assertEquals(List.of(), released.relatedExecutionIds());
    }

    @Test
    public void anEmptySplitGoesOnAsAChildOfTheExchangeThatWasSplit() {
        context.registerFlowDefinition(Pipelite.defineFlow("price-items")
            .fromSource("queue://items")
            .process("read", (exchange, contribution) -> see("read", exchange))
            .split("each-item")
            .aggregate("collect")
            .process("done", (exchange, contribution) -> see("done", exchange))
            .build());
        context.start();

        supply("queue://items", List.of());
        await(2);

        final Lineage read = only("read").lineage();
        Assert.assertEquals(read.executionId(), only("done").lineage().executionId());
        Assert.assertEquals(read.exchangeId(), only("done").lineage().parentExchangeId());
    }

    @Test
    public void anAggregateThatJoinsExecutionsKeepsTheFirst_andNamesTheOthers() {
        context.registerFlowDefinition(Pipelite.defineFlow("batch")
            .fromSource("queue://batch")
            .process("read", (exchange, contribution) -> see("read", exchange))
            .aggregate("pair", a -> a.expect(2).timeout(Duration.ofMinutes(5)).onTimeout(TimeoutAction.DEAD_LETTER))
            .process("done", (exchange, contribution) -> see("done", exchange))
            .build());
        context.start();

        supply("queue://batch", "first");
        await(1);
        supply("queue://batch", "second");
        await(3);

        final Lineage first = lineages("read").get(0);
        final Lineage second = lineages("read").get(1);
        final Lineage released = only("done").lineage();
        Assert.assertNotEquals(first.executionId(), second.executionId());
        Assert.assertEquals(first.executionId(), released.executionId());
        Assert.assertEquals(List.of(second.executionId()), released.relatedExecutionIds());
        Assert.assertEquals(first.exchangeId(), released.parentExchangeId());
        Assert.assertEquals(List.of(second.exchangeId()), released.relatedParentExchangeIds());
    }

    @Test
    public void whatAnAggregateSendsToTheDeadLetterQueueKeepsItsIds() {
        context.registerFlowDefinition(Pipelite.defineFlow("batch")
            .fromSource("queue://batch")
            .process("read", (exchange, contribution) -> see("read", exchange))
            .aggregate("pair", a -> a.expect(2).timeout(Duration.ofMillis(200)).onTimeout(TimeoutAction.DEAD_LETTER))
            .build());
        context.start();

        supply("queue://batch", "alone");
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> !deadLetters.isEmpty());

        Assert.assertEquals(only("read").lineage(), Lineage.of(decode(deadLetters.get(0))));
    }

    @Test
    public void aRetryIsTheSameExchange() {
        final AtomicInteger attempts = new AtomicInteger();
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> {
                see("charge", exchange);
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("simulated failure");
                }
            })
            .process("done", (exchange, contribution) -> see("done", exchange))
            .withRetry(retry -> retry.onErrorChannel(err -> err.toDLQ()))
            .build());
        context.start();

        supply("queue://orders", "order-1");
        await(3);

        final List<Lineage> charges = lineages("charge");
        Assert.assertEquals(charges.get(0), charges.get(1));
        Assert.assertEquals(charges.get(0), only("done").lineage());
        Assert.assertEquals(charges.get(0).exchangeId(), only("done").logged());
    }

    @Test
    public void whatResumesAfterABarrierIsTheSameExchange() {
        context.registerFlowDefinition(Pipelite.defineFlow("ship-order")
            .fromSource("queue://orders")
            .process("read", (exchange, contribution) -> see("read", exchange))
            .barrier("payment", b -> b
                .await("queue://payments", c -> c.headerName("order-id"))
                .timeout(Duration.ofMinutes(5)))
            .process("ship", (exchange, contribution) -> see("ship", exchange))
            .build());
        register("payments");
        context.start();

        supplyOfOrder("queue://orders", "order-1", "1");
        await(1);
        supplyOfOrder("queue://payments", "payment-1", "1");
        await(3);

        Assert.assertEquals(only("read").lineage(), only("ship").lineage());
    }

    @Test
    public void aDeadLetterChannelGetsAChildOfTheFailedExchange() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> {
                see("charge", exchange);
                throw new IllegalStateException("simulated failure");
            })
            .withErrorChannel(errors -> errors.toChannel("queue://failed-orders"))
            .build());
        register("failed-orders");
        context.start();

        supply("queue://orders", "order-1");
        await(2);

        final Lineage failed = only("charge").lineage();
        final Lineage received = only("failed-orders").lineage();
        Assert.assertEquals(failed.executionId(), received.executionId());
        Assert.assertEquals(failed.exchangeId(), received.parentExchangeId());
        Assert.assertNotEquals(failed.exchangeId(), received.exchangeId());
    }

    @Test
    public void aDeadLetterGivenToTheFlowAgainGoesOnWithTheSameExecution() {
        final AtomicInteger attempts = new AtomicInteger();
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> {
                see("charge", exchange);
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("simulated failure");
                }
            })
            .withErrorChannel(errors -> errors.toDLQ())
            .build());
        context.start();

        supply("queue://orders", "order-1");
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> !deadLetters.isEmpty());
        context.supplyExchange("queue://orders", decode(deadLetters.get(0)));
        await(2);

        final Lineage failed = lineages("charge").get(0);
        final Lineage again = lineages("charge").get(1);
        Assert.assertEquals(failed, Lineage.of(decode(deadLetters.get(0))));
        Assert.assertEquals(failed.executionId(), again.executionId());
        Assert.assertEquals(failed.exchangeId(), again.parentExchangeId());
        Assert.assertNotEquals(failed.exchangeId(), again.exchangeId());
    }

    @Test
    public void whatTheInboxGivesBackAfterARestartIsTheSameExchange() throws IOException {
        final Path inbox = folder.newFolder("inbox").toPath();
        final var identity = new DistributedIdentityGeneratorImpl();
        final var leftBehind = new SegmentedLogDurableInboxProvider(inbox, identity).forFlow("orders");
        final var factory = new DefaultExchangeFactory(new DefaultMessageFactory(identity));
        // received and not finished when the process stopped: one with its ids, one written before there were any
        final ExchangeImpl received = factory.createExchange("received");
        new Lineage("execution-1", "exchange-1", "parent-1", List.of(), List.of()).applyTo(received);
        leftBehind.enqueue(new ObjectToByteArrayConverter().convert(received), Map.of());
        final ExchangeImpl older = factory.createExchange("older");
        leftBehind.enqueue(new ObjectToByteArrayConverter().convert(older), Map.of());

        context.setDurableInboxProvider(new SegmentedLogDurableInboxProvider(inbox, identity));
        register("orders");
        context.start();
        await(2);

        final Map<Object, Lineage> recovered = seen.stream().collect(Collectors.toMap(Seen::payload, Seen::lineage));
        Assert.assertEquals(Lineage.of(received), recovered.get("received"));
        Assert.assertEquals(older.getInput().getId(), recovered.get("older").executionId());
        Assert.assertEquals(older.getInput().getId(), recovered.get("older").exchangeId());
    }

    private void register(String flow) {
        context.registerFlowDefinition(Pipelite.defineFlow(flow)
            .fromSource("queue://" + flow)
            .process("see", (exchange, contribution) -> see(flow, exchange))
            .build());
    }

    private void supply(String url, Object payload) {
        context.supplyExchange(url, context.createExchange(payload));
    }

    private void supplyOfOrder(String url, String payload, String orderId) {
        final Exchange exchange = context.createExchange(payload);
        exchange.putHeader("order-id", orderId);
        context.supplyExchange(url, exchange);
    }

    private void see(String step, Exchange exchange) {
        seen.add(new Seen(step, exchange.getInputPayload(), MDC.get("pipelite.exchangeId"),
            Lineage.of((ExchangeImpl) exchange)));
    }

    private void await(int number) {
        Awaitility.await().atMost(15, TimeUnit.SECONDS).until(() -> seen.size() >= number);
    }

    private Seen only(String step) {
        final List<Seen> found = seen.stream().filter(entry -> entry.step().equals(step)).toList();
        Assert.assertEquals(step + " in " + seen, 1, found.size());
        return found.get(0);
    }

    private List<Lineage> lineages(String step) {
        return seen.stream().filter(entry -> entry.step().equals(step)).map(Seen::lineage).toList();
    }

    private static Set<String> ids(List<Lineage> lineages) {
        return lineages.stream().map(Lineage::exchangeId).collect(Collectors.toSet());
    }

    private static ExchangeImpl decode(DeadLetteredExchange entry) {
        return new ByteArrayToObjectConverter().convert(BaseEncoding.base64().decode(entry.getExchangeData()), ExchangeImpl.class);
    }

}
