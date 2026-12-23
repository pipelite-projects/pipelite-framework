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
 * An entry of the inbox of a flow with the exchange it holds, as it was when the flow accepted it: what the steps did to
 * it since is not there. The payload is asked for on its own, with
 * {@link PipeliteManagement#findInboxEntryPayload(String, String)}.
 *
 * @param summary        what the list says of the entry
 * @param headers        the headers of the exchange
 * @param payloadType    the class of the payload, {@code null} when the payload is {@code null} or could not be read back
 * @param idempotencyKey the idempotency key of the exchange
 * @param lineage        the ids of the exchange, the same as in its run; {@code null} if it could not be read back
 * @param decodingError  why the exchange could not be read back, in which case there are no headers, payload type, key or
 *                       lineage; {@code null} if it could
 */
public record InboxEntryDetail(InboxEntrySummary summary, Map<String, Object> headers, String payloadType,
                               String idempotencyKey, ExchangeLineage lineage, String decodingError) {
}
