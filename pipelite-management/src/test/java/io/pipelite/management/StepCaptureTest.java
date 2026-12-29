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
import io.pipelite.core.flow.execution.deadletter.DeadLetterFilter;
import io.pipelite.core.flow.execution.deadletter.FileDeadLetterQueueRepository;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.core.flow.execution.inbox.SegmentedLogDurableInboxProvider;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.aggregate.TimeoutAction;
import io.pipelite.dsl.definition.FlowDefinition;
import io.pipelite.dsl.definition.SourceConcurrencyConfigurer;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

public class StepCaptureTest {

    private static final StepCapture GENEROUS = new StepCapture(Duration.ofMinutes(5), 100, 100, 10_000);

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    // every payload that is rendered
    private final List<Object> rendered = new CopyOnWriteArrayList<>();

    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @Before
    public void setup() throws Exception {
        context.setDurableInboxProvider(new SegmentedLogDurableInboxProvider(folder.newFolder("inbox").toPath(),
            new DistributedIdentityGeneratorImpl()));
        subject.addPayloadRenderer(payload -> {
            rendered.add(payload);
            return Optional.empty();
        });
    }

    @After
    public void tearDown() {
        release.countDown();
        context.stop();
    }

    @Test
    public void onlyTheExecutionsThatStartAtTheFlowCopyTheirData() {
        register(twoSteps("orders"));
        register(twoSteps("audit"));
        final ExecutionJournal journal = recordSteps();
        Assert.assertEquals(Optional.empty(), journal.findStepCapture("orders"));

        journal.captureStepExchanges("orders", GENEROUS);
        supply("audit", "audit-1");
        supply("orders", "order-1");

        final List<StepEvent> events = await(journal, 8);
        Assert.assertEquals(List.of("order-1", "order-1!", "order-1!", "order-1!!"),
            payloads(events, "orders"));
        Assert.assertEquals(List.of("-", "-", "-", "-"), payloads(events, "audit"));
        Assert.assertEquals(List.of("order-1", "order-1!", "order-1!", "order-1!!"), rendered);

        final StepCaptureStatus status = journal.findStepCapture("orders").orElseThrow();
        Assert.assertTrue(status.isOn());
        Assert.assertNull(status.end());
        Assert.assertEquals(1, status.executions());
        Assert.assertEquals(0, status.stepsLeftOut());
        Assert.assertEquals(GENEROUS, status.limits());
        Assert.assertNotNull(status.since());
        Assert.assertEquals(Optional.empty(), journal.findStepCapture("audit"));
    }

    @Test
    public void anExecutionIsCapturedInAllTheFlowsItPassesThrough() {
        register(handingOver("orders", "billing"));
        register(handingOver("billing", "shipping"));
        register(twoSteps("shipping"));
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", GENEROUS);

        supply("orders", "order-1");

        final List<StepEvent> events = await(journal, 12);
        Assert.assertTrue(events.stream().allMatch(event -> event.exchange() != null));
        Assert.assertEquals(List.of("order-1!!", "order-1!!!", "order-1!!!", "order-1!!!!"),
            payloads(events, "shipping"));
        Assert.assertEquals(1, events.stream().map(event -> event.lineage().executionId()).distinct().count());
        Assert.assertEquals(1, journal.findStepCapture("orders").orElseThrow().executions());
    }

    @Test
    public void anExecutionThatOnlyPassesThroughTheFlowIsNotTaken() {
        register(handingOver("orders", "billing"));
        register(twoSteps("billing"));
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("billing", GENEROUS);

        supply("orders", "order-1");

        Assert.assertTrue(await(journal, 8).stream().allMatch(event -> event.exchange() == null));
        Assert.assertTrue(rendered.isEmpty());
        Assert.assertEquals(0, journal.findStepCapture("billing").orElseThrow().executions());

        supply("billing", "bill-1");
        Assert.assertEquals(List.of("-", "-", "-", "-", "bill-1", "bill-1!", "bill-1!", "bill-1!!"),
            payloads(await(journal, 12), "billing"));
        Assert.assertEquals(1, journal.findStepCapture("billing").orElseThrow().executions());
    }

