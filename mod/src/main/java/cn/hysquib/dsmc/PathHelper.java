package cn.hysquib.dsmc;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

public class PathHelper {

    public static boolean isInFluidHazard(ClientPlayerEntity player) {
        return player != null && (player.isTouchingWater() || player.isSubmergedInWater() || player.isInLava());
    }

    public static void lookAt(ClientPlayerEntity player, double tx, double ty, double tz, float maxTurnDeg) {
        Vec3d eye = player.getEyePos();
        double dx = tx - eye.x;
        double dy = ty - eye.y;
        double dz = tz - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);

        float targetYaw = (float) (MathHelper.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float targetPitch = (float) (-(MathHelper.atan2(dy, horiz) * (180.0 / Math.PI)));
        targetPitch = MathHelper.clamp(targetPitch, -89.0f, 89.0f);

        float yawDiff = MathHelper.wrapDegrees(targetYaw - player.getYaw());
        float pitchDiff = targetPitch - player.getPitch();

        float newYaw = player.getYaw() + MathHelper.clamp(yawDiff, -maxTurnDeg, maxTurnDeg);
        float newPitch = MathHelper.clamp(player.getPitch() + MathHelper.clamp(pitchDiff, -maxTurnDeg, maxTurnDeg), -89.0f, 89.0f);

        player.setYaw(newYaw);
        player.setPitch(newPitch);
    }

    public static void releaseMovementKeys(MinecraftClient client) {
        if (client == null || client.options == null) return;
        client.options.forwardKey.setPressed(false);
        client.options.backKey.setPressed(false);
        client.options.leftKey.setPressed(false);
        client.options.rightKey.setPressed(false);
        client.options.sprintKey.setPressed(false);
        client.options.sneakKey.setPressed(false);
        // Never release jumpKey while in water/lava so she always treads water & surfaces!
        if (!isInFluidHazard(client.player)) {
            client.options.jumpKey.setPressed(false);
        } else {
            client.options.jumpKey.setPressed(true);
        }
    }

    public static void releaseAllKeys(MinecraftClient client) {
        releaseMovementKeys(client);
        if (client == null || client.options == null) return;
        client.options.useKey.setPressed(false);
        client.options.attackKey.setPressed(false);
    }

    /**
     * Always-on buoyancy/swimming safety called on START_CLIENT_TICK before player.tickMovement().
     * Ensures the player never sinks or drowns even while idle, mining, or waiting for DeepSeek.
     */
    public static void maintainBuoyancy(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.options == null || !player.isAlive()) return;

        if (isInFluidHazard(player)) {
            client.options.jumpKey.setPressed(true);
            // If submerged underwater, tilt slightly up to surface quickly
            if (player.isSubmergedInWater() && player.getPitch() > 10.0f) {
                player.setPitch(-15.0f);
            }
        }
    }

    /**
     * Steers the player smoothly toward (tx, ty, tz) with reliable obstacle jumping,
     * water swimming & shore climbing, and basic lava avoidance.
     */
    public static void steerTowards(MinecraftClient client, double tx, double ty, double tz, boolean sprint) {
        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        if (player == null || world == null) return;

        boolean inFluid = isInFluidHazard(player);
        double lookY = inFluid ? (player.getEyeY() + 0.25) : player.getEyeY();
        lookAt(player, tx, lookY, tz, 28.0f);

        double rad = Math.toRadians(player.getYaw());
        double fwdX = -Math.sin(rad);
        double fwdZ = Math.cos(rad);

        BlockPos nearAhead = BlockPos.ofFloored(player.getX() + fwdX * 0.65, player.getY(), player.getZ() + fwdZ * 0.65);
        BlockPos farAhead = BlockPos.ofFloored(player.getX() + fwdX * 1.15, player.getY(), player.getZ() + fwdZ * 1.15);

        // Basic lava avoidance (unless already in lava, in which case jump & swim out!)
        if (!player.isInLava() && (isLava(world, nearAhead) || isLava(world, nearAhead.down()) || isLava(world, farAhead.down()))) {
            client.options.forwardKey.setPressed(false);
            client.options.rightKey.setPressed(true);
            client.options.jumpKey.setPressed(false);
            return;
        }

        client.options.rightKey.setPressed(false);
        client.options.leftKey.setPressed(false);
        client.options.backKey.setPressed(false);
        client.options.forwardKey.setPressed(true);
        client.options.sprintKey.setPressed(sprint && player.getHungerManager().getFoodLevel() > 6 && !inFluid);

        boolean needJump = false;
        if (inFluid) {
            // Always tread water / swim upward and hop onto shoreline blocks
            needJump = true;
        } else if (player.isOnGround()) {
            // 1. Physics engine directly reports colliding with a step/block/slab/fence
            if (player.horizontalCollision) {
                needJump = true;
            }
            // 2. Proactive look-ahead at 0.65m and 1.15m for 1-block steps
            if (!needJump && (shouldStepJump(world, nearAhead) || shouldStepJump(world, farAhead))) {
                needJump = true;
            }
            // 3. Target is higher and we're close to a slope
            if (!needJump && ty > player.getY() + 0.6 && !world.getBlockState(nearAhead).getCollisionShape(world, nearAhead).isEmpty()) {
                needJump = true;
            }
        }

        client.options.jumpKey.setPressed(needJump);
    }

    private static boolean shouldStepJump(ClientWorld world, BlockPos feetPos) {
        BlockState feetState = world.getBlockState(feetPos);
        if (feetState.getCollisionShape(world, feetPos).isEmpty()) {
            return false;
        }
        BlockState headState = world.getBlockState(feetPos.up());
        BlockState aboveHeadState = world.getBlockState(feetPos.up(2));
        return headState.getCollisionShape(world, feetPos.up()).isEmpty()
                && aboveHeadState.getCollisionShape(world, feetPos.up(2)).isEmpty();
    }

    private static boolean isLava(ClientWorld world, BlockPos pos) {
        return world.getBlockState(pos).isOf(Blocks.LAVA);
    }
}
