const { test } = require('node:test');
const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const { tmpdir } = require('node:os');
const { join, dirname, basename } = require('node:path');
const { DatabaseSync } = require('node:sqlite');

const PRIVATE = 'private_test_marker';

function sandbox(context) {
  const temp = fs.mkdtempDisposableSync(join(tmpdir(), 'lifecost-backup-'));
  context.after(() => temp.remove());
  const root = temp.path;
  const backend = join(root, 'backend');
  const script = join(backend, 'backup.js');
  fs.mkdirSync(backend);
  fs.copyFileSync(require.resolve('../backup'), script);
  const data = join(root, PRIVATE + ' data');
  const source = join(data, 'lifecost.db');
  const output = join(root, PRIVATE + ' 备份 #1%', 'archives');
  const web = join(root, 'static');
  const env = { ...process.env, LIFECOST_DATA_DIR: data, LIFECOST_WEB_DIR: web };

  function cli(...args) {
    const result = spawnSync(process.execPath, [script, ...args], {
      cwd: root, env, encoding: 'utf8', timeout: 15000,
    });
    assert.ifError(result.error);
    assert.equal(result.signal, null);
    const logs = result.stdout + result.stderr;
    assert.ok(!logs.includes(PRIVATE) && !logs.includes(root), '命令不应输出私密信息或路径');
    return result;
  }

  return { root, backend, script, data, source, output, web, env, cli };
}

function withDatabase(file, use = () => {}) {
  fs.mkdirSync(dirname(file), { recursive: true });
  const db = new DatabaseSync(file);
  try {
    db.exec(`
      CREATE TABLE users (email TEXT);
      CREATE TABLE accounts (id INTEGER);
      CREATE TABLE categories (id INTEGER);
      CREATE TABLE transactions (id INTEGER);
      CREATE TABLE settings (key TEXT);
      CREATE TABLE qr_sessions (id TEXT);
      CREATE TABLE item_categories (id INTEGER);
      CREATE TABLE items (id INTEGER);
      CREATE TABLE item_checks (id INTEGER);
    `);
    use(db);
  } finally {
    db.close();
  }
}

test('升级前可直接备份没有扫码表的 1.4 数据库，不修改源库', context => {
  const { source, output, cli } = sandbox(context);
  withDatabase(source, writer => writer.exec('DROP TABLE qr_sessions'));
  const before = fs.readFileSync(source);
  const result = cli('create', output);
  assert.equal(result.status, 0, result.stderr);
  assert.equal(cli('verify', join(output, result.stdout.trim())).status, 0);
  assert.deepEqual(fs.readFileSync(source), before);
});

test('发现新版认证表不完整或外键失效时拒绝发布备份', context => {
  const { source, output, cli } = sandbox(context);
  withDatabase(source, writer => writer.exec('CREATE TABLE auth_versions (id INTEGER); CREATE TABLE budgets (id INTEGER);'));
  const incomplete = cli('create', output);
  assert.equal(incomplete.status, 1);
  assert.match(incomplete.stderr, /auth_revocations/);
  const writer = new DatabaseSync(source);
  try {
    writer.exec(`PRAGMA foreign_keys = OFF; CREATE TABLE auth_revocations (id INTEGER);
      CREATE TABLE parent (id INTEGER PRIMARY KEY);
      CREATE TABLE child (parent_id INTEGER REFERENCES parent(id));
      INSERT INTO child VALUES (11);`);
  } finally {
    writer.close();
  }
  const broken = cli('create', output);
  assert.equal(broken.status, 1);
  assert.match(broken.stderr, /外键校验失败/);
  assert.deepEqual(fs.readdirSync(output), []);
});

