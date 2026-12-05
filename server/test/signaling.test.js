const assert = require('assert');
const crypto = require('crypto');
const { spawn } = require('child_process');
const path = require('path');
const { WebSocket } = require('ws');

function sha256(text) {
  return crypto.createHash('sha256').update(text, 'utf8').digest('hex');
}

function waitForMessage(ws, predicate, timeoutMs = 4000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      cleanup();
      reject(new Error('Timed out waiting for WebSocket message'));
    }, timeoutMs);

    function onMessage(raw) {
      const msg = JSON.parse(raw.toString('utf8'));
      if (predicate(msg)) {
        cleanup();
        resolve(msg);
      }
    }

    function onError(err) {
      cleanup();
      reject(err);
    }

    function cleanup() {
      clearTimeout(timer);
      ws.off('message', onMessage);
      ws.off('error', onError);
    }

    ws.on('message', onMessage);
    ws.on('error', onError);
  });
}

async function run() {
  const port = 3456;
  const serverProc = spawn(process.execPath, [path.join(__dirname, '..', 'server.js')], {
    env: {
      ...process.env,
      PORT: String(port),
      TURN_URLS: 'free.expressturn.com:3478, turn:free.expressturn.com:3478?transport=tcp',
      TURN_USERNAME: 'u1',
      TURN_CREDENTIAL: 'p1',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('Server failed to start')), 5000);
    serverProc.stdout.on('data', (chunk) => {
      if (chunk.toString().includes('listening')) {
        clearTimeout(timer);
        resolve();
      }
    });
    serverProc.stderr.on('data', (chunk) => {
      process.stderr.write(chunk);
    });
  });

  try {
    // 1. Check HTTP endpoints
    const healthRes = await fetch(`http://127.0.0.1:${port}/health`);
    assert.strictEqual(healthRes.status, 200);
    const healthJson = await healthRes.json();
    assert.strictEqual(healthJson.ok, true);

    const iceRes = await fetch(`http://127.0.0.1:${port}/api/ice-config`);
    assert.strictEqual(iceRes.status, 200);
    const iceJson = await iceRes.json();
    assert.ok(Array.isArray(iceJson.iceServers) && iceJson.iceServers.length === 2);
    assert.deepStrictEqual(iceJson.iceServers[1].urls, [
      'turn:free.expressturn.com:3478',
      'turn:free.expressturn.com:3478?transport=tcp',
    ]);

    const watchRes = await fetch(`http://127.0.0.1:${port}/watch/cam-test01`);
    assert.strictEqual(watchRes.status, 200);
    const watchHtml = await watchRes.text();
    assert.ok(watchHtml.includes('PocketCam'));

    // 2. Connect camera with PIN
    const roomId = 'cam-test01';
    const pin = '4321';
    const cameraWs = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => cameraWs.once('open', r));

    const regPromise = waitForMessage(cameraWs, (m) => m.type === 'registered');
    cameraWs.send(
      JSON.stringify({
        type: 'register_camera',
        roomId,
        pinHash: sha256(`${roomId}:${pin}`),
        deviceName: 'Pixel Test',
        cameraSecret: 'secret-12345678',
      })
    );
    const regMsg = await regPromise;
    assert.strictEqual(regMsg.hasPin, true);

    // 3. Viewer without PIN gets auth_required
    const viewerWs = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => viewerWs.once('open', r));
    const authReqPromise = waitForMessage(viewerWs, (m) => m.type === 'auth_required');
    viewerWs.send(JSON.stringify({ type: 'join_viewer', roomId, pinHash: '' }));
    await authReqPromise;

    // 4. Viewer with wrong PIN gets auth_failed
    const authFailPromise = waitForMessage(viewerWs, (m) => m.type === 'auth_failed');
    viewerWs.send(
      JSON.stringify({ type: 'join_viewer', roomId, pinHash: sha256(`${roomId}:9999`) })
    );
    await authFailPromise;

    // 5. Viewer with right PIN joins and exchanges signal + control
    const viewerJoinedCamPromise = waitForMessage(cameraWs, (m) => m.type === 'viewer_joined');
    const joinedViewerPromise = waitForMessage(viewerWs, (m) => m.type === 'joined');
    viewerWs.send(
      JSON.stringify({ type: 'join_viewer', roomId, pinHash: sha256(`${roomId}:${pin}`) })
    );
    const [camNotice, viewerJoined] = await Promise.all([
      viewerJoinedCamPromise,
      joinedViewerPromise,
    ]);
    assert.strictEqual(camNotice.viewerId, viewerJoined.viewerId);

    // Signal offer camera -> viewer
    const offerPromise = waitForMessage(viewerWs, (m) => m.type === 'signal');
    cameraWs.send(
      JSON.stringify({
        type: 'signal',
        targetId: viewerJoined.viewerId,
        payload: { sdpType: 'offer', sdp: 'v=0-dummy-offer' },
      })
    );
    const offerMsg = await offerPromise;
    assert.strictEqual(offerMsg.payload.sdp, 'v=0-dummy-offer');

    // Control viewer -> camera
    const ctrlPromise = waitForMessage(cameraWs, (m) => m.type === 'control');
    viewerWs.send(JSON.stringify({ type: 'control', payload: { action: 'toggle_torch', enabled: true } }));
    const ctrlMsg = await ctrlPromise;
    assert.strictEqual(ctrlMsg.payload.action, 'toggle_torch');
    assert.strictEqual(ctrlMsg.payload.enabled, true);

    viewerWs.close();
    await waitForMessage(cameraWs, (m) => m.type === 'viewer_left');
    cameraWs.close();

    // 6. Two isolated concurrent rooms with separate PINs
    const cam2Ws = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    const cam3Ws = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await Promise.all([
      new Promise((r) => cam2Ws.once('open', r)),
      new Promise((r) => cam3Ws.once('open', r)),
    ]);

    const reg2 = waitForMessage(cam2Ws, (m) => m.type === 'registered');
    cam2Ws.send(
      JSON.stringify({
        type: 'register_camera',
        roomId: 'cam-roomA',
        pinHash: sha256('cam-roomA:1111'),
        deviceName: 'Phone A',
        cameraSecret: 'secret-roomA-1234',
      })
    );
    const reg3 = waitForMessage(cam3Ws, (m) => m.type === 'registered');
    cam3Ws.send(
      JSON.stringify({
        type: 'register_camera',
        roomId: 'cam-roomB',
        pinHash: sha256('cam-roomB:2222'),
        deviceName: 'Phone B',
        cameraSecret: 'secret-roomB-1234',
      })
    );
    await Promise.all([reg2, reg3]);

    const multiViewerA = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    const multiViewerB = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await Promise.all([
      new Promise((r) => multiViewerA.once('open', r)),
      new Promise((r) => multiViewerB.once('open', r)),
    ]);

    // Room B PIN fails on Room A
    const crossFail = waitForMessage(multiViewerA, (m) => m.type === 'auth_failed');
    multiViewerA.send(
      JSON.stringify({ type: 'join_viewer', roomId: 'cam-roomA', pinHash: sha256('cam-roomA:2222') })
    );
    await crossFail;

    // Both rooms join concurrently with their own PINs
    const joinA = waitForMessage(multiViewerA, (m) => m.type === 'joined');
    const joinB = waitForMessage(multiViewerB, (m) => m.type === 'joined');
    multiViewerA.send(
      JSON.stringify({ type: 'join_viewer', roomId: 'cam-roomA', pinHash: sha256('cam-roomA:1111') })
    );
    multiViewerB.send(
      JSON.stringify({ type: 'join_viewer', roomId: 'cam-roomB', pinHash: sha256('cam-roomB:2222') })
    );
    const [resA, resB] = await Promise.all([joinA, joinB]);
    assert.strictEqual(resA.roomId, 'cam-roomA');
    assert.strictEqual(resB.roomId, 'cam-roomB');

    multiViewerA.close();
    multiViewerB.close();
    cam2Ws.close();
    cam3Ws.close();

    console.log('ALL SIGNALING TESTS PASSED');
  } finally {
    serverProc.kill();
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
