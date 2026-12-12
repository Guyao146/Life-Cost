const { test, after } = require('node:test');
const assert = require('node:assert/strict');
const { mkdtempDisposableSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { randomBytes } = require('node:crypto');

const temp = mkdtempDisposableSync(join(tmpdir(), 'lifecost-report-'));
process.env.LIFECOST_DATA_DIR = temp.path;
process.env.REGISTRATION_ENABLED = 'true';
process.env.JWT_SECRET = randomBytes(32).toString('hex');
const server = require('../server')();
const { db } = require('../db');
after(async () => {
  await (await server).close();
  db.close();
  temp.remove();
});

async function request(token, method, path, payload, status = 200) {
  const response = await (await server).inject({
    method, url: '/api/' + path, payload, headers: token ? { authorization: `Bearer ${token}` } : {},
  });
  assert.equal(response.statusCode, status, `${method} ${path} ${response.body.slice(0, 120)}`);
  assert.equal(response.headers['cache-control'], 'no-store');
  if (status !== 200) return;
  if (path.startsWith('export/')) {
    assert.match(response.headers['content-disposition'], /attachment/);
    return path.includes('.csv') ? response.body : response.json();
  }
  return response.json().data;
}

async function ledger(name) {
  const { token } = await request('', 'POST', 'auth/register', { email: name + '@example.test', password: 'temporary-lifecost' });
  const data = await request(token, 'POST', 'sync', {});
  const tx = { type: 'expense', date: '2025-01-01', amount: 0.1,
    category_id: data.categories.find(row => row.type === 'expense').id, account_id: data.accounts[0].id };
  return { token, tx, itemCategory: data.itemCategories[0].id, data };
}

test('按月预算使用分计算，跨年补零，区分接近、用尽、超支和移除', async () => {
  const { token, tx, data } = await ledger('budget');
  const path = 'budgets/2025-01';
  await request(token, 'GET', 'budgets/2025-13', undefined, 400);
  for (const amount of [-10, 0, 0.001, '100', undefined]) await request(token, 'PUT', path, { amount }, 400);
  await request(token, 'POST', 'transactions', { ...tx, amount: 3, date: '2024-12-31' });
  await request(token, 'POST', 'transactions', { ...tx, amount: 30, date: '2025-02-01' });
  await request(token, 'POST', 'transactions', { ...tx, type: 'income', amount: 15,
    category_id: data.categories.find(row => row.type === 'income').id });
  const budget = await request(token, 'PUT', path, { amount: 0.5 });
  assert.equal(budget.status, 'normal');
  assert.deepEqual(budget.trend.map(row => row.month), ['2024-08', '2024-09', '2024-10', '2024-11', '2024-12', '2025-01']);
  assert.deepEqual(budget.trend.map(row => row.net), [0, 0, 0, 0, -3, 15]);
  await request(token, 'POST', 'transactions', { ...tx, amount: 0.4 });
  assert.equal((await request(token, 'GET', path)).status, 'warning');
  await request(token, 'POST', 'transactions', tx);
  assert.equal((await request(token, 'GET', path)).status, 'reached');
  const extra = await request(token, 'POST', 'transactions', tx);
  const over = await request(token, 'GET', path);
  assert.equal(over.status, 'over');
  assert.equal(over.remaining, -0.1);
  await request(token, 'DELETE', `transactions/${extra.id}`);
  assert.equal((await request(token, 'GET', path)).remaining, 0);
  assert.equal((await request(token, 'GET', 'budgets/2024-12')).amount, null);
  assert.equal((await request(token, 'PUT', path, { amount: null })).status, 'unset');
});

test('账单查询按字面搜索，汇总及 CSV 包含所有匹配页，公式文本中和且引号换行保留', async () => {
  const { token, tx } = await ledger('filter');
  const transactions = Array.from({ length: 53 }, (_, index) => ({
    ...tx, sync_id: 'search-' + index, description: index ? '午餐 #旅行 100%_A' : '  =1+2, "一"\n#旅行 100%_A',
  }));
  await request(token, 'POST', 'sync/push', { transactions });
  await request(token, 'POST', 'transactions', { ...tx, description: '#旅行 100XXA' });
  const query = new URLSearchParams({ q: '#旅行 100%_a', type: 'expense', account_id: tx.account_id,
    category_id: tx.category_id, start: tx.date, end: tx.date, limit: 50, offset: 50 });
  const page = await request(token, 'GET', 'transactions?' + query);
  assert.equal(page.list.length, 3);
  assert.deepEqual(page.summary, { income: 0, expense: 5.3, net: -5.3, count: 53 });
  assert.equal((await request(token, 'GET', 'transactions?q=' + encodeURIComponent('现金'))).total, 54);
  assert.equal((await request(token, 'GET', 'transactions?q=' + encodeURIComponent('餐饮'))).total, 54);
  const csv = await request(token, 'GET', 'export/transactions.csv?' + query);
  assert.ok(csv.startsWith('\ufeff日期,收支,金额'));
  assert.equal(csv.split('\r\n').length, 55);
  assert.ok(csv.includes(`"'  =1+2, ""一""\n#旅行`));
  assert.ok(!csv.includes('100XXA'));
  for (const params of ['type=no', 'q=a&q=b', 'start=2025-02-29', 'start=2025-01-02&end=2025-01-01', 'category_id=-3']) {
    await request(token, 'GET', 'transactions?' + params, undefined, 400);
  }
});

test('回收站按账号隔离，恢复复用原记录及盘点历史，可增量同步且余额只计算一次', async () => {
  const { token, tx, itemCategory } = await ledger('trash');
  const other = await ledger('stranger');
  const { id } = await request(token, 'POST', 'transactions', { ...tx, description: '仅所有者可见' });
  const item = await request(token, 'POST', 'items', { name: '咖啡豆', quantity: 1, category_id: itemCategory });
  await request(token, 'POST', `items/${item.id}/check`, { quantity: 2 });
  const paths = [`transactions/${id}`, `items/${item.id}`];
  for (const path of paths) {
    await request(token, 'DELETE', path);
    await request(other.token, 'POST', path + '/restore', {}, 404);
  }
  assert.equal((await request(other.token, 'GET', 'trash')).list.length, 0);
  assert.equal((await request(token, 'GET', 'trash')).list.length, 2);
  const deleted = await request(token, 'POST', 'sync/pull', {});
  assert.equal(deleted.transactions[0].is_deleted, 1);
  assert.equal(deleted.items[0].is_deleted, 1);
  for (const path of paths) {
    await request(token, 'POST', path + '/restore', {});
    await request(token, 'POST', path + '/restore', {});
  }
  const restored = await request(token, 'POST', 'sync/pull', { last_sync_time: deleted.server_time });
  assert.equal(restored.transactions[0].is_deleted, 0);
  assert.equal(restored.items[0].quantity, 2);
  assert.equal((await request(token, 'GET', paths[1] + '/checks')).length, 1);
  assert.equal((await request(token, 'GET', 'accounts'))[0].balance, -0.1);
  assert.equal((await request(token, 'GET', 'trash')).list.length, 0);
  await request(token, 'DELETE', paths[0]);
  await request(token, 'DELETE', 'accounts/' + tx.account_id);
  await request(token, 'POST', paths[0] + '/restore', {}, 409);
});

test('个人数据导出仅含本账号业务数据，排除会话、密码和系统配置', async () => {
  const { token, tx } = await ledger('download');
  const other = await ledger('unrelated');
  for (const path of ['export/ledger.json', 'export/transactions.csv', 'trash', 'budgets/2025-01']) {
    await request('', 'GET', path, undefined, 401);
  }
  await request(token, 'POST', 'transactions', { ...tx, description: '本账号' });
  await request(other.token, 'POST', 'transactions', { ...other.tx, description: '外部数据' });
  await request(token, 'PUT', 'budgets/2025-01', { amount: 120 });
  assert.equal((await request(other.token, 'GET', 'budgets/2025-01')).amount, null);
  const json = await request(token, 'GET', 'export/ledger.json');
  assert.equal(json.budgets[0].amount_cents, 12000);
  assert.equal(json.transactions.length, 1);
  assert.equal(json.transactions[0].description, '本账号');
  assert.doesNotMatch(JSON.stringify(json), /外部数据|user_id|password|settings|token|@example|qr_sessions/);
});

test('网页保存前校验版本，旧编辑、删除与盘点均不覆盖新数据', async () => {
  const { token, tx, itemCategory } = await ledger('conflict');
  const { id } = await request(token, 'POST', 'transactions', tx);
  const item = await request(token, 'POST', 'items', { name: '茶', quantity: 1, category_id: itemCategory });
  const stale = { expected_updated_at: '2020-01-01T00:00:00.000Z' };
  for (const path of [`transactions/${id}`, `items/${item.id}`]) {
    await request(token, 'PUT', path, stale, 409);
    await request(token, 'DELETE', path + '?expected_updated_at=old', undefined, 409);
  }
  await request(token, 'POST', `items/${item.id}/check`, { ...stale, quantity: 10 }, 409);
  assert.equal((await request(token, 'GET', `items/${item.id}/checks`)).length, 0);
  assert.equal((await request(token, 'GET', 'items'))[0].quantity, 1);
  const original = (await request(token, 'GET', 'transactions')).list[0];
  await request(token, 'PUT', `transactions/${id}`, { amount: 2, expected_updated_at: original.updated_at });
  assert.equal((await request(token, 'GET', 'transactions')).summary.expense, 2);
});

test('离线盘点后删除可同步历史，重试不重复，不接受删除后的新盘点或跨账号关联', async () => {
  const { token, itemCategory } = await ledger('offline-trash');
  const other = await ledger('another-owner');
  const item = { sync_id: 'deleted-milk', category_id: itemCategory, name: '牛奶', quantity: 2, is_deleted: 1,
    created_at: '2025-01-01T08:00:00.000Z', updated_at: '2025-01-01T10:00:00.000Z' };
  const check = { item_sync_id: item.sync_id, sync_id: 'milk-history', date: '2025-01-01',
    quantity: 3, created_at: '2025-01-01T09:00:00.000Z' };
  const batch = { items: [item], itemChecks: [check] };
  assert.equal((await request(token, 'POST', 'sync/push', batch)).accepted, 2);
  const retry = await request(token, 'POST', 'sync/push', batch);
  assert.deepEqual(retry.receipts.itemChecks, [check.sync_id]);
  assert.equal(retry.accepted, 0);
  const invalid = { itemChecks: [{ ...check, sync_id: 'wrong-owner' }] };
  assert.equal((await request(other.token, 'POST', 'sync/push', invalid)).errors.length, 1);
  const late = { ...check, sync_id: 'late', created_at: '2025-01-01T11:00:00.000Z' };
  assert.equal((await request(token, 'POST', 'sync/push', { itemChecks: [late] })).errors.length, 1);
  const failed = await request(token, 'POST', 'sync/push', { ...invalid, items: [{ ...item, category_id: -5 }] });
  assert.equal(failed.errors.length, 2);
  assert.equal((await request(token, 'GET', 'items')).length, 0);
  const [record] = (await request(token, 'GET', 'trash')).list;
  await request(token, 'POST', `items/${record.id}/restore`, {});
  assert.equal((await request(token, 'GET', 'items'))[0].quantity, 2);
  const history = await request(token, 'GET', `items/${record.id}/checks`);
  assert.deepEqual(history.map(row => row.quantity), [3]);
});

test('手机时钟稍快时，网页修改、盘点、删除及恢复仍严格递增版本', async () => {
  const { token, tx, itemCategory } = await ledger('clock');
  const ahead = new Date(Date.now() + 60000).toISOString();
  await request(token, 'POST', 'sync/push', {
    transactions: [{ ...tx, sync_id: 'fast-clock', updated_at: ahead }],
    items: [{ name: '牛奶', category_id: itemCategory, sync_id: 'fast-item', quantity: 1, updated_at: ahead }],
  });
  for (const kind of ['items', 'transactions']) {
    const current = async () => (await request(token, 'POST', 'sync/pull', {}))[kind][0];
    let row = await current();
    const path = `${kind}/${row.id}`;
    const update = async (method, suffix, body) => {
      const previous = row.updated_at;
      await request(token, method, path + suffix, { ...body, expected_updated_at: previous });
      row = await current();
      assert.ok(row.updated_at > previous);
      assert.ok(row.received_at < ahead);
    };
    await update('PUT', '', kind === 'items' ? { quantity: 2 } : { amount: 1.23 });
    await request(token, 'PUT', path, { expected_updated_at: ahead }, 409);
    if (kind === 'items') await update('POST', '/check', { quantity: 4 });
    await update('DELETE', '');
    await update('POST', '/restore');
    assert.equal(row.is_deleted, 0);
    assert.equal(row.amount ?? row.quantity, kind === 'items' ? 4 : 1.23);
  }
  await request(token, 'POST', 'sync/pull', { last_sync_time: 'invalid' }, 400);
});
