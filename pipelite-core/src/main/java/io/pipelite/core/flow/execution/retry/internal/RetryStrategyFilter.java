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

import io.pipelite.core.flow.barrier.ExecutionTracker;
import io.pipelite.core.flow.barrier.BarrierCoordinator;
import io.pipelite.common.support.Preconditions;
import io.pipelite.core.context.PipeliteContext;
import io.pipelite.core.flow.RetryChannelExceptionHandler;
import io.pipelite.core.flow.execution.FlowExecutionDump;
import io.pipelite.core.flow.execution.FlowExecutionDumpRepository;
import io.pipelite.core.flow.execution.deadletter.DeadLetterQueueRepository;
import io.pipelite.core.flow.execution.deadletter.DeadLetteredExchange;
import io.pipelite.core.flow.execution.dump.SerializedFlowExecutionDump;
import io.pipelite.common.support.serialization.BaseEncoding;
import io.pipelite.common.support.serialization.Base64ObjectSerializer;
import io.pipelite.common.support.serialization.ByteArrayToObjectConverter;
import io.pipelite.common.support.serialization.ObjectSerializer;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.definition.FlowDefinition;
import io.pipelite.dsl.process.ExceptionHandler;
import io.pipelite.dsl.process.ProcessContribution;
import io.pipelite.dsl.process.Processor;
import io.pipelite.core.context.internal.IOKeys;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import io.pipelite.core.execution.internal.ExecutionProbe;
import io.pipelite.core.execution.internal.RunOutcome;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.execution.internal.LogContext;

/**
 * Decides whether a failed message has exhausted its configured retry attempts. On exhaustion,
 * routes to the flow's configured dead-letter channel (if any) instead of always dropping the
 * message — see {@code RetryChannelExceptionHandler}, which copies both {@code maxAttempts} and
 * the dead-letter URL onto every {@link FlowExecutionDump} it creates, since this filter is a
 * single instance shared by every flow's dumps and has no other way to know a given dump's
 * owning flow's configuration.
 */
/**
 * Package-private since #82: constructed only by {@link RetryChannelDefinitionFactory}, in this
 * same package.
 */
class RetryStrategyFilter implements Processor {

    private final Logger sysLogger = LoggerFactory.getLogger(getClass());

    private final PipeliteContext pipeliteContext;
    private final FlowExecutionDumpRepository dumpRepository;
    private final DeadLetterQueueRepository deadLetterQueueRepository;
    private final BarrierCoordinator barrierCoordinator;
    private final ByteArrayToObjectConverter converter;
    private final ObjectSerializer objectSerializer;

    RetryStrategyFilter(PipeliteContext pipeliteContext, FlowExecutionDumpRepository dumpRepository,
                         DeadLetterQueueRepository deadLetterQueueRepository, BarrierCoordinator barrierCoordinator) {
        Preconditions.notNull(pipeliteContext, "pipeliteContext is required and cannot be null");
        Preconditions.notNull(dumpRepository, "dumpRepository is required and cannot be null");
        Preconditions.notNull(deadLetterQueueRepository, "deadLetterQueueRepository is required and cannot be null");
        this.pipeliteContext = pipeliteContext;
        this.dumpRepository = dumpRepository;
        this.deadLetterQueueRepository = deadLetterQueueRepository;
        this.barrierCoordinator = Preconditions.notNull(barrierCoordinator, "barrierCoordinator is required and cannot be null");
        this.converter = new ByteArrayToObjectConverter();
        this.objectSerializer = new Base64ObjectSerializer();
    }

