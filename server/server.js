const crypto = require('crypto');
const fs = require('fs');
const http = require('http');
const path = require('path');
const express = require('express');
const { WebSocketServer, WebSocket } = require('ws');

loadDotEnvIfPresent(path.join(__dirname, '.env'));

const PORT = Number(process.env.PORT || 3000);
const ROOM_ID_REGEX = /^[a-zA-Z0-9_-]{3,48}$/;
const MAX_PIN_ATTEMPTS = 5;
const PIN_WINDOW_MS = 60_000;
const HEARTBEAT_INTERVAL_MS = 25_000;

const app = express();
app.disable('x-powered-by');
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
    'stun:stun.l.google.com:19302,stun:stun1.l.google.com:19302';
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

app.get('/health', (_req, res) => {
  res.json({
    ok: true,
    activeRooms: rooms.size,
    uptimeSeconds: Math.floor(process.uptime()),
  });
});

app.get('/api/ice-config', (_req, res) => {
  res.json({ iceServers: buildIceServers() });
});

app.get(['/', '/watch', '/watch/:roomId'], (_req, res) => {
  res.sendFile(path.join(__dirname, 'public', 'index.html'));
});

const server = http.createServer(app);
const wss = new WebSocketServer({ server, path: '/ws', maxPayload: 1024 * 1024 });

/**
 * rooms: Map<string, {
 *   roomId: string,
 *   cameraWs: WebSocket,
 *   cameraSecret: string,
 *   pinHash: string,
 *   deviceName: string,
 *   viewers: Map<string, WebSocket>
 * }>
 */
const rooms = new Map();

/**
 * failedAuthAttempts: Map<string, { count: number, resetAt: number }>
 */
const failedAuthAttempts = new Map();

function safeSend(ws, payload) {
  if (!ws || ws.readyState !== WebSocket.OPEN) return false;
  ws.send(JSON.stringify(payload));
  return true;
}

function hashesEqual(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const bufA = Buffer.from(a, 'utf8');
  const bufB = Buffer.from(b, 'utf8');
  if (bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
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

  if (meta.role === 'camera' && meta.roomId) {
    const room = rooms.get(meta.roomId);
    if (room && room.cameraWs === ws) {
      for (const viewerWs of room.viewers.values()) {
        safeSend(viewerWs, {
          type: 'camera_offline',
          roomId: room.roomId,
          message: 'Camera disconnected.',
        });
      }
      rooms.delete(meta.roomId);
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
    }
  }

  ws._meta = null;
}

function handleRegisterCamera(ws, msg) {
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

  const existing = rooms.get(roomId);
  if (existing && existing.cameraWs !== ws) {
    if (existing.cameraWs.readyState === WebSocket.OPEN && !hashesEqual(existing.cameraSecret, cameraSecret)) {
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

  // Clean up any previous room this socket owned
  if (ws._meta && ws._meta.roomId && ws._meta.roomId !== roomId) {
    cleanupSocket(ws);
  }

  const pinHash = typeof msg.pinHash === 'string' ? msg.pinHash.trim().toLowerCase() : '';
  const deviceName = String(msg.deviceName || 'Android Camera').slice(0, 64);

  const viewers = existing ? existing.viewers : new Map();
  const room = {
    roomId,
    cameraWs: ws,
    cameraSecret,
    pinHash,
    deviceName,
    viewers,
  };
  rooms.set(roomId, room);
  ws._meta = { role: 'camera', roomId, ip: ws._meta?.ip || 'unknown' };

  safeSend(ws, {
    type: 'registered',
    roomId,
    hasPin: pinHash.length > 0,
    viewerCount: viewers.size,
    iceServers: buildIceServers(),
  });

  // Notify any waiting viewers to re-handshake if camera reconnected
  for (const [viewerId] of viewers.entries()) {
    safeSend(ws, {
      type: 'viewer_joined',
      viewerId,
      viewerCount: viewers.size,
    });
  }
}

function handleJoinViewer(ws, msg) {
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

  const clientIp = ws._meta?.ip || 'unknown';
  const rateKey = `${clientIp}:${roomId}`;
  if (room.pinHash) {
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
  }

  // Cleanup prior viewer role if re-joining
  if (ws._meta?.role === 'viewer' && ws._meta.viewerId) {
    cleanupSocket(ws);
  }

  const viewerId = `v-${crypto.randomBytes(6).toString('hex')}`;
  room.viewers.set(viewerId, ws);
  ws._meta = { role: 'viewer', roomId, viewerId, ip: clientIp };

  safeSend(ws, {
    type: 'joined',
    roomId,
    viewerId,
    deviceName: room.deviceName,
    hasPin: room.pinHash.length > 0,
    iceServers: buildIceServers(),
  });

  safeSend(room.cameraWs, {
    type: 'viewer_joined',
    viewerId,
    viewerCount: room.viewers.size,
  });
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

wss.on('connection', (ws, req) => {
  ws.isAlive = true;
  ws._meta = { role: null, ip: getClientIp(req) };

  ws.on('pong', () => {
    ws.isAlive = true;
  });

  ws.on('message', (raw) => {
    let msg;
    try {
      msg = JSON.parse(raw.toString('utf8'));
    } catch {
      safeSend(ws, { type: 'error', code: 'BAD_JSON', message: 'Invalid JSON payload.' });
      return;
    }

    switch (msg.type) {
      case 'ping':
        safeSend(ws, { type: 'pong', ts: Date.now() });
        break;
      case 'register_camera':
        handleRegisterCamera(ws, msg);
        break;
      case 'join_viewer':
        handleJoinViewer(ws, msg);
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
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`PocketCam signaling & viewer server listening on http://0.0.0.0:${PORT}`);
});
