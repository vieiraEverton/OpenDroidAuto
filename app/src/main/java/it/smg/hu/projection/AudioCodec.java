package it.smg.hu.projection;

import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Looper;
import android.os.Process;

import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import it.smg.libs.common.Log;

public class AudioCodec implements IAudioCodec {
    private static final String TAG = "AudioCodec";

    static final int QUEUE_CAPACITY = 64;
    static final long POLL_TIMEOUT_MS = 50L;
    static final long DEFAULT_DSP_TAIL_MS = 400L;
    static final long DEFAULT_MAX_QUEUE_DRAIN_MS = 2500L;
    static final long DEFAULT_MAX_SILENCE_DRAIN_MS = 1500L;
    static final long RETIRING_JOIN_MS = 300L;
    static final long STOP_JOIN_MS = 500L;
    static final int SILENCE_CHUNK_BYTES = 1024;

    private static final int STATE_IDLE = 0;
    private static final int STATE_ACTIVE = 1;
    private static final int STATE_DRAINING = 2;

    // Shared immutable zero buffer (~32 ms per slice at 16 kHz mono 16-bit); zero allocation in drain loop.
    private static final byte[] SILENCE_CHUNK = new byte[SILENCE_CHUNK_BYTES];

    public interface PlaybackListener {
        void onPlaybackFinished(int completedGeneration);
    }

    interface AudioSink {
        int getBufferSizeBytes();
        boolean isInitialized();
        void play();
        int write(byte[] data, int offset, int length);
        void stopGraceful();
        void stopAndFlush();
        void release();
    }

    interface AudioSinkFactory {
        void preparePlaybackThread();
        AudioSink create(int streamType, int sampleRate, int channelCount, int sampleSize);
        boolean isMainThread();
    }

    interface CodecLogger {
        boolean isVerbose();
        boolean isDebug();
        boolean isInfo();
        boolean isWarn();
        void v(String tag, String msg);
        void d(String tag, String msg);
        void i(String tag, String msg);
        void w(String tag, String msg);
        void e(String tag, String msg);
        void e(String tag, String msg, Throwable t);
    }

    private static final class AudioChunk {
        byte[] data;
        int length;

        AudioChunk(int capacity) {
            data = new byte[capacity];
            length = 0;
        }
    }

    private final String name_;
    private final int streamType_;
    private final int sampleRate_;
    private final int channelConfig_;
    private final int sampleSize_;
    private final boolean drainOnSuspend_;
    private final PlaybackListener playbackListener_;
    private final AudioSinkFactory sinkFactory_;
    private final CodecLogger logger_;
    private final long dspTailMs_;
    private final long maxQueueDrainMs_;
    private final long maxSilenceDrainMs_;

    // 64 buffers absorb Wi-Fi dongle latency jitter without packet drops; recyclePool_ avoids per-packet GC.
    private final BlockingQueue<AudioChunk> queue_ = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final BlockingQueue<AudioChunk> recyclePool_ = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicInteger droppedChunks_ = new AtomicInteger(0);

    // Guards state_, codecThread_, retiringThread_, sessionGen_, and drainStartNs_ (ARMv7 memory visibility).
    private final Object stateLock_ = new Object();
    private int state_ = STATE_IDLE;
    private Thread codecThread_;
    private Thread retiringThread_;
    private int sessionGen_ = 0;
    private long drainStartNs_ = 0L;

    public AudioCodec(String name, int streamType, int sampleRate, int channelConfig, int sampleSize) {
        this(name, streamType, sampleRate, channelConfig, sampleSize, false, null);
    }

    public AudioCodec(String name, int streamType, int sampleRate, int channelConfig, int sampleSize,
                      boolean drainOnSuspend, PlaybackListener playbackListener) {
        this(name, streamType, sampleRate, channelConfig, sampleSize, drainOnSuspend, playbackListener,
                new AndroidAudioSinkFactory(), new DefaultCodecLogger(),
                DEFAULT_DSP_TAIL_MS, DEFAULT_MAX_QUEUE_DRAIN_MS, DEFAULT_MAX_SILENCE_DRAIN_MS);
    }

