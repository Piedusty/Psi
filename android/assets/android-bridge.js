(() => {
  'use strict';

  // 1. Hardware-friendly off-screen layout culling for huge chapter lists & long-strip comics
  const style = document.createElement('style');
  style.textContent = `
    .chapter-row {
      content-visibility: auto;
      contain-intrinsic-size: 0 64px;
    }
    .media-card, .media-card-wrap, .download-card, .schedule-card {
      content-visibility: auto;
      contain-intrinsic-size: 0 260px;
    }
    .reader-strip img {
      content-visibility: auto;
      contain-intrinsic-size: 0 560px;
    }
    * {
      -webkit-tap-highlight-color: transparent;
    }
    button, .chip, .media-card, .chapter-row, .suggest-item {
      touch-action: manipulation;
    }
  `;
  document.head.appendChild(style);

  // 2. Fix reader double-tap HUD toggle misfiring while scrolling / pinching
  let tStartX = 0;
  let tStartY = 0;
  let tMoved = false;
  let multiTouch = false;

  document.addEventListener('touchstart', (e) => {
    if (!document.body.classList.contains('reader-immersive')) return;
    if (e.touches.length > 1) {
      multiTouch = true;
      tMoved = true;
      return;
    }
    multiTouch = false;
    tMoved = false;
    tStartX = e.touches[0].clientX;
    tStartY = e.touches[0].clientY;
  }, { capture: true, passive: true });

  document.addEventListener('touchmove', (e) => {
    if (!document.body.classList.contains('reader-immersive')) return;
    if (e.touches.length > 1) {
      multiTouch = true;
      tMoved = true;
      return;
    }
    const dx = e.touches[0].clientX - tStartX;
    const dy = e.touches[0].clientY - tStartY;
    if ((dx * dx + dy * dy) > (14 * 14)) {
      tMoved = true;
    }
  }, { capture: true, passive: true });

  document.addEventListener('touchend', (e) => {
    if (!document.body.classList.contains('reader-immersive')) return;
    const canvas = e.target?.closest?.('#readerCanvas');
    if (!canvas || e.target.closest('#readerHud')) return;
    if (tMoved || multiTouch) {
      // Stop scroll lift from triggering app.js's <320ms double-tap HUD toggle
      e.stopImmediatePropagation();
      tMoved = false;
      multiTouch = false;
    }
  }, { capture: true, passive: false });

  // 3. Keep native Android bridge informed about video vs comic fullscreen + subtitle bottom lock
  const syncBridgeState = () => {
    const video = document.getElementById('animeVideo');
    const isVideo = Boolean(video);
    try {
      window.PsiAndroid?.setVideoMode?.(isVideo);
    } catch (_) {}

    if (video && !video.dataset.psiPatched) {
      video.dataset.psiPatched = '1';
      const clampTracks = () => {
        if (!video.textTracks) return;
        for (let i = 0; i < video.textTracks.length; i++) {
          const cues = video.textTracks[i].cues;
          if (!cues) continue;
          for (let j = 0; j < cues.length; j++) {
            try {
              cues[j].snapToLines = true;
              cues[j].line = -2;
              cues[j].align = 'center';
            } catch (_) {}
          }
        }
      };
      video.addEventListener('loadedmetadata', clampTracks);
      video.addEventListener('timeupdate', clampTracks);
    }
  };

  // 4. Smart route history for Android Back navigation (Watch/Detail -> previous tab instead of straight to Home)
  let lastCatalogRoute = 'home';
  document.addEventListener('click', (e) => {
    const navBtn = e.target?.closest?.('[data-route]');
    if (navBtn?.dataset?.route && navBtn.dataset.route !== 'home') {
      lastCatalogRoute = navBtn.dataset.route;
    } else if (navBtn?.dataset?.route === 'home') {
      lastCatalogRoute = 'home';
    }
  }, { capture: true, passive: true });

  const origBack = window.__psiHandleBack;
  window.__psiHandleBack = () => {
    try { window.__psiFlushProgress?.(); } catch (_) {}
    if (document.fullscreenElement) {
      document.exitFullscreen?.().catch(() => {});
      return true;
    }
    const isDetailOrWatch = Boolean(document.getElementById('animeVideo') || document.querySelector('.manga-header'));
    if (isDetailOrWatch && lastCatalogRoute && lastCatalogRoute !== 'home') {
      const targetTab = document.querySelector(`#mobileBottomNav [data-route="${lastCatalogRoute}"], #mainNav [data-route="${lastCatalogRoute}"]`);
      if (targetTab) {
        const dest = lastCatalogRoute;
        lastCatalogRoute = 'home';
        targetTab.click();
        return dest !== 'home' || true;
      }
    }
    return typeof origBack === 'function' ? origBack() : false;
  };

  const mo = new MutationObserver(syncBridgeState);
  const appRoot = document.getElementById('appRoot');
  if (appRoot) {
    mo.observe(appRoot, { childList: true, subtree: false });
  }
  syncBridgeState();
})();
