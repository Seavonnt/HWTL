// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.prefs.Preferences;

/// User preferences that are specific to War Thunder downloading.
///
/// Kept separate from the inherited launcher settings because these knobs only make sense for
/// this product; storing them in the system preference store keeps them out of the shared
/// configuration file that the inherited code also writes.
@NotNullByDefault
public final class WtSettings {

    /// Preference key for the number of concurrent peer connections.
    private static final String KEY_THREADS = "download.threads";

    /// Preference key for wiping the game directory before a fresh install.
    private static final String KEY_AUTO_CLEAR = "download.autoClear";

    /// Lowest allowed connection count.
    public static final int MIN_THREADS = 1;

    /// Highest allowed connection count.
    public static final int MAX_THREADS = 256;

    /// Default connection count, chosen because the swarm tolerates it without starving peers.
    public static final int DEFAULT_THREADS = 192;

    /// Preference key for the user-chosen background image.
    private static final String KEY_BACKGROUND = "appearance.background";

    /// Preference key for enabling the built-in peer-to-peer downloader.
    private static final String KEY_P2P = "download.p2p";

    /// Preference key remembering that the permission guide was already shown.
    private static final String KEY_PERMISSION_SHOWN = "ui.permissionShown";

    /// Preference key for using the official launcher as the download engine.
    private static final String KEY_OFFICIAL_ENGINE = "download.officialEngine";

    /// Preference key listing extra game directories the player may launch from.
    private static final String KEY_LAUNCH_PATHS = "launch.paths";

    /// Preference key for reusing an official launcher installation.
    private static final String KEY_USE_OFFICIAL = "install.useOfficial";

    /// Preference key holding a manually chosen official game directory.
    private static final String KEY_OFFICIAL_DIR = "install.officialDir";

    /// Preference key for the game process priority level.
    private static final String KEY_PRIORITY = "launch.priority";

    /// Preference key for system-level tuning during play.
    private static final String KEY_SYSTEM_TUNING = "launch.systemTuning";

    /// Preference key remembering that the privileged tweaks already ran.
    private static final String KEY_ADMIN_APPLIED = "launch.adminApplied";

    /// Preference key for privileged tuning.
    private static final String KEY_ADMIN_TUNING = "launch.adminTuning";

    /// Lowest priority level.
    public static final int PRIORITY_LOWEST = 0;

    /// Default, balanced priority level.
    public static final int PRIORITY_NORMAL = 2;

    /// Highest priority level.
    public static final int PRIORITY_HIGHEST = 4;

    /// Preference key for the custom default game directory.
    private static final String KEY_GAME_PATH = "game.path";

    private static final Preferences PREFS = Preferences.userNodeForPackage(WtSettings.class);

    private WtSettings() {
    }

    /// Returns how many peer connections a download may open at once.
    ///
    /// @return the configured value, clamped to the supported range
    public static int threads() {
        int value = PREFS.getInt(KEY_THREADS, DEFAULT_THREADS);
        return Math.max(MIN_THREADS, Math.min(MAX_THREADS, value));
    }

    /// Stores the connection count.
    ///
    /// @param value desired count, clamped to the supported range
    public static void setThreads(int value) {
        PREFS.putInt(KEY_THREADS, Math.max(MIN_THREADS, Math.min(MAX_THREADS, value)));
    }

    /// Whether a fresh install should delete the previous game files first.
    ///
    /// This never applies to an update: updating keeps the existing files so only the changed
    /// pieces are fetched.
    ///
    /// @return `true` when the option is enabled
    public static boolean autoClear() {
        return PREFS.getBoolean(KEY_AUTO_CLEAR, false);
    }

    /// Stores the auto-clear option.
    ///
    /// @param value whether to wipe the game directory before a fresh install
    public static void setAutoClear(boolean value) {
        PREFS.putBoolean(KEY_AUTO_CLEAR, value);
    }

    /// Returns the user-chosen background image, if any.
    ///
    /// @return absolute path, or `null` when the default look is used
    public static @Nullable String backgroundImage() {
        String value = PREFS.get(KEY_BACKGROUND, "");
        return value.isBlank() ? null : value;
    }

