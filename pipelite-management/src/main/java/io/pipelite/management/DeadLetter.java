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

import java.util.Map;

/**
 * An entry of the dead letter queue with the exchange it holds. Headers are as the flow had them, apart from what the
 * {@link ExchangeMask} hides, if one is set. The payload is not here, only its class: it is asked for on its own, with
 * {@link PipeliteManagement#findDeadLetterPayload(String)}.
 *
 * @param summary        what the list says of the entry
 * @param stackTrace     the stack trace of the failure
 * @param headers        the headers of the exchange
 * @param payloadType    the class of the payload, {@code null} when the payload is {@code null} or could not be read back
 * @param idempotencyKey the idempotency key of the exchange
 * @param lineage        where the exchange comes from, {@code null} if it could not be read back
 * @param decodingError  why the exchange could not be read back, in which case there are no headers, payload type, key or lineage;
 *                       {@code null} if it could
 */
public record DeadLetter(DeadLetterSummary summary, String stackTrace, Map<String, Object> headers, String payloadType,
                         String idempotencyKey, ExchangeLineage lineage, String decodingError) {
}
