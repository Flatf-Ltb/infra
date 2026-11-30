package io.flatf.infra.transport.aeron;

import io.aeron.Aeron;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.codecs.SourceLocation;
import io.aeron.archive.status.RecordingPos;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.CloseHelper;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.status.CountersReader;
import org.slf4j.Logger;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static io.flatf.common.lang.Validator.nonEmpty;
import static io.flatf.common.lang.Validator.nonNull;
import static io.flatf.common.log4j2.Log4j2LoggerFactory.getLogger;

/**
 * 本机 Archive 的客户端: 开始 / 停止本地录制, 等录制追上发布位置, 查找录制, 把一段已停止的录制完整回放出来.
 *
 * <p>连接 {@link AeronMediaDriver} 带起的 Archive (本机控制通道 {@link AeronMediaDriver#ARCHIVE_CONTROL_CHANNEL})。
 * 只搬字节, 不认识消息编码: 录下的就是通道字节, 解码由调用方按录制时的协议版本选择 (PLAN_通信统一Aeron §3.4)。
 * 不是线程安全的, 一个线程使用。
 */
public final class AeronArchiveClient implements AutoCloseable {

    private static final Logger log = getLogger(AeronArchiveClient.class);

    private static final int FRAGMENT_LIMIT = 64;

    /**
     * 一段录制
     *
     * @param stopPosition 录制仍在进行时为 {@link AeronArchive#NULL_POSITION}
     * @param startTimestamp 开始时间 (epoch 毫秒)
     */
    public record Recording(long recordingId, long startPosition, long stopPosition, int sessionId, int streamId,
                            String channel, long startTimestamp) {
    }

    private final Aeron aeron;

    private final AeronArchive archive;

    private AeronArchiveClient(Aeron aeron, AeronArchive archive) {
        this.aeron = aeron;
        this.archive = archive;
    }

