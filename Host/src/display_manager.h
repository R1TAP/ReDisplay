#pragma once
#include <windows.h>
#include <vector>
#include <string>

struct DisplayInfo {
    int index;
    HMONITOR hMonitor;
    std::wstring deviceName;
    std::wstring adapterName;
    std::wstring managedId;
    RECT rect;
    int width;
    int height;
    int fps;
    bool isPrimary;
    bool isVirtual;
};

struct VddDriverInfo {
    bool present = false;
    bool started = false;
    std::wstring version;
};

class DisplayManager {
public:
    static std::vector<DisplayInfo> EnumerateDisplays(bool includeDisconnected = false);
    static LONG SetVirtualDisplayConnected(const std::wstring& key, bool connected);
    static DisplayInfo PickTargetDisplay(int preferredIndex = -1, int prefWidth = 2800, int prefHeight = 1752);
    static VddDriverInfo GetVddDriverInfo();
    static bool IsVddDriverInstalled();
};
