package ru.bre.storage.util;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Извлекает tags из события sentry-native: вложение __sentry-event — msgpack-map,
 * в которой ключ tags содержит map строка-строка. Полный msgpack-парсер не нужен,
 * поэтому читаем только нужную ветку и пропускаем остальное с жёсткими лимитами.
 * Любая ошибка или превышение лимита — пустая map: дамп всё равно сохраняется.
 */
public final class MessagePackTagsExtractor {

    static final int MAX_DEPTH = 64;
    static final int MAX_ROOT_ENTRIES = 1024;
    static final int MAX_TAGS = 256;
    static final int MAX_STRING_BYTES = 4096;

    private MessagePackTagsExtractor() {
    }

    public static Map<String, String> extractTags(byte[] data) {
        if (data == null || data.length == 0) {
            return Map.of();
        }
        try {
            return new Cursor(data).readRootTags();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static final class Cursor {

        private final byte[] data;
        private int position;

        Cursor(byte[] data) {
            this.data = data;
        }

        Map<String, String> readRootTags() {
            long entries = readMapHeader(MAX_ROOT_ENTRIES);
            Map<String, String> tags = Map.of();
            for (long i = 0; i < entries; i++) {
                String key = readString();
                if ("tags".equals(key)) {
                    tags = readTagsMap();
                } else {
                    skipValue(1);
                }
            }
            return tags;
        }

        private Map<String, String> readTagsMap() {
            long entries = readMapHeader(MAX_TAGS);
            Map<String, String> tags = new HashMap<>();
            for (long i = 0; i < entries; i++) {
                String key = readString();
                if (isStringHeader(peekByte())) {
                    tags.put(key, readString());
                } else {
                    skipValue(1);
                }
            }
            return tags;
        }

        private long readMapHeader(int maxEntries) {
            int header = readByte();
            long entries;
            if ((header & 0xf0) == 0x80) {
                entries = header & 0x0f;
            } else if (header == 0xde) {
                entries = readUnsigned(2);
            } else if (header == 0xdf) {
                entries = readUnsigned(4);
            } else {
                throw fail();
            }
            if (entries > maxEntries || entries > remainingBytes()) {
                throw fail();
            }
            return entries;
        }

        private void skipValue(int depth) {
            if (depth > MAX_DEPTH) {
                throw fail();
            }
            int header = readByte();
            if (header <= 0x7f || header >= 0xe0) {
                return;
            }
            if ((header & 0xe0) == 0xa0) {
                skip(header & 0x1f);
                return;
            }
            if ((header & 0xf0) == 0x90) {
                skipArray(depth, header & 0x0f);
                return;
            }
            if ((header & 0xf0) == 0x80) {
                skipMap(depth, header & 0x0f);
                return;
            }
            switch (header) {
                case 0xc0, 0xc2, 0xc3 -> {
                }
                case 0xc4 -> skip(readUnsigned(1));
                case 0xc5 -> skip(readUnsigned(2));
                case 0xc6 -> skip(readUnsigned(4));
                case 0xc7 -> skip(1 + readUnsigned(1));
                case 0xc8 -> skip(1 + readUnsigned(2));
                case 0xc9 -> skip(1 + readUnsigned(4));
                case 0xca -> skip(4);
                case 0xcb -> skip(8);
                case 0xcc -> skip(1);
                case 0xcd -> skip(2);
                case 0xce -> skip(4);
                case 0xcf -> skip(8);
                case 0xd0 -> skip(1);
                case 0xd1 -> skip(2);
                case 0xd2 -> skip(4);
                case 0xd3 -> skip(8);
                case 0xd4 -> skip(2);
                case 0xd5 -> skip(3);
                case 0xd6 -> skip(5);
                case 0xd7 -> skip(9);
                case 0xd8 -> skip(17);
                case 0xd9 -> skip(readUnsigned(1));
                case 0xda -> skip(readUnsigned(2));
                case 0xdb -> skip(readUnsigned(4));
                case 0xdc -> skipArray(depth, readUnsigned(2));
                case 0xdd -> skipArray(depth, readUnsigned(4));
                case 0xde -> skipMap(depth, readUnsigned(2));
                case 0xdf -> skipMap(depth, readUnsigned(4));
                default -> throw fail();
            }
        }

        private void skipArray(int depth, long count) {
            if (count < 0 || count > remainingBytes()) {
                throw fail();
            }
            for (long i = 0; i < count; i++) {
                skipValue(depth + 1);
            }
        }

        private void skipMap(int depth, long count) {
            if (count < 0 || count > remainingBytes()) {
                throw fail();
            }
            for (long i = 0; i < count; i++) {
                skipValue(depth + 1);
                skipValue(depth + 1);
            }
        }

        private String readString() {
            int header = readByte();
            long length;
            if ((header & 0xe0) == 0xa0) {
                length = header & 0x1f;
            } else if (header == 0xd9) {
                length = readUnsigned(1);
            } else if (header == 0xda) {
                length = readUnsigned(2);
            } else if (header == 0xdb) {
                length = readUnsigned(4);
            } else {
                throw fail();
            }
            if (length > MAX_STRING_BYTES || length > remainingBytes()) {
                throw fail();
            }
            String value = new String(data, position, (int) length, StandardCharsets.UTF_8);
            position += (int) length;
            return value;
        }

        private boolean isStringHeader(int header) {
            return (header & 0xe0) == 0xa0 || header == 0xd9 || header == 0xda || header == 0xdb;
        }

        private int peekByte() {
            if (position >= data.length) {
                throw fail();
            }
            return data[position] & 0xff;
        }

        private int readByte() {
            if (position >= data.length) {
                throw fail();
            }
            return data[position++] & 0xff;
        }

        private long readUnsigned(int bytes) {
            if (bytes < 1 || bytes > 4 || remainingBytes() < bytes) {
                throw fail();
            }
            long value = 0;
            for (int i = 0; i < bytes; i++) {
                value = (value << 8) | (data[position++] & 0xff);
            }
            return value;
        }

        private void skip(long count) {
            if (count < 0 || count > remainingBytes()) {
                throw fail();
            }
            position += (int) count;
        }

        private long remainingBytes() {
            return data.length - position;
        }

        private IllegalArgumentException fail() {
            return new IllegalArgumentException("Malformed msgpack event");
        }
    }
}
