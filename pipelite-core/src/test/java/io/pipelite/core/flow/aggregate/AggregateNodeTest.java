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
package io.pipelite.core.flow.aggregate;

import io.pipelite.common.support.serialization.Base64ObjectSerializer;
import io.pipelite.core.context.impl.DefaultExchangeFactory;
import io.pipelite.core.context.impl.DefaultMessageFactory;
import io.pipelite.core.context.internal.IOKeys;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.definition.builder.aggregate.AggregateSpec;
import io.pipelite.core.definition.builder.aggregate.AggregateSpecBuilder;
import io.pipelite.core.exchange.internal.DistributedIdentityGeneratorImpl;
import io.pipelite.core.exchange.internal.ExchangeFactory;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.flow.execution.deadletter.DeadLetteredExchange;
import io.pipelite.core.flow.execution.deadletter.DeadLetteredExchangeFactory;
import io.pipelite.core.flow.internal.AbstractFlowNode;
import io.pipelite.dsl.aggregate.AggregateHeaders;
import io.pipelite.dsl.aggregate.AggregateOperations;
import io.pipelite.dsl.aggregate.Release;
import io.pipelite.dsl.aggregate.TimeoutAction;
import io.pipelite.dsl.split.SplitHeaders;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The groups of an aggregate: how they fill, how they are released, and what becomes of the exchanges that miss them (issue #163). */
public class AggregateNodeTest {

    private static final Instant START = Instant.parse("2026-11-13T10:00:00Z");

    /** What comes after the aggregate: records what is released. */
    private static class Recording extends AbstractFlowNode {
        final List<ExchangeImpl> received = new ArrayList<>();

        @Override
        public void process(ExchangeImpl exchange) {
            received.add(exchange);
        }
    }

    private ExchangeFactory exchangeFactory;
    private AggregateInMemoryRepository repository;
    private InternalPipeliteContext context;
    private final List<DeadLetteredExchange> deadLetters = new ArrayList<>();
    private final AtomicReference<Instant> clock = new AtomicReference<>(START);
    private final Recording after = new Recording();
    private final List<Throwable> handled = new ArrayList<>();

    @Before
    public void setup() {
        final DistributedIdentityGeneratorImpl identity = new DistributedIdentityGeneratorImpl();
        exchangeFactory = new DefaultExchangeFactory(new DefaultMessageFactory(identity));
        repository = new AggregateInMemoryRepository();
        context = Mockito.mock(InternalPipeliteContext.class);
        Mockito.when(context.getExchangeFactory()).thenReturn(exchangeFactory);
        Mockito.when(context.getAggregateRepository()).thenReturn(repository);
        Mockito.when(context.getAggregateDefaultTimeout()).thenReturn(Duration.ofHours(1));
        Mockito.when(context.getDeadLetterQueueRepository()).thenReturn(deadLetters::add);
        Mockito.when(context.getDeadLetterQueueEntryFactory()).thenReturn(new DeadLetteredExchangeFactory(identity, new Base64ObjectSerializer()));
    }

    private AggregateNode node(AggregateSpec spec) {
        final AggregateNode node = new AggregateNode(spec, clock::get);
        node.setFlowName("test-flow");
        node.setProcessorName("collect");
        node.setSourceEndpointResource("in");
        node.setPipeliteContext(context);
        node.setNext(after);
        node.setExceptionHandler((exception, exchange) -> handled.add(exception));
        return node;
    }

    private static AggregateSpec batchOf(int size) {
        return spec(a -> a.expect(size).timeout(Duration.ofMinutes(10)).onTimeout(TimeoutAction.DEAD_LETTER));
    }

    private static AggregateSpec spec(Function<AggregateOperations, AggregateOperations> configure) {
        final AggregateSpecBuilder builder = new AggregateSpecBuilder();
        configure.apply(builder);
        return builder.build();
    }

    private ExchangeImpl exchange(String key, Object payload) {
        final ExchangeImpl exchange = exchangeFactory.createExchange(payload);
        exchange.setProperty(IOKeys.IDEMPOTENCY_KEY_PROPERTY_NAME, key);
        return exchange;
    }

    private static Object payloadOf(ExchangeImpl released) {
        return released.getInputPayloadAs(Object.class);
    }

    @Test
    public void givenABatchOfThree_thenTheFirstTwoWaitAndTheThirdReleasesOneExchangeWithTheListInArrivalOrder() {
        final AggregateNode subject = node(batchOf(3));

        subject.process(exchange("a", "one"));
        subject.process(exchange("b", "two"));
        assertTrue("nothing goes on until the group is complete", after.received.isEmpty());
        subject.process(exchange("c", "three"));

        assertEquals(1, after.received.size());
        final ExchangeImpl released = after.received.get(0);
        assertEquals(List.of("one", "two", "three"), payloadOf(released));
        assertEquals(Integer.valueOf(3), released.tryGetHeaderAs(AggregateHeaders.SIZE, Integer.class).orElseThrow());
        assertEquals(Integer.valueOf(3), released.tryGetHeaderAs(AggregateHeaders.EXPECTED, Integer.class).orElseThrow());
        assertFalse(released.hasHeader(AggregateHeaders.INCOMPLETE));
    }

    @Test
    public void givenTwoKeys_thenEachGroupFillsOnItsOwn() {
        final AggregateNode subject = node(spec(a -> a
            .correlateBy(c -> c.headerName("order-id")).expect(2)
            .timeout(Duration.ofMinutes(10)).onTimeout(TimeoutAction.DEAD_LETTER)));

        final ExchangeImpl a1 = exchange("a1", "a1"); a1.putHeader("order-id", "A");
        final ExchangeImpl b1 = exchange("b1", "b1"); b1.putHeader("order-id", "B");
        final ExchangeImpl a2 = exchange("a2", "a2"); a2.putHeader("order-id", "A");
        subject.process(a1);
        subject.process(b1);
        assertTrue(after.received.isEmpty());
        subject.process(a2);

        assertEquals(1, after.received.size());
        assertEquals(List.of("a1", "a2"), payloadOf(after.received.get(0)));
    }

    @Test
    public void givenAnExchangeReplayedAfterACrash_thenItCountsOnce() {
        final AggregateNode subject = node(batchOf(2));

        subject.process(exchange("a", "one"));
        subject.process(exchange("a", "one"));
        assertTrue("the same work twice is one contribution", after.received.isEmpty());
        subject.process(exchange("b", "two"));

        assertEquals(List.of("one", "two"), payloadOf(after.received.get(0)));
    }

    @Test
    public void givenTheNumberInAHeader_thenTheGroupIsCompleteWhenThatManyHaveArrived() {
        final AggregateNode subject = node(spec(a -> a.expectFromHeader("size")
            .timeout(Duration.ofMinutes(10)).onTimeout(TimeoutAction.DEAD_LETTER)));

        for (int i = 0; i < 3; i++) {
            final ExchangeImpl e = exchange("k" + i, "p" + i);
            e.putHeader("size", 3);
            subject.process(e);
        }

        assertEquals(1, after.received.size());
        assertEquals(List.of("p0", "p1", "p2"), payloadOf(after.received.get(0)));
    }

    @Test
    public void givenTheHeaderWithTheNumberIsMissing_thenTheFailureIsHandledForThatExchange() {
        final AggregateNode subject = node(spec(a -> a.expectFromHeader("size")
            .timeout(Duration.ofMinutes(10)).onTimeout(TimeoutAction.DEAD_LETTER)));

        subject.process(exchange("k", "p"));

        assertEquals(1, handled.size());
        assertTrue(handled.get(0).getMessage(), handled.get(0).getMessage().contains("'size'"));
        assertTrue(after.received.isEmpty());
    }

    @Test
    public void givenTheElementsOfASplitArriveOutOfOrder_thenTheListIsInTheOrderOfTheCollection() {
        final AggregateNode subject = node(AggregateSpecBuilder.closingASplit());

        for (int index : new int[]{0, 2, 1}) {
            final ExchangeImpl element = exchange("k-" + index, "element-" + index);
            element.putHeader(SplitHeaders.ID, "split-1");
            element.putHeader(SplitHeaders.INDEX, index);
            element.putHeader(SplitHeaders.SIZE, 3);
            subject.process(element);
        }

        assertEquals(1, after.received.size());
        final ExchangeImpl released = after.received.get(0);
        assertEquals(List.of("element-0", "element-1", "element-2"), payloadOf(released));
        assertFalse("the released exchange is not an element of the split any more", released.hasHeader(SplitHeaders.ID));
    }

    @Test
    public void givenReleaseFirst_thenTheFirstPayloadGoesOn() {
        final AggregateNode subject = node(spec(a -> a.expect(2).release(Release.first())
            .timeout(Duration.ofMinutes(10)).onTimeout(TimeoutAction.DEAD_LETTER)));

        subject.process(exchange("a", "first"));
        subject.process(exchange("b", "second"));

        assertEquals("first", payloadOf(after.received.get(0)));
    }

    @Test
    public void givenAnAggregatorFunction_thenItsResultIsThePayload() {
        final AggregateNode subject = node(spec(a -> a.expect(2)
            .release(Release.aggregate(exchanges -> exchanges.stream().mapToInt(e -> e.getInputPayloadAs(Integer.class)).sum()))
            .timeout(Duration.ofMinutes(10)).onTimeout(TimeoutAction.DEAD_LETTER)));

        subject.process(exchange("a", 40));
        subject.process(exchange("b", 2));

        assertEquals(42, payloadOf(after.received.get(0)));
    }

    @Test
    public void givenAnExchangeThatArrivesAfterTheGroupWasReleased_thenItGoesToTheDeadLetterQueue() {
        final AggregateNode subject = node(batchOf(2));
        subject.process(exchange("a", "one"));
        subject.process(exchange("b", "two"));

        subject.process(exchange("c", "late"));

        assertEquals(1, after.received.size());
        assertEquals(1, deadLetters.size());
        assertTrue(deadLetters.get(0).getExceptionType(), deadLetters.get(0).getExceptionType().endsWith("AggregateLateException"));
        assertTrue(deadLetters.get(0).getExceptionMessage().contains("arrived after the group was closed"));
    }

    @Test
    public void givenTheArrivalThatClosedTheGroupIsReplayed_thenTheGroupIsReleasedAgain() {
        final AggregateNode subject = node(batchOf(2));
        subject.process(exchange("a", "one"));
        // the state is closed by "b" and the process stops before the rest of the flow finishes: nothing marks it done
        final Recording failing = new Recording() {
            @Override
            public void process(ExchangeImpl exchange) {
                throw new IllegalStateException("the process stopped");
            }
        };
        subject.setNext(failing);
        try {
            subject.process(exchange("b", "two"));
        } catch (IllegalStateException expected) {
            // the failure escapes the flow: the inbox entry stays pending and the arrival comes back
        }
        subject.setNext(after);

        subject.process(exchange("b", "two"));

        assertEquals(1, after.received.size());
        assertEquals(List.of("one", "two"), payloadOf(after.received.get(0)));
        assertTrue(deadLetters.isEmpty());
    }

    @Test
    public void givenTheReleasedGroup_thenItsIdempotencyKeyIsTheSameEachTimeItIsReleased() {
        final AggregateNode subject = node(batchOf(2));
        subject.process(exchange("a", "one"));
        final Recording failing = new Recording() {
            @Override
            public void process(ExchangeImpl exchange) {
                received.add(exchange);
                throw new IllegalStateException("the process stopped");
            }
        };
        subject.setNext(failing);
        try {
            subject.process(exchange("b", "two"));
        } catch (IllegalStateException expected) {
            // replayed below
        }
        subject.setNext(after);
        subject.process(exchange("b", "two"));

        assertEquals(failing.received.get(0).getIdempotencyKey(), after.received.get(0).getIdempotencyKey());
    }

    @Test
    public void givenTheTimeoutAndRelease_thenTheMaintenanceReleasesWhatArrivedFlaggedAsIncomplete() {
        final AggregateNode subject = node(spec(a -> a.expect(3)
            .timeout(Duration.ofMinutes(10)).onTimeout(TimeoutAction.RELEASE)));
        subject.process(exchange("a", "one"));
        subject.process(exchange("b", "two"));
        clock.set(START.plus(Duration.ofMinutes(11)));
        final List<Runnable> completions = new ArrayList<>();

        subject.expire("*", (flowName, released, action, onComplete) -> {
            action.accept(released);
            completions.add(onComplete);
        });

        assertEquals(1, after.received.size());
        final ExchangeImpl released = after.received.get(0);
        assertEquals(List.of("one", "two"), payloadOf(released));
        assertEquals(Boolean.TRUE, released.tryGetHeaderAs(AggregateHeaders.INCOMPLETE, Boolean.class).orElseThrow());
        assertEquals(Integer.valueOf(2), released.tryGetHeaderAs(AggregateHeaders.SIZE, Integer.class).orElseThrow());
        assertEquals(Integer.valueOf(3), released.tryGetHeaderAs(AggregateHeaders.EXPECTED, Integer.class).orElseThrow());

        completions.forEach(Runnable::run);
        subject.process(exchange("c", "late"));
        assertEquals("the third arrived after the group was given up", 1, deadLetters.size());
    }

    @Test
    public void givenTheTimeoutAndDeadLetter_thenEveryExchangeOfTheGroupGoesToTheDeadLetterQueue() {
        final AggregateNode subject = node(batchOf(3));
        subject.process(exchange("a", "one"));
        subject.process(exchange("b", "two"));
        clock.set(START.plus(Duration.ofMinutes(11)));

        subject.expire("*", (flowName, released, action, onComplete) -> {
            throw new AssertionError("nothing is released");
        });

        assertTrue(after.received.isEmpty());
        assertEquals(2, deadLetters.size());
        assertTrue(deadLetters.get(0).getExceptionType().endsWith("AggregateTimeoutException"));
        assertTrue(deadLetters.get(0).getExceptionMessage().contains("2 exchange(s) arrived, 3 expected"));
    }

    @Test
    public void givenTheTimeIsNotOver_thenTheMaintenanceLeavesTheGroupAlone() {
        final AggregateNode subject = node(batchOf(3));
        subject.process(exchange("a", "one"));
        clock.set(START.plus(Duration.ofMinutes(9)));

        subject.expire("*", (flowName, released, action, onComplete) -> {
            throw new AssertionError("nothing is released");
        });
        subject.process(exchange("b", "two"));
        subject.process(exchange("c", "three"));

        assertEquals(1, after.received.size());
        assertTrue(deadLetters.isEmpty());
    }

    @Test
    public void givenAGroupClosedByTimeAlone_thenTheTimeoutReleasesWhatArrivedWithNoExpectedNumber() {
        final AggregateNode subject = node(spec(a -> a.timeout(Duration.ofSeconds(5)).onTimeout(TimeoutAction.RELEASE)));
        subject.process(exchange("a", 1));
        subject.process(exchange("b", 2));
        clock.set(START.plusSeconds(6));

        subject.expire("*", (flowName, released, action, onComplete) -> action.accept(released));

        final ExchangeImpl released = after.received.get(0);
        assertEquals(List.of(1, 2), payloadOf(released));
        assertFalse(released.hasHeader(AggregateHeaders.EXPECTED));
    }

    @Test
    public void givenASplitThatHadNoElement_thenAnEmptyListGoesOn() {
        final AggregateNode subject = node(AggregateSpecBuilder.closingASplit());
        final ExchangeImpl parent = exchange("parent", java.util.List.of());
        parent.setReturnAddress("queue://reply");

        subject.splitWasEmpty(parent);

        assertEquals(1, after.received.size());
        final ExchangeImpl released = after.received.get(0);
        assertEquals(List.of(), payloadOf(released));
        assertEquals(Integer.valueOf(0), released.tryGetHeaderAs(AggregateHeaders.SIZE, Integer.class).orElseThrow());
        assertEquals("queue://reply", released.tryGetReturnAddress().orElseThrow());
    }

    @Test
    public void givenTheReleasedExchange_thenItDoesNotCarryTheInboxEntryOfTheClosingArrival() {
        final AggregateNode subject = node(batchOf(1));
        final ExchangeImpl arrival = exchange("a", "one");
        arrival.setProperty(IOKeys.DURABLE_INBOX_ENTRY_ID_PROPERTY_NAME, "entry-1");
        arrival.setProperty("app.property", "kept");

        subject.process(arrival);

        final ExchangeImpl released = after.received.get(0);
        assertNull(released.getProperty(IOKeys.DURABLE_INBOX_ENTRY_ID_PROPERTY_NAME, String.class));
        assertEquals("kept", released.getProperty("app.property", String.class));
    }

    @Test
    public void givenManyArrivalsAtTheSameTime_thenEachGroupIsReleasedExactlyOnceWithAllItsContributions() throws Exception {
        final int groups = 8;
        final int perGroup = 16;
        final List<ExchangeImpl> released = java.util.Collections.synchronizedList(new ArrayList<>());
        final AggregateNode subject = node(spec(a -> a
            .correlateBy(c -> c.headerName("group")).expect(perGroup)
            .timeout(Duration.ofMinutes(10)).onTimeout(TimeoutAction.DEAD_LETTER)));
        subject.setNext(new AbstractFlowNode() {
            @Override
            public void process(ExchangeImpl exchange) {
                released.add(exchange);
            }
        });

        final List<ExchangeImpl> arrivals = new ArrayList<>();
        for (int group = 0; group < groups; group++) {
            for (int index = 0; index < perGroup; index++) {
                final ExchangeImpl arrival = exchange("g" + group + "-" + index, "g" + group + "-" + index);
                arrival.putHeader("group", "g" + group);
                arrivals.add(arrival);
            }
        }
        java.util.Collections.shuffle(arrivals);

        final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(16);
        final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        final List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (ExchangeImpl arrival : arrivals) {
            futures.add(pool.submit(() -> {
                start.await();
                subject.process(arrival);
                return null;
            }));
        }
        start.countDown();
        for (java.util.concurrent.Future<?> future : futures) {
            future.get(30, java.util.concurrent.TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertTrue("no arrival failed or was sent to the dead letter queue", handled.isEmpty() && deadLetters.isEmpty());
        assertEquals("one exchange for each group, never two", groups, released.size());
        final java.util.Set<String> seen = new java.util.HashSet<>();
        final java.util.Set<String> groupsSeen = new java.util.HashSet<>();
        for (ExchangeImpl exchange : released) {
            @SuppressWarnings("unchecked")
            final List<Object> contributions = (List<Object>) payloadOf(exchange);
            assertEquals(perGroup, contributions.size());
            final String group = exchange.tryGetHeader("group").orElseThrow();
            assertTrue("one release per group", groupsSeen.add(group));
            for (Object contribution : contributions) {
                assertTrue(contribution + " belongs to " + group, contribution.toString().startsWith(group + "-"));
                assertTrue(contribution + " is in a single release", seen.add(contribution.toString()));
            }
        }
        assertEquals(groups * perGroup, seen.size());
    }
}
