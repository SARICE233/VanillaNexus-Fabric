# VanillaWhitelist HTTP 传输协议（1.21.11 Fabric 版 · v2）

> **协议版本：v2（HTTP 信封）** ｜ 消息载荷沿用 v1，信封新增 `nonce` 与响应签名
>
> 本变体与主版本（Paper / Fabric 26.x / NeoForge，WebSocket）的差异是**传输层**：
> 没有长连接，服务端定时向网站 POST 批量消息，指令随响应捎回。

## 1. 模型

```
服务端（本模组）                    网站（接收端）
     │  每 pollIntervalSeconds（默认 10s）        │
     │ ───── POST /vwl/ingest ──────────────────> │  校验 secret
     │      { secret, server_id, nonce, messages } │  处理 messages
     │ <───── HTTP 200 + X-VWL-Signature ────────  │  签名并回显 nonce
     │      { nonce, commands:[…] }                │
     │                                             │
     │  指令结果（whitelist_result）进入待发队列，   │
     │  随下一次 POST 的 messages 回传              │
```

- **上行**：`server_stats` / `world_stats` / `player_stats_batch` / `player_advancements` /
  `player_event` / `performance_alert` / `whitelist_result`。
- **下行**：`whitelist_add` / `whitelist_remove` / `whitelist_add_temp` / `player_data_request`，
  包在响应的 `commands` 数组里。
- **传输安全**：接收端必须是 `https://`。`http://` 默认被拒绝，只有显式设置
  `"allowInsecureHttp": true` 才放行（仅限本机回环/可信内网，启动时会打警告）。

### 1.1 临时白名单

```json
{ "id": "temp-1", "type": "whitelist_add_temp", "player_name": "Steve", "duration_seconds": 86400 }
```

- 也接受 `expires_at`（毫秒时间戳）；`duration_seconds` 与 `expires_at` 只能给一个。
- 有效期限制：60 秒 ~ 365 天，超出返回 `whitelist_result.error = INVALID_DURATION`。
- 服务器记录到期时间；每 30 秒检查一次，到期后仅当白名单 UUID 仍与记录一致才移除。
- 结果 `action = whitelist_add_temp`，字段与其它白名单结果一致；同一玩家再次下发会续期。

## 2. 上报信封
```json
{
  "type": "ingest",
  "secret": "配置里的 secret",
  "server_id": "main",
  "protocol_version": 2,
  "impl": "fabric-http",
  "impl_version": "1.0.6-alpha-1.21.11",
  "sent_at": 1760000000000,
  "nonce": "9f2c1d7a6b4e8a05c3f1d2e4b6a89701",
  "messages": [ { …消息对象… }, { …消息对象… } ]
}
```

- `nonce`：每次请求重新生成的 16 字节随机值（32 位十六进制）。网站必须在响应里**原样回显**。
- `messages` 可能为空数组（没有新消息也要 POST，用来取指令 + 让网站知道服务端在线）。
- 空服暂停时的兜底 `server_stats` 心跳行为不变。

### 2.1 协议版本协商（2026-12-07 实测）

- 请求里的 `protocol_version` 必须为整数 `1` 或 `2`；网站侧对 `2.5` / `0` / 字符串 / 缺失
  返回 `400 PROTOCOL_VERSION_MISMATCH`。
- `1` 是灰度兼容模式：响应体为 `{"commands":[…]}`，**没有 nonce 与签名**；
  空命令时典型长度 15 字节（`{"commands":[]}`）。
- `2` 是默认模式：响应体为 `{"nonce":"…","commands":[…]}`，空命令时典型长度 58 字节，
  并带 `X-VWL-Signature`。
- 模组侧配置 `protocolVersion` 默认 2；`/vwl protocol 1|2` 可运行时切换（写回配置）。
- `fallbackToV1OnSignatureFailure` 默认 false；打开后 v2 连续 3 次验签/nonce 失败会在内存中
  临时降级到 v1 并打 ERROR 日志。这只为灰度保命，不建议长期开启。

## 3. 响应与签名

HTTP 2xx 响应必须包含：

```
X-VWL-Signature: <hex(HMAC-SHA256(secret, 响应体原始字节))>
```

响应体：

