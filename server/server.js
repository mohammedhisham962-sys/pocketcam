const crypto = require('crypto');
const fs = require('fs');
const http = require('http');
const path = require('path');
const express = require('express');
const QRCode = require('qrcode');
const { WebSocketServer, WebSocket } = require('ws');
const { createStore } = require('./db');

loadDotEnvIfPresent(path.join(__dirname, '.env'));

const PORT = Number(process.env.PORT || 3000);
const ROOM_ID_REGEX = /^[a-zA-Z0-9_-]{3,48}$/;
const DEVICE_ID_REGEX = /^[a-zA-Z0-9_-]{6,64}$/;
const MAX_PIN_ATTEMPTS = 5;
const PIN_WINDOW_MS = 60_000;
const HEARTBEAT_INTERVAL_MS = 25_000;
const TOKEN_MAX_AGE_MS = 365 * 24 * 60 * 60 * 1000;

const store = createStore();
let storageMode = 'json';

const app = express();
app.disable('x-powered-by');
app.use(express.json({ limit: '512kb' }));
app.use(express.static(path.join(__dirname, 'public')));

function loadDotEnvIfPresent(envPath) {
  if (!fs.existsSync(envPath)) return;
  const lines = fs.readFileSync(envPath, 'utf8').split(/\r?\n/);
  for (const rawLine of lines) {
    const line = rawLine.trim();
    if (!line || line.startsWith('#')) continue;
    const eqIndex = line.indexOf('=');
    if (eqIndex <= 0) continue;
    const key = line.slice(0, eqIndex).trim();
    const val = line.slice(eqIndex + 1).trim();
    if (!(key in process.env)) {
      process.env[key] = val;
    }
  }
}

