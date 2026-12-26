package io.github.instantbook.ambient;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.DownloadManager;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Process;
import android.os.SystemClock;
import android.content.ContentUris;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import android.webkit.CookieManager;
import android.webkit.MimeTypeMap;
import android.webkit.WebResourceResponse;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.WebResourceResponse;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;
import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import android.webkit.WebResourceRequest;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.webkit.WebChromeClient;
import android.webkit.ConsoleMessage;
import android.util.Log;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.net.http.SslError;
import android.webkit.SslErrorHandler;
import android.webkit.RenderProcessGoneDetail;

/**
 * A deliberately thin WebView host for AMBIENT.
 *
 * Why this exists: the Pocket TV's stock browser (com.tcl.browser) drives
 * pages with a virtual mouse cursor and never forwards D-pad presses to the
 * page, so none of AMBIENT's keyboard navigation was reachable on the
 * device. That browser exposes no settings activity, so the cursor cannot
 * be turned off. A WebView delivers DPAD_* to the page as ordinary
 * ArrowLeft/ArrowRight/Enter key events, which is exactly what the cockpit
 * shell already listens for.
 *
 * Everything else stays on GitHub Pages - this is a shell, not a fork, so
 * `git push` remains the whole deploy process and this APK should rarely
 * need reinstalling.
 */
public class MainActivity extends Activity {

    private static final String URL = "https://instantbook.github.io/AMBIENT/";

    /** Baked in at build time from app/worker.url, which is gitignored, so
     *  the endpoint never lands in the public repo. Empty when unset. */
    private static final String WORKER_URL = BuildLocal.WORKER;

    /** A quick second BACK returns to AMBIENT from a launched site. It is
     *  deliberately NOT an exit gesture any more - see onKeyDown. */
    private static final long EXIT_WINDOW_MS = 2000L;

    private static final String TAG = "Ambient";

    /* ---- motion ----
     * The page cannot reach these itself: this box publishes only the
     * UNCALIBRATED accelerometer and gyroscope, and Chromium's
     * DeviceMotionEvent binds the calibrated ones. Confirmed empirically -
     * a test page saw zero events while a native app's air-mouse worked.
     *
     * Polled rather than pushed. Pushing would mean evaluateJavascript
     * from the sensor callback at 50Hz; the page asks once per animation
     * frame instead, which is one JNI call a frame.
     */
    private SensorManager sensors = null;
    private Sensor accelSensor = null, gyroSensor = null;
    private volatile float ax = 0, ay = 0, az = 0;
    private volatile float gx = 0, gy = 0, gz = 0;
    private volatile long motionAt = 0;
    private boolean motionOn = false;

