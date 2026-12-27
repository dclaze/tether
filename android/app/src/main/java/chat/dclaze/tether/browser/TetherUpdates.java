package chat.dclaze.tether.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class TetherUpdates {
    private static final String REPOSITORY = "https://github.com/dclaze/tether/releases/download/";
    private static final String RELEASES = "https://api.github.com/repos/dclaze/tether/releases?per_page=100";
    private static final String ASSET = "tether-browser-preview.apk";
    private static final Pattern TAG = Pattern.compile("android-preview-([0-9]{8})-([1-9][0-9]{0,8})");
    private static final long APK_LIMIT = 50L * 1024 * 1024;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean CHECKING = new AtomicBoolean();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private TetherUpdates() {}

    public static void check(Activity activity) {
        check(activity, false);
    }

    static boolean due(long now, long lastCheck, long lastAttempt) {
        return (now < lastCheck || now - lastCheck >= 15 * 60_000L)
            && (now < lastAttempt || now - lastAttempt >= 5 * 60_000L);
    }

    public static void checkQuietly(Activity activity) {
        long lastCheck = activity.getPreferences(Context.MODE_PRIVATE).getLong("tetherUpdateLastCheck", 0);
        if (!due(System.currentTimeMillis(), lastCheck,
                activity.getPreferences(Context.MODE_PRIVATE).getLong("tetherUpdateAttempt", 0))) return;
        check(activity, true);
    }

    private static void check(Activity activity, boolean quiet) {
        if (AgentSelfUpdate.inProgress(activity) || !CHECKING.compareAndSet(false, true)) return;
        if (quiet) activity.getPreferences(Context.MODE_PRIVATE).edit().putLong("tetherUpdateAttempt", System.currentTimeMillis()).apply();
        WORKER.execute(() -> {
            File apk = null;
            try {
                Release release = selectRelease(new JSONArray(new String(read(RELEASES, 2 * 1024 * 1024, true), java.nio.charset.StandardCharsets.UTF_8)));
                if (release == null) throw new IllegalStateException("No Android preview release found.");
                PackageInfo installed = installedPackage(activity);
                android.content.SharedPreferences prefs = activity.getPreferences(Context.MODE_PRIVATE);
                long sincePrompt = System.currentTimeMillis() - prefs.getLong("updatePromptTime", 0);
                if (quiet && release.tag.equals(prefs.getString("updatePromptTag", ""))
                        && sincePrompt >= 0 && sincePrompt < 86_400_000L) {
                    prefs.edit().putLong("tetherUpdateLastCheck", System.currentTimeMillis()).apply();
                    return;
                }
                if (quiet && release.tag.equals(activity.getPreferences(Context.MODE_PRIVATE).getString("tetherUpdateCheckedTag", ""))
                        && versionCode(installed) == activity.getPreferences(Context.MODE_PRIVATE).getLong("tetherUpdateCheckedVersion", -1)) {
                    activity.getPreferences(Context.MODE_PRIVATE).edit().putLong("tetherUpdateLastCheck", System.currentTimeMillis()).apply();
                    return;
                }
                File directory = new File(activity.getCacheDir(), "verified-updates");
                if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("Cannot create update cache.");
                apk = new File(directory, UUID.randomUUID().toString() + ".apk");
                PackageInfo candidate;
                JoltOverlayControl.setUpdating(activity, true);
                try {
                    download(release.url, apk);
                    candidate = validateApk(activity, apk);
                } finally {
                    JoltOverlayControl.setUpdating(activity, false);
                }
                activity.getPreferences(Context.MODE_PRIVATE).edit().putLong("tetherUpdateLastCheck", System.currentTimeMillis())
                    .putString("tetherUpdateCheckedTag", release.tag).putLong("tetherUpdateCheckedVersion", versionCode(installed)).apply();
                if (versionCode(candidate) <= versionCode(installed)) {
                    apk.delete();
                    apk = null;
                    if (!quiet) showMessage(activity, "You're up to date", "No newer compatible preview is available.");
                } else {
                    JoltOverlayControl.showPrompt(activity, JoltPrompt.UPDATE_READY);
                    activity.getPreferences(Context.MODE_PRIVATE).edit().remove("tetherUpdateCheckedTag").apply();
                    File verified = apk;
                    apk = null;
                    MAIN.post(() -> {
                        if (activity.isFinishing() || activity.isDestroyed() || (quiet && !activity.hasWindowFocus())) {
                            verified.delete();
                            prefs.edit().remove("tetherUpdateLastCheck").apply();
                            return;
                        }
                        prefs.edit().putString("updatePromptTag", release.tag)
                            .putLong("updatePromptTime", System.currentTimeMillis()).apply();
                        new AlertDialog.Builder(activity)
                            .setTitle("Update available")
                            .setMessage("Install Tether preview " + versionCode(candidate) + "?")
                            .setNegativeButton("Later", (dialog, which) -> verified.delete())
                            .setOnCancelListener(dialog -> verified.delete())
                            .setPositiveButton("Update", (dialog, which) -> openInstaller(activity, verified))
                            .show();
                    });
                }
            } catch (Exception error) {
                if (apk != null) apk.delete();
                if (!quiet) showMessage(activity, "Update check unavailable", "Couldn't verify the update. Please try again later.");
            } finally {
                CHECKING.set(false);
            }
        });
    }

    static boolean checkInProgress() { return CHECKING.get(); }

    /** Start one verified release check using the same source and signing rules as manual updates. */
    static boolean requestAgentUpdate(Context context, java.util.function.BooleanSupplier authorized) {
        return requestAgentUpdate(context, authorized, null);
    }

    static boolean requestAgentUpdate(Context context, java.util.function.BooleanSupplier authorized, UpdateContinuation resume) {
        Context app = context.getApplicationContext();
        if (!AgentSelfUpdate.enabled(app) || AgentSelfUpdate.inProgress(app)
            || !CHECKING.compareAndSet(false, true)) return false;
        if (!app.getPackageManager().canRequestPackageInstalls()) {
            AgentSelfUpdate.permissionRequired(app);
            CHECKING.set(false);
            return false;
        }
        AgentSelfUpdate.record(app, "checking", -1, -1);
        WORKER.execute(() -> {
            File apk = null;
            try {
                Release release = selectRelease(new JSONArray(new String(read(RELEASES, 2 * 1024 * 1024, true),
                    java.nio.charset.StandardCharsets.UTF_8)));
                if (release == null) throw new IllegalStateException("No Android preview release found.");
                File directory = new File(app.getCacheDir(), "verified-updates");
                if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("Cannot create update cache.");
                apk = new File(directory, UUID.randomUUID().toString() + ".apk");
                JoltOverlayControl.setUpdating(app, true);
                try {
                    download(release.url, apk);
                    PackageInfo candidate = validateApk(app, apk);
                    long version = versionCode(candidate);
                    if (version <= versionCode(installedPackage(app))) {
                        AgentSelfUpdate.record(app, "up_to_date", -1, -1);
                    } else {
                        AgentSelfUpdate.install(app, apk, version, authorized, resume);
                    }
                } finally {
                    JoltOverlayControl.setUpdating(app, false);
                }
            } catch (Exception failure) {
                AgentSelfUpdate.record(app, "failed", -1, -1);
            } finally {
                if (apk != null) apk.delete();
                CHECKING.set(false);
            }
        });
        return true;
    }

    private static void openInstaller(Activity activity, File apk) {
        try {
            if (versionCode(validateApk(activity, apk)) <= versionCode(installedPackage(activity)))
                throw new IllegalStateException("Update is no longer newer");
            Uri uri = new Uri.Builder().scheme("content").authority(activity.getPackageName() + ".updates")
                .appendPath(apk.getName()).build();
            Intent intent = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(intent);
        } catch (Exception error) {
            apk.delete();
            showMessage(activity, "Update unavailable", "Couldn't open Android's installer.");
        }
    }

    private static void showMessage(Activity activity, String title, String message) {
        MAIN.post(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed())
                new AlertDialog.Builder(activity).setTitle(title).setMessage(message).setPositiveButton("OK", null).show();
        });
    }

    static final class Release {
        final String tag;
        final String url;
        Release(String tag, String url) { this.tag = tag; this.url = url; }
    }

    static Release selectRelease(JSONArray releases) throws Exception {
        Release selected = null;
        BigInteger selectedDate = BigInteger.ZERO;
        BigInteger selectedNumber = BigInteger.ZERO;
        for (int index = 0; index < releases.length(); index++) {
            JSONObject release = releases.getJSONObject(index);
            String tag = release.optString("tag_name");
            Matcher matcher = TAG.matcher(tag);
            if (!matcher.matches() || release.optBoolean("draft", true) || !release.optBoolean("prerelease", false)) continue;
            BigInteger date = new BigInteger(matcher.group(1));
            BigInteger number = new BigInteger(matcher.group(2));
            if (date.compareTo(selectedDate) < 0 || (date.equals(selectedDate) && number.compareTo(selectedNumber) <= 0)) continue;
            JSONArray assets = release.optJSONArray("assets");
            if (assets == null) continue;
            String expected = REPOSITORY + tag + "/" + ASSET;
            for (int assetIndex = 0; assetIndex < assets.length(); assetIndex++) {
                JSONObject asset = assets.getJSONObject(assetIndex);
                if (ASSET.equals(asset.optString("name")) && expected.equals(asset.optString("browser_download_url"))) {
                    selected = new Release(tag, expected);
                    selectedDate = date;
                    selectedNumber = number;
                    break;
                }
            }
        }
        return selected;
    }

    static boolean allowedUrl(String value, boolean metadata) {
        try {
            URL url = new URL(value);
            if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null || (url.getPort() != -1 && url.getPort() != 443)) return false;
            String host = url.getHost();
            if (metadata) return RELEASES.equals(value);
            return "github.com".equals(host) || "release-assets.githubusercontent.com".equals(host) || "objects.githubusercontent.com".equals(host);
        } catch (Exception error) { return false; }
    }

    private static HttpURLConnection open(String value, boolean metadata) throws Exception {
        for (int redirects = 0; redirects <= 4; redirects++) {
            if (!allowedUrl(value, metadata)) throw new SecurityException("Untrusted update URL");
            HttpURLConnection connection = (HttpURLConnection) new URL(value).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(20000);
            connection.setRequestProperty("Accept", metadata ? "application/vnd.github+json" : "application/octet-stream");
            int status = connection.getResponseCode();
            if (status == 200) return connection;
            String location = connection.getHeaderField("Location");
            connection.disconnect();
            if (metadata || status < 300 || status >= 400 || location == null) throw new IllegalStateException("Update source unavailable");
            value = new URL(new URL(value), location).toString();
        }
        throw new IllegalStateException("Too many redirects");
    }

    private static byte[] read(String url, int limit, boolean metadata) throws Exception {
        HttpURLConnection connection = open(url, metadata);
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            copy(input, output, limit);
            return output.toByteArray();
        } finally { connection.disconnect(); }
    }

    private static void download(String url, File file) throws Exception {
        HttpURLConnection connection = open(url, false);
        try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(file)) {
            copy(input, output, APK_LIMIT);
        } finally { connection.disconnect(); }
    }

    private static void copy(InputStream input, java.io.OutputStream output, long limit) throws Exception {
        byte[] buffer = new byte[16384];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > limit) throw new IllegalStateException("Update exceeds size limit");
            output.write(buffer, 0, count);
        }
    }

    static PackageInfo installedPackage(Context activity) throws Exception {
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        return activity.getPackageManager().getPackageInfo(activity.getPackageName(), flags);
    }

    static long versionCode(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }

    private static Set<Signature> signers(PackageInfo info) {
        Signature[] signatures = Build.VERSION.SDK_INT >= 28 && info.signingInfo != null
            ? info.signingInfo.getApkContentsSigners() : info.signatures;
        return signatures == null ? new HashSet<>() : new HashSet<>(Arrays.asList(signatures));
    }

    static PackageInfo validateApk(Context activity, File file) throws Exception {
        PackageManager manager = activity.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo candidate = manager.getPackageArchiveInfo(file.getAbsolutePath(), flags);
        PackageInfo installed = installedPackage(activity);
        if (candidate == null || candidate.applicationInfo == null || !activity.getPackageName().equals(candidate.packageName)
            || candidate.applicationInfo.minSdkVersion > Build.VERSION.SDK_INT || signers(candidate).isEmpty()
            || !signers(candidate).equals(signers(installed))) throw new SecurityException("Incompatible update");
        boolean hasNative = false;
        boolean supportedNative = false;
        try (ZipFile zip = new ZipFile(file)) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.startsWith("lib/") && name.endsWith(".so")) {
                    hasNative = true;
                    for (String abi : Build.SUPPORTED_ABIS) if (name.startsWith("lib/" + abi + "/")) supportedNative = true;
                }
            }
        }
        if (hasNative && !supportedNative) throw new SecurityException("Unsupported update architecture");
        return candidate;
    }
}
