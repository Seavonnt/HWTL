# HWTL · 非官方构建（纯 P2P 版）

War Thunder 第三方启动器，界面基于 HMCL 开源框架。

> **注意：仓库源码与发行版不一致。**
>
> - 本仓库源码是**精简版**：移除了官方 CDN 下载引擎和 WTLive 接口
> - Release 里提供的安装包是**完整版**：包含 CDN 下载、混合下载、WTLive 涂装/瞄具
>
> 想自己构建完整版，需要另外实现 CDN 下载部分。

## 与完整版的差异（仅指源码）

| 功能 | 发行版（完整） | 本仓库源码（精简） |
|---|---|---|
| 游戏下载 | CDN + P2P 混合 | **仅 P2P** |
| 涂装/瞄具浏览 | WTLive | **已移除** |
| 复用官方启动器 | 支持 | 支持（只读，不下载） |
| GPU 渲染加速 | 支持 | 支持 |

## 行为说明

- 点击「下载游戏 / 更新游戏」→ 使用自研 BitTorrent 客户端
- 插件页搜索 → 提示「当前为非官方构建版本，已移除 WTLive 的 API 密钥」
- 「混合下载」开关在本构建中无效

## 构建

需要 JDK 21 与本地 Gradle（不使用 wrapper，避免联网下载）。

```bash
cd hmcl-src
gradle :HMCL:shadowJar
```

产物：`HMCL/build/libs/HMCL-3.17.SNAPSHOT.jar`

打包成 macOS 应用需要 `jpackage`；Windows 便携版解压后运行 `HWTL.bat`。

## 目录

```
hmcl-src/          HMCL 源码（已改名为 HWTL）
  HMCLCore/        核心：BT 客户端、DHT、安装器、游戏配置
  HMCL/            界面：JavaFX + HMCL 框架
build.sh           构建脚本
NOTES.md           协议逆向记录（.yup 格式、目录结构、启动参数）
tools/             调试工具
wt-changes.patch   相对上游 HMCL 的改动
```

## 下载

| 平台 | 文件 |
|---|---|
| macOS | [HWTL-3.18-macos.dmg](https://github.com/Seavonnt/HWTL/releases/latest) |
| Windows | [HWTL-3.18-windows.zip](https://github.com/Seavonnt/HWTL/releases/latest) |

Windows 解压后运行 `HWTL.bat`；macOS 打开 dmg 拖入 Applications。

## 许可

本项目基于 [HMCL](https://github.com/HMCL-dev/HMCL)（GPL-3.0-or-later WITH AdditionRef-HMCL）二次开发，
遵循 GPL-3.0 发布，完整条款见 [LICENSE](LICENSE)。界面与框架版权归 HMCL 开发者所有。

War Thunder 是 Gaijin Entertainment 的商标，本项目与 Gaijin 无关联。
