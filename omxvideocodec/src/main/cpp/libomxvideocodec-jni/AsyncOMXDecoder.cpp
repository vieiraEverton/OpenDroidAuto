#include "AsyncOMXDecoder.h"
#include "H264NalParser.h"

#include <Log.h>
#include <hardware/gralloc.h>
#include <media/stagefright/MediaDefs.h>
#include <media/stagefright/OMXCodec.h>
#include <media/stagefright/openmax/OMX_Component.h>
#include <media/stagefright/openmax/OMX_Core.h>
#include <media/stagefright/openmax/OMX_IVCommon.h>
#include <media/stagefright/openmax/OMX_Index.h>
#include <media/stagefright/openmax/OMX_Video.h>
#include <system/window.h>

#include <algorithm>
#include <cerrno>
#include <cstring>

using namespace android;

namespace {

constexpr std::size_t kMaxQueuedPackets = 24;
constexpr int64_t kMaxQueuedDurationUs = 500000;
constexpr std::size_t kMaxSyncWaitPackets = 8;
constexpr auto kMaxSyncWait = std::chrono::milliseconds(250);
constexpr std::size_t kMaxRecycledPackets = 16;
constexpr int kStateChangeTimeoutMs = 1500;

template <typename T>
void initOMXParams(T* params) {
    std::memset(params, 0, sizeof(T));
    params->nSize = sizeof(T);
    params->nVersion.s.nVersionMajor = 1;
    params->nVersion.s.nVersionMinor = 0;
    params->nVersion.s.nRevision = 0;
    params->nVersion.s.nStep = 0;
}

// Verified byte-for-byte against Honda Civic EXR 2016 libstagefright.so
// (ACodec::setupCodecForVideoTelephony @ 0x53a8c).
struct NvParamUseLowBuffer {
    OMX_U32 nSize;
    OMX_VERSIONTYPE nVersion;
    OMX_U32 nPortIndex;
    OMX_BOOL bEnable;
};

struct NvParamDisableDpb {
    OMX_U32 nSize;
    OMX_VERSIONTYPE nVersion;
    OMX_BOOL bEnable;
};

static_assert(sizeof(GraphicBuffer) == 124,
              "GraphicBuffer ABI mismatch with Honda ICS libui.so");
static_assert(sizeof(MemoryDealer) == 16,
              "MemoryDealer ABI mismatch with Honda ICS libbinder.so");
static_assert(sizeof(omx_message) == 40,
              "omx_message ABI mismatch with Honda ICS libmedia.so");
static_assert(sizeof(OMX_PARAM_PORTDEFINITIONTYPE) == 96,
              "OMX_PARAM_PORTDEFINITIONTYPE ABI mismatch with Honda ICS libstagefright.so");
static_assert(sizeof(NvParamUseLowBuffer) == 16,
              "NvParamUseLowBuffer must be 16 bytes");
static_assert(sizeof(NvParamDisableDpb) == 12,
              "NvParamDisableDpb must be 12 bytes");

inline std::size_t alignToPage(std::size_t bytes) {
    return (bytes + 4095u) & ~static_cast<std::size_t>(4095u);
}

inline bool isNvidiaComponent(const std::string& name) {
    return name.compare(0, 11, "OMX.Nvidia.") == 0;
}

} // namespace

// -----------------------------------------------------------------------------
// Observer (runs on mediaserver Binder thread — must NEVER block)
// -----------------------------------------------------------------------------

AsyncOMXDecoder::Observer::Observer(AsyncOMXDecoder* owner) : owner_(owner) {}

void AsyncOMXDecoder::Observer::detach() {
    std::lock_guard<std::mutex> lock(ownerMutex_);
    owner_ = nullptr;
}

void AsyncOMXDecoder::Observer::onMessage(const omx_message& msg) {
    std::lock_guard<std::mutex> lock(ownerMutex_);
    if (owner_ != nullptr) {
        owner_->onOmxMessage(msg);
    }
}

// -----------------------------------------------------------------------------
// Lifecycle
// -----------------------------------------------------------------------------

AsyncOMXDecoder::AsyncOMXDecoder() = default;

AsyncOMXDecoder::~AsyncOMXDecoder() {
    shutdown();
}

status_t AsyncOMXDecoder::init(const sp<ANativeWindow>& nativeWindow,
                               int width,
                               int height,
                               int fps) {
    if (nativeWindow.get() == nullptr || width <= 0 || height <= 0) {
        Log_e("AsyncOMXDecoder::init invalid window (%p) or size (%dx%d)",
              nativeWindow.get(), width, height);
        return -EINVAL;
    }

    nativeWindow_ = nativeWindow;
    quitRequested_.store(false, std::memory_order_release);
    initCompleted_ = false;
    initStatus_ = NO_INIT;

    workerThread_ = std::thread(&AsyncOMXDecoder::workerMain, this, width, height, fps);

    std::unique_lock<std::mutex> lock(initMutex_);
    initCv_.wait(lock, [this]() { return initCompleted_; });
    const status_t status = initStatus_;
    lock.unlock();

    if (status != OK) {
        shutdown();
    }
    return status;
}

void AsyncOMXDecoder::shutdown() {
    quitRequested_.store(true, std::memory_order_release);
    running_.store(false, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lock(queueMutex_);
        queueCv_.notify_all();
    }
    if (workerThread_.joinable()) {
        workerThread_.join();
    }
    nativeWindow_.clear();
}

void AsyncOMXDecoder::onOmxMessage(const omx_message& msg) {
    std::lock_guard<std::mutex> lock(queueMutex_);
    omxMessages_.push_back(msg);
    queueCv_.notify_one();
}

void AsyncOMXDecoder::recyclePacketLocked(InputPacket&& pkt) {
    if (freePackets_.size() < kMaxRecycledPackets) {
        pkt.bytes.clear();
        pkt.timestampUs = 0;
        pkt.omxFlags = 0;
        pkt.isCodecConfig = false;
        pkt.isIdr = false;
        freePackets_.push_back(std::move(pkt));
    }
}

