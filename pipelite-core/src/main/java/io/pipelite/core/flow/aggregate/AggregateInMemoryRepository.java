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
package io.pipelite.core.flow.aggregate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/** Keeps the aggregates in memory: a restart loses every group that was waiting. For a short-lived test. */
public class AggregateInMemoryRepository implements AggregateRepository {

    private record Id(String aggregateId, String key) {
    }

    private final Map<Id, AggregateState> states = new ConcurrentHashMap<>();

    @Override
    @SuppressWarnings("unchecked")
    public <R> R update(String aggregateId, String key, Supplier<AggregateState> onAbsent, Function<AggregateState, R> action) {
        final Object[] result = new Object[1];
        // compute runs alone for the key, which is the atomicity the contract asks for
        states.compute(new Id(aggregateId, key), (id, current) -> {
            final AggregateState state = current != null ? current : onAbsent.get();
            if (state == null) {
                return null;
            }
            result[0] = action.apply(state);
            return state;
        });
        return (R) result[0];
    }

    @Override
    public Optional<AggregateState> tryLoad(String aggregateId, String key) {
        return Optional.ofNullable(states.get(new Id(aggregateId, key)));
    }

    @Override
    public List<AggregateState> findDue(Instant now) {
        return states.values().stream()
            .filter(state -> !state.getDueAt().isAfter(now))
            .toList();
    }

    @Override
    public void remove(String aggregateId, String key) {
        states.remove(new Id(aggregateId, key));
    }
}
