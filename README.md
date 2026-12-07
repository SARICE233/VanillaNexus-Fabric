# VanillaWhitelist（Fabric 1.21.11 · HTTP 传输版）

[![Minecraft](https://img.shields.io/badge/minecraft-1.21.11-brightgreen)](https://minecraft.net)
[![License](https://img.shields.io/badge/license-MIT-blue)](LICENSE)

> ⚠️ **开发中 (Alpha)** — 功能基本可用，但可能存在 Bug 与协议变动。

VanillaWhitelist 家族中面向 **Minecraft 1.21.11** 的 Fabric 版本。
与主版本（Paper / Fabric 26.x / NeoForge，WebSocket 传输）功能一致，
但**传输层换成了 HTTP 短请求**：没有长连接，就没有保活、闪断、半开检测、重连退避这一整类问题。

## 为什么这个版本不用 WebSocket

主版本的 README 里记录了一大串 WS 长连接的补丁：保活间隔调参、空置暂停后的心跳兜底、
"到底是谁先断的"排查日志……这些都是长连接的固有代价。本版本反其道而行：

- **每 10 秒（可配）一次 HTTP POST**，把待发消息批量送到网站，响应体里捎回待执行指令；
- 请求-响应天然免保活；网站空闲超时、反向代理、CDN 都不会切断任何东西；
- 网站端只需要一个能处理 POST 的后端——**纯 PHP 虚拟主机也能接**（WS 服务端跑不了的场合）；
- 代价：指令（白名单增删）的往返延迟上界为一个轮询周期（默认 10 秒）。对白名单操作来说完全够用。

消息载荷（`server_stats` / `world_stats` / `player_stats_batch` / `player_advancements` /
`player_event` / `performance_alert` / `whitelist_result`）与 WS 版 v1 协议**完全一致**，
网站端可以复用同一套消息解析。差异只在传输信封，见 [`PROTOCOL.md`](./PROTOCOL.md)。

## 服务端必需 · 客户端可选

- **服务端必须安装**：白名单、上报、称号数据都在服务端。
- **客户端可选**：装上同一个 jar 后，`/playertitle gui` 会打开客户端富 GUI（渐变标题、进度条、点击操作）。
- **不装客户端也有兜底**：服务端会自动回退到原版容器 GUI（仓库/矿物商店/成就商店），功能不缺失。
- 客户端与服务端通过自定义 Payload 握手；未握手的原版客户端永远走容器 GUI，不会报错。

## 功能

与主版本一致：服务器状态推送（TPS/MSPT/内存/区块/实体/玩家坐标）、玩家事件实时推送
（加入/离开/死亡/换维度/达成成就）、按维度世界统计、玩家统计批量、成就明细同步（仅含
成就界面可见的进度，不含配方解锁型）、性能告警、远程白名单管理、SQLite 持久化、
离线缓冲补发、`/vwl` 管理命令与运行时总开关。

在线时长读的是**原版 `play_time` 统计**（全历史、随存档持久化），与 [TabInfo](../../../server-note/tabinfo)
在 Tab 列表显示的时长**同源一致**——Tab 上显示多久，网站就是多久。

**假人排除**：Chunkloader / Carpet 等假人模组的合成玩家（`ServerPlayer` 子类）不计入
在线人数、玩家统计，也不触发任何玩家事件（`excludeFakePlayers` 可关）。

**假人机制修复**：睡觉比例只算真人（假人不睡却占跳夜分母，`fixFakePlayerSleep` 可关）。
Tab 列表**保留显示**假人条目；头部"在线人数"的口径由 TabInfo 的 `header` 模板负责
（`{online}` 只数真实玩家）。方块放置/破坏与玩家事件排除假人；`chunks_generated` 无法
区分来源，协议里用 `chunks_generated_scope` 明确标注含区块加载器假人。

## 称号系统（playertitle）

- **Tab 前缀**：`[组织-玩家] 称号`，逐字符渐变/彩虹/波浪/故障着色；与 tabinfo 组合显示，
  反射失败自动降级为原版玩家名。
- **称号 buff**：佩戴称号后每 20 tick 续期，配置在 `config/vanillawhitelist-titles.json`。
- **GUI**：`/playertitle gui`。客户端装了模组 → 富界面（渐变、进度、点击兑换）；没装 → 原版容器界面兜底。
  矿物商店左键自动提交背包中的对应矿物，达标即解锁并佩戴；仓库点击佩戴。
- **矿物商店 5 称号**：万磁王（铁锭 9999）、闪耀的王老五（钻石 9999）、WTU土豪金
  （金锭 9999）、我有炼铜癖！（铜锭 9999）、下界统御（下界合金碎片 999，故障风格）。
- **成就商店**：初出茅庐(10)/探险家(50)/成就猎人(100)，按可见成就数自动解锁，GUI 可兑换。
- **随机佩戴**：`/playertitle random` 从已解锁且启用的称号里随机选一个。
- **组织/公会**：`/playertitle guild <create|invite|join|leave|kick|promote|demote|transfer|info|top|gui|task|contribute|chat|bank|buff>`；
  `gui` 打开双版公会界面(经验条/成员贡献/银行占用/buff 阈值)；银行页可直接存入主手或取出 64 个；
  每日捐献 64 个物品可领取 500 公会经验 + 50 贡献。
  公会等级按累计贡献提升，2/3/5 级解锁速度/急迫/抗性 buff；公会银行支持存取。
- **控制台特权**（仅控制台）：`/playertitle lock fuzhu <玩家>`、`lock pain <玩家>`、`lock remove <玩家>`。
  被锁玩家获得附魔木棍：腐竹双击左键传送目标回出生点、左键生物抹除；疼痛右键施加
  15 秒黑暗+缓慢并召唤闪电。

## 本地累计与远端恢复

- 每个玩家在 `config/data.db` 的 `player_totals` 表里保留一行最新累计值（约 200–300 字节/人，
  1 万玩家约 2–3 MB），口径为「原版全历史 + 模组方块计数」。
- 登录/离开/每 10 分钟自动刷新；首次启动扫描 `world/stats`、`world/advancements`、
  `world/playerdata` 与 `usercache.json`，把离线玩家也导入。
- 网站数据丢失后，管理员执行 `/vwl resync`（或网站下发 `player_data_request`），
  服务器会分页回传 `player_totals_snapshot`（500 人/页），网站据此重建基线。
- `/vwl import` 可强制重新扫描世界文件（MAX 合并，不会把已有数据改小）。
- 注意：恢复要生效，网站必须把 `player_totals_snapshot` 落库；只记日志的接收端不会更新数据。
- `/vwl status` 会显示 `协议 v? / HTTP / 响应字节数 / 验签 / nonce`；v1 空响应约 15B，v2 空响应约 58B。

## 环境要求

| 项 | 版本 |
| --- | --- |
| Minecraft | **1.21.11** |
| Fabric Loader 0.19.5+ / Fabric API 0.141.6+ | 必需 |
| Java | **21** 或更高 |

> 注意：1.21.11 仍需要 Mojang 官方映射（`build.gradle` 里已配置），这与 26.x 起的
> "无混淆免映射"不同；本仓库用传统 `fabric-loom` 插件 ID + `officialMojangMappings()`。

## 安装

1. 安装 Fabric 服务端（1.21.11）+ Fabric API
2. 把 `vanillawhitelist-<版本>.jar` 放进 `mods/`
3. 启动服务器，首次运行会在 `config/` 下生成 `vanillawhitelist.json`，填好 `url` 和 `secret`

## 配置

`config/vanillawhitelist.json`：

```json
{
  "url": "https://你的网站/vwl/ingest",
  "allowInsecureHttp": false,
  "secret": "改成 16 字符以上的随机串",
  "enabled": true,
  "serverId": "main",
  "protocolVersion": 2,
  "fallbackToV1OnSignatureFailure": false,
  "excludeFakePlayers": true,
  "fixFakePlayerSleep": true,
  "pollIntervalSeconds": 10,
  "pushIntervalSeconds": 30,
  "worldStatsIntervalSeconds": 300,
  "playerStatsIntervalSeconds": 600,
  "alertsEnabled": true,
  "tpsWarning": 15.0,
  "tpsCritical": 10.0,
  "memoryPercentWarning": 85.0,
  "memoryPercentCritical": 95.0,
  "alertCooldownSeconds": 300,
  "debug": false
}
```

- `url`：网站接收端地址，必须是 `https://`；`http://` 只有在 `allowInsecureHttp: true` 时才放行
- `pollIntervalSeconds`：轮询间隔，即指令往返延迟上界
- 密钥强度要求与主版本一致：为空 / 默认值 / 短于 16 字符 → 拒绝启动
- **响应签名**：网站必须在 2xx 响应头返回 `X-VWL-Signature: hex(HMAC-SHA256(secret, 响应体))`，
  并在响应体回显请求里的 `nonce`；缺失或校验失败时指令会被忽略（遥测不受影响）。

## 游戏内命令

| 命令 | 说明 |
| --- | --- |
| `/vwl status` | 查看 服务开关 / 网站可达性 / 待发队列长度 |
| `/vwl on` / `/vwl off` | 运行时总开关（写回配置文件，重启仍有效） |
| `/vwl stats` | 入队一次全量快照（随下次 POST 发出） |
| `/vwl whitelist add\|remove <玩家>` | 手动管理白名单 |
| `/vwl whitelist addtemp <玩家> <小时>` | 临时白名单，到期自动移除 |
| `/vwl whitelist temps` | 查看未到期的临时白名单 |
| `/vwl reload` | 重载配置并重启上报 |
| `/vwl protocol <1\|2>` | 切换上报协议(v1 仅灰度；v2 为 nonce+签名) |
| `/vwl top <metric> [n]` | 玩家排行(playtime/blocks/deaths/kills/advancements) |
| `/vwl export` | 导出玩家累计 CSV + JSON 到 `config/vwl-exports/` |
| `/vwl doctor` | 一键自检配置/存储/网站验签 |
| `/vwl audit [n]` | 查看最近远端指令审计 |
| `/vwl report` | 累计玩家、总时长、队列、临时白名单摘要 |
| `/vwl resync` | 分页回传本地玩家累计快照（远端数据丢失恢复用） |
| `/vwl import` | 强制重新扫描世界文件导入离线玩家累计 |
| `/playertitle ...` | 称号/GUI/公会/控制台特权，见「称号系统」一节 |

以上 `/vwl` 命令均要求管理员权限；`/playertitle` 的玩家命令不需要管理员。

## 网站端接入

实现一个接收 POST 的 HTTP 端点（示例用 curl 模拟服务端上报）：

```bash
curl -X POST https://你的网站/vwl/ingest \
  -H "Content-Type: application/json" \
  -d '{"type":"ingest","secret":"...","server_id":"main",
       "protocol_version":2,"impl":"fabric-http","impl_version":"...",
       "sent_at":0,"nonce":"<32 位十六进制>","messages":[ ...消息对象... ]}'
```

- 校验 `secret`，不匹配返回 401/403
- `messages` 里的每个对象就是 WS 版协议里的同名消息，整体解析即可
- 需要下发指令时，在响应体返回 `{"nonce":"<与请求相同>","commands":[{"id":"wl-1","type":"whitelist_add","player_name":"Steve"}]}`，
  并用 secret 对响应体原始字节做 HMAC-SHA256，放进 `X-VWL-Signature` 响应头
- 指令执行结果（`whitelist_result`）会在下一次 POST 的 `messages` 里出现

**完整信封定义、投递语义与错误码见 [`PROTOCOL.md`](./PROTOCOL.md)。**
**网站端从 v1 升级到 v2（HTTPS + nonce + HMAC 签名）请看 [`WEBSITE-UPGRADE.md`](./WEBSITE-UPGRADE.md)。**

## 从源码构建

```bash
./gradlew build
```

需要 **JDK 21**。产物在 `build/libs/vanillawhitelist-<版本>.jar`。

## 技术说明

- 传输：JDK 自带 `java.net.http.HttpClient`，无第三方 HTTP/网络依赖
- JSON：使用 Minecraft 自带的 Gson
- 持久化：SQLite（`sqlite-jdbc` 打包在嵌套 jar 中）
- 方块放置与成就计数依赖 **Mixin** —— Fabric API 没有这两个事件

## 许可

MIT
