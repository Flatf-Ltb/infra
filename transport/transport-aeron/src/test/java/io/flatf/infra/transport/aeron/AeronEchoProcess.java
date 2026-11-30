package io.flatf.infra.transport.aeron;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 第二个 JVM: 连接同一个独立驱动, 把 {@code inStream} 上收到的每条消息原样发到 {@code outStream}, 收满后正常退出.
 *
 * <p>参数: {@code aeronDir inStream outStream count}. 退出码 0 成功, 1 超时, 2 发送失败.
 */
public final class AeronEchoProcess {

    private AeronEchoProcess() {
    }

    public static void main(String[] args) throws Exception {
        String dir = args[0];
        int inStream = Integer.parseInt(args[1]);
        int outStream = Integer.parseInt(args[2]);
        int count = Integer.parseInt(args[3]);
        // linger=0: 退出后对端立刻看到镜像消失, 不等默认的 5 秒
        AeronConfig out = AeronConfig.create(AeronChannel.ipc().with("linger", "0"), outStream)
            .withAeronDirectory(dir).withPublishRetryCount(10_000);
        AeronConfig in = AeronConfig.create(AeronChannel.ipc(), inStream).withAeronDirectory(dir);
        CountDownLatch done = new CountDownLatch(count);
        int code = 0;
        try (AeronPublisher<byte[]> publisher = out.createPublisher(bytes -> bytes);
             AeronSubscriber subscriber = in.createSubscriber(new int[]{inStream}, (streamId, bytes) -> {
                 if (publisher.tryPublish(bytes) != AeronOfferStatus.OK)
                     System.exit(2);
                 done.countDown();
             })) {
            Thread poller = new Thread(subscriber, "echo-subscriber");
            poller.start();
            if (!done.await(30, TimeUnit.SECONDS))
                code = 1;
            subscriber.closeIgnoreException();
            poller.join(3_000);
        }
        System.exit(code);
    }
}
