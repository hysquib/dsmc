package cn.hysquib.dsmc;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.function.BiConsumer;

public class BridgeWsServer extends WebSocketServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("dsmc-bridge");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final BiConsumer<WebSocket, JsonObject> messageHandler;

    public BridgeWsServer(int port, BiConsumer<WebSocket, JsonObject> messageHandler) {
        super(new InetSocketAddress("0.0.0.0", port));
        this.messageHandler = messageHandler;
        setReuseAddr(true);
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        LOGGER.info("[DSMC] AI brain connected from {}", conn.getRemoteSocketAddress());
        JsonObject hello = new JsonObject();
        hello.addProperty("type", "hello");
        hello.addProperty("mod", "dsmc-bridge");
        hello.addProperty("version", "1.0.0");
        sendJson(conn, hello);
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        LOGGER.info("[DSMC] AI brain disconnected ({}): {}", code, reason);
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        try {
            JsonObject obj = JsonParser.parseString(message).getAsJsonObject();
            messageHandler.accept(conn, obj);
        } catch (Exception e) {
            LOGGER.warn("[DSMC] Invalid JSON from AI brain: {}", e.getMessage());
            JsonObject err = new JsonObject();
            err.addProperty("type", "error");
            err.addProperty("message", "Invalid JSON: " + e.getMessage());
            sendJson(conn, err);
        }
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        LOGGER.error("[DSMC] WebSocket error: {}", ex.getMessage());
    }

    @Override
    public void onStart() {
        LOGGER.info("[DSMC] WebSocket bridge listening on port {}", getPort());
    }

    public void sendJson(WebSocket conn, JsonObject json) {
        if (conn != null && conn.isOpen()) {
            conn.send(GSON.toJson(json));
        }
    }

    public void broadcastJson(JsonObject json) {
        String payload = GSON.toJson(json);
        broadcast(payload);
    }
}
