// Network Camera: a Windows 11 virtual camera (user mode, no kernel driver).
//
// The same DLL is used in two places:
//  - Windows' Frame Server service (session 0, LocalService) loads it as a COM media source
//    and asks it for frames.
//  - The CamMic app loads it for NMCam_Start / NMCam_Write / NMCam_Stop.
// Frames pass between the two through shared memory. The service side creates that section,
// because an ordinary program may not create names under Global\.
#include <windows.h>
#include <initguid.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mferror.h>
#include <mfvirtualcamera.h>
#include <ks.h>
#include <ksproxy.h>
#include <ksmedia.h>
#include <sddl.h>
#include <propvarutil.h>
#include <wrl.h>
#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <deque>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

using namespace Microsoft::WRL;

// {5B0B7A35-6C0E-4F0B-9C6A-7E0D7B1F4C21}
DEFINE_GUID(CLSID_NetworkCamera, 0x5b0b7a35, 0x6c0e, 0x4f0b, 0x9c, 0x6a, 0x7e, 0x0d, 0x7b, 0x1f, 0x4c, 0x21);
static const wchar_t* CLSID_TEXT = L"{5B0B7A35-6C0E-4F0B-9C6A-7E0D7B1F4C21}";

static HMODULE g_module;
static std::atomic<long> g_objects;

#define RETURN_IF_FAILED(x) do { HRESULT hr_ = (x); if (FAILED(hr_)) return hr_; } while (0)

// ---------- frames in shared memory ----------

// Frames are NV12 of any even size up to 4K; each slot records its own size.
static const UINT32 FRAME_W = 1920, FRAME_H = 1080;           // the size NMCam_Write takes
static const UINT32 MAX_W = 3840, MAX_H = 2160;
static const size_t SLOT_BYTES = (size_t)MAX_W * MAX_H * 3 / 2;
static const UINT32 SLOTS = 3;
static const UINT32 FRAME_MAGIC = 0x324D434E;                 // "NCM2"
static const ULONGLONG STALE_MS = 1000;

struct FrameHeader {
    UINT32 magic;
    volatile LONG latest;         // slot holding the newest complete frame
    volatile LONG64 writtenAt;    // GetTickCount64 when it was written, 0 = never
    volatile LONG64 requestedAt;  // GetTickCount64 when a program last asked for a frame
    volatile LONG size[SLOTS];    // width << 16 | height of each slot
};
static const size_t SHARED_BYTES = 4096 + SLOT_BYTES * SLOTS;

class SharedFrames {
public:
    ~SharedFrames() { Close(); }

    // create: the service side. Otherwise succeeds only once the service side exists.
    bool Open(bool create) {
        if (view_) return true;
        const wchar_t* name = L"Global\\CamMicFrames2";      // new name: the layout changed for 4K
        if (create) {
            // SYSTEM, administrators, LocalService and the logged-on user.
            PSECURITY_DESCRIPTOR sd = nullptr;
            if (!ConvertStringSecurityDescriptorToSecurityDescriptorW(
                    L"D:(A;;GA;;;SY)(A;;GA;;;BA)(A;;GA;;;LS)(A;;GRGW;;;IU)S:(ML;;NW;;;LW)", SDDL_REVISION_1, &sd, nullptr))
                ConvertStringSecurityDescriptorToSecurityDescriptorW(
                    L"D:(A;;GA;;;SY)(A;;GA;;;BA)(A;;GA;;;LS)(A;;GRGW;;;IU)", SDDL_REVISION_1, &sd, nullptr);
            SECURITY_ATTRIBUTES sa = { sizeof(sa), sd, FALSE };
            map_ = CreateFileMappingW(INVALID_HANDLE_VALUE, &sa, PAGE_READWRITE, 0, (DWORD)SHARED_BYTES, name);
            if (sd) LocalFree(sd);
        }
        if (!map_) map_ = OpenFileMappingW(FILE_MAP_READ | FILE_MAP_WRITE, FALSE, name);
        if (!map_) return false;
        view_ = (BYTE*)MapViewOfFile(map_, FILE_MAP_READ | FILE_MAP_WRITE, 0, 0, SHARED_BYTES);
        if (!view_) {
            Close();
            return false;
        }
        Header()->magic = FRAME_MAGIC;
        return true;
    }

    void Close() {
        if (view_) UnmapViewOfFile(view_);
        if (map_) CloseHandle(map_);
        view_ = nullptr;
        map_ = nullptr;
    }

    FrameHeader* Header() { return (FrameHeader*)view_; }

    void Write(const BYTE* nv12, UINT32 w, UINT32 h) {
        LONG slot = (LONG)(((ULONG)Header()->latest + 1) % SLOTS);
        memcpy(Slot(slot), nv12, (size_t)w * h * 3 / 2);
        InterlockedExchange(&Header()->size[slot], (LONG)(w << 16 | h));
        InterlockedExchange(&Header()->latest, slot);
        InterlockedExchange64(&Header()->writtenAt, (LONG64)GetTickCount64());
    }

