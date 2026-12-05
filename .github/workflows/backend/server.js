// MinePhone server. Node 22+, no npm packages. Run: node server.js
'use strict';
const http = require('node:http');
const crypto = require('node:crypto');
const fs = require('node:fs');

const PORT = Number(process.env.PORT || 8787);
const HOST = process.env.HOST || '0.0.0.0';
const DATA = process.env.DATA_FILE || 'data.json';
const INVITE = process.env.INVITE_CODE || '';
const AI_KEY = process.env.ANTHROPIC_API_KEY || '';
const AI_MODEL = process.env.AI_MODEL || 'claude-haiku-5-5';
const AI_URL = process.env.AI_URL || 'https://api.anthropic.com/v1/messages';
const AI_DAILY = Number(process.env.AI_DAILY_LIMIT || 50);
const YT_KEY = process.env.YOUTUBE_API_KEY || '';
const NAME = /^[A-Za-z0-9_]{3,16}$/;
const MAX_FRAME = 256 * 1024;

let db = { users: {}, groups: {}, messages: [] };
if (fs.existsSync(DATA)) db = JSON.parse(fs.readFileSync(DATA, 'utf8'));
let dirty = false;
function save() {
  if (!dirty) return;
  fs.writeFileSync(DATA + '.tmp', JSON.stringify(db), { mode: 0o600 });
  fs.renameSync(DATA + '.tmp', DATA);
  dirty = false;
}
setInterval(save, 3000).unref();
for (const s of ['SIGINT', 'SIGTERM']) process.on(s, () => { save(); process.exit(0); });

const online = new Map(); // username -> client
const calls = new Map();  // username -> { peer, active, caller, timer }
const hash = (s) => crypto.createHash('sha256').update(s).digest('hex');
const has = (obj, k) => Object.prototype.hasOwnProperty.call(obj, k);
// "friends" = both people added each other. Required for presence, messages, calls and games.
const friends = (a, b) => has(db.users, a) && has(db.users, b) && db.users[a].contacts.includes(b) && db.users[b].contacts.includes(a);

// ---- minimal WebSocket framing (RFC 6455)
function frame(opcode, payload) {
  const n = payload.length;
  const head = n < 126 ? Buffer.from([0x80 | opcode, n])
    : n < 65536 ? Buffer.from([0x80 | opcode, 126, n >> 8, n & 255])
    : Buffer.alloc(10);
  if (n >= 65536) { head[0] = 0x80 | opcode; head[1] = 127; head.writeBigUInt64BE(BigInt(n), 2); }
  return Buffer.concat([head, payload]);
}
const send = (client, msg) => {
  if (!client || client.socket.destroyed) return;
  if (client.socket.writableLength > 4e6) return client.socket.destroy(); // hopelessly slow reader
  client.socket.write(frame(1, Buffer.from(JSON.stringify(msg))));
};
const sendTo = (user, msg) => send(online.get(user), msg);
const error = (client, text) => send(client, { type: 'error', text });

