#!/usr/bin/env node
/**
 * Droid-Post 管理页「手机预览台」—— 本地 mock 服务，零第三方依赖。
 *
 * 作用：
 *   - 直接读取并返回真实页面 app/src/main/assets/web/index.html（改完刷新即可看到，不改动源文件）
 *   - mock 掉页面依赖的全部 HTTP 接口，附带一批看起来像真机的数据
 *   - 实现一个只发不收的迷你 WebSocket /events，让页面显示「实时已连接」并持续冒出新记录
 *
 * 用法：
 *   node tools/preview/serve.mjs            # http://localhost:8787
 *   node tools/preview/serve.mjs --port 9000
 *
 * 说明：数据全部在内存里，重启即重置；不连手机、不碰真实服务端。
 */
import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash, randomUUID } from 'node:crypto';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = join(HERE, '..', '..');
const APP_FILE = join(REPO, 'app', 'src', 'main', 'assets', 'web', 'index.html');
const SHELL_FILE = join(HERE, 'shell.html');
const GRADLE_FILE = join(REPO, 'app', 'build.gradle.kts');

/** 与真机一致：版本号 = build.gradle.kts 的 baseVersion + git 提交数（每次提交自动 +1） */
function mockVersion() {
  try {
    const m = readFileSync(GRADLE_FILE, 'utf8').match(/val baseVersion\s*=\s*"([^"]+)"/);
    const base = m ? m[1] : '0.1';
    const count = Number(execFileSync('git', ['rev-list', '--count', 'HEAD'], {
      cwd: REPO, encoding: 'utf8'
    }).trim());
    if (Number.isFinite(count) && count > 0) return `${base}.${count}-dev`;
  } catch { /* 无 git / 源码压缩包：回退 */ }
  return '0.1.0-dev';
}

const argPort = process.argv.indexOf('--port');
const PORT = Number(argPort > -1 ? process.argv[argPort + 1] : process.env.PORT || 8787);

const WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';

const TYPE_META = {
  face: '/api/v1/record/face',
  stranger: '/api/v1/stranger',
  visit: '/api/v1/recordvisit',
  recognition: '/api/v1/recognition',
  verify: '/api/v1/verify_user',
  enroll: '/api/v1/updateEnrollResult',
  addFace: '/api/v1/addFace',
  qrcode: '/api/v1/qrcode_recognition',
  clientRecord: '/client_write_record',
  doorbell: '/api/v1/doorbell_press',
  userUpdate: '/api/v1/user/inf_photo',
  uploadFace: '/api/v1/uploadFaceInfo',
  location: '/api/v1/location',
  passwordVerify: '/api/v1/verify_password',
  webQrcode: '/web_qrcode_url'
};
const TYPES = Object.keys(TYPE_META);

/** 固定启动时间，保证「本机信息」里的启动时刻不随刷新漂移 */
const STARTED_AT = Date.now() - 37 * 60 * 1000;

const PEOPLE = [['P1024', '张伟'], ['P2087', '王强'], ['P2090', '赵敏'], ['P3112', '李娜'],
  ['P3320', '陈晨'], ['P3550', '刘洋'], ['P3601', '周敏'], ['P3777', '孙浩']
];
const SNS = ['FACE001', 'GATE-A02', 'TEST001', 'HQ-DOOR-01'];

const pick = (a) => a[Math.floor(Math.random() * a.length)];
const ri = (n) => Math.floor(Math.random() * n);

