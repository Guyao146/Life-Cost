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
    for (const { table } of Object.values(definitions)) {
      if (!db.prepare(`PRAGMA table_info(${table})`).all().some(column => column.name === 'sync_id')) {
        db.exec(`ALTER TABLE ${table} ADD COLUMN sync_id TEXT`);
      }
      db.exec(`CREATE UNIQUE INDEX IF NOT EXISTS idx_${table}_sync_id ON ${table}(sync_id)`);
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

function pushMetadata(db, userId, batch, received, results, rules, reject) {
  const byKind = {};
  results.mappings = [];
  for (const [kind, { table, fields }] of Object.entries(definitions)) {
    const records = batch[kind];
    const byKey = new Map();
    const byId = new Map();
    byKind[kind] = { byKey, byId };
    if (!records.length) continue;
    ensureSchema(db);
    const lookup = db.prepare(`SELECT * FROM ${table} WHERE user_id = ? AND sync_id = ?`);
    const insert = db.prepare(`
      INSERT INTO ${table} (user_id, sync_id, ${fields.join(', ')}, created_at, updated_at)
      VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
    `);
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
      const saved = insert.run(userId, key, ...values, record.created_at || received, received);
      const row = lookup.get(userId, key);
      if (!row || row.is_deleted || (record.created_at && record.created_at !== row.created_at) ||
          fields.some((field, index) => row[field] !== values[index])) {
        reject(record, '同名记录或同步标识冲突', kind);
        continue;
      }
      if (saved.changes) results.accepted++;
      else results.conflicts++;
      if (!byKey.has(key)) results.mappings.push({ kind, sync_id: key, id: row.id });
      byKey.set(key, row.id);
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
