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

import io.pipelite.common.support.Preconditions;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.execution.internal.ExecutionProbe;
import io.pipelite.core.execution.internal.ExecutionRecord;
import io.pipelite.core.execution.internal.ExecutionSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import io.pipelite.core.execution.internal.ExecutionRun;
import java.util.List;
import java.util.Optional;

/**
 * What the flows of a context did, from the moment it was asked for with
 * {@link PipeliteManagement#recordExecutions(RecordingOptions)}: the last events, readable after a given one, the
 * listeners told of the new ones and, if asked for, the exchanges the flows work on. It is all in memory.
 */
public final class ExecutionJournal implements AutoCloseable {

    private static final Logger sysLogger = LoggerFactory.getLogger(ExecutionJournal.class);
    private static final long LISTENER_PAUSE_NANOS = 20_000_000L;
    private static final int LISTENER_BATCH = 500;
    private static final AtomicInteger listenerThreads = new AtomicInteger();

    private final ExecutionProbe probe;
    private final RecordingOptions options;
    private final EventBuffer buffer;
    private final Masking masking;
    private final PayloadRenderers renderers;
    // null unless the exchanges are asked for
    private final ExchangeRegistry exchanges;
    private final Sink sink = new Sink();
    private final Map<ExecutionListener, Thread> listeners = new ConcurrentHashMap<>();
    private volatile boolean closed;

    private ExecutionJournal(ExecutionProbe probe, RecordingOptions options, Masking masking, PayloadRenderers renderers) {
        this.probe = probe;
        this.options = options;
        this.buffer = new EventBuffer(options.capacity());
        this.masking = masking;
        this.renderers = renderers;
        this.exchanges = options.exchangeSnapshots() ? new ExchangeRegistry(options.finishedKept()) : null;
    }

    static ExecutionJournal of(ExecutionProbe probe, RecordingOptions options, Masking masking,
                               PayloadRenderers renderers) {
        final ExecutionSink installed = probe.install(
            () -> new ExecutionJournal(probe, options, masking, renderers).sink);
        final ExecutionJournal journal = ((Sink) installed).journal();
        if (!journal.options.equals(options)) {
            throw new IllegalStateException("The executions are already recorded with " + journal.options
                + ": close that journal to record them with " + options);
        }
        return journal;
    }

    /**
     * Up to {@code limit} events that follow {@code sequence}; {@code 0} to read from the oldest one kept.
     */
    public ExecutionEvents eventsAfter(long sequence, int limit) {
        if (sequence < 0 || limit < 1) {
            throw new IllegalArgumentException("sequence cannot be negative and limit must be positive: "
                + sequence + ", " + limit);
        }
        final ExecutionEvents events = buffer.after(sequence, limit);
        if (!masking.isSet()) {
            return events;
        }
        return new ExecutionEvents(events.events().stream().map(this::masked).toList(), events.missed());
    }

    /** The sequence of the newest event, to read only what comes from now on; {@code 0} if there is none. */
    public long lastSequence() {
        return buffer.lastSequence();
    }

    /**
     * The exchanges the flows are working on, the longest running first. The runs that began before the executions were
     * recorded are not among them.
     *
     * @throws IllegalStateException if the executions are recorded without exchange snapshots
     */
    public List<RunningExchange> runningExchanges() {
        return exchanges().running().stream()
            .map(run -> new RunningExchange(ExchangeReading.lineageOf(run.lineage()), run.flowName(), run.attempt(),
                run.step(), run.startedAt()))
            .toList();
    }

    /**
     * The exchange with that id as it is now, without its payload: the one a flow is working on, or else the last run
     * that ended on it, if it is still kept.
     *
     * @return empty if no run on that exchange is going on or kept.
     * @throws IllegalStateException if the executions are recorded without exchange snapshots
     */
    public Optional<ExchangeSnapshot> inspect(String exchangeId) {
        Preconditions.notNull(exchangeId, "exchangeId is required and cannot be null");
        return exchanges().find(exchangeId).map(this::snapshotOf);
    }

