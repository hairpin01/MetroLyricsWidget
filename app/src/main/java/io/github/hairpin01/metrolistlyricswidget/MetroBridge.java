package io.github.hairpin01.metrolistlyricswidget;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

final class MetroBridge implements Runnable {
    private static final Map<Object, MetroBridge> ACTIVE = new WeakHashMap<Object, MetroBridge>();
    private static final int CONTEXT_LINE_LIMIT = 6;

    static void attach(Object service, ClassLoader classLoader) {
        if (!(service instanceof Context)) return;
        synchronized (ACTIVE) {
            MetroBridge old = ACTIVE.get(service);
            if (old != null) return;
            MetroBridge bridge = new MetroBridge(service, (Context) service, classLoader);
            ACTIVE.put(service, bridge);
            bridge.start();
        }
    }

    static void detach(Object service) {
        synchronized (ACTIVE) {
            MetroBridge bridge = ACTIVE.remove(service);
            if (bridge != null) bridge.stop();
        }
    }

    private final Object service;
    private final Context context;
    private final ClassLoader targetClassLoader;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "MetroLyrics-loader");
            thread.setDaemon(true);
            return thread;
        }
    });

    private volatile boolean stopped;
    private volatile List<LyricLine> lyricLines = Collections.emptyList();
    private volatile int lyricsOffsetMs;
    private volatile int manualOffsetMs;
    private long nextSettingsReadAtMs;
    private volatile String lyricProvider = "";
    private volatile String lyricsTrackId = "";
    private volatile String currentRawLyrics = "";
    private volatile String currentLyricsJson = "[]";
    private Future<?> loaderTask;

    private String currentTrackId = "";
    private String currentTitle = "MetroList";
    private String currentArtist = "";
    private String currentArtwork = "";
    private String currentPrevious = "";
    private String currentPreviousContext = "";
    private String currentLineText = "";
    private String currentNextText = "";
    private String currentNextContext = "";
    private String lastPayload = "";
    private boolean dbErrorLogged;

    private MetroBridge(Object service, Context context, ClassLoader targetClassLoader) {
        this.service = service;
        this.context = context;
        this.targetClassLoader = targetClassLoader;
    }

    private void start() {
        log("bridge attached to MusicService");
        handler.postDelayed(this, 350L);
    }

    private void stop() {
        stopped = true;
        handler.removeCallbacks(this);
        if (loaderTask != null) loaderTask.cancel(true);
        worker.shutdownNow();
        log("bridge detached");
    }

    @Override
    public void run() {
        if (stopped) return;
        long nextDelay = 900L;
        try {
            Object player = getField(service, "player");
            processApiCommand();
            if (player == null) {
                sendIdle("плеер запускается");
                schedule(nextDelay);
                return;
            }

            String trackId = currentSongTrackId(player);
            boolean playing = stateFlowBool(player, "isPlaying", false);
            nextDelay = playing ? 220L : 700L;

            if (trackId.length() == 0) {
                if (currentTrackId.length() != 0) resetTrack();
                sendIdle("ожидание");
                schedule(nextDelay);
                return;
            }

            TrackInfo info = readTrackInfo(player, trackId);
            long position = playbackPositionMs(player);
            long duration = stateFlowLong(player, "duration", 0L);
            if (!trackId.equals(currentTrackId)) {
                beginTrack(trackId, info, playing, position, duration);
            } else {
                if (info.title.length() != 0) currentTitle = info.title;
                if (info.artist.length() != 0) currentArtist = info.artist;
                if (info.artwork.length() != 0) currentArtwork = info.artwork;
            }

            if (trackId.equals(lyricsTrackId) && !lyricLines.isEmpty()) {
                nextDelay = Math.min(nextDelay, emitCurrentLine(position, duration, playing, false));
            } else {
                emitHeartbeat(position, duration, playing);
            }
        } catch (Throwable error) {
            log("poll failed: " + error);
        }
        schedule(nextDelay);
    }

    private void processApiCommand() {
        String commandId = null;
        try {
            android.net.Uri uri = android.net.Uri.parse("content://" + Constants.MODULE_PACKAGE + ".settings/command");
            android.database.Cursor cursor = context.getContentResolver().query(uri, null, null, null, null);
            if (cursor == null) return;
            String value = "";
            try { if (cursor.moveToFirst()) value = cursor.getString(0); } finally { cursor.close(); }
            int split = value.indexOf(':');
            if (split <= 0) return;
            commandId = value.substring(0, split);
            String id = commandId;
            String command = value.substring(split + 1);
            Object player = getField(service, "player");
            if (player == null) return;
            boolean playing = stateFlowBool(player, "isPlaying", false);
            if ("play".equals(command)) call(player, "resume");
            else if ("pause".equals(command)) call(player, "pause");
            else if ("toggle".equals(command)) call(player, playing ? "pause" : "resume");
            else if ("next".equals(command)) call(player, "skipToNext");
            else if ("previous".equals(command)) call(player, "skipToPrevious");
            else if ("like".equals(command)) {
                Object song = currentSongValue(player);
                if (song != null) {
                    Class<?> likeState = XposedHelpers.findClass("com.metrolist.shared.state.SongLikeState", targetClassLoader);
                    XposedHelpers.callStaticMethod(likeState, "toggleLike", song);
                }
            } else if ("download".equals(command)) {
                enqueueDownload(currentSongValue(player));
            }
            android.content.ContentValues cleared = new android.content.ContentValues();
            cleared.put(SettingsProvider.COLUMN_COMMAND, "");
            int clearedRows = context.getContentResolver().update(
                    SettingsProvider.COMMAND_URI, cleared, id, null);
            if (clearedRows != 1) {
                log("API command completed but mailbox clear missed: " + command + " id=" + id);
            } else {
                log("API command completed: " + command + " id=" + id);
            }
        } catch (Throwable error) {
            if (commandId != null) {
                try {
                    clearApiCommand(commandId);
                } catch (Throwable clearError) {
                    log("API command cleanup failed: " + clearError);
                }
            }
            log("API command failed: " + error);
        }
    }

    private void clearApiCommand(String id) {
        android.content.ContentValues cleared = new android.content.ContentValues();
        cleared.put(SettingsProvider.COLUMN_COMMAND, "");
        context.getContentResolver().update(SettingsProvider.COMMAND_URI, cleared, id, null);
    }

    private void schedule(long delayMs) {
        if (!stopped) handler.postDelayed(this, delayMs);
    }

    private void resetTrack() {
        currentTrackId = "";
        currentTitle = "MetroList";
        currentArtist = "";
        currentArtwork = "";
        lyricLines = Collections.emptyList();
        lyricsTrackId = "";
        lyricProvider = "";
        currentRawLyrics = "";
        currentLyricsJson = "[]";
        lyricsOffsetMs = 0;
        if (loaderTask != null) loaderTask.cancel(true);
    }

    private void beginTrack(final String trackId, TrackInfo info, boolean playing, long position, long duration) {
        currentTrackId = trackId;
        currentTitle = info.title.length() == 0 ? "MetroList" : info.title;
        currentArtist = info.artist;
        currentArtwork = info.artwork;
        lyricLines = Collections.emptyList();
        lyricsTrackId = "";
        lyricProvider = "";
        currentRawLyrics = "";
        currentLyricsJson = "[]";
        lyricsOffsetMs = 0;
        lastPayload = "";

        if (loaderTask != null) loaderTask.cancel(true);
        sendSnapshot("", "Ищу синхронный текст…", "", "поиск текста", "", playing, position, duration, true);
        loaderTask = worker.submit(new Runnable() {
            @Override public void run() { loadLyrics(trackId); }
        });
    }

    private void loadLyrics(String trackId) {
        boolean helperStarted = false;
        for (int attempt = 0; attempt < 38 && !stopped && trackId.equals(currentTrackId); attempt++) {
            DbResult db = readDatabase(trackId);
            if (db.offsetKnown) lyricsOffsetMs = db.offsetMs;
            if (validLyrics(db.lyrics)) {
                if (acceptLyrics(trackId, db.lyrics, db.provider, db.offsetMs)) return;
            }

            if (!helperStarted && attempt >= 1) {
                helperStarted = true;
                requestLyricsFromMetroList(trackId);
            }

            try {
                Thread.sleep(750L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            }
        }

        if (!stopped && trackId.equals(currentTrackId) && lyricLines.isEmpty()) {
            handler.post(new Runnable() {
                @Override public void run() {
                    if (!stopped && trackId.equals(currentTrackId) && lyricLines.isEmpty()) {
                        boolean playing = isPlayerPlaying();
                        long[] timeline = playerTimeline();
                        sendSnapshot("", "Нет синхронизированного текста", "", "нет текста", "",
                                playing, timeline[0], timeline[1], true);
                    }
                }
            });
        }
    }

    // MetroList 14.2 can leave currentPosition unchanged for 5s in the background.
    // Read the player clock on the main looper, including after seeks and pauses.
    private long playbackPositionMs(Object player) {
        return positionOrFallback(call(player, "getRealtimePositionMs"),
                () -> stateFlowLong(player, "currentPosition", 0L));
    }

    static long positionOrFallback(Object realtime, java.util.function.LongSupplier fallback) {
        if (realtime instanceof Number) {
            long position = ((Number) realtime).longValue();
            if (position >= 0L) return position;
        }
        return fallback.getAsLong();
    }

    private long[] playerTimeline() {
        try {
            Object player = getField(service, "player");
            return new long[]{
                    playbackPositionMs(player),
                    stateFlowLong(player, "duration", 0L)
            };
        } catch (Throwable ignored) {
            return new long[]{0L, 0L};
        }
    }

    private DbResult readDatabase(String trackId) {
        SQLiteDatabase db = null;
        Cursor cursor = null;
        try {
            File file = context.getDatabasePath("song.db");
            if (!file.exists()) return new DbResult(null, "", 0, false);
            db = SQLiteDatabase.openDatabase(
                    file.getAbsolutePath(),
                    null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS
            );
            cursor = db.rawQuery(
                    "SELECT l.lyrics, l.provider, COALESCE(s.lyricsOffset, 0) " +
                            "FROM lyrics l LEFT JOIN song s ON s.id = l.id WHERE l.id = ? LIMIT 1",
                    new String[]{trackId}
            );
            if (cursor.moveToFirst()) {
                return new DbResult(cursor.getString(0), cursor.getString(1), cursor.getInt(2), true);
            }
            cursor.close();
            cursor = db.rawQuery("SELECT COALESCE(lyricsOffset, 0) FROM song WHERE id = ? LIMIT 1", new String[]{trackId});
            if (cursor.moveToFirst()) return new DbResult(null, "", cursor.getInt(0), true);
        } catch (Throwable error) {
            if (!dbErrorLogged) {
                dbErrorLogged = true;
                log("database read failed, reflection fallback remains active: " + error);
            }
        } finally {
            if (cursor != null) try { cursor.close(); } catch (Throwable ignored) {}
            if (db != null) try { db.close(); } catch (Throwable ignored) {}
        }
        return new DbResult(null, "", 0, false);
    }

    private void requestLyricsFromMetroList(final String expectedTrackId) {
        try {
            Object player = getField(service, "player");
            Object song = currentSongValue(player);
            if (song == null) return;
            String songId = string(read(song, "id", "getId"));
            if (songId.length() != 0 && !expectedTrackId.equals(songId)) return;
            String title = string(read(song, "title", "getTitle"));
            Object artists = read(song, "artists", "getArtists");
            String artist = artistNames(artists);
            log("fetch track=" + expectedTrackId + ", songId=" + songId + ", title=" + title + ", artist=" + artist);
            Long durationRaw = stateFlowLongBox(player, "duration");
            Long duration = durationRaw == null ? null : durationRaw;
            Object helper = resolveLyricsRepository();
            if (helper == null) {
                log("LyricsRepository not resolved via Koin");
                return;
            }
            final Object repository = helper;
            final Class<?> continuationClass = Class.forName("kotlin.coroutines.Continuation", false, targetClassLoader);
            Class<?> emptyContextClass = Class.forName("kotlin.coroutines.EmptyCoroutineContext", false, targetClassLoader);
            final Object emptyContext = XposedHelpers.getStaticObjectField(emptyContextClass, "INSTANCE");

            Object continuation = Proxy.newProxyInstance(
                    targetClassLoader,
                    new Class<?>[]{continuationClass},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String name = method.getName();
                            if ("getContext".equals(name)) return emptyContext;
                            if ("resumeWith".equals(name)) {
                                if (args != null && args.length != 0) handleFetchResult(expectedTrackId, args[0]);
                                return null;
                            }
                            if ("toString".equals(name)) return "MetroLyricsContinuation";
                            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                            if ("equals".equals(name)) return args != null && args.length == 1 && proxy == args[0];
                            return null;
                        }
                    }
            );

            // MetroList 14: LyricsRepository.getLyrics(videoId, title, artist, duration?, album?, ...)
            // $default synthetic keeps defaults: mask 0b11111110_00000000 (defaults for params 5..12)
            Method target = null;
            for (Method method : repository.getClass().getMethods()) {
                if (!"getLyrics$default".equals(method.getName())) continue;
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 14) { target = method; break; }
            }
            if (target == null) {
                for (Method method : repository.getClass().getMethods()) {
                    if (!"getLyrics".equals(method.getName())) continue;
                    Class<?>[] params = method.getParameterTypes();
                    if (params.length == 13 && params[12] == continuationClass) { target = method; break; }
                }
                if (target != null) {
                    // call full signature with explicit defaults
                    Object immediate = invokeFullGetLyrics(target, repository, expectedTrackId, title, artist, duration, continuation);
                    Object suspended = coroutineSuspendedMarker();
                    if (immediate != null && immediate != suspended) handleFetchResult(expectedTrackId, immediate);
                    log("requested lyrics through MetroList LyricsRepository (full)");
                    return;
                }
                log("LyricsRepository.getLyrics method not found");
                return;
            }
            Object repository2 = repository;
            Object[] args = new Object[14];
            args[0] = repository2;
            args[1] = expectedTrackId;
            args[2] = title;
            args[3] = artist;
            args[4] = duration;
            args[5] = null;
            int mask = 0;
            for (int bit = 4; bit <= 11; bit++) mask |= (1 << bit);
            args[12] = Integer.valueOf(mask);
            args[13] = continuation;
            target.setAccessible(true);
            log("LyricsRepository method=" + target + ", track=" + expectedTrackId + ", title=" + title);
            Object immediate = target.invoke(null, args);
            Object suspended = coroutineSuspendedMarker();
            if (immediate != null && immediate != suspended) handleFetchResult(expectedTrackId, immediate);
            log("requested lyrics through MetroList LyricsRepository");
        } catch (Throwable error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            log("LyricsRepository request failed: " + cause);
        }
    }
    private Object invokeFullGetLyrics(Method method, Object repository, String videoId, String title, String artist, Long duration, Object continuation) {
        try {
            Class<?> providerClass = null;
            try { providerClass = Class.forName("com.metrolist.shared.model.LyricsProvider", false, targetClassLoader); }
            catch (Throwable ignored) {}
            Object emptyProviders = providerClass == null ? null
                    : java.lang.reflect.Array.newInstance(providerClass, 0);
            Object[] args = new Object[13];
            args[0] = videoId; args[1] = title; args[2] = artist; args[3] = duration;
            args[4] = null; // album
            args[5] = emptyProviders; // preferredProviders
            args[6] = Boolean.FALSE; // skipCache
            args[7] = Boolean.FALSE; // isVideoContext
            args[8] = Boolean.FALSE; // preferVideoProviders
            args[9] = Boolean.FALSE; // ignoreVideoIdentity
            args[10] = null; // onLyricsAvailable (suspend -> Continuation-only fn, null unsafe)
            args[11] = continuation;
            // suspend lambda param: pass null only if Kotlin accepts; safer to fail and log
            method.setAccessible(true);
            return method.invoke(repository, args);
        } catch (Throwable error) {
            log("full getLyrics invocation failed: " + error);
            return null;
        }
    }
    private Object resolveLyricsRepository() {
        try {
            Class<?> repoClass = Class.forName("com.metrolist.shared.repository.LyricsRepository", false, targetClassLoader);
            Object resolved = resolveKoinClass(repoClass);
            if (resolved != null) log("LyricsRepository resolved via Koin rootScope");
            return resolved;
        } catch (Throwable error) {
            log("resolveLyricsRepository failed: " + error);
            return null;
        }
    }

    private Object resolveKoinClass(Class<?> targetClass) {
        try {
            Class<?> globalCtx = Class.forName("org.koin.core.context.GlobalContext", false, targetClassLoader);
            Object koin = XposedHelpers.getStaticObjectField(globalCtx, "_koin");
            if (koin == null) {
                Object globalInstance = XposedHelpers.getStaticObjectField(globalCtx, "INSTANCE");
                koin = XposedHelpers.getObjectField(globalInstance, "_koin");
            }
            if (koin == null) return null;
            Object scopeRegistry = XposedHelpers.getObjectField(koin, "scopeRegistry");
            Object rootScope = XposedHelpers.getObjectField(scopeRegistry, "rootScope");
            if (rootScope == null) return null;
            Class<?> reflectionClass = Class.forName("kotlin.jvm.internal.Reflection", false, targetClassLoader);
            Object kClass = XposedHelpers.callStaticMethod(reflectionClass, "getOrCreateKotlinClass", targetClass);
            return XposedHelpers.callMethod(rootScope, "resolve", kClass, null);
        } catch (Throwable error) {
            log("Koin resolve failed for " + targetClass.getName() + ": " + error);
            return null;
        }
    }

    private void enqueueDownload(Object song) throws Throwable {
        if (song == null) throw new IllegalStateException("no current song");
        Class<?> managerClass = Class.forName("com.metrolist.android.playback.SongDownloadManager", false, targetClassLoader);
        Object manager = resolveKoinClass(managerClass);
        if (manager == null) throw new IllegalStateException("SongDownloadManager unavailable");

        final Class<?> continuationClass = Class.forName("kotlin.coroutines.Continuation", false, targetClassLoader);
        final Class<?> emptyContextClass = Class.forName("kotlin.coroutines.EmptyCoroutineContext", false, targetClassLoader);
        final Object emptyContext = XposedHelpers.getStaticObjectField(emptyContextClass, "INSTANCE");
        Object continuation = Proxy.newProxyInstance(
                targetClassLoader,
                new Class<?>[]{continuationClass},
                new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("getContext".equals(method.getName())) return emptyContext;
                        if ("resumeWith".equals(method.getName())) {
                            log("download coroutine completed: " + (args == null || args.length == 0 ? "" : args[0]));
                            return null;
                        }
                        if ("toString".equals(method.getName())) return "MetroLyricsDownloadContinuation";
                        if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                        if ("equals".equals(method.getName())) return args != null && args.length == 1 && proxy == args[0];
                        return null;
                    }
                });

        Method download = null;
        for (Method method : managerClass.getMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if ("download".equals(method.getName()) && params.length == 2
                    && params[1] == continuationClass) {
                download = method;
                break;
            }
        }
        if (download == null) throw new NoSuchMethodException("SongDownloadManager.download");
        Object result = download.invoke(manager, song, continuation);
        Object suspended = coroutineSuspendedMarker();
        if (result != null && result != suspended) log("download request returned: " + result);
        else log("download request queued");
    }

    private Object coroutineSuspendedMarker() {
        try {
            Class<?> intrinsics = Class.forName("kotlin.coroutines.intrinsics.IntrinsicsKt", false, targetClassLoader);
            return XposedHelpers.callStaticMethod(intrinsics, "getCOROUTINE_SUSPENDED");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void handleFetchResult(String expectedTrackId, Object result) {
        if (result == null || stopped || !expectedTrackId.equals(currentTrackId)) return;
        try {
            if (result.getClass().getName().contains("Result$Failure")) {
                log("MetroList lyrics fetch returned failure: " + result);
                return;
            }
            String raw = string(read(result, "lyrics", "getLyrics"));
            String provider = string(read(result, "provider", "getProvider"));
            if (validLyrics(raw)) acceptLyrics(expectedTrackId, raw, provider, lyricsOffsetMs);
        } catch (Throwable error) {
            log("could not unwrap lyrics result: " + error);
        }
    }

    private boolean acceptLyrics(String trackId, String rawLyrics, String provider, int offsetMs) {
        if (!trackId.equals(currentTrackId) || !validLyrics(rawLyrics)) return false;
        List<LyricLine> fallback = parseFallback(rawLyrics);
        List<LyricLine> parsed = hasKaraokeTimings(fallback)
                ? fallback : parseUsingMetroList(rawLyrics);
        if (parsed.isEmpty()) parsed = fallback;
        if (parsed.isEmpty()) {
            lyricsTrackId = trackId;
            lyricProvider = provider == null ? "" : provider;
            lyricsOffsetMs = offsetMs;
            handler.post(new Runnable() {
                @Override public void run() {
                    if (trackId.equals(currentTrackId)) {
                        boolean playing = isPlayerPlaying();
                        long[] timeline = playerTimeline();
                        sendSnapshot("", "Текст найден, но без таймкодов", "", "нет синхронизации", lyricProvider,
                                playing, timeline[0], timeline[1], true);
                    }
                }
            });
            return true;
        }

        lyricLines = Collections.unmodifiableList(mergeSameTime(parsed));
        currentRawLyrics = rawLyrics;
        currentLyricsJson = buildJsonFromLines(lyricLines);
        lyricsTrackId = trackId;
        lyricProvider = provider == null ? "" : provider.trim();
        lyricsOffsetMs = offsetMs;
        log("loaded " + lyricLines.size() + " timed lines for " + trackId + " from " + lyricProvider);
        handler.removeCallbacks(this);
        handler.post(this);
        return true;
    }

    private static String buildJsonFromLines(List<LyricLine> lines) {
        if (lines == null || lines.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("(".replace("(", "["));
        boolean first = true;
        for (LyricLine line : lines) {
            if (line == null) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"time_ms\":").append(line.timeMs);
            sb.append(",\"text\":").append(LyricsApiServer.jsonString(line.text));
            sb.append(",\"bg\":").append(line.background);
            sb.append('}');
        }
        sb.append(']');
        return sb.toString();
    }

    private List<LyricLine> parseUsingMetroList(String rawLyrics) {
        List<LyricLine> result = new ArrayList<LyricLine>();
        try {
            Class<?> utilsClass = Class.forName("com.metrolist.shared.api.lyrics.LyricsUtils", false, targetClassLoader);
            Object parsed = XposedHelpers.callStaticMethod(utilsClass, "parseLyrics", rawLyrics);
            if (parsed instanceof Iterable) {
                for (Object entry : (Iterable<?>) parsed) {
                    long time = number(read(entry, "time", "getTime"), -1L);
                    String text = LyricsParser.normalizeText(string(read(entry, "text", "getText")));
                    boolean background = bool(read(entry, "isBackground", "isBackground", "getBackground"), false);
                    List<LyricToken> tokens = tokensFromWords(entry);
                    if (time >= 0L && (text.length() != 0 || !tokens.isEmpty())) {
                        result.add(new LyricLine(time, text, background, tokens));
                    }
                }
            }
        } catch (Throwable error) {
            log("MetroList parser unavailable, using internal parser: " + error);
        }
        Collections.sort(result);
        return result;
    }

    private List<LyricLine> parseFallback(String rawLyrics) {
        return LyricsParser.parse(rawLyrics);
    }

    private static boolean hasKaraokeTimings(List<LyricLine> lines) {
        for (LyricLine line : lines) {
            if (!line.tokens.isEmpty()) return true;
        }
        return false;
    }

    private List<LyricLine> mergeSameTime(List<LyricLine> input) {
        Collections.sort(input, new Comparator<LyricLine>() {
            @Override public int compare(LyricLine a, LyricLine b) { return a.compareTo(b); }
        });
        List<LyricLine> merged = new ArrayList<LyricLine>();
        for (LyricLine line : input) {
            if (line.text.length() == 0) continue;
            if (!merged.isEmpty()) {
                LyricLine last = merged.get(merged.size() - 1);
                if (last.timeMs == line.timeMs) {
                    if (last.text.equals(line.text)) {
                        if (last.tokens.isEmpty() && !line.tokens.isEmpty()) {
                            merged.set(merged.size() - 1,
                                    new LyricLine(last.timeMs, last.text,
                                            last.background && line.background, line.tokens));
                        }
                    } else {
                        // Keep timings from the leading/main line. Timings belonging to
                        // an appended simultaneous line may overlap and need shifted
                        // ranges, so that appended part intentionally stays plain.
                        merged.set(merged.size() - 1,
                                new LyricLine(last.timeMs, last.text + "  ·  " + line.text,
                                        last.background && line.background, last.tokens));
                    }
                    continue;
                }
            }
            merged.add(line);
        }
        return merged;
    }

    private int manualLyricsOffsetMs() {
        long now = SystemClock.elapsedRealtime();
        if (now < nextSettingsReadAtMs) return manualOffsetMs;
        nextSettingsReadAtMs = now + 750L;
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(
                    SettingsProvider.CONTENT_URI,
                    new String[]{SettingsProvider.COLUMN_LYRICS_OFFSET_MS},
                    null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int value = cursor.getInt(0);
                manualOffsetMs = Math.max(WidgetSettings.LYRICS_OFFSET_MIN_MS,
                        Math.min(WidgetSettings.LYRICS_OFFSET_MAX_MS, value));
            }
        } catch (Throwable ignored) {
            // The standalone widget app/provider may be absent. Keep the last safe value.
        } finally {
            if (cursor != null) cursor.close();
        }
        return manualOffsetMs;
    }

    private long emitCurrentLine(long positionMs, long durationMs, boolean playing, boolean force) {
        List<LyricLine> lines = lyricLines;
        if (lines.isEmpty()) return playing ? 220L : 700L;
        long effectivePosition = positionMs + lyricsOffsetMs + manualLyricsOffsetMs() + 100L;
        int low = 0;
        int high = lines.size() - 1;
        int index = -1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (lines.get(middle).timeMs <= effectivePosition) {
                index = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        String previous = index > 0 ? lines.get(index - 1).text : "";
        LyricLine currentLine = index >= 0 ? lines.get(index) : null;
        String current = currentLine == null ? "♪" : currentLine.text;
        String next = index + 1 < lines.size() ? lines.get(index + 1).text : "";
        String status = playing ? "играет" : "пауза";
        if (lyricProvider.length() != 0) status += " · " + lyricProvider;

        String previousContext = contextBefore(lines, index, CONTEXT_LINE_LIMIT);
        String nextContext = contextAfter(lines, index, CONTEXT_LINE_LIMIT);
        KaraokeFrame frame = KaraokeFrame.at(currentLine, effectivePosition);
        sendSnapshot(previous, current, next, previousContext, nextContext,
                status, lyricProvider, playing, positionMs, durationMs, frame.highlightEnd,
                frame.activeStart, frame.activeEnd,
                currentLine != null && !currentLine.tokens.isEmpty(), force);

        if (!playing) return 700L;
        long nextBoundary = frame.nextBoundaryMs;
        if (index + 1 < lines.size()) {
            long nextLineTime = lines.get(index + 1).timeMs;
            if (nextLineTime > effectivePosition) nextBoundary = Math.min(nextBoundary, nextLineTime);
        }
        if (nextBoundary == Long.MAX_VALUE) return 220L;
        long untilBoundary = nextBoundary - effectivePosition;
        return Math.max(35L, Math.min(220L, untilBoundary));
    }

    private static String contextBefore(List<LyricLine> lines, int index, int limit) {
        List<String> context = new ArrayList<String>();
        for (int i = Math.min(index - 1, lines.size() - 1);
             i >= 0 && context.size() < limit; i--) {
            String text = lines.get(i).text == null ? "" : lines.get(i).text.trim();
            if (text.length() != 0) context.add(0, text);
        }
        return joinContext(context);
    }

    private static String contextAfter(List<LyricLine> lines, int index, int limit) {
        List<String> context = new ArrayList<String>();
        for (int i = Math.max(0, index + 1);
             i < lines.size() && context.size() < limit; i++) {
            String text = lines.get(i).text == null ? "" : lines.get(i).text.trim();
            if (text.length() != 0) context.add(text);
        }
        return joinContext(context);
    }

    private static String joinContext(List<String> lines) {
        StringBuilder joined = new StringBuilder();
        for (String line : lines) {
            if (joined.length() != 0) joined.append('\n');
            joined.append(line);
        }
        return joined.toString();
    }

    // Periodic snapshot for tracks without synced lyrics: keeps the progress bar
    // and status fresh roughly once per second while text stays unchanged.
    private void emitHeartbeat(long positionMs, long durationMs, boolean playing) {
        String status = playing ? "играет" : "пауза";
        if (lyricProvider.length() != 0) status += " · " + lyricProvider;
        sendSnapshot(currentPrevious, currentLineText, currentNextText,
                currentPreviousContext, currentNextContext, status, lyricProvider, playing,
                positionMs, durationMs, -1, -1, -1, false, false);
    }

    private void sendIdle(String status) {
        sendSnapshot("", "Музыка не играет", "", status, "", false, 0L, 0L, false);
    }

    private void sendSnapshot(
            String previous,
            String current,
            String next,
            String status,
            String provider,
            boolean playing,
            long position,
            long duration,
            boolean force
    ) {
        sendSnapshot(previous, current, next, status, provider, playing, position, duration,
                -1, -1, -1, false, force);
    }

    private void sendSnapshot(
            String previous,
            String current,
            String next,
            String status,
            String provider,
            boolean playing,
            long position,
            long duration,
            int highlightEnd,
            int activeStart,
            int activeEnd,
            boolean karaoke,
            boolean force
    ) {
        sendSnapshot(previous, current, next, previous, next, status, provider, playing,
                position, duration, highlightEnd, activeStart, activeEnd, karaoke, force);
    }

    private void sendSnapshot(
            String previous,
            String current,
            String next,
            String previousContext,
            String nextContext,
            String status,
            String provider,
            boolean playing,
            long position,
            long duration,
            int highlightEnd,
            int activeStart,
            int activeEnd,
            boolean karaoke,
            boolean force
    ) {
        // Position must not be fully deduplicated: the widget progress bar is driven
        // by these snapshots, so the payload carries a one-second quantized position
        // to broadcast roughly once per second while everything else stays unchanged.
        String payload = currentTrackId + '\u0001' + currentTitle + '\u0001' + currentArtist + '\u0001' + currentArtwork + '\u0001' +
                previous + '\u0001' + current + '\u0001' + next + '\u0001' + previousContext + '\u0001' +
                nextContext + '\u0001' + status + '\u0001' + provider + '\u0001' + playing +
                '\u0001' + highlightEnd + '\u0001' + activeStart + '\u0001' + activeEnd +
                '\u0001' + karaoke + '\u0001' + (position / 1000L);
        if (!force && payload.equals(lastPayload)) return;
        lastPayload = payload;
        currentPrevious = previous;
        currentPreviousContext = previousContext;
        currentLineText = current;
        currentNextText = next;
        currentNextContext = nextContext;
        try {
            Intent intent = new Intent(Constants.ACTION_UPDATE);
            intent.setComponent(new ComponentName(
                    Constants.MODULE_PACKAGE,
                    Constants.MODULE_PACKAGE + ".LyricsWidgetProvider"
            ));
            intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            intent.putExtra(Constants.EXTRA_TRACK_ID, currentTrackId);
            intent.putExtra(Constants.EXTRA_TITLE, currentTitle);
            intent.putExtra(Constants.EXTRA_ARTIST, currentArtist);
            intent.putExtra(Constants.EXTRA_ARTWORK, currentArtwork);
            intent.putExtra(Constants.EXTRA_PREVIOUS, previous);
            intent.putExtra(Constants.EXTRA_PREVIOUS_CONTEXT, previousContext);
            intent.putExtra(Constants.EXTRA_CURRENT, current);
            intent.putExtra(Constants.EXTRA_NEXT, next);
            intent.putExtra(Constants.EXTRA_NEXT_CONTEXT, nextContext);
            intent.putExtra(Constants.EXTRA_STATUS, status);
            intent.putExtra(Constants.EXTRA_PROVIDER, provider);
            intent.putExtra(Constants.EXTRA_PLAYING, playing);
            intent.putExtra(Constants.EXTRA_POSITION, position);
            intent.putExtra(Constants.EXTRA_DURATION, duration);
            intent.putExtra(Constants.EXTRA_HIGHLIGHT_END, highlightEnd);
            intent.putExtra(Constants.EXTRA_ACTIVE_START, activeStart);
            intent.putExtra(Constants.EXTRA_ACTIVE_END, activeEnd);
            intent.putExtra(Constants.EXTRA_KARAOKE, karaoke);
            if (currentTrackId.equals(lyricsTrackId)) {
                intent.putExtra(Constants.EXTRA_RAW_LYRICS, currentRawLyrics);
                intent.putExtra(Constants.EXTRA_LYRICS_JSON, currentLyricsJson);
            } else {
                intent.putExtra(Constants.EXTRA_RAW_LYRICS, "");
                intent.putExtra(Constants.EXTRA_LYRICS_JSON, "[]");
            }
            context.sendBroadcast(intent);
        } catch (Throwable error) {
            log("widget broadcast failed: " + error);
        }
    }

    private TrackInfo readTrackInfo(Object player, String fallbackId) {
        String title = "";
        String artist = "";
        String artwork = "";
        try {
            Object song = currentSongValue(player);
            if (song != null) {
                String id = string(read(song, "id", "getId"));
                if (id.length() == 0 || fallbackId.equals(id)) {
                    title = string(read(song, "title", "getTitle"));
                    Object artists = read(song, "artists", "getArtists");
                    artist = artistNames(artists);
                    artwork = firstString(song, "thumbnail", "getThumbnail", "thumbnailUrl", "getThumbnailUrl", "artwork", "getArtwork", "albumArt", "getAlbumArt", "cover", "getCover", "imageUrl", "getImageUrl");
                }
            }
        } catch (Throwable ignored) {}
        title = oneLine(title);
        artist = oneLine(artist);
        artwork = oneLine(artwork);
        return new TrackInfo(title, artist, artwork);
    }
    private Object currentSongValue(Object player) {
        try {
            Object flow = player == null ? null : getField(player, "currentSong");
            return flow == null ? null : call(flow, "getValue");
        } catch (Throwable ignored) {
            return null;
        }
    }
    private String currentSongTrackId(Object player) {
        Object song = currentSongValue(player);
        if (song == null) return "";
        return oneLine(string(read(song, "id", "getId")));
    }
    private boolean stateFlowBool(Object player, String name, boolean fallback) {
        try {
            Object flow = player == null ? null : getField(player, name);
            Object value = flow == null ? null : call(flow, "getValue");
            return bool(value, fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }
    private long stateFlowLong(Object player, String name, long fallback) {
        try {
            Object flow = player == null ? null : getField(player, name);
            Object value = flow == null ? null : call(flow, "getValue");
            return number(value, fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }
    private Long stateFlowLongBox(Object player, String name) {
        try {
            Object flow = player == null ? null : getField(player, name);
            Object value = flow == null ? null : call(flow, "getValue");
            if (value instanceof Number) return Long.valueOf(((Number) value).longValue());
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }
    private List<LyricToken> tokensFromWords(Object entry) {
        List<LyricToken> tokens = new ArrayList<LyricToken>();
        try {
            Object words = read(entry, "words", "getWords");
            if (!(words instanceof Iterable)) return tokens;
            StringBuilder sb = new StringBuilder();
            int charIndex = 0;
            List<Object> wordList = new ArrayList<Object>();
            for (Object w : (Iterable<?>) words) wordList.add(w);
            long lineStart = -1L;
            for (int i = 0; i < wordList.size(); i++) {
                Object w = wordList.get(i);
                String text = string(read(w, "text", "getText"));
                double start = doubleValue(read(w, "startTime", "getStartTime"), -1.0);
                double end = doubleValue(read(w, "endTime", "getEndTime"), -1.0);
                boolean trailing = bool(read(w, "hasTrailingSpace", "getHasTrailingSpace"), true);
                boolean bg = bool(read(w, "isBackground", "getIsBackground"), false);
                if (start < 0 || end < 0 || bg) continue;
                if (lineStart < 0) lineStart = (long) (start * 1000.0);
                long startMs = (long) (start * 1000.0);
                long endMs = (long) (end * 1000.0);
                String piece = text + (trailing ? " " : "");
                tokens.add(new LyricToken(text, startMs, endMs, charIndex, charIndex + text.length()));
                charIndex += piece.length();
                sb.append(piece);
            }
        } catch (Throwable ignored) {}
        return tokens;
    }
    private static double doubleValue(Object value, double fallback) {
        return value instanceof Number ? ((Number) value).doubleValue() : fallback;
    }
    
    
    
    
    
    
    
    
    

    private String firstString(Object object, String... names) {
        if (object == null || names == null) return "";
        for (int i = 0; i + 1 < names.length; i += 2) {
            String value = string(read(object, names[i], names[i + 1]));
            if (value.length() != 0) return value;
        }
        return "";
    }

    private String artistNames(Object value) {
        if (!(value instanceof Iterable)) return string(value);
        StringBuilder out = new StringBuilder();
        for (Object artist : (Iterable<?>) value) {
            String name = string(read(artist, "name", "getName"));
            if (name.length() == 0) name = string(artist);
            if (name.length() == 0) continue;
            if (out.length() != 0) out.append(", ");
            out.append(name);
            if (out.length() > 80) break;
        }
        return out.toString();
    }

    private String mediaItemId(Object mediaItem) {
        if (mediaItem == null) return "";
        Object value = read(mediaItem, "mediaId", "getMediaId");
        return oneLine(string(value));
    }

    private boolean isPlayerPlaying() {
        try {
            Object player = getField(service, "player");
            return stateFlowBool(player, "isPlaying", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Object getField(Object object, String fieldName) {
        if (object == null) return null;
        try {
            return XposedHelpers.getObjectField(object, fieldName);
        } catch (Throwable ignored) {
            return call(object, "get" + Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1));
        }
    }

    private Object read(Object object, String fieldName, String... methodNames) {
        if (object == null) return null;
        try {
            return XposedHelpers.getObjectField(object, fieldName);
        } catch (Throwable ignored) {}
        for (String methodName : methodNames) {
            Object value = call(object, methodName);
            if (value != null) return value;
        }
        return null;
    }

    private Object call(Object object, String methodName) {
        if (object == null) return null;
        try {
            return XposedHelpers.callMethod(object, methodName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long number(Object value, long fallback) {
        return value instanceof Number ? ((Number) value).longValue() : fallback;
    }

    private static boolean bool(Object value, boolean fallback) {
        return value instanceof Boolean ? ((Boolean) value).booleanValue() : fallback;
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String oneLine(String value) {
        return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static boolean validLyrics(String value) {
        return value != null && value.trim().length() != 0 && !"LYRICS_NOT_FOUND".equals(value.trim());
    }

    private static void log(String message) {
        XposedBridge.log("[MetroLyrics] " + message);
    }

    static final class KaraokeFrame {
        final int highlightEnd;
        final int activeStart;
        final int activeEnd;
        final long nextBoundaryMs;

        KaraokeFrame(int highlightEnd, int activeStart, int activeEnd, long nextBoundaryMs) {
            this.highlightEnd = highlightEnd;
            this.activeStart = activeStart;
            this.activeEnd = activeEnd;
            this.nextBoundaryMs = nextBoundaryMs;
        }

        static KaraokeFrame at(LyricLine line, long positionMs) {
            if (line == null || line.tokens.isEmpty()) {
                return new KaraokeFrame(-1, -1, -1, Long.MAX_VALUE);
            }
            int highlightEnd = -1;
            int activeStart = -1;
            int activeEnd = -1;
            long nextBoundary = Long.MAX_VALUE;
            for (LyricToken token : line.tokens) {
                if (token.startMs <= positionMs) {
                    if (token.hasTextRange()) highlightEnd = Math.max(highlightEnd, token.endChar);
                    if (positionMs < token.endMs && token.hasTextRange()) {
                        activeStart = token.startChar;
                        activeEnd = token.endChar;
                    }
                } else {
                    nextBoundary = Math.min(nextBoundary, token.startMs);
                }
                if (token.endMs > positionMs) nextBoundary = Math.min(nextBoundary, token.endMs);
            }
            return new KaraokeFrame(highlightEnd, activeStart, activeEnd, nextBoundary);
        }
    }

    private static final class TrackInfo {
        final String title;
        final String artist;
        final String artwork;
        TrackInfo(String title, String artist, String artwork) {
            this.title = title == null ? "" : title;
            this.artist = artist == null ? "" : artist;
            this.artwork = artwork == null ? "" : artwork;
        }
    }

    private static final class DbResult {
        final String lyrics;
        final String provider;
        final int offsetMs;
        final boolean offsetKnown;
        DbResult(String lyrics, String provider, int offsetMs, boolean offsetKnown) {
            this.lyrics = lyrics;
            this.provider = provider == null ? "" : provider;
            this.offsetMs = offsetMs;
            this.offsetKnown = offsetKnown;
        }
    }
}