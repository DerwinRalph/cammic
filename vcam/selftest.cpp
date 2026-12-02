// Loads NetworkCamera.dll directly (no registration, no admin) and reads frames as Windows would.
#include <windows.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mfreadwrite.h>
#include <mferror.h>
#include <wrl/client.h>
#include <stdio.h>

using Microsoft::WRL::ComPtr;
static int failures;

static bool check(const char* name, bool ok, HRESULT hr = S_OK) {
    printf("%s %s", ok ? "PASS" : "FAIL", name);
    if (!ok) { printf(" (0x%08lX)", (unsigned long)hr); failures++; }
    printf("\n");
    return ok;
}

typedef HRESULT(__stdcall* GetClass)(REFCLSID, REFIID, void**);
typedef HRESULT(__stdcall* CanUnload)();

static void readMode(IClassFactory* factory, DWORD index) {
    ComPtr<IMFActivate> activate;
    ComPtr<IMFMediaSource> source;
    HRESULT hr = factory->CreateInstance(nullptr, IID_PPV_ARGS(&activate));
    if (SUCCEEDED(hr)) hr = activate->ActivateObject(IID_PPV_ARGS(&source));
    if (!check("activate", SUCCEEDED(hr), hr)) return;
    ComPtr<IMFSourceReader> reader;
    hr = MFCreateSourceReaderFromMediaSource(source.Get(), nullptr, &reader);
    if (!check("source reader", SUCCEEDED(hr), hr)) return;
    ComPtr<IMFMediaType> type;
    hr = reader->GetNativeMediaType(0, index, &type);
    if (SUCCEEDED(hr)) hr = reader->SetCurrentMediaType(0, nullptr, type.Get());
    if (!check("select mode", SUCCEEDED(hr), hr)) return;
    UINT32 w = 0, h = 0, num = 0, den = 1;
    MFGetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, &w, &h);
    MFGetAttributeRatio(type.Get(), MF_MT_FRAME_RATE, &num, &den);

    int frames = 0;
    bool sized = true, ordered = true, bars = true, moving = false;
    LONGLONG last = 0;
    BYTE firstRow[4096] = {};
    LARGE_INTEGER f, a, b;
    QueryPerformanceFrequency(&f);
    QueryPerformanceCounter(&a);
    double elapsed = 0;
    while (elapsed < 3) {
        DWORD flags = 0;
        LONGLONG ts = 0;
        ComPtr<IMFSample> s;
        hr = reader->ReadSample(0, 0, nullptr, &flags, &ts, &s);
        if (FAILED(hr) || (flags & MF_SOURCE_READERF_ERROR)) { check("read", false, hr); return; }
        QueryPerformanceCounter(&b);
        elapsed = (double)(b.QuadPart - a.QuadPart) / f.QuadPart;
        if (!s) continue;
        ComPtr<IMFMediaBuffer> buf;
        BYTE* p = nullptr;
        DWORD n = 0;
        if (FAILED(s->ConvertToContiguousBuffer(&buf)) || FAILED(buf->Lock(&p, nullptr, &n))) { check("lock", false); return; }
        if (n != w * h * 3 / 2) sized = false;
        else {
            const BYTE* row = p + (size_t)w * (h / 2);
            if (row[w / 16] < 200 && row[w / 16 + 10] < 200) bars = false;
            if (row[w - w / 32] > 60 && row[w - w / 32 - 12] > 60) bars = false;
            if (!frames) memcpy(firstRow, row, w);
            else if (memcmp(firstRow, row, w)) moving = true;
        }
        buf->Unlock();
        if (frames && ts <= last) ordered = false;
        last = ts;
        frames++;
    }
    double fps = frames / elapsed, want = (double)num / den;
    char name[128];
    sprintf_s(name, "%ux%u@%u: %.1f fps", w, h, num, fps);
    check(name, fps > want * 0.9 && fps < want * 1.1);
    check("  frame size, timestamps, picture, movement", sized && ordered && bars && moving);
    reader.Reset();
    source->Shutdown();
    activate->ShutdownObject();
}

int wmain(int argc, wchar_t** argv) {
    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    MFStartup(MF_VERSION);
    HMODULE dll = LoadLibraryW(argc > 1 ? argv[1] : L"build\\NetworkCamera.dll");
    if (!check("load", dll != nullptr, HRESULT_FROM_WIN32(GetLastError()))) return 1;
    auto getClass = (GetClass)GetProcAddress(dll, "DllGetClassObject");
    auto canUnload = (CanUnload)GetProcAddress(dll, "DllCanUnloadNow");
    CLSID clsid;
    CLSIDFromString(L"{5B0B7A35-6C0E-4F0B-9C6A-7E0D7B1F4C21}", &clsid);
    {
        ComPtr<IClassFactory> factory;
        HRESULT hr = getClass(clsid, IID_PPV_ARGS(&factory));
        if (!check("class factory", SUCCEEDED(hr), hr)) return 1;
        for (DWORD i = 0; i < 5; i++) readMode(factory.Get(), i);

        // Stopping while a request is outstanding must not hang.
        for (int i = 0; i < 20; i++) {
            ComPtr<IMFActivate> act;
            ComPtr<IMFMediaSource> src;
            ComPtr<IMFSourceReader> rd;
            factory->CreateInstance(nullptr, IID_PPV_ARGS(&act));
            act->ActivateObject(IID_PPV_ARGS(&src));
            MFCreateSourceReaderFromMediaSource(src.Get(), nullptr, &rd);
            DWORD flags;
            ComPtr<IMFSample> s;
            rd->ReadSample(0, 0, nullptr, &flags, nullptr, &s);
            rd.Reset();
            src->Shutdown();
        }
        check("20 quick open/close cycles", true);
    }
    for (int i = 0; i < 20 && canUnload() != S_OK; i++) Sleep(100);
    check("no leaked objects", canUnload() == S_OK);
    MFShutdown();
    printf(failures ? "%d FAILED\n" : "all passed\n", failures);
    return failures;
}
