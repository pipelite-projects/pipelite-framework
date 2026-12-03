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

/**
 * The headers that an aggregate puts on the exchange it lets go on (issue #163), to say what the exchange was made
 * of. They are headers like any other: they cross to another system only if the flow asks for it with {@code
 * propagateHeaders(...)}.
 */
public final class AggregateHeaders {

    /** The number of exchanges that made the group, an {@code Integer}. */
    public static final String SIZE = "Pipelite-Aggregate-Size";

    /** The number of exchanges that were expected, an {@code Integer}; absent when the aggregate does not expect a number. */
    public static final String EXPECTED = "Pipelite-Aggregate-Expected";

    /** {@code true}, a {@code Boolean}, when the group was closed by the timeout before it was complete; absent otherwise. */
    public static final String INCOMPLETE = "Pipelite-Aggregate-Incomplete";

    private AggregateHeaders() {
    }
}
