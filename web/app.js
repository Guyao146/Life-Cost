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
    statsTxs: [],
    // ---- 同步 ----
    syncing: false,
    syncLabel: '已同步',

    // ---- 库存 ----
    invCategory: 0,
    invItems: [],
    invSummary: { total: 0, expired: [], expiring: [], lowStock: [] },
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
    todayStr,
    catEmoji,
    get expenseTotal() { return this.catStats.reduce((s, c) => s + c.total, 0); },
    get filterMonthLabel() { return this.filter.month || '全部'; },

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
      for (const t of this.statsTxs) {
        if (t.type !== 'expense') continue;
        const day = Number(String(t.date).slice(8, 10));
        byDay[day] = (byDay[day] || 0) + t.amount;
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

    // 对应登录页的 submit()（HTML 里 @click="submit()"）
    async submit() {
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
        this.showTxForm = false;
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

    // ---- 编辑交易（弹窗复用记账表单的字段布局）----
    startEditTx(t) {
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
      if (this.editTxForm.type === type) return;
      this.editTxForm.type = type;
      this.editTxForm.category_id = 0; // 类型切换后原分类必然不匹配，先清空
    },

    async saveEditTx() {
      const f = this.editTxForm;
      if (!f.amount || f.amount <= 0) { alert('请输入正确的金额'); return; }
      if (!f.category_id) { alert('请选择分类'); return; }
      try {
        await this.api('/api/transactions/' + this.editTx.id, {
          method: 'PUT',
          body: JSON.stringify({
            account_id: f.account_id,
            category_id: f.category_id,
            type: f.type,
            amount: f.amount,
            description: f.description.trim(),
            date: f.date,
          }),
        });
        this.editTx = null;
        await Promise.all([this.loadTransactions(), this.refreshAccounts()]);
      } catch (e) {
        alert(e.message);
      }
    },

    async loadStats() {
      try {
        const params = new URLSearchParams({ start: monthStart(this.statsMonth), end: monthEnd(this.statsMonth) });
        const [sum, cats, txData] = await Promise.all([
          this.api('/api/stats/summary?' + params.toString()),
          this.api('/api/stats/by-category?type=expense&' + params.toString()),
          this.api('/api/transactions?' + params.toString()),
        ]);
        this.statsSummary = sum;
        this.catStats = cats;
        this.statsTxs = txData.list || [];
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
      try {
        if (this.editingItemId) {
          // 编辑模式：走 PUT
          await this.api('/api/items/' + this.editingItemId, {
            method: 'PUT',
            body: JSON.stringify(payload),
          });
          this.cancelEditItem();
        } else {
          await this.api('/api/items', {
            method: 'POST',
            body: JSON.stringify({
              sync_id: 'web-item-' + Date.now() + '-' + Math.random().toString(36).slice(2, 8),
              ...payload,
            }),
          });
          this.itemForm = { name: '', quantity: 1, unit: '个', location: '', expire_date: '', threshold: 0, note: '' };
          this.showItemForm = false;
        }
        await this.loadInventory();
        this.syncLabel = '已同步 ' + new Date().toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' });
      } catch (e) {
        this.invMsg = e.message;
      }
    },

    // ---- 编辑物品（复用添加物品弹窗表单）----
    startAddItem() {
      this.cancelEditItem();     // 清空表单
      this.showItemForm = true;
    },

    startEditItem(it) {
      this.editingItemId = it.id;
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
            date: todayStr(), // 盘点日期 = 今天（原来误传了物品保质期）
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
