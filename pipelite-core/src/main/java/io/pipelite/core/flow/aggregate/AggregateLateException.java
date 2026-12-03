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

/**
 * An exchange arrived at an aggregate for a group that was already closed: it was released, or given up, while this
 * exchange was still on its way (a retried element, say). It goes to the dead letter queue with this exception.
 */
public class AggregateLateException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String aggregateId;
    private final String key;

    public AggregateLateException(String aggregateId, String key, String contributor) {
        super(String.format("Aggregate '%s' key '%s': '%s' arrived after the group was closed", aggregateId, key, contributor));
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
