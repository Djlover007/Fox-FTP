package de.foxftp.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import androidx.core.content.FileProvider;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Warteschlange fuer Hoch- und Herunterladen. Eine eigene Verbindung, damit man nebenbei weiterblaettern kann. */
class Transfers {
    static final String FOLDER = "Fox FTP";
    private static final int MAX = 20000;

    static class Job {
        int id;
        boolean up, dir;
        String remote, name, sub = "", uri = "", state = "wait", err = "";
        long size = -1, done, speed;
        Remote.Site site;
        volatile boolean stop;

        boolean open() { return state.equals("wait") || state.equals("run"); }
    }

    static Transfers get(Context c) {
        synchronized (Transfers.class) {
            if (inst == null) inst = new Transfers(c.getApplicationContext());
            return inst;
        }
    }

    private static Transfers inst;
    private final Context c;
    private final List<Job> jobs = new ArrayList<>();
    private int next = 1;
    private boolean working;
    private volatile Remote live;
    private long told;
    volatile Runnable changed;

    private Transfers(Context c) { this.c = c; }

    // ---------------- von der Oberflaeche ----------------

    // tell() nie mit gehaltener Sperre aufrufen: Der Dienst hat eine eigene und fragt hier zurueck, beide warteten sonst aufeinander

    void add(List<Job> l) {
        synchronized (this) { for (Job j : l) { j.id = next++; jobs.add(j); } }
        start();
    }

    private void start() {
        synchronized (this) {
            if (!working && nextJob() != null) {
                working = true;
                new Thread(this::work, "fox-transfer").start();
            }
        }
        tell(true);
    }

    void cancel(int id) {
        boolean kill = false;
        synchronized (this) {
            for (Job j : jobs) if ((id == 0 || j.id == id) && j.open()) {
                j.stop = true;
                if (j.state.equals("run")) kill = true; else j.state = "stop";
            }
        }
        Remote r = live;
        if (kill && r != null) new Thread(r::close).start(); // haengende Verbindung sofort loesen
        tell(true);
    }

    void retry(int id) {
        synchronized (this) {
            for (Job j : jobs) if ((id == 0 || j.id == id) && (j.state.equals("err") || (id != 0 && j.state.equals("stop")))) {
                j.state = "wait"; j.err = ""; j.done = 0; j.speed = 0; j.stop = false; if (!j.up) j.uri = "";
            }
        }
        start();
    }

    void clear() {
        synchronized (this) { jobs.removeIf(j -> !j.open()); }
        tell(true);
    }

    synchronized Job job(int id) {
        for (Job j : jobs) if (j.id == id) return j;
        return null;
    }

    synchronized boolean active() { return working; }

    synchronized int[] counts() { // offen, fertig, Fehler
        int[] n = new int[3];
        for (Job j : jobs) if (j.open()) n[0]++; else if (j.state.equals("ok")) n[1]++; else if (j.state.equals("err")) n[2]++;
        return n;
    }

    synchronized Job running() {
        for (Job j : jobs) if (j.state.equals("run")) return j;
        return null;
    }

    /** Laufende und wartende zuerst, danach die neuesten. Hoechstens 200, sonst wird die Liste traege. */
    synchronized JSObject state() {
        JSArray a = new JSArray();
        int n = 0;
        for (Job j : jobs) if (j.open() && n++ < 100) a.put(js(j));
        n = 0;
        for (int i = jobs.size() - 1; i >= 0; i--) if (!jobs.get(i).open() && n++ < 100) a.put(js(jobs.get(i)));
        int[] k = counts();
        JSObject o = new JSObject();
        o.put("jobs", a);
        o.put("open", k[0]);
        o.put("ok", k[1]);
        o.put("err", k[2]);
        o.put("total", jobs.size());
        return o;
    }

    private static JSObject js(Job j) {
        JSObject o = new JSObject();
        o.put("id", j.id); o.put("up", j.up); o.put("dir", j.dir); o.put("name", j.name); o.put("remote", j.remote); o.put("sub", j.sub);
        o.put("state", j.state); o.put("err", j.err); o.put("size", j.size); o.put("done", j.done); o.put("speed", j.speed);
        o.put("host", j.site.host); o.put("canOpen", !j.up && j.state.equals("ok") && !j.uri.isEmpty());
        return o;
    }

