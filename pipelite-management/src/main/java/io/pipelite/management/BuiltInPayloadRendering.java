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

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.channels.Channel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.List;
import java.util.stream.BaseStream;

/**
 * Strings and bytes holding JSON or XML are given as they are; other text as plain text, other bytes in base64; any
 * other object as the JSON Jackson makes of it, annotations included. Nothing that can be read only once is read.
 */
final class BuiltInPayloadRendering {

    /** Beyond this a payload is not shown: a part of it would not be valid JSON or XML, and could not be masked. */
    static final int MAX_LENGTH = 1 << 20;
    static final String TOO_LARGE = "the payload is larger than " + MAX_LENGTH + " characters";
    static final String JSON = "application/json";
    private static final String XML = "application/xml";
    private static final String TEXT = "text/plain";
    private static final String BINARY = "application/octet-stream";
    private static final String READ_ONCE = "a stream or an iterator is not read: it would be consumed";

    private static final List<Class<?>> READ_ONCE_TYPES = List.of(InputStream.class, Reader.class, Iterator.class,
        Enumeration.class, BaseStream.class, Channel.class, DirectoryStream.class);

    private final ObjectMapper mapper = createMapper();

    /** Fails with {@code tooLarge} as soon as it sees that the text would be longer than {@code maxLength}. */
    PayloadText render(Object payload, int maxLength, String tooLarge) {
        if (payload instanceof CharSequence characters) {
            if (characters.length() > maxLength) {
                throw new NotShownException(tooLarge);
            }
            return text(characters.toString());
        }
        if (payload instanceof byte[] bytes) {
            if (bytes.length > maxLength) {
                throw new NotShownException(tooLarge);
            }
            return bytes(bytes);
        }
        if (READ_ONCE_TYPES.stream().anyMatch(type -> type.isInstance(payload))) {
            throw new NotShownException(READ_ONCE);
        }
        if (payload instanceof Path || payload instanceof File) {
            return new PayloadText(TEXT, payload.toString());
        }
        return json(payload, maxLength, tooLarge);
    }

    private PayloadText text(String text) {
        final String start = text.stripLeading();
        if ((start.startsWith("{") || start.startsWith("[")) && isJson(text)) {
            return new PayloadText(JSON, text);
        }
        if (start.startsWith("<") && isXml(text)) {
            return new PayloadText(XML, text);
        }
        return new PayloadText(TEXT, text);
    }

    private PayloadText bytes(byte[] bytes) {
        try {
            final String decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (decoded.chars().noneMatch(c -> Character.isISOControl(c) && c != '\t' && c != '\n' && c != '\r')) {
                return text(decoded);
            }
        } catch (CharacterCodingException notText) {
            // binary, given in base64
        }
        return new PayloadText(BINARY, Base64.getEncoder().encodeToString(bytes));
    }

    private boolean isJson(String text) {
        try {
            mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(text);
            return true;
        } catch (IOException notJson) {
            return false;
        }
    }

    // the text comes from outside: no document type, so nothing it names is fetched or expanded
    private static boolean isXml(String text) {
        try {
            final SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.newSAXParser().parse(new InputSource(new StringReader(text)), new DefaultHandler());
            return true;
        } catch (ParserConfigurationException | SAXException | IOException notXml) {
            return false;
        }
    }

    private PayloadText json(Object payload, int maxLength, String tooLarge) {
        final BoundedWriter out = new BoundedWriter(maxLength);
        try {
            mapper.writeValue(out, payload);
        } catch (IOException | RuntimeException failure) {
            if (out.full) {
                throw new NotShownException(tooLarge);
            }
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof NotShownException notShown) {
                    throw notShown;
                }
            }
            throw new NotShownException("the payload cannot be written as JSON: " + failure.getClass().getName());
        }
        return new PayloadText(JSON, out.text.toString());
    }

    private static ObjectMapper createMapper() {
        // for what is inside an object: Jackson would iterate an iterator it finds there
        final SimpleModule readOnce = new SimpleModule("read-once");
        READ_ONCE_TYPES.forEach(type -> refuse(readOnce, type));
        return JsonMapper.builder()
            .addModule(new Jdk8Module())
            .addModule(new JavaTimeModule())
            // the last one added is asked first
            .addModule(readOnce)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
            .build();
    }

    private static <T> void refuse(SimpleModule module, Class<T> type) {
        module.addSerializer(type, new JsonSerializer<T>() {
            @Override
            public void serialize(T value, JsonGenerator generator, SerializerProvider serializers) {
                throw new NotShownException(READ_ONCE);
            }
        });
    }

    /** Holds what Jackson writes, and stops it when there is too much. */
    private static final class BoundedWriter extends Writer {

        private final StringBuilder text = new StringBuilder();
        private final int maxLength;
        private boolean full;

        private BoundedWriter(int maxLength) {
            this.maxLength = maxLength;
        }

        @Override
        public void write(char[] buffer, int offset, int length) throws IOException {
            if (full || text.length() + length > maxLength) {
                full = true;
                throw new IOException("too large");
            }
            text.append(buffer, offset, length);
        }

        @Override
        public void flush() {
            // nothing to flush
        }

        @Override
        public void close() {
            // nothing to close
        }

    }

}
