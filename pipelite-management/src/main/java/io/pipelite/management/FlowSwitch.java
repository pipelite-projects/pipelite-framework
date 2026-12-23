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

import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.context.internal.ReservedNames;
import io.pipelite.core.flow.control.internal.RunState;
import io.pipelite.core.flow.internal.Flow;

import java.util.Optional;

/** Reads the state of a flow by its name, and stops and starts it. */
final class FlowSwitch {

    private final InternalPipeliteContext context;

    FlowSwitch(InternalPipeliteContext context) {
        this.context = context;
    }

    FlowState state(String flowName) {
        return flowNamed(flowName)
            .filter(flow -> context.getRunState() != RunState.STOPPED)
            .map(flow -> FlowState.valueOf(context.getFlowControl().state(flow).name()))
            .orElse(FlowState.STOPPED);
    }

    void start(String flowName) {
        context.getFlowControl().start(running(flowName));
    }

    void stop(String flowName) {
        context.getFlowControl().stop(running(flowName));
    }

    private Flow running(String flowName) {
        final Optional<Flow> flow = flowNamed(flowName);
        if (flow.isEmpty() || context.getRunState() != RunState.RUNNING) {
            throw new IllegalStateException(
                "Flow '" + flowName + "' cannot be stopped or started: the context is not running");
        }
        return flow.get();
    }

    private Optional<Flow> flowNamed(String flowName) {
        if (ReservedNames.RETRY_CHANNEL.equals(flowName) || context.getFlowDefinition(flowName).isEmpty()) {
            throw new IllegalArgumentException("There is no flow named '" + flowName + "'");
        }
        return context.tryFindFlowByName(flowName);
    }

}
