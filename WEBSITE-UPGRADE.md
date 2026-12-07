# VanillaWhitelist 网站端升级清单（协议 v2）

> 适用：本仓库 Fabric 1.21.11 版（`protocol_version = 2`）。
> 目标读者：网站/后端负责人。
> 相关文档：`PROTOCOL.md`（完整协议）、`README.md`（模组侧说明）。

## 0. 一句话

**接收端必须使用 HTTPS；每个 2xx 响应都要回显请求里的 `nonce`，并用 `secret` 对响应体原始字节做 HMAC-SHA256 签名。**

不签名不影响遥测上报，但**所有下行指令（加白、移除、数据恢复）都会被服务器静默忽略**。

## 0.1 2026-12-07 实测契约（WTU-MC）

以下为网站端已上线并实机验证过的行为，模组侧现已按此对齐：

- **v2 空命令响应**：`{"nonce":"<32位hex>","commands":[]}`，约 **58 字节**；
  带 `X-VWL-Signature`（64 位小写 hex，无 `sha256=` 前缀）。
- **v1 空命令响应**：`{"commands":[]}`，**15 字节**，无签名头。
- **版本协商**：`protocol_version` 必须是整数 `1` 或 `2`；`2.5`、`0`、字符串、缺失 →
  `400 PROTOCOL_VERSION_MISMATCH`。灰度期可先发 `1`，确认站点可达后再切 `2`。
- **nonce 逐字节回显**：不 trim、不改大小写；网站比对时也按字节比。
- **签名对象**：响应体原始字节，不是 parse 后再 stringify 的对象。
- **HTTPS**：`https://www.wtumc.top/vwl/ingest`；v2 默认拒绝 `http://`。
- **模组侧诊断**：`/vwl status` 显示 `协议 / HTTP / 响应字节数 / 验签 / nonce`；
  日志每分钟一条「响应指标」。v1 空响应 15B、v2 空响应 58B，切换是否生效一眼可见。
- **模组侧灰度**：`/vwl protocol 1|2` 可运行时切换；`fallbackToV1OnSignatureFailure`
  默认关闭，打开后 v2 连续 3 次验签失败会临时降级 v1 并打 ERROR 日志。
- **恢复快照现状**：WTU-MC 当前只把 `player_data_ack` / `player_totals_snapshot` 记日志、
  不落库。模组可以安全发送，但在网站实现落库前，恢复快照不会改动站点数据。

---

## 1. 必须改（否则远程白名单失效）

### 1.1 HTTPS 与端点

- 地址：`https://你的域名/vwl/ingest`
- 方法：`POST`
- 头：`Content-Type: application/json; charset=utf-8`
- 服务器模组强制 HTTP/1.1；反向代理不要只接受 h2c，否则会出现 405。
- 服务器侧默认拒绝 `http://`；仅本机/可信内网才可能显式放开。

### 1.2 请求新增 `nonce`

```json
{
  "type": "ingest",
  "secret": "与服务器一致的密钥",
  "server_id": "main",
  "protocol_version": 2,
  "impl": "fabric-http",
  "impl_version": "1.0.6-alpha-1.21.11",
  "sent_at": 1760000000000,
  "nonce": "9f2c1d7a6b4e8a05c3f1d2e4b6a89701",
  "messages": []
}
```

- `nonce` 由服务器生成（32 位十六进制），网站**原样回显**，不需要自己生成。
- `messages` 可能为空数组；空数组也要正常返回 2xx（网站据此判断服务器在线）。
- `secret` 为空、仍是默认值、或短于 16 字符时，服务器不会启动上报。

### 1.3 响应必须带签名

HTTP 2xx 响应：

```
X-VWL-Signature: <hex(HMAC-SHA256(secret, 响应体原始字节))>
```

响应体：

```json
{
  "nonce": "9f2c1d7a6b4e8a05c3f1d2e4b6a89701",
  "commands": [
    { "id": "wl-1", "type": "whitelist_add", "player_name": "Steve" }
  ]
}
```

关键约束：

