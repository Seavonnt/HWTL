// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.wt;

import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.application.Platform;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.Skin;
import javafx.scene.control.Spinner;
import javafx.scene.control.SpinnerValueFactory;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Background;
import javafx.scene.layout.BackgroundImage;
import javafx.scene.layout.BackgroundPosition;
import javafx.scene.layout.BackgroundRepeat;
import javafx.scene.layout.BackgroundSize;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.construct.AdvancedListBox;
import org.jackhuang.hmcl.ui.construct.AdvancedListItem;
import org.jackhuang.hmcl.ui.decorator.DecoratorAnimatedPage;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jackhuang.hmcl.wt.WtSettings;
import org.jackhuang.hmcl.wt.WtGameConfig;
import org.jackhuang.hmcl.wt.YupManifest;

import javafx.stage.FileChooser;
import org.jetbrains.annotations.NotNullByDefault;

import java.nio.file.Files;
import java.nio.file.Path;

/// The launcher shell: sidebar on the left, one of three panes on the right.
///
/// The inherited decorator supplies the themed background, title bar and list styling, so this
/// class only has to decide which pane is visible.
@NotNullByDefault
public final class WtRootPage extends DecoratorAnimatedPage implements DecoratorPage {

    private final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>();
    private final YupManifest manifest;
    private final Path gameDirectory;

    /// Returns the manifest version this shell was built from.
    ///
    /// @return version string such as `2.61.0.11`
    public String manifestVersion() {
        return manifest.version();
    }

    /// Creates the shell.
    ///
    /// @param manifest      parsed manifest
    /// @param gameDirectory installation directory
    public WtRootPage(YupManifest manifest, Path gameDirectory) {
        this.manifest = manifest;
        this.gameDirectory = gameDirectory;

        HBox titleNode = new HBox(8);
        titleNode.setPadding(new Insets(0, 0, 0, 2));
        titleNode.setAlignment(Pos.CENTER_LEFT);

        ImageView titleIcon = new ImageView(FXUtils.newBuiltinImage("/assets/img/icon-title.png"));
        Label titleLabel = new Label("Hello War Thunder Launcher");
        titleLabel.getStyleClass().add("jfx-decorator-title");
        titleNode.getChildren().setAll(titleIcon, titleLabel);

        state.setValue(new State(null, titleNode, false, false, true));
    }

    @Override
    public ReadOnlyObjectWrapper<State> stateProperty() {
        return state;
    }

    @Override
    protected Skin<?> createDefaultSkin() {
        return new WtSkin(this);
    }

    /// Builds the sidebar and swaps the visible pane.
    private static final class WtSkin extends DecoratorAnimatedPage.DecoratorAnimatedPageSkin<WtRootPage> {

        private final StackPane content = new StackPane();
        private AdvancedListBox sidebar;
        private final VBox sidebarContainer = new VBox();

        WtSkin(WtRootPage control) {
            super(control);

            WtPage gamePage = new WtPage(control.manifest, control.gameDirectory);
            VBox settingsPage = buildSettingsPage();
            VBox aboutPage = buildAboutPage();

            content.getChildren().setAll(gamePage);

            AdvancedListItem gameItem = item("游戏", SVG.FORMAT_LIST_BULLETED,
                    () -> {
                        gamePage.refresh();
                        content.getChildren().setAll(gamePage);
                    });
            AdvancedListItem settingsItem = item("设置", SVG.SETTINGS,
                    () -> content.getChildren().setAll(scrollable(settingsPage)));
            AdvancedListItem gameSettingsItem = item("游戏设置", SVG.SETTINGS,
                    () -> content.getChildren().setAll(scrollable(buildGameSettingsPage(control))));
            AdvancedListItem pluginItem = item("插件", SVG.EXTENSION,
                    () -> content.getChildren().setAll(scrollable(new WtPluginPage(control.gameDirectory))));
            AdvancedListItem appearanceItem = item("外观", SVG.GRAPH2,
                    () -> content.getChildren().setAll(scrollable(buildAppearancePage(content, sidebarContainer))));
            AdvancedListItem aboutItem = item("关于", SVG.CHAT,
                    () -> content.getChildren().setAll(scrollable(aboutPage)));

            this.sidebar = new AdvancedListBox()
                    .startCategory("WAR THUNDER")
                    .add(gameItem)
                    .add(gameSettingsItem)
                    .add(pluginItem)
                    .startCategory("通用")
                    .add(appearanceItem)
                    .add(settingsItem)
                    .add(aboutItem);

            // AdvancedListBox 只有内容高度，下面的空白属于父容器，
            // 所以要用一个撑满的容器包住它，颜色才能铺满整列。
            sidebarContainer.getChildren().setAll(this.sidebar);
            sidebarContainer.setFillWidth(true);
            javafx.scene.layout.VBox.setVgrow(this.sidebar, javafx.scene.layout.Priority.NEVER);

            applyAppearance(content, sidebarContainer);
            setLeft(sidebarContainer);
            setCenter(content);
        }

