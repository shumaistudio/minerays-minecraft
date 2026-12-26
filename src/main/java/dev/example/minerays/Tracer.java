package dev.example.minerays;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import java.util.HashMap;
import java.util.Map;

/** Voxel ray traversal (DDA). Translucent blocks tint the filter. */
final class Tracer {
    record Hit(BlockPos pos, BlockState state, Direction face, Vec3 point, int color) {}

    private final Materials materials;
    private final Map<BlockState, float[]> glassColors = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<BlockState, Integer> kinds = new java.util.concurrent.ConcurrentHashMap<>();

    Tracer(Materials m) { materials = m; }

    void clear() { glassColors.clear(); kinds.clear(); }

    private int kind(BlockState s) {
        return kinds.computeIfAbsent(s, k -> k.isSolidRender() ? 1
                : k.getFluidState().is(FluidTags.WATER) || Materials.name(k).endsWith("leaves") || isTranslucent(k) ? 2 : 3);
    }

    static boolean isTranslucent(BlockState s) {
        String n = Materials.name(s);
        return n.contains("glass") || n.equals("ice") || n.equals("frosted_ice")
                || n.equals("slime_block") || n.equals("honey_block");
    }

    private void applyFilter(World level, BlockPos pos, BlockState s, float[] f) {
        if (isTranslucent(s)) {
            float[] c = glassColors.computeIfAbsent(s, k -> average(level, pos, s));
            float k = Materials.name(s).contains("stained") ? (float) Math.min(1, c[3] * 1.8 * glassStrength) : c[3];
            for (int i = 0; i < 3; i++) f[i] *= 1 - k + k * c[i];
        }
    }

    private float[] average(World level, BlockPos pos, BlockState s) {
        var tex = materials.get(s, Direction.NORTH);
        float r = 0, g = 0, b = 0, a = 0;
        for (int c : tex.color) {
            float al = (c >>> 24) / 255f;
            r += ((c >> 16) & 255) / 255f * al;
            g += ((c >> 8) & 255) / 255f * al;
            b += (c & 255) / 255f * al;
            a += al;
        }
        if (a == 0) return new float[]{1, 1, 1, 0};
        return new float[]{r / a, g / a, b / a, Math.min(0.85f, a / tex.color.length)};
    }

    volatile double textureRange = 16;
    volatile double glassStrength = 1;

    /** Hit on an opaque texel. Translucent texels tint the filter and pass. */
    private Hit textured(World level, BlockPos pos, BlockState s, java.util.List<Materials.Plane> planes,
                         Vec3 o, Vec3 d, double max, float[] filter) {
        Vec3 off = s.getOffset(pos);
        double ox = o.x - pos.getX() - off.x, oy = o.y - pos.getY() - off.y, oz = o.z - pos.getZ() - off.z;
        double best = max;
        Vec3 bestNormal = null;
        int bestColor = 0;
        for (var p : planes) {
            Vec3 a = p.a(), b = p.b(), n = a.cross(b);
            double den = d.dot(n);
            if (Math.abs(den) < 1e-9) continue;
            double t = ((p.o().x - ox) * n.x + (p.o().y - oy) * n.y + (p.o().z - oz) * n.z) / den;
            if (t < 1e-4 || t >= best) continue;
            double hx = ox + d.x * t - p.o().x, hy = oy + d.y * t - p.o().y, hz = oz + d.z * t - p.o().z;
            double u = (hx * a.x + hy * a.y + hz * a.z) / a.lengthSqr();
            double v = (hx * b.x + hy * b.y + hz * b.z) / b.lengthSqr();
            if (u < 0 || u > 1 || v < 0 || v > 1) continue;
            double s0 = u, t0 = v;
            if (p.rot() == 90) { s0 = v; t0 = 1 - u; }
            else if (p.rot() == 180) { s0 = 1 - u; t0 = 1 - v; }
            else if (p.rot() == 270) { s0 = 1 - v; t0 = u; }
            int size = (int) Math.round(Math.sqrt(p.tex().length));
            int px = Math.clamp((int) ((p.uv()[0] + (p.uv()[2] - p.uv()[0]) * s0) / 16 * size), 0, size - 1);
            int py = Math.clamp((int) ((p.uv()[1] + (p.uv()[3] - p.uv()[1]) * t0) / 16 * size), 0, size - 1);
            int c = p.tex()[py * size + px];
            float alpha = (c >>> 24) / 255f;
            if (alpha < 0.1f) continue; // Transparent pixels let the ray through
            if (alpha < 0.9f) { // Stained glass etc.
                if (filter != null) {
                    float k = Materials.name(s).contains("stained")
                            ? (float) Math.min(1, alpha * 1.3 * glassStrength) : alpha * 0.6f;
                    for (int i = 0; i < 3; i++) filter[i] *= 1 - k + k * ((c >> (16 - 8 * i)) & 255) / 255f;
                }
                continue;
            }
            best = t;
            bestNormal = den > 0 ? n.scale(-1) : n;
            if (p.tinted()) {
                int m = level.mapColor(pos);
                c = 0xFF000000 | ((c >> 16 & 255) * (m >> 16 & 255) / 255) << 16
                        | ((c >> 8 & 255) * (m >> 8 & 255) / 255) << 8 | (c & 255) * (m & 255) / 255;
            }
            bestColor = c;
        }
        if (bestNormal == null) return null;
        Vec3 m = bestNormal;
        double x = Math.abs(m.x), y = Math.abs(m.y), z = Math.abs(m.z);
        Direction face = y >= x && y >= z ? (m.y > 0 ? Direction.UP : Direction.DOWN)
                : x >= z ? (m.x > 0 ? Direction.EAST : Direction.WEST) : (m.z > 0 ? Direction.SOUTH : Direction.NORTH);
        return new Hit(pos.immutable(), s, face, o.add(d.scale(best)), bestColor);
    }

