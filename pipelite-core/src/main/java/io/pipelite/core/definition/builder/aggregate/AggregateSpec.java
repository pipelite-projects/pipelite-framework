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
package io.pipelite.core.definition.builder.aggregate;

import io.pipelite.dsl.aggregate.Release;
import io.pipelite.dsl.aggregate.TimeoutAction;
import io.pipelite.dsl.correlation.Correlation;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * What an aggregate declares (issue #163), checked and immutable: how the exchanges are grouped, when a group is
 * complete, what leaves it, and when and how it is given up. Built by {@link AggregateSpecBuilder}.
 */
public final class AggregateSpec {

    private final Correlation correlation;
    private final Integer expectedCount;
    private final String expectedHeader;
    private final Release release;
    private final Duration timeout;
    private final TimeoutAction onTimeout;

    AggregateSpec(Correlation correlation, Integer expectedCount, String expectedHeader, Release release,
                  Duration timeout, TimeoutAction onTimeout) {
        this.correlation = correlation;
        this.expectedCount = expectedCount;
        this.expectedHeader = expectedHeader;
        this.release = Objects.requireNonNull(release, "release is required and cannot be null");
        this.timeout = timeout;
        this.onTimeout = Objects.requireNonNull(onTimeout, "onTimeout is required and cannot be null");
    }

    /** How the group of an exchange is told; empty when every exchange belongs to the one group that is open. */
    public Optional<Correlation> getCorrelation() {
        return Optional.ofNullable(correlation);
    }

    /** The fixed number of exchanges that complete a group, if the aggregate declared one. */
    public Optional<Integer> getExpectedCount() {
        return Optional.ofNullable(expectedCount);
    }

    /** The header that says how many exchanges complete the group, if the aggregate declared one. */
    public Optional<String> getExpectedHeader() {
        return Optional.ofNullable(expectedHeader);
    }

    public Release getRelease() {
        return release;
    }

    /** How long a group waits; empty when the aggregate takes the default of the context (the one that closes a split). */
    public Optional<Duration> getTimeout() {
        return Optional.ofNullable(timeout);
    }

    public TimeoutAction getOnTimeout() {
        return onTimeout;
    }
}
