// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.wt;

import com.jfoenix.controls.JFXButton;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.RadioButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.wt.WtClientType;
import org.jackhuang.hmcl.wt.WtDownloader;
import org.jackhuang.hmcl.wt.WtGamePaths;
import org.jackhuang.hmcl.wt.WtInstaller;
import org.jackhuang.hmcl.wt.WtLauncher;
import org.jackhuang.hmcl.wt.WtPackFilter;
import org.jackhuang.hmcl.wt.WtRepository;
import org.jackhuang.hmcl.wt.WtSettings;
import org.jackhuang.hmcl.wt.YupManifest;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/// The War Thunder page: pick a client type, download it, start it.
///
/// Downloading is handled entirely by the built-in BitTorrent client. The official launcher is
/// not involved anywhere, so the game always lives under this launcher's own data directory.
@NotNullByDefault
public final class WtPage extends StackPane {

    private final YupManifest manifest;
    private final Path gameDirectory;

    /// Resolves where the manifest's relative paths live, honouring the "reuse official
    /// install" preference on every call so toggling it takes effect without a restart.
    ///
    /// @return the content root, inside the bundle on macOS
    private Path installDirectory() {
        if (WtSettings.useOfficialInstall()) {
            Path official = WtGamePaths.officialGameDirectory().orElse(null);
            if (official != null) {
                return WtGamePaths.resolveContentRoot(official);
            }
        }
        // 玩家可以在设置里换默认目录，这里每次都重新读，切换后无需重启。
        return WtGamePaths.resolveContentRoot(
                WtSettings.gameDirectory(effectiveGameDirectory));
    }

    /// Directory the launch button starts the game from.
    private final Path effectiveGameDirectory;

    private final ToggleGroup types = new ToggleGroup();
    private final Map<WtClientType, Label> sizeLabels = new EnumMap<>(WtClientType.class);
    private final ProgressBar progress = new ProgressBar(0);
    private final Label status = new Label();
    private final Label detail = new Label();
    private final Button installButton = new Button("下载游戏");
    private final Button updateButton = new Button("更新游戏");
    private final Button deleteButton = new Button("删除游戏");
    private final Button extractButton = new Button("解压客户端");
    private final Button verifyButton = new Button("检查并修复");
    private final Button officialUpdateButton = new Button("用官方启动器更新");
    private final Button stopButton = new Button("停止下载");
    private final JFXButton launchButton = new JFXButton();

    /// 正在下载时持有工作线程，切换版本需要中断它。
    private volatile Thread installThread;
    private volatile WtInstaller activeInstaller;
    /// 下载中被切换版本时置位，等当前任务收尾后自动重开。
    private volatile boolean restartPending;
    private volatile boolean stopRequested;

    /// Progress baseline: files already on disk when the download started.
    private volatile int doneBefore;
    private volatile int grandTotal;