void AsyncOMXDecoder::queueFrame(const uint8_t* data, std::size_t size, int64_t timestampUs) {
    if (data == nullptr || size == 0 ||
        quitRequested_.load(std::memory_order_acquire) ||
        !running_.load(std::memory_order_acquire)) {
        return;
    }

    const h264::NalInfo nal = h264::inspectNalUnits(data, size);
    const bool pureConfig = h264::isPureCodecConfig(nal);
    OMX_U32 flags = OMX_BUFFERFLAG_ENDOFFRAME;
    if (pureConfig) {
        flags |= OMX_BUFFERFLAG_CODECCONFIG;
    } else if (nal.hasIdr) {
        flags |= OMX_BUFFERFLAG_SYNCFRAME;
    }

    std::lock_guard<std::mutex> lock(queueMutex_);
    if (quitRequested_.load(std::memory_order_acquire)) {
        return;
    }

    bool durationExceeded = false;
    if (!inputQueue_.empty() && timestampUs > 0 && inputQueue_.front().timestampUs > 0 &&
        timestampUs > inputQueue_.front().timestampUs) {
        durationExceeded = (timestampUs - inputQueue_.front().timestampUs) > kMaxQueuedDurationUs;
    }

    const bool reconfiguring = reconfiguringOutput_.load(std::memory_order_acquire);
    if (!reconfiguring && !waitingForSync_ &&
        (inputQueue_.size() >= kMaxQueuedPackets || durationExceeded)) {
        // Drop stale non-config frames to bound latency, preserving any codec-config packet.
        std::deque<InputPacket> preserved;
        std::size_t droppedNow = 0;
        while (!inputQueue_.empty()) {
            InputPacket p = std::move(inputQueue_.front());
            inputQueue_.pop_front();
            if (p.isCodecConfig) {
                preserved.push_back(std::move(p));
            } else {
                ++droppedNow;
                recyclePacketLocked(std::move(p));
            }
        }
        inputQueue_ = std::move(preserved);
        droppedFrames_ += droppedNow;
        waitingForSync_ = true;
        syncWaitDropped_ = 0;
        syncWaitStarted_ = std::chrono::steady_clock::now();
        if (Log::isWarn()) {
            Log_w("AsyncOMXDecoder backlog exceeded (%zu dropped); waiting briefly for IDR",
                  droppedNow);
        }
    }

    if (waitingForSync_ && !nal.hasCodecConfig && !nal.hasIdr) {
        const bool expired = syncWaitDropped_ >= kMaxSyncWaitPackets ||
                             (std::chrono::steady_clock::now() - syncWaitStarted_) >= kMaxSyncWait;
        if (!expired) {
            ++droppedFrames_;
            ++syncWaitDropped_;
            return;
        }
        waitingForSync_ = false;
        syncWaitDropped_ = 0;
        if (Log::isWarn()) {
            Log_w("AsyncOMXDecoder IDR wait expired; resuming feed");
        }
    }

    if (nal.hasIdr && waitingForSync_) {
        waitingForSync_ = false;
        syncWaitDropped_ = 0;
    }

    InputPacket pkt;
    if (!freePackets_.empty()) {
        pkt = std::move(freePackets_.back());
        freePackets_.pop_back();
    }
    pkt.bytes.assign(data, data + size);
    pkt.timestampUs = timestampUs;
    pkt.omxFlags = flags;
    pkt.isCodecConfig = pureConfig;
    pkt.isIdr = nal.hasIdr;

    inputQueue_.push_back(std::move(pkt));
    queueCv_.notify_one();
}

// -----------------------------------------------------------------------------
// Worker thread
// -----------------------------------------------------------------------------

void AsyncOMXDecoder::workerMain(int width, int height, int fps) {
    const status_t err = setupOnWorker(width, height, fps);

    {
        std::lock_guard<std::mutex> lock(initMutex_);
        initStatus_ = err;
        initCompleted_ = true;
        if (err == OK) {
            running_.store(true, std::memory_order_release);
        }
    }
    initCv_.notify_one();

    if (err != OK) {
        teardownOnWorker();
        return;
    }

    while (!quitRequested_.load(std::memory_order_acquire) && !fatalError_) {
        // 1. Drain all pending OMX events/callbacks first (never starve FILL_BUFFER_DONE).
        bool processedAny = false;
        while (!quitRequested_.load(std::memory_order_acquire) && !fatalError_) {
            omx_message msg;
            {
                std::lock_guard<std::mutex> lock(queueMutex_);
                if (omxMessages_.empty()) {
                    break;
                }
                msg = omxMessages_.front();
                omxMessages_.pop_front();
            }
            handleOmxMessage(msg);
            processedAny = true;
        }

        if (quitRequested_.load(std::memory_order_acquire) || fatalError_) {
            break;
        }

        // 2. Feed any available input buffers when output port is active.
        if (outputPortState_ == PORT_ENABLED && omxState_ == OMX_StateExecuting) {
            feedAvailableInputBuffers();
        }

        if (processedAny) {
            continue;
        }

        // 3. Sleep until an OMX callback arrives, a new frame arrives, or shutdown is requested.
        std::unique_lock<std::mutex> lock(queueMutex_);
        const bool canFeedNow = (outputPortState_ == PORT_ENABLED) &&
                                (omxState_ == OMX_StateExecuting) &&
                                (findFreeInputBuffer() != nullptr);
        queueCv_.wait(lock, [this, canFeedNow]() {
            if (quitRequested_.load(std::memory_order_acquire)) {
                return true;
            }
            if (!omxMessages_.empty()) {
                return true;
            }
            if (canFeedNow && !inputQueue_.empty()) {
                return true;
            }
            return false;
        });
    }

    running_.store(false, std::memory_order_release);
    teardownOnWorker();
}

// -----------------------------------------------------------------------------
// Setup (replicates Honda ICS ACodec + Nvidia VideoTelephony low-latency params)
// -----------------------------------------------------------------------------

