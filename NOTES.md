# 逆向记录：战雷更新协议与客户端结构

本文件记录从官方 launcher 实际运行中观测到的行为，供实现参考。所有信息来自本机
`~/WarThunderLauncherLogs/*.txt` 与 `/Applications/WarThunderLauncher.app` 的静态结构，
未经任何修改或绕过。

## 1. macOS 客户端布局

```
/Applications/WarThunderLauncher.app
├── Contents/MacOS/launcher            Dagor 引擎 + Sciter UI，x86_64
├── Contents/Frameworks/sciter-osx-64.dylib
├── Contents/Resources/launcherr.dat   4.2MB zip：.nut 脚本 + HTML/CSS，带签名校验
└── Contents/WarThunder.app            游戏本体
    ├── Contents/MacOS/aces            主程序，x86_64
    ├── Contents/MacOS/BEClient_x64.dylib   BattlEye
    └── Contents/Resources/game/       游戏数据（本机约 74GB）
        ├── warthunder.yup             更新清单，bencode，9.9MB
        ├── warthunder_old.yup         上一版清单
        ├── yupmaster.blk              更新主服务器
        ├── yupartner.blk              partner = "gaijin"
        └── config.blk                 设置，含 language / video / download
```

## 2. 更新协议

| 步骤 | 请求 | 响应 |
|---|---|---|
| 1 | `GET https://yupmaster.gaijinent.com/yuitem/get_version.php` | 纯文本版本号，例 `2.59.0.86` |
| 2 | `GET https://yupmaster.gaijinent.com/yuitem/get_yup.php` | 纯文本，当前清单的 SHA-1 |
| 3 | `GET https://aws-yup-distr-01.gaijinent.com/<sha1>.yup` | bencode 清单 |
| 4 | `GET https://yupmaster.gaijinent.com/launcher/cdn_conf.php` | JSON：镜像、限速、tracker |
| 5 | `GET {seed_url}{path}` | 内容文件本体 |

清单是**内容寻址**的：`warthunder.yup` 自身的 SHA-1 就等于它的下载文件名。
本机已验证一致：

```
shasum -a 1 warthunder.yup
df4aa0e56911963fe06e0d7910b1350bf5f899b4
```

### cdn_conf.php 响应要点

```json
{
  "status": "OK", "project": "warthunder", "tag": "production",
  "speed_min": 5242880, "speed_good": 8388608,
  "trackers": ["udp://yuptracker.gaijinent.com:27022/announce"],
  "seeds": [{"url": "http://seed-gc-lx-01.cdn.gaijin.net/content/", "tier": 3, "https": 1}]
}
```

- `seeds` 按请求来源 IP 返回不同区域的节点（本机返回 `city: Shanghai`）
- 大文件同时走 BitTorrent，tracker 见 `trackers`
- 下载器按 `speed_min` / `speed_good` 做节点测速排序

## 3. warthunder.yup 结构

bencode 字典，关键字段：

```
d
  10:created by     21:yupgen version 1.8.50
  13:creation date  i1792761632e
  4:info d
    5:files l
      d 6:length i18777520e 5:mtime i1792758910e
        4:path l 15:aces.vromfs.bin e
        4:sha1 20:<20 字节原始 SHA-1> e
      d 4:attr 1:p 6:length i96848e 4:path l 2:.p 1:0 e e
```

- 真实文件带 20 字节二进制 `sha1`
- `attr:p` 的记录是占位标记（路径在 `.p/` 下），**不是文件**，校验时必须排除
- `zip` / `zipp` 是文件记录上的**兄弟字段**，不是嵌套字典——这点很容易解析错

本机统计：

```
entries       = 23997
contentFiles  = 11999   （排除 11998 个占位记录）
totalBytes    ~ 161.3 GiB
本地校验       = 8234 ok / 3765 missing / 0 corrupt
```

缺失的 3765 个主要是 `content.hq/*`（UHD 高清包）与 `BattlEye/*`，本机装的是 minimal。

## 4. 启动参数

官方 launcher 在 macOS 上的调用（来自日志）：

```
exePath    = ../../..            → 直接启动 WarThunder.app bundle
parameters = -forcestart -add_file_to_report <launcher日志路径>
             [-skip_pkg_validation]   当 ignoreGameUpdate 开启时
```

