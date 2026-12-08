'use strict';

/* =======================================================================
   AUTH & SESSION CLIENT (Sign In, Sign Up, Token State & Protected Actions)
   ======================================================================= */

const AUTH_STORAGE_KEYS = {
  token: 'eime_jwt',
  user: 'eime_user'
};

function getStoredAuthSession() {
  try {
    return {
      token: sessionStorage.getItem(AUTH_STORAGE_KEYS.token) || null,
      user: JSON.parse(sessionStorage.getItem(AUTH_STORAGE_KEYS.user) || 'null')
    };
  } catch (_) {
    return { token: null, user: null };
  }
}

function saveAuthSession(token, user) {
  state.authToken = token;
  state.user = user;
  sessionStorage.setItem(AUTH_STORAGE_KEYS.token, token);
  sessionStorage.setItem(AUTH_STORAGE_KEYS.user, JSON.stringify(user));
}

function clearAuthSession() {
  state.authToken = null;
  state.user = null;
  state.pendingAction = null;
  sessionStorage.removeItem(AUTH_STORAGE_KEYS.token);
  sessionStorage.removeItem(AUTH_STORAGE_KEYS.user);
}

function isAuthenticated() {
  return Boolean(state.authToken && state.user);
}

function runProtectedAction(actionFn, description = 'This action') {
  if (isAuthenticated()) {
    actionFn();
    return;
  }
  state.pendingAction = actionFn;
  const hintEl = document.getElementById('login-context-hint');
  if (hintEl) {
    hintEl.textContent = `"${description}" requires an authenticated account.`;
  }
  openAuthModal(actionFn, 'signin');
}

function switchAuthTab(mode = 'signin') {
  const isSignIn = mode === 'signin';
  const errEl = document.getElementById('login-error');
  const titleEl = document.getElementById('auth-modal-title');
  const loginForm = document.getElementById('login-form');
  const signupForm = document.getElementById('signup-form');
  const tabSignIn = document.getElementById('tab-signin');
  const tabSignUp = document.getElementById('tab-signup');

  if (errEl) errEl.classList.add('hidden');
  if (titleEl) titleEl.textContent = isSignIn ? 'Operator Sign In' : 'Create Operator Account';
  if (loginForm) loginForm.classList.toggle('hidden', !isSignIn);
  if (signupForm) signupForm.classList.toggle('hidden', isSignIn);

  if (tabSignIn) {
    tabSignIn.className = isSignIn
      ? 'py-1.5 rounded-lg font-semibold bg-lime-400 text-zinc-950 transition'
      : 'py-1.5 rounded-lg font-semibold text-zinc-300 hover:text-white transition';
  }
  if (tabSignUp) {
    tabSignUp.className = !isSignIn
      ? 'py-1.5 rounded-lg font-semibold bg-lime-400 text-zinc-950 transition'
      : 'py-1.5 rounded-lg font-semibold text-zinc-300 hover:text-white transition';
  }
}

function openAuthModal(pendingFn, tab = 'signin') {
  if (pendingFn) state.pendingAction = pendingFn;
  const loginForm = document.getElementById('login-form');
  const signupForm = document.getElementById('signup-form');
  const modal = document.getElementById('modal-login');

  if (loginForm) loginForm.reset();
  if (signupForm) signupForm.reset();
  switchAuthTab(tab);

  if (modal) {
    modal.classList.remove('hidden');
    modal.classList.add('open');
  }
}

function toggleLoginPassword(inputId = 'login-pass-input') {
  const inp = document.getElementById(inputId);
  if (inp) {
    inp.type = inp.type === 'password' ? 'text' : 'password';
  }
}

async function completeAuthSession(data) {
  if (!data || !data.token || !data.user) {
    throw new Error('Invalid authentication response from server.');
  }
  saveAuthSession(data.token, data.user);
  closeModal('modal-login');
  updateAuthUI();
  if (typeof syncAllData === 'function') {
    await syncAllData();
  }
  showToast(`Signed in as ${data.user.fullName || data.user.username}.`, 'success');

  if (typeof state.pendingAction === 'function') {
    const resume = state.pendingAction;
    state.pendingAction = null;
    resume();
  }
}

function logoutToPublicMode(noticeMsg = 'Returned to Public Dashboard mode.') {
  clearAuthSession();
  updateAuthUI();
  showToast(noticeMsg, 'info');
}

