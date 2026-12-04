// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.setting.StyleSheets;
import org.jackhuang.hmcl.ui.wt.WtRootPage;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

/// Entry point of the launcher.
///
/// Starts with the War Thunder page instead of the inherited Minecraft shell: this product only
/// manages one game, so there is nothing to choose between on startup.
///
/// The manifest is refreshed from the update service before the page appears, because every
/// size and file list on the page comes from it. A cached copy is used when the network is
/// unavailable, so a previously installed client can still be started offline.
@NotNullByDefault
public final class HWTLMain extends Application {

    /// Subdirectory of the user data directory that holds the manifest and the client.
    public static final String DATA_DIRECTORY = "HWTL";

    /// Cached manifest file name.
    public static final String MANIFEST_FILE = "warthunder.yup";

    @Override
    public void start(javafx.stage.Stage stage) {
        // 复用继承来的主题/装饰器，必须先初始化配置系统，否则皮肤读取设置会抛错。
        try {
            SettingsManager.init();
        } catch (Exception e) {
            new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.ERROR,
                    "初始化配置失败: " + e.getMessage()).showAndWait();
            return;
        }

        Label message = new Label("正在获取游戏清单…");
        VBox box = new VBox(message);
        box.setAlignment(Pos.CENTER);
        StackPane root = new StackPane(box);

        Scene scene = new Scene(root, 960, 640);
        // 注入继承来的样式表，否则界面是 JavaFX 原生外观。
        StyleSheets.init(scene);
        stage.setTitle("Hello War Thunder Launcher");
        stage.setScene(scene);
        stage.show();

        Path home = dataDirectory();
        Path cached = home.resolve(MANIFEST_FILE);

        // 先用本地缓存立刻把界面画出来，别让用户盯着空白等网络。
        try {
            if (Files.isRegularFile(cached)) {
                YupManifest cachedManifest = YupManifest.parse(cached);
                root.getChildren().setAll(new WtRootPage(cachedManifest, WtSettings.gameDirectory(home.resolve("Game"))));
            }
        } catch (Exception ignored) {
            // 缓存损坏就让后台流程重新拉一份
        }

        // 每次刷新都会复用这段逻辑：启动时一次，之后每 10 分钟一次。
        Runnable refresh = () -> {
            try {
                Files.createDirectories(home);
                Path manifestFile = loadOrFetchManifest(home);
                YupManifest manifest = YupManifest.parse(manifestFile);
                Path game = WtSettings.gameDirectory(home.resolve("Game"));
                Platform.runLater(() -> {
                    // 只跳过"版本没变"的重建：版本变了必须换页面，
                    // 否则会拿旧 torrent 名拼 URL，全部 404 后卡在 P2P。
                    if (root.getChildren().size() == 1
                            && root.getChildren().get(0) instanceof WtRootPage current
                            && current.manifestVersion().equals(manifest.version())) {
                        return;
                    }
                    root.getChildren().setAll(new WtRootPage(manifest, game));
                });
            } catch (Exception ignored) {
                // 后台刷新失败不影响使用，界面继续用当前清单
            }
        };

