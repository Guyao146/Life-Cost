// server.js - LifeCost 后端（Fastify + SQLite，轻量单文件路由）
const fastify = require('fastify')({ logger: false });
const cors = require('@fastify/cors');
const fs = require('node:fs');
const path = require('node:path');
const bcrypt = require('bcryptjs');
const jwt = require('jsonwebtoken');
const { db, nowISO, ensureUserDefaults, getSetting, setSetting } = require('./db');

const JWT_SECRET = process.env.JWT_SECRET || 'lifecost-secret-change-me';
const PORT = process.env.PORT || 3000;
// 注册开关：.env 默认值（REGISTRATION_ENABLED=true/false），
// 管理员可通过 API 运行时切换并持久化到 settings 表（优先级更高）
const REGISTRATION_DEFAULT = (process.env.REGISTRATION_ENABLED || 'true') === 'true';
const ADMIN_KEY = process.env.ADMIN_KEY || '';

function isRegistrationOpen() {
  const v = getSetting('registration_open');
  return v === null ? REGISTRATION_DEFAULT : v === '1';
}

// ---------- 静态文件：生产环境直接托管 web 目录 ----------
// 兼容两种布局：本地 backend/../web；服务器拍平后 ./web；也可用环境变量指定
const WEB_DIR =
  process.env.LIFECOST_WEB_DIR ||
  (fs.existsSync(path.join(__dirname, 'web'))
    ? path.join(__dirname, 'web')
    : path.join(__dirname, '..', 'web'));

async function main() {
  if (JWT_SECRET === 'lifecost-secret-change-me') {
    console.warn('⚠️ 正在使用默认 JWT_SECRET，生产环境请通过环境变量设置随机密钥');
  }
  await fastify.register(cors, { origin: true });
  if (fs.existsSync(WEB_DIR)) {
    await fastify.register(require('@fastify/static'), { root: WEB_DIR });
  }

// ---------- 认证钩子 ----------
fastify.decorate('authenticate', async (req, reply) => {
  const auth = req.headers.authorization || '';
  const token = auth.startsWith('Bearer ') ? auth.slice(7) : null;
  if (!token) return reply.code(401).send({ code: 401, msg: '未登录' });
  try {
    const payload = jwt.verify(token, JWT_SECRET);
    req.userId = payload.uid;
  } catch {
    return reply.code(401).send({ code: 401, msg: '登录已过期，请重新登录' });
  }
});

const ok = (data = null, msg = 'success') => ({ code: 0, msg, data });
const round2 = (n) => Math.round(n * 100) / 100;

// ==================== 认证 ====================
// 注册开关状态（登录页据此显示/隐藏注册入口，无需认证）
fastify.get('/api/auth/status', async () => ok({ registrationOpen: isRegistrationOpen() }));

// 管理员切换注册开关：请求头 X-Admin-Key，密钥配置在服务器 .env 的 ADMIN_KEY
fastify.post('/api/admin/registration', async (req, reply) => {
  if (!ADMIN_KEY) return reply.code(403).send({ code: 403, msg: '服务器未配置 ADMIN_KEY，无法远程管理' });
  const key = req.headers['x-admin-key'];
  if (key !== ADMIN_KEY) return reply.code(401).send({ code: 401, msg: '管理员密钥错误' });
  const { open } = req.body || {};
  if (typeof open !== 'boolean') return reply.code(400).send({ code: 400, msg: 'open 必须为 true/false' });
  setSetting('registration_open', open ? '1' : '0');
  return ok({ registrationOpen: isRegistrationOpen() });
});

fastify.post('/api/auth/register', async (req, reply) => {
  if (!isRegistrationOpen()) {
    return reply.code(403).send({ code: 403, msg: '注册已关闭，请联系管理员' });
  }
  const { email, password } = req.body || {};
  if (!email || !password) return reply.code(400).send({ code: 400, msg: '邮箱和密码不能为空' });
  if (password.length < 6) return reply.code(400).send({ code: 400, msg: '密码至少 6 位' });

  const exists = db.prepare('SELECT id FROM users WHERE email = ?').get(email);
  if (exists) return reply.code(400).send({ code: 400, msg: '该邮箱已注册' });

  const hash = bcrypt.hashSync(password, 10);
  const ts = nowISO();
  const res = db.prepare('INSERT INTO users (email, password, created_at) VALUES (?, ?, ?)').run(email, hash, ts);
  const userId = Number(res.lastInsertRowid);

  ensureUserDefaults(userId); // 默认账户 + 分类

  const token = jwt.sign({ uid: userId }, JWT_SECRET, { expiresIn: '7d' });
  return ok({ token, userId });
});

fastify.post('/api/auth/login', async (req, reply) => {
  const { email, password } = req.body || {};
  const user = db.prepare('SELECT * FROM users WHERE email = ?').get(email || '');
  if (!user || !bcrypt.compareSync(password || '', user.password)) {
    return reply.code(401).send({ code: 401, msg: '邮箱或密码错误' });
  }
  const token = jwt.sign({ uid: user.id }, JWT_SECRET, { expiresIn: '7d' });
  return ok({ token, userId: user.id });
});

fastify.post('/api/auth/logout', { preHandler: [fastify.authenticate] }, async () => ok());

// ==================== 账户 ====================
fastify.get('/api/accounts', { preHandler: [fastify.authenticate] }, async (req) => {
  const rows = db.prepare(`
    SELECT a.*, COALESCE((
      SELECT SUM(CASE WHEN t.type = 'income' THEN t.amount ELSE -t.amount END)
      FROM transactions t WHERE t.account_id = a.id AND t.is_deleted = 0
    ), 0) + a.initial_balance AS balance
    FROM accounts a WHERE a.user_id = ? AND a.is_deleted = 0 ORDER BY a.id
  `).all(req.userId);
  return ok(rows.map((r) => ({ ...r, balance: round2(r.balance) })));
});

fastify.post('/api/accounts', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const { name, type = 'cash', initial_balance = 0 } = req.body || {};
  if (!name) return reply.code(400).send({ code: 400, msg: '账户名不能为空' });
  const ts = nowISO();
  try {
    const res = db.prepare(
      'INSERT INTO accounts (user_id, name, type, initial_balance, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)'
    ).run(req.userId, name, type, Number(initial_balance) || 0, ts, ts);
    return ok({ id: Number(res.lastInsertRowid) });
  } catch {
    return reply.code(400).send({ code: 400, msg: '同名账户已存在' });
  }
});

