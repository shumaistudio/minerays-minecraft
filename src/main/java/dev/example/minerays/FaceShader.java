package dev.example.minerays;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import java.util.*;

/** Ray traces one face per texel and builds its overlay colors. */
final class FaceShader {
    private final Config cfg;
    private final Materials materials;
    private final Tracer tracer;

    FaceShader(Config c, Materials m, Tracer t) { cfg = c; materials = m; tracer = t; }

    /** Point on a face. (u,v) matches vanilla texture coordinates; h is the water height. */
    static Vec3 point(Direction f, double u, double v, double h) {
        return switch (f) {
            case UP -> new Vec3(u, h, v);
            case DOWN -> new Vec3(u, 0, 1 - v);
            case NORTH -> new Vec3(1 - u, 1 - v, 0);
            case SOUTH -> new Vec3(u, 1 - v, 1);
            case WEST -> new Vec3(0, 1 - v, u);
            case EAST -> new Vec3(1, 1 - v, 1 - u);
        };
    }

    static Vec3 normal(Direction f) { return new Vec3(f.getStepX(), f.getStepY(), f.getStepZ()); }

    /** With upscaling, traces one level coarser and scales back up. */
    int[] shade(World level, BlockPos pos, BlockState state, Direction face, Config.Lod lod, Vec3 eye,
                boolean water, boolean allowUpscale) {
        // 1x1 and 2x2 stay as is, as do cutout blocks so their edges do not blur
        if (!allowUpscale || !cfg.upscaling || lod.res < 4 || !(water || state.isSolidRender()))
            return trace(level, pos, state, face, lod, eye, water);
        var half = new Config.Lod(lod.maxDistance, lod.res / 2, lod.sunSamples, lod.maxLights, lod.aoRays, lod.reflections);
        return upscale(trace(level, pos, state, face, half, eye, water), half.res);
    }