```json
{
  "nonce": "9f2c1d7a6b4e8a05c3f1d2e4b6a89701",
  "commands": [ { "id": "wl-1", "type": "whitelist_add", "player_name": "Steve" } ]
}
```

- 签名对象是**响应体的原始字节**：反代/框架不要重排或重新压缩 JSON，否则签名校验失败。
- 服务端校验顺序：响应大小 ≤ 1 MiB → HMAC（常量时间比较）→ `nonce` 与本次请求一致 →
  指令最多执行 50 条 → 每条指令必须有非空 `id` 且未执行过（LRU 512 去重）。
- **签名或 nonce 不通过时：只忽略指令，消息仍视为已投递**（不会无限重发遥测）。
  网站如果没收到对应 `whitelist_result`，请换一个新的 `id` 重发；同一个 `id` 会被去重忽略。

| 状态码 | 语义 | 服务端行为 |
| --- | --- | --- |
| 2xx | 投递成功 | 删除已投递的数据库消息；校验签名后执行 `commands` |
| 401 / 403 | secret 不一致 | 记日志；消息保留在数据库队列，下个周期重试 |
| 其他 / 超时 / 网络错误 | 暂时不可达 | 消息保留；恢复后自动补发 |

`commands` 缺省或为空数组均可（响应体甚至可以为空，只是不执行任何指令）。

## 4. 投递语义

- **至少一次（有上限）**：数据库中的消息只在收到 2xx 后删除；失败/超时保留，下个周期
  原样重发，因此进程崩溃最多造成重复，不会造成已入队消息丢失。网站端应以消息
  `type` + 时间戳幂等处理。
- **队列上限**：数据库 1000 条、内存 2000 条，超出丢弃最旧；丢弃数量在 `/vwl status`
  的「已丢弃」中可见。服务端停止、`/vwl off`、`/vwl reload` 会把内存队列落库。
- **指令至少执行一次**：网站下发指令后若未在约 2 个轮询周期内看到 `whitelist_result`，
  请换一个新的 `id` 重发；服务端按 `id` 去重（内存 LRU 512，重启后清空），
  同一个 `id` 的重复指令会被静默忽略，不会产生第二个结果。
- `whitelist_result` 字段：`id` / `action` / `success` / `player_name` / `error`。
  错误码：`PLAYER_NAME_EMPTY` / `PLAYER_NAME_INVALID_LENGTH` / `PLAYER_NAME_INVALID_CHARS` /
  `NOT_WHITELISTED` / `WHITELIST_DISABLED` / `ALREADY_WHITELISTED` / `INTERNAL_ERROR` /
  `PROFILE_LOOKUP_FAILED`（正版服务器无法从 Mojang 解析该名字，未写入白名单）/
  `INVALID_DURATION`（临时白名单有效期不在 60 秒~365 天）。

## 5. 与 WS 版的消息差异

- `player_advancements.advancements` **只包含带 display 的进度**；成就事件与
  `achievements_count` 使用同一口径，不再把配方解锁算作成就。
- **合成玩家（假人）被排除**：`online_count` / `players` / `player_event` /
  `player_stats_batch` / `player_advancements` 都不含假人；方块放置/破坏计数也排除假人。
  `entity_count` 仍包含它们。
- `chunks_generated` 无法区分来源：`CHUNK_GENERATE` 没有玩家上下文，区块加载器假人
  生成的区块也会计入。顶层 `chunks_generated_scope` 固定为
  `"world_total_includes_chunkloaders"`，网站展示时不要把它当成纯玩家探索量。
- `dimension_change` 的 `from` / `to` 现在来自同一次快照，保证两者不同。
- `world_stats` 顶层 `counter_scope: "since_mod_install"`；`loaded_chunks` 是瞬时值，
  `explored_chunks` 已弃用（旧实现实为 loaded_chunks）。

### ⚠️ 计数器口径（网站端必读）

`total_blocks_placed` / `total_blocks_broken` / `chunks_generated` / `total_players_joined` /
`total_advancements` 以及 `player_stats_batch` 里的 `blocks_placed` / `blocks_broken` /
`achievements_count`，全部是**自模组安装起**的单调计数器，不是开服以来的历史总量。

