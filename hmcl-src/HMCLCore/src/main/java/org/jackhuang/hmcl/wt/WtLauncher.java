// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/// Starts the installed War Thunder client.
///
/// The launch layout differs per platform, and the differences are not cosmetic:
///
/// - **macOS** ships the game as a `.app` bundle that has to be assembled from the `mac*.zip`
///   payloads, so the launcher starts the bundle rather than a bare executable.
/// - **Windows** starts `win64/aces.exe`.
/// - **Linux** starts `linux64/aces`.
///
/// The official launcher passes `-forcestart` to skip the in-game "already running" check, and
/// optionally `-add_file_to_report` so the launcher log is attached to in-game crash reports.
/// Authentication happens inside the game, so no credentials are passed here.
@NotNullByDefault
public final class WtLauncher {

    /// Argument that tells the client to start immediately.
    public static final String ARG_FORCE_START = "-forcestart";

    /// Argument that attaches a launcher log to in-game crash reports.
    public static final String ARG_REPORT_FILE = "-add_file_to_report";

    /// Directory name of the game bundle on macOS.
    public static final String MACOS_BUNDLE = "WarThunder.app";

    private WtLauncher() {
    }

    /// Returns the path the launcher should start for a platform.
    ///
    /// @param platform `yup.tags` platform key
    /// @param root     installation directory
    /// @return the executable or bundle path, which may not exist yet
    public static Path executableFor(String platform, Path root) {
        Path direct = platform.equals(WtPackFilter.PLATFORM_MACOS)
                ? root.resolve(MACOS_BUNDLE)
                : platform.equals(WtPackFilter.PLATFORM_WINDOWS)
                        ? root.resolve("win64").resolve("aces.exe")
                        : root.resolve("linux64").resolve("aces");
        if (Files.exists(direct)) {
            return direct;
        }

        // 复用已有安装：官方启动器把游戏放在自己的 bundle 里，目录结构和我们不同，
        // 所以往上层找几级，命中谁就用谁。
        Path base = platform.equals(WtPackFilter.PLATFORM_MACOS)
                ? Path.of(MACOS_BUNDLE)
                : platform.equals(WtPackFilter.PLATFORM_WINDOWS)
                        ? Path.of("win64", "aces.exe")
                        : Path.of("linux64", "aces");

        Path current = root.toAbsolutePath();
        for (int depth = 0; depth < 5 && current != null; depth++) {
            Path candidate = current.resolve(base);
            if (Files.exists(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        return direct;
    }

    /// Returns the installation directory that owns an executable.
    private static Path installationRootFor(Path executable) {
        Path parent = executable.getParent();
        return parent != null ? parent : executable;
    }

    /// Builds the command that starts the client.
    ///
    /// @param platform `yup.tags` platform key
    /// @param root     installation directory
    /// @param logFile  launcher log to attach to crash reports, or `null`
    /// @return the command line, ready for [ProcessBuilder]
    /// @throws IOException if the client is not installed
    public static List<String> buildCommand(String platform, Path root, @Nullable Path logFile)
            throws IOException {
        Path executable = executableFor(platform, root);
        if (!Files.exists(executable)) {
            throw new IOException("客户端尚未安装: " + executable);
        }

        List<String> command = new ArrayList<>();
        int priority = WtSettings.priority();
        boolean tuning = WtSettings.systemTuning();
        if (WtSettings.adminTuning() && !WtSettings.adminTuningApplied()) {
            // 只在第一次弹授权框，之后不再打扰。
            WtSystemTuning.apply(executable.toString());
            WtAdminTuning.apply(installationRootFor(executable));
            WtSettings.setAdminTuningApplied(true);
        }
        if (tuning) {
            // 只在开启时应用一次系统级偏好，全部是用户本就能手动设置的项。
            WtSystemTuning.apply(executable.toString());
        }

        // macOS：caffeinate 阻止 App Nap 与系统休眠，避免游戏在后台被降频。
        if (tuning && WtPackFilter.PLATFORM_MACOS.equals(platform)) {
            command.add("/usr/bin/caffeinate");
            command.add("-dims");
        }

        // 非默认档位时直接执行可执行文件：优先级要作用在游戏进程上，
        // 套一层 `open` 只会改到 open 自己。
        if (priority != WtSettings.PRIORITY_NORMAL
                && WtPackFilter.PLATFORM_WINDOWS.equals(platform)) {
            String flag = switch (priority) {
                case 0 -> "/low";
                case 1 -> "/belownormal";
                case 3 -> "/abovenormal";
                default -> "/high";
            };
            command.add("cmd");
            command.add("/c");
            command.add("start");
            command.add("\"\"");
            command.add(flag);
            if (WtSettings.adminTuning() && !WtSettings.adminTuningApplied()) {
            // 只在第一次弹授权框，之后不再打扰。
            WtSystemTuning.apply(executable.toString());
            WtAdminTuning.apply(installationRootFor(executable));
            WtSettings.setAdminTuningApplied(true);
        }
        if (tuning) {
                // 前两个核心留给系统，游戏用其余核心，减少调度争抢。
                int cores = Runtime.getRuntime().availableProcessors();
                if (cores > 2) {
                    long mask = ((1L << cores) - 1) & ~0b11L;
                    command.add("/affinity");
                    command.add(Long.toHexString(mask));
                }
            }
            command.add("\"" + executable + "\"");
            command.add(ARG_FORCE_START);
            return List.copyOf(command);
        }

        if (WtPackFilter.PLATFORM_MACOS.equals(platform)) {
            // `open` starts the bundle the way Finder would, which is what the game expects.
            command.add("/usr/bin/open");
            command.add("-a");
            command.add(executable.toString());
            command.add("--args");
        } else {
            command.add(executable.toString());
        }

        command.add(ARG_FORCE_START);
        if (logFile != null) {
            command.add(ARG_REPORT_FILE);
            command.add(logFile.toAbsolutePath().toString());
        }
        return List.copyOf(command);
    }

    /// Starts the client and returns the process.
    ///
    /// On macOS the returned process is `open`, which exits as soon as the bundle is started;
    /// on the other platforms it is the game itself.
    ///
    /// @param platform `yup.tags` platform key
    /// @param root     installation directory
    /// @param logFile  launcher log to attach, or `null`
    /// @return the started process
    /// @throws IOException if the client is not installed or cannot be started
    public static Process launch(String platform, Path root, @Nullable Path logFile) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(buildCommand(platform, root, logFile));
        builder.directory(root.toFile());
        return builder.start();
    }
}