test('写连接未关闭时，备份包含 WAL 中已提交的行，排除未提交的行', context => {
  const { source, output, cli } = sandbox(context);
  withDatabase(source, writer => {
    writer.exec('PRAGMA journal_mode = WAL; PRAGMA wal_autocheckpoint = 0;');
    const insert = writer.prepare('INSERT INTO users VALUES (?)');
    insert.run(PRIVATE);
    writer.exec('BEGIN IMMEDIATE');
    insert.run('pending');
    assert.equal(fs.readFileSync(source).includes(PRIVATE), false);
    assert.ok(fs.readFileSync(source + '-wal').includes(PRIVATE));

    const created = cli('create', output);
    assert.equal(created.status, 0, created.stderr);
    const name = created.stdout.trim();
    assert.match(name, /^lifecost-\d{8}T\d{9}Z\.db$/);
    assert.deepEqual(fs.readdirSync(output), [name]);
    const file = join(output, name);
    if (process.platform !== 'win32') assert.equal(fs.statSync(file).mode & 0o077, 0);
    const verified = cli('verify', file);
    assert.equal(verified.status, 0, verified.stderr);
    assert.match(verified.stdout, /integrity_check = ok/);
    assert.deepEqual(fs.readdirSync(output), [name]);
    const copy = new DatabaseSync(file, { readOnly: true });
    try {
      assert.deepEqual(copy.prepare('SELECT email FROM users').all().map(row => row.email), [PRIVATE]);
    } finally {
      copy.close();
    }
    assert.ok(writer.isTransaction);
    writer.exec('ROLLBACK');
  });
});

test('未设置环境变量时从脚本所在目录的 data 读取，输出目录相对工作目录解析', context => {
  const { root, backend, env, cli } = sandbox(context);
  delete env.LIFECOST_DATA_DIR;
  delete env.LIFECOST_WEB_DIR;
  withDatabase(join(backend, 'data', 'lifecost.db'));
  const result = cli('create', 'archives');
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(fs.readdirSync(join(root, 'archives')), [result.stdout.trim()]);
});

test('缺少源库或校验文件时不创建目录或空库', context => {
  const { data, source, output, cli } = sandbox(context);
  const result = cli('create', output);
  assert.equal(result.status, 1);
  assert.match(result.stderr, /源库不存在/);
  assert.equal(cli('verify', source).status, 1);
  assert.equal(fs.existsSync(data), false);
  assert.equal(fs.existsSync(output), false);
  fs.mkdirSync(data);
  assert.equal(cli('create', output).status, 1);
  assert.deepEqual(fs.readdirSync(data), []);
});

test('拒绝缺少参数、空目录、选项、额外参数和未知操作', context => {
  const { root, source, output, cli } = sandbox(context);
  withDatabase(source);
  for (const args of [[], ['create'], ['verify'], ['create', '  '], ['create', '--force'],
    ['create', output, '--force'], ['verify', source, output], ['restore', output]]) {
    const result = cli(...args);
    assert.equal(result.status, 2);
    assert.match(result.stderr, /create <directory>/);
  }
  assert.equal(cli('--help').status, 0);
  assert.equal(fs.existsSync(output), false);
  assert.equal(fs.existsSync(join(root, '--force')), false);
});

test('拒绝数据目录、两种 Web 布局、配置的静态目录及其链接下的未建子目录', context => {
  const { root, backend, source, data, web, cli } = sandbox(context);
  withDatabase(source);
  const linkType = process.platform === 'win32' ? 'junction' : 'dir';
  const publicRoot = join(root, 'public');
  fs.mkdirSync(publicRoot);
  fs.symlinkSync(publicRoot, web, linkType);
  const alias = join(root, 'alias');
  fs.symlinkSync(publicRoot, alias, linkType);
  const dataAlias = join(root, 'data-alias');
  fs.symlinkSync(data, dataAlias, linkType);
  for (const dir of [data, root, join(root, 'web'), join(backend, 'web'), web, publicRoot, alias, dataAlias]) {
    const target = dir === root ? root : join(dir, 'new', 'backups');
    assert.equal(cli('create', target).status, 1);
    assert.equal(fs.existsSync(join(dir, 'new')), false);
  }
  assert.equal(cli('create', data).status, 1);
  assert.deepEqual(fs.readdirSync(data), ['lifecost.db']);
  assert.deepEqual(fs.readdirSync(publicRoot), []);
});

test('源库误放在 Web 目录时，创建备份不会打开 WAL 库或写入辅助文件', context => {
  const { data, source, output, env, cli } = sandbox(context);
  withDatabase(source, db => db.exec('PRAGMA journal_mode = WAL;'));
  env.LIFECOST_WEB_DIR = data;
  const result = cli('create', output);
  assert.equal(result.status, 1);
  assert.match(result.stderr, /Web/);
  assert.deepEqual(fs.readdirSync(data), ['lifecost.db']);
  assert.equal(fs.existsSync(output), false);
});

