/**
 * Camera component — WebRTC camera, device enumeration, frame capture (ESM port)
 * Captures video frames and sends to /rest/face/analyze for biometric analysis.
 *
 * Every step logs a "[camera] ..." console line and a status event (camera.status(), camera.onStatus(fn)) so a
 * capture that never reaches the server shows where it stopped: permission, device discovery, the camera picker,
 * the stream, video playback, or frame capture.
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { applicationPath } from '../core/config.js';
import { serviceDisabledInfo } from '../core/serviceSwitches.js';

let isCapturing = false;
let isInitialized = false;
let deviceInit = false;
let videoDevices = [];
let selectedDeviceId = null;
let API_ENDPOINT = applicationPath + '/rest/face/analyze';
let CAPTURE_INTERVAL_SECONDS = 5;
let captureIntervalId = 0;
let capturing = false;

// ── Status / diagnostics ────────────────────────────────────────────
let lastStatus = { state: "idle", text: "Camera idle", time: Date.now() };
let lastSkipReason = null;
let framesSent = 0;
let statusListeners = [];

function setStatus(state, text, level) {
    lastStatus = { state: state, text: text, time: Date.now() };
    let line = "[camera] " + state + ": " + text;
    if (level === "error") console.error(line);
    else if (level === "warn") console.warn(line);
    else console.info(line);
    statusListeners.forEach(function(fn) { try { fn(lastStatus); } catch (e) { /* listener error */ } });
}

/// Frame skips repeat every interval; report a reason only when it changes.
function skip(reason) {
    if (reason === lastSkipReason) return;
    lastSkipReason = reason;
    setStatus("skip", "Frame not sent: " + reason, "warn");
}

function deviceLabel(d) {
    return d.label || ("Camera " + d.deviceId.slice(0, 8));
}

function videoElement() {
    return document.querySelector('#facecam');
}

async function initializeAndFindDevices(fCaptureHandler) {
    if (deviceInit) {
        setStatus("init", "Device discovery already in progress or done (" + videoDevices.length + " device(s))");
        return;
    }
    deviceInit = true;
    setStatus("permission", "Requesting camera permission");
    let stream;

    try {
        stream = await navigator.mediaDevices.getUserMedia({ video: true });
    } catch (err) {
        deviceInit = false; // allow a retry after the user fixes the permission
        setStatus("error", "Camera permission failed: " + (err && (err.name + " " + err.message)), "error");
        page.toast("error", "Camera permission failed: " + (err && err.name));
        return;
    }

    stream.getTracks().forEach(track => track.stop());

    try {
        const devices = await navigator.mediaDevices.enumerateDevices();
        videoDevices = devices.filter(device => device.kind === 'videoinput');
        setStatus("devices", videoDevices.length + " camera(s): " + videoDevices.map(deviceLabel).join(", "));

        if (videoDevices.length > 0) {
            selectedDeviceId = videoDevices[0].deviceId;
            isInitialized = true;
            if (videoDevices.length > 1) {
                pickCamera(fCaptureHandler);
            } else {
                startCapture(fCaptureHandler);
            }
        } else {
            deviceInit = false;
            page.toast("warn", "No webcams found.");
        }
    } catch (err) {
        deviceInit = false;
        page.toast("error", "Error finding devices.");
        setStatus("error", "Device enumeration failed: " + (err && err.message), "error");
    }
}

/// Multiple cameras: ask which one. Ux7 drove this through a "cameraOptions" model + form; the Ux752 port kept
/// the legacy setDialog call but not the model/form, so the dialog had no device field. Use the component's own
/// cameraListView() <select> in a native Dialog instead. Capture starts only on "Start".
function pickCamera(fCaptureHandler) {
    let dlg = page.components.dialog;
    if (!dlg || typeof dlg.open !== 'function') {
        setStatus("picker", "No dialog system; using " + deviceLabel(videoDevices[0]));
        startCapture(fCaptureHandler);
        return;
    }
    setStatus("picker", "Waiting for camera selection (" + videoDevices.length + " cameras)");
    dlg.open({
        title: "Select Camera",
        size: "sm",
        closable: true,
        content: { view: function() { return m("div", { class: "p-2", "data-testid": "camera-picker" }, camera.cameraListView()); } },
        onClose: function() {
            if (!isCapturing) setStatus("picker", "Camera selection closed without starting", "warn");
        },
        actions: [
            { label: "Cancel", onclick: function() { dlg.close(); } },
            { label: "Start", primary: true, onclick: function() {
                dlg.close();
                let d = videoDevices.find(v => v.deviceId === selectedDeviceId);
                setStatus("picker", "Selected " + (d ? deviceLabel(d) : selectedDeviceId));
                startCapture(fCaptureHandler);
            } }
        ]
    });
}

