/* ==========================================================================
   Mi Tool Plus — Hero Screen Rig & Interactive Module Workbench
   ========================================================================== */

(() => {
  'use strict';

  // ── Hero Screen Switcher ────────────────────────────────────────────────
  const heroTelemetry = {
    home: 'Fastboot / MiAssistant',
    unlock: 'migate SSO + USB Token',
    flash: 'Streaming .tgz / .zip',
    apply: 'UTC+8 SNTP Synced',
    universal: 'FastbootD + A/B Slots'
  };

  const heroPills = document.querySelectorAll('[data-hero-screen]');
  const heroImgs = document.querySelectorAll('[data-hero-img]');
  const topLabel = document.getElementById('heroTelemetryTop');

  heroPills.forEach((pill) => {
    pill.addEventListener('click', () => {
      const target = pill.dataset.heroScreen;
      heroPills.forEach((b) => {
        const active = b === pill;
        b.classList.toggle('is-active', active);
        b.setAttribute('aria-selected', String(active));
      });
      heroImgs.forEach((img) => {
        const isMatch = img.dataset.heroImg === target;
        if (isMatch && img.loading === 'lazy') {
          img.loading = 'eager';
        }
        img.classList.toggle('is-active', isMatch);
      });
      if (heroTelemetry[target] && topLabel) {
        topLabel.textContent = heroTelemetry[target];
      }
    });
  });

  // ── Workbench Module Tabs ───────────────────────────────────────────────
  const railTabs = document.querySelectorAll('[data-module]');
  const panels = document.querySelectorAll('.pane-panel');

  railTabs.forEach((tab) => {
    tab.addEventListener('click', () => {
      const mod = tab.dataset.module;
      railTabs.forEach((t) => {
        const active = t === tab;
        t.classList.toggle('is-active', active);
        t.setAttribute('aria-selected', String(active));
      });
      panels.forEach((p) => {
        p.classList.toggle('is-active', p.id === `panel-${mod}`);
      });
    });
  });

  // ── Mi Unlock Region Simulator ──────────────────────────────────────────
  const unlockRegions = {
    auto: { host: 'unlock.update.intl.miui.com', note: 'Auto-detected from account region' },
    india: { host: 'in-unlock.update.intl.miui.com', note: 'India region ticket verified' },
    global: { host: 'unlock.update.intl.miui.com', note: 'Global (Singapore) endpoint active' },
    eu: { host: 'eu-unlock.update.intl.miui.com', note: 'Europe EEA endpoint active' },
    cn: { host: 'unlock.update.miui.com', note: 'Mainland China endpoint active' }
  };

  const unlockOut = document.getElementById('unlockSimOutput');
  document.querySelectorAll('#unlockRegionRow .sim-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      document.querySelectorAll('#unlockRegionRow .sim-btn').forEach((b) => b.classList.remove('is-active'));
      btn.classList.add('is-active');
      const r = unlockRegions[btn.dataset.region];
      if (!unlockOut || !r) return;
      unlockOut.innerHTML = [
        `<div><span class="dim">$</span> fastboot getvar token</div>`,
        `<div><span class="ok">[USB]</span> token: VQ8x9m... (masked)</div>`,
        `<div><span class="dim">[API]</span> Endpoint: <span class="cyan">${r.host}</span></div>`,
        `<div><span class="ok">[OK]</span> ${r.note} &rarr; <span class="orange">Verify &amp; Unlock</span></div>`
      ].join('');
    });
  });

  // ── Mi Flash Strategy Simulator ─────────────────────────────────────────
  const flashStrategies = {
    clean: {
      script: 'flash_all.sh',
      effect: 'Flashes all partitions &amp; wipes userdata.',
      lock: 'Bootloader remains <span class="ok">UNLOCKED</span> (Recommended).'
    },
    save: {
      script: 'flash_all_except_storage.sh',
      effect: 'Upgrades system/vendor while keeping internal storage intact.',
      lock: 'Bootloader remains <span class="ok">UNLOCKED</span>.'
    },
    lock: {
      script: 'flash_all_lock.sh',
      effect: 'Flashes all partitions, wipes data &amp; runs <span class="mono">fastboot oem lock</span>.',
      lock: '<span class="warn">WARNING:</span> Only use with matching region stock ROM!'
    }
  };

  const flashOut = document.getElementById('flashSimOutput');
  function renderFlashStrategy(key) {
    const d = flashStrategies[key];
    if (!flashOut || !d) return;
    flashOut.innerHTML = [
      `<div><span class="dim">Script:</span> <span class="cyan">${d.script}</span></div>`,
      `<div><span class="dim">Guard:</span> <span class="ok">Codename &amp; Anti-Rollback verified</span></div>`,
      `<div><span class="dim">Action:</span> ${d.effect}</div>`,
      `<div>${d.lock}</div>`
    ].join('');
  }
  renderFlashStrategy('clean');

  document.querySelectorAll('#flashStrategyRow .sim-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      document.querySelectorAll('#flashStrategyRow .sim-btn').forEach((b) => b.classList.remove('is-active'));
      btn.classList.add('is-active');
      renderFlashStrategy(btn.dataset.strategy);
    });
  });

  // ── Mi Apply Live Beijing UTC+8 Clock & Profile Simulator ───────────────
  const clockEl = document.getElementById('beijingClock');
  const countdownEl = document.getElementById('beijingCountdown');

  function updateBeijingClock() {
    if (clockEl && countdownEl) {
      const nowUtc = Date.now();
      const cstMs = nowUtc + 8 * 3600 * 1000;
      const d = new Date(cstMs);
      const hh = String(d.getUTCHours()).padStart(2, '0');
      const mm = String(d.getUTCMinutes()).padStart(2, '0');
      const ss = String(d.getUTCSeconds()).padStart(2, '0');
      const ms = String(d.getUTCMilliseconds()).padStart(3, '0');

      const msSinceMidnight =
        d.getUTCHours() * 3600000 +
        d.getUTCMinutes() * 60000 +
        d.getUTCSeconds() * 1000 +
        d.getUTCMilliseconds();
      const remaining = 86400000 - msSinceMidnight;
      const rh = String(Math.floor(remaining / 3600000)).padStart(2, '0');
      const rm = String(Math.floor((remaining % 3600000) / 60000)).padStart(2, '0');
      const rs = String(Math.floor((remaining % 60000) / 1000)).padStart(2, '0');

      clockEl.innerHTML = `${hh}:${mm}:${ss}<span class="clock-ms">.${ms}</span>`;
      countdownEl.textContent = `${rh}:${rm}:${rs}`;
    }
    window.requestAnimationFrame(updateBeijingClock);
  }
  window.requestAnimationFrame(updateBeijingClock);

  const applyProfiles = {
    auto: 'Profile: <span class="cyan">Auto</span> &middot; Times a 20-shot burst around 00:00 from the measured <span class="mono">LatencyProbe</span> round trip.',
    asia: 'Profile: <span class="cyan">Asia</span> &middot; 5 fire points from <span class="orange">23:59:58.800</span> to <span class="orange">23:59:59.700 CST</span>.',
    europe: 'Profile: <span class="cyan">Europe</span> &middot; 6 fire points from <span class="orange">23:59:58.700</span> to <span class="orange">23:59:59.800 CST</span>.',
    usa: 'Profile: <span class="cyan">USA / Africa</span> &middot; 6 fire points from <span class="orange">23:59:58.500</span> to <span class="orange">23:59:59.700 CST</span>.'
  };
  const applyOut = document.getElementById('applyProfileOutput');
  function renderApplyProfile(p) {
    if (applyOut && applyProfiles[p]) {
      applyOut.innerHTML = `<div>${applyProfiles[p]}</div><div><span class="dim">Clock:</span> UDP SNTP (time.google.com / time.cloudflare.com)</div>`;
    }
  }
  renderApplyProfile('auto');

  document.querySelectorAll('#applyProfileRow .sim-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      document.querySelectorAll('#applyProfileRow .sim-btn').forEach((b) => b.classList.remove('is-active'));
      btn.classList.add('is-active');
      renderApplyProfile(btn.dataset.profile);
    });
  });

  // ── Remote Extractor Simulator ──────────────────────────────────────────
  const extractorParts = {
    init_boot: { size: '8.0 MB', range: 'bytes=184214528-192603135', codec: 'REPLACE_XZ', saved: '99.8%' },
    boot: { size: '96.0 MB', range: 'bytes=91226112-191889407', codec: 'REPLACE_ZSTD', saved: '98.5%' },
    vbmeta: { size: '8.0 KB', range: 'bytes=1421024-1429215', codec: 'REPLACE', saved: '99.9%' },
    vendor_boot: { size: '96.0 MB', range: 'bytes=418201600-518864895', codec: 'REPLACE_BZ', saved: '98.5%' }
  };
  const extractorOut = document.getElementById('extractorSimOutput');
  function renderExtractorPart(part) {
    const p = extractorParts[part];
    if (!extractorOut || !p) return;
    extractorOut.innerHTML = [
      `<div><span class="dim">Target:</span> <span class="orange">${part}.img</span> (${p.size} vs 6.4 GB ROM)</div>`,
      `<div><span class="dim">HTTP Range:</span> <span class="cyan">${p.range}</span></div>`,
      `<div><span class="dim">Op Codec:</span> ${p.codec} &middot; Bandwidth saved: <span class="ok">${p.saved}</span></div>`,
      `<div><span class="ok">[SHA-256]</span> Digest verified after stream write</div>`
    ].join('');
  }
  renderExtractorPart('init_boot');

  document.querySelectorAll('#extractorPartRow .sim-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      document.querySelectorAll('#extractorPartRow .sim-btn').forEach((b) => b.classList.remove('is-active'));
      btn.classList.add('is-active');
      renderExtractorPart(btn.dataset.part);
    });
  });

  // ── Universal Flasher Console Simulator ─────────────────────────────────
  const universalCmds = {
    slot: [
      `<div><span class="dim">$</span> fastboot getvar current-slot</div>`,
      `<div><span class="cyan">current-slot: a</span></div>`,
      `<div><span class="dim">$</span> fastboot getvar is-userspace</div>`,
      `<div><span class="ok">is-userspace: yes</span> (FastbootD dynamic super ready)</div>`
    ],
    fastbootd: [
      `<div><span class="dim">$</span> fastboot reboot fastboot</div>`,
      `<div><span class="cyan">Rebooting into fastbootd...</span></div>`,
      `<div><span class="ok">[USB]</span> Re-enumerated in Userspace FastbootD</div>`
    ],
    vbmeta: [
      `<div><span class="dim">$</span> flash vbmeta --disable-verity --disable-verification</div>`,
      `<div><span class="orange">Patching AVB 2.0 header flags (0x03)</span></div>`,
      `<div><span class="ok">Sending 'vbmeta_a' (8 KB) ... OKAY</span></div>`
    ]
  };
  const universalOut = document.getElementById('universalSimOutput');
  function renderUniversalCmd(cmd) {
    if (universalOut && universalCmds[cmd]) {
      universalOut.innerHTML = universalCmds[cmd].join('');
    }
  }
  renderUniversalCmd('slot');

  document.querySelectorAll('#universalCmdRow .sim-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      document.querySelectorAll('#universalCmdRow .sim-btn').forEach((b) => b.classList.remove('is-active'));
      btn.classList.add('is-active');
      renderUniversalCmd(btn.dataset.cmd);
    });
  });
})();
