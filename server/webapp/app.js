// CallMeow chat UI, shared by the Windows app (Tauri) and the web app the server serves at /app/
// (0.9.0). Talks to the same server API and WebSocket as the Android app: sign in, friends, chats,
// Saved Messages, stickers, photos and files, voice playback, BUZZ and notifications.
// In the browser it also does 1:1 voice and video calls (HTTPS only); in the Windows app calls
// stay on the phone. Group calls stay on the phone everywhere.
'use strict';

const $ = (id) => document.getElementById(id);
const T = window.__TAURI__ || null;
const IS_WEB = !T; // a normal browser: the server is this page's own origin
const APP_VERSION = '0.9.0';
const EMOJI = "😀 😃 😄 😁 😆 😅 😂 🤣 😊 😇 🙂 🙃 😉 😌 😍 🥰 😘 😗 😙 😚 😋 😛 😝 😜 🤪 🤨 🧐 🤓 😎 🥳 😏 😒 😞 😔 😟 😕 🙁 😣 😖 😫 😩 🥺 😢 😭 😤 😠 😡 🤬 🤯 😳 🥵 🥶 😱 😨 😰 😥 😓 🤗 🤔 🤭 🤫 🤥 😶 😐 😑 😬 🙄 😯 😦 😧 😮 😲 🥱 😴 🤤 😪 😵 🤐 🥴 🤢 🤮 🤧 😷 🤒 🤕 🤑 🤠 😈 👻 💀 😺 😸 😹 😻 😼 😽 🙀 😿 😾 🐱 🐈 🐾 🐶 🐭 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐷 🐸 🐵 🐔 🐧 🐦 🦄 🐝 👍 👎 👌 ✌️ 🤞 🤟 🤘 🤙 👈 👉 👆 👇 ☝️ ✋ 🤚 🖐️ 👋 🤝 🙏 👏 🙌 💪 ✍️ 💅 👀 👄 💋 🫶 🤌 🤲 ❤️ 🧡 💛 💚 💙 💜 🖤 🤍 🤎 💔 ❣️ 💕 💞 💓 💗 💖 💘 💝 ✨ ⭐ 🌟 🔥 💯 💥 💫 💦 💨 🎉 🎊 🎁 🌹 🌸 🌼 🌻 🌷 🍀 🌈 ☀️ 🌙 ⛅ ☔ ❄️ ☕ 🍵 🍰 🎂 🍕 🍔 🍟 🍿 🍩 🍪 🍫 🍦 🍉 🍓 🍒 🍎 🍌 🐟 ⚽ 🏀 🎮 🎧 🎵 🎶 📱 💻 📷 🎬 📚 ✏️ 💡 ⏰ 🏠 🚗 ✈️ 🚀 🌍 💰 ✅ ❌ ❓ ❗ 💤 🆗 🆒 🔔 🔕 🇮🇷".split(' ');
const STICKERS = Array.from({ length: 30 }, (_, i) => 'neko_' + String(i + 1).padStart(2, '0'));
const FURS = ['#F2994A', '#8D6E63', '#616161', '#E0C097', '#424242', '#D7A86E', '#B0BEC5', '#EF8E5F'];
const BUZZ_GAP = 10_000;

const S = {
  server: localStorage.getItem('server') || '',
  token: localStorage.getItem('token') || '',
  me: JSON.parse(localStorage.getItem('me') || 'null'),
  friends: [], requests: [], peer: null, msgs: new Map(), // peer id -> array of messages
  noMore: new Set(), ws: null, wsOk: false, retry: 0, reply: null, editing: null,
  typingUntil: 0, lastTypingSent: 0, lastBuzz: 0, saved: null, swReg: null, installPrompt: null,
};
if (IS_WEB) S.server = location.origin;

// ---------------------------------------------------------------- helpers

