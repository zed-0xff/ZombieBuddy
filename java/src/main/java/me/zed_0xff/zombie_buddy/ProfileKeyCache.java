package me.zed_0xff.zombie_buddy;

import static me.zed_0xff.zombie_buddy.SteamWorkshop.SteamID64;

import com.google.gson.annotations.SerializedName;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persists {@code JavaModZBS} public keys read from authors' Steam profiles in
 * {@code ~/.zombie_buddy/}{@value #FILE_NAME}, so a flaky Steam profile page
 * (timeouts, rate limits, pages served without the summary) does not block a
 * signed mod that has already been verified once.
 *
 * <p>Entries older than {@code profile_keys_ttl_days} (agent arg, default 30; 0 = check
 * Steam every time) are refreshed from Steam when possible, and still used if the refresh
 * fails. Entries older than {@value #MAX_AGE_DAYS} days are ignored until a refresh
 * succeeds, so a key the author removed from their profile cannot stay trusted
 * indefinitely just because Steam is unreachable.
 */
final class ProfileKeyCache {
    static final String FILE_NAME = "profile_keys.json";
    static final int DEFAULT_TTL_DAYS = 30;
    static final int MAX_AGE_DAYS = 90;
    private static final long DAY_MS = 24L * 60 * 60 * 1000;

    private static final Type FILE_TYPE = new TypeToken<LinkedHashMap<String, Entry>>() {}.getType();

    static final class Entry {
        @SerializedName("keys")       List<String> keys;
        @SerializedName("fetched_at") long fetchedAt;

        Entry(List<String> keys, long fetchedAt) {
            this.keys = keys;
            this.fetchedAt = fetchedAt;
        }

        boolean isStale(long nowMs, long ttlMs) {
            return ttlMs <= 0 || nowMs - fetchedAt > ttlMs;
        }
    }

    private static Path pathOverride;
    private static Map<String, Entry> entries;

    private ProfileKeyCache() {}

    static synchronized Path path() {
        return pathOverride != null ? pathOverride : Agent.configDir().resolve(FILE_NAME);
    }

    /** Tests only: point the cache at another file and drop what is in memory. */
    static synchronized void useFileForTesting(Path path) {
        pathOverride = path;
        entries = null;
    }

    static long ttlMs() {
        int days = DEFAULT_TTL_DAYS;
        String v = Agent.arguments.get("profile_keys_ttl_days");
        if (v != null) {
            try {
                days = Integer.parseInt(v.trim());
            } catch (NumberFormatException e) {
                Logger.warn("Ignoring invalid profile_keys_ttl_days=" + v);
            }
        }
        return Math.max(0, days) * DAY_MS;
    }

    static synchronized Entry get(SteamID64 sid) {
        if (sid == null) return null;
        Entry e = load().get(sid.toString());
        if (e == null || Utils.isBlank(e.keys)) return null;
        if (System.currentTimeMillis() - e.fetchedAt > MAX_AGE_DAYS * DAY_MS) return null;
        return e;
    }

    static synchronized void put(SteamID64 sid, List<String> keys) {
        if (sid == null || keys == null || keys.isEmpty()) return;
        load().put(sid.toString(), new Entry(new ArrayList<>(keys), System.currentTimeMillis()));
        save();
    }

    private static Map<String, Entry> load() {
        if (entries != null) return entries;
        entries = new LinkedHashMap<>();
        Path p = path();
        if (!Files.isRegularFile(p)) return entries;
        try {
            Map<String, Entry> m = ZBGson.PRETTY.fromJson(Files.readString(p, StandardCharsets.UTF_8), FILE_TYPE);
            if (m != null) entries.putAll(m);
        } catch (Exception e) {
            Logger.warn("Could not read " + p + ": " + e.getMessage() + " (starting with an empty profile key cache)");
        }
        return entries;
    }

    private static void save() {
        Path p = path();
        try {
            Files.createDirectories(p.getParent());
            Utils.writeFileAtomic(p, ZBGson.PRETTY.toJson(entries, FILE_TYPE), StandardCharsets.UTF_8);
        } catch (Exception e) {
            Logger.warn("Could not write " + p + ": " + e.getMessage());
        }
    }
}