    // The newest frame and its size, or nullptr when the app is not sending any.
    const BYTE* Latest(UINT32* w, UINT32* h) {
        LONG64 at = InterlockedCompareExchange64(&Header()->writtenAt, 0, 0);
        if (!at || GetTickCount64() - (ULONGLONG)at > STALE_MS) return nullptr;
        ULONG slot = (ULONG)Header()->latest % SLOTS;    // never trust an index from shared memory
        ULONG size = (ULONG)Header()->size[slot];
        *w = size >> 16;
        *h = size & 0xFFFF;
        if (*w < 2 || *h < 2 || *w > MAX_W || *h > MAX_H || (*w & 1) || (*h & 1)) return nullptr;
        return Slot((LONG)slot);
    }

private:
    BYTE* Slot(LONG i) { return view_ + 4096 + SLOT_BYTES * i; }
    HANDLE map_ = nullptr;
    BYTE* view_ = nullptr;
};

// Scales an NV12 frame (sw x sh) into a locked buffer (w x h): a plain copy at the same size,
// an average of each 2x2 block at exactly half size (4K to 1080p), nearest neighbour otherwise.
static void CopyNv12(const BYTE* src, UINT32 sw, UINT32 sh, BYTE* dst, LONG pitch, UINT32 w, UINT32 h) {
    const BYTE* srcUv = src + (size_t)sw * sh;
    BYTE* dstUv = dst + (ptrdiff_t)pitch * h;
    if (w == sw && h == sh) {
        for (UINT32 y = 0; y < h; y++) memcpy(dst + (ptrdiff_t)pitch * y, src + (size_t)sw * y, w);
        for (UINT32 y = 0; y < h / 2; y++) memcpy(dstUv + (ptrdiff_t)pitch * y, srcUv + (size_t)sw * y, w);
        return;
    }
    if (sw == 2 * w && sh == 2 * h) {
        for (UINT32 y = 0; y < h; y++) {
            const BYTE* a = src + (size_t)sw * (2 * y);
            const BYTE* b = a + sw;
            BYTE* d = dst + (ptrdiff_t)pitch * y;
            for (UINT32 x = 0; x < w; x++) d[x] = (BYTE)((a[2 * x] + a[2 * x + 1] + b[2 * x] + b[2 * x + 1] + 2) >> 2);
        }
        for (UINT32 y = 0; y < h / 2; y++) {
            const BYTE* a = srcUv + (size_t)sw * (2 * y);
            const BYTE* b = a + sw;
            BYTE* d = dstUv + (ptrdiff_t)pitch * y;
            for (UINT32 x = 0; x < w / 2; x++)
                for (int c = 0; c < 2; c++)
                    d[2 * x + c] = (BYTE)((a[4 * x + c] + a[4 * x + 2 + c] + b[4 * x + c] + b[4 * x + 2 + c] + 2) >> 2);
        }
        return;
    }
    std::vector<UINT32> map(w);
    for (UINT32 x = 0; x < w; x++) map[x] = x * sw / w;
    for (UINT32 y = 0; y < h; y++) {
        const BYTE* s = src + (size_t)sw * ((size_t)y * sh / h);
        BYTE* d = dst + (ptrdiff_t)pitch * y;
        for (UINT32 x = 0; x < w; x++) d[x] = s[map[x]];
    }
    for (UINT32 y = 0; y < h / 2; y++) {
        const BYTE* s = srcUv + (size_t)sw * ((size_t)y * (sh / 2) / (h / 2));
        BYTE* d = dstUv + (ptrdiff_t)pitch * y;
        for (UINT32 x = 0; x < w / 2; x++) {
            UINT32 sx = x * (sw / 2) / (w / 2) * 2;
            d[2 * x] = s[sx];
            d[2 * x + 1] = s[sx + 1];
        }
    }
}

// Colour bars with a moving white line, shown while the app sends nothing.
static void DrawPattern(BYTE* dst, LONG pitch, UINT32 w, UINT32 h, UINT64 frame) {
    static const BYTE bars[8][3] = { {235,128,128}, {210,16,146}, {170,166,16}, {145,54,34},
                                     {106,202,222}, {81,90,240}, {41,240,110}, {16,128,128} };
    UINT32 line = (UINT32)(frame * 8 % w);
    for (UINT32 y = 0; y < h; y++) {
        BYTE* d = dst + (ptrdiff_t)pitch * y;
        for (UINT32 x = 0; x < w; x++) d[x] = (x >= line && x < line + 8) ? 235 : bars[x * 8 / w][0];
    }
    BYTE* uv = dst + (ptrdiff_t)pitch * h;
    for (UINT32 y = 0; y < h / 2; y++) {
        BYTE* d = uv + (ptrdiff_t)pitch * y;
        for (UINT32 x = 0; x < w / 2; x++) {
            const BYTE* b = bars[x * 16 / w];
            d[2 * x] = b[1];
            d[2 * x + 1] = b[2];
        }
    }
}

// ---------- media stream ----------

class MediaSource;

