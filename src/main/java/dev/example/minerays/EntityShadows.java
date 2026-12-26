package dev.example.minerays;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import java.util.*;

/** Entity shadows and reflections. */
final class EntityShadows {
    record Patch(BlockPos pos, Direction face, int[] texels, double height) {}
    /** Reflective face. mirror is {base reflectance, strength}. */
    record Mirror(BlockPos pos, Direction face, double height, double[] mirror) {}
    private record Key(BlockPos pos, Direction face) {}

    static List<Patch> compute(World w, Tracer tracer, Config cfg, List<EntityMesh.Body> bodies, Vec3 eye) {
        Map<Key, float[]> keep = new HashMap<>(); // Remaining brightness per texel
        double a = w.sunAngle;
        Vec3 sun = new Vec3(Math.cos(a), Math.sin(a), 0.02).normalize();
        boolean day = sun.y > 0;
        Vec3 key = day ? sun : sun.scale(-1);
        double keyPower = (day ? 1 : 0.18) * (1 - 0.7 * w.rain);

        for (EntityMesh.Body body : bodies) {
            Vec3 mid = body.pos().add(0, body.height() / 2, 0);
            if (w.hasSky) cast(w, tracer, cfg, keep, body, mid, key, null, keyPower, eye);
            w.lightsAround(BlockPos.containing(mid)).stream()
                    .filter(l -> l.center().distanceTo(mid) < l.level() - 2 && l.center().distanceTo(mid) > 0.6)
                    .sorted(Comparator.comparingDouble(l -> l.center().distanceTo(mid) - l.level()))
                    .limit(2)
                    .forEach(l -> cast(w, tracer, cfg, keep, body, mid, l.center().subtract(mid).normalize(), l, 1, eye));
        }

        List<Patch> out = new ArrayList<>();
        keep.forEach((k, v) -> {
            int[] texels = new int[v.length];
            for (int i = 0; i < v.length; i++) texels[i] = Math.round((1 - v[i]) * 16) * 255 / 16 << 24;
            out.add(new Patch(k.pos(), k.face(), texels, 1));
        });
        return out;
    }

    /** light == null means sun or moon. */
    private static void cast(World w, Tracer tracer, Config cfg, Map<Key, float[]> keep, EntityMesh.Body body, Vec3 mid,
                             Vec3 toLight, Lights.Source light, double power, Vec3 eye) {
        // Only check faces on the far side of the body from the light
        Set<BlockPos> blocks = new HashSet<>();
        int r = (int) Math.ceil(body.radius());
        for (double t = 0; t <= 8; t += 1) {
            BlockPos c = BlockPos.containing(mid.subtract(toLight.scale(t)));
            for (BlockPos p : BlockPos.betweenClosed(c.offset(-r, -r, -r), c.offset(r, r, r))) blocks.add(p.immutable());
        }
        for (BlockPos pos : blocks) {
            BlockState state = w.state(pos);
            if (!state.isSolidRender()) continue;
            for (Direction d : Direction.values()) {
                Vec3 n = FaceShader.normal(d);
                if (n.dot(toLight) <= 0.02 || w.state(pos.relative(d)).isSolidRender()) continue;
                Vec3 base = Vec3.atLowerCornerOf(pos);
                Vec3 center = base.add(FaceShader.point(d, 0.5, 0.5, 1));
                if (eye.subtract(center).dot(n) <= 0) continue;
                Vec3 to = mid.subtract(center);
                double along = to.dot(toLight);
                if (along < -0.8 || to.subtract(toLight.scale(along)).length() > body.radius() + 0.8) continue;
                double sky = light == null ? w.sky(pos.relative(d)) / 15.0 : 1;
                if (sky == 0) continue;

                float[] cell = null;
                for (int k = 0; k < 256; k++) {
                    Vec3 p = base.add(FaceShader.point(d, (k % 16 + 0.5) / 16, (k / 16 + 0.5) / 16, 1)).add(n.scale(0.002));
                    Vec3 dir = toLight;
                    double max = 16, strength = cfg.shadowStrength * power * sky;
                    if (light != null) {
                        Vec3 v = light.center().subtract(p);
                        max = v.length();
                        dir = v.scale(1 / max);
                        strength = cfg.shadowStrength * Math.max(0, (light.level() - max) / 15.0);
                    }
                    if (strength < 0.03 || n.dot(dir) <= 0 || body.trace(p, dir, max) == null) continue;
                    var hit = tracer.trace(w, p, dir, light == null ? 24 : max, null);
                    if (hit != null && (light == null || !hit.pos().equals(light.pos()))) continue; // Already in shadow
                    if (cell == null) cell = keep.computeIfAbsent(new Key(pos, d), x -> {
                        float[] f = new float[256];
                        Arrays.fill(f, 1);
                        return f;
                    });
                    cell[k] *= (float) (1 - Math.min(0.8, strength));
                }
            }
        }
    }

    static List<Patch> reflections(World w, Tracer tracer, List<Mirror> mirrors,
                                   List<EntityMesh.Body> bodies, Vec3 eye) {
        List<Patch> out = new ArrayList<>();
        boolean day = Math.sin(w.sunAngle) > 0;
        for (Mirror m : mirrors) {
            Vec3 n = FaceShader.normal(m.face()), base = Vec3.atLowerCornerOf(m.pos());
            Vec3 center = base.add(FaceShader.point(m.face(), 0.5, 0.5, m.height()));
            Vec3 in = center.subtract(eye).normalize();
            Vec3 r = in.subtract(n.scale(2 * in.dot(n)));
            List<EntityMesh.Body> near = new ArrayList<>();
            for (var b : bodies) {
                Vec3 to = b.pos().add(0, b.height() / 2, 0).subtract(center);
                double along = to.dot(r);
                if (along > -1 && to.lengthSqr() < 256 && to.subtract(r.scale(along)).length() < b.radius() + 1) near.add(b);
            }
            if (near.isEmpty()) continue;
            int[] texels = new int[256];
            boolean any = false;
            for (int k = 0; k < 256; k++) {
                Vec3 p = base.add(FaceShader.point(m.face(), (k % 16 + 0.5) / 16, (k / 16 + 0.5) / 16, m.height()))
                        .add(n.scale(0.002));
                Vec3 i = p.subtract(eye).normalize();
                Vec3 d = i.subtract(n.scale(2 * i.dot(n)));
                double[] best = null;
                EntityMesh.Body hit = null;
                for (var b : near) {
                    double[] h = b.trace(p, d, best == null ? 24 : best[0]);
                    if (h != null) { best = h; hit = b; }
                }
                if (best == null || tracer.trace(w, p, d, best[0], null) != null) continue;
                BlockPos at = BlockPos.containing(hit.pos().add(0, hit.height() / 2, 0));
                double light = Math.max(w.block(at), w.sky(at) * (day ? 1 : 0.25)) / 15.0;
                double k0 = 0.15 + 0.85 * light;
                int c = (int) best[1];
                double fres = Math.pow(1 - Math.clamp(-i.dot(n), 0, 1), 5);
                double alpha = Math.min(0.85, (m.mirror()[0] + (1 - m.mirror()[0]) * fres) * m.mirror()[1] * 1.6);
                texels[k] = (int) (alpha * 16) * 255 / 16 << 24 | (int) ((c >> 16 & 255) * k0) << 16
                        | (int) ((c >> 8 & 255) * k0) << 8 | (int) ((c & 255) * k0);
                any = true;
            }
            if (any) out.add(new Patch(m.pos(), m.face(), texels, m.height()));
        }
        return out;
    }
}
