package kr.traces;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 죽은 자리에 시체를 남기고, 우클릭하면 사인과 물건을 보여 준다. 시간이 지나면 해골이 되어 사라진다. */
final class CorpseManager implements Listener {

    private final TracesPlugin plugin;
    private final File file;
    private final Map<UUID, Corpse> corpses = new LinkedHashMap<>();
    private boolean dirty;

    private boolean enabled;
    private long lifetime;
    private long[] stageStart = new long[5]; // 0 신선, 1 부패 시작, 2 심한 부패, 3 해골, 4 부식
    private boolean dropOnDecay;
    private int maxTotal;
    private Set<String> disabledWorlds = new HashSet<>();

    CorpseManager(TracesPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "corpses.yml");
        readConfig();
    }

    void readConfig() {
        var c = plugin.getConfig();
        enabled = c.getBoolean("corpses.enabled", true);
        lifetime = minutes(c.getDouble("corpses.lifetime-minutes", 180));
        stageStart = new long[]{
                0L,
                minutes(c.getDouble("corpses.stages.decaying", 30)),
                minutes(c.getDouble("corpses.stages.rotting", 75)),
                minutes(c.getDouble("corpses.stages.skeleton", 110)),
                minutes(c.getDouble("corpses.stages.crumbling", 150)),
        };
        for (int i = 1; i < stageStart.length; i++) {
            stageStart[i] = Math.max(stageStart[i - 1], Math.min(stageStart[i], lifetime));
        }
        dropOnDecay = c.getBoolean("corpses.drop-items-on-decay", true);
        maxTotal = Math.max(1, c.getInt("corpses.max-total", 200));
        disabledWorlds = new HashSet<>(c.getStringList("corpses.disabled-worlds"));
    }

    private static long minutes(double m) {
        return (long) (Math.max(0, m) * 60_000L);
    }

    int count() {
        return corpses.size();
    }

    int stageOf(Corpse c) {
        int s = 0;
        for (int i = 1; i < stageStart.length; i++) if (c.ageMillis >= stageStart[i]) s = i;
        return s;
    }

    // ---------------------------------------------------------------- 죽음

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent e) {
        if (!enabled) return;
        Player p = e.getPlayer();
        Location at = p.getLocation();
        World world = at.getWorld();
        if (disabledWorlds.contains(world.getName())) return;
        if (at.getY() < world.getMinHeight()) return; // 공허에 떨어짐: 시체가 남을 곳이 없음

        List<ItemStack> drops = new ArrayList<>();
        if (!e.getKeepInventory()) {
            for (ItemStack it : e.getDrops()) if (it != null && !it.isEmpty()) drops.add(it.clone());
            e.getDrops().clear();
        }

        Corpse c = new Corpse(UUID.randomUUID(), p.getUniqueId(), p.getName());
        for (ProfileProperty prop : p.getPlayerProfile().getProperties()) {
            if (prop.getName().equals("textures")) c.skin.add(prop);
        }
        c.deathMessage = e.deathMessage() != null ? e.deathMessage()
                : Component.translatable("death.attack.generic", Component.text(p.getName()));
        Player killer = p.getKiller();
        c.killerName = killer != null ? killer.getName() : null;
        c.deathEpochMillis = System.currentTimeMillis();
        c.heldSlot = p.getInventory().getHeldItemSlot();
        placeBody(c, at);
        fillInventory(c, p.getInventory(), drops);

        addCorpse(c);
        if (world.isChunkLoaded(c.chunkX(), c.chunkZ())) {
            c.spawnVisuals(plugin, world, 0);
            c.shownStage = 0;
        }
    }

    void createTestCorpse(Player p) {
        Corpse c = new Corpse(UUID.randomUUID(), p.getUniqueId(), p.getName());
        for (ProfileProperty prop : p.getPlayerProfile().getProperties()) {
            if (prop.getName().equals("textures")) c.skin.add(prop);
        }
        c.deathMessage = Component.text("시험용 시체");
        c.deathEpochMillis = System.currentTimeMillis();
        c.heldSlot = 0;
        Location at = p.getLocation().add(p.getLocation().getDirection().setY(0).normalize().multiply(2));
        at.setYaw(p.getLocation().getYaw() + 180f);
        placeBody(c, at);
        Inventory inv = c.inventory();
        inv.setItem(CorpseLayout.HOTBAR_START, new ItemStack(Material.IRON_SWORD));
        inv.setItem(CorpseLayout.HOTBAR_START + 1, new ItemStack(Material.BREAD, 12));
        inv.setItem(CorpseLayout.CHEST, new ItemStack(Material.LEATHER_CHESTPLATE));
        addCorpse(c);
        c.spawnVisuals(plugin, at.getWorld(), 0);
        c.shownStage = 0;
    }

    private void addCorpse(Corpse c) {
        corpses.put(c.id, c);
        while (corpses.size() > maxTotal) {
            Corpse oldest = corpses.values().iterator().next();
            expire(oldest);
        }
        dirty = true;
        save();
    }

    /** 바닥 높이를 찾고, 머리가 벽에 박히지 않는 방향으로 눕힌다. */
    private void placeBody(Corpse c, Location at) {
        World world = at.getWorld();
        double gy = at.getY();
        RayTraceResult hit = world.rayTraceBlocks(at.clone().add(0, 0.5, 0), new Vector(0, -1, 0), 40,
                FluidCollisionMode.NEVER, true);
        if (hit != null) gy = hit.getHitPosition().getY();

        double yaw = Math.toRadians(at.getYaw());
        double hx = -Math.sin(yaw), hz = Math.cos(yaw); // 바라보던 쪽으로 쓰러짐
        double[][] tries = {{hx, hz}, {-hz, hx}, {hz, -hx}, {-hx, -hz}};
        double[] pick = tries[0];
        for (double[] t : tries) {
            if (fits(world, at.getX(), gy, at.getZ(), t[0], t[1])) {
                pick = t;
                break;
            }
        }
        c.world = world.getUID();
        c.x = at.getX();
        c.y = gy;
        c.z = at.getZ();
        c.headX = pick[0];
        c.headZ = pick[1];
    }

    private static boolean fits(World w, double cx, double gy, double cz, double hx, double hz) {
        for (double k = -0.9; k <= 0.9; k += 0.45) {
            Block b = w.getBlockAt((int) Math.floor(cx + hx * k), (int) Math.floor(gy + 0.2), (int) Math.floor(cz + hz * k));
            if (!b.isPassable()) return false;
        }
        return true;
    }

    /** 죽을 때 떨어질 물건들을 원래 칸 자리에 맞춰 시체 창에 넣는다. */
    private void fillInventory(Corpse c, PlayerInventory pinv, List<ItemStack> drops) {
        Inventory inv = c.inventory();
        ItemStack[] storage = pinv.getStorageContents();
        for (int i = 0; i < storage.length && i < 36; i++) {
            int slot = i < 9 ? CorpseLayout.HOTBAR_START + i : CorpseLayout.MAIN_START + (i - 9);
            take(drops, storage[i], inv, slot);
        }
        take(drops, pinv.getHelmet(), inv, CorpseLayout.HELMET);
        take(drops, pinv.getChestplate(), inv, CorpseLayout.CHEST);
        take(drops, pinv.getLeggings(), inv, CorpseLayout.LEGS);
        take(drops, pinv.getBoots(), inv, CorpseLayout.BOOTS);
        take(drops, pinv.getItemInOffHand(), inv, CorpseLayout.OFFHAND);
        // 칸을 못 찾은 나머지(다른 플러그인이 더한 물건 등)
        int slot = CorpseLayout.EXTRA_START;
        for (ItemStack rest : drops) {
            while (slot < CorpseLayout.SIZE && (inv.getItem(slot) != null || CorpseLayout.isLocked(slot))) slot++;
            if (slot >= CorpseLayout.SIZE) {
                int free = firstFree(inv);
                if (free < 0) {
                    World w = Bukkit.getWorld(c.world);
                    if (w != null) w.dropItemNaturally(new Location(w, c.x, c.y + 0.3, c.z), rest);
                    continue;
                }
                inv.setItem(free, rest);
            } else {
                inv.setItem(slot++, rest);
            }
        }
    }

    private static int firstFree(Inventory inv) {
        for (int i = 0; i < CorpseLayout.SIZE; i++) {
            if (!CorpseLayout.isLocked(i) && (inv.getItem(i) == null || inv.getItem(i).isEmpty())) return i;
        }
        return -1;
    }

    private static void take(List<ItemStack> drops, ItemStack want, Inventory inv, int slot) {
        if (want == null || want.isEmpty()) return;
        for (int i = 0; i < drops.size(); i++) {
            ItemStack d = drops.get(i);
            if (d.getAmount() == want.getAmount() && d.isSimilar(want)) {
                inv.setItem(slot, drops.remove(i));
                return;
            }
        }
    }

    // ---------------------------------------------------------------- 열기

    @EventHandler(ignoreCancelled = true)
    public void onInteract(PlayerInteractEntityEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) {
            if (corpseOf(e.getRightClicked()) != null) e.setCancelled(true);
            return;
        }
        Corpse c = corpseOf(e.getRightClicked());
        if (c == null) return;
        e.setCancelled(true);
        Player p = e.getPlayer();
        if (!p.hasPermission("traces.loot")) {
            p.sendMessage(TracesPlugin.msg("시체를 뒤질 권한이 없습니다."));
            return;
        }
        refreshInfo(c);
        p.openInventory(c.inventory());
        World w = p.getWorld();
        Location body = new Location(w, c.x, c.y + 0.2, c.z);
        w.playSound(body, Sound.ITEM_ARMOR_EQUIP_LEATHER, 0.7f, 0.7f);
        if (stageOf(c) >= 3) w.playSound(body, Sound.ENTITY_SKELETON_STEP, 0.5f, 0.8f);
    }

    private Corpse corpseOf(Entity e) {
        String id = e.getPersistentDataContainer().get(plugin.corpseKey, PersistentDataType.STRING);
        if (id == null) return null;
        try {
            return corpses.get(UUID.fromString(id));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /** 맨 왼쪽 위 칸: 누구의 시체인지, 사인, 죽은 때, 지금 상태 */
    private void refreshInfo(Corpse c) {
        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) head.getItemMeta();
        PlayerProfile profile = Bukkit.createProfile(c.owner, c.ownerName);
        profile.setProperties(c.skin);
        meta.setPlayerProfile(profile);
        meta.itemName(Component.text(c.ownerName + "의 시체", NamedTextColor.GOLD));
        List<Component> lore = new ArrayList<>();
        lore.add(line("사인: ", NamedTextColor.GRAY).append(c.deathMessage.colorIfAbsent(NamedTextColor.RED)));
        if (c.killerName != null) lore.add(line("죽인 사람: ", NamedTextColor.GRAY).append(Component.text(c.killerName, NamedTextColor.RED)));
        lore.add(line("죽은 때: ", NamedTextColor.GRAY)
                .append(Component.text(new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date(c.deathEpochMillis)), NamedTextColor.WHITE)));
        long mins = c.ageMillis / 60_000L;
        lore.add(line("지난 시간: ", NamedTextColor.GRAY).append(Component.text(mins >= 60 ? (mins / 60) + "시간 " + (mins % 60) + "분" : mins + "분", NamedTextColor.WHITE)));
        lore.add(line("상태: ", NamedTextColor.GRAY).append(Component.text(STAGE_NAMES[stageOf(c)], NamedTextColor.YELLOW)));
        long left = Math.max(0, lifetime - c.ageMillis) / 60_000L;
        lore.add(line("사라지기까지: ", NamedTextColor.GRAY).append(Component.text("약 " + left + "분", NamedTextColor.WHITE)));
        meta.lore(lore);
        head.setItemMeta(meta);
        c.inventory().setItem(CorpseLayout.INFO, head);
    }

    private static final String[] STAGE_NAMES = {"신선함", "부패가 시작됨", "심하게 부패함", "해골", "부식되어 바스러지는 중"};

    private static Component line(String label, NamedTextColor color) {
        return Component.text(label, color).decoration(TextDecoration.ITALIC, false);
    }

    // ---------------------------------------------------------------- 창 안에서

    @EventHandler(ignoreCancelled = true)
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof CorpseHolder holder)) return;
        Inventory top = e.getView().getTopInventory();
        boolean inTop = e.getClickedInventory() == top;
        switch (e.getAction()) {
            case PICKUP_ALL, PICKUP_HALF, PICKUP_ONE, PICKUP_SOME, DROP_ALL_SLOT, DROP_ONE_SLOT -> {
                if (inTop && CorpseLayout.isLocked(e.getSlot())) e.setCancelled(true);
            }
            case MOVE_TO_OTHER_INVENTORY -> {
                // 시체 → 내 가방만 허락(시체에 물건을 넣지는 못함)
                if (!inTop || CorpseLayout.isLocked(e.getSlot())) e.setCancelled(true);
            }
            case HOTBAR_SWAP -> {
                if (!inTop) return;
                if (CorpseLayout.isLocked(e.getSlot())) {
                    e.setCancelled(true);
                    return;
                }
                ItemStack mine = e.getHotbarButton() >= 0
                        ? e.getWhoClicked().getInventory().getItem(e.getHotbarButton())
                        : e.getWhoClicked().getInventory().getItemInOffHand();
                if (mine != null && !mine.isEmpty()) e.setCancelled(true);
            }
            case NOTHING, CLONE_STACK -> {
                if (inTop && CorpseLayout.isLocked(e.getSlot())) e.setCancelled(true);
            }
            default -> {
                // 놓기·바꾸기·모으기 등은 시체 쪽에 물건이 들어갈 수 있으므로 막는다
                if (inTop || e.getAction().name().startsWith("COLLECT")) e.setCancelled(true);
            }
        }
        if (!e.isCancelled()) changed(holder.corpse);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrag(InventoryDragEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof CorpseHolder)) return;
        int topSize = e.getView().getTopInventory().getSize();
        for (int raw : e.getRawSlots()) {
            if (raw < topSize) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (e.getInventory().getHolder() instanceof CorpseHolder holder) changed(holder.corpse);
    }

    private void changed(Corpse c) {
        dirty = true;
        // 갑옷·손에 든 것을 가져가면 시체 겉모습도 바뀐다(다음 틱에 반영)
        Bukkit.getScheduler().runTask(plugin.host(), () -> {
            if (corpses.containsKey(c.id)) c.applyEquipment(stageOf(c));
        });
    }

    // ---------------------------------------------------------------- 보호

    @EventHandler(ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (plugin.isOurs(e.getEntity())) e.setCancelled(true);
    }

    /** /kill 같은 것으로 마네킹이 죽어도 겉모습용 장비가 떨어져 물건이 복사되지 않게 */
    @EventHandler
    public void onEntityDeath(EntityDeathEvent e) {
        if (plugin.isOurs(e.getEntity())) {
            e.getDrops().clear();
            e.setDroppedExp(0);
        }
    }

    /** 혹시 저장된 채로 다시 불러와진 우리 엔티티는 지운다(우리가 다시 만든다). */
    @EventHandler
    public void onEntitiesLoad(EntitiesLoadEvent e) {
        for (Entity en : e.getEntities()) {
            if (plugin.isOurs(en) && en.isPersistent()) en.remove();
        }
    }

    // ---------------------------------------------------------------- 시간

    void tick(long dtMillis) {
        if (corpses.isEmpty()) return;
        List<Corpse> gone = new ArrayList<>();
        for (Corpse c : corpses.values()) {
            c.ageMillis += dtMillis;
            if (c.ageMillis >= lifetime) {
                gone.add(c);
                continue;
            }
            World world = Bukkit.getWorld(c.world);
            if (world == null) continue;
            if (!world.isChunkLoaded(c.chunkX(), c.chunkZ())) {
                c.forgetVisuals();
                continue;
            }
            int stage = stageOf(c);
            if (!c.visualsValid() || c.shownStage != stage) {
                c.despawnVisuals();
                c.spawnVisuals(plugin, world, stage);
                if (c.shownStage >= 0 && c.shownStage < stage) stageEffect(world, c, stage);
                c.shownStage = stage;
            }
            if (stage == 4) crumble(world, c);
            ambient(world, c, stage);
        }
        for (Corpse c : gone) expire(c);
        if (!gone.isEmpty()) save();
    }

    int ageNear(Location at, double radius, long millis) {
        int n = 0;
        for (Corpse c : corpses.values()) {
            if (!c.world.equals(at.getWorld().getUID())) continue;
            double dx = c.x - at.getX(), dz = c.z - at.getZ();
            if (dx * dx + dz * dz > radius * radius) continue;
            c.ageMillis += millis;
            n++;
        }
        dirty = true;
        return n;
    }

    /** 단계가 바뀌는 순간의 작은 연출 */
    private void stageEffect(World w, Corpse c, int stage) {
        Location mid = new Location(w, c.x, c.y + 0.2, c.z);
        if (stage == 3) {
            w.spawnParticle(Particle.BLOCK, mid, 30, 0.45, 0.1, 0.45, 0, Material.MUD.createBlockData());
            w.playSound(mid, Sound.ENTITY_SKELETON_STEP, 0.6f, 0.6f);
        } else if (stage == 2) {
            w.spawnParticle(Particle.BLOCK, mid, 15, 0.4, 0.1, 0.4, 0, Material.MUD.createBlockData());
        }
    }

    /** 부식 단계: 뼈가 하나씩 바스러져 사라진다. 해골은 맨 마지막. */
    private void crumble(World w, Corpse c) {
        double span = Math.max(1, lifetime - stageStart[4]);
        double t = (c.ageMillis - stageStart[4]) / span; // 0..1
        int total = SkeletonShape.BONES.length;
        int shouldBeGone = Math.min(total - 1, (int) Math.floor(t * total)); // 마지막 해골은 끝날 때 사라짐
        while (c.bonesGone < shouldBeGone) {
            Entity bone = c.removeNextBone();
            c.bonesGone++;
            if (bone != null) {
                Location l = bone.getLocation().add(0, 0.05, 0);
                w.spawnParticle(Particle.BLOCK, l, 12, 0.12, 0.04, 0.12, 0, Material.BONE_BLOCK.createBlockData());
                w.spawnParticle(Particle.ASH, l, 8, 0.15, 0.05, 0.15, 0);
                w.playSound(l, Sound.BLOCK_BONE_BLOCK_BREAK, 0.35f, 1.3f);
            }
        }
    }

    /** 부패 단계의 파리 떼, 부식 단계의 재 */
    private void ambient(World w, Corpse c, int stage) {
        Location mid = new Location(w, c.x, c.y + 0.35, c.z);
        if (stage == 1 || stage == 2) {
            int n = stage == 1 ? 3 : 6;
            w.spawnParticle(Particle.DUST, mid, n, 0.45, 0.25, 0.45, 0,
                    new Particle.DustOptions(org.bukkit.Color.fromRGB(0x14, 0x14, 0x10), 0.45f));
            if (stage == 2 && Math.random() < 0.25) {
                w.spawnParticle(Particle.BLOCK, mid.clone().subtract(0, 0.25, 0), 2, 0.35, 0.02, 0.35, 0,
                        Material.MUD.createBlockData());
            }
        } else if (stage == 4 && Math.random() < 0.4) {
            w.spawnParticle(Particle.ASH, mid, 3, 0.4, 0.1, 0.4, 0);
        }
    }

    private void expire(Corpse c) {
        corpses.remove(c.id);
        dirty = true;
        Inventory inv = c.inventoryIfMade();
        if (inv != null) {
            for (HumanEntity viewer : new ArrayList<>(inv.getViewers())) viewer.closeInventory();
        }
        World w = Bukkit.getWorld(c.world);
        if (w != null) {
            Location at = new Location(w, c.x, c.y + 0.25, c.z);
            w.getChunkAt(c.chunkX(), c.chunkZ()); // 불러와야 물건을 떨어뜨릴 수 있음
            if (dropOnDecay && inv != null) {
                for (int i = 0; i < CorpseLayout.SIZE; i++) {
                    if (CorpseLayout.isLocked(i)) continue;
                    ItemStack it = inv.getItem(i);
                    if (it != null && !it.isEmpty()) w.dropItemNaturally(at, it);
                }
            }
            if (c.visualsValid()) {
                w.spawnParticle(Particle.ASH, at, 20, 0.4, 0.1, 0.4, 0);
                w.spawnParticle(Particle.BLOCK, at, 10, 0.2, 0.05, 0.2, 0, Material.BONE_BLOCK.createBlockData());
                w.playSound(at, Sound.BLOCK_BONE_BLOCK_BREAK, 0.4f, 0.9f);
            }
        }
        c.despawnVisuals();
    }

    void closeAllViews() {
        for (Corpse c : corpses.values()) {
            Inventory inv = c.inventoryIfMade();
            if (inv != null) for (HumanEntity v : new ArrayList<>(inv.getViewers())) v.closeInventory();
        }
    }

    void despawnAll() {
        for (Corpse c : corpses.values()) c.despawnVisuals();
    }

    // ---------------------------------------------------------------- 저장

    void saveIfDirty() {
        if (dirty) save();
    }

    void save() {
        YamlConfiguration y = new YamlConfiguration();
        for (Corpse c : corpses.values()) {
            ConfigurationSection s = y.createSection(c.id.toString());
            s.set("owner", c.owner.toString());
            s.set("name", c.ownerName);
            List<String> skin = new ArrayList<>();
            for (ProfileProperty p : c.skin) skin.add(p.getValue() + "|" + (p.getSignature() == null ? "" : p.getSignature()));
            s.set("skin", skin);
            s.set("world", c.world.toString());
            s.set("x", c.x);
            s.set("y", c.y);
            s.set("z", c.z);
            s.set("headX", c.headX);
            s.set("headZ", c.headZ);
            s.set("age", c.ageMillis);
            s.set("deathTime", c.deathEpochMillis);
            s.set("deathMessage", GsonComponentSerializer.gson().serialize(c.deathMessage));
            s.set("killer", c.killerName);
            s.set("heldSlot", c.heldSlot);
            Inventory inv = c.inventory();
            Map<String, String> items = new HashMap<>();
            for (int i = 0; i < CorpseLayout.SIZE; i++) {
                if (CorpseLayout.isLocked(i)) continue;
                ItemStack it = inv.getItem(i);
                if (it != null && !it.isEmpty()) items.put(String.valueOf(i), Base64.getEncoder().encodeToString(it.serializeAsBytes()));
            }
            s.set("items", items);
        }
        try {
            plugin.getDataFolder().mkdirs();
            File tmp = new File(plugin.getDataFolder(), "corpses.yml.tmp");
            y.save(tmp);
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            dirty = false;
        } catch (IOException ex) {
            plugin.getLogger().severe("시체 저장 실패(물건이 들어 있음!): " + ex.getMessage());
        }
    }

    void load() {
        if (!file.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        for (String key : y.getKeys(false)) {
            ConfigurationSection s = y.getConfigurationSection(key);
            if (s == null) continue;
            try {
                Corpse c = new Corpse(UUID.fromString(key), UUID.fromString(s.getString("owner")), s.getString("name", "?"));
                for (String sk : s.getStringList("skin")) {
                    int bar = sk.indexOf('|');
                    String value = bar < 0 ? sk : sk.substring(0, bar);
                    String sig = bar < 0 || bar == sk.length() - 1 ? null : sk.substring(bar + 1);
                    c.skin.add(new ProfileProperty("textures", value, sig));
                }
                c.world = UUID.fromString(s.getString("world"));
                c.x = s.getDouble("x");
                c.y = s.getDouble("y");
                c.z = s.getDouble("z");
                c.headX = s.getDouble("headX", 1);
                c.headZ = s.getDouble("headZ", 0);
                c.ageMillis = s.getLong("age");
                c.deathEpochMillis = s.getLong("deathTime");
                String dm = s.getString("deathMessage");
                c.deathMessage = dm == null ? Component.text("?") : GsonComponentSerializer.gson().deserialize(dm);
                c.killerName = s.getString("killer");
                c.heldSlot = s.getInt("heldSlot");
                ConfigurationSection items = s.getConfigurationSection("items");
                if (items != null) {
                    Inventory inv = c.inventory();
                    for (String slot : items.getKeys(false)) {
                        String b64 = items.getString(slot);
                        if (b64 == null) continue;
                        inv.setItem(Integer.parseInt(slot), ItemStack.deserializeBytes(Base64.getDecoder().decode(b64)));
                    }
                }
                corpses.put(c.id, c);
            } catch (RuntimeException ex) {
                plugin.getLogger().severe("시체 " + key + " 불러오기 실패: " + ex.getMessage()
                        + " — corpses.yml은 지우지 않았으니 확인해 주세요.");
            }
        }
    }

    /** 시체 창(54칸)의 칸 배치 */
    static final class CorpseLayout {
        static final int SIZE = 54;
        static final int INFO = 0;
        static final int HELMET = 2, CHEST = 3, LEGS = 4, BOOTS = 5;
        static final int OFFHAND = 7;
        static final int MAIN_START = 9;      // 가방 27칸: 9..35
        static final int HOTBAR_START = 36;   // 손 9칸: 36..44
        static final int EXTRA_START = 45;    // 그 밖: 45..53
        static final int[] FILLERS = {1, 6, 8};

        static boolean isLocked(int slot) {
            return slot == INFO || slot == 1 || slot == 6 || slot == 8;
        }
    }
}