fastify.put('/api/accounts/:id', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const row = db.prepare('SELECT * FROM accounts WHERE id = ? AND user_id = ?').get(req.params.id, req.userId);
  if (!row) return reply.code(404).send({ code: 404, msg: '账户不存在' });
  const { name = row.name, type = row.type, initial_balance = row.initial_balance } = req.body || {};
  db.prepare('UPDATE accounts SET name = ?, type = ?, initial_balance = ?, updated_at = ? WHERE id = ?')
    .run(name, type, Number(initial_balance) || 0, nowISO(), row.id);
  return ok();
});

fastify.delete('/api/accounts/:id', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const used = db.prepare('SELECT COUNT(*) AS c FROM transactions WHERE account_id = ? AND is_deleted = 0').get(req.params.id).c;
  if (used > 0) return reply.code(400).send({ code: 400, msg: '该账户下有交易记录，无法删除' });
  db.prepare('UPDATE accounts SET is_deleted = 1, updated_at = ? WHERE id = ? AND user_id = ?')
    .run(nowISO(), req.params.id, req.userId);
  return ok();
});

// ==================== 分类 ====================
fastify.get('/api/categories', { preHandler: [fastify.authenticate] }, async (req) => {
  const rows = db.prepare('SELECT * FROM categories WHERE user_id = ? AND is_deleted = 0 ORDER BY type, id')
    .all(req.userId);
  return ok(rows);
});

fastify.post('/api/categories', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const { name, type, color = '#64748b' } = req.body || {};
  if (!name || !['income', 'expense'].includes(type)) {
    return reply.code(400).send({ code: 400, msg: '参数错误' });
  }
  const ts = nowISO();
  try {
    const res = db.prepare(
      'INSERT INTO categories (user_id, name, type, color, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)'
    ).run(req.userId, name, type, color, ts, ts);
    return ok({ id: Number(res.lastInsertRowid) });
  } catch {
    return reply.code(400).send({ code: 400, msg: '同名分类已存在' });
  }
});

// ==================== 交易 ====================
const TX_FIELDS = 't.id, t.sync_id, t.account_id, t.category_id, t.type, t.amount, t.description, t.date, t.created_at, t.updated_at, a.name AS account_name, c.name AS category_name, c.color AS category_color';

