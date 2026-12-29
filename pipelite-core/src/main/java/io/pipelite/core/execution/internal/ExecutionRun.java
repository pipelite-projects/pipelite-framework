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
package io.pipelite.core.execution.internal;

import io.pipelite.core.context.internal.IOKeys;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.Lineage;

import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The run of a flow that the current thread is doing, while it is reported: the steps and the error handling tell it
 * how far it got and how it went. When the thread is not doing one, all of this does nothing.
 */
public final class ExecutionRun {

    /** Where the exchange of a run comes from. */
    enum Origin {
        /** A source of the flow gives it. */
        SOURCE,
        /** A step of the flow made it: an element of a split, what an aggregate releases. */
        STEP,
        /** It entered the flow in an earlier run. */
        EARLIER_RUN
    }

    private static final ThreadLocal<ExecutionRun> CURRENT = new ThreadLocal<>();

    private static final Logger sysLogger = LoggerFactory.getLogger(ExecutionRun.class);

    private final ExecutionSink sink;
    private final String flowName;
    private final Lineage lineage;
    private final int attempt;
    private final Origin origin;
    private final Instant startedAt;

    private RunOutcome outcome = RunOutcome.COMPLETED;
    // read by who inspects the run while it goes on
    private volatile String lastStep;
    private volatile ExchangeImpl exchange;
    private String exceptionType;
    private String exceptionMessage;

    // the step that has begun and not ended, followed only when the steps are asked for
    private final boolean stepsRecorded;
    private String openStep;
    private ExchangeImpl openExchange;
    private long openedNanos;
    private Object openCarried;

    private ExecutionRun(ExecutionSink sink, String flowName, ExchangeImpl exchange, int attempt, Origin origin) {
        this.sink = sink;
        this.flowName = flowName;
        this.exchange = exchange;
        this.lineage = Lineage.of(exchange);
        this.attempt = attempt;
        this.origin = origin;
        this.startedAt = Instant.now();
        this.stepsRecorded = sink.recordsSteps();
    }

    public String flowName() {
        return flowName;
    }

    public Lineage lineage() {
        return lineage;
    }

    public int attempt() {
        return attempt;
    }

    public Instant startedAt() {
        return startedAt;
    }

    /**
     * Whether this run goes on with an exchange that entered the flow in an earlier one (a retry, the resumption after a
     * barrier, a resubmission from the dead letter queue) instead of one that enters the flow now.
     */
    public boolean isResumption() {
        return origin == Origin.EARLIER_RUN;
    }

    /**
     * Whether an execution begins here with this run: a source gives the flow an exchange that comes from no other one
     * and whose execution has its id, or one that goes on with an execution its message told of (issue #245), which
     * reaches the application there. A hand-off from a flow, an element of a split, what an aggregate releases and what
     * goes on from an earlier run, a retry given back to the source included, belong to an execution that began before.
     * It is read off {@link #exchange()}: to be asked before the first step.
     */
    public boolean startsExecution() {
        return origin == Origin.SOURCE
            && lineage.executionId() != null
            && (lineage.parentExchangeId() == null
                ? lineage.executionId().equals(lineage.exchangeId())
                : isContinuedFromOutside())
            // a retry whose failed step cannot be found runs again from the source of the flow
            && exchange.getProperty(IOKeys.FLOW_EXECUTION_ATTEMPT_NUMBER_PROPERTY_NAME, Integer.class) == null;
    }

    // what is made from such an exchange inherits the property, with an id of its own
    private boolean isContinuedFromOutside() {
        return lineage.exchangeId() != null && lineage.exchangeId().equals(
            exchange.getProperty(IOKeys.EXTERNALLY_CONTINUED_EXCHANGE_ID_PROPERTY_NAME, String.class));
    }

    /**
     * The payload the flow is given with this run, which its first step receives. It is read off {@link #exchange()}:
     * to be asked before that step.
     */
    public Object givenPayload() {
        // what a step makes goes on as the next exchange of the flow, which takes the output if there is one
        final boolean output = origin == Origin.STEP
            && exchange.getOutput() != null && exchange.getOutput().hasPayload();
        return output ? exchange.getOutput().getPayloadAs(Object.class) : exchange.getInputPayloadAs(Object.class);
    }

    /** The last step reached, {@code null} before the first. */
    public String step() {
        return lastStep;
    }

    /** The exchange as the last step reached received it: each step is given an exchange of its own. */
    public ExchangeImpl exchange() {
        return exchange;
    }

    /** How it ended; it means something once it has. */
    public RunOutcome endedAs() {
        return outcome;
    }

