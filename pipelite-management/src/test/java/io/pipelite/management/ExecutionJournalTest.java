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
import io.pipelite.core.flow.aggregate.AggregateInMemoryRepository;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.aggregate.TimeoutAction;
import io.pipelite.dsl.definition.FlowDefinition;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import io.pipelite.core.flow.barrier.BarrierInMemoryRepository;

/** Issue #194: what the flows did, told as events. */
public class ExecutionJournalTest {

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();
    private final PipeliteManagement subject = PipeliteManagement.of(context);

    @Before
    public void setup() {
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        context.setAggregateRepository(new AggregateInMemoryRepository());
        context.setAggregateScanPeriod(Duration.ofMillis(100));
        context.setBarrierRepository(new BarrierInMemoryRepository());
        context.setBarrierScanPeriod(Duration.ofMillis(100));
        context.setDeadLetterQueueRepository(entry -> { });
    }

    @After
    public void tearDown() {
        context.stop();
    }

    @Test
    public void aRunHasAStartAndAnEnd_withTheFlowTheIdsAndTheLastStep() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("read", (exchange, contribution) -> { })
            .process("charge", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = record();

        supply("queue://orders", "order-1");

        final List<ExecutionEvent> events = await(journal, 2);
        final ExecutionEvent started = events.get(0);
        final ExecutionEvent ended = events.get(1);
        Assert.assertEquals(ExecutionEventType.STARTED, started.type());
        Assert.assertEquals(ExecutionEventType.ENDED, ended.type());
        Assert.assertEquals("orders", ended.flowName());
        Assert.assertEquals(started.lineage(), ended.lineage());
        Assert.assertNotNull(ended.lineage().executionId());
        Assert.assertEquals(1, ended.attempt());
        Assert.assertEquals(ExecutionOutcome.COMPLETED, ended.outcome());
        Assert.assertEquals("charge", ended.lastStep());
        Assert.assertNotNull(ended.duration());
        Assert.assertNull(started.outcome());
        Assert.assertNull(started.duration());
        Assert.assertNull(ended.exceptionType());
    }

    @Test
    public void aSinkIsTheLastStepOfTheSender_andTheReceiverHasARunOfItsOwn() {
        register(Pipelite.defineFlow("orders").fromSource("queue://orders").toSink("queue://billing").build());
        register(flow("billing"));
        final ExecutionJournal journal = record();

        supply("queue://orders", "order-1");

        final List<ExecutionEvent> ends = ends(await(journal, 4));
        final ExecutionEvent sender = of(ends, "orders");
        final ExecutionEvent receiver = of(ends, "billing");
        Assert.assertEquals("billing", sender.lastStep());
        Assert.assertEquals(sender.lineage().executionId(), receiver.lineage().executionId());
        Assert.assertEquals(sender.lineage().exchangeId(), receiver.lineage().parentExchangeId());
    }

    @Test
    public void theLastStepOfWhatRoutesToAQueueIsTheRouter_notTheSourceItSendsTo() {
        register(Pipelite.defineFlow("routing")
            .fromSource("queue://routing")
            .toRoute(routes -> routes.dynamic()
                .when("Payload == 'order'").then("queue://billing")
                .otherwise("queue://billing")
                .end())
            .build());
        register(Pipelite.defineFlow("billing")
            .fromSource("queue://billing")
            .process("charge", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = record();

        supply("queue://routing", "order");

        final ExecutionEvent router = of(ends(await(journal, 4)), "routing");
        Assert.assertNotNull(router.lastStep());
        Assert.assertNotEquals("billing", router.lastStep());
    }

    @Test
    public void whatAFilterStopsIsFiltered_andAFailureSaysWhereAndWhy() {
        register(Pipelite.defineFlow("filtering")
            .fromSource("queue://filtering")
            .filter("only-orders", "Payload == 'order'")
            .process("never", (exchange, contribution) -> { })
            .build());
        register(Pipelite.defineFlow("failing")
            .fromSource("queue://failing")
            .process("charge", (exchange, contribution) -> {
                throw new IllegalStateException("no credit");
            })
            .build());
        register(Pipelite.defineFlow("dead-lettering")
            .fromSource("queue://dead-lettering")
            .process("charge", (exchange, contribution) -> {
                throw new IllegalStateException("no credit");
            })
            .withErrorChannel(errors -> errors.toDLQ())
            .build());
        final ExecutionJournal journal = record();

        supply("queue://filtering", "other");
        supply("queue://failing", "order");
        supply("queue://dead-lettering", "order");

        final List<ExecutionEvent> ends = ends(await(journal, 6));
        Assert.assertEquals(ExecutionOutcome.FILTERED, of(ends, "filtering").outcome());
        Assert.assertEquals("only-orders", of(ends, "filtering").lastStep());
        final ExecutionEvent failed = of(ends, "failing");
        Assert.assertEquals(ExecutionOutcome.FAILED, failed.outcome());
        Assert.assertEquals("charge", failed.lastStep());
        Assert.assertEquals(IllegalStateException.class.getName(), failed.exceptionType());
        Assert.assertEquals("no credit", failed.exceptionMessage());
        Assert.assertEquals(ExecutionOutcome.DEAD_LETTERED, of(ends, "dead-lettering").outcome());
    }

    @Test
    public void eachAttemptIsARun_andTheLastOneEndsInTheDeadLetterQueue() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> {
                throw new IllegalStateException("no credit");
            })
            .withRetry(retry -> retry.maxAttempts(2).onErrorChannel(errors -> errors.toDLQ()))
            .build());
        final ExecutionJournal journal = record();

