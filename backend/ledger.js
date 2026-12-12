const { db, nowISO, nextUpdate } = require('./db');

const txTables = `FROM transactions t
  JOIN accounts a ON a.id = t.account_id AND a.user_id = t.user_id
  JOIN categories c ON c.id = t.category_id AND c.user_id = t.user_id`;
const totalsSql = `COUNT(*) AS count,
  TOTAL(CASE WHEN t.type = 'income' THEN ROUND(t.amount * 100) END) AS income,
  TOTAL(CASE WHEN t.type = 'expense' THEN ROUND(t.amount * 100) END) AS expense`;

function summary(row) {
  return { income: row.income / 100, expense: row.expense / 100,
    net: (row.income - row.expense) / 100, count: row.count };
}

function csvCell(value) {
  let text = String(value ?? '').replaceAll('\0', '');
  if (/^[\s\u0000-\u001f]*[=+\-@＝＋－＠]/u.test(text) || /^[\r\n\t]/.test(text)) text = "'" + text;
  return '"' + text.replaceAll('"', '""') + '"';
}

function exportCsv(rows) {
  const lines = ['\ufeff日期,收支,金额,账户,分类,备注'];
  for (const row of rows) {
    lines.push([csvCell(row.date), row.type === 'income' ? '收入' : '支出', row.amount.toFixed(2),
      csvCell(row.account_name), csvCell(row.category_name), csvCell(row.description)].join(','));
  }
  return lines.join('\r\n') + '\r\n';
}

function monthlyReport(userId, month) {
  const months = Array.from({ length: 6 }, (_, index) => {
    const date = new Date(month + '-01T00:00:00Z');
    date.setUTCMonth(date.getUTCMonth() - 5 + index);
    return date.toISOString().slice(0, 7);
  });
  const rows = db.prepare(`SELECT substr(t.date, 1, 7) AS month, ${totalsSql}
    FROM transactions t WHERE t.user_id = ? AND t.is_deleted = 0
    AND t.date BETWEEN ? AND ? GROUP BY substr(t.date, 1, 7)`).all(userId, months[0] + '-01', month + '-31');
  const trend = months.map(period => ({
    month: period, ...summary(rows.find(row => row.month === period) || { income: 0, expense: 0, count: 0 }),
  }));
  const limit = db.prepare('SELECT amount_cents FROM budgets WHERE user_id = ? AND month = ?').get(userId, month);
  const expense = rows.find(row => row.month === month)?.expense ?? 0;
  const amount = limit?.amount_cents;
  const status = !amount ? 'unset' : expense > amount ? 'over' : expense === amount ? 'reached'
    : expense >= amount * 0.8 ? 'warning' : 'normal';
  return { month, amount: amount ? amount / 100 : null, expense: expense / 100,
    remaining: amount ? (amount - expense) / 100 : null, status, trend };
}

