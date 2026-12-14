package app.flip.emergency;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps MicroG RE (app.revanced.android.gms) and its Cloud Messaging (McsService) connection alive
 * on aggressive OEM ROMs (such as Xiaomi HyperOS) using Shizuku when running and authorized.
 *
 * Strictly scoped per-app ONLY (MicroG RE + patched Google Voice) — never disables global Doze,
 * cached-app freezing, or battery management for other apps on the device:
 *  1. Applies per-app OS exemptions (appops RUN_IN_BACKGROUND / RUN_ANY_IN_BACKGROUND / WAKE_LOCK /
 *     START_FOREGROUND, deviceidle Doze whitelist, and active standby bucket) to both MicroG RE and
 *     the patched Google Voice package, refreshed hourly.
 *  2. On Xiaomi/Redmi/POCO HyperOS devices, appends ONLY MicroG RE and patched Google Voice to
 *     HyperOS's per-app memory-freeze, network-priority, and low-latency whitelists (preserving
 *     any existing entries).
 *  3. Periodically wakes/nudges MicroG RE's McsService (CONNECT + HEARTBEAT, with TriggerReceiver
 *     RECONNECT fallback) so the Cloud Messaging push socket stays connected for incoming calls.
 */
public class MicroGKeepAlive extends ContentProvider {
    private static final String TAG = "MorpheMicroGKeepAlive";

    static final String ACTION_TICK = "app.flip.emergency.ACTION_MICROG_KEEPALIVE_TICK";
    private static final int ALARM_REQUEST_CODE = 9112;

    private static final String META_GMS_PACKAGE = "app.flip.keepalive.GMS_PACKAGE";
    private static final String META_INTERVAL_MINUTES = "app.flip.keepalive.INTERVAL_MINUTES";
    private static final String META_HYPEROS_WHITELIST = "app.flip.keepalive.HYPEROS_WHITELIST";

    private static final String DEFAULT_GMS_PACKAGE = "app.revanced.android.gms";
    private static final int DEFAULT_INTERVAL_MINUTES = 3;
    private static final long EXEMPTION_REFRESH_MS = 60L * 60L * 1000L;
    private static final long UNAVAILABLE_LOG_COOLDOWN_MS = 30L * 60L * 1000L;
    private static final long CMD_TIMEOUT_MS = 6_000L;

    private static volatile Context appContext;
    private static volatile boolean initialized;
    private static volatile long lastExemptionsAppliedMs;
    private static volatile long lastUnavailableLogMs;

    private static final AtomicBoolean TICK_IN_PROGRESS = new AtomicBoolean(false);

    @Override
    public boolean onCreate() {
        Context ctx = getContext();
        if (ctx != null) {
            init(ctx);
        }
        return true;
    }

    public static void init(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        appContext = app != null ? app : context;
        if (initialized) return;
        synchronized (MicroGKeepAlive.class) {
            if (initialized) return;
            initialized = true;
        }
        Log.w(TAG, "MicroG keep-alive initialized (per-app only, interval=" + getIntervalMinutes(appContext) + "m)");
        scheduleNextTick(appContext);
        ShizukuBridge.addOnAuthorizedListener(() -> runTick(appContext, true));
    }

    public static void scheduleNextTick(Context context) {
        if (context == null) return;
        Context ctx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;

            Intent intent = new Intent(ctx, MicroGKeepAliveReceiver.class);
            intent.setAction(ACTION_TICK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(ctx, ALARM_REQUEST_CODE, intent, flags);
            long triggerAt = SystemClock.elapsedRealtime() + getIntervalMinutes(ctx) * 60_000L;

            if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to schedule keep-alive alarm", t);
        }
    }

    public static void runTick(Context context, boolean forceExemptions) {
        if (context == null) return;
        Context ctx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (!TICK_IN_PROGRESS.compareAndSet(false, true)) {
            return;
        }
        try {
            if (!ShizukuBridge.isRunning(ctx) || !ShizukuBridge.isAuthorized(ctx)) {
                long now = SystemClock.elapsedRealtime();
                if (lastUnavailableLogMs == 0 || (now - lastUnavailableLogMs) >= UNAVAILABLE_LOG_COOLDOWN_MS) {
                    lastUnavailableLogMs = now;
                    Log.w(TAG, "Shizuku not running or not authorized; skipping MicroG keep-alive tick");
                }
                return;
            }

            String gmsPkg = sanitizePackage(getGmsPackage(ctx));
            String selfPkg = sanitizePackage(ctx.getPackageName());
            if (gmsPkg.isEmpty() || selfPkg.isEmpty()) return;

            long now = SystemClock.elapsedRealtime();
            if (forceExemptions || lastExemptionsAppliedMs == 0
                    || (now - lastExemptionsAppliedMs) >= EXEMPTION_REFRESH_MS) {
                applyPerAppExemptions(ctx, gmsPkg, selfPkg, isHyperOsWhitelistEnabled(ctx));
                lastExemptionsAppliedMs = now;
            }

            nudgeMicroGCloudMessaging(ctx, gmsPkg);
        } catch (Throwable t) {
            Log.e(TAG, "MicroG keep-alive tick failed", t);
        } finally {
            TICK_IN_PROGRESS.set(false);
        }
    }

