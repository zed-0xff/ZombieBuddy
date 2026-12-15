package me.zed_0xff.zombie_buddy;

import static org.junit.jupiter.api.Assertions.*;

import static me.zed_0xff.zombie_buddy.SteamWorkshop.SteamID64;
import static me.zed_0xff.zombie_buddy.SteamWorkshop.WorkshopItemID;
import static me.zed_0xff.zombie_buddy.ModFlags.*;

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

class ZBSVerifierTest {

    private static final SteamID64 AUTHOR_ID = new SteamID64(76561198000000000L);
    private static final SteamID64 OTHER_ID = new SteamID64(76561198000000001L);
    private static final WorkshopItemID WORKSHOP_ID = new WorkshopItemID(3709229404L);

    @TempDir
    Path tempDir;

    private ZBSVerifier.ProfileKeyFetcher originalFetcher;
    private long originalRetryDelay;
    private final List<SteamID64> profileFetches = new ArrayList<>();

    @BeforeEach
    void isolateProfileKeys() {
        originalFetcher = ZBSVerifier.profileKeyFetcher;
        originalRetryDelay = ZBSVerifier.profileRetryDelayMs;
        ZBSVerifier.profileRetryDelayMs = 0;
        ProfileKeyCache.useFileForTesting(tempDir.resolve("profile_keys.json"));
        steamReturns();
    }

    @AfterEach
    void restoreProfileKeys() {
        ZBSVerifier.profileKeyFetcher = originalFetcher;
        ZBSVerifier.profileRetryDelayMs = originalRetryDelay;
        ProfileKeyCache.useFileForTesting(null);
    }

