/*
 * Copyright 2026 PrathxmOp
 * https://github.com/PrathxmOp/Prathxm-Patches
 *
 * Ported into Noam's chess.com patches (GPL-3.0).
 */

package app.prathxm.chess.extension.stockfish;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.prathxm.chess.extension.Utils;

/**
 * Stockfish as a child process spoken to over UCI. The binary ships as lib/arm64-v8a/libstockfish.so
 * so Android extracts it into the native library folder, the one place an app may run a program from.
 */
/**
 * Game Review (in the {@code gamereview} package) runs its own Engine instance rather than
 * sharing this one: the two features are independently toggleable, and a review's exclusive
 * use of the process for up to a minute would otherwise stall live analysis arrows.
 */
public final class Engine {
    /** Loading the network embedded in the binary takes a few seconds on slow phones. */
    private static final int READY_TIMEOUT_MS = 30_000;
    private static final int SEARCH_TIMEOUT_MS = 60_000;
    /** Mates are scored as +/-(99 - moves) pawns so they stay ordered. */
    public static final float MATE_SCORE = 99f;
    /** Results while a search deepens are published from this depth on, at most this often. */
    private static final int PROGRESS_MIN_DEPTH = 10;
    private static final long PROGRESS_INTERVAL_MS = 300;

    public interface Progress {
        void onProgress(Result partial);
    }

    public static final class Result {
        /** First move of each line, best first, in UCI ("e2e4"). */
        public final List<String> moves;
        /** The best line's score in pawns from White's side. */
        public final float score;
        /** Moves to mate from White's side (positive: White mates), or 0. */
        public final int mate;
        public final int depth;
        /** No legal moves: checkmate or stalemate. */
        public final boolean over;
        /** The best line's full principal variation, in UCI, starting with its first move. */
        public final List<String> pv;
        /** Every requested line's score in pawns from White's side, in line order. */
        public final float[] lineScores;

        Result(List<String> moves, float score, int mate, int depth, boolean over, List<String> pv, float[] lineScores) {
            this.moves = moves;
            this.score = score;
            this.mate = mate;
            this.depth = depth;
            this.over = over;
            this.pv = pv;
            this.lineScores = lineScores;
        }

        public boolean valid() {
            return !moves.isEmpty() || over;
        }
    }

    public enum Backend { AUTO, LOCAL, REMOTE }

