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
package io.pipelite.dsl.aggregate;

import io.pipelite.dsl.correlation.CorrelationConfigurator;

import java.time.Duration;

/**
 * The settings of an aggregate, a step that holds the exchanges that reach it, in groups, until a group is
 * complete, and then lets <em>one</em> exchange go on, built from the group (issue #163). A {@link #timeout} and a
 * {@link #onTimeout} are required, and so is a way to know when a group is complete ({@link #expect(int)} or {@link
 * #expectFromHeader}) unless the group is closed by time alone, with {@link TimeoutAction#RELEASE}; mistakes are
 * reported when the flow is defined, not when the first exchange arrives.
 * <p>
 * An aggregate works on the exchanges that reach it, whoever sent them: the elements of a {@code split}, the
 * exchanges of one flow processed in parallel, the results of several flows. The state of the groups is kept on
 * disk, so a group that is waiting survives a restart. The payloads must therefore be serializable.
 */
public interface AggregateOperations {

    /**
     * What the exchanges of one group have in common: the same key is the same group. Optional: without it, every
     * exchange that reaches the step belongs to one group at a time (a batch).
     */
    AggregateOperations correlateBy(CorrelationConfigurator correlation);

    /** A group is complete when this many different exchanges have arrived. */
    AggregateOperations expect(int contributions);

    /**
     * A group is complete when as many different exchanges as the header {@code headerName} says have arrived. The
     * header is a number ({@code Integer}, {@code Long}, or text that is one) and is read from the exchanges of the
     * group: it is the same on all of them, for the elements of a split {@link
     * io.pipelite.dsl.split.SplitHeaders#SIZE}.
     */
    AggregateOperations expectFromHeader(String headerName);

    /** What leaves the aggregate once a group is complete. Defaults to {@link Release#all()}. */
    AggregateOperations release(Release release);

    /**
     * How long a group waits, counted from its first arrival, before it is closed by time. Required: without it a
     * group that is missing an exchange (one that failed for good, say) would wait forever.
     */
    AggregateOperations timeout(Duration timeout);

    /**
     * What happens to a group that the timeout closes: its exchanges are {@linkplain TimeoutAction#RELEASE released
     * as they are}, flagged as incomplete, or {@linkplain TimeoutAction#DEAD_LETTER sent to the dead letter queue}.
     * Required together with {@link #timeout}.
     */
    AggregateOperations onTimeout(TimeoutAction action);
}