class MediaStream : public RuntimeClass<RuntimeClassFlags<ClassicCom>,
    ChainInterfaces<IMFMediaStream2, IMFMediaStream, IMFMediaEventGenerator>, IKsControl> {
public:
    MediaStream() { g_objects++; }
    ~MediaStream() { Shutdown(); g_objects--; }

    HRESULT Init(IMFMediaSource* source) {
        source_ = source;   // not counted: the source owns this stream and shuts it down first
        RETURN_IF_FAILED(MFCreateEventQueue(&queue_));
        RETURN_IF_FAILED(MFCreateAttributes(&attributes_, 4));
        attributes_->SetGUID(MF_DEVICESTREAM_STREAM_CATEGORY, PINNAME_VIDEO_CAPTURE);
        attributes_->SetUINT32(MF_DEVICESTREAM_STREAM_ID, 0);
        attributes_->SetUINT32(MF_DEVICESTREAM_FRAMESERVER_SHARED, 1);
        attributes_->SetUINT32(MF_DEVICESTREAM_ATTRIBUTE_FRAMESOURCE_TYPES, MFFrameSourceTypes_Color);

        // 1080p30 first: what programs pick unless asked for more
        static const UINT32 modes[][3] = { {1920, 1080, 30}, {1920, 1080, 60}, {3840, 2160, 30}, {2560, 1440, 30},
                                           {1280, 720, 30}, {1280, 720, 60}, {640, 360, 30} };
        std::vector<ComPtr<IMFMediaType>> types;
        for (auto& m : modes) {
            ComPtr<IMFMediaType> t;
            RETURN_IF_FAILED(MFCreateMediaType(&t));
            t->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
            t->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_NV12);
            t->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
            t->SetUINT32(MF_MT_ALL_SAMPLES_INDEPENDENT, TRUE);
            t->SetUINT32(MF_MT_DEFAULT_STRIDE, m[0]);
            t->SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235);
            t->SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT709);
            t->SetUINT32(MF_MT_AVG_BITRATE, m[0] * m[1] * 12 * m[2]);
            MFSetAttributeSize(t.Get(), MF_MT_FRAME_SIZE, m[0], m[1]);
            MFSetAttributeRatio(t.Get(), MF_MT_FRAME_RATE, m[2], 1);
            MFSetAttributeRatio(t.Get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
            types.push_back(t);
        }
        std::vector<IMFMediaType*> raw;
        for (auto& t : types) raw.push_back(t.Get());
        RETURN_IF_FAILED(MFCreateStreamDescriptor(0, (DWORD)raw.size(), raw.data(), &descriptor_));
        ComPtr<IMFMediaTypeHandler> handler;
        RETURN_IF_FAILED(descriptor_->GetMediaTypeHandler(&handler));
        return handler->SetCurrentMediaType(raw[0]);
    }

    IMFStreamDescriptor* Descriptor() { return descriptor_.Get(); }
    IMFAttributes* Attributes() { return attributes_.Get(); }

    HRESULT SetAllocator(IUnknown* allocator) {
        std::lock_guard<std::mutex> lock(mutex_);
        allocator_.Reset();
        return allocator ? allocator->QueryInterface(IID_PPV_ARGS(&allocator_)) : S_OK;
    }

    HRESULT SetD3DManager(IUnknown* manager) {
        std::lock_guard<std::mutex> lock(mutex_);
        manager_ = manager;
        return S_OK;
    }

    HRESULT StartStream(IMFMediaType* type) {
        Halt();
        std::lock_guard<std::mutex> lock(mutex_);
        if (shutdown_) return MF_E_SHUTDOWN;
        if (!allocator_) RETURN_IF_FAILED(MFCreateVideoSampleAllocatorEx(IID_PPV_ARGS(&allocator_)));
        if (manager_) allocator_->SetDirectXManager(manager_.Get());
        RETURN_IF_FAILED(MFGetAttributeSize(type, MF_MT_FRAME_SIZE, &width_, &height_));
        UINT32 num = 30, den = 1;
        MFGetAttributeRatio(type, MF_MT_FRAME_RATE, &num, &den);
        if (!num || !den || !width_ || !height_) return MF_E_INVALIDMEDIATYPE;
        duration_ = 10000000LL * den / num;
        RETURN_IF_FAILED(allocator_->InitializeSampleAllocator(10, type));
        frames_.Open(true);
        state_ = MF_STREAM_STATE_RUNNING;
        running_ = true;
        worker_ = std::thread([this] { Deliver(); });
        return queue_->QueueEventParamVar(MEStreamStarted, GUID_NULL, S_OK, nullptr);
    }

    HRESULT StopStream() {
        Halt();
        std::lock_guard<std::mutex> lock(mutex_);
        if (shutdown_) return MF_E_SHUTDOWN;
        state_ = MF_STREAM_STATE_STOPPED;
        if (allocator_) allocator_->UninitializeSampleAllocator();
        return queue_->QueueEventParamVar(MEStreamStopped, GUID_NULL, S_OK, nullptr);
    }

    void Shutdown() {
        Halt();
        std::lock_guard<std::mutex> lock(mutex_);
        if (shutdown_) return;
        shutdown_ = true;
        if (queue_) queue_->Shutdown();
        allocator_.Reset();
        manager_.Reset();
        source_ = nullptr;
    }

    // IMFMediaEventGenerator
    STDMETHODIMP BeginGetEvent(IMFAsyncCallback* cb, IUnknown* state) override { return queue_->BeginGetEvent(cb, state); }
    STDMETHODIMP EndGetEvent(IMFAsyncResult* r, IMFMediaEvent** e) override { return queue_->EndGetEvent(r, e); }
    STDMETHODIMP GetEvent(DWORD flags, IMFMediaEvent** e) override { return queue_->GetEvent(flags, e); }
    STDMETHODIMP QueueEvent(MediaEventType t, REFGUID ext, HRESULT hr, const PROPVARIANT* v) override {
        return queue_->QueueEventParamVar(t, ext, hr, v);
    }

    // IMFMediaStream
    STDMETHODIMP GetMediaSource(IMFMediaSource** source) override {
        if (!source) return E_POINTER;
        std::lock_guard<std::mutex> lock(mutex_);
        if (!source_) return MF_E_SHUTDOWN;
        *source = source_;
        source_->AddRef();
        return S_OK;
    }

    STDMETHODIMP GetStreamDescriptor(IMFStreamDescriptor** d) override {
        if (!d) return E_POINTER;
        return descriptor_.CopyTo(d);
    }

    STDMETHODIMP RequestSample(IUnknown* token) override {
        std::lock_guard<std::mutex> lock(mutex_);
        if (shutdown_) return MF_E_SHUTDOWN;
        if (state_ != MF_STREAM_STATE_RUNNING) return MF_E_INVALIDREQUEST;
        tokens_.push_back(token);
        wake_.notify_one();
        return S_OK;
    }

    // IMFMediaStream2
    STDMETHODIMP SetStreamState(MF_STREAM_STATE state) override {
        std::lock_guard<std::mutex> lock(mutex_);
        if (shutdown_) return MF_E_SHUTDOWN;
        if (state == MF_STREAM_STATE_RUNNING && !running_) return MF_E_INVALID_STATE_TRANSITION;
        state_ = state;
        wake_.notify_one();
        return S_OK;
    }

    STDMETHODIMP GetStreamState(MF_STREAM_STATE* state) override {
        if (!state) return E_POINTER;
        *state = state_;
        return S_OK;
    }

    // IKsControl: no properties yet
    STDMETHODIMP KsProperty(PKSPROPERTY, ULONG, LPVOID, ULONG, ULONG*) override { return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND); }
    STDMETHODIMP KsMethod(PKSMETHOD, ULONG, LPVOID, ULONG, ULONG*) override { return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND); }
    STDMETHODIMP KsEvent(PKSEVENT, ULONG, LPVOID, ULONG, ULONG*) override { return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND); }

