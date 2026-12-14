// server.js - LifeCost 后端（Fastify + SQLite，轻量单文件路由）
const fastify = require('fastify')({ logger: false });
const { randomBytes, randomUUID } = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const createAuth = require('./auth');
const { db, nowISO, nextUpdate, getSetting, setSetting } = require('./db');

const configuredSecret = process.env.JWT_SECRET?.trim();
if (!configuredSecret && process.env.NODE_ENV === 'production') {
  throw new Error('生产环境必须配置 JWT_SECRET');
}
if (configuredSecret === 'lifecost-secret-change-me') throw new Error('请更换默认 JWT_SECRET');
const JWT_SECRET = configuredSecret || randomBytes(32);
if (!configuredSecret) console.warn('使用临时 JWT 密钥，重启后需要重新登录');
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
  fastify.addHook('onRequest', async (req, reply) => {
    reply.header('X-Content-Type-Options', 'nosniff');
    reply.header('Referrer-Policy', 'no-referrer');
    reply.header('X-Frame-Options', 'DENY');
    reply.header('Content-Security-Policy', "default-src 'self'; script-src 'self' 'unsafe-eval'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'; form-action 'self'; object-src 'none'");
    if (req.url.startsWith('/api/')) reply.header('Cache-Control', 'no-store');
  });
  if (fs.existsSync(WEB_DIR)) {
    await fastify.register(require('@fastify/static'), { root: WEB_DIR });
  }

// ---------- 认证钩子 ----------
const auth = createAuth(JWT_SECRET);
fastify.decorate('authenticate', auth.authenticate);

const ok = (data = null, msg = 'success') => ({ code: 0, msg, data });
const round2 = (n) => Math.round(n * 100) / 100;
const validId = value => Number.isSafeInteger(value) && value > 0;
const validSyncId = value => typeof value === 'string' && value.length <= 128 && value.trim().length > 0;
const validQuantity = value => Number.isFinite(value) && value >= 0;
const validDay = value => typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value)
  && Number.isFinite(Date.parse(value)) && new Date(value).toISOString().slice(0, 10) === value;
const dayInShanghai = () => new Date(Date.now() + 8 * 3600000).toISOString().slice(0, 10);
// 丢回执后只有内容一致的重试才算成功，不能把用户新输入的内容静默丢掉。
function duplicate(reply, row, expected, key = 'id') {
  if (!row) return reply.code(409).send({ code: 409, msg: '同步标识冲突' });
  if (row.is_deleted || Object.entries(expected).some(([field, value]) => row[field] !== value)) {
    return reply.code(409).send({ code: 409, msg: '上次提交的记录已保存，但与本次内容不同。本次修改未保存，请刷新核对原记录。' });
  }
  return ok({ [key]: row.id, duplicated: true, verified: true });
}

// ==================== 认证 ====================
await fastify.register(auth.routes, { prefix: '/api/auth', ok, isRegistrationOpen });

// 管理员切换注册开关：请求头 X-Admin-Key，密钥配置在服务器 .env 的 ADMIN_KEY
fastify.post('/api/admin/registration', { errorHandler: auth.handleError }, async (req, reply) => {
  if (!ADMIN_KEY) return reply.code(403).send({ code: 403, msg: '服务器未配置 ADMIN_KEY，无法远程管理' });
  const key = req.headers['x-admin-key'];
  if (key !== ADMIN_KEY) return reply.code(401).send({ code: 401, msg: '管理员密钥错误' });
  const { open } = req.body || {};
  if (typeof open !== 'boolean') return reply.code(400).send({ code: 400, msg: 'open 必须为 true/false' });
  setSetting('registration_open', open ? '1' : '0');
  return ok({ registrationOpen: isRegistrationOpen() });
});