function validateTx(body, userId) {
  const { account_id, category_id, type, amount, date } = body || {};
  if (!['income', 'expense'].includes(type)) return '类型必须是 income 或 expense';
  if (!(Number(amount) > 0)) return '金额必须大于 0';
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date || '')) return '日期格式应为 YYYY-MM-DD';
  const account = db.prepare('SELECT id FROM accounts WHERE id = ? AND user_id = ? AND is_deleted = 0').get(account_id, userId);
  if (!account) return '账户不存在';
  const category = db.prepare('SELECT id FROM categories WHERE id = ? AND user_id = ? AND is_deleted = 0').get(category_id, userId);
  if (!category) return '分类不存在';
  return null;
}

fastify.get('/api/transactions', { preHandler: [fastify.authenticate] }, async (req) => {
  const { start, end, account_id, category_id, type, limit = 500, offset = 0 } = req.query;
  const where = ['t.user_id = ?', 't.is_deleted = 0'];
  const params = [req.userId];
  if (start) { where.push('t.date >= ?'); params.push(start); }
  if (end) { where.push('t.date <= ?'); params.push(end); }
  if (account_id) { where.push('t.account_id = ?'); params.push(account_id); }
  if (category_id) { where.push('t.category_id = ?'); params.push(category_id); }
  if (type) { where.push('t.type = ?'); params.push(type); }

  const sql = `SELECT ${TX_FIELDS} FROM transactions t
    JOIN accounts a ON a.id = t.account_id JOIN categories c ON c.id = t.category_id
    WHERE ${where.join(' AND ')} ORDER BY t.date DESC, t.id DESC LIMIT ? OFFSET ?`;
  const rows = db.prepare(sql).all(...params, Number(limit), Number(offset));
  const total = db.prepare(`SELECT COUNT(*) AS c FROM transactions t WHERE ${where.join(' AND ')}`).get(...params).c;
  return ok({ list: rows, total });
});

fastify.post('/api/transactions', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const err = validateTx(req.body, req.userId);
  if (err) return reply.code(400).send({ code: 400, msg: err });
  const { sync_id = null, account_id, category_id, type, amount, description = '', date } = req.body;
  const ts = nowISO();
  try {
    const res = db.prepare(`
      INSERT INTO transactions (user_id, sync_id, account_id, category_id, type, amount, description, date, created_at, updated_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    `).run(req.userId, sync_id, account_id, category_id, type, round2(Number(amount)), description, date, ts, ts);
    return ok({ id: Number(res.lastInsertRowid) });
  } catch {
    // sync_id 重复 → 幂等处理，返回已有记录
    const row = db.prepare('SELECT id FROM transactions WHERE sync_id = ?').get(sync_id);
    return ok({ id: row?.id, duplicated: true });
  }
});

fastify.put('/api/transactions/:id', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const row = db.prepare('SELECT * FROM transactions WHERE id = ? AND user_id = ? AND is_deleted = 0').get(req.params.id, req.userId);
  if (!row) return reply.code(404).send({ code: 404, msg: '交易不存在' });
  const body = { ...row, ...(req.body || {}) };
  const err = validateTx(body, req.userId);
  if (err) return reply.code(400).send({ code: 400, msg: err });
  db.prepare(`
    UPDATE transactions SET account_id = ?, category_id = ?, type = ?, amount = ?, description = ?, date = ?, updated_at = ?
    WHERE id = ?
  `).run(body.account_id, body.category_id, body.type, round2(Number(body.amount)), body.description ?? '', body.date, nowISO(), row.id);
  return ok();
});

fastify.delete('/api/transactions/:id', { preHandler: [fastify.authenticate] }, async (req) => {
  db.prepare('UPDATE transactions SET is_deleted = 1, updated_at = ? WHERE id = ? AND user_id = ?')
    .run(nowISO(), req.params.id, req.userId);
  return ok();
});

// ==================== 统计 ====================
fastify.get('/api/stats/summary', { preHandler: [fastify.authenticate] }, async (req) => {
  const { start, end } = req.query;
  const where = ['user_id = ?', 'is_deleted = 0'];
  const params = [req.userId];
  if (start) { where.push('date >= ?'); params.push(start); }
  if (end) { where.push('date <= ?'); params.push(end); }
  const row = db.prepare(`
    SELECT
      COALESCE(SUM(CASE WHEN type = 'income' THEN amount END), 0) AS income,
      COALESCE(SUM(CASE WHEN type = 'expense' THEN amount END), 0) AS expense,
      COUNT(*) AS count
    FROM transactions WHERE ${where.join(' AND ')}
  `).get(...params);
  return ok({
    income: round2(row.income),
    expense: round2(row.expense),
    net: round2(row.income - row.expense),
    count: row.count,
  });
});

