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

import io.pipelite.core.context.PipeliteContextAware;
import io.pipelite.core.context.internal.IOKeys;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.correlation.CorrelationKeys;
import io.pipelite.core.definition.builder.aggregate.AggregateSpec;
import io.pipelite.core.exchange.internal.ExchangeFactory;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.HeadersImpl;
import io.pipelite.core.exchange.internal.PropertyScope;
import io.pipelite.core.flow.execution.deadletter.DeadLetterQueueRepository;
import io.pipelite.core.flow.execution.deadletter.DeadLetteredExchangeFactory;
import io.pipelite.core.flow.internal.AbstractFlowNode;
import io.pipelite.core.flow.split.SplitClosure;
import io.pipelite.dsl.Exchange;
import io.pipelite.dsl.aggregate.AggregateHeaders;
import io.pipelite.dsl.aggregate.TimeoutAction;
import io.pipelite.dsl.split.SplitHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;
import io.pipelite.core.context.internal.DescribesConfiguration;
import java.util.LinkedHashMap;
import java.util.Map;
import io.pipelite.core.exchange.internal.Lineage;
import io.pipelite.core.execution.internal.ExecutionProbe;
import io.pipelite.core.execution.internal.ExecutionRun;
import io.pipelite.core.execution.internal.RunOutcome;
import io.pipelite.core.execution.internal.LogContext;

/**
 * Holds the exchanges that reach it, in groups, until a group is complete, then lets one exchange go on (issue #163).
 * Each arrival is written to the {@link AggregateRepository} before this node returns, and returning is what
 * acknowledges the arrival to the durable inbox of its flow: an exchange that has to wait is therefore safe. The
 * arrival that completes the group carries on with the rest of the flow on its own thread, and the state is marked done
 * only when that has returned, so a crash in between replays the release (at-least-once downstream, like everything
 * else in the framework).
 * <p>
 * A group that the timeout closes before it is complete is looked after by the maintenance of the aggregates, see
 * {@link #expire}. An exchange that arrives for a group that is already closed is late: it goes to the dead letter
 * queue.
 * <p>
 * Package-private (#82): construct via {@link AggregateNodeFactory#aggregate(AggregateSpec)}.
 */
class AggregateNode extends AbstractFlowNode implements PipeliteContextAware, SplitClosure, DescribesConfiguration {

    /** Runs a release on the workers of the flow of the aggregate; implemented by the maintenance. */
    interface Dispatcher {
        void dispatch(String flowName, ExchangeImpl exchange, Consumer<ExchangeImpl> action, Runnable onComplete);
    }

    private enum Kind {
        WAITING, IGNORED, LATE, COMPLETED
    }

    private record Arrival(Kind kind, String key, String contributor, List<AggregateContribution> contributions,
                           Integer expected, Instant createdAt) {
    }

    /** A group the timeout closed: what the maintenance has to release or give up. */
    private record Closed(String key, List<AggregateContribution> contributions, Integer expected, Instant createdAt,
                          Duration timeout) {
    }

    /** The key of the one group that is open when the aggregate does not correlate. */
    private static final String SINGLE_GROUP_KEY = "*";

    private final Logger sysLogger = LoggerFactory.getLogger(getClass());

    private final AggregateSpec spec;
    private final Supplier<Instant> clock;
    private InternalPipeliteContext pipeliteContext;
    private ExchangeFactory exchangeFactory;
    private AggregateRepository repository;
    private Duration timeout;

    AggregateNode(AggregateSpec spec) {
        this(spec, Instant::now);
    }

    AggregateNode(AggregateSpec spec, Supplier<Instant> clock) {
        this.spec = Objects.requireNonNull(spec, "spec is required and cannot be null");
        this.clock = Objects.requireNonNull(clock, "clock is required and cannot be null");
        this.timeout = spec.getTimeout().orElse(null);
    }

    @Override
    public void setPipeliteContext(InternalPipeliteContext pipeliteContext) {
        Objects.requireNonNull(pipeliteContext, "pipeliteContext is required and cannot be null");
        this.pipeliteContext = pipeliteContext;
        this.exchangeFactory = pipeliteContext.getExchangeFactory();
        this.repository = pipeliteContext.getAggregateRepository();
        if (timeout == null) {
            timeout = pipeliteContext.getAggregateDefaultTimeout();
        }
    }

