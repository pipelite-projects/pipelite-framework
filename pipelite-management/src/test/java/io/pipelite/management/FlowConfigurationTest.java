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
import io.pipelite.dsl.aggregate.TimeoutAction;
import io.pipelite.dsl.definition.FlowDefinition;
import io.pipelite.dsl.definition.builder.Backoff;
import io.pipelite.dsl.definition.SourceConcurrencyConfigurer;
import io.pipelite.dsl.process.ExceptionHandler;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import io.pipelite.dsl.headers.HeaderPropagation;

public class FlowConfigurationTest {

    private final ConfigurablePipeliteContext context = (ConfigurablePipeliteContext) Pipelite.createContext();

    private final PipeliteManagement subject = PipeliteManagement.of(context);

    @After
    public void tearDown() {
        context.stop();
    }

    @Test
    public void givenNoFlowWithThatName_thenThereIsNoDescription() {
        Assert.assertFalse(subject.describeFlow("missing").isPresent());
        context.start();
        Assert.assertFalse(subject.describeFlow("missing").isPresent());
    }

    @Test(expected = IllegalStateException.class)
    public void givenAContextNotStarted_thenAFlowCannotBeDescribed() {
        context.registerFlowDefinition(Pipelite.defineFlow("orders").fromSource("queue://orders-in").build());
        subject.describeFlow("orders");
    }

    @Test
    public void aFlowThatSaysNothingIsDescribedWithTheDefaults() {
        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("plain")
            .fromSource("queue://plain-in")
            .build());