function normalizeIceUrl(rawUrl, defaultScheme) {
  const cleaned = String(rawUrl || '')
    .trim()
    .replace(/^['"]|['"]$/g, '');
  if (!cleaned) return '';
  if (/^(stun|stuns|turn|turns):/i.test(cleaned)) {
    return cleaned;
  }
  return `${defaultScheme}:${cleaned}`;
}

function buildIceServers() {
  const stunRaw =
    process.env.STUN_URLS ||
    'stun:stun.l.google.com:19302,stun:stun1.l.google.com:19302,stun:stun.cloudflare.com:3478';
  const stunUrls = stunRaw
    .split(/[\s,]+/)
    .map((s) => normalizeIceUrl(s, 'stun'))
    .filter(Boolean);

  const iceServers = [];
  if (stunUrls.length > 0) {
    iceServers.push({ urls: stunUrls });
  }

  const turnRaw = (process.env.TURN_URLS || '').trim();
  if (turnRaw) {
    const turnUrls = turnRaw
      .split(/[\s,]+/)
      .map((s) => normalizeIceUrl(s, 'turn'))
      .filter(Boolean);
    if (turnUrls.length > 0) {
      const turnServer = { urls: turnUrls };
      if (process.env.TURN_USERNAME) {
        turnServer.username = process.env.TURN_USERNAME.trim();
      }
      if (process.env.TURN_CREDENTIAL) {
        turnServer.credential = process.env.TURN_CREDENTIAL.trim();
      }
      iceServers.push(turnServer);
    }
  }

  return iceServers;
}

let cachedMeteredTurn = { expiresAt: 0, servers: [] };

async function fetchDynamicTurnServers() {
  const explicitUrl = (process.env.METERED_TURN_URL || '').trim();
  const appName = (process.env.METERED_APP_NAME || '').trim();
  const apiKey = (process.env.METERED_API_KEY || '').trim();
  const targetUrl = explicitUrl || (appName && apiKey ? `https://${appName}.metered.live/api/v1/turn/credentials?apiKey=${encodeURIComponent(apiKey)}` : '');
  if (!targetUrl) return [];

  if (Date.now() < cachedMeteredTurn.expiresAt && cachedMeteredTurn.servers.length > 0) {
    return cachedMeteredTurn.servers;
  }

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 3500);
  try {
    const res = await fetch(targetUrl, { signal: controller.signal });
    if (!res.ok) return cachedMeteredTurn.servers;
    const list = await res.json();
    if (!Array.isArray(list)) return [];
    const normalized = list
      .filter((entry) => entry && entry.urls)
      .map((entry) => {
        const item = { urls: entry.urls };
        if (entry.username) item.username = entry.username;
        if (entry.credential) item.credential = entry.credential;
        return item;
      });
    cachedMeteredTurn = {
      expiresAt: Date.now() + 10 * 60 * 1000,
      servers: normalized,
    };
    return normalized;
  } catch {
    return cachedMeteredTurn.servers;
  } finally {
    clearTimeout(timer);
  }
}

async function buildIceServersAsync() {
  const base = buildIceServers();
  const dynamicTurn = await fetchDynamicTurnServers();
  return dynamicTurn.length > 0 ? [...base, ...dynamicTurn] : base;
}

function hasTurnServer(iceServers) {
  return iceServers.some((srv) => {
    const urls = Array.isArray(srv.urls) ? srv.urls : [srv.urls];
    return urls.some((u) => /^turns?:/i.test(String(u || '')));
  });
}

function getDiagnostics(iceServers) {
  return {
    storageMode,
    persistent: storageMode === 'postgres',
    hasTurn: hasTurnServer(iceServers),
    activeRooms: rooms.size,
    uptimeSeconds: Math.floor(process.uptime()),
  };
}

function hashesEqual(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const bufA = Buffer.from(a, 'utf8');
  const bufB = Buffer.from(b, 'utf8');
  if (bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}

function signAuthToken(user) {
  const payloadObj = {
    uid: user.id,
    usr: user.username,
    scope: 'account',
    iat: Date.now(),
  };
  const payloadB64 = Buffer.from(JSON.stringify(payloadObj), 'utf8').toString('base64url');
  const sig = crypto
    .createHmac('sha256', store.getAuthSecret())
    .update(payloadB64)
    .digest('base64url');
  return `${payloadB64}.${sig}`;
}

function signDeviceToken(user, deviceId, roomId) {
  const payloadObj = {
    uid: user.id,
    usr: user.username,
    scope: 'device',
    did: deviceId,
    rid: roomId,
    iat: Date.now(),
  };
  const payloadB64 = Buffer.from(JSON.stringify(payloadObj), 'utf8').toString('base64url');
  const sig = crypto
    .createHmac('sha256', store.getAuthSecret())
    .update(payloadB64)
    .digest('base64url');
  return `${payloadB64}.${sig}`;
}

async function verifyTokenDetails(token) {
  if (typeof token !== 'string' || !token.includes('.')) return null;
  const parts = token.trim().split('.');
  if (parts.length !== 2) return null;
  const [payloadB64, sig] = parts;
  const expectedSig = crypto
    .createHmac('sha256', store.getAuthSecret())
    .update(payloadB64)
    .digest('base64url');
  if (!hashesEqual(sig, expectedSig)) return null;

  let payload;
  try {
    payload = JSON.parse(Buffer.from(payloadB64, 'base64url').toString('utf8'));
  } catch {
    return null;
  }
  if (!payload || typeof payload.uid !== 'string') return null;
  if (typeof payload.iat !== 'number' || Date.now() - payload.iat > TOKEN_MAX_AGE_MS) {
    return null;
  }
  const user = await store.getUserById(payload.uid);
  if (!user) return null;
  return {
    user,
    scope: payload.scope === 'device' ? 'device' : 'account',
    deviceId: typeof payload.did === 'string' ? payload.did : null,
    roomId: typeof payload.rid === 'string' ? payload.rid : null,
  };
}

async function verifyAuthToken(token) {
  const details = await verifyTokenDetails(token);
  if (!details || details.scope === 'device') return null;
  return details.user;
}

async function verifyCameraAuthToken(token) {
  return verifyTokenDetails(token);
}

async function generateUniqueRoomId() {
  const alphabet = 'abcdefghjkmnpqrstuvwxyz23456789';
  for (let attempt = 0; attempt < 16; attempt++) {
    let suffix = '';
    for (let i = 0; i < 6; i++) {
      suffix += alphabet[crypto.randomInt(0, alphabet.length)];
    }
    const candidate = `cam-${suffix}`;
    const taken = rooms.has(candidate) || (await store.isRoomIdTaken(candidate));
    if (!taken) return candidate;
  }
  return `cam-${crypto.randomBytes(5).toString('hex')}`;
}

async function requireAuth(req, res, next) {
  const header = req.headers.authorization || '';
  const token = header.startsWith('Bearer ') ? header.slice(7).trim() : '';
  const user = await verifyAuthToken(token);
  if (!user) {
    res.status(401).json({ error: 'Unauthorized. Please sign in.' });
    return;
  }
  req.user = user;
  next();
}

/**
 * rooms: Map<string, {
 *   roomId: string,
 *   cameraWs: WebSocket,
 *   cameraSecret: string,
 *   pinHash: string,
 *   deviceName: string,
 *   ownerUserId: string | null,
 *   deviceId: string | null,
 *   latestStatus: object | null,
 *   viewers: Map<string, WebSocket>
 * }>
 */
const rooms = new Map();

/**
 * dashboardSockets: Map<string, Set<WebSocket>> keyed by ownerUserId
 */
const dashboardSockets = new Map();

/**
 * deviceChatSockets: Map<string, Set<WebSocket>> keyed by deviceId
 */
const deviceChatSockets = new Map();

/**
 * failedAuthAttempts: Map<string, { count: number, resetAt: number }>
 */
const failedAuthAttempts = new Map();

const CHAT_IMAGE_DATA_URL_REGEX = /^data:image\/(jpeg|jpg|png|webp);base64,[A-Za-z0-9+/=]+$/i;
const MAX_CHAT_IMAGE_CHARS = 420_000;

async function getMergedDevicesForUser(userId) {
  const [saved, chatSummaries] = await Promise.all([
    store.listDevicesForUser(userId),
    store.getLatestChatSummariesForUser(userId),
  ]);
  return saved.map((dev) => {
    const activeRoom = rooms.get(dev.roomId);
    const online =
      Boolean(activeRoom) &&
      activeRoom.ownerUserId === userId &&
      activeRoom.cameraWs.readyState === WebSocket.OPEN;
    const st = online ? activeRoom.latestStatus || {} : {};
    return {
      deviceId: dev.deviceId,
      roomId: dev.roomId,
      deviceName: online ? activeRoom.deviceName : dev.deviceName,
      online,
      source: st.source || 'camera',
      lens: st.lens || 'back',
      torchEnabled: Boolean(st.torchEnabled),
      hasFlash: Boolean(st.hasFlash),
      micEnabled: st.micEnabled !== false,
      quality: st.quality || 'fhd_1080',
      exposure:
        typeof st.exposureIndex === 'number'
          ? st.exposureIndex
          : typeof st.exposure === 'number'
            ? st.exposure
            : 0,
      orientationMode: st.orientationMode || 'auto',
      talkbackSupported: Boolean(st.talkbackSupported),
      batteryLevel: typeof st.batteryLevel === 'number' ? st.batteryLevel : -1,
      isCharging: Boolean(st.isCharging),
      viewerCount: online ? activeRoom.viewers.size : 0,
      lastSeenAt: online ? Date.now() : dev.lastSeenAt,
      lastMessage: chatSummaries[dev.deviceId] || null,
    };
  });
}

async function notifyUserDashboards(userId) {
  if (!userId) return;
  const subs = dashboardSockets.get(userId);
  if (!subs || subs.size === 0) return;
  const [devices, iceServers] = await Promise.all([
    getMergedDevicesForUser(userId),
    buildIceServersAsync(),
  ]);
  const diagnostics = getDiagnostics(iceServers);
  for (const ws of subs) {
    safeSend(ws, { type: 'devices_snapshot', devices, diagnostics });
  }
}

function broadcastChatMessage(message) {
  if (!message) return;
  const payload = { type: 'chat_message', message };

  const dashSubs = dashboardSockets.get(message.userId);
  if (dashSubs) {
    for (const ws of dashSubs) {
      safeSend(ws, payload);
    }
  }

  const chatSubs = deviceChatSockets.get(message.deviceId);
  if (chatSubs) {
    for (const ws of chatSubs) {
      safeSend(ws, payload);
    }
  }

  for (const room of rooms.values()) {
    if (room.ownerUserId === message.userId && room.deviceId === message.deviceId) {
      safeSend(room.cameraWs, payload);
    }
  }
}

async function resolveAuthorizedChatThread(token, targetDeviceId) {
  const details = await verifyCameraAuthToken(token);
  if (!details) return null;
  const cleanDeviceId = String(targetDeviceId || '').trim();
  if (!DEVICE_ID_REGEX.test(cleanDeviceId)) return null;
  const device = await store.getDeviceById(cleanDeviceId);
  if (!device || device.userId !== details.user.id) return null;
  if (details.scope === 'device' && details.deviceId !== device.deviceId) {
    return null;
  }
  return { user: details.user, scope: details.scope, device };
}

async function persistAndBroadcastChatMessage({ user, scope, device, payload }) {
  const kind = payload?.kind === 'snapshot' ? 'snapshot' : 'text';
  const text = String(payload?.text || '').trim().slice(0, 2000);
  const imageDataUrl = kind === 'snapshot' ? String(payload?.imageDataUrl || '').trim() : '';

  if (kind === 'text' && !text) {
    const err = new Error('Message text is required.');
    err.statusCode = 400;
    throw err;
  }
  if (kind === 'snapshot') {
    if (
      !imageDataUrl ||
      imageDataUrl.length > MAX_CHAT_IMAGE_CHARS ||
      !CHAT_IMAGE_DATA_URL_REGEX.test(imageDataUrl)
    ) {
      const err = new Error('Snapshot must be a valid JPEG/PNG/WebP image under 400 KB.');
      err.statusCode = 400;
      throw err;
    }
  }

  let senderRole = 'owner';
  let senderName = user.username;
  if (scope === 'device' || payload?.senderRole === 'device') {
    senderRole = 'device';
    senderName = device.deviceName || 'Android Camera';
  }

  const saved = await store.addChatMessage({
    userId: user.id,
    deviceId: device.deviceId,
    roomId: device.roomId,
    senderRole,
    senderName,
    kind,
    text,
    imageDataUrl,
  });

  broadcastChatMessage(saved);
  notifyUserDashboards(user.id).catch(() => {});
  return saved;
}

app.post('/api/auth/register', async (req, res) => {
  try {
    const { username, password } = req.body || {};
    const user = await store.createUser(username, password);
    const token = signAuthToken(user);
    res.status(201).json({ token, user: { id: user.id, username: user.username } });
  } catch (err) {
    const status = err.code === 'USER_EXISTS' ? 409 : 400;
    res.status(status).json({ error: err.message || 'Registration failed.' });
  }
});

app.post('/api/auth/login', async (req, res) => {
  try {
    const { username, password } = req.body || {};
    const user = await store.authenticateUser(username, password);
    if (!user) {
      res.status(401).json({ error: 'Invalid username or password.' });
      return;
    }
    const token = signAuthToken(user);
    res.json({ token, user: { id: user.id, username: user.username } });
  } catch (err) {
    res.status(500).json({ error: 'Login failed.' });
  }
});

app.get('/api/auth/me', requireAuth, async (req, res) => {
  const iceServers = await buildIceServersAsync();
  res.json({
    user: { id: req.user.id, username: req.user.username },
    diagnostics: getDiagnostics(iceServers),
  });
});

app.get('/api/devices', requireAuth, async (req, res) => {
  try {
    const [devices, iceServers] = await Promise.all([
      getMergedDevicesForUser(req.user.id),
      buildIceServersAsync(),
    ]);
    res.json({ devices, diagnostics: getDiagnostics(iceServers) });
  } catch {
    res.status(500).json({ error: 'Failed to load devices.' });
  }
});

app.post('/api/devices/register', requireAuth, async (req, res) => {
  try {
    const deviceId = String(req.body?.deviceId || '').trim();
    if (!DEVICE_ID_REGEX.test(deviceId)) {
      res.status(400).json({ error: 'Valid deviceId is required.' });
      return;
    }
    const existing = await store.getDeviceById(deviceId);
    if (existing && existing.userId !== req.user.id) {
      res.status(409).json({ error: 'Device ID belongs to another account.' });
      return;
    }
    let roomId = String(req.body?.roomId || existing?.roomId || '').trim();
    if (!ROOM_ID_REGEX.test(roomId)) {
      roomId = await generateUniqueRoomId();
    }
    const rawName = String(req.body?.deviceName || existing?.deviceName || 'Android Camera').trim();
    const deviceName = rawName.slice(0, 64) || 'Android Camera';
    const device = await store.upsertDevice({
      deviceId,
      userId: req.user.id,
      roomId,
      deviceName,
    });
    await notifyUserDashboards(req.user.id);
    res.status(201).json({ device, ownerUsername: req.user.username });
  } catch (err) {
    const status = err.code === 'DEVICE_OWNED_BY_OTHER' ? 409 : 400;
    res.status(status).json({ error: err.message || 'Failed to register device.' });
  }
});

app.delete('/api/devices/:deviceId', requireAuth, async (req, res) => {
  try {
    const deviceId = String(req.params.deviceId || '').trim();
    const removed = await store.deleteDeviceForUser(deviceId, req.user.id);
    if (!removed) {
      res.status(404).json({ error: 'Device not found.' });
      return;
    }
    // Disconnect active room and chat sockets for this device
    for (const room of rooms.values()) {
      if (room.ownerUserId === req.user.id && room.deviceId === deviceId) {
        if (room.cameraWs.readyState === WebSocket.OPEN) {
          room.cameraWs.close(4001, 'Device removed from account');
        }
      }
    }
    const chatSubs = deviceChatSockets.get(deviceId);
    if (chatSubs) {
      for (const chatWs of chatSubs) {
        if (chatWs.readyState === WebSocket.OPEN) {
          chatWs.close(4001, 'Device removed from account');
        }
      }
      deviceChatSockets.delete(deviceId);
    }
    await notifyUserDashboards(req.user.id);
    res.json({ ok: true });
  } catch {
    res.status(500).json({ error: 'Failed to delete device.' });
  }
});

app.get('/api/chat/:deviceId', async (req, res) => {
  try {
    const header = req.headers.authorization || '';
    const token = header.startsWith('Bearer ') ? header.slice(7).trim() : '';
    const thread = await resolveAuthorizedChatThread(token, req.params.deviceId);
    if (!thread) {
      res.status(401).json({ error: 'Unauthorized or device not linked.' });
      return;
    }
    const limit = Number(req.query.limit || 80);
    const messages = await store.listChatMessages(thread.user.id, thread.device.deviceId, limit);
    res.json({
      device: {
        deviceId: thread.device.deviceId,
        roomId: thread.device.roomId,
        deviceName: thread.device.deviceName,
        ownerUsername: thread.user.username,
      },
      messages,
    });
  } catch {
    res.status(500).json({ error: 'Failed to load messages.' });
  }
});

app.post('/api/chat/:deviceId', async (req, res) => {
  try {
    const header = req.headers.authorization || '';
    const token = header.startsWith('Bearer ') ? header.slice(7).trim() : '';
    const thread = await resolveAuthorizedChatThread(token, req.params.deviceId);
    if (!thread) {
      res.status(401).json({ error: 'Unauthorized or device not linked.' });
      return;
    }
    const saved = await persistAndBroadcastChatMessage({
      user: thread.user,
      scope: thread.scope,
      device: thread.device,
      payload: req.body || {},
    });
    res.status(201).json({ message: saved });
  } catch (err) {
    const status = err.statusCode || 500;
    res.status(status).json({ error: err.message || 'Failed to send message.' });
  }
});

function resolveServerOrigin(req) {
  const proto = req.headers['x-forwarded-proto']?.split(',')[0]?.trim() || req.protocol || 'https';
  const host = req.headers['x-forwarded-host']?.split(',')[0]?.trim() || req.get('host') || '';
  return host ? `${proto}://${host}` : '';
}

app.post('/api/pairing/create', requireAuth, async (req, res) => {
  try {
    const ttlMinutesRaw = Number(req.body?.ttlMinutes ?? 15);
    const ttlMinutes = Number.isFinite(ttlMinutesRaw)
      ? Math.max(1, Math.min(1440, Math.round(ttlMinutesRaw)))
      : 15;
    const entry = await store.createPairingCode(req.user.id, ttlMinutes * 60 * 1000);
    const origin = resolveServerOrigin(req);
    const pairUrl = origin ? `${origin}/pair/${entry.code}` : `/pair/${entry.code}`;
    const deepLink = `pocketcam://pair?server=${encodeURIComponent(origin)}&code=${entry.code}`;
    const qrPayload = origin ? pairUrl : deepLink;
    const qrDataUrl = await QRCode.toDataURL(qrPayload, {
      width: 240,
      margin: 1,
      color: { dark: '#0b0f17', light: '#ffffff' },
    });
    res.status(201).json({
      code: entry.code,
      expiresAt: entry.expiresAt,
      username: req.user.username,
      pairUrl,
      deepLink,
      qrDataUrl,
    });
  } catch {
    res.status(500).json({ error: 'Failed to create pairing code.' });
  }
});

app.get('/api/pairing/preview', async (req, res) => {
  const clientIp = req.headers['x-forwarded-for']?.split(',')[0]?.trim() || req.socket?.remoteAddress || 'unknown';
  const rateKey = `pair:${clientIp}`;
  if (isRateLimited(rateKey)) {
    res.status(429).json({ error: 'Too many pairing attempts. Wait 60 seconds and try again.' });
    return;
  }
  try {
    const code = String(req.query.code || '').trim();
    const entry = await store.previewPairingCode(code);
    if (!entry) {
      recordFailedAttempt(rateKey);
      res.status(404).json({ error: 'Pairing code is invalid or expired.' });
      return;
    }
    const owner = await store.getUserById(entry.userId);
    if (!owner) {
      res.status(404).json({ error: 'Workspace owner no longer exists.' });
      return;
    }
    res.json({
      valid: true,
      code: entry.code,
      ownerUsername: owner.username,
      expiresAt: entry.expiresAt,
    });
  } catch {
    res.status(500).json({ error: 'Failed to validate pairing code.' });
  }
});

app.post('/api/pairing/claim', async (req, res) => {
  const clientIp = req.headers['x-forwarded-for']?.split(',')[0]?.trim() || req.socket?.remoteAddress || 'unknown';
  const rateKey = `pair:${clientIp}`;
  if (isRateLimited(rateKey)) {
    res.status(429).json({ error: 'Too many pairing attempts. Wait 60 seconds and try again.' });
    return;
  }
  try {
    const code = String(req.body?.code || '').trim();
    const rawName = String(req.body?.deviceName || 'Android Camera').trim();
    const deviceName = rawName.slice(0, 64) || 'Android Camera';

    const claimed = await store.claimPairingCode(code);
    if (!claimed) {
      recordFailedAttempt(rateKey);
      res.status(404).json({ error: 'Pairing code is invalid, expired, or already used.' });
      return;
    }

    const owner = await store.getUserById(claimed.userId);
    if (!owner) {
      res.status(404).json({ error: 'Workspace account not found.' });
      return;
    }

    failedAuthAttempts.delete(rateKey);
    const deviceId = `dev_${crypto.randomBytes(6).toString('hex')}`;
    const roomId = await generateUniqueRoomId();
    await store.upsertDevice({
      deviceId,
      userId: owner.id,
      roomId,
      deviceName,
    });

    const token = signDeviceToken(owner, deviceId, roomId);
    await notifyUserDashboards(owner.id);

    res.status(201).json({
      token,
      tokenScope: 'device',
      deviceId,
      roomId,
      deviceName,
      ownerUsername: owner.username,
    });
  } catch {
    res.status(500).json({ error: 'Failed to claim pairing code.' });
  }
});

app.get(['/pair', '/pair/:code'], (req, res) => {
  const rawCode = String(req.params.code || req.query.code || '').replace(/\D/g, '').slice(0, 6);
  const safeCode = /^\d{6}$/.test(rawCode) ? rawCode : '';
  const serverUrl = resolveServerOrigin(req);
  const deepLink = safeCode
    ? `pocketcam://pair?server=${encodeURIComponent(serverUrl)}&code=${encodeURIComponent(safeCode)}`
    : `pocketcam://pair?server=${encodeURIComponent(serverUrl)}`;

  res.type('html').send(`<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>PocketCam — Pair Device</title>
<style>
  body { margin:0; font-family: system-ui, sans-serif; background:#0b0f17; color:#f3f6fc; display:grid; place-items:center; min-height:100dvh; padding:20px; }
  .box { max-width:380px; width:100%; background:#131a26; border:1px solid rgba(255,255,255,0.1); border-radius:16px; padding:24px; text-align:center; }
  .code { font-size:2rem; font-weight:800; letter-spacing:0.25em; background:#1b2434; padding:12px 16px; border-radius:12px; margin:16px 0; color:#60a5fa; }
  a.btn { display:block; text-decoration:none; background:#3b82f6; color:#fff; font-weight:700; padding:13px 16px; border-radius:10px; margin-top:12px; }
  p { color:#93a1b8; font-size:0.9rem; line-height:1.45; }
</style>
</head>
<body>
  <div class="box">
    <h2>Pair Phone with PocketCam</h2>
    <p>Open PocketCam on this Android phone, approve camera &amp; mic access, and link using this pairing code:</p>
    ${safeCode ? `<div class="code">${safeCode}</div>` : '<p>Ask the dashboard owner for a 6-digit Pairing Code.</p>'}
    <a class="btn" href="${deepLink}">Open PocketCam App</a>
  </div>
</body>
</html>`);
});

app.get('/health', async (_req, res) => {
  const iceServers = await buildIceServersAsync();
  res.json({
    ok: true,
    storage: storageMode,
    persistent: storageMode === 'postgres',
    hasTurn: hasTurnServer(iceServers),
    activeRooms: rooms.size,
    uptimeSeconds: Math.floor(process.uptime()),
  });
});

app.get('/api/ice-config', async (_req, res) => {
  const iceServers = await buildIceServersAsync();
  res.json({ iceServers, hasTurn: hasTurnServer(iceServers) });
});

app.get(['/', '/watch', '/watch/:roomId'], (_req, res) => {
  res.sendFile(path.join(__dirname, 'public', 'index.html'));
});

const server = http.createServer(app);
const wss = new WebSocketServer({ server, path: '/ws', maxPayload: 1024 * 1024 });

function safeSend(ws, payload) {
  if (!ws || ws.readyState !== WebSocket.OPEN) return false;
  ws.send(JSON.stringify(payload));
  return true;
}

function getClientIp(req) {
  const fwd = req.headers['x-forwarded-for'];
  if (typeof fwd === 'string' && fwd.length > 0) {
    return fwd.split(',')[0].trim();
  }
  return req.socket?.remoteAddress || 'unknown';
}

function isRateLimited(rateKey) {
  const now = Date.now();
  const entry = failedAuthAttempts.get(rateKey);
  if (!entry) return false;
  if (now > entry.resetAt) {
    failedAuthAttempts.delete(rateKey);
    return false;
  }
  return entry.count >= MAX_PIN_ATTEMPTS;
}

function recordFailedAttempt(rateKey) {
  const now = Date.now();
  const entry = failedAuthAttempts.get(rateKey);
  if (!entry || now > entry.resetAt) {
    failedAuthAttempts.set(rateKey, { count: 1, resetAt: now + PIN_WINDOW_MS });
  } else {
    entry.count += 1;
  }
}

function cleanupSocket(ws) {
  const meta = ws._meta;
  if (!meta) return;

  if (meta.role === 'dashboard' && meta.userId) {
    const subs = dashboardSockets.get(meta.userId);
    if (subs) {
      subs.delete(ws);
      if (subs.size === 0) dashboardSockets.delete(meta.userId);
    }
  } else if (meta.role === 'camera' && meta.roomId) {
    const room = rooms.get(meta.roomId);
    if (room && room.cameraWs === ws) {
      const ownerId = room.ownerUserId;
      for (const viewerWs of room.viewers.values()) {
        safeSend(viewerWs, {
          type: 'camera_offline',
          roomId: room.roomId,
          message: 'Camera disconnected.',
        });
      }
      rooms.delete(meta.roomId);
      if (ownerId) {
        notifyUserDashboards(ownerId).catch(() => {});
      }
    }
  } else if (meta.role === 'viewer' && meta.roomId && meta.viewerId) {
    const room = rooms.get(meta.roomId);
    if (room && room.viewers.get(meta.viewerId) === ws) {
      room.viewers.delete(meta.viewerId);
      safeSend(room.cameraWs, {
        type: 'viewer_left',
        viewerId: meta.viewerId,
        viewerCount: room.viewers.size,
      });
      if (room.ownerUserId) {
        notifyUserDashboards(room.ownerUserId).catch(() => {});
      }
    }
  } else if (meta.role === 'device_chat' && meta.deviceId) {
    const subs = deviceChatSockets.get(meta.deviceId);
    if (subs) {
      subs.delete(ws);
      if (subs.size === 0) deviceChatSockets.delete(meta.deviceId);
    }
  }

  ws._meta = null;
}

async function handleRegisterCamera(ws, msg) {
  const roomId = String(msg.roomId || '').trim();
  if (!ROOM_ID_REGEX.test(roomId)) {
    safeSend(ws, {
      type: 'error',
      code: 'INVALID_ROOM_ID',
      message: 'Room ID must be 3-48 characters (letters, numbers, - or _).',
    });
    return;
  }

  const cameraSecret = String(msg.cameraSecret || '').trim();
  if (cameraSecret.length < 8) {
    safeSend(ws, {
      type: 'error',
      code: 'INVALID_SECRET',
      message: 'Camera secret is required.',
    });
    return;
  }

  let ownerUser = null;
  let deviceId = null;
  let tokenScope = null;
  const authToken = typeof msg.authToken === 'string' ? msg.authToken.trim() : '';
  if (authToken) {
    const authDetails = await verifyCameraAuthToken(authToken);
    if (!authDetails) {
      safeSend(ws, {
        type: 'error',
        code: 'AUTH_INVALID',
        message: 'Account session expired. Please sign in or pair again.',
      });
      return;
    }
    ownerUser = authDetails.user;
    tokenScope = authDetails.scope;
    deviceId = String(msg.deviceId || '').trim();
    if (!DEVICE_ID_REGEX.test(deviceId)) {
      safeSend(ws, {
        type: 'error',
        code: 'INVALID_DEVICE_ID',
        message: 'Valid device ID is required for account registration.',
      });
      return;
    }
    if (authDetails.scope === 'device') {
      if (authDetails.deviceId !== deviceId) {
        safeSend(ws, {
          type: 'error',
          code: 'AUTH_INVALID',
          message: 'Device pairing token does not match this device ID.',
        });
        return;
      }
      const existingDevice = await store.getDeviceById(deviceId);
      if (!existingDevice || existingDevice.userId !== ownerUser.id) {
        safeSend(ws, {
          type: 'error',
          code: 'AUTH_INVALID',
          message: 'This device was unlinked from the dashboard. Pair again to reconnect.',
        });
        return;
      }
    }
  }

  const deviceName = String(msg.deviceName || 'Android Camera').slice(0, 64);

  if (ownerUser && deviceId) {
    try {
      await store.upsertDevice({
        deviceId,
        userId: ownerUser.id,
        roomId,
        deviceName,
      });
    } catch (err) {
      safeSend(ws, {
        type: 'error',
        code: err.code || 'ROOM_IN_USE',
        message: err.message || 'Room ID is already owned by another account.',
      });
      return;
    }
  }

  const existing = rooms.get(roomId);
  if (existing && existing.cameraWs !== ws) {
    const sameAccountOwner =
      ownerUser && existing.ownerUserId && existing.ownerUserId === ownerUser.id;
    const sameSecret = hashesEqual(existing.cameraSecret, cameraSecret);
    if (existing.cameraWs.readyState === WebSocket.OPEN && !sameAccountOwner && !sameSecret) {
      safeSend(ws, {
        type: 'error',
        code: 'ROOM_IN_USE',
        message: 'That Room ID is already active on another camera.',
      });
      return;
    }
    if (existing.cameraWs.readyState === WebSocket.OPEN) {
      existing.cameraWs._meta = null;
      existing.cameraWs.close(4000, 'Replaced by reconnecting camera');
    }
  }

  if (ws._meta && ws._meta.roomId && ws._meta.roomId !== roomId) {
    cleanupSocket(ws);
  }

  const pinHash = typeof msg.pinHash === 'string' ? msg.pinHash.trim().toLowerCase() : '';
  const viewers = existing ? existing.viewers : new Map();
  const room = {
    roomId,
    cameraWs: ws,
    cameraSecret,
    pinHash,
    deviceName,
    ownerUserId: ownerUser ? ownerUser.id : null,
    deviceId,
    latestStatus: existing ? existing.latestStatus : null,
    viewers,
  };
  rooms.set(roomId, room);
  ws._meta = {
    role: 'camera',
    roomId,
    ownerUserId: ownerUser ? ownerUser.id : null,
    deviceId,
    tokenScope,
    ip: ws._meta?.ip || 'unknown',
  };

  const iceServers = await buildIceServersAsync();

  safeSend(ws, {
    type: 'registered',
    roomId,
    hasPin: pinHash.length > 0,
    ownerUsername: ownerUser ? ownerUser.username : null,
    viewerCount: viewers.size,
    iceServers,
  });

  for (const [viewerId] of viewers.entries()) {
    safeSend(ws, {
      type: 'viewer_joined',
      viewerId,
      viewerCount: viewers.size,
    });
  }

  if (ownerUser) {
    await notifyUserDashboards(ownerUser.id);
  }
}

async function handleSubscribeDashboard(ws, msg) {
  const user = await verifyAuthToken(msg.authToken);
  if (!user) {
    safeSend(ws, {
      type: 'dashboard_auth_error',
      message: 'Session invalid or expired. Please sign in again.',
    });
    return;
  }

  if (ws._meta) {
    cleanupSocket(ws);
  }

  ws._meta = { role: 'dashboard', userId: user.id, ip: ws._meta?.ip || 'unknown' };
  let subs = dashboardSockets.get(user.id);
  if (!subs) {
    subs = new Set();
    dashboardSockets.set(user.id, subs);
  }
  subs.add(ws);

  const [devices, iceServers] = await Promise.all([
    getMergedDevicesForUser(user.id),
    buildIceServersAsync(),
  ]);
  safeSend(ws, {
    type: 'devices_snapshot',
    devices,
    diagnostics: getDiagnostics(iceServers),
  });
}

async function handleJoinViewer(ws, msg) {
  const roomId = String(msg.roomId || '').trim();
  if (!ROOM_ID_REGEX.test(roomId)) {
    safeSend(ws, {
      type: 'room_error',
      code: 'INVALID_ROOM_ID',
      message: 'Invalid Room ID.',
    });
    return;
  }

  const room = rooms.get(roomId);
  if (!room || room.cameraWs.readyState !== WebSocket.OPEN) {
    safeSend(ws, {
      type: 'room_error',
      code: 'OFFLINE',
      message: 'Camera is offline or Room ID was not found.',
    });
    return;
  }

  let authorizedByAccount = false;
  if (typeof msg.authToken === 'string' && msg.authToken.trim() && room.ownerUserId) {
    const viewerUser = await verifyAuthToken(msg.authToken);
    if (viewerUser && viewerUser.id === room.ownerUserId) {
      authorizedByAccount = true;
    }
  }

  const clientIp = ws._meta?.ip || 'unknown';
  const rateKey = `${clientIp}:${roomId}`;
  if (!authorizedByAccount && room.pinHash) {
    if (isRateLimited(rateKey)) {
      safeSend(ws, {
        type: 'auth_failed',
        code: 'RATE_LIMITED',
        message: 'Too many wrong PIN attempts. Wait 60 seconds and try again.',
      });
      return;
    }

    const suppliedHash = typeof msg.pinHash === 'string' ? msg.pinHash.trim().toLowerCase() : '';
    if (!suppliedHash) {
      safeSend(ws, {
        type: 'auth_required',
        roomId,
        deviceName: room.deviceName,
      });
      return;
    }

    if (!hashesEqual(room.pinHash, suppliedHash)) {
      recordFailedAttempt(rateKey);
      safeSend(ws, {
        type: 'auth_failed',
        code: 'WRONG_PIN',
        message: 'Incorrect PIN. Please try again.',
      });
      return;
    }
    failedAuthAttempts.delete(rateKey);
  } else if (!authorizedByAccount && room.ownerUserId && !room.pinHash) {
    // Account-owned cameras without a guest PIN can only be viewed by the owning account
    safeSend(ws, {
      type: 'room_error',
      code: 'ACCOUNT_PRIVATE',
      message: 'Sign in with the owning PocketCam account to view this camera.',
    });
    return;
  }

  if (ws._meta?.role === 'viewer' && ws._meta.viewerId) {
    cleanupSocket(ws);
  }

  const viewerId = `v-${crypto.randomBytes(6).toString('hex')}`;
  room.viewers.set(viewerId, ws);
  ws._meta = { role: 'viewer', roomId, viewerId, ip: clientIp };

  const iceServers = await buildIceServersAsync();

  safeSend(ws, {
    type: 'joined',
    roomId,
    viewerId,
    deviceName: room.deviceName,
    hasPin: room.pinHash.length > 0,
    iceServers,
    latestStatus: room.latestStatus || null,
  });

  safeSend(room.cameraWs, {
    type: 'viewer_joined',
    viewerId,
    viewerCount: room.viewers.size,
  });

  if (room.ownerUserId) {
    notifyUserDashboards(room.ownerUserId).catch(() => {});
  }
}

function handleSignal(ws, msg) {
  const meta = ws._meta;
  if (!meta || !meta.roomId) return;
  const room = rooms.get(meta.roomId);
  if (!room) return;

  if (meta.role === 'camera') {
    const targetId = String(msg.targetId || '');
    const viewerWs = room.viewers.get(targetId);
    if (viewerWs) {
      safeSend(viewerWs, {
        type: 'signal',
        fromId: 'camera',
        payload: msg.payload,
      });
    }
  } else if (meta.role === 'viewer') {
    safeSend(room.cameraWs, {
      type: 'signal',
      fromId: meta.viewerId,
      payload: msg.payload,
    });
  }
}

function handleControl(ws, msg) {
  const meta = ws._meta;
  if (!meta || !meta.roomId) return;
  const room = rooms.get(meta.roomId);
  if (!room) return;

  if (meta.role === 'viewer') {
    safeSend(room.cameraWs, {
      type: 'control',
      fromId: meta.viewerId,
      payload: msg.payload,
    });
  } else if (meta.role === 'camera') {
    if (msg.payload && msg.payload.action === 'status') {
      room.latestStatus = msg.payload;
      if (room.ownerUserId) {
        notifyUserDashboards(room.ownerUserId).catch(() => {});
      }
    }
    if (msg.targetId) {
      const targetWs = room.viewers.get(String(msg.targetId));
      if (targetWs) {
        safeSend(targetWs, { type: 'control', payload: msg.payload });
      }
    } else {
      for (const viewerWs of room.viewers.values()) {
        safeSend(viewerWs, { type: 'control', payload: msg.payload });
      }
    }
  }
}

async function handleSubscribeDeviceChat(ws, msg) {
  const authDetails = await verifyCameraAuthToken(msg.authToken);
  if (!authDetails) {
    safeSend(ws, {
      type: 'chat_auth_error',
      code: 'AUTH_INVALID',
      message: 'Account session expired. Please sign in or pair again.',
    });
    return;
  }

  const deviceId = String(msg.deviceId || '').trim();
  if (!DEVICE_ID_REGEX.test(deviceId)) {
    safeSend(ws, {
      type: 'chat_auth_error',
      code: 'INVALID_DEVICE_ID',
      message: 'Valid device ID is required for chat.',
    });
    return;
  }

  let device = await store.getDeviceById(deviceId);
  if (authDetails.scope === 'device') {
    if (authDetails.deviceId !== deviceId) {
      safeSend(ws, {
        type: 'chat_auth_error',
        code: 'AUTH_INVALID',
        message: 'Device pairing token does not match this device ID.',
      });
      return;
    }
    if (!device || device.userId !== authDetails.user.id) {
      safeSend(ws, {
        type: 'chat_auth_error',
        code: 'AUTH_INVALID',
        message: 'This device was unlinked from the dashboard. Pair again to reconnect.',
      });
      return;
    }
  } else {
    if (device && device.userId !== authDetails.user.id) {
      safeSend(ws, {
        type: 'chat_auth_error',
        code: 'DEVICE_OWNED_BY_OTHER',
        message: 'Device ID belongs to another account.',
      });
      return;
    }
    if (!device) {
      let roomId = String(msg.roomId || '').trim();
      if (!ROOM_ID_REGEX.test(roomId) || (await store.isRoomIdTaken(roomId))) {
        roomId = await generateUniqueRoomId();
      }
      const deviceName = String(msg.deviceName || 'Android Camera').trim().slice(0, 64) || 'Android Camera';
      device = await store.upsertDevice({
        deviceId,
        userId: authDetails.user.id,
        roomId,
        deviceName,
      });
      await notifyUserDashboards(authDetails.user.id);
    }
  }

  if (ws._meta) {
    cleanupSocket(ws);
  }

  ws._meta = {
    role: 'device_chat',
    userId: authDetails.user.id,
    deviceId: device.deviceId,
    roomId: device.roomId,
    tokenScope: authDetails.scope,
    ip: ws._meta?.ip || 'unknown',
  };

  let subs = deviceChatSockets.get(device.deviceId);
  if (!subs) {
    subs = new Set();
    deviceChatSockets.set(device.deviceId, subs);
  }
  subs.add(ws);

  const messages = await store.listChatMessages(authDetails.user.id, device.deviceId, 80);
  safeSend(ws, {
    type: 'chat_history',
    deviceId: device.deviceId,
    roomId: device.roomId,
    deviceName: device.deviceName,
    ownerUsername: authDetails.user.username,
    messages,
  });
}

async function handleFetchChat(ws, msg) {
  const meta = ws._meta;
  if (!meta) return;
  let userId = null;
  let targetDeviceId = '';
  if (meta.role === 'dashboard') {
    userId = meta.userId;
    targetDeviceId = String(msg.deviceId || '').trim();
  } else if (meta.role === 'device_chat' || meta.role === 'camera') {
    userId = meta.role === 'camera' ? meta.ownerUserId : meta.userId;
    targetDeviceId = meta.deviceId || '';
  }
  if (!userId || !DEVICE_ID_REGEX.test(targetDeviceId)) return;

  const device = await store.getDeviceById(targetDeviceId);
  if (!device || device.userId !== userId) {
    safeSend(ws, {
      type: 'chat_error',
      code: 'CHAT_NOT_FOUND',
      message: 'Device conversation not found.',
    });
    return;
  }

  const limit = Number(msg.limit || 80);
  const messages = await store.listChatMessages(userId, device.deviceId, limit);
  safeSend(ws, {
    type: 'chat_history',
    deviceId: device.deviceId,
    roomId: device.roomId,
    deviceName: device.deviceName,
    messages,
  });
}

async function handleSendChat(ws, msg) {
  const meta = ws._meta;
  if (!meta) {
    safeSend(ws, { type: 'chat_error', code: 'UNAUTHORIZED', message: 'Sign in or link device to chat.' });
    return;
  }

  let userId = null;
  let targetDeviceId = '';
  let scope = 'account';
  let forcedRole = 'owner';

  if (meta.role === 'dashboard') {
    userId = meta.userId;
    targetDeviceId = String(msg.deviceId || '').trim();
    scope = 'account';
    forcedRole = 'owner';
  } else if (meta.role === 'device_chat') {
    userId = meta.userId;
    targetDeviceId = meta.deviceId || '';
    scope = meta.tokenScope || 'account';
    forcedRole = 'device';
  } else if (meta.role === 'camera') {
    userId = meta.ownerUserId;
    targetDeviceId = meta.deviceId || '';
    scope = meta.tokenScope || 'account';
    forcedRole = 'device';
  } else {
    safeSend(ws, { type: 'chat_error', code: 'UNAUTHORIZED', message: 'Chat requires an owner or linked device session.' });
    return;
  }

  if (!userId || !DEVICE_ID_REGEX.test(targetDeviceId)) {
    safeSend(ws, { type: 'chat_error', code: 'INVALID_DEVICE_ID', message: 'Target device ID is required.' });
    return;
  }

  const [user, device] = await Promise.all([
    store.getUserById(userId),
    store.getDeviceById(targetDeviceId),
  ]);
  if (!user || !device || device.userId !== user.id) {
    safeSend(ws, { type: 'chat_error', code: 'AUTH_INVALID', message: 'Device is not linked to this account.' });
    return;
  }

  try {
    const saved = await persistAndBroadcastChatMessage({
      user,
      scope,
      device,
      payload: { ...msg, senderRole: forcedRole },
    });
    if (msg.clientTempId) {
      safeSend(ws, {
        type: 'chat_sent',
        clientTempId: String(msg.clientTempId),
        message: saved,
      });
    }
  } catch (err) {
    safeSend(ws, {
      type: 'chat_error',
      code: 'BAD_CHAT_PAYLOAD',
      message: err.message || 'Could not send message.',
    });
  }
}

wss.on('connection', (ws, req) => {
  ws.isAlive = true;
  ws._meta = { role: null, ip: getClientIp(req) };

  ws.on('pong', () => {
    ws.isAlive = true;
  });

  ws.on('message', async (raw) => {
    let msg;
    try {
      msg = JSON.parse(raw.toString('utf8'));
    } catch {
      safeSend(ws, { type: 'error', code: 'BAD_JSON', message: 'Invalid JSON payload.' });
      return;
    }

    try {
      switch (msg.type) {
        case 'ping':
          safeSend(ws, { type: 'pong', ts: Date.now() });
          break;
        case 'register_camera':
          await handleRegisterCamera(ws, msg);
          break;
        case 'subscribe_dashboard':
          await handleSubscribeDashboard(ws, msg);
          break;
        case 'subscribe_device_chat':
          await handleSubscribeDeviceChat(ws, msg);
          break;
        case 'fetch_chat':
          await handleFetchChat(ws, msg);
          break;
        case 'send_chat':
          await handleSendChat(ws, msg);
          break;
        case 'join_viewer':
          await handleJoinViewer(ws, msg);
          break;
        case 'signal':
          handleSignal(ws, msg);
          break;
        case 'control':
          handleControl(ws, msg);
          break;
        default:
          safeSend(ws, { type: 'error', code: 'UNKNOWN_TYPE', message: `Unknown message type: ${msg.type}` });
          break;
      }
    } catch (err) {
      safeSend(ws, { type: 'error', code: 'INTERNAL_ERROR', message: 'Server error handling message.' });
    }
  });

  ws.on('close', () => cleanupSocket(ws));
  ws.on('error', () => cleanupSocket(ws));
});

const heartbeatTimer = setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) {
      cleanupSocket(ws);
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, HEARTBEAT_INTERVAL_MS);

wss.on('close', () => {
  clearInterval(heartbeatTimer);
  store.close().catch(() => {});
});

(async () => {
  const info = await store.init();
  storageMode = info.mode;
  server.listen(PORT, '0.0.0.0', () => {
    console.log(`PocketCam signaling & viewer server (${storageMode}) listening on http://0.0.0.0:${PORT}`);
  });
})();
