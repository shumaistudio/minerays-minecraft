package dev.example.minerays;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import java.lang.reflect.Method;
import java.util.*;

/** Extracts the current pose mesh from an entity render model. */
final class EntityMesh {
    /** p: xyz of 4 vertices (origin at the feet). uv: 4 vertices. */
    record Quad(float[] p, float[] uv) {}
    record Body(Vec3 pos, double radius, double height, List<Quad> quads, Materials.Skin skin) {
        /** Returns {distance, color} on hit. Transparent pixels are passed. */
        double[] trace(Vec3 o, Vec3 d, double max) {
            double ox = o.x - pos.x, oy = o.y - pos.y, oz = o.z - pos.z;
            double cy = oy - height / 2, along = -(ox * d.x + cy * d.y + oz * d.z);
            if (ox * ox + cy * cy + oz * oz - along * along > radius * radius) return null;
            double best = max;
            int color = 0;
            for (Quad q : quads) {
                float[] p = q.p();
                double ax = p[3] - p[0], ay = p[4] - p[1], az = p[5] - p[2];
                double bx = p[9] - p[0], by = p[10] - p[1], bz = p[11] - p[2];
                double nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
                double den = d.x * nx + d.y * ny + d.z * nz;
                if (Math.abs(den) < 1e-10) continue;
                double t = ((p[0] - ox) * nx + (p[1] - oy) * ny + (p[2] - oz) * nz) / den;
                if (t < 1e-3 || t >= best) continue;
                double hx = ox + d.x * t - p[0], hy = oy + d.y * t - p[1], hz = oz + d.z * t - p[2];
                double s = (hx * ax + hy * ay + hz * az) / (ax * ax + ay * ay + az * az);
                double r = (hx * bx + hy * by + hz * bz) / (bx * bx + by * by + bz * bz);
                if (s < 0 || s > 1 || r < 0 || r > 1) continue;
                int c = 0xFF8A8078;
                if (skin != null) {
                    float[] uv = q.uv();
                    double u = uv[0] + (uv[2] - uv[0]) * s + (uv[6] - uv[0]) * r;
                    double v = uv[1] + (uv[3] - uv[1]) * s + (uv[7] - uv[1]) * r;
                    c = skin.argb()[Math.clamp((int) (v * skin.h()), 0, skin.h() - 1) * skin.w()
                            + Math.clamp((int) (u * skin.w()), 0, skin.w() - 1)];
                    if ((c >>> 24) < 26) continue;
                }
                best = t;
                color = c;
            }
            return best < max ? new double[]{best, color} : null;
        }
    }

    private static boolean warned;

    /** Call on the main thread. Up to 24 nearest entities. */
    static List<Body> capture(Iterable<Entity> entities, Vec3 eye, double range, Materials materials) {
        List<Entity> near = new ArrayList<>();
        for (Entity e : entities) {
            if (e.isInvisible() || e.isSpectator() || e.position().distanceToSqr(eye) > range * range) continue;
            if (e instanceof LivingEntity || e instanceof ItemEntity || e.isPickable()) near.add(e);
        }
        near.sort(Comparator.comparingDouble(e -> e.position().distanceToSqr(eye)));
        List<Body> out = new ArrayList<>();
        for (Entity e : near.subList(0, Math.min(24, near.size()))) {
            List<Quad> quads = new ArrayList<>();
            Materials.Skin skin = null;
            if (e instanceof LivingEntity living) {
                try {
                    skin = model(living, quads, materials);
                } catch (Exception ex) {
                    quads.clear();
                    if (!warned) { warned = true; ex.printStackTrace(); }
                }
            }
            if (quads.isEmpty()) box(quads, (float) e.getBbWidth() * 0.4f, (float) e.getBbHeight() * 0.9f);
            double h = 0, r = 0;
            for (Quad q : quads) for (int i = 0; i < 12; i += 3) h = Math.max(h, q.p()[i + 1]);
            for (Quad q : quads) for (int i = 0; i < 12; i += 3) {
                double x = q.p()[i], y = q.p()[i + 1] - h / 2, z = q.p()[i + 2];
                r = Math.max(r, Math.sqrt(x * x + y * y + z * z));
            }
            out.add(new Body(e.position(), r, h, quads, skin));
        }
        return out;
    }

