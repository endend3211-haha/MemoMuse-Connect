import { createGMPlugin } from './vendor/gm-plugin-web-sdk.esm.js';
import { compressLz4, toBase64 } from './image.mjs';

const $ = id => document.getElementById(id);
const gm = createGMPlugin();
const canvas = $('preview');
const ctx = canvas.getContext('2d', { alpha: false });

const CANVAS_WIDTH = 560;
const CANVAS_HEIGHT = 320;
const TILE_HEIGHT = 64;
const TILE_COUNT = 5;
const MUSE_BRIDGE_URL = 'http://127.0.0.1:18790';

const AVATAR_STATES = ['boot', 'error', 'happy', 'idle', 'listening', 'off', 'speaking', 'thinking'];
const SPRITE_FRAMES = 6;
const SPRITE_SIZE = 80;
const HUD_AVATAR_SIZE = 92;

const sprites = {};
for (const st of AVATAR_STATES) {
  const img = new Image();
  img.src = `assets/${st}_sprite.png`;
  sprites[st] = img;
}

const STATE_LABELS = {
  off: '미연결',
  boot: '연결 중',
  idle: '대기 중',
  listening: '듣는 중',
  thinking: '생각 중',
  speaking: '답변 중',
  happy: '완료',
  error: '오류',
};

let isGlassesConnected = false;
let hasPage = false;
let isSending = false;
let pendingVersion = 0;
let sentVersion = 0;
let frameId = 0;

let animFrameIdx = 0;
let currentAvatarState = 'off';
let isPluginRunning = true;
let brightnessPct = Number(localStorage.getItem('muse_hud_brightness_v2') || '50');
if (!Number.isFinite(brightnessPct) || brightnessPct < 20 || brightnessPct > 100) {
  brightnessPct = 50;
}

let museState = {
  paired: false,
  connected: false,
  live: false,
  tts: true,
  avatarState: 'off',
  status: '메모뮤즈 커넥트 대기 중...',
  query: '',
  reply: '',
  done: true,
  seq: -1,
};

let currentPage = 0;
let totalPages = 1;
const LINES_PER_PAGE = 4;

function wrapText(text, maxWidth, font) {
  if (font) ctx.font = font;
  const result = [];
  const paragraphs = (text || '').split('\n');
  for (const rawLine of paragraphs) {
    if (!rawLine) {
      result.push('');
      continue;
    }
    let current = '';
    for (const ch of rawLine) {
      if (ctx.measureText(current + ch).width > maxWidth) {
        result.push(current);
        current = ch;
      } else {
        current += ch;
      }
    }
    if (current) result.push(current);
  }
  return result;
}

function getPages(bodyText, maxWidth, font) {
  const wrapped = wrapText(bodyText, maxWidth, font);
  const pages = [];
  for (let i = 0; i < wrapped.length; i += LINES_PER_PAGE) {
    pages.push(wrapped.slice(i, i + LINES_PER_PAGE));
  }
  return pages.length ? pages : [['']];
}

function updatePhoneUI(pages) {
  const st = currentAvatarState;
  const avatarEl = $('museAvatar');
  const desiredSrc = `assets/${st}.webp`;
  if (!avatarEl.getAttribute('src')?.endsWith(desiredSrc)) {
    avatarEl.setAttribute('src', desiredSrc);
  }
  $('avatarLabel').innerText = museState.live ? `라이브 · ${STATE_LABELS[st] || st}` : (STATE_LABELS[st] || st);

  const pill = $('museStatusPill');
  pill.classList.remove('connected', 'live');
  if (museState.live) {
    pill.classList.add('live');
    $('museStatus').innerText = '라이브 대화 중';
  } else if (museState.connected) {
    pill.classList.add('connected');
    $('museStatus').innerText = 'Muse 연결됨';
  } else {
    $('museStatus').innerText = museState.status || '연결 대기';
  }

  const liveBtn = $('btnLive');
  liveBtn.innerText = museState.live ? '라이브 ON' : '라이브 OFF';
  liveBtn.className = museState.live ? 'btn-live-on' : 'btn-secondary';

  const ttsOn = museState.tts !== false;
  const ttsBtn = $('btnTts');
  ttsBtn.innerText = ttsOn ? '음성 안내 ON' : '음성 안내 OFF';
  ttsBtn.className = ttsOn ? 'btn-tts-on' : 'btn-secondary';

  $('bubblePage').innerText = `${currentPage + 1}/${totalPages}`;
  $('bubbleText').innerText = pages[currentPage].join('\n');
  const qText = (museState.query || '').replace(/\s*\[file:[^\]]*\]/gi, '').replace(/\s+/g, ' ').trim();
  $('userQueryLine').innerText = qText ? `주인님: ${qText}` : '주인님: (아직 질문 없음)';
  canvas.style.opacity = String(Math.max(0.25, brightnessPct / 100));
}