// ==================== 账户 ====================
const validName = value => typeof value === 'string' && value.trim().length > 0 && value.trim().length <= 100;
const validColor = value => typeof value === 'string' && /^#[0-9a-f]{6}([0-9a-f]{2})?$/i.test(value);
const validBalance = value => Number.isFinite(value) && Number.isSafeInteger(Math.round(value * 100)) && round2(value) === value;

fastify.get('/api/accounts', { preHandler: [fastify.authenticate] }, async (req) => {
  const rows = db.prepare(`
    SELECT a.*, COALESCE((
      SELECT SUM(CASE WHEN t.type = 'income' THEN t.amount ELSE -t.amount END)
      FROM transactions t WHERE t.account_id = a.id AND t.user_id = a.user_id AND t.is_deleted = 0
    ), 0) + a.initial_balance AS balance
    FROM accounts a WHERE a.user_id = ? AND a.is_deleted = 0 ORDER BY a.id
  `).all(req.userId);
  return ok(rows.map((r) => ({ ...r, balance: round2(r.balance) })));
});

fastify.post('/api/accounts', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const { name, type = 'cash', initial_balance = 0 } = req.body || {};
  if (!validName(name) || !validName(type) || !validBalance(initial_balance)) {
    return reply.code(400).send({ code: 400, msg: '请检查账户名、类型和初始余额，金额最多两位小数' });
  }
  const ts = nowISO();
  try {
    const res = db.prepare(
      'INSERT INTO accounts (user_id, name, type, initial_balance, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)'
    ).run(req.userId, name.trim(), type, initial_balance, ts, ts);
    return ok({ id: Number(res.lastInsertRowid) });
  } catch {
    return reply.code(400).send({ code: 400, msg: '同名账户已存在' });
  }
});

fastify.put('/api/accounts/:id', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const row = db.prepare('SELECT * FROM accounts WHERE id = ? AND user_id = ? AND is_deleted = 0').get(req.params.id, req.userId);
  if (!row) return reply.code(404).send({ code: 404, msg: '账户不存在' });
  if (!checkVersion(req, reply, row)) return;
  const { name = row.name, type = row.type, initial_balance = row.initial_balance } = req.body || {};
  if (!validName(name) || !validName(type) || !validBalance(initial_balance)) {
    return reply.code(400).send({ code: 400, msg: '请检查账户名、类型和初始余额，金额最多两位小数' });
  }
  if (db.prepare('SELECT 1 FROM accounts WHERE name = ? AND user_id = ? AND id <> ?').get(name.trim(), req.userId, row.id)) {
    return reply.code(409).send({ code: 409, msg: '同名账户已存在' });
  }
  db.prepare('UPDATE accounts SET name = ?, type = ?, initial_balance = ?, updated_at = ? WHERE id = ?')
    .run(name.trim(), type, initial_balance, nextUpdate(row.updated_at), row.id);
  return ok();
});

