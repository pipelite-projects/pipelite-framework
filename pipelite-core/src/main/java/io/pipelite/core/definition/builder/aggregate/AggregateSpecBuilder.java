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

import io.pipelite.dsl.aggregate.AggregateOperations;
import io.pipelite.dsl.aggregate.Release;
import io.pipelite.dsl.aggregate.TimeoutAction;
import io.pipelite.dsl.correlation.Correlation;
import io.pipelite.dsl.correlation.CorrelationConfigurator;
import io.pipelite.dsl.split.SplitHeaders;

import java.time.Duration;
import java.util.Objects;

/**
 * The implementation of {@link AggregateOperations}: collects what the user declared and, in {@link #build()},
 * checks it, so an aggregate that could never work is refused when the flow is defined.
 */
public final class AggregateSpecBuilder implements AggregateOperations {

    private Correlation correlation;
    private Integer expectedCount;
    private String expectedHeader;
    private Release release = Release.all();
    private Duration timeout;
    private TimeoutAction onTimeout;

    /**
     * The aggregate that closes the nearest {@code split} before it: the group is the elements of that split (its id
     * is the key, its size the number to wait for), the payloads leave as a list in the order of the collection. The
     * timeout is the default of the context, and a group that is not complete in time goes to the dead letter queue.
     */
    public static AggregateSpec closingASplit() {
        return new AggregateSpec(Correlation.ofHeader(SplitHeaders.ID), null, SplitHeaders.SIZE, Release.all(), null,
            TimeoutAction.DEAD_LETTER);
    }

    @Override
    public AggregateOperations correlateBy(CorrelationConfigurator correlation) {
        this.correlation = Correlation.from(correlation);
        return this;
    }

    @Override
    public AggregateOperations expect(int contributions) {
        if (contributions < 1) {
            throw new IllegalArgumentException("an aggregate expects at least one exchange, got " + contributions);
        }
        this.expectedCount = contributions;
        return this;
    }

    @Override
    public AggregateOperations expectFromHeader(String headerName) {
        if (headerName == null || headerName.isBlank()) {
            throw new IllegalArgumentException("expectFromHeader needs the name of a header");
        }
        this.expectedHeader = headerName;
        return this;
    }

    @Override
    public AggregateOperations release(Release release) {
        this.release = Objects.requireNonNull(release, "release is required and cannot be null");
        return this;
    }

    @Override
    public AggregateOperations timeout(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout is required and cannot be null");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("the timeout of an aggregate must be positive, got " + timeout);
        }
        this.timeout = timeout;
        return this;
    }

    @Override
    public AggregateOperations onTimeout(TimeoutAction action) {
        this.onTimeout = Objects.requireNonNull(action, "action is required and cannot be null");
        return this;
    }

    /** Checks what was declared and returns it as an immutable {@link AggregateSpec}. */
    public AggregateSpec build() {
        if (timeout == null) {
            throw new IllegalArgumentException("an aggregate needs a timeout: without one a group that misses an exchange waits forever");
        }
        if (onTimeout == null) {
            throw new IllegalArgumentException("an aggregate needs onTimeout(...): say what happens to a group that the timeout closes, "
                + TimeoutAction.RELEASE + " or " + TimeoutAction.DEAD_LETTER);
        }
        if (expectedCount != null && expectedHeader != null) {
            throw new IllegalArgumentException("an aggregate expects a number or reads it from a header, not both");
        }
        if (expectedCount == null && expectedHeader == null && onTimeout != TimeoutAction.RELEASE) {
            throw new IllegalArgumentException("an aggregate that does not expect a number of exchanges is closed by its timeout alone, "
                + "so its onTimeout must be " + TimeoutAction.RELEASE + ": with " + TimeoutAction.DEAD_LETTER + " nothing would ever go on");
        }
        return new AggregateSpec(correlation, expectedCount, expectedHeader, release, timeout, onTimeout);
    }
}