private:
    void Halt() {
        std::thread worker;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            running_ = false;
            tokens_.clear();
            worker.swap(worker_);
            wake_.notify_all();
        }
        if (worker.joinable()) worker.join();
    }

    // Answers each request at the stream's own pace; a camera does not run as fast as it is asked.
    void Deliver() {
        LONGLONG due = MFGetSystemTime();
        for (;;) {
            ComPtr<IUnknown> token;
            ComPtr<IMFVideoSampleAllocator> allocator;
            {
                std::unique_lock<std::mutex> lock(mutex_);
                wake_.wait(lock, [this] { return !running_ || (!tokens_.empty() && state_ == MF_STREAM_STATE_RUNNING); });
                LONGLONG wait = due - MFGetSystemTime();
                if (running_ && wait > 0)
                    wake_.wait_for(lock, std::chrono::microseconds(wait / 10), [this] { return !running_; });
                if (!running_) return;
                if (tokens_.empty()) continue;
                token = tokens_.front();
                tokens_.pop_front();
                allocator = allocator_;
            }
            LONGLONG now = MFGetSystemTime();
            due = (std::max)(due + duration_, now - duration_);
            ComPtr<IMFSample> sample;
            HRESULT hr = allocator ? allocator->AllocateSample(&sample) : E_UNEXPECTED;
            if (SUCCEEDED(hr)) hr = Fill(sample.Get());
            if (FAILED(hr)) {
                // Every buffer is still in use downstream: keep the request and try again shortly.
                std::unique_lock<std::mutex> lock(mutex_);
                if (!running_) return;
                tokens_.push_front(token);
                wake_.wait_for(lock, std::chrono::milliseconds(5), [this] { return !running_; });
                continue;
            }
            sample->SetSampleTime(now);
            sample->SetSampleDuration(duration_);
            if (token) sample->SetUnknown(MFSampleExtension_Token, token.Get());
            queue_->QueueEventParamUnk(MEMediaSample, GUID_NULL, S_OK, sample.Get());
            count_++;
        }
    }

    HRESULT Fill(IMFSample* sample) {
        ComPtr<IMFMediaBuffer> buffer;
        RETURN_IF_FAILED(sample->GetBufferByIndex(0, &buffer));
        ComPtr<IMF2DBuffer2> b2d;
        RETURN_IF_FAILED(buffer.As(&b2d));
        BYTE *scan = nullptr, *start = nullptr;
        LONG pitch = 0;
        DWORD length = 0;
        RETURN_IF_FAILED(b2d->Lock2DSize(MF2DBuffer_LockFlags_Write, &scan, &pitch, &start, &length));
        bool open = frames_.Open(true);
        const BYTE* frame = nullptr;
        UINT32 sw = 0, sh = 0;
        if (open) {
            InterlockedExchange64(&frames_.Header()->requestedAt, (LONG64)GetTickCount64());
            frame = frames_.Latest(&sw, &sh);
        }
        if (frame) CopyNv12(frame, sw, sh, scan, pitch, width_, height_);
        else DrawPattern(scan, pitch, width_, height_, count_);
        b2d->Unlock2D();
        DWORD full = 0;
        if (SUCCEEDED(b2d->GetContiguousLength(&full))) buffer->SetCurrentLength(full);
        return S_OK;
    }

    std::mutex mutex_;
    std::condition_variable wake_;
    std::deque<ComPtr<IUnknown>> tokens_;
    std::thread worker_;
    bool running_ = false, shutdown_ = false;
    std::atomic<MF_STREAM_STATE> state_{ MF_STREAM_STATE_STOPPED };
    UINT32 width_ = 0, height_ = 0;
    LONGLONG duration_ = 333333;
    UINT64 count_ = 0;
    SharedFrames frames_;
    IMFMediaSource* source_ = nullptr;
    ComPtr<IMFMediaEventQueue> queue_;
    ComPtr<IMFAttributes> attributes_;
    ComPtr<IMFStreamDescriptor> descriptor_;
    ComPtr<IMFVideoSampleAllocator> allocator_;
    ComPtr<IUnknown> manager_;
};

