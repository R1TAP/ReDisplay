#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <cfgmgr32.h>
#include <cwchar>
#include <timeapi.h>
#include <dxgi.h>
#include <algorithm>
#include <array>
#include <charconv>
#include <chrono>
#include <cmath>
#include <cstring>
#include <iostream>
#include <optional>
#include <set>
#include <tuple>
#include <iomanip>
#include <string_view>
#include <thread>

#include <winrt/Windows.Foundation.h>

#include "adb.h"
#include "display_manager.h"
#include "encoder.h"
#include "capture.h"
#include "transport.h"
#include "session.h"
#include "pointer_input.h"
#include "display_activity.h"

#pragma comment(lib, "ws2_32.lib")
#pragma comment(lib, "d3d11.lib")
#pragma comment(lib, "dxgi.lib")
#pragma comment(lib, "winmm.lib")
#pragma comment(lib, "cfgmgr32.lib")

using namespace std::chrono;
using namespace std::chrono_literals;

static std::atomic<bool> g_running{ true };

// Upper bits identify a streaming session, lower bits carry the requested Mbps.
static std::atomic<uint64_t> g_bitrateCommand{};
static std::atomic<uint64_t> g_inputCommand{};
static unsigned g_sessionNumber = 0;

static BOOL WINAPI ConsoleHandler(DWORD signal) {
    if (signal != CTRL_C_EVENT && signal != CTRL_CLOSE_EVENT) return FALSE;
    g_running = false;
    return TRUE;
}

static std::string WStringToUtf8(const std::wstring& wstr) {
    if (wstr.empty()) return "";
    int sz = WideCharToMultiByte(CP_UTF8, 0, wstr.data(), (int)wstr.size(), NULL, 0, NULL, NULL);
    std::string str(sz, 0);
    WideCharToMultiByte(CP_UTF8, 0, wstr.data(), (int)wstr.size(), &str[0], sz, NULL, NULL);
    return str;
}

static std::string EscapeJson(const std::string& input) {
    std::string output;
    for (char c : input) {
        if (c == '\\') output += "\\\\";
        else if (c == '"') output += "\\\"";
        else if (c == '\n') output += "\\n";
        else if (c == '\r') output += "\\r";
        else if (c == '\t') output += "\\t";
        else if (static_cast<unsigned char>(c) < 32) {
            constexpr char hex[] = "0123456789abcdef";
            output += "\\u00";
            output += hex[static_cast<unsigned char>(c) >> 4];
            output += hex[c & 0xf];
        } else output += c;
    }
    return output;
}


static void ReportState(bool gui, std::string_view status, const std::string& message) {
    if (gui) {
        std::cout << "{\"type\":\"state\",\"status\":\"" << status
                  << "\",\"message\":\"" << EscapeJson(message) << "\"}" << std::endl;
    } else {
        std::cout << '[' << status << "] " << message << std::endl;
    }
}

// Written only by the main session loop. Keep the first actionable cause.
static std::string failureCode, failureEndpoint;
static void Problem(bool gui, const std::string& code, const std::string& message) {
    if (!failureCode.empty()) return;
    failureCode = code;
    if (gui) std::cout << "{\"type\":\"state\",\"status\":\"error\",\"code\":\"" << code
        << "\",\"message\":\"" << EscapeJson(message) << "\"}" << std::endl;
    else ReportState(false, "error", message);
}

static std::set<std::tuple<DWORD, DWORD, DWORD>> GetVirtualModes(const DisplayInfo& display) {
    std::set<std::tuple<DWORD, DWORD, DWORD>> modes;
    if (display.isVirtual) {
        for (DWORD index = 0; ; ++index) {
            DEVMODEW mode{};
            mode.dmSize = sizeof(mode);
            if (!EnumDisplaySettingsW(display.deviceName.c_str(), index, &mode)) break;
            if (mode.dmBitsPerPel >= 32 && mode.dmDisplayFrequency > 1 && mode.dmDisplayFrequency <= 240) {
                modes.emplace(mode.dmPelsWidth, mode.dmPelsHeight, mode.dmDisplayFrequency);
            }
        }
    }

    return modes;
}

static void PrintVirtualModes(const DisplayInfo& display) {
    const auto modes = GetVirtualModes(display);
    std::cout << ",\"modes\":[";
    bool first = true;
    for (const auto& [width, height, fps] : modes) {
        if (!first) std::cout << ',';
        first = false;
        std::cout << "{\"width\":" << width << ",\"height\":" << height << ",\"fps\":" << fps << '}';
    }
    std::cout << ']';
}

static void PrintDisplays() {
    const auto displays = DisplayManager::EnumerateDisplays(true);
    std::cout << "{\"type\":\"displays\",\"displays\":[";
    for (size_t i = 0; i < displays.size(); ++i) {
        const auto& display = displays[i];
        if (i) std::cout << ',';
        std::cout << "{\"index\":" << display.index
                  << ",\"name\":\"" << EscapeJson(WStringToUtf8(display.deviceName)) << "\""
                  << ",\"adapter\":\"" << EscapeJson(WStringToUtf8(display.adapterName)) << "\""
                  << ",\"width\":" << display.width
                  << ",\"height\":" << display.height
                  << ",\"fps\":" << display.fps
                  << ",\"isPrimary\":" << (display.isPrimary ? "true" : "false")
                  << ",\"isVirtual\":" << (display.isVirtual ? "true" : "false");
        std::cout << ",\"selectionKey\":\"" << EscapeJson(WStringToUtf8(display.managedId)) << "\""
                  << ",\"connected\":" << (display.hMonitor ? "true" : "false");
        PrintVirtualModes(display);
        std::cout << '}';
    }
    std::cout << "]}" << std::endl;
}

static void PrintDevices() {
    AdbManager adb;
    const auto devices = adb.GetDevices();
    std::cout << "{\"type\":\"devices\",\"devices\":[";
    for (size_t i = 0; i < devices.size(); ++i) {
        const auto& device = devices[i];
        if (i) std::cout << ',';
        std::cout << "{\"serial\":\"" << EscapeJson(device.serial)
                  << "\",\"model\":\"" << EscapeJson(device.model)
                  << "\",\"product\":\"" << EscapeJson(device.product)
                  << "\",\"is_tablet\":" << (device.is_tablet ? "true" : "false") << '}';
    }
    std::cout << "]}" << std::endl;
}

