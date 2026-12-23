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
import io.pipelite.core.flow.execution.inbox.SegmentedLogDurableInboxProvider;
import io.pipelite.dsl.definition.SourceConcurrencyConfigurer;
import io.pipelite.dsl.definition.FlowDefinition;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import io.pipelite.core.flow.execution.deadletter.DeadLetterFilter;
import io.pipelite.core.flow.execution.deadletter.FileDeadLetterQueueRepository;

public class FlowControlTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final List<String> seen = new CopyOnWriteArrayList<>();

    private final CountDownLatch release = new CountDownLatch(1);

    private Path inbox;
    private ConfigurablePipeliteContext context;
    private PipeliteManagement subject;

    @Before
    public void setup() throws Exception {
        inbox = folder.newFolder("inbox").toPath();
        newContext();
    }

    @After
    public void tearDown() {
        release.countDown();
        context.stop();
    }

    @Test
    public void aStoppedFlowKeepsWhatReachesItUntilItIsStartedAgain_andTheOthersGoOn() throws Exception {
        context.registerFlowDefinition(recording("orders"));
        context.registerFlowDefinition(recording("invoices"));
        Assert.assertEquals(ContextState.STOPPED, subject.getContextState());
        Assert.assertEquals(FlowState.STOPPED, subject.getFlowState("orders"));
        context.start();
        Assert.assertEquals(ContextState.RUNNING, subject.getContextState());
        Assert.assertEquals(FlowState.RUNNING, subject.getFlowState("orders"));

        subject.stopFlow("orders");
        subject.stopFlow("orders");
        awaitState("orders", FlowState.STOPPED);
        send("orders", "order-1");
        send("orders", "order-2");
        send("invoices", "invoice-1");

        await(() -> seen.contains("invoices invoice-1"));
        Thread.sleep(200);
        Assert.assertEquals(List.of("invoices invoice-1"), seen);
        Assert.assertThrows(IllegalStateException.class,
            () -> subject.submitExchange("orders", context.createExchange("order-3")));

        subject.startFlow("orders");
        subject.startFlow("orders");
        awaitState("orders", FlowState.RUNNING);
        await(() -> seen.size() == 3);
        Assert.assertEquals(List.of("invoices invoice-1", "orders order-1", "orders order-2"), seen);
    }

    @Test
    public void aFlowIsStoppingUntilWhatItIsProcessingIsOver() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders", (SourceConcurrencyConfigurer c) -> c.concurrency(2))
            .process("charge", (exchange, contribution) -> {
                seen.add(exchange.getInputPayloadAs(String.class));
                awaitRelease();
            })
            .build());
        context.start();
        send("orders", "order-1");
        send("orders", "order-2");
        await(() -> seen.size() == 2);

        subject.stopFlow("orders");
        send("orders", "order-3");

        Assert.assertEquals(FlowState.STOPPING, subject.getFlowState("orders"));
        release.countDown();
        awaitState("orders", FlowState.STOPPED);
        Assert.assertEquals(2, seen.size());

        subject.startFlow("orders");
        await(() -> seen.size() == 3);
    }

    @Test
    public void aSourceThatPollsIsNotPolledWhileTheFlowIsStopped() throws Exception {
        final AtomicInteger ticks = new AtomicInteger();
        context.registerFlowDefinition(Pipelite.defineFlow("ticks")
            .fromSource("time://ticks?period=10&timeUnit=MILLISECONDS")
            .process("count", (exchange, contribution) -> ticks.incrementAndGet())
            .build());
        context.start();
        await(() -> ticks.get() > 0);

        subject.stopFlow("ticks");
        awaitState("ticks", FlowState.STOPPED);
        final int atStop = ticks.get();
        Thread.sleep(200);
        Assert.assertEquals(atStop, ticks.get());

        subject.startFlow("ticks");
        await(() -> ticks.get() > atStop);
    }

    @Test
    public void anEventSourceIsStoppedAndStartedAgain_andHandsNothingOverInBetween() {
        context.registerFlowDefinition(recording("orders", "bell://orders"));
        context.start();
        final BellChannelAdapter.Bell bell = BellChannelAdapter.bell;
        bell.ring("order-1");
        await(() -> seen.size() == 1);

        subject.stopFlow("orders");
        awaitState("orders", FlowState.STOPPED);
        Assert.assertEquals(1, bell.stops);
        Assert.assertThrows(IllegalStateException.class, () -> bell.ring("order-2"));

        subject.startFlow("orders");
        awaitState("orders", FlowState.RUNNING);
        Assert.assertEquals(2, bell.starts);
        bell.ring("order-3");
        await(() -> seen.size() == 2);
        Assert.assertEquals(List.of("orders order-1", "orders order-3"), seen);
    }

    @Test
    public void theRetriesOfAStoppedFlowWait() throws Exception {
        final AtomicInteger attempts = new AtomicInteger();
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("prepare", (exchange, contribution) -> { })
            .process("charge", (exchange, contribution) -> {
                if (attempts.incrementAndGet() == 1) {
                    // stopped before it fails, so that the retry finds the flow stopped whenever it comes
                    subject.stopFlow("orders");
                    throw new IllegalStateException("no credit");
                }
            })
            .withRetry(retry -> retry.maxAttempts(3).onErrorChannel(errors -> errors.toDLQ()))
            .build());
        context.start();

        send("orders", "order-1");
        awaitState("orders", FlowState.STOPPED);
        // retries are looked for every second
        Thread.sleep(2_500);
        Assert.assertEquals(1, attempts.get());

        subject.startFlow("orders");
        await(() -> attempts.get() == 2);
    }

    @Test
    public void whatAStoppedFlowThatPollsIsAskedToRunWaitsToo() throws Exception {
        final AtomicInteger attempts = new AtomicInteger();
        context.registerFlowDefinition(Pipelite.defineFlow("ticks")
            .fromSource("time://ticks?period=1&timeUnit=HOURS")
            .process("prepare", (exchange, contribution) -> { })
            .process("charge", (exchange, contribution) -> {
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("no credit");
                }
            })
            .withErrorChannel(errors -> errors.toDLQ())
            .build());
        context.start();
        await(() -> subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).total() == 1);
        final String id = subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).items().get(0).id();
        subject.stopFlow("ticks");
        awaitState("ticks", FlowState.STOPPED);

        // a source that polls has no queue: the resubmission is kept until the flow is started
        Assert.assertTrue(subject.resubmitDeadLetter(id).isPresent());
        Thread.sleep(200);
        Assert.assertEquals(1, attempts.get());

        subject.startFlow("ticks");
        await(() -> subject.findDeadLetters(DeadLetterFilter.any(), 0, 10).total() == 0);
        Assert.assertEquals(2, attempts.get());
    }

    @Test
    public void aSenderToAFullStoppedFlowWaits_untilTheContextStops_andTheInboxKeepsEverything() throws Exception {
        context.registerFlowDefinition(recording("orders"));
        context.start();
        subject.stopFlow("orders");
        final Thread sender = new Thread(() -> {
            for (int i = 0; i < 25; i++) {
                send("orders", "order-" + i);
            }
        });
        sender.start();
        sender.join(1_000);
        Assert.assertTrue(sender.isAlive());

        context.stop();
        sender.join(10_000);
        Assert.assertFalse(sender.isAlive());
        Assert.assertEquals(List.of(), seen);
        Assert.assertEquals(ContextState.STOPPED, subject.getContextState());

        newContext();
        context.registerFlowDefinition(recording("orders"));
        context.start();
        await(() -> seen.size() == 25);
        Assert.assertEquals("orders order-0", seen.get(0));
    }

    @Test
    public void whatCannotBeStoppedIsRefused() {
        context.registerFlowDefinition(recording("orders"));
        Assert.assertThrows(IllegalStateException.class, () -> subject.stopFlow("orders"));
        context.start();

        Assert.assertThrows(IllegalArgumentException.class, () -> subject.stopFlow("invoices"));
        Assert.assertThrows(IllegalArgumentException.class, () -> subject.getFlowState("retry-channel"));
    }

    private void newContext() {
        context = (ConfigurablePipeliteContext) Pipelite.createContext();
        context.setDurableInboxProvider(new SegmentedLogDurableInboxProvider(inbox,
            new DistributedIdentityGeneratorImpl()));
        context.setDeadLetterQueueRepository(new FileDeadLetterQueueRepository(inbox.resolveSibling("dlq")));
        subject = PipeliteManagement.of(context);
    }

    private FlowDefinition recording(String flowName) {
        return recording(flowName, "queue://" + flowName);
    }

    private FlowDefinition recording(String flowName, String url) {
        return Pipelite.defineFlow(flowName)
            .fromSource(url)
            .process("record", (exchange, contribution) ->
                seen.add(flowName + " " + exchange.getInputPayloadAs(String.class)))
            .build();
    }

    private void send(String queue, String payload) {
        context.supplyExchange("queue://" + queue, context.createExchange(payload));
    }

    private void awaitState(String flowName, FlowState state) {
        await(() -> subject.getFlowState(flowName) == state);
    }

    private static void await(java.util.concurrent.Callable<Boolean> condition) {
        Awaitility.await().atMost(15, TimeUnit.SECONDS).until(condition);
    }

    private void awaitRelease() {
        try {
            release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

}
