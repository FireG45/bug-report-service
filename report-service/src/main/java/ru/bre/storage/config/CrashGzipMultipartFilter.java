package ru.bre.storage.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.tomcat.util.http.fileupload.FileItemIterator;
import org.apache.tomcat.util.http.fileupload.FileItemStream;
import org.apache.tomcat.util.http.fileupload.FileUpload;
import org.apache.tomcat.util.http.fileupload.UploadContext;
import org.apache.tomcat.util.http.fileupload.impl.SizeException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.multipart.support.DefaultMultipartHttpServletRequest;
import ru.bre.storage.util.TempFileMultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Crashpad шлёт multipart с Content-Encoding: gzip, поэтому Tomcat не видит части.
 * Разбираем распакованное тело до DispatcherServlet внутренним парсером Tomcat
 * (тот же, что использует сервлетный multipart) и передаём его дальше уже как
 * MultipartHttpServletRequest, чтобы не менять контроллер и сервис.
 */
@Component
@Order(3)
public class CrashGzipMultipartFilter extends OncePerRequestFilter {

    static final String CRASH_INGEST_PREFIX = "/crash-ingest/";
    static final String MINIDUMP_PART = "upload_file_minidump";
    static final int MAX_PART_COUNT = 100;
    static final int MAX_TEXT_PART_BYTES = 1024 * 1024;
    static final int MAX_PART_HEADER_BYTES = 8192;

    private final long maxDecompressedBytes;
    private final long maxPartBytes;

    public CrashGzipMultipartFilter(
            @Value("${crash-ingest.max-decompressed-bytes:33554432}") long maxDecompressedBytes,
            @Value("${crash-ingest.max-attachment-bytes:20971520}") long maxPartBytes) {
        this.maxDecompressedBytes = maxDecompressedBytes;
        this.maxPartBytes = maxPartBytes;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!"POST".equals(request.getMethod())) {
            return true;
        }
        if (!request.getRequestURI().startsWith(CRASH_INGEST_PREFIX)) {
            return true;
        }
        String contentType = request.getContentType();
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("multipart/")) {
            return true;
        }
        String contentEncoding = request.getHeader(HttpHeaders.CONTENT_ENCODING);
        return contentEncoding == null || !contentEncoding.toLowerCase(Locale.ROOT).contains("gzip");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        List<File> tempFiles = new ArrayList<>();
        MultipartHttpServletRequest multipartRequest;
        try {
            multipartRequest = parse(request, tempFiles);
        } catch (IOException e) {
            tempFiles.forEach(File::delete);
            HttpStatus status = hasSizeCause(e)
                    ? HttpStatus.PAYLOAD_TOO_LARGE
                    : HttpStatus.BAD_REQUEST;
            writeError(response, status, status == HttpStatus.PAYLOAD_TOO_LARGE
                    ? "Uploaded artifacts exceed the size limit"
                    : "Malformed gzip multipart body");
            return;
        }

        try {
            filterChain.doFilter(multipartRequest, response);
        } finally {
            tempFiles.forEach(File::delete);
        }
    }

    private MultipartHttpServletRequest parse(HttpServletRequest request, List<File> tempFiles) throws IOException {
        FileUpload upload = new FileUpload();
        upload.setHeaderEncoding(StandardCharsets.UTF_8.name());
        upload.setSizeMax(maxDecompressedBytes);
        upload.setFileSizeMax(maxPartBytes);
        upload.setPartHeaderSizeMax(MAX_PART_HEADER_BYTES);

        MultiValueMap<String, MultipartFile> files = new LinkedMultiValueMap<>();
        Map<String, List<String>> parameterLists = new LinkedHashMap<>();
        Map<String, String> parameterContentTypes = new LinkedHashMap<>();

        try (InputStream body = new GZIPInputStream(request.getInputStream())) {
            FileItemIterator iterator = upload.getItemIterator(new StreamContext(request.getContentType(), body));
            int partCount = 0;
            while (iterator.hasNext()) {
                if (++partCount > MAX_PART_COUNT) {
                    throw new IOException("Too many multipart parts");
                }
                FileItemStream item = iterator.next();
                String fieldName = item.getFieldName();
                String fileName = item.getName();
                try (InputStream partStream = item.openStream()) {
                    if (fileName != null || MINIDUMP_PART.equals(fieldName)) {
                        storeFile(item, fieldName, fileName, partStream, files, tempFiles);
                    } else {
                        parameterLists.computeIfAbsent(fieldName, key -> new ArrayList<>())
                                .add(new String(readTextPart(partStream), StandardCharsets.UTF_8));
                        parameterContentTypes.putIfAbsent(fieldName,
                                item.getContentType() == null ? "text/plain" : item.getContentType());
                    }
                }
            }
        }

        Map<String, String[]> parameters = new LinkedHashMap<>();
        parameterLists.forEach((name, values) -> parameters.put(name, values.toArray(new String[0])));
        return new DefaultMultipartHttpServletRequest(request, files, parameters, parameterContentTypes);
    }

    private void storeFile(FileItemStream item,
                           String fieldName,
                           String fileName,
                           InputStream partStream,
                           MultiValueMap<String, MultipartFile> files,
                           List<File> tempFiles) throws IOException {
        File tempFile = Files.createTempFile("crash_upload_", ".tmp").toFile();
        try {
            Files.copy(partStream, tempFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            tempFile.delete();
            throw e;
        }
        tempFiles.add(tempFile);
        files.add(fieldName, new TempFileMultipartFile(fieldName, fileName, item.getContentType(), tempFile));
    }

    private byte[] readTextPart(InputStream partStream) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while (total < MAX_TEXT_PART_BYTES) {
            int limit = Math.min(buffer.length, MAX_TEXT_PART_BYTES - total);
            read = partStream.read(buffer, 0, limit);
            if (read == -1) {
                break;
            }
            out.write(buffer, 0, read);
            total += read;
        }
        return out.toByteArray();
    }

    private boolean hasSizeCause(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof SizeException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private void writeError(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write(message);
    }

    private record StreamContext(String contentType, InputStream inputStream) implements UploadContext {

        @Override
        public String getCharacterEncoding() {
            return StandardCharsets.UTF_8.name();
        }

        @Override
        public String getContentType() {
            return contentType;
        }

        @Override
        public InputStream getInputStream() {
            return inputStream;
        }

        @Override
        public long contentLength() {
            return -1L;
        }
    }
}
