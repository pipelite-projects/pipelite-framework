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
 * An exchange as it entered a flow, before the first step ran. The payload is asked for on its own, with
 * {@link ExecutionJournal#inspectEnteredPayload(String, String)}.
 *
 * @param lineage     the ids of the exchange
 * @param flowName    the flow
 * @param enteredAt   when the first run of the flow on it began
 * @param headers     the headers it entered with
 * @param payloadType the class of the payload it entered with, {@code null} when the payload was {@code null}
 */
public record EnteredExchange(ExchangeLineage lineage, String flowName, Instant enteredAt,
                              Map<String, Object> headers, String payloadType) {
}
