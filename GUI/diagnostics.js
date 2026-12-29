'use strict';

const os = require('node:os');
const path = require('node:path');
const run = require('node:util').promisify(require('node:child_process').execFile);

function clean(value, serials = []) {
    let text = String(value || '');
    for (const serial of serials) if (serial && serial.length >= 4) text = text.replaceAll(serial, '<device>');
    return text.replace(/(?:--es\s+)?bootstrap\s+\S+|redisplay13_[a-f0-9]+|\b[a-f0-9]{32,}\b/gi, '<session>')
        .replace(/(?:[a-z]:[\\/]|\\\\)[^\r\n"<>]*/gi, '<path>')
        .replace(/\/data\/[^\s]+/g, '<path>').replace(/\b(?:\d{1,3}\.){3}\d{1,3}:\d+\b/g, '<device>')
        .replace(/\bdevice ['"][^'"]+['"]/gi, 'device <device>').slice(0, 1500);
}

async function command(exe, args, timeout = 4000) {
    const { stdout } = await run(exe, args, { windowsHide: true, timeout });
    return stdout.trim();
}
async function codec(exe) {
    const result = JSON.parse(await command(exe, ['--codec-info']));
    const format = n => n ? (n >> 4) + '.' + (n & 15) : null;
    return { gpu: result.device, max: format(result.api), required: format(result.required),
        issue: !result.device ? 'GPU' : !result.api ? 'UNKNOWN' : result.api < result.required ? 'ENC_VERSION' : '' };
}
async function adbInfo(exe, managed, selected) {
    if (!exe) return { source: 'missing' };
    const out = await command(exe, ['version']).catch(() => '');
    return { version: out.match(/^Version\s+([\d.]+)/mi)?.[1] || out.match(/Bridge version ([\d.]+)/)?.[1],
        source: (path.dirname(exe) === managed || path.dirname(exe).startsWith(managed + '-')) ? 'managed' : selected === exe ? 'selected' : 'system' };
}
const pick = (obj, keys) => Object.fromEntries(keys.split(' ').filter(k => obj?.[k] !== undefined).map(k => [k,obj[k]]));
async function collect(ctx) {
    const { serial, adb, host, config, client, detail, log, serials } = ctx;
    const cpu = os.cpus();
    const result = { created: new Date().toISOString(), app: ctx.app,
        windows: { version: os.version(), release: os.release(), arch: os.arch(), cpu: cpu[0]?.model,
            logicalProcessors: cpu.length, ramMiB: Math.round(os.totalmem()/1048576) },
        settings: pick(config, 'fps bitrate width height display profile autoReconnect input trace sleepTablet saverSeconds'),
        session: pick(ctx.session, 'width height display fps displayHz bitrate profile input'),
        usb: pick(ctx.usb, 'speedMbps time'), stage: ctx.stage,
        androidMetrics: pick(client, 'model soc decoder lowLatencyEnabled sdk androidVersion panelWidth panelHeight hardwareAccelerated advertisedMaxFps requestedRateSupported'),
        unavailable: [], details: detail.slice(-140), log: log.slice(-150).map(line => clean(line, serials)) };
    const tasks = {
        host: () => command(host, ['--version']),
        encoder: () => codec(host),
        adb: () => adbInfo(adb, ctx.managed, ctx.selected),
        virtualDriver: () => command(host,['--driver-info']).then(JSON.parse),
        displays: () => command(host,['--list-displays']).then(out => JSON.parse(out).displays.map(d =>
            pick(d, 'index adapter width height fps isVirtual'))),
        nvidiaSMI: () => command(path.join(process.env.SystemRoot, 'System32/nvidia-smi.exe'), [
            '--query-gpu=name,driver_version,memory.total,memory.used,temperature.gpu,utilization.gpu,utilization.encoder',
            '--format=csv']).then(out => out.split(/\r?\n/)),
        adapters: () => command(path.join(process.env.SystemRoot, 'System32/WindowsPowerShell/v1.0/powershell.exe'),
            ['-NoProfile','-NonInteractive','-Command',
                '[Console]::OutputEncoding=[Text.Encoding]::UTF8; Get-CimInstance Win32_VideoController | Select-Object Name,DriverVersion,Status | ConvertTo-Json -Compress'],6500).then(JSON.parse)
    };
    if (serial && adb) {
        const shell = async args => (await ctx.runAdb(serial,['shell', ...args],4500)).stdout.trim();
        tasks.android = async () => {
            const props = { manufacturer:'manufacturer', model:'model', android:'build.version.release', api:'build.version.sdk',
                soc:'soc.model', abi:'product.cpu.abi', hardware:'hardware', board:'board.platform' };
            const values = await shell([Object.values(props).map(key => 'getprop ro.' +
                (key === 'manufacturer' || key === 'model' ? 'product.' : '') + key).join('; ')]);
            const rows = values.split(/\r?\n/);
            return Object.fromEntries(Object.keys(props).map((k,i) => [k,rows[i] || null]));
        };
        tasks.panel = () => ctx.specs(serial);
        tasks.apk = async () => {
            const state = await ctx.check(serial);
            if (state.error) throw new Error('APK unavailable');
            return pick(state,'installed version update');
        };
        tasks.decoder = async () => {
            const rows = await shell(["dumpsys media.codec | grep -iE 'avc|h264' | head -30"]);
            return [...new Set(rows.match(/\b(?:c2|omx)\.[\w.-]*(?:avc|h264)[\w.-]*decoder[\w.-]*/gi) || [])];
        };
    } else result.unavailable.push('android');
    await Promise.all(Object.entries(tasks).map(async ([key, task]) => {
        try { result[key] = await task(); } catch { result.unavailable.push(key); }
    }));
    return JSON.stringify(result, null, 2);
}
module.exports = { clean, codec, adbInfo, collect };
