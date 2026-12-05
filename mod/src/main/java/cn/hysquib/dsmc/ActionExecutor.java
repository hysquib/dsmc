package cn.hysquib.dsmc;

import com.google.gson.JsonObject;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.SleepingChatScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.FoodComponent;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ArmorItem;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.SwordItem;
import net.minecraft.item.AxeItem;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.recipe.CraftingRecipe;
import net.minecraft.recipe.Ingredient;
import net.minecraft.recipe.RecipeEntry;
import net.minecraft.recipe.RecipeType;
import net.minecraft.recipe.ShapedRecipe;
import net.minecraft.registry.Registries;
import net.minecraft.screen.AbstractFurnaceScreenHandler;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public class ActionExecutor {
    private static final Map<BlockPos, Long> PROTECTED_BLOCKS = new ConcurrentHashMap<>();
    private static final long PROTECTED_TTL_MS = 600_000L;
    private static volatile long lastProtectedHitAt = 0L;

    private static final Map<BlockPos, Long> UNREACHABLE_BLOCKS = new ConcurrentHashMap<>();
    private static final long UNREACHABLE_TTL_MS = 90_000L;

    public static boolean isProtectedBlock(BlockPos pos) {
        Long ts = PROTECTED_BLOCKS.get(pos);
        if (ts == null) return false;
        if (System.currentTimeMillis() - ts > PROTECTED_TTL_MS) {
            PROTECTED_BLOCKS.remove(pos);
            return false;
        }
        return true;
    }

    public static void markProtectedBlock(BlockPos pos) {
        long now = System.currentTimeMillis();
        if (PROTECTED_BLOCKS.size() > 512) {
            PROTECTED_BLOCKS.entrySet().removeIf(e -> now - e.getValue() > PROTECTED_TTL_MS);
            if (PROTECTED_BLOCKS.size() > 512) {
                PROTECTED_BLOCKS.clear();
            }
        }
        PROTECTED_BLOCKS.put(pos.toImmutable(), now);
        lastProtectedHitAt = now;
    }

    public static boolean recentlyHitProtection() {
        return lastProtectedHitAt > 0L && (System.currentTimeMillis() - lastProtectedHitAt < 180_000L);
    }

    public static boolean isTemporarilyUnreachable(BlockPos pos) {
        Long ts = UNREACHABLE_BLOCKS.get(pos);
        if (ts == null) return false;
        if (System.currentTimeMillis() - ts > UNREACHABLE_TTL_MS) {
            UNREACHABLE_BLOCKS.remove(pos);
            return false;
        }
        return true;
    }

    public static void markUnreachableBlock(BlockPos pos) {
        if (pos == null) return;
        long now = System.currentTimeMillis();
        if (UNREACHABLE_BLOCKS.size() > 512) {
            UNREACHABLE_BLOCKS.entrySet().removeIf(e -> now - e.getValue() > UNREACHABLE_TTL_MS);
            if (UNREACHABLE_BLOCKS.size() > 512) {
                UNREACHABLE_BLOCKS.clear();
            }
        }
        UNREACHABLE_BLOCKS.put(pos.toImmutable(), now);
    }

    private final Consumer<JsonObject> eventEmitter;
    private final Random random = new Random();

    private String actionId = null;
    private String actionType = "idle";
    private String actionDesc = "idle";
    private JsonObject params = null;

    private int ticksElapsed = 0;
    private int maxTicks = 200;

    // Stuck detection & smooth strafe recovery
    private Vec3d lastCheckPos = null;
    private int stuckTicks = 0;
    private int unstickStrafeTicks = 0;
    private boolean unstickStrafeRight = true;
    private double lastStuckGoalDist = Double.MAX_VALUE;
    private int lastStuckPathIndex = -1;
    private int noProgressChecks = 0;

    // A* pathfinding state
    private List<BlockPos> currentPath = null;
    private PathFinder.PathStatus currentPathStatus = PathFinder.PathStatus.NONE;
    private int pathIndex = 0;
    private BlockPos lastPathGoal = null;
    private int repathTicks = 0;
    private int consecutiveNoPathCount = 0;
    private final Set<BlockPos> localStuckPenalties = new HashSet<>();
    private final Set<Long> localStuckEdges = new HashSet<>();

    // Inline obstruction / low-ceiling clearing state (breaks 1-2 blocking natural blocks when trapped in caves/pockets)
    private BlockPos clearBlockPos = null;
    private Block clearExpectedBlock = null;
    private boolean clearMineStarted = false;
    private float clearMineProgress = 0.0f;
    private Direction clearMineFace = Direction.UP;
    private int clearVerifyTicks = 0;
    private int clearedInActionCount = 0;

    // Action-specific state
    private double targetX, targetY, targetZ;
    private double targetRadius = 1.8;
    private BlockPos miningPos = null;
    private BlockPos miningStandPos = null;
    private Block expectedBrokenBlock = null;
    private boolean mineStarted = false;
    private float mineProgress = 0.0f;
    private Direction mineFace = Direction.UP;
    private int gatherRemaining = 0;
    private int gatherTotalBroken = 0;
    private int pickupWaitTicks = 0;
    private int initialFoodLevel = 20;
    private int craftStage = 0;
    private int craftWaitTicks = 0;
    private RecipeEntry<CraftingRecipe> pendingRecipe = null;
    private int craftRemaining = 0;
    private Vec3d lastFollowPos = null;
    private String lastFollowDim = null;
    private int followLostTicks = 0;

    public ActionExecutor(Consumer<JsonObject> eventEmitter) {
        this.eventEmitter = eventEmitter;
    }

    public String getCurrentActionDesc() {
        return actionDesc;
    }

    public boolean isBusy() {
        return !"idle".equals(actionType);
    }

    public boolean isUsingHandledScreen() {
        return "craft".equals(actionType)
                || "smelt".equals(actionType)
                || "store_items".equals(actionType)
                || "take_items".equals(actionType)
                || ("interact_block".equals(actionType) && craftStage > 0);
    }

    public void closeBlockingScreens(MinecraftClient client) {
        if (client == null || client.player == null || !client.player.isAlive() || isUsingHandledScreen()) {
            return;
        }
        if (client.player.isSleeping() || client.currentScreen instanceof SleepingChatScreen) {
            return;
        }
        if (client.player.currentScreenHandler != null
                && client.player.currentScreenHandler != client.player.playerScreenHandler) {
            client.player.closeHandledScreen();
        }
        if (client.currentScreen != null) {
            client.setScreen(null);
        }
    }

    private void closeContainerScreenForce(MinecraftClient client) {
        if (client == null || client.player == null) return;
        if (client.player.isSleeping() || client.currentScreen instanceof SleepingChatScreen) {
            return;
        }
        if (client.player.currentScreenHandler != null
                && client.player.currentScreenHandler != client.player.playerScreenHandler) {
            client.player.closeHandledScreen();
        }
        if (client.currentScreen != null) {
            client.setScreen(null);
        }
    }

    public void stop(MinecraftClient client, String reason) {
        PathHelper.releaseAllKeys(client);
        if (client != null && client.interactionManager != null) {
            client.interactionManager.cancelBlockBreaking();
        }
        closeContainerScreenForce(client);
        if (actionId != null && !"idle".equals(actionType)) {
            emitActionResult(actionId, actionType, "cancelled", reason);
        }
        resetState();
    }

    private void resetState() {
        actionId = null;
        actionType = "idle";
        actionDesc = "idle";
        params = null;
        ticksElapsed = 0;
        stuckTicks = 0;
        unstickStrafeTicks = 0;
        lastCheckPos = null;
        lastStuckGoalDist = Double.MAX_VALUE;
        lastStuckPathIndex = -1;
        noProgressChecks = 0;
        miningPos = null;
        miningStandPos = null;
        expectedBrokenBlock = null;
        mineStarted = false;
        mineProgress = 0.0f;
        gatherRemaining = 0;
        gatherTotalBroken = 0;
        pickupWaitTicks = 0;
        craftStage = 0;
        craftWaitTicks = 0;
        pendingRecipe = null;
        craftRemaining = 0;
        lastFollowPos = null;
        lastFollowDim = null;
        followLostTicks = 0;
        currentPath = null;
        currentPathStatus = PathFinder.PathStatus.NONE;
        pathIndex = 0;
        lastPathGoal = null;
        repathTicks = 0;
        consecutiveNoPathCount = 0;
        localStuckPenalties.clear();
        localStuckEdges.clear();
        clearBlockPos = null;
        clearExpectedBlock = null;
        clearMineStarted = false;
        clearMineProgress = 0.0f;
        clearVerifyTicks = 0;
        clearedInActionCount = 0;
    }

    public void startAction(MinecraftClient client, JsonObject cmd) {
        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        if (player == null || world == null) {
            emitActionResult(getStr(cmd, "actionId", ""), getStr(cmd, "action", "unknown"), "failed", "Not in world");
            return;
        }

        String act = getStr(cmd, "action", "");
        String id = getStr(cmd, "actionId", "act-" + System.currentTimeMillis());
        JsonObject p = cmd.has("params") && cmd.get("params").isJsonObject()
                ? cmd.getAsJsonObject("params")
                : new JsonObject();

        // Instant actions that don't interrupt movement (e.g. chat, stop, FlowerStone native packet actions)
        if ("chat".equals(act)) {
            handleChat(player, id, getStr(p, "message", ""));
            return;
        }
        if ("stop".equals(act)) {
            stop(client, "Stopped by AI");
            emitActionResult(id, "stop", "completed", "Stopped");
            return;
        }
        if (act.startsWith("fs_")) {
            FlowerStoneBridge.ActionOutcome outcome = FlowerStoneBridge.executeAction(act, p);
            emitActionResult(id, act, outcome.status(), outcome.detail());
            return;
        }

        // Cancel previous running action cleanly
        PathHelper.releaseAllKeys(client);
        if (client.interactionManager != null) {
            client.interactionManager.cancelBlockBreaking();
        }
        closeContainerScreenForce(client);
        resetState();

        this.actionId = id;
        this.actionType = act;
        this.params = p;
        this.lastCheckPos = player.getPos();
        this.unstickStrafeRight = random.nextBoolean();

        switch (act) {
            case "idle" -> {
                int sec = Math.max(1, Math.min(30, getInt(p, "seconds", 3)));
                this.maxTicks = sec * 20;
                this.actionDesc = "idle(" + sec + "s)";
            }
            case "look_at" -> {
                this.targetX = getDouble(p, "x", player.getX());
                this.targetY = getDouble(p, "y", player.getEyeY());
                this.targetZ = getDouble(p, "z", player.getZ());
                this.maxTicks = 15;
                this.actionDesc = "look_at";
            }
            case "move_to" -> {
                this.targetX = getDouble(p, "x", player.getX());
                this.targetY = getDouble(p, "y", player.getY());
                this.targetZ = getDouble(p, "z", player.getZ());
                this.targetRadius = Math.max(1.0, getDouble(p, "radius", 1.8));
                this.maxTicks = Math.min(600, Math.max(100, (int) (player.getPos().distanceTo(new Vec3d(targetX, targetY, targetZ)) * 12) + 80));
                this.actionDesc = String.format("move_to(%.0f,%.0f,%.0f)", targetX, targetY, targetZ);
            }
            case "explore" -> {
                String dir = getStr(p, "direction", "random").toUpperCase();
                double dist = Math.max(6, Math.min(40, getDouble(p, "distance", 18)));
                boolean isOverworld = world.getRegistryKey().getValue().getPath().equals("overworld");
                BlockPos sp = world.getSpawnPos();
                double spawnDist = Math.hypot(player.getX() - (sp.getX() + 0.5), player.getZ() - (sp.getZ() + 0.5));
                boolean goOutward = "AWAY_SPAWN".equals(dir)
                        || ("RANDOM".equals(dir) && isOverworld && (spawnDist < 28.0 || recentlyHitProtection()));
                double angle;
                if (goOutward) {
                    double dx = player.getX() - (sp.getX() + 0.5);
                    double dz = player.getZ() - (sp.getZ() + 0.5);
                    double baseAngle = (Math.hypot(dx, dz) < 1.0)
                            ? (random.nextDouble() * Math.PI * 2)
                            : Math.atan2(dz, dx);
                    angle = baseAngle + (random.nextDouble() - 0.5) * (Math.PI / 3.0);
                    dist = Math.max(dist, 28.0);
                } else {
                    angle = switch (dir) {
                        case "N" -> -Math.PI / 2;
                        case "S" -> Math.PI / 2;
                        case "E" -> 0;
                        case "W" -> Math.PI;
                        case "NE" -> -Math.PI / 4;
                        case "NW" -> -3 * Math.PI / 4;
                        case "SE" -> Math.PI / 4;
                        case "SW" -> 3 * Math.PI / 4;
                        default -> random.nextDouble() * Math.PI * 2;
                    };
                }
                this.targetX = player.getX() + Math.cos(angle) * dist;
                this.targetY = player.getY();
                this.targetZ = player.getZ() + Math.sin(angle) * dist;
                this.targetRadius = 2.5;
                this.maxTicks = (int) (dist * 12) + 80;
                this.actionDesc = "explore(" + (goOutward ? "AWAY_SPAWN" : dir) + "," + (int) dist + ")";
            }
            case "follow_player" -> {
                int sec = Math.max(3, Math.min(30, getInt(p, "seconds", 10)));
                this.targetRadius = Math.max(2.0, getDouble(p, "distance", 3.0));
                this.maxTicks = sec * 20;
                this.actionDesc = "follow_player(" + getStr(p, "playerName", "") + ")";
            }
            case "flee" -> {
                double dist = Math.max(8, Math.min(32, getDouble(p, "distance", 16)));
                double fx = getDouble(p, "fromX", Double.NaN);
                double fz = getDouble(p, "fromZ", Double.NaN);
                if (Double.isNaN(fx) || Double.isNaN(fz)) {
                    Entity threat = findNearestHostile(player, world, 20);
                    if (threat != null) {
                        fx = threat.getX();
                        fz = threat.getZ();
                    } else {
                        fx = player.getX() + 1;
                        fz = player.getZ();
                    }
                }
                double dx = player.getX() - fx;
                double dz = player.getZ() - fz;
                double len = Math.max(0.1, Math.sqrt(dx * dx + dz * dz));
                this.targetX = player.getX() + (dx / len) * dist;
                this.targetY = player.getY();
                this.targetZ = player.getZ() + (dz / len) * dist;
                this.targetRadius = 2.5;
                this.maxTicks = 160;
                this.actionDesc = "flee";
            }
            case "mine_block" -> {
                this.miningPos = new BlockPos(
                        getInt(p, "x", player.getBlockX()),
                        getInt(p, "y", player.getBlockY()),
                        getInt(p, "z", player.getBlockZ()));
                this.maxTicks = 300;
                this.actionDesc = "mine_block(" + miningPos.toShortString() + ")";
            }
            case "gather" -> {
                String kw = getStr(p, "block", "log");
                this.gatherRemaining = Math.max(1, Math.min(8, getInt(p, "count", 3)));
                this.gatherTotalBroken = 0;
                this.miningPos = findNearestBlock(player, world, kw, 22);
                if (this.miningPos == null && isStoneKeyword(kw)) {
                    this.miningPos = findSoilCoveringShallowStone(player, world);
                }
                if (this.miningPos == null) {
                    finish("failed", "No matching block found nearby: " + kw);
                    return;
                }
                this.maxTicks = 600;
                this.actionDesc = "gather(" + kw + " x" + gatherRemaining + ")";
            }
            case "place_block" -> {
                handlePlaceBlock(client, player, world, p);
            }
            case "attack_entity", "hunt" -> {
                this.maxTicks = 260;
                this.actionDesc = act + "(" + getStr(p, "target", String.valueOf(getInt(p, "entityId", -1))) + ")";
            }
            case "eat_food" -> {
                String itemKw = getStr(p, "item", "");
                int slot = findFoodSlot(player, itemKw);
                if (slot < 0) {
                    finish("failed", "No food in inventory");
                    return;
                }
                moveSlotToHotbarAndSelect(client, player, slot);
                this.initialFoodLevel = player.getHungerManager().getFoodLevel();
                this.maxTicks = 55;
                this.actionDesc = "eat_food";
            }
            case "equip" -> {
                String itemKw = getStr(p, "item", "");
                int slot = findItemSlot(player, itemKw);
                if (slot < 0) {
                    finish("failed", "Item not found in inventory: " + itemKw);
                    return;
                }
                moveSlotToHotbarAndSelect(client, player, slot);
                finish("completed", "Equipped " + itemKw);
            }
            case "use_item" -> {
                int dur = Math.max(2, Math.min(60, getInt(p, "ticks", 10)));
                this.maxTicks = dur;
                this.actionDesc = "use_item";
            }
            case "interact_block" -> {
                this.miningPos = new BlockPos(
                        getInt(p, "x", player.getBlockX()),
                        getInt(p, "y", player.getBlockY()),
                        getInt(p, "z", player.getBlockZ()));
                this.maxTicks = 160;
                this.actionDesc = "interact_block(" + miningPos.toShortString() + ")";
            }
            case "craft" -> {
                String outId = getStr(p, "item", "");
                this.craftRemaining = Math.max(1, Math.min(16, getInt(p, "count", 1)));
                this.pendingRecipe = findCraftingRecipe(world, player, outId);
                if (this.pendingRecipe == null) {
                    finish("failed", "No crafting recipe found for: " + outId);
                    return;
                }
                this.craftStage = 0;
                this.craftWaitTicks = 0;
                this.maxTicks = 280;
                this.actionDesc = "craft(" + outId + " x" + craftRemaining + ")";
            }
            case "smelt" -> {
                BlockPos furnacePos = findNearestBlock(player, world, "furnace", 20);
                if (furnacePos == null) furnacePos = findNearestBlock(player, world, "smoker", 20);
                if (furnacePos == null) {
                    finish("failed", "No furnace or smoker found within 20 blocks");
                    return;
                }
                this.miningPos = furnacePos;
                this.craftStage = 0;
                this.craftWaitTicks = 0;
                this.maxTicks = 220;
                this.actionDesc = "smelt(" + getStr(p, "input", "take_output") + ")";
            }
            case "sleep_in_bed" -> {
                BlockPos bedPos = findNearestBlock(player, world, "_bed", 24);
                if (bedPos == null) {
                    finish("failed", "No bed found within 24 blocks");
                    return;
                }
                this.miningPos = bedPos;
                this.actionType = "interact_block";
                this.maxTicks = 180;
                this.actionDesc = "sleep_in_bed(" + bedPos.toShortString() + ")";
            }
            case "equip_armor" -> {
                int equipped = handleEquipArmor(client, player);
                finish("completed", equipped > 0 ? ("Equipped " + equipped + " armor piece(s)") : "No better armor in inventory");
            }
            case "store_items", "take_items" -> {
                BlockPos chestPos = findNearestBlock(player, world, "chest", 20);
                if (chestPos == null) chestPos = findNearestBlock(player, world, "barrel", 20);
                if (chestPos == null) {
                    finish("failed", "No chest or barrel found within 20 blocks");
                    return;
                }
                this.miningPos = chestPos;
                this.craftStage = 0;
                this.craftWaitTicks = 0;
                this.maxTicks = 200;
                this.actionDesc = act + "(" + getStr(p, "item", "") + ")";
            }
            case "drop_item" -> {
                String itemKw = getStr(p, "item", "");
                boolean dropAll = p.has("all") && p.get("all").getAsBoolean();
                int slot = findItemSlot(player, itemKw);
                if (slot < 0) {
                    finish("failed", "Item not found to drop: " + itemKw);
                    return;
                }
                moveSlotToHotbarAndSelect(client, player, slot);
                player.dropSelectedItem(dropAll);
                finish("completed", "Dropped " + itemKw + (dropAll ? " (all)" : " (1)"));
            }
            case "pickup_items" -> {
                this.maxTicks = 160;
                this.actionDesc = "pickup_items";
            }
            case "jump" -> {
                int times = Math.max(1, Math.min(4, getInt(p, "times", 1)));
                this.gatherRemaining = times;
                this.maxTicks = times * 22 + 20;
                this.actionDesc = "jump(" + times + ")";
            }
            case "pillar_up" -> {
                int count = Math.max(1, Math.min(6, getInt(p, "count", 2)));
                this.gatherRemaining = count;
                this.craftStage = 0;
                this.maxTicks = count * 25 + 40;
                this.actionDesc = "pillar_up(" + count + ")";
            }
            default -> finish("failed", "Unknown action: " + act);
        }
    }

    public void tick(MinecraftClient client) {
        if ("idle".equals(actionType) && actionId == null) return;

        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        if (player == null || world == null || !player.isAlive()) {
            PathHelper.releaseAllKeys(client);
            if (actionId != null) {
                finish("failed", "Player unavailable or dead");
            }
            return;
        }

        ticksElapsed++;
        if (ticksElapsed > maxTicks) {
            PathHelper.releaseAllKeys(client);
            if (client.interactionManager != null) client.interactionManager.cancelBlockBreaking();
            closeContainerScreenForce(client);
            if ("idle".equals(actionType) || "follow_player".equals(actionType) || "use_item".equals(actionType)) {
                finish("completed", "Duration elapsed");
            } else {
                finish("timeout", "Action timed out: " + actionDesc);
            }
            return;
        }

        if (!"idle".equals(actionType) && tickClearObstruction(client, player, world)) {
            return;
        }

        switch (actionType) {
            case "idle" -> {
                PathHelper.releaseAllKeys(client);
            }
            case "look_at" -> {
                PathHelper.lookAt(player, targetX, targetY, targetZ, 20.0f);
                if (ticksElapsed >= 10) finish("completed", "Looked at target");
            }
            case "move_to", "explore", "flee" -> tickMove(client, player, world);
            case "follow_player" -> tickFollow(client, player, world);
            case "mine_block", "gather" -> tickMine(client, player, world);
            case "place_block" -> tickPlaceBlock(client, player, world);
            case "attack_entity", "hunt" -> tickAttack(client, player, world);
            case "eat_food" -> tickEat(client, player);
            case "use_item" -> {
                client.options.useKey.setPressed(true);
            }
            case "interact_block" -> tickInteractBlock(client, player, world);
            case "craft" -> tickCraft(client, player, world);
            case "smelt" -> tickSmelt(client, player, world);
            case "store_items", "take_items" -> tickContainer(client, player, world);
            case "pickup_items" -> tickPickupItems(client, player, world);
            case "jump" -> tickJump(client, player);
            case "pillar_up" -> tickPillarUp(client, player, world);
            default -> finish("failed", "Unhandled action: " + actionType);
        }
    }

    private void tickMove(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        boolean checkY = "move_to".equals(actionType);
        if (PathFinder.isWithinArrival(
                player.getX(), player.getY(), player.getZ(),
                targetX, targetY, targetZ, targetRadius, checkY)) {
            PathHelper.releaseMovementKeys(client);
            finish("completed", String.format("Arrived near (%.1f, %.1f, %.1f)", player.getX(), player.getY(), player.getZ()));
            return;
        }

        if (tickSafeUnstickStrafe(client, player, world)) {
            return;
        }

        boolean ok = navigateTowards(client, player, world, targetX, targetY, targetZ, Math.max(1.2, targetRadius * 0.8), checkY, true);
        if (!ok) {
            PathHelper.releaseMovementKeys(client);
            finish("stuck", "No walkable path toward target");
            return;
        }
        if (checkStuck(client, player, world, targetX, targetY, targetZ)) {
            PathHelper.releaseMovementKeys(client);
            finish("stuck", "Got stuck while moving toward target");
        }
    }

    private void tickFollow(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        String name = getStr(params, "playerName", "");
        String curDim = world.getRegistryKey().getValue().toString();
        PlayerEntity target = null;
        for (PlayerEntity p : world.getPlayers()) {
            if (p == player) continue;
            if (name.isEmpty() || p.getName().getString().equalsIgnoreCase(name)) {
                target = p;
                break;
            }
        }
        if (target != null) {
            lastFollowPos = target.getPos();
            lastFollowDim = curDim;
            followLostTicks = 0;
            double dist = player.distanceTo(target);
            if (dist > targetRadius) {
                navigateTowards(client, player, world, target.getX(), target.getY(), target.getZ(), targetRadius, true, dist > 6.0);
            } else {
                PathHelper.releaseMovementKeys(client);
                PathHelper.lookAt(player, target.getX(), target.getEyeY(), target.getZ(), 15.0f);
            }
            return;
        }

        // Briefly retain last visible same-dimension position (up to 5s) when player temporarily leaves tracking range
        if (lastFollowPos != null && curDim.equals(lastFollowDim) && followLostTicks < 100) {
            followLostTicks++;
            if (PathFinder.isWithinArrival(
                    player.getX(), player.getY(), player.getZ(),
                    lastFollowPos.x, lastFollowPos.y, lastFollowPos.z, targetRadius, true)) {
                PathHelper.releaseMovementKeys(client);
            } else {
                navigateTowards(client, player, world, lastFollowPos.x, lastFollowPos.y, lastFollowPos.z, targetRadius, true, true);
            }
            return;
        }

        PathHelper.releaseMovementKeys(client);
        finish("failed", "Player not visible nearby: " + name);
    }

    private void tickMine(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (pickupWaitTicks > 0) {
            pickupWaitTicks--;
            // After 10+ ticks (500ms+), check if server reverted the block break due to spawn/claim protection
            if (pickupWaitTicks <= 6 && miningPos != null && expectedBrokenBlock != null) {
                BlockState after = world.getBlockState(miningPos);
                if (!after.isAir() && after.isOf(expectedBrokenBlock)) {
                    markProtectedBlock(miningPos);
                    PathHelper.releaseAllKeys(client);
                    finish("failed", "SPAWN_PROTECTED: Cannot break "
                            + Registries.BLOCK.getId(expectedBrokenBlock).getPath()
                            + " at " + miningPos.toShortString()
                            + " (protected area). Explore AWAY_SPAWN 30+ blocks!");
                    return;
                }
            }
            if (miningPos != null) {
                double dist = player.getPos().distanceTo(Vec3d.ofCenter(miningPos));
                if (dist > 1.2) {
                    navigateTowards(client, player, world, miningPos.getX() + 0.5, miningPos.getY(), miningPos.getZ() + 0.5, 1.0, true, false);
                } else {
                    PathHelper.releaseMovementKeys(client);
                }
            }
            if (pickupWaitTicks == 0) {
                expectedBrokenBlock = null;
                miningStandPos = null;
                if ("gather".equals(actionType) && gatherRemaining > 0) {
                    String kw = getStr(params, "block", "log");
                    miningPos = findNearestBlock(player, world, kw, 22);
                    if (miningPos == null && isStoneKeyword(kw)) {
                        miningPos = findSoilCoveringShallowStone(player, world);
                    }
                    mineStarted = false;
                    mineProgress = 0.0f;
                    currentPath = null;
                    consecutiveNoPathCount = 0;
                    if (miningPos == null) {
                        PathHelper.releaseAllKeys(client);
                        finish("completed", "Gathered available blocks; no more nearby");
                        return;
                    }
                } else {
                    PathHelper.releaseAllKeys(client);
                    finish("completed", "Mined block(s) successfully");
                    return;
                }
            }
            return;
        }

        if (miningPos == null) {
            finish("failed", "No block target");
            return;
        }

        BlockState state = world.getBlockState(miningPos);
        if (state.isAir() || state.isOf(Blocks.WATER) || state.isOf(Blocks.LAVA)) {
            mineStarted = false;
            mineProgress = 0.0f;
            if ("gather".equals(actionType)) {
                gatherRemaining--;
            }
            pickupWaitTicks = 16;
            return;
        }

        Vec3d center = Vec3d.ofCenter(miningPos);
        double dist = player.getEyePos().distanceTo(center);
        Direction visibleFace = (dist <= 4.35) ? getVisibleFaceToBlock(world, player, miningPos) : null;
        if (dist > 4.2 || visibleFace == null) {
            if (mineStarted && player.networkHandler != null) {
                player.networkHandler.sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, miningPos, mineFace));
                mineStarted = false;
                mineProgress = 0.0f;
            }
            if (tickSafeUnstickStrafe(client, player, world)) {
                return;
            }

            // Pick a standable vantage cell with clear line-of-sight to miningPos
            if (miningStandPos == null || ticksElapsed % 40 == 0) {
                miningStandPos = findBestStandPosForBlock(world, player, miningPos);
            }
            double navX = miningStandPos != null ? (miningStandPos.getX() + 0.5) : center.x;
            double navY = miningStandPos != null ? miningStandPos.getY() : center.y;
            double navZ = miningStandPos != null ? (miningStandPos.getZ() + 0.5) : center.z;
            double navStop = miningStandPos != null ? 0.9 : 1.6;

            boolean ok = navigateTowards(client, player, world, navX, navY, navZ, navStop, true, true);
            if (!ok) {
                PathHelper.releaseMovementKeys(client);
                markUnreachableBlock(miningPos);
                finish("stuck", "No walkable/visible path to block at " + miningPos.toShortString());
                return;
            }
            if (checkStuck(client, player, world, navX, navY, navZ)) {
                PathHelper.releaseMovementKeys(client);
                markUnreachableBlock(miningPos);
                finish("stuck", "Cannot reach or see block at " + miningPos.toShortString());
            }
            return;
        }

        // In reach with confirmed line-of-sight: stop moving, select best tool, look at block, break with survival packets
        PathHelper.releaseMovementKeys(client);
        selectBestToolForBlock(client, player, state);
        PathHelper.lookAt(player, center.x, center.y, center.z, 35.0f);

        if (player.networkHandler == null) return;

        if (!mineStarted) {
            mineFace = visibleFace;
            mineStarted = true;
            mineProgress = 0.0f;
            player.networkHandler.sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, miningPos, mineFace));
            player.swingHand(Hand.MAIN_HAND);
        }

        float delta = state.calcBlockBreakingDelta(player, world, miningPos);
        if (delta <= 0f) {
            player.networkHandler.sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, miningPos, mineFace));
            mineStarted = false;
            finish("failed", "Block is unbreakable: " + Registries.BLOCK.getId(state.getBlock()));
            return;
        }

        mineProgress += delta;
        player.swingHand(Hand.MAIN_HAND);

        if (mineProgress >= 1.0f) {
            this.expectedBrokenBlock = state.getBlock();
            player.networkHandler.sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, miningPos, mineFace));
            if (client.interactionManager != null) {
                client.interactionManager.breakBlock(miningPos);
            }
            mineStarted = false;
            mineProgress = 0.0f;
            if ("gather".equals(actionType)) {
                gatherTotalBroken++;
                String kw = getStr(params, "block", "log");
                String brokenId = Registries.BLOCK.getId(state.getBlock()).toString();
                if (matchesBlockKeyword(brokenId, kw, true) || gatherTotalBroken >= 10) {
                    gatherRemaining--;
                }
            }
            pickupWaitTicks = 16;
        }
    }

    private void tickAttack(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        int entityId = getInt(params, "entityId", -1);
        String kw = getStr(params, "target", "").toLowerCase();

        Entity target = null;
        if (entityId >= 0) {
            target = world.getEntityById(entityId);
        }
        if (target == null || !target.isAlive()) {
            Box box = player.getBoundingBox().expand(20);
            List<Entity> candidates = world.getOtherEntities(player, box, e -> {
                if (!(e instanceof LivingEntity) || !e.isAlive()) return false;
                if (e instanceof PlayerEntity) return false; // never randomly attack real players unless explicit entityId
                if (kw.isEmpty()) return e instanceof HostileEntity;
                String typeId = Registries.ENTITY_TYPE.getId(e.getType()).toString().toLowerCase();
                String name = e.getName().getString().toLowerCase();
                return typeId.contains(kw) || name.contains(kw);
            });
            candidates.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(player)));
            if (!candidates.isEmpty()) {
                target = candidates.get(0);
            }
        }

        if (target == null || !target.isAlive()) {
            PathHelper.releaseMovementKeys(client);
            finish("completed", "Target defeated or gone");
            return;
        }

        selectBestWeapon(client, player);
        double dist = player.distanceTo(target);
        PathHelper.lookAt(player, target.getX(), target.getBodyY(0.6), target.getZ(), 35.0f);

        if (dist > 3.1) {
            navigateTowards(client, player, world, target.getX(), target.getY(), target.getZ(), 2.6, true, true);
        } else {
            PathHelper.releaseMovementKeys(client);
            if (player.getAttackCooldownProgress(0.5f) >= 0.9f && client.interactionManager != null) {
                client.interactionManager.attackEntity(player, target);
                player.swingHand(Hand.MAIN_HAND);
            }
        }
    }

    private void tickEat(MinecraftClient client, ClientPlayerEntity player) {
        PathHelper.releaseMovementKeys(client);
        client.options.useKey.setPressed(true);
        if (player.getHungerManager().getFoodLevel() > initialFoodLevel || player.getHungerManager().getFoodLevel() >= 20) {
            client.options.useKey.setPressed(false);
            finish("completed", "Finished eating, food=" + player.getHungerManager().getFoodLevel());
        }
    }

    private void tickInteractBlock(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (miningPos == null) {
            finish("failed", "No block pos");
            return;
        }

        if (craftStage == 0) {
            Vec3d center = Vec3d.ofCenter(miningPos);
            if (player.getEyePos().distanceTo(center) > 4.2) {
                boolean ok = navigateTowards(client, player, world, center.x, center.y, center.z, 2.0, true, false);
                if (!ok || checkStuck(client, player, world, center.x, center.y, center.z)) {
                    PathHelper.releaseMovementKeys(client);
                    markUnreachableBlock(miningPos);
                    finish("stuck", "Cannot reach block at " + miningPos.toShortString());
                }
                return;
            }
            PathHelper.releaseMovementKeys(client);
            PathHelper.lookAt(player, center.x, center.y, center.z, 35.0f);
            String blockId = Registries.BLOCK.getId(world.getBlockState(miningPos).getBlock()).toString().toLowerCase();
            Direction face = getBestFace(player.getEyePos(), miningPos);
            BlockHitResult hit = new BlockHitResult(center, face, miningPos, false);
            if (client.interactionManager != null) {
                client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
                player.swingHand(Hand.MAIN_HAND);
            }
            if (blockId.contains("chest") || blockId.contains("barrel") || blockId.contains("shulker_box")) {
                craftStage = 1;
                craftWaitTicks = 0;
                return;
            }
            finish("completed", "Interacted with block at " + miningPos.toShortString());
            return;
        }

        // Stage 1: wait for container screen & slots sync, summarize up to 8 stacks, then close screen so player isn't frozen
        craftWaitTicks++;
        if (player.currentScreenHandler instanceof GenericContainerScreenHandler handler && craftWaitTicks >= 5) {
            int containerSlots = handler.getRows() * 9;
            StringBuilder summary = new StringBuilder();
            int shown = 0;
            for (int s = 0; s < containerSlots && s < handler.slots.size(); s++) {
                ItemStack st = handler.getSlot(s).getStack();
                if (st.isEmpty()) continue;
                if (shown > 0) summary.append(", ");
                summary.append(Registries.ITEM.getId(st.getItem()).getPath()).append("x").append(st.getCount());
                shown++;
                if (shown >= 8) break;
            }
            player.closeHandledScreen();
            client.setScreen(null);
            finish("completed", "Inspected container (closed): " + (shown > 0 ? summary.toString() : "empty"));
            return;
        }
        if (craftWaitTicks > 20) {
            closeContainerScreenForce(client);
            finish("completed", "Interacted with container at " + miningPos.toShortString());
        }
    }

    private void handlePlaceBlock(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, JsonObject p) {
        String itemKw = getStr(p, "item", "");
        int slot = findItemSlot(player, itemKw);
        if (slot < 0) {
            finish("failed", "Block item not found in inventory: " + itemKw);
            return;
        }
        moveSlotToHotbarAndSelect(client, player, slot);

        BlockPos targetPos;
        if (p.has("x") && p.has("y") && p.has("z")) {
            targetPos = new BlockPos(getInt(p, "x", 0), getInt(p, "y", 0), getInt(p, "z", 0));
        } else {
            double rad = Math.toRadians(player.getYaw());
            targetPos = BlockPos.ofFloored(player.getX() - Math.sin(rad) * 2.0, player.getY(), player.getZ() + Math.cos(rad) * 2.0);
        }

        // Find a solid adjacent support block
        for (Direction dir : Direction.values()) {
            BlockPos neighbor = targetPos.offset(dir);
            if (!world.getBlockState(neighbor).isAir() && !world.getBlockState(neighbor).isReplaceable()) {
                Direction placeFace = dir.getOpposite();
                Vec3d hitPos = Vec3d.ofCenter(neighbor).add(placeFace.getOffsetX() * 0.5, placeFace.getOffsetY() * 0.5, placeFace.getOffsetZ() * 0.5);
                PathHelper.lookAt(player, hitPos.x, hitPos.y, hitPos.z, 90.0f);
                if (client.interactionManager != null) {
                    client.interactionManager.interactBlock(player, Hand.MAIN_HAND, new BlockHitResult(hitPos, placeFace, neighbor, false));
                    player.swingHand(Hand.MAIN_HAND);
                }
                this.miningPos = targetPos;
                this.craftWaitTicks = 0;
                this.maxTicks = 20;
                this.actionDesc = "place_block(" + itemKw + ")";
                return;
            }
        }
        finish("failed", "No solid neighbor face to place block at " + targetPos.toShortString());
    }

    private void tickPlaceBlock(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (miningPos == null) {
            finish("failed", "No target position for place_block");
            return;
        }
        craftWaitTicks++;
        if (craftWaitTicks < 8) return;

        BlockState placed = world.getBlockState(miningPos);
        if (placed.isAir() || placed.isOf(Blocks.WATER) || placed.isOf(Blocks.LAVA)) {
            markProtectedBlock(miningPos);
            finish("failed", "SPAWN_PROTECTED: Cannot place block at " + miningPos.toShortString()
                    + " (protected area). Explore AWAY_SPAWN 30+ blocks!");
        } else {
            finish("completed", "Placed " + getStr(params, "item", "") + " at " + miningPos.toShortString());
        }
    }

    private void tickCraft(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (pendingRecipe == null) {
            finish("failed", "No recipe");
            return;
        }
        CraftingRecipe recipe = pendingRecipe.value();
        boolean needsTable = !recipe.fits(2, 2);

        if (craftStage == 0) {
            if (needsTable) {
                if (!(player.currentScreenHandler instanceof CraftingScreenHandler)) {
                    BlockPos tablePos = findNearestBlock(player, world, "crafting_table", 20);
                    if (tablePos == null) {
                        finish("failed", "Recipe requires a crafting_table nearby (within 20 blocks)");
                        return;
                    }
                    Vec3d center = Vec3d.ofCenter(tablePos);
                    if (player.getEyePos().distanceTo(center) > 4.2) {
                        boolean ok = navigateTowards(client, player, world, center.x, center.y, center.z, 2.0, true, false);
                        if (!ok || checkStuck(client, player, world, center.x, center.y, center.z)) {
                            PathHelper.releaseMovementKeys(client);
                            markUnreachableBlock(tablePos);
                            finish("stuck", "Cannot reach crafting_table at " + tablePos.toShortString());
                        }
                        return;
                    }
                    PathHelper.releaseMovementKeys(client);
                    PathHelper.lookAt(player, center.x, center.y, center.z, 35.0f);
                    if (client.interactionManager != null) {
                        client.interactionManager.interactBlock(player, Hand.MAIN_HAND,
                                new BlockHitResult(center, Direction.UP, tablePos, false));
                    }
                    craftStage = 1;
                    craftWaitTicks = 0;
                    return;
                }
            }
            craftStage = 2;
            return;
        }

        if (craftStage == 1) {
            craftWaitTicks++;
            if (player.currentScreenHandler instanceof CraftingScreenHandler ch) {
                // Wait until server InventoryS2CPacket populates slots 10..45 (or 6 ticks elapsed)
                boolean hasSyncedItems = false;
                for (int s = 10; s < Math.min(46, ch.slots.size()); s++) {
                    if (!ch.getSlot(s).getStack().isEmpty()) {
                        hasSyncedItems = true;
                        break;
                    }
                }
                if (hasSyncedItems || craftWaitTicks >= 8) {
                    craftStage = 2;
                    craftWaitTicks = 0;
                }
            } else if (craftWaitTicks > 35) {
                finish("failed", "Crafting table screen did not open");
            }
            return;
        }

        ScreenHandler handler = player.currentScreenHandler;
        int gridWidth = (handler instanceof CraftingScreenHandler) ? 3 : 2;
        int gridSize = gridWidth * gridWidth;
        int invStartSlot = (handler instanceof CraftingScreenHandler) ? 10 : 9;
        int invEndSlot = (handler instanceof CraftingScreenHandler) ? 46 : 45; // exclude offhand slot 45 in PlayerScreenHandler

        if (needsTable && !(handler instanceof CraftingScreenHandler)) {
            finish("failed", "Crafting table screen closed unexpectedly");
            return;
        }

        // Stage 2: clear leftover grid items, place ingredients, then wait for server output slot sync
        if (craftStage == 2) {
            clearCraftingGrid(client, player, handler, gridSize);

            List<Ingredient> ingredients = recipe.getIngredients();
            int recipeWidth = (recipe instanceof ShapedRecipe shaped) ? shaped.getWidth() : gridWidth;

            for (int idx = 0; idx < ingredients.size(); idx++) {
                Ingredient ing = ingredients.get(idx);
                if (ing.isEmpty()) continue;

                int row = idx / recipeWidth;
                int col = idx % recipeWidth;
                int gridSlot = 1 + row * gridWidth + col;

                int sourceHandlerSlot = findMatchingSlotInHandler(handler, invStartSlot, invEndSlot, ing);
                if (sourceHandlerSlot < 0) {
                    clearCraftingGrid(client, player, handler, gridSize);
                    closeCraftingScreen(client, player);
                    finish("failed", "Missing required crafting ingredients");
                    return;
                }

                if (client.interactionManager != null) {
                    // Pick up stack, right-click 1 item into grid slot, put remainder back
                    client.interactionManager.clickSlot(handler.syncId, sourceHandlerSlot, 0, SlotActionType.PICKUP, player);
                    client.interactionManager.clickSlot(handler.syncId, gridSlot, 1, SlotActionType.PICKUP, player);
                    if (!handler.getCursorStack().isEmpty()) {
                        client.interactionManager.clickSlot(handler.syncId, sourceHandlerSlot, 0, SlotActionType.PICKUP, player);
                    }
                }
            }

            craftStage = 3;
            craftWaitTicks = 0;
            return;
        }

        // Stage 3: wait for multiplayer server to populate output slot 0, then QUICK_MOVE it to inventory
        if (craftStage == 3) {
            craftWaitTicks++;
            ItemStack resultStack = handler.getSlot(0).getStack();
            if (resultStack.isEmpty()) {
                if (craftWaitTicks >= 15) {
                    clearCraftingGrid(client, player, handler, gridSize);
                    closeCraftingScreen(client, player);
                    finish("failed", "Server did not produce crafting output for " + getStr(params, "item", ""));
                }
                return;
            }

            if (client.interactionManager != null) {
                client.interactionManager.clickSlot(handler.syncId, 0, 0, SlotActionType.QUICK_MOVE, player);
            }

            craftRemaining--;
            if (craftRemaining <= 0) {
                clearCraftingGrid(client, player, handler, gridSize);
                closeCraftingScreen(client, player);
                finish("completed", "Crafted " + getStr(params, "item", ""));
            } else {
                craftStage = 2;
                craftWaitTicks = 0;
            }
        }
    }

    private void clearCraftingGrid(MinecraftClient client, ClientPlayerEntity player, ScreenHandler handler, int gridSize) {
        if (client.interactionManager == null) return;
        for (int s = 1; s <= gridSize; s++) {
            if (!handler.getSlot(s).getStack().isEmpty()) {
                client.interactionManager.clickSlot(handler.syncId, s, 0, SlotActionType.QUICK_MOVE, player);
            }
        }
    }

    private void closeCraftingScreen(MinecraftClient client, ClientPlayerEntity player) {
        if (player.currentScreenHandler instanceof CraftingScreenHandler) {
            player.closeHandledScreen();
            client.setScreen(null);
        }
    }

    private int findMatchingSlotInHandler(ScreenHandler handler, int startIdx, int endIdx, Ingredient ing) {
        int limit = Math.min(endIdx, handler.slots.size());
        for (int i = startIdx; i < limit; i++) {
            ItemStack stack = handler.slots.get(i).getStack();
            if (!stack.isEmpty() && ing.test(stack)) {
                return i;
            }
        }
        return -1;
    }

    private boolean playerHasIngredients(ClientPlayerEntity player, CraftingRecipe recipe) {
        // Count available stacks in a shallow copy array
        int[] counts = new int[36];
        for (int i = 0; i < 36; i++) {
            counts[i] = player.getInventory().main.get(i).getCount();
        }
        for (Ingredient ing : recipe.getIngredients()) {
            if (ing.isEmpty()) continue;
            boolean matched = false;
            for (int i = 0; i < 36; i++) {
                if (counts[i] > 0 && ing.test(player.getInventory().main.get(i))) {
                    counts[i]--;
                    matched = true;
                    break;
                }
            }
            if (!matched) return false;
        }
        return true;
    }

    private RecipeEntry<CraftingRecipe> findCraftingRecipe(ClientWorld world, ClientPlayerEntity player, String outKeyword) {
        String kw = outKeyword.toLowerCase();
        List<RecipeEntry<CraftingRecipe>> all = world.getRecipeManager().listAllOfType(RecipeType.CRAFTING);
        RecipeEntry<CraftingRecipe> exactFallback = null;
        RecipeEntry<CraftingRecipe> partialCraftable = null;
        RecipeEntry<CraftingRecipe> partialFallback = null;

        // If AI says "oak_planks" while holding spruce/birch log, also allow generic "_planks" match
        boolean wantsPlanks = kw.endsWith("_planks") || kw.equals("planks");

        for (RecipeEntry<CraftingRecipe> entry : all) {
            ItemStack out = entry.value().getResult(world.getRegistryManager());
            if (out.isEmpty()) continue;
            String id = Registries.ITEM.getId(out.getItem()).toString().toLowerCase();
            boolean craftable = playerHasIngredients(player, entry.value());

            if (id.equals(kw) || id.equals("minecraft:" + kw)) {
                if (craftable) return entry;
                if (exactFallback == null) exactFallback = entry;
            } else if (id.contains(kw) || (wantsPlanks && id.endsWith("_planks"))) {
                if (craftable && partialCraftable == null) partialCraftable = entry;
                if (partialFallback == null) partialFallback = entry;
            }
        }
        if (partialCraftable != null) return partialCraftable;
        if (exactFallback != null) return exactFallback;
        return partialFallback;
    }

    private int handleEquipArmor(MinecraftClient client, ClientPlayerEntity player) {
        if (client.interactionManager == null || player.playerScreenHandler == null) return 0;
        int equipped = 0;
        ScreenHandler handler = player.playerScreenHandler;
        // Slots 9..44 are main inventory + hotbar in PlayerScreenHandler
        for (int s = 9; s < 45 && s < handler.slots.size(); s++) {
            ItemStack stack = handler.getSlot(s).getStack();
            if (stack.isEmpty() || !(stack.getItem() instanceof ArmorItem armor)) continue;
            int armorSlotIdx = 8 - armor.getSlotType().getEntitySlotId(); // 5=head,6=chest,7=legs,8=feet
            ItemStack worn = handler.getSlot(armorSlotIdx).getStack();
            if (worn.isEmpty() || (worn.getItem() instanceof ArmorItem wornArmor && armor.getProtection() > wornArmor.getProtection())) {
                client.interactionManager.clickSlot(handler.syncId, s, 0, SlotActionType.QUICK_MOVE, player);
                equipped++;
            }
        }
        return equipped;
    }

    private void tickSmelt(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (miningPos == null) {
            finish("failed", "No furnace target");
            return;
        }
        if (craftStage == 0) {
            Vec3d center = Vec3d.ofCenter(miningPos);
            if (player.getEyePos().distanceTo(center) > 4.2) {
                boolean ok = navigateTowards(client, player, world, center.x, center.y, center.z, 2.0, true, false);
                if (!ok || checkStuck(client, player, world, center.x, center.y, center.z)) {
                    PathHelper.releaseMovementKeys(client);
                    markUnreachableBlock(miningPos);
                    finish("stuck", "Cannot reach furnace at " + miningPos.toShortString());
                }
                return;
            }
            PathHelper.releaseMovementKeys(client);
            PathHelper.lookAt(player, center.x, center.y, center.z, 35.0f);
            if (client.interactionManager != null) {
                client.interactionManager.interactBlock(player, Hand.MAIN_HAND,
                        new BlockHitResult(center, Direction.UP, miningPos, false));
            }
            craftStage = 1;
            craftWaitTicks = 0;
            return;
        }
        if (craftStage == 1) {
            craftWaitTicks++;
            if (player.currentScreenHandler instanceof AbstractFurnaceScreenHandler && craftWaitTicks >= 5) {
                craftStage = 2;
                craftWaitTicks = 0;
            } else if (craftWaitTicks > 35) {
                closeContainerScreenForce(client);
                finish("failed", "Furnace screen did not open");
            }
            return;
        }
        if (!(player.currentScreenHandler instanceof AbstractFurnaceScreenHandler handler)) {
            finish("failed", "Furnace closed unexpectedly");
            return;
        }

        StringBuilder summary = new StringBuilder();
        if (client.interactionManager != null) {
            // 1. Always collect any finished smelted output in slot 2
            ItemStack out = handler.getSlot(2).getStack();
            if (!out.isEmpty()) {
                summary.append("took ").append(out.getCount()).append("x ").append(Registries.ITEM.getId(out.getItem()).getPath()).append("; ");
                client.interactionManager.clickSlot(handler.syncId, 2, 0, SlotActionType.QUICK_MOVE, player);
            }

            // 2. Insert input item into slot 0 if specified
            String inputKw = getStr(params, "input", "").toLowerCase();
            if (!inputKw.isEmpty()) {
                int src = findSlotByKeyword(handler, 3, handler.slots.size(), inputKw);
                if (src >= 0) {
                    client.interactionManager.clickSlot(handler.syncId, src, 0, SlotActionType.PICKUP, player);
                    client.interactionManager.clickSlot(handler.syncId, 0, 0, SlotActionType.PICKUP, player);
                    if (!handler.getCursorStack().isEmpty()) {
                        client.interactionManager.clickSlot(handler.syncId, src, 0, SlotActionType.PICKUP, player);
                    }
                    summary.append("loaded input ").append(inputKw).append("; ");
                }
            }

            // 3. Insert fuel into slot 1 if empty or specified
            String fuelKw = getStr(params, "fuel", "").toLowerCase();
            if (handler.getSlot(1).getStack().isEmpty() || !fuelKw.isEmpty()) {
                int fuelSlot = !fuelKw.isEmpty()
                        ? findSlotByKeyword(handler, 3, handler.slots.size(), fuelKw)
                        : findFuelSlot(handler, 3, handler.slots.size());
                if (fuelSlot >= 0) {
                    client.interactionManager.clickSlot(handler.syncId, fuelSlot, 0, SlotActionType.PICKUP, player);
                    client.interactionManager.clickSlot(handler.syncId, 1, 0, SlotActionType.PICKUP, player);
                    if (!handler.getCursorStack().isEmpty()) {
                        client.interactionManager.clickSlot(handler.syncId, fuelSlot, 0, SlotActionType.PICKUP, player);
                    }
                    summary.append("loaded fuel");
                }
            }
        }
        player.closeHandledScreen();
        client.setScreen(null);
        finish("completed", summary.length() > 0 ? summary.toString() : "Checked furnace");
    }

    private void tickContainer(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (miningPos == null) {
            finish("failed", "No chest target");
            return;
        }
        if (craftStage == 0) {
            Vec3d center = Vec3d.ofCenter(miningPos);
            if (player.getEyePos().distanceTo(center) > 4.2) {
                boolean ok = navigateTowards(client, player, world, center.x, center.y, center.z, 2.0, true, false);
                if (!ok || checkStuck(client, player, world, center.x, center.y, center.z)) {
                    PathHelper.releaseMovementKeys(client);
                    markUnreachableBlock(miningPos);
                    finish("stuck", "Cannot reach container at " + miningPos.toShortString());
                }
                return;
            }
            PathHelper.releaseMovementKeys(client);
            PathHelper.lookAt(player, center.x, center.y, center.z, 35.0f);
            if (client.interactionManager != null) {
                client.interactionManager.interactBlock(player, Hand.MAIN_HAND,
                        new BlockHitResult(center, Direction.UP, miningPos, false));
            }
            craftStage = 1;
            craftWaitTicks = 0;
            return;
        }
        if (craftStage == 1) {
            craftWaitTicks++;
            if (player.currentScreenHandler instanceof GenericContainerScreenHandler && craftWaitTicks >= 5) {
                craftStage = 2;
                craftWaitTicks = 0;
            } else if (craftWaitTicks > 35) {
                closeContainerScreenForce(client);
                finish("failed", "Container screen did not open");
            }
            return;
        }
        if (!(player.currentScreenHandler instanceof GenericContainerScreenHandler handler)) {
            finish("failed", "Container closed unexpectedly");
            return;
        }

        int containerSlots = handler.getRows() * 9;
        String kw = getStr(params, "item", "").toLowerCase();
        int moved = 0;
        if (client.interactionManager != null) {
            if ("store_items".equals(actionType)) {
                for (int s = containerSlots; s < handler.slots.size(); s++) {
                    ItemStack st = handler.getSlot(s).getStack();
                    if (st.isEmpty()) continue;
                    String id = Registries.ITEM.getId(st.getItem()).toString().toLowerCase();
                    if (kw.isEmpty() || id.contains(kw)) {
                        client.interactionManager.clickSlot(handler.syncId, s, 0, SlotActionType.QUICK_MOVE, player);
                        moved++;
                        if (moved >= 6) break;
                    }
                }
            } else {
                for (int s = 0; s < containerSlots; s++) {
                    ItemStack st = handler.getSlot(s).getStack();
                    if (st.isEmpty()) continue;
                    String id = Registries.ITEM.getId(st.getItem()).toString().toLowerCase();
                    if (kw.isEmpty() || id.contains(kw)) {
                        client.interactionManager.clickSlot(handler.syncId, s, 0, SlotActionType.QUICK_MOVE, player);
                        moved++;
                        if (moved >= 6) break;
                    }
                }
            }
        }
        player.closeHandledScreen();
        client.setScreen(null);
        finish("completed", actionType + " moved " + moved + " stack(s)");
    }

    private void tickPickupItems(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        List<Entity> drops = world.getOtherEntities(player, player.getBoundingBox().expand(14),
                e -> e instanceof ItemEntity && e.isAlive());
        if (drops.isEmpty()) {
            PathHelper.releaseMovementKeys(client);
            finish("completed", "Picked up nearby items");
            return;
        }
        drops.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(player)));
        Entity item = drops.get(0);
        navigateTowards(client, player, world, item.getX(), item.getY(), item.getZ(), 0.8, true, true);
    }

    private void tickJump(MinecraftClient client, ClientPlayerEntity player) {
        PathHelper.releaseMovementKeys(client);
        if (player.isOnGround() && gatherRemaining > 0) {
            client.options.jumpKey.setPressed(true);
            gatherRemaining--;
        } else if (gatherRemaining <= 0 && player.isOnGround() && ticksElapsed > 8) {
            client.options.jumpKey.setPressed(false);
            finish("completed", "Jumped");
        }
    }

    private void tickPillarUp(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        PathHelper.releaseMovementKeys(client);
        // Clear low ceiling overhead first so pillar_up never bonks its head forever inside a cave/tunnel!
        BlockPos overhead = player.getBlockPos().up(2);
        if (!world.getBlockState(overhead).getCollisionShape(world, overhead).isEmpty()) {
            if (clearedInActionCount < 6 && isSafelyClearableBlock(player, world, overhead)) {
                startClearingBlock(overhead);
                return;
            }
            finish("failed", "Ceiling blocked above head at " + overhead.toShortString());
            return;
        }
        int blockSlot = findSolidBuildingBlockSlot(player);
        if (blockSlot < 0) {
            finish("failed", "No solid building blocks (cobblestone/dirt/planks) to pillar up");
            return;
        }
        moveSlotToHotbarAndSelect(client, player, blockSlot);
        player.setPitch(88.0f);

        if (craftStage == 0) {
            if (player.isOnGround()) {
                client.options.jumpKey.setPressed(true);
                craftStage = 1;
            }
        } else {
            client.options.jumpKey.setPressed(false);
            BlockPos below = player.getBlockPos().down();
            if (world.getBlockState(below).isAir() || world.getBlockState(below).isReplaceable()) {
                BlockPos support = below.down();
                if (!world.getBlockState(support).isAir() && client.interactionManager != null) {
                    Vec3d hit = Vec3d.ofCenter(support).add(0, 0.5, 0);
                    client.interactionManager.interactBlock(player, Hand.MAIN_HAND,
                            new BlockHitResult(hit, Direction.UP, support, false));
                    player.swingHand(Hand.MAIN_HAND);
                    gatherRemaining--;
                    if (gatherRemaining <= 0) {
                        finish("completed", "Pillared up");
                        return;
                    }
                    craftStage = 0;
                }
            }
        }
    }

    private int findSlotByKeyword(ScreenHandler handler, int start, int end, String kw) {
        int lim = Math.min(end, handler.slots.size());
        for (int i = start; i < lim; i++) {
            ItemStack s = handler.getSlot(i).getStack();
            if (s.isEmpty()) continue;
            if (Registries.ITEM.getId(s.getItem()).toString().toLowerCase().contains(kw)) {
                return i;
            }
        }
        return -1;
    }

    private int findFuelSlot(ScreenHandler handler, int start, int end) {
        String[] preferred = {"coal", "charcoal", "blaze_rod", "_planks", "_log", "stick"};
        for (String p : preferred) {
            int idx = findSlotByKeyword(handler, start, end, p);
            if (idx >= 0) return idx;
        }
        return -1;
    }

    private int findSolidBuildingBlockSlot(ClientPlayerEntity player) {
        String[] preferred = {"cobblestone", "dirt", "netherrack", "stone", "_planks"};
        for (String kw : preferred) {
            int s = findItemSlot(player, kw);
            if (s >= 0 && player.getInventory().main.get(s).getItem() instanceof BlockItem) return s;
        }
        for (int i = 0; i < 36; i++) {
            ItemStack s = player.getInventory().main.get(i);
            if (!s.isEmpty() && s.getItem() instanceof BlockItem) return i;
        }
        return -1;
    }

    private void handleChat(ClientPlayerEntity player, String id, String rawMsg) {
        if (rawMsg == null || rawMsg.isBlank()) {
            emitActionResult(id, "chat", "failed", "Empty message");
            return;
        }
        String msg = rawMsg.trim().replace("\n", " ").replace("\r", " ");
        // Strictly forbid slash commands: real player survival only, no OP/command interface!
        if (msg.startsWith("/")) {
            emitActionResult(id, "chat", "rejected", "Slash commands are forbidden");
            return;
        }
        if (msg.length() > 220) {
            msg = msg.substring(0, 220);
        }
        if (player.networkHandler != null) {
            player.networkHandler.sendChatMessage(msg);
            emitActionResult(id, "chat", "completed", msg);
        } else {
            emitActionResult(id, "chat", "failed", "No network handler");
        }
    }

    private boolean navigateTowards(
            MinecraftClient client,
            ClientPlayerEntity player,
            ClientWorld world,
            double tx,
            double ty,
            double tz,
            double stopRadius,
            boolean checkY,
            boolean sprint
    ) {
        repathTicks--;
        BlockPos goalPos = BlockPos.ofFloored(tx, ty, tz);

        boolean drifted = currentPath != null && pathIndex < currentPath.size()
                && Math.hypot(
                        player.getX() - (currentPath.get(pathIndex).getX() + 0.5),
                        player.getZ() - (currentPath.get(pathIndex).getZ() + 0.5)) > 3.2;
        boolean goalMoved = lastPathGoal == null || !lastPathGoal.isWithinDistance(goalPos, 2.0);
        boolean exhausted = currentPath == null || pathIndex >= currentPath.size();

        boolean shouldRepath;
        if (currentPathStatus == PathFinder.PathStatus.NONE && exhausted) {
            // Backoff on empty path so we don't thrash A* every tick
            shouldRepath = repathTicks <= 0 || goalMoved;
        } else {
            shouldRepath = exhausted || (goalMoved && repathTicks <= 0) || repathTicks <= -40 || drifted;
        }

        if (shouldRepath) {
            PathFinder.PathResult res = PathFinder.findPath(
                    world, player.getBlockPos(), goalPos, stopRadius, checkY, 1500, localStuckPenalties, localStuckEdges);
            currentPathStatus = res.status();
            currentPath = res.waypoints();
            pathIndex = 0;
            lastPathGoal = goalPos;

            if (currentPathStatus == PathFinder.PathStatus.NONE) {
                PathHelper.releaseMovementKeys(client);
                if (clearedInActionCount < 6) {
                    BlockPos obs = findObstructionToClear(player, world, tx, ty, tz);
                    if (obs != null) {
                        startClearingBlock(obs);
                        return true;
                    }
                }
                consecutiveNoPathCount++;
                repathTicks = Math.min(60, 20 * consecutiveNoPathCount);
                return consecutiveNoPathCount < 2;
            } else {
                consecutiveNoPathCount = 0;
                repathTicks = 20;
            }
        }

        while (currentPath != null && pathIndex < currentPath.size()) {
            BlockPos wp = currentPath.get(pathIndex);
            if (Math.hypot(player.getX() - (wp.getX() + 0.5), player.getZ() - (wp.getZ() + 0.5)) < 0.55
                    && Math.abs(player.getY() - wp.getY()) < 1.4) {
                pathIndex++;
            } else {
                break;
            }
        }

        if (currentPath != null && pathIndex < currentPath.size()) {
            BlockPos wp = currentPath.get(pathIndex);
            double wpY = PathFinder.getStandableFloorY(world, wp);
            if (Double.isNaN(wpY)) wpY = wp.getY();
            PathHelper.steerTowards(client, wp.getX() + 0.5, wpY, wp.getZ() + 0.5, sprint);
            return true;
        }

        // Only walk directly to final coordinate if A* confirmed COMPLETE arrival within stopRadius;
        // NEVER blindly walk into walls or ravines on NONE/PARTIAL!
        if (currentPathStatus == PathFinder.PathStatus.COMPLETE) {
            if (!PathFinder.isWithinArrival(player.getX(), player.getY(), player.getZ(), tx, ty, tz, stopRadius, checkY)) {
                PathHelper.steerTowards(client, tx, ty, tz, sprint);
            } else {
                PathHelper.releaseMovementKeys(client);
            }
            return true;
        }

        PathHelper.releaseMovementKeys(client);
        return consecutiveNoPathCount < 2;
    }

    private boolean checkStuck(
            MinecraftClient client,
            ClientPlayerEntity player,
            ClientWorld world,
            double goalX,
            double goalY,
            double goalZ
    ) {
        if (ticksElapsed % 20 == 0) {
            Vec3d now = player.getPos();
            double goalDist = Math.hypot(goalX - now.x, goalZ - now.z) + Math.abs(goalY - now.y);
            boolean madePathProgress = (pathIndex > lastStuckPathIndex) || (goalDist < lastStuckGoalDist - 0.25);

            if (lastCheckPos != null) {
                double moved3d = Math.hypot(now.x - lastCheckPos.x, now.z - lastCheckPos.z)
                        + Math.abs(now.y - lastCheckPos.y);
                if (madePathProgress) {
                    noProgressChecks = 0;
                } else {
                    noProgressChecks++;
                }

                boolean stalled = (moved3d < 0.25) || (noProgressChecks >= 2);
                if (stalled) {
                    stuckTicks += 20;

                    // Penalize the specific failed directed edge (current cell -> next waypoint)
                    BlockPos curCell = player.getBlockPos();
                    if (currentPath != null && pathIndex < currentPath.size()) {
                        BlockPos nextWp = currentPath.get(pathIndex);
                        localStuckEdges.add(PathFinder.edgeKey(curCell, nextWp));
                        localStuckPenalties.add(nextWp.toImmutable());
                    } else {
                        double rad = Math.toRadians(player.getYaw());
                        BlockPos ahead = BlockPos.ofFloored(
                                player.getX() - Math.sin(rad) * 0.9,
                                player.getY(),
                                player.getZ() + Math.cos(rad) * 0.9);
                        localStuckEdges.add(PathFinder.edgeKey(curCell, ahead));
                        localStuckPenalties.add(ahead.toImmutable());
                    }
                    currentPath = null;
                    repathTicks = 0;

                    // After 2s stuck, try clearing a blocking low ceiling or 1-block tunnel wall before strafing/giving up!
                    if (stuckTicks >= 40 && clearedInActionCount < 6) {
                        BlockPos obs = findObstructionToClear(player, world, goalX, goalY, goalZ);
                        if (obs != null) {
                            startClearingBlock(obs);
                            lastCheckPos = now;
                            lastStuckGoalDist = goalDist;
                            lastStuckPathIndex = pathIndex;
                            return false;
                        }
                    }

                    if (stuckTicks == 60) {
                        unstickStrafeRight = !unstickStrafeRight;
                    }
                    if (isSafeStrafeStep(world, player, unstickStrafeRight)) {
                        unstickStrafeTicks = 14;
                    } else if (isSafeStrafeStep(world, player, !unstickStrafeRight)) {
                        unstickStrafeRight = !unstickStrafeRight;
                        unstickStrafeTicks = 14;
                    }
                } else {
                    stuckTicks = 0;
                }
            }
            lastCheckPos = now;
            lastStuckGoalDist = goalDist;
            lastStuckPathIndex = pathIndex;
        }
        return stuckTicks >= 100;
    }

    private boolean isSafeStrafeStep(ClientWorld world, ClientPlayerEntity player, boolean right) {
        double rad = Math.toRadians(player.getYaw());
        double fwdX = -Math.sin(rad);
        double fwdZ = Math.cos(rad);
        double sideX = right ? -fwdZ : fwdZ;
        double sideZ = right ? fwdX : -fwdX;
        BlockPos cand = BlockPos.ofFloored(player.getX() + sideX * 0.85, player.getY(), player.getZ() + sideZ * 0.85);
        return !Double.isNaN(PathFinder.getStandableFloorY(world, cand))
                || !Double.isNaN(PathFinder.getStandableFloorY(world, cand.down()));
    }

    private boolean tickSafeUnstickStrafe(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (unstickStrafeTicks <= 0) return false;
        if (!isSafeStrafeStep(world, player, unstickStrafeRight)) {
            unstickStrafeTicks = 0;
            PathHelper.releaseMovementKeys(client);
            return false;
        }
        unstickStrafeTicks--;
        player.setYaw(player.getYaw() + (unstickStrafeRight ? 4.0f : -4.0f));
        client.options.forwardKey.setPressed(true);
        client.options.rightKey.setPressed(unstickStrafeRight);
        client.options.leftKey.setPressed(!unstickStrafeRight);
        boolean headClear = world.getBlockState(player.getBlockPos().up(2))
                .getCollisionShape(world, player.getBlockPos().up(2)).isEmpty();
        client.options.jumpKey.setPressed((player.isOnGround() && headClear) || PathHelper.isInFluidHazard(player));
        return true;
    }

    private void startClearingBlock(BlockPos pos) {
        this.clearBlockPos = pos.toImmutable();
        this.clearExpectedBlock = null;
        this.clearMineStarted = false;
        this.clearMineProgress = 0.0f;
        this.clearVerifyTicks = 0;
        this.unstickStrafeTicks = 0;
    }

    private boolean tickClearObstruction(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (clearBlockPos == null) return false;

        if (clearVerifyTicks > 0) {
            clearVerifyTicks--;
            PathHelper.releaseMovementKeys(client);
            if (clearVerifyTicks == 0) {
                BlockState after = world.getBlockState(clearBlockPos);
                if (!after.isAir() && clearExpectedBlock != null && after.isOf(clearExpectedBlock)) {
                    markProtectedBlock(clearBlockPos);
                } else {
                    clearedInActionCount++;
                    stuckTicks = 0;
                    noProgressChecks = 0;
                    consecutiveNoPathCount = 0;
                    currentPath = null;
                    repathTicks = 0;
                    localStuckPenalties.clear();
                    localStuckEdges.clear();
                }
                clearBlockPos = null;
                clearExpectedBlock = null;
                clearMineStarted = false;
                clearMineProgress = 0.0f;
            }
            return true;
        }

        BlockState state = world.getBlockState(clearBlockPos);
        if (state.isAir() || state.getCollisionShape(world, clearBlockPos).isEmpty()) {
            clearBlockPos = null;
            clearMineStarted = false;
            clearMineProgress = 0.0f;
            currentPath = null;
            repathTicks = 0;
            return false;
        }

        Vec3d center = Vec3d.ofCenter(clearBlockPos);
        if (player.getEyePos().distanceTo(center) > 4.4) {
            clearBlockPos = null;
            clearMineStarted = false;
            clearMineProgress = 0.0f;
            return false;
        }

        PathHelper.releaseMovementKeys(client);
        selectBestToolForBlock(client, player, state);
        PathHelper.lookAt(player, center.x, center.y, center.z, 45.0f);

        if (player.networkHandler == null) return true;

        if (!clearMineStarted) {
            clearMineFace = getBestFace(player.getEyePos(), clearBlockPos);
            clearMineStarted = true;
            clearMineProgress = 0.0f;
            player.networkHandler.sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, clearBlockPos, clearMineFace));
            player.swingHand(Hand.MAIN_HAND);
        }

        float delta = state.calcBlockBreakingDelta(player, world, clearBlockPos);
        if (delta <= 0.005f) {
            player.networkHandler.sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, clearBlockPos, clearMineFace));
            clearBlockPos = null;
            clearMineStarted = false;
            clearMineProgress = 0.0f;
            return false;
        }

        clearMineProgress += delta;
        player.swingHand(Hand.MAIN_HAND);
        if (clearMineProgress >= 1.0f) {
            clearExpectedBlock = state.getBlock();
            player.networkHandler.sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, clearBlockPos, clearMineFace));
            if (client.interactionManager != null) {
                client.interactionManager.breakBlock(clearBlockPos);
            }
            clearMineStarted = false;
            clearMineProgress = 0.0f;
            clearVerifyTicks = 8;
        }
        return true;
    }

    private BlockPos findObstructionToClear(
            ClientPlayerEntity player,
            ClientWorld world,
            double goalX,
            double goalY,
            double goalZ
    ) {
        BlockPos feet = player.getBlockPos();
        double dx = goalX - player.getX();
        double dz = goalZ - player.getZ();
        double len = Math.hypot(dx, dz);
        double ux, uz;
        if (len > 0.25) {
            ux = dx / len;
            uz = dz / len;
        } else {
            double rad = Math.toRadians(player.getYaw());
            ux = -Math.sin(rad);
            uz = Math.cos(rad);
        }

        BlockPos ahead = BlockPos.ofFloored(player.getX() + ux * 0.95, player.getY(), player.getZ() + uz * 0.95);
        BlockPos overhead = feet.up(2);

        // Priority 1: Low 2-high ceiling directly above head blocking jump-up out of a cave/pocket!
        if (isSafelyClearableBlock(player, world, overhead)) {
            boolean aheadIsStep = !world.getBlockState(ahead).getCollisionShape(world, ahead).isEmpty();
            boolean anyCardinalStepUp = false;
            for (Direction d : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
                BlockPos n = feet.offset(d);
                if (!world.getBlockState(n).getCollisionShape(world, n).isEmpty()
                        && world.getBlockState(n.up()).getCollisionShape(world, n.up()).isEmpty()) {
                    anyCardinalStepUp = true;
                    break;
                }
            }
            if (aheadIsStep || goalY > player.getY() + 0.4 || anyCardinalStepUp) {
                return overhead;
            }
        }

        // Priority 2: Low overhang above the 1-block step ahead
        if (!world.getBlockState(ahead).getCollisionShape(world, ahead).isEmpty()
                && world.getBlockState(ahead.up()).getCollisionShape(world, ahead.up()).isEmpty()
                && isSafelyClearableBlock(player, world, ahead.up(2))) {
            return ahead.up(2);
        }

        // Priority 3: Solid block at head/eye level directly ahead
        if (isSafelyClearableBlock(player, world, ahead.up())) {
            return ahead.up();
        }

        // Priority 4: Solid block at feet level directly ahead
        if (isSafelyClearableBlock(player, world, ahead)) {
            return ahead;
        }

        // Priority 5: Trapped in a pocket with a clearable ceiling
        if (isSafelyClearableBlock(player, world, overhead)) {
            return overhead;
        }
        return null;
    }

    private boolean isSafelyClearableBlock(ClientPlayerEntity player, ClientWorld world, BlockPos pos) {
        if (pos == null || isProtectedBlock(pos)) return false;
        if (player.getEyePos().distanceTo(Vec3d.ofCenter(pos)) > 4.2) return false;
        BlockState state = world.getBlockState(pos);
        if (state.isAir() || state.getCollisionShape(world, pos).isEmpty()) return false;
        if (state.isOf(Blocks.WATER) || state.isOf(Blocks.LAVA) || state.isOf(Blocks.BEDROCK)) return false;

        String id = Registries.BLOCK.getId(state.getBlock()).toString().toLowerCase();
        if (!id.startsWith("minecraft:")) return false; // Never break modded utility blocks (e.g. FlowerStone)
        String p = id.substring("minecraft:".length());

        // Only break common natural terrain/tunnel blocks; never chests, beds, workstations, portals, or player builds
        boolean allowed = p.equals("stone") || p.equals("cobblestone") || p.equals("deepslate")
                || p.equals("cobbled_deepslate") || p.equals("andesite") || p.equals("diorite")
                || p.equals("granite") || p.equals("tuff") || p.equals("dirt") || p.equals("grass_block")
                || p.equals("coarse_dirt") || p.equals("podzol") || p.equals("gravel") || p.equals("sand")
                || p.equals("red_sand") || p.equals("sandstone") || p.equals("clay") || p.equals("mud")
                || p.equals("netherrack") || p.equals("snow_block") || p.equals("ice")
                || p.equals("dripstone_block") || p.equals("calcite") || p.endsWith("_leaves")
                || p.endsWith("_ore") || p.endsWith("_log");
        if (!allowed) return false;

        // Require at least ~5s break speed with best tool in inventory (don't punch stone bare-handed)
        return getBestMiningDelta(player, world, pos, state) >= 0.01f;
    }

    private float getBestMiningDelta(ClientPlayerEntity player, ClientWorld world, BlockPos pos, BlockState state) {
        int savedSlot = player.getInventory().selectedSlot;
        float best = state.calcBlockBreakingDelta(player, world, pos);
        for (int i = 0; i < 9; i++) {
            player.getInventory().selectedSlot = i;
            float d = state.calcBlockBreakingDelta(player, world, pos);
            if (d > best) best = d;
        }
        player.getInventory().selectedSlot = savedSlot;
        if (best >= 0.01f) return best;

        // Also check main inventory slots 9..35 since selectBestToolForBlock swaps them to hotbar
        float hardness = state.getHardness(world, pos);
        if (hardness > 0f && hardness <= 4.5f) {
            for (int i = 9; i < 36; i++) {
                ItemStack s = player.getInventory().main.get(i);
                if (!s.isEmpty() && s.getMiningSpeedMultiplier(state) >= 2.0f) {
                    return Math.max(best, s.getMiningSpeedMultiplier(state) / (hardness * 30.0f));
                }
            }
        }
        return best;
    }

    private Direction getVisibleFaceToBlock(ClientWorld world, ClientPlayerEntity player, BlockPos targetPos) {
        return getVisibleFaceFromEye(world, player, player.getEyePos(), targetPos);
    }

    private Direction getVisibleFaceFromEye(ClientWorld world, ClientPlayerEntity player, Vec3d eye, BlockPos targetPos) {
        Vec3d center = Vec3d.ofCenter(targetPos);
        if (eye.distanceTo(center) > 4.35) return null;

        // Check center first, then each face center facing toward the eye
        BlockHitResult centerHit = world.raycast(new RaycastContext(
                eye, center, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, player));
        if (centerHit.getType() == HitResult.Type.BLOCK && centerHit.getBlockPos().equals(targetPos)) {
            return centerHit.getSide();
        }

        for (Direction face : Direction.values()) {
            Vec3d facePt = center.add(face.getOffsetX() * 0.49, face.getOffsetY() * 0.49, face.getOffsetZ() * 0.49);
            if (eye.distanceTo(facePt) > 4.35) continue;
            BlockHitResult hit = world.raycast(new RaycastContext(
                    eye, facePt, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, player));
            if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(targetPos)) {
                return hit.getSide();
            }
        }
        return null;
    }

    private BlockPos findBestStandPosForBlock(ClientWorld world, ClientPlayerEntity player, BlockPos targetPos) {
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                for (int dy = -2; dy <= 2; dy++) {
                    BlockPos cand = targetPos.add(dx, dy, dz);
                    if (cand.equals(targetPos)) continue;
                    double floorY = PathFinder.getStandableFloorY(world, cand);
                    if (Double.isNaN(floorY)) continue;
                    Vec3d candEye = new Vec3d(cand.getX() + 0.5, floorY + 1.62, cand.getZ() + 0.5);
                    if (getVisibleFaceFromEye(world, player, candEye, targetPos) == null) continue;
                    double distToPlayer = player.getPos().squaredDistanceTo(cand.getX() + 0.5, floorY, cand.getZ() + 0.5);
                    double distToTarget = cand.getSquaredDistance(targetPos);
                    double score = distToPlayer + distToTarget * 0.35;
                    if (score < bestScore) {
                        bestScore = score;
                        best = cand.toImmutable();
                    }
                }
            }
        }
        return best;
    }

    private void selectBestToolForBlock(MinecraftClient client, ClientPlayerEntity player, BlockState state) {
        int bestSlot = player.getInventory().selectedSlot;
        float bestSpeed = player.getMainHandStack().getMiningSpeedMultiplier(state);
        for (int i = 0; i < 36; i++) {
            ItemStack s = player.getInventory().main.get(i);
            if (s.isEmpty()) continue;
            float spd = s.getMiningSpeedMultiplier(state);
            if (spd > bestSpeed) {
                bestSpeed = spd;
                bestSlot = i;
            }
        }
        if (bestSlot != player.getInventory().selectedSlot) {
            moveSlotToHotbarAndSelect(client, player, bestSlot);
        }
    }

    private void selectBestWeapon(MinecraftClient client, ClientPlayerEntity player) {
        int bestSlot = -1;
        int bestScore = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = player.getInventory().main.get(i);
            if (s.isEmpty()) continue;
            int score = 0;
            if (s.getItem() instanceof SwordItem) score = 20;
            else if (s.getItem() instanceof AxeItem) score = 15;
            String id = Registries.ITEM.getId(s.getItem()).toString();
            if (id.contains("netherite")) score += 8;
            else if (id.contains("diamond")) score += 6;
            else if (id.contains("iron")) score += 4;
            else if (id.contains("stone")) score += 2;
            if (score > bestScore) {
                bestScore = score;
                bestSlot = i;
            }
        }
        if (bestSlot >= 0) {
            moveSlotToHotbarAndSelect(client, player, bestSlot);
        }
    }

    private int findFoodSlot(ClientPlayerEntity player, String kw) {
        int bestSlot = -1;
        int bestNutrition = -1;
        String lower = kw == null ? "" : kw.toLowerCase();
        for (int i = 0; i < 36; i++) {
            ItemStack s = player.getInventory().main.get(i);
            if (s.isEmpty()) continue;
            FoodComponent food = s.get(DataComponentTypes.FOOD);
            if (food == null) continue;
            String id = Registries.ITEM.getId(s.getItem()).toString().toLowerCase();
            if (id.contains("rotten_flesh") || id.contains("spider_eye") || id.contains("pufferfish")) {
                if (lower.isEmpty()) continue;
            }
            if (!lower.isEmpty() && !id.contains(lower)) continue;
            if (food.nutrition() > bestNutrition) {
                bestNutrition = food.nutrition();
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    private int findItemSlot(ClientPlayerEntity player, String kw) {
        if (kw == null || kw.isBlank()) return -1;
        String lower = kw.toLowerCase();
        for (int i = 0; i < 36; i++) {
            ItemStack s = player.getInventory().main.get(i);
            if (s.isEmpty()) continue;
            String id = Registries.ITEM.getId(s.getItem()).toString().toLowerCase();
            if (id.equals(lower) || id.equals("minecraft:" + lower) || id.contains(lower)) {
                return i;
            }
        }
        return -1;
    }

    private void moveSlotToHotbarAndSelect(MinecraftClient client, ClientPlayerEntity player, int invSlot) {
        if (invSlot >= 0 && invSlot < 9) {
            player.getInventory().selectedSlot = invSlot;
            return;
        }
        // Swap with hotbar slot 0 using real inventory click
        if (client.interactionManager != null && player.playerScreenHandler != null) {
            int hotbarIdx = player.getInventory().selectedSlot;
            client.interactionManager.clickSlot(
                    player.playerScreenHandler.syncId,
                    invSlot,
                    hotbarIdx,
                    SlotActionType.SWAP,
                    player);
        }
    }

    private static boolean isStoneKeyword(String rawKw) {
        if (rawKw == null) return false;
        String kw = rawKw.toLowerCase().trim();
        if (kw.startsWith("minecraft:")) kw = kw.substring("minecraft:".length());
        return kw.equals("stone") || kw.equals("cobblestone");
    }

    public static boolean matchesBlockKeyword(String fullId, String rawKw, boolean allowWoodFallback) {
        if (rawKw == null || rawKw.isBlank()) return false;
        String id = fullId.toLowerCase();
        String path = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
        String kw = rawKw.toLowerCase().trim();
        if (kw.startsWith("minecraft:")) {
            kw = kw.substring("minecraft:".length());
        }
        if (path.equals(kw) || id.equals(rawKw.toLowerCase().trim()) || id.contains(kw)) {
            return true;
        }
        if (kw.equals("log") || kw.equals("logs") || kw.equals("wood") || kw.equals("tree") || kw.equals("planks")) {
            return path.endsWith("_log") || path.endsWith("_stem") || path.endsWith("_wood");
        }
        if (allowWoodFallback && (kw.endsWith("_log") || kw.endsWith("_wood"))) {
            return path.endsWith("_log") || path.endsWith("_stem") || path.endsWith("_wood");
        }
        if (kw.equals("stone") || kw.equals("cobblestone")) {
            return path.equals("stone") || path.equals("cobblestone") || path.equals("cobbled_deepslate")
                    || path.equals("deepslate") || path.equals("andesite") || path.equals("diorite") || path.equals("granite");
        }
        if (kw.equals("dirt")) {
            return path.equals("dirt") || path.equals("grass_block") || path.equals("coarse_dirt")
                    || path.equals("podzol") || path.equals("rooted_dirt");
        }
        if (kw.equals("bed") || kw.equals("_bed")) {
            return path.endsWith("_bed");
        }
        if (kw.equals("chest") || kw.equals("container")) {
            return path.contains("chest") || path.equals("barrel");
        }
        if (kw.equals("furnace")) {
            return path.contains("furnace") || path.equals("smoker");
        }
        if (kw.equals("crops") || kw.equals("wheat_crops")) {
            return path.equals("wheat") || path.equals("carrots") || path.equals("potatoes")
                    || path.equals("beetroots") || path.equals("sweet_berry_bush");
        }
        if (kw.equals("magic_stone") || kw.equals("waystone")) {
            return id.startsWith("flowerstone:") && path.contains("stone");
        }
        return false;
    }

    private boolean hasSolidSupportBelow(ClientWorld world, BlockPos pos, int depth) {
        for (int i = 1; i <= depth; i++) {
            BlockPos below = pos.down(i);
            BlockState s = world.getBlockState(below);
            if (!s.isAir() && !s.getCollisionShape(world, below).isEmpty()) {
                String p = Registries.BLOCK.getId(s.getBlock()).getPath();
                if (!p.endsWith("_leaves")) {
                    return true;
                }
            }
        }
        return false;
    }

    private BlockPos findSoilCoveringShallowStone(ClientPlayerEntity player, ClientWorld world) {
        BlockPos center = player.getBlockPos();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -6; dx <= 6; dx++) {
            for (int dz = -6; dz <= 6; dz++) {
                // Never dig straight down under player's own feet
                if (dx * dx + dz * dz < 2) continue;
                for (int dy = -4; dy <= -1; dy++) {
                    BlockPos stonePos = center.add(dx, dy, dz);
                    if (isProtectedBlock(stonePos) || isTemporarilyUnreachable(stonePos)) continue;
                    BlockState sState = world.getBlockState(stonePos);
                    if (sState.isAir()) continue;
                    String sId = Registries.BLOCK.getId(sState.getBlock()).toString().toLowerCase();
                    if (!matchesBlockKeyword(sId, "stone", false)) continue;

                    BlockPos topSoil = null;
                    int depth = 0;
                    for (int k = 1; k <= 3; k++) {
                        BlockPos up = stonePos.up(k);
                        BlockState uState = world.getBlockState(up);
                        String uPath = Registries.BLOCK.getId(uState.getBlock()).getPath().toLowerCase();
                        if (uPath.equals("dirt") || uPath.equals("grass_block") || uPath.equals("coarse_dirt")
                                || uPath.equals("podzol") || uPath.equals("gravel") || uPath.equals("sand")) {
                            topSoil = up;
                            depth = k;
                        } else {
                            break;
                        }
                    }
                    if (topSoil == null) continue;
                    if (Math.abs(topSoil.getY() - center.getY()) > 3) continue;
                    if (isProtectedBlock(topSoil) || isTemporarilyUnreachable(topSoil)) continue;
                    if (!world.getBlockState(topSoil.up()).getCollisionShape(world, topSoil.up()).isEmpty()) continue;

                    double score = center.getSquaredDistance(topSoil) + (depth - 1) * 8.0;
                    if (score < bestScore) {
                        bestScore = score;
                        best = topSoil;
                    }
                }
            }
        }
        return best;
    }

    private BlockPos findNearestBlock(ClientPlayerEntity player, ClientWorld world, String keyword, int radius) {
        BlockPos center = player.getBlockPos();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -6; dy <= 6; dy++) {
                    BlockPos pos = center.add(dx, dy, dz);
                    if (isProtectedBlock(pos) || isTemporarilyUnreachable(pos)) continue;
                    BlockState state = world.getBlockState(pos);
                    if (state.isAir()) continue;
                    String id = Registries.BLOCK.getId(state.getBlock()).toString().toLowerCase();
                    boolean primaryMatch = matchesBlockKeyword(id, keyword, false);
                    boolean fallbackMatch = primaryMatch || matchesBlockKeyword(id, keyword, true);
                    if (!fallbackMatch) continue;
                    if (dy >= 4 && !hasSolidSupportBelow(world, pos, 4)) continue;
                    if (!hasExposedFace(world, pos)) continue;
                    double score = center.getSquaredDistance(pos)
                            + (Math.abs(dy) > 3 ? 40.0 : 0.0)
                            + (primaryMatch ? 0.0 : 120.0);
                    if (score < bestScore) {
                        bestScore = score;
                        best = pos;
                    }
                }
            }
        }
        return best;
    }

    private boolean hasExposedFace(ClientWorld world, BlockPos pos) {
        for (Direction dir : Direction.values()) {
            BlockPos n = pos.offset(dir);
            if (world.getBlockState(n).getCollisionShape(world, n).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private Entity findNearestHostile(ClientPlayerEntity player, ClientWorld world, double radius) {
        List<Entity> list = world.getOtherEntities(player, player.getBoundingBox().expand(radius),
                e -> e instanceof HostileEntity && e.isAlive());
        list.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(player)));
        return list.isEmpty() ? null : list.get(0);
    }

    private Direction getBestFace(Vec3d eye, BlockPos pos) {
        Vec3d diff = eye.subtract(Vec3d.ofCenter(pos));
        return Direction.getFacing(diff.x, diff.y, diff.z);
    }

    private void finish(String status, String detail) {
        String id = this.actionId;
        String act = this.actionType;
        resetState();
        if (id != null) {
            emitActionResult(id, act, status, detail);
        }
    }

    private void emitActionResult(String id, String act, String status, String detail) {
        JsonObject ev = new JsonObject();
        ev.addProperty("type", "action_result");
        ev.addProperty("actionId", id);
        ev.addProperty("action", act);
        ev.addProperty("status", status);
        ev.addProperty("detail", detail);
        eventEmitter.accept(ev);
    }

    private static String getStr(JsonObject obj, String key, String def) {
        return obj != null && obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : def;
    }

    private static int getInt(JsonObject obj, String key, int def) {
        try {
            return obj != null && obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsInt() : def;
        } catch (Exception e) {
            return def;
        }
    }

    private static double getDouble(JsonObject obj, String key, double def) {
        try {
            return obj != null && obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsDouble() : def;
        } catch (Exception e) {
            return def;
        }
    }
}
