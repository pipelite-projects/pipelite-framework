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
package io.pipelite.core.context.internal;

public class IOKeys {

    // What the framework keeps on an exchange for its own use. They are exchange properties, not headers:
    // a header belongs to the user (a processor reads, writes and removes any of them, a route tests
    // them in an expression), and none of these is for user code to read or to be able to break.
    // Issues #152 and #159: the return address and the failure information used to be headers.
    public static final String RETURN_ADDRESS_PROPERTY_NAME = "X-Return-Address";
    public static final String ROUTING_SLIP_PROPERTY_NAME = "X-Routing-Slip";

    public static final String FAILURE_EXCEPTION_TYPE_PROPERTY_NAME = "X-Failure-Exception-Type";
    public static final String FAILURE_EXCEPTION_MESSAGE_PROPERTY_NAME = "X-Failure-Exception-Message";
    public static final String FAILURE_STACK_TRACE_PROPERTY_NAME = "X-Failure-Stack-Trace";

    public static final String FLOW_EXECUTION_DUMP_ID_PROPERTY_NAME = "X-FlowExecution-Dump-Id";
    public static final String FLOW_EXECUTION_LAST_EXECUTED_FLOW_PROPERTY_NAME = "X-FlowExecution-Last-Executed-Flow";
    public static final String FLOW_EXECUTION_LAST_EXECUTED_FLOW_SOURCE_ENDPOINT_RESOURCE_PROPERTY_NAME = "X-FlowExecution-Last-Executed-Flow-Source-Endpoint-Resource";
    public static final String FLOW_EXECUTION_LAST_EXECUTED_PROCESSOR_PROPERTY_NAME = "X-FlowExecution-Last-Executed-Processor";
    public static final String FLOW_EXECUTION_ATTEMPT_NUMBER_PROPERTY_NAME = "X-FlowExecution-Attempt-Number";

    /**
     * Distinct from {@link #FLOW_EXECUTION_LAST_EXECUTED_PROCESSOR_PROPERTY_NAME}, which is
     * only ever written on success (by a post-processor) and therefore names the step
     * <em>before</em> the one that actually failed. This one is set once, at the exact catch
     * site inside {@code AbstractProcessorNode.process()}, and names the processor whose
     * {@code delegate.process(...)} call actually threw.
     */
    public static final String FLOW_EXECUTION_FAILED_PROCESSOR_PROPERTY_NAME = "X-FlowExecution-Failed-Processor";

    /**
     * Set on an {@code Exchange} by the durable-inbox write-through hook in {@code
     * EventDrivenConsumer#process}/{@code DefaultPollingConsumer#consume} (issue #70) once {@code
     * DurableInbox#enqueue} returns a non-null id — absent when durability is disabled for that
     * source ({@code NoOpDurableInbox}). Read back by the acknowledge hook in {@code
     * dispatchToNext}/{@code process} and by {@code RetryChannelExceptionHandler} at the moment a
     * failure is handed off to a retry channel, so both know which inbox entry to acknowledge.
     */
    public static final String DURABLE_INBOX_ENTRY_ID_PROPERTY_NAME = "X-DurableInbox-Entry-Id";

    /**
     * Set by {@code DefaultPipeliteContext#recoverPendingInboxEntries} on a freshly-deserialized
     * {@code Exchange} before resupplying it through the same {@code consume()}/{@code process()}
     * path a brand-new message would take, naming the ALREADY-durable entry id it must resume as
     * rather than duplicate. Deliberately a distinct property from {@link
     * #DURABLE_INBOX_ENTRY_ID_PROPERTY_NAME} above: that one is also (over)written whenever this
     * same shared {@code Exchange} instance is forwarded uncopied into a completely different
     * flow's own consumer (e.g. a plain {@code .toSink("queue://...")}), which legitimately DOES
     * need its own fresh entry in ITS OWN inbox — conflating the two would make that destination
     * silently skip its own durability instead. The write-through hook consumes this property
     * (copying its value into {@link #DURABLE_INBOX_ENTRY_ID_PROPERTY_NAME} instead of enqueueing
     * a new entry) and removes it immediately, so it can never leak into a later, unrelated
     * forward of the same Exchange to a different flow.
     */
    public static final String DURABLE_INBOX_RESUPPLIED_ENTRY_ID_PROPERTY_NAME = "X-DurableInbox-Resupplied-Entry-Id";

    /**
     * The {@code ExecutionTracker} of an execution of a flow that a barrier awaits (issue #150): what to tell the
     * barriers when the execution ends, and how it went. Set when the execution starts, only for a flow some
     * barrier awaits; it travels with the exchange (a retry carries it in its dump) and is dropped when the
     * exchange is handed to the consumer of another flow, which has an execution of its own.
     */
    public static final String EXECUTION_TRACKER_PROPERTY_NAME = "X-Barrier-Execution-Tracker";

    /**
     * The key that identifies the piece of work an exchange carries, for the {@code Processor}s to hand to the external
     * systems they call, which recognize a repetition by it (issue #40). Set once, where the work enters the
     * application, and carried by the exchange from there: through the steps, the retries, a barrier, the durable
     * inbox, and from a flow to the one it hands the exchange to. A property and not a header, so that user code cannot
     * overwrite or remove it. Read with {@code Exchange#getIdempotencyKey()}.
     */
    public static final String IDEMPOTENCY_KEY_PROPERTY_NAME = "X-Idempotency-Key";

    /** The execution an exchange belongs to: the id of the exchange it began with (issue #194). */
    public static final String EXECUTION_ID_PROPERTY_NAME = "X-Execution-Id";

    /**
     * The id of an exchange from the moment a flow takes it in, the same in every step, where the id of its message
     * changes from step to step.
     */
    public static final String EXCHANGE_ID_PROPERTY_NAME = "X-Exchange-Id";

    /** The {@link #EXCHANGE_ID_PROPERTY_NAME} of the exchange this one was made from; absent on the first one. */
    public static final String PARENT_EXCHANGE_ID_PROPERTY_NAME = "X-Parent-Exchange-Id";

    /**
     * The id of an exchange that a source began as part of an execution it was told of from outside (issue #245): its
     * parent is an exchange of the sender. It holds the id so that it says nothing of the exchanges made from that one,
     * which inherit the property and have other ids.
     */
    public static final String EXTERNALLY_CONTINUED_EXCHANGE_ID_PROPERTY_NAME = "X-Externally-Continued-Exchange-Id";

    /** The other executions an aggregate joined into this one, a list. */
    public static final String RELATED_EXECUTION_IDS_PROPERTY_NAME = "X-Related-Execution-Ids";

    /** The other exchanges an aggregate made this one from, beside its parent, a list. */
    public static final String RELATED_PARENT_EXCHANGE_IDS_PROPERTY_NAME = "X-Related-Parent-Exchange-Ids";

    /** Set on an exchange handed to a flow to go on as the exchange it already is, and removed there. */
    public static final String CONTINUED_EXCHANGE_PROPERTY_NAME = "X-Continued-Exchange";

    /** Set on the run of a resubmitted dead letter, to know if it was discarded (issue #233). */
    public static final String RESUBMISSION_PROPERTY_NAME = "X-Resubmission";

    private IOKeys(){
    }
}
