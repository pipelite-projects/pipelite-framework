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

import io.pipelite.common.support.serialization.ByteArrayToObjectConverter;
import io.pipelite.core.consumer.internal.DurableInboxAware;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.exchange.internal.DistributedIdentityGeneratorImpl;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.Lineage;
import io.pipelite.core.flow.execution.inbox.DurableInbox;
import io.pipelite.core.flow.execution.inbox.DurableInboxProperties;
import io.pipelite.core.flow.execution.inbox.InboxEntry;
import io.pipelite.core.flow.execution.inbox.NoOpDurableInbox;
import io.pipelite.core.flow.internal.Flow;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Reads the durable inboxes of a context, and changes nothing in them. */
final class InboxReader {

    private final InternalPipeliteContext context;
    private final PayloadRenderers renderers;
    private final Masking masking;

    InboxReader(InternalPipeliteContext context, PayloadRenderers renderers, Masking masking) {
        this.context = context;
        this.renderers = renderers;
        this.masking = masking;
    }

    Optional<Inbox> find(String flowName, int page, int size) {
        if (page < 0) {
            throw new IllegalArgumentException("page cannot be negative: " + page);
        }
        if (size < 1 || size > DeadLetterQueueReader.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException(
                String.format("size must be between 1 and %d: %d", DeadLetterQueueReader.MAX_PAGE_SIZE, size));
        }
        return inboxOf(flowName).map(inbox -> {
            final List<InboxEntry> pending = inbox.pendingEntries();
            final long from = Math.min((long) page * size, pending.size());
            final List<InboxEntrySummary> items = pending
                .subList((int) from, (int) Math.min(from + size, pending.size()))
                .stream()
                .map(InboxReader::summaryOf)
                .toList();
            return new Inbox(inbox != NoOpDurableInbox.INSTANCE, new Page<>(items, page, size, pending.size()));
        });
    }

    Optional<InboxEntryDetail> findEntry(String flowName, String entryId) {
        return entry(flowName, entryId).map(this::detailOf);
    }

    Optional<RenderedPayload> findPayload(String flowName, String entryId) {
        return entry(flowName, entryId).map(entry -> {
            final ReadBack readBack = readBack(entry);
            if (readBack.exchange() == null) {
                return new RenderedPayload(null, null, null, masking.failureText(readBack.error()));
            }
            return masking.payload(renderers.render(readBack.exchange().getInputPayload()));
        });
    }

    private Optional<InboxEntry> entry(String flowName, String entryId) {
        Objects.requireNonNull(entryId, "entryId is required and cannot be null");
        return inboxOf(flowName).flatMap(inbox -> inbox.pendingEntries().stream()
            .filter(entry -> entry.getId().equals(entryId))
            .findFirst());
    }

    /**
     * The inbox of the flow, {@link NoOpDurableInbox} if it keeps none; empty if there is no such flow. A flow that keeps
     * none is not given one here: asking for it would create its files.
     */
    private Optional<DurableInbox> inboxOf(String flowName) {
        Objects.requireNonNull(flowName, "flowName is required and cannot be null");
        if (context.getFlowDefinition(flowName).isEmpty()) {
            return Optional.empty();
        }
        // before the context starts, reading would open the files ahead of the recovery
        final Flow flow = context.tryFindFlowByName(flowName)
            .orElseThrow(() -> new IllegalStateException(String.format(
                "The inbox of flow '%s' can be read once the context has started", flowName)));
        final boolean durable = flow.isConsumerOfType(DurableInboxAware.class)
            && DurableInboxProperties.isEnabled(flow.getSourceEndpoint().getProperties());
        return Optional.of(durable
            ? context.getDurableInboxProvider().forFlow(flowName)
            : NoOpDurableInbox.INSTANCE);
    }

    private static InboxEntrySummary summaryOf(InboxEntry entry) {
        return new InboxEntrySummary(entry.getId(), DistributedIdentityGeneratorImpl.timeOf(entry.getId()),
            entry.getPayload().length);
    }

    private InboxEntryDetail detailOf(InboxEntry entry) {
        final ReadBack readBack = readBack(entry);
        final ExchangeImpl exchange = readBack.exchange();
        if (exchange == null) {
            return new InboxEntryDetail(summaryOf(entry), Map.of(), null, null, null,
                masking.failureText(readBack.error()));
        }
        return new InboxEntryDetail(summaryOf(entry), masking.headers(ExchangeReading.headersOf(exchange)),
            PayloadRenderers.typeOf(exchange.getInputPayload()), masking.idempotencyKey(exchange.getIdempotencyKey()),
            ExchangeReading.lineageOf(Lineage.of(exchange)), null);
    }

    // a copy of its own: what is done with it does not touch what the flow is working on
    private static ReadBack readBack(InboxEntry entry) {
        try {
            return new ReadBack(new ByteArrayToObjectConverter().convert(entry.getPayload(), ExchangeImpl.class), null);
        } catch (RuntimeException | LinkageError failure) {
            Throwable cause = failure;
            while (cause.getCause() != null && cause.getCause() != cause) {
                cause = cause.getCause();
            }
            return new ReadBack(null, cause.toString());
        }
    }

    /** The exchange of an entry, or why it could not be read back. */
    private record ReadBack(ExchangeImpl exchange, String error) {
    }

}
