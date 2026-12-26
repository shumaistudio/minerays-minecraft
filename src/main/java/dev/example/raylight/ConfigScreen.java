package dev.example.raylight;

import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;

/** LODなどをゲーム内で調整する画面。「保存」か Esc で反映する。 */
final class ConfigScreen extends Screen {
    private final Runnable onSaved;
    private Config cfg = Config.load();
    private int tab;        // 0〜3 = LOD、4 = 全体
    private int slot;
    private boolean discard;

    ConfigScreen(Runnable onSaved) {
        super(Component.literal("RayLight 設定"));
        this.onSaved = onSaved;
    }

    @Override
    protected void init() {
        slot = 0;
        String[] tabs = {"近距離", "中距離", "遠距離", "最遠", "全体"};
        for (int i = 0; i < tabs.length; i++) {
            int t = i;
            button(width / 2 - 155 + i * 62, 12, 60, (i == tab ? "> " : "") + tabs[i], () -> tab = t);
        }
        if (tab < 4) {
            Config.Lod l = cfg.lods[tab];
            if (tab < 3) slider("距離", 4, 80, 2, l.maxDistance, v -> l.maxDistance = v, v -> (int) v + " ブロック");
            int[] res = {1, 2, 4, 8, 16};
            slider("1面の細かさ", 0, 4, 1, Math.max(0, Integer.numberOfTrailingZeros(l.res)),
                    v -> l.res = res[(int) v], v -> res[(int) v] + "x" + res[(int) v]);
            slider("太陽のレイ", 1, 6, 1, l.sunSamples, v -> l.sunSamples = (int) v, v -> (int) v + " 本");
            slider("光源の数", 0, 10, 1, l.maxLights, v -> l.maxLights = (int) v, v -> (int) v + " 個");
            slider("隅の陰り(AO)", 0, 8, 1, l.aoRays, v -> l.aoRays = (int) v, v -> (int) v + " 本");
            toggle("反射", l.reflections, () -> l.reflections = !l.reflections);
        } else {
            slider("テクスチャ判定の距離", 0, 48, 2, cfg.textureRange, v -> cfg.textureRange = v, v -> (int) v + " ブロック");
            slider("計算スレッド", 0, Runtime.getRuntime().availableProcessors(), 1, cfg.threads,
                    v -> cfg.threads = (int) v, v -> v == 0 ? "自動" : String.valueOf((int) v));
            slider("影の濃さ", 0, 1, 0.05, cfg.shadowStrength, v -> cfg.shadowStrength = v, ConfigScreen::percent);
            slider("光の色の濃さ", 0, 1, 0.05, cfg.lightStrength, v -> cfg.lightStrength = v, ConfigScreen::percent);
            slider("反射の強さ", 0, 2, 0.1, cfg.reflectStrength, v -> cfg.reflectStrength = v, ConfigScreen::percent);
            slider("色ガラスの濃さ", 0.5, 2, 0.1, cfg.glassStrength, v -> cfg.glassStrength = v, ConfigScreen::percent);
            toggle("アップスケーリング", cfg.upscaling, () -> cfg.upscaling = !cfg.upscaling);
            toggle("エンティティの影", cfg.entityShadows, () -> cfg.entityShadows = !cfg.entityShadows);
            slider("エンティティ影の距離", 8, 48, 4, cfg.entityShadowRange,
                    v -> cfg.entityShadowRange = v, v -> (int) v + " ブロック");
        }
        int y = height - 52;
        button(width / 2 - 155, y, 100, "軽い", () -> preset(0));
        button(width / 2 - 50, y, 100, "標準", () -> preset(1));
        button(width / 2 + 55, y, 100, "高品質", () -> preset(2));
        addRenderableWidget(Button.builder(Component.literal("保存して閉じる"), b -> onClose())
                .bounds(width / 2 - 155, y + 24, 152, 20).build());
        addRenderableWidget(Button.builder(Component.literal("保存せず閉じる"), b -> { discard = true; onClose(); })
                .bounds(width / 2 + 3, y + 24, 152, 20).build());
    }

    @Override
    public void onClose() {
        if (!discard) {
            for (int i = 1; i < 3; i++) // 距離は近い順を保つ
                cfg.lods[i].maxDistance = Math.max(cfg.lods[i].maxDistance, cfg.lods[i - 1].maxDistance);
            cfg.save();
            onSaved.run();
        }
        super.onClose();
    }

    @Override
    public boolean isPauseScreen() { return false; }

    /** LODと負荷に関わる値だけを入れ替える。色の濃さなどは変えない。 */
    private void preset(int p) {
        double[][] dist = {{8, 14, 22, 32}, {10, 20, 32, 48}, {14, 28, 44, 64}};
        for (int i = 0; i < 4; i++) {
            Config.Lod l = cfg.lods[i];
            l.maxDistance = dist[p][i];
            l.res = new int[][]{{8, 4, 2, 1}, {16, 8, 4, 1}, {16, 16, 8, 2}}[p][i];
            l.sunSamples = new int[][]{{1, 1, 1, 1}, {3, 1, 1, 1}, {4, 3, 1, 1}}[p][i];
            l.maxLights = new int[][]{{3, 2, 1, 0}, {4, 3, 2, 0}, {6, 4, 3, 1}}[p][i];
            l.aoRays = new int[][]{{2, 0, 0, 0}, {4, 2, 0, 0}, {6, 4, 2, 0}}[p][i];
            l.reflections = i < new int[]{1, 2, 3}[p];
        }
        cfg.textureRange = new double[]{8, 16, 24}[p];
    }

    private static String percent(double v) { return Math.round(v * 100) + "%"; }

    /** 2列に並べるときの次の位置。 */
    private int[] next() {
        int i = slot++;
        return new int[]{width / 2 - 155 + (i % 2) * 158, 42 + (i / 2) * 24};
    }

    private void button(int x, int y, int w, String label, Runnable action) {
        addRenderableWidget(Button.builder(Component.literal(label), b -> { action.run(); rebuildWidgets(); })
                .bounds(x, y, w, 20).build());
    }

    private void toggle(String name, boolean on, Runnable flip) {
        int[] p = next();
        button(p[0], p[1], 152, name + ": " + (on ? "ON" : "OFF"), flip);
    }

    private void slider(String name, double min, double max, double step, double now,
                        DoubleConsumer set, DoubleFunction<String> text) {
        int[] p = next();
        double start = Math.clamp((now - min) / (max - min), 0, 1);
        var s = new AbstractSliderButton(p[0], p[1], 152, 20,
                Component.literal(name + ": " + text.apply(now)), start) {
            private double current() { return min + Math.round(value * (max - min) / step) * step; }
            @Override protected void updateMessage() { setMessage(Component.literal(name + ": " + text.apply(current()))); }
            @Override protected void applyValue() { set.accept(current()); }
        };
        addRenderableWidget(s);
    }
}
