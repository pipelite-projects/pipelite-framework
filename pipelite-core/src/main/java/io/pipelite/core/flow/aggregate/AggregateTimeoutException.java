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

import java.time.Duration;

/**
 * A group waited at an aggregate for longer than the aggregate allows and was set to be sent to the dead letter queue:
 * each of its exchanges goes there with this exception, which says how many arrived and how many were expected.
 */
public class AggregateTimeoutException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String aggregateId;
    private final String key;

    public AggregateTimeoutException(String aggregateId, String key, Duration timeout, int arrived, Integer expected) {
        super(String.format("Aggregate '%s' key '%s' gave up after %s: %d exchange(s) arrived%s", aggregateId, key, timeout, arrived,
            expected != null ? ", " + expected + " expected" : ""));
        this.aggregateId = aggregateId;
        this.key = key;
    }

    public String getAggregateId() {
        return aggregateId;
    }

    public String getKey() {
        return key;
    }
}
