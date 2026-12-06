package ru.bre.storage.util;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

public final class MessagePackFixture {

    private MessagePackFixture() {
    }

    public static byte[] eventWithTags(Map<String, String> tags) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        mapHeader(out, 2);
        str(out, "event_id");
        str(out, "abc");
        str(out, "tags");
        mapHeader(out, tags.size());
        tags.forEach((key, value) -> {
            str(out, key);
            str(out, value);
        });
        return out.toByteArray();
    }

    public static void mapHeader(ByteArrayOutputStream out, int entries) {
        if (entries < 0 || entries > 15) {
            throw new IllegalArgumentException("fixmap supports 0..15 entries");
        }
        out.write(0x80 | entries);
    }

    public static void str(ByteArrayOutputStream out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 31) {
            throw new IllegalArgumentException("fixstr supports up to 31 bytes");
        }
        out.write(0xa0 | bytes.length);
        out.writeBytes(bytes);
    }

    public static void positiveFixint(ByteArrayOutputStream out, int value) {
        out.write(value & 0x7f);
    }

    public static void int8(ByteArrayOutputStream out, int value) {
        out.write(0xd0);
        out.write(value);
    }

    public static void nil(ByteArrayOutputStream out) {
        out.write(0xc0);
    }

    public static void bin8(ByteArrayOutputStream out, byte[] data) {
        out.write(0xc4);
        out.write(data.length);
        out.writeBytes(data);
    }

    public static void arrayHeader(ByteArrayOutputStream out, int entries) {
        if (entries < 0 || entries > 15) {
            throw new IllegalArgumentException("fixarray supports 0..15 entries");
        }
        out.write(0x90 | entries);
    }

    public static void array16Header(ByteArrayOutputStream out, int entries) {
        out.write(0xdc);
        out.write((entries >> 8) & 0xff);
        out.write(entries & 0xff);
    }

    public static void array32Header(ByteArrayOutputStream out, long entries) {
        out.write(0xdd);
        for (int shift = 24; shift >= 0; shift -= 8) {
            out.write((int) (entries >> shift) & 0xff);
        }
    }
}
