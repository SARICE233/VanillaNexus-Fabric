package com.vanillawhitelist;

import net.minecraft.server.MinecraftServer;

import java.util.List;

/**
 * 临时白名单：到期自动移除。
 *
 * <p>与永久白名单共用原版 whitelist.json；本表只记录“这条白名单到什么时候”。
 * 到期时仅当白名单里的 UUID 与记录一致才移除，避免管理员中途重新添加后被误删。</p>
 */
public final class TempWhitelist {

    public record Entry(String name, String uuid, long expiresAt, long createdAt, String source) {
    }

    private static volatile Database database;

    private TempWhitelist() {
    }

    public static void attach(Database db) {
        database = db;
    }

    public static void detach() {
        database = null;
    }

    public static boolean add(String name, String uuid, long expiresAt, String source) {
        Database db = database;
        if (db == null || !db.isReady() || name == null || expiresAt <= 0L) return false;
        return db.upsertTempWhitelist(new Entry(name, uuid, expiresAt, System.currentTimeMillis(), source));
    }

    public static Entry get(String name) {
        Database db = database;
        return db == null ? null : db.tempWhitelist(name);
    }

    public static List<Entry> list() {
        Database db = database;
        return db == null ? List.of() : db.tempWhitelistAll();
    }

    /** 每 30 秒由主类调用一次；到期记录逐个移除。 */
    public static void checkExpired(MinecraftServer server) {
        Database db = database;
        if (db == null || server == null || !db.isReady()) return;
        List<Entry> expired = db.expiredTempWhitelist(System.currentTimeMillis());
        for (Entry entry : expired) {
            MessageHandler.removeWhitelistIfMatches(server, entry.name(), entry.uuid(), (error, name) -> {
                if (error == null || "NOT_WHITELISTED".equals(error) || "UUID_MISMATCH".equals(error)) {
                    db.deleteTempWhitelist(entry.name());
                    VanillaWhitelistMod.LOGGER.info("[VWL] 临时白名单到期已移除: {}（{}）",
                            entry.name(), error == null ? "removed" : error);
                } else {
                    VanillaWhitelistMod.LOGGER.warn("[VWL] 临时白名单到期移除失败 {}: {}", entry.name(), error);
                }
            });
        }
    }
}
