package me.zed_0xff.zombie_buddy;

import static me.zed_0xff.zombie_buddy.SteamWorkshop.SteamID64;
import static me.zed_0xff.zombie_buddy.SteamWorkshop.WorkshopItemID;
import static me.zed_0xff.zombie_buddy.ModFlags.*;

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Verifies {@code .jar.zbs} sidecars signed with Ed25519 (see ZModUnbork Gradle {@code signJarZBS}).
 * The sidecar has three lines ({@code signature} is 128 hex chars); {@code SteamID64} must be SteamID64 (17-digit account id).
 * The Ed25519 public key (64 hex) comes from the known authors list, or else from the author's Steam profile page as
 * {@code JavaModZBS:...} (profile summary), cached on disk by {@link ProfileKeyCache}.
 */
public final class ZBSVerifier {

    /** SteamID64: 17-digit decimal account id (Workshop {@code creator} uses the same form). */
    private static final Pattern LINE_STEAM_ID = Pattern.compile("^SteamID64:(\\d{17})$");
    /** Ed25519 Signature: 64 bytes as 128 hex characters. */
    private static final Pattern LINE_SIGNATURE = Pattern.compile("^Signature:([0-9a-fA-F]{128})$");
    /** Pubkey may appear anywhere in the profile HTML (summary, etc.). */
    private static final Pattern JAVA_MOD_ZBS_IN_HTML = Pattern.compile("JavaModZBS:([0-9a-fA-F]{64})");

    private ZBSVerifier() {}

    /** Loader-facing ZBS check result, including policy/UI information. */
    record CheckResult(
        ModFlags flags,
        SteamID64 sid,              // signer ID or null
        SteamID64 uploaderID,       // Workshop uploader ID or null
        String notice,              // UI notice text
        String blockReason,         // reason for blocking (if blocked)
        Verification verification   // the raw verification result, or null
    ) {
        static final CheckResult DISABLED = new CheckResult(ModFlags.EMPTY, null, null, "", null, null);

        static CheckResult unsignedAllowed(SteamID64 uploaderID) {
            return new CheckResult(new ModFlags(MF_VALID), null, uploaderID, "", null, null);
        }

        static CheckResult missingNotAllowed(SteamID64 uploaderID) {
            return new CheckResult(ModFlags.EMPTY, null, uploaderID, "Missing .zbs file (allow_unsigned_mods=false)",
                "missing .zbs file; allow_unsigned_mods=false", null);
        }
    }

    /**
     * Perform a loader-facing ZBS check for a JAR file. This wraps the raw
     * signature verification with unsigned-mod policy, Workshop uploader binding,
     * UI notice text, and load-blocking decisions.
     */
    public static CheckResult check(
            Path jarPath,
            String jarHash,
            WorkshopItemID workshopItemId,
            boolean steamModeEnabled,
            boolean allowUnsignedMods,
            Map<WorkshopItemID, SteamWorkshop.ItemDetails> workshopDetailsById
    ) {
        return check(jarPath, jarHash, workshopItemId, steamModeEnabled, allowUnsignedMods, workshopDetailsById, null);
    }

    public static CheckResult check(
            Path jarPath,
            String jarHash,
            WorkshopItemID workshopItemId,
            boolean steamModeEnabled,
            boolean allowUnsignedMods,
            Map<WorkshopItemID, SteamWorkshop.ItemDetails> workshopDetailsById,
            Map<SteamID64, KnownAuthors.AuthorEntry> knownAuthors
    ) {
        SteamID64 uploaderID = steamModeEnabled ? SteamWorkshop.getUploaderID(workshopItemId, workshopDetailsById) : null;
        Path zbsPath = jarPath.resolveSibling(jarPath.getFileName().toString() + ".zbs");

        if (!Files.isRegularFile(zbsPath)) {
            return allowUnsignedMods
                ? CheckResult.unsignedAllowed(uploaderID)
                : CheckResult.missingNotAllowed(uploaderID);
        }

        Verification zbs = verify(jarPath, zbsPath, jarHash, uploaderID, knownAuthors);

        boolean valid = zbs instanceof ValidSignature;
        String notice = noticeForUi(zbs);

        Logger.info("ZBS verification " + (valid ? "valid" : "invalid") + " for " + jarPath + ": " +
            "uploaderID=" + (uploaderID != null ? uploaderID : "N/A") +
            ", shortMessage=" + (zbs.shortMessage != null ? zbs.shortMessage.trim() : "null") +
            ", detailedMessage=" + (zbs.detailedMessage != null ? zbs.detailedMessage.trim() : "null"));

        if (valid) {
            return new CheckResult(new ModFlags(MF_VALID | MF_SIGNED), zbs.sid, uploaderID, notice, null, zbs);
        } else if (zbs instanceof VerificationError && allowUnsignedMods && unverifiableAsUnsigned()) {
            // The signature could not be checked (no key on the profile, Steam unreachable) rather
            // than failing the check: handle the JAR like an unsigned one, so the per-hash approval
            // decides. Invalid signatures and uploader mismatches still block.
            Logger.warn("ZBS: could not verify " + jarPath + " (" + zbs.detailedMessage + "); treating it as unsigned");
            return new CheckResult(new ModFlags(MF_VALID), zbs.sid, uploaderID,
                "Signature not verified, treated as unsigned: " + notice, null, zbs);
        } else {
            return new CheckResult(new ModFlags(MF_SIGNED), zbs.sid, uploaderID, notice, "invalid ZBS: " + zbs.detailedMessage, zbs);
        }
    }


