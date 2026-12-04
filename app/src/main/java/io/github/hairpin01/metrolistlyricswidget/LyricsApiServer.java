package io.github.hairpin01.metrolistlyricswidget;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal HTTP/1.1 REST API server exposing current playback state as JSON.
 *
 * Endpoints:
 *   GET /              → same as /state
 *   GET /state         → full current-track JSON with lyrics line
 *   GET /health        → {"ok":true}
 *
 * The server runs on the configured port (default 4672) and only accepts
 * connections on localhost (127.0.0.1) to avoid leaking data over the network.
 *
 * Lifecycle: start() / stop() can be called from any thread.
 */
final class LyricsApiServer {

    private static final String TAG = "LyricsApiServer";
    static final int DEFAULT_PORT = 4672;

    private static final String STATE_PREFS = "widget_state";

    private final Context appContext;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger generation = new AtomicInteger(0);
    private volatile ServerSocket serverSocket;
    private volatile int currentPort = -1;
    private final ExecutorService acceptor = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "LyricsApi-acceptor");
            t.setDaemon(true);
            return t;
        }
    });
    private final ExecutorService workers = Executors.newCachedThreadPool(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "LyricsApi-worker");
            t.setDaemon(true);
            return t;
        }
    });

    LyricsApiServer(Context context) {
        this.appContext = context.getApplicationContext();
    }

    /** Start listening on the given port. No-op if already running on the same port. */
    void start(final int port) {
        final int gen;
        synchronized (this) {
            if (running.get() && port == currentPort) return;
            // Tear down any existing listener before binding the new one.
            running.set(false);
            ServerSocket old = serverSocket;
            serverSocket = null;
            if (old != null) closeQuietly(old);
            gen = generation.incrementAndGet();
            currentPort = port;
            running.set(true);
        }
        acceptor.execute(new Runnable() {
            @Override public void run() {
                listen(port, gen);
            }
        });
    }

    /** Stop the server and close the socket. */
    void stop() {
        synchronized (this) {
            generation.incrementAndGet();
            running.set(false);
            ServerSocket ss = serverSocket;
            serverSocket = null;
            currentPort = -1;
            if (ss != null) closeQuietly(ss);
        }
    }

    private static void closeQuietly(ServerSocket ss) {
        try { ss.close(); } catch (IOException ignored) {}
    }

    boolean isRunning() {
        return running.get();
    }

    // ── accept loop ──────────────────────────────────────────────────────────

    private void listen(int port, int gen) {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("127.0.0.1", port));
            serverSocket = ss;
            Log.i(TAG, "REST API listening on 127.0.0.1:" + port);
            while (running.get() && generation.get() == gen) {
                final Socket client;
                try {
                    client = ss.accept();
                } catch (IOException e) {
                    if (!running.get() || generation.get() != gen) break;
                    Log.w(TAG, "accept error: " + e.getMessage());
                    continue;
                }
                workers.execute(new Runnable() {
                    @Override public void run() {
                        handleClient(client);
                    }
                });
            }
        } catch (IOException e) {
            if (running.get() && generation.get() == gen)
                Log.e(TAG, "server socket error: " + e.getMessage());
        } finally {
            if (generation.get() == gen) {
                running.set(false);
                Log.i(TAG, "REST API stopped");
            }
        }
    }

    // ── request handler ──────────────────────────────────────────────────────

    private void handleClient(Socket client) {
        try {
            client.setSoTimeout(5000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
            String requestLine = reader.readLine();
            if (requestLine == null) return;

            // Skip headers
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) { /* consumed */ }

            String path = parsePath(requestLine);
            String body;
            String contentType;

            if ("/health".equals(path)) {
                body = "{\"ok\":true}";
                contentType = "application/json";
            } else if (path.equals("/") || path.startsWith("/state")) {
                body = buildStateJson();
                contentType = "application/json";
            } else if (path.startsWith("/lyrics")) {
                body = buildLyricsJson();
                contentType = "application/json";
            } else {
                sendResponse(client.getOutputStream(), 404, "application/json",
                        "{\"error\":\"not found\",\"path\":" + jsonString(path) + "}");
                return;
            }
            sendResponse(client.getOutputStream(), 200, contentType, body);
        } catch (IOException e) {
            Log.d(TAG, "client I/O error: " + e.getMessage());
        } finally {
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    private static String parsePath(String requestLine) {
        // e.g. "GET /state HTTP/1.1"
        String[] parts = requestLine.split(" ", 3);
        if (parts.length < 2) return "/";
        String raw = parts[1];
        int q = raw.indexOf('?');
        return q == -1 ? raw : raw.substring(0, q);
    }

    private static void sendResponse(OutputStream out, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 " + status + " " + statusText(status) + "\r\n"
                + "Content-Type: " + contentType + "; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static String statusText(int code) {
        switch (code) {
            case 200: return "OK";
            case 404: return "Not Found";
            default:  return "Error";
        }
    }

    // ── JSON builder ─────────────────────────────────────────────────────────

    private String buildLyricsJson() {
        SharedPreferences state = appContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE);
        String trackId  = clean(state.getString(Constants.EXTRA_TRACK_ID, ""));
        String title    = clean(state.getString(Constants.EXTRA_TITLE, ""));
        String artist   = clean(state.getString(Constants.EXTRA_ARTIST, ""));
        String provider = clean(state.getString(Constants.EXTRA_PROVIDER, ""));
        String rawLyrics = state.getString(Constants.EXTRA_RAW_LYRICS, "");
        String lyricsJson = state.getString(Constants.EXTRA_LYRICS_JSON, "");
        if (lyricsJson == null || lyricsJson.trim().isEmpty()) {
            lyricsJson = "[]";
        }
        boolean karaoke = state.getBoolean(Constants.EXTRA_KARAOKE, false);
        long duration   = state.getLong(Constants.EXTRA_DURATION, 0L);

        StringBuilder sb = new StringBuilder();
        sb.append('{');
        appendField(sb, "track_id", trackId);     sb.append(',');
        appendField(sb, "title", title);           sb.append(',');
        appendField(sb, "artist", artist);         sb.append(',');
        appendField(sb, "provider", provider);     sb.append(',');
        appendField(sb, "raw_lyrics", rawLyrics);   sb.append(',');
        sb.append("\"karaoke\":").append(karaoke).append(',');
        sb.append("\"duration_ms\":").append(duration).append(',');
        sb.append("\"lyrics\":").append(lyricsJson);
        sb.append('}');
        return sb.toString();
    }

    private String buildStateJson() {
        SharedPreferences state = appContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE);
        String trackId  = clean(state.getString(Constants.EXTRA_TRACK_ID, ""));
        String title    = clean(state.getString(Constants.EXTRA_TITLE, ""));
        String artist   = clean(state.getString(Constants.EXTRA_ARTIST, ""));
        String artwork  = clean(state.getString(Constants.EXTRA_ARTWORK, ""));
        String previous = clean(state.getString(Constants.EXTRA_PREVIOUS, ""));
        String current  = clean(state.getString(Constants.EXTRA_CURRENT, ""));
        String next     = clean(state.getString(Constants.EXTRA_NEXT, ""));
        String previousContext = clean(state.getString(Constants.EXTRA_PREVIOUS_CONTEXT, previous));
        String nextContext     = clean(state.getString(Constants.EXTRA_NEXT_CONTEXT, next));
        String status   = clean(state.getString(Constants.EXTRA_STATUS, ""));
        String provider = clean(state.getString(Constants.EXTRA_PROVIDER, ""));
        boolean playing = state.getBoolean(Constants.EXTRA_PLAYING, false);
        long position   = state.getLong(Constants.EXTRA_POSITION, 0L);
        long duration   = state.getLong(Constants.EXTRA_DURATION, 0L);
        long updatedAt  = state.getLong("updated_at", 0L);
        int highlightEnd  = state.getInt(Constants.EXTRA_HIGHLIGHT_END, -1);
        int activeStart   = state.getInt(Constants.EXTRA_ACTIVE_START, -1);
        int activeEnd     = state.getInt(Constants.EXTRA_ACTIVE_END, -1);
        boolean karaoke   = state.getBoolean(Constants.EXTRA_KARAOKE, false);

        // Extrapolate position using wall-clock if playing
        long effectivePosition = position;
        if (playing && updatedAt > 0L) {
            effectivePosition += Math.max(0L, System.currentTimeMillis() - updatedAt);
        }
        if (duration > 0L) effectivePosition = Math.min(duration, effectivePosition);

        StringBuilder sb = new StringBuilder();
        sb.append('{');
        appendField(sb, "track_id", trackId);             sb.append(',');
        appendField(sb, "title", title);                   sb.append(',');
        appendField(sb, "artist", artist);                 sb.append(',');
        appendField(sb, "artwork_url", artwork);           sb.append(',');
        appendField(sb, "previous", previous);             sb.append(',');
        appendField(sb, "previous_context", previousContext); sb.append(',');
        appendField(sb, "current", current);               sb.append(',');
        appendField(sb, "next", next);                     sb.append(',');
        appendField(sb, "next_context", nextContext);      sb.append(',');
        appendField(sb, "status", status);                 sb.append(',');
        appendField(sb, "provider", provider);             sb.append(',');
        sb.append("\"playing\":").append(playing).append(',');
        sb.append("\"position_ms\":").append(effectivePosition).append(',');
        sb.append("\"duration_ms\":").append(duration).append(',');
        sb.append("\"updated_at\":").append(updatedAt).append(',');
        sb.append("\"karaoke\":").append(karaoke).append(',');
        sb.append("\"highlight_end\":").append(highlightEnd).append(',');
        sb.append("\"active_start\":").append(activeStart).append(',');
        sb.append("\"active_end\":").append(activeEnd);
        sb.append('}');
        return sb.toString();
    }

    private static void appendField(StringBuilder sb, String key, String value) {
        sb.append('"').append(key).append("\":").append(jsonString(value));
    }

    static String jsonString(String value) {
        if (value == null) return "null";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n");  break;
                case '\r': sb.append("\\r");  break;
                case '\t': sb.append("\\t");  break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String clean(String v) {
        return v == null ? "" : v.trim();
    }
}