    private static final ExecutorService CTRL_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MorpheStockfishCtrl");
        t.setDaemon(true);
        return t;
    });

    private final Object writeLock = new Object();
    private Process process;
    private Socket socket;
    private volatile PrintWriter stdin;
    private BufferedReader stdout;
    private volatile boolean ready;
    private volatile boolean usingRemote;
    private volatile boolean inSearch;
    private volatile int searchGen;
    private int multiPv = -1;
    private boolean limitStrength = false;
    private int uciElo = -1;
    /** Threads, and hash in MB; 0 sizes them for the phone (or server defaults when remote). */
    private final int threads, hash;
    private final Backend backend;

    /** Sized for the phone: half the cores and a hash from its memory. */
    public Engine() {
        this(0, 0, Backend.AUTO);
    }

    public Engine(int threads, int hashMb) {
        this(threads, hashMb, Backend.AUTO);
    }

    public Engine(int threads, int hashMb, Backend backend) {
        this.threads = threads;
        this.hash = hashMb;
        this.backend = backend == null ? Backend.AUTO : backend;
    }

    public boolean usingRemote() {
        return usingRemote;
    }

    public boolean start(Context context) {
        boolean wantRemote = backend == Backend.REMOTE
            || (backend == Backend.AUTO && RemoteStockfish.enabled());
        if (wantRemote) {
            if (startRemote()) return true;
            if (!RemoteStockfish.fallbackToLocal()) return false;
            Utils.log("Remote Stockfish unavailable; falling back to local Stockfish");
        }
        return startLocal(context);
    }

    private boolean startRemote() {
        RemoteStockfish.Endpoint ep = RemoteStockfish.endpoint();
        if (ep == null) {
            Utils.log("Remote Stockfish host is not configured");
            return false;
        }
        try {
            Socket s = new Socket();
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(ep.host, ep.port), RemoteStockfish.CONNECT_TIMEOUT_MS);
            s.setSoTimeout(READY_TIMEOUT_MS);
            socket = s;
            process = null;
            usingRemote = true;
            stdin = new PrintWriter(new OutputStreamWriter(s.getOutputStream()), true);
            stdout = new BufferedReader(new InputStreamReader(s.getInputStream()), 1 << 16);
            multiPv = -1;
            limitStrength = false;
            uciElo = -1;

            String token = RemoteStockfish.token();
            if (!token.isEmpty()) {
                send("AUTH " + token);
                String auth = stdout.readLine();
                if (auth == null || !"AUTHOK".equals(auth.trim())) {
                    Utils.log("Remote Stockfish auth failed: " + auth);
                    return failed();
                }
            }

            send("uci");
            if (!waitFor("uciok")) return failed();
            int remoteThreads = threads > 0 ? threads : (RemoteStockfish.threads() > 0 ? RemoteStockfish.threads() : 4);
            int remoteHash = hash > 0 ? hash : 256;
            send("setoption name Threads value " + remoteThreads);
            send("setoption name Hash value " + remoteHash);
            send("isready");
            if (!waitFor("readyok")) return failed();
            s.setSoTimeout(SEARCH_TIMEOUT_MS);
            ready = true;
            Utils.log("Connected to remote Stockfish at " + ep.host + ":" + ep.port);
            return true;
        } catch (IOException e) {
            Utils.logError("Remote Stockfish did not connect (" + ep.host + ":" + ep.port + ")", e);
            return failed();
        }
    }

    private boolean startLocal(Context context) {
        File binary = new File(context.getApplicationInfo().nativeLibraryDir, "libstockfish.so");
        if (!binary.canExecute()) {
            Utils.log("Stockfish is not in " + binary.getParent());
            return false;
        }
        try {
            ProcessBuilder builder = new ProcessBuilder(binary.getAbsolutePath());
            builder.redirectErrorStream(true);
            process = builder.start();
            socket = null;
            usingRemote = false;
            stdin = new PrintWriter(new OutputStreamWriter(process.getOutputStream()), true);
            stdout = new BufferedReader(new InputStreamReader(process.getInputStream()), 1 << 16);
            multiPv = -1;
            limitStrength = false;
            uciElo = -1;
            send("uci");
            if (!waitFor("uciok")) return failed();
            // Threads before Hash, as Stockfish asks. Half the cores by default, so the phone stays cool and smooth.
            int cores = Runtime.getRuntime().availableProcessors();
            send("setoption name Threads value " + (threads > 0 ? threads : Math.max(1, Math.min(4, cores / 2))));
            send("setoption name Hash value " + (hash > 0 ? hash : hashMb(context)));
            send("isready");
            if (!waitFor("readyok")) return failed();
            ready = true;
            return true;
        } catch (IOException e) {
            Utils.logError("Stockfish did not start", e);
            return failed();
        }
    }

    public boolean ready() {
        if (!ready) return false;
        if (usingRemote) {
            Socket s = socket;
            if (s == null || s.isClosed() || !s.isConnected()) {
                ready = false;
                return false;
            }
            return true;
        }
        if (process == null) return false;
        try {
            process.exitValue();
            ready = false;
            return false;
        } catch (IllegalThreadStateException running) {
            return true;
        }
    }

    public Result analyse(String fen, int depth, int lines, Progress progress) {
        return search("position fen " + fen, !fen.contains(" b "), depth, 0, lines, progress);
    }

    /**
     * Analyses one position of a game review, with the full move history so Stockfish sees
     * repetitions and the 50-move rule. Falls back to the bare FEN when the history is unknown
     * or does not apply ({@code history} null or empty).
     */
    public Result analyseGame(String startFen, List<String> history, String positionFen, int depth, long nodes,
                              int lines) {
        String position = history != null && !history.isEmpty()
            ? "position fen " + startFen + " moves " + String.join(" ", history)
            : "position fen " + positionFen;
        return search(position, !positionFen.contains(" b "), depth, nodes, lines, null);
    }

    /** Clears the transposition table between reviewed games. */
    public void newGame() {
        send("ucinewgame");
    }

    /** Configures UCI_LimitStrength and UCI_Elo on Stockfish when changed. */
    public void setStrength(boolean limit, int elo) {
        if (!ready()) return;
        int clamped = Math.max(1320, Math.min(3190, elo));
        if (limit != limitStrength) {
            send("setoption name UCI_LimitStrength value " + limit);
            limitStrength = limit;
        }
        if (limit && clamped != uciElo) {
            send("setoption name UCI_Elo value " + clamped);
            uciElo = clamped;
        }
    }

    /** Searches to the depth and until the node budget is spent, each only when above 0. */
    private Result search(String position, boolean whiteToMove, int depth, long nodes, int lines, Progress progress) {
        if (!ready()) return empty();
        try {
            while (stdout.ready()) {
                if (stdout.readLine() == null) break;
            }
            if (lines != multiPv) {
                send("setoption name MultiPV value " + lines);
                multiPv = lines;
            }
            send(position);
            searchGen++;
            inSearch = true;
            try {
                send("go" + (depth > 0 ? " depth " + depth : "") + (nodes > 0 ? " nodes " + nodes : ""));
                return readSearch(lines, whiteToMove, depth, progress);
            } finally {
                inSearch = false;
            }
        } catch (IOException e) {
            quit();
            return empty();
        }
    }

    private static boolean isMainThread() {
        try {
            return Looper.myLooper() == Looper.getMainLooper();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Ends the running search early; its best result so far is still returned. */
    public void stopSearch() {
        final int gen = searchGen;
        if (usingRemote && isMainThread()) {
            CTRL_EXECUTOR.execute(() -> {
                if (inSearch && searchGen == gen) send("stop");
            });
        } else {
            send("stop");
        }
    }

    public void quit() {
        boolean remote = usingRemote;
        ready = false;
        usingRemote = false;
        inSearch = false;
        final PrintWriter w = stdin;
        final Process p = process;
        final Socket s = socket;
        stdin = null;
        stdout = null;
        process = null;
        socket = null;
        Runnable closeAll = () -> {
            if (w != null) {
                synchronized (writeLock) {
                    try {
                        w.println("quit");
                    } catch (Throwable ignored) {
                        // Gone already.
                    }
                }
            }
            if (p != null) p.destroy();
            if (s != null) {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        };
        if (remote && isMainThread()) {
            CTRL_EXECUTOR.execute(closeAll);
        } else {
            closeAll.run();
        }
    }

    private Result readSearch(int lines, boolean whiteToMove, int targetDepth, Progress progress) throws IOException {
        String[] firstMoves = new String[lines];
        float[] scores = new float[lines];
        boolean[] exact = new boolean[lines];
        @SuppressWarnings("unchecked")
        List<String>[] pvs = new List[lines];
        int mate = 0, reached = 0, reported = 0;
        boolean over = false, stopSent = false;
        String bestmove = null;
        long deadline = System.currentTimeMillis() + SEARCH_TIMEOUT_MS, lastReport = 0;

        while (true) {
            if (System.currentTimeMillis() > deadline) {
                if (stopSent) {
                    quit();
                    break;
                }
                send("stop");
                stopSent = true;
                deadline = System.currentTimeMillis() + READY_TIMEOUT_MS;
            }
            String line;
            try {
                line = stdout.readLine();
            } catch (SocketTimeoutException timeout) {
                if (stopSent) {
                    quit();
                    break;
                }
                send("stop");
                stopSent = true;
                deadline = System.currentTimeMillis() + READY_TIMEOUT_MS;
                continue;
            }
            if (line == null) {
                ready = false;
                break;
            }
            if (line.startsWith("bestmove")) {
                String[] parts = line.split(" ");
                if (parts.length > 1 && !"(none)".equals(parts[1])) bestmove = parts[1];
                else over = true;
                break;
            }
            if (!line.startsWith("info ") || line.startsWith("info string") || !line.contains(" score ")) continue;

            String[] t = line.split(" ");
            int pv = 1, depth = 0, value = 0, pvStart = -1;
            boolean bound = false, isMate = false, scored = false;
            for (int i = 1; i < t.length; i++) {
                switch (t[i]) {
                    case "depth":
                        if (i + 1 < t.length) depth = number(t[++i]);
                        break;
                    case "multipv":
                        if (i + 1 < t.length) pv = number(t[++i]);
                        break;
                    case "score":
                        if (i + 2 < t.length) {
                            isMate = "mate".equals(t[i + 1]);
                            value = number(t[i + 2]);
                            scored = true;
                            i += 2;
                        }
                        break;
                    case "lowerbound":
                    case "upperbound":
                        bound = true;
                        break;
                    case "pv":
                        pvStart = i + 1;
                        i = t.length;
                        break;
                    default:
                        break;
                }
            }
            if (!scored || pv < 1 || pv > lines) continue;
            int index = pv - 1;
            // A fail-high or fail-low line only carries a bound.
            if (bound && exact[index]) continue;
            if (depth == 0 && pvStart < 0) over = true;

            float score;
            int whiteMate = 0;
            if (isMate) {
                whiteMate = whiteToMove ? value : -value;
                if (value == 0) score = whiteToMove ? -MATE_SCORE : MATE_SCORE;
                else score = whiteMate > 0 ? MATE_SCORE - whiteMate : -MATE_SCORE - whiteMate;
            } else {
                score = (whiteToMove ? value : -value) / 100f;
            }
            scores[index] = score;
            if (!bound) exact[index] = true;
            if (pvStart > 0 && pvStart < t.length) {
                firstMoves[index] = t[pvStart];
                if (!bound) {
                    List<String> fullLine = new ArrayList<>(t.length - pvStart);
                    for (int k = pvStart; k < t.length; k++) fullLine.add(t[k]);
                    pvs[index] = fullLine;
                }
            }
            if (index == 0) {
                reached = Math.max(reached, depth);
                mate = isMate && value != 0 ? whiteMate : 0;
            }

            if (progress != null && index == 0 && !bound && depth >= PROGRESS_MIN_DEPTH && depth > reported
                && depth < targetDepth && firstMoves[0] != null) {
                long now = System.currentTimeMillis();
                if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                    reported = depth;
                    lastReport = now;
                    progress.onProgress(result(firstMoves, scores, mate, depth, false, null, pvs));
                }
            }
        }
        return result(firstMoves, scores, mate, reached, over, bestmove, pvs);
    }

    private static Result result(String[] firstMoves, float[] scores, int mate, int depth, boolean over,
                                  String bestmove, List<String>[] pvs) {
        String[] moves = firstMoves.clone();
        if (bestmove != null) moves[0] = bestmove;
        List<String> list = new ArrayList<>();
        for (String move : moves) {
            if (move != null && !list.contains(move)) list.add(move);
        }
        boolean finished = over && list.isEmpty();
        List<String> pv = pvs.length > 0 && pvs[0] != null ? pvs[0]
            : list.isEmpty() ? new ArrayList<>() : new ArrayList<>(Collections.singletonList(list.get(0)));
        return new Result(list, scores[0], mate, depth, finished, pv, scores.clone());
    }

    private static Result empty() {
        return new Result(new ArrayList<>(), 0f, 0, 0, false, new ArrayList<>(), new float[0]);
    }

    /** The transposition table, sized from the phone's memory. */
    private static int hashMb(Context context) {
        long totalMb = 0;
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager != null) {
            ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
            manager.getMemoryInfo(info);
            totalMb = info.totalMem / (1024L * 1024L);
        }
        if (totalMb >= 7_000) return 256;
        if (totalMb >= 3_000) return 128;
        return 32;
    }

    private boolean failed() {
        quit();
        return false;
    }

    private void send(String command) {
        PrintWriter writer = stdin;
        if (writer == null) return;
        synchronized (writeLock) {
            try {
                writer.println(command);
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean waitFor(String token) throws IOException {
        long deadline = System.currentTimeMillis() + READY_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            String line = stdout.readLine();
            if (line == null) return false;
            if (line.startsWith(token)) return true;
        }
        return false;
    }

    private static int number(String text) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
