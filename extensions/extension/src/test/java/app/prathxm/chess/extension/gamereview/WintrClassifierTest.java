package app.prathxm.chess.extension.gamereview;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class WintrClassifierTest {

    @Test
    public void forcedMoveDetectedWhenSingleLegalMove() {
        // White king on h1 in check from black rook on h8, pawns blocking g2/g1? Use simple check:
        // White Kh1, pawn h2; Black Ra1+, Ke8 -> only legal move is Kg1? Wait: h1-g1 is attacked by Ra1!
        // Use White Ka1, pawn b2; Black Rb8, Rc1+ -> Ka1 can only go to a2!
        String fen = "4k3/8/8/8/8/8/1P6/K1r5 w - - 0 1";
        String cls = WintrClassifier.classifyMove(
            fen, "a1a2", "a1a2",
            -5.0f, 0, false, 0f, -5.0f, 0,
            false, -1.0
        );
        assertEquals(WintrClassifier.FORCED, cls);
    }

    @Test
    public void bookMoveClassifiedAsBook() {
        String start = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
        String cls = WintrClassifier.classifyMove(
            start, "e2e4", "e2e4",
            0.2f, 0, true, 0.2f, 0.2f, 0,
            true, -1.0
        );
        assertEquals(WintrClassifier.BOOK, cls);
    }

    @Test
    public void brilliantSacrificeClassifiedAsBrilliant() {
        // Classic Greek Gift setup: White Bd3 sacrifices on h7 (Bxh7+) leaving bishop hanging to Kxh7.
        String fen = "r1bq1rk1/ppp2ppp/2n1pn2/3p4/3P4/2PBPN2/PP3PPP/RNBQK2R w KQ - 0 8";
        // After Bxh7+ (d3h7), bishop on h7 (value 3) took a pawn (value 1) -> net SEE for Black Kxh7 is 3 - 1 = 2!
        // Eval is +2.5 for White; 2nd-best move is +0.2 (not already crushing).
        String cls = WintrClassifier.classifyMove(
            fen, "d3h7", "d3h7",
            2.5f, 0, true, 0.2f, 2.5f, 0,
            false, -1.0
        );
        assertEquals(WintrClassifier.BRILLIANT, cls);
    }

    @Test
    public void onlyMoveClassifiedAsGreat() {
        // Equal position where top move holds +0.2, 2nd-best move drops to -2.0 (>8.5% WPL gap), not a sacrifice/free capture.
        String fen = "r1bqkbnr/pppp1ppp/2n5/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R w KQkq - 2 3";
        String cls = WintrClassifier.classifyMove(
            fen, "f1b5", "f1b5",
            0.2f, 0, true, -2.0f, 0.2f, 0,
            false, -1.0
        );
        assertEquals(WintrClassifier.GREAT, cls);
    }

    @Test
    public void missClassifiedAfterOpponentBlunder() {
        // Opponent just lost 25% win probability; mover fails to punish and loses ~25% win probability back.
        String fen = "r1bqkbnr/pppp1ppp/2n5/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R w KQkq - 2 3";
        // +3.0 -> +0.0 is ~25% WPL for White.
        String cls = WintrClassifier.classifyMove(
            fen, "a2a3", "f1b5",
            3.0f, 0, true, 0.0f, 0.0f, 0,
            false, 0.25
        );
        assertEquals(WintrClassifier.MISS, cls);
    }

    @Test
    public void wplThresholdsClassifyInaccuracyMistakeBlunder() {
        String fen = "r1bqkbnr/pppp1ppp/2n5/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R w KQkq - 2 3";
        // 0.0 -> -0.9 is ~8% WPL -> inaccuracy (0.07..0.10)
        assertEquals(WintrClassifier.INACCURACY, WintrClassifier.classifyMove(
            fen, "a2a3", "f1b5", 0.0f, 0, true, 0.0f, -0.9f, 0, false, -1.0));
        // 0.0 -> -1.6 is ~14% WPL -> mistake (0.10..0.20)
        assertEquals(WintrClassifier.MISTAKE, WintrClassifier.classifyMove(
            fen, "a2a3", "f1b5", 0.0f, 0, true, 0.0f, -1.6f, 0, false, -1.0));
        // 0.0 -> -3.5 is ~29% WPL -> blunder (>=0.20)
        assertEquals(WintrClassifier.BLUNDER, WintrClassifier.classifyMove(
            fen, "a2a3", "f1b5", 0.0f, 0, true, 0.0f, -3.5f, 0, false, -1.0));
    }

    @Test
    public void accuracyIsHighForGoodMovesAndDropsForBlunders() {
        double perfect = WintrClassifier.moveAccuracy(0.2f, 0, 0.2f, 0, true);
        double blunder = WintrClassifier.moveAccuracy(0.2f, 0, -4.0f, 0, true);
        assertTrue("Expected near-100 accuracy, got " + perfect, perfect >= 99.0);
        assertTrue("Expected low accuracy on blunder, got " + blunder, blunder < 35.0);
    }
}
