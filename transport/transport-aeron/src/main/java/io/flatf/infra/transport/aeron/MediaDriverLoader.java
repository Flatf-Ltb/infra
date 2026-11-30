package io.flatf.infra.transport.aeron;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.ShutdownSignalBarrier;

import java.nio.file.Path;

/**
 * 以独立进程启动 {@link AeronMediaDriver}, 直到收到终止信号 (Ctrl+C / SIGTERM).
 *
 * <p>参数: {@code --dir=<驱动目录> [--archive-dir=<录制目录>] [--archive-id=1] [--threading=SHARED|DEDICATED|...]
 * [--idle=BACKOFF|SLEEPING|BUSY_SPIN]}. 同机的 engine 与 adapter 都以同一个 {@code --dir} 作为客户端连接。
 */
public class MediaDriverLoader {

    public static void main(String[] args) {

        // 2026-11-30 停用 (PLAN_通信统一Aeron 第 1 步): launchEmbedded 每次用随机目录, 别的进程找不到它, 不能当独立驱动;
        // 改为固定目录的 AeronMediaDriver.
        // MediaDriver.launchEmbedded();

        AeronMediaDriver.Options options = null;
        Path archiveDir = null;
        long archiveId = 1L;
        ThreadingMode threading = ThreadingMode.SHARED;
        AeronMediaDriver.IdleMode idle = AeronMediaDriver.IdleMode.BACKOFF;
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
                default -> throw new IllegalArgumentException("unknown option --" + key);
            }
        }
        if (options == null)
            throw new IllegalArgumentException("missing required option --dir");
        options = options.withThreadingMode(threading).withIdleMode(idle).withArchiveId(archiveId);
        if (archiveDir != null)
            options = options.withArchive(archiveDir);
        try (AeronMediaDriver ignored = AeronMediaDriver.launch(options)) {
            new ShutdownSignalBarrier().await();
        }
    }
}
