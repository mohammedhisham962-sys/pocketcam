const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const { Pool } = require('pg');

/**
 * Dual-mode persistence layer:
 * - Uses PostgreSQL (via DATABASE_URL, e.g. Neon/Supabase/Render Postgres) when configured.
 * - Falls back to an atomic local JSON file when DATABASE_URL is absent.
 */
function createStore(options = {}) {
  const databaseUrl = (options.databaseUrl ?? process.env.DATABASE_URL ?? '').trim();
  const jsonFilePath =
    options.jsonFilePath ||
    process.env.STORE_FILE ||
    path.join(__dirname, 'data', 'store.json');

  let pool = null;
  let memoryStore = {
    authSecret: '',
    users: [],
    devices: [],
    pairingCodes: [],
    chatMessages: [],
  };

  function hashPassword(password) {
    const salt = crypto.randomBytes(16).toString('hex');
    const derived = crypto.scryptSync(password, salt, 64).toString('hex');
    return `${salt}:${derived}`;
  }

  function verifyPassword(password, storedHash) {
    const parts = String(storedHash || '').split(':');
    if (parts.length !== 2) return false;
    const [salt, expectedHex] = parts;
    const actualBuf = crypto.scryptSync(password, salt, 64);
    const expectedBuf = Buffer.from(expectedHex, 'hex');
    if (actualBuf.length !== expectedBuf.length) return false;
    return crypto.timingSafeEqual(actualBuf, expectedBuf);
  }

  function loadJsonStore() {
    if (!fs.existsSync(jsonFilePath)) {
      memoryStore = {
        authSecret: crypto.randomBytes(32).toString('hex'),
        users: [],
        devices: [],
        pairingCodes: [],
        chatMessages: [],
      };
      saveJsonStore();
      return;
    }
    try {
      const parsed = JSON.parse(fs.readFileSync(jsonFilePath, 'utf8'));
      memoryStore = {
        authSecret: parsed.authSecret || crypto.randomBytes(32).toString('hex'),
        users: Array.isArray(parsed.users) ? parsed.users : [],
        devices: Array.isArray(parsed.devices) ? parsed.devices : [],
        pairingCodes: Array.isArray(parsed.pairingCodes) ? parsed.pairingCodes : [],
        chatMessages: Array.isArray(parsed.chatMessages) ? parsed.chatMessages : [],
      };
    } catch {
      memoryStore = {
        authSecret: crypto.randomBytes(32).toString('hex'),
        users: [],
        devices: [],
        pairingCodes: [],
        chatMessages: [],
      };
    }
  }

  function saveJsonStore() {
    fs.mkdirSync(path.dirname(jsonFilePath), { recursive: true });
    const serialized = JSON.stringify(memoryStore, null, 2);
    const tmpPath = `${jsonFilePath}.tmp`;
    fs.writeFileSync(tmpPath, serialized, 'utf8');
    try {
      fs.renameSync(tmpPath, jsonFilePath);
    } catch {
      fs.writeFileSync(jsonFilePath, serialized, 'utf8');
      try { fs.unlinkSync(tmpPath); } catch {}
    }
  }

  async function init() {
    if (databaseUrl) {
      const useSsl = !/localhost|127\.0\.0\.1/i.test(databaseUrl);
      pool = new Pool({
        connectionString: databaseUrl,
        ssl: useSsl ? { rejectUnauthorized: false } : false,
      });

      await pool.query(`
        CREATE TABLE IF NOT EXISTS users (
          id TEXT PRIMARY KEY,
          username TEXT UNIQUE NOT NULL,
          password_hash TEXT NOT NULL,
          created_at BIGINT NOT NULL
        );
      `);
      await pool.query(`
        CREATE TABLE IF NOT EXISTS devices (
          device_id TEXT PRIMARY KEY,
          user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
          room_id TEXT UNIQUE NOT NULL,
          device_name TEXT NOT NULL,
          last_seen_at BIGINT NOT NULL,
          created_at BIGINT NOT NULL
        );
      `);
      await pool.query(`
        CREATE TABLE IF NOT EXISTS app_config (
          key TEXT PRIMARY KEY,
          value TEXT NOT NULL
        );
      `);
      await pool.query(`
        CREATE TABLE IF NOT EXISTS pairing_codes (
          code TEXT PRIMARY KEY,
          user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
          expires_at BIGINT NOT NULL,
          created_at BIGINT NOT NULL
        );
      `);
      await pool.query(`
        CREATE TABLE IF NOT EXISTS chat_messages (
          id TEXT PRIMARY KEY,
          user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
          device_id TEXT NOT NULL REFERENCES devices(device_id) ON DELETE CASCADE,
          room_id TEXT NOT NULL,
          sender_role TEXT NOT NULL,
          sender_name TEXT NOT NULL,
          kind TEXT NOT NULL,
          text TEXT NOT NULL,
          image_data_url TEXT NOT NULL,
          created_at BIGINT NOT NULL
        );
      `);
      await pool.query(`
        CREATE INDEX IF NOT EXISTS idx_chat_messages_thread
        ON chat_messages (user_id, device_id, created_at DESC);
      `);

      const existingSecret = await pool.query(
        'SELECT value FROM app_config WHERE key = $1',
        ['auth_secret']
      );
      if (existingSecret.rows.length > 0) {
        memoryStore.authSecret = existingSecret.rows[0].value;
      } else {
        const generated = (process.env.AUTH_SECRET || '').trim() || crypto.randomBytes(32).toString('hex');
        await pool.query(
          'INSERT INTO app_config (key, value) VALUES ($1, $2) ON CONFLICT (key) DO NOTHING',
          ['auth_secret', generated]
        );
        const recheck = await pool.query('SELECT value FROM app_config WHERE key = $1', ['auth_secret']);
        memoryStore.authSecret = recheck.rows[0]?.value || generated;
      }
      return { mode: 'postgres' };
    }

    loadJsonStore();
    return { mode: 'json' };
  }

  function getAuthSecret() {
    const envSecret = (process.env.AUTH_SECRET || '').trim();
    return envSecret || memoryStore.authSecret;
  }

  async function createUser(usernameRaw, password) {
    const username = String(usernameRaw || '').trim().toLowerCase();
    if (!/^[a-z0-9._-]{3,32}$/.test(username)) {
      throw new Error('Username must be 3-32 characters (letters, numbers, ., _, -).');
    }
    if (typeof password !== 'string' || password.length < 4 || password.length > 128) {
      throw new Error('Password must be 4-128 characters.');
    }

    const id = `u_${crypto.randomBytes(8).toString('hex')}`;
    const passwordHash = hashPassword(password);
    const createdAt = Date.now();

    if (pool) {
      try {
        await pool.query(
          'INSERT INTO users (id, username, password_hash, created_at) VALUES ($1, $2, $3, $4)',
          [id, username, passwordHash, createdAt]
        );
      } catch (err) {
        if (err && err.code === '23505') {
          const dupErr = new Error('Username is already registered.');
          dupErr.code = 'USER_EXISTS';
          throw dupErr;
        }
        throw err;
      }
      return { id, username, createdAt };
    }

    if (memoryStore.users.some((u) => u.username === username)) {
      const dupErr = new Error('Username is already registered.');
      dupErr.code = 'USER_EXISTS';
      throw dupErr;
    }
    const user = { id, username, passwordHash, createdAt };
    memoryStore.users.push(user);
    saveJsonStore();
    return { id, username, createdAt };
  }

  async function authenticateUser(usernameRaw, password) {
    const username = String(usernameRaw || '').trim().toLowerCase();
    if (!username || typeof password !== 'string') return null;

    if (pool) {
      const res = await pool.query(
        'SELECT id, username, password_hash, created_at FROM users WHERE username = $1',
        [username]
      );
      if (res.rows.length === 0) return null;
      const row = res.rows[0];
      if (!verifyPassword(password, row.password_hash)) return null;
      return { id: row.id, username: row.username, createdAt: Number(row.created_at) };
    }

    const user = memoryStore.users.find((u) => u.username === username);
    if (!user || !verifyPassword(password, user.passwordHash)) return null;
    return { id: user.id, username: user.username, createdAt: user.createdAt };
  }

  async function getUserById(userId) {
    if (!userId) return null;
    if (pool) {
      const res = await pool.query(
        'SELECT id, username, created_at FROM users WHERE id = $1',
        [userId]
      );
      if (res.rows.length === 0) return null;
      const row = res.rows[0];
      return { id: row.id, username: row.username, createdAt: Number(row.created_at) };
    }
    const user = memoryStore.users.find((u) => u.id === userId);
    return user ? { id: user.id, username: user.username, createdAt: user.createdAt } : null;
  }

  async function upsertDevice({ deviceId, userId, roomId, deviceName }) {
    const now = Date.now();
    const cleanName = String(deviceName || 'Android Camera').trim().slice(0, 64) || 'Android Camera';

    if (pool) {
      const existing = await pool.query(
        'SELECT device_id, user_id, room_id FROM devices WHERE device_id = $1 OR room_id = $2',
        [deviceId, roomId]
      );
      for (const row of existing.rows) {
        if (row.user_id !== userId) {
          const err = new Error('Device ID or Room ID belongs to another account.');
          err.code = 'DEVICE_OWNED_BY_OTHER';
          throw err;
        }
      }

      await pool.query(
        `INSERT INTO devices (device_id, user_id, room_id, device_name, last_seen_at, created_at)
         VALUES ($1, $2, $3, $4, $5, $6)
         ON CONFLICT (device_id) DO UPDATE SET
           room_id = EXCLUDED.room_id,
           device_name = EXCLUDED.device_name,
           last_seen_at = EXCLUDED.last_seen_at`,
        [deviceId, userId, roomId, cleanName, now, now]
      );
      return { deviceId, userId, roomId, deviceName: cleanName, lastSeenAt: now };
    }

    const conflict = memoryStore.devices.find(
      (d) => (d.deviceId === deviceId || d.roomId === roomId) && d.userId !== userId
    );
    if (conflict) {
      const err = new Error('Device ID or Room ID belongs to another account.');
      err.code = 'DEVICE_OWNED_BY_OTHER';
      throw err;
    }

    const idx = memoryStore.devices.findIndex((d) => d.deviceId === deviceId);
    if (idx >= 0) {
      memoryStore.devices[idx] = {
        ...memoryStore.devices[idx],
        roomId,
        deviceName: cleanName,
        lastSeenAt: now,
      };
      saveJsonStore();
      return memoryStore.devices[idx];
    }

    const record = {
      deviceId,
      userId,
      roomId,
      deviceName: cleanName,
      lastSeenAt: now,
      createdAt: now,
    };
    memoryStore.devices.push(record);
    saveJsonStore();
    return record;
  }

  async function listDevicesForUser(userId) {
    if (pool) {
      const res = await pool.query(
        'SELECT device_id, user_id, room_id, device_name, last_seen_at, created_at FROM devices WHERE user_id = $1 ORDER BY created_at ASC',
        [userId]
      );
      return res.rows.map((r) => ({
        deviceId: r.device_id,
        userId: r.user_id,
        roomId: r.room_id,
        deviceName: r.device_name,
        lastSeenAt: Number(r.last_seen_at),
        createdAt: Number(r.created_at),
      }));
    }
    return memoryStore.devices
      .filter((d) => d.userId === userId)
      .slice()
      .sort((a, b) => (a.createdAt || 0) - (b.createdAt || 0));
  }

  async function deleteDeviceForUser(deviceId, userId) {
    if (pool) {
      const res = await pool.query(
        'DELETE FROM devices WHERE device_id = $1 AND user_id = $2',
        [deviceId, userId]
      );
      return res.rowCount > 0;
    }
    const before = memoryStore.devices.length;
    memoryStore.devices = memoryStore.devices.filter(
      (d) => !(d.deviceId === deviceId && d.userId === userId)
    );
    if (memoryStore.devices.length !== before) {
      memoryStore.chatMessages = memoryStore.chatMessages.filter(
        (m) => !(m.deviceId === deviceId && m.userId === userId)
      );
      saveJsonStore();
      return true;
    }
    return false;
  }

  async function getDeviceById(deviceId) {
    if (!deviceId) return null;
    if (pool) {
      const res = await pool.query(
        'SELECT device_id, user_id, room_id, device_name, last_seen_at, created_at FROM devices WHERE device_id = $1',
        [deviceId]
      );
      if (res.rows.length === 0) return null;
      const r = res.rows[0];
      return {
        deviceId: r.device_id,
        userId: r.user_id,
        roomId: r.room_id,
        deviceName: r.device_name,
        lastSeenAt: Number(r.last_seen_at),
        createdAt: Number(r.created_at),
      };
    }
    return memoryStore.devices.find((d) => d.deviceId === deviceId) || null;
  }

  async function isRoomIdTaken(roomId) {
    if (!roomId) return false;
    if (pool) {
      const res = await pool.query('SELECT 1 FROM devices WHERE room_id = $1 LIMIT 1', [roomId]);
      return res.rows.length > 0;
    }
    return memoryStore.devices.some((d) => d.roomId === roomId);
  }

  async function createPairingCode(userId, ttlMs = 15 * 60 * 1000) {
    const now = Date.now();
    const expiresAt = now + ttlMs;

    if (pool) {
      await pool.query('DELETE FROM pairing_codes WHERE expires_at < $1', [now]);
      for (let attempt = 0; attempt < 12; attempt++) {
        const code = String(crypto.randomInt(100000, 1000000));
        try {
          await pool.query(
            'INSERT INTO pairing_codes (code, user_id, expires_at, created_at) VALUES ($1, $2, $3, $4)',
            [code, userId, expiresAt, now]
          );
          return { code, userId, expiresAt, createdAt: now };
        } catch (err) {
          if (err && err.code === '23505') continue;
          throw err;
        }
      }
      throw new Error('Could not generate pairing code.');
    }

    memoryStore.pairingCodes = memoryStore.pairingCodes.filter((p) => p.expiresAt >= now);
    for (let attempt = 0; attempt < 12; attempt++) {
      const code = String(crypto.randomInt(100000, 1000000));
      if (memoryStore.pairingCodes.some((p) => p.code === code)) continue;
      const entry = { code, userId, expiresAt, createdAt: now };
      memoryStore.pairingCodes.push(entry);
      saveJsonStore();
      return entry;
    }
    throw new Error('Could not generate pairing code.');
  }

  async function previewPairingCode(rawCode) {
    const code = String(rawCode || '').trim();
    if (!/^\d{6}$/.test(code)) return null;
    const now = Date.now();

    if (pool) {
      const res = await pool.query(
        'SELECT code, user_id, expires_at, created_at FROM pairing_codes WHERE code = $1 AND expires_at >= $2',
        [code, now]
      );
      if (res.rows.length === 0) return null;
      const r = res.rows[0];
      return {
        code: r.code,
        userId: r.user_id,
        expiresAt: Number(r.expires_at),
        createdAt: Number(r.created_at),
      };
    }

    const entry = memoryStore.pairingCodes.find((p) => p.code === code && p.expiresAt >= now);
    return entry || null;
  }

  async function claimPairingCode(rawCode) {
    const code = String(rawCode || '').trim();
    if (!/^\d{6}$/.test(code)) return null;
    const now = Date.now();

    if (pool) {
      const res = await pool.query(
        'DELETE FROM pairing_codes WHERE code = $1 AND expires_at >= $2 RETURNING code, user_id, expires_at, created_at',
        [code, now]
      );
      if (res.rows.length === 0) return null;
      const r = res.rows[0];
      return {
        code: r.code,
        userId: r.user_id,
        expiresAt: Number(r.expires_at),
        createdAt: Number(r.created_at),
      };
    }

    const beforeLen = memoryStore.pairingCodes.length;
    const found = memoryStore.pairingCodes.find((p) => p.code === code && p.expiresAt >= now) || null;
    memoryStore.pairingCodes = memoryStore.pairingCodes.filter(
      (p) => p.expiresAt >= now && p.code !== code
    );
    if (memoryStore.pairingCodes.length !== beforeLen) {
      saveJsonStore();
    }
    return found;
  }

  async function addChatMessage({
    userId,
    deviceId,
    roomId,
    senderRole,
    senderName,
    kind,
    text,
    imageDataUrl,
  }) {
    const id = `msg_${crypto.randomBytes(8).toString('hex')}`;
    const createdAt = Date.now();
    const cleanRole = senderRole === 'device' ? 'device' : 'owner';
    const cleanKind = kind === 'snapshot' ? 'snapshot' : 'text';
    const cleanName = String(senderName || (cleanRole === 'device' ? 'Device' : 'Owner'))
      .trim()
      .slice(0, 64) || 'User';
    const cleanText = String(text || '').trim().slice(0, 2000);
    const cleanImage = cleanKind === 'snapshot' ? String(imageDataUrl || '') : '';
    const record = {
      id,
      userId,
      deviceId,
      roomId: String(roomId || '').trim(),
      senderRole: cleanRole,
      senderName: cleanName,
      kind: cleanKind,
      text: cleanText,
      imageDataUrl: cleanImage,
      createdAt,
    };

    if (pool) {
      await pool.query(
        `INSERT INTO chat_messages
           (id, user_id, device_id, room_id, sender_role, sender_name, kind, text, image_data_url, created_at)
         VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)`,
        [
          record.id,
          record.userId,
          record.deviceId,
          record.roomId,
          record.senderRole,
          record.senderName,
          record.kind,
          record.text,
          record.imageDataUrl,
          record.createdAt,
        ]
      );
      await pool.query(
        `DELETE FROM chat_messages
         WHERE user_id = $1 AND device_id = $2
           AND id NOT IN (
             SELECT id FROM chat_messages
             WHERE user_id = $1 AND device_id = $2
             ORDER BY created_at DESC
             LIMIT 100
           )`,
        [userId, deviceId]
      );
      return record;
    }

    memoryStore.chatMessages.push(record);
    const threadMessages = memoryStore.chatMessages
      .filter((m) => m.userId === userId && m.deviceId === deviceId)
      .sort((a, b) => a.createdAt - b.createdAt);
    if (threadMessages.length > 100) {
      const keepIds = new Set(threadMessages.slice(-100).map((m) => m.id));
      memoryStore.chatMessages = memoryStore.chatMessages.filter(
        (m) => !(m.userId === userId && m.deviceId === deviceId) || keepIds.has(m.id)
      );
    }
    saveJsonStore();
    return record;
  }

  async function listChatMessages(userId, deviceId, limit = 80) {
    const capped = Math.max(1, Math.min(100, Number(limit) || 80));
    if (pool) {
      const res = await pool.query(
        `SELECT id, user_id, device_id, room_id, sender_role, sender_name, kind, text, image_data_url, created_at
         FROM chat_messages
         WHERE user_id = $1 AND device_id = $2
         ORDER BY created_at DESC
         LIMIT $3`,
        [userId, deviceId, capped]
      );
      return res.rows
        .map((r) => ({
          id: r.id,
          userId: r.user_id,
          deviceId: r.device_id,
          roomId: r.room_id,
          senderRole: r.sender_role,
          senderName: r.sender_name,
          kind: r.kind,
          text: r.text,
          imageDataUrl: r.image_data_url,
          createdAt: Number(r.created_at),
        }))
        .reverse();
    }

    return memoryStore.chatMessages
      .filter((m) => m.userId === userId && m.deviceId === deviceId)
      .sort((a, b) => a.createdAt - b.createdAt)
      .slice(-capped);
  }

  async function getLatestChatSummariesForUser(userId) {
    const summaryMap = {};
    if (!userId) return summaryMap;
    if (pool) {
      const res = await pool.query(
        `SELECT DISTINCT ON (device_id)
           id, device_id, sender_role, sender_name, kind, text, created_at
         FROM chat_messages
         WHERE user_id = $1
         ORDER BY device_id, created_at DESC`,
        [userId]
      );
      for (const r of res.rows) {
        summaryMap[r.device_id] = {
          id: r.id,
          senderRole: r.sender_role,
          senderName: r.sender_name,
          kind: r.kind,
          text: r.text,
          createdAt: Number(r.created_at),
        };
      }
      return summaryMap;
    }

    for (const m of memoryStore.chatMessages) {
      if (m.userId !== userId) continue;
      const existing = summaryMap[m.deviceId];
      if (!existing || m.createdAt >= existing.createdAt) {
        summaryMap[m.deviceId] = {
          id: m.id,
          senderRole: m.senderRole,
          senderName: m.senderName,
          kind: m.kind,
          text: m.text,
          createdAt: m.createdAt,
        };
      }
    }
    return summaryMap;
  }

  async function close() {
    if (pool) {
      await pool.end();
      pool = null;
    }
  }

  return {
    init,
    getAuthSecret,
    createUser,
    authenticateUser,
    getUserById,
    upsertDevice,
    getDeviceById,
    isRoomIdTaken,
    createPairingCode,
    previewPairingCode,
    claimPairingCode,
    listDevicesForUser,
    deleteDeviceForUser,
    addChatMessage,
    listChatMessages,
    getLatestChatSummariesForUser,
    close,
  };
}

module.exports = { createStore };