function fitSingleLine(text, maxWidth, font) {
  ctx.font = font;
  if (ctx.measureText(text).width <= maxWidth) return text;
  let out = text;
  while (out.length > 1 && ctx.measureText(out + '…').width > maxWidth) {
    out = out.slice(0, -1);
  }
  return out + '…';
}

function drawHUD() {
  ctx.fillStyle = '#000000';
  ctx.fillRect(0, 0, CANVAS_WIDTH, CANVAS_HEIGHT);
  ctx.textBaseline = 'top';

  const marginX = 14;
  const contentWidth = CANVAS_WIDTH - marginX * 2;

  // Header
  ctx.font = 'bold 15px -apple-system, BlinkMacSystemFont, "Noto Sans KR", sans-serif';
  ctx.fillStyle = '#00FF66';
  ctx.textAlign = 'left';
  const hdrTitle = museState.live
    ? `[Muse 라이브] ${museState.status || '청취 중'}`
    : `[Muse AI] ${museState.status || '대기 중'}`;
  ctx.fillText(hdrTitle, marginX, 8);

  const bodyText = museState.reply && museState.reply.trim()
    ? museState.reply.trim()
    : (museState.connected
        ? '더블탭: 음성 질문 · 길게 탭: 라이브 대화'
        : '메모뮤즈 커넥트가 연결되면 답변이 표시됩니다.');

  const bx1 = 128;
  const by1 = 44;
  const bx2 = CANVAS_WIDTH - marginX;
  const by2 = 244;
  const bubbleW = bx2 - bx1;
  const bodyFont = '17px -apple-system, BlinkMacSystemFont, "Noto Sans KR", sans-serif';
  const pages = getPages(bodyText, bubbleW - 34, bodyFont);

  totalPages = pages.length;
  if (currentPage >= totalPages) currentPage = totalPages - 1;
  if (currentPage < 0) currentPage = 0;

  ctx.font = '13px sans-serif';
  ctx.fillStyle = '#00FF66';
  ctx.textAlign = 'right';
  ctx.fillText(`${currentPage + 1}/${totalPages}`, CANVAS_WIDTH - marginX, 10);
  ctx.textAlign = 'left';

  // Header divider
  ctx.fillStyle = '#2d4734';
  ctx.fillRect(marginX, 31, contentWidth, 1);

  // Borderless circular avatar on left
  const ax = 18;
  const ay = 68;
  const spr = sprites[currentAvatarState] || sprites.idle;
  if (spr && spr.complete && spr.naturalWidth > 0) {
    ctx.save();
    ctx.beginPath();
    ctx.arc(ax + HUD_AVATAR_SIZE / 2, ay + HUD_AVATAR_SIZE / 2, HUD_AVATAR_SIZE / 2, 0, Math.PI * 2);
    ctx.closePath();
    ctx.clip();
    ctx.drawImage(
      spr,
      (animFrameIdx % SPRITE_FRAMES) * SPRITE_SIZE, 0, SPRITE_SIZE, SPRITE_SIZE,
      ax, ay, HUD_AVATAR_SIZE, HUD_AVATAR_SIZE,
    );
    ctx.restore();
  }

  ctx.font = '11px sans-serif';
  ctx.fillStyle = '#00FF66';
  ctx.textAlign = 'center';
  ctx.fillText(STATE_LABELS[currentAvatarState] || '', ax + HUD_AVATAR_SIZE / 2, ay + HUD_AVATAR_SIZE + 8);
  ctx.textAlign = 'left';

  // Speech bubble on right (uniform pure black interior — no color distinction)
  const r = 14;
  const tailY = 114;
  ctx.fillStyle = '#000000';
  ctx.strokeStyle = '#00FF66';
  ctx.lineWidth = 2;
  ctx.beginPath();
  ctx.moveTo(bx1 + r, by1);
  ctx.lineTo(bx2 - r, by1);
  ctx.quadraticCurveTo(bx2, by1, bx2, by1 + r);
  ctx.lineTo(bx2, by2 - r);
  ctx.quadraticCurveTo(bx2, by2, bx2 - r, by2);
  ctx.lineTo(bx1 + r, by2);
  ctx.quadraticCurveTo(bx1, by2, bx1, by2 - r);
  ctx.lineTo(bx1, tailY + 10);
  ctx.lineTo(bx1 - 12, tailY);
  ctx.lineTo(bx1, tailY - 10);
  ctx.lineTo(bx1, by1 + r);
  ctx.quadraticCurveTo(bx1, by1, bx1 + r, by1);
  ctx.closePath();
  ctx.fill();
  ctx.stroke();

  // Bubble text (uniform #00FF66)
  const pageLines = pages[currentPage];
  let ly = by1 + 20;
  ctx.font = bodyFont;
  ctx.fillStyle = '#00FF66';
  for (const line of pageLines) {
    ctx.fillText(line, bx1 + 18, ly);
    ly += 33;
  }

  // Bottom 1-line user query
  const cleanQ = (museState.query || '').replace(/\s*\[file:[^\]]*\]/gi, '').replace(/\s+/g, ' ').trim();
  const qLine = cleanQ
    ? `주인님: ${cleanQ}`
    : '주인님: (질문 대기 중)';
  const qFont = '13px -apple-system, BlinkMacSystemFont, "Noto Sans KR", sans-serif';
  ctx.font = qFont;
  ctx.fillStyle = '#00FF66';
  ctx.fillText(fitSingleLine(qLine, contentWidth, qFont), marginX, 258);

  // Footer
  ctx.fillStyle = '#2d4734';
  ctx.fillRect(marginX, 286, contentWidth, 1);
  ctx.font = '11px sans-serif';
  ctx.fillStyle = '#00993e';
  ctx.fillText('싱글탭: 다음 · 더블탭: 음성 질문 · 길게 탭: 라이브 대화', marginX, 296);

  updatePhoneUI(pages);
  pendingVersion++;
  triggerSend();
}

