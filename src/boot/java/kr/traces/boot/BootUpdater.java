package kr.traces.boot;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

/**
 * GitHub 최신 릴리스를 몇 분마다 확인한다.
 * - traces.module(기능 모듈)이 새 버전이면 받아서 서버를 끄지 않고 바로 갈아 끼운다.
 * - manifest.json의 boot 값이 BOOT_API보다 크면 기본 파일(Traces.jar)을 받아 재시작 때 바뀌게 둔다(드묾).
 */
final class BootUpdater implements Listener {

    static final String DEFAULT_REPO = "ouoKyaru/traces-plugin";
    private static final String MODULE_ASSET = "traces.module";
    private static final String BOOT_ASSET = "Traces.jar";
    private static final String MANIFEST_ASSET = "manifest.json";

    private final TracesBoot boot;
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    private BukkitTask timer;
    private volatile boolean checking;
    private volatile String pendingBoot;
    private volatile String failedModule;

    BootUpdater(TracesBoot boot) {
        this.boot = boot;
    }

    void start() {
        stop();
        var c = boot.getConfig();
        if (!c.getBoolean("update.enabled", true)) return;
        long minutes = Math.max(1, c.getLong("update.check-minutes", 5));
        timer = Bukkit.getScheduler().runTaskTimerAsynchronously(boot, () -> check(null), 20L * 20, 20L * 60 * minutes);
    }

    void stop() {
        if (timer != null) timer.cancel();
        timer = null;
    }

    private String repo() {
        String r = boot.getConfig().getString("update.github-repo", "").trim();
        return r.isEmpty() ? DEFAULT_REPO : r;
    }

    private record Asset(String url, String sha256) {}

    /** 비동기로 부른다. who가 있으면 결과를 알려 준다. */
    void check(CommandSender who) {
        if (checking) return;
        checking = true;
        try {
            JsonObject rel = JsonParser.parseString(get("https://api.github.com/repos/" + repo() + "/releases/latest")).getAsJsonObject();
            String version = clean(rel.get("tag_name").getAsString());
            Map<String, Asset> assets = new HashMap<>();
            for (JsonElement el : rel.getAsJsonArray("assets")) {
                JsonObject a = el.getAsJsonObject();
                String digest = a.has("digest") && !a.get("digest").isJsonNull() ? a.get("digest").getAsString() : null;
                assets.put(a.get("name").getAsString(),
                        new Asset(a.get("browser_download_url").getAsString(), digest != null && digest.startsWith("sha256:") ? digest.substring(7) : null));
            }

            boolean did = false;
            String current = boot.moduleVersion();
            Asset mod = assets.get(MODULE_ASSET);
            if (mod != null && !version.equals(failedModule) && (current == null || compare(version, current) > 0)) {
                File target = boot.moduleFileFor(version);
                download(mod, target, version);
                did = true;
                Bukkit.getScheduler().runTask(boot, () -> {
                    boolean ok = boot.swap(target);
                    if (!ok) failedModule = version; // 같은 버전을 계속 다시 시도하지 않음
                    String note = ok ? "흔적 " + version + " 적용 완료(서버를 끄지 않고 바뀜)."
                            : "흔적 " + version + " 적용 실패 — 원래 버전으로 돌아갔습니다. 콘솔을 확인해 주세요.";
                    announce(note, who);
                });
            }

            Asset manifest = assets.get(MANIFEST_ASSET);
            Asset bootJar = assets.get(BOOT_ASSET);
            if (manifest != null && bootJar != null && !version.equals(pendingBoot)) {
                JsonObject m = JsonParser.parseString(get(manifest.url())).getAsJsonObject();
                if (m.has("boot") && m.get("boot").getAsInt() > TracesBoot.BOOT_API) {
                    File updateDir = Bukkit.getUpdateFolderFile();
                    updateDir.mkdirs();
                    downloadBoot(bootJar, new File(updateDir, boot.jarName()), version);
                    pendingBoot = version;
                    did = true;
                    Bukkit.getScheduler().runTask(boot, () -> {
                        announce("흔적 기본 파일 " + version + "을(를) 받아 두었습니다. 이 부분만은 서버를 다시 켜면 적용됩니다.", who);
                        restartIfEmpty();
                    });
                }
            }
            if (!did) tell(who, "이미 최신 버전입니다(모듈 " + current + ").");
        } catch (Exception ex) {
            boot.getLogger().warning("업데이트 확인 실패: " + ex.getMessage());
            tell(who, "업데이트 확인 실패: " + ex.getMessage());
        } finally {
            checking = false;
        }
    }

