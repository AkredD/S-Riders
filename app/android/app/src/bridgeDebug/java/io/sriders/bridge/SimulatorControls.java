package io.sriders.bridge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/** Drives the synthetic scene independently of the file transport. */
public final class SimulatorControls {
    private static final List<String> COMMANDS = Arrays.asList(
        "restart", "tap 170 150", "key start", "key lap", "key start long");
    private final BridgeHttp http;

    public SimulatorControls(int port) {
        http = BridgeHttp.forScene(port);
    }

    public String frame(String command) throws IOException {
        if (!COMMANDS.contains(command)) throw new IllegalArgumentException("Unknown smoke scene command");
        BridgeHttp.Response response = http.post("/frame", "X-S510",
            command.getBytes(StandardCharsets.US_ASCII), 512 * 1024);
        if (response.screen == null || response.screen.isEmpty()) {
            throw new IOException("Simulator reply lacks the scene name");
        }
        return response.screen;
    }
}
