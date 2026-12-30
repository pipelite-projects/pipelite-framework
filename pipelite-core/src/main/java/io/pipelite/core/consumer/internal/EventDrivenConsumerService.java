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
package io.pipelite.core.consumer.internal;

import io.pipelite.core.channel.queue.QueueEndpoint;
import io.pipelite.dsl.process.ExceptionHandler;
import io.pipelite.core.context.internal.AbstractService;
import io.pipelite.core.concurrent.internal.DefaultThreadFactory;
import io.pipelite.dsl.definition.ExecutorType;
import io.pipelite.core.concurrent.internal.FlowNameAbbreviator;
import io.pipelite.core.concurrent.internal.SourceConcurrencyProperties;
import io.pipelite.core.concurrent.internal.SourceWorkerPoolAware;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.ExchangeFactory;
import io.pipelite.core.exchange.internal.ExchangeFactoryAware;
import io.pipelite.core.flow.internal.FlowNode;
import io.pipelite.core.flow.internal.ExchangePostProcessor;
import io.pipelite.core.flow.internal.ExchangePreProcessor;
import io.pipelite.core.flow.execution.inbox.DurableInbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.spi.endpoint.EndpointProperties;
import io.pipelite.core.execution.internal.ExecutionProbe;
import io.pipelite.core.execution.internal.ExecutionProbeAware;
import io.pipelite.core.execution.internal.LogContext;
import io.pipelite.core.flow.control.internal.FlowGate;
import io.pipelite.core.flow.control.internal.Suspendable;

public class EventDrivenConsumerService extends AbstractService implements Consumer, ExchangeFactoryAware, SourceWorkerPoolAware, DurableInboxAware, IdempotencyKeyAware, ExecutionProbeAware, QueuedConsumer, Suspendable {

    private static final String DEFAULT_ROLE = "event";
    private static final long SHUTDOWN_TIMEOUT_MILLIS = 30_000L;

    /**
     * Minimum semaphore permits ("in-flight" budget) a {@link PooledDispatchStrategy} dispatcher
     * thread must have available to itself before another dispatcher is added. Found empirically
     * during the issue #49 dispatcher-redesign spike: with fewer permits per dispatcher than this,
     * multiple dispatcher threads thrash contending for too few permits, which costs more in
     * coordination overhead than it buys in parallelism — see
     * {@code 2026-Q3-pipelite-dispatcher-redesign-spike.md} in the pipelite-framework-analysis
     * repository for the numbers (the naive {@code dispatcherCount = min(concurrency, cores)}
     * formula regressed badly at low concurrency; requiring this minimum fixed it).
     */
    static final int MIN_PERMITS_PER_DISPATCHER = 4;

    private final Logger logger = LoggerFactory.getLogger(getClass());

    private final EventDrivenConsumer eventDrivenConsumer;
    protected final ThreadFactory threadFactory;
    protected ExchangeFactory exchangeFactory;
    protected ExecutorService sourceWorkerPool;

    private DispatchStrategy dispatchStrategy;
    private java.util.function.Supplier<java.util.List<io.pipelite.core.flow.barrier.ExecutionTracker.Ordering>> heldKeys;

    public EventDrivenConsumerService(EventDrivenConsumer eventDrivenConsumer) {
        this(eventDrivenConsumer, DEFAULT_ROLE);
    }

    /**
     * Lets a subclass tied to a specific channel adapter (e.g. {@code KafkaConsumerService})
     * give its threads a more specific role than the generic {@value #DEFAULT_ROLE} — otherwise
     * a Kafka-backed flow's polling thread would be visually indistinguishable from a plain
     * {@code queue://}-style flow's dispatch thread(s) in a thread dump.
     */
    protected EventDrivenConsumerService(EventDrivenConsumer eventDrivenConsumer, String role) {
        this.eventDrivenConsumer = eventDrivenConsumer;
        // Lazily resolved: the flow name isn't set on eventDrivenConsumer yet at this point in
        // the flow-building lifecycle (FlowFactory calls setFlowName(...) right after this
        // constructor returns) — but threadFactory.newThread(...) itself is only actually
        // invoked later, in doStart(), by which time it is.
        threadFactory = new DefaultThreadFactory(role, () -> FlowNameAbbreviator.abbreviate(eventDrivenConsumer.getFlowName()));
    }

