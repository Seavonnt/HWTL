// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl;

import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.JarUtils;
import org.jackhuang.hmcl.util.platform.Architecture;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;

/**
 * Stores metadata about this application.
 */
public final class Metadata {
    private Metadata() {
    }

    /// Short machine-readable application name, used for directories and user agents.
    ///
    /// Deliberately different from upstream HMCL, as required by the additional terms in
    /// `LICENSE` (GPLv3 §7(c): a modified version must be distinguishable from the original).
    public static final String NAME = "HWTL";
    /// Human-readable application name shown in window titles and the about page.
    public static final String FULL_NAME = "Hello War Thunder Launcher";
    public static final String VERSION = System.getProperty("hmcl.version.override", JarUtils.getAttribute("hmcl.version", "@develop@"));

    /// Explicit Application User Model ID used for Windows taskbar grouping and pinning.
    public static final String WINDOWS_APP_USER_MODEL_ID = "org.hwtl";

    public static final String TITLE = NAME + " " + VERSION;

    /// Whether the build metadata identifies this launcher as an official build.
    public static final boolean OFFICIAL_BUILD = Boolean.parseBoolean(JarUtils.getAttribute("hmcl.official", "false"));

    public static final int MINIMUM_REQUIRED_JAVA_VERSION = 17;
    public static final int MINIMUM_SUPPORTED_JAVA_VERSION = 17;
    public static final int RECOMMENDED_JAVA_VERSION = 21;

    /// Project page of this fork. Kept separate from upstream HMCL so the launcher never
    /// offers or advertises upstream releases.
    public static final String PUBLISH_URL = "";
    public static final String REPOSITORY_URL = "";
    /// Self-update endpoint. Empty disables the update check entirely; point it at this fork's
    /// own feed once releases exist.
    public static final String HMCL_UPDATE_URL = System.getProperty("hmcl.update_source.override", "");
    public static final String MANUAL_UPDATE_URL = "";

    public static final String DOCS_URL = "";
    public static final String CONTACT_URL = "";
    public static final String CHANGELOG_URL = "";
    public static final String EULA_URL = "";
    public static final String GROUPS_URL = "";

    public static final String BUILD_CHANNEL = JarUtils.getAttribute("hmcl.version.type", "nightly");
    public static final String GITHUB_SHA = JarUtils.getAttribute("hmcl.version.hash", null);

    /// Directory the process was started from.
    ///
    /// Only used for portable-mode detection and diagnostics. User data must never be written
    /// here: on macOS this is frequently the Desktop or the application bundle.
    public static final Path CURRENT_DIRECTORY = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();

    /// Root of all per-user launcher data.
    ///
    /// Defaults to the platform's application data directory (see
    /// [OperatingSystem#getApplicationDataDirectory(String)]), so the launcher never scatters
    /// files into the directory it happens to be launched from. Overridable with the
    /// `hmcl.home` system property or the `HMCL_USER_HOME` environment variable.
    public static final Path HMCL_USER_HOME;

    /// Launcher-local home holding configuration, state, cache, fonts and dependencies.
    ///
    /// Defaults to [#HMCL_USER_HOME]; overridable with the `hmcl.dir` system property or the
    /// `HMCL_LOCAL_HOME` environment variable.
    public static final Path HMCL_LOCAL_HOME;

    /// Default directory that game files are installed into.
    ///
    /// Lives inside [#HMCL_USER_HOME] so that everything the launcher manages can be found,
    /// backed up or deleted as a single folder.
    public static final Path MINECRAFT_DIRECTORY;

    public static final Path DEPENDENCIES_DIRECTORY;

