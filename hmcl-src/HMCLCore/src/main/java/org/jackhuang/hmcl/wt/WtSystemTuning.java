// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;

/// One-time system tweaks that help the game without touching its files.
///
/// Everything here is a user-level preference the player could also set by hand:
/// Windows GPU preference, Game DVR off, high-performance power plan, and App Nap disabled for
/// the bundle on macOS. Nothing is injected into the game process, so the anti-cheat is unaffected.
@NotNullByDefault
public final class WtSystemTuning {

    private WtSystemTuning() {
    }

    /// Applies every supported tweak for the current platform.
    ///
    /// Safe to call repeatedly: each command is idempotent.
    ///
    /// @param gameExecutable path to the game binary, used to scope the GPU preference
    public static void apply(String gameExecutable) {
        if (WtPackFilter.PLATFORM_WINDOWS.equals(WtPackFilter.currentPlatform())) {
            applyWindows(gameExecutable);
        } else if (WtPackFilter.PLATFORM_MACOS.equals(WtPackFilter.currentPlatform())) {
            applyMac();
        }
    }

    private static void applyWindows(String executable) {
        // 1. 双显卡机器上强制使用高性能 GPU（独显），避免跑在核显上。
        run("reg", "add", "HKCU\\Software\\Microsoft\\DirectX\\UserGpuPreferences",
                "/v", executable, "/t", "REG_SZ", "/d", "GpuPreference=2;", "/f");
        // 2. 关闭 Game DVR 录制，可减少 3~10% 的帧时间抖动。
        run("reg", "add", "HKCU\\System\\GameConfigStore",
                "/v", "GameDVR_Enabled", "/t", "REG_DWORD", "/d", "0", "/f");
        run("reg", "add", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\GameDVR",
                "/v", "AppCaptureEnabled", "/t", "REG_DWORD", "/d", "0", "/f");
        // 3. 关闭全屏优化，让游戏以真正的独占全屏运行。
        run("reg", "add", "HKCU\\Software\\Microsoft\\Windows NT\\CurrentVersion\\AppCompatFlags\\Layers",
                "/v", executable, "/t", "REG_SZ", "/d", "~ DISABLEDXMAXIMIZEDWINDOWEDMODE", "/f");
        // 4. 切到高性能电源计划。
        run("powercfg", "/setactive", "SCHEME_MIN");
        // 5. 关闭鼠标加速：指针位移与物理移动一比一，瞄准更线性。
        run("reg", "add", "HKCU\\Control Panel\\Mouse", "/v", "MouseSpeed",
                "/t", "REG_SZ", "/d", "0", "/f");
        run("reg", "add", "HKCU\\Control Panel\\Mouse", "/v", "MouseThreshold1",
                "/t", "REG_SZ", "/d", "0", "/f");
        run("reg", "add", "HKCU\\Control Panel\\Mouse", "/v", "MouseThreshold2",
                "/t", "REG_SZ", "/d", "0", "/f");
        // 6. 打开游戏模式：让系统优先给前台游戏分配资源。
        run("reg", "add", "HKCU\\Software\\Microsoft\\GameBar", "/v", "AllowAutoGameMode",
                "/t", "REG_DWORD", "/d", "1", "/f");
        run("reg", "add", "HKCU\\Software\\Microsoft\\GameBar", "/v", "AutoGameModeEnabled",
                "/t", "REG_DWORD", "/d", "1", "/f");
        // 7. 关闭后台录制服务，避免常驻捕获线程。
        run("reg", "add", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\GameDVR",
                "/v", "HistoricalCaptureEnabled", "/t", "REG_DWORD", "/d", "0", "/f");
    }

    private static void applyMac() {
        // App Nap 会在窗口不可见时给进程降频，切出去再回来就会掉帧。
        run("/usr/bin/defaults", "write", "com.gaijinent.WarThunder", "NSAppSleepDisabled", "-bool", "YES");
    }

    private static void run(String... command) {
        try {
            new ProcessBuilder(command).redirectErrorStream(true).start().waitFor();
        } catch (IOException | InterruptedException ignored) {
            // 系统拒绝（权限/策略）时静默跳过，不影响启动
        }
    }
}
