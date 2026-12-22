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
import io.pipelite.common.support.Preconditions;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.spi.endpoint.EndpointURL;
import io.pipelite.spi.endpoint.Producer;
import io.pipelite.spi.source.Source;
import io.pipelite.spi.endpoint.EndpointOption;
import java.util.List;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.config.SaslConfigs;
import org.apache.kafka.common.config.SslConfigs;
import io.pipelite.spi.endpoint.PollingProperties;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public class KafkaEndpoint implements Endpoint {

    private static final List<String> SECRETS = List.of(
        SaslConfigs.SASL_JAAS_CONFIG,
        SslConfigs.SSL_KEYSTORE_PASSWORD_CONFIG,
        SslConfigs.SSL_KEY_PASSWORD_CONFIG,
        SslConfigs.SSL_TRUSTSTORE_PASSWORD_CONFIG);

    private final EndpointURL endpointURL;
    private final KafkaChannelConfiguration configuration;

    public KafkaEndpoint(EndpointURL endpointURL, KafkaChannelConfiguration configuration) {
        this.endpointURL = Preconditions.notNull(endpointURL, "endpointURL is required and cannot be null");
        this.configuration = Preconditions.notNull(configuration, "configuration is required and cannot be null");
    }

    @Override
    public EndpointURL getEndpointURL() {
        return endpointURL;
    }

    @Override
    public Source createSource() {
        return new KafkaSource(configuration, this);
    }

    @Override
    public Producer createProducer() {
        return new DefaultKafkaProducer(this, configuration);
    }

    @Override
    public List<EndpointOption> describeSourceOptions() {
        final Map<String, Object> kafkaProperties = KafkaSource.createKafkaProperties(configuration, endpointURL);
        final List<EndpointOption> options = new ArrayList<>();
        add(options, ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaProperties);
        add(options, ConsumerConfig.GROUP_ID_CONFIG, kafkaProperties);
        add(options, ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, kafkaProperties);
        options.add(EndpointOption.of(PollingProperties.PERIOD,
            getProperties().getAsLongOrDefault(PollingProperties.PERIOD, KafkaSource.DEFAULT_PERIOD)));
        options.add(EndpointOption.of(PollingProperties.TIME_UNIT,
            getProperties().getOrDefault(PollingProperties.TIME_UNIT, TimeUnit.MILLISECONDS.name())));
        addSecurity(options, kafkaProperties);
        return options;
    }

    @Override
    public List<EndpointOption> describeSinkOptions() {
        final Map<String, Object> kafkaProperties = DefaultKafkaProducer.createKafkaProperties(configuration);
        final List<EndpointOption> options = new ArrayList<>();
        add(options, ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaProperties);
        addSecurity(options, kafkaProperties);
        return options;
    }

    // The client configuration is read key by key: it can hold credentials under any name an application gives it

    private static void add(List<EndpointOption> options, String name, Map<String, Object> kafkaProperties) {
        options.add(EndpointOption.of(name, kafkaProperties.get(name)));
    }

    private static void addSecurity(List<EndpointOption> options, Map<String, Object> kafkaProperties) {
        if (kafkaProperties.containsKey(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG)) {
            add(options, CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, kafkaProperties);
        }
        SECRETS.stream()
            .filter(kafkaProperties::containsKey)
            .forEach(name -> options.add(EndpointOption.secret(name)));
    }
}
