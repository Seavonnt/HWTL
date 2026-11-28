// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Reads and writes the game's `config.blk`.
///
/// The file is a small nested key/value format, one entry per line:
///
/// ```text
/// graphicsQuality:t="high"
/// video{
///   mode:t="fullscreen"
///   vsync:b=yes
/// }
/// ```
///
/// Editing is line based on purpose: the game owns this file and writes plenty of keys this
/// launcher does not understand, so unknown lines and their order are preserved verbatim.
@NotNullByDefault
public final class WtGameConfig {

    /// File name inside the game directory.
    public static final String FILE_NAME = "config.blk";

    /// Matches one `key:type=value` line and captures its parts.
    private static final Pattern ENTRY = Pattern.compile(
            "^(\\s*)([A-Za-z0-9_]+):([a-zA-Z])=(.*)$");

    private WtGameConfig() {
    }

    /// Returns the config file inside a game directory.
    ///
    /// @param gameDirectory the installation root
    /// @return the path, which may not exist yet
    public static Path file(Path gameDirectory) {
        return gameDirectory.resolve(FILE_NAME);
    }

    /// Reads one value.
    ///
    /// @param gameDirectory installation root
    /// @param section       section name, or `null` for the top level
    /// @param key           entry name
    /// @return the raw value with quotes stripped, or `null` when absent
    public static @Nullable String get(Path gameDirectory, @Nullable String section, String key) {
        Path file = file(gameDirectory);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            String current = "";
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.endsWith("{")) {
                    current = trimmed.substring(0, trimmed.length() - 1).trim();
                    continue;
                }
                if (trimmed.equals("}")) {
                    current = "";
                    continue;
                }
                Matcher matcher = ENTRY.matcher(line);
                if (matcher.matches() && matches(current, section) && matcher.group(2).equals(key)) {
                    return stripQuotes(matcher.group(4).trim());
                }
            }
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    /// Writes one value, preserving every other line.
    ///
    /// @param gameDirectory installation root
    /// @param section       section name, or `null` for the top level
    /// @param key           entry name
    /// @param type          value type: `t` string, `b` boolean, `i` integer
    /// @param value         new value without quotes
    /// @throws IOException if the file cannot be read or written
    public static void set(Path gameDirectory, @Nullable String section, String key,
                           char type, String value) throws IOException {
        Path file = file(gameDirectory);
        List<String> lines = Files.isRegularFile(file)
                ? new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8))
                : new ArrayList<>();

        String rendered = switch (type) {
            case 'b' -> key + ":b=" + value;
            case 'i' -> key + ":i=" + value;
            default -> key + ":t=\"" + value + "\"";
        };

        // 先尝试在目标 section 内替换已有键。
        String current = "";
        int sectionStart = -1;
        int sectionEnd = -1;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String trimmed = line.trim();
            if (trimmed.endsWith("{")) {
                current = trimmed.substring(0, trimmed.length() - 1).trim();
                if (matches(current, section)) {
                    sectionStart = i;
                }
                continue;
            }
            if (trimmed.equals("}")) {
                if (matches(current, section) && sectionStart >= 0 && sectionEnd < 0) {
                    sectionEnd = i;
                }
                current = "";
                continue;
            }
            Matcher matcher = ENTRY.matcher(line);
            if (matcher.matches() && matches(current, section) && matcher.group(2).equals(key)) {
                lines.set(i, matcher.group(1) + rendered);
                Files.write(file, lines, StandardCharsets.UTF_8);
                return;
            }
        }

        // 没找到：插到对应 section 的右花括号前，没有 section 就追加到末尾。
        if (section == null) {
            lines.add(rendered);
        } else if (sectionEnd >= 0) {
            lines.add(sectionEnd, "  " + rendered);
        } else {
            lines.add(section + "{");
            lines.add("  " + rendered);
            lines.add("}");
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    private static boolean matches(String current, @Nullable String section) {
        return section == null ? current.isEmpty() : current.equals(section);
    }

    private static String stripQuotes(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }
}
