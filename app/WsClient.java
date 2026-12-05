package jp.kinako.houseplus;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal WebSocket client (RFC 6455) over TLS. No external libraries:
 * just an SSLSocket, the HTTP upgrade handshake, and masked text frames.
 * Used by PollService to hold one always-on connection to the relay;
 * if anything here fails, PollService falls back to HTTP long-polling.
 */
public class WsClient {

    public interface Listener {
        void onMessage(String text);
        /** error == null means the server closed the connection cleanly. */
        void onClosed(Exception error);
    }

    /** Thrown when the upgrade handshake itself is rejected. */
    public static class HandshakeException extends Exception {
        HandshakeException(String msg) { super(msg); }
    }

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private final String host;
    private final int port;
    private final String path;
    private final String token;
    private final SecureRandom rnd = new SecureRandom();
    private final Object sendLock = new Object();

    private SSLSocket socket;
    private InputStream in;
    private OutputStream out;
    private volatile boolean open = false;

    /** baseHttps like "https://YOUR_DOMAIN" (no trailing path). */
    public WsClient(String baseHttps, String path, String token) {
        String h = baseHttps;
        if (h.startsWith("https://")) h = h.substring("https://".length());
        int colon = h.indexOf(':');
        if (colon >= 0) {
            this.host = h.substring(0, colon);
            this.port = Integer.parseInt(h.substring(colon + 1));
        } else {
            this.host = h;
            this.port = 443;
        }
        this.path = path;
        this.token = token;
    }

    public boolean isOpen() { return open; }

    public void connect() throws Exception {
        SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
        socket = (SSLSocket) f.createSocket();
        SSLParameters p = socket.getSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS");
        socket.setSSLParameters(p);
        socket.connect(new InetSocketAddress(host, port), 10000);
        socket.setSoTimeout(120000);
        socket.startHandshake();
        in = socket.getInputStream();
        out = socket.getOutputStream();

        byte[] keyBytes = new byte[16];
        rnd.nextBytes(keyBytes);
        String key = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Authorization: Bearer " + token + "\r\n\r\n";
        out.write(req.getBytes("UTF-8"));
        out.flush();

        String headers = readHeaders();
        String statusLine = headers.split("\r\n", 2)[0];
        if (!statusLine.contains(" 101 ")) {
            closeQuietly();
            throw new HandshakeException("upgrade rejected: " + statusLine);
        }
        String accept = expectedAccept(key);
        if (!headers.toLowerCase().contains(accept.toLowerCase())) {
            closeQuietly();
            throw new HandshakeException("bad Sec-WebSocket-Accept");
        }
        open = true;
    }

    private String readHeaders() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        final byte[] end = {'\r', '\n', '\r', '\n'};
        while (matched < 4) {
            int b = in.read();
            if (b < 0) throw new IOException("eof during handshake");
            buf.write(b);
            if (b == end[matched]) matched++;
            else matched = (b == '\r') ? 1 : 0;
            if (buf.size() > 16384) throw new IOException("headers too long");
        }
        return new String(buf.toByteArray(), "UTF-8");
    }

    private static String expectedAccept(String key) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] d = sha1.digest((key + WS_GUID).getBytes("UTF-8"));
        return Base64.encodeToString(d, Base64.NO_WRAP);
    }

    /** Blocks reading frames until the connection ends; then calls onClosed. */
    public void readLoop(Listener listener) {
        ByteArrayOutputStream frag = null;
        try {
            while (open) {
                int b1 = readByte();
                int b2 = readByte();
                boolean fin = (b1 & 0x80) != 0;
                int op = b1 & 0x0F;
                long len = b2 & 0x7F;
                if (len == 126) {
                    len = ((long) readByte() << 8) | readByte();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
                }
                byte[] payload = readFully((int) len);
                switch (op) {
                    case 0x8: // close
                        closeQuietly();
                        listener.onClosed(null);
                        return;
                    case 0x9: // ping -> pong
                        sendFrame(0xA, payload);
                        break;
                    case 0xA: // pong
                        break;
                    case 0x1:
                    case 0x2:
                        frag = new ByteArrayOutputStream();
                        frag.write(payload);
                        if (fin) {
                            listener.onMessage(new String(frag.toByteArray(), "UTF-8"));
                            frag = null;
                        }
                        break;
                    case 0x0: // continuation
                        if (frag != null) {
                            frag.write(payload);
                            if (fin) {
                                listener.onMessage(new String(frag.toByteArray(), "UTF-8"));
                                frag = null;
                            }
                        }
                        break;
                    default:
                        break;
                }
            }
            listener.onClosed(null);
        } catch (Exception e) {
            listener.onClosed(e);
        }
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("eof");
        return b;
    }

    private byte[] readFully(int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("eof");
            off += r;
        }
        return buf;
    }

    public void sendText(String text) throws IOException {
        sendFrame(0x1, text.getBytes("UTF-8"));
    }

    private void sendFrame(int op, byte[] payload) throws IOException {
        synchronized (sendLock) {
            if (!open) throw new IOException("not open");
            byte[] mask = new byte[4];
            rnd.nextBytes(mask);
            ByteArrayOutputStream h = new ByteArrayOutputStream();
            h.write(0x80 | op);
            int n = payload.length;
            if (n < 126) {
                h.write(0x80 | n);
            } else if (n < 65536) {
                h.write(0x80 | 126);
                h.write((n >> 8) & 0xFF);
                h.write(n & 0xFF);
            } else {
                h.write(0x80 | 127);
                long ln = n;
                for (int i = 7; i >= 0; i--) h.write((int) ((ln >> (8 * i)) & 0xFF));
            }
            h.write(mask);
            out.write(h.toByteArray());
            byte[] masked = new byte[n];
            for (int i = 0; i < n; i++) masked[i] = (byte) (payload[i] ^ mask[i % 4]);
            out.write(masked);
            out.flush();
        }
    }

    public void closeQuietly() {
        open = false;
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
    }
}
