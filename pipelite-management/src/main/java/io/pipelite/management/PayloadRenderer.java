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

import java.util.Optional;

/**
 * Makes readable text of the payloads of a type the built-in rendering does not serve well, such as XML with JAXB or a
 * binary format. It is added with {@link PipeliteManagement#addPayloadRenderer(PayloadRenderer)}.
 * <p>
 * The payload is the one the application holds: a renderer must not change it, nor read what can be read only once.
 */
@FunctionalInterface
public interface PayloadRenderer {

    /**
     * Empty if the payload is not one of this renderer, which leaves it to the next. If it throws, the payload is not
     * shown: nothing else renders it.
     *
     * @param payload never {@code null}
     */
    Optional<PayloadText> render(Object payload);

}
