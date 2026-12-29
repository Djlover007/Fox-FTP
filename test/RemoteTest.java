package de.foxftp.app;

import java.io.*;
import java.util.*;

/** Prueft Remote.java gegen einen echten Server: RemoteTest <typ> <port> <user> <pass> */
public class RemoteTest {
    static int bad = 0;
    static void is(String n, boolean ok) { System.out.println((ok ? "ok    " : "FEHLT ") + n); if (!ok) bad++; }

    static Remote.Item find(Remote r, String dir, String n) throws IOException {
        for (Remote.Item i : r.list(dir)) if (i.name.equals(n)) return i;
        return null;
    }

    public static void main(String[] a) throws Exception {
        if (System.getenv("JSSE") == null) java.security.Security.insertProviderAt((java.security.Provider) Class.forName("org.conscrypt.OpenSSLProvider").getConstructor().newInstance(), 1); // TLS wie auf Android
        Remote.Site s = new Remote.Site();
        s.type = a[0]; s.host = "localhost"; s.port = Integer.parseInt(a[1]); s.user = a[2]; s.pass = "falsch";
        System.out.println("== " + a[0] + " Port " + a[1]);
        if (!s.type.equals("ftp")) {
            try { Remote.open(s); is("unbekannter Server wird gemeldet", false); }
            catch (Remote.TrustException e) { is("unbekannter Server wird gemeldet " + e.fp.substring(0, 11), true); s.fp = "AA" + e.fp.substring(2).replace('1', '2'); 
                String good = e.fp;
                try { Remote.open(s); is("falscher Fingerabdruck abgelehnt", false); } catch (Remote.TrustException x) { is("falscher Fingerabdruck abgelehnt", true); }
                s.fp = good; }
        }
        try { Remote.open(s); is("falsches Passwort", false); } catch (Remote.Refused e) { is("falsches Passwort: " + e.getMessage(), true); }
        s.pass = a[3];
        Remote r = Remote.open(s);
        String home = r.home(), d = Remote.join(home, "Prüf *ordner? [1]"), nop = "x";
        if (find(r, home, "Prüf *ordner? [1]") != null) r.delete(d, true);
        r.mkdir(d);
        is("Ordner mit Sonderzeichen", find(r, home, "Prüf *ordner? [1]").dir);
        byte[] big = new byte[5_000_003];
        new Random(1).nextBytes(big);
        long[] last = {0};
        String f = Remote.join(d, "Größe & Co.bin");
        r.put(new ByteArrayInputStream(big), f, t -> last[0] = t);
        Remote.Item it = find(r, d, "Größe & Co.bin");
        is("Hochladen, Fortschritt, Größe", last[0] == big.length && it.size == big.length && !it.dir);
        is("Datum stimmt ungefähr", Math.abs(it.time - System.currentTimeMillis()) < 86400000L);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        r.get(f, o, 0, t -> { });
        is("Herunterladen gleich", Arrays.equals(big, o.toByteArray()));
        o.reset();
        r.get(f, o, 4_000_000, t -> { });
        is("Fortsetzen ab der Mitte", Arrays.equals(Arrays.copyOfRange(big, 4_000_000, big.length), o.toByteArray()));
        r.put(new ByteArrayInputStream(new byte[0]), Remote.join(d, "leer.txt"), t -> { });
        is("leere Datei", find(r, d, "leer.txt").size == 0);
        r.rename(Remote.join(d, "leer.txt"), Remote.join(d, "neu.txt"));
        is("Umbenennen", find(r, d, "neu.txt") != null && find(r, d, "leer.txt") == null);
        r.mkdir(Remote.join(d, "a")); r.mkdir(Remote.join(d, "a/b"));
        r.put(new ByteArrayInputStream(new byte[9]), Remote.join(d, "a/b/c.txt"), t -> { });
        try { r.list(Remote.join(d, "fehlt")); is("fehlender Ordner", false); } catch (Remote.Refused e) { is("fehlender Ordner: " + e.getMessage(), true); }
        try { r.get(Remote.join(d, "fehlt"), o, 0, t -> { }); is("fehlende Datei", false); } catch (Remote.Refused e) { is("fehlende Datei: " + e.getMessage(), true); }
        try { r.mkdir("x\r\nDELE y"); is("Zeilenumbruch im Namen", false); } catch (Remote.Refused e) { is("Zeilenumbruch im Namen", true); }
        is("Verbindung danach noch da", r.alive());
        if (a.length > 4) { // Verknuepfung auf einen fremden Ordner darf beim Loeschen nur selbst verschwinden
            File out = new File(a[4], "draussen"), l = new File(a[4], "Prüf *ordner? [1]/a/link");
            out.mkdirs(); new File(out, "bleibt.txt").createNewFile();
            java.nio.file.Files.createSymbolicLink(l.toPath(), out.toPath());
            r.delete(d, true);
            is("Löschen folgt Verknüpfungen nicht", new File(out, "bleibt.txt").exists());
        } else r.delete(d, true);
        is("Ordner samt Inhalt gelöscht", find(r, home, "Prüf *ordner? [1]") == null);
        // Abbruch
        String half = Remote.join(home, "halb.bin");
        try { r.put(new ByteArrayInputStream(big), half, t -> { if (t > 1_000_000) throw new InterruptedIOException("stopp"); }); is("Abbruch", false); } catch (IOException e) { is("Abbruch: " + e.getMessage(), true); }
        r.close();
        is("zu ist zu", !r.alive());
        r = Remote.open(s); if (find(r, home, "halb.bin") != null) r.delete(half, false); r.close();
        System.exit(bad > 0 ? 1 : 0);
    }
}
