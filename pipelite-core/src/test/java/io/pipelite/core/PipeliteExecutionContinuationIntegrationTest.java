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

import io.pipelite.components.http.HttpSourceConfigurer;
import io.pipelite.components.http.config.HttpChannelConfigurer;
import io.pipelite.core.WireChannelAdapter.Message;
import io.pipelite.core.WireChannelAdapter.WireSinkConfigurer;
import io.pipelite.core.WireChannelAdapter.WireSourceConfigurer;
import io.pipelite.core.context.impl.DefaultPipeliteContext;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.Lineage;
import io.pipelite.core.flow.execution.dump.FlowExecutionDumpInMemoryRepository;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.definition.FlowDefinition;
import io.pipelite.dsl.headers.ExecutionHeaders;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.MDC;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Issue #245: an execution goes on across an external system when the sink says which one a message is part of and the
 * source of the other side asks to continue it.
 */
public class PipeliteExecutionContinuationIntegrationTest {

    /** What a step saw of one exchange; the headers are the ones of the two names, when the exchange has them. */
    private record Seen(String step, Lineage lineage, String loggedExecution, String executionHeader,
                        String parentHeader, String tenant) {
    }

    private final List<Seen> seen = new CopyOnWriteArrayList<>();

    private DefaultPipeliteContext context;

    @Before
    public void setup() {
        WireChannelAdapter.reset();
        context = new DefaultPipeliteContext();
        context.setFlowExecutionDumpRepository(new FlowExecutionDumpInMemoryRepository());
        context.setDeadLetterQueueRepository(deadLettered -> { });
    }

    @After
    public void tearDown() {
        context.stop();
    }

    @Test
    public void whatASourceContinuesIsAChildOfTheSender_inTheSameExecution() {
        start(sending("orders", c -> c.propagateExecution()),
            receiving("billing", c -> c.continueExecution()));

        supply("queue://orders");
        await(2);

        final Seen sender = only("orders");
        final Seen receiver = only("billing");
        Assert.assertEquals(sender.lineage().executionId(), receiver.lineage().executionId());
        Assert.assertEquals(sender.lineage().exchangeId(), receiver.lineage().parentExchangeId());
        Assert.assertNotEquals(sender.lineage().exchangeId(), receiver.lineage().exchangeId());
        Assert.assertEquals(sender.lineage().executionId(), receiver.loggedExecution());
        Assert.assertEquals(Map.of(
            ExecutionHeaders.EXECUTION_ID, sender.lineage().executionId(),
            ExecutionHeaders.PARENT_EXCHANGE_ID, sender.lineage().exchangeId()), onlySent().headers());
        Assert.assertNull("the ids are not headers of the exchange", receiver.executionHeader());
        Assert.assertNull(receiver.parentHeader());
    }

    @Test
    public void byDefaultASinkSaysNothingOfTheExecution() {
        start(sending("orders", c -> { }),
            receiving("billing", c -> c.continueExecution()));

        supply("queue://orders");
        await(2);

        Assert.assertEquals(Map.of(), onlySent().headers());
        assertBeginsAnExecution(only("billing"));
        Assert.assertNotEquals(only("orders").lineage().executionId(), only("billing").lineage().executionId());
    }

    @Test
    public void byDefaultASourceBeginsAnExecutionWhateverTheMessageSays() {
        start(sending("orders", c -> c.propagateExecution()),
            receiving("billing", c -> { }));

        supply("queue://orders");
        await(2);

        assertBeginsAnExecution(only("billing"));
        Assert.assertNotEquals(only("orders").lineage().executionId(), only("billing").lineage().executionId());
    }

    @Test
    public void givenAllTheHeaders_theIdsStillDoNotReachTheStepsOfAFlowThatContinues() {
        start(receiving("billing", c -> {
            c.continueExecution();
            c.propagateHeaders(h -> h.all());
        }));

        WireChannelAdapter.send("events", "order-1", ids("execution-1", "sender-1", "Tenant", "acme"));
        await(1);

        final Seen receiver = only("billing");
        Assert.assertEquals("execution-1", receiver.lineage().executionId());
        Assert.assertEquals("acme", receiver.tenant());
        Assert.assertNull(receiver.executionHeader());
        Assert.assertNull(receiver.parentHeader());
    }

