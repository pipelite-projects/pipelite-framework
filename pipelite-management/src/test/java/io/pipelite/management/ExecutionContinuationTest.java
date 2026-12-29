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
import io.pipelite.dsl.definition.FlowDefinition;
import io.pipelite.dsl.headers.ExecutionHeaders;
import io.pipelite.management.PipeChannelAdapter.PipeSinkConfigurer;
import io.pipelite.management.PipeChannelAdapter.PipeSourceConfigurer;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Issue #245: what the management module shows of an execution that goes on across an external system. */
public class ExecutionContinuationTest {

    private static final StepCapture GENEROUS = new StepCapture(Duration.ofMinutes(5), 100, 100, 10_000);

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    @Before
    public void setup() {
        PipeChannelAdapter.reset();
    }

    @After
    public void tearDown() {
        context.stop();
    }

    @Test
    public void theEventsAndTheLineageShowOneExecution() {
        register(sending("orders"));
        register(receiving("billing"));
        final ExecutionJournal journal = record();

        supply("orders", "order-1");

        final List<ExecutionEvent> events = events(journal, 4);
        final ExchangeLineage sender = started(events, "orders").lineage();
        final ExchangeLineage receiver = started(events, "billing").lineage();
        Assert.assertEquals(sender.executionId(), receiver.executionId());
        Assert.assertEquals(sender.exchangeId(), receiver.parentExchangeId());
        Assert.assertNotEquals(sender.exchangeId(), receiver.exchangeId());
    }

    @Test
    public void aCaptureWhereTheExecutionStartsFollowsItAcrossTheExternalSystem() {
        register(sending("orders"));
        register(receiving("billing"));
        final ExecutionJournal journal = record();
        journal.captureStepExchanges("orders", GENEROUS);

        supply("orders", "order-1");

        final List<StepEvent> events = stepEvents(journal, "billing", 2);
        Assert.assertTrue(events.stream().allMatch(event -> event.exchange() != null));
        Assert.assertEquals(1, journal.findStepCapture("orders").orElseThrow().executions());
    }

    @Test
    public void aCaptureOfAFlowTakesTheExecutionsItsSourceContinues() {
        register(receiving("billing"));
        final ExecutionJournal journal = record();
        journal.captureStepExchanges("billing", GENEROUS);

        PipeChannelAdapter.send("events", "order-1", ids("execution-1", "sender-1"));
        PipeChannelAdapter.send("events", "order-1", ids("execution-1", "sender-1"));

        Assert.assertTrue(stepEvents(journal, "billing", 4).stream().allMatch(event -> event.exchange() != null));
        Assert.assertEquals(1, journal.findStepCapture("billing").orElseThrow().executions());
    }

    @Test
    public void whatOnlyPassesThroughAFlowFurtherOnIsNotTakenByItsCapture() {
        register(Pipelite.defineFlow("billing")
            .fromSource("pipe://events", (PipeSourceConfigurer source) -> source.continueExecution())
            .toSink("queue://shipping")
            .build());
        register(Pipelite.defineFlow("shipping")
            .fromSource("queue://shipping")
            .process("ship", (exchange, contribution) -> { })
            .build());
        final ExecutionJournal journal = record();
        journal.captureStepExchanges("shipping", GENEROUS);

        PipeChannelAdapter.send("events", "order-1", ids("execution-1", "sender-1"));

        Assert.assertTrue(stepEvents(journal, "shipping", 2).stream().allMatch(event -> event.exchange() == null));
        Assert.assertEquals(0, journal.findStepCapture("shipping").orElseThrow().executions());
    }

    @Test
    public void theConfigurationSaysWhetherAnEndpointContinuesAndPropagates() {
        register(Pipelite.defineFlow("relay")
            .fromSource("pipe://in", (PipeSourceConfigurer source) -> source.continueExecution())
            .toSink("pipe://out", (PipeSinkConfigurer sink) -> sink.propagateExecution())
            .build());
        register(Pipelite.defineFlow("plain")
            .fromSource("pipe://plain-in")
            .toSink("pipe://plain-out")
            .build());
        register(Pipelite.defineFlow("internal").fromSource("queue://internal").build());
        context.start();

        Assert.assertEquals("true", option("relay", "source", "continueExecution"));
        Assert.assertEquals("true", option("relay", "sink", "propagateExecution"));
        Assert.assertEquals("false", option("plain", "source", "continueExecution"));
        Assert.assertEquals("false", option("plain", "sink", "propagateExecution"));
        Assert.assertNull("a queue has nothing to declare", option("internal", "source", "continueExecution"));
    }

    private String option(String flow, String section, String name) {
        return subject.describeFlow(flow).orElseThrow().sections().stream()
            .filter(one -> one.name().equals(section))
            .flatMap(one -> one.options().stream())
            .filter(one -> one.name().equals(name))
            .map(ConfigurationOption::value)
            .findFirst()
            .orElse(null);
    }

    private static FlowDefinition sending(String name) {
        return Pipelite.defineFlow(name)
            .fromSource("queue://" + name)
            .process("prepare", (exchange, contribution) -> { })
            .toSink("pipe://events", (PipeSinkConfigurer sink) -> sink.propagateExecution())
            .build();
    }

    private static FlowDefinition receiving(String name) {
        return Pipelite.defineFlow(name)
            .fromSource("pipe://events", (PipeSourceConfigurer source) -> source.continueExecution())
            .process("charge", (exchange, contribution) -> { })
            .build();
    }

    private static Map<String, String> ids(String execution, String parent) {
        return Map.of(ExecutionHeaders.EXECUTION_ID, execution, ExecutionHeaders.PARENT_EXCHANGE_ID, parent);
    }

    private void register(FlowDefinition flow) {
        context.registerFlowDefinition(flow);
    }

    private ExecutionJournal record() {
        final ExecutionJournal journal =
            subject.recordExecutions(RecordingOptions.defaults().withStepEvents(true));
        context.start();
        return journal;
    }

    private void supply(String flow, Object payload) {
        context.supplyExchange("queue://" + flow, context.createExchange(payload));
    }

    private static List<ExecutionEvent> events(ExecutionJournal journal, int number) {
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> journal.eventsAfter(0, 100).events().size() >= number);
        return journal.eventsAfter(0, 100).events();
    }

    private static ExecutionEvent started(List<ExecutionEvent> events, String flow) {
        return events.stream()
            .filter(event -> event.flowName().equals(flow) && event.type() == ExecutionEventType.STARTED)
            .findFirst()
            .orElseThrow();
    }

    private static List<StepEvent> stepEvents(ExecutionJournal journal, String flow, int number) {
        Awaitility.await().atMost(10, TimeUnit.SECONDS)
            .until(() -> of(journal, flow).size() >= number);
        return of(journal, flow);
    }

    private static List<StepEvent> of(ExecutionJournal journal, String flow) {
        return journal.stepEventsAfter(0, 100).events().stream()
            .filter(event -> event.flowName().equals(flow))
            .collect(Collectors.toList());
    }
}