status_t AsyncOMXDecoder::setupOnWorker(int width, int height, int fps) {
    if (Log::isInfo()) {
        Log_i("AsyncOMXDecoder setup: %dx%d @ %d fps", width, height, fps);
    }

    client_ = new OMXClient();
    status_t err = client_->connect();
    if (err != OK) {
        Log_e("AsyncOMXDecoder OMXClient::connect failed: %d", err);
        return err;
    }

    omx_ = client_->interface();
    if (omx_.get() == nullptr) {
        Log_e("AsyncOMXDecoder OMXClient interface is null");
        return NO_INIT;
    }

    observer_ = new Observer(this);

    Vector<String8> matchingCodecs;
    OMXCodec::findMatchingCodecs(MEDIA_MIMETYPE_VIDEO_AVC,
                                 false /* createEncoder */,
                                 nullptr,
                                 OMXCodec::kHardwareCodecsOnly,
                                 &matchingCodecs);
    if (matchingCodecs.isEmpty()) {
        matchingCodecs.push(String8("OMX.Nvidia.h264.decode"));
    }

    err = NO_INIT;
    for (size_t i = 0; i < matchingCodecs.size(); ++i) {
        const char* candidate = matchingCodecs[i].string();
        if (candidate == nullptr || std::strncmp(candidate, "OMX.google.", 11) == 0) {
            continue;
        }
        // Skip secure decoders for non-DRM projection streams.
        if (std::strstr(candidate, ".secure") != nullptr) {
            continue;
        }
        IOMX::node_id node = nullptr;
        err = omx_->allocateNode(candidate, observer_, &node);
        if (err == OK && node != nullptr) {
            node_ = node;
            componentName_ = candidate;
            break;
        }
        if (Log::isDebug()) {
            Log_d("AsyncOMXDecoder allocateNode(%s) unavailable: %d", candidate, err);
        }
    }

    if (node_ == nullptr) {
        Log_e("AsyncOMXDecoder failed to allocate any HW AVC decoder (err=%d)", err);
        return err != OK ? err : NO_INIT;
    }

    if (Log::isInfo()) {
        Log_i("AsyncOMXDecoder allocated component: %s", componentName_.c_str());
    }

    OMXCodec::setComponentRole(omx_, node_, false, MEDIA_MIMETYPE_VIDEO_AVC);

    // Enable Nvidia Tegra 3 low-latency / no-DPB-reordering parameters before IDLE.
    if (isNvidiaComponent(componentName_)) {
        configureNvidiaLowLatency();
    }

    err = setVideoPortFormatType(kPortIndexInput, OMX_VIDEO_CodingAVC, OMX_COLOR_FormatUnused);
    if (err != OK) {
        Log_e("AsyncOMXDecoder setVideoPortFormatType(input) failed: %d", err);
        return err;
    }

    err = setSupportedOutputFormat();
    if (err != OK) {
        Log_e("AsyncOMXDecoder setSupportedOutputFormat failed: %d", err);
        return err;
    }

    err = setVideoFormatOnPort(kPortIndexInput, width, height, OMX_VIDEO_CodingAVC);
    if (err != OK) {
        Log_e("AsyncOMXDecoder setVideoFormatOnPort(input) failed: %d", err);
        return err;
    }

    err = setVideoFormatOnPort(kPortIndexOutput, width, height, OMX_VIDEO_CodingUnused);
    if (err != OK) {
        Log_e("AsyncOMXDecoder setVideoFormatOnPort(output) failed: %d", err);
        return err;
    }

    const std::size_t minInputSize =
            std::max<std::size_t>(65536u, static_cast<std::size_t>(width) * static_cast<std::size_t>(height) * 3u / 2u);
    setMinInputBufferSize(minInputSize);

    err = omx_->enableGraphicBuffers(node_, kPortIndexOutput, OMX_TRUE);
    if (err != OK) {
        Log_e("AsyncOMXDecoder enableGraphicBuffers(output) failed: %d", err);
        return err;
    }

    // Transition LOADED -> IDLE while populating input + ANativeWindow output ports.
    err = omx_->sendCommand(node_, OMX_CommandStateSet, OMX_StateIdle);
    if (err != OK) {
        Log_e("AsyncOMXDecoder sendCommand(OMX_StateIdle) failed: %d", err);
        return err;
    }

    err = allocateInputBuffers();
    if (err != OK) {
        Log_e("AsyncOMXDecoder allocateInputBuffers failed: %d", err);
        return err;
    }

    err = allocateOutputBuffersFromNativeWindow();
    if (err != OK) {
        Log_e("AsyncOMXDecoder allocateOutputBuffersFromNativeWindow failed: %d", err);
        return err;
    }

    if (!waitForCmdComplete(OMX_CommandStateSet, OMX_StateIdle, kStateChangeTimeoutMs)) {
        Log_e("AsyncOMXDecoder timeout waiting for OMX_StateIdle");
        return TIMED_OUT;
    }
    omxState_ = OMX_StateIdle;

    err = omx_->sendCommand(node_, OMX_CommandStateSet, OMX_StateExecuting);
    if (err != OK) {
        Log_e("AsyncOMXDecoder sendCommand(OMX_StateExecuting) failed: %d", err);
        return err;
    }

    if (!waitForCmdComplete(OMX_CommandStateSet, OMX_StateExecuting, kStateChangeTimeoutMs)) {
        Log_e("AsyncOMXDecoder timeout waiting for OMX_StateExecuting");
        return TIMED_OUT;
    }
    omxState_ = OMX_StateExecuting;
    outputPortState_ = PORT_ENABLED;

    applyOutputCrop();
    submitAvailableOutputBuffers();

    if (Log::isInfo()) {
        Log_i("AsyncOMXDecoder ready: component=%s inBufs=%zu outBufs=%zu uselowbuffer=%d disabledpb=%d",
              componentName_.c_str(),
              inputBuffers_.size(),
              outputBuffers_.size(),
              nvUseLowBufferErr_,
              nvDisableDpbErr_);
    }
    return OK;
}

