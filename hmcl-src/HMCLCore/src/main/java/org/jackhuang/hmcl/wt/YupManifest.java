// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// A parsed War Thunder `*.yup` file manifest.
///
/// The file is [bencoded](https://en.wikipedia.org/wiki/Bencode) and has the shape
///
/// ```text
/// d
///   10:created by    21:yupgen version 1.8.50
///   13:creation date i1792761632e
///   4:info d
///     5:files l
///       d 6:length i18777520e 5:mtime i1792758910e 4:path l 15:aces.vromfs.bin e 4:sha1 20:<bytes> e
///       d 4:attr 1:p 6:length i96848e 4:path l 2:.p 1:0 e e
///     e
///   e
/// e
/// ```
///
/// Real files carry a 20-byte `sha1`; interleaved records with `attr` equal to
/// [#ATTR_PLACEHOLDER] are placeholders (paths under `.p/`) and carry no checksum, so they
/// must be excluded when verifying or downloading.
///
/// Instances are immutable and safe to share between threads.
@NotNullByDefault
public final class YupManifest {

    /// Value of the `attr` field marking a placeholder record rather than a real file.
    public static final String ATTR_PLACEHOLDER = "p";

    /// Path component used as the root directory of placeholder records.
    public static final String PLACEHOLDER_ROOT = ".p";

    private final @Unmodifiable List<Entry> entries;
    private final String version;
    private final String contentId;
    private final @Unmodifiable Map<String, Map<String, List<String>>> tags;
    private final long pieceLength;
    private final byte @Unmodifiable [] pieces;
    private final byte @Unmodifiable [] infoHash;

    /// For archives, the paths they expand to, keyed by the archive path.
    private final @Unmodifiable Map<String, java.util.List<String>> zipTargets = new LinkedHashMap<>();

    private YupManifest(@Unmodifiable List<Entry> entries,
                        String version,
                        String contentId,
                        @Unmodifiable Map<String, Map<String, List<String>>> tags,
                        long pieceLength,
                        byte @Unmodifiable [] pieces,
                        byte @Unmodifiable [] infoHash) {
        this.entries = entries;
        this.version = version;
        this.contentId = contentId;
        this.tags = tags;
        this.pieceLength = pieceLength;
        this.pieces = pieces;
        this.infoHash = infoHash;
    }

    /// Parses a manifest from disk.
    ///
    /// @param yup path to a `*.yup` file
    /// @return the parsed manifest
    /// @throws IOException              if the file cannot be read
    /// @throws IllegalArgumentException if the content is not a well-formed manifest
    public static YupManifest parse(Path yup) throws IOException {
        return parse(Files.readAllBytes(yup));
    }

    /// Parses a manifest from raw bytes.
    ///
    /// @param content the bencoded manifest
    /// @return the parsed manifest
    /// @throws IllegalArgumentException if the content is not a well-formed manifest
    public static YupManifest parse(byte[] content) {
        Object root = new Reader(content).read();
        Map<String, Object> rootMap = asDict(root, "root");
        Object info = rootMap.get("info");
        Map<String, Object> infoMap = asDict(info, "info");
        List<Object> files = asList(infoMap.get("files"), "info.files");

        Map<String, java.util.List<String>> zipTargets = new LinkedHashMap<>();
        List<Entry> parsed = new ArrayList<>(files.size());
        for (int i = 0; i < files.size(); i++) {
            Map<String, Object> raw = asDict(files.get(i), "info.files[" + i + "]");

            List<Object> parts = asList(raw.get("path"), "info.files[" + i + "].path");
            StringBuilder path = new StringBuilder();
            for (Object part : parts) {
                if (path.length() > 0) path.append('/');
                path.append(asString(part, "info.files[" + i + "].path"));
            }

            String sha1 = null;
            Object rawSha1 = raw.get("sha1");
            if (rawSha1 != null) {
                sha1 = toHex(asBytes(rawSha1, "info.files[" + i + "].sha1"));
            }

            Object rawZipp = raw.get("zipp");
            if (rawZipp != null) {
                java.util.List<String> targets = new ArrayList<>();
                for (Object item : asList(rawZipp, "info.files[" + i + "].zipp")) {
                    targets.add(asString(item, "info.files[" + i + "].zipp[]"));
                }
                zipTargets.put(path.toString(), java.util.List.copyOf(targets));
            }

            String attr = null;
            Object rawAttr = raw.get("attr");
            if (rawAttr != null) {
                attr = asString(rawAttr, "info.files[" + i + "].attr");
            }

            long mtime = 0L;
            Object rawMtime = raw.get("mtime");
            if (rawMtime != null) {
                mtime = asLong(rawMtime, "info.files[" + i + "].mtime");
            }

            parsed.add(new Entry(
                    path.toString(),
                    asLong(raw.get("length"), "info.files[" + i + "].length"),
                    mtime,
                    sha1,
                    attr));
        }

        return new YupManifest(
                List.copyOf(parsed),
                infoMap.containsKey("version") ? asString(infoMap.get("version"), "info.version") : "",
                infoMap.containsKey("name") ? asString(infoMap.get("name"), "info.name") : "",
                readTags(rootMap),
                asLong(infoMap.get("piece length"), "info.piece length"),
                asBytes(infoMap.get("pieces"), "info.pieces"),
                infoHashOf(content));
    }

