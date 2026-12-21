package com.magikmagnets.app;

/*
 * Magik Print: direct Wi-Fi printing for Magik Magnets.
 *
 *  find()    finds IPP printers on the Wi-Fi (Bonjour / mDNS "_ipp._tcp"), e.g. "EPSON L3250 Series".
 *  request() sends a small IPP request (printer status, ink levels, check a job) and returns the answer.
 *  print()   prints one page: the web app sends the IPP job header (built in JavaScript) and the sheet
 *            as a JPEG at the printer's resolution; here it is turned into PWG Raster, the format IPP
 *            Everywhere / AirPrint printers print directly, and streamed to the printer. No print window.
 */

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.graphics.Matrix;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Base64;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@CapacitorPlugin(name = "MagikPrint")
public class MagikPrintPlugin extends Plugin {

    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final ExecutorService finder = Executors.newSingleThreadExecutor();

    /* ---------------- find printers on the Wi-Fi ---------------- */

    @PluginMethod
    public void find(PluginCall call) {
        final int ms = Math.max(1500, Math.min(15000, call.getInt("ms", 5000)));
        finder.execute(() -> {
            NsdManager nsd = (NsdManager) getContext().getSystemService(Context.NSD_SERVICE);
            WifiManager wm = (WifiManager) getContext().getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            WifiManager.MulticastLock lock = wm != null ? wm.createMulticastLock("magik-print") : null;
            if (lock != null) { lock.setReferenceCounted(false); lock.acquire(); }
            final List<NsdServiceInfo> found = Collections.synchronizedList(new ArrayList<>());
            NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
                @Override public void onStartDiscoveryFailed(String t, int e) { }
                @Override public void onStopDiscoveryFailed(String t, int e) { }
                @Override public void onDiscoveryStarted(String t) { }
                @Override public void onDiscoveryStopped(String t) { }
                @Override public void onServiceFound(NsdServiceInfo s) { found.add(s); }
                @Override public void onServiceLost(NsdServiceInfo s) { }
            };
            JSArray list = new JSArray();
            try {
                nsd.discoverServices("_ipp._tcp", NsdManager.PROTOCOL_DNS_SD, dl);
                Thread.sleep(ms);
                try { nsd.stopServiceDiscovery(dl); } catch (Exception ignored) { }
                Set<String> seen = new HashSet<>();
                for (NsdServiceInfo s : new ArrayList<>(found)) {
                    NsdServiceInfo r = resolve(nsd, s);
                    if (r == null) continue;
                    InetAddress a = r.getHost();
                    if (a == null) continue;
                    String host = a.getHostAddress();
                    if (host == null || host.contains(":")) continue; // IPv4 only
                    String key = host + ":" + r.getPort();
                    if (!seen.add(key)) continue;
                    Map<String, byte[]> txt = r.getAttributes();
                    JSObject o = new JSObject();
                    o.put("name", r.getServiceName());
                    o.put("host", host);
                    o.put("port", r.getPort());
                    o.put("rp", txt(txt, "rp", "ipp/print"));
                    o.put("model", txt(txt, "ty", r.getServiceName()));
                    o.put("uuid", txt(txt, "UUID", ""));
                    list.put(o);
                }
            } catch (Exception e) {
                // discovery not possible (Wi-Fi off …): return what we have
            } finally {
                if (lock != null) try { lock.release(); } catch (Exception ignored) { }
            }
            JSObject ret = new JSObject();
            ret.put("printers", list);
            call.resolve(ret);
        });
    }

    private NsdServiceInfo resolve(NsdManager nsd, NsdServiceInfo s) {
        final NsdServiceInfo[] out = {null};
        final CountDownLatch done = new CountDownLatch(1);
        try {
            nsd.resolveService(s, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo i, int e) { done.countDown(); }
                @Override public void onServiceResolved(NsdServiceInfo i) { out[0] = i; done.countDown(); }
            });
            done.await(4, TimeUnit.SECONDS);
        } catch (Exception ignored) { }
        return out[0];
    }

    private static String txt(Map<String, byte[]> m, String k, String def) {
        if (m == null) return def;
        for (Map.Entry<String, byte[]> e : m.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(k) && e.getValue() != null) {
                return new String(e.getValue(), StandardCharsets.UTF_8);
            }
        }
        return def;
    }

    /* ---------------- small IPP request (status, ink, validate) ---------------- */

    @PluginMethod
    public void request(PluginCall call) {
        final String url = call.getString("url");
        final String ipp = call.getString("ipp");
        if (url == null || ipp == null) { call.reject("url and ipp are needed"); return; }
        bg.execute(() -> {
            try {
                byte[] body = Base64.decode(ipp, Base64.DEFAULT);
                boolean tls = call.getBoolean("tls", false);
                JSObject r = post(url, body, null, 15000, tls);
                if (!tls && r.getInteger("http", 0) == 426) { r = post(url, body, null, 15000, true); tls = true; }
                r.put("tls", tls);
                call.resolve(r);
            } catch (Exception e) {
                call.reject("Printer did not answer: " + e.getClass().getSimpleName() + " " + e.getMessage());
            }
        });
    }

    /* ---------------- print one page ---------------- */

    @PluginMethod
    public void print(PluginCall call) {
        final String url = call.getString("url");
        final String ipp = call.getString("ipp");
        final String jpeg = call.getString("jpeg");
        final int w = call.getInt("w", 0), h = call.getInt("h", 0), dpi = call.getInt("dpi", 360);
        final int ptW = call.getInt("ptW", 0), ptH = call.getInt("ptH", 0), quality = call.getInt("quality", 0);
        final String mediaType = call.getString("mediaType", "");
        final String sizeName = call.getString("sizeName", "");
        final boolean tlsFirst = call.getBoolean("tls", false);
        if (url == null || ipp == null || jpeg == null || w <= 0 || h <= 0) { call.reject("Missing print data"); return; }
        bg.execute(() -> {
            Bitmap bm = null;
            try {
                byte[] img = Base64.decode(jpeg, Base64.DEFAULT);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inPreferredConfig = Bitmap.Config.ARGB_8888;
                if (Build.VERSION.SDK_INT >= 26) o.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB);
                bm = BitmapFactory.decodeByteArray(img, 0, img.length, o);
                img = null;
                if (bm == null) { call.reject("Could not read the sheet image"); return; }
                if ((bm.getWidth() > bm.getHeight()) != (w > h)) { // landscape sheet on portrait paper: turn it
                    Matrix m = new Matrix(); m.postRotate(90);
                    Bitmap r = Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
                    bm.recycle(); bm = r;
                }
                if (bm.getWidth() != w || bm.getHeight() != h) {
                    Bitmap s = Bitmap.createScaledBitmap(bm, w, h, true);
                    bm.recycle(); bm = s;
                }
                // 1) make the whole print file first, 2) send it with its size given up front
                //    (some printers drop uploads of unknown length), 3) try again if the Wi-Fi drops it
                File f = File.createTempFile("sheet", ".ipp", getContext().getCacheDir());
                try {
                    try (OutputStream fo = new BufferedOutputStream(new FileOutputStream(f), 256 * 1024)) {
                        fo.write(Base64.decode(ipp, Base64.DEFAULT));
                        writePwg(fo, bm, dpi, ptW, ptH, mediaType, quality, sizeName);
                    }
                    bm.recycle(); bm = null;
                    long total = f.length();
                    IOException last = null;
                    for (int attempt = 0; attempt < 3; attempt++) {
                        try {
                            boolean tls = tlsFirst;
                            JSObject r = post(url, null, f, 180000, tls);
                            // 426 "Upgrade Required": this printer only takes jobs over an encrypted connection
                            if (!tls && r.getInteger("http", 0) == 426) { r = post(url, null, f, 180000, true); tls = true; }
                            r.put("tls", tls);
                            r.put("bytes", total);
                            call.resolve(r);
                            return;
                        } catch (IOException e) {
                            last = e;
                            // the whole sheet reached the printer: never send it again (no double prints)
                            if (e instanceof SendError && ((SendError) e).complete) throw e;
                            try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
                        }
                    }
                    throw last;
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            } catch (OutOfMemoryError e) {
                call.reject("Not enough memory to print this sheet. Close other apps and try again.");
            } catch (Exception e) {
                call.reject("Printer did not answer: " + e.getClass().getSimpleName() + " " + e.getMessage());
            } finally {
                if (bm != null) bm.recycle();
            }
        });
    }

    /* The printer's own Wi-Fi (DIRECT-…-EPSON) or a stall router often has no internet. Android then sends app
       traffic over mobile data, which cannot reach the printer. So always talk to the printer over Wi-Fi. */
    private Network wifi() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return n;
            }
        } catch (Exception ignored) { }
        return null;
    }

    /* A small HTTP/1.1 client just for the printer. Android's built-in one gets confused when a printer sends
       "100 Continue" during a big upload, and cannot show what a printer said when it stops an upload early. */
    private JSObject post(String url, byte[] small, File file, int readMs, boolean tls) throws IOException {
        URL u = new URL(url);
        String host = u.getHost();
        int port = u.getPort() > 0 ? u.getPort() : 631;
        String path = u.getFile().isEmpty() ? "/" : u.getFile();
        long len = file != null ? file.length() : small.length;
        Network n = wifi();
        Socket sock = n != null ? n.getSocketFactory().createSocket() : new Socket();
        long sent = 0;
        try {
            sock.connect(new InetSocketAddress(host, port), 8000);
            sock.setSoTimeout(readMs);
            if (tls) { // printers use their own self-made certificate: encrypt, but do not check who signed it
                SSLSocket ssl = (SSLSocket) printerTls().createSocket(sock, host, port, true);
                ssl.setSoTimeout(readMs);
                ssl.startHandshake();
                sock = ssl;
            }
            InputStream in = new BufferedInputStream(sock.getInputStream());
            IOException writeErr = null;
            try {
                OutputStream os = new BufferedOutputStream(sock.getOutputStream(), 256 * 1024);
                os.write(("POST " + path + " HTTP/1.1\r\nHost: " + host + ":" + port + "\r\nContent-Type: application/ipp\r\n"
                        + "Accept: application/ipp\r\nContent-Length: " + len + "\r\nUser-Agent: MagikMagnets/1\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                if (file != null) {
                    try (FileInputStream fi = new FileInputStream(file)) {
                        byte[] buf = new byte[256 * 1024];
                        int k;
                        while ((k = fi.read(buf)) > 0) { os.write(buf, 0, k); sent += k; }
                    }
                } else { os.write(small); sent = len; }
                os.flush();
            } catch (IOException e) {
                writeErr = e; // the printer may have answered and closed early: try to read its answer
            }
            int code;
            Map<String, String> hdr;
            try {
                while (true) {
                    String status = line(in);
                    if (status == null) throw new IOException("no answer");
                    String[] parts = status.split(" ");
                    code = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 0;
                    hdr = new HashMap<>();
                    String h;
                    while ((h = line(in)) != null && !h.isEmpty()) {
                        int i = h.indexOf(':');
                        if (i > 0) hdr.put(h.substring(0, i).trim().toLowerCase(Locale.ROOT), h.substring(i + 1).trim());
                    }
                    if (code != 100) break; // skip "100 Continue"
                }
            } catch (IOException e) {
                IOException x = writeErr != null ? writeErr : e;
                throw new SendError(x.getClass().getSimpleName() + " " + x.getMessage() + " (sent " + (sent / 1024) + " of " + (len / 1024) + " KB)", sent >= len);
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            if ("chunked".equalsIgnoreCase(hdr.get("transfer-encoding"))) {
                while (true) {
                    String sz = line(in);
                    if (sz == null) break;
                    int semi = sz.indexOf(';');
                    int size = Integer.parseInt((semi >= 0 ? sz.substring(0, semi) : sz).trim(), 16);
                    if (size == 0) break;
                    int left = size;
                    while (left > 0) { int k = in.read(buf, 0, Math.min(buf.length, left)); if (k < 0) break; body.write(buf, 0, k); left -= k; }
                    line(in);
                }
            } else if (hdr.containsKey("content-length")) {
                int left = Integer.parseInt(hdr.get("content-length"));
                while (left > 0) { int k = in.read(buf, 0, Math.min(buf.length, left)); if (k < 0) break; body.write(buf, 0, k); left -= k; }
            } else {
                int k;
                while ((k = in.read(buf)) > 0) body.write(buf, 0, k);
            }
            byte[] b = body.toByteArray();
            JSObject r = new JSObject();
            r.put("http", code);
            r.put("status", b.length >= 4 ? ((b[2] & 0xff) << 8) | (b[3] & 0xff) : -1);
            r.put("body", Base64.encodeToString(b, Base64.NO_WRAP));
            r.put("sent", sent);
            r.put("early", writeErr != null);
            return r;
        } finally {
            try { sock.close(); } catch (Exception ignored) { }
        }
    }

    private static javax.net.ssl.SSLSocketFactory tlsFactory;
    private static synchronized javax.net.ssl.SSLSocketFactory printerTls() throws IOException {
        if (tlsFactory != null) return tlsFactory;
        try {
            TrustManager[] tm = { new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] c, String a) { }
                @Override public void checkServerTrusted(X509Certificate[] c, String a) { }
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            } };
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tm, new SecureRandom());
            tlsFactory = ctx.getSocketFactory();
            return tlsFactory;
        } catch (Exception e) {
            throw new IOException("TLS not available: " + e.getMessage());
        }
    }

    static class SendError extends IOException {
        final boolean complete;
        SendError(String m, boolean complete) { super(m); this.complete = complete; }
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    /* ---------------- PWG Raster (PWG 5102.4), 8-bit sRGB ---------------- */

    private static void u32(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 24); b[off + 1] = (byte) (v >>> 16); b[off + 2] = (byte) (v >>> 8); b[off + 3] = (byte) v;
    }

    private static void str(byte[] b, int off, String s) {
        if (s == null) return;
        byte[] x = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(x, 0, b, off, Math.min(x.length, 63));
    }

    static byte[] pwgHeader(int w, int h, int dpi, int ptW, int ptH, String mediaType, int quality, String sizeName) {
        byte[] b = new byte[1796];
        str(b, 0, "PwgRaster");
        str(b, 128, mediaType);
        u32(b, 276, dpi); u32(b, 280, dpi);      // HWResolution
        u32(b, 340, 1);                          // NumCopies
        u32(b, 352, ptW); u32(b, 356, ptH);      // PageSize (points)
        u32(b, 372, w); u32(b, 376, h);          // Width, Height (pixels)
        u32(b, 384, 8); u32(b, 388, 24); u32(b, 392, w * 3L);
        u32(b, 396, 0); u32(b, 400, 19); u32(b, 420, 3);   // chunky, sRGB, 3 colours
        u32(b, 452, 1);                          // TotalPageCount
        u32(b, 456, 1); u32(b, 460, 1);          // Cross/Feed transform
        u32(b, 480, 0xffffff);                   // AlternatePrimary (white)
        u32(b, 484, quality);                    // PrintQuality
        str(b, 1732, sizeName);                  // PageSizeName
        return b;
    }

    static void writePwg(OutputStream os, Bitmap bm, int dpi, int ptW, int ptH, String mediaType, int quality, String sizeName) throws IOException {
        int w = bm.getWidth(), h = bm.getHeight();
        os.write(new byte[]{0x52, 0x61, 0x53, 0x32}); // "RaS2"
        os.write(pwgHeader(w, h, dpi, ptW, ptH, mediaType, quality, sizeName));
        int[] line = new int[w], next = new int[w];
        ByteArrayOutputStream buf = new ByteArrayOutputStream(w * 4 + 16);
        int y = 0;
        while (y < h) {
            bm.getPixels(line, 0, w, 0, y, w, 1);
            int rep = 0;
            while (y + rep + 1 < h && rep < 255) {
                bm.getPixels(next, 0, w, 0, y + rep + 1, w, 1);
                if (Arrays.equals(line, next)) rep++; else break;
            }
            buf.reset();
            buf.write(rep);
            encodeLine(line, w, buf);
            buf.writeTo(os);
            y += rep + 1;
        }
    }

    // runs of equal pixels (max 128) or literal pixels (max 128); 3 bytes R,G,B per pixel
    static void encodeLine(int[] px, int n, ByteArrayOutputStream out) {
        int i = 0;
        while (i < n) {
            if (i + 1 < n && (px[i] & 0xffffff) == (px[i + 1] & 0xffffff)) {
                int r = 2;
                while (i + r < n && r < 128 && (px[i + r] & 0xffffff) == (px[i] & 0xffffff)) r++;
                out.write(r - 1);
                rgb(out, px[i]);
                i += r;
            } else {
                int r = 1;
                while (i + r < n && r < 128 && !(i + r + 1 < n && (px[i + r] & 0xffffff) == (px[i + r + 1] & 0xffffff))) r++;
                out.write(r == 1 ? 0 : 257 - r);
                for (int k = 0; k < r; k++) rgb(out, px[i + k]);
                i += r;
            }
        }
    }

    private static void rgb(ByteArrayOutputStream out, int p) {
        out.write((p >> 16) & 0xff);
        out.write((p >> 8) & 0xff);
        out.write(p & 0xff);
    }
}
