package local.deskpanel;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Locale;

public final class MainActivity extends Activity implements Link.Listener {
    private SharedPreferences saved;
    private Link link;
    private boolean pairing, visible, playing, dragging;
    private long volumeTouched;
    private String ownApk = "", offeredApk = "";
    private String shownButtons = "", shownGithub = "", artId = "", shownArt;
    private Bitmap art;
    private int position, length;
    private long positionAt;
    private final Handler handler = new Handler();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.main);
        saved = getSharedPreferences("computer", MODE_PRIVATE);

        View cover = findViewById(R.id.art);
        cover.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(8));
            }
        });
        cover.setClipToOutline(true);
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
        gauge(R.id.cpu, R.color.cpu);
        gauge(R.id.ram, R.color.ram);
        gauge(R.id.disk, R.color.disk);
        gauge(R.id.temp, R.color.temp);
        showArt("");
        try {
            ownApk = sha256(read(new File(getPackageCodePath())));
        } catch (IOException | GeneralSecurityException e) {
            // stays empty, and then no update is offered
        }
        findViewById(R.id.update).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                text(R.id.update, getString(R.string.updating));
                act("apk", null);
            }
        });
        findViewById(R.id.clock).setOnLongClickListener(new View.OnLongClickListener() {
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
        handler.removeCallbacks(tick);
        if (link != null) link.stop();
        link = null;
    }

    private void act(String what, Object value) {
        if (link != null) link.act(what, value);
    }

    @Override public void onDown() {
        handler.removeCallbacks(hideBanner);
        handler.removeCallbacks(tick);
        text(R.id.banner, getString(R.string.reconnecting));
        show(R.id.banner, true);
        findViewById(R.id.panel).setAlpha(0.4f); // what is shown is old now
    }

    @Override public void onRefused(int reason) {
        showPairing(reason);
    }

    @Override public void onMessage(JSONObject m) {
        if (m.has("note")) {
            notice(m.optString("note"));
            return;
        }
        if (m.has("data")) {
            art = decode(m.optString("data"));
            artId = m.optString("art");
            return;
        }
        if (m.has("apk")) {
            install(m.optString("apk"));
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
        showButtons(m.optJSONArray("keys"));
        offerUpdate(m.optString("app"));
        showGithub(m.optJSONObject("github"));
    }

    private void notice(String s) {
        text(R.id.banner, s);
        show(R.id.banner, true);
        handler.removeCallbacks(hideBanner);
        handler.postDelayed(hideBanner, 4000);
    }

    private final Runnable hideBanner = new Runnable() {
        @Override public void run() { show(R.id.banner, false); }
    };

    // --- updating the app ----------------------------------------------------------------------------

    private void offerUpdate(String apk) {
        offeredApk = apk;
        boolean on = !apk.isEmpty() && !ownApk.isEmpty() && !apk.equals(ownApk);
        show(R.id.update, on);
        show(R.id.net, !on); // there is room for one of them
    }

    /** Hands the app that the computer sent to Android's installer, which checks who signed it and asks the person. */
    private void install(String base64) {
        text(R.id.update, getString(R.string.update));
        try {
            byte[] apk = Base64.decode(base64, Base64.DEFAULT);
            File folder = getExternalCacheDir(); // the installer of Android 6 can't read the app's private files
            if (folder == null || !sha256(apk).equals(offeredApk)) throw new IOException();
            File file = new File(folder, "deskpanel.apk");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(apk);
            }
            startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(Uri.fromFile(file), "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            notice(getString(R.string.update_failed));
        }
    }

    private static byte[] read(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] part = new byte[8192];
            for (int n; (n = in.read(part)) > 0; ) out.write(part, 0, n);
            return out.toByteArray();
        }
    }

    private static String sha256(byte[] data) throws GeneralSecurityException {
        return Link.hex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    // --- the parts of the panel ----------------------------------------------------------------------

    private void showPc(JSONObject pc) {
        if (pc == null) return;
        int cpu = pc.optInt("cpu"), temp = pc.optInt("temp");
        gaugeOf(R.id.cpu).set(cpu, String.valueOf(cpu), "%", pc.isNull("ghz") ? "" : pc.optDouble("ghz") + " GHz");
        double[] ram = used(pc.optJSONArray("ram"), 1L << 30); // memory is sold in powers of two
        gaugeOf(R.id.ram).set((int) ram[2], number(ram[0]), "GB", number(ram[0]) + " / " + Math.round(ram[1]) + " GB");
        double[] disk = used(pc.optJSONArray("disk"), 1000000000L); // disks aren't
        gaugeOf(R.id.disk).set((int) disk[2], String.valueOf((int) disk[2]), "%",
                Math.round(disk[0]) + " / " + Math.round(disk[1]) + " GB");
        show(R.id.temp, !pc.isNull("temp"));
        gaugeOf(R.id.temp).set(temp, String.valueOf(temp), "°C",
                getString(temp >= 80 ? R.string.hot : temp >= 60 ? R.string.warm : R.string.cool));
        text(R.id.net, "↓ " + rate(pc.optLong("down")) + "   ↑ " + rate(pc.optLong("up")));
    }

    /** Used, total and percent. */
    private static double[] used(JSONArray usedTotal, long unit) {
        double used = usedTotal.optDouble(0), total = usedTotal.optDouble(1);
        return new double[]{used / unit, total / unit, Math.round(100 * used / total)};
    }

    private static String number(double gb) {
        return String.format(Locale.ROOT, gb < 100 ? "%.1f" : "%.0f", gb);
    }

    private Gauge gaugeOf(int id) { return (Gauge) findViewById(id); }

    private void gauge(int id, int color) {
        gaugeOf(id).colors(getColorNow(color), getColorNow(R.color.track), getColorNow(R.color.text), getColorNow(R.color.dim));
    }

    static String rate(long bytes) {
        if (bytes < 1000) return bytes + " B/s";
        if (bytes < 1000000) return bytes / 1000 + " kB/s";
        return String.format(Locale.ROOT, "%.1f MB/s", bytes / 1e6);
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

        String source = media == null ? "" : media.optString("source");
        text(R.id.source, source.isEmpty() ? "" : source.substring(0, 1).toUpperCase(Locale.ROOT) + source.substring(1));
        length = media == null || media.isNull("length") || media.isNull("position") ? 0 : media.optInt("length");
        position = media == null ? 0 : media.optInt("position");
        positionAt = SystemClock.uptimeMillis();
        handler.removeCallbacks(tick);
        tick.run();
        showArt(media == null ? "" : media.optString("art"));
    }

    /** Moves the timeline on between two messages from the computer. */
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            findViewById(R.id.timeline).setVisibility(length > 0 ? View.VISIBLE : View.INVISIBLE);
            if (length <= 0) return;
            int now = position + (playing ? (int) ((SystemClock.uptimeMillis() - positionAt) / 1000) : 0);
            now = Math.min(now, length);
            ProgressBar bar = (ProgressBar) findViewById(R.id.progress);
            bar.setMax(length);
            bar.setProgress(now);
            text(R.id.position, time(now));
            text(R.id.length, time(length));
            if (playing) handler.postDelayed(this, 500);
        }
    };

    static String time(int s) {
        return s < 3600 ? String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
                : String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60);
    }

    /** Shows the cover and lets it light the room; an empty id brings back the plain note and glow. */
    private void showArt(String id) {
        Bitmap cover = !id.isEmpty() && id.equals(artId) ? art : null;
        String now = cover == null ? "" : id;
        if (now.equals(shownArt)) return;
        shownArt = now;
        ImageView view = (ImageView) findViewById(R.id.art);
        int glow = getColorNow(R.color.glow), accent = getColorNow(R.color.dim);
        if (cover == null) {
            view.setScaleType(ImageView.ScaleType.CENTER);
            view.setImageResource(R.drawable.ic_note);
        } else {
            view.setScaleType(ImageView.ScaleType.CENTER_CROP);
            view.setImageBitmap(cover);
            float[] hsv = mainColor(cover);
            accent = Color.HSVToColor(new float[]{hsv[0], Math.min(hsv[1], 0.5f), 0.95f});
            glow = Color.HSVToColor(new float[]{hsv[0], Math.min(hsv[1], 0.6f), 0.25f});
        }
        GradientDrawable room = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{glow, getColorNow(R.color.ground)});
        room.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        room.setGradientCenter(0.8f, 0.1f);
        room.setGradientRadius(dp(380));
        findViewById(R.id.room).setBackground(room);
        ((TextView) findViewById(R.id.source)).setTextColor(accent);
    }

    /** Hue and saturation of the cover, led by its vivid parts: a plain average of most covers is mud. */
    private static float[] mainColor(Bitmap cover) {
        Bitmap small = Bitmap.createScaledBitmap(cover, 16, 16, true);
        float[] hsv = new float[3];
        double r = 0, g = 0, b = 0, all = 0;
        for (int i = 0; i < 256; i++) {
            int c = small.getPixel(i % 16, i / 16);
            Color.colorToHSV(c, hsv);
            double weight = 0.01 + hsv[1] * hsv[1] * hsv[2];
            r += weight * Color.red(c);
            g += weight * Color.green(c);
            b += weight * Color.blue(c);
            all += weight;
        }
        Color.colorToHSV(Color.rgb((int) (r / all), (int) (g / all), (int) (b / all)), hsv);
        return hsv;
    }

    /** Decodes a cover at about the size it is shown: a full-size one can take megabytes on a phone with little. */
    private Bitmap decode(String base64) {
        byte[] data;
        try {
            data = Base64.decode(base64, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            return null;
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        o.inSampleSize = 1;
        while (Math.min(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= dp(70)) o.inSampleSize *= 2;
        o.inJustDecodeBounds = false;
        return BitmapFactory.decodeByteArray(data, 0, data.length, o);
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

    /** Glass keys, each with a hint of its own colour. */
    private void showButtons(JSONArray keys) {
        if (keys == null || shownButtons.equals(keys.toString())) return;
        shownButtons = keys.toString();
        LinearLayout column = (LinearLayout) findViewById(R.id.buttons);
        column.removeAllViews();
        LinearLayout row = null;
        int perRow = keys.length() == 4 ? 2 : Math.min(3, keys.length());
        int[] tints = {0xFFE08A6B, 0xFF5B9BF0, 0xFF4FBF85, 0xFFA78BFA, 0xFFE3B04B, 0xFF2DD4BF};
        for (int i = 0; i < keys.length(); i++) {
            JSONObject key = keys.optJSONObject(i);
            final String label = key.optString("label");
            if (i % perRow == 0) {
                row = new LinearLayout(this);
                LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, dp(48));
                size.bottomMargin = dp(7);
                column.addView(row, size);
            }
            Button b = new Button(this);
            b.setText(label);
            b.setAllCaps(false);
            b.setTextSize(13);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setTextColor(getColorNow(R.color.text));
            b.setPadding(dp(6), dp(5), dp(6), dp(3));
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            String icon = key.optString("icon");
            b.setCompoundDrawablesWithIntrinsicBounds(0, icon.equals("chat") ? R.drawable.ic_chat
                    : icon.equals("chart") ? R.drawable.ic_chart : R.drawable.ic_key, 0, 0);
            b.setBackground(glass(tints[i % tints.length]));
            b.setStateListAnimator(null);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { act("button", label); }
            });
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -1, 1);
            if (i % perRow > 0) size.leftMargin = dp(7);
            row.addView(b, size);
        }
    }

    private Drawable glass(int tint) {
        GradientDrawable body = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{mix(tint, 0.30f), mix(tint, 0.08f)});
        body.setCornerRadius(dp(16));
        body.setStroke(dp(1), mix(tint, 0.55f));
        return new RippleDrawable(ColorStateList.valueOf(getColorNow(R.color.press)), body, null);
    }

    /** That much of a colour over the glass. */
    private static int mix(int color, float much) {
        return Color.rgb((int) (0x1C + (Color.red(color) - 0x1C) * much), (int) (0x1E + (Color.green(color) - 0x1E) * much),
                (int) (0x23 + (Color.blue(color) - 0x23) * much));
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
                    : github.optString("error", getString(R.string.no_prs)), 14, R.color.dim));
            return;
        }
        for (int i = 0; i < prs.length(); i++) {
            final JSONObject pr = prs.optJSONObject(i);
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setMinimumHeight(dp(42));
            android.util.TypedValue ripple = new android.util.TypedValue();
            getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);
            item.setBackgroundResource(ripple.resourceId);
            item.addView(line(pr.optString("title"), 14, R.color.text));

            String checks = pr.isNull("checks") ? "" : pr.optString("checks");
            boolean bad = checks.equals("FAILURE") || checks.equals("ERROR"), good = checks.equals("SUCCESS");
            String status = pr.optString("repo") + " #" + pr.optInt("number") + "  " + getString(state(pr));
            if (!checks.isEmpty()) {
                status += ", checks " + getString(bad ? R.string.failed : good ? R.string.passed : R.string.running);
            }
            item.addView(line(status, 12, bad ? R.color.bad : pr.optBoolean("review") ? R.color.clay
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
