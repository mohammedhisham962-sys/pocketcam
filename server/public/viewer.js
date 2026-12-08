(() => {
  // Pure-JS SHA-256 so PIN hashing works over both HTTPS and LAN HTTP
  function sha256Hex(ascii) {
    function rightRotate(value, amount) {
      return (value >>> amount) | (value << (32 - amount));
    }
    const mathPow = Math.pow;
    const maxWord = mathPow(2, 32);
    let result = '';
    const words = [];
    const utf8 = unescape(encodeURIComponent(ascii));
    const asciiBitLength = utf8.length * 8;
    const hash = [];
    const k = [];
    let primeCounter = 0;
    const isComposite = {};

    for (let candidate = 2; primeCounter < 64; candidate++) {
      if (!isComposite[candidate]) {
        for (let i = 0; i < 313; i += candidate) isComposite[i] = candidate;
        hash[primeCounter] = (mathPow(candidate, 0.5) * maxWord) | 0;
        k[primeCounter++] = (mathPow(candidate, 1 / 3) * maxWord) | 0;
      }
    }

    let padded = utf8 + '\x80';
    while ((padded.length % 64) - 56) padded += '\x00';
    for (let i = 0; i < padded.length; i++) {
      const j = padded.charCodeAt(i);
      if (j >> 8) return '';
      words[i >> 2] |= j << (((3 - i) % 4) * 8);
    }
    words[words.length] = (asciiBitLength / maxWord) | 0;
    words[words.length] = asciiBitLength;

    for (let j = 0; j < words.length;) {
      const w = words.slice(j, (j += 16));
      const oldHash = hash.slice(0);
      for (let i = 0; i < 64; i++) {
        const w15 = w[i - 15];
        const w2 = w[i - 2];
        const a = hash[0];
        const e = hash[4];
        const temp1 =
          hash[7] +
          (rightRotate(e, 6) ^ rightRotate(e, 11) ^ rightRotate(e, 25)) +
          ((e & hash[5]) ^ (~e & hash[6])) +
          k[i] +
          (w[i] =
            i < 16
              ? w[i]
              : (w[i - 16] +
                  (rightRotate(w15, 7) ^ rightRotate(w15, 18) ^ (w15 >>> 3)) +
                  w[i - 7] +
                  (rightRotate(w2, 17) ^ rightRotate(w2, 19) ^ (w2 >>> 10))) |
                0);
        const temp2 =
          (rightRotate(a, 2) ^ rightRotate(a, 13) ^ rightRotate(a, 22)) +
          ((a & hash[1]) ^ (a & hash[2]) ^ (hash[1] & hash[2]));
        hash.unshift((temp1 + temp2) | 0);
        hash.pop();
        hash[4] = (hash[4] + temp1) | 0;
      }
      for (let i = 0; i < 8; i++) hash[i] = (hash[i] + oldHash[i]) | 0;
    }

    for (let i = 0; i < 8; i++) {
      for (let j = 3; j + 1; j--) {
        const b = (hash[i] >> (j * 8)) & 255;
        result += (b < 16 ? '0' : '') + b.toString(16);
      }
    }
    return result;
  }

  const STORAGE_ROOMS_KEY = 'pocketcam_saved_rooms_v1';
  const STORAGE_AUTH_TOKEN = 'pocketcam_auth_token';
  const STORAGE_AUTH_USER = 'pocketcam_auth_user';
  const STORAGE_CUSTOM_TURN = 'pocketcam_custom_turn_v1';

  const els = {
    mainArea: document.getElementById('mainArea'),
    statusDot: document.getElementById('statusDot'),
    connectionSubtitle: document.getElementById('connectionSubtitle'),
    accountBadge: document.getElementById('accountBadge'),
    deviceBadge: document.getElementById('deviceBadge'),
    batteryBadge: document.getElementById('batteryBadge'),
    viewersBadge: document.getElementById('viewersBadge'),
    navChatsBtn: document.getElementById('navChatsBtn'),
    saveCurrentRoomBtn: document.getElementById('saveCurrentRoomBtn'),
    multiViewNavBtn: document.getElementById('multiViewNavBtn'),
    signOutBtn: document.getElementById('signOutBtn'),
    disconnectBtn: document.getElementById('disconnectBtn'),

    connectCard: document.getElementById('connectCard'),
    tabAccountBtn: document.getElementById('tabAccountBtn'),
    tabGuestBtn: document.getElementById('tabGuestBtn'),
    accountPanel: document.getElementById('accountPanel'),
    guestPanel: document.getElementById('guestPanel'),
    sharedDiagSection: document.getElementById('sharedDiagSection'),

    authForm: document.getElementById('authForm'),
    authTitle: document.getElementById('authTitle'),
    authUsernameInput: document.getElementById('authUsernameInput'),
    authPasswordInput: document.getElementById('authPasswordInput'),
    authError: document.getElementById('authError'),
    authSubmitBtn: document.getElementById('authSubmitBtn'),
    authModeToggleBtn: document.getElementById('authModeToggleBtn'),

    dmWorkspace: document.getElementById('dmWorkspace'),
    dmSidebar: document.getElementById('dmSidebar'),
    signedInHeading: document.getElementById('signedInHeading'),
    generatePairBtn: document.getElementById('generatePairBtn'),
    openAccountGridBtn: document.getElementById('openAccountGridBtn'),
    dmSettingsToggleBtn: document.getElementById('dmSettingsToggleBtn'),
    dmSettingsDrawer: document.getElementById('dmSettingsDrawer'),
    closeDmSettingsBtn: document.getElementById('closeDmSettingsBtn'),
    dmDrawerDiagMount: document.getElementById('dmDrawerDiagMount'),
    openGuestFromDmBtn: document.getElementById('openGuestFromDmBtn'),
    dmStoryStrip: document.getElementById('dmStoryStrip'),
    dmSearchInput: document.getElementById('dmSearchInput'),

    pairBox: document.getElementById('pairBox'),
    closePairBoxBtn: document.getElementById('closePairBoxBtn'),
    pairQrImg: document.getElementById('pairQrImg'),
    pairCodeDisplay: document.getElementById('pairCodeDisplay'),
    pairExpiryNote: document.getElementById('pairExpiryNote'),
    copyPairLinkBtn: document.getElementById('copyPairLinkBtn'),
    refreshPairBtn: document.getElementById('refreshPairBtn'),
    accountDevicesList: document.getElementById('accountDevicesList'),
    noAccountDevicesNote: document.getElementById('noAccountDevicesNote'),

    dmThreadPane: document.getElementById('dmThreadPane'),
    dmEmptyPane: document.getElementById('dmEmptyPane'),
    dmEmptyPairBtn: document.getElementById('dmEmptyPairBtn'),
    dmActivePane: document.getElementById('dmActivePane'),
    dmMobileBackBtn: document.getElementById('dmMobileBackBtn'),
    dmHeaderAvatar: document.getElementById('dmHeaderAvatar'),
    dmHeaderInitials: document.getElementById('dmHeaderInitials'),
    dmHeaderPresenceDot: document.getElementById('dmHeaderPresenceDot'),
    dmThreadTitle: document.getElementById('dmThreadTitle'),
    dmThreadSub: document.getElementById('dmThreadSub'),
    dmCallBtn: document.getElementById('dmCallBtn'),
    dmAddGridBtn: document.getElementById('dmAddGridBtn'),
    dmUnlinkBtn: document.getElementById('dmUnlinkBtn'),
    dmVideoHost: document.getElementById('dmVideoHost'),
    dmVideoCallStatus: document.getElementById('dmVideoCallStatus'),
    dmSnapToChatTopBtn: document.getElementById('dmSnapToChatTopBtn'),
    dmEndCallBtn: document.getElementById('dmEndCallBtn'),
    dmViewerMount: document.getElementById('dmViewerMount'),
    dmMessagesScroll: document.getElementById('dmMessagesScroll'),
    dmMessagesList: document.getElementById('dmMessagesList'),
    dmComposerForm: document.getElementById('dmComposerForm'),
    dmPhotoInput: document.getElementById('dmPhotoInput'),
    dmPhotoBtn: document.getElementById('dmPhotoBtn'),
    dmLiveSnapBtn: document.getElementById('dmLiveSnapBtn'),
    dmMessageInput: document.getElementById('dmMessageInput'),
    dmSendBtn: document.getElementById('dmSendBtn'),

    imageLightbox: document.getElementById('imageLightbox'),
    lightboxCaption: document.getElementById('lightboxCaption'),
    lightboxDownloadLink: document.getElementById('lightboxDownloadLink'),
    lightboxCloseBtn: document.getElementById('lightboxCloseBtn'),
    lightboxImg: document.getElementById('lightboxImg'),

    connectForm: document.getElementById('connectForm'),
    roomInput: document.getElementById('roomInput'),
    pinInput: document.getElementById('pinInput'),
    labelInput: document.getElementById('labelInput'),
    saveRoomCheckbox: document.getElementById('saveRoomCheckbox'),
    connectError: document.getElementById('connectError'),
    connectBtn: document.getElementById('connectBtn'),
    savedRoomsSection: document.getElementById('savedRoomsSection'),
    savedRoomsList: document.getElementById('savedRoomsList'),
    watchAllSavedBtn: document.getElementById('watchAllSavedBtn'),

    viewerStage: document.getElementById('viewerStage'),
    videoFrame: document.getElementById('videoFrame'),
    remoteVideo: document.getElementById('remoteVideo'),
    liveChip: document.getElementById('liveChip'),
    liveLabel: document.getElementById('liveLabel'),
    iceRouteChip: document.getElementById('iceRouteChip'),
    telemetryChip: document.getElementById('telemetryChip'),
    lensChip: document.getElementById('lensChip'),
    waitingBanner: document.getElementById('waitingBanner'),
    waitingSpinner: document.getElementById('waitingSpinner'),
    waitingText: document.getElementById('waitingText'),
    singleReconnectBtn: document.getElementById('singleReconnectBtn'),
    unmuteFloatingBtn: document.getElementById('unmuteFloatingBtn'),
    speakerBtn: document.getElementById('speakerBtn'),
    speakerIcon: document.getElementById('speakerIcon'),
    speakerLabel: document.getElementById('speakerLabel'),
    talkBtn: document.getElementById('talkBtn'),
    talkIcon: document.getElementById('talkIcon'),
    talkLabel: document.getElementById('talkLabel'),
    micBtn: document.getElementById('micBtn'),
    micIcon: document.getElementById('micIcon'),
    micLabel: document.getElementById('micLabel'),
    switchCamBtn: document.getElementById('switchCamBtn'),
    torchBtn: document.getElementById('torchBtn'),
    torchLabel: document.getElementById('torchLabel'),
    rotateBtn: document.getElementById('rotateBtn'),
    rotateLabel: document.getElementById('rotateLabel'),
    mirrorBtn: document.getElementById('mirrorBtn'),
    snapshotBtn: document.getElementById('snapshotBtn'),
    recordBtn: document.getElementById('recordBtn'),
    recordIcon: document.getElementById('recordIcon'),
    recordLabel: document.getElementById('recordLabel'),
    fullscreenBtn: document.getElementById('fullscreenBtn'),
    zoomRow: document.getElementById('zoomRow'),
    zoomSlider: document.getElementById('zoomSlider'),
    zoomValue: document.getElementById('zoomValue'),
    exposureRow: document.getElementById('exposureRow'),
    exposureSlider: document.getElementById('exposureSlider'),
    exposureValue: document.getElementById('exposureValue'),
    qualitySelect: document.getElementById('qualitySelect'),
    orientationSelect: document.getElementById('orientationSelect'),
    qualityStatsInline: document.getElementById('qualityStatsInline'),
    serverDiagnosticsBar: document.getElementById('serverDiagnosticsBar'),
    turnSettingsDetails: document.getElementById('turnSettingsDetails'),
    turnSettingsForm: document.getElementById('turnSettingsForm'),
    turnUrlInput: document.getElementById('turnUrlInput'),
    turnUserInput: document.getElementById('turnUserInput'),
    turnPassInput: document.getElementById('turnPassInput'),
    clearTurnBtn: document.getElementById('clearTurnBtn'),
    touchRipple: document.getElementById('touchRipple'),
    remoteTouchDock: document.getElementById('remoteTouchDock'),
    remoteTouchHint: document.getElementById('remoteTouchHint'),
    remoteTouchToggleBtn: document.getElementById('remoteTouchToggleBtn'),
    remoteTextForm: document.getElementById('remoteTextForm'),
    remoteTextInput: document.getElementById('remoteTextInput'),
    remoteTextSendBtn: document.getElementById('remoteTextSendBtn'),

    multiStage: document.getElementById('multiStage'),
    multiTitle: document.getElementById('multiTitle'),
    multiCountBadge: document.getElementById('multiCountBadge'),
    gridQualitySelect: document.getElementById('gridQualitySelect'),
    multiAddForm: document.getElementById('multiAddForm'),
    multiLabelInput: document.getElementById('multiLabelInput'),
    multiRoomInput: document.getElementById('multiRoomInput'),
    multiPinInput: document.getElementById('multiPinInput'),
    multiBackBtn: document.getElementById('multiBackBtn'),
    multiEmptyState: document.getElementById('multiEmptyState'),
    multiGrid: document.getElementById('multiGrid'),
  };

  // --- Auth & Persistent Account State ---
  let authToken = localStorage.getItem(STORAGE_AUTH_TOKEN) || '';
  let authUser = null;
  try {
    const rawUser = localStorage.getItem(STORAGE_AUTH_USER);
    authUser = rawUser ? JSON.parse(rawUser) : null;
  } catch {
    authUser = null;
  }
  let isRegisterMode = false;
  let accountDevices = [];
  let dashWs = null;
  let dashPingTimer = null;
  let dashReconnectTimer = null;
  let activePairUrl = '';
  let activePairExpiresAt = 0;
  let pairCountdownTimer = null;

  // --- Instagram DM & Linked Devices State ---
  let selectedChatDeviceId = '';
  let activeVideoDeviceId = '';
  let dmSearchQuery = '';
  const chatMessagesByDevice = new Map();
  const unreadDeviceIds = new Set();

  // --- Local Guest Saved Rooms Storage ---
  function loadSavedRooms() {
    try {
      const raw = localStorage.getItem(STORAGE_ROOMS_KEY);
      const parsed = raw ? JSON.parse(raw) : [];
      return Array.isArray(parsed) ? parsed : [];
    } catch {
      return [];
    }
  }

  function persistSavedRooms(list) {
    try {
      localStorage.setItem(STORAGE_ROOMS_KEY, JSON.stringify(list));
    } catch {}
  }

  function upsertSavedRoom(roomId, pin, label) {
    const cleanId = (roomId || '').trim();
    if (!cleanId) return loadSavedRooms();
    const list = loadSavedRooms();
    const idx = list.findIndex((r) => r.roomId === cleanId);
    const entry = {
      roomId: cleanId,
      pin: typeof pin === 'string' ? pin.trim() : '',
      label: (label || '').trim() || (idx >= 0 ? list[idx].label : '') || cleanId,
    };
    if (idx >= 0) {
      if (!entry.pin && list[idx].pin) entry.pin = list[idx].pin;
      list[idx] = entry;
    } else {
      list.push(entry);
    }
    persistSavedRooms(list);
    renderSavedRoomsList();
    return list;
  }

  function removeSavedRoom(roomId) {
    const list = loadSavedRooms().filter((r) => r.roomId !== roomId);
    persistSavedRooms(list);
    renderSavedRoomsList();
    return list;
  }

  function getRoomRotation(roomId) {
    try {
      return Number(localStorage.getItem(`pocketcam_rot_${roomId}`) || 0) % 360;
    } catch {
      return 0;
    }
  }

  function setRoomRotation(roomId, deg) {
    try {
      if (roomId) {
        localStorage.setItem(`pocketcam_rot_${roomId}`, String(((deg % 360) + 360) % 360));
      }
    } catch {}
  }

  function formatLastSeen(ts) {
    if (!ts) return 'never';
    const diffSec = Math.max(0, Math.floor((Date.now() - ts) / 1000));
    if (diffSec < 60) return 'just now';
    if (diffSec < 3600) return `${Math.floor(diffSec / 60)}m ago`;
    if (diffSec < 86400) return `${Math.floor(diffSec / 3600)}h ago`;
    return `${Math.floor(diffSec / 86400)}d ago`;
  }

  // --- Shared Video & Network Helpers ---
  function loadCustomTurnConfig() {
    try {
      const raw = localStorage.getItem(STORAGE_CUSTOM_TURN);
      const parsed = raw ? JSON.parse(raw) : null;
      return parsed && typeof parsed.url === 'string'
        ? { url: parsed.url.trim(), username: (parsed.username || '').trim(), credential: (parsed.credential || '').trim() }
        : { url: '', username: '', credential: '' };
    } catch {
      return { url: '', username: '', credential: '' };
    }
  }

  function saveCustomTurnConfig(cfg) {
    try {
      if (cfg && cfg.url) {
        localStorage.setItem(STORAGE_CUSTOM_TURN, JSON.stringify(cfg));
      } else {
        localStorage.removeItem(STORAGE_CUSTOM_TURN);
      }
    } catch {}
  }

  function mergeIceServers(serverIceServers) {
    const base = Array.isArray(serverIceServers) ? [...serverIceServers] : [];
    const custom = loadCustomTurnConfig();
    if (custom.url) {
      const urls = custom.url
        .split(/[\s,]+/)
        .map((s) => s.trim())
        .filter(Boolean)
        .map((s) => (/^(turn|turns|stun|stuns):/i.test(s) ? s : `turn:${s}`));
      if (urls.length > 0) {
        const entry = { urls };
        if (custom.username) entry.username = custom.username;
        if (custom.credential) entry.credential = custom.credential;
        base.push(entry);
      }
    }
    return base;
  }

  function hasAnyTurnServer(iceList) {
    return (iceList || []).some((srv) => {
      const urls = Array.isArray(srv.urls) ? srv.urls : [srv.urls];
      return urls.some((u) => /^turns?:/i.test(String(u || '')));
    });
  }

  function applyElementRotation(containerEl, videoEl, deg, mirrored = false) {
    const rot = ((deg % 360) + 360) % 360;
    const swap = rot === 90 || rot === 270;
    const vw = videoEl.videoWidth || 0;
    const vh = videoEl.videoHeight || 0;

    if (containerEl === els.videoFrame && vw > 0 && vh > 0) {
      const effW = swap ? vh : vw;
      const effH = swap ? vw : vh;
      const isPortrait = effH > effW;
      containerEl.classList.toggle('portrait-fit', isPortrait);
      const ratio = Math.max(0.52, Math.min(1.85, effW / effH));
      containerEl.style.aspectRatio = String(ratio);
    }

    const frameW = containerEl.clientWidth;
    const frameH = containerEl.clientHeight;
    const mirrorPart = mirrored ? ' scaleX(-1)' : '';
    if (swap && frameW > 0 && frameH > 0) {
      videoEl.style.width = `${frameH}px`;
      videoEl.style.height = `${frameW}px`;
      videoEl.style.maxWidth = 'none';
      videoEl.style.maxHeight = 'none';
      videoEl.style.flexShrink = '0';
      videoEl.style.transform = `rotate(${rot}deg)${mirrorPart}`;
    } else {
      videoEl.style.width = '100%';
      videoEl.style.height = '100%';
      videoEl.style.maxWidth = '';
      videoEl.style.maxHeight = '';
      videoEl.style.flexShrink = '';
      const rotPart = rot === 180 ? 'rotate(180deg)' : '';
      videoEl.style.transform = `${rotPart}${mirrorPart}`.trim();
    }
  }

  function downloadSnapshot(videoEl, roomId, deg) {
    if (!videoEl.videoWidth || !videoEl.videoHeight) return;
    const rot = ((deg % 360) + 360) % 360;
    const swap = rot === 90 || rot === 270;
    const canvas = document.createElement('canvas');
    canvas.width = swap ? videoEl.videoHeight : videoEl.videoWidth;
    canvas.height = swap ? videoEl.videoWidth : videoEl.videoHeight;
    const ctx = canvas.getContext('2d');
    ctx.translate(canvas.width / 2, canvas.height / 2);
    ctx.rotate((rot * Math.PI) / 180);
    ctx.drawImage(videoEl, -videoEl.videoWidth / 2, -videoEl.videoHeight / 2);
    const link = document.createElement('a');
    link.download = `pocketcam-${roomId}-${Date.now()}.png`;
    link.href = canvas.toDataURL('image/png');
    link.click();
  }

  function tuneAnswerSdp(sdp) {
    if (!sdp) return sdp;
    const eol = sdp.includes('\r\n') ? '\r\n' : '\n';
    const trailing = sdp.endsWith('\n') ? eol : '';
    const lines = sdp.replace(/\r\n/g, '\n').split('\n');
    if (lines.length && lines[lines.length - 1] === '') lines.pop();

    const out = [];
    let section = '';
    const opusPts = new Set();

    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      if (line.startsWith('m=')) {
        section = line.startsWith('m=video ') ? 'video' : line.startsWith('m=audio ') ? 'audio' : 'other';
        out.push(line);
        continue;
      }

      if (section === 'video') {
        if (line.startsWith('b=AS:') || line.startsWith('b=TIAS:')) {
          continue;
        }
        out.push(line);
        if (line.startsWith('c=')) {
          out.push('b=AS:5000');
        }
        continue;
      }

      if (section === 'audio') {
        const rtpmapMatch = /^a=rtpmap:(\d+)\s+opus\/\d+/i.exec(line.trim());
        if (rtpmapMatch) {
          opusPts.add(rtpmapMatch[1]);
          out.push(line);
          continue;
        }
        const fmtpMatch = /^a=fmtp:(\d+)\s+(.+)$/i.exec(line.trim());
        if (fmtpMatch && opusPts.has(fmtpMatch[1])) {
          const kv = new Map();
          for (const part of fmtpMatch[2].split(';')) {
            const p = part.trim();
            if (!p) continue;
            const eq = p.indexOf('=');
            if (eq > 0) kv.set(p.slice(0, eq).trim(), p.slice(eq + 1).trim());
            else kv.set(p, '');
          }
          kv.set('maxaveragebitrate', '64000');
          kv.set('useinbandfec', '1');
          kv.set('usedtx', '0');
          const merged = Array.from(kv.entries())
            .map(([k, v]) => (v === '' ? k : `${k}=${v}`))
            .join(';');
          out.push(`a=fmtp:${fmtpMatch[1]} ${merged}`);
          continue;
        }
      }

      out.push(line);
    }

    return out.join(eol) + trailing;
  }

  function formatVideoTelemetry(stats, compact = false) {
    if (!stats || (!stats.width && !stats.height)) return '';
    const resLabel = compact
      ? `${Math.min(stats.width || 0, stats.height || 0) || stats.height}p`
      : `${stats.width}×${stats.height}`;
    const fpsLabel = stats.fps ? `${stats.fps}fps` : '';
    const rateLabel = stats.bitrateKbps > 0
      ? stats.bitrateKbps >= 1000
        ? `${(stats.bitrateKbps / 1000).toFixed(1)} Mbps`
        : `${Math.round(stats.bitrateKbps)} kbps`
      : '';
    const parts = compact
      ? [resLabel, fpsLabel, rateLabel]
      : [resLabel, fpsLabel, rateLabel, stats.codec || ''];
    return parts.filter(Boolean).join(' • ');
  }

  // --- Shared WebRTC + WebSocket Room Client ---
  function createRoomClient({
    roomId,
    pin,
    useAccountToken = false,
    autoRetryOffline = false,
    videoEl,
    onJoined,
    onAuthError,
    onRoomError,
    onLive,
    onCameraStatus,
    onStats,
    onStateMessage,
    onOffline,
  }) {
    let ws = null;
    let pc = null;
    let dataChannel = null;
    let lastIceServers = [];
    let remoteDescSet = false;
    let pendingIceCandidates = [];
    let heartbeatTimer = null;
    let statsTimer = null;
    let reconnectTimer = null;
    let iceRestartTimer = null;
    let reconnectAttempt = 0;
    let joinedOnce = false;
    let iceRestartAttempted = false;
    let lastBytesReceived = 0;
    let lastStatsAt = 0;
    let localTalkStream = null;
    let talkbackWanted = false;
    let stopped = false;

    function clearReconnectTimers() {
      if (reconnectTimer) {
        clearTimeout(reconnectTimer);
        reconnectTimer = null;
      }
      if (iceRestartTimer) {
        clearTimeout(iceRestartTimer);
        iceRestartTimer = null;
      }
    }

    function stopLocalTalkStream() {
      if (localTalkStream) {
        for (const t of localTalkStream.getTracks()) {
          try { t.stop(); } catch {}
        }
        localTalkStream = null;
      }
    }

    function stopStatsPolling() {
      if (statsTimer) {
        clearInterval(statsTimer);
        statsTimer = null;
      }
      lastBytesReceived = 0;
      lastStatsAt = 0;
    }

    function startStatsPolling() {
      stopStatsPolling();
      statsTimer = setInterval(async () => {
        if (!pc || stopped) return;
        const ice = pc.iceConnectionState;
        if (ice !== 'connected' && ice !== 'completed') return;
        try {
          const reportMap = await pc.getStats();
          let inbound = null;
          let activePair = null;
          reportMap.forEach((r) => {
            if (r.type === 'inbound-rtp' && (r.kind === 'video' || r.mediaType === 'video')) {
              inbound = r;
            }
            if (r.type === 'candidate-pair' && (r.nominated || r.state === 'succeeded')) {
              activePair = r;
            }
          });
          if (!inbound) return;

          const now = Date.now();
          let bitrateKbps = 0;
          if (typeof inbound.bytesReceived === 'number') {
            if (lastStatsAt > 0 && now > lastStatsAt && inbound.bytesReceived >= lastBytesReceived) {
              bitrateKbps = ((inbound.bytesReceived - lastBytesReceived) * 8) / (now - lastStatsAt);
            }
            lastBytesReceived = inbound.bytesReceived;
            lastStatsAt = now;
          }

          let codec = '';
          if (inbound.codecId && reportMap.has(inbound.codecId)) {
            const codecReport = reportMap.get(inbound.codecId);
            if (codecReport?.mimeType) {
              codec = String(codecReport.mimeType).replace(/^video\//i, '').toUpperCase();
            }
          }

          let iceRoute = '';
          if (activePair?.localCandidateId && reportMap.has(activePair.localCandidateId)) {
            const localCand = reportMap.get(activePair.localCandidateId);
            const cType = String(localCand?.candidateType || '').toLowerCase();
            if (cType === 'relay') iceRoute = 'TURN Relay';
            else if (cType === 'srflx' || cType === 'prflx') iceRoute = 'P2P NAT';
            else if (cType === 'host') iceRoute = 'Direct LAN';
          }

          onStats?.({
            width: inbound.frameWidth || videoEl.videoWidth || 0,
            height: inbound.frameHeight || videoEl.videoHeight || 0,
            fps: typeof inbound.framesPerSecond === 'number' ? Math.round(inbound.framesPerSecond) : 0,
            bitrateKbps,
            codec,
            iceRoute,
          });
        } catch {}
      }, 2000);
    }

    function closePeer() {
      stopStatsPolling();
      if (iceRestartTimer) {
        clearTimeout(iceRestartTimer);
        iceRestartTimer = null;
      }
      iceRestartAttempted = false;
      remoteDescSet = false;
      pendingIceCandidates = [];
      if (dataChannel) {
        try { dataChannel.close(); } catch {}
        dataChannel = null;
      }
      if (pc) {
        try { pc.close(); } catch {}
        pc = null;
      }
      if (videoEl.srcObject) {
        videoEl.srcObject = null;
      }
    }

    function closeSocketOnly() {
      if (heartbeatTimer) {
        clearInterval(heartbeatTimer);
        heartbeatTimer = null;
      }
      if (ws) {
        ws.onopen = null;
        ws.onmessage = null;
        ws.onclose = null;
        ws.onerror = null;
        try { ws.close(); } catch {}
        ws = null;
      }
    }

    function sendControl(payload) {
      if (dataChannel && dataChannel.readyState === 'open') {
        dataChannel.send(JSON.stringify(payload));
      } else if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ type: 'control', payload }));
      }
    }

    function scheduleAutoReconnect(message) {
      if (stopped || reconnectTimer) return;
      const delayMs = Math.min(8000, 2000 + reconnectAttempt * 1500);
      reconnectAttempt += 1;
      onStateMessage?.('connecting', `${message} Retrying in ${(delayMs / 1000).toFixed(0)}s...`, true);
      reconnectTimer = setTimeout(() => {
        reconnectTimer = null;
        if (!stopped) {
          openConnection();
        }
      }, delayMs);
    }

    async function attachTalkTrackToPeer() {
      if (!pc || !localTalkStream) return;
      const micTrack = localTalkStream.getAudioTracks()[0];
      if (!micTrack) return;
      const audioTransceiver = pc
        .getTransceivers()
        .find((t) => t.receiver?.track?.kind === 'audio' || t.sender?.track?.kind === 'audio');
      if (audioTransceiver) {
        try {
          if (audioTransceiver.direction === 'recvonly') {
            audioTransceiver.direction = 'sendrecv';
          }
          await audioTransceiver.sender.replaceTrack(micTrack);
        } catch {}
      }
    }

    async function setTalkbackEnabled(enabled) {
      talkbackWanted = Boolean(enabled);
      if (!talkbackWanted) {
        if (pc) {
          const audioTransceiver = pc
            .getTransceivers()
            .find((t) => t.receiver?.track?.kind === 'audio' || t.sender?.track?.kind === 'audio');
          if (audioTransceiver) {
            try {
              await audioTransceiver.sender.replaceTrack(null);
              audioTransceiver.direction = 'recvonly';
            } catch {}
          }
        }
        stopLocalTalkStream();
        sendControl({ action: 'set_talkback', enabled: false });
        return false;
      }

      if (!navigator.mediaDevices?.getUserMedia) {
        talkbackWanted = false;
        throw new Error('Microphone access requires HTTPS or localhost.');
      }
      if (!localTalkStream) {
        localTalkStream = await navigator.mediaDevices.getUserMedia({
          audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true },
        });
      }
      await attachTalkTrackToPeer();
      sendControl({ action: 'set_talkback', enabled: true });
      sendControl({ action: 'renegotiate', iceRestart: false });
      return true;
    }

    function createPeer(iceServers) {
      closePeer();
      const mergedIce = mergeIceServers(iceServers);
      try {
        pc = new RTCPeerConnection({ iceServers: mergedIce });
      } catch (err) {
        onStateMessage?.('error', `WebRTC config error: ${err.message}`, true);
        return;
      }

      const remoteStream = new MediaStream();
      videoEl.srcObject = remoteStream;

      pc.ontrack = (event) => {
        if (event.streams && event.streams[0]) {
          if (videoEl.srcObject !== event.streams[0]) {
            videoEl.srcObject = event.streams[0];
          }
        } else {
          remoteStream.addTrack(event.track);
        }
        onStateMessage?.('connecting', 'Connecting video & audio route...', false);
        videoEl.play().catch(() => {});
      };

      const notifyLiveAndFit = () => {
        onLive?.();
      };
      videoEl.onloadeddata = notifyLiveAndFit;
      videoEl.onloadedmetadata = notifyLiveAndFit;
      videoEl.onresize = notifyLiveAndFit;

      pc.ondatachannel = (event) => {
        if (event.channel.label === 'controls') {
          dataChannel = event.channel;
          dataChannel.onopen = () => {
            sendControl({ action: 'request_status' });
            if (talkbackWanted && localTalkStream) {
              sendControl({ action: 'set_talkback', enabled: true });
            }
          };
          dataChannel.onmessage = (msgEvent) => {
            try {
              const msg = JSON.parse(msgEvent.data);
              if (msg.action === 'status') onCameraStatus?.(msg);
            } catch {}
          };
        }
      };

      pc.onicecandidate = (event) => {
        if (event.candidate && ws && ws.readyState === WebSocket.OPEN) {
          ws.send(
            JSON.stringify({
              type: 'signal',
              payload: {
                candidate: event.candidate.candidate,
                sdpMid: event.candidate.sdpMid,
                sdpMLineIndex: event.candidate.sdpMLineIndex,
              },
            })
          );
        }
      };

      pc.oniceconnectionstatechange = () => {
        const state = pc.iceConnectionState;
        if (state === 'connected' || state === 'completed') {
          reconnectAttempt = 0;
          iceRestartAttempted = false;
          clearReconnectTimers();
          startStatsPolling();
          onLive?.();
        } else if (state === 'checking') {
          onStateMessage?.('connecting', 'Connecting media route (ICE checking)...', false);
        } else if (state === 'disconnected') {
          onStateMessage?.('connecting', 'Media route interrupted, attempting recovery...', true);
          if (!iceRestartTimer) {
            iceRestartTimer = setTimeout(() => {
              iceRestartTimer = null;
              if (!stopped && pc && pc.iceConnectionState === 'disconnected') {
                sendControl({ action: 'renegotiate', iceRestart: true });
              }
            }, 3500);
          }
        } else if (state === 'failed') {
          stopStatsPolling();
          if (!iceRestartAttempted) {
            iceRestartAttempted = true;
            onStateMessage?.('connecting', 'Network changed — restarting WebRTC route...', true);
            sendControl({ action: 'renegotiate', iceRestart: true });
          } else {
            const turnHint = hasAnyTurnServer(mergedIce)
              ? 'ICE route failed.'
              : 'Blocked across networks (Add free TURN relay in Settings).';
            onStateMessage?.('error', turnHint, true);
            scheduleAutoReconnect(turnHint);
          }
        }
      };
    }

    async function handleSignal(payload) {
      if (payload.sdpType === 'offer') {
        if (!pc || pc.signalingState === 'closed') {
          createPeer(lastIceServers);
        }
        await pc.setRemoteDescription(new RTCSessionDescription({ type: 'offer', sdp: payload.sdp }));
        remoteDescSet = true;
        if (talkbackWanted && localTalkStream) {
          await attachTalkTrackToPeer();
        }
        for (const cand of pendingIceCandidates) {
          try { await pc.addIceCandidate(new RTCIceCandidate(cand)); } catch {}
        }
        pendingIceCandidates = [];
        const rawAnswer = await pc.createAnswer();
        let localDesc = { type: 'answer', sdp: tuneAnswerSdp(rawAnswer.sdp) };
        try {
          await pc.setLocalDescription(localDesc);
        } catch {
          localDesc = rawAnswer;
          await pc.setLocalDescription(rawAnswer);
        }
        ws.send(JSON.stringify({ type: 'signal', payload: { sdpType: 'answer', sdp: localDesc.sdp } }));
      } else if (payload.candidate) {
        if (!pc) return;
        const candObj = {
          candidate: payload.candidate,
          sdpMid: payload.sdpMid,
          sdpMLineIndex: payload.sdpMLineIndex,
        };
        if (remoteDescSet) {
          try { await pc.addIceCandidate(new RTCIceCandidate(candObj)); } catch {}
        } else {
          pendingIceCandidates.push(candObj);
        }
      }
    }

    function openConnection() {
      if (stopped) return;
      closeSocketOnly();
      onStateMessage?.('connecting', 'Connecting to signaling server...', false);
      const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
      ws = new WebSocket(`${proto}//${location.host}/ws`);

      ws.onopen = () => {
        const cleanPin = (pin || '').trim();
        const pinHash = cleanPin ? sha256Hex(`${roomId}:${cleanPin}`) : '';
        const joinPayload = { type: 'join_viewer', roomId, pinHash };
        if (useAccountToken && authToken) {
          joinPayload.authToken = authToken;
        }
        ws.send(JSON.stringify(joinPayload));
        heartbeatTimer = setInterval(() => {
          if (ws && ws.readyState === WebSocket.OPEN) {
            ws.send(JSON.stringify({ type: 'ping' }));
          }
        }, 20000);
      };

      ws.onmessage = async (event) => {
        if (stopped) return;
        let msg;
        try { msg = JSON.parse(event.data); } catch { return; }

        switch (msg.type) {
          case 'auth_required':
            clearReconnectTimers();
            onAuthError?.(`"${msg.deviceName || roomId}" requires a PIN to watch.`, true);
            break;
          case 'auth_failed':
            clearReconnectTimers();
            onAuthError?.(msg.message || 'Incorrect PIN.', false);
            break;
          case 'room_error':
            if (msg.code === 'OFFLINE' && (joinedOnce || autoRetryOffline)) {
              scheduleAutoReconnect(msg.message || 'Camera is offline.');
            } else {
              clearReconnectTimers();
              onRoomError?.(msg.message || 'Camera is offline.');
            }
            break;
          case 'joined':
            joinedOnce = true;
            reconnectAttempt = 0;
            clearReconnectTimers();
            lastIceServers = msg.iceServers || [];
            onJoined?.(msg);
            if (msg.latestStatus) {
              onCameraStatus?.(msg.latestStatus);
            }
            createPeer(lastIceServers);
            break;
          case 'signal':
            try {
              await handleSignal(msg.payload);
            } catch (err) {
              onStateMessage?.('error', `WebRTC handshake error: ${err.message}`, true);
            }
            break;
          case 'control':
            if (msg.payload && msg.payload.action === 'status') {
              onCameraStatus?.(msg.payload);
            }
            break;
          case 'camera_offline':
            closePeer();
            onOffline?.('Camera went offline.');
            scheduleAutoReconnect('Camera offline.');
            break;
        }
      };

      ws.onclose = () => {
        closeSocketOnly();
        if (!stopped) {
          onOffline?.('Signaling disconnected.');
          if (joinedOnce || autoRetryOffline) {
            scheduleAutoReconnect('Server connection dropped.');
          }
        }
      };
    }

    function start() {
      stopped = false;
      reconnectAttempt = 0;
      clearReconnectTimers();
      openConnection();
    }

    function reconnectNow() {
      if (stopped) stopped = false;
      reconnectAttempt = 0;
      clearReconnectTimers();
      closePeer();
      openConnection();
    }

    function stop() {
      stopped = true;
      talkbackWanted = false;
      clearReconnectTimers();
      stopLocalTalkStream();
      closePeer();
      closeSocketOnly();
    }

    return { start, reconnectNow, stop, sendControl, setTalkbackEnabled };
  }

  // --- Single View State ---
  let singleClient = null;
  let currentRoomId = '';
  let currentPin = '';
  let currentLabel = '';
  let currentUsesAccount = false;
  let videoRotation = 0;
  let videoMirrored = false;
  let talkbackActive = false;
  let remoteTouchActive = true;
  let pointerStart = null;
  let lastWheelSentAt = 0;
  let zoomDebounceTimer = null;
  let exposureDebounceTimer = null;
  let mediaRecorder = null;
  let recordedChunks = [];
  let recordTimer = null;
  let recordStartedAt = 0;
  let cameraState = {
    source: 'camera',
    lens: 'back',
    torchEnabled: false,
    hasFlash: true,
    zoomRatio: 1.0,
    minZoom: 1.0,
    maxZoom: 4.0,
    micEnabled: true,
    quality: 'fhd_1080',
    orientationMode: 'auto',
    exposureIndex: 0,
    minExposure: 0,
    maxExposure: 0,
    remoteControlSupported: true,
    remoteControlEnabled: false,
  };

  function renderServerDiagnostics(diag) {
    if (!els.serverDiagnosticsBar || !diag) return;
    const isLocalHost =
      location.hostname === 'localhost' ||
      location.hostname === '127.0.0.1' ||
      /^192\.168\.|^10\.|^172\.(1[6-9]|2\d|3[01])\./.test(location.hostname);
    const hasCustomTurn = Boolean(loadCustomTurnConfig().url);
    const turnReady = Boolean(diag.hasTurn) || hasCustomTurn;
    const parts = [];
    let isWarn = false;

    if (diag.persistent) {
      parts.push('Database: PostgreSQL (Permanent ✓)');
    } else if (!isLocalHost) {
      isWarn = true;
      parts.push('Database: Temporary JSON — set DATABASE_URL on Render or accounts wipe on restart');
    } else {
      parts.push('Database: Local JSON');
    }

    if (turnReady) {
      parts.push(hasCustomTurn && !diag.hasTurn ? 'NAT Relay: Custom TURN ✓' : 'NAT Relay: TURN Ready ✓');
    } else {
      isWarn = true;
      parts.push('NAT: STUN only (add TURN below if mobile 4G/5G fails)');
    }

    els.serverDiagnosticsBar.hidden = false;
    els.serverDiagnosticsBar.className = `diag-bar ${isWarn ? 'warn' : 'ok'}`;
    els.serverDiagnosticsBar.textContent = parts.join(' • ');
  }

  async function refreshServerDiagnostics() {
    try {
      const res = await fetch('/health');
      if (!res.ok) return;
      const data = await res.json();
      renderServerDiagnostics(data);
    } catch {}
  }

  function updateRecordUI(recording) {
    if (!els.recordBtn) return;
    els.recordBtn.classList.toggle('recording', recording);
    els.recordIcon.textContent = recording ? '⏹️' : '⏺️';
    if (!recording) {
      els.recordLabel.textContent = 'Record';
      return;
    }
    const elapsedSec = Math.max(0, Math.floor((Date.now() - recordStartedAt) / 1000));
    const mm = String(Math.floor(elapsedSec / 60)).padStart(2, '0');
    const ss = String(elapsedSec % 60).padStart(2, '0');
    els.recordLabel.textContent = `${mm}:${ss}`;
  }

  function stopRecording() {
    if (recordTimer) {
      clearInterval(recordTimer);
      recordTimer = null;
    }
    if (mediaRecorder && mediaRecorder.state !== 'inactive') {
      try { mediaRecorder.stop(); } catch {}
    } else {
      mediaRecorder = null;
      updateRecordUI(false);
    }
  }

  function startRecording() {
    const stream = els.remoteVideo.srcObject;
    if (!stream || typeof MediaRecorder === 'undefined') {
      alert('Video stream is not active yet or recording is unsupported in this browser.');
      return;
    }
    const candidates = [
      'video/webm;codecs=vp9,opus',
      'video/webm;codecs=h264,opus',
      'video/webm;codecs=vp8,opus',
      'video/webm',
    ];
    const mimeType = candidates.find((m) => MediaRecorder.isTypeSupported(m)) || '';
    recordedChunks = [];
    try {
      mediaRecorder = mimeType ? new MediaRecorder(stream, { mimeType }) : new MediaRecorder(stream);
    } catch {
      alert('Unable to start recording in this browser.');
      return;
    }
    mediaRecorder.ondataavailable = (ev) => {
      if (ev.data && ev.data.size > 0) recordedChunks.push(ev.data);
    };
    mediaRecorder.onstop = () => {
      if (recordTimer) {
        clearInterval(recordTimer);
        recordTimer = null;
      }
      if (recordedChunks.length > 0) {
        const blob = new Blob(recordedChunks, { type: mimeType || 'video/webm' });
        const url = URL.createObjectURL(blob);
        const link = document.createElement('a');
        link.href = url;
        link.download = `pocketcam-${currentRoomId || 'clip'}-${Date.now()}.webm`;
        link.click();
        setTimeout(() => URL.revokeObjectURL(url), 3000);
      }
      recordedChunks = [];
      mediaRecorder = null;
      updateRecordUI(false);
    };
    recordStartedAt = Date.now();
    mediaRecorder.start(1000);
    updateRecordUI(true);
    recordTimer = setInterval(() => updateRecordUI(true), 1000);
  }

  function updateTalkbackUI(active) {
    talkbackActive = Boolean(active);
    if (!els.talkBtn) return;
    els.talkBtn.classList.toggle('active', talkbackActive);
    els.talkLabel.textContent = talkbackActive ? 'Talking On' : 'Talk Off';
  }

  // --- Multi-View Grid State ---
  const gridTiles = new Map(); // roomId -> { el, client, isAccountDevice, statusText, ... }
  let gridMode = 'guest'; // 'account' | 'guest'

  function setStatus(state, subtitle) {
    els.statusDot.className = 'brand-dot ' + state;
    els.connectionSubtitle.textContent = subtitle;
  }

  function showError(message) {
    els.connectError.textContent = message;
    els.connectError.hidden = false;
  }

  function clearError() {
    els.connectError.hidden = true;
    els.connectError.textContent = '';
  }

  function deviceInitials(name) {
    const clean = String(name || 'P').trim();
    if (!clean) return 'P';
    const words = clean.split(/\s+/).filter(Boolean);
    if (words.length >= 2) {
      return (words[0][0] + words[1][0]).toUpperCase();
    }
    return clean.slice(0, 2).toUpperCase();
  }

  function formatShortTime(ts) {
    if (!ts) return '';
    try {
      return new Date(ts).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    } catch {
      return '';
    }
  }

  function mountDiagInto(targetContainer) {
    if (!els.sharedDiagSection || !targetContainer) return;
    if (els.sharedDiagSection.parentElement !== targetContainer) {
      targetContainer.appendChild(els.sharedDiagSection);
    }
  }

  function mountViewerStageInDm(deviceId) {
    activeVideoDeviceId = deviceId || '';
    if (els.viewerStage && els.dmViewerMount && els.viewerStage.parentElement !== els.dmViewerMount) {
      els.dmViewerMount.appendChild(els.viewerStage);
    }
    if (els.dmVideoHost) els.dmVideoHost.hidden = false;
    if (els.dmLiveSnapBtn) els.dmLiveSnapBtn.hidden = false;
    refreshActiveDmHeader();
  }

  function mountViewerStageStandalone() {
    activeVideoDeviceId = '';
    if (els.viewerStage && els.mainArea && els.viewerStage.parentElement !== els.mainArea) {
      els.mainArea.insertBefore(els.viewerStage, els.multiStage || null);
    }
    if (els.dmVideoHost) els.dmVideoHost.hidden = true;
    if (els.dmLiveSnapBtn) els.dmLiveSnapBtn.hidden = true;
    refreshActiveDmHeader();
  }

  function stopDmVideoCall() {
    if (!activeVideoDeviceId) return;
    stopRecording();
    updateTalkbackUI(false);
    stopSingleClient();
    els.viewerStage.hidden = true;
    mountViewerStageStandalone();
    setStatus(authToken ? 'live' : '', authUser ? `@${authUser.username}` : 'Linked Devices & Direct Chat');
  }

  function openLightbox(imageUrl, captionText) {
    if (!els.imageLightbox || !imageUrl) return;
    els.lightboxImg.src = imageUrl;
    els.lightboxCaption.textContent = captionText || 'Snapshot';
    if (els.lightboxDownloadLink) {
      els.lightboxDownloadLink.href = imageUrl;
      els.lightboxDownloadLink.download = `pocketcam-chat-${Date.now()}.jpg`;
    }
    els.imageLightbox.hidden = false;
  }

  function closeLightbox() {
    if (els.imageLightbox) {
      els.imageLightbox.hidden = true;
      els.lightboxImg.src = '';
    }
  }

  function captureVideoFrameJpeg(videoEl, deg, mirrored = false) {
    if (!videoEl || !videoEl.videoWidth || !videoEl.videoHeight) return null;
    const rot = ((deg % 360) + 360) % 360;
    const swap = rot === 90 || rot === 270;
    const rawW = swap ? videoEl.videoHeight : videoEl.videoWidth;
    const rawH = swap ? videoEl.videoWidth : videoEl.videoHeight;
    const maxDim = 720;
    const scale = Math.min(1, maxDim / Math.max(rawW, rawH));
    const outW = Math.max(2, Math.round(rawW * scale));
    const outH = Math.max(2, Math.round(rawH * scale));

    const canvas = document.createElement('canvas');
    canvas.width = outW;
    canvas.height = outH;
    const ctx = canvas.getContext('2d');
    ctx.translate(outW / 2, outH / 2);
    ctx.rotate((rot * Math.PI) / 180);
    if (mirrored) ctx.scale(-1, 1);
    const drawW = swap ? outH : outW;
    const drawH = swap ? outW : outH;
    ctx.drawImage(videoEl, -drawW / 2, -drawH / 2, drawW, drawH);
    return canvas.toDataURL('image/jpeg', 0.8);
  }

  function compressImageFileJpeg(file) {
    return new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onerror = () => reject(new Error('Could not read file.'));
      reader.onload = () => {
        const img = new Image();
        img.onerror = () => reject(new Error('Invalid image file.'));
        img.onload = () => {
          const maxDim = 720;
          const scale = Math.min(1, maxDim / Math.max(img.width || 1, img.height || 1));
          const w = Math.max(2, Math.round((img.width || 1) * scale));
          const h = Math.max(2, Math.round((img.height || 1) * scale));
          const canvas = document.createElement('canvas');
          canvas.width = w;
          canvas.height = h;
          const ctx = canvas.getContext('2d');
          ctx.drawImage(img, 0, 0, w, h);
          resolve(canvas.toDataURL('image/jpeg', 0.8));
        };
        img.src = String(reader.result || '');
      };
      reader.readAsDataURL(file);
    });
  }

  function updateAuthUI() {
    const loggedIn = Boolean(authToken && authUser);
    els.accountBadge.hidden = !loggedIn;
    els.signOutBtn.hidden = !loggedIn;
    els.navChatsBtn.hidden = !loggedIn;

    if (loggedIn) {
      els.accountBadge.textContent = `@${authUser.username}`;
      els.signedInHeading.textContent = `@${authUser.username}`;
      els.authForm.hidden = true;
      mountDiagInto(els.dmDrawerDiagMount);
      const guestVisible = !els.connectCard.hidden && !els.guestPanel.hidden;
      const standaloneWatch = !els.viewerStage.hidden && !activeVideoDeviceId;
      const gridVisible = !els.multiStage.hidden;
      if (!guestVisible && !standaloneWatch && !gridVisible) {
        els.connectCard.hidden = true;
        els.dmWorkspace.hidden = false;
      }
      renderStoryStrip();
      renderAccountDevicesList();
      refreshActiveDmHeader();
    } else {
      els.authForm.hidden = false;
      els.dmWorkspace.hidden = true;
      mountDiagInto(els.connectCard);
      accountDevices = [];
      selectedChatDeviceId = '';
      activeVideoDeviceId = '';
      chatMessagesByDevice.clear();
      unreadDeviceIds.clear();
      els.dmEmptyPane.hidden = false;
      els.dmActivePane.hidden = true;
      if (els.viewerStage.hidden && els.multiStage.hidden) {
        els.connectCard.hidden = false;
      }
    }
  }

  function setAuthSession(token, user) {
    authToken = token || '';
    authUser = user || null;
    try {
      if (authToken && authUser) {
        localStorage.setItem(STORAGE_AUTH_TOKEN, authToken);
        localStorage.setItem(STORAGE_AUTH_USER, JSON.stringify(authUser));
      } else {
        localStorage.removeItem(STORAGE_AUTH_TOKEN);
        localStorage.removeItem(STORAGE_AUTH_USER);
      }
    } catch {}
    updateAuthUI();
    if (authToken && authUser) {
      connectDashboardSocket();
    } else {
      disconnectDashboardSocket();
    }
  }

  function disconnectDashboardSocket() {
    clearTimeout(dashReconnectTimer);
    clearInterval(dashPingTimer);
    if (dashWs) {
      try { dashWs.close(); } catch {}
      dashWs = null;
    }
  }

  function closePairingBox() {
    clearInterval(pairCountdownTimer);
    pairCountdownTimer = null;
    activePairUrl = '';
    activePairExpiresAt = 0;
    if (els.pairBox) els.pairBox.hidden = true;
  }

  function updatePairCountdown() {
    if (!els.pairExpiryNote || !activePairExpiresAt) return;
    const remSec = Math.max(0, Math.floor((activePairExpiresAt - Date.now()) / 1000));
    if (remSec <= 0) {
      els.pairExpiryNote.textContent = 'Expired — tap New Code to generate another.';
      clearInterval(pairCountdownTimer);
      pairCountdownTimer = null;
      return;
    }
    const m = String(Math.floor(remSec / 60)).padStart(2, '0');
    const s = String(remSec % 60).padStart(2, '0');
    els.pairExpiryNote.textContent = `Expires in ${m}:${s} (single-use)`;
  }

  async function requestNewPairingCode() {
    if (!authToken) return;
    if (els.generatePairBtn) els.generatePairBtn.disabled = true;
    if (els.refreshPairBtn) els.refreshPairBtn.disabled = true;
    try {
      const res = await fetch('/api/pairing/create', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${authToken}`,
        },
        body: JSON.stringify({ ttlMinutes: 15 }),
      });
      if (!res.ok) {
        const err = await res.json().catch(() => ({}));
        alert(err.error || 'Unable to generate pairing code.');
        return;
      }
      const data = await res.json();
      activePairUrl = data.pairUrl || `${location.origin}/pair/${data.code}`;
      activePairExpiresAt = data.expiresAt || Date.now() + 15 * 60 * 1000;
      if (els.pairQrImg) els.pairQrImg.src = data.qrDataUrl || '';
      if (els.pairCodeDisplay) els.pairCodeDisplay.textContent = data.code || '------';
      if (els.pairBox) els.pairBox.hidden = false;
      clearInterval(pairCountdownTimer);
      updatePairCountdown();
      pairCountdownTimer = setInterval(updatePairCountdown, 1000);
    } catch {
      alert('Network error generating pairing code.');
    } finally {
      if (els.generatePairBtn) els.generatePairBtn.disabled = false;
      if (els.refreshPairBtn) els.refreshPairBtn.disabled = false;
    }
  }

  function appendChatMessageLocal(message) {
    if (!message || !message.deviceId) return;
    const list = chatMessagesByDevice.get(message.deviceId) || [];
    if (!list.some((m) => m.id === message.id)) {
      list.push(message);
      if (list.length > 100) list.splice(0, list.length - 100);
      chatMessagesByDevice.set(message.deviceId, list);
    }
    const dev = accountDevices.find((d) => d.deviceId === message.deviceId);
    if (dev) {
      dev.lastMessage = {
        id: message.id,
        senderRole: message.senderRole,
        senderName: message.senderName,
        kind: message.kind,
        text: message.text,
        createdAt: message.createdAt,
      };
    }
  }

  function connectDashboardSocket() {
    disconnectDashboardSocket();
    if (!authToken) return;

    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    dashWs = new WebSocket(`${proto}//${location.host}/ws`);

    dashWs.onopen = () => {
      dashWs.send(JSON.stringify({ type: 'subscribe_dashboard', authToken }));
      if (selectedChatDeviceId) {
        dashWs.send(JSON.stringify({ type: 'fetch_chat', deviceId: selectedChatDeviceId }));
      }
      dashPingTimer = setInterval(() => {
        if (dashWs && dashWs.readyState === WebSocket.OPEN) {
          dashWs.send(JSON.stringify({ type: 'ping' }));
        }
      }, 20000);
    };

    dashWs.onmessage = (event) => {
      let msg;
      try { msg = JSON.parse(event.data); } catch { return; }
      if (msg.type === 'devices_snapshot') {
        const prevCount = accountDevices.length;
        accountDevices = Array.isArray(msg.devices) ? msg.devices : [];
        if (msg.diagnostics) renderServerDiagnostics(msg.diagnostics);
        if (accountDevices.length > prevCount && els.pairBox && !els.pairBox.hidden && els.pairExpiryNote) {
          clearInterval(pairCountdownTimer);
          pairCountdownTimer = null;
          els.pairExpiryNote.textContent = 'Device enrolled ✓ — Tap New Code to pair another phone.';
        }
        if (selectedChatDeviceId && !accountDevices.some((d) => d.deviceId === selectedChatDeviceId)) {
          if (activeVideoDeviceId === selectedChatDeviceId) {
            stopDmVideoCall();
          }
          selectedChatDeviceId = '';
          els.dmWorkspace?.classList.remove('mobile-thread-open');
          els.dmActivePane.hidden = true;
          els.dmEmptyPane.hidden = false;
        }
        renderStoryStrip();
        renderAccountDevicesList();
        refreshActiveDmHeader();
        syncAccountGridTiles();
      } else if (msg.type === 'chat_history') {
        if (msg.deviceId && Array.isArray(msg.messages)) {
          chatMessagesByDevice.set(msg.deviceId, msg.messages);
          if (msg.deviceId === selectedChatDeviceId) {
            renderActiveDmMessages();
          }
        }
      } else if (msg.type === 'chat_message' || msg.type === 'chat_sent') {
        const message = msg.message;
        if (!message) return;
        appendChatMessageLocal(message);
        if (message.deviceId === selectedChatDeviceId) {
          renderActiveDmMessages();
        } else if (message.senderRole === 'device') {
          unreadDeviceIds.add(message.deviceId);
        }
        renderStoryStrip();
        renderAccountDevicesList();
      } else if (msg.type === 'chat_error') {
        if (msg.message) alert(msg.message);
      } else if (msg.type === 'dashboard_auth_error') {
        setAuthSession('', null);
      }
    };

    dashWs.onclose = () => {
      clearInterval(dashPingTimer);
      if (authToken) {
        dashReconnectTimer = setTimeout(connectDashboardSocket, 3000);
      }
    };
  }

  async function verifySavedAuthOnLoad() {
    if (!authToken) {
      updateAuthUI();
      return;
    }
    try {
      const res = await fetch('/api/auth/me', {
        headers: { Authorization: `Bearer ${authToken}` },
      });
      if (!res.ok) {
        setAuthSession('', null);
        return;
      }
      const data = await res.json();
      if (data.diagnostics) renderServerDiagnostics(data.diagnostics);
      setAuthSession(authToken, data.user);
    } catch {
      updateAuthUI();
      connectDashboardSocket();
    }
  }

  function renderStoryStrip() {
    if (!els.dmStoryStrip) return;
    els.dmStoryStrip.innerHTML = '';
    if (accountDevices.length === 0) {
      els.dmStoryStrip.hidden = true;
      return;
    }
    els.dmStoryStrip.hidden = false;
    const sorted = [...accountDevices].sort((a, b) => Number(b.online) - Number(a.online));
    for (const dev of sorted) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = `dm-story-chip ${dev.online ? 'online' : ''} ${
        dev.deviceId === selectedChatDeviceId ? 'active' : ''
      }`;
      btn.title = `${dev.deviceName} (${dev.roomId})`;

      const avatar = document.createElement('div');
      avatar.className = `dm-avatar ${dev.online ? 'online' : ''}`;
      const initials = document.createElement('span');
      initials.className = 'dm-avatar-initials';
      initials.textContent = deviceInitials(dev.deviceName);
      const dot = document.createElement('span');
      dot.className = `dm-presence-dot ${dev.online ? 'online' : ''}`;
      avatar.append(initials, dot);

      const label = document.createElement('span');
      label.className = 'dm-story-name';
      label.textContent = dev.deviceName || dev.roomId;

      btn.append(avatar, label);
      btn.addEventListener('click', () => openDmThread(dev.deviceId, false));
      els.dmStoryStrip.appendChild(btn);
    }
  }

  function formatLastMessagePreview(dev) {
    const lm = dev.lastMessage;
    if (lm) {
      const prefix = lm.senderRole === 'owner' ? 'You: ' : '';
      if (lm.kind === 'snapshot') {
        return lm.text ? `${prefix}📸 ${lm.text}` : `${prefix}📸 Snapshot`;
      }
      return `${prefix}${lm.text}`;
    }
    if (dev.online) {
      const mode = dev.source === 'screen' ? 'Screen Share Ready' : dev.lens === 'front' ? 'Front Cam Live' : 'Back Cam Live';
      return `${dev.roomId} • ${mode}`;
    }
    return `${dev.roomId} • Seen ${formatLastSeen(dev.lastSeenAt)}`;
  }

  function renderAccountDevicesList() {
    els.accountDevicesList.innerHTML = '';
    els.noAccountDevicesNote.hidden = accountDevices.length > 0;
    els.openAccountGridBtn.disabled = accountDevices.length === 0;

    const q = dmSearchQuery.trim().toLowerCase();
    const filtered = accountDevices.filter((d) => {
      if (!q) return true;
      return (
        String(d.deviceName || '').toLowerCase().includes(q) ||
        String(d.roomId || '').toLowerCase().includes(q)
      );
    });

    for (const dev of filtered) {
      const item = document.createElement('div');
      item.className = `dm-thread-item ${dev.deviceId === selectedChatDeviceId ? 'active' : ''}`;

      const avatar = document.createElement('div');
      avatar.className = `dm-avatar sm ${dev.online ? 'online' : ''}`;
      const initials = document.createElement('span');
      initials.className = 'dm-avatar-initials';
      initials.textContent = deviceInitials(dev.deviceName);
      const dot = document.createElement('span');
      dot.className = `dm-presence-dot ${dev.online ? 'online' : ''}`;
      avatar.append(initials, dot);

      const mid = document.createElement('div');
      mid.className = 'dm-thread-mid';

      const top = document.createElement('div');
      top.className = 'dm-thread-top';
      const title = document.createElement('span');
      title.className = 'dm-thread-title';
      title.textContent = dev.deviceName || dev.roomId;
      const time = document.createElement('span');
      time.className = 'dm-thread-time';
      time.textContent = dev.lastMessage?.createdAt
        ? formatShortTime(dev.lastMessage.createdAt)
        : dev.online
          ? 'Live'
          : formatLastSeen(dev.lastSeenAt);
      top.append(title, time);

      const metaRow = document.createElement('div');
      metaRow.className = 'dm-thread-meta-row';
      const preview = document.createElement('div');
      const isUnread = unreadDeviceIds.has(dev.deviceId);
      preview.className = `dm-thread-preview ${isUnread ? 'unread' : ''}`;
      preview.textContent = formatLastMessagePreview(dev);
      metaRow.appendChild(preview);
      if (isUnread) {
        const udot = document.createElement('span');
        udot.className = 'dm-unread-dot';
        metaRow.appendChild(udot);
      }

      mid.append(top, metaRow);

      const quick = document.createElement('div');
      quick.className = 'dm-thread-quick';

      const callBtn = document.createElement('button');
      callBtn.type = 'button';
      callBtn.className = 'tile-btn';
      callBtn.textContent = '📹';
      callBtn.title = dev.online ? 'Open live video in chat' : 'Camera is offline';
      callBtn.disabled = !dev.online;
      callBtn.addEventListener('click', (e) => {
        e.stopPropagation();
        openDmThread(dev.deviceId, true);
      });

      const delBtn = document.createElement('button');
      delBtn.type = 'button';
      delBtn.className = 'tile-btn danger-hover';
      delBtn.textContent = '✕';
      delBtn.title = 'Unlink device from account';
      delBtn.addEventListener('click', async (e) => {
        e.stopPropagation();
        if (!confirm(`Unlink "${dev.deviceName}" from your account?`)) return;
        await fetch(`/api/devices/${encodeURIComponent(dev.deviceId)}`, {
          method: 'DELETE',
          headers: { Authorization: `Bearer ${authToken}` },
        }).catch(() => {});
      });

      quick.append(callBtn, delBtn);
      item.append(avatar, mid, quick);
      item.addEventListener('click', () => openDmThread(dev.deviceId, false));
      els.accountDevicesList.appendChild(item);
    }
  }

  function refreshActiveDmHeader() {
    if (!selectedChatDeviceId) return;
    const dev = accountDevices.find((d) => d.deviceId === selectedChatDeviceId);
    if (!dev) return;

    els.dmHeaderInitials.textContent = deviceInitials(dev.deviceName);
    els.dmHeaderAvatar.classList.toggle('online', Boolean(dev.online));
    els.dmHeaderPresenceDot.classList.toggle('online', Boolean(dev.online));
    els.dmThreadTitle.textContent = dev.deviceName || dev.roomId;

    if (dev.online) {
      const bat = dev.batteryLevel >= 0 ? ` • ${dev.isCharging ? '⚡' : '🔋'}${dev.batteryLevel}%` : '';
      const mode = dev.source === 'screen' ? 'Screen Share' : dev.lens === 'front' ? 'Front Cam' : 'Back Cam';
      els.dmThreadSub.textContent = `Online • ${dev.roomId} • ${mode}${bat}`;
    } else {
      els.dmThreadSub.textContent = `Offline • ${dev.roomId} • Last seen ${formatLastSeen(dev.lastSeenAt)}`;
    }

    const isInVideoCall = activeVideoDeviceId === dev.deviceId && !els.viewerStage.hidden;
    els.dmCallBtn.textContent = isInVideoCall ? '⏹ End Video' : '📹 Live Video';
    els.dmCallBtn.disabled = !isInVideoCall && !dev.online;
    els.dmMessageInput.placeholder = `Message ${dev.deviceName || dev.roomId}...`;
  }

  function renderActiveDmMessages() {
    if (!els.dmMessagesList) return;
    els.dmMessagesList.innerHTML = '';
    const dev = accountDevices.find((d) => d.deviceId === selectedChatDeviceId);
    const messages = chatMessagesByDevice.get(selectedChatDeviceId) || [];

    const intro = document.createElement('div');
    intro.className = 'dm-thread-intro';
    intro.textContent = dev
      ? `Linked device "${dev.deviceName}" • Unique ID ${dev.roomId}. Messages, snapshots & live video stay inside this device thread.`
      : 'Messages, snapshots & live video stay inside this device thread.';
    els.dmMessagesList.appendChild(intro);

    for (const msg of messages) {
      const row = document.createElement('div');
      row.className = `dm-msg-row ${msg.senderRole === 'owner' ? 'outgoing' : 'incoming'}`;

      const bubble = document.createElement('div');
      const hasImage = msg.kind === 'snapshot' && msg.imageDataUrl;
      bubble.className = `dm-bubble ${hasImage ? 'has-image' : ''}`;

      if (hasImage) {
        const img = document.createElement('img');
        img.className = 'dm-bubble-img';
        img.src = msg.imageDataUrl;
        img.alt = msg.text || 'Camera snapshot';
        img.addEventListener('click', () => {
          openLightbox(
            msg.imageDataUrl,
            `${msg.senderName || 'Device'} • ${formatShortTime(msg.createdAt)}`
          );
        });
        bubble.appendChild(img);
        if (msg.text) {
          const cap = document.createElement('div');
          cap.className = 'dm-bubble-caption';
          cap.textContent = msg.text;
          bubble.appendChild(cap);
        }
      } else {
        bubble.textContent = msg.text || '';
      }

      const meta = document.createElement('div');
      meta.className = 'dm-msg-time';
      meta.textContent = `${msg.senderRole === 'owner' ? 'You' : msg.senderName || 'Device'} • ${formatShortTime(
        msg.createdAt
      )}`;

      row.append(bubble, meta);
      els.dmMessagesList.appendChild(row);
    }

    if (els.dmMessagesScroll) {
      els.dmMessagesScroll.scrollTop = els.dmMessagesScroll.scrollHeight;
    }
  }

  async function fetchChatHistory(deviceId) {
    if (!deviceId || !authToken) return;
    if (dashWs && dashWs.readyState === WebSocket.OPEN) {
      dashWs.send(JSON.stringify({ type: 'fetch_chat', deviceId }));
      return;
    }
    try {
      const res = await fetch(`/api/chat/${encodeURIComponent(deviceId)}`, {
        headers: { Authorization: `Bearer ${authToken}` },
      });
      if (!res.ok) return;
      const data = await res.json();
      if (Array.isArray(data.messages)) {
        chatMessagesByDevice.set(deviceId, data.messages);
        if (deviceId === selectedChatDeviceId) {
          renderActiveDmMessages();
        }
      }
    } catch {}
  }

  function openDmThread(deviceId, startVideo = false) {
    const dev = accountDevices.find((d) => d.deviceId === deviceId);
    if (!dev) return;

    if (activeVideoDeviceId && activeVideoDeviceId !== deviceId) {
      stopDmVideoCall();
    }

    selectedChatDeviceId = deviceId;
    unreadDeviceIds.delete(deviceId);
    els.connectCard.hidden = true;
    els.multiStage.hidden = true;
    els.dmWorkspace.hidden = false;
    els.dmWorkspace.classList.add('mobile-thread-open');
    els.dmEmptyPane.hidden = true;
    els.dmActivePane.hidden = false;

    renderStoryStrip();
    renderAccountDevicesList();
    refreshActiveDmHeader();
    renderActiveDmMessages();
    fetchChatHistory(deviceId);

    if (startVideo && dev.online) {
      startDmVideoForDevice(dev);
    }
  }

  function startDmVideoForDevice(dev) {
    if (!dev) return;
    mountViewerStageInDm(dev.deviceId);
    if (els.dmVideoCallStatus) {
      els.dmVideoCallStatus.textContent = `Live Video • ${dev.deviceName} (${dev.roomId})`;
    }
    connectToRoom(dev.roomId, '', dev.deviceName, true, dev.deviceId);
  }

  async function sendDmPayload({ kind, text, imageDataUrl }) {
    const targetDeviceId = selectedChatDeviceId;
    if (!targetDeviceId || !authToken) return false;

    if (dashWs && dashWs.readyState === WebSocket.OPEN) {
      dashWs.send(
        JSON.stringify({
          type: 'send_chat',
          deviceId: targetDeviceId,
          kind,
          text: text || '',
          imageDataUrl: imageDataUrl || '',
        })
      );
      return true;
    }

    try {
      const res = await fetch(`/api/chat/${encodeURIComponent(targetDeviceId)}`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${authToken}`,
        },
        body: JSON.stringify({ kind, text: text || '', imageDataUrl: imageDataUrl || '' }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        alert(data.error || 'Failed to send message.');
        return false;
      }
      if (data.message) {
        appendChatMessageLocal(data.message);
        renderActiveDmMessages();
        renderAccountDevicesList();
      }
      return true;
    } catch {
      alert('Network error sending message.');
      return false;
    }
  }

  function updateSpeakerUI() {
    const muted = els.remoteVideo.muted;
    els.speakerIcon.textContent = muted ? '🔇' : '🔊';
    els.speakerLabel.textContent = muted ? 'Speaker Off' : 'Speaker On';
    els.speakerBtn.classList.toggle('active', !muted);
    els.unmuteFloatingBtn.hidden = !muted || els.viewerStage.hidden;
  }

  function applyVideoRotation() {
    const rot = ((videoRotation % 360) + 360) % 360;
    els.rotateLabel.textContent = `Rotate ${rot}°`;
    els.rotateBtn.classList.toggle('active', rot !== 0);
    els.mirrorBtn?.classList.toggle('active', videoMirrored);
    applyElementRotation(els.videoFrame, els.remoteVideo, rot, videoMirrored);
  }

  function isRemoteTouchInteractive() {
    return (
      cameraState.source === 'screen' &&
      cameraState.remoteControlSupported !== false &&
      Boolean(cameraState.remoteControlEnabled) &&
      remoteTouchActive
    );
  }

  function updateTouchOverlayUI() {
    const canTouch = isRemoteTouchInteractive();
    els.videoFrame.classList.toggle('touch-active', canTouch);
    els.remoteTouchToggleBtn.classList.toggle('active', remoteTouchActive);
    els.remoteTouchToggleBtn.textContent = remoteTouchActive
      ? 'Touch Control: ON'
      : 'Touch Control: OFF';
  }

  function applyCameraStatus(status) {
    cameraState = { ...cameraState, ...status };

    const isScreen = cameraState.source === 'screen';
    const isBack = cameraState.lens !== 'front';
    els.lensChip.textContent = isScreen ? 'Screen Share' : isBack ? 'Back Camera' : 'Front Camera';

    els.switchCamBtn.disabled = isScreen;
    els.zoomRow.hidden = isScreen;
    els.zoomSlider.disabled = isScreen;
    els.torchBtn.disabled = isScreen || !cameraState.hasFlash;
    els.torchBtn.classList.toggle('active', !isScreen && Boolean(cameraState.torchEnabled));
    els.torchLabel.textContent = !isScreen && cameraState.torchEnabled ? 'Flash On' : 'Flash Off';

    const rcSupported = cameraState.remoteControlSupported !== false;
    els.remoteTouchDock.hidden = !isScreen || !rcSupported;
    const rcReady = rcSupported && Boolean(cameraState.remoteControlEnabled);
    els.remoteTouchHint.hidden = !isScreen || !rcSupported || rcReady;
    els.remoteTextInput.disabled = !rcReady;
    els.remoteTextSendBtn.disabled = !rcReady;
    document.querySelectorAll('[data-nav]').forEach((btn) => {
      btn.disabled = !rcReady;
    });
    updateTouchOverlayUI();

    els.micIcon.textContent = cameraState.micEnabled ? '🎙️' : '🔇';
    els.micLabel.textContent = cameraState.micEnabled ? 'Cam Mic On' : 'Cam Mic Muted';
    els.micBtn.classList.toggle('active', Boolean(cameraState.micEnabled));

    if (cameraState.quality && els.qualitySelect) {
      const hasOption = Array.from(els.qualitySelect.options).some((o) => o.value === cameraState.quality);
      if (hasOption) {
        els.qualitySelect.value = cameraState.quality;
      }
    }

    if (cameraState.orientationMode && els.orientationSelect) {
      const hasOrient = Array.from(els.orientationSelect.options).some((o) => o.value === cameraState.orientationMode);
      if (hasOrient) {
        els.orientationSelect.value = cameraState.orientationMode;
      }
    }
    if (els.orientationSelect) {
      els.orientationSelect.disabled = isScreen;
    }

    const minExp = Number(cameraState.minExposure || 0);
    const maxExp = Number(cameraState.maxExposure || 0);
    const curExp = Number(cameraState.exposureIndex || 0);
    const expSupported = !isScreen && maxExp > minExp;
    if (els.exposureRow) {
      els.exposureRow.hidden = !expSupported;
      if (expSupported) {
        els.exposureSlider.min = String(minExp);
        els.exposureSlider.max = String(maxExp);
        els.exposureSlider.value = String(curExp);
        els.exposureValue.textContent = curExp > 0 ? `+${curExp}` : String(curExp);
      }
    }

    const minZ = Number(cameraState.minZoom || 1.0);
    const maxZ = Math.max(minZ + 0.1, Number(cameraState.maxZoom || 4.0));
    const curZ = Number(cameraState.zoomRatio || 1.0);
    els.zoomSlider.min = minZ.toFixed(1);
    els.zoomSlider.max = maxZ.toFixed(1);
    els.zoomSlider.value = curZ.toFixed(1);
    els.zoomValue.textContent = curZ.toFixed(1) + 'x';

    if (typeof cameraState.batteryLevel === 'number' && cameraState.batteryLevel >= 0) {
      els.batteryBadge.hidden = false;
      els.batteryBadge.textContent =
        (cameraState.isCharging ? '⚡ ' : '🔋 ') + cameraState.batteryLevel + '%';
    }

    if (typeof cameraState.viewerCount === 'number') {
      els.viewersBadge.hidden = false;
      els.viewersBadge.textContent = `${cameraState.viewerCount} watching`;
    }
  }

  function stopSingleClient() {
    if (singleClient) {
      singleClient.stop();
      singleClient = null;
    }
  }

  function stopAllGridTiles() {
    for (const tile of gridTiles.values()) {
      tile.client?.stop();
    }
    gridTiles.clear();
    els.multiGrid.innerHTML = '';
    els.multiCountBadge.textContent = '0 rooms';
  }

  function showConnectHome() {
    stopRecording();
    updateTalkbackUI(false);
    stopSingleClient();
    stopAllGridTiles();
    mountViewerStageStandalone();
    videoMirrored = false;
    cameraState.source = 'camera';
    cameraState.remoteControlEnabled = false;
    els.remoteTouchDock.hidden = true;
    els.zoomRow.hidden = false;
    els.exposureRow.hidden = true;
    els.videoFrame.classList.remove('touch-active', 'portrait-fit');
    els.videoFrame.style.aspectRatio = '';
    els.viewerStage.hidden = true;
    els.multiStage.hidden = true;

    const loggedIn = Boolean(authToken && authUser);
    if (loggedIn) {
      els.connectCard.hidden = true;
      els.dmWorkspace.hidden = false;
      els.navChatsBtn.hidden = false;
      mountDiagInto(els.dmDrawerDiagMount);
      setStatus('live', `@${authUser.username}`);
    } else {
      els.dmWorkspace.hidden = true;
      els.connectCard.hidden = false;
      els.navChatsBtn.hidden = true;
      mountDiagInto(els.connectCard);
      setStatus('', 'Linked Devices & Direct Chat');
    }

    els.disconnectBtn.hidden = true;
    els.saveCurrentRoomBtn.hidden = true;
    els.multiViewNavBtn.hidden = false;
    els.deviceBadge.hidden = true;
    els.batteryBadge.hidden = true;
    els.viewersBadge.hidden = true;
    els.iceRouteChip.hidden = true;
    els.telemetryChip.hidden = true;
    els.telemetryChip.textContent = 'HD';
    els.qualityStatsInline.textContent = 'Tap video to focus';
    els.singleReconnectBtn.hidden = true;
    els.connectBtn.disabled = false;
    renderSavedRoomsList();
    renderStoryStrip();
    renderAccountDevicesList();
    refreshActiveDmHeader();
  }

  function connectToRoom(roomId, pin, label = '', useAccountToken = false, dmDeviceId = '') {
    clearError();
    stopRecording();
    updateTalkbackUI(false);
    stopSingleClient();
    stopAllGridTiles();

    if (dmDeviceId) {
      mountViewerStageInDm(dmDeviceId);
    } else {
      mountViewerStageStandalone();
    }

    currentRoomId = roomId.trim();
    currentPin = (pin || '').trim();
    currentLabel = (label || '').trim();
    currentUsesAccount = Boolean(useAccountToken);
    videoMirrored = false;
    els.videoFrame.classList.remove('portrait-fit');
    els.videoFrame.style.aspectRatio = '';
    els.iceRouteChip.hidden = true;
    els.singleReconnectBtn.hidden = true;
    els.connectBtn.disabled = true;
    setStatus('connecting', 'Connecting to signaling server...');

    singleClient = createRoomClient({
      roomId: currentRoomId,
      pin: currentPin,
      useAccountToken: currentUsesAccount,
      autoRetryOffline: Boolean(dmDeviceId),
      videoEl: els.remoteVideo,
      onAuthError: (msg) => {
        stopSingleClient();
        els.connectBtn.disabled = false;
        setStatus('error', 'PIN required');
        if (activeVideoDeviceId) {
          stopDmVideoCall();
          alert(msg);
        } else {
          switchHomeTab('guest');
          showError(msg);
          els.pinInput.focus();
        }
      },
      onRoomError: (msg) => {
        stopSingleClient();
        els.connectBtn.disabled = false;
        setStatus('error', 'Camera offline');
        if (activeVideoDeviceId) {
          els.viewerStage.hidden = true;
          mountViewerStageStandalone();
          alert(msg);
        } else {
          showError(msg);
        }
      },
      onJoined: (msg) => {
        videoRotation = getRoomRotation(currentRoomId);
        els.connectCard.hidden = true;
        els.multiStage.hidden = true;
        if (activeVideoDeviceId) {
          els.dmWorkspace.hidden = false;
          els.dmVideoHost.hidden = false;
          els.disconnectBtn.hidden = true;
        } else {
          els.dmWorkspace.hidden = true;
          els.disconnectBtn.hidden = false;
        }
        els.viewerStage.hidden = false;
        els.saveCurrentRoomBtn.hidden = currentUsesAccount;
        els.multiViewNavBtn.hidden = false;
        els.deviceBadge.hidden = false;
        els.deviceBadge.textContent = currentLabel || msg.deviceName || currentRoomId;
        els.waitingBanner.hidden = false;
        els.waitingSpinner.hidden = false;
        els.singleReconnectBtn.hidden = true;
        els.waitingText.textContent = 'Waiting for video & audio stream from camera...';
        els.liveChip.classList.remove('is-live');
        els.liveLabel.textContent = 'CONNECTING';
        setStatus('connecting', 'Negotiating WebRTC...');
        applyVideoRotation();
        updateSpeakerUI();
        refreshActiveDmHeader();
      },
      onLive: () => {
        els.waitingBanner.hidden = true;
        els.singleReconnectBtn.hidden = true;
        els.liveChip.classList.add('is-live');
        els.liveLabel.textContent = 'LIVE';
        setStatus('live', `Live • ${currentLabel || currentRoomId}`);
        if (els.dmVideoCallStatus && activeVideoDeviceId) {
          els.dmVideoCallStatus.textContent = `LIVE • ${currentLabel || currentRoomId}`;
        }
        applyVideoRotation();
        refreshActiveDmHeader();
      },
      onCameraStatus: (st) => applyCameraStatus(st),
      onStats: (st) => {
        const summary = formatVideoTelemetry(st, false);
        if (summary) {
          els.telemetryChip.hidden = false;
          els.telemetryChip.textContent = summary;
          els.qualityStatsInline.textContent = summary;
        }
        if (st.iceRoute) {
          els.iceRouteChip.hidden = false;
          els.iceRouteChip.textContent = st.iceRoute;
        }
      },
      onStateMessage: (dotState, text, showRetry = false) => {
        if (els.viewerStage.hidden) return;
        els.waitingBanner.hidden = false;
        els.waitingSpinner.hidden = dotState === 'error';
        els.waitingText.textContent = text;
        els.singleReconnectBtn.hidden = !showRetry;
        if (els.dmVideoCallStatus && activeVideoDeviceId) {
          els.dmVideoCallStatus.textContent = text;
        }
        if (dotState === 'error') {
          els.liveChip.classList.remove('is-live');
          els.liveLabel.textContent = 'ERROR';
          setStatus('error', text);
        } else {
          els.liveChip.classList.remove('is-live');
          els.liveLabel.textContent = 'RECONNECTING';
          setStatus('connecting', text);
        }
      },
      onOffline: (text) => {
        if (els.viewerStage.hidden) {
          els.connectBtn.disabled = false;
          return;
        }
        stopRecording();
        els.waitingBanner.hidden = false;
        els.waitingSpinner.hidden = false;
        els.singleReconnectBtn.hidden = false;
        els.waitingText.textContent = text;
        if (els.dmVideoCallStatus && activeVideoDeviceId) {
          els.dmVideoCallStatus.textContent = text;
        }
        els.liveChip.classList.remove('is-live');
        els.liveLabel.textContent = 'OFFLINE';
        setStatus('connecting', 'Reconnecting...');
      },
    });
    singleClient.start();
  }

  // --- Guest Saved Rooms UI ---
  function renderSavedRoomsList() {
    const rooms = loadSavedRooms();
    els.savedRoomsSection.hidden = rooms.length === 0;
    els.savedRoomsList.innerHTML = '';

    for (const room of rooms) {
      const item = document.createElement('div');
      item.className = 'saved-room-item';

      const meta = document.createElement('div');
      meta.className = 'saved-room-meta';
      const title = document.createElement('div');
      title.className = 'saved-room-name';
      title.textContent = room.label || room.roomId;
      const sub = document.createElement('div');
      sub.className = 'saved-room-id';
      sub.textContent = room.roomId + (room.pin ? ' • PIN saved' : ' • Ask PIN');
      meta.append(title, sub);

      const actions = document.createElement('div');
      actions.className = 'saved-room-actions';

      const watchBtn = document.createElement('button');
      watchBtn.type = 'button';
      watchBtn.className = 'tile-btn';
      watchBtn.textContent = 'Watch';
      watchBtn.addEventListener('click', () => {
        els.roomInput.value = room.roomId;
        els.pinInput.value = room.pin || '';
        els.labelInput.value = room.label || '';
        connectToRoom(room.roomId, room.pin || '', room.label || '', false);
      });

      const delBtn = document.createElement('button');
      delBtn.type = 'button';
      delBtn.className = 'tile-btn';
      delBtn.textContent = '✕';
      delBtn.title = 'Remove saved room';
      delBtn.addEventListener('click', () => removeSavedRoom(room.roomId));

      actions.append(watchBtn, delBtn);
      item.append(meta, actions);
      els.savedRoomsList.appendChild(item);
    }
  }

  // --- Multi-View Grid Logic ---
  function openMultiView(mode) {
    stopSingleClient();
    stopAllGridTiles();
    mountViewerStageStandalone();

    gridMode = mode || (authToken && authUser ? 'account' : 'guest');
    els.connectCard.hidden = true;
    els.dmWorkspace.hidden = true;
    els.viewerStage.hidden = true;
    els.multiStage.hidden = false;
    els.disconnectBtn.hidden = false;
    els.saveCurrentRoomBtn.hidden = true;
    els.multiViewNavBtn.hidden = true;
    els.navChatsBtn.hidden = !(authToken && authUser);
    els.deviceBadge.hidden = true;
    els.batteryBadge.hidden = true;
    els.viewersBadge.hidden = true;

    if (gridMode === 'account' && authUser) {
      els.multiTitle.textContent = `${authUser.username}'s Cameras Grid`;
      setStatus('live', `${authUser.username}'s Cameras Grid`);
      syncAccountGridTiles();
    } else {
      els.multiTitle.textContent = 'Multi-Camera Grid';
      setStatus('live', 'Multi-Camera Grid');
      const rooms = loadSavedRooms();
      for (const r of rooms) {
        addGridTile({
          roomId: r.roomId,
          pin: r.pin || '',
          label: r.label || r.roomId,
          useAccountToken: false,
          onlineHint: true,
        });
      }
      updateMultiCount();
    }
  }

  function syncAccountGridTiles() {
    if (els.multiStage.hidden || gridMode !== 'account') return;

    const knownIds = new Set(accountDevices.map((d) => d.roomId));
    for (const [roomId, tile] of gridTiles.entries()) {
      if (tile.isAccountDevice && !knownIds.has(roomId)) {
        tile.client?.stop();
        tile.el.remove();
        gridTiles.delete(roomId);
      }
    }

    for (const dev of accountDevices) {
      const existing = gridTiles.get(dev.roomId);
      if (!existing) {
        addGridTile({
          roomId: dev.roomId,
          pin: '',
          label: dev.deviceName,
          useAccountToken: true,
          isAccountDevice: true,
          onlineHint: dev.online,
          lastSeenAt: dev.lastSeenAt,
        });
      } else {
        existing.setOnlineState(dev.online, dev.deviceName, dev.lastSeenAt);
      }
    }
    updateMultiCount();
  }

  function updateMultiCount() {
    const count = gridTiles.size;
    els.multiCountBadge.textContent = `${count} camera${count === 1 ? '' : 's'}`;
    els.multiEmptyState.hidden = count > 0;
  }

  function addGridTile({
    roomId,
    pin,
    label,
    useAccountToken = false,
    isAccountDevice = false,
    onlineHint = true,
    lastSeenAt = 0,
  }) {
    const cleanId = roomId.trim();
    if (!cleanId) return;
    if (gridTiles.has(cleanId)) {
      const existing = gridTiles.get(cleanId);
      existing.client?.stop();
      existing.el.remove();
      gridTiles.delete(cleanId);
    }

    const tileEl = document.createElement('div');
    tileEl.className = 'multi-tile';

    const wrap = document.createElement('div');
    wrap.className = 'multi-tile-video-wrap';

    const videoEl = document.createElement('video');
    videoEl.autoplay = true;
    videoEl.playsInline = true;
    videoEl.muted = true;

    const topOverlay = document.createElement('div');
    topOverlay.className = 'multi-tile-top';

    const liveChip = document.createElement('div');
    liveChip.className = 'live-chip';
    liveChip.innerHTML = '<span class="pulse"></span><span>CONNECTING</span>';
    const chipText = liveChip.querySelector('span:last-child');

    const batteryPill = document.createElement('span');
    batteryPill.className = 'lens-chip';
    batteryPill.textContent = cleanId;
    topOverlay.append(liveChip, batteryPill);

    const statusOverlay = document.createElement('div');
    statusOverlay.className = 'multi-tile-status';
    const statusText = document.createElement('div');
    statusText.textContent = onlineHint ? 'Connecting...' : `Offline • Last seen ${formatLastSeen(lastSeenAt)}`;

    const retryBtn = document.createElement('button');
    retryBtn.type = 'button';
    retryBtn.className = 'tile-btn';
    retryBtn.textContent = 'Retry';
    retryBtn.hidden = true;

    const pinForm = document.createElement('form');
    pinForm.className = 'tile-pin-form';
    pinForm.hidden = true;
    pinForm.innerHTML =
      '<input type="password" inputmode="numeric" placeholder="Enter PIN" required />' +
      '<button type="submit" class="btn-send">Unlock</button>';

    statusOverlay.append(statusText, pinForm, retryBtn);
    wrap.append(videoEl, topOverlay, statusOverlay);

    const bar = document.createElement('div');
    bar.className = 'multi-tile-bar';

    const titleBox = document.createElement('div');
    titleBox.className = 'multi-tile-title';
    const titleStrong = document.createElement('strong');
    titleStrong.textContent = label || cleanId;
    const titleSub = document.createElement('span');
    titleSub.textContent = cleanId;
    titleBox.append(titleStrong, titleSub);

    const actions = document.createElement('div');
    actions.className = 'multi-tile-actions';

    const speakerBtn = document.createElement('button');
    speakerBtn.type = 'button';
    speakerBtn.className = 'tile-btn';
    speakerBtn.textContent = '🔇';
    speakerBtn.title = 'Toggle Speaker';

    const flipBtn = document.createElement('button');
    flipBtn.type = 'button';
    flipBtn.className = 'tile-btn';
    flipBtn.textContent = '🔄';
    flipBtn.title = 'Flip Camera';

    const flashBtn = document.createElement('button');
    flashBtn.type = 'button';
    flashBtn.className = 'tile-btn';
    flashBtn.textContent = '🔦';
    flashBtn.title = 'Toggle Flash';

    const rotateBtn = document.createElement('button');
    rotateBtn.type = 'button';
    rotateBtn.className = 'tile-btn';
    rotateBtn.textContent = '↻';
    rotateBtn.title = 'Rotate 90°';

    const snapBtn = document.createElement('button');
    snapBtn.type = 'button';
    snapBtn.className = 'tile-btn';
    snapBtn.textContent = '📸';
    snapBtn.title = 'Snapshot';

    const expandBtn = document.createElement('button');
    expandBtn.type = 'button';
    expandBtn.className = 'tile-btn';
    expandBtn.textContent = '⤢';
    expandBtn.title = 'Select & Full Control';

    const closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'tile-btn';
    closeBtn.textContent = '✕';
    closeBtn.title = 'Hide from grid';

    actions.append(speakerBtn, flipBtn, flashBtn, rotateBtn, snapBtn, expandBtn, closeBtn);
    bar.append(titleBox, actions);
    tileEl.append(wrap, bar);
    els.multiGrid.appendChild(tileEl);

    let tilePin = pin;
    let tileRot = getRoomRotation(cleanId);
    let tileState = { source: 'camera', torchEnabled: false, hasFlash: false };
    let tileStats = null;
    let startedClient = false;

    const applyTileRot = () => applyElementRotation(wrap, videoEl, tileRot);

    const refreshTilePill = () => {
      const isScreen = tileState.source === 'screen';
      const bat =
        typeof tileState.batteryLevel === 'number' && tileState.batteryLevel >= 0
          ? `${tileState.isCharging ? '⚡' : '🔋'}${tileState.batteryLevel}%`
          : '';
      const compactStats = formatVideoTelemetry(tileStats, true);
      batteryPill.textContent = [
        isScreen ? 'Screen' : tileState.lens === 'front' ? 'Front' : 'Back',
        compactStats,
        bat,
      ]
        .filter(Boolean)
        .join(' • ');
    };

    const client = createRoomClient({
      roomId: cleanId,
      pin: tilePin,
      useAccountToken,
      autoRetryOffline: isAccountDevice || Boolean(onlineHint),
      videoEl,
      onJoined: (msg) => {
        statusOverlay.hidden = false;
        pinForm.hidden = true;
        retryBtn.hidden = true;
        statusText.textContent = 'Waiting for stream...';
        if (!label || label === cleanId) {
          titleStrong.textContent = msg.deviceName || cleanId;
        }
        applyTileRot();
      },
      onAuthError: (msg) => {
        statusOverlay.hidden = false;
        statusText.textContent = msg;
        pinForm.hidden = false;
        retryBtn.hidden = true;
        liveChip.classList.remove('is-live');
        chipText.textContent = 'LOCKED';
      },
      onRoomError: (msg) => {
        startedClient = false;
        statusOverlay.hidden = false;
        statusText.textContent = msg;
        pinForm.hidden = true;
        retryBtn.hidden = false;
        liveChip.classList.remove('is-live');
        chipText.textContent = 'OFFLINE';
      },
      onLive: () => {
        statusOverlay.hidden = true;
        pinForm.hidden = true;
        retryBtn.hidden = true;
        liveChip.classList.add('is-live');
        chipText.textContent = 'LIVE';
        applyTileRot();
      },
      onCameraStatus: (st) => {
        tileState = { ...tileState, ...st };
        const isScreen = tileState.source === 'screen';
        flipBtn.disabled = isScreen;
        flashBtn.disabled = isScreen || !tileState.hasFlash;
        flashBtn.classList.toggle('active', !isScreen && Boolean(tileState.torchEnabled));
        refreshTilePill();
      },
      onStats: (st) => {
        tileStats = st;
        refreshTilePill();
      },
      onStateMessage: (kind, msg, showRetry = false) => {
        statusOverlay.hidden = false;
        statusText.textContent = msg;
        retryBtn.hidden = !(showRetry || kind === 'error');
      },
      onOffline: (msg) => {
        startedClient = false;
        statusOverlay.hidden = false;
        statusText.textContent = msg;
        retryBtn.hidden = false;
        liveChip.classList.remove('is-live');
        chipText.textContent = 'OFFLINE';
      },
    });

    function setOnlineState(isOnline, newLabel, newLastSeen) {
      if (newLabel) titleStrong.textContent = newLabel;
      if (isOnline && !startedClient) {
        startedClient = true;
        statusOverlay.hidden = false;
        statusText.textContent = 'Connecting...';
        retryBtn.hidden = true;
        chipText.textContent = 'CONNECTING';
        client.start();
      } else if (!isOnline) {
        if (startedClient) {
          startedClient = false;
          client.stop();
        }
        statusOverlay.hidden = false;
        statusText.textContent = `Offline • Last seen ${formatLastSeen(newLastSeen)}`;
        retryBtn.hidden = true;
        liveChip.classList.remove('is-live');
        chipText.textContent = 'OFFLINE';
        flipBtn.disabled = true;
        flashBtn.disabled = true;
      }
    }

    pinForm.addEventListener('submit', (e) => {
      e.preventDefault();
      const inputVal = pinForm.querySelector('input').value.trim();
      if (!inputVal) return;
      tilePin = inputVal;
      upsertSavedRoom(cleanId, tilePin, titleStrong.textContent);
      client.stop();
      addGridTile({ roomId: cleanId, pin: tilePin, label: titleStrong.textContent });
    });

    retryBtn.addEventListener('click', () => {
      startedClient = true;
      client.reconnectNow();
    });

    speakerBtn.addEventListener('click', () => {
      videoEl.muted = !videoEl.muted;
      if (!videoEl.muted) videoEl.play().catch(() => {});
      speakerBtn.textContent = videoEl.muted ? '🔇' : '🔊';
      speakerBtn.classList.toggle('active', !videoEl.muted);
    });

    flipBtn.addEventListener('click', () => client.sendControl({ action: 'switch_camera' }));
    flashBtn.addEventListener('click', () =>
      client.sendControl({ action: 'toggle_torch', enabled: !tileState.torchEnabled })
    );

    rotateBtn.addEventListener('click', () => {
      tileRot = (tileRot + 90) % 360;
      setRoomRotation(cleanId, tileRot);
      applyTileRot();
    });

    snapBtn.addEventListener('click', () => downloadSnapshot(videoEl, cleanId, tileRot));

    expandBtn.addEventListener('click', () => {
      if (isAccountDevice && authToken) {
        const matched = accountDevices.find((d) => d.roomId === cleanId);
        if (matched) {
          stopAllGridTiles();
          openDmThread(matched.deviceId, true);
          return;
        }
      }
      connectToRoom(cleanId, tilePin, titleStrong.textContent, useAccountToken);
    });

    closeBtn.addEventListener('click', () => {
      client.stop();
      tileEl.remove();
      gridTiles.delete(cleanId);
      updateMultiCount();
    });

    if (typeof ResizeObserver !== 'undefined') {
      new ResizeObserver(() => applyTileRot()).observe(wrap);
    }

    gridTiles.set(cleanId, { el: tileEl, client, isAccountDevice, setOnlineState });
    updateMultiCount();

    if (onlineHint) {
      startedClient = true;
      client.start();
    } else {
      liveChip.classList.remove('is-live');
      chipText.textContent = 'OFFLINE';
      flipBtn.disabled = true;
      flashBtn.disabled = true;
    }
  }

  // --- Home Tabs & Auth Listeners ---
  function switchHomeTab(tab) {
    const isAccount = tab === 'account';
    els.tabAccountBtn.classList.toggle('active', isAccount);
    els.tabGuestBtn.classList.toggle('active', !isAccount);
    els.accountPanel.hidden = !isAccount;
    els.guestPanel.hidden = isAccount;
  }

  els.tabAccountBtn.addEventListener('click', () => switchHomeTab('account'));
  els.tabGuestBtn.addEventListener('click', () => switchHomeTab('guest'));

  els.authModeToggleBtn.addEventListener('click', () => {
    isRegisterMode = !isRegisterMode;
    els.authError.hidden = true;
    els.authTitle.textContent = isRegisterMode ? 'Create Your PocketCam Account' : 'Sign In to Your Cameras';
    els.authSubmitBtn.textContent = isRegisterMode ? 'Create Account' : 'Sign In';
    els.authModeToggleBtn.textContent = isRegisterMode
      ? 'Already have an account? Sign In'
      : 'Need an account? Create Account';
  });

  els.authForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    els.authError.hidden = true;
    els.authSubmitBtn.disabled = true;
    const prevBtnText = els.authSubmitBtn.textContent;
    els.authSubmitBtn.textContent = 'Connecting...';
    const username = els.authUsernameInput.value.trim();
    const password = els.authPasswordInput.value;
    const endpoint = isRegisterMode ? '/api/auth/register' : '/api/auth/login';
    try {
      const res = await fetch(endpoint, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username, password }),
      });
      const rawText = await res.text();
      let data = null;
      try {
        data = rawText ? JSON.parse(rawText) : null;
      } catch {
        data = null;
      }
      if (!res.ok) {
        const wakeMsg = [502, 503, 504].includes(res.status)
          ? `Server is waking up (${res.status}). Please retry in a few seconds.`
          : `Request failed (${res.status}).`;
        els.authError.textContent = data?.error || wakeMsg;
        els.authError.hidden = false;
        return;
      }
      if (!data?.token || !data?.user) {
        els.authError.textContent = 'Unexpected server response.';
        els.authError.hidden = false;
        return;
      }
      els.authPasswordInput.value = '';
      setAuthSession(data.token, data.user);
      refreshServerDiagnostics();
    } catch {
      els.authError.textContent = 'Network error connecting to server (or server is waking up).';
      els.authError.hidden = false;
    } finally {
      els.authSubmitBtn.disabled = false;
      els.authSubmitBtn.textContent = prevBtnText;
    }
  });

  els.turnSettingsForm?.addEventListener('submit', (e) => {
    e.preventDefault();
    saveCustomTurnConfig({
      url: els.turnUrlInput.value,
      username: els.turnUserInput.value,
      credential: els.turnPassInput.value,
    });
    refreshServerDiagnostics();
    if (els.turnSettingsDetails) {
      els.turnSettingsDetails.open = false;
    }
  });

  els.clearTurnBtn?.addEventListener('click', () => {
    saveCustomTurnConfig(null);
    els.turnUrlInput.value = '';
    els.turnUserInput.value = '';
    els.turnPassInput.value = '';
    refreshServerDiagnostics();
  });

  els.signOutBtn.addEventListener('click', () => {
    closePairingBox();
    stopDmVideoCall();
    setAuthSession('', null);
    showConnectHome();
  });

  els.navChatsBtn?.addEventListener('click', showConnectHome);
  els.openAccountGridBtn.addEventListener('click', () => openMultiView('account'));
  els.generatePairBtn?.addEventListener('click', requestNewPairingCode);
  els.dmEmptyPairBtn?.addEventListener('click', requestNewPairingCode);
  els.refreshPairBtn?.addEventListener('click', requestNewPairingCode);
  els.closePairBoxBtn?.addEventListener('click', closePairingBox);

  els.dmSettingsToggleBtn?.addEventListener('click', () => {
    if (els.dmSettingsDrawer) {
      els.dmSettingsDrawer.hidden = !els.dmSettingsDrawer.hidden;
    }
  });
  els.closeDmSettingsBtn?.addEventListener('click', () => {
    if (els.dmSettingsDrawer) els.dmSettingsDrawer.hidden = true;
  });
  els.openGuestFromDmBtn?.addEventListener('click', () => {
    if (els.dmSettingsDrawer) els.dmSettingsDrawer.hidden = true;
    els.dmWorkspace.hidden = true;
    els.connectCard.hidden = false;
    els.disconnectBtn.hidden = false;
    mountDiagInto(els.connectCard);
    switchHomeTab('guest');
  });

  els.dmSearchInput?.addEventListener('input', () => {
    dmSearchQuery = els.dmSearchInput.value || '';
    renderAccountDevicesList();
  });

  els.dmMobileBackBtn?.addEventListener('click', () => {
    els.dmWorkspace?.classList.remove('mobile-thread-open');
  });

  els.dmCallBtn?.addEventListener('click', () => {
    const dev = accountDevices.find((d) => d.deviceId === selectedChatDeviceId);
    if (!dev) return;
    if (activeVideoDeviceId === dev.deviceId && !els.viewerStage.hidden) {
      stopDmVideoCall();
    } else if (dev.online) {
      startDmVideoForDevice(dev);
    }
  });

  els.dmEndCallBtn?.addEventListener('click', stopDmVideoCall);
  els.dmAddGridBtn?.addEventListener('click', () => openMultiView('account'));

  els.dmUnlinkBtn?.addEventListener('click', async () => {
    const dev = accountDevices.find((d) => d.deviceId === selectedChatDeviceId);
    if (!dev) return;
    if (!confirm(`Unlink "${dev.deviceName}" from your account?`)) return;
    await fetch(`/api/devices/${encodeURIComponent(dev.deviceId)}`, {
      method: 'DELETE',
      headers: { Authorization: `Bearer ${authToken}` },
    }).catch(() => {});
  });

  async function sendLiveVideoFrameToChat() {
    if (!selectedChatDeviceId) return;
    const dataUrl = captureVideoFrameJpeg(els.remoteVideo, videoRotation, videoMirrored);
    if (!dataUrl) {
      alert('Video stream is not ready yet.');
      return;
    }
    const caption = els.dmMessageInput?.value?.trim() || '';
    const ok = await sendDmPayload({ kind: 'snapshot', text: caption, imageDataUrl: dataUrl });
    if (ok && caption && els.dmMessageInput) {
      els.dmMessageInput.value = '';
    }
  }

  els.dmSnapToChatTopBtn?.addEventListener('click', sendLiveVideoFrameToChat);
  els.dmLiveSnapBtn?.addEventListener('click', sendLiveVideoFrameToChat);

  els.dmPhotoBtn?.addEventListener('click', () => {
    if (!selectedChatDeviceId) return;
    els.dmPhotoInput?.click();
  });

  els.dmPhotoInput?.addEventListener('change', async () => {
    const file = els.dmPhotoInput.files && els.dmPhotoInput.files[0];
    els.dmPhotoInput.value = '';
    if (!file) return;
    try {
      const dataUrl = await compressImageFileJpeg(file);
      const caption = els.dmMessageInput?.value?.trim() || '';
      const ok = await sendDmPayload({ kind: 'snapshot', text: caption, imageDataUrl: dataUrl });
      if (ok && caption && els.dmMessageInput) {
        els.dmMessageInput.value = '';
      }
    } catch (err) {
      alert(err?.message || 'Unable to process image.');
    }
  });

  els.dmComposerForm?.addEventListener('submit', async (e) => {
    e.preventDefault();
    const text = els.dmMessageInput?.value?.trim() || '';
    if (!text || !selectedChatDeviceId) return;
    els.dmSendBtn.disabled = true;
    const ok = await sendDmPayload({ kind: 'text', text, imageDataUrl: '' });
    els.dmSendBtn.disabled = false;
    if (ok) {
      els.dmMessageInput.value = '';
      els.dmMessageInput.focus();
    }
  });

  els.lightboxCloseBtn?.addEventListener('click', closeLightbox);
  els.imageLightbox?.addEventListener('click', (e) => {
    if (e.target === els.imageLightbox) closeLightbox();
  });

  els.copyPairLinkBtn?.addEventListener('click', async () => {
    if (!activePairUrl) return;
    try {
      await navigator.clipboard.writeText(activePairUrl);
      const prev = els.copyPairLinkBtn.textContent;
      els.copyPairLinkBtn.textContent = 'Copied!';
      setTimeout(() => {
        els.copyPairLinkBtn.textContent = prev;
      }, 1500);
    } catch {
      window.prompt('Copy this pairing link:', activePairUrl);
    }
  });

  // --- Guest Connect Listeners ---
  els.connectForm.addEventListener('submit', (e) => {
    e.preventDefault();
    const roomId = els.roomInput.value.trim();
    if (!roomId) return;
    const pin = els.pinInput.value.trim();
    const label = els.labelInput.value.trim();
    if (els.saveRoomCheckbox.checked) {
      upsertSavedRoom(roomId, pin, label);
    }
    connectToRoom(roomId, pin, label, false);
  });

  els.disconnectBtn.addEventListener('click', showConnectHome);

  els.saveCurrentRoomBtn.addEventListener('click', () => {
    if (!currentRoomId) return;
    const chosenLabel = window.prompt(
      'Enter a label for this camera room:',
      currentLabel || els.deviceBadge.textContent || currentRoomId
    );
    if (chosenLabel === null) return;
    currentLabel = chosenLabel.trim() || currentRoomId;
    els.deviceBadge.textContent = currentLabel;
    upsertSavedRoom(currentRoomId, currentPin, currentLabel);
  });

  els.multiViewNavBtn.addEventListener('click', () => openMultiView());
  els.watchAllSavedBtn.addEventListener('click', () => openMultiView('guest'));
  els.multiBackBtn.addEventListener('click', showConnectHome);

  els.multiAddForm.addEventListener('submit', (e) => {
    e.preventDefault();
    const roomId = els.multiRoomInput.value.trim();
    if (!roomId) return;
    const pin = els.multiPinInput.value.trim();
    const label = els.multiLabelInput.value.trim();
    upsertSavedRoom(roomId, pin, label);
    addGridTile({ roomId, pin, label });
    els.multiRoomInput.value = '';
    els.multiPinInput.value = '';
    els.multiLabelInput.value = '';
  });

  function toggleSpeaker() {
    els.remoteVideo.muted = !els.remoteVideo.muted;
    if (!els.remoteVideo.muted) {
      els.remoteVideo.play().catch(() => {});
    }
    updateSpeakerUI();
  }

  els.speakerBtn.addEventListener('click', toggleSpeaker);
  els.unmuteFloatingBtn.addEventListener('click', () => {
    els.remoteVideo.muted = false;
    els.remoteVideo.play().catch(() => {});
    updateSpeakerUI();
  });

  els.singleReconnectBtn?.addEventListener('click', () => {
    singleClient?.reconnectNow();
  });

  els.talkBtn?.addEventListener('click', async () => {
    if (!singleClient) return;
    try {
      const enabled = await singleClient.setTalkbackEnabled(!talkbackActive);
      updateTalkbackUI(enabled);
    } catch (err) {
      updateTalkbackUI(false);
      alert(err?.message || 'Unable to access your microphone for Talkback.');
    }
  });

  els.micBtn.addEventListener('click', () => {
    singleClient?.sendControl({ action: 'set_mic', enabled: !cameraState.micEnabled });
  });

  els.switchCamBtn.addEventListener('click', () => {
    singleClient?.sendControl({ action: 'switch_camera' });
  });

  els.torchBtn.addEventListener('click', () => {
    singleClient?.sendControl({ action: 'toggle_torch', enabled: !cameraState.torchEnabled });
  });

  els.rotateBtn.addEventListener('click', () => {
    videoRotation = (videoRotation + 90) % 360;
    setRoomRotation(currentRoomId, videoRotation);
    applyVideoRotation();
  });

  els.mirrorBtn?.addEventListener('click', () => {
    videoMirrored = !videoMirrored;
    applyVideoRotation();
  });

  els.recordBtn?.addEventListener('click', () => {
    if (mediaRecorder && mediaRecorder.state !== 'inactive') {
      stopRecording();
    } else {
      startRecording();
    }
  });

  if (typeof ResizeObserver !== 'undefined') {
    new ResizeObserver(() => applyVideoRotation()).observe(els.videoFrame);
  }
  window.addEventListener('resize', applyVideoRotation);
  document.addEventListener('fullscreenchange', () => setTimeout(applyVideoRotation, 50));

  els.zoomSlider.addEventListener('input', () => {
    const ratio = Number(els.zoomSlider.value);
    els.zoomValue.textContent = ratio.toFixed(1) + 'x';
    clearTimeout(zoomDebounceTimer);
    zoomDebounceTimer = setTimeout(() => {
      singleClient?.sendControl({ action: 'set_zoom', ratio });
    }, 45);
  });

  els.exposureSlider?.addEventListener('input', () => {
    const index = Number(els.exposureSlider.value);
    els.exposureValue.textContent = index > 0 ? `+${index}` : String(index);
    clearTimeout(exposureDebounceTimer);
    exposureDebounceTimer = setTimeout(() => {
      singleClient?.sendControl({ action: 'set_exposure', index });
    }, 60);
  });

  els.qualitySelect?.addEventListener('change', () => {
    const quality = els.qualitySelect.value;
    if (!quality) return;
    singleClient?.sendControl({ action: 'set_quality', quality });
  });

  els.orientationSelect?.addEventListener('change', () => {
    const mode = els.orientationSelect.value;
    if (!mode) return;
    singleClient?.sendControl({ action: 'set_orientation', mode });
  });

  els.gridQualitySelect?.addEventListener('change', () => {
    const quality = els.gridQualitySelect.value;
    if (!quality) return;
    for (const tile of gridTiles.values()) {
      tile.client?.sendControl({ action: 'set_quality', quality });
    }
  });

  els.snapshotBtn.addEventListener('click', () => {
    downloadSnapshot(els.remoteVideo, currentRoomId, videoRotation);
  });

  els.fullscreenBtn.addEventListener('click', () => {
    if (!document.fullscreenElement) {
      els.videoFrame.requestFullscreen?.().catch(() => {});
    } else {
      document.exitFullscreen?.().catch(() => {});
    }
  });

  function mapClientPointToNormalized(clientX, clientY) {
    const video = els.remoteVideo;
    const vw = video.videoWidth;
    const vh = video.videoHeight;
    if (!vw || !vh) return null;

    const rect = video.getBoundingClientRect();
    if (!rect.width || !rect.height) return null;

    const rot = ((videoRotation % 360) + 360) % 360;
    const swap = rot === 90 || rot === 270;
    const effW = swap ? vh : vw;
    const effH = swap ? vw : vh;

    const containerAspect = rect.width / rect.height;
    const videoAspect = effW / effH;

    let renderedW = rect.width;
    let renderedH = rect.height;
    let offsetX = rect.left;
    let offsetY = rect.top;

    if (videoAspect < containerAspect) {
      renderedH = rect.height;
      renderedW = rect.height * videoAspect;
      offsetX = rect.left + (rect.width - renderedW) / 2;
    } else {
      renderedW = rect.width;
      renderedH = rect.width / videoAspect;
      offsetY = rect.top + (rect.height - renderedH) / 2;
    }

    const rx = (clientX - offsetX) / renderedW;
    const ry = (clientY - offsetY) / renderedH;
    if (rx < 0 || rx > 1 || ry < 0 || ry > 1) return null;

    if (rot === 90) return { nx: ry, ny: 1 - rx };
    if (rot === 180) return { nx: 1 - rx, ny: 1 - ry };
    if (rot === 270) return { nx: 1 - ry, ny: rx };
    return { nx: rx, ny: ry };
  }

  function showTapRipple(clientX, clientY) {
    const frameRect = els.videoFrame.getBoundingClientRect();
    els.touchRipple.style.left = `${clientX - frameRect.left}px`;
    els.touchRipple.style.top = `${clientY - frameRect.top}px`;
    els.touchRipple.hidden = false;
    els.touchRipple.style.animation = 'none';
    void els.touchRipple.offsetWidth;
    els.touchRipple.style.animation = '';
    setTimeout(() => {
      els.touchRipple.hidden = true;
    }, 380);
  }

  els.videoFrame.addEventListener('pointerdown', (e) => {
    const touchActive = isRemoteTouchInteractive();
    const canTapFocus = cameraState.source === 'camera';
    if (!touchActive && !canTapFocus) return;
    if (e.target.closest('button')) return;
    if (e.button !== undefined && e.button !== 0 && e.pointerType === 'mouse') return;
    const mapped = mapClientPointToNormalized(e.clientX, e.clientY);
    if (!mapped) return;
    pointerStart = {
      clientX: e.clientX,
      clientY: e.clientY,
      nx: mapped.nx,
      ny: mapped.ny,
      ts: Date.now(),
    };
  });

  els.videoFrame.addEventListener('pointerup', (e) => {
    if (!pointerStart) {
      return;
    }
    const start = pointerStart;
    pointerStart = null;
    const distPx = Math.hypot(e.clientX - start.clientX, e.clientY - start.clientY);

    if (isRemoteTouchInteractive()) {
      if (distPx < 12) {
        showTapRipple(start.clientX, start.clientY);
        singleClient?.sendControl({ action: 'touch_tap', nx: start.nx, ny: start.ny });
      } else {
        const endMapped = mapClientPointToNormalized(e.clientX, e.clientY);
        if (!endMapped) return;
        const durationMs = Math.max(120, Math.min(900, Date.now() - start.ts));
        singleClient?.sendControl({
          action: 'touch_swipe',
          x1: start.nx,
          y1: start.ny,
          x2: endMapped.nx,
          y2: endMapped.ny,
          durationMs,
        });
      }
    } else if (cameraState.source === 'camera' && distPx < 12) {
      const nx = videoMirrored ? 1 - start.nx : start.nx;
      showTapRipple(start.clientX, start.clientY);
      singleClient?.sendControl({ action: 'tap_focus', nx, ny: start.ny });
    }
  });

  els.videoFrame.addEventListener('pointercancel', () => {
    pointerStart = null;
  });

  els.videoFrame.addEventListener(
    'wheel',
    (e) => {
      if (!isRemoteTouchInteractive()) return;
      e.preventDefault();
      const now = Date.now();
      if (now - lastWheelSentAt < 180) return;
      lastWheelSentAt = now;

      const mapped = mapClientPointToNormalized(e.clientX, e.clientY) || { nx: 0.5, ny: 0.5 };
      const delta = e.deltaY > 0 ? -0.18 : 0.18;
      const y1 = Math.max(0.08, Math.min(0.92, mapped.ny - delta / 2));
      const y2 = Math.max(0.08, Math.min(0.92, mapped.ny + delta / 2));
      singleClient?.sendControl({
        action: 'touch_swipe',
        x1: mapped.nx,
        y1,
        x2: mapped.nx,
        y2,
        durationMs: 180,
      });
    },
    { passive: false }
  );

  els.remoteTouchToggleBtn.addEventListener('click', () => {
    remoteTouchActive = !remoteTouchActive;
    updateTouchOverlayUI();
  });

  document.querySelectorAll('[data-nav]').forEach((btn) => {
    btn.addEventListener('click', () => {
      singleClient?.sendControl({ action: 'nav_action', button: btn.getAttribute('data-nav') });
    });
  });

  els.remoteTextForm.addEventListener('submit', (e) => {
    e.preventDefault();
    const text = els.remoteTextInput.value;
    if (!text) return;
    singleClient?.sendControl({ action: 'input_text', text });
    els.remoteTextInput.value = '';
  });

  // Boot UI
  const savedTurnCfg = loadCustomTurnConfig();
  if (els.turnUrlInput) els.turnUrlInput.value = savedTurnCfg.url;
  if (els.turnUserInput) els.turnUserInput.value = savedTurnCfg.username;
  if (els.turnPassInput) els.turnPassInput.value = savedTurnCfg.credential;
  renderSavedRoomsList();
  refreshServerDiagnostics();
  verifySavedAuthOnLoad();

  const match = location.pathname.match(/^\/watch\/([a-zA-Z0-9_-]{3,48})$/);
  const params = new URLSearchParams(location.search);
  const urlRoom = match ? match[1] : params.get('room');
  const urlPin = params.get('pin');
  if (urlRoom) {
    switchHomeTab('guest');
    els.roomInput.value = urlRoom;
    const savedMatch = loadSavedRooms().find((r) => r.roomId === urlRoom);
    const initialPin = urlPin || savedMatch?.pin || '';
    if (initialPin) els.pinInput.value = initialPin;
    if (savedMatch?.label) els.labelInput.value = savedMatch.label;
    if (urlPin) {
      history.replaceState(null, '', `/watch/${urlRoom}`);
    }
    connectToRoom(urlRoom, initialPin, savedMatch?.label || '', false);
  }
})();