    /// Bytes already on disk and the full size of the selected client.
    private volatile long bytesBefore;
    private volatile long bytesTotal;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "wt-install");
        thread.setDaemon(true);
        return thread;
    });

    /// Creates the page.
    ///
    /// @param manifest      parsed manifest
    /// @param gameDirectory installation directory owned by this launcher
    public WtPage(YupManifest manifest, Path gameDirectory) {
        this.manifest = manifest;
        this.gameDirectory = gameDirectory;
        // 开启「复用官方安装」时优先使用官启的游戏目录；只读，不修改。
        Path official = null;
        if (WtSettings.useOfficialInstall()) {
            String manual = WtSettings.officialGameDir();
            if (manual != null && java.nio.file.Files.isDirectory(Path.of(manual))) {
                official = Path.of(manual);
            } else {
                official = WtGamePaths.officialGameDirectory().orElse(null);
            }
        }
        this.effectiveGameDirectory = official != null ? official : gameDirectory;

        setPadding(new Insets(24));
        getChildren().add(buildContent());
        getChildren().add(buildLaunchButton());

        progress.setMaxWidth(Double.MAX_VALUE);
        installButton.setOnAction(event -> startInstall());
        updateButton.setOnAction(event -> startInstall());
        deleteButton.setOnAction(event -> deleteGame());
        extractButton.setOnAction(event -> extractNow());
        verifyButton.setOnAction(event -> verifyIntegrity());
        officialUpdateButton.setOnAction(event -> openOfficialLauncher());
        officialUpdateButton.setVisible(false);
        officialUpdateButton.setManaged(false);
        stopButton.setOnAction(event -> stopDownload());
        stopButton.setDisable(true);

        // 切换版本立即生效：刷新状态；若正在下载，中断后用新版本重新开始。
        types.selectedToggleProperty().addListener((observable, oldValue, newValue) -> {
            checkInstalled();
            if (installThread != null) {
                restartPending = true;
                WtInstaller installer = activeInstaller;
                if (installer != null) {
                    installer.cancel();
                }
                detail.setText("已切换版本，正在按新版本重新开始下载…");
            }
        });
        refreshSizes();
        refresh();
    }

    /// Re-reads state and applies the mode implied by the settings.
    public void refresh() {
        if (applyReuseMode()) {
            return;
        }
        setDownloadControlsDisabled(false);
        checkInstalled();
    }

    /// When the player reuses an official installation, downloads are not our business:
    /// the official launcher owns those files. This hides the whole download workflow.
    ///
    /// @return `true` when reuse mode is active
    private boolean applyReuseMode() {
        if (!WtSettings.useOfficialInstall()) {
            return false;
        }
        java.util.Optional<Path> official = WtGamePaths.officialGameDirectory();
        if (official.isEmpty()) {
            return false;
        }
        setDownloadControlsDisabled(true);
        officialUpdateButton.setVisible(true);
        officialUpdateButton.setManaged(true);
        officialUpdateButton.setDisable(false);
        Path dir = official.get();
        status.setText("正在复用官方安装：" + dir);
        detail.setText("你已使用官方游戏文件夹进行启动，因权限关系，我们将不再提供"
                + "启动器内置涂装/瞄具一键安装以及更新游戏功能");
        launchButton.setDisable(false);
        progress.setProgress(0);
        return true;
    }

    private void setDownloadControlsDisabled(boolean disabled) {
        // 复用模式只有「用官方启动器更新」可用，其余下载相关全部隐藏/禁用。
        if (!disabled) {
            officialUpdateButton.setVisible(false);
            officialUpdateButton.setManaged(false);
        }
        installButton.setDisable(disabled);
        updateButton.setDisable(disabled);
        deleteButton.setDisable(disabled);
        extractButton.setDisable(disabled);
        verifyButton.setDisable(disabled);
        if (disabled) {
            stopButton.setDisable(true);
        }
    }

    /// Returns the manifest version this page was built from.
    ///
    /// @return version string such as `2.61.0.11`
    public String manifestVersion() {
        return manifest.version();
    }

    private VBox buildContent() {
        Label title = new Label("War Thunder");
        title.setStyle("-fx-font-size: 22px; -fx-font-weight: bold;");

        Label subtitle = new Label("游戏版本 " + manifest.version()
                + "　平台 " + WtPackFilter.currentPlatform());
        subtitle.setOpacity(0.7);

        VBox options = new VBox(8);
        for (WtClientType type : WtClientType.values()) {
            RadioButton radio = new RadioButton(displayName(type));
            radio.setToggleGroup(types);
            radio.setUserData(type);

            Label size = new Label("计算中…");
            size.setOpacity(0.7);

            HBox row = new HBox(12, radio, size);
            row.setAlignment(Pos.CENTER_LEFT);
            row.setPadding(new Insets(4, 0, 4, 0));
            options.getChildren().add(row);
            sizeLabels.put(type, size);

            if (type == WtClientType.FULL) {
                radio.setSelected(true);
            }
        }

        HBox actions = new HBox(10, installButton, updateButton, stopButton, deleteButton,
                extractButton, verifyButton, officialUpdateButton);
        actions.setAlignment(Pos.CENTER_LEFT);

        detail.setOpacity(0.6);
        detail.setStyle("-fx-font-size: 11px;");

        VBox box = new VBox(14, title, subtitle, options, actions, progress, status, detail);
        box.setFillWidth(true);
        VBox.setVgrow(options, Priority.NEVER);
        return box;
    }

    /// Builds the floating launch button in the bottom-right corner.
    private JFXButton buildLaunchButton() {
        launchButton.getStyleClass().add("launch-button");
        launchButton.setDefaultButton(true);
        // 直接设文本：launch-button 的样式会覆盖 graphic 内文字的颜色。
        launchButton.setText("启动游戏");
        launchButton.setPrefSize(260, 78);
        launchButton.setStyle("-fx-font-size: 20px;");
        launchButton.setOnAction(event -> startGame());

        StackPane.setAlignment(launchButton, Pos.BOTTOM_RIGHT);
        StackPane.setMargin(launchButton, new Insets(0, 24, 24, 0));
        return launchButton;
    }

    private static String displayName(WtClientType type) {
        return switch (type) {
            case MINIMAL -> "最小化客户端";
            case FULL -> "完整客户端";
            case UHD_FULL -> "超高清完整客户端";
            case DEV -> "测试服客户端（独立目录）";
        };
    }

    private WtClientType selectedType() {
        var selected = types.getSelectedToggle();
        return selected != null ? (WtClientType) selected.getUserData() : WtClientType.FULL;
    }

    /// Fills in the on-disk size of each preset.
    private void refreshSizes() {
        worker.submit(() -> {
            Map<WtClientType, Long> sizes = new EnumMap<>(WtClientType.class);
            for (WtClientType type : WtClientType.values()) {
                long total = 0;
                for (YupManifest.Entry entry : WtPackFilter.of(manifest, type,
                        WtPackFilter.currentPlatform()).select(manifest)) {
                    total += entry.length();
                }
                sizes.put(type, total);
            }
            Platform.runLater(() -> sizes.forEach((type, bytes) -> {
                Label label = sizeLabels.get(type);
                if (label != null) {
                    label.setText(String.format("%,.2f GiB", bytes / 1073741824.0));
                }
            }));
        });
    }

    /// Refreshes the installed state shown under the progress bar.
    private void checkInstalled() {
        worker.submit(() -> {
            try {
                WtInstaller installer = new WtInstaller(manifest, installDirectory());
                var plan = installer.planFast(selectedType());
                boolean installed = plan.isComplete();
                Platform.runLater(() -> {
                    // 启动按钮常亮：没装游戏时点了给提示，而不是灰掉让人猜为什么。
                    launchButton.setDisable(false);
                    status.setText(installed
                            ? "已安装 " + plan.present().size() + " 个文件，可以启动"
                            : "未安装，需下载 " + plan.missing().size() + " 个文件");
                });
            } catch (IOException e) {
                Platform.runLater(() -> status.setText("检查本地文件失败: " + e.getMessage()));
            }
        });
    }

    /// Watches for a new game version while a download is running.
    ///
    /// Downloading with a stale manifest produces nothing but 404s, so as soon as the remote
    /// manifest hash changes the run is paused and the player is told to update.
    private void watchForNewVersion() {
        Thread watcher = new Thread(() -> {
            while (installThread != null && !Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(180_000L);
                } catch (InterruptedException e) {
                    return;
                }
                try {
                    String remote = remoteManifestHash();
                    String local = localManifestHash();
                    if (remote != null && local != null && !remote.equals(local)) {
                        Platform.runLater(() -> {
                            stopDownload();
                            detail.setText("检测到游戏新版本，下载已暂停；请点「更新游戏」重新开始");
                        });
                        return;
                    }
                } catch (Exception ignored) {
                    // 网络抖动时下一轮再查
                }
            }
        }, "wt-version-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    /// Returns the hash in the redirect target of the manifest endpoint.
    private static String remoteManifestHash() throws IOException, InterruptedException {
        java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                .connectTimeout(java.time.Duration.ofSeconds(10))
                .build();
        var request = java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("https://yupmaster.gaijinent.com/yuitem/current_yup.php?project=warthunder"))
                .timeout(java.time.Duration.ofSeconds(15))
                .GET().build();
        var response = client.send(request, java.net.http.HttpResponse.BodyHandlers.discarding());
        var location = response.headers().firstValue("location").orElse(null);
        if (location == null) {
            return null;
        }
        String name = location.substring(location.lastIndexOf('/') + 1);
        int dot = name.indexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /// Returns the SHA-1 of the manifest file currently in use.
    private static String localManifestHash() throws IOException {
        Path cached = org.jackhuang.hmcl.Metadata.HMCL_USER_HOME.resolve("warthunder.yup");
        if (!java.nio.file.Files.isRegularFile(cached)) {
            return null;
        }
        byte[] data = java.nio.file.Files.readAllBytes(cached);
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-1").digest(data);
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            return null;
        }
    }

    /// Starts the download.
    private void startInstall() {
        WtClientType type = selectedType();

        // 正式服和测试服文件不兼容，切换时必须强制清空。
        boolean mustClear = false;
        try {
            WtInstaller probe = new WtInstaller(manifest, installDirectory());
            String installed = probe.installedCircuit();
            String target = type.circuitTag();
            if (installed != null && !installed.equals(target)) {
                Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                        "当前安装的是 " + circuitName(installed) + "，切换到 " + circuitName(target)
                                + " 需要清空游戏文件夹并重新下载。\n\n继续吗？",
                        ButtonType.OK, ButtonType.CANCEL);
                alert.setHeaderText("切换服务器");
                if (alert.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) {
                    return;
                }
                mustClear = true;
            }
        } catch (IOException e) {
            status.setText("读取安装状态失败: " + e.getMessage());
            return;
        }

        final boolean clearFirst = mustClear;
        long plannedBytes;
        int alreadyDone;
        int allFiles;
        try {
            var plan = new WtInstaller(manifest, installDirectory()).planFast(type);
            plannedBytes = plan.bytesToFetch();
            // 磁盘上已有的文件也算作已完成：重新打开后进度条不会从 0 开始。
            alreadyDone = plan.present().size();
            allFiles = plan.present().size() + plan.missing().size();
            bytesBefore = plan.present().stream().mapToLong(YupManifest.Entry::length).sum();
        } catch (IOException e) {
            plannedBytes = 0;
            alreadyDone = 0;
            allFiles = 0;
        }
        final long totalBytes = plannedBytes;
        doneBefore = alreadyDone;
        grandTotal = allFiles;
        bytesTotal = bytesBefore + plannedBytes;

        installButton.setDisable(true);
        stopButton.setDisable(false);
        stopRequested = false;
        restartPending = false;
        progress.setProgress(0);
        status.setText("正在获取 peer…");
        detail.setText("安装目录：" + installDirectory());

        watchForNewVersion();
        worker.submit(() -> {
            installThread = Thread.currentThread();
            try {
                final boolean useP2P = true;
                Platform.runLater(() -> detail.setText(useP2P
                        ? "混合下载：CDN + P2P 同时进行 · 目录 " + installDirectory()
                        : "官方 HTTP 下载：正在连接 CDN · 目录 " + installDirectory()));

                WtInstaller installer = new WtInstaller(manifest, installDirectory());
                activeInstaller = installer;

                if (clearFirst) {
                    Platform.runLater(() -> status.setText("正在清空游戏文件夹…"));
                    installer.clearGameDirectory();
                }

                // 非官方构建：只保留自研 P2P 引擎。
                var result = installer.install(type, WtSettings.threads(), progressSink());

                // 不管是否"完全完成"都尝试解压：几乎总是有已下好的压缩包需要展开。
                Platform.runLater(() -> detail.setText("正在解压客户端文件…"));
                installer.extractArchives(installer.planFast(type));
                int placed = installer.assembleBundle();
                if (placed > 0) {
                    Platform.runLater(() -> detail.setText("已组装应用包（" + placed + " 项）"));
                }
                if (result.isComplete()) {
                    installer.clearQuarantine();
                    installer.recordCircuit(type.circuitTag());
                }

                final boolean stopped = stopRequested;
                stopRequested = false;
                final boolean restart = restartPending;
                restartPending = false;

                if (stopped) {
                    Platform.runLater(() -> {
                        stopButton.setDisable(true);
                        installButton.setDisable(false);
                        status.setText("已停止，再次点击下载可续传");
                        checkInstalled();
                    });
                    return;
                }

                if (restart) {
                    // 用户切换了版本：直接按新选择重开，不提示"未完成"。
                    startInstall();
                    return;
                }

                Platform.runLater(() -> {
                    status.setText(result.isComplete()
                            ? "下载完成，已校验"
                            : "部分分块未完成，可再次点击续传");
                    installButton.setDisable(false);
                    stopButton.setDisable(true);
                    checkInstalled();
                });
            } catch (IOException e) {
                if (Thread.currentThread().isInterrupted()) {
                    // 用户切换了版本：不报错，直接用新选择重开。
                    installThread = null;
                    Platform.runLater(() -> installButton.setDisable(false));
                    startInstall();
                    return;
                }
                Platform.runLater(() -> {
                    status.setText("下载失败: " + e.getMessage());
                    installButton.setDisable(false);
                });
            } finally {
                if (installThread == Thread.currentThread()) {
                    installThread = null;
                }
            }
        });
    }

    /// Builds the progress sink shared by the HTTP and peer-to-peer paths.
    private WtDownloader.Listener progressSink() {
        final long startedAt = System.currentTimeMillis();
        final long[] lastTime = {startedAt};
        final long[] lastBytes = {0L};
        final double[] recentSpeed = {0.0};
        return new WtDownloader.Listener() {
            @Override
            public void onLog(String message) {
                Platform.runLater(() -> detail.setText(message));
            }

            @Override
            public void onProgress(int sessionDone, int sessionTotal, long bytes) {
                final int completed = doneBefore + sessionDone;
                final int total = Math.max(sessionTotal, grandTotal);
                long now = System.currentTimeMillis();
                long elapsed = now - lastTime[0];
                // 每 2 秒刷新一次瞬时速度，比累计平均更能反映当前状态。
                if (elapsed >= 2000) {
                    recentSpeed[0] = Math.max(0, (bytes - lastBytes[0]) / 1048576.0 / (elapsed / 1000.0));
                    lastTime[0] = now;
                    lastBytes[0] = bytes;
                }
                double speed = recentSpeed[0];
                double mib = bytes / 1048576.0;
                Platform.runLater(() -> {
                    progress.setProgress(total == 0 ? 0 : (double) completed / total);
                    // 重试或重复下载会让累计字节超过总量，显示时夹紧，避免出现
                    // "25 GiB / 23 GiB" 这种明显矛盾的数字。
                    long doneBytes = Math.min(bytesBefore + bytes, Math.max(bytesTotal, bytesBefore));
                    double doneGb = doneBytes / 1073741824.0;
                    double allGb = bytesTotal / 1073741824.0;
                    double leftGb = Math.max(0, allGb - doneGb);
                    status.setText(String.format(
                            "已下载 %.2f / %.2f GiB · 还需 %.2f GiB · %.2f MiB/s",
                            doneGb, allGb, leftGb, speed));
                });
            }
        };
    }

    /// Stops the running download; already downloaded blocks are kept for resuming.
    private void stopDownload() {
        stopRequested = true;
        restartPending = false;
        WtInstaller installer = activeInstaller;
        if (installer != null) {
            installer.cancel();
        }
        status.setText("正在停止…");
        stopButton.setDisable(true);
    }

    /// Opens the official launcher so it can perform the update itself.
    private void openOfficialLauncher() {
        java.util.Optional<Path> official = WtGamePaths.officialGameDirectory();
        if (official.isEmpty()) {
            status.setText("找不到官方启动器目录");
            return;
        }
        Path exe = WtGamePaths.officialLauncherExecutable(official.get());
        if (exe == null) {
            status.setText("找不到官方启动器程序（launcher.exe）");
            return;
        }
        try {
            if (exe.getFileName().toString().endsWith(".app")) {
                new ProcessBuilder("/usr/bin/open", "-a", exe.toString()).start();
            } else {
                new ProcessBuilder("cmd", "/c", "start", "", "\"" + exe + "\"").start();
            }
            status.setText("已打开官方启动器，用它完成更新后再回来启动");
        } catch (IOException e) {
            status.setText("打开失败：" + e.getMessage());
        }
    }

    /// Verifies every file against the manifest hashes and repairs what is broken.
    ///
    /// Mirrors the official launcher's repair flow: hash everything, re-download the files whose
    /// content does not match, then verify again.
    private void verifyIntegrity() {
        verifyButton.setDisable(true);
        installButton.setDisable(true);
        status.setText("正在校验文件完整性…");
        detail.setText("逐个文件计算 SHA-1，23 GB 的客户端可能需要几分钟");

        worker.submit(() -> {
            try {
                WtInstaller installer = new WtInstaller(manifest, installDirectory());
                WtInstaller.Plan plan = installer.plan(selectedType(), true, (done, total) ->
                        Platform.runLater(() -> {
                            progress.setProgress(total == 0 ? 0 : (double) done / total);
                            status.setText(String.format("正在校验 %d / %d 个文件…", done, total));
                        }));
                int intact = plan.present().size();
                int broken = plan.missing().size();

                if (broken == 0) {
                    Platform.runLater(() -> {
                        status.setText("完整性检查通过：" + intact + " 个文件全部正常");
                        detail.setText("");
                        verifyButton.setDisable(false);
                        installButton.setDisable(false);
                    });
                    return;
                }

                Platform.runLater(() -> {
                    status.setText("发现 " + broken + " 个异常文件，正在修复…");
                    detail.setText("重新下载损坏或缺失的文件");
                });

                installer.installEntries(plan.missing(), WtSettings.threads(), progressSink());

                // 修复后重新校验一次，确认真的修好了
                WtInstaller.Plan after = installer.plan(selectedType(), true, (done, total) ->
                        Platform.runLater(() -> {
                            progress.setProgress(total == 0 ? 0 : (double) done / total);
                            status.setText(String.format("复查 %d / %d 个文件…", done, total));
                        }));
                final int stillBroken = after.missing().size();
                final int nowIntact = after.present().size();
                Platform.runLater(() -> {
                    status.setText(stillBroken == 0
                            ? "修复完成：" + nowIntact + " 个文件全部校验通过"
                            : "修复后仍有 " + stillBroken + " 个文件异常，可再点一次");
                    detail.setText(stillBroken == 0 ? "" : "可能是下载中断或节点问题，重试通常能解决");
                    verifyButton.setDisable(false);
                    installButton.setDisable(false);
                });
            } catch (IOException e) {
                Platform.runLater(() -> {
                    status.setText("校验失败：" + e.getMessage());
                    verifyButton.setDisable(false);
                    installButton.setDisable(false);
                });
            }
        });
    }

    /// Unpacks the downloaded archives on demand.
    ///
    /// Downloading and unpacking are separate steps, so the player can retry just the unpacking
    /// without touching the network.
    private void extractNow() {
        extractButton.setDisable(true);
        detail.setText("正在解压客户端文件…");
        worker.submit(() -> {
            try {
                var plan = new WtInstaller(manifest, installDirectory()).planFast(selectedType());
                WtInstaller inst = new WtInstaller(manifest, installDirectory());
                int count = inst.extractArchives(plan);
                inst.assembleBundle();
                Platform.runLater(() -> {
                    detail.setText("已解压 " + count + " 个压缩包");
                    extractButton.setDisable(false);
                    checkInstalled();
                });
            } catch (IOException e) {
                Platform.runLater(() -> {
                    detail.setText("解压失败：" + e.getMessage());
                    extractButton.setDisable(false);
                });
            }
        });
    }

    /// Deletes the installed game after confirmation.
    ///
    /// Only the game directory is removed; the manifest cache and settings stay untouched so the
    /// player can reinstall without re-downloading the 9.9 MB manifest.
    private void deleteGame() {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                "将删除 " + gameDirectory + " 下的所有游戏文件，无法恢复。\n\n继续吗？",
                ButtonType.OK, ButtonType.CANCEL);
        alert.setHeaderText("删除游戏");
        if (alert.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) {
            return;
        }

        installButton.setDisable(true);
        deleteButton.setDisable(true);
        launchButton.setDisable(true);
        status.setText("正在删除…");

        worker.submit(() -> {
            try {
                new WtInstaller(manifest, installDirectory()).clearGameDirectory();
                Platform.runLater(() -> {
                    progress.setProgress(0);
                    status.setText("已删除");
                    detail.setText("");
                    installButton.setDisable(false);
                    deleteButton.setDisable(false);
                    checkInstalled();
                });
            } catch (IOException e) {
                Platform.runLater(() -> {
                    status.setText("删除失败: " + e.getMessage());
                    installButton.setDisable(false);
                    deleteButton.setDisable(false);
                });
            }
        });
    }

    private void startGame() {
        // 下载进行中时文件不完整，启动只会得到 81110007「文件读取错误」。
        if (installThread != null) {
            status.setText("正在下载，请等下载完成后再启动");
            return;
        }
        java.util.List<String> extra = WtSettings.launchPaths();
        Path target = effectiveGameDirectory;
        if (!extra.isEmpty()) {
            java.util.List<String> options = new java.util.ArrayList<>();
            options.add(effectiveGameDirectory.toString() + "（默认）");
            options.addAll(extra);
            var dialog = new javafx.scene.control.ChoiceDialog<>(options.get(0), options);
            dialog.setTitle("选择启动目录");
            dialog.setHeaderText("用哪个游戏目录启动？");
            String picked = dialog.showAndWait().orElse(null);
            if (picked == null) {
                return;
            }
            int index = options.indexOf(picked);
            if (index > 0) {
                target = Path.of(extra.get(index - 1));
            }
        }

        final Path launchDir = target;
        launchButton.setDisable(true);
        status.setText("正在启动… (" + launchDir + ")");
        worker.submit(() -> {
            try {
                WtLauncher.launch(WtPackFilter.currentPlatform(), launchDir, null);
                Platform.runLater(() -> status.setText("已启动"));
            } catch (IOException e) {
                String message = e.getMessage() == null ? "" : e.getMessage();
                Platform.runLater(() -> status.setText(
                        message.contains("尚未安装")
                                ? "游戏尚未安装，请先点「下载游戏」或「更新游戏」"
                                : "启动失败: " + message));
            } finally {
                Platform.runLater(() -> launchButton.setDisable(false));
            }
        });
    }

    /// Returns a readable name for a circuit tag.
    private static String circuitName(String tag) {
        return WtRepository.TAG_DEV.equals(tag) ? "测试服" : "正式服";
    }
}