    @Override
    public int queuedExchanges() {
        return eventDrivenConsumer.queuedExchanges();
    }

    @Override
    public int queueCapacity() {
        return eventDrivenConsumer.queueCapacity();
    }

    @Override
    public boolean isBackPressured() {
        return eventDrivenConsumer.isBackPressured();
    }

    @Override
    public long receivedExchanges() {
        return eventDrivenConsumer.receivedExchanges();
    }

    @Override
    public void doStart() {

        final EndpointProperties properties = eventDrivenConsumer.getEndpoint().getProperties();
        final int concurrency = properties.getAsIntegerOrDefault(SourceConcurrencyProperties.CONCURRENCY, 1);
        // Validated even though BOUNDED_POOL is the only value today (mirrors TimeUnit.valueOf
        // in ScheduledPollingConsumerService) — an unrecognized value fails fast at startup.
        ExecutorType.valueOf(properties.getOrDefault(SourceConcurrencyProperties.EXECUTOR_TYPE, ExecutorType.BOUNDED_POOL.name()));

        orderByKeyIfDeclared(concurrency);

        if (dispatchStrategy == null) {
            dispatchStrategy = concurrency <= 1
                ? new InlineDispatchStrategy(eventDrivenConsumer, exchangeFactory, threadFactory, this::isRunAllowed, 1)
                // One dispatcher when ordering: the order the exchanges leave the queue in is the one that is kept,
                // and the dispatcher only hands them over, so it is not what limits the throughput.
                : new PooledDispatchStrategy(eventDrivenConsumer, exchangeFactory, threadFactory, this::isRunAllowed,
                    sourceWorkerPool, eventDrivenConsumer.isOrdered() ? 1 : dispatcherCountFor(concurrency), concurrency);
        }
        dispatchStrategy.start();

        if (logger.isTraceEnabled()) {
            logger.trace("{} successfully started for concurrency={}",
                dispatchStrategy.getClass().getSimpleName(), concurrency);
        }
    }

    /**
     * The key by which the source asked its exchanges to be processed in order (issue #156), if it did. It does
     * nothing without concurrency: the exchanges of a flow that runs one at a time are in order already.
     */
    private void orderByKeyIfDeclared(int concurrency) {
        if (!(eventDrivenConsumer.getEndpoint() instanceof QueueEndpoint queueEndpoint)) {
            return;
        }
        queueEndpoint.getOrderedBy().ifPresent(key -> {
            if (concurrency <= 1) {
                logger.warn("Flow '{}' orders its exchanges by {} but has no concurrency: they are processed one at a time "
                    + "anyway, the ordering is ignored", eventDrivenConsumer.getFlowName(), key);
            } else {
                eventDrivenConsumer.orderBy(key);
                // Before the first exchange is taken: the retries and the waits that survived a restart hold their keys.
                if (heldKeys != null) {
                    heldKeys.get().forEach(held -> eventDrivenConsumer.reserveKey(held.key(), held.owner()));
                }
            }
        });
    }

    /** The context from which, when the flow starts, the keys that exchanges held before the process stopped are read (issue #156). */
    public void setHeldKeysOf(io.pipelite.core.context.internal.InternalPipeliteContext context) {
        this.heldKeys = () -> HeldKeys.of(context, eventDrivenConsumer.getFlowName());
    }