function payloadFor(type) {
  const [pid, name] = pick(PEOPLE);
  switch (type) {
    case 'face':
      return { personId: pid, personName: name, similarity: +(0.88 + Math.random() * 0.11).toFixed(3), temperature: +(36.1 + Math.random() * 0.9).toFixed(1), mask: pick([0, 0, 1]), deviceName: pick(['东门-人脸终端', 'B栋-闸机', '访客机01']) };
    case 'stranger':
      return { similarity: +(0.35 + Math.random() * 0.2).toFixed(3), temperature: +(36 + Math.random() * 1.2).toFixed(1), deviceName: '东门-人脸终端', snapshot: 'stranger_' + ri(9000) + '.jpg' };
    case 'visit':
      return { personName: name, idCard: '3101**********' + (1000 + ri(8999)), visitPurpose: pick(['访客', '面试', '送货', '维修']), hostName: pick(PEOPLE)[1] };
    case 'recognition':
      return { personId: pid, compareResult: 1, similarity: +(0.9 + Math.random() * 0.09).toFixed(3), idCardNo: '3101**********' + (1000 + ri(8999)) };
    case 'verify':
      return { userId: 'U' + (2000 + ri(900)), verifyType: pick(['card', 'face', 'password']), result: 1, doorId: 'D0' + (1 + ri(4)) };
    case 'enroll':
      return { personId: pid, personName: name, enrollStatus: 1, faceCount: 1 + ri(3) };
    case 'addFace':
      return { personId: pid, personName: name, customNo: 'C' + (100 + ri(800)), faceCount: 1 };
    case 'qrcode':
      return { code: 'QR' + (100000 + ri(899999)), result: 1, doorId: 'D0' + (1 + ri(4)) };
    case 'clientRecord':
      return { recordId: 'CR' + (700 + ri(200)), eventTime: new Date().toISOString().slice(0, 19).replace('T', ' ') };
    case 'doorbell':
      return { doorId: 'D0' + (1 + ri(4)), pressTime: new Date().toISOString().slice(0, 19).replace('T', ' '), deviceName: '单元门口机' };
    case 'userUpdate':
      return { personId: pid, field: pick(['photo', 'name', 'idCard']), source: 'platform' };
    case 'uploadFace':
      return { personId: pid, photoUrl: '/face/' + pid + '.jpg', size: 20 + ri(80) + 'KB' };
    case 'location':
      return { lat: 31.2304, lng: 121.4737, accuracy: +(5 + Math.random() * 10).toFixed(1), addr: '上海市黄浦区' };
    case 'passwordVerify':
      return { userId: 'U' + (3000 + ri(500)), password: '******', result: pick([1, 1, 0]), doorId: 'D0' + (1 + ri(4)) };
    case 'webQrcode':
      return { url: 'http://192.168.1.23:8080/visit?t=' + randomUUID().slice(0, 8), expire: 300 };
    default:
      return { ok: true };
  }
}

function makeRecord(type, ts = Date.now()) {
  // 与真机固件一致：设备号在报文里带 sn，记录的设备号从报文派生
  const sn = pick(SNS);
  const payload = { sn, ...payloadFor(type) };
  return { sn, ts, payload: JSON.stringify(payload) };
}

/** type -> 记录数组（按时间升序，页面会 reverse 成最新在前） */
const records = new Map();
TYPES.forEach((t, ti) => {
  const n = t === 'face' ? 12 : t === 'stranger' ? 7 : t === 'verify' ? 6 : 2 + ri(4);
  const list = [];
  for (let i = n - 1; i >= 0; i--) {
    list.push(makeRecord(t, Date.now() - i * (47000 + (ti + 3) * 1300) - ri(20000)));
  }
  records.set(t, list);
});

const templates = new Map();
const devices = new Map([['TEST001', 'token-9f2c1a7e'], ['HQ-DOOR-01', 'token-d41d8cd9']]);
const listen = new Map([['t1', { dataCmd: 'uploadRecognitionRecord', reply: '{"Result":0,"Msg":"ok","Content":{}}' }]]);

function makeLogs() {
  const out = [];
  const now = Date.now();
  for (let i = 29; i >= 0; i--) {
    const ts = now - i * 15000 - ri(4000);
    const t = pick(TYPES);
    const ep = TYPE_META[t];
    if (i % 4 === 0) {
      out.push({ ts, dir: 'request', method: 'POST', path: ep, body: JSON.stringify(payloadFor(t)).slice(0, 220) });
    } else if (i % 4 === 1) {
      out.push({ ts, dir: 'response', method: '200', path: ep, body: '{"Result":0,"Msg":"ok","Content":{}}' });
    } else if (i % 4 === 2) {
      out.push({ ts, dir: 'record', method: 'POST', path: t, body: JSON.stringify(payloadFor(t)).slice(0, 220) });
    } else {
      const from = 'Message' + randomUUID().replace(/-/g, '').slice(0, 12);
      out.push({ ts, dir: 'bridge', method: 'WS', path: '/ws · reply', body: JSON.stringify({ phase: 'reply', sn: pick(SNS), from, detail: 'cmd=setDoorRet, consumed=true' }) });
    }
  }
  return out;
}
let logs = makeLogs();

// ---------------- WebSocket（只服务页面监听的 /events） ----------------
const clients = new Set();

