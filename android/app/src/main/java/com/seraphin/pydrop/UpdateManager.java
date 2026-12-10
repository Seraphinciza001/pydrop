package com.seraphin.pydrop;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mise à jour de PyDrop dans l'application (style Telegram / GitHub Releases) :
 *  - "dispo"          : nouvelle version trouvée sur GitHub Releases
 *  - "telechargement" : téléchargement de l'APK correspondant (édition + processeur) avec progression
 *  - "pret"           : APK téléchargé et vérifié -> bouton « Installer »
 *  - "erreur"         : échec du téléchargement -> « Réessayer »
 */
public final class UpdateManager {

    private static final String REPO = "Seraphinciza001/pydrop";
    private static final String API_URL = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String NOTIF_CHANNEL_ID = "pydrop_updates";
    private static final int NOTIF_ID = 4747;
    private static final long CHECK_INTERVAL_MS = 4L * 3600L * 1000L;

    public interface Listener {
        void onStateChanged(String stateJson);
    }

    private static volatile String state = "aucune";
    private static volatile int progress = 0;
    private static volatile String remoteVersion = "";
    private static volatile String downloadUrl = "";
    private static volatile String sizeMb = "";
    private static volatile long expectedSize = 0L;
    private static volatile boolean downloading = false;
    private static volatile boolean installAfterPermission = false;
    private static volatile long lastCheckMs = 0L;
    private static volatile String notifiedVersion = "";
    private static volatile Listener listener;

    private UpdateManager() {}

    public static void setListener(Listener l) {
        listener = l;
    }

    public static String stateJson() {
        try {
            return new JSONObject()
                    .put("etat", state)
                    .put("progres", progress)
                    .put("version", remoteVersion)
                    .put("current", BuildConfig.VERSION_NAME)
                    .put("taille_mo", sizeMb)
                    .toString();
        } catch (Exception e) {
            return "{\"etat\":\"aucune\",\"progres\":0}";
        }
    }

    private static void emit(String nextState, int nextProgress) {
        state = nextState;
        progress = nextProgress;
        Listener l = listener;
        if (l != null) {
            l.onStateChanged(stateJson());
        }
    }

