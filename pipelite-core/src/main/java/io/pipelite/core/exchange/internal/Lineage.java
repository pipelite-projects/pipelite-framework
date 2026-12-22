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
package io.pipelite.core.exchange.internal;

import io.pipelite.core.context.internal.IOKeys;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Where an exchange comes from (issue #194): the execution it belongs to, its own id, and the exchange it was made
 * from. Kept in the properties of the exchange, so that it is written with it in the inbox, in the retry dumps and in
 * the dead letter queue.
 *
 * @param executionId              the execution, or {@code null} if no flow has taken the exchange
 * @param exchangeId               the id of the exchange, the same in every step of a flow
 * @param parentExchangeId         the exchange it was made from, {@code null} for the first of an execution
 * @param relatedExecutionIds      the other executions an aggregate joined into this one
 * @param relatedParentExchangeIds the other exchanges an aggregate made this one from
 */
public record Lineage(String executionId, String exchangeId, String parentExchangeId,
                      List<String> relatedExecutionIds, List<String> relatedParentExchangeIds) implements Serializable {

    public Lineage {
        relatedExecutionIds = relatedExecutionIds == null ? List.of() : List.copyOf(relatedExecutionIds);
        relatedParentExchangeIds = relatedParentExchangeIds == null ? List.of() : List.copyOf(relatedParentExchangeIds);
    }

    public static Lineage of(ExchangeImpl exchange) {
        return new Lineage(
            exchange.getProperty(IOKeys.EXECUTION_ID_PROPERTY_NAME, String.class),
            exchange.getProperty(IOKeys.EXCHANGE_ID_PROPERTY_NAME, String.class),
            exchange.getProperty(IOKeys.PARENT_EXCHANGE_ID_PROPERTY_NAME, String.class),
            listOf(exchange, IOKeys.RELATED_EXECUTION_IDS_PROPERTY_NAME),
            listOf(exchange, IOKeys.RELATED_PARENT_EXCHANGE_IDS_PROPERTY_NAME));
    }

    /** The id of the exchange: the one it has in its flow, or the one of its message before it enters one. */
    public static String exchangeIdOf(ExchangeImpl exchange) {
        final String exchangeId = exchange.getProperty(IOKeys.EXCHANGE_ID_PROPERTY_NAME, String.class);
        return exchangeId != null ? exchangeId : exchange.getInput().getId();
    }

    /** Writes this on the exchange, replacing what it said before. */
    public void applyTo(ExchangeImpl exchange) {
        put(exchange, IOKeys.EXECUTION_ID_PROPERTY_NAME, executionId);
        put(exchange, IOKeys.EXCHANGE_ID_PROPERTY_NAME, exchangeId);
        put(exchange, IOKeys.PARENT_EXCHANGE_ID_PROPERTY_NAME, parentExchangeId);
        put(exchange, IOKeys.RELATED_EXECUTION_IDS_PROPERTY_NAME,
            relatedExecutionIds.isEmpty() ? null : new ArrayList<>(relatedExecutionIds));
        put(exchange, IOKeys.RELATED_PARENT_EXCHANGE_IDS_PROPERTY_NAME,
            relatedParentExchangeIds.isEmpty() ? null : new ArrayList<>(relatedParentExchangeIds));
    }

    /**
     * Gives an exchange a flow is taking in its ids, and returns what goes on in that flow.
     * <p>
     * An exchange that no flow had begins an execution, and gets its ids where it is. One that comes from another flow
     * goes on with the same execution as a new exchange, child of the one that sent it: it has the same messages and
     * headers, and properties of its own, so that the ids it is given are not seen on the exchange that was handed
     * over, which its sender may still be working with. One that is the same exchange given to a flow again, after a
     * restart or for a retry, keeps what it had.
     *
     * @param newId gives an id, needed when the message of the exchange still has the id of the sender
     */
    public static ExchangeImpl enter(ExchangeImpl supplied, Supplier<String> newId) {
        final boolean continued = supplied.removeProperty(IOKeys.CONTINUED_EXCHANGE_PROPERTY_NAME) != null
            || supplied.getProperty(IOKeys.DURABLE_INBOX_RESUPPLIED_ENTRY_ID_PROPERTY_NAME, String.class) != null;
        final Lineage previous = of(supplied);
        final String messageId = supplied.getInput().getId();
        if (previous.exchangeId() == null) {
            new Lineage(previous.executionId() != null ? previous.executionId() : messageId, messageId,
                previous.parentExchangeId(), previous.relatedExecutionIds(), previous.relatedParentExchangeIds())
                .applyTo(supplied);
            return supplied;
        }
        if (continued) {
            return supplied;
        }
        final Map<String, Object> properties = new ConcurrentHashMap<>();
        supplied.propertySet().forEach(property -> properties.put(property.getKey(), property.getValue()));
        final ExchangeImpl taken = new ExchangeImpl(supplied.getInput(), supplied.getOutput(), supplied.getHeaders(), properties);
        previous.child(messageId.equals(previous.exchangeId()) ? newId.get() : messageId).applyTo(taken);
        return taken;
    }

    /** The lineage of an exchange made from this one, within the same execution. */
    public Lineage child(String childId) {
        return new Lineage(executionId != null ? executionId : childId, childId, exchangeId, relatedExecutionIds, List.of());
    }

    /**
     * The lineage of the exchange an aggregate releases: the execution and the parent of the first contribution, with
     * the others as related ones.
     *
     * @param contributions what each contribution came from, in their order; a {@code null} one says nothing
     */
    public static Lineage joining(List<Lineage> contributions, String releasedId) {
        final Set<String> executions = new LinkedHashSet<>();
        final Set<String> parents = new LinkedHashSet<>();
        contributions.stream().filter(Objects::nonNull).forEach(contribution -> {
            if (contribution.executionId() != null) {
                executions.add(contribution.executionId());
            }
            executions.addAll(contribution.relatedExecutionIds());
            if (contribution.exchangeId() != null) {
                parents.add(contribution.exchangeId());
            }
        });
        final List<String> allExecutions = new ArrayList<>(executions);
        final List<String> allParents = new ArrayList<>(parents);
        return new Lineage(
            allExecutions.isEmpty() ? releasedId : allExecutions.get(0),
            releasedId,
            allParents.isEmpty() ? null : allParents.get(0),
            allExecutions.isEmpty() ? List.of() : allExecutions.subList(1, allExecutions.size()),
            allParents.isEmpty() ? List.of() : allParents.subList(1, allParents.size()));
    }

    private static void put(ExchangeImpl exchange, String name, Object value) {
        if (value == null) {
            exchange.removeProperty(name);
        } else {
            exchange.setProperty(name, value);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> listOf(ExchangeImpl exchange, String name) {
        return exchange.getProperty(name, List.class);
    }

}
