const { test, after } = require('node:test');
const assert = require('node:assert/strict');
const { existsSync, mkdtempDisposableSync, readFileSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { randomBytes, webcrypto } = require('node:crypto');
const { runInNewContext } = require('node:vm');

const script = ['../web/app.js', '../../web/app.js'].map(file => join(__dirname, file)).find(existsSync);
if (!script) {
  test.skip('仅部署后端时没有网页脚本');
  return;
}
const source = readFileSync(script, 'utf8') + '\napp()';
const temp = mkdtempDisposableSync(join(tmpdir(), 'lifecost-web-'));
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

function page(fetch, environment = {}) {
  return runInNewContext(source, {
    location: { origin: 'https://local.invalid' }, localStorage: { getItem: () => null },
    URLSearchParams, crypto: webcrypto, AbortSignal, fetch, ...environment,
  });
}

test('切换密码登录后丢弃迟到的扫码授权，浏览器无法保存时能刷新重试', async () => {
  let poll;
  const ui = page(async () => {}, {
    localStorage: { getItem: () => null, setItem: () => { throw Error('浏览器禁止存储'); } },
    setTimeout: fn => { poll = fn; }, clearTimeout() {}, setInterval() {}, clearInterval() {},
    performance: { now: () => 1000 },
  });
  const late = Promise.withResolvers();
  const start = async () => {
    ui.authMode = 'qr';
    ui.api = async () => ({ image: 'test', verificationCode: '012345', remainingMs: 97000 });
    await ui.startQr();
    assert.equal(ui.qrSeconds, 97);
    assert.equal(ui.qrCode, '012345');
  };
  await start();
  ui.api = () => late.promise;
  const pending = poll();
  ui.switchAuth('login');
  late.resolve({ status: 'approved', token: 'test-only' });
  await pending;
  assert.equal(ui.authMode, 'login');
  assert.equal(ui.token, '');
  assert.equal(ui.qrImage, '');
  await start();
  ui.api = () => late.promise;
  await poll();
  assert.match(ui.qrStatus, /无法保存登录状态/);
  assert.equal(ui.qrLoading, false);
  assert.equal(ui.qrImage, '');
});

test('注册开关响应晚于登录时只同步一次', async () => {
  const status = Promise.withResolvers();
  const ui = page(() => status.promise, {
    localStorage: { getItem: () => null, setItem() {} },
    sessionStorage: { getItem: () => null, removeItem() {} },
    window: { addEventListener() {} }, clearTimeout, clearInterval,
  });
  let syncs = 0;
  ui.fullSync = async () => { syncs++; };
  const init = ui.init();
  await ui.finishLogin('test-only');
  status.resolve(Response.json({ code: 0, data: { registrationOpen: false } }));
  await init;
  assert.equal(syncs, 1);
});

// 让真实的网页保存函数经过 Fastify 路由和临时 SQLite，在入库之后丢掉一次响应。
async function ledger(name) {
  let drop = false;
  const ui = page(async (url, options = {}) => {
    const { pathname, search } = new URL(url);
    const res = await (await server).inject({
      method: options.method || 'GET', url: pathname + search, headers: options.headers, payload: options.body,
    });
    if (drop && options.method === 'POST' && res.statusCode === 200) {
      drop = false;
      throw Error('回执丢失');
    }
    return new Response(res.body, { status: res.statusCode });
  });
  const login = await ui.api('/api/auth/register', {
    method: 'POST', body: JSON.stringify({ email: name + '@example.test', password: 'web-retry' }),
  });
  ui.token = login.token;
  await ui.fullSync();
  assert.ok(ui.form.account_id && ui.form.category_id && ui.itemCategories.length);
  return { ui, dropNext: () => { drop = true; } };
}

test('网页账单丢回执后改金额保留输入，原样重试只记一笔', async () => {
  const { ui, dropNext } = await ledger('retry-tx');
  ui.openTransaction();
  ui.form.amount = 12;
  dropNext();
  await ui.addTransaction();
  assert.equal(ui.formMsg, '回执丢失');
  ui.form.amount = 18;
  await ui.addTransaction();
  assert.equal(ui.showTxForm, true);
  assert.equal(ui.form.amount, 18);
  assert.match(ui.formMsg, /核对/);
  ui.form.amount = 12;
  await ui.addTransaction();
  assert.equal(ui.showTxForm, false);
  assert.deepEqual(ui.transactions.map(row => row.amount), [12]);
});

test('网页物品丢回执后改数量保留表单，原样重试不会创建第二件物品', async () => {
  const { ui, dropNext } = await ledger('retry-item');
  ui.startAddItem();
  ui.itemFormCat = ui.itemCategories[0].id;
  Object.assign(ui.itemForm, { name: '茶叶', quantity: 5 });
  dropNext();
  await ui.addItem();
  assert.equal(ui.invMsg, '回执丢失');
  ui.itemForm.quantity = 7;
  await ui.addItem();
  assert.equal(ui.showItemForm, true);
  assert.equal(ui.itemForm.quantity, 7);
  assert.match(ui.invMsg, /核对/);
  ui.itemForm.quantity = 5;
  await ui.addItem();
  assert.equal(ui.showItemForm, false);
  assert.deepEqual(ui.invItems.map(row => row.quantity), [5]);
});

test('网页盘点丢回执后保留冲突输入，原样重试不重复盘点', async () => {
  const { ui, dropNext } = await ledger('retry-check');
  await ui.api('/api/items', { method: 'POST', body: JSON.stringify({
    name: '牛奶', category_id: ui.itemCategories[0].id, quantity: 8,
  }) });
  await ui.loadInventory();
  await ui.openCheck(ui.invItems[0]);
  const original = ui.checkSheet;
  ui.checkQty = 3;
  dropNext();
  await ui.doCheck(original, ui.checkQty);
  assert.equal(ui.invMsg, '回执丢失');
  ui.checkQty = 2;
  await ui.doCheck(original, ui.checkQty);
  assert.equal(ui.checkSheet, original);
  assert.equal(ui.checkQty, 2);
  assert.match(ui.invMsg, /核对/);
  await ui.doCheck(original, 3);
  assert.equal(ui.checkSheet, null);
  assert.equal(ui.invItems[0].quantity, 3);
  await ui.openCheck(ui.invItems[0]);
  assert.deepEqual(ui.history.map(row => row.quantity), [3]);
});

test('网页兼容旧服务端只返回 duplicated 的情况，修改后的金额不误报成功', async () => {
  const ui = page();
  ui.openTransaction();
  Object.assign(ui.form, { category_id: 1, account_id: 1, amount: 12 });
  ui.api = async () => { throw Error('回执丢失'); };
  await ui.addTransaction();
  ui.api = async () => ({ id: 1, duplicated: true });
  ui.fullSync = async () => {};
  ui.form.amount = 18;
  await ui.addTransaction();
  assert.equal(ui.showTxForm, true);
  assert.equal(ui.form.amount, 18);
  assert.match(ui.formMsg, /核对/);
});

test('网页库存筛选失败清空旧列表和提醒，不覆盖正在填写的盘点错误', async () => {
  const ui = page();
  ui.invItems = [{ name: '茶叶' }];
  ui.invSummary.lowStock = ui.invItems;
  ui.invMsg = '请选择盘点日期';
  ui.invQuery = '牛奶';
  ui.api = async () => { throw Error('断网'); };
  await ui.loadInventory();
  assert.equal(ui.invItems.length, 0);
  assert.equal(ui.invSummary.lowStock.length, 0);
  assert.equal(ui.invError, '断网');
  assert.equal(ui.invMsg, '请选择盘点日期');
});

test('网页盘点已保存但刷新失败时不显示旧库存或已同步', async () => {
  const ui = page();
  ui.invItems = [{ id: 1, quantity: 8 }];
  ui.checkDate = '2026-10-10';
  ui.checkSheet = { ...ui.invItems[0], checkId: 'once' };
  let saved;
  ui.api = async (path, options) => {
    if (options?.method === 'POST') { saved = JSON.parse(options.body).quantity; return { checkId: 1 }; }
    throw Error('断网');
  };
  await ui.doCheck(ui.checkSheet, 3);
  assert.equal(saved, 3);
  assert.equal(ui.checkSheet, null);
  assert.equal(ui.syncLabel, '同步失败');
  assert.match(ui.invError, /已保存.*断网/);
  assert.equal(ui.invItems.length, 0);
});

test('网页库存新查询失败后迟到的旧查询不能覆盖结果和状态', async () => {
  const ui = page();
  const late = Promise.withResolvers();
  ui.api = async path => path.includes('/summary') ? {} : late.promise;
  const first = ui.loadInventory();
  ui.invQuery = '牛奶';
  ui.api = async () => { throw Error('断网'); };
  await ui.loadInventory();
  late.resolve([{ name: '茶叶' }]);
  await first;
  assert.equal(ui.invItems.length, 0);
  assert.equal(ui.invError, '断网');
  assert.equal(ui.invLoading, false);
});

test('登录邮箱加载失败时不显示过时邮箱或误报同步成功，迟到的响应不覆盖新会话', async () => {
  const ui = page();
  ui.tab = 'settings';
  ui.token = 'test-only';
  const late = Promise.withResolvers();
  ui.api = () => late.promise;
  const old = ui.loadProfile();
  ui.token = 'other-test';
  ui.api = async path => {
    if (path === '/api/auth/me') throw Error('断网');
    if (path.includes('/transactions')) return { list: [], summary: {} };
    if (path.includes('/trash')) return { list: [], hasMore: false };
    return [];
  };
  await ui.fullSync();
  late.resolve({ email: 'old@example.test', isAdmin: true });
  await old;
  assert.equal(ui.loginEmail, '');
  assert.equal(ui.isAdmin, false);
  assert.match(ui.profileError, /加载失败/);
  assert.equal(ui.syncLabel, '同步失败');
  ui.api = async () => ({ email: 'new@example.test' });
  await ui.loadProfile();
  assert.equal(ui.loginEmail, 'new@example.test');
  assert.equal(ui.profileError, '');
  assert.equal(ui.isAdmin, false);
  ui.api = async () => ({ email: 'admin@example.test', isAdmin: true });
  await ui.loadProfile();
  assert.equal(ui.isAdmin, true);
  ui.resetLoginAccount();
  assert.equal(ui.isAdmin, false);
});

test('网页管理页回收站加载失败时不误报已同步', async () => {
  const ui = page();
  ui.tab = 'settings';
  ui.api = async path => {
    if (path.includes('/trash')) throw Error('断网');
    if (path.includes('/transactions')) return { list: [], summary: {} };
    return [];
  };
  await ui.fullSync();
  assert.equal(ui.trashError, '断网');
  assert.equal(ui.syncLabel, '同步失败');
});
