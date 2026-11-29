#include "display_manager.h"
#include <iostream>
#include <map>
#include <algorithm>
#include <utility>
#include <setupapi.h>
#include <cfgmgr32.h>
#include <devguid.h>
#include <initguid.h>
#include <devpkey.h>

#pragma comment(lib, "setupapi.lib")
#pragma comment(lib, "cfgmgr32.lib")
#pragma comment(lib, "uuid.lib")

struct AdapterInfo {
    std::wstring deviceString;
    std::wstring deviceId;
    bool isVirtual;
};

struct EnumParam {
    std::vector<DisplayInfo>* list;
    std::map<std::wstring, AdapterInfo>* adapters;
};

static BOOL CALLBACK MonitorEnumProc(HMONITOR hMonitor, HDC, LPRECT, LPARAM dwData) {
    EnumParam* param = reinterpret_cast<EnumParam*>(dwData);

    MONITORINFOEXW mi = { sizeof(MONITORINFOEXW) };
    if (GetMonitorInfoW(hMonitor, &mi)) {
        DEVMODEW dm{};
        dm.dmSize = sizeof(dm);
        EnumDisplaySettingsW(mi.szDevice, ENUM_CURRENT_SETTINGS, &dm);

        DisplayInfo info;
        info.index = (int)param->list->size();
        info.hMonitor = hMonitor;
        info.deviceName = mi.szDevice;
        info.rect = mi.rcMonitor;
        info.width = (dm.dmPelsWidth > 0) ? dm.dmPelsWidth : (mi.rcMonitor.right - mi.rcMonitor.left);
        info.height = (dm.dmPelsHeight > 0) ? dm.dmPelsHeight : (mi.rcMonitor.bottom - mi.rcMonitor.top);
        info.fps = (dm.dmDisplayFrequency > 1) ? dm.dmDisplayFrequency : 60;
        info.isPrimary = (mi.dwFlags & MONITORINFOF_PRIMARY) != 0;
        info.isVirtual = false;

        auto it = param->adapters->find(mi.szDevice);
        if (it != param->adapters->end()) {
            info.adapterName = it->second.deviceString;
            info.isVirtual = it->second.isVirtual;
        }

        param->list->push_back(info);
    }
    return TRUE;
}


struct DesktopPaths {
    std::vector<DISPLAYCONFIG_PATH_INFO> paths;
    std::vector<DISPLAYCONFIG_MODE_INFO> modes;
};

static LONG ReadPaths(UINT32 flags, DesktopPaths& result) {
    for (int attempt = 0; attempt < 3; ++attempt) {
        UINT32 pathCount = 0, modeCount = 0;
        LONG status = GetDisplayConfigBufferSizes(flags, &pathCount, &modeCount);
        if (status != ERROR_SUCCESS) return status;
        result.paths.resize(pathCount);
        result.modes.resize(modeCount);
        status = QueryDisplayConfig(flags, &pathCount, result.paths.data(), &modeCount, result.modes.data(), nullptr);
        if (status == ERROR_INSUFFICIENT_BUFFER) continue;
        if (status == ERROR_SUCCESS) {
            result.paths.resize(pathCount);
            result.modes.resize(modeCount);
        }
        return status;
    }
    return ERROR_INSUFFICIENT_BUFFER;
}

static std::wstring SourceName(const DISPLAYCONFIG_PATH_SOURCE_INFO& source) {
    DISPLAYCONFIG_SOURCE_DEVICE_NAME name{};
    name.header = { DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME, sizeof(name), source.adapterId, source.id };
    if (DisplayConfigGetDeviceInfo(&name.header) != ERROR_SUCCESS) return {};
    return name.viewGdiDeviceName;
}

static bool IsMttVddDevice(HDEVINFO devices, SP_DEVINFO_DATA& device) {
    wchar_t ids[512]{};
    if (!SetupDiGetDeviceRegistryPropertyW(devices, &device, SPDRP_HARDWAREID, nullptr,
            reinterpret_cast<PBYTE>(ids), sizeof(ids), nullptr)) return false;
    for (const wchar_t* id = ids; *id; id += wcslen(id) + 1) {
        if (_wcsicmp(id, L"Root\\MttVDD") == 0 || _wcsicmp(id, L"MttVDD") == 0) return true;
    }
    return false;
}

