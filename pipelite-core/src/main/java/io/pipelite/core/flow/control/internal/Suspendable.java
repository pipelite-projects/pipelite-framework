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
package io.pipelite.core.flow.control.internal;

/** The consumer of a flow that can be stopped on its own, while the context goes on. */
public interface Suspendable {

    /** What every run of the flow goes through. */
    FlowGate gate();

    /** While open, whoever sends to the flow is not made to wait, however many exchanges its queue holds. */
    void openPressureGate(boolean open);

    /** Stops the source taking exchanges in. It may block. Nothing to do for a flow that has no source to stop. */
    default void suspendSource() {
    }

    /** Lets the source take exchanges in again. */
    default void resumeSource() {
    }

}
