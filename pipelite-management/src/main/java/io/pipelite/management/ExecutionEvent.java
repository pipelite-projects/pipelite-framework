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

import java.time.Duration;
import java.time.Instant;

/**
 * The start or the end of the run of a flow on an exchange.
 *
 * @param sequence      grows by one with each event of a journal
 * @param lineage       the ids of the exchange
 * @param attempt       1 for the first run of an exchange, n for its n-th attempt
 * @param outcome       how it ended, {@code null} for a start
 * @param duration      how long the run took, without the time spent waiting for it; {@code null} for a start, and for
 *                      an end that no run produced (the attempts of a retry are over, a wait expired)
 * @param lastStep      the last step it reached, {@code null} for a start
 * @param exceptionType the class of the failure, {@code null} if there was none
 */
public record ExecutionEvent(long sequence, ExecutionEventType type, Instant time, String flowName,
                             ExchangeLineage lineage, int attempt, ExecutionOutcome outcome, Duration duration,
                             String lastStep, String exceptionType, String exceptionMessage) {
}