    AudioCodec(String name, int streamType, int sampleRate, int channelConfig, int sampleSize,
               boolean drainOnSuspend, PlaybackListener playbackListener,
               AudioSinkFactory sinkFactory, CodecLogger logger,
               long dspTailMs, long maxQueueDrainMs, long maxSilenceDrainMs) {
        name_ = name;
        streamType_ = streamType;
        sampleRate_ = sampleRate;
        channelConfig_ = channelConfig;
        sampleSize_ = sampleSize;
        drainOnSuspend_ = drainOnSuspend;
        playbackListener_ = playbackListener;
        sinkFactory_ = sinkFactory;
        logger_ = logger;
        dspTailMs_ = dspTailMs;
        maxQueueDrainMs_ = maxQueueDrainMs;
        maxSilenceDrainMs_ = maxSilenceDrainMs;
    }

    static int channels2num(int channels) {
        switch (channels) {
            case 1:
                return AudioFormat.CHANNEL_OUT_MONO;
            case 2:
                return AudioFormat.CHANNEL_OUT_STEREO;
            case 4:
                return AudioFormat.CHANNEL_OUT_QUAD;
            case 6:
                return AudioFormat.CHANNEL_OUT_5POINT1;
            case 8:
                return AudioFormat.CHANNEL_OUT_7POINT1_SURROUND;
            default:
                return -1;
        }
    }

    public static int sampleSizeFromInt(int sampleSize) {
        switch (sampleSize) {
            case 16:
                return AudioFormat.ENCODING_PCM_16BIT;
            case 8:
                return AudioFormat.ENCODING_PCM_8BIT;
            default:
                return -1;
        }
    }

    private AudioChunk acquireChunk(int size) {
        AudioChunk chunk = recyclePool_.poll();
        if (chunk == null) {
            return new AudioChunk(size);
        }
        if (chunk.data.length < size) {
            chunk.data = new byte[size];
        }
        chunk.length = 0;
        return chunk;
    }

    private void recycleChunk(AudioChunk chunk) {
        if (chunk != null) {
            chunk.length = 0;
            recyclePool_.offer(chunk);
        }
    }

    private void clearQueue() {
        AudioChunk chunk;
        while ((chunk = queue_.poll()) != null) {
            recycleChunk(chunk);
        }
    }

    boolean isIdleAtGeneration(int generation) {
        synchronized (stateLock_) {
            return state_ == STATE_IDLE && sessionGen_ == generation;
        }
    }

    @Override
    public void write(ByteBuffer buffer, long timestamp) {
        if (buffer == null) {
            return;
        }
        final int size = buffer.remaining();
        if (size <= 0) {
            return;
        }
        if (logger_.isVerbose()) {
            logger_.v(TAG, "buffer size: " + size);
        }

        final AudioChunk chunk = acquireChunk(size);
        final int savedPos = buffer.position();
        buffer.get(chunk.data, 0, size);
        buffer.position(savedPos);
        chunk.length = size;

        if (!queue_.offer(chunk)) {
            AudioChunk dropped = queue_.poll();
            if (dropped != null) {
                recycleChunk(dropped);
            }
            droppedChunks_.incrementAndGet();
            if (!queue_.offer(chunk)) {
                recycleChunk(chunk);
            }
        }
    }

