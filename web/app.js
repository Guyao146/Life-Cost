// app.js - LifeCost 网页端逻辑（Alpine.js，无构建步骤）
const API = location.origin.includes('localhost') || location.hostname === '127.0.0.1'
  ? location.origin
  : location.origin; // 生产环境同源部署，无需区分

function todayStr() {
  const d = new Date();
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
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

function app() {
  return {
    token: localStorage.getItem('lifecost_token') || '',
    // ---- 登录/注册 ----
    authMode: 'login',
    registrationOpen: true,
    authEmail: '',
    authPassword: '',
    authMsg: '',
    authLoading: false,
    // ---- 数据 ----
    accounts: [],
    categories: [],
    itemCategories: [],
    transactions: [],
    summary: { income: 0, expense: 0, net: 0, count: 0 },
    // ---- 页面状态 ----
    tab: 'list',
    filter: { account_id: 0, month: todayStr().slice(0, 7) },
    form: { type: 'expense', category_id: 0, account_id: 0, amount: null, date: todayStr(), description: '' },
    formMsg: '',
    saving: false,
    // ---- 统计 ----
    statsMonth: todayStr().slice(0, 7),
    statsSummary: { income: 0, expense: 0, net: 0 },
    catStats: [],
    // ---- 同步 ----
    syncing: false,
    syncLabel: '已同步',

    // ---- 库存 ----
    invTab: 'list',          // list | check
    invCategory: 0,
    invItems: [],
    invSummary: { total: 0, expired: [], expiring: [], lowStock: [] },
    invMsg: '',
    checkSheet: null,        // 当前盘点的物品对象
    checkQty: '',           // 盘点输入数量
    itemFormCat: 0,         // 添加物品的分类
    editItem: null,          // 当前编辑的物品对象
    itemForm: { name: '', quantity: 1, unit: '个', location: '', expire_date: '', threshold: 0, note: '' },

    async init() {
      // 读取服务器注册开关（失败时默认视为开放，不影响登录）
      try {
        const res = await fetch(API + '/api/auth/status');
        const body = await res.json();
        if (body.code === 0) this.registrationOpen = !!body.data.registrationOpen;
        if (!this.registrationOpen) this.authMode = 'login';
      } catch (e) { /* 服务器不可达时不影响界面展示 */ }
      if (this.token) await this.fullSync();
    },

    fmt(n) {
      return Number(n || 0).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
    },
    pct(v, total) { return total > 0 ? ((v / total) * 100).toFixed(1) + '%' : '0%'; },
    barPct(v, total) { return total > 0 ? Math.min(100, (v / total) * 100) : 0; },
    todayStr,
    get expenseTotal() { return this.catStats.reduce((s, c) => s + c.total, 0); },
    get filterMonthLabel() { return this.filter.month || '全部'; },

    async api(path, options = {}) {
      const res = await fetch(API + path, {
        ...options,
        headers: {
          'Content-Type': 'application/json',
          ...(this.token ? { Authorization: 'Bearer ' + this.token } : {}),
          ...(options.headers || {}),
        },
      });
      const body = await res.json();
      if (res.status === 401) {
        this.logout(true);
        throw new Error('登录已过期');
      }
      if (body.code !== 0) throw new Error(body.msg || '请求失败');
      return body.data;
    },

    async submitAuth() {
      this.authMsg = '';
      this.authLoading = true;
      try {
        const path = this.authMode === 'login' ? '/api/auth/login' : '/api/auth/register';
        const data = await this.api(path, {
          method: 'POST',
          body: JSON.stringify({ email: this.authEmail.trim(), password: this.authPassword }),
        });
        this.token = data.token;
        localStorage.setItem('lifecost_token', this.token);
        await this.fullSync();
      } catch (e) {
        this.authMsg = e.message;
      } finally {
        this.authLoading = false;
      }
    },

    logout(silent = false) {
      this.token = '';
      localStorage.removeItem('lifecost_token');
      this.accounts = []; this.categories = []; this.transactions = [];
      if (!silent) location.reload();
    },

    async fullSync() {
      this.syncing = true;
      try {
        const data = await this.api('/api/sync', { method: 'POST', body: '{}' });
        this.accounts = data.accounts || [];
        this.categories = data.categories || [];
        this.itemCategories = data.itemCategories || [];
        if (!this.form.account_id && this.accounts.length) this.form.account_id = this.accounts[0].id;
        if (!this.form.category_id) {
          const first = this.categories.find((c) => c.type === 'expense');
          if (first) this.form.category_id = first.id;
        }
        await this.loadTransactions();
        this.syncLabel = '已同步 ' + new Date().toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' });
      } catch (e) {
        this.syncLabel = '同步失败';
        if (!this.token) return;
        console.error(e);
      } finally {
        this.syncing = false;
      }
    },

    // 交易变动后刷新账户余额（余额由后端实时计算）
    async refreshAccounts() {
      try {
        this.accounts = await this.api('/api/accounts');
      } catch (e) {
        console.error(e);
      }
    },

    async loadTransactions() {
      const { account_id, month } = this.filter;
      const params = new URLSearchParams();
      if (month) { params.set('start', monthStart(month)); params.set('end', monthEnd(month)); }
      if (account_id) params.set('account_id', account_id);
      const data = await this.api('/api/transactions?' + params.toString());
      this.transactions = data.list || [];
      this.summary = { income: 0, expense: 0, net: 0, count: this.transactions.length };
      for (const t of this.transactions) {
        if (t.type === 'income') this.summary.income += t.amount;
        else this.summary.expense += t.amount;
      }
      this.summary.income = Math.round(this.summary.income * 100) / 100;
      this.summary.expense = Math.round(this.summary.expense * 100) / 100;
      this.summary.net = Math.round((this.summary.income - this.summary.expense) * 100) / 100;
    },

    async addTransaction() {
      this.formMsg = '';
      if (!this.form.amount || this.form.amount <= 0) { this.formMsg = '请输入正确的金额'; return; }
      if (!this.form.category_id) { this.formMsg = '请选择分类'; return; }
      this.saving = true;
      try {
        await this.api('/api/transactions', {
          method: 'POST',
          body: JSON.stringify({
            sync_id: 'web-' + Date.now() + '-' + Math.random().toString(36).slice(2, 8),
            account_id: this.form.account_id,
            category_id: this.form.category_id,
            type: this.form.type,
            amount: this.form.amount,
            description: this.form.description.trim(),
            date: this.form.date,
          }),
        });
        this.form.amount = null;
        this.form.description = '';
        await Promise.all([this.loadTransactions(), this.refreshAccounts()]);
        this.syncLabel = '已同步 ' + new Date().toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' });
      } catch (e) {
        this.formMsg = e.message;
      } finally {
        this.saving = false;
      }
    },

    async deleteTransaction(id) {
      if (!confirm('确定删除这条记录吗？')) return;
      try {
        await this.api('/api/transactions/' + id, { method: 'DELETE' });
        await Promise.all([this.loadTransactions(), this.refreshAccounts()]);
      } catch (e) {
        alert(e.message);
      }
    },

    async loadStats() {
      try {
        const params = new URLSearchParams({ start: monthStart(this.statsMonth), end: monthEnd(this.statsMonth) });
        const [sum, cats] = await Promise.all([
          this.api('/api/stats/summary?' + params.toString()),
          this.api('/api/stats/by-category?type=expense&' + params.toString()),
        ]);
        this.statsSummary = sum;
        this.catStats = cats;
      } catch (e) {
        console.error(e);
      }
    },

    // ==================== 库存 ====================
    async loadInventory() {
      try {
        const [summary, items] = await Promise.all([
          this.api('/api/inventory/summary'),
          this.api('/api/items' + (this.invCategory ? '?category_id=' + this.invCategory : '')),
        ]);
        this.invSummary = summary;
        this.invItems = items;
      } catch (e) {
        this.invMsg = e.message;
      }
    },

    async addItem() {
      this.invMsg = '';
      const f = this.itemForm;
      const catId = this.itemFormCat;
      if (!f.name.trim()) { this.invMsg = '请填写物品名'; return; }
      if (!catId) { this.invMsg = '请选择分类'; return; }
      if (f.quantity === '' || Number(f.quantity) < 0) { this.invMsg = '数量不能为负'; return; }
      try {
        await this.api('/api/items', {
          method: 'POST',
          body: JSON.stringify({
            sync_id: 'web-item-' + Date.now() + '-' + Math.random().toString(36).slice(2, 8),
            category_id: catId,
            name: f.name.trim(),
            quantity: Number(f.quantity) || 0,
            unit: f.unit || '个',
            location: f.location,
            expire_date: f.expire_date || null,
            threshold: Number(f.threshold) || 0,
            note: f.note,
          }),
        });
        this.itemForm = { name: '', quantity: 1, unit: '个', location: '', expire_date: '', threshold: 0, note: '' };
        await this.loadInventory();
        this.syncLabel = '已同步 ' + new Date().toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' });
      } catch (e) {
        this.invMsg = e.message;
      }
    },

    async deleteItem(id) {
      if (!confirm('确定删除这个物品？历史盘点记录会保留。')) return;
      try {
        await this.api('/api/items/' + id, { method: 'DELETE' });
        await this.loadInventory();
      } catch (e) {
        this.invMsg = e.message;
      }
    },

    async doCheck(item, quantity) {
      this.invMsg = '';
      if (quantity === '' || Number(quantity) < 0) { this.invMsg = '数量不能为负'; return; }
      try {
        await this.api('/api/items/' + item.id + '/check', {
          method: 'POST',
          body: JSON.stringify({
            sync_id: 'web-chk-' + Date.now() + '-' + Math.random().toString(36).slice(2, 8),
            quantity: Number(quantity) || 0,
            date: item.expire_date || new Date().toISOString().slice(0, 10),
          }),
        });
        this.checkSheet = null;
        await this.loadInventory();
        this.syncLabel = '已同步 ' + new Date().toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' });
      } catch (e) {
        this.invMsg = e.message;
      }
    },
  };
}
