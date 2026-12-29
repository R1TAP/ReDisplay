const { app, BrowserWindow, ipcMain, Tray, Menu, dialog, powerMonitor, shell } = require('electron');
const path = require('path');
const os = require('os');
const { installApk, sleepIfStreaming, findAdb, resolveAdbFolder, validateAdb, installPlatformTools, platformToolsPage } = require('./adb-tools');
const { createDiscovery, usbCandidates } = require('./discovery');
const discover = createDiscovery();
const profiles = require('./profiles');
const { summarizeTrace, parseLayerLatency, summarizePresentation } = require('./telemetry');
const { version, clientVersion = version, clientVersionCode } = require('./package.json');
const { translate } = require('./i18n');
let language = 'zh-CN';
const t = (key, values) => translate(language, key, values);
const { spawn, execFile, exec } = require('child_process');
const readline = require('readline');
const fs = require('fs');
const { randomBytes } = require('crypto');
const { promisify } = require('util');
const execFileAsync = promisify(execFile);
const CLIENT_PACKAGE = 'com.redisplay.client.v120demo';
const MAX_HOST_SAMPLES = 1800;
const MAX_CLIENT_SAMPLES = 900;

let mainWindow = null;
let tray = null;
let hostProcess = null;
let driverChanging = false;
let adbChanging = false;
let selectedAdb = '';
let isQuitting = false;
let quitRequested = false;
let requestId = 0;
let hostShutdown = Promise.resolve();
let currentConfig = {
    profile: 'balanced',
    fps: 180,
    bitrate: 60,
    width: 1920,
    height: 1080,
    orientation: 'landscape',
    autoResolution: true
};
let latestStats = { fps: 0, mbps: 0, encodeMs: 0, dropped: 0, frames: 0 };
let streamStatus = 'idle'; // 'idle', 'connecting', 'streaming'
let activeStreamDeviceName = '';
let activeStreamSerial = '';
let hasShownTrayTip = false;
let lastTrayUpdateTime = 0;
let performanceReport = null;
let lastReport = null;
let activeHostConfig;
let activeUsbDevice;
let activeHostReconnect = false;
const pendingSettings = new Map();
const usbDevices = new Map();
const usbMeasurements = new Map();
const usbTests = new Map();
let usbPoll;
let watchedAdb = '';
let failedDiscovery = '';
let nextUsbPoll = 0;
let autoConnectSerial = '';
let autoConnectEnabled = false;
let automaticBenchmark = false;
const startupName = 'ReDisplay';
const startupArg = '--login-startup';

function setLiveSetting(name, value) {
    const child = hostProcess;
    const session = performanceReport?.stream?.session;
    if (!child || streamStatus !== 'streaming' || !session || pendingSettings.has(name)) return false;
    return new Promise(resolve => {
        const finish = success => {
            if (pendingSettings.get(name)?.finish !== finish) return;
            clearTimeout(timer);
            pendingSettings.delete(name);
            resolve(success);
        };
        const timer = setTimeout(() => finish(false), 4000);
        pendingSettings.set(name, { session, value, finish });
        child.stdin.write(name + ' ' + session + ' ' + Number(value) + '\n', error => { if (error) finish(false); });
    });
}

function finishPendingSettings() {
    for (const request of pendingSettings.values()) request.finish(false);
}
let suspendedStream, sleeping = false, resumeBlocked = '';
const issues = require('./src/issues');
const diagnostic = require('./diagnostics');
const details = [];
const knownSerials = new Set();
let lastStage = '', lastForward, lastAttempt;
function record(stage, raw = '') {
    const message = diagnostic.clean(raw, knownSerials);
    const line = new Date().toISOString() + '  ' + stage + '  ' + message;
    details.push(line);
    if (details.length > 300) details.shift();
    sendToWindow('stream-event', { type: 'detail', line });
}
function failure(raw, fallback) {
    const issue = issues.match(raw, fallback);
    record(issue, raw);
    return { success: false, issue, error: issues.explain(issue, language).message };
}
async function exportDiagnostics(mode, selected, log) {
    if (!['copy','file'].includes(mode) || !Array.isArray(log)) throw new Error('Invalid diagnostic request');
    const serial = activeStreamSerial || selected || lastAttempt?.serial || currentConfig.serial;
    if (serial) knownSerials.add(serial);
    let filePath;
    if (mode === 'file') {
        const choice = await dialog.showSaveDialog(mainWindow, {
            defaultPath: 'ReDisplay-' + version + '-diagnostics-' + Date.now() + '.json',
            filters: [{ name: 'JSON', extensions: ['json'] }]
        });
        if (choice.canceled) return { canceled: true };
        filePath = choice.filePath;
    }
    const text = await diagnostic.collect({ serial, adb: getAdbPath(), host: getHostExePath(),
        app: { version, clientVersion, clientVersionCode, electron: process.versions.electron },
        selected: selectedAdb, managed: managedAdbDirectory, config: hostProcess ? activeHostConfig : lastAttempt || currentConfig,
        specs: detectDeviceSpecs, check: checkClientInstalled, runAdb, stage: lastStage,
        session: hostProcess && !performanceReport?.endedAt ? performanceReport?.stream : null,
        client: hostProcess && !performanceReport?.endedAt ? performanceReport?.android : null,
        usb: usbMeasurements.get(serial), detail: details, log, serials: knownSerials });
    if (mode === 'copy') require('electron').clipboard.writeText(text);
    else await fs.promises.writeFile(filePath, text + '\n', 'utf8');
    return { success: true };
}

// Dynamic Path Resolution
function getHostExePath() {
    const candidates = [
        path.join(__dirname, '..', 'bin', 'ReDisplayHost.exe'),
        path.join(__dirname, 'resources', 'bin', 'ReDisplayHost.exe'),
        path.join(__dirname, '..', 'scratch', 'release-v131', 'bin', 'ReDisplayHost.exe'),
        path.join(__dirname, 'bin', 'ReDisplayHost.exe'),
        path.join(__dirname, 'ReDisplayHost.exe')
    ];
    for (const p of candidates) {
        if (fs.existsSync(p)) return p;
    }
    return candidates[0];
}

function getAdbPath() {
    const packaged = path.basename(path.dirname(__dirname)) === 'resources';
    return findAdb({
        appDirectory: packaged ? path.dirname(app.getPath('exe')) : path.dirname(__dirname),
        resourcesDirectory: packaged ? process.resourcesPath : path.join(__dirname, 'resources'),
        managedDirectory: managedAdbDirectory,
        selectedPath: selectedAdb
    });
}

async function changeAdb(useDownload) {
    if (adbChanging || driverChanging || streamStatus !== 'idle' || hostProcess) {
        return { error: t('请先停止串流或等待当前设置完成。') };
    }
    adbChanging = true;
    try {
        let exe;
        if (useDownload) {
            exe = await installPlatformTools(managedAdbDirectory);
        } else {
            const { canceled, filePaths } = await dialog.showOpenDialog(mainWindow, {
                title: t('选择 Platform-Tools 文件夹'),
                properties: ['openDirectory'],
                defaultPath: getAdbPath() ? path.dirname(getAdbPath()) : app.getPath('downloads')
            });
            if (canceled) return { canceled: true };
            exe = resolveAdbFolder(filePaths[0]);
            if (!await validateAdb(exe)) return { error: t('请选择包含 adb.exe 和配套 DLL 的完整 Platform-Tools 文件夹。') };
        }
        const staged = adbSelectionFile + '.tmp';
        await fs.promises.writeFile(staged, JSON.stringify({ path: exe }), 'utf8');
        await fs.promises.rename(staged, adbSelectionFile);
        lastForward = null;
        watchedAdb = '';
        selectedAdb = exe;
        return { path: exe };
    } catch (error) {
        const raw = error.stderr?.trim() || error.message;
        return failure(raw, useDownload ? 'ADB_DOWNLOAD' : 'ADB_CHECK');
    } finally {
        adbChanging = false;
    }
}