status_t AsyncOMXDecoder::configureNvidiaLowLatency() {
    OMX_INDEXTYPE extIndex = OMX_IndexMax;

    nvUseLowBufferErr_ = omx_->getExtensionIndex(
            node_, "OMX.Nvidia.index.param.uselowbuffer", &extIndex);
    if (nvUseLowBufferErr_ == OK) {
        NvParamUseLowBuffer param;
        initOMXParams(&param);
        param.nPortIndex = kPortIndexInput;
        param.bEnable = OMX_TRUE;
        nvUseLowBufferErr_ = omx_->setParameter(node_, extIndex, &param, sizeof(param));
    }

    extIndex = OMX_IndexMax;
    nvDisableDpbErr_ = omx_->getExtensionIndex(
            node_, "OMX.Nvidia.index.param.h264disabledpb", &extIndex);
    if (nvDisableDpbErr_ == OK) {
        NvParamDisableDpb param;
        initOMXParams(&param);
        param.bEnable = OMX_TRUE;
        nvDisableDpbErr_ = omx_->setParameter(node_, extIndex, &param, sizeof(param));
    }

    if (Log::isInfo()) {
        Log_i("AsyncOMXDecoder Nvidia low-latency params: uselowbuffer=%d, h264disabledpb=%d",
              nvUseLowBufferErr_, nvDisableDpbErr_);
    }
    return OK;
}

status_t AsyncOMXDecoder::setVideoPortFormatType(OMX_U32 portIndex,
                                                 OMX_VIDEO_CODINGTYPE compressionFormat,
                                                 OMX_COLOR_FORMATTYPE colorFormat) {
    OMX_VIDEO_PARAM_PORTFORMATTYPE format;
    initOMXParams(&format);
    format.nPortIndex = portIndex;

    for (OMX_U32 index = 0;; ++index) {
        format.nIndex = index;
        status_t err = omx_->getParameter(node_, OMX_IndexParamVideoPortFormat, &format, sizeof(format));
        if (err != OK) {
            return err;
        }
        if (format.eCompressionFormat == compressionFormat &&
            (colorFormat == OMX_COLOR_FormatUnused || format.eColorFormat == colorFormat)) {
            return omx_->setParameter(node_, OMX_IndexParamVideoPortFormat, &format, sizeof(format));
        }
    }
}

status_t AsyncOMXDecoder::setSupportedOutputFormat() {
    OMX_VIDEO_PARAM_PORTFORMATTYPE format;
    initOMXParams(&format);
    format.nPortIndex = kPortIndexOutput;
    format.nIndex = 0;

    status_t err = omx_->getParameter(node_, OMX_IndexParamVideoPortFormat, &format, sizeof(format));
    if (err != OK) {
        return err;
    }
    return omx_->setParameter(node_, OMX_IndexParamVideoPortFormat, &format, sizeof(format));
}

status_t AsyncOMXDecoder::setVideoFormatOnPort(OMX_U32 portIndex,
                                               int width,
                                               int height,
                                               OMX_VIDEO_CODINGTYPE compressionFormat) {
    OMX_PARAM_PORTDEFINITIONTYPE def;
    initOMXParams(&def);
    def.nPortIndex = portIndex;

    status_t err = omx_->getParameter(node_, OMX_IndexParamPortDefinition, &def, sizeof(def));
    if (err != OK) {
        return err;
    }

    def.format.video.nFrameWidth = static_cast<OMX_U32>(width);
    def.format.video.nFrameHeight = static_cast<OMX_U32>(height);
    def.format.video.nStride = static_cast<OMX_S32>(width);
    def.format.video.nSliceHeight = static_cast<OMX_U32>(height);
    if (portIndex == kPortIndexInput) {
        def.format.video.eCompressionFormat = compressionFormat;
        def.format.video.eColorFormat = OMX_COLOR_FormatUnused;
    } else {
        def.format.video.eCompressionFormat = OMX_VIDEO_CodingUnused;
    }

    return omx_->setParameter(node_, OMX_IndexParamPortDefinition, &def, sizeof(def));
}

status_t AsyncOMXDecoder::setMinInputBufferSize(std::size_t size) {
    OMX_PARAM_PORTDEFINITIONTYPE def;
    initOMXParams(&def);
    def.nPortIndex = kPortIndexInput;

    status_t err = omx_->getParameter(node_, OMX_IndexParamPortDefinition, &def, sizeof(def));
    if (err != OK) {
        return err;
    }
    if (def.nBufferSize >= size) {
        return OK;
    }
    def.nBufferSize = static_cast<OMX_U32>(size);
    return omx_->setParameter(node_, OMX_IndexParamPortDefinition, &def, sizeof(def));
}

status_t AsyncOMXDecoder::allocateInputBuffers() {
    OMX_PARAM_PORTDEFINITIONTYPE def;
    initOMXParams(&def);
    def.nPortIndex = kPortIndexInput;

    status_t err = omx_->getParameter(node_, OMX_IndexParamPortDefinition, &def, sizeof(def));
    if (err != OK) {
        return err;
    }
    if (def.nBufferCountActual == 0 || def.nBufferSize == 0) {
        return BAD_VALUE;
    }

    const std::size_t alignedBufSize = alignToPage(def.nBufferSize);
    const std::size_t totalSize = alignedBufSize * def.nBufferCountActual;
    inputDealer_ = new MemoryDealer(totalSize, "AsyncOMXIn");

    inputBuffers_.clear();
    inputBuffers_.reserve(def.nBufferCountActual);

    for (OMX_U32 i = 0; i < def.nBufferCountActual; ++i) {
        sp<IMemory> mem = inputDealer_->allocate(def.nBufferSize);
        if (mem.get() == nullptr || mem->pointer() == nullptr) {
            Log_e("AsyncOMXDecoder MemoryDealer::allocate(%u) failed at %u", def.nBufferSize, i);
            return NO_MEMORY;
        }

        IOMX::buffer_id bufId = nullptr;
        // Honda Tegra 3 mediaserver expects allocateBufferWithBackup on port 0 (matches ACodec).
        err = omx_->allocateBufferWithBackup(node_, kPortIndexInput, mem, &bufId);
        if (err != OK) {
            err = omx_->useBuffer(node_, kPortIndexInput, mem, &bufId);
        }
        if (err != OK || bufId == nullptr) {
            Log_e("AsyncOMXDecoder allocateInputBuffer %u failed: %d", i, err);
            return err != OK ? err : NO_MEMORY;
        }

        InputBufferInfo info;
        info.bufferId = bufId;
        info.mem = mem;
        info.data = mem->pointer();
        info.size = def.nBufferSize;
        info.status = OWNED_BY_US;
        inputBuffers_.push_back(std::move(info));
    }

    return OK;
}

