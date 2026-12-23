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

import io.pipelite.core.consumer.internal.EventDrivenConsumerService;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.context.internal.ReservedNames;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.Lineage;
import io.pipelite.core.flow.internal.Flow;
import io.pipelite.dsl.Exchange;
import io.pipelite.core.flow.control.internal.RunState;

/** Hands an exchange to a flow by its name, the way its source does. */
final class ExchangeSubmitter {

    private final InternalPipeliteContext context;

    ExchangeSubmitter(InternalPipeliteContext context) {
        this.context = context;
    }

    ExchangeLineage submit(String flowName, Exchange given) {
        final Flow flow = flowNamed(flowName);
        if (context.getFlowControl().state(flow) != RunState.RUNNING) {
            throw new IllegalStateException("The exchange cannot be submitted to flow '" + flowName + "': it is stopped");
        }
        // a message of its own, as a source makes one: the ids and what the framework keeps are not carried over
        final ExchangeImpl exchange = (ExchangeImpl) context.createExchange(given.getInputPayload());
        ExchangeReading.headersOf((ExchangeImpl) given).forEach(exchange::putHeader);
        if (flow.isConsumerOfType(EventDrivenConsumerService.class)) {
            // not consume(), which hands a failure to enter to the error handling of the flow and returns
            flow.getConsumerAs(EventDrivenConsumerService.class).process(exchange);
        } else {
            flow.supply(exchange);
        }
        return ExchangeReading.lineageOf(Lineage.of(exchange));
    }

    private Flow flowNamed(String flowName) {
        if (ReservedNames.RETRY_CHANNEL.equals(flowName) || context.getFlowDefinition(flowName).isEmpty()) {
            throw new IllegalArgumentException("There is no flow named '" + flowName + "'");
        }
        return context.tryFindFlowByName(flowName).orElseThrow(() -> new IllegalStateException(
            "The exchange cannot be submitted to flow '" + flowName + "': the context has not started"));
    }

}