// ---------- media source ----------

class MediaSource : public RuntimeClass<RuntimeClassFlags<ClassicCom>,
    ChainInterfaces<IMFMediaSourceEx, IMFMediaSource, IMFMediaEventGenerator>,
    IMFGetService, IKsControl, IMFSampleAllocatorControl> {
public:
    MediaSource() { g_objects++; }
    ~MediaSource() { Shutdown(); g_objects--; }

    HRESULT Init(IMFAttributes* activateAttributes) {
        RETURN_IF_FAILED(MFCreateEventQueue(&queue_));
        RETURN_IF_FAILED(MFCreateAttributes(&attributes_, 4));
        if (activateAttributes) RETURN_IF_FAILED(activateAttributes->CopyAllItems(attributes_.Get()));

        ComPtr<IMFSensorProfileCollection> profiles;
        ComPtr<IMFSensorProfile> profile;
        RETURN_IF_FAILED(MFCreateSensorProfileCollection(&profiles));
        RETURN_IF_FAILED(MFCreateSensorProfile(KSCAMERAPROFILE_Legacy, 0, nullptr, &profile));
        RETURN_IF_FAILED(profile->AddProfileFilter(0, L"((RES==;FRT<=60,1;SUT==))"));
        RETURN_IF_FAILED(profiles->AddProfile(profile.Get()));
        attributes_->SetUnknown(MF_DEVICEMFT_SENSORPROFILE_COLLECTION, profiles.Get());

        stream_ = Make<MediaStream>();
        if (!stream_) return E_OUTOFMEMORY;
        RETURN_IF_FAILED(stream_->Init(this));
        IMFStreamDescriptor* d = stream_->Descriptor();
        RETURN_IF_FAILED(MFCreatePresentationDescriptor(1, &d, &presentation_));
        return presentation_->SelectStream(0);   // streams start out deselected
    }

    // IMFMediaEventGenerator
    STDMETHODIMP BeginGetEvent(IMFAsyncCallback* cb, IUnknown* state) override { return queue_->BeginGetEvent(cb, state); }
    STDMETHODIMP EndGetEvent(IMFAsyncResult* r, IMFMediaEvent** e) override { return queue_->EndGetEvent(r, e); }
    STDMETHODIMP GetEvent(DWORD flags, IMFMediaEvent** e) override { return queue_->GetEvent(flags, e); }
    STDMETHODIMP QueueEvent(MediaEventType t, REFGUID ext, HRESULT hr, const PROPVARIANT* v) override {
        return queue_->QueueEventParamVar(t, ext, hr, v);
    }

    // IMFMediaSource
    STDMETHODIMP GetCharacteristics(DWORD* c) override {
        if (!c) return E_POINTER;
        *c = MFMEDIASOURCE_IS_LIVE;
        return S_OK;
    }

    STDMETHODIMP CreatePresentationDescriptor(IMFPresentationDescriptor** p) override {
        if (!p) return E_POINTER;
        std::lock_guard<std::mutex> lock(mutex_);
        if (shutdown_) return MF_E_SHUTDOWN;
        return presentation_->Clone(p);
    }

    STDMETHODIMP Start(IMFPresentationDescriptor* p, const GUID* format, const PROPVARIANT* position) override {
        if (!p || !position) return E_POINTER;
        if (format && *format != GUID_NULL) return MF_E_UNSUPPORTED_TIME_FORMAT;
        std::lock_guard<std::mutex> lock(mutex_);
        if (shutdown_) return MF_E_SHUTDOWN;
        BOOL selected = FALSE;
        ComPtr<IMFStreamDescriptor> d;
        RETURN_IF_FAILED(p->GetStreamDescriptorByIndex(0, &selected, &d));
        PROPVARIANT now;
        InitPropVariantFromInt64(MFGetSystemTime(), &now);
        if (selected) {
            ComPtr<IMFMediaTypeHandler> handler;
            ComPtr<IMFMediaType> type;
            RETURN_IF_FAILED(d->GetMediaTypeHandler(&handler));
            RETURN_IF_FAILED(handler->GetCurrentMediaType(&type));
            ComPtr<IUnknown> unknown;
            RETURN_IF_FAILED(stream_.As(&unknown));
            // Running before it is announced: the first frame can be requested as soon as it is.
            RETURN_IF_FAILED(stream_->StartStream(type.Get()));
            RETURN_IF_FAILED(queue_->QueueEventParamUnk(announced_ ? MEUpdatedStream : MENewStream, GUID_NULL, S_OK, unknown.Get()));
            announced_ = true;
        }
        return queue_->QueueEventParamVar(MESourceStarted, GUID_NULL, S_OK, &now);
    }

    STDMETHODIMP Stop() override {
        std::lock_guard<std::mutex> lock(mutex_);
        if (shutdown_) return MF_E_SHUTDOWN;
        RETURN_IF_FAILED(stream_->StopStream());
        PROPVARIANT now;
        InitPropVariantFromInt64(MFGetSystemTime(), &now);
        return queue_->QueueEventParamVar(MESourceStopped, GUID_NULL, S_OK, &now);
    }

    STDMETHODIMP Pause() override { return MF_E_INVALID_STATE_TRANSITION; }

    STDMETHODIMP Shutdown() override {
        std::lock_guard<std::mutex> lock(mutex_);
        if (shutdown_) return MF_E_SHUTDOWN;
        shutdown_ = true;
        if (stream_) stream_->Shutdown();
        if (queue_) queue_->Shutdown();
        return S_OK;
    }

    // IMFMediaSourceEx
    STDMETHODIMP GetSourceAttributes(IMFAttributes** a) override {
        if (!a) return E_POINTER;
        return attributes_.CopyTo(a);
    }

    STDMETHODIMP GetStreamAttributes(DWORD id, IMFAttributes** a) override {
        if (!a) return E_POINTER;
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        *a = stream_->Attributes();
        (*a)->AddRef();
        return S_OK;
    }

    STDMETHODIMP SetD3DManager(IUnknown* manager) override { return stream_->SetD3DManager(manager); }

    // IMFGetService
    STDMETHODIMP GetService(REFGUID, REFIID, LPVOID*) override { return MF_E_UNSUPPORTED_SERVICE; }

    // IMFSampleAllocatorControl
    STDMETHODIMP SetDefaultAllocator(DWORD id, IUnknown* allocator) override {
        return id == 0 ? stream_->SetAllocator(allocator) : MF_E_INVALIDSTREAMNUMBER;
    }

    STDMETHODIMP GetAllocatorUsage(DWORD id, DWORD* input, MFSampleAllocatorUsage* usage) override {
        if (!input || !usage) return E_POINTER;
        if (id != 0) return MF_E_INVALIDSTREAMNUMBER;
        *input = 0;
        *usage = MFSampleAllocatorUsage_UsesProvidedAllocator;
        return S_OK;
    }

    // IKsControl
    STDMETHODIMP KsProperty(PKSPROPERTY, ULONG, LPVOID, ULONG, ULONG*) override { return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND); }
    STDMETHODIMP KsMethod(PKSMETHOD, ULONG, LPVOID, ULONG, ULONG*) override { return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND); }
    STDMETHODIMP KsEvent(PKSEVENT, ULONG, LPVOID, ULONG, ULONG*) override { return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND); }