static bool IsMttVddAdapter(LUID luid) {
    DISPLAYCONFIG_ADAPTER_NAME adapter{};
    adapter.header = { DISPLAYCONFIG_DEVICE_INFO_GET_ADAPTER_NAME, sizeof(adapter), luid, 0 };
    if (DisplayConfigGetDeviceInfo(&adapter.header) != ERROR_SUCCESS) return false;
    HDEVINFO devices = SetupDiCreateDeviceInfoList(nullptr, nullptr);
    if (devices == INVALID_HANDLE_VALUE) return false;
    SP_DEVICE_INTERFACE_DATA iface{ sizeof(iface) };
    SP_DEVINFO_DATA device{ sizeof(device) };
    bool managed = false;
    if (SetupDiOpenDeviceInterfaceW(devices, adapter.adapterDevicePath, 0, &iface)) {
        DWORD size = 0;
        SetupDiGetDeviceInterfaceDetailW(devices, &iface, nullptr, 0, &size, nullptr);
        if (size >= sizeof(SP_DEVICE_INTERFACE_DETAIL_DATA_W)) {
            std::vector<BYTE> buffer(size);
            auto detail = reinterpret_cast<SP_DEVICE_INTERFACE_DETAIL_DATA_W*>(buffer.data());
            detail->cbSize = sizeof(*detail);
            managed = SetupDiGetDeviceInterfaceDetailW(devices, &iface, detail, size, nullptr, &device) &&
                IsMttVddDevice(devices, device);
        }
    }
    SetupDiDestroyDeviceInfoList(devices);
    return managed;
}

static std::wstring TargetKey(const DISPLAYCONFIG_PATH_TARGET_INFO& target) {
    return L"mttvdd:" + std::to_wstring(target.adapterId.HighPart) + L":" +
        std::to_wstring(target.adapterId.LowPart) + L":" + std::to_wstring(target.id);
}

static bool HasSameSource(const DISPLAYCONFIG_PATH_INFO& a, const DISPLAYCONFIG_PATH_INFO& b) {
    return a.sourceInfo.adapterId.HighPart == b.sourceInfo.adapterId.HighPart &&
        a.sourceInfo.adapterId.LowPart == b.sourceInfo.adapterId.LowPart && a.sourceInfo.id == b.sourceInfo.id;
}

static LONG ApplyPaths(DesktopPaths& config) {
    // Retain only modes used by the requested paths and keep their exact dimensions and positions.
    std::vector<DISPLAYCONFIG_MODE_INFO> modes;
    std::vector<UINT32> replacements(config.modes.size(), DISPLAYCONFIG_PATH_MODE_IDX_INVALID);
    for (auto& path : config.paths) {
        for (auto index : { &path.sourceInfo.modeInfoIdx, &path.targetInfo.modeInfoIdx }) {
            if (*index == DISPLAYCONFIG_PATH_MODE_IDX_INVALID) continue;
            if (*index >= config.modes.size()) return ERROR_INVALID_DATA;
            if (replacements[*index] == DISPLAYCONFIG_PATH_MODE_IDX_INVALID) {
                replacements[*index] = static_cast<UINT32>(modes.size());
                modes.push_back(config.modes[*index]);
            }
            *index = replacements[*index];
        }
    }
    // The unnamed modes of a newly activated path are chosen by Windows. The existing
    // paths and modes are supplied explicitly without SDC_ALLOW_CHANGES.
    return SetDisplayConfig(static_cast<UINT32>(config.paths.size()), config.paths.data(),
        static_cast<UINT32>(modes.size()), modes.empty() ? nullptr : modes.data(),
        SDC_APPLY | SDC_USE_SUPPLIED_DISPLAY_CONFIG);
}

