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

import io.pipelite.common.support.Preconditions;
import io.pipelite.core.channel.queue.QueueEndpoint;
import io.pipelite.core.config.EndpointURLPropertyResolver;
import io.pipelite.core.context.ChannelAdapterManager;
import io.pipelite.core.context.EndpointFactory;
import io.pipelite.core.context.UnsupportedSourceConcurrencyException;
import io.pipelite.core.context.internal.DestinationURLs;
import io.pipelite.core.context.internal.SourceURLs;
import io.pipelite.core.definition.TypedSourceDefinition;
import io.pipelite.dsl.definition.EndpointDefinition;
import io.pipelite.dsl.definition.SinkConfigurer;
import io.pipelite.dsl.definition.SinkDefinition;
import io.pipelite.dsl.definition.SourceConfigurer;
import io.pipelite.dsl.definition.SourceDefinition;
import io.pipelite.dsl.headers.ContinuesExecution;
import io.pipelite.dsl.headers.HeaderPropagation;
import io.pipelite.dsl.headers.PropagatesExecution;
import io.pipelite.dsl.headers.PropagatesHeaders;
import io.pipelite.expression.support.ReflectionUtils;
import io.pipelite.spi.channel.ChannelAdapter;
import io.pipelite.core.context.internal.ChannelURL;
import io.pipelite.spi.endpoint.Endpoint;
import io.pipelite.spi.endpoint.EndpointURL;
import io.pipelite.dsl.definition.SourceConcurrencyConfigurer;
import io.pipelite.core.concurrent.internal.SourceConcurrencyProperties;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.Map;
import java.util.function.Consumer;

public class DefaultEndpointFactory implements EndpointFactory {

    /** By identity: two endpoints can be equal and have declared different keys. */
    private final Map<Endpoint, io.pipelite.dsl.correlation.Correlation> idempotencyKeys =
        java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    /** By identity, for the same reason. The endpoints, of a source or of a sink, whose configurer declared which headers cross the border. */
    private final Map<Endpoint, HeaderPropagation> headerPropagations =
        java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    /** By identity: whether a source continues, and whether a sink propagates, the execution. */
    private final Map<Endpoint, Boolean> executionContinuations =
        java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    private final Map<Endpoint, Boolean> executionPropagations =
        java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    private final ChannelAdapterManager channelAdapterManager;
    private EndpointURLPropertyResolver endpointURLPropertyResolver;

    public DefaultEndpointFactory(ChannelAdapterManager channelAdapterManager, EndpointURLPropertyResolver endpointURLPropertyResolver) {
        Preconditions.notNull(channelAdapterManager, "componentManager is required and cannot be null");
        Preconditions.notNull(endpointURLPropertyResolver, "endpointURLPropertyResolver is required and cannot be null");
        this.channelAdapterManager = channelAdapterManager;
        this.endpointURLPropertyResolver = endpointURLPropertyResolver;
    }

    public void setEndpointURLPropertyResolver(EndpointURLPropertyResolver endpointURLPropertyResolver) {
        Preconditions.notNull(endpointURLPropertyResolver, "endpointURLPropertyResolver is required and cannot be null");
        this.endpointURLPropertyResolver = endpointURLPropertyResolver;
    }

    /**
     * A URL with its {@code ${...}} placeholders resolved, the way {@link #createEndpoint} resolves it
     * before it builds the endpoint.
     */
    public String resolveURL(String rawURL) {
        return endpointURLPropertyResolver.resolve(rawURL);
    }

    @Override
    public Endpoint createEndpoint(EndpointDefinition endpointDefinition) {

        if(endpointDefinition instanceof TypedSourceDefinition typedSourceDefinition){
            return createTypedSourceEndpoint(typedSourceDefinition);
        }

        final String resolvedUrl = endpointURLPropertyResolver.resolve(endpointDefinition.getUrl());
        // Every endpoint is a URL (issues #111, #112): a value with no protocol, which the DSL could
        // not see because it came from a placeholder, is rejected here.
        if (endpointDefinition instanceof SourceDefinition) {
            SourceURLs.requireProtocol(resolvedUrl);
        } else {
            DestinationURLs.requireSinkProtocol(resolvedUrl);
        }
        final ChannelURL channelURL = ChannelURL.parse(resolvedUrl);
        final ChannelAdapter channel = channelAdapterManager.resolveChannel(channelURL.getProtocol());
        rejectSourceConcurrencyParams(channel, channelURL.getProtocol(), channelURL.getEndpointURL());
        final ConfiguredSource configured = applySourceConfigurer(endpointDefinition, channel, channelURL.getEndpointURL());
        final SinkConfigurer sinkSettings = applySinkConfigurer(endpointDefinition, channel, channelURL.getEndpointURL());
        final Endpoint endpoint = channel.createEndpoint(configured.endpointURL());
        handOverTypedSettings(configured.settings(), endpoint);
        if (configured.settings() != null && configured.settings().getIdempotencyKey() != null) {
            idempotencyKeys.put(endpoint, configured.settings().getIdempotencyKey());
        }
        Object configurer = configured.settings() != null ? configured.settings() : sinkSettings;
        if (configurer == null && endpointDefinition instanceof SinkDefinition) {
            // a sink the flow did not configure: whether it has headers to propagate is in its settings all the same
            configurer = channel.newSinkConfigurer();
        }
        if (configurer instanceof PropagatesHeaders propagatesHeaders) {
            headerPropagations.put(endpoint, propagatesHeaders.headerPropagation());
        }
        if (configurer instanceof ContinuesExecution continues && endpointDefinition instanceof SourceDefinition) {
            executionContinuations.put(endpoint, continues.executionContinuation());
        }
        if (configurer instanceof PropagatesExecution propagates && endpointDefinition instanceof SinkDefinition) {
            executionPropagations.put(endpoint, propagates.executionPropagation());
        }
        return endpoint;
    }

