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
package io.pipelite.core.context.internal;

import org.junit.Assert;
import org.junit.Test;

public class AddressesTest {

    @Test
    public void theParametersAreLeftOut() {
        Assert.assertEquals("queue://orders", Addresses.of("queue://orders?concurrency=4&executor=platform"));
        Assert.assertEquals("kafka://orders", Addresses.of("kafka://orders"));
    }

    @Test
    public void theUserInfoIsLeftOut() {
        Assert.assertEquals("http://host:8080/orders", Addresses.of("http://user:secret@host:8080/orders?token=abc"));
        Assert.assertEquals("http://host", Addresses.of("http://a@b:secret@host"));
    }

    @Test
    public void anAtSignAfterTheAuthorityIsNotUserInfo() {
        Assert.assertEquals("http://host/users/a@b", Addresses.of("http://host/users/a@b"));
        Assert.assertEquals("kafka://orders", Addresses.of("kafka://orders?groupId=a@b"));
    }

    @Test
    public void anExpressionIsLeftAsItIs() {
        Assert.assertEquals("#{Headers['destination']}", Addresses.of("#{Headers['destination']}"));
        Assert.assertEquals("queue://#{Headers['a'] == null ? 'x' : {'y'}}",
            Addresses.of("queue://#{Headers['a'] == null ? 'x' : {'y'}}?concurrency=2"));
    }

}