fastify.delete('/api/accounts/:id', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const used = db.prepare('SELECT COUNT(*) AS c FROM transactions WHERE account_id = ? AND user_id = ? AND is_deleted = 0').get(req.params.id, req.userId).c;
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
  if (!validName(name) || !validColor(color) || !['income', 'expense'].includes(type)) {
    return reply.code(400).send({ code: 400, msg: '参数错误' });
  }
  const ts = nowISO();
  try {
    const res = db.prepare(
      'INSERT INTO categories (user_id, name, type, color, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)'
    ).run(req.userId, name.trim(), type, color, ts, ts);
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
  if (!Number.isFinite(amount) || amount < 0.01 || amount !== round2(amount)
      || !Number.isSafeInteger(Math.round(amount * 100))) return '金额须为正数且最多两位小数';
  if (!validDay(date)) return '请填写有效日期 YYYY-MM-DD';
  if (!validId(account_id) || !validId(category_id)) return '请选择账户和分类';
  if (body.description != null && typeof body.description !== 'string') return '备注格式错误';
  if (body.sync_id != null && !validSyncId(body.sync_id)) return '同步标识错误';
  const account = db.prepare('SELECT id FROM accounts WHERE id = ? AND user_id = ? AND is_deleted = 0').get(account_id, userId);
  if (!account) return '账户不存在';
  const category = db.prepare('SELECT type FROM categories WHERE id = ? AND user_id = ? AND is_deleted = 0').get(category_id, userId);
  if (!category || category.type !== type) return '请选择与收支类型匹配的分类';
  return null;
}

require('./ledger')(fastify, { ok, validDay, validId, checkVersion, TX_FIELDS });

function checkVersion(req, reply, row) {
  const expected = req.body?.expected_updated_at ?? req.query.expected_updated_at;
  if (expected == null || expected === row.updated_at) return true;
  reply.code(409).send({ code: 409, msg: '这条记录已在其他设备修改，请刷新后再操作' });
  return false;
}

fastify.post('/api/transactions', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const err = validateTx(req.body, req.userId);
  if (err) return reply.code(400).send({ code: 400, msg: err });
  const { account_id, category_id, type, amount, description = '', date } = req.body;
  const sync_id = req.body.sync_id ?? randomUUID();
  const ts = nowISO();
  const res = db.prepare(`
    INSERT INTO transactions (user_id, sync_id, account_id, category_id, type, amount, description, date, created_at, updated_at)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(sync_id) DO NOTHING
  `).run(req.userId, sync_id, account_id, category_id, type, amount, description, date, ts, ts);
  if (res.changes) return ok({ id: Number(res.lastInsertRowid) });
  const row = db.prepare('SELECT * FROM transactions WHERE sync_id = ? AND user_id = ?').get(sync_id, req.userId);
  return duplicate(reply, row, { account_id, category_id, type, amount, description, date });
});