    /**
     * At least one dispatcher, never more than the machine's core count, and never so many that
     * any one of them would have fewer than {@link #MIN_PERMITS_PER_DISPATCHER} semaphore permits
     * to itself on average — see that constant's Javadoc for why.
     */
    static int dispatcherCountFor(int concurrency) {
        return Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), concurrency / MIN_PERMITS_PER_DISPATCHER));
    }

    /**
     * Queues the resume of {@code exchange} at {@code target}, a node of this flow, to be run by the workers of
     * this flow: the dedicated thread when it has no concurrency, the shared worker pool within its budget when it
     * has. Unlike {@link #dispatchToNode}, which at concurrency greater than one submits it straight to the shared pool,
     * this one always goes through the queue of the flow, in its turn, and the flow keeps the one-at-a-time it
     * promised. {@code onComplete} runs once
     * {@code target} has finished. The resume waits its turn behind what is already queued, and a resume still
     * queued when the flow stops is not run: whoever asked for it keeps it, and asks again.
     */
    public void resumeAt(FlowNode target, ExchangeImpl exchange, Runnable onComplete) {
        eventDrivenConsumer.resume(target, exchange, onComplete);
    }

    /**
     * As {@link #resumeAt}, for an exchange that starts a run of its own at {@code target} rather than going on with one
     * (issue #233): where the source orders, it waits for its key, holds it until that run is over, and the barriers
     * that await the flow are told how it went.
     */
    public void startRunAt(FlowNode target, ExchangeImpl exchange, Runnable onComplete) {
        eventDrivenConsumer.startRun(target, exchange, onComplete);
    }

    /**
     * The execution of the exchange {@code owner}, admitted with {@code key} by a source that orders (issue #156), is
     * over: the next exchange of that key can start. Called by whoever ends the execution, which may be a retry.
     */
    public void keyFinished(String key, String owner) {
        eventDrivenConsumer.keyFinished(key, owner);
    }

    /**
     * Runs {@code exchange} through {@code target} — an arbitrary node belonging to this
     * service's own flow, not necessarily its head — under this flow's own {@link
     * DispatchStrategy} (its {@code concurrency(n)} budget, if any), instead of on the calling
     * thread entirely outside that accounting. The caller here is another flow's own machinery —
     * {@code SupplyExchangeProcessor}, resuming a retry at the specific node that previously failed (see
     * issue #61). See {@link DispatchStrategy#dispatch} for why this is generally
     * <strong>not</strong> synchronous — a {@link PooledDispatchStrategy}-backed flow returns
     * once {@code target.process(exchange)} is submitted, not once it finishes, so that draining
     * several pending retries in one batch is never serialized by one flow's concurrency budget.
     * Falls back to running {@code target} directly, ungated, if this service has not been
     * started yet (no {@link DispatchStrategy} to delegate to) — should not happen in normal
     * operation, since nothing can fail and reach a retry before {@code PipeliteContext#start()}
     * has already started every flow, but fails safe rather than throwing if it somehow does.
     * {@code onComplete} runs once {@code target.process(exchange)} has actually finished (see
     * {@link DispatchStrategy#dispatch} — not merely been submitted), including on this fallback
     * path.
     */
    public void dispatchToNode(FlowNode target, ExchangeImpl exchange, Runnable onComplete) {
        if (dispatchStrategy == null) {
            if (logger.isWarnEnabled()) {
                logger.warn("dispatchToNode(...) called before this service started - running '{}' ungated, " +
                    "outside any concurrency budget", target.getProcessorName());
            }
            try {
                LogContext.run(eventDrivenConsumer.getFlowName(), exchange, () -> target.process(exchange));
            } finally {
                onComplete.run();
            }
            return;
        }
        if (!(dispatchStrategy instanceof PooledDispatchStrategy)) {
            dispatchStrategy.dispatch(target, exchange, onComplete);
            return;
        }
        // handed straight to the pool, past the queue: a stopped flow takes it in the queue, to wait there
        final FlowGate gate = eventDrivenConsumer.gate();
        if (gate.tryEnter()) {
            dispatchStrategy.dispatch(target, exchange, () -> {
                try {
                    onComplete.run();
                } finally {
                    gate.exit();
                }
            });
        } else {
            eventDrivenConsumer.resume(target, exchange, onComplete);
        }
    }

    @Override
    public FlowGate gate() {
        return eventDrivenConsumer.gate();
    }

    @Override
    public void openPressureGate(boolean open) {
        eventDrivenConsumer.openPressureGate(open);
    }

    @Override
    public void doStop() {
        if (dispatchStrategy != null) {
            dispatchStrategy.stop(SHUTDOWN_TIMEOUT_MILLIS);
        }
        // Note: this only waits for THIS flow's own dispatch thread(s). Tasks already submitted to
        // the shared source worker pool are not awaited here — that pool is owned by
        // PipeliteContext, shared across flows, and outlives the stop of any single one; its own
        // shutdown is PipeliteContext#stop()'s responsibility.
    }

    @Override
    public void setExecutionProbe(ExecutionProbe executionProbe) {
        eventDrivenConsumer.setExecutionProbe(executionProbe);
    }

    @Override
    public void setExchangeFactory(ExchangeFactory exchangeFactory) {
        eventDrivenConsumer.setExchangeFactory(exchangeFactory);
        this.exchangeFactory = exchangeFactory;
    }

    @Override
    public void setSourceWorkerPool(ExecutorService sourceWorkerPool) {
        this.sourceWorkerPool = sourceWorkerPool;
    }

    @Override
    public Endpoint getEndpoint() {
        return eventDrivenConsumer.getEndpoint();
    }

    @Override
    public void consume(ExchangeImpl exchange) {
        eventDrivenConsumer.consume(exchange);
    }

    @Override
    public void process(ExchangeImpl exchange) {
        eventDrivenConsumer.process(exchange);
    }

    @Override
    public void setFlowName(String flowName) {
        eventDrivenConsumer.setFlowName(flowName);
    }

    @Override
    public void setProcessorName(String processorName) {
        eventDrivenConsumer.setProcessorName(processorName);
    }

    @Override
    public void setSourceEndpointResource(String sourceEndpointResource) {
        eventDrivenConsumer.setSourceEndpointResource(sourceEndpointResource);
    }

    @Override
    public void setNext(FlowNode next) {
        eventDrivenConsumer.setNext(next);
    }

    @Override
    public boolean hasNext() {
        return eventDrivenConsumer.hasNext();
    }

    @Override
    public FlowNode getNext() {
        return eventDrivenConsumer.getNext();
    }

    @Override
    public String getProcessorName() {
        return eventDrivenConsumer.getProcessorName();
    }

    @Override
    public void setExceptionHandler(ExceptionHandler exceptionHandler) {
        eventDrivenConsumer.setExceptionHandler(exceptionHandler);
    }

    /**
     * Delegates unconditionally, including for a subclass like {@code KafkaConsumerService} that
     * never actually calls {@code eventDrivenConsumer.process()}/{@code consume()} (issue #64) —
     * harmless: the entry-id property this wiring depends on is never set on a Kafka-sourced
     * Exchange, so the acknowledge hook stays provably inert there rather than needing a
     * Kafka-specific opt-out.
     */
    @Override
    public void setDurableInbox(DurableInbox durableInbox) {
        eventDrivenConsumer.setDurableInbox(durableInbox);
    }

    @Override
    public void setIdempotencyKey(io.pipelite.dsl.correlation.Correlation key) {
        eventDrivenConsumer.setIdempotencyKey(key);
    }

    /** Follows the executions of this flow, for the barriers that await it (issue #150). */
    public void setExecutionObserver(ExecutionObserver executionObserver) {
        eventDrivenConsumer.setExecutionObserver(executionObserver);
    }

    @Override
    public void tag(String tag) {
        eventDrivenConsumer.tag(tag);
    }

    @Override
    public void addExchangePreProcessor(ExchangePreProcessor exchangePreProcessor) {
        eventDrivenConsumer.addExchangePreProcessor(exchangePreProcessor);
    }

    @Override
    public void addExchangePostProcessor(ExchangePostProcessor exchangePostProcessor) {
        eventDrivenConsumer.addExchangePostProcessor(exchangePostProcessor);
    }
}
