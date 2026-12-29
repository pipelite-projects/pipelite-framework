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
 * The start or the end of a step of a flow on an exchange.
 *
 * @param sequence         position among the step events of this context, from 1; they have a numbering of their own
 * @param type             whether the step began or ended
 * @param time             when
 * @param flowName         the flow
 * @param lineage          the ids of the exchange
 * @param attempt          the attempt of the run, from 1
 * @param step             the name of the step
 * @param outcome          how the step ended for this exchange; {@code null} for a start
 * @param duration         how long the step took, up to where it handed the exchange over; {@code null} for a start
 * @param exchange         what the step was given or, at its end, what it made; {@code null} unless asked for, for
 *                         every flow by the recording options or for one with a capture
 * @param exceptionType    the class of what failed; {@code null} unless the step failed
 * @param exceptionMessage its message; {@code null} unless the step failed
 */
public record StepEvent(long sequence, ExecutionEventType type, Instant time, String flowName, ExchangeLineage lineage,
                        int attempt, String step, ExecutionOutcome outcome, Duration duration, StepExchange exchange,
                        String exceptionType, String exceptionMessage) {
}
