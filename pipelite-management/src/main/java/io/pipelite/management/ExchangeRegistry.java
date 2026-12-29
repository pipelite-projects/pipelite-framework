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
import io.pipelite.core.execution.internal.ExecutionRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * The runs that are going on and the last ones that ended. It holds the exchanges themselves, so only the headers they
 * entered their flow with are copied before someone asks, and it never makes a flow wait.
 */
final class ExchangeRegistry {

    /** A run, with when it ended: {@code null} while it goes on. */
    record Seen(long sequence, ExecutionRun run, Instant endedAt) {
    }

    /** What an exchange had when it entered a flow: a copy of the headers, and the payload itself. */
    record Entered(Map<String, Object> headers, Object payload, Instant at) {
    }

    /** A run, with what its exchange had when it entered the flow. */
    record EnteredRun(ExecutionRun run, Entered entered) {
    }

    // one exchange on one flow: the same id can be used again in a later flow, with another lineage
    private record Key(String flowName, Lineage lineage) {

        static Key of(ExecutionRun run) {
            return new Key(run.flowName(), run.lineage());
        }
    }

    // shared by the runs held on the same key; entered is null when it is not known
    private record Held(Entered entered, int runs) {
    }

    private static final Logger sysLogger = LoggerFactory.getLogger(ExchangeRegistry.class);

    private final Map<Key, Held> held = new ConcurrentHashMap<>();
    private final Set<ExecutionRun> running = ConcurrentHashMap.newKeySet();
    private final AtomicReferenceArray<Seen> finished;
    private final AtomicLong ended = new AtomicLong();

    ExchangeRegistry(int finishedKept) {
        this.finished = new AtomicReferenceArray<>(finishedKept);
    }

    void started(ExecutionRun run) {
        // a run that goes on from an earlier one has, by then, the headers and the payload the steps made
        final Entered now = run.isResumption() ? null : enteredBy(run);
        // the first run of a key says what it entered with: a later one never replaces it
        held.compute(Key.of(run), (key, before) -> before == null
            ? new Held(now, 1)
            : new Held(before.entered(), before.runs() + 1));
        running.add(run);
    }

    void finished(ExecutionRun run) {
        // among the ended ones before it leaves the running ones, so that it is found all along
        if (finished.length() > 0) {
            final long sequence = ended.getAndIncrement();
            final Seen evicted = finished.getAndSet((int) (sequence % finished.length()),
                new Seen(sequence, run, Instant.now()));
            running.remove(run);
            if (evicted != null) {
                release(evicted.run());
            }
        } else {
            running.remove(run);
            release(run);
        }
    }

    /** The runs that are going on, the oldest first. */
    List<ExecutionRun> running() {
        return running.stream()
            .sorted(Comparator.comparing(ExecutionRun::startedAt))
            .toList();
    }

    /** The run going on on that exchange, or else the last one that ended and is kept. */
    Optional<Seen> find(String exchangeId) {
        return find(run -> run.lineage().exchangeId().equals(exchangeId));
    }

    /**
     * What the exchange with that id had when it entered that flow: of the run going on on it there, or else of the last
     * one that ended and is kept. Empty too if it is not known.
     */
    Optional<EnteredRun> findEntered(String flowName, String exchangeId) {
        return find(run -> run.flowName().equals(flowName) && run.lineage().exchangeId().equals(exchangeId))
            .flatMap(seen -> Optional.ofNullable(held.get(Key.of(seen.run())))
                .map(Held::entered)
                .map(entered -> new EnteredRun(seen.run(), entered)));
    }

    private Optional<Seen> find(Predicate<ExecutionRun> wanted) {
        final Optional<Seen> going = running.stream()
            .filter(wanted)
            .max(Comparator.comparing(ExecutionRun::startedAt))
            .map(run -> new Seen(-1, run, null));
        if (going.isPresent()) {
            return going;
        }
        return IntStream.range(0, finished.length())
            .mapToObj(finished::get)
            .filter(seen -> seen != null && wanted.test(seen.run()))
            .max(Comparator.comparingLong(Seen::sequence));
    }

    private void release(ExecutionRun run) {
        held.computeIfPresent(Key.of(run),
            (key, before) -> before.runs() == 1 ? null : new Held(before.entered(), before.runs() - 1));
    }

    // before the first step: what is kept of the exchange never fails its run
    private static Entered enteredBy(ExecutionRun run) {
        try {
            return new Entered(ExchangeReading.headersOf(run.exchange()), run.givenPayload(), run.startedAt());
        } catch (RuntimeException failure) {
            sysLogger.warn("Unable to keep what an exchange entered flow '{}' with", run.flowName(), failure);
            return null;
        }
    }

}
