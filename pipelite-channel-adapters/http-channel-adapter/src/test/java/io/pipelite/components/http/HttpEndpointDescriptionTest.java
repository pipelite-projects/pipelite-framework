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
package io.pipelite.components.http;

import io.pipelite.components.http.config.HttpChannelConfigurer;
import io.pipelite.spi.endpoint.EndpointOption;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

public class HttpEndpointDescriptionTest {

    @Test
    public void theSourceSaysItsMethodAndTheServerItIsServedBy() {
        final HttpChannelAdapter adapter = new HttpChannelAdapter();
        adapter.configure((HttpChannelConfigurer) configuration -> configuration.setPort(9090));

        Assert.assertEquals(List.of(
            EndpointOption.of("method", "POST"),
            EndpointOption.of("host", "0.0.0.0"),
            EndpointOption.of("port", 9090),
            EndpointOption.of("maxEntitySize", 10 * 1024 * 1024)
        ), adapter.createEndpoint("orders?method=POST").describeSourceOptions());
    }

    @Test
    public void aSourceThatNamesNoMethodTakesAnyOfThem() {
        Assert.assertEquals(EndpointOption.of("method", "any"),
            new HttpChannelAdapter().createEndpoint("orders").describeSourceOptions().get(0));
    }

}
