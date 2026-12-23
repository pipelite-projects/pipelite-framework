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
package io.pipelite.core.context.internal;

import io.pipelite.core.context.EndpointFactory;
import io.pipelite.core.context.PipeliteContext;
import io.pipelite.core.flow.barrier.BarrierCoordinator;
import io.pipelite.core.flow.execution.deadletter.DeadLetterQueueRepository;
import io.pipelite.core.flow.execution.deadletter.DeadLetteredExchangeFactory;
import io.pipelite.core.flow.barrier.BarrierRepository;
import io.pipelite.core.flow.internal.Flow;
import io.pipelite.core.exchange.internal.ExchangeFactory;
import io.pipelite.core.flow.execution.inbox.DurableInboxProvider;
import io.pipelite.dsl.definition.FlowDefinition;

import java.util.Collection;
import java.util.Optional;
import java.util.concurrent.ExecutorService;

/**
 * What the nodes and the factories of the framework need from a context, and the code of a flow must not
 * see: the registry of the flows, the factories, the repositories, the worker pool. It was part of {@link
 * PipeliteContext}, the interface applications use, until issue #159. It is also what {@code pipelite-management}
 * reads on behalf of the management tools.
 */
public interface InternalPipeliteContext extends PipeliteContext {

    /**
     * Looks up a registered {@link Flow} by its source endpoint resource (the same value
     * {@code Flow#getEndpointURI()} was registered under). Used to resume a flow's execution
     * directly at a specific {@code FlowNode} (see {@code SupplyExchangeProcessor}) rather than
     * re-entering from the source — the registry backing this lookup is otherwise entirely
     * internal to this context's implementation.
     */
    Optional<Flow> tryFindFlow(String sourceEndpointResource);

    /**
     * Looks up a registered {@link Flow} by its own name — the value passed to
     * {@code Pipelite.defineFlow(String flowName)} — not by its {@code fromSource(...)} resource
     * (see {@link #tryFindFlow(String)} for that). The flow name is an identity, not an address:
     * since issue #102 no DSL method takes it as a destination (see {@link #supplyExchange}).
     */
    Optional<Flow> tryFindFlowByName(String flowName);

    /**
     * The definitions of the flows registered in this context, in the order they were registered, before or after
     * {@link #start()}, as a read-only copy. The flows the framework builds for itself, such as the one that runs
     * the retries, are not among them.
     */
    Collection<FlowDefinition> getFlowDefinitions();

    /**
     * {@code rawURL} with its {@code ${...}} placeholders resolved, as the context resolves them for an endpoint.
     *
     * @throws RuntimeException if the resolver of the context cannot resolve one of them.
     */
    String resolveURL(String rawURL);

    EndpointFactory getEndpointFactory();

    ExchangeFactory getExchangeFactory();

    /**
     * What a management tool keeps on the context it manages: the one instance of {@code type}, made by
     * {@code created} the first time it is asked for.
     */
    <T> T getExtension(Class<T> type, java.util.function.Supplier<? extends T> created);

    /** What stops and starts single flows (issue #197). */
    io.pipelite.core.flow.control.internal.FlowControl getFlowControl();

    /** Whether the context is running. */
    io.pipelite.core.flow.control.internal.RunState getRunState();

    /** Where the runs of the flows are reported, when a management tool asks for them (issue #194). */
    io.pipelite.core.execution.internal.ExecutionProbe getExecutionProbe();

    /** Where the aggregates keep the groups of exchanges that wait to be complete (issue #163). */
    io.pipelite.core.flow.aggregate.AggregateRepository getAggregateRepository();

    /** How long a group of an aggregate that does not say waits before it is closed by time (issue #163). */
    java.time.Duration getAggregateDefaultTimeout();

    /** Where the barriers keep the exchanges that wait for other flows (issue #150). */
    BarrierRepository getBarrierRepository();

    /** Where the failures waiting to be retried are kept. */
    io.pipelite.core.flow.execution.FlowExecutionDumpRepository getFlowExecutionDumpRepository();

    /** What resumes a waiting exchange once the flows it awaits have completed (issue #150). */
    BarrierCoordinator getBarrierCoordinator();

    /** Where the exchanges that failed for good, or waited too long at a barrier, are kept. */
    DeadLetterQueueRepository getDeadLetterQueueRepository();

    /** Makes the entry of the dead letter queue for a failed exchange. */
    DeadLetteredExchangeFactory getDeadLetterQueueEntryFactory();

    /**
     * Resolves the per-source {@code DurableInbox} a consumer durably records its intake with
     * (issue #70) — called once per source at flow-build time (see {@code FlowFactory}), never
     * on the hot path.
     */
    DurableInboxProvider getDurableInboxProvider();

    /**
     * The shared, application-wide worker pool used by {@code fromSource("queue://...")}
     * endpoints when {@code concurrency > 1} is configured on their URL. A single pool sized
     * independently of how many flows use it or how high each sets its own {@code concurrency} —
     * see {@link io.pipelite.core.context.ConfigurablePipeliteContext#setMaxSourceWorkerPoolSize(int)}.
     * Only meaningful after {@link #start()}.
     */
    ExecutorService getSourceWorkerPool();
}
