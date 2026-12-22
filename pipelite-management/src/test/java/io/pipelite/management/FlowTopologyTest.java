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
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.time.Duration;
import java.util.List;

public class FlowTopologyTest {

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    @After
    public void tearDown() {
        context.stop();
    }

    @Test
    public void givenNoFlowWithThatName_thenThereIsNoTopology() {
        Assert.assertFalse(subject.getFlowTopology("missing").isPresent());
    }

    @Test
    public void eachStepSaysWhatItDoes_inTheOrderOfTheFlow() {
        final FlowTopology topology = topologyOf(Pipelite.defineFlow("orders")
            .fromSource("queue://orders-in")
            .process("validate", (exchange, contribution) -> {
            })
            .filter("only-new", "Headers['status'] == 'new'")
            .transformPayload("normalize", payload -> "")
            .wireTap("audit", "queue://audit")
            .split("each-line")
            .aggregate("put-together")
            .barrier("wait-payment", barrier -> barrier
                .correlateBy(correlation -> correlation.headerName("order-id"))
                .await("queue://payments")
                .await("queue://stock?concurrency=2")
                .timeout(Duration.ofMinutes(5)))
            .toSink("slf4j://main-logger")
            .build());

        Assert.assertEquals(List.of(
            step("validate", StepKind.PROCESS),
            step("only-new", StepKind.FILTER),
            step("normalize", StepKind.TRANSFORM),
            new StepDescription("audit", StepKind.WIRE_TAP, List.of(to("queue://audit")), List.of(), true),
            step("each-line", StepKind.SPLIT),
            step("put-together", StepKind.AGGREGATE),
            new StepDescription("wait-payment", StepKind.BARRIER, List.of(),
                List.of("queue://payments", "queue://stock"), true)
        ), topology.steps());
        Assert.assertEquals("orders", topology.flowName());
        Assert.assertEquals("queue://orders-in", topology.source());
        Assert.assertEquals("slf4j://main-logger", topology.sink());
        Assert.assertTrue(topology.errorDestinations().isEmpty());
    }

    @Test
    public void aRouterSaysEveryRoute_andNothingGoesOnAfterIt() {
        final FlowTopology topology = topologyOf(Pipelite.defineFlow("routing")
            .fromSource("queue://routing-in")
            .toRoute(routes -> routes.dynamic()
                .when("Headers['x'] == 'a'").then("queue://a")
                .when("Headers['x'] == 'b'").then("#{Headers['destination']}")
                .when("Headers['x'] == 'c'").then("queue://a")
                .otherwise("queue://fallback")
                .end())
            .build());

        Assert.assertEquals(List.of(new StepDescription("to-route", StepKind.ROUTER,
            List.of(to("queue://a"), new Destination("#{Headers['destination']}", true), to("queue://fallback")),
            List.of(), false)), topology.steps());
        Assert.assertNull(topology.sink());
    }

    @Test
    public void aRecipientListSaysEveryRecipient_andNothingGoesOnAfterIt() {
        final FlowTopology topology = topologyOf(Pipelite.defineFlow("broadcast")
            .fromSource("queue://broadcast-in")
            .toRecipientList("queue://a", "queue://b")
            .build());

        Assert.assertEquals(List.of(new StepDescription("to-recipient-list", StepKind.RECIPIENT_LIST,
            List.of(to("queue://a"), to("queue://b")), List.of(), false)), topology.steps());
    }

    @Test
    public void theTargetOfTheErrorChannelIsAnErrorDestination() {
        final FlowTopology topology = topologyOf(Pipelite.defineFlow("failing")
            .fromSource("queue://failing-in")
            .withErrorChannel(errors -> errors.toChannel("queue://dead-letters"))
            .build());

        Assert.assertEquals(List.of(to("queue://dead-letters")), topology.errorDestinations());
    }

    @Test
    public void theTargetUsedAfterTheRetriesIsAnErrorDestination() {
        final FlowTopology topology = topologyOf(Pipelite.defineFlow("retrying")
            .fromSource("queue://retrying-in")
            .withRetry(retry -> retry.maxAttempts(2).onErrorChannel(errors -> errors.toChannel("queue://exhausted")))
            .build());

        Assert.assertEquals(List.of(to("queue://exhausted")), topology.errorDestinations());
    }

    @Test
    public void theBuiltInDeadLetterQueueIsNotAnAddress() {
        final FlowTopology topology = topologyOf(Pipelite.defineFlow("dead-lettering")
            .fromSource("queue://dead-lettering-in")
            .withErrorChannel(errors -> errors.toDLQ())
            .build());

        Assert.assertTrue(topology.errorDestinations().isEmpty());
    }

    @Test
    public void thePlaceholdersOfSourceAndSinkAreResolved_andTheParametersLeftOut() {
        context.setEndpointURLPropertyResolver(url -> url
            .replace("${in}", "queue://orders?concurrency=4")
            .replace("${out}", "http://user:secret@host/orders?token=abc"));

        final FlowTopology topology = topologyOf(Pipelite.defineFlow("placeholders")
            .fromSource("${in}")
            .toSink("${out}")
            .build());

        Assert.assertEquals("queue://orders", topology.source());
        Assert.assertEquals("http://host/orders", topology.sink());
    }

    @Test
    public void aPlaceholderThatCannotBeResolvedIsShownAsWritten() {
        context.setEndpointURLPropertyResolver(url -> {
            throw new IllegalArgumentException("no such property");
        });

        final FlowTopology topology = topologyOf(Pipelite.defineFlow("unresolved")
            .fromSource("${in}")
            .build());

        Assert.assertEquals("${in}", topology.source());
    }

    @Test
    public void theTopologyCanBeReadAfterTheContextHasStarted() {
        final FlowDefinition flow = Pipelite.defineFlow("started")
            .fromSource("queue://started-in")
            .process("noop", (exchange, contribution) -> {
            })
            .toSink("slf4j://main-logger")
            .build();
        final FlowTopology before = topologyOf(flow);

        context.start();

        Assert.assertEquals(before, subject.getFlowTopology("started").orElseThrow());
    }

    @Test
    public void theListsCannotBeChanged() {
        final FlowTopology topology = topologyOf(Pipelite.defineFlow("fixed")
            .fromSource("queue://fixed-in")
            .wireTap("audit", "queue://audit")
            .toSink("slf4j://main-logger")
            .build());

        Assert.assertThrows(UnsupportedOperationException.class, () -> topology.steps().clear());
        Assert.assertThrows(UnsupportedOperationException.class, () -> topology.steps().get(0).destinations().clear());
    }

    private FlowTopology topologyOf(FlowDefinition flow) {
        context.registerFlowDefinition(flow);
        return subject.getFlowTopology(flow.getFlowName()).orElseThrow();
    }

    private static StepDescription step(String name, StepKind kind) {
        return new StepDescription(name, kind, List.of(), List.of(), true);
    }

    private static Destination to(String address) {
        return new Destination(address, false);
    }

}
