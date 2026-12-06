package ru.bre.storage.util;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MessagePackTagsExtractorTest {

    @Test
    void testExtractsTagsFromEventAttachment() {
        Map<String, String> tags = MessagePackTagsExtractor.extractTags(
                MessagePackFixture.eventWithTags(Map.of("build_id", "build-1", "session_id", "session-1")));

        assertEquals("build-1", tags.get("build_id"));
        assertEquals("session-1", tags.get("session_id"));
    }

    @Test
    void testSkipsNestedValuesBeforeTags() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MessagePackFixture.mapHeader(out, 2);
        MessagePackFixture.str(out, "breadcrumbs");
        MessagePackFixture.arrayHeader(out, 3);
        MessagePackFixture.nil(out);
        MessagePackFixture.mapHeader(out, 1);
        MessagePackFixture.str(out, "answer");
        MessagePackFixture.int8(out, 42);
        MessagePackFixture.bin8(out, new byte[]{1, 2, 3});
        MessagePackFixture.str(out, "tags");
        MessagePackFixture.mapHeader(out, 2);
        MessagePackFixture.str(out, "build_id");
        MessagePackFixture.str(out, "b");
        MessagePackFixture.str(out, "session_id");
        MessagePackFixture.str(out, "s");

        Map<String, String> tags = MessagePackTagsExtractor.extractTags(out.toByteArray());

        assertEquals("b", tags.get("build_id"));
        assertEquals("s", tags.get("session_id"));
    }

    @Test
    void testSkipsNonStringTagValues() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MessagePackFixture.mapHeader(out, 1);
        MessagePackFixture.str(out, "tags");
        MessagePackFixture.mapHeader(out, 2);
        MessagePackFixture.str(out, "build_id");
        MessagePackFixture.int8(out, 7);
        MessagePackFixture.str(out, "session_id");
        MessagePackFixture.str(out, "session-1");

        Map<String, String> tags = MessagePackTagsExtractor.extractTags(out.toByteArray());

        assertFalse(tags.containsKey("build_id"));
        assertEquals("session-1", tags.get("session_id"));
    }

    @Test
    void testReturnsEmptyWhenTagsMissing() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MessagePackFixture.mapHeader(out, 1);
        MessagePackFixture.str(out, "event_id");
        MessagePackFixture.str(out, "abc");

        assertTrue(MessagePackTagsExtractor.extractTags(out.toByteArray()).isEmpty());
    }

    @Test
    void testReturnsEmptyForNonMapRoot() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MessagePackFixture.str(out, "not-an-event");

        assertTrue(MessagePackTagsExtractor.extractTags(out.toByteArray()).isEmpty());
    }

    @Test
    void testReturnsEmptyForTruncatedData() {
        byte[] data = MessagePackFixture.eventWithTags(Map.of("build_id", "build-1"));
        byte[] truncated = new byte[data.length / 2];
        System.arraycopy(data, 0, truncated, 0, truncated.length);

        assertTrue(MessagePackTagsExtractor.extractTags(truncated).isEmpty());
    }

    @Test
    void testRejectsHugeDeclaredArrayWithoutHanging() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MessagePackFixture.mapHeader(out, 2);
        MessagePackFixture.str(out, "breadcrumbs");
        MessagePackFixture.array16Header(out, 65535);
        MessagePackFixture.positiveFixint(out, 1);
        MessagePackFixture.str(out, "tags");
        MessagePackFixture.mapHeader(out, 1);
        MessagePackFixture.str(out, "build_id");
        MessagePackFixture.str(out, "b");

        assertTrue(MessagePackTagsExtractor.extractTags(out.toByteArray()).isEmpty());
    }

    @Test
    void testReturnsEmptyForGarbage() {
        assertTrue(MessagePackTagsExtractor.extractTags(new byte[]{1, 2, 3, 4, 5}).isEmpty());
    }
}
