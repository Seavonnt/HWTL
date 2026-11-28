// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/// Selects the manifest entries that make up a given [WtClientType] on a given platform.
///
/// The rules come from the manifest's `yup.tags` section:
///
/// 1. Start from every real (checksummed) file.
/// 2. Drop everything matched by `pack_ignore`, which lists files belonging to other platforms
///    (for example `win32\*`, `linux64\*`, `BattlEye\*.*` on macOS).
/// 3. Drop everything matched by any `pack_*` tag, since those files are optional content.
/// 4. Add back the files matched by the packs the requested client type includes.
///
/// Patterns are Windows-style paths with `\` separators and `*` wildcards, while manifest paths
/// use `/`, so both are normalised before matching.
@NotNullByDefault
public final class WtPackFilter {

    /// Platform key for macOS inside `yup.tags`.
    public static final String PLATFORM_MACOS = "mac";

    /// Platform key for 64-bit Windows inside `yup.tags`.
    public static final String PLATFORM_WINDOWS = "pc";

    /// Platform key for Linux inside `yup.tags`.
    public static final String PLATFORM_LINUX = "linux";

    /// Resolves the `yup.tags` platform key for an operating system.
    ///
    /// The manifest distinguishes macOS (`mac`), Windows (`pc`) and Linux (`linux`); other
    /// platforms such as `ps5` or `android` exist but are not installable by this launcher.
    ///
    /// @param os the operating system to map
    /// @return the platform key used inside `yup.tags`
    public static String platformFor(OperatingSystem os) {
        if (os == OperatingSystem.MACOS) {
            return PLATFORM_MACOS;
        }
        if (os == OperatingSystem.WINDOWS) {
            return PLATFORM_WINDOWS;
        }
        return PLATFORM_LINUX;
    }

    /// Returns the `yup.tags` platform key of the machine this launcher runs on.
    ///
    /// Use this instead of hard-coding a platform, so the same build installs the client that
    /// matches the host: the macOS build pulls the macOS client, the Windows build pulls the
    /// Windows client.
    ///
    /// @return the platform key for [OperatingSystem#CURRENT_OS]
    public static String currentPlatform() {
        return platformFor(OperatingSystem.CURRENT_OS);
    }

    /// Tag that lists files which must not be installed on the current platform.
    private static final String IGNORE_TAG = "pack_ignore";

    /// Prefix shared by every optional content pack.
    private static final String PACK_PREFIX = "pack_";

    private final @Unmodifiable List<Pattern> ignore;
    private final @Unmodifiable List<Pattern> optional;
    private final @Unmodifiable List<Pattern> selected;

    private WtPackFilter(@Unmodifiable List<Pattern> ignore,
                         @Unmodifiable List<Pattern> optional,
                         @Unmodifiable List<Pattern> selected) {
        this.ignore = ignore;
        this.optional = optional;
        this.selected = selected;
    }

    /// Creates a filter for one platform and client type.
    ///
    /// @param manifest the parsed manifest providing the pack definitions
    /// @param client   the preset to install
    /// @param platform the `yup.tags` platform key, such as [PLATFORM_MACOS]
    /// @return a reusable, immutable filter
    public static WtPackFilter of(YupManifest manifest, WtClientType client, String platform) {
        Map<String, Map<String, List<String>>> tags = manifest.tags();

        List<String> ignorePatterns = patternsOf(tags, IGNORE_TAG, platform);

        // Every pack_* tag that is not the ignore list describes optional content.
        Set<String> optionalPatterns = new LinkedHashSet<>();
        for (String tag : tags.keySet()) {
            if (tag.startsWith(PACK_PREFIX) && !IGNORE_TAG.equals(tag)) {
                optionalPatterns.addAll(patternsOf(tags, tag, platform));
            }
        }

        Set<String> selectedPatterns = new LinkedHashSet<>();
        for (String pack : client.packs()) {
            selectedPatterns.addAll(patternsOf(tags, pack, platform));
        }

        return new WtPackFilter(
                compile(ignorePatterns),
                compile(List.copyOf(optionalPatterns)),
                compile(List.copyOf(selectedPatterns)));
    }

    /// Returns the files this filter installs, in manifest order.
    ///
    /// @param manifest the manifest to select from
    /// @return an unmodifiable list of entries to download
    public @Unmodifiable List<YupManifest.Entry> select(YupManifest manifest) {
        List<YupManifest.Entry> result = new ArrayList<>();
        for (YupManifest.Entry entry : manifest.contentFiles()) {
            if (matchesAny(ignore, entry.path())) {
                continue;
            }
            if (matchesAny(optional, entry.path()) && !matchesAny(selected, entry.path())) {
                continue;
            }
            result.add(entry);
        }
        return List.copyOf(result);
    }

    /// Returns the total download size of the files this filter installs.
    ///
    /// @param manifest the manifest to measure
    /// @return summed bytes
    public long totalSize(YupManifest manifest) {
        long total = 0L;
        for (YupManifest.Entry entry : select(manifest)) {
            total += entry.length();
        }
        return total;
    }

    /// Collects the patterns of one tag for a platform, including the platform-independent set.
    ///
    /// A tag may define patterns under the empty key, which apply to every platform.
    ///
    /// @param tags     the manifest's tag table
    /// @param tag      tag name such as `pack_pkg_main`
    /// @param platform platform key such as `mac`
    /// @return the patterns, possibly empty
    private static List<String> patternsOf(Map<String, Map<String, List<String>>> tags,
                                           String tag,
                                           String platform) {
        Map<String, List<String>> byPlatform = tags.get(tag);
        if (byPlatform == null) {
            return List.of();
        }
        List<String> patterns = new ArrayList<>();
        List<String> shared = byPlatform.get("");
        if (shared != null) {
            patterns.addAll(shared);
        }
        List<String> specific = byPlatform.get(platform);
        if (specific != null) {
            patterns.addAll(specific);
        }
        return List.copyOf(patterns);
    }

    private static List<Pattern> compile(List<String> patterns) {
        List<Pattern> compiled = new ArrayList<>(patterns.size());
        for (String pattern : patterns) {
            compiled.add(compileOne(pattern));
        }
        return List.copyOf(compiled);
    }

    /// Compiles one glob, treating `*` as "any run of characters" and `\` as a separator.
    ///
    /// @param glob pattern taken verbatim from the manifest
    /// @return the compiled matcher, anchored to the whole path
    private static Pattern compileOne(@Nullable String glob) {
        if (glob == null) {
            throw new IllegalArgumentException("null glob pattern");
        }
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                regex.append(".*");
            } else if (c == '\\') {
                regex.append('/');
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString());
    }

    private static boolean matchesAny(@Unmodifiable List<Pattern> patterns, String path) {
        for (Pattern pattern : patterns) {
            if (pattern.matcher(path).matches()) {
                return true;
            }
        }
        return false;
    }
}
