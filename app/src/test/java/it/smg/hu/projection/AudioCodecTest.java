package it.smg.hu.projection;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class AudioCodecTest {

    private static final int SAMPLE_RATE_SPEECH = 16000;
    private static final int CHANNEL_MONO = 1;
    private static final int SAMPLE_SIZE_16 = 16;
    private static final int TRACK_BUFFER_BYTES = 4096;
    private static final long DSP_TAIL_MS = 400L;
    private static final int EXPECTED_DSP_TAIL_BYTES = (SAMPLE_RATE_SPEECH * CHANNEL_MONO * 2 * (int) DSP_TAIL_MS) / 1000; // 12800

    private static ByteBuffer filledBuffer(int size, byte pattern) {
        byte[] arr = new byte[size];
        for (int i = 0; i < size; i++) {
            arr[i] = pattern;
        }
        return ByteBuffer.wrap(arr);
    }

    private static final class RecordingLogger implements AudioCodec.CodecLogger {
        final List<String> infoLogs = Collections.synchronizedList(new ArrayList<>());
        final List<String> errorLogs = Collections.synchronizedList(new ArrayList<>());
        final Object logLock = new Object();

        @Override public boolean isVerbose() { return false; }
        @Override public boolean isDebug() { return false; }
        @Override public boolean isInfo() { return true; }
        @Override public boolean isWarn() { return true; }
        @Override public void v(String tag, String msg) {}
        @Override public void d(String tag, String msg) {}
        @Override public void i(String tag, String msg) {
            synchronized (logLock) {
                infoLogs.add(msg);
                logLock.notifyAll();
            }
        }
        @Override public void w(String tag, String msg) {}
        @Override public void e(String tag, String msg) { errorLogs.add(msg); }
        @Override public void e(String tag, String msg, Throwable t) { errorLogs.add(msg); }

        List<String> summaryLogs() {
            List<String> out = new ArrayList<>();
            synchronized (logLock) {
                for (String s : infoLogs) {
                    if (s.contains("summary:")) {
                        out.add(s);
                    }
                }
            }
            return out;
        }

        List<String> awaitSummaryCount(int expectedCount) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 3000L;
            synchronized (logLock) {
                while (summaryLogs().size() < expectedCount) {
                    long rem = deadline - System.currentTimeMillis();
                    if (rem <= 0L) {
                        throw new AssertionError("Expected " + expectedCount + " summary logs, got " + summaryLogs());
                    }
                    logLock.wait(rem);
                }
                return summaryLogs();
            }
        }
    }

    private static final class FakeAudioSink implements AudioCodec.AudioSink {
        final int bufferSizeBytes;
        final boolean initialized;
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        final AtomicInteger playCount = new AtomicInteger();
        final AtomicInteger stopGracefulCount = new AtomicInteger();
        final AtomicInteger stopAndFlushCount = new AtomicInteger();
        final AtomicInteger releaseCount = new AtomicInteger();
        final CountDownLatch releasedLatch = new CountDownLatch(1);
        final CountDownLatch firstWriteLatch = new CountDownLatch(1);
        final CountDownLatch firstSilenceWriteLatch = new CountDownLatch(1);

        volatile int writeErrorCode = 0;
        volatile long writeDelayMs = 0L;
        volatile CountDownLatch blockOnFirstWrite = null;
        volatile CountDownLatch blockOnSilenceWrite = null;

        FakeAudioSink(int bufferSizeBytes, boolean initialized) {
            this.bufferSizeBytes = bufferSizeBytes;
            this.initialized = initialized;
        }

        @Override
        public int getBufferSizeBytes() {
            return bufferSizeBytes;
        }

        @Override
        public boolean isInitialized() {
            return initialized;
        }

        @Override
        public void play() {
            playCount.incrementAndGet();
        }

        @Override
        public int write(byte[] data, int offset, int length) {
            if (writeErrorCode < 0) {
                return writeErrorCode;
            }
            boolean allZero = true;
            for (int i = offset; i < offset + length; i++) {
                if (data[i] != 0) {
                    allZero = false;
                    break;
                }
            }
            if (allZero) {
                firstSilenceWriteLatch.countDown();
                CountDownLatch gate = blockOnSilenceWrite;
                if (gate != null) {
                    try {
                        gate.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        return length;
                    }
                }
            } else {
                firstWriteLatch.countDown();
                CountDownLatch gate = blockOnFirstWrite;
                if (gate != null) {
                    try {
                        gate.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        return length;
                    }
                }
            }
            if (writeDelayMs > 0L) {
                try {
                    Thread.sleep(writeDelayMs);
                } catch (InterruptedException ignored) {}
            }
            synchronized (written) {
                written.write(data, offset, length);
            }
            return length;
        }

        @Override
        public void stopGraceful() {
            stopGracefulCount.incrementAndGet();
        }

        @Override
        public void stopAndFlush() {
            stopAndFlushCount.incrementAndGet();
        }

        @Override
        public void release() {
            releaseCount.incrementAndGet();
            releasedLatch.countDown();
        }

        byte[] writtenBytes() {
            synchronized (written) {
                return written.toByteArray();
            }
        }
    }

    private static final class FakeSinkFactory implements AudioCodec.AudioSinkFactory {
        final List<FakeAudioSink> createdSinks = Collections.synchronizedList(new ArrayList<>());
        final Object sinkLock = new Object();
        final AtomicInteger prepareThreadCount = new AtomicInteger();
        volatile boolean nextInitialized = true;
        volatile boolean mainThread = false;
        volatile long nextWriteDelayMs = 0L;
        volatile int nextWriteErrorCode = 0;
        volatile CountDownLatch nextBlockOnFirstWrite = null;
        volatile CountDownLatch nextBlockOnSilenceWrite = null;

        @Override
        public void preparePlaybackThread() {
            prepareThreadCount.incrementAndGet();
        }

        @Override
        public AudioCodec.AudioSink create(int streamType, int sampleRate, int channelCount, int sampleSize) {
            FakeAudioSink sink = new FakeAudioSink(TRACK_BUFFER_BYTES, nextInitialized);
            sink.writeDelayMs = nextWriteDelayMs;
            sink.writeErrorCode = nextWriteErrorCode;
            sink.blockOnFirstWrite = nextBlockOnFirstWrite;
            sink.blockOnSilenceWrite = nextBlockOnSilenceWrite;
            synchronized (sinkLock) {
                createdSinks.add(sink);
                sinkLock.notifyAll();
            }
            return sink;
        }

        FakeAudioSink awaitSink(int index) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 3000L;
            synchronized (sinkLock) {
                while (createdSinks.size() <= index) {
                    long rem = deadline - System.currentTimeMillis();
                    if (rem <= 0L) {
                        throw new AssertionError("Timed out waiting for sink index " + index);
                    }
                    sinkLock.wait(rem);
                }
                return createdSinks.get(index);
            }
        }

        @Override
        public boolean isMainThread() {
            return mainThread;
        }
    }

    @Test
    public void speechDrainFlushesQueueAndWritesExactDspTailSilenceAndSingleSummaryLog() throws Exception {
        FakeSinkFactory factory = new FakeSinkFactory();
        CountDownLatch gate = new CountDownLatch(1);
        factory.nextBlockOnFirstWrite = gate;
        RecordingLogger logger = new RecordingLogger();

        CountDownLatch finishedLatch = new CountDownLatch(1);
        AtomicInteger finishedGen = new AtomicInteger(-1);
        AtomicInteger callbackCount = new AtomicInteger(0);

        AudioCodec codec = new AudioCodec("SpeechAudioOutput", 15,
                SAMPLE_RATE_SPEECH, CHANNEL_MONO, SAMPLE_SIZE_16,
                true, gen -> {
                    finishedGen.set(gen);
                    callbackCount.incrementAndGet();
                    finishedLatch.countDown();
                },
                factory, logger, DSP_TAIL_MS, 2500L, 1500L);

        codec.start();
        // Enqueue 4 non-zero chunks while playback is held on the first write so chunks 2..4 remain in queue_.
        codec.write(filledBuffer(2048, (byte) 0x11), 1L);
        FakeAudioSink sink = factory.awaitSink(0);
        assertTrue(sink.firstWriteLatch.await(2, TimeUnit.SECONDS));
        codec.write(filledBuffer(2048, (byte) 0x22), 2L);
        codec.write(filledBuffer(2048, (byte) 0x33), 3L);
        codec.write(filledBuffer(2048, (byte) 0x44), 4L);

        // Simulate AVChannelStopIndication arriving while 3 chunks are still in queue_.
        codec.drainAndStop();
        assertEquals("Callback must not fire before drain completes", 0, callbackCount.get());

        // Release playback thread and wait for drain + trailing silence + release.
        gate.countDown();
        assertTrue(finishedLatch.await(3, TimeUnit.SECONDS));

        assertTrue(sink.releasedLatch.await(1, TimeUnit.SECONDS));
        assertEquals(1, factory.prepareThreadCount.get());
        assertEquals(1, sink.stopGracefulCount.get());
        assertEquals(0, sink.stopAndFlushCount.get());
        assertEquals(1, sink.releaseCount.get());
        assertEquals(1, callbackCount.get());
        assertTrue(codec.isIdleAtGeneration(finishedGen.get()));

        byte[] out = sink.writtenBytes();
        int realBytes = 4 * 2048;
        int expectedSilence = TRACK_BUFFER_BYTES + EXPECTED_DSP_TAIL_BYTES;
        assertEquals(realBytes + expectedSilence, out.length);

        // Verify all 4 real chunks arrived intact in order.
        assertEquals((byte) 0x11, out[0]);
        assertEquals((byte) 0x22, out[2048]);
        assertEquals((byte) 0x33, out[4096]);
        assertEquals((byte) 0x44, out[6144]);
        assertEquals((byte) 0x44, out[realBytes - 1]);

        // Verify trailing silence is strictly all zeros.
        for (int i = realBytes; i < out.length; i++) {
            assertEquals("Trailing byte at " + i + " must be 0", (byte) 0, out[i]);
        }

        // Verify exactly 1 lightweight INFO summary line with expected metrics.
        List<String> summaries = logger.summaryLogs();
        assertEquals(1, summaries.size());
        String summary = summaries.get(0);
        assertTrue(summary.contains("reason=drained"));
        assertTrue(summary.contains("reused=false"));
        assertTrue(summary.contains("trackBuf=" + TRACK_BUFFER_BYTES));
        assertTrue(summary.contains("realBytes=" + realBytes));
        assertTrue(summary.contains("drainedChunks=3"));
        assertTrue(summary.contains("openMs="));
        assertTrue(summary.contains("queueDrainMs="));
        assertTrue(summary.contains("silenceMs="));
    }

    @Test
    public void mediaStopImmediatelyFlushesWithoutTrailingSilence() throws Exception {
        FakeSinkFactory factory = new FakeSinkFactory();
        CountDownLatch gate = new CountDownLatch(1);
        factory.nextBlockOnFirstWrite = gate;
        RecordingLogger logger = new RecordingLogger();

        AudioCodec codec = new AudioCodec("MediaAudioOutput", 11,
                48000, 2, 16,
                false, null,
                factory, logger, DSP_TAIL_MS, 2500L, 1500L);

        codec.start();
        codec.write(filledBuffer(1024, (byte) 0x55), 1L);
        FakeAudioSink sink = factory.awaitSink(0);
        assertTrue(sink.firstWriteLatch.await(2, TimeUnit.SECONDS));
        codec.write(filledBuffer(1024, (byte) 0x66), 2L);
        codec.write(filledBuffer(1024, (byte) 0x77), 3L);

        gate.countDown();
        codec.drainAndStop(); // drainOnSuspend == false -> immediate stop()

        assertTrue(sink.releasedLatch.await(2, TimeUnit.SECONDS));
        assertEquals(0, sink.stopGracefulCount.get());
        assertEquals(1, sink.stopAndFlushCount.get());
        assertEquals(1, sink.releaseCount.get());
        // Must never emit speech summary logs for MediaAudioOutput.
        assertEquals(0, logger.summaryLogs().size());
    }

    @Test
    public void rapidStartDuringDrainReusesAudioTrackAndSuppressesIntermediateCallback() throws Exception {
        FakeSinkFactory factory = new FakeSinkFactory();
        CountDownLatch silenceGate = new CountDownLatch(1);
        factory.nextBlockOnSilenceWrite = silenceGate;
        RecordingLogger logger = new RecordingLogger();

        CountDownLatch finishedLatch = new CountDownLatch(1);
        AtomicInteger callbackCount = new AtomicInteger(0);

        AudioCodec codec = new AudioCodec("SpeechAudioOutput", 15,
                SAMPLE_RATE_SPEECH, CHANNEL_MONO, SAMPLE_SIZE_16,
                true, gen -> {
                    callbackCount.incrementAndGet();
                    finishedLatch.countDown();
                },
                factory, logger, DSP_TAIL_MS, 2500L, 1500L);

        // Prompt #1
        codec.start();
        codec.write(filledBuffer(1024, (byte) 0x2A), 1L);
        codec.drainAndStop();

        // Wait until Prompt #1 enters trailing silence.
        FakeAudioSink sink = factory.awaitSink(0);
        assertTrue(sink.firstSilenceWriteLatch.await(2, TimeUnit.SECONDS));
        assertEquals(0, callbackCount.get());

        // Prompt #2 arrives while Prompt #1 is draining trailing silence!
        sink.blockOnSilenceWrite = null;
        codec.start();
        codec.write(filledBuffer(1024, (byte) 0x3B), 2L);
        silenceGate.countDown();
        codec.drainAndStop();

        assertTrue(finishedLatch.await(3, TimeUnit.SECONDS));
        assertEquals("Only one AudioTrack should be created when reused", 1, factory.createdSinks.size());
        assertEquals("Callback must fire only once after Prompt #2 completes", 1, callbackCount.get());

        assertEquals(1, sink.stopGracefulCount.get());
        assertEquals(1, sink.releaseCount.get());

        byte[] out = sink.writtenBytes();
        boolean sawPrompt1 = false;
        boolean sawPrompt2 = false;
        for (byte b : out) {
            if (b == (byte) 0x2A) sawPrompt1 = true;
            if (b == (byte) 0x3B) sawPrompt2 = true;
        }
        assertTrue(sawPrompt1);
        assertTrue(sawPrompt2);

        List<String> summaries = logger.summaryLogs();
        assertEquals(2, summaries.size());
        assertTrue(summaries.get(0).contains("reason=reused_next"));
        assertTrue(summaries.get(1).contains("reason=drained"));
        assertTrue(summaries.get(1).contains("reused=true"));
    }

    @Test
    public void hardStopDuringDrainAbortsWithoutFiringStaleCallbackOrBlockingMainThread() throws Exception {
        FakeSinkFactory factory = new FakeSinkFactory();
        factory.mainThread = true;
        CountDownLatch silenceGate = new CountDownLatch(1);
        factory.nextBlockOnSilenceWrite = silenceGate;
        RecordingLogger logger = new RecordingLogger();

        AtomicBoolean staleCallbackFired = new AtomicBoolean(false);
        AudioCodec codec = new AudioCodec("SpeechAudioOutput", 15,
                SAMPLE_RATE_SPEECH, CHANNEL_MONO, SAMPLE_SIZE_16,
                true, gen -> staleCallbackFired.set(true),
                factory, logger, DSP_TAIL_MS, 2500L, 1500L);

        codec.start();
        codec.write(filledBuffer(1024, (byte) 0x42), 1L);
        codec.drainAndStop();

        FakeAudioSink sink = factory.awaitSink(0);
        assertTrue(sink.firstSilenceWriteLatch.await(2, TimeUnit.SECONDS));

        // Calling stop() on main thread must return immediately without joining blocked playback thread.
        long stopStart = System.nanoTime();
        codec.stop();
        long stopElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart);
        assertTrue("stop() on main thread must not block (took " + stopElapsedMs + "ms)", stopElapsedMs < 200L);

        silenceGate.countDown();
        assertTrue(sink.releasedLatch.await(2, TimeUnit.SECONDS));
        assertEquals(1, sink.stopAndFlushCount.get());
        assertEquals(0, sink.stopGracefulCount.get());
        assertFalse("Hard stop must suppress stale drain completion callback", staleCallbackFired.get());
        assertTrue(logger.awaitSummaryCount(1).get(0).contains("reason=aborted"));
    }

    @Test
    public void emptyPromptSkipsTrailingSilenceAndClosesCleanly() throws Exception {
        FakeSinkFactory factory = new FakeSinkFactory();
        RecordingLogger logger = new RecordingLogger();
        CountDownLatch finishedLatch = new CountDownLatch(1);

        AudioCodec codec = new AudioCodec("SpeechAudioOutput", 15,
                SAMPLE_RATE_SPEECH, CHANNEL_MONO, SAMPLE_SIZE_16,
                true, gen -> finishedLatch.countDown(),
                factory, logger, DSP_TAIL_MS, 2500L, 1500L);

        codec.start();
        codec.drainAndStop();

        assertTrue(finishedLatch.await(2, TimeUnit.SECONDS));
        FakeAudioSink sink = factory.createdSinks.get(0);
        assertEquals(0, sink.writtenBytes().length);
        assertEquals(1, sink.stopGracefulCount.get());
        assertEquals(1, sink.releaseCount.get());
        assertTrue(logger.summaryLogs().get(0).contains("reason=empty"));
    }

    @Test
    public void uninitializedTrackAndWriteErrorRecoverCleanlyOnNextStart() throws Exception {
        FakeSinkFactory factory = new FakeSinkFactory();
        factory.nextInitialized = false;
        RecordingLogger logger = new RecordingLogger();

        CountDownLatch firstDone = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        AtomicInteger callbacks = new AtomicInteger();

        AudioCodec codec = new AudioCodec("SpeechAudioOutput", 15,
                SAMPLE_RATE_SPEECH, CHANNEL_MONO, SAMPLE_SIZE_16,
                true, gen -> {
                    if (callbacks.incrementAndGet() == 1) {
                        firstDone.countDown();
                    } else {
                        secondDone.countDown();
                    }
                },
                factory, logger, DSP_TAIL_MS, 2500L, 1500L);

        // 1st attempt: AudioTrack fails to initialize -> releases cleanly and resets to IDLE.
        codec.start();
        assertTrue(firstDone.await(2, TimeUnit.SECONDS));
        assertEquals(1, factory.createdSinks.get(0).releaseCount.get());
        assertTrue(logger.summaryLogs().get(0).contains("reason=init_err"));

        // 2nd attempt: AudioTrack initializes, then returns ERROR_DEAD_OBJECT (-3) on write().
        factory.nextInitialized = true;
        factory.nextWriteErrorCode = -3;
        codec.start();
        codec.write(filledBuffer(512, (byte) 0x1A), 1L);
        assertTrue(secondDone.await(2, TimeUnit.SECONDS));

        FakeAudioSink secondSink = factory.createdSinks.get(1);
        assertEquals(1, secondSink.stopAndFlushCount.get());
        assertEquals(1, secondSink.releaseCount.get());
        assertTrue(logger.summaryLogs().get(1).contains("reason=write_err"));
    }

    @Test
    public void bufferPoolPreservesByteIntegrityUnderHighPacketVolume() throws Exception {
        FakeSinkFactory factory = new FakeSinkFactory();
        RecordingLogger logger = new RecordingLogger();
        CountDownLatch finishedLatch = new CountDownLatch(1);

        AudioCodec codec = new AudioCodec("SpeechAudioOutput", 15,
                SAMPLE_RATE_SPEECH, CHANNEL_MONO, SAMPLE_SIZE_16,
                true, gen -> finishedLatch.countDown(),
                factory, logger, 0L, 2500L, 1500L);

        codec.start();
        int packetCount = 400;
        int packetSize = 64;
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        for (int i = 0; i < packetCount; i++) {
            byte[] payload = new byte[packetSize];
            byte tag = (byte) ((i % 250) + 1); // non-zero
            for (int j = 0; j < packetSize; j++) {
                payload[j] = tag;
            }
            expected.write(payload);
            ByteBuffer bb = ByteBuffer.wrap(payload);
            codec.write(bb, i);
            // Verify caller's ByteBuffer position was preserved (no slice allocation needed).
            assertEquals(0, bb.position());
            if (i % 32 == 0) {
                Thread.sleep(2);
            }
        }
        codec.drainAndStop();
        assertTrue(finishedLatch.await(3, TimeUnit.SECONDS));

        byte[] actualAll = factory.createdSinks.get(0).writtenBytes();
        byte[] expectedBytes = expected.toByteArray();
        assertEquals(expectedBytes.length + TRACK_BUFFER_BYTES, actualAll.length);
        byte[] actualSpeech = new byte[expectedBytes.length];
        System.arraycopy(actualAll, 0, actualSpeech, 0, expectedBytes.length);
        assertArrayEquals(expectedBytes, actualSpeech);
    }
}
