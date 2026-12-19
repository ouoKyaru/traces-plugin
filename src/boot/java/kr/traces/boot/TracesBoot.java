package kr.traces.boot;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

/**
 * 서버에 까는 기본 파일. 기능은 plugins/Traces/modules/의 모듈 jar에 있고,
 * 새 모듈이 올라오면 서버를 끄지 않고 그 자리에서 갈아 끼운다.
 */
public final class TracesBoot extends JavaPlugin {

    /** 기본 파일 ↔ 모듈 약속(TracesModule)의 판. 이것이 바뀔 때만 기본 파일을 재시작으로 바꾼다. */
    public static final int BOOT_API = 1;

    private File modulesDir;
    private URLClassLoader loader;
    private TracesModule module;
    private String moduleVersion;
    private File moduleFile;
    private BootUpdater updater;

    record ModuleInfo(String main, String version) {}

    @Override
    public void onEnable() {
        saveDefaultConfig();
        modulesDir = new File(getDataFolder(), "modules");
        modulesDir.mkdirs();
        installEmbedded();
        File best = newestModule();
        if (best == null || !load(best)) {
            getLogger().severe("쓸 수 있는 모듈이 없습니다. plugins/Traces/modules 폴더를 확인해 주세요.");
        }
        removeOtherModules();
        updater = new BootUpdater(this);
        getServer().getPluginManager().registerEvents(updater, this);
        updater.start();
    }

    @Override
    public void onDisable() {
        if (updater != null) updater.stop();
        unload();
    }

    File modulesDir() {
        return modulesDir;
    }

    /** 지금 깔린 기본 파일 이름(plugins/update에 같은 이름으로 두면 재시작 때 바뀜) */
    String jarName() {
        return getFile().getName();
    }

    String moduleVersion() {
        return moduleVersion;
    }

    /** 기본 파일 안에 함께 든 모듈을 꺼내 둔다(처음 설치, 인터넷이 없을 때). 이미 더 새 것이 있으면 그대로. */
    private void installEmbedded() {
        try (InputStream in = getResource("embedded.module")) {
            if (in == null) return;
            File tmp = new File(modulesDir, ".embedded.tmp");
            Files.copy(in, tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
            ModuleInfo info = readInfo(tmp);
            File target = moduleFileFor(info.version());
            if (!target.exists()) Files.move(tmp.toPath(), target.toPath());
            else tmp.delete();
        } catch (Exception ex) {
            getLogger().warning("함께 든 모듈 꺼내기 실패: " + ex.getMessage());
        }
    }

    File moduleFileFor(String version) {
        return new File(modulesDir, "traces-module-" + version + ".jar");
    }

    static ModuleInfo readInfo(File jar) throws Exception {
        try (JarFile jf = new JarFile(jar)) {
            ZipEntry e = jf.getEntry("module.yml");
            if (e == null) throw new IllegalStateException("module.yml이 없습니다");
            YamlConfiguration y = YamlConfiguration.loadConfiguration(new InputStreamReader(jf.getInputStream(e), StandardCharsets.UTF_8));
            String main = y.getString("main");
            String version = y.getString("version");
            if (main == null || version == null) throw new IllegalStateException("module.yml에 main/version이 없습니다");
            return new ModuleInfo(main, version);
        }
    }

    private File newestModule() {
        File[] files = modulesDir.listFiles((d, n) -> n.startsWith("traces-module-") && n.endsWith(".jar"));
        File best = null;
        String bestV = null;
        if (files == null) return null;
        for (File f : files) {
            try {
                String v = readInfo(f).version();
                if (bestV == null || BootUpdater.compare(v, bestV) > 0) {
                    best = f;
                    bestV = v;
                }
            } catch (Exception ex) {
                getLogger().warning(f.getName() + " 읽기 실패: " + ex.getMessage());
            }
        }
        return best;
    }

    private void removeOtherModules() {
        File[] files = modulesDir.listFiles((d, n) -> n.startsWith("traces-module-") && n.endsWith(".jar"));
        if (files == null || moduleFile == null) return;
        for (File f : files) if (!f.equals(moduleFile)) f.delete();
    }

    private boolean load(File jar) {
        try {
            ModuleInfo info = readInfo(jar);
            loader = new URLClassLoader(new URL[]{jar.toURI().toURL()}, getClassLoader());
            Class<?> cls = Class.forName(info.main(), true, loader);
            TracesModule m = (TracesModule) cls.getDeclaredConstructor().newInstance();
            m.enable(this, info.version());
            module = m;
            moduleVersion = info.version();
            moduleFile = jar;
            getLogger().info("모듈 " + info.version() + " 켜짐");
            return true;
        } catch (Throwable t) {
            getLogger().severe(jar.getName() + " 켜기 실패: " + t);
            module = null;
            closeLoader();
            return false;
        }
    }

    private void unload() {
        if (module != null) {
            try {
                module.disable();
            } catch (Throwable t) {
                getLogger().severe("모듈 끄기 중 오류: " + t);
            }
        }
        module = null;
        closeLoader();
    }

    private void closeLoader() {
        if (loader != null) {
            try {
                loader.close();
            } catch (Exception ignored) {
                // 닫기 실패는 무시(다음 정리 때 지움)
            }
        }
        loader = null;
    }

    /** 서버를 끄지 않고 새 모듈로 바꾼다(주 스레드에서). 실패하면 원래 모듈로 되돌린다. */
    boolean swap(File newJar) {
        File old = moduleFile;
        unload();
        if (load(newJar)) {
            if (old != null && !old.equals(newJar)) old.delete();
            return true;
        }
        if (old != null && old.exists()) load(old);
        return false;
    }

    static Component msg(String text) {
        return Component.text("[흔적] ", NamedTextColor.GOLD).append(Component.text(text, NamedTextColor.GRAY));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "정보" : args[0];
        if (sub.equals("업데이트") || sub.equals("update")) {
            sender.sendMessage(msg("업데이트를 확인합니다…"));
            getServer().getScheduler().runTaskAsynchronously(this, () -> updater.check(sender));
            return true;
        }
        if (sub.equals("정보") || sub.equals("info")) {
            sender.sendMessage(msg("기본 파일 " + getPluginMeta().getVersion() + ", 모듈 " + (moduleVersion == null ? "없음" : moduleVersion)
                    + " — 새 모듈은 서버를 끄지 않고 바로 적용됩니다."));
            sender.sendMessage(msg("/" + label + " 업데이트 — 새 버전을 바로 확인해 적용"));
        }
        if (module == null) {
            sender.sendMessage(msg("모듈이 켜져 있지 않습니다."));
            return true;
        }
        return module.command(sender, label, args);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>(module == null ? List.of() : module.tab(sender, args));
        if (args.length == 1 && !out.contains("업데이트")) out.add("업데이트");
        return out;
    }
}
