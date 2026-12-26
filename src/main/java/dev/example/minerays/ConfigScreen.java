package dev.example.minerays;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import java.util.*;
import java.util.function.*;

/** Settings screen: translucent buttons stacked on the left over a background image. */
final class ConfigScreen extends Screen {
    private record Row(String name, double min, double max, double step, DoubleSupplier get,
                       DoubleConsumer set, DoubleFunction<String> text, boolean toggle) {}
    /** Clickable area. press receives the horizontal position (0 to 1). */
    private record Zone(int x, int y, int w, int h, DoubleConsumer press, boolean drag) {}

    private static final int BG = 0xB4141418, BG_HOVER = 0x96686870, WHITE = 0xFFFFFFFF;
    private static final int GRAY = 0xFFD2D2D2, RED = 0xFFFF5A44;
    private static final String[] TABS = {"near", "mid", "far", "farthest", "general"};

    private final Screen parent;
    private final Runnable onSaved;
    private final List<Zone> zones = new ArrayList<>();
    private Config cfg = Config.load();
    private Zone dragging;
    private int tab = -1;          // -1 = main page
    private String applied = "";
    // Animation state
    private final Map<String, Float> anims = new HashMap<>();
    private int shownTab = -2;
    private long pageStart, lastFrame;
    private float dt;

    ConfigScreen(Screen parent, Runnable onSaved) {
        super(Component.translatable("minerays.title"));
        this.parent = parent;
        this.onSaved = onSaved;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        long time = System.nanoTime();
        dt = lastFrame == 0 ? 0 : Math.min(0.05f, (time - lastFrame) / 1e9f);
        lastFrame = time;
        if (shownTab != tab) { shownTab = tab; pageStart = time; }
        float e = ease(0, 0.45f);
        int image = tab < 0 ? 5 : tab;
        // Fixed integer size; zoom and pan use the float matrix to avoid rounding jitter
        double cover = Math.max(width / 960.0, height / 496.0) * 1.1; // Margin so edges never show
        int w = (int) Math.ceil(960 * cover), h = (int) Math.ceil(496 * cover);
        // Move opposite to the mouse, up to 3% of the screen
        float px = follow("bgx", (0.5f - Math.clamp(mouseX / (float) width, 0, 1)) * width * 0.06f, 6);
        float py = follow("bgy", (0.5f - Math.clamp(mouseY / (float) height, 0, 1)) * height * 0.06f, 6);
        float zoom = 1 + 0.04f * (1 - e); // Slight zoom-out when the page changes
        g.pose().pushMatrix();
        g.pose().translate(width / 2f + px, height / 2f + py);
        g.pose().scale(zoom, zoom);
        g.pose().translate(-w / 2f, -h / 2f);
        g.blit(RenderPipelines.GUI_TEXTURED, Identifier.fromNamespaceAndPath("minerays", "textures/gui/bg" + image + ".png"),
                0, 0, 0, 0, w, h, w, h);
        g.pose().popMatrix();
        g.fill(0, 0, width, height, (int) ((1 - e) * 140) << 24);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        zones.clear();
        int w = Math.clamp((int) (width * 0.24), 170, 240), gap = 4;
        List<Row> rows = tab < 0 ? List.of() : rows();
        int count = tab < 0 ? TABS.length + 3 : rows.size();
        int h = Math.min(28, (height - 16 - gap * (count - 1)) / count);
        int y = 8;

        if (tab < 0) {
            for (int i = 0; i < TABS.length; i++, y += h + gap) {
                int t = i;
                item(g, y, w, h, tr("tab." + TABS[i]), ">", GRAY, -1, mouseX, mouseY);
                zone(0, y, w, h, () -> { tab = t; applied = ""; });
            }
            String[] presets = {tr("preset.light"), tr("preset.standard"), tr("preset.quality")};
            for (int i = 0; i < 3; i++, y += h + gap) {
                int p = i;
                item(g, y, w, h, tr("preset.label", presets[i]), applied.equals(presets[i]) ? tr("preset.applied") : "",
                        RED, -1, mouseX, mouseY);
                zone(0, y, w, h, () -> { preset(p); applied = presets[p]; });
            }
        } else {
            for (Row r : rows) {
                double now = r.get().getAsDouble();
                if (r.toggle()) {
                    item(g, y, w, h, r.name(), now > 0 ? "ON" : "OFF", now > 0 ? GRAY : RED, -1, mouseX, mouseY);
                    zone(0, y, w, h, () -> r.set().accept(now > 0 ? 0 : 1));
                } else {
                    double ratio = Math.clamp((now - r.min()) / (r.max() - r.min()), 0, 1);
                    item(g, y, w, h, r.name(), r.text().apply(now), GRAY, ratio, mouseX, mouseY);
                    zones.add(new Zone(0, y, w, h, p -> {
                        double v = Math.clamp((p - 0.05) / 0.9, 0, 1) * (r.max() - r.min());
                        r.set().accept(r.min() + Math.round(v / r.step()) * r.step());
                    }, true));
                }
                y += h + gap;
            }
        }

        // Top right: Back / Revert (slide in from the right)
        int bw = 80, bx = width - bw;
        int slide = (int) (bw * (1 - ease(0.05f, 0.35f)));
        g.pose().pushMatrix();
        g.pose().translate(slide, 0);
        corner(g, bx, 8, bw, tr("back"), mouseX, mouseY, this::back);
        corner(g, bx, 34, bw, tr("revert"), mouseX, mouseY, () -> { cfg = Config.load(); applied = ""; });
        g.pose().popMatrix();
    }

