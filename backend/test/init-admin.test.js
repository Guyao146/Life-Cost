const { test } = require('node:test');
const assert = require('node:assert/strict');
const { randomBytes } = require('node:crypto');
const { spawnSync } = require('node:child_process');
const { mkdtempDisposableSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { DatabaseSync } = require('node:sqlite');

test('首次初始化只创建专用管理员，旧账号、重名邮箱和重复执行均不会获得权限', async () => {
  const dir = mkdtempDisposableSync(join(tmpdir(), 'lifecost-bootstrap-'));
  process.env.LIFECOST_DATA_DIR = dir.path;
  process.env.JWT_SECRET = randomBytes(32).toString('hex');
  process.env.REGISTRATION_ENABLED = 'false';
  const old = new DatabaseSync(join(dir.path, 'lifecost.db'));
  old.exec(`CREATE TABLE users (id INTEGER PRIMARY KEY AUTOINCREMENT, email TEXT UNIQUE NOT NULL,
    password TEXT NOT NULL, created_at TEXT NOT NULL);
    INSERT INTO users VALUES (1, 'First@example.test', 'unchanged', '2026-01-01');`);
  old.close();
  const run = (email, password, expected) => {
    const result = spawnSync(process.execPath, [join(__dirname, '../init-admin.js'), email], {
      input: password + '\n', encoding: 'utf8',
    });
    assert.equal(result.status, expected);
    assert.equal((result.stdout + result.stderr).includes(password), false);
  };
  const email = 'owner@example.test';
  const password = randomBytes(20).toString('base64url');
  try {
    run('first@example.test', password, 1);
    run(email, 'invalid', 1);
    run(email, password, 0);
    run('another@example.test', password, 1);
    run(email, randomBytes(20).toString('base64url'), 1);
    const { db } = require('../db');
    const app = await require('../server')();
    try {
      assert.equal(db.prepare('SELECT COUNT(*) AS n FROM users').get().n, 2);
      assert.equal(db.prepare('SELECT is_admin FROM users WHERE id = 1').get().is_admin, 0);
      const login = await app.inject({ method: 'POST', url: '/api/auth/login', payload: { email, password } });
      assert.equal(login.statusCode, 200);
      const headers = { authorization: `Bearer ${login.json().data.token}` };
      const me = (await app.inject({ url: '/api/auth/me', headers })).json().data;
      assert.equal(me.isAdmin, true);
      assert.equal(me.email, email);
      assert.ok((await app.inject({ url: '/api/accounts', headers })).json().data.length);
      assert.equal((await app.inject({ url: '/api/admin/users', headers })).statusCode, 200);
      assert.equal((await app.inject({ url: '/api/auth/status' })).json().data.registrationOpen, false);
    } finally {
      await app.close();
      db.close();
    }
  } finally {
    dir.remove();
  }
});
