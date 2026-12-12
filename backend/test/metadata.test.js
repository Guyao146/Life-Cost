const { test, after } = require('node:test');
const assert = require('node:assert/strict');
const { mkdtempDisposableSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { randomBytes } = require('node:crypto');

const temp = mkdtempDisposableSync(join(tmpdir(), 'lifecost-metadata-'));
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

async function post(path, token, payload) {
  const response = await (await server).inject({
    method: 'POST', url: `/api/${path}`, payload,
    headers: token ? { authorization: `Bearer ${token}` } : {},
  });
  assert.equal(response.statusCode, 200, response.body);
  return response.json().data;
}

async function register(name) {
  return (await post('auth/register', null, { email: `${name}@example.test`, password: 'metadata-test' })).token;
}

const old = '2024-02-29T01:02:03.456Z';
const day = '2024-02-29';

function offlineBatch(prefix) {
  const account = { id: -1, sync_id: `${prefix}-account`, name: '旅行', type: 'cash', initial_balance: 31.5 };
  const category = { id: -1, sync_id: `${prefix}-category`, name: '旅行', type: 'expense', color: '#123456' };
  const itemCategory = { id: -1, sync_id: `${prefix}-stock`, name: '旅行', icon: '🎒', color: '#123456' };
  const tx = {
    sync_id: `${prefix}-bill`, account_id: -1, account_sync_id: account.sync_id,
    category_id: -1, category_sync_id: category.sync_id, type: 'expense', amount: 3.25, date: day,
  };
  const item = {
    sync_id: `${prefix}-item`, category_id: -1, category_sync_id: itemCategory.sync_id, name: '雨伞', quantity: 2,
  };
  const check = { sync_id: `${prefix}-check`, item_sync_id: item.sync_id, item_id: 0, quantity: 2, date: day };
  for (const record of [account, category, itemCategory, tx, item, check]) {
    record.created_at = old;
    record.updated_at = old;
  }
  return {
    accounts: [account], categories: [category], itemCategories: [itemCategory],
    transactions: [tx], items: [item], itemChecks: [check],
  };
}

test('旧正临时 ID 与真实账户碰撞，离线账单、物品和盘点按标识落库，丢回执后重试幂等', async () => {
  const token = await register('offline');
  const before = await post('sync/pull', token, {});
  const batch = offlineBatch('offline');
  batch.accounts[0].id = batch.transactions[0].account_id = before.accounts[0].id;
  const pushed = await post('sync/push', token, batch);
  assert.deepEqual(pushed.errors, []);
  assert.equal(pushed.accepted, 6);
  assert.deepEqual(pushed.receipts, {
    transactions: ['offline-bill'], items: ['offline-item'], itemChecks: ['offline-check'],
  });
  assert.equal(pushed.mappings.length, 3);
  const delta = await post('sync/pull', token, { last_sync_time: before.server_time });
  const ids = {};
  for (const { kind, id, sync_id } of pushed.mappings) {
    assert.ok(id > 0);
    assert.equal(sync_id, batch[kind][0].sync_id);
    const row = delta[kind].find(entry => entry.sync_id === sync_id);
    assert.equal(row.id, id);
    assert.equal(row.created_at, old);
    assert.ok(row.updated_at >= before.server_time);
    ids[kind] = id;
  }
  assert.notEqual(ids.accounts, before.accounts[0].id);
  assert.equal(delta.transactions[0].account_id, ids.accounts);
  assert.equal(delta.transactions[0].category_id, ids.categories);
  assert.equal(delta.items[0].category_id, ids.itemCategories);
  assert.equal(delta.itemChecks[0].item_id, delta.items[0].id);
  const retry = await post('sync/push', token, batch);
  assert.deepEqual(retry.errors, []);
  assert.deepEqual(retry.mappings, pushed.mappings);
  assert.deepEqual(retry.receipts, pushed.receipts);
  assert.equal(retry.accepted, 0);
  assert.equal(retry.conflicts, 6);
  const data = await post('sync', token, {});
  assert.equal(data.accounts.find(account => account.id === ids.accounts).balance, 28.25);
  for (const kind of Object.keys(batch)) {
    assert.equal(data[kind].filter(row => row.sync_id === batch[kind][0].sync_id).length, 1);
  }
});

test('同名不同标识不认领、不覆盖、不挂错父记录，其他独立行仍能同步', async () => {
  const token = await register('names');
  const data = await post('sync', token, {});
  const batch = offlineBatch('names');
  const expense = data.categories.find(row => row.type === 'expense');
  const account = data.accounts[0];
  const category = data.itemCategories[0];
  Object.assign(batch.accounts[0], { id: account.id, name: account.name });
  Object.assign(batch.categories[0], { name: expense.name, color: expense.color });
  Object.assign(batch.itemCategories[0], { name: category.name });
  Object.assign(batch.transactions[0], { account_id: account.id, category_id: expense.id });
  batch.items[0].category_id = category.id;
  batch.categories.push({ ...batch.categories[0], id: -2, sync_id: 'other-type', type: 'income' });
  const result = await post('sync/push', token, batch);
  assert.equal(result.accepted, 1);
  assert.deepEqual(result.mappings.map(entry => entry.sync_id), ['other-type']);
  assert.equal(result.errors.length, 6);
  const afterPush = await post('sync', token, {});
  assert.equal(afterPush.accounts[0].initial_balance, account.initial_balance);
  assert.equal(afterPush.itemCategories[0].icon, category.icon);
  assert.equal(afterPush.itemCategories[0].color, category.color);
  assert.equal(afterPush.transactions.length + afterPush.items.length + afterPush.itemChecks.length, 0);
});

test('重复标识不能篡改记录、复活已删除的分类或跨账号认领父记录', async () => {
  const owner = await register('owner');
  const other = await register('other');
  const batch = offlineBatch('owned');
  const first = await post('sync/push', owner, batch);
  const foreign = await post('sync/push', other, batch);
  assert.equal(foreign.accepted, 0);
  assert.equal(foreign.errors.length, 6);
  assert.deepEqual(foreign.mappings, []);
  const attacker = await post('sync', other, {});
  const forged = await post('sync/push', other, {
    transactions: [{ ...batch.transactions[0], sync_id: 'new-bill', account_id: attacker.accounts[0].id,
      category_id: attacker.categories.find(row => row.type === 'expense').id }],
    items: [{ ...batch.items[0], sync_id: 'new-item', category_id: attacker.itemCategories[0].id }],
    itemChecks: [{ ...batch.itemChecks[0], sync_id: 'new-check' }],
  });
  assert.equal(forged.errors.length, 3);
  batch.accounts[0].initial_balance = 99;
  batch.categories[0].is_deleted = 1;
  batch.itemCategories[0].icon = '☀';
  const changed = await post('sync/push', owner, batch);
  assert.deepEqual(changed.mappings, []);
  assert.equal(changed.errors.length, 6);
  const data = await post('sync', owner, {});
  assert.equal(data.accounts.find(row => row.sync_id === 'owned-account').initial_balance, 31.5);
  assert.equal(data.itemCategories.find(row => row.sync_id === 'owned-stock').icon, '🎒');
  const id = first.mappings.find(entry => entry.kind === 'itemCategories').id;
  db.prepare('UPDATE item_categories SET is_deleted = 1 WHERE id = ?').run(id);
  const retry = await post('sync/push', owner, { itemCategories: offlineBatch('owned').itemCategories });
  assert.deepEqual(retry.mappings, []);
  assert.equal(retry.errors.length, 1);
  assert.equal(db.prepare('SELECT is_deleted FROM item_categories WHERE id = ?').get(id).is_deleted, 1);
});

test('缺少标识、非法值、类型不匹配与模糊引用均被逐条拒绝', async () => {
  const token = await register('invalid');
  const data = await post('sync', token, {});
  const batch = offlineBatch('invalid');
  batch.categories[0].type = 'income';
  batch.accounts.push(null, { name: '现金' }, { sync_id: 'bad-number', name: '数字', initial_balance: '5' });
  batch.itemCategories.push({ sync_id: 'bad-color', name: '测试', color: 'red' });
  batch.items[0].category_sync_id = 'missing';
  batch.items[0].category_id = data.itemCategories[0].id;
  const result = await post('sync/push', token, batch);
  assert.equal(result.mappings.length, 3);
  assert.equal(result.accepted, 3);
  assert.equal(result.errors.length, 7);
  const saved = await post('sync', token, {});
  assert.deepEqual(saved.transactions, []);
  assert.deepEqual(saved.items, []);
  assert.deepEqual(saved.itemChecks, []);
});

test('同名冲突后本地只改名即可补传，原账户和分类仍独立', async () => {
  const token = await register('rename');
  const data = await post('sync', token, {});
  const batch = offlineBatch('rename');
  batch.accounts[0].name = data.accounts[0].name;
  batch.categories[0].name = data.categories.find(row => row.type === 'expense').name;
  batch.itemCategories[0].name = data.itemCategories[0].name;
  const blocked = await post('sync/push', token, batch);
  assert.equal(blocked.errors.length, 6);
  assert.deepEqual(blocked.mappings, []);
  assert.deepEqual(blocked.receipts, { transactions: [], items: [], itemChecks: [] });
  for (const kind of ['accounts', 'categories', 'itemCategories']) {
    batch[kind][0].name += '（离线）';
    batch[kind][0].updated_at = '2024-03-01T00:00:00.000Z';
  }
  const saved = await post('sync/push', token, batch);
  assert.equal(saved.accepted, 6);
  assert.deepEqual(saved.errors, []);
  const ledger = await post('sync', token, {});
  for (const { kind, id, sync_id } of saved.mappings) {
    assert.equal(ledger[kind].length, data[kind].length + 1);
    assert.equal(ledger[kind].find(row => row.id === id).sync_id, sync_id);
    assert.equal(ledger[kind].find(row => row.id === id).name, batch[kind][0].name);
  }
  assert.equal(ledger.transactions[0].account_id, ledger.accounts.find(row => row.sync_id === 'rename-account').id);
  assert.equal(ledger.items[0].category_id, ledger.itemCategories.find(row => row.sync_id === 'rename-stock').id);
});

test('新版本编辑可在首次回执丢失后重传，错 ID、错创建时间和无版本重试均不覆盖', async () => {
  const token = await register('versions');
  const batch = offlineBatch('versions');
  await post('sync/push', token, batch);
  const tx = batch.transactions[0];
  const item = batch.items[0];
  tx.amount = 10;
  item.quantity = 12;
  tx.updated_at = item.updated_at = '2024-03-01T00:00:00.000Z';
  const edited = await post('sync/push', token, batch);
  assert.equal(edited.accepted, 2);
  assert.deepEqual(edited.errors, []);
  const current = await post('sync', token, {});
  tx.amount = 100;
  item.quantity = 100;
  delete tx.updated_at;
  delete item.updated_at;
  assert.equal((await post('sync/push', token, batch)).accepted, 0);
  tx.id = current.transactions[0].id + 1;
  item.created_at = '2024-03-01T00:00:00.000Z';
  tx.updated_at = item.updated_at = '2024-03-02T00:00:00.000Z';
  const rejected = await post('sync/push', token, batch);
  assert.equal(rejected.errors.length, 3);
  assert.deepEqual(rejected.receipts, { transactions: [], items: [], itemChecks: [] });
  const afterPush = await post('sync', token, {});
  assert.equal(afterPush.transactions[0].amount, 10);
  assert.equal(afterPush.items[0].quantity, 12);
  assert.equal(afterPush.itemChecks.length, 1);
});
