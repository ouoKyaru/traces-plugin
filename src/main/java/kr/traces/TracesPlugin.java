package kr.traces;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;

/** 발자국과 시체를 남기는 플러그인. 시간은 서버가 켜져 있는 동안만 흐른다. */
public final class TracesPlugin extends JavaPlugin {

    /** 이 플러그인이 만든 엔티티 표시(값 = footprint / corpse) */
    public NamespacedKey kindKey;
    /** 시체 엔티티가 어느 시체인지(시체 id) */
    public NamespacedKey corpseKey;

    private FootprintManager footprints;
    private CorpseManager corpses;
    private Updater updater;
    private long lastTickNanos;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        // 예전 버전의 config.yml에 없는 새 항목(update 등)을 채워 넣는다(기존 값은 그대로)
        getConfig().options().copyDefaults(true);
        saveConfig();
        kindKey = new NamespacedKey(this, "kind");
        corpseKey = new NamespacedKey(this, "corpse");

        removeStrayEntities();

        footprints = new FootprintManager(this);
        corpses = new CorpseManager(this);
        footprints.load();
        corpses.load();

        getServer().getPluginManager().registerEvents(footprints, this);
        getServer().getPluginManager().registerEvents(corpses, this);

        updater = new Updater(this, getFile());
        getServer().getPluginManager().registerEvents(updater, this);
        updater.start();

        lastTickNanos = System.nanoTime();
        // 1초마다: 나이 먹이기, 흐려지기, 보이는 엔티티 맞추기
        getServer().getScheduler().runTaskTimer(this, () -> {
            long now = System.nanoTime();
            long dtMillis = Math.min(5000L, (now - lastTickNanos) / 1_000_000L);
            lastTickNanos = now;
            footprints.tick(dtMillis);
            corpses.tick(dtMillis);
        }, 20L, 20L);
        // 1분마다 시체 저장(물건이 들어 있으므로)
        getServer().getScheduler().runTaskTimer(this, () -> corpses.saveIfDirty(), 1200L, 1200L);
    }

    @Override
    public void onDisable() {
        if (updater != null) updater.stop();
        if (corpses != null) {
            corpses.closeAllViews();
            corpses.save();
            corpses.despawnAll();
        }
        if (footprints != null) {
            footprints.save();
            footprints.despawnAll();
        }
    }

    /** 리로드나 갑작스런 종료로 남은 우리 엔티티를 지운다(데이터는 파일에 있으므로 다시 만들어진다). */
    void removeStrayEntities() {
        for (World world : Bukkit.getWorlds()) {
            for (Entity e : world.getEntities()) {
                if (e.getPersistentDataContainer().has(kindKey, PersistentDataType.STRING)) e.remove();
            }
        }
    }

    public boolean isOurs(Entity e) {
        return e.getPersistentDataContainer().has(kindKey, PersistentDataType.STRING);
    }

    public void tag(Entity e, String kind) {
        e.getPersistentDataContainer().set(kindKey, PersistentDataType.STRING, kind);
    }

    public static Component msg(String text) {
        return Component.text("[흔적] ", NamedTextColor.GOLD).append(Component.text(text, NamedTextColor.GRAY));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "정보" : args[0];
        switch (sub) {
            case "정보", "info" -> {
                sender.sendMessage(msg("발자국 " + footprints.count() + "개, 시체 " + corpses.count() + "구"));
                sender.sendMessage(msg("/" + label + " 시험시체 — 내 자리에 시험용 시체를 만든다"));
                sender.sendMessage(msg("/" + label + " 시간 <분> — 주변 32블록의 시체와 발자국 시간을 빨리 감는다"));
                sender.sendMessage(msg("/" + label + " 업데이트 — 새 버전을 바로 확인해 받는다"));
                sender.sendMessage(msg("/" + label + " 발자국지우기 · 다시읽기 (버전 " + getPluginMeta().getVersion() + ")"));
            }
            case "시험시체", "testcorpse" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage(msg("게임 안에서만 쓸 수 있습니다."));
                    return true;
                }
                corpses.createTestCorpse(p);
                sender.sendMessage(msg("시험용 시체를 만들었습니다. 우클릭해서 열어 보세요."));
            }
            case "시간", "age" -> {
                if (!(sender instanceof Player p) || args.length < 2) {
                    sender.sendMessage(msg("사용법: /" + label + " 시간 <분> (게임 안에서)"));
                    return true;
                }
                double minutes;
                try {
                    minutes = Double.parseDouble(args[1]);
                } catch (NumberFormatException ex) {
                    sender.sendMessage(msg("분은 숫자로 적어 주세요."));
                    return true;
                }
                if (minutes <= 0 || minutes > 600) {
                    sender.sendMessage(msg("0보다 크고 600 이하로 적어 주세요."));
                    return true;
                }
                long ms = (long) (minutes * 60_000L);
                int c = corpses.ageNear(p.getLocation(), 32, ms);
                int f = footprints.ageNear(p.getLocation(), 32, ms);
                sender.sendMessage(msg("시체 " + c + "구, 발자국 " + f + "개를 " + args[1] + "분 빨리 감았습니다."));
            }
            case "업데이트", "update" -> {
                sender.sendMessage(msg("업데이트를 확인합니다…"));
                getServer().getScheduler().runTaskAsynchronously(this, () -> updater.check(sender));
            }
            case "발자국지우기", "clearfootprints" -> {
                int n = footprints.clearAll();
                sender.sendMessage(msg("발자국 " + n + "개를 지웠습니다."));
            }
            case "다시읽기", "reload" -> {
                reloadConfig();
                footprints.readConfig();
                corpses.readConfig();
                updater.start();
                sender.sendMessage(msg("설정을 다시 읽었습니다."));
            }
            default -> sender.sendMessage(msg("모르는 명령입니다. /" + label + " 정보"));
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) return List.of("정보", "시험시체", "시간", "업데이트", "발자국지우기", "다시읽기");
        return List.of();
    }
}
