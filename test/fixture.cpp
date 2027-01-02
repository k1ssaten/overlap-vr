// Simulated headset, stations, trackers and controllers for the test beside other drivers.
// The controllers use IVRDriverInput_004, as some streaming software does.
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <thread>
#include <windows.h>
#include "openvr_driver.h"

using namespace vr;
using namespace std::chrono;

static IVRDriverInput *input = nullptr;
static std::atomic<unsigned> presses{0};

struct Device : ITrackedDeviceServerDriver, IVRDisplayComponent {
    int slot = 0;
    std::atomic<uint32_t> id{k_unTrackedDeviceIndexInvalid};
    std::atomic<uint64_t> button{0};
    EVRInitError Activate(uint32_t index) override {
        auto c = VRProperties()->TrackedDeviceToPropertyContainer(index);
        VRProperties()->SetStringProperty(c, Prop_TrackingSystemName_String, slot ? "lighthouse" : "fixture");
        VRProperties()->SetStringProperty(c, Prop_ModelNumber_String, slot ? "Reference" : "Display");
        if (!slot) {
            VRProperties()->SetFloatProperty(c, Prop_DisplayFrequency_Float, 90);
            VRProperties()->SetFloatProperty(c, Prop_UserIpdMeters_Float, .064f);
            VRProperties()->SetBoolProperty(c, Prop_IsOnDesktop_Bool, false);
        }
        if (slot > 6 && input) {
            VRInputComponentHandle_t h = 0;
            input->CreateBooleanComponent(c, "/input/system/click", &h);
            button = h;
        }
        id = index;
        return VRInitError_None;
    }
    void Deactivate() override { id = k_unTrackedDeviceIndexInvalid; }
    void EnterStandby() override {}
    void *GetComponent(const char *s) override {
        if (!slot && !strcmp(s, IVRDisplayComponent_Version)) return static_cast<IVRDisplayComponent*>(this);
        return nullptr;
    }
    void DebugRequest(const char *, char *s, uint32_t n) override { if (n) *s = 0; }
    DriverPose_t GetPose() override {
        DriverPose_t p{};
        p.deviceIsConnected = p.poseIsValid = true;
        p.result = TrackingResult_Running_OK;
        p.qRotation.w = p.qDriverFromHeadRotation.w = p.qWorldFromDriverRotation.w = 1;
        p.vecPosition[0] = slot * .3;
        p.vecPosition[1] = 1.5;
        return p;
    }
    bool IsDisplayRealDisplay() override { return false; }
    bool IsDisplayOnDesktop() override { return false; }
    void GetWindowBounds(int32_t *x,int32_t *y,uint32_t *w,uint32_t *h) override { *x=*y=0; *w=1024; *h=512; }
    void GetRecommendedRenderTargetSize(uint32_t *w,uint32_t *h) override { *w=*h=512; }
    void GetEyeOutputViewport(EVREye e,uint32_t *x,uint32_t *y,uint32_t *w,uint32_t *h) override { *x=e*512; *y=0; *w=*h=512; }
    void GetProjectionRaw(EVREye,float *l,float *r,float *t,float *b) override { *l=*t=-1; *r=*b=1; }
    DistortionCoordinates_t ComputeDistortion(EVREye,float u,float v) override { return {{u,v},{u,v},{u,v}}; }
    bool ComputeInverseDistortion(HmdVector2_t*,EVREye,uint32_t,float,float) override { return false; }
};

struct Fixture : IServerTrackedDeviceProvider {
    Device devices[9];
    std::atomic<bool> stop{false};
    std::thread worker;
    steady_clock::time_point start;
    unsigned added = 0;
    void add() {
        auto &d = devices[added];
        d.slot = added++;
        auto type = !d.slot ? TrackedDeviceClass_HMD : d.slot <= 4 ? TrackedDeviceClass_TrackingReference : d.slot <= 6 ? TrackedDeviceClass_GenericTracker : TrackedDeviceClass_Controller;
        char name[32]; snprintf(name,sizeof name,"fixture-%u",d.slot);
        if (!VRServerDriverHost()->TrackedDeviceAdded(name,type,&d)) VRDriverLog()->Log("Fixture registration failed");
    }
    EVRInitError Init(IVRDriverContext *ctx) override {
        VR_INIT_SERVER_DRIVER_CONTEXT(ctx);
        start = steady_clock::now();
        EVRInitError e = VRInitError_None;
        input = (IVRDriverInput *)ctx->GetGenericInterface("IVRDriverInput_004", &e);
        added = 0;
        add();
        stop = false;
        worker = std::thread([this] {
            unsigned head=0, stations=0, trackers=0, disconnected=0;
            long long previous=-1, prevHead=-1, prevTracker=-1;
            while (!stop) {
                auto us = duration_cast<microseconds>(steady_clock::now()-start).count();
                auto sec = us/1000000;
                bool second = sec != previous;
                auto h = us*90/1000000, t = us*200/1000000;
                for (int i=0;i<9;i++) {
                    auto &d = devices[i];
                    if (!i ? h==prevHead : i<=4 ? !second : t==prevTracker) continue;
                    uint32_t id = d.id;
                    if (id==k_unTrackedDeviceIndexInvalid) continue;
                    auto p = d.GetPose();
                    if (i && (sec+i)%8==0) {
                        p.deviceIsConnected = p.poseIsValid = false;
                        if (second) ++disconnected;
                    }
                    VRServerDriverHost()->TrackedDevicePoseUpdated(id,p,sizeof p);
                    if (uint64_t h = d.button) {
                        input->UpdateBooleanComponent(h, (++presses / 200) % 2 != 0, 0);
                    }
                    ++(!i ? head : i<=4 ? stations : trackers);
                }
                if (second) {
                    if (auto f=fopen("C:\\vr\\counts.txt","w")) {
                        fprintf(f,"sec=%lld head=%u stations=%u trackers=%u disconnects=%u presses=%u\n",sec,head,stations,trackers,disconnected,presses.load());
                        fclose(f);
                    }
                }
                previous=sec; prevHead=h; prevTracker=t;
                std::this_thread::sleep_for(milliseconds(1));
            }
        });
        return VRInitError_None;
    }
    void RunFrame() override {
        if (added<9 && steady_clock::now()-start > milliseconds(500*added)) add();
    }
    const char *const *GetInterfaceVersions() override { return k_InterfaceVersions; }
    void Cleanup() override {
        stop=true;
        if (worker.joinable()) worker.join();
        VR_CLEANUP_SERVER_DRIVER_CONTEXT();
    }
    bool ShouldBlockStandbyMode() override { return false; }
    void EnterStandby() override {}
    void LeaveStandby() override {}
} provider;

extern "C" __declspec(dllexport) void *HmdDriverFactory(const char *name, int *status) {
    if (!strcmp(name,IServerTrackedDeviceProvider_Version)) return &provider;
    if (status) *status=VRInitError_Init_InterfaceNotFound;
    return nullptr;
}
