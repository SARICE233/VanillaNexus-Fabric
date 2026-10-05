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

## ⚠️ 仅安装在服务端

**这是服务端模组，不要装进客户端。** mod 元数据已声明 `"environment": "server"`。

## 功能

与主版本一致：服务器状态推送（TPS/MSPT/内存/区块/实体/玩家坐标）、玩家事件实时推送
（加入/离开/死亡/换维度/达成成就）、按维度世界统计、玩家统计批量、成就明细同步（仅含
成就界面可见的进度，不含配方解锁型）、性能告警、远程白名单管理、SQLite 持久化、
离线缓冲补发、`/vwl` 管理命令与运行时总开关。

在线时长读的是**原版 `play_time` 统计**（全历史、随存档持久化），与 [TabInfo](../../../server-note/tabinfo)
在 Tab 列表显示的时长**同源一致**——Tab 上显示多久，网站就是多久。

**假人排除**：Chunkloader / Carpet 等假人模组的合成玩家（`ServerPlayer` 子类）不计入
在线人数、玩家统计，也不触发任何玩家事件（`excludeFakePlayers` 可关）。

**假人机制修复**：睡觉比例只算真人（假人不睡却占跳夜分母，`fixFakePlayerSleep` 可关）；
发给客户端的 Tab 玩家列表包剔除假人条目，Tab 显示的玩家数恢复真实（`fixFakePlayerTabList` 可关）。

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
  "secret": "改成 16 字符以上的随机串",
  "enabled": true,
  "serverId": "main",
  "excludeFakePlayers": true,
  "fixFakePlayerSleep": true,
  "fixFakePlayerTabList": true,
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

- `url`：网站接收端地址，必须以 `http://` 或 `https://` 开头，否则拒绝启动
- `pollIntervalSeconds`：轮询间隔，即指令往返延迟上界
- 密钥强度要求与主版本一致：为空 / 默认值 / 短于 16 字符 → 拒绝启动

## 游戏内命令

| 命令 | 说明 |
| --- | --- |
| `/vwl status` | 查看 服务开关 / 网站可达性 / 待发队列长度 |
| `/vwl on` / `/vwl off` | 运行时总开关（写回配置文件，重启仍有效） |
| `/vwl stats` | 入队一次全量快照（随下次 POST 发出） |
| `/vwl whitelist add\|remove <玩家>` | 手动管理白名单 |
| `/vwl reload` | 重载配置并重启上报 |

以上均要求管理员权限。

## 网站端接入

实现一个接收 POST 的 HTTP 端点（示例用 curl 模拟服务端上报）：

```bash
curl -X POST https://你的网站/vwl/ingest \
  -H "Content-Type: application/json" \
  -d '{"type":"ingest","secret":"...","server_id":"main",
       "protocol_version":1,"impl":"fabric-http","impl_version":"...",
       "sent_at":0,"messages":[ ...消息对象... ]}'
```

- 校验 `secret`，不匹配返回 401/403
- `messages` 里的每个对象就是 WS 版协议里的同名消息，整体解析即可
- 需要下发指令时，在响应体返回 `{"commands":[{"id":"wl-1","type":"whitelist_add","player_name":"Steve"}]}`
- 指令执行结果（`whitelist_result`）会在下一次 POST 的 `messages` 里出现

**完整信封定义、投递语义与错误码见 [`PROTOCOL.md`](./PROTOCOL.md)。**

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