static void PrintUsbSerials() {
    constexpr ULONG flags = CM_GETIDLIST_FILTER_ENUMERATOR | CM_GETIDLIST_FILTER_PRESENT;
    std::set<std::wstring> serials;
    for (int attempt = 0; attempt < 3; ++attempt) {
        ULONG size{};
        if (CM_Get_Device_ID_List_SizeW(&size, L"USB", flags) != CR_SUCCESS || !size) break;
        std::vector<wchar_t> ids(size);
        const auto result = CM_Get_Device_ID_ListW(L"USB", ids.data(), size, flags);
        if (result == CR_BUFFER_SMALL) continue;
        if (result != CR_SUCCESS) break;
        for (const auto* id = ids.data(); *id; id += std::wcslen(id) + 1) {
            const std::wstring_view device(id);
            if (device.starts_with(L"USB\\VID_")) serials.emplace(device.substr(device.rfind(L'\\') + 1));
        }
        break;
    }
    std::cout << "{\"serials\":[";
    bool first = true;
    for (const auto& serial : serials) {
        if (!first) std::cout << ',';
        first = false;
        std::cout << '"' << EscapeJson(WStringToUtf8(serial)) << '"';
    }
    std::cout << "]}" << std::endl;
}

struct Settings {
    bool matchVirtualMode = false;
    int width = 1752;
    int height = 2800;
    int fps = 180;
    int bitrate = 60;
    int port = 0;
    int display = -1;
    std::string displayName;
    std::string serial;
    std::string bufferMode = "lowlatency";
    std::string profile = "balanced";
    bool gui = false;
    bool reconnect = true;
    int saverSeconds = 0;
    bool disconnectVirtualDisplay = false;
    bool trace = false;
    bool input = false;
};

static bool ReadInteger(std::string_view value, int& result) {
    if (value.empty()) return false;
    const auto [end, error] = std::from_chars(value.data(), value.data() + value.size(), result);
    return error == std::errc{} && end == value.data() + value.size();
}

static bool LoadSettings(int argc, char* argv[], Settings& config) {
    wchar_t iniPath[32768];
    DWORD pathSize = GetFullPathNameW(L"config.ini", _countof(iniPath), iniPath, nullptr);
    if (pathSize > 0 && pathSize < _countof(iniPath)) {
        config.display = static_cast<int>(GetPrivateProfileIntW(L"Display", L"display_index", config.display, iniPath));
        config.width = GetPrivateProfileIntW(L"Display", L"width", config.width, iniPath);
        config.height = GetPrivateProfileIntW(L"Display", L"height", config.height, iniPath);
        config.fps = GetPrivateProfileIntW(L"Display", L"fps", config.fps, iniPath);
        config.bitrate = GetPrivateProfileIntW(L"Encoder", L"bitrate_mbps", config.bitrate, iniPath);
        config.port = GetPrivateProfileIntW(L"Device", L"port", config.port, iniPath);
        wchar_t serial[256]{};
        GetPrivateProfileStringW(L"Device", L"serial", L"auto", serial, _countof(serial), iniPath);
        config.serial = WStringToUtf8(serial);
        wchar_t profile[32]{};
        GetPrivateProfileStringW(L"Encoder", L"profile", L"balanced", profile, _countof(profile), iniPath);
        config.profile = WStringToUtf8(profile);
    }

    for (int i = 1; i < argc; ++i) {
        const std::string_view arg = argv[i];
        if (arg == "--gui") continue;
        if (arg == "--input") { config.input = true; continue; }
        if (arg == "--trace") { config.trace = true; continue; }
        if (arg == "--disconnect-virtual-display") { config.disconnectVirtualDisplay = true; continue; }
        if (arg == "--no-reconnect") { config.reconnect = false; continue; }
        if (arg == "--match-virtual-mode") { config.matchVirtualMode = true; continue; }
        if (i <= 3 && !arg.starts_with("--")) {
            int& field = (i == 1) ? config.display : (i == 2) ? config.fps : config.bitrate;
            if (!ReadInteger(arg, field)) return false;
            continue;
        }
        if (++i >= argc) return false;
        const std::string_view value = argv[i];
        if (arg == "--serial") config.serial = value;
        else if (arg == "--display-name") config.displayName = value;
        else if (arg == "--buffer-mode") config.bufferMode = value;
        else if (arg == "--profile") config.profile = value;
        else {
            int* field = nullptr;
            if (arg == "--display") field = &config.display;
            else if (arg == "--saver-seconds") field = &config.saverSeconds;
            else if (arg == "--width") field = &config.width;
            else if (arg == "--height") field = &config.height;
            else if (arg == "--fps") field = &config.fps;
            else if (arg == "--bitrate") field = &config.bitrate;
            else if (arg == "--port") field = &config.port;
            if (!field || !ReadInteger(value, *field)) return false;
        }
    }
    if (config.serial == "auto") config.serial.clear();
    return config.saverSeconds >= 0 && config.saverSeconds <= 600 && (!config.trace || config.gui) && config.display >= -1 && config.width > 0 && config.width <= 8192 &&
           config.height > 0 && config.height <= 8192 && config.fps >= 0 && config.fps <= 240 &&
           config.bitrate > 0 && config.bitrate <= 300 && config.port >= 0 && config.port <= 65535 &&
           (config.bufferMode == "smooth" || config.bufferMode == "lowlatency") &&
           (config.profile == "balanced" || config.profile == "office" || config.profile == "dynamic");
}

struct DisplayModeRestore {
    std::wstring device;
    DEVMODEW original{};
    DEVMODEW applied{};
    bool gui = false;

    ~DisplayModeRestore() {
        if (device.empty()) return;
        DEVMODEW current{};
        current.dmSize = sizeof(current);
        if (!EnumDisplaySettingsW(device.c_str(), ENUM_CURRENT_SETTINGS, &current) ||
            current.dmPelsWidth != applied.dmPelsWidth || current.dmPelsHeight != applied.dmPelsHeight ||
            current.dmDisplayFrequency != applied.dmDisplayFrequency ||
            current.dmDisplayOrientation != original.dmDisplayOrientation) return;
        original.dmFields = DM_PELSWIDTH | DM_PELSHEIGHT | DM_DISPLAYFREQUENCY;
        const auto result = ChangeDisplaySettingsExW(device.c_str(), &original, nullptr, 0, nullptr);
        if (result != DISP_CHANGE_SUCCESSFUL) {
            ReportState(gui, "mode_warning", "Could not restore the original virtual display mode");
        }
    }
};