    private static File updatesDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "updates");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static File apkFile(Context ctx, String version) {
        String safe = version.replaceAll("[^0-9A-Za-z._-]", "_");
        return new File(updatesDir(ctx), "pydrop-" + safe + ".apk");
    }

    private static List<Integer> parseVersion(String raw) {
        List<Integer> nums = new ArrayList<>();
        if (raw == null) return nums;
        Matcher m = Pattern.compile("\\d+").matcher(raw);
        while (m.find() && nums.size() < 4) {
            try {
                nums.add(Integer.parseInt(m.group()));
            } catch (NumberFormatException ignored) {}
        }
        return nums;
    }

    static int compareVersions(String a, String b) {
        List<Integer> va = parseVersion(a);
        List<Integer> vb = parseVersion(b);
        int len = Math.max(va.size(), vb.size());
        for (int i = 0; i < len; i++) {
            int na = i < va.size() ? va.get(i) : 0;
            int nb = i < vb.size() ? vb.get(i) : 0;
            if (na != nb) return Integer.compare(na, nb);
        }
        return 0;
    }

    private static boolean isArm64() {
        if (Build.SUPPORTED_ABIS != null) {
            for (String abi : Build.SUPPORTED_ABIS) {
                if ("arm64-v8a".equalsIgnoreCase(abi)) return true;
            }
        }
        return false;
    }

    private static JSONObject pickMatchingAsset(JSONArray assets) {
        if (assets == null || assets.length() == 0) return null;
        boolean complet = "complet".equalsIgnoreCase(BuildConfig.FLAVOR);
        boolean arm64 = isArm64();

        String[] wanted;
        if (complet) {
            wanted = arm64
                    ? new String[]{"pydrop-android-complet-notifications.apk"}
                    : new String[]{"pydrop-android-complet-ancien-telephone.apk", "pydrop-android-ancien-telephone.apk"};
        } else {
            wanted = arm64
                    ? new String[]{"pydrop-android.apk"}
                    : new String[]{"pydrop-android-ancien-telephone.apk"};
        }

        for (String target : wanted) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.optJSONObject(i);
                if (a == null) continue;
                String name = a.optString("name", "").toLowerCase(Locale.US);
                if (name.equals(target)) return a;
            }
        }
        return null;
    }

    private static HttpURLConnection openWithRedirects(String urlStr, int connectTimeout, int readTimeout, boolean jsonApi) throws Exception {
        String current = urlStr;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(connectTimeout);
            c.setReadTimeout(readTimeout);
            c.setRequestProperty("User-Agent", "PyDrop-Android/" + BuildConfig.VERSION_NAME);
            if (jsonApi) c.setRequestProperty("Accept", "application/vnd.github+json");
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) throw new Exception("Redirection invalide");
                current = new URL(new URL(current), loc).toString();
                jsonApi = false;
                continue;
            }
            return c;
        }
        throw new Exception("Trop de redirections");
    }

    /** Vérifie GitHub Releases en arrière-plan (au lancement ou à la demande). */
    public static void check(Context ctx, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (now - lastCheckMs) < CHECK_INTERVAL_MS && !"aucune".equals(state)) return;
        lastCheckMs = now;
        final Context app = ctx.getApplicationContext();

        new Thread(() -> {
            // Supprime les anciens APK déjà dépassés
            File[] files = updatesDir(app).listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.getName().endsWith(".apk")) continue;
                    String v = f.getName().replace("pydrop-", "").replace(".apk", "");
                    if (compareVersions(v, BuildConfig.VERSION_NAME) <= 0) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }

            HttpURLConnection c = null;
            try {
                c = openWithRedirects(API_URL, 8000, 12000, true);
                if (c.getResponseCode() != 200) return;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                JSONObject rel = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
                String tag = rel.optString("tag_name", "").trim();
                String ver = tag.replaceFirst("^[vV]", "");
                if (ver.isEmpty() || compareVersions(ver, BuildConfig.VERSION_NAME) <= 0) return;

                JSONObject asset = pickMatchingAsset(rel.optJSONArray("assets"));
                if (asset == null) return;
                String url = asset.optString("browser_download_url", "");
                if (url.isEmpty()) return;

                long size = asset.optLong("size", 0L);
                remoteVersion = ver;
                downloadUrl = url;
                expectedSize = size;
                sizeMb = size > 0
                        ? String.format(Locale.FRANCE, "%.1f", size / (1024.0 * 1024.0))
                        : "";

                if (downloading) return;
                File dest = apkFile(app, ver);
                boolean ready = isValidApk(app, dest, ver);
                emit(ready ? "pret" : "dispo", ready ? 100 : 0);

                if (!ver.equals(notifiedVersion)) {
                    notifiedVersion = ver;
                    postSystemNotification(app, ver, sizeMb);
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
        }, "pydrop-update-check").start();
    }

    private static boolean isValidApk(Context ctx, File f, String expectedVer) {
        if (!f.exists() || f.length() < 100_000) return false;
        if (expectedSize > 0 && f.length() != expectedSize) return false;
        try {
            PackageInfo info;
            if (Build.VERSION.SDK_INT >= 33) {
                info = ctx.getPackageManager().getPackageArchiveInfo(
                        f.getPath(), PackageManager.PackageInfoFlags.of(0));
            } else {
                //noinspection deprecation
                info = ctx.getPackageManager().getPackageArchiveInfo(f.getPath(), 0);
            }
            if (info == null) return false;
            if (!ctx.getPackageName().equals(info.packageName)) return false;
            return info.versionName == null || compareVersions(info.versionName, BuildConfig.VERSION_NAME) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** Télécharge l'APK en arrière-plan avec progression en direct. */
    public static void download(Context ctx) {
        if (downloading || downloadUrl.isEmpty() || remoteVersion.isEmpty()) return;
        final Context app = ctx.getApplicationContext();
        final String ver = remoteVersion;
        final String url = downloadUrl;
        File existing = apkFile(app, ver);
        if ("pret".equals(state) && isValidApk(app, existing, ver)) {
            emit("pret", 100);
            return;
        }
        downloading = true;
        emit("telechargement", 0);

        new Thread(() -> {
            File dest = apkFile(app, ver);
            File part = new File(dest.getPath() + ".part");
            HttpURLConnection c = null;
            try {
                c = openWithRedirects(url, 12000, 30000, false);
                if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
                long total = c.getContentLengthLong();
                if (total <= 0) total = expectedSize;
                long done = 0L;
                int lastPct = -1;
                try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[32 * 1024];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        out.write(buf, 0, n);
                        done += n;
                        int pct = total > 0 ? (int) Math.min(99, (done * 100L) / total) : 50;
                        if (pct != lastPct) {
                            lastPct = pct;
                            emit("telechargement", pct);
                        }
                    }
                }
                if (dest.exists()) //noinspection ResultOfMethodCallIgnored
                    dest.delete();
                if (!part.renameTo(dest)) throw new Exception("Renommage impossible");
                if (!isValidApk(app, dest, ver)) {
                    //noinspection ResultOfMethodCallIgnored
                    dest.delete();
                    throw new Exception("APK invalide");
                }
                emit("pret", 100);
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                emit("erreur", 0);
            } finally {
                if (c != null) c.disconnect();
                downloading = false;
            }
        }, "pydrop-update-dl").start();
    }

    /** Lance l'installateur système Android pour la nouvelle version. */
    public static void install(Context ctx) {
        if (remoteVersion.isEmpty()) return;
        File f = apkFile(ctx, remoteVersion);
        if (!isValidApk(ctx, f, remoteVersion)) {
            emit("dispo", 0);
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !ctx.getPackageManager().canRequestPackageInstalls()) {
            installAfterPermission = true;
            try {
                Intent perm = new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + ctx.getPackageName()))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(perm);
                return;
            } catch (Exception e) {
                installAfterPermission = false;
            }
        }
        try {
            Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", f);
            Intent i = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    /** Retour des réglages « Installer des applications inconnues ». */
    public static void resumeInstall(Context ctx) {
        if (!installAfterPermission) return;
        installAfterPermission = false;
        if (Build.VERSION.SDK_INT < 26 || ctx.getPackageManager().canRequestPackageInstalls()) {
            install(ctx);
        }
    }

    private static void postSystemNotification(Context ctx, String version, String mb) {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                return;
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                        NOTIF_CHANNEL_ID, "Mises à jour PyDrop", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("Avertit lorsqu'une nouvelle version de PyDrop est disponible");
                nm.createNotificationChannel(ch);
            }
            Intent open = new Intent(ctx, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int pFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getActivity(ctx, NOTIF_ID, open, pFlags);

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, NOTIF_CHANNEL_ID)
                    : new Notification.Builder(ctx);
            String body = "Version " + version + (mb.isEmpty() ? "" : " (" + mb + " Mo)")
                    + " — Touchez pour mettre à jour";
            b.setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle("Mise à jour PyDrop disponible")
                    .setContentText(body)
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            nm.notify(NOTIF_ID, b.build());
        } catch (Exception ignored) {
        }
    }
}
