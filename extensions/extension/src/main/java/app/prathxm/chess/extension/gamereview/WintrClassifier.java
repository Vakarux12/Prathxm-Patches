package app.prathxm.chess.extension.gamereview;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Chess.com-style move classification and Expected Points accuracy ported from
 * WintrCat/wintrchess and WintrCat/wintrchess-lib (GPL-3.0).
 *
 * Classifies moves into: forced, book, brilliant, greatFind, best, excellent, good,
 * inaccuracy, mistake, miss, blunder — using MultiPV-2 engine evaluations, Static Exchange
 * Evaluation (SEE) for sacrifice / hanging / trapped-piece detection, danger levels, and
 * Win% / Expected Points loss thresholds.
 */
final class WintrClassifier {
    static final String BOOK = "book";
    static final String BRILLIANT = "brilliant";
    static final String GREAT = "greatFind";
    static final String BEST = "best";
    static final String EXCELLENT = "excellent";
    static final String GOOD = "good";
    static final String INACCURACY = "inaccuracy";
    static final String MISTAKE = "mistake";
    static final String BLUNDER = "blunder";
    static final String FORCED = "forced";
    static final String MISS = "miss";

    /** WintrChess win% gradient (Lichess formula) and Expected Points gradient. */
    private static final double WP_GRADIENT = 0.00368208;
    private static final double EP_GRADIENT = 0.0035;

    /** Threshold above which a position is considered already crushing (~+7.0 pawns). */
    private static final double WINNING_WP = 1.0 / (1.0 + Math.exp(-WP_GRADIENT * 700.0));

    /** WintrChess WPL thresholds (wintrchess-lib wpl-classify.ts). */
    private static final double WPL_BEST = 0.01;
    private static final double WPL_EXCELLENT = 0.035;
    private static final double WPL_GOOD = 0.07;
    private static final double WPL_INACCURACY = 0.10;
    private static final double WPL_MISTAKE = 0.20;
    private static final double WPL_CRITICAL_GAP = 0.085;

