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
package io.pipelite.core.flow.execution.deadletter;

import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

public class FileDeadLetterQueueRepositoryTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private Path directory;
    private FileDeadLetterQueueRepository subject;

    @Before
    public void setup() {
        directory = folder.getRoot().toPath().resolve("dlq");
        subject = new FileDeadLetterQueueRepository(directory);
    }

    @Test
    public void givenNothingWasEverSaved_thenTheQueueIsEmpty() {
        Assert.assertEquals(List.of(), subject.find(DeadLetterFilter.any(), 0, 10));
        Assert.assertEquals(0, subject.count(DeadLetterFilter.any()));
        Assert.assertFalse(subject.findById("1a").isPresent());
        Assert.assertFalse(subject.remove("1a"));
    }

    @Test
    public void anEntryIsReadBackAsItWasSaved() {
        final DeadLetteredExchange entry = entry("1a", "orders", "2026-01-01T10:00:00Z");
        entry.setSourceEndpointResource("orders-in");
        entry.setFailedProcessor("charge");
        entry.setExceptionType("java.lang.IllegalStateException");
        entry.setExceptionMessage("no credit");
        entry.setStackTrace("at Charge.process");
        entry.setExchangeData("c2VyaWFsaXplZA==", "base64");
        subject.save(entry);

        final DeadLetteredExchange read = subject.findById("1a").orElseThrow();

        Assert.assertEquals("orders", read.getFlowName());
        Assert.assertEquals(Instant.parse("2026-01-01T10:00:00Z"), read.getCreationTime());
        Assert.assertEquals("orders-in", read.getSourceEndpointResource());
        Assert.assertEquals("charge", read.getFailedProcessor());
        Assert.assertEquals("java.lang.IllegalStateException", read.getExceptionType());
        Assert.assertEquals("no credit", read.getExceptionMessage());
        Assert.assertEquals("at Charge.process", read.getStackTrace());
        Assert.assertEquals("c2VyaWFsaXplZA==", read.getExchangeData());
        Assert.assertEquals("base64", read.getEncoding());
    }

    @Test
    public void theEntriesComeNewestFirst_aSliceAtATime() {
        subject.save(entry("1a", "orders", "2026-01-01T10:00:00Z"));
        subject.save(entry("1c", "orders", "2026-01-03T10:00:00Z"));
        subject.save(entry("1b", "orders", "2026-01-02T10:00:00Z"));

        Assert.assertEquals(List.of("1c", "1b"), ids(subject.find(DeadLetterFilter.any(), 0, 2)));
        Assert.assertEquals(List.of("1a"), ids(subject.find(DeadLetterFilter.any(), 2, 2)));
        Assert.assertEquals(List.of(), ids(subject.find(DeadLetterFilter.any(), 4, 2)));
    }

    @Test
    public void theFilterAdmitsTheEntriesThatHaveAllItsValues() {
        final DeadLetteredExchange charge = entry("1a", "orders", "2026-01-01T10:00:00Z");
        charge.setFailedProcessor("charge");
        charge.setExceptionType("java.lang.IllegalStateException");
        final DeadLetteredExchange ship = entry("1b", "orders", "2026-01-02T10:00:00Z");
        ship.setFailedProcessor("ship");
        ship.setExceptionType("java.lang.IllegalStateException");
        subject.save(charge);
        subject.save(ship);
        subject.save(entry("1c", "invoices", "2026-01-03T10:00:00Z"));

        Assert.assertEquals(2, subject.count(DeadLetterFilter.ofFlow("orders")));
        Assert.assertEquals(List.of("1a"), ids(subject.find(
            new DeadLetterFilter("orders", "charge", "java.lang.IllegalStateException"), 0, 10)));
        Assert.assertEquals(List.of("1b", "1a"), ids(subject.find(
            new DeadLetterFilter(null, null, "java.lang.IllegalStateException"), 0, 10)));
        Assert.assertEquals(0, subject.count(new DeadLetterFilter("invoices", "charge", null)));
    }

    @Test
    public void aRemovedEntryIsGone() {
        subject.save(entry("1a", "orders", "2026-01-01T10:00:00Z"));

        Assert.assertTrue(subject.remove("1a"));

        Assert.assertFalse(subject.findById("1a").isPresent());
        Assert.assertEquals(0, subject.count(DeadLetterFilter.any()));
        Assert.assertFalse(subject.remove("1a"));
    }

    @Test
    public void anIdThatNamesAFileElsewhereIsNoId() throws IOException {
        subject.save(entry("1a", "orders", "2026-01-01T10:00:00Z"));
        final Path outside = folder.getRoot().toPath().resolve("outside.dlq");
        Files.writeString(outside, "id=outside\n", StandardCharsets.UTF_8);

        for (String id : new String[]{"../outside", "..\\outside", outside.toString().replace(".dlq", ""), "", null}) {
            Assert.assertFalse(subject.findById(id).isPresent());
            Assert.assertFalse(subject.remove(id));
        }
        Assert.assertTrue(Files.exists(outside));
    }

    @Test
    public void anEntryWithALocalTimeIsReadInTheZoneOfThisMachine() throws IOException {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("old.dlq"),
            "id=old\nflowName=orders\ncreationTime=2026-01-01T10\\:00\\:00\n", StandardCharsets.UTF_8);

        Assert.assertEquals(LocalDateTime.parse("2026-01-01T10:00:00").atZone(ZoneId.systemDefault()).toInstant(),
            subject.findById("old").orElseThrow().getCreationTime());
    }

    @Test
    public void aFileThatIsNotAnEntryIsLeftOut() throws IOException {
        subject.save(entry("1a", "orders", "2026-01-01T10:00:00Z"));
        Files.writeString(directory.resolve("broken.dlq"), "not an entry", StandardCharsets.UTF_8);

        Assert.assertEquals(List.of("1a"), ids(subject.find(DeadLetterFilter.any(), 0, 10)));
        Assert.assertEquals(1, subject.count(DeadLetterFilter.any()));
    }

    private static DeadLetteredExchange entry(String id, String flowName, String creationTime) {
        return new DeadLetteredExchange(id, flowName, Instant.parse(creationTime));
    }

    private static List<String> ids(List<DeadLetteredExchange> entries) {
        return entries.stream().map(DeadLetteredExchange::getId).toList();
    }

}
