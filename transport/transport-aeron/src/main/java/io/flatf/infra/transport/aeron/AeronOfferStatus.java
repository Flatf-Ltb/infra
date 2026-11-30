package io.flatf.infra.transport.aeron;

import io.aeron.Publication;

/**
 * {@code Publication.offer} 的结果, 由 {@link AeronPublisher#tryPublish} 如实返回, 调用方据此决定丢弃、计数或本地拒绝.
 */
public enum AeronOfferStatus {

    OK,

    /**
     * 没有订阅方连着
     */
    NOT_CONNECTED,

    /**
     * 订阅方跟不上, 发布缓冲已满
     */
    BACK_PRESSURED,

    /**
     * 驱动正在做管理动作 (例如换 term), 可立即重试
     */
    ADMIN_ACTION,

    /**
     * 发布已关闭
     */
    CLOSED,

    /**
     * 达到流的最大位置, 需要新的发布
     */
    MAX_POSITION_EXCEEDED,

    /**
     * 序列化结果为空, 没有发送
     */
    EMPTY_MESSAGE;

    static AeronOfferStatus of(long result) {
        if (result >= 0) return OK;
        if (result == Publication.NOT_CONNECTED) return NOT_CONNECTED;
        if (result == Publication.BACK_PRESSURED) return BACK_PRESSURED;
        if (result == Publication.ADMIN_ACTION) return ADMIN_ACTION;
        if (result == Publication.CLOSED) return CLOSED;
        if (result == Publication.MAX_POSITION_EXCEEDED) return MAX_POSITION_EXCEEDED;
        throw new IllegalStateException("unknown Publication.offer result " + result);
    }
}