struct VirtualDisplaySession {
    std::wstring device;
    bool gui;

    void Disconnect() const {
        if (device.empty()) return;
        const auto result = DisplayManager::SetVirtualDisplayConnected(device, false);
        if (result != ERROR_SUCCESS && result != ERROR_NOT_SUPPORTED) {
            const auto message = "Could not disconnect the virtual display (" + std::to_string(result) + ")";
            std::cerr << "[Display] " << message << '\n';
            ReportState(gui, "mode_warning", message);
        }
    }
};

static DisplayInfo ConfigureDisplay(const Settings& config, DisplayModeRestore& restore, VirtualDisplaySession& session) {
    DisplayInfo display{};
    if (config.matchVirtualMode) {
        for (const auto& candidate : DisplayManager::EnumerateDisplays(true)) {
            if (!candidate.isVirtual) continue;
            if (candidate.hMonitor) {
                display = candidate;
                break;
            }
            if (display.managedId.empty()) display = candidate;
        }
    } else if (config.displayName.empty() && config.display >= 0) {
        display = DisplayManager::PickTargetDisplay(config.display, config.width, config.height);
    } else {
        for (const auto& candidate : DisplayManager::EnumerateDisplays(true)) {
            if (config.displayName.empty() ? candidate.isVirtual :
                config.displayName == WStringToUtf8(candidate.deviceName) ||
                config.displayName == WStringToUtf8(candidate.managedId)) {
                display = candidate;
                break;
            }
        }
        if (config.displayName.empty() && !display.hMonitor && display.managedId.empty()) {
            display = DisplayManager::PickTargetDisplay(-1, config.width, config.height);
        }
    }
    if (!display.hMonitor && !display.managedId.empty()) {
        const auto result = DisplayManager::SetVirtualDisplayConnected(display.managedId, true);
        if (result != ERROR_SUCCESS) {
            ReportState(config.gui, "mode_warning", "Could not connect the virtual display (" + std::to_string(result) + ")");
            return {};
        }
        session.device = display.managedId;
        for (int attempt = 0; attempt < 20 && g_running && !display.hMonitor; ++attempt) {
            for (const auto& candidate : DisplayManager::EnumerateDisplays()) {
                if (candidate.managedId == session.device) {
                    display = candidate;
                    break;
                }
            }
            if (!display.hMonitor) std::this_thread::sleep_for(50ms);
        }
    }
    if (!display.hMonitor || !display.isVirtual) return display;

    const int requested = config.fps > 0 ? config.fps : display.fps;
    int targetWidth = config.width;
    int targetHeight = config.height;
    const auto modes = GetVirtualModes(display);
    if (config.matchVirtualMode) {
        const double aspect = static_cast<double>(config.width) / config.height;
        const auto pixels = static_cast<long long>(config.width) * config.height;
        std::optional<std::tuple<double, long long, DWORD, DWORD>> closest;
        for (const auto& [width, height, rate] : modes) {
            if ((width >= height) != (config.width >= config.height)) continue;
            const auto area = static_cast<long long>(width) * height;
            if (area > pixels) continue;
            const auto candidate = std::make_tuple(
                std::abs(std::log((static_cast<double>(width) / height) / aspect)),
                pixels - area, width, height);
            if (!closest || candidate < *closest) closest = candidate;
        }
        if (closest) {
            targetWidth = static_cast<int>(std::get<2>(*closest));
            targetHeight = static_cast<int>(std::get<3>(*closest));
        }
    }
    int modeFps = 0;
    int firstModeFps = 0;
    for (const auto& [width, height, rate] : modes) {
        if (width != static_cast<DWORD>(targetWidth) || height != static_cast<DWORD>(targetHeight)) continue;
        if (!firstModeFps) firstModeFps = rate;
        if (rate <= static_cast<DWORD>(requested)) modeFps = rate;
    }
    if (!modeFps) modeFps = firstModeFps;
    if (!modeFps) {
        if (config.matchVirtualMode) {
            Problem(config.gui, "DISPLAY_FIT", "No virtual display mode matches the Android screen orientation. Run Fit device before using auto-connect.");
            return {};
        }
        ReportState(config.gui, "mode_warning", "The requested resolution is unavailable. Using the current Windows mode.");
        return display;
    }
    if (modeFps == display.fps && targetWidth == display.width && targetHeight == display.height) return display;

    DEVMODEW mode{};
    mode.dmSize = sizeof(mode);
    if (!EnumDisplaySettingsW(display.deviceName.c_str(), ENUM_CURRENT_SETTINGS, &mode)) {
        return config.matchVirtualMode ? DisplayInfo{} : display;
    }
    restore.original = mode;
    mode.dmPelsWidth = targetWidth;
    mode.dmPelsHeight = targetHeight;
    mode.dmDisplayFrequency = modeFps;
    mode.dmFields = DM_PELSWIDTH | DM_PELSHEIGHT | DM_DISPLAYFREQUENCY;
    const LONG result = ChangeDisplaySettingsExW(display.deviceName.c_str(), &mode, nullptr, 0, nullptr);
    if (result != DISP_CHANGE_SUCCESSFUL) {
        if (config.matchVirtualMode && (display.width != targetWidth || display.height != targetHeight)) {
            Problem(config.gui, "DISPLAY_MODE", "Windows could not apply the virtual display mode for auto-connect (" + std::to_string(result) + ")");
            return {};
        }
        ReportState(config.gui, "mode_warning", "Display mode change rejected (" + std::to_string(result) +
                    "). Streaming with current Windows mode.");
        return display;
    }
    restore.device = display.deviceName;
    restore.applied = mode;
    restore.gui = config.gui;
    const int attempts = config.matchVirtualMode ? 20 : 1;
    for (int attempt = 0; attempt < attempts && g_running; ++attempt) {
        for (const auto& updated : DisplayManager::EnumerateDisplays()) {
            if (updated.deviceName != display.deviceName) continue;
            if (!config.matchVirtualMode ||
                (updated.width == targetWidth && updated.height == targetHeight && updated.fps == modeFps)) return updated;
        }
        if (attempt + 1 < attempts) std::this_thread::sleep_for(50ms);
    }
    return {};
}

