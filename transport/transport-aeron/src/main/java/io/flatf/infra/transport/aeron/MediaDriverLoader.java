package io.flatf.infra.transport.aeron;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.slf4j.Logger;

import java.nio.file.Path;

import static io.flatf.common.log4j2.Log4j2LoggerFactory.getLogger;

/**
 * 以独立进程启动 {@link AeronMediaDriver}, 直到收到终止信号 (Ctrl+C / SIGTERM).
 *
 * <p>参数: {@code --dir=<驱动目录> [--archive-dir=<录制目录>] [--archive-id=1] [--threading=SHARED|DEDICATED|...]
 * [--idle=BACKOFF|SLEEPING|BUSY_SPIN] [--if-absent=true] [--check=true]}. 同机的 engine 与 adapter 都以同一个 {@code --dir}
 * 作为客户端连接。
 *
 * <p>{@code --if-absent=true} (PLAN_通信统一Aeron 第 5 步): 目录上已有活着的驱动时什么也不做, 以退出码 0 结束; 供 engine 与
 * adapter 的启动脚本使用, 谁先启动谁起驱动, 后启动的直接连上。不给时目录上已有驱动即启动失败 (原行为)。
 *
 * <p>{@code --check=true} (同第 5 步): 只检查不启动, 目录上有活着的驱动时退出码 0, 没有时 {@value #EXIT_NOT_RUNNING}。启动脚本
 * 先用它判断, 只在没有驱动时才在后台起一个; 否则无法区分新起的驱动与已在运行的驱动 (两者都在刷新 {@code cnc.dat})。
 */
public class MediaDriverLoader {

    private static final Logger log = getLogger(MediaDriverLoader.class);

    /**
     * {@code --check=true} 时目录上没有活着的驱动的退出码
     */
    public static final int EXIT_NOT_RUNNING = 3;

    public static void main(String[] args) {

        // 2026-11-30 停用 (PLAN_通信统一Aeron 第 1 步): launchEmbedded 每次用随机目录, 别的进程找不到它, 不能当独立驱动;
        // 改为固定目录的 AeronMediaDriver.
        // MediaDriver.launchEmbedded();

        AeronMediaDriver.Options options = null;
        Path archiveDir = null;
        long archiveId = 1L;
        ThreadingMode threading = ThreadingMode.SHARED;
        AeronMediaDriver.IdleMode idle = AeronMediaDriver.IdleMode.BACKOFF;
        boolean ifAbsent = false;
        boolean checkOnly = false;
        for (String arg : args) {
            int eq = arg.indexOf('=');
            if (!arg.startsWith("--") || eq < 0)
                throw new IllegalArgumentException("expected --key=value, got " + arg);
            String key = arg.substring(2, eq);
            String value = arg.substring(eq + 1).trim();
            switch (key) {
                case "dir" -> options = AeronMediaDriver.Options.of(Path.of(value));
                case "archive-dir" -> archiveDir = Path.of(value);
                case "archive-id" -> archiveId = Long.parseLong(value);
                case "threading" -> threading = ThreadingMode.valueOf(value);
                case "idle" -> idle = AeronMediaDriver.IdleMode.valueOf(value);
                case "if-absent" -> ifAbsent = Boolean.parseBoolean(value);
                case "check" -> checkOnly = Boolean.parseBoolean(value);
                default -> throw new IllegalArgumentException("unknown option --" + key);
            }
        }
        if (options == null)
            throw new IllegalArgumentException("missing required option --dir");
        if (checkOnly) {
            boolean active = AeronMediaDriver.isActive(options.aeronDirectory());
            log.info("AERON_DRIVER DRIVER_CHECKED dir={} active={}", options.aeronDirectory().toAbsolutePath(), active);
            System.exit(active ? 0 : EXIT_NOT_RUNNING);
            return;
        }
        if (ifAbsent && AeronMediaDriver.isActive(options.aeronDirectory())) {
            log.info("AERON_DRIVER DRIVER_ALREADY_RUNNING dir={} action=NONE",
                options.aeronDirectory().toAbsolutePath());
            return;
        }
        options = options.withThreadingMode(threading).withIdleMode(idle).withArchiveId(archiveId);
        if (archiveDir != null)
            options = options.withArchive(archiveDir);
        // barrier 也要 close: Agrona 2.x 的关闭钩子等它 close 后才放行, 不 close 时 System.exit 永远卡住
        // (2026-12-28 启动器经 agent 停止驱动时实测); 资源按反序关闭, 先关驱动再放行钩子
        try (ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
             AeronMediaDriver ignored = AeronMediaDriver.launch(options)) {
            barrier.await();
        }
    }
}