    @Test
    public void aFlowThatNamesTheHeadersHasThemToo() {
        start(receiving("billing", c -> {
            c.continueExecution();
            c.propagateHeaders(h -> h.filter(ExecutionHeaders.EXECUTION_ID, ExecutionHeaders.PARENT_EXCHANGE_ID));
        }));

        WireChannelAdapter.send("events", "order-1", ids("execution-1", "sender-1"));
        await(1);

        Assert.assertEquals("execution-1", only("billing").executionHeader());
        Assert.assertEquals("sender-1", only("billing").parentHeader());
        Assert.assertEquals("execution-1", only("billing").lineage().executionId());
    }

    @Test
    public void aClientThatIsNotPipeliteCanSendTheIds_whateverTheCaseOfTheirNames() {
        start(receiving("billing", c -> c.continueExecution()));
        final String execution = UUID.randomUUID().toString();

        WireChannelAdapter.send("events", "order-1",
            Map.of("pipelite-execution-id", execution, "PIPELITE-PARENT-EXCHANGE-ID", "checkout_7"));
        await(1);

        Assert.assertEquals(execution, only("billing").lineage().executionId());
        Assert.assertEquals("checkout_7", only("billing").lineage().parentExchangeId());
        Assert.assertNotEquals(execution, only("billing").lineage().exchangeId());
    }

    @Test
    public void aMessageWithoutBothIdsBeginsAnExecution() {
        start(receiving("billing", c -> c.continueExecution()));
        final List<Map<String, String>> notContinuable = List.of(
            Map.of(),
            Map.of(ExecutionHeaders.EXECUTION_ID, "execution-1"),
            Map.of(ExecutionHeaders.PARENT_EXCHANGE_ID, "sender-1"),
            ids("", "sender-1"),
            ids("execution-1", ""),
            ids("execution 1", "sender-1"),
            ids("execution-1", "sender-1\nforged log line"),
            ids("x".repeat(65), "sender-1"),
            ids("execution-1, execution-2", "sender-1"));

        notContinuable.forEach(headers -> WireChannelAdapter.send("events", "order", headers));
        await(notContinuable.size());

        seen.forEach(PipeliteExecutionContinuationIntegrationTest::assertBeginsAnExecution);
    }

    @Test
    public void theLongestIdThatIsAcceptedIsContinued() {
        start(receiving("billing", c -> c.continueExecution()));
        final String longest = "x".repeat(64);

        WireChannelAdapter.send("events", "order", ids(longest, "sender-1"));
        await(1);

        Assert.assertEquals(longest, only("billing").lineage().executionId());
    }

    @Test
    public void aMessageDeliveredAgain_orToTwoFlows_isOneExchangeEachTime_ofTheSameExecution() {
        start(sending("orders", c -> c.propagateExecution()),
            receiving("billing", c -> c.continueExecution()),
            receiving("shipping", c -> c.continueExecution()));

        supply("queue://orders");
        await(3);
        WireChannelAdapter.deliver(onlySent());
        await(5);

        final Lineage sender = only("orders").lineage();
        final List<Seen> receivers = seen.stream().filter(one -> !one.step().equals("orders")).toList();
        Assert.assertEquals(4, receivers.stream().map(one -> one.lineage().exchangeId()).distinct().count());
        for (Seen receiver : receivers) {
            Assert.assertEquals(sender.executionId(), receiver.lineage().executionId());
            Assert.assertEquals(sender.exchangeId(), receiver.lineage().parentExchangeId());
        }
    }

    @Test
    public void whatIsSentSaysTheExecutionOfTheSender_notTheOneOfAHeaderItHappensToHave() {
        start(Pipelite.defineFlow("relay")
                .fromSource("wire://in", (WireSourceConfigurer c) -> c.propagateHeaders(h -> h.all()))
                .process("see", (exchange, contribution) -> see("relay", exchange))
                .toSink("wire://events", (WireSinkConfigurer c) -> {
                    c.propagateHeaders(h -> h.all());
                    c.propagateExecution();
                })
                .build(),
            receiving("billing", c -> c.continueExecution()));

        WireChannelAdapter.send("in", "order-1", Map.of(
            "pipelite-execution-id", "someone-else", "Pipelite-Parent-Exchange-Id", "their-exchange", "Tenant", "acme"));
        await(2);

        final Lineage relay = only("relay").lineage();
        Assert.assertEquals(Map.of(
                ExecutionHeaders.EXECUTION_ID, relay.executionId(),
                ExecutionHeaders.PARENT_EXCHANGE_ID, relay.exchangeId(),
                "Tenant", "acme"),
            WireChannelAdapter.SENT.get(1).headers());
        Assert.assertEquals(relay.executionId(), only("billing").lineage().executionId());
        Assert.assertEquals(relay.exchangeId(), only("billing").lineage().parentExchangeId());
    }