- 签名对象是**最终输出的那段 JSON 字符串的原始字节**；签名后不要让框架/中间件重排、重写或改变编码。
- `nonce` 必须与本次请求完全一致，否则指令被忽略。
- 没有指令时返回 `{"nonce":"...","commands":[]}`，或空响应体也可以（只要 2xx 且签名）。
- 单次响应最多执行 50 条指令；建议响应体控制在 1 MiB 以内。

### 1.4 签名示例

PHP：

```php
$secret = '与服务器一致的密钥';
$input  = json_decode(file_get_contents('php://input'), true);
$nonce  = $input['nonce'] ?? '';

$commands = handle_messages($input['messages'] ?? []);

$body = json_encode(
    ['nonce' => $nonce, 'commands' => $commands],
    JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES
);
$sig = hash_hmac('sha256', $body, $secret);

header('Content-Type: application/json; charset=utf-8');
header('X-VWL-Signature: ' . $sig);
echo $body;
```

Node.js：

```js
const raw = JSON.stringify({ nonce, commands });
const sig = crypto.createHmac('sha256', secret).update(raw, 'utf8').digest('hex');
res.writeHead(200, {
  'Content-Type': 'application/json; charset=utf-8',
  'X-VWL-Signature': sig
});
res.end(raw);
```

### 1.5 状态码与投递语义

| 返回 | 服务器行为 |
| --- | --- |
| 2xx | 消息视为已投递；验签通过后执行 `commands` |
| 401 / 403 | secret 不一致；消息保留并重试 |
| 404 | 路径不对（必须以 `/vwl/ingest` 结尾） |
| 405 | 反代拒绝请求形态（优先检查 h2c / HTTP2 配置） |
| 超时 / 网络错误 | 消息保留并重试 |

- 只有 2xx 才会删除服务器本地队列；失败会重发，所以网站要按 `type + 时间戳` 幂等。
- 2xx 但签名/nonce 不对：**消息仍然算已投递，但指令被忽略**。
- 如果网站下发指令后没有收到对应结果，请**换一个新的 `id` 重发**；同一个 `id` 会被服务器去重忽略。

### 1.6 指令格式

```json
{ "id": "唯一指令ID", "type": "whitelist_add", "player_name": "Steve" }
{ "id": "唯一指令ID", "type": "whitelist_remove", "player_name": "Steve" }
```

- `id` 必填且唯一；服务器按 `id` 去重（内存 LRU 512，重启后清空）。
- 玩家名限制：3–16 位，只允许字母、数字、下划线。
- 执行结果不会写在 HTTP 响应里，而是作为下一条 `whitelist_result` 随下一次 POST 回传。
- 常见错误码：`PLAYER_NAME_EMPTY`、`PLAYER_NAME_INVALID_LENGTH`、`PLAYER_NAME_INVALID_CHARS`、`NOT_WHITELISTED`、`WHITELIST_DISABLED`、`ALREADY_WHITELISTED`、`INTERNAL_ERROR`、`PROFILE_LOOKUP_FAILED`、`INVALID_DURATION`。

### 1.7 临时白名单（新增）

```json
{ "id": "temp-1", "type": "whitelist_add_temp", "player_name": "Steve", "duration_seconds": 86400 }
```

- 也接受 `expires_at`（毫秒时间戳），二选一。
- 有效期 60 秒 ~ 365 天，超出返回 `INVALID_DURATION`。
- 服务器每 30 秒检查一次，到期自动移除；同一玩家再次下发会续期。
- 结果 `action = whitelist_add_temp`，格式与 `whitelist_result` 一致。
- 网站需要“试用/活动临时放行”时可直接用这个，不再自己记录到期时间。

---

## 2. 新增：远端数据恢复（可选但推荐）

服务器本地保存了每名玩家的累计数据。网站数据丢失后，可主动拉取重建。

### 2.1 下行指令

```json
{ "id": "resync-1", "type": "player_data_request" }
```

