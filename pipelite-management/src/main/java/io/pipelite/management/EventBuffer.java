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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongFunction;
import java.util.function.ToLongFunction;

/**
 * The last events, in a ring: the threads that run the flows write without waiting for each other or for who reads.
 */
final class EventBuffer<E> {

    private final AtomicReferenceArray<E> slots;
    private final ToLongFunction<E> sequenceOf;
    private final AtomicLong lastSequence = new AtomicLong();

    /** What was read: the events, and whether some that followed the sequence asked for were already overwritten. */
    record Read<E>(List<E> events, boolean missed) {
    }

    EventBuffer(int capacity, ToLongFunction<E> sequenceOf) {
        this.slots = new AtomicReferenceArray<>(capacity);
        this.sequenceOf = sequenceOf;
    }

    /** Stores the event {@code created} makes of the sequence it is given. */
    void add(LongFunction<E> created) {
        final long sequence = lastSequence.incrementAndGet();
        final E event = created.apply(sequence);
        // A writer that was held up must not take the slot back from a newer event
        slots.accumulateAndGet(slotOf(sequence), event,
            (current, candidate) -> current == null || sequenceOf.applyAsLong(current) < sequenceOf.applyAsLong(candidate)
                ? candidate : current);
    }

    long lastSequence() {
        return lastSequence.get();
    }

    Read<E> after(long sequence, int limit) {
        final long last = lastSequence.get();
        final long first = Math.max(sequence + 1, last - slots.length() + 1);
        boolean missed = first > sequence + 1;
        final List<E> events = new ArrayList<>();
        for (long next = first; next <= last && events.size() < limit; next++) {
            final E event = slots.get(slotOf(next));
            if (event == null || sequenceOf.applyAsLong(event) < next) {
                // still being written: what follows waits for it, so that nothing is skipped
                break;
            }
            if (sequenceOf.applyAsLong(event) > next) {
                missed = true;
            } else {
                events.add(event);
            }
        }
        return new Read<>(events, missed);
    }

    private int slotOf(long sequence) {
        return (int) (sequence % slots.length());
    }

}
