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
package io.pipelite.core.flow.execution.deadletter;

import java.util.Objects;

/**
 * Which entries of the dead letter queue to read (issue #199). Each criterion is the exact value an entry must have;
 * {@code null} admits any.
 *
 * @param flowName        the flow the exchange failed in
 * @param failedProcessor the step it failed in
 * @param exceptionType   the class name of the exception
 */
public record DeadLetterFilter(String flowName, String failedProcessor, String exceptionType) {

    /** Every entry. */
    public static DeadLetterFilter any() {
        return new DeadLetterFilter(null, null, null);
    }

    public static DeadLetterFilter ofFlow(String flowName) {
        return new DeadLetterFilter(Objects.requireNonNull(flowName, "flowName is required and cannot be null"), null, null);
    }

    public boolean matches(DeadLetteredExchange entry) {
        return admits(flowName, entry.getFlowName())
            && admits(failedProcessor, entry.getFailedProcessor())
            && admits(exceptionType, entry.getExceptionType());
    }

    private static boolean admits(String criterion, String value) {
        return criterion == null || criterion.equals(value);
    }

}
