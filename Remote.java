package de.foxftp.app;

import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPFile;
import org.apache.commons.net.ftp.FTPReply;
import org.apache.commons.net.ftp.FTPSClient;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpATTRS;
import com.jcraft.jsch.SftpException;
import com.jcraft.jsch.UserInfo;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Vector;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** Eine Verbindung zu einem FTP-, FTPS- oder SFTP-Server. Reines Java, damit es sich ohne Android testen laesst. */
public abstract class Remote {

    public static class Site {
        public String type = "ftp", host = "", user = "", pass = "", fp = "";
        public int port;
        public boolean latin;

        int port() { return port > 0 ? port : "sftp".equals(type) ? 22 : 21; }
        boolean implicit() { return "ftps".equals(type) && port == 990; }
    }

    public static class Item {
        public String name;
        public boolean dir, link;
        public long size = -1, time;
    }

    /** Der Server hat ein Zertifikat oder einen Schluessel, den noch niemand bestaetigt hat. */
    public static class TrustException extends IOException {
        public final String fp;
        TrustException(String fp) { super("Server noch nicht bestätigt"); this.fp = fp; }
    }

    /** Der Server hat klar Nein gesagt; nochmal versuchen bringt nichts. */
    public static class Refused extends IOException {
        Refused(String m) { super(m); }
    }

    public interface Progress {
        /** Wirft eine Ausnahme, wenn abgebrochen werden soll. */
        void on(long total) throws IOException;
    }

    static final int CONNECT = 15000, READ = 30000;
    static HostnameVerifier names = HttpsURLConnection.getDefaultHostnameVerifier();

    public static Remote open(Site s) throws IOException {
        Remote r = "sftp".equals(s.type) ? new Sftp(s) : new Ftp(s);
        try {
            r.connect();
            return r;
        } catch (IOException | RuntimeException e) {
            r.close();
            throw e;
        }
    }

    abstract void connect() throws IOException;
    public abstract String home() throws IOException;
    public abstract List<Item> list(String path) throws IOException;
    public abstract void get(String path, OutputStream out, long offset, Progress p) throws IOException;
    public abstract void put(InputStream in, String path, Progress p) throws IOException;
    public abstract void mkdir(String path) throws IOException;
    public abstract void rename(String from, String to) throws IOException;
    /** Wie list, erkennt aber Verknuepfungen sicher. Fuer alles, was in Unterordner hineingeht. */
    public List<Item> listExact(String path) throws IOException { return list(path); }
    abstract void deleteFile(String path) throws IOException;
    abstract void deleteDir(String path) throws IOException;
    public abstract boolean alive();
    public abstract void close();

    /** Loescht Dateien und ganze Ordner. Verknuepfungen werden entfernt, nie verfolgt. */
    public void delete(String path, boolean dir) throws IOException { delete(path, dir, 0); }

    private void delete(String path, boolean dir, int depth) throws IOException {
        if (!dir) { deleteFile(path); return; }
        if (depth > 60) throw new Refused("Ordner sind zu tief verschachtelt");
        for (Item i : listExact(path)) delete(join(path, i.name), i.dir && !i.link, depth + 1);
        deleteDir(path);
    }

    public static String join(String dir, String name) { return dir.endsWith("/") ? dir + name : dir + "/" + name; }

    /** Zeilenumbrueche im Namen waeren fuer den Server ein neuer Befehl. */
    static String safe(String p) throws IOException {
        if (p == null || p.isEmpty() || p.indexOf('\n') >= 0 || p.indexOf('\r') >= 0 || p.indexOf('\0') >= 0) throw new Refused("Ungültiger Name");
        return p;
    }

