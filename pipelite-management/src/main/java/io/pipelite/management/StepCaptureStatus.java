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
 * The capture of the exchanges of the steps of the executions that start at a flow, as it is when asked for.
 *
 * @param limits       the limits it was turned on with
 * @param since        when it was turned on
 * @param executions   how many executions it has taken
 * @param stepsLeftOut how many steps of the executions it follows went without their data, because
 *                     {@link StepCapture#maxStepsPerExecution()} of their execution were copied already
 * @param end          why it takes no more executions; {@code null} while it is on
 */
public record StepCaptureStatus(StepCapture limits, Instant since, int executions, long stepsLeftOut,
                                StepCaptureEnd end) {

    /** Whether it takes executions that have not started yet. */
    public boolean isOn() {
        return end == null;
    }

}