status_t AsyncOMXDecoder::allocateOutputBuffersFromNativeWindow() {
    OMX_PARAM_PORTDEFINITIONTYPE def;
    initOMXParams(&def);
    def.nPortIndex = kPortIndexOutput;

    status_t err = omx_->getParameter(node_, OMX_IndexParamPortDefinition, &def, sizeof(def));
    if (err != OK) {
        return err;
    }

    err = native_window_set_scaling_mode(
            nativeWindow_.get(), NATIVE_WINDOW_SCALING_MODE_SCALE_TO_WINDOW);
    if (err != OK) {
        Log_e("AsyncOMXDecoder native_window_set_scaling_mode failed: %d", err);
        return err;
    }

    err = native_window_set_buffers_geometry(
            nativeWindow_.get(),
            static_cast<int>(def.format.video.nFrameWidth),
            static_cast<int>(def.format.video.nFrameHeight),
            static_cast<int>(def.format.video.eColorFormat));
    if (err != OK) {
        Log_e("AsyncOMXDecoder native_window_set_buffers_geometry(%ux%u fmt=0x%x) failed: %d",
              def.format.video.nFrameWidth,
              def.format.video.nFrameHeight,
              def.format.video.eColorFormat,
              err);
        return err;
    }

    OMX_U32 usage = 0;
    err = omx_->getGraphicBufferUsage(node_, kPortIndexOutput, &usage);
    if (err != OK) {
        if (Log::isWarn()) {
            Log_w("AsyncOMXDecoder getGraphicBufferUsage failed (%d); using default usage", err);
        }
        usage = 0;
    }

    // Matches Honda ICS ACodec::allocateOutputBuffersFromNativeWindow (usage | 0x2100).
    const int finalUsage = static_cast<int>(usage | GRALLOC_USAGE_HW_TEXTURE | GRALLOC_USAGE_EXTERNAL_DISP);
    err = native_window_set_usage(nativeWindow_.get(), finalUsage);
    if (err != OK) {
        Log_e("AsyncOMXDecoder native_window_set_usage(0x%x) failed: %d", finalUsage, err);
        return err;
    }

    int minUndequeuedBufs = 0;
    err = nativeWindow_->query(
            nativeWindow_.get(), NATIVE_WINDOW_MIN_UNDEQUEUED_BUFFERS, &minUndequeuedBufs);
    if (err != OK) {
        Log_e("AsyncOMXDecoder query(MIN_UNDEQUEUED_BUFFERS) failed: %d", err);
        return err;
    }
    if (minUndequeuedBufs < 0) {
        minUndequeuedBufs = 0;
    }

    const OMX_U32 neededBuffers = def.nBufferCountMin + static_cast<OMX_U32>(minUndequeuedBufs);
    if (def.nBufferCountActual < neededBuffers) {
        def.nBufferCountActual = neededBuffers;
        err = omx_->setParameter(node_, OMX_IndexParamPortDefinition, &def, sizeof(def));
        if (err != OK) {
            Log_e("AsyncOMXDecoder setParameter(nBufferCountActual=%u) failed: %d",
                  def.nBufferCountActual, err);
            return err;
        }
    }

    err = native_window_set_buffer_count(nativeWindow_.get(), def.nBufferCountActual);
    if (err != OK) {
        Log_e("AsyncOMXDecoder native_window_set_buffer_count(%u) failed: %d",
              def.nBufferCountActual, err);
        return err;
    }

    outputBuffers_.clear();
    outputBuffers_.reserve(def.nBufferCountActual);

    for (OMX_U32 i = 0; i < def.nBufferCountActual; ++i) {
        ANativeWindowBuffer* buf = nullptr;
        err = nativeWindow_->dequeueBuffer(nativeWindow_.get(), &buf);
        if (err != OK || buf == nullptr) {
            Log_e("AsyncOMXDecoder dequeueBuffer %u/%u failed: %d", i, def.nBufferCountActual, err);
            return err != OK ? err : NO_MEMORY;
        }

        sp<GraphicBuffer> graphicBuffer(new GraphicBuffer(buf, false));
        IOMX::buffer_id bufId = nullptr;
        err = omx_->useGraphicBuffer(node_, kPortIndexOutput, graphicBuffer, &bufId);
        if (err != OK || bufId == nullptr) {
            Log_e("AsyncOMXDecoder useGraphicBuffer %u failed: %d", i, err);
            nativeWindow_->cancelBuffer(nativeWindow_.get(), buf);
            return err != OK ? err : NO_MEMORY;
        }

        OutputBufferInfo info;
        info.bufferId = bufId;
        info.graphicBuffer = graphicBuffer;
        info.nativeBuffer = buf;
        info.status = OWNED_BY_US;
        outputBuffers_.push_back(std::move(info));
    }

    // Cancel minUndequeuedBufs back to ANativeWindow so dequeueBuffer never deadlocks.
    const std::size_t cancelStart =
            outputBuffers_.size() > static_cast<std::size_t>(minUndequeuedBufs)
                    ? outputBuffers_.size() - static_cast<std::size_t>(minUndequeuedBufs)
                    : 0;
    for (std::size_t i = cancelStart; i < outputBuffers_.size(); ++i) {
        status_t cancelErr = nativeWindow_->cancelBuffer(
                nativeWindow_.get(), outputBuffers_[i].graphicBuffer->getNativeBuffer());
        if (cancelErr != OK) {
            Log_e("AsyncOMXDecoder initial cancelBuffer %zu failed: %d", i, cancelErr);
            return cancelErr;
        }
        outputBuffers_[i].status = OWNED_BY_NATIVE_WINDOW;
    }

    if (Log::isInfo()) {
        Log_i("AsyncOMXDecoder output port: %ux%u fmt=0x%x totalBufs=%zu minUndequeued=%d",
              def.format.video.nFrameWidth,
              def.format.video.nFrameHeight,
              def.format.video.eColorFormat,
              outputBuffers_.size(),
              minUndequeuedBufs);
    }

    return OK;
}

