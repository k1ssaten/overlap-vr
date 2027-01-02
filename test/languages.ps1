# Native rendering checks for the two localized desktop windows.
function Prepare-Font($lang) {
    $script:stage = "Windows language fonts $lang"
    $family = if ($lang -eq 'ja') { 'Yu Gothic UI' } else { 'Microsoft YaHei UI' }
    $scriptName = if ($lang -eq 'ja') { 'Jpan' } else { 'Hans' }
    $fonts = [Drawing.Text.InstalledFontCollection]::new()
    $installed = $fonts.Families.Name -contains $family
    $fonts.Dispose()
    if (!$installed) {
        $feature = Get-WindowsCapability -Online -Name "Language.Fonts.$scriptName*" | Select-Object -First 1
        if (!$feature) { throw 'Windows language font capability missing' }
        if ($feature.State -ne 'Installed') {
            $result = Add-WindowsCapability -Online -Name $feature.Name
            Write-Host "CHECK added $scriptName fonts, restart=$($result.RestartNeeded)"
        }
    } else { Write-Host "CHECK $family available on this runner" }
}

# Query DirectWrite for the same ordered family list, language and actual
# heading text. Check that the installed app mapped the resulting font files.
function Build-FontCheck {
    $script:stage = 'Build the DirectWrite check'
    $folder = "$env:RUNNER_TEMP\fontcheck"
    $null = New-Item -ItemType Directory -Force $folder
    Write-Text "$folder\font.cpp" @'
#include <windows.h>
#include <psapi.h>
#include <dwrite_2.h>
#include <wrl/client.h>
#include <set>
#include <string>
#include <vector>
#include <iostream>
using Microsoft::WRL::ComPtr;
#define CHECK(x) do { if (FAILED(x)) return __LINE__; } while (0)

struct Sample : IDWriteTextAnalysisSource {
    const wchar_t *text, *lang;
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid,void **p) override {
        *p = nullptr;
        if (iid != __uuidof(IUnknown) && iid != __uuidof(IDWriteTextAnalysisSource)) return E_NOINTERFACE;
        *p = this;
        return S_OK;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return 1; }
    ULONG STDMETHODCALLTYPE Release() override { return 1; }
    HRESULT STDMETHODCALLTYPE GetTextAtPosition(UINT32 i,const wchar_t **p,UINT32 *n) override {
        *n = i < wcslen(text) ? UINT32(wcslen(text)-i) : 0; *p = *n ? text+i : nullptr; return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetTextBeforePosition(UINT32 i,const wchar_t **p,UINT32 *n) override {
        *n = i; *p = i ? text : nullptr; return S_OK;
    }
    DWRITE_READING_DIRECTION STDMETHODCALLTYPE GetParagraphReadingDirection() override { return DWRITE_READING_DIRECTION_LEFT_TO_RIGHT; }
    HRESULT STDMETHODCALLTYPE GetLocaleName(UINT32 i,UINT32 *n,const wchar_t **p) override {
        *n = UINT32(wcslen(text))-i; *p = lang; return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetNumberSubstitution(UINT32 i,UINT32 *n,IDWriteNumberSubstitution **p) override {
        *n = UINT32(wcslen(text))-i; *p = nullptr; return S_OK;
    }
};

// Only the names of font files mapped by this test's own installed window.
std::set<std::wstring> loaded(DWORD pid) {
    std::set<std::wstring> names;
    HANDLE h = OpenProcess(PROCESS_QUERY_INFORMATION, FALSE, pid);
    if (!h) return names;
    MEMORY_BASIC_INFORMATION m;
    for (uintptr_t p=0; VirtualQueryEx(h,(void*)p,&m,sizeof m); p=(uintptr_t)m.BaseAddress+m.RegionSize) {
        if (m.Type != MEM_MAPPED || m.State != MEM_COMMIT) continue;
        wchar_t path[1024] = {};
        if (GetMappedFileNameW(h,m.BaseAddress,path,1023) && wcsrchr(path,L'\\')) {
            _wcslwr_s(path);
            if (wcsstr(path,L"\\fonts\\")) names.insert(wcsrchr(path,L'\\')+1);
        }
    }
    CloseHandle(h);
    return names;
}
int wmain(int argc,wchar_t **argv) {
    if (argc != 4) return 1;
    auto used = loaded(wcstoul(argv[1],nullptr,10));
    Sample sample;
    sample.lang = argv[2]; sample.text = argv[3];
    ComPtr<IDWriteFactory2> factory;
    CHECK(DWriteCreateFactory(DWRITE_FACTORY_TYPE_SHARED,__uuidof(IDWriteFactory2),reinterpret_cast<IUnknown**>(factory.GetAddressOf())));
    ComPtr<IDWriteFontCollection> fonts;
    CHECK(factory->GetSystemFontCollection(&fonts));
    ComPtr<IDWriteFontFallbackBuilder> builder;
    CHECK(factory->CreateFontFallbackBuilder(&builder));
    const wchar_t *base = nullptr;
    DWRITE_UNICODE_RANGE all = {0,0x10ffff};
    std::vector<const wchar_t*> list = {L"Segoe UI Variable Text",L"Segoe UI"};
    if (!wcscmp(argv[2],L"ja")) { list.push_back(L"Yu Gothic UI"); list.push_back(L"Meiryo"); }
    else list.push_back(L"Microsoft YaHei UI");
    for (auto name:list) {
        UINT32 index; BOOL exists;
        CHECK(fonts->FindFamilyName(name,&index,&exists));
        if (!exists) continue;
        if (!base) base = name;
        else CHECK(builder->AddMapping(&all,1,&name,1,fonts.Get(),nullptr,nullptr,1.0f));
    }
    ComPtr<IDWriteFontFallback> sys,fb;
    CHECK(factory->GetSystemFontFallback(&sys));
    CHECK(builder->AddMappings(sys.Get()));
    CHECK(builder->CreateFontFallback(&fb));
    for (auto weight:{DWRITE_FONT_WEIGHT_NORMAL,DWRITE_FONT_WEIGHT_SEMI_BOLD}) {
        for (UINT32 pos=0; pos<wcslen(sample.text);) {
            ComPtr<IDWriteFont> font;
            UINT32 length=0; float scale;
            CHECK(fb->MapCharacters(&sample,pos,UINT32(wcslen(sample.text))-pos,fonts.Get(),base,weight,
                DWRITE_FONT_STYLE_NORMAL,DWRITE_FONT_STRETCH_NORMAL,&length,&font,&scale));
            if (!length || !font) return __LINE__;
            ComPtr<IDWriteFontFamily> family;
            ComPtr<IDWriteLocalizedStrings> names;
            CHECK(font->GetFontFamily(&family));
            CHECK(family->GetFamilyNames(&names));
            UINT32 i; BOOL exists; wchar_t name[128];
            CHECK(names->FindLocaleName(L"en-us",&i,&exists));
            CHECK(names->GetString(exists ? i : 0,name,128));
            ComPtr<IDWriteFontFace> face;
            CHECK(font->CreateFontFace(&face));
            UINT32 count=1;
            ComPtr<IDWriteFontFile> file;
            CHECK(face->GetFiles(&count,&file));
            ComPtr<IDWriteFontFileLoader> loader;
            ComPtr<IDWriteLocalFontFileLoader> local;
            CHECK(file->GetLoader(&loader));
            CHECK(loader.As(&local));
            const void *key; UINT32 size;
            CHECK(file->GetReferenceKey(&key,&size));
            wchar_t path[1024];
            CHECK(local->GetFilePathFromKey(key,size,path,1024));
            _wcslwr_s(path);
            const wchar_t *leaf = wcsrchr(path,L'\\')+1;
            std::wcout << L"CHECK " << sample.lang << L" DirectWrite " << name << L" requested=" << weight
                << L" font=" << leaf << L" mappedByApp=" << used.count(leaf) << L" chars=" << length << std::endl;
            if (!used.count(leaf)) return __LINE__;
            pos+=length;
        }
    }
    return 0;
}
'@
    $vs = & 'C:\Program Files (x86)\Microsoft Visual Studio\Installer\vswhere.exe' -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    Write-Text "$folder\compile.cmd" "@call ""$vs\VC\Auxiliary\Build\vcvars64.bat"" && cl /nologo /EHsc /MT /O2 /std:c++17 font.cpp dwrite.lib psapi.lib"
    Push-Location $folder
    try {
        & .\compile.cmd | Select-Object -Last 8
        if (!(Test-Path .\font.exe)) { throw 'DirectWrite compiler' }
    } finally { Pop-Location }
}

function Check-Language($lang, $scale) {
    $script:issues = @()
    $labels = if ($lang -eq 'ja') {
        @('インストール','ヘッドセットに接続','設定','完了','デバイス','ステーション')
    } else {
        @('安装驱动','连接头显','设置','完成','设备','基站')
    }
    $install,$title,$settings,$done,$devices,$station = $labels
    Prepare-Font $lang
    Build-FontCheck
    Set-Display $scale
    Install-App (Get-Package "v$($plan.version)" "Overlap-VR-$($plan.version)-setup.exe") $plan.version
    Seed-SteamVR
    Write-Text "$data\state.json" '{"settings":{"checkUpdates":false,"appearance":"light"}}'
    Open-App $lang
    Press $install
    $null = Wait-Until 'Driver ready' { (Get-Drivers) -match 'driver-' }
    $null = Wait-Until 'Localized connection page' { ((Get-Texts $app.MainWindowHandle) -replace '[\s\u2060]','').Contains($title) } 10
    Check-Layout "$scale-$lang-connect"
    & "$env:RUNNER_TEMP\fontcheck\font.exe" $app.Id $lang $title
    if ($LASTEXITCODE) { throw "DirectWrite code $LASTEXITCODE" }
    Press $settings
    $null = Wait-Until 'Localized settings' { Find $done }
    Check-Layout "$scale-$lang-settings"
    Close-App
    Open-App $lang $true
    Press $devices
    $null = Wait-Until 'Localized devices' { (Find $done) -and (Get-Texts $app.MainWindowHandle).Contains($station) } 12
    Check-Layout "$scale-$lang-devices-demo"
    Close-App
    if ($issues) { throw ($issues -join ', ') }
    Write-Host "PASS localized window $lang $scale%"
}
