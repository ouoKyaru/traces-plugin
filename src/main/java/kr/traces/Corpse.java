package kr.traces;

import com.destroystokyo.paper.SkinParts;
import com.destroystokyo.paper.profile.ProfileProperty;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 시체 하나: 데이터(저장됨)와 지금 보이는 엔티티(저장 안 됨, 청크가 열리면 다시 만듦). */
final class Corpse {

    private static final double BODY_HALF = 0.9;     // 마네킹 몸 길이의 절반
    private static final double BODY_LIFT = 0.16;    // 누운 몸 두께의 절반(땅에 반쯤 묻히지 않게)

    final UUID id;
    final UUID owner;
    final String ownerName;
    final List<ProfileProperty> skin = new ArrayList<>();
    UUID world;
    double x, y, z;            // 몸 가운데, 바닥 높이
    double headX = 1, headZ;   // 발 → 머리 방향(수평 단위 벡터)
    long ageMillis;
    long deathEpochMillis;
    Component deathMessage = Component.empty();
    String killerName;
    int heldSlot;

    int shownStage = -1;
    int bonesGone;

    private Inventory inventory;
    private Mannequin body;
    private final List<Entity> live = new ArrayList<>();
    private final ItemDisplay[] bones = new ItemDisplay[SkeletonShape.BONES.length];

    Corpse(UUID id, UUID owner, String ownerName) {
        this.id = id;
        this.owner = owner;
        this.ownerName = ownerName;
    }

    int chunkX() {
        return (int) Math.floor(x) >> 4;
    }

    int chunkZ() {
        return (int) Math.floor(z) >> 4;
    }

    // ---------------------------------------------------------------- 창

    Inventory inventory() {
        if (inventory == null) {
            inventory = Bukkit.createInventory(new CorpseHolder(this), CorpseManager.CorpseLayout.SIZE,
                    Component.text(ownerName + "의 시체"));
            ItemStack filler = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
            ItemMeta meta = filler.getItemMeta();
            meta.setHideTooltip(true);
            filler.setItemMeta(meta);
            for (int slot : CorpseManager.CorpseLayout.FILLERS) inventory.setItem(slot, filler.clone());
        }
        return inventory;
    }

    Inventory inventoryIfMade() {
        return inventory;
    }

    // ---------------------------------------------------------------- 보이는 것

    boolean visualsValid() {
        if (live.isEmpty()) return false;
        for (Entity e : live) if (!e.isValid()) return false;
        return true;
    }

    /** 청크가 닫혀 엔티티가 함께 사라졌을 때 */
    void forgetVisuals() {
        if (live.isEmpty() && body == null) return;
        despawnVisuals();
        shownStage = -1;
    }

    void despawnVisuals() {
        for (Entity e : live) if (e.isValid()) e.remove();
        live.clear();
        body = null;
        java.util.Arrays.fill(bones, null);
    }

    void spawnVisuals(TracesPlugin plugin, World w, int stage) {
        double sideX = headZ, sideZ = -headX; // 오른쪽

        // 우클릭을 받는 보이지 않는 상자(몸 전체를 덮음)
        Interaction hit = w.spawn(new Location(w, x, y, z), Interaction.class, it -> {
            prepare(plugin, it);
            it.setInteractionWidth(1.3f);
            it.setInteractionHeight(0.45f);
            it.setResponsive(true);
        });
        live.add(hit);

        if (stage <= 2) {
            // 누운 마네킹: 엔티티 위치는 발끝, 머리는 headX/headZ 쪽으로 1.8블록
            float bodyYaw = (float) Math.toDegrees(Math.atan2(headZ, -headX));
            Location feet = new Location(w, x - headX * BODY_HALF, y + BODY_LIFT, z - headZ * BODY_HALF, bodyYaw, 0f);
            body = w.spawn(feet, Mannequin.class, m -> {
                prepare(plugin, m);
                ResolvableProfile.Builder profile = ResolvableProfile.resolvableProfile().uuid(owner).name(ownerName);
                if (!skin.isEmpty()) profile.addProperties(skin);
                m.setProfile(profile.build());
                m.setDescription(null);
                m.setCustomNameVisible(false);
                m.setImmovable(true);
                m.setGravity(false);
                m.setInvulnerable(true);
                m.setSilent(true);
                m.setCollidable(false);
                m.setPose(Mannequin.validPoses().contains(Pose.SLEEPING) ? Pose.SLEEPING : Pose.SWIMMING, true);
                m.setRotation(bodyYaw, 0f);
                m.setBodyYaw(bodyYaw);
                if (stage >= 2) {
                    // 심한 부패: 옷·머리카락 같은 바깥 겹이 떨어져 나감
                    SkinParts.Mutable parts = m.getSkinParts();
                    parts.setHatsEnabled(false);
                    parts.setJacketEnabled(false);
                    parts.setLeftSleeveEnabled(false);
                    parts.setRightSleeveEnabled(false);
                    parts.setLeftPantsEnabled(false);
                    parts.setRightPantsEnabled(false);
                    parts.setCapeEnabled(false);
                    m.setSkinParts(parts);
                }
            });
            live.add(body);
            applyEquipment(stage);
            return;
        }

        // 해골: 뼈 아이템을 눕혀 사람 모양으로 놓는다
        for (int i = 0; i < SkeletonShape.BONES.length; i++) {
            if (i < bonesGone) continue;
            SkeletonShape.Bone b = SkeletonShape.BONES[i];
            double bx = x + headX * b.along() + sideX * b.side();
            double bz = z + headZ * b.along() + sideZ * b.side();
            final boolean skull = b.skull();
            final double ax = b.acrossBody() ? sideX : headX;
            final double az = b.acrossBody() ? sideZ : headZ;
            ItemDisplay d = w.spawn(new Location(w, bx, y, bz, 0f, 0f), ItemDisplay.class, it -> {
                prepare(plugin, it);
                it.setItemStack(new ItemStack(skull ? Material.SKELETON_SKULL : Material.BONE));
                it.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
                it.setViewRange(0.8f);
                it.setShadowRadius(skull ? 0.25f : 0f);
                it.setShadowStrength(0.6f);
                it.setTransformation(skull ? skullTransform(b.scale(), headX, headZ) : boneTransform(b.scale(), ax, az));
            });
            bones[i] = d;
            live.add(d);
        }
    }

