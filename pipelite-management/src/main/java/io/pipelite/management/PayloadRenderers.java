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

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/** The renderers of a context: the added ones, in the order they were added, then the built-in one. */
final class PayloadRenderers {

    private final List<PayloadRenderer> added = new CopyOnWriteArrayList<>();
    private final BuiltInPayloadRendering builtIn = new BuiltInPayloadRendering();

    void add(PayloadRenderer renderer) {
        added.add(renderer);
    }

    static String typeOf(Object payload) {
        return payload == null ? null : payload.getClass().getTypeName();
    }

    RenderedPayload render(Object payload) {
        return render(payload, BuiltInPayloadRendering.MAX_LENGTH, BuiltInPayloadRendering.TOO_LARGE);
    }

    /**
     * The payload as a text of {@code maxLength} characters at most; a longer one is not shown, and {@code tooLarge}
     * says so. What the built-in rendering handles is not copied or written beyond that length.
     */
    RenderedPayload render(Object payload, int maxLength, String tooLarge) {
        final String javaType = typeOf(payload);
        if (payload == null) {
            return shown(javaType, new PayloadText(BuiltInPayloadRendering.JSON, "null"), maxLength, tooLarge);
        }
        try {
            for (PayloadRenderer renderer : added) {
                final Optional<PayloadText> rendered = renderer.render(payload);
                if (rendered.isPresent()) {
                    return shown(javaType, rendered.get(), maxLength, tooLarge);
                }
            }
            return shown(javaType, builtIn.render(payload, maxLength, tooLarge), maxLength, tooLarge);
        } catch (NotShownException notShown) {
            return notShown(javaType, notShown.getMessage());
        } catch (Exception | LinkageError | StackOverflowError failure) {
            // only the class of the failure: its message can quote the payload
            return notShown(javaType, "the payload could not be rendered: " + failure.getClass().getName());
        }
    }

    private static RenderedPayload shown(String javaType, PayloadText rendered, int maxLength, String tooLarge) {
        if (rendered.text().length() > maxLength) {
            return notShown(javaType, tooLarge);
        }
        return new RenderedPayload(javaType, rendered.contentType(), rendered.text(), null);
    }

    private static RenderedPayload notShown(String javaType, String reason) {
        return new RenderedPayload(javaType, null, null, reason);
    }

}
