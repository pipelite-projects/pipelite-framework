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

import io.pipelite.core.context.internal.IOKeys;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.Lineage;
import org.slf4j.MDC;

/**
 * What the framework puts in the SLF4J MDC while it processes an exchange, so that the log lines written meanwhile say
 * which execution, exchange, flow and step they belong to (issues #51 and #202). Whoever makes a thread run steps of a
 * flow does it with {@link #run}, which puts back what was there; each step then says it is the current one with
 * {@link #step}.
 */
public final class LogContext {

    public static final String EXECUTION_ID_KEY = "pipelite.executionId";
    public static final String EXCHANGE_ID_KEY = "pipelite.exchangeId";
    public static final String FLOW_NAME_KEY = "pipelite.flowName";
    public static final String STEP_NAME_KEY = "pipelite.stepName";

    private LogContext() {
    }

    /** Runs {@code body}, a run of the flow {@code flowName} on {@code exchange}, with its keys in the MDC. */
    public static void run(String flowName, ExchangeImpl exchange, Runnable body) {
        final String executionId = MDC.get(EXECUTION_ID_KEY);
        final String exchangeId = MDC.get(EXCHANGE_ID_KEY);
        final String outerFlowName = MDC.get(FLOW_NAME_KEY);
        final String stepName = MDC.get(STEP_NAME_KEY);
        step(flowName, null, exchange);
        try {
            body.run();
        } finally {
            put(EXECUTION_ID_KEY, executionId);
            put(EXCHANGE_ID_KEY, exchangeId);
            put(FLOW_NAME_KEY, outerFlowName);
            put(STEP_NAME_KEY, stepName);
        }
    }

    /** From now on the log lines are those of the step {@code stepName}, which was given {@code exchange}. */
    public static void step(String flowName, String stepName, ExchangeImpl exchange) {
        put(EXECUTION_ID_KEY, exchange.getProperty(IOKeys.EXECUTION_ID_PROPERTY_NAME, String.class));
        put(EXCHANGE_ID_KEY, Lineage.exchangeIdOf(exchange));
        put(FLOW_NAME_KEY, flowName);
        put(STEP_NAME_KEY, stepName);
    }

    // only what changes is written: from one step to the next most keys stay as they are
    private static void put(String key, String value) {
        final String current = MDC.get(key);
        if (value == null) {
            if (current != null) {
                MDC.remove(key);
            }
        } else if (!value.equals(current)) {
            MDC.put(key, value);
        }
    }

}