    AggregateSpec spec() {
        return spec;
    }

    /** Stable and addressable, so the state of this aggregate can be found by name. */
    String aggregateId() {
        return getFlowName() + "/" + getProcessorName();
    }

    @Override
    public void process(ExchangeImpl exchange) {

        final Arrival arrival;
        try {
            preProcessExchange(exchange);
            arrival = register(exchange);
        } catch (RuntimeException exception) {
            sysLogger.error("An underlying error occurred processing message", exception);
            handleFailure(exception, exchange);
            return;
        }

        switch (arrival.kind()) {
            case WAITING -> {
                ExecutionRun.outcome(RunOutcome.AGGREGATED);
                sysLogger.debug("Aggregate '{}' key '{}': '{}' arrived, waiting for the rest of the group",
                    aggregateId(), arrival.key(), arrival.contributor());
                postProcessExchange(exchange);
            }
            case IGNORED -> {
                ExecutionRun.outcome(RunOutcome.AGGREGATED);
                sysLogger.debug("Aggregate '{}' key '{}': '{}' ignored, it had already arrived",
                    aggregateId(), arrival.key(), arrival.contributor());
                postProcessExchange(exchange);
            }
            case LATE -> {
                final AggregateLateException late = new AggregateLateException(aggregateId(), arrival.key(), arrival.contributor());
                ExecutionRun.failed(late, getProcessorName());
                if (deadLetter(exchange, late)) {
                    ExecutionRun.outcome(RunOutcome.DEAD_LETTERED);
                }
                postProcessExchange(exchange);
            }
            case COMPLETED -> {
                ExecutionRun.outcome(RunOutcome.AGGREGATED);
                release(exchange, arrival);
            }
        }
    }

    private Arrival register(ExchangeImpl exchange) {

        final String aggregateId = aggregateId();
        final String key = spec.getCorrelation().map(correlation -> CorrelationKeys.keyOf(correlation, exchange)).orElse(SINGLE_GROUP_KEY);
        final String contributor = contributorOf(exchange);
        final Integer expected = expectedBy(exchange);
        final AggregateContribution contribution = AggregateContribution.of(contributor, exchange);
        final Duration groupTimeout = timeout;

        return repository.update(aggregateId, key,
            () -> AggregateState.open(aggregateId, getFlowName(), getProcessorName(), key, clock.get(), groupTimeout),
            state -> arrive(state, contribution, expected, key));
    }

    /**
     * Who the exchange counts as: its idempotency key, which is the same each time the work is repeated, so an exchange
     * replayed after a crash counts once. The elements of a split have one each (the key of the exchange that was
     * split followed by the position).
     */
    private static String contributorOf(ExchangeImpl exchange) {
        final String idempotencyKey = exchange.getIdempotencyKey();
        return idempotencyKey != null ? idempotencyKey : exchange.getInput().getId();
    }