Epic / DMM 渠道另有 `-epic_token` / `-dmm_token`，Gaijin 官方渠道**没有**票据参数。

## 5. 登录

- 命令行不带票据，游戏目录里也没有 `login.blk` / `session` 之类的凭据文件
- 登录界面在游戏本体内完成
- 因此第三方启动器**不需要实现任何鉴权**，只需更新文件 + 拉起进程

## 6. 需要注意

- BattlEye 存在（`BEClient_x64.dylib`），任何注入 / 内存改写都会被检测，只能走"改文件"路线
- 遥测：`client-stats.gaijin.net:20011`，prefix `production.launcher.mac.`
- `launcherr.dat` 带签名（日志中 `sign match`），改官方 UI 会失效，因此应自绘界面

## 7. 本 fork 的数据目录

默认值改为平台惯例路径，不再写进进程工作目录（macOS 上常常是桌面或 app bundle 内部）：

```
~/Library/Application Support/ThunderLauncher/
├── Game/             游戏文件（默认下载目标）
├── dependencies/     运行时依赖
├── config/           配置
├── state/            状态
├── cache/            缓存
└── logs/             日志
```

各平台解析规则见 `OperatingSystem.getApplicationDataDirectory`：

| 平台 | 路径 |
|---|---|
| macOS | `~/Library/Application Support/<name>` |
| Windows | `%APPDATA%\<name>` |
| Linux/BSD | `$XDG_DATA_HOME/<name>`，否则 `~/.local/share/<name>` |

覆盖方式：

- `-Dhmcl.home=<path>` 或 `HMCL_USER_HOME`：整体数据根目录
- `-Dhmcl.dir=<path>` 或 `HMCL_LOCAL_HOME`：仅 launcher 本地目录
- **便携模式**：启动点旁边若已存在 `.hmcl` 目录则自动启用，且不会自动创建

## 8. 客户端类型（已用真实清单验证）

清单请求不需要任何神秘参数，只要 `project`：

```
GET https://yupmaster.gaijinent.com/yuitem/current_yup.php?project=warthunder           → 302 到 <sha1>.yup
GET https://yupmaster.gaijinent.com/yuitem/current_yup.php?project=warthunder&torrent=1 → 302 到 <sha1>.torrent
GET https://yupmaster.gaijinent.com/yuitem/current_yup.php?project=warthunder&tag=dev   → 测试服清单
```

`tag` 省略等价于 `production`。`dev-stable` 目前与 production 相同；`nightly` 无响应。

### 包定义的真正位置

清单顶层有四个键：`created by`、`creation date`、`info`、`scilauncher2`、`yup`。

- `info` 是一份 **BitTorrent metainfo**：`files`（含 sha1）、`name`、`piece length`、`pieces`、`version`
- **`yup.tags` 才是包定义**，形如 `tags[包名][平台] = 通配符列表`

通配符是 Windows 风格反斜杠，macOS 的平台键是 `mac`：

```
pack_pkg_main[mac]             = content.hq\hq_tex\*.*, content.hq\pkg_cockpits\*.*, patch\..., sound\*dialogs*.bank
pack_pkg_uhq_vehicles[mac]     = content.hq\uhq_vehicles\*.*, patch\content.hq\uhq_vehicles\*.*
pack_pkg_uhq_aircraft[mac]     = content.hq\uhq_aircraft\*.*, …
pack_pkg_uhq_environment[mac]  = content.hq\uhq_environment\*.*, …
pack_ignore[mac]               = BattlEye\*.*, win32\*, win64\*, linux64\*, redist\*, locales\*.pak, icon.ico, …
exe / app / bin / sign[mac]    = mac.zip, mac_cef_bin.zip / mac_app.zip / frameworks.zip … / mac_sign.zip
```

计算规则：从全部文件出发，先排除 `pack_ignore`，再排除所有 `pack_*` 命中的文件，
然后按所选客户端加回对应包。**`pkg_*` 不是目录名而是文件名前缀**（如
`pkg_infantry_uk_m8_webbing.dxp.bin`），不能靠路径段判断归属。

### 四个选项的体积（实测，2026-11）

| 选项 | 正式服 2.59.0.96 | 测试服 2.60.0.29 |
|---|---|---|
| 最小化 | 3680 文件 / 23.18 GiB | 3697 文件 / 23.24 GiB |
| 完整客户端 | 8250 文件 / 71.08 GiB | 8316 文件 / 72.43 GiB |
| 超高清完整客户端 | 10330 文件 / 146.89 GiB | 10414 文件 / 149.31 GiB |

