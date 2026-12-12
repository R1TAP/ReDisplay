const { execFile } = require('node:child_process');
const { promisify } = require('node:util');

const { setTimeout: delay } = require('node:timers/promises');

// 'devices' may be the daemon's parent. Killing it during the initial USB scan
// closes the startup ACK pipe on Windows. Allow cold starts even after a warm poll.
const startupTimeout = 15_000;
async function enumerate(adb, run, wait) {
    const invoke = args => run(adb, args, { timeout: startupTimeout, windowsHide: true });
    try {
        return await invoke(['devices', '-l']);
    } catch (error) {
        const reason = error.stderr || error.message;
        if (error.killed || !/failed to check server version|protocol fault.*connection reset|daemon failed to start|could not read ok from adb server/i.test(reason)) {
            throw error;
        }
        // A previous server can still be exiting. Retry only discovery, never a
        // device command, and never shut down a server shared with other tools.
        await wait(1000);
        await invoke(['start-server']);
        return invoke(['devices', '-l']);
    }
}

function parseDevices(output) {
    const states = [];
    const devices = [];
    for (const line of output.split(/\r?\n/)) {
        const [serial, state, ...details] = line.trim().split(/\s+/);
        if (!['device', 'offline', 'unauthorized'].includes(state)) continue;
        states.push(state);
        if (state !== 'device') continue;
        const field = prefix => details.find(token => token.startsWith(prefix))?.slice(prefix.length) || '';
        const model = field('model:');
        const product = field('product:');
        const id = field('transport_id:');
        devices.push({
            serial, model, product,
            is_tablet: model.includes('X810') || product.includes('gts9') || model.includes('Tab'),
            transport: /^\d+$/.test(id) ? id : undefined,
            usb: Boolean(field('usb:'))
        });
    }
    return { devices, states };
}

// Only passive UI updates may reuse a recent success. Polls and manual actions
// always refresh, and an in-flight request takes precedence over any prior result.
function createDiscovery(run = promisify(execFile), now = () => performance.now(), wait = delay) {
    let recent;
    const pending = new Map();
    return function discover(adb, passive = false) {
        if (!pending.has(adb)) {
            if (passive && recent?.adb === adb && now() - recent.time < 500) {
                return Promise.resolve(recent.snapshot);
            }
            recent = undefined;
            const request = enumerate(adb, run, wait)
                .then(({ stdout }) => {
                    const snapshot = parseDevices(stdout);
                    recent = { adb, snapshot, time: now() };
                    return snapshot;
                })
                .finally(() => pending.delete(adb));
            pending.set(adb, request);
        }
        return pending.get(adb);
    };
}

// Never mutate a shared snapshot. The USB watcher adds per-attachment automation state.
function usbCandidates(devices, previous) {
    return devices.filter(d => d.usb || !/:\d+$|\.local\.?$|\._tcp\.?$|^emulator-/.test(d.serial))
        .map(({ serial, transport, usb }) => ({
            serial, transport,
            usb: usb || Boolean(transport && previous?.get(serial)?.transport === transport)
        }));
}

module.exports = { createDiscovery, usbCandidates };