        supply("queue://orders", "order-1");

        final List<ExecutionEvent> events = await(journal, 5);
        final List<ExecutionEvent> ends = ends(events);
        Assert.assertEquals(List.of(ExecutionOutcome.RETRYING, ExecutionOutcome.RETRYING, ExecutionOutcome.DEAD_LETTERED),
            ends.stream().map(ExecutionEvent::outcome).toList());
        Assert.assertEquals(List.of(1, 2, 2), ends.stream().map(ExecutionEvent::attempt).toList());
        Assert.assertNull("no run of the flow produced the last one", ends.get(2).duration());
        Assert.assertEquals("charge", ends.get(2).lastStep());
        Assert.assertEquals(IllegalStateException.class.getName(), ends.get(2).exceptionType());
        Assert.assertEquals(1, events.stream().map(event -> event.lineage().exchangeId()).distinct().count());
        Assert.assertTrue("the retry channel is not a flow of the application",
            events.stream().allMatch(event -> event.flowName().equals("orders")));
    }

    @Test
    public void theElementsOfASplitAndWhatAnAggregateReleasesHaveRunsOfTheirOwn() {
        register(Pipelite.defineFlow("price-items")
            .fromSource("queue://items")
            .split("each-item")
            .process("price", (exchange, contribution) -> { })
            .aggregate("collect")
            .process("done", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = record();

        supply("queue://items", List.of(1, 2));

        // the split exchange, its two elements, what the aggregate releases
        final List<ExecutionEvent> ends = ends(await(journal, 8));
        Assert.assertEquals(4, ends.stream().map(event -> event.lineage().exchangeId()).distinct().count());
        Assert.assertEquals(2, ends.stream().filter(event -> event.outcome() == ExecutionOutcome.AGGREGATED).count());
        Assert.assertEquals(List.of("done"), ends.stream()
            .filter(event -> "done".equals(event.lastStep())).map(ExecutionEvent::lastStep).toList());
        Assert.assertEquals("each-item", ends.get(ends.size() - 1).lastStep());
    }

    @Test
    public void whatAnAggregateReleasesAtItsTimeoutHasARun_andWhatItGivesUpOnAnEnd() {
        register(Pipelite.defineFlow("released")
            .fromSource("queue://released")
            .aggregate("group", a -> a.expect(2).timeout(Duration.ofMillis(200)).onTimeout(TimeoutAction.RELEASE))
            .process("done", (exchange, contribution) -> { })
            .build());
        register(Pipelite.defineFlow("given-up")
            .fromSource("queue://given-up")
            .aggregate("group", a -> a.expect(2).timeout(Duration.ofMillis(200)).onTimeout(TimeoutAction.DEAD_LETTER))
            .build());
        final ExecutionJournal journal = record();

        supply("queue://released", "alone");
        supply("queue://given-up", "alone");

        // released: arrival (2) and release (2); given up: arrival (2) and the end at the timeout
        final List<ExecutionEvent> ends = ends(await(journal, 7));
        Assert.assertTrue(ends.stream().anyMatch(event -> event.flowName().equals("released")
            && event.outcome() == ExecutionOutcome.COMPLETED && "done".equals(event.lastStep())));
        Assert.assertTrue(ends.stream().anyMatch(event -> event.flowName().equals("given-up")
            && event.outcome() == ExecutionOutcome.DEAD_LETTERED && event.duration() == null));
    }

    @Test
    public void anExchangeWaitsAtABarrierAndGoesOnWithAnotherRun() {
        register(Pipelite.defineFlow("ship-order")
            .fromSource("queue://orders")
            .barrier("payment", b -> b
                .await("queue://payments", c -> c.headerName("order-id"))
                .timeout(Duration.ofMinutes(5)))
            .process("ship", (exchange, contribution) -> { })
            .build());
        register(flow("payments"));
        final ExecutionJournal journal = record();

        supplyOfOrder("queue://orders");
        await(journal, 2);
        supplyOfOrder("queue://payments");

        final List<ExecutionEvent> ends = ends(await(journal, 6));
        final List<ExecutionEvent> shipping = ends.stream().filter(event -> event.flowName().equals("ship-order")).toList();
        Assert.assertEquals(List.of(ExecutionOutcome.WAITING, ExecutionOutcome.COMPLETED),
            shipping.stream().map(ExecutionEvent::outcome).toList());
        Assert.assertEquals(shipping.get(0).lineage(), shipping.get(1).lineage());
        Assert.assertEquals("ship", shipping.get(1).lastStep());
    }

    @Test
    public void aWaitThatExpiresEndsInTheDeadLetterQueue() {
        register(Pipelite.defineFlow("ship-order")
            .fromSource("queue://orders")
            .barrier("payment", b -> b
                .await("queue://payments", c -> c.headerName("order-id"))
                .timeout(Duration.ofMillis(200)))
            .build());
        register(flow("payments"));
        final ExecutionJournal journal = record();

        supplyOfOrder("queue://orders");

        final List<ExecutionEvent> ends = ends(await(journal, 3));
        Assert.assertEquals(List.of(ExecutionOutcome.WAITING, ExecutionOutcome.DEAD_LETTERED),
            ends.stream().map(ExecutionEvent::outcome).toList());
        Assert.assertEquals(ends.get(0).lineage(), ends.get(1).lineage());
        Assert.assertEquals("payment", ends.get(1).lastStep());
    }

    @Test
    public void whatAPollingSourceGivesHasARunToo() {
        register(Pipelite.defineFlow("ticking")
            .fromSource("time://ticks?period=1&timeUnit=HOURS")
            .process("tick", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = record();

        final List<ExecutionEvent> events = await(journal, 2);

        Assert.assertEquals("ticking", events.get(1).flowName());
        Assert.assertEquals("tick", events.get(1).lastStep());
        Assert.assertEquals(ExecutionOutcome.COMPLETED, events.get(1).outcome());
    }

    @Test
    public void theEventsAreReadAfterAGivenOne_andTheOldestMakeRoomForTheNewest() {
        register(flow("orders"));
        final ExecutionJournal journal = record(RecordingOptions.defaults().withCapacity(4));

        for (int i = 0; i < 5; i++) {
            supply("queue://orders", "order-" + i);
        }
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> journal.lastSequence() == 10);

        final ExecutionEvents all = journal.eventsAfter(0, 100);
        Assert.assertTrue(all.missed());
        Assert.assertEquals(List.of(7L, 8L, 9L, 10L), all.events().stream().map(ExecutionEvent::sequence).toList());
        final ExecutionEvents following = journal.eventsAfter(8, 1);
        Assert.assertFalse(following.missed());
        Assert.assertEquals(List.of(9L), following.events().stream().map(ExecutionEvent::sequence).toList());
        Assert.assertEquals(List.of(), journal.eventsAfter(10, 100).events());
        Assert.assertThrows(IllegalArgumentException.class, () -> journal.eventsAfter(-1, 1));
        Assert.assertThrows(IllegalArgumentException.class, () -> journal.eventsAfter(0, 0));
    }

    @Test
    public void aListenerThatFailsOrIsSlowDoesNotTouchTheExecutions() throws InterruptedException {
        final AtomicInteger done = new AtomicInteger();
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("count", (exchange, contribution) -> done.incrementAndGet())
            .build());
        final ExecutionJournal journal = record();
        final List<Long> heard = new CopyOnWriteArrayList<>();
        final CountDownLatch blocked = new CountDownLatch(1);
        journal.addListener(event -> {
            heard.add(event.sequence());
            throw new IllegalStateException("a listener that fails");
        });
        journal.addListener(event -> {
            try {
                blocked.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });

        for (int i = 0; i < 20; i++) {
            supply("queue://orders", "order-" + i);
        }

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> done.get() == 20);
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> heard.size() == 40);
        Assert.assertEquals(heard.stream().sorted().toList(), heard);
        blocked.countDown();
    }

    @Test
    public void aListenerIsToldAlsoIfItsCallerIsHeldUpOnceItsThreadStarted() {
        register(flow("orders"));
        final ExecutionJournal journal = record();
        journal.listenerThreadFactory = task -> new Thread(task) {
            @Override
            public void start() {
                super.start();
                // long enough for the thread to have looked whether it has to go on
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
            }
        };
        final List<ExecutionEvent> heard = new CopyOnWriteArrayList<>();
        journal.addListener(heard::add);

        supply("queue://orders", "order-1");

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> heard.size() == 2);
    }

    @Test
    public void aListenerAddedWhileTheJournalIsClosingIsNotLeftRunning() throws InterruptedException {
        register(flow("orders"));
        final ExecutionJournal journal = record();
        final Thread closing = new Thread(journal::close);
        final AtomicReference<Thread> delivering = new AtomicReference<>();
        journal.listenerThreadFactory = task -> {
            closing.start();
            try {
                closing.join(200);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            delivering.set(new Thread(task));
            return delivering.get();
        };

        journal.addListener(event -> { });
        closing.join(10_000);
        delivering.get().join(10_000);

        Assert.assertFalse(delivering.get().isAlive());
    }

    @Test
    public void nothingIsRecordedBeforeItIsAskedOrAfterTheJournalIsClosed() {
        final AtomicInteger done = new AtomicInteger();
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("count", (exchange, contribution) -> done.incrementAndGet())
            .build());
        context.start();
        supply("queue://orders", "before");
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> done.get() == 1);

        final ExecutionJournal journal = subject.recordExecutions(RecordingOptions.defaults());
        Assert.assertSame(journal, PipeliteManagement.of(context).recordExecutions(RecordingOptions.defaults()));
        Assert.assertThrows(IllegalStateException.class,
            () -> subject.recordExecutions(RecordingOptions.defaults().withCapacity(1)));
        supply("queue://orders", "during");
        await(journal, 2);
        journal.close();
        supply("queue://orders", "after");
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> done.get() == 3);

        Assert.assertEquals(2, journal.eventsAfter(0, 100).events().size());
        Assert.assertNotSame(journal, subject.recordExecutions(RecordingOptions.defaults()));
    }

    private static FlowDefinition flow(String name) {
        return Pipelite.defineFlow(name)
            .fromSource("queue://" + name)
            .process("see", (exchange, contribution) -> { })
            .build();
    }

    private void register(FlowDefinition definition) {
        context.registerFlowDefinition(definition);
    }

    private ExecutionJournal record() {
        return record(RecordingOptions.defaults());
    }

    private ExecutionJournal record(RecordingOptions options) {
        final ExecutionJournal journal = subject.recordExecutions(options);
        context.start();
        return journal;
    }

    private void supply(String url, Object payload) {
        context.supplyExchange(url, context.createExchange(payload));
    }

    private void supplyOfOrder(String url) {
        final Exchange exchange = context.createExchange("payload");
        exchange.putHeader("order-id", "1");
        context.supplyExchange(url, exchange);
    }

    private static List<ExecutionEvent> await(ExecutionJournal journal, int number) {
        Awaitility.await().atMost(20, TimeUnit.SECONDS).until(() -> journal.eventsAfter(0, 1000).events().size() >= number);
        final List<ExecutionEvent> events = journal.eventsAfter(0, 1000).events();
        Assert.assertEquals(events.toString(), number, events.size());
        return events;
    }

    private static List<ExecutionEvent> ends(List<ExecutionEvent> events) {
        return events.stream().filter(event -> event.type() == ExecutionEventType.ENDED).toList();
    }

    private static ExecutionEvent of(List<ExecutionEvent> events, String flowName) {
        return events.stream().filter(event -> event.flowName().equals(flowName)).findFirst().orElseThrow();
    }

}