    @Override
    public void process(Exchange exchange, ProcessContribution contribution) {

        final FlowExecutionDump executionDump = exchange.getInputPayloadAs(FlowExecutionDump.class);
        if(executionDump.getAttemptNumber() > executionDump.getMaxAttempts()){

            contribution.stopExecution();

            switch (executionDump.getExhaustionAction()) {
                case DEAD_LETTER_CHANNEL -> routeToDeadLetterTarget(executionDump);
                case BUILT_IN_DLQ -> routeToBuiltInDeadLetterQueue(executionDump);
                case FLOW_EXCEPTION_HANDLER -> invokeFlowExceptionHandler(executionDump);
                case NONE -> {
                    if (sysLogger.isErrorEnabled()) {
                        // Same "make it visible, not silent" fix as GlobalDefaultExceptionHandler
                        // (#87) - reachable today only as a defensive fallback, since the DSL now
                        // requires every .withRetry(...) to declare an exhaustion action.
                        sysLogger.error("FlowExecutionDump {} discarded after exhausting {} attempt(s) - " +
                                "no exhaustion action is configured for this flow, so no further recovery was attempted",
                            executionDump.getId(), executionDump.getMaxAttempts());
                    }
                }
            }

            // Execution stops here either way - every outcome above is final for this dump, so
            // it is now safe to remove (see #58: removing any earlier, before the outcome was
            // known, is exactly the gap this filter exists to close).
            notifyExhausted(executionDump);
            dumpRepository.remove(executionDump.getId());
        }

    }

    /** The attempts are over: for the barriers that await the flow it is a definitive failure. Never affects the retry channel. */
    private void notifyExhausted(FlowExecutionDump executionDump) {
        try {
            final ExchangeImpl recoveredExchange = tryDecodeExchange(executionDump);
            if (recoveredExchange != null) {
                reportExhausted(executionDump, recoveredExchange);
            }
            final ExecutionTracker tracker = recoveredExchange == null ? null : ExecutionTracker.of(recoveredExchange);
            if (tracker != null) {
                barrierCoordinator.executionExhausted(tracker);
            }
        } catch (RuntimeException failure) {
            sysLogger.warn("The barriers could not be told that FlowExecutionDump {} was exhausted", executionDump.getId(), failure);
        }
    }

    /** The run that the last failed attempt left as retrying ends here (issue #194). */
    private void reportExhausted(FlowExecutionDump executionDump, ExchangeImpl exchange) {
        final ExecutionProbe probe = pipeliteContext instanceof InternalPipeliteContext internalContext
            ? internalContext.getExecutionProbe() : null;
        if (probe == null || !probe.isRecording()) {
            return;
        }
        final RunOutcome outcome = switch (executionDump.getExhaustionAction()) {
            case DEAD_LETTER_CHANNEL, BUILT_IN_DLQ -> RunOutcome.DEAD_LETTERED;
            case FLOW_EXCEPTION_HANDLER, NONE -> RunOutcome.FAILED;
        };
        final Class<?> exceptionType = exchange.getProperty(IOKeys.FAILURE_EXCEPTION_TYPE_PROPERTY_NAME, Class.class);
        // the attempt of the dump is the one that will not be made
        probe.ended(executionDump.getFlowName(), exchange, executionDump.getAttemptNumber() - 1, outcome,
            executionDump.getFailedProcessor(), exceptionType != null ? exceptionType.getName() : null,
            exchange.getProperty(IOKeys.FAILURE_EXCEPTION_MESSAGE_PROPERTY_NAME, String.class));
    }

    private void routeToDeadLetterTarget(FlowExecutionDump executionDump) {
        final String deadLetterTarget = executionDump.getDeadLetterTarget();
        final ExchangeImpl recoveredExchange = tryDecodeExchange(executionDump);
        if(recoveredExchange == null){
            if(sysLogger.isWarnEnabled()){
                sysLogger.warn("FlowExecutionDump {} has no recoverable exchange data, unable to route to dead letter target '{}'",
                    executionDump.getId(), deadLetterTarget);
            }
        } else {
            // A URL, delivered exactly like DeadLetterChannelExceptionHandler delivers it on the
            // first failure (issue #102): before, this path only knew how to look a flow up by
            // name, so a queue:// or kafka:// target was searched for as a flow named after the
            // URL, never found, and the exhausted exchange was lost with a warning (issue #99).
            pipeliteContext.supplyExchange(deadLetterTarget, recoveredExchange);
        }
    }

