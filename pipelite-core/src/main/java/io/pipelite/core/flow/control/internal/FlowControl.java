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

import io.pipelite.core.concurrent.internal.DefaultThreadFactory;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.flow.internal.Flow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Stops and starts single flows. A request takes effect on the gate of the flow at once; the source is stopped and
 * started by a thread of its own, one request after another, so that the caller does not wait for it.
 */
public final class FlowControl {

    private static final long SHUTDOWN_TIMEOUT_SECONDS = 30;

    private static final class Switch {
        private Flow flow;
        private boolean stopRequested;
        /** Read and written by the transition thread only. */
        private boolean sourceSuspended;
        private int pending;
    }

    private final Logger sysLogger = LoggerFactory.getLogger(getClass());

    private final InternalPipeliteContext context;
    private final Map<String, Switch> switches = new ConcurrentHashMap<>();
    private ExecutorService transitions;
    private boolean released;

    public FlowControl(InternalPipeliteContext context) {
        this.context = context;
    }

    /** Runs {@code task}, a part of {@code flow}, or keeps it until the flow is started again. */
    public static void runUnlessStopped(Flow flow, Runnable task) {
        if (flow.isConsumerOfType(Suspendable.class)) {
            flow.getConsumerAs(Suspendable.class).gate().runOrHold(task);
        } else {
            task.run();
        }
    }

    public synchronized RunState state(Flow flow) {
        final Switch flowSwitch = switches.get(flow.getName());
        if (flowSwitch == null) {
            return RunState.RUNNING;
        }
        if (flowSwitch.stopRequested) {
            return flowSwitch.pending > 0 || gateOf(flow).running() > 0 ? RunState.STOPPING : RunState.STOPPED;
        }
        return flowSwitch.pending > 0 ? RunState.STARTING : RunState.RUNNING;
    }

    public synchronized void stop(Flow flow) {
        final Switch flowSwitch = switchOf(flow);
        if (flowSwitch.stopRequested) {
            return;
        }
        final Suspendable consumer = flow.getConsumerAs(Suspendable.class);
        flowSwitch.stopRequested = true;
        consumer.gate().close();
        submit(flowSwitch, () -> suspend(flowSwitch, consumer));
    }

    public synchronized void start(Flow flow) {
        final Switch flowSwitch = switchOf(flow);
        if (!flowSwitch.stopRequested) {
            return;
        }
        final Suspendable consumer = flow.getConsumerAs(Suspendable.class);
        flowSwitch.stopRequested = false;
        submit(flowSwitch, () -> resume(flowSwitch, consumer));
    }

    /**
     * The context is stopping. The flows that are stopped stay so: what waits in their queues is left to the durable
     * inbox, and whoever is waiting to send to them is let go.
     */
    public void release() {
        final ExecutorService running;
        synchronized (this) {
            released = true;
            running = transitions;
        }
        if (running != null) {
            running.shutdown();
            try {
                if (!running.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    sysLogger.warn("A flow is still being stopped or started after {}s", SHUTDOWN_TIMEOUT_SECONDS);
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (this) {
            switches.values().stream()
                .filter(flowSwitch -> gateOf(flowSwitch.flow).isClosed())
                .forEach(flowSwitch -> {
                    final Suspendable consumer = flowSwitch.flow.getConsumerAs(Suspendable.class);
                    consumer.gate().release();
                    consumer.openPressureGate(true);
                });
        }
    }

    private Switch switchOf(Flow flow) {
        if (released) {
            throw new IllegalStateException("The context is stopping");
        }
        return switches.computeIfAbsent(flow.getName(), name -> {
            final Switch created = new Switch();
            created.flow = flow;
            return created;
        });
    }

    private void submit(Switch flowSwitch, Runnable transition) {
        if (transitions == null) {
            transitions = Executors.newSingleThreadExecutor(new DefaultThreadFactory("control"));
        }
        flowSwitch.pending++;
        transitions.execute(() -> {
            try {
                transition.run();
            } finally {
                synchronized (this) {
                    flowSwitch.pending--;
                }
            }
        });
    }

    private void suspend(Switch flowSwitch, Suspendable consumer) {
        if (flowSwitch.sourceSuspended) {
            return;
        }
        // a source that is waiting to hand an exchange over could not be stopped: let it
        consumer.openPressureGate(true);
        // also when stopping it fails: whatever it did, a later start has to start the source again
        flowSwitch.sourceSuspended = true;
        try {
            consumer.suspendSource();
            sysLogger.info("Flow '{}' takes nothing more in", flowSwitch.flow.getName());
        } catch (RuntimeException exception) {
            sysLogger.error("The source of flow '{}' could not be stopped", flowSwitch.flow.getName(), exception);
        } finally {
            consumer.openPressureGate(false);
        }
    }

    private void resume(Switch flowSwitch, Suspendable consumer) {
        try {
            if (flowSwitch.sourceSuspended) {
                consumer.resumeSource();
                flowSwitch.sourceSuspended = false;
            }
        } catch (RuntimeException exception) {
            sysLogger.error("The source of flow '{}' could not be started: the flow stays stopped",
                flowSwitch.flow.getName(), exception);
            synchronized (this) {
                flowSwitch.stopRequested = true;
            }
            return;
        }
        final List<Runnable> held;
        synchronized (this) {
            if (flowSwitch.stopRequested) {
                return;
            }
            held = consumer.gate().open();
        }
        held.forEach(task -> context.getSourceWorkerPool().execute(() -> consumer.gate().runOrHold(task)));
        sysLogger.info("Flow '{}' is started", flowSwitch.flow.getName());
    }

    private static FlowGate gateOf(Flow flow) {
        return flow.getConsumerAs(Suspendable.class).gate();
    }

}