    /// Reads the optional-pack definitions out of the `yup.tags` section.
    ///
    /// The shape is `tags[packName][platform] = list of Windows-style glob patterns`, for
    /// example `tags["pack_pkg_main"]["mac"] = ["content.hq\\hq_tex\\*.*"]`. A pack may also
    /// carry platform-independent patterns under the empty key, so callers must merge both.
    ///
    /// @param rootMap the decoded document root
    /// @return an unmodifiable nested map, empty when the section is missing
    private static @Unmodifiable Map<String, Map<String, List<String>>> readTags(Map<String, Object> rootMap) {
        Object rawYup = rootMap.get("yup");
        if (!(rawYup instanceof Map)) {
            return Map.of();
        }
        Object rawTags = asDict(rawYup, "yup").get("tags");
        if (!(rawTags instanceof Map)) {
            return Map.of();
        }

        Map<String, Map<String, List<String>>> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> pack : asDict(rawTags, "yup.tags").entrySet()) {
            if (!(pack.getValue() instanceof Map)) {
                continue;
            }
            Map<String, List<String>> platforms = new LinkedHashMap<>();
            for (Map.Entry<String, Object> platform : asDict(pack.getValue(), "yup.tags." + pack.getKey()).entrySet()) {
                if (!(platform.getValue() instanceof List)) {
                    continue;
                }
                List<Object> patterns = asList(platform.getValue(), "yup.tags." + pack.getKey() + "." + platform.getKey());
                List<String> decoded = new ArrayList<>(patterns.size());
                for (Object pattern : patterns) {
                    decoded.add(asString(pattern, "yup.tags." + pack.getKey()));
                }
                platforms.put(platform.getKey(), List.copyOf(decoded));
            }
            result.put(pack.getKey(), Map.copyOf(platforms));
        }
        return Map.copyOf(result);
    }

    /// Returns the game version recorded in the manifest, for example `2.59.0.96`.
    ///
    /// @return the version string, or an empty string when absent
    public String version() {
        return version;
    }

    /// Returns the torrent content identifier of this manifest (`info.name`).
    ///
    /// @return the content id, or an empty string when absent
    /// Returns the archive expansion targets.
    ///
    /// @return archive path to the list of files it produces, empty for manifests without archives
    public @Unmodifiable Map<String, java.util.List<String>> zipTargets() {
        return java.util.Map.copyOf(zipTargets);
    }

    public String contentId() {
        return contentId;
    }

    /// Returns the optional-pack definitions in raw form.
    ///
    /// Prefer [WtPackFilter] over reading this directly.
    ///
    /// @return `pack name -> platform -> glob patterns`, unmodifiable and possibly empty
    public @Unmodifiable Map<String, Map<String, List<String>>> tags() {
        return tags;
    }

    /// Returns the torrent piece length in bytes, normally 1 MiB.
    ///
    /// @return the piece length
    public long pieceLength() {
        return pieceLength;
    }

    /// Returns the concatenated piece hashes, 20 bytes of SHA-1 per piece.
    ///
    /// @return the raw hash blob
    public byte @Unmodifiable [] pieces() {
        return pieces;
    }

    /// Returns the BitTorrent info hash, that is the SHA-1 of the raw `info` section.
    ///
    /// This identifies the swarm and must be sent verbatim in tracker announces and peer
    /// handshakes.
    ///
    /// @return the 20-byte info hash
    public byte @Unmodifiable [] infoHash() {
        return infoHash;
    }

    /// Computes the info hash by locating the raw byte range of the `info` value.
    ///
    /// The hash must cover the exact bytes as they appear in the document, so the value is
    /// sliced out of the original content rather than re-encoded.
    ///
    /// @param content the raw manifest
    /// @return the 20-byte SHA-1 of the `info` value
    private static byte[] infoHashOf(byte[] content) {
        if (content.length < 2 || content[0] != 'd') {
            throw new IllegalArgumentException("manifest is not a bencoded dictionary");
        }
        int pos = 1;
        while (pos < content.length && content[pos] != 'e') {
            int[] key = readStringRange(content, pos);
            String name = new String(content, key[0], key[1] - key[0], StandardCharsets.UTF_8);
            pos = key[1];

            int valueStart = pos;
            pos = skipValue(content, pos);
            if ("info".equals(name)) {
                try {
                    return MessageDigest.getInstance("SHA-1")
                            .digest(Arrays.copyOfRange(content, valueStart, pos));
                } catch (java.security.NoSuchAlgorithmException e) {
                    throw new IllegalStateException("SHA-1 unavailable", e);
                }
            }
        }
        throw new IllegalArgumentException("manifest has no info section");
    }

    /// Skips over one bencoded value without decoding it.
    ///
    /// @param data  the document
    /// @param start offset of the value
    /// @return the offset just past the value
    private static int skipValue(byte[] data, int start) {
        int pos = start;
        if (pos >= data.length) {
            throw new IllegalArgumentException("unexpected end of input");
        }
        char token = (char) data[pos];
        switch (token) {
            case 'd':
                pos++;
                while (pos < data.length && data[pos] != 'e') {
                    pos = skipValue(data, pos); // key
                    pos = skipValue(data, pos); // value
                }
                return pos + 1;
            case 'l':
                pos++;
                while (pos < data.length && data[pos] != 'e') {
                    pos = skipValue(data, pos);
                }
                return pos + 1;
            case 'i':
                pos++;
                while (pos < data.length && data[pos] != 'e') {
                    pos++;
                }
                return pos + 1;
            default:
                return readStringRange(data, pos)[1];
        }
    }

    /// Reads a bencoded string's payload range without copying it.
    ///
    /// @param data  the document
    /// @param start offset of the length prefix
    /// @return a two-element array holding the payload start and end offsets
    private static int[] readStringRange(byte[] data, int start) {
        int pos = start;
        while (pos < data.length && data[pos] != ':') {
            pos++;
        }
        if (pos >= data.length) {
            throw new IllegalArgumentException("unterminated string length");
        }
        int length = Integer.parseInt(new String(data, start, pos - start, StandardCharsets.US_ASCII));
        int payloadStart = pos + 1;
        if (length < 0 || payloadStart + length > data.length) {
            throw new IllegalArgumentException("string overruns input");
        }
        return new int[]{payloadStart, payloadStart + length};
    }

    /// Returns every record in the manifest, in file order.
    ///
    /// @return an unmodifiable list including placeholder records
    public @Unmodifiable List<Entry> entries() {
        return entries;
    }

    /// Returns only the records that describe a real, checksummed file.
    ///
    /// Placeholder records (see [#ATTR_PLACEHOLDER]) and records without a checksum are dropped.
    ///
    /// @return an unmodifiable list of downloadable files
    public @Unmodifiable List<Entry> contentFiles() {
        return entries.stream().filter(entry -> !entry.isPlaceholder() && entry.sha1() != null).toList();
    }

    /// Returns the summed size of every real file in the manifest.
    ///
    /// @return total bytes of [#contentFiles()]
    public long totalContentSize() {
        long total = 0L;
        for (Entry entry : contentFiles()) {
            total += entry.length();
        }
        return total;
    }

    /// One record of a [YupManifest].
    ///
    /// @param path    slash-separated path relative to the game directory
    /// @param length  expected file size in bytes
    /// @param mtime   modification time recorded by the generator, or `0` when absent
    /// @param sha1    lowercase hex SHA-1 of the file, or `null` for placeholder records
    /// @param attr    raw `attr` value, or `null` when the record has none
    public record Entry(String path, long length, long mtime, @Nullable String sha1, @Nullable String attr) {

        /// Whether this record is a placeholder rather than a downloadable file.
        ///
        /// @return `true` when [#YupManifest.ATTR_PLACEHOLDER] is the record's `attr`
        public boolean isPlaceholder() {
            return ATTR_PLACEHOLDER.equals(attr);
        }
    }

    // ------------------------------------------------------------------------------------
    // Bencode decoding
    // ------------------------------------------------------------------------------------

    /// Minimal bencode reader covering the subset used by `*.yup` files.
    ///
    /// Integers decode to [Long], byte strings to `byte[]`, lists to [List] and dictionaries
    /// to [Map]. Not reusable: an instance decodes exactly one value.
    private static final class Reader {
        private final byte[] data;
        private int pos;

        Reader(byte[] data) {
            this.data = data;
        }

        Object read() {
            if (pos >= data.length) throw new IllegalArgumentException("unexpected end of input");
            int token = data[pos];
            if (token == 'd') return readDict();
            if (token == 'l') return readList();
            if (token == 'i') return readInteger();
            if (token >= '0' && token <= '9') return readBytes();
            throw new IllegalArgumentException("unexpected token '" + (char) token + "' at offset " + pos);
        }

        private Map<String, Object> readDict() {
            pos++; // 'd'
            Map<String, Object> result = new LinkedHashMap<>();
            while (pos < data.length && data[pos] != 'e') {
                String key = new String(readBytes(), StandardCharsets.UTF_8);
                result.put(key, read());
            }
            expectEnd();
            return result;
        }

        private List<Object> readList() {
            pos++; // 'l'
            List<Object> result = new ArrayList<>();
            while (pos < data.length && data[pos] != 'e') {
                result.add(read());
            }
            expectEnd();
            return result;
        }

        private Long readInteger() {
            pos++; // 'i'
            int start = pos;
            while (pos < data.length && data[pos] != 'e') pos++;
            if (pos >= data.length) throw new IllegalArgumentException("unterminated integer");
            Long value = Long.parseLong(new String(data, start, pos - start, StandardCharsets.US_ASCII));
            pos++; // 'e'
            return value;
        }

        private byte[] readBytes() {
            int start = pos;
            while (pos < data.length && data[pos] != ':') pos++;
            if (pos >= data.length) throw new IllegalArgumentException("unterminated string length");
            int length = Integer.parseInt(new String(data, start, pos - start, StandardCharsets.US_ASCII));
            pos++; // ':'
            if (length < 0 || pos + length > data.length) {
                throw new IllegalArgumentException("string overruns input: length=" + length + " at offset " + start);
            }
            byte[] value = Arrays.copyOfRange(data, pos, pos + length);
            pos += length;
            return value;
        }

        private void expectEnd() {
            if (pos >= data.length || data[pos] != 'e') {
                throw new IllegalArgumentException("expected 'e' at offset " + pos);
            }
            pos++;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asDict(@Nullable Object value, String what) {
        if (!(value instanceof Map)) throw new IllegalArgumentException(what + " is not a dictionary");
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(@Nullable Object value, String what) {
        if (!(value instanceof List)) throw new IllegalArgumentException(what + " is not a list");
        return (List<Object>) value;
    }

    private static byte[] asBytes(@Nullable Object value, String what) {
        if (!(value instanceof byte[] bytes)) throw new IllegalArgumentException(what + " is not a string");
        return bytes;
    }

    private static String asString(@Nullable Object value, String what) {
        return new String(asBytes(value, what), StandardCharsets.UTF_8);
    }

    private static long asLong(@Nullable Object value, String what) {
        if (!(value instanceof Long number)) throw new IllegalArgumentException(what + " is not an integer");
        return number;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
