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

import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

/** Issue #194: a payload as readable text, or why it is not shown. */
public class PayloadRenderingTest {

    private final PayloadRenderers subject = new PayloadRenderers();

    record Order(String id, Instant at, Optional<String> note, List<Integer> items) {
    }

    record Feed(String name, Iterator<String> entries) {
    }

    record Numbers(IntStream values) {
    }

    static final class Node {
        public Node next;
    }

    static final class Failing {
        public String getSecret() {
            throw new IllegalStateException("card 4111");
        }
    }

    @Test
    public void jsonAndXmlInAStringAreGivenAsTheyAre() {
        assertShown("application/json", "{ \"id\" : 1 }", subject.render("{ \"id\" : 1 }"));
        assertShown("application/json", "[1,2]", subject.render("[1,2]"));
        assertShown("application/xml", "<order id=\"1\"/>", subject.render("<order id=\"1\"/>"));
        Assert.assertEquals("java.lang.String", subject.render("[1,2]").javaType());
    }

    @Test
    public void otherTextIsPlainText() {
        for (String text : List.of("order-1", "{not json", "{} and more", "<not xml", "42", "",
            "<!DOCTYPE a [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><a>&e;</a>")) {
            assertShown("text/plain", text, subject.render(text));
        }
    }

    @Test
    public void bytesAreTextWhenTheyReadAsSuch_base64WhenNot() {
        assertShown("application/json", "{\"a\":\"è\"}", subject.render("{\"a\":\"è\"}".getBytes(StandardCharsets.UTF_8)));
        assertShown("text/plain", "a,b\r\n1,2", subject.render("a,b\r\n1,2".getBytes(StandardCharsets.UTF_8)));
        assertShown("application/octet-stream", "AAEC", subject.render(new byte[]{0, 1, 2}));
        assertShown("application/octet-stream", "/w==", subject.render(new byte[]{(byte) 0xff}));
    }

    @Test
    public void otherObjectsAreGivenAsJson() {
        final Order order = new Order("o-1", Instant.parse("2026-01-02T03:04:05Z"), Optional.of("fragile"), List.of(1, 2));

        final RenderedPayload rendered = subject.render(order);

        assertShown("application/json",
            "{\"id\":\"o-1\",\"at\":\"2026-01-02T03:04:05Z\",\"note\":\"fragile\",\"items\":[1,2]}", rendered);
        Assert.assertEquals(Order.class.getName(), rendered.javaType());
        assertShown("application/json", "{\"a\":1}", subject.render(Map.of("a", 1)));
        assertShown("application/json", "42", subject.render(42));
    }

    @Test
    public void noPayloadIsTheJsonNull() {
        Assert.assertEquals(new RenderedPayload(null, "application/json", "null", null), subject.render(null));
    }

    @Test
    public void aPathIsItsText() {
        assertShown("text/plain", Path.of("in", "a.csv").toString(), subject.render(Path.of("in", "a.csv")));
    }

    @Test
    public void whatCanBeReadOnlyOnceIsNotRead() throws IOException {
        final InputStream stream = new ByteArrayInputStream(new byte[]{1, 2, 3});
        final Iterator<String> iterator = List.of("a").iterator();
        final Iterator<String> nested = List.of("b").iterator();
        final IntStream numbers = IntStream.of(1, 2);

        assertNotShown("consumed", subject.render(stream));
        assertNotShown("consumed", subject.render(iterator));
        assertNotShown("consumed", subject.render(new Feed("feed", nested)));
        assertNotShown("consumed", subject.render(new Numbers(numbers)));

        Assert.assertEquals(3, stream.available());
        Assert.assertTrue(iterator.hasNext());
        Assert.assertTrue(nested.hasNext());
        Assert.assertEquals(3, numbers.sum());
    }

    @Test
    public void whatCannotBeWrittenSaysWhy_withoutQuotingThePayload() {
        final Node node = new Node();
        node.next = node;
        assertNotShown("cannot be written as JSON", subject.render(node));

        final RenderedPayload failing = subject.render(new Failing());
        assertNotShown("cannot be written as JSON", failing);
        Assert.assertFalse(failing.notShownReason().contains("4111"));
    }

    @Test
    public void whatIsTooLargeIsNotShownInPart() {
        final String large = "a".repeat((1 << 20) + 1);
        final List<String> many = new ArrayList<>();
        for (int i = 0; i < 200_000; i++) {
            many.add("item-" + i);
        }

        assertNotShown("larger than", subject.render(large));
        assertNotShown("larger than", subject.render(large.getBytes(StandardCharsets.UTF_8)));
        assertNotShown("larger than", subject.render(many));
        assertNotShown("larger than", subject.render(Map.of("text", large)));
        Assert.assertTrue(subject.render("a".repeat(1 << 20)).isShown());
    }

    @Test
    public void anAddedRendererComesFirst_andLeavesWhatItDoesNotKnow() {
        subject.add(payload -> payload instanceof Order order
            ? Optional.of(new PayloadText("application/xml", "<order id=\"" + order.id() + "\"/>"))
            : Optional.empty());

        assertShown("application/xml", "<order id=\"o-1\"/>",
            subject.render(new Order("o-1", null, Optional.empty(), List.of())));
        assertShown("text/plain", "other", subject.render("other"));
    }

    @Test
    public void whenAnAddedRendererFails_nothingElseShowsThePayload() {
        subject.add(payload -> {
            throw new IllegalStateException("card 4111");
        });

        final RenderedPayload rendered = subject.render("card 4111");

        assertNotShown(IllegalStateException.class.getName(), rendered);
        Assert.assertNull(rendered.text());
        Assert.assertFalse(rendered.notShownReason().contains("4111"));
    }

    private static void assertShown(String contentType, String text, RenderedPayload rendered) {
        Assert.assertTrue(rendered.notShownReason(), rendered.isShown());
        Assert.assertEquals(contentType, rendered.contentType());
        Assert.assertEquals(text, rendered.text());
    }

    private static void assertNotShown(String reason, RenderedPayload rendered) {
        Assert.assertFalse(rendered.text(), rendered.isShown());
        Assert.assertNull(rendered.text());
        Assert.assertNull(rendered.contentType());
        Assert.assertTrue(rendered.notShownReason(), rendered.notShownReason().contains(reason));
    }

}
