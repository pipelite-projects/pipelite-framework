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
import io.pipelite.management.ExecutionCapture.CopyPlan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import io.pipelite.core.execution.internal.ExecutionRun;
import java.util.List;
import java.util.Optional;
import io.pipelite.core.execution.internal.StepRecord;

/**
 * What the flows of a context did, from the moment it was asked for with
 * {@link PipeliteManagement#recordExecutions(RecordingOptions)}: the last events, readable after a given one, the
 * listeners told of the new ones and, if asked for, the exchanges the flows work on. It is all in memory.
 * <p>
 * With step events, the exchanges of the steps of the executions that start at a flow can be captured for a while, with
 * {@link #captureStepExchanges(String, StepCapture)}.
 */
public final class ExecutionJournal implements AutoCloseable {

    private static final Logger sysLogger = LoggerFactory.getLogger(ExecutionJournal.class);
    private static final long LISTENER_PAUSE_NANOS = 20_000_000L;
    private static final int LISTENER_BATCH = 500;
    // for a step whose data is copied whatever its size
    private static final int ANY_SIZE = 0;
    private static final CopyPlan EVERY_STEP = new CopyPlan(ANY_SIZE, null);
    private static final AtomicInteger listenerThreads = new AtomicInteger();

    private final ExecutionProbe probe;
    private final RecordingOptions options;
    private final EventBuffer<ExecutionEvent> buffer;
    // null unless the steps are asked for
    private final EventBuffer<StepEvent> steps;
    private final Masking masking;
    private final PayloadRenderers renderers;
    // null unless the exchanges are asked for
    private final ExchangeRegistry exchanges;
    private final Predicate<String> flows;
    // the last capture of each flow one was turned on for, ended ones included
    private final Map<String, ExecutionCapture> captures = new ConcurrentHashMap<>();
    // the captures that may still copy something, which every step asks; replaced as a whole
    private volatile ExecutionCapture[] following = new ExecutionCapture[0];
    private final Sink sink = new Sink();
    private final Map<ExecutionListener, Thread> listeners = new ConcurrentHashMap<>();
    // replaced by the tests, to hold up a caller of addListener
    ThreadFactory listenerThreadFactory = Thread::new;
    private volatile boolean closed;

    private ExecutionJournal(ExecutionProbe probe, RecordingOptions options, Masking masking, PayloadRenderers renderers,
                             Predicate<String> flows) {
        this.probe = probe;
        this.flows = flows;
        this.options = options;
        this.buffer = new EventBuffer<>(options.capacity(), ExecutionEvent::sequence);
        this.steps = options.stepEvents() ? new EventBuffer<>(options.capacity(), StepEvent::sequence) : null;
        this.masking = masking;
        this.renderers = renderers;
        this.exchanges = options.exchangeSnapshots() ? new ExchangeRegistry(options.finishedKept()) : null;
    }

    static ExecutionJournal of(ExecutionProbe probe, RecordingOptions options, Masking masking,
                               PayloadRenderers renderers, Predicate<String> flows) {
        final ExecutionSink installed = probe.install(
            () -> new ExecutionJournal(probe, options, masking, renderers, flows).sink);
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
        final EventBuffer.Read<ExecutionEvent> read = buffer.after(sequence, limit);
        return new ExecutionEvents(masking.isSet() ? read.events().stream().map(this::masked).toList() : read.events(),
            read.missed());
    }

    /**
     * Up to {@code limit} step events that follow {@code sequence}; {@code 0} to read from the oldest one kept. Their
     * sequence is not the one of {@link #eventsAfter}.
     *
     * @throws IllegalStateException if the executions are recorded without step events
     */
    public StepEvents stepEventsAfter(long sequence, int limit) {
        if (sequence < 0 || limit < 1) {
            throw new IllegalArgumentException("sequence cannot be negative and limit must be positive: "
                + sequence + ", " + limit);
        }
        final EventBuffer.Read<StepEvent> read = steps().after(sequence, limit);
        return new StepEvents(masking.isSet() ? read.events().stream().map(this::masked).toList() : read.events(),
            read.missed());
    }

