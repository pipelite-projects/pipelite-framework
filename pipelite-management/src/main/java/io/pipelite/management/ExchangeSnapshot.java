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

import java.time.Instant;
import java.util.Map;

/**
 * An exchange as it is when it is asked for: what the step it is at, or the last one it reached, received, with the
 * changes made to it since. The payload is asked for on its own, with {@link ExecutionJournal#inspectPayload(String)}.
 * What it had when it entered its flow is read with {@link ExecutionJournal#inspectEntered(String, String)}.
 *
 * @param lineage        the ids of the exchange
 * @param flowName       the flow
 * @param attempt        1 for the first run of an exchange, n for its n-th attempt
 * @param step           the step it is at, or the last one it reached; {@code null} before the first
 * @param since          when this run of the flow on it began
 * @param endedAt        when it ended, {@code null} while it runs
 * @param outcome        how it ended, {@code null} while it runs
 * @param headers        the headers of the exchange
 * @param payloadType    the class of the payload, {@code null} when the payload is {@code null}
 * @param idempotencyKey the idempotency key of the exchange
 */
public record ExchangeSnapshot(ExchangeLineage lineage, String flowName, int attempt, String step, Instant since,
                               Instant endedAt, ExecutionOutcome outcome, Map<String, Object> headers,
                               String payloadType, String idempotencyKey) {

    public boolean isRunning() {
        return endedAt == null;
    }

}
