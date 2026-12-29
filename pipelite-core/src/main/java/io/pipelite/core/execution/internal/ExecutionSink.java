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
package io.pipelite.core.execution.internal;

/** Takes what {@link ExecutionProbe} reports. It is called by the thread that runs the flow: it must not block. */
public interface ExecutionSink {

    void record(ExecutionRecord record);

    /** A run begins: who reads exchanges keeps it until it is {@link #finished}. */
    default void started(ExecutionRun run) {
    }

    default void finished(ExecutionRun run) {
    }

    /** Whether {@link #step} is to be told: asked once, when a run begins. */
    default boolean recordsSteps() {
        return false;
    }

    /**
     * A step began or ended. Called by the thread that runs the step, which waits for it. What is returned for a start
     * is handed back with the end of the same step, as {@link StepRecord#carried()}: it is how what is decided when a
     * step begins holds for its end.
     */
    default Object step(StepRecord record) {
        return null;
    }

}
