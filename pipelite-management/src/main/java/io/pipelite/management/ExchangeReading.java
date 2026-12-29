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

import io.pipelite.core.exchange.internal.ExchangeImpl;
import io.pipelite.core.exchange.internal.Lineage;

import java.util.ConcurrentModificationException;
import java.util.LinkedHashMap;
import java.util.Map;

/** What is read of an exchange, wherever it is found. */
final class ExchangeReading {

    private static final int ATTEMPTS = 100;

    private ExchangeReading() {
    }

    /** A copy of the headers. The step that is running may be changing them: they are read again until it is done. */
    static Map<String, Object> headersOf(ExchangeImpl exchange) {
        for (int attempt = 1; ; attempt++) {
            try {
                final Map<String, Object> headers = new LinkedHashMap<>();
                if (exchange.getHeaders() instanceof Map<?, ?> values) {
                    for (Map.Entry<?, ?> header : values.entrySet()) {
                        headers.put(String.valueOf(header.getKey()), header.getValue());
                    }
                }
                return headers;
            } catch (ConcurrentModificationException changing) {
                if (attempt == ATTEMPTS) {
                    throw changing;
                }
                Thread.onSpinWait();
            }
        }
    }

    /** The characters of the names and the values of the headers. */
    static long lengthOf(Map<String, Object> headers) {
        long length = 0;
        for (Map.Entry<String, Object> header : headers.entrySet()) {
            length += header.getKey().length() + String.valueOf(header.getValue()).length();
        }
        return length;
    }

    static ExchangeLineage lineageOf(Lineage lineage) {
        return new ExchangeLineage(lineage.executionId(), lineage.exchangeId(), lineage.parentExchangeId(),
            lineage.relatedExecutionIds(), lineage.relatedParentExchangeIds());
    }

}