    @Test
    public void aRetryOfAContinuedExchangeKeepsItsIds() {
        final AtomicInteger attempts = new AtomicInteger();
        start(Pipelite.defineFlow("billing")
            .fromSource("wire://events", (WireSourceConfigurer c) -> c.continueExecution())
            .process("charge", (exchange, contribution) -> {
                see("billing", exchange);
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("not this time");
                }
            })
            .withRetry(retry -> retry.maxAttempts(3).onErrorChannel(error -> error.toDLQ()))
            .build());

        WireChannelAdapter.send("events", "order-1", ids("execution-1", "sender-1"));
        await(2);

        Assert.assertEquals(seen.get(0).lineage(), seen.get(1).lineage());
        Assert.assertEquals("execution-1", seen.get(1).lineage().executionId());
    }

    @Test
    public void anHttpSourceContinuesTheExecutionOfARequest_whenTheFlowAsksFor() throws Exception {
        final int port = findFreePort();
        context.addChannelConfigurer((HttpChannelConfigurer) configuration -> configuration.setPort(port));
        start(Pipelite.defineFlow("continuing")
                .fromSource("http://continuing", (HttpSourceConfigurer c) -> c.method("POST").continueExecution())
                .process("see", (exchange, contribution) -> see("continuing", exchange))
                .build(),
            Pipelite.defineFlow("beginning")
                .fromSource("http://beginning")
                .process("see", (exchange, contribution) -> see("beginning", exchange))
                .build());

        post(port, "continuing");
        post(port, "beginning");
        await(2);

        Assert.assertEquals("execution-1", only("continuing").lineage().executionId());
        Assert.assertEquals("sender-1", only("continuing").lineage().parentExchangeId());
        Assert.assertNull(only("continuing").executionHeader());
        assertBeginsAnExecution(only("beginning"));
    }

    private static void post(int port, String path) throws IOException, InterruptedException {
        final HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/" + path))
            .header(ExecutionHeaders.EXECUTION_ID, "execution-1")
            .header(ExecutionHeaders.PARENT_EXCHANGE_ID, "sender-1")
            .POST(HttpRequest.BodyPublishers.ofString("an order"))
            .build();
        Assert.assertEquals(201,
            HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private FlowDefinition sending(String name, Consumer<WireSinkConfigurer> sink) {
        return Pipelite.defineFlow(name)
            .fromSource("queue://" + name)
            .process("see", (exchange, contribution) -> see(name, exchange))
            .toSink("wire://events", sink)
            .build();
    }

    private FlowDefinition receiving(String name, Consumer<WireSourceConfigurer> source) {
        return Pipelite.defineFlow(name)
            .fromSource("wire://events", source)
            .process("see", (exchange, contribution) -> see(name, exchange))
            .build();
    }

    private void see(String step, Exchange exchange) {
        seen.add(new Seen(step, Lineage.of((ExchangeImpl) exchange), MDC.get("pipelite.executionId"),
            exchange.tryGetHeader(ExecutionHeaders.EXECUTION_ID).orElse(null),
            exchange.tryGetHeader(ExecutionHeaders.PARENT_EXCHANGE_ID).orElse(null),
            exchange.tryGetHeader("Tenant").orElse(null)));
    }

    private void start(FlowDefinition... flows) {
        for (FlowDefinition flow : flows) {
            context.registerFlowDefinition(flow);
        }
        context.start();
    }

    private void supply(String url) {
        context.supplyExchange(url, context.createExchange("order-1"));
    }

    private void await(int count) {
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> seen.size() == count);
    }

    private Seen only(String step) {
        final List<Seen> of = seen.stream().filter(one -> one.step().equals(step)).collect(Collectors.toList());
        Assert.assertEquals(step, 1, of.size());
        return of.get(0);
    }

    private static Message onlySent() {
        Assert.assertEquals(1, WireChannelAdapter.SENT.size());
        return WireChannelAdapter.SENT.get(0);
    }

    private static Map<String, String> ids(String execution, String parent, String... others) {
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put(ExecutionHeaders.EXECUTION_ID, execution);
        headers.put(ExecutionHeaders.PARENT_EXCHANGE_ID, parent);
        for (int i = 0; i < others.length; i += 2) {
            headers.put(others[i], others[i + 1]);
        }
        return headers;
    }

    private static void assertBeginsAnExecution(Seen one) {
        Assert.assertNull(one.lineage().parentExchangeId());
        Assert.assertEquals(one.lineage().exchangeId(), one.lineage().executionId());
    }
}
