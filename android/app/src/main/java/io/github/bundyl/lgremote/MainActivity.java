package io.github.bundyl.lgremote;

import android.app.Activity;
import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.ConnectionSpec;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public class MainActivity extends Activity {
    private WebView web;
    private OkHttpClient http;
    private final Map<String, WebSocket> sockets = new ConcurrentHashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newCachedThreadPool();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xFF0E0F12);
        getWindow().setNavigationBarColor(0xFF0E0F12);

        http = buildClient();

        web = new WebView(this);
        web.setBackgroundColor(0xFF0E0F12);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(true);
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.evaluateJavascript("window.__resume&&window.__resume()", null);
    }

    @Override
    public void onBackPressed() {
        // The phone's back gesture should not close the remote by accident.
        moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        for (WebSocket ws : sockets.values()) ws.cancel();
        sockets.clear();
        pool.shutdownNow();
        super.onDestroy();
    }

    /** The TV presents its own self-signed certificate on port 3001, so accept it. Local network only. */
    private static OkHttpClient buildClient() {
        try {
            X509TrustManager trustAll = new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            };
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{trustAll}, new SecureRandom());
            return new OkHttpClient.Builder()
                    .sslSocketFactory(ctx.getSocketFactory(), trustAll)
                    .hostnameVerifier((host, session) -> true)
                    .connectionSpecs(Arrays.asList(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
                    .connectTimeout(4, TimeUnit.SECONDS)
                    .readTimeout(0, TimeUnit.SECONDS)
                    .pingInterval(20, TimeUnit.SECONDS)
                    .build();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void emit(String id, String event, String data) {
        final String js = "window.__ns&&window.__ns(" + JSONObject.quote(id) + "," + JSONObject.quote(event) + ","
                + (data == null ? "null" : JSONObject.quote(data)) + ")";
        main.post(() -> { if (web != null) web.evaluateJavascript(js, null); });
    }

    private void callJs(String fn, String jsonArg) {
        final String js = "window." + fn + "&&window." + fn + "(" + jsonArg + ")";
        main.post(() -> { if (web != null) web.evaluateJavascript(js, null); });
    }

    private static boolean isPrivate(Inet4Address a) {
        return a.isSiteLocalAddress() && !a.isLoopbackAddress();
    }

    private static List<Inet4Address> localAddresses() {
        List<Inet4Address> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && isPrivate((Inet4Address) a)) out.add((Inet4Address) a);
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static String header(String msg, String name) {
        Matcher m = Pattern.compile("(?im)^" + name + ":\\s*(.+?)\\s*$").matcher(msg);
        return m.find() ? m.group(1) : null;
    }

    private static String friendlyName(String location) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(location).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) > 0 && buf.size() < 65536) buf.write(b, 0, n);
                Matcher m = Pattern.compile("<friendlyName>(.*?)</friendlyName>", Pattern.DOTALL)
                        .matcher(buf.toString("UTF-8"));
                if (m.find()) return m.group(1).trim();
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** SSDP search for LG webOS TVs, plus a quick port-3001 sweep of each local /24 (multicast is unreliable on hotspots). */
    private JSONArray discover() {
        final Map<String, String> found = new ConcurrentHashMap<>();
        final Map<String, Boolean> sure = new ConcurrentHashMap<>();
        List<Inet4Address> locals = localAddresses();
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        WifiManager.MulticastLock lock = null;
        try {
            if (wifi != null) { lock = wifi.createMulticastLock("lgremote"); lock.setReferenceCounted(false); lock.acquire(); }
        } catch (Exception ignored) {}

        ExecutorService work = Executors.newFixedThreadPool(64);
        final long deadline = System.currentTimeMillis() + 3500;

        // SSDP on every local interface address
        for (final Inet4Address local : locals) {
            work.submit(() -> {
                try (DatagramSocket sock = new DatagramSocket(new InetSocketAddress(local, 0))) {
                    sock.setSoTimeout(400);
                    String[] targets = {"urn:lge-com:service:webos-second-screen:1", "urn:dial-multiscreen-org:service:dial:1"};
                    InetAddress group = InetAddress.getByName("239.255.255.250");
                    for (int round = 0; round < 2; round++) {
                        for (String st : targets) {
                            String q = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: " + st + "\r\n\r\n";
                            byte[] b = q.getBytes(StandardCharsets.US_ASCII);
                            sock.send(new DatagramPacket(b, b.length, group, 1900));
                        }
                    }
                    byte[] buf = new byte[2048];
                    while (System.currentTimeMillis() < deadline) {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        try { sock.receive(p); } catch (java.net.SocketTimeoutException t) { continue; }
                        String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                        String lower = msg.toLowerCase();
                        if (!lower.contains("webos") && !lower.contains("lge") && !lower.contains("lg electronics")) continue;
                        String ip = p.getAddress().getHostAddress();
                        sure.put(ip, true);
                        if (!found.containsKey(ip)) {
                            found.put(ip, "LG TV");
                            String loc = header(msg, "LOCATION");
                            if (loc != null) {
                                String name = friendlyName(loc);
                                if (name != null && !name.isEmpty()) found.put(ip, name);
                            }
                        }
                    }
                } catch (Exception ignored) {}
            });
        }

        // Port sweep: LG webOS listens on 3001 (and 3000 on older sets)
        for (Inet4Address local : locals) {
            byte[] me = local.getAddress();
            for (int h = 1; h < 255; h++) {
                if ((me[3] & 0xFF) == h) continue;
                final String ip = (me[0] & 0xFF) + "." + (me[1] & 0xFF) + "." + (me[2] & 0xFF) + "." + h;
                work.submit(() -> {
                    for (int port : new int[]{3001, 3000}) {
                        try (Socket s = new Socket()) {
                            s.connect(new InetSocketAddress(ip, port), 400);
                            found.putIfAbsent(ip, "TV");
                            return;
                        } catch (Exception ignored) {}
                    }
                });
            }
        }

        work.shutdown();
        try { work.awaitTermination(6, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        work.shutdownNow();
        if (lock != null) try { lock.release(); } catch (Exception ignored) {}

        JSONArray out = new JSONArray();
        for (Map.Entry<String, String> e : found.entrySet()) {
            try {
                JSONObject o = new JSONObject();
                o.put("ip", e.getKey());
                o.put("name", e.getValue());
                o.put("lg", sure.containsKey(e.getKey()));
                out.put(o);
            } catch (Exception ignored) {}
        }
        return out;
    }

    private void wake(String mac) {
        String hex = mac.replaceAll("[^0-9A-Fa-f]", "");
        if (hex.length() != 12) return;
        byte[] m = new byte[6];
        for (int i = 0; i < 6; i++) m[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        byte[] pkt = new byte[6 + 16 * 6];
        for (int i = 0; i < 6; i++) pkt[i] = (byte) 0xFF;
        for (int i = 6; i < pkt.length; i += 6) System.arraycopy(m, 0, pkt, i, 6);

        List<String> targets = new ArrayList<>();
        targets.add("255.255.255.255");
        for (Inet4Address a : localAddresses()) {
            byte[] b = a.getAddress();
            targets.add((b[0] & 0xFF) + "." + (b[1] & 0xFF) + "." + (b[2] & 0xFF) + ".255");
        }
        for (int round = 0; round < 3; round++) {
            for (String t : targets) {
                for (int port : new int[]{9, 7}) {
                    try (DatagramSocket s = new DatagramSocket()) {
                        s.setBroadcast(true);
                        s.send(new DatagramPacket(pkt, pkt.length, InetAddress.getByName(t), port));
                    } catch (Exception ignored) {}
                }
            }
            try { Thread.sleep(150); } catch (InterruptedException ignored) {}
        }
    }

    private class Bridge {
        @JavascriptInterface
        public void open(final String id, final String url) {
            Request req;
            try { req = new Request.Builder().url(url).build(); }
            catch (Exception e) { emit(id, "close", "bad url"); return; }
            WebSocket ws = http.newWebSocket(req, new WebSocketListener() {
                @Override public void onOpen(WebSocket w, Response r) { emit(id, "open", null); }
                @Override public void onMessage(WebSocket w, String text) { emit(id, "message", text); }
                @Override public void onClosing(WebSocket w, int code, String reason) { w.close(1000, null); }
                @Override public void onClosed(WebSocket w, int code, String reason) { sockets.remove(id); emit(id, "close", reason); }
                @Override public void onFailure(WebSocket w, Throwable t, Response r) {
                    sockets.remove(id);
                    emit(id, "close", t == null ? "failed" : String.valueOf(t.getMessage()));
                }
            });
            sockets.put(id, ws);
        }

        @JavascriptInterface
        public void send(String id, String text) {
            WebSocket ws = sockets.get(id);
            if (ws != null) ws.send(text);
        }

        @JavascriptInterface
        public void close(String id) {
            WebSocket ws = sockets.remove(id);
            if (ws != null && !ws.close(1000, null)) ws.cancel();
        }

        @JavascriptInterface
        public void discover() {
            pool.submit(() -> callJs("__found", MainActivity.this.discover().toString()));
        }

        @JavascriptInterface
        public void wol(final String mac) {
            pool.submit(() -> wake(mac));
        }
    }
}
