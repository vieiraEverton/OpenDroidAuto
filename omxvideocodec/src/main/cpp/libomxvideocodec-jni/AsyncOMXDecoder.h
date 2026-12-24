#pragma once

#include <android/native_window.h>
#include <binder/IMemory.h>
#include <binder/MemoryDealer.h>
#include <media/IOMX.h>
#include <media/stagefright/OMXClient.h>
#include <ui/GraphicBuffer.h>
#include <utils/Errors.h>
#include <utils/RefBase.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

class AsyncOMXDecoder {
public:
    AsyncOMXDecoder();
    ~AsyncOMXDecoder();

    AsyncOMXDecoder(const AsyncOMXDecoder&) = delete;
    AsyncOMXDecoder& operator=(const AsyncOMXDecoder&) = delete;

    android::status_t init(const android::sp<ANativeWindow>& nativeWindow,
                           int width,
                           int height,
                           int fps);
    void queueFrame(const uint8_t* data, std::size_t size, int64_t timestampUs);
    void shutdown();

    bool isRunning() const { return running_.load(std::memory_order_acquire); }

private:
    enum BufferStatus {
        OWNED_BY_US,
        OWNED_BY_COMPONENT,
        OWNED_BY_NATIVE_WINDOW,
    };

    enum OutputPortState {
        PORT_ENABLED,
        PORT_DISABLING,
        PORT_ENABLING,
    };

    struct InputBufferInfo {
        android::IOMX::buffer_id bufferId = nullptr;
        android::sp<android::IMemory> mem;
        void* data = nullptr;
        std::size_t size = 0;
        BufferStatus status = OWNED_BY_US;
    };

    struct OutputBufferInfo {
        android::IOMX::buffer_id bufferId = nullptr;
        android::sp<android::GraphicBuffer> graphicBuffer;
        ANativeWindowBuffer* nativeBuffer = nullptr;
        BufferStatus status = OWNED_BY_US;
    };

    struct InputPacket {
        std::vector<uint8_t> bytes;
        int64_t timestampUs = 0;
        OMX_U32 omxFlags = 0;
        bool isCodecConfig = false;
        bool isIdr = false;
    };

    class Observer : public android::BnOMXObserver {
    public:
        explicit Observer(AsyncOMXDecoder* owner);
        void detach();
        void onMessage(const android::omx_message& msg) override;

    private:
        std::mutex ownerMutex_;
        AsyncOMXDecoder* owner_;
    };

    static constexpr OMX_U32 kPortIndexInput = 0;
    static constexpr OMX_U32 kPortIndexOutput = 1;

    void onOmxMessage(const android::omx_message& msg);
    void workerMain(int width, int height, int fps);

    android::status_t setupOnWorker(int width, int height, int fps);
    android::status_t configureNvidiaLowLatency();
    android::status_t setVideoPortFormatType(OMX_U32 portIndex,
                                             OMX_VIDEO_CODINGTYPE compressionFormat,
                                             OMX_COLOR_FORMATTYPE colorFormat);
    android::status_t setSupportedOutputFormat();
    android::status_t setVideoFormatOnPort(OMX_U32 portIndex,
                                           int width,
                                           int height,
                                           OMX_VIDEO_CODINGTYPE compressionFormat);
    android::status_t setMinInputBufferSize(std::size_t size);
    android::status_t allocateInputBuffers();
    android::status_t allocateOutputBuffersFromNativeWindow();
    void applyOutputCrop();
    void submitAvailableOutputBuffers();
    void beginOutputPortReconfig();
    void completeOutputPortDisable();
    void completeOutputPortEnable();
    void freeOutputBuffersNotOwnedByComponent();
    void freeAllInputBuffers();
    void freeAllOutputBuffers();

    bool waitForCmdComplete(OMX_COMMANDTYPE cmd, OMX_U32 data, int timeoutMs);
    void handleOmxMessage(const android::omx_message& msg);
    void handleFillBufferDone(const android::omx_message& msg);
    void handleEmptyBufferDone(const android::omx_message& msg);
    void feedAvailableInputBuffers();
    void teardownOnWorker();

    InputBufferInfo* findFreeInputBuffer();
    InputBufferInfo* findInputBuffer(android::IOMX::buffer_id id);
    OutputBufferInfo* findOutputBuffer(android::IOMX::buffer_id id);
    OutputBufferInfo* findOutputBufferByNative(ANativeWindowBuffer* nativeBuf);
    bool hasAnyInputBufferOwnedByComponent() const;
    bool hasAnyOutputBufferOwnedByComponent() const;
    void recyclePacketLocked(InputPacket&& pkt);

    android::sp<ANativeWindow> nativeWindow_;
    android::OMXClient* client_ = nullptr;
    android::sp<android::IOMX> omx_;
    android::IOMX::node_id node_ = nullptr;
    android::sp<Observer> observer_;
    android::sp<android::MemoryDealer> inputDealer_;

    std::string componentName_;
    std::vector<InputBufferInfo> inputBuffers_;
    std::vector<OutputBufferInfo> outputBuffers_;
    OutputPortState outputPortState_ = PORT_ENABLED;
    OMX_STATETYPE omxState_ = OMX_StateLoaded;

    std::thread workerThread_;
    std::mutex initMutex_;
    std::condition_variable initCv_;
    bool initCompleted_ = false;
    android::status_t initStatus_ = android::NO_INIT;

    std::mutex queueMutex_;
    std::condition_variable queueCv_;
    std::deque<android::omx_message> omxMessages_;
    std::deque<InputPacket> inputQueue_;
    std::vector<InputPacket> freePackets_;
    bool waitingForSync_ = false;
    std::size_t syncWaitDropped_ = 0;
    std::chrono::steady_clock::time_point syncWaitStarted_;

    std::atomic<bool> running_{false};
    std::atomic<bool> quitRequested_{false};
    std::atomic<bool> reconfiguringOutput_{false};
    bool fatalError_ = false;

    // Diagnostic counters (printed once in INFO summary on shutdown).
    android::status_t nvUseLowBufferErr_ = android::NAME_NOT_FOUND;
    android::status_t nvDisableDpbErr_ = android::NAME_NOT_FOUND;
    uint64_t submittedFrames_ = 0;
    uint64_t renderedFrames_ = 0;
    uint64_t droppedFrames_ = 0;
    uint32_t portReconfigs_ = 0;
};