function wsFrame(sock, opcode, payload) {
  const len = payload.length;
  let head;
  if (len < 126) {
    head = Buffer.from([0x80 | opcode, len]);
  } else if (len < 65536) {
    head = Buffer.alloc(4);
    head[0] = 0x80 | opcode;
    head[1] = 126;
    head.writeUInt16BE(len, 2);
  } else {
    head = Buffer.alloc(10);
    head[0] = 0x80 | opcode;
    head[1] = 127;
    head.writeBigUInt64BE(BigInt(len), 2);
  }
  try { sock.write(Buffer.concat([head, payload])); } catch { /* 客户端已断开 */ }
}

function broadcast(obj) {
  const data = Buffer.from(JSON.stringify(obj));
  for (const c of clients) wsFrame(c, 0x1, data);
}

// ---------------- HTTP ----------------
const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.svg': 'image/svg+xml', '.png': 'image/png' };

function send(res, code, body, type = 'application/json; charset=utf-8') {
  const data = Buffer.isBuffer(body) ? body : Buffer.from(String(body));
  res.writeHead(code, {
    'Content-Type': type,
    'Content-Length': data.length,
    'Cache-Control': 'no-store',
    'Access-Control-Allow-Origin': '*'
  });
  res.end(data);
}
const json = (res, code, obj) => send(res, code, JSON.stringify(obj));

async function readBody(req) {
  const chunks = [];
  for await (const c of req) chunks.push(c);
  const raw = Buffer.concat(chunks).toString('utf8');
  if (!raw) return {};
  try { return JSON.parse(raw); } catch { return {}; }
}

const server = createServer(async (req, res) => {
  const u = new URL(req.url, 'http://localhost');
  const p = decodeURIComponent(u.pathname);
  const method = req.method || 'GET';

  // 页面本体 / 预览台
  if (method === 'GET' && (p === '/' || p === '/shell.html')) {
    try { return send(res, 200, readFileSync(SHELL_FILE), MIME['.html']); }
    catch (e) { return send(res, 500, 'shell.html 缺失：' + e.message, 'text/plain; charset=utf-8'); }
  }
  if (method === 'GET' && (p === '/app' || p === '/app/' || p === '/app/index.html')) {
    try { return send(res, 200, readFileSync(APP_FILE), MIME['.html']); }
    catch (e) { return send(res, 500, 'index.html 读取失败：' + e.message, 'text/plain; charset=utf-8'); }
  }
  if (p === '/favicon.ico') return send(res, 204, '');

  if (method === 'GET' && p === '/api/crashlog') {
    return json(res, 200, { hasCrash: false, stack: '' });
  }

  if (method === 'GET' && p === '/api/records/counts') {
    const out = {};
    TYPES.forEach((t) => { out[t] = (records.get(t) || []).length; });
    return json(res, 200, out);
  }

  if (method === 'GET' && p === '/health') {
    const total = [...records.values()].reduce((n, l) => n + l.length, 0);
    return json(res, 200, {
      version: mockVersion(),
      ip: '192.168.1.23',
      port: 8080,
      portFallback: false,
      online: 2,
      records: total,
      subscribers: clients.size,
      pending: 0,
      error: '',
      since: STARTED_AT,
      devices: 'FACE001, HQ-DOOR-01'
    });
  }

  let m;
  // 单条删除要排在整类删除之前
  if ((m = p.match(/^\/api\/records\/([^/]+)\/single$/)) && method === 'DELETE') {
    const type = m[1];
    const body = await readBody(req);
    const list = records.get(type) || [];
    const idx = list.findIndex((r) => Number(r.ts) === Number(body.ts));
    if (idx > -1) list.splice(idx, 1);
    return json(res, 200, { code: idx > -1 ? 0 : 1 });
  }
  if ((m = p.match(/^\/api\/records\/([^/]+)$/)) && TYPES.includes(m[1])) {
    const type = m[1];
    if (method === 'GET') {
      return json(res, 200, { records: (records.get(type) || []).map((r) => JSON.stringify(r)) });
    }
    if (method === 'DELETE') {
      records.set(type, []);
      return json(res, 200, { code: 0 });
    }
  }

  if (p === '/api/templates') {
    if (method === 'GET') {
      const obj = {};
      for (const [k, v] of templates) obj[k] = v;
      return json(res, 200, obj);
    }
    if (method === 'POST') {
      const body = await readBody(req);
      const ep = String(body.endpoint || '');
      if (body.body == null || String(body.body).trim() === '') templates.delete(ep);
      else templates.set(ep, String(body.body));
      broadcast({ type: 'templateUpdated', endpoint: ep, body: String(body.body || '') });
      return json(res, 200, { code: 0 });
    }
  }

  if (p === '/api/devices') {
    if (method === 'GET') return json(res, 200, Object.fromEntries(devices));
    if (method === 'POST') {
      const body = await readBody(req);
      devices.set(String(body.sn || ''), String(body.token || ''));
      return json(res, 200, { code: 0 });
    }
  }
  if ((m = p.match(/^\/api\/devices\/(.+)$/)) && method === 'DELETE') {
    devices.delete(decodeURIComponent(m[1]));
    return json(res, 200, { code: 0 });
  }

  if (p === '/api/listen' && method === 'GET') {
    return json(res, 200, Object.fromEntries(listen));
  }
  if ((m = p.match(/^\/api\/listen\/(.+)$/))) {
    const id = decodeURIComponent(m[1]);
    if (method === 'POST') {
      const body = await readBody(req);
      listen.set(id, { dataCmd: String(body.dataCmd || ''), reply: String(body.reply || '') });
      return json(res, 200, { code: 0 });
    }
    if (method === 'DELETE') {
      listen.delete(id);
      return json(res, 200, { code: 0 });
    }
  }

  if (p === '/api/logs' && method === 'GET') {
    return json(res, 200, { logs: logs.slice(-200).map((l) => JSON.stringify(l)) });
  }

  if ((m = p.match(/^\/api\/send\/(.+)$/)) && method === 'POST') {
    const sn = decodeURIComponent(m[1]);
    const body = await readBody(req);
    const cmd = typeof body.cmd === 'string' ? body.cmd : 'setDoor';
    // 让页面看到「耗时 xx ms」，稍微延迟一点点
    await new Promise((r) => setTimeout(r, 180));
    if (sn === 'OFFLINE') return json(res, 200, { code: -2, msg: 'device not connected' });
    return json(res, 200, { code: 0, data: { cmd: cmd + 'Ret', result: 0, msg: 'ok', to: 'Message' + randomUUID().replace(/-/g, '').slice(0, 12) } });
  }

  return json(res, 404, { error: 'not found', path: p });
});

