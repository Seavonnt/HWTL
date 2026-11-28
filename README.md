# HWTL · 非官方构建（纯 P2P 版）

War Thunder 第三方启动器，界面基于 HMCL 开源框架。

本构建与原版的唯一区别：**移除了官方 CDN 下载引擎和 WTLive 接口**。

## 与官方构建的差异

| 功能 | 官方构建 | 本构建 |
|---|---|---|
| 游戏下载 | CDN（数十 MiB/s）+ P2P | **仅 P2P** |
| 涂装/瞄具浏览 | WTLive 接口 | **已移除** |
| 复用官方启动器 | 支持 | 支持（只读，不下载） |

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

## 许可

原项目 HMCL 采用 GPL-3.0-or-later WITH AdditionRef-HMCL，本构建保留全部版权与许可声明。