    static void run(ExecutionSink sink, String flowName, ExchangeImpl exchange, int attempt, Origin origin,
                    Runnable body) {
        final ExecutionRun outer = CURRENT.get();
        final ExecutionRun run = new ExecutionRun(sink, flowName, exchange, attempt, origin);
        final long startedNanos = System.nanoTime();
        sink.started(run);
        ExecutionProbe.report(sink, new ExecutionRecord(run.startedAt, flowName, run.lineage, attempt, null, null,
            null, null, null));
        CURRENT.set(run);
        try {
            body.run();
        } catch (RuntimeException | Error escaped) {
            run.fail(escaped);
            throw escaped;
        } finally {
            if (run.openStep != null) {
                run.closeLastStep();
            }
            if (outer != null) {
                CURRENT.set(outer);
            } else {
                CURRENT.remove();
            }
            sink.finished(run);
            ExecutionProbe.report(sink, new ExecutionRecord(Instant.now(), flowName, run.lineage, attempt, run.outcome,
                Duration.ofNanos(System.nanoTime() - startedNanos), run.lastStep, run.exceptionType,
                run.exceptionMessage));
        }
    }

    /**
     * Runs a part of the current run that goes on as another exchange, an element of a split or what an aggregate
     * releases, as a run of its own.
     */
    public static void child(ExchangeImpl exchange, Runnable body) {
        final ExecutionRun current = CURRENT.get();
        if (current == null) {
            body.run();
            return;
        }
        run(current.sink, current.flowName, exchange, 1, Origin.STEP, body);
    }

    public static void stepReached(String step, ExchangeImpl exchange) {
        final ExecutionRun run = CURRENT.get();
        if (run != null) {
            if (run.stepsRecorded) {
                run.handOver(step, exchange);
            }
            run.lastStep = step;
            run.exchange = exchange;
        }
    }

    public static void outcome(RunOutcome outcome) {
        final ExecutionRun run = CURRENT.get();
        if (run != null) {
            run.outcome = outcome;
        }
    }

    /** A step failed; the error handling that takes the exchange says otherwise with {@link #outcome}. */
    public static void failed(Throwable failure, String step) {
        final ExecutionRun run = CURRENT.get();
        if (run != null) {
            run.lastStep = step;
            run.fail(failure);
            if (run.stepsRecorded) {
                run.closeFailed(step);
            }
        }
    }

    // the step that was running handed over: what the next one is given is what it made
    private void handOver(String step, ExchangeImpl next) {
        if (openStep != null) {
            close(RunOutcome.COMPLETED, next, next.getInputPayloadAs(Object.class), null, null);
        }
        openStep = step;
        openExchange = next;
        openCarried = report(new StepRecord(Instant.now(), flowName, lineage, attempt, step, null, null, next,
            next.getInputPayloadAs(Object.class), null, null, null));
        // what recording the start takes is not time of the step
        openedNanos = System.nanoTime();
    }

    // before the error handling, so that the time of the step is its own
    private void closeFailed(String step) {
        if (!step.equals(openStep)) {
            handOver(step, exchange);
        }
        close(RunOutcome.FAILED, openExchange, openExchange.getInputPayloadAs(Object.class), exceptionType,
            exceptionMessage);
    }

    // no step followed: how the run ended says how this one did
    private void closeLastStep() {
        final RunOutcome ended = switch (outcome) {
            case COMPLETED, FILTERED, WAITING, AGGREGATED -> outcome;
            case FAILED, RETRYING, DEAD_LETTERED -> RunOutcome.FAILED;
        };
        final Object made = openExchange.getOutput() != null && openExchange.getOutput().getPayload() != null
            ? openExchange.getOutput().getPayload()
            : openExchange.getInputPayloadAs(Object.class);
        close(ended, openExchange, made, ended == RunOutcome.FAILED ? exceptionType : null,
            ended == RunOutcome.FAILED ? exceptionMessage : null);
    }

    private void close(RunOutcome ended, ExchangeImpl with, Object payload, String type, String message) {
        final String step = openStep;
        final Object carried = openCarried;
        openStep = null;
        openExchange = null;
        openCarried = null;
        report(new StepRecord(Instant.now(), flowName, lineage, attempt, step, ended,
            Duration.ofNanos(System.nanoTime() - openedNanos), with, payload, type, message, carried));
    }

    // what listens to the steps never fails them
    private Object report(StepRecord record) {
        try {
            return sink.step(record);
        } catch (RuntimeException | StackOverflowError failure) {
            sysLogger.warn("Unable to record what a step of flow '{}' did", flowName, failure);
            return null;
        }
    }

    private void fail(Throwable failure) {
        outcome = RunOutcome.FAILED;
        exceptionType = failure.getClass().getName();
        exceptionMessage = failure.getMessage();
    }

}
