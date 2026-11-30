package io.flatf.infra.transport.aeron;

import javax.annotation.Nonnull;

import static io.flatf.common.lang.Validator.nonEmpty;

/**
 * Aeron 通道地址, 对应 ZMQ 中的 {@code ZmqAddr}.
 *
 * <p>支持两种协议:
 * <ul>
 *   <li>{@link Protocol#IPC}  — 进程间通信 (同主机共享 MediaDriver)
 *   <li>{@link Protocol#UDP}  — 网络单播 (跨主机)
 * </ul>
 */
public final class AeronChannel {

    public enum Protocol {IPC, UDP}

    private final Protocol protocol;
    private final String uri;

    private AeronChannel(Protocol protocol, String uri) {
        this.protocol = protocol;
        this.uri = uri;
    }

    /**
     * 同主机进程间通信, 使用共享内存 MediaDriver.
     *
     * @return AeronChannel: {@code aeron:ipc}
     */
    public static AeronChannel ipc() {
        return new AeronChannel(Protocol.IPC, "aeron:ipc");
    }

    /**
     * 跨主机 UDP 单播.
     *
     * @param host 目标主机地址
     * @param port 目标端口
     * @return AeronChannel: {@code aeron:udp?endpoint=host:port}
     */
    public static AeronChannel udp(@Nonnull String host, int port) {
        nonEmpty(host, "host");
        if (port <= 0 || port > 65_535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
        return new AeronChannel(Protocol.UDP, "aeron:udp?endpoint=" + host + ":" + port);
    }

    /**
     * 跨主机 UDP 多目的地 (MDC) 发布方, 动态控制模式: 发布方持有控制端点, 订阅方主动加入.
     *
     * @return {@code aeron:udp?control=host:port|control-mode=dynamic}
     */
    public static AeronChannel udpMdcPublication(@Nonnull String controlHost, int controlPort) {
        nonEmpty(controlHost, "controlHost");
        validatePort(controlPort);
        return new AeronChannel(Protocol.UDP,
            "aeron:udp?control=" + controlHost + ":" + controlPort + "|control-mode=dynamic");
    }

    /**
     * 加入 {@link #udpMdcPublication} 的订阅方.
     *
     * @param localPort 本地接收端口, 0 表示由系统分配
     * @return {@code aeron:udp?endpoint=localHost:localPort|control=controlHost:controlPort|control-mode=dynamic}
     */
    public static AeronChannel udpMdcSubscription(@Nonnull String localHost, int localPort,
                                                  @Nonnull String controlHost, int controlPort) {
        nonEmpty(localHost, "localHost");
        nonEmpty(controlHost, "controlHost");
        if (localPort < 0 || localPort > 65_535)
            throw new IllegalArgumentException("localPort must be between 0 and 65535");
        validatePort(controlPort);
        return new AeronChannel(Protocol.UDP, "aeron:udp?endpoint=" + localHost + ":" + localPort
                                              + "|control=" + controlHost + ":" + controlPort
                                              + "|control-mode=dynamic");
    }

    /**
     * 追加一个 URI 参数, 例如 {@code term-length}、{@code linger}.
     *
     * @return 新的通道, 原对象不变
     */
    public AeronChannel with(@Nonnull String key, @Nonnull String value) {
        nonEmpty(key, "key");
        nonEmpty(value, "value");
        return new AeronChannel(protocol, uri + (uri.indexOf('?') < 0 ? "?" : "|") + key + "=" + value);
    }

    /**
     * 同一通道的 spy 订阅: 在发布方本机直接读发布缓冲, 不参与发布方的流控, 慢的 spy 不拖住其他订阅方.
     *
     * @return {@code aeron-spy:} + 本通道 URI
     */
    public AeronChannel spy() {
        return new AeronChannel(protocol, "aeron-spy:" + uri);
    }

    public Protocol protocol() {
        return protocol;
    }

    /**
     * 返回完整 Aeron channel URI, 可直接传入 {@code Aeron.addPublication()} 等方法.
     */
    public String uri() {
        return uri;
    }

    @Override
    public String toString() {
        return uri;
    }

    private static void validatePort(int port) {
        if (port <= 0 || port > 65_535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
    }

}
