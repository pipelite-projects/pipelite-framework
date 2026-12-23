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
import io.pipelite.common.support.serialization.BaseEncoding;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.flow.execution.deadletter.BrowsableDeadLetterQueueRepository;
import io.pipelite.core.flow.execution.deadletter.DeadLetterFilter;
import io.pipelite.core.flow.execution.deadletter.DeadLetteredExchange;
import io.pipelite.core.flow.execution.deadletter.DeadLetterQueueRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import io.pipelite.core.exchange.internal.Lineage;

/** Reads and empties the dead letter queue of a context, whatever repository holds it. */
final class DeadLetterQueueReader {

    static final int MAX_PAGE_SIZE = 1000;

    private static final Logger SYS_LOGGER = LoggerFactory.getLogger(DeadLetterQueueReader.class);

    private final InternalPipeliteContext context;
    private final PayloadRenderers renderers;

    DeadLetterQueueReader(InternalPipeliteContext context, PayloadRenderers renderers) {
        this.context = context;
        this.renderers = renderers;
    }

    boolean canRead() {
        return context.getDeadLetterQueueRepository() instanceof BrowsableDeadLetterQueueRepository;
    }

    Page<DeadLetterSummary> find(DeadLetterFilter filter, int page, int size) {
        Objects.requireNonNull(filter, "filter is required and cannot be null");
        if (page < 0) {
            throw new IllegalArgumentException("page cannot be negative: " + page);
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException(String.format("size must be between 1 and %d: %d", MAX_PAGE_SIZE, size));
        }
        final BrowsableDeadLetterQueueRepository repository = repository();
        final long offset = (long) page * size;
        final List<DeadLetterSummary> items = offset > Integer.MAX_VALUE
            ? List.of()
            : repository.find(filter, (int) offset, size).stream()
                .map(DeadLetterQueueReader::summaryOf)
                .toList();
        return new Page<>(items, page, size, repository.count(filter));
    }

    Optional<DeadLetter> findById(String id) {
        return repository().findById(id).map(this::detailOf);
    }

    Optional<RenderedPayload> findPayload(String id) {
        return repository().findById(id).map(this::payloadOf);
    }

    boolean remove(String id) {
        final boolean removed = repository().remove(id);
        if (removed) {
            SYS_LOGGER.info("Dead letter queue entry '{}' removed", id);
        }
        return removed;
    }

    private BrowsableDeadLetterQueueRepository repository() {
        final DeadLetterQueueRepository repository = context.getDeadLetterQueueRepository();
        if (repository instanceof BrowsableDeadLetterQueueRepository browsable) {
            return browsable;
        }
        throw new UnsupportedOperationException(String.format(
            "The dead letter queue cannot be read: %s does not implement %s",
            repository.getClass().getName(), BrowsableDeadLetterQueueRepository.class.getSimpleName()));
    }

    private static DeadLetterSummary summaryOf(DeadLetteredExchange entry) {
        return new DeadLetterSummary(entry.getId(), entry.getCreationTime(), entry.getFlowName(),
            entry.getSourceEndpointResource(), entry.getFailedProcessor(), entry.getExceptionType(),
            entry.getExceptionMessage());
    }

    private DeadLetter detailOf(DeadLetteredExchange entry) {
        final ReadBack readBack = readBack(entry);
        final ExchangeImpl exchange = readBack.exchange();
        if (exchange == null) {
            return unreadable(entry, readBack.error());
        }
        return new DeadLetter(summaryOf(entry), entry.getStackTrace(), headersOf(exchange),
            PayloadRenderers.typeOf(exchange.getInputPayload()), exchange.getIdempotencyKey(), lineageOf(exchange), null);
    }

    private RenderedPayload payloadOf(DeadLetteredExchange entry) {
        final ReadBack readBack = readBack(entry);
        if (readBack.exchange() == null) {
            return new RenderedPayload(null, null, null, readBack.error());
        }
        return renderers.render(readBack.exchange().getInputPayload());
    }

    private static ReadBack readBack(DeadLetteredExchange entry) {
        if (entry.getExchangeData() == null) {
            return new ReadBack(null, "The entry has no exchange data");
        }
        try {
            return new ReadBack(new ByteArrayToObjectConverter()
                .convert(BaseEncoding.base64().decode(entry.getExchangeData()), ExchangeImpl.class), null);
        } catch (RuntimeException | LinkageError failure) {
            // a class of the payload that is no more there, or has changed: the rest of the entry is still of use
            return new ReadBack(null, rootCauseOf(failure).toString());
        }
    }

    /** The exchange of an entry, or why it could not be read back. */
    private record ReadBack(ExchangeImpl exchange, String error) {
    }

    // the headers of an exchange are a map that can be changed, what is given out is not
    private static Map<String, Object> headersOf(ExchangeImpl exchange) {
        final Map<String, Object> headers = new LinkedHashMap<>();
        if (exchange.getHeaders() instanceof Map<?, ?> values) {
            values.forEach((name, value) -> headers.put(String.valueOf(name), value));
        }
        return Collections.unmodifiableMap(headers);
    }

    private static ExchangeLineage lineageOf(ExchangeImpl exchange) {
        final Lineage lineage = Lineage.of(exchange);
        return new ExchangeLineage(lineage.executionId(), lineage.exchangeId(), lineage.parentExchangeId(),
            lineage.relatedExecutionIds(), lineage.relatedParentExchangeIds());
    }

    private static DeadLetter unreadable(DeadLetteredExchange entry, String why) {
        return new DeadLetter(summaryOf(entry), entry.getStackTrace(), Map.of(), null, null, null, why);
    }

    private static Throwable rootCauseOf(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }

}
