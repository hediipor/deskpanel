package local.deskpanel;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** The encrypted connection to the computer: pairs once, then stays connected and reconnects by itself. */
final class Link {
    static final int PORT = 8770;

    interface Listener {
        void onMessage(JSONObject message);
        void onDown();
        /** The computer no longer accepts this phone, or is no longer the computer it paired with. */
        void onRefused(int reason);
    }

    interface PairListener {
        void onPaired(String token, String fingerprint);
        void onFailed(int reason, String fromComputer);
    }

    private final String address, token, fingerprint;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final HandlerThread sender = new HandlerThread("send");
    private final Handler send;
    private volatile boolean stopped;
    private volatile SSLSocket socket;

    Link(String address, String token, String fingerprint, Listener listener) {
        this.address = address;
        this.token = token;
        this.fingerprint = fingerprint;
        this.listener = listener;
        sender.start();
        send = new Handler(sender.getLooper());
        new Thread("receive") {
            @Override public void run() { receive(); }
        }.start();
        send.postDelayed(ping, 10000);
    }

    private final Runnable ping = new Runnable() {
        @Override public void run() {
            write("ping", null);
            send.postDelayed(this, 10000);
        }
    };

    void act(final String what, final Object value) {
        send.post(new Runnable() {
            @Override public void run() { write(what, value); }
        });
    }

    void stop() {
        stopped = true;
        send.removeCallbacksAndMessages(null);
        send.post(new Runnable() { // closing writes to the network, which the UI thread may not do
            @Override public void run() { close(socket); }
        });
        sender.quitSafely();
    }

    private void write(String what, Object value) {
        SSLSocket s = socket;
        if (s == null) return;
        try {
            writeLine(s, new JSONObject().put("do", what).putOpt("value", value));
        } catch (IOException | JSONException e) {
            close(s); // the receiving thread notices and reconnects
        }
    }

    private void receive() {
        int wait = 1000;
        while (!stopped) {
            SSLSocket s = null;
            try {
                s = open(address);
                if (!fingerprint.equals(fingerprintOf(s))) {
                    refuse(R.string.cert_changed);
                    return;
                }
                writeLine(s, new JSONObject().put("token", token));
                socket = s;
                if (stopped) return;
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
                String line;
                while (!stopped && (line = in.readLine()) != null) {
                    final JSONObject message = new JSONObject(line);
                    if ("unpaired".equals(message.optString("error"))) {
                        refuse(R.string.unpaired);
                        return;
                    }
                    wait = 1000;
                    ui.post(new Runnable() {
                        @Override public void run() { if (!stopped) listener.onMessage(message); }
                    });
                }
            } catch (IOException | GeneralSecurityException | JSONException e) {
                // falls through to the retry below
            } finally {
                socket = null;
                close(s);
            }
            if (stopped) return;
            ui.post(new Runnable() {
                @Override public void run() { if (!stopped) listener.onDown(); }
            });
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                return;
            }
            wait = Math.min(wait * 2, 15000);
        }
    }

    private void refuse(final int reason) {
        ui.post(new Runnable() {
            @Override public void run() { if (!stopped) listener.onRefused(reason); }
        });
    }

    static void pair(final String address, final String code, final PairListener listener) {
        final Handler ui = new Handler(Looper.getMainLooper());
        new Thread("pair") {
            @Override public void run() {
                int reason = R.string.cant_reach;
                String said = null, token = null, fp = null;
                SSLSocket s = null;
                try {
                    s = open(address);
                    fp = fingerprintOf(s);
                    writeLine(s, new JSONObject().put("pair", proof(code, "phone", fp)));
                    String line = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8")).readLine();
                    if (line == null) throw new IOException("closed");
                    JSONObject reply = new JSONObject(line);
                    if (reply.has("error")) said = reply.getString("error");
                    // the computer has to know the code too, or it isn't the one the person is looking at
                    else if (proof(code, "computer", fp).equals(reply.optString("proof"))) token = reply.getString("token");
                    else reason = R.string.wrong_computer;
                } catch (IOException | GeneralSecurityException | JSONException e) {
                    token = null;
                } finally {
                    close(s);
                }
                final int why = reason;
                final String saidNow = said, tokenNow = token, fpNow = fp;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (tokenNow != null) listener.onPaired(tokenNow, fpNow);
                        else listener.onFailed(why, saidNow);
                    }
                });
            }
        }.start();
    }

    /**
     * Connects without judging the certificate, which is self-signed. Every caller must check its fingerprint
     * before it sends a secret or believes an answer.
     */
    private static SSLSocket open(String address) throws IOException, GeneralSecurityException {
        TrustManager any = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String type) { }
            @Override public void checkServerTrusted(X509Certificate[] chain, String type) { }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new TrustManager[]{any}, new SecureRandom());
        Socket plain = new Socket();
        try {
            plain.connect(new InetSocketAddress(address, PORT), 5000);
            plain.setSoTimeout(12000); // the computer writes every 1.5 s, so this long a silence means it is gone
            SSLSocket s = (SSLSocket) tls.getSocketFactory().createSocket(plain, address, PORT, true);
            s.startHandshake();
            return s;
        } catch (IOException | RuntimeException e) { // a malformed address is a RuntimeException
            plain.close();
            throw new IOException(e);
        }
    }

    private static String fingerprintOf(SSLSocket s) throws IOException, GeneralSecurityException {
        return hex(MessageDigest.getInstance("SHA-256").digest(s.getSession().getPeerCertificates()[0].getEncoded()));
    }

    static String proof(String code, String role, String fp) throws GeneralSecurityException, IOException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(code.getBytes("UTF-8"), "HmacSHA256"));
        return hex(mac.doFinal((role + ":" + fp).getBytes("UTF-8")));
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return out.toString();
    }

    private static void writeLine(SSLSocket s, JSONObject message) throws IOException {
        s.getOutputStream().write((message + "\n").getBytes("UTF-8"));
    }

    private static void close(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException e) {
            // already gone
        }
    }
}
