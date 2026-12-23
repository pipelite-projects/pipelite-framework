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
 * @param capacity          how many events are kept, from 1 to {@value #MAX_CAPACITY}: the newer ones take the place of
 *                          the older
 * @param exchangeSnapshots whether the exchanges the flows work on can be read
 * @param finishedKept      how many of the runs that ended can still be read, from 0 to {@value #MAX_FINISHED}; their
 *                          exchanges, payload included, stay in memory
 */
public record RecordingOptions(int capacity, boolean exchangeSnapshots, int finishedKept) {

    public static final int DEFAULT_CAPACITY = 10_000;
    public static final int MAX_CAPACITY = 1_000_000;
    public static final int MAX_FINISHED = 100_000;

    public RecordingOptions {
        if (capacity < 1 || capacity > MAX_CAPACITY) {
            throw new IllegalArgumentException("The capacity must be from 1 to " + MAX_CAPACITY + ", not " + capacity);
        }
        if (finishedKept < 0 || finishedKept > MAX_FINISHED) {
            throw new IllegalArgumentException(
                "The finished runs kept must be from 0 to " + MAX_FINISHED + ", not " + finishedKept);
        }
        if (finishedKept > 0 && !exchangeSnapshots) {
            throw new IllegalArgumentException("Finished runs are kept to read their exchanges: ask for them with "
                + "withExchangeSnapshots(true)");
        }
    }

    public static RecordingOptions defaults() {
        return new RecordingOptions(DEFAULT_CAPACITY, false, 0);
    }

    public RecordingOptions withCapacity(int capacity) {
        return new RecordingOptions(capacity, exchangeSnapshots, finishedKept);
    }

    public RecordingOptions withExchangeSnapshots(boolean exchangeSnapshots) {
        return new RecordingOptions(capacity, exchangeSnapshots, finishedKept);
    }

    public RecordingOptions keepingFinished(int finishedKept) {
        return new RecordingOptions(capacity, exchangeSnapshots, finishedKept);
    }

}