    /** {@code unverifiable_signatures=unsigned}: see {@link #check}. Default {@code block}. */
    static boolean unverifiableAsUnsigned() {
        String v = Agent.arguments.get("unverifiable_signatures");
        return v != null && v.trim().equalsIgnoreCase("unsigned");
    }

    /**
     * Format a raw ZBS verification result for UI display.
     */
    public static String noticeForUi(Verification zbs) {
        if (zbs == null) return "";
        String shortMsg = zbs.shortMessage != null ? zbs.shortMessage.trim() : "";
        String detail = zbs.detailedMessage != null ? zbs.detailedMessage.trim() : "";
        if (shortMsg.isEmpty()) return detail;
        if (detail.isEmpty() || shortMsg.equals(detail)) return shortMsg;
        return shortMsg + "\n" + detail;
    }

    /**
     * @param jarSha256Hex lowercase hex SHA-256 of the JAR (same as Loader uses)
     */
    public static Verification verify(Path jarPath, Path zbsPath, String jarSha256Hex) {
        return verify(jarPath, zbsPath, jarSha256Hex, null);
    }

    public static Verification verify(
        Path jarPath,
        Path zbsPath,
        String jarSha256Hex,
        SteamID64 uploaderID
    ) {
        return verify(jarPath, zbsPath, jarSha256Hex, uploaderID, Collections.emptyMap());
    }

    /**
     * @param uploaderID Workshop item {@code creator} (SteamID64) when the mod is installed from the Workshop content path;
     *        {@code null} to skip uploader binding (e.g. no workshop id in path).
     */
    public static Verification verify(
        Path jarPath,
        Path zbsPath,
        String jarSha256Hex,
        SteamID64 uploaderID,
        Map<SteamID64, KnownAuthors.AuthorEntry> knownAuthors
    ) {
        if (zbsPath == null || !Files.isRegularFile(zbsPath)) {
            return new MissingSignature(null, "Missing .zbs file next to JAR: " + zbsPath);
        }
        SteamID64 sid;
        byte[] sig;
        try {
            ParsedZBS p = parseZBS(zbsPath);
            sid = p.sid;
            sig = p.signature;
        } catch (IOException e) {
            return new InvalidSignature(null, "Could not read .zbs: " + e.getMessage());
        }
        if (uploaderID != null) {
            if (!uploaderID.equals(sid)) {
                return new InvalidSignature(sid, "Declared SteamID64 does not match Workshop item uploader.");
            }
        }
        if (jarSha256Hex == null) {
            return new VerificationError(sid, "Missing JAR hash.", Collections.emptyList());
        }
        String canonical = "ZBS:" + sid.value() + ":" + jarSha256Hex.toLowerCase(Locale.ROOT);
        byte[] msg = canonical.getBytes(StandardCharsets.UTF_8);

        List<String> knownKeys = knownJavaModZBSHexes(sid, knownAuthors);
        if (!knownKeys.isEmpty()) {
            return verifyWithKeys(sid, msg, sig, knownKeys, "known authors list");
        }
        return verifyWithProfileKeys(sid, msg, sig);
    }

    /** Fetches the {@code JavaModZBS} keys from an author's Steam profile; replaceable in tests. */
    @FunctionalInterface
    interface ProfileKeyFetcher {
        List<String> fetch(SteamID64 sid) throws IOException;
    }

    static ProfileKeyFetcher profileKeyFetcher = ZBSVerifier::fetchJavaModZBSHexesFromSteam;
    static long profileRetryDelayMs = 1000;

    private static final String NO_PROFILE_KEY =
        "Could not find JavaModZBS:<64 hex> on Steam profile — add it to your profile summary.";

