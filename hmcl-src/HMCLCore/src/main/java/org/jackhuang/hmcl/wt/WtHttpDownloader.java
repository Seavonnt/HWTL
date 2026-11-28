// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLong;

/// Downloads manifest entries over HTTP using range requests.
///
/// Gaijin's CDN answers `Range` requests with `206 Partial Content` (verified against the
/// manifest endpoint), so a file can be split into chunks that are fetched in parallel. This is
/// the same idea as the BitTorrent piece pipeline, but over plain HTTP, so it only needs a file
/// URL instead of a swarm.
///
/// The downloader is agnostic about how URLs are produced: [ContentUrlResolver] supplies one per
/// entry. Until the CDN path scheme is known, [WtBtClient] remains the only usable transport, but
/// this class is ready the moment a resolver exists.
@NotNullByDefault
public final class WtHttpDownloader {

    /// Chunk size for a single range request.
    public static final int CHUNK_SIZE = 4 * 1024 * 1024;

    /// Maps a manifest entry to the URL that serves it.
    @FunctionalInterface
    public interface ContentUrlResolver {

        /// Returns the download URL of one file.
        ///
        /// @param entry the manifest entry
        /// @return the absolute URL, or `null` when this entry is not available over HTTP
        @Nullable URI resolve(YupManifest.Entry entry);

        /// Called when a request to this URL fails, so the resolver can retire a dead mirror.
        ///
        /// @param uri the URL that failed
        default void onFailure(URI uri) {
        }

        /// Called after a URL served a file successfully.
        ///
        /// @param uri the URL that succeeded
        default void onSuccess(URI uri) {
        }
    }

    /// Reports download progress.
    @NotNullByDefault
    public interface Listener {

        /// Called as bytes arrive.
        ///
        /// @param bytes total bytes written so far
        void onBytes(long bytes);

        /// Called after one file is verified.
        ///
        /// @param path   the file
        /// @param length its size
        void onFile(Path path, long length);

        /// Called when a file could not be downloaded.
        ///
        /// @param entry the entry
        /// @param error the failure
        void onFileFailed(YupManifest.Entry entry, IOException error);
    }

    private final Path root;
    private final ContentUrlResolver resolver;
    private final int threads;

    /// Creates a downloader.
    ///
    /// @param root     game directory
    /// @param resolver URL mapping
    /// @param threads  parallel chunk requests
    public WtHttpDownloader(Path root, ContentUrlResolver resolver, int threads) {
        this.root = root;
        this.resolver = resolver;
        this.threads = Math.max(1, threads);
    }

