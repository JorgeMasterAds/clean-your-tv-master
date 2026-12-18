package io.cleanyourtv.ui;

import android.app.Activity;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Play metrics and monthly calendar of PC gaming sessions (from games_agent.py /api/stats).
 * 100% D-pad friendly for Android TV.
 */
public class GamesCalendarActivity extends Activity {
    private float k;
    private TextView summaryView, monthLabel, dayTitle, dayTotal;
    private LinearLayout calendarGrid, daySessionsBox, rankingBox;
    private final Map<String, JSONObject> daysMap = new HashMap<>();
    private final List<JSONObject> byGame = new ArrayList<>();
    private int totalSec, totalSessions, daysPlayed;
    private Calendar currentMonth;
    private String selectedDayKey = "";

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.init(this);
        k = TvUi.k(this);
        currentMonth = Calendar.getInstance();
        currentMonth.set(Calendar.DAY_OF_MONTH, 1);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(TvUi.BG);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(Math.round(80 * k), Math.round(48 * k), Math.round(80 * k), Math.round(40 * k));

        // Header row
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView h = TvUi.text(this, k, 48, Ui.displaySemibold, TvUi.INK);
        h.setText(Ui.tr("Histórico e Métricas", "Play History & Metrics"));
        titles.addView(h);
        summaryView = TvUi.text(this, k, 24, Ui.regular, TvUi.DIM);
        summaryView.setText(Ui.tr("Carregando estatísticas do PC…", "Loading PC stats…"));
        summaryView.setPadding(0, Math.round(8 * k), 0, 0);
        titles.addView(summaryView);
        top.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        // Month navigation
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        TextView prevBtn = TvUi.button(this, k, "‹", v -> changeMonth(-1));
        monthLabel = TvUi.text(this, k, 28, Ui.semibold, TvUi.INK);
        monthLabel.setGravity(Gravity.CENTER);
        monthLabel.setMinWidth(Math.round(280 * k));
        monthLabel.setPadding(Math.round(16 * k), 0, Math.round(16 * k), 0);
        TextView nextBtn = TvUi.button(this, k, "›", v -> changeMonth(1));
        nav.addView(prevBtn);
        nav.addView(monthLabel);
        nav.addView(nextBtn);
        top.addView(nav);

        page.addView(top);

        // Main two-column area
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        bodyLp.topMargin = Math.round(28 * k);