LONG DisplayManager::SetVirtualDisplayConnected(const std::wstring& key, bool connected) {
    DesktopPaths active;
    auto result = ReadPaths(QDC_ONLY_ACTIVE_PATHS, active);
    if (result != ERROR_SUCCESS) return result;
    const auto current = std::find_if(active.paths.begin(), active.paths.end(),
        [&](const auto& path) { return TargetKey(path.targetInfo) == key; });
    if (current != active.paths.end()) {
        if (!IsMttVddAdapter(current->targetInfo.adapterId)) return ERROR_NOT_SUPPORTED;
        if (connected) return ERROR_SUCCESS;
        if (active.paths.size() <= 1 ||
            std::count_if(active.paths.begin(), active.paths.end(),
                [&](const auto& path) { return HasSameSource(path, *current); }) != 1) return ERROR_NOT_SUPPORTED;

        // Re-evaluate primary status against the current Windows topology, not the launch snapshot.
        const auto name = SourceName(current->sourceInfo);
        const auto monitors = EnumerateDisplays();
        auto monitor = std::find_if(monitors.begin(), monitors.end(),
            [&](const auto& candidate) { return candidate.deviceName == name; });
        if (monitor == monitors.end() || !monitor->isVirtual || monitor->isPrimary) return ERROR_NOT_SUPPORTED;
        active.paths.erase(current);
        return ApplyPaths(active);
    }
    if (!connected) return ERROR_SUCCESS;
    if (active.paths.empty()) return ERROR_NOT_SUPPORTED;

    DesktopPaths available;
    result = ReadPaths(QDC_ALL_PATHS, available);
    if (result != ERROR_SUCCESS) return result;
    for (auto path : available.paths) {
        if (!path.targetInfo.targetAvailable || TargetKey(path.targetInfo) != key ||
            !IsMttVddAdapter(path.targetInfo.adapterId)) continue;
        if (std::any_of(active.paths.begin(), active.paths.end(),
            [&](const auto& live) { return HasSameSource(live, path); })) continue;

        path.flags = DISPLAYCONFIG_PATH_ACTIVE;
        path.sourceInfo.modeInfoIdx = DISPLAYCONFIG_PATH_MODE_IDX_INVALID;
        path.targetInfo.modeInfoIdx = DISPLAYCONFIG_PATH_MODE_IDX_INVALID;
        path.targetInfo.refreshRate = {};
        path.targetInfo.rotation = DISPLAYCONFIG_ROTATION_IDENTITY;
        path.targetInfo.scaling = DISPLAYCONFIG_SCALING_PREFERRED;
        path.targetInfo.scanLineOrdering = DISPLAYCONFIG_SCANLINE_ORDERING_UNSPECIFIED;
        active.paths.push_back(path);
        return ApplyPaths(active);
    }
    return ERROR_NOT_FOUND;
}

std::vector<DisplayInfo> DisplayManager::EnumerateDisplays(bool includeDisconnected) {
    // 1. Map each DISPLAY device to its graphics adapter
    std::map<std::wstring, AdapterInfo> adapters;
    DISPLAY_DEVICEW dd = { sizeof(dd) };
    for (DWORD i = 0; EnumDisplayDevicesW(NULL, i, &dd, 0); i++) {
        if (dd.StateFlags & DISPLAY_DEVICE_ATTACHED_TO_DESKTOP) {
            AdapterInfo info;
            info.deviceString = dd.DeviceString;
            info.deviceId = dd.DeviceID;
            info.isVirtual = (info.deviceString.find(L"Virtual") != std::wstring::npos ||
                              info.deviceString.find(L"VDD") != std::wstring::npos ||
                              info.deviceId.find(L"MTTVDD") != std::wstring::npos );
            adapters[dd.DeviceName] = info;
        }
    }

    // 2. Enumerate active desktop monitors
    std::vector<DisplayInfo> list;
    EnumParam param = { &list, &adapters };
    EnumDisplayMonitors(NULL, NULL, MonitorEnumProc, reinterpret_cast<LPARAM>(&param));

    DesktopPaths desktop;
    if (ReadPaths(includeDisconnected ? QDC_ALL_PATHS : QDC_ONLY_ACTIVE_PATHS, desktop) == ERROR_SUCCESS) {
        for (const auto& path : desktop.paths) {
            const bool active = (path.flags & DISPLAYCONFIG_PATH_ACTIVE) != 0;
            if ((!active && (!includeDisconnected || !path.targetInfo.targetAvailable)) ||
                !IsMttVddAdapter(path.targetInfo.adapterId)) continue;
            const auto key = TargetKey(path.targetInfo);
            const auto name = SourceName(path.sourceInfo);
            if (active) {
                const auto monitor = std::find_if(list.begin(), list.end(),
                    [&](const auto& item) { return item.deviceName == name; });
                if (monitor != list.end() && monitor->isVirtual) monitor->managedId = key;
            } else if (std::none_of(desktop.paths.begin(), desktop.paths.end(), [&](const auto& connected) {
                    return (connected.flags & DISPLAYCONFIG_PATH_ACTIVE) && TargetKey(connected.targetInfo) == key;
                }) && std::none_of(list.begin(), list.end(),
                    [&](const auto& item) { return item.managedId == key; })) {
                DisplayInfo pending{};
                pending.index = static_cast<int>(list.size());
                pending.deviceName = name;
                pending.managedId = key;
                pending.isVirtual = true;
                list.push_back(std::move(pending));
            }
        }
    }
    return list;
}

