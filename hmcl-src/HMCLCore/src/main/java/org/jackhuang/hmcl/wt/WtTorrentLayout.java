// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/// Maps a [YupManifest] onto the flat byte stream that its torrent describes.
///
/// A War Thunder manifest doubles as a BitTorrent metainfo, so the pieces are hashed over the
/// concatenation of **every** record in `info.files`, in order. That includes the placeholder
/// records under `.p/`, which carry no checksum but still occupy bytes in the stream. Computing
/// offsets from [YupManifest#contentFiles()] instead would shift every piece and break
/// verification, so this class deliberately walks [YupManifest#entries()].
@NotNullByDefault
public final class WtTorrentLayout {

    /// One record's extent inside the global torrent stream.
    ///
    /// @param entry       the manifest record
    /// @param start       inclusive global byte offset
    /// @param end         exclusive global byte offset
    /// @param downloadable whether the record is a real file with a checksum
    public record Span(YupManifest.Entry entry, long start, long end, boolean downloadable) {

        /// Returns the number of bytes this record occupies.
        ///
        /// @return the span length
        public long length() {
            return end - start;
        }
    }

    private final @Unmodifiable List<Span> spans;
    private final long pieceLength;
    private final long totalLength;
    private final byte @Unmodifiable [] pieces;

    private WtTorrentLayout(@Unmodifiable List<Span> spans,
                            long pieceLength,
                            long totalLength,
                            byte @Unmodifiable [] pieces) {
        this.spans = spans;
        this.pieceLength = pieceLength;
        this.totalLength = totalLength;
        this.pieces = pieces;
    }

    /// Builds the layout of a manifest.
    ///
    /// @param manifest the parsed manifest
    /// @return an immutable layout
    /// @throws IllegalArgumentException if the manifest carries no torrent metadata
    public static WtTorrentLayout of(YupManifest manifest) {
        long pieceLength = manifest.pieceLength();
        if (pieceLength <= 0) {
            throw new IllegalArgumentException("manifest has no piece length");
        }
        byte[] pieces = manifest.pieces();
        if (pieces.length == 0 || pieces.length % 20 != 0) {
            throw new IllegalArgumentException("manifest has a malformed piece table");
        }

        List<Span> spans = new ArrayList<>(manifest.entries().size());
        long offset = 0L;
        for (YupManifest.Entry entry : manifest.entries()) {
            long end = offset + entry.length();
            spans.add(new Span(entry, offset, end, entry.sha1() != null && !entry.isPlaceholder()));
            offset = end;
        }

        return new WtTorrentLayout(List.copyOf(spans), pieceLength, offset, pieces);
    }

    /// Returns every span in stream order.
    ///
    /// @return an unmodifiable list
    public @Unmodifiable List<Span> spans() {
        return spans;
    }

    /// Returns the size of the whole torrent stream.
    ///
    /// @return total bytes
    public long totalLength() {
        return totalLength;
    }

    /// Returns the number of pieces in the torrent.
    ///
    /// @return the piece count
    public int pieceCount() {
        return pieces.length / 20;
    }

    /// Returns the size of one piece, accounting for a short final piece.
    ///
    /// @param index zero-based piece index
    /// @return the piece size in bytes
    public int pieceSize(int index) {
        long remaining = totalLength - (long) index * pieceLength;
        return (int) Math.min(pieceLength, remaining);
    }

    /// Returns the expected SHA-1 of one piece.
    ///
    /// @param index zero-based piece index
    /// @return a 20-byte array copied out of the piece table
    public byte[] pieceHash(int index) {
        byte[] hash = new byte[20];
        System.arraycopy(pieces, index * 20, hash, 0, 20);
        return hash;
    }

    /// Returns the indices of every piece that overlaps one of the given records.
    ///
    /// @param entries records to fetch, normally a subset chosen by [WtPackFilter]
    /// @return ascending, de-duplicated piece indices
    public @Unmodifiable List<Integer> piecesCovering(Collection<YupManifest.Entry> entries) {
        Set<YupManifest.Entry> wanted = Set.copyOf(entries);
        Set<Integer> indices = new LinkedHashSet<>();
        for (Span span : spans) {
            if (!wanted.contains(span.entry())) {
                continue;
            }
            int first = (int) (span.start() / pieceLength);
            int last = span.length() == 0
                    ? first
                    : (int) ((span.end() - 1) / pieceLength);
            for (int i = first; i <= last; i++) {
                indices.add(i);
            }
        }
        List<Integer> sorted = new ArrayList<>(indices);
        sorted.sort(Integer::compareTo);
        return List.copyOf(sorted);
    }

    /// Writes one verified piece into the files it belongs to.
    ///
    /// Only spans whose record is in [only] are touched, so downloading a subset never creates
    /// the other files. The caller must have verified the piece hash first.
    ///
    /// @param index      piece index
    /// @param data       verified piece payload
    /// @param root       root directory the records are relative to
    /// @param only       records that may be written
    /// @throws java.io.IOException if writing fails
    public void writePiece(int index, byte[] data, java.nio.file.Path root, Set<YupManifest.Entry> only)
            throws java.io.IOException {
        long pieceStart = (long) index * pieceLength;
        long pieceEnd = pieceStart + data.length;

        for (Span span : spans) {
            if (span.end() <= pieceStart || span.start() >= pieceEnd) {
                continue;
            }
            if (!only.contains(span.entry())) {
                continue;
            }

            int from = (int) Math.max(0, span.start() - pieceStart);
            int to = (int) Math.min(data.length, span.end() - pieceStart);
            long fileOffset = Math.max(0, pieceStart - span.start());

            java.nio.file.Path target = root.resolve(span.entry().path());
            java.nio.file.Path parent = target.getParent();
            if (parent != null) {
                java.nio.file.Files.createDirectories(parent);
            }
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                    target,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE)) {
                channel.write(java.nio.ByteBuffer.wrap(data, from, to - from), fileOffset);
            }
        }
    }

    /// Finds the record that owns a global offset.
    ///
    /// @param offset global byte offset
    /// @return the owning span, or `null` when the offset is past the end
    public @Nullable Span locate(long offset) {
        for (Span span : spans) {
            if (offset >= span.start() && offset < span.end()) {
                return span;
            }
        }
        return null;
    }
}
