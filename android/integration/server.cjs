const { mkdtempDisposableSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { randomBytes } = require('node:crypto');

async function start() {
  const temp = mkdtempDisposableSync(join(tmpdir(), 'lifecost-mobile-'));
  process.env.LIFECOST_DATA_DIR = temp.path;
  process.env.JWT_SECRET = randomBytes(32).toString('hex');
  process.env.REGISTRATION_ENABLED = 'true';
  process.env.ADMIN_KEY = '';
  process.env.LIFECOST_WEB_DIR = join(temp.path, 'no-web');
  try {
    const app = await require('../../backend/server')();
    const { db } = require('../../backend/db');
    try {
      const origin = await app.listen({ host: '127.0.0.1', port: 0 });
      console.log(origin);
      process.stdin.resume();
      await new Promise(resolve => process.stdin.once('end', resolve));
    } finally {
      await app.close();
      db.close();
    }
  } finally {
    temp.remove();
  }
}

start().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