    @Override
    public HeaderPropagation headerPropagationOf(Endpoint endpoint) {
        return headerPropagations.getOrDefault(endpoint, HeaderPropagation.none());
    }

    @Override
    public java.util.Optional<HeaderPropagation> supportedHeaderPropagationOf(Endpoint endpoint) {
        return java.util.Optional.ofNullable(headerPropagations.get(endpoint));
    }

    @Override
    public java.util.Optional<Boolean> executionContinuationOf(Endpoint endpoint) {
        return java.util.Optional.ofNullable(executionContinuations.get(endpoint));
    }

    @Override
    public java.util.Optional<Boolean> executionPropagationOf(Endpoint endpoint) {
        return java.util.Optional.ofNullable(executionPropagations.get(endpoint));
    }

    @Override
    public java.util.Optional<io.pipelite.dsl.correlation.Correlation> idempotencyKeyOf(Endpoint endpoint) {
        return java.util.Optional.ofNullable(idempotencyKeys.get(endpoint));
    }

    /** The URL of a source with what its configurer put in it, and the configurer itself, for what cannot travel in a URL. */
    private record ConfiguredSource(String endpointURL, SourceConfigurer settings) {
    }

    /**
     * What a configurer holds that is not a simple value, so cannot be written in the query string (which only
     * admits simple characters), is handed to the endpoint as it is. Today the key by which a queue source is
     * ordered, a header name or an expression.
     */
    private static void handOverTypedSettings(SourceConfigurer settings, Endpoint endpoint) {
        if (settings instanceof SourceConcurrencyConfigurer concurrencySettings
            && concurrencySettings.getOrderedBy() != null
            && endpoint instanceof QueueEndpoint queueEndpoint) {
            queueEndpoint.setOrderedBy(concurrencySettings.getOrderedBy());
        }
    }

    /**
     * Lowers a {@code fromSource(url, configurer)} callback (see {@link SourceConfigurer}'s own
     * Javadoc) into the exact same query-string shape {@code EndpointURL} already supports, so
     * every downstream reader keeps working unchanged. {@code channel} is the adapter that builds
     * the endpoint and hands out its configurer: the queue one a {@link SourceConcurrencyConfigurer},
     * the others their own.
     * <p>
     * {@code channel.newSourceConfigurer()} is fetched unconditionally, even for the plain {@code
     * fromSource(String)} overload with no callback (issue #120) - an adapter's configurer can
     * pre-seed its own protocol-specific default (e.g. {@code TimeChannelAdapter} defaulting
     * {@code durableInbox} to {@code false}, since a {@code time://} tick is always regenerable and
     * never worth the durability #70 exists for) before any user callback runs, the same way {@link
     * #rejectSourceConcurrencyParams} already calls it unconditionally just above this method's own
     * call site. A no-op for every other adapter today: {@link SourceConfigurer#toQueryParameters()}
     * only ever emits a property that was actually set, so an adapter that pre-seeds nothing returns
     * an empty map here exactly as before. An adapter with no configurer at all (the {@code null}
     * default) still resolves the endpoint unchanged when no callback was given - the "does not
     * support a SourceConfigurer" failure is only for a caller that actually tried to use one.
     */
    private static ConfiguredSource applySourceConfigurer(EndpointDefinition endpointDefinition, ChannelAdapter channel, String endpointURL) {

        if (!(endpointDefinition instanceof SourceDefinition sourceDefinition)) {
            return new ConfiguredSource(endpointURL, null);
        }
        final Consumer<SourceConfigurer> configurerCallback = sourceDefinition.getConfigurerCallback();
        final SourceConfigurer settings = channel.newSourceConfigurer();
        if (settings == null) {
            if (configurerCallback != null) {
                throw new IllegalStateException(String.format(
                    "Endpoint '%s' does not support a SourceConfigurer", endpointURL));
            }
            return new ConfiguredSource(endpointURL, null);
        }
        if (configurerCallback != null) {
            try {
                configurerCallback.accept(settings);
            } catch (ClassCastException exception) {
                throw new IllegalArgumentException(String.format(
                    "Wrong SourceConfigurer type supplied for endpoint '%s' - expected one accepting a %s",
                    endpointURL, settings.getClass().getSimpleName()), exception);
            }
        }

        return new ConfiguredSource(mergeQueryParameters(endpointURL, settings.toQueryParameters()), settings);
    }

