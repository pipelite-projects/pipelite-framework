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
package io.pipelite.core.flow.execution.deadletter;

import io.pipelite.common.support.Preconditions;
import io.pipelite.common.support.serialization.BaseEncoding;
import io.pipelite.common.support.serialization.ByteArrayToObjectConverter;
import io.pipelite.core.consumer.internal.EventDrivenConsumerService;
import io.pipelite.core.context.internal.IOKeys;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.execution.internal.ExecutionProbe;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.Lineage;
import io.pipelite.core.flow.barrier.BarrierCoordinator;
import io.pipelite.core.flow.internal.Flow;
import io.pipelite.core.flow.internal.FlowNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import io.pipelite.core.execution.internal.LogContext;
import io.pipelite.core.flow.control.internal.FlowControl;

/**
 * Sends an entry of the dead letter queue through its flow again, from the step that failed (issue #233). The entry has
 * the exchange as that step received it, so this is the only place it can start from. The entry is what keeps the
 * exchange until the run is over: only then is it removed.
 */
public final class DeadLetterResubmitter {

    private static final Logger sysLogger = LoggerFactory.getLogger(DeadLetterResubmitter.class);

    // what belongs to the failed attempt, to its run or to the inbox it came from; the ids and the rest go on
    private static final List<String> OF_THE_FAILED_RUN = List.of(
        IOKeys.FAILURE_EXCEPTION_TYPE_PROPERTY_NAME,
        IOKeys.FAILURE_EXCEPTION_MESSAGE_PROPERTY_NAME,
        IOKeys.FAILURE_STACK_TRACE_PROPERTY_NAME,
        IOKeys.FLOW_EXECUTION_DUMP_ID_PROPERTY_NAME,
        IOKeys.FLOW_EXECUTION_ATTEMPT_NUMBER_PROPERTY_NAME,
        IOKeys.FLOW_EXECUTION_FAILED_PROCESSOR_PROPERTY_NAME,
        IOKeys.CONTINUED_EXCHANGE_PROPERTY_NAME,
        IOKeys.DURABLE_INBOX_ENTRY_ID_PROPERTY_NAME,
        IOKeys.DURABLE_INBOX_RESUPPLIED_ENTRY_ID_PROPERTY_NAME,
        IOKeys.EXECUTION_TRACKER_PROPERTY_NAME,
        IOKeys.RESUBMISSION_PROPERTY_NAME);

    private final InternalPipeliteContext context;
    private final Set<String> underWay = ConcurrentHashMap.newKeySet();

    public DeadLetterResubmitter(InternalPipeliteContext context) {
        this.context = Preconditions.notNull(context, "context is required and cannot be null");
    }

    /**
     * @return the id of the exchange that runs again; empty if there is no entry with that id.
     * @throws IllegalStateException         if the entry cannot be resubmitted, with the reason
     * @throws UnsupportedOperationException if the dead letter queue cannot be read
     */
    public Optional<String> resubmit(String id) {
        final BrowsableDeadLetterQueueRepository repository = repository();
        if (!underWay.add(id)) {
            throw refused(id, "it is already being resubmitted");
        }
        boolean started = false;
        try {
            final Optional<DeadLetteredExchange> found = repository.findById(id);
            if (found.isEmpty()) {
                return Optional.empty();
            }
            final DeadLetteredExchange entry = found.get();
            final Flow flow = flowOf(entry);
            final FlowNode target = targetOf(flow, entry);
            final ExchangeImpl exchange = readBack(entry);
            prepare(exchange, flow);
            final String exchangeId = Lineage.exchangeIdOf(exchange);
            sysLogger.info("Dead letter queue entry '{}' resubmitted to flow '{}' at step '{}'",
                id, flow.getName(), target.getProcessorName());
            started = true;
            run(repository, id, flow, target, exchange);
            return Optional.of(exchangeId);
        } finally {
            if (!started) {
                underWay.remove(id);
            }
        }
    }