    private static void applyPerAppExemptions(Context ctx, String gmsPkg, String selfPkg, boolean hyperOsWhitelist) {
        StringBuilder script = new StringBuilder();
        appendPkgExemptions(script, gmsPkg);
        appendPkgExemptions(script, selfPkg);

        if (hyperOsWhitelist && isXiaomiDevice()) {
            // Strictly per-app HyperOS whitelists — preserves any existing entries and never disables
            // battery management, freezer, or network throttling globally for other apps.
            script.append("add_wl() { ")
                    .append("cur=$(settings get system \"$1\" 2>/dev/null); ")
                    .append("[ \"$cur\" = \"null\" ] && cur=\"\"; ")
                    .append("for p in \"$2\" \"$3\"; do ")
                    .append("case \",$cur,\" in *,\"$p\",*) ;; *) cur=\"${cur:+$cur,}$p\" ;; esac; ")
                    .append("done; ")
                    .append("settings put system \"$1\" \"$cur\" 2>/dev/null; ")
                    .append("}; ")
                    .append("add_wl cloud_memory_freeze_whitelist ").append(gmsPkg).append(' ').append(selfPkg).append("; ")
                    .append("add_wl cloud_network_priority_whitelist ").append(gmsPkg).append(' ').append(selfPkg).append("; ")
                    .append("add_wl cloud_lowlatency_whitelist ").append(gmsPkg).append(' ').append(selfPkg).append("; ");
        }
        script.append("true");

        ShizukuBridge.ExecResult res = ShizukuBridge.exec(
                ctx,
                new String[]{"sh", "-c", script.toString()},
                CMD_TIMEOUT_MS);
        Log.w(TAG, "Applied per-app exemptions (gms=" + gmsPkg + ", self=" + selfPkg
                + ", hyperOsWhitelist=" + (hyperOsWhitelist && isXiaomiDevice())
                + ") exit=" + res.exitCode + (res.output.isEmpty() ? "" : " out=" + res.output));
    }

    private static void appendPkgExemptions(StringBuilder sb, String pkg) {
        sb.append("cmd appops set ").append(pkg).append(" RUN_IN_BACKGROUND allow 2>/dev/null; ");
        sb.append("cmd appops set ").append(pkg).append(" RUN_ANY_IN_BACKGROUND allow 2>/dev/null; ");
        sb.append("cmd appops set ").append(pkg).append(" WAKE_LOCK allow 2>/dev/null; ");
        sb.append("cmd appops set ").append(pkg).append(" START_FOREGROUND allow 2>/dev/null; ");
        sb.append("dumpsys deviceidle whitelist +").append(pkg).append(" >/dev/null 2>&1; ");
        sb.append("cmd deviceidle except-idle-whitelist +").append(pkg).append(" >/dev/null 2>&1; ");
        sb.append("am set-standby-bucket ").append(pkg).append(" active 2>/dev/null; ");
    }

    private static void nudgeMicroGCloudMessaging(Context ctx, String gmsPkg) {
        String mcsComponent = gmsPkg + "/org.microg.gms.gcm.McsService";
        String triggerComponent = gmsPkg + "/org.microg.gms.gcm.TriggerReceiver";
        String basePrefix = gmsPkg.endsWith(".android.gms")
                ? gmsPkg.substring(0, gmsPkg.length() - ".android.gms".length())
                : "app.revanced";
        String reconnectAction = basePrefix + ".gms.gcm.RECONNECT";
        String cmd = "out=$(am start-service -a org.microg.gms.gcm.mcs.CONNECT -n " + mcsComponent + " 2>&1); "
                + "rc=$?; "
                + "case \"$out\" in *[Ee]rror:*|*[Ee]xception*|*\"not allowed\"*) rc=1 ;; esac; "
                + "if [ $rc -ne 0 ]; then "
                + "  am broadcast -a " + reconnectAction + " -n " + triggerComponent + " 2>&1; "
                + "else "
                + "  am start-service -a org.microg.gms.gcm.mcs.HEARTBEAT -n " + mcsComponent + " 2>&1; "
                + "fi";

        ShizukuBridge.ExecResult res = ShizukuBridge.exec(
                ctx,
                new String[]{"sh", "-c", cmd},
                CMD_TIMEOUT_MS);
        Log.d(TAG, "MicroG MCS nudge exit=" + res.exitCode + " out=" + res.output);
    }

    private static boolean isXiaomiDevice() {
        String mfr = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase(Locale.US);
        String brand = Build.BRAND == null ? "" : Build.BRAND.toLowerCase(Locale.US);
        return mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco")
                || brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco");
    }

    private static String getGmsPackage(Context ctx) {
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(
                    ctx.getPackageName(), PackageManager.GET_META_DATA);
            if (ai != null && ai.metaData != null) {
                String pkg = ai.metaData.getString(META_GMS_PACKAGE);
                if (pkg != null && !pkg.trim().isEmpty()) {
                    return pkg.trim();
                }
            }
        } catch (Throwable ignored) {
        }
        return DEFAULT_GMS_PACKAGE;
    }

    private static int getIntervalMinutes(Context ctx) {
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(
                    ctx.getPackageName(), PackageManager.GET_META_DATA);
            if (ai != null && ai.metaData != null && ai.metaData.containsKey(META_INTERVAL_MINUTES)) {
                int val = ai.metaData.getInt(META_INTERVAL_MINUTES, DEFAULT_INTERVAL_MINUTES);
                return Math.max(1, Math.min(60, val));
            }
        } catch (Throwable ignored) {
        }
        return DEFAULT_INTERVAL_MINUTES;
    }

    private static boolean isHyperOsWhitelistEnabled(Context ctx) {
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(
                    ctx.getPackageName(), PackageManager.GET_META_DATA);
            if (ai != null && ai.metaData != null && ai.metaData.containsKey(META_HYPEROS_WHITELIST)) {
                return ai.metaData.getBoolean(META_HYPEROS_WHITELIST, true);
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    private static String sanitizePackage(String pkg) {
        if (pkg == null) return "";
        StringBuilder sb = new StringBuilder(pkg.length());
        for (int i = 0; i < pkg.length(); i++) {
            char c = pkg.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
