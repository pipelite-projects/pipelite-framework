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
 * The limits of the capture of the exchanges of the steps of one flow, turned on with
 * {@link ExecutionJournal#captureStepExchanges(String, StepCapture)}.
 *
 * @param duration      how long the capture lasts, up to {@link #MAX_DURATION}
 * @param maxExchanges  how many exchanges it takes, from 1 to {@value #MAX_EXCHANGES}
 * @param maxCharacters how large the copy of an exchange at a step may be, the names and values of its headers and the
 *                      text of its payload together, from 1 to {@value #MAX_CHARACTERS}; a larger one is not kept
 */
public record StepCapture(Duration duration, int maxExchanges, int maxCharacters) {

    public static final Duration MAX_DURATION = Duration.ofDays(1);
    public static final int MAX_EXCHANGES = 100_000;
    public static final int MAX_CHARACTERS = 1 << 20;

    public StepCapture {
        Preconditions.notNull(duration, "duration is required and cannot be null");
        if (duration.isNegative() || duration.isZero() || duration.compareTo(MAX_DURATION) > 0) {
            throw new IllegalArgumentException(
                "The duration must be positive and not longer than " + MAX_DURATION + ", not " + duration);
        }
        if (maxExchanges < 1 || maxExchanges > MAX_EXCHANGES) {
            throw new IllegalArgumentException(
                "The exchanges must be from 1 to " + MAX_EXCHANGES + ", not " + maxExchanges);
        }
        if (maxCharacters < 1 || maxCharacters > MAX_CHARACTERS) {
            throw new IllegalArgumentException(
                "The characters of a copy must be from 1 to " + MAX_CHARACTERS + ", not " + maxCharacters);
        }
    }

}
