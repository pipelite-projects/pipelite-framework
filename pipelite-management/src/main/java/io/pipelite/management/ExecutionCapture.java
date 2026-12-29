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

import io.pipelite.core.exchange.internal.Lineage;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * One capture of the exchanges of the steps of the executions that start at a flow: which executions it follows, until
 * when and how much of each. It takes an execution when the run that begins it starts; the threads that run any flow ask
 * it when a step starts.
 */
final class ExecutionCapture {

    /**
     * What to copy of the exchange of a step, decided when it starts: up to {@code maxCharacters}, or nothing, for the
     * reason {@code omitted} says.
     */
    record CopyPlan(int maxCharacters, String omitted) {
    }

    private final StepCapture limits;
    private final Instant since = Instant.now();
    private final long startedNanos = System.nanoTime();
    // of each execution followed, how many steps had their data copied
    private final Map<String, AtomicInteger> followed = new ConcurrentHashMap<>();
    private final LongAdder stepsLeftOut = new LongAdder();
    private final CopyPlan copy;
    private final CopyPlan omission;
    private int taken;
    // why no more executions are taken, null while they are
    private StepCaptureEnd end;
    // whether nothing more is captured, of the executions taken either
    private volatile boolean over;

    ExecutionCapture(StepCapture limits) {
        this.limits = limits;
        this.copy = new CopyPlan(limits.maxCharacters(), null);
        this.omission = new CopyPlan(limits.maxCharacters(), "the data of " + limits.maxStepsPerExecution()
            + " steps of the execution was copied already, as many as the capture allows");
    }

    /** An execution begins at the flow of this capture: it is followed if there is room for it. */
    synchronized void take(String executionId) {
        expire();
        if (end != null || followed.putIfAbsent(executionId, new AtomicInteger()) != null) {
            return;
        }
        taken++;
        if (taken == limits.maxExecutions()) {
            end = StepCaptureEnd.EXECUTIONS_REACHED;
        }
    }

    /**
     * What to copy of a step that starts now on an exchange with that lineage, if its execution is followed: the data,
     * or nothing once the execution has had as much as it is allowed. {@code null} if it is not followed. What an
     * aggregate releases comes from several executions: it is followed if any of them is.
     */
    CopyPlan planFor(Lineage lineage) {
        if (over) {
            return null;
        }
        if (isElapsed()) {
            synchronized (this) {
                expire();
            }
            return null;
        }
        AtomicInteger copied = lineage.executionId() == null ? null : followed.get(lineage.executionId());
        for (int i = 0; copied == null && i < lineage.relatedExecutionIds().size(); i++) {
            copied = followed.get(lineage.relatedExecutionIds().get(i));
        }
        if (copied == null) {
            return null;
        }
        final int max = limits.maxStepsPerExecution();
        return copied.get() < max && copied.incrementAndGet() <= max ? copy : omission;
    }

    /** A step of a followed execution goes without its data. */
    void leftOut() {
        stepsLeftOut.increment();
    }

    boolean isOver() {
        return over;
    }

    synchronized void stop() {
        expire();
        finish(StepCaptureEnd.STOPPED);
    }

    synchronized StepCaptureStatus status() {
        expire();
        return new StepCaptureStatus(limits, since, taken, stepsLeftOut.sum(), end);
    }

    private boolean isElapsed() {
        return System.nanoTime() - startedNanos >= limits.duration().toNanos();
    }

    private void expire() {
        if (!over && isElapsed()) {
            finish(StepCaptureEnd.DURATION_ELAPSED);
        }
    }

    // the first reason is the one that is told
    private void finish(StepCaptureEnd reason) {
        if (end == null) {
            end = reason;
        }
        over = true;
        followed.clear();
    }

}
