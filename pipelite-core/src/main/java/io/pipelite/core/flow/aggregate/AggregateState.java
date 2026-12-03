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

import java.io.Serializable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Where one group stands in an aggregate (issue #163): the exchanges that arrived, in arrival order, and how it was
 * closed. The key of a state is the aggregate ({@code <flow>/<node name>}) and the key of the group.
 * <p>
 * A state is {@link Status#OPEN} while it waits. When an arrival completes it, that arrival closes it as {@link
 * Status#COMPLETED} and carries the group on; when the timeout comes first, the maintenance closes it as {@link
 * Status#TIMED_OUT} and either releases the group or sends it to the dead letter queue. Either way the state stays
 * closed until the rest of the flow has handled it: if the process dies in between, the arrival that closed it,
 * replayed from the inbox, finds the closed state and releases again. Afterwards it is {@link Status#DONE}, a
 * tombstone with no contributions that lasts one more timeout, so the exchanges that arrive late (a retried element,
 * after the group was given up; a replayed one, after the release) are recognised as late instead of starting a
 * group that would never complete.
 * <p>
 * Not thread-safe by itself: an {@link AggregateRepository} changes it under a lock per key.
 */
public final class AggregateState implements Serializable {

    private static final long serialVersionUID = 1L;

    public enum Status {
        OPEN, COMPLETED, TIMED_OUT, DONE
    }

    private final String aggregateId;
    private final String flowName;
    private final String nodeName;
    private final String key;
    private final Instant createdAt;
    private final Duration timeout;
    private final Instant expiresAt;
    private final Map<String, AggregateContribution> contributions = new LinkedHashMap<>();
    private Status status = Status.OPEN;
    private String closedBy;
    private Integer expected;
    private Instant forgetAt;

    private AggregateState(String aggregateId, String flowName, String nodeName, String key, Instant createdAt, Duration timeout) {
        this.aggregateId = aggregateId;
        this.flowName = flowName;
        this.nodeName = nodeName;
        this.key = key;
        this.createdAt = createdAt;
        this.timeout = timeout;
        this.expiresAt = createdAt.plus(timeout);
    }

    /** A state that starts waiting at {@code createdAt}, to be closed by time after {@code timeout}. */
    public static AggregateState open(String aggregateId, String flowName, String nodeName, String key, Instant createdAt, Duration timeout) {
        Objects.requireNonNull(aggregateId, "aggregateId is required and cannot be null");
        Objects.requireNonNull(flowName, "flowName is required and cannot be null");
        Objects.requireNonNull(nodeName, "nodeName is required and cannot be null");
        Objects.requireNonNull(key, "key is required and cannot be null");
        Objects.requireNonNull(createdAt, "createdAt is required and cannot be null");
        Objects.requireNonNull(timeout, "timeout is required and cannot be null");
        return new AggregateState(aggregateId, flowName, nodeName, key, createdAt, timeout);
    }

    public String getAggregateId() {
        return aggregateId;
    }

    /** The flow and the node of the aggregate, to find it again when the maintenance looks after the group. */
    public String getFlowName() {
        return flowName;
    }

    public String getNodeName() {
        return nodeName;
    }

    public String getKey() {
        return key;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Duration getTimeout() {
        return timeout;
    }

    /**
     * When the maintenance has to look at the state: the end of the wait of an open or closed one, the end of the
     * tombstone of a done one.
     */
    public Instant getDueAt() {
        return status == Status.DONE && forgetAt != null ? forgetAt : expiresAt;
    }

    public Status getStatus() {
        return status;
    }

    /** The contributor whose arrival closed the state, {@code null} while it is open or when the timeout closed it. */
    public String getClosedBy() {
        return closedBy;
    }

    /** How many exchanges complete the group, once an arrival said it; {@code null} when the aggregate does not expect a number. */
    public Integer getExpected() {
        return expected;
    }

    public void setExpected(Integer expected) {
        this.expected = expected;
    }

    public boolean hasContributor(String contributorId) {
        return contributions.containsKey(contributorId);
    }

    /** The contributors that arrived, in arrival order. */
    public Set<String> contributors() {
        return new java.util.LinkedHashSet<>(contributions.keySet());
    }

    public int size() {
        return contributions.size();
    }

    /** The contributions, in arrival order. */
    public List<AggregateContribution> contributions() {
        return new ArrayList<>(contributions.values());
    }

    public void add(AggregateContribution contribution) {
        if (status != Status.OPEN) {
            throw new IllegalStateException("a " + status + " state does not take contributions");
        }
        contributions.put(contribution.getContributorId(), contribution);
    }

    /** Closes an open state on the arrival of {@code contributorId}, which carries the group on. */
    public void complete(String contributorId) {
        if (status != Status.OPEN) {
            throw new IllegalStateException("cannot go from " + status + " to " + Status.COMPLETED);
        }
        this.status = Status.COMPLETED;
        this.closedBy = contributorId;
    }

    /** Closes an open state because its time is over. */
    public void timeOut() {
        if (status != Status.OPEN) {
            throw new IllegalStateException("cannot go from " + status + " to " + Status.TIMED_OUT);
        }
        this.status = Status.TIMED_OUT;
    }

    /** The rest of the flow has handled the group: the state keeps only the fact that it was closed, until {@code forgetAt}. */
    public void markDone(Instant forgetAt) {
        this.status = Status.DONE;
        this.forgetAt = Objects.requireNonNull(forgetAt, "forgetAt is required and cannot be null");
        this.contributions.clear();
    }
}