        // Left: Calendar
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setClipChildren(false);
        left.addView(buildWeekHeader());
        calendarGrid = new LinearLayout(this);
        calendarGrid.setOrientation(LinearLayout.VERTICAL);
        calendarGrid.setClipChildren(false);
        left.addView(calendarGrid);
        body.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.25f));

        // Right: Day details + Top games
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.9f);
        rightLp.leftMargin = Math.round(40 * k);

        LinearLayout dayCard = new LinearLayout(this);
        dayCard.setOrientation(LinearLayout.VERTICAL);
        dayCard.setBackground(TvUi.round(0xFF14171F, 22 * k));
        dayCard.setPadding(Math.round(28 * k), Math.round(24 * k), Math.round(28 * k), Math.round(24 * k));
        dayTitle = TvUi.text(this, k, 28, Ui.semibold, TvUi.INK);
        dayTitle.setText(Ui.tr("Selecione um dia", "Select a day"));
        dayCard.addView(dayTitle);
        dayTotal = TvUi.text(this, k, 22, Ui.medium, TvUi.ACCENT);
        dayTotal.setPadding(0, Math.round(6 * k), 0, Math.round(14 * k));
        dayCard.addView(dayTotal);
        daySessionsBox = new LinearLayout(this);
        daySessionsBox.setOrientation(LinearLayout.VERTICAL);
        dayCard.addView(daySessionsBox);
        right.addView(dayCard);

        LinearLayout rankCard = new LinearLayout(this);
        rankCard.setOrientation(LinearLayout.VERTICAL);
        rankCard.setBackground(TvUi.round(0xFF14171F, 22 * k));
        rankCard.setPadding(Math.round(28 * k), Math.round(22 * k), Math.round(28 * k), Math.round(22 * k));
        LinearLayout.LayoutParams rankLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rankLp.topMargin = Math.round(20 * k);
        TextView rkTitle = TvUi.text(this, k, 24, Ui.semibold, TvUi.INK);
        rkTitle.setText(Ui.tr("Mais jogados (total)", "Most played (total)"));
        rkTitle.setPadding(0, 0, 0, Math.round(12 * k));
        rankCard.addView(rkTitle);
        rankingBox = new LinearLayout(this);
        rankingBox.setOrientation(LinearLayout.VERTICAL);
        rankCard.addView(rankingBox);
        right.addView(rankCard, rankLp);

        body.addView(right, rightLp);
        page.addView(body, bodyLp);
        root.addView(page);
        setContentView(root);

        renderCalendar();
        loadStats();
    }

    private LinearLayout buildWeekHeader() {
        String[] days = Ui.en ? new String[] {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"}
                : new String[] {"Dom", "Seg", "Ter", "Qua", "Qui", "Sex", "Sáb"};
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, 0, 0, Math.round(10 * k));
        for (String d : days) {
            TextView tv = TvUi.text(this, k, 21, Ui.semibold, TvUi.FAINT);
            tv.setText(d);
            tv.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            lp.setMargins(Math.round(4 * k), 0, Math.round(4 * k), 0);
            row.addView(tv, lp);
        }
        return row;
    }

    private void loadStats() {
        Games.stats(res -> {
            if (isFinishing()) return;
            if (res == null) {
                summaryView.setText(Ui.tr("Não foi possível conectar ao PC.", "Could not reach the PC."));
                return;
            }
            totalSec = res.optInt("total_sec", 0);
            totalSessions = res.optInt("total_sessions", 0);
            daysPlayed = res.optInt("days_played", 0);
            daysMap.clear();
            JSONObject days = res.optJSONObject("days");
            String latestDay = "";
            if (days != null) {
                for (java.util.Iterator<String> it = days.keys(); it.hasNext(); ) {
                    String key = it.next();
                    JSONObject val = days.optJSONObject(key);
                    if (val != null) {
                        daysMap.put(key, val);
                        if (key.compareTo(latestDay) > 0) latestDay = key;
                    }
                }
            }
            byGame.clear();
            JSONArray arr = res.optJSONArray("by_game");
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) byGame.add(o);
            }
            if (!latestDay.isEmpty()) {
                try {
                    String[] p = latestDay.split("-");
                    currentMonth.set(Integer.parseInt(p[0]), Integer.parseInt(p[1]) - 1, 1);
                    selectedDayKey = latestDay;
                } catch (Exception ignored) {}
            }
            updateSummary();
            renderRanking();
            renderCalendar();
        });
    }

    private void updateSummary() {
        String total = totalSec > 0 ? Games.formatDuration(totalSec) : "0 min";
        summaryView.setText(Ui.tr("Total: ", "Total: ") + total
                + "  ·  " + totalSessions + Ui.tr(" sessões", " sessions")
                + "  ·  " + daysPlayed + Ui.tr(" dias jogados", " days played"));
    }

    private void renderRanking() {
        rankingBox.removeAllViews();
        if (byGame.isEmpty()) {
            TextView empty = TvUi.text(this, k, 21, Ui.regular, TvUi.DIM);
            empty.setText(Ui.tr("Nenhuma sessão registrada ainda.", "No sessions recorded yet."));
            rankingBox.addView(empty);
            return;
        }
        int maxSec = Math.max(1, byGame.get(0).optInt("sec", 1));
        for (int i = 0; i < Math.min(5, byGame.size()); i++) {
            JSONObject g = byGame.get(i);
            int sec = g.optInt("sec", 0);
            int sess = g.optInt("sessions", 0);

            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setPadding(0, Math.round(6 * k), 0, Math.round(10 * k));

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            TextView name = TvUi.text(this, k, 22, Ui.medium, TvUi.INK);
            name.setText(g.optString("name"));
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            TextView val = TvUi.text(this, k, 21, Ui.medium, TvUi.DIM);
            val.setText(Games.formatDuration(sec) + " (" + sess + "x)");
            val.setPadding(Math.round(12 * k), 0, 0, 0);
            row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.addView(val);
            item.addView(row);

            FrameLayout barBg = new FrameLayout(this);
            barBg.setBackground(TvUi.round(0x26FFFFFF, 4 * k));
            View barFill = new View(this);
            barFill.setBackground(TvUi.round(0xFFE50914, 4 * k));
            float frac = Math.max(0.05f, Math.min(1f, sec / (float) maxSec));
            barBg.addView(barFill, new FrameLayout.LayoutParams(Math.round(frac * 580 * k), Math.round(7 * k)));
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(7 * k));
            barLp.topMargin = Math.round(6 * k);
            item.addView(barBg, barLp);

            rankingBox.addView(item);
        }
    }

    private void changeMonth(int delta) {
        currentMonth.add(Calendar.MONTH, delta);
        selectedDayKey = "";
        renderCalendar();
    }

    private void renderCalendar() {
        SimpleDateFormat fmt = new SimpleDateFormat("MMMM yyyy", Ui.locale());
        String mName = fmt.format(currentMonth.getTime());
        if (!mName.isEmpty()) mName = mName.substring(0, 1).toUpperCase(Ui.locale()) + mName.substring(1);
        monthLabel.setText(mName);

        calendarGrid.removeAllViews();
        Calendar cal = (Calendar) currentMonth.clone();
        int year = cal.get(Calendar.YEAR), month = cal.get(Calendar.MONTH);
        int firstDow = cal.get(Calendar.DAY_OF_WEEK) - 1; // 0 = Sun
        int daysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH);

        View firstFocus = null, selectedFocus = null;
        int day = 1;
        for (int row = 0; row < 6 && day <= daysInMonth; row++) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setClipChildren(false);
            LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(92 * k));
            lineLp.bottomMargin = Math.round(8 * k);
            for (int col = 0; col < 7; col++) {
                LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
                cellLp.setMargins(Math.round(4 * k), 0, Math.round(4 * k), 0);
                if ((row == 0 && col < firstDow) || day > daysInMonth) {
                    View spacer = new View(this);
                    line.addView(spacer, cellLp);
                    continue;
                }
                final int d = day++;
                final String key = String.format(Locale.US, "%04d-%02d-%02d", year, month + 1, d);
                JSONObject info = daysMap.get(key);
                int sec = info == null ? 0 : info.optInt("sec", 0);

                LinearLayout cell = new LinearLayout(this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER);
                cell.setFocusable(true);
                cell.setFocusableInTouchMode(true);
                final int baseColor = sec <= 0 ? 0x12FFFFFF : sec >= 7200 ? 0x99E50914 : sec >= 3600 ? 0x66E50914 : 0x3DE50914;
                cell.setBackground(TvUi.round(baseColor, 14 * k));

                TextView num = TvUi.text(this, k, 24, sec > 0 ? Ui.semibold : Ui.regular, sec > 0 ? TvUi.INK : TvUi.DIM);
                num.setText(String.valueOf(d));
                cell.addView(num);

                if (sec > 0) {
                    TextView dur = TvUi.text(this, k, 18, Ui.medium, 0xE6FFFFFF);
                    dur.setText(Games.formatShort(sec));
                    dur.setPadding(0, Math.round(3 * k), 0, 0);
                    cell.addView(dur);
                }

                cell.setOnFocusChangeListener((v, has) -> {
                    cell.setBackground(TvUi.round(has ? TvUi.INK : baseColor, 14 * k));
                    num.setTextColor(has ? 0xFF14161A : (sec > 0 ? TvUi.INK : TvUi.DIM));
                    if (cell.getChildCount() > 1) {
                        ((TextView) cell.getChildAt(1)).setTextColor(has ? 0xFF14161A : 0xE6FFFFFF);
                    }
                    cell.animate().scaleX(has ? 1.06f : 1f).scaleY(has ? 1.06f : 1f).setDuration(120).start();
                    if (has) {
                        selectedDayKey = key;
                        showDay(key);
                    }
                });
                cell.setOnClickListener(v -> {
                    selectedDayKey = key;
                    showDay(key);
                });

                line.addView(cell, cellLp);
                if (firstFocus == null) firstFocus = cell;
                if (key.equals(selectedDayKey)) selectedFocus = cell;
            }
            calendarGrid.addView(line, lineLp);
        }
        View target = selectedFocus != null ? selectedFocus : firstFocus;
        if (target != null) target.post(target::requestFocus);
        if (!selectedDayKey.isEmpty()) showDay(selectedDayKey);
        else showDay("");
    }

    private void showDay(String key) {
        daySessionsBox.removeAllViews();
        if (key.isEmpty()) {
            dayTitle.setText(Ui.tr("Selecione um dia", "Select a day"));
            dayTotal.setText("");
            return;
        }
        try {
            Date dt = new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(key);
            String label = new SimpleDateFormat("EEEE, dd/MM/yyyy", Ui.locale()).format(dt);
            dayTitle.setText(label.substring(0, 1).toUpperCase(Ui.locale()) + label.substring(1));
        } catch (Exception e) {
            dayTitle.setText(key);
        }
        JSONObject info = daysMap.get(key);
        if (info == null) {
            dayTotal.setText(Ui.tr("Sem jogatina neste dia", "No play on this day"));
            return;
        }
        int sec = info.optInt("sec", 0);
        dayTotal.setText(Ui.tr("Total do dia: ", "Day total: ") + Games.formatDuration(sec));
        JSONArray list = info.optJSONArray("sessions");
        SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.getDefault());
        for (int i = 0; list != null && i < Math.min(6, list.length()); i++) {
            JSONObject s = list.optJSONObject(i);
            if (s == null) continue;
            long start = s.optLong("start", 0) * 1000L;
            int sSec = s.optInt("sec", 0);
            String range = start > 0 ? hm.format(new Date(start)) + " – " + hm.format(new Date(start + sSec * 1000L)) : "";

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, Math.round(6 * k), 0, Math.round(6 * k));
            TextView gName = TvUi.text(this, k, 22, Ui.medium, TvUi.INK);
            gName.setText(s.optString("name"));
            gName.setSingleLine(true);
            gName.setEllipsize(TextUtils.TruncateAt.END);
            TextView meta = TvUi.text(this, k, 20, Ui.regular, TvUi.DIM);
            meta.setText((range.isEmpty() ? "" : range + " · ") + Games.formatDuration(sSec));
            meta.setPadding(Math.round(12 * k), 0, 0, 0);
            row.addView(gName, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.addView(meta);
            daySessionsBox.addView(row);
        }
        if (list != null && list.length() > 6) {
            TextView more = TvUi.text(this, k, 19, Ui.regular, TvUi.FAINT);
            more.setText("+ " + (list.length() - 6) + Ui.tr(" sessões", " more sessions"));
            daySessionsBox.addView(more);
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            if (e.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PREVIOUS || e.getKeyCode() == KeyEvent.KEYCODE_PAGE_UP) {
                changeMonth(-1);
                return true;
            }
            if (e.getKeyCode() == KeyEvent.KEYCODE_MEDIA_NEXT || e.getKeyCode() == KeyEvent.KEYCODE_PAGE_DOWN) {
                changeMonth(1);
                return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }
}
