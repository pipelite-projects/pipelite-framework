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
 * A payload as a management tool gets it: readable text, never the object itself.
 *
 * @param javaType       the class of the payload, {@code null} when the payload is {@code null}
 * @param contentType    what the text is: {@code application/json}, {@code application/xml}, {@code text/plain},
 *                       {@code application/octet-stream} for binary data in base64, or what a {@link PayloadRenderer}
 *                       says; {@code null} when the payload is not shown
 * @param text           the whole payload, never a part of it; {@code null} when it is not shown
 * @param notShownReason why there is no text; {@code null} when there is
 */
public record RenderedPayload(String javaType, String contentType, String text, String notShownReason) {

    public boolean isShown() {
        return notShownReason == null;
    }

}
