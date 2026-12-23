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

/**
 * Hides what must not leave the application from what a management tool reads; it is set with
 * {@link PipeliteManagement#setExchangeMask(ExchangeMask)}. Each method says what to give in place of what it receives,
 * by default the same. It is applied when something is read, on the thread that reads, which can be more than one at
 * the same time. If a method throws, {@code ***} is given.
 */
public interface ExchangeMask {

    /**
     * The value of a header. The idempotency key comes here too, as the header {@code X-Idempotency-Key}.
     */
    default Object header(String name, Object value) {
        return value;
    }

    /**
     * The text of a payload, as it has been rendered; {@code null} not to give it at all.
     */
    default String payload(RenderedPayload payload) {
        return payload.text();
    }

    /**
     * The message of an exception, or a stack trace: they can quote the data of an exchange.
     */
    default String failureText(String text) {
        return text;
    }

}
