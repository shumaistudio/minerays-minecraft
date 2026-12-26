package dev.example.minerays;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.FeatureRendererRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.SubmitRenderPhases;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Screenshot;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRendererType;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class MineRaysClient implements ClientModInitializer {
    private record Key(long pos, Direction face) {}
    private record Quad(float u0, float v0, float u1, float v1, int argb) {}
    private record Mesh(float[] verts, int[] colors) {}
    /** Textured face without directional shading that replaces the vanilla face. */
    private record Base(Identifier tex, float[] xyz, float[] uv, int[] light, int color, int layer) {}
    private record Face(BlockPos pos, Direction dir, Mesh mesh, List<Base> base, boolean water, double height,
                        Config.Lod lod, boolean far, long stamp, long time, Vec3 eye, boolean reflective) {}
    private record Surface(long stamp, long view, List<Key> keys) {}
    private record Job(Key key, double priority, World world, Vec3 eye, long now) {}
    private record Draw(Face face, float x, float y, float z, float eps) {}

    /** Water overlays are drawn after water (translucent terrain). */
    private record WaterSubmit(PoseStack.Pose pose, List<Draw> draws) implements SubmitNode {
        @Override
        public FeatureRendererType<? extends SubmitNode> featureType() { return WaterRenderer.TYPE; }
    }
    private static final class WaterRenderer extends RenderTypeFeatureRenderer<WaterSubmit> {
        static final FeatureRendererType<WaterSubmit> TYPE = FeatureRendererType.create("minerays_water");
        @Override
        protected void buildGroup(FeatureFrameContext context, List<WaterSubmit> submits) {
            VertexConsumer buf = getVertexBuilder(RenderTypes.debugQuads());
            for (WaterSubmit s : submits) for (Draw d : s.draws()) overlay(s.pose(), buf, d);
        }
    }

    private volatile Config cfg;
    private final Materials materials = new Materials();
    private final Tracer tracer = new Tracer(materials);
    private volatile FaceShader shader;
    private volatile World world = new World();
    private final Map<Key, Face> faces = new ConcurrentHashMap<>();
    private final Map<Long, Surface> surfaces = new ConcurrentHashMap<>();
    private volatile Queue<Job> nearJobs = new ConcurrentLinkedQueue<>();
    private final Set<Key> inFlight = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean planBusy = new AtomicBoolean();
    private final ExecutorService planThread = daemon("minerays-plan", Thread.NORM_PRIORITY);
    private final AtomicBoolean farBusy = new AtomicBoolean(), entityBusy = new AtomicBoolean();
    private volatile List<Key> drawNear = List.of(), drawFar = List.of();
    private volatile List<Face> entityFaces = List.of();
    private ExecutorService pool;
    private final ExecutorService farThread = daemon("minerays-far", Thread.MIN_PRIORITY);
    private final ExecutorService entityThread = daemon("minerays-entity", Thread.NORM_PRIORITY);
    private int[][] sections;
    // Photo mode: 0=off 1=computing faces 2=computing entities 3=capturing
    private volatile int photo;
    private final Map<Key, Face> photoFaces = new ConcurrentHashMap<>();
    private volatile List<Key> photoKeys = List.of();
    private final AtomicInteger photoDone = new AtomicInteger();
    private volatile int photoTotal;
    private ExecutorService photoPool;
    private Vec3 photoEye, photoLook;
    private int photoFrames;
    private boolean hudToggled, photoRequested;
    // Distant faces hidden behind terrain (not drawn or computed)
    private final Map<Key, Boolean> visibility = new ConcurrentHashMap<>();
    private volatile long visibilityCell;
    private int cursor, nearCursor, ticks, renderDistance;
    private ClientLevel lastLevel;
    private boolean enabled = true, errorShown, openScreen;

    private static ExecutorService daemon(String name, int priority) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            t.setPriority(priority);
            return t;
        });
    }

    @Override
    public void onInitializeClient() {
        reload();
        FeatureRendererRegistry.register(WaterRenderer.TYPE, WaterRenderer::new);
        // Add a button to the top left of the Options screen
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (screen instanceof OptionsScreen) {
                Button button = Button.builder(Component.translatable("minerays.title"),
                                b -> client.gui.setScreen(new ConfigScreen(screen, this::reload)))
                        .bounds(6, 6, 100, 20).build();
                Screens.getWidgets(screen).add(button);
                placeInGap(screen, button);
                // Resizing moves the vanilla buttons without re-initializing, so keep following them
                ScreenEvents.afterTick(screen).register(current -> placeInGap(current, button));
            }
        });
        KeyMapping openKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.minerays.open", InputConstants.Type.KEYBOARD, InputConstants.KEY_J, KeyMapping.Category.MISC));
        KeyMapping photoKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.minerays.photo", InputConstants.Type.KEYBOARD, InputConstants.KEY_K, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (photoKey.consumeClick()) {
                if (photo != 0) endPhoto(mc, Component.translatable("minerays.photo.cancelled"));
                else startPhoto(mc);
            }
            while (openKey.consumeClick()) openScreen = true;
            if (photoRequested && mc.gui.screen() == null) { photoRequested = false; startPhoto(mc); }
            if (openScreen && mc.gui.screen() == null) {
                openScreen = false;
                mc.gui.setScreen(new ConfigScreen(null, this::reload));
            }
            tick(mc);
        });
        LevelRenderEvents.COLLECT_SUBMITS.register(context -> {
            Minecraft mc = Minecraft.getInstance();
            if (!enabled || mc.player == null) return;
            Vec3 cam = context.levelState().cameraRenderState.pos;
            boolean shooting = photo == 3;
            if (shooting) photoFrames++;
            Map<Key, Face> source = shooting ? photoFaces : faces;
            Vec3 look = mc.player.getViewVector(1f);
            boolean third = mc.player.getEyePosition().distanceToSqr(cam) > 1;
            // Keep the block being broken vanilla so the cracks stay visible
            BlockPos breaking = mc.options.keyAttack.isDown() && mc.hitResult instanceof BlockHitResult h
                    ? h.getBlockPos() : null;

            Map<Identifier, List<Draw>>[] base = new Map[]{new HashMap<>(), new HashMap<>()};
            List<Draw> solid = new ArrayList<>(), dynamic = new ArrayList<>(), water = new ArrayList<>();
            for (Face f : entityFaces) {
                Draw d = place(f, cam, look, third, 0.002);
                if (d == null) continue;
                (f.water() ? water : dynamic).add(d);
            }
            List<Key> near = shooting ? photoKeys : drawNear, far = shooting ? List.of() : drawFar;
            for (List<Key> list : List.of(near, far)) for (Key key : list) {
                Face f = source.get(key);
                if (f == null || f.pos().equals(breaking)) continue;
                // Distant sunlit top faces look like vanilla, so skip them
                if (!shooting && f.far() && f.dir() == Direction.UP && !f.water() && f.mesh().colors().length == 0) continue;
                Draw d = place(f, cam, look, third, 0.0012);
                if (d == null) continue;
                if (f.water()) water.add(d);
                else if (f.mesh().colors().length > 0) solid.add(d);
                for (Base b : f.base())
                    base[b.layer()].computeIfAbsent(b.tex(), k -> new ArrayList<>()).add(place(f, cam, look, third, 0.0006));
            }

            var collector = context.submitNodeCollector();
            PoseStack stack = context.poseStack();
            for (int layer = 0; layer < 2; layer++) {
                int l = layer;
                base[layer].forEach((tex, draws) -> collector.order(l + 1).submitCustomGeometry(stack,
                        RenderTypes.text(tex), (pose, buf) -> {
                            for (Draw d : draws) for (Base b : d.face().base()) {
                                if (b.layer() != l || !b.tex().equals(tex)) continue;
                                Vec3 n = FaceShader.normal(d.face().dir());
                                float e = d.eps() * (1 + 0.2f * l);
                                for (int i = 0; i < 4; i++)
                                    buf.addVertex(pose, d.x() + b.xyz()[i * 3] + (float) n.x * e,
                                                    d.y() + b.xyz()[i * 3 + 1] + (float) n.y * e,
                                                    d.z() + b.xyz()[i * 3 + 2] + (float) n.z * e)
                                            .setColor(b.color()).setUv(b.uv()[i * 2], b.uv()[i * 2 + 1])
                                            .setLight(b.light()[i]);
                            }
                        }));
            }
            collector.order(3).submitCustomGeometry(stack, RenderTypes.debugQuads(),
                    (pose, buf) -> solid.forEach(d -> overlay(pose, buf, d)));
            collector.order(4).submitCustomGeometry(stack, RenderTypes.debugQuads(),
                    (pose, buf) -> dynamic.forEach(d -> overlay(pose, buf, d)));
            if (!water.isEmpty())
                collector.submitCustom(SubmitRenderPhases.AFTER_TERRAIN, new WaterSubmit(stack.last().copy(), water));
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                ClientCommands.literal("minerays")
                        .then(ClientCommands.literal("photo").executes(c -> { photoRequested = true; return 1; }))
                        .then(ClientCommands.literal("config").executes(c -> { openScreen = true; return 1; }))
                        .then(ClientCommands.literal("toggle").executes(c -> {
                            enabled = !enabled;
                            c.getSource().sendFeedback(Component.literal("MineRays: " + (enabled ? "ON" : "OFF")));
                            return 1;
                        }))
                        .then(ClientCommands.literal("reload").executes(c -> {
                            reload();
                            c.getSource().sendFeedback(Component.translatable("minerays.command.reloaded"));
                            return 1;
                        }))
                        .then(ClientCommands.literal("stats").executes(c -> {
                            c.getSource().sendFeedback(Component.translatable("minerays.command.stats",
                                    faces.size(), nearJobs.size(), world.lightsAround(c.getSource().getPlayer().blockPosition()).size()));
                            return 1;
                        }))));
    }

    /** Puts the button in the empty row below the first row of the Options screen, spanning both columns. */
    private static void placeInGap(Screen screen, Button button) {
        List<AbstractWidget> rows = new ArrayList<>();
        for (AbstractWidget w : Screens.getWidgets(screen))
            if (w != button && w.getWidth() >= 140) rows.add(w);
        rows.sort(Comparator.comparingInt(AbstractWidget::getY));
        int left = Integer.MAX_VALUE, right = 0;
        for (AbstractWidget w : rows) {
            left = Math.min(left, w.getX());
            right = Math.max(right, w.getX() + w.getWidth());
        }
        int bottom = rows.isEmpty() ? 0 : rows.get(0).getY() + rows.get(0).getHeight();
        for (AbstractWidget w : rows) {
            if (w.getY() - bottom >= 24) {
                button.setX(left);
                button.setY(bottom + (w.getY() - bottom - 20) / 2);
                button.setWidth(right - left);
                return;
            }
            bottom = Math.max(bottom, w.getY() + w.getHeight());
        }
        // No empty row (another layout): stay in the top left corner
        button.setX(6);
        button.setY(6);
        button.setWidth(100);
    }

    /** Returns null for off-screen and back faces. */
    private static Draw place(Face f, Vec3 cam, Vec3 look, boolean third, double eps) {
        double x = f.pos().getX() - cam.x, y = f.pos().getY() - cam.y, z = f.pos().getZ() - cam.z;
        double cx = x + 0.5, cy = y + 0.5, cz = z + 0.5;
        double len = Math.sqrt(cx * cx + cy * cy + cz * cz);
        if (!third && len > 3 && (cx * look.x + cy * look.y + cz * look.z) < len * 0.3) return null;
        Vec3 n = FaceShader.normal(f.dir());
        if ((cx + n.x * 0.5) * n.x + (cy + n.y * 0.5) * n.y + (cz + n.z * 0.5) * n.z >= 0 && !f.water()) return null;
        return new Draw(f, (float) x, (float) y, (float) z, (float) (eps * (1 + len * 0.12)));
    }

    private static void overlay(PoseStack.Pose pose, VertexConsumer buf, Draw d) {
        Vec3 n = FaceShader.normal(d.face().dir());
        float ox = d.x() + (float) n.x * d.eps(), oy = d.y() + (float) n.y * d.eps(), oz = d.z() + (float) n.z * d.eps();
        float[] v = d.face().mesh().verts();
        int[] colors = d.face().mesh().colors();
        for (int q = 0; q < colors.length; q++)
            for (int k = q * 12; k < q * 12 + 12; k += 3)
                buf.addVertex(pose, ox + v[k], oy + v[k + 1], oz + v[k + 2]).setColor(colors[q]);
    }

    private void reload() {
        if (photo != 0) endPhoto(Minecraft.getInstance(), Component.translatable("minerays.photo.cancelled"));
        if (pool != null) pool.shutdownNow();
        cfg = Config.load();
        materials.clear();
        tracer.clear();
        tracer.textureRange = cfg.textureRange;
        tracer.glassStrength = cfg.glassStrength;
        shader = new FaceShader(cfg, materials, tracer);
        int threads = cfg.threads > 0 ? cfg.threads : Math.max(1, Runtime.getRuntime().availableProcessors() / 2 - 2);
        pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "minerays");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY + 1);
            return t;
        });
        clearWorld();
        for (int i = 0; i < threads; i++) pool.execute(this::work);
        renderDistance = 0; // Rebuild the section list on the next tick
    }

    private void buildSections(int r) {
        renderDistance = r;
        List<int[]> list = new ArrayList<>();
        for (int x = -r; x <= r; x++) for (int y = -3; y <= 3; y++) for (int z = -r; z <= r; z++)
            list.add(new int[]{x, y, z});
        list.sort(Comparator.comparingInt(o -> o[0] * o[0] + o[1] * o[1] + o[2] * o[2]));
        sections = list.toArray(int[][]::new);
    }

    private void clearWorld() {
        world = new World();
        faces.clear();
        surfaces.clear();
        nearJobs = new ConcurrentLinkedQueue<>();
        inFlight.clear();
        visibility.clear();
        drawNear = drawFar = List.of();
        entityFaces = List.of();
        cursor = nearCursor = 0;
    }

    private void tick(Minecraft mc) {
        if (mc.level != lastLevel) {
            if (photo != 0) endPhoto(mc, Component.translatable("minerays.photo.cancelled"));
            lastLevel = mc.level;
            reload();
        }
        if (!enabled || mc.level == null || mc.player == null || mc.isPaused()) return;
        ClientLevel level = mc.level;
        Vec3 eye = mc.player.getEyePosition(), look = mc.player.getViewVector(1f);
        if (photo != 0) { tickPhoto(mc, eye, look); return; } // Normal updates stop during photo mode
        BlockPos origin = BlockPos.containing(eye);
        int distance = Math.min(16, mc.options.getEffectiveRenderDistance());
        if (distance != renderDistance) buildSections(distance);
        World w = world;
        w.environment(level);
        w.eye = eye;
        ticks++;

        // The 27 sections around the player cycle quickly; use the spare time for the rest
        int ox = origin.getX() >> 4, oy = origin.getY() >> 4, oz = origin.getZ() >> 4;
        w.capture(level, ox, oy, oz);
        for (int i = 0; i < 7; i++) {
            int n = nearCursor++ % 27;
            w.capture(level, ox + n % 3 - 1, oy + n / 3 % 3 - 1, oz + n / 9 - 1);
        }
        long budget = (long) (cfg.budgetMs * 500_000), start = System.nanoTime();
        do {
            int[] o = sections[cursor++ % sections.length];
            w.capture(level, ox + o[0], oy + o[1], oz + o[2]);
        } while (System.nanoTime() - start < budget);

        long now = level.getGameTime();
        if (ticks % 2 == 0) updateEntities(level, w, eye);
        // Near and mid every 2 ticks, far and farthest every 10 ticks
        if (ticks % 2 == 0 && planBusy.compareAndSet(false, true))
            planThread.execute(() -> guard(w, () -> {
                // Replace the old queue with one sorted from the current position
                nearJobs = new ConcurrentLinkedQueue<>(plan(w, eye, look, now, false));
            }, () -> planBusy.set(false)));
        if (ticks % 10 == 0 && farBusy.compareAndSet(false, true))
            farThread.execute(() -> guard(w, () -> planFar(w, eye, look, now), () -> farBusy.set(false)));
    }

    private void work() {
        while (!Thread.currentThread().isInterrupted()) {
            Job j = nearJobs.poll();
            if (j == null) {
                try { Thread.sleep(5); } catch (InterruptedException e) { return; }
            } else if (inFlight.add(j.key())) {
                guard(j.world(), () -> compute(j.world(), j.key(), j.eye(), j.now(), false),
                        () -> inFlight.remove(j.key()));
            }
        }
    }

    private void guard(World w, Runnable task, Runnable done) {
        try {
            if (w == world) task.run();
        } catch (RejectedExecutionException ignored) {
        } catch (RuntimeException e) {
            if (!errorShown) { errorShown = true; e.printStackTrace(); }
        } finally {
            done.run();
        }
    }

    /** Collects the faces of one distance band and returns those to recompute. */
    private List<Job> plan(World w, Vec3 eye, Vec3 look, long now, boolean far) {
        List<Job> jobs = new ArrayList<>();
        List<Key> draw = new ArrayList<>();
        Set<Key> alive = new HashSet<>();
        double split = cfg.nearRange();
        long deadline = System.nanoTime() + 150_000_000;
        if (far) {
            long cell = BlockPos.asLong((int) Math.floor(eye.x / 2), (int) Math.floor(eye.y / 2), (int) Math.floor(eye.z / 2))
                    * 31 + now / 200;
            if (cell != visibilityCell) { visibility.clear(); visibilityCell = cell; }
        }
        for (long sk : w.secs.keySet()) {
            int sx = BlockPos.getX(sk), sy = BlockPos.getY(sk), sz = BlockPos.getZ(sk);
            double mid = Math.sqrt(new BlockPos(sx * 16 + 8, sy * 16 + 8, sz * 16 + 8).distToCenterSqr(eye.x, eye.y, eye.z));
            if (far ? mid < split - 14 : mid > split + 14) continue;
            long stamp = w.stamp(sx, sy, sz);
            long view = far ? 0 : BlockPos.asLong((int) eye.x >> 2, (int) eye.y >> 2, (int) eye.z >> 2);
            Surface surf = surfaces.get(sk);
            if (surf == null || surf.stamp() != stamp || surf.view() != view) {
                surf = new Surface(stamp, view, exposed(w, sx, sy, sz, cfg.textureRange));
                surfaces.put(sk, surf);
            }
            long full = stamp * 1_000_000 + (far ? w.timeStep >> 5 : w.timeStep);
            for (Key k : surf.keys()) {
                BlockPos pos = BlockPos.of(k.pos());
                Vec3 to = Vec3.atCenterOf(pos).subtract(eye);
                double dist = to.length();
                if (dist > split != far) continue;
                Config.Lod lod = cfg.lodFor(dist);
                if (far) { // Skip underground faces that no light reaches
                    BlockPos out = pos.relative(k.face());
                    if (w.sky(out) == 0 && w.block(out) == 0) continue;
                }
                alive.add(k);
                if (far) {
                    Boolean seen = visibility.get(k);
                    if (seen == null && System.nanoTime() < deadline) {
                        seen = visible(w, pos, k.face(), eye);
                        visibility.put(k, seen);
                    }
                    if (Boolean.FALSE.equals(seen)) continue;
                }
                Face old = faces.get(k);
                draw.add(k);
                if (to.dot(FaceShader.normal(k.face())) > 0.5) continue;
                boolean dirty = old == null || old.lod() != lod || old.stamp() != full
                        || (old.reflective() && old.eye().distanceToSqr(eye) > 2 + dist * dist * 0.01 && now - old.time() > 4);
                if (!dirty) continue;
                double behind = dist > 4 && to.dot(look) < dist * 0.3 ? 64 : 0;
                jobs.add(new Job(k, dist + behind + (old == null ? 0 : 6), w, eye, now));
            }
        }
        faces.entrySet().removeIf(e -> !alive.contains(e.getKey())
                && Math.sqrt(e.getValue().pos().distToCenterSqr(eye.x, eye.y, eye.z)) > split == far);
        draw.sort(Comparator.comparingDouble(k -> BlockPos.of(k.pos()).distToCenterSqr(eye.x, eye.y, eye.z)));
        if (w == world) {
            if (far) drawFar = draw; else drawNear = draw;
        }
        jobs.sort(Comparator.comparingDouble(Job::priority));
        return jobs;
    }

    private void planFar(World w, Vec3 eye, Vec3 look, long now) {
        long start = System.nanoTime();
        for (Job j : plan(w, eye, look, now, true)) {
            if (w != world || System.nanoTime() - start > 200_000_000) break; // Yield so near faces are not starved
            compute(w, j.key(), eye, now, true);
        }
    }

    private List<Key> exposed(World w, int sx, int sy, int sz, double leafRange) {
        List<Key> out = new ArrayList<>();
        var pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 4096; i++) {
            pos.set((sx << 4) + (i & 15), (sy << 4) + (i >> 8), (sz << 4) + (i >> 4 & 15));
            BlockState s = w.state(pos);
            if (s.isAir()) continue;
            if (Materials.name(s).endsWith("leaves")) {
                if (w.eye.distanceToSqr(Vec3.atCenterOf(pos)) > leafRange * leafRange) continue;
                for (Direction d : Direction.values()) {
                    BlockState next = w.state(pos.relative(d));
                    if (!next.isSolidRender() && !Materials.name(next).endsWith("leaves")) out.add(new Key(pos.asLong(), d));
                }
            } else if (s.isSolidRender()) {
                for (Direction d : Direction.values())
                    if (!w.state(pos.relative(d)).isSolidRender()) out.add(new Key(pos.asLong(), d));
            } else if (s.getFluidState().is(FluidTags.WATER) && w.state(pos.above()).isAir()) {
                out.add(new Key(pos.asLong(), Direction.UP));
            }
        }
        return out;
    }

    private static boolean isWater(BlockState s) {
        return !s.isSolidRender() && !Materials.name(s).endsWith("leaves") && s.getFluidState().is(FluidTags.WATER);
    }

    private void compute(World w, Key k, Vec3 eye, long now, boolean far) {
        BlockPos at = BlockPos.of(k.pos());
        compute(w, k, eye, now, far, cfg.lodFor(Math.sqrt(at.distToCenterSqr(eye.x, eye.y, eye.z))), faces);
    }

    private void compute(World w, Key k, Vec3 eye, long now, boolean far, Config.Lod lod, Map<Key, Face> target) {
        BlockPos pos = BlockPos.of(k.pos());
        BlockState s = w.state(pos);
        if (s.isAir()) return;
        boolean water = isWater(s);
        double height = water ? s.getFluidState().getOwnHeight() : 1;
        long full = w.stamp(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4) * 1_000_000 + (far ? w.timeStep >> 5 : w.timeStep);
        Mesh m = mesh(merge(shader.shade(w, pos, s, k.face(), lod, eye, water, target == faces), lod.res), k.face(), height);
        boolean reflective = water ? lod.reflections : lod.reflections
                && (FaceShader.isReflective(Materials.name(s)) || materials.get(s, k.face()).spec != null);
        List<Base> base = water ? List.of() : base(w, pos, s, k.face());
        if (w == world) target.put(k, new Face(pos, k.face(), m, base, water, height, lod, far, full, now, eye, reflective));
    }

    /** Prepares the face texture with vanilla brightness but no directional shading. */
    private List<Base> base(World w, BlockPos pos, BlockState s, Direction face) {
        List<Base> out = new ArrayList<>();
        Vec3 n = FaceShader.normal(face);
        int[] light = new int[4];
        double[][] st = {{0, 0}, {0, 1}, {1, 1}, {1, 0}};
        Vec3 tu = FaceShader.point(face, 1, 0, 1).subtract(FaceShader.point(face, 0, 0, 1));
        Vec3 tv = FaceShader.point(face, 0, 1, 1).subtract(FaceShader.point(face, 0, 0, 1));
        for (int c = 0; c < 4; c++) { // Average of the 4 blocks around each corner
            double block = 0, sky = 0;
            int count = 0;
            for (int a = 0; a < 4; a++) {
                Vec3 off = n.add(tu.scale((a & 1) * (st[c][0] * 2 - 1))).add(tv.scale((a >> 1) * (st[c][1] * 2 - 1)));
                BlockPos q = pos.offset((int) off.x, (int) off.y, (int) off.z);
                if (w.state(q).isSolidRender()) continue;
                block += w.block(q);
                sky += w.sky(q);
                count++;
            }
            if (count > 0) light[c] = (int) (block * 16 / count) | (int) (sky * 16 / count) << 16;
        }
        for (var p : materials.planes(s)) {
            if (p.a().cross(p.b()).dot(n) >= 0) continue; // Only quads facing the same way as this face
            Vec3[] v = {p.o(), p.o().add(p.b()), p.o().add(p.a()).add(p.b()), p.o().add(p.a())};
            boolean onFace = true;
            for (Vec3 c : v) onFace &= Math.abs(c.subtract(0.5, 0.5, 0.5).dot(n) - 0.5) < 1e-3;
            if (!onFace) continue;
            float[] xyz = new float[12], uv = new float[8];
            int[] vl = new int[4];
            for (int i = 0; i < 4; i++) {
                double a = st[i][0], b = st[i][1], a0 = a, b0 = b;
                if (p.rot() == 90) { a0 = b; b0 = 1 - a; }
                else if (p.rot() == 180) { a0 = 1 - a; b0 = 1 - b; }
                else if (p.rot() == 270) { a0 = 1 - b; b0 = a; }
                uv[i * 2] = (float) ((p.uv()[0] + (p.uv()[2] - p.uv()[0]) * a0) / 16);
                uv[i * 2 + 1] = (float) ((p.uv()[1] + (p.uv()[3] - p.uv()[1]) * b0) / 16) * p.frame();
                xyz[i * 3] = (float) v[i].x; xyz[i * 3 + 1] = (float) v[i].y; xyz[i * 3 + 2] = (float) v[i].z;
                double nearest = 99;
                for (int c = 0; c < 4; c++) {
                    double d = v[i].distanceToSqr(FaceShader.point(face, st[c][0], st[c][1], 1));
                    if (d < nearest) { nearest = d; vl[i] = light[c]; }
                }
            }
            int color = p.tinted() ? 0xFF000000 | w.mapColor(pos) : 0xFFFFFFFF;
            out.add(new Base(p.id(), xyz, uv, vl, color, out.isEmpty() ? 0 : 1));
            if (out.size() == 2) break;
        }
        return out;
    }

    /** True if the eye can see the center or any corner of the face. */
    private boolean visible(World w, BlockPos pos, Direction face, Vec3 eye) {
        Vec3 n = FaceShader.normal(face);
        double[][] points = {{0.5, 0.5}, {0.05, 0.05}, {0.95, 0.05}, {0.05, 0.95}, {0.95, 0.95}};
        for (double[] p : points) {
            Vec3 to = Vec3.atLowerCornerOf(pos).add(FaceShader.point(face, p[0], p[1], 1)).add(n.scale(0.01)).subtract(eye);
            double dist = to.length();
            var hit = tracer.trace(w, eye, to.scale(1 / dist), dist - 0.02, null);
            if (hit == null || hit.pos().equals(pos)) return true;
        }
        return false;
    }

    private void startPhoto(Minecraft mc) {
        if (!enabled || mc.level == null || mc.player == null || renderDistance == 0) return;
        World w = world;
        Vec3 eye = mc.player.getEyePosition(), look = mc.player.getViewVector(1f);
        long now = mc.level.getGameTime();
        double range = renderDistance * 16;
        Config.Lod best = cfg.lods[0];
        nearJobs = new ConcurrentLinkedQueue<>();
        photoFaces.clear();
        photoDone.set(0);
        photoTotal = -1;
        photoEye = eye;
        photoLook = look;
        photo = 1;
        tracer.textureRange = 96;
        ExecutorService p = Executors.newFixedThreadPool(Math.max(1, Runtime.getRuntime().availableProcessors() - 2));
        photoPool = p;
        planThread.execute(() -> guard(w, () -> {
            List<Key> keys = new ArrayList<>();
            for (long sk : w.secs.keySet()) {
                if (photo != 1 || photoPool != p) return;
                for (Key k : exposed(w, BlockPos.getX(sk), BlockPos.getY(sk), BlockPos.getZ(sk), 96)) {
                    BlockPos pos = BlockPos.of(k.pos());
                    Vec3 to = Vec3.atCenterOf(pos).subtract(eye);
                    double dist = to.length();
                    if (dist > range || (dist > 4 && to.dot(look) < dist * 0.35)) continue; // Off screen
                    if (to.dot(FaceShader.normal(k.face())) > 0.5) continue;               // Back face
                    if (dist > 8 && !visible(w, pos, k.face(), eye)) continue;             // Occluded
                    keys.add(k);
                }
            }
            keys.sort(Comparator.comparingDouble(k -> BlockPos.of(k.pos()).distToCenterSqr(eye.x, eye.y, eye.z)));
            photoKeys = keys;
            photoTotal = keys.size();
            for (Key k : keys)
                p.execute(() -> guard(w, () -> compute(w, k, eye, now, false, best, photoFaces),
                        photoDone::incrementAndGet));
        }, () -> {}));
    }

    private void tickPhoto(Minecraft mc, Vec3 eye, Vec3 look) {
        if (eye.distanceToSqr(photoEye) > 0.25 || look.dot(photoLook) < 0.995) {
            endPhoto(mc, Component.translatable("minerays.photo.moved"));
            return;
        }
        World w = world;
        if (photo == 1) {
            Component text = photoTotal < 0 ? Component.translatable("minerays.photo.preparing")
                    : Component.translatable("minerays.photo.progress", photoDone.get(), photoTotal);
            mc.gui.hud.setOverlayMessage(text, false);
            if (photoTotal < 0 || photoDone.get() < photoTotal) return;
            photo = 2;
            var bodies = cfg.entityShadows
                    ? EntityMesh.capture(mc.level.entitiesForRendering(), eye, 64, materials)
                    : List.<EntityMesh.Body>of();
            Config config = cfg;
            entityThread.execute(() -> guard(w, () -> {
                List<EntityShadows.Mirror> mirrors = new ArrayList<>();
                for (Face face : photoFaces.values())
                    if (face.reflective()) mirrors.add(new EntityShadows.Mirror(face.pos(), face.dir(), face.height(),
                            FaceShader.mirror(face.water() ? "water" : Materials.name(w.state(face.pos())))));
                List<Face> out = new ArrayList<>();
                add(out, w, EntityShadows.compute(w, tracer, config, bodies, eye), eye);
                add(out, w, EntityShadows.reflections(w, tracer, mirrors, bodies, eye), eye);
                entityFaces = out;
            }, () -> {
                if (photo == 2) { photoFrames = 0; photo = 3; }
            }));
        } else if (photo == 3) {
            if (!mc.gui.hud.isHidden()) { // Hide the HUD, like F1
                mc.gui.hud.toggle();
                hudToggled = true;
                photoFrames = 0;
            }
            if (photoFrames < 3 || mc.gui.screen() != null) return;
            var dir = mc.gameDirectory.toPath().resolve("screenshots");
            var file = dir.resolve("minerays_" + System.currentTimeMillis() + ".png");
            Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image -> new Thread(() -> {
                try (image) {
                    Files.createDirectories(dir);
                    image.writeToFile(file);
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }).start());
            endPhoto(mc, Component.translatable("minerays.photo.saved", file.getFileName().toString()));
        }
    }

    private void endPhoto(Minecraft mc, Component message) {
        photo = 0;
        if (photoPool != null) photoPool.shutdownNow();
        photoPool = null;
        photoKeys = List.of();
        photoFaces.clear();
        entityFaces = List.of();
        tracer.textureRange = cfg.textureRange;
        if (hudToggled) { mc.gui.hud.toggle(); hudToggled = false; }
        mc.gui.hud.setOverlayMessage(message, false);
    }

    private static Mesh mesh(List<Quad> quads, Direction face, double height) {
        float[] v = new float[quads.size() * 12];
        int[] colors = new int[quads.size()];
        int n = 0;
        for (int q = 0; q < quads.size(); q++) {
            Quad r = quads.get(q);
            colors[q] = r.argb();
            float[][] uv = {{r.u0(), r.v0()}, {r.u0(), r.v1()}, {r.u1(), r.v1()}, {r.u1(), r.v0()}};
            for (float[] t : uv) {
                Vec3 c = FaceShader.point(face, t[0], t[1], height);
                v[n++] = (float) c.x; v[n++] = (float) c.y; v[n++] = (float) c.z;
            }
        }
        return new Mesh(v, colors);
    }

    /** Entity shadows and reflections are rebuilt on a separate thread. */
    private void updateEntities(ClientLevel level, World w, Vec3 eye) {
        if (!cfg.entityShadows) { entityFaces = List.of(); return; }
        if (!entityBusy.compareAndSet(false, true)) return;
        var bodies = EntityMesh.capture(level.entitiesForRendering(), eye, cfg.entityShadowRange, materials);
        Config config = cfg;
        entityThread.execute(() -> guard(w, () -> {
            List<EntityShadows.Mirror> mirrors = new ArrayList<>();
            for (Key key : drawNear) {
                Face f = faces.get(key);
                if (f == null || !f.reflective()) continue;
                BlockState s = w.state(f.pos());
                mirrors.add(new EntityShadows.Mirror(f.pos(), f.dir(), f.height(),
                        FaceShader.mirror(f.water() ? "water" : Materials.name(s))));
            }
            List<Face> out = new ArrayList<>();
            add(out, w, EntityShadows.compute(w, tracer, config, bodies, eye), eye);
            add(out, w, EntityShadows.reflections(w, tracer, mirrors, bodies, eye), eye);
            if (w == world) entityFaces = out;
        }, () -> entityBusy.set(false)));
    }

    private void add(List<Face> out, World w, List<EntityShadows.Patch> patches, Vec3 eye) {
        for (var p : patches) {
            Mesh m = mesh(merge(p.texels(), 16), p.face(), p.height());
            out.add(new Face(p.pos(), p.face(), m, List.of(), isWater(w.state(p.pos())), p.height(),
                    null, false, 0, 0, eye, false));
        }
    }

    /** Merges neighboring texels of the same color into one quad. */
    private static List<Quad> merge(int[] t, int res) {
        List<Quad> out = new ArrayList<>();
        boolean[] used = new boolean[t.length];
        for (int y = 0; y < res; y++) for (int x = 0; x < res; x++) {
            int c = t[y * res + x];
            if (used[y * res + x] || c == 0) continue;
            int w = 1, h = 1;
            while (x + w < res && !used[y * res + x + w] && t[y * res + x + w] == c) w++;
            grow:
            while (y + h < res) {
                for (int i = x; i < x + w; i++)
                    if (used[(y + h) * res + i] || t[(y + h) * res + i] != c) break grow;
                h++;
            }
            for (int j = y; j < y + h; j++) Arrays.fill(used, j * res + x, j * res + x + w, true);
            out.add(new Quad((float) x / res, (float) y / res, (float) (x + w) / res, (float) (y + h) / res, c));
        }
        return out;
    }
}