void AsyncOMXDecoder::applyOutputCrop() {
    if (nativeWindow_.get() == nullptr || omx_.get() == nullptr || node_ == nullptr) {
        return;
    }
    OMX_CONFIG_RECTTYPE rect;
    initOMXParams(&rect);
    rect.nPortIndex = kPortIndexOutput;

    status_t err = omx_->getConfig(node_, OMX_IndexConfigCommonOutputCrop, &rect, sizeof(rect));
    if (err != OK || rect.nWidth == 0 || rect.nHeight == 0) {
        return;
    }

    android_native_rect_t crop;
    crop.left = rect.nLeft;
    crop.top = rect.nTop;
    crop.right = rect.nLeft + static_cast<int32_t>(rect.nWidth);
    crop.bottom = rect.nTop + static_cast<int32_t>(rect.nHeight);
    err = native_window_set_crop(nativeWindow_.get(), &crop);
    if (Log::isDebug()) {
        Log_d("AsyncOMXDecoder applyOutputCrop [%d,%d,%d,%d] ret=%d",
              crop.left, crop.top, crop.right, crop.bottom, err);
    }
}

void AsyncOMXDecoder::submitAvailableOutputBuffers() {
    for (auto& info : outputBuffers_) {
        if (info.status == OWNED_BY_US && info.bufferId != nullptr) {
            status_t err = omx_->fillBuffer(node_, info.bufferId);
            if (err == OK) {
                info.status = OWNED_BY_COMPONENT;
            } else {
                Log_e("AsyncOMXDecoder fillBuffer failed: %d", err);
                fatalError_ = true;
                return;
            }
        }
    }
}

// -----------------------------------------------------------------------------
// Message & Port Settings Changed handling
// -----------------------------------------------------------------------------

bool AsyncOMXDecoder::waitForCmdComplete(OMX_COMMANDTYPE cmd, OMX_U32 data, int timeoutMs) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);

    while (true) {
        omx_message msg;
        {
            std::unique_lock<std::mutex> lock(queueMutex_);
            if (omxMessages_.empty()) {
                if (!queueCv_.wait_until(lock, deadline, [this]() {
                        return !omxMessages_.empty();
                    })) {
                    return false;
                }
            }
            msg = omxMessages_.front();
            omxMessages_.pop_front();
        }

        if (msg.type == omx_message::EVENT) {
            if (msg.u.event_data.event == OMX_EventCmdComplete &&
                msg.u.event_data.data1 == static_cast<OMX_U32>(cmd) &&
                msg.u.event_data.data2 == data) {
                return true;
            }
            if (msg.u.event_data.event == OMX_EventError) {
                Log_e("AsyncOMXDecoder OMX_EventError while waiting for cmd %d: 0x%x / 0x%x",
                      cmd, msg.u.event_data.data1, msg.u.event_data.data2);
                return false;
            }
        } else if (msg.type == omx_message::EMPTY_BUFFER_DONE) {
            handleEmptyBufferDone(msg);
        } else if (msg.type == omx_message::FILL_BUFFER_DONE) {
            OutputBufferInfo* out = findOutputBuffer(msg.u.extended_buffer_data.buffer);
            if (out != nullptr) {
                out->status = OWNED_BY_US;
            }
        }
    }
}

void AsyncOMXDecoder::handleOmxMessage(const omx_message& msg) {
    switch (msg.type) {
        case omx_message::EMPTY_BUFFER_DONE:
            handleEmptyBufferDone(msg);
            break;

        case omx_message::FILL_BUFFER_DONE:
            handleFillBufferDone(msg);
            break;

        case omx_message::EVENT: {
            const OMX_EVENTTYPE ev = msg.u.event_data.event;
            const OMX_U32 data1 = msg.u.event_data.data1;
            const OMX_U32 data2 = msg.u.event_data.data2;

            if (ev == OMX_EventPortSettingsChanged && data1 == kPortIndexOutput) {
                if (data2 == OMX_IndexConfigCommonOutputCrop) {
                    applyOutputCrop();
                } else if (data2 == 0 || data2 == OMX_IndexParamPortDefinition) {
                    beginOutputPortReconfig();
                }
            } else if (ev == OMX_EventCmdComplete) {
                if (data1 == OMX_CommandPortDisable && data2 == kPortIndexOutput &&
                    outputPortState_ == PORT_DISABLING) {
                    completeOutputPortDisable();
                } else if (data1 == OMX_CommandPortEnable && data2 == kPortIndexOutput &&
                           outputPortState_ == PORT_ENABLING) {
                    completeOutputPortEnable();
                }
            } else if (ev == OMX_EventError) {
                Log_e("AsyncOMXDecoder OMX_EventError data1=0x%x data2=0x%x", data1, data2);
                fatalError_ = true;
            }
            break;
        }
    }
}

void AsyncOMXDecoder::handleEmptyBufferDone(const omx_message& msg) {
    InputBufferInfo* info = findInputBuffer(msg.u.buffer_data.buffer);
    if (info != nullptr) {
        info->status = OWNED_BY_US;
    }
}

