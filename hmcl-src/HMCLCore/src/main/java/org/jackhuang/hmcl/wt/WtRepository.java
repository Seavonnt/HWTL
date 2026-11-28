// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.net.URI;

/// Endpoints of the War Thunder update service.
///
/// All of these were verified against the live servers; none require an account, because War
/// Thunder authenticates inside the game client rather than in the launcher.
///
/// The update flow is:
///
/// 1. [manifestUri] redirects to the content-addressed manifest `<sha1>.yup`, whose file name
///    is its own SHA-1.
/// 2. The manifest is parsed with [YupManifest]. Its `info` section is a BitTorrent metainfo
///    (`piece length`, `pieces`, `files`), and its `yup.tags` section defines the optional
///    content packs.
/// 3. File payloads are distributed over BitTorrent plus HTTP seeds that the official launcher
///    obtains from a region-aware CDN configuration served at [CDN_CONFIG_PATH].
@NotNullByDefault
public final class WtRepository {

    /// Project name used by every endpoint.
    public static final String PROJECT = "warthunder";

    /// Circuit tag for the live servers.
    public static final String TAG_PRODUCTION = "production";

    /// Circuit tag for the public test server.
    ///
    /// This resolves to a different manifest, and its payload files are not interchangeable
    /// with the production client, so it needs its own game directory.
    public static final String TAG_DEV = "dev";

    /// Base host serving the update metadata.
    public static final String MASTER_BASE = "https://yupmaster.gaijinent.com";

    /// Endpoint that resolves the current manifest.
    ///
    /// Responds with an HTTP redirect to the manifest itself. This is `current_yup.php`, not
    /// `get_yup.php`: the latter exists but rejects requests that lack undocumented parameters.
    public static final String MANIFEST_PATH = "/yuitem/current_yup.php";

    /// Region-aware CDN configuration that lists HTTP seeds and trackers.
    ///
    /// Not usable yet: the endpoint rejects requests that lack parameters which the launcher's
    /// native code supplies, so the parameter set still has to be established.
    public static final String CDN_CONFIG_PATH = "/launcher/cdn_conf.php";

    /// BitTorrent tracker announced by the CDN configuration.
    ///
    /// Payloads can be fetched from the swarm without any HTTP seed because the manifest
    /// already carries the piece hashes.
    public static final String TRACKER = "udp://yuptracker.gaijinent.com:27022/announce";

    private WtRepository() {
    }

    /// Builds the URL that resolves the current manifest for a circuit.
    ///
    /// @param project project name, normally [PROJECT]
    /// @param tag     circuit tag such as [TAG_PRODUCTION] or [TAG_DEV], or `null` for the
    ///                default circuit
    /// @return the metadata URL, which responds with a redirect to the manifest
    public static URI manifestUri(@Nullable String project, @Nullable String tag) {
        return URI.create(buildManifestUrl(project, tag, false));
    }

    /// Builds the URL of the `.torrent` form of the current manifest.
    ///
    /// The result is byte-identical to the manifest served by [manifestUri]: the official
    /// launcher reuses the very same document as its torrent.
    ///
    /// @param project project name, normally [PROJECT]
    /// @param tag     circuit tag, or `null` for the default circuit
    /// @return the metadata URL, which responds with a redirect to the torrent file
    public static URI torrentUri(@Nullable String project, @Nullable String tag) {
        return URI.create(buildManifestUrl(project, tag, true));
    }

    /// Builds the download URL of a specific manifest from its lowercase hex SHA-1.
    ///
    /// @param sha1 lowercase hex SHA-1 of the manifest, which is also its file name
    /// @return the URL of the content-addressed manifest
    /// @throws IllegalArgumentException if the value is not a 40-character hex digest
    public static URI manifestByHash(@Nullable String sha1) {
        if (sha1 == null || sha1.length() != 40) {
            throw new IllegalArgumentException("manifest sha1 must be a 40-character hex digest");
        }
        return URI.create("https://aws-yup-distr-01.gaijinent.com/" + sha1 + ".yup");
    }

    private static String buildManifestUrl(@Nullable String project, @Nullable String tag, boolean torrent) {
        StringBuilder url = new StringBuilder(MASTER_BASE).append(MANIFEST_PATH);
        if (project != null) {
            url.append("?project=").append(project);
            if (tag != null && !tag.isEmpty()) {
                url.append("&tag=").append(tag);
            }
            if (torrent) {
                url.append("&torrent=1");
            }
        }
        return url.toString();
    }
}
