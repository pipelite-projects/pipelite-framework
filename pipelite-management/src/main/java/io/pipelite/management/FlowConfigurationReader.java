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

import io.pipelite.core.channel.queue.QueueEndpoint;
import io.pipelite.core.concurrent.internal.SourceConcurrencyProperties;
import io.pipelite.core.consumer.internal.PollingSettings;
import io.pipelite.core.consumer.internal.ScheduledPollingConsumerService;
import io.pipelite.core.context.EndpointFactory;
import io.pipelite.core.context.internal.Addresses;
import io.pipelite.core.context.internal.DeclaredDestination;
import io.pipelite.core.context.internal.DeclaresDestinations;
import io.pipelite.core.context.internal.DescribesConfiguration;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.flow.DeadLetterChannelExceptionHandler;
import io.pipelite.core.flow.GlobalDefaultExceptionHandler;
import io.pipelite.core.flow.RetryChannelExceptionHandler;
import io.pipelite.core.flow.execution.FlowExecutionDump;
import io.pipelite.core.flow.execution.deadletter.DeadLetterQueueExceptionHandler;
import io.pipelite.core.consumer.internal.DurableInboxAware;
import io.pipelite.core.flow.execution.inbox.DurableInboxProperties;
import io.pipelite.core.flow.internal.Flow;
import io.pipelite.core.flow.internal.FlowNode;
import io.pipelite.dsl.definition.builder.Backoff;
import io.pipelite.dsl.definition.ExecutorType;
import io.pipelite.dsl.definition.FlowDefinition;
import io.pipelite.dsl.definition.ProcessorDefinition;
import io.pipelite.dsl.headers.HeaderPropagation;
import io.pipelite.dsl.process.ExceptionHandler;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.spi.endpoint.EndpointOption;
import io.pipelite.spi.endpoint.EndpointProperties;
import io.pipelite.spi.endpoint.PollingProperties;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Reads what a running flow is configured to do. The values come from what runs it: the endpoints and the consumer
 * made when the context started, the nodes and the exception handler of the definition.
 */
final class FlowConfigurationReader {

    private final InternalPipeliteContext context;

    FlowConfigurationReader(InternalPipeliteContext context) {
        this.context = context;
    }

    FlowConfigurationDescription read(FlowDefinition definition) {
        final Flow flow = context.tryFindFlowByName(definition.getFlowName())
            .orElseThrow(() -> new IllegalStateException(String.format(
                "The configuration of flow '%s' can be read once the context has started", definition.getFlowName())));

        final List<ConfigurationSection> sections = new ArrayList<>();
        sections.add(source(flow));
        if (flow.getSourceEndpoint() instanceof QueueEndpoint queue) {
            sections.add(concurrency(queue));
        }
        final Iterator<ProcessorDefinition> steps = definition.iterateProcessorDefinitions();
        while (steps.hasNext()) {
            sections.add(step(steps.next()));
        }
        if (flow.getSinkEndpoint() != null) {
            sections.add(sink(flow.getSinkEndpoint()));
        }
        errorHandling(definition.getExceptionHandler(ExceptionHandler.class), sections);
        return new FlowConfigurationDescription(definition.getFlowName(), sections);
    }

    private ConfigurationSection source(Flow flow) {
        final Endpoint endpoint = flow.getSourceEndpoint();
        final EndpointFactory endpoints = context.getEndpointFactory();
        final List<ConfigurationOption> options = new ArrayList<>();
        options.add(option("durableInbox",
            flow.isConsumerOfType(DurableInboxAware.class) && DurableInboxProperties.isEnabled(endpoint.getProperties())));
        options.add(option("idempotencyKey",
            endpoints.idempotencyKeyOf(endpoint).map(Object::toString).orElse("generated")));
        propagatedHeaders(endpoint, options);
        endpoints.executionContinuationOf(endpoint)
            .ifPresent(continued -> options.add(option("continueExecution", continued)));
        if (flow.isConsumerOfType(ScheduledPollingConsumerService.class)) {
            final PollingSettings polling = PollingSettings.of(endpoint.getProperties());
            options.add(option(PollingProperties.INITIAL_DELAY, polling.initialDelay()));
            options.add(option(PollingProperties.PERIOD, polling.period()));
            options.add(option(PollingProperties.TIME_UNIT, polling.timeUnit()));
            options.add(option(PollingProperties.BATCH_SIZE, polling.batchSize()));
        }
        endpoint.describeSourceOptions().forEach(described -> options.add(option(described)));
        return new ConfigurationSection("source", SectionKind.SOURCE, options);
    }