fastify.get('/api/stats/by-category', { preHandler: [fastify.authenticate] }, async (req) => {
  const { start, end, type = 'expense' } = req.query;
  const where = ['t.user_id = ?', 't.is_deleted = 0', 't.type = ?'];
  const params = [req.userId, type];
  if (start) { where.push('t.date >= ?'); params.push(start); }
  if (end) { where.push('t.date <= ?'); params.push(end); }
  const rows = db.prepare(`
    SELECT c.id, c.name, c.color, SUM(t.amount) AS total, COUNT(*) AS count
    FROM transactions t JOIN categories c ON c.id = t.category_id
    WHERE ${where.join(' AND ')} GROUP BY c.id ORDER BY total DESC
  `).all(...params);
  return ok(rows.map((r) => ({ ...r, total: round2(r.total) })));
});

// ==================== 同步 ====================
// 全量拉取（移动端首次同步 / 网页初始化）
fastify.post('/api/sync', { preHandler: [fastify.authenticate] }, async (req) => {
  const accounts = db.prepare(`
    SELECT a.*, COALESCE((
      SELECT SUM(CASE WHEN t.type = 'income' THEN t.amount ELSE -t.amount END)
      FROM transactions t WHERE t.account_id = a.id AND t.is_deleted = 0
    ), 0) + a.initial_balance AS balance
    FROM accounts a WHERE a.user_id = ? AND a.is_deleted = 0 ORDER BY a.id
  `).all(req.userId).map((r) => ({ ...r, balance: round2(r.balance) }));
  const categories = db.prepare('SELECT * FROM categories WHERE user_id = ? AND is_deleted = 0').all(req.userId);
  const transactions = db.prepare(`SELECT ${TX_FIELDS} FROM transactions t
    JOIN accounts a ON a.id = t.account_id JOIN categories c ON c.id = t.category_id
    WHERE t.user_id = ? AND t.is_deleted = 0 ORDER BY t.date DESC, t.id DESC`).all(req.userId);
  const itemCategories = db.prepare('SELECT * FROM item_categories WHERE user_id = ? AND is_deleted = 0 ORDER BY id').all(req.userId);
  const items = db.prepare('SELECT * FROM items WHERE user_id = ? AND is_deleted = 0').all(req.userId);
  const itemChecks = db.prepare('SELECT * FROM item_checks WHERE user_id = ? ORDER BY date DESC, id DESC').all(req.userId);
  return ok({ server_time: nowISO(), accounts, categories, transactions, itemCategories, items, itemChecks });
});

// 增量拉取：返回 last_sync_time 之后有变动的记录（含软删除）
fastify.post('/api/sync/pull', { preHandler: [fastify.authenticate] }, async (req) => {
  const { last_sync_time } = req.body || {};
  const since = last_sync_time || '1970-01-01T00:00:00.000Z';
  const accounts = db.prepare('SELECT * FROM accounts WHERE user_id = ? AND updated_at > ?').all(req.userId, since);
  const categories = db.prepare('SELECT * FROM categories WHERE user_id = ? AND updated_at > ?').all(req.userId, since);
  const transactions = db.prepare('SELECT * FROM transactions WHERE user_id = ? AND updated_at > ?').all(req.userId, since);
  const itemCategories = db.prepare('SELECT * FROM item_categories WHERE user_id = ? AND updated_at > ?').all(req.userId, since);
  const items = db.prepare('SELECT * FROM items WHERE user_id = ? AND updated_at > ?').all(req.userId, since);
  const itemChecks = db.prepare('SELECT * FROM item_checks WHERE user_id = ? AND created_at > ?').all(req.userId, since);
  return ok({ server_time: nowISO(), accounts, categories, transactions, itemCategories, items, itemChecks });
});

