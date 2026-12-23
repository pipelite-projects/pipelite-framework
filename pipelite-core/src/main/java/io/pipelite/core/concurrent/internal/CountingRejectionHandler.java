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
package io.pipelite.core.concurrent.internal;

import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.LongAdder;

/** Rejects as {@link ThreadPoolExecutor.AbortPolicy} does, and counts how many times. */
public final class CountingRejectionHandler implements RejectedExecutionHandler {

    private final RejectedExecutionHandler delegate = new ThreadPoolExecutor.AbortPolicy();
    private final LongAdder rejected = new LongAdder();

    @Override
    public void rejectedExecution(Runnable task, ThreadPoolExecutor executor) {
        rejected.increment();
        delegate.rejectedExecution(task, executor);
    }

    public long rejected() {
        return rejected.sum();
    }

}
