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
import io.pipelite.core.flow.barrier.BarrierInMemoryRepository;
import io.pipelite.core.flow.execution.deadletter.DeadLetterFilter;
import io.pipelite.core.flow.execution.deadletter.FileDeadLetterQueueRepository;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.aggregate.AggregateHeaders;
import io.pipelite.dsl.aggregate.TimeoutAction;
import io.pipelite.dsl.definition.FlowDefinition;
import io.pipelite.dsl.process.Processor;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Issue #247: an exchange as it entered its flow. */
public class EnteredExchangeTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @Before
    public void setup() {
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        context.setAggregateRepository(new AggregateInMemoryRepository());
        context.setAggregateScanPeriod(Duration.ofMillis(100));
        context.setBarrierRepository(new BarrierInMemoryRepository());
        context.setBarrierScanPeriod(Duration.ofMillis(100));
        context.setDeadLetterQueueRepository(new FileDeadLetterQueueRepository(folder.getRoot().toPath()));
    }

    @After
    public void tearDown() {
        release.countDown();
        context.stop();
    }

    @Test
    public void whatTheStepsChangeIsNotInWhatTheExchangeEnteredWith_whileItRunsAndAfter() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("prepare", preparing())
            .process("work", waiting())
            .build());
        final ExecutionJournal journal = record(snapshots().keepingFinished(1));

        supply("orders", "order-1", Map.of("tenant", "acme"));
        await(reached);
        final String id = journal.runningExchanges().get(0).lineage().exchangeId();

        Assert.assertEquals("yes", journal.inspect(id).orElseThrow().headers().get("prepared"));
        Assert.assertEquals("prepared order-1", journal.inspectPayload(id).orElseThrow().text());
        final EnteredExchange running = journal.inspectEntered("orders", id).orElseThrow();
        Assert.assertEquals("orders", running.flowName());
        Assert.assertEquals(id, running.lineage().exchangeId());
        Assert.assertEquals("java.lang.String", running.payloadType());
        Assert.assertEquals("acme", running.headers().get("tenant"));
        Assert.assertFalse(running.headers().containsKey("prepared"));
        Assert.assertEquals("order-1", entered(journal, "orders", id));
        Assert.assertThrows(UnsupportedOperationException.class, () -> running.headers().put("tenant", "other"));

        release.countDown();
        awaitEnds(journal, 1);
        Assert.assertEquals(running, journal.inspectEntered("orders", id).orElseThrow());
        Assert.assertEquals("order-1", entered(journal, "orders", id));
    }

    @Test
    public void itIsStillTheSameOnARetry_whichGoesOnFromTheStepThatFailed() {
        register(failingOnce("orders"));
        final ExecutionJournal journal = record(snapshots().keepingFinished(1));

        supply("orders", "order-1", Map.of());
        await(reached);
        final RunningExchange retry = journal.runningExchanges().get(0);
        final String id = retry.lineage().exchangeId();

        Assert.assertEquals(2, retry.attempt());
        Assert.assertEquals("prepared order-1", journal.inspectPayload(id).orElseThrow().text());
        Assert.assertFalse(journal.inspectEntered("orders", id).orElseThrow().headers().containsKey("prepared"));
        Assert.assertEquals("order-1", entered(journal, "orders", id));

        release.countDown();
        awaitEnds(journal, 2);
        Assert.assertEquals("order-1", entered(journal, "orders", id));
    }

    @Test
    public void aRetryOfARunThatIsNoLongerKeptHasNone_ratherThanALaterState() {
        register(failingOnce("orders"));
        final ExecutionJournal journal = record(snapshots());

        supply("orders", "order-1", Map.of());
        await(reached);
        final String id = journal.runningExchanges().get(0).lineage().exchangeId();

        Assert.assertTrue(journal.inspect(id).isPresent());
        Assert.assertFalse(journal.inspectEntered("orders", id).isPresent());
        Assert.assertFalse(journal.inspectEnteredPayload("orders", id).isPresent());
    }

    @Test
    public void itIsStillTheSameAfterABarrier() {
        register(Pipelite.defineFlow("ship-order")
            .fromSource("queue://ship-order")
            .process("prepare", preparing())
            .barrier("payment", b -> b
                .await("queue://payments", c -> c.headerName("order-id"))
                .timeout(Duration.ofMinutes(5)))
            .process("ship", waiting())
            .build());
        register(Pipelite.defineFlow("payments").fromSource("queue://payments").process("see", nothing()).build());
        final ExecutionJournal journal = record(snapshots().keepingFinished(10));

        supply("ship-order", "order-1", Map.of("order-id", "1"));
        final String id = awaitEnds(journal, 1).get(0).lineage().exchangeId();
        supply("payments", "payment-1", Map.of("order-id", "1"));
        await(reached);

        Assert.assertEquals("prepared order-1", journal.inspectPayload(id).orElseThrow().text());
        Assert.assertFalse(journal.inspectEntered("ship-order", id).orElseThrow().headers().containsKey("prepared"));
        Assert.assertEquals("order-1", entered(journal, "ship-order", id));
    }

    @Test
    public void itIsStillTheSameOnAResubmissionFromTheDeadLetterQueue() {
        final AtomicBoolean failing = new AtomicBoolean(true);
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("prepare", preparing())
            .process("work", (exchange, contribution) -> {
                if (failing.getAndSet(false)) {
                    throw new IllegalStateException("not yet");
                }
            })
            .withErrorChannel(errors -> errors.toDLQ())
            .build());
        final ExecutionJournal journal = record(snapshots().keepingFinished(10));

        supply("orders", "order-1", Map.of());
        final String id = awaitEnds(journal, 1).get(0).lineage().exchangeId();
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).total() == 1);
        subject.resubmitDeadLetter(subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).items().get(0).id());
        awaitEnds(journal, 2);

        Assert.assertEquals("order-1", entered(journal, "orders", id));
    }

    @Test
    public void theElementsOfASplitAndWhatAnAggregateReleasesHaveTheirOwn() {
        register(Pipelite.defineFlow("price-items")
            .fromSource("queue://price-items")
            .split("each-item")
            .process("price", preparing())
            .aggregate("collect")
            .process("done", preparing())
            .build());
        final ExecutionJournal journal = record(snapshots().keepingFinished(10));

        supply("price-items", List.of("item-1", "item-2"), Map.of());

        // the split exchange, its two elements, what the aggregate releases
        final List<String> payloads = new ArrayList<>();
        for (ExecutionEvent ended : awaitEnds(journal, 4)) {
            payloads.add(entered(journal, "price-items", ended.lineage().exchangeId()));
        }
        Assert.assertEquals(1, payloads.stream().filter("[\"item-1\",\"item-2\"]"::equals).count());
        Assert.assertEquals(1, payloads.stream().filter("item-1"::equals).count());
        Assert.assertEquals(1, payloads.stream().filter("item-2"::equals).count());
        // what is released is what the elements had made, before "done" changed it
        Assert.assertEquals(1, payloads.stream()
            .filter("[\"prepared item-1\",\"prepared item-2\"]"::equals).count());
    }

    @Test
    public void whatAnAggregateReleasesAtItsTimeoutHasOneToo() {
        register(Pipelite.defineFlow("released")
            .fromSource("queue://released")
            .aggregate("group", a -> a.expect(2).timeout(Duration.ofMillis(200)).onTimeout(TimeoutAction.RELEASE))
            .process("done", preparing())
            .build());
        final ExecutionJournal journal = record(snapshots().keepingFinished(10));

        supply("released", "alone", Map.of());

        // the arrival, then what is released
        final String id = awaitEnds(journal, 2).get(1).lineage().exchangeId();
        final EnteredExchange released = journal.inspectEntered("released", id).orElseThrow();
        Assert.assertEquals(true, released.headers().get(AggregateHeaders.INCOMPLETE));
        Assert.assertFalse(released.headers().containsKey("prepared"));
        Assert.assertEquals("[\"alone\"]", entered(journal, "released", id));
    }

    @Test
    public void anIdUsedByMoreThanOneFlowHasOneInEach() {
        // flows that only hand over their message give the id again two flows later
        register(Pipelite.defineFlow("first").fromSource("queue://first").toSink("queue://second").build());
        register(Pipelite.defineFlow("second").fromSource("queue://second").toSink("queue://third").build());
        register(Pipelite.defineFlow("third").fromSource("queue://third").process("work", waiting()).build());
        final ExecutionJournal journal = record(snapshots().keepingFinished(10));

        supply("first", "order-1", Map.of());
        await(reached);
        final String id = awaitEnds(journal, 2).stream()
            .filter(end -> end.flowName().equals("first"))
            .findFirst()
            .orElseThrow()
            .lineage()
            .exchangeId();
        Assert.assertEquals(id, journal.runningExchanges().get(0).lineage().exchangeId());

        final EnteredExchange inFirst = journal.inspectEntered("first", id).orElseThrow();
        final EnteredExchange inThird = journal.inspectEntered("third", id).orElseThrow();
        Assert.assertEquals("first", inFirst.flowName());
        Assert.assertNull(inFirst.lineage().parentExchangeId());
        Assert.assertEquals("third", inThird.flowName());
        Assert.assertNotNull(inThird.lineage().parentExchangeId());
        Assert.assertFalse(journal.inspectEntered("second", id).isPresent());
    }

    @Test
    public void aPayloadChangedInPlaceIsSeenChanged_andTheMaskApplies() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("add", (exchange, contribution) -> {
                @SuppressWarnings("unchecked")
                final List<String> lines = exchange.getInputPayloadAs(List.class);
                lines.add("added");
            })
            .process("work", waiting())
            .build());
        final ExecutionJournal journal = record(snapshots());
        supply("orders", new ArrayList<>(List.of("card")), Map.of("card", "4111"));
        await(reached);
        final String id = journal.runningExchanges().get(0).lineage().exchangeId();

        Assert.assertEquals("[\"card\",\"added\"]", entered(journal, "orders", id));

        subject.setExchangeMask(new ExchangeMask() {
            @Override
            public Object header(String name, Object value) {
                return name.equals("card") ? "hidden" : value;
            }

            @Override
            public String payload(RenderedPayload payload) {
                return payload.text().replace("card", "****");
            }
        });

        Assert.assertEquals("hidden", journal.inspectEntered("orders", id).orElseThrow().headers().get("card"));
        Assert.assertEquals("[\"****\",\"added\"]", entered(journal, "orders", id));
    }

    @Test
    public void itNeedsTheSnapshotsAndAFlowThatIsThere() {
        register(Pipelite.defineFlow("orders").fromSource("queue://orders").process("see", nothing()).build());
        final ExecutionJournal journal = record(RecordingOptions.defaults());

        Assert.assertThrows(IllegalStateException.class, () -> journal.inspectEntered("orders", "1a"));
        Assert.assertThrows(IllegalStateException.class, () -> journal.inspectEnteredPayload("orders", "1a"));
        journal.close();

        final ExecutionJournal withSnapshots = subject.recordExecutions(snapshots());
        Assert.assertFalse(withSnapshots.inspectEntered("orders", "1a").isPresent());
        Assert.assertThrows(IllegalArgumentException.class, () -> withSnapshots.inspectEntered("nothing", "1a"));
        Assert.assertThrows(IllegalArgumentException.class, () -> withSnapshots.inspectEntered(null, "1a"));
        Assert.assertThrows(IllegalArgumentException.class, () -> withSnapshots.inspectEntered("orders", null));
    }

    private static RecordingOptions snapshots() {
        return RecordingOptions.defaults().withExchangeSnapshots(true);
    }

    private FlowDefinition failingOnce(String name) {
        final AtomicBoolean failing = new AtomicBoolean(true);
        return Pipelite.defineFlow(name)
            .fromSource("queue://" + name)
            .process("prepare", preparing())
            .process("work", (exchange, contribution) -> {
                if (failing.getAndSet(false)) {
                    throw new IllegalStateException("not yet");
                }
                reached.countDown();
                await(release);
            })
            .withRetry(retry -> retry.maxAttempts(3).onErrorChannel(errors -> errors.toDLQ()))
            .build();
    }

    private void register(FlowDefinition definition) {
        context.registerFlowDefinition(definition);
    }

    private ExecutionJournal record(RecordingOptions options) {
        final ExecutionJournal journal = subject.recordExecutions(options);
        context.start();
        return journal;
    }

    private void supply(String flow, Object payload, Map<String, String> headers) {
        final Exchange exchange = context.createExchange(payload);
        headers.forEach(exchange::putHeader);
        context.supplyExchange("queue://" + flow, exchange);
    }

    private static String entered(ExecutionJournal journal, String flow, String exchangeId) {
        return journal.inspectEnteredPayload(flow, exchangeId).orElseThrow().text();
    }

    private static Processor preparing() {
        return (exchange, contribution) -> {
            exchange.putHeader("prepared", "yes");
            exchange.setOutputPayload("prepared " + exchange.getInputPayloadAs(Object.class));
        };
    }

    private static Processor nothing() {
        return (exchange, contribution) -> { };
    }

    private Processor waiting() {
        return (exchange, contribution) -> {
            reached.countDown();
            await(release);
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            Assert.assertTrue(latch.await(20, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static List<ExecutionEvent> awaitEnds(ExecutionJournal journal, int number) {
        Awaitility.await().atMost(20, TimeUnit.SECONDS).until(() -> ends(journal).size() == number);
        return ends(journal);
    }

    private static List<ExecutionEvent> ends(ExecutionJournal journal) {
        return journal.eventsAfter(0, 1000).events().stream()
            .filter(event -> event.type() == ExecutionEventType.ENDED)
            .toList();
    }

}
