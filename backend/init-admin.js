// 首次部署时在服务器本机运行。密码只从标准输入读取，不写入命令行、日志或文件。
const { readFileSync } = require('node:fs');
const { randomBytes } = require('node:crypto');

async function main() {
  if (process.argv.length !== 3 || process.stdin.isTTY || !process.env.LIFECOST_DATA_DIR?.trim()) {
    console.error('请指定 LIFECOST_DATA_DIR，通过管道传入一行密码，并执行 node init-admin.js 管理员邮箱');
    process.exitCode = 2;
    return;
  }
  const password = readFileSync(0, 'utf8').replace(/\r?\n$/, '');
  const { db } = require('./db');
  try {
    const auth = require('./auth')(randomBytes(32));
    const status = await auth.createInitialAdmin(process.argv[2], password);
    if (status === 'created') {
      console.log('管理员账号已创建');
      return;
    }
    const reason = { exists: '已有管理员', occupied: '该邮箱已注册', invalid: '邮箱或密码格式无效' };
    console.error(reason[status] || '无法创建管理员');
    process.exitCode = 1;
  } finally {
    db.close();
  }
}

main().catch(() => {
  console.error('管理员初始化失败，请核对数据库路径和权限。');
  process.exitCode = 1;
});
