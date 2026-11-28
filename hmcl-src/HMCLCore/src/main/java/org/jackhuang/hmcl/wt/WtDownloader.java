// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/// Downloads a set of manifest entries over BitTorrent.
///
/// The unit of work is a piece, not a file: a piece usually spans several files, and the same
/// piece is shared by every file it touches. Pieces are pulled by a small pool of workers, each
/// holding one peer connection for as long as it keeps serving data, and every piece is hashed
/// before any of its bytes reach disk.
///
/// Peer churn is expected. In this swarm only a minority of announced peers accept connections,
/// so a failed worker simply takes the next candidate; a piece that could not be served is
/// reported rather than silently skipped.
@NotNullByDefault
public final class WtDownloader {

    /// Reports download activity.
    @NotNullByDefault
    public interface Listener {

        /// Reports one line of diagnostics.
        ///
        /// @param message human-readable text
        void onLog(String message);

        /// Reports aggregate progress.
        ///
        /// @param completedPieces pieces finished so far
        /// @param totalPieces     pieces in this run
        /// @param bytes           verified bytes written so far
        void onProgress(int completedPieces, int totalPieces, long bytes);
    }

    /// Summary of a finished run.
    ///
    /// @param bytes         verified bytes written
    /// @param pieces        pieces completed
    /// @param totalPieces   pieces requested
    /// @param elapsedMillis wall-clock duration
    public record Result(long bytes, int pieces, int totalPieces, long elapsedMillis) {

        /// Whether every requested piece was fetched.
        ///
        /// @return `true` when nothing is missing
        public boolean isComplete() {
            return pieces == totalPieces;
        }
    }

    private final WtTorrentLayout layout;
    private final List<YupManifest.Entry> targets;
    private final Set<YupManifest.Entry> wanted;
    private final Path root;
    private final WtBtClient client;
    private final InetSocketAddress tracker;
    private final byte[] infoHash;

    /// Set by {@link #cancel()}; workers stop taking new blocks and the run returns.
    private volatile boolean cancelled;

    /// Creates a downloader.
    ///
    /// @param manifest parsed manifest providing piece hashes
    /// @param targets  entries to install, normally produced by [WtPackFilter]
    /// @param root     directory the entries are relative to
    /// @param tracker  UDP tracker address
    public WtDownloader(YupManifest manifest,
                        List<YupManifest.Entry> targets,
                        Path root,
                        InetSocketAddress tracker) {
        this.layout = WtTorrentLayout.of(manifest);
        this.targets = List.copyOf(targets);
        this.wanted = Set.copyOf(targets);
        this.root = root;
        this.tracker = tracker;
        this.client = new WtBtClient(manifest.infoHash());
        this.infoHash = manifest.infoHash();
    }

    /// Returns the pieces this run must fetch.
    ///
    /// @return ascending piece indices
    public List<Integer> plannedPieces() {
        return layout.piecesCovering(targets);
    }

    /// Runs the download to completion or until no peer is left.
    ///
    /// @param workers  number of concurrent peer connections
    /// @param listener progress sink
    /// @return the run summary
    /// @throws IOException if the tracker cannot be reached
    public void cancel() {
        cancelled = true;
    }

    public Result run(int workers, @Nullable Listener listener) throws IOException {
        Listener sink = listener != null ? listener : new Listener() {
            @Override
            public void onLog(String message) {
            }

            @Override
            public void onProgress(int completedPieces, int totalPieces, long bytes) {
            }
        };

        List<Integer> pieces = layout.piecesCovering(targets);
        ConcurrentLinkedQueue<Integer> pending = new ConcurrentLinkedQueue<>(pieces);

        // 先做一次 DHT 查找：tracker 每轮只给几十个，DHT 能给上千个，
        // 这是扩大 peer 池最有效的手段。
        Set<InetSocketAddress> announced = new LinkedHashSet<>();
        try {
            sink.onLog("正在通过 DHT 查找 peer…");
            long dhtStart = System.currentTimeMillis();
            announced.addAll(new WtDht(0).findPeers(infoHash, 20_000));
            sink.onLog("DHT 找到 " + announced.size() + " 个 peer，耗时 "
                    + ((System.currentTimeMillis() - dhtStart) / 1000) + " 秒");
        } catch (IOException e) {
            sink.onLog("DHT 查找失败: " + e.getMessage());
        }

        sink.onLog("向 tracker 请求 peer");
        // 一轮 announce 只返回一小撮 peer，且多数不可达，所以多问几轮再去重。
        for (int round = 0; round < 20; round++) {
            try {
                announced.addAll(client.announce(tracker, 50));
            } catch (IOException e) {
                // 单个 tracker 请求超时不该终止整个下载
                sink.onLog("announce 第 " + (round + 1) + " 轮失败: " + e.getMessage());
            }
            if (announced.size() >= 400) {
                break;
            }
        }
        if (announced.isEmpty()) {
            throw new IOException("tracker 不可达，没有拿到任何 peer");
        }
        sink.onLog("tracker 累计返回 " + announced.size() + " 个 peer");

        // 先并发探测，只把能建立 TCP 连接的留下，避免 worker 把时间耗在超时上。
        List<InetSocketAddress> alive = probe(List.copyOf(announced));
        sink.onLog("其中 " + alive.size() + " 个可达，待下载 " + pieces.size() + " 块");

        ConcurrentLinkedQueue<InetSocketAddress> peers = new ConcurrentLinkedQueue<>(alive);

        AtomicLong bytes = new AtomicLong();
        AtomicInteger done = new AtomicInteger();
        long start = System.currentTimeMillis();

        List<Thread> threads = new ArrayList<>();
        int workerCount = Math.max(1, Math.min(workers, Math.max(1, peers.size())));
        for (int i = 0; i < workerCount; i++) {
            Thread thread = new Thread(() -> work(pending, peers, wanted, bytes, done, pieces.size(), sink),
                    "wt-download-" + i);
            thread.setDaemon(true);
            threads.add(thread);
            thread.start();
        }

        for (Thread thread : threads) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        long elapsed = System.currentTimeMillis() - start;
        sink.onLog("连接失败 " + connectFailures.get() + " 次，中途掉线 " + interrupted.get() + " 次");
        int remaining = pending.size();
        if (remaining > 0) {
            sink.onLog("仍有 " + remaining + " 块没有 peer 能提供");
        }
        return new Result(bytes.get(), done.get(), pieces.size(), elapsed);
    }

