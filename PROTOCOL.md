# VanillaWhitelist HTTP 传输协议（1.21.11 Fabric 版）

> **协议版本：v1（HTTP 信封）** ｜ 消息载荷与 WS 版 v1 完全一致
>
> 本变体与主版本（Paper / Fabric 26.x / NeoForge，WebSocket）的唯一差异是**传输层**：
> 没有长连接，服务端定时向网站 POST 批量消息，指令随响应捎回。

## 1. 模型

```
服务端（本模组）                    网站（接收端）
     │  每 pollIntervalSeconds（默认 10s）        │
     │ ───── POST /vwl/ingest ──────────────────> │  校验 secret
     │      { secret, server_id, messages:[…] }    │  处理 messages
     │ <───── HTTP 200 {"commands":[…]} ────────  │  捎回待执行指令
     │                                             │
     │  指令结果（whitelist_result）进入待发队列，   │
     │  随下一次 POST 的 messages 回传              │
```

- **上行**：`server_stats` / `world_stats` / `player_stats_batch` / `player_advancements` /
  `player_event` / `performance_alert` / `whitelist_result`。
  每条消息的**字段与 WS 版 v1 协议逐字一致**（含 `protocol_version` 字段），
  网站端可复用同一套消息解析。
- **下行**：`whitelist_add` / `whitelist_remove`，字段与 WS 版一致，包在响应的 `commands` 数组里。

## 2. 上报信封

```json
{
  "type": "ingest",
  "secret": "配置里的 secret",
  "server_id": "main",
  "protocol_version": 1,
  "impl": "fabric-http",
  "impl_version": "1.0.6-alpha-1.21.11",
  "sent_at": 1760000000000,
  "messages": [ { …消息对象… }, { …消息对象… } ]
}
```

- `messages` 可能为空数组（没有新消息也要 POST，用来取指令 + 让网站知道服务端在线）
- 服务端连续多个周期没有玩家在线且 tick 暂停时，`messages` 里会包含心跳用的
  `server_stats`（由空服暂停兜底线程补发，行为与 WS 版一致）

## 3. 响应

```json
{ "commands": [ { "id": "wl-1", "type": "whitelist_add", "player_name": "Steve" } ] }
```

| 状态码 | 语义 | 服务端行为 |
| --- | --- | --- |
| 2xx | 投递成功 | 清空本轮批次；执行 `commands` |
| 401 / 403 | secret 不一致 | 记日志（含提示）；消息转存离线队列重试 |
| 其他 / 超时 / 网络错误 | 暂时不可达 | 消息转存离线队列重试；恢复后自动补发 |

`commands` 缺省或为空数组均可（响应体甚至可以为空）。

## 4. 投递语义

- **至少一次**：只有拿到 2xx 才算投递成功；失败的消息写入本地 SQLite 队列（上限 1000 条，
  超出丢最旧），恢复后优先补发。网站端应以消息 `type` + 时间戳幂等处理。
- **指令至少执行一次**：网站下发指令后若未在预期时间内看到 `whitelist_result`（上界约为
  2 个轮询周期），可安全重发同 `id` 指令；服务端对重复指令返回 `ALREADY_WHITELISTED` /
  `NOT_WHITELISTED`，不会造成破坏。
- `whitelist_result` 的字段（`id` / `action` / `success` / `player_name` / `error`）与 WS 版一致，
  错误码一致：`PLAYER_NAME_EMPTY` / `PLAYER_NAME_INVALID_LENGTH` / `PLAYER_NAME_INVALID_CHARS` /
  `NOT_WHITELISTED` / `WHITELIST_DISABLED` / `ALREADY_WHITELISTED` / `INTERNAL_ERROR`。

## 5. 与 WS 版的消息差异

仅两处，均为兼容性说明（WS 版 1.0.6 起同样生效）：

- `player_advancements.advancements` **只包含带 display 的进度**（玩家在成就界面看得到的），
  不含配方解锁型进度（`advancement/recipes/**`，原版 1600+ 进度里约占 92%）。
- **合成玩家（假人）被排除**：Chunkloader 假人、Carpet 假人等模组假人（实现上是
  `ServerPlayer` 的子类）不计入 `online_count` / `players`，不触发 `player_event`，
  不进入 `player_stats_batch` / `player_advancements`；`entity_count` 仍包含它们。
  服务端可用 `excludeFakePlayers` 配置关闭此排除。
- 服务端还对假人做了**机制层修复**（不影响消息格式）：睡觉比例计算排除假人
  （`fixFakePlayerSleep`）、发给客户端的 Tab 玩家列表包剔除假人条目（`fixFakePlayerTabList`）。
- `world_stats` 顶层带 `counter_scope: "since_mod_install"`，且字段语义已诚实化：
  `loaded_chunks` = 当前已加载区块（瞬时值）；`chunks_generated` = 自安装以来生成过的区块累计（真实探索量）；
  `explored_chunks` 已弃用（旧实现里它其实是 loaded_chunks，仅为兼容保留）。

### ⚠️ 计数器口径（网站端必读）

`total_blocks_placed` / `total_blocks_broken` / `chunks_generated` / `total_players_joined` /
`total_advancements` 以及 `player_stats_batch` 里的 `blocks_placed` / `blocks_broken` /
`achievements_count`，全部是**自模组安装起**的单调计数器，不是开服以来的历史总量。

**网站端的正确姿势是对计数器做差值累加**：每次取 `本次值 - 上次值` 累加进网站自己的存储；
检测到数值下降（数据库被删 / 模组重装导致归零）就开新窗口。差值法天然对重复投递幂等
——这也是不建议网站直接 `+=` 单条事件的原因。

注意 `deaths` / `kills` / `distance_walked` / `playtime_seconds` 来自**原版统计**，是玩家
**全历史**值（其中 `playtime_seconds` 与 TabInfo 在 Tab 列表显示的在线时长同源一致），
与上述计数器口径不同，展示时不要混在同一个"历史总量"语境里，也无需差值累加。

## 6. 在线判定（网站侧建议）

- 最近 3 × `pollIntervalSeconds`（且不少于 60 秒）内收到过 ingest，即视为服务端在线；
  超过该窗口未收到，标记离线（服务端断电 / 网络中断时的最坏感知延迟）。