private:
    std::mutex mutex_;
    bool shutdown_ = false, announced_ = false;
    ComPtr<IMFMediaEventQueue> queue_;
    ComPtr<IMFAttributes> attributes_;
    ComPtr<IMFPresentationDescriptor> presentation_;
    ComPtr<MediaStream> stream_;
};

// ---------- activation object: what Windows creates from the CLSID ----------

class Activator : public RuntimeClass<RuntimeClassFlags<ClassicCom>, ChainInterfaces<IMFActivate, IMFAttributes>> {
public:
    Activator() { g_objects++; }
    ~Activator() { g_objects--; }
    HRESULT Init() { return MFCreateAttributes(&a_, 4); }

    STDMETHODIMP ActivateObject(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        std::lock_guard<std::mutex> lock(mutex_);
        if (!source_) {
            auto source = Make<MediaSource>();
            if (!source) return E_OUTOFMEMORY;
            RETURN_IF_FAILED(source->Init(a_.Get()));
            source_ = source;
        }
        return source_.CopyTo(riid, ppv);
    }

    STDMETHODIMP ShutdownObject() override {
        std::lock_guard<std::mutex> lock(mutex_);
        if (source_) source_->Shutdown();
        source_.Reset();
        return S_OK;
    }

    STDMETHODIMP DetachObject() override {
        std::lock_guard<std::mutex> lock(mutex_);
        source_.Reset();
        return S_OK;
    }