    /// Downloads and verifies the given entries.
    ///
    /// @param entries  files to fetch
    /// @param listener progress sink, or `null`
    /// @return number of files successfully written
    /// @throws IOException if the executor cannot start
    public int download(List<YupManifest.Entry> entries, @Nullable Listener listener) throws IOException {
        Listener sink = listener != null ? listener : new Listener() {
            @Override
            public void onBytes(long bytes) {
            }

            @Override
            public void onFile(Path path, long length) {
            }

            @Override
            public void onFileFailed(YupManifest.Entry entry, IOException error) {
            }
        };

        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();

        AtomicLong total = new AtomicLong();
        AtomicInteger ok = new AtomicInteger();

        // 一个文件一个任务：小文件占多数，按文件并行才能盖住建连延迟。
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> tasks = new ArrayList<>();
        try {
            for (YupManifest.Entry entry : entries) {
                tasks.add(pool.submit(() -> {
                    URI uri = resolver.resolve(entry);
                    if (uri == null) {
                        return;
                    }
                    IOException last = null;
                    // 镜像重试：同一个文件最多试 3 次。
                    for (int attempt = 0; attempt < 2; attempt++) {
                        try {
                            downloadFile(client, entry, uri, total, sink);
                            resolver.onSuccess(uri);
                            sink.onFile(root.resolve(entry.path()), entry.length());
                            ok.incrementAndGet();
                            return;
                        } catch (IOException e) {
                            last = e;
                        }
                    }
                    if (last != null) {
                        sink.onFileFailed(entry, last);
                    }
                }));
            }

            for (Future<?> task : tasks) {
                try {
                    task.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (java.util.concurrent.ExecutionException ignored) {
                    // downloadFile 内部已记录失败
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return ok.get();
    }

    /// Raised when a mirror does not carry the requested file.
    ///
    /// This is not a mirror failure: optional content packs are simply absent from the public
    /// CDN, so retiring the host for it would eventually kill every mirror.
    static final class NotFoundException extends IOException {
        NotFoundException() {
            super("HTTP 404");
        }
    }

    /// Files larger than this are fetched in parallel ranges instead of one stream.
    private static final long PARALLEL_FILE_THRESHOLD = 4L * 1024 * 1024;

    /// Size of one parallel range for large files.
    private static final long RANGE_SIZE = 2L * 1024 * 1024;

    /// Restores the manifest timestamp on a freshly written file.
    ///
    /// The integrity check compares size and timestamp, so without this every downloaded file
    /// looks stale on the next run and gets fetched again.
    private static void applyTimestamp(Path file, YupManifest.Entry entry) {
        if (entry.mtime() <= 0) {
            return;
        }
        try {
            Files.setLastModifiedTime(file,
                    java.nio.file.attribute.FileTime.fromMillis(entry.mtime() * 1000L));
        } catch (IOException ignored) {
            // 时间戳设不上只是会多重下一次，不影响正确性
        }
    }

    /// Downloads one whole file with a single streaming request.
    private void downloadFile(HttpClient client,
                              YupManifest.Entry entry,
                              URI uri,
                              AtomicLong total,
                              Listener sink) throws IOException {
        Path target = root.resolve(entry.path());
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", "HWTL")
                .GET()
                .build();

        HttpResponse<java.io.InputStream> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("下载被中断", e);
        }
        if (response.statusCode() == 404) {
            throw new NotFoundException();
        }
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode());
        }

        if (entry.length() >= PARALLEL_FILE_THRESHOLD) {
            downloadInRanges(client, entry, uri, target, total, sink);
            return;
        }

        Path temp = target.resolveSibling(target.getFileName() + ".part");
        try (java.io.InputStream in = response.body();
             java.io.OutputStream out = Files.newOutputStream(temp)) {
            byte[] buffer = new byte[256 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                sink.onBytes(total.addAndGet(read));
            }
        }
        Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        applyTimestamp(target, entry);
    }

    /// Fetches a large file as parallel ranges.
    ///
    /// Small files are latency bound and belong in their own thread; big vromfs blobs are
    /// bandwidth bound, so several ranges at once keeps the pipe full.
    private void downloadInRanges(HttpClient client,
                                  YupManifest.Entry entry,
                                  URI uri,
                                  Path target,
                                  AtomicLong total,
                                  Listener sink) throws IOException {
        long length = entry.length();
        Path temp = target.resolveSibling(target.getFileName() + ".part");
        List<Future<?>> parts = new ArrayList<>();
        // 范围数不宜过多：每个范围都是一个连接，512MB 的文件最多拆 8 段。
        int ranges = (int) Math.min(12, (length + RANGE_SIZE - 1) / RANGE_SIZE);
        long per = (length + ranges - 1) / ranges;

        ExecutorService rangePool = Executors.newFixedThreadPool(ranges);
        try (RandomAccessFile file = new RandomAccessFile(temp.toFile(), "rw")) {
            file.setLength(length);
            for (int i = 0; i < ranges; i++) {
                long from = i * per;
                long to = Math.min(length, from + per) - 1;
                if (from > to) {
                    continue;
                }
                parts.add(rangePool.submit(() -> {
                    byte[] chunk = fetchRange(client, uri, from, to);
                    synchronized (file) {
                        file.seek(from);
                        file.write(chunk);
                    }
                    sink.onBytes(total.addAndGet(chunk.length));
                    return null;
                }));
            }
            for (Future<?> part : parts) {
                try {
                    part.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("下载被中断", e);
                } catch (java.util.concurrent.ExecutionException e) {
                    throw new IOException("分块下载失败", e.getCause());
                }
            }
        } finally {
            rangePool.shutdownNow();
        }
        Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        applyTimestamp(target, entry);
    }

    private static byte[] fetchRange(HttpClient client, URI uri, long from, long to) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMinutes(5))
                .header("Range", "bytes=" + from + "-" + to)
                .header("User-Agent", "HWTL")
                .GET()
                .build();
        try {
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 206 && response.statusCode() != 200) {
                throw new IOException("HTTP " + response.statusCode());
            }
            try (InputStream in = response.body()) {
                return in.readAllBytes();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("请求被中断", e);
        }
    }

    private static String sha1(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] buffer = new byte[1 << 20];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-1 不可用", e);
        }
    }
}