- 仅在需要恢复时发送；服务器限制每 5 秒最多一次，并发请求返回 `BUSY`。
- 这个指令同样需要签名 + nonce。
- 失败后请等待并换一个新 `id` 重试；同 `id` 会被去重忽略。

### 2.2 服务器回复

先回一条确认：

```json
{
  "type": "player_data_ack",
  "id": "resync-1",
  "success": true,
  "players": 9876,
  "pages": 20
}
```

失败时：

```json
{ "type": "player_data_ack", "id": "resync-1", "success": false, "error": "COOLDOWN" }
```

错误码：`BUSY` / `COOLDOWN` / `TRANSPORT_DISABLED` / `INTERNAL_ERROR`。

然后按页发送：

```json
{
  "type": "player_totals_snapshot",
  "snapshot_id": "b3f1...",
  "request_id": "resync-1",
  "generated_at": 1760000000000,
  "scope": "vanilla_full_history+since_mod_install",
  "page": 1,
  "pages": 20,
  "total_players": 9876,
  "players": [
    {
      "uuid": "...",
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

网站侧处理：

1. 按 `snapshot_id` 收集所有页（每页最多 500 人，`page` 从 1 开始）。
2. 收齐后**替换**自己的玩家基线数据。
3. 之后继续用实时 `player_stats_batch` 做增量。
4. 同一 `snapshot_id` 重复收到是安全的，按 `uuid` 覆盖即可。
5. 离线导入的玩家可能没有模组历史，`first_join` / `last_join` 允许为空字符串。

字段口径：

- `playtime_seconds / deaths / kills / distance_walked / advancements`：原版全历史。
- `blocks_placed / blocks_broken`：自模组安装起计数。

### 2.3 网站落库示例（MySQL/MariaDB）

`player_totals_snapshot` 目前只记日志就不会改站点数据；要让恢复真正生效，至少需要一张表 + 幂等 upsert：

```sql
CREATE TABLE IF NOT EXISTS vwl_player_totals (
  uuid VARCHAR(36) PRIMARY KEY,
  name VARCHAR(32),
  first_join VARCHAR(32),
  last_join VARCHAR(32),
  playtime_seconds BIGINT NOT NULL DEFAULT 0,
  deaths BIGINT NOT NULL DEFAULT 0,
  kills BIGINT NOT NULL DEFAULT 0,
  blocks_placed BIGINT NOT NULL DEFAULT 0,
  blocks_broken BIGINT NOT NULL DEFAULT 0,
  distance_walked DOUBLE NOT NULL DEFAULT 0,
  advancements BIGINT NOT NULL DEFAULT 0,
  updated_at BIGINT NOT NULL DEFAULT 0
);

INSERT INTO vwl_player_totals
  (uuid, name, first_join, last_join, playtime_seconds, deaths, kills,
   blocks_placed, blocks_broken, distance_walked, advancements, updated_at)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
ON DUPLICATE KEY UPDATE
  name = IF(VALUES(last_join) >= last_join, VALUES(name), name),
  first_join = IF(first_join = '', VALUES(first_join), first_join),
  last_join = GREATEST(last_join, VALUES(last_join)),
  playtime_seconds = GREATEST(playtime_seconds, VALUES(playtime_seconds)),
  deaths = GREATEST(deaths, VALUES(deaths)),
  kills = GREATEST(kills, VALUES(kills)),
  blocks_placed = GREATEST(blocks_placed, VALUES(blocks_placed)),
  blocks_broken = GREATEST(blocks_broken, VALUES(blocks_broken)),
  distance_walked = GREATEST(distance_walked, VALUES(distance_walked)),
  advancements = GREATEST(advancements, VALUES(advancements)),
  updated_at = GREATEST(updated_at, VALUES(updated_at));
