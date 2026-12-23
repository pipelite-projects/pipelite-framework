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

import io.pipelite.common.support.serialization.Base64ObjectSerializer;
import io.pipelite.core.Pipelite;
import io.pipelite.core.context.ConfigurablePipeliteContext;
import io.pipelite.core.exchange.internal.DistributedIdentityGeneratorImpl;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.flow.aggregate.AggregateInMemoryRepository;
import io.pipelite.core.flow.barrier.BarrierInMemoryRepository;
import io.pipelite.core.flow.execution.deadletter.DeadLetterFilter;
import io.pipelite.core.flow.execution.deadletter.DeadLetteredExchange;
import io.pipelite.core.flow.execution.deadletter.FileDeadLetterQueueRepository;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.core.flow.execution.inbox.SegmentedLogDurableInboxProvider;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.aggregate.TimeoutAction;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class DeadLetterResubmissionTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    private FileDeadLetterQueueRepository repository;

    private final List<String> seen = new CopyOnWriteArrayList<>();
    private final AtomicBoolean broken = new AtomicBoolean(true);

    @Before
    public void setup() throws Exception {
        repository = new FileDeadLetterQueueRepository(folder.newFolder("dlq").toPath());
        context.setDeadLetterQueueRepository(repository);
        context.setDurableInboxProvider(new SegmentedLogDurableInboxProvider(folder.newFolder("inbox").toPath(),
            new DistributedIdentityGeneratorImpl()));
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        context.setBarrierRepository(new BarrierInMemoryRepository());
        context.setBarrierScanPeriod(Duration.ofMillis(100));
        context.setAggregateRepository(new AggregateInMemoryRepository());
    }

    @After
    public void tearDown() {
        context.stop();
    }

    @Test
    public void theFailedStepRunsAgain_andTheStepsBeforeItDoNot() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("prepare", (exchange, contribution) -> {
                seen.add("prepare");
                exchange.putHeader("tenant", "acme");
                exchange.setOutputPayload("prepared");
            })
            .process("charge", (exchange, contribution) -> {
                failWhileBroken();
                seen.add("charge " + exchange.getInputPayload() + " " + exchange.expectHeader("tenant"));
            })
            .withErrorChannel(errors -> errors.toDLQ())
            .build());
        final ExecutionJournal journal = subject.recordExecutions(RecordingOptions.defaults());
        context.start();
        // what is hidden from who reads is not hidden from the flow
        subject.setExchangeMask(new ExchangeMask() {
            @Override
            public Object header(String name, Object value) {
                return "***";
            }
        });
        supply("orders", "order-1");
        final DeadLetter failed = awaitDeadLetter();

        broken.set(false);
        final String exchangeId = subject.resubmitDeadLetter(failed.summary().id()).orElseThrow();

        awaitNoDeadLetters();
        Assert.assertEquals(List.of("prepare", "charge prepared acme"), seen);
        Assert.assertEquals(failed.lineage().exchangeId(), exchangeId);
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> ends(journal).size() == 2);
        final ExecutionEvent again = ends(journal).get(1);
        Assert.assertEquals(failed.lineage(), again.lineage());
        Assert.assertEquals(1, again.attempt());
        Assert.assertEquals(ExecutionOutcome.COMPLETED, again.outcome());
        Assert.assertEquals("charge", again.lastStep());
    }

    @Test
    public void anEntryThatFailsAgainIsReplacedByANewOne() {
        register("orders", "charge");
        context.start();
        supply("orders", "order-1");
        final String first = awaitDeadLetter().summary().id();

        subject.resubmitDeadLetter(first).orElseThrow();

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> ids().size() == 1 && !ids().contains(first));
        Assert.assertEquals("order-1",
            subject.findDeadLetterPayload(ids().get(0)).orElseThrow().text());
    }

    @Test
    public void withoutErrorHandlingAnEntryThatFailsAgainStays() {
        final AtomicInteger attempts = new AtomicInteger();
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("charge failed");
            })
            .build());
        context.start();
        save("1a", "orders", "charge", "order-1");

        subject.resubmitDeadLetter("1a").orElseThrow();

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> attempts.get() == 1);
        // once that run is over the entry can be resubmitted again: it is still there
        Awaitility.await().atMost(10, TimeUnit.SECONDS).ignoreExceptions()
            .until(() -> subject.resubmitDeadLetter("1a").isPresent());
        Assert.assertEquals(List.of("1a"), ids());
    }

    @Test
    public void theAttemptsOfTheFlowAreCountedAgain() {
        final AtomicInteger attempts = new AtomicInteger();
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("charge failed");
            })
            .withRetry(retry -> retry.maxAttempts(2).onErrorChannel(errors -> errors.toDLQ()))
            .build());
        context.start();
        supply("orders", "order-1");
        final String first = awaitDeadLetter().summary().id();
        final int attemptsOfAMessage = attempts.get();

        subject.resubmitDeadLetter(first).orElseThrow();

        Awaitility.await().atMost(30, TimeUnit.SECONDS)
            .until(() -> ids().size() == 1 && !ids().contains(first));
        Assert.assertTrue(attemptsOfAMessage > 1);
        Assert.assertEquals(2 * attemptsOfAMessage, attempts.get());
    }

    @Test
    public void aFailureWithoutAStepStartsFromTheFirst() {
        register("orders", "charge");
        broken.set(false);
        context.start();
        save("1a", "orders", null, "order-1");

        subject.resubmitDeadLetter("1a").orElseThrow();

        awaitNoDeadLetters();
        Assert.assertEquals(List.of("charge order-1"), seen);
    }

    @Test
    public void aFlowThatPollsRunsItOnTheCallingThread() {
        context.registerFlowDefinition(Pipelite.defineFlow("ticks")
            .fromSource("time://ticks?period=1&timeUnit=HOURS")
            .process("charge", (exchange, contribution) -> {
                if ("order-1".equals(exchange.getInputPayload())) {
                    seen.add(Thread.currentThread().getName());
                }
            })
            .build());
        context.start();
        save("1a", "ticks", "charge", "order-1");

        subject.resubmitDeadLetter("1a").orElseThrow();

        Assert.assertEquals(List.of(Thread.currentThread().getName()), seen);
        Assert.assertEquals(List.of(), ids());
    }

    @Test
    public void theSameEntryCannotBeResubmittedTwiceAtOnce() {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> {
                reached.countDown();
                await(release);
            })
            .build());
        context.start();
        save("1a", "orders", "charge", "order-1");

        subject.resubmitDeadLetter("1a").orElseThrow();
        await(reached);

        final IllegalStateException refused =
            Assert.assertThrows(IllegalStateException.class, () -> subject.resubmitDeadLetter("1a"));
        Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("already being resubmitted"));
        // not removed until the run is over
        Assert.assertEquals(List.of("1a"), ids());
        release.countDown();
        awaitNoDeadLetters();
        Assert.assertFalse(subject.resubmitDeadLetter("1a").isPresent());
    }

    @Test
    public void anOrderedFlowRunsItInTheTurnOfItsKey() {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders", (SourceConcurrencyConfigurer c) -> c
                .concurrency(4)
                .orderedBy(k -> k.headerName("customer")))
            .process("charge", (exchange, contribution) -> {
                final String payload = exchange.getInputPayloadAs(String.class);
                if (payload.equals("running")) {
                    reached.countDown();
                    await(release);
                }
                seen.add(payload);
            })
            .build());
        context.start();
        final ExchangeImpl dead = (ExchangeImpl) context.createExchange("resubmitted");
        dead.putHeader("customer", "a");
        save("1a", "orders", "charge", dead);
        supplyFor("a", "running");
        await(reached);

        subject.resubmitDeadLetter("1a").orElseThrow();
        pause(Duration.ofMillis(300));
        Assert.assertEquals(List.of(), seen);
        release.countDown();

        awaitNoDeadLetters();
        // the key was let go: what comes after runs
        supplyFor("a", "after");
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> seen.size() == 3);
        Assert.assertEquals(List.of("running", "resubmitted", "after"), seen);
    }

    @Test
    public void theBarriersThatAwaitTheFlowAreToldHowTheNewRunWent() {
        register("payment", "charge");
        registerShipping();
        broken.set(false);
        context.start();
        final Exchange payment = context.createExchange("payment-1");
        payment.putHeader("order-id", "1");
        save("1a", "payment", "charge", (ExchangeImpl) payment);

        subject.resubmitDeadLetter("1a").orElseThrow();
        awaitNoDeadLetters();
        ship("1");

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> seen.contains("ship"));
    }

    @Test
    public void aFailureTheBarriersAlreadyRememberStays() {
        register("payment", "charge");
        registerShipping();
        context.start();
        final Exchange payment = context.createExchange("payment-1");
        payment.putHeader("order-id", "1");
        context.supplyExchange("queue://payment", payment);
        final String failed = awaitDeadLetter().summary().id();

        broken.set(false);
        subject.resubmitDeadLetter(failed).orElseThrow();
        awaitNoDeadLetters();
        ship("1");

        // the first outcome of a key is the one the barrier keeps, as for any other message with that key
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> seen.size() == 1);
        pause(Duration.ofMillis(300));
        Assert.assertEquals(List.of("charge payment-1"), seen);
    }

    @Test
    public void aWaitThatExpiredStartsAgain() {
        register("payment", "charge");
        context.registerFlowDefinition(Pipelite.defineFlow("shipping")
            .fromSource("queue://shipping")
            .barrier("paid", b -> b.await("queue://payment", c -> c.headerName("order-id"))
                .timeout(Duration.ofSeconds(1)))
            .process("ship", (exchange, contribution) -> seen.add("ship"))
            .build());
        context.start();
        final Exchange shipment = context.createExchange("shipment-1");
        shipment.putHeader("order-id", "1");
        context.supplyExchange("queue://shipping", shipment);
        final String expired = awaitDeadLetter().summary().id();

        subject.resubmitDeadLetter(expired).orElseThrow();

        // it waits again, then expires again: another entry
        Awaitility.await().atMost(20, TimeUnit.SECONDS).until(() -> ids().size() == 1 && !ids().contains(expired));
        Assert.assertEquals(List.of(), seen);
    }

    @Test
    public void whatAnAggregateGaveUpOnComesBackLateWhileItRemembersTheGroup() {
        context.registerFlowDefinition(Pipelite.defineFlow("batch")
            .fromSource("queue://batch")
            .aggregate("pair", a -> a.expect(2).timeout(Duration.ofSeconds(3)).onTimeout(TimeoutAction.DEAD_LETTER))
            .process("done", (exchange, contribution) -> seen.add("done"))
            .build());
        context.start();
        supply("batch", "order-1");
        final String expired = awaitDeadLetter().summary().id();

        subject.resubmitDeadLetter(expired).orElseThrow();

        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> ids().size() == 1 && !ids().contains(expired));
        Assert.assertTrue(subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).items().get(0).exceptionType()
            .endsWith("AggregateLateException"));
        Assert.assertEquals(List.of(), seen);
    }

    @Test
    public void whatCannotBeResubmittedIsRefused_andSaysWhy() {
        register("orders", "charge");
        save("not-started", "orders", "charge", "order-1");
        assertRefused("not-started", "has not started");
        context.start();

        Assert.assertFalse(subject.resubmitDeadLetter("unknown").isPresent());
        save("no-flow", "invoices", "charge", "order-1");
        assertRefused("no-flow", "no flow named 'invoices'");
        save("no-step", "orders", "print", "order-1");
        assertRefused("no-step", "has no step 'print'");
        final DeadLetteredExchange unreadable = DeadLetteredExchange.createNow("unreadable", "orders");
        unreadable.setExchangeData("bm90IGFuIGV4Y2hhbmdl", "base64");
        repository.save(unreadable);
        assertRefused("unreadable", "cannot be read back");
        // a refusal does not leave the entry taken
        assertRefused("no-step", "has no step 'print'");
        Assert.assertEquals(4, ids().size());

        context.setDeadLetterQueueRepository(entry -> { });
        Assert.assertThrows(UnsupportedOperationException.class, () -> subject.resubmitDeadLetter("no-step"));
    }

    private void registerShipping() {
        context.registerFlowDefinition(Pipelite.defineFlow("shipping")
            .fromSource("queue://shipping")
            .barrier("paid", b -> b.await("queue://payment", c -> c.headerName("order-id"))
                .timeout(Duration.ofMinutes(5)))
            .process("ship", (exchange, contribution) -> seen.add("ship"))
            .build());
    }

    private void ship(String orderId) {
        final Exchange shipment = context.createExchange("shipment-" + orderId);
        shipment.putHeader("order-id", orderId);
        context.supplyExchange("queue://shipping", shipment);
    }

    private void register(String flow, String step) {
        context.registerFlowDefinition(Pipelite.defineFlow(flow)
            .fromSource("queue://" + flow)
            .process(step, (exchange, contribution) -> {
                failWhileBroken();
                seen.add(step + " " + exchange.getInputPayload());
            })
            .withErrorChannel(errors -> errors.toDLQ())
            .build());
    }

    private void failWhileBroken() {
        if (broken.get()) {
            throw new IllegalStateException("broken");
        }
    }

    private void assertRefused(String id, String why) {
        final IllegalStateException refused =
            Assert.assertThrows(IllegalStateException.class, () -> subject.resubmitDeadLetter(id));
        Assert.assertTrue(refused.getMessage(), refused.getMessage().contains(why));
    }

    private void supply(String flow, Object payload) {
        context.supplyExchange("queue://" + flow, context.createExchange(payload));
    }

    private void supplyFor(String customer, String payload) {
        final Exchange exchange = context.createExchange(payload);
        exchange.putHeader("customer", customer);
        context.supplyExchange("queue://orders", exchange);
    }

    private void save(String id, String flow, String step, Object payload) {
        save(id, flow, step, (ExchangeImpl) context.createExchange(payload));
    }

    private void save(String id, String flow, String step, ExchangeImpl exchange) {
        final DeadLetteredExchange entry = DeadLetteredExchange.createNow(id, flow);
        entry.setFailedProcessor(step);
        entry.setExchangeData(new Base64ObjectSerializer().serializeObject(exchange), "base64");
        repository.save(entry);
    }

    private List<String> ids() {
        return subject.findDeadLetters(DeadLetterFilter.any(), 0, 100).items().stream()
            .map(DeadLetterSummary::id)
            .toList();
    }

    private DeadLetter awaitDeadLetter() {
        Awaitility.await().atMost(20, TimeUnit.SECONDS).until(() -> ids().size() == 1);
        return subject.findDeadLetter(ids().get(0)).orElseThrow();
    }

    private void awaitNoDeadLetters() {
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> ids().isEmpty());
    }

    private static List<ExecutionEvent> ends(ExecutionJournal journal) {
        return journal.eventsAfter(0, 1000).events().stream()
            .filter(event -> event.type() == ExecutionEventType.ENDED)
            .toList();
    }

    private static void await(CountDownLatch latch) {
        try {
            Assert.assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

}
