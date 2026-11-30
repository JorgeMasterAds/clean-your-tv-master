package io.cleanyourtv.ui;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;

/**
 * cleanyourtv://trailer?v=<YouTube id>: what the "Trailers PT-BR" add-on gives Stremio. Opens the trailer straight in
 * SmartTube (never the YouTube app unless SmartTube is missing) and closes itself, so Back returns to Stremio.
 */
public class TrailerLinkActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Uri u = getIntent() == null ? null : getIntent().getData();
        String v = u == null ? null : u.getQueryParameter("v");
        if (v != null && v.matches("[A-Za-z0-9_-]{6,20}")) {
            String url = "https://www.youtube.com/watch?v=" + v;
            if (!DeepLinks.open(this, DeepLinks.SMARTTUBE, url) && !DeepLinks.open(this, "com.google.android.youtube.tv", url)) {
                android.widget.Toast.makeText(this, Ui.tr("Instale o SmartTube para ver trailers", "Install SmartTube to watch trailers"), android.widget.Toast.LENGTH_LONG).show();
            }
        }
        finish();
        overridePendingTransition(0, 0);
    }
}
