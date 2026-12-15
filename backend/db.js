// db.js - SQLite 数据库层（Node 24 内置 node:sqlite，零原生依赖）
const { DatabaseSync } = require('node:sqlite');
const fs = require('node:fs');
const path = require('node:path');

// 数据目录：默认项目内 data/，生产可用 LIFECOST_DATA_DIR 指到独立位置
const DATA_DIR = process.env.LIFECOST_DATA_DIR || path.join(__dirname, 'data');
if (!fs.existsSync(DATA_DIR)) fs.mkdirSync(DATA_DIR, { recursive: true });

const db = new DatabaseSync(path.join(DATA_DIR, 'lifecost.db'));
db.exec('PRAGMA journal_mode = WAL;');
db.exec('PRAGMA foreign_keys = ON;');

function nowISO() {
  return new Date().toISOString();
}

function nextUpdate(previous, received = nowISO()) {
  const time = Date.parse(previous);
  return time >= Date.parse(received) ? new Date(time + 1).toISOString() : received;
}

function initSchema() {
  db.exec(`
    CREATE TABLE IF NOT EXISTS users (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      email TEXT UNIQUE NOT NULL,
      password TEXT NOT NULL,
      is_admin INTEGER NOT NULL DEFAULT 0 CHECK (is_admin IN (0, 1)),
      created_at TEXT NOT NULL
    );

    CREATE TABLE IF NOT EXISTS accounts (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      user_id INTEGER NOT NULL REFERENCES users(id),
      name TEXT NOT NULL,
      type TEXT DEFAULT 'cash',
      initial_balance REAL DEFAULT 0,
      is_deleted INTEGER DEFAULT 0,
      created_at TEXT NOT NULL,
      updated_at TEXT NOT NULL,
      UNIQUE(user_id, name)
    );

    CREATE TABLE IF NOT EXISTS categories (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      user_id INTEGER NOT NULL REFERENCES users(id),
      name TEXT NOT NULL,
      type TEXT NOT NULL,
      color TEXT DEFAULT '#64748b',
      is_deleted INTEGER DEFAULT 0,
      created_at TEXT NOT NULL,
      updated_at TEXT NOT NULL,
      UNIQUE(user_id, name, type)
    );

    CREATE TABLE IF NOT EXISTS transactions (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      user_id INTEGER NOT NULL REFERENCES users(id),
      sync_id TEXT UNIQUE,
      account_id INTEGER NOT NULL REFERENCES accounts(id),
      category_id INTEGER NOT NULL REFERENCES categories(id),
      type TEXT NOT NULL,
      amount REAL NOT NULL,
      description TEXT,
      date TEXT NOT NULL,
      is_deleted INTEGER DEFAULT 0,
      created_at TEXT NOT NULL,
      updated_at TEXT NOT NULL
    );

    CREATE TABLE IF NOT EXISTS settings (
      key TEXT PRIMARY KEY,
      value TEXT NOT NULL
    );

    CREATE TABLE IF NOT EXISTS budgets (
      user_id INTEGER NOT NULL REFERENCES users(id),
      month TEXT NOT NULL,
      amount_cents INTEGER NOT NULL CHECK(amount_cents > 0),
      updated_at TEXT NOT NULL,
      PRIMARY KEY(user_id, month)
    );

    CREATE TABLE IF NOT EXISTS qr_sessions (
      id TEXT PRIMARY KEY,
      claim_hash TEXT NOT NULL,
      verification_code TEXT NOT NULL,
      browser TEXT NOT NULL,
      status TEXT NOT NULL DEFAULT 'waiting',
      user_id INTEGER REFERENCES users(id),
      expires_at INTEGER NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_qr_expiry ON qr_sessions(expires_at);

    -- 家庭物品库存：物品分类
    CREATE TABLE IF NOT EXISTS item_categories (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      user_id INTEGER NOT NULL REFERENCES users(id),
      name TEXT NOT NULL,
      icon TEXT DEFAULT '📦',
      color TEXT DEFAULT '#64748b',
      is_deleted INTEGER DEFAULT 0,
      created_at TEXT NOT NULL,
      updated_at TEXT NOT NULL,
      UNIQUE(user_id, name)
    );

    -- 物品：name/quantity/unit/location/expire_date/threshold/note
    CREATE TABLE IF NOT EXISTS items (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      user_id INTEGER NOT NULL REFERENCES users(id),
      sync_id TEXT UNIQUE,
      category_id INTEGER NOT NULL REFERENCES item_categories(id),
      name TEXT NOT NULL,
      quantity REAL NOT NULL DEFAULT 1,
      unit TEXT DEFAULT '个',
      location TEXT DEFAULT '',
      expire_date TEXT,                -- 保质期到期日 YYYY-MM-DD，可空
      threshold REAL DEFAULT 0,        -- 低库存预警阈值，0=不预警
      note TEXT DEFAULT '',
      is_deleted INTEGER DEFAULT 0,
      created_at TEXT NOT NULL,
      updated_at TEXT NOT NULL
    );

    -- 盘点记录（insert-only，按 sync_id 去重同步，不做 LWW）
    CREATE TABLE IF NOT EXISTS item_checks (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      user_id INTEGER NOT NULL REFERENCES users(id),
      sync_id TEXT UNIQUE,
      item_id INTEGER NOT NULL REFERENCES items(id),
      date TEXT NOT NULL,              -- 盘点日期
      quantity REAL NOT NULL,          -- 实际盘点数量
      note TEXT DEFAULT '',
      created_at TEXT NOT NULL
    );

    CREATE INDEX IF NOT EXISTS idx_items_user ON items(user_id);
    CREATE INDEX IF NOT EXISTS idx_item_checks_item ON item_checks(item_id);
    CREATE INDEX IF NOT EXISTS idx_item_checks_user ON item_checks(user_id, date);

    CREATE INDEX IF NOT EXISTS idx_transactions_user_date ON transactions(user_id, date);
    CREATE INDEX IF NOT EXISTS idx_transactions_trash ON transactions(user_id, updated_at DESC) WHERE is_deleted = 1;
    CREATE INDEX IF NOT EXISTS idx_items_trash ON items(user_id, updated_at DESC) WHERE is_deleted = 1;
    CREATE INDEX IF NOT EXISTS idx_accounts_user ON accounts(user_id);
    CREATE INDEX IF NOT EXISTS idx_categories_user ON categories(user_id);
  `);
  if (!db.prepare('PRAGMA table_info(users)').all().some(column => column.name === 'is_admin')) {
    db.exec('ALTER TABLE users ADD COLUMN is_admin INTEGER NOT NULL DEFAULT 0 CHECK (is_admin IN (0, 1))');
  }
  for (const table of ['transactions', 'items', 'item_checks']) {
    if (!db.prepare(`PRAGMA table_info(${table})`).all().some(column => column.name === 'received_at')) {
      db.exec(`ALTER TABLE ${table} ADD COLUMN received_at TEXT`);
    }
    db.exec(`UPDATE ${table} SET sync_id = 'legacy-' || lower(hex(randomblob(16))) WHERE sync_id IS NULL OR sync_id = ''`);
  }
}

