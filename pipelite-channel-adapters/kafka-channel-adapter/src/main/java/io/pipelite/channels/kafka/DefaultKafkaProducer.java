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
package io.pipelite.channels.kafka;

import io.pipelite.channels.kafka.config.KafkaChannelConfiguration;
import io.pipelite.channels.kafka.support.KafkaConstants;
import io.pipelite.common.support.Preconditions;
import io.pipelite.dsl.Exchange;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.spi.endpoint.EndpointURL;
import io.pipelite.spi.endpoint.Producer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import io.pipelite.spi.endpoint.EndpointStatus;
import io.pipelite.spi.endpoint.StatusReporting;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

public class DefaultKafkaProducer implements Producer, StatusReporting {

    private final KafkaChannelConfiguration configuration;
    private final KafkaProducer<Object,Object> kafkaProducer;

    private final String topicName;
    private volatile EndpointStatus status = EndpointStatus.unknown();

    public DefaultKafkaProducer(Endpoint endpoint, KafkaChannelConfiguration configuration) {
        this(endpoint, configuration, new KafkaProducer<>(createKafkaProperties(
            Preconditions.notNull(configuration, "configuration is required and cannot be null"))));
    }

    // Test seam: the underlying Kafka producer is handed in, so a test needs no broker.
    DefaultKafkaProducer(Endpoint endpoint, KafkaChannelConfiguration configuration, KafkaProducer<Object, Object> kafkaProducer) {
        Preconditions.notNull(configuration, "configuration is required and cannot be null");
        this.configuration = configuration;

        final EndpointURL endpointURL = endpoint.getEndpointURL();
        topicName = endpointURL.getResource();
        this.kafkaProducer = kafkaProducer;
    }

    @Override
    public void produce(Exchange exchange) {
        produce(exchange, Map.of());
    }

    /**
     * Sends the record with the headers the flow chose to hand over: the headers of a Kafka record are bytes, and these
     * are written as UTF-8 text. It returns once the record is delivered, and throws if it is not.
     */
    @Override
    public void produce(Exchange exchange, Map<String, String> headers) {

        final Object recordValue = exchange.getInputPayloadAs(Object.class);
        if(recordValue != null) {
            final Object recordKey = exchange
                .tryGetHeaderAs(KafkaConstants.KAFKA_RECORD_KEY_EXCHANGE_HEADER_NAME, Object.class)
                .orElse(null);
            final ProducerRecord<Object, Object> producerRecord = new ProducerRecord<>(topicName, null, null, recordKey, recordValue, recordHeadersOf(headers));
            final Future<RecordMetadata> sent = kafkaProducer.send(producerRecord);
            kafkaProducer.flush();
            observe(sent);

        }

    }

    @Override
    public EndpointStatus getStatus() {
        return status;
    }

    /**
     * Reads what became of a record, once flushed, and sets the status by it. A send that failed is thrown, so that it
     * is a failure of the step: with the exception of the Kafka client, as {@code send} itself throws for the failures
     * it sees at once.
     */
    private void observe(Future<RecordMetadata> sent) {
        try {
            sent.get();
            status = status.asUp();
        } catch (ExecutionException failed) {
            final Throwable cause = failed.getCause();
            // a record that is too large says nothing about the endpoint
            if (!(cause instanceof RecordTooLargeException)) {
                status = status.asDown(cause.getClass().getSimpleName() + ": " + cause.getMessage());
            }
            if (cause instanceof RuntimeException failure) {
                throw failure;
            }
            throw new KafkaException(cause);
        } catch (InterruptedException interrupted) {
            // nothing says the record was delivered; this exception keeps the thread interrupted
            throw new InterruptException(interrupted);
        }
    }

    private static List<Header> recordHeadersOf(Map<String, String> headers) {
        final List<Header> recordHeaders = new ArrayList<>(headers.size());
        headers.forEach((name, value) -> recordHeaders.add(new RecordHeader(name, value.getBytes(StandardCharsets.UTF_8))));
        return recordHeaders;
    }

    /**
     * Closes the underlying Kafka producer, which holds a connection and a sender thread. Before issue
     * #159 this was written as a context-stopped hook that nothing ever called, so the producer of a
     * flow was never closed, and neither was the one created for each exchange supplied to a
     * {@code kafka://} destination.
     */
    @Override
    public void close() {
        kafkaProducer.close();
    }

    static Map<String,Object> createKafkaProperties(KafkaChannelConfiguration configuration){
        final Map<String,Object> kafkaProperties = configuration.getProducerConfig();
        kafkaProperties.putIfAbsent(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, configuration.getBootstrapServers());
        return kafkaProperties;
    }
}