DisplayInfo DisplayManager::PickTargetDisplay(int preferredIndex, int prefWidth, int prefHeight) {
    auto displays = EnumerateDisplays();
    if (displays.empty()) {
        DisplayInfo fallback = { 0 };
        return fallback;
    }

    // 1. Explicit user choice via config or CLI
    if (preferredIndex >= 0) {
        return preferredIndex < (int)displays.size() ? displays[preferredIndex] : DisplayInfo{};
    }

    // 2. TOP PRIORITY: Any detected Virtual Display Adapter (e.g. Root\MttVDD)
    for (const auto& d : displays) {
        if (d.isVirtual) {
            return d;
        }
    }

    // 3. Match tablet native resolution (2800x1752 in landscape or portrait)
    for (const auto& d : displays) {
        if ((d.width == prefWidth && d.height == prefHeight) ||
            (d.width == prefHeight && d.height == prefWidth)) {
            return d;
        }
    }

    // 4. Non-primary display that matches orientation (landscape for landscape)
    bool tabletLandscape = (prefWidth >= prefHeight);
    for (const auto& d : displays) {
        bool dispLandscape = (d.width >= d.height);
        if (!d.isPrimary && (dispLandscape == tabletLandscape)) {
            return d;
        }
    }

    // 5. Prefer primary landscape display over vertical secondary
    if (tabletLandscape) {
        for (const auto& d : displays) {
            if (d.width >= d.height) {
                return d;
            }
        }
    }

    // 6. Fallback to first display
    return displays[0];
}

VddDriverInfo DisplayManager::GetVddDriverInfo() {
    VddDriverInfo info;
    HDEVINFO devices = SetupDiGetClassDevsW(&GUID_DEVCLASS_DISPLAY, nullptr, nullptr, DIGCF_PRESENT);
    if (devices == INVALID_HANDLE_VALUE) return info;
    SP_DEVINFO_DATA device{};
    device.cbSize = sizeof(device);
    for (DWORD i = 0; SetupDiEnumDeviceInfo(devices, i, &device); ++i) {
        if (!IsMttVddDevice(devices, device)) continue;
        ULONG status = 0, problem = 0;
        info.present = true;
        info.started = CM_Get_DevNode_Status(&status, &problem, device.DevInst, 0) == CR_SUCCESS &&
                       (status & DN_STARTED) && !(status & DN_HAS_PROBLEM);
        wchar_t version[128]{};
        DEVPROPTYPE type = 0;
        if (SetupDiGetDevicePropertyW(devices, &device, &DEVPKEY_Device_DriverVersion, &type,
                reinterpret_cast<PBYTE>(version), sizeof(version), nullptr, 0) && type == DEVPROP_TYPE_STRING) {
            info.version = version;
        } else {
            info.version.clear();
        }
        if (info.started) break;
    }
    SetupDiDestroyDeviceInfoList(devices);
    return info;
}

bool DisplayManager::IsVddDriverInstalled() {
    return GetVddDriverInfo().started;
}