    @Override
    public void start() {
        if (logger_.isInfo()) logger_.i(TAG, "Start");

        final Thread threadToStart;
        synchronized (stateLock_) {
            if (state_ == STATE_ACTIVE && codecThread_ != null) {
                return;
            }
            if (state_ == STATE_DRAINING && codecThread_ != null) {
                // Seamless reuse: cancel trailing silence and resume active playback on the open AudioTrack.
                sessionGen_++;
                state_ = STATE_ACTIVE;
                drainStartNs_ = 0L;
                return;
            }

            final int gen = ++sessionGen_;
            final Thread prevRetiring = retiringThread_;
            state_ = STATE_ACTIVE;
            drainStartNs_ = 0L;
            Thread newThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runPlaybackLoop(gen, prevRetiring);
                }
            }, name_);
            codecThread_ = newThread;
            threadToStart = newThread;
        }
        threadToStart.start();
    }

    @Override
    public void drainAndStop() {
        if (!drainOnSuspend_) {
            stop();
            return;
        }
        if (logger_.isDebug()) logger_.d(TAG, "drainAndStop " + name_);
        synchronized (stateLock_) {
            if (state_ == STATE_ACTIVE && codecThread_ != null) {
                state_ = STATE_DRAINING;
                drainStartNs_ = System.nanoTime();
            }
        }
    }

    @Override
    public void stop() {
        if (logger_.isInfo()) logger_.i(TAG, "Stop");

        final Thread threadToStop;
        synchronized (stateLock_) {
            if (state_ == STATE_IDLE && codecThread_ == null) {
                clearQueue();
                return;
            }
            sessionGen_++;
            state_ = STATE_IDLE;
            drainStartNs_ = 0L;
            threadToStop = codecThread_;
            codecThread_ = null;
            if (threadToStop != null) {
                retiringThread_ = threadToStop;
            }
        }

        clearQueue();

        if (threadToStop != null) {
            threadToStop.interrupt();
            if (!sinkFactory_.isMainThread() && Thread.currentThread() != threadToStop) {
                try {
                    threadToStop.join(STOP_JOIN_MS);
                    if (logger_.isDebug()) logger_.d(TAG + "_" + name_, "thread joined");
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        clearQueue();
        if (logger_.isDebug()) logger_.d(TAG, "queue empty");
    }

    @Override
    public void delete() {
    }

    private boolean isStillOwner(Thread self) {
        synchronized (stateLock_) {
            return codecThread_ == self && state_ != STATE_IDLE;
        }
    }

    private int readStateForOwner(Thread self) {
        synchronized (stateLock_) {
            if (codecThread_ != self) {
                return STATE_IDLE;
            }
            return state_;
        }
    }

    private boolean hasNewPromptArrived(Thread self, int myGen) {
        synchronized (stateLock_) {
            return codecThread_ == self && state_ != STATE_IDLE && sessionGen_ != myGen;
        }
    }

    private int readSessionGen() {
        synchronized (stateLock_) {
            return sessionGen_;
        }
    }

    private long getDrainStartNs() {
        synchronized (stateLock_) {
            return drainStartNs_;
        }
    }

    private int computeDspTailBytes() {
        int bytesPerSample = sampleSize_ / 8;
        if (bytesPerSample <= 0) {
            bytesPerSample = 2;
        }
        int channels = channelConfig_ > 0 ? channelConfig_ : 1;
        int bytesPerFrame = channels * bytesPerSample;
        int sampleRate = sampleRate_ > 0 ? sampleRate_ : 16000;
        long bytesPerSec = (long) sampleRate * bytesPerFrame;
        long rawBytes = (bytesPerSec * dspTailMs_) / 1000L;
        long aligned = rawBytes - (rawBytes % bytesPerFrame);
        return aligned > 0L ? (int) aligned : 0;
    }

    private int alignToFrame(int bytes) {
        int bytesPerSample = sampleSize_ / 8;
        if (bytesPerSample <= 0) {
            bytesPerSample = 2;
        }
        int channels = channelConfig_ > 0 ? channelConfig_ : 1;
        int bytesPerFrame = channels * bytesPerSample;
        int aligned = bytes - (bytes % bytesPerFrame);
        return Math.max(0, aligned);
    }

    private int writeAll(AudioSink sink, byte[] data, int length, Thread self,
                         boolean allowDuringDrain, long deadlineNs) {
        int offset = 0;
        while (offset < length) {
            int st = readStateForOwner(self);
            if (st == STATE_IDLE) {
                return -1;
            }
            if (!allowDuringDrain && st != STATE_ACTIVE) {
                return offset;
            }
            if (deadlineNs > 0L && System.nanoTime() > deadlineNs) {
                return -2;
            }
            int written = sink.write(data, offset, length - offset);
            if (written <= 0) {
                logger_.e(TAG, name_ + " AudioTrack write failed: " + written);
                return -3;
            }
            offset += written;
        }
        return offset;
    }

    private void logSpeechSummary(String reason, long openMs, boolean reused, int trackBuf,
                                  long realBytes, int dropped, int drainedChunks,
                                  long queueDrainMs, long silenceMs) {
        if (drainOnSuspend_ && logger_.isInfo()) {
            logger_.i(TAG, name_ + " summary: reason=" + reason
                    + " openMs=" + openMs
                    + " reused=" + reused
                    + " trackBuf=" + trackBuf
                    + " realBytes=" + realBytes
                    + " dropped=" + dropped
                    + " drainedChunks=" + drainedChunks
                    + " queueDrainMs=" + queueDrainMs
                    + " silenceMs=" + silenceMs);
        }
    }

    private void runPlaybackLoop(int initialGen, Thread prevRetiring) {
        final Thread self = Thread.currentThread();
        sinkFactory_.preparePlaybackThread();

        // Serialize teardown of a previous track on the same stream (background playback thread only).
        if (prevRetiring != null && prevRetiring != self && prevRetiring.isAlive()) {
            try {
                prevRetiring.join(RETIRING_JOIN_MS);
            } catch (InterruptedException ignored) {
                if (!isStillOwner(self)) {
                    clearRetiring(self);
                    return;
                }
            }
        }

        if (!isStillOwner(self)) {
            clearRetiring(self);
            return;
        }

        final long openStartNs = System.nanoTime();
        AudioSink sink = null;
        try {
            sink = sinkFactory_.create(streamType_, sampleRate_, channelConfig_, sampleSize_);
        } catch (Exception e) {
            logger_.e(TAG, "error in audiotrack creation", e);
        }

        if (sink == null || !sink.isInitialized()) {
            long openMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - openStartNs);
            logger_.e(TAG, name_ + " AudioTrack failed to initialize");
            if (sink != null) {
                try {
                    sink.release();
                } catch (Exception ignored) {}
            }
            int failedGen = releaseOwnershipOnFailure(self);
            logSpeechSummary("init_err", openMs, false, 0, 0L, 0, 0, 0L, 0L);
            if (failedGen >= 0 && playbackListener_ != null) {
                playbackListener_.onPlaybackFinished(failedGen);
            }
            return;
        }

        final int trackBufSize = sink.getBufferSizeBytes();
        boolean gracefulDone = false;
        boolean abortedOrError = false;
        int completedGen = -1;
        int myGen = initialGen;
        boolean reusedPrompt = false;
        long promptOpenMs = 0L;
        long totalRealBytes = 0L;
        int droppedStart = droppedChunks_.get();
        int drainedChunks = 0;
        long queueDrainMs = 0L;
        long silenceMs = 0L;
        String finishReason = "aborted";

        try {
            if (logger_.isInfo()) logger_.i(TAG, "starting audiotrack");
            sink.play();
            promptOpenMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - openStartNs);

            if (logger_.isVerbose()) logger_.v(TAG + "_" + name_, "running thread");

            outer:
            while (true) {
                // Phase 1: Active playback loop
                while (readStateForOwner(self) == STATE_ACTIVE) {
                    AudioChunk chunk;
                    try {
                        chunk = queue_.poll(POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                        if (!isStillOwner(self)) {
                            abortedOrError = true;
                            finishReason = "aborted";
                            break outer;
                        }
                        continue;
                    }
                    if (chunk != null) {
                        int res = writeAll(sink, chunk.data, chunk.length, self, true, 0L);
                        recycleChunk(chunk);
                        if (res == -3) {
                            abortedOrError = true;
                            finishReason = "write_err";
                            break outer;
                        } else if (res < 0) {
                            abortedOrError = true;
                            finishReason = "aborted";
                            break outer;
                        }
                        totalRealBytes += res;
                    }
                }

                int st = readStateForOwner(self);
                if (st == STATE_IDLE) {
                    abortedOrError = true;
                    finishReason = "aborted";
                    break;
                }

                // Phase 2: Graceful queue drain (STATE_DRAINING)
                if (st == STATE_DRAINING) {
                    final long drainStartNs = getDrainStartNs();
                    final long qStartNs = System.nanoTime();
                    final long queueDeadlineNs = (drainStartNs > 0L ? drainStartNs : qStartNs)
                            + TimeUnit.MILLISECONDS.toNanos(maxQueueDrainMs_);
                    boolean queueTimedOut = false;

                    while (readStateForOwner(self) == STATE_DRAINING) {
                        if (System.nanoTime() > queueDeadlineNs) {
                            queueTimedOut = true;
                            break;
                        }
                        AudioChunk chunk = queue_.poll();
                        if (chunk == null) {
                            break;
                        }
                        int res = writeAll(sink, chunk.data, chunk.length, self, true, queueDeadlineNs);
                        recycleChunk(chunk);
                        if (res == -3) {
                            abortedOrError = true;
                            finishReason = "write_err";
                            break outer;
                        } else if (res == -2) {
                            queueTimedOut = true;
                            break;
                        } else if (res < 0) {
                            abortedOrError = true;
                            finishReason = "aborted";
                            break outer;
                        }
                        totalRealBytes += res;
                        drainedChunks++;
                    }
                    queueDrainMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - qStartNs);

                    st = readStateForOwner(self);
                    if (st == STATE_ACTIVE || hasNewPromptArrived(self, myGen)) {
                        // A new prompt arrived while draining the queue; log finished prompt and reuse track.
                        logSpeechSummary("reused_next", promptOpenMs, reusedPrompt, trackBufSize,
                                totalRealBytes, droppedChunks_.get() - droppedStart,
                                drainedChunks, queueDrainMs, 0L);
                        myGen = readSessionGen();
                        reusedPrompt = true;
                        promptOpenMs = 0L;
                        totalRealBytes = 0L;
                        droppedStart = droppedChunks_.get();
                        drainedChunks = 0;
                        queueDrainMs = 0L;
                        silenceMs = 0L;
                        continue;
                    }
                    if (st == STATE_IDLE) {
                        abortedOrError = true;
                        finishReason = "aborted";
                        break;
                    }

                    // Phase 3: Push-through trailing silence S = B + D (only if real audio was played and no timeout)
                    boolean silenceTimedOut = false;
                    if (!queueTimedOut && totalRealBytes > 0L) {
                        final long sStartNs = System.nanoTime();
                        final long silenceDeadlineNs = sStartNs + TimeUnit.MILLISECONDS.toNanos(maxSilenceDrainMs_);
                        final int totalSilenceBytes = alignToFrame(trackBufSize + computeDspTailBytes());
                        int silenceWritten = 0;

                        while (silenceWritten < totalSilenceBytes) {
                            st = readStateForOwner(self);
                            if (st == STATE_IDLE) {
                                abortedOrError = true;
                                finishReason = "aborted";
                                silenceMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sStartNs);
                                break outer;
                            }
                            if (st == STATE_ACTIVE || hasNewPromptArrived(self, myGen)) {
                                silenceMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sStartNs);
                                logSpeechSummary("reused_next", promptOpenMs, reusedPrompt, trackBufSize,
                                        totalRealBytes, droppedChunks_.get() - droppedStart,
                                        drainedChunks, queueDrainMs, silenceMs);
                                myGen = readSessionGen();
                                reusedPrompt = true;
                                promptOpenMs = 0L;
                                totalRealBytes = 0L;
                                droppedStart = droppedChunks_.get();
                                drainedChunks = 0;
                                queueDrainMs = 0L;
                                silenceMs = 0L;
                                continue outer;
                            }
                            if (System.nanoTime() > silenceDeadlineNs) {
                                silenceTimedOut = true;
                                break;
                            }

                            int toWrite = Math.min(SILENCE_CHUNK.length, totalSilenceBytes - silenceWritten);
                            int written = sink.write(SILENCE_CHUNK, 0, toWrite);
                            if (written <= 0) {
                                logger_.e(TAG, name_ + " AudioTrack silence write failed: " + written);
                                abortedOrError = true;
                                finishReason = "write_err";
                                silenceMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sStartNs);
                                break outer;
                            }
                            silenceWritten += written;
                        }
                        silenceMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sStartNs);
                    }

                    // Phase 4: Atomically transition DRAINING -> IDLE (re-checking for concurrent start())
                    boolean reactivated = false;
                    synchronized (stateLock_) {
                        if (codecThread_ != self || state_ == STATE_IDLE) {
                            abortedOrError = true;
                            finishReason = "aborted";
                            break;
                        }
                        if (state_ == STATE_ACTIVE || sessionGen_ != myGen) {
                            reactivated = true;
                            myGen = sessionGen_;
                        } else {
                            // Complete drain cleanly
                            state_ = STATE_IDLE;
                            drainStartNs_ = 0L;
                            codecThread_ = null;
                            retiringThread_ = self;
                            completedGen = sessionGen_;
                            gracefulDone = true;
                            if (queueTimedOut || silenceTimedOut) {
                                finishReason = "timeout";
                            } else if (totalRealBytes == 0L) {
                                finishReason = "empty";
                            } else {
                                finishReason = "drained";
                            }
                            break;
                        }
                    }
                    if (reactivated) {
                        logSpeechSummary("reused_next", promptOpenMs, reusedPrompt, trackBufSize,
                                totalRealBytes, droppedChunks_.get() - droppedStart,
                                drainedChunks, queueDrainMs, silenceMs);
                        reusedPrompt = true;
                        promptOpenMs = 0L;
                        totalRealBytes = 0L;
                        droppedStart = droppedChunks_.get();
                        drainedChunks = 0;
                        queueDrainMs = 0L;
                        silenceMs = 0L;
                        continue;
                    }
                }
            }
        } catch (Exception e) {
            logger_.e(TAG, "error during audiotrack playback", e);
            abortedOrError = true;
            finishReason = "write_err";
        } finally {
            if (!gracefulDone) {
                int failedGen = releaseOwnershipOnFailure(self);
                if (failedGen >= 0) {
                    completedGen = failedGen;
                }
            }

            if (logger_.isInfo()) logger_.i(TAG, "stop audiotrack");
            try {
                if (gracefulDone && !abortedOrError) {
                    sink.stopGraceful();
                } else {
                    sink.stopAndFlush();
                }
            } catch (IllegalStateException e) {
                logger_.e(TAG, "error stopping audiotrack", e);
            }
            try {
                sink.release();
            } catch (Exception e) {
                logger_.e(TAG, "error releasing audiotrack", e);
            }
            if (logger_.isInfo()) logger_.i(TAG, "audiotrack released");

            clearRetiring(self);

            logSpeechSummary(finishReason, promptOpenMs, reusedPrompt, trackBufSize,
                    totalRealBytes, droppedChunks_.get() - droppedStart,
                    drainedChunks, queueDrainMs, silenceMs);

            if (completedGen >= 0 && playbackListener_ != null) {
                playbackListener_.onPlaybackFinished(completedGen);
            }
        }

        if (logger_.isVerbose()) logger_.v(TAG + "_" + name_, "thread ended");
    }

    private int releaseOwnershipOnFailure(Thread self) {
        synchronized (stateLock_) {
            if (codecThread_ == self) {
                int gen = sessionGen_;
                state_ = STATE_IDLE;
                drainStartNs_ = 0L;
                codecThread_ = null;
                retiringThread_ = self;
                return gen;
            }
            return -1;
        }
    }

    private void clearRetiring(Thread self) {
        synchronized (stateLock_) {
            if (retiringThread_ == self) {
                retiringThread_ = null;
            }
        }
    }

    private static final class AndroidAudioSink implements AudioSink {
        private final AudioTrack audioTrack_;
        private final int bufferSizeBytes_;

        AndroidAudioSink(AudioTrack audioTrack, int bufferSizeBytes) {
            audioTrack_ = audioTrack;
            bufferSizeBytes_ = bufferSizeBytes;
        }

        @Override
        public int getBufferSizeBytes() {
            return bufferSizeBytes_;
        }

        @Override
        public boolean isInitialized() {
            return audioTrack_.getState() == AudioTrack.STATE_INITIALIZED;
        }

        @Override
        public void play() {
            audioTrack_.play();
        }

        @Override
        public int write(byte[] data, int offset, int length) {
            return audioTrack_.write(data, offset, length);
        }

        @Override
        public void stopGraceful() {
            if (audioTrack_.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                audioTrack_.stop();
            }
        }

        @Override
        public void stopAndFlush() {
            int playState = audioTrack_.getPlayState();
            if (playState == AudioTrack.PLAYSTATE_PLAYING) {
                audioTrack_.pause();
                audioTrack_.flush();
                audioTrack_.stop();
            } else if (playState == AudioTrack.PLAYSTATE_PAUSED) {
                audioTrack_.flush();
                audioTrack_.stop();
            }
        }

        @Override
        public void release() {
            audioTrack_.release();
        }
    }

    private static final class AndroidAudioSinkFactory implements AudioSinkFactory {
        @Override
        public void preparePlaybackThread() {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            } catch (Throwable ignored) {}
        }

        @Override
        public AudioSink create(int streamType, int sampleRate, int channelCount, int sampleSize) {
            int channelMask = channels2num(channelCount);
            int encoding = sampleSizeFromInt(sampleSize);
            int minBufferSize = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding);
            if (minBufferSize <= 0) {
                Log.e(TAG, "Invalid AudioTrack buffer size " + minBufferSize);
                return null;
            }
            int bufferSize = minBufferSize * 3;
            if (Log.isInfo()) Log.i(TAG, "Buffer size " + minBufferSize + "*3");
            AudioTrack track = new AudioTrack(streamType, sampleRate, channelMask, encoding,
                    bufferSize, AudioTrack.MODE_STREAM);
            if (track.getState() == AudioTrack.STATE_INITIALIZED) {
                try {
                    track.setStereoVolume(AudioTrack.getMaxVolume(), AudioTrack.getMaxVolume());
                } catch (Exception ignored) {}
            }
            return new AndroidAudioSink(track, bufferSize);
        }

        @Override
        public boolean isMainThread() {
            return Looper.myLooper() == Looper.getMainLooper();
        }
    }

    private static final class DefaultCodecLogger implements CodecLogger {
        @Override public boolean isVerbose() { return Log.isVerbose(); }
        @Override public boolean isDebug() { return Log.isDebug(); }
        @Override public boolean isInfo() { return Log.isInfo(); }
        @Override public boolean isWarn() { return Log.isWarn(); }
        @Override public void v(String tag, String msg) { Log.v(tag, msg); }
        @Override public void d(String tag, String msg) { Log.d(tag, msg); }
        @Override public void i(String tag, String msg) { Log.i(tag, msg); }
        @Override public void w(String tag, String msg) { Log.w(tag, msg); }
        @Override public void e(String tag, String msg) { Log.e(tag, msg); }
        @Override public void e(String tag, String msg, Throwable t) { Log.e(tag, msg, t); }
    }
}