    private static String tr(String key, Object... args) {
        return Component.translatable("minerays." + key, args).getString();
    }

    private static Component bold(String s) { return Component.literal(s).withStyle(ChatFormatting.BOLD); }

    /** 0 to 1 over duration, starting delay seconds after page open (ease-out). */
    private float ease(float delay, float duration) {
        float t = Math.clamp(((System.nanoTime() - pageStart) / 1e9f - delay) / duration, 0, 1);
        return 1 - (1 - t) * (1 - t) * (1 - t);
    }

    /** Smoothly approach the target. */
    private float follow(String key, float target, float speed) {
        float now = anims.getOrDefault(key, target);
        now += (target - now) * (1 - (float) Math.exp(-dt * speed));
        anims.put(key, now);
        return now;
    }

    private static int mix(int a, int b, float t) {
        int out = 0;
        for (int shift = 0; shift < 32; shift += 8) {
            int x = a >>> shift & 255, y = b >>> shift & 255;
            out |= Math.round(x + (y - x) * t) << shift;
        }
        return out;
    }

    private void item(GuiGraphicsExtractor g, int y, int w, int h, String name, String value, int accent,
                      double ratio, int mouseX, int mouseY) {
        String key = tab + ":" + name;
        float hover = follow(key + "h", inside(mouseX, mouseY, 0, y, w, h) ? 1 : 0, 14);
        float enter = ease(Math.max(0, y / (float) height) * 0.25f, 0.35f);
        g.pose().pushMatrix();
        g.pose().translate(-w * (1 - enter), 0);
        g.fill(0, y, w - 3, y + h, mix(BG, BG_HOVER, hover));
        float red = follow(key + "a", accent == RED ? 1 : 0, 10);
        g.fill(w - 3, y, w, y + h, mix(mix(GRAY, RED, red), RED, hover));
        if (ratio >= 0) {
            float shown = follow(key + "r", (float) ratio, 16);
            g.fill(0, y + h - 2, (int) ((w - 3) * (0.05 + shown * 0.9)), y + h, 0xC0FFFFFF);
        }
        g.text(font, bold(name), 8 + Math.round(hover * 4), y + (h - 8) / 2, WHITE, true);
        g.text(font, bold(value), w - 10 - font.width(bold(value)), y + (h - 8) / 2, GRAY, true);
        g.pose().popMatrix();
    }

    private void corner(GuiGraphicsExtractor g, int x, int y, int w, String label, int mouseX, int mouseY,
                        Runnable action) {
        float hover = follow("c" + label, inside(mouseX, mouseY, x, y, w, 22) ? 1 : 0, 14);
        g.fill(x, y, x + 3, y + 22, mix(GRAY, RED, hover));
        g.fill(x + 3, y, x + w, y + 22, mix(BG, BG_HOVER, hover));
        g.text(font, bold(label), x + w - 9 - font.width(bold(label)), y + 7, WHITE, true);
        zone(x, y, w, 22, action);
    }

