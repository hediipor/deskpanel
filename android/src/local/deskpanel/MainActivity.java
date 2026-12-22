package local.deskpanel;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

public final class MainActivity extends Activity implements Link.Listener {
    private SharedPreferences saved;
    private Link link;
    private boolean pairing, visible, playing, dragging;
    private long volumeTouched;
    private String shownButtons = "", shownGithub = "";
    private final Handler handler = new Handler();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.main);
        saved = getSharedPreferences("computer", MODE_PRIVATE);

        action(R.id.previous, "previous");
        action(R.id.play, "play-pause");
        action(R.id.next, "next");
        action(R.id.mute, "mute");
        ((SeekBar) findViewById(R.id.volume)).setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            private long sent;
            @Override public void onProgressChanged(SeekBar bar, int value, boolean byPerson) {
                text(R.id.volume_text, String.valueOf(value));
                if (!byPerson) return;
                volumeTouched = SystemClock.uptimeMillis();
                // a finger moves faster than the computer needs to hear; onStop sends the final value
                if (dragging && volumeTouched - sent < 120) return;
                sent = volumeTouched;
                act("volume", value);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                dragging = false;
                volumeTouched = SystemClock.uptimeMillis();
                act("volume", bar.getProgress());
            }
        });
        findViewById(R.id.host).setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                showPairing(R.string.pair_help);
                return true;
            }
        });
        findViewById(R.id.pair).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pair(); }
        });
        findViewById(R.id.cancel).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showPanel(); }
        });
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        if (pairing) return;
        if (saved.contains("token")) showPanel();
        else showPairing(R.string.pair_help);
    }

    @Override protected void onStop() {
        visible = false;
        disconnect();
        super.onStop();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) fullScreen();
    }

    @Override public void onBackPressed() {
        if (pairing && saved.contains("token")) showPanel();
        else super.onBackPressed();
    }

    private void fullScreen() {
        // the keyboard and the pairing form need the normal window
        getWindow().getDecorView().setSystemUiVisibility(pairing ? 0 : View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
    }

    // --- pairing ---------------------------------------------------------------------------------

    private void showPairing(int message) {
        pairing = true;
        disconnect();
        text(R.id.pair_status, getString(message));
        ((EditText) findViewById(R.id.address)).setText(saved.getString("address", ""));
        ((EditText) findViewById(R.id.code)).setText("");
        show(R.id.pair_screen, true);
        show(R.id.panel, false);
        show(R.id.banner, false);
        show(R.id.cancel, saved.contains("token"));
        fullScreen();
    }

    private void showPanel() {
        pairing = false;
        View focused = getCurrentFocus();
        if (focused != null) {
            ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE))
                    .hideSoftInputFromWindow(focused.getWindowToken(), 0);
        }
        show(R.id.pair_screen, false);
        show(R.id.panel, true);
        fullScreen();
        disconnect();
        onDown();
        if (visible) {
            link = new Link(saved.getString("address", ""), saved.getString("token", ""),
                    saved.getString("fingerprint", ""), this);
        }
    }

    private void pair() {
        final String address = ((EditText) findViewById(R.id.address)).getText().toString().trim();
        String code = ((EditText) findViewById(R.id.code)).getText().toString()
                .replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
        if (address.isEmpty() || code.length() != 10) {
            text(R.id.pair_status, getString(R.string.fill_both));
            return;
        }
        findViewById(R.id.pair).setEnabled(false);
        text(R.id.pair_status, getString(R.string.pairing));
        Link.pair(address, code, new Link.PairListener() {
            @Override public void onPaired(String token, String fingerprint) {
                findViewById(R.id.pair).setEnabled(true);
                saved.edit().putString("address", address).putString("token", token)
                        .putString("fingerprint", fingerprint).apply();
                showPanel();
            }
            @Override public void onFailed(int reason, String fromComputer) {
                findViewById(R.id.pair).setEnabled(true);
                text(R.id.pair_status, fromComputer != null ? fromComputer : getString(reason));
            }
        });
    }

    // --- connection ------------------------------------------------------------------------------

    private void disconnect() {
        if (link != null) link.stop();
        link = null;
    }

    private void act(String what, Object value) {
        if (link != null) link.act(what, value);
    }

    @Override public void onDown() {
        handler.removeCallbacks(hideBanner);
        text(R.id.banner, getString(R.string.reconnecting));
        show(R.id.banner, true);
        findViewById(R.id.panel).setAlpha(0.4f); // what is shown is old now
    }

    @Override public void onRefused(int reason) {
        showPairing(reason);
    }

    @Override public void onMessage(JSONObject m) {
        if (m.has("note")) {
            text(R.id.banner, m.optString("note"));
            show(R.id.banner, true);
            handler.removeCallbacks(hideBanner);
            handler.postDelayed(hideBanner, 4000);
            return;
        }
        if (findViewById(R.id.panel).getAlpha() < 1) {
            findViewById(R.id.panel).setAlpha(1);
            show(R.id.banner, false);
        }
        text(R.id.host, m.optString("host"));
        showPc(m.optJSONObject("pc"));
        showMedia(m.optJSONObject("media"));
        showVolume(m.optJSONObject("volume"));
        showButtons(m.optJSONArray("buttons"));
        showGithub(m.optJSONObject("github"));
    }

    private final Runnable hideBanner = new Runnable() {
        @Override public void run() { show(R.id.banner, false); }
    };

    // --- the four parts of the panel ---------------------------------------------------------------

    private void showPc(JSONObject pc) {
        if (pc == null) return;
        int cpu = pc.optInt("cpu");
        text(R.id.cpu, pc.isNull("temp") ? cpu + "%" : cpu + "%  " + pc.optInt("temp") + "°");
        bar(R.id.cpu_bar, cpu);
        amount(R.id.ram, R.id.ram_bar, pc.optJSONArray("ram"), 1L << 30); // memory is sold in powers of two
        amount(R.id.disk, R.id.disk_bar, pc.optJSONArray("disk"), 1000000000L); // disks aren't
        text(R.id.net, "↓ " + rate(pc.optLong("down")) + "  ↑ " + rate(pc.optLong("up")));
    }

    private void amount(int label, int bar, JSONArray usedTotal, long unit) {
        double used = usedTotal.optDouble(0), total = usedTotal.optDouble(1);
        text(label, String.format(Locale.ROOT, total / unit < 100 ? "%.1f / %.0f GB" : "%.0f / %.0f GB",
                used / unit, total / unit));
        bar(bar, (int) Math.round(100 * used / total));
    }

    static String rate(long bytes) {
        if (bytes < 1000) return bytes + " B/s";
        if (bytes < 1000000) return bytes / 1000 + " kB/s";
        return String.format(Locale.ROOT, "%.1f MB/s", bytes / 1e6);
    }

    private void bar(int id, int percent) {
        ProgressBar bar = (ProgressBar) findViewById(id);
        bar.setProgress(percent);
        bar.setProgressTintList(ColorStateList.valueOf(
                getColorNow(percent >= 90 ? R.color.bad : percent >= 75 ? R.color.warn : R.color.good)));
    }

    private void showMedia(JSONObject media) {
        playing = media != null && media.optBoolean("playing");
        String title = media == null ? "" : media.optString("title");
        String artist = media == null ? "" : media.optString("artist");
        text(R.id.title, title.isEmpty() ? getString(R.string.nothing_playing) : title);
        text(R.id.artist, artist);
        ImageButton play = (ImageButton) findViewById(R.id.play);
        play.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        play.setContentDescription(getString(playing ? R.string.pause : R.string.play));
        for (int id : new int[]{R.id.previous, R.id.play, R.id.next}) enable(id, media != null);
    }

    private void showVolume(JSONObject volume) {
        enable(R.id.mute, volume != null);
        enable(R.id.volume, volume != null);
        if (volume == null) {
            text(R.id.volume_text, "");
            return;
        }
        boolean muted = volume.optBoolean("muted");
        ImageButton mute = (ImageButton) findViewById(R.id.mute);
        mute.setImageResource(muted ? R.drawable.ic_muted : R.drawable.ic_sound);
        mute.setContentDescription(getString(muted ? R.string.unmute : R.string.mute));
        // don't pull the slider from under a finger with a value read before the drag
        if (dragging || SystemClock.uptimeMillis() - volumeTouched < 1500) return;
        ((SeekBar) findViewById(R.id.volume)).setProgress(volume.optInt("level"));
        text(R.id.volume_text, String.valueOf(volume.optInt("level")));
    }

    private void showButtons(JSONArray labels) {
        if (labels == null || shownButtons.equals(labels.toString())) return;
        shownButtons = labels.toString();
        LinearLayout column = (LinearLayout) findViewById(R.id.buttons);
        column.removeAllViews();
        LinearLayout row = null;
        for (int i = 0; i < labels.length(); i++) {
            final String label = labels.optString(i);
            if (i % 2 == 0) {
                row = new LinearLayout(this);
                LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, 0, 1);
                if (i > 0) size.topMargin = dp(6);
                column.addView(row, size);
            }
            Button b = new Button(this);
            b.setText(label);
            b.setAllCaps(false);
            b.setTextSize(17);
            b.setMaxLines(2);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setTextColor(getColorNow(R.color.clay_ink));
            b.setBackgroundResource(R.drawable.clay_button);
            b.setStateListAnimator(null);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { act("button", label); }
            });
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -1, 1);
            if (i % 2 == 1) size.leftMargin = dp(6);
            row.addView(b, size);
        }
    }

    private void showGithub(JSONObject github) {
        String now = String.valueOf(github);
        if (shownGithub.equals(now)) return; // rebuilding would lose the scroll position
        shownGithub = now;
        LinearLayout list = (LinearLayout) findViewById(R.id.prs);
        list.removeAllViews();
        JSONArray prs = github == null ? null : github.optJSONArray("prs");
        text(R.id.github_title, getString(R.string.github)
                + (prs == null || prs.length() == 0 ? "" : "  " + prs.length()));
        if (prs == null || prs.length() == 0) {
            list.addView(line(github == null ? getString(R.string.loading)
                    : github.optString("error", getString(R.string.no_prs)), 15, R.color.dim));
            return;
        }
        for (int i = 0; i < prs.length(); i++) {
            final JSONObject pr = prs.optJSONObject(i);
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setMinimumHeight(dp(48));
            android.util.TypedValue ripple = new android.util.TypedValue();
            getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);
            item.setBackgroundResource(ripple.resourceId);
            item.addView(line(pr.optString("title"), 15, R.color.text));

            String checks = pr.isNull("checks") ? "" : pr.optString("checks");
            boolean bad = checks.equals("FAILURE") || checks.equals("ERROR"), good = checks.equals("SUCCESS");
            String status = pr.optString("repo") + " #" + pr.optInt("number") + "  " + getString(state(pr));
            if (!checks.isEmpty()) {
                status += ", checks " + getString(bad ? R.string.failed : good ? R.string.passed : R.string.running);
            }
            item.addView(line(status, 13, bad ? R.color.bad : pr.optBoolean("review") ? R.color.clay
                    : good ? R.color.good : R.color.dim));
            item.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { act("open", pr.optString("url")); }
            });
            list.addView(item, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private static int state(JSONObject pr) {
        if (pr.optBoolean("review")) return R.string.review_wanted;
        if (pr.optBoolean("draft")) return R.string.draft;
        String decision = pr.optString("decision");
        return decision.equals("APPROVED") ? R.string.approved
                : decision.equals("CHANGES_REQUESTED") ? R.string.changes : R.string.open;
    }

    // --- small helpers -----------------------------------------------------------------------------

    private void action(int id, final String what) {
        findViewById(id).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { act(what, null); }
        });
    }

    private TextView line(String s, int size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(getColorNow(color));
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private void text(int id, String s) {
        TextView t = (TextView) findViewById(id);
        if (!t.getText().toString().equals(s)) t.setText(s); // an unchanged label costs no redraw
    }

    private void show(int id, boolean on) { findViewById(id).setVisibility(on ? View.VISIBLE : View.GONE); }

    private void enable(int id, boolean on) {
        findViewById(id).setEnabled(on);
        findViewById(id).setAlpha(on ? 1 : 0.35f);
    }

    @SuppressWarnings("deprecation") // the replacement needs Android 6, and this runs from 5
    private int getColorNow(int id) { return getResources().getColor(id); }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
}