        private static AdvancedListItem item(String title, SVG icon, Runnable action) {
            AdvancedListItem item = new AdvancedListItem();
            item.setLeftIcon(icon);
            item.setTitle(title);
            item.setOnAction(event -> action.run());
            return item;
        }

        /// Builds the game settings pane, mirroring the official launcher's options.
        ///
        /// Every control writes to `config.blk` immediately; the game reads it at startup.
        ///
        /// @param control the page, used to resolve the game directory
        /// @return the pane
        private static VBox buildGameSettingsPage(WtRootPage control) {
            VBox pane = new VBox(12);
            pane.setPadding(new Insets(24));

            Label title = new Label("游戏设置");
            title.setStyle("-fx-font-size: 20px; -fx-font-weight: bold;");
            pane.getChildren().add(title);

            // 只用我们自己的目录，不再跟随官方启动器。
            // 游戏真正读取的 config.blk 在安装根目录里：macOS 在 bundle 内部，
            // Windows 可能在 game 子目录。直接写 Game 根目录游戏是看不到的。
            Path gameDir = org.jackhuang.hmcl.wt.WtGamePaths.resolveContentRoot(control.gameDirectory);

            Label path = new Label("配置文件：" + WtGameConfig.file(gameDir));
            path.setOpacity(0.6);
            path.setStyle("-fx-font-size: 11px;");
            pane.getChildren().add(path);

            ComboBox<String> resolution = choice(
                    new String[]{"auto", "1280 x 720", "1920 x 1080", "2560 x 1440", "2992 x 1934", "3456 x 2234"},
                    new String[]{"自动", "1280 x 720", "1920 x 1080", "2560 x 1440", "2992 x 1934", "3456 x 2234"},
                    WtGameConfig.get(gameDir, "video", "resolution"), "auto");
            pane.getChildren().add(row("分辨率", resolution));

            ComboBox<String> mode = choice(
                    new String[]{"fullscreen", "fullscreenwindowed", "windowed"},
                    new String[]{"全屏", "全屏窗口", "窗口"},
                    WtGameConfig.get(gameDir, "video", "mode"), "fullscreen");
            pane.getChildren().add(row("显示模式", mode));

            // 渲染后端按平台给：Metal 只有 macOS 有，Windows 用 DirectX / Vulkan。
            String platform = org.jackhuang.hmcl.wt.WtPackFilter.currentPlatform();
            String[] driverValues;
            String[] driverLabels;
            if (org.jackhuang.hmcl.wt.WtPackFilter.PLATFORM_MACOS.equals(platform)) {
                driverValues = new String[]{"auto", "metal"};
                driverLabels = new String[]{"自动（推荐）", "Metal"};
            } else if (org.jackhuang.hmcl.wt.WtPackFilter.PLATFORM_WINDOWS.equals(platform)) {
                driverValues = new String[]{"auto", "dx11", "dx12", "vulkan"};
                driverLabels = new String[]{"自动（推荐）", "DirectX 11", "DirectX 12", "Vulkan"};
            } else {
                driverValues = new String[]{"auto", "vulkan", "opengl"};
                driverLabels = new String[]{"自动（推荐）", "Vulkan", "OpenGL"};
            }
            ComboBox<String> driver = choice(driverValues, driverLabels,
                    WtGameConfig.get(gameDir, "video", "driver"), "auto");
            pane.getChildren().add(row("渲染", driver));

            CheckBox vsync = new CheckBox("垂直同步");
            vsync.setSelected("yes".equals(WtGameConfig.get(gameDir, "video", "vsync")));
            pane.getChildren().add(vsync);

            CheckBox sound = new CheckBox("声音");
            sound.setSelected(!"no".equals(WtGameConfig.get(gameDir, "sound", "fmod_sound_enable")));
            pane.getChildren().add(sound);

            ComboBox<String> speaker = choice(
                    new String[]{"auto", "stereo", "speakers5.1", "speakers7.1"},
                    new String[]{"自动", "立体声", "5.1", "7.1"},
                    WtGameConfig.get(gameDir, "sound", "speakerMode"), "auto");
            pane.getChildren().add(row("扬声器", speaker));

            CheckBox vr = new CheckBox("VR");
            vr.setSelected("yes".equals(WtGameConfig.get(gameDir, "gameplay", "enableVR")));
            pane.getChildren().add(vr);

            ComboBox<String> quality = choice(
                    new String[]{"ultralow", "low", "medium", "high", "max", "movie"},
                    new String[]{"最低", "低", "中", "高", "最高", "电影"},
                    WtGameConfig.get(gameDir, null, "graphicsQuality"), "high");
            pane.getChildren().add(row("画质", quality));

            Label status = new Label();
            status.setOpacity(0.7);

            Button saveButton = new Button("保存");
            saveButton.setOnAction(event -> {
                try {
                    // 目录可能还不存在（尚未下载过），先建出来再写。
                    Files.createDirectories(gameDir);
                    // 一次性写回，用户点保存前不会改动文件。
                    WtGameConfig.set(gameDir, "video", "resolution", 't', valueOf(resolution));
                    WtGameConfig.set(gameDir, "video", "mode", 't', valueOf(mode));
                    WtGameConfig.set(gameDir, "video", "driver", 't', valueOf(driver));
                    WtGameConfig.set(gameDir, "video", "vsync", 'b', vsync.isSelected() ? "yes" : "no");
                    WtGameConfig.set(gameDir, "sound", "fmod_sound_enable", 'b', sound.isSelected() ? "yes" : "no");
                    WtGameConfig.set(gameDir, "sound", "speakerMode", 't', valueOf(speaker));
                    WtGameConfig.set(gameDir, "gameplay", "enableVR", 'b', vr.isSelected() ? "yes" : "no");
                    WtGameConfig.set(gameDir, null, "graphicsQuality", 't', valueOf(quality));
                    status.setText("已保存，下次打开作为默认");
                } catch (java.io.IOException e) {
                    status.setText("保存失败：" + e.getMessage());
                }
            });

            javafx.scene.control.Button perfPreset = new javafx.scene.control.Button("应用性能优先预设");
            perfPreset.setOnAction(event -> {
                try {
                    Files.createDirectories(gameDir);
                    // 只改 config.blk，不碰任何游戏文件，反作弊无感。
                    WtGameConfig.set(gameDir, null, "graphicsQuality", 't', "low");
                    WtGameConfig.set(gameDir, "video", "vsync", 'b', "no");
                    WtGameConfig.set(gameDir, "video", "mode", 't', "fullscreen");
                    quality.getSelectionModel().select(
                            java.util.Arrays.asList("ultralow", "low", "medium", "high", "max", "movie").indexOf("low"));
                    vsync.setSelected(false);
                    mode.getSelectionModel().select(0);
                    status.setText("已应用性能优先预设（低画质 / 关垂直同步 / 全屏）");
                } catch (java.io.IOException e) {
                    status.setText("应用失败：" + e.getMessage());
                }
            });

            pane.getChildren().addAll(new javafx.scene.control.Separator(), saveButton, perfPreset, status);
            return pane;
        }

