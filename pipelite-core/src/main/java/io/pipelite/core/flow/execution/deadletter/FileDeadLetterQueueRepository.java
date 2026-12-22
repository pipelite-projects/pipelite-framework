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

import io.pipelite.common.support.Preconditions;
import io.pipelite.common.support.fs.LockedFileStore;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * File-backed {@link DeadLetterQueueRepository} (issue #93): one {@code .dlq} file per entry
 * under a caller-supplied directory ({@code DefaultPipeliteContext}'s default is {@code
 * PipeliteHome.resolve("state/dlq")}), via {@link LockedFileStore} - mirrors {@code
 * FileFlowExecutionDumpRepository}'s "one file per entry" shape (not {@code
 * FileDurableInboxDeadLetterWriter}'s single-ever-appended-file shape), since individual entries
 * should be independently listable/inspectable by a future UI.
 */
public class FileDeadLetterQueueRepository implements BrowsableDeadLetterQueueRepository {

    private static final String FILE_EXTENSION = ".dlq";

    private static final String ID_KEY = "id";
    private static final String CREATION_TIME_KEY = "creationTime";
    private static final String FLOW_NAME_KEY = "flowName";
    private static final String SOURCE_ENDPOINT_RESOURCE_KEY = "sourceEndpointResource";
    private static final String FAILED_PROCESSOR_KEY = "failedProcessor";
    private static final String EXCEPTION_TYPE_KEY = "exceptionType";
    private static final String EXCEPTION_MESSAGE_KEY = "exceptionMessage";
    private static final String STACK_TRACE_KEY = "stackTrace";
    private static final String EXCHANGE_DATA_KEY = "exchangeData";
    private static final String ENCODING_KEY = "encoding";

    // what an id is made of: nothing that can name a file elsewhere
    private static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");

    private static final Comparator<DeadLetteredExchange> NEWEST_FIRST = Comparator
        .comparing(DeadLetteredExchange::getCreationTime)
        .thenComparing(DeadLetteredExchange::getId)
        .reversed();

    private final Logger sysLogger = LoggerFactory.getLogger(getClass());

    private final Path directory;
    private final LockedFileStore store;

    public FileDeadLetterQueueRepository(Path directory) {
        Preconditions.notNull(directory, "directory is required and cannot be null");
        this.directory = directory;
        this.store = new LockedFileStore(directory);
    }

    @Override
    public void save(DeadLetteredExchange entry) {
        store.writeLocked(fileName(entry.getId()), format(entry));
    }

    @Override
    public List<DeadLetteredExchange> find(DeadLetterFilter filter, int offset, int limit) {
        if (offset < 0 || limit < 0) {
            throw new IllegalArgumentException(String.format("offset and limit cannot be negative: %d, %d", offset, limit));
        }
        try (Stream<DeadLetteredExchange> entries = entries(filter)) {
            return entries.sorted(NEWEST_FIRST).skip(offset).limit(limit).toList();
        }
    }

    @Override
    public long count(DeadLetterFilter filter) {
        try (Stream<DeadLetteredExchange> entries = entries(filter)) {
            return entries.count();
        }
    }

    @Override
    public Optional<DeadLetteredExchange> findById(String id) {
        return isId(id) ? read(directory.resolve(fileName(id))) : Optional.empty();
    }

    @Override
    public boolean remove(String id) {
        return isId(id) && Files.exists(directory.resolve(fileName(id))) && store.deleteLocked(fileName(id));
    }

    private static boolean isId(String id) {
        return id != null && ID_PATTERN.matcher(id).matches();
    }

    // Every read goes through the files: a queue of dead letters is expected to be small
    private Stream<DeadLetteredExchange> entries(DeadLetterFilter filter) {
        Preconditions.notNull(filter, "filter is required and cannot be null");
        if (!Files.isDirectory(directory)) {
            return Stream.empty();
        }
        try (Stream<Path> files = Files.list(directory)) {
            final List<Path> entryFiles = files
                .filter(file -> file.getFileName().toString().endsWith(FILE_EXTENSION))
                .toList();
            return entryFiles.stream()
                .map(this::read)
                .flatMap(Optional::stream)
                .filter(filter::matches);
        } catch (IOException exception) {
            throw new IllegalStateException(String.format("Unable to list the dead letter queue '%s'", directory), exception);
        }
    }

    // Without a lock: an entry is written aside and moved into place, so a file that is there is complete
    private Optional<DeadLetteredExchange> read(Path file) {
        try {
            final Properties properties = new Properties();
            properties.load(new StringReader(Files.readString(file, StandardCharsets.UTF_8)));
            return Optional.of(parse(properties));
        } catch (NoSuchFileException removed) {
            return Optional.empty();
        } catch (IOException | RuntimeException exception) {
            sysLogger.warn("Unable to read the dead letter queue entry '{}', it is left out", file, exception);
            return Optional.empty();
        }
    }

    private static DeadLetteredExchange parse(Properties properties) {
        final DeadLetteredExchange entry = new DeadLetteredExchange(
            Objects.requireNonNull(properties.getProperty(ID_KEY), "id is missing"),
            Objects.requireNonNull(properties.getProperty(FLOW_NAME_KEY), "flowName is missing"),
            parseTime(Objects.requireNonNull(properties.getProperty(CREATION_TIME_KEY), "creationTime is missing")));
        entry.setSourceEndpointResource(properties.getProperty(SOURCE_ENDPOINT_RESOURCE_KEY));
        entry.setFailedProcessor(properties.getProperty(FAILED_PROCESSOR_KEY));
        entry.setExceptionType(properties.getProperty(EXCEPTION_TYPE_KEY));
        entry.setExceptionMessage(properties.getProperty(EXCEPTION_MESSAGE_KEY));
        entry.setStackTrace(properties.getProperty(STACK_TRACE_KEY));
        entry.setExchangeData(properties.getProperty(EXCHANGE_DATA_KEY), properties.getProperty(ENCODING_KEY));
        return entry;
    }

    // Entries written before issue #199 have a local time, with no zone: it is the one of this machine
    private static Instant parseTime(String text) {
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException local) {
            return LocalDateTime.parse(text).atZone(ZoneId.systemDefault()).toInstant();
        }
    }

    private static String fileName(String id) {
        return id + FILE_EXTENSION;
    }

    private static String format(DeadLetteredExchange entry) {

        final Properties properties = new Properties();
        properties.setProperty(ID_KEY, entry.getId());
        properties.setProperty(CREATION_TIME_KEY, entry.getCreationTime().toString());
        properties.setProperty(FLOW_NAME_KEY, entry.getFlowName());
        putIfNotNull(properties, SOURCE_ENDPOINT_RESOURCE_KEY, entry.getSourceEndpointResource());
        putIfNotNull(properties, FAILED_PROCESSOR_KEY, entry.getFailedProcessor());
        putIfNotNull(properties, EXCEPTION_TYPE_KEY, entry.getExceptionType());
        putIfNotNull(properties, EXCEPTION_MESSAGE_KEY, entry.getExceptionMessage());
        putIfNotNull(properties, STACK_TRACE_KEY, entry.getStackTrace());
        putIfNotNull(properties, EXCHANGE_DATA_KEY, entry.getExchangeData());
        putIfNotNull(properties, ENCODING_KEY, entry.getEncoding());

        final StringWriter writer = new StringWriter();
        try {
            properties.store(writer, null);
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to format dead-lettered exchange", exception);
        }
        return writer.toString();
    }

    private static void putIfNotNull(Properties properties, String key, String value) {
        if (value != null) {
            properties.setProperty(key, value);
        }
    }

}
