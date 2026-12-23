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

/**
 * Told of the events of a journal, one at a time and in order, by a thread of its own: it cannot slow down or fail an
 * execution. One that does not keep up loses events, which shows as a jump in {@link ExecutionEvent#sequence()}.
 */
@FunctionalInterface
public interface ExecutionListener {

    void onEvent(ExecutionEvent event);

    /**
     * A step began or ended, when the step events are recorded. They are delivered by the same thread as
     * {@link #onEvent}, each kind in its own order: nothing says which of two events of different kinds comes first,
     * their times do.
     */
    default void onStep(StepEvent event) {
    }

}
