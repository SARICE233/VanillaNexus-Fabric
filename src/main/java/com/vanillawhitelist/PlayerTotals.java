package com.vanillawhitelist;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.stats.Stats;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * 本地玩家累计库 + 按需恢复快照。
 *
 * <p>每个玩家一行最新累计值（upsert，不存历史版本），约 200-300 字节/人。
 * 口径：playtime/deaths/kills/distance/advancements 取原版全历史；blocks_* 取模组
 * 自安装起计数。首次启动会从 world/stats、world/advancements、world/playerdata 与
 * usercache 导入离线玩家；之后登录/离开/定时刷新。</p>
 *
 * <p>远端数据丢失时，用 {@code /vwl resync} 或网站下行 {@code player_data_request}
 * 分页回传 {@code player_totals_snapshot}，网站可据此重建基线。</p>
 */
public final class PlayerTotals {

    private static final Logger LOGGER = LoggerFactory.getLogger("vanillawhitelist");
    private static final int PAGE_SIZE = 500;
    private static final long EXPORT_COOLDOWN_MS = 5000L;
    public static final String SCOPE = "vanilla_full_history+since_mod_install";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "VWL-Totals");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean IMPORTING = new AtomicBoolean();
    private static final AtomicBoolean EXPORTING = new AtomicBoolean();
    private static volatile long lastExportAt;
    private static volatile Database database;
    /** 在线玩家的原版成就计数缓存：避免每次快照/重同步都扫描全部进度 */
    private static final Map<UUID, Long> ADVANCEMENT_COUNTS = new java.util.concurrent.ConcurrentHashMap<>();

    /** 一行玩家累计。 */
    public record Row(String uuid, String name, long firstJoin, long lastJoin,
                      long playtimeSeconds, long deaths, long kills,
                      long blocksPlaced, long blocksBroken, long distanceCm,
                      long advancements, long updatedAt) {
    }

    /** 快照生成结果回调。 */
    public interface Ack {
        void done(boolean ok, int players, int pages, String error);
    }

    private record StatsFile(long playtimeSeconds, long deaths, long kills, long distanceCm) {
        private static final StatsFile ZERO = new StatsFile(0L, 0L, 0L, 0L);
    }

    private PlayerTotals() {
    }

    public static void attach(Database db) {
        database = db;
    }

    public static void detach() {
        database = null;
        ADVANCEMENT_COUNTS.clear();
    }

    public static int playerCount() {
        Database db = database;
        return db == null ? 0 : db.countPlayerTotals();
    }

    /** 登录时更新身份与最后登录时间，并缓存原版成就计数（之后只随事件递增）。 */
    public static void touch(ServerPlayer player) {
        Database db = database;
        if (db == null || player == null || !db.isReady()) return;
        long now = System.currentTimeMillis();
        long advancements = countOnlineAdvancements(player);
        ADVANCEMENT_COUNTS.put(player.getUUID(), advancements);
        db.upsertPlayerTotals(List.of(new Row(player.getStringUUID(), player.getName().getString(),
                Tracker.firstJoinMillis(player.getUUID()), now,
                0L, 0L, 0L, 0L, 0L, 0L, advancements, now)));
    }

    /** 玩家获得一个可见成就时递增缓存；缺失缓存时重新扫描一次。 */
    public static void onAdvancement(ServerPlayer player) {
        if (player == null) return;
        UUID id = player.getUUID();
        ADVANCEMENT_COUNTS.compute(id, (key, old) ->
                old == null ? countOnlineAdvancements(player) : old + 1L);
    }

    /** 当前缓存的原版成就数；没有缓存时返回 -1。 */
    public static long advancementCount(UUID id) {
        Long value = id == null ? null : ADVANCEMENT_COUNTS.get(id);
        return value == null ? -1L : value;
    }

    /** 离开时落一次完整快照（此时 Tracker 已把本会话增量并入总数）。 */
    public static void snapshotOnLeave(ServerPlayer player) {
        Database db = database;
        if (db == null || player == null || !db.isReady()) return;
        db.upsertPlayerTotals(List.of(buildRow(player)));
        ADVANCEMENT_COUNTS.remove(player.getUUID());
    }

    /** 定时刷新在线玩家；由主类按 playerStatsIntervalSeconds 调用。 */
    public static void snapshotOnline(MinecraftServer server) {
        Database db = database;
        if (db == null || server == null || !db.isReady()) return;
        VwlConfig config = VanillaWhitelistMod.config();
        List<Row> rows = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player == null || FakePlayers.excluded(config, player)) continue;
            try {
                rows.add(buildRow(player));
            } catch (RuntimeException e) {
                LOGGER.debug("[totals] 采集在线玩家失败: {}", e.toString());
            }
        }
        if (!rows.isEmpty()) db.upsertPlayerTotals(rows);
    }

    private static Row buildRow(ServerPlayer player) {
        UUID id = player.getUUID();
        ServerStatsCounter stats = player.getStats();
        long playtime = stats.getValue(Stats.CUSTOM.get(Stats.PLAY_TIME)) / 20L;
        long deaths = stats.getValue(Stats.CUSTOM.get(Stats.DEATHS));
        long kills = stats.getValue(Stats.CUSTOM.get(Stats.MOB_KILLS))
                + stats.getValue(Stats.CUSTOM.get(Stats.PLAYER_KILLS));
        long distance = stats.getValue(Stats.CUSTOM.get(Stats.WALK_ONE_CM));
        long advancements = ADVANCEMENT_COUNTS.computeIfAbsent(id, key -> countOnlineAdvancements(player));
        return new Row(id.toString(), player.getName().getString(),
                Tracker.firstJoinMillis(id), Tracker.lastJoinMillis(id),
                playtime, deaths, kills,
                Tracker.liveBlocksPlaced(id), Tracker.liveBlocksBroken(id), distance,
                advancements, System.currentTimeMillis());
    }

    private static long countOnlineAdvancements(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return 0L;
        long count = 0L;
        try {
            for (AdvancementHolder holder : server.getAdvancements().getAllAdvancements()) {
                if (holder.value().display().isEmpty()) continue;
                if (player.getAdvancements().getOrStartProgress(holder).isDone()) count++;
            }
        } catch (RuntimeException e) {
            LOGGER.debug("[totals] 统计成就失败: {}", e.toString());
        }
        return count;
    }

    // ---------------------------------------------------------------- 导入

    /**
     * 从世界文件导入离线玩家。
     *
     * @param force true 时忽略“已导入”标记重新扫描（MAX 合并，不会把数据改小）
     */
    public static void importAll(MinecraftServer server, boolean force) {
        Database db = database;
        if (db == null || server == null || !db.isReady()) return;
        if (!IMPORTING.compareAndSet(false, true)) return;
        Set<String> display = displayAdvancementIds(server);
        WORKER.submit(() -> {
            try {
                if (!force && db.getLong("player_totals_imported", 0L) != 0L) {
                    return;
                }
                long started = System.currentTimeMillis();
                Map<String, String> names = readUserCache(server);
                Map<String, Row> previous = new HashMap<>();
                for (Row row : db.allPlayerTotals()) previous.put(row.uuid(), row);
                Map<String, Long> counters = db.allPlayerLongs();

                Set<String> uuids = new LinkedHashSet<>(names.keySet());
                uuids.addAll(previous.keySet());
                collectUuids(server.getWorldPath(LevelResource.PLAYER_STATS_DIR), ".json", uuids);
                collectUuids(server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR), ".json", uuids);
                collectUuids(server.getWorldPath(LevelResource.PLAYER_DATA_DIR), ".dat", uuids);

                Map<UUID, ServerPlayer> online = new HashMap<>();
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    online.put(player.getUUID(), player);
                }

                List<Row> batch = new ArrayList<>(PAGE_SIZE);
                int imported = 0;
                for (String uuid : uuids) {
                    UUID id;
                    try {
                        id = UUID.fromString(uuid);
                    } catch (RuntimeException e) {
                        continue;
                    }
                    Row row;
                    ServerPlayer player = online.get(id);
                    if (player != null) {
                        row = buildRow(player);
                    } else {
                        Row prev = previous.get(uuid);
                        StatsFile stats = readStatsFile(server, uuid);
                        long advancements = countFileAdvancements(server, uuid, display);
                        String prefix = "player_" + uuid + "_";
                        long first = Math.max(counters.getOrDefault(prefix + "first_join", 0L),
                                prev == null ? 0L : prev.firstJoin());
                        long last = Math.max(counters.getOrDefault(prefix + "last_join", 0L),
                                prev == null ? 0L : prev.lastJoin());
                        long placed = Math.max(counters.getOrDefault(prefix + "blocks_placed", 0L),
                                prev == null ? 0L : prev.blocksPlaced());
                        long broken = Math.max(counters.getOrDefault(prefix + "blocks_broken", 0L),
                                prev == null ? 0L : prev.blocksBroken());
                        String name = names.getOrDefault(uuid, prev == null ? "unknown" : prev.name());
                        row = new Row(uuid, name, first, last,
                                Math.max(stats.playtimeSeconds(), prev == null ? 0L : prev.playtimeSeconds()),
                                Math.max(stats.deaths(), prev == null ? 0L : prev.deaths()),
                                Math.max(stats.kills(), prev == null ? 0L : prev.kills()),
                                placed, broken,
                                Math.max(stats.distanceCm(), prev == null ? 0L : prev.distanceCm()),
                                Math.max(advancements, prev == null ? 0L : prev.advancements()),
                                System.currentTimeMillis());
                    }
                    batch.add(row);
                    imported++;
                    if (batch.size() >= PAGE_SIZE) {
                        db.upsertPlayerTotals(batch);
                        batch.clear();
                    }
                }
                if (!batch.isEmpty()) db.upsertPlayerTotals(batch);
                db.setLong("player_totals_imported", 1L);
                LOGGER.info("[totals] 已导入 {} 名玩家的本地累计（{} ms）", imported,
                        System.currentTimeMillis() - started);
            } catch (Throwable t) {
                LOGGER.error("[totals] 导入玩家累计失败（下次启动会重试）", t);
            } finally {
                IMPORTING.set(false);
            }
        });
    }

    private static void collectUuids(Path dir, String suffix, Set<String> out) {
        if (dir == null || !Files.isDirectory(dir)) return;
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(suffix))
                    .map(name -> name.substring(0, name.length() - suffix.length()))
                    .filter(PlayerTotals::isUuid)
                    .forEach(out::add);
        } catch (Exception e) {
            LOGGER.debug("[totals] 扫描目录失败 {}: {}", dir, e.toString());
        }
    }

    private static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Map<String, String> readUserCache(MinecraftServer server) {
        Map<String, String> out = new HashMap<>();
        try {
            Path file = server.getServerDirectory().resolve("usercache.json");
            if (!Files.isRegularFile(file)) return out;
            JsonElement root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            if (!root.isJsonArray()) return out;
            for (JsonElement element : root.getAsJsonArray()) {
                if (!element.isJsonObject()) continue;
                JsonObject entry = element.getAsJsonObject();
                if (!entry.has("uuid") || !entry.has("name")) continue;
                String uuid = entry.get("uuid").getAsString();
                try {
                    uuid = UUID.fromString(uuid).toString();
                } catch (RuntimeException ignored) {
                    continue;
                }
                out.put(uuid, entry.get("name").getAsString());
            }
        } catch (Exception e) {
            LOGGER.debug("[totals] 读取 usercache 失败: {}", e.toString());
        }
        return out;
    }

    private static StatsFile readStatsFile(MinecraftServer server, String uuid) {
        try {
            Path file = server.getWorldPath(LevelResource.PLAYER_STATS_DIR).resolve(uuid + ".json");
            if (!Files.isRegularFile(file)) return StatsFile.ZERO;
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject stats = root.getAsJsonObject("stats");
            JsonObject custom = stats == null ? null : stats.getAsJsonObject("minecraft:custom");
            return new StatsFile(
                    value(custom, "minecraft:play_time") / 20L,
                    value(custom, "minecraft:deaths"),
                    value(custom, "minecraft:mob_kills") + value(custom, "minecraft:player_kills"),
                    value(custom, "minecraft:walk_one_cm"));
        } catch (Exception e) {
            LOGGER.debug("[totals] 读取统计文件失败 {}: {}", uuid, e.toString());
            return StatsFile.ZERO;
        }
    }

    private static long value(JsonObject object, String key) {
        if (object == null || !object.has(key)) return 0L;
        try {
            return object.get(key).getAsLong();
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private static long countFileAdvancements(MinecraftServer server, String uuid, Set<String> display) {
        if (display.isEmpty()) return 0L;
        try {
            Path file = server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR).resolve(uuid + ".json");
            if (!Files.isRegularFile(file)) return 0L;
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            long count = 0L;
            for (Map.Entry<String, JsonElement> entry : root.entrySet()) {
                if (!display.contains(entry.getKey()) || !entry.getValue().isJsonObject()) continue;
                JsonObject progress = entry.getValue().getAsJsonObject();
                if (progress.has("done") && progress.get("done").getAsBoolean()) count++;
            }
            return count;
        } catch (Exception e) {
            LOGGER.debug("[totals] 读取成就文件失败 {}: {}", uuid, e.toString());
            return 0L;
        }
    }

    private static Set<String> displayAdvancementIds(MinecraftServer server) {
        Set<String> ids = new LinkedHashSet<>();
        try {
            for (AdvancementHolder holder : server.getAdvancements().getAllAdvancements()) {
                if (holder.value().display().isPresent()) ids.add(holder.id().toString());
            }
        } catch (RuntimeException e) {
            LOGGER.debug("[totals] 构建成就 id 集合失败: {}", e.toString());
        }
        return ids;
    }

    // ---------------------------------------------------------------- 导出

    /**
     * 分页导出全量玩家累计。
     *
     * @param requestId 网站下行请求 id（可为 null）
     */
    public static void exportSnapshot(String requestId, Ack ack) {
        Database db = database;
        if (db == null || !db.isReady()) {
            ack.done(false, 0, 0, "INTERNAL_ERROR");
            return;
        }
        if (!VanillaWhitelistMod.isSiteReachable()) {
            ack.done(false, 0, 0, "TRANSPORT_DISABLED");
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastExportAt < EXPORT_COOLDOWN_MS) {
            ack.done(false, 0, 0, "COOLDOWN");
            return;
        }
        if (!EXPORTING.compareAndSet(false, true)) {
            ack.done(false, 0, 0, "BUSY");
            return;
        }
        lastExportAt = now;
        WORKER.submit(() -> {
            boolean acked = false;
            try {
                List<Row> rows = db.allPlayerTotals();
                String snapshotId = UUID.randomUUID().toString();
                int pages = Math.max(1, (rows.size() + PAGE_SIZE - 1) / PAGE_SIZE);
                long generatedAt = System.currentTimeMillis();
                ack.done(true, rows.size(), pages, null);
                acked = true;
                for (int page = 0; page < pages; page++) {
                    JsonObject message = new JsonObject();
                    message.addProperty("type", "player_totals_snapshot");
                    message.addProperty("snapshot_id", snapshotId);
                    if (requestId != null && !requestId.isBlank()) {
                        message.addProperty("request_id", requestId);
                    }
                    message.addProperty("generated_at", generatedAt);
                    message.addProperty("scope", SCOPE);
                    message.addProperty("page", page + 1);
                    message.addProperty("pages", pages);
                    message.addProperty("total_players", rows.size());
                    JsonArray players = new JsonArray();
                    int from = page * PAGE_SIZE;
                    int to = Math.min(rows.size(), from + PAGE_SIZE);
                    for (int i = from; i < to; i++) {
                        players.add(rowToJson(rows.get(i)));
                    }
                    message.add("players", players);
                    VanillaWhitelistMod.pushMessage(message.toString());
                }
            } catch (Throwable t) {
                LOGGER.error("[totals] 导出玩家累计失败", t);
                if (!acked) ack.done(false, 0, 0, "INTERNAL_ERROR");
            } finally {
                EXPORTING.set(false);
            }
        });
    }

    /** 单行累计转 JSON（快照与本地导出共用）。 */
    public static JsonObject rowToJson(Row row) {
        JsonObject o = new JsonObject();
        o.addProperty("uuid", row.uuid());
        o.addProperty("name", row.name());
        o.addProperty("first_join", iso(row.firstJoin()));
        o.addProperty("last_join", iso(row.lastJoin()));
        o.addProperty("playtime_seconds", row.playtimeSeconds());
        o.addProperty("deaths", row.deaths());
        o.addProperty("kills", row.kills());
        o.addProperty("blocks_placed", row.blocksPlaced());
        o.addProperty("blocks_broken", row.blocksBroken());
        o.addProperty("distance_walked", Math.round(row.distanceCm() / 100.0 * 10.0) / 10.0);
        o.addProperty("advancements", row.advancements());
        o.addProperty("updated_at", row.updatedAt());
        return o;
    }

    private static String iso(long millis) {
        return millis <= 0L ? "" : Instant.ofEpochMilli(millis).toString();
    }
}
