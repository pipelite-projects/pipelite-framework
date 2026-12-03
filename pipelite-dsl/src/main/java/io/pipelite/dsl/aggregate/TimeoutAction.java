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
package io.pipelite.dsl.aggregate;

/** What an aggregate does with a group that its timeout closed before the group was complete. */
public enum TimeoutAction {

    /**
     * The exchanges that arrived go on, as the group would have: the exchange has {@link
     * AggregateHeaders#INCOMPLETE} set to {@code true}, and {@link AggregateHeaders#SIZE} and {@link
     * AggregateHeaders#EXPECTED} say how many arrived and how many were expected. With no {@code expect}, it is how a
     * group is closed by time alone, a batch every so often.
     */
    RELEASE,

    /** Each exchange of the group goes to the dead letter queue, with the exception that says what the group was waiting for. */
    DEAD_LETTER
}
