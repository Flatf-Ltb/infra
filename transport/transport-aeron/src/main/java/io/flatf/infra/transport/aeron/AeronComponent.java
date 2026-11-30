package io.flatf.infra.transport.aeron;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.exceptions.DriverTimeoutException;
import io.flatf.infra.transport.TransportComponent;
import io.flatf.infra.transport.api.Transport;
import org.agrona.CloseHelper;
import org.slf4j.Logger;

import javax.annotation.Nonnull;
import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static io.flatf.common.lang.Validator.nonNull;
import static io.flatf.common.log4j2.Log4j2LoggerFactory.getLogger;

/**
 * Base class for Aeron transport components.
 *
 * <p>2026-11-30 (属主决定: 驱动消失时不结束进程, 驱动恢复后自动重连): 每个组件的 Aeron 客户端装自己的错误处理, 记 ERROR 并计数,
 * 不再用 Aeron 默认处理 (驱动超时时它调用 {@code Runtime.exit(-1)})。驱动超时后 Aeron 客户端会自行关闭, 其下的发布与订阅随之
 * 失效 ({@link #isClientLost()}); {@link #reconnectIfLost()} 在目录上重新有活着的驱动时重建客户端, 再由子类
 * {@link #openResources()} 重建发布或订阅。组件不会自己重发任何消息。
 */
abstract class AeronComponent extends TransportComponent implements Transport, Closeable {

    private static final Logger log = getLogger(AeronComponent.class);

    protected final AeronConfig cfg;
    /**
     * 当前的 Aeron 客户端; 重连时整个替换。原为 {@code final}
     */
    protected volatile Aeron aeron;
    protected final AtomicBoolean isRunning = new AtomicBoolean(true);
    protected String name;

    private final AtomicLong clientErrors = new AtomicLong();

    /**
     * 串行化重连尝试; 与本对象的锁 (发送) 分开, 见 {@link #reconnectIfLost()}
     */
    private final Object reconnectLock = new Object();

    AeronComponent(@Nonnull AeronConfig cfg) {
        nonNull(cfg, "cfg");
        this.cfg = cfg;
        // 2026-11-30: 原为 cfg.newAeron(), 用 Aeron 默认错误处理 (驱动超时即结束进程)
        this.aeron = cfg.newAeron(this::onClientError);
    }

    public abstract AeronType getAeronType();

    protected abstract void closeResources();

    /**
     * 在当前 {@link #aeron} 上建立发布或订阅; 构造时与每次重连后调用
     */
    protected abstract void openResources();

    protected abstract boolean isTransportConnected();

    @Override
    public String getName() {
        return name;
    }

    @Override
    public boolean isConnected() {
        return isRunning.get() && !aeron.isClosed() && isTransportConnected();
    }

    /**
     * Aeron 客户端已被 Aeron 自己关闭 (通常是驱动消失), 而组件本身没有被关闭
     */
    public boolean isClientLost() {
        return isRunning.get() && aeron.isClosed();
    }

    /**
     * 客户端报告过的错误数 (含驱动消失)
     */
    public long clientErrors() {
        return clientErrors.get();
    }

    /**
     * 客户端已丢失且目录上重新有活着的驱动时, 重建客户端与发布 / 订阅。驱动还不在时立即返回 false, 不阻塞; 使用嵌入式驱动的
     * 组件不重连 (驱动就在本进程)。可以反复调用。
     *
     * @return 本次是否重连成功
     */
    public boolean reconnectIfLost() {
        synchronized (reconnectLock) {
            if (!isClientLost() || cfg.isEmbeddedDriver())
                return false;
            // 已失效的客户端仍映射着旧驱动的 cnc.dat; Windows 上映射不释放, 新驱动就删不掉旧目录、起不来。可重复调用
            CloseHelper.quietClose(aeron);
            String directory = cfg.getAeronDirectory() != null ? cfg.getAeronDirectory()
                : CommonContext.getAeronDirectoryName();
            // 崩溃的驱动留下的目录在 Aeron 的驱动超时 (默认 10 秒) 内仍算活着, 此时连接会失败, 之后再试
            if (!AeronMediaDriver.isActive(Path.of(directory)))
                return false;
            // 连接可能要等到驱动超时, 放在本对象的锁外: 发布方的发送与重连共用本对象的锁, 发送线程不能被它卡住
            Aeron fresh;
            try {
                fresh = cfg.newAeron(this::onClientError);
            } catch (RuntimeException e) {
                log.warn("AERON_CLIENT RECONNECT_FAILED component={} dir={} stage=CONNECT", name, directory, e);
                return false;
            }
            synchronized (this) {
                if (!isRunning.get()) {
                    CloseHelper.quietClose(fresh);
                    return false;
                }
                try {
                    closeResources();
                } catch (RuntimeException e) {
                    log.warn("AERON_CLIENT STALE_RESOURCES_CLOSE_FAILED component={}", name, e);
                }
                CloseHelper.quietClose(aeron);
                aeron = fresh;
                try {
                    openResources();
                } catch (RuntimeException e) {
                    log.error("AERON_CLIENT RECONNECT_FAILED component={} dir={} stage=OPEN_RESOURCES", name,
                        directory, e);
                    CloseHelper.quietClose(fresh);
                    return false;
                }
            }
            log.info("AERON_CLIENT CLIENT_RECONNECTED component={} dir={} clientErrors={}", name, directory,
                clientErrors.get());
            return true;
        }
    }

    @Override
    public boolean closeIgnoreException() {
        if (!isRunning.compareAndSet(true, false)) {
            log.warn("Aeron component -> {} already closed", name);
            return false;
        }

        try {
            closeResources();
        } catch (Exception e) {
            log.warn("Aeron component -> {} closeResources failed: {}", name, e.getMessage(), e);
        } finally {
            CloseHelper.quietClose(aeron);
            cfg.onAeronClosed();
            newEndTime();
            log.info("Aeron component -> {} closed, duration={}ms", name, getRunningDuration());
        }
        return true;
    }

    @Override
    public void close() throws IOException {
        closeIgnoreException();
    }

    /**
     * Aeron 客户端的错误处理 (在 Aeron 客户端 conductor 线程上调用): 只记录与计数, 绝不结束进程
     */
    private void onClientError(Throwable error) {
        long count = clientErrors.incrementAndGet();
        if (error instanceof DriverTimeoutException)
            log.error("AERON_CLIENT DRIVER_LOST component={} clientErrors={} action=RECONNECT_WHEN_DRIVER_IS_BACK "
                      + "note=PROCESS_KEEPS_RUNNING", name, count, error);
        else
            log.error("AERON_CLIENT CLIENT_ERROR component={} clientErrors={}", name, count, error);
    }
}
