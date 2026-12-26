package dev.example.minerays;

import com.google.gson.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.Vec3;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Reads block textures and LabPBR maps (_n, _s) from resource packs. */
final class Materials {
    static final class Tex {
        int w = 1;
        int[] color, normal, spec;   // normal/spec are null when missing
        int sample(int[] map, double u, double v) {
            int size = (int) Math.round(Math.sqrt(map.length));
            int x = Math.clamp((int) (u * size), 0, size - 1);
            int y = Math.clamp((int) (v * size), 0, size - 1);
            return map[y * size + x];
        }
    }

    private record TexKey(BlockState state, Direction face) {}
    private final Map<TexKey, Tex> cache = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<net.minecraft.world.level.block.Block, String> NAMES = new java.util.concurrent.ConcurrentHashMap<>();

    void clear() { cache.clear(); planes.clear(); skins.clear(); }

    static String name(BlockState s) {
        return NAMES.computeIfAbsent(s.getBlock(), b -> BuiltInRegistries.BLOCK.getKey(b).getPath());
    }

    Tex get(BlockState state, Direction face) {
        return cache.computeIfAbsent(new TexKey(state, face), k -> load(state, face));
    }

    private Tex load(BlockState state, Direction face) {
        Tex t = new Tex();
        t.color = new int[]{0xFF808080};
        try {
            Identifier block = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            Map<String, String> textures = textures(modelOf(block, state));
            String ref = pick(textures, state, face);
            if (ref == null) return t;
            int c = ref.indexOf(':');
            String ns = c < 0 ? "minecraft" : ref.substring(0, c);
            String base = "textures/" + ref.substring(c + 1);
            int[] color = image(ns, base + ".png");
            if (color != null) t.color = color;
            t.normal = image(ns, base + "_n.png");
            t.spec = image(ns, base + "_s.png");
            t.w = (int) Math.round(Math.sqrt(t.color.length));
        } catch (Exception ignored) {
            // Unreadable blocks are treated as gray
        }
        return t;
    }

    /** Tint for grayscale textures colored by biome. */
    int tint(World world, BlockPos pos, BlockState s, Direction face, int argb) {
        String n = name(s);
        boolean tinted = n.equals("water") || n.contains("fern") || n.contains("vine") || n.endsWith("_grass") || n.endsWith("leaves") || (n.equals("grass_block") && face == Direction.UP);
        if (!tinted) return argb;
        int m = n.equals("water") ? 0x3F76E4 : world.mapColor(pos);
        int r = ((argb >> 16) & 255) * ((m >> 16) & 255) / 255;
        int g = ((argb >> 8) & 255) * ((m >> 8) & 255) / 255;
        int b = (argb & 255) * (m & 255) / 255;
        return (argb & 0xFF000000) | (r << 16) | (g << 8) | b;
    }

    /** One quad of a block model, spanning a and b from o. */
    record Plane(Vec3 o, Vec3 a, Vec3 b, int[] tex, double[] uv, int rot, boolean tinted, Identifier id, float frame) {}
    record Skin(int[] argb, int w, int h) {}
    private final Map<Identifier, Skin> skins = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Identifier, Float> frames = new java.util.concurrent.ConcurrentHashMap<>();

    /** For entities: reads non-square textures as they are. Null if missing. */
    Skin skin(Identifier id) {
        Skin s = skins.computeIfAbsent(id, k -> {
            try {
                var res = Minecraft.getInstance().getResourceManager().getResource(k);
                if (res.isEmpty()) return new Skin(null, 0, 0);
                try (InputStream in = res.get().open()) {
                    BufferedImage img = ImageIO.read(in);
                    int w = img.getWidth(), h = img.getHeight();
                    return new Skin(img.getRGB(0, 0, w, h, null, 0, w), w, h);
                }
            } catch (Exception e) {
                return new Skin(null, 0, 0);
            }
        });
        return s.argb() == null ? null : s;
    }
    private final Map<BlockState, List<Plane>> planes = new java.util.concurrent.ConcurrentHashMap<>();

    List<Plane> planes(BlockState state) {
        return planes.computeIfAbsent(state, this::build);
    }

