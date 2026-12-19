package kr.traces;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 걸을 때 발밑에 납작한 글 디스플레이(배경색만 보이는 사각형)를 깔아 발자국을 만든다.
 * 맑은 날은 fade-minutes에 걸쳐, 비를 맞으면 rain-fade-minutes 안에 흐려져 사라진다.
 */
final class FootprintManager implements Listener {

    // 글 디스플레이 " " 한 글자의 배경 크기(블록): 폭 5px, 높이 11px, 1px = 1/40블록
    private static final float BG_W = 5f / 40f;
    private static final float BG_H = 11f / 40f;
    private static final float BG_CX = 0.5f / 40f;
    private static final float BG_CY = 5.5f / 40f;
    private static final float PRINT_W = 0.20f;   // 발자국 폭
    private static final float PRINT_L = 0.32f;   // 발자국 길이
    private static final float SIDE_OFFSET = 0.12f; // 몸 가운데에서 왼발/오른발까지(다리 사이 4px)
    private static final float LIFT = 0.012f;     // 땅에 붙지 않게 살짝 띄움(깜빡임 방지)
    private static final int MAX_SPAWNS_PER_TICK = 300;

    private final TracesPlugin plugin;
    private final File file;

    private boolean enabled;
    private long fadeMillis;
    private long rainFadeMillis;
    private int maxPerPlayer;
    private int maxTotal;
    private float viewRange;
    private Set<String> disabledWorlds = new HashSet<>();

    private final ArrayDeque<Footprint> all = new ArrayDeque<>();
    private final Map<UUID, ArrayDeque<Footprint>> byPlayer = new HashMap<>();
    private final Map<UUID, Walk> walks = new HashMap<>();

