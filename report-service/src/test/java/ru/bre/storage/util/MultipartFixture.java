package ru.bre.storage.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

public final class MultipartFixture {

    public record Part(String name, String filename, String contentType, byte[] data) {
    }

    private MultipartFixture() {
    }

    public static Part field(String name, String value) {
        return new Part(name, null, null, value.getBytes(StandardCharsets.UTF_8));
    }

    public static Part file(String name, String filename, byte[] data) {
        return new Part(name, filename, "application/octet-stream", data);
    }

    public static byte[] multipart(String boundary, Part... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Part part : parts) {
            out.writeBytes(("--" + boundary + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            StringBuilder headers = new StringBuilder("Content-Disposition: form-data; name=\"")
                    .append(part.name()).append('"');
            if (part.filename() != null) {
                headers.append("; filename=\"").append(part.filename()).append('"');
            }
            headers.append("\r\n");
            if (part.contentType() != null) {
                headers.append("Content-Type: ").append(part.contentType()).append("\r\n");
            }
            headers.append("\r\n");
            out.writeBytes(headers.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.writeBytes(part.data());
            out.writeBytes("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        out.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    public static byte[] gzip(byte[] data) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
                gzip.write(data);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
