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
package io.ikanos.engine.consumes.file;

import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The parsed content of the files a {@code type: file} adapter read (#74), so that a call that
 * finds the file unchanged (as its {@code cache.refresh} policy defines it) answers without
 * reading or parsing it again.
 *
 * <p>Entries are keyed by file and operation, since two operations may parse one file
 * differently. The cache is bounded by entry count and by the bytes of the files it holds: the
 * least recently used entries leave first, and a file larger than the whole budget is never kept.
 * Binary content is never cached. Each replica has its own cache.</p>
 */
final class FileContentCache {

    /** Most entries kept. */
    static final int MAX_ENTRIES = 1_000;

    /** Most bytes of file content kept, counted before decoding. */
    static final long MAX_BYTES = 64L * 1024 * 1024;

    /** Which file an operation read. */
    record Key(Path file, String operation) {
    }

    /**
     * What one read produced: the text (or the raw bytes of protobuf and avro) and the document,
     * with the file's size and modified time when it was read, and when that was.
     */
    record Entry(String text, byte[] raw, JsonNode document, String mediaType, long size,
            FileTime modified, long loadedAtNanos) {

        /** @return whether the file still has the size and modified time it had when read */
        boolean matches(long currentSize, FileTime currentModified) {
            return size == currentSize && modified.equals(currentModified);
        }
    }

    private final int maxEntries;
    private final long maxBytes;
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long bytes;
    private long generation;

    FileContentCache() {
        this(MAX_ENTRIES, MAX_BYTES);
    }

    FileContentCache(int maxEntries, long maxBytes) {
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
    }

    /** @return the entry, or {@code null} */
    synchronized Entry get(Key key) {
        return entries.get(key);
    }

    /**
     * @return a count of the invalidations so far: a read takes it before reading the file and
     *         hands it to {@link #put(Key, Entry, long)}
     */
    synchronized long generation() {
        return generation;
    }

    /**
     * Keep an entry read when the cache was at {@code readGeneration}, unless an invalidation
     * happened since: a write may have changed the file after it was read, and the stale content
     * must not come back.
     */
    synchronized void put(Key key, Entry entry, long readGeneration) {
        if (readGeneration != generation) {
            return;
        }
        put(key, entry);
    }

    /** Keep an entry, dropping the least recently used ones past the bounds. */
    synchronized void put(Key key, Entry entry) {
        Entry previous = entries.remove(key);
        if (previous != null) {
            bytes -= previous.size();
        }
        if (entry.size() > maxBytes) {
            return;
        }
        entries.put(key, entry);
        bytes += entry.size();
        Iterator<Map.Entry<Key, Entry>> eldest = entries.entrySet().iterator();
        while ((entries.size() > maxEntries || bytes > maxBytes) && eldest.hasNext()) {
            Map.Entry<Key, Entry> dropped = eldest.next();
            bytes -= dropped.getValue().size();
            eldest.remove();
        }
    }

    /** Drop every entry of a file, for every operation: it was written or is gone. */
    synchronized void invalidate(Path file) {
        generation++;
        Iterator<Map.Entry<Key, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Key, Entry> entry = it.next();
            if (entry.getKey().file().equals(file)) {
                bytes -= entry.getValue().size();
                it.remove();
            }
        }
    }

    /** @return the number of entries (for tests) */
    synchronized int size() {
        return entries.size();
    }

    /** @return the bytes held (for tests) */
    synchronized long bytes() {
        return bytes;
    }

    /** Drop everything, when the adapter stops. */
    synchronized void clear() {
        entries.clear();
        bytes = 0;
    }
}
