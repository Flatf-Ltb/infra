package io.flatf.infra.transport.aeron;

import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import org.agrona.CloseHelper;
import org.agrona.concurrent.IdleStrategy;
import org.slf4j.Logger;

import javax.annotation.Nonnull;
import java.nio.file.Path;
import java.util.function.Supplier;

import static io.flatf.common.lang.Validator.nonEmpty;
import static io.flatf.common.lang.Validator.nonNull;
import static io.flatf.common.log4j2.Log4j2LoggerFactory.getLogger;

/**
 * 独立 Archive: 挂在一个已在运行的 {@link AeronMediaDriver} 上, 与驱动各自启停。
 *
 * <p>交易进程只依赖驱动; Archive 停掉、磁盘写满时, 只有录制停止, 发布方与订阅方之间的通道照常工作
 * (PLAN_通信统一Aeron §3.4、Q6 A)。与 {@link AeronMediaDriver.Options#withArchive} 的同进程 Archive 使用同一套设置:
 * 只开本机控制通道 {@link AeronMediaDriver#ARCHIVE_CONTROL_CHANNEL}, 录制目录启动时不删, 不开录制事件。
 */
public final class AeronArchiveHost implements AutoCloseable {

    private static final Logger log = getLogger(AeronArchiveHost.class);

    /**
     * Archive 要求配置复制通道; 本封装不做跨 Archive 复制, 绑定本机回环的随机端口
     */
    private static final String ARCHIVE_REPLICATION_CHANNEL = "aeron:udp?endpoint=localhost:0";

    private final Archive archive;

    private final long archiveId;

    private AeronArchiveHost(Archive archive, long archiveId) {
        this.archive = archive;
        this.archiveId = archiveId;
    }

    /**
     * 以 {@code SHARED} 线程模式与退避空闲策略启动
     *
     * @param aeronDirectory 已在运行的驱动的目录
     * @throws io.aeron.exceptions.AeronException 驱动不在、录制目录已被另一个 Archive 使用等
     */
    public static AeronArchiveHost launch(@Nonnull String aeronDirectory, @Nonnull Path archiveDirectory,
                                          long archiveId) {
        nonEmpty(aeronDirectory, "aeronDirectory");
        nonNull(archiveDirectory, "archiveDirectory");
        Archive archive = Archive.launch(context(aeronDirectory, archiveDirectory, archiveId,
            ArchiveThreadingMode.SHARED, AeronMediaDriver.IdleMode.BACKOFF.factory()));
        log.info("AERON_ARCHIVE ARCHIVE_STARTED aeronDir={} archiveDir={} archiveId={}", aeronDirectory,
            archiveDirectory.toAbsolutePath(), archiveId);
        return new AeronArchiveHost(archive, archiveId);
    }

    /**
     * 同进程与独立 Archive 共用的设置
     */
    static Archive.Context context(String aeronDirectory, Path archiveDirectory, long archiveId,
                                   ArchiveThreadingMode threadingMode, Supplier<IdleStrategy> idle) {
        return new Archive.Context()
            .aeronDirectoryName(aeronDirectory)
            .archiveDir(archiveDirectory.toAbsolutePath().toFile())
            .deleteArchiveOnStart(false)
            .archiveId(archiveId)
            .controlChannelEnabled(false)
            .localControlChannel(AeronMediaDriver.ARCHIVE_CONTROL_CHANNEL)
            .replicationChannel(ARCHIVE_REPLICATION_CHANNEL)
            // 关闭网络控制通道时, Archive 内部客户端 (复制用) 的响应通道也须给出
            .archiveClientContext(new AeronArchive.Context()
                .controlResponseChannel(AeronMediaDriver.ARCHIVE_CONTROL_CHANNEL))
            .recordingEventsEnabled(false)
            .threadingMode(threadingMode)
            .idleStrategySupplier(idle);
    }

    public long archiveId() {
        return archiveId;
    }

    @Override
    public void close() {
        CloseHelper.quietClose(archive);
        log.info("AERON_ARCHIVE ARCHIVE_STOPPED archiveId={}", archiveId);
    }
}