        private static HBox row(String label, javafx.scene.Node controlNode) {
            Label text = new Label(label);
            text.setMinWidth(72);
            HBox box = new HBox(12, text, controlNode);
            box.setAlignment(Pos.CENTER_LEFT);
            return box;
        }

        /// Builds a dropdown that displays friendly labels but reports internal values.
        private static ComboBox<String> choice(String[] values, String[] labels,
                                               String current, String fallback) {
            ComboBox<String> box = new ComboBox<>();
            box.getItems().addAll(labels);
            box.setPrefWidth(180);
            box.setUserData(values);

            String selected = fallback;
            for (int i = 0; i < values.length; i++) {
                if (values[i].equals(current)) {
                    selected = values[i];
                    break;
                }
            }
            int index = java.util.Arrays.asList(values).indexOf(selected);
            box.getSelectionModel().select(Math.max(0, index));

            box.setConverter(new javafx.util.StringConverter<>() {
                @Override
                public String toString(String label) {
                    return label;
                }

                @Override
                public String fromString(String label) {
                    return label;
                }
            });
            return box;
        }

        /// Returns the internal value of a choice box.
        private static String valueOf(ComboBox<String> box) {
            int index = box.getSelectionModel().getSelectedIndex();
            String[] values = (String[]) box.getUserData();
            return values[Math.max(0, Math.min(values.length - 1, index))];
        }