function getOpticalLuminance(r, g, b) {
  const lum = Math.max(g, (77 * r + 150 * g + 29 * b + 128) >> 8);
  const raw = Math.min(15, Math.max(0, Math.round(lum / 17)));
  if (raw === 0) return 0;
  return Math.max(1, Math.min(15, Math.round(raw * (brightnessPct / 100))));
}

async function triggerSend() {
  if (isSending || !isGlassesConnected) return;
  isSending = true;
  try {
    while (sentVersion < pendingVersion) {
      sentVersion = pendingVersion;
      if (!hasPage) {
        await gm.display.createPage();
        hasPage = true;
      }
      const pixels = ctx.getImageData(0, 0, CANVAS_WIDTH, CANVAS_HEIGHT).data;
      const tiles = [];
      for (let t = 0; t < TILE_COUNT; t++) {
        const raw = new Uint8Array((CANVAS_WIDTH * TILE_HEIGHT) / 2);
        for (let i = 0; i < raw.length; i++) {
          const o1 = (t * CANVAS_WIDTH * TILE_HEIGHT + i * 2) * 4;
          const o2 = o1 + 4;
          const g1 = getOpticalLuminance(pixels[o1], pixels[o1 + 1], pixels[o1 + 2]);
          const g2 = getOpticalLuminance(pixels[o2], pixels[o2 + 1], pixels[o2 + 2]);
          raw[i] = ((g1 & 0x0F) << 4) | (g2 & 0x0F);
        }
        tiles.push(raw);
      }

      const currentFrame = ++frameId;
      await gm.display.beginFrame({ frameId: currentFrame, tileCount: TILE_COUNT });
      for (let i = 0; i < TILE_COUNT; i++) {
        await gm.display.updateFrameImageLz4({
          frameId: currentFrame,
          tileIndex: i,
          x: 20,
          y: 15 + i * TILE_HEIGHT,
          width: CANVAS_WIDTH,
          height: TILE_HEIGHT,
          stride: 280,
          decodedSize: tiles[i].length,
          dataBase64: toBase64(compressLz4(tiles[i])),
        });
      }
    }
  } catch (err) {
    console.warn('send error:', err);
    hasPage = false;
  } finally {
    isSending = false;
  }
}

