/**
 * Copyright 2025-2026 Naftiko
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package io.ikanos.client.smithy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.core.serde.event.EventEncoder;
import software.amazon.smithy.java.core.serde.event.EventEncoderFactory;
import software.amazon.smithy.java.core.serde.event.EventStream;
import software.amazon.smithy.java.core.serde.event.Frame;
import software.amazon.smithy.java.core.serde.event.FrameEncoder;
import software.amazon.smithy.java.core.serde.event.ProtocolEventStreamWriter;
import software.amazon.smithy.java.dynamicschemas.SchemaConverter;
import software.amazon.smithy.java.dynamicschemas.StructDocument;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ShapeId;
import io.ikanos.client.smithy.SmithyConsumedAdapter.CallStreams;

/**
 * Breaking an input event stream whose queue is full and that nothing drains, as when the
 * upstream stops reading the request after its answer has arrived: smithy-java's
 * {@code closeWithError} would wait for room forever, {@link CallStreams} must not.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SmithyCallStreamsTest {

    /** A frame of one byte per event. */
    record Byte1(ByteBuffer unwrap) implements Frame<ByteBuffer> {
    }

    /** Encodes each event as one byte, with no protocol behind it. */
    static final class Bytes implements EventEncoderFactory<Byte1> {

        @Override
        public EventEncoder<Byte1> newEventEncoder() {
            return new EventEncoder<>() {
                @Override
                public Byte1 encode(SerializableStruct item) {
                    return new Byte1(ByteBuffer.wrap(new byte[] {1}));
                }

                @Override
                public Byte1 encodeFailure(Throwable exception) {
                    return new Byte1(ByteBuffer.wrap(new byte[] {0}));
                }
            };
        }

        @Override
        public FrameEncoder<Byte1> newFrameEncoder() {
            return Byte1::unwrap;
        }

        @Override
        public String contentType() {
            return "application/octet-stream";
        }
    }

    /** A started stream, and a writer thread blocked on its full queue. */
    private static Thread blockedWriter(EventStream<StructDocument> stream, AtomicInteger written)
            throws InterruptedException {
        ProtocolEventStreamWriter<StructDocument, SerializableStruct, Byte1> writer =
                ProtocolEventStreamWriter.of(stream);
        writer.setEventEncoderFactory(new Bytes());
        writer.activate();
        Thread writing = Thread.ofVirtual().start(() -> {
            try {
                for (int i = 0; i < 100; i++) {
                    writer.write(EVENT);
                    written.incrementAndGet();
                }
            } catch (RuntimeException e) {
                // Interrupted
            }
        });
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (written.get() < 16 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        Thread.sleep(200);
        assertTrue(writing.isAlive(), "the writer waits for room after 16 events");
        return writing;
    }

    /** One event of an empty structure: the encoder above ignores what it holds. */
    private static final StructDocument EVENT = event();

    private static StructDocument event() {
        Model model = Model.assembler().addUnparsedModel("event.smithy",
                "$version: \"2\"\nnamespace t\nstructure E {}\n").assemble().unwrap();
        Schema schema = new SchemaConverter(model)
                .getSchema(model.expectShape(ShapeId.from("t#E")));
        return StructDocument.of(schema, Document.of(Map.of()));
    }

    @Test
    void cancelShouldReturnAtOnceAndEndTheWriterOfAFullStream() throws Exception {
        EventStream<StructDocument> stream = EventStream.newWriter();
        Thread writing = blockedWriter(stream, new AtomicInteger());
        CallStreams streams = new CallStreams();
        streams.writer(stream);
        streams.writing(writing);

        long start = System.nanoTime();
        streams.cancel(new TimeoutException("timed out"));

        assertTrue(System.nanoTime() - start < 500_000_000L, "cancel does not wait for room");
        assertTrue(writing.join(Duration.ofSeconds(5)), "the writer thread ends");
    }

    @Test
    void overShouldReturnAtOnceAndEndTheWriterOfAFullStream() throws Exception {
        EventStream<StructDocument> stream = EventStream.newWriter();
        Thread writing = blockedWriter(stream, new AtomicInteger());
        CallStreams streams = new CallStreams();
        streams.writer(stream);
        streams.writing(writing);

        long start = System.nanoTime();
        streams.over();

        assertTrue(System.nanoTime() - start < 500_000_000L, "over does not wait for room");
        assertTrue(writing.join(Duration.ofSeconds(5)), "the writer thread ends");
    }

    @Test
    void closeWithErrorShouldBlockOnAFullStreamWhichIsWhyAbortIsNeeded() throws Exception {
        EventStream<StructDocument> stream = EventStream.newWriter();
        Thread writing = blockedWriter(stream, new AtomicInteger());
        writing.interrupt();
        writing.join(Duration.ofSeconds(5));
        Thread closing = Thread.ofVirtual().start(() -> {
            try {
                stream.closeWithError(new IllegalStateException("over"));
            } catch (RuntimeException e) {
                // Interrupted
            }
        });

        assertFalse(closing.join(Duration.ofMillis(500)), "smithy-java waits for room");
        closing.interrupt();
        assertTrue(closing.join(Duration.ofSeconds(5)));
    }
}
