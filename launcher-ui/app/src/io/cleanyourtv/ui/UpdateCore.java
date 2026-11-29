package io.cleanyourtv.ui;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The part of the app's self-update that has no Android in it (so it runs, and is tested, on a plain JVM): comparing
 * versions, reading version.json, deciding when to look, downloading and checking the SHA-256. Updater.java adds the
 * screens, the install permission and the system installer on top.
 */
final class UpdateCore {
    private UpdateCore() {}

    static final long HOUR = 3_600_000L, DAY = 24 * HOUR, RETRY_AFTER_FAILURE = 15 * 60_000L;

    /** What version.json (published beside every release) says about the newest version. */
    static final class Info {
        String versionName = "";
        int versionCode;
        String apk = "";
        String sha256 = "";
        long size;
        String notes = "";
    }

    /** Which URLs the downloader may open (Updater only allows https on the project's own GitHub address). */
    interface UrlPolicy {
        boolean allows(String url);
    }

    interface Progress {
        /** @return false to stop the download. */
        boolean onBytes(long done, long total);
    }

    // MARK: - Versions

    private static final Pattern NUMBERS = Pattern.compile("\\d+");

    /**
     * Compares two version names ("2.6.7", "v2.7", "2.7.0-beta"): the numbers one by one, a missing one counts as 0
     * ("2.7" equals "2.7.0"), and a pre-release suffix is older than the same number without it.
     * @return negative when a is older than b, 0 when equal, positive when a is newer.
     */
    static int compareVersions(String a, String b) {
        String[] x = split(a), y = split(b);
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            long p = i < x.length ? number(x[i]) : 0, q = i < y.length ? number(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        boolean preA = isPre(a), preB = isPre(b);
        if (preA != preB) return preA ? -1 : 1;
        return 0;
    }

    private static String[] split(String v) {
        String core = core(v);
        return core.isEmpty() ? new String[0] : core.split("\\.");
    }

    /** "v2.6.7-beta+3" -> "2.6.7": the dotted numbers, without the "v" or what follows a "-" or "+". */
    private static String core(String v) {
        String s = v == null ? "" : v.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        int cut = s.length();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '-' || c == '+' || c == ' ') { cut = i; break; }
        }
        return s.substring(0, cut);
    }

    private static boolean isPre(String v) {
        String s = v == null ? "" : v.trim();
        int dash = s.indexOf('-');
        return dash >= 0 && dash < s.length() - 1;
    }

    private static long number(String part) {
        Matcher m = NUMBERS.matcher(part);
        if (!m.find()) return 0;
        try {
            return Long.parseLong(m.group());
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    /** The published version is newer than the one installed. Android only installs a higher versionCode, so that one rules when given. */
    static boolean isNewer(Info info, String installedName, int installedCode) {
        if (info == null || info.versionName.isEmpty()) return false;
        if (info.versionCode > 0 && installedCode > 0) return info.versionCode > installedCode;
        return compareVersions(info.versionName, installedName) > 0;
    }

    // MARK: - When to look

    /**
     * Whether it is time to ask GitHub. Right after the app opens: if the last good look was an hour ago or more; while
     * it stays open: once a day. After a failed try (no network yet when the TV just turned on) wait 15 minutes.
     */
    static boolean due(long now, long lastOk, long lastTry, boolean justOpened) {
        if (lastTry > 0 && now >= lastTry && now - lastTry < RETRY_AFTER_FAILURE) return false;
        if (lastOk <= 0 || lastOk > now) return true;   // never looked, or the clock went back
        return now - lastOk >= (justOpened ? HOUR : DAY);
    }

    /** "Depois" hides the notice for that version for a day. */
    static boolean shouldPrompt(Info info, String laterName, long laterAt, long now) {
        if (info == null) return false;
        if (!info.versionName.equals(laterName) || laterAt <= 0 || laterAt > now) return true;
        return now - laterAt >= DAY;
    }

    // MARK: - version.json

    /**
     * Reads the flat file that publicar-versao writes: {"versionName":"2.7.0","versionCode":18,"apk":"…","sha256":"…","size":123,"notes":"…"}.
     * @throws IOException when it is not that, or the version, the APK name or the hash are missing or malformed.
     */
    static Info parseManifest(String json) throws IOException {
        if (json == null || !json.trim().startsWith("{")) throw new IOException("version.json is not a JSON object");
        Info i = new Info();
        i.versionName = string(json, "versionName");
        i.versionCode = (int) Math.min(Integer.MAX_VALUE, numberOf(json, "versionCode"));
        i.apk = string(json, "apk");
        i.sha256 = string(json, "sha256").toLowerCase(Locale.ROOT);
        i.size = numberOf(json, "size");
        i.notes = string(json, "notes");
        if (core(i.versionName).isEmpty()) throw new IOException("version.json: no versionName");
        if (!i.apk.matches("[A-Za-z0-9._-]+\\.apk")) throw new IOException("version.json: bad apk name");
        if (!i.sha256.matches("[0-9a-f]{64}")) throw new IOException("version.json: bad sha256");
        return i;
    }

    private static String string(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? unescape(m.group(1)) : "";
    }

    private static long numberOf(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(\\d+)").matcher(json);
        if (!m.find()) return 0;
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String unescape(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) { b.append(c); continue; }
            char n = s.charAt(++i);
            switch (n) {
                case 'n': b.append('\n'); break;
                case 't': b.append('\t'); break;
                case 'r': break;
                case 'u':
                    if (i + 4 < s.length()) {
                        try {
                            b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                            i += 4;
                            break;
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    b.append('u');
                    break;
                default: b.append(n);
            }
        }
        return b.toString();
    }

    // MARK: - Network

    private static final int MAX_REDIRECTS = 6;

    /** Reads a small text (version.json) following redirects; every address, redirects included, must pass the policy. */
    static String fetchText(String url, UrlPolicy policy) throws IOException {
        HttpURLConnection c = open(url, policy);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > 256 * 1024) throw new IOException("answer too big");
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    /**
     * Downloads to dest (written to dest.part first and renamed when whole) and returns the file's SHA-256.
     * @param expectedSize 0 when unknown; a different length is an error.
     */
    static String download(String url, File dest, long expectedSize, Progress progress, UrlPolicy policy) throws IOException {
        File part = new File(dest.getPath() + ".part");
        HttpURLConnection c = open(url, policy);
        String hash;
        long done = 0;
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part)) {
            long total = c.getContentLengthLong() > 0 ? c.getContentLengthLong() : expectedSize;
            MessageDigest md = sha256Digest();
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                md.update(buf, 0, n);
                done += n;
                if (progress != null && !progress.onBytes(done, total)) throw new IOException("cancelled");
            }
            out.flush();
            hash = hex(md.digest());
        } catch (IOException | RuntimeException e) {
            part.delete();
            throw e;
        } finally {
            c.disconnect();
        }
        // The streams are closed here (Windows cannot rename an open file).
        if ((expectedSize > 0 && done != expectedSize) || done == 0) {
            part.delete();
            throw new IOException(done == 0 ? "empty download" : "size " + done + " instead of " + expectedSize);
        }
        if (dest.exists() && !dest.delete()) {
            part.delete();
            throw new IOException("cannot replace " + dest);
        }
        if (!part.renameTo(dest)) {
            part.delete();
            throw new IOException("cannot rename " + part);
        }
        return hash;
    }

    private static HttpURLConnection open(String start, UrlPolicy policy) throws IOException {
        String url = start;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (policy != null && !policy.allows(url)) throw new IOException("address not allowed: " + url);
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);   // followed by hand, so each hop passes the policy
            c.setConnectTimeout(15_000);
            c.setReadTimeout(30_000);
            c.setRequestProperty("User-Agent", "CleanYourTV-Master-Updater");
            c.setRequestProperty("Accept", "*/*");
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String to = c.getHeaderField("Location");
                c.disconnect();
                if (to == null || to.isEmpty()) throw new IOException("redirect without address");
                url = new URL(new URL(url), to).toString();
                continue;
            }
            if (code != 200) {
                c.disconnect();
                throw new IOException("HTTP " + code);
            }
            return c;
        }
        throw new IOException("too many redirects");
    }

    // MARK: - SHA-256

    static String sha256(File f) throws IOException {
        MessageDigest md = sha256Digest();
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return hex(md.digest());
    }

    static boolean sameHash(String a, String b) {
        return a != null && b != null && a.trim().equalsIgnoreCase(b.trim()) && a.trim().length() == 64;
    }

    private static MessageDigest sha256Digest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x));
        return s.toString();
    }
}
