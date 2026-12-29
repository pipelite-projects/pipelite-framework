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

import io.pipelite.common.support.Preconditions;

import java.time.Duration;

/**
 * The limits of the capture of the exchanges of the steps of the executions that start at a flow, turned on with
 * {@link ExecutionJournal#captureStepExchanges(String, StepCapture)}.
 *
 * @param duration             how long the capture lasts, up to {@link #MAX_DURATION}
 * @param maxExecutions        how many executions it takes, from 1 to {@value #MAX_EXECUTIONS}
 * @param maxStepsPerExecution of how many steps of one execution it copies the data, from 1 to
 *                             {@value #MAX_STEPS_PER_EXECUTION}; a step counts each time it runs, on each element of a
 *                             {@code split} and at each attempt
 * @param maxCharacters        how large the copy of an exchange at a step may be, the names and values of its headers
 *                             and the text of its payload together, from 1 to {@value #MAX_CHARACTERS}; a larger one is
 *                             not kept
 */
public record StepCapture(Duration duration, int maxExecutions, int maxStepsPerExecution, int maxCharacters) {

    public static final Duration MAX_DURATION = Duration.ofDays(1);
    public static final int MAX_EXECUTIONS = 100_000;
    public static final int MAX_STEPS_PER_EXECUTION = 100_000;
    public static final int MAX_CHARACTERS = 1 << 20;

    public StepCapture {
        Preconditions.notNull(duration, "duration is required and cannot be null");
        if (duration.isNegative() || duration.isZero() || duration.compareTo(MAX_DURATION) > 0) {
            throw new IllegalArgumentException(
                "The duration must be positive and not longer than " + MAX_DURATION + ", not " + duration);
        }
        if (maxExecutions < 1 || maxExecutions > MAX_EXECUTIONS) {
            throw new IllegalArgumentException(
                "The executions must be from 1 to " + MAX_EXECUTIONS + ", not " + maxExecutions);
        }
        if (maxStepsPerExecution < 1 || maxStepsPerExecution > MAX_STEPS_PER_EXECUTION) {
            throw new IllegalArgumentException("The steps of an execution must be from 1 to "
                + MAX_STEPS_PER_EXECUTION + ", not " + maxStepsPerExecution);
        }
        if (maxCharacters < 1 || maxCharacters > MAX_CHARACTERS) {
            throw new IllegalArgumentException(
                "The characters of a copy must be from 1 to " + MAX_CHARACTERS + ", not " + maxCharacters);
        }
    }

}
