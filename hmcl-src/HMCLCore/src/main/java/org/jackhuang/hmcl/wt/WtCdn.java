// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Discovers Gaijin's HTTP content mirrors and builds file URLs.
///
/// The launcher asks `cdn_conf.php` for the mirrors nearest to the player, then serves each file
/// as:
///
/// ```text
/// {seed}/warthunder/{version}/{torrent name}/{file path}
/// ```
///
/// This is the same scheme the official launcher uses, so it reaches full CDN speed without any
/// peer-to-peer swarm.
@NotNullByDefault
public final class WtCdn implements WtHttpDownloader.ContentUrlResolver {

    /// Endpoint listing the content mirrors for this player's region.
    private static final String CONF_URL =
            "https://yupmaster.gaijinent.com/launcher/cdn_conf.php?proj=warthunder&tag=";

    /// Matches one seed object; the response is small and well-formed enough for a regex.
    private static final Pattern SEED = Pattern.compile(
            "\\{\"url\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"tier\"\\s*:\\s*(\\d+)\\s*,\\s*\"https\"\\s*:\\s*(\\d+)");

    /// One mirror with its priority.
    public record Seed(String base, int tier, boolean https) {
    }

    private final List<Seed> seeds;
    private final String version;
    private final String torrentName;

    /// Rotates mirrors so consecutive requests spread across hosts, and retries of the same file
    /// land on a different mirror instead of the one that just failed.
    private final java.util.concurrent.atomic.AtomicInteger rotation =
            new java.util.concurrent.atomic.AtomicInteger();

    /// Hosts that failed repeatedly; they are skipped for the rest of the session.
    private final java.util.Map<String, java.util.concurrent.atomic.AtomicInteger> failures =
            new java.util.concurrent.ConcurrentHashMap<>();

    /// Number of hosts currently retired, used to reset the whole set when everything dies.
    private final java.util.concurrent.atomic.AtomicInteger retireCount =
            new java.util.concurrent.atomic.AtomicInteger();

    private WtCdn(List<Seed> seeds, String version, String torrentName) {
        this.seeds = seeds;
        this.version = version;
        this.torrentName = torrentName;
    }

    /// Fetches the mirror list and prepares URL building for one manifest.
    ///
    /// @param manifest the parsed manifest
    /// @return a ready resolver
    /// @throws IOException when the mirror list cannot be fetched or is empty
    public static WtCdn load(YupManifest manifest) throws IOException {
        // 非官方构建：CDN 下载引擎已移除，全部走 P2P。
        throw new IOException("当前为非官方构建版本，已移除 CDN 下载引擎");
    }

    /// The original loader, kept for reference but unreachable in this build.
    private static WtCdn loadInternal(YupManifest manifest) throws IOException {
        List<Seed> seeds = fetchSeeds();
        if (seeds.isEmpty()) {
            throw new IOException("CDN 列表为空");
        }
        return new WtCdn(seeds, manifest.version(), manifest.contentId());
    }

    /// Returns the number of usable mirrors.
    public int seedCount() {
        return seeds.size();
    }

    /// Builds the download URL of one file.
    ///
    /// Mirrors are rotated by a hash of the path, so parallel downloads spread across hosts
    /// instead of hammering a single one.
    ///
    /// @param entry the manifest entry
    /// @return the URL, or `null` for placeholder records
    @Override
    public @Nullable URI resolve(YupManifest.Entry entry) {
        if (entry.sha1() == null) {
            return null;
        }
        // 跳过已被判定为不可用的节点；全都不可用时退回轮转结果，避免彻底下不动。
        for (int tries = 0; tries < seeds.size(); tries++) {
            int index = Math.floorMod(rotation.getAndIncrement(), seeds.size());
            Seed seed = seeds.get(index);
            if (isRetired(seed.base())) {
                continue;
            }
            URI uri = build(seed, entry.path());
            if (uri != null) {
                return uri;
            }
        }
        Seed fallback = seeds.get(Math.floorMod(rotation.getAndIncrement(), seeds.size()));
        return build(fallback, entry.path());
    }

    /// Builds the URL of one file on one mirror.
    ///
    /// @param seed mirror
    /// @param path path inside the installation root
    /// @return the URL
    public @Nullable URI build(Seed seed, String path) {
        StringBuilder url = new StringBuilder(seed.base());
        if (!seed.base().endsWith("/")) {
            url.append('/');
        }
        url.append("warthunder/").append(encode(version)).append('/')
                .append(encode(torrentName)).append('/');

        String[] parts = path.split("/");
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                url.append('/');
            }
            url.append(encode(parts[i]));
        }
        try {
            return URI.create(url.toString());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /// Returns every mirror URL for one file, in rotation order.
    ///
    /// @param path path inside the installation root
    /// @return candidate URLs
    public List<URI> candidates(String path) {
        List<URI> result = new ArrayList<>();
        for (Seed seed : seeds) {
            URI uri = build(seed, path);
            if (uri != null) {
                result.add(uri);
            }
        }
        return result;
    }

    /// Records one failure and retires the host after repeated problems.
    @Override
    public void onFailure(URI uri) {
        if (uri == null || uri.getHost() == null) {
            return;
        }
        int count = failures.computeIfAbsent(uri.getHost(),
                key -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
        // 连续失败 6 次才退役：网络抖动不该立刻把节点踢掉。
        if (count >= 6) {
            failures.put(uri.getHost(), new java.util.concurrent.atomic.AtomicInteger(-1000));
            retireCount.incrementAndGet();
            // 全退役说明是判断出错（或整体网络问题），整体复活一轮。
            if (retireCount.get() >= seeds.size()) {
                failures.clear();
                retireCount.set(0);
            }
        }
    }

    /// Clears the failure counter of a host after a successful request.
    ///
    /// @param uri the URL that succeeded
    public void onSuccess(URI uri) {
        if (uri != null && uri.getHost() != null) {
            failures.remove(uri.getHost());
        }
    }

    private boolean isRetired(String base) {
        try {
            String host = URI.create(base).getHost();
            var counter = failures.get(host);
            return counter != null && counter.get() <= -1000;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String encode(String segment) {
        return java.net.URLEncoder.encode(segment, StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    private static List<Seed> fetchSeeds() throws IOException {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(CONF_URL))
                .timeout(Duration.ofSeconds(12))
                .header("User-Agent", "HWTL")
                .GET()
                .build();
        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("获取 CDN 列表被中断", e);
        }
        if (response.statusCode() / 100 != 2) {
            throw new IOException("获取 CDN 列表失败：HTTP " + response.statusCode());
        }

        List<Seed> seeds = new ArrayList<>();
        Matcher matcher = SEED.matcher(response.body());
        while (matcher.find()) {
            String base = matcher.group(1).trim();
            int tier = Integer.parseInt(matcher.group(2));
            boolean https = "1".equals(matcher.group(3));
            // 优先 https，其次高 tier。
            String url = https ? base.replaceFirst("^http://", "https://") : base;
            seeds.add(new Seed(url, tier, https));
        }
        seeds.sort(Comparator.comparingInt(Seed::tier).reversed());
        return seeds;
    }
}