    /**
     * @param aeronDirectory 带 Archive 的 {@link AeronMediaDriver} 的目录
     */
    public static AeronArchiveClient connect(@Nonnull String aeronDirectory) {
        nonEmpty(aeronDirectory, "aeronDirectory");
        Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(aeronDirectory));
        try {
            AeronArchive archive = AeronArchive.connect(new AeronArchive.Context()
                .aeron(aeron)
                .controlRequestChannel(AeronMediaDriver.ARCHIVE_CONTROL_CHANNEL)
                .controlResponseChannel(AeronMediaDriver.ARCHIVE_CONTROL_CHANNEL));
            log.info("AERON_ARCHIVE CLIENT_CONNECTED dir={} archiveId={}", aeronDirectory, archive.archiveId());
            return new AeronArchiveClient(aeron, archive);
        } catch (RuntimeException e) {
            CloseHelper.quietClose(aeron);
            throw e;
        }
    }

    /**
     * 在本机录制该通道与流 ({@link SourceLocation#LOCAL}): 之后在这台机器上发布到它的每个 session 都被录下。
     *
     * @return 录制订阅的 id, 交给 {@link #stopRecording}
     */
    public long startLocalRecording(@Nonnull AeronChannel channel, int streamId) {
        nonNull(channel, "channel");
        long subscriptionId = archive.startRecording(channel.uri(), streamId, SourceLocation.LOCAL);
        log.info("AERON_ARCHIVE RECORDING_STARTED channel={} streamId={} subscriptionId={}", channel, streamId,
            subscriptionId);
        return subscriptionId;
    }

    public void stopRecording(long subscriptionId) {
        archive.stopRecording(subscriptionId);
        log.info("AERON_ARCHIVE RECORDING_STOPPED subscriptionId={}", subscriptionId);
    }

    /**
     * 等该 session 的录制位置追上 {@code position} (例如停止录制前, 等发布方已发出的都落盘)。
     *
     * @throws TimeoutException 超时仍未追上, 或在超时内没有找到该 session 的录制
     */
    public void awaitRecordedPosition(int sessionId, long position, @Nonnull Duration timeout)
        throws TimeoutException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        CountersReader counters = aeron.countersReader();
        IdleStrategy idle = newIdleStrategy();
        int counterId = CountersReader.NULL_COUNTER_ID;
        while (true) {
            if (counterId == CountersReader.NULL_COUNTER_ID)
                counterId = RecordingPos.findCounterIdBySession(counters, sessionId, archive.archiveId());
            if (counterId != CountersReader.NULL_COUNTER_ID && counters.getCounterValue(counterId) >= position)
                return;
            if (System.nanoTime() > deadline)
                throw new TimeoutException("recording of sessionId=" + sessionId + " did not reach position="
                                           + position + " within " + timeout + " (counterId=" + counterId + ")");
            if (Thread.interrupted())
                throw new InterruptedException();
            idle.idle();
        }
    }

    /**
     * @return 该通道与流最近的一段录制, 没有时为 null
     */
    @Nullable
    public Recording findLastRecording(@Nonnull AeronChannel channel, int streamId) {
        // 2026-11-30 第 3 步: 改为取 listRecordings 的最后一段, 原实现 (只保留最后一条) 按规矩注释保留:
        // nonNull(channel, "channel");
        // Recording[] last = new Recording[1];
        // archive.listRecordingsForUri(0, Integer.MAX_VALUE, channel.uri(), streamId,
        //     (controlSessionId, correlationId, recordingId, startTimestamp, stopTimestamp, startPosition,
        //      stopPosition, initialTermId, segmentFileLength, termBufferLength, mtuLength, sessionId, recStreamId,
        //      strippedChannel, originalChannel, sourceIdentity) ->
        //         last[0] = new Recording(recordingId, startPosition, stopPosition, sessionId, recStreamId,
        //             originalChannel));
        // return last[0];
        List<Recording> recordings = listRecordings(channel, streamId);
        return recordings.isEmpty() ? null : recordings.getLast();
    }

    /**
     * @return 该通道与流的全部录制, 按 recordingId 升序; 每个发布 session 一段
     */
    public List<Recording> listRecordings(@Nonnull AeronChannel channel, int streamId) {
        nonNull(channel, "channel");
        List<Recording> recordings = new ArrayList<>();
        archive.listRecordingsForUri(0, Integer.MAX_VALUE, channel.uri(), streamId,
            (controlSessionId, correlationId, recordingId, startTimestamp, stopTimestamp, startPosition,
             stopPosition, initialTermId, segmentFileLength, termBufferLength, mtuLength, sessionId, recStreamId,
             strippedChannel, originalChannel, sourceIdentity) ->
                recordings.add(new Recording(recordingId, startPosition, stopPosition, sessionId, recStreamId,
                    originalChannel, startTimestamp)));
        return recordings;
    }

    /**
     * @return 录制的结束位置, 仍在录制时为 {@link AeronArchive#NULL_POSITION}
     */
    public long stopPosition(long recordingId) {
        return archive.getStopPosition(recordingId);
    }

    /**
     * 把一段已停止的录制从头到尾回放到本机 IPC 的 {@code replayStreamId}, 每条消息 (已重组分片) 复制成 byte[] 交给
     * {@code consumer}; 回放完成后返回。
     *
     * @return 回放出的消息条数
     * @throws IllegalStateException 录制仍在进行
     * @throws TimeoutException      超时仍未回放到录制的结束位置
     */
    public int replay(@Nonnull Recording recording, int replayStreamId, @Nonnull Consumer<byte[]> consumer,
                      @Nonnull Duration timeout) throws TimeoutException, InterruptedException {
        nonNull(recording, "recording");
        nonNull(consumer, "consumer");
        long stopPosition = archive.getStopPosition(recording.recordingId());
        if (stopPosition == AeronArchive.NULL_POSITION)
            throw new IllegalStateException("recordingId=" + recording.recordingId() + " is still recording");
        long length = stopPosition - recording.startPosition();
        int[] count = new int[1];
        if (length == 0)
            return 0;
        FragmentHandler handler = new FragmentAssembler((buffer, offset, len, header) -> {
            byte[] bytes = new byte[len];
            buffer.getBytes(offset, bytes);
            consumer.accept(bytes);
            count[0]++;
        });
        long deadline = System.nanoTime() + timeout.toNanos();
        IdleStrategy idle = newIdleStrategy();
        try (Subscription subscription = archive.replay(recording.recordingId(), recording.startPosition(), length,
            AeronChannel.ipc().uri(), replayStreamId)) {
            while (true) {
                int work = subscription.poll(handler, FRAGMENT_LIMIT);
                if (subscription.imageCount() > 0 && subscription.imageAtIndex(0).position() >= stopPosition)
                    break;
                if (System.nanoTime() > deadline)
                    throw new TimeoutException("replay of recordingId=" + recording.recordingId()
                                               + " did not reach stopPosition=" + stopPosition + " within " + timeout
                                               + " (messages=" + count[0] + ")");
                if (Thread.interrupted())
                    throw new InterruptedException();
                idle.idle(work);
            }
        }
        log.info("AERON_ARCHIVE REPLAY_COMPLETED recordingId={} messages={} bytes={}", recording.recordingId(),
            count[0], length);
        return count[0];
    }

    @Override
    public void close() {
        CloseHelper.quietClose(archive);
        CloseHelper.quietClose(aeron);
    }

    private static IdleStrategy newIdleStrategy() {
        return new BackoffIdleStrategy(10, 20, TimeUnit.MICROSECONDS.toNanos(1), TimeUnit.MILLISECONDS.toNanos(1));
    }
}