async function startCapture(fCaptureHandler) {
    if (!selectedDeviceId) {
        setStatus("error", "No camera selected", "warn");
        page.toast("warn", "Please select a camera first.");
        return;
    }
    if (isCapturing) {
        setStatus("stream", "Capture already running");
        return;
    }
    isCapturing = true;

    let vid = videoElement();
    if (!vid) {
        setStatus("error", "Video element #facecam not found", "error");
        page.toast("error", "Video element not found.");
        isCapturing = false;
        return;
    }
    if (vid.srcObject) {
        vid.srcObject.getTracks().forEach(track => track.stop());
    }

    const constraints = { video: { deviceId: { exact: selectedDeviceId } } };
    setStatus("stream", "Opening camera stream");

    try {
        const stream = await navigator.mediaDevices.getUserMedia(constraints);
        if (!isCapturing) { // stopped while the stream was opening
            stream.getTracks().forEach(track => track.stop());
            return;
        }
        let track = stream.getVideoTracks()[0];
        vid.srcObject = stream;
        setStatus("stream", "Stream open: " + (track ? track.label : "video") + " — waiting for playback");
        vid.onplaying = () => setStatus("playing", "Video playing " + vid.videoWidth + "x" + vid.videoHeight);
        // Do not depend on the 'playing' event alone to start capturing (Ux7 did): if it never fires, the camera
        // stays on and nothing is sent. Ask for playback explicitly and start the interval now; captureAndSend
        // reports why a frame was skipped until the video is ready.
        try { await vid.play(); } catch (e) { setStatus("playing", "video.play() rejected: " + (e && (e.name + " " + e.message)), "warn"); }
        lastSkipReason = null;
        if (captureIntervalId) clearInterval(captureIntervalId);
        captureIntervalId = setInterval(() => captureAndSend(fCaptureHandler), CAPTURE_INTERVAL_SECONDS * 1000);
        setStatus("capturing", "Capturing a frame every " + CAPTURE_INTERVAL_SECONDS + "s");
    } catch (err) {
        isCapturing = false;
        setStatus("error", "Camera stream failed: " + (err && (err.name + " " + err.message)), "error");
        page.toast("error", "Camera access error");
    }
}

async function captureAndSend(fCaptureHandler) {
    let vid = videoElement();
    if (!vid) { skip("video element #facecam is gone"); return; }
    if (vid.ended) { skip("video ended"); return; }
    if (vid.paused) {
        skip("video paused (readyState " + vid.readyState + ")");
        vid.play().catch(function() { /* reported via skip */ });
        return;
    }
    if (!vid.videoWidth || !vid.videoHeight) { skip("video has no frame size yet (readyState " + vid.readyState + ")"); return; }
    if (capturing) { skip("previous face request still in flight"); return; }
    capturing = true;
    lastSkipReason = null;

    try {
        const canvas = document.createElement('canvas');
        canvas.width = vid.videoWidth;
        canvas.height = vid.videoHeight;
        const context = canvas.getContext('2d');
        context.drawImage(vid, 0, 0, canvas.width, canvas.height);

        const imageData = canvas.toDataURL('image/jpeg', 0.9);
        framesSent++;
        setStatus("sending", "Frame #" + framesSent + " (" + canvas.width + "x" + canvas.height + ") → face/analyze");

        let resp = await m.request({
            method: 'POST',
            url: API_ENDPOINT,
            withCredentials: true,
            headers: { 'Content-Type': 'application/json' },
            body: { image_data: imageData }
        });
        let n = resp && resp.results ? resp.results.length : 0;
        setStatus("analyzed", "Frame #" + framesSent + ": " + (n ? n + " face(s)" : "no face found"));
        if (fCaptureHandler && typeof fCaptureHandler === 'function') {
            fCaptureHandler(resp);
        }
    } catch (err) {
        // Face analysis switched off (503 service_disabled): say so once (identical toasts collapse) instead of
        // failing silently on every capture interval.
        let off = (err && err.code === 503) ? serviceDisabledInfo(err) : null;
        if (off) page.toast("warn", off.message, 8000);
        setStatus("error", "Face analysis request failed: " + (err && (err.code ? "HTTP " + err.code + " " : "") + (err.message || err)), "warn");
    } finally {
        capturing = false;
    }
}

const camera = {
    devices: () => videoDevices,
    deviceId: () => selectedDeviceId,
    /// Last status event: { state, text, time }.
    status: () => lastStatus,
    /// Subscribe to status events; returns an unsubscribe function.
    onStatus: function(fn) {
        statusListeners.push(fn);
        return function() { statusListeners = statusListeners.filter(f => f !== fn); };
    },
    setCaptureInterval: function(seconds) {
        if (seconds > 0) CAPTURE_INTERVAL_SECONDS = seconds;
    },
    startCapture,
    stopCapture: function() {
        if (captureIntervalId) {
            clearInterval(captureIntervalId);
            captureIntervalId = 0;
        }
        let vid = videoElement();
        if (vid && vid.srcObject) {
            vid.srcObject.getTracks().forEach(track => track.stop());
            vid.srcObject = null;
        }
        let was = isCapturing;
        isCapturing = false;
        capturing = false;
        lastSkipReason = null;
        if (was) setStatus("stopped", "Capture stopped");
    },
    videoView: () => m('video#facecam', {
        autoplay: true, muted: true, playsinline: true,
        class: "absolute top-0 left-0 opacity-0",
        style: "width: 1px; height: 1px;"
    }),
    cameraListView: () => m('select', {
        class: "w-full px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm",
        onchange: e => { selectedDeviceId = e.target.value; },
        disabled: isCapturing,
        value: selectedDeviceId
    }, videoDevices.map(device =>
        m('option', { value: device.deviceId }, deviceLabel(device))
    )),
    initializeAndFindDevices,
    captureFrame: function() {
        let vid = videoElement();
        if (!vid || vid.paused || vid.ended) return null;
        const canvas = document.createElement('canvas');
        canvas.width = vid.videoWidth;
        canvas.height = vid.videoHeight;
        const context = canvas.getContext('2d');
        context.drawImage(vid, 0, 0, canvas.width, canvas.height);
        return canvas.toDataURL('image/jpeg', 0.9);
    }
};

export { camera };
export default camera;
