package com.Shreyansh.webserver.cache;

import java.util.HashMap;
import java.util.Map;
import java.util.zip.CRC32;

public class LRUCache {

    private static final long DEFAULT_MAX_BYTES = 64L * 1024 * 1024; // 64 MB
    private final int capacity;
    private final long maxBytes;
    private long currentBytes;
    private final Node head;
    private final Node tail;
    private final Map<String, Node> map;
    private long hits;
    private long misses;

    public LRUCache(int capacity) {
        this(capacity, DEFAULT_MAX_BYTES);
    }

    public LRUCache(int capacity, long maxBytes) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Cache capacity must be positive: " + capacity);
        }
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("Cache maxBytes must be positive: " + maxBytes);
        }
        this.capacity = capacity;
        this.maxBytes = maxBytes;
        this.currentBytes = 0;
        this.map = new HashMap<>(capacity);
        head = new Node("", null);
        tail = new Node("", null);
        head.next = tail;
        tail.prev = head;
    }

    private static class Node {
        final String key;
        final CachedFile file;
        Node prev;
        Node next;

        Node(String key, CachedFile file) {
            this.key = key;
            this.file = file;
        }
    }

    public static class CachedFile {
        public final byte[] data;
        public final byte[] gzipData;
        public final String contentType;
        public final String etag;

        public CachedFile(byte[] data, String contentType) {
            this(data, contentType, computeEtag(data), null);
        }

        public CachedFile(byte[] data, String contentType, String etag) {
            this(data, contentType, etag, null);
        }

        public CachedFile(byte[] data, String contentType, String etag, byte[] gzipData) {
            this.data = data;
            this.contentType = contentType;
            this.etag = etag;
            this.gzipData = gzipData;
        }

        long byteSize() {
            return (data != null ? data.length : 0L) + (gzipData != null ? gzipData.length : 0L);
        }
    }

    public static String computeEtag(byte[] data) {
        if (data == null) {
            return null;
        }
        CRC32 crc = new CRC32();
        crc.update(data);
        return "\"" + Long.toHexString(crc.getValue()) + "-" + data.length + "\"";
    }

    private void attachToFront(Node node) {
        head.next.prev = node;
        node.next = head.next;
        head.next = node;
        node.prev = head;
    }

    private void detach(Node node) {
        node.prev.next = node.next;
        node.next.prev = node.prev;
    }

    private void moveToFront(Node node) {
        detach(node);
        attachToFront(node);
    }

    private void insertToFront(Node node) {
        map.put(node.key, node);
        if (node.file != null) {
            currentBytes += node.file.byteSize();
        }
        attachToFront(node);
    }

    private void remove(Node node) {
        map.remove(node.key);
        if (node.file != null) {
            currentBytes -= node.file.byteSize();
        }
        detach(node);
    }

    public synchronized CachedFile get(String key) {
        Node node = map.get(key);
        if (node != null) {
            hits++;
            moveToFront(node);
            return node.file;
        }
        misses++;
        return null;
    }

    public synchronized void put(String key, byte[] value, String contentType) {
        put(key, value, contentType, computeEtag(value));
    }

    public synchronized void put(String key, byte[] value, String contentType, String etag) {
        put(key, value, contentType, etag, null);
    }

    public synchronized void put(String key, byte[] value, String contentType, String etag, byte[] gzipData) {
        if (value == null) {
            return;
        }
        long entryBytes = value.length + (gzipData != null ? gzipData.length : 0L);
        // Check budget before removing an existing key so oversized replacements do not drop valid entries
        if (entryBytes > maxBytes) {
            return;
        }
        if (map.containsKey(key)) {
            remove(map.get(key));
        }
        while (!map.isEmpty() && (map.size() >= capacity || currentBytes + entryBytes > maxBytes)) {
            remove(tail.prev);
        }
        Node node = new Node(key, new CachedFile(value, contentType, etag, gzipData));
        insertToFront(node);
    }

    public synchronized void remove(String key) {
        Node node = map.get(key);
        if (node != null) {
            remove(node);
        }
    }

    public synchronized long getCurrentBytes() {
        return currentBytes;
    }

    public synchronized int getSize() {
        return map.size();
    }

    public synchronized long getHits() {
        return hits;
    }

    public synchronized long getMisses() {
        return misses;
    }
}
