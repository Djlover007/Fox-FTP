package de.foxftp.app;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLException;

/**
 * TLS fuer beide Verbindungen von FTPS. Ein normaler SSLSocket sucht die TLS-Sitzung unter dem Port der Datenverbindung
 * und findet nie eine. Viele Server (vsftpd, FileZilla, ProFTPD) verlangen aber die Sitzung der Steuerverbindung.
 * Beim SSLEngine darf man Name und Port angeben, unter denen gesucht wird.
 * Auch die Steuerverbindung laeuft darueber, denn Android gibt Sitzungen nur innerhalb derselben Bauart weiter.
 */
class TlsSocket extends Socket {
    private static final ByteBuffer NONE = ByteBuffer.allocate(0);
    private final Socket s;
    private final SSLEngine e;
    private final InputStream in;
    private final OutputStream out;
    private final ByteBuffer app;
    private ByteBuffer net;
    private final byte[] sendBuf;
    private final boolean data;
    private boolean wrote, closed;

    TlsSocket(Socket plain, SSLEngine engine, boolean data) throws IOException {
        s = plain;
        e = engine;
        this.data = data;
        in = s.getInputStream();
        out = s.getOutputStream();
        int p = e.getSession().getPacketBufferSize();
        net = ByteBuffer.allocate(p);
        net.limit(0);
        app = ByteBuffer.allocate(Math.max(e.getSession().getApplicationBufferSize(), 32768));
        app.limit(0);
        sendBuf = new byte[p];
        e.beginHandshake();
        while (true) {
            HandshakeStatus h = e.getHandshakeStatus();
            if (h == HandshakeStatus.NEED_WRAP) wrap(NONE);
            else if (h == HandshakeStatus.NEED_TASK) task();
            else if (h == HandshakeStatus.FINISHED || h == HandshakeStatus.NOT_HANDSHAKING) break;
            else if (!unwrap()) throw new SSLException("Server hat beim Verschlüsseln aufgelegt");
        }
    }

    private void task() {
        Runnable r;
        while ((r = e.getDelegatedTask()) != null) r.run();
    }

    private SSLEngineResult wrap(ByteBuffer src) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(sendBuf);
        SSLEngineResult r = e.wrap(src, b);
        if (b.position() > 0) { out.write(sendBuf, 0, b.position()); out.flush(); }
        return r;
    }

    /** Verarbeitet ein Paket; false = Ende. Klartext landet in app (lesebereit). */
    private boolean unwrap() throws IOException {
        while (true) {
            app.clear();
            SSLEngineResult r;
            try { r = e.unwrap(net, app); } finally { app.flip(); }
            switch (r.getStatus()) {
                case OK: return true;
                case CLOSED: return false;
                case BUFFER_OVERFLOW: throw new IOException("TLS-Paket zu groß");
                default: // zu wenig Daten
                    if (net.remaining() == net.capacity()) net = (ByteBuffer) ByteBuffer.allocate(net.capacity() * 2).put(net).flip();
                    net.compact();
                    int n;
                    try { n = in.read(net.array(), net.position(), net.remaining()); if (n > 0) net.position(net.position() + n); } finally { net.flip(); }
                    if (n < 0) return false;
            }
        }
    }

    private int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        while (!app.hasRemaining()) {
            HandshakeStatus h = e.getHandshakeStatus();
            if (h == HandshakeStatus.NEED_WRAP && !e.isOutboundDone()) wrap(NONE);
            else if (h == HandshakeStatus.NEED_TASK) task();
            // Fehlt das ordentliche Ende, faellt es an Groesse und Antwort auf der Steuerverbindung auf
            if (!unwrap() && !app.hasRemaining()) return -1;
        }
        int n = Math.min(len, app.remaining());
        app.get(b, off, n);
        return n;
    }

    private final InputStream is = new InputStream() {
        @Override public int read() throws IOException { byte[] b = new byte[1]; return read(b, 0, 1) < 0 ? -1 : b[0] & 255; }
        @Override public int read(byte[] b, int off, int len) throws IOException { return TlsSocket.this.read(b, off, len); }
        @Override public void close() throws IOException { TlsSocket.this.close(); }
    };

    private final OutputStream os = new OutputStream() {
        @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            ByteBuffer src = ByteBuffer.wrap(b, off, len);
            wrote = true;
            while (src.hasRemaining()) if (wrap(src).getStatus() == SSLEngineResult.Status.CLOSED) throw new IOException("Datenverbindung ist zu");
        }
        @Override public void flush() throws IOException { out.flush(); }
        @Override public void close() throws IOException { TlsSocket.this.close(); }
    };

    @Override public InputStream getInputStream() { return is; }
    @Override public OutputStream getOutputStream() { return os; }
    @Override public void setSoTimeout(int ms) throws SocketException { s.setSoTimeout(ms); }
    @Override public int getSoTimeout() throws SocketException { return s.getSoTimeout(); }
    @Override public int getPort() { return s.getPort(); }
    @Override public int getLocalPort() { return s.getLocalPort(); }
    @Override public InetAddress getLocalAddress() { return s.getLocalAddress(); }
    @Override public SocketAddress getRemoteSocketAddress() { return s.getRemoteSocketAddress(); }
    @Override public InetAddress getInetAddress() { return s.getInetAddress(); }
    @Override public boolean isClosed() { return closed; }
    @Override public boolean isConnected() { return true; }

    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        try {
            e.closeOutbound();
            for (int i = 0; i < 5 && !e.isOutboundDone(); i++) if (wrap(NONE).getStatus() == SSLEngineResult.Status.CLOSED) break;
            if (wrote && data) { // erst auslesen, dann schliessen: sonst kann das Ende der hochgeladenen Datei verloren gehen
                s.shutdownOutput();
                s.setSoTimeout(5000);
                byte[] b = new byte[4096];
                while (in.read(b) >= 0) { /* wegwerfen */ }
            }
        } catch (IOException ignored) {
            // der Server hat schon aufgelegt
        } finally {
            s.close();
        }
    }
}
