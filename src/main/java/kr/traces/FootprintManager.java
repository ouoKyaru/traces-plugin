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
import org.bukkit.event.player.PlayerMoveEvent;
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
    private static final float SIDE_OFFSET = 0.13f; // 몸 가운데에서 왼발/오른발까지
    private static final float LIFT = 0.012f;     // 땅에 붙지 않게 살짝 띄움(깜빡임 방지)
    private static final int MAX_SPAWNS_PER_TICK = 300;

    private final TracesPlugin plugin;
    private final File file;

    private boolean enabled;
    private double stride;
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
        stride = Math.max(0.3, c.getDouble("footprints.stride", 0.85));
        fadeMillis = (long) (Math.max(0.1, c.getDouble("footprints.fade-minutes", 30)) * 60_000L);
        rainFadeMillis = (long) (Math.max(0.1, c.getDouble("footprints.rain-fade-minutes", 5)) * 60_000L);
        maxPerPlayer = Math.max(10, c.getInt("footprints.max-per-player", 500));
        maxTotal = Math.max(10, c.getInt("footprints.max-total", 5000));
        viewRange = (float) Math.max(0.1, c.getDouble("footprints.view-range", 0.6));
        disabledWorlds = new HashSet<>(c.getStringList("footprints.disabled-worlds"));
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
        boolean removed;

        Footprint(UUID world, double x, double y, double z, float angle, int rgb, int baseAlpha, UUID owner, boolean canGetWet, double wear) {
            this.world = world; this.x = x; this.y = y; this.z = z; this.angle = angle;
            this.rgb = rgb; this.baseAlpha = baseAlpha; this.owner = owner; this.canGetWet = canGetWet; this.wear = wear;
        }

        int alpha() {
            return (int) Math.round(baseAlpha * (1.0 - wear));
        }
    }

    /** 걷는 사람마다 지난 위치와 걸은 거리 */
    private static final class Walk {
        double lastX, lastZ;
        double distance;
        boolean left;
        UUID world;
    }

    int count() {
        return all.size();
    }

    // ---------------------------------------------------------------- 걷기

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (!enabled || !e.hasChangedPosition()) return;
        Player p = e.getPlayer();
        Location to = e.getTo();
        World world = to.getWorld();
        Walk w = walks.computeIfAbsent(p.getUniqueId(), k -> new Walk());
        if (w.world == null || !w.world.equals(world.getUID())) {
            w.world = world.getUID();
            w.lastX = to.getX();
            w.lastZ = to.getZ();
            w.distance = 0;
            return;
        }
        double dx = to.getX() - w.lastX;
        double dz = to.getZ() - w.lastZ;
        double d = Math.sqrt(dx * dx + dz * dz);
        if (d < 0.05) return;
        w.lastX = to.getX();
        w.lastZ = to.getZ();
        if (d > 2.0 || !canLeavePrint(p, to)) { // 순간이동·비행·수영 등
            w.distance = Math.min(w.distance, stride * 0.5);
            return;
        }
        w.distance += d;
        if (w.distance < stride) return;
        w.distance -= stride;
        if (w.distance > stride) w.distance = 0;
        w.left = !w.left;

        double nx = dx / d, nz = dz / d;
        double side = w.left ? SIDE_OFFSET : -SIDE_OFFSET;
        double px = to.getX() + nz * side;
        double pz = to.getZ() - nx * side;
        place(p, world, px, to.getY(), pz, nx, nz);
    }

    @SuppressWarnings("deprecation")
    private boolean canLeavePrint(Player p, Location to) {
        if (disabledWorlds.contains(to.getWorld().getName())) return false;
        if (p.getGameMode() == GameMode.SPECTATOR) return false;
        if (!p.isOnGround() || p.isFlying() || p.isGliding() || p.isSwimming() || p.isInsideVehicle() || p.isRiptiding()) return false;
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
        f.entity = world.spawn(loc, TextDisplay.class, td -> {
            td.setPersistent(false);
            plugin.tag(td, "footprint");
            td.text(Component.text(" "));
            td.setDefaultBackground(false);
            td.setBackgroundColor(Color.fromARGB(a, (f.rgb >> 16) & 0xFF, (f.rgb >> 8) & 0xFF, f.rgb & 0xFF));
            td.setTextOpacity((byte) 0);
            td.setShadowed(false);
            td.setSeeThrough(false);
            td.setBillboard(Display.Billboard.FIXED);
            td.setViewRange(viewRange);
            td.setShadowRadius(0f);
            td.setTransformation(flatTransform(f.angle));
        });
        f.shownAlpha = a;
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
            if (Math.abs(a - f.shownAlpha) >= 2) {
                f.entity.setBackgroundColor(Color.fromARGB(a, (f.rgb >> 16) & 0xFF, (f.rgb >> 8) & 0xFF, f.rgb & 0xFF));
                f.shownAlpha = a;
            }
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