    private final SensorEventListener motionListener =
            new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent e) {
            final int t = e.sensor.getType();
            if (t == Sensor.TYPE_ACCELEROMETER
                    || t == 35 /* ACCELEROMETER_UNCALIBRATED */) {
                ax = e.values[0]; ay = e.values[1]; az = e.values[2];
            } else if (t == Sensor.TYPE_GYROSCOPE
                    || t == Sensor.TYPE_GYROSCOPE_UNCALIBRATED) {
                /* An UNCALIBRATED gyro returns the rate in values[0..2]
                   and its own estimate of the drift in values[3..5]. The
                   documented way to use it is to subtract the second from
                   the first; ignoring it leaves a standing offset that a
                   consumer then has to rediscover for itself. Measured
                   here: rate ~0.02 with a drift estimate of ~0.01, so it
                   is half the signal at rest. */
                if (t == Sensor.TYPE_GYROSCOPE_UNCALIBRATED
                        && e.values.length >= 6) {
                    gx = e.values[0] - e.values[3];
                    gy = e.values[1] - e.values[4];
                    gz = e.values[2] - e.values[5];
                } else {
                    gx = e.values[0]; gy = e.values[1]; gz = e.values[2];
                }
            }
            motionAt = System.currentTimeMillis();
        }
        @Override
        public void onAccuracyChanged(Sensor s2, int acc) {}
    };

    /** Prefer a calibrated sensor; fall back to the uncalibrated one. */
    private Sensor pickSensor(int calibrated, int uncalibrated) {
        if (sensors == null) return null;
        Sensor s2 = sensors.getDefaultSensor(calibrated);
        if (s2 == null) s2 = sensors.getDefaultSensor(uncalibrated);
        return s2;
    }

    private void motionEnable(boolean on) {
        if (sensors == null) {
            try {
                sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
                accelSensor = pickSensor(Sensor.TYPE_ACCELEROMETER, 35);
                gyroSensor = pickSensor(Sensor.TYPE_GYROSCOPE,
                        Sensor.TYPE_GYROSCOPE_UNCALIBRATED);
            } catch (Throwable t) { return; }
        }
        if (on == motionOn) return;
        try {
            if (on) {
                /* GAME is ~50Hz: enough for a cursor, far below the 833Hz
                   these can do, and the difference is battery. */
                if (accelSensor != null) sensors.registerListener(
                        motionListener, accelSensor,
                        SensorManager.SENSOR_DELAY_GAME);
                if (gyroSensor != null) sensors.registerListener(
                        motionListener, gyroSensor,
                        SensorManager.SENSOR_DELAY_GAME);
            } else {
                sensors.unregisterListener(motionListener);
            }
            motionOn = on;
        } catch (Throwable t) { /* leave it off */ }
    }
    private WebView web;
    /** Holds the WebView and, over it, the native video layer. */
    private FrameLayout root;
    private NativeVideo nv;
    private Net net;
    private long lastBackAt = 0L;
    private boolean backWasLong = false;
    /** When OK was last pressed on the remote. tapAt() is gated on it,
     *  so a page cannot synthesise trusted touches on itself. */
    private volatile long okKeyAt = 0;
    /** OK is physically down right now. Gates dragStart/dragMove. */
    private volatile boolean okDownNow = false;
    private int pageGen = 0;     // which page load a delayed hook belongs to
    /** The VR drag's finger, touched only on the UI thread. */
    private boolean dragging = false;
    private long dragDownAt = 0;
    private float dragX = 0, dragY = 0;

    private void endDrag() {
        if (!dragging) return;
        dragging = false;
        touch(dragDownAt, SystemClock.uptimeMillis(),
                MotionEvent.ACTION_UP, dragX, dragY);
    }

    /**
     * Bridge for the things a web page cannot see: the device's memory and
     * this process's CPU time, plus the Worker URL so a wiped localStorage
     * does not mean retyping it on a TV keyboard.
     *
     * The interface stays attached but REFUSES TO ANSWER off-site. Adding
     * and removing it per navigation looked tidier but does not work:
     * Android only exposes an interface from the next page load, so
     * re-adding it in onPageStarted was too late for the load in progress
     * and the card came back from a launched site reading "host only".
     * A volatile flag set on the UI thread is both correct and thread-safe,
     * since these methods run on a binder thread where touching the WebView
     * would not be.
     */
    public class Host {
        private long lastCpuMs = 0L, lastWallMs = 0L;

        @JavascriptInterface
        public String worker() { return atAmbient ? WORKER_URL : ""; }

        /**
         * Panel backlight, 0..1. A web page has no brightness API at all, so
         * dimming from JS can only darken what is drawn - which helps on an
         * OLED but still runs the panel at full power. This lowers the panel
         * itself, which is where the battery actually goes when the glasses
         * are being used to listen rather than to watch.
         *
         * Window-scoped on purpose: it reverts the moment AMBIENT loses
         * focus, so a dimmed dashboard can never leave the whole device dark
         * with no obvious way back. Values are clamped above zero for the
         * same reason - 0.0f on some panels is indistinguishable from off.
         */
        @JavascriptInterface
        public void setBrightness(final float v) {
            if (!atAmbient) return;
            final float b = v < 0.01f ? 0.01f : (v > 1f ? 1f : v);
            runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        android.view.WindowManager.LayoutParams lp =
                                getWindow().getAttributes();
                        lp.screenBrightness = b;
                        getWindow().setAttributes(lp);
                    } catch (Throwable ignored) {}
                }
            });
        }

        /**
         * [{id,name,dir}] from MediaStore.
         *
         * Walking the filesystem directly could not see the microSD at all -
         * an ordinary app gets no read access to a removable volume even with
         * All-files granted, so a card full of music looked empty. MediaStore
         * indexes every volume, needs only READ_EXTERNAL_STORAGE, and hands
         * back real tags, so tracks show as "Learning To Fly / Pink Floyd"
         * rather than 02_Pink_Floyd_-_Learning_To_Fly_(A_Momentary...).mp3.
         */
        @JavascriptInterface
        public String listMedia() {
            if (!atAmbient) return "[]";
            StringBuilder b = new StringBuilder("[");
            Cursor c = null;
            try {
                Uri uri = MediaStore.Audio.Media.getContentUri("external");
                c = getContentResolver().query(uri, new String[]{
                        MediaStore.Audio.Media._ID,
                        MediaStore.Audio.Media.TITLE,
                        MediaStore.Audio.Media.ARTIST,
                        MediaStore.Audio.Media.ALBUM,
                        // Where the file lives is the only durable way to
                        // tell one part of the collection from another:
                        // the tags were romanised, so the Greek titles are
                        // in Latin script now and read as English.
                        MediaStore.Audio.Media.RELATIVE_PATH},
                        MediaStore.Audio.Media.IS_MUSIC + "!=0", null,
                        MediaStore.Audio.Media.ARTIST + "," +
                        MediaStore.Audio.Media.ALBUM + "," +
                        MediaStore.Audio.Media.TRACK);
                boolean first = true;
                int n = 0;
                // 500 was an arbitrary guard that became a silent ceiling:
                // a real library hits it and the rest of the collection is
                // simply invisible, with nothing on screen to say so.
                while (c != null && c.moveToNext() && n < 20000) {
                    n++;
                    if (!first) b.append(",");
                    first = false;
                    String artist = c.getString(2);
                    if (artist == null || "<unknown>".equals(artist))
                        artist = c.getString(3);
                    String album = c.getString(3);
                    b.append("{\"id\":").append(c.getLong(0))
                     .append(",\"name\":\"").append(jesc(String.valueOf(c.getString(1))))
                     .append("\",\"dir\":\"").append(jesc(artist == null ? "" : artist))
                     .append("\",\"album\":\"").append(jesc(album == null ? "" : album))
                     .append("\",\"path\":\"").append(jesc(
                        c.getString(4) == null ? "" : c.getString(4)))
                     .append("\"}");
                }
            } catch (Throwable t) {
                // permission missing or provider unavailable - report nothing
                // rather than a half list, and let the card explain itself
            } finally {
                try { if (c != null) c.close(); } catch (Throwable ignored) {}
            }
            return b.append("]").toString();
        }

        /**
         * Queue an episode. DownloadManager rather than our own thread: it
         * survives the app being killed, retries across a dropped
         * connection and resumes - which matters when one episode is
         * 60-100MB over house wifi and the box is a TV appliance people
         * turn off mid-download.
         *
         * The destination is load-bearing. Files land in the public
         * Podcasts directory, so MediaStore classifies them IS_PODCAST=1
         * and IS_MUSIC=0 by path - which means listMedia()'s existing
         * "IS_MUSIC != 0" filter keeps them out of the 8000-track music
         * library for free. Writing them under Music/ would mix a podcast
         * back-catalogue into the artist list.
         *
         * Internal storage, never the microSD: an ordinary app cannot write
         * a removable volume at all (see listMedia).
         */
        @JavascriptInterface
        public String podcastDownload(String url, String name) {
            if (!atAmbient) return "";
            try {
                String safe = String.valueOf(name)
                        .replaceAll("[^A-Za-z0-9 ._-]", "_").trim();
                if (safe.length() > 80) safe = safe.substring(0, 80);
                if (safe.isEmpty()) safe = "episode";
                if (!safe.toLowerCase().endsWith(".mp3")) safe += ".mp3";
                DownloadManager dm = (DownloadManager)
                        getSystemService(Context.DOWNLOAD_SERVICE);
                DownloadManager.Request rq =
                        new DownloadManager.Request(Uri.parse(url));
                rq.setTitle(safe);
                rq.setDestinationInExternalPublicDir(
                        Environment.DIRECTORY_PODCASTS, "AMBIENT/" + safe);
                rq.setNotificationVisibility(DownloadManager.Request
                        .VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                rq.setAllowedOverRoaming(false);
                return String.valueOf(dm.enqueue(rq));
            } catch (Throwable t) { return ""; }
        }

        /** [{name,pct}] for whatever is downloading right now. */
        @JavascriptInterface
        public String podcastActive() {
            if (!atAmbient) return "[]";
            StringBuilder b = new StringBuilder("[");
            Cursor c = null;
            try {
                DownloadManager dm = (DownloadManager)
                        getSystemService(Context.DOWNLOAD_SERVICE);
                DownloadManager.Query q = new DownloadManager.Query();
                q.setFilterByStatus(DownloadManager.STATUS_RUNNING
                        | DownloadManager.STATUS_PENDING
                        | DownloadManager.STATUS_PAUSED);
                c = dm.query(q);
                boolean first = true;
                while (c != null && c.moveToNext()) {
                    long so = c.getLong(c.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                    long tot = c.getLong(c.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                    String ttl = c.getString(c.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_TITLE));
                    if (!first) b.append(",");
                    first = false;
                    b.append("{\"name\":\"").append(jesc(ttl == null ? "" : ttl))
                     .append("\",\"pct\":")
                     .append(tot > 0 ? (int) (so * 100 / tot) : 0)
                     .append("}");
                }
            } catch (Throwable t) { /* report nothing rather than half */ }
            finally { try { if (c != null) c.close(); } catch (Throwable ig) {} }
            return b.append("]").toString();
        }

        /** [{id,name,show,dur,bytes}] - episodes already on the device. */
        @JavascriptInterface
        public String listPodcasts() {
            if (!atAmbient) return "[]";
            StringBuilder b = new StringBuilder("[");
            Cursor c = null;
            try {
                c = getContentResolver().query(
                    MediaStore.Audio.Media.getContentUri("external"),
                    new String[]{
                        MediaStore.Audio.Media._ID,
                        MediaStore.Audio.Media.TITLE,
                        MediaStore.Audio.Media.ALBUM,
                        MediaStore.Audio.Media.DURATION,
                        MediaStore.Audio.Media.SIZE,
                        // The FILENAME, which we chose - TITLE comes from
                        // the ID3 tag and is whatever the publisher wrote,
                        // so it cannot be matched back to a feed entry.
                        MediaStore.Audio.Media.DISPLAY_NAME},
                    MediaStore.Audio.Media.IS_PODCAST + "!=0", null,
                    MediaStore.Audio.Media.DATE_ADDED + " DESC");
                boolean first = true;
                while (c != null && c.moveToNext()) {
                    if (!first) b.append(",");
                    first = false;
                    b.append("{\"id\":").append(c.getLong(0))
                     .append(",\"name\":\"")
                     .append(jesc(String.valueOf(c.getString(1))))
                     .append("\",\"show\":\"")
                     .append(jesc(c.getString(2) == null ? "" : c.getString(2)))
                     .append("\",\"dur\":").append(c.getLong(3))
                     .append(",\"bytes\":").append(c.getLong(4))
                     .append(",\"file\":\"")
                     .append(jesc(c.getString(5) == null ? "" : c.getString(5)))
                     .append("\"}");
                }
            } catch (Throwable t) { /* permission or provider gone */ }
            finally { try { if (c != null) c.close(); } catch (Throwable ig) {} }
            return b.append("]").toString();
        }

        /**
         * Delete a downloaded episode. The FILE goes first, by path: the
         * rows belong to DownloadManager rather than to us, so asking the
         * resolver to delete one can be refused - but All-files access lets
         * the file itself go. The index entry is then dropped best-effort,
         * because a card listing an episode that is no longer there is
         * worse than one that briefly does not list one that is.
         */
        @JavascriptInterface
        public boolean podcastDelete(long id) {
            if (!atAmbient) return false;
            Cursor c = null;
            try {
                Uri one = ContentUris.withAppendedId(
                    MediaStore.Audio.Media.getContentUri("external"), id);
                String path = null;
                c = getContentResolver().query(one,
                    new String[]{MediaStore.Audio.Media.DATA},
                    null, null, null);
                if (c != null && c.moveToFirst()) path = c.getString(0);
                boolean gone = false;
                if (path != null) {
                    try { gone = new File(path).delete(); }
                    catch (Throwable ignored) {}
                }
                try { getContentResolver().delete(one, null, null); }
                catch (Throwable ignored) {}
                return gone;
            } catch (Throwable t) { return false; }
            finally { try { if (c != null) c.close(); } catch (Throwable ig) {} }
        }

        /**
         * Hand a stream URL to whatever on this device can play it.
         *
         * Live TV is ~97% HLS, which Chromium does not decode, and a fifth
         * of the catalogue is plain http, which an https page may not load
         * at all. Both walls vanish if the platform player takes it - the
         * same move VIDEO already makes for a file the cockpit cannot
         * decode. AMBIENT is the tuner; something else is the screen.
         *
         * Two attempts, because players advertise themselves
         * inconsistently: the precise HLS type first, then a generic
         * video/* for the ones that only registered for that.
         */
        @JavascriptInterface
        public boolean openUrl(String url) {
            if (!atAmbient || url == null || url.isEmpty()) return false;
            final Uri u;
            try { u = Uri.parse(url); } catch (Throwable t) { return false; }
            String[] types = { "application/x-mpegURL", "video/*" };
            for (String type : types) {
                try {
                    android.content.Intent i = new android.content.Intent(
                            android.content.Intent.ACTION_VIEW);
                    i.setDataAndType(u, type);
                    i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                    return true;
                } catch (Throwable ignored) { /* try the next type */ }
            }
            return false;
        }

        /**
         * Playlists the user has dropped in AMBIENT/docs.
         *
         * A curated channel list is worth more than the public index - it
         * is the record of what actually works - but this repo is public,
         * so it must not live in it. Internal storage keeps it private and
         * keeps it readable with no network at all, which matters on a box
         * that loses wifi.
         */
        @JavascriptInterface
        public String listDocs() {
            if (!atAmbient) return "[]";
            StringBuilder b = new StringBuilder("[");
            try {
                File dir = new File(Environment.getExternalStorageDirectory(),
                        "AMBIENT/docs");
                File[] fs = dir.listFiles();
                boolean first = true;
                if (fs != null) for (File f : fs) {
                    String n = f.getName().toLowerCase();
                    if (!n.endsWith(".m3u") && !n.endsWith(".m3u8")) continue;
                    if (!first) b.append(",");
                    first = false;
                    b.append("{\"name\":\"").append(jesc(f.getName()))
                     .append("\",\"bytes\":").append(f.length()).append("}");
                }
            } catch (Throwable t) { /* no folder yet is not an error */ }
            return b.append("]").toString();
        }

        /** One of those files, by bare name. */
        @JavascriptInterface
        public String readDoc(String name) {
            if (!atAmbient || name == null || name.isEmpty()) return "";
            /* A bare filename in one directory - never a path. Without this
               the bridge would read anything on the device that the page
               cared to ask for. */
            if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                    || name.contains("..")) return "";
            java.io.FileInputStream in = null;
            try {
                File f = new File(new File(
                        Environment.getExternalStorageDirectory(),
                        "AMBIENT/docs"), name);
                if (!f.isFile() || f.length() > 2000000) return "";
                byte[] buf = new byte[(int) f.length()];
                in = new java.io.FileInputStream(f);
                int n = 0, r;
                while (n < buf.length
                        && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
                return new String(buf, 0, n, "UTF-8");
            } catch (Throwable t) {
                return "";
            } finally {
                try { if (in != null) in.close(); } catch (Throwable ig) {}
            }
        }

        /* ---- books ----
         * AMBIENT/books on INTERNAL storage. Not the microSD: an ordinary
         * app cannot read a removable volume at all, which is the same
         * wall MUSIC hit and why it goes through MediaStore instead.
         */
        private File booksDir() {
            return new File(Environment.getExternalStorageDirectory(),
                    "AMBIENT/books");
        }

        @JavascriptInterface
        public String listBooks() {
            if (!atAmbient) return "[]";
            StringBuilder b = new StringBuilder("[");
            try {
                File[] fs = booksDir().listFiles();
                boolean first = true;
                if (fs != null) for (File f : fs) {
                    String n = f.getName(), l = n.toLowerCase();
                    String kind = l.endsWith(".txt") || l.endsWith(".md")
                            ? "text"
                            : l.endsWith(".epub") ? "epub"
                            : l.endsWith(".pdf") ? "pdf" : null;
                    if (kind == null) continue;
                    if (!first) b.append(",");
                    first = false;
                    b.append("{\"name\":\"").append(jesc(n))
                     .append("\",\"kind\":\"").append(kind)
                     .append("\",\"bytes\":").append(f.length()).append("}");
                }
            } catch (Throwable t) { /* no folder yet is not an error */ }
            return b.append("]").toString();
        }

        /** A bare filename inside that one directory - never a path. */
        private File bookFile(String name) {
            if (name == null || name.isEmpty()) return null;
            if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                    || name.contains("..")) return null;
            File f = new File(booksDir(), name);
            return f.isFile() ? f : null;
        }

        /**
         * The whole book as plain text.
         *
         * .txt is read as-is. .epub is a ZIP of XHTML, so it is unzipped
         * here with java.util.zip - no dependency, which matters in a
         * project with no build system - the spine read out of the OPF so
         * the chapters arrive in the author's order rather than the zip's,
         * and the markup flattened. Doing this in Java rather than the page
         * keeps a 350KB archive off the JS bridge.
         */
        @JavascriptInterface
        public String readBook(String name) {
            if (!atAmbient) return "";
            File f = bookFile(name);
            if (f == null || f.length() > 8000000) return "";
            String low = name.toLowerCase();
            try {
                if (low.endsWith(".txt") || low.endsWith(".md"))
                    return readAll(new java.io.FileInputStream(f),
                                   (int) f.length());
                if (low.endsWith(".epub")) return epubText(f);
            } catch (Throwable t) { /* fall through to empty */ }
            return "";
        }

        private String readAll(java.io.InputStream in, int hint)
                throws java.io.IOException {
            try {
                java.io.ByteArrayOutputStream bo =
                        new java.io.ByteArrayOutputStream(
                                Math.max(1024, hint));
                byte[] buf = new byte[65536];
                int r;
                while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
                return new String(bo.toByteArray(), "UTF-8");
            } finally {
                try { in.close(); } catch (Throwable ig) {}
            }
        }

        private String epubText(File f) {
            java.util.zip.ZipFile z = null;
            try {
                z = new java.util.zip.ZipFile(f);
                /* container.xml names the OPF; the OPF names the order */
                String opf = null;
                java.util.zip.ZipEntry ce =
                        z.getEntry("META-INF/container.xml");
                if (ce != null) {
                    String c = readAll(z.getInputStream(ce), 512);
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("full-path=\"([^\"]+)\"").matcher(c);
                    if (m.find()) opf = m.group(1);
                }
                if (opf == null) return "";
                String base = opf.contains("/")
                        ? opf.substring(0, opf.lastIndexOf('/') + 1) : "";
                String x = readAll(z.getInputStream(z.getEntry(opf)), 4096);

                java.util.HashMap<String, String> href =
                        new java.util.HashMap<String, String>();
                java.util.regex.Matcher im = java.util.regex.Pattern.compile(
                        "<item\\b[^>]*>").matcher(x);
                while (im.find()) {
                    String tag = im.group();
                    String id = attr(tag, "id"), hr = attr(tag, "href");
                    if (id != null && hr != null) href.put(id, hr);
                }
                StringBuilder out = new StringBuilder();
                java.util.regex.Matcher sm = java.util.regex.Pattern.compile(
                        "<itemref\\b[^>]*>").matcher(x);
                while (sm.find() && out.length() < 4000000) {
                    String id = attr(sm.group(), "idref");
                    if (id == null) continue;
                    String hr = href.get(id);
                    if (hr == null) continue;
                    java.util.zip.ZipEntry e = z.getEntry(base + hr);
                    if (e == null) e = z.getEntry(hr);
                    if (e == null) continue;
                    out.append(flatten(readAll(z.getInputStream(e),
                            (int) e.getSize()))).append("\n\n");
                }
                return out.toString();
            } catch (Throwable t) {
                return "";
            } finally {
                try { if (z != null) z.close(); } catch (Throwable ig) {}
            }
        }

        private String attr(String tag, String key) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile(key + "=\"([^\"]*)\"").matcher(tag);
            return m.find() ? m.group(1) : null;
        }

        /** XHTML to readable text: block tags become breaks, the rest go. */
        private String flatten(String h) {
            String t = h;
            t = t.replaceAll("(?is)<(script|style|head)[^>]*>.*?</\\1>", " ");
            t = t.replaceAll("(?i)<(br|/p|/div|/h[1-6]|/li|/tr)[^>]*>",
                             "\n");
            t = t.replaceAll("(?i)<(p|div|h[1-6]|li|tr)\\b[^>]*>", "\n");
            /* A cell end is a GAP, not a line break: rows already break on
               </tr>, and breaking on </td> too would split a two-column
               contents table into alternating numerals and titles. Without
               this a row welded together as "IVenice in Venice", which is
               what "just numbers and roman numerals" actually was. */
            t = t.replaceAll("(?i)</t[dh]>", " ");
            t = t.replaceAll("<[^>]*>", "");
            t = t.replace("&nbsp;", " ").replace("&mdash;", "—")
                 .replace("&ndash;", "–").replace("&hellip;", "…")
                 .replace("&lsquo;", "‘").replace("&rsquo;", "’")
                 .replace("&ldquo;", "“").replace("&rdquo;", "”")
                 .replace("&quot;", "\"").replace("&#39;", "'")
                 .replace("&lt;", "<").replace("&gt;", ">")
                 .replace("&amp;", "&");
            t = t.replaceAll("[ \\t]+", " ");
            t = t.replaceAll("\n[ \\t]+", "\n");
            t = t.replaceAll("\n{3,}", "\n\n");
            return t.trim();
        }

        /* The spine, cached: a page turn must not re-parse the OPF of a
           1834-entry archive every time. Keyed on name and length, so a
           replaced file is re-read rather than served stale. */
        private String spineKey = null;
        private java.util.ArrayList<String> spineList = null;

        private java.util.ArrayList<String> epubSpine(File f) {
            String key = f.getName() + ":" + f.length();
            if (key.equals(spineKey) && spineList != null) return spineList;
            java.util.ArrayList<String> out =
                    new java.util.ArrayList<String>();
            java.util.zip.ZipFile z = null;
            try {
                z = new java.util.zip.ZipFile(f);
                String opf = null;
                java.util.zip.ZipEntry ce =
                        z.getEntry("META-INF/container.xml");
                if (ce != null) {
                    String c = readAll(z.getInputStream(ce), 512);
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("full-path=\"([^\"]+)\"").matcher(c);
                    if (m.find()) opf = m.group(1);
                }
                if (opf == null) return out;
                String base = opf.contains("/")
                        ? opf.substring(0, opf.lastIndexOf('/') + 1) : "";
                String x = readAll(z.getInputStream(z.getEntry(opf)), 65536);
                java.util.HashMap<String, String> href =
                        new java.util.HashMap<String, String>();
                java.util.regex.Matcher im = java.util.regex.Pattern
                        .compile("<item\\b[^>]*>").matcher(x);
                while (im.find()) {
                    String tag = im.group();
                    String id = attr(tag, "id"), hr = attr(tag, "href");
                    if (id != null && hr != null) href.put(id, hr);
                }
                java.util.regex.Matcher sm = java.util.regex.Pattern
                        .compile("<itemref\\b[^>]*>").matcher(x);
                while (sm.find()) {
                    String id = attr(sm.group(), "idref");
                    if (id == null) continue;
                    String hr = href.get(id);
                    if (hr == null) continue;
                    if (z.getEntry(base + hr) != null) out.add(base + hr);
                    else if (z.getEntry(hr) != null) out.add(hr);
                }
            } catch (Throwable t) { /* unreadable archive: no pages */ }
            finally { try { if (z != null) z.close(); } catch (Throwable ig) {} }
            spineKey = key; spineList = out;
            return out;
        }

        /* ---- PDF ----
         * There is no PDF viewer installed on this device at all, so the
         * hand-off could never have worked. PdfRenderer is part of the
         * framework: no dependency, and it works a page at a time, which
         * is the unit this reader already uses. It rasterises rather than
         * extracting text, so a page arrives as an image.
         *
         * The renderer is cached like the EPUB spine - reopening a file
         * descriptor per page turn would be the same mistake.
         */
        private String pdfKey = null;
        private android.graphics.pdf.PdfRenderer pdfR = null;
        private android.os.ParcelFileDescriptor pdfFd = null;

        private void closePdf() {
            try { if (pdfR != null) pdfR.close(); } catch (Throwable ig) {}
            try { if (pdfFd != null) pdfFd.close(); } catch (Throwable ig) {}
            pdfR = null; pdfFd = null; pdfKey = null;
        }

        private android.graphics.pdf.PdfRenderer pdf(File f) {
            String key = f.getName() + ":" + f.length();
            if (key.equals(pdfKey) && pdfR != null) return pdfR;
            closePdf();
            try {
                pdfFd = android.os.ParcelFileDescriptor.open(f,
                        android.os.ParcelFileDescriptor.MODE_READ_ONLY);
                pdfR = new android.graphics.pdf.PdfRenderer(pdfFd);
                pdfKey = key;
            } catch (Throwable t) { closePdf(); }
            return pdfR;
        }

        /* Rasterise at 1200px wide. The CSS viewport is 960, so a page is
           still slightly larger than life and stays legible when the page
           is scrolled rather than shrunk to fit six lines of screen. */
        private static final int PDF_W = 1200;

        private String pdfPage(File f, int idx) {
            android.graphics.pdf.PdfRenderer r = pdf(f);
            if (r == null || idx >= r.getPageCount()) return "";
            android.graphics.pdf.PdfRenderer.Page p = null;
            try {
                p = r.openPage(idx);
                int w = PDF_W;
                int h = Math.max(1, (int) ((long) w * p.getHeight()
                        / Math.max(1, p.getWidth())));
                android.graphics.Bitmap bm =
                        android.graphics.Bitmap.createBitmap(w, h,
                                android.graphics.Bitmap.Config.ARGB_8888);
                /* PdfRenderer draws ink only. An unfilled bitmap leaves the
                   paper transparent, which reads as a black page. */
                bm.eraseColor(0xFFFFFFFF);
                p.render(bm, null, null, android.graphics.pdf.PdfRenderer
                        .Page.RENDER_MODE_FOR_DISPLAY);
                java.io.ByteArrayOutputStream bo =
                        new java.io.ByteArrayOutputStream(131072);
                /* PNG, not JPEG: a page of text is mostly flat white, which
                   PNG compresses well and does not ring around the glyphs. */
                bm.compress(android.graphics.Bitmap.CompressFormat.PNG, 100,
                        bo);
                bm.recycle();
                return "IMG:data:image/png;base64,"
                        + android.util.Base64.encodeToString(bo.toByteArray(),
                                android.util.Base64.NO_WRAP);
            } catch (Throwable t) {
                return "";
            } finally {
                try { if (p != null) p.close(); } catch (Throwable ig) {}
            }
        }

        /** Characters per page when the book has no pages of its own. */
        private static final int TXT_PAGE = 2600;

        /** {"n":pages,"kind":...} - how many pages this book has. */
        @JavascriptInterface
        public String bookPages(String name) {
            if (!atAmbient) return "{}";
            File f = bookFile(name);
            if (f == null) return "{}";
            String low = name.toLowerCase();
            try {
                if (low.endsWith(".epub"))
                    return "{\"n\":" + epubSpine(f).size()
                         + ",\"kind\":\"epub\"}";
                if (low.endsWith(".pdf")) {
                    android.graphics.pdf.PdfRenderer r = pdf(f);
                    if (r != null)
                        return "{\"n\":" + r.getPageCount()
                             + ",\"kind\":\"pdf\"}";
                }
                if (low.endsWith(".txt") || low.endsWith(".md")) {
                    int len = readAll(new java.io.FileInputStream(f),
                            (int) f.length()).length();
                    int n = Math.max(1, (len + TXT_PAGE - 1) / TXT_PAGE);
                    return "{\"n\":" + n + ",\"kind\":\"text\"}";
                }
            } catch (Throwable t) { /* fall through */ }
            return "{}";
        }

        /** One page. Milliseconds, whatever the size of the book. */
        @JavascriptInterface
        public String readPage(String name, int idx) {
            if (!atAmbient || idx < 0) return "";
            File f = bookFile(name);
            if (f == null) return "";
            String low = name.toLowerCase();
            try {
                if (low.endsWith(".pdf")) return pdfPage(f, idx);
                if (low.endsWith(".epub")) {
                    java.util.ArrayList<String> sp = epubSpine(f);
                    if (idx >= sp.size()) return "";
                    java.util.zip.ZipFile z = null;
                    try {
                        z = new java.util.zip.ZipFile(f);
                        java.util.zip.ZipEntry e = z.getEntry(sp.get(idx));
                        if (e == null) return "";
                        return flatten(readAll(z.getInputStream(e),
                                (int) e.getSize()));
                    } finally {
                        try { if (z != null) z.close(); }
                        catch (Throwable ig) {}
                    }
                }
                if (low.endsWith(".txt") || low.endsWith(".md")) {
                    String t = readAll(new java.io.FileInputStream(f),
                            (int) f.length());
                    int from = idx * TXT_PAGE;
                    if (from >= t.length()) return "";
                    int to = Math.min(t.length(), from + TXT_PAGE);
                    /* Do not cut a word in half at the page break. */
                    if (to < t.length()) {
                        int sp2 = t.lastIndexOf(' ', to);
                        if (sp2 > from + TXT_PAGE / 2) to = sp2;
                    }
                    return t.substring(from, to);
                }
            } catch (Throwable t) { /* unreadable: empty page */ }
            return "";
        }

        /**
         * A PDF goes to whatever can render one.
         *
         * A file:// URI in an Intent throws FileUriExposedException on
         * anything since API 24, and this project has no androidx, so
         * there is no FileProvider to lean on. MediaStore already indexes
         * the file and will hand back a content:// URI for it, which is
         * the same mechanism the music player already streams through.
         */
        @JavascriptInterface
        public boolean openBook(String name) {
            if (!atAmbient) return false;
            File f = bookFile(name);
            if (f == null) return false;
            Cursor c = null;
            try {
                Uri table = MediaStore.Files.getContentUri("external");
                c = getContentResolver().query(table,
                        new String[]{MediaStore.Files.FileColumns._ID},
                        MediaStore.Files.FileColumns.DATA + "=?",
                        new String[]{f.getAbsolutePath()}, null);
                if (c == null || !c.moveToFirst()) return false;
                Uri item = ContentUris.withAppendedId(table, c.getLong(0));
                android.content.Intent i = new android.content.Intent(
                        android.content.Intent.ACTION_VIEW);
                i.setDataAndType(item, "application/pdf");
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                        | android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(i);
                return true;
            } catch (Throwable t) {
                return false;
            } finally {
                try { if (c != null) c.close(); } catch (Throwable ig) {}
            }
        }

        /** A REAL touch at physical pixel (x, y) - trusted by the page,
         *  hit-tested by the browser, delivered into cross-origin frames.
         *  Only honoured just after the user pressed OK. */
        @JavascriptInterface
        public boolean tapAt(final float x, final float y) {
            if (SystemClock.uptimeMillis() - okKeyAt > 1500) return false;
            runOnUiThread(new Runnable() {
                public void run() {
                    final long t = SystemClock.uptimeMillis();
                    touch(t, t, MotionEvent.ACTION_DOWN, x, y);
                    web.postDelayed(new Runnable() {
                        public void run() {
                            touch(t, SystemClock.uptimeMillis(),
                                    MotionEvent.ACTION_UP, x, y);
                        }
                    }, 60);
                }
            });
            return true;
        }

        /** A REAL finger drag, for VR pages: hold OK and move the box.
         *  Honoured only while OK is physically held - the page cannot
         *  start one, or keep one going, by itself - and ended here, not
         *  by the page, the moment OK comes up. */
        @JavascriptInterface
        public boolean dragStart(final float x, final float y) {
            if (!okDownNow) return false;
            runOnUiThread(new Runnable() {
                public void run() {
                    if (!okDownNow) return;
                    if (dragging) touch(dragDownAt, SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_UP, dragX, dragY);
                    dragDownAt = SystemClock.uptimeMillis();
                    dragX = x; dragY = y; dragging = true;
                    touch(dragDownAt, dragDownAt, MotionEvent.ACTION_DOWN, x, y);
                }
            });
            return true;
        }

        @JavascriptInterface
        public void dragMove(final float x, final float y) {
            if (!okDownNow) return;
            runOnUiThread(new Runnable() {
                public void run() {
                    if (!dragging || !okDownNow) return;
                    dragX = x; dragY = y;
                    touch(dragDownAt, SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_MOVE, x, y);
                }
            });
        }

        @JavascriptInterface
        public void dragEnd(final float x, final float y) {
            runOnUiThread(new Runnable() {
                public void run() { endDrag(); }
            });
        }

        /** Turn the IMU on or off. Off by default: an always-registered
         *  50Hz listener is battery spent on a cursor nobody is using. */
        @JavascriptInterface
        public boolean motionOn(final boolean on) {
            runOnUiThread(new Runnable() {
                public void run() { motionEnable(on); }
            });
            return hasMotion();
        }

        /** Is there anything to read at all? */
        @JavascriptInterface
        public boolean hasMotion() {
            if (sensors == null) {
                try {
                    SensorManager sm =
                            (SensorManager) getSystemService(SENSOR_SERVICE);
                    if (sm == null) return false;
                    return sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
                        || sm.getDefaultSensor(35) != null;
                } catch (Throwable t) { return false; }
            }
            return accelSensor != null || gyroSensor != null;
        }

        /** One snapshot. The page polls this per animation frame, which is
         *  one JNI call a frame - unlike a per-ITEM bridge call, which is
         *  what made MUSIC unusable at 8,000 rows. */
        @JavascriptInterface
        public String motion() {
            return "{\"ax\":" + ax + ",\"ay\":" + ay + ",\"az\":" + az
                 + ",\"gx\":" + gx + ",\"gy\":" + gy + ",\"gz\":" + gz
                 + ",\"t\":" + motionAt
                 + ",\"on\":" + (motionOn ? "true" : "false") + "}";
        }

        @JavascriptInterface
        public String mediaBase() { return atAmbient ? MEDIA_HOST : ""; }

        /* ---- native video (see NativeVideo for why it exists) ---- */

        @JavascriptInterface
        public boolean nvPlay(long id, double atSec) {
            if (!atAmbient || nv == null) return false;
            nv.play(id, atSec);
            return true;
        }

        /** toggle | play | pause | seek (arg = absolute seconds) | stop */
        @JavascriptInterface
        public void nvCmd(String c, double arg) {
            if (atAmbient && nv != null) nv.cmd(c, arg);
        }

        @JavascriptInterface
        public void nvOsd(String text, int ms) {
            if (atAmbient && nv != null) nv.osd(text, ms);
        }

        @JavascriptInterface
        public String nvState() {
            return atAmbient && nv != null ? nv.state() : "{}";
        }

        /* ---- Wi-Fi and captive portals (see Net) ---- */

        @JavascriptInterface
        public String netStatus() {
            return atAmbient && net != null ? net.status() : "{}";
        }

        @JavascriptInterface
        public void netProbe() {
            if (atAmbient && net != null) net.probe();
        }

        /** Leave the cockpit for the network's sign-in page. */
        @JavascriptInterface
        public boolean openPortal() {
            if (!atAmbient || net == null) return false;
            final String u = net.target(null);
            runOnUiThread(new Runnable() {
                public void run() {
                    net.bindIfNeeded();
                    web.loadUrl(u);
                }
            });
            return true;
        }

        /** "wifi" or "date": the TV's own settings screens, which are
         *  d-pad navigable - choosing a network is not worth rebuilding. */
        @JavascriptInterface
        public boolean openSettings(String which) {
            if (!atAmbient) return false;
            String a = "date".equals(which)
                    ? android.provider.Settings.ACTION_DATE_SETTINGS
                    : android.provider.Settings.ACTION_WIFI_SETTINGS;
            final android.content.Intent i = new android.content.Intent(a);
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            if (i.resolveActivity(getPackageManager()) == null) return false;
            runOnUiThread(new Runnable() {
                public void run() {
                    try { startActivity(i); } catch (Throwable ignored) {}
                }
            });
            return true;
        }

        /**
         * [{id,name,dur,mime,w,h,size,dir}] of every video MediaStore knows.
         *
         * mime matters more here than it did for audio: the WebView plays
         * what Chromium plays - H.264/VP8/VP9 in mp4/webm - and a library of
         * home video is full of AVI and MKV that it cannot decode. The card
         * uses this to decide up front whether to play a file inline or to
         * hand it to the system player, rather than starting playback and
         * showing a black rectangle.
         */
        @JavascriptInterface
        public String listVideo() {
            if (!atAmbient) return "[]";
            StringBuilder b = new StringBuilder("[");
            Cursor c = null;
            try {
                Uri uri = MediaStore.Video.Media.getContentUri("external");
                c = getContentResolver().query(uri, new String[]{
                        MediaStore.Video.Media._ID,
                        MediaStore.Video.Media.DISPLAY_NAME,
                        MediaStore.Video.Media.DURATION,
                        MediaStore.Video.Media.MIME_TYPE,
                        MediaStore.Video.Media.WIDTH,
                        MediaStore.Video.Media.HEIGHT,
                        MediaStore.Video.Media.SIZE,
                        MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
                        MediaStore.Video.Media.TITLE,
                        // The bucket is only the LAST folder, so a series
                        // arrives as "Season 1" with the show's name thrown
                        // away - and two shows would both be "Season 1" and
                        // merge. The relative path keeps the whole shape:
                        // "Movies/The B in Apartment 23/Season 1/".
                        MediaStore.Video.Media.RELATIVE_PATH},
                        null, null,
                        MediaStore.Video.Media.RELATIVE_PATH + "," +
                        MediaStore.Video.Media.DISPLAY_NAME);
                boolean first = true;
                int n = 0;
                while (c != null && c.moveToNext() && n < 20000) {
                    n++;
                    if (!first) b.append(",");
                    first = false;
                    String title = c.getString(8);
                    if (title == null || title.length() == 0)
                        title = c.getString(1);
                    String dir = c.getString(7);
                    b.append("{\"id\":").append(c.getLong(0))
                     .append(",\"name\":\"").append(jesc(String.valueOf(title)))
                     .append("\",\"file\":\"").append(jesc(String.valueOf(c.getString(1))))
                     .append("\",\"dir\":\"").append(jesc(dir == null ? "" : dir))
                     .append("\",\"path\":\"").append(jesc(String.valueOf(c.getString(9))))
                     .append("\",\"mime\":\"").append(jesc(String.valueOf(c.getString(3))))
                     .append("\",\"dur\":").append(c.getLong(2))
                     .append(",\"w\":").append(c.getInt(4))
                     .append(",\"h\":").append(c.getInt(5))
                     .append(",\"size\":").append(c.getLong(6))
                     .append("}");
                }
            } catch (Throwable t) {
                // same policy as listMedia: report nothing rather than half
            } finally {
                try { if (c != null) c.close(); } catch (Throwable ignored) {}
            }
            return b.append("]").toString();
        }

        /**
         * Hand a video to whatever on the device can actually play it.
         * The escape hatch for the formats Chromium will not decode - an
         * AVI is still watchable, just not by us, and refusing to open it
         * at all would be worse than briefly leaving the cockpit. BACK
         * returns here, which onKeyUp already handles.
         */
        @JavascriptInterface
        public boolean openVideo(final long id) {
            if (!atAmbient) return false;
            try {
                Uri item = ContentUris.withAppendedId(
                        MediaStore.Video.Media.getContentUri("external"), id);
                String mime = getContentResolver().getType(item);
                final android.content.Intent i =
                        new android.content.Intent(
                                android.content.Intent.ACTION_VIEW);
                i.setDataAndType(item, mime == null ? "video/*" : mime);
                i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                if (i.resolveActivity(getPackageManager()) == null) return false;
                runOnUiThread(new Runnable() {
                    public void run() {
                        try { startActivity(i); } catch (Throwable ignored) {}
                    }
                });
                return true;
            } catch (Throwable t) { return false; }
        }

        @JavascriptInterface
        public String configPath() {
            return atAmbient ? configFile().getAbsolutePath() : "";
        }

        /** "" when there is no file yet - the page then keeps its defaults. */
        @JavascriptInterface
        public String readConfig() {
            if (!atAmbient) return "";
            RandomAccessFile f = null;
            try {
                File c = configFile();
                if (!c.exists() || c.length() > 1 << 20) return "";
                f = new RandomAccessFile(c, "r");
                byte[] b = new byte[(int) c.length()];
                f.readFully(b);
                return new String(b, "UTF-8");
            } catch (Throwable t) {
                return "";
            } finally {
                try { if (f != null) f.close(); } catch (Throwable ignored) {}
            }
        }

        @JavascriptInterface
        public boolean writeConfig(String json) {
            if (!atAmbient || json == null) return false;
            byte[] bytes;
            try { bytes = json.getBytes("UTF-8"); }
            catch (Throwable t) { return false; }
            for (File dir : configDirs()) {
                FileOutputStream o = null;
                try {
                    if (!dir.exists() && !dir.mkdirs()) continue;
                    File c = new File(dir, "config.json");
                    o = new FileOutputStream(c);
                    o.write(bytes);
                    cachedConfig = c;      // remember what actually worked
                    return true;
                } catch (Throwable t) {
                    // not writable after all - try the next candidate
                } finally {
                    try { if (o != null) o.close(); } catch (Throwable ignored) {}
                }
            }
            return false;
        }

        @JavascriptInterface
        public String stats() {
            if (!atAmbient) return "{}";   // youtube.com does not get this
            long totalKb = 0, availKb = 0;
            try {
                ActivityManager am = (ActivityManager)
                        getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                totalKb = mi.totalMem / 1024;
                availKb = mi.availMem / 1024;
            } catch (Throwable t) { /* report what we have */ }

            // Per-process CPU as a share of one core, from the delta between
            // calls. System-wide /proc/stat is not readable to an ordinary
            // app on modern Android, so this is honestly OUR cpu, not the
            // box's - the card labels it that way.
            double cpu = -1;
            try {
                long cpuMs = Process.getElapsedCpuTime();
                long wallMs = SystemClock.elapsedRealtime();
                if (lastWallMs > 0 && wallMs > lastWallMs) {
                    cpu = 100.0 * (cpuMs - lastCpuMs) / (wallMs - lastWallMs);
                }
                lastCpuMs = cpuMs;
                lastWallMs = wallMs;
            } catch (Throwable t) { /* leave cpu at -1 = unknown */ }

            // Battery, from the sticky ACTION_BATTERY_CHANGED broadcast.
            // registerReceiver(null, filter) just reads the last one - no
            // permission, no receiver left registered, cheap enough for the
            // card's three-second poll. A box running on mains reports
            // EXTRA_PRESENT=0, and -1 then means "no battery here" rather
            // than "flat", which the card has to be able to tell apart.
            int batt = -1, battProp = -1, voltmV = -1;
            long chargeUah = -1;
            boolean charging = false;
            try {
                android.content.Intent bi = registerReceiver(null,
                        new android.content.IntentFilter(
                                android.content.Intent.ACTION_BATTERY_CHANGED));
                if (bi != null) {
                    int level = bi.getIntExtra(
                            android.os.BatteryManager.EXTRA_LEVEL, -1);
                    int scale = bi.getIntExtra(
                            android.os.BatteryManager.EXTRA_SCALE, -1);
                    boolean present = bi.getBooleanExtra(
                            android.os.BatteryManager.EXTRA_PRESENT, true);
                    if (present && level >= 0 && scale > 0)
                        batt = Math.round(level * 100f / scale);
                    int st = bi.getIntExtra(
                            android.os.BatteryManager.EXTRA_STATUS, -1);
                    charging =
                        st == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                     || st == android.os.BatteryManager.BATTERY_STATUS_FULL;
                    voltmV = bi.getIntExtra(
                            android.os.BatteryManager.EXTRA_VOLTAGE, -1);
                }
            } catch (Throwable t) { /* leave batt at -1 = unknown */ }

            // The broadcast above is a CACHED snapshot the framework
            // re-sends; BatteryManager's properties query the fuel gauge
            // itself. On a device whose own indicator had visibly dropped
            // while EXTRA_LEVEL still said full, the cached value is the
            // prime suspect, so the live capacity wins when it answers.
            //
            // CHARGE_COUNTER is the honest fine-grained number - microamp
            // hours actually left, not a percentage someone rounded - and
            // is reported alongside so the card can show what the gauge
            // really knows rather than a figure quantised to whole
            // percent, or to whatever step this box's driver uses.
            try {
                android.os.BatteryManager bm = (android.os.BatteryManager)
                        getSystemService(Context.BATTERY_SERVICE);
                if (bm != null) {
                    int cap = bm.getIntProperty(android.os.BatteryManager
                            .BATTERY_PROPERTY_CAPACITY);
                    // unsupported properties come back as 0 or
                    // Integer.MIN_VALUE, neither of which is a level
                    if (cap > 0 && cap <= 100) battProp = cap;
                    long cc = bm.getLongProperty(android.os.BatteryManager
                            .BATTERY_PROPERTY_CHARGE_COUNTER);
                    if (cc > 0 && cc < Long.MAX_VALUE) chargeUah = cc;
                }
            } catch (Throwable t) { /* properties are optional */ }

            // THE ONLY SOURCE THAT WORKS ON THIS BOX.
            //
            // Measured over ADB: /sys/class/power_supply is empty, the
            // health HAL reports present=false, and dumpsys battery returns
            // placeholders - level 50, voltage 4, charge counter 10, status
            // and health both UNKNOWN. So every standard API above is
            // reading a battery that Android does not believe exists, which
            // is why the tile sat at a fixed number while the device's own
            // settings showed the level dropping.
            //
            // The real value comes off an MCU over a serial link (see
            // com.sei.serialportservice) and the vendor publishes it into
            // Settings.Global as "battery", with "battery_discharging" as
            // the charge state. Both are plain readable settings - no
            // permission, no vendor SDK.
            int battVendor = -1, vendorDischarging = -1, battTempC = -1;
            try {
                android.content.ContentResolver cr = getContentResolver();
                battVendor = android.provider.Settings.Global.getInt(
                        cr, "battery", -1);
                if (battVendor < 0 || battVendor > 100) battVendor = -1;
                vendorDischarging = android.provider.Settings.Global.getInt(
                        cr, "battery_discharging", -1);
                // Plain degrees here, NOT the tenths that
                // EXTRA_TEMPERATURE uses - measured 41 on a charging pack,
                // which is 41 C and not 4.1. Anything big enough to have
                // been tenths is divided, so other hardware still reads
                // sensibly.
                int t = android.provider.Settings.Global.getInt(
                        cr, "battery_temperature", -999);
                if (t > 200) battTempC = Math.round(t / 10f);
                else if (t > -50 && t < 150) battTempC = t;
            } catch (Throwable t) { /* not this device: fall through */ }

            // Vendor first, then the live gauge, then the broadcast.
            int battBcast = batt;
            if (battProp >= 0) batt = battProp;
            if (battVendor >= 0) {
                batt = battVendor;
                // 0 = not discharging = on the charger, which matches what
                // dumpsys reports for AC power on this box.
                if (vendorDischarging >= 0) charging = vendorDischarging == 0;
            }

            return "{\"totalKb\":" + totalKb
                 + ",\"availKb\":" + availKb
                 + ",\"cpu\":" + String.format(java.util.Locale.US, "%.1f", cpu)
                 + ",\"batt\":" + batt
                 + ",\"battBcast\":" + battBcast
                 + ",\"battProp\":" + battProp
                 + ",\"battVendor\":" + battVendor
                 + ",\"battTempC\":" + battTempC
                 + ",\"chargeUah\":" + chargeUah
                 + ",\"voltmV\":" + voltmV
                 + ",\"charging\":" + charging
                 + ",\"cores\":" + Runtime.getRuntime().availableProcessors()
                 + ",\"model\":\"" + Build.MODEL.replace("\"", "") + "\"}";
        }
    }

    /**
     * Where settings actually live.
     *
     * localStorage is the wrong home for anything the user typed: `pm clear`
     * wipes it, uninstalling wipes it, and it cannot be read or edited from
     * a computer. This writes a plain JSON file to the microSD instead -
     * /AMBIENT/config.json, alongside the media folders - so bookmarks and
     * preferences survive a wipe and can be edited over MTP.
     *
     * Falls back to the app's own external directory when All-files access
     * has not been granted. That still works, but it is inside
     * Android/data and IS cleared with the app, so the card reports which
     * of the two is in use rather than quietly degrading.
     */
    private File cachedConfig = null;

    /**
     * Candidate homes, best first. Testing canWrite() on a volume ROOT said
     * the microSD was unwritable and sent everything to internal storage,
     * even though the AMBIENT directory on the card may well be writable -
     * so this probes the actual directory it would use, and the caller
     * falls through on a real failure rather than a predicted one.
     */
    private File[] configDirs() {
        java.util.List<File> out = new java.util.ArrayList<File>();
        boolean allFiles = Build.VERSION.SDK_INT < 30
                || Environment.isExternalStorageManager();
        if (allFiles) {
            File[] vols = new File("/storage").listFiles();
            if (vols != null) {
                for (File v : vols) {
                    String n = v.getName();
                    // the removable card first: it survives a factory reset
                    // and can be pulled and read in any computer
                    if ("emulated".equals(n) || "self".equals(n)) continue;
                    if (v.isDirectory()) out.add(new File(v, "AMBIENT"));
                }
            }
            out.add(new File("/storage/emulated/0/AMBIENT"));
        }
        File priv = getExternalFilesDir(null);
        if (priv != null) out.add(priv);   // always works; cleared with the app
        return out.toArray(new File[0]);
    }

    private File configFile() {
        if (cachedConfig != null) return cachedConfig;
        File first = null;
        for (File d : configDirs()) {
            File f = new File(d, "config.json");
            if (first == null) first = f;
            if (f.exists()) { cachedConfig = f; return f; }   // keep using it
        }
        return first != null ? first
                : new File(getFilesDir(), "config.json");
    }

    /* ---------------- local media ----------------
       An https page cannot load file:// URLs, and routing local audio over a
       plain-http helper would be blocked as mixed content. So the app serves
       files under an https URL it intercepts itself: the page asks for
       https://ambient.local/media?p=..., shouldInterceptRequest reads the
       file, and because the response carries CORS headers the audio is
       same-scheme AND analysable - local tracks drive the real FFT exactly
       like the CORS-clean radio streams do. */
    private static final String MEDIA_HOST = "https://ambient.local/media";

    /**
     * Spatial navigation for sites opened by LAUNCH.
     *
     * The WebView gives a page arrow keys as plain scrolling and nothing
     * else - there is no focus ring and no way to choose a link, so a
     * streaming site can be scrolled through and never used. Chromium has
     * spatial navigation built in but it cannot be switched on from here,
     * so this supplies it: arrows move a visible highlight to the nearest
     * clickable thing in that direction, OK activates it.
     *
     * Deliberately small and defensive - it runs on somebody else's page.
     */
    /**
     * LOOK, part one: runs as early as the page allows (onPageStarted, and
     * again ahead of SPATIAL_NAV in case that landed too soon). It watches
     * for a page subscribing to the orientation sensor - which is what a
     * 360/VR viewer does - and filters what the WebView itself delivers
     * there: this box publishes only uncalibrated sensors, so Chromium
     * sends one event of all-nulls, which tells a viewer "no gyro" and
     * makes many of them switch the feature off before LOOK can feed it.
     * While LOOK runs, every trusted event is dropped so only LOOK's
     * synthetic ones arrive. Listeners added before this ran are not
     * wrapped, but still receive LOOK's events - dispatchEvent reaches
     * every listener regardless.
     */
    private static final String LOOK_HOOK =
        "(function(){\n" +
        "if(window.__ambLookHook)return;window.__ambLookHook=1;\n" +
        "var seen=0,T={deviceorientation:1,devicemotion:1,\n" +
        "  deviceorientationabsolute:1};\n" +
        "var P=EventTarget.prototype,add=P.addEventListener,\n" +
        "  rem=P.removeEventListener,W=new WeakMap();\n" +
        "function junk(e){if(!e||!e.isTrusted)return false;\n" +
        "  if(window.__ambLookOn)return true;\n" +
        "  if(e.type==='devicemotion')return !e.rotationRate&&\n" +
        "    !e.accelerationIncludingGravity;\n" +
        "  return e.alpha==null&&e.beta==null&&e.gamma==null;}\n" +
        "P.addEventListener=function(t,f,o){\n" +
        "  if(this===window&&T[t]&&f){seen=1;\n" +
        "    var w=W.get(f);\n" +
        "    if(!w){w=function(e){if(junk(e))return;\n" +
        "      return typeof f==='function'?f.call(this,e):\n" +
        "        f.handleEvent(e);};W.set(f,w);}\n" +
        "    return add.call(this,t,w,o);}\n" +
        "  return add.call(this,t,f,o);};\n" +
        "P.removeEventListener=function(t,f,o){\n" +
        "  if(this===window&&T[t]&&f&&W.get(f))\n" +
        "    return rem.call(this,t,W.get(f),o);\n" +
        "  return rem.call(this,t,f,o);};\n" +
        "window.__ambLookSeen=function(){return seen||\n" +
        "  !!window.ondeviceorientation||!!window.ondevicemotion};\n" +
        // Some VR sites never read the sensor at all: they are headset
        // apps (react-three-fiber) that fall back to drag-to-orbit. The
        // only handle on that camera is through React, so register as
        // React DevTools does - React reports each committed root to this
        // hook, and LOOK finds the OrbitControls in it. React calls the
        // hook inside try/catch, and an existing hook is wrapped, not
        // replaced.
        "var R=window.__ambRoots=new Set();\n" +
        "var h=window.__REACT_DEVTOOLS_GLOBAL_HOOK__;\n" +
        "if(!h){var rid=0;window.__REACT_DEVTOOLS_GLOBAL_HOOK__={\n" +
        "  renderers:new Map(),supportsFiber:true,\n" +
        "  inject:function(r){this.renderers.set(++rid,r);return rid},\n" +
        "  onCommitFiberRoot:function(i,root){R.add(root)},\n" +
        "  onCommitFiberUnmount:function(){},onPostCommitFiberRoot:function(){},\n" +
        "  onScheduleFiberRoot:function(){},setStrictMode:function(){},\n" +
        "  checkDCE:function(){}};}\n" +
        "else if(typeof h.onCommitFiberRoot==='function'){\n" +
        "  var oc=h.onCommitFiberRoot;h.onCommitFiberRoot=function(i,root){\n" +
        "    R.add(root);return oc.apply(this,arguments)};}\n" +
        // Half the frames, while VR controls run. A 3D app copies each
        // video frame into its scene from requestVideoFrameCallback; at
        // 60fps that copying held the decoder's buffers until the queue
        // ran dry and WebGL died (white screen, sound playing). Each
        // callback is now delivered at most every 30ms - every second
        // frame of a 60fps feed, every frame of a 30fps one - and a
        // skipped frame re-arms it for the next. Tracked per callback,
        // so two listeners on one video do not starve each other.
        "var VP=window.HTMLVideoElement&&HTMLVideoElement.prototype;\n" +
        "if(VP&&VP.requestVideoFrameCallback&&!VP.__ambRv){\n" +
        "  var rv=VP.requestVideoFrameCallback,cv=VP.cancelVideoFrameCallback,\n" +
        "    nid=0,M=new Map(),L=new WeakMap();VP.__ambRv=1;\n" +
        "  VP.requestVideoFrameCallback=function(cb){var v=this,id=++nid;\n" +
        "    var st=function(now,meta){\n" +
        "      if(window.__ambLookOn&&typeof cb==='function'){\n" +
        "        var l=L.get(cb)||0;\n" +
        "        if(now-l<30){M.set(id,rv.call(v,st));return;}\n" +
        "        L.set(cb,now);}\n" +
        "      M.delete(id);return cb.call(v,now,meta);};\n" +
        "    M.set(id,rv.call(v,st));return id;};\n" +
        "  VP.cancelVideoFrameCallback=function(id){var n=M.get(id);\n" +
        "    M.delete(id);if(n!=null&&cv)return cv.call(this,n);};}\n" +
        "})();";

    private static final String SPATIAL_NAV =
        "(function(){\n" +
        "if(window.__ambientNav)return;window.__ambientNav=1;\n" +
        "var __ambWant=false;\n" +
        "try{__ambWant=localStorage.getItem('__ambCur')==='1'}\n" +
        "catch(_){}\n" +
        // Roles and tabindex catch the well-behaved half of a page. They do
        // NOT catch a hamburger: that is usually a bare <div> with its
        // listener bound in JavaScript, carrying no href, no role and no
        // tabindex. The cursor sweep below is what finds those.
        "var S='a[href],button,input,select,textarea,[onclick],[role=button],'+\n" +
        "  '[role=link],[role=menuitem],[role=tab],[role=checkbox],'+\n" +
        "  '[role=switch],[aria-haspopup],summary,'+\n" +
        "  '[tabindex]:not([tabindex=\"-1\"]),video';\n" +
        "var DLG='[role=dialog],[role=alertdialog],[aria-modal=\"true\"]';\n" +
        "var st=document.createElement('style');\n" +
        "st.textContent='.__ambsel{outline:3px solid #6cf!important;'+\n" +
        "  'outline-offset:2px!important;scroll-margin:120px!important}';\n" +
        "document.documentElement.appendChild(st);\n" +
        "var cur=null;\n" +
        // Typing must never be hijacked. A login field is the one place a
        // wrong guess is unrecoverable: OK has to submit the form, not
        // click whatever the highlight happened to be resting on.
        "function edit(e){if(!e)return false;\n" +
        "  if(e.isContentEditable)return true;\n" +
        "  var t=(e.tagName||'').toUpperCase();\n" +
        "  if(t==='TEXTAREA'||t==='SELECT')return true;\n" +
        "  if(t!=='INPUT')return false;\n" +
        "  return !/^(button|submit|reset|checkbox|radio|image|file)$/i\n" +
        "    .test(e.type||'text');}\n" +
        "function typing(){return edit(document.activeElement);}\n" +
        "function shown(e){var s;try{s=getComputedStyle(e)}catch(_){return false}\n" +
        "  return s.visibility!=='hidden'&&s.display!=='none'&&\n" +
        "    s.opacity!=='0'&&s.pointerEvents!=='none';}\n" +
        // Candidates are limited to what is ON SCREEN. That keeps the hit
        // test below meaningful, and when nothing lies further in a
        // direction the key falls through and the page scrolls, which
        // brings the next screenful into range.
        "function onScreen(r){return r.width>=10&&r.height>=10&&\n" +
        "  r.bottom>0&&r.top<innerHeight&&r.right>0&&r.left<innerWidth;}\n" +
        // Is this element actually the thing at its own centre? Without
        // asking, the highlight walks happily onto buttons sitting UNDER a
        // popup - which is what made an overlay impossible to dismiss. It
        // also confines navigation to a modal for free, with no need to
        // recognise that a modal is what this is.
        "function onTop(e,r){\n" +
        "  var x=Math.max(1,Math.min(innerWidth-2,r.left+r.width/2));\n" +
        "  var y=Math.max(1,Math.min(innerHeight-2,r.top+r.height/2));\n" +
        "  var h=null;try{h=document.elementFromPoint(x,y)}catch(_){}\n" +
        "  if(!h)return false;\n" +
        "  return h===e||e.contains(h)||h.contains(e);}\n" +
        "var cacheAt=0,cacheList=null;\n" +
        "function all(){\n" +
        "  var now=Date.now();\n" +
        "  if(cacheList&&now-cacheAt<400)return cacheList;\n" +
        "  var found=[],i,e,r,s;\n" +
        "  function add(el,rect){if(found.indexOf(el)<0&&shown(el)&&\n" +
        "    onTop(el,rect))found.push(el);}\n" +
        "  var q=document.querySelectorAll(S);\n" +
        "  for(i=0;i<q.length;i++){e=q[i];r=e.getBoundingClientRect();\n" +
        "    if(onScreen(r))add(e,r);}\n" +
        // cursor:pointer is the one mark a page reliably leaves on
        // something it expects to be clicked, whatever the markup is.
        // Capped and viewport-limited so a heavy page cannot make a
        // keypress expensive.
        "  var nodes=document.body?document.body.getElementsByTagName('*'):[];\n" +
        "  for(i=0;i<nodes.length&&found.length<300;i++){\n" +
        "    e=nodes[i];r=e.getBoundingClientRect();\n" +
        "    if(!onScreen(r))continue;\n" +
        "    if(r.width>innerWidth*0.9&&r.height>innerHeight*0.9)continue;\n" +
        "    try{s=getComputedStyle(e)}catch(_){continue}\n" +
        "    if(s.cursor!=='pointer')continue;\n" +
        "    add(e,r);}\n" +
        // A clickable wrapper around a clickable button is two stops on one
        // target, and the outer one is the one that does nothing on some
        // sites. Keep the innermost.
        "  var drop=[];\n" +
        "  for(i=0;i<found.length;i++){var p=found[i].parentElement;\n" +
        "    while(p){if(found.indexOf(p)>=0&&drop.indexOf(p)<0)drop.push(p);\n" +
        "      p=p.parentElement;}}\n" +
        "  var out=[];\n" +
        "  for(i=0;i<found.length;i++)\n" +
        "    if(drop.indexOf(found[i])<0)out.push(found[i]);\n" +
        "  cacheList=out.length?out:found;cacheAt=now;return cacheList;}\n" +
        "function box(e){var r=e.getBoundingClientRect();\n" +
        "  return{x:r.left+r.width/2,y:r.top+r.height/2};}\n" +
        // mark() must NOT focus. Focusing an input on Android pops the
        // on-screen keyboard, so merely passing the highlight over a login
        // box would throw the IME up uninvited. The outline is the
        // selection; focus happens only when OK actually chooses it.
        "function mark(e){if(cur)cur.classList.remove('__ambsel');\n" +
        "  cur=e;if(!e)return;e.classList.add('__ambsel');\n" +
        "  try{e.scrollIntoView({block:'center',inline:'nearest'})}catch(_){}}\n" +
        "function live(e){if(!e||!e.isConnected)return false;\n" +
        "  var r=e.getBoundingClientRect();\n" +
        "  return onScreen(r)&&shown(e)&&onTop(e,r);}\n" +
        "function move(dir){var els=all();if(!els.length)return false;\n" +
        "  if(!cur||els.indexOf(cur)<0||!live(cur)){mark(els[0]);return true;}\n" +
        "  var c=box(cur),best=null,bd=1e9;\n" +
        "  for(var i=0;i<els.length;i++){var e=els[i];if(e===cur)continue;\n" +
        "    var b=box(e),dx=b.x-c.x,dy=b.y-c.y;\n" +
        "    var fwd=dir==='right'?dx:dir==='left'?-dx:dir==='down'?dy:-dy;\n" +
        "    if(fwd<=1)continue;\n" +
        "    var off=(dir==='left'||dir==='right')?Math.abs(dy):Math.abs(dx);\n" +
        "    var d=fwd+off*2;\n" +      // straight ahead beats diagonal
        "    if(d<bd){bd=d;best=e;}}\n" +
        "  if(best){mark(best);return true;}return false;}\n" +
        "function fire(e,type,x,y){var ev=null;\n" +
        "  try{\n" +
        "    if(type.indexOf('pointer')===0)\n" +
        "      ev=new PointerEvent(type,{bubbles:true,cancelable:true,\n" +
        "        composed:true,clientX:x,clientY:y,pointerId:1,\n" +
        "        pointerType:'mouse',isPrimary:true});\n" +
        "    else ev=new MouseEvent(type,{bubbles:true,cancelable:true,\n" +
        "      composed:true,view:window,clientX:x,clientY:y,button:0});\n" +
        "  }catch(_){return}\n" +
        "  try{e.dispatchEvent(ev)}catch(_){}}\n" +
        // A bare .click() is not enough for a control that listens for
        // pointer or mouse events, which is most custom menus - they simply
        // do nothing and the button looks broken. Send what a real press
        // produces, then the click itself.
        "function activate(){if(!cur)return false;\n" +
        "  var e=cur,r=e.getBoundingClientRect();\n" +
        "  var x=r.left+r.width/2,y=r.top+r.height/2;\n" +
        "  try{e.focus({preventScroll:true})}catch(_){}\n" +
        "  fire(e,'pointerdown',x,y);fire(e,'mousedown',x,y);\n" +
        "  fire(e,'pointerup',x,y);fire(e,'mouseup',x,y);\n" +
        "  try{e.click()}catch(_){}\n" +
        "  return true;}\n" +
        // ---- floating cursor ----
        // The fallback for everything the highlight cannot reach: controls
        // bound in ways no selector finds, and hover menus, which spatial
        // navigation cannot open at all. Off by default, because the
        // highlight is faster whenever it does work.
        "var curMode=false,cx=0,cy=0,dot=null,hov=null,fl=null,flT=null;\n" +
        "function flash(m){\n" +
        "  if(!fl){fl=document.createElement('div');\n" +
        "    fl.style.cssText='position:fixed;left:50%;bottom:8%;'+\n" +
        "      'transform:translateX(-50%);z-index:2147483647;'+\n" +
        "      'pointer-events:none;font:600 14px system-ui;'+\n" +
        "      'letter-spacing:.12em;color:#fff;background:rgba(0,0,0,.75);'+\n" +
        "      'padding:6px 14px;border-radius:4px;opacity:0;'+\n" +
        "      'transition:opacity .2s';\n" +
        "    document.documentElement.appendChild(fl);}\n" +
        "  fl.textContent=m;fl.style.opacity='1';\n" +
        "  clearTimeout(flT);flT=setTimeout(function(){\n" +
        "    try{fl.style.opacity='0'}catch(_){}},1600);}\n" +
        "function draw(){\n" +
        "  if(!dot){dot=document.createElement('div');\n" +
        "    dot.style.cssText='position:fixed;z-index:2147483646;'+\n" +
        "      'width:18px;height:18px;margin:-9px 0 0 -9px;'+\n" +
        "      'border:2px solid #6cf;border-radius:50%;'+\n" +
        "      'background:rgba(0,0,0,.35);'+\n" +
        "      'box-shadow:0 0 0 1px #000,0 0 8px #000;pointer-events:none';\n" +
        "    document.documentElement.appendChild(dot);}\n" +
        "  dot.style.left=cx+'px';dot.style.top=cy+'px';\n" +
        "  dot.style.display=((curMode||(vrOn&&lookOn))&&!focusV)?\n" +
        "    'block':'none';}\n" +
        // Hover is the whole reason this mode earns its place: a menu that
        // only opens on mouseover is unreachable by any other means here.
        "function hover(){var h=null;\n" +
        "  if(dragOn){dragMoveTo();return;}\n" +
        "  try{h=document.elementFromPoint(cx,cy)}catch(_){}\n" +
        "  if(!h)return;\n" +
        "  if(h!==hov){if(hov)fire(hov,'mouseout',cx,cy);\n" +
        "    fire(h,'mouseover',cx,cy);hov=h;}\n" +
        "  fire(h,'mousemove',cx,cy);\n" +
        // A 3D app raycasts its pointer from pointermove and never looks
        // at mouse events, so without this a click lands wherever the
        // pointer last was - which on a canvas page was nowhere.
        "  fire(h,'pointermove',cx,cy);}\n" +
        "function canScroll(d){var e=document.documentElement;\n" +
        "  var y=window.scrollY||e.scrollTop||0;\n" +
        "  if(d<0)return y>1;\n" +
        "  return y+innerHeight<(e.scrollHeight||0)-2;}\n" +
        // The cursor has to reach EVERY pixel, a fixed menu bar along the
        // top and a consent banner along the bottom included - those are
        // the controls most likely to be pinned to an edge, and so the
        // ones you most need to click. Reserving a margin there and
        // scrolling instead put both permanently out of reach.
        //
        // Scrolling now happens only once the cursor is ALREADY at the
        // edge with nowhere further to go, so a long page is still
        // reachable without leaving the mode - the press that would have
        // moved past the edge scrolls instead.
        // ---- air mouse ----
        // The box has an IMU (LSM6DSR) and the page cannot read it: only
        // the UNCALIBRATED sensor types are published and Chromium's
        // DeviceMotionEvent binds the calibrated ones. The bridge reads
        // them with SensorManager, so this polls AmbientHost once per
        // animation frame - one JNI call a frame, not one per sample.
        //
        // Gravity, not gyro: an integrated rate drifts within seconds,
        // while an accelerometer's angle is absolute and stays put.
        // Tilt sets VELOCITY so that level means stationary - mapping
        // angle straight to position would mean the cursor slides away
        // the moment you rest the box.
        "var mLoop=0,bx=0,by=0,bz=0,g0x=0,g0y=0,g0z=1;\n" +
        "var gsx=0,gsy=0,gsz=0,thX=0,thY=0,capt=0,t0=0,still=0;\n" +
        "function mRead(){try{\n" +
        "  if(!window.AmbientHost||!AmbientHost.motion)return null;\n" +
        "  return JSON.parse(AmbientHost.motion()||'null');\n" +
        "}catch(_){return null}}\n" +
        "function mStop(){if(mLoop)cancelAnimationFrame(mLoop);mLoop=0;\n" +
        "  capt=0;\n" +
        "  try{if(window.AmbientHost&&AmbientHost.motionOn)\n" +
        "    AmbientHost.motionOn(false)}catch(_){}}\n" +
        "function mStart(){\n" +
        "  if(mLoop)return;\n" +
        "  try{if(!window.AmbientHost||!AmbientHost.motionOn)return;\n" +
        "    if(!AmbientHost.motionOn(true))return;}catch(_){return}\n" +
        "  capt=0;t0=0;\n" +
        "  var SX=1,SY=1,PPR=1375,DZ=0.03,CK=0.02;\n" +
        "  var wr=function(a){while(a>Math.PI)a-=2*Math.PI;\n" +
        "    while(a<-Math.PI)a+=2*Math.PI;return a};\n" +
        "  var step=function(){\n" +
        "    mLoop=0;\n" +
        "    if(!curMode){mStop();return}\n" +
        "    var m=mRead();\n" +
        "    if(m&&m.on&&m.gx!=null){\n" +
        "      var now=(window.performance&&performance.now)\n" +
        "        ?performance.now():Date.now();\n" +
        "      var dt=t0?Math.min(0.05,(now-t0)/1000):0.016;\n" +
        "      t0=now;\n" +
        "      if(!capt){gsx=m.ax;gsy=m.ay;gsz=m.az;}\n" +
        "      else{gsx+=(m.ax-gsx)*0.12;gsy+=(m.ay-gsy)*0.12;\n" +
        "        gsz+=(m.az-gsz)*0.12;}\n" +
        "      var gl=Math.sqrt(gsx*gsx+gsy*gsy+gsz*gsz)||1;\n" +
        "      var gX=gsx/gl,gY=gsy/gl,gZ=gsz/gl;\n" +
        "      if(!capt){\n" +
        "        g0x=gX;g0y=gY;g0z=gZ;thX=0;thY=0;still=0;capt=1;\n" +
        "        cx=innerWidth/2;cy=innerHeight/2;draw();hover();\n" +
        "      }else{\n" +
        "        var wx=m.gx-bx,wy=m.gy-by,wz=m.gz-bz;\n" +
        "        var mag=Math.abs(wx)+Math.abs(wy)+Math.abs(wz);\n" +
        "        if(mag<0.14)still++;else still=0;\n" +
        "        if(still>20){bx+=(m.gx-bx)*0.004;\n" +
        "          by+=(m.gy-by)*0.004;bz+=(m.gz-bz)*0.004;}\n" +
        "        if(wx>DZ||wx<-DZ)thX+=wx*dt;\n" +
        "        if(wy>DZ||wy<-DZ)thY+=wy*dt;\n" +
        "        var pX=gY*gY+gZ*gZ,qX=g0y*g0y+g0z*g0z;\n" +
        "        if(pX>0.25&&qX>0.25)thX+=(wr(Math.atan2(gY,gZ)-\n" +
        "          Math.atan2(g0y,g0z))-thX)*CK*pX;\n" +
        "        var pY=gX*gX+gZ*gZ,qY=g0x*g0x+g0z*g0z;\n" +
        "        if(pY>0.25&&qY>0.25)thY+=(wr(Math.atan2(g0x,g0z)-\n" +
        "          Math.atan2(gX,gZ))-thY)*CK*pY;\n" +
        "        var nx=innerWidth/2+SX*thY*PPR;\n" +
        "        var ny=innerHeight/2-SY*thX*PPR;\n" +
        "        if(ny<2&&canScroll(-1)){try{scrollBy(0,-14)}catch(_){}}\n" +
        "        if(ny>innerHeight-2&&canScroll(1)){\n" +
        "          try{scrollBy(0,14)}catch(_){}}\n" +
        "        nx=Math.max(2,Math.min(innerWidth-2,nx));\n" +
        "        ny=Math.max(2,Math.min(innerHeight-2,ny));\n" +
        "        if(Math.abs(nx-cx)>0.4||Math.abs(ny-cy)>0.4){\n" +
        "          cx=nx;cy=ny;draw();hover();}\n" +
        "      }\n" +
        "    }\n" +
        "    mLoop=requestAnimationFrame(step);\n" +
        "  };\n" +
        "  mLoop=requestAnimationFrame(step);\n" +
        "}\n" +
        "window.__ambientLevel=function(){capt=0;\n" +
        "  flash('CENTRED');return true;};\n" +
        "function nudge(dir,fast){var step=fast?54:16;\n" +
        "  if(dir==='left')cx=Math.max(2,cx-step);\n" +
        "  else if(dir==='right')cx=Math.min(innerWidth-2,cx+step);\n" +
        "  else if(dir==='up'){\n" +
        "    if(cy>2)cy=Math.max(2,cy-step);\n" +
        "    else if(canScroll(-1)){try{scrollBy(0,-step*3)}catch(_){}}\n" +
        "  }else{\n" +
        "    if(cy<innerHeight-2)cy=Math.min(innerHeight-2,cy+step);\n" +
        "    else if(canScroll(1)){try{scrollBy(0,step*3)}catch(_){}}\n" +
        "  }\n" +
        "  draw();hover();}\n" +
        // ---- timeline control ----
        // A player's scrub bar is a custom widget that wants a real drag:
        // mousedown, a stream of mousemoves, mouseup. Synthesising that
        // with a d-pad is hopeless, and half of them ignore a synthetic
        // press anyway. So do not touch the bar at all - take the <video>
        // and set currentTime, which every player on earth is built on.
        "var scrub=null,sb=null;\n" +
        "function fmt(t){t=Math.max(0,Math.round(t||0));\n" +
        "  var h=Math.floor(t/3600),m=Math.floor(t%3600/60),s=t%60;\n" +
        "  function p(n){return (n<10?'0':'')+n;}\n" +
        "  return (h?h+':'+p(m):''+m)+':'+p(s);}\n" +
        "function bar(){\n" +
        "  if(!sb){sb=document.createElement('div');\n" +
        "    sb.style.cssText='position:fixed;left:50%;bottom:13%;'+\n" +
        "      'transform:translateX(-50%);z-index:2147483647;'+\n" +
        "      'pointer-events:none;min-width:320px;font:600 13px system-ui;'+\n" +
        "      'letter-spacing:.1em;color:#fff;background:rgba(0,0,0,.8);'+\n" +
        "      'padding:10px 14px;border-radius:6px;display:none';\n" +
        "    document.documentElement.appendChild(sb);}\n" +
        "  return sb;}\n" +
        "function showScrub(){var v=scrub,e=bar();\n" +
        "  if(!v||!v.isConnected){e.style.display='none';return;}\n" +
        "  var d=v.duration,p=v.currentTime||0;\n" +
        "  var pct=(isFinite(d)&&d>0)?(100*p/d):0;\n" +
        "  e.innerHTML='<div style=\"display:flex;justify-content:space-between;'+\n" +
        "    'gap:24px\"><span>TIMELINE &#9668;&#9658; 10s &#9650;&#9660; 60s'+\n" +
        "    ' &#183; OK done</span><span>'+fmt(p)+' / '+\n" +
        "    (isFinite(d)?fmt(d):'live')+'</span></div>'+\n" +
        "    '<div style=\"height:4px;background:rgba(255,255,255,.25);'+\n" +
        "    'margin-top:8px;border-radius:2px;overflow:hidden\">'+\n" +
        "    '<div style=\"height:100%;background:#6cf;width:'+\n" +
        "    pct.toFixed(1)+'%\"></div></div>';\n" +
        "  e.style.display='block';}\n" +
        "function startScrub(v){scrub=v;showScrub();flash('TIMELINE');}\n" +
        "function endScrub(){scrub=null;bar().style.display='none';\n" +
        "  flash('CURSOR');}\n" +
        "function seek(dt){var v=scrub;if(!v)return;\n" +
        "  var d=v.duration;\n" +
        "  if(!isFinite(d)||d<=0){flash('LIVE - NO TIMELINE');return;}\n" +
        "  try{v.currentTime=\n" +
        "    Math.max(0,Math.min(d-0.25,(v.currentTime||0)+dt))}catch(_){}\n" +
        "  showScrub();}\n" +
        "function pickVideo(){var vs=vids(),best=null,ba=0;\n" +
        "  for(var i=0;i<vs.length;i++){var v=vs[i];\n" +
        "    var r=v.getBoundingClientRect(),a=r.width*r.height;\n" +
        "    if(a<1600)continue;\n" +
        "    if(cx>=r.left&&cx<=r.right&&cy>=r.top&&cy<=r.bottom+60)return v;\n" +
        "    if(a>ba){best=v;ba=a;}}\n" +
        "  return best;}\n" +
        "function holdTimeline(){var v=pickVideo();\n" +
        "  if(!v){flash('NO VIDEO HERE');return;}\n" +
        "  if(!isFinite(v.duration)||v.duration<=0){\n" +
        "    flash('LIVE - NO TIMELINE');return;}\n" +
        "  startScrub(v);}\n" +
        "var okDown=false,okHeld=false,okT=0;\n" +
        "function clickAt(){var h=null;\n" +
        "  if(vrOn)hover();\n" +
        "  try{h=document.elementFromPoint(cx,cy)}catch(_){}\n" +
        // OK is what leaves the timeline again, so the mode cannot trap.
        "  if(scrub){endScrub();return true;}\n" +
        "  if(!h)return false;\n" +
        // A bare <video> with no control under the pointer: play or
        // pause is the only thing a click can sensibly mean.
        "  if((h.tagName||'').toUpperCase()==='VIDEO'){\n" +
        "    try{if(h.paused){h.play();flash('PLAY')}\n" +
        "        else{h.pause();flash('PAUSE')}\n" +
        "    return true;}catch(_){}\n" +
        "  }\n" +
        "  try{if(window.AmbientHost&&AmbientHost.tapAt){\n" +
        "    var vv=window.visualViewport,dpr=window.devicePixelRatio||1;\n" +
        "    var sc=vv?vv.scale:1,ox=vv?vv.offsetLeft:0,oy=vv?vv.offsetTop:0;\n" +
        "    if(AmbientHost.tapAt((cx-ox)*sc*dpr,(cy-oy)*sc*dpr)){\n" +
        "      tapT=Date.now();return true;}}\n" +
        "  }catch(_){}\n" +
        "  try{h.focus({preventScroll:true})}catch(_){}\n" +
        "  fire(h,'pointerdown',cx,cy);fire(h,'mousedown',cx,cy);\n" +
        "  fire(h,'pointerup',cx,cy);fire(h,'mouseup',cx,cy);\n" +
        "  try{h.click()}catch(_){}\n" +
        "  return true;}\n" +
        // A tap is a 60ms touch, but Chromium will not hand the page the
        // finger-up until it has answered the finger-down - so on a page
        // busy building a 3D scene the up arrived 2.4s late, the browser
        // called it a LONG PRESS, selected the button's text and cancelled
        // the click. Measured on the VR site's splash, first OK after load.
        // So for a few seconds after our own tap (and all through a held
        // drag) a long press is refused, and a tap that became one is
        // finished by hand with a click where it landed.
        "var tapT=0,lpX=null;\n" +
        "function ourTouch(){return Date.now()-tapT<4000||dragOn;}\n" +
        "document.addEventListener('selectstart',function(e){\n" +
        "  if(ourTouch())e.preventDefault();},true);\n" +
        "document.addEventListener('contextmenu',function(e){\n" +
        "  if(!ourTouch())return;\n" +
        "  e.preventDefault();e.stopImmediatePropagation();\n" +
        "  if(!dragOn)lpX=[e.target,e.clientX,e.clientY];},true);\n" +
        "document.addEventListener('pointerup',function(e){\n" +
        "  if(!lpX)return;var l=lpX;lpX=null;tapT=0;\n" +
        "  setTimeout(function(){try{l[0].dispatchEvent(new MouseEvent(\n" +
        "    'click',{bubbles:true,cancelable:true,composed:true,view:window,\n" +
        "    clientX:l[1],clientY:l[2],button:0,detail:1}))}catch(_){}},0);},\n" +
        "  true);\n" +
        // Called from onNewIntent. The shortcut button is FREE on a
        // launched site - __ambientRelaunch only exists on AMBIENT's own
        // page - so one hardware button means the playback lock at home
        // and the cursor toggle out here, with no collision.
        "function curToggle(){\n" +
        "  curMode=!curMode;\n" +
        // While VR controls run the cursor is theirs, not the site's remembered mode.
        "  if(!vrOn){try{localStorage.setItem('__ambCur',curMode?'1':'0')}\n" +
        "  catch(_){}}\n" +
        "  if(curMode){if(cur)cur.classList.remove('__ambsel');cur=null;\n" +
        "    cx=innerWidth/2;cy=innerHeight/2;hover();mStart();}\n" +
        "  else {mStop();if(hov){fire(hov,'mouseout',cx,cy);hov=null;}\n" +
        "    if(scrub){scrub=null;bar().style.display='none';}}\n" +
        "  draw();\n" +
        "  if(!vrOn)flash(curMode?'CURSOR':'HIGHLIGHT');}\n" +
        // ---- VR pages: POINT and LOOK ----
        // A 360 / VR page gets controls of its own, because the first version -
        // the box steering the view all the time - was hard to control and swung
        // the page's main panel off the glasses. Measured against the site it was
        // built for: a headset app whose whole UI is panels in a 3D scene.
        //
        // POINT (the default on a 3D app): the view HOLDS STILL, centred, and the
        // box is a pointer - the dot - exactly like a VR controller's ray. OK
        // clicks what it points at; holding OK and moving the box drags (a real
        // touch, so lists scroll and empty space turns the view the site's own
        // way). Left/right turn the view in 30 degree steps, up/down scroll the
        // panel under the dot, BACK swings back to straight ahead.
        //
        // LOOK (the default on a plain 360 viewer; the shortcut button switches):
        // the box turns the view, smoothed, with a dead zone so a resting hand
        // does nothing, and a reticle in the middle that OK clicks.
        //
        // Both steer either a page that reads the orientation sensor (LOOK sends
        // what a phone held upright would) or a react-three-fiber OrbitControls
        // found through the React hook in LOOK_HOOK - headset apps never read
        // the sensor, they fall back to drag-to-orbit.
        //
        // No setting per page: VR controls start themselves on a page that both
        // subscribes to the sensor and draws a large canvas, carries a known
        // viewer's markings, or has an orbit camera standing inside its scene.
        // Two quick presses of the shortcut switch them on or off by hand, and
        // that choice is remembered for the site.
        "var vrOn=false,vrAuto=false,vrOff=false,vrHref=location.href,vrMiss=0;\n" +
        "var vrNever=false;\n" +
        "try{vrNever=localStorage.getItem('__ambLook')==='0'}catch(_){}\n" +
        "var lookOn=false,lLoop=0,lYaw=0,lYaw0=0,lPit=0,lRef=null,lT0=0,lG=null;\n" +
        "var lastRocket=0,bYaw=0,bPit=0,sYaw=0,sPit=0,vYaw=0,vPit=0,tw=0;\n" +
        "var dragOn=false,lCtl=null,lCtlAt=0,lAz0=null;\n" +
        // A camera orbiting a target a metre away (or with inverted drag) is a
        // viewer standing INSIDE a scene looking out - a product turntable
        // orbits from much further back.
        // Rescanned every 3s even once found: opening a room can mount a new
        // control, and a cached dead one would turn nothing. A new control's
        // own starting angle is its straight ahead.
        "function orbitFind(){\n" +
        "  if(Date.now()-lCtlAt<3000)return lCtl;\n" +
        "  lCtlAt=Date.now();var got=null;\n" +
        "  try{if(window.__ambRoots)__ambRoots.forEach(function(r){\n" +
        "    var c=r.containerInfo;if(got||!c||!c.getState)return;\n" +
        "    var s=c.getState();\n" +
        "    if(s.controls&&s.controls.setAzimuthalAngle){got=s.controls;return}\n" +
        "    var st=[r.current],n=0;\n" +
        "    while(st.length&&n++<20000){var f=st.pop(),p=f.memoizedProps;\n" +
        "      if(p&&p.object&&p.object.setAzimuthalAngle&&\n" +
        "        p.object.setPolarAngle){got=p.object;return}\n" +
        "      if(f.child)st.push(f.child);if(f.sibling)st.push(f.sibling);}\n" +
        "  });}catch(_){}\n" +
        "  if(got!==lCtl){lCtl=got;lAz0=null;\n" +
        "    if(got)try{lAz0=got.getAzimuthalAngle()}catch(_){}\n" +
        "    if(!lookOn)bYaw=bPit=vYaw=vPit=0;}\n" +
        "  return lCtl;}\n" +
        // The view as it really is. The site turns it too (a drag), and ◄►/BACK
        // must start from there - BACK trusting its own last write read a
        // dragged-away view as centred and left the room instead.
        "function vSync(){\n" +
        "  if(lookOn||tw)return;\n" +
        "  var c=orbitFind();if(!orbitLook(c))return;\n" +
        "  try{if(lAz0===null)lAz0=c.getAzimuthalAngle();\n" +
        "    var a=c.getAzimuthalAngle()-lAz0;\n" +
        "    while(a>Math.PI)a-=2*Math.PI;while(a<-Math.PI)a+=2*Math.PI;\n" +
        "    vYaw=bYaw=a;vPit=bPit=c.getPolarAngle()-Math.PI/2;}catch(_){}}\n" +
        // Not gated on .enabled: the site disables its orbit for a moment while
        // something in the scene is being dragged, and that must not read as
        // "no longer a VR page".
        "function orbitLook(c){try{return !!(c&&c.object&&c.target&&\n" +
        "  (c.rotateSpeed<0||c.object.position.distanceTo(c.target)<=1.5))}\n" +
        "  catch(_){return false}}\n" +
        "function lookDetect(){\n" +
        "  try{\n" +
        "    if(orbitLook(orbitFind()))return true;\n" +
        "    if(window.AFRAME||window.pannellum||window.krpano||\n" +
        "      window.Marzipano||window.PhotoSphereViewer||\n" +
        "      document.querySelector('a-scene,.ytp-webgl-spherical,'+\n" +
        "        '.ytp-spherical-control,.pnlm-container,.psv-container'))\n" +
        "      return true;\n" +
        "    if(!(window.__ambLookSeen&&window.__ambLookSeen()))return false;\n" +
        "    var cs=document.getElementsByTagName('canvas'),\n" +
        "      A=innerWidth*innerHeight*0.4;\n" +
        "    for(var i=0;i<cs.length;i++){var r=cs[i].getBoundingClientRect();\n" +
        "      if(r.width*r.height>=A&&r.bottom>0&&r.top<innerHeight)\n" +
        "        return true;}\n" +
        "  }catch(_){}\n" +
        "  return false;}\n" +
        // An upright phone: gravity along +y, tipping back along -z. Viewers
        // that fuse devicemotion themselves need it to agree with the angles.
        "function lEmit(y,p,rate,prate){\n" +
        "  var D=180/Math.PI,a=((y*D)%360+360)%360;\n" +
        "  try{window.dispatchEvent(new DeviceOrientationEvent(\n" +
        "    'deviceorientation',{alpha:a,beta:90+p*D,gamma:0,\n" +
        "    absolute:false}))}catch(_){}\n" +
        "  try{var c=Math.cos(p),s=Math.sin(p);\n" +
        "    window.dispatchEvent(new DeviceMotionEvent('devicemotion',{\n" +
        "    acceleration:{x:0,y:0,z:0},\n" +
        "    accelerationIncludingGravity:{x:0,y:9.81*c,z:-9.81*s},\n" +
        "    rotationRate:{alpha:-rate*s*D,beta:prate*D,gamma:rate*c*D},\n" +
        "    interval:16}))}catch(_){}}\n" +
        // The view is yaw/pitch from straight ahead: + yaw turns left, + pitch
        // looks up. On an orbit camera azimuth + turns left and polar pi/2 is level.
        "function viewApply(y,p,rate,prate){\n" +
        "  var c=orbitFind();\n" +
        "  if(orbitLook(c)){\n" +
        "    try{if(lAz0===null)lAz0=c.getAzimuthalAngle();\n" +
        "      if(c.enabled!==false){c.setAzimuthalAngle(lAz0+y);\n" +
        "        c.setPolarAngle(Math.PI/2+p);}}catch(_){}}\n" +
        "  else lEmit(y,p,rate||0,prate||0);\n" +
        "  vYaw=y;vPit=p;}\n" +
        "function centred(){return Math.abs(vYaw)<0.02&&Math.abs(vPit)<0.02;}\n" +
        // Moves the base view. In LOOK the frame loop eases toward it anyway;
        // otherwise a short tween, eased out, so a 30 degree step reads as a turn
        // rather than a cut.
        "function turnTo(y,p,ms){\n" +
        "  bYaw=y;bPit=p;\n" +
        "  if(lookOn)return;\n" +
        "  cancelAnimationFrame(tw);\n" +
        "  var y0=vYaw,p0=vPit,t0=performance.now();\n" +
        "  var st=function(){var k=Math.min(1,(performance.now()-t0)/ms);\n" +
        "    k=k*(2-k);viewApply(y0+(y-y0)*k,p0+(p-p0)*k);\n" +
        "    if(k<1)tw=requestAnimationFrame(st);\n" +
        "    else{tw=0;hover();}};\n" +
        "  tw=requestAnimationFrame(st);}\n" +
        "function recentre(){\n" +
        "  if(lookOn){lRef=null;lYaw0=lYaw;}\n" +
        "  turnTo(0,0,260);flash('STRAIGHT AHEAD');}\n" +
        "function lStop(){if(lLoop)cancelAnimationFrame(lLoop);lLoop=0;\n" +
        "  if(!curMode){try{if(window.AmbientHost&&AmbientHost.motionOn)\n" +
        "    AmbientHost.motionOn(false)}catch(_){}}}\n" +
        // Turning is the gyro's rate about the WORLD vertical (rate . up), so any
        // holding angle works; up/down is pulled toward gravity and cannot drift.
        // The dead zone GATES rather than subtracts (see the air mouse), and the
        // output is eased with a 0.1s time constant so hand tremor never reaches
        // the picture. Up/down is limited to 45 degrees: the content is in front.
        "function lStart(){\n" +
        "  if(lLoop)return;\n" +
        "  try{if(!window.AmbientHost||!AmbientHost.motionOn||\n" +
        "    !AmbientHost.motionOn(true))return;}catch(_){return}\n" +
        "  lRef=null;lT0=0;lG=null;lYaw0=lYaw;lPit=0;\n" +
        "  bYaw=vYaw;bPit=vPit;sYaw=vYaw;sPit=vPit;\n" +
        "  var DZ=0.05,CK=0.03,LIM=0.8,hv=0;\n" +
        "  var wr=function(a){while(a>Math.PI)a-=2*Math.PI;\n" +
        "    while(a<-Math.PI)a+=2*Math.PI;return a};\n" +
        "  var step=function(){\n" +
        "    lLoop=0;\n" +
        "    if(!lookOn)return;\n" +
        "    var m=mRead();\n" +
        "    if(m&&m.on&&m.gx!=null&&(m.ax||m.ay||m.az)){\n" +
        "      var now=performance.now();\n" +
        "      var dt=lT0?Math.min(0.05,(now-lT0)/1000):0.016;lT0=now;\n" +
        "      if(!lG)lG=[m.ax,m.ay,m.az];\n" +
        "      else for(var i=0;i<3;i++)lG[i]+=([m.ax,m.ay,m.az][i]-lG[i])*0.12;\n" +
        "      var gl=Math.sqrt(lG[0]*lG[0]+lG[1]*lG[1]+lG[2]*lG[2])||1;\n" +
        "      var uX=lG[0]/gl,uY=lG[1]/gl,uZ=lG[2]/gl;\n" +
        "      var ang=Math.atan2(uY,uZ),r=0,pr=0;\n" +
        "      if(lRef===null){lRef=ang;lPit=0;}\n" +
        "      else{\n" +
        "        var wx=m.gx-bx,wy=m.gy-by,wz=m.gz-bz;\n" +
        "        var mag=Math.abs(wx)+Math.abs(wy)+Math.abs(wz);\n" +
        "        if(mag<0.14)still++;else still=0;\n" +
        "        if(still>20){bx+=(m.gx-bx)*0.004;\n" +
        "          by+=(m.gy-by)*0.004;bz+=(m.gz-bz)*0.004;}\n" +
        "        r=wx*uX+wy*uY+wz*uZ;pr=wx;\n" +
        "        if(r>DZ||r<-DZ)lYaw+=r*dt;else r=0;\n" +
        "        if(pr>DZ||pr<-DZ)lPit+=pr*dt;else pr=0;\n" +
        "        var q=uY*uY+uZ*uZ;\n" +
        "        if(q>0.25)lPit+=(wr(ang-lRef)-lPit)*CK*q;\n" +
        "      }\n" +
        "      var ty=bYaw+lYaw-lYaw0;\n" +
        "      var tp=Math.max(-LIM,Math.min(LIM,bPit+lPit));\n" +
        "      var k=1-Math.exp(-dt/0.1);\n" +
        "      sYaw+=(ty-sYaw)*k;sPit+=(tp-sPit)*k;\n" +
        "      viewApply(sYaw,sPit,r,pr);\n" +
        // Keep the site's own pointer on the reticle as the scene moves under it.
        "      if(++hv%6===0)hover();\n" +
        "    }\n" +
        "    lLoop=requestAnimationFrame(step);\n" +
        "  };\n" +
        "  lLoop=requestAnimationFrame(step);\n" +
        "}\n" +
        "function vrPoint(quiet){\n" +
        "  if(lookOn){lookOn=false;lStop();bYaw=vYaw;bPit=vPit;}\n" +
        "  if(!curMode)curToggle();\n" +
        "  draw();\n" +
        "  if(!quiet)flash('POINT - OK click, ▲▼ scroll, ◄► turn (in a room: '+\n" +
        "    'previous / next), hold OK + move to scroll or turn');}\n" +
        "function vrLook(){\n" +
        "  if(curMode)curToggle();\n" +
        "  if(dragOn)dragEnd();\n" +
        "  lookOn=true;cx=innerWidth/2;cy=innerHeight/2;lStart();draw();\n" +
        "  flash('LOOK - move the box, OK clicks the middle, shortcut = pointer');}\n" +
        "function vrSet(on,auto,quiet){\n" +
        "  if(on===vrOn)return;\n" +
        "  vrOn=on;vrAuto=on&&!!auto;window.__ambLookOn=on;vrMiss=0;\n" +
        "  if(on){\n" +
        "    if(focusV)exitFocus();\n" +
        "    bYaw=bPit=sYaw=sPit=vYaw=vPit=0;var oc=orbitFind();\n" +
        "    lAz0=null;if(oc)try{lAz0=oc.getAzimuthalAngle()}catch(_){}\n" +
        "    if(orbitLook(oc))vrPoint();else vrLook();}\n" +
        "  else{\n" +
        "    if(lookOn){lookOn=false;lStop();}\n" +
        "    if(dragOn)dragEnd();\n" +
        "    if(curMode)curToggle();\n" +
        "    draw();if(!quiet)flash('VR CONTROLS OFF');}}\n" +
        // Auto-off waits for three misses in a row: a scene re-mounting between
        // two of its own views must not flicker the controls away.
        "function lookPoll(){\n" +
        "  if(location.href!==vrHref){vrHref=location.href;vrOff=false;}\n" +
        "  if(vrOn){nagHide();feedCheck();fpsCheck();}\n" +
        "  if(vrNever||vrOff||(vrOn&&!vrAuto))return;\n" +
        "  var d=lookDetect();\n" +
        "  if(d){vrMiss=0;if(!vrOn)vrSet(true,true);}\n" +
        "  else if(vrOn&&++vrMiss>=3)vrSet(false,false,true);}\n" +
        // Back: a turned view swings home first, then BACK means the page again.
        // Facing forward in a room, BACK is the room's "All Models" - history
        // back would step through every model Next visited before reaching it.
        // The list opens OVER the room (the address does not change), and
        // pressing All Models again leaves it open - so BACK alternates: the
        // next BACK presses the list's own "back to the model" button. Nothing
        // the page exposes says whether the list is open (its panel is built
        // outside React), so this remembers what BACK last did in this room;
        // a list opened or closed with the dot costs at most one extra press.
        "var allShown=false,allPath='';\n" +
        "function vrBack(){if(!vrOn)return false;vSync();\n" +
        "  if(!centred()){recentre();return true;}\n" +
        "  var b=siteBtn(ALL_RE);if(!b)return false;\n" +
        "  if(allShown&&allPath===location.pathname){allShown=false;\n" +
        "    var c=siteBtn(/BackToModel$/);\n" +
        "    if(c){press(c,'BACK TO THE MODEL');return true;}}\n" +
        "  press(b,'ALL MODELS');allShown=true;allPath=location.pathname;\n" +
        "  return true;}\n" +
        "function phys(x,y){var vv=window.visualViewport,dpr=window.devicePixelRatio||1;\n" +
        "  var sc=vv?vv.scale:1,ox=vv?vv.offsetLeft:0,oy=vv?vv.offsetTop:0;\n" +
        "  return [(x-ox)*sc*dpr,(y-oy)*sc*dpr];}\n" +
        // Hold OK = a REAL finger on the glass at the dot, moving with it until
        // OK is released. The wrapper only honours it while OK is physically held.
        // react-three-fiber stores reachable through the React hook.
        "function r3fStores(){var a=[];\n" +
        "  try{if(window.__ambRoots)__ambRoots.forEach(function(r){\n" +
        "    var c=r.containerInfo;if(!c||!c.getState)return;\n" +
        "    var s=c.getState();if(s&&s.scene)a.push(s);});}catch(_){}\n" +
        "  return a;}\n" +
        // Hold OK on an ORBIT page (a 3D app): the first clear move decides.
        // UP/DOWN scrolls what is under the dot - wheel events at the spot OK
        // went down, grabbed like a touchscreen; LEFT/RIGHT turns the view.
        // A real finger drag there only ever turned the scene (the site's orbit
        // takes every touch), so the user could move the picture but never the
        // list - and the site gives no reliable way to tell a panel from empty
        // space (its pointer is its own, and see-through planes sit in front of
        // the video), so the hand says which it means instead of a guess.
        // Elsewhere hold OK is a real finger drag. Its finger travels HALF as
        // far as the dot: a 200px drag turned the site 66 degrees (8 degrees of
        // box); the turn here matches that rate.
        "var dsx=0,dsy=0,DK=0.5,dMode=0,dOrb=false,dLastY=0,dAz0=0;\n" +
        "var WK=2.5,TK=0.0029,DLOCK=12;\n" +
        "function dragAt(){return phys(dsx+(cx-dsx)*DK,dsy+(cy-dsy)*DK);}\n" +
        "function dragBegin(){\n" +
        "  dsx=cx;dsy=cy;dLastY=cy;dMode=0;\n" +
        "  if(orbitLook(orbitFind())){vSync();dAz0=bYaw;dOrb=true;dragOn=true;\n" +
        "    flash('HOLDING - move up/down to scroll, left/right to turn');return;}\n" +
        "  dOrb=false;\n" +
        "  try{var p=phys(cx,cy);\n" +
        "    if(window.AmbientHost&&AmbientHost.dragStart&&\n" +
        "      AmbientHost.dragStart(p[0],p[1])){dragOn=true;\n" +
        "      flash('DRAG - move the box, let go of OK');}}catch(_){}}\n" +
        "function dragMoveTo(){if(!dragOn)return;\n" +
        "  if(dOrb){var dx=cx-dsx,dy=cy-dsy;\n" +
        "    if(!dMode&&Math.max(Math.abs(dx),Math.abs(dy))>DLOCK)\n" +
        "      dMode=Math.abs(dy)>Math.abs(dx)?1:2;\n" +
        "    if(dMode===1){var w=dLastY-cy;\n" +
        "      if(Math.abs(w)>=1){wheelRaw(dsx,dsy,w*WK);dLastY=cy;}}\n" +
        "    else if(dMode===2){bYaw=dAz0+dx*TK;viewApply(bYaw,bPit);}\n" +
        "    return;}\n" +
        "  try{var p=dragAt();AmbientHost.dragMove(p[0],p[1])}catch(_){}}\n" +
        "function dragEnd(){if(!dragOn)return;dragOn=false;\n" +
        "  if(dOrb){dOrb=false;dMode=0;hover();return;}\n" +
        "  try{var p=dragAt();AmbientHost.dragEnd(p[0],p[1])}catch(_){}\n" +
        "  setTimeout(vSync,50);}\n" +
        "function wheelRaw(x,y,dy){var h=null;\n" +
        "  try{h=document.elementFromPoint(x,y)}catch(_){}\n" +
        "  if(!h)return;\n" +
        "  try{h.dispatchEvent(new WheelEvent('wheel',{bubbles:true,\n" +
        "    cancelable:true,composed:true,view:window,clientX:x,clientY:y,\n" +
        "    deltaY:dy,deltaMode:0}))}catch(_){}}\n" +
        // A page's own buttons, pressed by name. A 3D app's buttons are not DOM
        // elements, but its React tree still holds them with their props; the
        // site this was built for names every one (e.g. ...NextModel). Only a
        // mounted, displayed button counts, so a page without one falls through.
        "function siteBtn(re){var hit=null;\n" +
        "  try{if(window.__ambRoots)__ambRoots.forEach(function(r){\n" +
        "    if(hit)return;var st=[r.current],n=0;\n" +
        "    while(st.length&&n++<40000){var f=st.pop();if(!f)continue;\n" +
        "      var p=f.memoizedProps;\n" +
        "      if(p&&typeof p.name==='string'&&typeof p.onClick==='function'&&\n" +
        "        p.display!=='none'&&re.test(p.name)){hit=p;return;}\n" +
        "      st.push(f.child,f.sibling);}});}catch(_){}\n" +
        "  return hit;}\n" +
        "function press(p,label){\n" +
        "  try{p.onClick({stopPropagation:function(){},nativeEvent:{}})}catch(_){}\n" +
        "  flash(label);}\n" +
        "var NEXT_RE=/Next(Model|Video)$/,PREV_RE=/Prev(ious)?(Model|Video)$/;\n" +
        "var ALL_RE=/AllModels$/;\n" +
        // A headset app on a browser without WebXR shows a standing "not seeing
        // it in VR? use a supported headset" banner. Nothing here can satisfy it
        // (WebView has no navigator.xr), so while VR controls run it is hidden -
        // as is the mouse hint beside it ("left-click & drag to look around"),
        // which describes controls this remote does not have.
        "var NAG_RE=/supported headsets?|not seeing it in vr|no vr (device|headset)|drag to look around/i;\n" +
        "function nagHide(){if(!document.body)return;\n" +
        "  try{var w=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT),n;\n" +
        "    while((n=w.nextNode())){if(!NAG_RE.test(n.nodeValue))continue;\n" +
        "      var e=n.parentElement;\n" +
        "      while(e&&e!==document.body){var ps=getComputedStyle(e).position;\n" +
        "        if(ps==='fixed'||ps==='absolute'){\n" +
        "          e.style.setProperty('display','none','important');break;}\n" +
        "        e=e.parentElement;}}}catch(_){}}\n" +
        // The picture went BLACK about a minute into a room, with the stream
        // healthy: frames decoded fine (a 2D copy had the picture, a fresh WebGL
        // upload too), but the site's three.js VideoTexture had stopped at one
        // version. It refreshes only from requestVideoFrameCallback, and on this
        // box that callback chain dies - the decoder drops ~70% of 2880x1440
        // frames. So any video texture that stalls while its video plays is
        // refreshed here every frame until the callbacks come back by themselves.
        // Some rooms offer ONE VR feed, 2160p at 60fps (from a 5760x2880
        // camera), and this box cannot decode it: the site gives up with
        // "couldn't load stream" and empties the <video>. The same room's flat
        // feed (1080p/720p) plays fine on a curved screen. So when a VR page's
        // video stays failed for 3s, the page's own 2D/3D toggle is pressed and
        // its refresh-stream button after it - once per room, so a feed that
        // fails in 2D as well is not flipped back and forth.
        "var feedBad=0,feedDone={};\n" +
        "function feedCheck(){\n" +
        "  var v=document.querySelector('video');\n" +
        "  if(!v||!(v.error||v.networkState===3)){feedBad=0;return;}\n" +
        "  if(++feedBad<3||feedDone[location.pathname])return;\n" +
        "  var t=siteBtn(/Force2D/);if(!t)return;\n" +
        "  feedDone[location.pathname]=1;press(t,'VR FEED TOO BIG FOR THIS BOX - PLAYING 2D');\n" +
        "  setTimeout(function(){var r=siteBtn(/RefreshStream/);\n" +
        "    if(r)try{r.onClick({stopPropagation:function(){},nativeEvent:{}})}\n" +
        "    catch(_){}},400);}\n" +
        // 60fps VR feeds play badly here even when they load: a 2880x1440 60fps
        // room decoded 52 frames/s but only 14/s reached the picture, and after
        // a few minutes the decoder's buffers ran dry and WebGL died. The user
        // chose smooth 2D over that, so a room whose VR feed measures over
        // 40 frames/s for 3s is switched to its flat feed (~30fps), once per
        // room. Only a STEREO frame (2:1 or wider) is counted, so a room already
        // showing its 16:9 flat feed is never toggled back to 3D.
        "var f60={p:'',w:0,f:0,t:0};\n" +
        "function vDecoded(v){try{return v.getVideoPlaybackQuality().totalVideoFrames}\n" +
        "  catch(_){return -1}}\n" +
        "function fpsCheck(){\n" +
        "  var v=document.querySelector('video'),now=performance.now();\n" +
        "  if(!v||v.paused||v.readyState<3||!v.videoHeight||\n" +
        "    v.videoWidth/v.videoHeight<1.9||feedDone[location.pathname]){f60.p='';return;}\n" +
        "  var n=vDecoded(v);if(n<0)return;\n" +
        "  if(f60.p!==location.pathname||f60.w!==v.videoWidth){\n" +
        "    f60={p:location.pathname,w:v.videoWidth,f:n,t:now};return;}\n" +
        "  var dt=(now-f60.t)/1000;if(dt<3)return;\n" +
        "  var fps=(n-f60.f)/dt;f60.f=n;f60.t=now;\n" +
        "  if(fps<=40)return;\n" +
        "  var t=siteBtn(/Force2D/);if(!t)return;\n" +
        "  feedDone[location.pathname]=1;\n" +
        "  press(t,'60FPS VR FEED - PLAYING 2D FOR SMOOTH PLAYBACK');\n" +
        "  setTimeout(function(){var r=siteBtn(/RefreshStream/);\n" +
        "    if(r)try{r.onClick({stopPropagation:function(){},nativeEvent:{}})}\n" +
        "    catch(_){}},400);}\n" +
        "var vtx=[],vtxAt=0;\n" +
        "function vtKeep(){\n" +
        "  if(!window.__ambRoots||!__ambRoots.size)return;\n" +
        "  var now=performance.now();\n" +
        "  if(now-vtxAt>3000){vtxAt=now;vtx=[];\n" +
        "    r3fStores().forEach(function(s){try{s.scene.traverse(function(o){\n" +
        "      var m=o.material;if(!m)return;\n" +
        "      (Array.isArray(m)?m:[m]).forEach(function(mm){var t=mm&&mm.map;\n" +
        "        if(t&&t.isVideoTexture&&t.image&&vtx.indexOf(t)<0)vtx.push(t);});\n" +
        "    })}catch(_){}});}\n" +
        "  //! Only a NEW frame is copied. Copying every tick whether or not one had\n" +
        "  //! arrived held the decoder's hardware buffers: after minutes of a 1440p60\n" +
        "  //! room the reader queue ran dry (\"no buffers currently available\"), the\n" +
        "  //! copy failed as GL_OUT_OF_MEMORY and Chromium dropped the whole WebGL\n" +
        "  //! context - a white screen with the sound still playing.\n" +
        "  vtx.forEach(function(t){var v=t.image;\n" +
        "    if(v.paused||v.readyState<2){t.__ambK=false;t.__ambV=t.version;\n" +
        "      t.__ambT=now;return;}\n" +
        "    if(t.__ambK){if(t.version!==t.__ambV){t.__ambK=false;t.__ambT=now;}\n" +
        "      else{var f=vFrames(v);if(f!==t.__ambF){t.__ambF=f;t.needsUpdate=true;}}\n" +
        "      t.__ambV=t.version;return;}\n" +
        "    if(t.version!==t.__ambV){t.__ambV=t.version;t.__ambT=now;}\n" +
        "    else if(now-t.__ambT>300){t.__ambK=true;t.__ambF=vFrames(v);\n" +
        "      t.needsUpdate=true;t.__ambV=t.version;}});}\n" +
        // Frames actually shown so far (dropped ones bring no new picture);
        // the clock where the browser does not count them.
        "function vFrames(v){try{var q=v.getVideoPlaybackQuality();\n" +
        "  return q.totalVideoFrames-q.droppedVideoFrames}catch(_){}\n" +
        "  return v.currentTime;}\n" +
        "setInterval(function(){try{vtKeep()}catch(_){}},33);\n" +
        // If WebGL is lost anyway, the page cannot get it back by itself, but a
        // reload does - measured: after the loss new contexts came back null, and
        // one reload later they worked. So a VR page reloads itself, at most
        // once in 30s (a page that keeps losing it is left alone, with a note),
        // and after that reload the page's own "Enter VR" splash is stepped
        // past, so the user lands back in the room instead of on the gate.
        // NOT straight away: after a real loss Chromium refuses new WebGL for a
        // while, and a reload 1.5s later brought the site back with no 3D scene
        // at all (a forced loseContext() in testing does not trigger that block,
        // which is how it got through). So it waits at least 10s, then until a
        // test context can actually be made, and gives up waiting at 60s. If the
        // page restores the context itself meanwhile, nothing is reloaded.
        "var GLR='__ambGlRecover',glrIv=0;\n" +
        "function glrAt(){try{return +sessionStorage.getItem(GLR)||0}catch(_){return 0}}\n" +
        "function glOk(){try{var c=document.createElement('canvas');\n" +
        "  var g=c.getContext('webgl2')||c.getContext('webgl');if(!g)return false;\n" +
        "  var x=g.getExtension('WEBGL_lose_context');if(x)x.loseContext();\n" +
        "  return true;}catch(_){return false}}\n" +
        "document.addEventListener('webglcontextlost',function(){\n" +
        "  if(!vrOn||glrIv)return;\n" +
        "  if(Date.now()-glrAt()<60000){\n" +
        "    flash('3D VIEW CRASHED AGAIN - RELOAD THE PAGE TO RETRY');return;}\n" +
        "  flash('3D VIEW CRASHED - RECOVERING, ABOUT 10 SECONDS');var t0=Date.now();\n" +
        "  glrIv=setInterval(function(){var dt=Date.now()-t0;\n" +
        "    if(dt<10000||(dt<60000&&!glOk()))return;\n" +
        "    clearInterval(glrIv);glrIv=0;\n" +
        "    try{sessionStorage.setItem(GLR,String(Date.now()))}catch(_){}\n" +
        "    location.reload();},1000);},true);\n" +
        "document.addEventListener('webglcontextrestored',function(){\n" +
        "  if(glrIv){clearInterval(glrIv);glrIv=0;flash('3D VIEW BACK');}},true);\n" +
        "(function(){if(Date.now()-glrAt()>30000)return;var n=0,hit=0;\n" +
        "  var iv=setInterval(function(){if(++n>40){clearInterval(iv);return;}\n" +
        "    var bs=document.querySelectorAll('button'),b=null;\n" +
        "    for(var i=0;i<bs.length;i++)if(/^\\s*enter vr\\s*$/i.test(bs[i].textContent)&&\n" +
        "      bs[i].getClientRects().length)b=bs[i];\n" +
        "    if(b){hit++;try{b.click()}catch(_){}}\n" +
        "    else if(hit)clearInterval(iv);},1000);})();\n" +
        // A 3D app scrolls its panels from wheel events at the pointer.
        "function wheelAt(dir,rep){var h=null;\n" +
        "  try{h=document.elementFromPoint(cx,cy)}catch(_){}\n" +
        "  if(!h)return;\n" +
        "  try{h.dispatchEvent(new WheelEvent('wheel',{bubbles:true,\n" +
        "    cancelable:true,composed:true,view:window,clientX:cx,clientY:cy,\n" +
        "    deltaY:dir*(rep?60:120),deltaMode:0}))}catch(_){}\n" +
        "  //! the panel moved under a still pointer: re-aim so its hover follows\n" +
        "  clearTimeout(wheelAt.t);wheelAt.t=setTimeout(hover,250);}\n" +
        // On a page with its own Previous / Next buttons (a model's room) the
        // user wants those far more than a 30 degree turn - they are the two
        // most used controls there - so left/right press them, once per press
        // (a held key does not race through the list). Turning there is still
        // hold OK and move, or LOOK.
        "function vrKey(ev,k,d){\n" +
        "  if(d==='left'||d==='right'){\n" +
        "    var sb=siteBtn(d==='left'?PREV_RE:NEXT_RE);\n" +
        "    if(sb){if(!ev.repeat)press(sb,d==='left'?'◄ PREVIOUS':'NEXT ►');\n" +
        "      return;}\n" +
        "    if(!ev.repeat)vSync();\n" +
        "    var s=ev.repeat?0.07:Math.PI/6;\n" +
        "    turnTo(bYaw+(d==='left'?s:-s),bPit,ev.repeat?60:220);}\n" +
        "  else if(d)wheelAt(d==='up'?-1:1,ev.repeat===true);\n" +
        "  else if(!ev.repeat){okDown=true;okHeld=false;clearTimeout(okT);\n" +
        "    okT=setTimeout(function(){\n" +
        "      if(okDown&&!okHeld){okHeld=true;if(!lookOn)dragBegin();}},450);}}\n" +
        // The shortcut button. On a VR page one press switches POINT and LOOK;
        // elsewhere it is the cursor, as before. A second press within 0.7s
        // undoes that and switches the VR controls themselves - the same no-timer
        // rule as the double-right skip, so a single press responds at once.
        "window.__ambientCursor=function(){\n" +
        "  var now=Date.now();\n" +
        "  if(now-lastRocket<700){lastRocket=0;\n" +
        "    if(vrOn){if(lookOn)vrPoint(true);else vrLook();}else curToggle();\n" +
        "    var on=!vrOn;vrOff=!on;vrNever=!on;\n" +
        "    try{localStorage.setItem('__ambLook',on?'1':'0')}catch(_){}\n" +
        "    vrSet(on,false);return true;}\n" +
        "  lastRocket=now;\n" +
        "  if(vrOn){if(lookOn)vrPoint();else vrLook();}else curToggle();\n" +
        "  return true;};\n" +
        "var focusV=null,fSaved=[],fScroll=0,lastOk=0,loadAt=Date.now(),fbT=0;\n" +
        "function fSet(el,css){fSaved.push([el,el.getAttribute('style')]);\n" +
        "  el.style.cssText+=';'+css;}\n" +
        "function enterFocus(v){\n" +
        "  if(focusV||!v||!v.isConnected)return;\n" +
        "  focusV=v;fSaved=[];fScroll=window.scrollY||0;\n" +
        "  try{\n" +
        "    fSet(document.documentElement,'background:#000 !important;'+\n" +
        "      'overflow:hidden !important');\n" +
        "    fSet(document.body,'visibility:hidden !important;'+\n" +
        "      'overflow:hidden !important;background:#000 !important');\n" +
        "    for(var n=v.parentElement;n&&n!==document.body&&\n" +
        "        n!==document.documentElement;n=n.parentElement)\n" +
        "      fSet(n,'transform:none !important;filter:none !important;'+\n" +
        "        'perspective:none !important;contain:none !important;'+\n" +
        "        'will-change:auto !important;backdrop-filter:none !important;'+\n" +
        "        'transform-style:flat !important;translate:none !important;'+\n" +
        "        'scale:none !important;rotate:none !important');\n" +
        "    fSet(v,'position:fixed !important;left:0 !important;'+\n" +
        "      'top:0 !important;width:100vw !important;height:100vh !important;'+\n" +
        "      'max-width:none !important;max-height:none !important;'+\n" +
        "      'margin:0 !important;z-index:2147483640 !important;'+\n" +
        "      'object-fit:contain !important;background:#000 !important;'+\n" +
        "      'visibility:visible !important;transform:none !important');\n" +
        "    var r=v.getBoundingClientRect();\n" +
        "    if(Math.abs(r.top)>1||Math.abs(r.left)>1){\n" +
        "      v.style.setProperty('top',(-r.top)+'px','important');\n" +
        "      v.style.setProperty('left',(-r.left)+'px','important');}\n" +
        "  }catch(_){}\n" +
        "  if(hov){fire(hov,'mouseout',cx,cy);hov=null;}\n" +
        "  draw();flash('PLAYER - BACK returns to the page');}\n" +
        "function exitFocus(){\n" +
        "  if(!focusV)return false;\n" +
        "  for(var i=fSaved.length-1;i>=0;i--){var e=fSaved[i][0],st=fSaved[i][1];\n" +
        "    try{if(st===null)e.removeAttribute('style');\n" +
        "      else e.setAttribute('style',st)}catch(_){}}\n" +
        "  fSaved=[];focusV=null;scrub=null;bar().style.display='none';\n" +
        "  try{scrollTo(0,fScroll)}catch(_){}\n" +
        "  draw();flash('PAGE');return true;}\n" +
        "window.__ambientBack=function(){return exitFocus()||vrBack();};\n" +
        "document.addEventListener('playing',function(e){var v=e.target;\n" +
        "  if(focusV||!v||(v.tagName||'').toUpperCase()!=='VIDEO')return;\n" +
        "  if(vrOn||lookDetect())return;\n" +
        "  var now=Date.now();\n" +
        "  if(now-lastOk>3000&&now-loadAt>10000)return;\n" +
        "  if(v.muted)return;\n" +
        "  var r=v.getBoundingClientRect();\n" +
        "  if(r.width<innerWidth*0.3)return;\n" +
        "  enterFocus(v);},true);\n" +
        "function focusKey(k,d,rep){\n" +
        "  if(k==='Enter'){if(!rep){try{\n" +
        "    if(focusV.paused){focusV.play();flash('PLAY')}\n" +
        "    else{focusV.pause();flash('PAUSE')}}catch(_){}}\n" +
        "    return;}\n" +
        "  var dd=d==='left'?-10:d==='right'?10:d==='up'?60:-60;\n" +
        "  if(rep&&(d==='left'||d==='right'))dd*=3;\n" +
        "  scrub=focusV;seek(dd);clearTimeout(fbT);\n" +
        "  fbT=setTimeout(function(){if(focusV){scrub=null;\n" +
        "    bar().style.display='none'}},2500);}\n" +
        "document.addEventListener('keyup',function(ev){\n" +
        "  if(ev.key!=='Enter'||!okDown)return;\n" +
        "  okDown=false;clearTimeout(okT);\n" +
        "  if(vrOn){if(okHeld)dragEnd();else clickAt();}\n" +
        "  else if(curMode&&!okHeld&&!scrub)clickAt();\n" +
        "  ev.preventDefault();ev.stopPropagation();\n" +
        "},true);\n" +
        "document.addEventListener('keydown',function(ev){\n" +
        "  var k=ev.key,d=null;\n" +
        "  if(k==='ArrowRight')d='right';else if(k==='ArrowLeft')d='left';\n" +
        "  else if(k==='ArrowDown')d='down';else if(k==='ArrowUp')d='up';\n" +
        "  if(!d&&k!=='Enter')return;\n" +
        "  if(k==='Enter'&&!ev.repeat)lastOk=Date.now();\n" +
        "  if(focusV&&!focusV.isConnected)exitFocus();\n" +
        "  if(focusV&&!typing()){focusKey(k,d,ev.repeat===true);\n" +
        "    ev.preventDefault();ev.stopPropagation();return;}\n" +
        "  if(vrOn&&!typing()){vrKey(ev,k,d);\n" +
        "    ev.preventDefault();ev.stopPropagation();return;}\n" +
        "  if(curMode&&!typing()){\n" +
        "    if(scrub){\n" +
        "      if(d==='left')seek(ev.repeat?-30:-10);\n" +
        "      else if(d==='right')seek(ev.repeat?30:10);\n" +
        "      else if(d==='up')seek(60);\n" +
        "      else if(d==='down')seek(-60);\n" +
        "      else endScrub();\n" +
        "      ev.preventDefault();ev.stopPropagation();return;}\n" +
        "    if(d){nudge(d,ev.repeat===true);\n" +
        "      ev.preventDefault();ev.stopPropagation();return;}\n" +
        "    if(!ev.repeat){okDown=true;okHeld=false;\n" +
        "      clearTimeout(okT);okT=setTimeout(function(){\n" +
        "        if(okDown&&!okHeld){okHeld=true;holdTimeline();}\n" +
        "      },500);}\n" +
        "    ev.preventDefault();ev.stopPropagation();return;}\n" +
        "  if(typing()){\n" +
        // In a text field the keys belong to the field: left/right are the
        // text cursor and Enter submits. Up/down are the way OUT - without
        // them a field you have finished with is a trap, since the page
        // keeps focus after the keyboard closes.
        "    if(d==='up'||d==='down'){\n" +
        "      try{document.activeElement.blur()}catch(_){}\n" +
        "      if(move(d)){ev.preventDefault();ev.stopPropagation();}\n" +
        "    }\n" +
        "    return;}\n" +
        "  if(d){if(move(d)){ev.preventDefault();ev.stopPropagation();}return;}\n" +
        // Enter with nothing chosen falls through to the page, or a site's
        // own key handling stops working for no visible reason.
        "  if(cur){activate();ev.preventDefault();ev.stopPropagation();}\n" +
        "},true);\n" +
        // ---- fixed chrome sitting on top of a playing video ----
        // A site pins its nav to the bottom of the viewport. Over a video
        // that fills the viewport that lands straight across the picture,
        // and on a worn display there is no "rest of the screen" to move it
        // to. Hidden only while something is actually playing and restored
        // the moment it pauses, so navigation is never taken away. The
        // player's own controls are left alone - anything inside the
        // player's container is its UI, not the site's chrome.
        "var H='__ambhide';\n" +
        "var s2=document.createElement('style');\n" +
        "s2.textContent='.'+H+'{opacity:0!important;'+\n" +
        "  'pointer-events:none!important}';\n" +
        "document.documentElement.appendChild(s2);\n" +
        "function vids(){return [].slice.call(\n" +
        "  document.querySelectorAll('video'));}\n" +
        "function liveVids(){return vids().filter(function(v){\n" +
        "  return !v.paused&&!v.ended;});}\n" +
        // Fixed chrome sits near the top of the DOM, so two levels under
        // body is far enough. Walking every node and calling
        // getComputedStyle on each, once a second, would cost more than the
        // problem it solves.
        "function shallow(){var b=document.body;if(!b)return [];\n" +
        "  var l1=[].slice.call(b.children),out=l1.slice();\n" +
        "  l1.forEach(function(e){\n" +
        "    out=out.concat([].slice.call(e.children));});\n" +
        "  return out;}\n" +
        "function owner(v){var p=v;\n" +
        "  for(var i=0;i<4&&p&&p.parentElement;i++)p=p.parentElement;\n" +
        "  return p;}\n" +
        // NEVER hide a dialog. A modal is fixed-position exactly like a nav
        // bar, so it was eligible for this - and hiding the thing the page
        // is waiting for you to dismiss leaves you stuck behind an
        // invisible wall, which is worse than any nav bar over a film.
        "function dialogish(e,r){\n" +
        "  try{if(e.matches&&e.matches(DLG))return true}catch(_){}\n" +
        "  return r.width>innerWidth*0.6&&r.height>innerHeight*0.5;}\n" +
        "var wasOn=null;\n" +
        "function sweep(){\n" +
        "  var vs=liveVids(),on=vs.length>0;\n" +
        "  if(!on){\n" +
        "    if(wasOn!==false){\n" +
        "      [].slice.call(document.querySelectorAll('.'+H))\n" +
        "        .forEach(function(e){e.classList.remove(H);});\n" +
        "      wasOn=false;}\n" +
        "    return;}\n" +
        "  var roots=vs.map(owner);\n" +
        "  shallow().forEach(function(e){\n" +
        "    if(e.classList.contains(H))return;\n" +
        "    var st;try{st=getComputedStyle(e)}catch(_){return}\n" +
        "    if(st.position!=='fixed'&&st.position!=='sticky')return;\n" +
        "    var r=e.getBoundingClientRect();\n" +
        "    if(r.height<10||r.width<50)return;\n" +
        "    if(dialogish(e,r))return;\n" +
        "    for(var i=0;i<roots.length;i++)\n" +
        "      if(roots[i]&&roots[i].contains(e))return;\n" +
        "    e.classList.add(H);});\n" +
        "  wasOn=true;}\n" +
        "setInterval(function(){sweep();if(scrub)showScrub();\n" +
        "  try{lookPoll()}catch(_){}},1000);\n" +
        // No auto-selection on load: picking a target unasked moved focus
        // on pages that were working fine.
        //
        // Cursor MODE is a different matter and is restored: it centres a
        // pointer and selects nothing, so it cannot change what OK does
        // to an element. Without this the air mouse has to be switched on
        // again for every page of a site. Deferred because
        // __ambientCursor() hit-tests the document through hover(), and
        // before layout that finds nothing.
        "if(__ambWant&&!curMode)setTimeout(function(){\n" +
        "  try{curToggle()}catch(_){}\n" +
        "},400);\n" +
        // LOOK switched on by hand is remembered for the site.
        "try{if(localStorage.getItem('__ambLook')==='1')\n" +
        "  setTimeout(function(){vrSet(true,false)},600);}catch(_){}\n" +
        "})();";


    private File[] mediaRoots() {
        java.util.List<File> out = new java.util.ArrayList<File>();
        File[] vols = new File("/storage").listFiles();
        if (vols != null) {
            for (File v : vols) {
                if ("self".equals(v.getName())) continue;
                out.add(new File(v, "Music"));
                out.add(new File(v, "AMBIENT/music"));
            }
        }
        out.add(new File("/storage/emulated/0/Music"));
        out.add(new File("/storage/emulated/0/AMBIENT/music"));
        return out.toArray(new File[0]);
    }

    private static boolean isAudio(String name) {
        String n = name.toLowerCase(java.util.Locale.US);
        return n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".aac")
            || n.endsWith(".flac") || n.endsWith(".ogg") || n.endsWith(".oga")
            || n.endsWith(".wav") || n.endsWith(".opus");
    }

    private static String mimeFor(String name) {
        String n = name.toLowerCase(java.util.Locale.US);
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a") || n.endsWith(".aac")) return "audio/mp4";
        if (n.endsWith(".flac")) return "audio/flac";
        if (n.endsWith(".ogg") || n.endsWith(".oga") || n.endsWith(".opus"))
            return "audio/ogg";
        if (n.endsWith(".wav")) return "audio/wav";
        // content:// URIs carry no extension; the decoder sniffs anyway
        return "audio/mpeg";
    }

    /** Depth 5: tracks on this device sit at Music/<artist>/<album>/file. */
    private void scan(File dir, int depth, java.util.List<File> out) {
        if (depth > 5 || out.size() > 400 || dir == null || !dir.isDirectory())
            return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (out.size() > 400) return;
            String n = k.getName();
            if (n.startsWith(".")) continue;      // .thumbnails and friends
            if (k.isDirectory()) scan(k, depth + 1, out);
            else if (isAudio(n)) out.add(k);
        }
    }

    /** Only ever serve from inside a known media root - the page asks for
     *  arbitrary paths, and this is what stops it reading the filesystem. */
    private boolean underMediaRoot(File f) {
        try {
            String c = f.getCanonicalPath();
            for (File r : mediaRoots()) {
                if (c.startsWith(r.getCanonicalPath() + File.separator))
                    return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * The whole file, with a skip() that actually seeks.
     *
     * The WebView asks for byte ranges by calling skip() on this stream.
     * InputStream.skip() reads and discards by default, so a seek an hour
     * into a 2.7GB film would have read a gigabyte off the card first -
     * which is what "it freezes when I start playing" turned out to be
     * once ranging moved back to where it belongs. A FileChannel position
     * is O(1) at any offset.
     */
    private InputStream fullStream(Uri item) {
        android.os.ParcelFileDescriptor pfd = null;
        try {
            pfd = getContentResolver().openFileDescriptor(item, "r");
            if (pfd == null) return null;
            final android.os.ParcelFileDescriptor held = pfd;
            final FileInputStream fis =
                    new FileInputStream(pfd.getFileDescriptor());
            return new InputStream() {
                @Override public int read() throws java.io.IOException {
                    return fis.read();
                }
                @Override public int read(byte[] b, int off, int len)
                        throws java.io.IOException {
                    return fis.read(b, off, len);
                }
                @Override public long skip(long n) throws java.io.IOException {
                    if (n <= 0) return 0;
                    java.nio.channels.FileChannel ch = fis.getChannel();
                    long pos = ch.position(), size = ch.size();
                    long target = Math.min(size, pos + n);
                    ch.position(target);
                    return target - pos;
                }
                @Override public int available() throws java.io.IOException {
                    java.nio.channels.FileChannel ch = fis.getChannel();
                    long a = ch.size() - ch.position();
                    return a > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) a;
                }
                @Override public void close() throws java.io.IOException {
                    try { fis.close(); } finally { held.close(); }
                }
            };
        } catch (Throwable t) {
            try { if (pfd != null) pfd.close(); } catch (Throwable ignored) {}
            return null;
        }
    }

    private WebResourceResponse serveMedia(String url, String rangeHeader) {
        try {
            // ?id= is a track, ?vid= is a video. They live in different
            // MediaStore collections and the same numeric id means different
            // files in each, so the prefix is what picks the collection -
            // guessing would serve the wrong thing rather than nothing.
            boolean video = false;
            int q = url.indexOf("?id=");
            int skip = 4;
            if (q < 0) { q = url.indexOf("?vid="); skip = 5; video = true; }
            if (q < 0) return null;
            long id;
            try { id = Long.parseLong(url.substring(q + skip).trim()); }
            catch (Throwable t) { return null; }
            Uri item = ContentUris.withAppendedId(
                    video ? MediaStore.Video.Media.getContentUri("external")
                          : MediaStore.Audio.Media.getContentUri("external"),
                    id);

            long len = -1;
            android.content.res.AssetFileDescriptor afd = null;
            try {
                afd = getContentResolver().openAssetFileDescriptor(item, "r");
                if (afd != null) len = afd.getLength();
            } catch (Throwable ignored) {
            } finally {
                try { if (afd != null) afd.close(); } catch (Throwable ignored) {}
            }
            if (len < 0) return null;
            String name = item.toString();
            // A content:// URI has no extension, so mimeFor() falls back to
            // audio/mpeg - which would label every video as audio and give
            // the page a <video> element that decodes nothing. The resolver
            // knows the real type; only fall back when it does not.
            String mime = null;
            try { mime = getContentResolver().getType(item); }
            catch (Throwable ignored) {}
            if (mime == null || mime.length() == 0)
                mime = video ? "video/mp4" : mimeFor(name);

            Map<String, String> h = new HashMap<String, String>();
            h.put("Access-Control-Allow-Origin", "*");   // makes the FFT work
            h.put("Accept-Ranges", "bytes");

            /* Hand back the WHOLE resource and set no length.
             *
             * The WebView does its own range handling on an intercepted
             * response - it slices the stream and injects the correct
             * Content-Length itself. Anything set here is appended as a
             * SECOND value, and Chromium aborts a response whose
             * Content-Length contradicts itself. That is what every failed
             * seek was: "Content-Length: 152030935, 277597911".
             *
             * Serving a pre-sliced 206 was worse - the range then got
             * applied twice, once by this code and again by the WebView,
             * giving "26463959" for a 152MB body. The rule is simply that
             * ranging is not ours to do; the stream's skip() below makes
             * the WebView's own seek O(1).
             */
            InputStream in = fullStream(item);
            if (in == null) return null;
            /* A ranged request needs the 206 status and a Content-Range -
               answering 200 tells Chromium the range was ignored, and it
               aborts because the body then does not start where it asked.
               The BODY, though, stays whole: the WebView slices it itself
               (via the seeking skip() above) and computes the length. */
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                long start = 0, end = len - 1;
                String[] parts = rangeHeader.substring(6).split("-");
                try {
                    if (parts.length > 0 && parts[0].length() > 0)
                        start = Long.parseLong(parts[0].trim());
                    if (parts.length > 1 && parts[1].length() > 0)
                        end = Long.parseLong(parts[1].trim());
                } catch (Throwable ignored) {}
                if (start < 0 || start >= len) start = 0;
                if (end < start || end >= len) end = len - 1;
                h.put("Content-Range",
                        "bytes " + start + "-" + end + "/" + len);
                return new WebResourceResponse(mime, null, 206,
                        "Partial Content", h, in);
            }
            return new WebResourceResponse(mime, null, 200, "OK", h, in);
        } catch (Throwable t) {
            return new WebResourceResponse("text/plain", "UTF-8", 404,
                    "Not Found", new HashMap<String, String>(),
                    new ByteArrayInputStream(new byte[0]));
        }
    }

    private static String jesc(String v) {
        return v.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }

    private final Host host = new Host();
    /** Written on the UI thread in onPageStarted, read from binder threads. */
    private volatile boolean atAmbient = true;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        // A cockpit should not sleep. This also lets us restore the device's
        // own screensaver settings rather than leaving them disabled.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Makes the page inspectable from Chrome on a tethered computer
        // (chrome://inspect). Without it, diagnosing anything inside the
        // WebView is guesswork from the outside - which is how a stalled
        // video stayed a theory instead of a measurement. This is a
        // sideloaded debug build; there is nothing here worth hiding.
        try { WebView.setWebContentsDebuggingEnabled(true); }
        catch (Throwable ignored) {}
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        web = makeWeb();
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        // Added after the WebView so it draws on top of it when shown.
        nv = new NativeVideo(this, root);
        net = new Net(this);
        setContentView(root);
        web.requestFocus();

        // Opened by Android as the Wi-Fi sign-in app: go straight to the
        // portal instead of the cockpit.
        if (Net.isCaptiveIntent(getIntent())) {
            openCaptive(getIntent());
        } else if (state == null) {
            web.loadUrl(URL);
        } else {
            web.restoreState(state);
        }
    }

    /**
     * Built in a method of its own, rather than inline in onCreate, so a
     * dead renderer can be replaced by a fresh WebView (see
     * onRenderProcessGone). A renderer crash with nothing handling it kills
     * the whole app - measured here, when a test fetch of a 3GB file ran
     * the renderer out of memory and took AMBIENT down with it.
     */
    private WebView makeWeb() {
        final WebView web = new WebView(this);
        web.setBackgroundColor(0xFF000000);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // localStorage: themes, scenes, bookmarks
        s.setMediaPlaybackRequiresUserGesture(false);  // radio starts on OK, not a tap
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);

        // A login flow opens a popup, and with no support for one the page
        // flashed the provider's screen and went black - which reads as a
        // crash rather than as a blocked window. Both of these are
        // meaningless without the WebChromeClient below.
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);

        // The page is served over HTTPS, but most public radio streams are
        // still plain http - 7 of the 8 top Greek stations on
        // radio-browser.info, for instance. Chromium blocks mixed-content
        // media, so those stations failed silently while the https presets
        // played. COMPATIBILITY_MODE re-allows http *media and images* while
        // still blocking http scripts and stylesheets, which is the specific
        // trade this needs - not ALWAYS_ALLOW, which would also let an
        // http script run inside the page's origin.
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        // Keep navigation inside the app; without this an external link would
        // hand off to the cursor-driven browser we are trying to avoid.
        // Also gates the JS bridge: LAUNCH navigates to arbitrary sites, and
        // any page that is loaded can call whatever interface is attached.
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView v, String url, android.graphics.Bitmap f) {
                atAmbient = url == null || url.startsWith(URL);
                // Any new page - a reload included - has forgotten that a
                // film was playing natively, and nothing would ever close
                // the layer. It would sit over the cockpit for good.
                if (nv != null) nv.stopNow();
                dragging = false;   // that finger belonged to the old page
                super.onPageStarted(v, url, f);
                // As early as a page can be reached without androidx -
                // usually ahead of its own scripts, which is what lets
                // LOOK see a 360 viewer subscribe to the sensor.
                if (!atAmbient) {
                    try { v.evaluateJavascript(LOOK_HOOK, null); }
                    catch (Throwable ignored) {}
                    // ...but on a reload the call can land in the OUTGOING
                    // document, and the new one starts without the hook: a
                    // VR site came back with no React roots, so no VR
                    // controls. Repeat it while the page is still young -
                    // the hook is a no-op once installed, and a site's own
                    // scripts take far longer than this to download.
                    final int gen = ++pageGen;
                    for (int ms : new int[] { 40, 120, 300, 700 }) {
                        v.postDelayed(new Runnable() {
                            public void run() {
                                if (gen != pageGen || atAmbient) return;
                                try { web.evaluateJavascript(LOOK_HOOK, null); }
                                catch (Throwable ignored) {}
                            }
                        }, ms);
                    }
                }
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                super.onPageFinished(v, url);
                // Write cookies to disk NOW, not at onPause. A TV app is
                // killed rather than closed - a sideloaded reinstall
                // SIGKILLs it outright - and onPause does not run on a
                // kill, so anything since the last flush is lost. That is
                // exactly a login: signed in, killed, signed out again.
                try { CookieManager.getInstance().flush(); }
                catch (Throwable ignored) {}
                // A launched site gets arrow keys as SCROLLING and nothing
                // else: the WebView has no spatial navigation, so links can
                // be scrolled past but never chosen. This injects the
                // missing half - arrows move a highlight between clickable
                // things, OK activates one.
                if (!atAmbient) {
                    try { v.evaluateJavascript(LOOK_HOOK + SPATIAL_NAV, null); }
                    catch (Throwable ignored) {}
                }
            }

            /* The default cancels every certificate error silently, which
               is a blank page. On this box that is mostly the 2024 boot
               clock - see Net for why the date alone gets a second, exact
               check against network time, and nothing else does. */
            @Override
            public void onReceivedSslError(WebView v, SslErrorHandler h,
                    SslError e) {
                net.onSslError(h, e);
            }

            @Override
            public boolean onRenderProcessGone(WebView v,
                    RenderProcessGoneDetail d) {
                recoverRenderer(v);
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView v, WebResourceRequest req) {
                String u = req.getUrl() != null ? req.getUrl().toString() : "";
                if (atAmbient && u.startsWith(MEDIA_HOST)) {
                    String range = null;
                    try {
                        Map<String, String> hs = req.getRequestHeaders();
                        if (hs != null) range = hs.get("Range");
                    } catch (Throwable ignored) {}
                    return serveMedia(u, range);
                }
                return super.shouldInterceptRequest(v, req);
            }
        });
        /*
         * There is ONE WebView here, so a popup has only one place to go:
         * into it. That suits a sign-in redirect, which is a one-way trip
         * that ends back on the site - and BACK still unwinds it, because
         * loadUrl keeps the history entry.
         *
         * resultMsg does not carry the target URL, so the documented way
         * to learn it is to hand the transport a throwaway WebView and
         * read the first navigation it attempts.
         *
         * None of this makes Google sign-in work. Google refuses OAuth
         * inside an embedded WebView by design (403 disallowed_useragent),
         * because the hosting app can read anything typed into it - which
         * is a good rule, and not one to defeat with a spoofed user agent.
         * Sites that offer an email code instead will work; Google will
         * now fail with a message rather than a black screen.
         */
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog,
                    boolean isUserGesture, android.os.Message resultMsg) {
                final WebView main = view;
                WebView tmp = new WebView(view.getContext());
                tmp.getSettings().setJavaScriptEnabled(true);
                tmp.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v,
                            WebResourceRequest req) {
                        String u = req.getUrl() != null
                                ? req.getUrl().toString() : null;
                        if (u != null) {
                            Log.i(TAG, "popup -> " + u);
                            main.loadUrl(u);
                        }
                        v.destroy();
                        return true;
                    }
                });
                WebView.WebViewTransport t =
                        (WebView.WebViewTransport) resultMsg.obj;
                t.setWebView(tmp);
                resultMsg.sendToTarget();
                return true;
            }

            /* A page that closes its own window used to leave a black
               surface behind. Step back instead, so the site reappears. */
            @Override
            public void onCloseWindow(WebView w) {
                if (w != null && w.canGoBack()) w.goBack();
            }

            /* Without this the console went nowhere, which is why a failed
               login was indistinguishable from a crash. */
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i(TAG, "console " + m.messageLevel() + ": "
                        + m.message() + "  @" + m.sourceId()
                        + ":" + m.lineNumber());
                return true;
            }
        });

        web.addJavascriptInterface(host, "AmbientHost");

        // Logins on sites opened from LAUNCH. Persistent cookies and site
        // localStorage already survive a restart, but two defaults get in the
        // way: WebView blocks THIRD-PARTY cookies by default, which breaks
        // most "sign in with..." redirect flows, and cookies are only written
        // to disk on a clean shutdown, so a force-stop loses a fresh session.
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(web, true);
        } catch (Throwable ignored) {}

        return web;
    }

    /** Android chose AMBIENT to sign in to a Wi-Fi network. */
    private void openCaptive(android.content.Intent i) {
        if (nv != null) nv.stopNow();
        String u = net.takeCaptive(i);
        net.bindIfNeeded();
        Log.i(TAG, "captive portal -> " + u);
        web.loadUrl(u);
        Toast.makeText(this, "Wi-Fi sign-in · BACK twice returns to AMBIENT",
                Toast.LENGTH_LONG).show();
    }

    /** Replace a WebView whose renderer has died, and reload the cockpit. */
    private void recoverRenderer(WebView dead) {
        Log.w(TAG, "renderer gone - rebuilding the WebView");
        try { if (nv != null) nv.stopNow(); } catch (Throwable ignored) {}
        try { root.removeView(dead); } catch (Throwable ignored) {}
        try { dead.destroy(); } catch (Throwable ignored) {}
        if (dead != web) return;
        web = makeWeb();
        root.addView(web, 0, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        web.requestFocus();
        web.loadUrl(URL);
        Toast.makeText(this, "The page crashed and was reloaded",
                Toast.LENGTH_LONG).show();
    }

    /**
     * The shortcut ("rocket") button launches AMBIENT. When AMBIENT is
     * ALREADY in front, singleTask means the system delivers the launch
     * here instead of starting anything - so the button becomes a spare
     * input the app can use, without claiming a keycode the system
     * intercepts (which is what makes the assistant button unusable).
     *
     * The page turns it into a playback lock. A hardware button is the
     * right unlock precisely because it cannot be pressed by the same
     * accidental brush of the d-pad that the lock exists to ignore.
     */
    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (Net.isCaptiveIntent(intent)) { openCaptive(intent); return; }
        // THIS is the path the shortcut button actually takes, verified on
        // hardware: pressing it while AMBIENT is already in front toggles
        // the lock from here, and onKeyDown never sees a key at all - the
        // system consumes KEY_COPY to perform the launch and delivers the
        // launch here instead.
        //
        // Worth knowing, because it misled me once: `adb shell am start` is
        // NOT equivalent. The system answers that with "Activity not
        // started, its current task has been brought to the front" and
        // delivers no intent, so testing this over ADB shows a dead button
        // that works perfectly in the hand.
        // AMBIENT's own page answers the first; a launched site
        // answers the second. Neither defines the other, so one
        // button means the playback lock at home and the cursor
        // toggle on a site, with nothing to choose between.
        callPage("(window.__ambientRelaunch&&window.__ambientRelaunch())"
               + "||(window.__ambientCursor&&window.__ambientCursor())");
    }

    /** Run a snippet in the page from any thread. */
    private void callPage(final String js) {
        final WebView w = web;
        if (w == null) return;
        w.post(new Runnable() {
            public void run() {
                try { w.evaluateJavascript(js, null); }
                catch (Throwable ignored) {}
            }
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        // flush now rather than trusting a clean exit - a TV app is usually
        // killed, not closed, and an unflushed login is a lost login
        try { CookieManager.getInstance().flush(); } catch (Throwable ignored) {}
        /* A sensor listener left registered in the background is pure
           battery drain on a device that runs off a cell. The page
           re-enables it when it next wants the cursor. */
        motionEnable(false);
        if (nv != null) nv.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (nv != null) nv.onResume();
        // Coming back from Android's Wi-Fi settings: answer for the network
        // just chosen, not the one that was there before.
        if (net != null) net.probe();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) goImmersive();
    }

    /** Hide the system bars so the bezel really does reach the screen edge. */
    private void goImmersive() {
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    /** True while the WebView is showing AMBIENT rather than a launched site. */
    private boolean atHome() {
        String u = web != null ? web.getUrl() : null;
        return u == null || u.startsWith(URL);
    }

    /**
     * BACK means two different things depending on where you are, and
     * getting that wrong stranded people.
     *
     * On AMBIENT it is a navigation key - up one level, leave fullscreen,
     * open the overview - but Android delivers it to the Activity, not the
     * page, so it is forwarded as an Escape keydown.
     *
     * On a site opened by the LAUNCH card it has to behave like a browser.
     * Overriding onKeyDown had shadowed onBackPressed entirely, so BACK sent
     * an Escape that Wikipedia ignored and a second press quit the app:
     * there was no way back to the dashboard at all. Now it walks history,
     * falls back to AMBIENT when history runs out, and a double press jumps
     * straight home however deep you have browsed, so a launched site can
     * never be a dead end.
     *
     * The work happens on key UP. A long press has to be able to mean
     * something different from a short one, and Android only offers that
     * through startTracking()/onKeyLongPress, which requires the down event
     * to be claimed and the decision deferred until the key is released.
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // The shortcut ("rocket") button reports as KEY_COPY at the input
        // layer - verified with getevent, alongside a d-pad press as a
        // control. On THIS device the system consumes it to launch the app,
        // so it arrives at onNewIntent and never here; this stays as
        // insurance for a build or a device that dispatches it normally,
        // and costs nothing when it does not. It could never be caught in
        // the page: the WebView maps no DOM key event to KEYCODE_COPY, so
        // JavaScript cannot see it however the page listens.
        if (keyCode == KeyEvent.KEYCODE_COPY) {
            if (event.getRepeatCount() == 0) callPage(
                "window.__ambientRelaunch&&window.__ambientRelaunch()");
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.getRepeatCount() == 0) {
                event.startTracking();
                backWasLong = false;
            }
            return true;
        }
        // Everything else - DPAD_LEFT/RIGHT/UP/DOWN, DPAD_CENTER - falls
        // through to the WebView, which turns it into the arrow and Enter
        // key events the cockpit shell listens for.
        return super.onKeyDown(keyCode, event);
    }

    /** Hold BACK to leave AMBIENT. A hold cannot be produced by navigating,
     *  which is the whole point: the exit gesture and the navigation keys
     *  can no longer be mistaken for one another. */
    @Override
    public boolean onKeyLongPress(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            backWasLong = true;
            finish();
            return true;
        }
        return super.onKeyLongPress(keyCode, event);
    }

    private void touch(long down, long at, int action, float x, float y) {
        MotionEvent.PointerProperties[] pp =
                { new MotionEvent.PointerProperties() };
        pp[0].id = 0;
        pp[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords[] pc = { new MotionEvent.PointerCoords() };
        pc[0].x = x; pc[0].y = y; pc[0].pressure = 1f; pc[0].size = 1f;
        MotionEvent e = MotionEvent.obtain(down, at, action, 1, pp, pc,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try { web.dispatchTouchEvent(e); } finally { e.recycle(); }
    }

    /** Every key passes through here first - including DPAD_CENTER, which
     *  the WebView consumes before onKeyDown would ever see it. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        int k = ev.getKeyCode();
        if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER
                || k == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            okKeyAt = SystemClock.uptimeMillis();
            if (ev.getAction() == KeyEvent.ACTION_DOWN) okDownNow = true;
            else if (ev.getAction() == KeyEvent.ACTION_UP) {
                okDownNow = false;
                endDrag();      // before the page hears the key-up
            }
        }
        return super.dispatchKeyEvent(ev);
    }

    private void siteBack(boolean quick) {
        // Home to the cockpit: let go of any portal network binding, and
        // re-check so the WI-FI tile shows whether the sign-in worked.
        if (net != null && (quick || !web.canGoBack())) {
            net.unbind();
            net.probe();
        }
        if (quick) {                 // impatient: go straight home
            web.loadUrl(URL);
        } else if (web.canGoBack()) {
            web.goBack();
            Toast.makeText(this, "Press BACK again for AMBIENT",
                    Toast.LENGTH_SHORT).show();
        } else {
            web.loadUrl(URL);
        }
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (backWasLong) {          // already handled by the long press
                backWasLong = false;
                return true;
            }
            long now = System.currentTimeMillis();
            boolean quick = now - lastBackAt < EXIT_WINDOW_MS;
            lastBackAt = now;

            if (!atHome()) {
                /* The page answers first: a video in player mode climbs
                   back to its page, and that must not count toward the
                   quick double-press that goes straight home. */
                final boolean q = quick;
                web.evaluateJavascript(
                        "(window.__ambientBack&&window.__ambientBack())?1:0",
                        new android.webkit.ValueCallback<String>() {
                            @Override public void onReceiveValue(String r) {
                                if ("1".equals(r)) lastBackAt = 0;
                                else siteBack(q);
                            }
                        });
                return true;
            }

            /* At AMBIENT, BACK belongs to the page, every time.
             *
             * It used to quit on a second press inside EXIT_WINDOW_MS, which
             * was fine while BACK only ever meant "leave". Once the cockpit
             * made BACK mean "up one level", the two collided: walking out of
             * MUSIC is track -> album -> tiles, two presses well inside two
             * seconds, so climbing back out of a hierarchy quit the app.
             *
             * Exit is a LONG press now (handled in onKeyLongPress). A hold
             * cannot be produced by navigating, so the gesture and the
             * navigation can no longer be confused for one another. */
            web.evaluateJavascript(
                    "window.dispatchEvent(new KeyboardEvent('keydown',"
                            + "{key:'Escape',bubbles:true}));", null);
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        if (net != null) net.release();
        if (nv != null) nv.stopNow();
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
