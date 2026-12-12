const { test, after } = require('node:test');
const assert = require('node:assert/strict');
const { mkdtempDisposableSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { randomBytes } = require('node:crypto');

const temp = mkdtempDisposableSync(join(tmpdir(), 'lifecost-test-'));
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

async function request(path, token, payload, expected = 200) {
  const response = await (await server).inject({
    method: payload === undefined ? 'GET' : 'POST',
    url: '/api/' + path, payload,
    headers: token ? { authorization: `Bearer ${token}` } : {},
  });
  const body = response.json();
  assert.equal(response.statusCode, expected, `${path}: ${body.msg}`);
  assert.equal(response.headers['cache-control'], 'no-store');
  return body.data;
}

async function register(name) {
  const { token } = await request('auth/register', null, { email: `${name}@example.test`, password: 'ledger-test' });
  const data = await request('sync', token, {});
  const tx = {
    account_id: data.accounts[0].id, category_id: data.categories.find(category => category.type === 'expense').id,
    amount: 1.25, type: 'expense', date: '2024-02-29',
  };
  return { token, tx, category: data.itemCategories[0].id };
}

test('手机确认后，只有开码浏览器能领取一次登录凭据', async () => {
  const owner = await register('qr-owner');
  const other = await register('qr-other');
  const { id, claimKey, image, verificationCode } = await request('auth/qr/create', null, {});
  assert.match(image, /^data:image\/png;base64,/);
  const poll = { id, claimKey };
  assert.equal((await request('auth/qr/poll', null, poll)).status, 'waiting');
  await request('auth/qr/inspect', null, { id }, 401);
  await request('auth/qr/decide', owner.token, { id, approve: true }, 410);
  const scanned = await request('auth/qr/inspect', owner.token, { id });
  assert.equal(scanned.verificationCode, verificationCode);
  assert.equal(scanned.claimKey, undefined);
  assert.equal((await request('auth/qr/poll', null, poll)).status, 'scanned');
  await request('auth/qr/decide', other.token, { id, approve: true }, 410);
  await request('auth/qr/decide', owner.token, { id, approve: true });
  await request('auth/qr/decide', owner.token, { id, approve: true }, 410);
  await request('auth/qr/poll', null, { id, claimKey: id }, 410);
  const attempts = await Promise.all([1, 2].map(async () => (await server).inject({
    method: 'POST', url: '/api/auth/qr/poll', payload: poll,
  })));
  assert.deepEqual(attempts.map(response => response.statusCode).sort(), [200, 410]);
  const login = attempts.find(response => response.statusCode === 200).json().data;
  assert.equal((await request('accounts', login.token))[0].id, owner.tx.account_id);
  await request('auth/qr/poll', null, poll, 410);
});

test('取消、拒绝和过期后均不能再次授权', async () => {
  const { token } = await register('qr-expiry');
  for (const action of ['cancel', 'reject', 'expire']) {
    const { id, claimKey } = await request('auth/qr/create', null, {});
    await request('auth/qr/inspect', token, { id });
    if (action === 'cancel') await request('auth/qr/cancel', null, { id, claimKey });
    if (action === 'expire') db.prepare('UPDATE qr_sessions SET expires_at = 0 WHERE id = ?').run(id);
    if (action === 'reject') {
      await request('auth/qr/decide', token, { id, approve: false });
      assert.equal((await request('auth/qr/poll', null, { id, claimKey })).status, 'rejected');
    } else await request('auth/qr/poll', null, { id, claimKey }, 410);
    await request('auth/qr/decide', token, { id, approve: true }, 410);
  }
});

test('离线补传按接收时间拉取，分页保留完整汇总与每日支出', async () => {
  const { token, tx } = await register('monthly');
  const { server_time } = await request('sync/pull', token, {});
  const transactions = Array.from({ length: 501 }, (_, index) => ({
    ...tx, sync_id: `monthly-${index}`, updated_at: '2024-02-29T10:00:00.000Z',
  }));
  const result = await request('sync/push', token, { transactions });
  assert.equal(result.accepted, 501);
  assert.equal((await request('sync/pull', token, { last_sync_time: server_time })).transactions.length, 501);
  const page = await request(`transactions?account_id=${tx.account_id}&limit=50&offset=500`, token);
  assert.equal(page.list.length, 1);
  assert.equal(page.summary.expense, 626.25);
  const stats = await request('stats/summary?start=2024-02-01&end=2024-02-29', token);
  assert.deepEqual(stats.daily, [{ date: tx.date, expense: 626.25 }]);
  assert.equal(stats.net, page.summary.net);
  await request('transactions', token, { ...tx, type: 'income' }, 400);
  await request('transactions', token, { ...tx, amount: 0.001 }, 400);
  await request('transactions', token, { ...tx, date: '2025-02-29' }, 400);
});

test('不同账号的同步记录和关联对象互相隔离，单条失败不影响其余记录', async () => {
  const first = await register('first');
  const second = await register('second');
  const sync_id = 'first-only';
  await request('transactions', first.token, { ...first.tx, sync_id });
  await request('transactions', second.token, { ...second.tx, sync_id }, 409);
  const result = await request('sync/push', second.token, {
    transactions: [{ ...second.tx, sync_id }, { ...first.tx, sync_id: 'foreign' }, { ...second.tx, sync_id: 'second-only' }],
    items: [{ sync_id: 'category', category_id: first.category, name: '示例', quantity: 2 }],
  });
  assert.equal(result.accepted, 1);
  assert.equal(result.errors.length, 3);
  for (const account of [first, second]) {
    const data = await request('sync', account.token, {});
    assert.equal(data.transactions.length, 1);
    assert.equal(data.transactions[0].category_id, account.tx.category_id);
    assert.equal(data.accounts[0].balance, -1.25);
  }
});

test('离线新物品与盘点正确关联，重试不能回滚新数量，按上海自然日提醒', async () => {
  const { token, category } = await register('inventory');
  const today = new Date(Date.now() + 8 * 3600000).toISOString().slice(0, 10);
  const result = await request('sync/push', token, {
    items: [{ sync_id: 'milk', name: '牛奶', quantity: 3, category_id: category, expire_date: today }],
    itemChecks: [{ sync_id: 'offline', item_id: 0, item_sync_id: 'milk', quantity: 3, date: today }],
  });
  assert.equal(result.accepted, 2);
  const [item] = await request('items', token);
  const path = `items/${item.id}/check`;
  await request(path, token, { sync_id: 'one', quantity: 1 });
  await request(path, token, { sync_id: 'two', quantity: 0 });
  assert.equal((await request(path, token, { sync_id: 'one', quantity: 1 })).duplicated, true);
  assert.equal((await request('items', token))[0].quantity, 0);
  assert.equal((await request(path + 's', token)).length, 3);
  const summary = await request('inventory/summary', token);
  assert.equal(summary.expiring[0].days, 0);
  assert.deepEqual(summary.expired, []);
});
