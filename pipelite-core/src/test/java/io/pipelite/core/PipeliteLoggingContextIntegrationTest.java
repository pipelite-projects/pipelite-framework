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
import io.pipelite.core.flow.barrier.BarrierInMemoryRepository;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.core.flow.execution.inbox.SegmentedLogDurableInboxProvider;
import io.pipelite.core.exchange.internal.DistributedIdentityGeneratorImpl;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.definition.SourceConcurrencyConfigurer;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.MDC;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** The keys the framework keeps in the MDC while the steps of a flow run (issue #202). */
public class PipeliteLoggingContextIntegrationTest {

    private static final String EXECUTION_ID = "pipelite.executionId";
    private static final String EXCHANGE_ID = "pipelite.exchangeId";
    private static final String FLOW_NAME = "pipelite.flowName";
    private static final String STEP_NAME = "pipelite.stepName";

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final List<Map<String, String>> lines = new CopyOnWriteArrayList<>();

    @Before
    public void setup() throws Exception {
        context.setDurableInboxProvider(new SegmentedLogDurableInboxProvider(folder.newFolder("inbox").toPath(),
            new DistributedIdentityGeneratorImpl()));
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        context.setBarrierRepository(new BarrierInMemoryRepository());
        MDC.clear();
    }

    @After
    public void tearDown() {
        context.stop();
        MDC.clear();
    }

    @Test
    public void eachStepSaysWhichExecutionExchangeFlowAndStepItIs() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("validate", (exchange, contribution) -> log())
            .process("charge", (exchange, contribution) -> log())
            .build());
        context.start();

        supply("orders", "order-1");

        await(2);
        for (String key : List.of(EXECUTION_ID, EXCHANGE_ID, FLOW_NAME)) {
            Assert.assertNotNull(key, lines.get(0).get(key));
            Assert.assertEquals(key, lines.get(0).get(key), lines.get(1).get(key));
        }
        Assert.assertEquals("orders", lines.get(0).get(FLOW_NAME));
        Assert.assertEquals("validate", lines.get(0).get(STEP_NAME));
        Assert.assertEquals("charge", lines.get(1).get(STEP_NAME));
    }

    @Test
    public void theThreadThatSendsKeepsItsOwnKeys() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .process("charge", (exchange, contribution) -> log())
            .build());
        context.start();
        MDC.put("application", "mine");

        supply("orders", "order-1");

        Assert.assertEquals(Map.of("application", "mine"), MDC.getCopyOfContextMap());
        await(1);
    }

    @Test
    public void sendingToAnotherQueueDoesNotChangeTheKeysOfTheSender() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders")
            .wireTap("tap", "queue://audit")
            .process("charge", (exchange, contribution) -> log())
            .build());
        context.registerFlowDefinition(Pipelite.defineFlow("audit")
            .fromSource("queue://audit")
            .process("note", (exchange, contribution) -> log())
            .build());
        context.start();

        supply("orders", "order-1");

        await(2);
        Assert.assertEquals("orders", of("charge").get(FLOW_NAME));
        Assert.assertEquals("audit", of("note").get(FLOW_NAME));
        Assert.assertNotEquals(of("charge").get(EXCHANGE_ID), of("note").get(EXCHANGE_ID));
    }

    @Test
    public void aSourceThatPollsHasThemToo() {
        context.registerFlowDefinition(Pipelite.defineFlow("ticks")
            .fromSource("time://ticks?period=1&timeUnit=HOURS")
            .process("look", (exchange, contribution) -> log())
            .build());
        context.start();

        await(1);

        Assert.assertEquals("ticks", lines.get(0).get(FLOW_NAME));
        Assert.assertEquals("look", lines.get(0).get(STEP_NAME));
        Assert.assertNotNull(lines.get(0).get(EXECUTION_ID));
        Assert.assertNotNull(lines.get(0).get(EXCHANGE_ID));
    }

    @Test
    public void eachElementOfASplitAndWhatAnAggregateReleasesHaveTheirOwnExchangeId() {
        context.registerFlowDefinition(Pipelite.defineFlow("batch")
            .fromSource("queue://batch")
            .process("read", (exchange, contribution) -> log())
            .split("each")
            .process("work", (exchange, contribution) -> log())
            .aggregate("together")
            .process("done", (exchange, contribution) -> log())
            .build());
        context.start();

        supply("batch", List.of("a", "b"));

        await(4);
        final List<String> exchanges = lines.stream().map(line -> line.get(EXCHANGE_ID)).distinct().toList();
        Assert.assertEquals(exchanges.toString(), 4, exchanges.size());
        Assert.assertEquals(1, lines.stream().map(line -> line.get(EXECUTION_ID)).distinct().count());
        Assert.assertEquals(List.of("read", "work", "work", "done"),
            lines.stream().map(line -> line.get(STEP_NAME)).toList());
    }

    @Test
    public void aRetryOnTheWorkersOfAFlowHasThem() {
        final AtomicInteger attempts = new AtomicInteger();
        context.registerFlowDefinition(Pipelite.defineFlow("orders")
            .fromSource("queue://orders", (SourceConcurrencyConfigurer c) -> c.concurrency(3))
            .process("charge", (exchange, contribution) -> failTheFirstTime(attempts))
            .withRetry(retry -> retry.maxAttempts(3).onErrorChannel(errors -> errors.toDLQ()))
            .build());
        context.start();

        supply("orders", "order-1");

        await(2);
        Assert.assertEquals(lines.get(0), lines.get(1));
        Assert.assertEquals("charge", lines.get(1).get(STEP_NAME));
    }

    @Test
    public void aRetryOfASourceThatPollsHasThem() {
        final AtomicInteger attempts = new AtomicInteger();
        context.registerFlowDefinition(Pipelite.defineFlow("ticks")
            .fromSource("time://ticks?period=1&timeUnit=HOURS")
            .process("look", (exchange, contribution) -> failTheFirstTime(attempts))
            .withRetry(retry -> retry.maxAttempts(3).onErrorChannel(errors -> errors.toDLQ()))
            .build());
        context.start();

        await(2);

        Assert.assertEquals(lines.get(0), lines.get(1));
        Assert.assertEquals("ticks", lines.get(1).get(FLOW_NAME));
        Assert.assertEquals("look", lines.get(1).get(STEP_NAME));
    }

    @Test
    public void whatGoesOnAfterABarrierHasThem() {
        context.registerFlowDefinition(Pipelite.defineFlow("payment")
            .fromSource("queue://payment")
            .process("pay", (exchange, contribution) -> log())
            .build());
        context.registerFlowDefinition(Pipelite.defineFlow("shipping")
            .fromSource("queue://shipping")
            .process("prepare", (exchange, contribution) -> log())
            .barrier("paid", b -> b.await("queue://payment", c -> c.headerName("order-id"))
                .timeout(Duration.ofMinutes(5)))
            .process("ship", (exchange, contribution) -> log())
            .build());
        context.start();

        supplyOrder("shipping", "1");
        await(1);
        supplyOrder("payment", "1");

        await(3);
        for (String key : List.of(EXECUTION_ID, EXCHANGE_ID, FLOW_NAME)) {
            Assert.assertEquals(key, of("prepare").get(key), of("ship").get(key));
        }
        Assert.assertEquals("shipping", of("ship").get(FLOW_NAME));
    }

    private void log() {
        lines.add(MDC.getCopyOfContextMap());
    }

    private void failTheFirstTime(AtomicInteger attempts) {
        log();
        if (attempts.incrementAndGet() == 1) {
            throw new IllegalStateException("not yet");
        }
    }

    private Map<String, String> of(String step) {
        return lines.stream().filter(line -> step.equals(line.get(STEP_NAME))).findFirst().orElseThrow();
    }

    private void supply(String flow, Object payload) {
        context.supplyExchange("queue://" + flow, context.createExchange(payload));
    }

    private void supplyOrder(String flow, String orderId) {
        final Exchange exchange = context.createExchange(flow + "-" + orderId);
        exchange.putHeader("order-id", orderId);
        context.supplyExchange("queue://" + flow, exchange);
    }

    private void await(int number) {
        Awaitility.await().atMost(20, TimeUnit.SECONDS).until(() -> lines.size() >= number);
    }

}