function updateAuthUI() {
  const authed = isAuthenticated();
  const signInBtn = document.getElementById('topbar-signin-btn');
  const modeBadge = document.getElementById('sidebar-mode-badge');
  const modeText = document.getElementById('mode-indicator-text');
  const bannerText = document.getElementById('status-banner-text');

  const u = state.user || {};
  const name = authed ? (u.fullName || u.username || 'Authenticated User') : 'Guest Visitor';
  const email = authed ? (u.email || u.username || '') : 'guest@public-demo.local';
  const role = authed ? (u.role || 'OPERATOR') : 'GUEST / DEMO MODE';
  const initials = name.split(' ').filter(Boolean).map(s => s[0]).join('').slice(0, 2).toUpperCase() || 'GU';

  if (signInBtn) signInBtn.classList.toggle('hidden', authed);
  const shortEl = document.getElementById('topbar-user-short');
  const nameEl = document.getElementById('dropdown-name');
  const emailEl = document.getElementById('dropdown-email');
  const roleEl = document.getElementById('dropdown-role-badge');

  if (shortEl) shortEl.textContent = authed ? name : 'Guest';
  if (nameEl) nameEl.textContent = name;
  if (emailEl) emailEl.textContent = email;
  if (roleEl) roleEl.textContent = role;

  ['topbar-avatar-box', 'dropdown-avatar-box'].forEach(id => {
    const box = document.getElementById(id);
    if (!box) return;
    if (authed && u.avatarUrl) {
      box.innerHTML = `<img src="${escapeHtml(u.avatarUrl)}" alt="Avatar" class="w-full h-full object-cover" />`;
    } else {
      box.textContent = initials;
    }
  });

  const footer = document.getElementById('dropdown-auth-footer');
  if (authed) {
    if (modeBadge) {
      modeBadge.className = 'px-2 py-0.5 rounded-full text-[10px] font-semibold bg-lime-400/20 text-lime-300 border border-lime-400/40';
      modeBadge.textContent = 'Authenticated';
    }
    if (modeText) modeText.textContent = `Authenticated Mode \u2022 ${role}`;
    if (bannerText) {
      bannerText.innerHTML = `<strong>Authenticated Session:</strong> Connected as <strong>${escapeHtml(name)}</strong>. Mutations persist directly to Spring Boot storage engine.`;
    }
    if (footer) {
      footer.innerHTML = `
        <button onclick="closeProfileDropdown(); logoutToPublicMode();" class="w-full py-2 px-3 rounded-xl bg-rose-500/15 hover:bg-rose-500/25 text-rose-600 dark:text-rose-300 text-xs font-semibold flex items-center justify-center gap-1.5">
          <i data-lucide="log-out" class="w-3.5 h-3.5"></i> Sign Out to Public Dashboard
        </button>`;
    }
  } else {
    if (modeBadge) {
      modeBadge.className = 'px-2 py-0.5 rounded-full text-[10px] font-semibold bg-amber-400/15 text-amber-300 border border-amber-400/30';
      modeBadge.textContent = 'Public Demo';
    }
    if (modeText) modeText.textContent = 'Public Demo Mode (Read-Only / Sandbox)';
    if (bannerText) {
      bannerText.innerHTML = `<strong>Public Dashboard Mode:</strong> Exploring live catalog &amp; demo telemetry. Sign in or create an account to execute protected account &amp; business mutations.`;
    }
    if (footer) {
      footer.innerHTML = `
        <button onclick="closeProfileDropdown(); openAuthModal(null, 'signin');" class="w-full btn-lime py-2 px-3 rounded-xl text-xs flex items-center justify-center gap-1.5">
          <i data-lucide="log-in" class="w-3.5 h-3.5"></i> Sign In to Account
        </button>`;
    }
  }

  if (window.lucide && typeof window.lucide.createIcons === 'function') {
    window.lucide.createIcons();
  }
}

function bindAuthForms() {
  const loginForm = document.getElementById('login-form');
  if (loginForm) {
    loginForm.addEventListener('submit', async (e) => {
      e.preventDefault();
      const username = document.getElementById('login-user-input').value.trim();
      const password = document.getElementById('login-pass-input').value;
      const errEl = document.getElementById('login-error');
      const btn = document.getElementById('login-submit-btn');

      if (!username || !password) {
        errEl.textContent = 'Please enter both username and password.';
        errEl.classList.remove('hidden');
        return;
      }

      btn.disabled = true;
      btn.textContent = 'Signing In...';
      try {
        const data = await apiFetch('/api/auth/login', {
          method: 'POST',
          body: JSON.stringify({ username, password })
        });
        await completeAuthSession(data);
      } catch (err) {
        errEl.textContent = err.message === 'Failed to fetch'
          ? 'Cannot reach Spring Boot server. Start the backend and open http://localhost:8080.'
          : err.message;
        errEl.classList.remove('hidden');
      } finally {
        btn.disabled = false;
        btn.textContent = 'Sign In & Continue';
      }
    });
  }

  const signupForm = document.getElementById('signup-form');
  if (signupForm) {
    signupForm.addEventListener('submit', async (e) => {
      e.preventDefault();
      const username = document.getElementById('reg-username').value.trim();
      const fullName = document.getElementById('reg-fullname').value.trim();
      const email = document.getElementById('reg-email').value.trim();
      const phone = document.getElementById('reg-phone').value.trim();
      const role = document.getElementById('reg-role').value;
      const password = document.getElementById('reg-password').value;
      const errEl = document.getElementById('login-error');
      const btn = document.getElementById('signup-submit-btn');

      if (!username || !fullName || !email || password.length < 6) {
        errEl.textContent = 'Enter username, full name, email, and a password (at least 6 characters).';
        errEl.classList.remove('hidden');
        return;
      }

      btn.disabled = true;
      btn.textContent = 'Creating Account...';
      try {
        const data = await apiFetch('/api/auth/register', {
          method: 'POST',
          body: JSON.stringify({ username, fullName, email, phone, role, password })
        });
        await completeAuthSession(data);
      } catch (err) {
        errEl.textContent = err.message === 'Failed to fetch'
          ? 'Cannot reach Spring Boot server. Start the backend and open http://localhost:8080.'
          : err.message;
        errEl.classList.remove('hidden');
      } finally {
        btn.disabled = false;
        btn.textContent = 'Create Account & Sign In';
      }
    });
  }
}

document.addEventListener('DOMContentLoaded', bindAuthForms);