    static void copy(InputStream in, OutputStream out, long done, Progress p) throws IOException {
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) > 0) {
            out.write(b, 0, n);
            done += n;
            p.on(done);
        }
    }

    static String sha256(byte[] b) throws IOException {
        try {
            StringBuilder s = new StringBuilder();
            for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) s.append(s.length() > 0 ? ":" : "").append(String.format("%02X", x));
            return s.toString();
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    // ================= FTP und FTPS =================

    static class Ftp extends Remote {
        private final Site s;
        private FTPClient c;
        private boolean mlsd;

        Ftp(Site s) { this.s = s; }

        @Override
        void connect() throws IOException {
            try {
                start("ftps".equals(s.type) ? new Tls(s, true) : new FTPClient());
            } catch (SSLException e) {
                close();
                start(new Tls(s, false)); // Server ohne TLS 1.2
            }
        }

        private void start(FTPClient f) throws IOException {
            c = f;
            c.setControlEncoding(s.latin ? "ISO-8859-1" : "UTF-8");
            c.setConnectTimeout(CONNECT);
            c.setDefaultTimeout(READ);
            c.setDataTimeout(Duration.ofMillis(READ));
            c.setControlKeepAliveTimeout(Duration.ofSeconds(60));
            c.connect(s.host, s.port());
            if (!FTPReply.isPositiveCompletion(c.getReplyCode())) throw refused("Server lehnt die Verbindung ab");
            c.setSoTimeout(READ);
            if (c instanceof Tls) ((Tls) c).check(); // erst pruefen, dann das Passwort schicken
            String user = s.user.isEmpty() ? "anonymous" : s.user;
            safe(user);
            if (!s.pass.isEmpty()) safe(s.pass);
            if (!c.login(user, s.user.isEmpty() && s.pass.isEmpty() ? "gast@example.com" : s.pass)) throw refused("Anmeldung abgelehnt");
            if (c instanceof Tls) ((Tls) c).protect();
            if (!c.setFileType(FTP.BINARY_FILE_TYPE)) throw refused("Server kann keine Binärdateien");
            c.enterLocalPassiveMode();
            try {
                mlsd = c.hasFeature("MLST");
                if (!s.latin && c.hasFeature("UTF8")) c.sendCommand("OPTS", "UTF8 ON");
            } catch (org.apache.commons.net.ftp.FTPConnectionClosedException e) {
                throw e;
            } catch (IOException e) {
                mlsd = false;
            }
        }

        private IOException refused(String what) {
            String r = c.getReplyString();
            r = r == null ? "" : r.replaceAll("(?m)^\\d{3}[ -]?", "").replaceAll("\\s+", " ").trim();
            if (r.length() > 200) r = r.substring(0, 200);
            int code = c.getReplyCode();
            String m = what + (r.isEmpty() ? "" : ": " + r);
            return code == 421 || code == 425 || code == 426 ? new IOException(m) : new Refused(m);
        }

        private void ok(boolean b, String what) throws IOException { if (!b) throw refused(what); }

        @Override
        public String home() throws IOException {
            String h = c.printWorkingDirectory();
            return h == null || h.isEmpty() ? "/" : h;
        }

        @Override
        public List<Item> list(String path) throws IOException {
            ok(c.changeWorkingDirectory(safe(path)), "Ordner lässt sich nicht öffnen");
            FTPFile[] all = null;
            if (mlsd) {
                all = c.mlistDir();
                if (!FTPReply.isPositiveCompletion(c.getReplyCode())) { mlsd = false; all = null; }
            }
            if (all == null) {
                all = c.listFiles();
                ok(FTPReply.isPositiveCompletion(c.getReplyCode()), "Ordner lässt sich nicht lesen");
            }
            List<Item> out = new ArrayList<>();
            for (FTPFile f : all) {
                if (f == null || f.getName() == null) continue;
                String n = f.getName();
                if (n.isEmpty() || n.equals(".") || n.equals("..") || n.indexOf('/') >= 0) continue;
                Item i = new Item();
                i.name = n;
                i.link = f.isSymbolicLink() || f.isUnknown();
                i.dir = f.isDirectory();
                i.size = i.dir ? -1 : f.getSize();
                i.time = f.getTimestamp() == null ? 0 : f.getTimestamp().getTimeInMillis();
                out.add(i);
            }
            return out;
        }

        /** MLSD meldet eine Verknuepfung auf einen Ordner bei manchen Servern als echten Ordner. Nur LIST zeigt den Unterschied. */
        @Override
        public List<Item> listExact(String path) throws IOException {
            List<Item> l = list(path);
            boolean dirs = false;
            for (Item i : l) dirs |= i.dir;
            if (!mlsd || !dirs) return l;
            FTPFile[] all = c.listFiles();
            ok(FTPReply.isPositiveCompletion(c.getReplyCode()), "Ordner lässt sich nicht lesen");
            Set<String> links = new HashSet<>();
            for (FTPFile f : all) if (f != null && f.isSymbolicLink()) links.add(f.getName());
            for (Item i : l) if (links.contains(i.name)) { i.link = true; i.dir = false; }
            return l;
        }

        @Override
        public void get(String path, OutputStream out, long offset, Progress p) throws IOException {
            c.setRestartOffset(offset);
            InputStream in = c.retrieveFileStream(safe(path));
            if (in == null) throw refused("Datei lässt sich nicht laden");
            try (InputStream i = in) { copy(i, out, offset, p); }
            ok(c.completePendingCommand(), "Übertragung unvollständig");
        }

        @Override
        public void put(InputStream in, String path, Progress p) throws IOException {
            OutputStream out = c.storeFileStream(safe(path));
            if (out == null) throw refused("Server nimmt die Datei nicht an");
            try (OutputStream o = out) { copy(in, o, 0, p); }
            ok(c.completePendingCommand(), "Übertragung unvollständig");
        }

        @Override public void mkdir(String p) throws IOException { ok(c.makeDirectory(safe(p)), "Ordner lässt sich nicht anlegen"); }
        @Override public void rename(String a, String b) throws IOException { ok(c.rename(safe(a), safe(b)), "Umbenennen abgelehnt"); }
        @Override void deleteFile(String p) throws IOException { ok(c.deleteFile(safe(p)), "Löschen abgelehnt"); }

        @Override
        void deleteDir(String p) throws IOException {
            c.changeWorkingDirectory("/"); // im eigenen Ordner stehend verweigern manche Server das Loeschen
            ok(c.removeDirectory(safe(p)), "Ordner lässt sich nicht löschen");
        }

        @Override
        public boolean alive() {
            try { return c.sendNoOp(); } catch (IOException e) { return false; }
        }

        @Override
        public void close() {
            try { if (c != null) c.disconnect(); } catch (IOException ignored) { /* war schon zu */ }
        }
    }

    /** FTPS. Viele Server verlangen, dass die Datenverbindung die TLS-Sitzung der Steuerverbindung weiterbenutzt. */
    static class Tls extends FTPSClient {
        private final Site s;
        private final SSLContext ctx;
        private final boolean only12;
        private SSLEngine control;
        private boolean secure;
        private String leaf;

        Tls(Site s, boolean only12) throws IOException { this(s, only12, context()); }

        private Tls(Site s, boolean only12, SSLContext ctx) {
            super(s.implicit(), ctx);
            this.s = s;
            this.ctx = ctx;
            this.only12 = only12;
        }

        private SSLEngine engine() {
            SSLEngine e = ctx.createSSLEngine(s.host, s.port());
            e.setUseClientMode(true);
            // TLS 1.3 gibt Sitzungen anders weiter, daran scheitern viele FTP-Server
            if (only12) e.setEnabledProtocols(new String[]{"TLSv1.2"});
            return e;
        }

        @Override
        protected void sslNegotiation() throws IOException {
            _socket_.setSoTimeout(READ);
            control = engine();
            _socket_ = new TlsSocket(_socket_, control, false);
            _controlInput_ = new BufferedReader(new InputStreamReader(_socket_.getInputStream(), getControlEncoding()));
            _controlOutput_ = new BufferedWriter(new OutputStreamWriter(_socket_.getOutputStream(), getControlEncoding()));
        }

        /** Nimmt beim Handschlag alles an; geprueft wird direkt danach in check(), noch vor der Anmeldung. */
        private static SSLContext context() throws IOException {
            try {
                SSLContext c = SSLContext.getInstance("TLS");
                c.init(null, new TrustManager[]{new X509TrustManager() {
                    @Override public void checkClientTrusted(X509Certificate[] a, String b) { }
                    @Override public void checkServerTrusted(X509Certificate[] a, String b) { }
                    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                }}, null);
                return c;
            } catch (java.security.GeneralSecurityException e) {
                throw new IOException(e);
            }
        }

        void check() throws IOException {
            SSLSession ses = control.getSession();
            Certificate[] ch = ses.getPeerCertificates();
            leaf = fp(ch);
            if (leaf.equalsIgnoreCase(s.fp)) return;
            try {
                TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                f.init((KeyStore) null);
                X509Certificate[] x = Arrays.copyOf(ch, ch.length, X509Certificate[].class);
                for (TrustManager t : f.getTrustManagers()) if (t instanceof X509TrustManager) {
                    ((X509TrustManager) t).checkServerTrusted(x, "UNKNOWN");
                    if (names.verify(s.host, ses)) return;
                }
            } catch (java.security.GeneralSecurityException | RuntimeException e) {
                // nicht allgemein anerkannt: der Nutzer entscheidet
            }
            throw new TrustException(leaf);
        }

        private static String fp(Certificate[] c) throws IOException {
            try { return sha256(c[0].getEncoded()); } catch (java.security.cert.CertificateException e) { throw new IOException(e); }
        }

        void protect() throws IOException {
            execPBSZ(0);
            execPROT("P");
            setSocketFactory(null); // Datenverbindung erst normal oeffnen, TLS kommt in _openDataConnection_
            secure = true;
        }

        @Override
        protected Socket _openDataConnection_(String cmd, String arg) throws IOException {
            Socket p = super._openDataConnection_(cmd, arg);
            if (p == null || !secure) return p;
            try {
                // gleicher Name und Port wie die Steuerverbindung: so findet Java die TLS-Sitzung wieder
                SSLEngine e = engine();
                p.setSoTimeout(READ);
                Socket t = new TlsSocket(p, e, true);
                if (!fp(e.getSession().getPeerCertificates()).equals(leaf)) throw new Refused("Datenverbindung führt zu einem anderen Server");
                return t;
            } catch (IOException e) {
                p.close();
                throw e;
            }
        }
    }

    // ================= SFTP =================

    static class Sftp extends Remote {
        private final Site s;
        private Session ses;
        private ChannelSftp c;

        Sftp(Site s) { this.s = s; }

        @Override
        void connect() throws IOException {
            final String[] seen = new String[1];
            try {
                JSch j = new JSch();
                j.setHostKeyRepository(new HostKeyRepository() {
                    @Override
                    public int check(String host, byte[] key) {
                        try { seen[0] = sha256(key); } catch (IOException e) { return NOT_INCLUDED; }
                        return seen[0].equalsIgnoreCase(s.fp) ? OK : NOT_INCLUDED;
                    }
                    @Override public void add(HostKey k, UserInfo u) { }
                    @Override public void remove(String h, String t) { }
                    @Override public void remove(String h, String t, byte[] k) { }
                    @Override public String getKnownHostsRepositoryID() { return "fox"; }
                    @Override public HostKey[] getHostKey() { return new HostKey[0]; }
                    @Override public HostKey[] getHostKey(String h, String t) { return new HostKey[0]; }
                });
                ses = j.getSession(s.user, s.host, s.port());
                ses.setPassword(s.pass);
                ses.setConfig("StrictHostKeyChecking", "yes");
                ses.setConfig("PreferredAuthentications", "password,keyboard-interactive");
                ses.setUserInfo(new Answers(s.pass));
                ses.setServerAliveInterval(20000);
                ses.connect(CONNECT);
                c = (ChannelSftp) ses.openChannel("sftp");
                c.connect(CONNECT);
            } catch (JSchException e) {
                if (seen[0] != null && !seen[0].equalsIgnoreCase(s.fp)) throw new TrustException(seen[0]);
                String m = String.valueOf(e.getMessage());
                if (m.startsWith("Auth ") || m.contains("Too many authentication")) throw new Refused("Anmeldung abgelehnt: Benutzer oder Passwort stimmt nicht, oder der Server erlaubt nur Schlüsseldateien");
                if (e.getCause() instanceof IOException) throw (IOException) e.getCause();
                throw new IOException(m, e);
            }
        }

        /** Manche Server fragen das Passwort als Frage ab statt direkt. */
        private static class Answers implements UserInfo, com.jcraft.jsch.UIKeyboardInteractive {
            private final String pass;
            private int asked;
            Answers(String p) { pass = p; }
            @Override public String getPassphrase() { return null; }
            @Override public String getPassword() { return pass; }
            @Override public boolean promptPassword(String m) { return true; }
            @Override public boolean promptPassphrase(String m) { return false; }
            @Override public boolean promptYesNo(String m) { return false; }
            @Override public void showMessage(String m) { }
            @Override
            public String[] promptKeyboardInteractive(String d, String n, String i, String[] q, boolean[] echo) {
                if (q.length == 0) return new String[0];
                return q.length == 1 && asked++ == 0 ? new String[]{pass} : null;
            }
        }

        private IOException err(String what, SftpException e) {
            switch (e.id) {
                case ChannelSftp.SSH_FX_NO_SUCH_FILE: return new Refused(what + ": gibt es nicht");
                case ChannelSftp.SSH_FX_PERMISSION_DENIED: return new Refused(what + ": keine Berechtigung");
                case ChannelSftp.SSH_FX_OP_UNSUPPORTED: return new Refused(what + ": kann der Server nicht");
                default:
                    if (e.getCause() instanceof IOException) return (IOException) e.getCause();
                    return ses.isConnected() && c.isConnected() ? new Refused(what + ": " + e.getMessage()) : new IOException("Verbindung getrennt", e);
            }
        }

        /** JSch versteht * und ? im Pfad als Platzhalter. Gemeint ist hier immer genau eine Datei. */
        private static String q(String p) throws IOException { return safe(p).replaceAll("([\\\\*?])", "\\\\$1"); }

        @Override
        public String home() throws IOException {
            try { return c.pwd(); } catch (SftpException e) { throw err("Startordner", e); }
        }

        @Override
        public List<Item> list(String path) throws IOException {
            List<Item> out = new ArrayList<>();
            try {
                Vector<ChannelSftp.LsEntry> v = c.ls(q(path));
                for (ChannelSftp.LsEntry e : v) {
                    String n = e.getFilename();
                    if (n.equals(".") || n.equals("..") || n.indexOf('/') >= 0) continue;
                    SftpATTRS a = e.getAttrs();
                    Item i = new Item();
                    i.name = n;
                    i.dir = a.isDir();
                    i.link = a.isLink();
                    i.size = i.dir ? -1 : a.getSize();
                    i.time = (a.getMTime() & 0xffffffffL) * 1000L;
                    out.add(i);
                }
            } catch (SftpException e) {
                throw err("Ordner lässt sich nicht öffnen", e);
            }
            return out;
        }

        @Override
        public void get(String path, OutputStream out, long offset, Progress p) throws IOException {
            try (InputStream in = c.get(q(path), null, offset)) {
                copy(in, out, offset, p);
            } catch (SftpException e) {
                throw err("Datei lässt sich nicht laden", e);
            }
        }

        @Override
        public void put(InputStream in, String path, Progress p) throws IOException {
            try (OutputStream o = c.put(q(path), ChannelSftp.OVERWRITE)) {
                copy(in, o, 0, p);
            } catch (SftpException e) {
                throw err("Server nimmt die Datei nicht an", e);
            }
        }

        private interface Do { void run() throws SftpException, IOException; }

        private void go(String what, Do d) throws IOException {
            try { d.run(); } catch (SftpException e) { throw err(what, e); }
        }

        @Override public void mkdir(String p) throws IOException { go("Ordner lässt sich nicht anlegen", () -> c.mkdir(safe(p))); }
        @Override public void rename(String a, String b) throws IOException { go("Umbenennen abgelehnt", () -> c.rename(q(a), q(b))); }
        @Override void deleteFile(String p) throws IOException { go("Löschen abgelehnt", () -> c.rm(q(p))); }
        @Override void deleteDir(String p) throws IOException { go("Ordner lässt sich nicht löschen", () -> c.rmdir(q(p))); }

        @Override
        public boolean alive() {
            try { c.pwd(); c.stat("."); return true; } catch (Exception e) { return false; }
        }

        @Override
        public void close() {
            if (c != null) c.disconnect();
            if (ses != null) ses.disconnect();
        }
    }
}
