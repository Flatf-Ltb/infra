package io.flatf.infra.transport.aeron;

import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.archive.client.AeronArchive;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.CloseHelper;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.slf4j.Logger;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static io.flatf.common.lang.Validator.nonNull;
import static io.flatf.common.log4j2.Log4j2LoggerFactory.getLogger;

/**
 * 独立 Media Driver (可带 Archive), 固定目录, 同机的多个进程作为客户端经 {@link AeronConfig#withAeronDirectory} 连接它.
 *
 * <p>与 {@link AeronConfig#ipc(int)} 的嵌入式驱动不同: 嵌入式驱动每个 JVM 一个随机目录, 只能在同一 JVM 内通信, 只留给
 * 单进程测试 (PLAN_通信统一Aeron §3.1)。
 *
 * <ul>
 *   <li>目录上已有活着的驱动时启动失败 ({@code ActiveDriverException}), 不会接管或清掉它; 残留的死目录由驱动自己重建。</li>
 *   <li>默认 {@link ThreadingMode#SHARED} 与退避空闲策略, 空闲时让出 CPU; 忙等只在明确要求低延迟时配置 (KI-098)。</li>
 *   <li>带 Archive 时只开本机控制通道 ({@link #ARCHIVE_CONTROL_CHANNEL}), 不开网络控制端口; 录制文件不在启动时删除。</li>
 * </ul>
 */
public final class AeronMediaDriver implements AutoCloseable {

    private static final Logger log = getLogger(AeronMediaDriver.class);

    /**
     * Archive 的本机控制通道, {@link AeronArchiveClient} 用同一个
     */
    public static final String ARCHIVE_CONTROL_CHANNEL = "aeron:ipc";

    /**
     * Archive 要求配置复制通道; 本封装不做跨 Archive 复制, 绑定本机回环的随机端口
     */
    private static final String ARCHIVE_REPLICATION_CHANNEL = "aeron:udp?endpoint=localhost:0";

    public enum IdleMode {

        /**
         * 自旋、让出, 再停顿最多 1 ms
         */
        BACKOFF,

        /**
         * 每次空闲睡 1 ms
         */
        SLEEPING,

        /**
         * 忙等, 占满所在的核, 只在明确要求低延迟时使用
         */
        BUSY_SPIN;

        Supplier<IdleStrategy> factory() {
            return switch (this) {
                case BACKOFF -> () -> new BackoffIdleStrategy(10, 20, TimeUnit.MICROSECONDS.toNanos(1),
                    TimeUnit.MILLISECONDS.toNanos(1));
                case SLEEPING -> () -> new SleepingMillisIdleStrategy(1);
                case BUSY_SPIN -> BusySpinIdleStrategy::new;
            };
        }
    }

    /**
     * @param archiveDirectory 为 null 时不带 Archive
     * @param archiveId        同一台机器上多个 Archive 时须不同
     */
    public record Options(@Nonnull Path aeronDirectory, @Nonnull ThreadingMode threadingMode,
                          @Nonnull IdleMode idleMode, @Nullable Path archiveDirectory, long archiveId) {

        public Options {
            nonNull(aeronDirectory, "aeronDirectory");
            nonNull(threadingMode, "threadingMode");
            nonNull(idleMode, "idleMode");
        }

        public static Options of(@Nonnull Path aeronDirectory) {
            return new Options(aeronDirectory, ThreadingMode.SHARED, IdleMode.BACKOFF, null, 1L);
        }

        public Options withThreadingMode(@Nonnull ThreadingMode threadingMode) {
            return new Options(aeronDirectory, threadingMode, idleMode, archiveDirectory, archiveId);
        }

        public Options withIdleMode(@Nonnull IdleMode idleMode) {
            return new Options(aeronDirectory, threadingMode, idleMode, archiveDirectory, archiveId);
        }

        public Options withArchive(@Nonnull Path archiveDirectory) {
            nonNull(archiveDirectory, "archiveDirectory");
            return new Options(aeronDirectory, threadingMode, idleMode, archiveDirectory, archiveId);
        }

        public Options withArchiveId(long archiveId) {
            return new Options(aeronDirectory, threadingMode, idleMode, archiveDirectory, archiveId);
        }
    }

    private final Options options;

    private final MediaDriver driver;

    @Nullable
    private final ArchivingMediaDriver archivingDriver;

    private AeronMediaDriver(Options options, MediaDriver driver, @Nullable ArchivingMediaDriver archivingDriver) {
        this.options = options;
        this.driver = driver;
        this.archivingDriver = archivingDriver;
    }

    /**
     * @throws io.aeron.exceptions.AeronException 目录上已有活着的驱动, 或驱动 / Archive 启动失败
     */
    public static AeronMediaDriver launch(@Nonnull Options options) {
        nonNull(options, "options");
        Supplier<IdleStrategy> idle = options.idleMode().factory();
        MediaDriver.Context driverContext = new MediaDriver.Context()
            .aeronDirectoryName(options.aeronDirectory().toAbsolutePath().toString())
            .dirDeleteOnStart(false)
            .dirDeleteOnShutdown(true)
            .threadingMode(options.threadingMode())
            .sharedIdleStrategy(idle.get())
            .sharedNetworkIdleStrategy(idle.get())
            .conductorIdleStrategy(idle.get())
            .senderIdleStrategy(idle.get())
            .receiverIdleStrategy(idle.get());
        AeronMediaDriver launched;
        if (options.archiveDirectory() == null) {
            launched = new AeronMediaDriver(options, MediaDriver.launch(driverContext), null);
        } else {
            Archive.Context archiveContext = new Archive.Context()
                .aeronDirectoryName(driverContext.aeronDirectoryName())
                .archiveDir(options.archiveDirectory().toAbsolutePath().toFile())
                .deleteArchiveOnStart(false)
                .archiveId(options.archiveId())
                .controlChannelEnabled(false)
                .localControlChannel(ARCHIVE_CONTROL_CHANNEL)
                .replicationChannel(ARCHIVE_REPLICATION_CHANNEL)
                // 关闭网络控制通道时, Archive 内部客户端 (复制用) 的响应通道也须给出
                .archiveClientContext(new AeronArchive.Context()
                    .controlResponseChannel(ARCHIVE_CONTROL_CHANNEL))
                .recordingEventsEnabled(false)
                .threadingMode(options.threadingMode() == ThreadingMode.DEDICATED
                    ? ArchiveThreadingMode.DEDICATED : ArchiveThreadingMode.SHARED)
                .idleStrategySupplier(idle);
            ArchivingMediaDriver archiving = ArchivingMediaDriver.launch(driverContext, archiveContext);
            launched = new AeronMediaDriver(options, archiving.mediaDriver(), archiving);
        }
        log.info("AERON_DRIVER DRIVER_STARTED dir={} threadingMode={} idleMode={} archiveDir={}",
            launched.aeronDirectory(), options.threadingMode(), options.idleMode(), options.archiveDirectory());
        return launched;
    }

    public String aeronDirectory() {
        return driver.aeronDirectoryName();
    }

    public Options options() {
        return options;
    }

    public boolean archiveEnabled() {
        return archivingDriver != null;
    }

    @Override
    public void close() {
        if (archivingDriver != null)
            CloseHelper.quietClose(archivingDriver);
        else
            CloseHelper.quietClose(driver);
        log.info("AERON_DRIVER DRIVER_STOPPED dir={}", options.aeronDirectory());
    }
}
