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

import io.pipelite.channels.kafka.config.KafkaChannelConfigurer;
import io.pipelite.spi.endpoint.EndpointOption;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

public class KafkaEndpointDescriptionTest {

    @Test
    public void theSourceSaysItsSettings_defaultsIncluded() {
        Assert.assertEquals(List.of(
            EndpointOption.of("bootstrap.servers", "localhost:9092"),
            EndpointOption.of("group.id", "billing"),
            EndpointOption.of("auto.offset.reset", "earliest"),
            EndpointOption.of("period", 100),
            EndpointOption.of("timeUnit", "MILLISECONDS")
        ), new KafkaChannelAdapter().createEndpoint("orders?group.id=billing").describeSourceOptions());
    }

    @Test
    public void theSinkSaysWhichBrokersItSendsTo() {
        final KafkaChannelAdapter adapter = new KafkaChannelAdapter();
        adapter.configure((KafkaChannelConfigurer) configuration -> configuration.setBootstrapServers("broker:9092"));

        Assert.assertEquals(List.of(EndpointOption.of("bootstrap.servers", "broker:9092")),
            adapter.createEndpoint("orders").describeSinkOptions());
    }

    @Test
    public void aCredentialIsSaidToBeSet_withoutItsValue_andNothingElseOfTheClientConfigurationIsSaid() {
        final KafkaChannelAdapter adapter = new KafkaChannelAdapter();
        adapter.configure((KafkaChannelConfigurer) configuration -> {
            configuration.putConsumerConfig("security.protocol", "SASL_SSL");
            configuration.putConsumerConfig("sasl.jaas.config", "password=\"s3cret\";");
            configuration.putConsumerConfig("ssl.truststore.password", "s3cret");
            configuration.putConsumerConfig("my.plugin.token", "s3cret");
        });

        final List<EndpointOption> options = adapter.createEndpoint("orders").describeSourceOptions();

        Assert.assertTrue(options.contains(EndpointOption.of("security.protocol", "SASL_SSL")));
        Assert.assertTrue(options.contains(EndpointOption.secret("sasl.jaas.config")));
        Assert.assertTrue(options.contains(EndpointOption.secret("ssl.truststore.password")));
        Assert.assertFalse(options.toString().contains("s3cret"));
        Assert.assertFalse(options.toString().contains("my.plugin.token"));
    }

}