    private static ConfigurationSection concurrency(QueueEndpoint queue) {
        final EndpointProperties properties = queue.getProperties();
        final List<ConfigurationOption> options = new ArrayList<>();
        options.add(option(SourceConcurrencyProperties.CONCURRENCY,
            properties.getAsIntegerOrDefault(SourceConcurrencyProperties.CONCURRENCY, 1)));
        options.add(option(SourceConcurrencyProperties.EXECUTOR_TYPE,
            properties.getOrDefault(SourceConcurrencyProperties.EXECUTOR_TYPE, ExecutorType.BOUNDED_POOL.name())));
        queue.getOrderedBy().ifPresent(key -> options.add(option("orderedBy", key)));
        return new ConfigurationSection("concurrency", SectionKind.CONCURRENCY, options);
    }

    private static ConfigurationSection step(ProcessorDefinition definition) {
        final List<ConfigurationOption> options = new ArrayList<>();
        final FlowNode node = definition.getProcessor(FlowNode.class);
        if (node instanceof DescribesConfiguration describing) {
            describing.describeConfiguration().forEach((name, value) -> options.add(option(name, value)));
        }
        return new ConfigurationSection(definition.getProcessorName(), SectionKind.STEP, options);
    }

    private ConfigurationSection sink(Endpoint endpoint) {
        final List<ConfigurationOption> options = new ArrayList<>();
        propagatedHeaders(endpoint, options);
        context.getEndpointFactory().executionPropagationOf(endpoint)
            .ifPresent(propagated -> options.add(option("propagateExecution", propagated)));
        endpoint.describeSinkOptions().forEach(described -> options.add(option(described)));
        return new ConfigurationSection("sink", SectionKind.SINK, options);
    }

    private void propagatedHeaders(Endpoint endpoint, List<ConfigurationOption> options) {
        context.getEndpointFactory().supportedHeaderPropagationOf(endpoint)
            .ifPresent(propagation -> options.add(option("propagateHeaders", describe(propagation))));
    }

    private static String describe(HeaderPropagation propagation) {
        if (propagation.isAll()) {
            return "all";
        }
        return propagation.isNone() ? "none" : String.join(", ", propagation.getNames());
    }

    private static void errorHandling(ExceptionHandler handler, List<ConfigurationSection> sections) {
        final List<ConfigurationOption> options = new ArrayList<>();
        if (handler instanceof RetryChannelExceptionHandler retry) {
            sections.add(retries(retry));
            // what is done once the attempts are over
            final FlowExecutionDump.ExhaustionAction action = retry.getExhaustionAction();
            switch (action) {
                case BUILT_IN_DLQ -> onFailure(options, "DEAD_LETTER_QUEUE");
                case DEAD_LETTER_CHANNEL -> deadLetterChannel(options, retry);
                case FLOW_EXCEPTION_HANDLER -> custom(options, retry.getExhaustionExceptionHandler());
                case NONE -> onFailure(options, "DISCARD");
            }
        } else if (handler instanceof DeadLetterQueueExceptionHandler) {
            onFailure(options, "DEAD_LETTER_QUEUE");
        } else if (handler instanceof DeadLetterChannelExceptionHandler channel) {
            deadLetterChannel(options, channel);
        } else {
            custom(options, handler);
        }
        sections.add(new ConfigurationSection("errorHandling", SectionKind.ERROR_HANDLING, options));
    }

    private static ConfigurationSection retries(RetryChannelExceptionHandler retry) {
        final List<ConfigurationOption> options = new ArrayList<>();
        options.add(option("maxAttempts", retry.getMaxAttempts()));
        final Backoff backoff = retry.getBackoff();
        options.add(option("backoff", backoff == null ? "NONE" : backoff.getStrategy().name()));
        if (backoff != null) {
            options.add(option("backoffInitialDelay", backoff.getInitialDelay()));
        }
        return new ConfigurationSection("retry", SectionKind.RETRY, options);
    }

    private static void deadLetterChannel(List<ConfigurationOption> options, DeclaresDestinations handler) {
        onFailure(options, "DEAD_LETTER_CHANNEL");
        for (DeclaredDestination destination : handler.declaredDestinations()) {
            options.add(option("target", Addresses.of(destination.url())));
        }
    }

    private static void custom(List<ConfigurationOption> options, ExceptionHandler handler) {
        // with none of its own a flow logs the failure and drops the exchange
        if (handler == null || handler instanceof GlobalDefaultExceptionHandler) {
            onFailure(options, "DISCARD");
            return;
        }
        onFailure(options, "EXCEPTION_HANDLER");
        options.add(option("handler", handler.getClass().getName()));
    }

    private static void onFailure(List<ConfigurationOption> options, String what) {
        options.add(option("onFailure", what));
    }

    private static ConfigurationOption option(String name, Object value) {
        return new ConfigurationOption(name, value == null ? null : String.valueOf(value), false);
    }

    private static ConfigurationOption option(EndpointOption described) {
        return new ConfigurationOption(described.name(), described.value(), described.sensitive());
    }

}
