/* ==========================================================================
   Mi Tool Plus — Theme Toggle, Mobile Drawer, ABI Selector, Copy & FAQ
   ========================================================================== */

(() => {
  'use strict';

  // ── Theme Switcher ──────────────────────────────────────────────────────
  const root = document.documentElement;
  const themeToggle = document.getElementById('themeToggle');
  const iconSun = document.getElementById('themeIconSun');
  const iconMoon = document.getElementById('themeIconMoon');
  const metaThemeColor = document.querySelector('meta[name="theme-color"]');

  function applyTheme(theme) {
    root.setAttribute('data-theme', theme);
    const isLight = theme === 'light';
    if (iconSun) iconSun.hidden = !isLight;
    if (iconMoon) iconMoon.hidden = isLight;
    if (metaThemeColor) metaThemeColor.setAttribute('content', isLight ? '#F6F8FB' : '#0B0E14');
    try {
      localStorage.setItem('mitool-site-theme', theme);
    } catch (_) {
      // Ignore storage errors in private contexts
    }
  }

  let initialTheme = 'dark';
  try {
    const saved = localStorage.getItem('mitool-site-theme');
    if (saved === 'light' || saved === 'dark') {
      initialTheme = saved;
    }
  } catch (_) {}
  applyTheme(initialTheme);

  themeToggle?.addEventListener('click', () => {
    document.body.classList.add('theme-animating');
    const next = root.getAttribute('data-theme') === 'light' ? 'dark' : 'light';
    applyTheme(next);
    setTimeout(() => document.body.classList.remove('theme-animating'), 260);
  });

  // ── Mobile Drawer ───────────────────────────────────────────────────────
  const navToggle = document.getElementById('navToggle');
  const mobileDrawer = document.getElementById('mobileDrawer');

  function setDrawerOpen(open) {
    if (!navToggle || !mobileDrawer) return;
    mobileDrawer.inert = !open;
    mobileDrawer.classList.toggle('is-open', open);
    mobileDrawer.setAttribute('aria-hidden', String(!open));
    navToggle.setAttribute('aria-expanded', String(open));
    document.body.style.overflow = open ? 'hidden' : '';
    if (open) {
      window.__miLocoScroll?.stop?.();
    } else {
      window.__miLocoScroll?.start?.();
    }
  }

  navToggle?.addEventListener('click', () => {
    const isOpen = mobileDrawer?.classList.contains('is-open');
    setDrawerOpen(!isOpen);
  });

  mobileDrawer?.querySelectorAll('a').forEach((link) => {
    link.addEventListener('click', () => setDrawerOpen(false));
  });

  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && mobileDrawer?.classList.contains('is-open')) {
      setDrawerOpen(false);
    }
  });

  // ── Auto-Fetch Latest Release & ABI Download Selector ───────────────────
  const FALLBACK_VERSION = 'v2.2.0';
  const RELEASES_API = 'https://api.github.com/repos/MaheshTechnicals/Mi-Tool-Plus/releases/latest';
  const RELEASES_PAGE = 'https://github.com/MaheshTechnicals/Mi-Tool-Plus/releases/latest';
  const CACHE_KEY = 'mitool-latest-release-v1';
  const CACHE_TTL_MS = 3 * 60 * 60 * 1000;

  let currentVersion = FALLBACK_VERSION;
  let currentAbi = 'arm64-v8a';
  let assetMap = {};

  const abiOptions = document.querySelectorAll('.abi-option');
  const selectedApkName = document.getElementById('selectedApkName');
  const downloadApkBtn = document.getElementById('downloadApkBtn');
  const versionNodes = document.querySelectorAll('[data-latest-version]');

  function formatMb(bytes) {
    if (!bytes || bytes <= 0) return '';
    return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  }

  function renderReleaseUI() {
    versionNodes.forEach((node) => {
      node.textContent = currentVersion;
    });
    const expectedName = `MiToolPlus-${currentVersion}-${currentAbi}.apk`;
    const matched = assetMap[currentAbi];
    if (selectedApkName) {
      const sizeStr = matched?.size ? ` (${formatMb(matched.size)})` : '';
      selectedApkName.textContent = `${matched?.name || expectedName}${sizeStr}`;
    }
    if (downloadApkBtn) {
      downloadApkBtn.href = matched?.url || RELEASES_PAGE;
    }
  }

  function applyReleaseData(data) {
    if (!data || !data.tag_name) return;
    currentVersion = data.tag_name.startsWith('v') ? data.tag_name : `v${data.tag_name}`;
    const map = {};
    if (Array.isArray(data.assets)) {
      for (const a of data.assets) {
        const name = a.name || '';
        for (const abi of ['arm64-v8a', 'armeabi-v7a', 'x86_64', 'x86', 'universal']) {
          // Exact suffix: "-x86.apk" must never match the "-x86_64.apk" asset.
          if (name.endsWith(`-${abi}.apk`)) {
            map[abi] = { name, size: a.size || 0, url: a.browser_download_url || RELEASES_PAGE };
          }
        }
      }
    }
    assetMap = map;
    renderReleaseUI();
  }

  abiOptions.forEach((opt) => {
    opt.addEventListener('click', () => {
      abiOptions.forEach((o) => o.classList.remove('is-active'));
      opt.classList.add('is-active');
      currentAbi = opt.dataset.abi || 'arm64-v8a';
      renderReleaseUI();
    });
  });

  async function syncLatestRelease() {
    try {
      const cachedRaw = localStorage.getItem(CACHE_KEY);
      if (cachedRaw) {
        const cached = JSON.parse(cachedRaw);
        if (cached && Date.now() - cached.ts < CACHE_TTL_MS && cached.data?.tag_name) {
          applyReleaseData(cached.data);
          return;
        }
      }
    } catch (_) {}

    try {
      const res = await fetch(RELEASES_API, {
        headers: { Accept: 'application/vnd.github+json' }
      });
      if (!res.ok) return;
      const data = await res.json();
      if (data?.tag_name) {
        applyReleaseData(data);
        try {
          localStorage.setItem(CACHE_KEY, JSON.stringify({ ts: Date.now(), data }));
        } catch (_) {}
      }
    } catch (_) {
      // Offline or rate-limited: fallback version remains cleanly displayed
    }
  }

  renderReleaseUI();
  syncLatestRelease();

  // ── Copy to Clipboard Buttons ───────────────────────────────────────────
  document.querySelectorAll('.copy-btn').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const targetId = btn.dataset.copyTarget;
      const target = targetId ? document.getElementById(targetId) : null;
      if (!target) return;
      const text = target.textContent.trim();
      const orig = btn.textContent;
      try {
        await navigator.clipboard.writeText(text);
        btn.textContent = 'Copied!';
      } catch (_) {
        // Fallback selection
        const range = document.createRange();
        range.selectNodeContents(target);
        const sel = window.getSelection();
        sel?.removeAllRanges();
        sel?.addRange(range);
        btn.textContent = 'Selected';
      }
      setTimeout(() => {
        btn.textContent = orig;
      }, 1600);
    });
  });

  // ── FAQ Accordion ───────────────────────────────────────────────────────
  const faqItems = document.querySelectorAll('.faq-item');
  faqItems.forEach((item) => {
    const trigger = item.querySelector('.faq-trigger');
    trigger?.addEventListener('click', () => {
      const willOpen = !item.classList.contains('is-open');
      faqItems.forEach((other) => {
        other.classList.remove('is-open');
        other.querySelector('.faq-trigger')?.setAttribute('aria-expanded', 'false');
      });
      if (willOpen) {
        item.classList.add('is-open');
        trigger.setAttribute('aria-expanded', 'true');
      }
    });
  });
})();