    /**
     * The sequence of the newest step event; {@code 0} if there is none.
     *
     * @throws IllegalStateException if the executions are recorded without step events
     */
    public long lastStepSequence() {
        return steps().lastSequence();
    }

    /**
     * Copies from now on the headers and the payload into the step events of the executions that start at a flow: the
     * steps of all the flows each of them passes through, until it ends. An execution starts at a flow when its source,
     * or who submits an exchange to it, gives it an exchange that comes from no other, or when its source continues one
     * from an external system ({@code continueExecution()}), which reaches the application there; one that started
     * elsewhere and only passes through the flow is not taken, nor one that started before this call.
     * <p>
     * What belongs to an execution is what {@link ExchangeLineage} says: its hand-offs between flows, the elements of a
     * {@code split}, retries, resumptions after a barrier and resubmissions from the dead letter queue. What an
     * {@code aggregate} releases comes from several executions and is followed, with what comes after, if any of them
     * is: its data includes what the others contributed. What leaves through an external adapter and comes back is a new
     * execution, unless the sink propagates it and the source continues it.
     * <p>
     * A step that starts while the capture is on has the data at its start and at its end. The limits are in
     * {@link StepCapture}; the events are kept as any step event, the oldest giving way to the newest. Turning it on
     * again for the same flow starts over, with the new limits and no execution taken.
     *
     * @throws IllegalArgumentException if there is no flow with that name
     * @throws IllegalStateException    if the executions are recorded without step events, or with the exchanges of
     *                                  every step already, or if the journal is closed
     */
    public synchronized void captureStepExchanges(String flowName, StepCapture limits) {
        requireFlow(flowName);
        Preconditions.notNull(limits, "limits is required and cannot be null");
        steps();
        Preconditions.state(!closed, "The journal is closed");
        if (options.stepExchanges()) {
            throw new IllegalStateException("The exchanges of the steps of every flow are recorded already");
        }
        final ExecutionCapture previous = captures.put(flowName, new ExecutionCapture(limits));
        if (previous != null) {
            previous.stop();
        }
        refreshFollowing();
    }

    /**
     * Turns off the capture that was turned on for a flow: it takes no more executions and follows no more the ones it
     * took; the steps that are running still have their data at their end. What was captured stays in the events.
     * Nothing to do if it is not on.
     *
     * @throws IllegalArgumentException if there is no flow with that name
     * @throws IllegalStateException    if the executions are recorded without step events
     */
    public synchronized void stopCapturingStepExchanges(String flowName) {
        requireFlow(flowName);
        steps();
        final ExecutionCapture capture = captures.get(flowName);
        if (capture != null) {
            capture.stop();
            refreshFollowing();
        }
    }

