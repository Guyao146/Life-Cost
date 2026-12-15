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
      version INTEGER NOT NULL,
      legacy_password INTEGER NOT NULL DEFAULT 0
    );
    CREATE TABLE IF NOT EXISTS auth_revocations (
      token_hash TEXT PRIMARY KEY,
      expires_at INTEGER NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_auth_expiry ON auth_revocations(expires_at);
    CREATE INDEX IF NOT EXISTS idx_auth_email ON users(email COLLATE NOCASE);
  `);
  // 老账号原先没有版本行。只改邮箱也会撤销会话，需单独保留旧密码兼容状态直到真正改密。
  if (!db.prepare('PRAGMA table_info(auth_versions)').all().some(column => column.name === 'legacy_password')) {
    db.exec('ALTER TABLE auth_versions ADD COLUMN legacy_password INTEGER NOT NULL DEFAULT 0');
  }
  const { limitIp, passwordAttempt, clearLogin } = createLimiter();
  const dummyHash = bcrypt.hashSync(randomUUID(), 10);
  const credentials = db.prepare(`
    SELECT users.email, users.password, auth_versions.version,
           COALESCE(auth_versions.legacy_password, 1) AS legacy_password
    FROM users LEFT JOIN auth_versions ON auth_versions.user_id = users.id WHERE users.id = ?
  `);
  const profileFields = `SELECT u.id, u.email, u.created_at, COALESCE(v.version, 0) AS version
    FROM users u LEFT JOIN auth_versions v ON v.user_id = u.id`;
  const profile = db.prepare(`${profileFields} WHERE u.id = ?`);
  const emailMatches = db.prepare('SELECT id FROM users WHERE email = ? COLLATE NOCASE LIMIT 2');
  const exactEmail = db.prepare('SELECT id FROM users WHERE email = ?');
  const active = db.prepare(`
    SELECT 1 FROM users LEFT JOIN auth_versions ON auth_versions.user_id = users.id
    WHERE users.id = ? AND COALESCE(auth_versions.version, 0) = ?
      AND NOT EXISTS (SELECT 1 FROM auth_revocations WHERE token_hash = ?)
  `);

  function matchesPassword(user, password) {
    const legacyPassword = user?.legacy_password === 1;
    if (!legacyPassword && (Buffer.byteLength(password) > 72 || /[\p{Cc}\p{Cs}]/u.test(password))) return false;
    return bcrypt.compare(password, user?.password ?? dummyHash);
  }

  function issueLogin(userId, checked) {
    const user = credentials.get(userId);
    // 异步校验期间可能已改名或改密，不给旧登录请求签发新版本令牌。
    if (checked && (!user || user.version !== checked.version || user.email !== checked.email ||
        user.password !== checked.password)) return null;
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

  const admin = db.prepare('SELECT 1 FROM users WHERE id = ? AND is_admin = 1');
  const isAdmin = id => Boolean(admin.get(id));
  const forbidden = '仅限管理员操作';

  // 写入前再次校验，避免密码哈希计算期间退出或被撤权的会话继续生效。
  function adminError(session) {
    if (!isActive(session)) return { error: 401 };
    if (!isAdmin(session.uid)) return { error: 403, msg: forbidden };
    return null;
  }

  function normalizeEmail(value) {
    return typeof value === 'string' && validEmail(value.trim()) ? value.trim().toLowerCase() : null;
  }

  function insertUser(email, hash) {
    if (emailMatches.get(email)) return null;
    const result = db.prepare('INSERT INTO users (email, password, created_at) VALUES (?, ?, ?)')
      .run(email, hash, nowISO());
    const userId = Number(result.lastInsertRowid);
    db.prepare('INSERT INTO auth_versions (user_id, version) VALUES (?, 0)').run(userId);
    ensureUserDefaults(userId);
    return userId;
  }

  // 仅由服务器本机初始化命令调用，绝不认领已注册的账号。
  async function createInitialAdmin(address, password) {
    const email = normalizeEmail(address);
    if (!email || passwordError(password)) return 'invalid';
    const hash = await bcrypt.hash(password, 10);
    return transaction(() => {
      if (db.prepare('SELECT 1 FROM users WHERE is_admin = 1 LIMIT 1').get()) return 'exists';
      const userId = insertUser(email, hash);
      if (!userId) return 'occupied';
      db.prepare('UPDATE users SET is_admin = 1 WHERE id = ?').run(userId);
      return 'created';
    });
  }

  async function createUser(req, reply, ok, { admin = false, isRegistrationOpen } = {}) {
    const closed = () => fail(reply, 403, '注册已关闭，请联系管理员');
    if (!admin && !isRegistrationOpen()) return closed();
    if (!limitIp(req, reply, admin ? 'admin-create' : 'register', 15, '注册过于频繁，请稍后重试')) return reply;
    const email = normalizeEmail(req.body?.email);
    if (!email) return fail(reply, 400, '请提供有效邮箱');
    const error = passwordError(req.body.password);
    if (error) return fail(reply, 400, error);
    const hash = await bcrypt.hash(req.body.password, 10);
    if (!admin && !isRegistrationOpen()) return closed();
    const created = transaction(() => {
      const denied = admin && adminError(req.session);
      if (denied) return denied;
      const userId = insertUser(email, hash);
      if (!userId) return null;
      return admin ? profile.get(userId) : issueLogin(userId);
    });
    if (created?.error === 401) return expired(reply);
    if (created?.error) return fail(reply, created.error, created.msg);
    if (!created) return fail(reply, admin ? 409 : 400, '该邮箱已注册');
    clearLogin(email);
    return ok(created);
  }

  // 校验快照、修改凭据和撤销会话必须在同一事务完成。后台编辑以列表中的版本为准。
  function updateUser(id, { email, hash, session, expectedVersion }, reply, ok) {
    const managed = expectedVersion !== undefined;
    const result = transaction(() => {
      if (managed) {
        const denied = adminError(session);
        if (denied) return denied;
        if (id === session.uid) return { error: 403, msg: '请在个人设置中修改自己的登录信息' };
      } else if (session.uid !== id || !isActive(session)) {
        return { error: 401 };
      }
      const current = credentials.get(id);
      if (!current) return { error: 404, msg: '登录账号不存在' };
      if (managed && (current.version ?? 0) !== expectedVersion) {
        return { error: 409, msg: '账号信息已变更，请刷新列表后重试' };
      }
      const rename = email !== undefined && email !== current.email.toLowerCase();
      if (!rename && !hash) return { error: 400, msg: '请填写不同的邮箱或新密码' };
      if (rename && emailMatches.get(email)) return { error: 409, msg: '该邮箱已注册' };
      if (rename) db.prepare('UPDATE users SET email = ? WHERE id = ?').run(email, id);
      if (hash) db.prepare('UPDATE users SET password = ? WHERE id = ?').run(hash, id);
      db.prepare(`
        INSERT INTO auth_versions (user_id, version, legacy_password) VALUES (?, 1, ?)
        ON CONFLICT(user_id) DO UPDATE SET version = version + 1, legacy_password = excluded.legacy_password
      `).run(id, hash ? 0 : current.legacy_password);
      db.prepare('DELETE FROM qr_sessions WHERE user_id = ?').run(id);
      return { oldEmail: current.email, row: profile.get(id) };
    });
    if (result.error === 401) return expired(reply);
    if (result.error) return fail(reply, result.error, result.msg);
    clearLogin(result.oldEmail);
    clearLogin(result.row.email);
    if (managed) return ok(result.row);
    return ok({ reloginRequired: true }, hash ? '密码已修改，请重新登录' : '邮箱已修改，请重新登录');
  }

  async function adminRoutes(app, { ok, setRegistrationOpen, isRegistrationOpen }) {
    app.setErrorHandler(handleError);
    app.addHook('onRequest', authenticate);
    app.addHook('preHandler', async (req, reply) => {
      const denied = adminError(req.session);
      if (denied?.error === 401) return expired(reply);
      if (denied) return fail(reply, denied.error, denied.msg);
    });
    app.post('/registration', async (req, reply) => {
      const { open } = req.body || {};
      if (typeof open !== 'boolean') return fail(reply, 400, 'open 必须为 true/false');
      setRegistrationOpen(open);
      return ok({ registrationOpen: isRegistrationOpen() });
    });
    app.get('/users', async (req, reply) => {
      const { q = '', offset = '0' } = req.query;
      if (typeof q !== 'string' || q.length > 254 || typeof offset !== 'string' ||
          !/^\d+$/.test(offset) || !Number.isSafeInteger(Number(offset))) {
        return fail(reply, 400, '请检查邮箱搜索内容和分页参数');
      }
      const filter = 'WHERE instr(lower(u.email), ?) > 0';
      const keyword = q.trim().toLowerCase();
      const { total } = db.prepare(`SELECT count(*) AS total FROM users u ${filter}`).get(keyword);
      const list = db.prepare(`${profileFields} ${filter} ORDER BY u.id DESC LIMIT 30 OFFSET ?`)
        .all(keyword, Number(offset));
      return ok({ list, total, hasMore: Number(offset) + list.length < total });
    });
    app.post('/users', (req, reply) => createUser(req, reply, ok, { admin: true }));
    app.patch('/users/:id', async (req, reply) => {
      const id = Number(req.params.id);
      const { email: address, password, expectedVersion } = req.body || {};
      if (!Number.isSafeInteger(id) || id <= 0 || String(id) !== req.params.id ||
          !Number.isSafeInteger(expectedVersion) || expectedVersion < 0) {
        return fail(reply, 400, '请检查账号和版本');
      }
      const email = address === undefined ? undefined : normalizeEmail(address);
      if (email === null) return fail(reply, 400, '请提供有效邮箱');
      let hash;
      if (password !== undefined && password !== '') {
        const error = passwordError(password);
        if (error) return fail(reply, 400, error);
        hash = await bcrypt.hash(password, 10);
      }
      return updateUser(id, { email, hash, expectedVersion, session: req.session }, reply, ok);
    });
  }

  async function routes(app, { ok, isRegistrationOpen }) {
    app.setErrorHandler(handleError);
    await app.register(require('./qr'), { prefix: '/qr', issueLogin, ok, transaction, limitIp });
    app.get('/status', async () => ok({ registrationOpen: isRegistrationOpen() }));
    app.get('/me', { preHandler: app.authenticate }, async (req, reply) => {
      const user = profile.get(req.userId);
      return user ? ok({ userId: user.id, email: user.email, isAdmin: isAdmin(user.id) }) : expired(reply);
    });
    app.post('/register', (req, reply) => createUser(req, reply, ok, { isRegistrationOpen }));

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
      const login = issueLogin(account.id, user);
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

    async function verifyCurrentPassword(req, reply) {
      const { currentPassword } = req.body || {};
      if (typeof currentPassword !== 'string' || !currentPassword) {
        fail(reply, 400, '请提供当前密码');
        return null;
      }
      const success = passwordAttempt(req, reply, `change:${req.userId}`);
      if (!success) return null;
      const user = credentials.get(req.userId);
      if (!user || !await matchesPassword(user, currentPassword)) {
        fail(reply, 400, '当前密码错误');
        return null;
      }
      success();
      return user;
    }

    app.post('/email', { preHandler: app.authenticate }, async (req, reply) => {
      const email = normalizeEmail(req.body?.newEmail);
      if (!email) return fail(reply, 400, '请提供有效邮箱');
      if (!await verifyCurrentPassword(req, reply)) return reply;
      return updateUser(req.userId, { email, session: req.session }, reply, ok);
    });

    app.post('/password', { preHandler: app.authenticate }, async (req, reply) => {
      const { currentPassword, newPassword } = req.body || {};
      const error = passwordError(newPassword);
      if (error) return fail(reply, 400, error);
      const user = await verifyCurrentPassword(req, reply);
      if (!user) return reply;
      if (newPassword === currentPassword || (user.legacy_password && await bcrypt.compare(newPassword, user.password))) {
        return fail(reply, 400, '新密码不能与当前密码相同');
      }
      const hash = await bcrypt.hash(newPassword, 10);
      return updateUser(req.userId, { hash, session: req.session }, reply, ok);
    });
  }

  return { authenticate, routes, adminRoutes, createInitialAdmin };
};