    /** Returns the hit, or null. d must be normalized. */
    Hit trace(World level, Vec3 o, Vec3 d, double max, float[] filter) {
        int x = (int) Math.floor(o.x), y = (int) Math.floor(o.y), z = (int) Math.floor(o.z);
        int sx = d.x > 0 ? 1 : -1, sy = d.y > 0 ? 1 : -1, sz = d.z > 0 ? 1 : -1;
        double dx = Math.abs(1 / d.x), dy = Math.abs(1 / d.y), dz = Math.abs(1 / d.z);
        double tx = d.x == 0 ? Double.MAX_VALUE : (d.x > 0 ? x + 1 - o.x : o.x - x) * dx;
        double ty = d.y == 0 ? Double.MAX_VALUE : (d.y > 0 ? y + 1 - o.y : o.y - y) * dy;
        double tz = d.z == 0 ? Double.MAX_VALUE : (d.z > 0 ? z + 1 - o.z : o.z - z) * dz;
        double t = 0;
        Direction entered = Direction.UP;
        var pos = new BlockPos.MutableBlockPos();
        Vec3 end = o.add(d.scale(max));
        while (t <= max) {
            pos.set(x, y, z);
            BlockState s = level.state(pos);
            if (!s.isAir()) {
                int kind = kind(s);
                if (kind == 1) {
                    return new Hit(pos.immutable(), s, entered, o.add(d.scale(t)), 0);
                }
                boolean water = s.getFluidState().is(FluidTags.WATER);
                if (water && filter != null) { filter[0] *= 0.80f; filter[1] *= 0.90f; filter[2] *= 0.96f; }
                if (!s.is(net.minecraft.world.level.block.Blocks.WATER)) {
                    var planes = level.eye.distanceToSqr(x + 0.5, y + 0.5, z + 0.5) <= textureRange * textureRange
                            ? materials.planes(s) : java.util.List.<Materials.Plane>of();
                    if (!planes.isEmpty()) {
                        if (filter != null) filter[3] = 1; // Fine geometry: evaluate per texel
                        Hit h = textured(level, pos, s, planes, o, d, max, filter);
                        if (h != null) return h;
                    } else if (Materials.name(s).endsWith("leaves")) {
                        if (filter != null) for (int i = 0; i < 3; i++) filter[i] *= 0.6f; // Far leaves only darken, without tint
                    } else if (isTranslucent(s)) {
                        if (filter != null) applyFilter(level, pos, s, filter);
                    } else {
                        var shape = level.shape(pos);
                        if (shape != null && !shape.isEmpty()) {
                            BlockHitResult h = shape.clip(o, end, pos);
                            if (h != null) return new Hit(pos.immutable(), s, h.getDirection(), h.getLocation(), 0);
                        }
                    }
                }
            }
            if (tx < ty && tx < tz) { x += sx; t = tx; tx += dx; entered = sx > 0 ? Direction.WEST : Direction.EAST; }
            else if (ty < tz) { y += sy; t = ty; ty += dy; entered = sy > 0 ? Direction.DOWN : Direction.UP; }
            else { z += sz; t = tz; tz += dz; entered = sz > 0 ? Direction.NORTH : Direction.SOUTH; }
        }
        return null;
    }
}
