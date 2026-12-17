package app.prathxm.chess.extension.stockfish;

import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;

import app.prathxm.chess.extension.Features;

/**
 * Configuration and connection helper for running Stockfish on a remote UCI TCP server
 * instead of (or alongside) the bundled on-device Stockfish binary.
 */
public final class RemoteStockfish {
    public static final int DEFAULT_PORT = 9001;
    public static final int CONNECT_TIMEOUT_MS = 5_000;
    public static final int[] THREAD_PRESETS = {0, 1, 2, 4, 8};

    private static final String REMOTE_ENABLED = "stockfish_remote_enabled";
    private static final String REMOTE_HOST = "stockfish_remote_host";
    private static final String REMOTE_TOKEN = "stockfish_remote_token";
    private static final String REMOTE_FALLBACK = "stockfish_remote_fallback";
    private static final String REMOTE_THREADS = "stockfish_remote_threads";

    public static final class Endpoint {
        public final String host;
        public final int port;

        Endpoint(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    public static final class TestResult {
        public final boolean ok;
        public final String engineName;
        public final long latencyMs;
        public final String error;

        TestResult(boolean ok, String engineName, long latencyMs, String error) {
            this.ok = ok;
            this.engineName = engineName;
            this.latencyMs = latencyMs;
            this.error = error;
        }
    }

    private RemoteStockfish() {}

    public static boolean enabled() {
        SharedPreferences prefs = Features.preferences();
        return prefs != null && prefs.getBoolean(REMOTE_ENABLED, false);
    }

    public static void setEnabled(boolean on) {
        SharedPreferences prefs = Features.preferences();
        if (prefs != null) prefs.edit().putBoolean(REMOTE_ENABLED, on).apply();
        Analysis.resetEngine();
    }

    public static String host() {
        SharedPreferences prefs = Features.preferences();
        if (prefs == null) return "";
        String raw = prefs.getString(REMOTE_HOST, "");
        return raw == null ? "" : raw.trim();
    }

    public static void setHost(String value) {
        SharedPreferences prefs = Features.preferences();
        String cleaned = value == null ? "" : value.trim();
        if (prefs != null) prefs.edit().putString(REMOTE_HOST, cleaned).apply();
        Analysis.resetEngine();
    }

    public static boolean hasServer() {
        return parseEndpoint(host()) != null;
    }

    public static String displayAddress() {
        Endpoint ep = parseEndpoint(host());
        return ep == null ? "Not set (tap to configure)" : ep.host + ":" + ep.port;
    }

    public static String token() {
        SharedPreferences prefs = Features.preferences();
        if (prefs == null) return "";
        String raw = prefs.getString(REMOTE_TOKEN, "");
        return raw == null ? "" : raw.trim();
    }

    public static void setToken(String value) {
        SharedPreferences prefs = Features.preferences();
        String cleaned = value == null ? "" : value.trim();
        if (prefs != null) prefs.edit().putString(REMOTE_TOKEN, cleaned).apply();
        Analysis.resetEngine();
    }

    public static boolean fallbackToLocal() {
        SharedPreferences prefs = Features.preferences();
        return prefs == null || prefs.getBoolean(REMOTE_FALLBACK, true);
    }

    public static void setFallbackToLocal(boolean on) {
        SharedPreferences prefs = Features.preferences();
        if (prefs != null) prefs.edit().putBoolean(REMOTE_FALLBACK, on).apply();
        Analysis.resetEngine();
    }

    /** Remote engine threads for live analysis; 0 means Auto (4, clamped by server). */
    public static int threads() {
        SharedPreferences prefs = Features.preferences();
        int value = prefs == null ? 0 : prefs.getInt(REMOTE_THREADS, 0);
        return Math.max(0, Math.min(64, value));
    }

    public static void setThreads(int threads) {
        SharedPreferences prefs = Features.preferences();
        if (prefs != null) prefs.edit().putInt(REMOTE_THREADS, Math.max(0, threads)).apply();
        Analysis.resetEngine();
    }

    public static Endpoint endpoint() {
        return parseEndpoint(host());
    }

    /** Parses "host", "host:port", "[ipv6]:port", optionally with a scheme prefix. */
    public static Endpoint parseEndpoint(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        s = s.trim();
        if (s.isEmpty()) return null;

        String h;
        int p = DEFAULT_PORT;
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close < 2) return null;
            h = s.substring(1, close).trim();
            if (close + 1 < s.length() && s.charAt(close + 1) == ':') {
                p = parsePort(s.substring(close + 2));
                if (p <= 0) return null;
            }
        } else {
            int colon = s.lastIndexOf(':');
            if (colon > 0 && s.indexOf(':') == colon) {
                h = s.substring(0, colon).trim();
                p = parsePort(s.substring(colon + 1));
                if (p <= 0) return null;
            } else {
                h = s;
            }
        }
        return h.isEmpty() ? null : new Endpoint(h, p);
    }

    private static int parsePort(String text) {
        try {
            int port = Integer.parseInt(text.trim());
            return (port >= 1 && port <= 65535) ? port : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Performs a quick UCI handshake against the configured remote server. Must run off main thread. */
    public static TestResult testConnection(String hostSpec, String authToken) {
        Endpoint ep = parseEndpoint(hostSpec);
        if (ep == null) {
            return new TestResult(false, null, 0, "Invalid server address");
        }
        long started = System.currentTimeMillis();
        Socket socket = null;
        try {
            socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(ep.host, ep.port), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(CONNECT_TIMEOUT_MS);

            PrintWriter out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream()), true);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()), 8192);

            String tok = authToken == null ? "" : authToken.trim();
            if (!tok.isEmpty()) {
                out.println("AUTH " + tok);
                String auth = in.readLine();
                if (auth == null) return new TestResult(false, null, 0, "Server closed during auth");
                if (!"AUTHOK".equals(auth.trim())) {
                    return new TestResult(false, null, 0, "Authentication failed (" + auth.trim() + ")");
                }
            }

            out.println("uci");
            String engineName = "UCI Engine";
            long deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;
            while (System.currentTimeMillis() < deadline) {
                String line = in.readLine();
                if (line == null) return new TestResult(false, null, 0, "Server closed before uciok");
                if (line.startsWith("AUTHERR")) {
                    return new TestResult(false, null, 0, "Server requires an auth token");
                }
                if (line.startsWith("id name ")) {
                    engineName = line.substring("id name ".length()).trim();
                } else if (line.startsWith("uciok")) {
                    long latency = Math.max(1, System.currentTimeMillis() - started);
                    out.println("quit");
                    return new TestResult(true, engineName, latency, null);
                }
            }
            return new TestResult(false, null, 0, "Timed out waiting for uciok");
        } catch (IOException e) {
            String msg = e.getMessage();
            return new TestResult(false, null, 0, msg != null && !msg.isEmpty() ? msg : e.getClass().getSimpleName());
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