    /**
     * The capture turned on for a flow: whether it is on, or why it ended, and how many executions it took.
     *
     * @return empty if none was turned on for that flow.
     * @throws IllegalArgumentException if there is no flow with that name
     * @throws IllegalStateException    if the executions are recorded without step events
     */
    public Optional<StepCaptureStatus> findStepCapture(String flowName) {
        requireFlow(flowName);
        steps();
        return Optional.ofNullable(captures.get(flowName)).map(ExecutionCapture::status);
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

    /**
     * The exchange with that id as it entered that flow, without its payload: what it had before the first step ran,
     * kept across the retries, the resumption after a barrier and a resubmission from the dead letter queue. It is of
     * the run going on on the exchange in that flow, or else of the last one that ended on it, if it is still kept.
     *
     * @return empty if no run on that exchange in that flow is going on or kept, or if what it entered with is not
     * known: the run goes on from an earlier one that was not recorded or is no longer kept. A later state is never
     * given in its place.
     * @throws IllegalArgumentException if there is no flow with that name
     * @throws IllegalStateException    if the executions are recorded without exchange snapshots
     */
    public Optional<EnteredExchange> inspectEntered(String flowName, String exchangeId) {
        return entered(flowName, exchangeId).map(found -> new EnteredExchange(
            ExchangeReading.lineageOf(found.run().lineage()), found.run().flowName(), found.entered().at(),
            masking.headers(found.entered().headers()), PayloadRenderers.typeOf(found.entered().payload())));
    }

    /**
     * The payload the exchange with that id had when it entered that flow, as readable text, rendered now. The payload
     * object is kept, not a copy of it: one that a step changes in place is shown as changed.
     *
     * @return empty as {@link #inspectEntered(String, String)} is.
     * @throws IllegalArgumentException if there is no flow with that name
     * @throws IllegalStateException    if the executions are recorded without exchange snapshots
     */
    public Optional<RenderedPayload> inspectEnteredPayload(String flowName, String exchangeId) {
        return entered(flowName, exchangeId)
            .map(found -> masking.payload(renderers.render(found.entered().payload())));
    }

    /** Tells {@code listener} of the events from now on; nothing if it is already told. */
    public synchronized void addListener(ExecutionListener listener) {
        Preconditions.notNull(listener, "listener is required and cannot be null");
        Preconditions.state(!closed, "The journal is closed");
        if (listeners.containsKey(listener)) {
            return;
        }
        final long from = buffer.lastSequence();
        final long fromStep = steps == null ? 0 : steps.lastSequence();
        final Thread thread = listenerThreadFactory.newThread(() -> deliver(listener, from, fromStep));
        thread.setName("pipelite-execution-listener-" + listenerThreads.incrementAndGet());
        thread.setDaemon(true);
        // stored before it starts: the thread goes on only while it finds itself there
        listeners.put(listener, thread);
        thread.start();
    }

    public void removeListener(ExecutionListener listener) {
        final Thread thread = listeners.remove(listener);
        if (thread != null) {
            LockSupport.unpark(thread);
        }
    }

    /** Stops recording, the captures and the listeners. What was recorded can still be read. */
    @Override
    public synchronized void close() {
        closed = true;
        probe.uninstall(sink);
        captures.values().forEach(ExecutionCapture::stop);
        refreshFollowing();
        listeners.keySet().forEach(this::removeListener);
    }

    private void deliver(ExecutionListener listener, long from, long fromStep) {
        final Thread current = Thread.currentThread();
        long read = from;
        long readStep = fromStep;
        while (listeners.get(listener) == current) {
            final List<ExecutionEvent> next = buffer.after(read, LISTENER_BATCH).events();
            final List<StepEvent> nextSteps =
                steps == null ? List.of() : steps.after(readStep, LISTENER_BATCH).events();
            if (next.isEmpty() && nextSteps.isEmpty()) {
                LockSupport.parkNanos(LISTENER_PAUSE_NANOS);
                continue;
            }
            for (ExecutionEvent event : next) {
                if (listeners.get(listener) != current) {
                    return;
                }
                tell(() -> listener.onEvent(masked(event)), "event", event.sequence());
                read = event.sequence();
            }
            for (StepEvent event : nextSteps) {
                if (listeners.get(listener) != current) {
                    return;
                }
                tell(() -> listener.onStep(masked(event)), "step event", event.sequence());
                readStep = event.sequence();
            }
        }
    }

    // whatever it throws, the listener is told of the following events
    private static void tell(Runnable call, String what, long sequence) {
        try {
            call.run();
        } catch (Throwable failure) {
            sysLogger.warn("An execution listener failed on {} {}", what, sequence, failure);
        }
    }

    private EventBuffer<StepEvent> steps() {
        if (steps == null) {
            throw new IllegalStateException(
                "The steps are not recorded: record the executions with withStepEvents(true)");
        }
        return steps;
    }

    private void requireFlow(String flowName) {
        Preconditions.notNull(flowName, "flowName is required and cannot be null");
        if (!flows.test(flowName)) {
            throw new IllegalArgumentException("There is no flow named '" + flowName + "'");
        }
    }

    private void refreshFollowing() {
        following = captures.values().stream()
            .filter(capture -> !capture.isOver())
            .toArray(ExecutionCapture[]::new);
    }

    // what to copy of the exchange of a step that starts now; null not to copy it
    private CopyPlan planFor(StepRecord start) {
        if (options.stepExchanges()) {
            return EVERY_STEP;
        }
        // an execution starts at one flow; what an aggregate releases can be followed by more than one capture
        ExecutionCapture full = null;
        CopyPlan omission = null;
        for (ExecutionCapture capture : following) {
            final CopyPlan plan = capture.planFor(start.lineage());
            if (plan == null) {
                continue;
            }
            if (plan.omitted() == null) {
                return plan;
            }
            full = capture;
            omission = plan;
        }
        if (full != null) {
            full.leftOut();
        }
        return omission;
    }

    // read now: what the record refers to is the running exchange
    private StepExchange copyOf(StepRecord record, CopyPlan plan) {
        if (plan.omitted() != null) {
            return omitted(record, plan.omitted());
        }
        final Map<String, Object> headers = ExchangeReading.headersOf(record.exchange());
        final int maxCharacters = plan.maxCharacters();
        if (maxCharacters == ANY_SIZE) {
            return new StepExchange(headers, renderers.render(record.payload()));
        }
        final String tooLarge = "the headers and the payload are larger than " + maxCharacters + " characters";
        final long left = maxCharacters - ExchangeReading.lengthOf(headers);
        if (left < 0) {
            return omitted(record, tooLarge);
        }
        return new StepExchange(headers, renderers.render(record.payload(), (int) left, tooLarge));
    }

    private static StepExchange omitted(StepRecord record, String reason) {
        return new StepExchange(Map.of(),
            new RenderedPayload(PayloadRenderers.typeOf(record.payload()), null, null, reason));
    }

    private ExchangeRegistry exchanges() {
        if (exchanges == null) {
            throw new IllegalStateException(
                "The exchanges are not kept: record the executions with withExchangeSnapshots(true)");
        }
        return exchanges;
    }

    private Optional<ExchangeRegistry.EnteredRun> entered(String flowName, String exchangeId) {
        requireFlow(flowName);
        Preconditions.notNull(exchangeId, "exchangeId is required and cannot be null");
        return exchanges().findEntered(flowName, exchangeId);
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

    private StepEvent masked(StepEvent event) {
        if (!masking.isSet()) {
            return event;
        }
        final StepExchange exchange = event.exchange() == null ? null : new StepExchange(
            masking.headers(event.exchange().headers()), masking.payload(event.exchange().payload()));
        return new StepEvent(event.sequence(), event.type(), event.time(), event.flowName(), event.lineage(),
            event.attempt(), event.step(), event.outcome(), event.duration(), exchange, event.exceptionType(),
            event.exceptionMessage() == null ? null : masking.failureText(event.exceptionMessage()));
    }

    private final class Sink implements ExecutionSink {

        @Override
        public void started(ExecutionRun run) {
            if (exchanges != null) {
                exchanges.started(run);
            }
            if (following.length > 0 && run.startsExecution()) {
                final ExecutionCapture capture = captures.get(run.flowName());
                if (capture != null) {
                    capture.take(run.lineage().executionId());
                }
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

        @Override
        public boolean recordsSteps() {
            return steps != null;
        }

        @Override
        public Object step(StepRecord record) {
            // decided when the step starts, so that it has the data of both its sides or of neither
            final CopyPlan plan = record.isStart() ? planFor(record) : (CopyPlan) record.carried();
            final StepExchange exchange = plan == null ? null : copyOf(record, plan);
            final ExchangeLineage ids = ExchangeReading.lineageOf(record.lineage());
            steps.add(sequence -> new StepEvent(sequence,
                record.isStart() ? ExecutionEventType.STARTED : ExecutionEventType.ENDED,
                record.time(), record.flowName(), ids, record.attempt(), record.step(),
                record.isStart() ? null : ExecutionOutcome.valueOf(record.outcome().name()),
                record.duration(), exchange, record.exceptionType(), record.exceptionMessage()));
            return plan;
        }

        private ExecutionJournal journal() {
            return ExecutionJournal.this;
        }

    }

}