function fixedTimeBackup(context) {
  const { env, source, output, script } = sandbox(context);
  context.mock.property(process, 'env', env);
  context.mock.method(Date.prototype, 'toISOString', () => '2026-01-02T03:04:05.006Z');
  withDatabase(source);
  return { source, output, ...require(script) };
}

test('相同时间戳拒绝覆盖，导入模块不会运行 CLI', async context => {
  const { source, output, createBackup, verifyBackup } = fixedTimeBackup(context);
  const file = await createBackup(output);
  assert.equal(file, join(output, 'lifecost-20260102T030405006Z.db'));
  assert.equal(verifyBackup(file), true);
  const original = fs.readFileSync(file);
  const db = new DatabaseSync(source);
  try {
    db.prepare('INSERT INTO users VALUES (?)').run(PRIVATE);
    await assert.rejects(createBackup(output), /拒绝覆盖/);
  } finally {
    db.close();
  }
  assert.deepEqual(fs.readFileSync(file), original);
  assert.deepEqual(fs.readdirSync(output), [basename(file)]);
});

test('并发创建同名备份时仅有一次成功，保留一个可校验文件', async context => {
  const { output, createBackup, verifyBackup } = fixedTimeBackup(context);
  const results = await Promise.allSettled([createBackup(output), createBackup(output)]);
  const created = results.filter(result => result.status === 'fulfilled');
  assert.equal(created.length, 1);
  assert.match(results.find(result => result.status === 'rejected').reason.message, /拒绝覆盖/);
  assert.deepEqual(fs.readdirSync(output), [basename(created[0].value)]);
  assert.equal(verifyBackup(created[0].value), true);
});

test('只读校验独立 WAL 格式文件，不需要源库、不改文件、不生成辅助文件', context => {
  const { root, data, cli } = sandbox(context);
  const file = join(root, PRIVATE + ' #2%.db');
  withDatabase(file, db => db.exec('PRAGMA journal_mode = WAL;'));
  const before = fs.readFileSync(file);
  const modified = fs.statSync(file).mtimeMs;
  const names = fs.readdirSync(root);
  assert.equal(cli('verify', file).status, 0);
  assert.deepEqual(fs.readdirSync(root), names);
  assert.deepEqual(fs.readFileSync(file), before);
  assert.equal(fs.statSync(file).mtimeMs, modified);
  assert.equal(fs.existsSync(data), false);
  fs.writeFileSync(file + '-wal', PRIVATE);
  assert.equal(cli('verify', file).status, 1);
  assert.equal(fs.readFileSync(file + '-wal', 'utf8'), PRIVATE);
});

test('拒绝非数据库、空文件、目录和以视图冒充的项目表', context => {
  const { root, source, output, cli } = sandbox(context);
  const invalid = join(root, PRIVATE + '.db');
  for (const content of ['', PRIVATE]) {
    fs.writeFileSync(invalid, content);
    assert.equal(cli('verify', invalid).status, 1);
  }
  assert.equal(cli('verify', root).status, 1);
  withDatabase(source, db => db.exec('DROP TABLE item_checks; CREATE VIEW item_checks AS SELECT 1 AS id;'));
  const result = cli('verify', source);
  assert.equal(result.status, 1);
  assert.match(result.stderr, /缺少 LifeCost 项目表 item_checks/);
  assert.equal(cli('create', output).status, 1);
  assert.deepEqual(fs.readdirSync(output), []);
});

test('integrity_check 失败时不泄露 SQLite 诊断内容，并清理临时快照', context => {
  const { source, output, cli } = sandbox(context);
  withDatabase(source, db => db.exec(`
    CREATE INDEX ${PRIVATE} ON users(email);
    INSERT INTO users VALUES ('indexed-fixture');
  `));
  const bytes = fs.readFileSync(source);
  const offset = bytes.indexOf('indexed-fixture');
  assert.ok(offset >= 0 && offset < bytes.lastIndexOf('indexed-fixture'));
  bytes[offset] ^= 1;
  fs.writeFileSync(source, bytes);
  for (const args of [['verify', source], ['create', output]]) {
    const result = cli(...args);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /integrity_check/);
  }
  assert.deepEqual(fs.readdirSync(output), []);
});
