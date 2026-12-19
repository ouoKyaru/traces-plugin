package kr.traces.boot;

import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;

/**
 * 갈아 끼울 수 있는 기능 모듈. 기본 파일(TracesBoot)은 이 약속만 알고,
 * 실제 기능(발자국·시체)은 모듈 jar 안에 있어 서버가 켜진 채로 새 버전으로 바뀐다.
 * 이 약속을 바꾸면 기본 파일도 새로 깔아야 하므로 되도록 그대로 둔다(BOOT_API를 올림).
 */
public interface TracesModule {

    /** 켜기. 이벤트·작업은 host 이름으로 등록하되, disable()에서 모두 풀어야 한다. */
    void enable(JavaPlugin host, String version);

    /** 끄기. 열린 창을 닫고, 데이터를 저장하고, 만든 엔티티·이벤트·작업을 모두 치운다. */
    void disable();

    boolean command(CommandSender sender, String label, String[] args);

    List<String> tab(CommandSender sender, String[] args);
}
