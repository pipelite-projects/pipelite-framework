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
package io.pipelite.core.flow.route;

import io.pipelite.core.context.internal.InternalPipeliteContext;

import io.pipelite.common.support.Preconditions;
import io.pipelite.common.support.ToStringUtils;
import io.pipelite.core.context.internal.InternalPipeliteContext;
import io.pipelite.core.context.PipeliteContextAware;
import io.pipelite.core.context.internal.DeclaredDestination;
import io.pipelite.core.context.internal.DeclaresDestinations;
import io.pipelite.dsl.route.RecipientList;
import io.pipelite.core.flow.internal.AbstractFlowNode;
import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.ExchangeFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.stream.Collectors;
import io.pipelite.core.context.internal.DescribesConfiguration;
import java.util.LinkedHashMap;
import java.util.Map;
import io.pipelite.core.context.internal.Addresses;

/**
 * Package-private since #82: construct via {@link RouteNodeFactory#recipientList(RecipientList)}.
 */
class RecipientListRouterNode extends AbstractFlowNode implements PipeliteContextAware, FlowExitNode, DeclaresDestinations, DescribesConfiguration {

    private final Logger sysLogger = LoggerFactory.getLogger(getClass());

    private final RecipientList recipientList;

    private InternalPipeliteContext pipeliteContext;

    private ExchangeFactory exchangeFactory;

    RecipientListRouterNode(RecipientList recipientList) {
        Preconditions.notNull(recipientList, "recipientList is required and cannot be null");
        this.recipientList = recipientList;
    }

    /**
     * A failure while forwarding - a recipient that cannot be delivered - is handed to the flow's exception
     * handler like a failed processor step (issue #105), so {@code withRetry}, {@code withErrorChannel} and the default handler protect this
     * step too. Delivering to several recipients is not atomic: if the second delivery fails after
     * the first went through, a retry of this step sends to the first one again (at-least-once, as
     * everywhere else in the framework).
     */
    @Override
    public void process(ExchangeImpl exchange) {
        stepReached(exchange);
        try {
            forward(exchange);
        } catch (RuntimeException exception) {
            if (sysLogger.isErrorEnabled()) {
                sysLogger.error("An underlying error occurred forwarding message", exception);
            }
            handleFailure(exception, exchange);
        }
    }

    private void forward(ExchangeImpl exchange) {

        if(sysLogger.isDebugEnabled()){
            sysLogger.debug("Forwarding exchange to RecipientList {}", ToStringUtils.arrayToString(recipientList.toArray(), 5));
        }

        recipientList.forEach(endpointURL -> {
            final ExchangeImpl copy = exchangeFactory.copyExchange(exchange);
            try {
                pipeliteContext.supplyExchange(endpointURL, copy);
            } catch (RuntimeException exception) {
                throw new IllegalStateException(String.format(
                    "Unable to forward exchange to recipient '%s' due to an underlying error", endpointURL), exception);
            }
        });
    }

    @Override
    public Collection<DeclaredDestination> declaredDestinations() {
        return recipientList.stream()
            .map(recipient -> new DeclaredDestination(recipient, "toRecipientList(...)"))
            .collect(Collectors.toList());
    }

    @Override
    public void setPipeliteContext(InternalPipeliteContext pipeliteContext) {
        Preconditions.notNull(pipeliteContext, "pipeliteContext is required and cannot be null");
        this.pipeliteContext = pipeliteContext;
        this.exchangeFactory = pipeliteContext.getExchangeFactory();
    }

    @Override
    public Map<String, String> describeConfiguration() {
        final Map<String, String> configuration = new LinkedHashMap<>();
        configuration.put("destinations", recipientList.stream().map(Addresses::of).collect(Collectors.joining(", ")));
        return configuration;
    }
}