// 注册时创建默认账户和分类
const DEFAULT_ACCOUNTS = [
  { name: '现金', type: 'cash' },
  { name: '微信', type: 'wechat' },
  { name: '支付宝', type: 'alipay' },
  { name: '银行卡', type: 'card' },
];

const DEFAULT_CATEGORIES = [
  { name: '餐饮', type: 'expense', color: '#f97316' },
  { name: '交通', type: 'expense', color: '#3b82f6' },
  { name: '购物', type: 'expense', color: '#ec4899' },
  { name: '娱乐', type: 'expense', color: '#a855f7' },
  { name: '医疗', type: 'expense', color: '#ef4444' },
  { name: '住房', type: 'expense', color: '#14b8a6' },
  { name: '水电', type: 'expense', color: '#06b6d4' },
  { name: '通讯', type: 'expense', color: '#8b5cf6' },
  { name: '教育', type: 'expense', color: '#eab308' },
  { name: '其他支出', type: 'expense', color: '#64748b' },
  { name: '工资', type: 'income', color: '#22c55e' },
  { name: '奖金', type: 'income', color: '#10b981' },
  { name: '红包', type: 'income', color: '#f43f5e' },
  { name: '投资', type: 'income', color: '#0ea5e9' },
  { name: '兼职', type: 'income', color: '#84cc16' },
  { name: '其他收入', type: 'income', color: '#64748b' },
];

const DEFAULT_ITEM_CATEGORIES = [
  { name: '食品饮料', icon: '🥫', color: '#f97316' },
  { name: '日用清洁', icon: '🧴', color: '#06b6d4' },
  { name: '生鲜蔬果', icon: '🥬', color: '#22c55e' },
  { name: '药品医疗', icon: '💊', color: '#ef4444' },
  { name: '电子数码', icon: '📱', color: '#3b82f6' },
  { name: '文具书籍', icon: '📚', color: '#8b5cf6' },
  { name: '衣物被服', icon: '👕', color: '#ec4899' },
  { name: '工具杂物', icon: '🛠️', color: '#64748b' },
  { name: '其他物品', icon: '📦', color: '#eab308' },
];

function ensureUserDefaults(userId) {
  const ts = nowISO();
  const insertAccount = db.prepare(
    'INSERT OR IGNORE INTO accounts (user_id, name, type, initial_balance, created_at, updated_at) VALUES (?, ?, ?, 0, ?, ?)'
  );
  for (const a of DEFAULT_ACCOUNTS) insertAccount.run(userId, a.name, a.type, ts, ts);

  const insertCategory = db.prepare(
    'INSERT OR IGNORE INTO categories (user_id, name, type, color, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)'
  );
  for (const c of DEFAULT_CATEGORIES) insertCategory.run(userId, c.name, c.type, c.color, ts, ts);

  const insertItemCategory = db.prepare(
    'INSERT OR IGNORE INTO item_categories (user_id, name, icon, color, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)'
  );
  for (const c of DEFAULT_ITEM_CATEGORIES) insertItemCategory.run(userId, c.name, c.icon, c.color, ts, ts);
}

initSchema();

// 老用户回填：库存功能上线前注册的用户没有默认物品分类，启动时补齐
{
  const existing = db.prepare('SELECT id FROM users').all();
  if (existing.length > 0) {
    const ins = db.prepare(
      'INSERT OR IGNORE INTO item_categories (user_id, name, icon, color, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)'
    );
    const ts = nowISO();
    for (const u of existing) {
      for (const c of DEFAULT_ITEM_CATEGORIES) {
        ins.run(u.id, c.name, c.icon, c.color, ts, ts);
      }
    }
    console.log(`已为 ${existing.length} 个用户回填默认物品分类`);
  }
}

// settings 表读写（注册开关等运行时配置，优先级高于 .env）
function getSetting(key) {
  const row = db.prepare('SELECT value FROM settings WHERE key = ?').get(key);
  return row ? row.value : null;
}

function setSetting(key, value) {
  db.prepare(
    'INSERT INTO settings (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value'
  ).run(key, value);
}

module.exports = { db, nowISO, nextUpdate, ensureUserDefaults, getSetting, setSetting };
