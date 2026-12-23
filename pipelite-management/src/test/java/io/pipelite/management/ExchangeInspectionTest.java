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
import io.pipelite.core.flow.execution.deadletter.DeadLetterFilter;
import io.pipelite.core.flow.execution.deadletter.FileDeadLetterQueueRepository;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.process.Processor;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class ExchangeInspectionTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @Before
    public void setup() {
        context.setDeadLetterQueueRepository(new FileDeadLetterQueueRepository(folder.getRoot().toPath()));
    }

    @After
    public void tearDown() {
        release.countDown();
        context.stop();
    }

    @Test
    public void aRunningExchangeIsReadAsTheStepItIsAtReceivedIt() {
        register("orders", (exchange, contribution) -> {
            exchange.putHeader("tenant", "acme");
            exchange.setOutputPayload("prepared");
        }, waiting());
        final ExecutionJournal journal = subject.recordExecutions(snapshots());
        context.start();
        supply("orders", "order-1");
        await(reached);

        final RunningExchange running = journal.runningExchanges().get(0);
        Assert.assertEquals("orders", running.flowName());
        Assert.assertEquals("second", running.step());
        Assert.assertEquals(1, running.attempt());

        final ExchangeSnapshot snapshot = journal.inspect(running.lineage().exchangeId()).orElseThrow();
        Assert.assertTrue(snapshot.isRunning());
        Assert.assertNull(snapshot.outcome());
        Assert.assertEquals("second", snapshot.step());
        Assert.assertEquals("acme", snapshot.headers().get("tenant"));
        Assert.assertEquals("java.lang.String", snapshot.payloadType());
        Assert.assertNotNull(snapshot.idempotencyKey());
        Assert.assertEquals("prepared",
            journal.inspectPayload(running.lineage().exchangeId()).orElseThrow().text());

        release.countDown();
        awaitNothingRunning(journal);
        Assert.assertFalse(journal.inspect(running.lineage().exchangeId()).isPresent());
        Assert.assertFalse(journal.inspectPayload(running.lineage().exchangeId()).isPresent());
    }

    @Test
    public void theLastRunsThatEndedCanStillBeRead_asManyAsAskedFor() {
        register("orders", nothing(), nothing());
        final ExecutionJournal journal = subject.recordExecutions(snapshots().keepingFinished(2));
        context.start();
        supply("orders", "order-1");
        supply("orders", "order-2");
        supply("orders", "order-3");
        final List<ExecutionEvent> ends = awaitEnds(journal, 3);

        Assert.assertFalse(journal.inspect(ends.get(0).lineage().exchangeId()).isPresent());
        final ExchangeSnapshot last = journal.inspect(ends.get(2).lineage().exchangeId()).orElseThrow();
        Assert.assertFalse(last.isRunning());
        Assert.assertNotNull(last.endedAt());
        Assert.assertEquals(ExecutionOutcome.COMPLETED, last.outcome());
        Assert.assertEquals("order-3",
            journal.inspectPayload(last.lineage().exchangeId()).orElseThrow().text());
        Assert.assertEquals("order-2",
            journal.inspectPayload(ends.get(1).lineage().exchangeId()).orElseThrow().text());
    }

    @Test
    public void anElementOfASplitIsAnExchangeOfItsOwn() {
        context.registerFlowDefinition(Pipelite.defineFlow("lines")
            .fromSource("queue://lines")
            .split("each")
            .process("work", waiting())
            .build());
        final ExecutionJournal journal = subject.recordExecutions(snapshots());
        context.start();
        context.supplyExchange("queue://lines", context.createExchange(List.of("line-1", "line-2")));
        await(reached);

        final List<RunningExchange> running = journal.runningExchanges();
        Assert.assertEquals(2, running.size());
        // the run that splits and its first element can start in the same instant: their order says nothing
        final RunningExchange element = running.stream()
            .filter(run -> "work".equals(run.step()))
            .findFirst()
            .orElseThrow();
        Assert.assertEquals("line-1", journal.inspectPayload(element.lineage().exchangeId()).orElseThrow().text());
    }

    @Test
    public void headersCanBeReadWhileTheStepChangesThem() {
        final CountDownLatch changed = new CountDownLatch(1);
        register("orders", nothing(), (exchange, contribution) -> {
            reached.countDown();
            for (int i = 0; i < 200; i++) {
                exchange.putHeader("h" + i, i);
                pause();
            }
            changed.countDown();
        });
        final ExecutionJournal journal = subject.recordExecutions(snapshots().keepingFinished(1));
        context.start();
        supply("orders", "order-1");
        await(reached);
        final String id = journal.runningExchanges().get(0).lineage().exchangeId();

        while (changed.getCount() > 0) {
            journal.inspect(id).orElseThrow();
        }

        awaitNothingRunning(journal);
        Assert.assertTrue(journal.inspect(id).orElseThrow().headers().containsKey("h199"));
    }

    @Test
    public void withoutSnapshotsTheExchangesAreNotKept() {
        final ExecutionJournal journal = subject.recordExecutions(RecordingOptions.defaults());

        Assert.assertThrows(IllegalStateException.class, journal::runningExchanges);
        Assert.assertThrows(IllegalStateException.class, () -> journal.inspect("1a"));
        Assert.assertThrows(IllegalStateException.class, () -> journal.inspectPayload("1a"));
        Assert.assertThrows(IllegalArgumentException.class, () -> RecordingOptions.defaults().keepingFinished(1));
        Assert.assertThrows(IllegalArgumentException.class, () -> snapshots().keepingFinished(-1));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> snapshots().keepingFinished(RecordingOptions.MAX_FINISHED + 1));
    }

    @Test
    public void theMaskHidesDataFromEverythingThatIsRead() {
        register("orders", (exchange, contribution) -> exchange.putHeader("card", "4111-0000"), (exchange, contribution) -> {
            throw new IllegalStateException("card 4111-0000 refused");
        });
        final ExecutionJournal journal = subject.recordExecutions(snapshots().keepingFinished(10));
        final List<ExecutionEvent> heard = new CopyOnWriteArrayList<>();
        journal.addListener(heard::add);
        context.start();
        supply("orders", "{\"card\":\"4111-0000\"}");
        final ExecutionEvent end = awaitEnds(journal, 1).get(0);
        awaitDeadLetter();
        final String id = end.lineage().exchangeId();
        Assert.assertEquals("card 4111-0000 refused", end.exceptionMessage());

        // set after the failure: it applies to what is read, whenever it happened
        PipeliteManagement.of(context).setExchangeMask(new ExchangeMask() {
            @Override
            public Object header(String name, Object value) {
                return name.equals("card") || name.equals("X-Idempotency-Key") ? "hidden" : value;
            }

            @Override
            public String payload(RenderedPayload payload) {
                return payload.text().replace("4111-0000", "****");
            }

            @Override
            public String failureText(String text) {
                return text.replace("4111-0000", "****");
            }
        });

        Assert.assertEquals("card **** refused", awaitEnds(journal, 1).get(0).exceptionMessage());

        final ExchangeSnapshot snapshot = journal.inspect(id).orElseThrow();
        Assert.assertEquals("hidden", snapshot.headers().get("card"));
        Assert.assertEquals("hidden", snapshot.idempotencyKey());
        Assert.assertEquals("{\"card\":\"****\"}", journal.inspectPayload(id).orElseThrow().text());

        final DeadLetterSummary summary = subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).items().get(0);
        Assert.assertEquals("card **** refused", summary.exceptionMessage());
        final DeadLetter deadLetter = subject.findDeadLetter(summary.id()).orElseThrow();
        Assert.assertEquals("hidden", deadLetter.headers().get("card"));
        Assert.assertEquals("hidden", deadLetter.idempotencyKey());
        Assert.assertTrue(deadLetter.stackTrace().contains("card **** refused"));
        Assert.assertFalse(deadLetter.stackTrace().contains("4111-0000"));
        Assert.assertEquals("{\"card\":\"****\"}",
            subject.findDeadLetterPayload(summary.id()).orElseThrow().text());
    }

    @Test
    public void aListenerIsToldWithTheMaskApplied() {
        register("orders", nothing(), (exchange, contribution) -> {
            throw new IllegalStateException("secret");
        });
        subject.setExchangeMask(new ExchangeMask() {
            @Override
            public String failureText(String text) {
                return "masked";
            }
        });
        final List<String> heard = new CopyOnWriteArrayList<>();
        final ExecutionJournal journal = subject.recordExecutions(RecordingOptions.defaults());
        journal.addListener(event -> {
            if (event.exceptionMessage() != null) {
                heard.add(event.exceptionMessage());
            }
        });
        context.start();
        supply("orders", "order-1");

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> !heard.isEmpty());
        Assert.assertEquals("masked", heard.get(0));
    }

    @Test
    public void aMaskThatFailsHidesEverything_andOneCanKeepAPayloadBack() {
        register("orders", (exchange, contribution) -> exchange.putHeader("tenant", "acme"), waiting());
        final ExecutionJournal journal = subject.recordExecutions(snapshots());
        context.start();
        supply("orders", "order-1");
        await(reached);
        final String id = journal.runningExchanges().get(0).lineage().exchangeId();

        subject.setExchangeMask(new ExchangeMask() {
            @Override
            public Object header(String name, Object value) {
                throw new IllegalStateException(String.valueOf(value));
            }

            @Override
            public String payload(RenderedPayload payload) {
                throw new IllegalStateException(payload.text());
            }
        });

        Assert.assertEquals("***", journal.inspect(id).orElseThrow().headers().get("tenant"));
        Assert.assertEquals("***", journal.inspect(id).orElseThrow().idempotencyKey());
        Assert.assertEquals(new RenderedPayload("java.lang.String", "text/plain", "***", null),
            journal.inspectPayload(id).orElseThrow());

        subject.setExchangeMask(new ExchangeMask() {
            @Override
            public String payload(RenderedPayload payload) {
                return null;
            }
        });

        final RenderedPayload kept = journal.inspectPayload(id).orElseThrow();
        Assert.assertFalse(kept.isShown());
        Assert.assertNull(kept.text());
        Assert.assertEquals("acme", journal.inspect(id).orElseThrow().headers().get("tenant"));
    }

    private static RecordingOptions snapshots() {
        return RecordingOptions.defaults().withExchangeSnapshots(true);
    }

    private void register(String name, Processor first, Processor second) {
        context.registerFlowDefinition(Pipelite.defineFlow(name)
            .fromSource("queue://" + name)
            .process("first", first)
            .process("second", second)
            .withErrorChannel(errors -> errors.toDLQ())
            .build());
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

    private void supply(String flow, Object payload) {
        final Exchange exchange = context.createExchange(payload);
        context.supplyExchange("queue://" + flow, exchange);
    }

    private static void await(CountDownLatch latch) {
        try {
            Assert.assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static void pause() {
        try {
            Thread.sleep(Duration.ofMillis(1).toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitNothingRunning(ExecutionJournal journal) {
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> journal.runningExchanges().isEmpty());
    }

    private void awaitDeadLetter() {
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).total() == 1);
    }

    private static List<ExecutionEvent> awaitEnds(ExecutionJournal journal, int number) {
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> ends(journal).size() == number);
        return ends(journal);
    }

    private static List<ExecutionEvent> ends(ExecutionJournal journal) {
        return journal.eventsAfter(0, 1000).events().stream()
            .filter(event -> event.type() == ExecutionEventType.ENDED)
            .toList();
    }

}
