package dev.example.minerays;

import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Snapshot of the world. Copied on the main thread; worker rays only read this. */
final class World {
    static final class Sec {
        final BlockState[] states = new BlockState[4096];
        final byte[] light = new byte[4096];
        final Map<Integer, VoxelShape> shapes = new HashMap<>();
        final Map<Integer, Integer> colors = new HashMap<>();
        long version;
        List<Lights.Source> lights = List.of();
    }

    final Map<Long, Sec> secs = new ConcurrentHashMap<>();
    volatile double sunAngle;
    volatile Vec3 eye = Vec3.ZERO;
    volatile float rain;
    volatile boolean hasSky;
    volatile long timeStep;
    private long counter;

    static long key(int x, int y, int z) { return BlockPos.asLong(x, y, z); }
    private static int index(BlockPos p) { return (p.getY() & 15) << 8 | (p.getZ() & 15) << 4 | (p.getX() & 15); }
    private Sec sec(BlockPos p) { return secs.get(key(p.getX() >> 4, p.getY() >> 4, p.getZ() >> 4)); }

    BlockState state(BlockPos p) { Sec s = sec(p); return s == null ? Blocks.AIR.defaultBlockState() : s.states[index(p)]; }
    int sky(BlockPos p) { Sec s = sec(p); return s == null ? 15 : (s.light[index(p)] >> 4) & 15; }
    int block(BlockPos p) { Sec s = sec(p); return s == null ? 0 : s.light[index(p)] & 15; }
    VoxelShape shape(BlockPos p) { Sec s = sec(p); return s == null ? null : s.shapes.get(index(p)); }
    int mapColor(BlockPos p) { Sec s = sec(p); return s == null ? 0xFFFFFF : s.colors.getOrDefault(index(p), 0xFFFFFF); }

    void environment(Level level) {
        long t = level.getDefaultClockTime();
        sunAngle = (t / 100 * 100 % 24000) / 24000.0 * Math.PI * 2;
        rain = Math.round(level.getRainLevel(1f) * 4) / 4f;
        hasSky = level.dimensionType().hasSkyLight();
        timeStep = t / 200 * 8 + (long) (rain * 4); // Refresh sun shadows about every 10 seconds
    }

    void capture(Level level, int sx, int sy, int sz) {
        var chunk = level.getChunk(sx, sz);
        int index = chunk.getSectionIndexFromSectionY(sy);
        if (index < 0 || index >= chunk.getSections().length) return;
        boolean empty = chunk.getSections()[index].hasOnlyAir(); // Air-only sections still need light values
        Sec n = new Sec();
        var p = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 4096; i++) {
            p.set((sx << 4) + (i & 15), (sy << 4) + (i >> 8), (sz << 4) + (i >> 4 & 15));
            BlockState s = empty ? Blocks.AIR.defaultBlockState() : level.getBlockState(p);
            n.states[i] = s;
            n.light[i] = (byte) (level.getBrightness(LightLayer.SKY, p) << 4 | level.getBrightness(LightLayer.BLOCK, p));
            if (s.isAir()) continue;
            String name = Materials.name(s);
            if (level instanceof net.minecraft.client.multiplayer.ClientLevel cl) {
                if (name.equals("water")) n.colors.put(i, BiomeColors.getAverageWaterColor(cl, p));
                else if (name.endsWith("leaves") || name.equals("vine")) n.colors.put(i, BiomeColors.getAverageFoliageColor(cl, p));
                else if (name.contains("grass") || name.contains("fern")) n.colors.put(i, BiomeColors.getAverageGrassColor(cl, p));
            }
            if (!s.isSolidRender()) n.shapes.put(i, s.getShape(level, p));
        }
        Sec old = secs.get(key(sx, sy, sz));
        if (old != null && Arrays.equals(old.states, n.states) && Arrays.equals(old.light, n.light)) return;
        n.lights = emitters(n, sx, sy, sz);
        n.version = ++counter;
        secs.put(key(sx, sy, sz), n);
    }

    /** Light sources in a section, skipping ones buried among emitters (inside lava). */
    private static List<Lights.Source> emitters(Sec s, int sx, int sy, int sz) {
        List<Lights.Source> out = new ArrayList<>();
        int[] steps = {1, -1, 16, -16, 256, -256};
        for (int i = 0; i < 4096 && out.size() < 256; i++) {
            if (s.states[i].getLightEmission() < 4) continue;
            boolean exposed = false;
            for (int step : steps) {
                int j = i + step;
                if (j < 0 || j >= 4096 || s.states[j].getLightEmission() < 4) { exposed = true; break; }
            }
            if (exposed) out.add(Lights.of(new BlockPos((sx << 4) + (i & 15), (sy << 4) + (i >> 8),
                    (sz << 4) + (i >> 4 & 15)), s.states[i]));
        }
        return out;
    }

    /** Lights in the surrounding 27 sections (light reaches at most 15 blocks). */
    List<Lights.Source> lightsAround(BlockPos p) {
        List<Lights.Source> out = new ArrayList<>();
        for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) for (int z = -1; z <= 1; z++) {
            Sec s = secs.get(key((p.getX() >> 4) + x, (p.getY() >> 4) + y, (p.getZ() >> 4) + z));
            if (s != null) out.addAll(s.lights);
        }
        return out;
    }

    /** Changes whenever any of the surrounding 27 sections changes. */
    long stamp(int sx, int sy, int sz) {
        long v = 0;
        for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) for (int z = -1; z <= 1; z++) {
            Sec s = secs.get(key(sx + x, sy + y, sz + z));
            if (s != null) v = Math.max(v, s.version);
        }
        return v;
    }
}
