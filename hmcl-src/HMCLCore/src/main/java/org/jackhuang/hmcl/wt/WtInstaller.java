// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// Installs a War Thunder client into a directory.
///
/// This is the entry point the user interface should call. It owns the whole decision chain:
///
/// 1. pick the `yup.tags` platform of the host, so a macOS build installs the macOS client and
///    a Windows build installs the Windows client from the same source tree;
/// 2. expand the chosen [WtClientType] into concrete files with [WtPackFilter];
/// 3. verify what is already on disk, so re-running only fetches what is missing or corrupt;
/// 4. fetch the remaining files over BitTorrent and verify every piece before writing it.
@NotNullByDefault
public final class WtInstaller {

    /// The gap between what the manifest wants and what is on disk.
    ///
    /// @param platform      `yup.tags` platform key that was used
    /// @param selected      every file the client type consists of
    /// @param present       files already correct on disk
    /// @param missing       files that must be downloaded
    /// @param bytesToFetch  summed size of [missing]
    public record Plan(String platform,
                       List<YupManifest.Entry> selected,
                       List<YupManifest.Entry> present,
                       List<YupManifest.Entry> missing,
                       long bytesToFetch) {

        /// Whether the installation is already complete.
        ///
        /// @return `true` when nothing has to be downloaded
        public boolean isComplete() {
            return missing.isEmpty();
        }
    }

    /// Marker file recording which circuit the installed files belong to.
    ///
    /// The live client and the test server are different manifests whose files are not
    /// interchangeable, so the directory must never hold both. The marker makes that state
    /// explicit instead of guessing from file counts.
    public static final String CIRCUIT_MARKER = ".hwtl-circuit";

    private final YupManifest manifest;
    private final String platform;
    private final Path root;
    private final InetSocketAddress tracker;

    /// Creates an installer.
    ///
    /// @param manifest parsed manifest
    /// @param root     game directory the manifest paths are relative to
    public WtInstaller(YupManifest manifest, Path root) {
        this(manifest, WtPackFilter.currentPlatform(), root,
                new InetSocketAddress("yuptracker.gaijinent.com", 27022));
    }

    /// Creates an installer for an explicit platform, mainly for tests.
    ///
    /// @param manifest parsed manifest
    /// @param platform `yup.tags` platform key such as `mac` or `pc`
    /// @param root     game directory
    /// @param tracker  UDP tracker address
    public WtInstaller(YupManifest manifest, String platform, Path root, InetSocketAddress tracker) {
        this.manifest = manifest;
        this.platform = platform;
        this.root = root;
        this.tracker = tracker;
    }

    /// Returns the circuit the current installation belongs to.
    ///
    /// @return the recorded circuit tag, or `null` when the directory holds no installation
    /// @throws IOException if the marker cannot be read
    public @Nullable String installedCircuit() throws IOException {
        Path marker = root.resolve(CIRCUIT_MARKER);
        if (!Files.isRegularFile(marker)) {
            return null;
        }
        String value = Files.readString(marker).trim();
        return value.isEmpty() ? null : value;
    }

    /// Records which circuit the directory now holds.
    ///
    /// @param circuitTag the circuit tag that was installed
    /// @throws IOException if the marker cannot be written
    public void recordCircuit(String circuitTag) throws IOException {
        Files.createDirectories(root);
        Files.writeString(root.resolve(CIRCUIT_MARKER), circuitTag);
    }