    private static Materials.Skin model(LivingEntity e, List<Quad> out, Materials materials) throws Exception {
        Object dispatcher = call(Minecraft.getInstance(), "getEntityRenderDispatcher");
        Object renderer = call(dispatcher, "getRenderer", e);
        Object state = call(renderer, "createRenderState", e, 1.0f);
        Object model = call(renderer, "getModel");
        call(model, "setupAnim", state);
        Matrix4f m = new Matrix4f().rotateY((float) Math.toRadians(180 - e.yBodyRot))
                .scale(-1, -1, 1).translate(0, -1.501f, 0);
        walk(call(model, "root"), m, out);
        // Fit scaled models (babies, slimes) to the hitbox height
        float top = 0;
        for (Quad q : out) for (int i = 1; i < 12; i += 3) top = Math.max(top, q.p()[i]);
        float k = top > 0.01f ? (float) e.getBbHeight() / top : 1;
        if (k < 0.75f || k > 1.3f) for (Quad q : out) for (int i = 0; i < 12; i++) q.p()[i] *= k;
        Materials.Skin skin = materials.skin((Identifier) call(renderer, "getTextureLocation", state));
        // Player skins are not resources, so use the default skin
        return skin != null || !e.getClass().getName().contains("Player") ? skin : materials.skin(
                Identifier.fromNamespaceAndPath("minecraft", "textures/entity/player/wide/steve.png"));
    }

    private static void walk(Object part, Matrix4f parent, List<Quad> out) throws Exception {
        if (!(boolean) field(part, "visible")) return;
        Matrix4f m = new Matrix4f(parent)
                .translate(num(part, "x") / 16, num(part, "y") / 16, num(part, "z") / 16)
                .rotateZYX(num(part, "zRot"), num(part, "yRot"), num(part, "xRot"))
                .scale(num(part, "xScale"), num(part, "yScale"), num(part, "zScale"));
        if (!(boolean) field(part, "skipDraw")) {
            for (Object cube : (List<?>) field(part, "cubes")) {
                for (Object polygon : (Object[]) field(cube, "polygons")) {
                    Object[] verts = (Object[]) component(polygon, 0);
                    float[] p = new float[12], uv = new float[8];
                    for (int i = 0; i < 4; i++) {
                        Object v = verts[i], first = component(v, 0);
                        boolean vec = !(first instanceof Float);
                        Vector3f pos = vec ? new Vector3f((org.joml.Vector3fc) first)
                                : new Vector3f((float) first, (float) component(v, 1), (float) component(v, 2));
                        m.transformPosition(pos.div(16));
                        p[i * 3] = pos.x; p[i * 3 + 1] = pos.y; p[i * 3 + 2] = pos.z;
                        uv[i * 2] = (float) component(v, vec ? 1 : 3);
                        uv[i * 2 + 1] = (float) component(v, vec ? 2 : 4);
                    }
                    out.add(new Quad(p, uv));
                }
            }
        }
        for (Object child : ((Map<?, ?>) field(part, "children")).values()) walk(child, m, out);
    }

    private static float num(Object o, String name) throws Exception { return (float) field(o, name); }

    private static Object field(Object o, String name) throws Exception {
        var f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    private static Object component(Object record, int i) throws Exception {
        Method m = record.getClass().getRecordComponents()[i].getAccessor();
        m.setAccessible(true);
        return m.invoke(record);
    }

    private static Object call(Object o, String name, Object... args) throws Exception {
        next:
        for (Method m : o.getClass().getMethods()) {
            if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
            Class<?>[] types = m.getParameterTypes();
            for (int i = 0; i < args.length; i++) {
                if (types[i] == float.class ? !(args[i] instanceof Float) : !types[i].isInstance(args[i])) continue next;
            }
            m.setAccessible(true);
            return m.invoke(o, args);
        }
        throw new NoSuchMethodException(o.getClass().getName() + "." + name);
    }

    private static void box(List<Quad> out, float r, float h) {
        for (var d : net.minecraft.core.Direction.values()) {
            float[] p = new float[12];
            double[][] st = {{0, 0}, {0, 1}, {1, 1}, {1, 0}};
            for (int i = 0; i < 4; i++) {
                Vec3 c = FaceShader.point(d, st[i][0], st[i][1], 1);
                p[i * 3] = (float) (c.x * 2 - 1) * r;
                p[i * 3 + 1] = (float) c.y * h;
                p[i * 3 + 2] = (float) (c.z * 2 - 1) * r;
            }
            out.add(new Quad(p, new float[8]));
        }
    }
}
