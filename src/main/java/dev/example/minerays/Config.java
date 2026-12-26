package dev.example.minerays;

import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import java.nio.file.*;

/** Settings stored in config/minerays.json. */
public final class Config {
    /** Quality per distance. res = divisions per face (16 = one per texture pixel) */
    public static final class Lod {
        double maxDistance; int res; int sunSamples; int maxLights; int aoRays; boolean reflections;
        Lod(double d, int r, int s, int l, int a, boolean f) {
            maxDistance = d; res = r; sunSamples = s; maxLights = l; aoRays = a; reflections = f;
        }
    }
    Lod[] lods = {
        new Lod(10, 16, 3, 4, 4, true),
        new Lod(20, 8, 1, 3, 2, true),
        new Lod(32, 4, 1, 2, 0, false),
        new Lod(48, 1, 1, 0, 0, false)   // No ray tracing beyond this
    };
    double budgetMs = 2.0;       // World snapshot time per tick (ms)
    int threads = 0;             // Worker threads. 0 = auto
    double glassStrength = 1.0;    // Stained glass color strength
    boolean upscaling = false;   // Trace at half resolution and upscale smoothly
    double textureRange = 16;               // Distance for texture alpha testing
    boolean entityShadows = true;
    double entityShadowRange = 24;
    double shadowStrength = 0.45;
    double lightStrength = 0.35;
    double reflectStrength = 1.0;

    Lod lodFor(double dist) {
        for (int i = 0; i < lods.length - 1; i++) if (dist <= lods[i].maxDistance) return lods[i];
        return lods[lods.length - 1];
    }
    double nearRange() { return lods[1].maxDistance; }

    void save() {
        try {
            Files.writeString(FabricLoader.getInstance().getConfigDir().resolve("minerays.json"),
                    new GsonBuilder().setPrettyPrinting().create().toJson(this));
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    static Config load() {
        Path p = FabricLoader.getInstance().getConfigDir().resolve("minerays.json");
        var gson = new GsonBuilder().setPrettyPrinting().create();
        try {
            Path old = p.resolveSibling("raylight-v3.json"); // Carry over settings from before the rename
            if (!Files.exists(p) && Files.exists(old)) Files.copy(old, p);
            if (Files.exists(p)) return gson.fromJson(Files.readString(p), Config.class);
            Config c = new Config();
            Files.writeString(p, gson.toJson(c));
            return c;
        } catch (Exception e) {
            e.printStackTrace();
            return new Config();
        }
    }
}