function getApkPath() {
    const candidates = [
        path.join(__dirname, '..', 'scratch', 'release-v131', 'Client', 'ReDisplay.apk'),
        ...(path.basename(path.dirname(__dirname)) === 'resources' ? [path.join(__dirname, '..', 'Client', 'ReDisplay.apk')] : []),
        path.join(__dirname, 'resources', 'Client', 'ReDisplay.apk'),
        path.join(__dirname, 'Client', 'ReDisplay.apk')
    ];
    for (const p of candidates) {
        if (fs.existsSync(p)) return p;
    }
    return '';
}

function getDriverScriptPath(action) {
    const scriptName = action === 'uninstall' ? 'uninstall_driver.bat' : 'install_driver.ps1';
    const candidates = [
        path.join(__dirname, '..', 'Driver', scriptName),
        path.join(__dirname, 'resources', 'Driver', scriptName),
        path.join(__dirname, '..', '..', 'Driver', scriptName),
        path.join(__dirname, 'Driver', scriptName)
    ];
    for (const p of candidates) {
        if (fs.existsSync(p)) return p;
    }
    return '';
}

function createWindow(hidden) {
    const appIcon = fs.existsSync(path.join(__dirname, 'assets', 'icon.ico'))
        ? path.join(__dirname, 'assets', 'icon.ico')
        : path.join(__dirname, 'assets', 'icon.png');

    mainWindow = new BrowserWindow({
        title: 'ReDisplay ' + version,
        width: 880,
        height: 630,
        minWidth: 660,
        minHeight: 480,
        frame: false,
        show: !hidden,
        backgroundColor: '#141218',
        icon: appIcon,
        webPreferences: {
            preload: path.join(__dirname, 'preload.js'),
            nodeIntegration: false,
            contextIsolation: true
        }
    });

    mainWindow.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
    mainWindow.webContents.on('will-navigate', event => event.preventDefault());
    mainWindow.loadFile(path.join(__dirname, 'src', 'index.html'));

    mainWindow.webContents.on('console-message', (event, level, message, line, sourceId) => {
        console.log(`[Renderer] ${message}`);
    });

    // Fix: Safely handle minimize to tray on close without calling non-existent Tray.isSupported()
    mainWindow.on('close', (event) => {
        if (!isQuitting) {
            event.preventDefault();
            mainWindow.hide();
            if (!hasShownTrayTip && tray) {
                hasShownTrayTip = true;
                try {
                    tray.displayBalloon({
                        title: t('ReDisplay 已隐藏至托盘'),
                        content: t('双击托盘图标重新打开。')
                    });
                } catch (e) {}
            }
        }
    });
}

function sendTrayConfigChange(patch) {
    if (!mainWindow || mainWindow.isDestroyed()) return;
    if (streamStatus !== 'idle') {
        if (mainWindow.isMinimized()) mainWindow.restore();
        mainWindow.show();
        mainWindow.focus();
    }
    sendToWindow('tray-action', { action: 'change-config', config: patch });
}

function updateTrayMenu() {
    if (!tray) return;

    const streaming = streamStatus === 'streaming';
    const active = streamStatus !== 'idle';
    const status = t(streaming ? '串流中' : active ? '正在连接' : '待机就绪');
    const headline = streaming && Number.isFinite(latestStats.fps)
        ? status + ' · ' + t('发送 {fps} FPS', { fps: latestStats.fps.toFixed(1) }) + ' · ' + latestStats.mbps.toFixed(1) + ' Mbps'
        : status;
    tray.setToolTip('ReDisplay · ' + headline);

    const resolutions = [[currentConfig.width, currentConfig.height],
        ...(currentConfig.resolutions || [])];
    const uniqueResolutions = new Map(resolutions.map(size => [size.join('x'), size]));
    const template = [{ label: headline, enabled: false }];
    if (streaming) {
        const width = currentConfig.actualWidth || currentConfig.width;
        const height = currentConfig.actualHeight || currentConfig.height;
        template.push({
            label: width + ' × ' + height,
            enabled: false
        });
        const device = activeStreamDeviceName || activeStreamSerial;
        if (device) template.push({ label: device, enabled: false });
    }

    template.push(
        { type: 'separator' },
        {
            label: t(active ? '停止副屏服务' : '启动副屏服务'),
            click: () => {
                if (active) stopHostProcess();
                else if (mainWindow && !mainWindow.isDestroyed()) sendToWindow('tray-action', { action: 'start' });
                else startHostProcess(currentConfig);
            }
        },
        {
            label: t('串流预设'),
            submenu: Object.entries(profiles).map(([profile, { name }]) => ({
                label: t(name),
                type: 'radio',
                checked: currentConfig.profile === profile,
                click: () => sendTrayConfigChange({ profile })
            }))
        },
        {
            label: t('副屏分辨率'),
            submenu: [...uniqueResolutions.values()].map(([width, height]) => ({
                label: width + ' × ' + height + ' · ' + t(height > width ? '竖屏' : '横屏'),
                type: 'radio',
                checked: currentConfig.width === width && currentConfig.height === height,
                click: () => sendTrayConfigChange({ width, height, autoResolution: false, orientation: height > width ? 'portrait' : 'landscape' })
            }))
        },
        { type: 'separator' },
        {
            label: t(mainWindow?.isVisible() ? '隐藏主控制台' : '显示主控制台'),
            click: () => {
                if (!mainWindow) return;
                if (mainWindow.isVisible()) mainWindow.hide();
                else {
                    mainWindow.show();
                    mainWindow.focus();
                }
                updateTrayMenu();
            }
        },
        { label: t('打开 Windows 显示设置'), click: () => exec('start ms-settings:display') },
        { type: 'separator' },
        { label: t('退出 ReDisplay'), click: () => app.quit() }
    );
    tray.setContextMenu(Menu.buildFromTemplate(template));
}

function createTray() {
    const iconPath = fs.existsSync(path.join(__dirname, 'assets', 'tray.ico'))
        ? path.join(__dirname, 'assets', 'tray.ico')
        : path.join(__dirname, 'assets', 'tray.png');
    tray = new Tray(iconPath);
    updateTrayMenu();

    tray.on('double-click', () => {
        if (mainWindow) {
            mainWindow.show();
            mainWindow.focus();
            updateTrayMenu();
        }
    });
    tray.on('click', () => {
        if (mainWindow) {
            mainWindow.show();
            mainWindow.focus();
            updateTrayMenu();
        }
    });

    return updateTrayMenu;
}

function sendToWindow(channel, data) {
    if (mainWindow && !mainWindow.isDestroyed()) mainWindow.webContents.send(channel, data);
}

async function runAdb(serial, args, timeout = 10000) {
    const adb = getAdbPath();
    if (!adb) throw new Error(t('未找到 ADB'));
    return execFileAsync(adb, [...(serial ? ['-s', serial] : []), ...args], { timeout, windowsHide: true });
}

