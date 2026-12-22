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

import io.pipelite.core.context.internal.DeclaredDestination;
import io.pipelite.core.context.internal.DeclaresDestinations;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.definition.builder.barrier.BarrierSpec;
import io.pipelite.core.definition.internal.ProcessorDefinitionImpl;
import io.pipelite.core.flow.barrier.BarrierNodeFactory;
import io.pipelite.core.flow.internal.FlowNode;
import io.pipelite.core.flow.route.FlowExitNode;
import io.pipelite.core.support.expression.ExpressionUtils;
import io.pipelite.dsl.definition.FlowDefinition;
import io.pipelite.dsl.definition.ProcessorDefinition;
import io.pipelite.dsl.definition.SinkDefinition;
import io.pipelite.dsl.process.ExceptionHandler;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import io.pipelite.core.context.internal.Addresses;

/**
 * Reads the shape of a flow from its definition. The sources, the sinks and the awaited flows have their placeholders
 * resolved, as the framework does before using them; the destinations of the steps and of the failures are used as
 * they are written, so they are reported that way.
 */
final class FlowTopologyReader {

    private final InternalPipeliteContext context;

    FlowTopologyReader(InternalPipeliteContext context) {
        this.context = context;
    }

    FlowTopology read(FlowDefinition flow) {
        final List<StepDescription> steps = new ArrayList<>();
        final Iterator<ProcessorDefinition> definitions = flow.iterateProcessorDefinitions();
        while (definitions.hasNext()) {
            steps.add(describe(definitions.next()));
        }
        final SinkDefinition sink = flow.sinkDefinition();
        return new FlowTopology(flow.getFlowName(),
            resolvedAddress(flow.sourceDefinition().getUrl()),
            steps,
            sink == null ? null : resolvedAddress(sink.getUrl()),
            destinationsOf(flow.getExceptionHandler(ExceptionHandler.class)));
    }

    private StepDescription describe(ProcessorDefinition definition) {
        final FlowNode node = definition.getProcessor(FlowNode.class);
        // every step of a flow is made by the DSL, which records what it was written with
        final StepKind kind = StepKind.valueOf(((ProcessorDefinitionImpl) definition).getStepType().name());
        return new StepDescription(definition.getProcessorName(), kind, destinationsOf(node), awaitedFlowsOf(node),
            !(node instanceof FlowExitNode));
    }

    private static List<Destination> destinationsOf(Object nodeOrHandler) {
        if (!(nodeOrHandler instanceof DeclaresDestinations declaring)) {
            return List.of();
        }
        return declaring.declaredDestinations()
            .stream()
            .map(DeclaredDestination::url)
            .filter(Objects::nonNull)
            .map(url -> new Destination(Addresses.of(url), ExpressionUtils.hasExpressionText(url)))
            .distinct()
            .toList();
    }

    private List<String> awaitedFlowsOf(FlowNode node) {
        return BarrierNodeFactory.specOf(node)
            .map(spec -> spec.getAwaits()
                .stream()
                .map(BarrierSpec.Await::flowURL)
                .map(this::resolvedAddress)
                .toList())
            .orElse(List.of());
    }

    private String resolvedAddress(String url) {
        try {
            return Addresses.of(context.resolveURL(url));
        } catch (RuntimeException unresolvable) {
            // a context that cannot resolve it does not start: show the flow with the URL as written
            return Addresses.of(url);
        }
    }

}
