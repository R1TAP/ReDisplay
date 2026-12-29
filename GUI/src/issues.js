(() => {
    'use strict';
    // [user-facing Chinese, English, suggested destination]. Keep raw errors in details.
    const issues = {
        ENC_VERSION: ['NVIDIA 驱动版本过低，请更新至 610.00 或更高版本后重试。','Update your NVIDIA driver to 610.00 or later and try again.','nvidia'],
        ENC_API: ['编码接口版本不匹配，请检查 NVIDIA 驱动。','The encoding API version is incompatible. Check the NVIDIA driver.','codec'],
        ENC_DLL: ['无法加载 NVENC 组件，请检查 NVIDIA 驱动是否安装完整。','NVENC is unavailable. Check your NVIDIA driver installation.','nvidia'],
        ENC_DEVICE: ['当前版本需要支持 NVENC 的 NVIDIA 显卡，请检查独显是否启用。','An NVENC-capable NVIDIA GPU is required. Check that it is enabled.','codec'],
        GPU: ['未能启用 NVIDIA 显卡。当前版本需要支持 NVENC 的 NVIDIA 显卡。','Could not initialize an NVIDIA GPU. This version requires NVIDIA NVENC.','codec'],
        ENC_BUSY: ['编码资源不足，请关闭其他录屏或串流软件后重试。','Encoder resources are busy. Close other capture or streaming apps and retry.'],
        ENC_PARAM: ['编码器不支持当前参数，请尝试降低分辨率或帧率。','Unsupported encoder settings. Try a lower resolution or frame rate.','picture'],
        ENC_INIT: ['硬件编码器启动失败，请检查编码设置。如仍失败，请复制诊断信息。','The hardware encoder failed to start. Check encoding settings or copy diagnostics.','codec'],
        ENC_STOP: ['编码器停止输出画面，请检查显卡状态后重试。','The encoder stopped producing frames. Check GPU status and retry.','codec'],
        ADB_CHECK: ['无法读取设备信息，请检查 ADB 和 USB 授权。','Could not read device information. Check ADB and USB authorization.','adb'],
        ADB_DOWNLOAD: ['未能更新 ADB，请检查网络或手动选择新版 Platform-Tools。','ADB update failed. Check your connection or select an updated Platform-Tools folder.','adb'],
        ADB_MISSING: ['未找到 ADB，请下载或选择完整的 Platform-Tools。','ADB is missing. Download or select the complete Platform-Tools folder.','adb'],
        ADB_AUTH: ['请解锁 Android 设备并允许 USB 调试。','Unlock your Android device and allow USB debugging.','refresh'],
        ADB_OFFLINE: ['设备已离线，请重新插拔 USB 数据线。','Device offline. Reconnect the USB cable.','refresh'],
        ADB_OPTIONS: ['当前 ADB 不支持所需命令，请更新 ADB 后重试。','This ADB version lacks a required command. Update ADB and retry.','adb'],
        ADB_PORT: ['ADB 未返回可用端口，请更新 ADB 后重试。','ADB did not return a usable port. Update ADB and retry.','adb'],
        ADB_BIND: ['无法绑定本地端口，请检查端口占用或使用自动分配。','Cannot bind the local port. Check for conflicts or use automatic allocation.','adb'],
        ADB_SERVER: ['ADB 服务启动失败，请检查其他手机管理工具是否占用了 ADB 服务端口。','ADB failed to start. Check for conflicting device management tools.','adb'],
        ADB_FORWARD: ['无法建立 USB 串流通道，请检查 ADB 和设备连接。','Cannot open a USB streaming channel. Check ADB and the USB connection.','adb'],
        ADB_SPEED: ['USB 测速未完成，请检查数据线和设备存储。仍可尝试串流。','USB test failed. Check the cable and device storage. You can still try streaming.','adb'],
        ANDROID_OLD: ['此应用需要 Android 8.0 或更高版本。','This app requires Android 8.0 or later.'],
        APP_SPACE: ['设备存储空间不足，请清理空间后重试。','Free up storage on the Android device and retry.'],
        APP_NEWER: ['设备已安装较新的应用，请使用配套的电脑端版本。','A newer app is installed. Use the matching desktop version.'],
        APP_CONFIRM: ['请在 Android 设备上允许通过 USB 安装应用。','Allow installation via USB on your Android device.'],
        APP_SIGN: ['已安装应用的签名不同，请使用原签名版本。','The installed app has a different signature. Use the matching build.'],
        APP_UPDATE: ['应用版本不匹配，请在连接页更新 Android 应用。','App version mismatch. Update the Android app on the Connection page.','app'],
        APP_START: ['无法启动 Android 应用，请检查应用安装和启动权限。','Could not launch the Android app. Check installation and launch permissions.','app'],
        APP_INSTALL: ['安装未完成，请查看设备上的提示或复制诊断信息。','Installation failed. Check the device prompt or copy diagnostics.'],
        DISPLAY_FIT: ['虚拟屏没有匹配的显示模式，请先适配设备。','No matching virtual display mode. Run Fit device first.','connect'],
        DISPLAY_MODE: ['Windows 无法应用显示模式，请检查扩展设置。','Windows rejected the display mode. Check extended display settings.','display'],
        DISPLAY: ['所选显示器不可用，请检查显示设置后刷新。','Selected display unavailable. Check display settings and refresh.','display'],
        CAPTURE: ['画面采集初始化失败，请检查所选显示器是否处于活动状态。','Capture initialization failed. Check that the selected display is active.','display'],
        CAPTURE_START: ['无法开始采集画面，请重新选择显示器后重试。','Capture failed to start. Select the display again and retry.','display'],
        RECEIVER: ['无法连接平板接收端，请检查应用能否正常打开。','Cannot reach the receiver. Check that the Android app opens normally.','app'],
        LINK: ['未能发送画面配置，请检查 USB 连接。','Could not send stream settings. Check the USB connection.','refresh'],
        DECODER: ['平板未确认解码就绪，请检查连接或尝试降低分辨率和帧率。','Decoder readiness was not confirmed. Check USB or reduce resolution and frame rate.','picture'],
        SESSION: ['无法建立安全会话，请重启 ReDisplay 后重试。','Session setup failed. Restart ReDisplay.'],
        SOCKET: ['Windows 网络组件初始化失败，请重启电脑后重试。','Windows sockets could not start. Restart the PC.'],
        CONFIG: ['启动参数无效，请检查 Host 配置文件。','Invalid startup settings. Check the Host configuration.'],
        UNKNOWN: ['串流未能正常启动，请复制诊断信息以便排查。','Streaming failed. Copy diagnostics for troubleshooting.']
    };
    const patterns = [
        [/unauthorized/i,'ADB_AUTH'], [/device offline/i,'ADB_OFFLINE'],
        [/daemon failed|server version|daemon.*start|could not read ok|cannot connect to daemon/i,'ADB_SERVER'],
        [/unknown (?:command|option)|unrecognized option|invalid option/i,'ADB_OPTIONS'],
        [/INSTALL_FAILED_OLDER_SDK/,'ANDROID_OLD'], [/INSUFFICIENT_STORAGE/,'APP_SPACE'],
        [/VERSION_DOWNGRADE/,'APP_NEWER'], [/USER_RESTRICTED/,'APP_CONFIRM'], [/UPDATE_INCOMPATIBLE/,'APP_SIGN']
    ];
    function match(raw, fallback) { return patterns.find(([re]) => re.test(raw))?.[1] || fallback; }
    function explain(code, language) {
        const record = Object.hasOwn(issues, code) ? issues[code] : issues.UNKNOWN;
        return { message: record[language === 'en' ? 1 : 0], action: record[2] || 'copy' };
    }
    const api = { match, explain };
    if (typeof module === 'object' && module.exports) module.exports = api;
    else window.ReDisplayIssues = api;
})();