async function pollMuseBridge() {
  if (!isPluginRunning) return;
  try {
    const res = await fetch(`${MUSE_BRIDGE_URL}/status?active=1`, { cache: 'no-store' });
    if (!res.ok) return;
    const data = await res.json();
    if (data.seq !== museState.seq) {
      const replyChanged = data.reply !== museState.reply;
      museState = data;
      currentAvatarState = AVATAR_STATES.includes(data.avatarState) ? data.avatarState : (data.connected ? 'idle' : 'off');
      if (replyChanged) currentPage = 0;
      drawHUD();
    }
  } catch (_) {
    if (currentAvatarState !== 'off') {
      currentAvatarState = 'off';
      museState.connected = false;
      museState.live = false;
      museState.status = '메모뮤즈 커넥트 대기 중';
      drawHUD();
    }
  }
}

async function askMuseText() {
  const msg = $('askInput').value.trim();
  if (!msg) return;
  $('askInput').value = '';
  try {
    await fetch(`${MUSE_BRIDGE_URL}/ask`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ message: msg }),
    });
  } catch (err) {
    console.warn('ask error:', err);
  }
}

async function triggerMuseVoice() {
  try {
    await fetch(`${MUSE_BRIDGE_URL}/voice`, { method: 'POST' });
  } catch (err) {
    console.warn('voice trigger error:', err);
  }
}

async function toggleMuseLive() {
  try {
    await fetch(`${MUSE_BRIDGE_URL}/live`, { method: 'POST' });
  } catch (err) {
    console.warn('live toggle error:', err);
  }
}

async function toggleMuseTts() {
  try {
    await fetch(`${MUSE_BRIDGE_URL}/tts`, { method: 'POST' });
  } catch (err) {
    console.warn('tts toggle error:', err);
  }
}

$('btnAsk').onclick = askMuseText;
$('askInput').onkeydown = e => { if (e.key === 'Enter') askMuseText(); };
$('btnVoice').onclick = triggerMuseVoice;
$('btnLive').onclick = toggleMuseLive;
$('btnTts').onclick = toggleMuseTts;
$('btnPrevPage').onclick = () => { if (currentPage > 0) { currentPage--; drawHUD(); } };
$('btnNextPage').onclick = () => { currentPage = (currentPage + 1) % totalPages; drawHUD(); };

const bSlider = $('brightnessSlider');
const bVal = $('brightnessVal');
bSlider.value = String(brightnessPct);
bVal.innerText = `${brightnessPct}%`;
async function notifyPluginActive(active) {
  try {
    await fetch(`${MUSE_BRIDGE_URL}/${active ? 'activate' : 'deactivate'}`, {
      method: 'POST',
      keepalive: true,
    });
  } catch (_) {}
}

bSlider.oninput = () => {
  brightnessPct = Number(bSlider.value);
  bVal.innerText = `${brightnessPct}%`;
  localStorage.setItem('muse_hud_brightness_v2', String(brightnessPct));
  drawHUD();
};

drawHUD();
void notifyPluginActive(true);
setInterval(pollMuseBridge, 250);
// Animate glasses circular avatar at ~2.5 FPS without flooding BLE
setInterval(() => {
  if (!isPluginRunning) return;
  animFrameIdx = (animFrameIdx + 1) % SPRITE_FRAMES;
  drawHUD();
}, 400);

window.addEventListener('pagehide', () => {
  isPluginRunning = false;
  void notifyPluginActive(false);
});

(async () => {
  try {
    $('bridgeStatus').innerText = '호스트 브리지 연결 중...';
    await gm.ready();
    $('bridgeStatus').innerText = '호스트 브리지 연결 완료 · 싱글탭(다음) · 더블탭(음성) · 길게 탭(라이브)';
    isGlassesConnected = true;

    gm.on?.('runtime.lifecycleChanged', e => {
      const active = e.state === 'running';
      isPluginRunning = active;
      void notifyPluginActive(active);
      if (active) drawHUD();
    });

    await gm.device.subscribeEvents(['button', 'connection']);
    gm.device.onButton(e => {
      if (e.action === 'single') {
        currentPage = (currentPage + 1) % totalPages;
        drawHUD();
      } else if (e.action === 'double') {
        triggerMuseVoice();
      } else if (e.action === 'long' || e.action === 'very_long') {
        toggleMuseLive();
      }
    });
    gm.device.onConnection(e => {
      if (e.connected) {
        hasPage = false;
        drawHUD();
      }
    });
    drawHUD();
  } catch (err) {
    $('bridgeStatus').innerText = '로컬 모드 (' + (err.message || err) + ')';
  }
})();