    /** 2x bilinear upscale, blending alpha-premultiplied colors. */
    private static int[] upscale(int[] src, int n) {
        int size = n * 2;
        int[] out = new int[size * size];
        for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) {
            float sx = Math.clamp((x + 0.5f) / 2 - 0.5f, 0, n - 1), sy = Math.clamp((y + 0.5f) / 2 - 0.5f, 0, n - 1);
            int x0 = (int) sx, y0 = (int) sy, x1 = Math.min(x0 + 1, n - 1), y1 = Math.min(y0 + 1, n - 1);
            float fx = sx - x0, fy = sy - y0;
            int[] c = {src[y0 * n + x0], src[y0 * n + x1], src[y1 * n + x0], src[y1 * n + x1]};
            float[] w = {(1 - fx) * (1 - fy), fx * (1 - fy), (1 - fx) * fy, fx * fy};
            float[] sum = {0, 0, 0, 0};
            for (int i = 0; i < 4; i++) {
                float a = (c[i] >>> 24) / 255f * w[i];
                sum[0] += (c[i] >> 16 & 255) / 255f * a;
                sum[1] += (c[i] >> 8 & 255) / 255f * a;
                sum[2] += (c[i] & 255) / 255f * a;
                sum[3] += a;
            }
            out[y * size + x] = pack(sum);
        }
        return out;
    }

    private int[] trace(World level, BlockPos pos, BlockState state, Direction face, Config.Lod lod, Vec3 eye, boolean water) {
        int res = lod.res;
        int[] out = new int[res * res];
        var tex = materials.get(state, face);
        Vec3 n = normal(face), base = Vec3.atLowerCornerOf(pos);
        double h = water ? state.getFluidState().getOwnHeight() : 1;
        Vec3 tu = point(face, 1, 0, h).subtract(point(face, 0, 0, h));
        Vec3 tv = point(face, 0, 1, h).subtract(point(face, 0, 0, h));
        BlockPos outside = water ? pos.above() : pos.relative(face);
        float sky = level.sky(outside) / 15f;

        // Sun and moon
        boolean hasSky = level.hasSky;
        double a = level.sunAngle;
        Vec3 sun = new Vec3(Math.cos(a), Math.sin(a), 0.02).normalize();
        boolean day = sun.y > 0;
        Vec3 key = day ? sun : sun.scale(-1);
        float keyPower = (day ? 1f : 0.18f) * (1 - 0.7f * level.rain);

        // Only lights that can reach this face, strongest first
        Vec3 center = base.add(point(face, 0.5, 0.5, h));
        List<Lights.Source> near = new ArrayList<>();
        if (lod.maxLights > 0 && !water) {
            for (var l : level.lightsAround(pos)) {
                if (l.pos().equals(pos)) continue;
                Vec3 d = l.center().subtract(center);
                if (d.dot(n) > -0.4 && d.lengthSqr() < l.level() * l.level()) near.add(l);
            }
            near.sort(Comparator.comparingDouble(l -> l.center().distanceTo(center) - l.level()));
            if (near.size() > lod.maxLights) near = near.subList(0, lod.maxLights);
        }

        float[][] sunMap = null;
        List<float[][]> lightMaps = new ArrayList<>();
        if (!water) {
            if (hasSky && sky > 0 && n.dot(key) > 0) sunMap = field(res, k -> {
                Vec3 p = base.add(point(face, (k % res + 0.5) / res, (k / res + 0.5) / res, h)).add(n.scale(0.002));
                float[] sum = {0, 0, 0, 0};
                for (int s = 0; s < lod.sunSamples; s++) {
                    float[] f = {1, 1, 1, 0};
                    if (tracer.trace(level, p, s == 0 ? key : jitter(key, s, 0.03), 48, f) == null)
                        for (int c = 0; c < 3; c++) sum[c] += f[c] / lod.sunSamples;
                    sum[3] = Math.max(sum[3], f[3]);
                }
                return sum;
            });
            for (var l : near) lightMaps.add(field(res, k -> {
                Vec3 p = base.add(point(face, (k % res + 0.5) / res, (k / res + 0.5) / res, h)).add(n.scale(0.002));
                Vec3 d = l.center().subtract(p);
                double dist = d.length();
                float[] f = {1, 1, 1, 0};
                var hit = tracer.trace(level, p, d.scale(1 / dist), dist, f);
                return hit != null && !hit.pos().equals(l.pos()) ? new float[]{0, 0, 0, f[3]} : f;
            }));
        }

        float[] aoMap = new float[16];
        Arrays.fill(aoMap, 1);
        if (!water && lod.aoRays > 0) for (int k = 0; k < 16; k++) {
            Vec3 p = base.add(point(face, (k % 4 + 0.5) / 4, (k / 4 + 0.5) / 4, h)).add(n.scale(0.002));
            for (int s = 1; s <= lod.aoRays; s++)
                if (tracer.trace(level, p, jitter(n, s * 7, 0.9), 1.0, null) != null) aoMap[k] -= 0.6f / lod.aoRays;
        }
        boolean cutout = !water && !state.isSolidRender();

        for (int j = 0; j < res; j++) for (int i = 0; i < res; i++) {
            double u = (i + 0.5) / res, v = (j + 0.5) / res;
            Vec3 p = base.add(point(face, u, v, h)).add(n.scale(0.002));

            // PBR maps
            if (cutout && (tex.sample(tex.color, u, v) >>> 24) < 128) continue; // Do not paint leaf holes
            Vec3 nn = n;
            double ao = 1, smooth = defaultSmooth(Materials.name(state)), f0 = 0.04;
            boolean metal = isMetal(Materials.name(state)), emissive = state.getLightEmission() > 0;
            double gx = Math.clamp(u * 4 - 0.5, 0, 3), gy = Math.clamp(v * 4 - 0.5, 0, 3);
            int ix = Math.min((int) gx, 2), iy = Math.min((int) gy, 2);
            double wx = gx - ix, wy = gy - iy;
            double rayAo = (aoMap[iy * 4 + ix] * (1 - wx) + aoMap[iy * 4 + ix + 1] * wx) * (1 - wy)
                    + (aoMap[iy * 4 + ix + 4] * (1 - wx) + aoMap[iy * 4 + ix + 5] * wx) * wy;
            if (tex.normal != null && !water) {
                int c = tex.sample(tex.normal, u, v);
                double nx = ((c >> 16) & 255) / 127.5 - 1, ny = ((c >> 8) & 255) / 127.5 - 1;
                double nz = Math.sqrt(Math.max(0, 1 - nx * nx - ny * ny));
                nn = tu.normalize().scale(nx).add(tv.normalize().scale(ny)).add(n.scale(nz)).normalize();
                ao = (c & 255) / 255.0;
            }
            if (tex.spec != null && !water) {
                int c = tex.sample(tex.spec, u, v);
                smooth = ((c >> 16) & 255) / 255.0;
                int g = (c >> 8) & 255, al = c >>> 24;
                metal = g >= 230;
                if (!metal) f0 = g / 255.0;
                if (al > 0 && al < 255) emissive = true;
            }

            int albedo = materials.tint(level, pos, state, face, tex.sample(tex.color, u, v));
            float[] over = {0, 0, 0, 0};

            if (!water && !emissive) {
                // Direct light: sunlight and any translucent tint along the way
                float[] sunLight = sunMap == null || nn.dot(key) <= 0 ? new float[]{0, 0, 0, 0} : sunMap[j * res + i];
                float direct = Math.max(sunLight[0], Math.max(sunLight[1], sunLight[2]));
                double lambert = Math.max(0, nn.dot(key));

                // Block lights
                float lr = 0, lg = 0, lb = 0;
                for (int q = 0; q < near.size(); q++) {
                    var l = near.get(q);
                    Vec3 d = l.center().subtract(p);
                    double dist = d.length();
                    double power = Math.max(0, nn.dot(d.scale(1 / dist))) * Math.max(0, (l.level() - dist) / 15.0);
                    float[] f = lightMaps.get(q)[j * res + i];
                    lr += (float) (l.r() * f[0] * power);
                    lg += (float) (l.g() * f[1] * power);
                    lb += (float) (l.b() * f[2] * power);
                }
                float block = Math.max(lr, Math.max(lg, lb));

                double lit = direct * (0.35 + 0.65 * lambert) * keyPower;
                double shadow = hasSky ? cfg.shadowStrength * sky * (day ? 1 : 0.35) * (1 - lit) : 0;
                shadow = Math.max(0, shadow - block * 0.5) + (1 - ao * rayAo) * 0.5;
                blend(over, 0, 0, 0, (float) Math.min(0.75, shadow));

                float warm = day ? warmth(sun.y) : 0;
                if (warm > 0 && direct > 0) // Sunlit faces at dawn and dusk
                    blend(over, 1f, 0.50f, 0.16f, (float) (warm * 0.38 * direct * (0.5 + 0.5 * lambert) * sky * (1 - level.rain)));

                if (direct > 0) { // Sunlight through stained glass
                    float colored = direct - Math.min(sunLight[0], Math.min(sunLight[1], sunLight[2]));
                    if (colored > 0.05f)
                        blend(over, sunLight[0] / direct, sunLight[1] / direct, sunLight[2] / direct,
                                (float) Math.min(0.85, colored * 0.8 * keyPower * cfg.glassStrength));
                }
                if (block > 0.02f)
                    blend(over, lr / block, lg / block, lb / block, (float) (Math.min(1, block) * cfg.lightStrength
                                    * (0.35 + 0.65 * (1 - Math.min(lr, Math.min(lg, lb)) / block))));
            }

            // Reflections: find the color being mirrored
            if (lod.reflections && (water || metal || smooth > 0.45)) {
                Vec3 in = p.subtract(eye).normalize();
                Vec3 r = in.subtract(nn.scale(2 * in.dot(nn))).normalize();
                if (r.dot(n) > 0) {
                    float[] f = {1, 1, 1, 0};
                    var hit = tracer.trace(level, p, r, 32, f);
                    float[] c = hit == null ? skyColor(level, hasSky, sky, sun, r) : hitColor(level, hit);
                    double fres = Math.pow(1 - Math.clamp(-in.dot(nn), 0, 1), 5);
                    double base0 = metal ? 0.6 : (water ? 0.2 : f0);
                    double refl = (base0 + (1 - base0) * fres) * (water ? 1 : smooth * smooth);
                    float tr = 1, tg = 1, tb = 1;
                    if (metal) { // Metals tint their reflections
                        tr = ((albedo >> 16) & 255) / 255f; tg = ((albedo >> 8) & 255) / 255f; tb = (albedo & 255) / 255f;
                    }
                    blend(over, c[0] * f[0] * tr, c[1] * f[1] * tg, c[2] * f[2] * tb,
                            (float) Math.min(0.8, refl * cfg.reflectStrength));
                }
            }
            out[j * res + i] = pack(over);
        }
        return out;
    }

    private static float[][] field(int res, java.util.function.IntFunction<float[]> f) {
        float[][] o = new float[res * res][];
        if (res >= 8) for (int y = 0; y < res; y += 4) for (int x = 0; x < res; x += 4) {
            int[] c = {y * res + x, y * res + x + 3, (y + 3) * res + x, (y + 3) * res + x + 3};
            for (int k : c) o[k] = f.apply(k);
            if (o[c[0]][3] == 0 && Arrays.equals(o[c[0]], o[c[1]]) && Arrays.equals(o[c[0]], o[c[2]]) && Arrays.equals(o[c[0]], o[c[3]]))
                for (int j = y; j < y + 4; j++) Arrays.fill(o, j * res + x, j * res + x + 4, o[c[0]]);
        }
        for (int k = 0; k < o.length; k++) if (o[k] == null) o[k] = f.apply(k);
        return o;
    }

    private float[] hitColor(World level, Tracer.Hit h) {
        var t = materials.get(h.state(), h.face());
        Vec3 l = h.point().subtract(Vec3.atLowerCornerOf(h.pos()));
        double u, v;
        switch (h.face()) { // Inverse of point()
            case UP -> { u = l.x; v = l.z; }
            case DOWN -> { u = l.x; v = 1 - l.z; }
            case NORTH -> { u = 1 - l.x; v = 1 - l.y; }
            case SOUTH -> { u = l.x; v = 1 - l.y; }
            case WEST -> { u = l.z; v = 1 - l.y; }
            default -> { u = 1 - l.z; v = 1 - l.y; }
        }
        int c = h.color() != 0 ? h.color() : materials.tint(level, h.pos(), h.state(), h.face(), t.sample(t.color, u, v));
        BlockPos out = h.pos().relative(h.face());
        float light = Math.max(h.state().getLightEmission(), Math.max(level.block(out), level.sky(out) * (Math.sin(level.sunAngle) > 0 ? 1f : 0.25f))) / 15f;
        float k = 0.15f + 0.85f * light;
        return new float[]{((c >> 16) & 255) / 255f * k, ((c >> 8) & 255) / 255f * k, (c & 255) / 255f * k};
    }

    private static float[] skyColor(World level, boolean hasSky, float sky, Vec3 sun, Vec3 r) {
        if (!hasSky || sky == 0) return new float[]{0.03f, 0.03f, 0.04f};
        float d = (float) Math.clamp(sun.y * 3 + 0.5, 0.04, 1);
        if (r.dot(sun) > 0.997) return new float[]{1, 0.95f, 0.8f};
        float up = (float) Math.clamp(r.y, 0, 1), rain = level.rain * 0.5f;
        float[] c = {(0.72f - 0.27f * up - rain * 0.2f) * d, (0.82f - 0.17f * up - rain * 0.3f) * d, (1f - rain * 0.45f) * d};
        float warm = warmth(sun.y) * (1 - up) * (1 - rain); // Sunset colors near the horizon
        c[0] += (0.95f - c[0]) * warm;
        c[1] += (0.48f - c[1]) * warm;
        c[2] += (0.22f - c[2]) * warm;
        return c;
    }

    /** Close to 1 when the sun is low. height is the sun height (-1 to 1). */
    static float warmth(double height) {
        double t = Math.clamp(height / 0.5, 0, 1);
        double below = Math.clamp((height + 0.12) / 0.12, 0, 1);
        return (float) ((1 - t * t * (3 - 2 * t)) * below);
    }

    private static Vec3 jitter(Vec3 d, int i, double spread) {
        double a = i * 2.39996, b = ((i * 0.618) % 1) * spread;
        Vec3 t = Math.abs(d.y) < 0.9 ? new Vec3(0, 1, 0) : new Vec3(1, 0, 0);
        Vec3 x = d.cross(t).normalize(), y = d.cross(x);
        return d.add(x.scale(Math.cos(a) * b)).add(y.scale(Math.sin(a) * b)).normalize();
    }

    static boolean isReflective(String n) { return defaultSmooth(n) > 0.45; }

    /** {base reflectance, strength} for entity reflections. */
    static double[] mirror(String n) {
        if (n.equals("water")) return new double[]{0.2, 1};
        double s = defaultSmooth(n);
        return new double[]{isMetal(n) ? 0.6 : 0.04, s * s};
    }

    private static boolean isMetal(String n) {
        return n.equals("iron_block") || n.equals("gold_block") || n.equals("netherite_block")
                || (n.contains("copper") && !n.contains("ore") && !n.contains("exposed") && !n.contains("oxidized") && !n.contains("weathered"));
    }

    private static double defaultSmooth(String n) {
        if (n.equals("water")) return 1;
        if (isMetal(n)) return 0.75;
        if (n.contains("glazed") || n.contains("ice") || n.equals("obsidian")) return 0.8;
        if (n.startsWith("polished") || n.contains("diamond_block") || n.contains("emerald_block") || n.contains("quartz")) return 0.65;
        return 0.1;
    }

    /** Composites (r,g,b,a) over the premultiplied color. */
    private static void blend(float[] o, float r, float g, float b, float a) {
        o[0] = r * a + o[0] * (1 - a);
        o[1] = g * a + o[1] * (1 - a);
        o[2] = b * a + o[2] * (1 - a);
        o[3] = a + o[3] * (1 - a);
    }

    /** Quantize colors so neighboring texels merge more easily. */
    private static int pack(float[] o) {
        int a = Math.clamp(Math.round(o[3] * 16), 0, 16) * 255 / 16;
        if (a == 0) return 0;
        return (a << 24) | (q(o[0] / o[3]) << 16) | (q(o[1] / o[3]) << 8) | q(o[2] / o[3]);
    }
    private static int q(float v) { return Math.clamp(Math.round(v * 15), 0, 15) * 17; }
}
