package dev.tracepanel.junit;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** The tests read the agent's console with its token, which an agent on another machine asks for. */
class AgentConsoleTest {
    /** The Authorization header each call came with ("none" without one), after asking with `token`. */
    private static List<String> authorizations(String token) throws IOException {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer console = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        console.createContext("/", exchange -> {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            seen.add(authorization == null ? "none" : authorization);
            byte[] body = "{\"traces\": [{\"id\": \"t1\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        console.start();
        try {
            String url = "http://127.0.0.1:" + console.getAddress().getPort() + "/";

            assertEquals(true, AgentConsole.answers(url, token));
            assertEquals(Map.of("t1", Map.of("id", "t1")), new AgentConsole(url, token).stored(List.of("t1")));
            return seen;
        } finally {
            console.stop(0);
        }
    }

    @Test
    void with_the_token_when_there_is_one() throws IOException {
        assertEquals(List.of("Bearer a1b2c3", "Bearer a1b2c3"), authorizations("a1b2c3"));
    }

    @Test
    void without_one_otherwise() throws IOException {
        assertEquals(List.of("none", "none"), authorizations(null));
    }
}