module.exports = function registerLedger(fastify, { ok, validDay, validId, checkVersion, TX_FIELDS }) {
  const auth = { preHandler: [fastify.authenticate] };
  const invalid = (reply, msg) => reply.code(400).send({ code: 400, msg });
  const validMonth = month => /^[1-9]\d{3}-(0[1-9]|1[0-2])$/.test(month);

  async function transactions(req, reply, download) {
    const { start, end, account_id, category_id, type, q = '', limit = 500, offset = 0 } = req.query;
    if ((start && !validDay(start)) || (end && !validDay(end)) || (start && end && start > end)) {
      return invalid(reply, '请检查日期范围');
    }
    if (!validId(Number(limit)) || Number(limit) > 1000 || !Number.isSafeInteger(Number(offset)) || Number(offset) < 0) {
      return invalid(reply, '分页参数错误');
    }
    if (typeof q !== 'string' || q.length > 100 || (type && !['income', 'expense'].includes(type))
        || [account_id, category_id].some(id => id && id !== '0' && !validId(Number(id)))) {
      return invalid(reply, '请检查筛选条件');
    }
    const where = ['t.user_id = ?', 't.is_deleted = 0'];
    const params = [req.userId];
    if (start) { where.push('t.date >= ?'); params.push(start); }
    if (end) { where.push('t.date <= ?'); params.push(end); }
    if (Number(account_id)) { where.push('t.account_id = ?'); params.push(Number(account_id)); }
    if (Number(category_id)) { where.push('t.category_id = ?'); params.push(Number(category_id)); }
    if (type) { where.push('t.type = ?'); params.push(type); }
    if (q.trim()) {
      where.push('(instr(lower(t.description), lower(?)) OR instr(lower(a.name), lower(?)) OR instr(lower(c.name), lower(?)))');
      params.push(q.trim(), q.trim(), q.trim());
    }
    const source = `${txTables} WHERE ${where.join(' AND ')}`;
    const sql = `SELECT ${TX_FIELDS} ${source} ORDER BY t.date DESC, t.id DESC`;
    if (download) {
      return reply.type('text/csv; charset=utf-8').header('Content-Disposition', 'attachment; filename="LifeCost.csv"')
        .send(exportCsv(db.prepare(sql).iterate(...params)));
    }
    const list = db.prepare(sql + ' LIMIT ? OFFSET ?').all(...params, Number(limit), Number(offset));
    const totals = db.prepare(`SELECT ${totalsSql} ${source}`).get(...params);
    return ok({ list, total: totals.count, summary: summary(totals) });
  }
  fastify.get('/api/transactions', auth, (req, reply) => transactions(req, reply, false));
  fastify.get('/api/export/transactions.csv', auth, (req, reply) => transactions(req, reply, true));

  fastify.get('/api/export/ledger.json', auth, async (req, reply) => {
    const data = { format: 'lifecost-ledger', version: 1, exportedAt: nowISO() };
    const columns = {
      accounts: 'id, name, type, initial_balance, is_deleted, created_at, updated_at',
      categories: 'id, name, type, color, is_deleted, created_at, updated_at',
      transactions: 'id, sync_id, account_id, category_id, type, amount, description, date, is_deleted, created_at, updated_at',
      item_categories: 'id, name, icon, color, is_deleted, created_at, updated_at',
      items: 'id, sync_id, category_id, name, quantity, unit, location, expire_date, threshold, note, is_deleted, created_at, updated_at',
      item_checks: 'id, sync_id, item_id, date, quantity, note, created_at',
      budgets: 'month, amount_cents, updated_at',
    };
    for (const [table, fields] of Object.entries(columns)) {
      data[table] = db.prepare(`SELECT ${fields} FROM ${table} WHERE user_id = ? ORDER BY 1`).all(req.userId);
    }
    return reply.header('Content-Disposition', 'attachment; filename="LifeCost.json"').send(data);
  });

  fastify.get('/api/budgets/:month', auth, async (req, reply) => {
    if (!validMonth(req.params.month)) return invalid(reply, '请使用 YYYY-MM 格式的月份');
    return ok(monthlyReport(req.userId, req.params.month));
  });
  fastify.put('/api/budgets/:month', auth, async (req, reply) => {
    const { month } = req.params;
    const amount = req.body?.amount;
    if (!validMonth(month)) return invalid(reply, '请使用 YYYY-MM 格式的月份');
    if (amount === null) {
      db.prepare('DELETE FROM budgets WHERE user_id = ? AND month = ?').run(req.userId, month);
    } else {
      const cents = Math.round(amount * 100);
      if (!Number.isSafeInteger(cents) || cents <= 0 || cents / 100 !== amount) {
        return invalid(reply, '预算须为正数，最多两位小数');
      }
      db.prepare(`INSERT INTO budgets (user_id, month, amount_cents, updated_at) VALUES (?, ?, ?, ?)
        ON CONFLICT(user_id, month) DO UPDATE SET amount_cents = excluded.amount_cents, updated_at = excluded.updated_at`)
        .run(req.userId, month, cents, nowISO());
    }
    return ok(monthlyReport(req.userId, month));
  });

  fastify.get('/api/trash', auth, async (req, reply) => {
    const offset = Number(req.query.offset ?? 0);
    if (!Number.isSafeInteger(offset) || offset < 0) return invalid(reply, '分页参数错误');
    const rows = db.prepare(`SELECT 'transactions' AS kind, t.id, t.updated_at, c.name AS name,
        t.type, t.amount, t.date, a.name AS account, t.description, NULL AS quantity, NULL AS unit
      ${txTables} WHERE t.user_id = ? AND t.is_deleted = 1
      UNION ALL
      SELECT 'items', id, updated_at, name, NULL, NULL, NULL, location, note, quantity, unit
      FROM items WHERE user_id = ? AND is_deleted = 1
      ORDER BY updated_at DESC, kind, id DESC LIMIT 51 OFFSET ?`).all(req.userId, req.userId, offset);
    return ok({ list: rows.slice(0, 50), hasMore: rows.length > 50 });
  });

  for (const table of ['transactions', 'items']) {
    const changeState = (deleted) => async (req, reply) => {
      const row = db.prepare(`SELECT * FROM ${table} WHERE id = ? AND user_id = ?`).get(req.params.id, req.userId);
      if (!row) return reply.code(404).send({ code: 404, msg: '记录不存在' });
      if (row.is_deleted === deleted) return ok();
      if (!checkVersion(req, reply, row)) return;
      if (!deleted) {
        const category = table === 'items' ? 'item_categories' : 'categories';
        const active = db.prepare(`SELECT * FROM ${category} WHERE user_id = ? AND id = ? AND is_deleted = 0`)
          .get(req.userId, row.category_id);
        if (!active || (table === 'transactions' && (active.type !== row.type ||
            !db.prepare('SELECT 1 FROM accounts WHERE user_id = ? AND id = ? AND is_deleted = 0').get(req.userId, row.account_id)))) {
          return reply.code(409).send({ code: 409, msg: '原账户或分类已不可用，无法恢复' });
        }
      }
      const stamp = nowISO();
      db.prepare(`UPDATE ${table} SET is_deleted = ?, updated_at = ?, received_at = ? WHERE id = ? AND user_id = ?`)
        .run(deleted, nextUpdate(row.updated_at, stamp), stamp, row.id, req.userId);
      return ok();
    };
    fastify.delete(`/api/${table}/:id`, auth, changeState(1));
    fastify.post(`/api/${table}/:id/restore`, auth, changeState(0));
  }
};
