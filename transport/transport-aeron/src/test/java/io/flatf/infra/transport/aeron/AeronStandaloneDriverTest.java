package io.flatf.infra.transport.aeron;

import io.aeron.driver.ThreadingMode;
import io.aeron.exceptions.AeronException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.net.DatagramSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 独立驱动 (固定目录) 上的跨进程通信、连接回调、offer 状态码、MDC 与 spy、Archive 录制回放 (PLAN_通信统一Aeron 第 1 步).
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class AeronStandaloneDriverTest {

    @TempDir
    Path temp;

    @Test
    void optionsDefaultToSharedThreadingAndAnIdleStrategyThatYieldsTheCpu() {
        var options = AeronMediaDriver.Options.of(temp.resolve("aeron"));
        assertEquals(ThreadingMode.SHARED, options.threadingMode());
        assertEquals(AeronMediaDriver.IdleMode.BACKOFF, options.idleMode());
        assertEquals(null, options.archiveDirectory());
    }

    @Test
    void channelUrisCarryParametersSpyAndDynamicMdc() {
        assertEquals("aeron:ipc?term-length=65536", AeronChannel.ipc().with("term-length", "65536").uri());
        assertEquals("aeron:ipc?term-length=65536|linger=0",
            AeronChannel.ipc().with("term-length", "65536").with("linger", "0").uri());
        assertEquals("aeron:udp?control=127.0.0.1:40456|control-mode=dynamic",
            AeronChannel.udpMdcPublication("127.0.0.1", 40456).uri());
        assertEquals("aeron:udp?endpoint=127.0.0.1:0|control=127.0.0.1:40456|control-mode=dynamic",
            AeronChannel.udpMdcSubscription("127.0.0.1", 0, "127.0.0.1", 40456).uri());
        assertEquals("aeron-spy:aeron:udp?control=127.0.0.1:40456|control-mode=dynamic",
            AeronChannel.udpMdcPublication("127.0.0.1", 40456).spy().uri());
        assertEquals(AeronChannel.Protocol.UDP, AeronChannel.udpMdcPublication("127.0.0.1", 40456).spy().protocol());
    }

    @Test
    void aSecondDriverOnTheSameActiveDirectoryIsRefused() {
        var options = AeronMediaDriver.Options.of(temp.resolve("aeron"));
        try (AeronMediaDriver ignored = AeronMediaDriver.launch(options)) {
            assertThrows(AeronException.class, () -> AeronMediaDriver.launch(options).close());
        }
    }

    /**
     * 第 5 步: 启动脚本据此决定要不要起驱动 ({@code MediaDriverLoader --if-absent=true}); 驱动正常关闭后目录不再算活着
     */
    @Test
    void isActiveReportsWhetherALiveDriverOwnsTheDirectory() {
        Path dir = temp.resolve("aeron");
        assertFalse(AeronMediaDriver.isActive(dir));
        try (AeronMediaDriver ignored = AeronMediaDriver.launch(AeronMediaDriver.Options.of(dir))) {
            assertTrue(AeronMediaDriver.isActive(dir));
        }
        assertFalse(AeronMediaDriver.isActive(dir));
    }

    /**
     * 两个独立 JVM 经同一个固定目录的驱动 IPC 往返; 订阅方看到对端的镜像出现, 对端退出后看到镜像消失
     */
    @Test
    void twoJvmsTalkOverIpcThroughOneStandaloneDriverAndImagesAreReported() throws Exception {
        int toEcho = 41001;
        int fromEcho = 41002;
        int count = 100;
        try (AeronMediaDriver driver = AeronMediaDriver.launch(AeronMediaDriver.Options.of(temp.resolve("aeron")))) {
            String dir = driver.aeronDirectory();
            List<String> received = new CopyOnWriteArrayList<>();
            List<String> images = new CopyOnWriteArrayList<>();
            AeronImageListener listener = new AeronImageListener() {
                @Override
                public void onImageAvailable(int streamId, int sessionId, String sourceIdentity) {
                    images.add("+" + streamId);
                }

                @Override
                public void onImageUnavailable(int streamId, int sessionId, String sourceIdentity) {
                    images.add("-" + streamId);
                }
            };
            AeronConfig in = AeronConfig.create(AeronChannel.ipc(), fromEcho).withAeronDirectory(dir)
                .withImageListener(listener);
            AeronConfig out = AeronConfig.create(AeronChannel.ipc(), toEcho).withAeronDirectory(dir)
                .withPublishRetryCount(10_000);
            try (AeronSubscriber subscriber = in.createSubscriber(new int[]{fromEcho},
                (streamId, bytes) -> received.add(new String(bytes, StandardCharsets.UTF_8)));
                 AeronPublisher<String> publisher = out.createPublisher(s -> s.getBytes(StandardCharsets.UTF_8))) {
                Thread poller = new Thread(subscriber, "test-subscriber");
                poller.start();
                Process echo = startEcho(dir, toEcho, fromEcho, count);
                try {
                    await(publisher::isConnected, "echo process subscribed to " + toEcho);
                    await(() -> images.contains("+" + fromEcho), "image of the echo publication available");
                    List<String> sent = new ArrayList<>();
                    for (int i = 0; i < count; i++) {
                        String msg = "msg-" + i;
                        assertEquals(AeronOfferStatus.OK, publisher.tryPublish(msg));
                        sent.add(msg);
                    }
                    await(() -> received.size() == count, "all echoed messages received");
                    assertEquals(sent, received);
                    assertTrue(echo.waitFor(30, TimeUnit.SECONDS), "echo process exits");
                    assertEquals(0, echo.exitValue());
                    await(() -> images.contains("-" + fromEcho), "image unavailable after the echo process exits");
                } finally {
                    echo.destroyForcibly();
                }
                subscriber.closeIgnoreException();
                poller.join(3_000);
            }
        }
    }

    @Test
    void offerReportsEachStatusInsteadOfClaimingSuccess() throws Exception {
        int stream = 41011;
        try (AeronMediaDriver driver = AeronMediaDriver.launch(AeronMediaDriver.Options.of(temp.resolve("aeron")))) {
            AeronChannel small = AeronChannel.ipc().with("term-length", "65536");
            AeronConfig cfg = AeronConfig.create(small, stream).withAeronDirectory(driver.aeronDirectory())
                .withPublishRetryCount(1);
            byte[] payload = new byte[1024];
            AeronPublisher<byte[]> publisher = cfg.createPublisher(b -> b);
            assertEquals(AeronOfferStatus.NOT_CONNECTED, publisher.tryPublish(payload));
            assertEquals(AeronOfferStatus.NOT_CONNECTED, publisher.tryPublish(payload, 1));
            assertThrows(IllegalArgumentException.class, () -> publisher.tryPublish(payload, 0));
            // 订阅了但从不 poll: 写满一个 term 之后是背压
            try (AeronSubscriber idle = cfg.createSubscriber(new int[]{stream}, (s, b) -> {
            })) {
                await(publisher::isConnected, "subscriber connected");
                assertEquals(AeronOfferStatus.OK, publisher.tryPublish(payload));
                AeronOfferStatus last = AeronOfferStatus.OK;
                for (int i = 0; i < 1_000 && last == AeronOfferStatus.OK; i++)
                    last = publisher.tryPublish(payload);
                assertEquals(AeronOfferStatus.BACK_PRESSURED, last);
            }
            publisher.close();
            assertEquals(AeronOfferStatus.CLOSED, publisher.tryPublish(payload));
        }
    }

    /**
     * 动态 MDC: 发布方持有控制端点, 两个订阅方主动加入都收到; spy 不参与流控也看到同一条消息
     */
    @Test
    void dynamicMdcDeliversToEverySubscriberAndASpy() throws Exception {
        int stream = 41021;
        int controlPort;
        try (DatagramSocket socket = new DatagramSocket(0)) {
            controlPort = socket.getLocalPort();
        }
        try (AeronMediaDriver driver = AeronMediaDriver.launch(AeronMediaDriver.Options.of(temp.resolve("aeron")))) {
            String dir = driver.aeronDirectory();
            AeronChannel pubChannel = AeronChannel.udpMdcPublication("127.0.0.1", controlPort);
            AeronChannel subChannel = AeronChannel.udpMdcSubscription("127.0.0.1", 0, "127.0.0.1", controlPort);
            List<String> a = new CopyOnWriteArrayList<>();
            List<String> b = new CopyOnWriteArrayList<>();
            List<String> spy = new CopyOnWriteArrayList<>();
            try (AeronPublisher<String> publisher = AeronConfig.create(pubChannel, stream).withAeronDirectory(dir)
                .withPublishRetryCount(10_000).createPublisher(s -> s.getBytes(StandardCharsets.UTF_8));
                 AeronSubscriber subA = subscriber(subChannel, stream, dir, a);
                 AeronSubscriber subB = subscriber(subChannel, stream, dir, b);
                 AeronSubscriber subSpy = subscriber(pubChannel.spy(), stream, dir, spy)) {
                List<Thread> pollers = List.of(new Thread(subA), new Thread(subB), new Thread(subSpy));
                pollers.forEach(Thread::start);
                await(() -> subA.isConnected() && subB.isConnected() && subSpy.isConnected(), "all three connected");
                assertEquals(AeronOfferStatus.OK, publisher.tryPublish("mdc"));
                await(() -> a.size() == 1 && b.size() == 1 && spy.size() == 1, "every subscriber received");
                assertEquals(List.of("mdc"), a);
                assertEquals(List.of("mdc"), b);
                assertEquals(List.of("mdc"), spy);
                for (AeronSubscriber s : List.of(subA, subB, subSpy))
                    s.closeIgnoreException();
                for (Thread t : pollers)
                    t.join(3_000);
            }
        }
    }

    @Test
    void archiveRecordsAStreamAndReplaysTheSameBytes() throws Exception {
        int stream = 41031;
        var options = AeronMediaDriver.Options.of(temp.resolve("aeron")).withArchive(temp.resolve("archive"));
        try (AeronMediaDriver driver = AeronMediaDriver.launch(options);
             AeronArchiveClient archive = AeronArchiveClient.connect(driver.aeronDirectory())) {
            AeronChannel channel = AeronChannel.ipc();
            long subscriptionId = archive.startLocalRecording(channel, stream);
            List<byte[]> sent = new ArrayList<>();
            try (AeronPublisher<byte[]> publisher = AeronConfig.create(channel, stream)
                .withAeronDirectory(driver.aeronDirectory()).withPublishRetryCount(10_000).createPublisher(x -> x)) {
                // 录制订阅本身就是一个订阅方, 没有别的订阅方时发布也已连接
                await(publisher::isConnected, "recording subscribed");
                for (int i = 0; i < 200; i++) {
                    byte[] msg = ("{\"seq\":" + i + ",\"pad\":\"" + "x".repeat(i % 37) + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
                    assertEquals(AeronOfferStatus.OK, publisher.tryPublish(msg));
                    sent.add(msg);
                }
                archive.awaitRecordedPosition(publisher.sessionId(), publisher.position(), Duration.ofSeconds(10));
            }
            archive.stopRecording(subscriptionId);

            AeronArchiveClient.Recording recording = archive.findLastRecording(channel, stream);
            assertNotEquals(null, recording);
            List<byte[]> replayed = Collections.synchronizedList(new ArrayList<>());
            int n = archive.replay(recording, 49031, replayed::add, Duration.ofSeconds(10));
            assertEquals(sent.size(), n);
            for (int i = 0; i < sent.size(); i++)
                assertEquals(new String(sent.get(i), StandardCharsets.UTF_8),
                    new String(replayed.get(i), StandardCharsets.UTF_8), "message " + i);
        }
    }

    /**
     * 空闲的驱动 (默认 SHARED + 退避) 不占满一个核 (KI-098: 本机曾因忙等线程卡死)
     */
    @Test
    void anIdleDriverDoesNotSpinACore() throws Exception {
        try (AeronMediaDriver ignored = AeronMediaDriver.launch(AeronMediaDriver.Options.of(temp.resolve("aeron")))) {
            Thread.sleep(500);
            ThreadMXBean threads = ManagementFactory.getThreadMXBean();
            long cpuBefore = totalCpuNanos(threads);
            long wallBefore = System.nanoTime();
            Thread.sleep(2_000);
            double cores = (double) (totalCpuNanos(threads) - cpuBefore) / (System.nanoTime() - wallBefore);
            assertTrue(cores < 0.3, "idle driver used " + cores + " cores");
        }
    }

    private static long totalCpuNanos(ThreadMXBean threads) {
        long sum = 0;
        for (long id : threads.getAllThreadIds()) {
            long t = threads.getThreadCpuTime(id);
            if (t > 0)
                sum += t;
        }
        return sum;
    }

    private static AeronSubscriber subscriber(AeronChannel channel, int stream, String dir, List<String> sink) {
        return AeronConfig.create(channel, stream).withAeronDirectory(dir).createSubscriber(new int[]{stream},
            (s, bytes) -> sink.add(new String(bytes, StandardCharsets.UTF_8)));
    }

    private static Process startEcho(String dir, int in, int out, int count) throws Exception {
        String java = ProcessHandle.current().info().command().orElse("java");
        List<String> command = new ArrayList<>();
        command.add(java);
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments())
            if (!arg.startsWith("-javaagent") && !arg.contains("jdwp"))
                command.add(arg);
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), AeronEchoProcess.class.getName(), dir,
            Integer.toString(in), Integer.toString(out), Integer.toString(count)));
        return new ProcessBuilder(command).redirectErrorStream(true)
            .redirectOutput(new File(dir).toPath().resolveSibling("echo.log").toFile()).start();
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline)
                throw new AssertionError("timed out waiting for: " + what);
            Thread.sleep(10);
        }
    }
}