void AsyncOMXDecoder::handleFillBufferDone(const omx_message& msg) {
    OutputBufferInfo* info = findOutputBuffer(msg.u.extended_buffer_data.buffer);
    if (info == nullptr) {
        return;
    }
    info->status = OWNED_BY_US;

    if (outputPortState_ == PORT_DISABLING) {
        // Return buffer to ANativeWindow and free it so PortDisable can complete.
        if (nativeWindow_.get() != nullptr && info->graphicBuffer.get() != nullptr) {
            nativeWindow_->cancelBuffer(nativeWindow_.get(), info->graphicBuffer->getNativeBuffer());
            info->status = OWNED_BY_NATIVE_WINDOW;
        }
        omx_->freeBuffer(node_, kPortIndexOutput, info->bufferId);
        info->bufferId = nullptr;
        info->graphicBuffer.clear();
        info->nativeBuffer = nullptr;
        return;
    }

    if (outputPortState_ != PORT_ENABLED || quitRequested_.load(std::memory_order_acquire)) {
        return;
    }

    if (msg.u.extended_buffer_data.range_length > 0 && nativeWindow_.get() != nullptr) {
        native_window_set_buffers_timestamp(nativeWindow_.get(), NATIVE_WINDOW_TIMESTAMP_AUTO);
        status_t err = nativeWindow_->queueBuffer(
                nativeWindow_.get(), info->graphicBuffer->getNativeBuffer());
        if (err != OK) {
            Log_w("AsyncOMXDecoder queueBuffer failed (%d); stopping render", err);
            fatalError_ = true;
            return;
        }
        info->status = OWNED_BY_NATIVE_WINDOW;
        ++renderedFrames_;

        // Dequeue next available GraphicBuffer from SurfaceFlinger and hand it to OMX.
        ANativeWindowBuffer* nextNative = nullptr;
        err = nativeWindow_->dequeueBuffer(nativeWindow_.get(), &nextNative);
        if (err != OK || nextNative == nullptr) {
            Log_w("AsyncOMXDecoder dequeueBuffer failed (%d); stopping render", err);
            fatalError_ = true;
            return;
        }
        OutputBufferInfo* nextInfo = findOutputBufferByNative(nextNative);
        if (nextInfo == nullptr || nextInfo->bufferId == nullptr) {
            Log_e("AsyncOMXDecoder dequeued unknown ANativeWindowBuffer %p", nextNative);
            nativeWindow_->cancelBuffer(nativeWindow_.get(), nextNative);
            fatalError_ = true;
            return;
        }
        nextInfo->status = OWNED_BY_COMPONENT;
        err = omx_->fillBuffer(node_, nextInfo->bufferId);
        if (err != OK) {
            nextInfo->status = OWNED_BY_US;
            Log_e("AsyncOMXDecoder fillBuffer after dequeue failed: %d", err);
            fatalError_ = true;
        }
    } else {
        // Empty output buffer (e.g. codec metadata/zero-length) -> re-submit directly.
        info->status = OWNED_BY_COMPONENT;
        status_t err = omx_->fillBuffer(node_, info->bufferId);
        if (err != OK) {
            info->status = OWNED_BY_US;
            Log_e("AsyncOMXDecoder fillBuffer(empty) failed: %d", err);
            fatalError_ = true;
        }
    }
}

void AsyncOMXDecoder::beginOutputPortReconfig() {
    if (outputPortState_ != PORT_ENABLED) {
        return;
    }
    ++portReconfigs_;
    if (Log::isInfo()) {
        Log_i("AsyncOMXDecoder output port settings changed (#%u) -> disabling port 1",
              portReconfigs_);
    }
    outputPortState_ = PORT_DISABLING;
    reconfiguringOutput_.store(true, std::memory_order_release);
    status_t err = omx_->sendCommand(node_, OMX_CommandPortDisable, kPortIndexOutput);
    if (err != OK) {
        Log_e("AsyncOMXDecoder sendCommand(PortDisable) failed: %d", err);
        fatalError_ = true;
        return;
    }
    freeOutputBuffersNotOwnedByComponent();
}

void AsyncOMXDecoder::freeOutputBuffersNotOwnedByComponent() {
    for (auto& info : outputBuffers_) {
        if (info.bufferId == nullptr || info.status == OWNED_BY_COMPONENT) {
            continue;
        }
        if (info.status == OWNED_BY_US && nativeWindow_.get() != nullptr &&
            info.graphicBuffer.get() != nullptr) {
            nativeWindow_->cancelBuffer(nativeWindow_.get(), info.graphicBuffer->getNativeBuffer());
            info.status = OWNED_BY_NATIVE_WINDOW;
        }
        omx_->freeBuffer(node_, kPortIndexOutput, info.bufferId);
        info.bufferId = nullptr;
        info.graphicBuffer.clear();
        info.nativeBuffer = nullptr;
    }
}

void AsyncOMXDecoder::completeOutputPortDisable() {
    // Release any remaining entries before re-enabling the output port.
    freeOutputBuffersNotOwnedByComponent();
    outputBuffers_.clear();

    outputPortState_ = PORT_ENABLING;
    status_t err = omx_->sendCommand(node_, OMX_CommandPortEnable, kPortIndexOutput);
    if (err != OK) {
        Log_e("AsyncOMXDecoder sendCommand(PortEnable) failed: %d", err);
        fatalError_ = true;
        return;
    }

    err = allocateOutputBuffersFromNativeWindow();
    if (err != OK) {
        Log_e("AsyncOMXDecoder re-allocateOutputBuffers failed: %d", err);
        fatalError_ = true;
    }
}

void AsyncOMXDecoder::completeOutputPortEnable() {
    outputPortState_ = PORT_ENABLED;
    reconfiguringOutput_.store(false, std::memory_order_release);
    applyOutputCrop();
    submitAvailableOutputBuffers();
    if (Log::isInfo()) {
        Log_i("AsyncOMXDecoder output port re-enabled and resumed");
    }
}

void AsyncOMXDecoder::feedAvailableInputBuffers() {
    while (!quitRequested_.load(std::memory_order_acquire) &&
           !fatalError_ &&
           outputPortState_ == PORT_ENABLED) {
        InputBufferInfo* inBuf = findFreeInputBuffer();
        if (inBuf == nullptr) {
            return;
        }

        InputPacket pkt;
        {
            std::lock_guard<std::mutex> lock(queueMutex_);
            if (inputQueue_.empty()) {
                return;
            }
            pkt = std::move(inputQueue_.front());
            inputQueue_.pop_front();
        }

        std::size_t copyLen = pkt.bytes.size();
        if (copyLen > inBuf->size) {
            if (Log::isWarn()) {
                Log_w("AsyncOMXDecoder truncating oversized frame %zu > %zu", copyLen, inBuf->size);
            }
            copyLen = inBuf->size;
        }

        std::memcpy(inBuf->data, pkt.bytes.data(), copyLen);
        const OMX_U32 flags = pkt.omxFlags;
        const OMX_TICKS ts = static_cast<OMX_TICKS>(pkt.timestampUs);

        {
            std::lock_guard<std::mutex> lock(queueMutex_);
            recyclePacketLocked(std::move(pkt));
        }

        inBuf->status = OWNED_BY_COMPONENT;
        status_t err = omx_->emptyBuffer(
                node_, inBuf->bufferId, 0, static_cast<OMX_U32>(copyLen), flags, ts);
        if (err != OK) {
            inBuf->status = OWNED_BY_US;
            Log_e("AsyncOMXDecoder emptyBuffer failed: %d", err);
            fatalError_ = true;
            return;
        }
        ++submittedFrames_;
    }
}

