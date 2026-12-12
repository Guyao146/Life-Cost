const { createHash, randomUUID } = require('node:crypto');
const { isIP } = require('node:net');
const bcrypt = require('bcryptjs');
const jwt = require('jsonwebtoken');
const { db, nowISO, ensureUserDefaults } = require('./db');

const digest = value => createHash('sha256').update(value).digest('hex');
const loginKey = address => `login:${digest(address.toLowerCase())}`;
const fail = (reply, code, msg) => reply.code(code).send({ code, msg });
const expired = reply => fail(reply, 401, '登录已过期，请重新登录');
const minute = 60_000;

function handleError(error, req, reply) {
  if (error.statusCode === 413) return fail(reply, 413, '请求体过大');
  if (error.statusCode === 415) return fail(reply, 415, '不支持的请求格式');
  if (error.statusCode === 400) return fail(reply, 400, '请求格式错误');
  req.log.error({ code: error.code }, '认证请求处理失败');
  return fail(reply, 500, '认证服务暂时不可用，请稍后重试');
}

function transaction(action) {
  db.exec('BEGIN IMMEDIATE');
  try {
    const result = action();
    db.exec('COMMIT');
    return result;
  } catch (error) {
    if (db.isTransaction) db.exec('ROLLBACK');
    throw error;
  }
}

function clientIp(req) {
  const peer = req.ip;
  if (peer !== '127.0.0.1' && peer !== '::1' && peer !== '::ffff:127.0.0.1') return peer;
  const forwarded = req.headers['x-forwarded-for'] || req.headers['x-real-ip'] || '';
  const address = forwarded.split(',').at(-1).trim();
  return isIP(address) ? address : peer;
}

function createLimiter() {
  const counters = new Map();
  let nextCleanup = 0;
  function take(reply, key, limit, duration, message) {
    const now = Date.now();
    if (now >= nextCleanup) {
      for (const [name, counter] of counters) {
        if (counter.until <= now) counters.delete(name);
      }
      nextCleanup = now + minute;
    }
    let counter = counters.get(key);
    if (!counter || counter.until <= now) {
      if (counters.size >= 20_000) counters.delete(counters.keys().next().value);
      counter = { count: 0, until: now + duration };
      counters.set(key, counter);
    }
    if (counter.count >= limit) {
      reply.header('Retry-After', Math.ceil((counter.until - now) / 1000));
      fail(reply, 429, message);
      return null;
    }
    counter.count++;
    return counter;
  }

  function limitIp(req, reply, scope, limit, message) {
    return take(reply, `${scope}:${clientIp(req)}`, limit, minute, message);
  }

  function passwordAttempt(req, reply, key) {
    const message = '密码尝试过于频繁，请稍后重试';
    const ip = limitIp(req, reply, 'password', 30, message);
    if (!ip) return null;
    const account = take(reply, key, 5, 10 * minute, message);
    if (!account) return null;
    return () => {
      ip.count--;
      if (counters.get(key) === account) counters.delete(key);
    };
  }
  return { limitIp, passwordAttempt, clearLogin: email => counters.delete(loginKey(email)) };
}

