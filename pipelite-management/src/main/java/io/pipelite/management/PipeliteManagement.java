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

import io.pipelite.common.support.Preconditions;
import io.pipelite.core.context.PipeliteContext;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.context.internal.ReservedNames;
import io.pipelite.dsl.definition.FlowDefinition;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import io.pipelite.core.flow.execution.deadletter.DeadLetterFilter;
import io.pipelite.core.flow.execution.deadletter.DeadLetterResubmitter;
import io.pipelite.dsl.Exchange;

/**
 * What a management tool reads from the context of a running application. It is kept apart from {@link
 * PipeliteContext}, the interface applications use: the code of a flow has no need for it.
 */
public final class PipeliteManagement {

    private final InternalPipeliteContext context;

    private PipeliteManagement(InternalPipeliteContext context) {
        this.context = context;
    }

    /**
     * The management view of {@code context}. It can be taken before or after the context has started.
     *
     * @throws IllegalArgumentException if {@code context} is null, or is not one the framework created.
     */
    public static PipeliteManagement of(PipeliteContext context) {
        Preconditions.notNull(context, "context is required and cannot be null");
        if (!(context instanceof InternalPipeliteContext internalContext)) {
            throw new IllegalArgumentException("Unable to manage a context of type " + context.getClass().getName()
                + ": it is not a context of the framework");
        }
        return new PipeliteManagement(internalContext);
    }

    /**
     * The definitions of the flows registered in the context, in the order they were registered. The flows the
     * framework builds for itself, such as the one that runs the retries, are not among them.
     *
     * @return a read-only copy: it cannot be changed, and a flow registered later does not appear in it.
     */
    public Collection<FlowDefinition> getFlowDefinitions() {
        return context.getFlowDefinitions();
    }

    /**
     * The shape of the flow named {@code flowName}: its source, its steps, its sink and where it sends exchanges. It
     * is read from the definition, so it can be asked before or after the context has started.
     *
     * @return empty if no flow with that name is registered.
     */
    public Optional<FlowTopology> getFlowTopology(String flowName) {
        return context.getFlowDefinition(flowName)
            .map(new FlowTopologyReader(context)::read);
    }

    /**
     * What the flow named {@code flowName} is configured to do, defaults included: its source, the concurrency, the
     * settings of its steps and of its sink, the retries and what is done with a failure.
     *
     * @return empty if no flow with that name is registered.
     * @throws IllegalStateException if the context has not started yet: the settings are the ones of what runs the flow.
     */
    public Optional<FlowConfigurationDescription> describeFlow(String flowName) {
        return context.getFlowDefinition(flowName)
            .map(new FlowConfigurationReader(context)::read);
    }

    /** Whether the context is running. */
    public ContextState getContextState() {
        return ContextState.valueOf(context.getRunState().name());
    }

    /**
     * Whether the flow named {@code flowName} is running. Every flow is {@code STOPPED} while the context is.
     *
     * @throws IllegalArgumentException if there is no flow with that name
     */
    public FlowState getFlowState(String flowName) {
        Preconditions.notNull(flowName, "flowName is required and cannot be null");
        return new FlowSwitch(context).state(flowName);
    }

    /**
     * Stops one flow: it takes nothing more in, and the exchanges it is processing finish. The ones in its queue, and
     * whatever reaches it from other flows, wait for it to be started again: they are in the durable inbox, and its
     * senders are made to wait when the queue is full. So do its retries and the timeouts of its barriers and
     * aggregates. It returns without waiting: the state is {@code STOPPING} until the flow has settled. Nothing to do
     * for a flow that is stopped.
     *
     * @throws IllegalArgumentException if there is no flow with that name
     * @throws IllegalStateException    if the context is not running
     */
    public void stopFlow(String flowName) {
        Preconditions.notNull(flowName, "flowName is required and cannot be null");
        new FlowSwitch(context).stop(flowName);
    }

