package io.cleanyourtv.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * The app updates itself, like the Play Store does, without being on it. The newest release of the project on GitHub
 * publishes a version.json (name, number, APK, SHA-256); on open and once a day the app reads it, and when it is newer than
 * what is installed it asks (OK = "Atualizar agora", or "Depois"). On OK it downloads the APK, checks the SHA-256 and hands
 * it to Android's installer (PackageInstaller). Android only accepts the new APK if it has the same signing key and a higher
 * versionCode: that check is Android's, not ours. Everything on screen is an AlertDialog, so the remote's arrows and OK work.
 * The download must be https and from the project's GitHub address (redirects included).
 */
final class Updater {
    private Updater() {}

    static final String REPO = "JorgeMasterAds/clean-your-tv-master";
    static final String MANIFEST_URL = "https://github.com/" + REPO + "/releases/latest/download/version.json";
    private static final String DOWNLOAD_BASE = "https://github.com/" + REPO + "/releases/download/";

    private static final Handler UI = new Handler(Looper.getMainLooper());

    private static boolean looked;          // this process already looked once since it opened
    private static boolean busy;            // a look or a download is running
    private static boolean dialogOpen;
    private static volatile boolean cancel;
    private static AlertDialog progressDialog;

    /** The only addresses the updater opens: https, and the project's own GitHub (the CDN GitHub redirects downloads to included). */
    static final UpdateCore.UrlPolicy POLICY = url -> {
        try {
            Uri u = Uri.parse(url);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
            if (!"https".equals(u.getScheme())) return false;
            if (host.equals("github.com")) return u.getPath() != null && u.getPath().startsWith("/" + REPO + "/");
            return host.endsWith(".githubusercontent.com");   // objects.githubusercontent.com and release-assets.githubusercontent.com
        } catch (RuntimeException e) {
            return false;
        }
    };

    // MARK: - Installed version