        Assert.assertEquals("plain", description.flowName());
        Assert.assertEquals(List.of("source", "concurrency", "errorHandling"), names(description));
        Assert.assertEquals(Map.of("durableInbox", "true", "idempotencyKey", "generated"),
            options(description, "source"));
        Assert.assertEquals(Map.of("concurrency", "1", "executorType", "BOUNDED_POOL"),
            options(description, "concurrency"));
        Assert.assertEquals(Map.of("onFailure", "DISCARD"), options(description, "errorHandling"));
    }

    @Test
    public void whatTheSourceDeclaresIsDescribed() {
        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("declared")
            .fromSource("queue://declared-in", (SourceConcurrencyConfigurer source) -> {
                source.durableInbox(false);
                source.idempotencyKey(key -> key.headerName("request-id"));
                source.concurrency(4).orderedBy(key -> key.headerName("customer-id"));
            })
            .build());

        Assert.assertEquals(Map.of("durableInbox", "false", "idempotencyKey", "header 'request-id'"),
            options(description, "source"));
        Assert.assertEquals(Map.of("concurrency", "4", "executorType", "BOUNDED_POOL", "orderedBy", "header 'customer-id'"),
            options(description, "concurrency"));
    }

    @Test
    public void aPollingSourceSaysItsSchedule_andHasNoConcurrency() {
        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("ticking")
            .fromSource("time://ticks?period=30&timeUnit=SECONDS")
            .build());

        Assert.assertEquals(List.of("source", "errorHandling"), names(description));
        Assert.assertEquals(Map.of("durableInbox", "false", "idempotencyKey", "generated",
                "initialDelay", "0", "period", "30", "timeUnit", "SECONDS", "batchSize", "1"),
            options(description, "source"));
    }

    @Test
    public void theAdapterOfASinkSaysItsSettings() {
        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("logging")
            .fromSource("queue://logging-in")
            .toSink("slf4j://main-logger?level=WARN")
            .build());

        final ConfigurationSection sink = section(description, "sink");
        Assert.assertEquals(SectionKind.SINK, sink.kind());
        Assert.assertEquals(Map.of("level", "WARN", "message", "{}"), options(description, "sink"));
    }

    @Test
    public void aSettingThatIsNotToBeShownIsSaidToBeSet_withoutItsValue() {
        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("storing")
            .fromSource("queue://storing-in")
            .toSink("vault://records")
            .build());

        Assert.assertEquals(List.of(
            new ConfigurationOption("propagateHeaders", "none", false),
            new ConfigurationOption("region", "north", false),
            new ConfigurationOption("password", null, true)
        ), section(description, "sink").options());
    }

    @Test
    public void theHeadersASinkPropagatesAreDescribed() {
        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("forwarding")
            .fromSource("queue://forwarding-in")
            .toSink("vault://records", (VaultChannelAdapter.VaultSinkConfigurer sink) ->
                sink.setHeaderPropagation(HeaderPropagation.from(headers -> headers.filter("tenant", "trace"))))
            .build());

        Assert.assertEquals("tenant, trace", options(description, "sink").get("propagateHeaders"));
    }

    @Test
    public void everyStepHasASection_withItsSettingsIfItHasAny() {
        context.registerFlowDefinition(Pipelite.defineFlow("audit").fromSource("queue://audit").build());
        context.registerFlowDefinition(Pipelite.defineFlow("payments").fromSource("queue://payments").build());

        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("orders")
            .fromSource("queue://orders-in")
            .process("validate", (exchange, contribution) -> {
            })
            .filter("only-new", "Headers['status'] == 'new'")
            .wireTap("copy", "queue://audit")
            .barrier("wait-payment", barrier -> barrier
                .correlateBy(correlation -> correlation.headerName("order-id"))
                .await("queue://payments")
                .timeout(Duration.ofMinutes(5)))
            .aggregate("batch", aggregate -> aggregate
                .correlateBy(correlation -> correlation.headerName("tenant"))
                .expect(3)
                .timeout(Duration.ofSeconds(30))
                .onTimeout(TimeoutAction.RELEASE))
            .build());

        Assert.assertEquals(List.of("source", "concurrency", "validate", "only-new", "copy", "wait-payment", "batch",
            "errorHandling"), names(description));
        Assert.assertEquals(Map.of(), options(description, "validate"));
        Assert.assertEquals(Map.of("expression", "Headers['status'] == 'new'"), options(description, "only-new"));
        Assert.assertEquals(Map.of("destination", "queue://audit"), options(description, "copy"));
        Assert.assertEquals(Map.of("await.1", "queue://payments", "await.1.correlation", "header 'order-id'",
            "timeout", "PT5M"), options(description, "wait-payment"));
        Assert.assertEquals(Map.of("correlation", "header 'tenant'", "expect", "3", "release", "ALL",
            "timeout", "PT30S", "onTimeout", "RELEASE"), options(description, "batch"));
    }

    @Test
    public void anAggregateThatSaysNoTimeoutHasTheOneOfTheContext() {
        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("splitting")
            .fromSource("queue://splitting-in")
            .split("each")
            .aggregate("together")
            .build());

        Assert.assertEquals("PT1H", options(description, "together").get("timeout"));
    }

    @Test
    public void aRouterSaysItsConditionsAndWhereEachLeads() {
        context.registerFlowDefinition(Pipelite.defineFlow("a").fromSource("queue://a").build());
        context.registerFlowDefinition(Pipelite.defineFlow("b").fromSource("queue://b").build());

        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("routing")
            .fromSource("queue://routing-in")
            .toRoute(routes -> routes.dynamic()
                .when("Headers['x'] == 'a'").then("queue://a")
                .otherwise("queue://b")
                .end())
            .build());

        Assert.assertEquals(Map.of("route.1", "Headers['x'] == 'a' -> queue://a", "default", "queue://b"),
            options(description, "to-route"));
    }

    @Test
    public void theRetriesAndWhatFollowsThemAreDescribed() {
        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("retrying")
            .fromSource("queue://retrying-in")
            .withRetry(retry -> retry
                .maxAttempts(5)
                .backoff(Backoff.exponential(Duration.ofSeconds(2)))
                .onErrorChannel(errors -> errors.toDLQ()))
            .build());

        Assert.assertEquals(List.of("source", "concurrency", "retry", "errorHandling"), names(description));
        Assert.assertEquals(SectionKind.RETRY, section(description, "retry").kind());
        Assert.assertEquals(Map.of("maxAttempts", "5", "backoff", "EXPONENTIAL", "backoffInitialDelay", "PT2S"),
            options(description, "retry"));
        Assert.assertEquals(Map.of("onFailure", "DEAD_LETTER_QUEUE"), options(description, "errorHandling"));
    }

    @Test
    public void theTargetOfADeadLetterChannelIsDescribed() {
        context.registerFlowDefinition(Pipelite.defineFlow("dead-letters").fromSource("queue://dead-letters").build());

        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("failing")
            .fromSource("queue://failing-in")
            .withErrorChannel(errors -> errors.toChannel("queue://dead-letters"))
            .build());

        Assert.assertEquals(Map.of("onFailure", "DEAD_LETTER_CHANNEL", "target", "queue://dead-letters"),
            options(description, "errorHandling"));
    }

    @Test
    public void anExceptionHandlerOfTheApplicationIsNamedByItsClass() {
        final ExceptionHandler handler = new SilentHandler();
        final FlowConfigurationDescription description = describe(Pipelite.defineFlow("handled")
            .fromSource("queue://handled-in")
            .withExceptionHandler(handler)
            .build());

        Assert.assertEquals(Map.of("onFailure", "EXCEPTION_HANDLER", "handler", SilentHandler.class.getName()),
            options(description, "errorHandling"));
    }

    private static final class SilentHandler implements ExceptionHandler {
        @Override
        public void handleException(Throwable exception, io.pipelite.dsl.Exchange exchange) {
        }
    }

    private FlowConfigurationDescription describe(FlowDefinition definition) {
        context.registerFlowDefinition(definition);
        context.start();
        return subject.describeFlow(definition.getFlowName()).orElseThrow();
    }

    private static List<String> names(FlowConfigurationDescription description) {
        return description.sections().stream().map(ConfigurationSection::name).toList();
    }

    private static ConfigurationSection section(FlowConfigurationDescription description, String name) {
        return description.sections().stream()
            .filter(section -> section.name().equals(name))
            .findFirst()
            .orElseThrow();
    }

    private static Map<String, String> options(FlowConfigurationDescription description, String name) {
        final Map<String, String> options = new LinkedHashMap<>();
        section(description, name).options().forEach(option -> options.put(option.name(), option.value()));
        return options;
    }

}