    private void prepare(TracesPlugin plugin, Entity e) {
        e.setPersistent(false);
        plugin.tag(e, "corpse");
        e.getPersistentDataContainer().set(plugin.corpseKey, PersistentDataType.STRING, id.toString());
    }

    /** 뼈 그림(대각선)을 눕혀 축이 (ax, az)를 따라가게 한다. */
    private static Transformation boneTransform(float scale, double ax, double az) {
        float beta = (float) Math.atan2(-az, ax);
        Quaternionf q = new Quaternionf().rotateY(beta).rotateX((float) (-Math.PI / 2)).rotateZ((float) (Math.PI / 4));
        return new Transformation(new Vector3f(0f, 0.03f, 0f), q, new Vector3f(scale, scale, scale), new Quaternionf());
    }

    /** 해골을 얼굴이 하늘을 보게 눕히고 정수리는 몸 바깥(머리 쪽)을 향하게, 바닥에 붙여 놓는다. */
    private static Transformation skullTransform(float scale, double hx, double hz) {
        float beta = (float) Math.atan2(-hx, -hz);
        Quaternionf q = new Quaternionf().rotateY(beta).rotateX((float) (-Math.PI / 2));
        Vector3f c0 = new Vector3f(0f, -0.25f * scale, 0f); // 아이템 해골은 원점 아래 반 칸 상자
        q.transform(c0);
        Vector3f t = new Vector3f(-c0.x, -c0.y + 0.25f * scale, -c0.z);
        return new Transformation(t, q, new Vector3f(scale, scale, scale), new Quaternionf());
    }

    /** 시체 창의 갑옷·손 칸을 마네킹 겉모습에 맞춘다. 심한 부패부터는 맨머리가 해골로 보인다. */
    void applyEquipment(int stage) {
        if (body == null || !body.isValid()) return;
        Inventory inv = inventory();
        EntityEquipment eq = body.getEquipment();
        ItemStack helmet = copy(inv.getItem(CorpseManager.CorpseLayout.HELMET));
        if (stage >= 2 && helmet.isEmpty()) helmet = new ItemStack(Material.SKELETON_SKULL);
        eq.setHelmet(helmet);
        eq.setChestplate(copy(inv.getItem(CorpseManager.CorpseLayout.CHEST)));
        eq.setLeggings(copy(inv.getItem(CorpseManager.CorpseLayout.LEGS)));
        eq.setBoots(copy(inv.getItem(CorpseManager.CorpseLayout.BOOTS)));
        eq.setItemInMainHand(copy(inv.getItem(CorpseManager.CorpseLayout.HOTBAR_START + Math.max(0, Math.min(8, heldSlot)))));
        eq.setItemInOffHand(copy(inv.getItem(CorpseManager.CorpseLayout.OFFHAND)));
    }

    private static ItemStack copy(ItemStack it) {
        return it == null || it.isEmpty() ? ItemStack.empty() : it.clone();
    }

    /** 부식 단계에서 다음 뼈를 없앤다(없어진 엔티티를 돌려줌 — 위치로 연출하려고). */
    Entity removeNextBone() {
        if (bonesGone >= bones.length) return null;
        ItemDisplay d = bones[bonesGone];
        bones[bonesGone] = null;
        if (d != null) {
            live.remove(d);
            if (d.isValid()) d.remove();
        }
        return d;
    }
}