    /**
     * Keys from Steam profiles are cached on disk ({@link ProfileKeyCache}). Steam is only
     * asked when there is no cached key, the cached key does not verify this JAR (the author
     * may have rotated keys), or the cache entry is older than its TTL. A failed or key-less
     * Steam response never discards a cached key.
     */
    private static Verification verifyWithProfileKeys(SteamID64 sid, byte[] msg, byte[] sig) {
        ProfileKeyCache.Entry cached = ProfileKeyCache.get(sid);
        boolean stale = cached != null && cached.isStale(System.currentTimeMillis(), ProfileKeyCache.ttlMs());

        Verification fromCache = null;
        if (cached != null && !stale) {
            fromCache = verifyWithKeys(sid, msg, sig, cached.keys, "cached Steam profile keys");
            if (fromCache instanceof ValidSignature) {
                return fromCache;
            }
        }

        List<String> liveKeys = null;
        String fetchError = null;
        for (int attempt = 1; attempt <= 2 && (liveKeys == null || liveKeys.isEmpty()); attempt++) {
            if (attempt > 1) {
                Logger.info("ZBS: retrying Steam profile for " + sid + " (" + (fetchError != null ? fetchError : "no JavaModZBS key on page") + ")");
                sleepQuietly(profileRetryDelayMs);
            }
            try {
                liveKeys = profileKeyFetcher.fetch(sid);
                fetchError = null;
            } catch (Exception e) {
                liveKeys = null;
                fetchError = e.getMessage();
            }
        }

        if (liveKeys != null && !liveKeys.isEmpty()) {
            ProfileKeyCache.put(sid, liveKeys);
            return verifyWithKeys(sid, msg, sig, liveKeys, "Steam profile");
        }

        if (cached != null) {
            Logger.warn("ZBS: Steam profile for " + sid + " unavailable (" +
                (fetchError != null ? fetchError : "no JavaModZBS key on page") + "); using cached keys");
            return fromCache != null ? fromCache : verifyWithKeys(sid, msg, sig, cached.keys, "cached Steam profile keys");
        }
        if (fetchError != null) {
            return new VerificationError(sid, fetchError, Collections.emptyList());
        }
        return new VerificationError(sid, NO_PROFILE_KEY, Collections.emptyList());
    }

