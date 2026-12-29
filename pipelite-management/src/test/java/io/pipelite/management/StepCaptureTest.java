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
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.core.flow.execution.inbox.SegmentedLogDurableInboxProvider;
import io.pipelite.dsl.Exchange;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

public class StepCaptureTest {

    private static final StepCapture GENEROUS = new StepCapture(Duration.ofMinutes(5), 100, 10_000);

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
    public void onlyTheStepsOfTheCapturedFlowCopyTheirData() {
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
        Assert.assertEquals(1, status.exchanges());
        Assert.assertEquals(GENEROUS, status.limits());
        Assert.assertNotNull(status.since());
        Assert.assertEquals(Optional.empty(), journal.findStepCapture("audit"));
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
    public void turnedOnWhileAStepRuns_itStartsFromTheNextOne() throws InterruptedException {
        register(waitingAtCharge());
        final ExecutionJournal journal = recordSteps();

        supply("orders", "order-1");
        Assert.assertTrue(entered.await(10, TimeUnit.SECONDS));
        journal.captureStepExchanges("orders", GENEROUS);
        release.countDown();

        Assert.assertEquals(List.of("-", "-", "charged", "charged"), payloads(await(journal, 4), "orders"));
    }

    @Test
    public void itEndsByItselfWhenItsDurationIsOver() throws InterruptedException {
        register(waitingAtCharge());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", new StepCapture(Duration.ofSeconds(1), 100, 10_000));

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
    public void itTakesNoMoreExchangesThanAllowed_andFollowsTheOnesItTook() {
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        final AtomicInteger attempts = new AtomicInteger();
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> {
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("not yet");
                }
            })
            .process("ship", (exchange, contribution) -> { })
            .withRetry(retry -> retry.maxAttempts(3).onErrorChannel(errors -> errors.toDLQ()))
            .build());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", new StepCapture(Duration.ofMinutes(5), 1, 10_000));

        supply("orders", "order-1");
        // the failed attempt, and then the retry of the same exchange
        await(journal, 6);
        supply("orders", "order-2");

        final List<StepEvent> events = await(journal, 10);
        Assert.assertEquals(List.of("order-1", "order-1", "order-1", "order-1", "order-1", "order-1",
            "-", "-", "-", "-"), payloads(events, "orders"));
        Assert.assertEquals(2, events.get(2).attempt());
        final StepCaptureStatus status = journal.findStepCapture("orders").orElseThrow();
        Assert.assertEquals(StepCaptureEnd.EXCHANGES_REACHED, status.end());
        Assert.assertEquals(1, status.exchanges());
    }

    @Test
    public void theLimitOfExchangesHoldsWithManyWorkers() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders", (SourceConcurrencyConfigurer c) -> c.concurrency(4))
            .process("charge", (exchange, contribution) -> { })
            .process("ship", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", new StepCapture(Duration.ofMinutes(5), 5, 10_000));

        for (int i = 0; i < 40; i++) {
            supply("orders", "order-" + i);
        }

        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> journal.stepEventsAfter(0, 1000).events().size() == 160);
        final Map<String, Long> copiesByExchange = journal.stepEventsAfter(0, 1000).events().stream()
            .filter(event -> event.exchange() != null)
            .collect(Collectors.groupingBy(event -> event.lineage().exchangeId(), Collectors.counting()));
        Assert.assertEquals(5, copiesByExchange.size());
        // the start and the end of both steps
        Assert.assertEquals(Set.of(4L), Set.copyOf(copiesByExchange.values()));
    }

    @Test
    public void theElementsOfASplitAreExchangesOfTheirOwn() {
        register(Pipelite.defineFlow("batch")
            .fromSource("queue://batch")
            .split("each")
            .process("work", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("batch", new StepCapture(Duration.ofMinutes(5), 2, 10_000));

        supply("batch", List.of("a", "b", "c"));

        final List<StepEvent> events = await(journal, 8);
        Assert.assertEquals(List.of("work a", "work a"), events.stream()
            .filter(event -> event.step().equals("work") && event.exchange() != null)
            .map(event -> event.step() + " " + event.exchange().payload().text().replace("\"", ""))
            .toList());
        Assert.assertEquals(2, journal.findStepCapture("batch").orElseThrow().exchanges());
    }

    @Test
    public void aCopyLargerThanAllowedIsNotKept_andTheCaptureGoesOn() {
        register(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = recordSteps();
        journal.captureStepExchanges("orders", new StepCapture(Duration.ofMinutes(5), 100, 200));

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
        final StepCapture one = new StepCapture(Duration.ofMinutes(5), 1, 10_000);
        journal.captureStepExchanges("orders", one);
        supply("orders", "order-1");
        await(journal, 4);
        Assert.assertFalse(journal.findStepCapture("orders").orElseThrow().isOn());

        journal.captureStepExchanges("orders", one);
        Assert.assertTrue(journal.findStepCapture("orders").orElseThrow().isOn());
        Assert.assertEquals(0, journal.findStepCapture("orders").orElseThrow().exchanges());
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
        Assert.assertThrows(IllegalArgumentException.class, () -> new StepCapture(Duration.ZERO, 1, 1));
        Assert.assertThrows(IllegalArgumentException.class, () -> new StepCapture(Duration.ofDays(2), 1, 1));
        Assert.assertThrows(IllegalArgumentException.class, () -> new StepCapture(minute, 0, 1));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> new StepCapture(minute, StepCapture.MAX_EXCHANGES + 1, 1));
        Assert.assertThrows(IllegalArgumentException.class, () -> new StepCapture(minute, 1, 0));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> new StepCapture(minute, 1, StepCapture.MAX_CHARACTERS + 1));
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
