package cn.hysquib.dsmc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.function.Consumer;

/**
 * Optional reflection-based bridge to huaning.stone.api.FlowerStoneClientApi (FlowerStone >= 0.7.0).
 * Safe no-op when FlowerStone is not installed or < 0.7.0.
 */
public class FlowerStoneBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("dsmc-bridge");
    private static final String API_CLASS = "huaning.stone.api.FlowerStoneClientApi";

    private static Class<?> apiClass = null;
    private static boolean initialized = false;
    private static boolean apiPresent = false;

    public static void init(Consumer<JsonObject> eventEmitter) {
        if (initialized) return;
        initialized = true;

        if (!FabricLoader.getInstance().isModLoaded("flowerstone")) {
            LOGGER.info("[DSMC] FlowerStone mod not installed; FlowerStone bridge disabled.");
            return;
        }

        try {
            apiClass = Class.forName(API_CLASS);
            apiPresent = true;
            LOGGER.info("[DSMC] Detected FlowerStoneClientApi (apiVersion={})", invokeStatic("getApiVersion"));

            // Register real-time listener for incoming player-teleport requests
            Method addListener = apiClass.getMethod("addPendingRequestListener", Consumer.class);
            Consumer<String> listener = reqJson -> {
                try {
                    JsonObject ev = new JsonObject();
                    ev.addProperty("type", "event");
                    ev.addProperty("event", "flowerstone_request");
                    ev.add("request", JsonParser.parseString(reqJson));
                    eventEmitter.accept(ev);
                } catch (Exception e) {
                    LOGGER.warn("[DSMC] Failed to forward FlowerStone request event: {}", e.getMessage());
                }
            };
            addListener.invoke(null, listener);
        } catch (ClassNotFoundException e) {
            LOGGER.info("[DSMC] FlowerStone < 0.7.0 detected (no FlowerStoneClientApi); bridge waiting for upgrade.");
        } catch (Exception e) {
            LOGGER.warn("[DSMC] Failed to initialize FlowerStoneBridge: {}", e.getMessage());
        }
    }

    public static boolean isAvailable() {
        if (!apiPresent) return false;
        Object res = invokeStatic("isAvailable");
        return Boolean.TRUE.equals(res);
    }

    public static void requestSync() {
        if (!apiPresent) return;
        invokeStatic("requestSync");
    }

    public static JsonObject captureState() {
        if (!isAvailable()) return null;
        Object raw = invokeStatic("getStateJson");
        if (!(raw instanceof String s) || s.isBlank()) return null;
        try {
            JsonElement el = JsonParser.parseString(s);
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static ActionOutcome executeAction(String action, JsonObject p) {
        if (!isAvailable()) {
            return new ActionOutcome("failed", "FlowerStoneClientApi unavailable (requires FlowerStone >= 0.7.0)");
        }
        try {
            return switch (action) {
                case "fs_travel" -> {
                    String target = getStr(p, "target", "");
                    if (target.isEmpty()) yield new ActionOutcome("failed", "Missing target stone name or id");
                    boolean ok = invokeBool("travelFromNearbyStone", new Class<?>[]{String.class}, target);
                    yield ok ? new ActionOutcome("completed", "Initiated teleport to " + target)
                             : new ActionOutcome("failed", "Cannot teleport to " + target + " (must be near a magic stone)");
                }
                case "fs_rename_stone" -> {
                    String name = getStr(p, "name", "");
                    String icon = p.has("icon") && !p.get("icon").isJsonNull() ? p.get("icon").getAsString() : null;
                    if (name.isEmpty()) yield new ActionOutcome("failed", "Missing stone name");
                    boolean ok = invokeBool("renameNearbyStone", new Class<?>[]{String.class, String.class}, name, icon);
                    yield ok ? new ActionOutcome("completed", "Renamed nearby stone to " + name)
                             : new ActionOutcome("failed", "Failed to rename nearby stone");
                }
                case "fs_share_stone" -> {
                    boolean shared = !p.has("shared") || p.get("shared").getAsBoolean();
                    boolean ok = invokeBool("setNearbyStoneShared", new Class<?>[]{boolean.class}, shared);
                    yield ok ? new ActionOutcome("completed", "Set nearby stone shared=" + shared)
                             : new ActionOutcome("failed", "Failed to toggle nearby stone sharing");
                }
                case "fs_accept_tp" -> {
                    String token = getStr(p, "token", "");
                    boolean ok = token.isEmpty()
                            ? invokeBool("acceptTravelRequest", new Class<?>[]{})
                            : invokeBool("acceptTravelRequest", new Class<?>[]{String.class}, token);
                    yield ok ? new ActionOutcome("completed", "Accepted FlowerStone travel request")
                             : new ActionOutcome("failed", "No active travel request to accept");
                }
                case "fs_deny_tp" -> {
                    String token = getStr(p, "token", "");
                    boolean ok = token.isEmpty()
                            ? invokeBool("denyTravelRequest", new Class<?>[]{})
                            : invokeBool("denyTravelRequest", new Class<?>[]{String.class}, token);
                    yield ok ? new ActionOutcome("completed", "Denied FlowerStone travel request")
                             : new ActionOutcome("failed", "No active travel request to deny");
                }
                case "fs_goto_player" -> {
                    String player = getStr(p, "player", "");
                    if (player.isEmpty()) yield new ActionOutcome("failed", "Missing player name");
                    boolean ok = invokeBool("requestGoToPlayer", new Class<?>[]{String.class}, player);
                    yield ok ? new ActionOutcome("completed", "Sent go-to request to " + player)
                             : new ActionOutcome("failed", "Failed to send go-to request to " + player);
                }
                case "fs_invite_player" -> {
                    String player = getStr(p, "player", "");
                    if (player.isEmpty()) yield new ActionOutcome("failed", "Missing player name");
                    boolean ok = invokeBool("requestInvitePlayer", new Class<?>[]{String.class}, player);
                    yield ok ? new ActionOutcome("completed", "Sent invite request to " + player)
                             : new ActionOutcome("failed", "Failed to invite " + player);
                }
                case "fs_back" -> {
                    boolean ok = invokeBool("teleportBack", new Class<?>[]{});
                    yield ok ? new ActionOutcome("completed", "Teleported back to previous location")
                             : new ActionOutcome("failed", "Cannot teleport back");
                }
                case "fs_add_marker" -> {
                    String name = getStr(p, "name", "");
                    String icon = p.has("icon") && !p.get("icon").isJsonNull() ? p.get("icon").getAsString() : null;
                    boolean shared = p.has("shared") && p.get("shared").getAsBoolean();
                    if (name.isEmpty()) yield new ActionOutcome("failed", "Missing marker name");
                    boolean ok = invokeBool("addMarker", new Class<?>[]{String.class, String.class, boolean.class}, name, icon, shared);
                    yield ok ? new ActionOutcome("completed", "Added atlas marker: " + name)
                             : new ActionOutcome("failed", "Failed to add atlas marker");
                }
                case "fs_remove_marker" -> {
                    String target = getStr(p, "target", "");
                    if (target.isEmpty()) yield new ActionOutcome("failed", "Missing marker name or id");
                    boolean ok = invokeBool("removeMarker", new Class<?>[]{String.class}, target);
                    yield ok ? new ActionOutcome("completed", "Removed atlas marker: " + target)
                             : new ActionOutcome("failed", "Failed to remove atlas marker");
                }
                case "fs_nav_death" -> {
                    boolean ok = invokeBool("navigateToDeathPoint", new Class<?>[]{});
                    yield ok ? new ActionOutcome("completed", "Started navigation to death point")
                             : new ActionOutcome("failed", "No death point cached");
                }
                case "fs_sync" -> {
                    boolean ok = invokeBool("requestSync", new Class<?>[]{});
                    yield ok ? new ActionOutcome("completed", "Requested FlowerStone sync")
                             : new ActionOutcome("failed", "Sync rate-limited or unavailable");
                }
                default -> new ActionOutcome("failed", "Unknown FlowerStone action: " + action);
            };
        } catch (Exception e) {
            return new ActionOutcome("failed", "FlowerStone error: " + e.getMessage());
        }
    }

    private static Object invokeStatic(String methodName) {
        if (apiClass == null) return null;
        try {
            return apiClass.getMethod(methodName).invoke(null);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean invokeBool(String methodName, Class<?>[] paramTypes, Object... args) throws Exception {
        if (apiClass == null) return false;
        Object res = apiClass.getMethod(methodName, paramTypes).invoke(null, args);
        return Boolean.TRUE.equals(res);
    }

    private static String getStr(JsonObject obj, String key, String def) {
        return obj != null && obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString().trim() : def;
    }

    public record ActionOutcome(String status, String detail) {}
}