// 增量推送：客户端把本地变更推上来（时间戳 LWW 冲突策略；盘点记录按 sync_id 幂等去重）
fastify.post('/api/sync/push', { preHandler: [fastify.authenticate] }, async (req) => {
  const { transactions = [], accounts = [], categories = [], itemCategories = [], items = [], itemChecks = [] } = req.body || {};
  const results = { accepted: 0, conflicts: 0, errors: [] };

  const upsertTx = db.prepare(`
    INSERT INTO transactions (user_id, sync_id, account_id, category_id, type, amount, description, date, is_deleted, created_at, updated_at)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    ON CONFLICT(sync_id) DO UPDATE SET
      amount = excluded.amount, description = excluded.description, date = excluded.date,
      type = excluded.type, account_id = excluded.account_id, category_id = excluded.category_id,
      is_deleted = excluded.is_deleted, updated_at = excluded.updated_at
    WHERE excluded.updated_at > transactions.updated_at
  `);
  const upsertItem = db.prepare(`
    INSERT INTO items (user_id, sync_id, category_id, name, quantity, unit, location, expire_date, threshold, note, is_deleted, created_at, updated_at)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    ON CONFLICT(sync_id) DO UPDATE SET
      quantity = excluded.quantity, location = excluded.location, expire_date = excluded.expire_date,
      threshold = excluded.threshold, note = excluded.note, category_id = excluded.category_id, name = excluded.name,
      is_deleted = excluded.is_deleted, updated_at = excluded.updated_at
    WHERE excluded.updated_at > items.updated_at
  `);
  const insertCheck = db.prepare(`
    INSERT INTO item_checks (user_id, sync_id, item_id, date, quantity, note, created_at)
    VALUES (?, ?, ?, ?, ?, ?, ?)
    ON CONFLICT(sync_id) DO NOTHING
  `);
  const insertItemCategory = db.prepare(`
    INSERT INTO item_categories (user_id, name, icon, color, created_at, updated_at)
    VALUES (?, ?, ?, ?, ?, ?)
    ON CONFLICT(user_id, name) DO UPDATE SET icon = excluded.icon, color = excluded.color, updated_at = excluded.updated_at
  `);

  for (const tx of transactions) {
    try {
      const res = upsertTx.run(
        req.userId, tx.sync_id, tx.account_id, tx.category_id, tx.type,
        round2(Number(tx.amount)), tx.description ?? '', tx.date,
        tx.is_deleted ? 1 : 0, tx.created_at || nowISO(), tx.updated_at || nowISO()
      );
      if (res.changes > 0) results.accepted++;
      else results.conflicts++;
    } catch (e) {
      results.errors.push({ sync_id: tx.sync_id, error: e.message });
    }
  }
  for (const item of items) {
    try {
      const res = upsertItem.run(
        req.userId, item.sync_id, item.category_id, item.name, Number(item.quantity) || 0,
        item.unit || '个', item.location ?? '', item.expire_date || null, Number(item.threshold) || 0,
        item.note ?? '', item.is_deleted ? 1 : 0, item.created_at || nowISO(), item.updated_at || nowISO()
      );
      if (res.changes > 0) results.accepted++;
      else results.conflicts++;
    } catch (e) {
      results.errors.push({ sync_id: item.sync_id, error: e.message });
    }
  }
  for (const chk of itemChecks) {
    try {
      const res = insertCheck.run(
        req.userId, chk.sync_id, chk.item_id, chk.date, Number(chk.quantity) || 0, chk.note ?? '', chk.created_at || nowISO()
      );
      if (res.changes > 0) results.accepted++;
    } catch (e) {
      results.errors.push({ sync_id: chk.sync_id, error: e.message });
    }
  }
  for (const ic of itemCategories) {
    try {
      const res = insertItemCategory.run(req.userId, ic.name, ic.icon || '📦', ic.color || '#64748b', ic.created_at || nowISO(), ic.updated_at || nowISO());
      if (res.changes > 0) results.accepted++;
    } catch (e) {
      results.errors.push({ sync_id: ic.name, error: e.message });
    }
  }
  // 账户/分类推送留接口，当前移动端以拉取服务器数据为准
  return ok({ server_time: nowISO(), ...results });
});

// ==================== 物品分类 ====================
fastify.get('/api/item-categories', { preHandler: [fastify.authenticate] }, async (req) => {
  const rows = db.prepare('SELECT * FROM item_categories WHERE user_id = ? AND is_deleted = 0 ORDER BY id')
    .all(req.userId);
  return ok(rows);
});