const server = http.createServer((req, res) => res.end('MinePhone server\n'));
server.on('upgrade', (req, socket) => {
  const key = req.headers['sec-websocket-key'];
  if (!key) return socket.destroy();
  const accept = crypto.createHash('sha1').update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
  socket.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n'
    + `Sec-WebSocket-Accept: ${accept}\r\n\r\n`);
  socket.setNoDelay(true);
  const client = { socket, user: null, tokens: 300, last: Date.now(), ai: new Map(), alive: true };
  let buf = Buffer.alloc(0), parts = [], size = 0;
  const loginTimer = setTimeout(() => { if (!client.user) socket.destroy(); }, 10000);
  const ping = setInterval(() => {
    if (!client.alive) return socket.destroy();
    client.alive = false;
    socket.write(frame(9, Buffer.alloc(0)));
  }, 20000);

  socket.on('data', (chunk) => {
    buf = Buffer.concat([buf, chunk]);
    while (buf.length >= 2 && !socket.destroyed) {
      const fin = buf[0] & 0x80, op = buf[0] & 15, masked = buf[1] & 0x80;
      let len = buf[1] & 127, off = 2;
      if (len === 126) { if (buf.length < 4) return; len = buf.readUInt16BE(2); off = 4; }
      else if (len === 127) { if (buf.length < 10) return; len = Number(buf.readBigUInt64BE(2)); off = 10; }
      if (!masked || len > MAX_FRAME) return socket.destroy();
      if (buf.length < off + 4 + len) return;
      const mask = buf.subarray(off, off + 4);
      const data = Buffer.from(buf.subarray(off + 4, off + 4 + len));
      for (let i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
      buf = buf.subarray(off + 4 + len);
      if (op === 8) return socket.end(frame(8, Buffer.alloc(0)));
      if (op === 9) { socket.write(frame(10, data)); continue; }
      if (op === 10) { client.alive = true; continue; }
      parts.push(data);
      size += data.length;
      if (size > MAX_FRAME) return socket.destroy();
      if (!fin) continue;
      const text = Buffer.concat(parts).toString('utf8');
      parts = []; size = 0;
      client.alive = true;
      // token bucket: 60 messages/s sustained (voice needs 25/s)
      const now = Date.now();
      client.tokens = Math.min(300, client.tokens + (now - client.last) * 0.06);
      client.last = now;
      if (--client.tokens < 0) return socket.destroy();
      try {
        const msg = JSON.parse(text);
        if (!client.user) login(client, msg); else handle(client, msg);
      } catch (e) {
        console.error('bad message:', e.message);
        error(client, 'Bad request');
      }
    }
  });
  socket.on('error', () => socket.destroy());
  socket.on('end', () => socket.destroy()); // peer vanished without a close frame
  socket.on('close', () => {
    clearTimeout(loginTimer);
    clearInterval(ping);
    for (const abort of client.ai.values()) abort.abort();
    if (!client.user || online.get(client.user) !== client) return;
    online.delete(client.user);
    hangup(client.user, 'Connection lost');
    presence(client.user, false);
  });
});

function login(client, m) {
  const fatal = (text) => { send(client, { type: 'fatal', text }); client.socket.end(); };
  if (m.type !== 'hello' || typeof m.user !== 'string' || !NAME.test(m.user) || typeof m.token !== 'string' || m.token.length < 32) return fatal('Invalid login');
  if (INVITE && m.invite !== INVITE) return fatal('Wrong server invite code');
  const me = m.user;
  if (['__proto__', 'constructor', 'prototype'].includes(me)) return fatal('Invalid login');
  // first come, first served: the name belongs to whoever registered its secret first
  if (!has(db.users, me)) { db.users[me] = { token: hash(m.token), contacts: [], ai: { day: '', count: 0 } }; dirty = true; }
  else if (db.users[me].token !== hash(m.token)) return fatal('That username belongs to someone else');
  online.get(me)?.socket.destroy();
  hangup(me, 'Signed in again');
  client.user = me;
  online.set(me, client);
  const groups = Object.values(db.groups).filter((g) => g.members.includes(me));
  const ids = new Set(groups.map((g) => g.id));
  const history = db.messages.filter((x) => x.from === me || x.to === me || ids.has(x.to)).slice(-300);
  send(client, {
    type: 'welcome', contacts: db.users[me].contacts, history,
    groups: groups.map((g) => ({ type: 'group', ...g })),
    online: db.users[me].contacts.filter((c) => friends(me, c) && online.has(c)),
  });
  presence(me, true);
}

function presence(user, isOnline) {
  for (const c of db.users[user].contacts) if (friends(user, c)) sendTo(c, { type: 'presence', user, online: isOnline });
}

function hangup(user, reason) {
  const call = calls.get(user);
  if (!call) return;
  clearTimeout(call.timer);
  calls.delete(user);
  calls.delete(call.peer);
  sendTo(call.peer, { type: 'ended', reason });
}

