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

  const els = {
    statusDot: document.getElementById('statusDot'),
    connectionSubtitle: document.getElementById('connectionSubtitle'),
    deviceBadge: document.getElementById('deviceBadge'),
    batteryBadge: document.getElementById('batteryBadge'),
    viewersBadge: document.getElementById('viewersBadge'),
    disconnectBtn: document.getElementById('disconnectBtn'),
    connectCard: document.getElementById('connectCard'),
    connectForm: document.getElementById('connectForm'),
    roomInput: document.getElementById('roomInput'),
    pinInput: document.getElementById('pinInput'),
    connectError: document.getElementById('connectError'),
    connectBtn: document.getElementById('connectBtn'),
    viewerStage: document.getElementById('viewerStage'),
    videoFrame: document.getElementById('videoFrame'),
    remoteVideo: document.getElementById('remoteVideo'),
    liveChip: document.getElementById('liveChip'),
    liveLabel: document.getElementById('liveLabel'),
    lensChip: document.getElementById('lensChip'),
    waitingBanner: document.getElementById('waitingBanner'),
    waitingText: document.getElementById('waitingText'),
    unmuteFloatingBtn: document.getElementById('unmuteFloatingBtn'),
    speakerBtn: document.getElementById('speakerBtn'),
    speakerIcon: document.getElementById('speakerIcon'),
    speakerLabel: document.getElementById('speakerLabel'),
    micBtn: document.getElementById('micBtn'),
    micIcon: document.getElementById('micIcon'),
    micLabel: document.getElementById('micLabel'),
    switchCamBtn: document.getElementById('switchCamBtn'),
    torchBtn: document.getElementById('torchBtn'),
    torchLabel: document.getElementById('torchLabel'),
    rotateBtn: document.getElementById('rotateBtn'),
    rotateLabel: document.getElementById('rotateLabel'),
    snapshotBtn: document.getElementById('snapshotBtn'),
    fullscreenBtn: document.getElementById('fullscreenBtn'),
    zoomRow: document.getElementById('zoomRow'),
    zoomSlider: document.getElementById('zoomSlider'),
    zoomValue: document.getElementById('zoomValue'),
    touchRipple: document.getElementById('touchRipple'),
    remoteTouchDock: document.getElementById('remoteTouchDock'),
    remoteTouchHint: document.getElementById('remoteTouchHint'),
    remoteTouchToggleBtn: document.getElementById('remoteTouchToggleBtn'),
    remoteTextForm: document.getElementById('remoteTextForm'),
    remoteTextInput: document.getElementById('remoteTextInput'),
    remoteTextSendBtn: document.getElementById('remoteTextSendBtn'),
  };

  let ws = null;
  let pc = null;
  let dataChannel = null;
  let currentRoomId = '';
  let currentPin = '';
  let lastIceServers = [];
  let remoteDescSet = false;
  let pendingIceCandidates = [];
  let heartbeatTimer = null;
  let userIntentDisconnect = false;
  let videoRotation = 0;
  let remoteTouchActive = true;
  let pointerStart = null;
  let lastWheelSentAt = 0;
  let cameraState = {
    source: 'camera',
    lens: 'back',
    torchEnabled: false,
    hasFlash: true,
    zoomRatio: 1.0,
    minZoom: 1.0,
    maxZoom: 4.0,
    micEnabled: true,
    remoteControlSupported: true,
    remoteControlEnabled: false,
  };
  let zoomDebounceTimer = null;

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

  function applyVideoRotation() {
    const rot = ((videoRotation % 360) + 360) % 360;
    els.rotateLabel.textContent = `Rotate ${rot}°`;
    els.rotateBtn.classList.toggle('active', rot !== 0);

    const frameW = els.videoFrame.clientWidth;
    const frameH = els.videoFrame.clientHeight;
    if ((rot === 90 || rot === 270) && frameW > 0 && frameH > 0) {
      els.remoteVideo.style.width = `${frameH}px`;
      els.remoteVideo.style.height = `${frameW}px`;
      els.remoteVideo.style.maxWidth = 'none';
      els.remoteVideo.style.maxHeight = 'none';
      els.remoteVideo.style.flexShrink = '0';
      els.remoteVideo.style.transform = `rotate(${rot}deg)`;
    } else {
      els.remoteVideo.style.width = '100%';
      els.remoteVideo.style.height = '100%';
      els.remoteVideo.style.maxWidth = '';
      els.remoteVideo.style.maxHeight = '';
      els.remoteVideo.style.flexShrink = '';
      els.remoteVideo.style.transform = rot === 180 ? 'rotate(180deg)' : '';
    }
  }

  function updateSpeakerUI() {
    const muted = els.remoteVideo.muted;
    els.speakerIcon.textContent = muted ? '🔇' : '🔊';
    els.speakerLabel.textContent = muted ? 'Speaker Off' : 'Speaker On';
    els.speakerBtn.classList.toggle('active', !muted);
    els.unmuteFloatingBtn.hidden = !muted || els.viewerStage.hidden;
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

  function sendControl(payload) {
    if (dataChannel && dataChannel.readyState === 'open') {
      dataChannel.send(JSON.stringify(payload));
    } else if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ type: 'control', payload }));
    }
  }

  function closePeerConnection() {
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
    if (els.remoteVideo.srcObject) {
      els.remoteVideo.srcObject = null;
    }
  }

  function disconnectAll(showConnectScreen = true) {
    userIntentDisconnect = true;
    if (heartbeatTimer) {
      clearInterval(heartbeatTimer);
      heartbeatTimer = null;
    }
    closePeerConnection();
    if (ws) {
      try { ws.close(); } catch {}
      ws = null;
    }
    if (showConnectScreen) {
      cameraState.source = 'camera';
      cameraState.remoteControlEnabled = false;
      els.remoteTouchDock.hidden = true;
      els.zoomRow.hidden = false;
      els.videoFrame.classList.remove('touch-active');
      els.viewerStage.hidden = true;
      els.connectCard.hidden = false;
      els.disconnectBtn.hidden = true;
      els.deviceBadge.hidden = true;
      els.batteryBadge.hidden = true;
      els.viewersBadge.hidden = true;
      els.connectBtn.disabled = false;
      setStatus('', 'Remote WebRTC Monitor');
    }
  }

  function createPeerConnection(iceServers) {
    closePeerConnection();
    try {
      pc = new RTCPeerConnection({ iceServers: iceServers || [] });
    } catch (err) {
      els.waitingBanner.hidden = false;
      els.waitingText.textContent = `WebRTC config error: ${err.message}. Check TURN_URLS format on server.`;
      els.liveChip.classList.remove('is-live');
      els.liveLabel.textContent = 'ERROR';
      setStatus('error', 'WebRTC config error');
      return;
    }

    const remoteStream = new MediaStream();
    els.remoteVideo.srcObject = remoteStream;

    pc.ontrack = (event) => {
      if (event.streams && event.streams[0]) {
        if (els.remoteVideo.srcObject !== event.streams[0]) {
          els.remoteVideo.srcObject = event.streams[0];
        }
      } else {
        remoteStream.addTrack(event.track);
      }
      els.waitingText.textContent = 'Connecting video & audio route...';
      els.remoteVideo.play().catch(() => {});
      updateSpeakerUI();
    };

    els.remoteVideo.onloadeddata = () => {
      els.waitingBanner.hidden = true;
      els.liveChip.classList.add('is-live');
      els.liveLabel.textContent = 'LIVE';
      setStatus('live', `Live • ${currentRoomId}`);
      applyVideoRotation();
    };

    pc.ondatachannel = (event) => {
      if (event.channel.label === 'controls') {
        dataChannel = event.channel;
        dataChannel.onopen = () => {
          sendControl({ action: 'request_status' });
        };
        dataChannel.onmessage = (msgEvent) => {
          try {
            const msg = JSON.parse(msgEvent.data);
            if (msg.action === 'status') {
              applyCameraStatus(msg);
            }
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
        els.waitingBanner.hidden = true;
        els.liveChip.classList.add('is-live');
        els.liveLabel.textContent = 'LIVE';
        setStatus('live', `Live • ${currentRoomId}`);
      } else if (state === 'checking') {
        els.waitingBanner.hidden = false;
        els.waitingText.textContent = 'Connecting media route (ICE checking)...';
        setStatus('connecting', 'Connecting stream...');
      } else if (state === 'disconnected') {
        els.waitingBanner.hidden = false;
        els.waitingText.textContent = 'Media route interrupted, reconnecting...';
        setStatus('connecting', 'Reconnecting stream...');
      } else if (state === 'failed') {
        els.waitingBanner.hidden = false;
        els.waitingText.textContent = 'ICE connection failed. Check TURN credentials or firewall.';
        els.liveChip.classList.remove('is-live');
        els.liveLabel.textContent = 'FAILED';
        setStatus('error', 'Connection failed');
      }
    };
  }

  async function handleSignal(payload) {
    if (payload.sdpType === 'offer') {
      if (!pc || pc.signalingState === 'closed' || remoteDescSet) {
        createPeerConnection(lastIceServers);
      }
      await pc.setRemoteDescription(new RTCSessionDescription({ type: 'offer', sdp: payload.sdp }));
      remoteDescSet = true;
      for (const cand of pendingIceCandidates) {
        try { await pc.addIceCandidate(new RTCIceCandidate(cand)); } catch {}
      }
      pendingIceCandidates = [];
      const answer = await pc.createAnswer();
      await pc.setLocalDescription(answer);
      ws.send(
        JSON.stringify({
          type: 'signal',
          payload: { sdpType: 'answer', sdp: answer.sdp },
        })
      );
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

  function connectToRoom(roomId, pin) {
    clearError();
    disconnectAll(false);
    userIntentDisconnect = false;
    currentRoomId = roomId.trim();
    currentPin = (pin || '').trim();
    els.connectBtn.disabled = true;
    setStatus('connecting', 'Connecting to signaling server...');

    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    ws = new WebSocket(`${proto}//${location.host}/ws`);

    ws.onopen = () => {
      const pinHash = currentPin ? sha256Hex(`${currentRoomId}:${currentPin}`) : '';
      ws.send(
        JSON.stringify({
          type: 'join_viewer',
          roomId: currentRoomId,
          pinHash,
        })
      );
      heartbeatTimer = setInterval(() => {
        if (ws && ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ type: 'ping' }));
        }
      }, 20000);
    };

    ws.onmessage = async (event) => {
      let msg;
      try { msg = JSON.parse(event.data); } catch { return; }

      switch (msg.type) {
        case 'auth_required':
          els.connectBtn.disabled = false;
          setStatus('error', 'PIN required');
          showError(`"${msg.deviceName || currentRoomId}" requires a PIN to watch.`);
          els.pinInput.focus();
          break;

        case 'auth_failed':
          els.connectBtn.disabled = false;
          setStatus('error', 'PIN rejected');
          showError(msg.message || 'Incorrect PIN.');
          els.pinInput.select();
          break;

        case 'room_error':
          els.connectBtn.disabled = false;
          setStatus('error', 'Camera offline');
          showError(msg.message || 'Camera is offline.');
          break;

        case 'joined':
          lastIceServers = msg.iceServers || [];
          try {
            videoRotation = Number(localStorage.getItem(`pocketcam_rot_${currentRoomId}`) || 0) % 360;
          } catch {
            videoRotation = 0;
          }
          els.connectCard.hidden = true;
          els.viewerStage.hidden = false;
          els.disconnectBtn.hidden = false;
          els.deviceBadge.hidden = false;
          els.deviceBadge.textContent = msg.deviceName || currentRoomId;
          els.waitingBanner.hidden = false;
          els.waitingText.textContent = 'Waiting for video & audio stream from camera...';
          els.liveChip.classList.remove('is-live');
          els.liveLabel.textContent = 'CONNECTING';
          setStatus('connecting', 'Negotiating WebRTC...');
          createPeerConnection(lastIceServers);
          applyVideoRotation();
          updateSpeakerUI();
          break;

        case 'signal':
          try {
            await handleSignal(msg.payload);
          } catch (err) {
            els.waitingBanner.hidden = false;
            els.waitingText.textContent = `WebRTC handshake error: ${err.message}`;
            setStatus('error', 'Handshake error');
          }
          break;

        case 'control':
          if (msg.payload && msg.payload.action === 'status') {
            applyCameraStatus(msg.payload);
          }
          break;

        case 'camera_offline':
          closePeerConnection();
          els.waitingBanner.hidden = false;
          els.waitingText.textContent = 'Camera went offline. Waiting for it to reconnect...';
          els.liveChip.classList.remove('is-live');
          els.liveLabel.textContent = 'OFFLINE';
          setStatus('error', 'Camera offline');
          break;
      }
    };

    ws.onclose = () => {
      if (heartbeatTimer) {
        clearInterval(heartbeatTimer);
        heartbeatTimer = null;
      }
      if (!userIntentDisconnect && !els.viewerStage.hidden) {
        setStatus('error', 'Signaling disconnected');
        els.waitingBanner.hidden = false;
        els.waitingText.textContent = 'Connection lost. Click Disconnect and try again.';
      } else {
        els.connectBtn.disabled = false;
      }
    };
  }

  // UI listeners
  els.connectForm.addEventListener('submit', (e) => {
    e.preventDefault();
    const roomId = els.roomInput.value.trim();
    if (!roomId) return;
    connectToRoom(roomId, els.pinInput.value);
  });

  els.disconnectBtn.addEventListener('click', () => disconnectAll(true));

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

  els.micBtn.addEventListener('click', () => {
    sendControl({ action: 'set_mic', enabled: !cameraState.micEnabled });
  });

  els.switchCamBtn.addEventListener('click', () => {
    sendControl({ action: 'switch_camera' });
  });

  els.torchBtn.addEventListener('click', () => {
    sendControl({ action: 'toggle_torch', enabled: !cameraState.torchEnabled });
  });

  els.rotateBtn.addEventListener('click', () => {
    videoRotation = (videoRotation + 90) % 360;
    try {
      if (currentRoomId) {
        localStorage.setItem(`pocketcam_rot_${currentRoomId}`, String(videoRotation));
      }
    } catch {}
    applyVideoRotation();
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
      sendControl({ action: 'set_zoom', ratio });
    }, 45);
  });

  els.snapshotBtn.addEventListener('click', () => {
    const video = els.remoteVideo;
    if (!video.videoWidth || !video.videoHeight) return;
    const rot = ((videoRotation % 360) + 360) % 360;
    const swap = rot === 90 || rot === 270;
    const canvas = document.createElement('canvas');
    canvas.width = swap ? video.videoHeight : video.videoWidth;
    canvas.height = swap ? video.videoWidth : video.videoHeight;
    const ctx = canvas.getContext('2d');
    ctx.translate(canvas.width / 2, canvas.height / 2);
    ctx.rotate((rot * Math.PI) / 180);
    ctx.drawImage(video, -video.videoWidth / 2, -video.videoHeight / 2);
    const link = document.createElement('a');
    link.download = `pocketcam-${currentRoomId}-${Date.now()}.png`;
    link.href = canvas.toDataURL('image/png');
    link.click();
  });

  els.fullscreenBtn.addEventListener('click', () => {
    if (!document.fullscreenElement) {
      els.videoFrame.requestFullscreen?.().catch(() => {});
    } else {
      document.exitFullscreen?.().catch(() => {});
    }
  });

  function isRemoteTouchInteractive() {
    return (
      cameraState.source === 'screen' &&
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
    if (!isRemoteTouchInteractive()) return;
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
    if (!pointerStart || !isRemoteTouchInteractive()) {
      pointerStart = null;
      return;
    }
    const start = pointerStart;
    pointerStart = null;

    const distPx = Math.hypot(e.clientX - start.clientX, e.clientY - start.clientY);
    if (distPx < 12) {
      showTapRipple(start.clientX, start.clientY);
      sendControl({ action: 'touch_tap', nx: start.nx, ny: start.ny });
    } else {
      const endMapped = mapClientPointToNormalized(e.clientX, e.clientY);
      if (!endMapped) return;
      const durationMs = Math.max(120, Math.min(900, Date.now() - start.ts));
      sendControl({
        action: 'touch_swipe',
        x1: start.nx,
        y1: start.ny,
        x2: endMapped.nx,
        y2: endMapped.ny,
        durationMs,
      });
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
      sendControl({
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
      sendControl({ action: 'nav_action', button: btn.getAttribute('data-nav') });
    });
  });

  els.remoteTextForm.addEventListener('submit', (e) => {
    e.preventDefault();
    const text = els.remoteTextInput.value;
    if (!text) return;
    sendControl({ action: 'input_text', text });
    els.remoteTextInput.value = '';
  });

  // Auto-fill Room ID from /watch/:roomId or ?room=...
  const match = location.pathname.match(/^\/watch\/([a-zA-Z0-9_-]{3,48})$/);
  const params = new URLSearchParams(location.search);
  const urlRoom = match ? match[1] : params.get('room');
  const urlPin = params.get('pin');
  if (urlRoom) {
    els.roomInput.value = urlRoom;
    if (urlPin) {
      els.pinInput.value = urlPin;
      history.replaceState(null, '', `/watch/${urlRoom}`);
    }
    connectToRoom(urlRoom, urlPin || '');
  }
})();