    /// Stores the background image choice.
    ///
    /// @param path absolute path, or `null` to reset
    public static void setBackgroundImage(@Nullable String path) {
        if (path == null || path.isBlank()) {
            PREFS.remove(KEY_BACKGROUND);
        } else {
            PREFS.put(KEY_BACKGROUND, path);
        }
    }

    /// Whether the built-in peer-to-peer downloader may be used.
    ///
    /// Disabled by default: the official engine reaches Gaijin's CDN at full speed, while the
    /// built-in client is limited to whatever the swarm offers.
    ///
    /// @return `true` when the fallback downloader is allowed
    public static boolean p2pEnabled() {
        return PREFS.getBoolean(KEY_P2P, false);
    }

    /// Stores the peer-to-peer fallback setting.
    ///
    /// @param value whether to allow the built-in downloader
    public static void setP2pEnabled(boolean value) {
        PREFS.putBoolean(KEY_P2P, value);
    }

    /// Whether the permission guide was already shown.
    ///
    /// @return `true` when the player has seen it
    public static boolean permissionGuideShown() {
        return PREFS.getBoolean(KEY_PERMISSION_SHOWN, false);
    }

    /// Records that the permission guide was shown.
    ///
    /// @param value whether it was shown
    public static void setPermissionGuideShown(boolean value) {
        PREFS.putBoolean(KEY_PERMISSION_SHOWN, value);
    }

    /// Whether the official launcher may be used as the download engine.
    ///
    /// Off by default: measurements showed its CDN is not faster than the built-in client on
    /// some networks, and it drags in extra permissions, a visible Dock icon and a licensing
    /// boundary. Kept as an option because on a healthy network it is much faster.
    ///
    /// @return `true` when the official engine is allowed
    public static boolean officialEngineEnabled() {
        return PREFS.getBoolean(KEY_OFFICIAL_ENGINE, false);
    }

    /// Stores the official-engine preference.
    ///
    /// @param value whether to allow using the official launcher
    public static void setOfficialEngineEnabled(boolean value) {
        PREFS.putBoolean(KEY_OFFICIAL_ENGINE, value);
    }

    /// Returns the extra launch directories, one per line, excluding the default one.
    ///
    /// @return saved paths, possibly empty
    public static java.util.List<String> launchPaths() {
        String raw = PREFS.get(KEY_LAUNCH_PATHS, "");
        java.util.List<String> result = new java.util.ArrayList<>();
        for (String line : raw.split("\n")) {
            if (!line.isBlank()) {
                result.add(line.trim());
            }
        }
        return result;
    }

    /// Adds a launch directory.
    ///
    /// @param path directory to remember
    public static void addLaunchPath(String path) {
        java.util.List<String> paths = launchPaths();
        if (!paths.contains(path)) {
            paths.add(path);
            PREFS.put(KEY_LAUNCH_PATHS, String.join("\n", paths));
        }
    }

    /// Removes a launch directory.
    ///
    /// @param path directory to forget
    public static void removeLaunchPath(String path) {
        java.util.List<String> paths = launchPaths();
        paths.remove(path);
        PREFS.put(KEY_LAUNCH_PATHS, String.join("\n", paths));
    }

    /// Whether an existing official installation may be reused.
    ///
    /// @return `true` when the player allowed reading another launcher's files
    public static boolean useOfficialInstall() {
        return PREFS.getBoolean(KEY_USE_OFFICIAL, false);
    }

    /// Stores the official-installation preference.
    ///
    /// @param value whether to reuse it
    public static void setUseOfficialInstall(boolean value) {
        PREFS.putBoolean(KEY_USE_OFFICIAL, value);
    }

    /// Returns the manually chosen official game directory.
    ///
    /// @return the path, or `null` when the player never picked one
    public static @Nullable String officialGameDir() {
        String value = PREFS.get(KEY_OFFICIAL_DIR, "");
        return value.isBlank() ? null : value;
    }