    private void announce(String note, CommandSender who) {
        boot.getLogger().info(note);
        for (Player p : Bukkit.getOnlinePlayers()) if (p.hasPermission("traces.admin")) p.sendMessage(TracesBoot.msg(note));
        if (who != null && !(who instanceof Player pl && pl.hasPermission("traces.admin"))) who.sendMessage(TracesBoot.msg(note));
    }

    private void tell(CommandSender who, String text) {
        if (who != null) Bukkit.getScheduler().runTask(boot, () -> who.sendMessage(TracesBoot.msg(text)));
    }

    private String get(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "Traces-Updater")
                .header("Accept", "application/vnd.github+json, application/json")
                .timeout(Duration.ofSeconds(30)).GET().build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() != 200) throw new IllegalStateException(url + " 응답 " + res.statusCode());
        return res.body();
    }

    private File fetch(Asset a, File target) throws Exception {
        File tmp = new File(target.getParentFile(), target.getName() + ".part");
        HttpRequest req = HttpRequest.newBuilder(URI.create(a.url()))
                .header("User-Agent", "Traces-Updater").timeout(Duration.ofMinutes(2)).GET().build();
        HttpResponse<java.nio.file.Path> res = http.send(req, HttpResponse.BodyHandlers.ofFile(tmp.toPath()));
        if (res.statusCode() != 200) {
            tmp.delete();
            throw new IllegalStateException("내려받기 응답 " + res.statusCode());
        }
        if (a.sha256() != null) {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(tmp.toPath()));
            if (!HexFormat.of().formatHex(hash).equalsIgnoreCase(a.sha256())) {
                tmp.delete();
                throw new IllegalStateException("파일 확인값(sha256)이 다릅니다.");
            }
        }
        return tmp;
    }

    /** 모듈: module.yml의 버전이 릴리스와 같아야 한다. */
    private void download(Asset a, File target, String version) throws Exception {
        File tmp = fetch(a, target);
        try {
            String v = TracesBoot.readInfo(tmp).version();
            if (compare(v, version) != 0) throw new IllegalStateException("모듈 안의 버전(" + v + ")이 릴리스(" + version + ")와 다릅니다.");
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            tmp.delete();
        }
    }

    /** 기본 파일: 이 플러그인의 plugin.yml인지 확인한다. */
    private void downloadBoot(Asset a, File target, String version) throws Exception {
        File tmp = fetch(a, target);
        try {
            try (JarFile jar = new JarFile(tmp)) {
                ZipEntry entry = jar.getEntry("plugin.yml");
                if (entry == null) throw new IllegalStateException("받은 파일에 plugin.yml이 없습니다.");
                YamlConfiguration yml = YamlConfiguration.loadConfiguration(new InputStreamReader(jar.getInputStream(entry), StandardCharsets.UTF_8));
                if (!boot.getName().equals(yml.getString("name"))) throw new IllegalStateException("다른 플러그인 파일입니다.");
                if (compare(yml.getString("version", "0"), version) != 0) throw new IllegalStateException("파일 안의 버전이 릴리스와 다릅니다.");
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            tmp.delete();
        }
    }

    // ---------------------------------------------------------------- 기본 파일 재시작(드묾)

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        if (pendingBoot != null) Bukkit.getScheduler().runTaskLater(boot, this::restartIfEmpty, 20L * 60);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (pendingBoot != null && e.getPlayer().hasPermission("traces.admin")) {
            e.getPlayer().sendMessage(TracesBoot.msg("흔적 기본 파일 " + pendingBoot + "을(를) 받아 두었습니다. 서버를 다시 켜면 적용됩니다."));
        }
    }

    private void restartIfEmpty() {
        if (pendingBoot == null || !boot.getConfig().getBoolean("update.restart-when-empty", false)) return;
        if (!Bukkit.getOnlinePlayers().isEmpty()) return;
        boot.getLogger().info("아무도 없어서 기본 파일 " + pendingBoot + "을(를) 적용하려고 서버를 다시 켭니다.");
        Bukkit.restart();
    }

    // ---------------------------------------------------------------- 버전

    static String clean(String v) {
        v = v.trim();
        return v.startsWith("v") || v.startsWith("V") ? v.substring(1) : v;
    }

    static int compare(String a, String b) {
        String[] x = clean(a).split("[^0-9]+"), y = clean(b).split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length && !x[i].isEmpty() ? Long.parseLong(x[i]) : 0;
            long q = i < y.length && !y[i].isEmpty() ? Long.parseLong(y[i]) : 0;
            if (p != q) return Long.compare(p, q);
        }
        return 0;
    }
}
