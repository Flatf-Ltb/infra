package io.flatf.infra.transport.aeron;

import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.flatf.infra.transport.api.IndexedMessageConsumer;
import io.flatf.infra.transport.api.Subscriber;
import org.agrona.CloseHelper;
import org.agrona.concurrent.IdleStrategy;
import org.slf4j.Logger;

import javax.annotation.Nonnull;
import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;

import static io.flatf.common.lang.Validator.nonNull;
import static io.flatf.common.log4j2.Log4j2LoggerFactory.getLogger;

/**
 * Aeron subscriber variant that exposes payloads through a callback-scoped zero-copy view.
 */
public final class AeronZeroCopySubscriber extends AeronComponent implements Subscriber {

    private static final long RECONNECT_CHECK_NANOS = 500_000_000L;

    private static final Logger log = getLogger(AeronZeroCopySubscriber.class);

    /**
     * 订阅的流
     */
    private final int[] streamIds;
    /**
     * 重连时整个替换 (2026-11-30, 原为 final), 只在接收线程上替换
     */
    private volatile Subscription[] subscriptions;
    private final AeronMessageView[] messageViews;
    private final IndexedMessageConsumer<AeronMessageView> consumer;
    private final IdleStrategy idleStrategy;
    private final int fragmentLimit;

    AeronZeroCopySubscriber(@Nonnull AeronConfig cfg,
                            @Nonnull int[] streamIds,
                            @Nonnull IndexedMessageConsumer<AeronMessageView> consumer) {
        super(cfg);
        nonNull(streamIds, "streamIds");
        nonNull(consumer, "consumer");
        if (streamIds.length == 0) {
            throw new IllegalArgumentException("streamIds must not be empty");
        }
        this.consumer = consumer;
        this.fragmentLimit = cfg.getFragmentLimit();
        this.idleStrategy = cfg.newSubscriberIdleStrategy();
        this.streamIds = streamIds.clone();
        this.messageViews = new AeronMessageView[streamIds.length];
        for (int i = 0; i < streamIds.length; i++) {
            messageViews[i] = new AeronMessageView();
        }
        openResources();
        this.name = "AZSub$" + cfg.getChannel() + Arrays.toString(streamIds);
        newStartTime();
        log.info("AeronZeroCopySubscriber created -> {}", name);
    }

    @Override
    public AeronType getAeronType() {
        return AeronType.AERON_SUBSCRIBER;
    }

    @Override
    protected void closeResources() {
        for (Subscription subscription : subscriptions) {
            CloseHelper.quietClose(subscription);
        }
    }

    @Override
    protected void openResources() {
        Subscription[] opened = new Subscription[streamIds.length];
        for (int i = 0; i < streamIds.length; i++) {
            opened[i] = cfg.addSubscription(aeron, streamIds[i]);
        }
        this.subscriptions = opened;
    }

    @Override
    protected boolean isTransportConnected() {
        for (Subscription subscription : subscriptions) {
            if (subscription != null && !subscription.isClosed() && subscription.isConnected()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void subscribe() {
        FragmentAssembler[] assemblers = buildAssemblers();
        while (isRunning.get()) {
            // 2026-11-30: 驱动消失后客户端已被 Aeron 关闭, 接收线程不退出, 每 0.5 秒检查一次, 驱动恢复后重建订阅
            if (isClientLost()) {
                if (reconnectIfLost())
                    assemblers = buildAssemblers();
                else
                    LockSupport.parkNanos(RECONNECT_CHECK_NANOS);
                continue;
            }
            int workCount = 0;
            for (int i = 0; i < subscriptions.length; i++) {
                workCount += subscriptions[i].poll(assemblers[i], fragmentLimit);
            }
            idleStrategy.idle(workCount);
        }
        log.info("AeronZeroCopySubscriber -> [{}] stopped", name);
    }

    @Override
    public boolean reconnectSupported() {
        return false;
    }

    @Override
    public void run() {
        try {
            subscribe();
        } catch (RuntimeException e) {
            log.error("AeronZeroCopySubscriber -> [{}] terminated unexpectedly", name, e);
            throw e;
        }
    }

    private FragmentAssembler[] buildAssemblers() {
        FragmentAssembler[] assemblers = new FragmentAssembler[subscriptions.length];
        for (int i = 0; i < subscriptions.length; i++) {
            final int index = i;
            final int streamId = subscriptions[i].streamId();
            final FragmentHandler handler = (buffer, offset, length, header) ->
                consumer.accept(streamId, messageViews[index].wrap(buffer, offset, length));
            assemblers[i] = new FragmentAssembler(handler);
        }
        return assemblers;
    }
}
