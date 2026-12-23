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

import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class EventBufferTest {

    private static final int WRITERS = 8;
    private static final int EVENTS_EACH = 20_000;

    @Test
    public void whileManyThreadsWrite_aReaderGetsTheEventsInOrderAndIsToldOfTheOnesItMissed() throws Exception {
        final EventBuffer<ExecutionEvent> buffer = new EventBuffer<>(256, ExecutionEvent::sequence);
        final ExecutorService writers = Executors.newFixedThreadPool(WRITERS);
        final CountDownLatch start = new CountDownLatch(1);
        final List<Future<?>> written = new ArrayList<>();
        for (int writer = 0; writer < WRITERS; writer++) {
            written.add(writers.submit(() -> {
                start.await();
                for (int i = 0; i < EVENTS_EACH; i++) {
                    buffer.add(EventBufferTest::event);
                }
                return null;
            }));
        }
        start.countDown();

        final long total = (long) WRITERS * EVENTS_EACH;
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        long read = 0;
        while (read < total && System.nanoTime() < deadline) {
            final EventBuffer.Read<ExecutionEvent> next = buffer.after(read, 100);
            for (ExecutionEvent event : next.events()) {
                Assert.assertTrue("in order", event.sequence() > read);
                Assert.assertTrue("no gap without saying it", next.missed() || event.sequence() == read + 1);
                read = event.sequence();
            }
        }
        for (Future<?> writer : written) {
            writer.get(10, TimeUnit.SECONDS);
        }
        writers.shutdown();

        Assert.assertEquals(total, read);
        final EventBuffer.Read<ExecutionEvent> kept = buffer.after(0, 1000);
        Assert.assertEquals(256, kept.events().size());
        Assert.assertEquals(total - 255, kept.events().get(0).sequence());
    }

    private static ExecutionEvent event(long sequence) {
        return new ExecutionEvent(sequence, ExecutionEventType.STARTED, null, "flow", null, 1, null, null, null, null, null);
    }

}