        // 定时复查：游戏发新版后不需要重启启动器才能拿到新清单。
        java.util.concurrent.ScheduledExecutorService scheduler =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "wt-manifest-refresh");
                    thread.setDaemon(true);
                    return thread;
                });
        scheduler.scheduleWithFixedDelay(refresh, 10, 10, java.util.concurrent.TimeUnit.MINUTES);
        stage.setOnHidden(event -> scheduler.shutdownNow());

        Thread loader = new Thread(() -> {
            try {
                Files.createDirectories(home);
                Path manifestFile = loadOrFetchManifest(home);
                YupManifest manifest = YupManifest.parse(manifestFile);
                Path game = WtSettings.gameDirectory(home.resolve("Game"));
                Platform.runLater(() -> {
                    // 只跳过"版本没变"的重建：版本变了必须换页面，
                    // 否则会拿旧 torrent 名拼 URL，全部 404 后卡在 P2P。
                    if (root.getChildren().size() == 1
                            && root.getChildren().get(0) instanceof WtRootPage current
                            && current.manifestVersion().equals(manifest.version())) {
                        return;
                    }
                    root.getChildren().setAll(new WtRootPage(manifest, game));
                });
            } catch (Exception e) {
                if (root.getChildren().size() == 1 && root.getChildren().get(0) instanceof WtRootPage) {
                    return;
                }
                Platform.runLater(() -> message.setText(
                        "获取游戏清单失败：\n" + e.getMessage() + "\n\n请检查网络后重启"));
            }
        }, "wt-manifest");
        loader.setDaemon(true);
        loader.start();

        Thread guide = new Thread(() -> promptForPermissionOnce(stage), "wt-permission");
        guide.setDaemon(true);
        guide.start();
    }

    /// Shows the one-time permission guide when macOS blocks hiding the official launcher.
    ///
    /// Hiding another application's window goes through System Events, which macOS only allows
    /// after the player grants Accessibility / App Management. Without it the official launcher
    /// still downloads, but its window stays visible.
    ///
    /// @param stage the main window, used as the dialog owner
    private static void promptForPermissionOnce(javafx.stage.Stage stage) {
        if (WtSettings.permissionGuideShown() || hasAutomationPermission()) {
            return;
        }
        WtSettings.setPermissionGuideShown(true);

        Platform.runLater(() -> {
            javafx.scene.control.ButtonType open = new javafx.scene.control.ButtonType("前往设置");
            javafx.scene.control.ButtonType later = new javafx.scene.control.ButtonType("稍后", javafx.scene.control.ButtonBar.ButtonData.CANCEL_CLOSE);
            javafx.scene.control.Alert alert = new javafx.scene.control.Alert(
                    javafx.scene.control.Alert.AlertType.INFORMATION,
                    "HWTL 会借助官方启动器完成游戏下载，以获得官方 CDN 的速度和稳定性。\n\n"
                            + "为了在下载时隐藏官方启动器窗口，需要授予控制权限：\n"
                            + "系统设置 → 隐私与安全性 → 辅助功能 / App 管理 → 勾选 HWTL\n\n"
                            + "不授权也能正常下载，只是官方启动器窗口会显示出来。",
                    open, later);
            alert.setHeaderText("启用后台下载");
            alert.initOwner(stage);
            if (alert.showAndWait().orElse(later) == open) {
                runQuietly("/usr/bin/open",
                        "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility");
            }
        });
    }

    /// Checks whether AppleScript may control other applications.
    ///
    /// @return `true` when the permission has already been granted
    private static boolean hasAutomationPermission() {
        try {
            Process process = new ProcessBuilder("/usr/bin/osascript", "-e",
                    "tell application \"System Events\" to get name of first process")
                    .redirectErrorStream(true).start();
            boolean finished = process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            return finished && process.exitValue() == 0;
        } catch (Exception e) {
            return true; // 探测失败时不要打扰用户
        }
    }

    private static void runQuietly(String... command) {
        try {
            new ProcessBuilder(command).redirectErrorStream(true).start().waitFor();
        } catch (Exception ignored) {
            // 系统设置打不开也不影响使用
        }
    }

    /// Returns the directory that holds the manifest and the installed client.
    ///
    /// @return the absolute data directory, which may not exist yet
    public static Path dataDirectory() {
        String home = System.getProperty("user.home", ".");
        if (System.getProperty("os.name", "").toLowerCase().contains("mac")) {
            return Path.of(home, "Library", "Application Support", DATA_DIRECTORY);
        }
        String appData = System.getenv("APPDATA");
        return appData != null && !appData.isBlank()
                ? Path.of(appData, DATA_DIRECTORY)
                : Path.of(home, DATA_DIRECTORY);
    }

    /// Returns a usable manifest, fetching a fresh one when possible.
    ///
    /// A cached manifest is preferred when the download fails, so the launcher still works
    /// offline with an already installed client.
    ///
    /// @param home the data directory
    /// @return the manifest file on disk
    /// @throws IOException if neither a fresh nor a cached manifest is available
    private static Path loadOrFetchManifest(Path home) throws IOException {
        Path cached = home.resolve(MANIFEST_FILE);

        // 先只问远程清单的哈希（一次重定向，几百毫秒），和本地缓存比对。
        // 一致就直接用缓存，避免每次启动都重新下 9.9 MB。
        String remoteHash = remoteManifestHash();
        if (remoteHash != null && Files.isRegularFile(cached) && remoteHash.equals(sha1Of(cached))) {
            return cached;
        }

        try {
            byte[] content = fetch(WtRepository.manifestUri(WtRepository.PROJECT, null));
            if (remoteHash != null && !remoteHash.equals(sha1Of(content))) {
                throw new IOException("清单校验失败");
            }
            Files.write(cached, content);
            return cached;
        } catch (IOException e) {
            if (Files.isRegularFile(cached)) {
                return cached;
            }
            throw e;
        }
    }

    /// Asks the update service which manifest is current, without downloading it.
    ///
    /// The endpoint answers with a redirect whose file name is the manifest's own SHA-1.
    ///
    /// @return the hex hash, or `null` when it cannot be determined
    private static String remoteManifestHash() {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();
            HttpRequest request = HttpRequest.newBuilder(
                            WtRepository.manifestUri(WtRepository.PROJECT, null))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "HWTL")
                    .GET()
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            String location = response.headers().firstValue("location").orElse("");
            int slash = location.lastIndexOf('/');
            String name = slash >= 0 ? location.substring(slash + 1) : location;
            if (name.endsWith(".yup") && name.length() > 44) {
                return name.substring(0, 40);
            }
            return null;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }

    /// Computes the SHA-1 of a file.
    ///
    /// @param file the file
    /// @return lowercase hex digest
    /// @throws IOException if it cannot be read
    private static String sha1Of(Path file) throws IOException {
        return sha1Of(Files.readAllBytes(file));
    }

    /// Computes the SHA-1 of a byte array.
    ///
    /// @param content the bytes
    /// @return lowercase hex digest
    private static String sha1Of(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(content));
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    /// Downloads a URL, following redirects.
    ///
    /// @param uri the metadata endpoint
    /// @return the response body
    /// @throws IOException if the request fails or returns a non-200 status
    private static byte[] fetch(URI uri) throws IOException {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMinutes(3))
                .header("User-Agent", "HWTL")
                .GET()
                .build();
        try {
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new IOException("HTTP " + response.statusCode() + " from " + uri.getHost());
            }
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("请求被中断", e);
        }
    }

    /// Verifies a manifest against its content hash.
    ///
    /// @param content the raw manifest
    /// @param expected lowercase hex SHA-1
    /// @return `true` when the bytes hash to [#expected]
    public static boolean verify(byte[] content, @Nullable String expected) {
        if (expected == null || expected.length() != 40) {
            return false;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(content);
            return HexFormat.of().formatHex(digest).equals(expected);
        } catch (NoSuchAlgorithmException e) {
            return false;
        }
    }

    /// Launches the application.
    ///
    /// @param args ignored
    public static void main(String[] args) {
        // JavaFX 渲染管线在 toolkit 初始化时定死，属性必须提前设置。
        if (WtSettings.gpuAcceleration()) {
            System.setProperty("prism.forceGPU", "true");
            System.setProperty("prism.order", "es2,sw");
            System.setProperty("prism.vsync", "true");
            System.setProperty("prism.allowhidpi", "true");
            System.setProperty("javafx.animation.fullspeed", "true");
        } else {
            System.setProperty("prism.order", "sw");
        }
        launch(args);
    }
}
