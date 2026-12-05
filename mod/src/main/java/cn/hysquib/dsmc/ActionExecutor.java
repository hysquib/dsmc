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
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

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

    // A* pathfinding state
    private List<BlockPos> currentPath = null;
    private int pathIndex = 0;
    private BlockPos lastPathGoal = null;
    private int repathTicks = 0;
    private final Set<BlockPos> localStuckPenalties = new HashSet<>();

    // Action-specific state
    private double targetX, targetY, targetZ;
    private double targetRadius = 1.8;
    private BlockPos miningPos = null;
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
        miningPos = null;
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
        currentPath = null;
        pathIndex = 0;
        lastPathGoal = null;
        repathTicks = 0;
        localStuckPenalties.clear();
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
        double dx = targetX - player.getX();
        double dz = targetZ - player.getZ();
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        if (horizDist <= targetRadius) {
            PathHelper.releaseMovementKeys(client);
            finish("completed", String.format("Arrived near (%.1f, %.1f, %.1f)", player.getX(), player.getY(), player.getZ()));
            return;
        }

        if (unstickStrafeTicks > 0) {
            unstickStrafeTicks--;
            player.setYaw(player.getYaw() + (unstickStrafeRight ? 4.0f : -4.0f));
            client.options.forwardKey.setPressed(true);
            client.options.rightKey.setPressed(unstickStrafeRight);
            client.options.leftKey.setPressed(!unstickStrafeRight);
            client.options.jumpKey.setPressed(player.isOnGround() || PathHelper.isInFluidHazard(player));
            return;
        }

        navigateTowards(client, player, world, targetX, targetY, targetZ, Math.max(1.2, targetRadius * 0.8), true);
        if (checkStuck(client, player)) {
            PathHelper.releaseMovementKeys(client);
            finish("stuck", "Got stuck while moving toward target");
        }
    }

    private void tickFollow(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        String name = getStr(params, "playerName", "");
        PlayerEntity target = null;
        for (PlayerEntity p : world.getPlayers()) {
            if (p == player) continue;
            if (name.isEmpty() || p.getName().getString().equalsIgnoreCase(name)) {
                target = p;
                break;
            }
        }
        if (target == null) {
            PathHelper.releaseMovementKeys(client);
            finish("failed", "Player not visible nearby: " + name);
            return;
        }
        double dist = player.distanceTo(target);
        if (dist > targetRadius) {
            navigateTowards(client, player, world, target.getX(), target.getY(), target.getZ(), targetRadius, dist > 6.0);
        } else {
            PathHelper.releaseMovementKeys(client);
            PathHelper.lookAt(player, target.getX(), target.getEyeY(), target.getZ(), 15.0f);
        }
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
                    navigateTowards(client, player, world, miningPos.getX() + 0.5, miningPos.getY(), miningPos.getZ() + 0.5, 1.0, false);
                } else {
                    PathHelper.releaseMovementKeys(client);
                }
            }
            if (pickupWaitTicks == 0) {
                expectedBrokenBlock = null;
                if ("gather".equals(actionType) && gatherRemaining > 0) {
                    String kw = getStr(params, "block", "log");
                    miningPos = findNearestBlock(player, world, kw, 22);
                    if (miningPos == null && isStoneKeyword(kw)) {
                        miningPos = findSoilCoveringShallowStone(player, world);
                    }
                    mineStarted = false;
                    mineProgress = 0.0f;
                    currentPath = null;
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
        if (dist > 4.2) {
            if (mineStarted && player.networkHandler != null) {
                player.networkHandler.sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, miningPos, mineFace));
                mineStarted = false;
                mineProgress = 0.0f;
            }
            if (unstickStrafeTicks > 0) {
                unstickStrafeTicks--;
                player.setYaw(player.getYaw() + (unstickStrafeRight ? 4.0f : -4.0f));
                client.options.forwardKey.setPressed(true);
                client.options.rightKey.setPressed(unstickStrafeRight);
                client.options.leftKey.setPressed(!unstickStrafeRight);
                client.options.jumpKey.setPressed(player.isOnGround() || PathHelper.isInFluidHazard(player));
                return;
            }
            navigateTowards(client, player, world, center.x, center.y, center.z, 1.6, true);
            if (checkStuck(client, player)) {
                PathHelper.releaseMovementKeys(client);
                markUnreachableBlock(miningPos);
                finish("stuck", "Cannot reach block at " + miningPos.toShortString());
            }
            return;
        }

        // In reach: stop moving, select best tool, look at block, break using real survival mining speed
        // (Bypasses MinecraftClient.handleBlockBreaking(false) which cancels breaking when Xvfb cursor isn't locked!)
        PathHelper.releaseMovementKeys(client);
        selectBestToolForBlock(client, player, state);
        PathHelper.lookAt(player, center.x, center.y, center.z, 35.0f);

        if (player.networkHandler == null) return;

        if (!mineStarted) {
            mineFace = getBestFace(player.getEyePos(), miningPos);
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
            navigateTowards(client, player, world, target.getX(), target.getY(), target.getZ(), 2.6, true);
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
                navigateTowards(client, player, world, center.x, center.y, center.z, 2.0, false);
                if (checkStuck(client, player)) {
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
                        navigateTowards(client, player, world, center.x, center.y, center.z, 2.0, false);
                        if (checkStuck(client, player)) {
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
                navigateTowards(client, player, world, center.x, center.y, center.z, 2.0, false);
                if (checkStuck(client, player)) {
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
                navigateTowards(client, player, world, center.x, center.y, center.z, 2.0, false);
                if (checkStuck(client, player)) {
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
        navigateTowards(client, player, world, item.getX(), item.getY(), item.getZ(), 0.8, true);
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

    private void navigateTowards(
            MinecraftClient client,
            ClientPlayerEntity player,
            ClientWorld world,
            double tx,
            double ty,
            double tz,
            double stopRadius,
            boolean sprint
    ) {
        repathTicks--;
        BlockPos goalPos = BlockPos.ofFloored(tx, ty, tz);

        boolean drifted = currentPath != null && pathIndex < currentPath.size()
                && Math.hypot(
                        player.getX() - (currentPath.get(pathIndex).getX() + 0.5),
                        player.getZ() - (currentPath.get(pathIndex).getZ() + 0.5)) > 3.2;
        boolean goalMoved = lastPathGoal == null || !lastPathGoal.isWithinDistance(goalPos, 2.0);

        if (currentPath == null || pathIndex >= currentPath.size()
                || (goalMoved && repathTicks <= 0)
                || repathTicks <= -40
                || drifted) {
            currentPath = PathFinder.findPath(world, player.getBlockPos(), goalPos, stopRadius, 1500, localStuckPenalties);
            pathIndex = 0;
            lastPathGoal = goalPos;
            repathTicks = 20;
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
        } else {
            PathHelper.steerTowards(client, tx, ty, tz, sprint);
        }
    }

    private boolean checkStuck(MinecraftClient client, ClientPlayerEntity player) {
        if (ticksElapsed % 20 == 0) {
            Vec3d now = player.getPos();
            if (lastCheckPos != null) {
                double moved = Math.hypot(now.x - lastCheckPos.x, now.z - lastCheckPos.z);
                if (moved < 0.25) {
                    stuckTicks += 20;
                    // Penalize the blocked cell ahead and force immediate A* re-path around the obstacle
                    double rad = Math.toRadians(player.getYaw());
                    BlockPos ahead = BlockPos.ofFloored(
                            player.getX() - Math.sin(rad) * 0.9,
                            player.getY(),
                            player.getZ() + Math.cos(rad) * 0.9);
                    localStuckPenalties.add(ahead.toImmutable());
                    currentPath = null;
                    repathTicks = 0;

                    unstickStrafeTicks = 18;
                    if (stuckTicks == 60) {
                        unstickStrafeRight = !unstickStrafeRight;
                    }
                    client.options.jumpKey.setPressed(true);
                } else {
                    stuckTicks = 0;
                }
            }
            lastCheckPos = now;
        }
        return stuckTicks >= 100;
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
