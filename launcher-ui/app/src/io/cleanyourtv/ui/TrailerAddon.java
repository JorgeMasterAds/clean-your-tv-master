package io.cleanyourtv.ui;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * "Trailers PT-BR" inside Stremio: a tiny Stremio add-on served by this app on the TV itself (127.0.0.1 only).
 * For each movie or show Stremio opens, it lists two extra options: the trailer in Portuguese played by Stremio
 * (YouTube), and the same trailer opened in SmartTube. TMDB picks the trailer (dubbed first, then subtitled).
 * The add-on is put in the linked Stremio account once (the account's add-on list is saved to a file first).
 */
final class TrailerAddon {
    static final int PORT = 11478;
    static final String URL_MANIFEST = "http://127.0.0.1:" + PORT + "/manifest.json";
    private static volatile boolean started;

    private TrailerAddon() {}

    static JSONObject manifest() throws org.json.JSONException {
        return new JSONObject()
                .put("id", "io.cleanyourtv.trailers")
                .put("version", "1.0.0")
                .put("name", "Trailers PT-BR")
                .put("description", "Trailer em português de cada filme e série (TMDB), no Stremio ou no SmartTube. Vem do Clean Your TV Master desta TV.")
                .put("resources", new JSONArray().put("stream"))
                .put("types", new JSONArray().put("movie").put("series"))
                .put("idPrefixes", new JSONArray().put("tt"))
                .put("catalogs", new JSONArray());
    }

    /** Starts the server once per process (the launcher's process lives while it is the home screen). */
    static synchronized void start(Context c) {
        if (started) return;
        started = true;
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> serve(app), "trailer-addon");
        t.setDaemon(true);
        t.start();
        new Thread(() -> installInStremio(app), "trailer-addon-install").start();
    }

    private static void serve(Context c) {
        try (ServerSocket ss = new ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))) {
            while (true) {
                Socket s = ss.accept();
                new Thread(() -> answer(c, s)).start();
            }
        } catch (Exception e) {
            AppLog.w("trailer addon: " + e.getMessage());
            started = false;
        }
    }

    private static void answer(Context c, Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(10000);
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            String line = in.readLine();
            if (line == null) return;
            String[] parts = line.split(" ");
            String path = parts.length > 1 ? parts[1] : "/";
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            String body;
            int code = 200;
            if (path.equals("/manifest.json")) {
                body = manifest().toString();
            } else if (path.startsWith("/stream/")) {
                body = streams(c, path).toString();
            } else {
                code = 404;
                body = "{}";
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            OutputStream out = sock.getOutputStream();
            out.write(("HTTP/1.1 " + code + (code == 200 ? " OK" : " Not Found") + "\r\nContent-Type: application/json; charset=utf-8\r\n"
                    + "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\nCache-Control: max-age=86400\r\n"
                    + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(b);
            out.flush();
        } catch (Exception e) {
            AppLog.w("trailer addon answer: " + e.getMessage());
        }
    }

    /** /stream/movie/tt123.json or /stream/series/tt123:1:2.json → the trailer options. */
    private static JSONObject streams(Context c, String path) throws org.json.JSONException {
        JSONArray list = new JSONArray();
        String[] seg = path.split("/");
        if (seg.length >= 4) {
            String id = java.net.URLDecoder.decode(seg[3].replace(".json", ""));
            String imdb = id.split(":")[0];
            if (imdb.startsWith("tt")) {
                String[] t = Recs.trailerForImdb(c, imdb);
                if (t != null) {
                    String lang = "pt".equals(t[1]) ? "em português" : "em inglês (sem versão em português)";
                    list.put(new JSONObject().put("name", "Trailer").put("title", "Trailer " + lang).put("ytId", t[0]));
                    list.put(new JSONObject().put("name", "SmartTube").put("title", "Abrir o trailer " + lang + " no SmartTube")
                            .put("externalUrl", "https://www.youtube.com/watch?v=" + t[0]));
                }
            }
        }
        return new JSONObject().put("streams", list);
    }

    /**
     * Puts the add-on in the linked Stremio account once. Reads the account's add-on list, saves it to
     * files/stremio-addons-backup.json, appends ours (if missing) and saves the list back.
     */
    private static void installInStremio(Context c) {
        SharedPreferences sp = c.getSharedPreferences("stremio", Context.MODE_PRIVATE);
        String auth = sp.getString("auth", "");
        if (auth.isEmpty() || sp.getBoolean("trailerAddon", false)) return;
        try {
            JSONObject got = post("addonCollectionGet", new JSONObject().put("type", "AddonCollectionGet").put("authKey", auth).put("update", true));
            JSONObject result = got.optJSONObject("result");
            JSONArray addons = result == null ? null : result.optJSONArray("addons");
            if (addons == null) { AppLog.w("trailer addon: no add-on list"); return; }
            try (java.io.FileOutputStream f = new java.io.FileOutputStream(new File(c.getFilesDir(), "stremio-addons-backup.json"))) {
                f.write(addons.toString().getBytes(StandardCharsets.UTF_8));
            }
            for (int i = 0; i < addons.length(); i++) {
                if (URL_MANIFEST.equals(addons.getJSONObject(i).optString("transportUrl"))) {
                    sp.edit().putBoolean("trailerAddon", true).apply();
                    return;
                }
            }
            addons.put(new JSONObject().put("transportUrl", URL_MANIFEST).put("transportName", "http")
                    .put("manifest", manifest()).put("flags", new JSONObject()));
            JSONObject set = post("addonCollectionSet", new JSONObject().put("type", "AddonCollectionSet").put("authKey", auth).put("addons", addons));
            if (set.optJSONObject("result") != null && set.optJSONObject("result").optBoolean("success", true)) {
                sp.edit().putBoolean("trailerAddon", true).apply();
                AppLog.w("trailer addon: added to Stremio");
            } else {
                AppLog.w("trailer addon: Stremio said " + set);
            }
        } catch (Exception e) {
            AppLog.w("trailer addon install: " + e.getMessage());
        }
    }

    private static JSONObject post(String method, JSONObject body) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL("https://api.strem.io/api/" + method).openConnection();
        h.setConnectTimeout(8000);
        h.setReadTimeout(12000);
        h.setRequestMethod("POST");
        h.setDoOutput(true);
        h.setRequestProperty("Content-Type", "application/json");
        try (OutputStream o = h.getOutputStream()) { o.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(h.getInputStream(), StandardCharsets.UTF_8))) {
            String l;
            while ((l = r.readLine()) != null) sb.append(l);
        }
        return new JSONObject(sb.toString());
    }
}