    /**
     * The payload of the exchange with that id, as readable text, rendered now.
     *
     * @return empty if no run on that exchange is going on or kept.
     * @throws IllegalStateException if the executions are recorded without exchange snapshots
     */
    public Optional<RenderedPayload> inspectPayload(String exchangeId) {
        Preconditions.notNull(exchangeId, "exchangeId is required and cannot be null");
        return exchanges().find(exchangeId)
            .map(seen -> masking.payload(renderers.render(seen.run().exchange().getInputPayload())));
    }

    /** Tells {@code listener} of the events from now on; nothing if it is already told. */
    public void addListener(ExecutionListener listener) {
        Preconditions.notNull(listener, "listener is required and cannot be null");
        Preconditions.state(!closed, "The journal is closed");
        listeners.computeIfAbsent(listener, added -> {
            final long from = buffer.lastSequence();
            final Thread thread = new Thread(() -> deliver(added, from),
                "pipelite-execution-listener-" + listenerThreads.incrementAndGet());
            thread.setDaemon(true);
            thread.start();
            return thread;
        });
    }

    public void removeListener(ExecutionListener listener) {
        final Thread thread = listeners.remove(listener);
        if (thread != null) {
            LockSupport.unpark(thread);
        }
    }

    /** Stops recording and the listeners. What was recorded can still be read. */
    @Override
    public void close() {
        closed = true;
        probe.uninstall(sink);
        listeners.keySet().forEach(this::removeListener);
    }

    private void deliver(ExecutionListener listener, long from) {
        final Thread current = Thread.currentThread();
        long read = from;
        while (listeners.get(listener) == current) {
            final ExecutionEvents next = buffer.after(read, LISTENER_BATCH);
            if (next.events().isEmpty()) {
                LockSupport.parkNanos(LISTENER_PAUSE_NANOS);
                continue;
            }
            for (ExecutionEvent event : next.events()) {
                if (listeners.get(listener) != current) {
                    return;
                }
                try {
                    listener.onEvent(masked(event));
                } catch (Throwable failure) {
                    // whatever it throws, the listener is told of the following events
                    sysLogger.warn("An execution listener failed on event {}", event.sequence(), failure);
                }
                read = event.sequence();
            }
        }
    }

    private ExchangeRegistry exchanges() {
        if (exchanges == null) {
            throw new IllegalStateException(
                "The exchanges are not kept: record the executions with withExchangeSnapshots(true)");
        }
        return exchanges;
    }

    private ExchangeSnapshot snapshotOf(ExchangeRegistry.Seen seen) {
        final ExecutionRun run = seen.run();
        final ExchangeImpl exchange = run.exchange();
        return new ExchangeSnapshot(ExchangeReading.lineageOf(run.lineage()), run.flowName(), run.attempt(), run.step(),
            run.startedAt(), seen.endedAt(),
            seen.endedAt() == null ? null : ExecutionOutcome.valueOf(run.endedAs().name()),
            masking.headers(ExchangeReading.headersOf(exchange)),
            PayloadRenderers.typeOf(exchange.getInputPayload()),
            masking.idempotencyKey(exchange.getIdempotencyKey()));
    }

    private ExecutionEvent masked(ExecutionEvent event) {
        if (!masking.isSet() || event.exceptionMessage() == null) {
            return event;
        }
        return new ExecutionEvent(event.sequence(), event.type(), event.time(), event.flowName(), event.lineage(),
            event.attempt(), event.outcome(), event.duration(), event.lastStep(), event.exceptionType(),
            masking.failureText(event.exceptionMessage()));
    }

    private final class Sink implements ExecutionSink {

        @Override
        public void started(ExecutionRun run) {
            if (exchanges != null) {
                exchanges.started(run);
            }
        }

        @Override
        public void finished(ExecutionRun run) {
            if (exchanges != null) {
                exchanges.finished(run);
            }
        }

        @Override
        public void record(ExecutionRecord record) {
            final ExchangeLineage ids = ExchangeReading.lineageOf(record.lineage());
            buffer.add(sequence -> new ExecutionEvent(sequence,
                record.isStart() ? ExecutionEventType.STARTED : ExecutionEventType.ENDED,
                record.time(), record.flowName(), ids, record.attempt(),
                record.isStart() ? null : ExecutionOutcome.valueOf(record.outcome().name()),
                record.duration(), record.lastStep(), record.exceptionType(), record.exceptionMessage()));
        }

        private ExecutionJournal journal() {
            return ExecutionJournal.this;
        }

    }

}
