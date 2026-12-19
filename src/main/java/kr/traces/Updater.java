package kr.traces;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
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
import java.util.HexFormat;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

/**
 * 새 버전을 정해진 곳(GitHub 릴리스 또는 manifest 주소)에서 확인해 받아 plugins/update 폴더에 넣는다.
 * 서버(Paper)가 다음 시작 때 그 파일로 바꿔 끼운다. 원하면 아무도 없을 때 서버를 다시 켠다.
 */
final class Updater implements Listener {

    private final TracesPlugin plugin;
    private final File currentJar;
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private BukkitTask timer;
    private volatile String pendingVersion; // 받아 두고 재시작을 기다리는 버전
    private volatile boolean checking;

    Updater(TracesPlugin plugin, File currentJar) {
        this.plugin = plugin;
        this.currentJar = currentJar;
    }

    void start() {
        stop();
        var c = plugin.getConfig();
        if (!c.getBoolean("update.enabled", true) || source() == null) return;
        long minutes = Math.max(5, c.getLong("update.check-interval-minutes", 30));
        timer = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, () -> check(null), 20L * 30, 20L * 60 * minutes);
    }

    void stop() {
        if (timer != null) timer.cancel();
        timer = null;
    }

    /** 공식 배포 저장소(설정에 따로 적지 않으면 여기서 받음) */
    static final String DEFAULT_REPO = "ouoKyaru/traces-plugin";

    /** 설정된 업데이트 출처 */
    private String source() {
        var c = plugin.getConfig();
        String manifest = c.getString("update.manifest-url", "").trim();
        if (!manifest.isEmpty()) return manifest;
        String repo = c.getString("update.github-repo", "").trim();
        return repo.isEmpty() ? DEFAULT_REPO : repo;
    }

    /** 확인하고 새 버전이면 받는다. who가 있으면 결과를 알려 준다(비동기로 불러야 함). */
    void check(org.bukkit.command.CommandSender who) {
        if (checking) return;
        checking = true;
        try {
            Release r = latest();
            if (r == null) {
                tell(who, "업데이트 주소가 설정되지 않았습니다(config.yml의 update).");
                return;
            }
            String current = plugin.getPluginMeta().getVersion();
            if (compare(r.version, current) <= 0) {
                tell(who, "이미 최신 버전입니다(" + current + ").");
                return;
            }
            if (r.version.equals(pendingVersion)) {
                tell(who, r.version + " 버전을 이미 받아 두었습니다. 서버를 다시 켜면 적용됩니다.");
                return;
            }
            download(r);
            pendingVersion = r.version;
            String note = "새 버전 " + r.version + "을(를) 받았습니다(지금 " + current + "). 서버를 다시 켜면 적용됩니다.";
            plugin.getLogger().info(note);
            Bukkit.getScheduler().runTask(plugin, () -> {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (p.hasPermission("traces.admin")) p.sendMessage(TracesPlugin.msg(note));
                }
                if (who != null && !(who instanceof Player pl && pl.hasPermission("traces.admin"))) who.sendMessage(TracesPlugin.msg(note));
                restartIfEmpty();
            });
        } catch (Exception ex) {
            plugin.getLogger().warning("업데이트 확인 실패: " + ex.getMessage());
            tell(who, "업데이트 확인 실패: " + ex.getMessage());
        } finally {
            checking = false;
        }
    }

    private void tell(org.bukkit.command.CommandSender who, String text) {
        if (who != null) Bukkit.getScheduler().runTask(plugin, () -> who.sendMessage(TracesPlugin.msg(text)));
    }

    private record Release(String version, String url, String sha256) {}

    private Release latest() throws Exception {
        String src = source();
        if (src == null) return null;
        if (src.startsWith("http://") || src.startsWith("https://")) {
            // {"version": "1.2.0", "url": "https://.../Traces.jar", "sha256": "선택"}
            JsonObject o = JsonParser.parseString(get(src)).getAsJsonObject();
            String sha = o.has("sha256") ? o.get("sha256").getAsString() : null;
            return new Release(clean(o.get("version").getAsString()), o.get("url").getAsString(), sha);
        }
        // GitHub "주인/저장소"의 최신 릴리스: 태그 = 버전, .jar 첨부 파일을 받는다
        JsonObject o = JsonParser.parseString(get("https://api.github.com/repos/" + src + "/releases/latest")).getAsJsonObject();
        String version = clean(o.get("tag_name").getAsString());
        JsonArray assets = o.getAsJsonArray("assets");
        for (JsonElement el : assets) {
            JsonObject a = el.getAsJsonObject();
            if (a.get("name").getAsString().toLowerCase().endsWith(".jar")) {
                String digest = a.has("digest") && !a.get("digest").isJsonNull() ? a.get("digest").getAsString() : null;
                String sha = digest != null && digest.startsWith("sha256:") ? digest.substring(7) : null;
                return new Release(version, a.get("browser_download_url").getAsString(), sha);
            }
        }
        throw new IllegalStateException("릴리스 " + version + "에 .jar 파일이 없습니다.");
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

    /** 받아서 진짜 이 플러그인의 그 버전인지 확인한 뒤 plugins/update/<지금 jar 이름>으로 옮긴다. */
    private void download(Release r) throws Exception {
        File updateDir = Bukkit.getUpdateFolderFile();
        updateDir.mkdirs();
        File tmp = new File(updateDir, currentJar.getName() + ".part");
        HttpRequest req = HttpRequest.newBuilder(URI.create(r.url))
                .header("User-Agent", "Traces-Updater").timeout(Duration.ofMinutes(2)).GET().build();
        HttpResponse<java.nio.file.Path> res = http.send(req, HttpResponse.BodyHandlers.ofFile(tmp.toPath()));
        if (res.statusCode() != 200) {
            tmp.delete();
            throw new IllegalStateException("내려받기 응답 " + res.statusCode());
        }
        try {
            if (r.sha256 != null) {
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(tmp.toPath()));
                if (!HexFormat.of().formatHex(hash).equalsIgnoreCase(r.sha256)) throw new IllegalStateException("파일 확인값(sha256)이 다릅니다.");
            }
            try (JarFile jar = new JarFile(tmp)) {
                ZipEntry entry = jar.getEntry("plugin.yml");
                if (entry == null) throw new IllegalStateException("받은 파일에 plugin.yml이 없습니다.");
                YamlConfiguration yml = YamlConfiguration.loadConfiguration(new InputStreamReader(jar.getInputStream(entry), StandardCharsets.UTF_8));
                if (!plugin.getName().equals(yml.getString("name"))) throw new IllegalStateException("다른 플러그인 파일입니다.");
                if (compare(clean(yml.getString("version", "0")), r.version) != 0) throw new IllegalStateException("파일 안의 버전이 릴리스와 다릅니다.");
            }
            Files.move(tmp.toPath(), new File(updateDir, currentJar.getName()).toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            tmp.delete();
        }
    }

    // ---------------------------------------------------------------- 바로 적용

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        if (pendingVersion == null) return;
        // 마지막 사람이 나가고 1분 동안 아무도 안 오면
        Bukkit.getScheduler().runTaskLater(plugin, this::restartIfEmpty, 20L * 60);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (pendingVersion != null && e.getPlayer().hasPermission("traces.admin")) {
            e.getPlayer().sendMessage(TracesPlugin.msg("흔적 " + pendingVersion + " 업데이트를 받아 두었습니다. 서버를 다시 켜면 적용됩니다."));
        }
    }

    private void restartIfEmpty() {
        if (pendingVersion == null || !plugin.getConfig().getBoolean("update.restart-when-empty", false)) return;
        if (!Bukkit.getOnlinePlayers().isEmpty()) return;
        plugin.getLogger().info("아무도 없어서 " + pendingVersion + " 업데이트를 적용하려고 서버를 다시 켭니다.");
        Bukkit.restart();
    }

    // ---------------------------------------------------------------- 버전 비교

    static String clean(String v) {
        v = v.trim();
        return v.startsWith("v") || v.startsWith("V") ? v.substring(1) : v;
    }

    /** "1.10.0" > "1.9.2" 처럼 숫자 조각끼리 비교 */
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