    static {
        String hmclHome = System.getProperty("hmcl.home", System.getenv("HMCL_USER_HOME"));
        HMCL_USER_HOME = StringUtils.isNotBlank(hmclHome)
                ? Path.of(hmclHome).toAbsolutePath().normalize()
                : OperatingSystem.getApplicationDataDirectory(NAME);

        String hmclCurrentDir = System.getProperty("hmcl.dir", System.getenv("HMCL_LOCAL_HOME"));
        if (StringUtils.isNotBlank(hmclCurrentDir)) {
            HMCL_LOCAL_HOME = Path.of(hmclCurrentDir).toAbsolutePath().normalize();
        } else {
            // Portable mode: a `.hmcl` directory that already exists next to the launch point
            // keeps the launcher self-contained. Requiring the directory to exist first means a
            // normal launch never creates anything in the working directory.
            Path portable = CURRENT_DIRECTORY.resolve(".hmcl");
            HMCL_LOCAL_HOME = Files.isDirectory(portable) ? portable : HMCL_USER_HOME;
        }

        MINECRAFT_DIRECTORY = HMCL_LOCAL_HOME.resolve("Game");

        String hmclDependencies = System.getProperty("hmcl.dependencies.dir", System.getenv("HMCL_DEPENDENCIES_DIR"));
        DEPENDENCIES_DIRECTORY = StringUtils.isNotBlank(hmclDependencies)
                ? Path.of(hmclDependencies).toAbsolutePath().normalize()
                : HMCL_LOCAL_HOME.resolve("dependencies");
    }

    public static boolean isStable() {
        return "stable".equals(BUILD_CHANNEL);
    }

    public static boolean isDev() {
        return "dev".equals(BUILD_CHANNEL);
    }

    public static boolean isNightly() {
        return !isStable() && !isDev();
    }

    public static @Nullable String getSuggestedJavaDownloadLink() {
        if (OperatingSystem.CURRENT_OS == OperatingSystem.LINUX && Architecture.SYSTEM_ARCH == Architecture.LOONGARCH64_OW)
            return "https://www.loongnix.cn/zh/api/java/downloads-jdk21/index.html";
        else {
            EnumSet<Architecture> supportedArchitectures;
            if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS)
                supportedArchitectures = EnumSet.of(Architecture.X86_64, Architecture.X86, Architecture.ARM64);
            else if (OperatingSystem.CURRENT_OS == OperatingSystem.LINUX)
                supportedArchitectures = EnumSet.of(
                        Architecture.X86_64, Architecture.X86,
                        Architecture.ARM64, Architecture.ARM32,
                        Architecture.RISCV64, Architecture.LOONGARCH64
                );
            else if (OperatingSystem.CURRENT_OS == OperatingSystem.MACOS)
                supportedArchitectures = EnumSet.of(Architecture.X86_64, Architecture.ARM64);
            else
                supportedArchitectures = EnumSet.noneOf(Architecture.class);
            if (supportedArchitectures.contains(Architecture.SYSTEM_ARCH))
                return String.format("https://docs.hmcl.net/downloads/%s/%s.html",
                        OperatingSystem.CURRENT_OS.getCheckedName(),
                        Architecture.SYSTEM_ARCH.getCheckedName()
                );
            else
                return null;
        }
    }

    /// Directory under [HMCL_LOCAL_HOME] that holds a launcher-bundled modpack for automatic install.
    public static final String BUNDLED_MODPACK_DIRECTORY_NAME = "modpack";

    /// Returns the directory for a launcher-bundled modpack (`[HMCL_LOCAL_HOME]/modpack`).
    public static Path getBundledModpackDirectory() {
        return HMCL_LOCAL_HOME.resolve(BUNDLED_MODPACK_DIRECTORY_NAME);
    }

    /// Returns the bundled modpack package under [getBundledModpackDirectory], if present.
    ///
    /// Prefers `modpack.zip` over `modpack.mrpack` when both exist. Presence of the package is the
    /// signal to offer automatic install; the file is removed after a successful install.
    ///
    /// @return the modpack path, or `null` when no package is present
    public static @Nullable Path findBundledModpackFile() {
        Path directory = getBundledModpackDirectory();
        Path zipModpack = directory.resolve("modpack.zip");
        if (Files.isRegularFile(zipModpack)) {
            return zipModpack;
        }
        Path mrpackModpack = directory.resolve("modpack.mrpack");
        if (Files.isRegularFile(mrpackModpack)) {
            return mrpackModpack;
        }
        return null;
    }

}
