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

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

/**
 * One capture of the exchanges of the steps of a flow: which exchanges it takes, until when. The threads that run the
 * flow ask it when a step starts.
 */
final class FlowCapture {

    private final StepCapture limits;
    private final Instant since = Instant.now();
    private final long startedNanos = System.nanoTime();
    private final Set<String> exchanges = new HashSet<>();
    private int taken;
    // why no more exchanges are taken, null while they are
    private StepCaptureEnd end;
    // whether nothing more is captured, of the exchanges taken either
    private boolean over;

    FlowCapture(StepCapture limits) {
        this.limits = limits;
    }

    StepCapture limits() {
        return limits;
    }

    /** Whether a step that starts now on that exchange is captured, taking the exchange if there is room for it. */
    synchronized boolean takes(String exchangeId) {
        expire();
        if (over) {
            return false;
        }
        if (exchanges.contains(exchangeId)) {
            return true;
        }
        if (end != null) {
            return false;
        }
        exchanges.add(exchangeId);
        taken++;
        if (taken == limits.maxExchanges()) {
            end = StepCaptureEnd.EXCHANGES_REACHED;
        }
        return true;
    }

    synchronized void stop() {
        expire();
        finish(StepCaptureEnd.STOPPED);
    }

    synchronized StepCaptureStatus status() {
        expire();
        return new StepCaptureStatus(limits, since, taken, end);
    }

    private void expire() {
        if (!over && System.nanoTime() - startedNanos >= limits.duration().toNanos()) {
            finish(StepCaptureEnd.DURATION_ELAPSED);
        }
    }

    // the first reason is the one that is told
    private void finish(StepCaptureEnd reason) {
        if (end == null) {
            end = reason;
        }
        over = true;
        exchanges.clear();
    }

}
