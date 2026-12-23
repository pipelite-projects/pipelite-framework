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

import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.Lineage;

import java.time.Duration;
import java.time.Instant;

/**
 * The run of a flow that the current thread is doing, while it is reported: the steps and the error handling tell it
 * how far it got and how it went. When the thread is not doing one, all of this does nothing.
 */
public final class ExecutionRun {

    private static final ThreadLocal<ExecutionRun> CURRENT = new ThreadLocal<>();

    private final ExecutionSink sink;
    private final String flowName;
    private final Lineage lineage;
    private final int attempt;
    private final Instant startedAt;

    private RunOutcome outcome = RunOutcome.COMPLETED;
    // read by who inspects the run while it goes on
    private volatile String lastStep;
    private volatile ExchangeImpl exchange;
    private String exceptionType;
    private String exceptionMessage;

    private ExecutionRun(ExecutionSink sink, String flowName, ExchangeImpl exchange, int attempt) {
        this.sink = sink;
        this.flowName = flowName;
        this.exchange = exchange;
        this.lineage = Lineage.of(exchange);
        this.attempt = attempt;
        this.startedAt = Instant.now();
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

    static void run(ExecutionSink sink, String flowName, ExchangeImpl exchange, int attempt, Runnable body) {
        final ExecutionRun outer = CURRENT.get();
        final ExecutionRun run = new ExecutionRun(sink, flowName, exchange, attempt);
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
        run(current.sink, current.flowName, exchange, 1, body);
    }

    public static void stepReached(String step, ExchangeImpl exchange) {
        final ExecutionRun run = CURRENT.get();
        if (run != null) {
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
        }
    }

    private void fail(Throwable failure) {
        outcome = RunOutcome.FAILED;
        exceptionType = failure.getClass().getName();
        exceptionMessage = failure.getMessage();
    }

}