    private void work(ConcurrentLinkedQueue<Integer> pending,
                      ConcurrentLinkedQueue<InetSocketAddress> peers,
                      Set<YupManifest.Entry> wanted,
                      AtomicLong bytes,
                      AtomicInteger done,
                      int total,
                      Listener sink) {
        while (!pending.isEmpty() && !cancelled) {
            InetSocketAddress peer = peers.poll();
            if (peer == null) {
                if (pending.isEmpty()) {
                    return;
                }
                if (!refill(peers, sink)) {
                    return;
                }
                continue;
            }

            WtBtClient.Session session;
            try {
                session = client.open(peer);
            } catch (IOException e) {
                // 掉线是常态，逐条上报只会把进度刷掉，因此只做计数。
                int failed = connectFailures.incrementAndGet();
                if (failed % 20 == 0) {
                    sink.onLog("已尝试 " + failed + " 个 peer，其中多数不可达");
                }
                continue;
            }
            sink.onLog("已连接 " + format(peer));

            try (session) {
                while (!pending.isEmpty() && !cancelled) {
                    Integer index = pending.poll();
                    if (index == null) {
                        break;
                    }
                    try {
                        byte[] data = session.fetch(index, layout.pieceSize(index), layout.pieceHash(index));
                        if (data == null) {
                            // Corrupt payload: put the piece back and move to another peer.
                            pending.add(index);
                            sink.onLog("分块 " + index + " 哈希不符，换 peer");
                            break;
                        }
                        layout.writePiece(index, data, root, wanted);
                        bytes.addAndGet(data.length);
                        sink.onProgress(done.incrementAndGet(), total, bytes.get());
                    } catch (IOException e) {
                        pending.add(index);
                        // 同样只计数：这条连接已经废了，换下一个 peer 继续。
                        interrupted.incrementAndGet();
                        break;
                    }
                }
            }
        }
    }

    /// Number of peers that could not be connected at all.
    private final AtomicInteger connectFailures = new AtomicInteger();

    /// Number of connections that broke in the middle of a piece.
    private final AtomicInteger interrupted = new AtomicInteger();

    /// Set when a worker is already topping up the peer pool.
    private final AtomicInteger refills = new AtomicInteger();

    /// Maximum number of automatic peer-pool top-ups per run.
    private static final int MAX_REFILLS = 12;

    /// Tops the peer pool up after it ran dry.
    ///
    /// One announce only returns a small, randomised slice of the swarm, so a run that keeps
    /// asking reaches peers the first round never saw. Only one worker refills at a time; the
    /// others keep the queue moving.
    ///
    /// @param peers the shared peer queue
    /// @param sink  progress sink
    /// @return `true` when at least one peer was added
    private boolean refill(ConcurrentLinkedQueue<InetSocketAddress> peers, Listener sink) {
        if (refills.get() >= MAX_REFILLS) {
            return false;
        }
        synchronized (refills) {
            if (!peers.isEmpty()) {
                return true;
            }
            if (refills.get() >= MAX_REFILLS) {
                return false;
            }
            refills.incrementAndGet();
            sink.onLog("peer 池耗尽，补充第 " + refills.get() + " 轮");
            for (int round = 0; round < 3 && peers.isEmpty(); round++) {
                try {
                    List<InetSocketAddress> found = probe(client.announce(tracker, 50));
                    peers.addAll(found);
                } catch (IOException e) {
                    sink.onLog("补充 announce 失败: " + e.getMessage());
                }
            }
            return !peers.isEmpty();
        }
    }

    /// Filters peers down to the ones accepting TCP connections right now.
    ///
    /// @param candidates announced peers
    /// @return reachable peers, in announcement order
    private static List<InetSocketAddress> probe(List<InetSocketAddress> candidates) {
        List<InetSocketAddress> alive = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(Math.min(256, Math.max(1, candidates.size())));
        try {
            List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
            for (InetSocketAddress candidate : candidates) {
                futures.add(pool.submit(() -> {
                    try (java.net.Socket socket = new java.net.Socket()) {
                        socket.connect(candidate, 1_500);
                        alive.add(candidate);
                    } catch (IOException ignored) {
                        // unreachable peers are simply dropped
                    }
                }));
            }
            for (java.util.concurrent.Future<?> future : futures) {
                try {
                    future.get();
                } catch (Exception ignored) {
                    // a failed probe is just an unreachable peer
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return List.copyOf(alive);
    }

    private static String format(InetSocketAddress address) {
        return address.getAddress().getHostAddress() + ":" + address.getPort();
    }
}