    private void run(BrowsableDeadLetterQueueRepository repository, String id, Flow flow, FlowNode target,
                     ExchangeImpl exchange) {
        final ResubmissionMarker marker = new ResubmissionMarker();
        exchange.setProperty(IOKeys.RESUBMISSION_PROPERTY_NAME, marker);
        final AtomicBoolean returned = new AtomicBoolean();
        final FlowNode ending = BarrierCoordinator.endingWith(flow.getName(), target, () -> returned.set(true));
        final ExecutionProbe probe = context.getExecutionProbe();
        final FlowNode node = probe == null ? ending : probe.recording(flow.getName(), 1, ending);
        final Runnable onComplete = () -> {
            try {
                if (returned.get() && !marker.isDiscarded()) {
                    repository.remove(id);
                } else {
                    sysLogger.warn("Dead letter queue entry '{}' is kept: its resubmission failed and nothing took the "
                        + "exchange further", id);
                }
            } finally {
                underWay.remove(id);
            }
        };
        if (flow.isConsumerOfType(EventDrivenConsumerService.class)) {
            flow.getConsumerAs(EventDrivenConsumerService.class).startRunAt(node, exchange, onComplete);
        } else {
            // a source that polls has no queue to wait in
            FlowControl.runUnlessStopped(flow, () -> {
                try {
                    LogContext.run(flow.getName(), exchange, () -> node.process(exchange));
                } finally {
                    onComplete.run();
                }
            });
        }
    }

    private BrowsableDeadLetterQueueRepository repository() {
        final DeadLetterQueueRepository repository = context.getDeadLetterQueueRepository();
        if (repository instanceof BrowsableDeadLetterQueueRepository browsable) {
            return browsable;
        }
        throw new UnsupportedOperationException(String.format(
            "The dead letter queue cannot be read: %s does not implement %s",
            repository.getClass().getName(), BrowsableDeadLetterQueueRepository.class.getSimpleName()));
    }

    private Flow flowOf(DeadLetteredExchange entry) {
        final String flowName = entry.getFlowName();
        if (context.getFlowDefinition(flowName).isEmpty()) {
            throw refused(entry.getId(), "there is no flow named '" + flowName + "'");
        }
        return context.tryFindFlowByName(flowName)
            .orElseThrow(() -> refused(entry.getId(), "the context has not started"));
    }

    private static FlowNode targetOf(Flow flow, DeadLetteredExchange entry) {
        final String step = entry.getFailedProcessor();
        final FlowNode first = flow.getConsumer().getNext();
        if (step == null) {
            return first;
        }
        for (FlowNode node = first; node != null; node = node.getNext()) {
            if (step.equals(node.getProcessorName())) {
                return node;
            }
        }
        if (step.equals(flow.getConsumer().getProcessorName())) {
            return first;
        }
        throw refused(entry.getId(), "flow '" + flow.getName() + "' has no step '" + step + "' any more");
    }

    private static ExchangeImpl readBack(DeadLetteredExchange entry) {
        if (entry.getExchangeData() == null) {
            throw refused(entry.getId(), "it has no exchange data");
        }
        try {
            return new ByteArrayToObjectConverter()
                .convert(BaseEncoding.base64().decode(entry.getExchangeData()), ExchangeImpl.class);
        } catch (RuntimeException | LinkageError failure) {
            throw new IllegalStateException(String.format(
                "Dead letter queue entry '%s' cannot be resubmitted: its exchange cannot be read back", entry.getId()),
                failure);
        }
    }

    private static void prepare(ExchangeImpl exchange, Flow flow) {
        OF_THE_FAILED_RUN.forEach(exchange::removeProperty);
        if (exchange.getProperty(IOKeys.FLOW_EXECUTION_LAST_EXECUTED_FLOW_PROPERTY_NAME, String.class) == null) {
            exchange.setProperty(IOKeys.FLOW_EXECUTION_LAST_EXECUTED_FLOW_PROPERTY_NAME, flow.getName());
        }
    }

    private static IllegalStateException refused(String id, String why) {
        return new IllegalStateException(
            String.format("Dead letter queue entry '%s' cannot be resubmitted: %s", id, why));
    }

}
