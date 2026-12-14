const { nextUpdate } = require('./db');

const definitions = {
  accounts: { table: 'accounts', fields: ['name', 'type', 'initial_balance'] },
  categories: { table: 'categories', fields: ['name', 'type', 'color'] },
  itemCategories: { table: 'item_categories', fields: ['name', 'icon', 'color'] },
};
const initialized = new WeakSet();

function ensureSchema(db) {
  if (initialized.has(db)) return;
  db.exec('BEGIN IMMEDIATE');
  try {
    // updated_at 供增量拉取使用。单独保存手机的版本，避免比较两台设备的时钟。
    db.exec(`CREATE TABLE IF NOT EXISTS metadata_retry_versions (
      table_name TEXT NOT NULL, row_id INTEGER NOT NULL,
      local_id INTEGER NOT NULL, client_updated_at TEXT NOT NULL,
      PRIMARY KEY (table_name, row_id)
    ) WITHOUT ROWID`);
    for (const { table } of Object.values(definitions)) {
      if (!db.prepare(`PRAGMA table_info(${table})`).all().some(column => column.name === 'sync_id')) {
        db.exec(`ALTER TABLE ${table} ADD COLUMN sync_id TEXT`);
      }
      db.exec(`CREATE UNIQUE INDEX IF NOT EXISTS idx_${table}_sync_id ON ${table}(sync_id)`);
      // 网页等其他路径的编辑会终止改名重试。只有本模块在同一事务中写回新版本。
      db.exec(`CREATE TRIGGER IF NOT EXISTS invalidate_${table}_retry AFTER UPDATE ON ${table}
        BEGIN
          DELETE FROM metadata_retry_versions WHERE table_name = '${table}' AND row_id = OLD.id;
        END`);
    }
    db.exec('COMMIT');
    initialized.add(db);
  } catch (error) {
    db.exec('ROLLBACK');
    throw error;
  }
}

function valuesFor(kind, record, { validName, validColor, validBalance }) {
  if (!validName(record.name)) return null;
  const name = record.name.trim();
  if (kind === 'accounts') {
    const { type = 'cash', initial_balance = 0 } = record;
    if (!validName(type) || !validBalance(initial_balance)) return null;
    return [name, type, initial_balance];
  }
  const { color = '#64748b', icon = '📦' } = record;
  if (!validColor(color)) return null;
  if (kind === 'categories') {
    return ['income', 'expense'].includes(record.type) ? [name, record.type, color] : null;
  }
  return validName(icon) ? [name, icon, color] : null;
}

function metadataWriter(db, userId, { table, fields }, received) {
  const lookup = db.prepare(`
    SELECT m.*, v.local_id, v.client_updated_at FROM ${table} m
    LEFT JOIN metadata_retry_versions v ON v.table_name = '${table}' AND v.row_id = m.id
    WHERE m.user_id = ? AND m.sync_id = ?
  `);
  const insert = db.prepare(`
    INSERT INTO ${table} (user_id, sync_id, ${fields.join(', ')}, created_at, updated_at)
    VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING id
  `);
  const rename = db.prepare(`
    UPDATE OR IGNORE ${table} SET name = ?, updated_at = ?
    WHERE id = ? AND user_id = ? AND sync_id = ? AND is_deleted = 0
  `);
  const remember = db.prepare(`
    INSERT INTO metadata_retry_versions (table_name, row_id, local_id, client_updated_at)
    VALUES (?, ?, ?, ?) ON CONFLICT(table_name, row_id) DO UPDATE SET client_updated_at = excluded.client_updated_at
  `);

  return function save(record, values) {
    const { id, sync_id, created_at, updated_at } = record;
    const row = lookup.get(userId, sync_id);
    // 只为带原始创建时间、明确版本和负临时 ID 的手机新增记录开放改名。
    const pending = id < 0 && created_at != null && updated_at != null && updated_at >= created_at;
    if (!row) {
      const saved = insert.get(userId, sync_id, ...values, created_at || received, received);
      if (!saved) return null;
      if (pending) remember.run(table, saved.id, id, updated_at);
      return { id: saved.id, changed: true };
    }
    if (row.is_deleted || (created_at && created_at !== row.created_at) ||
        (row.client_updated_at && updated_at < row.client_updated_at) ||
        fields.some((field, index) => field !== 'name' && row[field] !== values[index])) return null;

    const changed = row.name !== values[0];
    if (pending && id === row.local_id && updated_at > row.client_updated_at) {
      if (changed && !rename.run(values[0], nextUpdate(row.updated_at, received), row.id, userId, sync_id).changes) {
        return null; // 名称已占用，不能认领该行或推进版本。
      }
      // 即使手机改回了原名，也要挡住乱序到达的中间版本。
      remember.run(table, row.id, id, updated_at);
    } else if (changed) {
      return null;
    }
    return { id: row.id, changed };
  };
}

function pushMetadata(db, userId, batch, received, results, rules, reject) {
  const byKind = {};
  results.mappings = [];
  function processKind(kind) {
    const records = batch[kind];
    const { byKey, byId } = byKind[kind];
    const save = metadataWriter(db, userId, definitions[kind], received);
    for (const record of records) {
      const error = rules.validateVersion(record);
      if (Number.isSafeInteger(record?.id) && record.id !== 0) {
        const ambiguous = byId.has(record.id) && byId.get(record.id) !== record.sync_id;
        byId.set(record.id, ambiguous ? null : record.sync_id);
      }
      if (error || record.is_deleted || record.sync_id.startsWith('server:')) {
        reject(record, error || '只支持新增账户和分类', kind);
        continue;
      }
      const key = record.sync_id;
      const values = valuesFor(kind, record, rules);
      if (!values || (record.id != null && !Number.isSafeInteger(record.id))) {
        reject(record, '账户或分类信息无效', kind);
        continue;
      }
      const saved = save(record, values);
      if (!saved) {
        reject(record, '同名记录或同步标识冲突', kind);
        continue;
      }
      if (saved.changed) results.accepted++;
      else results.conflicts++;
      if (!byKey.has(key)) results.mappings.push({ kind, sync_id: key, id: saved.id });
      byKey.set(key, saved.id);
    }
  }
  const kinds = Object.keys(definitions);
  for (const kind of kinds) byKind[kind] = { byKey: new Map(), byId: new Map() };
  const pending = kinds.filter(kind => batch[kind].length);
  if (pending.length) {
    ensureSchema(db);
    db.exec('BEGIN IMMEDIATE');
    try {
      for (const kind of pending) processKind(kind);
      db.exec('COMMIT');
    } catch (error) {
      db.exec('ROLLBACK');
      throw error;
    }
  }
  for (const error of results.errors) {
    byKind[error.kind]?.byKey.delete(error.sync_id);
  }
  results.mappings = results.mappings.filter(entry => byKind[entry.kind].byKey.has(entry.sync_id));

  return function resolve(kind, id, key) {
    const { byKey, byId } = byKind[kind];
    if (key != null) {
      if (byId.has(id) && byId.get(id) !== key) return null;
      return byKey.get(key) ?? null;
    }
    if (byId.has(id)) return id < 0 ? byKey.get(byId.get(id)) ?? null : null;
    return id;
  };
}

module.exports = pushMetadata;