static winrt::com_ptr<ID3D11Device> CreateEncodeDevice() {
    winrt::com_ptr<IDXGIFactory1> factory;
    if (FAILED(CreateDXGIFactory1(IID_PPV_ARGS(factory.put())))) return {};
    for (UINT i = 0; ; ++i) {
        winrt::com_ptr<IDXGIAdapter1> adapter;
        if (FAILED(factory->EnumAdapters1(i, adapter.put()))) break;
        DXGI_ADAPTER_DESC1 desc{};
        if (FAILED(adapter->GetDesc1(&desc)) || desc.VendorId != 0x10de || (desc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE)) {
            continue;
        }
        winrt::com_ptr<ID3D11Device> device;
        if (SUCCEEDED(D3D11CreateDevice(adapter.get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                                       nullptr, 0, D3D11_SDK_VERSION, device.put(), nullptr, nullptr))) return device;
    }
    return {};
}

struct ForwardedPort {
    AdbManager& adb;
    const std::string& serial;
    int port;
    ~ForwardedPort() { if (port) adb.RemovePortForward(serial, port); }
};

struct StreamSocket {
    SOCKET value = INVALID_SOCKET;
    ~StreamSocket() { if (value != INVALID_SOCKET) closesocket(value); }
};

static SOCKET ConnectToClient(int port, SessionKey& key, int maxAttempts = 15) {
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(static_cast<u_short>(port));
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    for (int attempt = 0; g_running && attempt < maxAttempts; ++attempt) {
        StreamSocket sock{ socket(AF_INET, SOCK_STREAM, IPPROTO_TCP) };
        if (sock.value == INVALID_SOCKET) return INVALID_SOCKET;

        int enabled = 1;
        int sendTimeoutMs = 500;
        // Bound queued TCP data on the Host side. The ADB tunnel also buffers independently.
        int sendBuffer = 256 * 1024;
        setsockopt(sock.value, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&enabled), sizeof(enabled));
        setsockopt(sock.value, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char*>(&sendTimeoutMs), sizeof(sendTimeoutMs));
        setsockopt(sock.value, SOL_SOCKET, SO_SNDBUF, reinterpret_cast<const char*>(&sendBuffer), sizeof(sendBuffer));
        int receiveTimeoutMs = 1800;
        setsockopt(sock.value, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&receiveTimeoutMs), sizeof(receiveTimeoutMs));
        if (connect(sock.value, reinterpret_cast<const sockaddr*>(&address), sizeof(address)) == 0 && key.Authenticate(sock.value)) {
            return std::exchange(sock.value, INVALID_SOCKET);
        }
        std::this_thread::sleep_for(200ms);
    }
    return INVALID_SOCKET;
}

class ClientControl {
    static constexpr unsigned PointerRecordBytes = 10;
    // Matches Android PointerSender.MAX_BATCH_RECORDS.
    static constexpr unsigned MaxPointerBatchBytes = 32 * PointerRecordBytes;

public:
    ClientControl(bool gui, PointerInput& input, bool enabled)
        : m_gui(gui), m_input(input), m_inputEnabled(enabled) {}

    void SetInputMode(bool enabled, AsyncNetworkSender& sender) {
        m_input.Cancel();
        m_inputEnabled = enabled;
        sender.SetInputMode(enabled, ++m_inputGeneration);
    }

    bool Poll(SOCKET socket) {
        if (m_ready && steady_clock::now() - m_lastPong > 6s) return false;
        fd_set readable;
        FD_ZERO(&readable);
        FD_SET(socket, &readable);
        timeval timeout{ 0, 100000 };
        const int readableCount = select(0, &readable, nullptr, nullptr, &timeout);
        if (readableCount <= 0) return readableCount == 0;

        if (m_payloadSize) {
            if (!Read(socket, m_payload.data(), m_payloadSize)) return false;
            if (m_read == m_payloadSize) {
                if (m_packet.packet_type == PACKET_TYPE_POINTER) {
                    if (m_inputEnabled && Network64(m_packet.timestamp_us) == m_inputGeneration) {
                        for (unsigned offset = 0; offset < m_payloadSize; offset += PointerRecordBytes) {
                            const auto* record = reinterpret_cast<const unsigned char*>(m_payload.data() + offset);
                            if (!m_input.Apply(record)) {
                                std::cerr << "[Input] Target changed or pointer delivery failed (" << GetLastError() << ")\n";
                                return false;
                            }
                            ++inputEvents;
                        }
                    }
                } else if (m_gui) ReportPayload();
                m_read = m_payloadSize = 0;
            }
            return true;
        }

        if (!Read(socket, reinterpret_cast<char*>(&m_packet), sizeof(m_packet))) return false;
        if (m_read < sizeof(m_packet)) return true;
        m_read = 0;
        if (m_packet.magic != htonl(REDISPLAY_MAGIC)) return false;
        const auto size = ntohl(m_packet.payload_size);
        switch (m_packet.packet_type) {
        case PACKET_TYPE_READY:
            if (m_ready || size) return false;
            m_ready = true;
            m_lastPong = steady_clock::now();
            return true;
        case PACKET_TYPE_REQUEST_IDR:
            if (!m_ready || size) return false;
            requestIdr = true;
            return true;
        case PACKET_TYPE_POINTER:
            if (!m_ready || size == 0 || size > MaxPointerBatchBytes || size % PointerRecordBytes != 0)
                return false;
            m_payloadSize = size;
            return true;
        case PACKET_TYPE_INPUT_MODE:
            if (!m_ready || size) return false;
            inputModeConfirmed = Network64(m_packet.timestamp_us) == m_inputGeneration &&
                                 m_packet.flags == static_cast<uint8_t>(m_inputEnabled);
            return true;
        case PACKET_TYPE_PONG:
            m_lastPong = steady_clock::now();
            if (!m_ready || (size && size != 16)) return false;
            m_payloadSize = size;
            return true;
        case PACKET_TYPE_CLIENT_TRACE:
            if (!m_ready || !size || size % 32 || size > m_payload.size()) return false;
            m_payloadSize = size;
            return true;
        case PACKET_TYPE_CLIENT_INFO:
        case PACKET_TYPE_CLIENT_STATS:
            if (!m_ready || !size || size > m_payload.size()) return false;
            m_payloadSize = size;
            return true;
        default:
            return false;
        }
    }