// -----------------------------------------------------------------------------
// Teardown
// -----------------------------------------------------------------------------

void AsyncOMXDecoder::freeAllInputBuffers() {
    if (omx_.get() != nullptr && node_ != nullptr) {
        for (auto& info : inputBuffers_) {
            if (info.bufferId != nullptr) {
                omx_->freeBuffer(node_, kPortIndexInput, info.bufferId);
                info.bufferId = nullptr;
            }
            info.mem.clear();
        }
    }
    inputBuffers_.clear();
    inputDealer_.clear();
}

void AsyncOMXDecoder::freeAllOutputBuffers() {
    for (auto& info : outputBuffers_) {
        if (info.status != OWNED_BY_NATIVE_WINDOW && nativeWindow_.get() != nullptr &&
            info.graphicBuffer.get() != nullptr) {
            nativeWindow_->cancelBuffer(nativeWindow_.get(), info.graphicBuffer->getNativeBuffer());
            info.status = OWNED_BY_NATIVE_WINDOW;
        }
        if (omx_.get() != nullptr && node_ != nullptr && info.bufferId != nullptr) {
            omx_->freeBuffer(node_, kPortIndexOutput, info.bufferId);
            info.bufferId = nullptr;
        }
        info.graphicBuffer.clear();
        info.nativeBuffer = nullptr;
    }
    outputBuffers_.clear();
}

void AsyncOMXDecoder::teardownOnWorker() {
    if (omx_.get() != nullptr && node_ != nullptr) {
        if (omxState_ == OMX_StateExecuting) {
            if (omx_->sendCommand(node_, OMX_CommandStateSet, OMX_StateIdle) == OK) {
                waitForCmdComplete(OMX_CommandStateSet, OMX_StateIdle, kStateChangeTimeoutMs);
                omxState_ = OMX_StateIdle;
            }
        }

        if (omxState_ == OMX_StateIdle || !inputBuffers_.empty() || !outputBuffers_.empty()) {
            const bool transitionToLoaded =
                    (omx_->sendCommand(node_, OMX_CommandStateSet, OMX_StateLoaded) == OK);
            freeAllInputBuffers();
            freeAllOutputBuffers();
            if (transitionToLoaded) {
                waitForCmdComplete(OMX_CommandStateSet, OMX_StateLoaded, kStateChangeTimeoutMs);
                omxState_ = OMX_StateLoaded;
            }
        } else {
            freeAllInputBuffers();
            freeAllOutputBuffers();
        }

        if (observer_.get() != nullptr) {
            observer_->detach();
        }
        omx_->freeNode(node_);
        node_ = nullptr;
    } else {
        if (observer_.get() != nullptr) {
            observer_->detach();
        }
        freeAllInputBuffers();
        freeAllOutputBuffers();
    }

    observer_.clear();
    omx_.clear();

    if (client_ != nullptr) {
        client_->disconnect();
        delete client_;
        client_ = nullptr;
    }

    {
        std::lock_guard<std::mutex> lock(queueMutex_);
        omxMessages_.clear();
        inputQueue_.clear();
        freePackets_.clear();
    }

    if (Log::isInfo()) {
        Log_i("AsyncOMXDecoder summary: component=%s uselowbuffer=%d disabledpb=%d in=%llu out=%llu dropped=%llu reconfigs=%u fatal=%d",
              componentName_.c_str(),
              nvUseLowBufferErr_,
              nvDisableDpbErr_,
              static_cast<unsigned long long>(submittedFrames_),
              static_cast<unsigned long long>(renderedFrames_),
              static_cast<unsigned long long>(droppedFrames_),
              portReconfigs_,
              fatalError_ ? 1 : 0);
    }
}

// -----------------------------------------------------------------------------
// Lookup helpers
// -----------------------------------------------------------------------------

AsyncOMXDecoder::InputBufferInfo* AsyncOMXDecoder::findFreeInputBuffer() {
    for (auto& info : inputBuffers_) {
        if (info.status == OWNED_BY_US && info.bufferId != nullptr) {
            return &info;
        }
    }
    return nullptr;
}

AsyncOMXDecoder::InputBufferInfo* AsyncOMXDecoder::findInputBuffer(IOMX::buffer_id id) {
    for (auto& info : inputBuffers_) {
        if (info.bufferId == id) {
            return &info;
        }
    }
    return nullptr;
}

AsyncOMXDecoder::OutputBufferInfo* AsyncOMXDecoder::findOutputBuffer(IOMX::buffer_id id) {
    for (auto& info : outputBuffers_) {
        if (info.bufferId == id) {
            return &info;
        }
    }
    return nullptr;
}

AsyncOMXDecoder::OutputBufferInfo* AsyncOMXDecoder::findOutputBufferByNative(
        ANativeWindowBuffer* nativeBuf) {
    if (nativeBuf == nullptr) {
        return nullptr;
    }
    // Match by gralloc handle (identical to Honda ICS ACodec::dequeueBufferFromNativeWindow)
    // as well as original ANativeWindowBuffer*, because GraphicBuffer(buf, false) wraps
    // the native buffer in a distinct heap object whose getNativeBuffer() != buf.
    for (auto& info : outputBuffers_) {
        if (info.graphicBuffer.get() != nullptr &&
            (info.nativeBuffer == nativeBuf || info.graphicBuffer->handle == nativeBuf->handle)) {
            return &info;
        }
    }
    return nullptr;
}

bool AsyncOMXDecoder::hasAnyInputBufferOwnedByComponent() const {
    for (const auto& info : inputBuffers_) {
        if (info.status == OWNED_BY_COMPONENT) {
            return true;
        }
    }
    return false;
}

bool AsyncOMXDecoder::hasAnyOutputBufferOwnedByComponent() const {
    for (const auto& info : outputBuffers_) {
        if (info.status == OWNED_BY_COMPONENT) {
            return true;
        }
    }
    return false;
}
