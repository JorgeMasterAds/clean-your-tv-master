package io.cleanyourtv.ui;

import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Tests of UpdateCore on a plain JVM (no JUnit): run launcher-ui/test-update.sh. Exits 1 when anything fails. */
public class UpdateCoreTest {
    private static int checks, failures;

    private static void eq(Object want, Object got, String what) {
        checks++;
        if (want == null ? got != null : !want.equals(got)) {
            failures++;
            System.out.println("FAIL " + what + ": expected <" + want + "> got <" + got + ">");
        }
    }

    private static void yes(boolean v, String what) { eq(true, v, what); }

    private static void no(boolean v, String what) { eq(false, v, what); }

    private static void fails(Runnable r, String what) {
        checks++;
        try {
            r.run();
            failures++;
            System.out.println("FAIL " + what + ": should have failed");
        } catch (RuntimeException expected) {
            // ok
        }
    }

    private interface Io { void run() throws IOException; }

    private static void ioFails(Io r, String what) {
        fails(() -> {
            try { r.run(); } catch (IOException e) { throw new RuntimeException(e); }
        }, what);
    }

    private static final String SHA_OF_ABC = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    public static void main(String[] args) throws Exception {
        versions();
        newer();
        schedule();
        manifest();
        network();
        System.out.println(checks + " checks, " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void versions() {
        eq(0, UpdateCore.compareVersions("2.6.7", "2.6.7"), "same");
        eq(0, UpdateCore.compareVersions("v2.7", "2.7.0"), "v prefix and missing zero");
        yes(UpdateCore.compareVersions("2.6.10", "2.6.9") > 0, "10 is bigger than 9 (not text order)");
        yes(UpdateCore.compareVersions("2.7.0", "2.6.99") > 0, "minor wins");
        yes(UpdateCore.compareVersions("3.0", "2.99.99") > 0, "major wins");
        yes(UpdateCore.compareVersions("2.6.7", "2.7.0") < 0, "older");
        yes(UpdateCore.compareVersions("2.7.0-beta", "2.7.0") < 0, "pre-release is older than final");
        yes(UpdateCore.compareVersions("2.7.1-beta", "2.7.0") > 0, "pre-release of a higher number is newer");
        eq(0, UpdateCore.compareVersions("", ""), "empty");
        yes(UpdateCore.compareVersions("2.0", "") > 0, "anything beats empty");
    }

    private static UpdateCore.Info info(String name, int code) {
        UpdateCore.Info i = new UpdateCore.Info();
        i.versionName = name;
        i.versionCode = code;
        return i;
    }

    private static void newer() {
        yes(UpdateCore.isNewer(info("2.7.0", 18), "2.6.7", 17), "code higher");
        no(UpdateCore.isNewer(info("2.6.7", 17), "2.6.7", 17), "same version");
        no(UpdateCore.isNewer(info("2.6.6", 16), "2.6.7", 17), "older");
        no(UpdateCore.isNewer(info("2.8.0", 17), "2.6.7", 17), "name higher but code equal: Android would refuse, so no offer");
        yes(UpdateCore.isNewer(info("2.7.0", 0), "2.6.7", 17), "no code published: falls back to the name");
        no(UpdateCore.isNewer(null, "2.6.7", 17), "null");
        no(UpdateCore.isNewer(info("", 99), "2.6.7", 17), "no name");
    }

    private static void schedule() {
        long now = 1_000_000_000_000L;
        yes(UpdateCore.due(now, 0, 0, false), "never looked");
        yes(UpdateCore.due(now, now - 2 * UpdateCore.HOUR, 0, true), "just opened, 2 h since the last look");
        no(UpdateCore.due(now, now - 30 * 60_000L, 0, true), "just opened, 30 min since the last look");
        no(UpdateCore.due(now, now - 5 * UpdateCore.HOUR, 0, false), "open for a while, 5 h: not yet");
        yes(UpdateCore.due(now, now - 25 * UpdateCore.HOUR, 0, false), "open for a while, 25 h: yes");
        no(UpdateCore.due(now, 0, now - 5 * 60_000L, true), "tried 5 min ago and failed: wait");
        yes(UpdateCore.due(now, 0, now - 20 * 60_000L, true), "tried 20 min ago: retry");
        yes(UpdateCore.due(now, now + UpdateCore.DAY, 0, false), "clock went back: look again");

        UpdateCore.Info i = info("2.7.0", 18);
        yes(UpdateCore.shouldPrompt(i, "", 0, now), "never postponed");
        no(UpdateCore.shouldPrompt(i, "2.7.0", now - 2 * UpdateCore.HOUR, now), "postponed 2 h ago");
        yes(UpdateCore.shouldPrompt(i, "2.7.0", now - 25 * UpdateCore.HOUR, now), "postponed yesterday");
        yes(UpdateCore.shouldPrompt(i, "2.6.9", now - UpdateCore.HOUR, now), "postponed an older version: this one is new");
    }

    private static void manifest() throws IOException {
        String good = "{\"versionName\":\"2.7.0\",\"versionCode\":18,\"apk\":\"CleanYourTV-Master-2.7.0.apk\",\"sha256\":\""
                + SHA_OF_ABC.toUpperCase() + "\",\"size\":2710450,\"notes\":\"Linha 1\\nLinha \\\"2\\\" \\u00e9 ok\"}";
        UpdateCore.Info i = UpdateCore.parseManifest(good);
        eq("2.7.0", i.versionName, "name");
        eq(18, i.versionCode, "code");
        eq("CleanYourTV-Master-2.7.0.apk", i.apk, "apk");
        eq(SHA_OF_ABC, i.sha256, "hash lower-cased");
        eq(2710450L, i.size, "size");
        eq("Linha 1\nLinha \"2\" é ok", i.notes, "notes unescaped");

        ioFails(() -> UpdateCore.parseManifest("<html>404</html>"), "not json");
        ioFails(() -> UpdateCore.parseManifest("{\"versionName\":\"2.7.0\",\"apk\":\"a.apk\",\"sha256\":\"abc\"}"), "short hash");
        ioFails(() -> UpdateCore.parseManifest("{\"versionName\":\"\",\"apk\":\"a.apk\",\"sha256\":\"" + SHA_OF_ABC + "\"}"), "no name");
        ioFails(() -> UpdateCore.parseManifest("{\"versionName\":\"2.7.0\",\"apk\":\"../x.apk\",\"sha256\":\"" + SHA_OF_ABC + "\"}"), "path in apk name");
        ioFails(() -> UpdateCore.parseManifest("{\"versionName\":\"2.7.0\",\"apk\":\"a.exe\",\"sha256\":\"" + SHA_OF_ABC + "\"}"), "not an apk");
        yes(UpdateCore.sameHash(SHA_OF_ABC, SHA_OF_ABC.toUpperCase() + "\n"), "hash compare ignores case and spaces");
        no(UpdateCore.sameHash(SHA_OF_ABC, SHA_OF_ABC.replace('b', 'c')), "different hash");
        no(UpdateCore.sameHash("", ""), "empty is not a match");
    }

    private static void network() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        final byte[] apk = "abc".getBytes(StandardCharsets.UTF_8);
        s.createContext("/version.json", x -> reply(x, 200, "{\"versionName\":\"2.7.0\"}".getBytes(StandardCharsets.UTF_8)));
        s.createContext("/latest", x -> { x.getResponseHeaders().add("Location", "/version.json"); reply(x, 302, new byte[0]); });
        s.createContext("/apk", x -> reply(x, 200, apk));
        s.createContext("/go", x -> { x.getResponseHeaders().add("Location", "/apk"); reply(x, 302, new byte[0]); });
        s.createContext("/evil", x -> { x.getResponseHeaders().add("Location", "http://example.invalid/x.apk"); reply(x, 302, new byte[0]); });
        s.createContext("/missing", x -> reply(x, 404, "no".getBytes(StandardCharsets.UTF_8)));
        s.createContext("/loop", x -> { x.getResponseHeaders().add("Location", "/loop"); reply(x, 302, new byte[0]); });
        s.start();
        String base = "http://127.0.0.1:" + s.getAddress().getPort();
        UpdateCore.UrlPolicy local = u -> u.startsWith(base + "/");
        File dir = Files.createTempDirectory("cyt-update-test").toFile();
        try {
            eq("{\"versionName\":\"2.7.0\"}", UpdateCore.fetchText(base + "/latest", local), "fetch follows a redirect");
            ioFails(() -> UpdateCore.fetchText(base + "/missing", local), "404 is an error");
            ioFails(() -> UpdateCore.fetchText(base + "/loop", local), "redirect loop stops");

            File f = new File(dir, "a.apk");
            final long[] seen = {0};
            String h = UpdateCore.download(base + "/go", f, 3, (d, t) -> { seen[0] = d; return true; }, local);
            eq(SHA_OF_ABC, h, "download hash");
            eq(SHA_OF_ABC, UpdateCore.sha256(f), "sha256 of the saved file");
            eq(3L, seen[0], "progress reached the end");
            no(new File(dir, "a.apk.part").exists(), "no .part left");

            File g = new File(dir, "b.apk");
            ioFails(() -> UpdateCore.download(base + "/apk", g, 99, null, local), "wrong size is refused");
            no(g.exists(), "refused file is not kept");
            no(new File(dir, "b.apk.part").exists(), "no .part left after a refusal");
            ioFails(() -> UpdateCore.download(base + "/apk", g, 0, (d, t) -> false, local), "cancel stops");
            ioFails(() -> UpdateCore.download(base + "/evil", g, 0, null, local), "a redirect to another address is refused by the policy");
            ioFails(() -> UpdateCore.download(base + "/missing", g, 0, null, local), "404 on the APK");
            yes(!UpdateCore.sameHash(UpdateCore.sha256(f), "0000000000000000000000000000000000000000000000000000000000000000"), "a wrong published hash does not match the file");
        } finally {
            s.stop(0);
            for (File x : dir.listFiles()) x.delete();
            dir.delete();
        }
    }

    private static void reply(com.sun.net.httpserver.HttpExchange x, int code, byte[] body) throws IOException {
        x.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
        if (body.length > 0) try (OutputStream o = x.getResponseBody()) { o.write(body); }
        x.close();
    }
}