function handle(client, m) {
  const me = client.user, user = db.users[me];
  switch (m.type) {
    case 'contact_add': {
      if (typeof m.user !== 'string' || !NAME.test(m.user) || m.user === me || user.contacts.length >= 200) return;
      if (!user.contacts.includes(m.user)) { user.contacts.push(m.user); dirty = true; }
      if (friends(me, m.user)) {
        send(client, { type: 'presence', user: m.user, online: online.has(m.user) });
        sendTo(m.user, { type: 'presence', user: me, online: true });
      }
      return;
    }
    case 'contact_remove': {
      const wasFriend = friends(me, m.user);
      user.contacts = user.contacts.filter((c) => c !== m.user);
      dirty = true;
      if (wasFriend) sendTo(m.user, { type: 'presence', user: me, online: false });
      if (calls.get(me)?.peer === m.user) { hangup(me, 'Call ended'); send(client, { type: 'ended', reason: 'Contact removed' }); }
      return;
    }
    case 'msg': {
      if (typeof m.to !== 'string' || typeof m.text !== 'string' || !m.text.trim()) return;
      let recipients;
      if (m.to.startsWith('#')) {
        const g = has(db.groups, m.to) ? db.groups[m.to] : null;
        if (!g || !g.members.includes(me)) return error(client, 'You are not in that group');
        recipients = g.members;
      } else {
        if (!friends(me, m.to)) return error(client, `${m.to} has not added you yet. Message not sent.`);
        recipients = [me, m.to];
      }
      const out = { type: 'msg', from: me, to: m.to, text: m.text.slice(0, 500), ts: Date.now() };
      db.messages.push(out);
      if (db.messages.length > 20000) db.messages.splice(0, 1000);
      dirty = true;
      for (const r of recipients) sendTo(r, out);
      return;
    }
    case 'group_create': {
      if (typeof m.name !== 'string' || !Array.isArray(m.members)) return;
      const members = [me, ...new Set(m.members.filter((x) => x !== me && friends(me, x)))].slice(0, 20);
      if (members.length < 2) return error(client, 'Group members must have added you back');
      const g = { id: '#' + crypto.randomUUID().slice(0, 8), name: m.name.slice(0, 30), members };
      db.groups[g.id] = g;
      dirty = true;
      for (const r of members) sendTo(r, { type: 'group', ...g });
      return;
    }
    case 'call': {
      const fail = (reason) => send(client, { type: 'ended', reason });
      if (!friends(me, m.to)) return fail('They have not added you yet');
      if (!online.has(m.to)) return fail('They are offline');
      if (calls.has(me) || calls.has(m.to)) return fail('Line busy');
      const timer = setTimeout(() => { hangup(me, 'No answer'); send(client, { type: 'ended', reason: 'No answer' }); }, 30000);
      calls.set(me, { peer: m.to, active: false, caller: true, timer });
      calls.set(m.to, { peer: me, active: false, caller: false, timer });
      sendTo(m.to, { type: 'incoming', from: me });
      return;
    }
    case 'accept': {
      const call = calls.get(me);
      if (!call || call.caller || call.active) return;
      clearTimeout(call.timer);
      call.active = calls.get(call.peer).active = true;
      sendTo(call.peer, { type: 'accepted' });
      return;
    }
    case 'hangup': return hangup(me, 'Call ended');
    case 'audio': {
      const call = calls.get(me);
      if (call?.active && typeof m.d === 'string' && m.d.length < 6000) sendTo(call.peer, { type: 'audio', d: m.d });
      return;
    }
    case 'game':
      if (friends(me, m.to) && m.data && JSON.stringify(m.data).length < 500) {
        if (!online.has(m.to)) return error(client, `${m.to} is offline`);
        sendTo(m.to, { type: 'game', from: me, data: m.data });
      }
      return;
    case 'yt': return youtube(client, m).catch((e) => { console.error(e.message); error(client, 'YouTube request failed'); });
    case 'ai': return ai(client, m);
    case 'ai_stop': client.ai.get(m.id)?.abort(); return;
  }
}

