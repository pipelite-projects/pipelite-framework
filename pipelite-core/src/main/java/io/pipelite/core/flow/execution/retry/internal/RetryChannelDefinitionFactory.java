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
package io.pipelite.core.flow.execution.retry.internal;

import io.pipelite.core.flow.barrier.BarrierCoordinator;
import io.pipelite.common.support.Preconditions;
import io.pipelite.core.context.PipeliteContext;
import io.pipelite.core.definition.internal.EndpointDefinitionImpl;
import io.pipelite.core.definition.internal.FlowDefinitionImpl;
import io.pipelite.core.definition.internal.ProcessorDefinitionImpl;
import io.pipelite.core.definition.internal.StepType;
import io.pipelite.core.definition.internal.TypedSourceDefinitionImpl;
import io.pipelite.core.definition.builder.internal.Builder;
import io.pipelite.core.flow.execution.FlowExecutionDumpRepository;
import io.pipelite.core.flow.execution.deadletter.DeadLetterQueueRepository;
import io.pipelite.core.flow.process.ProcessorNodeFactory;
import io.pipelite.dsl.definition.FlowDefinition;
import io.pipelite.dsl.process.Processor;
import io.pipelite.core.flow.internal.FlowNode;
import io.pipelite.core.flow.execution.inbox.DurableInboxProperties;

public class RetryChannelDefinitionFactory {

    /**
     * Bounds how many pending dumps {@code RetryService} drains per scheduling tick (default
     * period 1s), instead of exactly one regardless of backlog size (issue #61). Not unbounded
     * ("drain until empty"): each drained dump costs its own {@code
     * FlowExecutionDumpRepository#poll()} call, which for the default file-backed repository is an
     * O(n) scan/parse of every still-pending dump (see {@code FileFlowExecutionDumpRepository}'s
     * own Javadoc) - a single tick draining an arbitrarily large backlog in one go would spend an
     * unbounded amount of time before yielding back to the scheduler. 50 is a "generous but finite"
     * bound in the same spirit as this codebase's other defaults (e.g. {@code
     * FlowExecutionDumpInMemoryRepository#DEFAULT_MAX_SIZE}), not a tuned figure.
     */
    private static final int RETRY_BATCH_SIZE = 50;

    private final FlowExecutionDumpRepository dumpRepository;
    private final PipeliteContext pipeliteContext;
    private final DeadLetterQueueRepository deadLetterQueueRepository;
    private final BarrierCoordinator barrierCoordinator;

    public RetryChannelDefinitionFactory(FlowExecutionDumpRepository dumpRepository, PipeliteContext pipeliteContext,
                                          DeadLetterQueueRepository deadLetterQueueRepository, BarrierCoordinator barrierCoordinator) {
        Preconditions.notNull(dumpRepository, "dumpRepository is required and cannot be null");
        Preconditions.notNull(pipeliteContext, "pipeliteContext is required and cannot be null");
        Preconditions.notNull(deadLetterQueueRepository, "deadLetterQueueRepository is required and cannot be null");
        this.dumpRepository = dumpRepository;
        this.pipeliteContext = pipeliteContext;
        this.deadLetterQueueRepository = deadLetterQueueRepository;
        this.barrierCoordinator = Preconditions.notNull(barrierCoordinator, "barrierCoordinator is required and cannot be null");
    }

    public FlowDefinition createDefinition(String retryChannelName){

        Preconditions.hasText(retryChannelName, "Invalid retryChannelName provided");

        final Builder<FlowDefinitionImpl> builder = Builder.forType(FlowDefinitionImpl.class);
        builder.constructWith(retryChannelName);

        setSourceDefinition(builder, retryChannelName);
        addDefaultProcessorNodeDefinition(builder, "resolve-execution-dump", new ResolveExecutionDumpProcessor(dumpRepository));
        addDefaultProcessorNodeDefinition(builder, "retry-strategy-filter", new RetryStrategyFilter(pipeliteContext, dumpRepository, deadLetterQueueRepository, barrierCoordinator));
        addFlowNodeDefinition(builder, "supply-exchange", new SupplyExchangeProcessor(dumpRepository));

        return builder.build();

    }

    private static void setSourceDefinition(Builder<FlowDefinitionImpl> builder, String channelName){
        // durableInbox=false (issue #70): this internal flow's own "messages" are
        // FlowExecutionDumps already durably tracked end-to-end by FlowExecutionDumpRepository
        // (issue #68) - wrapping them in a second, redundant durable-inbox layer would violate
        // the "exactly one mechanism owns a message at a time" invariant the inbox design relies
        // on, for no benefit (nothing is ever lost here that #68 doesn't already cover).
        final String url = String.format("%s?batchSize=%d&%s=false", channelName, RETRY_BATCH_SIZE, DurableInboxProperties.DURABLE_INBOX);
        builder.with(t -> t.setSourceDefinition(new TypedSourceDefinitionImpl(url, RetryEndpoint.class)));
    }

    private static void addDefaultProcessorNodeDefinition(Builder<FlowDefinitionImpl> builder, String processorName, Processor processor){
        addFlowNodeDefinition(builder, processorName, ProcessorNodeFactory.wrap(processor));
    }

    private static void addFlowNodeDefinition(Builder<FlowDefinitionImpl> builder, String processorName, FlowNode flowNode){
        builder.with(t -> t.addProcessorDefinition(new ProcessorDefinitionImpl(processorName, flowNode, StepType.PROCESS)));
    }

    /*
    private static void setEndpointDefinition(Builder<FlowDefinitionImpl> builder, String endpointURL){
        builder.with(t -> t.setEndpointDefinition(new EndpointDefinitionImpl(endpointURL)));
    }*/
}
