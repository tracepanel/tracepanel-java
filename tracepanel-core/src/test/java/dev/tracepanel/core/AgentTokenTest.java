package dev.tracepanel.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The token an agent on another machine asks of the app: in the hello, and to its console. */
class AgentTokenTest {
    private static final String TOKEN = "a1b2c3";

    @TempDir
    Path root;

    private Path store() throws IOException {
        return Files.createDirectories(root.resolve(".tracepanel"));
    }

    private Map<String, String> env(Map<String, String> more) throws IOException {
        Map<String, String> env = new HashMap<>(Map.of("TRACEPANEL_ROOT", root.toString(), "TRACEPANEL_DIR", store().toString()));
        env.putAll(more);
        return env;
    }

    private String token(Map<String, String> more) throws IOException {
        return new Agent(store(), env(more)).token();
    }

    @Test
    void the_token_is_the_variables_else_the_stores() throws IOException {
        assertEquals(null, token(Map.of()));

        Files.writeString(store().resolve("agent.token"), "\n");
        assertEquals(null, token(Map.of()));

        Files.writeString(store().resolve("agent.token"), " from-the-store\n");
        assertEquals("from-the-store", token(Map.of()));
        assertEquals("from-the-store", token(Map.of("TRACEPANEL_AGENT_TOKEN", "  ")));

        assertEquals(TOKEN, token(Map.of("TRACEPANEL_AGENT_TOKEN", " " + TOKEN + "\n")));
    }

    /** The hello the agent heard, read back. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> hello(Map<String, String> more) throws Exception {
        Map<String, String> env = env(more);
        try (SenderTest.OneAgent agent = new SenderTest.OneAgent()) {
            Files.writeString(store().resolve("agent.addr"), agent.address() + "\n");
            new Sender(Config.load(env, "shop"), new Agent(store(), env)).submit(Map.of("id", "first"));
            assertTrue(agent.got("first"));
            return (Map<String, Object>) Json.read(agent.hellos.get(0));
        }
    }

    @Test
    void the_hello_carries_the_token_from_the_variable() throws Exception {
        Map<String, Object> hello = hello(Map.of("TRACEPANEL_AGENT_TOKEN", TOKEN));

        assertEquals(TOKEN, hello.get("token"));
    }

    @Test
    void the_hello_carries_the_token_from_the_store() throws Exception {
        Files.writeString(store().resolve("agent.token"), TOKEN + "\n");

        Map<String, Object> hello = hello(Map.of());

        assertEquals(TOKEN, hello.get("token"));
    }

    @Test
    void the_hello_has_no_token_without_one() throws Exception {
        Map<String, Object> hello = hello(Map.of());

        assertEquals(false, hello.containsKey("token"), hello.toString());
        assertEquals("shop", hello.get("service"));
    }

    /** The Authorization header each call to the console came with ("none" without one). */
    private List<String> authorizations(Map<String, String> more) throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer console = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        console.createContext("/", exchange -> {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            seen.add(authorization == null ? "none" : authorization);
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        console.start();
        try {
            Map<String, String> env = env(Map.of(
                    "TRACEPANEL_AGENT", "tcp:127.0.0.1:1",
                    "TRACEPANEL_CONSOLE_URL", "http://127.0.0.1:" + console.getAddress().getPort() + "/"));
            env.putAll(more);
            Tracepanel tracepanel = new Tracepanel(Config.load(env, "shop"), List.of(), env);
            List<Integer> statuses = new ArrayList<>();
            statuses.add(Console.forward(tracepanel, "GET", "api/traces?limit=5", null, null, "127.0.0.1").status());
            statuses.add(Console.forward(tracepanel, "DELETE", "api/store", null, new byte[0], "127.0.0.1").status());

            assertEquals(List.of(200, 200), statuses);
            return seen;
        } finally {
            console.stop(0);
        }
    }

    @Test
    void the_console_is_asked_with_the_token() throws Exception {
        assertEquals(List.of("Bearer " + TOKEN, "Bearer " + TOKEN), authorizations(Map.of("TRACEPANEL_AGENT_TOKEN", TOKEN)));
    }

    @Test
    void the_console_is_asked_without_a_token_when_there_is_none() throws Exception {
        assertEquals(List.of("none", "none"), authorizations(Map.of()));
    }

    @Test
    void a_refusal_is_said_once_with_the_agents_reason() throws Exception {
        String error = "this agent takes traces from other machines with its token: set TRACEPANEL_AGENT_TOKEN";
        List<String> hellos = new CopyOnWriteArrayList<>();
        PrintStream stderr = System.err;
        ByteArrayOutputStream warnings = new ByteArrayOutputStream();
        try (ServerSocket agent = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread accept = new Thread(() -> {
                while (true) {
                    try (Socket socket = agent.accept()) {
                        InputStream in = socket.getInputStream();
                        StringBuilder hello = new StringBuilder();
                        for (int c = in.read(); c != -1 && c != '\n'; c = in.read()) hello.append((char) c);
                        // A bare connect is whether it answers at all; a hello is the app's.
                        if (hello.isEmpty()) continue;
                        hellos.add(hello.toString());
                        socket.getOutputStream().write((Json.write(Map.of("ok", false, "error", error)) + "\n")
                                .getBytes(StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            accept.setDaemon(true);
            accept.start();
            String address = "tcp:127.0.0.1:" + agent.getLocalPort();
            Map<String, String> env = env(Map.of("TRACEPANEL_AGENT", address));
            System.setErr(new PrintStream(warnings, true, StandardCharsets.UTF_8));
            try {
                // Refused, then asked again at once: the agent at the address answers, so it is tried once more.
                Sender sender = new Sender(Config.load(env, "shop"), new Agent(store(), env));
                assertEquals(false, sender.connected());
                for (int i = 0; i < 250 && hellos.size() < 2; i++) TimeUnit.MILLISECONDS.sleep(20);
            } finally {
                System.setErr(stderr);
            }

            assertEquals(2, hellos.size());

            assertEquals("tracepanel ▸ the agent at " + address + " refused the traces: " + error + System.lineSeparator(),
                    warnings.toString(StandardCharsets.UTF_8));
        }
    }
}
