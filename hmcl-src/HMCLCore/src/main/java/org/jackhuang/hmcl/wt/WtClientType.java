// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.util.List;

/// The client presets offered by the launcher.
///
/// The pack names correspond to tags in the manifest's `yup.tags` section; the `id` values match
/// the `value` fields of the official launcher's `packs_desc`.
///
/// The test server is a separate circuit rather than a separate pack set: it resolves to a
/// different manifest whose payload files are not interchangeable with the live client, so it
/// must be installed into its own game directory.
@NotNullByDefault
public enum WtClientType {

    /// Bare client without high-resolution texture packs.
    MINIMAL("minimal", WtRepository.TAG_PRODUCTION, List.of()),

    /// Live client with the main high-definition content pack.
    FULL("hd", WtRepository.TAG_PRODUCTION, List.of("pack_pkg_main")),

    /// Live client with every ultra-high-quality content pack.
    UHD_FULL("uhd_all", WtRepository.TAG_PRODUCTION, List.of(
            "pack_pkg_main",
            "pack_pkg_uhq_vehicles",
            "pack_pkg_uhq_aircraft",
            "pack_pkg_uhq_environment")),

    /// Test server client, installed as a full client.
    DEV("dev", WtRepository.TAG_DEV, List.of(
            "pack_pkg_main",
            "pack_pkg_uhq_vehicles",
            "pack_pkg_uhq_aircraft",
            "pack_pkg_uhq_environment"));

    private final String id;
    private final String circuitTag;
    private final @Unmodifiable List<String> packs;

    WtClientType(String id, String circuitTag, @Unmodifiable List<String> packs) {
        this.id = id;
        this.circuitTag = circuitTag;
        this.packs = packs;
    }

    /// Returns the identifier used by the official launcher, for example `uhd_all`.
    ///
    /// @return the stable identifier
    public String id() {
        return id;
    }

    /// Returns the manifest circuit tag this preset installs from.
    ///
    /// @return [WtRepository#TAG_PRODUCTION] or [WtRepository#TAG_DEV]
    public String circuitTag() {
        return circuitTag;
    }

    /// Returns the optional packs this preset includes on top of the base client.
    ///
    /// @return tag names such as `pack_pkg_main`, never `null`
    public @Unmodifiable List<String> packs() {
        return packs;
    }

    /// Whether this preset installs the test server rather than the live client.
    ///
    /// @return `true` when the circuit is the test server
    public boolean isTestServer() {
        return WtRepository.TAG_DEV.equals(circuitTag);
    }
}
