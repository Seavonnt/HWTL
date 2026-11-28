// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/// Locates existing War Thunder installations owned by other launchers.
///
/// When enabled, the player can launch a copy installed by the official launcher without
/// downloading anything again — the files are read in place, never modified.
@NotNullByDefault
public final class WtGamePaths {

    /// Well-known macOS launcher bundles.
    private static final String[] MAC_BUNDLES = {
            "/Applications/WarThunderLauncher.app",
            System.getProperty("user.home", ".") + "/Applications/WarThunderLauncher.app"
    };

    private WtGamePaths() {
    }

    /// Returns the data directory of an official installation, if present.
    ///
    /// @return the directory that holds the manifest and content, or empty
    public static Optional<Path> officialGameDirectory() {
        for (String bundle : MAC_BUNDLES) {
            Path game = Path.of(bundle, "Contents/WarThunder.app/Contents/Resources/game");
            if (Files.isDirectory(game)) {
                return Optional.of(game);
            }
            Path launcherGame = Path.of(bundle, "game");
            if (Files.isDirectory(launcherGame)) {
                return Optional.of(launcherGame);
            }
        }

        // Windows：官启装在 Program Files 或用户目录，游戏数据可能直接在根目录或 game 子目录。
        for (String env : new String[]{"ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA"}) {
            String base = System.getenv(env);
            if (base == null) {
                continue;
            }
            for (String sub : new String[]{
                    "WarThunderLauncher", "WarThunder",
                    "WarThunderLauncher/game", "WarThunder/game"}) {
                Path candidate = Path.of(base, sub);
                if (Files.isDirectory(candidate) && looksLikeGameRoot(candidate)) {
                    return Optional.of(candidate);
                }
            }
        }
        return Optional.empty();
    }

    /// Resolves the content root to use, honouring the "reuse official install" preference.
    ///
    /// @param defaultDirectory this launcher's own game directory
    /// @return the directory that holds the manifest's relative paths
    public static Path resolveContentRoot(Path defaultDirectory) {
        if (WtSettings.useOfficialInstall()) {
            String manual = WtSettings.officialGameDir();
            if (manual != null && Files.isDirectory(Path.of(manual))) {
                return contentRoot(Path.of(manual));
            }
            var auto = officialGameDirectory();
            if (auto.isPresent()) {
                return contentRoot(auto.get());
            }
        }
        return contentRoot(defaultDirectory);
    }

    /// Returns the official launcher's own executable, used to let it perform updates.
    ///
    /// @param contentRoot the game data directory of an official installation
    /// @return the launcher executable, or `null` when it cannot be found
    public static @Nullable Path officialLauncherExecutable(Path contentRoot) {
        // Windows：官启的 launcher.exe 和游戏数据放在同一层
        for (String name : new String[]{"launcher.exe", "launcher"}) {
            Path candidate = contentRoot.resolve(name);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        // macOS：就是 bundle 本身
        Path current = contentRoot;
        for (int i = 0; i < 6 && current != null; i++) {
            if (current.getFileName() != null
                    && current.getFileName().toString().endsWith("WarThunderLauncher.app")) {
                return current;
            }
            current = current.getParent();
        }
        return null;
    }

    /// Returns the directory that actually contains the manifest's relative paths.
    ///
    /// Accepts either the data directory itself or a parent that holds `WarThunder.app`.
    ///
    /// @param gameDirectory candidate directory
    /// @return the content root, or the argument when nothing better is found
    public static Path contentRoot(Path gameDirectory) {
        // 1. 目录本身就是游戏数据目录：目录名是 game，或者直接能看到可执行文件。
        if ("game".equals(String.valueOf(gameDirectory.getFileName()))) {
            return gameDirectory;
        }
        if (looksLikeGameRoot(gameDirectory)) {
            return gameDirectory;
        }
        // 2. macOS：游戏包在 bundle 里。
        Path bundled = gameDirectory.resolve("WarThunder.app/Contents/Resources/game");
        if (Files.isDirectory(bundled)) {
            return bundled;
        }
        // 3. Windows：官启常把游戏放在自己的 game 子目录里。
        Path child = gameDirectory.resolve("game");
        if (Files.isDirectory(child)) {
            return child;
        }
        return gameDirectory;
    }

    /// Whether a directory looks like the root that holds the manifest's relative paths.
    ///
    /// @param directory candidate
    /// @return `true` when the platform executables or the packed archives are present
    private static boolean looksLikeGameRoot(Path directory) {
        return Files.isRegularFile(directory.resolve("win64").resolve("aces.exe"))
                || Files.isRegularFile(directory.resolve("aces.exe"))
                || Files.isRegularFile(directory.resolve("linux64").resolve("aces"))
                || Files.isRegularFile(directory.resolve("mac.zip"))
                || Files.isDirectory(directory.resolve("UserSkins"))
                || Files.isRegularFile(directory.resolve("aces.vromfs.bin"));
    }

    /// Returns the directory to start a game from, given a content root.
    ///
    /// @param contentRoot directory holding the manifest's relative paths
    /// @return the bundle parent for macOS, the content root otherwise
    public static @Nullable Path launchRoot(Path contentRoot) {
        Path current = contentRoot;
        for (int i = 0; i < 6 && current != null; i++) {
            if ("WarThunder.app".equals(String.valueOf(current.getFileName()))) {
                return current.getParent();
            }
            current = current.getParent();
        }
        return null;
    }
}
