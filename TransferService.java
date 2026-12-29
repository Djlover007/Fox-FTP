package de.foxftp.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** Haelt Uebertragungen bei ausgeschaltetem Bildschirm am Leben (Vordergrund-Dienst mit Fortschritt). */
public class TransferService extends Service {

    private static final String CH = "fox_ftp_run", ACT_STOP = "fox.ftp.STOP";
    private static final int NOTI = 4400;

    private static boolean running;
    private static volatile TransferService inst;
    private static long last;
    private volatile boolean foreground;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    private static NotificationManager nm(Context c) { return (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE); }

    private static Notification build(Context c) {
        NotificationChannel q = new NotificationChannel(CH, "Übertragungen", NotificationManager.IMPORTANCE_LOW);
        q.setShowBadge(false);
        nm(c).createNotificationChannel(q);
        Transfers t = Transfers.get(c);
        Transfers.Job j = t.running();
        int open = t.counts()[0], fl = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        Intent app = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        Notification.Builder b = new Notification.Builder(c, CH).setSmallIcon(R.drawable.ic_fox).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .setContentTitle(j == null ? "Fox FTP überträgt" : (j.up ? "Lade hoch: " : "Lade herunter: ") + j.name)
                .setContentText(open <= 1 ? "Letzte Datei" : "Noch " + open + " Dateien")
                .setContentIntent(PendingIntent.getActivity(c, 7, app == null ? new Intent() : app, fl))
                .addAction(new Notification.Action.Builder(null, "Alles stoppen", PendingIntent.getService(c, 8, new Intent(c, TransferService.class).setAction(ACT_STOP), fl)).build());
        boolean known = j != null && j.size > 0;
        b.setProgress(100, known ? (int) Math.min(100, j.done * 100 / j.size) : 0, !known);
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    /** Von der Warteschlange aufgerufen: Dienst starten, Fortschritt zeigen, beenden. */
    static synchronized void update(Context c) {
        try {
            TransferService s = inst;
            if (Transfers.get(c).active()) {
                if (!running) {
                    running = true;
                    try {
                        c.startForegroundService(new Intent(c, TransferService.class));
                    } catch (Exception e) {
                        running = false; // ohne Dienst laeuft es weiter, solange die App offen ist
                    }
                } else if (s != null && s.foreground && System.currentTimeMillis() - last > 900) {
                    last = System.currentTimeMillis();
                    nm(c).notify(NOTI, build(c));
                }
            } else if (s != null && s.foreground) s.finish(); // sonst beendet er sich in onStartCommand
        } catch (Throwable ignored) {
            // ohne Erlaubnis eben ohne Mitteilung
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        try {
            wake = ((PowerManager) getSystemService(Context.POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FoxFTP:transfer");
            wake.setReferenceCounted(false);
            wake.acquire(6 * 60 * 60 * 1000L);
            wifi = ((WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE)).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FoxFTP:transfer");
            wifi.setReferenceCounted(false);
            wifi.acquire();
        } catch (Throwable ignored) {
            // dann eben ohne
        }
    }

    @Override
    public int onStartCommand(Intent in, int flags, int id) {
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTI, build(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else startForeground(NOTI, build(this));
            foreground = true;
        } catch (Throwable t) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (in != null && ACT_STOP.equals(in.getAction())) Transfers.get(this).cancel(0);
        synchronized (TransferService.class) { if (!Transfers.get(this).active()) finish(); }
        return START_NOT_STICKY;
    }

    /** Ab Android 15 nach sechs Stunden: Wer dann nicht aufhoert, stuerzt ab. */
    public void onTimeout(int id, int type) { finish(); }

    private void finish() {
        synchronized (TransferService.class) { // nie gleichzeitig mit einem neuen Start, sonst stuerzt Android ab
            foreground = false;
            running = false;
            try { stopForeground(Service.STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) { /* egal */ }
            stopSelf();
        }
    }

    @Override
    public void onDestroy() {
        if (inst == this) inst = null;
        synchronized (TransferService.class) { running = false; }
        try { if (wake != null) wake.release(); } catch (Throwable ignored) { /* egal */ }
        try { if (wifi != null) wifi.release(); } catch (Throwable ignored) { /* egal */ }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) { return null; }
}