fastify.put('/api/transactions/:id', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const row = db.prepare('SELECT * FROM transactions WHERE id = ? AND user_id = ? AND is_deleted = 0').get(req.params.id, req.userId);
  if (!row) return reply.code(404).send({ code: 404, msg: '交易不存在' });
  if (!checkVersion(req, reply, row)) return;
  const body = { ...row, ...(req.body || {}) };
  const err = validateTx(body, req.userId);
  if (err) return reply.code(400).send({ code: 400, msg: err });
  const received = nowISO();
  db.prepare(`
    UPDATE transactions SET account_id = ?, category_id = ?, type = ?, amount = ?, description = ?, date = ?, updated_at = ?, received_at = ?
    WHERE id = ?
  `).run(body.account_id, body.category_id, body.type, round2(Number(body.amount)), body.description ?? '', body.date,
    nextUpdate(row.updated_at, received), received, row.id);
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
  const daily = db.prepare(`SELECT date, ROUND(SUM(amount), 2) AS expense FROM transactions
    WHERE ${where.join(' AND ')} AND type = 'expense' GROUP BY date ORDER BY date`).all(...params);
  return ok({
    daily, income: round2(row.income),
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
    FROM transactions t JOIN categories c ON c.id = t.category_id AND c.user_id = t.user_id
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
      FROM transactions t WHERE t.account_id = a.id AND t.user_id = a.user_id AND t.is_deleted = 0
    ), 0) + a.initial_balance AS balance
    FROM accounts a WHERE a.user_id = ? AND a.is_deleted = 0 ORDER BY a.id
  `).all(req.userId).map((r) => ({ ...r, balance: round2(r.balance) }));
  const categories = db.prepare('SELECT * FROM categories WHERE user_id = ? AND is_deleted = 0').all(req.userId);
  const transactions = db.prepare(`SELECT ${TX_FIELDS} FROM transactions t
    JOIN accounts a ON a.id = t.account_id AND a.user_id = t.user_id
    JOIN categories c ON c.id = t.category_id AND c.user_id = t.user_id
    WHERE t.user_id = ? AND t.is_deleted = 0 ORDER BY t.date DESC, t.id DESC`).all(req.userId);
  const itemCategories = db.prepare('SELECT * FROM item_categories WHERE user_id = ? AND is_deleted = 0 ORDER BY id').all(req.userId);
  const items = db.prepare('SELECT * FROM items WHERE user_id = ? AND is_deleted = 0').all(req.userId);
  const itemChecks = db.prepare('SELECT * FROM item_checks WHERE user_id = ? ORDER BY date DESC, created_at DESC, sync_id DESC').all(req.userId);
  return ok({ server_time: nowISO(), accounts, categories, transactions, itemCategories, items, itemChecks });
});

// 增量拉取：返回 last_sync_time 之后有变动的记录（含软删除）
fastify.post('/api/sync/pull', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const { last_sync_time } = req.body || {};
  const cursor = last_sync_time ?? '1970-01-01T00:00:00.000Z';
  if (typeof cursor !== 'string' || !Number.isFinite(Date.parse(cursor))) {
    return reply.code(400).send({ code: 400, msg: '无效的同步时间' });
  }
  const since = new Date(cursor).toISOString();
  const accounts = db.prepare('SELECT * FROM accounts WHERE user_id = ? AND updated_at >= ?').all(req.userId, since);
  const categories = db.prepare('SELECT * FROM categories WHERE user_id = ? AND updated_at >= ?').all(req.userId, since);
  const transactions = db.prepare('SELECT * FROM transactions WHERE user_id = ? AND (updated_at >= ? OR received_at >= ?)').all(req.userId, since, since);
  const itemCategories = db.prepare('SELECT * FROM item_categories WHERE user_id = ? AND updated_at >= ?').all(req.userId, since);
  const items = db.prepare('SELECT * FROM items WHERE user_id = ? AND (updated_at >= ? OR received_at >= ?)').all(req.userId, since, since);
  const itemChecks = db.prepare('SELECT * FROM item_checks WHERE user_id = ? AND (created_at >= ? OR received_at >= ?)').all(req.userId, since, since);
  return ok({ server_time: nowISO(), accounts, categories, transactions, itemCategories, items, itemChecks });
});

// 增量推送：客户端把本地变更推上来（时间戳 LWW 冲突策略；盘点记录按 sync_id 幂等去重）
fastify.post('/api/sync/push', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const { transactions = [], accounts = [], categories = [], itemCategories = [], items = [], itemChecks = [] } = req.body || {};
  if (![transactions, accounts, categories, itemCategories, items, itemChecks].every(Array.isArray)) {
    return reply.code(400).send({ code: 400, msg: '同步数据必须为列表' });
  }
  const receipts = { transactions: [], items: [], itemChecks: [] };
  const results = { accepted: 0, conflicts: 0, errors: [], receiptCursor: true, receipts };
  const received = nowISO();
  function reject(record, error, kind) {
    results.errors.push({ sync_id: validSyncId(record?.sync_id) ? record.sync_id : null, error, kind });
  }
  function confirm(kind, record, changed) {
    if (changed) results.accepted++;
    else results.conflicts++;
    receipts[kind].push(record.sync_id);
  }
  function validateVersion(record) {
    if (!validSyncId(record?.sync_id)) return '缺少同步标识';
    if (![undefined, 0, 1, false, true].includes(record.is_deleted)) return '无效的删除状态';
    for (const timestamp of [record.created_at, record.updated_at]) {
      if (timestamp == null) continue;
      if (typeof timestamp !== 'string' || timestamp.length !== 24 || !Number.isFinite(Date.parse(timestamp))
          || new Date(timestamp).toISOString() !== timestamp) return '无效的同步时间';
    }
    return null;
  }
  const resolve = require('./sync-metadata')(
    db, req.userId, { accounts, categories, itemCategories }, received, results,
    { validateVersion, validName, validColor, validBalance }, reject
  );

  const findTx = db.prepare('SELECT id, created_at, updated_at FROM transactions WHERE user_id = ? AND sync_id = ?');
  const findItem = db.prepare('SELECT id, created_at, updated_at FROM items WHERE user_id = ? AND sync_id = ?');
  function matchesIdentity(record, current) {
    if (record.id != null && record.id !== 0 && (!validId(record.id) || record.id !== current?.id)) return false;
    return !current || !record.created_at || current.created_at === record.created_at;
  }
  const upsertTx = db.prepare(`
    INSERT INTO transactions (user_id, sync_id, account_id, category_id, type, amount, description, date, is_deleted, created_at, updated_at, received_at)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    ON CONFLICT(sync_id) DO UPDATE SET
      amount = excluded.amount, description = excluded.description, date = excluded.date,
      type = excluded.type, account_id = excluded.account_id, category_id = excluded.category_id,
      is_deleted = excluded.is_deleted, updated_at = excluded.updated_at, received_at = excluded.received_at
    WHERE excluded.user_id = transactions.user_id AND excluded.updated_at > transactions.updated_at
  `);
  const upsertItem = db.prepare(`
    INSERT INTO items (user_id, sync_id, category_id, name, quantity, unit, location, expire_date, threshold, note, is_deleted, created_at, updated_at, received_at)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    ON CONFLICT(sync_id) DO UPDATE SET
      quantity = excluded.quantity, location = excluded.location, expire_date = excluded.expire_date,
      threshold = excluded.threshold, note = excluded.note, category_id = excluded.category_id, name = excluded.name,
      unit = excluded.unit, is_deleted = excluded.is_deleted, updated_at = excluded.updated_at, received_at = excluded.received_at
    WHERE excluded.user_id = items.user_id AND excluded.updated_at > items.updated_at
  `);
  const insertCheck = db.prepare(`
    INSERT INTO item_checks (user_id, sync_id, item_id, date, quantity, note, created_at, received_at)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
    ON CONFLICT(sync_id) DO NOTHING
  `);
  for (const record of transactions) {
    try {
      const tx = {
        ...record,
        account_id: resolve('accounts', record?.account_id, record?.account_sync_id),
        category_id: resolve('categories', record?.category_id, record?.category_sync_id),
      };
      const error = validateVersion(tx) || validateTx(tx, req.userId);
      if (error) { reject(tx, error, 'transactions'); continue; }
      const current = findTx.get(req.userId, tx.sync_id);
      if (!matchesIdentity(tx, current)) { reject(tx, '交易标识不匹配', 'transactions'); continue; }
      const res = upsertTx.run(
        req.userId, tx.sync_id, tx.account_id, tx.category_id, tx.type,
        round2(Number(tx.amount)), tx.description ?? '', tx.date,
        tx.is_deleted ? 1 : 0, tx.created_at || received, tx.updated_at || current?.updated_at || received, received
      );
      if (res.changes || current) confirm('transactions', tx, res.changes);
      else reject(tx, '同步标识冲突', 'transactions');
    } catch {
      reject(record, '交易保存失败', 'transactions');
    }
  }
  const failedItems = new Set();
  for (const record of items) {
    try {
      const item = {
        ...record,
        category_id: resolve('itemCategories', record?.category_id, record?.category_sync_id),
      };
      failedItems.add(item.sync_id);
      const error = validateVersion(item) || validateItem(item, req.userId);
      if (error) { reject(item, error, 'items'); continue; }
      const current = findItem.get(req.userId, item.sync_id);
      if (!matchesIdentity(item, current)) { reject(item, '物品标识不匹配', 'items'); continue; }
      const res = upsertItem.run(
        req.userId, item.sync_id, item.category_id, item.name, Number(item.quantity) || 0,
        item.unit || '个', item.location ?? '', item.expire_date || null, Number(item.threshold) || 0,
        item.note ?? '', item.is_deleted ? 1 : 0, item.created_at || received, item.updated_at || current?.updated_at || received, received
      );
      if (res.changes || current) confirm('items', item, res.changes);
      else { reject(item, '同步标识冲突', 'items'); continue; }
      failedItems.delete(item.sync_id);
    } catch {
      reject(record, '物品保存失败', 'items');
    }
  }
  const parentFields = 'SELECT id, sync_id, is_deleted, updated_at FROM items WHERE user_id = ? AND ';
  const byKey = db.prepare(parentFields + 'sync_id = ?');
  const byId = db.prepare(parentFields + 'id = ?');
  for (const chk of itemChecks) {
    try {
      const error = validateVersion(chk);
      if (error || !validDay(chk.date) || !validQuantity(chk.quantity) || typeof (chk.note ?? '') !== 'string') {
        reject(chk, error || '请检查盘点日期和数量', 'itemChecks');
        continue;
      }
      const parent = chk.item_sync_id != null
        ? validSyncId(chk.item_sync_id) && byKey.get(req.userId, chk.item_sync_id)
        : validId(chk.item_id) && byId.get(req.userId, chk.item_id);
      if (!parent || failedItems.has(parent.sync_id) || (validId(chk.item_id) && parent.id !== chk.item_id)
          || (parent.is_deleted && (!chk.created_at || chk.created_at > parent.updated_at))) {
        reject(chk, '请先同步对应物品', 'itemChecks');
        continue;
      }
      const res = insertCheck.run(
        req.userId, chk.sync_id, parent.id, chk.date, chk.quantity, chk.note ?? '', chk.created_at || received, received
      );
      if (res.changes || db.prepare('SELECT 1 FROM item_checks WHERE user_id = ? AND sync_id = ? AND item_id = ? AND date = ? AND quantity = ? AND note = ?')
        .get(req.userId, chk.sync_id, parent.id, chk.date, chk.quantity, chk.note ?? '')) {
        confirm('itemChecks', chk, res.changes);
      } else reject(chk, '同步标识冲突', 'itemChecks');
    } catch {
      reject(chk, '盘点记录保存失败', 'itemChecks');
    }
  }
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
  if (!validName(name) || !validName(icon) || !validColor(color)) return reply.code(400).send({ code: 400, msg: '请检查分类名、图标和颜色' });
  const ts = nowISO();
  try {
    const res = db.prepare(
      'INSERT INTO item_categories (user_id, name, icon, color, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)'
    ).run(req.userId, name.trim(), icon, color, ts, ts);
    return ok({ id: Number(res.lastInsertRowid) });
  } catch {
    return reply.code(400).send({ code: 400, msg: '同名分类已存在' });
  }
});

fastify.delete('/api/item-categories/:id', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const used = db.prepare('SELECT COUNT(*) AS c FROM items WHERE category_id = ? AND user_id = ? AND is_deleted = 0').get(req.params.id, req.userId).c;
  if (used > 0) return reply.code(400).send({ code: 400, msg: '该分类下有物品，无法删除' });
  db.prepare('UPDATE item_categories SET is_deleted = 1, updated_at = ? WHERE id = ? AND user_id = ?')
    .run(nowISO(), req.params.id, req.userId);
  return ok();
});

// ==================== 物品 ====================
const ITEM_FIELDS = 'i.id, i.sync_id, i.category_id, i.name, i.quantity, i.unit, i.location, i.expire_date, i.threshold, i.note, i.created_at, i.updated_at, c.name AS category_name, c.icon AS category_icon, c.color AS category_color';

function validateItem(body, userId) {
  const { category_id, name, quantity, unit = '个', location = '', expire_date, threshold } = body || {};
  if (typeof name !== 'string' || !name.trim()) return '物品名不能为空';
  if (!validQuantity(quantity)) return '数量必须是非负数';
  if (!validId(category_id)) return '请选择物品分类';
  if (body.sync_id != null && !validSyncId(body.sync_id)) return '同步标识错误';
  if ([unit, location, body.note ?? ''].some(field => typeof field !== 'string')) return '请检查物品信息';
  const cat = db.prepare('SELECT id FROM item_categories WHERE id = ? AND user_id = ? AND is_deleted = 0').get(category_id, userId);
  if (!cat) return '物品分类不存在';
  if (expire_date && !validDay(expire_date)) return '请填写有效的保质期日期';
  if (threshold != null && !validQuantity(threshold)) return '阈值必须是非负数';
  return null;
}

fastify.get('/api/items', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const { category_id, q, expire } = req.query;
  if ((q != null && (typeof q !== 'string' || q.length > 100)) ||
      (category_id && category_id !== '0' && !validId(Number(category_id))) ||
      (expire && !['expired', 'expiring', 'low'].includes(expire))) {
    return reply.code(400).send({ code: 400, msg: '请检查库存筛选条件' });
  }
  const where = ['i.user_id = ?', 'i.is_deleted = 0'];
  const params = [req.userId];
  if (Number(category_id)) { where.push('i.category_id = ?'); params.push(Number(category_id)); }
  if (q) {
    where.push(`(instr(lower(i.name), lower(?)) OR instr(lower(i.location), lower(?)) OR instr(lower(i.note), lower(?)))`);
    params.push(q, q, q);
  }
  const today = dayInShanghai();
  if (expire === 'expiring') { where.push("i.expire_date BETWEEN ? AND date(?, '+30 day')"); params.push(today, today); }
  if (expire === 'expired') { where.push("i.expire_date < ?"); params.push(today); }
  if (expire === 'low') { where.push('(i.threshold > 0 AND i.quantity <= i.threshold)'); }
  const rows = db.prepare(`SELECT ${ITEM_FIELDS} FROM items i
    JOIN item_categories c ON c.id = i.category_id AND c.user_id = i.user_id
    WHERE ${where.join(' AND ')} ORDER BY i.expire_date IS NULL, i.name`).all(...params);
  return ok(rows);
});

fastify.post('/api/items', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const err = validateItem(req.body, req.userId);
  if (err) return reply.code(400).send({ code: 400, msg: err });
  const { category_id, name, quantity, unit = '个', location = '', expire_date = null, threshold = 0, note = '' } = req.body;
  const sync_id = req.body.sync_id ?? randomUUID();
  const ts = nowISO();
  const res = db.prepare(`
    INSERT INTO items (user_id, sync_id, category_id, name, quantity, unit, location, expire_date, threshold, note, created_at, updated_at)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(sync_id) DO NOTHING
  `).run(req.userId, sync_id, category_id, name.trim(), quantity, unit, location,
    expire_date || null, threshold ?? 0, note || '', ts, ts);
  if (res.changes) return ok({ id: Number(res.lastInsertRowid) });
  const row = db.prepare('SELECT * FROM items WHERE sync_id = ? AND user_id = ?').get(sync_id, req.userId);
  return duplicate(reply, row, {
    category_id, name: name.trim(), quantity, unit, location,
    expire_date: expire_date || null, threshold: threshold ?? 0, note: note || '',
  });
});

fastify.put('/api/items/:id', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const row = db.prepare('SELECT * FROM items WHERE id = ? AND user_id = ? AND is_deleted = 0').get(req.params.id, req.userId);
  if (!row) return reply.code(404).send({ code: 404, msg: '物品不存在' });
  if (!checkVersion(req, reply, row)) return;
  const body = { ...row, ...(req.body || {}) };
  const err = validateItem(body, req.userId);
  if (err) return reply.code(400).send({ code: 400, msg: err });
  const received = nowISO();
  db.prepare(`
    UPDATE items SET category_id = ?, name = ?, quantity = ?, unit = ?, location = ?,
      expire_date = ?, threshold = ?, note = ?, updated_at = ?, received_at = ? WHERE id = ?
  `).run(body.category_id, body.name.trim(), Number(body.quantity) || 0, body.unit || '个',
    body.location ?? '', body.expire_date || null, Number(body.threshold) || 0, body.note ?? '',
    nextUpdate(row.updated_at, received), received, row.id);
  return ok();
});

// ==================== 盘点 ====================
// 记录一次盘点：更新物品当前数量 + 写入盘点历史
fastify.post('/api/items/:id/check', { preHandler: [fastify.authenticate] }, async (req, reply) => {
  const row = db.prepare('SELECT * FROM items WHERE id = ? AND user_id = ? AND is_deleted = 0').get(req.params.id, req.userId);
  if (!row) return reply.code(404).send({ code: 404, msg: '物品不存在' });
  const { quantity, date = dayInShanghai(), note = '' } = req.body || {};
  const syncId = req.body?.sync_id ?? randomUUID();
  if (!validQuantity(quantity) || !validDay(date) || !validSyncId(syncId) || typeof note !== 'string') {
    return reply.code(400).send({ code: 400, msg: '请检查盘点数量、日期和备注' });
  }

  const ts = nowISO();
  db.exec('BEGIN IMMEDIATE');
  try {
    const res = db.prepare(`
      INSERT INTO item_checks (user_id, sync_id, item_id, date, quantity, note, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(sync_id) DO NOTHING
    `).run(req.userId, syncId, row.id, date, quantity, note, ts);
    if (!res.changes) {
      db.exec('ROLLBACK');
      const check = db.prepare('SELECT * FROM item_checks WHERE sync_id = ? AND user_id = ? AND item_id = ?')
        .get(syncId, req.userId, row.id);
      return duplicate(reply, check, { quantity, date, note }, 'checkId');
    }
    if (!checkVersion(req, reply, row)) {
      db.exec('ROLLBACK');
      return;
    }
    db.prepare('UPDATE items SET quantity = ?, updated_at = ?, received_at = ? WHERE id = ?')
      .run(quantity, nextUpdate(row.updated_at, ts), ts, row.id);
    db.exec('COMMIT');
    return ok({ checkId: Number(res.lastInsertRowid) });
  } catch (error) {
    db.exec('ROLLBACK');
    throw error;
  }
});

fastify.get('/api/items/:id/checks', { preHandler: [fastify.authenticate] }, async (req) => {
  const rows = db.prepare('SELECT * FROM item_checks WHERE item_id = ? AND user_id = ? ORDER BY date DESC, created_at DESC, sync_id DESC LIMIT 50')
    .all(req.params.id, req.userId);
  return ok(rows);
});

// ==================== 库存统计 ====================
// 返回临期(30天内)/已过期/低库存三个列表，供首页提醒
fastify.get('/api/inventory/summary', { preHandler: [fastify.authenticate] }, async (req) => {
  const base = `FROM items i WHERE i.user_id = ? AND i.is_deleted = 0`;
  const today = dayInShanghai();
  const dated = db.prepare(`SELECT i.id, i.name, i.quantity, i.unit, i.expire_date,
    CAST(julianday(i.expire_date) - julianday(?) AS INTEGER) AS days
    ${base} AND i.expire_date <= date(?, '+30 day') ORDER BY i.expire_date`).all(today, req.userId, today);
  const lowStock = db.prepare(`SELECT i.id, i.name, i.quantity, i.unit, i.threshold ${base} AND i.threshold > 0 AND i.quantity <= i.threshold`).all(req.userId);
  const total = db.prepare(`SELECT COUNT(*) AS c ${base}`).get(req.userId).c;
  return ok({
    total,
    expired: dated.filter(row => row.days < 0).map(row => ({ ...row, days: -row.days })),
    expiring: dated.filter(row => row.days != null && row.days >= 0),
    lowStock,
  });
});

// ==================== 启动 ====================
}
module.exports = async function buildServer() {
  await main();
  return fastify;
};
if (require.main === module) {
  main().then(() => fastify.listen({ port: Number(PORT), host: process.env.HOST || '127.0.0.1' })).then(() => {
    console.log(`✅ LifeCost 后端已启动: http://localhost:${PORT}`);
  });
}