    static String installedName(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    @SuppressWarnings("deprecation")
    static int installedCode(Context c) {
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return p.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("update", Context.MODE_PRIVATE);
    }

    // MARK: - Automatic check (Home)

    /** Home came to the front: look when it is time (right after opening, then once a day) and show the notice if there is a new version. */
    static void onHomeResume(Activity a) {
        resumeAfterPermission(a);
        if (busy || dialogOpen) return;
        SharedPreferences p = sp(a);
        long now = System.currentTimeMillis();
        cleanIfInstalled(a, p);
        if (!UpdateCore.due(now, p.getLong("lastOk", 0), p.getLong("lastTry", 0), !looked)) {
            // No new look, but a version found earlier and postponed more than a day ago asks again.
            UpdateCore.Info known = known(p);
            if (known != null && UpdateCore.isNewer(known, installedName(a), installedCode(a))
                    && UpdateCore.shouldPrompt(known, p.getString("laterName", ""), p.getLong("laterAt", 0), now)) {
                offer(a, known);
            }
            looked = true;
            return;
        }
        looked = true;
        check(a, false);
    }

    /** Settings > "Atualização do app": look now and say what was found. */
    static void checkNow(Activity a) {
        if (busy) {
            Toast.makeText(a, Ui.tr("Já está procurando…", "Already checking…"), Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(a, Ui.tr("Procurando atualização…", "Looking for an update…"), Toast.LENGTH_SHORT).show();
        check(a, true);
    }

    /** One line for the Settings row. */
    static String statusLine(Context c) {
        SharedPreferences p = sp(c);
        UpdateCore.Info known = known(p);
        String now = Ui.tr("versão ", "version ") + installedName(c);
        if (known != null && UpdateCore.isNewer(known, installedName(c), installedCode(c))) {
            return Ui.tr("Nova: ", "New: ") + known.versionName + "  (" + now + ")";
        }
        return now + (p.getLong("lastOk", 0) > 0 ? Ui.tr(" · em dia", " · up to date") : "");
    }

    /** The version found is the one installed (or older): the downloaded APK is no longer needed. */
    private static void cleanIfInstalled(Context c, SharedPreferences p) {
        UpdateCore.Info known = known(p);
        if (known == null || !UpdateCore.isNewer(known, installedName(c), installedCode(c))) clean(new File(c.getCacheDir(), "update"), null);
    }

    private static UpdateCore.Info known(SharedPreferences p) {
        String name = p.getString("foundName", "");
        if (name.isEmpty()) return null;
        UpdateCore.Info i = new UpdateCore.Info();
        i.versionName = name;
        i.versionCode = p.getInt("foundCode", 0);
        i.apk = p.getString("foundApk", "");
        i.sha256 = p.getString("foundSha", "");
        i.size = p.getLong("foundSize", 0);
        i.notes = p.getString("foundNotes", "");
        return i.apk.isEmpty() || i.sha256.isEmpty() ? null : i;
    }

    private static void check(final Activity a, final boolean userAsked) {
        busy = true;
        final Context app = a.getApplicationContext();
        new Thread(() -> {
            SharedPreferences p = sp(app);
            long now = System.currentTimeMillis();
            p.edit().putLong("lastTry", now).apply();
            UpdateCore.Info info = null;
            String error = null;
            try {
                info = UpdateCore.parseManifest(UpdateCore.fetchText(MANIFEST_URL, POLICY));
            } catch (IOException e) {
                error = String.valueOf(e.getMessage());
                AppLog.w("update: no look: " + error);
            }
            final UpdateCore.Info found = info;
            final String failed = error;
            if (found != null) {
                p.edit().putLong("lastOk", now).putLong("lastTry", 0)
                        .putString("foundName", found.versionName).putInt("foundCode", found.versionCode)
                        .putString("foundApk", found.apk).putString("foundSha", found.sha256)
                        .putLong("foundSize", found.size).putString("foundNotes", found.notes).apply();
            }
            UI.post(() -> {
                busy = false;
                if (a.isFinishing() || a.isDestroyed()) return;
                if (found == null) {
                    if (userAsked) Toast.makeText(a, Ui.tr("Não consegui procurar agora. Veja a internet da TV e tente de novo.",
                            "Couldn't check right now. Check the TV's internet and try again."), Toast.LENGTH_LONG).show();
                    return;
                }
                boolean newer = UpdateCore.isNewer(found, installedName(a), installedCode(a));
                if (!newer) {
                    if (userAsked) Toast.makeText(a, Ui.tr("O app já está na versão mais nova (", "The app is on the newest version (")
                            + installedName(a) + ").", Toast.LENGTH_LONG).show();
                    return;
                }
                SharedPreferences q = sp(a);
                if (userAsked || UpdateCore.shouldPrompt(found, q.getString("laterName", ""), q.getLong("laterAt", 0), System.currentTimeMillis())) {
                    offer(a, found);
                }
            });
        }, "update-check").start();
    }

    // MARK: - The notice

    /** "Nova versão": Atualizar agora / Depois. */
    private static void offer(final Activity a, final UpdateCore.Info info) {
        if (dialogOpen || a.isFinishing() || a.isDestroyed()) return;
        dialogOpen = true;
        String notes = info.notes.isEmpty() ? "" : "\n\n" + info.notes;
        AlertDialog d = new RedAlert(a)
                .setTitle(Ui.tr("Nova versão disponível", "New version available"))
                .setMessage(Ui.tr("Clean Your TV Master " + info.versionName + " (a sua é a " + installedName(a) + ").",
                        "Clean Your TV Master " + info.versionName + " (yours is " + installedName(a) + ").") + notes)
                .setPositiveButton(Ui.tr("Atualizar agora", "Update now"), (x, w) -> start(a, info))
                .setNegativeButton(Ui.tr("Depois", "Later"), (x, w) ->
                        sp(a).edit().putString("laterName", info.versionName).putLong("laterAt", System.currentTimeMillis()).apply())
                .setOnDismissListener(x -> dialogOpen = false)
                .create();
        d.show();
        d.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus();
    }

    // MARK: - Permission, download, install

    /** OK on "Atualizar agora": the install permission first, then the download. */
    private static void start(final Activity a, final UpdateCore.Info info) {
        if (!a.getPackageManager().canRequestPackageInstalls()) {
            sp(a).edit().putBoolean("waitingPermission", true).apply();
            askPermission(a);
            return;
        }
        sp(a).edit().putBoolean("waitingPermission", false).apply();
        download(a, info);
    }

    private static void askPermission(final Activity a) {
        dialogOpen = true;
        new RedAlert(a)
                .setTitle(Ui.tr("Falta uma permissão (só desta vez)", "One permission is missing (just this once)"))
                .setMessage(Ui.tr(
                        "O Android não deixa um app instalar atualizações sem você permitir.\n\n"
                                + "1. Escolha \"Abrir configuração\".\n"
                                + "2. Na tela que abrir, ache \"Clean Your TV Master\" e ligue \"Permitir desta fonte\".\n"
                                + "3. Aperte Voltar no controle. A atualização continua sozinha.\n\n"
                                + "Se a tela não abrir: Configurações > Apps > Acesso especial > Instalar apps desconhecidos.",
                        "Android doesn't let an app install updates until you allow it.\n\n"
                                + "1. Choose \"Open settings\".\n"
                                + "2. On the screen that opens, find \"Clean Your TV Master\" and turn on \"Allow from this source\".\n"
                                + "3. Press Back on the remote. The update goes on by itself.\n\n"
                                + "If the screen doesn't open: Settings > Apps > Special access > Install unknown apps."))
                .setPositiveButton(Ui.tr("Abrir configuração", "Open settings"), (x, w) -> openPermissionScreen(a))
                .setNegativeButton(Ui.tr("Cancelar", "Cancel"), (x, w) -> sp(a).edit().putBoolean("waitingPermission", false).apply())
                .setOnDismissListener(x -> dialogOpen = false)
                .show();
    }

    private static void openPermissionScreen(Activity a) {
        Intent[] tries = {
                new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName())),
                new Intent(Settings.ACTION_SECURITY_SETTINGS),
                new Intent(Settings.ACTION_SETTINGS)};
        for (Intent i : tries) {
            try {
                if (i.resolveActivity(a.getPackageManager()) == null) continue;
                a.startActivity(i);
                return;
            } catch (RuntimeException ignored) {
            }
        }
        Toast.makeText(a, Ui.tr("Abra Configurações > Apps > Acesso especial > Instalar apps desconhecidos.",
                "Open Settings > Apps > Special access > Install unknown apps."), Toast.LENGTH_LONG).show();
    }

    /** Back from the permission screen: if it was allowed, the update goes on with the version found. */
    private static void resumeAfterPermission(Activity a) {
        SharedPreferences p = sp(a);
        if (!p.getBoolean("waitingPermission", false) || busy || dialogOpen) return;
        if (!a.getPackageManager().canRequestPackageInstalls()) return;
        p.edit().putBoolean("waitingPermission", false).apply();
        UpdateCore.Info info = known(p);
        if (info != null && UpdateCore.isNewer(info, installedName(a), installedCode(a))) download(a, info);
    }

    /** Called by SettingsActivity.onResume too (the permission screen is reached from either). */
    static void onSettingsResume(Activity a) {
        resumeAfterPermission(a);
    }

    private static void download(final Activity a, final UpdateCore.Info info) {
        final String url = DOWNLOAD_BASE + "v" + info.versionName + "/" + info.apk;
        if (!POLICY.allows(url)) {
            fail(a, Ui.tr("Endereço da atualização não permitido.", "Update address not allowed."));
            return;
        }
        busy = true;
        cancel = false;
        dialogOpen = true;
        progressDialog = new RedAlert(a)
                .setTitle(Ui.tr("Baixando a atualização", "Downloading the update"))
                .setMessage(Ui.tr("Versão ", "Version ") + info.versionName + "…")
                .setCancelable(false)
                .setNegativeButton(Ui.tr("Cancelar", "Cancel"), (x, w) -> cancel = true)
                .setOnDismissListener(x -> dialogOpen = false)
                .create();
        progressDialog.show();
        final Context app = a.getApplicationContext();
        new Thread(() -> {
            File dir = new File(app.getCacheDir(), "update");
            File apk = new File(dir, info.apk);
            String problem = null;
            try {
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot make " + dir);
                clean(dir, null);
                final long[] last = {0};
                String hash = UpdateCore.download(url, apk, info.size, (done, total) -> {
                    long t = System.currentTimeMillis();
                    if (t - last[0] > 400 || done == total) {
                        last[0] = t;
                        final int pct = total > 0 ? (int) (done * 100 / total) : -1;
                        UI.post(() -> {
                            if (progressDialog != null && progressDialog.isShowing()) {
                                progressDialog.setMessage(Ui.tr("Versão ", "Version ") + info.versionName
                                        + (pct >= 0 ? "  ·  " + pct + "%" : "…"));
                            }
                        });
                    }
                    return !cancel;
                }, POLICY);
                if (!UpdateCore.sameHash(hash, info.sha256)) {
                    apk.delete();
                    problem = Ui.tr("O arquivo baixado não bate com o SHA-256 publicado. Não instalei. Tente de novo mais tarde.",
                            "The downloaded file doesn't match the published SHA-256. Not installed. Try again later.");
                }
            } catch (IOException e) {
                apk.delete();
                problem = cancel ? "" : Ui.tr("Não deu para baixar: ", "Couldn't download: ") + e.getMessage();
            }
            final String error = problem;
            UI.post(() -> {
                busy = false;
                if (progressDialog != null) {
                    progressDialog.dismiss();
                    progressDialog = null;
                }
                if (error == null) install(a, apk, info);
                else if (!error.isEmpty()) fail(a, error);
            });
        }, "update-download").start();
    }

    private static void install(Activity a, File apk, UpdateCore.Info info) {
        try {
            PackageInstaller pi = a.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(a.getPackageName());   // only an APK of this very app
            params.setSize(apk.length());
            int id = pi.createSession(params);
            try (PackageInstaller.Session s = pi.openSession(id)) {
                try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("update.apk", 0, apk.length())) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    s.fsync(out);
                }
                Intent result = new Intent(a, UpdateReceiver.class).setAction(UpdateReceiver.ACTION);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (android.os.Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                s.commit(PendingIntent.getBroadcast(a, id, result, flags).getIntentSender());
            }
            Toast.makeText(a, Ui.tr("Instalando… confirme na tela do Android.", "Installing… confirm on Android's screen."), Toast.LENGTH_LONG).show();
        } catch (IOException | RuntimeException e) {
            fail(a, Ui.tr("O Android não aceitou a instalação: ", "Android refused the install: ") + e.getMessage());
        }
    }

    private static void fail(Activity a, String message) {
        if (a.isFinishing() || a.isDestroyed()) return;
        dialogOpen = true;
        new RedAlert(a)
                .setTitle(Ui.tr("Não atualizou", "Update failed"))
                .setMessage(message)
                .setPositiveButton("OK", null)
                .setOnDismissListener(x -> dialogOpen = false)
                .show();
    }

    /** Old downloads out of the cache (keep = the one still needed, or null for none). */
    private static void clean(File dir, File keep) {
        File[] old = dir.listFiles();
        if (old == null) return;
        for (File f : old) if (!f.equals(keep)) f.delete();
    }
}
