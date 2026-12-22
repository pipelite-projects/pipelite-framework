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
package io.pipelite.core.definition.internal;

/**
 * The DSL construct a step was written with. The node of a step does not say it: {@code process}, {@code filter} and
 * {@code transformPayload} build the same one. It is kept for {@code pipelite-management} (issue #196).
 */
public enum StepType {
    PROCESS,
    FILTER,
    TRANSFORM,
    WIRE_TAP,
    ROUTER,
    RECIPIENT_LIST,
    SPLIT,
    AGGREGATE,
    BARRIER
}
