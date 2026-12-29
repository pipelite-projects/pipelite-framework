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
package io.pipelite.core.flow.aggregate;

import io.pipelite.core.concurrent.internal.DefaultThreadFactory;
import io.pipelite.core.consumer.internal.EventDrivenConsumerService;
import io.pipelite.core.context.internal.AbstractService;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.flow.internal.Flow;
import io.pipelite.core.flow.FlowNodeLocator;
import io.pipelite.core.flow.internal.AbstractFlowNode;
import io.pipelite.core.flow.internal.FlowNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import io.pipelite.core.execution.internal.ExecutionProbe;
import io.pipelite.core.execution.internal.LogContext;
import io.pipelite.core.flow.control.internal.FlowControl;

/**
 * Looks after the aggregates on a schedule (issue #163): closes the groups whose time is over and releases them, or
 * sends them to the dead letter queue, takes up again what a crash left closed by the timeout, and forgets the
 * tombstones of the groups that were done with. A group is closed at the first run after its time, so up to one period
 * late.
 * <p>
 * What a timeout releases goes on <strong>on the workers of the flow of the aggregate</strong>, under the
 * {@code concurrency} of that flow, never on the thread of this service. The group is marked done only when that has
 * finished, so a crash in between leaves it closed by the timeout, and the next run releases it again.
 */
public final class AggregateMaintenanceService extends AbstractService {

    private static final String THREAD_ROLE = "aggregate";
    private static final long STOP_TIMEOUT_MILLIS = 5_000;

    private final Logger sysLogger = LoggerFactory.getLogger(getClass());

    private final InternalPipeliteContext context;
    private final Duration period;
    /** The groups being released now, so a run that starts meanwhile does not release them a second time. */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private ScheduledExecutorService executor;

    public AggregateMaintenanceService(InternalPipeliteContext context, Duration period) {
        this.context = Objects.requireNonNull(context, "context is required and cannot be null");
        this.period = Objects.requireNonNull(period, "period is required and cannot be null");
        if (period.isZero() || period.isNegative()) {
            throw new IllegalArgumentException("the period of the maintenance of the aggregates must be positive, got " + period);
        }
    }

    @Override
    public void doStart() {
        executor = Executors.newSingleThreadScheduledExecutor(new DefaultThreadFactory(THREAD_ROLE));
        // scheduleWithFixedDelay, and a run that never throws: a scheduled task that throws is cancelled for good
        executor.scheduleWithFixedDelay(this::runOnce, period.toMillis(), period.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void doStop() {
        if (executor == null) {
            return;
        }
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(STOP_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                sysLogger.warn("The maintenance of the aggregates did not stop within {}ms", STOP_TIMEOUT_MILLIS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        executor = null;
    }

    void runOnce() {
        try {
            maintain(Instant.now());
        } catch (Throwable failure) {
            sysLogger.error("The maintenance of the aggregates failed, it will run again", failure);
        }
    }

    /** One run: what is due at {@code now}. */
    void maintain(Instant now) {
        final AggregateRepository repository = context.getAggregateRepository();
        for (AggregateState state : repository.findDue(now)) {
            try {
                handle(repository, state, now);
            } catch (RuntimeException failure) {
                sysLogger.error("Unable to look after the group '{}' of the aggregate '{}'", state.getKey(), state.getAggregateId(), failure);
            }
        }
    }

    private void handle(AggregateRepository repository, AggregateState state, Instant now) {
        switch (state.getStatus()) {
            case DONE -> repository.remove(state.getAggregateId(), state.getKey());
            case COMPLETED -> {
                // An arrival closed it and carries the group on, and its replay from the inbox is what repeats the release
                // after a crash; one that is still here a whole wait later is stale.
                if (!state.getDueAt().plus(state.getTimeout()).isAfter(now)) {
                    repository.remove(state.getAggregateId(), state.getKey());
                }
            }
            case OPEN, TIMED_OUT -> expire(state);
        }
    }

    private void expire(AggregateState state) {
        final String id = state.getAggregateId() + "#" + state.getKey();
        if (!inFlight.add(id)) {
            return;
        }
        final boolean[] dispatched = {false};
        try {
            final Optional<Flow> flow = context.tryFindFlowByName(state.getFlowName());
            final FlowNode found = flow.flatMap(f -> FlowNodeLocator.findByProcessorName(f, state.getNodeName())).orElse(null);
            if (!(found instanceof AggregateNode node)) {
                // The flow was renamed or removed since the group was written: it stays, for a context that has it again.
                sysLogger.warn("Unable to look after the group '{}': no registered flow '{}' has the aggregate '{}'",
                    state.getKey(), state.getFlowName(), state.getNodeName());
                return;
            }
            node.expire(state.getKey(), (flowName, exchange, action, onComplete) -> {
                dispatched[0] = true;
                dispatch(flow.get(), exchange, action, () -> {
                    try {
                        onComplete.run();
                    } finally {
                        inFlight.remove(id);
                    }
                });
            });
        } finally {
            if (!dispatched[0]) {
                inFlight.remove(id);
            }
        }
    }

    private void dispatch(Flow flow, ExchangeImpl exchange, Consumer<ExchangeImpl> action, Runnable onComplete) {
        final ResumeNode target = new ResumeNode(action);
        target.setFlowName(flow.getName());
        target.setProcessorName("aggregate-timeout");
        final ExecutionProbe probe = context.getExecutionProbe();
        final FlowNode recorded = probe == null ? target : probe.recordingMade(flow.getName(), target);
        if (flow.isConsumerOfType(EventDrivenConsumerService.class)) {
            flow.getConsumerAs(EventDrivenConsumerService.class).resumeAt(recorded, exchange, onComplete);
        } else {
            context.getSourceWorkerPool().execute(() -> FlowControl.runUnlessStopped(flow, () -> {
                try {
                    LogContext.run(flow.getName(), exchange, () -> recorded.process(exchange));
                } finally {
                    onComplete.run();
                }
            }));
        }
    }

    /** A node that runs one step of the release: it is what the workers of the flow are asked to process. */
    private static final class ResumeNode extends AbstractFlowNode {

        private final Consumer<ExchangeImpl> action;

        private ResumeNode(Consumer<ExchangeImpl> action) {
            this.action = action;
        }

        @Override
        public void process(ExchangeImpl exchange) {
            action.accept(exchange);
        }
    }
}