```

- 按 `snapshot_id` 收齐所有页后逐行 upsert；重复页是幂等的。
- 实时 `player_stats_batch` 继续维护现有玩家表；恢复快照只用于重建基线。
- 快照字段是累积值，使用 `GREATEST` 防止旧快照把新数据改小。

---

## 3. 现有消息的语义变化（需要网站同步）

1. **成就只算玩家可见的进度**：`player_advancements` 和 `achievements_count` 都不再包含配方解锁。
2. **`dimension_change` 的 `from` / `to` 现在保证不同**，之前会出现两者相同。
3. **`chunks_generated` 含区块加载器假人**：新增顶层 `chunks_generated_scope = "world_total_includes_chunkloaders"`，不要把它当纯玩家探索量。
4. **实时计数器仍是“自模组安装起”**：`counter_scope = "since_mod_install"`，网站继续用差值累加。
5. **`playtime_seconds / deaths / kills / distance_walked` 仍是原版全历史**，不要和上面的计数器混在同一个“历史总量”口径里。
6. `messages` 为空数组的 POST 仍要正常返回 2xx，网站用它判断服务器在线。

---

## 4. 兼容与上线顺序

- 请求体里的 `protocol_version` 为 `2` 时，按新规则要求 `nonce` 回显与签名。
- 如果网站还接旧版（v1）服务器：对 `protocol_version < 2` 的请求继续走旧逻辑，避免旧模组的指令突然失效。
- 模组侧可先 `/vwl protocol 1` 灰度，确认站点可达后再 `/vwl protocol 2`；切 2 后若网站暂未签名，
  模组会记录 ERROR 并在 `/vwl status` 显示 `验签: UNSIGNED`，不会静默假装成功。
- 可选：服务端配置 `fallbackToV1OnSignatureFailure: true` 后，v2 连续 3 次验签失败会临时降级 v1
  并打 ERROR 日志；默认关闭，不建议长期开启。
- 建议顺序：**网站先支持 v2 签名 → 再升级服务器模组**。
- 服务器侧必须配置 `https://`；`http://` 默认会被拒绝。

---

## 5. 验收清单

1. 发送带 `nonce` 的 v2 请求，返回 200 且 `X-VWL-Signature` 校验通过。
2. 返回不带签名或 nonce 不匹配的 2xx，确认服务器指令被忽略、遥测仍正常。
3. 下发 `whitelist_add`，下一次 POST 收到 `whitelist_result`，且白名单实际生效。
4. 下发 `player_data_request`，收到 `player_data_ack` + 全部分页；收齐后能重建玩家数据。
5. 连续发送两次 `player_data_request`，第二次返回 `COOLDOWN` 或 `BUSY`。
6. 错误 secret 返回 401/403；错误路径返回 404；反代返回 405 时检查 HTTP/1.1 配置。
7. 对同一条指令用同一个 `id` 重发，确认服务器不产生第二个结果；改用新 `id` 后正常执行。

---

## 6. 常见问题

**Q：已经返回 200 了，为什么白名单没生效？**
检查是否带了 `X-VWL-Signature`、`nonce` 是否原样回显、签名是否针对最终输出的原始 JSON。签名失败时服务器只忽略指令，不会报 HTTP 错误。用 `/vwl status` 看「验签 / nonce」：`OK` 才是真的通过。

**Q：响应是 15B 还是 58B，说明什么？**
15B（`{"commands":[]}`）说明对方还在 v1 模式，没有进入 nonce+签名；58B 说明 v2 已生效。58B 但指令仍不生效，问题在 nonce 或签名，不在版本。

**Q：为什么没收到 `whitelist_result`？**
结果不在 HTTP 响应里，而是随下一次 POST 的 `messages` 回传；上界约为一个轮询周期（默认 10 秒）。

**Q：反代一直 405？**
模组强制 HTTP/1.1。检查 nginx/宝塔/1Panel 是否只接受 h2c 或 HTTP/2 明文升级；确保 `/vwl/ingest` 按普通 POST 转发。

**Q：同一条指令重发会被执行两次吗？**
不会。服务器按 `id` 去重（内存 LRU，重启后清空）。要重试请换新 `id`。

**Q：快照什么时候触发？**
只在你主动下发 `player_data_request` 时触发（或管理员在游戏内执行 `/vwl resync`）。服务器不会自动全量推送。