    /**
     * Starts a flow that was stopped, without waiting: the state is {@code STARTING} until it is running. If its source
     * cannot be started the flow stays stopped, and the failure is logged. Nothing to do for a flow that is running.
     *
     * @throws IllegalArgumentException if there is no flow with that name
     * @throws IllegalStateException    if the context is not running
     */
    public void startFlow(String flowName) {
        Preconditions.notNull(flowName, "flowName is required and cannot be null");
        new FlowSwitch(context).start(flowName);
    }

    /**
     * Whether the dead letter queue can be read: the built-in one can, a repository of the application if it implements
     * {@link io.pipelite.core.flow.execution.deadletter.BrowsableDeadLetterQueueRepository}. Where it cannot, the
     * methods on dead letters throw {@link UnsupportedOperationException}.
     */
    public boolean canReadDeadLetters() {
        return deadLetterQueue().canRead();
    }

    /**
     * The entries of the dead letter queue the filter admits, newest first, a page at a time.
     *
     * @param page which page, the first being 0
     * @param size how many entries in a page, from 1 to 1000
     */
    public Page<DeadLetterSummary> findDeadLetters(DeadLetterFilter filter, int page, int size) {
        return deadLetterQueue().find(filter, page, size);
    }

    /**
     * The entry with that id, with the headers of its exchange and the class of its payload; empty if there is none.
     * The payload itself is not rendered: see {@link #findDeadLetterPayload(String)}.
     */
    public Optional<DeadLetter> findDeadLetter(String id) {
        return deadLetterQueue().findById(id);
    }

    /**
     * The payload of the entry with that id, as readable text; empty if there is no such entry. It is rendered when
     * asked, which calls the getters of the object. An entry that cannot be read back, or a payload that cannot be
     * rendered, is given without text and with the reason.
     */
    public Optional<RenderedPayload> findDeadLetterPayload(String id) {
        return deadLetterQueue().findPayload(id);
    }

    /**
     * Takes the entry with that id out of the dead letter queue, for good.
     *
     * @return {@code false} if there is no entry with that id
     */
    public boolean removeDeadLetter(String id) {
        return deadLetterQueue().remove(id);
    }

    /**
     * Sends the exchange of the entry with that id through its flow again, from the step that failed, with the data as
     * it is stored, whatever the exchange mask hides, and the same ids. The attempts of the flow are counted again from
     * the first. The entry leaves the dead letter queue once the run is over; if the run fails, what the flow does with
     * a failure applies, and the entry stays if nothing took the exchange further.
     * <p>
     * It returns as soon as the exchange is in the queue of the flow; for a flow whose source polls, such as
     * {@code file://} or {@code time://}, the run is done by the calling thread before it returns.
     *
     * @return the id of the exchange that runs again; empty if there is no entry with that id.
     * @throws IllegalStateException if the entry cannot be resubmitted: its exchange cannot be read back, its flow or
     *                               the step is not there any more, it is already being resubmitted, or the context has
     *                               not started
     */
    public Optional<String> resubmitDeadLetter(String id) {
        Preconditions.notNull(id, "id is required and cannot be null");
        return context.getExtension(DeadLetterResubmitter.class, () -> new DeadLetterResubmitter(context)).resubmit(id);
    }

    /**
     * Gives the flow named {@code flowName} an exchange with the payload and the headers of {@code exchange}, as if its
     * source had received them, whatever the source is: nothing is written to the source system. It goes through the
     * durable inbox, gets an idempotency key, waits its turn where the flow orders, and what fails is handled as the
     * flow handles it. The exchange given is not changed: each call starts a new execution.
     * <p>
     * It returns once the flow has taken the exchange in, which waits when the queue of the flow is full. A source that
     * polls, such as {@code file://} or {@code time://}, runs it at its next poll.
     *
     * @return the ids of the exchange in the flow
     * @throws IllegalArgumentException if there is no flow with that name
     * @throws IllegalStateException    if the context has not started, or the flow is stopped
     */
    public ExchangeLineage submitExchange(String flowName, Exchange exchange) {
        Preconditions.notNull(flowName, "flowName is required and cannot be null");
        Preconditions.notNull(exchange, "exchange is required and cannot be null");
        return new ExchangeSubmitter(context).submit(flowName, exchange);
    }

