package com.Shreyansh.webserver.cache;

import com.Shreyansh.webserver.http.HttpResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

public class StaticFileHandler {
    private static final Logger LOGGER = Logger.getLogger(StaticFileHandler.class.getName());
    private static final String STATIC_DIRECTORY = "src/main/resources";
    private final LRUCache cache;
    private final ConcurrentHashMap<String, Object> inFlightLocks = new ConcurrentHashMap<>();

    private static final long MAX_FILE_SIZE = 52_428_800;

    public StaticFileHandler(LRUCache cache) {
        this.cache = Objects.requireNonNull(cache, "cache must not be null");
    }

    public LRUCache getCache() {
        return cache;
    }

    public LRUCache.CachedFile get(String requestPath) throws IOException {
        String cleanPath = sanitizeAndDecodePath(requestPath);

        LRUCache.CachedFile cachedFile = cache.get(cleanPath);
        if (cachedFile != null) {
            LOGGER.fine("cache hit - Served the file from cache: " + cleanPath);
            return cachedFile;
        }

        // Single-flight load per path to prevent cold-cache stampedes on large assets
        Object lock = inFlightLocks.computeIfAbsent(cleanPath, k -> new Object());
        try {
            synchronized (lock) {
                LRUCache.CachedFile rechecked = cache.get(cleanPath);
                if (rechecked != null) {
                    return rechecked;
                }
                return loadAndCache(requestPath, cleanPath);
            }
        } finally {
            inFlightLocks.remove(cleanPath, lock);
        }
    }

    private LRUCache.CachedFile loadAndCache(String requestPath, String cleanPath) throws IOException {
        String relativePath = cleanPath.startsWith("/") ? cleanPath.substring(1) : cleanPath;
        if (relativePath.isEmpty()) {
            return null;
        }

        Path root = Paths.get(STATIC_DIRECTORY).toAbsolutePath().normalize();
        Path resolvedPath = root.resolve(relativePath).normalize();

        if (!resolvedPath.startsWith(root)) {
            throw new SecurityException("Unauthorized access attempt: " + requestPath);
        }

        byte[] fileBytes = null;

        if (Files.exists(resolvedPath) && !Files.isDirectory(resolvedPath)) {
            // Protect against symlink escapes outside the static root
            Path realRoot = root.toRealPath();
            Path realPath = resolvedPath.toRealPath();
            if (!realPath.startsWith(realRoot)) {
                throw new SecurityException("Unauthorized symlink access attempt: " + requestPath);
            }

            long fileSize = Files.size(realPath);
            if (fileSize > MAX_FILE_SIZE) {
                LOGGER.warning("File too large to serve (" + fileSize + " bytes): " + cleanPath);
                return null;
            }
            LOGGER.fine("cache miss - Served the file from disk: " + cleanPath);
            fileBytes = Files.readAllBytes(realPath);
        } else {
            String normalizedRelative = relativePath.replaceAll("/{2,}", "/");
            if (!normalizedRelative.endsWith("/")) {
                try (InputStream is = getClass().getClassLoader().getResourceAsStream(normalizedRelative)) {
                    if (is != null) {
                        byte[] data = readBounded(is, MAX_FILE_SIZE);
                        if (data == null) {
                            LOGGER.warning("Classpath resource too large to serve: " + cleanPath);
                            return null;
                        }
                        LOGGER.fine("cache miss - Served the file from JAR classpath: " + cleanPath);
                        fileBytes = data;
                    }
                }
            }
        }

        if (fileBytes == null) {
            return null;
        }

        String contentType = determineContentType(cleanPath);
        byte[] gzipData = HttpResponse.tryGzip(fileBytes, contentType);
        LRUCache.CachedFile cached = new LRUCache.CachedFile(
                fileBytes, contentType, LRUCache.computeEtag(fileBytes), gzipData);
        cache.put(cleanPath, fileBytes, contentType, cached.etag, gzipData);

        return cached;
    }

    private static byte[] readBounded(InputStream is, long maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = is.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            baos.write(buffer, 0, read);
        }
        return baos.toByteArray();
    }

    private String sanitizeAndDecodePath(String rawPath) {
        int queryIndex = rawPath.indexOf('?');
        String pathOnly = queryIndex != -1 ? rawPath.substring(0, queryIndex) : rawPath;
        if (pathOnly.indexOf('\0') != -1) {
            throw new SecurityException("Null byte in path");
        }
        String decoded;
        try {
            // Preserve literal '+' characters when decoding percent-encoded path segments
            decoded = URLDecoder.decode(pathOnly.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new SecurityException("Malformed URL encoding in path: " + rawPath);
        }
        if (decoded.indexOf('\0') != -1 || decoded.indexOf('\\') != -1) {
            throw new SecurityException("Illegal character in path: " + rawPath);
        }
        // Reject explicit traversal segments
        for (String segment : decoded.split("/")) {
            if (segment.equals("..")) {
                throw new SecurityException("Unauthorized access attempt: " + rawPath);
            }
        }
        return decoded;
    }

    private String determineContentType(String path) {
        int idx = path.lastIndexOf('.');
        if (idx == -1 || idx == path.length() - 1) {
            return "application/octet-stream";
        }
        String extension = path.substring(idx + 1).toLowerCase();
        return switch (extension) {
            case "html" -> "text/html; charset=UTF-8";
            case "css" -> "text/css; charset=UTF-8";
            case "js" -> "application/javascript; charset=UTF-8";
            case "json" -> "application/json; charset=UTF-8";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "svg" -> "image/svg+xml";
            case "ico" -> "image/x-icon";
            case "woff" -> "font/woff";
            case "woff2" -> "font/woff2";
            case "ttf" -> "font/ttf";
            case "pdf" -> "application/pdf";
            case "xml" -> "application/xml; charset=UTF-8";
            case "txt" -> "text/plain; charset=UTF-8";
            default -> "application/octet-stream";
        };
    }
}
