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
import io.pipelite.core.flow.aggregate.AggregateInMemoryRepository;
import io.pipelite.core.flow.barrier.BarrierInMemoryRepository;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.core.flow.execution.inbox.SegmentedLogDurableInboxProvider;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.definition.FlowDefinition;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class StepEventTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    @Before
    public void setup() throws Exception {
        context.setDurableInboxProvider(new SegmentedLogDurableInboxProvider(folder.newFolder("inbox").toPath(),
            new DistributedIdentityGeneratorImpl()));
        context.setBarrierRepository(new BarrierInMemoryRepository());
        context.setAggregateRepository(new AggregateInMemoryRepository());
    }

    @After
    public void tearDown() {
        context.stop();
    }

    @Test
    public void eachStepStartsAndEnds_withHowLongItTook() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("validate", (exchange, contribution) -> { })
            .process("charge", (exchange, contribution) -> pause(30))
            .build());
        final ExecutionJournal journal = record(RecordingOptions.defaults().withStepEvents(true));

        supply("orders", "order-1");

        final List<StepEvent> events = await(journal, 4);
        Assert.assertEquals(List.of("STARTED validate null", "ENDED validate COMPLETED",
            "STARTED charge null", "ENDED charge COMPLETED"), described(events));
        Assert.assertTrue(events.get(3).duration().toMillis() >= 30);
        Assert.assertNull(events.get(0).duration());
        Assert.assertEquals("orders", events.get(0).flowName());
        Assert.assertNull(events.get(3).exchange());
        Assert.assertEquals(events.get(0).lineage(), events.get(3).lineage());
        Assert.assertEquals(events.get(0).lineage(), journal.eventsAfter(0, 10).events().get(0).lineage());
        Assert.assertEquals(4, journal.lastStepSequence());
        Assert.assertEquals(List.of("ENDED charge COMPLETED"), described(journal.stepEventsAfter(3, 10).events()));
    }

    @Test
    public void whatAStepWasGivenAndWhatItMadeAreKeptWhenAskedFor_andMasked() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("prepare", (exchange, contribution) -> {
                exchange.putHeader("tenant", "acme");
                exchange.setOutputPayload("prepared");
            })
            .process("charge", (exchange, contribution) -> exchange.setOutputPayload("charged"))
            .build());
        final ExecutionJournal journal =
            record(RecordingOptions.defaults().withStepEvents(true).withStepExchanges(true));

        supply("orders", "order-1");

        final List<StepEvent> events = await(journal, 4);
        Assert.assertEquals(List.of("order-1", "prepared", "prepared", "charged"),
            events.stream().map(event -> event.exchange().payload().text()).toList());
        Assert.assertFalse(events.get(0).exchange().headers().containsKey("tenant"));
        Assert.assertEquals("acme", events.get(1).exchange().headers().get("tenant"));

        subject.setExchangeMask(new ExchangeMask() {
            @Override
            public Object header(String name, Object value) {
                return "***";
            }
        });
        Assert.assertEquals("***", journal.stepEventsAfter(0, 10).events().get(1).exchange().headers().get("tenant"));
    }

    @Test
    public void aStepThatStopsOrFailsSaysSo_andNothingFollows() {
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
            .process("never", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = record(RecordingOptions.defaults().withStepEvents(true));

        supply("filtering", "other");
        await(journal, 2);
        supply("failing", "order");

        final List<StepEvent> events = await(journal, 4);
        Assert.assertEquals(List.of("STARTED only-orders null", "ENDED only-orders FILTERED",
            "STARTED charge null", "ENDED charge FAILED"), described(events));
        Assert.assertEquals(IllegalStateException.class.getName(), events.get(3).exceptionType());
        Assert.assertEquals("no credit", events.get(3).exceptionMessage());
    }

    @Test
    public void theElementsOfASplitAndWhatAnAggregateReleasesHaveTheirSteps() {
        register(Pipelite.defineFlow("batch")
            .fromSource("queue://batch")
            .split("each")
            .process("work", (exchange, contribution) -> { })
            .aggregate("together")
            .process("done", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = record(RecordingOptions.defaults().withStepEvents(true));

        supply("batch", List.of("a", "b"));

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> ends(journal).stream()
            .anyMatch(event -> event.step().equals("done")));
        final List<String> ended = ends(journal).stream()
            .map(event -> event.step() + " " + event.outcome())
            .toList();
        Assert.assertEquals(ended.toString(), 2, ended.stream().filter("work COMPLETED"::equals).count());
        Assert.assertTrue(ended.toString(), ended.contains("together AGGREGATED"));
        Assert.assertTrue(ended.toString(), ended.contains("done COMPLETED"));
    }

    @Test
    public void aStepThatWaitsSaysSo_andGoesOnLater() {
        register(Pipelite.defineFlow("payment")
            .fromSource("queue://payment")
            .process("pay", (exchange, contribution) -> { })
            .build());
        register(Pipelite.defineFlow("shipping")
            .fromSource("queue://shipping")
            .barrier("paid", b -> b.await("queue://payment", c -> c.headerName("order-id"))
                .timeout(Duration.ofMinutes(5)))
            .process("ship", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = record(RecordingOptions.defaults().withStepEvents(true));

        supplyOrder("shipping");
        await(journal, 2);
        supplyOrder("payment");

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> ends(journal).stream()
            .anyMatch(event -> event.step().equals("ship")));
        Assert.assertEquals(List.of("paid WAITING", "paid COMPLETED", "ship COMPLETED"), ends(journal).stream()
            .filter(event -> event.flowName().equals("shipping"))
            .map(event -> event.step() + " " + event.outcome())
            .toList());
    }

    @Test
    public void sendingToAQueueIsNotAStepOfItsSource() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .wireTap("tap", "queue://audit")
            .process("charge", (exchange, contribution) -> { })
            .build());
        register(Pipelite.defineFlow("audit")
            .fromSource("queue://audit")
            .process("note", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = record(RecordingOptions.defaults().withStepEvents(true));

        supply("orders", "order-1");

        await(journal, 6);
        Assert.assertEquals(List.of("tap", "charge"), ends(journal).stream()
            .filter(event -> event.flowName().equals("orders"))
            .map(StepEvent::step)
            .toList());
    }

    @Test
    public void aSourceThatPollsIsNotAStep_alsoWhenItsFirstStepIsRetried() {
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        final AtomicInteger attempts = new AtomicInteger();
        register(Pipelite.defineFlow("ticks")
            .fromSource("time://ticks?period=1&timeUnit=HOURS")
            .process("look", (exchange, contribution) -> {
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("not yet");
                }
            })
            .withRetry(retry -> retry.maxAttempts(3).onErrorChannel(errors -> errors.toDLQ()))
            .build());
        final ExecutionJournal journal = record(RecordingOptions.defaults().withStepEvents(true));

        final List<StepEvent> events = await(journal, 4);

        Assert.assertEquals(List.of("STARTED look null", "ENDED look FAILED",
            "STARTED look null", "ENDED look COMPLETED"), described(events));
    }

    @Test
    public void aListenerIsToldOfTheSteps_evenIfItFails() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = record(RecordingOptions.defaults().withStepEvents(true));
        final List<String> told = new CopyOnWriteArrayList<>();
        journal.addListener(new ExecutionListener() {
            @Override
            public void onEvent(ExecutionEvent event) {
            }

            @Override
            public void onStep(StepEvent event) {
                told.add(event.type() + " " + event.step());
                throw new IllegalStateException("the listener failed");
            }
        });

        supply("orders", "order-1");

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> told.size() == 2);
        Assert.assertEquals(List.of("STARTED charge", "ENDED charge"), told);
    }

    @Test
    public void theStepsAreNotRecordedUnlessAskedFor() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = record(RecordingOptions.defaults());

        supply("orders", "order-1");

        Assert.assertThrows(IllegalStateException.class, () -> journal.stepEventsAfter(0, 10));
        Assert.assertThrows(IllegalStateException.class, journal::lastStepSequence);
        Assert.assertThrows(IllegalArgumentException.class,
            () -> RecordingOptions.defaults().withStepExchanges(true));
    }

    private void register(FlowDefinition flow) {
        context.registerFlowDefinition(flow);
    }

    private ExecutionJournal record(RecordingOptions options) {
        final ExecutionJournal journal = subject.recordExecutions(options);
        context.start();
        return journal;
    }

    private void supply(String flow, Object payload) {
        context.supplyExchange("queue://" + flow, context.createExchange(payload));
    }

    private void supplyOrder(String flow) {
        final Exchange exchange = context.createExchange(flow);
        exchange.putHeader("order-id", "1");
        context.supplyExchange("queue://" + flow, exchange);
    }

    private static List<StepEvent> await(ExecutionJournal journal, int number) {
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> journal.stepEventsAfter(0, 100).events().size() >= number);
        return journal.stepEventsAfter(0, 100).events();
    }

    private static List<StepEvent> ends(ExecutionJournal journal) {
        return journal.stepEventsAfter(0, 100).events().stream()
            .filter(event -> event.type() == ExecutionEventType.ENDED)
            .toList();
    }

    private static List<String> described(List<StepEvent> events) {
        return events.stream()
            .map(event -> event.type() + " " + event.step() + " " + event.outcome())
            .toList();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

}
