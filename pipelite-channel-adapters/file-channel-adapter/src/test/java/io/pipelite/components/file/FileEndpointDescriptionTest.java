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
package io.pipelite.components.file;

import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.spi.endpoint.EndpointOption;
import org.junit.Assert;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class FileEndpointDescriptionTest {

    @Test
    public void theSourceSaysItsSettings_defaultsIncluded() {
        final Map<String, String> options = byName(endpoint("orders.log?charset=ISO-8859-1").describeSourceOptions());

        Assert.assertEquals("tail", options.get("mode"));
        Assert.assertEquals("ISO-8859-1", options.get("charset"));
        Assert.assertEquals("end", options.get("startPosition"));
        Assert.assertEquals(LineRecordMapper.class.getName(), options.get("recordMapper"));
        Assert.assertEquals("0", options.get("skipLines"));
        Assert.assertNotNull(options.get("stateDirectory"));
    }

    @Test
    public void theSinkSaysItsSettings_defaultsIncluded() {
        final Map<String, String> options = byName(endpoint("orders.log?append=true").describeSinkOptions());

        Assert.assertEquals("UTF-8", options.get("charset"));
        Assert.assertEquals("true", options.get("append"));
        Assert.assertNull(options.get("allowedWriteDirectory"));
    }

    private static Endpoint endpoint(String url) {
        return new FileChannelAdapter().createEndpoint(url);
    }

    private static Map<String, String> byName(List<EndpointOption> options) {
        final Map<String, String> values = new LinkedHashMap<>();
        options.forEach(option -> values.put(option.name(), option.value()));
        return values;
    }

}
