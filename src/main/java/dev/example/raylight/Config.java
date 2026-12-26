package dev.example.raylight;

import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import java.nio.file.*;

/** config/raylight.json で変更できる設定。 */
public final class Config {
    /** 距離ごとの品質。res=1面の分割数(16=テクスチャ1ピクセルごと) */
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
        new Lod(48, 1, 1, 0, 0, false)   // これより遠くはレイトレしない
    };
    double budgetMs = 2.0;       // 1tickでワールドを写す時間
    int threads = 0;             // 計算スレッド数。0=自動
    double glassStrength = 1.0;    // 色ガラスの色の濃さ
    boolean upscaling = false;   // 半分の細かさで計算して滑らかに拡大
    double textureRange = 16;               // テクスチャの透明部分を通す距離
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
            Files.writeString(FabricLoader.getInstance().getConfigDir().resolve("raylight-v3.json"),
                    new GsonBuilder().setPrettyPrinting().create().toJson(this));
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    static Config load() {
        Path p = FabricLoader.getInstance().getConfigDir().resolve("raylight-v3.json");
        var gson = new GsonBuilder().setPrettyPrinting().create();
        try {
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