    // IMFAttributes, forwarded
    STDMETHODIMP GetItem(REFGUID k, PROPVARIANT* v) override { return a_->GetItem(k, v); }
    STDMETHODIMP GetItemType(REFGUID k, MF_ATTRIBUTE_TYPE* t) override { return a_->GetItemType(k, t); }
    STDMETHODIMP CompareItem(REFGUID k, REFPROPVARIANT v, BOOL* r) override { return a_->CompareItem(k, v, r); }
    STDMETHODIMP Compare(IMFAttributes* o, MF_ATTRIBUTES_MATCH_TYPE t, BOOL* r) override { return a_->Compare(o, t, r); }
    STDMETHODIMP GetUINT32(REFGUID k, UINT32* v) override { return a_->GetUINT32(k, v); }
    STDMETHODIMP GetUINT64(REFGUID k, UINT64* v) override { return a_->GetUINT64(k, v); }
    STDMETHODIMP GetDouble(REFGUID k, double* v) override { return a_->GetDouble(k, v); }
    STDMETHODIMP GetGUID(REFGUID k, GUID* v) override { return a_->GetGUID(k, v); }
    STDMETHODIMP GetStringLength(REFGUID k, UINT32* n) override { return a_->GetStringLength(k, n); }
    STDMETHODIMP GetString(REFGUID k, LPWSTR v, UINT32 n, UINT32* l) override { return a_->GetString(k, v, n, l); }
    STDMETHODIMP GetAllocatedString(REFGUID k, LPWSTR* v, UINT32* n) override { return a_->GetAllocatedString(k, v, n); }
    STDMETHODIMP GetBlobSize(REFGUID k, UINT32* n) override { return a_->GetBlobSize(k, n); }
    STDMETHODIMP GetBlob(REFGUID k, UINT8* b, UINT32 n, UINT32* l) override { return a_->GetBlob(k, b, n, l); }
    STDMETHODIMP GetAllocatedBlob(REFGUID k, UINT8** b, UINT32* n) override { return a_->GetAllocatedBlob(k, b, n); }
    STDMETHODIMP GetUnknown(REFGUID k, REFIID r, LPVOID* p) override { return a_->GetUnknown(k, r, p); }
    STDMETHODIMP SetItem(REFGUID k, REFPROPVARIANT v) override { return a_->SetItem(k, v); }
    STDMETHODIMP DeleteItem(REFGUID k) override { return a_->DeleteItem(k); }
    STDMETHODIMP DeleteAllItems() override { return a_->DeleteAllItems(); }
    STDMETHODIMP SetUINT32(REFGUID k, UINT32 v) override { return a_->SetUINT32(k, v); }
    STDMETHODIMP SetUINT64(REFGUID k, UINT64 v) override { return a_->SetUINT64(k, v); }
    STDMETHODIMP SetDouble(REFGUID k, double v) override { return a_->SetDouble(k, v); }
    STDMETHODIMP SetGUID(REFGUID k, REFGUID v) override { return a_->SetGUID(k, v); }
    STDMETHODIMP SetString(REFGUID k, LPCWSTR v) override { return a_->SetString(k, v); }
    STDMETHODIMP SetBlob(REFGUID k, const UINT8* b, UINT32 n) override { return a_->SetBlob(k, b, n); }
    STDMETHODIMP SetUnknown(REFGUID k, IUnknown* p) override { return a_->SetUnknown(k, p); }
    STDMETHODIMP LockStore() override { return a_->LockStore(); }
    STDMETHODIMP UnlockStore() override { return a_->UnlockStore(); }
    STDMETHODIMP GetCount(UINT32* n) override { return a_->GetCount(n); }
    STDMETHODIMP GetItemByIndex(UINT32 i, GUID* k, PROPVARIANT* v) override { return a_->GetItemByIndex(i, k, v); }
    STDMETHODIMP CopyAllItems(IMFAttributes* d) override { return a_->CopyAllItems(d); }

private:
    std::mutex mutex_;
    ComPtr<IMFAttributes> a_;
    ComPtr<MediaSource> source_;
};

class Factory : public RuntimeClass<RuntimeClassFlags<ClassicCom>, IClassFactory> {
public:
    STDMETHODIMP CreateInstance(IUnknown* outer, REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        *ppv = nullptr;
        if (outer) return CLASS_E_NOAGGREGATION;
        auto a = Make<Activator>();
        if (!a) return E_OUTOFMEMORY;
        RETURN_IF_FAILED(a->Init());
        return a.CopyTo(riid, ppv);
    }