    /**
     * Applies the {@code toSink(url, configurer)} callback to the configurer the adapter hands out for a sink, and returns it,
     * for the framework to read the capabilities it implements. {@code null} when the sink has no callback. An adapter that has
     * no configurer for a sink does not accept a callback, and a callback written for the configurer of another adapter is
     * reported, both with a clear message, the way a source is.
     */
    private static SinkConfigurer applySinkConfigurer(EndpointDefinition endpointDefinition, ChannelAdapter channel, String endpointURL) {
        if (!(endpointDefinition instanceof SinkDefinition sinkDefinition) || sinkDefinition.getConfigurerCallback() == null) {
            return null;
        }
        final SinkConfigurer settings = channel.newSinkConfigurer();
        if (settings == null) {
            throw new IllegalStateException(String.format(
                "Endpoint '%s' does not support a SinkConfigurer", endpointURL));
        }
        try {
            sinkDefinition.getConfigurerCallback().accept(settings);
        } catch (ClassCastException exception) {
            throw new IllegalArgumentException(String.format(
                "Wrong SinkConfigurer type supplied for endpoint '%s' - expected one accepting a %s",
                endpointURL, settings.getClass().getSimpleName()), exception);
        }
        return settings;
    }

    private static String mergeQueryParameters(String endpointURL, Map<String, String> extraParameters) {
        if (extraParameters.isEmpty()) {
            return endpointURL;
        }
        final StringBuilder mergedURL = new StringBuilder(endpointURL);
        mergedURL.append(endpointURL.indexOf('?') < 0 ? '?' : '&');
        boolean first = true;
        for (Map.Entry<String, String> parameter : extraParameters.entrySet()) {
            if (!first) {
                mergedURL.append('&');
            }
            mergedURL.append(parameter.getKey()).append('=').append(parameter.getValue());
            first = false;
        }
        return mergedURL.toString();
    }

    /**
     * {@code concurrency}/{@code executorType} only apply to a queue source, the one adapter whose
     * source configurer is a {@link SourceConcurrencyConfigurer} - see {@link
     * UnsupportedSourceConcurrencyException}. Deliberately does NOT call {@link
     * EndpointURL#parse(String)} (default resource pattern): some adapters (e.g. File) validate
     * their resource against a wider pattern of their own, and re-validating it here with the
     * default pattern would falsely reject otherwise-legitimate URLs. This only ever looks at the
     * raw query string, never the resource portion.
     */
    private static void rejectSourceConcurrencyParams(ChannelAdapter channel, String protocol, String endpointURL) {
        if (channel.newSourceConfigurer() instanceof SourceConcurrencyConfigurer) {
            return;
        }
        final int queryIndex = endpointURL.indexOf('?');
        if (queryIndex < 0) {
            return;
        }
        final String query = endpointURL.substring(queryIndex + 1);
        for (String pair : query.split("&")) {
            final String key = pair.split("=", 2)[0];
            if (SourceConcurrencyProperties.CONCURRENCY.equals(key) || SourceConcurrencyProperties.EXECUTOR_TYPE.equals(key)) {
                throw new UnsupportedSourceConcurrencyException(protocol, key);
            }
        }
    }

    private Endpoint createTypedSourceEndpoint(TypedSourceDefinition typedSourceDefinition){

        final Class<? extends Endpoint> endpointType = typedSourceDefinition.getEndpointType();
        try {
            final Constructor<? extends Endpoint> ctr = endpointType.getConstructor(EndpointURL.class);
            final String resolvedUrl = endpointURLPropertyResolver.resolve(typedSourceDefinition.getUrl());
            EndpointURL endpointURL = EndpointURL.parse(resolvedUrl);
            return ctr.newInstance(endpointURL);
        } catch (NoSuchMethodException | InvocationTargetException | InstantiationException | IllegalAccessException e) {
            ReflectionUtils.rethrowRuntimeException(e);
            return null;
        }
    }

}