    bool WaitForReady(SOCKET socket) {
        const auto deadline = steady_clock::now() + 2500ms;
        while (g_running && !m_ready && steady_clock::now() < deadline) {
            if (!Poll(socket)) return false;
        }
        return m_ready && g_running;
    }

    bool inputModeConfirmed = false;
    uint64_t inputEvents = 0;
    std::atomic<bool> requestIdr{ false };

private:
    uint64_t ReadTime(unsigned offset) const {
        uint64_t value;
        std::memcpy(&value, m_payload.data() + offset, sizeof(value));
        return Network64(value);
    }

    void ReportPayload() const {
        if (m_packet.packet_type == PACKET_TYPE_PONG) {
            const auto received = ClockUs(steady_clock::now());
            std::cout << "{\"type\":\"clock_sync\",\"hostSendUs\":" << Network64(m_packet.timestamp_us)
                      << ",\"clientReceiveUs\":" << ReadTime(0) << ",\"clientSendUs\":" << ReadTime(8)
                      << ",\"hostReceiveUs\":" << received << '}' << std::endl;
            return;
        }
        if (m_packet.packet_type == PACKET_TYPE_CLIENT_TRACE) {
            std::cout << "{\"type\":\"client_trace\",\"frames\":[";
            for (unsigned i = 0; i < m_payloadSize; i += 32) {
                if (i) std::cout << ',';
                std::cout << '[' << ReadTime(i) << ',' << ReadTime(i + 8) << ','
                          << ReadTime(i + 16) << ',' << ReadTime(i + 24) << ']';
            }
            std::cout << "]}" << std::endl;
            return;
        }
        std::cout << "{\"type\":\""
                  << (m_packet.packet_type == PACKET_TYPE_CLIENT_INFO ? "client_info" : "client_stats")
                  << "\",\"payload\":\"" << EscapeJson(std::string(m_payload.data(), m_payloadSize))
                  << "\"}" << std::endl;
    }

    bool Read(SOCKET socket, char* buffer, unsigned size) {
        const int received = recv(socket, buffer + m_read, size - m_read, 0);
        if (received <= 0) return false;
        m_read += received;
        return true;
    }

    bool m_gui;
    PointerInput& m_input;
    bool m_inputEnabled;
    uint64_t m_inputGeneration = 0;
    steady_clock::time_point m_lastPong{};
    bool m_ready = false;
    PacketHeader m_packet{};
    std::array<char, MAX_CONTROL_BYTES> m_payload{};
    unsigned m_read = 0;
    unsigned m_payloadSize = 0;
};

struct EncodeStats {
    uint64_t frames = 0;
    uint64_t keyframes = 0;
    uint64_t microseconds = 0;
    uint64_t captureToEncodeUs = 0;
    uint64_t bytes = 0;
    size_t maxBytes = 0;
    uint64_t failures = 0;
    uint64_t gaps = 0;
    std::array<uint64_t, 256> durations{};
    std::array<uint64_t, 256> intervals{};
};

static double PercentileMs(const std::array<uint64_t, 256>& sorted, uint64_t count, unsigned percentile) {
    count = std::min<uint64_t>(count, sorted.size());
    return count ? sorted[(count * percentile - 1) / 100] / 1000.0 : 0.0;
}

static double AverageMs(uint64_t microseconds, uint64_t count) {
    return count ? microseconds / (1000.0 * count) : 0.0;
}

static uint64_t ProcessCpuUs() {
    FILETIME creation, exit, kernel, user;
    if (!GetProcessTimes(GetCurrentProcess(), &creation, &exit, &kernel, &user)) return 0;
    const auto ticks = [](FILETIME time) {
        return (static_cast<uint64_t>(time.dwHighDateTime) << 32) | time.dwLowDateTime;
    };
    return (ticks(kernel) + ticks(user)) / 10;
}

