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
// 模拟已有的 1.6 认证版本表，确保服务启动时能原地升级，重启后不会重复迁移。
db.exec(`CREATE TABLE auth_versions (
  user_id INTEGER PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE, version INTEGER NOT NULL
)`);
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
const adminRequest = (token, path, payload, expected = 200) => request('admin/' + path, payload, token, expected, {
  method: payload === undefined ? 'GET' : path.startsWith('users/') ? 'PATCH' : 'POST',
});

async function createAdmin() {
  const email = `test-admin-${client}@example.test`;
  const { userId } = await register(email);
  db.prepare('UPDATE users SET is_admin=1 WHERE id=?').run(userId);
  return login(email);
}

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
  const role = db.prepare('PRAGMA table_info(users)').all().find(column => column.name === 'is_admin');
  assert.equal(role.type, 'INTEGER');
  assert.equal(role.notnull, 1);
  assert.equal(role.dflt_value, '0');
  assert.equal((await request('auth/me', undefined, first)).data.isAdmin, false);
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
  const { token } = await createAdmin();
  await adminRequest(token, 'registration', { open: false });
  try {
    assert.equal((await request('auth/status')).data.registrationOpen, false);
    await request('auth/register', { email: 'closed@example.test', password }, null, 403);
    await request('auth/login', { email, password: boundary });
  } finally {
    await adminRequest(token, 'registration', { open: true });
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

const rename = (token, newEmail, expected = 200) =>
  request('auth/email', { currentPassword: password, newEmail }, token, expected);

test('本人改邮箱保留原账本，撤销本人会话和二维码，不允许改他人或使用重复邮箱', async () => {
  const email = 'before@example.test';
  const owner = await register(email);
  const second = await login(email);
  const other = await register('untouched@example.test');
  const pending = await scan(owner.token);
  const before = (await access(owner.token)).data;
  await request('auth/me', undefined, null, 401);
  assert.deepEqual((await request('auth/me', undefined, owner.token)).data, { userId: owner.userId, email, isAdmin: false });
  await rename(null, 'next@example.test', 401);
  await rename(owner.token, 'bad', 400);
  await rename(owner.token, email.toUpperCase(), 400);
  await rename(owner.token, 'Untouched@example.test', 409);
  await request('auth/email', { currentPassword: 'wrong', newEmail: 'next@example.test' }, owner.token, 400);
  const result = await request('auth/email', {
    userId: other.userId, currentPassword: password, newEmail: ' Next@Example.test ',
  }, owner.token);
  assert.deepEqual(result.data, { reloginRequired: true });
  for (const token of [owner.token, second.token, legacy(owner.userId)]) await access(token, 401);
  await request('auth/qr/poll', pending, null, 410);
  await request('auth/login', { email, password }, null, 401);
  const current = await login('next@example.test');
  assert.equal(current.userId, owner.userId);
  assert.deepEqual((await access(current.token)).data, before);
  assert.equal((await request('auth/me', undefined, other.token)).data.email, 'untouched@example.test');
});

const forgedRole = { isAdmin: true, is_admin: 1, role: 'admin' };

async function assertOrdinaryUser({ userId, token }, email) {
  assert.equal(db.prepare('SELECT is_admin FROM users WHERE id=?').get(userId).is_admin, 0);
  assert.deepEqual((await request('auth/me', undefined, token)).data, { userId, email, isAdmin: false });
  await adminRequest(token, 'users', undefined, 403);
  await access(token);
}

test('关闭公开注册时仅管理员可创建独立账本，伪造角色无效，列表和回执不泄露密码或令牌', async () => {
  const { token } = await createAdmin();
  const user = await register('personal-login@example.test');
  const fields = { email: ' Created@Example.test ', password };
  await adminRequest(token, 'registration', { open: false });
  try {
    await adminRequest(user.token, 'registration', { open: true }, 403);
    await adminRequest(user.token, 'users', fields, 403);
    await request('auth/register', fields, null, 403);
    await adminRequest(token, 'users', { ...fields, email: 'invalid' }, 400);
    await adminRequest(token, 'users', { ...fields, password: 'short' }, 400);
    const { data: created } = await adminRequest(token, 'users', { ...fields, ...forgedRole });
    assert.deepEqual(Object.keys(created).sort(), ['created_at', 'email', 'id', 'version']);
    assert.equal(created.email, 'created@example.test');
    assert.notEqual(created.id, user.userId);
    assert.equal(created.version, 0);
    await adminRequest(token, 'users', { ...fields, email: created.email.toUpperCase() }, 409);
    const { data: page } = await adminRequest(token, 'users?q=CREATED%40');
    assert.deepEqual(page, { list: [created], total: 1, hasMore: false });
    assert.equal((await adminRequest(token, 'users?q=created%40&offset=1')).data.list.length, 0);
    await adminRequest(token, 'users?offset=-1', undefined, 400);
    assert.equal((await request('auth/status')).data.registrationOpen, false);
    await request('auth/register', { ...fields, email: 'still-closed@example.test' }, null, 403);
    const fresh = await login(created.email);
    await assertOrdinaryUser(fresh, created.email);
    const data = (await request('sync', {}, fresh.token)).data;
    assert.ok(data.accounts.length && data.categories.length && data.itemCategories.length);
    assert.equal(data.transactions.length, 0);
    const original = (await access(user.token)).data;
    assert.ok(!data.accounts.some(row => original.some(item => item.id === row.id)));
  } finally {
    await adminRequest(token, 'registration', { open: true });
  }
});

test('管理员可单独修改邮箱、重置密码或同时修改，拒绝重名和过期编辑', async () => {
  const { token } = await createAdmin();
  const owner = await register('manager-edit@example.test');
  const other = await register('manager-taken@example.test');
  const path = 'users/' + owner.userId;
  const email = 'managed-new@example.test';
  const qr = await scan(owner.token);
  await adminRequest(token, path, { email }, 400);
  await adminRequest(token, path, { expectedVersion: 0, email: 'Manager-taken@example.test', password: newPassword }, 409);
  await adminRequest(token, path, { expectedVersion: 0, email: 'bad' }, 400);
  await adminRequest(token, path, { expectedVersion: 0, password: 'short' }, 400);
  await adminRequest(token, path, { expectedVersion: 0, password: '' }, 400);
  await access(owner.token);
  const changed = (await adminRequest(token, path, { expectedVersion: 0, email, password: '' })).data;
  assert.equal(changed.version, 1);
  assert.equal(changed.email, email);
  await access(owner.token, 401);
  await request('auth/qr/poll', qr, null, 410);
  const renamed = await login(email);
  assert.equal(renamed.userId, owner.userId);
  await adminRequest(token, path, { expectedVersion: 0, password: newPassword }, 409);
  await access(renamed.token);
  await adminRequest(token, path, { expectedVersion: 1, password: newPassword });
  await access(renamed.token, 401);
  await request('auth/login', { email, password }, null, 401);
  const session = (await request('auth/login', { email, password: newPassword })).data;
  const last = (await adminRequest(token, path, { expectedVersion: 2, email: 'final@example.test', password })).data;
  assert.equal(last.version, 3);
  await access(session.token, 401);
  assert.equal((await login(last.email)).userId, owner.userId);
  await access(other.token);
});

test('仅改邮箱不会锁死历史超长密码，真正改密后使用新版规则', async () => {
  const original = '密'.repeat(25);
  const email = 'legacy-change@example.test';
  db.prepare('INSERT INTO users (email, password, created_at) VALUES (?, ?, ?)')
    .run(email, bcrypt.hashSync(original, 10), new Date().toISOString());
  const session = (await request('auth/login', { email, password: original })).data;
  const next = 'after-legacy@example.test';
  await request('auth/email', { currentPassword: original, newEmail: next }, session.token);
  await access(session.token, 401);
  const fresh = (await request('auth/login', { email: next, password: original })).data;
  await change(fresh.token, original, '密'.repeat(24), 400);
  await change(fresh.token, original, newPassword);
  await request('auth/login', { email: next, password: original }, null, 401);
  await request('auth/login', { email: next, password: newPassword });
});

test('改邮箱期间已开始校验的旧邮箱登录不能获得新会话', async context => {
  const email = 'login-race@example.test';
  const owner = await register(email);
  const started = Promise.withResolvers();
  const resume = Promise.withResolvers();
  const compare = bcrypt.compare;
  context.mock.method(bcrypt, 'compare', async (...args) => {
    const match = await compare(...args);
    started.resolve();
    await resume.promise;
    return match;
  }, { times: 1 });
  const pending = request('auth/login', { email, password }, null, 401);
  await started.promise;
  try {
    await rename(owner.token, 'login-after@example.test');
  } finally {
    resume.resolve();
    await pending;
  }
  assert.equal((await login('login-after@example.test')).userId, owner.userId);
});

test('管理员创建及修改失败会回滚，不影响原用户和扫码会话', async () => {
  const { token } = await createAdmin();
  const email = 'admin-rollback@example.test';
  const owner = await register(email);
  const pending = await scan(owner.token);
  const next = 'rolled-back@example.test';
  db.exec(`CREATE TEMP TRIGGER stop_defaults BEFORE INSERT ON accounts
    BEGIN SELECT RAISE(ABORT, 'private error'); END;
    CREATE TEMP TRIGGER stop_revoke BEFORE DELETE ON qr_sessions
    BEGIN SELECT RAISE(ABORT, 'private error'); END;`);
  try {
    const res = await adminRequest(token, 'users', { email: next, password }, 500);
    assert.doesNotMatch(res.msg, /private error|SQLITE/);
    await adminRequest(token, 'users/' + owner.userId, { email: next, password: newPassword, expectedVersion: 0 }, 500);
  } finally {
    db.exec('DROP TRIGGER stop_defaults; DROP TRIGGER stop_revoke');
  }
  assert.equal((await adminRequest(token, 'users?q=rolled-back')).data.total, 0);
  await login(email);
  await access(owner.token);
  assert.equal((await request('auth/qr/poll', pending)).data.userId, owner.userId);
});

test('并发修改时只允许一个用户使用目标邮箱，不能覆盖其他人的编辑', async () => {
  const { token } = await createAdmin();
  const owners = await Promise.all(['one', 'two'].map(suffix => register(`race-${suffix}@example.test`)));
  const email = 'reserved@example.test';
  const attempts = await Promise.all(owners.map(async owner => (await server).inject({
    method: 'POST', url: '/api/auth/email', headers: { authorization: `Bearer ${owner.token}` },
    payload: { currentPassword: password, newEmail: email },
  })));
  assert.deepEqual(attempts.map(r => r.statusCode).sort(), [200, 409]);
  const index = attempts.findIndex(r => r.statusCode === 200);
  assert.equal((await login(email)).userId, owners[index].userId);
  await access(owners[index].token, 401);
  await access(owners[1 - index].token);
  await adminRequest(token, 'users/' + owners[index].userId, { expectedVersion: 0, password: newPassword }, 409);
});

test('管理员接口拒绝未登录和仅旧密钥请求，注册伪造角色仍是普通用户且可使用个人接口', async () => {
  const email = 'ordinary@example.test';
  const user = (await request('auth/register', { email, password, ...forgedRole })).data;
  const target = await register('protected@example.test');
  const headers = { 'x-admin-key': process.env.ADMIN_KEY };
  for (const [method, path, payload] of [
    ['GET', 'users'],
    ['POST', 'users', { email: 'forbidden@example.test', password }],
    ['PATCH', `users/${target.userId}`, { expectedVersion: 0, password: newPassword }],
    ['POST', 'registration', { open: true }],
  ]) {
    await adminRequest(null, path, payload, 401);
    await request('admin/' + path, payload, null, 401, { method, headers });
    await adminRequest(user.token, path, payload, 403);
  }
  await request('admin/users', undefined, null, 403, {
    headers: { ...headers, authorization: `Bearer ${user.token}` },
  });
  await assertOrdinaryUser(user, email);
  await access(target.token);
  assert.equal(db.prepare('SELECT id FROM users WHERE email=?').get('forbidden@example.test'), undefined);
});

test('管理员禁止后台编辑本人，个人接口改邮箱和密码后重新登录仍是管理员', async () => {
  const { userId, token } = await createAdmin();
  const path = `users/${userId}`;
  const email = 'admin-renamed@example.test';
  for (const fields of [{ email }, { password: newPassword }, { email, password: newPassword }]) {
    await adminRequest(token, path, { expectedVersion: 0, ...fields }, 403);
  }
  await adminRequest(token, path, { expectedVersion: 1, email }, 403);
  await rename(token, email);
  await adminRequest(token, 'users', undefined, 401);
  const renamed = await login(email);
  assert.deepEqual((await request('auth/me', undefined, renamed.token)).data, { userId, email, isAdmin: true });
  await adminRequest(renamed.token, 'users');
  await change(renamed.token, password, newPassword);
  await adminRequest(renamed.token, 'users', undefined, 401);
  const fresh = (await request('auth/login', { email, password: newPassword })).data;
  assert.deepEqual((await request('auth/me', undefined, fresh.token)).data, { userId, email, isAdmin: true });
  await adminRequest(fresh.token, 'users');
});

for (const action of ['创建', '修改']) {
  for (const revoked of ['撤权', '登出']) {
    test(`管理员异步${action}用户期间${revoked}，拒绝写入并立即限制原令牌`, async context => {
      const { userId, token } = await createAdmin();
      const original = `original-${client}@example.test`;
      const target = action === '修改' ? await register(original) : null;
      const email = `pending-${client}@example.test`;
      const fields = { email, password: newPassword };
      const expected = revoked === '撤权' ? 403 : 401;
      await adminRequest(token, 'users');
      // 在异步哈希返回路由之前撤销权限，确保请求已通过第一次鉴权。
      const hash = bcrypt.hash;
      const hashing = context.mock.method(bcrypt, 'hash', async (...args) => {
        const result = await hash(...args);
        if (revoked === '撤权') db.prepare('UPDATE users SET is_admin=0 WHERE id=?').run(userId);
        else await request('auth/logout', {}, token);
        return result;
      }, { times: 1 });
      if (target) await adminRequest(token, `users/${target.userId}`, { expectedVersion: 0, ...fields }, expected);
      else await adminRequest(token, 'users', fields, expected);
      assert.equal(hashing.mock.callCount(), 1);
      assert.equal(db.prepare('SELECT id FROM users WHERE email=?').get(email), undefined);
      if (target) {
        assert.equal((await login(original)).userId, target.userId);
        await access(target.token);
      }
      await adminRequest(token, 'users', undefined, expected);
      if (revoked === '撤权') {
        assert.equal((await request('auth/me', undefined, token)).data.isAdmin, false);
        await access(token);
      } else {
        await access(token, 401);
      }
    });
  }
}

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
