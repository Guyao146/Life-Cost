const { test, after, beforeEach } = require('node:test');
const assert = require('node:assert/strict');
const { mkdtempDisposableSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { randomBytes } = require('node:crypto');
const bcrypt = require('bcryptjs');
const jwt = require('jsonwebtoken');

const temp = mkdtempDisposableSync(join(tmpdir(), 'lifecost-auth-'));
process.env.LIFECOST_DATA_DIR = temp.path;
process.env.LIFECOST_WEB_DIR = join(temp.path, 'no-web');
process.env.REGISTRATION_ENABLED = 'true';
process.env.JWT_SECRET = randomBytes(32).toString('hex');
process.env.ADMIN_KEY = randomBytes(32).toString('hex');
const { db } = require('../db');
const oldId = db.prepare('INSERT INTO users (email, password, created_at) VALUES (?, ?, ?)')
  .run('Old@Example.test', bcrypt.hashSync('old123', 10), new Date().toISOString()).lastInsertRowid;
let server = require('../server')();
let client = 0;
beforeEach(() => { client++; });
after(async () => {
  await (await server).close();
  db.close();
  temp.remove();
});

const password = 'LifeCost 测试';
const newPassword = '新密码 12345';
const legacy = (uid, expiresIn = '7d') => jwt.sign({ uid }, process.env.JWT_SECRET, { expiresIn });

async function request(path, payload, token, expected = 200, options = {}) {
  const response = await (await server).inject({
    url: '/api/' + path, method: payload === undefined ? 'GET' : 'POST', payload,
    remoteAddress: `192.0.2.${client}`, headers: token ? { authorization: `Bearer ${token}` } : {},
    ...options,
  });
  const body = response.json();
  assert.equal(response.statusCode, expected, `${path}: ${body.msg}`);
  assert.equal(body.code, expected === 200 ? 0 : expected);
  assert.equal(response.headers['cache-control'], 'no-store');
  if (expected === 429) assert.ok(Number(response.headers['retry-after']) > 0);
  if (expected !== 200) assert.equal(body.data, undefined);
  return body;
}

const access = (token, expected) => request('accounts', undefined, token, expected);
const register = async email => (await request('auth/register', { email, password })).data;
const login = async email => (await request('auth/login', { email, password })).data;
const change = (token, current, next, expected) =>
  request('auth/password', { currentPassword: current, newPassword: next }, token, expected);

async function scan(token, approve = true) {
  const { id, claimKey } = (await request('auth/qr/create', {})).data;
  await request('auth/qr/inspect', { id }, token);
  if (approve) await request('auth/qr/decide', { id, approve }, token);
  return { id, claimKey };
}

test('同一秒注册、密码登录和扫码各自签发，登出只撤销一个会话且重建服务后仍有效', async context => {
  const now = Date.now();
  context.mock.method(Date, 'now', () => now);
  const email = 'sessions@example.test';
  const first = await register(email);
  const second = await login(email);
  const third = await login(email);
  const qr = (await request('auth/qr/poll', await scan(first.token))).data;
  assert.equal(qr.status, 'approved');
  assert.deepEqual(Object.keys(first).sort(), ['token', 'userId']);
  assert.deepEqual(Object.keys(second).sort(), ['token', 'userId']);
  const sessions = [first, second, third, qr];
  assert.equal(new Set(sessions.map(session => session.token)).size, sessions.length);
  for (const session of sessions) {
    assert.equal(session.userId, first.userId);
    const decoded = jwt.verify(session.token, process.env.JWT_SECRET);
    assert.equal(decoded.iat, Math.floor(now / 1000));
    assert.equal(decoded.exp - decoded.iat, 7 * 86400);
    await access(session.token);
  }
  assert.equal((await request('auth/logout', {}, second.token)).data, null);
  await access(second.token, 401);
  await request('auth/logout', {}, second.token, 401);
  await access(qr.token);
  await request('auth/logout', {}, qr.token);
  await (await server).close();
  delete require.cache[require.resolve('../server')];
  server = require('../server')();
  await access(qr.token, 401);
  await access(second.token, 401);
  await access(first.token);
  await access(third.token);
  await access((await login(email)).token);
});

test('旧密码、旧令牌仍可用，拒绝已撤销、过期、缺失有效期或用户无效的令牌', async () => {
  const first = legacy(oldId);
  const other = legacy(oldId, '1h');
  const current = (await request('auth/login', { email: 'old@example.test', password: 'old123' })).data;
  assert.equal(current.userId, oldId);
  await access(first);
  await request('auth/logout', {}, first);
  await access(first, 401);
  await access(other);
  await access(current.token);
  for (const invalid of [
    null, 'invalid', legacy(oldId, -1), legacy(-1), legacy(999999), legacy(String(oldId)),
    jwt.sign({ uid: oldId }, process.env.JWT_SECRET),
    jwt.sign({ uid: oldId }, process.env.JWT_SECRET, { algorithm: 'HS384', expiresIn: '1h' }),
    jwt.sign({ uid: oldId }, 'wrong-key', { expiresIn: '1h' }),
  ]) await access(invalid, 401);
  await change(other, 'old123', newPassword);
  await access(other, 401);
  await access(current.token, 401);
});

test('改密撤销本人全部会话、已扫描和已批准的二维码，保留他人的会话和授权', async context => {
  const now = Date.now();
  context.mock.method(Date, 'now', () => now);
  const email = 'reset@example.test';
  const owner = await register(email);
  const other = await register('other@example.test');
  const session = await login(email);
  const old = legacy(owner.userId);
  const qr = (await request('auth/qr/poll', await scan(owner.token))).data;
  const approved = await scan(qr.token);
  const scanned = await scan(old, false);
  const unaffected = await scan(other.token);
  await change(null, password, newPassword, 401);
  await change(owner.token, 'incorrect', newPassword, 400);
  await change(owner.token, password, password, 400);
  await change(owner.token, password, '短密码', 400);
  await change(owner.token, password, '密'.repeat(25), 400);
  await access(old);
  const claimed = (await request('auth/qr/poll', approved)).data;
  assert.equal(claimed.status, 'approved');
  const pending = await scan(session.token);
  const result = await change(qr.token, password, newPassword);
  assert.match(result.msg, /重新登录/);
  assert.deepEqual(result.data, { reloginRequired: true });
  assert.equal(result.token, undefined);
  for (const token of [owner.token, session.token, old, qr.token, claimed.token]) await access(token, 401);
  await request('auth/qr/poll', pending, null, 410);
  await request('auth/qr/poll', scanned, null, 410);
  await request('auth/login', { email, password }, null, 401);
  const fresh = (await request('auth/login', { email, password: newPassword })).data;
  await access(fresh.token);
  await request('auth/qr/decide', { id: scanned.id, approve: true }, fresh.token, 410);
  await access(other.token);
  assert.equal((await request('auth/qr/poll', unaffected)).data.userId, other.userId);
});

test('校验注册邮箱、字符数及 bcrypt 字节边界，重复注册和关闭开关均不创建用户', async () => {
  const email = ' Name+cost@Example.Test ';
  for (const address of ['bad', 'bad@test', 'a..b@ex.test', 'a@-ex.test', 'a b@example.test', 'a'.repeat(65) + '@ex.test']) {
    await request('auth/register', { email: address, password }, null, 400);
  }
  for (const invalid of [null, '😀'.repeat(7), '        ', 'abc\0defgh', '密'.repeat(25)]) {
    await request('auth/register', { email, password: invalid }, null, 400);
  }
  const boundary = '密'.repeat(24);
  const owner = (await request('auth/register', { email, password: boundary })).data;
  assert.equal(db.prepare('SELECT email FROM users WHERE id = ?').get(owner.userId).email, 'name+cost@example.test');
  await request('auth/register', { email: email.toLowerCase(), password }, null, 400);
  await request('auth/register', { email: 'OLD@example.test', password }, null, 400);
  await request('auth/login', { email, password: boundary + 'x' }, null, 401);
  await change(owner.token, boundary + 'x', newPassword, 400);
  await request('auth/login', { email, password: boundary });
  const admin = { headers: { 'x-admin-key': process.env.ADMIN_KEY } };
  await request('admin/registration', { open: false }, null, 200, admin);
  try {
    assert.equal((await request('auth/status')).data.registrationOpen, false);
    await request('auth/register', { email: 'closed@example.test', password }, null, 403);
    await request('auth/login', { email, password: boundary });
  } finally {
    await request('admin/registration', { open: true }, null, 200, admin);
  }
});

test('旧版超长密码可用于登录和改密，但不能把同一个 bcrypt 密码当成新密码', async () => {
  const email = 'old-long@example.test';
  const prefix = '密'.repeat(24);
  const original = prefix + '超出旧版截断边界';
  db.prepare('INSERT INTO users (email, password, created_at) VALUES (?, ?, ?)')
    .run(email, bcrypt.hashSync(original, 10), new Date().toISOString());
  const { token } = (await request('auth/login', { email, password: original })).data;
  await change(token, original, prefix, 400);
  await change(token, original, newPassword);
  await request('auth/login', { email, password: original }, null, 401);
  await request('auth/login', { email, password: newPassword });
});

test('密码登录按邮箱限流、改密按用户限流，过期后恢复，成功后清除失败次数', async context => {
  let now = Date.now();
  context.mock.method(Date, 'now', () => now);
  const email = 'attempts@example.test';
  const owner = await register(email);
  const other = await login(email);
  const bad = { email: ` ${email.toUpperCase()} `, password: 'incorrect' };
  const unknown = await request('auth/login', { ...bad, email: 'missing@example.test' }, null, 401);
  for (let count = 0; count < 5; count++) {
    const result = await request('auth/login', bad, null, 401, { remoteAddress: `198.51.100.${count + 1}` });
    assert.deepEqual(result, unknown);
    await change(owner.token, bad.password, newPassword, 400);
  }
  await request('auth/login', { email, password }, null, 429);
  await change(other.token, password, newPassword, 429);
  await access(owner.token);
  now += 10 * 60_000;
  for (let count = 0; count < 4; count++) await request('auth/login', bad, null, 401);
  await login(email);
  await request('auth/login', bad, null, 401);
  await login(email);
  for (let count = 0; count < 5; count++) await request('auth/login', bad, null, 401);
  await request('auth/login', { email, password }, null, 429);
  await change(other.token, password, newPassword);
  await request('auth/login', { email, password: newPassword });
});

test('非本机连接忽略转发头，同机代理按最靠近代理的客户端地址分别限流', async () => {
  for (let count = 0; count < 30; count++) {
    const headers = { 'x-forwarded-for': `192.0.2.${count + 1}` };
    await request('auth/login', { email: `${count}@example.test` }, null, 401, { headers });
  }
  await request('auth/login', { email: 'another@example.test' }, null, 429);
  const proxy = (ip, prefix) => ({
    remoteAddress: '::ffff:127.0.0.1', headers: { 'x-forwarded-for': `${prefix}, ${ip}` },
  });
  for (let count = 0; count < 15; count++) {
    await request('auth/register', {}, null, 400, proxy('203.0.113.1', `192.0.2.${count + 1}`));
  }
  await request('auth/register', {}, null, 429, proxy('203.0.113.1', '192.0.2.99'));
  await request('auth/register', {}, null, 400, proxy('203.0.113.2', '192.0.2.99'));
});

test('默认账户写入失败回滚注册，改密清理失败回滚密码及版本，不泄露内部错误', async () => {
  const email = 'rollback@example.test';
  db.exec(`CREATE TEMP TRIGGER fail_defaults BEFORE INSERT ON accounts
    BEGIN SELECT RAISE(ABORT, 'internal detail'); END`);
  try {
    const failed = await request('auth/register', { email, password }, null, 500);
    assert.doesNotMatch(failed.msg, /internal detail|SQLITE/);
    assert.equal(db.prepare('SELECT id FROM users WHERE email = ?').get(email), undefined);
  } finally {
    db.exec('DROP TRIGGER fail_defaults');
  }
  const owner = await register(email);
  const pending = await scan(owner.token);
  db.exec(`CREATE TEMP TRIGGER fail_cleanup BEFORE DELETE ON qr_sessions
    BEGIN SELECT RAISE(ABORT, 'internal detail'); END`);
  try {
    await change(owner.token, password, newPassword, 500);
  } finally {
    db.exec('DROP TRIGGER fail_cleanup');
  }
  await access(owner.token);
  await login(email);
  await request('auth/login', { email, password: newPassword }, null, 401);
  await access((await request('auth/qr/poll', pending)).data.token);
});

test('请求格式错误、撤销写入失败和扫码签发失败提供安全响应，失败后允许重试', async context => {
  await request('auth/login', '{"email":', null, 400, { headers: { 'content-type': 'application/json' } });
  const owner = await register('retry@example.test');
  db.exec(`CREATE TEMP TRIGGER fail_logout BEFORE INSERT ON auth_revocations
    BEGIN SELECT RAISE(ABORT, 'internal detail'); END`);
  try {
    await request('auth/logout', {}, owner.token, 500);
  } finally {
    db.exec('DROP TRIGGER fail_logout');
  }
  const pending = await scan(owner.token);
  context.mock.method(jwt, 'sign', () => { throw new Error('internal detail'); }, { times: 1 });
  const failure = await request('auth/qr/poll', pending, null, 500);
  assert.doesNotMatch(failure.msg, /internal detail/);
  const claimed = (await request('auth/qr/poll', pending)).data;
  await request('auth/logout', {}, owner.token);
  await access(owner.token, 401);
  await access(claimed.token);
});

test('旧密码校验期间完成改密，尚未签发的密码登录不能跨过改密继续生效', async context => {
  const email = 'inflight@example.test';
  const owner = await register(email);
  const started = Promise.withResolvers();
  const resume = Promise.withResolvers();
  const compare = bcrypt.compare;
  context.mock.method(bcrypt, 'compare', async (...args) => {
    const result = await compare(...args);
    started.resolve();
    await resume.promise;
    return result;
  }, { times: 1 });
  const pending = request('auth/login', { email, password }, null, 401);
  await started.promise;
  try {
    await change(owner.token, password, newPassword);
  } finally {
    resume.resolve();
  }
  await pending;
  await request('auth/login', { email, password: newPassword });
});

test('并发改密只允许一次提交，成功后旧凭据不可重用', async () => {
  const email = 'concurrency@example.test';
  const owner = await register(email);
  const attempts = [newPassword, '另一个新密码123'];
  const responses = await Promise.all(attempts.map(async next => (await server).inject({
    method: 'POST', url: '/api/auth/password',
    headers: { authorization: `Bearer ${owner.token}` },
    payload: { currentPassword: password, newPassword: next },
  })));
  assert.deepEqual(responses.map(response => response.statusCode).sort(), [200, 401]);
  const winner = attempts[responses.findIndex(response => response.statusCode === 200)];
  await access(owner.token, 401);
  await request('auth/login', { email, password: winner });
});
