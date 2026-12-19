// app.js - LifeCost 网页端逻辑（Alpine.js，无构建步骤）
// 生产环境与后端同源部署，直接用当前 origin
const API = location.origin;

// 常见分类的 emoji 映射（DB 分类无图标字段，前端按名称映射，未命中回退前两字）
const CAT_EMOJI = {
  餐饮: '🍜', 交通: '🚌', 购物: '🛍️', 娱乐: '🎮', 医疗: '💊', 住房: '🏠',
  水电: '💡', 通讯: '📱', 教育: '📚', 工资: '💰', 奖金: '🎉', 红包: '🧧',
  投资: '📈', 兼职: '💼', 其他支出: '🧾', 其他收入: '🧾',
};
function catEmoji(name) {
  if (!name) return '❔';
  return CAT_EMOJI[name] || String(name).slice(0, 2);
}

function monthStart(month) { return month + '-01'; }

function monthEnd(month) {
  const [y, m] = month.split('-').map(Number);
  const last = new Date(y, m, 0).getDate();
  return `${month}-${String(last).padStart(2, '0')}`;
}

function todayStr() {
  const d = new Date();
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

// 与注册接口保持一致，避免提交浏览器允许的单段域名或空白分段。
function validEmail(email) {
  const parts = email.split('@');
  if (email.length > 254 || parts.length !== 2) return false;
  const [local, domain] = parts;
  if (local.length > 64 || !local.split('.').every(part => /^[a-z0-9!#$%&'*+/=?^_`{|}~-]+$/i.test(part))) return false;
  const labels = domain.split('.');
  return labels.length >= 2 && labels.every(label => /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/i.test(label));
}

function defaultFilter() {
  return { account_id: 0, category_id: 0, month: todayStr().slice(0, 7), type: '', q: '' };
}

function filterQuery(filter) {
  const params = new URLSearchParams();
  if (filter.month) {
    params.set('start', monthStart(filter.month));
    params.set('end', monthEnd(filter.month));
  }
  for (const key of ['account_id', 'category_id', 'type', 'q']) {
    if (filter[key]) params.set(key, filter[key]);
  }
  return params;
}

function app() {
  let activeQr = null;
  let pollTimer;
  let countdown;
  let requestVersion = 0;
  let listVersion = 0;
  let inventoryVersion = 0;
  let statsVersion = 0;
  let profileVersion = 0;
  let trashVersion = 0;
  let transactionId;
  let itemId;
  // 旧服务端只按同步标识返回 duplicated，未核对内容。记录本次表单是否提交过不同版本。
  let submission;
  const synced = () => '已同步 ' + new Date().toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' });
  const cancelSession = session => fetch('/api/auth/qr/cancel', {
    method: 'POST', keepalive: true, headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(session),
  }).catch(() => {});

  return {
    token: localStorage.getItem('lifecost_token') || '',
    // ---- 登录/注册 ----
    authMode: 'login',
    registrationOpen: false,
    qrImage: '',
    qrCode: '',
    qrSeconds: 0,
    qrStatus: '',
    qrLoading: false,
    authEmail: '',
    authPassword: '',
    authMsg: '',
    authLoading: false,
    // ---- 数据 ----
    accounts: [],
    categories: [],
    itemCategories: [],
    transactions: [],
    loadingList: false,
    listError: '',
    summary: { income: 0, expense: 0, net: 0, count: 0 },
    // ---- 页面状态 ----
    tab: 'list',
    filter: defaultFilter(),
    downloading: false,
    downloadError: '',
    form: { type: 'expense', category_id: 0, account_id: 0, amount: null, date: todayStr(), description: '' },
    formMsg: '',
    saving: false,
    // ---- 统计 ----
    statsMonth: todayStr().slice(0, 7),
    statsSummary: { income: 0, expense: 0, net: 0 },
    catStats: [],
    dailyExpenses: [],
    statsError: '',
    report: { trend: [] },
    budgetDraft: '',
    budgetEditing: false,
    budgetError: '',
    budgetSaving: false,
    statsLoading: false,
    // ---- 管理 ----
    loginEmail: '',
    isAdmin: false,
    profileLoading: false,
    profileError: '',
    trash: [],
    trashLoading: false,
    trashMore: false,
    trashError: '',
    preferences: {},
    settingsError: '',
    authNotice: '',
    // ---- 同步 ----
    syncing: false,
    syncLabel: '正在连接',

    // ---- 库存 ----
    invCategory: 0,
    invQuery: '',
    invAlert: '',
    invLoading: false,
    history: [],
    historyError: '',
    historyLoading: false,
    checkNote: '',
    checkDate: '',
    itemVersion: '',
    invItems: [],
    invSummary: { total: 0, expired: [], expiring: [], lowStock: [] },
    invError: '',
    invMsg: '',
    checkSheet: null,        // 当前盘点的物品对象
    checkQty: '',           // 盘点输入数量
    showTxForm: false,       // 记一笔弹窗
    showItemForm: false,     // 添加/编辑物品弹窗
    itemFormCat: 0,         // 添加物品的分类
    editingItemId: 0,        // >0 表示编辑模式（复用添加物品表单）
    editTx: null,            // 当前编辑的交易对象
    editTxForm: { type: 'expense', category_id: 0, account_id: 0, amount: null, date: '', description: '' },
    itemForm: { name: '', quantity: 1, unit: '个', location: '', expire_date: '', threshold: 0, note: '' },

    async init() {
      if (sessionStorage.getItem('lifecost_expired')) {
        sessionStorage.removeItem('lifecost_expired');
        this.authMsg = '登录已过期，请重新登录';
      }
      this.authNotice = sessionStorage.getItem('lifecost_notice') || '';
      sessionStorage.removeItem('lifecost_notice');
      const checkSession = () => {
        if ((localStorage.getItem('lifecost_token') || '') === this.token) return true;
        this.token = '';
        this.resetLoginAccount();
        location.reload();
        return false;
      };
      window.addEventListener('storage', event => {
        if (event.key === null || event.key === 'lifecost_token') checkSession();
      });
      window.addEventListener('pagehide', () => this.stopQr());
      window.addEventListener('pageshow', event => {
        if (!event.persisted || !checkSession()) return;
        if (this.authMode === 'qr' && !this.token) this.startQr();
        if (this.tab === 'settings') this.loadProfile();
      });
      if (this.token) return this.fullSync();
      try {
        const res = await fetch(API + '/api/auth/status');
        const body = await res.json();
        if (body.code === 0) this.registrationOpen = !!body.data.registrationOpen;
        if (!this.registrationOpen && this.authMode === 'register') this.authMode = 'login';
      } catch (e) { /* 服务器不可达时不影响界面展示 */ }
    },

    fmt(n) {
      return Number(n || 0).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
    },
    pct(v, total) { return total > 0 ? ((v / total) * 100).toFixed(1) + '%' : '0%'; },
    todayStr,
    catEmoji,
    get expenseTotal() { return this.catStats.reduce((s, c) => s + c.total, 0); },
    get filterMonthLabel() { return this.filter.month || '全部'; },
    get filterCategories() {
      return this.categories.filter(category => !this.filter.type || category.type === this.filter.type);
    },
    get reportMax() {
      return Math.max(0.01, ...(this.report?.trend || []).flatMap(period => [period.income, period.expense]));
    },
    get budgetText() {
      if (!this.report?.amount) return '设置当月预算，在支出达到 80% 时提醒。';
      const { remaining, status } = this.report;
      if (status === 'over') return '已超支 ¥' + this.fmt(-remaining);
      if (status === 'reached') return '预算已用完';
      return (status === 'warning' ? '即将用完 · ' : '') + '还可支出 ¥' + this.fmt(remaining);
    },

    // 环形图 conic-gradient（颜色做白名单校验，防脏数据注入样式）
    get donutGradient() {
      const total = this.expenseTotal;
      if (total <= 0) return 'rgba(148,163,184,0.14) 0% 100%';
      let cum = 0;
      const stops = this.catStats.map((s) => {
        const start = (cum / total) * 100;
        cum += s.total;
        const end = (cum / total) * 100;
        const color = /^#[0-9a-fA-F]{3,8}$/.test(s.color || '') ? s.color : '#64748b';
        return `${color} ${start.toFixed(2)}% ${end.toFixed(2)}%`;
      });
      stops.push('rgba(148,163,184,0.14) ' + ((cum / total) * 100).toFixed(2) + '% 100%');
      return stops.join(', ');
    },

    // 每日支出趋势（当月按天聚合）
    get trendDays() {
      if (!this.statsMonth) return [];
      const [y, m] = this.statsMonth.split('-').map(Number);
      const last = new Date(y, m, 0).getDate();
      const byDay = {};
      for (const entry of this.dailyExpenses) {
        byDay[Number(entry.date.slice(8, 10))] = entry.expense;
      }
      const days = [];
      for (let d = 1; d <= last; d++) {
        const iso = this.statsMonth + '-' + String(d).padStart(2, '0');
        days.push({
          day: d,
          expense: Math.round((byDay[d] || 0) * 100) / 100,
          isToday: iso === todayStr(),
          showLabel: (d - 1) % 5 === 0,
        });
      }
      return days;
    },
    get trendTotal() { return this.trendDays.reduce((s, d) => s + d.expense, 0); },
    get trendMax() { return Math.max(0.01, ...this.trendDays.map((d) => d.expense)); },

    async api(path, options = {}, downloadName = '') {
      const token = this.token;
      const res = await fetch(API + path, {
        signal: AbortSignal.timeout(downloadName ? 60000 : 20000),
        ...options,
        headers: {
          ...(options.body ? { 'Content-Type': 'application/json' } : {}),
          ...(token ? { Authorization: 'Bearer ' + token } : {}),
          ...(options.headers || {}),
        },
      });
      if (res.status === 401 && token && token === this.token) {
        this.logout(true);
        throw new Error('登录已过期');
      }
      if (downloadName && res.ok) {
        const blob = await res.blob();
        if (token !== this.token) return;
        const link = document.createElement('a');
        link.href = URL.createObjectURL(blob);
        link.download = downloadName;
        document.body.append(link);
        link.click();
        link.remove();
        setTimeout(() => URL.revokeObjectURL(link.href), 60000);
        return;
      }
      const body = await res.json().catch(() => ({}));
      if (!res.ok || body.code !== 0) throw new Error(body.msg || '暂时无法连接服务，请稍后重试');
      return body.data;
    },

    stopQr() {
      ++requestVersion;
      clearTimeout(pollTimer);
      clearInterval(countdown);
      if (activeQr) cancelSession(activeQr);
      activeQr = null;
      this.qrImage = '';
      this.qrCode = '';
      this.qrSeconds = 0;
      this.qrLoading = false;
    },

    switchAuth(mode) {
      if (this.authLoading || mode === this.authMode) return;
      this.stopQr();
      this.authMode = mode;
      this.authMsg = '';
      this.authNotice = '';
      this.authPassword = '';
      if (mode === 'qr') this.startQr();
    },

    async startQr() {
      if (this.qrLoading || this.token || this.authMode !== 'qr') return;
      // 刷新请求携带旧会话，服务端在签发新码时同步撤销旧码。
      const previous = activeQr;
      activeQr = null;
      this.stopQr();
      const version = requestVersion;
      this.qrLoading = true;
      this.qrStatus = '正在生成二维码…';
      try {
        const data = await this.api('/api/auth/qr/create', {
          method: 'POST', body: JSON.stringify(previous ? { previous } : {}),
        });
        const session = { id: data.id, claimKey: data.claimKey };
        if (version !== requestVersion) { cancelSession(session); return; }
        activeQr = session;
        this.qrImage = data.image;
        this.qrCode = data.verificationCode;
        this.qrStatus = '打开已登录的 LifeCost，点右上角的「扫一扫」';
        // 以服务器剩余时长计时，电脑时钟偏差不会让新码一出现就过期。
        const remaining = data.remainingMs ?? (Date.parse(data.expiresAt) - Date.now());
        const deadline = performance.now() + remaining;
        const tick = () => {
          this.qrSeconds = Math.max(0, Math.ceil((deadline - performance.now()) / 1000));
          if (!this.qrSeconds) {
            this.stopQr();
            this.qrStatus = '二维码已过期，请刷新';
          }
        };
        countdown = setInterval(tick, 1000);
        tick();
        const poll = async () => {
          if (version !== requestVersion) return;
          try {
            const result = await this.api('/api/auth/qr/poll', { method: 'POST', body: JSON.stringify(session) });
            if (version !== requestVersion) return;
            if (result.status === 'approved') {
              activeQr = null;
              await this.finishLogin(result.token);
              return;
            }
            if (result.status === 'rejected') {
              this.stopQr();
              this.qrStatus = '手机已拒绝登录，可刷新后重试';
              return;
            }
            if (result.status === 'scanned') this.qrStatus = '已扫码，请在手机上核对数字并确认';
            pollTimer = setTimeout(poll, 2000);
          } catch (error) {
            if (version !== requestVersion) return;
            this.stopQr();
            this.qrStatus = error.message;
          }
        };
        if (version === requestVersion) pollTimer = setTimeout(poll, 2000);
      } catch (error) {
        if (previous) cancelSession(previous);
        if (version === requestVersion) this.qrStatus = error.message;
      } finally {
        if (version === requestVersion) this.qrLoading = false;
      }
    },

    resetLoginAccount() {
      ++profileVersion;
      this.loginEmail = '';
      this.isAdmin = false;
      this.profileLoading = false;
      this.profileError = '';
      this.preferences = {};
      this.settingsError = '';
    },

    async finishLogin(token) {
      try {
        localStorage.setItem('lifecost_token', token);
      } catch {
        throw new Error('无法保存登录状态，请允许浏览器存储后重试');
      }
      this.stopQr();
      this.resetLoginAccount();
      this.token = token;
      this.authEmail = '';
      this.authPassword = '';
      this.authMode = 'login';
      await this.fullSync();
    },

    async submitAuth() {
      if (this.authLoading || this.authMode === 'qr') return;
      this.authMsg = '';
      this.authLoading = true;
      try {
        const path = this.authMode === 'login' ? '/api/auth/login' : '/api/auth/register';
        const data = await this.api(path, {
          method: 'POST',
          body: JSON.stringify({ email: this.authEmail.trim(), password: this.authPassword }),
        });
        await this.finishLogin(data.token);
      } catch (e) {
        this.authMsg = e.message;
      } finally {
        this.authLoading = false;
      }
    },

    logout(expired = false, notice = '') {
      this.stopQr();
      if (!expired && !notice && this.token) {
        fetch('/api/auth/logout', { method: 'POST', keepalive: true,
          headers: { Authorization: 'Bearer ' + this.token } }).catch(() => {});
      }
      if (localStorage.getItem('lifecost_token') === this.token) localStorage.removeItem('lifecost_token');
      this.token = '';
      this.resetLoginAccount();
      if (expired) sessionStorage.setItem('lifecost_expired', '1');
      if (notice) sessionStorage.setItem('lifecost_notice', notice);
      location.reload();
    },

    async download(format) {
      if (this.downloading) return;
      if (format === 'json' && !confirm('将下载包含回收站、账户和盘点历史在内的个人数据。文件未加密，请妥善保存。')) return;
      this.downloadError = '';
      this.downloading = true;
      try {
        if (format === 'csv') {
          await this.api('/api/export/transactions.csv?' + filterQuery(this.filter), {}, `LifeCost-${this.filter.month || 'all'}.csv`);
        } else {
          await this.api('/api/export/ledger.json', {}, `LifeCost-${todayStr()}.json`);
        }
      } catch (error) {
        this.downloadError = error.message;
      } finally {
        this.downloading = false;
      }
    },

    loadSettings() {
      return Promise.all([this.loadProfile(), this.loadTrash()]);
    },

    async loadProfile() {
      const token = this.token;
      if (!token || this.tab !== 'settings') return;
      const version = ++profileVersion;
      this.loginEmail = '';
      this.isAdmin = false;
      this.profileError = '';
      this.profileLoading = true;
      try {
        const data = await this.api('/api/auth/me');
        if (version !== profileVersion || token !== this.token) return;
        if (typeof data?.email !== 'string' || !data.email.trim()) throw new Error();
        this.loginEmail = data.email.trim();
        this.isAdmin = data.isAdmin === true;
      } catch {
        if (version === profileVersion && token === this.token) this.profileError = '登录邮箱加载失败';
      } finally {
        if (version === profileVersion) this.profileLoading = false;
      }
    },

    get settingsTitle() {
      const { kind, id } = this.preferences;
      if (kind === 'email') return '修改登录邮箱';
      if (kind === 'password') return '修改登录密码';
      return (id ? '编辑' : '添加') + ({ accounts: '账户', categories: '收支分类', 'item-categories': '物品分类' })[kind];
    },

    openSettings(kind, account = null) {
      this.settingsError = '';
      this.preferences = {
        kind, id: account?.id, name: account?.name || '', type: account?.type || (kind === 'accounts' ? 'cash' : 'expense'),
        initial_balance: account?.initial_balance ?? 0, version: account?.updated_at,
        newEmail: '', currentPassword: '', newPassword: '', repeatPassword: '',
      };
    },

    async saveSettings() {
      if (this.saving || !this.preferences.kind) return;
      const values = this.preferences;
      const token = this.token;
      this.settingsError = '';
      this.saving = true;
      try {
        if (values.kind === 'email') {
          const newEmail = values.newEmail.trim();
          const { currentPassword } = values;
          if (!validEmail(newEmail)) throw new Error('请填写有效的新邮箱');
          if (newEmail.toLowerCase() === this.loginEmail.toLowerCase()) throw new Error('新邮箱不能与当前邮箱相同');
          if (!currentPassword.trim()) throw new Error('请填写当前密码');
          const result = await this.api('/api/auth/email', {
            method: 'POST', body: JSON.stringify({ currentPassword, newEmail }),
          });
          if (token !== this.token) return;
          if (result?.reloginRequired !== true) throw new Error('无法确认修改结果，请刷新后核对登录邮箱');
          this.logout(false, '邮箱已修改，请使用新邮箱登录');
          return;
        }
        if (values.kind === 'password') {
          const { currentPassword, newPassword, repeatPassword } = values;
          if (newPassword !== repeatPassword) throw new Error('两次输入的新密码不一致');
          await this.api('/api/auth/password', { method: 'POST', body: JSON.stringify({ currentPassword, newPassword }) });
          if (token === this.token) this.logout(false, '密码已修改，请使用新密码登录');
          return;
        }
        const payload = { name: values.name.trim() };
        if (!payload.name) throw new Error('请填写名称');
        if (values.kind !== 'item-categories') payload.type = values.type;
        if (values.kind === 'accounts') {
          if (!Number.isFinite(values.initial_balance)) throw new Error('请填写初始余额');
          payload.initial_balance = values.initial_balance;
          payload.expected_updated_at = values.version;
        }
        await this.api('/api/' + values.kind + (values.id ? '/' + values.id : ''), {
          method: values.id ? 'PUT' : 'POST', body: JSON.stringify(payload),
        });
        this.preferences = {};
        await this.fullSync();
      } catch (error) {
        if (token === this.token) this.settingsError = error.message;
      } finally {
        this.saving = false;
      }
    },

    async loadTrash(append = false) {
      const version = ++trashVersion;
      this.trashLoading = true;
      this.trashError = '';
      try {
        const data = await this.api('/api/trash?offset=' + (append ? this.trash.length : 0));
        if (version !== trashVersion) return;
        this.trash = append ? this.trash.concat(data.list) : data.list;
        this.trashMore = data.hasMore;
      } catch (error) {
        if (version === trashVersion) this.trashError = error.message;
      } finally {
        if (version === trashVersion) this.trashLoading = false;
      }
    },

    async restore(record) {
      if (this.saving || !confirm('恢复这条' + (record.kind === 'items' ? '物品及盘点历史' : '账单并重新计入余额') + '？')) return;
      this.saving = true;
      try {
        await this.api(`/api/${record.kind}/${record.id}/restore`, {
          method: 'POST', body: JSON.stringify({ expected_updated_at: record.updated_at }),
        });
        await this.fullSync();
      } catch (error) {
        this.trashError = error.message;
      } finally {
        this.saving = false;
      }
    },

    async createRecord(path, payload) {
      const body = JSON.stringify(payload);
      if (submission?.id !== payload.sync_id) submission = { id: payload.sync_id, body };
      if (submission.body !== body) submission.changed = true;
      const result = await this.api(path, { method: 'POST', body });
      if (result?.duplicated && !result.verified && submission.changed) {
        throw new Error('上次提交已保存，无法确认本次修改。请刷新核对原记录。');
      }
      submission = null;
    },

    async fullSync() {
      this.syncing = true;
      try {
        const [accounts, categories, itemCategories] = await Promise.all([
          this.api('/api/accounts'), this.api('/api/categories'), this.api('/api/item-categories'),
        ]);
        this.accounts = accounts;
        this.categories = categories;
        this.itemCategories = itemCategories;
        if (!accounts.some(account => account.id === this.form.account_id)) this.form.account_id = accounts[0]?.id || 0;
        if (!accounts.some(account => account.id === this.filter.account_id)) this.filter.account_id = 0;
        if (!this.filterCategories.some(category => category.id === this.filter.category_id)) this.filter.category_id = 0;
        this.setType(this.form.type);
        await this.loadTransactions();
        if (this.tab === 'stats') await this.loadStats();
        if (this.tab === 'inv' && await this.loadInventory() === undefined) return;
        if (this.tab === 'settings') await this.loadSettings();
        if (this.loadingList || (this.tab === 'stats' && this.statsLoading) ||
            (this.tab === 'settings' && (this.trashLoading || this.profileLoading))) return;
        const failed = this.listError || (this.tab === 'stats' && this.statsError) ||
          (this.tab === 'inv' && this.invError) || (this.tab === 'settings' && (this.trashError || this.profileError));
        this.syncLabel = failed ? '同步失败' : synced();
      } catch (e) {
        this.syncLabel = '同步失败';
        if (!this.token) return;
        console.error(e);
      } finally {
        this.syncing = false;
      }
    },

    setType(type, target = this.form) {
      target.type = type;
      const available = this.categories.filter(category => category.type === type);
      if (!available.some(category => category.id === target.category_id)) {
        target.category_id = available[0]?.id || 0;
      }
    },

    async loadTransactions(append = false) {
      const version = ++listVersion;
      this.loadingList = true;
      this.listError = '';
      const params = filterQuery(this.filter);
      params.set('limit', 50);
      params.set('offset', append ? this.transactions.length : 0);
      try {
        const data = await this.api('/api/transactions?' + params);
        if (version !== listVersion) return;
        this.transactions = append
          ? [...new Map([...this.transactions, ...data.list].map(row => [row.id, row])).values()]
          : data.list;
        this.summary = data.summary;
      } catch (error) {
        if (version !== listVersion) return;
        if (!append) {
          this.transactions = [];
          this.summary = { income: 0, expense: 0, net: 0, count: 0 };
        }
        this.listError = error.message;
      } finally {
        if (version === listVersion) this.loadingList = false;
      }
    },

    resetFilter() {
      this.filter = defaultFilter();
      this.loadTransactions();
    },

    openTransaction(original = null) {
      if (this.saving) return;
      const source = original || this.form;
      this.form = {
        type: source.type, category_id: source.category_id,
        account_id: original?.account_id || this.filter.account_id || source.account_id,
        amount: original?.amount ?? null, date: todayStr(), description: original?.description || '',
      };
      transactionId = null;
      this.formMsg = '';
      this.showTxForm = true;
    },

    async addTransaction() {
      if (this.saving) return;
      this.formMsg = '';
      if (!this.form.amount || this.form.amount <= 0) { this.formMsg = '请输入正确的金额'; return; }
      if (!this.form.category_id) { this.formMsg = '请选择分类'; return; }
      this.saving = true;
      try {
        transactionId ??= crypto.randomUUID();
        await this.createRecord('/api/transactions', {
          sync_id: transactionId,
          account_id: this.form.account_id,
          category_id: this.form.category_id,
          type: this.form.type,
          amount: this.form.amount,
          description: this.form.description.trim(),
          date: this.form.date,
        });
        transactionId = null;
        this.form.amount = null;
        this.form.description = '';
        this.showTxForm = false;
        await this.fullSync();
      } catch (e) {
        this.formMsg = e.message;
      } finally {
        this.saving = false;
      }
    },

    async removeRecord(kind, record) {
      if (this.saving || !confirm('确定移到回收站吗？可在「管理」中恢复。')) return;
      this.saving = true;
      try {
        const params = new URLSearchParams({ expected_updated_at: record.updated_at });
        await this.api(`/api/${kind}/${record.id}?${params}`, { method: 'DELETE' });
        await this.fullSync();
      } catch (e) {
        alert(e.message);
      } finally {
        this.saving = false;
      }
    },

    // ---- 编辑交易（弹窗复用记账表单的字段布局）----
    startEditTx(t) {
      if (this.saving) return;
      this.editTx = t;
      this.editTxForm = {
        type: t.type,
        category_id: t.category_id,
        account_id: t.account_id,
        amount: t.amount,
        date: t.date,
        description: t.description || '',
      };
    },

    switchEditTxType(type) {
      this.setType(type, this.editTxForm);
    },

    async saveEditTx() {
      if (this.saving) return;
      const f = this.editTxForm;
      if (!f.amount || f.amount <= 0) { alert('请输入正确的金额'); return; }
      if (!f.category_id) { alert('请选择分类'); return; }
      this.saving = true;
      try {
        await this.api('/api/transactions/' + this.editTx.id, {
          method: 'PUT',
          body: JSON.stringify({
            expected_updated_at: this.editTx.updated_at,
            account_id: f.account_id,
            category_id: f.category_id,
            type: f.type,
            amount: f.amount,
            description: f.description.trim(),
            date: f.date,
          }),
        });
        this.editTx = null;
        await this.fullSync();
      } catch (e) {
        alert(e.message);
      } finally {
        this.saving = false;
      }
    },

    async loadStats(selected = this.statsMonth) {
      const version = ++statsVersion;
      this.statsMonth = selected;
      if (!this.statsMonth) this.statsMonth = todayStr().slice(0, 7);
      const month = this.statsMonth;
      this.statsError = '';
      this.statsLoading = true;
      this.budgetEditing = false;
      this.budgetError = '';
      this.report = { trend: [] };
      this.statsSummary = { income: 0, expense: 0, net: 0 };
      this.dailyExpenses = [];
      this.catStats = [];
      try {
        const params = new URLSearchParams({ start: monthStart(this.statsMonth), end: monthEnd(this.statsMonth) });
        const [sum, cats, report] = await Promise.all([
          this.api('/api/stats/summary?' + params.toString()),
          this.api('/api/stats/by-category?type=expense&' + params.toString()),
          this.api('/api/budgets/' + month),
        ]);
        if (version !== statsVersion) return;
        this.statsSummary = sum;
        this.catStats = cats;
        this.dailyExpenses = sum.daily;
        this.report = report;
      } catch (e) {
        if (version === statsVersion) this.statsError = e.message;
      } finally {
        if (version === statsVersion) this.statsLoading = false;
      }
    },

    async saveBudget(clear = false) {
      if (this.budgetSaving || !this.report.month) return;
      if (clear && !confirm('移除这个月的预算？已记账单会保留。')) return;
      this.budgetError = '';
      const amount = clear ? null : Number(this.budgetDraft);
      if (!clear && (!Number.isFinite(amount) || amount <= 0 || Math.round(amount * 100) / 100 !== amount)) {
        this.budgetError = '请输入大于零、最多两位小数的预算';
        return;
      }
      const month = this.statsMonth;
      this.budgetSaving = true;
      try {
        const report = await this.api('/api/budgets/' + month, { method: 'PUT', body: JSON.stringify({ amount }) });
        if (month !== this.statsMonth) return;
        this.report = report;
        this.budgetEditing = false;
      } catch (error) {
        if (month === this.statsMonth) this.budgetError = error.message;
      } finally {
        this.budgetSaving = false;
      }
    },

    // ==================== 库存 ====================
    async loadInventory(afterSave = false) {
      const version = ++inventoryVersion;
      this.invLoading = true;
      this.invError = '';
      this.invItems = [];
      this.invSummary = { total: 0, expired: [], expiring: [], lowStock: [] };
      const params = new URLSearchParams();
      if (this.invCategory) params.set('category_id', this.invCategory);
      if (this.invQuery.trim()) params.set('q', this.invQuery.trim());
      if (this.invAlert) params.set('expire', this.invAlert);
      try {
        const [summary, items] = await Promise.all([
          this.api('/api/inventory/summary'),
          this.api('/api/items?' + params),
        ]);
        if (version !== inventoryVersion) return;
        this.invSummary = summary;
        this.invItems = items;
        if (afterSave) this.syncLabel = synced();
        return true;
      } catch (e) {
        if (version !== inventoryVersion) return;
        this.invError = (afterSave ? '已保存，刷新库存失败，请勿重复提交。' : '') + e.message;
        this.syncLabel = '同步失败';
        return false;
      } finally {
        if (version === inventoryVersion) this.invLoading = false;
      }
    },

    async addItem() {
      if (this.saving) return;
      this.invMsg = '';
      const f = this.itemForm;
      const catId = this.itemFormCat;
      if (!f.name.trim()) { this.invMsg = '请填写物品名'; return; }
      if (!catId) { this.invMsg = '请选择分类'; return; }
      if (!Number.isFinite(f.quantity) || f.quantity < 0) { this.invMsg = '请输入非负数量'; return; }
      const payload = {
        category_id: catId,
        name: f.name.trim(),
        quantity: Number(f.quantity) || 0,
        unit: f.unit || '个',
        location: f.location,
        expire_date: f.expire_date || null,
        threshold: Number(f.threshold) || 0,
        note: f.note,
      };
      this.saving = true;
      try {
        if (this.editingItemId) {
          // 编辑模式：走 PUT
          await this.api('/api/items/' + this.editingItemId, {
            method: 'PUT',
            body: JSON.stringify({ ...payload, expected_updated_at: this.itemVersion }),
          });
        } else {
          await this.createRecord('/api/items', { sync_id: itemId, ...payload });
        }
        this.cancelEditItem();
        await this.loadInventory(true);
      } catch (e) {
        this.invMsg = e.message;
      } finally {
        this.saving = false;
      }
    },

    // ---- 编辑物品（复用添加物品弹窗表单）----
    startAddItem() {
      if (this.saving) return;
      this.cancelEditItem();     // 清空表单
      itemId = crypto.randomUUID();
      this.invMsg = '';
      this.showItemForm = true;
    },

    startEditItem(it) {
      if (this.saving) return;
      this.editingItemId = it.id;
      this.itemVersion = it.updated_at;
      this.itemFormCat = it.category_id;
      this.itemForm = {
        name: it.name,
        quantity: it.quantity,
        unit: it.unit,
        location: it.location || '',
        expire_date: it.expire_date || '',
        threshold: it.threshold,
        note: it.note || '',
      };
      this.invMsg = '';
      this.showItemForm = true;
    },

    cancelEditItem() {
      this.editingItemId = 0;
      this.itemFormCat = 0;
      this.itemForm = { name: '', quantity: 1, unit: '个', location: '', expire_date: '', threshold: 0, note: '' };
      this.showItemForm = false;
    },

    async openCheck(item) {
      if (this.saving) return;
      this.invMsg = '';
      this.historyLoading = true;
      this.history = [];
      this.historyError = '';
      this.checkNote = '';
      this.checkDate = todayStr();
      this.checkQty = item.quantity;
      const checkId = crypto.randomUUID();
      this.checkSheet = { ...item, checkId };
      try {
        const history = await this.api(`/api/items/${item.id}/checks`);
        if (this.checkSheet?.checkId === checkId) this.history = history;
      } catch (e) {
        if (this.checkSheet?.checkId === checkId) this.historyError = e.message;
      } finally {
        if (this.checkSheet?.checkId === checkId) this.historyLoading = false;
      }
    },

    async doCheck(item, quantity) {
      this.invMsg = '';
      if (this.saving) return;
      if (!Number.isFinite(quantity) || quantity < 0) { this.invMsg = '请输入非负数量'; return; }
      if (!this.checkDate) { this.invMsg = '请选择盘点日期'; return; }
      this.saving = true;
      try {
        await this.createRecord('/api/items/' + item.id + '/check', {
          sync_id: item.checkId,
          expected_updated_at: item.updated_at,
          quantity,
          date: this.checkDate,
          note: this.checkNote.trim(),
        });
        this.checkSheet = null;
        await this.loadInventory(true);
      } catch (e) {
        this.invMsg = e.message;
      } finally {
        this.saving = false;
      }
    },
  };
}
