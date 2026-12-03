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

import io.pipelite.core.context.ConfigurablePipeliteContext;
import io.pipelite.core.flow.aggregate.AggregateInMemoryRepository;
import io.pipelite.core.flow.execution.deadletter.DeadLetteredExchange;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.dsl.aggregate.AggregateHeaders;
import io.pipelite.dsl.aggregate.TimeoutAction;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Issue #163: the elements of a split put back together, and exchanges grouped in batches, end to end. */
public class PipeliteAggregateIntegrationTest {

    private ConfigurablePipeliteContext context;
    private final List<Object> released = Collections.synchronizedList(new ArrayList<>());
    private final List<DeadLetteredExchange> deadLetters = Collections.synchronizedList(new ArrayList<>());

    @Before
    public void setup() {
        context = (ConfigurablePipeliteContext) Pipelite.createContext();
        // hermetic: nothing on the disk of the machine that runs the tests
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
    public void givenASplitThenAnAggregate_thenOneExchangeGoesOnWithTheResultsInTheOrderOfTheCollection() {
        context.registerFlowDefinition(Pipelite.defineFlow("price-items")
            .fromSource("queue://items-in")
            .split("each-item")
            .process("price", (exchange, contribution) -> exchange.setOutputPayload(exchange.getInputPayloadAs(Integer.class) * 10))
            .aggregate("collect")
            .process("done", (exchange, contribution) -> released.add(exchange.getInputPayload()))
            .build());
        context.start();

        context.supplyExchange("queue://items-in", context.createExchange(List.of(1, 2, 3, 4)));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> !released.isEmpty());
        Assert.assertEquals(List.of(10, 20, 30, 40), released.get(0));
        Assert.assertEquals("exactly one exchange goes on", 1, released.size());
    }

