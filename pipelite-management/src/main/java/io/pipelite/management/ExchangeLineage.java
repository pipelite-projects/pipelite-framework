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

import java.util.List;

/**
 * Where an exchange comes from: what links the exchanges that are part of the same piece of work, across flows,
 * splits, retries and aggregates, and across an external system when its sink and its source are told to.
 *
 * @param executionId              the execution it belongs to
 * @param exchangeId               its id, the same in every step of a flow
 * @param parentExchangeId         the exchange it was made from, {@code null} for the first of an execution
 * @param relatedExecutionIds      the other executions an aggregate joined into this one
 * @param relatedParentExchangeIds the other exchanges an aggregate made it from
 */
public record ExchangeLineage(String executionId, String exchangeId, String parentExchangeId,
                              List<String> relatedExecutionIds, List<String> relatedParentExchangeIds) {

    public ExchangeLineage {
        relatedExecutionIds = List.copyOf(relatedExecutionIds);
        relatedParentExchangeIds = List.copyOf(relatedParentExchangeIds);
    }

}