        /// Builds the appearance pane, where the user can pick a background image.
        ///
        /// @param content the pane the background is applied to
        /// @return the appearance pane
        private static VBox buildAppearancePage(StackPane content, javafx.scene.layout.Region sidebar) {
            Label title = new Label("外观");
            title.setStyle("-fx-font-size: 20px; -fx-font-weight: bold;");

            Label hint = new Label("选择一张图片作为启动器背景，立即生效并记住");
            hint.setOpacity(0.6);

            Label current = new Label(currentBackgroundLabel());

            Button choose = new Button("选择图片…");
            choose.setOnAction(event -> {
                FileChooser chooser = new FileChooser();
                chooser.setTitle("选择背景图片");
                chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                        "图片", "*.png", "*.jpg", "*.jpeg", "*.webp", "*.gif"));
                java.io.File file = chooser.showOpenDialog(content.getScene().getWindow());
                if (file != null) {
                    WtSettings.setBackgroundImage(file.getAbsolutePath());
                    current.setText(currentBackgroundLabel());
                    applyAppearance(content, sidebar);
                }
            });

            Button reset = new Button("恢复默认");
            reset.setOnAction(event -> {
                WtSettings.setBackgroundImage(null);
                current.setText(currentBackgroundLabel());
                applyBackground(content);
            });

            HBox buttons = new HBox(10, choose, reset);
            buttons.setAlignment(Pos.CENTER_LEFT);