    @Test
    public void anExchangeSubmittedToTheFlowStartsAnExecution() {
        register(twoSteps("orders"));
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", GENEROUS);

        subject.submitExchange("orders", context.createExchange("order-1"));

        Assert.assertEquals(List.of("order-1", "order-1!", "order-1!", "order-1!!"),
            payloads(await(journal, 4), "orders"));
        Assert.assertEquals(1, journal.findStepCapture("orders").orElseThrow().executions());
    }

    @Test
    public void turnedOff_theStepsAreRecordedWithoutTheirData() {
        register(twoSteps("orders"));
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", GENEROUS);
        supply("orders", "order-1");
        await(journal, 4);

        journal.stopCapturingStepExchanges("orders");
        journal.stopCapturingStepExchanges("orders");
        supply("orders", "order-2");

        final List<StepEvent> events = await(journal, 8);
        Assert.assertEquals(List.of("order-1", "order-1!", "order-1!", "order-1!!", "-", "-", "-", "-"),
            payloads(events, "orders"));
        Assert.assertEquals("ENDED ship COMPLETED", described(events.get(7)));
        Assert.assertNotNull(events.get(7).duration());
        final StepCaptureStatus status = journal.findStepCapture("orders").orElseThrow();
        Assert.assertFalse(status.isOn());
        Assert.assertEquals(StepCaptureEnd.STOPPED, status.end());
    }

    @Test
    public void aStepThatStartedWhileItWasOnHasBothItsSides() throws InterruptedException {
        register(waitingAtCharge());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", GENEROUS);

        supply("orders", "order-1");
        Assert.assertTrue(entered.await(10, TimeUnit.SECONDS));
        journal.stopCapturingStepExchanges("orders");
        release.countDown();

        Assert.assertEquals(List.of("order-1", "charged", "-", "-"), payloads(await(journal, 4), "orders"));
    }

    @Test
    public void anExecutionThatStartedBeforeItWasTurnedOnIsNotTaken() throws InterruptedException {
        register(waitingAtCharge());
        final ExecutionJournal journal = recordSteps();

        supply("orders", "order-1");
        Assert.assertTrue(entered.await(10, TimeUnit.SECONDS));
        journal.captureStepExchanges("orders", GENEROUS);
        release.countDown();

        Assert.assertEquals(List.of("-", "-", "-", "-"), payloads(await(journal, 4), "orders"));
        Assert.assertEquals(0, journal.findStepCapture("orders").orElseThrow().executions());
    }

    @Test
    public void itEndsByItselfWhenItsDurationIsOver() throws InterruptedException {
        register(waitingAtCharge());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", new StepCapture(Duration.ofSeconds(1), 100, 100, 10_000));

        supply("orders", "order-1");
        Assert.assertTrue(entered.await(10, TimeUnit.SECONDS));
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> !journal.findStepCapture("orders").orElseThrow().isOn());
        release.countDown();