function validEmail(email) {
  if (email.length > 254) return false;
  const parts = email.split('@');
  if (parts.length !== 2) return false;
  const [local, domain] = parts;
  if (local.length > 64 || !local.split('.').every(part => /^[a-z0-9!#$%&'*+/=?^_`{|}~-]+$/i.test(part))) return false;
  const labels = domain.split('.');
  return labels.length >= 2 && labels.every(label => /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/i.test(label));
}

function passwordError(password) {
  if (typeof password !== 'string' || !password.trim() || /[\p{Cc}\p{Cs}]/u.test(password)) {
    return '密码不能为空、全为空白或包含控制字符';
  }
  if (Buffer.byteLength(password) > 72) return '密码不能超过 72 个 UTF-8 字节';
  if ([...password].length < 8) return '密码至少 8 个字符';
  return null;
}

module.exports = function createAuth(secret) {
  db.exec(`
    CREATE TABLE IF NOT EXISTS auth_versions (
      user_id INTEGER PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
      version INTEGER NOT NULL
    );
    CREATE TABLE IF NOT EXISTS auth_revocations (
      token_hash TEXT PRIMARY KEY,
      expires_at INTEGER NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_auth_expiry ON auth_revocations(expires_at);
    CREATE INDEX IF NOT EXISTS idx_auth_email ON users(email COLLATE NOCASE);
  `);
  const { limitIp, passwordAttempt, clearLogin } = createLimiter();
  const dummyHash = bcrypt.hashSync(randomUUID(), 10);
  const credentials = db.prepare(`
    SELECT users.email, users.password, auth_versions.version
    FROM users LEFT JOIN auth_versions ON auth_versions.user_id = users.id WHERE users.id = ?
  `);
  const emailMatches = db.prepare('SELECT id FROM users WHERE email = ? COLLATE NOCASE LIMIT 2');
  const exactEmail = db.prepare('SELECT id FROM users WHERE email = ?');
  const active = db.prepare(`
    SELECT 1 FROM users LEFT JOIN auth_versions ON auth_versions.user_id = users.id
    WHERE users.id = ? AND COALESCE(auth_versions.version, 0) = ?
      AND NOT EXISTS (SELECT 1 FROM auth_revocations WHERE token_hash = ?)
  `);

  function matchesPassword(user, password) {
    const legacyPassword = user?.version === null;
    if (!legacyPassword && (Buffer.byteLength(password) > 72 || /[\p{Cc}\p{Cs}]/u.test(password))) return false;
    return bcrypt.compare(password, user?.password ?? dummyHash);
  }

  function issueLogin(userId, checkedHash) {
    const user = credentials.get(userId);
    if (checkedHash !== undefined && user?.password !== checkedHash) return null;
    if (!user) throw new Error('登录用户不存在');
    const token = jwt.sign({ uid: userId, ver: user.version ?? 0, jti: randomUUID() }, secret, {
      algorithm: 'HS256', expiresIn: '7d',
    });
    return { token, userId };
  }

  function isActive(session) {
    return session.exp > Date.now() / 1000 && active.get(session.uid, session.version, session.hash);
  }

  async function authenticate(req, reply) {
    const header = req.headers.authorization || '';
    const token = header.startsWith('Bearer ') ? header.slice(7) : null;
    if (!token) return fail(reply, 401, '未登录');
    let payload;
    try {
      payload = jwt.verify(token, secret, { algorithms: ['HS256'] });
    } catch {
      return expired(reply);
    }
    const { uid, exp, ver, jti } = payload || {};
    if (!Number.isSafeInteger(uid) || uid < 1 || !Number.isSafeInteger(exp)) return expired(reply);
    const legacy = ver === undefined && jti === undefined;
    if (!legacy && (!Number.isSafeInteger(ver) || ver < 0 || typeof jti !== 'string' || !jti)) return expired(reply);
    const session = { uid, exp, version: legacy ? 0 : ver, hash: digest(token) };
    try {
      if (!isActive(session)) return expired(reply);
      req.userId = uid;
      req.session = session;
    } catch (error) {
      return handleError(error, req, reply);
    }
  }

  async function routes(app, { ok, isRegistrationOpen }) {
    app.setErrorHandler(handleError);
    await app.register(require('./qr'), { prefix: '/qr', issueLogin, ok, transaction, limitIp });
    app.get('/status', async () => ok({ registrationOpen: isRegistrationOpen() }));

    app.post('/register', async (req, reply) => {
      const closed = () => fail(reply, 403, '注册已关闭，请联系管理员');
      if (!isRegistrationOpen()) return closed();
      if (!limitIp(req, reply, 'register', 15, '注册过于频繁，请稍后重试')) return reply;
      const { email, password } = req.body || {};
      if (typeof email !== 'string' || !validEmail(email.trim())) return fail(reply, 400, '请提供有效邮箱');
      const error = passwordError(password);
      if (error) return fail(reply, 400, error);
      const normalized = email.trim().toLowerCase();
      const hash = await bcrypt.hash(password, 10);
      if (!isRegistrationOpen()) return closed();
      const login = transaction(() => {
        const result = db.prepare(`
          INSERT INTO users (email, password, created_at)
          SELECT ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM users WHERE email = ? COLLATE NOCASE)
        `).run(normalized, hash, nowISO(), normalized);
        if (!result.changes) return null;
        const userId = Number(result.lastInsertRowid);
        db.prepare('INSERT INTO auth_versions (user_id, version) VALUES (?, 0)').run(userId);
        ensureUserDefaults(userId);
        return issueLogin(userId);
      });
      if (!login) return fail(reply, 400, '该邮箱已注册');
      clearLogin(normalized);
      return ok(login);
    });

    app.post('/login', async (req, reply) => {
      const { email, password } = req.body || {};
      const address = typeof email === 'string' ? email.trim() : '';
      const success = passwordAttempt(req, reply, loginKey(address));
      if (!success) return reply;
      const incorrect = () => fail(reply, 401, '邮箱或密码错误');
      if (!address || typeof password !== 'string' || !password) return incorrect();
      const candidates = emailMatches.all(address);
      const account = candidates.length > 1 ? exactEmail.get(address) : candidates[0];
      const user = account && credentials.get(account.id);
      const matches = await matchesPassword(user, password);
      if (!matches || !user) return incorrect();
      const login = issueLogin(account.id, user.password);
      if (!login) return incorrect();
      success();
      return ok(login);
    });

    app.post('/logout', { preHandler: app.authenticate }, async (req, reply) => {
      db.prepare('DELETE FROM auth_revocations WHERE expires_at <= ?').run(Math.floor(Date.now() / 1000));
      db.prepare('INSERT OR IGNORE INTO auth_revocations (token_hash, expires_at) VALUES (?, ?)')
        .run(req.session.hash, req.session.exp);
      return ok();
    });

    app.post('/password', { preHandler: app.authenticate }, async (req, reply) => {
      const { currentPassword, newPassword } = req.body || {};
      if (typeof currentPassword !== 'string' || !currentPassword) return fail(reply, 400, '请提供当前密码');
      const error = passwordError(newPassword);
      if (error) return fail(reply, 400, error);
      const success = passwordAttempt(req, reply, `change:${req.userId}`);
      if (!success) return reply;
      const user = credentials.get(req.userId);
      if (!user || !await matchesPassword(user, currentPassword)) return fail(reply, 400, '当前密码错误');
      success();
      if (newPassword === currentPassword || (user.version === null && await bcrypt.compare(newPassword, user.password))) {
        return fail(reply, 400, '新密码不能与当前密码相同');
      }
      const hash = await bcrypt.hash(newPassword, 10);
      const changed = transaction(() => {
        if (!isActive(req.session)) return false;
        db.prepare('UPDATE users SET password = ? WHERE id = ?').run(hash, req.userId);
        db.prepare(`
          INSERT INTO auth_versions (user_id, version) VALUES (?, 1)
          ON CONFLICT(user_id) DO UPDATE SET version = version + 1
        `).run(req.userId);
        db.prepare('DELETE FROM qr_sessions WHERE user_id = ?').run(req.userId);
        return true;
      });
      if (!changed) return expired(reply);
      clearLogin(user.email);
      return ok({ reloginRequired: true }, '密码已修改，请重新登录');
    });
  }

  return { authenticate, routes, handleError };
};
