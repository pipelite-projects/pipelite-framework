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
 * How the executions are recorded.
 *
 * @param capacity how many events are kept, from 1 to {@value #MAX_CAPACITY}: the newer ones take the place of the older
 */
public record RecordingOptions(int capacity) {

    public static final int DEFAULT_CAPACITY = 10_000;
    public static final int MAX_CAPACITY = 1_000_000;

    public RecordingOptions {
        if (capacity < 1 || capacity > MAX_CAPACITY) {
            throw new IllegalArgumentException("The capacity must be from 1 to " + MAX_CAPACITY + ", not " + capacity);
        }
    }

    public static RecordingOptions defaults() {
        return new RecordingOptions(DEFAULT_CAPACITY);
    }

    public RecordingOptions withCapacity(int capacity) {
        return new RecordingOptions(capacity);
    }

}