    private Integer expectedBy(ExchangeImpl exchange) {
        if (spec.getExpectedCount().isPresent()) {
            return spec.getExpectedCount().get();
        }
        if (spec.getExpectedHeader().isEmpty()) {
            return null;
        }
        final String header = spec.getExpectedHeader().get();
        final Object value = exchange.tryGetHeaderAs(header, Object.class).orElse(null);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                // reported below
            }
        }
        throw new IllegalStateException(String.format(
            "Aggregate '%s' expects the number of exchanges of a group in the header '%s', and the exchange has %s",
            aggregateId(), header, value == null ? "no such header" : "'" + value + "'"));
    }

    /** Runs alone for the key: the one place where an arrival is counted and the group is closed. */
    private Arrival arrive(AggregateState state, AggregateContribution contribution, Integer expected, String key) {

        final String contributor = contribution.getContributorId();
        switch (state.getStatus()) {
            case DONE:
            case TIMED_OUT:
                return new Arrival(Kind.LATE, key, contributor, List.of(), null, null);
            case COMPLETED:
                // The contributor that closed the state, replayed after a crash, closes it again: the rest of the
                // flow did not finish. Any other arrival is late.
                if (contributor.equals(state.getClosedBy())) {
                    return new Arrival(Kind.COMPLETED, key, contributor, state.contributions(), state.getExpected(), state.getCreatedAt());
                }
                return new Arrival(Kind.LATE, key, contributor, List.of(), null, null);
            default:
                if (state.hasContributor(contributor)) {
                    return new Arrival(Kind.IGNORED, key, contributor, List.of(), null, null);
                }
                state.add(contribution);
                if (expected != null) {
                    state.setExpected(expected);
                }
                if (state.getExpected() != null && state.size() >= state.getExpected()) {
                    state.complete(contributor);
                    return new Arrival(Kind.COMPLETED, key, contributor, state.contributions(), state.getExpected(), state.getCreatedAt());
                }
                return new Arrival(Kind.WAITING, key, contributor, List.of(), null, null);
        }
    }

    private void release(ExchangeImpl current, Arrival arrival) {

        final ExchangeImpl released;
        try {
            released = buildReleased(current, arrival.key(), arrival.contributions(), arrival.expected(), arrival.createdAt(), false, null);
            postProcessExchange(released);
        } catch (RuntimeException exception) {
            // The state stays closed by this arrival: a retry of the step, or the replay of the arrival, releases again.
            sysLogger.error("An underlying error occurred releasing the aggregate", exception);
            handleFailure(exception, current);
            return;
        }

        if (next != null) {
            goOnWith(released);
        }
        markDone(arrival.key());
    }

    /**
     * What goes on: the headers of the first contribution, without the ones of the split it may come from, plus the
     * headers that say what it is made of; the properties of the exchange this thread is processing that an exchange
     * in the same execution inherits (none when the timeout released it); and the payload the release policy makes of
     * the contributions. Its idempotency key is the one of the group, which is the same each time the group is released.
     */
    private ExchangeImpl buildReleased(ExchangeImpl current, String key, List<AggregateContribution> contributions,
                                       Integer expected, Instant createdAt, boolean incomplete, HeadersImpl baseHeaders) {

        final List<AggregateContribution> ordered = inCollectionOrder(contributions);
        final AggregateContribution first = ordered.isEmpty() ? null : ordered.get(0);
        final HeadersImpl headers;
        if (baseHeaders != null) {
            headers = baseHeaders;
        } else {
            headers = first != null ? first.getHeaders() : new HeadersImpl();
            leaveTheSplit(headers);
        }
        headers.putHeader(AggregateHeaders.SIZE, contributions.size());
        if (expected != null) {
            headers.putHeader(AggregateHeaders.EXPECTED, expected);
        }
        if (incomplete) {
            headers.putHeader(AggregateHeaders.INCOMPLETE, true);
        }

        final Object payload = switch (spec.getRelease().getKind()) {
            case FIRST -> first != null ? first.getPayload() : null;
            case ALL -> {
                final List<Object> payloads = new ArrayList<>();
                ordered.forEach(contribution -> payloads.add(contribution.getPayload()));
                yield payloads;
            }
            case AGGREGATE -> spec.getRelease().getAggregator().apply(asExchanges(ordered));
        };

        final ExchangeImpl released = exchangeFactory.createExchange(headers, first != null ? first.getPayload() : null);
        if (current != null) {
            current.propertySet().forEach(property -> {
                if (PropertyScope.of(property.getKey()).inheritedWithinAnExecution()) {
                    released.setProperty(property.getKey(), property.getValue());
                }
            });
        }
        released.setProperty(IOKeys.IDEMPOTENCY_KEY_PROPERTY_NAME,
            aggregateId() + "/" + key + "/" + (createdAt != null ? createdAt.toEpochMilli() : "0"));
        released.setOutputPayload(payload);
        // With no contribution, an empty split, it is a child of the exchange that was split (issue #194)
        final Lineage lineage = ordered.isEmpty() && current != null
            ? Lineage.of(current).child(released.getInput().getId())
            : Lineage.joining(ordered.stream().map(AggregateContribution::getLineage).toList(), released.getInput().getId());
        lineage.applyTo(released);
        return released;
    }

    /**
     * The released exchange is no longer an element of the split it comes from: it has the id, position and size of the
     * split outside that one, if there is one, and none otherwise.
     */
    private static void leaveTheSplit(HeadersImpl headers) {
        headers.removeHeader(SplitHeaders.ID);
        headers.removeHeader(SplitHeaders.INDEX);
        headers.removeHeader(SplitHeaders.SIZE);
        final String outer = headers.tryGetHeader(SplitHeaders.OUTER).orElse(null);
        if (outer == null) {
            return;
        }
        final int cut = outer.lastIndexOf(';');
        final String[] frame = (cut < 0 ? outer : outer.substring(cut + 1)).split("\\|");
        headers.putHeader(SplitHeaders.ID, frame[0]);
        headers.putHeader(SplitHeaders.INDEX, Integer.parseInt(frame[1]));
        headers.putHeader(SplitHeaders.SIZE, Integer.parseInt(frame[2]));
        if (cut < 0) {
            headers.removeHeader(SplitHeaders.OUTER);
        } else {
            headers.putHeader(SplitHeaders.OUTER, outer.substring(0, cut));
        }
    }

    /**
     * The contributions in the order of the collection when they all come from a split, so that the list has the
     * element {@code i} at the position {@code i} however late a retried element arrived; in arrival order otherwise.
     */
    private static List<AggregateContribution> inCollectionOrder(List<AggregateContribution> contributions) {
        final boolean fromASplit = !contributions.isEmpty() && contributions.stream()
            .allMatch(contribution -> contribution.getHeaders().tryGetHeaderAs(SplitHeaders.INDEX, Integer.class).isPresent());
        if (!fromASplit) {
            return contributions;
        }
        final List<AggregateContribution> sorted = new ArrayList<>(contributions);
        sorted.sort(Comparator.comparingInt(contribution ->
            contribution.getHeaders().tryGetHeaderAs(SplitHeaders.INDEX, Integer.class).orElseThrow()));
        return sorted;
    }

    private List<Exchange> asExchanges(List<AggregateContribution> contributions) {
        final List<Exchange> exchanges = new ArrayList<>();
        for (AggregateContribution contribution : contributions) {
            exchanges.add(exchangeFactory.createExchange(contribution.getHeaders(), contribution.getPayload()));
        }
        return exchanges;
    }

    private void markDone(String key) {
        final Instant forgetAt = clock.get().plus(timeout);
        repository.update(aggregateId(), key, () -> null, state -> {
            state.markDone(forgetAt);
            return null;
        });
    }

    // ---- an empty split ----

    /**
     * The split this aggregate closes had no element: there is no group, and the aggregate lets go on one exchange
     * with an empty list (issue #163), as if the group had been complete with nothing in it.
     */
    @Override
    public void splitWasEmpty(ExchangeImpl splitExchange) {
        if (next == null) {
            return;
        }
        // The headers are those of the exchange that was split, which are already the ones of the split outside it, if any.
        final ExchangeImpl released = buildReleased(splitExchange, splitExchange.getIdempotencyKey() != null
            ? splitExchange.getIdempotencyKey() : splitExchange.getInput().getId(), List.of(), 0, null, false,
            new HeadersImpl((HeadersImpl) splitExchange.getHeaders()));
        postProcessExchange(released);
        goOnWith(released);
    }

    /** What the group releases is another exchange: it has a run of its own (issue #194). */
    private void goOnWith(ExchangeImpl released) {
        LogContext.run(getFlowName(), released, () -> ExecutionRun.child(released, () -> {
            stepReached(released);
            next.process(exchangeFactory.nextExchange(released));
        }));
    }

    // ---- the timeout ----

    /**
     * Looks after the group of {@code key} on behalf of the maintenance: if its time is over it is closed, and then
     * released, flagged as incomplete, or sent to the dead letter queue, according to the aggregate. A group that
     * the timeout closed in a run that did not finish (the process stopped) is taken up again here. Does nothing for a
     * group that completed meanwhile.
     */
    void expire(String key, Dispatcher dispatcher) {
        final Instant now = clock.get();
        final Closed closed = repository.update(aggregateId(), key, () -> null, state -> {
            if (state.getStatus() == AggregateState.Status.OPEN && !state.getExpiresAt().isAfter(now)) {
                state.timeOut();
            } else if (state.getStatus() != AggregateState.Status.TIMED_OUT) {
                return null;
            }
            return new Closed(key, state.contributions(), state.getExpected(), state.getCreatedAt(), state.getTimeout());
        });
        if (closed == null) {
            return;
        }
        if (spec.getOnTimeout() == TimeoutAction.DEAD_LETTER) {
            giveUp(closed);
            return;
        }
        final ExchangeImpl released = buildReleased(null, closed.key(), closed.contributions(), closed.expected(), closed.createdAt(), true, null);
        dispatcher.dispatch(getFlowName(), released, resumed -> {
            stepReached(resumed);
            postProcessExchange(resumed);
            if (next != null) {
                next.process(exchangeFactory.nextExchange(resumed));
            }
        }, () -> markDone(closed.key()));
    }

    private void giveUp(Closed closed) {
        final AggregateTimeoutException timeoutException = new AggregateTimeoutException(aggregateId(), closed.key(),
            closed.timeout(), closed.contributions().size(), closed.expected());
        for (AggregateContribution contribution : closed.contributions()) {
            final ExchangeImpl exchange = exchangeFactory.createExchange(contribution.getHeaders(), contribution.getPayload());
            if (contribution.getLineage() != null) {
                contribution.getLineage().applyTo(exchange);
            }
            if (!deadLetter(exchange, timeoutException)) {
                // Nowhere to put them: the group stays closed by the timeout, and the next run tries again.
                return;
            }
            final ExecutionProbe probe = pipeliteContext.getExecutionProbe();
            if (probe != null) {
                probe.ended(getFlowName(), exchange, 1, RunOutcome.DEAD_LETTERED, getProcessorName(),
                    timeoutException.getClass().getName(), timeoutException.getMessage());
            }
        }
        sysLogger.warn("{}: the group went to the dead letter queue", timeoutException.getMessage());
        markDone(closed.key());
    }

    /** Sends the exchange to the dead letter queue; {@code false} if there is none to take it. */
    private boolean deadLetter(ExchangeImpl exchange, RuntimeException failure) {
        final DeadLetterQueueRepository deadLetterQueue = pipeliteContext.getDeadLetterQueueRepository();
        final DeadLetteredExchangeFactory entryFactory = pipeliteContext.getDeadLetterQueueEntryFactory();
        if (deadLetterQueue == null || entryFactory == null) {
            sysLogger.warn("Aggregate '{}': there is no dead letter queue to take an exchange: {}", aggregateId(), failure.getMessage());
            return false;
        }
        exchange.setProperty(IOKeys.FLOW_EXECUTION_FAILED_PROCESSOR_PROPERTY_NAME, getProcessorName());
        if (exchange.getProperty(IOKeys.FLOW_EXECUTION_LAST_EXECUTED_FLOW_PROPERTY_NAME, String.class) == null) {
            exchange.setProperty(IOKeys.FLOW_EXECUTION_LAST_EXECUTED_FLOW_PROPERTY_NAME, getFlowName());
        }
        deadLetterQueue.save(entryFactory.create(failure, exchange));
        sysLogger.warn("{}: the exchange went to the dead letter queue", failure.getMessage());
        return true;
    }

    @Override
    public Map<String, String> describeConfiguration() {
        final Map<String, String> configuration = new LinkedHashMap<>();
        spec.getCorrelation().ifPresent(correlation -> configuration.put("correlation", correlation.toString()));
        spec.getExpectedCount().ifPresent(count -> configuration.put("expect", String.valueOf(count)));
        spec.getExpectedHeader().ifPresent(header -> configuration.put("expectFromHeader", header));
        configuration.put("release", spec.getRelease().getKind().name());
        // the field, not the spec: an aggregate that says no timeout takes the default of the context
        if (timeout != null) {
            configuration.put("timeout", timeout.toString());
        }
        configuration.put("onTimeout", spec.getOnTimeout().name());
        return configuration;
    }
}