            VBox pane = new VBox(14, title, hint, current, buttons);
            pane.setPadding(new Insets(24));
            return pane;
        }

        /// Describes the current background choice.
        ///
        /// @return a label for the appearance page
        private static String currentBackgroundLabel() {
            String path = WtSettings.backgroundImage();
            return path == null ? "当前：默认背景" : "当前：" + path;
        }

        /// Applies the stored background image to a pane.
        ///
        /// @param target the pane to paint
        static void applyAppearance(StackPane content, javafx.scene.layout.Region sidebar) {
            applyBackground(content);
        }

        /// Paints the background image, if one is configured.
        ///
        /// @param target the content pane
        static void applyBackground(StackPane target) {
            String path = WtSettings.backgroundImage();
            // 没有自定义背景时使用内置的默认背景图。
            String uri = path != null
                    ? new java.io.File(path).toURI().toString()
                    : java.util.Objects.requireNonNull(
                            WtRootPage.class.getResource("/assets/wt/default-bg.img")).toExternalForm();
            javafx.scene.image.Image image = new javafx.scene.image.Image(uri, true);
            if (image.isError()) {
                target.setBackground(null);
                return;
            }
            target.setBackground(new Background(new BackgroundImage(image,
                    BackgroundRepeat.NO_REPEAT, BackgroundRepeat.NO_REPEAT,
                    BackgroundPosition.CENTER, new BackgroundSize(1, 1, true, true, false, true))));
        }

        /// Builds the settings pane.
        ///
        /// Changes are written straight to [WtSettings]; there is no separate save button, which
        /// matches how the inherited launcher behaves.
        ///
        /// @return the pane
        private static VBox buildSettingsPage() {
            Label title = new Label("设置");
            title.setStyle("-fx-font-size: 20px; -fx-font-weight: bold;");

            Label threadsLabel = new Label("下载线程数（并发连接数）");
            Spinner<Integer> threads = new Spinner<>();
            threads.setValueFactory(new SpinnerValueFactory.IntegerSpinnerValueFactory(
                    WtSettings.MIN_THREADS, WtSettings.MAX_THREADS, WtSettings.threads(), 4));
            threads.setEditable(true);
            threads.setPrefWidth(120);

            SpinnerValueFactory.IntegerSpinnerValueFactory factory =
                    (SpinnerValueFactory.IntegerSpinnerValueFactory) threads.getValueFactory();

            // 可编辑的 Spinner 默认只在按上下箭头时提交，手输数字必须失焦后手动写回。
            threads.focusedProperty().addListener((observable, wasFocused, isFocused) -> {
                if (!isFocused) {
                    commitThreads(threads, factory);
                }
            });
            threads.getEditor().setOnAction(event -> commitThreads(threads, factory));

            threads.valueProperty().addListener((observable, oldValue, newValue) -> {
                if (newValue != null) {
                    WtSettings.setThreads(newValue);
                }
            });

            Label threadsHint = new Label("范围 " + WtSettings.MIN_THREADS + "–" + WtSettings.MAX_THREADS
                    + "，默认 " + WtSettings.DEFAULT_THREADS
                    + "；越高越快，但被拒的连接也会更多");
            threadsHint.setWrapText(true);
            threadsHint.setMaxWidth(560);
            threadsHint.setOpacity(0.6);
            threadsHint.setStyle("-fx-font-size: 11px;");

            HBox threadsRow = new HBox(12, threadsLabel, threads);
            threadsRow.setAlignment(Pos.CENTER_LEFT);

            javafx.scene.control.Button clearCache = new javafx.scene.control.Button("一键清理缓存");
            // 只清 .part 临时文件和旧安装包，不动清单。
            javafx.scene.control.Label cacheStatus = new javafx.scene.control.Label();
            cacheStatus.setOpacity(0.65);
            cacheStatus.setStyle("-fx-font-size: 11px;");
            clearCache.setOnAction(e -> {
                clearCache.setDisable(true);
                cacheStatus.setText("正在清理…");
                final Path home = Metadata.HMCL_USER_HOME;
                final Path gameDir = Metadata.HMCL_USER_HOME.resolve("Game");
                Thread cleaner = new Thread(() -> {
                    // 清单（*.yup）是数据不是缓存，删掉就得重下 10MB，且会打断正在进行的下载，
                    // 所以这里只清理真正的临时产物。
                    long freed = deleteMatching(gameDir, ".part");
                    freed += deleteMatching(home, "launcher-installer.dmg");
                    long total = freed;
                    Platform.runLater(() -> {
                        cacheStatus.setText(String.format("已清理 %.1f MB", total / 1048576.0));
                        clearCache.setDisable(false);
                    });
                }, "wt-clear-cache");
                cleaner.setDaemon(true);
                cleaner.start();
            });

            javafx.scene.layout.VBox pathBox = new javafx.scene.layout.VBox(4);
            Runnable refreshPaths = () -> {
                pathBox.getChildren().clear();
                for (String path : WtSettings.launchPaths()) {
                    Label label = new Label("· " + path);
                    label.setStyle("-fx-font-size: 11px;");
                    javafx.scene.control.Button remove = new javafx.scene.control.Button("移除");
                    remove.setOnAction(e -> {
                        WtSettings.removeLaunchPath(path);
                        pathBox.getChildren().clear();
                    });
                    javafx.scene.layout.HBox row = new javafx.scene.layout.HBox(8, label, remove);
                    row.setAlignment(Pos.CENTER_LEFT);
                    pathBox.getChildren().add(row);
                }
            };
            refreshPaths.run();

            javafx.scene.control.Button addPath = new javafx.scene.control.Button("添加游戏目录…");
            addPath.setOnAction(e -> {
                javafx.stage.DirectoryChooser chooser = new javafx.stage.DirectoryChooser();
                chooser.setTitle("选择已有的安装目录");
                java.io.File dir = chooser.showDialog(null);
                if (dir != null) {
                    WtSettings.addLaunchPath(dir.getAbsolutePath());
                    refreshPaths.run();
                }
            });

            Label pathHint = new Label("添加后，点「启动游戏」会让你选择用哪个目录启动（含默认目录）");
            pathHint.setWrapText(true);
            pathHint.setMaxWidth(560);
            pathHint.setOpacity(0.6);
            pathHint.setStyle("-fx-font-size: 11px;");

            javafx.scene.control.ComboBox<String> priority = new javafx.scene.control.ComboBox<>();
            priority.getItems().addAll("低", "较低", "中", "较高", "高");
            priority.getSelectionModel().select(WtSettings.priority());
            priority.setPrefWidth(180);
            priority.valueProperty().addListener((observable, oldValue, newValue) ->
                    WtSettings.setPriority(priority.getSelectionModel().getSelectedIndex()));

            HBox priorityRow = new HBox(12, new Label("进程优先级"), priority);
            priorityRow.setAlignment(Pos.CENTER_LEFT);

            Label priorityHint = new Label(
                    "只调整系统分配 CPU 时间片的顺序，不会给游戏增加线程或 GPU 资源；"
                            + "机器空闲时没有区别，后台有重负载时高优先级更稳");
            priorityHint.setWrapText(true);
            priorityHint.setMaxWidth(560);
            priorityHint.setOpacity(0.6);
            priorityHint.setStyle("-fx-font-size: 11px;");

            CheckBox tuning = new CheckBox("系统级优化（防休眠 / 保留系统核心）");
            tuning.setSelected(WtSettings.systemTuning());
            tuning.selectedProperty().addListener((observable, oldValue, newValue) ->
                    WtSettings.setSystemTuning(newValue));

            Label tuningHint = new Label(
                    "macOS：阻止 App Nap 降频与系统休眠。"
                            + "Windows：保留系统核心、强制独显、关 Game DVR、独占全屏、"
                            + "高性能电源、关鼠标加速、开游戏模式");
            tuningHint.setWrapText(true);
            tuningHint.setMaxWidth(560);
            tuningHint.setOpacity(0.6);
            tuningHint.setStyle("-fx-font-size: 11px;");

            CheckBox adminTuning = new CheckBox("高级优化（需要管理员授权）");
            adminTuning.setSelected(WtSettings.adminTuning());
            adminTuning.selectedProperty().addListener((observable, oldValue, newValue) ->
                    WtSettings.setAdminTuning(newValue));

            Label adminHint = new Label(
                    "启动游戏时会弹一次系统授权框。\n"
                            + "macOS：关闭游戏目录的 Spotlight 索引、释放内存\n"
                            + "Windows：关闭网络节流、提高前台 CPU 占比、游戏目录排除杀毒扫描");
            adminHint.setWrapText(true);
            adminHint.setMaxWidth(560);
            adminHint.setOpacity(0.6);
            adminHint.setStyle("-fx-font-size: 11px;");

            CheckBox reuseOfficial = new CheckBox("复用官方启动器已安装的游戏");
            reuseOfficial.setSelected(WtSettings.useOfficialInstall());
            reuseOfficial.selectedProperty().addListener((observable, oldValue, newValue) ->
                    WtSettings.setUseOfficialInstall(newValue));

            javafx.scene.control.Button pickOfficial = new javafx.scene.control.Button("指定官方游戏目录…");
            javafx.scene.control.Label officialPath = new javafx.scene.control.Label();
            officialPath.setOpacity(0.7);
            officialPath.setStyle("-fx-font-size: 11px;");
            officialPath.setText(WtSettings.officialGameDir() == null
                    ? "未指定（使用自动查找）" : WtSettings.officialGameDir());
            pickOfficial.setOnAction(e -> {
                javafx.stage.DirectoryChooser chooser = new javafx.stage.DirectoryChooser();
                chooser.setTitle("选择官方启动器的游戏目录");
                java.io.File dir = chooser.showDialog(null);
                if (dir != null) {
                    WtSettings.setOfficialGameDir(dir.getAbsolutePath());
                    officialPath.setText(dir.getAbsolutePath());
                }
            });

            Label reuseHint = new Label("开启后直接读取已有的游戏文件并启动，不需要重新下载；重启应用生效");
            reuseHint.setWrapText(true);
            reuseHint.setMaxWidth(560);
            reuseHint.setOpacity(0.6);
            reuseHint.setStyle("-fx-font-size: 11px;");

            javafx.scene.control.Label gameDirLabel = new javafx.scene.control.Label();
            Runnable refreshGameDir = () -> {
                Path current = WtSettings.gameDirectory(Metadata.MINECRAFT_DIRECTORY);
                String custom = WtSettings.rawGameDirectory();
                gameDirLabel.setText(current + (custom == null ? "（默认）" : "（自定义）"));
            };
            refreshGameDir.run();
            gameDirLabel.setWrapText(true);
            gameDirLabel.setMaxWidth(560);
            gameDirLabel.setStyle("-fx-font-size: 11px;");

            javafx.scene.control.Button changeGameDir = new javafx.scene.control.Button("更改游戏目录…");
            changeGameDir.setOnAction(e -> {
                javafx.stage.DirectoryChooser chooser = new javafx.stage.DirectoryChooser();
                chooser.setTitle("选择游戏安装目录");
                java.io.File dir = chooser.showDialog(null);
                if (dir != null) {
                    WtSettings.setGameDirectory(dir.getAbsolutePath());
                    refreshGameDir.run();
                }
            });

            javafx.scene.control.Button resetGameDir = new javafx.scene.control.Button("恢复默认目录");
            resetGameDir.setOnAction(e -> {
                WtSettings.setGameDirectory(null);
                refreshGameDir.run();
            });

            javafx.scene.layout.HBox gameDirButtons = new javafx.scene.layout.HBox(10, changeGameDir, resetGameDir);
            gameDirButtons.setAlignment(Pos.CENTER_LEFT);

            javafx.scene.layout.VBox gameDirBox = new javafx.scene.layout.VBox(6, gameDirLabel, gameDirButtons);

            CheckBox gpuBox = new CheckBox("GPU 渲染加速（重启生效）");
            gpuBox.setSelected(WtSettings.gpuAcceleration());
            gpuBox.selectedProperty().addListener((obs, was, now) -> WtSettings.setGpuAcceleration(now));

            CheckBox p2p = new CheckBox("混合下载（CDN + P2P 同时）");
            p2p.setSelected(WtSettings.p2pEnabled());
            p2p.selectedProperty().addListener((observable, oldValue, newValue) ->
                    WtSettings.setP2pEnabled(newValue));

            Label p2pHint = new Label("默认关闭（仅用官方 HTTP，最稳定）；开启后 CDN 与 P2P 同时下载，速度上限更高");
            p2pHint.setWrapText(true);
            p2pHint.setMaxWidth(560);
            p2pHint.setOpacity(0.6);
            p2pHint.setStyle("-fx-font-size: 11px;");

            VBox pane = new VBox(14, title, threadsRow, threadsHint,
                    new javafx.scene.control.Separator(), clearCache, cacheStatus,
                    new javafx.scene.control.Separator(), addPath, pathHint, pathBox,
                    new javafx.scene.control.Separator(), gameDirBox,
                    new javafx.scene.control.Separator(), gpuBox,
                    new javafx.scene.control.Separator(), priorityRow, priorityHint,
                    new javafx.scene.control.Separator(), tuning, tuningHint,
                    new javafx.scene.control.Separator(), adminTuning, adminHint,
                    new javafx.scene.control.Separator(), reuseOfficial, reuseHint,
                    pickOfficial, officialPath,
                    new javafx.scene.control.Separator(), p2p, p2pHint);
            pane.setPadding(new Insets(24));
            return pane;
        }

        /// Parses whatever the user typed and applies it to the spinner.
        ///
        /// Invalid input falls back to the stored value instead of silently keeping a stale one.
        ///
        /// @param spinner the editable spinner
        /// @param factory its value factory
        private static void commitThreads(Spinner<Integer> spinner,
                                          SpinnerValueFactory.IntegerSpinnerValueFactory factory) {
            String text = spinner.getEditor().getText().trim();
            try {
                int parsed = Integer.parseInt(text);
                int clamped = Math.max(WtSettings.MIN_THREADS, Math.min(WtSettings.MAX_THREADS, parsed));
                factory.setValue(clamped);
                spinner.getEditor().setText(Integer.toString(clamped));
                WtSettings.setThreads(clamped);
            } catch (NumberFormatException e) {
                spinner.getEditor().setText(Integer.toString(factory.getValue()));
            }
        }

        /// Builds the about pane.
        ///
        /// @return the pane
        private static VBox buildAboutPage() {
            Label title = new Label("关于");
            title.setStyle("-fx-font-size: 20px; -fx-font-weight: bold;");

            Label name = new Label(Metadata.FULL_NAME);
            name.setStyle("-fx-font-size: 16px;");

            Label version = new Label("启动器版本：" + Metadata.VERSION);
            Label author = new Label("作者：Seavont");
            Label engine = new Label("下载引擎：自研 BitTorrent 客户端");
            Label sloe = new Label("优化引擎：自研 System-level optimisation engine（SLOE）");
            Label thanks = new Label("界面 UI 基于 HMCL（GPL-3.0）");

            VBox pane = new VBox(10, title, name, version, author, engine, sloe, thanks);
            pane.setPadding(new Insets(24));
            return pane;
        }
    }

    /// Deletes files ending with a given suffix and returns how many bytes were freed.
    private static long deleteMatching(Path root, String suffix) {
        long freed = 0;
        if (!java.nio.file.Files.isDirectory(root)) {
            return 0;
        }
        try (var stream = java.nio.file.Files.walk(root)) {
            for (Path path : stream.toList()) {
                if (java.nio.file.Files.isRegularFile(path)
                        && path.getFileName().toString().endsWith(suffix)) {
                    try {
                        freed += java.nio.file.Files.size(path);
                        java.nio.file.Files.deleteIfExists(path);
                    } catch (java.io.IOException ignored) {
                        // 文件被占用就跳过
                    }
                }
            }
        } catch (java.io.IOException ignored) {
            // 目录不存在或没有权限
        }
        return freed;
    }

    /// Wraps a page so long content can be scrolled with the wheel.
    ///
    /// The scroll pane is transparent so the custom background image still shows through.
    private static javafx.scene.control.ScrollPane scrollable(javafx.scene.Node node) {
        javafx.scene.control.ScrollPane pane = new javafx.scene.control.ScrollPane(node);
        pane.setFitToWidth(true);
        pane.setHbarPolicy(javafx.scene.control.ScrollPane.ScrollBarPolicy.NEVER);
        pane.setVbarPolicy(javafx.scene.control.ScrollPane.ScrollBarPolicy.AS_NEEDED);
        pane.setStyle("-fx-background: transparent; -fx-background-color: transparent;");
        return pane;
    }

}
