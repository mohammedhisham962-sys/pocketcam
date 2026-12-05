# PocketCam — Remote Android Camera & Browser Viewer

Turn any Android phone into a secure remote camera with **live video + microphone audio**, viewable from **any phone or laptop browser anywhere over the internet**.

## Features
- **Works in any browser** (Chrome, Safari, Edge, Firefox) on phones and laptops — zero app install needed on the viewing side.
- **Anywhere over the internet** via WebRTC + WebSocket signaling (supports public STUN and optional TURN relay).
- **PIN / Password Lock** using SHA-256 verification and brute-force rate limiting.
- **Remote Controls** from your phone or laptop browser:
  - Flip Front / Back camera
  - Toggle Flashlight / Torch
  - Live Zoom slider
  - Mute / Unmute camera microphone & viewer speaker
  - Take PNG snapshots
- **Background & Screen-Dimmed Streaming**:
  - Runs inside an Android `LifecycleService` foreground service (`camera|microphone`) with wake & Wi-Fi locks.
  - Built-in **Dim / Blackout Mode** (double-tap to wake) for OLED battery savings and reliable streaming.

---

## Folder Structure
- `server/` — Node.js WebSocket signaling server + responsive mobile/desktop web viewer.
- `android-app/` — Native Kotlin Android camera broadcaster app (CameraX + WebRTC + ZXing QR).

---

## Step 1: Run or Deploy the Signaling Server (`server/`)

To view your camera from **anywhere over the internet**, the signaling server needs a public `https://` URL.

### Option A — Free Cloud Hosting (Recommended: Render / Railway / Fly.io)
1. Push `server/` to GitHub (or connect your repo).
2. On **Render.com**, create a **Web Service** pointing to `server/` (uses `render.yaml`: `npm install --omit=dev` and `node server.js`).
3. Copy your public Render URL, e.g. `https://pocketcam-signaling.onrender.com`.

### Option B — Quick Tunnel from Your Laptop (No Cloud Account Needed)
```powershell
cd server
npm install
npm start
```
Then expose port `3000` over HTTPS/WSS using Cloudflare Tunnel or ngrok:
```powershell
cloudflared tunnel --url http://localhost:3000
```
Copy the generated `https://....trycloudflare.com` URL.

### Option C — Same Wi-Fi Testing Only
Run `npm start` in `server/` and use your laptop's LAN IP, e.g. `http://192.168.1.42:3000`.

### Optional: Add a TURN Relay (Strict Mobile Carrier / Corporate Networks)
Some cellular networks block direct peer-to-peer WebRTC (symmetric NAT). Configure free or self-hosted TURN credentials on the server via environment variables (see `server/.env.example`):
```env
TURN_URLS=turn:global.relay.metered.ca:80,turn:global.relay.metered.ca:443?transport=tcp
TURN_USERNAME=your-username
TURN_CREDENTIAL=your-credential
```

---

## Step 2: Install & Use the Android App (`android-app/`)

Built APK location (after Gradle build):
`android-app/app/build/outputs/apk/debug/app-debug.apk`

Install onto your Android phone via USB (`adb`):
```powershell
adb install -r android-app\app\build\outputs\apk\debug\app-debug.apk
```
*(Enable **Developer Options → USB Debugging** on the Android phone first, or copy `app-debug.apk` to your phone and open it to install.)*

### Start Broadcasting
1. Open **PocketCam** on the camera Android phone.
2. Paste your **Signaling Server URL** (e.g. `https://your-app.onrender.com`).
3. Keep or customize the **Room ID** and **PIN** (PIN lock is enabled by default).
4. Tap **Start Camera Stream** and grant Camera, Microphone, and Notification permissions.
5. Scan the on-screen **QR code** with your other phone, or copy/open the viewer URL on your **laptop browser** (`https://your-server/watch/<roomId>`).
6. Tap **Dim** to turn the camera phone screen almost completely dark while keeping the stream running (double-tap to wake).