    private static final int[][] KNIGHT = {{1, 2}, {2, 1}, {2, -1}, {1, -2}, {-1, -2}, {-2, -1}, {-2, 1}, {-1, 2}};
    private static final int[][] KING = {{1, 0}, {1, 1}, {0, 1}, {-1, 1}, {-1, 0}, {-1, -1}, {0, -1}, {1, -1}};
    private static final int[][] ROOK = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] BISHOP = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    private WintrClassifier() {}

    /** White-POV winning probability in [0, 1] (wintrchess-lib getWinPercent). */
    static double winPercent(float scorePawns, int mate, boolean povWhite) {
        int m = LichessMath.mate(scorePawns, mate);
        double whiteWp = m != 0
            ? (m > 0 ? 1.0 : 0.0)
            : 1.0 / (1.0 + Math.exp(-WP_GRADIENT * (scorePawns * 100.0)));
        return povWhite ? whiteWp : (1.0 - whiteWp);
    }

    /** Win% loss in [0, 1] from the mover's perspective. */
    static double winPercentLoss(float beforeScore, int beforeMate, float afterScore, int afterMate, boolean moverWhite) {
        return Math.max(0.0, winPercent(beforeScore, beforeMate, moverWhite) - winPercent(afterScore, afterMate, moverWhite));
    }

    /** Expected points in [0, 1] from white's POV (wintrchess expectedPoints.ts). */
    private static double expectedPointsWhite(float scorePawns, int mate) {
        int m = LichessMath.mate(scorePawns, mate);
        if (m != 0) return m > 0 ? 1.0 : 0.0;
        return 1.0 / (1.0 + Math.exp(-EP_GRADIENT * (scorePawns * 100.0)));
    }

    /** WintrChess per-move accuracy in [0, 100] (wintrchess accuracy.ts). */
    static double moveAccuracy(float beforeScore, int beforeMate, float afterScore, int afterMate, boolean moverWhite) {
        double epBefore = expectedPointsWhite(beforeScore, beforeMate);
        double epAfter = expectedPointsWhite(afterScore, afterMate);
        double epLoss = Math.max(0.0, (epBefore - epAfter) * (moverWhite ? 1.0 : -1.0));
        double raw = 103.16 * Math.exp(-4.0 * epLoss) - 3.17;
        return Math.max(0.0, Math.min(100.0, raw));
    }

    static float meanAccuracy(List<Double> moveAccuracies) {
        if (moveAccuracies.isEmpty()) return 100f;
        double sum = 0;
        for (double v : moveAccuracies) sum += v;
        return (float) Math.max(0.0, Math.min(100.0, Math.round((sum / moveAccuracies.size()) * 10.0) / 10.0));
    }

    /**
     * Classifies a single move using WintrChess rules.
     *
     * @param prevFen        FEN before the move
     * @param uciMove        played move in UCI ("e2e4", "e7e8q")
     * @param topMove        engine's best move in UCI before the move (may be null)
     * @param beforeScore    white-POV pawns before the move (line 1)
     * @param beforeMate     white-POV mate before the move (0 if none)
     * @param hasSecondLine  true if MultiPV returned a 2nd legal move in the before position
     * @param secondScore    white-POV pawns for line 2 (if hasSecondLine)
     * @param afterScore     white-POV pawns after the move
     * @param afterMate      white-POV mate after the move (0 if none)
     * @param inOpeningBook  true if within known opening book plies
     * @param prevOppWpl     opponent's WPL on the immediately preceding ply, or -1 if none
     */
    static String classifyMove(String prevFen, String uciMove, String topMove,
                               float beforeScore, int beforeMate,
                               boolean hasSecondLine, float secondScore,
                               float afterScore, int afterMate,
                               boolean inOpeningBook, double prevOppWpl) {
        Pos prevPos = Pos.parse(prevFen);
        boolean moverWhite = prevPos != null ? prevPos.whiteToMove : (prevFen == null || !prevFen.contains(" b "));
        Move move = prevPos != null ? prevPos.findMove(uciMove) : null;
        Pos currPos = (prevPos != null && move != null) ? prevPos.withMove(move) : null;

        // 1. Forced: only one legal move available.
        if (prevPos != null && prevPos.legalMoves().size() == 1) {
            return FORCED;
        }

        // 2. Book / opening theory.
        if (inOpeningBook) {
            return BOOK;
        }

        double wpl = winPercentLoss(beforeScore, beforeMate, afterScore, afterMate, moverWhite);

        // 3. Miss: opponent blundered/made an inaccuracy and mover failed to capitalize (70%-140% WPL),
        // or mover threw away a forced mate.
        if (LichessMath.lostMate(beforeScore, beforeMate, afterScore, afterMate, moverWhite)) {
            return MISS;
        }
        if (prevOppWpl >= WPL_INACCURACY && wpl >= prevOppWpl * 0.7 && wpl < prevOppWpl * 1.4) {
            return MISS;
        }

        // 4. Base WPL / mate classification.
        boolean topMovePlayed = topMove != null && uciMove != null && topMove.equalsIgnoreCase(uciMove);
        boolean deliveredMate = currPos != null && currPos.isCheckmate();
        String base;
        if (topMovePlayed || deliveredMate) {
            base = BEST;
        } else {
            base = pointLossClassify(beforeScore, beforeMate, afterScore, afterMate, wpl, moverWhite);
        }

        // 5. Upgrade Best moves to Brilliant or Great (critical) when eligible.
        if (BEST.equals(base) && prevPos != null && currPos != null && move != null) {
            if (isMoveBrilliant(prevPos, currPos, move, beforeScore, beforeMate,
                    hasSecondLine, secondScore, afterScore, afterMate, moverWhite)) {
                return BRILLIANT;
            }
            if (topMovePlayed && isMoveCritical(prevPos, move, beforeScore, beforeMate,
                    hasSecondLine, secondScore, afterScore, afterMate, moverWhite)) {
                return GREAT;
            }
        }

        return base;
    }

    /** Exact WintrChess mate-to-mate, mate-to-cp, cp-to-mate, and WPL classification. */
    private static String pointLossClassify(float beforeScore, int beforeMate,
                                            float afterScore, int afterMate,
                                            double wpl, boolean moverWhite) {
        int mBefore = LichessMath.mate(beforeScore, beforeMate);
        int mAfter = LichessMath.mate(afterScore, afterMate);
        int sign = moverWhite ? 1 : -1;
        int povBeforeMate = mBefore * sign;
        int povAfterMate = mAfter * sign;
        double povAfterCp = afterScore * 100.0 * sign;

        if (mBefore != 0 && mAfter != 0) {
            if (povBeforeMate > 0 && povAfterMate < 0) {
                return povAfterMate < -3 ? MISTAKE : BLUNDER;
            }
            if (povBeforeMate > 0 && povAfterMate > 0) {
                return Math.abs(povAfterMate) >= Math.abs(povBeforeMate) ? EXCELLENT : BEST;
            }
            int mateLoss = povAfterMate - povBeforeMate;
            if (mateLoss < 0 || (mateLoss == 0 && povAfterMate < 0)) return BEST;
            if (mateLoss < 2) return EXCELLENT;
            if (mateLoss < 7) return GOOD;
            return INACCURACY;
        }

        if (mBefore != 0 && mAfter == 0) {
            if (povBeforeMate > 0) {
                if (povAfterCp >= 800) return EXCELLENT;
                if (povAfterCp >= 400) return GOOD;
                if (povAfterCp >= 200) return INACCURACY;
                if (povAfterCp >= 0) return MISTAKE;
                return BLUNDER;
            }
            // Escaped getting mated!
            return BEST;
        }

        if (mBefore == 0 && mAfter != 0) {
            if (povAfterMate > 0) return BEST;
            if (povAfterMate >= -2) return BLUNDER;
            if (povAfterMate >= -5) return MISTAKE;
            return INACCURACY;
        }

        if (wpl < WPL_BEST) return BEST;
        if (wpl < WPL_EXCELLENT) return EXCELLENT;
        if (wpl < WPL_GOOD) return GOOD;
        if (wpl < WPL_INACCURACY) return INACCURACY;
        if (wpl < WPL_MISTAKE) return MISTAKE;
        return BLUNDER;
    }

    /**
     * Whether the move was important enough to qualify for Brilliant or Great:
     * not escaping check, not a queen promotion, and not already completely winning without it.
     */
    private static boolean isMoveImportant(Pos prevPos, Move move,
                                           float beforeScore, int beforeMate,
                                           boolean hasSecondLine, float secondScore,
                                           float afterScore, int afterMate,
                                           boolean moverWhite) {
        if (prevPos.inCheck(moverWhite)) return false;
        if (move.promo == 'q') return false;

        // If 2nd-best move is already crushing (>= +7.0), finding the top move wasn't necessary.
        if (hasSecondLine) {
            double secondWp = winPercent(secondScore, 0, moverWhite);
            if (secondWp >= WINNING_WP) return false;
        } else {
            // Without MultiPV 2, avoid awarding Brilliant when already crushing before the move.
            double beforeWp = winPercent(beforeScore, beforeMate, moverWhite);
            if (beforeWp >= WINNING_WP) return false;
        }

        // If after-move is non-mate and already super winning AND before wasn't a jump, skip.
        int mAfter = LichessMath.mate(afterScore, afterMate) * (moverWhite ? 1 : -1);
        if (mAfter <= 0 && winPercent(afterScore, afterMate, moverWhite) >= WINNING_WP) {
            double beforeWp = winPercent(beforeScore, beforeMate, moverWhite);
            if (beforeWp >= WINNING_WP) return false;
        }
        return true;
    }

    /** Port of wintrchess-lib critical-move.ts (Great Move). */
    private static boolean isMoveCritical(Pos prevPos, Move move,
                                          float beforeScore, int beforeMate,
                                          boolean hasSecondLine, float secondScore,
                                          float afterScore, int afterMate,
                                          boolean moverWhite) {
        if (!hasSecondLine) return false;
        if (!isMoveImportant(prevPos, move, beforeScore, beforeMate, true, secondScore, afterScore, afterMate, moverWhite)) {
            return false;
        }
        // Capturing an already-hanging (free) piece is not a Great Move.
        if (move.captured != ' ' && isHanging(prevPos, move.to, null)) {
            return false;
        }
        double secondWpl = winPercentLoss(beforeScore, beforeMate, secondScore, 0, moverWhite);
        return secondWpl >= WPL_CRITICAL_GAP;
    }

    /** Port of wintrchess-lib brilliant-move.ts (Brilliant Move). */
    private static boolean isMoveBrilliant(Pos prevPos, Pos currPos, Move move,
                                           float beforeScore, int beforeMate,
                                           boolean hasSecondLine, float secondScore,
                                           float afterScore, int afterMate,
                                           boolean moverWhite) {
        if (!isMoveImportant(prevPos, move, beforeScore, beforeMate, hasSecondLine, secondScore, afterScore, afterMate, moverWhite)) {
            return false;
        }

        // Brilliants cannot leave the mover in a losing position.
        int sign = moverWhite ? 1 : -1;
        int mAfter = LichessMath.mate(afterScore, afterMate) * sign;
        if (mAfter < 0 || (mAfter == 0 && afterScore * sign < 0f)) {
            return false;
        }

        // Must leave mover's piece(s) hanging for >= 2 pawns of material.
        List<HangingPiece> hanging = getHangingPieces(currPos, moverWhite, 2, move);
        if (hanging.isEmpty()) return false;

        // Moving a piece to safety (reducing hanging material, e.g. escaping a fork) is not brilliant.
        List<HangingPiece> prevHanging = getHangingPieces(prevPos, moverWhite, 2, null);
        int currHangSum = 0, prevHangSum = 0;
        for (HangingPiece hp : hanging) currHangSum += hp.exchange.eval;
        for (HangingPiece hp : prevHanging) prevHangSum += hp.exchange.eval;
        if (currHangSum < prevHangSum) return false;

        // Danger levels: if every capture of every hanging piece allows mate in 1 or leaves
        // the capturer hanging for >= (eval - 1) material, it's not a real sacrifice.
        boolean allDangerLevels = true;
        for (HangingPiece sacked : hanging) {
            boolean sackedAllDanger = !sacked.exchange.initialAttackers.isEmpty();
            for (Move attack : sacked.exchange.initialAttackers) {
                Pos afterCap = currPos.withMove(attack);
                boolean allowsMate = false;
                for (Move reply : afterCap.legalMoves()) {
                    if (afterCap.withMove(reply).isCheckmate()) {
                        allowsMate = true;
                        break;
                    }
                }
                if (allowsMate) continue;
                int minLoss = Math.max(2, sacked.exchange.eval - 1);
                List<HangingPiece> oppHanging = getHangingPieces(afterCap, !moverWhite, minLoss, null);
                if (oppHanging.isEmpty()) {
                    sackedAllDanger = false;
                    break;
                }
            }
            if (!sackedAllDanger) {
                allDangerLevels = false;
                break;
            }
        }
        if (allDangerLevels) return false;

        // Desperado check: moved piece was already trapped before the move.
        if (isPieceTrapped(prevPos, move.from, true, null)) return false;

        // If all hanging pieces are trapped anyway, not brilliant.
        boolean allHangingTrapped = true;
        for (HangingPiece hp : hanging) {
            if (!isPieceTrapped(currPos, hp.square, false, move)) {
                allHangingTrapped = false;
                break;
            }
        }
        return !allHangingTrapped;
    }

    static String summary(String opening,
                          float whiteAccuracy, int whiteAcpl, int[] wT,
                          float blackAccuracy, int blackAcpl, int[] bT) {
        StringBuilder out = new StringBuilder();
        if (opening != null && !opening.isEmpty()) out.append(opening).append(". ");
        appendSide(out, "White", whiteAccuracy, whiteAcpl, wT);
        out.append(' ');
        appendSide(out, "Black", blackAccuracy, blackAcpl, bT);
        return out.toString();
    }

    private static void appendSide(StringBuilder out, String side, float accuracy, int acpl, int[] t) {
        out.append(side).append(": ").append(String.format(Locale.ROOT, "%.1f%%", accuracy))
            .append(" accuracy, ").append(acpl).append(" ACPL");
        // t order: 0=book, 1=brilliant, 2=great, 3=best, 4=excellent, 5=good, 6=inacc, 7=mistake, 8=blunder, 9=forced, 10=miss
        if (t[1] > 0) out.append(", ").append(t[1]).append(t[1] == 1 ? " brilliant" : " brilliants");
        if (t[2] > 0) out.append(", ").append(t[2]).append(t[2] == 1 ? " great" : " greats");
        out.append(", ").append(t[6]).append(t[6] == 1 ? " inaccuracy" : " inaccuracies")
            .append(", ").append(t[7]).append(t[7] == 1 ? " mistake" : " mistakes")
            .append(", ").append(t[8]).append(t[8] == 1 ? " blunder" : " blunders");
        if (t[10] > 0) out.append(", ").append(t[10]).append(t[10] == 1 ? " miss" : " misses");
        out.append('.');
    }

    // ---- Static Exchange Evaluation (SEE) & Trapped-Piece Detection ----

    private static int pieceValue(char piece) {
        switch (Character.toLowerCase(piece)) {
            case 'p': return 1;
            case 'n':
            case 'b': return 3;
            case 'r': return 5;
            case 'q': return 9;
            case 'k': return 1000;
            default: return 0;
        }
    }

    private static final class ExchangeResult {
        final int eval;
        final List<Move> initialAttackers;

        ExchangeResult(int eval, List<Move> initialAttackers) {
            this.eval = eval;
            this.initialAttackers = initialAttackers;
        }
    }

    private static final class HangingPiece {
        final int square;
        final ExchangeResult exchange;

        HangingPiece(int square, ExchangeResult exchange) {
            this.square = square;
            this.exchange = exchange;
        }
    }

    private static boolean isHanging(Pos pos, int square, Move justPlayed) {
        return evaluateExchange(pos, square, justPlayed).eval > 0;
    }

    private static List<HangingPiece> getHangingPieces(Pos pos, boolean ownerWhite, int minLoss, Move justPlayed) {
        List<HangingPiece> out = new ArrayList<>();
        for (int sq = 0; sq < 64; sq++) {
            char c = pos.board[sq];
            if (c == ' ' || Character.isUpperCase(c) != ownerWhite) continue;
            if (Character.toLowerCase(c) == 'k') continue;
            ExchangeResult ex = evaluateExchange(pos, sq, justPlayed);
            if (ex.eval >= minLoss) {
                out.add(new HangingPiece(sq, ex));
            }
        }
        return out;
    }

    /** Port of wintrchess-lib exchanges.ts evaluateExchange (recursive LVA SEE). */
    private static ExchangeResult evaluateExchange(Pos pos, int square, Move justPlayed) {
        char victim = pos.board[square];
        if (victim == ' ') return new ExchangeResult(0, new ArrayList<>());

        // Evaluate from the opponent of the piece standing on `square`.
        Pos sim = pos.copy();
        sim.whiteToMove = !Character.isUpperCase(victim);
        List<Move> initialAttackers = new ArrayList<>();
        Move existingCapture = (justPlayed != null && justPlayed.captured != ' ') ? justPlayed : null;
        int val = see(sim, square, existingCapture, 0, initialAttackers);
        return new ExchangeResult(val, initialAttackers);
    }

    private static int see(Pos sim, int square, Move prevMove, int depth, List<Move> initialOut) {
        if (depth > 16) return 0;
        char victim = sim.board[square];
        if (victim == ' ') return 0;

        List<Move> attackers = sim.attackerMoves(square);
        if (depth == 0) initialOut.addAll(attackers);
        if (attackers.isEmpty()) return 0;

        Move lva = attackers.get(0);
        int lvaVal = pieceValue(sim.board[lva.from]);
        for (int i = 1; i < attackers.size(); i++) {
            Move cand = attackers.get(i);
            int v = pieceValue(sim.board[cand.from]);
            if (v < lvaVal) {
                lva = cand;
                lvaVal = v;
            }
        }

        int victimVal = (prevMove != null && prevMove.promo != 0) ? 1 : pieceValue(victim);
        int prevCapturedVal = (depth == 0 && prevMove != null && prevMove.captured != ' ')
            ? pieceValue(prevMove.captured) : 0;

        Pos next = sim.withMove(lva);
        int value = victimVal - prevCapturedVal - see(next, lva.to, lva, depth + 1, initialOut);
        return depth == 0 ? value : Math.max(0, value);
    }

    /** Port of wintrchess-lib trapped-pieces.ts isPieceTrapped. */
    private static boolean isPieceTrapped(Pos pos, int square, boolean diffAttacks, Move justPlayed) {
        char piece = pos.board[square];
        if (piece == ' ' || Character.toLowerCase(piece) == 'k') return false;
        boolean ownerWhite = Character.isUpperCase(piece);

        Pos turnPos = pos.copy();
        turnPos.whiteToMove = ownerWhite;

        List<HangingPiece> currHanging = getHangingPieces(turnPos, ownerWhite, 2, null);
        boolean[] currSet = new boolean[64];
        for (HangingPiece hp : currHanging) currSet[hp.square] = true;
        if (!currSet[square]) return false;

        List<Move> escapes = turnPos.legalMovesFrom(square);
        for (Move esc : escapes) {
            Pos escaped = turnPos.withMove(esc);

            boolean allowsMate = false;
            for (Move reply : escaped.legalMoves()) {
                if (escaped.withMove(reply).isCheckmate()) {
                    allowsMate = true;
                    break;
                }
            }
            if (allowsMate) continue;

            List<HangingPiece> afterHanging = getHangingPieces(escaped, ownerWhite, 2, esc);
            boolean stillUnsafe;
            if (diffAttacks) {
                stillUnsafe = false;
                for (HangingPiece hp : afterHanging) {
                    if (!currSet[hp.square]) {
                        stillUnsafe = true;
                        break;
                    }
                }
            } else {
                stillUnsafe = !afterHanging.isEmpty();
            }
            if (!stillUnsafe) return false;
        }
        return true;
    }

    // ---- Lightweight legal Chess Position (a1 = 0 .. h8 = 63) ----

    static final class Move {
        final int from, to;
        final char promo;
        final char captured;

        Move(int from, int to, char promo, char captured) {
            this.from = from;
            this.to = to;
            this.promo = promo;
            this.captured = captured;
        }
    }

    static final class Pos {
        final char[] board = new char[64];
        boolean whiteToMove;
        String castling;
        int enPassant = -1;

        static Pos parse(String fen) {
            if (fen == null) return null;
            try {
                Pos p = new Pos();
                Arrays.fill(p.board, ' ');
                String[] fields = fen.trim().split(" +");
                String[] ranks = fields[0].split("/");
                if (ranks.length != 8) return null;
                for (int r = 0; r < 8; r++) {
                    int file = 0;
                    for (char c : ranks[7 - r].toCharArray()) {
                        if (Character.isDigit(c)) file += c - '0';
                        else if (file < 8) p.board[r * 8 + file++] = c;
                    }
                }
                p.whiteToMove = fields.length < 2 || fields[1].equals("w");
                p.castling = fields.length > 2 ? fields[2] : "-";
                p.enPassant = fields.length > 3 && !fields[3].equals("-") ? sq(fields[3]) : -1;
                return p;
            } catch (RuntimeException e) {
                return null;
            }
        }

        Pos copy() {
            Pos p = new Pos();
            System.arraycopy(board, 0, p.board, 0, 64);
            p.whiteToMove = whiteToMove;
            p.castling = castling;
            p.enPassant = enPassant;
            return p;
        }

        private static int sq(String name) {
            if (name == null || name.length() < 2) return -1;
            int f = name.charAt(0) - 'a', r = name.charAt(1) - '1';
            return (f >= 0 && f < 8 && r >= 0 && r < 8) ? r * 8 + f : -1;
        }

        private static boolean own(char piece, boolean white) {
            return piece != ' ' && Character.isUpperCase(piece) == white;
        }

        Move findMove(String uci) {
            if (uci == null || uci.length() < 4) return null;
            int from = sq(uci.substring(0, 2));
            int to = sq(uci.substring(2, 4));
            char promo = uci.length() >= 5 ? Character.toLowerCase(uci.charAt(4)) : 0;
            if (from < 0 || to < 0) return null;
            // Handle king-takes-rook castling notation if encountered.
            char p = board[from];
            if (Character.toLowerCase(p) == 'k' && own(board[to], whiteToMove)
                    && Character.toLowerCase(board[to]) == 'r' && from / 8 == to / 8) {
                to = (from / 8) * 8 + ((to % 8) > (from % 8) ? 6 : 2);
            }
            for (Move m : legalMovesFrom(from)) {
                if (m.to == to && (promo == 0 || m.promo == promo)) return m;
            }
            return null;
        }

        Pos withMove(Move m) {
            Pos next = copy();
            char piece = next.board[m.from];
            char type = Character.toLowerCase(piece);
            boolean white = Character.isUpperCase(piece);
            if (type == 'p' && m.to == next.enPassant) {
                next.board[m.to + (white ? -8 : 8)] = ' ';
            }
            if (type == 'k' && Math.abs(m.to % 8 - m.from % 8) == 2) {
                int rookFrom = m.to % 8 == 6 ? m.from + 3 : m.from - 4;
                int rookTo = m.to % 8 == 6 ? m.from + 1 : m.from - 1;
                next.board[rookTo] = next.board[rookFrom];
                next.board[rookFrom] = ' ';
            }
            next.board[m.to] = m.promo != 0
                ? (white ? Character.toUpperCase(m.promo) : Character.toLowerCase(m.promo))
                : piece;
            next.board[m.from] = ' ';
            next.enPassant = type == 'p' && Math.abs(m.to - m.from) == 16 ? (m.from + m.to) / 2 : -1;
            next.castling = stripCastling(stripCastling(next.castling, m.from), m.to);
            next.whiteToMove = !white;
            return next;
        }

        private static String stripCastling(String rights, int square) {
            if (rights == null || rights.equals("-")) return "-";
            String lost;
            switch (square) {
                case 4: lost = "KQ"; break;
                case 60: lost = "kq"; break;
                case 0: lost = "Q"; break;
                case 7: lost = "K"; break;
                case 56: lost = "q"; break;
                case 63: lost = "k"; break;
                default: return rights;
            }
            StringBuilder kept = new StringBuilder();
            for (char c : rights.toCharArray()) if (lost.indexOf(c) < 0 && c != '-') kept.append(c);
            return kept.length() == 0 ? "-" : kept.toString();
        }

        boolean isCheckmate() {
            return inCheck(whiteToMove) && legalMoves().isEmpty();
        }

        boolean inCheck(boolean white) {
            char king = white ? 'K' : 'k';
            for (int s = 0; s < 64; s++) if (board[s] == king) return attacked(s, !white);
            return false;
        }

        private boolean attacked(int square, boolean byWhite) {
            int file = square % 8, rank = square / 8;
            int pawnRank = rank + (byWhite ? -1 : 1);
            for (int df = -1; df <= 1; df += 2) {
                int f = file + df;
                if (f >= 0 && f < 8 && pawnRank >= 0 && pawnRank < 8
                        && board[pawnRank * 8 + f] == (byWhite ? 'P' : 'p')) return true;
            }
            if (hits(square, byWhite, KNIGHT, false, "n") || hits(square, byWhite, KING, false, "k")) return true;
            return hits(square, byWhite, BISHOP, true, "bq") || hits(square, byWhite, ROOK, true, "rq");
        }

        private boolean hits(int square, boolean byWhite, int[][] dirs, boolean slide, String types) {
            for (int[] d : dirs) {
                int f = square % 8, r = square / 8;
                while (true) {
                    f += d[0];
                    r += d[1];
                    if (f < 0 || f > 7 || r < 0 || r > 7) break;
                    char c = board[r * 8 + f];
                    if (c != ' ') {
                        if (own(c, byWhite) && types.indexOf(Character.toLowerCase(c)) >= 0) return true;
                        break;
                    }
                    if (!slide) break;
                }
            }
            return false;
        }

        /** All legal moves by side-to-move that capture the piece on `targetSq`. */
        List<Move> attackerMoves(int targetSq) {
            List<Move> out = new ArrayList<>();
            for (Move m : legalMoves()) {
                if (m.to == targetSq && m.captured != ' ') {
                    out.add(m);
                } else if (m.to == enPassant && enPassant >= 0 && Character.toLowerCase(board[m.from]) == 'p') {
                    int epVictim = enPassant + (whiteToMove ? -8 : 8);
                    if (epVictim == targetSq) out.add(m);
                }
            }
            return out;
        }

        List<Move> legalMoves() {
            List<Move> out = new ArrayList<>();
            for (int from = 0; from < 64; from++) {
                if (own(board[from], whiteToMove)) {
                    out.addAll(legalMovesFrom(from));
                }
            }
            return out;
        }

        List<Move> legalMovesFrom(int from) {
            List<Move> legal = new ArrayList<>();
            char piece = board[from];
            if (!own(piece, whiteToMove)) return legal;
            for (Move m : pseudoMovesFrom(from)) {
                Pos next = withMove(m);
                if (!next.inCheck(whiteToMove)) legal.add(m);
            }
            return legal;
        }

        private List<Move> pseudoMovesFrom(int from) {
            List<Move> moves = new ArrayList<>();
            char piece = board[from];
            boolean white = whiteToMove;
            int file = from % 8, rank = from / 8;
            switch (Character.toLowerCase(piece)) {
                case 'p': {
                    int dir = white ? 1 : -1;
                    int promoRank = white ? 7 : 0;
                    int one = from + 8 * dir;
                    if (one >= 0 && one < 64 && board[one] == ' ') {
                        addPawnMove(moves, from, one, ' ', one / 8 == promoRank);
                        int two = from + 16 * dir;
                        if ((white ? rank == 1 : rank == 6) && board[two] == ' ') {
                            moves.add(new Move(from, two, (char) 0, ' '));
                        }
                    }
                    for (int df = -1; df <= 1; df += 2) {
                        int f = file + df, r = rank + dir;
                        if (f < 0 || f > 7 || r < 0 || r > 7) continue;
                        int target = r * 8 + f;
                        if (board[target] != ' ' && !own(board[target], white)) {
                            addPawnMove(moves, from, target, board[target], r == promoRank);
                        } else if (target == enPassant) {
                            moves.add(new Move(from, target, (char) 0, white ? 'p' : 'P'));
                        }
                    }
                    break;
                }
                case 'n': addSteps(moves, from, white, KNIGHT, false); break;
                case 'b': addSteps(moves, from, white, BISHOP, true); break;
                case 'r': addSteps(moves, from, white, ROOK, true); break;
                case 'q': addSteps(moves, from, white, BISHOP, true); addSteps(moves, from, white, ROOK, true); break;
                case 'k':
                    addSteps(moves, from, white, KING, false);
                    addCastles(moves, from, white);
                    break;
                default: break;
            }
            return moves;
        }

        private static void addPawnMove(List<Move> moves, int from, int to, char cap, boolean promotes) {
            if (promotes) {
                moves.add(new Move(from, to, 'q', cap));
                moves.add(new Move(from, to, 'r', cap));
                moves.add(new Move(from, to, 'b', cap));
                moves.add(new Move(from, to, 'n', cap));
            } else {
                moves.add(new Move(from, to, (char) 0, cap));
            }
        }

        private void addSteps(List<Move> moves, int from, boolean white, int[][] dirs, boolean slide) {
            for (int[] d : dirs) {
                int f = from % 8, r = from / 8;
                while (true) {
                    f += d[0];
                    r += d[1];
                    if (f < 0 || f > 7 || r < 0 || r > 7) break;
                    int target = r * 8 + f;
                    if (own(board[target], white)) break;
                    moves.add(new Move(from, target, (char) 0, board[target]));
                    if (board[target] != ' ' || !slide) break;
                }
            }
        }

        private void addCastles(List<Move> moves, int from, boolean white) {
            if (from != (white ? 4 : 60) || inCheck(white) || castling == null) return;
            char king = white ? 'K' : 'k', queen = white ? 'Q' : 'q';
            if (castling.indexOf(king) >= 0 && board[from + 1] == ' ' && board[from + 2] == ' '
                    && !attacked(from + 1, !white) && !attacked(from + 2, !white)) {
                moves.add(new Move(from, from + 2, (char) 0, ' '));
            }
            if (castling.indexOf(queen) >= 0 && board[from - 1] == ' ' && board[from - 2] == ' '
                    && board[from - 3] == ' ' && !attacked(from - 1, !white) && !attacked(from - 2, !white)) {
                moves.add(new Move(from, from - 2, (char) 0, ' '));
            }
        }
    }
}
