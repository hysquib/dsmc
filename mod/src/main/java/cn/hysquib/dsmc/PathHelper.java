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
        client.options.jumpKey.setPressed(false);
        client.options.sprintKey.setPressed(false);
        client.options.sneakKey.setPressed(false);
    }

    public static void releaseAllKeys(MinecraftClient client) {
        releaseMovementKeys(client);
        if (client == null || client.options == null) return;
        client.options.useKey.setPressed(false);
        client.options.attackKey.setPressed(false);
    }

    /**
     * Steers the player smoothly toward (tx, ty, tz) with obstacle jumping, swimming,
     * and basic lava/cliff avoidance.
     */
    public static void steerTowards(MinecraftClient client, double tx, double ty, double tz, boolean sprint) {
        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        if (player == null || world == null) return;

        lookAt(player, tx, player.getEyeY(), tz, 25.0f);

        // Compute block directly ahead
        double rad = Math.toRadians(player.getYaw());
        double fwdX = -Math.sin(rad);
        double fwdZ = Math.cos(rad);
        BlockPos aheadFeet = BlockPos.ofFloored(player.getX() + fwdX * 0.9, player.getY(), player.getZ() + fwdZ * 0.9);
        BlockPos aheadHead = aheadFeet.up();
        BlockPos aheadBelow = aheadFeet.down();

        // Basic lava avoidance
        if (isLava(world, aheadFeet) || isLava(world, aheadBelow)) {
            client.options.forwardKey.setPressed(false);
            client.options.rightKey.setPressed(true);
            client.options.jumpKey.setPressed(false);
            return;
        }

        client.options.rightKey.setPressed(false);
        client.options.leftKey.setPressed(false);
        client.options.backKey.setPressed(false);
        client.options.forwardKey.setPressed(true);
        client.options.sprintKey.setPressed(sprint && player.getHungerManager().getFoodLevel() > 6 && !player.isTouchingWater());

        boolean needJump = false;
        if (player.isTouchingWater() || player.isSubmergedInWater()) {
            needJump = true;
        } else if (player.isOnGround()) {
            BlockState feetState = world.getBlockState(aheadFeet);
            BlockState headState = world.getBlockState(aheadHead);
            BlockState aboveHeadState = world.getBlockState(aheadHead.up());
            if (!feetState.getCollisionShape(world, aheadFeet).isEmpty()
                    && headState.getCollisionShape(world, aheadHead).isEmpty()
                    && aboveHeadState.getCollisionShape(world, aheadHead.up()).isEmpty()) {
                needJump = true;
            }
        }
        client.options.jumpKey.setPressed(needJump);
    }

    private static boolean isLava(ClientWorld world, BlockPos pos) {
        return world.getBlockState(pos).isOf(Blocks.LAVA);
    }
}