**网站端应对计数器做差值累加**：每次取 `本次值 - 上次值` 累加进自己的存储；检测到数值
下降（数据库被删 / 模组重装导致归零）就开新窗口。差值法天然对重复投递幂等。

`deaths` / `kills` / `distance_walked` / `playtime_seconds` 来自**原版统计**，是玩家
**全历史**值（`playtime_seconds` 与 TabInfo 的在线时长同源），与上述计数器口径不同。

## 6. 在线判定（网站侧建议）

- 最近 3 × `pollIntervalSeconds`（且不少于 60 秒）内收到过 ingest，即视为服务端在线；
  超过该窗口未收到，标记离线（服务端断电 / 网络中断时的最坏感知延迟）。
- 网站应在校验 `secret` 之后再处理 `nonce` 与签名；`secret` 泄露时，攻击者不仅能伪造
  上行数据，也能伪造合法响应指令——这是本协议把 HTTPS 设为默认强制项的原因。
- 服务端 `/vwl status` 会显示 `协议 v? / HTTP 状态 / 响应字节数 / 验签 / nonce`；
  运行日志每分钟打一条「响应指标」。v1 空响应约 15B，v2 空响应约 58B。

## 7. 本地累计与远端恢复

服务端在 `data.db` 的 `player_totals` 表里为每个已知玩家保留**一行最新累计值**
（约 200–300 字节/人，1 万玩家约 2–3 MB），不保存历史版本。

字段口径（快照消息里用 `scope` 标注）：

| 字段 | 口径 |
| --- | --- |
| `playtime_seconds` / `deaths` / `kills` / `distance_walked` / `advancements` | 原版全历史（`advancements` 只数带 display 的进度） |
| `blocks_placed` / `blocks_broken` | 自模组安装起的计数 |

更新时间：玩家登录（仅身份/最后登录）、离开（完整快照）、每 `playerStatsIntervalSeconds`
（默认 600 秒）刷新在线玩家；首次启动还会扫描 `world/stats`、`world/advancements`、
`world/playerdata` 与 `usercache.json` 导入离线玩家。

### 7.1 触发方式（按需）

- 游戏内：`/vwl resync`（管理员）
- 网站下行指令：
  ```json
  { "id": "resync-1", "type": "player_data_request" }
  ```

### 7.2 快照消息

```json
{
  "type": "player_totals_snapshot",
  "snapshot_id": "b3f1…",
  "request_id": "resync-1",
  "generated_at": 1760000000000,
  "scope": "vanilla_full_history+since_mod_install",
  "page": 1,
  "pages": 20,
  "total_players": 9876,
  "players": [
    {
      "uuid": "…",
      "name": "Steve",
      "first_join": "2024-01-01T00:00:00Z",
      "last_join": "2026-12-07T00:00:00Z",
      "playtime_seconds": 123456,
      "deaths": 12,
      "kills": 345,
      "blocks_placed": 6789,
      "blocks_broken": 9876,
      "distance_walked": 54321.0,
      "advancements": 42,
      "updated_at": 1760000000000
    }
  ]
}
```

- 每页最多 500 名玩家，按 `playtime_seconds` 降序、`uuid` 升序，分页稳定。
- 网站应先收到 `player_data_ack`（同 `id`，含 `players` / `pages`），再按 `snapshot_id`
  收集所有页；收齐后可**替换**自己的玩家基线，再继续用实时 `player_stats_batch` 做增量。
- `player_data_ack.success=false` 时 `error` 为 `BUSY`（已有导出在跑）/ `COOLDOWN`
  （两次请求间隔小于 5 秒）/ `TRANSPORT_DISABLED` / `INTERNAL_ERROR`。
  失败后请等待并换一个新的 `id` 重试；同一个 `id` 会被去重忽略。
- 快照是本地累计值，可能比实时数据晚最多一个 `playerStatsIntervalSeconds`；
  `updated_at` 可用于判断单行新鲜度。
- 从世界文件导入的离线玩家若没有模组历史，`first_join` / `last_join` 可能是空字符串。
- 重复请求是幂等的：同一 `snapshot_id` 的页可重复接收，网站按 `uuid` 覆盖即可。
