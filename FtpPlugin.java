package de.foxftp.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@CapacitorPlugin(name = "Ftp", permissions = {
        @Permission(alias = "storage", strings = {Manifest.permission.WRITE_EXTERNAL_STORAGE}),
        @Permission(alias = "notify", strings = {"android.permission.POST_NOTIFICATIONS"})
})
public class FtpPlugin extends Plugin {

    // Alles zum Blaettern laeuft nacheinander ueber eine Verbindung
    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private static Remote remote;
    private static Remote.Site site;
    private static long used;
    private JSArray shared = new JSArray();

    @Override
    public void load() {
        Transfers.get(getContext()).changed = () -> notifyListeners("transfers", Transfers.get(getContext()).state());
        getActivity().getOnBackPressedDispatcher().addCallback(getActivity(), new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { notifyListeners("back", new JSObject()); }
        });
        takeShared(getActivity().getIntent());
    }

    @PluginMethod
    public void leave(PluginCall call) {
        getActivity().moveTaskToBack(true);
        call.resolve();
    }

    // ---------------- Verschluesselter Speicher ----------------

    @PluginMethod
    public void secGet(PluginCall call) {
        JSObject o = new JSObject();
        String k = call.getString("key", "");
        boolean has = SecretBox.has(getContext(), k);
        try {
            if (has) o.put("value", SecretBox.get(getContext(), k));
        } catch (Exception e) {
            SecretBox.setAside(getContext(), k);
            has = false;
            o.put("lost", true);
        }
        o.put("has", has);
        call.resolve(o);
    }

    @PluginMethod
    public void secSet(PluginCall call) {
        try {
            SecretBox.put(getContext(), call.getString("key", ""), call.getString("value", ""));
            call.resolve();
        } catch (Exception e) {
            call.reject("Speichern ging nicht: " + e.getMessage());
        }
    }

    // ---------------- Verbindung und Ordner ----------------

    private interface Do { JSObject run(Remote r) throws IOException; }

    /** Prueft nach einer Pause, ob die Verbindung noch lebt, und verbindet sonst neu. */
    private static Remote ensure() throws IOException {
        if (site == null) throw new Remote.Refused("Nicht verbunden");
        if (remote != null && System.currentTimeMillis() - used > 15000 && !remote.alive()) drop();
        if (remote == null) remote = Remote.open(site);
        return remote;
    }

    private static void drop() {
        if (remote != null) remote.close();
        remote = null;
    }

    private void go(PluginCall call, Do d) {
        io.execute(() -> {
            try {
                JSObject o = d.run(ensure());
                used = System.currentTimeMillis();
                if (o == null) call.resolve(); else call.resolve(o);
            } catch (Remote.TrustException e) {
                trust(call, e);
            } catch (Remote.Refused e) {
                call.reject(e.getMessage());
            } catch (Throwable e) {
                drop();
                call.reject(Transfers.text(e));
            }
        });
    }

    private static void trust(PluginCall call, Remote.TrustException e) {
        JSObject o = new JSObject();
        o.put("trust", e.fp);
        call.resolve(o);
    }

    @PluginMethod
    public void connect(PluginCall call) {
        Remote.Site s = new Remote.Site();
        s.type = call.getString("type", "ftp");
        s.host = call.getString("host", "");
        s.port = call.getInt("port", 0);
        s.user = call.getString("user", "");
        s.pass = call.getString("pass", "");
        s.fp = call.getString("fp", "");
        s.latin = Boolean.TRUE.equals(call.getBoolean("latin", false));
        io.execute(() -> {
            drop();
            site = null;
            try {
                remote = Remote.open(s);
                String home = remote.home();
                site = s;
                used = System.currentTimeMillis();
                JSObject o = new JSObject();
                o.put("home", home);
                call.resolve(o);
            } catch (Remote.TrustException e) {
                trust(call, e);
            } catch (Throwable e) {
                drop();
                call.reject(Transfers.text(e));
            }
        });
    }

    @PluginMethod
    public void disconnect(PluginCall call) {
        io.execute(() -> { site = null; drop(); call.resolve(); });
    }

    @PluginMethod
    public void list(PluginCall call) {
        String p = call.getString("path", "/");
        go(call, r -> {
            JSArray a = new JSArray();
            for (Remote.Item i : r.list(p)) {
                JSObject o = new JSObject();
                o.put("name", i.name); o.put("dir", i.dir); o.put("link", i.link); o.put("size", i.size); o.put("time", i.time);
                a.put(o);
            }
            JSObject o = new JSObject();
            o.put("items", a);
            return o;
        });
    }

    @PluginMethod
    public void mkdir(PluginCall call) {
        String p = call.getString("path", "");
        go(call, r -> { r.mkdir(p); return null; });
    }

    @PluginMethod
    public void rename(PluginCall call) {
        String a = call.getString("from", ""), b = call.getString("to", "");
        go(call, r -> { r.rename(a, b); return null; });
    }

    @PluginMethod
    public void remove(PluginCall call) {
        String p = call.getString("path", "");
        boolean dir = Boolean.TRUE.equals(call.getBoolean("dir", false));
        if (p == null || p.replace("/", "").isEmpty()) { call.reject("Das ganze Hauptverzeichnis wird nicht gelöscht"); return; }
        go(call, r -> { r.delete(p, dir); return null; });
    }

    // ---------------- Dateien waehlen ----------------

    @PluginMethod
    public void pick(PluginCall call) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(call, i, "picked");
        } catch (Exception e) {
            call.reject("Auf diesem Handy gibt es keine Datei-Auswahl.");
        }
    }

    @ActivityCallback
    private void picked(PluginCall call, ActivityResult r) {
        if (call == null) return;
        JSObject o = new JSObject();
        o.put("files", r.getResultCode() == Activity.RESULT_OK && r.getData() != null ? files(uris(r.getData())) : new JSArray());
        call.resolve(o);
    }

    private static Set<Uri> uris(Intent i) {
        Set<Uri> s = new LinkedHashSet<>();
        ClipData c = i.getClipData();
        if (c != null) for (int k = 0; k < c.getItemCount(); k++) if (c.getItemAt(k).getUri() != null) s.add(c.getItemAt(k).getUri());
        if (i.getData() != null) s.add(i.getData());
        return s;
    }

    private JSArray files(Set<Uri> l) {
        JSArray a = new JSArray();
        for (Uri u : l) {
            if (!"content".equals(u.getScheme())) continue; // file:// koennte auf die eigenen Daten der App zeigen
            if (u.getAuthority() != null && u.getAuthority().startsWith(getContext().getPackageName())) continue;
            String name = null;
            long size = -1;
            try (Cursor c = getContext().getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    name = c.getString(0);
                    if (!c.isNull(1)) size = c.getLong(1);
                }
            } catch (Exception ignored) {
                // Name steht dann nicht dabei
            }
            if (name == null || name.isEmpty()) name = u.getLastPathSegment() == null ? "datei" : u.getLastPathSegment();
            JSObject o = new JSObject();
            o.put("uri", u.toString());
            o.put("name", name.replaceAll("[\\\\/\\p{Cntrl}]", "_"));
            o.put("size", size);
            a.put(o);
        }
        return a;
    }

    /** "Teilen" aus Galerie oder Dateimanager an Fox FTP. */
    private boolean takeShared(Intent i) {
        if (i == null || i.getAction() == null || !i.getAction().startsWith(Intent.ACTION_SEND) || i.getBooleanExtra("fox_done", false)) return false;
        i.putExtra("fox_done", true);
        Set<Uri> s = uris(i);
        try {
            if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
                List<Uri> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (l != null) s.addAll(l);
            } else {
                Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) s.add(u);
            }
        } catch (Exception ignored) {
            // kaputte Absicht einer anderen App
        }
        shared = files(s);
        return shared.length() > 0;
    }

    @Override
    protected void handleOnNewIntent(Intent i) {
        super.handleOnNewIntent(i);
        if (takeShared(i)) notifyListeners("shared", new JSObject());
    }

    @PluginMethod
    public void getShared(PluginCall call) {
        JSObject o = new JSObject();
        o.put("files", shared);
        shared = new JSArray();
        call.resolve(o);
    }

    // ---------------- Uebertragungen ----------------

    @PluginMethod
    public void enqueue(PluginCall call) {
        if (Build.VERSION.SDK_INT <= 28 && getPermissionState("storage") != PermissionState.GRANTED) requestPermissionForAlias("storage", call, "enqueueNow");
        else if (Build.VERSION.SDK_INT >= 33 && getPermissionState("notify") == PermissionState.PROMPT) requestPermissionForAlias("notify", call, "enqueueNow");
        else enqueueNow(call);
    }

    @PermissionCallback
    private void enqueueNow(PluginCall call) {
        io.execute(() -> { // nach dem Verbinden, damit site stimmt
            try {
                if (site == null) { call.reject("Nicht verbunden"); return; }
                JSONArray a = call.getArray("jobs");
                List<Transfers.Job> l = new ArrayList<>();
                for (int k = 0; k < a.length(); k++) {
                    JSONObject o = a.getJSONObject(k);
                    Transfers.Job j = new Transfers.Job();
                    j.site = site;
                    j.up = o.optBoolean("up");
                    j.dir = !j.up && o.optBoolean("dir");
                    j.remote = o.getString("remote");
                    j.name = o.getString("name");
                    j.size = o.optLong("size", -1);
                    j.uri = j.up ? o.getString("uri") : "";
                    if (j.up && !j.uri.startsWith("content://")) throw new Exception("Datei nicht lesbar");
                    l.add(j);
                }
                Transfers.get(getContext()).add(l);
                call.resolve();
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }

    @PluginMethod public void transfers(PluginCall call) { call.resolve(Transfers.get(getContext()).state()); }
    @PluginMethod public void cancel(PluginCall call) { Transfers.get(getContext()).cancel(call.getInt("id", 0)); call.resolve(); }
    @PluginMethod public void retry(PluginCall call) { Transfers.get(getContext()).retry(call.getInt("id", 0)); call.resolve(); }
    @PluginMethod public void clear(PluginCall call) { Transfers.get(getContext()).clear(); call.resolve(); }

    /** Fertige Datei oeffnen oder teilen. */
    @PluginMethod
    public void open(PluginCall call) {
        Context c = getContext();
        Transfers t = Transfers.get(c);
        Transfers.Job j = t.job(call.getInt("id", 0));
        if (j == null || j.up || !j.state.equals("ok")) { call.reject("Datei nicht gefunden"); return; }
        try {
            Uri u = t.shareable(j);
            Intent i;
            if (Boolean.TRUE.equals(call.getBoolean("share", false))) {
                Intent s = new Intent(Intent.ACTION_SEND).setType(t.mimeOf(j)).putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                s.setClipData(ClipData.newRawUri("", u));
                i = Intent.createChooser(s, null);
            } else i = new Intent(Intent.ACTION_VIEW).setDataAndType(u, t.mimeOf(j)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getActivity().startActivity(i);
            call.resolve();
        } catch (android.content.ActivityNotFoundException e) {
            call.reject("Keine App kann diese Datei öffnen. Sie liegt in Downloads/Fox FTP.");
        } catch (Exception e) {
            call.reject("Öffnen ging nicht: " + e.getMessage());
        }
    }
}
