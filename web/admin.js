// 管理页共用账本登录会话，管理权限以服务端的校验结果为准。
(() => {
  'use strict';

  const byId = id => document.getElementById(id);
  const tokenKey = 'lifecost_token';
  const gate = byId('gate');
  const workspace = byId('workspace');
  const search = byId('search');
  const list = byId('user-list');
  const dialog = byId('account-dialog');
  const form = byId('account-form');
  const email = byId('email');
  const password = byId('password');
  const confirmation = byId('confirm-password');
  const cancel = byId('cancel');
  const save = byId('save');
  const api = '/api/admin/users';
  const pageSize = 30;
  const rateLimitError = '请求过于频繁，请稍后重试。';
  const dateFormat = new Intl.DateTimeFormat('zh-CN', {
    year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false,
  });

  let active = true;
  let token = '';
  let userId = null;
  let accessRequest;
  let offset = 0;
  let searchTimer;
  let listRequest;
  let saveRequest;
  let target = null;
  let stale = false;

  async function request(controller, url, method = 'GET', body) {
    const timeout = setTimeout(() => controller.abort(), 20000);
    try {
      const headers = { Authorization: 'Bearer ' + token };
      if (body) headers['Content-Type'] = 'application/json';
      const response = await fetch(url, {
        method, headers, body: body && JSON.stringify(body), signal: controller.signal,
        mode: 'same-origin', credentials: 'omit', redirect: 'error', cache: 'no-store',
      });
      if (response.status === 401 || response.status === 403) throw { code: response.status };
      const result = await response.json().catch(() => null);
      controller.signal.throwIfAborted();
      if (!response.ok || result?.code !== 0) {
        // 只从错误响应识别错误类型，避免将服务端回显的敏感内容带到页面。
        const code = response.ok ? result?.code : response.status;
        const duplicate = /已注册|已存在|已被.*(?:占用|使用|注册)|已占用|重复|已使用/.test(result?.msg);
        throw { code, duplicate };
      }
      return result.data;
    } finally {
      clearTimeout(timeout);
    }
  }

  function readToken() {
    try {
      return localStorage.getItem(tokenKey) || '';
    } catch {
      return null;
    }
  }

  // storage 事件可能晚于请求响应。提交前和处理响应前都核对当前会话。
  function checkToken() {
    if (!active) return false;
    if (readToken() === token) return true;
    checkAccess();
    return false;
  }

  function canManage() {
    return checkToken() && userId !== null;
  }

  function stopList() {
    clearTimeout(searchTimer);
    listRequest?.abort();
    listRequest = null;
  }

  function reviewChanges(summary = '') {
    const reviewing = Boolean(summary);
    const review = byId('review');
    review.hidden = !reviewing;
    review.textContent = summary;
    byId('account-fields').hidden = reviewing;
    byId('account-fields').disabled = reviewing;
    byId('dialog-title').textContent = reviewing ? '确认修改账号' : (target ? '编辑账号' : '新增账号');
    cancel.textContent = reviewing ? '返回编辑' : '取消';
    save.textContent = reviewing ? '确认保存' : (target ? '保存修改' : '创建账号');
  }

  function clearEditor() {
    if (dialog.open) dialog.close();
    form.reset();
    target = null;
    stale = false;
    reviewChanges();
    byId('account-fields').disabled = true;
    byId('target-note').hidden = byId('optional-password').hidden = true;
    byId('target-email').textContent = '';
    byId('form-error').textContent = '';
    confirmation.removeAttribute('aria-invalid');
    dialog.removeAttribute('aria-describedby');
    cancel.disabled = save.disabled = save.hidden = false;
  }

  function resetPage() {
    userId = null;
    workspace.hidden = true;
    accessRequest?.abort();
    accessRequest = null;
    stopList();
    saveRequest?.abort();
    saveRequest = null;
    clearEditor();
    offset = 0;
    list.replaceChildren();
    search.value = '';
    for (const id of ['notice', 'list-error', 'list-status', 'total', 'page', 'access-error', 'access-status']) {
      byId(id).textContent = '';
    }
    for (const id of ['pagination', 'result-state', 'retry', 'login-link', 'access-retry']) byId(id).hidden = true;
    byId('add-user').disabled = true;
    gate.hidden = false;
  }

  function handleDenial(code) {
    if (code !== 401 && code !== 403) return false;
    resetPage();
    if (code === 401) {
      try {
        if (token && localStorage.getItem(tokenKey) === token) localStorage.removeItem(tokenKey);
      } catch { /* 存储不可用时仍要关闭管理界面。 */ }
      token = '';
      byId('access-error').textContent = '请先登录';
      byId('login-link').hidden = false;
    } else {
      byId('access-error').textContent = '没有管理权限';
    }
    return true;
  }

  async function checkAccess() {
    if (!active) return;
    resetPage();
    token = readToken();
    if (token === '') {
      handleDenial(401);
      return;
    }
    if (token === null) {
      byId('access-error').textContent = '无法读取登录状态，请允许本站使用本地存储后重试。';
      byId('access-retry').hidden = false;
      return;
    }
    const controller = accessRequest = new AbortController();
    byId('access-status').textContent = '正在验证管理权限…';
    try {
      const profile = await request(controller, '/api/auth/me');
      if (controller !== accessRequest || !checkToken()) return;
      if (profile?.isAdmin === false) return handleDenial(403);
      if (profile?.isAdmin !== true || !Number.isSafeInteger(profile.userId) || profile.userId <= 0) throw new Error();
      userId = profile.userId;
      byId('access-status').textContent = '';
      gate.hidden = true;
      workspace.hidden = false;
      loadList(0);
      search.focus();
    } catch (error) {
      if (controller !== accessRequest || !checkToken() || handleDenial(error.code)) return;
      byId('access-status').textContent = '';
      byId('access-error').textContent = error.code === 429 ? rateLimitError : '管理权限验证失败，请检查网络后重试。';
      byId('access-retry').hidden = false;
    } finally {
      if (controller === accessRequest) accessRequest = null;
    }
  }

  byId('access-retry').addEventListener('click', checkAccess);
  window.addEventListener('storage', event => {
    if (event.key === tokenKey || event.key === null) checkToken();
  });
  window.addEventListener('focus', checkToken);
  window.addEventListener('pagehide', () => {
    active = false;
    token = '';
    resetPage();
  });
  window.addEventListener('pageshow', event => {
    if (!active || event.persisted) {
      active = true;
      checkAccess();
    } else {
      checkToken();
    }
  });

  function userRow({ id, email, created_at, version }) {
    const row = document.createElement('li');
    const identity = document.createElement('div');
    identity.className = 'identity';
    const avatar = document.createElement('span');
    avatar.className = 'avatar';
    avatar.setAttribute('aria-hidden', 'true');
    avatar.textContent = email.slice(0, 1).toUpperCase();
    const address = document.createElement('bdi');
    address.textContent = email;
    identity.append(avatar, address);

    const time = document.createElement('time');
    const date = new Date(created_at);
    if (Number.isFinite(date.getTime())) {
      time.dateTime = date.toISOString();
      time.textContent = dateFormat.format(date);
      time.setAttribute('aria-label', '创建于 ' + time.textContent);
    } else {
      time.textContent = '—';
    }
    const edit = document.createElement('button');
    edit.type = 'button';
    if (id === userId) {
      edit.disabled = true;
      edit.textContent = '当前账号';
      edit.setAttribute('aria-describedby', 'self-hint');
    } else {
      edit.textContent = '编辑';
      edit.setAttribute('aria-label', '编辑 ' + email);
      edit.setAttribute('aria-haspopup', 'dialog');
      edit.addEventListener('click', () => openEditor({ id, email, version }));
    }
    row.append(identity, time, edit);
    return row;
  }

  function showListState(status, error = '') {
    list.replaceChildren();
    byId('result-state').hidden = false;
    byId('list-status').textContent = status;
    byId('list-error').textContent = error;
    byId('retry').hidden = !error;
    byId('pagination').hidden = true;
    byId('add-user').disabled = !!status && !error;
  }

  async function loadList(start) {
    if (!canManage() || dialog.open) return;
    stopList();
    const controller = listRequest = new AbortController();
    const q = search.value.trim();
    offset = start;
    showListState('正在加载账号…');
    try {
      const query = new URLSearchParams({ q, offset });
      const data = await request(controller, `${api}?${query}`);
      if (controller !== listRequest || !canManage()) return;
      if (!Array.isArray(data?.list) || !Number.isSafeInteger(data.total) || data.total < 0 ||
          data.list.some(row => !Number.isSafeInteger(row?.id) || row.id <= 0 || typeof row.email !== 'string' ||
            !Number.isSafeInteger(row.version) || row.version < 0)) throw new Error();
      if (!data.list.length && start > 0) {
        // 修改邮箱或并发变动可能使最后一页消失。
        if (data.total > start) throw new Error();
        return loadList(Math.max(0, (Math.ceil(data.total / pageSize) - 1) * pageSize));
      }
      if (data.list.length) {
        list.replaceChildren(...data.list.map(userRow));
        byId('result-state').hidden = true;
        byId('total').textContent = `共 ${data.total} 个账号`;
        byId('page').textContent = `第 ${1 + start / pageSize} / ${Math.ceil(data.total / pageSize)} 页`;
        byId('prev').disabled = !start;
        byId('next').disabled = !data.hasMore;
        byId('pagination').hidden = false;
      } else {
        showListState(q ? '未找到匹配的登录邮箱。' : '暂无登录账号。');
      }
    } catch (error) {
      if (controller !== listRequest || !canManage() || handleDenial(error.code)) return;
      showListState('', error.code === 429 ? rateLimitError : '账号列表加载失败，请检查网络后重试。');
    } finally {
      if (controller === listRequest) {
        listRequest = null;
        byId('add-user').disabled = false;
      }
    }
  }

  // 从输入发生时起就让上一请求失效，包括等待搜索的这段时间。
  search.addEventListener('input', () => {
    if (!canManage() || dialog.open) return;
    stopList();
    byId('notice').textContent = '';
    showListState('正在搜索…');
    searchTimer = setTimeout(() => loadList(0), 300);
  });
  byId('search-form').addEventListener('submit', event => {
    event.preventDefault();
    byId('notice').textContent = '';
    loadList(0);
  });
  byId('prev').addEventListener('click', () => loadList(offset - pageSize));
  byId('next').addEventListener('click', () => loadList(offset + pageSize));
  byId('retry').addEventListener('click', () => loadList(offset));

  function openEditor(row) {
    if (!canManage() || row?.id === userId || dialog.open || listRequest || saveRequest) return;
    form.reset();
    target = row;
    byId('notice').textContent = '';
    byId('target-note').hidden = byId('optional-password').hidden = !row;
    byId('target-email').textContent = row?.email || '';
    if (row) dialog.setAttribute('aria-describedby', 'target-note');
    else dialog.removeAttribute('aria-describedby');
    email.value = row?.email || '';
    password.required = confirmation.required = !row;
    cancel.disabled = save.disabled = save.hidden = false;
    reviewChanges();
    dialog.showModal();
  }

  function cancelEditor() {
    if (saveRequest) return;
    if (!byId('review').hidden) {
      reviewChanges();
      email.focus();
      return;
    }
    const refresh = stale;
    clearEditor();
    if (refresh) loadList(offset);
  }

  byId('add-user').addEventListener('click', () => openEditor(null));
  cancel.addEventListener('click', cancelEditor);
  dialog.addEventListener('cancel', event => {
    event.preventDefault();
    cancelEditor();
  });
  form.addEventListener('input', () => {
    byId('form-error').textContent = '';
    confirmation.removeAttribute('aria-invalid');
  });

  function validationError() {
    if (password.value !== confirmation.value) {
      confirmation.setAttribute('aria-invalid', 'true');
      confirmation.focus();
      return '两次输入的密码不一致。';
    }
    if (password.value || !target) {
      if (!password.value.trim() || /[\p{Cc}\p{Cs}]/u.test(password.value)) return '密码不能全为空白或包含控制字符。';
      if ([...password.value].length < 8) return '密码至少需要 8 个字符。';
      if (new TextEncoder().encode(password.value).length > 72) return '密码不能超过 72 个 UTF-8 字节。';
    } else if (email.value.trim().toLowerCase() === target.email.toLowerCase()) {
      return '请修改登录邮箱或输入新密码。';
    }
    return '';
  }

  function saveError({ code, duplicate }) {
    if (duplicate) return '该邮箱已注册，请使用其他登录邮箱。';
    if (target && (code === 409 || code === 404)) {
      // 不用新版本号自动覆盖他人的修改，需重新查看目标后再编辑。
      stale = true;
      password.value = confirmation.value = '';
      save.hidden = true;
      cancel.textContent = '返回并刷新';
      return '该账号已被修改或删除，请刷新列表后重新核对。';
    }
    if (code === 400 || code === 422) return '请检查登录邮箱格式和新密码是否符合要求。';
    if (code === 409) return '该邮箱已注册，请核对账号。';
    if (code === 429) return rateLimitError;
    return '未能确认保存结果，请先核对账号，再重试。';
  }

  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (!canManage() || target?.id === userId || !dialog.open || stale || saveRequest) return;
    const error = validationError();
    byId('form-error').textContent = error;
    if (error) return;
    const address = email.value.trim();
    if (target && byId('review').hidden) {
      const changes = [];
      if (address.toLowerCase() !== target.email.toLowerCase()) changes.push(`登录邮箱改为 ${address.toLowerCase()}`);
      changes.push(password.value ? '重置登录密码' : '保留原密码');
      reviewChanges(changes.join('，') + '。');
      cancel.focus();
      return;
    }
    const controller = saveRequest = new AbortController();
    byId('account-fields').disabled = save.disabled = cancel.disabled = true;
    save.textContent = '正在保存…';
    try {
      const body = { email: address };
      if (target) body.expectedVersion = target.version;
      if (password.value) body.password = password.value;
      const saved = await request(controller, target ? `${api}/${target.id}` : api, target ? 'PATCH' : 'POST', body);
      if (controller !== saveRequest || !canManage()) return;
      const created = !target;
      const savedEmail = saved?.email || address;
      clearEditor();
      byId('notice').textContent = created ? `已创建账号 ${savedEmail}。` : `已保存 ${savedEmail} 的修改，原有会话已撤销。`;
      // 写入成功后只重试列表读取，避免因刷新失败而重复写入。
      if (created) search.value = '';
      loadList(created ? 0 : offset);
    } catch (error) {
      if (controller !== saveRequest || !canManage() || handleDenial(error.code)) return;
      reviewChanges();
      byId('form-error').textContent = saveError(error);
      byId('account-fields').disabled = stale;
      save.disabled = cancel.disabled = false;
      (stale ? cancel : email).focus();
    } finally {
      if (controller === saveRequest) saveRequest = null;
    }
  });

  checkAccess();
})();
