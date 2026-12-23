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

import io.pipelite.core.execution.internal.ExecutionRun;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.stream.IntStream;

/**
 * The runs that are going on and the last ones that ended. It holds the exchanges themselves, so nothing of them is
 * copied until someone asks, and it never makes a flow wait.
 */
final class ExchangeRegistry {

    /** A run, with when it ended: {@code null} while it goes on. */
    record Seen(long sequence, ExecutionRun run, Instant endedAt) {
    }

    private final Set<ExecutionRun> running = ConcurrentHashMap.newKeySet();
    private final AtomicReferenceArray<Seen> finished;
    private final AtomicLong ended = new AtomicLong();

    ExchangeRegistry(int finishedKept) {
        this.finished = new AtomicReferenceArray<>(finishedKept);
    }

    void started(ExecutionRun run) {
        running.add(run);
    }

    void finished(ExecutionRun run) {
        // among the ended ones before it leaves the running ones, so that it is found all along
        if (finished.length() > 0) {
            final long sequence = ended.getAndIncrement();
            finished.set((int) (sequence % finished.length()), new Seen(sequence, run, Instant.now()));
        }
        running.remove(run);
    }

    /** The runs that are going on, the oldest first. */
    List<ExecutionRun> running() {
        return running.stream()
            .sorted(Comparator.comparing(ExecutionRun::startedAt))
            .toList();
    }

    /** The run going on on that exchange, or else the last one that ended and is kept. */
    Optional<Seen> find(String exchangeId) {
        final Optional<Seen> going = running.stream()
            .filter(run -> run.lineage().exchangeId().equals(exchangeId))
            .max(Comparator.comparing(ExecutionRun::startedAt))
            .map(run -> new Seen(-1, run, null));
        if (going.isPresent()) {
            return going;
        }
        return IntStream.range(0, finished.length())
            .mapToObj(finished::get)
            .filter(seen -> seen != null && seen.run().lineage().exchangeId().equals(exchangeId))
            .max(Comparator.comparingLong(Seen::sequence));
    }

}