    private void routeToBuiltInDeadLetterQueue(FlowExecutionDump executionDump) {
        final ExchangeImpl recoveredExchange = tryDecodeExchange(executionDump);
        if(recoveredExchange == null){
            if(sysLogger.isWarnEnabled()){
                sysLogger.warn("FlowExecutionDump {} has no recoverable exchange data, unable to route to the built-in dead letter queue",
                    executionDump.getId());
            }
            return;
        }
        // Built directly from executionDump/recoveredExchange rather than via
        // DeadLetteredExchangeFactory: that factory is designed for the first-failure capture
        // path and needs a live Throwable, which never survives here - AbstractFlowExecutionDump#
        // failureException is transient, only the formatted stackTrace string round-trips through
        // a saved/reloaded dump (see FlowExecutionDump's own Javadoc).
        final DeadLetteredExchange entry = DeadLetteredExchange.createNow(executionDump.getId(), executionDump.getFlowName());
        entry.setSourceEndpointResource(executionDump.getSourceEndpointResource());
        entry.setFailedProcessor(executionDump.getFailedProcessor());
        // FAILURE_EXCEPTION_TYPE_PROPERTY_NAME is stored as a live Class object (see
        // FailureProperties#record), not a String - reading it as one would throw ClassCastException.
        final Class<?> exceptionType = recoveredExchange.getProperty(IOKeys.FAILURE_EXCEPTION_TYPE_PROPERTY_NAME, Class.class);
        entry.setExceptionType(exceptionType != null ? exceptionType.getName() : null);
        entry.setExceptionMessage(recoveredExchange.getProperty(IOKeys.FAILURE_EXCEPTION_MESSAGE_PROPERTY_NAME, String.class));
        entry.setStackTrace(executionDump.getStackTrace());
        final String serializedExchangeData = objectSerializer.serializeObject(recoveredExchange);
        entry.setExchangeData(serializedExchangeData, objectSerializer.getEncoding());
        deadLetterQueueRepository.save(entry);
    }

    private void invokeFlowExceptionHandler(FlowExecutionDump executionDump) {
        final ExchangeImpl recoveredExchange = tryDecodeExchange(executionDump);
        if(recoveredExchange == null){
            if(sysLogger.isWarnEnabled()){
                sysLogger.warn("FlowExecutionDump {} has no recoverable exchange data, unable to invoke the flow's custom exception handler",
                    executionDump.getId());
            }
            return;
        }
        // The custom ExceptionHandler itself is never serialized into the dump (it's often a
        // lambda; requiring Serializable would be a new, unwelcome constraint) - instead the
        // current Flow is re-resolved by name and its currently-configured ExceptionHandler is
        // read fresh. Same assumption PipeliteFlowExecutionDumpSurvivesRestartIntegrationTest
        // already relies on: a flow's DSL definition is re-declared identically on every process
        // start, restart included.
        final Optional<FlowDefinition> flowDefinition = pipeliteContext.getFlowDefinition(executionDump.getFlowName());
        final RetryChannelExceptionHandler handler = flowDefinition
            .map(definition -> definition.<RetryChannelExceptionHandler>getExceptionHandler(RetryChannelExceptionHandler.class))
            .orElse(null);
        final ExceptionHandler exhaustionExceptionHandler = handler != null ? handler.getExhaustionExceptionHandler() : null;
        if (exhaustionExceptionHandler == null) {
            if (sysLogger.isWarnEnabled()) {
                sysLogger.warn("Flow '{}' has no currently-configured exhaustion ExceptionHandler, unable to invoke it for FlowExecutionDump {}",
                    executionDump.getFlowName(), executionDump.getId());
            }
            return;
        }
        // The original Throwable never survives (transient, see routeToBuiltInDeadLetterQueue's
        // own comment) - reconstructed as a plain RuntimeException carrying the recorded stack
        // trace text, so the custom handler still has something meaningful to log.
        final Throwable reconstructedException = new RuntimeException(
            "Retry attempts exhausted - original stack trace:\n" + executionDump.getStackTrace());
        LogContext.run(executionDump.getFlowName(), recoveredExchange, () -> {
            LogContext.step(executionDump.getFlowName(), executionDump.getFailedProcessor(), recoveredExchange);
            exhaustionExceptionHandler.handleException(reconstructedException, recoveredExchange);
        });
    }

    private ExchangeImpl tryDecodeExchange(FlowExecutionDump executionDump) {
        if(!(executionDump instanceof SerializedFlowExecutionDump)){
            return null;
        }
        final SerializedFlowExecutionDump serialized = (SerializedFlowExecutionDump) executionDump;
        if(serialized.getExchangeData() == null){
            return null;
        }
        final byte[] exchangeContent = BaseEncoding.base64().decode(serialized.getExchangeData());
        return converter.convert(exchangeContent, ExchangeImpl.class);
    }

}
