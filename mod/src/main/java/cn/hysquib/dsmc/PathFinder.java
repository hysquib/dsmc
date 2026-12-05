package cn.hysquib.dsmc;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Bounded 3D voxel A* pathfinder for real-player survival movement in 1.21.1 Fabric.
 * Handles 1-block step-ups, up-to-3-block drops, wooden doors/fence gates, water avoidance,
 * fence/wall avoidance (collision height > 1.25), hazard avoidance, no-corner-cutting diagonals,
 * directed edge penalties, and explicit COMPLETE / PARTIAL / NONE path outcomes.
 */
public class PathFinder {

    public enum PathStatus {
        COMPLETE,
        PARTIAL,
        NONE
    }

    public record PathResult(PathStatus status, List<BlockPos> waypoints) {
        public boolean isEmpty() {
            return waypoints == null || waypoints.isEmpty();
        }
    }

    private static final int[][] DIRS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1},
            {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
    };

    private static final class Node {
        final BlockPos pos;
        final double floorY;
        final Node parent;
        final double g;
        final double h;
        final double f;

        Node(BlockPos pos, double floorY, Node parent, double g, double h) {
            this.pos = pos;
            this.floorY = floorY;
            this.parent = parent;
            this.g = g;
            this.h = h;
            this.f = g + h;
        }
    }

    public static long edgeKey(BlockPos from, BlockPos to) {
        return from.asLong() * 31L ^ Long.rotateLeft(to.asLong(), 17);
    }

    public static double arrivalYTolerance(double stopRadius) {
        return Math.max(2.0, stopRadius);
    }

    public static boolean isWithinArrival(
            double px,
            double py,
            double pz,
            double tx,
            double ty,
            double tz,
            double stopRadius,
            boolean checkY
    ) {
        double hDist = Math.hypot(px - tx, pz - tz);
        if (hDist > stopRadius) return false;
        if (!checkY) return true;
        return Math.abs(py - ty) <= arrivalYTolerance(stopRadius);
    }

    public static boolean isHazard(ClientWorld world, BlockPos pos) {
        Block block = world.getBlockState(pos).getBlock();
        return block == Blocks.LAVA
                || block == Blocks.FIRE
                || block == Blocks.SOUL_FIRE
                || block == Blocks.CACTUS
                || block == Blocks.SWEET_BERRY_BUSH
                || block == Blocks.MAGMA_BLOCK
                || block == Blocks.POWDER_SNOW
                || block == Blocks.CAMPFIRE
                || block == Blocks.SOUL_CAMPFIRE;
    }

    private static boolean isOpenableDoorOrGate(ClientWorld world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        return (state.getBlock() instanceof DoorBlock door && door.getBlockSetType().canOpenByHand())
                || (state.getBlock() instanceof FenceGateBlock);
    }

    public static boolean isFeetPassable(ClientWorld world, BlockPos pos) {
        if (isHazard(world, pos)) return false;
        if (isOpenableDoorOrGate(world, pos)) return true;
        VoxelShape sh = world.getBlockState(pos).getCollisionShape(world, pos);
        return sh.isEmpty() || sh.getMax(Direction.Axis.Y) <= 0.25;
    }

    public static boolean isHeadClear(ClientWorld world, BlockPos pos) {
        if (isHazard(world, pos)) return false;
        BlockState state = world.getBlockState(pos);
        if (state.getBlock() instanceof DoorBlock door && door.getBlockSetType().canOpenByHand()) {
            return true;
        }
        return state.getCollisionShape(world, pos).isEmpty();
    }

    /**
     * Returns the exact standable Y coordinate when the player's feet occupy {@code p},
     * or {@code Double.NaN} if {@code p} cannot be stood in/on safely.
     */
    public static double getStandableFloorY(ClientWorld world, BlockPos p) {
        if (isHazard(world, p) || isHazard(world, p.up())) {
            return Double.NaN;
        }

        BlockState stateAtP = world.getBlockState(p);
        if (stateAtP.isOf(Blocks.WATER) && isHeadClear(world, p.up()) && !world.getBlockState(p.up()).isOf(Blocks.WATER)) {
            return p.getY() + 0.6;
        }

        if (!isOpenableDoorOrGate(world, p)) {
            VoxelShape sShape = stateAtP.getCollisionShape(world, p);
            if (!sShape.isEmpty()) {
                double sMax = sShape.getMax(Direction.Axis.Y);
                if (sMax > 0.25 && sMax <= 0.75 && isHeadClear(world, p.up()) && isHeadClear(world, p.up(2))) {
                    return p.getY() + sMax;
                }
                if (sMax > 0.25) {
                    return Double.NaN;
                }
            }
        }

        if (!isFeetPassable(world, p) || !isHeadClear(world, p.up())) {
            return Double.NaN;
        }

        BlockPos below = p.down();
        if (isHazard(world, below)) {
            return Double.NaN;
        }
        if (world.getBlockState(below).isOf(Blocks.WATER)) {
            return p.getY() - 0.2;
        }

        VoxelShape bShape = world.getBlockState(below).getCollisionShape(world, below);
        if (bShape.isEmpty()) {
            return Double.NaN;
        }
        double bMax = bShape.getMax(Direction.Axis.Y);
        if (bMax > 0.75 && bMax <= 1.25) {
            return below.getY() + bMax;
        }
        return Double.NaN;
    }

    public static PathResult findPath(
            ClientWorld world,
            BlockPos rawStart,
            BlockPos rawGoal,
            double stopRadius,
            boolean checkY,
            int maxNodes,
            Set<BlockPos> penaltyBlocks,
            Set<Long> penaltyEdges
    ) {
        if (world == null || rawStart == null || rawGoal == null) {
            return new PathResult(PathStatus.NONE, Collections.emptyList());
        }

        BlockPos startPos = rawStart;
        double startFloorY = getStandableFloorY(world, rawStart);
        if (Double.isNaN(startFloorY)) {
            double downY = getStandableFloorY(world, rawStart.down());
            if (!Double.isNaN(downY)) {
                startPos = rawStart.down();
                startFloorY = downY;
            } else {
                double upY = getStandableFloorY(world, rawStart.up());
                if (!Double.isNaN(upY)) {
                    startPos = rawStart.up();
                    startFloorY = upY;
                } else {
                    startFloorY = rawStart.getY();
                }
            }
        }

        if (isWithinArrival(startPos.getX() + 0.5, startFloorY, startPos.getZ() + 0.5,
                rawGoal.getX() + 0.5, rawGoal.getY(), rawGoal.getZ() + 0.5, stopRadius, checkY)) {
            return new PathResult(PathStatus.COMPLETE, Collections.emptyList());
        }

        double startH = heuristic(startPos, rawGoal, checkY);
        Node startNode = new Node(startPos, startFloorY, null, 0.0, startH);
        Node bestFallback = startNode;

        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(n -> n.f));
        Map<Long, Double> bestG = new HashMap<>();
        Set<Long> closed = new HashSet<>();

        open.add(startNode);
        bestG.put(startPos.asLong(), 0.0);

        int expanded = 0;

        while (!open.isEmpty() && expanded < maxNodes) {
            Node cur = open.poll();
            long curKey = cur.pos.asLong();
            if (closed.contains(curKey)) continue;
            closed.add(curKey);
            expanded++;

            if (cur.g >= 1.0 && cur.h < bestFallback.h) {
                bestFallback = cur;
            }

            if (isWithinArrival(cur.pos.getX() + 0.5, cur.floorY, cur.pos.getZ() + 0.5,
                    rawGoal.getX() + 0.5, rawGoal.getY(), rawGoal.getZ() + 0.5, stopRadius, checkY)) {
                return new PathResult(PathStatus.COMPLETE, reconstruct(cur));
            }

            int cx = cur.pos.getX();
            int cy = cur.pos.getY();
            int cz = cur.pos.getZ();

            for (int[] d : DIRS) {
                int dx = d[0];
                int dz = d[1];
                boolean isDiag = (dx != 0 && dz != 0);

                // Prevent corner-cutting on diagonal steps so player hitbox (0.6m) never snags on corners
                if (isDiag) {
                    BlockPos c1 = new BlockPos(cx + dx, cy, cz);
                    BlockPos c2 = new BlockPos(cx, cy, cz + dz);
                    if (!isFeetPassable(world, c1) || !isHeadClear(world, c1.up())
                            || !isFeetPassable(world, c2) || !isHeadClear(world, c2.up())) {
                        continue;
                    }
                }

                int nx = cx + dx;
                int nz = cz + dz;

                for (int ny = cy + 1; ny >= cy - 3; ny--) {
                    BlockPos cand = new BlockPos(nx, ny, nz);
                    double nFloorY = getStandableFloorY(world, cand);
                    if (Double.isNaN(nFloorY)) {
                        continue;
                    }

                    // Step-up check
                    if (nFloorY > cur.floorY + 0.05) {
                        if (nFloorY - cur.floorY > 1.15) {
                            break;
                        }
                        if (nFloorY - cur.floorY > 0.55 && !isHeadClear(world, cur.pos.up(2))) {
                            break;
                        }
                    }

                    // Drop-down check
                    if (cur.floorY - nFloorY > 0.55) {
                        if (cur.floorY - nFloorY > 3.1) {
                            break;
                        }
                        BlockPos edgeFeet = new BlockPos(nx, cy, nz);
                        BlockPos edgeHead = new BlockPos(nx, cy + 1, nz);
                        if (!isFeetPassable(world, edgeFeet) || !isHeadClear(world, edgeHead)) {
                            break;
                        }
                    }

                    double stepCost = isDiag ? 1.414 : 1.0;
                    if (nFloorY > cur.floorY + 0.55) {
                        stepCost += 0.75;
                    }
                    if (world.getBlockState(cand).isOf(Blocks.WATER)) {
                        stepCost += 2.2;
                    }
                    if (penaltyBlocks != null && penaltyBlocks.contains(cand)) {
                        stepCost += 15.0;
                    }
                    if (penaltyEdges != null && penaltyEdges.contains(edgeKey(cur.pos, cand))) {
                        stepCost += 25.0;
                    }

                    double ng = cur.g + stepCost;
                    long nKey = cand.asLong();
                    if (closed.contains(nKey)) {
                        break;
                    }
                    Double prevG = bestG.get(nKey);
                    if (prevG == null || ng < prevG) {
                        bestG.put(nKey, ng);
                        open.add(new Node(cand, nFloorY, cur, ng, heuristic(cand, rawGoal, checkY)));
                    }
                    break; // examine only the highest standable surface at (nx, nz)
                }
            }
        }

        // Return PARTIAL only if it genuinely moves meaningfully closer to the goal; otherwise NONE!
        if (bestFallback != startNode && bestFallback.h < startH - 0.5) {
            return new PathResult(PathStatus.PARTIAL, reconstruct(bestFallback));
        }
        return new PathResult(PathStatus.NONE, Collections.emptyList());
    }

    private static double heuristic(BlockPos a, BlockPos b, boolean checkY) {
        double dx = Math.abs(a.getX() - b.getX());
        double dz = Math.abs(a.getZ() - b.getZ());
        double dy = checkY ? Math.abs(a.getY() - b.getY()) : 0.0;
        double diag = Math.min(dx, dz);
        double straight = Math.max(dx, dz) - diag;
        return (diag * 1.414 + straight + dy * 1.2) * 1.05;
    }

    private static List<BlockPos> reconstruct(Node end) {
        List<BlockPos> path = new ArrayList<>();
        Node cur = end;
        while (cur != null && cur.parent != null) {
            path.add(cur.pos);
            cur = cur.parent;
        }
        Collections.reverse(path);
        return path;
    }
}
