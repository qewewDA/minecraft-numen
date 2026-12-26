package com.dwinovo.numen.api.mind;

import com.dwinovo.numen.api.Constants;
import com.dwinovo.numen.api.mind.Token3Profiles.LegacyProvider;

import static com.dwinovo.numen.api.mind.Token3Profiles.canonicalLegacyId;
import static com.dwinovo.numen.api.mind.Token3Profiles.preset;
import static com.dwinovo.numen.api.mind.Token3Profiles.endpoint;
import static com.dwinovo.numen.api.mind.Token3Profiles.safeTransport;
import com.dwinovo.numen.api.agent.catalog.Api;
import com.dwinovo.numen.api.agent.llm.ConnectionProfile;
import com.dwinovo.numen.api.agent.llm.LlmEndpoint;
import com.dwinovo.numen.api.agent.llm.ModelCatalog;
import com.dwinovo.numen.api.agent.llm.ProviderLibrary;
import com.dwinovo.numen.api.agent.provider.LlmProvider;
import com.dwinovo.numen.api.library.EntryId;
import com.dwinovo.numen.api.store.Atomic;
import com.dwinovo.numen.api.store.Io;
import com.dwinovo.numen.api.store.JsonDoc;
import com.dwinovo.numen.api.store.Trees;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Offline, read-only review and explicit-confirmation repair engine for token3 provider profiles.
 * Never deletes libraries, never modifies legacy files or import markers, never overwrites or borrows
 * existing key files, never resurrects deleted profiles, and never overwrites existing bindings.
 */
public final class Token3ProfileReview {

    private Token3ProfileReview() {}

    /** Package-private write seam for atomic rollback tests. */
    @FunctionalInterface
    interface WriteAction {
        void write(Path path, byte[] bytes);
    }

    static volatile WriteAction writer = Atomic::write;

    private static final Object APPLY_LOCK = new Object();
    private static final String LEGACY_ID_PATTERN = "prov_[A-Za-z0-9_-]{1,90}";
    private static final int MAX_INVALID_ID_LENGTH = 95;
    private static final String MARKER_FILE = ".token3-profiles-imported";
    private static final String LEGACY_FILE = "providers.json";
    private static final String DIGEST_DOMAIN = "token3-profile-review-v1";

    private static final RouteSnapshot EMPTY_ROUTE = new RouteSnapshot("", "", "", "");
    private static final KeyStatus UNCHECKED_EMPTY_KEY = new KeyStatus(
            false, false, false, KeyMatch.NOT_CHECKED_UNSAFE, KeyMatch.NOT_CHECKED_UNSAFE, KeySource.NONE);

    private static final Set<String> KNOWN_PROTOCOLS = Set.of(
            Api.CHAT.id(), Api.RESPONSES.id(), Api.ANTHROPIC.id());

    private static final Set<String> LOCAL_PRESETS = Set.of("ollama", "lmstudio", "vllm");

    private static boolean isLegacyAlias(String provider) {
        if (provider == null || provider.isEmpty()) {
            return false;
        }
        String lower = provider.toLowerCase(Locale.ROOT);
        String canonical = canonicalLegacyId(lower);
        return preset(canonical) != null && !lower.equals(canonical);
    }

    // ---- Public model types ----

    public enum ImportState {
        NO_LEGACY_FILE,
        FIRST_TIME_PENDING,
        LEGACY_MARKER_1,
        TOKEN4_MARKER_2,
        UNKNOWN_MARKER,
        UNREADABLE_LEGACY,
        UNREADABLE_MARKER
    }

    public enum DriftKind {
        SILICONFLOW_REGION_DRIFT,
        DEEPSEEK_MISSING_BETA,
        MINIMAX_PATH_ANOMALY,
        LOCALHOST_HOST_DRIFT,
        URL_DRIFT,
        EMPTY_URL_MISSING_CATALOG,
        PROTOCOL_DRIFT,
        LEGACY_ALIAS_DRIFT,
        CONFLICT_PROFILE,
        BINDING_ANOMALY,
        USER_DELETED_OR_MISSING_PROFILE,
        URL_UNSAFE_OR_INVALID,
        UNKNOWN_SOURCE
    }

    public enum Action {
        NO_OP,
        FIX_PROFILE,
        SKIP_CONFLICT,
        SKIP_MISSING_OR_DELETED,
        SKIP_UNSAFE,
        MANUAL_ONLY
    }

    public enum KeyMatch {
        MATCHES_LEGACY,
        DIFFERS_FROM_LEGACY,
        MISSING_LEGACY,
        MISSING_CURRENT,
        NOT_CHECKED_UNSAFE
    }

    public enum KeySource {
        NONE,
        SHARED_SERVICE,
        ISOLATED_TOKEN3,
        CONFLICT_WITH_OTHER_PROFILE,
        UNKNOWN_EXISTING
    }

    /** Key presence and comparison flags only; never holds plaintext, substrings, lengths or hashes. */
    public record KeyStatus(
            boolean legacyPresent,
            boolean currentServicePresent,
            boolean targetServicePresent,
            KeyMatch currentMatch,
            KeyMatch targetMatch,
            KeySource source) {}

    public record RouteSnapshot(String provider, String protocol, String baseUrl, String fullUrl) {}

    public record BindingFinding(String companionId, String status, String currentTarget, String legacyTarget) {}

    public record ReviewItem(
            String id,
            Action recommendation,
            boolean canApply,
            Set<DriftKind> drifts,
            RouteSnapshot current,
            RouteSnapshot expected,
            KeyStatus keyStatus,
            List<BindingFinding> bindings,
            String reasonCode) {
        public ReviewItem {
            drifts = drifts == null || drifts.isEmpty()
                    ? Set.of()
                    : Collections.unmodifiableSet(EnumSet.copyOf(drifts));
            bindings = bindings == null ? List.of() : List.copyOf(bindings);
        }
    }

    public record ReviewPlan(
            ImportState state,
            String planDigest,
            List<ReviewItem> items,
            List<String> globalWarnings) {
        public ReviewPlan {
            items = items == null ? List.of() : List.copyOf(items);
            globalWarnings = globalWarnings == null ? List.of() : List.copyOf(globalWarnings);
        }
    }

    public enum ApplyStatus {
        APPLIED,
        NO_OP,
        STALE_PLAN,
        REJECTED_STATE,
        ROLLED_BACK,
        ROLLED_BACK_WITH_ERRORS
    }

    public record ApplyOptions(boolean allowCreateMissingLegacyKey, boolean allowCreateMissingBinding) {
        public static final ApplyOptions DEFAULT = new ApplyOptions(false, false);
    }

