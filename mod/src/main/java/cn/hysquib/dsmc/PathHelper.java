package cn.hysquib.dsmc;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;

public class PathHelper {
    private static long lastDoorInteractMs = 0L;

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
     * door/gate opening, wall slide deflection, water swimming & shore climbing, and lava avoidance.
     */
    public static void steerTowards(MinecraftClient client, double tx, double ty, double tz, boolean sprint) {
        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        if (player == null || world == null) return;

        boolean inFluid = isInFluidHazard(player);
        double dx = tx - player.getX();
        double dz = tz - player.getZ();
        float desiredYaw = (float) (MathHelper.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float yawErr = Math.abs(MathHelper.wrapDegrees(desiredYaw - player.getYaw()));

        double lookY = inFluid ? (player.getEyeY() + 0.25) : player.getEyeY();
        lookAt(player, tx, lookY, tz, yawErr > 50.0f ? 45.0f : 30.0f);

        // Anti-overshoot pivot rule: pivot cleanly in place on sharp 90/180 turns instead of sprinting into walls/void
        if (yawErr > 65.0f && !inFluid) {
            client.options.forwardKey.setPressed(false);
            client.options.sprintKey.setPressed(false);
            client.options.rightKey.setPressed(false);
            client.options.leftKey.setPressed(false);
            client.options.jumpKey.setPressed(false);
            return;
        }

        double rad = Math.toRadians(player.getYaw());
        double fwdX = -Math.sin(rad);
        double fwdZ = Math.cos(rad);

        BlockPos nearAhead = BlockPos.ofFloored(player.getX() + fwdX * 0.65, player.getY(), player.getZ() + fwdZ * 0.65);
        BlockPos farAhead = BlockPos.ofFloored(player.getX() + fwdX * 1.15, player.getY(), player.getZ() + fwdZ * 1.15);

        // Auto-open closed wooden doors and fence gates ahead
        if (!tryOpenDoorOrGate(client, player, world, nearAhead)) {
            tryOpenDoorOrGate(client, player, world, nearAhead.up());
        }

        // Basic lava avoidance (unless already in lava, in which case jump & swim out!)
        if (!player.isInLava() && (isLava(world, nearAhead) || isLava(world, nearAhead.down()) || isLava(world, farAhead.down()))) {
            client.options.forwardKey.setPressed(false);
            client.options.rightKey.setPressed(true);
            client.options.jumpKey.setPressed(false);
            return;
        }

        client.options.leftKey.setPressed(false);
        client.options.backKey.setPressed(false);
        client.options.forwardKey.setPressed(true);
        client.options.sprintKey.setPressed(sprint && player.getHungerManager().getFoodLevel() > 6 && !inFluid);

        boolean needJump = false;
        BlockPos playerFeet = player.getBlockPos();
        boolean headRoomToJump = world.getBlockState(playerFeet.up(2)).getCollisionShape(world, playerFeet.up(2)).isEmpty();
        if (inFluid) {
            // Always tread water / swim upward and hop onto shoreline blocks
            needJump = true;
        } else if (player.isOnGround() && headRoomToJump) {
            // 1. Proactive look-ahead at 0.65m and 1.15m for jumpable <= 1.25m steps (excludes 1.5m fences/walls!)
            if (shouldStepJump(world, nearAhead) || shouldStepJump(world, farAhead)) {
                needJump = true;
            }
            // 2. Target is higher and we're close to a step-up waypoint
            if (!needJump && ty > player.getY() + 0.45 && Math.hypot(dx, dz) < 1.5 && shouldStepJump(world, nearAhead)) {
                needJump = true;
            }
            // 3. Fallback if physics reports collision with a jumpable block (not 1.5m fence/wall/2-high wall)
            if (!needJump && player.horizontalCollision && shouldStepJump(world, nearAhead)) {
                needJump = true;
            }
        }

        // Wall/fence slide deflection when blocked by non-jumpable barrier (only if right side isn't also a wall)
        BlockPos rightPos = BlockPos.ofFloored(player.getX() - fwdZ * 0.8, player.getY(), player.getZ() + fwdX * 0.8);
        boolean rightClear = world.getBlockState(rightPos).getCollisionShape(world, rightPos).isEmpty()
                && world.getBlockState(rightPos.up()).getCollisionShape(world, rightPos.up()).isEmpty();
        boolean slideWall = !inFluid && player.horizontalCollision && !needJump && rightClear;
        client.options.rightKey.setPressed(slideWall);
        client.options.jumpKey.setPressed(needJump);
    }

    private static boolean tryOpenDoorOrGate(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        boolean openable = (state.getBlock() instanceof DoorBlock door && door.getBlockSetType().canOpenByHand() && !state.get(DoorBlock.OPEN))
                || (state.getBlock() instanceof FenceGateBlock && !state.get(FenceGateBlock.OPEN));
        if (!openable) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - lastDoorInteractMs > 600L && client.interactionManager != null) {
            lastDoorInteractMs = now;
            Vec3d center = Vec3d.ofCenter(pos);
            Direction face = Direction.getFacing(
                    player.getEyePos().x - center.x,
                    player.getEyePos().y - center.y,
                    player.getEyePos().z - center.z);
            client.interactionManager.interactBlock(player, Hand.MAIN_HAND, new BlockHitResult(center, face, pos, false));
            player.swingHand(Hand.MAIN_HAND);
        }
        return true;
    }

    private static boolean shouldStepJump(ClientWorld world, BlockPos feetPos) {
        BlockState feetState = world.getBlockState(feetPos);
        VoxelShape feetShape = feetState.getCollisionShape(world, feetPos);
        if (feetShape.isEmpty() || feetShape.getMax(Direction.Axis.Y) > 1.25) {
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