function readAdbTransportSnapshot(adb) {
    return new Promise(resolve => {
        // The first track-devices record is a full snapshot prefixed by a four-digit hex byte count.
        const child = spawn(adb, ['track-devices', '--proto-text'], { windowsHide: true, stdio: ['ignore', 'pipe', 'ignore'] });
        let buffer = Buffer.alloc(0);
        const timer = setTimeout(() => finish(null), 1500);
        function finish(result) {
            clearTimeout(timer);
            if (child.exitCode === null && !child.killed) child.kill();
            resolve(result);
        }
        child.once('error', () => finish(null));
        child.once('close', () => finish(null));
        child.stdout.on('data', chunk => {
            buffer = Buffer.concat([buffer, chunk]);
            if (buffer.length < 4) return;
            const prefix = buffer.toString('ascii', 0, 4);
            if (!/^[0-9a-f]{4}$/i.test(prefix)) return finish(null);
            const size = parseInt(prefix, 16);
            if (buffer.length < 4 + size) return;
            const snapshot = buffer.toString('utf8', 4, 4 + size);
            const transports = new Set();
            for (const [, device] of snapshot.matchAll(/device\s*\{([^}]+)\}/g)) {
                const id = device.match(/^\s*transport_id:\s*(\d+)\s*$/m)?.[1];
                if (id && /^\s*connection_type:\s*USB\s*$/m.test(device)) transports.add(id);
            }
            finish(transports);
        });
    });
}

async function readUsbDevices(adb) {
    const snapshot = await discover(adb);
    const devices = usbCandidates(snapshot.devices, watchedAdb === adb ? usbDevices : null);
    const candidates = devices.filter(device => !device.usb);
    if (candidates.length) {
        const attached = new Set((await queryHost('--list-usb-serials', 'serials')).map(serial => serial.toUpperCase()));
        for (const device of candidates) device.usb = attached.has(device.serial.toUpperCase());
    }
    const unclassified = candidates.filter(device => !device.usb);
    if (unclassified.length) {
        let singleUsb = '';
        if (unclassified.length === 1 && devices.every(device => !device.usb)) {
            try {
                const result = await execFileAsync(adb, ['-d', 'get-serialno'], { windowsHide: true, timeout: 2000 });
                singleUsb = result.stdout.trim();
            } catch {
                // Fall through to the structured listing for ambiguous transports.
            }
        }
        if (singleUsb) {
            unclassified[0].usb = unclassified[0].serial === singleUsb;
        } else {
            const transports = await readAdbTransportSnapshot(adb);
            for (const device of unclassified) device.usb = transports?.has(device.transport) === true;
        }
    }
    return devices.filter(device => device.usb);
}

function pollUsbDevices() {
    if (adbChanging || quitRequested) return;
    return usbPoll ??= updateUsbDevices().finally(() => { usbPoll = undefined; });
}

async function updateUsbDevices() {
    const adb = getAdbPath();
    try {
        if (adb && adb === failedDiscovery && performance.now() < nextUsbPoll) return;
        const devices = adb ? await readUsbDevices(adb) : [];
        if (quitRequested || adbChanging || adb !== getAdbPath()) return;
        const seen = new Map(devices.map(device => [device.serial, device.transport]));
        const adbChanged = watchedAdb !== adb;
        let changed = adbChanged || Boolean(failedDiscovery);
        failedDiscovery = '';
        for (const [serial, device] of usbDevices) {
            if (!adbChanged && seen.has(serial) && seen.get(serial) === device.transport) continue;
            if (lastForward?.serial === serial) lastForward = null;
            usbDevices.delete(serial);
            publishUsbMeasurement(serial, null);
            changed = true;
        }
        for (const device of devices) {
            if (!usbDevices.has(device.serial)) {
                usbDevices.set(device.serial, device);
                changed = true;
            }
        }
        if (changed) sendToWindow('usb-devices-changed');
        watchedAdb = adb;
    } catch {
        // Preserve attachment state, but refresh the UI on recovery even when
        // the same serial and transport return. Explicit refresh bypasses backoff.
        if (!quitRequested && adb && adb === getAdbPath()) {
            failedDiscovery = adb;
            nextUsbPoll = performance.now() + 5000;
        }
        return;
    }
    runUsbAutomation();
}

function runUsbAutomation() {
    if (sleeping || quitRequested || adbChanging || driverChanging) return;
    const target = autoConnectEnabled ? usbDevices.get(autoConnectSerial) : undefined;
    if (target && activeStreamSerial === target.serial && activeUsbDevice === target) target.attempted = true;
    const replacing = hostProcess && activeHostReconnect && target?.serial === activeStreamSerial &&
        activeUsbDevice && activeUsbDevice !== target;
    const canStart = target && target.serial !== resumeBlocked && !target.attempted && ((!hostProcess && streamStatus === 'idle') || replacing);
    const pending = [...usbDevices.values()].filter(item => !item.measured);
    const device = (canStart && !target.measured && target) || pending.find(item => item.selected) ||
        pending[0];
    if (canStart && target.measured && !usbTests.has(target.serial)) {
        target.attempted = true;
        const config = {
            ...currentConfig, serial: target.serial, input: inputFor(target.serial), display: null, displayName: '', autoResolution: true
        };
        sendToWindow('stream-event', { type: 'auto-start', serial: target.serial, config });
        void startHostProcess(config, false, target).then(result => {
            if (!result.success && !result.cancelled) {
                sendToWindow('stream-status', { status: 'error', message: result.error, issue: result.issue });
            }
        });
    }
    if (!device || automaticBenchmark) return;
    automaticBenchmark = true;
    device.measured = true;
    void measureUsb(device.serial).finally(() => { automaticBenchmark = false; });
}

function publishUsbMeasurement(serial, result) {
    if (result) usbMeasurements.set(serial, result);
    else usbMeasurements.delete(serial);
    sendToWindow('usb-measurement', { serial, result });
}

function measureUsb(serial) {
    const device = usbDevices.get(serial);
    const adb = getAdbPath();
    if (!adb || typeof serial !== 'string' || !/^[\w.:%\[\]-]+$/.test(serial)) {
        return Promise.resolve({ success: false, error: t('请连接并授权 Android 设备，然后刷新设备列表。') });
    }
    const existing = usbTests.get(serial);
    if (existing?.device === device && existing?.adb === adb) return existing.promise;
    const previous = usbMeasurements.get(serial);
    const request = { adb, device };
    publishUsbMeasurement(serial, { ...previous, busy: true, error: undefined });
    const target = device?.transport ? ['-t', device.transport] : ['-s', serial];
    request.promise = testUsbSpeed((args, timeout = 10000) =>
        execFileAsync(adb, [...target, ...args], { timeout, windowsHide: true })).then(result => {
        if (usbTests.get(serial) !== request) return result;
        usbTests.delete(serial);
        if (usbDevices.get(serial) === device && getAdbPath() === adb) {
            publishUsbMeasurement(serial, result.success
                ? { speedMbps: result.speedMbps, time: Date.now() }
                : { ...previous, busy: false, error: result.error });
        }
        return result;
    });
    usbTests.set(serial, request);
    return request.promise;
}

function hostOptions() {
    return {
        cwd: path.dirname(getHostExePath()),
        env: { ...process.env, REDISPLAY_ADB: getAdbPath() },
        windowsHide: true,
        timeout: 8000
    };
}

async function queryHost(arg, key) {
    try {
        const { stdout } = await execFileAsync(getHostExePath(), [arg], hostOptions());
        return JSON.parse(stdout.trim())[key] || [];
    } catch {
        return [];
    }
}

async function getDeviceSnapshot(passive = false) {
    const adb = getAdbPath();
    if (!adb) return { devices: [], states: [], error: t('未找到 ADB') };
    try {
        const snapshot = await discover(adb, passive);
        if (adb === getAdbPath()) {
            for (const d of snapshot.devices) knownSerials.add(d.serial);
            return { ...snapshot, devices: snapshot.devices.map(device =>
                ({ ...device, savedInput: inputFor(device.serial) })) };
        }
        return { devices: [], states: [], error: t('正在配置 ADB，请稍后再启动。') };
    } catch (error) {
        if (adb === getAdbPath()) failedDiscovery = adb;
        const problem = failure(error.stderr?.trim() || error.message, 'ADB_CHECK');
        return { devices: [], states: [], issue: problem.issue, error: problem.error };
    }
}

