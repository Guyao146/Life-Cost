const fs = require('node:fs');
const path = require('node:path');
const { DatabaseSync, backup } = require('node:sqlite');
const { pathToFileURL } = require('node:url');

const TABLES = [
  'users', 'accounts', 'categories', 'transactions', 'settings',
  'item_categories', 'items', 'item_checks',
];
const COLLISION = '同名备份或辅助文件已存在，拒绝覆盖。';
const USAGE = `node backup.js create <directory>
node backup.js verify <file>
create 从 LIFECOST_DATA_DIR 或脚本所在目录的 data 读取 lifecost.db。
备份含敏感数据，请选择独立、非公开且支持硬链接的目录。同名文件不会被覆盖。
verify 只校验独立的备份文件，请勿对运行中的数据库使用。`;

class BackupError extends Error {}

function existingFile(file, message) {
  const info = fs.statSync(file, { throwIfNoEntry: false });
  if (!info?.isFile() || !info.size) throw new BackupError(message);
  return fs.realpathSync.native(file);
}

function resolvedPath(target) {
  let parent = target;
  while (!fs.lstatSync(parent, { throwIfNoEntry: false })) {
    if (parent === path.dirname(parent)) throw new BackupError('目录不可用。');
    parent = path.dirname(parent);
  }
  return path.join(fs.realpathSync.native(parent), path.relative(parent, target));
}

function contains(root, target) {
  const relative = path.relative(root, target);
  return !path.isAbsolute(relative) && relative !== '..' && !relative.startsWith('..' + path.sep);
}

function backupDirectory(directory, source, realSource) {
  const requested = path.resolve(directory);
  const output = resolvedPath(requested);
  const data = path.dirname(source);
  const realData = path.dirname(realSource);
  if (contains(data, requested) || contains(requested, data) ||
      contains(realData, output) || contains(output, realData) || output === path.parse(output).root) {
    throw new BackupError('请指定与数据目录相互独立的备份目录。');
  }
  const webRoots = [path.join(__dirname, 'web'), path.join(__dirname, '..', 'web')];
  if (process.env.LIFECOST_WEB_DIR) webRoots.push(path.resolve(process.env.LIFECOST_WEB_DIR));
  for (const web of webRoots) {
    const realWeb = resolvedPath(web);
    if (contains(web, requested) || contains(realWeb, output) ||
        contains(web, source) || contains(realWeb, realSource)) {
      throw new BackupError('源库和备份目录均须位于 Web 目录之外。');
    }
  }
  return output;
}

function hasSidecars(file) {
  return ['-wal', '-shm', '-journal'].some(suffix => fs.lstatSync(file + suffix, { throwIfNoEntry: false }));
}

function checkTables(db) {
  const tables = db.prepare('PRAGMA main.table_list').all().filter(row => row.type === 'table');
  const names = new Set(tables.map(table => table.name));
  const required = [...TABLES];
  if (['auth_versions', 'auth_revocations', 'budgets'].some(name => names.has(name))) {
    required.push('qr_sessions', 'budgets');
  }
  if (names.has('auth_versions') || names.has('auth_revocations')) required.push('auth_versions', 'auth_revocations');
  const missing = required.filter(name => !names.has(name));
  if (missing.length) throw new BackupError(`缺少 LifeCost 项目表 ${missing.join('、')}。`);
}

function verifyBackup(file) {
  const target = existingFile(path.resolve(file), '校验文件不存在、为空或不是普通文件。');
  if (hasSidecars(target)) throw new BackupError('检测到 SQLite 辅助文件，请校验独立的备份文件。');
  const db = new DatabaseSync(pathToFileURL(target).href + '?mode=ro&immutable=1', { readOnly: true });
  try {
    db.exec('PRAGMA trusted_schema = OFF; PRAGMA query_only = ON;');
    const rows = db.prepare('PRAGMA integrity_check').all();
    if (rows.length !== 1 || rows[0].integrity_check !== 'ok') {
      throw new BackupError('SQLite integrity_check 校验失败。');
    }
    checkTables(db);
    if (db.prepare('PRAGMA foreign_key_check').get()) throw new BackupError('SQLite 外键校验失败。');
    return true;
  } finally {
    db.close();
  }
}

async function snapshot(source, destination) {
  const db = new DatabaseSync(source, { readOnly: true, timeout: 5000 });
  try {
    db.exec('PRAGMA trusted_schema = OFF; BEGIN;');
    checkTables(db);
    await backup(db, destination);
  } finally {
    db.close();
  }
}

function publish(staged, destination) {
  if (hasSidecars(destination)) throw new BackupError(COLLISION);
  try {
    fs.linkSync(staged, destination);
  } catch (error) {
    if (error.code === 'EEXIST') throw new BackupError(COLLISION);
    throw new BackupError('无法生成正式备份文件，请检查目录权限和硬链接支持。');
  }
}

async function createBackup(directory) {
  if (!directory?.trim()) throw new BackupError('请显式指定备份目录。');
  const source = path.resolve(process.env.LIFECOST_DATA_DIR || path.join(__dirname, 'data'), 'lifecost.db');
  const realSource = existingFile(source, '源库不存在、为空或不是普通文件。');
  const output = backupDirectory(directory, source, realSource);
  const timestamp = new Date().toISOString().replace(/[-:.]/g, '');
  const destination = path.join(output, `lifecost-${timestamp}.db`);
  if (fs.lstatSync(destination, { throwIfNoEntry: false })) throw new BackupError(COLLISION);
  fs.mkdirSync(output, { recursive: true, mode: 0o700 });
  const temp = fs.mkdtempDisposableSync(path.join(output, '.lifecost-'));
  try {
    const staged = path.join(temp.path, 'snapshot.db');
    fs.writeFileSync(staged, '', { flag: 'wx', mode: 0o600 });
    await snapshot(realSource, staged);
    verifyBackup(staged);
    publish(staged, destination);
    return destination;
  } finally {
    temp.remove();
  }
}

async function main(args) {
  const [command, target] = args;
  if (args.length === 1 && ['-h', '--help'].includes(command)) {
    console.log(USAGE);
  } else if (args.length !== 2 || !['create', 'verify'].includes(command) ||
             !target.trim() || target.startsWith('-')) {
    console.error(USAGE);
    process.exitCode = 2;
  } else if (command === 'create') {
    console.log(path.basename(await createBackup(target)));
  } else {
    verifyBackup(target);
    console.log('校验通过（integrity_check = ok，外键与项目表检查通过）。');
  }
}

if (require.main === module) {
  main(process.argv.slice(2)).catch(error => {
    console.error(error instanceof BackupError ? error.message : '操作失败，请检查数据库文件、目录权限及文件系统支持。');
    process.exitCode = 1;
  });
}

module.exports = { createBackup, verifyBackup };
