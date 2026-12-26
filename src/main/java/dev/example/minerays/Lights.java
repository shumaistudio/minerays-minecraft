package dev.example.minerays;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** Light source data. World keeps a list per chunk section. */
final class Lights {
    record Source(BlockPos pos, Vec3 center, int level, float r, float g, float b) {}

    static Source of(BlockPos pos, BlockState state) {
        float[] c = color(Materials.name(state));
        return new Source(pos, Vec3.atCenterOf(pos), state.getLightEmission(), c[0], c[1], c[2]);
    }

    private static float[] color(String n) {
        if (n.contains("soul")) return new float[]{0.25f, 0.85f, 1.0f};
        if (n.contains("redstone")) return new float[]{1.0f, 0.15f, 0.08f};
        if (n.contains("copper")) return new float[]{0.55f, 1.0f, 0.55f};
        // Plain torches and lanterns give a slightly warm white
        if (n.equals("torch") || n.equals("wall_torch") || n.equals("lantern")) return new float[]{1.0f, 0.87f, 0.70f};
        if (n.contains("sea") || n.contains("conduit") || n.contains("beacon")) return new float[]{0.65f, 0.95f, 1.0f};
        if (n.contains("end_rod") || n.contains("pearlescent")) return new float[]{0.95f, 0.8f, 1.0f};
        if (n.contains("verdant")) return new float[]{0.7f, 1.0f, 0.7f};
        if (n.contains("portal") || n.contains("amethyst") || n.contains("crying")) return new float[]{0.65f, 0.25f, 1.0f};
        if (n.contains("lava") || n.contains("magma") || n.contains("fire")) return new float[]{1.0f, 0.42f, 0.08f};
        return new float[]{1.0f, 0.72f, 0.40f};
    }
}