const decode = (s) => String(s || '').replace(/&#39;/g, "'").replace(/&quot;/g, '"').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');

async function youtube(client, m) {
  if (!YT_KEY) return error(client, 'This server has no YouTube API key');
  const params = new URLSearchParams({ part: 'snippet', maxResults: '20', key: YT_KEY });
  let path = 'search';
  if (m.tag === 'playlist') {
    path = 'playlistItems';
    params.set('playlistId', String(m.playlist).slice(0, 80));
    params.set('maxResults', '50');
  } else if (m.q) { params.set('q', String(m.q).slice(0, 100)); params.set('type', 'video'); }
  else { path = 'videos'; params.set('chart', 'mostPopular'); }
  const res = await fetch(`https://www.googleapis.com/youtube/v3/${path}?${params}`, { signal: AbortSignal.timeout(10000) });
  if (!res.ok) return error(client, `YouTube returned ${res.status}`);
  const items = (await res.json()).items.map((i) => ({
    id: i.snippet.resourceId?.videoId || i.id?.videoId || (typeof i.id === 'string' ? i.id : ''),
    title: decode(i.snippet.title),
    channel: decode(i.snippet.videoOwnerChannelTitle || i.snippet.channelTitle),
    thumb: i.snippet.thumbnails?.medium?.url || '',
  })).filter((i) => i.id);
  send(client, { type: 'yt_result', tag: m.tag === 'playlist' ? 'playlist' : 'search', items });
}

async function ai(client, m) {
  const id = String(m.id).slice(0, 64);
  const done = (message = '') => send(client, { type: 'ai_done', id, error: message });
  if (!AI_KEY) return done('This server has no AI API key');
  if (client.ai.size) return done('Wait for the current answer to finish');
  const messages = (Array.isArray(m.messages) ? m.messages : [])
    .filter((x) => (x.role === 'user' || x.role === 'assistant') && typeof x.content === 'string' && x.content)
    .map((x) => ({ role: x.role, content: x.content.slice(0, 4000) })).slice(-20);
  while (messages.length && messages[0].role !== 'user') messages.shift();
  if (!messages.length) return done('Empty question');
  const usage = db.users[client.user].ai, today = new Date().toISOString().slice(0, 10);
  if (usage.day !== today) Object.assign(usage, { day: today, count: 0 });
  if (usage.count >= AI_DAILY) return done('Daily AI limit reached');
  usage.count++;
  dirty = true;
  const abort = new AbortController();
  client.ai.set(id, abort);
  const timer = setTimeout(() => abort.abort(), 120000);
  try {
    const res = await fetch(AI_URL, {
      method: 'POST', signal: abort.signal,
      headers: { 'content-type': 'application/json', 'x-api-key': AI_KEY, 'anthropic-version': '2023-06-01' },
      body: JSON.stringify({
        model: AI_MODEL, max_tokens: 1024, stream: true, messages,
        system: 'You are the assistant on a small phone screen inside Minecraft. Be concise and use plain text, no markdown.',
      }),
    });
    if (!res.ok) { console.error('AI error', res.status, await res.text()); return done(`AI service returned ${res.status}`); }
    const decoder = new TextDecoder();
    let pending = '';
    for await (const chunk of res.body) {
      pending += decoder.decode(chunk, { stream: true });
      const lines = pending.split('\n');
      pending = lines.pop();
      for (const line of lines) {
        if (!line.startsWith('data:')) continue;
        const event = JSON.parse(line.slice(5));
        if (event.type === 'content_block_delta' && event.delta.text) send(client, { type: 'ai_delta', id, text: event.delta.text });
        if (event.type === 'error') return done('AI service error');
      }
    }
    done();
  } catch (e) {
    done(abort.signal.aborted ? 'Stopped' : 'AI request failed');
  } finally {
    clearTimeout(timer);
    client.ai.delete(id);
  }
}

server.listen(PORT, HOST, () => console.log(`MinePhone server on ${HOST}:${PORT}  (AI ${AI_KEY ? 'on' : 'off'}, YouTube ${YT_KEY ? 'on' : 'off'})`));
