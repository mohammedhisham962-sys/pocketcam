const assert = require('assert');
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawn } = require('child_process');
const { WebSocket } = require('ws');

function sha256(text) {
  return crypto.createHash('sha256').update(text, 'utf8').digest('hex');
}

function waitForMessage(ws, predicate, timeoutMs = 4000) {
  const callerStack = new Error().stack;
  const seenTypes = [];
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      cleanup();
      reject(
        new Error(
          `Timed out waiting for WebSocket message (seen: [${seenTypes.join(', ')}])\n${callerStack}`
        )
      );
    }, timeoutMs);

    function onMessage(raw) {
      const msg = JSON.parse(raw.toString('utf8'));
      seenTypes.push(msg.type || JSON.stringify(msg));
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

function startServerProcess(port, storeFile) {
  return new Promise((resolve, reject) => {
    const proc = spawn(process.execPath, [path.join(__dirname, '..', 'server.js')], {
      env: {
        ...process.env,
        PORT: String(port),
        STORE_FILE: storeFile,
        DATABASE_URL: '',
        TURN_URLS: 'free.expressturn.com:3478, turn:free.expressturn.com:3478?transport=tcp',
        TURN_USERNAME: 'u1',
        TURN_CREDENTIAL: 'p1',
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    });

    const timer = setTimeout(() => {
      proc.kill();
      reject(new Error('Server failed to start'));
    }, 5000);

    proc.stdout.on('data', (chunk) => {
      if (chunk.toString().includes('listening')) {
        clearTimeout(timer);
        resolve(proc);
      }
    });
    proc.stderr.on('data', (chunk) => {
      process.stderr.write(chunk);
    });
  });
}

async function run() {
  const port = 3456;
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pocketcam-test-'));
  const storeFile = path.join(tempDir, 'store.json');
  let serverProc = await startServerProcess(port, storeFile);

  try {
    // 1. Check HTTP endpoints & TURN URL normalization
    const healthRes = await fetch(`http://127.0.0.1:${port}/health`);
    assert.strictEqual(healthRes.status, 200);
    const healthJson = await healthRes.json();
    assert.strictEqual(healthJson.ok, true);
    assert.strictEqual(healthJson.persistent, false);
    assert.strictEqual(healthJson.hasTurn, true);

    const iceRes = await fetch(`http://127.0.0.1:${port}/api/ice-config`);
    assert.strictEqual(iceRes.status, 200);
    const iceJson = await iceRes.json();
    assert.strictEqual(iceJson.hasTurn, true);
    assert.ok(Array.isArray(iceJson.iceServers) && iceJson.iceServers.length === 2);
    assert.deepStrictEqual(iceJson.iceServers[1].urls, [
      'turn:free.expressturn.com:3478',
      'turn:free.expressturn.com:3478?transport=tcp',
    ]);

    const watchRes = await fetch(`http://127.0.0.1:${port}/watch/cam-test01`);
    assert.strictEqual(watchRes.status, 200);
    const watchHtml = await watchRes.text();
    assert.ok(watchHtml.includes('PocketCam'));

    // 2. Guest Room + PIN flow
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

    const viewerWs = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => viewerWs.once('open', r));
    const authReqPromise = waitForMessage(viewerWs, (m) => m.type === 'auth_required');
    viewerWs.send(JSON.stringify({ type: 'join_viewer', roomId, pinHash: '' }));
    await authReqPromise;

    const authFailPromise = waitForMessage(viewerWs, (m) => m.type === 'auth_failed');
    viewerWs.send(
      JSON.stringify({ type: 'join_viewer', roomId, pinHash: sha256(`${roomId}:9999`) })
    );
    await authFailPromise;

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

    const ctrlPromise = waitForMessage(cameraWs, (m) => m.type === 'control');
    viewerWs.send(JSON.stringify({ type: 'control', payload: { action: 'toggle_torch', enabled: true } }));
    const ctrlMsg = await ctrlPromise;
    assert.strictEqual(ctrlMsg.payload.action, 'toggle_torch');
    assert.strictEqual(ctrlMsg.payload.enabled, true);

    viewerWs.close();
    await waitForMessage(cameraWs, (m) => m.type === 'viewer_left');
    cameraWs.close();

    // 3. Account Registration, Login & Strict Per-Account Device Isolation
    const regA = await fetch(`http://127.0.0.1:${port}/api/auth/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: 'alice', password: 'passwordA' }),
    });
    assert.strictEqual(regA.status, 201);
    const userA = await regA.json();
    assert.ok(userA.token);

    const regB = await fetch(`http://127.0.0.1:${port}/api/auth/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: 'bob', password: 'passwordB' }),
    });
    assert.strictEqual(regB.status, 201);
    const userB = await regB.json();

    // Wrong password rejected
    const badLogin = await fetch(`http://127.0.0.1:${port}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: 'alice', password: 'wrong' }),
    });
    assert.strictEqual(badLogin.status, 401);

    // Alice connects 2 phones; Bob connects 1 phone
    const aliceCam1 = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    const aliceCam2 = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    const bobCam1 = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await Promise.all([
      new Promise((r) => aliceCam1.once('open', r)),
      new Promise((r) => aliceCam2.once('open', r)),
      new Promise((r) => bobCam1.once('open', r)),
    ]);

    const rA1 = waitForMessage(aliceCam1, (m) => m.type === 'registered');
    aliceCam1.send(
      JSON.stringify({
        type: 'register_camera',
        authToken: userA.token,
        deviceId: 'dev_alice_01',
        roomId: 'dev-alice-01',
        deviceName: 'Alice Kitchen',
        cameraSecret: 'secret-alice-1',
      })
    );
    const rA2 = waitForMessage(aliceCam2, (m) => m.type === 'registered');
    aliceCam2.send(
      JSON.stringify({
        type: 'register_camera',
        authToken: userA.token,
        deviceId: 'dev_alice_02',
        roomId: 'dev-alice-02',
        deviceName: 'Alice Garage',
        cameraSecret: 'secret-alice-2',
      })
    );
    const rB1 = waitForMessage(bobCam1, (m) => m.type === 'registered');
    bobCam1.send(
      JSON.stringify({
        type: 'register_camera',
        authToken: userB.token,
        deviceId: 'dev_bob_01',
        roomId: 'dev-bob-01',
        deviceName: 'Bob Office',
        cameraSecret: 'secret-bob-1',
      })
    );
    await Promise.all([rA1, rA2, rB1]);

    // Alice's dashboard subscription only sees Alice's 2 devices
    const aliceDash = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => aliceDash.once('open', r));
    const dashSnapPromise = waitForMessage(aliceDash, (m) => m.type === 'devices_snapshot');
    aliceDash.send(JSON.stringify({ type: 'subscribe_dashboard', authToken: userA.token }));
    const dashSnap = await dashSnapPromise;
    assert.strictEqual(dashSnap.devices.length, 2);
    assert.ok(dashSnap.diagnostics && dashSnap.diagnostics.hasTurn === true);
    assert.ok(dashSnap.devices.every((d) => d.roomId.startsWith('dev-alice-')));
    assert.ok(dashSnap.devices.every((d) => d.online === true));

    // Bob CANNOT view Alice's private account camera
    const bobViewer = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => bobViewer.once('open', r));
    const bobDenied = waitForMessage(bobViewer, (m) => m.type === 'room_error');
    bobViewer.send(
      JSON.stringify({
        type: 'join_viewer',
        roomId: 'dev-alice-01',
        authToken: userB.token,
      })
    );
    const deniedMsg = await bobDenied;
    assert.strictEqual(deniedMsg.code, 'ACCOUNT_PRIVATE');
    bobViewer.close();

    // Alice CAN view her own camera directly via authToken without a PIN
    const aliceViewer = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => aliceViewer.once('open', r));
    const aliceJoined = waitForMessage(aliceViewer, (m) => m.type === 'joined');
    aliceViewer.send(
      JSON.stringify({
        type: 'join_viewer',
        roomId: 'dev-alice-01',
        authToken: userA.token,
      })
    );
    const joinedData = await aliceJoined;
    assert.strictEqual(joinedData.roomId, 'dev-alice-01');
    aliceViewer.close();

    aliceDash.close();
    aliceCam1.close();
    aliceCam2.close();
    bobCam1.close();

    // 4. Persistence across server restarts
    serverProc.kill();
    await new Promise((r) => setTimeout(r, 300));
    serverProc = await startServerProcess(port, storeFile);

    const meRes = await fetch(`http://127.0.0.1:${port}/api/auth/me`, {
      headers: { Authorization: `Bearer ${userA.token}` },
    });
    assert.strictEqual(meRes.status, 200);
    const meJson = await meRes.json();
    assert.strictEqual(meJson.user.username, 'alice');
    assert.strictEqual(meJson.diagnostics.persistent, false);
    assert.strictEqual(meJson.diagnostics.hasTurn, true);

    const devRes = await fetch(`http://127.0.0.1:${port}/api/devices`, {
      headers: { Authorization: `Bearer ${userA.token}` },
    });
    assert.strictEqual(devRes.status, 200);
    const devJson = await devRes.json();
    assert.strictEqual(devJson.devices.length, 2);
    assert.strictEqual(devJson.devices[0].online, false);

    // Reconnecting phone marks device online again permanently
    const reconnectCam = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => reconnectCam.once('open', r));
    const regAgain = waitForMessage(reconnectCam, (m) => m.type === 'registered');
    reconnectCam.send(
      JSON.stringify({
        type: 'register_camera',
        authToken: userA.token,
        deviceId: 'dev_alice_01',
        roomId: 'dev-alice-01',
        deviceName: 'Alice Kitchen',
        cameraSecret: 'secret-alice-1',
      })
    );
    await regAgain;

    // Broadcast updated status and verify viewer receives cached latestStatus + /api/devices reflects it
    reconnectCam.send(
      JSON.stringify({
        type: 'control',
        payload: {
          action: 'status',
          quality: 'hd_720',
          orientationMode: 'portrait',
          exposureIndex: 2,
          talkbackSupported: true,
        },
      })
    );
    await new Promise((r) => setTimeout(r, 150));

    const devResAfter = await fetch(`http://127.0.0.1:${port}/api/devices`, {
      headers: { Authorization: `Bearer ${userA.token}` },
    });
    const devAfterJson = await devResAfter.json();
    const kitchen = devAfterJson.devices.find((d) => d.deviceId === 'dev_alice_01');
    assert.strictEqual(kitchen.online, true);
    assert.strictEqual(kitchen.quality, 'hd_720');
    assert.strictEqual(kitchen.orientationMode, 'portrait');
    assert.strictEqual(kitchen.exposure, 2);
    assert.strictEqual(kitchen.talkbackSupported, true);

    const statusViewer = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => statusViewer.once('open', r));
    const joinedWithStatus = waitForMessage(statusViewer, (m) => m.type === 'joined');
    statusViewer.send(
      JSON.stringify({
        type: 'join_viewer',
        roomId: 'dev-alice-01',
        authToken: userA.token,
      })
    );
    const joinedPayload = await joinedWithStatus;
    assert.strictEqual(joinedPayload.latestStatus.quality, 'hd_720');
    assert.strictEqual(joinedPayload.latestStatus.orientationMode, 'portrait');
    statusViewer.close();

    // 5. Pairing code / QR enrollment, device-scoped isolation, and unlink revocation
    const createPairRes = await fetch(`http://127.0.0.1:${port}/api/pairing/create`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${userA.token}`,
      },
      body: JSON.stringify({}),
    });
    assert.strictEqual(createPairRes.status, 201);
    const pairCreated = await createPairRes.json();
    assert.match(pairCreated.code, /^\d{6}$/);
    assert.strictEqual(pairCreated.username, 'alice');
    assert.ok(pairCreated.expiresAt > Date.now());
    assert.ok(pairCreated.pairUrl.includes(`/pair/${pairCreated.code}`));
    assert.ok(pairCreated.deepLink.includes(`code=${pairCreated.code}`));
    assert.ok(pairCreated.qrDataUrl.startsWith('data:image/png;base64,'));

    const pairPageRes = await fetch(`http://127.0.0.1:${port}/pair/${pairCreated.code}`);
    assert.strictEqual(pairPageRes.status, 200);

    const previewRes = await fetch(
      `http://127.0.0.1:${port}/api/pairing/preview?code=${pairCreated.code}`
    );
    assert.strictEqual(previewRes.status, 200);
    const previewJson = await previewRes.json();
    assert.strictEqual(previewJson.valid, true);
    assert.strictEqual(previewJson.ownerUsername, 'alice');

    const claimRes = await fetch(`http://127.0.0.1:${port}/api/pairing/claim`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        code: pairCreated.code,
        deviceName: 'Client Phone X',
      }),
    });
    assert.strictEqual(claimRes.status, 201);
    const claimed = await claimRes.json();
    assert.strictEqual(claimed.tokenScope, 'device');
    assert.strictEqual(claimed.deviceName, 'Client Phone X');
    assert.strictEqual(claimed.ownerUsername, 'alice');
    assert.ok(claimed.token);
    assert.ok(claimed.deviceId);
    assert.ok(claimed.roomId);

    // Single-use: claiming the same pairing code a second time must fail
    const secondClaimRes = await fetch(`http://127.0.0.1:${port}/api/pairing/claim`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        code: pairCreated.code,
        deviceName: 'Client Phone Duplicate',
      }),
    });
    assert.strictEqual(secondClaimRes.status, 404);

    // Security isolation: device-scoped token must not access owner endpoints or other rooms
    const devListWithDeviceToken = await fetch(`http://127.0.0.1:${port}/api/devices`, {
      headers: { Authorization: `Bearer ${claimed.token}` },
    });
    assert.strictEqual(devListWithDeviceToken.status, 401);

    const isolatedWs = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => isolatedWs.once('open', r));

    const dashErrPromise = waitForMessage(isolatedWs, (m) => m.type === 'dashboard_auth_error');
    isolatedWs.send(
      JSON.stringify({
        type: 'subscribe_dashboard',
        authToken: claimed.token,
      })
    );
    await dashErrPromise;

    const roomErrPromise = waitForMessage(isolatedWs, (m) => m.type === 'room_error');
    isolatedWs.send(
      JSON.stringify({
        type: 'join_viewer',
        roomId: 'dev-alice-01',
        authToken: claimed.token,
      })
    );
    const roomErr = await roomErrPromise;
    assert.strictEqual(roomErr.code, 'ACCOUNT_PRIVATE');
    isolatedWs.close();
    reconnectCam.close();

    // Paired camera connects with assigned device token, deviceId, and roomId
    const ownerDashWs = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => ownerDashWs.once('open', r));
    const initialSnapPromise = waitForMessage(ownerDashWs, (m) => m.type === 'devices_snapshot');
    ownerDashWs.send(
      JSON.stringify({
        type: 'subscribe_dashboard',
        authToken: userA.token,
      })
    );
    await initialSnapPromise;

    const pairedOnlineSnapPromise = waitForMessage(
      ownerDashWs,
      (m) =>
        m.type === 'devices_snapshot' &&
        Array.isArray(m.devices) &&
        m.devices.some((d) => d.deviceId === claimed.deviceId && d.online === true)
    );

    const pairedCamWs = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => pairedCamWs.once('open', r));
    const pairedRegPromise = waitForMessage(pairedCamWs, (m) => m.type === 'registered');
    pairedCamWs.send(
      JSON.stringify({
        type: 'register_camera',
        cameraSecret: 'paired-secret-1234',
        authToken: claimed.token,
        deviceId: claimed.deviceId,
        roomId: claimed.roomId,
        deviceName: claimed.deviceName,
        pinRequired: false,
      })
    );
    const pairedReg = await pairedRegPromise;
    assert.strictEqual(pairedReg.roomId, claimed.roomId);

    const pairedSnap = await pairedOnlineSnapPromise;
    const pairedEntry = pairedSnap.devices.find((d) => d.deviceId === claimed.deviceId);
    assert.ok(pairedEntry);
    assert.strictEqual(pairedEntry.online, true);
    assert.strictEqual(pairedEntry.deviceName, 'Client Phone X');

    // Owner joins the paired camera room without PIN
    const ownerViewerWs = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => ownerViewerWs.once('open', r));
    const ownerJoinedPromise = waitForMessage(ownerViewerWs, (m) => m.type === 'joined');
    ownerViewerWs.send(
      JSON.stringify({
        type: 'join_viewer',
        roomId: claimed.roomId,
        authToken: userA.token,
      })
    );
    const ownerJoined = await ownerJoinedPromise;
    assert.strictEqual(ownerJoined.roomId, claimed.roomId);
    ownerViewerWs.close();

    // 6. Real-time DM chat, snapshot sharing, and device-scoped chat isolation
    const deviceChatWs = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => deviceChatWs.once('open', r));
    const initialHistoryPromise = waitForMessage(deviceChatWs, (m) => m.type === 'chat_history');
    deviceChatWs.send(
      JSON.stringify({
        type: 'subscribe_device_chat',
        authToken: claimed.token,
        deviceId: claimed.deviceId,
      })
    );
    const initialHistory = await initialHistoryPromise;
    assert.strictEqual(initialHistory.deviceId, claimed.deviceId);
    assert.strictEqual(initialHistory.ownerUsername, 'alice');
    assert.deepStrictEqual(initialHistory.messages, []);

    const ownerMsgOnDeviceChatPromise = waitForMessage(
      deviceChatWs,
      (m) => m.type === 'chat_message' && m.message?.text === 'Hey from web DM!'
    );
    const ownerMsgOnCamPromise = waitForMessage(
      pairedCamWs,
      (m) => m.type === 'chat_message' && m.message?.text === 'Hey from web DM!'
    );
    ownerDashWs.send(
      JSON.stringify({
        type: 'send_chat',
        deviceId: claimed.deviceId,
        kind: 'text',
        text: 'Hey from web DM!',
      })
    );
    const [devChatMsg, camChatMsg] = await Promise.all([
      ownerMsgOnDeviceChatPromise,
      ownerMsgOnCamPromise,
    ]);
    assert.strictEqual(devChatMsg.message.senderRole, 'owner');
    assert.strictEqual(camChatMsg.message.senderRole, 'owner');

    const ownerSnapPushPromise = waitForMessage(
      ownerDashWs,
      (m) => m.type === 'chat_message' && m.message?.kind === 'snapshot'
    );
    const snapRes = await fetch(
      `http://127.0.0.1:${port}/api/chat/${encodeURIComponent(claimed.deviceId)}`,
      {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${claimed.token}`,
        },
        body: JSON.stringify({
          kind: 'snapshot',
          text: 'Front porch view',
          imageDataUrl: 'data:image/jpeg;base64,/9j/4AAQSkZJRg==',
        }),
      }
    );
    assert.strictEqual(snapRes.status, 201);
    const snapPush = await ownerSnapPushPromise;
    assert.strictEqual(snapPush.message.senderRole, 'device');
    assert.strictEqual(snapPush.message.text, 'Front porch view');

    // Cross-device chat isolation check
    const crossReadRes = await fetch(`http://127.0.0.1:${port}/api/chat/dev-alice-01`, {
      headers: { Authorization: `Bearer ${claimed.token}` },
    });
    assert.strictEqual(crossReadRes.status, 401);

    const badSnapRes = await fetch(
      `http://127.0.0.1:${port}/api/chat/${encodeURIComponent(claimed.deviceId)}`,
      {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${claimed.token}`,
        },
        body: JSON.stringify({
          kind: 'snapshot',
          imageDataUrl: 'javascript:alert(1)',
        }),
      }
    );
    assert.strictEqual(badSnapRes.status, 400);

    const ownerHistoryRes = await fetch(
      `http://127.0.0.1:${port}/api/chat/${encodeURIComponent(claimed.deviceId)}`,
      {
        headers: { Authorization: `Bearer ${userA.token}` },
      }
    );
    assert.strictEqual(ownerHistoryRes.status, 200);
    const ownerHistoryJson = await ownerHistoryRes.json();
    assert.strictEqual(ownerHistoryJson.messages.length, 2);
    assert.strictEqual(ownerHistoryJson.messages[0].text, 'Hey from web DM!');
    assert.strictEqual(ownerHistoryJson.messages[1].kind, 'snapshot');

    // Unlink paired device as owner -> closes active camera & chat sockets & revokes device token
    const pairedClosedPromise = new Promise((resolve) => {
      pairedCamWs.once('close', resolve);
    });
    const chatClosedPromise = new Promise((resolve) => {
      deviceChatWs.once('close', resolve);
    });
    const deleteRes = await fetch(
      `http://127.0.0.1:${port}/api/devices/${encodeURIComponent(claimed.deviceId)}`,
      {
        method: 'DELETE',
        headers: { Authorization: `Bearer ${userA.token}` },
      }
    );
    assert.strictEqual(deleteRes.status, 200);
    await Promise.all([pairedClosedPromise, chatClosedPromise]);

    const revokedChatRes = await fetch(
      `http://127.0.0.1:${port}/api/chat/${encodeURIComponent(claimed.deviceId)}`,
      {
        headers: { Authorization: `Bearer ${claimed.token}` },
      }
    );
    assert.strictEqual(revokedChatRes.status, 401);

    const revokedCamWs = new WebSocket(`ws://127.0.0.1:${port}/ws`);
    await new Promise((r) => revokedCamWs.once('open', r));
    const revokedErrPromise = waitForMessage(revokedCamWs, (m) => m.type === 'error');
    revokedCamWs.send(
      JSON.stringify({
        type: 'register_camera',
        cameraSecret: 'paired-secret-1234',
        authToken: claimed.token,
        deviceId: claimed.deviceId,
        roomId: claimed.roomId,
        deviceName: claimed.deviceName,
      })
    );
    const revokedErr = await revokedErrPromise;
    assert.strictEqual(revokedErr.code, 'AUTH_INVALID');
    revokedCamWs.close();
    ownerDashWs.close();

    console.log('ALL SIGNALING TESTS PASSED');
  } finally {
    serverProc.kill();
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