    public record ApplyResult(
            ApplyStatus status,
            List<String> appliedIds,
            Map<String, String> skippedReasons,
            List<String> rollbackErrors) {
        public ApplyResult {
            appliedIds = appliedIds == null ? List.of() : List.copyOf(appliedIds);
            skippedReasons = skippedReasons == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(skippedReasons));
            rollbackErrors = rollbackErrors == null ? List.of() : List.copyOf(rollbackErrors);
        }
    }

    // ---- Internal structures ----

    private record FileSnapshot(boolean existed, byte[] originalBytes) {}

    private record PlannedWrite(Path path, byte[] bytes, boolean createOnly, String ownerId, boolean isProfile) {}

    private record CurrentProfile(String id, Path path, JsonObject json, ConnectionProfile parsed, byte[] rawBytes) {}

    private record BindingScan(
            Map<String, List<BindingFinding>> findingsByProfile,
            Map<String, List<Path>> missingNewBindingPathsByProfile,
            List<String> warnings,
            Map<String, byte[]> rawBindingDigests) {}

    private record KeyFileRead(boolean exists, boolean readable, byte[] rawBytes, String stripped) {}

    private record ExpectedSpec(
            String id,
            String rawProvider,
            String canonicalId,
            LegacyProvider preset,
            String model,
            String legacyBaseUrl,
            String expectedBaseUrl,
            String legacyProtocol,
            String expectedProtocol,
            boolean baseUrlTypeOk,
            boolean protocolTypeOk,
            boolean validEndpoint,
            boolean safeEndpoint,
            boolean protocolSupported,
            boolean eligibleForKey,
            boolean sharedService,
            String targetService,
            String legacyKey) {}

    private record LibraryScan(
            Map<String, Path> myProfilePaths,
            Map<String, CurrentProfile> myProfiles,
            Set<String> corruptedMyIds,
            Set<String> otherNamespaceServices,
            Map<String, byte[]> rawFileDigests,
            List<String> warnings) {}

    private record ReviewContext(
            ImportState state,
            List<ReviewItem> items,
            List<String> warnings,
            String digest,
            Map<String, ExpectedSpec> expectedById,
            Map<String, Path> myProfilePaths,
            Map<String, List<Path>> missingBindingsByProfile) {}

    // ---- Public API ----

    /** Strictly read-only preview of drift between legacy token3 providers.json and the current client state. */
    public static ReviewPlan preview(Path client, ModelCatalog catalog) {
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(catalog, "catalog");
        ReviewContext ctx = inspect(client, catalog);
        return new ReviewPlan(ctx.state(), ctx.digest(), ctx.items(), ctx.warnings());
    }

    /** Applies approved repair items using {@link ApplyOptions#DEFAULT}. */
    public static ApplyResult apply(Path client, ModelCatalog catalog, ReviewPlan expectedPlan,
                                    Set<String> approvedIds) {
        return apply(client, catalog, expectedPlan, approvedIds, ApplyOptions.DEFAULT);
    }

    /**
     * Applies approved repair items after re-running preview under a class-wide mutex to prevent
     * {@link Atomic#write} fixed {@code .tmp} collisions and stale plan drift.
     */
    public static ApplyResult apply(Path client, ModelCatalog catalog, ReviewPlan expectedPlan,
                                    Set<String> approvedIds, ApplyOptions options) {
        return applyDigest(client, catalog, expectedPlan == null ? null : expectedPlan.planDigest(), approvedIds, options);
    }

    static ApplyResult applyDigest(Path client, ModelCatalog catalog, String expectedDigest,
                                   Set<String> approvedIds, ApplyOptions options) {
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(catalog, "catalog");
        ApplyOptions effectiveOptions = options == null ? ApplyOptions.DEFAULT : options;

        synchronized (APPLY_LOCK) {
            ReviewContext ctx = inspect(client, catalog);
            if (ctx.state() != ImportState.LEGACY_MARKER_1 && ctx.state() != ImportState.TOKEN4_MARKER_2) {
                return new ApplyResult(ApplyStatus.REJECTED_STATE, List.of(), Map.of(), List.of());
            }
            if (expectedDigest == null || !Objects.equals(expectedDigest, ctx.digest())) {
                return new ApplyResult(ApplyStatus.STALE_PLAN, List.of(), Map.of(), List.of());
            }
            if (approvedIds == null || approvedIds.isEmpty()) {
                return new ApplyResult(ApplyStatus.NO_OP, List.of(), Map.of(), List.of());
            }

            Path clientRoot = client.toAbsolutePath().normalize();
            Path legacyFile = clientRoot.resolveSibling(LEGACY_FILE);
            Path markerFile = clientRoot.resolve(MARKER_FILE);
            Path keyDir = clientRoot.resolve("keys");
            Path legacyCompanions = clientRoot.resolveSibling("companions");

            Map<String, ReviewItem> itemById = new LinkedHashMap<>();
            for (ReviewItem item : ctx.items()) {
                itemById.put(item.id(), item);
            }

            Map<String, String> skippedReasons = new LinkedHashMap<>();
            List<PlannedWrite> plannedWrites = new ArrayList<>();
            List<String> appliedIds = new ArrayList<>();

            for (String approvedId : new TreeSet<>(approvedIds)) {
                if (approvedId == null) {
                    continue;
                }
                ReviewItem item = itemById.get(approvedId);
                if (item == null) {
                    skippedReasons.put(approvedId, "unknown_review_item");
                    continue;
                }
                if (!item.canApply() || item.recommendation() != Action.FIX_PROFILE) {
                    skippedReasons.put(approvedId, item.reasonCode());
                    continue;
                }

                Path profilePath = ctx.myProfilePaths().get(approvedId);
                if (profilePath == null || !Files.isRegularFile(profilePath)) {
                    skippedReasons.put(approvedId, "profile_missing_or_deleted");
                    continue;
                }

                byte[] updatedBytes;
                try {
                    JsonObject obj = JsonParser.parseString(
                            Files.readString(profilePath, StandardCharsets.UTF_8)).getAsJsonObject();
                    applyRouteUpdates(obj, item);
                    // Validate updated profile parses cleanly before touching disk.
                    ProviderLibrary.profileFromJson(obj);
                    updatedBytes = obj.toString().getBytes(StandardCharsets.UTF_8);
                } catch (IOException | RuntimeException ex) {
                    skippedReasons.put(approvedId, "invalid_updated_profile");
                    continue;
                }

                Path normalizedProfile = profilePath.toAbsolutePath().normalize();
                if (!isSafeClientWriteTarget(normalizedProfile, clientRoot, legacyFile, markerFile, legacyCompanions)) {
                    skippedReasons.put(approvedId, "unsafe_write_target");
                    continue;
                }

                plannedWrites.add(new PlannedWrite(normalizedProfile, updatedBytes, false, approvedId, true));
                appliedIds.add(approvedId);

                ExpectedSpec spec = ctx.expectedById().get(approvedId);
                if (effectiveOptions.allowCreateMissingLegacyKey()
                        && spec != null
                        && item.keyStatus().legacyPresent()
                        && !item.keyStatus().targetServicePresent()
                        && item.keyStatus().source() != KeySource.CONFLICT_WITH_OTHER_PROFILE
                        && EntryId.segment(spec.targetService())) {
                    Path keyFile = keyDir.resolve(spec.targetService() + ".key").toAbsolutePath().normalize();
                    if (!Files.exists(keyFile)
                            && isSafeClientWriteTarget(keyFile, clientRoot, legacyFile, markerFile, legacyCompanions)) {
                        plannedWrites.add(new PlannedWrite(
                                keyFile, spec.legacyKey().getBytes(StandardCharsets.UTF_8), true, approvedId, false));
                    }
                }

                if (effectiveOptions.allowCreateMissingBinding()
                        && item.keyStatus().source() != KeySource.CONFLICT_WITH_OTHER_PROFILE) {
                    List<Path> bindingPaths = ctx.missingBindingsByProfile().getOrDefault(approvedId, List.of());
                    for (Path bindingPath : bindingPaths) {
                        Path normalizedBinding = bindingPath.toAbsolutePath().normalize();
                        if (!Files.exists(normalizedBinding)
                                && isSafeClientWriteTarget(normalizedBinding, clientRoot, legacyFile, markerFile, legacyCompanions)) {
                            JsonObject binding = Bindings.NONE.with(Slot.PROVIDER, EntryId.mine(approvedId)).toJson();
                            binding.addProperty(JsonDoc.VERSION, Bindings.FORMAT.current());
                            plannedWrites.add(new PlannedWrite(
                                    normalizedBinding, binding.toString().getBytes(StandardCharsets.UTF_8), true, approvedId, false));
                        }
                    }
                }
            }

            if (plannedWrites.isEmpty()) {
                return new ApplyResult(ApplyStatus.NO_OP, List.of(), skippedReasons, List.of());
            }

            // Snapshot every write target into memory before mutating anything on disk.
            Map<Path, FileSnapshot> snapshots = new LinkedHashMap<>();
            for (PlannedWrite pw : plannedWrites) {
                if (snapshots.containsKey(pw.path())) {
                    continue;
                }
                if (Files.isRegularFile(pw.path())) {
                    try {
                        snapshots.put(pw.path(), new FileSnapshot(true, Files.readAllBytes(pw.path())));
                    } catch (IOException ex) {
                        Constants.LOG.warn("[numen-import] cannot snapshot target file before review apply");
                        return new ApplyResult(ApplyStatus.ROLLED_BACK, List.of(), skippedReasons, List.of());
                    }
                } else if (Files.exists(pw.path())) {
                    skippedReasons.put(pw.ownerId(), "target_not_regular_file");
                    return new ApplyResult(ApplyStatus.ROLLED_BACK, List.of(), skippedReasons, List.of());
                } else {
                    snapshots.put(pw.path(), new FileSnapshot(false, null));
                }
            }

            List<Path> written = new ArrayList<>();
            try {
                for (PlannedWrite pw : plannedWrites) {
                    if (pw.createOnly() && Files.exists(pw.path())) {
                        throw new IllegalStateException("refusing to overwrite create-only target");
                    }
                    writer.write(pw.path(), pw.bytes());
                    written.add(pw.path());
                }
            } catch (RuntimeException ex) {
                Constants.LOG.warn("[numen-import] review apply failed after {} write(s); rolling back", written.size());
                List<String> rollbackErrors = rollback(written, snapshots);
                ApplyStatus status = rollbackErrors.isEmpty()
                        ? ApplyStatus.ROLLED_BACK
                        : ApplyStatus.ROLLED_BACK_WITH_ERRORS;
                return new ApplyResult(status, List.of(), skippedReasons, rollbackErrors);
            }

            return new ApplyResult(ApplyStatus.APPLIED, appliedIds, skippedReasons, List.of());
        }
    }

    private static void applyRouteUpdates(JsonObject obj, ReviewItem item) {
        RouteSnapshot expected = item.expected();
        if (!expected.provider().isEmpty() && !expected.provider().equals(raw(obj, "provider"))) {
            obj.addProperty("provider", expected.provider());
        }
        if (!expected.protocol().isEmpty()) {
            obj.addProperty("protocol", expected.protocol());
        }
        // Pin the full legacy base and protocol even if the previous service supplied them by default.
        if (!expected.baseUrl().isEmpty()) {
            obj.addProperty("base_url", expected.baseUrl());
        }
    }

    private static boolean isSafeClientWriteTarget(Path target, Path clientRoot, Path legacyFile,
                                                   Path markerFile, Path legacyCompanions) {
        Path normalizedTarget = target.toAbsolutePath().normalize();
        Path normalizedRoot = clientRoot.toAbsolutePath().normalize();
        if (!normalizedTarget.startsWith(normalizedRoot)) {
            return false;
        }
        if (normalizedTarget.equals(legacyFile.toAbsolutePath().normalize())
                || normalizedTarget.equals(markerFile.toAbsolutePath().normalize())
                || normalizedTarget.startsWith(legacyCompanions.toAbsolutePath().normalize())) {
            return false;
        }
        Path realTarget = resolveRealPath(normalizedTarget);
        Path realRoot = resolveRealPath(normalizedRoot);
        Path realLegacy = resolveRealPath(legacyFile);
        Path realMarker = resolveRealPath(markerFile);
        Path realCompanions = resolveRealPath(legacyCompanions);
        if (realTarget == null || realRoot == null || realLegacy == null
                || realMarker == null || realCompanions == null) {
            return false;
        }
        if (!realTarget.startsWith(realRoot)) {
            return false;
        }
        if (realTarget.equals(realLegacy)) {
            return false;
        }
        if (realTarget.equals(realMarker)) {
            return false;
        }
        return !realTarget.startsWith(realCompanions);
    }

    /**
     * Resolves symlinks via {@link Path#toRealPath}. For non-existent leaf targets, resolves the
     * nearest existing ancestor directory and re-appends missing segments. Returns {@code null}
     * for broken/dangling symlinks, symlink loops, or unresolvable paths.
     */
    private static Path resolveRealPath(Path path) {
        Path abs = path.toAbsolutePath().normalize();
        if (Files.exists(abs)) {
            try {
                return abs.toRealPath();
            } catch (IOException ex) {
                return null;
            }
        }
        if (Files.isSymbolicLink(abs)) {
            return null;
        }
        Deque<Path> missing = new ArrayDeque<>();
        Path cursor = abs;
        while (cursor != null && !Files.exists(cursor)) {
            if (Files.isSymbolicLink(cursor)) {
                return null;
            }
            Path name = cursor.getFileName();
            if (name == null) {
                return null;
            }
            missing.addFirst(name);
            cursor = cursor.getParent();
        }
        if (cursor == null) {
            return null;
        }
        try {
            Path resolved = cursor.toRealPath();
            for (Path segment : missing) {
                resolved = resolved.resolve(segment);
            }
            return resolved.normalize();
        } catch (IOException ex) {
            return null;
        }
    }

    private static List<String> rollback(List<Path> written, Map<Path, FileSnapshot> snapshots) {
        List<String> errors = new ArrayList<>();
        Set<Path> restored = new HashSet<>();
        for (int i = written.size() - 1; i >= 0; i--) {
            Path path = written.get(i);
            if (!restored.add(path)) {
                continue;
            }
            FileSnapshot snapshot = snapshots.get(path);
            if (snapshot == null) {
                continue;
            }
            try {
                if (snapshot.existed()) {
                    Atomic.write(path, snapshot.originalBytes());
                } else {
                    Trees.deleteFile(path);
                }
            } catch (RuntimeException ex) {
                Constants.LOG.warn("[numen-import] rollback failed for {}", path.getFileName());
                errors.add("rollback_failed:" + path.getFileName());
            }
        }
        return errors;
    }

    // ---- Core read-only inspection ----

    private static ReviewContext inspect(Path client, ModelCatalog catalog) {
        Path legacy = client.resolveSibling(LEGACY_FILE);
        Path marker = client.resolve(MARKER_FILE);
        Path library = client.resolve("library").resolve(ProviderLibrary.KIND.dir());
        Path keyDir = client.resolve("keys");

        List<String> warnings = new ArrayList<>();
        byte[] legacyBytes = null;
        byte[] markerBytes = null;

        if (!Files.exists(legacy)) {
            if (Files.exists(marker)) {
                warnings.add("marker_present_without_legacy_file");
                markerBytes = readBytesQuietly(marker);
            }
            String digest = computeDigest(ImportState.NO_LEGACY_FILE, legacyBytes, markerBytes,
                    List.of(), warnings, Map.of(), Map.of(), Map.of());
            return new ReviewContext(ImportState.NO_LEGACY_FILE, List.of(), warnings, digest,
                    Map.of(), Map.of(), Map.of());
        }
        if (!Files.isRegularFile(legacy)) {
            warnings.add("legacy_path_not_regular_file");
            String digest = computeDigest(ImportState.UNREADABLE_LEGACY, null, null,
                    List.of(), warnings, Map.of(), Map.of(), Map.of());
            return new ReviewContext(ImportState.UNREADABLE_LEGACY, List.of(), warnings, digest,
                    Map.of(), Map.of(), Map.of());
        }

        ImportState state;
        if (Files.exists(marker)) {
            if (!Files.isRegularFile(marker)) {
                warnings.add("marker_path_not_regular_file");
                state = ImportState.UNREADABLE_MARKER;
            } else {
                try {
                    markerBytes = Files.readAllBytes(marker);
                    String content = new String(markerBytes, StandardCharsets.UTF_8).strip();
                    state = switch (content) {
                        case "1" -> ImportState.LEGACY_MARKER_1;
                        case "2" -> ImportState.TOKEN4_MARKER_2;
                        default -> ImportState.UNKNOWN_MARKER;
                    };
                } catch (IOException ex) {
                    warnings.add("marker_unreadable");
                    state = ImportState.UNREADABLE_MARKER;
                }
            }
        } else {
            state = ImportState.FIRST_TIME_PENDING;
        }

        JsonArray entries = null;
        try {
            legacyBytes = Files.readAllBytes(legacy);
            JsonElement parsed = JsonParser.parseString(new String(legacyBytes, StandardCharsets.UTF_8));
            if (!(parsed instanceof JsonObject root) || !(root.get("entries") instanceof JsonArray arr)) {
                warnings.add("legacy_missing_entries_array");
                state = ImportState.UNREADABLE_LEGACY;
            } else {
                entries = arr;
            }
        } catch (IOException | RuntimeException ex) {
            // Never log parser exception messages because they may include legacy file body.
            warnings.add("legacy_unreadable_or_malformed");
            state = ImportState.UNREADABLE_LEGACY;
        }

        if (entries == null) {
            String digest = computeDigest(state, legacyBytes, markerBytes,
                    List.of(), warnings, Map.of(), Map.of(), Map.of());
            return new ReviewContext(state, List.of(), warnings, digest,
                    Map.of(), Map.of(), Map.of());
        }

        LibraryScan libScan = scanLibrary(library);
        warnings.addAll(libScan.warnings());

        BindingScan bindingScan = scanBindings(client, libScan.myProfilePaths());
        warnings.addAll(bindingScan.warnings());

        Map<String, KeyFileRead> keyCache = new TreeMap<>();
        Map<String, List<JsonObject>> groupedEntries = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<ReviewItem> items = new ArrayList<>();
        Set<String> invalidIds = new TreeSet<>();

        for (JsonElement element : entries) {
            if (!(element instanceof JsonObject source)) {
                warnings.add("non_object_legacy_entry");
                continue;
            }
            String id = raw(source, "id");
            if (!id.matches(LEGACY_ID_PATTERN)) {
                String safeId = sanitizeInvalidId(id);
                if (invalidIds.add(safeId)) {
                    items.add(new ReviewItem(
                            safeId,
                            Action.SKIP_UNSAFE,
                            false,
                            Set.of(DriftKind.UNKNOWN_SOURCE, DriftKind.URL_UNSAFE_OR_INVALID),
                            EMPTY_ROUTE,
                            EMPTY_ROUTE,
                            UNCHECKED_EMPTY_KEY,
                            List.of(),
                            "invalid_legacy_id"));
                }
                continue;
            }
            groupedEntries.computeIfAbsent(id, k -> new ArrayList<>()).add(source);
        }

        Map<String, ExpectedSpec> uniqueSpecs = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> duplicateIds = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

        for (var entry : groupedEntries.entrySet()) {
            String id = entry.getKey();
            List<JsonObject> rows = entry.getValue();
            if (rows.size() > 1) {
                duplicateIds.add(id);
                CurrentProfile cur = libScan.myProfiles().get(id);
                RouteSnapshot curRoute = cur == null ? EMPTY_ROUTE : snapshotOf(cur.parsed(), catalog);
                items.add(new ReviewItem(
                        id,
                        Action.SKIP_CONFLICT,
                        false,
                        Set.of(DriftKind.CONFLICT_PROFILE),
                        curRoute,
                        EMPTY_ROUTE,
                        UNCHECKED_EMPTY_KEY,
                        bindingScan.findingsByProfile().getOrDefault(id, List.of()),
                        "duplicate_legacy_id"));
                continue;
            }
            ExpectedSpec spec = buildExpectedSpec(id, rows.get(0), catalog);
            uniqueSpecs.put(id, spec);
        }

        // Batch-level key conflict detection on shared services (mirrors Token3Profiles.java L88-104).
        Map<String, String> batchSharedKeys = new HashMap<>();
        Set<String> batchKeyConflicts = new HashSet<>();
        for (ExpectedSpec spec : uniqueSpecs.values()) {
            if (!spec.eligibleForKey() || !spec.sharedService() || spec.legacyKey().isEmpty()) {
                continue;
            }
            String first = batchSharedKeys.putIfAbsent(spec.targetService(), spec.legacyKey());
            if (first != null && !constantTimeEquals(first, spec.legacyKey())) {
                batchKeyConflicts.add(spec.targetService());
            }
        }

        Map<String, ExpectedSpec> expectedById = new LinkedHashMap<>();
        for (ExpectedSpec spec : uniqueSpecs.values()) {
            expectedById.put(spec.id(), spec);
            ReviewItem item = evaluateItem(spec, libScan, bindingScan, keyDir, keyCache, batchKeyConflicts, catalog, warnings);
            items.add(item);
        }

        // Include dangling bindings that point to missing profiles not present in providers.json.
        Set<String> seenIds = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (ReviewItem item : items) {
            seenIds.add(item.id());
        }
        for (var entry : bindingScan.findingsByProfile().entrySet()) {
            String profileId = entry.getKey();
            if (seenIds.contains(profileId) || duplicateIds.contains(profileId)) {
                continue;
            }
            List<BindingFinding> findings = entry.getValue();
            boolean hasDangling = findings.stream().anyMatch(f ->
                    "DANGLING_BINDING_MISSING_PROFILE".equals(f.status())
                            || "NEW_BINDING_CORRUPTED".equals(f.status()));
            if (hasDangling) {
                warnings.add("binding_anomaly_without_legacy_entry:" + profileId);
            }
        }

        items.sort((a, b) -> a.id().compareToIgnoreCase(b.id()));
        Collections.sort(warnings);

        // Touch all referenced key files so any key content change invalidates planDigest.
        Map<String, byte[]> keyBytesForDigest = new TreeMap<>();
        for (var entry : keyCache.entrySet()) {
            if (entry.getValue().exists() && entry.getValue().readable() && entry.getValue().rawBytes() != null) {
                keyBytesForDigest.put(entry.getKey(), entry.getValue().rawBytes());
            }
        }

        String digest = computeDigest(state, legacyBytes, markerBytes, items, warnings,
                libScan.rawFileDigests(), bindingScan.rawBindingDigests(), keyBytesForDigest);
        return new ReviewContext(state, items, warnings, digest,
                expectedById, libScan.myProfilePaths(), bindingScan.missingNewBindingPathsByProfile());
    }

    private static ExpectedSpec buildExpectedSpec(String id, JsonObject source, ModelCatalog catalog) {
        String rawProvider = raw(source, "provider");
        String canonicalId = canonicalLegacyId(rawProvider);
        LegacyProvider old = preset(rawProvider);
        String model = text(source, "model");

        boolean baseUrlTypeOk = optionalString(source, "base_url");
        boolean protocolTypeOk = optionalString(source, "protocol");

        String rawUrl = raw(source, "base_url");
        String expectedUrl = rawUrl;
        if (expectedUrl.isBlank() && old != null && baseUrlTypeOk) {
            expectedUrl = old.baseUrl();
        }

        String legacyProtocol = text(source, "protocol");
        String expectedProtocol = legacyProtocol.isEmpty()
                ? (old == null ? "chat" : old.protocol())
                : legacyProtocol;

        URI endpoint = baseUrlTypeOk ? endpoint(expectedUrl) : null;
        boolean validEndpoint = baseUrlTypeOk && endpoint != null;
        boolean safeEndpoint = validEndpoint && safeTransport(endpoint);
        boolean protocolSupported = protocolTypeOk && KNOWN_PROTOCOLS.contains(expectedProtocol);
        String legacyKey = text(source, "api_key");

        boolean eligibleForKey = old != null
                && safeEndpoint
                && !model.isEmpty()
                && !legacyKey.isEmpty()
                && protocolTypeOk
                && protocolSupported
                && expectedProtocol.equals(old.protocol());

        boolean shared = false;
        String targetService = "token3_" + id;
        if (eligibleForKey) {
            var vendor = old.service() == null ? null : catalog.catalog().provider(old.service());
            URI target = vendor == null ? null : endpoint(vendor.baseUrl());
            shared = expectedUrl.equals(old.baseUrl())
                    && target != null
                    && endpoint.getScheme().equalsIgnoreCase(target.getScheme())
                    && endpoint.getHost().equalsIgnoreCase(target.getHost())
                    && endpoint.getPort() == target.getPort();
            targetService = shared ? old.service() : "token3_" + id;
        }

        return new ExpectedSpec(
                id,
                rawProvider,
                canonicalId,
                old,
                model,
                rawUrl,
                expectedUrl,
                legacyProtocol,
                expectedProtocol,
                baseUrlTypeOk,
                protocolTypeOk,
                validEndpoint,
                safeEndpoint,
                protocolSupported,
                eligibleForKey,
                shared,
                targetService,
                legacyKey);
    }

    private static ReviewItem evaluateItem(ExpectedSpec spec,
                                           LibraryScan libScan,
                                           BindingScan bindingScan,
                                           Path keyDir,
                                           Map<String, KeyFileRead> keyCache,
                                           Set<String> batchKeyConflicts,
                                           ModelCatalog catalog,
                                           List<String> warnings) {
        String id = spec.id();
        EnumSet<DriftKind> drifts = EnumSet.noneOf(DriftKind.class);
        List<BindingFinding> bindings = bindingScan.findingsByProfile().getOrDefault(id, List.of());
        for (BindingFinding bf : bindings) {
            if (!"BOUND_OK".equals(bf.status())) {
                if ("USER_DELETED_OR_MISSING_PROFILE".equals(bf.status())) {
                    drifts.add(DriftKind.USER_DELETED_OR_MISSING_PROFILE);
                } else {
                    drifts.add(DriftKind.BINDING_ANOMALY);
                }
            }
        }

        boolean missingModel = spec.model().isEmpty();
        boolean unknownSource = spec.preset() == null || missingModel;
        boolean protocolMismatchWithPreset = spec.preset() != null
                && spec.protocolTypeOk()
                && !spec.expectedProtocol().equals(spec.preset().protocol());
        boolean unsafeOrInvalidUrl = !spec.baseUrlTypeOk() || !spec.validEndpoint() || !spec.safeEndpoint();

        RouteSnapshot expectedRoute = buildExpectedRoute(spec, catalog);

        if (libScan.corruptedMyIds().contains(id)) {
            drifts.add(DriftKind.CONFLICT_PROFILE);
            return new ReviewItem(id, Action.MANUAL_ONLY, false, drifts, EMPTY_ROUTE, expectedRoute,
                    UNCHECKED_EMPTY_KEY, bindings, "corrupted_current_profile");
        }

        CurrentProfile current = libScan.myProfiles().get(id);
        if (current == null) {
            drifts.add(DriftKind.USER_DELETED_OR_MISSING_PROFILE);
            if (unknownSource) drifts.add(DriftKind.UNKNOWN_SOURCE);
            if (unsafeOrInvalidUrl) drifts.add(DriftKind.URL_UNSAFE_OR_INVALID);
            KeyStatus keyStatus = buildKeyStatus(spec, null, keyDir, keyCache, batchKeyConflicts,
                    libScan.otherNamespaceServices(), unsafeOrInvalidUrl, warnings);
            return new ReviewItem(id, Action.SKIP_MISSING_OR_DELETED, false, drifts, EMPTY_ROUTE, expectedRoute,
                    keyStatus, bindings, "profile_missing_or_deleted");
        }

        RouteSnapshot currentRoute = snapshotOf(current.parsed(), catalog);
        String currentRawProvider = raw(current.json(), "provider");
        String currentRawUrl = raw(current.json(), "base_url");

        // Validate current explicit base_url if present; redact unsafe URLs so query/userinfo never leak.
        boolean currentUrlUnsafe = false;
        if (!currentRawUrl.isEmpty()) {
            URI curUri = endpoint(currentRawUrl);
            if (curUri == null || !safeTransport(curUri)) {
                currentUrlUnsafe = true;
                drifts.add(DriftKind.URL_UNSAFE_OR_INVALID);
                if (curUri == null) {
                    currentRoute = new RouteSnapshot(currentRoute.provider(), currentRoute.protocol(), "", "");
                }
            }
        }

        KeyStatus keyStatus = buildKeyStatus(spec, currentRawProvider, keyDir, keyCache, batchKeyConflicts,
                libScan.otherNamespaceServices(), unsafeOrInvalidUrl || currentUrlUnsafe, warnings);

        if (missingModel) {
            drifts.add(DriftKind.UNKNOWN_SOURCE);
            return new ReviewItem(id, Action.MANUAL_ONLY, false, drifts, currentRoute, expectedRoute,
                    keyStatus, bindings, "missing_model");
        }
        if (unsafeOrInvalidUrl || currentUrlUnsafe) {
            drifts.add(DriftKind.URL_UNSAFE_OR_INVALID);
            return new ReviewItem(id, Action.SKIP_UNSAFE, false, drifts, currentRoute, expectedRoute,
                    keyStatus, bindings, "unsafe_or_invalid_url");
        }
        if (!spec.protocolTypeOk() || !spec.protocolSupported() || protocolMismatchWithPreset) {
            drifts.add(DriftKind.UNKNOWN_SOURCE);
            if (!normalizeProtocol(currentRoute.protocol()).equals(normalizeProtocol(spec.expectedProtocol()))) {
                drifts.add(DriftKind.PROTOCOL_DRIFT);
            }
            return new ReviewItem(id, Action.MANUAL_ONLY, false, drifts, currentRoute, expectedRoute,
                    keyStatus, bindings, "unsupported_or_mismatched_legacy_protocol");
        }
        if (unknownSource) {
            drifts.add(DriftKind.UNKNOWN_SOURCE);
            if (currentRoute.baseUrl().isBlank()) {
                drifts.add(DriftKind.EMPTY_URL_MISSING_CATALOG);
            }
            return new ReviewItem(id, Action.MANUAL_ONLY, false, drifts, currentRoute, expectedRoute,
                    keyStatus, bindings, "unknown_legacy_provider");
        }

        // Detect route and alias drifts between current profile and expected token3 route.
        detectRouteDrifts(spec, currentRawProvider, currentRoute, expectedRoute, drifts);

        // Detect conflict conditions that forbid automated rewriting.
        String conflictReason = detectConflict(spec, currentRawProvider, keyStatus, batchKeyConflicts,
                libScan.otherNamespaceServices());
        if (conflictReason != null) {
            drifts.add(DriftKind.CONFLICT_PROFILE);
            return new ReviewItem(id, Action.SKIP_CONFLICT, false, drifts, currentRoute, expectedRoute,
                    keyStatus, bindings, conflictReason);
        }

        // Keyless row must never be redirected onto a shared service that already holds a key.
        if (spec.legacyKey().isEmpty()
                && (keyStatus.targetServicePresent() || keyStatus.currentServicePresent())
                && (!currentRawProvider.equals(spec.targetService()) || hasFixableDrift(drifts))) {
            drifts.add(DriftKind.CONFLICT_PROFILE);
            return new ReviewItem(id, Action.SKIP_CONFLICT, false, drifts, currentRoute, expectedRoute,
                    keyStatus, bindings, "keyless_profile_existing_service_key");
        }

        if (!Objects.equals(spec.model(), current.parsed().model())) {
            drifts.add(DriftKind.CONFLICT_PROFILE);
            return new ReviewItem(id, Action.MANUAL_ONLY, false, drifts, currentRoute, expectedRoute,
                    keyStatus, bindings, "model_changed");
        }

        boolean needsRouteFix = hasFixableDrift(drifts);
        if (!needsRouteFix) {
            return new ReviewItem(id, Action.NO_OP, false, drifts, currentRoute, expectedRoute,
                    keyStatus, bindings, "no_drift");
        }

        String reason = primaryReason(drifts);
        return new ReviewItem(id, Action.FIX_PROFILE, true, drifts, currentRoute, expectedRoute,
                keyStatus, bindings, reason);
    }

    private static boolean hasFixableDrift(Set<DriftKind> drifts) {
        return drifts.contains(DriftKind.SILICONFLOW_REGION_DRIFT)
                || drifts.contains(DriftKind.DEEPSEEK_MISSING_BETA)
                || drifts.contains(DriftKind.MINIMAX_PATH_ANOMALY)
                || drifts.contains(DriftKind.LOCALHOST_HOST_DRIFT)
                || drifts.contains(DriftKind.URL_DRIFT)
                || drifts.contains(DriftKind.EMPTY_URL_MISSING_CATALOG)
                || drifts.contains(DriftKind.PROTOCOL_DRIFT)
                || drifts.contains(DriftKind.LEGACY_ALIAS_DRIFT);
    }

    private static String primaryReason(Set<DriftKind> drifts) {
        if (drifts.contains(DriftKind.SILICONFLOW_REGION_DRIFT)) return "siliconflow_region_drift";
        if (drifts.contains(DriftKind.DEEPSEEK_MISSING_BETA)) return "deepseek_missing_beta";
        if (drifts.contains(DriftKind.MINIMAX_PATH_ANOMALY)) return "minimax_path_anomaly";
        if (drifts.contains(DriftKind.LOCALHOST_HOST_DRIFT)) return "localhost_host_drift";
        if (drifts.contains(DriftKind.EMPTY_URL_MISSING_CATALOG)) return "empty_url_missing_catalog";
        if (drifts.contains(DriftKind.PROTOCOL_DRIFT)) return "protocol_drift";
        if (drifts.contains(DriftKind.LEGACY_ALIAS_DRIFT)) return "legacy_alias_drift";
        if (drifts.contains(DriftKind.URL_DRIFT)) return "url_drift";
        return "route_drift";
    }

    private static void detectRouteDrifts(ExpectedSpec spec,
                                          String currentRawProvider,
                                          RouteSnapshot currentRoute,
                                          RouteSnapshot expectedRoute,
                                          EnumSet<DriftKind> drifts) {
        String currentUrl = normalizeUrl(currentRoute.baseUrl());
        String expectedUrl = normalizeUrl(expectedRoute.baseUrl());
        String currentProto = normalizeProtocol(currentRoute.protocol());
        String expectedProto = normalizeProtocol(expectedRoute.protocol());
        URI curUri = currentUrl.isEmpty() ? null : endpoint(currentUrl);
        URI expUri = expectedUrl.isEmpty() ? null : endpoint(expectedUrl);

        // 1. Legacy alias or non-catalog legacy id written directly into current profile.
        if (isLegacyAlias(currentRawProvider)
                || (!currentRawProvider.equals(expectedRoute.provider())
                && preset(currentRawProvider) != null)) {
            if (!"siliconflow".equalsIgnoreCase(currentRawProvider)) {
                drifts.add(DriftKind.LEGACY_ALIAS_DRIFT);
            }
        }

        // 2. SiliconFlow China -> international drift (only when expected route targets .cn).
        if ("siliconflow".equals(spec.canonicalId())
                && expUri != null
                && "api.siliconflow.cn".equalsIgnoreCase(expUri.getHost())) {
            boolean curIsIntlHost = curUri != null && "api.siliconflow.com".equalsIgnoreCase(curUri.getHost());
            boolean curIsIntlProvider = "siliconflow".equalsIgnoreCase(currentRawProvider)
                    || "silicon".equalsIgnoreCase(currentRawProvider);
            if (curIsIntlHost || curIsIntlProvider) {
                drifts.add(DriftKind.SILICONFLOW_REGION_DRIFT);
            }
        }

        // 3. DeepSeek missing /beta path.
        if ("deepseek".equals(spec.canonicalId())
                && expUri != null
                && normalizeUrl(expUri.getPath()).endsWith("/beta")) {
            if (curUri != null
                    && "api.deepseek.com".equalsIgnoreCase(curUri.getHost())
                    && !normalizeUrl(curUri.getPath()).endsWith("/beta")) {
                drifts.add(DriftKind.DEEPSEEK_MISSING_BETA);
            }
        }

        // 4. MiniMax path or protocol anomaly (token3 uses /v1 + chat, snapshot uses /anthropic/v1 + anthropic).
        if ("minimax".equals(spec.canonicalId()) && spec.expectedBaseUrl().equals(spec.preset().baseUrl())) {
            String curPath = curUri == null ? "" : normalizeUrl(curUri.getPath());
            boolean pathAnomaly = curUri != null
                    && ("api.minimax.io".equalsIgnoreCase(curUri.getHost())
                    || "api.minimax.cn".equalsIgnoreCase(curUri.getHost()))
                    && !curPath.equals("/v1");
            boolean protoAnomaly = !currentProto.equals(expectedProto);
            if (pathAnomaly || protoAnomaly) {
                drifts.add(DriftKind.MINIMAX_PATH_ANOMALY);
            }
        }

        // 5. Local presets drifted from localhost to 127.0.0.1 / [::1].
        if (LOCAL_PRESETS.contains(spec.canonicalId())
                && expUri != null
                && "localhost".equalsIgnoreCase(expUri.getHost())
                && curUri != null
                && ("127.0.0.1".equals(curUri.getHost())
                || "[::1]".equals(curUri.getHost())
                || "::1".equals(curUri.getHost()))) {
            drifts.add(DriftKind.LOCALHOST_HOST_DRIFT);
        }

        // 6. Missing/empty effective URL.
        if (currentUrl.isEmpty()) {
            drifts.add(DriftKind.EMPTY_URL_MISSING_CATALOG);
        } else if (!expectedUrl.isEmpty() && !currentUrl.equals(expectedUrl)) {
            if (!drifts.contains(DriftKind.SILICONFLOW_REGION_DRIFT)
                    && !drifts.contains(DriftKind.DEEPSEEK_MISSING_BETA)
                    && !drifts.contains(DriftKind.MINIMAX_PATH_ANOMALY)
                    && !drifts.contains(DriftKind.LOCALHOST_HOST_DRIFT)) {
                drifts.add(DriftKind.URL_DRIFT);
            }
        }

        // 7. Protocol drift.
        if (!currentProto.equals(expectedProto)) {
            drifts.add(DriftKind.PROTOCOL_DRIFT);
        }

        // 8. Provider mismatch (e.g. token3_<id> vs shared service when eligible for key).
        if (spec.eligibleForKey()
                && !expectedRoute.provider().isEmpty()
                && !expectedRoute.provider().equals(currentRawProvider)
                && !drifts.contains(DriftKind.SILICONFLOW_REGION_DRIFT)
                && !drifts.contains(DriftKind.LEGACY_ALIAS_DRIFT)
                && !drifts.contains(DriftKind.LOCALHOST_HOST_DRIFT)
                && !drifts.contains(DriftKind.MINIMAX_PATH_ANOMALY)) {
            drifts.add(DriftKind.LEGACY_ALIAS_DRIFT);
        }
    }

    private static String detectConflict(ExpectedSpec spec,
                                         String currentRawProvider,
                                         KeyStatus keyStatus,
                                         Set<String> batchKeyConflicts,
                                         Set<String> otherNamespaceServices) {
        if (spec.sharedService() && batchKeyConflicts.contains(spec.targetService())) {
            return "batch_key_conflict";
        }
        if (spec.sharedService() && otherNamespaceServices.contains(spec.targetService())) {
            return "cross_namespace_service_conflict";
        }
        if (keyStatus.targetMatch() == KeyMatch.DIFFERS_FROM_LEGACY) {
            return "target_key_conflict";
        }
        if (keyStatus.currentMatch() == KeyMatch.DIFFERS_FROM_LEGACY
                && !Objects.equals(currentRawProvider, spec.targetService())) {
            return "current_key_conflict";
        }
        if (keyStatus.targetMatch() == KeyMatch.NOT_CHECKED_UNSAFE
                || keyStatus.currentMatch() == KeyMatch.NOT_CHECKED_UNSAFE) {
            return "unreadable_key_file";
        }
        return null;
    }

    private static KeyStatus buildKeyStatus(ExpectedSpec spec,
                                            String currentService,
                                            Path keyDir,
                                            Map<String, KeyFileRead> keyCache,
                                            Set<String> batchKeyConflicts,
                                            Set<String> otherNamespaceServices,
                                            boolean unsafeRoute,
                                            List<String> warnings) {
        boolean legacyPresent = !spec.legacyKey().isEmpty();
        KeyFileRead currentRead = readKeyFile(keyDir, currentService, keyCache, warnings);
        KeyFileRead targetRead = readKeyFile(keyDir, spec.targetService(), keyCache, warnings);

        KeyMatch currentMatch;
        KeyMatch targetMatch;
        if (unsafeRoute) {
            currentMatch = KeyMatch.NOT_CHECKED_UNSAFE;
            targetMatch = KeyMatch.NOT_CHECKED_UNSAFE;
        } else {
            currentMatch = matchKey(legacyPresent, spec.legacyKey(), currentRead);
            targetMatch = matchKey(legacyPresent, spec.legacyKey(), targetRead);
        }

        boolean conflict = (spec.sharedService() && batchKeyConflicts.contains(spec.targetService()))
                || (spec.sharedService() && otherNamespaceServices.contains(spec.targetService()))
                || targetMatch == KeyMatch.DIFFERS_FROM_LEGACY
                || (currentMatch == KeyMatch.DIFFERS_FROM_LEGACY
                && !Objects.equals(currentService, spec.targetService()));

        KeySource source;
        if (conflict) {
            source = KeySource.CONFLICT_WITH_OTHER_PROFILE;
        } else if (!legacyPresent) {
            source = currentRead.exists() || targetRead.exists() ? KeySource.UNKNOWN_EXISTING : KeySource.NONE;
        } else if (spec.eligibleForKey() && spec.sharedService()) {
            source = KeySource.SHARED_SERVICE;
        } else if (spec.eligibleForKey() && spec.targetService().startsWith("token3_")) {
            source = KeySource.ISOLATED_TOKEN3;
        } else if (currentRead.exists() || targetRead.exists()) {
            source = KeySource.UNKNOWN_EXISTING;
        } else {
            source = KeySource.NONE;
        }

        return new KeyStatus(legacyPresent, currentRead.exists(), targetRead.exists(),
                currentMatch, targetMatch, source);
    }

    private static KeyMatch matchKey(boolean legacyPresent, String legacyKey, KeyFileRead read) {
        if (read.exists() && !read.readable()) {
            return KeyMatch.NOT_CHECKED_UNSAFE;
        }
        if (!legacyPresent) {
            return KeyMatch.MISSING_LEGACY;
        }
        if (!read.exists()) {
            return KeyMatch.MISSING_CURRENT;
        }
        return constantTimeEquals(legacyKey, read.stripped())
                ? KeyMatch.MATCHES_LEGACY
                : KeyMatch.DIFFERS_FROM_LEGACY;
    }

    private static KeyFileRead readKeyFile(Path keyDir, String service,
                                           Map<String, KeyFileRead> keyCache, List<String> warnings) {
        if (service == null || service.isBlank() || !EntryId.segment(service)) {
            return new KeyFileRead(false, true, null, "");
        }
        return keyCache.computeIfAbsent(service, s -> {
            Path file = keyDir.resolve(s + ".key");
            if (!Files.exists(file)) {
                return new KeyFileRead(false, true, null, "");
            }
            if (!Files.isRegularFile(file)) {
                warnings.add("unreadable_key_file:" + s);
                return new KeyFileRead(true, false, null, "");
            }
            try {
                byte[] bytes = Files.readAllBytes(file);
                return new KeyFileRead(true, true, bytes, new String(bytes, StandardCharsets.UTF_8).strip());
            } catch (IOException ex) {
                warnings.add("unreadable_key_file:" + s);
                return new KeyFileRead(true, false, null, "");
            }
        });
    }

    private static RouteSnapshot buildExpectedRoute(ExpectedSpec spec, ModelCatalog catalog) {
        String provider = spec.eligibleForKey() ? spec.targetService() : "token3_" + spec.id();
        String baseUrl = spec.validEndpoint() ? spec.expectedBaseUrl() : "";
        String protocol = spec.protocolSupported() ? spec.expectedProtocol() : "chat";
        ConnectionProfile profile = new ConnectionProfile(
                provider, protocol, spec.model(), null, baseUrl, null,
                null, 0, null, 0, null, 0, 0);
        return snapshotOf(profile, catalog);
    }

    private static RouteSnapshot snapshotOf(ConnectionProfile profile, ModelCatalog catalog) {
        LlmEndpoint endpoint = catalog.resolve(profile.withApiKey(null));
        String baseUrl = endpoint.baseUrl() == null ? "" : endpoint.baseUrl();
        String protocol = endpoint.api().id();
        String fullUrl = baseUrl.isBlank()
                ? ""
                : composeUrl(baseUrl, LlmProvider.of(endpoint.compat()).chatPath());
        return new RouteSnapshot(endpoint.providerId(), protocol, baseUrl, fullUrl);
    }

    private static String composeUrl(String base, String chatPath) {
        String trimmed = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        return trimmed.endsWith(chatPath) ? trimmed : trimmed + chatPath;
    }

    private static LibraryScan scanLibrary(Path library) {
        Map<String, Path> myPaths = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, CurrentProfile> myProfiles = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> corruptedMyIds = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> otherNamespaceServices = new TreeSet<>();
        Map<String, byte[]> rawDigests = new TreeMap<>();
        List<String> warnings = new ArrayList<>();

        if (!Files.isDirectory(library)) {
            return new LibraryScan(myPaths, myProfiles, corruptedMyIds, otherNamespaceServices, rawDigests, warnings);
        }

        try (var spaces = Files.newDirectoryStream(library, Files::isDirectory)) {
            for (Path space : spaces) {
                String namespace = space.getFileName().toString();
                boolean isMine = EntryId.MINE.equals(namespace);
                try (var files = Files.newDirectoryStream(space, "*.json")) {
                    for (Path file : files) {
                        if (!Files.isRegularFile(file)) {
                            continue;
                        }
                        String fileName = file.getFileName().toString();
                        String profileId = fileName.substring(0, fileName.length() - 5);
                        if (isMine) {
                            myPaths.put(profileId, file);
                        }
                        try {
                            byte[] rawBytes = Files.readAllBytes(file);
                            rawDigests.put(namespace + "/" + fileName, rawBytes);
                            String text = new String(rawBytes, StandardCharsets.UTF_8);
                            JsonObject obj = JsonParser.parseString(text).getAsJsonObject();
                            ConnectionProfile parsed = ProviderLibrary.profileFromJson(obj);
                            if (isMine) {
                                myProfiles.put(profileId, new CurrentProfile(profileId, file, obj, parsed, rawBytes));
                            } else if (parsed.provider() != null && !parsed.provider().isBlank()) {
                                otherNamespaceServices.add(parsed.provider());
                            }
                        } catch (IOException | RuntimeException ex) {
                            if (isMine) {
                                corruptedMyIds.add(profileId);
                            }
                            warnings.add("unreadable_existing_profile:" + namespace + ":" + profileId);
                        }
                    }
                }
            }
        } catch (IOException ex) {
            warnings.add("library_scan_failed");
        }

        return new LibraryScan(myPaths, myProfiles, corruptedMyIds, otherNamespaceServices, rawDigests, warnings);
    }

    private static BindingScan scanBindings(Path client, Map<String, Path> myProfilePaths) {
        Map<String, List<BindingFinding>> findings = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, List<Path>> missingNewBindings = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<String> warnings = new ArrayList<>();
        Map<String, byte[]> rawDigests = new TreeMap<>();

        Path oldCompanions = client.resolveSibling("companions");
        Path newCompanions = client.resolve("companions");
        Set<String> companionIds = new TreeSet<>();

        collectCompanionIds(oldCompanions, companionIds, warnings);
        collectCompanionIds(newCompanions, companionIds, warnings);

        Io readOnlyIo = Io.direct(e -> { throw e; });

        for (String companionId : companionIds) {
            Path oldFile = oldCompanions.resolve(companionId).resolve(Bindings.FILE);
            Path newFile = newCompanions.resolve(companionId).resolve(Bindings.FILE);

            String legacyTarget = "";
            boolean legacyUnreadable = false;
            if (Files.exists(oldFile)) {
                if (!Files.isRegularFile(oldFile)) {
                    legacyUnreadable = true;
                } else {
                    try {
                        byte[] bytes = Files.readAllBytes(oldFile);
                        rawDigests.put("old/" + companionId, bytes);
                        JsonObject data = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
                        legacyTarget = raw(data, "provider");
                    } catch (IOException | RuntimeException ex) {
                        legacyUnreadable = true;
                    }
                }
            }

            boolean newExists = Files.exists(newFile);
            boolean newCorrupted = false;
            EntryId newBound = null;
            if (newExists) {
                if (!Files.isRegularFile(newFile)) {
                    newCorrupted = true;
                } else {
                    try {
                        byte[] bytes = Files.readAllBytes(newFile);
                        rawDigests.put("new/" + companionId, bytes);
                        var doc = new JsonDoc(newFile, Bindings.FORMAT, readOnlyIo);
                        newBound = doc.read().map(Bindings::read).orElse(Bindings.NONE).bound(Slot.PROVIDER);
                    } catch (IOException | RuntimeException ex) {
                        newCorrupted = true;
                    }
                }
            }

            if (legacyUnreadable) {
                warnings.add("unreadable_legacy_binding:" + companionId);
                if (!legacyTarget.isEmpty()) {
                    findings.computeIfAbsent(legacyTarget, k -> new ArrayList<>())
                            .add(new BindingFinding(companionId, "LEGACY_BINDING_UNREADABLE",
                                    newBound == null ? "" : newBound.toString(), ""));
                }
            }

            if (newCorrupted) {
                warnings.add("corrupted_new_binding:" + companionId);
                if (!legacyTarget.isEmpty()) {
                    findings.computeIfAbsent(legacyTarget, k -> new ArrayList<>())
                            .add(new BindingFinding(companionId, "NEW_BINDING_CORRUPTED", "", legacyTarget));
                }
                continue;
            }

            String currentTarget = newBound == null ? "" : newBound.toString();

            if (!legacyTarget.isEmpty()) {
                boolean profileExists = myProfilePaths.containsKey(legacyTarget);
                if (!newExists) {
                    if (!profileExists) {
                        findings.computeIfAbsent(legacyTarget, k -> new ArrayList<>())
                                .add(new BindingFinding(companionId, "USER_DELETED_OR_MISSING_PROFILE", "", legacyTarget));
                    } else {
                        findings.computeIfAbsent(legacyTarget, k -> new ArrayList<>())
                                .add(new BindingFinding(companionId, "MISSING_NEW_BINDING", "", legacyTarget));
                        missingNewBindings.computeIfAbsent(legacyTarget, k -> new ArrayList<>()).add(newFile);
                    }
                } else if (newBound != null && EntryId.MINE.equals(newBound.namespace())
                        && newBound.name().equalsIgnoreCase(legacyTarget)) {
                    String status = profileExists ? "BOUND_OK" : "DANGLING_BINDING_MISSING_PROFILE";
                    findings.computeIfAbsent(legacyTarget, k -> new ArrayList<>())
                            .add(new BindingFinding(companionId, status, currentTarget, legacyTarget));
                } else {
                    findings.computeIfAbsent(legacyTarget, k -> new ArrayList<>())
                            .add(new BindingFinding(companionId, "USER_OVERRIDDEN", currentTarget, legacyTarget));
                }
            } else if (newBound != null && EntryId.MINE.equals(newBound.namespace())) {
                String targetName = newBound.name();
                if (!myProfilePaths.containsKey(targetName)) {
                    findings.computeIfAbsent(targetName, k -> new ArrayList<>())
                            .add(new BindingFinding(companionId, "DANGLING_BINDING_MISSING_PROFILE", currentTarget, ""));
                }
            }
        }

        return new BindingScan(findings, missingNewBindings, warnings, rawDigests);
    }

    private static void collectCompanionIds(Path dir, Set<String> out, List<String> warnings) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (var stream = Files.newDirectoryStream(dir, Files::isDirectory)) {
            for (Path sub : stream) {
                String name = sub.getFileName().toString();
                try {
                    UUID.fromString(name);
                    out.add(name);
                } catch (IllegalArgumentException ignored) {
                    // Non-UUID directories are ignored safely.
                }
            }
        } catch (IOException ex) {
            warnings.add("companions_scan_failed");
        }
    }

    // ---- Digest and low-level helpers ----

    private static String computeDigest(ImportState state,
                                        byte[] legacyBytes,
                                        byte[] markerBytes,
                                        List<ReviewItem> items,
                                        List<String> warnings,
                                        Map<String, byte[]> profileFiles,
                                        Map<String, byte[]> bindingFiles,
                                        Map<String, byte[]> keyFiles) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            feed(md, DIGEST_DOMAIN);
            feed(md, state.name());
            feedBytes(md, "legacy", legacyBytes);
            feedBytes(md, "marker", markerBytes);
            for (String w : warnings) {
                feed(md, "warn:" + w);
            }
            for (ReviewItem item : items) {
                feed(md, "item:" + item.id());
                feed(md, item.recommendation().name());
                feed(md, Boolean.toString(item.canApply()));
                for (DriftKind d : item.drifts()) {
                    feed(md, "drift:" + d.name());
                }
                feedRoute(md, item.current());
                feedRoute(md, item.expected());
                KeyStatus ks = item.keyStatus();
                feed(md, ks.legacyPresent() + "|" + ks.currentServicePresent() + "|"
                        + ks.targetServicePresent() + "|" + ks.currentMatch().name() + "|"
                        + ks.targetMatch().name() + "|" + ks.source().name());
                for (BindingFinding bf : item.bindings()) {
                    feed(md, "bind:" + bf.companionId() + "|" + bf.status() + "|"
                            + bf.currentTarget() + "|" + bf.legacyTarget());
                }
                feed(md, item.reasonCode());
            }
            for (var e : profileFiles.entrySet()) {
                feedBytes(md, "prof:" + e.getKey(), e.getValue());
            }
            for (var e : bindingFiles.entrySet()) {
                feedBytes(md, "bindfile:" + e.getKey(), e.getValue());
            }
            for (var e : keyFiles.entrySet()) {
                // Mix raw key bytes into the overall composite digest only; never emit key hashes.
                feedBytes(md, "keystate:" + e.getKey(), e.getValue());
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static void feedRoute(MessageDigest md, RouteSnapshot r) {
        feed(md, r.provider() + "|" + r.protocol() + "|" + r.baseUrl() + "|" + r.fullUrl());
    }

    private static void feed(MessageDigest md, String value) {
        byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        md.update((byte) 0);
        md.update(bytes);
    }

    private static void feedBytes(MessageDigest md, String label, byte[] bytes) {
        feed(md, label);
        if (bytes == null) {
            md.update((byte) 1);
            return;
        }
        md.update((byte) 2);
        md.update(bytes);
    }

    private static byte[] readBytesQuietly(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return Files.readAllBytes(file);
        } catch (IOException ex) {
            return null;
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        byte[] ab = (a == null ? "" : a).getBytes(StandardCharsets.UTF_8);
        byte[] bb = (b == null ? "" : b).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(ab, bb);
    }

    private static String sanitizeInvalidId(String id) {
        if (id == null || id.isEmpty()) {
            return "invalid_empty_id";
        }
        StringBuilder sb = new StringBuilder(Math.min(id.length(), MAX_INVALID_ID_LENGTH));
        boolean truncated = false;
        for (int i = 0; i < id.length(); ) {
            int cp = id.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) {
                continue;
            }
            char out = (cp >= 0x21 && cp <= 0x7E) ? (char) cp : '_';
            if (sb.length() >= MAX_INVALID_ID_LENGTH) {
                truncated = true;
                break;
            }
            sb.append(out);
        }
        if (sb.isEmpty()) {
            return "invalid_empty_id";
        }
        String sanitized = truncated
                ? sb.substring(0, MAX_INVALID_ID_LENGTH - 3) + "..."
                : sb.toString();
        if (sanitized.matches(LEGACY_ID_PATTERN)) {
            String prefixed = "invalid_" + sanitized;
            return prefixed.length() > MAX_INVALID_ID_LENGTH
                    ? prefixed.substring(0, MAX_INVALID_ID_LENGTH - 3) + "..."
                    : prefixed;
        }
        return sanitized;
    }

    private static String normalizeUrl(String url) {
        if (url == null) {
            return "";
        }
        String trimmed = url.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String normalizeProtocol(String protocol) {
        return protocol == null || protocol.isBlank() ? Api.CHAT.id() : protocol.strip();
    }

    private static boolean optionalString(JsonObject o, String field) {
        return !o.has(field) || o.get(field).isJsonNull() || o.get(field) instanceof JsonPrimitive p && p.isString();
    }

    private static String raw(JsonObject o, String field) {
        return o != null && o.get(field) instanceof JsonPrimitive p && p.isString() ? p.getAsString() : "";
    }

    private static String text(JsonObject o, String field) {
        return raw(o, field).strip();
    }
}
