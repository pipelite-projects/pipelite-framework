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

/**
 * An exchange a flow is working on.
 *
 * @param lineage  the ids of the exchange
 * @param flowName the flow
 * @param attempt  1 for the first run of an exchange, n for its n-th attempt
 * @param step     the step it is at, {@code null} before the first
 * @param since    when this run of the flow on it began
 */
public record RunningExchange(ExchangeLineage lineage, String flowName, int attempt, String step, Instant since) {
}
