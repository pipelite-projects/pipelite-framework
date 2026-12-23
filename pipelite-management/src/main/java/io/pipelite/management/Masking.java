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
package io.pipelite.management;

import io.pipelite.core.context.internal.IOKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/** The mask of a context, applied to what is read; without one, everything is given as it is. */
final class Masking {

    static final String HIDDEN = "***";
    private static final String NOT_GIVEN = "hidden by the exchange mask";

    private static final Logger sysLogger = LoggerFactory.getLogger(Masking.class);

    private volatile ExchangeMask mask;

    void set(ExchangeMask mask) {
        this.mask = mask;
    }

    boolean isSet() {
        return mask != null;
    }

    Map<String, Object> headers(Map<String, Object> headers) {
        final ExchangeMask current = mask;
        if (current == null) {
            return Collections.unmodifiableMap(headers);
        }
        final Map<String, Object> masked = new LinkedHashMap<>();
        headers.forEach((name, value) -> masked.put(name, apply(() -> current.header(name, value), HIDDEN)));
        return Collections.unmodifiableMap(masked);
    }

    String idempotencyKey(String key) {
        final ExchangeMask current = mask;
        if (current == null || key == null) {
            return key;
        }
        return apply(() -> {
            final Object masked = current.header(IOKeys.IDEMPOTENCY_KEY_PROPERTY_NAME, key);
            return masked == null ? null : masked.toString();
        }, HIDDEN);
    }

    RenderedPayload payload(RenderedPayload payload) {
        final ExchangeMask current = mask;
        if (current == null || !payload.isShown()) {
            return payload;
        }
        return apply(() -> {
            final String text = current.payload(payload);
            return text == null
                ? new RenderedPayload(payload.javaType(), null, null, NOT_GIVEN)
                : new RenderedPayload(payload.javaType(), payload.contentType(), text, null);
        }, new RenderedPayload(payload.javaType(), "text/plain", HIDDEN, null));
    }

    String failureText(String text) {
        final ExchangeMask current = mask;
        if (current == null || text == null) {
            return text;
        }
        return apply(() -> current.failureText(text), HIDDEN);
    }

    private static <T> T apply(Supplier<T> masking, T whenItFails) {
        try {
            return masking.get();
        } catch (Exception | LinkageError | StackOverflowError failure) {
            // only the class of the failure: its message can quote what was to be hidden
            sysLogger.warn("The exchange mask failed: {}", failure.getClass().getName());
            return whenItFails;
        }
    }

}
