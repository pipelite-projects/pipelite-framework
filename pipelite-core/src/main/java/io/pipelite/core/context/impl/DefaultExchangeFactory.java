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
package io.pipelite.core.context.impl;

import io.pipelite.dsl.Headers;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.ExchangeFactory;
import io.pipelite.core.exchange.internal.HeadersImpl;
import io.pipelite.core.exchange.internal.Message;
import io.pipelite.core.exchange.internal.MessageFactory;
import io.pipelite.core.exchange.internal.PropertyScope;

import java.util.Map;
import java.util.Objects;

public class DefaultExchangeFactory implements ExchangeFactory {

    private final MessageFactory messageFactory;

    public DefaultExchangeFactory(MessageFactory messageFactory) {
        Objects.requireNonNull(messageFactory, "messageFactory is required and cannot be null");
        this.messageFactory = messageFactory;
    }

    @Override
    public String nextExchangeId() {
        return messageFactory.createMessage().getId();
    }

    @Override
    public ExchangeImpl createExchange() {
        return createExchange(null, null);
    }

    @Override
    public ExchangeImpl createExchange(Headers headers) {
        return createExchange(headers, null);
    }

    @Override
    public ExchangeImpl createExchange(Object inputPayload) {
        return createExchange(null, inputPayload);
    }

    @Override
    public ExchangeImpl createExchange(Headers headers, Object inputPayload) {
        final Message inputMessage = messageFactory.createMessage();
        inputMessage.setPayload(inputPayload);
        final ExchangeImpl exchange = new ExchangeImpl(inputMessage, headers);
        exchange.setOutput(messageFactory.createMessage());
        return exchange;
    }

    @Override
    public ExchangeImpl copyExchange(ExchangeImpl current) {

        final Message inputMessage = current.getInput();
        final Message messageCopy = messageFactory.copyMessage(inputMessage);
        final Headers headersCopy = new HeadersImpl((HeadersImpl) current.getHeaders());

        final ExchangeImpl copy = new ExchangeImpl(messageCopy, headersCopy);
        copyProperties(current, copy);
        final Message outputCopy = current.getOutput() != null
            ? messageFactory.copyMessage(current.getOutput())
            : messageFactory.createMessage();
        copy.setOutput(outputCopy);
        return copy;

    }

    @Override
    public ExchangeImpl nextExchange(ExchangeImpl current) {
        // An exchange built by hand (new Exchange(input)) has no output message yet. It used to
        // only matter for a flow with a sink; every flow's last step now also moves on to the
        // end-of-flow routing slip gate (issue #86), so it has to cope with it.
        if(current.getOutput() == null){
            current.setOutput(messageFactory.createMessage());
        }
        current.forwardIfNecessary();
        final Headers headersCopy = new HeadersImpl((HeadersImpl) current.getHeaders());
        final ExchangeImpl exchange = new ExchangeImpl(current.getOutput(), headersCopy);
        exchange.setOutput(messageFactory.createMessage());
        copyProperties(current, exchange);
        return exchange;
    }

    @Override
    public ExchangeImpl deriveExchange(ExchangeImpl parent, Object payload) {
        final Headers headersCopy = new HeadersImpl((HeadersImpl) parent.getHeaders());
        final ExchangeImpl child = createExchange(headersCopy, payload);
        parent.propertySet().forEach(property -> {
            if (PropertyScope.of(property.getKey()).inheritedWithinAnExecution()) {
                child.setProperty(property.getKey(), property.getValue());
            }
        });
        return child;
    }

    private static void copyProperties(ExchangeImpl source, ExchangeImpl destination){
        source.propertySet().forEach(property -> {
            destination.setProperty(property.getKey(), property.getValue());
        });
    }

}
