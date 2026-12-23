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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * What the runs of a flow go through: while it is closed none starts, and the ones that had started are counted until
 * they end. Entering an open gate takes no lock.
 */
public final class FlowGate {

    private final AtomicInteger running = new AtomicInteger();
    private final List<Runnable> held = new ArrayList<>();
    private volatile boolean closed;
    private boolean released;

    /** Counts a run in, if the gate is open. Whoever gets {@code true} calls {@link #exit()} when it is over. */
    public boolean tryEnter() {
        if (closed) {
            return false;
        }
        running.incrementAndGet();
        // closed in between: whoever closed it may have read the count before the increment
        if (!closed) {
            return true;
        }
        running.decrementAndGet();
        return false;
    }

    /**
     * As {@link #tryEnter()}, waiting while the gate is closed.
     *
     * @return {@code false} when the context is stopping and the gate will not open again
     */
    public boolean enter() throws InterruptedException {
        while (!tryEnter()) {
            synchronized (this) {
                while (closed && !released) {
                    wait();
                }
                if (closed) {
                    return false;
                }
            }
        }
        return true;
    }

    public void exit() {
        running.decrementAndGet();
    }

    /** Runs {@code task} now, or keeps it for when the gate opens: for a run that has no queue to wait in. */
    public void runOrHold(Runnable task) {
        while (!tryEnter()) {
            synchronized (this) {
                if (closed) {
                    held.add(task);
                    return;
                }
            }
        }
        try {
            task.run();
        } finally {
            exit();
        }
    }

    /** How many runs are under way. */
    public int running() {
        return running.get();
    }

    public boolean isClosed() {
        return closed;
    }

    synchronized void close() {
        closed = true;
    }

    /** @return the tasks that were held, for the caller to run with {@link #runOrHold} */
    synchronized List<Runnable> open() {
        closed = false;
        notifyAll();
        final List<Runnable> waiting = List.copyOf(held);
        held.clear();
        return waiting;
    }

    /** The context is stopping: whoever waits for the gate is told that it will not open. */
    synchronized void release() {
        released = true;
        notifyAll();
    }

}