server.on('upgrade', (req, socket) => {
  const p = (req.url || '').split('?')[0];
  if (p !== '/events') { socket.destroy(); return; }
  const key = req.headers['sec-websocket-key'];
  if (!key) { socket.destroy(); return; }
  const accept = createHash('sha1').update(key + WS_GUID).digest('base64');
  socket.write(
    'HTTP/1.1 101 Switching Protocols\r\n' +
    'Upgrade: websocket\r\n' +
    'Connection: Upgrade\r\n' +
    'Sec-WebSocket-Accept: ' + accept + '\r\n\r\n'
  );
  clients.add(socket);
  wsFrame(socket, 0x1, Buffer.from(JSON.stringify({ type: 'hello', ip: '192.168.1.23', port: 8080, portFallback: false })));
  socket.on('data', () => { /* 页面不发帧，忽略 */ });
  socket.on('close', () => clients.delete(socket));
  socket.on('error', () => clients.delete(socket));
});

// 持续制造「正在上报」的效果：手机页面上看就是记录和日志在涨
let tick = 0;
setInterval(() => {
  if (!clients.size) return;
  const type = tick % 3 === 2 ? 'stranger' : 'face';
  const rec = makeRecord(type);
  const list = records.get(type);
  list.push(rec);
  if (list.length > 200) list.shift();
  broadcast({ type: 'record', recordType: type, sn: rec.sn, ts: rec.ts, payload: rec.payload });
  broadcast({ type: 'log', ts: rec.ts, dir: 'record', method: 'POST', path: TYPE_META[type], body: rec.payload });
  tick++;
}, 9000);

setInterval(() => {
  if (!clients.size) return;
  const type = pick(TYPES);
  const ep = TYPE_META[type];
  const ts = Date.now();
  const reqBody = JSON.stringify(payloadFor(type)).slice(0, 220);
  broadcast({ type: 'log', ts, dir: 'request', method: 'POST', path: ep, body: reqBody });
  setTimeout(() => broadcast({ type: 'log', ts: ts + 7, dir: 'response', method: '200', path: ep, body: '{"Result":0,"Msg":"ok","Content":{}}' }), 260);
}, 5000);

server.listen(PORT, () => {
  console.log('');
  console.log('  Droid-Post 手机预览台');
  console.log('  ───────────────────────────────────────');
  console.log('  预览台   http://localhost:' + PORT + '/');
  console.log('  真实页面 http://localhost:' + PORT + '/app/');
  console.log('  源文件   app/src/main/assets/web/index.html（不会被修改）');
  console.log('  mock 数据在内存中，重启即重置。Ctrl+C 退出。');
  console.log('');
});
