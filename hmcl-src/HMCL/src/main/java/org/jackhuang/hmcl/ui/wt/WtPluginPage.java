// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.wt;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.wt.WtLiveClient;
import org.jackhuang.hmcl.wt.WtSettings;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/// Community content browser: search War Thunder Live and install with one click.
///
/// Mirrors the way HMCL installs mods: find the item, press install, and the archive is fetched
/// and unpacked into the game's user content folder.
@NotNullByDefault
public final class WtPluginPage extends VBox {

    private final Path gameDirectory;
    private final WtLiveClient client = new WtLiveClient();
    private final TextField searchBox = new TextField();
    private final ComboBox<String> kind = new ComboBox<>();
    private final VBox results = new VBox(6);
    private final Label status = new Label();
    private final Label notice = new Label();

    /// Whether files are owned by the official launcher, in which case we must not touch them.
    private final boolean reuseMode;

    /// Installs run on their own pool so a slow download never blocks searching.
    private final ExecutorService installPool = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "wt-live-install");
        thread.setDaemon(true);
        return thread;
    });

    private final ExecutorService worker = Executors.newFixedThreadPool(3, runnable -> {
        Thread thread = new Thread(runnable, "wt-live");
        thread.setDaemon(true);
        return thread;
    });

    /// Creates the page.
    ///
    /// @param gameDirectory installation root; archives are unpacked below it
    public WtPluginPage(Path gameDirectory) {
        this.gameDirectory = gameDirectory;
        this.reuseMode = WtSettings.useOfficialInstall()
                && org.jackhuang.hmcl.wt.WtGamePaths.officialGameDirectory().isPresent();
        setSpacing(12);
        setPadding(new Insets(24));

        Label title = new Label("插件");
        title.setStyle("-fx-font-size: 20px; -fx-font-weight: bold;");

        Label hint = new Label("搜索 War Thunder Live 上的涂装与瞄具，一键安装到游戏目录");
        hint.setOpacity(0.65);
        hint.setStyle("-fx-font-size: 11px;");

        kind.getItems().addAll("涂装", "瞄具");
        kind.getSelectionModel().select(0);
        kind.setPrefWidth(100);

        searchBox.setPromptText("输入关键词（留空显示热门）");
        HBox.setHgrow(searchBox, Priority.ALWAYS);

        javafx.scene.control.Button importButton = new javafx.scene.control.Button("导入本地压缩包…");
        importButton.setOnAction(event -> importLocal());

        Button search = new Button("搜索");
        search.setOnAction(event -> runSearch());

        HBox bar = new HBox(10, kind, searchBox, search, importButton);
        bar.setAlignment(Pos.CENTER_LEFT);

        ScrollPane scroll = new ScrollPane(results);
        scroll.setFitToWidth(true);
        VBox.setVgrow(scroll, Priority.ALWAYS);

        status.setOpacity(0.7);

        notice.setText("你已使用官方游戏文件夹进行启动，因权限关系，"
                + "我们将不再提供启动器内置涂装/瞄具一键安装以及更新游戏功能");
        notice.setWrapText(true);
        notice.setStyle("-fx-font-size: 12px; -fx-text-fill: #b07a00;");
        notice.setVisible(reuseMode);
        notice.setManaged(reuseMode);
        importButton.setDisable(reuseMode);

        getChildren().addAll(title, hint, notice, bar, scroll, status);
    }

    private void runSearch() {
        String query = searchBox.getText();
        String content = kind.getSelectionModel().getSelectedIndex() == 1 ? "sight" : "camouflage";
        status.setText("正在搜索…");
        results.getChildren().clear();

        worker.submit(() -> {
            try {
                List<WtLiveClient.Item> items = client.search(content, query, 0);
                Platform.runLater(() -> {
                    status.setText("找到 " + items.size() + " 个结果");
                    for (WtLiveClient.Item item : items) {
                        results.getChildren().add(row(item));
                    }
                });
            } catch (IOException e) {
                Platform.runLater(() -> status.setText(e.getMessage()));
            }
        });
    }

    private HBox row(WtLiveClient.Item item) {
        Label name = new Label(item.title());
        name.setStyle("-fx-font-weight: bold;");
        name.setWrapText(true);

        Label meta = new Label(item.author() + " · " + item.downloads() + " 次下载");
        meta.setOpacity(0.65);
        meta.setStyle("-fx-font-size: 11px;");

        VBox text = new VBox(2, name, meta);
        HBox.setHgrow(text, Priority.ALWAYS);

        Button install = new Button(reuseMode ? "不可用" : "安装");
        install.setDisable(reuseMode);
        install.setOnAction(event -> {
            install.setDisable(true);
            install.setText("安装中…");
            install(item, install);
        });

        javafx.scene.image.ImageView thumb = new javafx.scene.image.ImageView();
        thumb.setFitWidth(96);
        thumb.setFitHeight(54);
        thumb.setPreserveRatio(true);
        // 示例图走 CDN，异步加载，不阻塞列表渲染。
        if (item.preview() != null) {
            thumb.setImage(new javafx.scene.image.Image(item.preview(), true));
        }

        HBox row = new HBox(12, thumb, text, install);
        row.setAlignment(Pos.CENTER_LEFT);
        row.setPadding(new Insets(6, 0, 6, 0));
        return row;
    }

    /// Downloads and unpacks one item.
    private void install(WtLiveClient.Item item, Button button) {
        installPool.submit(() -> {
            Path archive = null;
            try {
                archive = Files.createTempFile("hwtl-live", ".zip");
                final Path tempArchive = archive;
                downloadWithProgress(URI.create(item.download()), tempArchive, item.title());

                String base = item.fileName().toLowerCase(java.util.Locale.ROOT);
                String target = base.contains("sight") ? "UserSights" : "UserSkins";

                // 游戏读取的目录在 bundle 内部；不存在就退回安装根目录，并在界面写明。
                Path contentRoot = org.jackhuang.hmcl.wt.WtGamePaths.resolveContentRoot(gameDirectory);
                Path folder = contentRoot.resolve(target).resolve(stripExtension(item.fileName()));
                Files.createDirectories(folder);
                final Path finalFolder = folder;
                Platform.runLater(() -> status.setText("正在解压到 " + finalFolder));

                unzip(tempArchive, folder);
                Files.deleteIfExists(tempArchive);

                Platform.runLater(() -> {
                    button.setText("已安装");
                    status.setText("已安装到 " + folder);
                });
            } catch (Exception e) {
                if (archive != null) {
                    try {
                        Files.deleteIfExists(archive);
                    } catch (IOException ignored) {
                        // 临时文件清理失败不影响结果
                    }
                }
                Platform.runLater(() -> {
                    button.setDisable(false);
                    button.setText("安装");
                    status.setText("安装失败：" + e.getMessage());
                });
            }
        });
    }

    /// Installs a skin or sight archive the player downloaded by hand.
    ///
    /// Many community sites need a login to download, so the practical workflow is: save the zip
    /// in the browser, then import it here and let the launcher place it correctly.
    private void importLocal() {
        if (reuseMode) {
            status.setText("复用官方安装时不会修改其文件，请先关闭复用");
            return;
        }
        javafx.stage.FileChooser chooser = new javafx.stage.FileChooser();
        chooser.setTitle("选择涂装或瞄具压缩包");
        chooser.getExtensionFilters().add(
                new javafx.stage.FileChooser.ExtensionFilter("ZIP 压缩包", "*.zip"));
        java.io.File file = chooser.showOpenDialog(null);
        if (file == null) {
            return;
        }

        // 按文件名判断是涂装还是瞄具，判断不出来再让用户选。
        String name = file.getName().toLowerCase(java.util.Locale.ROOT);
        String target;
        if (name.contains("sight") || name.contains("瞄具")) {
            target = "UserSights";
        } else if (name.contains("skin") || name.contains("camouflage") || name.contains("涂装")) {
            target = "UserSkins";
        } else {
            javafx.scene.control.ChoiceDialog<String> dialog = new javafx.scene.control.ChoiceDialog<>(
                    "涂装", java.util.List.of("涂装", "瞄具"));
            dialog.setTitle("安装类型");
            dialog.setHeaderText("这个压缩包是涂装还是瞄具？");
            target = "瞄具".equals(dialog.showAndWait().orElse("涂装")) ? "UserSights" : "UserSkins";
        }

        final String folderName = target;
        status.setText("正在导入 " + file.getName() + "…");
        installPool.submit(() -> {
            try {
                Path contentRoot = gameDirectory.resolve("WarThunder.app/Contents/Resources/game");
                if (!Files.isDirectory(contentRoot)) {
                    contentRoot = gameDirectory;
                }
                Path folder = contentRoot.resolve(folderName)
                        .resolve(stripExtension(file.getName()));
                Files.createDirectories(folder);
                unzip(file.toPath(), folder);
                final Path finalFolder = folder;
                Platform.runLater(() -> status.setText("已导入到 " + finalFolder));
            } catch (Exception e) {
                Platform.runLater(() -> status.setText("导入失败：" + e.getMessage()));
            }
        });
    }

    /// Downloads with live progress and a hard timeout so a stalled transfer is visible.
    private void downloadWithProgress(URI uri, Path target, String label) throws IOException {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMinutes(5))
                .header("User-Agent", "Mozilla/5.0 HWTL")
                .GET()
                .build();

        Platform.runLater(() -> status.setText("正在下载 " + label + "…"));
        try {
            HttpResponse<java.io.InputStream> response =
                    client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() / 100 != 2) {
                throw new IOException("HTTP " + response.statusCode());
            }
            long total = response.headers().firstValueAsLong("content-length").orElse(-1);
            try (java.io.InputStream in = response.body();
                 java.io.OutputStream out = Files.newOutputStream(target)) {
                byte[] buffer = new byte[256 * 1024];
                long done = 0;
                long last = 0;
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                    done += read;
                    // 每 2MB 刷一次进度，避免刷屏
                    if (done - last >= 2 * 1024 * 1024) {
                        last = done;
                        final long current = done;
                        Platform.runLater(() -> status.setText(total > 0
                                ? String.format("正在下载 %s… %.1f / %.1f MiB",
                                        label, current / 1048576.0, total / 1048576.0)
                                : String.format("正在下载 %s… %.1f MiB", label, current / 1048576.0)));
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("下载被中断", e);
        }
    }

    private static void download(URI uri, Path target) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMinutes(10))
                .header("User-Agent", "Mozilla/5.0 HWTL")
                .GET()
                .build();
        client.send(request, HttpResponse.BodyHandlers.ofFile(target));
    }

    /// Unpacks a zip, refusing entries that would escape the destination folder.
    private static void unzip(Path archive, Path destination) throws IOException {
        Path root = destination.toAbsolutePath().normalize();
        try (InputStream file = Files.newInputStream(archive);
             ZipInputStream zip = new ZipInputStream(file)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                Path target = root.resolve(entry.getName()).normalize();
                if (!target.startsWith(root)) {
                    // 路径穿越（../）直接拒绝，避免写到游戏目录之外。
                    throw new IOException("压缩包包含非法路径: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }
                Files.createDirectories(target.getParent());
                Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        return base.replaceAll("[\\\\/:*?\"<>|]", "_");
    }
}
