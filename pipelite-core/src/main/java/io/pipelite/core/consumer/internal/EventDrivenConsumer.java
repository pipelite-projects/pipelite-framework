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

import io.pipelite.common.support.serialization.ObjectToByteArrayConverter;
import io.pipelite.core.context.internal.IOKeys;
import io.pipelite.core.flow.internal.FlowNode;
import io.pipelite.dsl.correlation.Correlation;
import io.pipelite.core.concurrent.internal.QueuePressureGate;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.flow.execution.inbox.DurableInbox;
import io.pipelite.core.flow.execution.inbox.NoOpDurableInbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.core.exchange.internal.ExchangeFactory;
import io.pipelite.core.exchange.internal.Lineage;
import java.util.UUID;
import io.pipelite.core.execution.internal.ExecutionProbe;

public class EventDrivenConsumer extends DefaultConsumer implements DurableInboxAware, IdempotencyKeyAware,
    QueuedConsumer {

    private final Logger sysLogger = LoggerFactory.getLogger(getClass());

    public static final Object POISON_PILL = new Object();

    private static final int DEFAULT_QUEUE_SIZE = 20;

    private static final String MDC_EXCHANGE_ID_KEY = "pipelite.exchangeId";

    private static final String MDC_FLOW_NAME_KEY = "pipelite.flowName";

    // Debug-only (issue #70): identify a pending inbox entry without deserializing its
    // Java-serialized payload - exchangeId is the same value already written to
    // MDC_EXCHANGE_ID_KEY above, so it can be grepped straight out of application logs.
    private static final String METADATA_EXCHANGE_ID_KEY = "exchangeId";

    private static final String METADATA_FLOW_NAME_KEY = "flowName";

    private static final ObjectToByteArrayConverter EXCHANGE_TO_BYTES = new ObjectToByteArrayConverter();

    protected final BlockingQueue<PriorityExchange> queue;

    private final AtomicLong exchangeCount;

    /**
     * Defaults to a no-op so every write-through/acknowledge call site below can stay
     * unconditional (see {@link NoOpDurableInbox}) — real wiring happens via {@link
     * #setDurableInbox} at flow-build time, only for sources that didn't opt out (issue #70).
     */
    private DurableInbox durableInbox = NoOpDurableInbox.INSTANCE;

    /** Follows the executions of the flow, for what awaits them (issue #150); {@code null} when nothing does. */
    private volatile ExecutionObserver executionObserver;

    /** How the source says the idempotency key is read from a request (issue #40); {@code null}: it is generated. */
    private volatile Correlation idempotencyKey;
    private volatile ExchangeFactory exchangeFactory;
    private volatile ExecutionProbe executionProbe;

    /** Keeps the exchanges with the same key in sequence (issue #156); {@code null} when the source does not order. */
    private volatile OrderedAdmission ordering;

    /**
     * See {@link QueuePressureGate}: the queue above is unbounded in practice (confirmed
     * empirically, see its own comment), so nothing short of this gate ever signals "slow down"
     * back to whoever is calling {@link #process(ExchangeImpl)} — an HTTP handler thread, a {@code
     * queue://}-producing flow, etc. Sized off {@code queueSize}, which until now only affected
     * {@code PriorityBlockingQueue}'s initial array size and had no other effect.
     */
    private final QueuePressureGate pressureGate;

    public EventDrivenConsumer(Endpoint endpoint) {
        this(endpoint, DEFAULT_QUEUE_SIZE);
    }

    public EventDrivenConsumer(Endpoint endpoint, int queueSize) {
        super(endpoint);
        // SPIKE (issue #49 tier-2): PriorityBlockingQueue swapped for LinkedBlockingQueue.
        // PriorityExchange.withMaxPriority() is unused anywhere in the codebase (confirmed by
        // repo-wide search) - every message, poison pills included, goes through
        // withNormalPriority() with a strictly increasing ticket number, so the queue already
        // behaves as plain FIFO in practice. PriorityBlockingQueue guards both put() and take()
        // with a single shared lock (needed to maintain its heap invariant), which becomes
        // severely contended with multiple concurrent consumer threads (see MultiConsumerTask);
        // LinkedBlockingQueue's separate put/take locks don't have this problem. The queue itself
        // is left unbounded here deliberately (see QueuePressureGate above for why): a hard JDK
        // queue capacity would throw/reject on overflow instead of applying backpressure.
        queue = new LinkedBlockingQueue<>();
        exchangeCount = new AtomicLong(0);
        pressureGate = QueuePressureGate.withDefaultHysteresis(queueSize);
    }

    @Override
    public void setDurableInbox(DurableInbox durableInbox) {
        this.durableInbox = durableInbox;
    }

    public void setExecutionObserver(ExecutionObserver executionObserver) {
        this.executionObserver = executionObserver;
    }

    void setExchangeFactory(ExchangeFactory exchangeFactory) {
        this.exchangeFactory = exchangeFactory;
    }

    void setExecutionProbe(ExecutionProbe executionProbe) {
        this.executionProbe = executionProbe;
    }

    private String newExchangeId() {
        // without a factory only in a test that builds a consumer by itself
        return exchangeFactory != null ? exchangeFactory.nextExchangeId() : UUID.randomUUID().toString();
    }

    @Override
    public void setIdempotencyKey(Correlation key) {
        this.idempotencyKey = key;
    }

    /** From now on the exchanges with the same {@code key} go through the flow one at a time (issue #156). */
    void orderBy(Correlation key) {
        this.ordering = new OrderedAdmission(key, getFlowName());
    }

    boolean isOrdered() {
        return ordering != null;
    }

    /** The key is held by an exchange that is not in the queue, see {@link HeldKeys}. */
    void reserveKey(String key, String owner) {
        final OrderedAdmission admission = ordering;
        if (admission != null) {
            admission.reserve(key, owner);
        }
    }

    @Override
    public int queuedExchanges() {
        return pending();
    }

    @Override
    public int queueCapacity() {
        return pressureGate.getHighWatermark();
    }

    @Override
    public boolean isBackPressured() {
        return pressureGate.isPressured();
    }

    /**
     * What the pressure gate counts: the exchanges in the queue and the ones the dispatcher took out of it to keep
     * behind their key. Without the second, a key whose exchange is stuck would let the dispatcher empty the queue
     * into memory, and the source would never be told to slow down.
     */
    private int pending() {
        final OrderedAdmission admission = ordering;
        return admission == null ? queue.size() : queue.size() + admission.waitingCount();
    }

    /**
     * For a dispatcher, for each exchange it took from the queue: the one to run now, or {@code null} when it has to
     * wait behind another exchange with its key, which gives it back when it finishes (see {@link #finished}). An
     * exchange with no key, the resume of one that already started, and an exchange that waited and now has its turn
     * run at once.
     */
    PriorityExchange admit(PriorityExchange taken) {
        final OrderedAdmission admission = ordering;
        if (admission == null || taken.getOrderKey() != null || (taken.isResumption() && !taken.startsRun())) {
            return taken;
        }
        final String key = admission.keyOf(taken);
        if (key == null) {
            return taken;
        }
        final PriorityExchange keyed = taken.withOrderKey(key);
        return admission.admit(key, keyed) ? keyed : null;
    }

    /**
     * The execution of the exchange {@code owner}, which {@link #admit} let run with {@code key}, is over: the next
     * exchange of its key, if any, is next. Does nothing when {@code owner} does not own the key (any more).
     */
    void keyFinished(String key, String owner) {
        final OrderedAdmission admission = ordering;
        if (admission == null || key == null) {
            return;
        }
        final PriorityExchange next = admission.release(key, owner);
        if (next != null) {
            // Back in the queue, like the resume of an exchange: it is not a new one, so it is neither counted, nor
            // written to the inbox, nor held back by the gate. It already owns its key.
            queue.add(next);
        }
    }

    @Override
    public void process(ExchangeImpl exchange) {
        final long exchangeNumber = exchangeCount.incrementAndGet();
        ExchangeImpl taken = exchange;
        try {
            preProcessExchange(exchange);
            // postProcessExchange (marks this consumer as the last-executed processor) must run
            // BEFORE queue.put, not after: put/take on a BlockingQueue is the only happens-before
            // edge to the dispatch thread that later dequeues and runs this Exchange. Setting the
            // property after put() races that thread — under the wrong scheduling (observed on CI,
            // rarely locally) the dispatch thread can dequeue, run the next FlowNode, and have it
            // throw before this thread gets to postProcessExchange, so a downstream ExceptionHandler
            // reading FLOW_EXECUTION_LAST_EXECUTED_PROCESSOR_PROPERTY_NAME sees it still unset.
            postProcessExchange(exchange);
            // The poison pill bypasses backpressure deliberately: shutdown should never be delayed
            // by load, and something is by definition still draining the queue (the very threads
            // this pill is meant to stop), so pressure would eventually release on its own anyway —
            // there's no reason for doStop() to wait for that.
            if (!isPoisonPill(exchange)) {
                // Before the write to the inbox, so that the entry carries it: what is given back after a restart has the
                // same key as the first time (issue #40).
                IdempotencyKeys.ensure(exchange, idempotencyKey, getFlowName());
                // What goes on in this flow has ids of its own (issue #194)
                taken = Lineage.enter(exchange, this::newExchangeId);
                pressureGate.beforeEnqueue(this::pending);
                // Durable write-through (issue #70), same happens-before reasoning as
                // postProcessExchange above: must complete before queue.put so the dispatch thread
                // that dequeues this Exchange already sees the entry-id property. A no-op when
                // durability is disabled for this source (NoOpDurableInbox).
                final String resupliedEntryId = exchange.getProperty(IOKeys.DURABLE_INBOX_RESUPPLIED_ENTRY_ID_PROPERTY_NAME, String.class);
                if (resupliedEntryId != null) {
                    // A recovery resupply (see IOKeys' own Javadoc on this property) - resume the
                    // ORIGINAL entry instead of writing a new, duplicate one.
                    taken.setProperty(IOKeys.DURABLE_INBOX_ENTRY_ID_PROPERTY_NAME, resupliedEntryId);
                    taken.removeProperty(IOKeys.DURABLE_INBOX_RESUPPLIED_ENTRY_ID_PROPERTY_NAME);
                } else {
                    final String entryId = durableInbox.enqueue(EXCHANGE_TO_BYTES.convert(taken),
                        inboxMetadata(exchange.getInput().getId(), getFlowName()));
                    if (entryId != null) {
                        taken.setProperty(IOKeys.DURABLE_INBOX_ENTRY_ID_PROPERTY_NAME, entryId);
                    }
                }
            }
            // The execution of a flow is not the one of the flow the exchange came from: it gets its own tracker, if
            // someone awaits this flow, when it starts.
            taken.removeProperty(IOKeys.EXECUTION_TRACKER_PROPERTY_NAME);
            taken.removeProperty(IOKeys.RESUBMISSION_PROPERTY_NAME);
            queue.put(PriorityExchange.withNormalPriority(taken, exchangeNumber));
            /*
            synchronized (this){
                if(tag != null && sysLogger.isTraceEnabled()){
                    sysLogger.trace("{} - Exchange #{} successfully enqueued, waiting...", tag, exchangeNumber);
                }
            }*/
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException exception){
            if(sysLogger.isErrorEnabled()){
                sysLogger.error("{} - An underlying error occurred enqueueing Exchange #{}", tag, exchangeNumber, exception);
            }
            throw exception;
        }
    }

    public int receive() {
        try {
            if (!hasNext()) {
                throw new IllegalStateException("DefaultConsumer does not have a next FlowNode");
            }
            final PriorityExchange priorityExchange = takeNext();
            final ExchangeImpl exchange = priorityExchange.getExchange();
            synchronized (this){
                if(tag != null && sysLogger.isTraceEnabled()){
                    sysLogger.trace("{} - Exchange #{} extracted from queue, processing.", tag, priorityExchange.priority);
                }
            }
            if(isPoisonPill(exchange)){
                if(tag != null && sysLogger.isTraceEnabled()){
                    sysLogger.trace("{} - Poison pill acquired, terminating.", tag);
                }
                return 0;
            }
            dispatch(priorityExchange);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        return 1;
    }

    /**
     * Blocks until an {@link ExchangeImpl} is available. Exposed separately from {@link #receive()}
     * so a concurrent dispatch loop (see {@code EventDrivenConsumerService}, {@code concurrency > 1})
     * can pull from the queue on its own dedicated thread without also running {@link
     * #dispatchToNext} inline — the actual pipeline execution for that exchange is instead
     * submitted to the shared source worker pool.
     */
    PriorityExchange takeNext() throws InterruptedException {
        final PriorityExchange result = queue.take();
        pressureGate.afterDequeue(this::pending);
        return result;
    }

    boolean isPoisonPill(ExchangeImpl exchange) {
        return POISON_PILL.equals(exchange.getInputPayloadAs(Object.class));
    }

    /**
     * {@code flowName} is {@code null} until {@link #setFlowName} is called (e.g. a consumer
     * built directly in a test rather than via {@code FlowFactory}) - {@code Map.of} would throw
     * on a null value, so entries are only included when actually available instead of forcing a
     * placeholder into a debug-only field.
     */
    private static Map<String, String> inboxMetadata(String exchangeId, String flowName) {
        final Map<String, String> metadata = new java.util.LinkedHashMap<>();
        if (exchangeId != null) {
            metadata.put(METADATA_EXCHANGE_ID_KEY, exchangeId);
        }
        if (flowName != null) {
            metadata.put(METADATA_FLOW_NAME_KEY, flowName);
        }
        return metadata;
    }

    /**
     * Queues the resume of an exchange at {@code target}, a node of this flow, to be run by the workers of the
     * flow like any other exchange it received: the dedicated thread when the flow has no concurrency, the shared
     * worker pool, within the budget of the flow, when it has. It is not a new exchange, so it is neither counted,
     * nor written to the durable inbox (whoever resumes it keeps it durable), nor held back by the pressure gate:
     * the caller, a flow that completed, must not wait for the queue of another. {@code onComplete} runs once
     * {@code target} has finished with it, whether it threw or not.
     */
    void resume(FlowNode target, ExchangeImpl exchange, Runnable onComplete) {
        queue.add(PriorityExchange.forResumption(exchange, exchangeCount.incrementAndGet(), target, onComplete));
    }

    /** As {@link #resume}, for an exchange that starts a run of its own at {@code target} (issue #233). */
    void startRun(FlowNode target, ExchangeImpl exchange, Runnable onComplete) {
        queue.add(PriorityExchange.forNewRun(exchange, exchangeCount.incrementAndGet(), target, onComplete));
    }

    /** Runs what was taken from the queue: a new exchange goes through the flow, a resumption goes to its node. */
    void dispatch(PriorityExchange item) {
        if (!item.isResumption()) {
            dispatchToNext(item.getExchange(), item.getOrderKey());
            return;
        }
        final ExchangeImpl exchange = item.getExchange();
        final String previousCorrelationId = MDC.get(MDC_EXCHANGE_ID_KEY);
        final String previousFlowName = MDC.get(MDC_FLOW_NAME_KEY);
        MDC.put(MDC_EXCHANGE_ID_KEY, Lineage.exchangeIdOf(exchange));
        MDC.put(MDC_FLOW_NAME_KEY, getFlowName());
        try {
            if (item.startsRun()) {
                follow(exchange, item.getOrderKey(), () -> item.getResumeTarget().process(exchange), () -> { });
            } else {
                item.getResumeTarget().process(exchange);
            }
        } finally {
            if (previousCorrelationId != null) {
                MDC.put(MDC_EXCHANGE_ID_KEY, previousCorrelationId);
            } else {
                MDC.remove(MDC_EXCHANGE_ID_KEY);
            }
            if (previousFlowName != null) {
                MDC.put(MDC_FLOW_NAME_KEY, previousFlowName);
            } else {
                MDC.remove(MDC_FLOW_NAME_KEY);
            }
            item.getResumeOnComplete().run();
        }
    }

    /**
     * Dispatches {@code exchange} to {@code next}, i.e. runs the pipeline attached to this
     * consumer synchronously to completion. Named distinctly from {@link #process(ExchangeImpl)}
     * (overridden in this class to mean "enqueue") so callers outside this class — which can't
     * do {@code super.process(...)} — have an unambiguous way to invoke the same behavior
     * {@link #receive()} already gets via its own {@code super.process(exchange)} call.
     * Sets the exchange's correlation id and this consumer's flow name in the SLF4J MDC for the
     * duration of the call, so concurrent workers produce attributable, non-interleaved log
     * lines even though — unlike at {@code concurrency=1}, where the dedicated thread's own name
     * already carries the flow identity — a shared source worker pool thread's name no longer
     * does (see {@code EventDrivenConsumerService.ConcurrentDispatchTask}, which relies on this
     * MDC value instead of renaming the thread per message).
     */
    void dispatchToNext(ExchangeImpl exchange) {
        dispatchToNext(exchange, null);
    }

    /**
     * As {@link #dispatchToNext(ExchangeImpl)} for an exchange a source that orders admitted with {@code orderKey}
     * (issue #156): the key is held until the execution has really ended, see {@link ExecutionObserver}.
     */
    void dispatchToNext(ExchangeImpl exchange, String orderKey) {
        final String previousCorrelationId = MDC.get(MDC_EXCHANGE_ID_KEY);
        final String previousFlowName = MDC.get(MDC_FLOW_NAME_KEY);
        MDC.put(MDC_EXCHANGE_ID_KEY, Lineage.exchangeIdOf(exchange));
        MDC.put(MDC_FLOW_NAME_KEY, getFlowName());
        // Captured BEFORE dispatch, not read back off `exchange` after (issue #70): a node
        // further down this flow's own chain (a plain, uncopied `.toSink("queue://...")` producer,
        // unlike e.g. WireTapProcessorNode, which deliberately taps a copy) can hand this exact
        // Exchange instance straight to a DIFFERENT flow's consumer, whose own write-through hook
        // overwrites this same property with ITS OWN entry id before control ever returns here -
        // verified as a real, reproduced bug (PipeliteFlowQueueIntegrationTest's origin-flow entry
        // silently never acknowledged), not a theoretical one.
        final String entryId = exchange.getProperty(IOKeys.DURABLE_INBOX_ENTRY_ID_PROPERTY_NAME, String.class);
        try {
            follow(exchange, orderKey, () -> {
                final ExecutionProbe probe = executionProbe;
                if (probe == null) {
                    super.process(exchange);
                } else {
                    probe.run(getFlowName(), exchange, 1, () -> super.process(exchange));
                }
            }, () -> {
                // Terminal state (issue #70): super.process(...) returning at all - whether the
                // pipeline actually succeeded, or a RuntimeException was caught and routed to a retry
                // channel by AbstractProcessorNode's own exceptionHandler branch - means nothing more
                // will ever act on this Exchange from here. Only a genuinely unhandled exception
                // escaping all the way up here skips this, leaving the entry pending for
                // redelivery on restart - the correct at-least-once outcome.
                if (entryId != null) {
                    durableInbox.acknowledge(entryId);
                }
            });
        } finally {
            if (previousCorrelationId != null) {
                MDC.put(MDC_EXCHANGE_ID_KEY, previousCorrelationId);
            } else {
                MDC.remove(MDC_EXCHANGE_ID_KEY);
            }
            if (previousFlowName != null) {
                MDC.put(MDC_FLOW_NAME_KEY, previousFlowName);
            } else {
                MDC.remove(MDC_FLOW_NAME_KEY);
            }
        }
    }

    /**
     * Runs {@code body}, a whole execution of this flow on {@code exchange}, with what follows it: the barriers that
     * await the flow, and the key held for it where the source orders. {@code afterwards} runs if it returned.
     */
    private void follow(ExchangeImpl exchange, String orderKey, Runnable body, Runnable afterwards) {
        // Kept in locals: a plain sink can hand this same exchange to another flow, which has an execution, and a
        // tracker, of its own.
        final ExecutionObserver observer = executionObserver;
        final Runnable onEnd = observer != null ? observer.started(exchange, orderKey) : null;
        final String owner = exchange.getInput().getId();
        boolean ended = false;
        try {
            body.run();
            // The execution returned: it went through, was filtered, or its failure was handed to the error
            // handling. An exception that escapes is not an end: the entry stays pending and is delivered again.
            if (onEnd != null) {
                onEnd.run();
                ended = true;
            }
            afterwards.run();
        } finally {
            // The key is let go by whoever ends the execution (see ExecutionTracker), which is not this thread when the
            // exchange went to a retry. Here only when nobody will: an exception escaped the flow, or there is nothing
            // that follows the execution. Letting go twice does nothing.
            if (orderKey != null && !ended) {
                keyFinished(orderKey, owner);
            }
        }
    }

    public static class PriorityExchange implements Comparable<PriorityExchange> {

        private final ExchangeImpl exchange;
        private final long priority;
        /** Set when this is the resume of an exchange at a node, not a new exchange. */
        private final FlowNode resumeTarget;
        private final Runnable resumeOnComplete;
        /** The key this exchange owns, once a source that orders admitted it (issue #156); {@code null} otherwise. */
        private final String orderKey;
        /** Whether this resume is a run of its own rather than the rest of one (issue #233). */
        private final boolean startsRun;

        public static PriorityExchange withMaxPriority(ExchangeImpl exchange) {
            return new PriorityExchange(exchange, Integer.MIN_VALUE, null, null, null, false);
        }

        public static PriorityExchange withNormalPriority(ExchangeImpl exchange, long ticketNumber) {
            return new PriorityExchange(exchange, ticketNumber, null, null, null, false);
        }

        static PriorityExchange forResumption(ExchangeImpl exchange, long ticketNumber, FlowNode target, Runnable onComplete) {
            return new PriorityExchange(exchange, ticketNumber, Objects.requireNonNull(target, "target is required and cannot be null"),
                Objects.requireNonNull(onComplete, "onComplete is required and cannot be null"), null, false);
        }

        static PriorityExchange forNewRun(ExchangeImpl exchange, long ticketNumber, FlowNode target, Runnable onComplete) {
            return new PriorityExchange(exchange, ticketNumber, Objects.requireNonNull(target, "target is required and cannot be null"),
                Objects.requireNonNull(onComplete, "onComplete is required and cannot be null"), null, true);
        }

        private PriorityExchange(ExchangeImpl exchange, long priority, FlowNode resumeTarget, Runnable resumeOnComplete,
                                 String orderKey, boolean startsRun) {
            this.exchange = exchange;
            this.priority = priority;
            this.resumeTarget = resumeTarget;
            this.resumeOnComplete = resumeOnComplete;
            this.orderKey = orderKey;
            this.startsRun = startsRun;
        }

        PriorityExchange withOrderKey(String key) {
            return new PriorityExchange(exchange, priority, resumeTarget, resumeOnComplete, key, startsRun);
        }

        String getOrderKey() {
            return orderKey;
        }

        boolean startsRun() {
            return startsRun;
        }

        boolean isResumption() {
            return resumeTarget != null;
        }

        FlowNode getResumeTarget() {
            return resumeTarget;
        }

        Runnable getResumeOnComplete() {
            return resumeOnComplete;
        }

        public ExchangeImpl getExchange() {
            return exchange;
        }

        @Override
        public int compareTo(PriorityExchange other) {
            return Long.compare(priority, other.priority);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            PriorityExchange that = (PriorityExchange) o;
            return Objects.equals(exchange, that.exchange);
        }

        @Override
        public int hashCode() {
            return Objects.hash(exchange);
        }
    }
}