    private List<Plane> build(BlockState state) {
        List<Plane> out = new ArrayList<>();
        try {
            Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            JsonObject bs = json(id.getNamespace(), "blockstates/" + id.getPath() + ".json");
            if (bs == null) return out;
            if (bs.has("variants")) {
                for (var e : bs.getAsJsonObject("variants").entrySet())
                    if (matches(state, e.getKey())) { addModel(out, e.getValue()); break; }
            } else if (bs.has("multipart")) {
                for (var e : bs.getAsJsonArray("multipart")) {
                    JsonObject part = e.getAsJsonObject();
                    if (!part.has("when") || when(state, part.getAsJsonObject("when"))) addModel(out, part.get("apply"));
                }
            }
        } catch (Exception ignored) {
            out.clear(); // Fall back to the collision shape
        }
        return out;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private boolean when(BlockState state, JsonObject w) {
        if (w.has("OR")) {
            for (var e : w.getAsJsonArray("OR")) if (when(state, e.getAsJsonObject())) return true;
            return false;
        }
        if (w.has("AND")) {
            for (var e : w.getAsJsonArray("AND")) if (!when(state, e.getAsJsonObject())) return false;
            return true;
        }
        for (var c : w.entrySet()) for (Property p : state.getProperties())
            if (p.getName().equals(c.getKey()) && !Arrays.asList(c.getValue().getAsString().split("\\|"))
                    .contains(p.getName((Comparable) state.getValue(p)))) return false;
        return true;
    }

    private static double num(JsonObject o, String k) { return o.has(k) ? o.get(k).getAsDouble() : 0; }

    private static Vec3 vec(JsonElement e) {
        var a = e.getAsJsonArray();
        return new Vec3(a.get(0).getAsDouble() / 16, a.get(1).getAsDouble() / 16, a.get(2).getAsDouble() / 16);
    }

    private static Vec3 rotate(Vec3 p, Vec3 c, char axis, double deg) {
        double r = Math.toRadians(deg), cos = Math.cos(r), sin = Math.sin(r);
        Vec3 d = p.subtract(c);
        double x = d.x, y = d.y, z = d.z;
        if (axis == 'x') return c.add(x, y * cos - z * sin, y * sin + z * cos);
        if (axis == 'y') return c.add(x * cos + z * sin, y, -x * sin + z * cos);
        return c.add(x * cos - y * sin, x * sin + y * cos, z);
    }

    private void addModel(List<Plane> out, JsonElement apply) throws IOException {
        if (apply.isJsonArray()) apply = apply.getAsJsonArray().get(0);
        JsonObject variant = apply.getAsJsonObject();
        String model = variant.get("model").getAsString();
        Map<String, String> tex = textures(model);
        JsonArray elements = null;
        for (int depth = 0; model != null && elements == null && depth < 8; depth++) {
            int c = model.indexOf(':');
            JsonObject m = json(c < 0 ? "minecraft" : model.substring(0, c), "models/" + model.substring(c + 1) + ".json");
            if (m == null) return;
            if (m.has("elements")) elements = m.getAsJsonArray("elements");
            model = m.has("parent") ? m.get("parent").getAsString() : null;
        }
        if (elements == null) return;
        for (var el : elements) {
            JsonObject e = el.getAsJsonObject();
            Vec3 from = vec(e.get("from")), to = vec(e.get("to"));
            for (var fe : e.getAsJsonObject("faces").entrySet()) {
                Direction d = Direction.valueOf(fe.getKey().toUpperCase(Locale.ROOT));
                JsonObject f = fe.getValue().getAsJsonObject();
                String ref = f.get("texture").getAsString();
                for (int i = 0; ref != null && ref.startsWith("#") && i < 8; i++) ref = tex.get(ref.substring(1));
                if (ref == null) continue;
                int c = ref.indexOf(':');
                String ns = c < 0 ? "minecraft" : ref.substring(0, c), file = "textures/" + ref.substring(c + 1) + ".png";
                int[] img = image(ns, file);
                Identifier texId = Identifier.fromNamespaceAndPath(ns, file);
                if (img == null) continue;
                Vec3[] p = new Vec3[3];
                double[][] st = {{0, 0}, {1, 0}, {0, 1}};
                for (int i = 0; i < 3; i++) {
                    Vec3 u = FaceShader.point(d, st[i][0], st[i][1], 1);
                    Vec3 v = new Vec3(from.x + (to.x - from.x) * u.x, from.y + (to.y - from.y) * u.y,
                            from.z + (to.z - from.z) * u.z);
                    if (e.has("rotation")) {
                        JsonObject r = e.getAsJsonObject("rotation");
                        Vec3 o = vec(r.get("origin"));
                        boolean rescale = r.has("rescale") && r.get("rescale").getAsBoolean();
                        for (char axis : new char[]{'x', 'y', 'z'}) {
                            double deg = r.has("axis")
                                    ? (r.get("axis").getAsString().charAt(0) == axis ? num(r, "angle") : 0)
                                    : num(r, String.valueOf(axis));
                            if (deg == 0) continue;
                            if (rescale) {
                                double k = 1 / Math.cos(Math.toRadians(deg));
                                Vec3 q = v.subtract(o);
                                v = o.add(q.x * (axis == 'x' ? 1 : k), q.y * (axis == 'y' ? 1 : k), q.z * (axis == 'z' ? 1 : k));
                            }
                            v = rotate(v, o, axis, deg);
                        }
                    }
                    Vec3 mid = new Vec3(0.5, 0.5, 0.5); // Blockstate rotation
                    v = rotate(rotate(v, mid, 'x', -num(variant, "x")), mid, 'y', -num(variant, "y"));
                    p[i] = v;
                }
                double[] uv;
                if (f.has("uv")) {
                    var a = f.getAsJsonArray("uv");
                    uv = new double[]{a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble(), a.get(3).getAsDouble()};
                } else {
                    double x1 = from.x * 16, y1 = from.y * 16, z1 = from.z * 16, x2 = to.x * 16, y2 = to.y * 16, z2 = to.z * 16;
                    uv = switch (d) {
                        case DOWN -> new double[]{x1, 16 - z2, x2, 16 - z1};
                        case UP -> new double[]{x1, z1, x2, z2};
                        case NORTH -> new double[]{16 - x2, 16 - y2, 16 - x1, 16 - y1};
                        case SOUTH -> new double[]{x1, 16 - y2, x2, 16 - y1};
                        case WEST -> new double[]{z1, 16 - y2, z2, 16 - y1};
                        case EAST -> new double[]{16 - z2, 16 - y2, 16 - z1, 16 - y1};
                    };
                }
                out.add(new Plane(p[0], p[1].subtract(p[0]), p[2].subtract(p[0]), img, uv,
                        (int) num(f, "rotation"), f.has("tintindex"), texId, frames.getOrDefault(texId, 1f)));
            }
        }
    }

    private JsonObject json(String ns, String path) throws IOException {
        var res = Minecraft.getInstance().getResourceManager()
                .getResource(Identifier.fromNamespaceAndPath(ns, path));
        if (res.isEmpty()) return null;
        try (var r = new InputStreamReader(res.get().open(), StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(r).getAsJsonObject();
        }
    }

    private int[] image(String ns, String path) throws IOException {
        var res = Minecraft.getInstance().getResourceManager()
                .getResource(Identifier.fromNamespaceAndPath(ns, path));
        if (res.isEmpty()) return null;
        try (InputStream in = res.get().open()) {
            BufferedImage img = ImageIO.read(in);
            int w = img.getWidth(), h = Math.min(w, img.getHeight()); // First frame of animated textures
            frames.put(Identifier.fromNamespaceAndPath(ns, path), (float) h / img.getHeight());
            int[] out = new int[w * w];
            img.getRGB(0, 0, w, h, out, 0, w);
            return out;
        }
    }

    private String modelOf(Identifier block, BlockState state) throws IOException {
        JsonObject bs = json(block.getNamespace(), "blockstates/" + block.getPath() + ".json");
        if (bs == null) return null;
        JsonElement apply = null;
        if (bs.has("variants")) {
            for (var e : bs.getAsJsonObject("variants").entrySet()) {
                if (matches(state, e.getKey())) { apply = e.getValue(); break; }
            }
        } else if (bs.has("multipart")) {
            apply = bs.getAsJsonArray("multipart").get(0).getAsJsonObject().get("apply");
        }
        if (apply == null) return null;
        if (apply.isJsonArray()) apply = apply.getAsJsonArray().get(0);
        return apply.getAsJsonObject().get("model").getAsString();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private boolean matches(BlockState state, String key) {
        if (key.isEmpty()) return true;
        for (String cond : key.split(",")) {
            String[] kv = cond.split("=");
            for (Property p : state.getProperties()) {
                if (p.getName().equals(kv[0]) && !p.getName((Comparable) state.getValue(p)).equals(kv[1])) return false;
            }
        }
        return true;
    }

    private Map<String, String> textures(String model) throws IOException {
        Map<String, String> out = new HashMap<>();
        for (int depth = 0; model != null && depth < 8; depth++) {
            int c = model.indexOf(':');
            JsonObject m = json(c < 0 ? "minecraft" : model.substring(0, c),
                    "models/" + model.substring(c + 1) + ".json");
            if (m == null) break;
            if (m.has("textures")) {
                for (var e : m.getAsJsonObject("textures").entrySet()) {
                    JsonElement v = e.getValue();
                    out.putIfAbsent(e.getKey(), v.isJsonObject()
                            ? v.getAsJsonObject().get("sprite").getAsString() : v.getAsString());
                }
            }
            model = m.has("parent") ? m.get("parent").getAsString() : null;
        }
        return out;
    }

    private String pick(Map<String, String> tex, BlockState state, Direction face) {
        String axis = null, facing = null;
        for (Property<?> p : state.getProperties()) {
            if (p.getName().equals("axis")) axis = state.getValue(p).toString();
            if (p.getName().equals("facing")) facing = state.getValue(p).toString();
        }
        List<String> keys = new ArrayList<>();
        String f = face.name().toLowerCase(Locale.ROOT);
        if (axis != null) {
            keys.add(face.getAxis().name().equalsIgnoreCase(axis) ? "end" : "side");
        } else if (facing != null && facing.equals(f)) {
            keys.add("front");
        }
        keys.add(f);
        if (face == Direction.UP) keys.addAll(List.of("top", "end"));
        else if (face == Direction.DOWN) keys.addAll(List.of("bottom", "end"));
        else keys.add("side");
        keys.addAll(List.of("all", "texture", "particle"));
        for (String k : keys) {
            String v = tex.get(k);
            for (int i = 0; v != null && v.startsWith("#") && i < 8; i++) v = tex.get(v.substring(1));
            if (v != null && !v.startsWith("#")) return v;
        }
        return null;
    }
}
