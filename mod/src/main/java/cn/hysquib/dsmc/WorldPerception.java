package cn.hysquib.dsmc;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.FoodComponent;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.entity.passive.PassiveEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class WorldPerception {

    private static final int ENTITY_SCAN_RADIUS = 24;
    private static final int BLOCK_SCAN_RADIUS_XZ = 12;
    private static final int BLOCK_SCAN_DOWN = 4;
    private static final int BLOCK_SCAN_UP = 6;

    public static JsonObject capture(MinecraftClient client, String currentActionDesc) {
        JsonObject root = new JsonObject();
        root.addProperty("type", "state");

        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        if (player == null || world == null) {
            root.addProperty("inWorld", false);
            return root;
        }

        root.addProperty("inWorld", true);
        root.add("self", captureSelf(player, world, currentActionDesc));
        root.add("inventory", captureInventory(player));
        root.add("nearbyEntities", captureEntities(player, world));
        root.add("nearbyBlocks", captureInterestingBlocks(player, world));
        JsonObject fsState = FlowerStoneBridge.captureState();
        if (fsState != null) {
            root.add("flowerstone", fsState);
        }
        return root;
    }

    private static JsonObject captureSelf(ClientPlayerEntity player, ClientWorld world, String currentActionDesc) {
        JsonObject self = new JsonObject();
        self.addProperty("username", player.getName().getString());

        JsonObject pos = new JsonObject();
        pos.addProperty("x", round2(player.getX()));
        pos.addProperty("y", round2(player.getY()));
        pos.addProperty("z", round2(player.getZ()));
        self.add("pos", pos);

        self.addProperty("yaw", round1(player.getYaw()));
        self.addProperty("pitch", round1(player.getPitch()));
        self.addProperty("health", round1(player.getHealth()));
        self.addProperty("maxHealth", round1(player.getMaxHealth()));
        self.addProperty("food", player.getHungerManager().getFoodLevel());
        self.addProperty("saturation", round1(player.getHungerManager().getSaturationLevel()));
        self.addProperty("air", player.getAir());
        self.addProperty("maxAir", player.getMaxAir());
        self.addProperty("xpLevel", player.experienceLevel);
        self.addProperty("onFire", player.isOnFire());
        self.addProperty("inWater", player.isTouchingWater());
        self.addProperty("submerged", player.isSubmergedInWater());
        self.addProperty("onGround", player.isOnGround());
        self.addProperty("alive", player.isAlive() && !player.isDead());

        self.addProperty("dimension", world.getRegistryKey().getValue().toString());
        BlockPos feetPos = player.getBlockPos();
        self.addProperty("biome", world.getBiome(feetPos).getKey().map(k -> k.getValue().toString()).orElse("unknown"));

        double spawnDist = -1.0;
        if ("minecraft:overworld".equals(world.getRegistryKey().getValue().toString())) {
            BlockPos sp = world.getSpawnPos();
            spawnDist = Math.hypot(player.getX() - (sp.getX() + 0.5), player.getZ() - (sp.getZ() + 0.5));
        }
        self.addProperty("spawnDist", round1(spawnDist));
        self.addProperty("spawnProtected", ActionExecutor.recentlyHitProtection() && (spawnDist < 0 || spawnDist <= 36.0));

        long timeOfDay = world.getTimeOfDay() % 24000L;
        self.addProperty("timeOfDay", timeOfDay);
        self.addProperty("isDay", timeOfDay < 12500L || timeOfDay > 23500L);
        self.addProperty("isRaining", world.isRaining());
        self.addProperty("lightLevel", world.getLightLevel(feetPos));

        ItemStack mainHand = player.getMainHandStack();
        self.addProperty("heldItem", mainHand.isEmpty() ? "air" : Registries.ITEM.getId(mainHand.getItem()).toString());
        self.addProperty("selectedSlot", player.getInventory().selectedSlot);
        self.addProperty("currentAction", currentActionDesc != null ? currentActionDesc : "idle");

        JsonArray effects = new JsonArray();
        for (StatusEffectInstance inst : player.getStatusEffects()) {
            JsonObject eff = new JsonObject();
            eff.addProperty("id", inst.getEffectType().getIdAsString());
            eff.addProperty("amplifier", inst.getAmplifier());
            eff.addProperty("durationSec", inst.getDuration() / 20);
            effects.add(eff);
        }
        self.add("effects", effects);
        return self;
    }

    private static JsonArray captureInventory(ClientPlayerEntity player) {
        JsonArray arr = new JsonArray();
        for (int i = 0; i < player.getInventory().main.size(); i++) {
            ItemStack stack = player.getInventory().main.get(i);
            if (!stack.isEmpty()) {
                arr.add(serializeStack("main", i, stack));
            }
        }
        for (int i = 0; i < player.getInventory().armor.size(); i++) {
            ItemStack stack = player.getInventory().armor.get(i);
            if (!stack.isEmpty()) {
                arr.add(serializeStack("armor", i, stack));
            }
        }
        ItemStack offhand = player.getInventory().offHand.get(0);
        if (!offhand.isEmpty()) {
            arr.add(serializeStack("offhand", 0, offhand));
        }
        return arr;
    }

    private static JsonObject serializeStack(String section, int slot, ItemStack stack) {
        JsonObject obj = new JsonObject();
        Identifier id = Registries.ITEM.getId(stack.getItem());
        obj.addProperty("section", section);
        obj.addProperty("slot", slot);
        obj.addProperty("id", id.toString());
        obj.addProperty("name", stack.getName().getString());
        obj.addProperty("count", stack.getCount());
        if (stack.isDamageable()) {
            obj.addProperty("damage", stack.getDamage());
            obj.addProperty("maxDamage", stack.getMaxDamage());
        }
        FoodComponent food = stack.get(DataComponentTypes.FOOD);
        if (food != null) {
            obj.addProperty("isFood", true);
            obj.addProperty("nutrition", food.nutrition());
        }
        return obj;
    }

    private static JsonArray captureEntities(ClientPlayerEntity player, ClientWorld world) {
        Box box = player.getBoundingBox().expand(ENTITY_SCAN_RADIUS);
        List<Entity> entities = world.getOtherEntities(player, box);
        entities.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(player)));

        JsonArray arr = new JsonArray();
        int limit = Math.min(entities.size(), 25);
        for (int i = 0; i < limit; i++) {
            Entity e = entities.get(i);
            JsonObject obj = new JsonObject();
            obj.addProperty("id", e.getId());
            obj.addProperty("type", Registries.ENTITY_TYPE.getId(e.getType()).toString());
            obj.addProperty("name", e.getName().getString());
            obj.addProperty("category", categorizeEntity(e));
            obj.addProperty("x", round1(e.getX()));
            obj.addProperty("y", round1(e.getY()));
            obj.addProperty("z", round1(e.getZ()));
            obj.addProperty("dist", round1(Math.sqrt(e.squaredDistanceTo(player))));
            if (e instanceof LivingEntity living) {
                obj.addProperty("health", round1(living.getHealth()));
            } else if (e instanceof ItemEntity itemEntity) {
                ItemStack stack = itemEntity.getStack();
                obj.addProperty("item", Registries.ITEM.getId(stack.getItem()).toString());
                obj.addProperty("count", stack.getCount());
            }
            arr.add(obj);
        }
        return arr;
    }

    private static String categorizeEntity(Entity e) {
        if (e instanceof PlayerEntity) return "player";
        if (e instanceof HostileEntity) return "hostile";
        if (e instanceof PassiveEntity) return "passive";
        if (e instanceof ItemEntity) return "item";
        return "other";
    }

    private static JsonArray captureInterestingBlocks(ClientPlayerEntity player, ClientWorld world) {
        BlockPos center = player.getBlockPos();
        Map<String, BlockSummary> summaries = new HashMap<>();

        for (int dx = -BLOCK_SCAN_RADIUS_XZ; dx <= BLOCK_SCAN_RADIUS_XZ; dx++) {
            for (int dz = -BLOCK_SCAN_RADIUS_XZ; dz <= BLOCK_SCAN_RADIUS_XZ; dz++) {
                for (int dy = -BLOCK_SCAN_DOWN; dy <= BLOCK_SCAN_UP; dy++) {
                    BlockPos pos = center.add(dx, dy, dz);
                    if (ActionExecutor.isProtectedBlock(pos)) continue;
                    BlockState state = world.getBlockState(pos);
                    if (state.isAir()) continue;
                    Block block = state.getBlock();
                    Identifier id = Registries.BLOCK.getId(block);
                    String idStr = id.toString();
                    if (!isInterestingBlock(idStr)) continue;

                    double distSq = center.getSquaredDistance(pos);
                    BlockSummary summary = summaries.get(idStr);
                    if (summary == null) {
                        summaries.put(idStr, new BlockSummary(idStr, pos, distSq, 1));
                    } else {
                        summary.count++;
                        if (distSq < summary.closestDistSq) {
                            summary.closestDistSq = distSq;
                            summary.closestPos = pos;
                        }
                    }
                }
            }
        }

        List<BlockSummary> list = new ArrayList<>(summaries.values());
        list.sort(Comparator.comparingDouble(b -> b.closestDistSq));

        JsonArray arr = new JsonArray();
        int limit = Math.min(list.size(), 25);
        for (int i = 0; i < limit; i++) {
            BlockSummary b = list.get(i);
            JsonObject obj = new JsonObject();
            obj.addProperty("id", b.id);
            obj.addProperty("count", b.count);
            obj.addProperty("x", b.closestPos.getX());
            obj.addProperty("y", b.closestPos.getY());
            obj.addProperty("z", b.closestPos.getZ());
            obj.addProperty("dist", round1(Math.sqrt(b.closestDistSq)));
            arr.add(obj);
        }
        return arr;
    }

    private static boolean isInterestingBlock(String id) {
        // Always include non-vanilla modded blocks (excluding obvious filler)
        if (!id.startsWith("minecraft:")) {
            return true;
        }
        String path = id.substring("minecraft:".length());
        return path.endsWith("_log")
                || path.endsWith("_wood")
                || path.endsWith("_ore")
                || path.endsWith("_bed")
                || path.contains("crafting_table")
                || path.contains("furnace")
                || path.contains("smoker")
                || path.contains("chest")
                || path.contains("barrel")
                || path.contains("torch")
                || path.equals("water")
                || path.equals("lava")
                || path.equals("wheat")
                || path.equals("carrots")
                || path.equals("potatoes")
                || path.equals("beetroots")
                || path.equals("sugar_cane")
                || path.equals("sweet_berry_bush")
                || path.equals("hay_block")
                || path.equals("spawner")
                || path.equals("obsidian")
                || path.equals("enchanting_table")
                || path.equals("anvil")
                || path.equals("bookshelf")
                || path.equals("bell")
                || path.equals("campfire");
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static class BlockSummary {
        final String id;
        BlockPos closestPos;
        double closestDistSq;
        int count;

        BlockSummary(String id, BlockPos closestPos, double closestDistSq, int count) {
            this.id = id;
            this.closestPos = closestPos;
            this.closestDistSq = closestDistSq;
            this.count = count;
        }
    }
}
