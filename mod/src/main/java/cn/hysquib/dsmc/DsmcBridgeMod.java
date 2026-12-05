package cn.hysquib.dsmc;

import com.google.gson.JsonObject;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.screen.multiplayer.ConnectScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ServerAddress;
import net.minecraft.client.network.ServerInfo;
import org.java_websocket.WebSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DsmcBridgeMod implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("dsmc-bridge");

    private BridgeWsServer wsServer;
    private ActionExecutor executor;

    private float lastHealth = -1f;
    private boolean wasDead = false;
    private int deathTicks = 0;
    private int disconnectTicks = 0;
    private int tickCounter = 0;

    private String serverHost = "";
    private int serverPort = 25565;

    @Override
    public void onInitializeClient() {
        int wsPort = parseIntEnv("DSMC_WS_PORT", 25580);
        this.serverHost = System.getenv().getOrDefault("DSMC_SERVER_HOST", "").trim();
        this.serverPort = parseIntEnv("DSMC_SERVER_PORT", 25565);

        this.executor = new ActionExecutor(ev -> {
            if (wsServer != null) wsServer.broadcastJson(ev);
        });

        this.wsServer = new BridgeWsServer(wsPort, this::onWsMessage);
        this.wsServer.start();

        FlowerStoneBridge.init(ev -> {
            if (wsServer != null) wsServer.broadcastJson(ev);
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            disconnectTicks = 0;
            lastHealth = -1f;
            wasDead = false;
            FlowerStoneBridge.requestSync();
            JsonObject ev = new JsonObject();
            ev.addProperty("type", "event");
            ev.addProperty("event", "joined");
            wsServer.broadcastJson(ev);
            LOGGER.info("[DSMC] Joined server successfully");
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            executor.stop(client, "Disconnected from server");
            disconnectTicks = 0;
            JsonObject ev = new JsonObject();
            ev.addProperty("type", "event");
            ev.addProperty("event", "disconnected");
            wsServer.broadcastJson(ev);
            LOGGER.info("[DSMC] Disconnected from server");
        });

        ClientReceiveMessageEvents.CHAT.register((message, signedMessage, sender, params, receptionTimestamp) -> {
            String text = message.getString();
            String senderName = sender != null ? sender.getName() : "";
            emitChatEvent("player_chat", senderName, text);
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (overlay) return;
            String text = message.getString();
            emitChatEvent("game_message", "", text);
        });

        ClientTickEvents.START_CLIENT_TICK.register(this::onClientStartTick);
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);

        LOGGER.info("[DSMC] Client bridge initialized (wsPort={}, autoReconnectHost={}:{})",
                wsPort, serverHost, serverPort);
    }

    private void onClientStartTick(MinecraftClient client) {
        if (client.player == null || client.world == null || !client.player.isAlive()) return;
        // Close accidental pause menu on headless Xvfb so KeyboardInput is never blocked
        if (client.currentScreen instanceof net.minecraft.client.gui.screen.GameMenuScreen) {
            client.setScreen(null);
        }
        executor.tick(client);
        PathHelper.maintainBuoyancy(client);
    }

    private void onWsMessage(WebSocket conn, JsonObject msg) {
        MinecraftClient client = MinecraftClient.getInstance();
        String type = msg.has("type") ? msg.get("type").getAsString() : "";

        client.execute(() -> {
            if ("get_state".equals(type)) {
                JsonObject state = WorldPerception.capture(client, executor.getCurrentActionDesc());
                wsServer.sendJson(conn, state);
            } else if ("action".equals(type)) {
                executor.startAction(client, msg);
            } else if ("ping".equals(type)) {
                JsonObject pong = new JsonObject();
                pong.addProperty("type", "pong");
                wsServer.sendJson(conn, pong);
            }
        });
    }

    private void onClientTick(MinecraftClient client) {
        tickCounter++;

        if (client.options != null && client.options.pauseOnLostFocus) {
            client.options.pauseOnLostFocus = false;
        }

        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null) {
            // Auto-reconnect when disconnected on headless server
            if (!serverHost.isEmpty()) {
                disconnectTicks++;
                if (disconnectTicks == 200) { // Wait 10 seconds before reconnecting
                    disconnectTicks = 0;
                    attemptReconnect(client);
                }
            }
            return;
        }

        // Death & auto-respawn handling
        if (player.isDead() || player.getHealth() <= 0f) {
            if (!wasDead) {
                wasDead = true;
                deathTicks = 0;
                executor.stop(client, "Player died");
                JsonObject ev = new JsonObject();
                ev.addProperty("type", "event");
                ev.addProperty("event", "death");
                wsServer.broadcastJson(ev);
            }
            deathTicks++;
            if (deathTicks == 40) { // Respawn after 2s like a real player
                player.requestRespawn();
                client.setScreen(null);
            }
            return;
        } else if (wasDead) {
            wasDead = false;
            lastHealth = player.getHealth();
            JsonObject ev = new JsonObject();
            ev.addProperty("type", "event");
            ev.addProperty("event", "respawn");
            wsServer.broadcastJson(ev);
        }

        // Damage detection
        float hp = player.getHealth();
        if (lastHealth > 0f && hp < lastHealth - 0.1f) {
            JsonObject ev = new JsonObject();
            ev.addProperty("type", "event");
            ev.addProperty("event", "damaged");
            ev.addProperty("amount", Math.round((lastHealth - hp) * 10.0) / 10.0);
            ev.addProperty("health", Math.round(hp * 10.0) / 10.0);
            wsServer.broadcastJson(ev);
        }
        lastHealth = hp;

        // Broadcast periodic state snapshot every 2 seconds (40 ticks)
        if (tickCounter % 40 == 0 && !wsServer.getConnections().isEmpty()) {
            JsonObject state = WorldPerception.capture(client, executor.getCurrentActionDesc());
            wsServer.broadcastJson(state);
        }
    }

    private void attemptReconnect(MinecraftClient client) {
        if (client.world != null) return;
        String addrStr = serverHost + ":" + serverPort;
        LOGGER.info("[DSMC] Attempting auto-reconnect to {}", addrStr);
        try {
            ServerAddress address = ServerAddress.parse(addrStr);
            ServerInfo info = new ServerInfo("DSMC Server", addrStr, ServerInfo.ServerType.OTHER);
            ConnectScreen.connect(new TitleScreen(), client, address, info, false, null);
        } catch (Exception e) {
            LOGGER.warn("[DSMC] Auto-reconnect failed: {}", e.getMessage());
        }
    }

    private void emitChatEvent(String subtype, String sender, String text) {
        if (wsServer == null || text == null || text.isBlank()) return;
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "chat");
        ev.addProperty("subtype", subtype);
        ev.addProperty("sender", sender);
        ev.addProperty("message", text);
        wsServer.broadcastJson(ev);
    }

    private static int parseIntEnv(String key, int def) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) return def;
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
