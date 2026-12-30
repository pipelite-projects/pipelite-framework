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

import io.pipelite.core.concurrent.internal.CountingRejectionHandler;
import io.pipelite.core.consumer.internal.QueuedConsumer;
import io.pipelite.core.context.internal.Addresses;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.flow.internal.Flow;
import io.pipelite.core.flow.internal.ReportingEndpoints;
import io.pipelite.dsl.definition.FlowDefinition;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;

/** Reads how busy the pools and the queues are, and whether the endpoints work. */
final class RuntimeStatusReader {

    private static final String SOURCE_WORKERS = "source-workers";

    private final InternalPipeliteContext context;

    RuntimeStatusReader(InternalPipeliteContext context) {
        this.context = context;
    }

    List<PoolStatus> pools() {
        final ExecutorService workers = context.getSourceWorkerPool();
        if (!(workers instanceof ThreadPoolExecutor pool)) {
            return List.of();
        }
        final long rejected = pool.getRejectedExecutionHandler() instanceof CountingRejectionHandler counting
            ? counting.rejected() : 0;
        return List.of(new PoolStatus(SOURCE_WORKERS, pool.getMaximumPoolSize(), pool.getActiveCount(),
            pool.getQueue().size(), rejected));
    }

    List<FlowQueueStatus> flowQueues(Iterable<FlowDefinition> definitions) {
        final java.util.ArrayList<FlowQueueStatus> statuses = new java.util.ArrayList<>();
        for (FlowDefinition definition : definitions) {
            final String flowName = definition.getFlowName();
            final Optional<Flow> flow = context.tryFindFlowByName(flowName);
            if (flow.isPresent() && flow.get().isConsumerOfType(QueuedConsumer.class)) {
                final QueuedConsumer consumer = flow.get().getConsumerAs(QueuedConsumer.class);
                statuses.add(new FlowQueueStatus(flowName, consumer.queuedExchanges(), consumer.queueCapacity(),
                    consumer.isBackPressured(), consumer.receivedExchanges()));
            }
        }
        statuses.sort(Comparator.comparing(FlowQueueStatus::flowName));
        return List.copyOf(statuses);
    }

    List<FlowEndpointStatus> endpoints() {
        return context.getExtension(ReportingEndpoints.class, ReportingEndpoints::new).all().stream()
            .map(this::statusOf)
            .flatMap(Optional::stream)
            .sorted(Comparator.comparing(FlowEndpointStatus::flowName).thenComparing(FlowEndpointStatus::role))
            .toList();
    }

    private Optional<FlowEndpointStatus> statusOf(ReportingEndpoints.Reporting reporting) {
        return context.getFlowDefinition(reporting.flowName()).map(definition -> {
            final String url = reporting.sink()
                ? definition.endpointDefinition().getUrl()
                : definition.sourceDefinition().getUrl();
            return new FlowEndpointStatus(reporting.flowName(),
                reporting.sink() ? EndpointRole.SINK : EndpointRole.SOURCE, address(url),
                reporting.endpoint().getStatus());
        });
    }

    private String address(String url) {
        try {
            return Addresses.of(context.resolveURL(url));
        } catch (RuntimeException unresolvable) {
            return Addresses.of(url);
        }
    }

}