        Assert.assertEquals(List.of("order-1", "charged", "-", "-"), payloads(await(journal, 4), "orders"));
        Assert.assertEquals(StepCaptureEnd.DURATION_ELAPSED,
            journal.findStepCapture("orders").orElseThrow().end());
        journal.stopCapturingStepExchanges("orders");
        Assert.assertEquals(StepCaptureEnd.DURATION_ELAPSED,
            journal.findStepCapture("orders").orElseThrow().end());
    }

    @Test
    public void itTakesNoMoreExecutionsThanAllowed() {
        register(handingOver("orders", "billing"));
        register(twoSteps("billing"));
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", new StepCapture(Duration.ofMinutes(5), 1, 100, 10_000));

        supply("orders", "order-1");
        await(journal, 8);
        supply("orders", "order-2");

        final List<StepEvent> events = await(journal, 16);
        Assert.assertEquals(List.of("order-1!", "order-1!!", "order-1!!", "order-1!!!", "-", "-", "-", "-"),
            payloads(events, "billing"));
        final StepCaptureStatus status = journal.findStepCapture("orders").orElseThrow();
        Assert.assertEquals(StepCaptureEnd.EXECUTIONS_REACHED, status.end());
        Assert.assertEquals(1, status.executions());
    }

    @Test
    public void theRetryOfATakenExecutionIsCaptured_alsoWhenNoMoreAreTaken() {
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        final AtomicInteger attempts = new AtomicInteger();
        register(handingOver("orders", "billing"));
        register(Pipelite.defineFlow("billing")
            .fromSource("queue://billing")
            .process("bill", (exchange, contribution) -> {
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("not yet");
                }
            })
            .withRetry(retry -> retry.maxAttempts(3).onErrorChannel(errors -> errors.toDLQ()))
            .build());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", new StepCapture(Duration.ofMinutes(5), 1, 100, 10_000));

        supply("orders", "order-1");

        // the two steps of the first flow, the failed attempt of the second, and the retry
        final List<StepEvent> events = await(journal, 8);
        Assert.assertTrue(events.stream().allMatch(event -> event.exchange() != null));
        Assert.assertEquals(2, events.stream().filter(event -> event.attempt() == 2).count());
    }

    @Test
    public void theLimitOfExecutionsHoldsWithManyWorkers() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders", (SourceConcurrencyConfigurer c) -> c.concurrency(4))
            .process("charge", (exchange, contribution) -> { })
            .process("ship", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", new StepCapture(Duration.ofMinutes(5), 5, 100, 10_000));

        for (int i = 0; i < 40; i++) {
            supply("orders", "order-" + i);
        }

        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> journal.stepEventsAfter(0, 1000).events().size() == 160);
        final Map<String, Long> copiesByExecution = journal.stepEventsAfter(0, 1000).events().stream()
            .filter(event -> event.exchange() != null)
            .collect(Collectors.groupingBy(event -> event.lineage().executionId(), Collectors.counting()));
        Assert.assertEquals(5, copiesByExecution.size());
        // the start and the end of both steps
        Assert.assertEquals(Set.of(4L), Set.copyOf(copiesByExecution.values()));
    }

    @Test
    public void whatOneExecutionCopiesIsBounded_andWhatIsLeftOutSaysSo() {
        register(Pipelite.defineFlow("batch")
            .fromSource("queue://batch")
            .split("each")
            .process("work", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("batch", new StepCapture(Duration.ofMinutes(5), 2, 3, 10_000));

        supply("batch", List.of("a", "b", "c", "d", "e"));

        // the split, and then the split and the work of each element: 11 steps, of which 3 have their data
        final List<StepEvent> events = await(journal, 22);
        Assert.assertTrue(events.stream().allMatch(event -> event.exchange() != null));
        Assert.assertEquals(6, events.stream().filter(event -> event.exchange().payload().isShown()).count());
        final List<StepExchange> leftOut = events.stream()
            .map(StepEvent::exchange)
            .filter(exchange -> !exchange.payload().isShown())
            .toList();
        Assert.assertEquals(16, leftOut.size());
        Assert.assertTrue(leftOut.stream().allMatch(exchange -> exchange.headers().isEmpty()
            && exchange.payload().text() == null
            && exchange.payload().notShownReason().contains("3 steps")));
        Assert.assertEquals(8, journal.findStepCapture("batch").orElseThrow().stepsLeftOut());

        // each execution has its own bound
        supply("batch", List.of("f"));
        Assert.assertTrue(await(journal, 28).subList(22, 28).stream()
            .allMatch(event -> event.exchange().payload().isShown()));
        Assert.assertEquals(8, journal.findStepCapture("batch").orElseThrow().stepsLeftOut());
        Assert.assertEquals(2, journal.findStepCapture("batch").orElseThrow().executions());
    }

    @Test
    public void whatAnAggregateReleasesIsFollowedIfOneOfItsExecutionsIs() {
        context.setAggregateRepository(new AggregateInMemoryRepository());
        register(handingOver("elsewhere", "join"));
        register(handingOver("orders", "join"));
        register(Pipelite.defineFlow("join")
            .fromSource("queue://join")
            .aggregate("collect", a -> a.expect(2).timeout(Duration.ofMinutes(5)).onTimeout(TimeoutAction.RELEASE))
            .process("done", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", GENEROUS);

        // the first contribution is of the execution that is not taken: what is released has its execution id
        supply("elsewhere", "a");
        await(journal, 6);
        supply("orders", "b");

        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> journal.stepEventsAfter(0, 100).events().stream()
                .anyMatch(event -> event.step().equals("done") && event.type() == ExecutionEventType.ENDED));
        final List<StepEvent> events = journal.stepEventsAfter(0, 100).events();
        final List<StepEvent> done = events.stream().filter(event -> event.step().equals("done")).toList();
        Assert.assertEquals("[\"a!\",\"b!\"]", done.get(0).exchange().payload().text());
        Assert.assertEquals(1, done.get(0).lineage().relatedExecutionIds().size());
        Assert.assertTrue(events.stream()
            .filter(event -> event.flowName().equals("elsewhere"))
            .allMatch(event -> event.exchange() == null));
        // the arrival of the execution that is not taken
        Assert.assertNull(events.stream()
            .filter(event -> event.flowName().equals("join"))
            .findFirst()
            .orElseThrow()
            .exchange());
    }

    @Test
    public void whatGoesOnAfterABarrierIsCaptured() {
        context.setBarrierRepository(new BarrierInMemoryRepository());
        register(Pipelite.defineFlow("ship-order")
            .fromSource("queue://ship-order")
            .barrier("payment", b -> b
                .await("queue://payments", c -> c.headerName("order-id"))
                .timeout(Duration.ofMinutes(5)))
            .process("ship", (exchange, contribution) -> { })
            .build());
        register(twoSteps("payments"));
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("ship-order", GENEROUS);

        supply("ship-order", "order-1", "order-id", "1");
        await(journal, 2);
        supply("payments", "payment-1", "order-id", "1");

        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> journal.stepEventsAfter(0, 100).events().stream()
                .anyMatch(event -> event.step().equals("ship") && event.flowName().equals("ship-order")
                    && event.type() == ExecutionEventType.ENDED && event.outcome() == ExecutionOutcome.COMPLETED
                    && event.exchange() != null));
        final List<StepEvent> events = journal.stepEventsAfter(0, 100).events();
        Assert.assertTrue(events.stream()
            .allMatch(event -> (event.exchange() != null) == event.flowName().equals("ship-order")));
    }

    @Test
    public void theResubmissionOfATakenExecutionFromTheDeadLetterQueueIsCaptured() throws Exception {
        context.setDeadLetterQueueRepository(new FileDeadLetterQueueRepository(folder.newFolder("dlq").toPath()));
        final AtomicBoolean failing = new AtomicBoolean(true);
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> {
                if (failing.getAndSet(false)) {
                    throw new IllegalStateException("not yet");
                }
            })
            .withErrorChannel(errors -> errors.toDLQ())
            .build());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", new StepCapture(Duration.ofMinutes(5), 1, 100, 10_000));
        supply("orders", "order-1");
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).total() == 1);

        subject.resubmitDeadLetter(subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).items().get(0).id());

        Assert.assertEquals(List.of("order-1", "order-1", "order-1", "order-1"),
            payloads(await(journal, 4), "orders"));
    }

    @Test
    public void aCopyLargerThanAllowedIsNotKept_andTheCaptureGoesOn() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", new StepCapture(Duration.ofMinutes(5), 100, 100, 200));

        final Exchange largePayload = context.createExchange("x".repeat(201));
        largePayload.putHeader("tenant", "acme");
        context.supplyExchange("queue://orders", largePayload);
        await(journal, 2);
        final Exchange largeHeaders = context.createExchange("small");
        largeHeaders.putHeader("tenant", "y".repeat(201));
        context.supplyExchange("queue://orders", largeHeaders);
        await(journal, 4);
        // larger together
        final Exchange largeBoth = context.createExchange("x".repeat(150));
        largeBoth.putHeader("tenant", "y".repeat(100));
        context.supplyExchange("queue://orders", largeBoth);
        await(journal, 6);
        supply("orders", "small");

        final List<StepEvent> events = await(journal, 8);
        final StepExchange overPayload = events.get(1).exchange();
        Assert.assertEquals("acme", overPayload.headers().get("tenant"));
        Assert.assertNull(overPayload.payload().text());
        Assert.assertTrue(overPayload.payload().notShownReason().contains("larger than 200"));
        Assert.assertEquals(String.class.getName(), overPayload.payload().javaType());
        final StepExchange overHeaders = events.get(3).exchange();
        Assert.assertTrue(overHeaders.headers().isEmpty());
        Assert.assertTrue(overHeaders.payload().notShownReason().contains("larger than 200"));
        Assert.assertFalse(events.get(5).exchange().payload().isShown());
        Assert.assertEquals("small", events.get(7).exchange().payload().text());
        Assert.assertTrue(journal.findStepCapture("orders").orElseThrow().isOn());
    }

    @Test
    public void theExchangeMaskAppliesWhenTheDataIsRead() {
        register(twoSteps("orders"));
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", GENEROUS);
        supply("orders", "card 4111");
        await(journal, 4);

        subject.setExchangeMask(new ExchangeMask() {
            @Override
            public String payload(RenderedPayload payload) {
                return payload.text().replace("4111", "****");
            }
        });

        Assert.assertEquals("card ****", journal.stepEventsAfter(0, 10).events().get(0).exchange().payload().text());
    }

    @Test
    public void whatCopyingTheDataTakesIsNotTimeOfTheStep() {
        subject.addPayloadRenderer(payload -> {
            pause(500);
            return Optional.empty();
        });
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", GENEROUS);

        supply("orders", "order-1");

        Assert.assertTrue(await(journal, 2).get(1).duration().toMillis() < 500);
    }

    @Test
    public void turningItOnAgainStartsOver() {
        register(twoSteps("orders"));
        final ExecutionJournal journal = recordSteps();
        final StepCapture one = new StepCapture(Duration.ofMinutes(5), 1, 100, 10_000);
        journal.captureStepExchanges("orders", one);
        supply("orders", "order-1");
        await(journal, 4);
        Assert.assertFalse(journal.findStepCapture("orders").orElseThrow().isOn());

        journal.captureStepExchanges("orders", one);
        Assert.assertTrue(journal.findStepCapture("orders").orElseThrow().isOn());
        Assert.assertEquals(0, journal.findStepCapture("orders").orElseThrow().executions());
        supply("orders", "order-2");

        Assert.assertEquals("order-2!!", payloads(await(journal, 8), "orders").get(7));
    }

    @Test
    public void itIsAskedForAFlow_onAJournalThatRecordsTheStepsButNotAllTheirData() {
        register(twoSteps("orders"));
        final ExecutionJournal journal = recordSteps();

        Assert.assertThrows(IllegalArgumentException.class, () -> journal.captureStepExchanges("order", GENEROUS));
        Assert.assertThrows(IllegalArgumentException.class, () -> journal.stopCapturingStepExchanges("order"));
        Assert.assertThrows(IllegalArgumentException.class, () -> journal.findStepCapture("order"));
        journal.captureStepExchanges("orders", GENEROUS);
        journal.close();

        Assert.assertEquals(StepCaptureEnd.STOPPED, journal.findStepCapture("orders").orElseThrow().end());
        Assert.assertThrows(IllegalStateException.class, () -> journal.captureStepExchanges("orders", GENEROUS));
        final ExecutionJournal withoutSteps = subject.recordExecutions(RecordingOptions.defaults());
        Assert.assertThrows(IllegalStateException.class,
            () -> withoutSteps.captureStepExchanges("orders", GENEROUS));
        withoutSteps.close();
        final ExecutionJournal withEveryExchange = subject.recordExecutions(
            RecordingOptions.defaults().withStepEvents(true).withStepExchanges(true));
        Assert.assertThrows(IllegalStateException.class,
            () -> withEveryExchange.captureStepExchanges("orders", GENEROUS));
    }

    @Test
    public void theLimitsAreChecked() {
        final Duration minute = Duration.ofMinutes(1);
        Assert.assertThrows(IllegalArgumentException.class, () -> new StepCapture(Duration.ZERO, 1, 1, 1));
        Assert.assertThrows(IllegalArgumentException.class, () -> new StepCapture(Duration.ofDays(2), 1, 1, 1));
        Assert.assertThrows(IllegalArgumentException.class, () -> new StepCapture(minute, 0, 1, 1));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> new StepCapture(minute, StepCapture.MAX_EXECUTIONS + 1, 1, 1));
        Assert.assertThrows(IllegalArgumentException.class, () -> new StepCapture(minute, 1, 0, 1));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> new StepCapture(minute, 1, StepCapture.MAX_STEPS_PER_EXECUTION + 1, 1));
        Assert.assertThrows(IllegalArgumentException.class, () -> new StepCapture(minute, 1, 1, 0));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> new StepCapture(minute, 1, 1, StepCapture.MAX_CHARACTERS + 1));
    }

    // one step that adds to the payload, and then the other flow
    private static FlowDefinition handingOver(String name, String to) {
        return Pipelite.defineFlow(name)
            .fromSource("queue://" + name)
            .process("charge", (exchange, contribution) ->
                exchange.setOutputPayload(exchange.getInputPayloadAs(String.class) + "!"))
            .toSink("queue://" + to)
            .build();
    }

    private static FlowDefinition twoSteps(String name) {
        return Pipelite.defineFlow(name)
            .fromSource("queue://" + name)
            .process("charge", (exchange, contribution) ->
                exchange.setOutputPayload(exchange.getInputPayloadAs(String.class) + "!"))
            .process("ship", (exchange, contribution) ->
                exchange.setOutputPayload(exchange.getInputPayloadAs(String.class) + "!"))
            .build();
    }

    private FlowDefinition waitingAtCharge() {
        return Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                exchange.setOutputPayload("charged");
            })
            .process("ship", (exchange, contribution) -> { })
            .build();
    }

    private void register(FlowDefinition flow) {
        context.registerFlowDefinition(flow);
    }

    private ExecutionJournal recordSteps() {
        final ExecutionJournal journal =
            subject.recordExecutions(RecordingOptions.defaults().withStepEvents(true));
        context.start();
        return journal;
    }

    private void supply(String flow, Object payload) {
        context.supplyExchange("queue://" + flow, context.createExchange(payload));
    }

    private void supply(String flow, Object payload, String header, String value) {
        final Exchange exchange = context.createExchange(payload);
        exchange.putHeader(header, value);
        context.supplyExchange("queue://" + flow, exchange);
    }

    private static List<StepEvent> await(ExecutionJournal journal, int number) {
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> journal.stepEventsAfter(0, 100).events().size() >= number);
        return journal.stepEventsAfter(0, 100).events();
    }

    // the payload text of each step event of the flow, "-" where there is none
    private static List<String> payloads(List<StepEvent> events, String flow) {
        return events.stream()
            .filter(event -> event.flowName().equals(flow))
            .map(event -> event.exchange() == null ? "-" : event.exchange().payload().text())
            .toList();
    }

    private static String described(StepEvent event) {
        return event.type() + " " + event.step() + " " + event.outcome();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

}