    /**
     * The inbox of the flow named {@code flowName}: the exchanges its source has accepted that the flow is not done
     * with, waiting or being worked on, the oldest first. Reading it changes nothing.
     *
     * @param page which page, the first being 0
     * @param size how many entries in a page, from 1 to 1000
     * @return empty if no flow with that name is registered.
     * @throws IllegalStateException if the context has not started yet
     */
    public Optional<Inbox> findInbox(String flowName, int page, int size) {
        return inbox().find(flowName, page, size);
    }

    /**
     * The entry with that id in the inbox of the flow, with the headers of its exchange and the class of its payload;
     * empty if there is no such flow or entry, which is the case once the flow is done with it.
     *
     * @throws IllegalStateException if the context has not started yet
     */
    public Optional<InboxEntryDetail> findInboxEntry(String flowName, String entryId) {
        return inbox().findEntry(flowName, entryId);
    }

    /**
     * The payload of that entry, as readable text, rendered when asked; empty if there is no such flow or entry.
     *
     * @throws IllegalStateException if the context has not started yet
     */
    public Optional<RenderedPayload> findInboxEntryPayload(String flowName, String entryId) {
        return inbox().findPayload(flowName, entryId);
    }

    /**
     * How busy the thread pools shared by the flows are now. Today there is one, the workers of the sources with a
     * concurrency greater than one.
     */
    public List<PoolStatus> getPoolStatuses() {
        return new RuntimeStatusReader(context).pools();
    }

    /**
     * How full the queue of each flow is now, ordered by flow name. Empty before the context starts.
     */
    public List<FlowQueueStatus> getFlowQueueStatuses() {
        return new RuntimeStatusReader(context).flowQueues(getFlowDefinitions());
    }

    /**
     * Whether the endpoints of the flows work, for the sources and sinks whose adapter says it, ordered by flow name.
     * Empty before the context starts.
     */
    public List<FlowEndpointStatus> getEndpointStatuses() {
        return new RuntimeStatusReader(context).endpoints();
    }

    /**
     * Records what the flows do from now on: when a run of a flow on an exchange starts and ends, and how. Until it is
     * called nothing is recorded and it costs nothing. Asking again with the same options gives the same journal. With
     * {@link RecordingOptions#exchangeSnapshots()} the exchanges the flows work on can be read from it.
     *
     * @throws IllegalStateException if the executions are already recorded with other options
     */
    public ExecutionJournal recordExecutions(RecordingOptions options) {
        Preconditions.notNull(options, "options is required and cannot be null");
        return ExecutionJournal.of(context.getExecutionProbe(), options, masking(), renderers(),
            flowName -> !ReservedNames.RETRY_CHANNEL.equals(flowName)
                && context.getFlowDefinition(flowName).isPresent());
    }

    /**
     * Has {@code mask} hide data from what is read through any {@code PipeliteManagement} of the context, the dead
     * letter queue and the inboxes included, in place of the mask set before. It applies to what is read from now on,
     * whenever it happened. Without a mask everything is given as it is.
     */
    public void setExchangeMask(ExchangeMask mask) {
        Preconditions.notNull(mask, "mask is required and cannot be null");
        masking().set(mask);
    }

    /**
     * Has {@code renderer} make the text of the payloads it knows, before the built-in rendering and after the
     * renderers added before it. It serves every {@code PipeliteManagement} of the context.
     */
    public void addPayloadRenderer(PayloadRenderer renderer) {
        Preconditions.notNull(renderer, "renderer is required and cannot be null");
        renderers().add(renderer);
    }

    private DeadLetterQueueReader deadLetterQueue() {
        return new DeadLetterQueueReader(context, renderers(), masking());
    }

    private InboxReader inbox() {
        return new InboxReader(context, renderers(), masking());
    }

    private Masking masking() {
        return context.getExtension(Masking.class, Masking::new);
    }

    private PayloadRenderers renderers() {
        return context.getExtension(PayloadRenderers.class, PayloadRenderers::new);
    }
}
