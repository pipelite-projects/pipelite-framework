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

import io.pipelite.core.context.internal.ReservedNames;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.Lineage;
import io.pipelite.core.execution.internal.ExecutionRun.Origin;
import io.pipelite.core.flow.internal.AbstractFlowNode;
import io.pipelite.core.flow.internal.FlowNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.function.Supplier;

/**
 * Where the runs of the flows of a context are reported, when someone asked for them (issue #194). Without a sink it
 * does nothing but run what it is given. The flows of the framework itself, such as the retry channel, are not
 * reported.
 */
public final class ExecutionProbe {

    private static final Logger sysLogger = LoggerFactory.getLogger(ExecutionProbe.class);

    private volatile ExecutionSink sink;

    /** The sink of this probe: the one it has, or else the one {@code created} gives. */
    public synchronized ExecutionSink install(Supplier<? extends ExecutionSink> created) {
        if (sink == null) {
            sink = created.get();
        }
        return sink;
    }

    /** Stops reporting to {@code installed}; nothing if it is not the sink of this probe. */
    public synchronized void uninstall(ExecutionSink installed) {
        if (sink == installed) {
            sink = null;
        }
    }

    public boolean isRecording() {
        return sink != null;
    }

    /** Runs {@code body}, which is the run of the flow on an {@code exchange} that enters it. */
    public void run(String flowName, ExchangeImpl exchange, int attempt, Runnable body) {
        run(flowName, exchange, attempt, Origin.SOURCE, body);
    }

    private void run(String flowName, ExchangeImpl exchange, int attempt, Origin origin, Runnable body) {
        final ExecutionSink current = sink;
        if (current == null || ReservedNames.RETRY_CHANNEL.equals(flowName)) {
            body.run();
            return;
        }
        ExecutionRun.run(current, flowName, exchange, attempt, origin, body);
    }

    /**
     * {@code target}, reported as a run of the flow each time it processes an exchange: for what resumes a flow
     * from somewhere else than its source, with an exchange that entered it in an earlier run.
     */
    public FlowNode recording(String flowName, int attempt, FlowNode target) {
        return recording(flowName, attempt, Origin.EARLIER_RUN, target);
    }

    /**
     * As {@link #recording}, for an exchange a step of the flow made and that goes on from {@code target}: what an
     * aggregate releases at its timeout.
     */
    public FlowNode recordingMade(String flowName, FlowNode target) {
        return recording(flowName, 1, Origin.STEP, target);
    }

    private FlowNode recording(String flowName, int attempt, Origin origin, FlowNode target) {
        if (sink == null) {
            return target;
        }
        final AbstractFlowNode recorded = new AbstractFlowNode() {
            @Override
            public void process(ExchangeImpl exchange) {
                ExecutionProbe.this.run(flowName, exchange, attempt, origin, () -> target.process(exchange));
            }
        };
        recorded.setFlowName(flowName);
        recorded.setProcessorName(target.getProcessorName());
        return recorded;
    }

    /** Reports an end that no run of the flow produces: the attempts of a retry are over, a wait expired. */
    public void ended(String flowName, ExchangeImpl exchange, int attempt, RunOutcome outcome, String step,
                      String exceptionType, String exceptionMessage) {
        final ExecutionSink current = sink;
        if (current != null) {
            report(current, new ExecutionRecord(Instant.now(), flowName, Lineage.of(exchange), attempt, outcome, null,
                step, exceptionType, exceptionMessage));
        }
    }

    /** Never fails the run that is reported. */
    static void report(ExecutionSink sink, ExecutionRecord record) {
        try {
            sink.record(record);
        } catch (RuntimeException failure) {
            sysLogger.warn("Unable to record what an execution of flow '{}' did", record.flowName(), failure);
        }
    }

}