fastify.post('/api/item-categories', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const { name, icon = '📦', color = '#64748b' } = req.body || {};
  if (!name) return reply.code(400).send({ code: 400, msg: '分类名不能为空' });
  const ts = nowISO();
  try {
    const res = db.prepare(
      'INSERT INTO item_categories (user_id, name, icon, color, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)'
    ).run(req.userId, name, icon, color, ts, ts);
    return ok({ id: Number(res.lastInsertRowid) });
  } catch {
    return reply.code(400).send({ code: 400, msg: '同名分类已存在' });
  }
});

fastify.delete('/api/item-categories/:id', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const used = db.prepare('SELECT COUNT(*) AS c FROM items WHERE category_id = ? AND is_deleted = 0').get(req.params.id).c;
  if (used > 0) return reply.code(400).send({ code: 400, msg: '该分类下有物品，无法删除' });
  db.prepare('UPDATE item_categories SET is_deleted = 1, updated_at = ? WHERE id = ? AND user_id = ?')
    .run(nowISO(), req.params.id, req.userId);
  return ok();
});

// ==================== 物品 ====================
const ITEM_FIELDS = 'i.id, i.sync_id, i.category_id, i.name, i.quantity, i.unit, i.location, i.expire_date, i.threshold, i.note, i.created_at, i.updated_at, c.name AS category_name, c.icon AS category_icon, c.color AS category_color';

function validateItem(body, userId) {
  const { category_id, name, quantity, unit = '个', location = '', expire_date, threshold } = body || {};
  if (!name || !name.trim()) return '物品名不能为空';
  if (!(Number(quantity) >= 0)) return '数量不能为负';
  const cat = db.prepare('SELECT id FROM item_categories WHERE id = ? AND user_id = ? AND is_deleted = 0').get(category_id, userId);
  if (!cat) return '物品分类不存在';
  if (expire_date && !/^\d{4}-\d{2}-\d{2}$/.test(expire_date)) return '保质期格式应为 YYYY-MM-DD';
  if (threshold !== undefined && threshold !== null && !(Number(threshold) >= 0)) return '阈值不能为负';
  return null;
}

fastify.get('/api/items', { preHandler: [fastify.authenticate] }, async (req) => {
  const { category_id, q, expire } = req.query;
  const where = ['i.user_id = ?', 'i.is_deleted = 0'];
  const params = [req.userId];
  if (category_id) { where.push('i.category_id = ?'); params.push(category_id); }
  if (q) { where.push('(i.name LIKE ? OR i.location LIKE ?)'); params.push(`%${q}%`, `%${q}%`); }
  if (expire === 'expiring') { where.push("i.expire_date IS NOT NULL AND i.expire_date <= date('now', '+30 day')"); }
  if (expire === 'expired') { where.push("i.expire_date IS NOT NULL AND i.expire_date < date('now')"); }
  if (expire === 'low') { where.push('(i.threshold > 0 AND i.quantity <= i.threshold)'); }
  const rows = db.prepare(`SELECT ${ITEM_FIELDS} FROM items i
    JOIN item_categories c ON c.id = i.category_id
    WHERE ${where.join(' AND ')} ORDER BY i.expire_date IS NULL, i.name`).all(...params);
  return ok(rows);
});

fastify.post('/api/items', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const err = validateItem(req.body, req.userId);
  if (err) return reply.code(400).send({ code: 400, msg: err });
  const { sync_id = null, category_id, name, quantity, unit = '个', location = '', expire_date = null, threshold = 0, note = '' } = req.body;
  const ts = nowISO();
  try {
    const res = db.prepare(`
      INSERT INTO items (user_id, sync_id, category_id, name, quantity, unit, location, expire_date, threshold, note, created_at, updated_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    `).run(req.userId, sync_id, category_id, name.trim(), Number(quantity) || 0, unit, location,
      expire_date || null, Number(threshold) || 0, note || '', ts, ts);
    return ok({ id: Number(res.lastInsertRowid) });
  } catch {
    const row = db.prepare('SELECT id FROM items WHERE sync_id = ?').get(sync_id);
    return ok({ id: row?.id, duplicated: true });
  }
});

