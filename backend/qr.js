const { createHash, randomBytes, randomInt } = require('node:crypto');
const QRCode = require('qrcode');
const { db } = require('./db');

const origin = 'https://cost.mcylyr.cn';
const randomKey = () => randomBytes(32).toString('base64url');
const validKey = value => typeof value === 'string' && /^[\w-]{43}$/.test(value);
const hash = value => createHash('sha256').update(value).digest('hex');

function browserName(agent = '') {
  if (agent.includes('Edg/')) return 'Microsoft Edge';
  if (agent.includes('Firefox/')) return 'Firefox';
  if (agent.includes('Chrome/')) return 'Chrome';
  if (agent.includes('Safari/')) return 'Safari';
  return '网页浏览器';
}

function describe(row) {
  return {
    origin, browser: row.browser, status: row.status,
    verificationCode: row.verification_code, expiresAt: new Date(row.expires_at).toISOString(),
    remainingMs: Math.max(0, row.expires_at - Date.now()),
  };
}

module.exports = async function qrRoutes(app, { issueLogin, ok, transaction, limitIp }) {
  const error = (reply, code, msg) => reply.code(code).send({ code, msg });
  const invalid = reply => error(reply, 410, '二维码已失效，请刷新');
  app.addHook('onRequest', async (req, reply) => {
    reply.header('Cache-Control', 'no-store');
  });

  app.post('/create', async (req, reply) => {
    if (!limitIp(req, reply, 'qr', 30, '二维码刷新过于频繁，请稍后重试')) return reply;
    const previous = req.body?.previous;
    if (previous !== undefined && (!validKey(previous?.id) || !validKey(previous?.claimKey))) {
      return error(reply, 400, '二维码刷新参数无效');
    }
    const id = randomKey();
    const claimKey = randomKey();
    const code = String(randomInt(1000000)).padStart(6, '0');
    const image = await QRCode.toDataURL(`${origin}/login/qr#${id}`, { width: 300, margin: 4 });
    const row = transaction(() => {
      const now = Date.now();
      db.prepare('DELETE FROM qr_sessions WHERE expires_at <= ?').run(now);
      // 刷新时一并撤销原浏览器的旧码，避免两张码同时有效。
      if (previous) cancel(previous);
      return db.prepare(`
        INSERT INTO qr_sessions (id, claim_hash, verification_code, browser, expires_at)
        VALUES (?, ?, ?, ?, ?) RETURNING *
      `).get(id, hash(claimKey), code, browserName(req.headers['user-agent']), now + 120000);
    });
    return ok({ id, claimKey, image, ...describe(row) });
  });

  app.post('/inspect', { preHandler: app.authenticate }, async (req, reply) => {
    const { id } = req.body || {};
    if (!validKey(id)) return invalid(reply);
    const row = db.prepare(`
      UPDATE qr_sessions SET status = 'scanned', user_id = ?
      WHERE id = ? AND expires_at > ? AND
        (status = 'waiting' OR (status = 'scanned' AND user_id = ?)) RETURNING *
    `).get(req.userId, id, Date.now(), req.userId);
    return row ? ok(describe(row)) : invalid(reply);
  });

  app.post('/decide', { preHandler: app.authenticate }, async (req, reply) => {
    const { id, approve } = req.body || {};
    if (!validKey(id) || typeof approve !== 'boolean') return error(reply, 400, '授权参数无效');
    const row = db.prepare(`
      UPDATE qr_sessions SET status = ? WHERE id = ? AND user_id = ?
        AND status = 'scanned' AND expires_at > ? RETURNING *
    `).get(approve ? 'approved' : 'rejected', id, req.userId, Date.now());
    return row ? ok(describe(row)) : invalid(reply);
  });

  app.post('/poll', async (req, reply) => {
    const { id, claimKey } = req.body || {};
    if (!validKey(id) || !validKey(claimKey)) return invalid(reply);
    const keyHash = hash(claimKey);
    const now = Date.now();
    const row = db.prepare(`
      SELECT status FROM qr_sessions WHERE id = ? AND claim_hash = ? AND expires_at > ?
    `).get(id, keyHash, now);
    if (!row || row.status === 'consumed') return invalid(reply);
    if (row.status !== 'approved') return ok(row);
    const login = transaction(() => {
      const consumed = db.prepare(`
        UPDATE qr_sessions SET status = 'consumed'
        WHERE id = ? AND claim_hash = ? AND status = 'approved' AND expires_at > ? RETURNING user_id
      `).get(id, keyHash, Date.now());
      return consumed && issueLogin(consumed.user_id);
    });
    return login ? ok({ status: 'approved', ...login }) : invalid(reply);
  });

  function cancel({ id, claimKey }) {
    db.prepare('DELETE FROM qr_sessions WHERE id = ? AND claim_hash = ?').run(id, hash(claimKey));
  }

  app.post('/cancel', async (req, reply) => {
    const { id, claimKey } = req.body || {};
    if (!validKey(id) || !validKey(claimKey)) return invalid(reply);
    cancel({ id, claimKey });
    return ok();
  });
};
