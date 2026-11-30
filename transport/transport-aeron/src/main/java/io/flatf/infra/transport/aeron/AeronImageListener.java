package io.flatf.infra.transport.aeron;

/**
 * 订阅方的连接回调: 一个发布方 (一个 session) 的镜像出现或消失.
 *
 * <p>回调在 Aeron 客户端的 conductor 线程上执行, 不是订阅方的 poll 线程: 实现只做轻量的状态记录, 不阻塞, 不做 I/O.
 * 镜像存在只说明有发布方连着, 不证明对端进程健康, 需要时仍要心跳.
 */
public interface AeronImageListener {

    /**
     * @param sourceIdentity IPC 时为 {@code aeron:ipc}, UDP 时为对端地址
     */
    void onImageAvailable(int streamId, int sessionId, String sourceIdentity);

    void onImageUnavailable(int streamId, int sessionId, String sourceIdentity);
}