fastify.put('/api/items/:id', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const row = db.prepare('SELECT * FROM items WHERE id = ? AND user_id = ? AND is_deleted = 0').get(req.params.id, req.userId);
  if (!row) return reply.code(404).send({ code: 404, msg: '物品不存在' });
  const body = { ...row, ...(req.body || {}) };
  const err = validateItem(body, req.userId);
  if (err) return reply.code(400).send({ code: 400, msg: err });
  db.prepare(`
    UPDATE items SET category_id = ?, name = ?, quantity = ?, unit = ?, location = ?,
      expire_date = ?, threshold = ?, note = ?, updated_at = ? WHERE id = ?
  `).run(body.category_id, body.name.trim(), Number(body.quantity) || 0, body.unit || '个',
    body.location ?? '', body.expire_date || null, Number(body.threshold) || 0, body.note ?? '', nowISO(), row.id);
  return ok();
});

fastify.delete('/api/items/:id', { preHandler: [fastify.authenticate] }, async (req) => {
  db.prepare('UPDATE items SET is_deleted = 1, updated_at = ? WHERE id = ? AND user_id = ?')
    .run(nowISO(), req.params.id, req.userId);
  return ok();
});

// ==================== 盘点 ====================
// 记录一次盘点：更新物品当前数量 + 写入盘点历史
fastify.post('/api/items/:id/check', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const row = db.prepare('SELECT * FROM items WHERE id = ? AND user_id = ? AND is_deleted = 0').get(req.params.id, req.userId);
  if (!row) return reply.code(404).send({ code: 404, msg: '物品不存在' });
  const { quantity, date, note = '', sync_id = null } = req.body || {};
  if (!(Number(quantity) >= 0)) return reply.code(400).send({ code: 400, msg: '盘点数量不能为负' });
  const checkDate = date || row.updated_at.slice(0, 10);
  if (!/^\d{4}-\d{2}-\d{2}$/.test(checkDate)) return reply.code(400).send({ code: 400, msg: '日期格式 YYYY-MM-DD' });

  const ts = nowISO();
  try {
    db.prepare('UPDATE items SET quantity = ?, updated_at = ? WHERE id = ?').run(Number(quantity) || 0, ts, row.id);
    const res = db.prepare(`
      INSERT INTO item_checks (user_id, sync_id, item_id, date, quantity, note, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?)
    `).run(req.userId, sync_id, row.id, checkDate, Number(quantity) || 0, note || '', ts);
    return ok({ checkId: Number(res.lastInsertRowid) });
  } catch {
    const chk = db.prepare('SELECT id FROM item_checks WHERE sync_id = ?').get(sync_id);
    return ok({ checkId: chk?.id, duplicated: true });
  }
});

fastify.get('/api/items/:id/checks', { preHandler: [fastify.authenticate] }, async (req) => {
  const rows = db.prepare('SELECT * FROM item_checks WHERE item_id = ? AND user_id = ? ORDER BY date DESC, id DESC LIMIT 50')
    .all(req.params.id, req.userId);
  return ok(rows);
});

// ==================== 库存统计 ====================
// 返回临期(30天内)/已过期/低库存三个列表，供首页提醒
fastify.get('/api/inventory/summary', { preHandler: [fastify.authenticate] }, async (req) => {
  const base = `FROM items i WHERE i.user_id = ? AND i.is_deleted = 0`;
  const expired = db.prepare(`SELECT i.id, i.name, i.quantity, i.unit, i.expire_date ${base} AND i.expire_date IS NOT NULL AND i.expire_date < date('now')`).all(req.userId);
  const expiring = db.prepare(`SELECT i.id, i.name, i.quantity, i.unit, i.expire_date ${base} AND i.expire_date IS NOT NULL AND i.expire_date >= date('now') AND i.expire_date <= date('now', '+30 day')`).all(req.userId);
  const lowStock = db.prepare(`SELECT i.id, i.name, i.quantity, i.unit, i.threshold ${base} AND i.threshold > 0 AND i.quantity <= i.threshold`).all(req.userId);
  const total = db.prepare(`SELECT COUNT(*) AS c ${base}`).get(req.userId).c;
  return ok({
    total,
    expired: expired.map((r) => ({ ...r, days: Math.floor((Date.now() - new Date(r.expire_date)) / 86400000) })),
    expiring: expiring.map((r) => ({ ...r, days: Math.floor((new Date(r.expire_date) - Date.now()) / 86400000) })),
    lowStock,
  });
});

// ==================== 启动 ====================
}
main().then(() => fastify.listen({ port: PORT, host: '0.0.0.0' })).then(() => {
  console.log(`✅ LifeCost 后端已启动: http://localhost:${PORT}`);
});
