package com.dwinovo.numen.api.mind;

import com.dwinovo.numen.api.agent.llm.ModelCatalog;
import com.dwinovo.numen.api.library.EntryId;
import com.dwinovo.numen.api.mind.Token3ProfileReview.*;

import java.nio.file.Path;
import java.util.Set;

/**
 * One locally selected profile. Keep the review token private and never put the legacy plan,
 * custom URLs, companion IDs or key rows in a UI table, packet or log.
 */
public final class ProfileRouteCheck {
    public enum Status { NO_ENTRY, MANUAL, CHECK_KEY, MATCH, READY }

    private final String id;
    private final String digest;
    private final Status status;
    private final String current;
    private final String expected;

    private ProfileRouteCheck(String id, String digest, Status status, String current, String expected) {
        this.id = id;
        this.digest = digest;
        this.status = status;
        this.current = current;
        this.expected = expected;
    }

    public Status status() { return status; }
    public String current() { return current; }
    public String expected() { return expected; }

    public static boolean available(String qualifiedId) {
        EntryId entry = EntryId.parse(qualifiedId);
        return entry != null && EntryId.MINE.equals(entry.namespace())
                && entry.name().matches("prov_[A-Za-z0-9_-]{1,90}");
    }

    public static ProfileRouteCheck inspect(Path client, ModelCatalog catalog, String qualifiedId) {
        if (!available(qualifiedId)) return unavailable(Status.NO_ENTRY);
        String id = EntryId.parse(qualifiedId).name();
        ReviewPlan plan = Token3ProfileReview.preview(client, catalog);
        if (plan.state() == ImportState.NO_LEGACY_FILE) return unavailable(Status.NO_ENTRY);
        if (plan.state() != ImportState.LEGACY_MARKER_1 && plan.state() != ImportState.TOKEN4_MARKER_2) {
            return unavailable(Status.MANUAL);
        }
        ReviewItem item = plan.items().stream().filter(i -> id.equals(i.id())).findFirst().orElse(null);
        if (item == null) return unavailable(Status.NO_ENTRY);
        String current = display(item.current(), catalog);
        String expected = display(item.expected(), catalog);
        boolean manual = !plan.globalWarnings().isEmpty() || current.isEmpty() || expected.isEmpty()
                || !Token3Profiles.builtIn(item.expected().baseUrl())
                || item.drifts().contains(DriftKind.BINDING_ANOMALY)
                || item.drifts().contains(DriftKind.USER_DELETED_OR_MISSING_PROFILE);
        Status status;
        if (manual) {
            status = Status.MANUAL;
        } else if (item.keyStatus().targetMatch() != KeyMatch.MATCHES_LEGACY
                || item.keyStatus().currentMatch() == KeyMatch.DIFFERS_FROM_LEGACY) {
            status = Status.CHECK_KEY;
        } else if (item.recommendation() == Action.NO_OP) {
            status = Status.MATCH;
        } else if (item.canApply() && item.recommendation() == Action.FIX_PROFILE) {
            status = Status.READY;
        } else {
            status = Status.MANUAL;
        }
        return new ProfileRouteCheck(id, status == Status.READY ? plan.planDigest() : "", status, current, expected);
    }

    private static ProfileRouteCheck unavailable(Status status) {
        return new ProfileRouteCheck("", "", status, "", "");
    }

    // Allow only catalog defaults and the old built-in routes. Never echo a free-form URL.
    private static String display(RouteSnapshot route, ModelCatalog catalog) {
        String base = route.baseUrl();
        if (base.isBlank()) return "";
        var vendor = catalog.catalog().provider(route.provider());
        if (!Token3Profiles.builtIn(base) && !(vendor != null && base.equals(vendor.baseUrl()))
                && !"https://api.deepseek.com".equals(base)) return "";
        return route.protocol() + "  " + base;
    }

    /** The write path re-reads the snapshot and refuses a stale selection. No key or binding creation. */
    public ApplyStatus confirm(Path client, ModelCatalog catalog) {
        if (status != Status.READY) return ApplyStatus.REJECTED_STATE;
        return Token3ProfileReview.applyDigest(client, catalog, digest, Set.of(id), ApplyOptions.DEFAULT).status();
    }
}
