// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.file.Path;

/// System tuning that needs administrator rights.
///
/// Each action raises the normal OS consent dialog (password sheet on macOS, UAC on Windows) and
/// only changes machine-wide preferences. The game's files and process are never touched, so the
/// anti-cheat has nothing to object to.
@NotNullByDefault
public final class WtAdminTuning {

    private WtAdminTuning() {
    }

    /// Applies the privileged tweaks for this platform.
    ///
    /// @param gameDirectory installation directory, used for the Defender/Spotlight exclusions
    public static void apply(Path gameDirectory) {
        if (WtPackFilter.PLATFORM_WINDOWS.equals(WtPackFilter.currentPlatform())) {
            applyWindows(gameDirectory);
        } else if (WtPackFilter.PLATFORM_MACOS.equals(WtPackFilter.currentPlatform())) {
            applyMac(gameDirectory);
        }
    }

    private static void applyWindows(Path gameDirectory) {
        String profile = "HKLM\\SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion\\Multimedia\\SystemProfile";
        // 1. 关闭网络节流：多媒体流不再被系统限速。
        elevateWindows("reg add \"" + profile + "\" /v NetworkThrottlingIndex /t REG_DWORD /d 4294967295 /f");
        // 2. 把 CPU 更偏向当前前台程序（0-100，越小越偏向前台）。
        elevateWindows("reg add \"" + profile + "\" /v SystemResponsiveness /t REG_DWORD /d 10 /f");
        // 3. 把游戏目录排除出 Defender 实时扫描，减少安装/校验时的磁盘争用。
        String path = gameDirectory.toAbsolutePath().toString().replace("'", "''");
        elevateWindows("powershell -NoProfile -Command Add-MpPreference -ExclusionPath '" + path + "'");
    }

    private static void applyMac(Path gameDirectory) {
        // 1. 关闭该目录的 Spotlight 索引，避免游戏读文件时被索引线程抢占磁盘。
        elevateMac("/usr/bin/mdutil -i off '" + gameDirectory.toAbsolutePath() + "'");
        // 2. 释放非活跃内存，给游戏腾出可用物理内存。
        elevateMac("/usr/bin/purge");
    }

    private static void elevateWindows(String command) {
        try {
            new ProcessBuilder("powershell", "-NoProfile", "-Command",
                    "Start-Process -FilePath cmd -ArgumentList '/c " + command + "' -Verb RunAs -Wait")
                    .redirectErrorStream(true).start().waitFor();
        } catch (IOException | InterruptedException ignored) {
            // 用户拒绝授权时跳过
        }
    }

    private static void elevateMac(String shellCommand) {
        try {
            String script = "do shell script \"" + shellCommand.replace("\"", "\\\"")
                    + "\" with administrator privileges";
            new ProcessBuilder("/usr/bin/osascript", "-e", script)
                    .redirectErrorStream(true).start().waitFor();
        } catch (IOException | InterruptedException ignored) {
            // 用户取消输入密码时跳过
        }
    }
}
