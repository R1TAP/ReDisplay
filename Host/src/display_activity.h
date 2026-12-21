#pragma once
#include <windows.h>

// Owned by the Host control thread for one stream only. Read device types,
// never keystrokes. The location and foreground window stay on the PC.
class DisplayActivity {
    HWND window_ = nullptr;
    HMONITOR monitor_ = nullptr;
    HWND foreground_ = nullptr;
    ULONGLONG stableSince_ = 0;
    ULONGLONG nextSignal_ = 0;
    POINT cursor_{};
    bool haveCursor_ = false;

public:
    explicit DisplayActivity(HMONITOR monitor) : monitor_(monitor) {
        if (!monitor_) return;
        haveCursor_ = GetCursorPos(&cursor_) != FALSE;
        window_ = CreateWindowExW(0, L"STATIC", L"", 0, 0, 0, 0, 0,
                                  HWND_MESSAGE, nullptr, GetModuleHandleW(nullptr), nullptr);
        if (!window_) return;
        RAWINPUTDEVICE devices[] = {{1, 2, RIDEV_INPUTSINK, window_},
                                    {1, 6, RIDEV_INPUTSINK, window_}};
        if (!RegisterRawInputDevices(devices, 2, sizeof(RAWINPUTDEVICE))) {
            DestroyWindow(window_);
            window_ = nullptr;
        }
    }

    DisplayActivity(const DisplayActivity&) = delete;
    DisplayActivity& operator=(const DisplayActivity&) = delete;
    ~DisplayActivity() {
        if (!window_) return;
        RAWINPUTDEVICE devices[] = {{1, 2, RIDEV_REMOVE, nullptr}, {1, 6, RIDEV_REMOVE, nullptr}};
        RegisterRawInputDevices(devices, 2, sizeof(RAWINPUTDEVICE));
        DestroyWindow(window_);
    }

    bool Poll() {
        if (!monitor_) return false;
        bool mouse = false, keyboard = false;
        MSG msg{};
        // Drain only our raw events, leaving other thread windows alone.
        for (int i = 0; window_ && i < 1024 && PeekMessageW(&msg, window_, WM_INPUT, WM_INPUT, PM_REMOVE); ++i) {
            RAWINPUTHEADER header{};
            UINT size = sizeof(header);
            if (GetRawInputData(reinterpret_cast<HRAWINPUT>(msg.lParam), RID_HEADER,
                                &header, &size, sizeof(header)) == sizeof(header)) {
                mouse |= header.dwType == RIM_TYPEMOUSE;
                keyboard |= header.dwType == RIM_TYPEKEYBOARD;
            }
            DefWindowProcW(window_, msg.message, msg.wParam, msg.lParam);
        }
        const auto now = GetTickCount64();
        HWND focus = GetForegroundWindow();
        if (focus != foreground_ || (GetAsyncKeyState(VK_MENU) & 0x8000) ||
            (GetAsyncKeyState(VK_LWIN) & 0x8000) || (GetAsyncKeyState(VK_RWIN) & 0x8000)) {
            foreground_ = focus;
            stableSince_ = now;
        }
        POINT pos{};
        bool onTarget = false;
        if (GetCursorPos(&pos)) {
            bool moved = haveCursor_ && (cursor_.x != pos.x || cursor_.y != pos.y);
            cursor_ = pos;
            haveCursor_ = true;
            onTarget = (mouse || moved) && MonitorFromPoint(pos, MONITOR_DEFAULTTONULL) == monitor_;
        }
        const bool typing = keyboard && focus && now - stableSince_ >= 400 &&
            !IsIconic(focus) && MonitorFromWindow(focus, MONITOR_DEFAULTTONULL) == monitor_;
        if ((!onTarget && !typing) || now < nextSignal_) return false;
        nextSignal_ = now + 250;
        return true;
    }
};