static void Stream(AdbManager& adb, const AdbDevice& android, Settings& config, VirtualDisplaySession& virtualDisplay) {
    if (config.gui) {
        std::cout << "{\"type\":\"device_selected\",\"serial\":\"" << EscapeJson(android.serial)
                  << "\",\"model\":\"" << EscapeJson(android.model) << "\"}" << std::endl;
    }
    ReportState(config.gui, "connecting", "Opening an ADB tunnel");
    SessionKey session;
    if (!session.Generate()) { Problem(config.gui, "SESSION", "Session key generation failed"); return; }
    const ForwardedPort forward{ adb, android.serial, adb.SetupPortForward(android.serial, config.port, session.endpoint) };
    if (!forward.port) {
        Problem(config.gui, adb.forwardError, "ADB port forward failed");
        return;
    }
    if (!g_running) return;
    ReportState(config.gui, "launching_app", "Launching ReDisplay on " + android.model);
    const bool warmLaunch = adb.LaunchClientApp(android.serial, session.endpoint, session.BootstrapKey(), config.saverSeconds);
    if (!g_running) return;
    if (!warmLaunch && !adb.LaunchClientApp(android.serial, session.endpoint, session.BootstrapKey(), config.saverSeconds, true)) {
        Problem(config.gui, "APP_START", "ReDisplay could not start on Android");
        return;
    }

    if (!g_running) return;
    failureEndpoint = session.endpoint;
    DisplayModeRestore restore;
    const auto display = ConfigureDisplay(config, restore, virtualDisplay);
    if (!display.hMonitor) {
        Problem(config.gui, "DISPLAY", "The selected display is unavailable");
        return;
    }
    const int requestedFps = config.fps > 0 ? config.fps : display.fps;
    // WGC can deliver at the compositor cadence even when an existing VDD advertises a lower mode.
    const int fps = display.isVirtual && !config.matchVirtualMode ? requestedFps : std::min(requestedFps, display.fps);
    auto device = CreateEncodeDevice();
    if (!device) {
        Problem(config.gui, "GPU", "Could not create a D3D11 device on an NVIDIA adapter");
        return;
    }

    StreamSocket sock{ ConnectToClient(forward.port, session, warmLaunch ? 8 : 15) };
    if (sock.value == INVALID_SOCKET && warmLaunch && g_running &&
        adb.LaunchClientApp(android.serial, session.endpoint, session.BootstrapKey(), config.saverSeconds, true)) {
        sock.value = ConnectToClient(forward.port, session);
    }
    if (sock.value == INVALID_SOCKET) {
        Problem(config.gui, "RECEIVER", "Could not connect to the Android receiver");
        return;
    }

    const unsigned sessionNumber = ++g_sessionNumber;
    std::mutex encoderMutex;
    NvEncoderD3D11 encoder;
    AsyncNetworkSender sender(sock.value, config.bufferMode == "smooth" ? 12 : 2, config.trace);
    std::mutex statsMutex;
    EncodeStats encodeStats;
    uint64_t previousEncodeStart = 0;
    uint64_t previousFrameId = 0;
    PointerInput pointer(display);
    ClientControl control(config.gui, pointer, config.input);
    bool needIdr = true;
    unsigned consecutiveEncodeFailures = 0;
    std::atomic<bool> encodeHealthy{ true };
    ScreenCapture capture;
    const auto encodeFrame = [&](ID3D11Texture2D* texture, steady_clock::time_point capturedAt) {
        if (!sender.alive || !g_running || !encodeHealthy) return;
        const auto start = steady_clock::now();
        const auto startUs = ClockUs(start);
        EncodedPacket packet;
        packet.payload = sender.TakePayloadBuffer();
        bool keyframe = false;
        if (control.requestIdr.exchange(false)) needIdr = true;
        bool encoded;
        {
            std::lock_guard lock(encoderMutex);
            encoded = encoder.EncodeFrame(texture, needIdr, packet.payload, keyframe);
        }
        if (!encoded ||
            packet.payload.empty() || packet.payload.size() > MAX_VIDEO_BYTES) {
            needIdr = true;
            {
                std::lock_guard lock(statsMutex);
                ++encodeStats.failures;
            }
            if (++consecutiveEncodeFailures >= 8) encodeHealthy = false;
            return;
        }
        consecutiveEncodeFailures = 0;
        packet.encodedAt = steady_clock::now();
        {
            std::lock_guard lock(statsMutex);
            const uint64_t duration = duration_cast<microseconds>(packet.encodedAt - start).count();
            const size_t index = encodeStats.frames++ % encodeStats.durations.size();
            if (keyframe) ++encodeStats.keyframes;
            encodeStats.durations[index] = duration;
            if (previousEncodeStart) {
                encodeStats.intervals[encodeStats.gaps++ % encodeStats.intervals.size()] = startUs - previousEncodeStart;
            }
            previousEncodeStart = startUs;
            encodeStats.bytes += packet.payload.size();
            encodeStats.maxBytes = std::max(encodeStats.maxBytes, packet.payload.size());
            encodeStats.microseconds += duration;
            encodeStats.captureToEncodeUs += duration_cast<microseconds>(packet.encodedAt - capturedAt).count();
        }
        if (needIdr && !keyframe) return;
        packet.header.magic = htonl(REDISPLAY_MAGIC);
        packet.header.packet_type = PACKET_TYPE_VIDEO;
        packet.header.flags = keyframe ? FLAG_KEYFRAME : FLAG_NONE;
        previousFrameId = std::max(previousFrameId + 1, ClockUs(capturedAt));
        packet.header.timestamp_us = Network64(previousFrameId);
        packet.header.payload_size = htonl(static_cast<uint32_t>(packet.payload.size()));
        needIdr = !sender.Push(std::move(packet));
    };
    HMONITOR capturedMonitor = display.hMonitor;
    bool captureReady = capture.Initialize(device.get(), capturedMonitor, fps, encodeFrame);
    // The desktop path can be active before WGC can open its monitor after a topology change.
    for (int retry = 0; !captureReady && !display.managedId.empty() && g_running && retry < 4; ++retry) {
        capture.Stop();
        std::this_thread::sleep_for(125ms);
        if (!g_running) break;
        const auto displays = DisplayManager::EnumerateDisplays();
        const auto monitor = std::find_if(displays.begin(), displays.end(), [&](const auto& candidate) {
            return candidate.managedId == display.managedId;
        });
        if (monitor != displays.end() && monitor->hMonitor) {
            capturedMonitor = monitor->hMonitor;
            captureReady = capture.Initialize(device.get(), capturedMonitor, fps, encodeFrame);
        }
    }
    if (!captureReady) {
        Problem(config.gui, "CAPTURE", "Screen capture initialization failed");
        return;
    }

    const int width = capture.GetWidth();
    const int height = capture.GetHeight();
    if (!encoder.Initialize(device.get(), width, height, fps, config.bitrate, config.profile)) {
        Problem(config.gui, encoder.failure, "NVENC encoder initialization failed");
        return;
    }
    const PacketHeader header{ htonl(REDISPLAY_MAGIC), PACKET_TYPE_CONFIG, static_cast<uint8_t>(config.input), htons(config.trace ? CLIENT_TRACE_V1 : CLIENT_TELEMETRY_V1), 0, htonl(sizeof(ConfigPayload)) };
    const ConfigPayload payload{ htonl(width), htonl(height), htonl(fps) };
    if (!SendPacket(sock.value, header, &payload, sizeof(payload))) {
        if (g_running) Problem(config.gui, "LINK", "Failed to send stream configuration");
        return;
    }
    if (!control.WaitForReady(sock.value)) {
        if (g_running) Problem(config.gui, "DECODER", "Android decoder did not become ready");
        return;
    }
    sender.Start();
    if (!capture.Start()) {
        Problem(config.gui, "CAPTURE_START", "Screen capture could not start");
        return;
    }

    if (!display.isPrimary && !display.managedId.empty()) virtualDisplay.device = display.managedId;

    if (config.gui) {
        std::cout << "{\"type\":\"state\",\"status\":\"streaming\",\"display\":" << display.index
                  << ",\"width\":" << width << ",\"height\":" << height << ",\"fps\":" << fps
                  << ",\"session\":" << sessionNumber << ",\"input\":" << (config.input ? "true" : "false")
                  << ",\"displayHz\":" << display.fps << ",\"bitrate\":" << config.bitrate << ",\"device\":\"" << EscapeJson(android.model)
                  << "\",\"encoderProfile\":\"" << config.profile << "\",\"codec\":\"H.264\",\"chroma\":\"4:2:0\""
                  << ",\"rateControl\":\"CBR\",\"nvencPreset\":\"" << encoder.PresetName() << "\""
                  << ",\"vbvFrames\":" << encoder.VbvFrames()
                  << ",\"queueLimit\":" << (config.bufferMode == "smooth" ? 12 : 2)
                  << '}' << std::endl;
    } else {
        std::cout << "[Streaming] " << width << 'x' << height << " @" << fps << " Hz" << std::endl;
    }

    DisplayActivity activity(config.saverSeconds ? capturedMonitor : nullptr);
    NetworkStats network;
    if (config.trace) network.trace.reserve(256);
    auto lastTime = steady_clock::now();
    uint64_t lastSent = 0, lastBytes = 0, lastArrived = 0;
    uint64_t lastCpu = ProcessCpuUs();
    while (g_running && sender.alive && capture.IsHealthy() && encodeHealthy && control.Poll(sock.value)) {
        if (activity.Poll()) sender.SignalActivity();
        if (std::exchange(control.inputModeConfirmed, false)) {
            std::cout << "{\"type\":\"input_result\",\"session\":" << sessionNumber
                      << ",\"input\":" << (config.input ? "true" : "false") << ",\"success\":true}" << std::endl;
        }
        const auto inputCommand = g_inputCommand.exchange(0);
        if (inputCommand && (inputCommand >> 32) == sessionNumber) {
            config.input = (inputCommand & 1) != 0;
            control.SetInputMode(config.input, sender);
        }
        const auto command = g_bitrateCommand.exchange(0);
        if (command && (command >> 32) == sessionNumber) {
            int mbps = static_cast<int>(command & 0xffffffff);
            bool success;
            {
                std::lock_guard lock(encoderMutex);
                success = encoder.SetBitrate(mbps);
            }
            if (success) config.bitrate = mbps;
            std::cout << "{\"type\":\"bitrate_result\",\"session\":" << sessionNumber
                      << ",\"bitrate\":" << mbps << ",\"success\":" << (success ? "true" : "false") << '}' << std::endl;
        }
        const auto now = steady_clock::now();
        if (now - lastTime < 500ms) continue;

        const double elapsed = duration<double>(now - lastTime).count();
        sender.TakeStats(network);
        const auto sent = network.frames;
        const auto bytes = network.bytes;
        const auto arrived = capture.GetArrivedFrameCount();
        EncodeStats encoded;
        {
            std::lock_guard lock(statsMutex);
            encoded = std::exchange(encodeStats, {});
        }
        const double sentFps = (sent - lastSent) / elapsed;
        const double wgcFps = (arrived - lastArrived) / elapsed;
        const double encodeFps = encoded.frames / elapsed;
        const double mbps = (bytes - lastBytes) * 8.0 / (elapsed * 1000000.0);
        const double encodeMs = AverageMs(encoded.microseconds, encoded.frames);
        const auto dropped = network.dropped;
        const auto cpu = ProcessCpuUs();
        const double cpuPercent = cpu >= lastCpu ? (cpu - lastCpu) / (elapsed * 10000.0) : 0.0;
        lastCpu = cpu;

        if (config.gui) {
            const auto count = std::min<uint64_t>(encoded.frames, encoded.durations.size());
            std::sort(encoded.durations.begin(), encoded.durations.begin() + count);
            const auto gaps = std::min<uint64_t>(encoded.gaps, encoded.intervals.size());
            std::sort(encoded.intervals.begin(), encoded.intervals.begin() + gaps);
            std::cout << std::fixed << std::setprecision(1) << "{\"type\":\"stats\",\"fps\":" << sentFps
                      << ",\"wgcFps\":" << wgcFps << ",\"encodeFps\":" << encodeFps << ",\"mbps\":" << mbps
                      << std::setprecision(2) << ",\"encodeMs\":" << encodeMs
                      << ",\"encodeP50Ms\":" << PercentileMs(encoded.durations, count, 50)
                      << ",\"encodeP95Ms\":" << PercentileMs(encoded.durations, count, 95)
                      << ",\"encodeP99Ms\":" << PercentileMs(encoded.durations, count, 99)
                      << ",\"encodeGapP95Ms\":" << PercentileMs(encoded.intervals, gaps, 95)
                      << ",\"inputEvents\":" << control.inputEvents << ",\"encodeFailures\":" << encoded.failures
                      << ",\"encodeSamples\":" << encoded.frames
                      << ",\"keyframes\":" << encoded.keyframes
                      << ",\"captureToEncodeAvgMs\":" << AverageMs(encoded.captureToEncodeUs, encoded.frames)
                      << ",\"hostCpuPercent\":" << cpuPercent
                      << ",\"encodeFrameAvgBytes\":" << (encoded.frames ? encoded.bytes / encoded.frames : 0)
                      << ",\"encodeFrameMaxBytes\":" << encoded.maxBytes
                      << ",\"wgcSuperseded\":" << capture.GetSupersededFrameCount()
                      << ",\"windowMs\":" << elapsed * 1000.0
                      << ",\"queueDepth\":" << network.queueDepth << ",\"queuePeak\":" << network.queuePeak
                      << ",\"sendAvgMs\":" << AverageMs(network.sendUs, network.sendSamples)
                      << ",\"sendMaxMs\":" << network.sendMaxUs / 1000.0
                      << ",\"encodeToSendAvgMs\":" << AverageMs(network.encodeToSendUs, network.sendSamples)
                      << ",\"frames\":" << sent
                      << ",\"dropped\":" << dropped << ",\"bytes\":" << bytes
                      << ",\"device\":\"" << EscapeJson(android.model) << "\"}" << std::endl;
            if (!network.trace.empty()) {
                std::cout << "{\"type\":\"host_trace\",\"frames\":[";
                const char* separator = "";
                for (const auto& [id, encodedUs, sentUs] : network.trace) {
                    std::cout << separator << '[' << id << ',' << encodedUs << ',' << sentUs << ']';
                    separator = ",";
                }
                std::cout << "]}" << std::endl;
            }
        } else {
            std::cout << std::fixed << std::setprecision(1) << "\rWGC " << wgcFps << " FPS | NVENC " << encodeFps
                      << " FPS (" << std::setprecision(2) << encodeMs << " ms) | TCP " << sentFps << " FPS ("
                      << mbps << " Mbps) | Drop " << dropped << "    " << std::flush;
        }
        lastTime = now;
        lastSent = sent;
        lastBytes = bytes;
        lastArrived = arrived;
    }
    capture.Stop();
    sender.Stop();
    if (!encodeHealthy) Problem(config.gui, "ENC_STOP", "NVENC stopped producing valid frames");
    if (g_running && encodeHealthy) ReportState(config.gui, "disconnected", "Stream closed. Waiting to reconnect");
}