    private static Verification verifyWithKeys(SteamID64 sid, byte[] msg, byte[] sig, List<String> pubHexes, String keySource) {
        try {
            HexFormat hexFormat = HexFormat.of();
            for (String pubHex : pubHexes) {
                byte[] pubRaw;
                try {
                    pubRaw = hexFormat.parseHex(pubHex);
                } catch (Exception e) {
                    return new VerificationError(sid, "Invalid JavaModZBS hex in " + keySource + ".", pubHexes);
                }
                if (pubRaw.length != 32) {
                    return new VerificationError(sid, "JavaModZBS in " + keySource + " must be 64 hex chars (32-byte Ed25519 public key).", pubHexes);
                }
                Ed25519PublicKeyParameters pub = new Ed25519PublicKeyParameters(pubRaw, 0);
                Ed25519Signer signer = new Ed25519Signer();
                signer.init(false, pub);
                signer.update(msg, 0, msg.length);
                if (signer.verifySignature(sig)) {
                    return new ValidSignature(sid, pubHexes);
                }
            }
            return new InvalidSignature(sid, "Invalid signature — JAR may have been tampered with.", pubHexes);
        } catch (Exception e) {
            return new VerificationError(sid, e.getMessage(), pubHexes);
        }
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static List<String> knownJavaModZBSHexes(
        SteamID64 sid,
        Map<SteamID64, KnownAuthors.AuthorEntry> knownAuthors
    ) {
        if (sid == null || knownAuthors == null) {
            return Collections.emptyList();
        }
        KnownAuthors.AuthorEntry author = knownAuthors.get(sid);
        if (author == null || Utils.isBlank(author.keys)) {
            return Collections.emptyList();
        }
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (String key : author.keys) {
            if (key != null && !key.trim().isEmpty()) {
                keys.add(key.trim().toLowerCase(Locale.ROOT));
            }
        }
        return new ArrayList<>(keys);
    }

    private static List<String> fetchJavaModZBSHexesFromSteam(SteamID64 sid) throws IOException {
        String url = SteamWorkshop.authorProfileUrl(sid);
        String body = SteamWorkshop.getCachedBody(url, "");
        if (body == null) {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(SteamWorkshop.HTTP_TIMEOUT)
                .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                .GET()
                .build();
            HttpResponse<String> resp;
            try {
                resp = SteamWorkshop.http().send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while fetching Steam profile.", e);
            }
            int code = resp.statusCode();
            if (code != 200) {
                throw new IOException("Could not load Steam profile (HTTP " + code + ").");
            }
            body = resp.body();
            List<String> keys = parseJavaModZBSHexes(body);
            if (!keys.isEmpty()) {
                // A page without the key is usually Steam serving a partial or error page;
                // caching it would make every later check in this session fail too.
                SteamWorkshop.putCachedBody(url, "", body);
            }
            return keys;
        }
        return parseJavaModZBSHexes(body);
    }

    private static List<String> parseJavaModZBSHexes(String body) {
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        Matcher m = JAVA_MOD_ZBS_IN_HTML.matcher(body);
        while (m.find()) {
            keys.add(m.group(1).toLowerCase(Locale.ROOT));
        }
        return new ArrayList<>(keys);
    }

    private static final class ParsedZBS {
        final SteamID64 sid;
        final byte[] signature;

        ParsedZBS(SteamID64 sid, byte[] signature) {
            this.sid = sid;
            this.signature = signature;
        }
    }

    private static ParsedZBS parseZBS(Path zbsPath) throws IOException {
        try (BufferedReader r = Files.newBufferedReader(zbsPath, StandardCharsets.UTF_8)) {
            String l1 = r.readLine();
            String l2 = r.readLine();
            String l3 = r.readLine();
            if (l1 == null || l2 == null || l3 == null) {
                throw new IOException("Expected at least 3 lines (ZBS, SteamID64, Signature)");
            }
            l1 = l1.trim();
            l2 = l2.trim();
            l3 = l3.trim();
            if (!"ZBS".equals(l1)) {
                throw new IOException("First line must be ZBS");
            }
            Matcher m2 = LINE_STEAM_ID.matcher(l2);
            if (!m2.matches()) {
                throw new IOException("Second line must be SteamID64:<17 dec>");
            }
            Matcher m3 = LINE_SIGNATURE.matcher(l3);
            if (!m3.matches()) {
                throw new IOException("Third line must be Signature:<128 hex>");
            }
            SteamID64 sid = new SteamID64(Long.parseLong(m2.group(1)));
            byte[] sig;
            try {
                sig = HexFormat.of().parseHex(m3.group(1));
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid signature hex: " + e.getMessage());
            }
            return new ParsedZBS(sid, sig);
        }
    }

    public abstract static class Verification {
        /** Typed SteamID64 from .zbs when available; null on missing/unreadable signature files. */
        public final SteamID64 sid;
        /** Short human-readable message for compact UI cells. */
        public final String shortMessage;
        /** Extended human-readable message for tooltips/logging. */
        public final String detailedMessage;
        /** JavaModZBS keys used for verification (lowercase hex). */
        public final List<String> profileKeys;

        protected Verification(SteamID64 sid, String shortMessage, String detailedMessage) {
            this(sid, shortMessage, detailedMessage, Collections.emptyList());
        }

        protected Verification(SteamID64 sid, String shortMessage, String detailedMessage, List<String> profileKeys) {
            this.sid = sid;
            this.shortMessage = shortMessage != null ? shortMessage : "";
            this.detailedMessage = detailedMessage != null ? detailedMessage : "";
            this.profileKeys = profileKeys == null ? Collections.emptyList() : List.copyOf(profileKeys);
        }
    }

    /** Signature is valid for this JAR hash and Steam author key. */
    public static final class ValidSignature extends Verification {
        public ValidSignature(SteamID64 sid) {
            super(sid, "", "");
        }

        public ValidSignature(SteamID64 sid, List<String> profileKeys) {
            super(sid, "", "", profileKeys);
        }
    }

    /** Missing .zbs sidecar file (caller may allow this as unsigned). */
    public static final class MissingSignature extends Verification {
        public MissingSignature(SteamID64 sid, String message) {
            super(sid, "Missing signature file.", message);
        }
    }

    /** .zbs exists but signature does not validate or is malformed. */
    public static final class InvalidSignature extends Verification {
        public InvalidSignature(SteamID64 sid, String message) {
            super(sid, "Invalid signature.", message);
        }

        public InvalidSignature(SteamID64 sid, String message, List<String> profileKeys) {
            super(sid, "Invalid signature.", message, profileKeys);
        }
    }

    /** Verification failed due to external/operational problems (Steam API/profile/key fetch, etc.). */
    public static final class VerificationError extends Verification {
        public VerificationError(SteamID64 sid, String message) {
            super(sid, "Could not verify signature.", message);
        }

        public VerificationError(SteamID64 sid, String message, List<String> profileKeys) {
            super(sid, "Could not verify signature.", message, profileKeys);
        }
    }
}