    private void tell(boolean now) {
        long t = System.currentTimeMillis();
        if (!now && t - told < 400) return;
        told = t;
        Runnable r = changed;
        if (r != null) r.run();
        TransferService.update(c);
    }

    // ---------------- Arbeit ----------------

    private Job nextJob() {
        for (Job j : jobs) if (j.state.equals("wait")) return j;
        return null;
    }

    private void work() {
        Remote r = null;
        Remote.Site at = null;
        while (true) {
            Job j;
            synchronized (this) {
                j = nextJob();
                if (j == null) { working = false; break; }
                j.state = "run";
            }
            tell(true);
            String err = "";
            for (int t = 0; ; t++) {
                try {
                    if (j.stop) break;
                    if (r != null && at != j.site) { r.close(); r = null; }
                    if (r == null) { at = j.site; r = Remote.open(at); live = r; }
                    if (j.dir) expand(r, j); else if (j.up) upload(r, j); else download(r, j);
                    err = "";
                    break;
                } catch (Remote.TrustException e) {
                    err = "Der Server hat ein neues Zertifikat. Verbinde dich neu und prüfe es.";
                    break;
                } catch (Remote.Refused | LocalError e) {
                    err = text(e);
                    // nach einem abgebrochenen Transfer ist die Verbindung nicht mehr im Takt
                    if (r != null) { r.close(); r = null; live = null; }
                    break;
                } catch (Throwable e) {
                    err = text(e);
                    if (r != null) { r.close(); r = null; live = null; }
                    if (j.stop || t >= 3) break;
                    for (int i = 0; i < 10 * (1 + t * 2) && !j.stop; i++) try { Thread.sleep(200); } catch (InterruptedException x) { break; }
                }
            }
            synchronized (this) {
                j.speed = 0;
                if (j.stop && !(err.isEmpty() && j.size >= 0 && j.done == j.size)) j.state = "stop";
                else if (!err.isEmpty()) { j.state = "err"; j.err = err; }
                else j.state = "ok";
                if (j.dir && j.state.equals("ok")) jobs.remove(j);
            }
            if (!j.up && !j.dir && !j.state.equals("ok")) { drop(j.uri); j.uri = ""; }
            tell(true);
        }
        if (r != null) r.close();
        live = null;
        tell(true);
    }