    /// Stores the manually chosen official game directory.
    ///
    /// @param path directory, or `null` to clear
    public static void setOfficialGameDir(@Nullable String path) {
        if (path == null || path.isBlank()) {
            PREFS.remove(KEY_OFFICIAL_DIR);
        } else {
            PREFS.put(KEY_OFFICIAL_DIR, path);
        }
    }

    /// Whether the game should be started with a raised scheduling priority.
    ///
    /// This only changes how the OS shares CPU time when the machine is busy; it does not and
    /// cannot give the game extra threads or GPU time.
    ///
    /// @return `true` when the priority boost is enabled
    public static int priority() {
        int value = PREFS.getInt(KEY_PRIORITY, PRIORITY_NORMAL);
        return Math.max(PRIORITY_LOWEST, Math.min(PRIORITY_HIGHEST, value));
    }

    /// Stores the priority preference.
    ///
    /// @param value whether to raise the game's priority
    public static void setPriority(int value) {
        PREFS.putInt(KEY_PRIORITY,
                Math.max(PRIORITY_LOWEST, Math.min(PRIORITY_HIGHEST, value)));
    }

    /// Whether system-level tuning is enabled.
    ///
    /// Covers only things an external launcher can legitimately do: keeping the machine awake,
    /// stopping App Nap from throttling the game, and reserving the first CPU core on Windows.
    ///
    /// @return `true` when tuning is enabled
    public static boolean systemTuning() {
        return PREFS.getBoolean(KEY_SYSTEM_TUNING, false);
    }

    /// Stores the system-tuning preference.
    ///
    /// @param value whether to enable it
    public static void setSystemTuning(boolean value) {
        PREFS.putBoolean(KEY_SYSTEM_TUNING, value);
    }

    /// Whether privileged system tuning is enabled.
    ///
    /// @return `true` when the player allowed the administrator-level tweaks
    public static boolean adminTuning() {
        return PREFS.getBoolean(KEY_ADMIN_TUNING, false);
    }

    /// Stores the privileged-tuning preference.
    ///
    /// @param value whether to enable it
    public static void setAdminTuning(boolean value) {
        PREFS.putBoolean(KEY_ADMIN_TUNING, value);
    }

    /// Whether the privileged tweaks already ran once.
    ///
    /// @return `true` when they were applied successfully before
    public static boolean adminTuningApplied() {
        return PREFS.getBoolean(KEY_ADMIN_APPLIED, false);
    }

    /// Records that the privileged tweaks ran.
    ///
    /// @param value whether they were applied
    public static void setAdminTuningApplied(boolean value) {
        PREFS.putBoolean(KEY_ADMIN_APPLIED, value);
    }

    /// Whether the launcher should force JavaFX onto the GPU pipeline.
    public static boolean gpuAcceleration() {
        return PREFS.getBoolean("ui.gpu", true);
    }

    /// Stores the GPU rendering preference.
    public static void setGpuAcceleration(boolean enabled) {
        PREFS.putBoolean("ui.gpu", enabled);
    }

    /// Returns the configured default game directory.
    ///
    /// @param fallback directory used when the player never changed it
    /// @return the directory to install into and launch from
    public static java.nio.file.Path gameDirectory(java.nio.file.Path fallback) {
        String custom = PREFS.get(KEY_GAME_PATH, "");
        if (custom.isBlank()) {
            return fallback;
        }
        try {
            return java.nio.file.Path.of(custom);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /// Stores the default game directory.
    ///
    /// @param path directory, or `null` to restore the built-in one
    public static void setGameDirectory(@Nullable String path) {
        if (path == null || path.isBlank()) {
            PREFS.remove(KEY_GAME_PATH);
        } else {
            PREFS.put(KEY_GAME_PATH, path);
        }
    }

    /// Returns the raw configured path, if any.
    ///
    /// @return the saved path or `null`
    public static @Nullable String rawGameDirectory() {
        String value = PREFS.get(KEY_GAME_PATH, "");
        return value.isBlank() ? null : value;
    }
}
