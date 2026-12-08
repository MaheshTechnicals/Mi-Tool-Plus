/* ==========================================================================
   Mi Tool Plus — Locomotive Scroll v5, Reveal Choreography & Card Spotlight
   ========================================================================== */

(() => {
  'use strict';

  const prefersReducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  const scrollBar = document.getElementById('scrollProgress');
  const header = document.getElementById('siteHeader');
  const navLinks = Array.from(document.querySelectorAll('.nav-links .nav-link'));
  const sections = navLinks
    .map((link) => {
      const id = link.getAttribute('href')?.replace('#', '');
      return id ? { link, el: document.getElementById(id), top: 0 } : null;
    })
    .filter((entry) => entry && entry.el);

  let maxScroll = 0;
  let metricsReady = false;

  function cacheLayoutMetrics() {
    maxScroll = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
    for (const s of sections) {
      s.top = s.el.offsetTop;
    }
    metricsReady = true;
  }

  window.addEventListener('resize', () => window.requestAnimationFrame(cacheLayoutMetrics), { passive: true });
  window.addEventListener('load', () => window.requestAnimationFrame(cacheLayoutMetrics), { once: true });

  function updateScrollUI(scrollTop) {
    if (!metricsReady) cacheLayoutMetrics();
    if (scrollBar && maxScroll > 0) {
      const progress = Math.min(1, Math.max(0, scrollTop / maxScroll));
      scrollBar.style.transform = `scaleX(${progress.toFixed(4)})`;
    }

    if (header) {
      header.classList.toggle('is-scrolled', scrollTop > 12);
    }

    const probeY = scrollTop + 140;
    let activeId = '';
    for (const s of sections) {
      if (s.top <= probeY) {
        activeId = s.el.id;
      }
    }
    for (const { link, el } of sections) {
      link.classList.toggle('is-active', el.id === activeId);
    }
  }

  // Initialize Locomotive Scroll v5 (built on Lenis)
  let locoScroll = null;
  if (!prefersReducedMotion && typeof window.LocomotiveScroll === 'function') {
    try {
      locoScroll = new window.LocomotiveScroll({
        lenisOptions: {
          lerp: 0.085,
          duration: 1.15,
          smoothWheel: true,
          wheelMultiplier: 0.95,
          touchMultiplier: 1.5
        },
        scrollCallback: ({ scroll }) => {
          updateScrollUI(typeof scroll === 'number' ? scroll : window.scrollY || 0);
        }
      });
      window.__miLocoScroll = locoScroll;
    } catch (_) {
      locoScroll = null;
    }
  }

  // Native fallback scroll listener (also covers reduced-motion or programmatic scrollTo)
  let ticking = false;
  window.addEventListener(
    'scroll',
    () => {
      if (!ticking) {
        window.requestAnimationFrame(() => {
          updateScrollUI(window.scrollY || document.documentElement.scrollTop);
          ticking = false;
        });
        ticking = true;
      }
    },
    { passive: true }
  );

  // Smooth Locomotive anchor navigation for all #section links
  document.querySelectorAll('a[href^="#"]').forEach((anchor) => {
    anchor.addEventListener('click', (e) => {
      const href = anchor.getAttribute('href');
      if (!href || href === '#') return;
      const target = document.getElementById(href.slice(1));
      if (!target) return;

      if (locoScroll && typeof locoScroll.scrollTo === 'function') {
        e.preventDefault();
        const isTop = href === '#top';
        locoScroll.scrollTo(isTop ? 0 : target, {
          offset: isTop ? 0 : -82,
          duration: 1.1
        });
      }
    });
  });

  window.requestAnimationFrame(() => updateScrollUI(window.scrollY || 0));

  // Scroll reveal via IntersectionObserver
  const revealNodes = Array.from(document.querySelectorAll('.reveal'));
  if (prefersReducedMotion || !('IntersectionObserver' in window)) {
    revealNodes.forEach((el) => el.classList.add('is-visible'));
  } else {
    const observer = new IntersectionObserver(
      (entries) => {
        for (const entry of entries) {
          if (entry.isIntersecting) {
            entry.target.classList.add('is-visible');
            entry.target.addEventListener(
              'transitionend',
              () => {
                entry.target.style.willChange = 'auto';
              },
              { once: true }
            );
            observer.unobserve(entry.target);
          }
        }
      },
      { threshold: 0.08, rootMargin: '0px 0px -32px 0px' }
    );

    revealNodes.forEach((el) => observer.observe(el));
  }

  // Subtle GPU spotlight on Bento cards (desktop pointers only)
  if (!prefersReducedMotion && window.matchMedia('(hover: hover)').matches) {
    document.querySelectorAll('.bento-card').forEach((card) => {
      card.addEventListener('pointermove', (e) => {
        const rect = card.getBoundingClientRect();
        card.style.setProperty('--mx', `${e.clientX - rect.left}px`);
        card.style.setProperty('--my', `${e.clientY - rect.top}px`);
      });
    });
  }
})();