    private List<Row> rows() {
        List<Row> out = new ArrayList<>();
        if (tab < 4) {
            Config.Lod l = cfg.lods[tab];
            int[] res = {1, 2, 4, 8, 16};
            if (tab < 3) out.add(slider(tr("option.distance"), 4, 80, 2, () -> l.maxDistance, v -> l.maxDistance = v, v -> (int) v + " m"));
            out.add(slider(tr("option.resolution"), 0, 4, 1, () -> Integer.numberOfTrailingZeros(l.res),
                    v -> l.res = res[(int) v], v -> res[(int) v] + "x" + res[(int) v]));
            out.add(slider(tr("option.sun_rays"), 1, 6, 1, () -> l.sunSamples, v -> l.sunSamples = (int) v, v -> tr("value.rays", (int) v)));
            out.add(slider(tr("option.lights"), 0, 10, 1, () -> l.maxLights, v -> l.maxLights = (int) v, v -> tr("value.count", (int) v)));
            out.add(slider(tr("option.ao"), 0, 8, 1, () -> l.aoRays, v -> l.aoRays = (int) v, v -> tr("value.rays", (int) v)));
            out.add(toggle(tr("option.reflections"), () -> l.reflections, v -> l.reflections = v));
        } else {
            out.add(slider(tr("option.texture_range"), 0, 48, 2, () -> cfg.textureRange, v -> cfg.textureRange = v, v -> (int) v + " m"));
            out.add(slider(tr("option.threads"), 0, Runtime.getRuntime().availableProcessors(), 1, () -> cfg.threads,
                    v -> cfg.threads = (int) v, v -> v == 0 ? tr("value.auto") : String.valueOf((int) v)));
            out.add(slider(tr("option.shadow"), 0, 1, 0.05, () -> cfg.shadowStrength, v -> cfg.shadowStrength = v, ConfigScreen::percent));
            out.add(slider(tr("option.light_color"), 0, 1, 0.05, () -> cfg.lightStrength, v -> cfg.lightStrength = v, ConfigScreen::percent));
            out.add(slider(tr("option.reflect"), 0, 2, 0.1, () -> cfg.reflectStrength, v -> cfg.reflectStrength = v, ConfigScreen::percent));
            out.add(slider(tr("option.glass"), 0.5, 2, 0.1, () -> cfg.glassStrength, v -> cfg.glassStrength = v, ConfigScreen::percent));
            out.add(toggle(tr("option.upscaling"), () -> cfg.upscaling, v -> cfg.upscaling = v));
            out.add(toggle(tr("option.entity_shadows"), () -> cfg.entityShadows, v -> cfg.entityShadows = v));
            out.add(slider(tr("option.entity_range"), 8, 48, 4, () -> cfg.entityShadowRange,
                    v -> cfg.entityShadowRange = v, v -> (int) v + " m"));
        }
        return out;
    }

    private static Row slider(String n, double min, double max, double step, DoubleSupplier get,
                              DoubleConsumer set, DoubleFunction<String> text) {
        return new Row(n, min, max, step, get, set, text, false);
    }

    private static Row toggle(String n, BooleanSupplier get, Consumer<Boolean> set) {
        return new Row(n, 0, 1, 1, () -> get.getAsBoolean() ? 1 : 0, v -> set.accept(v > 0), v -> "", true);
    }

    private void zone(int x, int y, int w, int h, Runnable action) {
        zones.add(new Zone(x, y, w, h, p -> action.run(), false));
    }

    private static boolean inside(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        for (Zone z : List.copyOf(zones)) {
            if (!inside(event.x(), event.y(), z.x(), z.y(), z.w(), z.h())) continue;
            if (z.drag()) dragging = z;
            z.press().accept((event.x() - z.x()) / z.w());
            return true;
        }
        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (dragging == null) return super.mouseDragged(event, dx, dy);
        dragging.press().accept(Math.clamp((event.x() - dragging.x()) / dragging.w(), 0, 1));
        return true;
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        dragging = null;
        return super.mouseReleased(event);
    }

    private void back() {
        if (tab >= 0) tab = -1;
        else onClose();
    }

    /** Saves and applies on close. */
    @Override
    public void onClose() {
        for (int i = 1; i < 3; i++) // Keep distances in ascending order
            cfg.lods[i].maxDistance = Math.max(cfg.lods[i].maxDistance, cfg.lods[i - 1].maxDistance);
        cfg.save();
        onSaved.run();
        Minecraft.getInstance().gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() { return parent != null; }

    /** Changes only LOD and performance values, not color strengths. */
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
}