    STDMETHODIMP LockServer(BOOL lock) override {
        lock ? g_objects++ : g_objects--;
        return S_OK;
    }
};

// ---------- DLL entry points ----------

BOOL APIENTRY DllMain(HMODULE module, DWORD reason, LPVOID) {
    if (reason == DLL_PROCESS_ATTACH) {
        g_module = module;
        DisableThreadLibraryCalls(module);
    }
    return TRUE;
}

STDAPI DllGetClassObject(REFCLSID clsid, REFIID riid, void** ppv) {
    if (clsid != CLSID_NetworkCamera) return CLASS_E_CLASSNOTAVAILABLE;
    auto f = Make<Factory>();
    return f ? f.CopyTo(riid, ppv) : E_OUTOFMEMORY;
}

STDAPI DllCanUnloadNow() { return g_objects == 0 ? S_OK : S_FALSE; }

// Must be in HKLM: the camera service does not see the user's own registry.
STDAPI DllRegisterServer() {
    wchar_t path[MAX_PATH];
    DWORD n = GetModuleFileNameW(g_module, path, MAX_PATH);
    if (!n || n == MAX_PATH) return E_FAIL;
    std::wstring key = std::wstring(L"Software\\Classes\\CLSID\\") + CLSID_TEXT;
    auto set = [](const std::wstring& k, const wchar_t* name, const wchar_t* value) {
        return HRESULT_FROM_WIN32(RegSetKeyValueW(HKEY_LOCAL_MACHINE, k.c_str(), name, REG_SZ, value,
            (DWORD)((wcslen(value) + 1) * sizeof(wchar_t))));
    };
    RETURN_IF_FAILED(set(key, nullptr, L"CamMic"));
    RETURN_IF_FAILED(set(key + L"\\InprocServer32", nullptr, path));
    return set(key + L"\\InprocServer32", L"ThreadingModel", L"Both");
}

STDAPI DllUnregisterServer() {
    std::wstring key = std::wstring(L"Software\\Classes\\CLSID\\") + CLSID_TEXT;
    LSTATUS s = RegDeleteTreeW(HKEY_LOCAL_MACHINE, key.c_str());
    return s == ERROR_FILE_NOT_FOUND ? S_OK : HRESULT_FROM_WIN32(s);
}

// ---------- used by the CamMic app ----------

static ComPtr<IMFVirtualCamera> g_camera;
static SharedFrames g_frames;

// Adds "CamMic" until NMCam_Stop or until this process ends.
extern "C" __declspec(dllexport) HRESULT __stdcall NMCam_Start() {
    if (g_camera) return S_OK;
    HRESULT co = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (FAILED(co) && co != RPC_E_CHANGED_MODE) return co;
    RETURN_IF_FAILED(MFStartup(MF_VERSION, MFSTARTUP_LITE));
    ComPtr<IMFVirtualCamera> camera;
    HRESULT hr = MFCreateVirtualCamera(MFVirtualCameraType_SoftwareCameraSource, MFVirtualCameraLifetime_Session,
        MFVirtualCameraAccess_CurrentUser, L"CamMic", CLSID_TEXT, nullptr, 0, &camera);
    if (SUCCEEDED(hr)) hr = camera->Start(nullptr);
    if (FAILED(hr)) {
        if (camera) camera->Shutdown();
        MFShutdown();
        return hr;
    }
    g_camera = camera;
    return S_OK;
}

extern "C" __declspec(dllexport) void __stdcall NMCam_Stop() {
    if (!g_camera) return;
    g_camera->Remove();
    g_camera->Shutdown();
    g_camera.Reset();
    g_frames.Close();
    MFShutdown();
}

// Publishes one 1920x1080 NV12 frame. S_FALSE: no program is using the camera yet.
extern "C" __declspec(dllexport) HRESULT __stdcall NMCam_Write(const BYTE* nv12, UINT32 bytes) {
    if (!nv12 || bytes != FRAME_W * FRAME_H * 3 / 2) return E_INVALIDARG;
    if (!g_frames.Open(false)) return S_FALSE;
    g_frames.Write(nv12, FRAME_W, FRAME_H);
    return S_OK;
}

// Publishes one NV12 frame of any even size up to 3840x2160.
extern "C" __declspec(dllexport) HRESULT __stdcall NMCam_WriteSized(const BYTE* nv12, UINT32 w, UINT32 h) {
    if (!nv12 || w < 2 || h < 2 || w > MAX_W || h > MAX_H || (w & 1) || (h & 1)) return E_INVALIDARG;
    if (!g_frames.Open(false)) return S_FALSE;
    g_frames.Write(nv12, w, h);
    return S_OK;
}

// True while a program is asking for frames.
extern "C" __declspec(dllexport) BOOL __stdcall NMCam_InUse() {
    if (!g_frames.Open(false)) return FALSE;
    LONG64 at = InterlockedCompareExchange64(&g_frames.Header()->requestedAt, 0, 0);
    return at && GetTickCount64() - (ULONGLONG)at < STALE_MS;
}
