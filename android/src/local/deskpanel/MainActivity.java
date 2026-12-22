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
    private boolean pairing, visible, playing, dragging, seeking;
    private long volumeTouched;
    private String ownApk = "", offeredApk = "";
    private String shownButtons = "", shownGithub = "", shownOutputs = "", artId = "", shownArt;
    private Bitmap art;
    private int position, length;
    private long positionAt;
    private final Handler handler = new Handler();
    private static final String[] PAGES = {"github", "claude", "home", "computer", "music"};
    private Pager pager;
    private View[] players; // Home and Music show the same things under the same ids
    private Button sure; // waits for a confirming tap

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.main);
        saved = getSharedPreferences("computer", MODE_PRIVATE);

        pager = (Pager) findViewById(R.id.pager);
        pager.listener = new Pager.Listener() {
            @Override public void onPage(int page) {
                showDots();
                act("page", PAGES[page]);
            }
        };
        showDots();
        players = new View[]{findViewById(R.id.home), findViewById(R.id.music)};
        for (View player : players) setUpPlayer(player);
        ((SeekBar) players[1].findViewById(R.id.progress)).setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean byPerson) {
                if (byPerson) text(players[1], R.id.position, time(value));
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { seeking = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                seeking = false;
                position = bar.getProgress();
                positionAt = SystemClock.uptimeMillis();
                act("seek", position);
            }
        });
        int track = getColorNow(R.color.track);
        ((Chart) findViewById(R.id.cpu_chart)).setUp(track, 100, getColorNow(R.color.cpu));
        ((Chart) findViewById(R.id.net_chart)).setUp(track, 100000, getColorNow(R.color.temp), getColorNow(R.color.net_up));
        gauge(R.id.session, R.color.clay);
        gauge(R.id.week, R.color.ram);
        claudeKey(R.id.open_claude, "open");
        claudeKey(R.id.new_chat, "new");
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
        else if (!pairing && pager.page() != Pager.HOME) pager.go(Pager.HOME);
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
            act("page", PAGES[pager.page()]); // a new connection starts at Home
        }
        text(R.id.host, m.optString("host"));
        showPc(m.optJSONObject("pc"));
        showMedia(m.optJSONObject("media"));
        showVolume(m.optJSONObject("volume"));
        showButtons(m.optJSONArray("keys"));
        offerUpdate(m.optString("app"));
        showGithub(m.optJSONObject("github"));
        showClaude(m.optJSONObject("claude"));
        showMore(m.optJSONObject("more"), m.optJSONObject("pc"));
        showOutputs(m.optJSONArray("outputs"));
    }

    // --- pages ---------------------------------------------------------------------------------------

    public void toComputer(View v) { pager.go(3); }

    public void toMusic(View v) { pager.go(4); }

    private void showDots() {
        LinearLayout dots = (LinearLayout) findViewById(R.id.dots);
        for (int i = 0; i < dots.getChildCount(); i++) {
            View dot = dots.getChildAt(i);
            boolean here = i == pager.page();
            dot.setAlpha(here ? 1 : 0.35f);
            dot.getLayoutParams().width = dp(here ? 18 : 6);
            dot.requestLayout();
        }
    }

    private void setUpPlayer(final View player) {
        View cover = player.findViewById(R.id.art);
        cover.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(8));
            }
        });
        cover.setClipToOutline(true);
        action(player, R.id.previous, "previous");
        action(player, R.id.play, "play-pause");
        action(player, R.id.next, "next");
        action(player, R.id.mute, "mute");
        ((SeekBar) player.findViewById(R.id.volume)).setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            private long sent;
            @Override public void onProgressChanged(SeekBar bar, int value, boolean byPerson) {
                text(player, R.id.volume_text, String.valueOf(value));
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
        String down = "↓ " + rate(pc.optLong("down")), up = "↑ " + rate(pc.optLong("up"));
        text(R.id.net, down + "   " + up);
        // the charts also grow while another page is open, so there is something to see on arrival
        text(R.id.cpu_now, cpu + "%");
        text(R.id.cpu_detail, (pc.isNull("ghz") ? "" : pc.optDouble("ghz") + " GHz  ") + (pc.isNull("temp") ? "" : temp + " °C"));
        text(R.id.down, down);
        text(R.id.up, up);
        ((Chart) findViewById(R.id.cpu_chart)).add(cpu);
        ((Chart) findViewById(R.id.net_chart)).add(pc.optLong("down"), pc.optLong("up"));
    }

    /** What the computer only tells while its page is open. */
    private void showMore(JSONObject more, JSONObject pc) {
        if (more == null || pc == null) return;
        text(R.id.net_name, more.isNull("net") ? "" : more.optString("net"));
        text(R.id.uptime, getString(R.string.up_for, span(more.optLong("uptime"))));
        LinearLayout bars = (LinearLayout) findViewById(R.id.bars);
        int n = 0;
        bar(bars, n++, getString(R.string.ram), pc.optJSONArray("ram"), 1L << 30, R.color.ram);
        JSONArray swap = more.optJSONArray("swap"), disks = more.optJSONArray("disks");
        if (swap.optLong(1) > 0) bar(bars, n++, getString(R.string.swap), swap, 1L << 30, R.color.swap);
        for (int i = 0; i < disks.length() && n < 4; i++) {
            JSONArray disk = disks.optJSONArray(i);
            String mount = disk.optString(0);
            bar(bars, n++, mount.equals("/") ? getString(R.string.system) : mount,
                    new JSONArray().put(disk.optLong(1)).put(disk.optLong(2)), 1000000000L, R.color.disk);
        }
        trim(bars, n);

        LinearLayout list = (LinearLayout) findViewById(R.id.apps);
        JSONArray apps = more.optJSONArray("apps");
        for (int i = 0; i < apps.length(); i++) {
            JSONArray app = apps.optJSONArray(i);
            View row = row(list, i, R.layout.app_row);
            text(row, R.id.name, app.optString(0));
            text(row, R.id.value, app.optDouble(1) + "%");
            text(row, R.id.memory, size(app.optLong(2)));
        }
        trim(list, apps.length());
    }

    private void bar(LinearLayout list, int i, String name, JSONArray usedTotal, long unit, int color) {
        double[] used = used(usedTotal, unit);
        View row = row(list, i, R.layout.bar_row);
        text(row, R.id.name, name);
        text(row, R.id.value, number(used[0]) + " / " + number(used[1]) + " GB");
        ProgressBar bar = (ProgressBar) row.findViewById(R.id.bar);
        bar.setProgressTintList(ColorStateList.valueOf(getColorNow(color)));
        bar.setProgress((int) used[2]);
    }

    private View row(LinearLayout list, int i, int layout) {
        if (i >= list.getChildCount()) getLayoutInflater().inflate(layout, list);
        return list.getChildAt(i);
    }

    private static void trim(LinearLayout list, int length) {
        if (list.getChildCount() > length) list.removeViews(length, list.getChildCount() - length);
    }

    static String size(long bytes) {
        return bytes < 1 << 30 ? (bytes >> 20) + " MB" : number(bytes / (double) (1 << 30)) + " GB";
    }

    static String span(long s) {
        if (s < 3600) return Math.max(1, s / 60) + " min";
        if (s < 86400) return s / 3600 + " h " + s / 60 % 60 + " min";
        return s / 86400 + " d " + s / 3600 % 24 + " h";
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
        String source = media == null ? "" : media.optString("source");
        for (View player : players) {
            text(player, R.id.title, title.isEmpty() ? getString(R.string.nothing_playing) : title);
            text(player, R.id.artist, artist);
            text(player, R.id.source, source.isEmpty() ? "" : source.substring(0, 1).toUpperCase(Locale.ROOT) + source.substring(1));
            ImageButton play = (ImageButton) player.findViewById(R.id.play);
            play.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            play.setContentDescription(getString(playing ? R.string.pause : R.string.play));
            for (int id : new int[]{R.id.previous, R.id.play, R.id.next}) enable(player.findViewById(id), media != null);
        }
        text(R.id.album, media == null ? "" : media.optString("album"));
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
            for (View player : players) player.findViewById(R.id.timeline).setVisibility(length > 0 ? View.VISIBLE : View.INVISIBLE);
            if (length <= 0) return;
            int now = position + (playing ? (int) ((SystemClock.uptimeMillis() - positionAt) / 1000) : 0);
            now = Math.min(now, length);
            for (View player : players) {
                if (seeking && player == players[1]) continue; // a finger holds it
                ProgressBar bar = (ProgressBar) player.findViewById(R.id.progress);
                bar.setMax(length);
                bar.setProgress(now);
                text(player, R.id.position, time(now));
                text(player, R.id.length, time(length));
            }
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
        int glow = getColorNow(R.color.glow), accent = getColorNow(R.color.dim);
        for (View player : players) {
            ImageView view = (ImageView) player.findViewById(R.id.art);
            view.setScaleType(cover == null ? ImageView.ScaleType.CENTER : ImageView.ScaleType.CENTER_CROP);
            if (cover == null) view.setImageResource(R.drawable.ic_note);
            else view.setImageBitmap(cover);
        }
        if (cover != null) {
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
        for (View player : players) ((TextView) player.findViewById(R.id.source)).setTextColor(accent);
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
        while (Math.min(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= dp(124)) o.inSampleSize *= 2;
        o.inJustDecodeBounds = false;
        return BitmapFactory.decodeByteArray(data, 0, data.length, o);
    }

    private void showVolume(JSONObject volume) {
        for (View player : players) {
            enable(player.findViewById(R.id.mute), volume != null);
            enable(player.findViewById(R.id.volume), volume != null);
            if (volume == null) {
                text(player, R.id.volume_text, "");
                continue;
            }
            boolean muted = volume.optBoolean("muted");
            ImageButton mute = (ImageButton) player.findViewById(R.id.mute);
            mute.setImageResource(muted ? R.drawable.ic_muted : R.drawable.ic_sound);
            mute.setContentDescription(getString(muted ? R.string.unmute : R.string.mute));
            // don't pull the slider from under a finger with a value read before the drag
            if (dragging || SystemClock.uptimeMillis() - volumeTouched < 1500) continue;
            ((SeekBar) player.findViewById(R.id.volume)).setProgress(volume.optInt("level"));
            text(player, R.id.volume_text, String.valueOf(volume.optInt("level")));
        }
    }

    private void showOutputs(JSONArray outputs) {
        if (outputs == null || shownOutputs.equals(outputs.toString())) return;
        shownOutputs = outputs.toString();
        LinearLayout list = (LinearLayout) findViewById(R.id.outputs);
        list.removeAllViews();
        if (outputs.length() < 2) return; // nothing to choose
        list.addView(line(getString(R.string.sound_to), 13, R.color.dim));
        for (int i = 0; i < Math.min(3, outputs.length()); i++) {
            JSONArray output = outputs.optJSONArray(i);
            final String name = output.optString(0);
            TextView pill = line(output.optString(1), 13, R.color.text);
            pill.setTextColor(getResources().getColorStateList(R.color.pill_text));
            pill.setBackgroundResource(R.drawable.pill);
            pill.setSelected(output.optBoolean(2));
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(dp(12), 0, dp(12), 0);
            pill.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { act("output", name); }
            });
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(40), 1);
            size.leftMargin = dp(8);
            list.addView(pill, size);
        }
    }

    /** Glass keys, each with a hint of its own colour. */
    private void showButtons(JSONArray keys) {
        if (keys == null || shownButtons.equals(keys.toString())) return;
        shownButtons = keys.toString();
        LinearLayout column = (LinearLayout) findViewById(R.id.buttons);
        column.removeAllViews();
        LinearLayout row = null;
        int perRow = keys.length() == 4 ? 2 : Math.min(keys.length() > 9 ? 4 : 3, keys.length());
        int[] tints = {0xFFE08A6B, 0xFF5B9BF0, 0xFF4FBF85, 0xFFA78BFA, 0xFFE3B04B, 0xFF2DD4BF};
        for (int i = 0; i < keys.length(); i++) {
            JSONObject key = keys.optJSONObject(i);
            final String label = key.optString("label");
            final boolean confirm = key.optBoolean("confirm");
            if (i % perRow == 0) {
                row = new LinearLayout(this);
                LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, 0, 1);
                if (i > 0) size.topMargin = dp(7);
                column.addView(row, size);
            }
            final Button b = new Button(this);
            b.setText(label);
            b.setAllCaps(false);
            b.setTextSize(13);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setTextColor(getColorNow(R.color.text));
            b.setPadding(dp(4), dp(4), dp(4), dp(2));
            b.setIncludeFontPadding(false);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            String icon = key.optString("icon");
            int picture = icon.isEmpty() || icon.equals("app") ? 0 // ic_app is the app's own icon
                    : getResources().getIdentifier("ic_" + icon, "drawable", getPackageName());
            b.setCompoundDrawablesWithIntrinsicBounds(0, picture == 0 ? R.drawable.ic_key : picture, 0, 0);
            b.setBackground(glass(confirm ? getColorNow(R.color.bad) : tints[i % tints.length]));
            b.setStateListAnimator(null);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    boolean second = sure == b;
                    forget.run();
                    if (!confirm || second) {
                        act(confirm ? "confirmed" : "button", label);
                        return;
                    }
                    sure = b;
                    b.setTag(label);
                    b.setText(R.string.tap_again);
                    handler.postDelayed(forget, 3000);
                }
            });
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -1, 1);
            if (i % perRow > 0) size.leftMargin = dp(7);
            row.addView(b, size);
        }
    }

    /** Takes back the question of a button that wants a second tap. */
    private final Runnable forget = new Runnable() {
        @Override public void run() {
            handler.removeCallbacks(this);
            if (sure != null) sure.setText((String) sure.getTag());
            sure = null;
        }
    };

    private void claudeKey(int id, final String what) {
        Button b = (Button) findViewById(id);
        b.setBackground(glass(getColorNow(R.color.clay)));
        b.setStateListAnimator(null);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { act("claude", what); }
        });
    }

    private void showClaude(JSONObject claude) {
        TextView says = (TextView) findViewById(R.id.pace);
        JSONArray limits = claude == null ? null : claude.optJSONArray("limits");
        String error = claude == null ? getString(R.string.loading) : claude.optString("error"), full = "";
        boolean reached = false;
        show(R.id.session, limits != null);
        show(R.id.week, limits != null);
        for (int i = 0; limits != null && i < limits.length(); i++) {
            JSONObject limit = limits.optJSONObject(i);
            boolean session = limit.optString("label").equals("Session");
            int percent = limit.optInt("percent");
            gaugeOf(session ? R.id.session : R.id.week).set(percent, String.valueOf(percent), "%", limit.isNull("left")
                    ? getString(R.string.not_started) : getString(R.string.resets_in, span(limit.optLong("left"))));
            reached |= percent >= 100;
            if (full.isEmpty() && !limit.isNull("full_in")) {
                full = getString(session ? R.string.session_full : R.string.week_full, span(limit.optLong("full_in")));
            }
        }
        String text = !error.isEmpty() ? error : reached ? getString(R.string.full_now)
                : full.isEmpty() ? getString(R.string.enough) : full;
        if (!says.getText().toString().equals(text)) says.setText(text);
        says.setTextColor(getColorNow(!error.isEmpty() ? R.color.dim : reached ? R.color.bad : full.isEmpty() ? R.color.text : R.color.warn));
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
        LinearLayout mine = (LinearLayout) findViewById(R.id.prs), reviews = (LinearLayout) findViewById(R.id.reviews);
        LinearLayout news = (LinearLayout) findViewById(R.id.activity);
        for (LinearLayout list : new LinearLayout[]{mine, reviews, news}) list.removeAllViews();
        JSONArray prs = github == null ? null : github.optJSONArray("prs");
        if (prs == null) {
            mine.addView(line(github == null ? getString(R.string.loading) : github.optString("error"), 14, R.color.dim));
            text(R.id.pr_count, "");
            return;
        }
        for (int i = 0; i < prs.length(); i++) {
            final JSONObject pr = prs.optJSONObject(i);
            String checks = pr.isNull("checks") ? "" : pr.optString("checks");
            boolean bad = checks.equals("FAILURE") || checks.equals("ERROR"), good = checks.equals("SUCCESS");
            String status = pr.optString("repo") + " #" + pr.optInt("number") + "  " + getString(state(pr));
            if (!checks.isEmpty()) {
                status += ", checks " + getString(bad ? R.string.failed : good ? R.string.passed : R.string.running);
            }
            (pr.optBoolean("review") ? reviews : mine).addView(item(pr.optString("title"), status, bad ? R.color.bad
                    : good ? R.color.good : R.color.dim, pr.optString("url")));
        }
        text(R.id.pr_count, String.valueOf(mine.getChildCount()));
        JSONArray activity = github.optJSONArray("activity");
        for (int i = 0; activity != null && i < activity.length(); i++) {
            JSONObject a = activity.optJSONObject(i);
            news.addView(item(a.optString("title"), a.optString("repo") + "  " + a.optString("why") + ", "
                    + getString(R.string.ago, span(a.optLong("ago"))), R.color.dim, a.optString("url")));
        }
        if (mine.getChildCount() == 0) mine.addView(line(getString(R.string.no_prs), 14, R.color.dim));
        if (reviews.getChildCount() == 0) reviews.addView(line(getString(R.string.no_reviews), 14, R.color.dim));
        if (news.getChildCount() == 0) news.addView(line(getString(R.string.no_activity), 14, R.color.dim));
    }

    /** Two lines that open an address on the computer. */
    private View item(String title, String detail, int color, final String url) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setMinimumHeight(dp(48));
        android.util.TypedValue ripple = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);
        item.setBackgroundResource(ripple.resourceId);
        item.addView(line(title, 14, R.color.text));
        item.addView(line(detail, 12, color));
        item.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { act("open", url); }
        });
        return item;
    }

    private static int state(JSONObject pr) {
        if (pr.optBoolean("draft")) return R.string.draft;
        String decision = pr.optString("decision");
        return decision.equals("APPROVED") ? R.string.approved
                : decision.equals("CHANGES_REQUESTED") ? R.string.changes : R.string.open;
    }

    // --- small helpers -----------------------------------------------------------------------------

    private void action(View player, int id, final String what) {
        player.findViewById(id).setOnClickListener(new View.OnClickListener() {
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

    private void text(int id, String s) { text(findViewById(R.id.room), id, s); }

    private void text(View in, int id, String s) {
        TextView t = (TextView) in.findViewById(id);
        if (!t.getText().toString().equals(s)) t.setText(s); // an unchanged label costs no redraw
    }

    private void show(int id, boolean on) { findViewById(id).setVisibility(on ? View.VISIBLE : View.GONE); }

    private static void enable(View v, boolean on) {
        v.setEnabled(on);
        v.setAlpha(on ? 1 : 0.35f);
    }

    @SuppressWarnings("deprecation") // the replacement needs Android 6, and this runs from 5
    private int getColorNow(int id) { return getResources().getColor(id); }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
}