    FootprintManager(TracesPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "footprints.dat");
        readConfig();
    }

    void readConfig() {
        var c = plugin.getConfig();
        enabled = c.getBoolean("footprints.enabled", true);
        fadeMillis = (long) (Math.max(0.1, c.getDouble("footprints.fade-minutes", 30)) * 60_000L);
        rainFadeMillis = (long) (Math.max(0.1, c.getDouble("footprints.rain-fade-minutes", 5)) * 60_000L);
        maxPerPlayer = Math.max(10, c.getInt("footprints.max-per-player", 500));
        maxTotal = Math.max(10, c.getInt("footprints.max-total", 5000));
        viewRange = (float) Math.max(0.1, c.getDouble("footprints.view-range", 0.6));
        disabledWorlds = new HashSet<>(c.getStringList("footprints.disabled-worlds"));
        glowEnabled = c.getBoolean("footprints.glow-in-dark", true);
        glowRgb = parseRgb(c.getString("footprints.glow-color", "#C9D6E4"), 0xC9D6E4);
        for (Footprint f : all) f.shownLight = -1; // 다음 틱에 새 설정으로 다시 칠함
    }

    private static int parseRgb(String s, int fallback) {
        if (s == null) return fallback;
        try {
            return Integer.parseInt(s.trim().replace("#", ""), 16) & 0xFFFFFF;
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    // ---------------------------------------------------------------- 어둠 속 빛

    /** 이 밝기(0~15) 이하부터 빛나기 시작해 */
    private static final int GLOW_START_LIGHT = 7;
    /** 이 밝기 이하에서 가장 밝게 빛남 */
    private static final int GLOW_FULL_LIGHT = 2;
    /** 가장 어두울 때 발자국이 받는 빛(0~15) — 횃불 옆 정도면 너무 밝아 '은은함'이 사라짐 */
    private static final int GLOW_LIGHT = 9;
    /** 가장 어두울 때 원래 색에서 빛 색으로 섞이는 정도 */
    private static final float GLOW_MIX = 0.7f;

    private boolean glowEnabled;
    private int glowRgb;

    /** 주변 밝기 → 어둠 정도 0(밝음) ~ 1(캄캄) */
    private float darkness(int light) {
        if (!glowEnabled || light >= GLOW_START_LIGHT) return 0f;
        if (light <= GLOW_FULL_LIGHT) return 1f;
        return (float) (GLOW_START_LIGHT - light) / (GLOW_START_LIGHT - GLOW_FULL_LIGHT);
    }

    /** 발자국 자리의 지금 밝기(해·달의 시간까지 반영한 값) */
    private static int lightAt(World world, Footprint f) {
        return world.getBlockAt((int) Math.floor(f.x), (int) Math.floor(f.y), (int) Math.floor(f.z)).getLightLevel();
    }

    /** 닳은 정도와 어둠에 맞춰 색·진하기·받는 빛을 칠한다 */
    private void paint(TextDisplay td, Footprint f, int alpha, int light) {
        float d = darkness(light);
        int r = (f.rgb >> 16) & 0xFF, g = (f.rgb >> 8) & 0xFF, b = f.rgb & 0xFF;
        if (d > 0f) {
            float m = d * GLOW_MIX;
            r = Math.round(r + (((glowRgb >> 16) & 0xFF) - r) * m);
            g = Math.round(g + (((glowRgb >> 8) & 0xFF) - g) * m);
            b = Math.round(b + ((glowRgb & 0xFF) - b) * m);
            int lit = Math.max(light, Math.round(light + (GLOW_LIGHT - light) * d));
            td.setBrightness(new Display.Brightness(lit, 0));
        } else {
            td.setBrightness(null);
        }
        td.setBackgroundColor(Color.fromARGB(alpha, r, g, b));
        f.shownAlpha = alpha;
        f.shownLight = light;
    }

    /** 발자국 하나. wear 0 = 갓 찍힘, 1 = 사라짐 */
    static final class Footprint {
        final UUID world;
        final double x, y, z;
        final float angle;      // 발끝 방향(라디안)
        final int rgb;
        final int baseAlpha;
        final UUID owner;
        final boolean canGetWet; // 비가 내리는 곳인가(사막 등은 아님)
        double wear;
        TextDisplay entity;
        int shownAlpha = -1;
        int shownLight = -1;
        boolean removed;

        Footprint(UUID world, double x, double y, double z, float angle, int rgb, int baseAlpha, UUID owner, boolean canGetWet, double wear) {
            this.world = world; this.x = x; this.y = y; this.z = z; this.angle = angle;
            this.rgb = rgb; this.baseAlpha = baseAlpha; this.owner = owner; this.canGetWet = canGetWet; this.wear = wear;
        }

        int alpha() {
            return (int) Math.round(baseAlpha * (1.0 - wear));
        }
    }

    /**
     * 걷는 사람마다 다리 흔들림을 게임 속 걷기 동작과 똑같이 따라 셈한다.
     * (한 틱 움직인 거리 × 4를 1까지로 자른 값으로 속도를 0.4씩 따라가고, 그 속도만큼 위치가 쌓인다.
     *  다리는 cos(위치 × 0.6662)로 흔들리므로 위치가 π/0.6662만큼 쌓일 때마다 한 발이 앞으로 뻗어 땅을 딛는다.)
     */
    private static final class Walk {
        UUID world;
        double lastX, lastY, lastZ;
        double speed;      // 걷기 동작의 빠르기(0..1)
        double position;   // 걷기 동작이 쌓인 양
        long step;         // 지금까지 디딘 발 수
        boolean wasOnGround = true;
        int airTicks;
    }

    private static final double STEP_PHASE = Math.PI / 0.6662; // 한 발 내딛는 동작 길이
    private static final double LAND_FORWARD = 0.22;           // 딛는 발은 몸보다 조금 앞에 놓임

    int count() {
        return all.size();
    }

    // ---------------------------------------------------------------- 걷기

    /** 매 틱: 다리가 앞으로 뻗어 땅을 딛는 순간에 그 발 자리에 발자국을 찍는다. */
    void stepTick() {
        if (!enabled) return;
        for (Player p : Bukkit.getOnlinePlayers()) {
            Location at = p.getLocation();
            World world = at.getWorld();
            Walk w = walks.computeIfAbsent(p.getUniqueId(), k -> new Walk());
            if (w.world == null || !w.world.equals(world.getUID())) {
                w.world = world.getUID();
                w.lastX = at.getX();
                w.lastY = at.getY();
                w.lastZ = at.getZ();
                w.speed = 0;
                continue;
            }
            double dx = at.getX() - w.lastX, dz = at.getZ() - w.lastZ;
            double fell = w.lastY - at.getY();
            w.lastX = at.getX();
            w.lastY = at.getY();
            w.lastZ = at.getZ();
            double d = Math.sqrt(dx * dx + dz * dz);
            if (d > 2.0) { // 순간이동
                w.speed = 0;
                continue;
            }
            w.speed += (Math.min(d * 4.0, 1.0) - w.speed) * 0.4;
            w.position += w.speed;

            boolean grounded = isGrounded(p);
            boolean onGround = grounded && canLeavePrint(p, at);
            float bodyYaw = p.getBodyYaw();

            // 점프·낙하 뒤 착지: 두 발이 함께 찍힘
            if (onGround && !w.wasOnGround && w.airTicks >= 4 && fell > 0) {
                printFoot(p, world, at, bodyYaw, dx, dz, d, true, 0.0);
                printFoot(p, world, at, bodyYaw, dx, dz, d, false, 0.0);
                w.step = (long) Math.floor(w.position / STEP_PHASE);
            }
            w.airTicks = grounded ? 0 : w.airTicks + 1;
            w.wasOnGround = grounded;

            long step = (long) Math.floor(w.position / STEP_PHASE);
            if (step == w.step) continue;
            w.step = step;
            if (!onGround || w.speed < 0.08 || d < 0.01) continue;
            // 짝수 걸음 = 왼발이 앞으로 뻗음, 홀수 걸음 = 오른발
            printFoot(p, world, at, bodyYaw, dx, dz, d, (step & 1L) == 0L, LAND_FORWARD);
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean isGrounded(Player p) {
        return p.isOnGround();
    }

    /** 몸이 향한 쪽으로 발끝을 두고, 왼발/오른발 자리에 찍는다. forward만큼 움직이는 쪽으로 앞에 놓는다. */
    private void printFoot(Player p, World world, Location at, float bodyYaw, double dx, double dz, double d,
                           boolean left, double forward) {
        double yaw = Math.toRadians(bodyYaw);
        double fx = -Math.sin(yaw), fz = Math.cos(yaw);      // 몸이 향한 쪽
        double lx = Math.cos(yaw), lz = Math.sin(yaw);       // 몸의 왼쪽
        double side = left ? SIDE_OFFSET : -SIDE_OFFSET;
        double mx = d > 1e-4 ? dx / d : 0, mz = d > 1e-4 ? dz / d : 0; // 움직이는 쪽
        double px = at.getX() + lx * side + mx * forward;
        double pz = at.getZ() + lz * side + mz * forward;
        place(p, world, px, at.getY(), pz, fx, fz);
    }

    private boolean canLeavePrint(Player p, Location to) {
        if (disabledWorlds.contains(to.getWorld().getName())) return false;
        if (p.getGameMode() == GameMode.SPECTATOR) return false;
        if (p.isFlying() || p.isGliding() || p.isSwimming() || p.isInsideVehicle() || p.isRiptiding()) return false;
        Block feet = to.getBlock();
        if (feet.isLiquid() || isWaterlogged(feet.getBlockData())) return false;
        return true;
    }

    private static boolean isWaterlogged(BlockData data) {
        return data instanceof Waterlogged wl && wl.isWaterlogged();
    }

    private void place(Player p, World world, double x, double y, double z, double dirX, double dirZ) {
        Block feet = world.getBlockAt((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        Block ground = feet.getType() == Material.SNOW ? feet
                : world.getBlockAt((int) Math.floor(x), (int) Math.floor(y - 0.01), (int) Math.floor(z));
        if (ground.isPassable() && ground.getType() != Material.SNOW) return; // 발 아래가 비었음(모서리 등)
        if (ground.isLiquid()) return;

        int[] look = surfaceLook(ground.getType());
        float angle = (float) Math.atan2(-dirX, -dirZ);
        boolean canGetWet = ground.getHumidity() > 0.0;
        Footprint f = new Footprint(world.getUID(), x, y + LIFT, z, angle, look[0], look[1], p.getUniqueId(), canGetWet, 0.0);
        add(f);
        if (world.isChunkLoaded((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4)) spawn(f, world);
    }

    /** 땅 재질에 따른 발자국 색과 진하기 {rgb, alpha} */
    private static int[] surfaceLook(Material m) {
        if (m == Material.SNOW || m == Material.SNOW_BLOCK || m == Material.POWDER_SNOW)
            return new int[]{0x8E9DB0, 150};
        if (m == Material.MUD || m == Material.MUDDY_MANGROVE_ROOTS)
            return new int[]{0x241A12, 175};
        if (m == Material.SAND || m == Material.SUSPICIOUS_SAND || m == Material.SOUL_SAND)
            return new int[]{0x8A7A4F, 120};
        if (m == Material.RED_SAND)
            return new int[]{0x7A3E1A, 120};
        if (m == Material.GRAVEL || m == Material.SUSPICIOUS_GRAVEL)
            return new int[]{0x3E3A38, 110};
        if (m == Material.CLAY)
            return new int[]{0x5E6470, 130};
        if (Tag.DIRT.isTagged(m) || m == Material.FARMLAND || m == Material.DIRT_PATH || m == Material.SOUL_SOIL)
            return new int[]{0x2E2014, 145};
        if (Tag.LEAVES.isTagged(m) || Tag.WOOL_CARPETS.isTagged(m) || Tag.WOOL.isTagged(m))
            return new int[]{0x1E1A14, 80};
        // 돌·나무 등 단단한 바닥: 먼지 묻은 자국 정도로 옅게
        return new int[]{0x1A1816, 65};
    }

    private void add(Footprint f) {
        all.addLast(f);
        ArrayDeque<Footprint> mine = byPlayer.computeIfAbsent(f.owner, k -> new ArrayDeque<>());
        mine.addLast(f);
        while (mine.size() > maxPerPlayer) remove(mine.pollFirst());
        while (all.size() > maxTotal) remove(all.peekFirst());
    }

    private void remove(Footprint f) {
        if (f == null || f.removed) return;
        f.removed = true;
        if (f.entity != null && f.entity.isValid()) f.entity.remove();
        f.entity = null;
        all.remove(f);
        ArrayDeque<Footprint> mine = byPlayer.get(f.owner);
        if (mine != null) {
            mine.remove(f);
            if (mine.isEmpty()) byPlayer.remove(f.owner);
        }
    }

    private void spawn(Footprint f, World world) {
        Location loc = new Location(world, f.x, f.y, f.z, 0f, 0f);
        int a = Math.max(0, f.alpha());
        int light = lightAt(world, f);
        f.entity = world.spawn(loc, TextDisplay.class, td -> {
            td.setPersistent(false);
            plugin.tag(td, "footprint");
            td.text(Component.text(" "));
            td.setDefaultBackground(false);
            paint(td, f, a, light);
            td.setTextOpacity((byte) 0);
            td.setShadowed(false);
            td.setSeeThrough(false);
            td.setBillboard(Display.Billboard.FIXED);
            td.setViewRange(viewRange);
            td.setShadowRadius(0f);
            td.setTransformation(flatTransform(f.angle));
        });
    }

    /** 세워진 글 사각형을 눕혀 발끝이 angle 방향을 보게 하고, 가운데를 엔티티 위치에 맞춘다. */
    private static Transformation flatTransform(float angle) {
        float sx = PRINT_W / BG_W;
        float sy = PRINT_L / BG_H;
        Quaternionf rot = new Quaternionf().rotateY(angle).rotateX((float) (-Math.PI / 2));
        Vector3f center = new Vector3f(BG_CX * sx, BG_CY * sy, 0f);
        rot.transform(center);
        return new Transformation(center.negate(), rot, new Vector3f(sx, sy, 1f), new Quaternionf());
    }

    // ---------------------------------------------------------------- 시간

    void tick(long dtMillis) {
        if (all.isEmpty()) return;
        Map<UUID, World> worlds = new HashMap<>();
        for (World w : Bukkit.getWorlds()) worlds.put(w.getUID(), w);
        int spawns = 0;
        List<Footprint> gone = new ArrayList<>();
        for (Footprint f : all) {
            World world = worlds.get(f.world);
            if (world == null) continue;
            int bx = (int) Math.floor(f.x), bz = (int) Math.floor(f.z);
            boolean loaded = world.isChunkLoaded(bx >> 4, bz >> 4);
            boolean wet = f.canGetWet && world.hasStorm()
                    && (!loaded || world.getHighestBlockYAt(bx, bz, HeightMap.MOTION_BLOCKING) < (int) Math.floor(f.y));
            f.wear += (double) dtMillis / (wet ? rainFadeMillis : fadeMillis);
            int a = f.alpha();
            if (f.wear >= 1.0 || a < 4) {
                gone.add(f);
                continue;
            }
            if (!loaded) {
                f.entity = null;
                continue;
            }
            if (f.entity == null || !f.entity.isValid()) {
                if (spawns++ < MAX_SPAWNS_PER_TICK) spawn(f, world);
                continue;
            }
            int light = glowEnabled ? lightAt(world, f) : 15;
            if (Math.abs(a - f.shownAlpha) >= 2 || light != f.shownLight) paint(f.entity, f, a, light);
        }
        for (Footprint f : gone) remove(f);
    }

    int ageNear(Location at, double radius, long millis) {
        int n = 0;
        List<Footprint> gone = new ArrayList<>();
        for (Footprint f : all) {
            if (!f.world.equals(at.getWorld().getUID())) continue;
            double dx = f.x - at.getX(), dz = f.z - at.getZ();
            if (dx * dx + dz * dz > radius * radius) continue;
            f.wear += (double) millis / fadeMillis;
            n++;
            if (f.wear >= 1.0) gone.add(f);
        }
        for (Footprint f : gone) remove(f);
        return n;
    }

    // ---------------------------------------------------------------- 정리

    /** 발자국이 찍힌 블록을 부수면 그 위 발자국도 없앤다. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        Block b = e.getBlock();
        UUID w = b.getWorld().getUID();
        List<Footprint> gone = new ArrayList<>();
        for (Footprint f : all) {
            if (!f.world.equals(w)) continue;
            if ((int) Math.floor(f.x) != b.getX() || (int) Math.floor(f.z) != b.getZ()) continue;
            double rel = f.y - b.getY();
            if (rel > 0 && rel <= 1.1) gone.add(f);
        }
        for (Footprint f : gone) remove(f);
    }

    @EventHandler
    public void onTeleport(PlayerTeleportEvent e) {
        walks.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        walks.remove(e.getPlayer().getUniqueId());
    }

    int clearAll() {
        int n = all.size();
        despawnAll();
        all.clear();
        byPlayer.clear();
        return n;
    }

    void despawnAll() {
        for (Footprint f : all) {
            if (f.entity != null && f.entity.isValid()) f.entity.remove();
            f.entity = null;
        }
    }

    // ---------------------------------------------------------------- 저장

    void save() {
        try {
            plugin.getDataFolder().mkdirs();
            try (BufferedWriter out = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
                for (Footprint f : all) {
                    out.write(f.world + ";" + f.x + ";" + f.y + ";" + f.z + ";" + f.angle + ";" + f.rgb + ";"
                            + f.baseAlpha + ";" + f.owner + ";" + f.canGetWet + ";" + f.wear);
                    out.newLine();
                }
            }
        } catch (IOException ex) {
            plugin.getLogger().warning("발자국 저장 실패: " + ex.getMessage());
        }
    }

    void load() {
        if (!file.exists()) return;
        try (BufferedReader in = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                String[] s = line.split(";");
                if (s.length < 10) continue;
                try {
                    Footprint f = new Footprint(UUID.fromString(s[0]), Double.parseDouble(s[1]), Double.parseDouble(s[2]),
                            Double.parseDouble(s[3]), Float.parseFloat(s[4]), Integer.parseInt(s[5]), Integer.parseInt(s[6]),
                            UUID.fromString(s[7]), Boolean.parseBoolean(s[8]), Double.parseDouble(s[9]));
                    if (f.wear < 1.0) add(f);
                } catch (IllegalArgumentException ignored) {
                    // 망가진 줄은 건너뜀
                }
            }
        } catch (IOException ex) {
            plugin.getLogger().warning("발자국 불러오기 실패: " + ex.getMessage());
        }
        for (Iterator<Footprint> it = all.iterator(); it.hasNext(); ) {
            if (it.next().removed) it.remove();
        }
    }
}