function normServer(s) {
  s = (s || '').trim().replace(/\/+$/, '');
  if (s && !/^https?:\/\//.test(s)) s = 'http://' + s;
  return s;
}
function esc(s) { return String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c])); }
function linkify(s) { return esc(s).replace(/(https?:\/\/[^\s<]+)/g, '<a href="$1" target="_blank" rel="noopener">$1</a>'); }
function fa(n) { return String(n).replace(/\d/g, (d) => '۰۱۲۳۴۵۶۷۸۹'[d]); }
function hhmm(ms) { const d = new Date(ms); return fa(String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0')); }
function dayLabel(ms) {
  const d = new Date(ms), t = new Date();
  const y = new Date(t); y.setDate(t.getDate() - 1);
  if (d.toDateString() === t.toDateString()) return 'امروز';
  if (d.toDateString() === y.toDateString()) return 'دیروز';
  return d.toLocaleDateString('fa-IR', { year: 'numeric', month: 'long', day: 'numeric' });
}
function size(b) {
  if (b < 1024) return fa(b) + ' B';
  if (b < 1 << 20) return fa((b / 1024).toFixed(0)) + ' KB';
  if (b < 1 << 30) return fa((b / 1048576).toFixed(1)) + ' MB';
  return fa((b / 1073741824).toFixed(1)) + ' GB';
}
function dur(ms) { const s = Math.round(ms / 1000); return fa(Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0')); }
function display(u) { return (u && (u.name || u.phone)) || ''; }
function isSaved(id) { return S.me && id === S.me.id; }
function fileUrl(id) { return S.server + '/api/files/' + id + '?token=' + encodeURIComponent(S.token); }
function stickerSrc(id) {
  const m = /^cat_(\d{1,3})$/.exec(id); // 0.3 stickers show as neko, like on the phone
  if (m) id = 'neko_' + String((parseInt(m[1], 10) - 1) % 30 + 1).padStart(2, '0');
  return 'stickers/' + id + '.webp';
}
function toast(t, ms = 2600) { const e = $('toast'); e.textContent = t; e.classList.remove('hidden'); clearTimeout(toast.h); toast.h = setTimeout(() => e.classList.add('hidden'), ms); }
function friend(id) { return S.friends.find((f) => f.id === id); }
function muted(f) { return f && f.muted_until && f.muted_until > Date.now(); }

const ERR = {
  wrong_credentials: 'شماره یا رمز درست نیست.', banned: 'این حساب مسدود شده.', unauthorized: 'دوباره وارد شوید.',
  not_found: 'کسی با این شماره پیدا نشد.', already_friends: 'از قبل دوست هستید.', self: 'این شماره‌ی خودتان است.',
  file_too_large: 'فایل خیلی بزرگ است.', quota_exceeded: 'سهمیه‌ی آپلود پر شده.', server_disk_full: 'فضای سرور پر است.',
  empty_file: 'فایل خالی است.', not_allowed: 'اجازه‌ی ارسال ندارید.', network: 'به سرور وصل نشد.',
};
// 413 from an upload carries the numbers: say how much is left and when it fills up again
function uploadErrText(code, j) {
  if (code === 'quota_exceeded' && j && j.quota_bytes) {
    const when = j.resets_at ? new Date(j.resets_at).toLocaleDateString('fa-IR', { weekday: 'long', month: 'long', day: 'numeric' }) : '';
    return 'سهمیه‌ی آپلود این هفته (' + size(j.quota_bytes) + ') پر شده. ' + size(j.remaining_bytes || 0) + ' مانده' +
      (when ? '؛ ' + when + ' دوباره پر می‌شود.' : '.') + ' پاک کردن فایل‌هایی که این هفته فرستاده‌اید جا آزاد می‌کند.';
  }
  if (code === 'file_too_large' && j && j.max_bytes) return 'فایل خیلی بزرگ است. حداکثر ' + size(j.max_bytes) + '.';
  return errText(code);
}
const errText = (c) => ERR[c] || ('خطا: ' + c);

async function api(path, body, method) {
  let r;
  try {
    r = await fetch(S.server + path, {
      method: method || (body !== undefined ? 'POST' : 'GET'),
      headers: Object.assign({ 'Content-Type': 'application/json' }, S.token ? { Authorization: 'Bearer ' + S.token } : {}),
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
  } catch (e) { throw new Error('network'); }
  const txt = await r.text();
  let j = null; try { j = txt ? JSON.parse(txt) : null; } catch (_) {}
  if (!r.ok) {
    const code = (j && j.error) || String(r.status);
    if (r.status === 401 && S.token && path !== '/api/login') logout(true);
    throw new Error(code);
  }
  return j;
}

// ---------------------------------------------------------------- sign in

function showSetup() {
  $('main').classList.add('hidden'); $('setup').classList.remove('hidden');
  $('fServer').value = S.server;
  $('fServerRow').classList.toggle('hidden', IS_WEB); // the web app belongs to the server it came from
}

// what the Devices list shows for this sign-in
function deviceName() {
  if (T) return 'windows';
  const u = navigator.userAgent;
  const b = /Edg\//.test(u) ? 'Edge' : /OPR\//.test(u) ? 'Opera' : /Firefox\//.test(u) ? 'Firefox' : /Chrome\//.test(u) ? 'Chrome' : /Safari\//.test(u) ? 'Safari' : 'Browser';
  const o = /Android/.test(u) ? 'Android' : /iPhone|iPad/.test(u) ? 'iOS' : /Windows/.test(u) ? 'Windows' : /Mac OS/.test(u) ? 'macOS' : /Linux/.test(u) ? 'Linux' : '';
  return 'web · ' + b + (o ? ' on ' + o : '');
}
$('loginForm').addEventListener('submit', async (e) => {
  e.preventDefault();
  $('loginErr').textContent = ''; $('loginBtn').disabled = true;
  S.server = IS_WEB ? location.origin : normServer($('fServer').value); S.token = '';
  if (!S.server) { $('loginErr').textContent = 'آدرس سرور را بنویسید.'; $('loginBtn').disabled = false; return; }
  try {
    const r = await api('/api/login', { phone: $('fPhone').value.trim(), password: $('fPass').value, device: deviceName() });
    S.token = r.token; S.me = r.user;
    localStorage.setItem('server', S.server); localStorage.setItem('token', S.token); localStorage.setItem('me', JSON.stringify(S.me));
    $('fPass').value = '';
    start();
  } catch (err) { $('loginErr').textContent = errText(err.message); }
  $('loginBtn').disabled = false;
});

function logout(expired) {
  if (typeof hangupCall === 'function') hangupCall();
  if (!expired) api('/api/logout', {}).catch(() => {});
  S.token = ''; S.me = null; S.peer = null; S.msgs.clear(); S.friends = [];
  localStorage.removeItem('token'); localStorage.removeItem('me');
  if (S.ws) { S.ws.onclose = null; S.ws.close(); S.ws = null; }
  showSetup();
  if (expired) $('loginErr').textContent = errText('unauthorized');
}

// ---------------------------------------------------------------- start

async function start() {
  $('setup').classList.add('hidden'); $('main').classList.remove('hidden');
  renderMe();
  connect();
  await Promise.all([loadFriends(), loadRequests(), refreshMe()]);
  notifyPermission();
}

async function refreshMe() {
  try { S.me = await api('/api/me'); localStorage.setItem('me', JSON.stringify(S.me)); renderMe(); } catch (_) {}
}
function renderMe() {
  $('meBox').innerHTML = '';
  $('meBox').append(avatar(S.me, false), Object.assign(document.createElement('span'), { textContent: display(S.me) }));
}

function avatar(u, online, saved) {
  const a = document.createElement('div');
  a.className = 'avatar' + (saved ? ' saved' : '');
  if (saved) a.textContent = '🔖';
  else { a.style.background = FURS[((u && u.id) || 0) % FURS.length]; a.textContent = online ? '😺' : '🐱'; }
  if (online && !saved) a.append(Object.assign(document.createElement('i'), { className: 'dot' }));
  return a;
}

async function loadFriends() {
  try { S.friends = await api('/api/friends'); } catch (_) { return; }
  renderList();
  if (S.peer) renderHead();
}
async function loadRequests() {
  try { S.requests = await api('/api/friends/requests'); } catch (_) { S.requests = []; }
  renderRequests();
}
async function loadSaved() {
  try { S.saved = await api('/api/saved'); } catch (_) { return; }
  if (S.saved && S.peer && isSaved(S.peer)) {
    const p = S.saved.quota ? Math.min(100, (S.saved.used / S.saved.quota) * 100) : 0;
    $('savedFill').style.width = p + '%';
    $('savedText').textContent = size(S.saved.used) + ' از ' + size(S.saved.quota);
  }
}

// ---------------------------------------------------------------- list

function lastText(kind, body) {
  return ({ sticker: '🐱 استیکر', buzz: '🔔 BUZZ', image: '🖼 عکس', file: '📄 ' + (body || 'فایل'), voice: '🎤 پیام صوتی' }[kind]) || body || '';
}
function renderList() {
  const q = $('search').value.trim().toLowerCase();
  const list = $('list'); list.innerHTML = '';
  const rows = [];
  if (S.me && (!q || 'saved messages پیام‌های ذخیره‌شده'.includes(q))) rows.push({ saved: true, id: S.me.id });
  const fr = S.friends.filter((f) => !q || display(f).toLowerCase().includes(q) || (f.phone || '').includes(q))
    .sort((a, b) => (b.last_at || 0) - (a.last_at || 0));
  rows.push(...fr);
  for (const f of rows) {
    const r = document.createElement('div');
    r.className = 'row' + (S.peer === f.id ? ' on' : '');
    const mid = document.createElement('div'); mid.className = 'mid';
    const name = f.saved ? 'پیام‌های ذخیره‌شده' : display(f);
    const last = f.saved ? 'فضای شخصی شما' : (f.blocked ? 'مسدود' : lastText(f.last_kind, f.last_message));
    mid.innerHTML = `<div class="top"><span class="name">${esc(name)}${muted(f) ? ' 🔕' : ''}</span><span class="muted small">${f.last_at ? hhmm(f.last_at) : ''}</span></div>
      <div class="top"><span class="last">${esc(last)}</span>${f.unread ? `<span class="badge${muted(f) ? ' muted' : ''}">${fa(f.unread)}</span>` : ''}</div>`;
    r.append(avatar(f, f.online, f.saved), mid);
    r.onclick = () => openChat(f.id);
    list.append(r);
  }
  const total = S.friends.reduce((n, f) => n + (muted(f) ? 0 : f.unread || 0), 0);
  document.title = total ? `(${total}) CallMeow` : 'CallMeow';
}
$('search').addEventListener('input', renderList);

function renderRequests() {
  const box = $('requests'); box.innerHTML = '';
  for (const q of S.requests) {
    const d = document.createElement('div'); d.className = 'req';
    d.innerHTML = `<div class="mid"><b>${esc(display(q.from))}</b><div class="muted small">درخواست دوستی</div></div>`;
    const yes = Object.assign(document.createElement('button'), { className: 'yes', textContent: 'قبول' });
    const no = Object.assign(document.createElement('button'), { className: 'no', textContent: 'رد' });
    yes.onclick = () => respond(q.id, true); no.onclick = () => respond(q.id, false);
    d.append(yes, no); box.append(d);
  }
}
async function respond(id, accept) {
  try { await api('/api/friends/respond', { id, accept }); } catch (e) { toast(errText(e.message)); }
  loadRequests(); loadFriends();
}

$('addBtn').onclick = () => modal('<b>افزودن دوست</b><input id="addPhone" dir="ltr" placeholder="+98 912 000 0000">', [
  ['انصراف'], ['ارسال درخواست', async () => {
    const phone = $('addPhone').value.trim(); if (!phone) return false;
    try { const r = await api('/api/friends/request', { phone }); toast(r && r.friends ? 'دوست شدید!' : 'درخواست فرستاده شد.'); loadFriends(); }
    catch (e) { toast(errText(e.message)); return false; }
  }, 'primary'],
], 'addPhone');

$('menuBtn').onclick = (e) => {
  const items = [['دستگاه‌ها', devicesModal]];
  if (S.installPrompt) items.push(['نصب CallMeow روی این دستگاه', installApp]);
  if (IS_WEB && 'Notification' in window && Notification.permission === 'default') items.push(['روشن کردن اعلان‌ها', () => Notification.requestPermission().then(() => {})]);
  items.push(['نسخه و سرور', async () => { let v = ''; try { v = (await api('/api/app')).server_version; } catch (_) {} modal(`CallMeow ${IS_WEB ? 'وب' : 'ویندوز'} ${fa(APP_VERSION)}<br><span class="muted small" dir="ltr">${esc(S.server)} · server ${esc(v)}</span>`, [['باشه']]); }]);
  items.push(['خروج از حساب', () => modal('از حساب خارج می‌شوید؟', [['انصراف'], ['خروج', () => logout(false), 'danger']]), 'danger']);
  menu(e, items);
};

// ---------------------------------------------------------------- devices (0.9.0)

function devLabel(d) {
  if (!d) return 'دستگاه ناشناس';
  if (d === 'windows') return 'ویندوز (برنامه)';
  return d;
}
async function devicesModal() {
  let list;
  try { list = await api('/api/devices'); } catch (e) { toast(errText(e.message)); return; }
  const rows = list.map((d) => `<div class="dev"><div><b dir="auto">${esc(devLabel(d.device))}</b>${d.current ? ' <span class="muted small">(همین دستگاه)</span>' : ''}
    <div class="muted small">${d.online ? '🟢 آنلاین · ' : ''}ورود: ${esc(dayLabel(d.created_at))} ${hhmm(d.created_at)}</div></div>
    ${d.current ? '' : `<button class="devout" data-id="${esc(d.id)}">خروج</button>`}</div>`).join('');
  const others = list.filter((d) => !d.current).length;
  modal(`<b>دستگاه‌ها</b><div class="muted small">جاهایی که با این حساب وارد شده‌اید.</div><div class="devs">${rows}</div>`, [
    ['بستن'],
    ...(others ? [['خروج از همه‌ی دستگاه‌های دیگر', async () => {
      try { await api('/api/devices/signout', { others: true }); toast('از دستگاه‌های دیگر خارج شدید.'); } catch (e) { toast(errText(e.message)); }
    }, 'danger']] : []),
  ]);
  document.querySelectorAll('.devout').forEach((b) => b.onclick = async () => {
    try { await api('/api/devices/signout', { id: b.dataset.id }); } catch (e) { toast(errText(e.message)); }
    devicesModal();
  });
}

// ---------------------------------------------------------------- chat

async function openChat(id) {
  S.peer = id; S.reply = null; S.editing = null; updateReplyBar();
  $('empty').classList.add('hidden'); $('chatPane').classList.remove('hidden');
  $('savedBar').classList.toggle('hidden', !isSaved(id));
  $('buzzBtn').classList.toggle('hidden', isSaved(id));
  $('audioCallBtn').classList.toggle('hidden', !IS_WEB || isSaved(id));
  $('videoCallBtn').classList.toggle('hidden', !IS_WEB || isSaved(id));
  $('main').classList.add('inchat');
  renderHead(); renderList();
  if (!S.msgs.has(id)) S.msgs.set(id, []);
  renderMsgs(true);
  await loadMsgs(id, false);
  if (isSaved(id)) loadSaved();
  markRead();
  if (!matchMedia('(max-width: 720px)').matches) $('input').focus();
}
$('backBtn').onclick = () => { $('main').classList.remove('inchat'); S.peer = null; renderList(); };

function renderHead() {
  const id = S.peer, f = friend(id), saved = isSaved(id);
  $('peerAvatar').replaceWith(Object.assign(avatar(f || S.me, f && f.online, saved), { id: 'peerAvatar' }));
  $('peerName').textContent = saved ? 'پیام‌های ذخیره‌شده' : display(f);
  let st = '';
  if (saved) st = 'فقط خودتان می‌بینید';
  else if (S.typingUntil > Date.now()) st = 'در حال نوشتن…';
  else if (f && f.online) st = 'آنلاین';
  else if (f && f.last_seen) st = 'آخرین بازدید ' + dayLabel(f.last_seen) + ' ' + hhmm(f.last_seen);
  $('peerStatus').textContent = st;
  $('peerStatus').classList.toggle('typing', S.typingUntil > Date.now());
}

async function loadMsgs(id, older) {
  const arr = S.msgs.get(id) || [];
  if (older && (S.noMore.has(id) || loadMsgs.busy)) return;
  loadMsgs.busy = true;
  const real = arr.filter((m) => m.id > 0);
  const before = older && real.length ? real[0].id : 0;
  try {
    const got = await api(`/api/messages?with=${id}&limit=50` + (before ? `&before=${before}` : ''));
    got.reverse();
    if (got.length < 50) S.noMore.add(id);
    if (older) S.msgs.set(id, got.concat(arr));
    else {
      const pend = arr.filter((m) => m.id < 0);
      const have = new Set(got.map((m) => m.id));
      S.msgs.set(id, got.concat(arr.filter((m) => m.id > 0 && !have.has(m.id) && m.id > (got.length ? got[got.length - 1].id : 0)), pend));
    }
  } catch (_) {}
  loadMsgs.busy = false;
  if (S.peer === id) {
    const box = $('msgs'), h = box.scrollHeight, top = box.scrollTop;
    renderMsgs(!older);
    if (older) box.scrollTop = box.scrollHeight - h + top;
  }
}
// links in messages open in the default browser, not inside the app
$('msgs').addEventListener('click', (e) => {
  const a = e.target.closest('a[href]'); if (!a) return;
  e.preventDefault();
  try { if (T && T.opener) T.opener.openUrl(a.href); else window.open(a.href, '_blank'); } catch (_) {}
});
$('msgs').addEventListener('scroll', () => { if ($('msgs').scrollTop < 80 && S.peer) loadMsgs(S.peer, true); });

function renderMsgs(toBottom) {
  const box = $('msgs');
  const nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 120;
  box.innerHTML = '';
  const arr = S.msgs.get(S.peer) || [];
  let lastDay = '';
  for (const m of arr) {
    const d = dayLabel(m.created_at);
    if (d !== lastDay) { box.append(Object.assign(document.createElement('div'), { className: 'day', textContent: d })); lastDay = d; }
    box.append(bubble(m));
  }
  if (toBottom || nearBottom) box.scrollTop = box.scrollHeight;
}

function bubble(m) {
  const mine = S.me && m.from === S.me.id;
  if (m.kind === 'buzz') {
    return Object.assign(document.createElement('div'), { className: 'buzzline', textContent: (mine ? 'شما BUZZ زدید! ' : 'BUZZ!!! ') + '🔔 ' + hhmm(m.created_at) });
  }
  const b = document.createElement('div');
  b.className = 'msg ' + (m.kind || 'text') + (mine ? ' mine' : '') + (m.id < 0 ? ' pending' : '');
  b.dataset.id = m.id;
  if (m.reply_to) {
    const o = (S.msgs.get(S.peer) || []).find((x) => x.id === m.reply_to);
    const q = document.createElement('div'); q.className = 'quote';
    q.textContent = o ? (o.deleted ? 'پیام حذف‌شده' : lastText(o.kind, o.body)) : 'پاسخ';
    q.onclick = () => jumpTo(m.reply_to);
    b.append(q);
  }
  const f = m.file;
  if (m.kind === 'sticker') {
    b.append(Object.assign(document.createElement('img'), { src: stickerSrc(m.body), alt: '' }));
  } else if ((m.kind === 'image' || m.kind === 'file' || m.kind === 'voice') && f && f.expired) {
    b.className = b.className.replace(/\b(image)\b/, 'text');
    b.append(Object.assign(document.createElement('div'), { className: 'muted', textContent: '⌛ فایل منقضی شده: ' + (f.name || m.body) }));
  } else if (m.kind === 'image' && f) {
    const img = Object.assign(document.createElement('img'), { src: m.localUrl || fileUrl(f.id), alt: f.name, loading: 'lazy' });
    img.onclick = () => { $('viewerImg').src = img.src; $('viewer').classList.remove('hidden'); };
    b.append(img);
  } else if (m.kind === 'voice' && f) {
    const a = document.createElement('audio'); a.controls = true; a.preload = 'none'; a.src = fileUrl(f.id);
    const w = document.createElement('div'); w.append(a);
    if (f.duration_ms) w.append(Object.assign(document.createElement('div'), { className: 'muted small', textContent: '🎤 ' + dur(f.duration_ms) }));
    b.append(w);
  } else if (m.kind === 'file' && f) {
    const d = document.createElement('div'); d.className = 'file';
    d.innerHTML = `<span class="ico">📄</span><div><div class="fname">${esc(f.name)}</div><div class="fsize">${size(f.size)} · برای ذخیره کلیک کنید</div></div>`;
    d.onclick = () => download(f);
    b.append(d);
  } else if (m.kind === 'image' || m.kind === 'file' || m.kind === 'voice') {
    b.append(Object.assign(document.createElement('div'), { className: 'muted', textContent: (m.uploading ? '⏳ ' : '') + (m.body || '') }));
  } else {
    const t = document.createElement('div'); t.innerHTML = linkify(m.body); b.append(t);
  }
  const meta = document.createElement('div'); meta.className = 'meta';
  let tick = '';
  if (mine && !isSaved(S.peer)) tick = m.id < 0 ? ' 🕓' : (m.read ? ' <span class="tick read">✓✓</span>' : (m.delivered ? ' <span class="tick">✓✓</span>' : ' <span class="tick">✓</span>'));
  meta.innerHTML = (m.edited_at ? 'ویرایش‌شده · ' : '') + hhmm(m.created_at) + tick;
  b.append(meta);
  b.addEventListener('contextmenu', (e) => { e.preventDefault(); msgMenu(e, m, mine); });
  b.addEventListener('dblclick', () => { if (m.id > 0) setReply(m); });
  return b;
}

function jumpTo(id) {
  const el = $('msgs').querySelector(`[data-id="${id}"]`);
  if (!el) return;
  el.scrollIntoView({ block: 'center', behavior: 'smooth' });
  el.classList.remove('flash'); void el.offsetWidth; el.classList.add('flash');
}

function msgMenu(e, m, mine) {
  if (m.id < 0) return;
  const items = [['پاسخ', () => setReply(m)]];
  if (m.kind === 'text') items.push(['کپی متن', () => navigator.clipboard.writeText(m.body).then(() => toast('کپی شد'))]);
  if (m.file && !m.file.expired && m.kind !== 'text') items.push(['ذخیره‌ی فایل', () => download(m.file)]);
  if (mine && m.kind === 'text') items.push(['ویرایش', () => startEdit(m)]);
  items.push(['حذف برای هر دو', () => modal('این پیام برای هر دو طرف حذف شود؟', [['انصراف'], ['حذف', () => wsSend({ type: 'msg_delete', id: m.id }), 'danger']]), 'danger']);
  menu(e, items);
}

$('chatMenuBtn').onclick = (e) => {
  const f = friend(S.peer), items = [];
  if (f) {
    items.push([muted(f) ? 'روشن کردن اعلان' : 'بی‌صدا کردن', async () => {
      try { const r = await api('/api/mute', { user_id: f.id, until: muted(f) ? 0 : -1 }); f.muted_until = r.until; renderList(); } catch (er) { toast(errText(er.message)); }
    }]);
  }
  items.push(['پاک کردن کل گفتگو', () => modal('همه‌ی پیام‌های این گفتگو برای هر دو طرف پاک شود؟', [['انصراف'], ['پاک کن', () => wsSend({ type: 'chat_clear', with: S.peer }), 'danger']]), 'danger']);
  menu(e, items);
};

async function download(f) {
  toast('در حال دریافت ' + f.name + '…', 60000);
  try {
    const r = await fetch(fileUrl(f.id));
    if (!r.ok) throw new Error(String(r.status));
    const blob = await r.blob();
    const a = Object.assign(document.createElement('a'), { href: URL.createObjectURL(blob), download: f.name || 'file' });
    document.body.append(a); a.click(); a.remove();
    setTimeout(() => URL.revokeObjectURL(a.href), 60000);
    toast('ذخیره شد در پوشه‌ی Downloads');
  } catch (e) { toast(errText(e.message === '404' ? 'not_found' : 'network')); }
}

// ---------------------------------------------------------------- composer

function setReply(m) { S.reply = m; S.editing = null; updateReplyBar(); $('input').focus(); }
function startEdit(m) { S.editing = m; S.reply = null; $('input').value = m.body; updateReplyBar(); autosize(); $('input').focus(); }
function updateReplyBar() {
  const on = S.reply || S.editing;
  $('replyBar').classList.toggle('hidden', !on);
  if (S.editing) $('replyText').textContent = '✏️ ویرایش پیام';
  else if (S.reply) $('replyText').textContent = '↩️ پاسخ به: ' + lastText(S.reply.kind, S.reply.body).slice(0, 80);
}
$('replyCancel').onclick = () => { if (S.editing) $('input').value = ''; S.reply = null; S.editing = null; updateReplyBar(); autosize(); };

function autosize() { const t = $('input'); t.style.height = 'auto'; t.style.height = Math.min(t.scrollHeight, 160) + 'px'; }
$('input').addEventListener('input', () => {
  autosize();
  if (S.peer && !isSaved(S.peer) && Date.now() - S.lastTypingSent > 3000) { S.lastTypingSent = Date.now(); wsSend({ type: 'typing', to: S.peer }); }
});
$('input').addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); sendText(); }
  if (e.key === 'Escape') $('replyCancel').click();
});
$('sendBtn').onclick = sendText;

function newRef() { return 'w' + Date.now().toString(36) + Math.random().toString(36).slice(2, 8); }

function sendText() {
  const body = $('input').value.trim();
  if (!body || !S.peer) return;
  if (body.length > 8000) { toast('پیام خیلی طولانی است.'); return; }
  if (S.editing) {
    wsSend({ type: 'msg_edit', id: S.editing.id, body });
  } else {
    queueSend({ kind: 'text', body });
  }
  $('input').value = ''; S.reply = null; S.editing = null; updateReplyBar(); autosize();
}

function queueSend({ kind, body }) {
  const ref = newRef(), peer = S.peer;
  const m = { id: -Date.now(), from: S.me.id, to: peer, body, kind, reply_to: S.reply ? S.reply.id : 0, created_at: Date.now(), ref };
  S.msgs.get(peer).push(m);
  renderMsgs(true);
  const ok = wsSend({ type: 'msg_send', to: peer, body, kind, ref, reply_to: m.reply_to });
  if (!ok) pendingOut.push(m);
}
const pendingOut = []; // resent once the socket is back

// emoji and stickers
(function buildPicker() {
  const e = $('pickEmoji'), s = $('pickSticker');
  for (const x of EMOJI) { const d = document.createElement('div'); d.textContent = x; d.onclick = () => insertEmoji(x); e.append(d); }
  for (const id of STICKERS) {
    const d = document.createElement('div'); d.append(Object.assign(document.createElement('img'), { src: stickerSrc(id), loading: 'lazy', alt: '' }));
    d.onclick = () => { if (S.peer) { queueSend({ kind: 'sticker', body: id }); S.reply = null; updateReplyBar(); } $('picker').classList.add('hidden'); };
    s.append(d);
  }
  document.querySelectorAll('.picker .tabs button').forEach((b) => b.onclick = () => {
    document.querySelectorAll('.picker .tabs button').forEach((x) => x.classList.toggle('on', x === b));
    e.classList.toggle('hidden', b.dataset.tab !== 'emoji'); s.classList.toggle('hidden', b.dataset.tab !== 'sticker');
  });
})();
function insertEmoji(x) {
  const t = $('input'), a = t.selectionStart ?? t.value.length, b = t.selectionEnd ?? a;
  t.value = t.value.slice(0, a) + x + t.value.slice(b); t.selectionStart = t.selectionEnd = a + x.length; t.focus(); autosize();
}
$('emojiBtn').onclick = (e) => { e.stopPropagation(); $('picker').classList.toggle('hidden'); };
document.addEventListener('click', (e) => {
  if (!$('picker').contains(e.target) && e.target !== $('emojiBtn')) $('picker').classList.add('hidden');
  if (!$('menu').contains(e.target)) $('menu').classList.add('hidden');
});

// BUZZ
$('buzzBtn').onclick = () => {
  if (!S.peer || isSaved(S.peer)) return;
  const wait = S.lastBuzz + BUZZ_GAP - Date.now();
  if (wait > 0) { toast('هر ۱۰ ثانیه یک BUZZ. ' + fa(Math.ceil(wait / 1000)) + ' ثانیه صبر کنید.'); return; }
  if (wsSend({ type: 'buzz', to: S.peer })) { S.lastBuzz = Date.now(); shake(); }
  else toast(errText('network'));
};
function shake() { const c = $('chat'); c.classList.remove('shake'); void c.offsetWidth; c.classList.add('shake'); }
function ding() { const a = $('doorbell'); try { a.currentTime = 0; a.play().catch(() => {}); } catch (_) {} }

// ---------------------------------------------------------------- uploads

$('attachBtn').onclick = () => $('fileInput').click();
$('fileInput').onchange = () => { [...$('fileInput').files].forEach(upload); $('fileInput').value = ''; };
let dragN = 0;
$('chat').addEventListener('dragenter', (e) => { if (S.peer && e.dataTransfer.types.includes('Files')) { dragN++; $('dropHint').classList.remove('hidden'); } });
$('chat').addEventListener('dragleave', () => { if (--dragN <= 0) { dragN = 0; $('dropHint').classList.add('hidden'); } });
$('chat').addEventListener('dragover', (e) => e.preventDefault());
$('chat').addEventListener('drop', (e) => { e.preventDefault(); dragN = 0; $('dropHint').classList.add('hidden'); if (S.peer) [...e.dataTransfer.files].forEach(upload); });
$('input').addEventListener('paste', (e) => {
  const files = [...(e.clipboardData && e.clipboardData.files || [])];
  if (files.length && S.peer) { e.preventDefault(); files.forEach((f) => upload(f.name ? f : new File([f], 'image.png', { type: f.type }))); }
});

const IMAGE = /^image\/(jpeg|png|webp|gif|bmp)$/;
function upload(file) {
  const peer = S.peer, ref = newRef();
  const kind = IMAGE.test(file.type) ? 'image' : 'file';
  const name = file.name || (kind === 'image' ? 'image.png' : 'file');
  const replyTo = S.reply ? S.reply.id : 0; S.reply = null; updateReplyBar();
  const m = { id: -Date.now() - Math.random(), from: S.me.id, to: peer, body: name, kind, created_at: Date.now(), ref, uploading: true, reply_to: replyTo };
  if (kind === 'image') { m.localUrl = URL.createObjectURL(file); m.file = { id: 0, name, size: file.size }; }
  S.msgs.get(peer).push(m); renderMsgs(true);

  const row = document.createElement('div'); row.className = 'upload';
  row.innerHTML = `⬆️ ${esc(name)} · ${size(file.size)}<div class="bar"><i></i></div>`;
  $('uploads').append(row);
  const x = new XMLHttpRequest();
  const q = new URLSearchParams({ to: peer, name, kind, ref, reply_to: replyTo });
  x.open('POST', S.server + '/api/files?' + q);
  x.setRequestHeader('Authorization', 'Bearer ' + S.token);
  x.setRequestHeader('Content-Type', file.type || 'application/octet-stream');
  x.upload.onprogress = (e) => { if (e.lengthComputable) row.querySelector('i').style.width = (e.loaded / e.total * 100) + '%'; };
  const done = (err, j) => {
    row.remove();
    const arr = S.msgs.get(peer) || [];
    if (err) {
      const i = arr.indexOf(m); if (i >= 0) arr.splice(i, 1);
      if (S.peer === peer) renderMsgs(false);
      const saved = isSaved(peer);
      // Saved Messages has its own space, separate from the weekly upload quota
      modal(esc(name) + '<br>' + esc(saved && err === 'quota_exceeded' ? 'فضای پیام‌های ذخیره‌شده پر است. چند فایل را حذف کنید.' : uploadErrText(err, j)), [['باشه']]);
    } else if (isSaved(peer)) loadSaved();
  };
  x.onload = () => {
    if (x.status === 200) {
      let j = null; try { j = JSON.parse(x.responseText); } catch (_) {}
      if (j && j.message) gotMessage(j.message, ref);
      done(null);
    } else {
      let code = String(x.status), j = null; try { j = JSON.parse(x.responseText); code = j.error || code; } catch (_) {}
      done(code, j);
    }
  };
  x.onerror = () => done('network');
  x.send(file);
}

// ---------------------------------------------------------------- socket

function connect() {
  if (!S.token) return;
  const url = S.server.replace(/^http/, 'ws') + '/ws?token=' + encodeURIComponent(S.token);
  let ws;
  try { ws = new WebSocket(url); } catch (_) { return reconnect(); }
  S.ws = ws;
  const shown = setTimeout(() => { if (!S.wsOk) $('conn').classList.remove('hidden'); }, 1500);
  ws.onopen = () => {
    S.wsOk = true; S.retry = 0; clearTimeout(shown); $('conn').classList.add('hidden');
    for (const m of pendingOut.splice(0)) wsSend({ type: 'msg_send', to: m.to, body: m.body, kind: m.kind, ref: m.ref, reply_to: m.reply_to });
    loadFriends(); loadRequests();
    if (S.peer) loadMsgs(S.peer, false).then(markRead);
  };
  ws.onmessage = (e) => { let ev; try { ev = JSON.parse(e.data); } catch (_) { return; } onEvent(ev); };
  ws.onclose = () => {
    S.wsOk = false; clearTimeout(shown); $('conn').classList.remove('hidden');
    if (S.ws !== ws) return;
    reconnect();
    // signed out from another device (0.9.0): the API answers 401 and we go back to sign in
    if (S.token) api('/api/me').catch(() => {});
  };
  ws.onerror = () => {};
}
function reconnect() {
  S.ws = null;
  const ms = Math.min(30000, 1000 * Math.pow(2, S.retry++));
  setTimeout(() => { if (S.token && !S.ws) connect(); }, ms);
}
function wsSend(o) {
  if (!S.ws || S.ws.readyState !== 1) return false;
  S.ws.send(JSON.stringify(o)); return true;
}
setInterval(() => wsSend({ type: 'ping' }), 25000);

function peerOf(m) { return m.from === S.me.id ? m.to : m.from; }

function gotMessage(m, ref) {
  const peer = peerOf(m);
  if (!S.msgs.has(peer)) S.msgs.set(peer, []);
  const arr = S.msgs.get(peer);
  if (arr.some((x) => x.id === m.id)) return false;
  const i = ref ? arr.findIndex((x) => x.ref === ref) : -1;
  if (i >= 0) { if (arr[i].localUrl) URL.revokeObjectURL(arr[i].localUrl); arr[i] = m; } else arr.push(m);
  return true;
}

function onEvent(ev) {
  switch (ev.type) {
    case 'msg_new': {
      const m = ev.message; if (!m) return;
      const fresh = gotMessage(m, ev.ref);
      const peer = peerOf(m), incoming = m.from !== S.me.id;
      const f = friend(peer);
      if (f) {
        f.last_message = m.body; f.last_kind = m.kind; f.last_at = m.created_at;
        if (incoming && fresh && !(S.peer === peer && document.hasFocus())) f.unread = (f.unread || 0) + 1;
      }
      if (S.peer === peer) { renderMsgs(!incoming); if (incoming) markRead(); }
      renderList();
      if (incoming && fresh) onIncoming(m, f);
      break;
    }
    case 'msg_edited': case 'msg_delivered': case 'msg_read': case 'msg_deleted': case 'chat_cleared':
      patch(ev); break;
    case 'typing':
      if (ev.from === S.peer) { S.typingUntil = Date.now() + 4000; renderHead(); setTimeout(renderHead, 4100); }
      break;
    case 'presence': {
      const f = friend(ev.user_id);
      if (f) { f.online = ev.online; if (ev.last_seen) f.last_seen = ev.last_seen; renderList(); if (S.peer === f.id) renderHead(); }
      break;
    }
    case 'presence_refresh': case 'friend_added': case 'friend_removed':
      loadFriends(); loadRequests(); break;
    case 'friend_request':
      loadRequests(); notify('درخواست دوستی', display(ev.from)); break;
    case 'mute_changed': { const f = friend(ev.user_id); if (f) { f.muted_until = ev.until; renderList(); } break; }
    case 'buzz_failed':
      S.lastBuzz = 0;
      toast(ev.reason === 'too_soon' ? 'هر ۱۰ ثانیه یک BUZZ.' : ev.reason === 'muted' ? 'دوستتان شما را بی‌صدا کرده.' : errText(ev.reason));
      break;
    case 'error':
      if (ev.ref) { for (const arr of S.msgs.values()) { const i = arr.findIndex((x) => x.ref === ev.ref); if (i >= 0) arr.splice(i, 1); } if (S.peer) renderMsgs(false); }
      toast(errText(ev.error)); break;
    case 'read_sync': { // read on another of my devices (0.9.0)
      const f = friend(ev.with);
      if (f && f.unread) { f.unread = 0; renderList(); }
      break;
    }
    case 'call_incoming':
      if (CAN_CALL) { onCallEvent(ev); break; }
      notify((ev.video ? 'تماس تصویری از ' : 'تماس از ') + display(ev.from), IS_WEB ? 'برای تماس در مرورگر HTTPS لازم است؛ از گوشی جواب بدهید.' : 'برای جواب دادن از گوشی استفاده کنید.');
      toast('📞 تماس از ' + display(ev.from) + ' — روی گوشی جواب بدهید', 8000);
      break;
    case 'call_ringing': case 'call_failed': case 'call_accepted': case 'call_taken': case 'call_ended': case 'call_signal':
      if (CAN_CALL) onCallEvent(ev);
      break;
    case 'room_invite':
      toast('👥 دعوت به تماس گروهی — تماس گروهی را از گوشی وارد شوید (join group calls from the phone)', 9000); break;
  }
}

function patch(ev) {
  const each = (fn) => { for (const arr of S.msgs.values()) arr.forEach(fn); };
  if (ev.type === 'msg_edited' && ev.message) each((m) => { if (m.id === ev.message.id) Object.assign(m, ev.message); });
  if (ev.type === 'msg_delivered') each((m) => { if (m.id === ev.id) m.delivered = true; });
  if (ev.type === 'msg_read') { const arr = S.msgs.get(ev.by) || []; arr.forEach((m) => { if (m.from === S.me.id && m.id <= ev.up_to) { m.read = true; m.delivered = true; } }); }
  if (ev.type === 'msg_deleted') {
    for (const [k, arr] of S.msgs) S.msgs.set(k, arr.filter((m) => m.id !== ev.id));
    loadFriends(); if (S.peer && isSaved(S.peer)) loadSaved();
  }
  if (ev.type === 'chat_cleared') {
    const other = ev.peer_a === S.me.id ? ev.peer_b : ev.peer_a;
    S.msgs.set(other, []); loadFriends(); if (isSaved(other)) loadSaved();
  }
  if (S.peer) renderMsgs(false);
}

function markRead() {
  if (!S.peer || isSaved(S.peer) || !document.hasFocus()) return;
  const arr = S.msgs.get(S.peer) || [];
  const last = [...arr].reverse().find((m) => m.from === S.peer && m.id > 0);
  const f = friend(S.peer);
  if (last && (!markRead.sent[S.peer] || markRead.sent[S.peer] < last.id)) {
    markRead.sent[S.peer] = last.id;
    wsSend({ type: 'msg_read', with: S.peer, up_to: last.id });
  }
  if (f && f.unread) { f.unread = 0; renderList(); }
}
markRead.sent = {};
window.addEventListener('focus', markRead);

// ---------------------------------------------------------------- notifications

let notifyOk = false;
async function notifyPermission() {
  const n = T && T.notification;
  try {
    if (n) { notifyOk = await n.isPermissionGranted(); if (!notifyOk) notifyOk = (await n.requestPermission()) === 'granted'; }
  } catch (_) {}
  // browsers: ask on the first click (most only allow it after a click). Notifications come only
  // while a CallMeow tab or the installed app is open: no Web Push, which goes through Google/Mozilla.
  if (IS_WEB && 'Notification' in window && Notification.permission === 'default') {
    document.addEventListener('click', () => { try { Notification.requestPermission().catch(() => {}); } catch (_) {} }, { once: true });
  }
}
function webNotify(title, body, tag, sticky) {
  if (!('Notification' in window) || Notification.permission !== 'granted') return;
  const opt = { body, icon: 'icon-192.png', tag: tag || 'callmeow', lang: 'fa', dir: 'rtl', requireInteraction: !!sticky, renotify: !!tag };
  // installed apps on Android only allow notifications through the service worker
  if (S.swReg && S.swReg.showNotification) { S.swReg.showNotification(title, opt).catch(() => {}); return; }
  try { const x = new Notification(title, opt); x.onclick = () => { window.focus(); x.close(); }; } catch (_) {}
}
function notify(title, body, tag, sticky) {
  if (document.hasFocus()) return;
  if (IS_WEB) { webNotify(title, body, tag, sticky); return; }
  const n = T && T.notification;
  try { if (n && notifyOk) n.sendNotification({ title, body }); } catch (_) {}
  try { T && T.window && T.window.getCurrentWindow().requestUserAttention(2); } catch (_) {}
}
function onIncoming(m, f) {
  if (!f || muted(f)) return;
  if (m.kind === 'buzz') {
    ding();
    if (S.peer === f.id) shake();
    try { T && T.window && T.window.getCurrentWindow().requestUserAttention(1); } catch (_) {}
    notify(display(f), '🔔 BUZZ!!!');
    return;
  }
  if (S.peer === f.id && document.hasFocus()) return;
  notify(display(f), lastText(m.kind, m.body).slice(0, 120), 'chat-' + f.id);
}

// ---------------------------------------------------------------- small UI parts

function menu(e, items) {
  e.stopPropagation();
  const box = $('menu'); box.innerHTML = '';
  for (const [label, fn, cls] of items) {
    const d = document.createElement('div'); d.textContent = label; if (cls) d.className = cls;
    d.onclick = (ev) => { ev.stopPropagation(); box.classList.add('hidden'); fn(); };
    box.append(d);
  }
  box.classList.remove('hidden');
  const w = box.offsetWidth, h = box.offsetHeight;
  box.style.left = Math.max(4, Math.min(e.clientX - w, innerWidth - w - 4)) + 'px';
  box.style.top = Math.min(e.clientY, innerHeight - h - 4) + 'px';
}

function modal(html, buttons, focusId) {
  $('modalBody').innerHTML = html;
  const bx = $('modalBtns'); bx.innerHTML = '';
  const close = () => $('modal').classList.add('hidden');
  for (const [label, fn, cls] of buttons.slice().reverse()) {
    const b = Object.assign(document.createElement('button'), { textContent: label, className: cls || '' });
    b.onclick = async () => { if (fn && (await fn()) === false) return; close(); };
    bx.append(b);
  }
  $('modal').classList.remove('hidden');
  if (focusId) {
    const el = $(focusId); el.focus();
    el.onkeydown = (e) => { if (e.key === 'Enter') bx.firstChild.click(); };
  }
}
$('modal').addEventListener('click', (e) => { if (e.target === $('modal')) $('modal').classList.add('hidden'); });
$('viewer').onclick = () => $('viewer').classList.add('hidden');
document.addEventListener('keydown', (e) => { if (e.key === 'Escape') { $('viewer').classList.add('hidden'); $('modal').classList.add('hidden'); $('picker').classList.add('hidden'); } });

// ---------------------------------------------------------------- PWA (web app only)

if (IS_WEB && 'serviceWorker' in navigator && window.isSecureContext) {
  navigator.serviceWorker.register('sw.js', { scope: './' }).then((r) => { S.swReg = r; }).catch(() => {});
}
window.addEventListener('beforeinstallprompt', (e) => { e.preventDefault(); S.installPrompt = e; });
async function installApp() {
  const p = S.installPrompt; if (!p) return;
  S.installPrompt = null;
  try { p.prompt(); await p.userChoice; } catch (_) {}
}

// ---------------------------------------------------------------- 1:1 calls (web app, 0.9.0)
// The same signaling as the Android app over /ws: call_invite -> call_ringing / call_incoming,
// call_accept -> call_accepted (the caller then sends the offer), call_signal {offer | answer |
// ice | cam}, call_ping every 10 s while connecting or in the call, call_end / call_reject ->
// call_ended. TURN credentials and the relay-only policy come from /api/ice, like on the phone.

const CAN_CALL = IS_WEB && window.isSecureContext && !!(navigator.mediaDevices && navigator.mediaDevices.getUserMedia) && typeof RTCPeerConnection === 'function';
const CALL_END_TEXT = {
  ended: 'تماس تمام شد', rejected: 'رد شد', missed: 'جواب نداد', busy: 'مشغول است', taken: 'روی دستگاه دیگری جواب داده شد',
  offline: 'به سرور وصل نیست', failed: 'تماس برقرار نشد', not_allowed: 'فقط با دوستان می‌شود تماس گرفت',
  in_call_elsewhere: 'روی دستگاه دیگری در تماس هستید', media: 'به میکروفون یا دوربین دسترسی نیست',
};
let C = newCall();
function newCall() {
  return { state: 'idle', peer: null, video: false, id: 0, ref: '', cancelRef: '', pc: null, local: null, remote: null,
    videoSender: null, pendingIce: [], remoteSet: false, acceptedHere: false, offerer: false, muted: false, camOn: false,
    remoteCam: true, startedAt: 0, ringing: false, reconnecting: false, reason: '' };
}
const inCall = () => C.state !== 'idle' && C.state !== 'ended';

function callHelp() {
  const https = !window.isSecureContext;
  modal(https
    ? 'تماس در مرورگر فقط با HTTPS کار می‌کند: SSL را از منوی callmeow روی سرور روشن کنید.<br><span class="muted small" dir="ltr">Calls need HTTPS: enable SSL from the callmeow menu</span>'
    : 'این مرورگر تماس صوتی و تصویری را پشتیبانی نمی‌کند. از یک مرورگر تازه یا گوشی استفاده کنید.', [['باشه']]);
}
$('audioCallBtn').onclick = () => startCall(S.peer, false);
$('videoCallBtn').onclick = () => startCall(S.peer, true);

async function startCall(peerId, video) {
  const f = friend(peerId);
  if (!f || f.blocked) return;
  if (!CAN_CALL) { callHelp(); return; }
  if (inCall()) return;
  C = newCall();
  Object.assign(C, { state: 'outgoing', peer: f, video, ref: newRef(), acceptedHere: true, camOn: video });
  showCall(); ring(false);
  if (!await preparePeer()) { if (C.state === 'outgoing') finishCall(C.reason || 'failed'); return; }
  if (C.state !== 'outgoing') return; // hung up while the browser asked for the microphone
  if (!wsSend({ type: 'call_invite', to: f.id, video, ref: C.ref })) finishCall('offline');
}

async function acceptCall() {
  if (C.state !== 'incoming') return;
  C.acceptedHere = true; stopRing(); C.state = 'connecting'; renderCall();
  if (!await preparePeer()) {
    if (C.state === 'connecting') { wsSend({ type: 'call_reject', call_id: C.id }); finishCall(C.reason || 'failed'); }
    return;
  }
  if (C.state !== 'connecting') return;
  wsSend({ type: 'call_accept', call_id: C.id });
}
function declineCall() {
  if (C.state === 'incoming') wsSend({ type: 'call_reject', call_id: C.id });
  finishCall('rejected');
}
function hangupCall() {
  if (!inCall()) return;
  if (C.id) wsSend({ type: 'call_end', call_id: C.id });
  else if (C.state === 'outgoing') C.cancelRef = C.ref; // the server hasn't numbered it yet: end it when it does
  finishCall('ended');
}

async function getMedia(video) {
  const audio = { echoCancellation: true, noiseSuppression: true, autoGainControl: true };
  if (video) {
    try {
      return await navigator.mediaDevices.getUserMedia({ audio, video: { width: { ideal: 960 }, height: { ideal: 540 }, frameRate: { ideal: 30 }, facingMode: 'user' } });
    } catch (e) {
      if (e && e.name === 'NotAllowedError') throw e;
      // no camera (or it's busy): go on with voice only, camera off
    }
  }
  return navigator.mediaDevices.getUserMedia({ audio, video: false });
}

async function preparePeer() {
  let ice;
  try { ice = await api('/api/ice?peer=' + C.peer.id); } catch (_) { C.reason = 'failed'; return false; }
  C.kbps = Math.min(8000, Math.max(300, ice.max_video_kbps || 1200));
  let stream;
  try { stream = await getMedia(C.video); } catch (_) { C.reason = 'media'; return false; }
  if (!inCall()) { stream.getTracks().forEach((t) => t.stop()); return false; }
  C.local = stream;
  if (C.video && !stream.getVideoTracks().length) C.camOn = false;
  const pc = new RTCPeerConnection({
    iceServers: (ice.ice_servers || []).map((s) => Object.assign({ urls: s.urls }, s.username ? { username: s.username, credential: s.credential } : {})),
    iceTransportPolicy: ice.transport_policy === 'relay' ? 'relay' : 'all',
    bundlePolicy: 'max-bundle', rtcpMuxPolicy: 'require',
  });
  C.pc = pc; C.remoteSet = false; C.pendingIce = [];
  for (const t of stream.getTracks()) {
    const sender = pc.addTrack(t, stream);
    if (t.kind === 'video') C.videoSender = sender;
  }
  pc.onicecandidate = (e) => {
    const c = e.candidate;
    if (c && c.candidate) signal({ kind: 'ice', candidate: c.candidate, mid: c.sdpMid, index: c.sdpMLineIndex });
  };
  pc.ontrack = (e) => {
    if (!C.remote) C.remote = new MediaStream();
    if (!C.remote.getTracks().includes(e.track)) C.remote.addTrack(e.track);
    const v = $('remoteVideo');
    if (v.srcObject !== C.remote) v.srcObject = C.remote;
    v.play().catch(() => {});
    renderCall();
  };
  pc.onconnectionstatechange = () => { if (C.pc === pc) onConnState(pc.connectionState); };
  $('localVideo').srcObject = stream;
  renderCall();
  return true;
}

function signal(data) { if (C.id) wsSend({ type: 'call_signal', call_id: C.id, data }); }

async function makeOffer(restart) {
  const pc = C.pc; if (!pc) return;
  try {
    const o = await pc.createOffer({ iceRestart: !!restart, offerToReceiveAudio: true, offerToReceiveVideo: C.video });
    await pc.setLocalDescription(o);
    signal({ kind: 'offer', sdp: o.sdp });
  } catch (_) {}
}
function remoteReady() {
  C.remoteSet = true;
  const q = C.pendingIce.splice(0);
  for (const c of q) C.pc.addIceCandidate(c).catch(() => {});
}
async function onSignal(d) {
  const pc = C.pc;
  switch (d.kind) {
    case 'offer':
      if (!pc) return;
      try {
        await pc.setRemoteDescription({ type: 'offer', sdp: d.sdp }); remoteReady();
        const a = await pc.createAnswer();
        await pc.setLocalDescription(a);
        signal({ kind: 'answer', sdp: a.sdp });
      } catch (_) {}
      break;
    case 'answer':
      if (!pc) return;
      try { await pc.setRemoteDescription({ type: 'answer', sdp: d.sdp }); remoteReady(); } catch (_) {}
      break;
    case 'ice': {
      const c = { candidate: d.candidate, sdpMid: d.mid, sdpMLineIndex: d.index };
      if (pc && C.remoteSet) pc.addIceCandidate(c).catch(() => {}); else C.pendingIce.push(c);
      break;
    }
    case 'cam':
      C.remoteCam = d.on !== false; renderCall(); break;
  }
}

function onConnState(st) {
  if (!inCall()) return;
  if (st === 'connected') {
    C.state = 'active'; C.reconnecting = false;
    if (!C.startedAt) C.startedAt = Date.now();
    capBitrate();
  } else if (st === 'disconnected') {
    C.reconnecting = true;
  } else if (st === 'failed') {
    // like the phone (0.8.2): the side that sent the first offer restarts ICE; give up after 20 s
    C.reconnecting = true;
    if (C.offerer) { try { C.pc.restartIce && C.pc.restartIce(); } catch (_) {} makeOffer(true); }
    const pc = C.pc;
    setTimeout(() => { if (C.pc === pc && pc.connectionState === 'failed') hangupCall(); }, 20000);
  }
  renderCall();
}

// video within the server's ceiling; voice keeps priority when bandwidth is short
function capBitrate() {
  if (!C.pc) return;
  for (const s of C.pc.getSenders()) {
    if (!s.track) continue;
    try {
      const p = s.getParameters();
      if (!p.encodings || !p.encodings.length) p.encodings = [{}];
      if (s.track.kind === 'video') { p.encodings[0].maxBitrate = C.kbps * 1000; p.encodings[0].maxFramerate = 30; p.degradationPreference = 'balanced'; }
      else p.encodings[0].priority = 'high';
      s.setParameters(p).catch(() => {});
    } catch (_) {}
  }
}

function onCallEvent(ev) {
  const id = ev.call_id;
  switch (ev.type) {
    case 'call_ringing':
      if (C.cancelRef && ev.ref === C.cancelRef) { wsSend({ type: 'call_end', call_id: id }); C.cancelRef = ''; return; }
      if (ev.ref === C.ref && C.state === 'outgoing') { C.id = id; C.ringing = !!ev.online; renderCall(); }
      break;
    case 'call_failed':
      if (ev.ref === C.ref && inCall()) finishCall(ev.reason || 'failed');
      break;
    case 'call_incoming': {
      if (inCall()) return; // the server already tells a second caller we're busy
      const from = ev.from || {};
      const f = friend(from.id) || from;
      C = newCall();
      Object.assign(C, { state: 'incoming', peer: f, video: !!ev.video, id, camOn: !!ev.video });
      const silent = muted(friend(from.id));
      showCall();
      if (!silent) ring(true);
      notify((ev.video ? 'تماس تصویری از ' : 'تماس از ') + display(f), 'برای جواب دادن CallMeow را باز کنید.', 'call', true);
      break;
    }
    case 'call_accepted':
      if (id === C.id && C.state === 'outgoing') {
        stopRing(); C.state = 'connecting'; C.offerer = true; renderCall();
        makeOffer(false);
      }
      break;
    case 'call_taken': // answered on another of my devices
      if (id === C.id && C.state === 'incoming' && !C.acceptedHere) finishCall('taken');
      break;
    case 'call_ended':
      if (id === C.id && inCall()) {
        if (C.state === 'incoming' && ev.status === 'missed') notify('تماس بی‌پاسخ', display(C.peer), 'call');
        finishCall(ev.status || 'ended');
      }
      break;
    case 'call_signal':
      if (id === C.id && (C.state === 'connecting' || C.state === 'active')) onSignal(ev.data || {});
      break;
  }
}

// keepalive like the phone (0.2.5+): if the server already ended the call it answers call_ended
setInterval(() => {
  if (C.id && (C.state === 'connecting' || C.state === 'active')) wsSend({ type: 'call_ping', call_id: C.id });
}, 10000);
setInterval(() => { if (C.state === 'active') renderTimer(); }, 1000);

function finishCall(reason) {
  if (!inCall()) return;
  stopRing();
  if (C.pc) { try { C.pc.close(); } catch (_) {} }
  if (C.local) C.local.getTracks().forEach((t) => t.stop());
  C.pc = null; C.local = null; C.remote = null;
  $('remoteVideo').srcObject = null; $('localVideo').srcObject = null;
  C.state = 'ended'; C.reason = C.reason === 'media' ? 'media' : reason;
  renderCall();
  const mine = C;
  setTimeout(() => { if (C === mine && C.state === 'ended') { C = newCall(); C.cancelRef = mine.cancelRef; $('call').classList.add('hidden'); } }, C.reason === 'media' ? 3500 : 1800);
}

// ---- ringing

let ringBlink = 0;
function ring(incoming) {
  const a = $('ringtone');
  a.volume = incoming ? 1 : 0.3; // calling out: the meow, softer, like the phone's ringback
  a.currentTime = 0;
  const p = a.play();
  if (p) p.catch(() => { if (incoming) showRingBanner(); });
  if (incoming) {
    clearInterval(ringBlink);
    const name = display(C.peer);
    ringBlink = setInterval(() => { document.title = document.title.startsWith('📞') ? 'CallMeow' : '📞 ' + name; }, 1000);
  }
}
// autoplay blocked (no click on the page yet): a banner you can't miss, and a click starts the sound
function showRingBanner() {
  const b = $('ringBanner');
  b.textContent = '📞 ' + (C.video ? 'تماس تصویری از ' : 'تماس از ') + display(C.peer) + ' — برای صدای زنگ اینجا کلیک کنید';
  b.classList.remove('hidden');
}
$('ringBanner').onclick = () => { $('ringBanner').classList.add('hidden'); if (C.state === 'incoming') $('ringtone').play().catch(() => {}); };
function stopRing() {
  const a = $('ringtone'); a.pause(); a.currentTime = 0;
  $('ringBanner').classList.add('hidden');
  clearInterval(ringBlink); ringBlink = 0; renderList();
}

// ---- call screen

function showCall() {
  $('call').classList.remove('hidden');
  $('menu').classList.add('hidden'); $('picker').classList.add('hidden');
  renderCall();
}
function renderTimer() {
  const t = C.startedAt ? dur(Date.now() - C.startedAt) : '';
  $('callTimer').textContent = t;
  if (C.state === 'active') $('callStatus').textContent = t + (C.reconnecting ? ' · در حال اتصال دوباره…' : '');
}
function renderCall() {
  const box = $('call');
  if (C.state === 'idle') { box.classList.add('hidden'); return; }
  const p = C.peer || {};
  const av = avatar(p, false); av.id = 'callAvatar'; av.classList.add('big');
  $('callAvatar').replaceWith(av);
  $('callName').textContent = display(p);
  $('callTopName').textContent = display(p);
  let st = '';
  switch (C.state) {
    case 'outgoing': st = C.ringing ? 'در حال زنگ خوردن…' : 'در حال تماس…'; break;
    case 'incoming': st = C.video ? 'تماس تصویری ورودی' : 'تماس صوتی ورودی'; break;
    case 'connecting': st = 'در حال وصل شدن…'; break;
    case 'ended': st = CALL_END_TEXT[C.reason] || CALL_END_TEXT.ended; break;
  }
  $('callStatus').textContent = st;
  if (C.state === 'active') renderTimer();
  const hasRemoteVideo = !!(C.remote && C.remote.getVideoTracks().length);
  box.classList.toggle('video', C.video);
  box.classList.toggle('audio', !C.video || !hasRemoteVideo);
  box.classList.toggle('live', C.state === 'active' || C.state === 'connecting');
  box.classList.toggle('nocam', !C.remoteCam);
  box.classList.toggle('ringing', C.state === 'incoming' || C.state === 'outgoing');
  const localOn = C.video && C.camOn && C.local && C.local.getVideoTracks().length && inCall();
  $('localVideo').classList.toggle('hidden', !localOn);
  const incoming = C.state === 'incoming', ended = C.state === 'ended';
  $('cAccept').classList.toggle('hidden', !incoming);
  $('cDecline').classList.toggle('hidden', !incoming);
  $('cHang').classList.toggle('hidden', incoming || ended);
  $('cMute').classList.toggle('hidden', incoming || ended);
  $('cCam').classList.toggle('hidden', incoming || ended || !C.video || !(C.local && C.local.getVideoTracks().length));
  $('cMute').classList.toggle('off', C.muted);
  $('cMute').textContent = C.muted ? '🔇' : '🎤';
  $('cCam').classList.toggle('off', !C.camOn);
}

$('cAccept').onclick = acceptCall;
$('cDecline').onclick = declineCall;
$('cHang').onclick = hangupCall;
$('cMute').onclick = () => {
  C.muted = !C.muted;
  if (C.local) C.local.getAudioTracks().forEach((t) => { t.enabled = !C.muted; });
  renderCall();
};
$('cCam').onclick = () => {
  if (!C.video || !C.local) return;
  C.camOn = !C.camOn;
  C.local.getVideoTracks().forEach((t) => { t.enabled = C.camOn; });
  signal({ kind: 'cam', on: C.camOn });
  renderCall();
};
// closing the tab mid-call hangs up instead of leaving the other side waiting
window.addEventListener('pagehide', () => { if (C.id && (C.state === 'connecting' || C.state === 'active' || C.state === 'outgoing')) wsSend({ type: 'call_end', call_id: C.id }); });

// ---------------------------------------------------------------- go

if (S.token && S.server && S.me) start(); else showSetup();