对照：整套清单共 12025 个真实文件 / 161.42 GiB。

官方另有 `uhd_ground` / `uhd_aircraft` 两个细分选项，`uhd_all` 是两者的并集。

## 9. 其它已验证的事实

1. **清单是内容寻址的**：`<sha1>.yup` 的文件名即其自身 SHA-1，两次下载均校验通过。
2. **占位记录**：旧版清单用 `attr:p` 标记；新版（launcher 1.0.3.82 起）改为**没有 `sha1` 字段**。
   统计与校验一律要过滤掉，否则会多算约 12000 条。
3. **`pack_ignore` 解释了"文件缺失"**：macOS 上 BattlEye、win32/win64、linux64 等本就应排除，
   早期把这类文件算成缺失是误判。
4. **官方启动器下载入口**（用于逆向，不是本项目的分发途径）：

   ```
   https://yupmaster-proxy-02.gaijin.net/launcher/current.php?id=WarThunderLauncherOSX&distr=jvqumell2&ct=…
   → 302 → …/wt_launcher_osx_<version>.dmg
   ```

   macOS 的 app id 是 `WarThunderLauncherOSX`；不带 `OSX` 会拿到 Windows 的 `.exe`。
   dmg 内的 `launcherr.dat` 是可解压的 zip，含全部 Squirrel 脚本，是查协议细节的可靠来源。

## 10. 内容文件的分发（未打通）

清单**本身即 torrent**：`current_yup.php?project=…&torrent=1` 返回的 `.torrent` 与
`current_yup.php?project=…` 返回的 `.yup` 逐字节相同（已 `cmp` 验证）。
`info` 段就是 BitTorrent metainfo：`name`（= 内容 ID）、`piece length`（1 MiB）、`pieces`、
`files[]`。所以下载天然分块且可按 piece 校验。

两条获取通道：

| 通道 | 状态 |
|---|---|
| BitTorrent | tracker `udp://yuptracker.gaijinent.com:27022/announce` DNS 可解析、端口可达（`188.42.48.85:27022`） |
| HTTP seed | 需要 `cdn_conf.php` 返回的、按地区签名的 seed 列表 |

**卡点：`cdn_conf.php` 的参数未公开。** 裸请求与 `project` / `tag` / `distr` / `ct` /
`launcherid` 等组合一律返回 `{"error":"Wrong request"}`，且该请求由 Dagor 原生层发起，
`.nut` 脚本里没有构造代码（脚本里只找到 `current_yup.php`）。

直接猜 seed 路径全部失败：

```
https://cdnnow-distr.gaijinent.com/<path>                 404
https://04-warthunder-cdnnow-s3.cdn.gaijin.net/<path>     403   ← 主机存在，但需要签名
http://seed-gc-lx-01.cdn.gaijin.net/content/<path>        404
```

结论：HTTP seed 需要签名，短期内只能走 BitTorrent；或逆向 Dagor 二进制拿签名参数。

### BitTorrent 实测（可行）

对正式服清单（`f8241299…`）做了一次真实拉取：

```
info_hash  = e107401ee71a98fc27bd186a5e5b9f32fe302283
tracker    = yuptracker.gaijinent.com:27022 (UDP, 188.42.48.85)
announce   = interval 1800s, seed 9, leech 4914, 返回 50 个 peer
TCP 可达   = 6/50（多数 peer 只接受 uTP 或不可达）
实测结果   = 从 136.61.247.180:27032 拉到 piece 0（1 MiB），SHA-1 与清单 pieces[0] 一致
```

要点：

- 协议就是标准 BEP-3，`info_hash` = `info` 段原始字节的 SHA-1
- peer 端口绝大多数是 27032
- **块会乱序到达**，必须按消息里的 `offset` 写入，不能按到达顺序拼接（踩过一次）
- 可达率只有约 12%，要提速得多开 peer 连接，或补上 HTTP seed

本地留存的调研产物：

- `/tmp/lr/unpacked` — 官方启动器解包出的 40 个 Squirrel 脚本
- `/tmp/wt_new.yup` — 正式服清单（2.59.0.96）
- `/tmp/wt_dev.yup` — 测试服清单（2.60.0.29）