async function checkClientInstalled(serial) {
    try {
        knownSerials.add(serial);
        const { stdout } = await runAdb(serial, ['shell',
            'getprop ro.build.version.sdk; getprop ro.build.version.release; dumpsys package ' + CLIENT_PACKAGE]);
        const [sdk, release] = stdout.trim().split(/\r?\n/);
        const installedVersion = stdout.match(/^\s*versionName=(\S+)/m)?.[1];
        const installedCode = stdout.match(/^\s*versionCode=(\d+)/m)?.[1];
        const previousBuild = installedCode && Number(installedCode) < clientVersionCode;
        return { installed: Boolean(installedVersion), version: installedVersion, sdk: Number(sdk), release, newer: Number(installedCode) > clientVersionCode,
            update: Boolean(installedVersion && (installedVersion !== clientVersion || previousBuild)) };
    } catch (e) {
        return { installed: false, ...failure(e.stderr?.trim() || e.message, 'ADB_CHECK') };
    }
}

async function installClientApk(serial) {
    const apk = getApkPath();
    const state = await checkClientInstalled(serial);
    if (state.sdk > 0 && state.sdk < 26) return failure('', 'ANDROID_OLD');
    if (state.newer) return failure('', 'APP_NEWER');
    if (!apk) return { success: false, error: t('未找到 Android APK。') };
    try {
        await installApk(runAdb, serial, apk);
        return { success: true, message: t('Android 应用安装成功') };
    } catch (e) {
        const detail = e.stderr?.trim() || e.stdout?.trim() || e.message;
        return failure(detail, 'APP_INSTALL');

    }
}

async function readDeviceOrientation(serial) {
    try {
        const { stdout } = await runAdb(serial, ['shell',
            "dumpsys window displays | grep -E 'Display: mDisplayId=|[[:space:]]cur='"], 2500);
        const mainDisplay = stdout.split(/\r?\n(?=\s*Display: mDisplayId=)/)
            .find(block => /^\s*Display: mDisplayId=0\b/.test(block));
        // cur is the logical display size after Android applies sensor rotation and the rotation lock.
        const size = mainDisplay?.match(/\bcur=(\d+)x(\d+)\b/);
        if (size && Number(size[1]) !== Number(size[2])) {
            return Number(size[1]) > Number(size[2]) ? 'landscape' : 'portrait';
        }
    } catch {
        // An unavailable device orientation leaves the landscape default in place.
    }
    return '';
}

async function detectDeviceSpecs(serial) {
    const unknown = { width: 0, height: 0, fps: 0, panelRates: [] };
    try {
        const { stdout } = await runAdb(serial, ['shell',
            "wm size; dumpsys display | grep 'DisplayDeviceInfo'; true"]);
        const size = stdout.match(/Physical size:\s*(\d+)x(\d+)/i);
        const internalDisplay = stdout.split(/\r?\n/).find(line => line.includes('type INTERNAL')) || '';
        const modeRates = [...internalDisplay.matchAll(/\bfps[=:]\s*(\d+(?:\.\d+)?)/g)].map(m => Number(m[1]));
        return { width: Number(size?.[1] || 0), height: Number(size?.[2] || 0),
            fps: Math.round(Math.max(0, ...modeRates)), panelRates: [...new Set(modeRates.map(Math.round))] };
    } catch {
        return unknown;
    }
}

async function testUsbSpeed(run) {
    let dir;
    const suffix = randomBytes(8).toString('hex');
    const remote = '/data/local/tmp/redisplay-' + suffix + '.bin';
    const bytes = 10 * 1024 * 1024;
    try {
        dir = await fs.promises.mkdtemp(path.join(app.getPath('temp'), 'redisplay-'));
        const file = path.join(dir, 'speedtest.bin');
        await fs.promises.writeFile(file, await promisify(randomBytes)(bytes));
        const started = process.hrtime.bigint();
        try {
            await run(['push', '-Z', file, remote], 12000);
        } catch (e) {
            const output = [e.stdout, e.stderr, e.message].join('\n');
            if (e.killed || !/unknown option|unrecognized option|invalid option|usage:.*push/i.test(output)) throw e;
            record('USB_LEGACY', 'push without -Z');
            await run(['push', file, remote], 12000);
        }
        const seconds = Number(process.hrtime.bigint() - started) / 1e9;
        const speedMbps = bytes * 8 / seconds / 1_000_000;
        return { success: true, speedMbps };
    } catch (e) {
        return failure(e.stderr?.trim() || e.message, 'ADB_SPEED');
    } finally {
        if (dir) {
            await Promise.allSettled([
                fs.promises.unlink(path.join(dir, 'speedtest.bin')).finally(() => fs.promises.rmdir(dir)),
                run(['shell', 'rm', '-f', remote], 3000)
            ]);
        }
    }
}

async function getDriverInfo() {
    try {
        const { stdout } = await execFileAsync(getHostExePath(), ['--driver-info'], hostOptions());
        return JSON.parse(stdout);
    } catch {
        return { present: false, started: false, version: '' };
    }
}

async function checkDriverStatus() {
    return (await getDriverInfo()).started;
}

async function manageDriver(action, selectedSerial) {
    if (!['install', 'update', 'uninstall'].includes(action)) return { success: false, error: t('无效的驱动操作') };
    if (driverChanging || adbChanging || streamStatus !== 'idle' || hostProcess) {
        return { success: false, error: t('请先停止串流，再更新虚拟显示驱动。') };
    }
    const script = getDriverScriptPath(action);
    if (!script) return { success: false, error: t('未找到驱动脚本文件') };
    driverChanging = true;
    try {
        let native = null;
        if (action !== 'uninstall') {
            const { devices } = await getDeviceSnapshot();
            const device = selectedSerial ? devices.find(d => d.serial === selectedSerial)
                : devices.find(d => d.is_tablet) || devices[0];
            if (device) {
                const { width, height } = await detectDeviceSpecs(device.serial);
                if ([width, height].every(n => Number.isInteger(n) && n >= 2 && n <= 4096 && n % 2 === 0)) {
                    native = { width, height };
                }
            }
            if (action === 'update' && !native) return { success: false, error: t('未读取到设备的可用原生分辨率。') };
        }

        const command = action === 'uninstall'
            ? '$p = Start-Process -FilePath $env:REDISPLAY_DRIVER_SCRIPT -ArgumentList "--quiet" -Verb RunAs -WindowStyle Hidden -PassThru -Wait; exit $p.ExitCode'
            : '$p = Start-Process -FilePath "powershell.exe" -ArgumentList $env:REDISPLAY_DRIVER_ARGS -Verb RunAs -WindowStyle Hidden -PassThru -Wait; exit $p.ExitCode';
        const args = ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', '"' + script + '"'];
        if (native) args.push('-DeviceWidth', String(native.width), '-DeviceHeight', String(native.height));
        if (action === 'update') args.push('-UpdateOnly');
        await execFileAsync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', '$ErrorActionPreference = "Stop"; ' + command], {
            env: { ...process.env, REDISPLAY_DRIVER_SCRIPT: script, REDISPLAY_DRIVER_ARGS: args.join(' ') }, windowsHide: true
        });
        const active = await checkDriverStatus();
        if (active !== (action !== 'uninstall')) return { success: false, error: t('驱动状态未达到预期，请检查 Windows 设备管理器。') };
        if (native) {
            for (let attempt = 0; attempt < 5; attempt++) {
                const displays = await queryHost('--list-displays', 'displays');
                const modes = displays.filter(display => display.isVirtual).flatMap(display => display.modes || []);
                const hasMode = (width, height) => modes.some(mode => mode.width === width && mode.height === height);
                if (hasMode(native.width, native.height) && hasMode(native.height, native.width)) {
                    return { success: true, native };
                }
                if (attempt < 4) await new Promise(resolve => setTimeout(resolve, 350));
            }
            return { success: false, error: t('已写入设备分辨率，但 Windows 尚未列出对应模式。请检查虚拟屏是否已设为扩展。') };
        }
        return { success: true, native };
    } catch (e) {
        return { success: false, error: t('驱动操作未完成（{error}）', { error: e.code || e.message }) };
    } finally {
        driverChanging = false;
    }
}