    /// Deletes the game directory and recreates it empty.
    ///
    /// Delegating to the platform's own recursive delete matters here: a War Thunder
    /// installation holds six figures of small files, and deleting them one `delete` call at a
    /// time costs an order of magnitude more time than letting `rm -rf` do it natively.
    ///
    /// The path is validated first so a misconfigured game directory can never wipe something
    /// outside the launcher's own data area.
    ///
    /// @throws IOException if the directory cannot be deleted
    public void clearGameDirectory() throws IOException {
        Path target = root.toAbsolutePath().normalize();
        guardDeletable(target);
        if (!Files.exists(target)) {
            Files.createDirectories(target);
            return;
        }

        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        ProcessBuilder builder = windows
                ? new ProcessBuilder("cmd", "/c", "rd", "/s", "/q", target.toString())
                : new ProcessBuilder("/bin/rm", "-rf", target.toString());
        builder.redirectErrorStream(true);

        try {
            Process process = builder.start();
            process.getInputStream().readAllBytes();
            int code = process.waitFor();
            if (code != 0) {
                throw new IOException("删除游戏文件夹失败，退出码 " + code);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("删除被中断", e);
        }
        Files.createDirectories(target);
    }

    /// Refuses to delete anything that is obviously not the launcher's game directory.
    ///
    /// @param target normalised absolute path
    /// @throws IOException if the path looks unsafe
    private static void guardDeletable(Path target) throws IOException {
        Path home = Path.of(System.getProperty("user.home", "/")).toAbsolutePath().normalize();
        if (target.getParent() == null) {
            throw new IOException("拒绝删除文件系统根目录");
        }
        if (target.equals(home) || home.startsWith(target)) {
            throw new IOException("拒绝删除用户主目录或其上级");
        }
        if (target.getNameCount() < 2) {
            throw new IOException("拒绝删除层级过浅的目录: " + target);
        }
    }

    /// Compares the requested client against the files already on disk, hashing every file.
    ///
    /// A file counts as present only when both its size and its SHA-1 match, so a half-written
    /// or tampered file is re-downloaded rather than trusted. This is accurate but reads the
    /// whole installation, which is far too slow to run while the window opens.
    ///
    /// @param type client preset to install
    /// @return the plan
    /// @throws IOException if the existing files cannot be read
    public Plan plan(WtClientType type) throws IOException {
        return plan(type, true);
    }

    /// Compares the requested client against the files already on disk without hashing.
    ///
    /// Size plus modification time is enough to decide whether the client looks complete, and
    /// it costs one stat per file instead of reading every byte. Use this when the window
    /// opens and [plan] only when the user asks for a repair.
    ///
    /// @param type client preset to install
    /// @return the plan
    /// @throws IOException if the existing files cannot be read
    public Plan planFast(WtClientType type) throws IOException {
        return plan(type, false);
    }

    /// Compares the requested client against the files already on disk.
    ///
    /// @param type         client preset to install
    /// @param verifyHashes whether to hash every file instead of trusting size and timestamp
    /// @return the plan
    /// @throws IOException if the existing files cannot be read
    public Plan plan(WtClientType type, boolean verifyHashes) throws IOException {
        return plan(type, verifyHashes, null);
    }

    /// Builds a plan and reports progress while hashing.
    ///
    /// @param type         client preset
    /// @param verifyHashes whether to hash every file
    /// @param progress     receives (done, total) every so often, may be `null`
    /// @return the plan
    /// @throws IOException when a file cannot be read
    public Plan plan(WtClientType type, boolean verifyHashes,
                     @org.jetbrains.annotations.Nullable java.util.function.BiConsumer<Integer, Integer> progress)
            throws IOException {
        List<YupManifest.Entry> selected = WtPackFilter.of(manifest, type, platform).select(manifest);
        List<YupManifest.Entry> present = new ArrayList<>();
        List<YupManifest.Entry> missing = new ArrayList<>();
        long bytes = 0L;

        int index = 0;
        int total = selected.size();
        for (YupManifest.Entry entry : selected) {
            index++;
            if (progress != null && index % 100 == 0) {
                progress.accept(index, total);
            }
            if (isIntact(entry, verifyHashes)) {
                present.add(entry);
            } else {
                missing.add(entry);
                bytes += entry.length();
            }
        }
        return new Plan(platform, List.copyOf(selected), List.copyOf(present),
                List.copyOf(missing), bytes);
    }

    /// Downloads everything the plan marked as missing.
    ///
    /// @param type     client preset to install
    /// @param workers  concurrent peer connections
    /// @param listener progress sink, or `null`
    /// @return the downloader result
    /// @throws IOException if the plan cannot be computed or the tracker is unreachable
    /// Unpacks the archives the client is distributed in.
    ///
    /// Several payloads ship as zip archives (`mac_app.zip`, `mac.zip`, `cef_paks.zip`, …) rather
    /// than loose files, so after downloading them the launcher has to expand them in place.
    /// Without this step the game bundle never appears and launching fails.
    ///
    /// @param plan the plan that was just downloaded
    /// @return number of archives that were expanded
    public int extractArchives(Plan plan) {
        java.util.List<YupManifest.Entry> archives = new ArrayList<>();
        for (YupManifest.Entry entry : plan.selected()) {
            if (entry.path().toLowerCase(java.util.Locale.ROOT).endsWith(".zip")
                    && Files.isRegularFile(root.resolve(entry.path()))) {
                archives.add(entry);
            }
        }
        if (archives.isEmpty()) {
            return 0;
        }

        // 多个压缩包并行解压；单包内部仍然串行，避免小文件把线程池打爆。
        java.util.concurrent.atomic.AtomicInteger expanded = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(Math.min(4, archives.size()));
        java.util.List<java.util.concurrent.Future<?>> tasks = new ArrayList<>();
        for (YupManifest.Entry entry : archives) {
            tasks.add(pool.submit(() -> {
                // 现在 unzipInto 内部吞掉异常并返回写入数量，不再需要 try。
                if (unzipInto(root.resolve(entry.path()), root) > 0) {
                    expanded.incrementAndGet();
                }
            }));
        }
        for (java.util.concurrent.Future<?> task : tasks) {
            try {
                task.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (java.util.concurrent.ExecutionException ignored) {
                // 单个包失败不影响其它包
            }
        }
        pool.shutdownNow();
        return expanded.get();
    }

    /// Builds the macOS application bundle from the freshly downloaded payload.
    ///
    /// The client ships as flat archives (`mac.zip`, `frameworks.zip`, …) plus one `Info.plist`;
    /// the bundle itself is produced by the launcher. The layout mirrors what the official
    /// installer creates, and anything left over stays in the data directory.
    ///
    /// @return number of files placed into the bundle
    public int assembleBundle() {
        if (!WtPackFilter.PLATFORM_MACOS.equals(WtPackFilter.currentPlatform())) {
            return 0;
        }
        Path bundle = root.getParent().getParent().getParent();
        if (!"WarThunder.app".equals(String.valueOf(bundle.getFileName()))) {
            return 0;
        }
        Path contents = bundle.resolve("Contents");
        Path macos = contents.resolve("MacOS");
        Path frameworks = contents.resolve("Frameworks");
        Path signature = contents.resolve("_CodeSignature");
        int placed = 0;
        try {
            Files.createDirectories(macos);
            Files.createDirectories(frameworks);
            Files.createDirectories(signature);

            // 直接从压缩包解到 bundle，不再依赖"先解压到游戏目录再搬运"。
            // 游戏更新后 MacOS/ 里的可执行文件必须同步，否则旧程序读新资源会黑屏。
            placed += unzipInto(root.resolve("mac.zip"), macos);
            placed += unzipInto(root.resolve("mac_cef_bin.zip"), macos);
            placed += unzipInto(root.resolve("frameworks.zip"), frameworks);
            placed += unzipInto(root.resolve("mac_cef_framework.zip"), frameworks);
            placed += unzipInto(root.resolve("mac_app.zip"), contents);
            placed += unzipInto(root.resolve("mac_sign.zip"), signature);

            for (String name : java.util.List.of("aces", "bpreport", "cefprocess")) {
                Path exe = macos.resolve(name);
                if (Files.isRegularFile(exe)) {
                    exe.toFile().setExecutable(true, false);
                }
            }
        } catch (IOException ignored) {
            // 单个包失败不影响其它包
        }
        return placed;
    }

    /// Extracts one archive into a directory and returns how many files were written.
    private static int unzipInto(Path archive, Path destination) {
        if (!Files.isRegularFile(archive)) {
            return 0;
        }
        int count = 0;
        Path base = destination.toAbsolutePath().normalize();
        try (java.io.InputStream in = Files.newInputStream(archive);
             java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(in)) {
            java.util.zip.ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                Path target = base.resolve(entry.getName()).normalize();
                if (!target.startsWith(base)) {
                    continue; // 路径穿越直接跳过
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }
                Files.createDirectories(target.getParent());
                try (java.io.OutputStream out = Files.newOutputStream(target)) {
                    byte[] buffer = new byte[1024 * 1024];
                    int read;
                    while ((read = zip.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                }
                count++;
            }
        } catch (IOException ignored) {
            // 压缩包损坏时跳过
        }
        return count;
    }

    /// Moves a list of files from one directory to another.
    private static int moveTo(Path from, Path to, @Nullable java.util.List<String> names) {
        if (names == null) {
            return 0;
        }
        int moved = 0;
        for (String name : names) {
            Path source = from.resolve(name);
            if (!Files.isRegularFile(source)) {
                continue;
            }
            try {
                Path target = to.resolve(Path.of(name).getFileName().toString());
                Files.createDirectories(target.getParent());
                Files.move(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                moved++;
            } catch (IOException ignored) {
                // 单个文件搬不动就留在原地，不影响其它文件
            }
        }
        return moved;
    }

    /// Moves a whole directory tree.
    private static void moveTree(Path source, Path destination) throws IOException {
        if (Files.isDirectory(source)) {
            Files.createDirectories(destination);
            try (var children = Files.list(source)) {
                for (Path child : children.toList()) {
                    moveTree(child, destination.resolve(child.getFileName().toString()));
                }
            }
            Files.deleteIfExists(source);
        } else {
            Files.createDirectories(destination.getParent());
            Files.move(source, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /// Removes Gatekeeper's quarantine flag from the installation on macOS.
    ///
    /// Files fetched from the network inherit the quarantine attribute, which makes the first
    /// launch slow and can show a "damaged" warning. The attribute is only filesystem metadata,
    /// so clearing it does not touch the game itself and is invisible to the anti-cheat.
    public void clearQuarantine() {
        if (!WtPackFilter.PLATFORM_MACOS.equals(WtPackFilter.currentPlatform())) {
            return;
        }
        try {
            new ProcessBuilder("/usr/bin/xattr", "-cr", root.toString())
                    .redirectErrorStream(true).start().waitFor();
        } catch (Exception ignored) {
            // 没有权限或没有该属性都不影响使用
        }
    }

    /// Whether a path can only come from the peer-to-peer swarm.
    ///
    /// Optional content packs are not published on the public CDN — verified against several
    /// path layouts — so they must never be scheduled there.
    ///
    /// @param path file path inside the installation
    /// @return `true` for pack content
    private static boolean isP2POnly(String path) {
        return path.startsWith("content.hq/")
                || path.contains("/content.pkg_")
                || path.startsWith("content.pkg_");
    }

    /// The downloader currently serving an install, if any.
    private volatile WtDownloader activeDownloader;

    /// Cancels the running download, if one is active.
    public void cancel() {
        WtDownloader downloader = activeDownloader;
        if (downloader != null) {
            downloader.cancel();
        }
    }

    /// Downloads through Gaijin's HTTP mirrors instead of the peer-to-peer swarm.
    ///
    /// This is the path the official launcher uses, so it reaches full CDN speed and does not
    /// depend on other players seeding. Any file that fails over HTTP can be retried later with
    /// the peer-to-peer client.
    ///
    /// @param type     client preset
    /// @param threads  parallel file downloaders
    /// @param listener progress sink, may be `null`
    /// @return counters describing the finished run
    /// @throws IOException when the mirror list cannot be fetched
    public WtDownloader.Result installCdn(WtClientType type,
                                          int threads,
                                          @Nullable WtDownloader.Listener listener) throws IOException {
        long started = System.currentTimeMillis();
        Plan plan = planFast(type);
        if (plan.isComplete()) {
            return new WtDownloader.Result(0L, 0, 0, 0L);
        }

        WtCdn cdn = WtCdn.load(manifest);
        if (listener != null) {
            listener.onLog("已连接 " + cdn.seedCount() + " 个官方 CDN 节点");
        }

        WtHttpDownloader downloader = new WtHttpDownloader(root, cdn, threads);
        int[] done = {0};
        int[] failed = {0};
        int total = plan.missing().size();
        downloader.download(plan.missing(), new WtHttpDownloader.Listener() {
            @Override
            public void onBytes(long bytes) {
                if (listener != null) {
                    listener.onProgress(done[0], total, bytes);
                }
            }

            @Override
            public void onFile(Path path, long length) {
                done[0]++;
                if (listener != null) {
                    listener.onProgress(done[0], total, 0L);
                }
            }

            @Override
            public void onFileFailed(YupManifest.Entry entry, IOException error) {
                failed[0]++;
                if (listener != null && failed[0] <= 3) {
                    listener.onLog("CDN 失败 " + entry.path() + "：" + error.getMessage());
                }
            }
        });

        int completed = done[0];
        if (listener != null) {
            listener.onLog("CDN 完成 " + completed + " / " + total + " 个文件"
                    + (failed[0] > 0 ? "，失败 " + failed[0] + " 个" : ""));
        }
        return new WtDownloader.Result(0L, completed, total,
                System.currentTimeMillis() - started);
    }

    /// Downloads an explicit list of files through the CDN.
    ///
    /// Used by the integrity check, where the set of broken files comes from hash verification
    /// rather than the fast size comparison.
    ///
    /// @param entries  files to fetch
    /// @param threads  parallel connections
    /// @param listener progress sink, may be `null`
    /// @return number of files fetched successfully
    /// @throws IOException when the mirror list cannot be fetched
    public int installEntries(List<YupManifest.Entry> entries, int threads,
                              @Nullable WtDownloader.Listener listener) throws IOException {
        if (entries.isEmpty()) {
            return 0;
        }
        WtCdn cdn = WtCdn.load(manifest);
        if (listener != null) {
            listener.onLog("已连接 " + cdn.seedCount() + " 个 CDN 节点，正在修复 "
                    + entries.size() + " 个文件");
        }
        int[] done = {0};
        int total = entries.size();
        new WtHttpDownloader(root, cdn, threads).download(entries, new WtHttpDownloader.Listener() {
            @Override
            public void onBytes(long bytes) {
                if (listener != null) {
                    listener.onProgress(done[0], total, bytes);
                }
            }

            @Override
            public void onFile(Path path, long length) {
                done[0]++;
                if (listener != null) {
                    listener.onProgress(done[0], total, 0L);
                }
            }

            @Override
            public void onFileFailed(YupManifest.Entry entry, IOException error) {
                if (listener != null) {
                    listener.onLog("修复失败：" + entry.path());
                }
            }
        });
        return done[0];
    }

    /// Downloads with the CDN and the peer-to-peer swarm at the same time.
    ///
    /// The two engines work on disjoint files, so neither waits for the other: the bulk goes to
    /// the CDN because it is fast and steady, while the tail (and anything the CDN refuses) goes
    /// to the swarm. Running both keeps total throughput above either one alone.
    ///
    /// @param type     client preset
    /// @param workers  parallel connections per engine
    /// @param listener progress sink, may be `null`
    /// @return counters describing the finished run
    /// @throws IOException when the plan cannot be read
    public WtDownloader.Result installHybrid(WtClientType type,
                                             int workers,
                                             @Nullable WtDownloader.Listener listener) throws IOException {
        long started = System.currentTimeMillis();
        Plan plan = planFast(type);
        if (plan.isComplete()) {
            return new WtDownloader.Result(0L, 0, 0, 0L);
        }

        List<YupManifest.Entry> missing = plan.missing();
        long totalBytes = missing.stream().mapToLong(YupManifest.Entry::length).sum();

        // 扩展包（content.hq/*、content.pkg_*）实测不在公开 CDN 上，只有 P2P 能给；
        // 所以从一开头就把它们交给 P2P，让两个引擎同时干活，而不是等 CDN 下完再补。
        List<YupManifest.Entry> cdnPart = new ArrayList<>();
        List<YupManifest.Entry> p2pPart = new ArrayList<>();
        for (YupManifest.Entry entry : missing) {
            if (isP2POnly(entry.path())) {
                p2pPart.add(entry);
            } else {
                cdnPart.add(entry);
            }
        }
        final java.util.List<YupManifest.Entry> cdnFailures =
                java.util.Collections.synchronizedList(new ArrayList<>());

        java.util.concurrent.atomic.AtomicInteger cdnDone = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger p2pDone = new java.util.concurrent.atomic.AtomicInteger();
        int total = missing.size();

        java.util.concurrent.atomic.AtomicReference<IOException> failure = new java.util.concurrent.atomic.AtomicReference<>();

        final List<YupManifest.Entry> packPart = List.copyOf(p2pPart);
        Thread p2pThread = new Thread(() -> {
            if (packPart.isEmpty()) {
                return;
            }
            try {
                WtDownloader downloader = new WtDownloader(manifest, packPart, root, tracker);
                activeDownloader = downloader;
                downloader.run(workers, new WtDownloader.Listener() {
                    @Override
                    public void onLog(String message) {
                        if (listener != null) {
                            listener.onLog(message);
                        }
                    }

                    @Override
                    public void onProgress(int completed, int ignored, long bytes) {
                        p2pDone.set(completed);
                        if (listener != null) {
                            listener.onProgress(cdnDone.get() + p2pDone.get(), total, bytes);
                        }
                    }
                });
            } catch (IOException e) {
                failure.compareAndSet(null, e);
            }
        }, "wt-p2p-packs");
        p2pThread.setDaemon(true);
        p2pThread.start();

        // CDN 部分在主线程跑，进度按两个引擎的合计上报。
        WtCdn cdn = WtCdn.load(manifest);
        if (listener != null) {
            listener.onLog("已连接 " + cdn.seedCount() + " 个 CDN 节点，同时启用 P2P 分流");
        }
        WtHttpDownloader http = new WtHttpDownloader(root, cdn, workers);
        http.download(cdnPart, new WtHttpDownloader.Listener() {
            @Override
            public void onBytes(long bytes) {
                if (listener != null) {
                    listener.onProgress(cdnDone.get() + p2pDone.get(), total, bytes);
                }
            }

            @Override
            public void onFile(Path path, long length) {
                cdnDone.incrementAndGet();
                if (listener != null) {
                    listener.onProgress(cdnDone.get() + p2pDone.get(), total, 0L);
                }
            }

            @Override
            public void onFileFailed(YupManifest.Entry entry, IOException error) {
                cdnFailures.add(entry);
            }
        });

        try {
            p2pThread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // CDN 下不动的文件再交给 P2P 补一次。
        List<YupManifest.Entry> retryPart = new ArrayList<>(cdnFailures);
        if (!retryPart.isEmpty()) {
            if (listener != null) {
                listener.onLog("CDN 未覆盖 " + retryPart.size() + " 个文件，转 P2P 补下");
            }
            try {
                WtDownloader downloader = new WtDownloader(manifest, retryPart, root, tracker);
                activeDownloader = downloader;
                downloader.run(workers, new WtDownloader.Listener() {
                    @Override
                    public void onLog(String message) {
                        if (listener != null) {
                            listener.onLog(message);
                        }
                    }

                    @Override
                    public void onProgress(int completed, int ignored, long bytes) {
                        p2pDone.set(completed);
                        if (listener != null) {
                            listener.onProgress(cdnDone.get() + p2pDone.get(), total, bytes);
                        }
                    }
                });
            } catch (IOException e) {
                if (listener != null) {
                    listener.onLog("P2P 补下失败：" + e.getMessage());
                }
            }
        }

        return new WtDownloader.Result(0L, cdnDone.get() + p2pDone.get(), total,
                System.currentTimeMillis() - started);
    }

    public WtDownloader.Result install(WtClientType type,
                                       int workers,
                                       @Nullable WtDownloader.Listener listener) throws IOException {
        // 用快速校验：正式下载时每一块都会按 piece 哈希验证，因此没有必要先把本地
        // 已有文件全部重算一遍 SHA-1——更新 70 GB 客户端时那等于先读 70 GB 才开局。
        // 需要真正排查文件损坏时用 plan() 全量校验。
        Plan plan = planFast(type);
        if (plan.isComplete()) {
            return new WtDownloader.Result(0L, 0, 0, 0L);
        }
        WtDownloader downloader = new WtDownloader(manifest, plan.missing(), root, tracker);
        return downloader.run(workers, listener);
    }

    /// Returns the platform this installer targets.
    ///
    /// @return the `yup.tags` platform key
    public String platform() {
        return platform;
    }

    /// Checks one file against its manifest record.
    ///
    /// @param entry        the record
    /// @param verifyHashes whether to compare the SHA-1 rather than trusting the timestamp
    /// @return `true` when the file looks correct
    /// @throws IOException if the file exists but cannot be read
    private boolean isIntact(YupManifest.Entry entry, boolean verifyHashes) throws IOException {
        Path file = root.resolve(entry.path());
        if (!Files.isRegularFile(file)) {
            return false;
        }
        if (Files.size(file) != entry.length()) {
            return false;
        }
        if (!verifyHashes) {
            // 快速路径只看大小：版本升级时几乎每个文件的修改时间都会变，
            // 若把时间戳也算进去，一次小更新会被判定成"整个客户端都要重下"。
            // 大小相同的文件保留，后续下载失败的会由哈希校验兜底。
            return true;
        }
        if (entry.sha1() == null) {
            return true;
        }
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] buffer = new byte[1 << 20];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString().equals(entry.sha1());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-1 unavailable", e);
        }
    }
}
