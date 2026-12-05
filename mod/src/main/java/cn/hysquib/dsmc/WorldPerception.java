package cn.hysquib.dsmc;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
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
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.world.LightType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class WorldPerception {

    private static final int ENTITY_SCAN_RADIUS = 24;
    private static final int BLOCK_SCAN_RADIUS_XZ = 20;
    private static final int BLOCK_SCAN_DOWN = 6;
    private static final int BLOCK_SCAN_UP = 8;

    private static final Map<Block, String> INTERESTING_CACHE = new ConcurrentHashMap<>();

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
        root.add("self", captureSelf(client, player, world, currentActionDesc));
        root.add("inventory", captureInventory(player));
        root.add("nearbyEntities", captureEntities(player, world));
        root.add("nearbyBlocks", captureInterestingBlocks(player, world));
        JsonObject fsState = FlowerStoneBridge.captureState();
        if (fsState != null) {
            root.add("flowerstone", fsState);
        }
        return root;
    }

    private static JsonObject captureSelf(
            MinecraftClient client,
            ClientPlayerEntity player,
            ClientWorld world,
            String currentActionDesc
    ) {
        JsonObject self = new JsonObject();
        self.addProperty("username", player.getName().getString());

        JsonObject pos = new JsonObject();
        pos.addProperty("x", round2(player.getX()));
        pos.addProperty("y", round2(player.getY()));
        pos.addProperty("z", round2(player.getZ()));
        self.add("pos", pos);

        self.addProperty("yaw", round1(player.getYaw()));
        self.addProperty("pitch", round1(player.getPitch()));
        double rad = Math.toRadians(player.getYaw());
        self.addProperty("facing", compassDir(-Math.sin(rad), Math.cos(rad)));
        self.addProperty("lookingAt", captureLookingAt(client, player, world));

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

        // ClientWorld only runs calculateAmbientDarkness() in its constructor; refresh it here so
        // world.getLightLevel(feetPos) accurately reflects current time-of-day!
        world.calculateAmbientDarkness();

        long timeOfDay = Math.floorMod(world.getTimeOfDay(), 24000L);
        boolean fixedTime = world.getDimension().hasFixedTime();
        boolean isDay = fixedTime ? !world.isNight() : (timeOfDay < 12542L || timeOfDay >= 23460L);
        boolean canSleep;
        String dayPhase;
        if (fixedTime) {
            dayPhase = "异界无昼夜";
            canSleep = false;
        } else {
            if (timeOfDay < 1000L) {
                dayPhase = "清晨";
            } else if (timeOfDay < 6000L) {
                dayPhase = "上午";
            } else if (timeOfDay < 11500L) {
                dayPhase = "下午";
            } else if (timeOfDay < 12542L) {
                dayPhase = "傍晚快天黑";
            } else if (timeOfDay < 13000L) {
                dayPhase = "入夜(可睡觉)";
            } else if (timeOfDay < 22500L) {
                dayPhase = "夜晚(有怪,可睡觉)";
            } else if (timeOfDay < 23460L) {
                dayPhase = "黎明前(可睡觉)";
            } else {
                dayPhase = "破晓天亮";
            }
            canSleep = (timeOfDay >= 12542L && timeOfDay < 23460L) || world.isThundering();
            if (world.isThundering()) {
                dayPhase = dayPhase + "(雷暴可睡)";
            }
        }

        int effectiveLight = world.getLightLevel(feetPos);
        int skyLight = world.getLightLevel(LightType.SKY, feetPos);
        int blockLight = world.getLightLevel(LightType.BLOCK, feetPos);
        boolean skyVisible = world.isSkyVisible(feetPos);
        String envLocation;
        if (skyVisible) {
            envLocation = "露天";
        } else if (skyLight >= 6) {
            envLocation = "遮蔽下";
        } else if (feetPos.getY() < 56) {
            envLocation = "地下/矿洞";
        } else {
            envLocation = "室内/洞内";
        }

        self.addProperty("timeOfDay", timeOfDay);
        self.addProperty("isDay", isDay);
        self.addProperty("dayPhase", dayPhase);
        self.addProperty("canSleep", canSleep);
        self.addProperty("isRaining", world.isRaining());
        self.addProperty("lightLevel", effectiveLight);
        self.addProperty("skyLight", skyLight);
        self.addProperty("blockLight", blockLight);
        self.addProperty("skyVisible", skyVisible);
        self.addProperty("envLocation", envLocation);
        self.addProperty("surroundings", captureSurroundings(player, world));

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

    private static String captureLookingAt(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (client.crosshairTarget instanceof EntityHitResult ehr && ehr.getEntity() != null) {
            Entity target = ehr.getEntity();
            return target.getName().getString() + "(id=" + target.getId() + ")";
        }
        HitResult hit = player.raycast(12.0, 0.0f, false);
        if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
            BlockPos bp = bhr.getBlockPos();
            BlockState bs = world.getBlockState(bp);
            if (!bs.isAir()) {
                return Registries.BLOCK.getId(bs.getBlock()).getPath()
                        + "@" + bp.getX() + "," + bp.getY() + "," + bp.getZ();
            }
        }
        return "空(开阔)";
    }

    private static String captureSurroundings(ClientPlayerEntity player, ClientWorld world) {
        String[] labels = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        int[] dirX = {0, 1, 1, 1, 0, -1, -1, -1};
        int[] dirZ = {-1, -1, 0, 1, 1, 1, 0, -1};
        int[] nearStep = {4, 3, 4, 3, 4, 3, 4, 3};
        int[] farStep = {10, 7, 10, 7, 10, 7, 10, 7};

        int px = player.getBlockX();
        int py = player.getBlockY();
        int pz = player.getBlockZ();
        boolean lowCeiling = !world.getBlockState(new BlockPos(px, py + 2, pz))
                .getCollisionShape(world, new BlockPos(px, py + 2, pz)).isEmpty();

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < labels.length; i++) {
            BlockPos adjFeet = new BlockPos(px + dirX[i], py, pz + dirZ[i]);
            BlockPos adjHead = adjFeet.up();
            BlockPos adjAbove = adjFeet.up(2);
            boolean adjFeetBlocked = !world.getBlockState(adjFeet).getCollisionShape(world, adjFeet).isEmpty();
            boolean adjHeadBlocked = !world.getBlockState(adjHead).getCollisionShape(world, adjHead).isEmpty();
            boolean adjAboveBlocked = !world.getBlockState(adjAbove).getCollisionShape(world, adjAbove).isEmpty();
            boolean immediateWall = adjHeadBlocked || (adjFeetBlocked && (adjAboveBlocked || lowCeiling));

            String nearRes = probeColumn(world, px + dirX[i] * nearStep[i], py, pz + dirZ[i] * nearStep[i]);
            String farRes = probeColumn(world, px + dirX[i] * farStep[i], py, pz + dirZ[i] * farStep[i]);

            String desc;
            if ("LAVA".equals(nearRes) || "LAVA".equals(farRes)) {
                desc = "岩浆!";
            } else if (immediateWall || "WALL".equals(nearRes)) {
                desc = "墙堵";
            } else if ("PIT".equals(nearRes) || "PIT".equals(farRes)) {
                desc = "深坑";
            } else if ("WATER".equals(nearRes) || "WATER".equals(farRes)) {
                desc = "水域";
            } else if ("CLIFF".equals(nearRes) || "CLIFF".equals(farRes)) {
                desc = "高坡";
            } else {
                desc = "平畅";
            }
            if (i > 0) sb.append(' ');
            sb.append(labels[i]).append(':').append(desc);
        }
        if (lowCeiling) {
            sb.append(" 顶:矮(头顶有方块)");
        }
        return sb.toString();
    }

    private static String probeColumn(ClientWorld world, int x, int playerY, int z) {
        if (!world.isChunkLoaded(x >> 4, z >> 4)) {
            return "OPEN";
        }
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int dy = 2; dy >= -3; dy--) {
            m.set(x, playerY + dy, z);
            if (world.getBlockState(m).isOf(Blocks.LAVA)) {
                return "LAVA";
            }
        }
        for (int dy = 3; dy >= -5; dy--) {
            int y = playerY + dy;
            m.set(x, y, z);
            BlockState g = world.getBlockState(m);
            boolean gWater = g.isOf(Blocks.WATER);
            boolean gSolid = !g.isAir() && !g.getCollisionShape(world, m).isEmpty();
            if (!gSolid && !gWater) {
                continue;
            }
            BlockPos h1 = m.set(x, y + 1, z).toImmutable();
            BlockState s1 = world.getBlockState(h1);
            BlockPos h2 = new BlockPos(x, y + 2, z);
            BlockState s2 = world.getBlockState(h2);
            boolean open1 = s1.getCollisionShape(world, h1).isEmpty() && !s1.isOf(Blocks.LAVA);
            boolean open2 = s2.getCollisionShape(world, h2).isEmpty() && !s2.isOf(Blocks.LAVA);
            if (open1 && open2) {
                if (dy <= -5) return "PIT";
                if (gWater || s1.isOf(Blocks.WATER)) return "WATER";
                if (dy >= 3) return "CLIFF";
                return "OPEN";
            }
        }
        // Check whether player height was blocked by a solid wall vs open over a deep pit
        BlockPos p1 = new BlockPos(x, playerY + 1, z);
        BlockPos p2 = new BlockPos(x, playerY + 2, z);
        if (!world.getBlockState(p1).getCollisionShape(world, p1).isEmpty()
                || !world.getBlockState(p2).getCollisionShape(world, p2).isEmpty()) {
            return "WALL";
        }
        return "PIT";
    }

    public static String compassDir(double dx, double dz) {
        if (Math.abs(dx) < 0.01 && Math.abs(dz) < 0.01) {
            return "原地";
        }
        double deg = Math.toDegrees(Math.atan2(dz, dx));
        if (deg >= -22.5 && deg < 22.5) return "东E";
        if (deg >= 22.5 && deg < 67.5) return "东南SE";
        if (deg >= 67.5 && deg < 112.5) return "南S";
        if (deg >= 112.5 && deg < 157.5) return "西南SW";
        if (deg >= 157.5 || deg < -157.5) return "西W";
        if (deg >= -157.5 && deg < -112.5) return "西北NW";
        if (deg >= -112.5 && deg < -67.5) return "北N";
        return "东北NE";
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
            obj.addProperty("dir", compassDir(e.getX() - player.getX(), e.getZ() - player.getZ()));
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
        BlockPos.Mutable cursor = new BlockPos.Mutable();
        Map<String, BlockSummary> summaries = new HashMap<>();

        for (int dx = -BLOCK_SCAN_RADIUS_XZ; dx <= BLOCK_SCAN_RADIUS_XZ; dx++) {
            for (int dz = -BLOCK_SCAN_RADIUS_XZ; dz <= BLOCK_SCAN_RADIUS_XZ; dz++) {
                for (int dy = -BLOCK_SCAN_DOWN; dy <= BLOCK_SCAN_UP; dy++) {
                    cursor.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                    BlockState state = world.getBlockState(cursor);
                    if (state.isAir()) continue;
                    String idStr = classifyBlock(state.getBlock());
                    if (idStr.isEmpty()) continue;
                    if (ActionExecutor.isProtectedBlock(cursor) || ActionExecutor.isTemporarilyUnreachable(cursor)) continue;

                    double distSq = center.getSquaredDistance(cursor);
                    double effectiveDistSq = distSq
                            + (Math.abs(dy) > 3 ? 25.0 : 0.0)
                            + (hasExposedFace(world, cursor) ? 0.0 : 64.0);

                    BlockSummary summary = summaries.get(idStr);
                    if (summary == null) {
                        summaries.put(idStr, new BlockSummary(idStr, cursor.toImmutable(), distSq, effectiveDistSq, 1));
                    } else {
                        summary.count++;
                        if (effectiveDistSq < summary.bestScore) {
                            summary.bestScore = effectiveDistSq;
                            summary.closestDistSq = distSq;
                            summary.closestPos = cursor.toImmutable();
                        }
                    }
                }
            }
        }

        List<BlockSummary> list = new ArrayList<>(summaries.values());
        list.sort(Comparator.comparingDouble(b -> b.bestScore));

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
            obj.addProperty("dir", compassDir(
                    b.closestPos.getX() + 0.5 - player.getX(),
                    b.closestPos.getZ() + 0.5 - player.getZ()));
            arr.add(obj);
        }
        return arr;
    }

    private static boolean hasExposedFace(ClientWorld world, BlockPos pos) {
        BlockPos.Mutable adj = new BlockPos.Mutable();
        for (Direction dir : Direction.values()) {
            adj.set(pos.getX() + dir.getOffsetX(), pos.getY() + dir.getOffsetY(), pos.getZ() + dir.getOffsetZ());
            if (world.getBlockState(adj).getCollisionShape(world, adj).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static String classifyBlock(Block block) {
        return INTERESTING_CACHE.computeIfAbsent(block, b -> {
            String id = Registries.BLOCK.getId(b).toString();
            return isInterestingBlock(id) ? id : "";
        });
    }

    private static boolean isInterestingBlock(String id) {
        // Always include non-vanilla modded blocks (excluding obvious filler)
        if (!id.startsWith("minecraft:")) {
            return true;
        }
        String path = id.substring("minecraft:".length());
        return path.endsWith("_log")
                || path.endsWith("_wood")
                || path.endsWith("_stem")
                || path.endsWith("_ore")
                || path.endsWith("_bed")
                || path.endsWith("_door")
                || path.endsWith("_fence_gate")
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
                || path.equals("melon")
                || path.equals("pumpkin")
                || path.equals("farmland")
                || path.equals("hay_block")
                || path.equals("spawner")
                || path.equals("obsidian")
                || path.equals("nether_portal")
                || path.equals("end_portal_frame")
                || path.equals("enchanting_table")
                || path.equals("anvil")
                || path.equals("bookshelf")
                || path.equals("bell")
                || path.equals("campfire")
                || path.equals("soul_campfire")
                || path.equals("lantern")
                || path.equals("ladder")
                || path.equals("composter")
                || path.equals("lectern")
                || path.equals("grindstone")
                || path.equals("stonecutter")
                || path.equals("smithing_table")
                || path.equals("brewing_stand");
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
        double bestScore;
        int count;

        BlockSummary(String id, BlockPos closestPos, double closestDistSq, double bestScore, int count) {
            this.id = id;
            this.closestPos = closestPos;
            this.closestDistSq = closestDistSq;
            this.bestScore = bestScore;
            this.count = count;
        }
    }
}
