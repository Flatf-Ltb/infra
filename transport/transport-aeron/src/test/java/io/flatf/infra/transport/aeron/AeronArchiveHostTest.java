package io.flatf.infra.transport.aeron;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 独立 Archive (挂在已有驱动上, 与驱动不同生命周期; PLAN_通信统一Aeron 第 3 步).
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class AeronArchiveHostTest {

    private static final int STREAM = 42001;

    @TempDir
    Path temp;

    /**
     * 每个发布 session 一段录制, 都能列出并完整回放
     */
    @Test
    void recordsEverySessionOnAnExistingDriverAndListsThem() throws Exception {
        try (AeronMediaDriver driver = AeronMediaDriver.launch(AeronMediaDriver.Options.of(temp.resolve("aeron")));
             AeronArchiveHost host = AeronArchiveHost.launch(driver.aeronDirectory(), temp.resolve("archive"), 7L);
             AeronArchiveClient archive = AeronArchiveClient.connect(driver.aeronDirectory())) {
            AeronChannel channel = AeronChannel.ipc();
            long subscriptionId = archive.startLocalRecording(channel, STREAM);
            List<String> first = publish(driver.aeronDirectory(), archive, "a", 20);
            List<String> second = publish(driver.aeronDirectory(), archive, "b", 30);
            archive.stopRecording(subscriptionId);

            List<AeronArchiveClient.Recording> recordings = archive.listRecordings(channel, STREAM);
            assertEquals(2, recordings.size());
            assertEquals(recordings.get(1), archive.findLastRecording(channel, STREAM));
            assertEquals(first, replay(archive, recordings.get(0)));
            assertEquals(second, replay(archive, recordings.get(1)));
            assertEquals(7L, host.archiveId());
        }
    }

    /**
     * 录制中途停掉 Archive, 发布方与订阅方之间的通道照常工作, 一条不少
     */
    @Test
    void closingTheArchiveDoesNotInterruptTheChannel() throws Exception {
        try (AeronMediaDriver driver = AeronMediaDriver.launch(AeronMediaDriver.Options.of(temp.resolve("aeron")))) {
            String dir = driver.aeronDirectory();
            AeronArchiveHost host = AeronArchiveHost.launch(dir, temp.resolve("archive"), 1L);
            AeronArchiveClient archive = AeronArchiveClient.connect(dir);
            archive.startLocalRecording(AeronChannel.ipc(), STREAM);
            List<String> received = new CopyOnWriteArrayList<>();
            AeronConfig cfg = AeronConfig.create(AeronChannel.ipc(), STREAM).withAeronDirectory(dir)
                .withPublishRetryCount(10_000);
            try (AeronSubscriber subscriber = cfg.createSubscriber(new int[]{STREAM},
                (s, bytes) -> received.add(new String(bytes, StandardCharsets.UTF_8)));
                 AeronPublisher<String> publisher = cfg.createPublisher(s -> s.getBytes(StandardCharsets.UTF_8))) {
                Thread poller = new Thread(subscriber);
                poller.start();
                await(() -> subscriber.isConnected() && publisher.isConnected());
                for (int i = 0; i < 50; i++)
                    assertEquals(AeronOfferStatus.OK, publisher.tryPublish("m" + i));
                archive.close();
                host.close();
                for (int i = 50; i < 100; i++)
                    assertEquals(AeronOfferStatus.OK, publisher.tryPublish("m" + i));
                await(() -> received.size() == 100);
                for (int i = 0; i < 100; i++)
                    assertEquals("m" + i, received.get(i));
                subscriber.closeIgnoreException();
                poller.join(3_000);
            }
        }
    }

    private static List<String> publish(String dir, AeronArchiveClient archive, String prefix, int count)
        throws Exception {
        List<String> sent = new ArrayList<>();
        try (AeronPublisher<String> publisher = AeronConfig.create(AeronChannel.ipc(), STREAM).withAeronDirectory(dir)
            .withPublishRetryCount(10_000).createPublisher(s -> s.getBytes(StandardCharsets.UTF_8))) {
            await(publisher::isConnected);
            for (int i = 0; i < count; i++) {
                String msg = prefix + i;
                assertEquals(AeronOfferStatus.OK, publisher.tryPublish(msg));
                sent.add(msg);
            }
            archive.awaitRecordedPosition(publisher.sessionId(), publisher.position(), Duration.ofSeconds(10));
        }
        return sent;
    }

    private static List<String> replay(AeronArchiveClient archive, AeronArchiveClient.Recording recording)
        throws Exception {
        List<String> out = new ArrayList<>();
        // 发布方关闭后录制随之结束, 等它出现结束位置
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (archive.stopPosition(recording.recordingId()) < 0) {
            assertTrue(System.nanoTime() < deadline, "recording never stopped");
            Thread.sleep(10);
        }
        archive.replay(recording, 49100, b -> out.add(new String(b, StandardCharsets.UTF_8)), Duration.ofSeconds(10));
        return out;
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline)
                throw new AssertionError("timed out");
            Thread.sleep(10);
        }
    }
}
