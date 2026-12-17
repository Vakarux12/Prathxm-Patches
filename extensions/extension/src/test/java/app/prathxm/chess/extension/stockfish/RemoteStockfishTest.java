package app.prathxm.chess.extension.stockfish;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class RemoteStockfishTest {
    @Test
    public void parseEndpointHandlesCommonFormats() {
        RemoteStockfish.Endpoint ep1 = RemoteStockfish.parseEndpoint("100.66.239.72:9001");
        assertNotNull(ep1);
        assertEquals("100.66.239.72", ep1.host);
        assertEquals(9001, ep1.port);

        RemoteStockfish.Endpoint ep2 = RemoteStockfish.parseEndpoint("archbook");
        assertNotNull(ep2);
        assertEquals("archbook", ep2.host);
        assertEquals(RemoteStockfish.DEFAULT_PORT, ep2.port);

        RemoteStockfish.Endpoint ep3 = RemoteStockfish.parseEndpoint("tcp://my.host.local:12345/");
        assertNotNull(ep3);
        assertEquals("my.host.local", ep3.host);
        assertEquals(12345, ep3.port);

        RemoteStockfish.Endpoint ep4 = RemoteStockfish.parseEndpoint("[::1]:9999");
        assertNotNull(ep4);
        assertEquals("::1", ep4.host);
        assertEquals(9999, ep4.port);

        assertNull(RemoteStockfish.parseEndpoint(""));
        assertNull(RemoteStockfish.parseEndpoint("host:99999"));
        assertNull(RemoteStockfish.parseEndpoint("host:abc"));
    }

    @Test
    public void testConnectionSucceedsWithAuthAndRejectsWrongToken() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Thread t = new Thread(() -> {
                for (int i = 0; i < 2; i++) {
                    try (Socket client = server.accept()) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream()));
                        PrintWriter out = new PrintWriter(new OutputStreamWriter(client.getOutputStream()), true);
                        String first = in.readLine();
                        if (!"AUTH secret123".equals(first)) {
                            out.println("AUTHERR");
                            continue;
                        }
                        out.println("AUTHOK");
                        String uci = in.readLine();
                        if ("uci".equals(uci)) {
                            out.println("id name Stockfish 19 Mock");
                            out.println("uciok");
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
            t.start();

            RemoteStockfish.TestResult ok = RemoteStockfish.testConnection("127.0.0.1:" + port, "secret123");
            assertTrue("Expected ok, got error: " + ok.error, ok.ok);
            assertEquals("Stockfish 19 Mock", ok.engineName);

            RemoteStockfish.TestResult bad = RemoteStockfish.testConnection("127.0.0.1:" + port, "wrong");
            assertFalse(bad.ok);
            t.join(3000);
        }
    }
}