    static String text(Throwable e) {
        if (e instanceof java.net.UnknownHostException) return "Server nicht gefunden. Stimmt die Adresse, und hast du Internet?";
        if (e instanceof java.net.SocketTimeoutException) return "Server antwortet nicht (Zeitüberschreitung)";
        if (e instanceof java.net.ConnectException) return "Server nimmt keine Verbindung an. Stimmen Adresse und Port?";
        if (e instanceof javax.net.ssl.SSLException) return "Verschlüsselte Verbindung klappt nicht. Unterstützt der Server FTPS auf diesem Port?";
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    /** Problem am Handy, nicht am Server. Neu verbinden hilft da nicht. */
    static class LocalError extends IOException { LocalError(String m) { super(m); } }

    private Remote.Progress progress(Job j) {
        final long[] mark = {System.currentTimeMillis(), j.done};
        return total -> {
            if (j.stop) throw new InterruptedIOException("Abgebrochen");
            j.done = total;
            long t = System.currentTimeMillis();
            if (t - mark[0] >= 1000) {
                long v = (total - mark[1]) * 1000 / (t - mark[0]);
                j.speed = j.speed == 0 ? v : (j.speed * 2 + v) / 3;
                mark[0] = t;
                mark[1] = total;
            }
            tell(false);
        };
    }

    /** Ordner: Inhalt auflisten und direkt hinter sich einreihen. */
    private void expand(Remote r, Job j) throws IOException {
        List<Job> out = new ArrayList<>();
        walk(r, j, j.remote, j.sub.isEmpty() ? clean(j.name) : j.sub + "/" + clean(j.name), out, 0);
        if (out.isEmpty()) throw new Remote.Refused("Der Ordner ist leer");
        synchronized (this) {
            if (j.stop) return;
            int i = jobs.indexOf(j) + 1;
            for (Job x : out) x.id = next++;
            jobs.addAll(i, out);
        }
    }

    private void walk(Remote r, Job j, String path, String sub, List<Job> out, int depth) throws IOException {
        if (depth > 60) throw new Remote.Refused("Ordner sind zu tief verschachtelt");
        for (Remote.Item i : r.listExact(path)) {
            if (j.stop) return;
            if (i.link) continue; // koennte im Kreis fuehren
            String p = Remote.join(path, i.name);
            if (i.dir) { walk(r, j, p, sub + "/" + clean(i.name), out, depth + 1); continue; }
            if (out.size() >= MAX) throw new Remote.Refused("Mehr als " + MAX + " Dateien, bitte in Teilen laden");
            Job x = new Job();
            x.site = j.site; x.remote = p; x.name = i.name; x.size = i.size; x.sub = sub;
            out.add(x);
        }
    }

    private void upload(Remote r, Job j) throws IOException {
        j.done = 0;
        InputStream in;
        try {
            in = c.getContentResolver().openInputStream(Uri.parse(j.uri));
        } catch (Exception e) {
            in = null;
        }
        if (in == null) throw new LocalError("Die Datei auf dem Handy ist nicht mehr erreichbar");
        try (InputStream i = in) { r.put(i, j.remote, progress(j)); }
        if (j.size < 0) j.size = j.done;
    }

    private void download(Remote r, Job j) throws IOException {
        // Nach einem Abbruch geht es an derselben Stelle weiter
        if (j.uri.isEmpty()) { j.done = 0; create(j); }
        long from = j.done;
        OutputStream o;
        try {
            o = j.uri.startsWith("/") ? new FileOutputStream(j.uri, true) : c.getContentResolver().openOutputStream(Uri.parse(j.uri), "wa");
        } catch (Exception e) {
            o = null;
        }
        if (o == null) throw new LocalError("Auf dem Handy lässt sich nicht speichern");
        final OutputStream file = o;
        // Schreibfehler (Speicher voll) von Netzfehlern trennen
        OutputStream safe = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                try { file.write(b, off, len); } catch (IOException e) { throw new LocalError("Speichern ging nicht. Ist der Speicher voll?"); }
            }
        };
        try { r.get(j.remote, safe, from, progress(j)); } finally { o.close(); }
        if (j.size >= 0 && j.done < j.size) throw new IOException("Datei kam unvollständig an");
        j.size = j.done;
        finish(j);
    }

    // ---------------- Dateien auf dem Handy: Downloads/Fox FTP ----------------

    static String clean(String n) {
        String s = n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        return s.isEmpty() || s.matches("\\.+") ? "_" : s;
    }

    private static String mime(String name) {
        int i = name.lastIndexOf('.');
        String m = i < 0 ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(i + 1).toLowerCase(Locale.ROOT));
        return m == null ? "application/octet-stream" : m;
    }

    private void create(Job j) throws IOException {
        String name = clean(j.name), rel = Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER + (j.sub.isEmpty() ? "" : "/" + j.sub);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime(name));
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, rel);
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri u = c.getContentResolver().insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                if (u == null) throw new IOException();
                j.uri = u.toString();
                return;
            }
            File d = new File(Environment.getExternalStorageDirectory(), rel);
            d.mkdirs();
            int dot = name.lastIndexOf('.');
            String a = dot > 0 ? name.substring(0, dot) : name, b = dot > 0 ? name.substring(dot) : "";
            File f = new File(d, name);
            for (int k = 1; !f.createNewFile(); k++) f = new File(d, a + " (" + k + ")" + b);
            j.uri = f.getAbsolutePath();
        } catch (Exception e) {
            throw new LocalError("Auf dem Handy lässt sich nicht speichern. Fehlt die Speicher-Erlaubnis?");
        }
    }

    private void finish(Job j) {
        if (j.uri.startsWith("/")) {
            MediaScannerConnection.scanFile(c, new String[]{j.uri}, null, null);
            return;
        }
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        c.getContentResolver().update(Uri.parse(j.uri), v, null, null);
    }

    private void drop(String uri) {
        if (uri.isEmpty()) return;
        try {
            if (uri.startsWith("/")) new File(uri).delete(); else c.getContentResolver().delete(Uri.parse(uri), null, null);
        } catch (Exception ignored) {
            // bleibt als unfertige Datei liegen, Android raeumt sie selbst weg
        }
    }

    Uri shareable(Job j) {
        return j.uri.startsWith("/") ? FileProvider.getUriForFile(c, c.getPackageName() + ".foxupdate", new File(j.uri)) : Uri.parse(j.uri);
    }

    String mimeOf(Job j) { return mime(j.name); }
}