function endReport() {
    if (!performanceReport || performanceReport.endedAt) return;
    performanceReport.endedAt = new Date().toISOString();
    if (performanceReport.hostSamples.length) lastReport = performanceReport;
}

function addSample(samples, data, limit) {
    samples.push({ ...data, time: new Date().toISOString() });
    if (samples.length > limit) samples.shift();
}

async function samplePresentation(serial, report) {
    let layer;
    let lastPresent = 0;
    let samples = [];
    let nextSummaryAt = Date.now() + 3000;
    const current = () => performanceReport === report && !report.endedAt;
    while (current()) {
        try {
            if (!layer) {
                const { stdout } = await runAdb(serial, ['shell', 'dumpsys SurfaceFlinger --list'], 2500);
                const entry = stdout.split(/\r?\n/).find(line => line.includes('SurfaceView[') &&
                    line.includes(CLIENT_PACKAGE + '/') && line.includes('(BLAST)'));
                layer = entry?.replace(/^RequestedLayerState\{/, '').split(' parentId=')[0];
            }
            if (layer && current()) {
                const quoted = "'" + layer.replaceAll("'", "'\"'\"'") + "'";
                const { stdout } = await runAdb(serial, ['shell', 'dumpsys SurfaceFlinger --latency ' + quoted], 2500);
                const observed = parseLayerLatency(stdout);
                if (observed.length === 0) layer = null;
                const fresh = observed.filter(point => point[0] > lastPresent);
                if (fresh.length) {
                    lastPresent = Math.max(...fresh.map(point => point[0]));
                    samples.push(...fresh);
                }
            }
        } catch {
            layer = null;
        }
        if (current() && Date.now() >= nextSummaryAt) {
            const result = summarizePresentation(samples);
            if (result.samples > 0) addSample(report.presentation, result, MAX_CLIENT_SAMPLES);
            sendToWindow('stream-event', { type: 'presentation', metrics: result });
            samples = samples.length ? [samples.reduce((last, point) => point[0] > last[0] ? point : last)] : [];
            nextSummaryAt = Date.now() + 3000;
        }
        await new Promise(resolve => setTimeout(resolve, 650));
    }
}

async function sampleGpu(report) {
    const current = () => performanceReport === report && !report.endedAt;
    while (current()) {
        try {
            const { stdout } = await execFileAsync('nvidia-smi.exe', [
                '--query-gpu=index,name,driver_version,utilization.gpu,utilization.encoder,temperature.gpu,memory.used',
                '--format=csv,noheader,nounits'
            ], { timeout: 2500, windowsHide: true });
            if (!current()) return;
            const adapters = stdout.trim().split(/\r?\n/).filter(Boolean).map(line => {
                const [index, name, driver, gpu, encoder, temperature, memory] = line.split(',').map(value => value.trim());
                const number = value => value && Number.isFinite(Number(value)) ? Number(value) : null;
                return { index: number(index), name, driver, gpuPercent: number(gpu), encoderPercent: number(encoder),
                    temperatureC: number(temperature), memoryMiB: number(memory) };
            });
            if (adapters.length) {
                addSample(report.gpuSamples, { adapters }, 450);
                sendToWindow('stream-event', { type: 'gpu_stats', adapters });
            }
        } catch {
            return;
        }
        await new Promise(resolve => setTimeout(resolve, 2000));
    }
}

function collectTrace(report, data) {
    const trace = report.trace;
    if (data.type === 'clock_sync') {
        addSample(trace.clocks, data, 65);
        const summary = summarizeTrace(trace.host.slice(-12), trace.client.slice(-12), trace.clocks.slice(-9));
        sendToWindow('stream-event', { type: 'trace_summary', metrics: summary });
    } else {
        const batches = data.type === 'host_trace' ? trace.host : trace.client;
        batches.push(data.frames);
        if (batches.length > 130) batches.shift();
    }
}

async function exportPerformanceReport() {
    const source = performanceReport?.hostSamples.length ? performanceReport : lastReport;
    if (!source) return { error: t('当前没有可导出的性能数据。') };
    const report = structuredClone(source);
    const now = new Date();
    const { canceled, filePath } = await dialog.showSaveDialog(mainWindow, {
        title: t('导出性能报告'),
        defaultPath: `ReDisplay-${version}-${now.toISOString().replaceAll(':', '-')}.json`,
        filters: [{ name: 'JSON', extensions: ['json'] }]
    });
    if (canceled) return { canceled: true };
    try {
        const { stdout } = await execFileAsync('nvidia-smi.exe', [
            '--query-gpu=name,driver_version', '--format=csv,noheader'
        ], { timeout: 3000, windowsHide: true });
        report.windows.nvidiaAdapters = stdout.trim().split(/\r?\n/).filter(Boolean);
    } catch {
        report.windows.nvidiaAdapters = [];
    }
    report.windows.virtualDriver = await getDriverInfo();
    const last = report.hostSamples.at(-1);
    const seconds = report.hostSamples.reduce((total, sample) => total + sample.windowMs, 0) / 1000;
    if (report.trace) {
        report.trace.summary = summarizeTrace(report.trace.host, report.trace.client, report.trace.clocks);
    }
    report.summary = {
        durationSeconds: (Date.parse(report.endedAt ?? now.toISOString()) - Date.parse(report.startedAt)) / 1000,
        sampledSeconds: seconds,
        sentFrames: last.frames,
        sentBytes: last.bytes,
        meanSampledMbps: seconds > 0 ? report.hostSamples.reduce((total, sample) =>
            total + sample.mbps * sample.windowMs / 1000, 0) / seconds : null,
        peakSampledMbps: Math.max(...report.hostSamples.map(sample => sample.mbps)),
        senderDrops: last.dropped,
        wgcSuperseded: last.wgcSuperseded
    };
    try {
        await fs.promises.writeFile(filePath, JSON.stringify(report, null, 2) + '\n', 'utf8');
        return { success: true };
    } catch (error) {
        return { error: error.message };
    }
}

function releaseHost() {
    const child = hostProcess;
    if (!child) return hostShutdown;
    finishPendingSettings();
    endReport();
    hostProcess = null;
    hostShutdown = new Promise(resolve => {
        const timer = setTimeout(() => child.kill(), 12000);
        child.once('close', () => {
            clearTimeout(timer);
            resolve();
        });
        child.stdin.end();
    });
    return hostShutdown;
}

async function startHostProcess(config, resume = false, automaticDevice) {
    if (adbChanging) return { success: false, error: t('正在配置 ADB，请稍后再启动。') };
    if (driverChanging) return { success: false, error: t('正在更新虚拟显示驱动，请稍后再启动。') };
    if (sleeping) return { success: false, cancelled: true };
    if (!automaticDevice) resumeBlocked = '';
    lastAttempt = config;
    const id = ++requestId;
    streamStatus = 'connecting';
    updateTrayMenu();
    await releaseHost();
    if (id !== requestId || quitRequested) return { success: false, cancelled: true };

    if (!automaticDevice) currentConfig = { ...currentConfig, ...config };
    const exe = getHostExePath();
    const failed = (error, issue) => {
        if (id !== requestId) return { success: false, cancelled: true };
        streamStatus = 'idle';
        updateTrayMenu();
        lastStage = issue || 'START';
        record(lastStage, error);
        return { success: false, error, issue };
    };
    if (!fs.existsSync(exe)) return failed(t('未找到 Host，请构建 Host 或运行完整发行包。'));
    if (!getAdbPath()) return failed(t('未找到 ADB，请在连接页设置。'));

    // Explicit selection and resume must also join any pending daemon startup.
    let detected = await getDeviceSnapshot();
    // USB enumeration can lag behind the Windows resume notification.
    const resumeDeadline = Date.now() + 8000;
    for (let attempt = 0; resume && attempt < 10 && Date.now() < resumeDeadline && config.serial &&
            !detected.devices.some(device => device.serial === config.serial); attempt++) {
        if (id !== requestId || quitRequested) return { success: false, cancelled: true };
        await new Promise(resolve => setTimeout(resolve, 750));
        if (id !== requestId || quitRequested) return { success: false, cancelled: true };
        detected = await getDeviceSnapshot();
    }
    const { devices } = detected;
    if (id !== requestId || quitRequested) return { success: false, cancelled: true };
    if (detected.error) {
        return failed(detected.error, detected.issue);
    }
    const serial = config.serial || (devices.find(d => d.is_tablet) || devices[0])?.serial;
    if (!serial) {
        if (detected.states.includes('unauthorized')) return failed(t('请在 Android 上允许 USB 调试。'), 'ADB_AUTH');
        if (detected.states.includes('offline')) return failed(t('ADB 设备离线，请重新连接 USB。'), 'ADB_OFFLINE');
        return failed(t('请连接并授权 Android 设备，然后刷新设备列表。'));
    }

    if (!resume) {
        const check = await checkClientInstalled(serial);
        if (id !== requestId || quitRequested) return { success: false, cancelled: true };
        if (check.error) return failed(check.error, check.issue);
        const issue = check.sdk > 0 && check.sdk < 26 ? 'ANDROID_OLD' : check.newer ? 'APP_NEWER' : check.update ? 'APP_UPDATE' : '';
        if (issue) return failed(issues.explain(issue, language).message, issue);
        if (automaticDevice && !check.installed) {
            return failed(t('自动连接需要提前安装 Android 应用。'));
        }
        if (!check.installed) {
            sendToWindow('stream-event', { type: 'state', status: 'connecting', phase: 'installing', message: t('正在安装 Android 应用') });
            const installed = await installClientApk(serial);
            if (id !== requestId || quitRequested) return { success: false, cancelled: true };
            if (!installed.success) return failed(installed.error, installed.issue);
            sendToWindow('client-installed', serial);
        }
    }

    if (automaticDevice) {
        const [orientation, specs] = await Promise.all([readDeviceOrientation(serial), detectDeviceSpecs(serial)]);
        if (id !== requestId || quitRequested) return { success: false, cancelled: true };
        const confirmedOrientation = orientation || await readDeviceOrientation(serial);
        if (id !== requestId || quitRequested) return { success: false, cancelled: true };
        if (!confirmedOrientation) return failed(t('无法读取 Android 屏幕方向，请解锁设备后重试。'));
        config = { ...config, width: specs.width || config.width, height: specs.height || config.height,
            fps: specs.fps, orientation: confirmedOrientation };
    }
    if (config.autoResolution === true && Number.isInteger(config.width) && Number.isInteger(config.height)) {
        const orientation = automaticDevice ? config.orientation : (await readDeviceOrientation(serial) || 'landscape');
        if (id !== requestId || quitRequested) return { success: false, cancelled: true };
        const wide = Math.max(config.width, config.height);
        const narrow = Math.min(config.width, config.height);
        config = { ...config, orientation,
            width: orientation === 'portrait' ? narrow : wide,
            height: orientation === 'portrait' ? wide : narrow };
    }

    if (automaticDevice && (!autoConnectEnabled || autoConnectSerial !== serial || usbDevices.get(serial) !== automaticDevice)) {
        streamStatus = 'idle';
        updateTrayMenu();
        sendToWindow('stream-status', { status: 'stopped' });
        return { success: false, cancelled: true };
    }
    const args = ['--gui', '--serial', serial, '--display', String(config.display ?? -1)];
    if (config.displayName) args.push('--display-name', config.displayName);
    for (const [key, flag] of Object.entries({ fps: 'fps', bitrate: 'bitrate', width: 'width', height: 'height',
        port: 'port', profile: 'profile' })) {
        if (config[key] !== undefined && config[key] !== null) args.push('--' + flag, String(config[key]));
    }
    const attached = usbDevices.get(serial);
    const managedReconnect = autoConnectEnabled && autoConnectSerial === serial ? attached : undefined;
    const hostReconnect = !managedReconnect && config.autoReconnect !== false;
    if ([15, 30, 60, 180, 300, 600].includes(config.saverSeconds)) {
        args.push('--saver-seconds', String(config.saverSeconds));
    }
    if (!hostReconnect) args.push('--no-reconnect');
    if (automaticDevice) args.push('--match-virtual-mode');
    if (config.trace === true) args.push('--trace');
    if (config.disconnectVirtualDisplay === true) args.push('--disconnect-virtual-display');
    // Recheck after async discovery in case the selected device changed.
    if (!resume) config = { ...config, input: inputFor(serial) };
    if (config.input === true) args.push('--input');
    activeStreamSerial = serial;
    activeUsbDevice = attached;
    activeHostReconnect = hostReconnect;
    if (managedReconnect) managedReconnect.attempted = true;
    activeStreamDeviceName = '';
    lastAttempt = activeHostConfig = { ...config, serial };
    latestStats = {};
    const options = hostOptions();
    const child = spawn(exe, args, { cwd: options.cwd, env: options.env, windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
    hostProcess = child;
    knownSerials.add(serial);
    let automaticFailure = '', issue = '';
    let disconnected = false;
    let established = false;
    if (automaticDevice) sendToWindow('stream-event', { type: 'auto-mode', config });
    child.stdin.on('error', () => {});
    const rl = readline.createInterface({ input: child.stdout, terminal: false });
    rl.on('line', line => {
        if (hostProcess !== child) return;
        let data;
        try {
            data = JSON.parse(line);
            if (data.type === 'client_info' || data.type === 'client_stats') {
                data = { type: data.type, metrics: JSON.parse(data.payload) };
                if (!data.metrics || typeof data.metrics !== 'object') return;
            }
        } catch { return; }
        if (data.type === 'bitrate_result' || data.type === 'input_result') {
            if (performanceReport?.stream?.session !== data.session || performanceReport.endedAt) return;
            const name = data.type === 'bitrate_result' ? 'bitrate' : 'input';
            if (data.success) {
                activeHostConfig[name] = currentConfig[name] = data[name];
                if (name === 'bitrate')
                    addSample(performanceReport.bitrateChanges, { at: new Date().toISOString(), mbps: data.bitrate }, 900);
            }
            const request = pendingSettings.get(name);
            if (request?.session === data.session && request.value === data[name]) {
                if (name === 'input' && data.success === true) rememberInput(serial, data.input);
                request.finish(data.success === true);
            }
        } else if (data.type === 'state') {
            if (data.status !== 'stopped') {
                lastStage = data.code || data.status;
                record(lastStage, data.message);
            }
            if (data.status === 'connecting') {
                automaticFailure = issue = '';
                lastForward = { serial, state: 'pending' };
            }
            if (data.status === 'launching_app') lastForward = { serial, state: 'ok' };
            if (data.status === 'error') {
                issue = data.code || 'UNKNOWN';
                automaticFailure = issues.explain(issue, language).message;
                if (issue.startsWith('ADB_')) lastForward = { serial, state: 'failed' };
            }
            if (data.status === 'streaming' || data.status === 'waiting_device') automaticFailure = issue = '';
            if (data.status === 'disconnected') disconnected = true;
            if (data.status === 'streaming') {
                established = true;
                streamStatus = 'streaming';
                data.trace = config.trace === true;
                activeHostConfig.input = currentConfig.input = data.input;
                latestStats = {};
                performanceReport = {
                    schemaVersion: 3, bitrateChanges: [], version, transport: 'ADB forward / localabstract',
                    windows: { release: os.release(), version: os.version(), arch: os.arch() },
                    startedAt: new Date().toISOString(), endedAt: null,
                    stream: data, android: null, hostSamples: [], androidSamples: [],
                    presentation: [], gpuSamples: [], trace: config.trace === true ? { host: [], client: [], clocks: [] } : null
                };
                if (performanceReport.trace) {
                    void samplePresentation(serial, performanceReport);
                    void sampleGpu(performanceReport);
                }
                currentConfig = { ...currentConfig, actualWidth: data.width, actualHeight: data.height };
            } else if (data.status !== 'mode_warning') {
                if (data.status === 'disconnected' || data.status === 'stopped') {
                    finishPendingSettings();
                    endReport();
                    latestStats = {};
                }
                streamStatus = 'connecting';
            }
            updateTrayMenu();
        } else if (data.type === 'device_selected') {
            activeStreamDeviceName = data.model || '';
            activeStreamSerial = data.serial || serial;
            updateTrayMenu();
        } else if (data.type === 'stats') {
            latestStats = data;
            if (performanceReport && !performanceReport.endedAt) {
                const first = performanceReport.hostSamples.length === 0;
                addSample(performanceReport.hostSamples, data, MAX_HOST_SAMPLES);
                if (first) sendToWindow('report-available');
            }
            if (Date.now() - lastTrayUpdateTime > 1500) {
                lastTrayUpdateTime = Date.now();
                updateTrayMenu();
            }
        } else if (['host_trace', 'client_trace', 'clock_sync'].includes(data.type)) {
            if (performanceReport?.trace && !performanceReport.endedAt) collectTrace(performanceReport, data);
            return;
        } else if (performanceReport && !performanceReport.endedAt) {
            if (data.type === 'client_info') performanceReport.android = data.metrics;
            if (data.type === 'client_stats') addSample(performanceReport.androidSamples, data.metrics, MAX_CLIENT_SAMPLES);
        }
        sendToWindow('stream-event', data);
    });
    readline.createInterface({ input: child.stderr }).on('line', line => record('Host', line));
    child.once('error', error => {
        if (hostProcess !== child) return;
        failed(error.message);
        sendToWindow('stream-status', { status: 'error', message: error.message });
    });
    child.once('close', code => {
        if (hostProcess !== child) return;
        finishPendingSettings();
        endReport();
        hostProcess = null;
        if (managedReconnect && !issue && established && disconnected && config.autoReconnect !== false) {
            managedReconnect.attempted = false;
        }
        activeStreamSerial = '';
        activeStreamDeviceName = '';
        streamStatus = 'idle';
        latestStats = {};
        updateTrayMenu();
        if (code && !issue) {
            record('HOST_EXIT', String(code));
            issue = 'UNKNOWN';
        }
        sendToWindow('stream-status', { status: code || automaticFailure ? 'error' : 'stopped', code, issue,
            message: automaticFailure || (code ? t('Host 退出，代码 {code}', { code }) : undefined) });
    });
    return { success: true };
}

async function stopHostProcess() {
    const id = ++requestId;
    const serial = activeStreamSerial;
    activeStreamSerial = '';
    activeStreamDeviceName = '';
    const stopped = releaseHost();
    hostShutdown = stopped.then(async () => {
        if (serial) {
            try { await runAdb(serial, ['shell', 'am', 'force-stop', CLIENT_PACKAGE], 3000); } catch {}
        }
    });
    await hostShutdown;
    if (id === requestId) {
        streamStatus = 'idle';
        latestStats = {};
        updateTrayMenu();
        sendToWindow('stream-status', { status: 'stopped' });
    }
    return { success: true };
}

// Keep release preferences under a stable application profile.
app.setName('ReDisplay 1.3');
app.setAppUserModelId(startupName);
const profileDirectory = path.join(app.getPath('appData'), 'ReDisplay-v1.2.0-demo');
fs.mkdirSync(profileDirectory, { recursive: true });
app.setPath('userData', profileDirectory);
const managedAdbDirectory = path.join(profileDirectory, 'adb', 'platform-tools');
const adbSelectionFile = path.join(profileDirectory, 'adb-selection.json');
const automationFile = path.join(profileDirectory, 'usb-automation.json');
// The login/USB watcher can start a stream before the renderer has loaded.
// Only devices explicitly enabled by the user may send touch or pen input.
const inputFile = path.join(profileDirectory, 'input-devices.json');
const inputDevices = new Set();
const inputKey = serial => require('node:crypto').createHash('sha256').update(serial).digest('hex');
try {
    const keys = JSON.parse(fs.readFileSync(inputFile, 'utf8'));
    if (Array.isArray(keys)) {
        for (const key of keys) if (typeof key === 'string' && /^[a-f0-9]{64}$/.test(key)) inputDevices.add(key);
    }
} catch (error) {
    if (error.code !== 'ENOENT') record('INPUT_PREFS', 'Could not read touch preferences');
}
function inputFor(serial) {
    return Boolean(serial && inputDevices.has(inputKey(serial)));
}
function rememberInput(serial, enabled) {
    if (!serial || typeof enabled !== 'boolean') return false;
    const key = inputKey(serial);
    if (enabled === inputDevices.has(key)) return true;
    if (enabled) inputDevices.add(key);
    else inputDevices.delete(key);
    try {
        fs.writeFileSync(inputFile + '.tmp', JSON.stringify([...inputDevices]), 'utf8');
        fs.renameSync(inputFile + '.tmp', inputFile);
        return true;
    } catch (error) {
        record('INPUT_PREFS', error.code || 'Write failed');
        sendToWindow('stream-event', { type: 'input-save-failed' });
        return false;
    }
}
try {
    const prefs = JSON.parse(fs.readFileSync(automationFile, 'utf8'));
    if (typeof prefs.serial === 'string') autoConnectSerial = prefs.serial;
    autoConnectEnabled = Boolean(autoConnectSerial) && prefs.enabled !== false;
} catch {
    // Auto-connect is opt-in.
}
try {
    const stored = JSON.parse(fs.readFileSync(adbSelectionFile, 'utf8'));
    if (typeof stored?.path === 'string' && path.isAbsolute(stored.path)) selectedAdb = stored.path;
} catch {
    // A missing or invalid saved path falls back to automatic discovery.
}
const gotTheLock = app.requestSingleInstanceLock();
if (!gotTheLock) {
    app.quit();
} else {
    app.on('second-instance', (event, argv) => {
        if (argv.includes(startupArg)) return;
        if (mainWindow) {
            if (mainWindow.isMinimized()) mainWindow.restore();
            mainWindow.show();
            mainWindow.focus();
        }
    });

    app.whenReady().then(() => {
        createWindow(process.argv.includes(startupArg));
        createTray();

        powerMonitor.on('suspend', () => {
            if (sleeping) return;
            sleeping = true;
            if (!hostProcess && streamStatus === 'connecting') {
                ++requestId;
                streamStatus = 'idle';
                sendToWindow('stream-status', { status: 'stopped' });
            }
            if (hostProcess) {
                sleepIfStreaming(runAdb, activeHostConfig, streamStatus)
                    .then(sent => record('SUSPEND', sent ? 'sleep requested' : 'skipped'))
                    .catch(e => record('SUSPEND', 'focus check or sleep failed: ' + (e.code || 'timeout')));
                if (activeHostConfig?.autoReconnect === false) resumeBlocked = activeStreamSerial;
            }
            suspendedStream = hostProcess && activeHostConfig?.autoReconnect !== false
                ? { requestId, config: activeHostConfig } : null;
            // Stop the previous reconnect loop before USB returns. Do not force-stop Android.
            if (hostProcess) {
                void releaseHost();
                activeStreamSerial = '';
                streamStatus = 'idle';
                if (!suspendedStream) sendToWindow('stream-status', { status: 'stopped' });
            }
        });
        powerMonitor.on('resume', async () => {
            sleeping = false;
            const resume = suspendedStream;
            suspendedStream = null;
            if (!resume || resume.requestId !== requestId || quitRequested) return;
            sendToWindow('stream-event', { type: 'state', status: 'connecting', phase: 'resuming', message: t('正在恢复休眠前的串流') });
            const result = await startHostProcess(resume.config, true);
            if (!result.success && !result.cancelled) {
                sendToWindow('stream-status', { status: 'error', message: result.error, issue: result.issue });
            }
        });

        // All privileged IPC originates from the packaged top-level document.
        const localPage = require('url').pathToFileURL(path.join(__dirname, 'src', 'index.html')).href;
        const trusted = event => event.sender === mainWindow?.webContents &&
            event.senderFrame === event.sender.mainFrame && event.senderFrame?.url === localPage;
        const handle = (name, fn) => ipcMain.handle(name, (event, ...args) => {
            if (!trusted(event)) throw new Error('Unexpected IPC origin');
            return fn(event, ...args);
        });
        const on = (name, fn) => ipcMain.on(name, (event, ...args) => {
            if (trusted(event)) fn(event, ...args);
        });
        // Window controls
        on('window-minimize', () => mainWindow?.minimize());
        on('window-maximize', () => {
            if (mainWindow?.isMaximized()) {
                mainWindow.unmaximize();
            } else {
                mainWindow?.maximize();
            }
        });
        on('window-close', () => mainWindow?.close());
        on('window-hide-to-tray', () => mainWindow?.hide());
        on('set-language', (event, value) => {
            if (event.sender !== mainWindow?.webContents || !['zh-CN', 'en'].includes(value)) return;
            language = value;
            updateTrayMenu();
        });
        on('config-changed', (event, newConfig) => {
            currentConfig = { ...currentConfig, ...newConfig };
            updateTrayMenu();
        });

        // Stream IPC
        handle('set-bitrate', (event, bitrate) =>
            Number.isInteger(bitrate) && bitrate >= 1 && bitrate <= 300 && setLiveSetting('bitrate', bitrate));
        handle('set-input', (event, enabled) => typeof enabled === 'boolean' && setLiveSetting('input', enabled));
        on('remember-input', (event, serial, enabled) => {
            if (typeof serial === 'string' && knownSerials.has(serial)) rememberInput(serial, enabled);
        });
        handle('start-stream', (event, config) => startHostProcess(config));
        handle('stop-stream', () => stopHostProcess());
        handle('restart-stream', (event, config) => startHostProcess(config));
        handle('get-service-status', () => ({ running: !!hostProcess }));

        handle('get-displays', () => queryHost('--list-displays', 'displays'));
        handle('get-device-snapshot', (event, passive) => getDeviceSnapshot(passive === true));
        handle('get-adb-path', () => getAdbPath());
        handle('get-app-version', () => version);
        const loginSettings = () => ({ path: app.getPath('exe'), args: [startupArg] });
        const startsAtLogin = () => {
            const settings = loginSettings();
            // Electron 44 parses the lookup path as a command line on Windows.
            const state = app.getLoginItemSettings({ ...settings, path: '"' + settings.path + '"' });
            return state.openAtLogin && state.launchItems.some(item =>
                item.name === startupName && item.scope === 'user' && item.enabled);
        };
        handle('get-automation', () => ({
            startsAtLogin: startsAtLogin(), autoConnectSerial, autoConnectEnabled, usbSerials: [...usbDevices.keys()],
            measurements: [...usbMeasurements]
        }));
        handle('set-start-at-login', (event, enabled) => {
            if (typeof enabled !== 'boolean' || process.defaultApp) throw new Error(t('请在发行包中设置登录启动。'));
            app.setLoginItemSettings({ ...loginSettings(), name: startupName, openAtLogin: enabled });
            if (startsAtLogin() !== enabled) throw new Error(t('Windows 未应用登录启动设置。'));
            return enabled;
        });
        handle('set-auto-connect', (event, serial, enabled) => {
            if (typeof serial !== 'string' || typeof enabled !== 'boolean' ||
                (serial !== autoConnectSerial && !usbDevices.has(serial)) || (enabled && !serial)) {
                throw new Error(t('请先在连接页选择已授权的 USB 设备'));
            }
            const temporary = automationFile + '.tmp';
            fs.writeFileSync(temporary, JSON.stringify({ serial, enabled }), 'utf8');
            fs.renameSync(temporary, automationFile);
            if (serial !== autoConnectSerial || enabled !== autoConnectEnabled) {
                resumeBlocked = '';
                const device = usbDevices.get(serial);
                if (device) device.attempted = false;
            }
            autoConnectSerial = serial;
            autoConnectEnabled = enabled;
        });
        handle('prioritize-usb-speed', async (event, serial, retry) => {
            let device = usbDevices.get(serial);
            if (!device) {
                await pollUsbDevices();
                device = usbDevices.get(serial);
            }
            if (!device) return;
            for (const attached of usbDevices.values()) attached.selected = attached === device;
            if (retry && !usbTests.has(serial) && usbMeasurements.get(serial)?.error) device.measured = false;
            runUsbAutomation();
        });
        handle('choose-adb-folder', () => changeAdb(false));
        handle('download-adb', () => changeAdb(true));
        handle('open-adb-download-page', () => shell.openExternal(platformToolsPage));
        handle('export-performance-report', exportPerformanceReport);
        handle('codec-info', () => diagnostic.codec(getHostExePath()).catch(() => ({ issue: 'UNKNOWN' })));
        handle('adb-info', async () => ({ ...await diagnostic.adbInfo(getAdbPath(), managedAdbDirectory, selectedAdb), lastForward }));
        handle('open-nvidia', () => shell.openExternal('https://www.nvidia.com/drivers/'));
        handle('diagnostics', (_, ...args) => exportDiagnostics(...args));
        on('clear-details', () => { details.length = 0; lastStage = ''; });
        handle('get-gpu-info', async () => {
            const displays = await queryHost('--list-displays', 'displays');
            const display = displays.find(d => !d.isVirtual && d.adapter?.includes('NVIDIA'));
            return { gpuName: display?.adapter || t('未识别到活动的 NVIDIA 显卡') };
        });

        // Device Probing & Benchmarking
        handle('check-client-installed', (event, serial) => checkClientInstalled(serial));
        handle('install-client-apk', (event, serial) => installClientApk(serial));
        handle('detect-device-specs', (event, serial) => detectDeviceSpecs(serial));
        handle('test-usb-speed', (event, serial) => measureUsb(serial));

        // Driver & Windows Settings
        handle('get-driver-info', getDriverInfo);
        handle('manage-driver', (event, action, serial) => manageDriver(action, serial));
        handle('open-display-settings', () => {
            exec('start ms-settings:display');
            return true;
        });
        void pollUsbDevices();
        setInterval(pollUsbDevices, 2000).unref();
    });

    app.on('before-quit', event => {
        if (isQuitting) return;
        event.preventDefault();
        if (quitRequested) return;
        quitRequested = true;
        stopHostProcess().finally(() => {
            isQuitting = true;
            app.quit();
        });
    });

    app.on('window-all-closed', () => {});
}