int main(int argc, char* argv[]) {
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    Settings config;
    for (int i = 1; i < argc; ++i) {
        const std::string_view arg = argv[i];
        if (arg == "--codec-info") {
            auto device = CreateEncodeDevice();
            const auto api = NvEncoderD3D11::MaxApi();
            std::cout << "{\"device\":" << (device ? "true" : "false")
                << ",\"api\":" << api << ",\"required\":" << ((NVENCAPI_MAJOR_VERSION << 4) | NVENCAPI_MINOR_VERSION) << "}\n";
            return 0;
        }
        if (arg == "--list-displays") { PrintDisplays(); return 0; }
        if (arg == "--list-devices") { PrintDevices(); return 0; }
        if (arg == "--list-usb-serials") { PrintUsbSerials(); return 0; }
        if (arg == "--driver-info") {
            const auto driver = DisplayManager::GetVddDriverInfo();
            std::cout << "{\"present\":" << (driver.present ? "true" : "false")
                      << ",\"started\":" << (driver.started ? "true" : "false")
                      << ",\"version\":\"" << EscapeJson(WStringToUtf8(driver.version)) << "\"}\n";
            return 0;
        }
        if (arg == "--driver-status") {
            std::cout << (DisplayManager::IsVddDriverInstalled() ? "true" : "false") << std::endl;
            return 0;
        }
        if (arg == "--version") { std::cout << "ReDisplay Host 1.3.8\n"; return 0; }
        if (arg == "--gui") config.gui = true;
    }
    if (!LoadSettings(argc, argv, config)) {
        Problem(config.gui, "CONFIG", "Invalid command-line or INI settings");
        return 2;
    }

    AdbManager adb;
    if (adb.GetAdbPath().empty()) {
        Problem(config.gui, "ADB_MISSING", "ADB not found");
        return 1;
    }

    WSADATA wsa{};
    if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) {
        Problem(config.gui, "SOCKET", "Winsock initialization failed");
        return 1;
    }
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    SetConsoleCtrlHandler(ConsoleHandler, TRUE);
    if (config.gui && GetFileType(GetStdHandle(STD_INPUT_HANDLE)) == FILE_TYPE_PIPE) {
        std::thread([] {
            // Electron closes the pipe when it stops the Host or exits.
            std::string line;
            while (std::getline(std::cin, line)) {
                const auto nameEnd = line.find(' ');
                if (nameEnd == std::string::npos) continue;
                const auto valueStart = line.find(' ', nameEnd + 1);
                if (valueStart == std::string::npos) continue;
                const std::string_view command(line);
                int session = 0, value = 0;
                if (!ReadInteger(command.substr(nameEnd + 1, valueStart - nameEnd - 1), session) || session < 1 ||
                    !ReadInteger(command.substr(valueStart + 1), value)) continue;
                const auto name = command.substr(0, nameEnd);
                if (name == "bitrate" && value > 0 && value <= 300)
                    g_bitrateCommand = (uint64_t(session) << 32) | uint32_t(value);
                if (name == "input" && (value == 0 || value == 1))
                    g_inputCommand = (uint64_t(session) << 32) | uint32_t(value);
            }
            g_running = false;
        }).detach();
    }

    unsigned attempts = 0;
    VirtualDisplaySession virtualDisplay{ {}, config.gui };
    while (g_running) {
        auto devices = adb.GetDevices();
        if (!g_running) break;
        const auto selected = config.serial.empty()
            ? std::find_if(devices.begin(), devices.end(), [](const auto& d) { return d.is_tablet; })
            : std::find_if(devices.begin(), devices.end(), [&](const auto& d) { return d.serial == config.serial; });
        if (selected != devices.end() || (config.serial.empty() && !devices.empty())) {
            const auto& device = selected != devices.end() ? *selected : devices.front();
            config.serial = device.serial;
            failureCode.clear();
            failureEndpoint.clear();
            const auto before = steady_clock::now();
            Stream(adb, device, config, virtualDisplay);
            if (failureCode.empty() || steady_clock::now() - before > 60s) attempts = 0;
            if (g_running && !failureCode.empty()) {
                adb.ReportFailure(device.serial, failureEndpoint, failureCode);
                const bool temporary = failureCode == "APP_START" || failureCode == "RECEIVER" ||
                    failureCode == "LINK" || failureCode == "ADB_OFFLINE" || failureCode == "ADB_FORWARD" ||
                    failureCode == "ENC_BUSY" || failureCode == "ENC_STOP" || failureCode == "DECODER";
                if (!temporary || ++attempts >= 3) break;
            }
        } else {
            ReportState(config.gui, "waiting_device", config.serial.empty() ?
                        "Waiting for an authorized Android device" : "Waiting for the selected Android device");
        }
        if (!config.reconnect) break;
        for (int i = 0; i < 10 && g_running; ++i) std::this_thread::sleep_for(100ms);
    }

    if (config.disconnectVirtualDisplay) virtualDisplay.Disconnect();
    winrt::uninit_apartment();
    WSACleanup();
    ReportState(config.gui, "stopped", "ReDisplay Host stopped");
    return failureCode.empty() || !g_running ? 0 : 2;
}
