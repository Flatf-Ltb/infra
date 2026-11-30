package io.flatf.infra.transport.aeron;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 驱动消失与恢复 (属主 2026-11-30: 驱动消失时不结束进程, 驱动恢复后自动重连)。
 *
 * <p>Aeron 默认的客户端错误处理在驱动超时时调用 {@code Runtime.exit(-1)}; 若仍是默认处理, 本测试所在的 JVM 会被结束,
 * 测试以"forked VM terminated"失败。
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class AeronDriverLossTest {

    private static final long DRIVER_TIMEOUT_MS = 2_000L;

    private static final int STREAM_ID = 4_242;

    @TempDir
    Path temp;

    @Test
    void theProcessSurvivesADriverLossAndBothSidesReconnectWhenTheDriverIsBack() throws Exception {
        Path dir = temp.resolve("aeron");
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        AeronMediaDriver driver = AeronMediaDriver.launch(AeronMediaDriver.Options.of(dir));
        AeronConfig cfg = AeronConfig.create(AeronChannel.ipc(), STREAM_ID)
            .withAeronDirectory(driver.aeronDirectory())
            .withDriverTimeoutMs(DRIVER_TIMEOUT_MS)
            .withPublishRetryCount(1_000);
        try (AeronSubscriber subscriber = cfg.createSubscriber(new int[]{STREAM_ID},
            (stream, body) -> received.add(new String(body, StandardCharsets.UTF_8)));
             AeronPublisher<String> publisher = cfg.createPublisher(s -> s.getBytes(StandardCharsets.UTF_8))) {
            Thread loop = Thread.ofPlatform().daemon(true).name("test-subscriber").start(subscriber::subscribe);
            await(publisher::isConnected, "first connection");
            assertEquals(AeronOfferStatus.OK, publisher.tryPublish("before"));
            assertEquals("before", received.poll(10, TimeUnit.SECONDS));

            driver.close();
            await(publisher::isClientLost, "publisher noticing the driver loss");
            await(subscriber::isClientLost, "subscriber noticing the driver loss");
            assertFalse(publisher.isConnected());
            assertNotEquals(AeronOfferStatus.OK, publisher.tryPublish("while-lost"));
            // 驱动不在时不阻塞、不重连
            long started = System.nanoTime();
            assertFalse(publisher.reconnectIfLost());
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1));
            assertTrue(loop.isAlive(), "the subscriber loop must keep running while the driver is gone");

            driver = relaunch(dir);
            await(publisher::reconnectIfLost, "publisher reconnecting");
            await(publisher::isConnected, "the subscriber reconnecting by itself");
            assertEquals(AeronOfferStatus.OK, publisher.tryPublish("after"));
            assertEquals("after", received.poll(10, TimeUnit.SECONDS));
            assertTrue(publisher.clientErrors() > 0, "the driver loss must be counted, not hidden");
        } finally {
            driver.close();
        }
    }

    /**
     * 驱动崩溃 (进程被强杀, 没有正常关闭的通知): 客户端靠心跳超时发现, 同样不结束本进程; 在同一目录上重新起驱动后两端恢复
     */
    @Test
    void aKilledDriverProcessIsDetectedByTimeoutAndBothSidesReconnect() throws Exception {
        // 不用 @TempDir: Windows 上被强杀的驱动留下的文件可能一时删不掉, 那只是清理问题, 不该让用例失败
        Path root = Files.createTempDirectory("aeron-driver-killed");
        Path dir = root.resolve("aeron");
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        Process driver = startDriverProcess(dir);
        try {
            awaitDriver(dir, driver);
            AeronConfig cfg = AeronConfig.create(AeronChannel.ipc(), STREAM_ID)
                .withAeronDirectory(dir.toAbsolutePath().toString())
                .withDriverTimeoutMs(DRIVER_TIMEOUT_MS)
                .withPublishRetryCount(1_000);
            try (AeronSubscriber subscriber = cfg.createSubscriber(new int[]{STREAM_ID},
                (stream, body) -> received.add(new String(body, StandardCharsets.UTF_8)));
                 AeronPublisher<String> publisher = cfg.createPublisher(s -> s.getBytes(StandardCharsets.UTF_8))) {
                Thread.ofPlatform().daemon(true).name("test-subscriber-killed").start(subscriber::subscribe);
                await(publisher::isConnected, "first connection");
                assertEquals(AeronOfferStatus.OK, publisher.tryPublish("before"));
                assertEquals("before", received.poll(10, TimeUnit.SECONDS));

                driver.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
                await(publisher::isClientLost, "publisher noticing the killed driver");
                await(subscriber::isClientLost, "subscriber noticing the killed driver");
                // 崩溃的驱动留下的目录在 Aeron 的驱动超时 (10 秒) 内仍算活着, 新驱动在此之前起不来, 重连也不应进行
                // 此时的重连尝试会连向死驱动、等到超时; 它进行中发送必须立即返回 (不能被重连占住的锁卡住)
                Thread attempt = Thread.ofPlatform().start(publisher::reconnectIfLost);
                Thread.sleep(200L);
                long sendStarted = System.nanoTime();
                assertNotEquals(AeronOfferStatus.OK, publisher.tryPublish("while-stale"));
                assertTrue(System.nanoTime() - sendStarted < TimeUnit.MILLISECONDS.toNanos(500),
                    "a send blocked behind a reconnect attempt");
                attempt.join(TimeUnit.SECONDS.toMillis(30));
                assertTrue(publisher.isClientLost(), "no reconnect may succeed against a dead driver");
                await(() -> !AeronMediaDriver.isActive(dir), "the dead driver's directory to go stale");

                driver = startDriverProcess(dir);
                awaitDriver(dir, driver);
                await(publisher::reconnectIfLost, "publisher reconnecting");
                await(publisher::isConnected, "the subscriber reconnecting by itself");
                assertEquals(AeronOfferStatus.OK, publisher.tryPublish("after"));
                assertEquals("after", received.poll(10, TimeUnit.SECONDS));
            }
        } finally {
            driver.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            deleteQuietly(root);
        }
    }

    private static void deleteQuietly(Path root) {
        try (var paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (IOException ignored) {
            // 清理失败不影响用例结论
        }
    }

    /**
     * 在同一目录上重新起驱动。客户端发现驱动消失后约 1 秒内才释放对旧文件的映射 (Windows 上不释放就删不掉旧目录), 所以起不来时
     * 稍后重试, 最多 15 秒
     */
    private static AeronMediaDriver relaunch(Path dir) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (true) {
            try {
                return AeronMediaDriver.launch(AeronMediaDriver.Options.of(dir));
            } catch (Exception e) {
                // Aeron 把 AccessDeniedException 等受检异常原样抛出, 不包装
                if (System.nanoTime() > deadline)
                    throw new IllegalStateException("the driver did not restart on " + dir, e);
                Thread.sleep(200L);
            }
        }
    }

    private static Process startDriverProcess(Path dir) throws IOException {
        String java = ProcessHandle.current().info().command().orElse("java");
        List<String> command = new ArrayList<>();
        command.add(java);
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments())
            if (!arg.startsWith("-javaagent") && !arg.contains("jdwp"))
                command.add(arg);
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), MediaDriverLoader.class.getName(),
            "--dir=" + dir.toAbsolutePath()));
        return new ProcessBuilder(command).redirectErrorStream(true)
            .redirectOutput(dir.resolveSibling(dir.getFileName() + "-driver.log").toFile()).start();
    }

    private static void awaitDriver(Path dir, Process driver) throws InterruptedException {
        await(() -> AeronMediaDriver.isActive(dir) || !driver.isAlive(), "driver process");
        assertTrue(driver.isAlive(), "the driver process exited");
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline)
                throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(50L);
        }
    }
}