    @Test
    void verify_acceptsValidSignatureFromKnownAuthorKey() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);

        ZBSVerifier.Verification result = ZBSVerifier.verify(
            fixture.jarPath,
            fixture.zbsPath,
            fixture.jarHash,
            AUTHOR_ID,
            knownAuthors(AUTHOR_ID, fixture.publicKeyHex)
        );

        assertInstanceOf(ZBSVerifier.ValidSignature.class, result);
        assertEquals(AUTHOR_ID, result.sid);
        assertEquals(List.of(fixture.publicKeyHex), result.profileKeys);
    }

    @Test
    void verify_rejectsUploaderMismatchBeforeCheckingSignature() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);

        ZBSVerifier.Verification result = ZBSVerifier.verify(
            fixture.jarPath,
            fixture.zbsPath,
            fixture.jarHash,
            OTHER_ID,
            knownAuthors(AUTHOR_ID, fixture.publicKeyHex)
        );

        assertInstanceOf(ZBSVerifier.InvalidSignature.class, result);
        assertEquals(AUTHOR_ID, result.sid);
        assertEquals("Declared SteamID64 does not match Workshop item uploader.", result.detailedMessage);
    }

    @Test
    void verify_rejectsTamperedJarHash() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);

        ZBSVerifier.Verification result = ZBSVerifier.verify(
            fixture.jarPath,
            fixture.zbsPath,
            "0".repeat(64),
            AUTHOR_ID,
            knownAuthors(AUTHOR_ID, fixture.publicKeyHex)
        );

        assertInstanceOf(ZBSVerifier.InvalidSignature.class, result);
        assertEquals("Invalid signature — JAR may have been tampered with.", result.detailedMessage);
    }

    @Test
    void verify_reportsMalformedSidecar() throws Exception {
        Path jarPath = writeJar("malformed jar");
        Path zbsPath = tempDir.resolve("malformed.jar.zbs");
        Files.writeString(zbsPath, "ZBS\nSteamID64:not-a-steamid\nSignature:00\n");

        ZBSVerifier.Verification result = ZBSVerifier.verify(
            jarPath,
            zbsPath,
            sha256Hex(jarPath),
            AUTHOR_ID,
            Map.of()
        );

        assertInstanceOf(ZBSVerifier.InvalidSignature.class, result);
        assertNull(result.sid);
        assertTrue(result.detailedMessage.contains("Second line must be SteamID64"));
    }

    @Test
    void verify_reportsMissingSidecar() throws Exception {
        Path jarPath = writeJar("missing zbs");
        Path missingZBS = tempDir.resolve("missing.jar.zbs");

        ZBSVerifier.Verification result = ZBSVerifier.verify(jarPath, missingZBS, sha256Hex(jarPath));

        assertInstanceOf(ZBSVerifier.MissingSignature.class, result);
        assertNull(result.sid);
        assertTrue(result.detailedMessage.contains("Missing .zbs file next to JAR"));
    }

    @Test
    void check_treatsMissingSidecarAsUnsignedWhenAllowed() throws Exception {
        Path jarPath = writeJar("unsigned allowed");
        Map<WorkshopItemID, SteamWorkshop.ItemDetails> workshopDetails = workshopDetails(AUTHOR_ID);

        ZBSVerifier.CheckResult result = ZBSVerifier.check(
            jarPath,
            sha256Hex(jarPath),
            WORKSHOP_ID,
            true,
            true,
            workshopDetails
        );

        assertFalse(result.flags().has(MF_SIGNED));
        assertEquals(AUTHOR_ID, result.uploaderID());
        assertTrue(result.flags().has(MF_VALID));
        assertNull(result.verification());
    }

    @Test
    void check_blocksMissingSidecarWhenUnsignedNotAllowed() throws Exception {
        Path jarPath = writeJar("unsigned blocked");
        Map<WorkshopItemID, SteamWorkshop.ItemDetails> workshopDetails = workshopDetails(AUTHOR_ID);

        ZBSVerifier.CheckResult result = ZBSVerifier.check(
            jarPath,
            sha256Hex(jarPath),
            WORKSHOP_ID,
            true,
            false,
            workshopDetails
        );

        assertFalse(result.flags().has(MF_SIGNED));
        assertEquals(AUTHOR_ID, result.uploaderID());
        assertFalse(result.flags().has(MF_VALID));
        assertEquals("missing .zbs file; allow_unsigned_mods=false", result.blockReason());
    }

    @Test
    void check_bindsSignatureToWorkshopUploader() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        Map<WorkshopItemID, SteamWorkshop.ItemDetails> workshopDetails = workshopDetails(AUTHOR_ID);

        ZBSVerifier.CheckResult result = ZBSVerifier.check(
            fixture.jarPath,
            fixture.jarHash,
            WORKSHOP_ID,
            true,
            true,
            workshopDetails,
            knownAuthors(AUTHOR_ID, fixture.publicKeyHex)
        );

        assertTrue(result.flags().hasAll(MF_VALID, MF_SIGNED));
        assertEquals(AUTHOR_ID, result.uploaderID());
        assertInstanceOf(ZBSVerifier.ValidSignature.class, result.verification());
    }

    @Test
    void noticeForUi_combinesShortAndDetailedMessages() {
        ZBSVerifier.Verification result = new ZBSVerifier.InvalidSignature(AUTHOR_ID, "Long explanation.");

        assertEquals("Invalid signature.\nLong explanation.", ZBSVerifier.noticeForUi(result));
    }

    @Test
    void verify_fetchesProfileKeyOnceAndCachesItOnDisk() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        steamReturns(List.of(fixture.publicKeyHex));

        ZBSVerifier.Verification result = verifyWithoutKnownAuthors(fixture);

        assertInstanceOf(ZBSVerifier.ValidSignature.class, result);
        assertEquals(List.of(AUTHOR_ID), profileFetches);
        assertTrue(Files.readString(tempDir.resolve("profile_keys.json")).contains(fixture.publicKeyHex));
    }

    @Test
    void verify_usesCachedProfileKeyWithoutAskingSteam() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        steamReturns(List.of(fixture.publicKeyHex));
        verifyWithoutKnownAuthors(fixture);
        // Simulate a new game launch: drop the in-memory copy, keep the file.
        ProfileKeyCache.useFileForTesting(tempDir.resolve("profile_keys.json"));
        profileFetches.clear();
        steamFails("should not be called");

        ZBSVerifier.Verification result = verifyWithoutKnownAuthors(fixture);

        assertInstanceOf(ZBSVerifier.ValidSignature.class, result);
        assertTrue(profileFetches.isEmpty());
    }

    @Test
    void verify_retriesWhenSteamServesProfileWithoutKey() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        steamReturns(List.of(), List.of(fixture.publicKeyHex));

        ZBSVerifier.Verification result = verifyWithoutKnownAuthors(fixture);

        assertInstanceOf(ZBSVerifier.ValidSignature.class, result);
        assertEquals(2, profileFetches.size());
    }

    @Test
    void verify_fallsBackToStaleCachedKeyWhenSteamIsUnavailable() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        writeProfileCache(AUTHOR_ID, fixture.publicKeyHex, daysAgo(45));
        steamFails("HTTP 429");

        ZBSVerifier.Verification result = verifyWithoutKnownAuthors(fixture);

        assertInstanceOf(ZBSVerifier.ValidSignature.class, result);
        assertEquals(2, profileFetches.size(), "a stale entry is refreshed from Steam first");
    }

    @Test
    void verify_refetchesWhenCachedKeyDoesNotMatchAndUpdatesCache() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        String oldKey = "ab".repeat(32);
        writeProfileCache(AUTHOR_ID, oldKey, System.currentTimeMillis());
        steamReturns(List.of(fixture.publicKeyHex));

        ZBSVerifier.Verification result = verifyWithoutKnownAuthors(fixture);

        assertInstanceOf(ZBSVerifier.ValidSignature.class, result);
        assertEquals(List.of(AUTHOR_ID), profileFetches);
        String cache = Files.readString(tempDir.resolve("profile_keys.json"));
        assertTrue(cache.contains(fixture.publicKeyHex));
        assertFalse(cache.contains(oldKey));
    }

    @Test
    void verify_rejectsTamperedJarEvenWithCachedKey() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        writeProfileCache(AUTHOR_ID, fixture.publicKeyHex, System.currentTimeMillis());
        steamReturns(List.of(fixture.publicKeyHex));

        ZBSVerifier.Verification result = ZBSVerifier.verify(
            fixture.jarPath, fixture.zbsPath, "0".repeat(64), AUTHOR_ID, Map.of());

        assertInstanceOf(ZBSVerifier.InvalidSignature.class, result);
    }

    @Test
    void verify_reportsMissingProfileKeyWhenNothingIsCached() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        steamReturns(List.of(), List.of());

        ZBSVerifier.Verification result = verifyWithoutKnownAuthors(fixture);

        assertInstanceOf(ZBSVerifier.VerificationError.class, result);
        assertTrue(result.detailedMessage.startsWith("Could not find JavaModZBS"));
        assertFalse(Files.exists(tempDir.resolve("profile_keys.json")));
    }

    @Test
    void verify_doesNotConsultSteamForKnownAuthors() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        steamFails("should not be called");

        ZBSVerifier.verify(fixture.jarPath, fixture.zbsPath, fixture.jarHash, AUTHOR_ID,
            knownAuthors(AUTHOR_ID, fixture.publicKeyHex));

        assertTrue(profileFetches.isEmpty());
    }

    @Test
    void verify_ignoresCachedKeyOlderThanMaxAgeWhenSteamIsUnavailable() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        writeProfileCache(AUTHOR_ID, fixture.publicKeyHex, daysAgo(ProfileKeyCache.MAX_AGE_DAYS + 1));
        steamFails("HTTP 429");

        ZBSVerifier.Verification result = verifyWithoutKnownAuthors(fixture);

        assertInstanceOf(ZBSVerifier.VerificationError.class, result);
    }

    @Test
    void verify_ttlZeroAsksSteamEveryTime() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        writeProfileCache(AUTHOR_ID, fixture.publicKeyHex, System.currentTimeMillis());
        steamReturns(List.of(fixture.publicKeyHex));
        Agent.arguments.put("profile_keys_ttl_days", "0");
        try {
            ZBSVerifier.Verification result = verifyWithoutKnownAuthors(fixture);

            assertInstanceOf(ZBSVerifier.ValidSignature.class, result);
            assertEquals(1, profileFetches.size());
        } finally {
            Agent.arguments.remove("profile_keys_ttl_days");
        }
    }

    private static long daysAgo(int days) {
        return System.currentTimeMillis() - days * 24L * 60 * 60 * 1000;
    }

    @Test
    void check_blocksUnverifiableSignatureByDefault() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        steamReturns(List.of());

        ZBSVerifier.CheckResult result = ZBSVerifier.check(
            fixture.jarPath, fixture.jarHash, WORKSHOP_ID, false, true, Map.of(), Map.of());

        assertFalse(result.flags().has(MF_VALID));
        assertNotNull(result.blockReason());
    }

    @Test
    void check_treatsUnverifiableSignatureAsUnsignedWhenEnabled() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        steamReturns(List.of());
        Agent.arguments.put("unverifiable_signatures", "unsigned");
        try {
            ZBSVerifier.CheckResult result = ZBSVerifier.check(
                fixture.jarPath, fixture.jarHash, WORKSHOP_ID, false, true, Map.of(), Map.of());

            assertTrue(result.flags().has(MF_VALID));
            assertFalse(result.flags().has(MF_SIGNED));
            assertNull(result.blockReason());
            assertInstanceOf(ZBSVerifier.VerificationError.class, result.verification());
        } finally {
            Agent.arguments.remove("unverifiable_signatures");
        }
    }

    @Test
    void check_unverifiableStillBlocksWhenUnsignedModsAreNotAllowed() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        steamFails("HTTP 429");
        Agent.arguments.put("unverifiable_signatures", "unsigned");
        try {
            ZBSVerifier.CheckResult result = ZBSVerifier.check(
                fixture.jarPath, fixture.jarHash, WORKSHOP_ID, false, false, Map.of(), Map.of());

            assertFalse(result.flags().has(MF_VALID));
        } finally {
            Agent.arguments.remove("unverifiable_signatures");
        }
    }

    @Test
    void check_invalidSignatureStillBlocksWhenEnabled() throws Exception {
        SignedFixture fixture = signedFixture(AUTHOR_ID);
        Agent.arguments.put("unverifiable_signatures", "unsigned");
        try {
            ZBSVerifier.CheckResult result = ZBSVerifier.check(
                fixture.jarPath, "0".repeat(64), WORKSHOP_ID, false, true, Map.of(),
                knownAuthors(AUTHOR_ID, fixture.publicKeyHex));

            assertFalse(result.flags().has(MF_VALID));
            assertTrue(result.blockReason().startsWith("invalid ZBS:"));
        } finally {
            Agent.arguments.remove("unverifiable_signatures");
        }
    }

    private ZBSVerifier.Verification verifyWithoutKnownAuthors(SignedFixture fixture) {
        return ZBSVerifier.verify(fixture.jarPath, fixture.zbsPath, fixture.jarHash, AUTHOR_ID, Map.of());
    }

    /** Each fetch returns the next list; the last one repeats. */
    @SafeVarargs
    private void steamReturns(List<String>... responses) {
        ZBSVerifier.profileKeyFetcher = sid -> {
            profileFetches.add(sid);
            if (responses.length == 0) return List.of();
            return responses[Math.min(profileFetches.size(), responses.length) - 1];
        };
    }

    private void steamFails(String message) {
        ZBSVerifier.profileKeyFetcher = sid -> {
            profileFetches.add(sid);
            throw new java.io.IOException(message);
        };
    }

    private void writeProfileCache(SteamID64 sid, String key, long fetchedAt) throws Exception {
        Path file = tempDir.resolve("profile_keys.json");
        Files.writeString(file, "{\"" + sid + "\": {\"keys\": [\"" + key + "\"], \"fetched_at\": " + fetchedAt + "}}");
        ProfileKeyCache.useFileForTesting(file);
    }

    private SignedFixture signedFixture(SteamID64 sid) throws Exception {
        Path jarPath = writeJar("jar contents for " + sid);
        String jarHash = sha256Hex(jarPath);

        byte[] seed = new byte[32];
        for (int i = 0; i < seed.length; i++) {
            seed[i] = (byte) (i + 1);
        }
        Ed25519PrivateKeyParameters privateKey = new Ed25519PrivateKeyParameters(seed, 0);
        String publicKeyHex = hex(privateKey.generatePublicKey().getEncoded());

        Ed25519Signer signer = new Ed25519Signer();
        signer.init(true, privateKey);
        byte[] message = ("ZBS:" + sid.value() + ":" + jarHash).getBytes(StandardCharsets.UTF_8);
        signer.update(message, 0, message.length);
        String signatureHex = hex(signer.generateSignature());

        Path zbsPath = jarPath.resolveSibling(jarPath.getFileName().toString() + ".zbs");
        Files.writeString(
            zbsPath,
            "ZBS\nSteamID64:" + sid.value() + "\nSignature:" + signatureHex + "\n",
            StandardCharsets.UTF_8
        );

        return new SignedFixture(jarPath, zbsPath, jarHash, publicKeyHex);
    }

    private Path writeJar(String content) throws Exception {
        Path jar = tempDir.resolve("test-" + Math.abs(content.hashCode()) + ".jar");
        Files.writeString(jar, content, StandardCharsets.UTF_8);
        return jar;
    }

    private static Map<SteamID64, KnownAuthors.AuthorEntry> knownAuthors(SteamID64 sid, String publicKeyHex) {
        KnownAuthors.AuthorEntry author = new KnownAuthors.AuthorEntry();
        author.id = sid;
        author.name = "Test Author";
        author.keys = List.of(publicKeyHex);
        Map<SteamID64, KnownAuthors.AuthorEntry> authors = new LinkedHashMap<>();
        authors.put(sid, author);
        return authors;
    }

    private static Map<WorkshopItemID, SteamWorkshop.ItemDetails> workshopDetails(SteamID64 uploaderID) {
        return Map.of(
            WORKSHOP_ID,
            new SteamWorkshop.ItemDetails(
                new SteamWorkshop.BanInfo(false, ""),
                uploaderID
            )
        );
    }

    private static String sha256Hex(Path path) throws Exception {
        byte[] bytes = Files.readAllBytes(path);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return hex(digest.digest(bytes));
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    private record SignedFixture(Path jarPath, Path zbsPath, String jarHash, String publicKeyHex) {}
}