    @Test
    public void givenAnEmptyCollection_thenTheAggregateContinuesWithAnEmptyList() {
        context.registerFlowDefinition(Pipelite.defineFlow("nothing-to-price")
            .fromSource("queue://empty-in")
            .split("each-item")
            .aggregate("collect")
            .process("done", (exchange, contribution) -> released.add(exchange.getInputPayload()))
            .build());
        context.start();

        context.supplyExchange("queue://empty-in", context.createExchange(List.of()));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> !released.isEmpty());
        Assert.assertEquals(List.of(), released.get(0));
    }

    @Test
    public void givenAnElementThatFailsOnceAndIsRetried_thenTheGroupWaitsForItAndTheListIsInOrder() {
        final AtomicInteger attemptsOfSecond = new AtomicInteger();
        context.registerFlowDefinition(Pipelite.defineFlow("retry-one")
            .fromSource("queue://retry-in")
            .split("each-item")
            .process("price", (exchange, contribution) -> {
                final int value = exchange.getInputPayloadAs(Integer.class);
                if (value == 2 && attemptsOfSecond.incrementAndGet() == 1) {
                    throw new RuntimeException("simulated failure of the element");
                }
                exchange.setOutputPayload(value * 10);
            })
            .aggregate("collect")
            .process("done", (exchange, contribution) -> released.add(exchange.getInputPayload()))
            .withRetry(retry -> retry.onErrorChannel(err -> err.toDLQ()))
            .build());
        context.start();

        context.supplyExchange("queue://retry-in", context.createExchange(List.of(1, 2, 3)));

        Awaitility.await().atMost(15, TimeUnit.SECONDS).until(() -> !released.isEmpty());
        Assert.assertEquals("the retried element is in its place, however late it arrived", List.of(10, 20, 30), released.get(0));
        Assert.assertEquals(1, released.size());
        Assert.assertEquals(2, attemptsOfSecond.get());
        Assert.assertTrue(deadLetters.isEmpty());
    }

    @Test
    public void givenABatchOfThreeAcrossTwoGroups_thenEachGroupGoesOnInABlock() {
        context.registerFlowDefinition(Pipelite.defineFlow("batch-by-tenant")
            .fromSource("queue://batch-in")
            .aggregate("batch", a -> a
                .correlateBy(c -> c.headerName("tenant"))
                .expect(2)
                .timeout(Duration.ofMinutes(5)).onTimeout(TimeoutAction.DEAD_LETTER))
            .process("done", (exchange, contribution) -> released.add(exchange.getInputPayload()))
            .build());
        context.start();

        for (String[] message : new String[][]{{"acme", "a1"}, {"globex", "g1"}, {"acme", "a2"}, {"globex", "g2"}}) {
            final var exchange = context.createExchange(message[1]);
            exchange.putHeader("tenant", message[0]);
            context.supplyExchange("queue://batch-in", exchange);
        }

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> released.size() == 2);
        Assert.assertTrue(released.contains(List.of("a1", "a2")));
        Assert.assertTrue(released.contains(List.of("g1", "g2")));
    }

    @Test
    public void givenAGroupThatNeverFillsAndTheTimeoutReleases_thenWhatArrivedGoesOnFlaggedAsIncomplete() {
        final List<Object> flags = Collections.synchronizedList(new ArrayList<>());
        context.registerFlowDefinition(Pipelite.defineFlow("flush-by-time")
            .fromSource("queue://flush-in")
            .aggregate("batch", a -> a.expect(100).timeout(Duration.ofMillis(500)).onTimeout(TimeoutAction.RELEASE))
            .process("done", (exchange, contribution) -> {
                released.add(exchange.getInputPayload());
                flags.add(exchange.tryGetHeaderAs(AggregateHeaders.INCOMPLETE, Boolean.class).orElse(false));
            })
            .build());
        context.start();

        context.supplyExchange("queue://flush-in", context.createExchange("a"));
        context.supplyExchange("queue://flush-in", context.createExchange("b"));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> !released.isEmpty());
        Assert.assertEquals(List.of("a", "b"), released.get(0));
        Assert.assertEquals(List.of(true), flags);
    }

    @Test
    public void givenAGroupThatNeverFillsAndTheTimeoutDeadLetters_thenItsExchangesGoToTheDeadLetterQueue() {
        context.registerFlowDefinition(Pipelite.defineFlow("give-up")
            .fromSource("queue://give-up-in")
            .aggregate("batch", a -> a.expect(5).timeout(Duration.ofMillis(500)).onTimeout(TimeoutAction.DEAD_LETTER))
            .process("done", (exchange, contribution) -> released.add(exchange.getInputPayload()))
            .build());
        context.start();

        context.supplyExchange("queue://give-up-in", context.createExchange("a"));
        context.supplyExchange("queue://give-up-in", context.createExchange("b"));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> deadLetters.size() == 2);
        Assert.assertTrue(released.isEmpty());
        Assert.assertTrue(deadLetters.get(0).getExceptionType().endsWith("AggregateTimeoutException"));
    }

    @Test
    public void givenAnAggregateWithNoSplitBeforeIt_thenTheShortFormIsRefusedWhenTheFlowIsDefined() {
        final IllegalStateException exception = Assert.assertThrows(IllegalStateException.class, () ->
            Pipelite.defineFlow("no-split").fromSource("queue://no-split-in").aggregate("collect"));

        Assert.assertTrue(exception.getMessage(), exception.getMessage().contains("no split before it"));
    }

    @Test
    public void givenTwoSplitsAndTwoAggregates_thenEachClosesTheNearestOne() {
        context.registerFlowDefinition(Pipelite.defineFlow("nested")
            .fromSource("queue://nested-in")
            .split("outer")
            .split("inner")
            .aggregate("inner-collect")
            .aggregate("outer-collect")
            .process("done", (exchange, contribution) -> released.add(exchange.getInputPayload()))
            .build());
        context.start();

        context.supplyExchange("queue://nested-in", context.createExchange(List.of(List.of(1, 2), List.of(3))));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> !released.isEmpty());
        Assert.assertEquals(List.of(List.of(1, 2), List.of(3)), released.get(0));
    }
}
