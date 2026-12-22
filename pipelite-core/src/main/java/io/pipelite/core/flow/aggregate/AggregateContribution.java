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
package io.pipelite.core.flow.aggregate;

import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.HeadersImpl;

import java.io.Serializable;
import java.util.Objects;
import io.pipelite.core.exchange.internal.Lineage;

/**
 * What one exchange handed to an aggregate: its headers and payload, the id of its message, and the contributor it
 * counts as (its idempotency key, the same each time the work is repeated, so an exchange replayed after a crash
 * counts once). Of the properties of the exchange only where it came from is kept: the others belong to the thread
 * that is processing it (the inbox entry, the retry dump), not to what it contributed.
 */
public final class AggregateContribution implements Serializable {

    private static final long serialVersionUID = 1L;

    private final String contributorId;
    private final String messageId;
    private final HeadersImpl headers;
    private final Object payload;
    // null in a state written before issue #194
    private final Lineage lineage;

    public AggregateContribution(String contributorId, String messageId, HeadersImpl headers, Object payload) {
        this(contributorId, messageId, headers, payload, null);
    }

    public AggregateContribution(String contributorId, String messageId, HeadersImpl headers, Object payload,
                                 Lineage lineage) {
        this.lineage = lineage;
        this.contributorId = Objects.requireNonNull(contributorId, "contributorId is required and cannot be null");
        this.messageId = messageId;
        this.headers = Objects.requireNonNull(headers, "headers is required and cannot be null");
        this.payload = payload;
    }

    static AggregateContribution of(String contributorId, ExchangeImpl exchange) {
        return new AggregateContribution(contributorId, exchange.getInput().getId(),
            new HeadersImpl((HeadersImpl) exchange.getHeaders()), exchange.getInputPayload(), Lineage.of(exchange));
    }

    public String getContributorId() {
        return contributorId;
    }

    public String getMessageId() {
        return messageId;
    }

    /** A copy: the contribution keeps its own headers. */
    public HeadersImpl getHeaders() {
        return new HeadersImpl(headers);
    }

    public Object getPayload() {
        return payload;
    }

    /** Where the exchange that contributed came from, or {@code null} if that was not kept. */
    public Lineage getLineage() {
        return lineage;
    }
}
