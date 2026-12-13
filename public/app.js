(() => {
  'use strict';

  const root = document.getElementById('appRoot');
  const topbar = document.getElementById('topbar');
  const mainNav = document.getElementById('mainNav');
  const omniForm = document.getElementById('omniSearchForm');
  const omniInput = document.getElementById('omniSearchInput');
  const searchScope = document.getElementById('searchScope');
  const mobileNav = document.getElementById('mobileBottomNav');
  const settingsDialog = document.getElementById('settingsDialog');
  const settingsModalBody = document.getElementById('settingsModalBody');
  const searchWrap = document.getElementById('searchWrap');
  const searchSuggestions = document.getElementById('searchSuggestions');
  const readerChaptersDialog = document.getElementById('readerChaptersDialog');
  const readerChaptersBody = document.getElementById('readerChaptersBody');
  const readerSettingsDialog = document.getElementById('readerSettingsDialog');
  const readerSettingsBody = document.getElementById('readerSettingsBody');

  function loadReaderPrefs() {
    const defaults = {
      direction: 'auto', // auto | ltr | rtl | strip
      stripGap: 0,
      widthPx: 820,
      autoScrollMode: 'continuous',
      autoScrollSpeed: 150,
      progressPos: 'left',
      preloadMode: 'some',
      hideMode: 'double',
      greyscale: false,
      dimPercent: 0,
    };
    try {
      return { ...defaults, ...JSON.parse(localStorage.getItem('psi_reader_prefs') || '{}') };
    } catch (_) {
      return defaults;
    }
  }

  const state = {
    route: 'home',
    mangaSource: 'atsu',
    theme: localStorage.getItem('psi_theme') || 'yotsuba-dark',
    system: null,
    library: { continueItems: [], bookmarks: [], trackedItems: {}, aniHstsCount: 0 },
    trackers: null,
    libraryFilter: 'all',
    schedule: {
      weekOffset: 0,
      selectedDayKey: '',
      query: '',
      weekCache: new Map(),
      clockTimer: null,
    },
    homeData: null,
    homeRefreshing: false,
    routeSeq: 0,
    hls: null,
    detailChapterLimit: 120,
    watch: {
      loadSeq: 0,
      detail: null,
      miruroId: '',
      anilistId: 0,
      title: '',
      searchIndex: 1,
      episodes: [],
      epRangeIdx: 0,
      currentEp: '1',
      mode: 'sub',
      quality: 'best',
      streamData: null,
      selectedStreamIdx: 0,
      theater: false,
      autoNext: true,
      resumeTime: 0,
      duration: 0,
      lastSavedAt: 0,
      lastSavedTime: -1,
    },
    mangaDetail: null,
    mangaChapters: [],
    mangaScanlators: [],
    detailGroupFilter: '',
    reader: {
      loadSeq: 0,
      chapterId: '',
      chapterIndex: 0,
      pages: [],
      pageIndex: 0,
      mode: 'strip', // strip | single | double
      rtl: true,
      widthPx: 820,
      dataSaver: false,
      hudVisible: true,
      lockGroup: true,
      lockedGroupId: '',
      lockedGroupName: '',
      modalSearch: '',
      modalGroupFilter: '',
      modalSort: 'chapter',
      modalAsc: false,
      modalPage: 1,
      autoPlaying: false,
      autoRaf: null,
      autoStepTimer: null,
      lastTick: 0,
      resumePageIndex: null,
      resumeScrollRatio: null,
      resumeScrollY: null,
      restorePending: false,
      lastSavedAt: 0,
      lastSavedScrollY: -1,
      lastSavedPage: -1,
      prefetchChapterId: '',
      prefetchedPages: null,
      prefs: loadReaderPrefs(),
    },
  };

  function esc(v) {
    return String(v ?? '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function toast(msg) {
    const stack = document.getElementById('toastStack');
    const el = document.createElement('div');
    el.className = 'toast';
    el.textContent = msg;
    stack.appendChild(el);
    setTimeout(() => el.remove(), 3400);
  }

  async function api(url, opts = {}) {
    const res = await fetch(url, opts);
    const data = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
    return data;
  }

  function stopAutoScroll() {
    if (state.reader.autoRaf) {
      cancelAnimationFrame(state.reader.autoRaf);
      state.reader.autoRaf = null;
    }
    if (state.reader.autoStepTimer) {
      clearInterval(state.reader.autoStepTimer);
      state.reader.autoStepTimer = null;
    }
    state.reader.autoPlaying = false;
  }

  function stopScheduleClock() {
    if (state.schedule?.clockTimer) {
      clearInterval(state.schedule.clockTimer);
      state.schedule.clockTimer = null;
    }
  }

  function destroyPlayer() {
    if (state.hls) {
      state.hls.destroy();
      state.hls = null;
    }
    stopAutoScroll();
    stopScheduleClock();
    document.body.classList.remove('reader-immersive');
  }

  function setNavActive(routeName) {
    mainNav?.querySelectorAll('.nav-pill').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.route === routeName);
    });
    mobileNav?.querySelectorAll('.mb-nav-btn').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.route === routeName);
    });
  }

  function updateEngineBadge() {
    const dot = document.getElementById('engineDot');
    const txt = document.getElementById('engineBadgeText');
    if (txt) txt.textContent = 'Settings';
    if (!dot || !state.system) return;
    dot.style.background = '#10b981';
  }

  async function refreshSystemAndLibrary() {
    const [sys, lib, trk] = await Promise.all([
      api('/api/system/status'),
      api('/api/library'),
      api('/api/trackers/status').catch(() => null),
    ]);
    state.system = sys;
    state.library = lib;
    if (trk) state.trackers = trk;
    state.watch.quality = sys.config?.defaultQuality || 'best';
    state.watch.mode = sys.config?.defaultAudio || 'sub';
    state.reader.dataSaver = Boolean(sys.config?.dataSaver);
    updateEngineBadge();
  }

  function isBookmarked(key) {
    return (state.library.bookmarks || []).some((b) => b.key === key);
  }

  async function toggleBookmarkItem(item) {
    const res = await api('/api/library/bookmark', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(item),
    });
    state.library = res.library;
    toast(res.bookmarked ? `Saved "${item.title}" to Library` : `Removed "${item.title}" from Library`);
  }

  async function recordProgress(entry) {
    try {
      state.library = await api('/api/library/progress', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(entry),
      });
    } catch (_) {}
  }

  function formatClock(secs) {
    const s = Math.max(0, Math.floor(Number(secs) || 0));
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const r = s % 60;
    return h > 0
      ? `${h}:${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`
      : `${m}:${String(r).padStart(2, '0')}`;
  }

  function inferComicSource(comicId = '', chapterId = '') {
    const id = String(chapterId || comicId || '');
    if (id.startsWith('at:')) return 'atsu';
    if (id.startsWith('wc:')) return 'weebcentral';
    if (id.startsWith('mp:')) return 'mangapill';
    if (id) return 'mangadex';
    return '';
  }

  function getReaderScrollRatio() {
    const maxScroll = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
    return Math.min(1, Math.max(0, (window.scrollY || 0) / maxScroll));
  }

  function buildCurrentProgressPayload(forceZero = false) {
    if (state.route === 'watch' && state.watch.miruroId) {
      const w = state.watch;
      const video = document.getElementById('animeVideo');
      const videoReady = Boolean(video && (video.readyState >= 1 || video.duration > 0 || video.currentTime > 0));
      const pendingResume = Number(w.resumeTime || 0);
      const t = forceZero
        ? 0
        : (pendingResume > 2
            ? Math.max(Number(videoReady ? (video.currentTime || 0) : 0), pendingResume)
            : (videoReady ? Number(video.currentTime || 0) : 0));
      const dur = Number(video?.duration || w.duration || 0);
      const cleanT = Math.max(0, Math.floor(Number.isFinite(t) ? t : 0));
      const cleanDur = Math.max(0, Math.floor(Number.isFinite(dur) ? dur : 0));
      const activeServer = w.preferredServer || shortServerName(w.streamData?.streams?.[w.selectedStreamIdx]?.server || '');
      return {
        key: `anime:${w.anilistId || w.miruroId}`,
        mediaType: 'anime',
        miruroId: w.miruroId,
        anilistId: String(w.anilistId || ''),
        title: w.title,
        searchIndex: w.searchIndex || 1,
        coverUrl: w.detail?.coverUrl || '',
        episodeCount: w.episodes.length,
        episode: String(w.currentEp || '1'),
        mode: w.mode,
        quality: w.quality,
        streamServer: activeServer,
        playbackTime: cleanT,
        duration: cleanDur,
        progressValue: String(w.currentEp || '1'),
        progressLabel: `EP ${w.currentEp || '1'}${cleanT > 2 ? ` · ${formatClock(cleanT)}` : ''}`,
      };
    }

    if (state.route === 'reader' && state.mangaDetail && state.reader.chapterId) {
      const d = state.mangaDetail;
      const r = state.reader;
      const ch = state.mangaChapters[r.chapterIndex];
      if (!ch) return null;
      const chNum = ch.chapter || String(r.chapterIndex + 1);
      const isStrip = r.mode === 'strip';
      const rawRatio = forceZero
        ? 0
        : (isStrip ? (r.restorePending && r.resumeScrollRatio != null ? Number(r.resumeScrollRatio) : getReaderScrollRatio()) : 0);
      const rawScrollY = forceZero
        ? 0
        : (isStrip ? (r.restorePending && r.resumeScrollY != null ? Number(r.resumeScrollY) : Math.max(0, Math.round(window.scrollY || 0))) : 0);
      const pageIdx = forceZero ? 0 : Math.max(0, Number(r.pageIndex || 0));
      const posBadge = isStrip
        ? (rawRatio > 0.03 ? `${Math.round(rawRatio * 100)}%` : '')
        : (r.pages.length > 0 && pageIdx > 0 ? `p.${pageIdx + 1}` : '');
      return {
        key: `${d.mediaType || 'manhwa'}:${d.mangadexId}`,
        mediaType: d.mediaType || 'manhwa',
        mangadexId: d.mangadexId,
        anilistId: d.anilistId || '',
        title: d.title,
        coverUrl: d.coverUrl || '',
        source: d.source || inferComicSource(d.mangadexId, ch.id),
        chapterId: ch.id,
        chapter: chNum,
        chapterTitle: ch.title || '',
        scanId: ch.scanId || '',
        group: ch.group || '',
        lockGroup: Boolean(r.lockGroup),
        readerMode: r.mode,
        pageIndex: pageIdx,
        pageCount: r.pages.length || 0,
        scrollY: rawScrollY,
        scrollRatio: Number(rawRatio.toFixed(4)),
        progressValue: chNum,
        progressLabel: `Ch.${chNum}${ch.group ? ` · ${ch.group}` : ''}${posBadge ? ` · ${posBadge}` : ''}`,
      };
    }
    return null;
  }

  let readerSaveTimer = null;
  function flushActiveProgress(useBeacon = false, forceZero = false) {
    const payload = buildCurrentProgressPayload(forceZero);
    if (!payload) return Promise.resolve();

    // Update local cache immediately so Continue cards stay in sync offline or before round-trip
    const cur = state.library.continueItems || [];
    const nextItem = { ...payload, updatedAt: Date.now() };
    state.library = {
      ...state.library,
      continueItems: [nextItem, ...cur.filter((x) => x.key !== payload.key)].slice(0, 60),
    };

    if (useBeacon) {
      const json = JSON.stringify(payload);
      let sent = false;
      try {
        if (navigator.sendBeacon) {
          sent = navigator.sendBeacon('/api/library/progress', new Blob([json], { type: 'application/json' }));
        }
      } catch (_) {}
      if (!sent) {
        fetch('/api/library/progress', {
          method: 'POST',
          keepalive: true,
          headers: { 'Content-Type': 'application/json' },
          body: json,
        }).catch(() => {});
      }
      return Promise.resolve();
    }
    return recordProgress(payload);
  }

  // ---------- Card Renderers ----------
  function renderMediaCard(item, kindOverride = '', opts = {}) {
    const kind = kindOverride || item.mediaType || (item.miruroId || item.episodes !== undefined || item.episodeCount !== undefined ? 'anime' : 'manga');
    const isAnime = kind === 'anime';
    const isContinue = Boolean(opts.isContinue || opts.removableList === 'continue');
    const badgeClass = isAnime ? 'badge-anime' : (kind === 'manhwa' ? 'badge-manhwa' : '');
    const label = kind.toUpperCase();
    const score = item.averageScore ? `★ ${(item.averageScore / 10).toFixed(1)}` : (item.seasonYear ? `${item.seasonYear}` : '');
    const subLeft = isAnime
      ? (item.episodeCount ? `${item.episodeCount} eps` : (item.format || 'TV'))
      : (item.lastChapter ? `Ch. ${item.lastChapter}` : (item.status || 'Series'));

    const epNum = item.episode || (isAnime ? (item.progressValue || '') : '');
    const chNum = item.chapter || (!isAnime ? (item.progressValue || '') : '');
    const playbackTime = Number(item.playbackTime || 0);
    const duration = Number(item.duration || 0);
    const pageIndex = Number(item.pageIndex || 0);
    const pageCount = Number(item.pageCount || 0);
    const scrollRatio = Number(item.scrollRatio || 0);
    const scrollY = Number(item.scrollY || 0);

    let progressPct = 0;
    if (isContinue) {
      if (isAnime && playbackTime > 2 && duration > 10) {
        progressPct = Math.min(100, Math.max(4, Math.round((playbackTime / duration) * 100)));
      } else if (!isAnime) {
        if (scrollRatio > 0.02) {
          progressPct = Math.min(100, Math.max(4, Math.round(scrollRatio * 100)));
        } else if (pageCount > 1 && pageIndex > 0) {
          progressPct = Math.min(100, Math.max(4, Math.round(((pageIndex + 1) / pageCount) * 100)));
        }
      }
    }

    let badgeLabel = item.progressLabel || '';
    if (isContinue && !badgeLabel) {
      if (isAnime && epNum) {
        badgeLabel = `EP ${epNum}${playbackTime > 2 ? ` · ${formatClock(playbackTime)}` : ''}`;
      } else if (!isAnime && chNum) {
        badgeLabel = `Ch.${chNum}${item.group ? ` · ${item.group}` : ''}`;
      }
    }

    const payload = encodeURIComponent(JSON.stringify({
      kind,
      miruroId: item.miruroId || '',
      anilistId: item.anilistId || 0,
      mangadexId: item.mangadexId || '',
      title: item.title || '',
      searchIndex: item.searchIndex || 1,
      coverUrl: item.coverUrl || '',
      episode: epNum,
      playbackTime,
      duration,
      mode: item.mode || '',
      quality: item.quality || '',
      streamServer: item.streamServer || '',
      source: item.source || '',
      chapterId: item.chapterId || '',
      chapter: chNum,
      scanId: item.scanId || '',
      group: item.group || '',
      lockGroup: item.lockGroup !== false,
      pageIndex,
      pageCount,
      scrollY,
      scrollRatio,
      readerMode: item.readerMode || '',
      progressLabel: badgeLabel,
      progressValue: item.progressValue || '',
      isContinue,
    }));

    const cardHtml = `
      <button class="media-card" type="button" data-open-media="${payload}">
        <div class="media-thumb">
          ${item.coverUrl ? `<img src="${esc(item.coverUrl)}" alt="${esc(item.title)}" loading="lazy">` : ''}
          <span class="badge-tl ${badgeClass}">${esc(label)}</span>
          ${score ? `<span class="badge-tr">${esc(score)}</span>` : ''}
          ${badgeLabel ? `<span class="badge-bl">${esc(badgeLabel)}</span>` : ''}
          ${progressPct > 0 ? `<div class="card-progress"><div class="card-progress-fill" style="width:${progressPct}%"></div></div>` : ''}
        </div>
        <div class="media-info">
          <div class="media-title">${esc(item.title)}</div>
          <div class="media-sub">
            <span>${esc(subLeft)}</span>
            <span>${esc(item.status || '')}</span>
          </div>
        </div>
      </button>
    `;

    if (opts.removableList && item.key) {
      return `
        <div class="media-card-wrap">
          ${cardHtml}
          <button class="card-remove-btn" type="button"
            data-lib-remove="${esc(item.key)}"
            data-lib-list="${esc(opts.removableList)}"
            data-lib-title="${esc(item.title || 'item')}"
            title="Remove from Library"
            aria-label="Remove ${esc(item.title || 'item')} from Library">✕</button>
        </div>
      `;
    }
    return cardHtml;
  }

  function bindMediaCardClicks(container) {
    container.querySelectorAll('[data-open-media]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const meta = JSON.parse(decodeURIComponent(btn.dataset.openMedia));
        if (meta.kind === 'anime') {
          safeRun(() => openAnimeWatch({ ...meta, resume: Boolean(meta.isContinue) }));
        } else if (meta.isContinue && (meta.chapterId || meta.chapter || meta.progressValue)) {
          safeRun(() => resumeMangaProgress(meta));
        } else {
          safeRun(() => openMangaDetail(meta.mangadexId, meta));
        }
      });
    });
  }

  // ---------- Home / Discover ----------
  async function renderHome(forceRefresh = false) {
    state.route = 'home';
    setNavActive('home');
    topbar.classList.remove('reader-hidden');
    destroyPlayer();

    if (!state.homeData || forceRefresh) {
      root.innerHTML = `<div class="loading-screen"><div class="spinner"></div><p>Loading trending anime, manhwa &amp; manga...</p></div>`;
      try {
        state.homeData = await api(forceRefresh ? '/api/home?refresh=1' : '/api/home');
        state.library = state.homeData.library || state.library;
      } catch (err) {
        state.homeData = { trendingAnime: [], topManhwa: [], topManga: [], schedule: [], offline: true };
      }
    }

    const anime = state.homeData.trendingAnime || [];
    const manhwa = state.homeData.topManhwa || [];
    const manga = state.homeData.topManga || [];
    const schedule = state.homeData.schedule || [];
    const continueItems = state.library.continueItems || [];
    const hero = anime[0] || {};
    const isOffline = Boolean(state.homeData.offline);
    const hasAnyCatalog = Boolean(hero.title || anime.length || manhwa.length || manga.length);

    root.innerHTML = `
      ${isOffline ? `
      <div class="offline-banner">
        <div>
          <strong>Connection unavailable</strong>
          <span>${hasAnyCatalog ? 'Showing cached catalog & saved library.' : 'Turn on Wi-Fi or Mobile Data to load live titles.'}</span>
        </div>
        <div class="btn-row">
          <button class="btn btn-sm btn-primary" id="retryHomeBtn" type="button">↻ Retry</button>
          <button class="btn btn-sm" id="offlineGoDlBtn" type="button">Offline</button>
        </div>
      </div>` : ''}
      ${!hasAnyCatalog ? `
      <div class="empty-state" style="margin-bottom:20px">
        <h3 style="margin-top:0">Ready when you are</h3>
        <p>No internet connection was reached yet. Tap <strong>Retry</strong> once data/Wi-Fi is active, or open your downloaded episodes and saved library.</p>
        <div class="btn-row" style="justify-content:center;margin-top:12px">
          <button class="btn btn-primary" id="emptyRetryHomeBtn" type="button">↻ Retry Connection</button>
          <button class="btn" type="button" data-nav="downloaded">Offline Downloads</button>
        </div>
      </div>` : ''}
      ${hero.title ? `
      <section class="hero">
        ${(hero.bannerUrl || hero.coverUrl) ? `<img class="hero-backdrop" src="${esc(hero.bannerUrl || hero.coverUrl)}" alt="">` : ''}
        <div class="hero-scrim"></div>
        <div class="hero-content">
          <span class="eyebrow">● Featured Spotlight</span>
          <h1>${esc(hero.title)}</h1>
          <div class="hero-meta">
            <span>${esc(hero.format || 'TV')}</span>
            ${hero.seasonYear ? `<span>• ${hero.seasonYear}</span>` : ''}
            ${hero.episodeCount ? `<span>• ${hero.episodeCount} Episodes</span>` : ''}
            ${hero.averageScore ? `<span>• ★ ${(hero.averageScore / 10).toFixed(1)}</span>` : ''}
          </div>
          <p class="hero-desc">${esc(hero.description || '')}</p>
          <div class="btn-row">
            <button class="btn btn-primary" id="heroWatchBtn" type="button">▶ Watch Now</button>
            <button class="btn btn-cyan" id="heroSearchMangaBtn" type="button">📖 Read Comics</button>
          </div>
        </div>
        ${hero.coverUrl ? `<div class="hero-poster"><img src="${esc(hero.coverUrl)}" alt="${esc(hero.title)}"></div>` : ''}
      </section>` : ''}

      ${continueItems.length ? `
      <section class="section-block">
        <div class="section-header">
          <h2>Continue Watching &amp; Reading</h2>
          <button class="btn btn-sm" type="button" data-nav="library">Manage Library</button>
        </div>
        <div class="rail">
          ${continueItems.map((c) => renderMediaCard(c, c.mediaType, { isContinue: true })).join('')}
        </div>
      </section>` : ''}

      <section class="section-block">
        <div class="section-header">
          <h2>Trending Anime <span class="eyebrow">HD Streaming</span></h2>
          <button class="btn btn-sm" type="button" data-nav="anime">Browse Anime →</button>
        </div>
        <div class="rail">${anime.map((a) => renderMediaCard(a, 'anime')).join('')}</div>
      </section>

      <section class="section-block">
        <div class="section-header">
          <h2>Top Manhwa <span class="eyebrow" style="color:var(--emerald)">Long-Strip Webtoon</span></h2>
          <button class="btn btn-sm" type="button" data-nav="manhwa">Browse Manhwa →</button>
        </div>
        <div class="rail">${manhwa.map((m) => renderMediaCard(m, 'manhwa')).join('')}</div>
      </section>

      <section class="section-block">
        <div class="section-header">
          <h2>Top Manga <span class="eyebrow">Japanese Comics</span></h2>
          <button class="btn btn-sm" type="button" data-nav="manga">Browse Manga →</button>
        </div>
        <div class="rail">${manga.map((m) => renderMediaCard(m, 'manga')).join('')}</div>
      </section>

      ${schedule.length ? `
      <section class="section-block">
        <div class="section-header">
          <h2>Upcoming Episode Countdowns <span class="eyebrow">Release Radar</span></h2>
          <button class="btn btn-sm" type="button" data-nav="schedule">Full Schedule →</button>
        </div>
        <div class="schedule-grid">
          ${schedule.slice(0, 6).map(renderScheduleCard).join('')}
        </div>
      </section>` : ''}
    `;

    bindMediaCardClicks(root);
    bindScheduleCardClicks(root);
    root.querySelectorAll('[data-nav]').forEach((b) => {
      b.addEventListener('click', () => navigate(b.dataset.nav));
    });
    const hw = document.getElementById('heroWatchBtn');
    if (hw) hw.addEventListener('click', () => openAnimeWatch({
      kind: 'anime',
      anilistId: hero.anilistId,
      title: hero.title,
      coverUrl: hero.coverUrl,
    }));
    const hm = document.getElementById('heroSearchMangaBtn');
    if (hm) hm.addEventListener('click', () => runOmniSearch(hero.title, 'all'));
    document.getElementById('retryHomeBtn')?.addEventListener('click', () => safeRun(() => renderHome(true)));
    document.getElementById('emptyRetryHomeBtn')?.addEventListener('click', () => safeRun(() => renderHome(true)));
    document.getElementById('offlineGoDlBtn')?.addEventListener('click', () => navigate('downloaded'));

    if (state.homeData?.stale && !forceRefresh && !state.homeRefreshing) {
      state.homeRefreshing = true;
      setTimeout(async () => {
        try {
          const fresh = await api('/api/home?refresh=1');
          if (fresh && !fresh.offline) {
            state.homeData = fresh;
            if (fresh.library) state.library = fresh.library;
            if (state.route === 'home') renderHome(false);
          }
        } catch (_) {
        } finally {
          state.homeRefreshing = false;
        }
      }, 900);
    }

    // Quietly prewarm current week schedule cache so Schedule tab opens instantly
    const mon = getMondayStart(new Date());
    const wStart = Math.floor(mon.getTime() / 1000) - 3600;
    const wEnd = Math.floor(mon.getTime() / 1000) + 7 * 86400 + 3600;
    const wKey = `${wStart}|${wEnd}`;
    if (!state.schedule.weekCache.has(wKey)) {
      setTimeout(() => {
        if (state.schedule.weekCache.has(wKey)) return;
        api(`/api/schedule/week?start=${wStart}&end=${wEnd}`)
          .then((res) => { if (res?.items) state.schedule.weekCache.set(wKey, res.items); })
          .catch(() => {});
      }, 1500);
    }
  }

  // ---------- Catalog / Browse ----------
  async function renderAnimeCatalog(sort = 'TRENDING_DESC', page = 1) {
    state.route = 'anime';
    setNavActive('anime');
    topbar.classList.remove('reader-hidden');
    destroyPlayer();
    root.innerHTML = `<div class="loading-screen"><div class="spinner"></div><p>Loading anime catalog...</p></div>`;
    const data = await api(`/api/anime/trending?sort=${encodeURIComponent(sort)}&page=${page}`);
    const items = data.items || [];
    root.innerHTML = `
      <div class="filter-bar">
        <div>
          <span class="eyebrow">HD Streaming Catalog</span>
          <h2 style="margin:4px 0 0;font-family:var(--font-display)">Stream &amp; Download Anime</h2>
        </div>
        <div class="chip-group">
          ${[
            ['TRENDING_DESC', 'Trending'],
            ['POPULARITY_DESC', 'Most Popular'],
            ['SCORE_DESC', 'Top Rated'],
          ].map(([k, lbl]) => `<button class="chip ${sort === k ? 'active' : ''}" data-sort="${k}" type="button">${lbl}</button>`).join('')}
        </div>
      </div>
      <div class="grid-catalog">${items.map((a) => renderMediaCard(a, 'anime')).join('')}</div>
      <div class="btn-row" style="justify-content:center;margin-top:24px;">
        ${page > 1 ? `<button class="btn" id="prevPageBtn" type="button">← Previous</button>` : ''}
        <button class="btn" id="nextPageBtn" type="button">Next Page →</button>
      </div>
    `;
    bindMediaCardClicks(root);
    root.querySelectorAll('[data-sort]').forEach((b) => b.addEventListener('click', () => renderAnimeCatalog(b.dataset.sort, 1)));
    document.getElementById('prevPageBtn')?.addEventListener('click', () => renderAnimeCatalog(sort, page - 1));
    document.getElementById('nextPageBtn')?.addEventListener('click', () => renderAnimeCatalog(sort, page + 1));
  }

  async function renderMangaCatalog(type = 'manhwa', sort = 'followedCount', page = 1, query = '', source = state.mangaSource) {
    state.route = type === 'manga' ? 'manga' : 'manhwa';
    state.mangaSource = source || 'atsu';
    setNavActive(state.route);
    topbar.classList.remove('reader-hidden');
    destroyPlayer();
    const sourceLabels = {
      atsu: 'Server 1',
      weebcentral: 'Server 2',
      mangapill: 'Server 3',
      mangadex: 'Server 4',
    };
    root.innerHTML = `<div class="loading-screen"><div class="spinner"></div><p>Loading ${esc(type)} catalog from ${esc(sourceLabels[state.mangaSource] || state.mangaSource)}...</p></div>`;

    const data = await api(`/api/manga/browse?source=${encodeURIComponent(state.mangaSource)}&type=${encodeURIComponent(type)}&sort=${encodeURIComponent(sort)}&page=${page}&q=${encodeURIComponent(query)}`);
    const items = data.items || [];
    const labelMap = { manhwa: 'Manhwa (Korean)', manga: 'Manga (Japanese)', manhua: 'Manhua (Chinese)', all: 'All Comics' };

    root.innerHTML = `
      <div class="filter-bar">
        <div class="chip-group">
          ${['manhwa', 'manga', 'manhua'].map((t) => `<button class="chip ${type === t ? 'active' : ''}" data-mtype="${t}" type="button">${labelMap[t]}</button>`).join('')}
        </div>
        <div class="chip-group">
          ${[
            ['atsu', 'Server 1 (Multi-Scan)'],
            ['weebcentral', 'Server 2'],
            ['mangapill', 'Server 3'],
            ['mangadex', 'Server 4'],
          ].map(([src, lbl]) => `<button class="chip ${state.mangaSource === src ? 'active' : ''}" data-msource="${src}" type="button">${lbl}</button>`).join('')}
        </div>
        <div class="chip-group">
          ${[
            ['followedCount', 'Popular'],
            ['latestUploadedChapter', 'Latest'],
            ['rating', 'Top Rated'],
          ].map(([k, lbl]) => `<button class="chip ${sort === k ? 'active' : ''}" data-msort="${k}" type="button">${lbl}</button>`).join('')}
        </div>
      </div>
      ${items.length
        ? `<div class="grid-catalog">${items.map((m) => renderMediaCard(m, m.mediaType || type)).join('')}</div>`
        : `<div class="empty-state">No ${esc(type)} titles matched on ${esc(sourceLabels[state.mangaSource])}. Try switching source above.</div>`}
      <div class="btn-row" style="justify-content:center;margin-top:24px;">
        ${page > 1 ? `<button class="btn" id="mPrevBtn" type="button">← Previous</button>` : ''}
        <button class="btn" id="mNextBtn" type="button">Next Page →</button>
      </div>
    `;
    bindMediaCardClicks(root);
    root.querySelectorAll('[data-mtype]').forEach((b) => b.addEventListener('click', () => safeRun(() => renderMangaCatalog(b.dataset.mtype, sort, 1, query, state.mangaSource))));
    root.querySelectorAll('[data-msource]').forEach((b) => b.addEventListener('click', () => safeRun(() => renderMangaCatalog(type, sort, 1, query, b.dataset.msource))));
    root.querySelectorAll('[data-msort]').forEach((b) => b.addEventListener('click', () => safeRun(() => renderMangaCatalog(type, b.dataset.msort, 1, query, state.mangaSource))));
    document.getElementById('mPrevBtn')?.addEventListener('click', () => safeRun(() => renderMangaCatalog(type, sort, page - 1, query, state.mangaSource)));
    document.getElementById('mNextBtn')?.addEventListener('click', () => safeRun(() => renderMangaCatalog(type, sort, page + 1, query, state.mangaSource)));
  }

  // ---------- Unified Search ----------
  async function runOmniSearch(query, scope = 'all', sourceOverride = state.mangaSource) {
    const q = (query || '').trim();
    if (!q) {
      toast('Enter a title to search');
      omniInput.focus();
      return;
    }
    const mySeq = ++state.routeSeq;
    state.mangaSource = sourceOverride || 'atsu';
    omniInput.value = q;
    searchScope.value = scope;
    topbar.classList.remove('reader-hidden');
    destroyPlayer();
    setNavActive(scope === 'anime' || scope === 'manga' || scope === 'manhwa' ? scope : '');
    root.innerHTML = `<div class="loading-screen"><div class="spinner"></div><p>Searching "${esc(q)}"...</p></div>`;

    const wantAnime = scope === 'all' || scope === 'anime';
    const wantComics = scope !== 'anime';
    const comicType = scope === 'all' ? 'all' : scope;

    const [animeRes, comicRes] = await Promise.all([
      wantAnime ? api(`/api/anime/search?q=${encodeURIComponent(q)}`).catch(() => ({ items: [] })) : Promise.resolve({ items: [] }),
      wantComics ? api(`/api/manga/browse?source=${encodeURIComponent(state.mangaSource)}&type=${encodeURIComponent(comicType)}&q=${encodeURIComponent(q)}&limit=24`).catch(() => ({ items: [] })) : Promise.resolve({ items: [] }),
    ]);
    if (mySeq !== state.routeSeq) return;

    const comicItems = comicRes.items || [];
    const manhwaItems = comicItems.filter((i) => (i.mediaType || '').toLowerCase() === 'manhwa');
    const mangaItems = comicItems.filter((i) => (i.mediaType || '').toLowerCase() === 'manga');
    const manhuaItems = comicItems.filter((i) => (i.mediaType || '').toLowerCase() === 'manhua');

    root.innerHTML = `
      <div class="filter-bar">
        <div>
          <span class="eyebrow">Unified Search</span>
          <h2 style="margin:4px 0 0;font-family:var(--font-display)">Results for "${esc(q)}"</h2>
        </div>
        ${wantComics ? `
        <div class="chip-group">
          ${[
            ['atsu', 'Server 1 (Multi-Scan)'],
            ['weebcentral', 'Server 2'],
            ['mangapill', 'Server 3'],
            ['mangadex', 'Server 4'],
          ].map(([src, lbl]) => `<button class="chip ${state.mangaSource === src ? 'active' : ''}" data-search-src="${src}" type="button">${lbl}</button>`).join('')}
        </div>` : ''}
      </div>

      ${wantAnime ? `
      <section class="section-block">
        <div class="section-header">
          <h2>Anime (${(animeRes.items || []).length})</h2>
        </div>
        ${(animeRes.items || []).length
          ? `<div class="grid-catalog">${animeRes.items.map((a) => renderMediaCard(a, 'anime')).join('')}</div>`
          : `<div class="empty-state">No matching anime found.</div>`}
      </section>` : ''}

      ${wantComics ? (
        scope === 'all' ? `
          <section class="section-block">
            <div class="section-header"><h2>Manhwa (${manhwaItems.length})</h2></div>
            ${manhwaItems.length
              ? `<div class="grid-catalog">${manhwaItems.map((m) => renderMediaCard(m, 'manhwa')).join('')}</div>`
              : `<div class="empty-state">No manhwa results on ${esc(state.mangaSource)}.</div>`}
          </section>
          <section class="section-block">
            <div class="section-header"><h2>Manga (${mangaItems.length})</h2></div>
            ${mangaItems.length
              ? `<div class="grid-catalog">${mangaItems.map((m) => renderMediaCard(m, 'manga')).join('')}</div>`
              : `<div class="empty-state">No manga results on ${esc(state.mangaSource)}.</div>`}
          </section>
          ${manhuaItems.length ? `
          <section class="section-block">
            <div class="section-header"><h2>Manhua (${manhuaItems.length})</h2></div>
            <div class="grid-catalog">${manhuaItems.map((m) => renderMediaCard(m, 'manhua')).join('')}</div>
          </section>` : ''}
        ` : `
          <section class="section-block">
            <div class="section-header"><h2>${esc(comicType.toUpperCase())} (${comicItems.length})</h2></div>
            ${comicItems.length
              ? `<div class="grid-catalog">${comicItems.map((m) => renderMediaCard(m, m.mediaType || comicType)).join('')}</div>`
              : `<div class="empty-state">No ${esc(comicType)} results on ${esc(state.mangaSource)}. Try switching source above.</div>`}
          </section>
        `
      ) : ''}
    `;
    bindMediaCardClicks(root);
    root.querySelectorAll('[data-search-src]').forEach((btn) => {
      btn.addEventListener('click', () => safeRun(() => runOmniSearch(q, scope, btn.dataset.searchSrc)));
    });
  }

  // ---------- Anime Watch Room ----------
  async function openAnimeWatch(meta) {
    if (state.route === 'watch' || state.route === 'reader') {
      flushActiveProgress(true);
    }
    const myRouteSeq = ++state.routeSeq;
    const myWatchSeq = ++state.watch.loadSeq;
    state.route = 'watch';
    setNavActive('anime');
    topbar.classList.remove('reader-hidden');
    destroyPlayer();
    root.innerHTML = `<div class="loading-screen"><div class="spinner"></div><p>Loading episodes for "${esc(meta.title)}"...</p></div>`;

    const params = new URLSearchParams();
    if (meta.miruroId) params.set('id', meta.miruroId);
    if (meta.anilistId) params.set('anilistId', String(meta.anilistId));
    if (meta.title) params.set('title', meta.title);

    const wantedEpHint = meta.episode ? String(meta.episode).trim() : '';
    const prefMode = (meta.resume && meta.mode) ? meta.mode : (state.system?.config?.defaultAudio || state.watch.mode || 'sub');
    const prefQuality = (meta.resume && meta.quality) ? meta.quality : (state.system?.config?.defaultQuality || state.watch.quality || 'best');
    params.set('ep', wantedEpHint || '1');
    params.set('mode', prefMode);

    let preloadedStream = null;
    let detail;
    if (meta.miruroId) {
      const preEp = wantedEpHint || '1';
      const qs = new URLSearchParams({
        id: meta.miruroId,
        ep: preEp,
        mode: prefMode,
        quality: prefQuality,
        title: meta.title || '',
        nth: String(meta.searchIndex || 1),
      });
      const [detRes, strRes] = await Promise.allSettled([
        api(`/api/anime/detail?${params.toString()}`),
        api(`/api/anime/stream?${qs.toString()}`),
      ]);
      if (myRouteSeq !== state.routeSeq) return;
      if (detRes.status !== 'fulfilled') throw detRes.reason;
      detail = detRes.value;
      if (strRes.status === 'fulfilled') {
        preloadedStream = { ep: preEp, mode: prefMode, data: strRes.value };
      }
    } else {
      detail = await api(`/api/anime/detail?${params.toString()}`);
      if (myRouteSeq !== state.routeSeq) return;
    }

    const eps = detail.episodes || [];
    let matchedEp = '';
    if (wantedEpHint) {
      if (eps.includes(wantedEpHint)) {
        matchedEp = wantedEpHint;
      } else {
        const wantedNum = Number(wantedEpHint);
        if (!Number.isNaN(wantedNum)) {
          matchedEp = eps.find((e) => Number(e) === wantedNum) || '';
        }
      }
    }
    const targetEp = matchedEp || eps[0] || '1';
    const resumeTime = meta.resume && matchedEp ? Number(meta.playbackTime || 0) : 0;
    const effectiveMode = (!detail.hasDub && prefMode === 'dub') ? 'sub' : prefMode;

    state.watch = {
      ...state.watch,
      detail,
      miruroId: detail.miruroId || meta.miruroId || '',
      anilistId: Number(detail.anilistId || meta.anilistId || 0),
      title: detail.title || meta.title || 'Anime',
      searchIndex: meta.searchIndex || detail.searchIndex || 1,
      episodes: eps,
      currentEp: targetEp,
      epRangeIdx: Math.max(0, Math.floor(Math.max(0, eps.indexOf(targetEp)) / 50)),
      mode: effectiveMode,
      quality: prefQuality,
      preferredServer: (meta.resume && meta.streamServer) ? meta.streamServer : '',
      streamData: null,
      selectedStreamIdx: 0,
      triedServers: new Set(),
      resumeTime,
      duration: Number(meta.duration || 0),
      lastSavedAt: 0,
      lastSavedTime: -1,
    };

    renderWatchSkeleton();
    if (state.watch.miruroId && eps.length) {
      const preData = (preloadedStream && preloadedStream.ep === targetEp) ? preloadedStream.data : null;
      await loadAnimeEpisode(targetEp, { resumeTime, preloadedData: preData });
    } else if (detail.noAnimeAdaptation) {
      setPlayerOverlay(`"${state.watch.title}" is a Manga/Manhwa with no anime adaptation.`);
    } else {
      setPlayerOverlay(`No playable streams found for "${state.watch.title}"${detail.status ? ` (Status: ${detail.status})` : ''}.`);
    }
  }

  function renderWatchSkeleton() {
    const w = state.watch;
    const d = w.detail || {};
    const key = `anime:${w.anilistId || w.miruroId}`;
    const saved = isBookmarked(key);
    const totalRanges = Math.max(1, Math.ceil(w.episodes.length / 50));
    const startIdx = w.epRangeIdx * 50;
    const sliceEps = w.episodes.slice(startIdx, startIdx + 50);

    root.innerHTML = `
      <div class="watch-layout ${w.theater ? 'theater' : ''}" id="watchLayout">
        <div>
          <div class="player-shell" id="playerShell">
            <video id="animeVideo" controls playsinline crossorigin="anonymous"></video>
            <div class="player-overlay-msg" id="playerOverlay">
              <div class="spinner"></div>
              <p>Loading video stream...</p>
            </div>
          </div>

          <div class="player-controls-bar">
            <div class="control-row">
              <div class="btn-row">
                <button class="btn btn-sm" id="prevEpBtn" type="button">⏮ Prev Ep</button>
                <button class="btn btn-sm btn-primary" id="nextEpBtn" type="button">Next Ep ⏭</button>
                <button class="btn btn-sm" id="skipIntroBtn" type="button" title="Skip ~85s opening">+85s Skip OP</button>
                <button class="btn btn-sm" id="restartEpBtn" type="button" title="Restart current episode from 0:00">↺ Restart Ep</button>
                ${w.episodes.length > 1 && w.currentEp !== w.episodes[0]
                  ? `<button class="btn btn-sm" id="restartSeriesBtn" type="button" title="Start from Episode ${esc(w.episodes[0])}">↺ Ep ${esc(w.episodes[0])}</button>`
                  : ''}
              </div>
              <div class="btn-row">
                <button class="btn btn-sm btn-cyan" id="downloadEpBtn" type="button">⬇ Download</button>
                <button class="btn btn-sm" id="bookmarkAnimeBtn" type="button">${saved ? '★ Saved' : '☆ Save'}</button>
                <button class="btn btn-sm" id="theaterBtn" type="button">${w.theater ? 'Default View' : 'Theater'}</button>
              </div>
            </div>

            <div class="stream-select-grid">
              <div class="select-group">
                <label for="audioModeSelect">Audio Track</label>
                <select class="select-pill" id="audioModeSelect" aria-label="Sub or Dub">
                  <option value="sub" ${w.mode === 'sub' ? 'selected' : ''}>Subtitled</option>
                  ${d.hasDub ? `<option value="dub" ${w.mode === 'dub' ? 'selected' : ''}>Dubbed</option>` : ''}
                </select>
              </div>
              <div class="select-group">
                <label for="streamServerSelect">Quality &amp; Server</label>
                <select class="select-pill" id="streamServerSelect" aria-label="Server & Quality">
                  <option>Loading servers...</option>
                </select>
              </div>
              <div class="select-group">
                <label for="subtitleSelect">Subtitles</label>
                <select class="select-pill" id="subtitleSelect" aria-label="Subtitles">
                  <option value="-1">Subtitles: Off</option>
                </select>
              </div>
            </div>

            <div class="cli-ribbon">
              <div>
                <span class="eyebrow" style="margin-right:8px;">Now Playing</span>
                <code id="cliCmdText">${esc(buildPreviewCmd())}</code>
              </div>
              <div class="btn-row">
                <button class="btn btn-sm" id="copyCliBtn" type="button" style="display:none">Copy</button>
                <button class="btn btn-sm btn-cyan" id="launchMpvBtn" type="button" style="display:none">External</button>
              </div>
            </div>
          </div>

          <div class="detail-panel">
            ${d.coverUrl ? `<img src="${esc(d.coverUrl)}" alt="${esc(w.title)}">` : '<div></div>'}
            <div>
              <span class="eyebrow">${esc(d.format || 'TV')} • ${esc(d.status || '')} ${d.averageScore ? `• ★ ${(d.averageScore / 10).toFixed(1)}` : ''}</span>
              <h2 style="margin:6px 0 8px;font-family:var(--font-display)">${esc(w.title)}</h2>
              <p style="color:var(--text-muted);font-size:13px;line-height:1.6;margin:0 0 10px">${esc(d.description || '')}</p>
              <div class="tag-list">
                ${(d.genres || []).map((g) => `<span class="tag">${esc(g)}</span>`).join('')}
              </div>
              <div class="btn-row" id="relationsRow">
                ${renderRelationButtons(d.relations || [])}
                <button class="btn btn-sm btn-cyan" id="findMangaMatchBtn" type="button">📖 Read Manga / Manhwa Version</button>
              </div>
              <div id="watchTrackerMount"></div>
            </div>
          </div>
        </div>

        <aside class="sidebar-panel">
          <div class="section-header" style="margin-bottom:0">
            <h2 style="font-size:16px">Episodes (${w.episodes.length})</h2>
            <span class="eyebrow" id="epPlayingLabel">EP ${esc(w.currentEp)}</span>
          </div>
          ${totalRanges > 1 ? `
          <div class="chip-group">
            ${Array.from({ length: totalRanges }, (_, idx) => {
              const first = w.episodes[idx * 50];
              const last = w.episodes[Math.min(w.episodes.length - 1, (idx + 1) * 50 - 1)];
              return `<button class="chip ${idx === w.epRangeIdx ? 'active' : ''}" data-range="${idx}" type="button">${esc(first)}–${esc(last)}</button>`;
            }).join('')}
          </div>` : ''}
          <div class="episode-grid" id="epGrid">
            ${sliceEps.map((ep) => `<button class="ep-btn ${ep === w.currentEp ? 'active' : ''}" data-ep="${esc(ep)}" type="button">${esc(ep)}</button>`).join('')}
          </div>
        </aside>
      </div>
    `;

    // Bind events
    document.getElementById('prevEpBtn').addEventListener('click', () => stepEpisode(-1));
    document.getElementById('nextEpBtn').addEventListener('click', () => stepEpisode(1));
    document.getElementById('skipIntroBtn').addEventListener('click', () => {
      const v = document.getElementById('animeVideo');
      state.watch.resumeTime = 0;
      if (v) v.currentTime = Math.min(v.duration || v.currentTime + 85, v.currentTime + 85);
    });
    document.getElementById('restartEpBtn').addEventListener('click', () => {
      const v = document.getElementById('animeVideo');
      state.watch.resumeTime = 0;
      if (v) {
        v.currentTime = 0;
        v.play().catch(() => {});
      }
      flushActiveProgress(false, true);
      toast('Restarted episode from 0:00');
    });
    document.getElementById('restartSeriesBtn')?.addEventListener('click', () => {
      const firstEp = state.watch.episodes[0] || '1';
      state.watch.epRangeIdx = 0;
      loadAnimeEpisode(firstEp, { resumeTime: 0 });
    });
    document.getElementById('audioModeSelect').addEventListener('change', async (e) => {
      const v = document.getElementById('animeVideo');
      const curPos = v && v.currentTime > 2 ? v.currentTime : (state.watch.resumeTime || 0);
      state.watch.mode = e.target.value;
      await loadAnimeEpisode(state.watch.currentEp, { resumeTime: curPos });
    });
    document.getElementById('streamServerSelect').addEventListener('change', (e) => {
      const idx = Number(e.target.value);
      if (!Number.isNaN(idx)) playSelectedStreamIndex(idx);
    });
    document.getElementById('subtitleSelect').addEventListener('change', (e) => {
      applySubtitleSelection(e.target.value);
    });
    document.getElementById('theaterBtn').addEventListener('click', () => {
      state.watch.theater = !state.watch.theater;
      document.getElementById('watchLayout').classList.toggle('theater', state.watch.theater);
      document.getElementById('theaterBtn').textContent = state.watch.theater ? 'Default View' : 'Theater';
    });
    document.getElementById('copyCliBtn').addEventListener('click', async () => {
      const cmd = document.getElementById('cliCmdText').textContent;
      await navigator.clipboard?.writeText(cmd).catch(() => {});
      toast('Copied stream details');
    });
    document.getElementById('launchMpvBtn').addEventListener('click', launchExternalMpv);
    document.getElementById('downloadEpBtn').addEventListener('click', downloadCurrentEpisode);
    refreshDownloadButtonState();
    document.getElementById('bookmarkAnimeBtn').addEventListener('click', async (e) => {
      await toggleBookmarkItem({
        key,
        mediaType: 'anime',
        miruroId: w.miruroId,
        anilistId: w.anilistId,
        title: w.title,
        coverUrl: d.coverUrl || '',
        episodeCount: w.episodes.length,
        progressLabel: `EP ${w.currentEp}`,
      });
      e.target.textContent = isBookmarked(key) ? '★ Saved' : '☆ Save';
    });
    document.getElementById('findMangaMatchBtn').addEventListener('click', () => {
      runOmniSearch(w.title, 'all');
    });
    renderAndBindInlineTracker('watchTrackerMount', {
      key,
      mediaType: 'anime',
      anilistId: w.anilistId || 0,
      malId: Number(d.malId || 0),
      title: w.title,
      coverUrl: d.coverUrl || '',
      totalCount: w.episodes.length || Number(d.episodeCount || 0),
      currentProgress: Number(w.currentEp || 1) || 1,
    });
    root.querySelectorAll('[data-rel-type]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const relTitle = btn.dataset.relTitle;
        const relType = btn.dataset.relType;
        if (relType === 'ANIME') {
          openAnimeWatch({ kind: 'anime', anilistId: Number(btn.dataset.relId), title: relTitle });
        } else {
          runOmniSearch(relTitle, btn.dataset.relCountry === 'KR' ? 'manhwa' : 'manga');
        }
      });
    });
    root.querySelectorAll('[data-range]').forEach((btn) => {
      btn.addEventListener('click', () => {
        state.watch.epRangeIdx = Number(btn.dataset.range);
        renderWatchSkeleton();
        if (state.watch.streamData) applyStreamDataToUi(state.watch.streamData);
      });
    });
    root.querySelectorAll('[data-ep]').forEach((btn) => {
      btn.addEventListener('click', () => loadAnimeEpisode(btn.dataset.ep));
    });
  }

  function renderRelationButtons(relations) {
    return relations.slice(0, 3).map((r) => `
      <button class="btn btn-sm" type="button"
        data-rel-id="${r.id}"
        data-rel-type="${esc(r.type)}"
        data-rel-country="${esc(r.countryOfOrigin || '')}"
        data-rel-title="${esc(r.title)}">
        ${esc(r.relationType)}: ${esc(r.title)}
      </button>
    `).join('');
  }

  function buildPreviewCmd() {
    const w = state.watch;
    const q = w.quality && w.quality !== 'best' ? w.quality : 'Auto HD';
    return `${w.title} · Episode ${w.currentEp} · ${String(w.mode || 'sub').toUpperCase()} · ${q}`;
  }

  function setPlayerOverlay(message, showSpinner = false) {
    const ov = document.getElementById('playerOverlay');
    if (!ov) return;
    if (!message) {
      ov.style.display = 'none';
      return;
    }
    ov.style.display = 'flex';
    ov.innerHTML = `${showSpinner ? '<div class="spinner"></div>' : ''}<p>${esc(message)}</p>`;
  }

  async function loadAnimeEpisode(ep, opts = {}) {
    const w = state.watch;
    const mySeq = ++w.loadSeq;
    const myRouteSeq = state.routeSeq;
    w.currentEp = String(ep);
    w.resumeTime = Math.max(0, Number(opts.resumeTime || 0));
    w.lastSavedAt = 0;
    w.lastSavedTime = -1;
    w.duration = 0;
    w.triedServers = new Set();
    const epIdx = w.episodes.indexOf(w.currentEp);
    if (epIdx >= 0) {
      w.epRangeIdx = Math.floor(epIdx / 50);
    }
    document.querySelectorAll('#epGrid .ep-btn').forEach((b) => {
      b.classList.toggle('active', b.dataset.ep === w.currentEp);
    });
    const lbl = document.getElementById('epPlayingLabel');
    if (lbl) lbl.textContent = `EP ${w.currentEp}`;
    const cmdEl = document.getElementById('cliCmdText');
    if (cmdEl) cmdEl.textContent = buildPreviewCmd();

    setPlayerOverlay(`Loading Episode ${ep} (${w.mode.toUpperCase()})...`, true);
    destroyPlayer();

    try {
      let data = opts.preloadedData || null;
      if (!data) {
        const qs = new URLSearchParams({
          id: w.miruroId,
          ep: w.currentEp,
          mode: w.mode,
          quality: w.quality,
          title: w.title,
          nth: String(w.searchIndex),
        });
        data = await api(`/api/anime/stream?${qs.toString()}`);
      }
      if (mySeq !== w.loadSeq || myRouteSeq !== state.routeSeq || state.route !== 'watch') return;
      if (data.mode) w.mode = data.mode;
      w.streamData = data;
      applyStreamDataToUi(data);

      await recordProgress({
        key: `anime:${w.anilistId || w.miruroId}`,
        mediaType: 'anime',
        miruroId: w.miruroId,
        anilistId: String(w.anilistId || ''),
        title: w.title,
        searchIndex: w.searchIndex || 1,
        coverUrl: w.detail?.coverUrl || '',
        episodeCount: w.episodes.length,
        episode: w.currentEp,
        mode: w.mode,
        quality: w.quality,
        streamServer: w.preferredServer || shortServerName(data.streams?.[w.selectedStreamIdx]?.server || ''),
        playbackTime: Math.floor(w.resumeTime || 0),
        duration: Number(w.duration || 0),
        progressValue: w.currentEp,
        progressLabel: `EP ${w.currentEp}${w.resumeTime > 2 ? ` · ${formatClock(w.resumeTime)}` : ''}`,
      });
      if (mySeq === w.loadSeq && myRouteSeq === state.routeSeq && state.route === 'watch') {
        renderAndBindInlineTracker('watchTrackerMount', {
          key: `anime:${w.anilistId || w.miruroId}`,
          mediaType: 'anime',
          anilistId: w.anilistId || 0,
          malId: Number(w.detail?.malId || 0),
          title: w.title,
          coverUrl: w.detail?.coverUrl || '',
          totalCount: w.episodes.length || Number(w.detail?.episodeCount || 0),
          currentProgress: Number(w.currentEp || 1) || 1,
        });
      }

      // Quietly prefetch next episode streams so Next Ep starts immediately
      const nextEp = epIdx >= 0 ? w.episodes[epIdx + 1] : null;
      const curEpSnapshot = w.currentEp;
      const curMiruroSnapshot = w.miruroId;
      if (nextEp) {
        setTimeout(() => {
          if (state.route !== 'watch' || state.watch.miruroId !== curMiruroSnapshot || state.watch.currentEp !== curEpSnapshot) return;
          const pqs = new URLSearchParams({
            id: state.watch.miruroId,
            ep: nextEp,
            mode: state.watch.mode,
            quality: state.watch.quality,
            title: state.watch.title,
            nth: String(state.watch.searchIndex),
          });
          fetch(`/api/anime/stream?${pqs.toString()}`).catch(() => {});
        }, 1200);
      }
    } catch (err) {
      setPlayerOverlay(`Could not load Episode ${ep}: ${err.message}`);
    }
  }

  function shortServerName(name) {
    return String(name || 'server').replace(/^[0-9a-f]{12,}-/i, '');
  }

  function shortSubLabel(label) {
    return String(label || '').replace(/\s*\(-\s*[^)]+\)/g, '').trim();
  }

  function syncAudioModeSelect(data) {
    const audioSelect = document.getElementById('audioModeSelect');
    const epHasDub = typeof data.hasDub === 'boolean'
      ? data.hasDub
      : (data.availableModes || []).includes('dub');
    if (!epHasDub && state.watch.mode === 'dub') {
      state.watch.mode = 'sub';
    }
    if (data.dubFallback) {
      toast(`No dub track available for Episode ${state.watch.currentEp}; switched to Subtitled`);
    }
    if (audioSelect) {
      audioSelect.innerHTML = `<option value="sub" ${state.watch.mode === 'sub' ? 'selected' : ''}>Subtitled</option>`
        + (epHasDub ? `<option value="dub" ${state.watch.mode === 'dub' ? 'selected' : ''}>Dubbed</option>` : '');
      audioSelect.value = state.watch.mode;
    }
  }

  function applyStreamDataToUi(data) {
    syncAudioModeSelect(data);
    const streams = data.streams || [];
    const serverSelect = document.getElementById('streamServerSelect');
    const subSelect = document.getElementById('subtitleSelect');
    const cmdEl = document.getElementById('cliCmdText');
    if (cmdEl) cmdEl.textContent = buildPreviewCmd();

    if (serverSelect) {
      serverSelect.innerHTML = streams.map((s, idx) =>
        `<option value="${idx}">${esc(s.quality)} · ${esc(shortServerName(s.server))} (${esc(s.format.toUpperCase())})</option>`
      ).join('');
      let selIdx = -1;
      if (state.watch.preferredServer) {
        selIdx = streams.findIndex((s) => shortServerName(s.server) === state.watch.preferredServer);
      }
      if (selIdx < 0) {
        selIdx = Math.max(0, streams.findIndex((s) => s.proxyUrl === data.selected?.proxyUrl));
      }
      serverSelect.value = String(selIdx);
      state.watch.selectedStreamIdx = selIdx;
      state.watch.preferredServer = shortServerName(streams[selIdx]?.server || '');
    }

    const subs = data.subtitles || [];
    if (subSelect) {
      subSelect.innerHTML = `<option value="-1">Subtitles: Off</option>` +
        subs.map((s, idx) => `<option value="${idx}">${esc(shortSubLabel(s.label || s.language))}</option>`).join('');
      if (state.watch.mode === 'dub') {
        subSelect.value = '-1';
      } else {
        const defIdx = subs.findIndex((s) => s.isDefault);
        subSelect.value = defIdx >= 0 ? String(defIdx) : (subs.length ? '0' : '-1');
      }
    }

    playSelectedStreamIndex(state.watch.selectedStreamIdx);
    refreshDownloadButtonState();
  }

  function playSelectedStreamIndex(idx) {
    const data = state.watch.streamData;
    if (!data || !data.streams || !data.streams[idx]) return;
    state.watch.selectedStreamIdx = idx;
    const stream = data.streams[idx];
    state.watch.preferredServer = shortServerName(stream.server);
    const video = document.getElementById('animeVideo');
    if (!video) return;

    if (video.currentTime > 2 && state.watch.resumeTime <= 0) {
      state.watch.resumeTime = video.currentTime;
    }

    destroyPlayer();
    setPlayerOverlay('');

    let seekSettled = Number(state.watch.resumeTime || 0) <= 2;
    const applyResumeSeek = () => {
      const target = Number(state.watch.resumeTime || 0);
      const dur = Number(video.duration || 0);
      if (Number.isFinite(dur) && dur > 0) state.watch.duration = dur;
      if (target > 2 && (!dur || target < dur - 5)) {
        if (Math.abs((video.currentTime || 0) - target) > 4) {
          try { video.currentTime = target; } catch (_) {}
        } else {
          seekSettled = true;
          state.watch.resumeTime = 0;
        }
      } else {
        seekSettled = true;
        state.watch.resumeTime = 0;
      }
    };

    video.onloadedmetadata = applyResumeSeek;
    video.oncanplay = applyResumeSeek;
    video.onplaying = () => {
      const target = Number(state.watch.resumeTime || 0);
      if (target > 2 && Math.abs((video.currentTime || 0) - target) > 6) {
        try { video.currentTime = target; } catch (_) {}
        return;
      }
      seekSettled = true;
      state.watch.resumeTime = 0;
    };
    video.ontimeupdate = () => {
      const now = Date.now();
      const t = Number(video.currentTime || 0);
      const dur = Number(video.duration || 0);
      if (Number.isFinite(dur) && dur > 0) state.watch.duration = dur;
      const pending = Number(state.watch.resumeTime || 0);
      if (pending > 2) {
        if (Math.abs(t - pending) <= 6) {
          seekSettled = true;
          state.watch.resumeTime = 0;
        } else {
          return;
        }
      }
      if (seekSettled && t > 2 && now - state.watch.lastSavedAt >= 5000 && Math.abs(t - state.watch.lastSavedTime) >= 4) {
        state.watch.lastSavedAt = now;
        state.watch.lastSavedTime = t;
        flushActiveProgress(false);
      }
    };
    video.onpause = () => {
      if (Number(state.watch.resumeTime || 0) <= 2 && seekSettled && video.currentTime > 1 && !video.ended) {
        state.watch.lastSavedAt = Date.now();
        state.watch.lastSavedTime = video.currentTime;
        flushActiveProgress(false);
      }
    };
    video.onseeked = () => {
      const pending = Number(state.watch.resumeTime || 0);
      if (pending > 2) {
        if (Math.abs((video.currentTime || 0) - pending) <= 6) {
          seekSettled = true;
          state.watch.resumeTime = 0;
        } else {
          return;
        }
      }
      if (video.currentTime >= 0) {
        state.watch.lastSavedAt = Date.now();
        state.watch.lastSavedTime = video.currentTime;
        flushActiveProgress(false);
      }
    };

    // Clear old <track> nodes and attach current subtitles (clamped to bottom)
    const normalizeTrackCues = (trackObj) => {
      if (!trackObj || !trackObj.cues) return;
      for (let c = 0; c < trackObj.cues.length; c++) {
        const cue = trackObj.cues[c];
        try {
          cue.snapToLines = true;
          cue.line = -2;
          cue.align = 'center';
        } catch (_) {}
      }
    };

    video.querySelectorAll('track').forEach((t) => t.remove());
    const subs = data.subtitles || [];
    const isDubMode = state.watch.mode === 'dub';
    subs.forEach((s, i) => {
      const tr = document.createElement('track');
      tr.kind = 'subtitles';
      tr.label = s.label || s.language;
      tr.srclang = (s.language || 'en').slice(0, 2);
      tr.src = s.proxyUrl;
      if (!isDubMode && (s.isDefault || i === 0)) tr.default = true;
      tr.addEventListener('load', () => normalizeTrackCues(tr.track));
      if (tr.track) {
        tr.track.addEventListener('cuechange', () => normalizeTrackCues(tr.track));
      }
      video.appendChild(tr);
    });

    const subSel = document.getElementById('subtitleSelect');
    if (subSel) applySubtitleSelection(subSel.value);

    const selectPreferredHlsAudio = (hls) => {
      if (!hls || !hls.audioTracks || hls.audioTracks.length < 2) return;
      const wantDub = state.watch.mode === 'dub';
      const idxFound = hls.audioTracks.findIndex((t) => {
        const meta = `${t.lang || ''} ${t.name || ''}`;
        return wantDub ? /\b(eng|en|english)\b/i.test(meta) : /\b(jpn|ja|japanese)\b/i.test(meta);
      });
      if (idxFound >= 0 && hls.audioTrack !== idxFound) {
        hls.audioTrack = idxFound;
      }
    };

    if (stream.format === 'hls') {
      if (window.Hls && window.Hls.isSupported()) {
        const hls = new window.Hls({
          enableWorker: true,
          lowLatencyMode: false,
          manifestLoadingTimeOut: 4000,
          manifestLoadingMaxRetry: 0,
          levelLoadingTimeOut: 4000,
          levelLoadingMaxRetry: 0,
          fragLoadingTimeOut: 4500,
          fragLoadingMaxRetry: 0,
        });
        state.hls = hls;
        hls.loadSource(stream.proxyUrl);
        hls.attachMedia(video);
        hls.on(window.Hls.Events.MANIFEST_PARSED, () => {
          selectPreferredHlsAudio(hls);
          video.play().catch(() => {});
        });
        hls.on(window.Hls.Events.AUDIO_TRACKS_UPDATED, () => {
          selectPreferredHlsAudio(hls);
        });
        const serverFailKey = (s) => `${s?.provider || ''}|${shortServerName(s?.server)}`;
        hls.on(window.Hls.Events.ERROR, (_, errData) => {
          if (errData.fatal) {
            state.watch.triedServers = state.watch.triedServers || new Set();
            state.watch.triedServers.add(serverFailKey(stream));
            let nextIdx = data.streams.findIndex((s, i) => i > idx && !state.watch.triedServers.has(serverFailKey(s)));
            if (nextIdx < 0) {
              nextIdx = data.streams.findIndex((s) => !state.watch.triedServers.has(serverFailKey(s)));
            }
            if (nextIdx >= 0) {
              toast(`Mirror ${shortServerName(stream.server)} unavailable, switching server...`);
              const sel = document.getElementById('streamServerSelect');
              if (sel) sel.value = String(nextIdx);
              playSelectedStreamIndex(nextIdx);
            } else {
              setPlayerOverlay('Stream error on all mirrors. Try another quality or external MPV.');
            }
          }
        });
      } else if (video.canPlayType('application/vnd.apple.mpegurl')) {
        video.src = stream.proxyUrl;
        video.play().catch(() => {});
      } else {
        setPlayerOverlay('HLS playback is unsupported in this browser.');
      }
    } else {
      video.src = stream.proxyUrl;
      video.play().catch(() => {});
    }

    video.onended = () => {
      flushActiveProgress(false);
      if (state.watch.autoNext) stepEpisode(1);
    };
  }

  function applySubtitleSelection(val) {
    const video = document.getElementById('animeVideo');
    if (!video || !video.textTracks) return;
    const chosen = Number(val);
    for (let i = 0; i < video.textTracks.length; i++) {
      video.textTracks[i].mode = i === chosen ? 'showing' : 'disabled';
    }
  }

  function stepEpisode(delta) {
    const w = state.watch;
    const idx = w.episodes.indexOf(w.currentEp);
    if (idx < 0) return;
    const next = w.episodes[idx + delta];
    if (next) loadAnimeEpisode(next);
    else toast(delta > 0 ? 'Reached final available episode' : 'Already at first episode');
  }

  async function launchExternalMpv() {
    const data = state.watch.streamData;
    const stream = data?.streams?.[state.watch.selectedStreamIdx];
    if (!stream) {
      toast('Load an episode stream first');
      return;
    }
    const sub = (data.subtitles || []).find((s) => s.isDefault) || (data.subtitles || [])[0];
    try {
      await api('/api/anime/launch-external', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          player: 'mpv',
          directUrl: stream.directUrl,
          referer: stream.referer || '',
          origin: stream.origin || '',
          subUrl: sub?.directUrl || '',
          title: `${state.watch.title} Episode ${state.watch.currentEp}`,
        }),
      });
      toast('Launched stream in external MPV');
    } catch (e) {
      toast(e.message);
    }
  }

  // ---------- Manga & Manhwa Detail + Reader ----------
  function formatRelativeTime(ts) {
    const n = Number(ts);
    if (!n || Number.isNaN(n)) return '';
    const diffSec = Math.max(0, Math.floor((Date.now() - n) / 1000));
    if (diffSec < 60) return 'just now';
    const mins = Math.floor(diffSec / 60);
    if (mins < 60) return `${mins}m ago`;
    const hrs = Math.floor(mins / 60);
    if (hrs < 24) return `${hrs}h ago`;
    const days = Math.floor(hrs / 24);
    if (days < 7) return `${days}d ago`;
    const wks = Math.floor(days / 7);
    if (wks < 5) return `${wks}w ago`;
    return `${Math.floor(days / 30)}mo ago`;
  }

  function getUniqueGroups(chapters) {
    const map = new Map();
    for (const c of chapters) {
      const gid = c.scanId || c.group || 'default';
      const gname = c.group || 'Scanlation';
      if (!map.has(gid)) map.set(gid, { id: gid, name: gname, count: 0 });
      map.get(gid).count++;
    }
    return [...map.values()];
  }

  function findSavedChapterIndex(meta, chapters) {
    if (!meta || !chapters || !chapters.length) return -1;
    const chId = String(meta.chapterId || '').trim();
    const chNum = String(meta.chapter || meta.progressValue || '').trim();
    const scanId = String(meta.scanId || '').trim();
    const group = String(meta.group || '').trim().toLowerCase();

    if (chId) {
      const byId = chapters.findIndex((c) => c.id === chId && c.readable !== false);
      if (byId >= 0) return byId;
    }
    const matchesNum = (c) => {
      const cur = String(c.chapter || '').trim();
      if (!chNum) return false;
      if (cur === chNum) return true;
      const a = Number.parseFloat(cur);
      const b = Number.parseFloat(chNum);
      return !Number.isNaN(a) && !Number.isNaN(b) && Math.abs(a - b) < 1e-4;
    };
    if (chNum && (scanId || group)) {
      const byGroup = chapters.findIndex((c) =>
        c.readable !== false && matchesNum(c) && (
          (scanId && c.scanId === scanId)
          || (group && String(c.group || '').trim().toLowerCase() === group)
        )
      );
      if (byGroup >= 0) return byGroup;
    }
    if (chNum) {
      const byNum = chapters.findIndex((c) => c.readable !== false && matchesNum(c));
      if (byNum >= 0) return byNum;
    }
    return -1;
  }

  async function resumeMangaProgress(meta) {
    if (state.route === 'watch' || state.route === 'reader') {
      flushActiveProgress(true);
    }
    const comicId = meta.mangadexId;
    if (!comicId) return;
    state.route = 'manga-detail';
    setNavActive(meta.kind === 'manga' ? 'manga' : 'manhwa');
    topbar.classList.remove('reader-hidden');
    destroyPlayer();
    state.detailChapterLimit = 120;
    root.innerHTML = `<div class="loading-screen"><div class="spinner"></div><p>Resuming "${esc(meta.title)}"...</p></div>`;

    const [detail, chResInit] = await Promise.all([
      api(`/api/manga/detail?id=${encodeURIComponent(comicId)}`),
      api(`/api/manga/chapters?id=${encodeURIComponent(comicId)}&lang=en&order=asc`),
    ]);

    let chRes = chResInit;
    let chapters = chRes.chapters || [];
    let targetIdx = findSavedChapterIndex(meta, chapters);

    if (targetIdx < 0 && (detail.source === 'mangadex' || inferComicSource(comicId) === 'mangadex')) {
      const allRes = await api(`/api/manga/chapters?id=${encodeURIComponent(comicId)}&lang=all&order=asc`).catch(() => null);
      if (allRes && (allRes.chapters || []).length) {
        chRes = allRes;
        chapters = allRes.chapters || [];
        targetIdx = findSavedChapterIndex(meta, chapters);
      }
    }

    state.mangaDetail = detail;
    state.mangaChapters = chapters;
    state.mangaScanlators = chRes.scanlators || getUniqueGroups(chapters);

    if (targetIdx >= 0 && chapters[targetIdx]?.readable) {
      const matched = chapters[targetIdx];
      state.reader.lockGroup = meta.lockGroup !== false;
      state.reader.lockedGroupId = meta.scanId || matched.scanId || matched.group || meta.group || '';
      state.reader.lockedGroupName = meta.group || matched.group || '';
      state.detailGroupFilter = state.reader.lockedGroupId || '';

      await openChapterReader(targetIdx, meta.readerMode || undefined, false, {
        resumePosition: {
          pageIndex: Number(meta.pageIndex || 0),
          scrollY: Number(meta.scrollY || 0),
          scrollRatio: Number(meta.scrollRatio || 0),
          readerMode: meta.readerMode || '',
        },
      });
    } else {
      state.detailGroupFilter = meta.scanId || meta.group || '';
      state.reader.lockedGroupId = '';
      state.reader.lockedGroupName = '';
      renderMangaDetailView(chRes);
      if (meta.chapter) {
        toast(`Saved Ch.${meta.chapter} unavailable; showing all chapters`);
      }
    }
  }

  async function openMangaDetail(id, fallbackMeta = {}) {
    if (state.route === 'watch' || state.route === 'reader') {
      flushActiveProgress(true);
    }
    state.route = 'manga-detail';
    setNavActive(fallbackMeta.kind === 'manga' ? 'manga' : 'manhwa');
    topbar.classList.remove('reader-hidden');
    destroyPlayer();
    state.detailChapterLimit = 120;
    root.innerHTML = `<div class="loading-screen"><div class="spinner"></div><p>Loading chapters &amp; scanlation groups...</p></div>`;

    const myRouteSeq = ++state.routeSeq;
    const [detail, chRes] = await Promise.all([
      api(`/api/manga/detail?id=${encodeURIComponent(id)}`),
      api(`/api/manga/chapters?id=${encodeURIComponent(id)}&lang=en&order=asc`),
    ]);
    if (myRouteSeq !== state.routeSeq) return;

    state.mangaDetail = detail;
    state.mangaChapters = chRes.chapters || [];
    state.mangaScanlators = chRes.scanlators || getUniqueGroups(state.mangaChapters);
    state.detailGroupFilter = '';
    state.reader.lockedGroupId = '';
    state.reader.lockedGroupName = '';
    renderMangaDetailView(chRes);
  }

  function renderMangaDetailView(chRes) {
    state.route = 'manga-detail';
    destroyPlayer();
    topbar.classList.remove('reader-hidden');
    const d = state.mangaDetail;
    const allChapters = state.mangaChapters;
    const groups = getUniqueGroups(allChapters);
    const chapters = state.detailGroupFilter
      ? allChapters.filter((c) => (c.scanId || c.group) === state.detailGroupFilter)
      : allChapters;
    const hosted = chapters.filter((c) => c.readable);
    const key = `${d.mediaType}:${d.mangadexId}`;
    const saved = isBookmarked(key);
    const defaultMode = d.mediaType === 'manhwa' || d.mediaType === 'manhua' ? 'strip' : 'single';
    const contEntry = (state.library.continueItems || []).find((c) => c.key === key);
    const resumeIdx = contEntry ? findSavedChapterIndex(contEntry, allChapters) : -1;
    const resumeCh = resumeIdx >= 0 ? allChapters[resumeIdx] : null;
    const visibleChapters = chapters.slice(0, state.detailChapterLimit);
    const remainingChapters = Math.max(0, chapters.length - visibleChapters.length);

    const adapt = d.animeAdaptation;
    const adaptBtnHtml = adapt
      ? (adapt.status === 'NOT_YET_RELEASED'
          ? `<span class="tag" style="padding:9px 14px;border-color:rgba(251,191,36,0.35);color:var(--amber)">Anime Announced (${esc(adapt.format || 'TV')} · Not Yet Released)</span>`
          : `<button class="btn btn-cyan" id="checkAnimeAdaptBtn" type="button">▶ Watch Anime (${esc(adapt.format || 'TV')})</button>`)
      : `<span class="tag" style="padding:9px 14px">No Anime Adaptation</span>`;

    root.innerHTML = `
      <section class="manga-header">
        ${d.coverUrl ? `<img src="${esc(d.coverUrl)}" alt="${esc(d.title)}">` : '<div></div>'}
        <div>
          <span class="eyebrow" style="color:${d.mediaType === 'manhwa' ? 'var(--emerald)' : 'var(--cyan)'}">
            ${esc((d.mediaType || 'manhwa').toUpperCase())} • ${esc(d.status || '')} ${d.seasonYear ? `• ${d.seasonYear}` : ''}
          </span>
          <h1 style="font-family:var(--font-display);margin:8px 0 8px">${esc(d.title)}</h1>
          ${d.authors?.length ? `<p style="color:var(--text-muted);font-size:13px;margin:0 0 10px">By ${esc(d.authors.join(', '))}</p>` : ''}
          <p style="color:var(--text-muted);font-size:14px;line-height:1.6;margin:0 0 12px">${esc(d.description || 'No synopsis available.')}</p>
          <div class="tag-list">
            ${(d.genres || []).slice(0, 12).map((g) => `<span class="tag">${esc(g)}</span>`).join('')}
          </div>
          <div class="btn-row" style="margin-top:14px">
            ${resumeCh
              ? `<button class="btn btn-primary" id="resumeDetailBtn" type="button">▶ Resume Ch.${esc(resumeCh.chapter || contEntry.chapter || '?')}</button>`
              : ''}
            ${hosted.length
              ? `<button class="btn ${resumeCh ? '' : 'btn-primary'}" id="startReadingBtn" type="button">${resumeCh ? `↺ Start Ch.${esc(hosted[0].chapter || '1')}` : `📖 Read ${hosted[0].chapter ? `Chapter ${esc(hosted[0].chapter)}` : 'First Chapter'}`}</button>`
              : ''}
            ${adaptBtnHtml}
            <button class="btn" id="bookmarkMangaBtn" type="button">${saved ? '★ Saved' : '☆ Save'}</button>
          </div>
          <div id="mangaTrackerMount"></div>
        </div>
      </section>

      <div class="section-header" style="flex-wrap:wrap">
        <h2>Chapters (${chapters.length}) <span class="eyebrow">${hosted.length} readable · ${esc(({ atsu: 'Server 1', weebcentral: 'Server 2', mangapill: 'Server 3', mangadex: 'Server 4' })[d.source] || 'Server 1')}</span></h2>
        <div class="btn-row">
          ${groups.length > 1 ? `
            <select class="select-pill" id="detailGroupSelect" style="width:auto;max-width:210px" aria-label="Filter Scanlation Group">
              <option value="">All groups (${allChapters.length})</option>
              ${groups.map((g) => `<option value="${esc(g.id)}" ${state.detailGroupFilter === g.id ? 'selected' : ''}>${esc(g.name)} (${g.count})</option>`).join('')}
            </select>` : ''}
          <button class="btn btn-sm" id="reverseChBtn" type="button">⇅ Reverse Order</button>
          ${d.source === 'mangadex' || !d.source ? `<button class="btn btn-sm" id="loadAllLangChBtn" type="button">Include All Languages</button>` : ''}
        </div>
      </div>

      ${chapters.length === 0 ? `<div class="empty-state">No chapters found for this title on ${esc(d.source || 'this source')}.</div>` : `
      <div class="chapter-list">
        ${visibleChapters.map((ch) => {
          const origIdx = allChapters.indexOf(ch);
          const relTime = formatRelativeTime(ch.createdAt);
          return `
          <div class="chapter-row" data-ch-idx="${origIdx}">
            <div>
              <strong>${ch.chapter ? `Ch.${esc(ch.chapter)}` : 'Oneshot'}${ch.title ? ` — ${esc(ch.title)}` : ''}</strong>
              <div style="font-size:12px;color:var(--text-muted);margin-top:2px">
                ${esc(ch.group)}${relTime ? ` · ${esc(relTime)}` : ''} · ${ch.readable ? `${ch.pages} pages` : 'External Link'}
              </div>
            </div>
            ${ch.readable
              ? `<span class="btn btn-sm btn-primary">Read →</span>`
              : `<a class="btn btn-sm btn-cyan" href="${esc(ch.externalUrl)}" target="_blank" rel="noopener noreferrer" onclick="event.stopPropagation()">Official Site ↗</a>`}
          </div>`;
        }).join('')}
      </div>
      ${remainingChapters > 0 ? `
      <div class="btn-row" style="justify-content:center;margin-top:14px">
        <button class="btn btn-sm" id="loadMoreChBtn" type="button">Show More (+${Math.min(200, remainingChapters)})</button>
        <button class="btn btn-sm" id="showAllChBtn" type="button">Show All (${chapters.length})</button>
      </div>` : ''}`}
    `;

    document.getElementById('resumeDetailBtn')?.addEventListener('click', () => {
      if (contEntry) safeRun(() => resumeMangaProgress(contEntry));
    });
    renderAndBindInlineTracker('mangaTrackerMount', {
      key,
      mediaType: d.mediaType || 'manhwa',
      anilistId: Number(d.anilistId || 0),
      malId: Number(d.malId || 0),
      mangadexId: d.mangadexId,
      title: d.title,
      coverUrl: d.coverUrl || '',
      totalCount: Number(d.lastChapter || chapters.length || 0),
      currentProgress: Math.max(1, Number(contEntry?.chapter || 0) || 1),
    });
    document.getElementById('loadMoreChBtn')?.addEventListener('click', () => {
      state.detailChapterLimit += 200;
      renderMangaDetailView(chRes);
    });
    document.getElementById('showAllChBtn')?.addEventListener('click', () => {
      state.detailChapterLimit = chapters.length;
      renderMangaDetailView(chRes);
    });

    document.getElementById('detailGroupSelect')?.addEventListener('change', (e) => {
      state.detailGroupFilter = e.target.value;
      renderMangaDetailView(chRes);
    });
    document.getElementById('startReadingBtn')?.addEventListener('click', () => {
      const target = chapters.find((c) => c.readable);
      if (target) {
        const idx = allChapters.indexOf(target);
        openChapterReader(idx, defaultMode, true);
      }
    });
    document.getElementById('checkAnimeAdaptBtn')?.addEventListener('click', () => {
      if (adapt) {
        safeRun(() => openAnimeWatch({ kind: 'anime', anilistId: Number(adapt.id), title: adapt.title, coverUrl: adapt.coverUrl || d.coverUrl }));
      }
    });
    document.getElementById('bookmarkMangaBtn')?.addEventListener('click', async (e) => {
      await toggleBookmarkItem({
        key,
        mediaType: d.mediaType,
        mangadexId: d.mangadexId,
        anilistId: d.anilistId || '',
        title: d.title,
        coverUrl: d.coverUrl || '',
        lastChapter: d.lastChapter || '',
      });
      e.target.textContent = isBookmarked(key) ? '★ Saved' : '☆ Save';
    });
    document.getElementById('reverseChBtn')?.addEventListener('click', () => {
      state.mangaChapters = [...state.mangaChapters].reverse();
      renderMangaDetailView(chRes);
    });
    document.getElementById('loadAllLangChBtn')?.addEventListener('click', async () => {
      const allRes = await api(`/api/manga/chapters?id=${encodeURIComponent(d.mangadexId)}&lang=all&order=asc`);
      state.mangaChapters = allRes.chapters || [];
      renderMangaDetailView(allRes);
    });
    root.querySelectorAll('.chapter-row').forEach((row) => {
      row.addEventListener('click', () => {
        const idx = Number(row.dataset.chIdx);
        const ch = state.mangaChapters[idx];
        if (ch?.readable) openChapterReader(idx, defaultMode, true);
        else if (ch?.externalUrl) window.open(ch.externalUrl, '_blank', 'noopener,noreferrer');
      });
    });
  }

  function saveReaderPrefs() {
    try { localStorage.setItem('psi_reader_prefs', JSON.stringify(state.reader.prefs)); } catch (_) {}
  }

  function resolveReaderMode(preferredMode) {
    const dir = state.reader.prefs.direction;
    if (dir === 'ltr') { state.reader.rtl = false; return 'single'; }
    if (dir === 'rtl') { state.reader.rtl = true; return 'single'; }
    if (dir === 'strip') return 'strip';
    const d = state.mangaDetail || {};
    const prefCfg = state.system?.config?.readerMode || 'auto';
    if (prefCfg !== 'auto') return prefCfg;
    return preferredMode || (d.mediaType === 'manhwa' || d.mediaType === 'manhua' ? 'strip' : 'single');
  }

  async function openChapterReader(chapterIndex, preferredMode, lockToClickedGroup = false, opts = {}) {
    const d = state.mangaDetail;
    const ch = state.mangaChapters[chapterIndex];
    if (!ch || !ch.readable) return;

    const myRouteSeq = ++state.routeSeq;
    const myReaderSeq = ++state.reader.loadSeq;
    stopAutoScroll();
    state.route = 'reader';
    document.body.classList.add('reader-immersive');

    if (lockToClickedGroup || (state.reader.lockGroup && !state.reader.lockedGroupId)) {
      state.reader.lockedGroupId = ch.scanId || ch.group || '';
      state.reader.lockedGroupName = ch.group || '';
    }

    const resPos = opts.resumePosition || null;
    const mode = resPos?.readerMode && ['strip', 'single', 'double'].includes(resPos.readerMode)
      ? resPos.readerMode
      : resolveReaderMode(preferredMode);
    if (mode !== 'strip' && state.reader.prefs.direction === 'ltr') state.reader.rtl = false;
    else if (mode !== 'strip' && state.reader.prefs.direction === 'rtl') state.reader.rtl = true;

    state.reader.chapterId = ch.id;
    state.reader.chapterIndex = chapterIndex;
    state.reader.mode = mode;
    state.reader.pageIndex = 0;
    state.reader.pages = [];
    state.reader.hudVisible = true;
    state.reader.lastSavedAt = 0;
    state.reader.lastSavedPage = -1;
    state.reader.lastSavedScrollY = -1;
    state.reader.resumePageIndex = null;
    state.reader.resumeScrollY = null;
    state.reader.resumeScrollRatio = null;
    state.reader.restorePending = false;

    let pagesList = null;
    if (state.reader.prefetchChapterId === ch.id && Array.isArray(state.reader.prefetchedPages)) {
      pagesList = state.reader.prefetchedPages;
      state.reader.prefetchChapterId = '';
      state.reader.prefetchedPages = null;
    } else {
      root.innerHTML = `<div class="loading-screen"><div class="spinner"></div><p>Loading Ch.${esc(ch.chapter || '')} (${esc(ch.group || 'Scanlation')})...</p></div>`;
      const data = await api(`/api/manga/pages?chapterId=${encodeURIComponent(ch.id)}&saver=${state.reader.dataSaver}`);
      if (myReaderSeq !== state.reader.loadSeq || myRouteSeq !== state.routeSeq || state.route !== 'reader') return;
      pagesList = data.pages || [];
    }
    state.reader.pages = pagesList;

    if (resPos) {
      if (mode === 'strip') {
        const sr = Number(resPos.scrollRatio || 0);
        const sy = Number(resPos.scrollY || 0);
        if (sr > 0.015 || sy > 24) {
          state.reader.resumeScrollRatio = sr > 0.015 ? sr : null;
          state.reader.resumeScrollY = sy > 24 ? sy : null;
          state.reader.restorePending = true;
        }
      } else {
        const pg = Math.max(0, Math.min(Math.max(0, pagesList.length - 1), Number(resPos.pageIndex || 0)));
        state.reader.pageIndex = pg;
      }
    }

    const initRatio = state.reader.resumeScrollRatio ? Number(state.reader.resumeScrollRatio) : 0;
    const initY = state.reader.resumeScrollY ? Number(state.reader.resumeScrollY) : 0;
    const initPage = state.reader.pageIndex || 0;
    const chNum = ch.chapter || String(chapterIndex + 1);
    const posBadge = mode === 'strip'
      ? (initRatio > 0.03 ? `${Math.round(initRatio * 100)}%` : '')
      : (pagesList.length > 0 && initPage > 0 ? `p.${initPage + 1}` : '');

    recordProgress({
      key: `${d.mediaType || 'manhwa'}:${d.mangadexId}`,
      mediaType: d.mediaType || 'manhwa',
      mangadexId: d.mangadexId,
      anilistId: d.anilistId || '',
      title: d.title,
      coverUrl: d.coverUrl || '',
      source: d.source || inferComicSource(d.mangadexId, ch.id),
      chapterId: ch.id,
      chapter: chNum,
      chapterTitle: ch.title || '',
      scanId: ch.scanId || '',
      group: ch.group || '',
      lockGroup: Boolean(state.reader.lockGroup),
      readerMode: mode,
      pageIndex: initPage,
      pageCount: pagesList.length,
      scrollY: initY,
      scrollRatio: Number(initRatio.toFixed(4)),
      progressValue: chNum,
      progressLabel: `Ch.${chNum}${ch.group ? ` · ${ch.group}` : ''}${posBadge ? ` · ${posBadge}` : ''}`,
    });

    renderReaderView();

    // Background prefetch next chapter page list for instant Next Chapter navigation
    const nextIdx = getAdjacentChapterIndex(1);
    const nextCh = nextIdx >= 0 ? state.mangaChapters[nextIdx] : null;
    if (nextCh?.readable && nextCh.id !== ch.id) {
      setTimeout(async () => {
        if (state.route !== 'reader' || state.reader.chapterId !== ch.id) return;
        try {
          const pref = await api(`/api/manga/pages?chapterId=${encodeURIComponent(nextCh.id)}&saver=${state.reader.dataSaver}`);
          if (state.route === 'reader' && state.reader.chapterId === ch.id && Array.isArray(pref.pages)) {
            state.reader.prefetchChapterId = nextCh.id;
            state.reader.prefetchedPages = pref.pages;
          }
        } catch (_) {}
      }, 650);
    }
  }

  function applyReaderVisualFilters() {
    const canvas = document.getElementById('readerCanvas');
    if (!canvas) return;
    const p = state.reader.prefs;
    canvas.style.setProperty('--reader-gray', p.greyscale ? '1' : '0');
    canvas.style.setProperty('--reader-dim', String(Math.max(0.25, 1 - (Number(p.dimPercent || 0) / 100))));
  }

  function updateReaderProgressBar() {
    const bar = document.getElementById('readerProgressBar');
    if (!bar) return;
    const r = state.reader;
    let pct = 0;
    if (r.mode === 'strip') {
      const maxScroll = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
      pct = Math.min(100, Math.max(0, (window.scrollY / maxScroll) * 100));
    } else {
      pct = r.pages.length ? ((r.pageIndex + 1) / r.pages.length) * 100 : 0;
    }
    bar.style.setProperty('--prog', `${pct.toFixed(1)}%`);
  }

  function parseChapterNum(chStr, fallback) {
    const parsed = Number.parseFloat(chStr);
    return Number.isNaN(parsed) ? fallback : parsed;
  }

  function getAdjacentChapterIndex(dir) {
    const r = state.reader;
    const list = state.mangaChapters;
    const cur = list[r.chapterIndex];
    if (!cur) return -1;

    // Normalize list sorted ascending by chapter number to navigate cleanly across group locks
    const ordered = list
      .map((c, idx) => ({ c, idx, num: parseChapterNum(c.chapter, idx) }))
      .filter((x) => x.c.readable)
      .sort((a, b) => a.num - b.num);

    const lockedId = r.lockGroup ? (r.lockedGroupId || cur.scanId || cur.group) : '';
    const pool = lockedId
      ? ordered.filter((x) => (x.c.scanId || x.c.group) === lockedId)
      : ordered;

    const curPos = pool.findIndex((x) => x.idx === r.chapterIndex);
    if (curPos >= 0) {
      const nextItem = pool[curPos + dir];
      return nextItem ? nextItem.idx : -1;
    }
    const curNum = Number.parseFloat(cur.chapter) || 0;
    if (dir > 0) {
      const found = pool.find((x) => x.num > curNum);
      return found ? found.idx : -1;
    } else {
      for (let i = pool.length - 1; i >= 0; i--) {
        if (pool[i].num < curNum) return pool[i].idx;
      }
      return -1;
    }
  }

  function renderReaderView() {
    const d = state.mangaDetail;
    const r = state.reader;
    const p = r.prefs;
    const ch = state.mangaChapters[r.chapterIndex];
    const lastChNum = Number(d.lastChapter || 0);
    const totalChCount = (lastChNum > 0 ? String(d.lastChapter) : '') || new Set(state.mangaChapters.map((c) => c.chapter)).size || state.mangaChapters.length;
    const preloadAll = p.preloadMode === 'all';

    let pagesHtml = '';
    if (r.mode === 'strip') {
      pagesHtml = `<div class="reader-strip" style="--reader-width:${p.widthPx}px;--strip-gap:${p.stripGap}px">
        ${r.pages.map((url, idx) => `<img src="${esc(url)}" alt="Page ${idx + 1}" loading="${(preloadAll || r.restorePending || idx < 8) ? 'eager' : 'lazy'}">`).join('')}
      </div>`;
    } else if (r.mode === 'double') {
      const p1 = r.pages[r.pageIndex];
      const p2 = r.pages[r.pageIndex + 1];
      const imgs = r.rtl ? [p2, p1].filter(Boolean) : [p1, p2].filter(Boolean);
      pagesHtml = `<div class="reader-paged double" id="pagedCanvas">
        ${imgs.map((u) => `<img src="${esc(u)}" alt="Spread">`).join('')}
      </div>`;
    } else {
      pagesHtml = `<div class="reader-paged" id="pagedCanvas">
        ${r.pages[r.pageIndex] ? `<img src="${esc(r.pages[r.pageIndex])}" alt="Page ${r.pageIndex + 1}">` : ''}
      </div>`;
    }

    root.innerHTML = `
      <div class="reader-progress-bar pos-${esc(p.progressPos)}" id="readerProgressBar">
        <div class="reader-progress-fill"></div>
      </div>

      <div class="reader-canvas" id="readerCanvas">${pagesHtml}</div>

      <div class="reader-hud ${r.hudVisible ? '' : 'is-hidden'}" id="readerHud">
        <div class="reader-top-pill">
          <button class="reader-pill-btn" id="hudPrevChBtn" type="button" title="Previous Chapter">‹</button>
          <button class="reader-pill-btn" id="hudChaptersBtn" type="button" title="Chapters &amp; Scanlation Groups">
            <span>Ch.${esc(ch?.chapter || '?')}</span>
            <span class="reader-pill-muted">/ ${esc(totalChCount)}</span>
          </button>
          <button class="reader-pill-btn" id="hudNextChBtn" type="button" title="Next Chapter">›</button>
          <button class="reader-pill-btn" id="hudRestartChBtn" type="button" title="Restart chapter from beginning">↺</button>
        </div>

        <aside class="reader-side-dock" aria-label="Reader Quick Menu">
          <button class="dock-btn" id="dockHomeBtn" type="button" title="Home">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M3 10.5 12 3l9 7.5"/><path d="M5 9.5V20a1 1 0 0 0 1 1h4v-6h4v6h4a1 1 0 0 0 1-1V9.5"/></svg>
          </button>
          <button class="dock-btn" id="dockDetailBtn" type="button" title="${esc(d.title)} Details">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M2 5.5A2.5 2.5 0 0 1 4.5 3H12v17H4.5A2.5 2.5 0 0 0 2 22V5.5Z"/><path d="M22 5.5A2.5 2.5 0 0 0 19.5 3H12v17h7.5a2.5 2.5 0 0 1 2.5 2.5v-17Z"/></svg>
          </button>
          <button class="dock-btn" id="dockModeBtn" type="button" title="Switch Reading Mode (${esc(r.mode)})">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="4" y="4" width="16" height="16" rx="2"/><path d="M12 8v8m-3-3 3 3 3-3"/></svg>
          </button>
          <button class="dock-btn" id="dockChaptersBtn" type="button" title="Chapters &amp; Scanlation Groups">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><line x1="8" y1="6" x2="21" y2="6"/><line x1="8" y1="12" x2="21" y2="12"/><line x1="8" y1="18" x2="21" y2="18"/><circle cx="4" cy="6" r="1"/><circle cx="4" cy="12" r="1"/><circle cx="4" cy="18" r="1"/></svg>
          </button>
          <button class="dock-btn" id="dockFullscreenBtn" type="button" title="Fullscreen">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M8 3H5a2 2 0 0 0-2 2v3m18 0V5a2 2 0 0 0-2-2h-3m0 18h3a2 2 0 0 0 2-2v-3M3 16v3a2 2 0 0 0 2 2h3"/></svg>
          </button>
          <button class="dock-btn ${r.autoPlaying ? 'active' : ''}" id="dockAutoplayBtn" type="button" title="Autoplay / Auto-Scroll">
            ${r.autoPlaying
              ? `<svg viewBox="0 0 24 24" fill="currentColor"><rect x="6" y="5" width="4" height="14" rx="1"/><rect x="14" y="5" width="4" height="14" rx="1"/></svg>`
              : `<svg viewBox="0 0 24 24" fill="currentColor"><polygon points="6,4 20,12 6,20"/></svg>`}
          </button>
          <button class="dock-btn" id="dockSettingsBtn" type="button" title="Reader Settings">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.85 1 1.51 1H21a2 2 0 0 1 0 4h-.09c-.66 0-1.25.4-1.51 1Z"/></svg>
          </button>
          <button class="dock-btn" id="dockHelpBtn" type="button" title="Reader Controls Help">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="10"/><path d="M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3"/><line x1="12" y1="17" x2="12.01" y2="17"/></svg>
          </button>
        </aside>
      </div>
    `;

    applyReaderVisualFilters();
    updateReaderProgressBar();

    const canvas = document.getElementById('readerCanvas');
    let lastTapMs = 0;
    const toggleHud = () => {
      state.reader.hudVisible = !state.reader.hudVisible;
      document.getElementById('readerHud')?.classList.toggle('is-hidden', !state.reader.hudVisible);
    };

    if (p.hideMode === 'single') {
      canvas.addEventListener('click', (e) => {
        if (r.mode !== 'strip') return;
        if (e.target.closest('#readerHud')) return;
        toggleHud();
      });
    } else {
      canvas.addEventListener('dblclick', (e) => {
        if (e.target.closest('#readerHud')) return;
        toggleHud();
      });
      canvas.addEventListener('touchend', (e) => {
        if (e.target.closest('#readerHud')) return;
        const now = Date.now();
        if (now - lastTapMs < 320) {
          e.preventDefault();
          toggleHud();
          lastTapMs = 0;
        } else {
          lastTapMs = now;
        }
      }, { passive: false });
    }

    document.getElementById('pagedCanvas')?.addEventListener('click', (e) => {
      const rect = e.currentTarget.getBoundingClientRect();
      const leftHalf = (e.clientX - rect.left) < rect.width / 2;
      const forward = r.rtl ? leftHalf : !leftHalf;
      stepReaderPage(forward ? 1 : -1);
    });

    document.getElementById('hudPrevChBtn').addEventListener('click', () => stepChapter(-1));
    document.getElementById('hudNextChBtn').addEventListener('click', () => stepChapter(1));
    document.getElementById('hudRestartChBtn').addEventListener('click', () => restartCurrentChapter());
    document.getElementById('hudChaptersBtn').addEventListener('click', openReaderChaptersModal);
    document.getElementById('dockChaptersBtn').addEventListener('click', openReaderChaptersModal);
    document.getElementById('dockHomeBtn').addEventListener('click', () => navigate('home'));
    document.getElementById('dockDetailBtn').addEventListener('click', () => {
      flushActiveProgress(true);
      renderMangaDetailView({});
    });
    document.getElementById('dockModeBtn').addEventListener('click', () => {
      const order = ['strip', 'single', 'double'];
      const next = order[(order.indexOf(state.reader.mode) + 1) % order.length];
      state.reader.mode = next;
      state.reader.prefs.direction = next === 'strip' ? 'strip' : (state.reader.rtl ? 'rtl' : 'ltr');
      saveReaderPrefs();
      renderReaderView();
      flushActiveProgress(false);
      toast(`Reading mode: ${next}`);
    });
    document.getElementById('dockFullscreenBtn').addEventListener('click', () => {
      if (document.fullscreenElement) document.exitFullscreen?.().catch(() => {});
      else document.documentElement.requestFullscreen?.().catch(() => {});
    });
    document.getElementById('dockAutoplayBtn').addEventListener('click', toggleAutoScroll);
    document.getElementById('dockSettingsBtn').addEventListener('click', openReaderSettingsModal);
    document.getElementById('dockHelpBtn').addEventListener('click', () => {
      toast('Double-tap anywhere to show/hide menu · P/Space: Autoplay · ←/→: Prev/Next');
    });

    if (r.mode === 'strip' && r.restorePending) {
      const applyScrollTarget = () => {
        if (state.route !== 'reader' || !state.reader.restorePending) return;
        const maxScroll = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
        let targetY = 0;
        if (state.reader.resumeScrollRatio != null && maxScroll > 40) {
          targetY = Math.round(Number(state.reader.resumeScrollRatio) * maxScroll);
        } else if (state.reader.resumeScrollY != null) {
          targetY = Number(state.reader.resumeScrollY);
        }
        if (targetY > 0) {
          window.scrollTo({ top: targetY, behavior: 'instant' });
          updateReaderProgressBar();
        }
      };

      const cancelRestore = () => {
        state.reader.restorePending = false;
        state.reader.resumeScrollRatio = null;
        state.reader.resumeScrollY = null;
      };
      const cancelOpts = { passive: true, once: true };
      window.addEventListener('wheel', cancelRestore, cancelOpts);
      window.addEventListener('touchstart', cancelRestore, cancelOpts);
      window.addEventListener('pointerdown', cancelRestore, cancelOpts);

      requestAnimationFrame(applyScrollTarget);
      let restoreSyncTimer = null;
      canvas.querySelectorAll('img').forEach((img) => {
        img.addEventListener('load', () => {
          if (!state.reader.restorePending) return;
          clearTimeout(restoreSyncTimer);
          restoreSyncTimer = setTimeout(applyScrollTarget, 45);
        }, { once: true });
      });
      setTimeout(() => {
        if (state.reader.restorePending) {
          applyScrollTarget();
          cancelRestore();
        }
      }, 2200);
    } else {
      window.scrollTo({ top: 0, behavior: 'instant' });
    }
  }

  function restartCurrentChapter() {
    const r = state.reader;
    stopAutoScroll();
    r.restorePending = false;
    r.resumeScrollRatio = null;
    r.resumeScrollY = null;
    r.pageIndex = 0;
    if (r.mode === 'strip') {
      window.scrollTo({ top: 0, behavior: 'instant' });
      updateReaderProgressBar();
    } else {
      renderReaderView();
    }
    flushActiveProgress(false, true);
    toast('Restarted chapter from the beginning');
  }

  function toggleAutoScroll() {
    const r = state.reader;
    if (r.autoPlaying) {
      stopAutoScroll();
      renderAutoplayButton();
      return;
    }
    r.autoPlaying = true;
    renderAutoplayButton();

    if (r.mode !== 'strip' || r.prefs.autoScrollMode === 'step') {
      const stepDelay = Math.max(1200, Math.round((300 / Math.max(40, r.prefs.autoScrollSpeed)) * 1800));
      r.autoStepTimer = setInterval(() => {
        if (state.route !== 'reader' || !state.reader.autoPlaying) {
          stopAutoScroll();
          return;
        }
        if (r.mode === 'strip') {
          window.scrollBy({ top: Math.round(window.innerHeight * 0.72), behavior: 'smooth' });
        } else {
          stepReaderPage(1);
        }
      }, stepDelay);
      return;
    }

    r.lastTick = performance.now();
    const tick = (now) => {
      if (state.route !== 'reader' || !state.reader.autoPlaying) return;
      const dt = Math.min(0.1, (now - r.lastTick) / 1000);
      r.lastTick = now;
      window.scrollBy(0, r.prefs.autoScrollSpeed * dt);
      if (window.scrollY + window.innerHeight >= document.documentElement.scrollHeight - 4) {
        stopAutoScroll();
        renderAutoplayButton();
        toast('Reached end of chapter');
        return;
      }
      r.autoRaf = requestAnimationFrame(tick);
    };
    r.autoRaf = requestAnimationFrame(tick);
  }

  function renderAutoplayButton() {
    const btn = document.getElementById('dockAutoplayBtn');
    if (!btn) return;
    btn.classList.toggle('active', state.reader.autoPlaying);
    btn.innerHTML = state.reader.autoPlaying
      ? `<svg viewBox="0 0 24 24" fill="currentColor"><rect x="6" y="5" width="4" height="14" rx="1"/><rect x="14" y="5" width="4" height="14" rx="1"/></svg>`
      : `<svg viewBox="0 0 24 24" fill="currentColor"><polygon points="6,4 20,12 6,20"/></svg>`;
  }

  function openReaderChaptersModal() {
    renderReaderChaptersModalBody();
    readerChaptersDialog.showModal();
  }

  function renderReaderChaptersModalBody() {
    const r = state.reader;
    const all = state.mangaChapters;
    const groups = getUniqueGroups(all);
    const activeCh = all[r.chapterIndex];
    const sub = document.getElementById('chaptersModalSub');
    if (sub) sub.textContent = r.lockGroup && r.lockedGroupName ? `Locked group: ${r.lockedGroupName}` : `${state.mangaDetail?.title || ''}`;

    let filtered = all.map((c, origIdx) => ({ c, origIdx })).filter(({ c }) => c.readable);
    if (r.modalGroupFilter) {
      filtered = filtered.filter(({ c }) => (c.scanId || c.group) === r.modalGroupFilter);
    }
    if (r.modalSearch.trim()) {
      const needle = r.modalSearch.trim().toLowerCase();
      filtered = filtered.filter(({ c }) =>
        String(c.chapter || '').toLowerCase().includes(needle)
        || String(c.title || '').toLowerCase().includes(needle)
        || String(c.group || '').toLowerCase().includes(needle)
      );
    }

    filtered.sort((a, b) => {
      let cmp = 0;
      if (r.modalSort === 'date') {
        cmp = Number(a.c.createdAt || 0) - Number(b.c.createdAt || 0);
      } else if (r.modalSort === 'group') {
        cmp = String(a.c.group || '').localeCompare(String(b.c.group || ''));
      } else {
        cmp = parseChapterNum(a.c.chapter, a.origIdx) - parseChapterNum(b.c.chapter, b.origIdx);
      }
      return r.modalAsc ? cmp : -cmp;
    });

    const pageSize = 20;
    const totalPages = Math.max(1, Math.ceil(filtered.length / pageSize));
    r.modalPage = Math.max(1, Math.min(r.modalPage, totalPages));
    const slice = filtered.slice((r.modalPage - 1) * pageSize, r.modalPage * pageSize);

    readerChaptersBody.innerHTML = `
      <div class="modal-search-row">
        <input id="chModalSearch" type="search" placeholder="Filter chapter or group..." value="${esc(r.modalSearch)}">
        <select id="chModalGroup">
          <option value="">All groups</option>
          ${groups.map((g) => `<option value="${esc(g.id)}" ${r.modalGroupFilter === g.id ? 'selected' : ''}>${esc(g.name)} (${g.count})</option>`).join('')}
        </select>
      </div>

      <div class="seg-tabs">
        ${[
          ['chapter', 'Chapter'],
          ['date', 'Date'],
          ['group', 'Group'],
        ].map(([k, lbl]) => `
          <button class="seg-tab ${r.modalSort === k ? 'active' : ''}" data-ch-sort="${k}" type="button">
            ${r.modalSort === k ? (r.modalAsc ? '↑ ' : '↓ ') : ''}${lbl}
          </button>`).join('')}
      </div>

      <label class="lock-group-row">
        <input id="lockGroupChk" type="checkbox" ${r.lockGroup ? 'checked' : ''}>
        <span>Lock to this group when prev, next chap${r.lockedGroupName ? ` (<strong>${esc(r.lockedGroupName)}</strong>)` : ''}</span>
      </label>

      <div class="btn-row" style="margin-bottom:10px">
        <button class="btn btn-sm" id="modalRestartChBtn" type="button">↺ Restart Ch.${esc(activeCh?.chapter || '?')}</button>
        <button class="btn btn-sm" id="modalRestartSeriesBtn" type="button">↺ Start Ch. 1</button>
      </div>

      <div class="chapters-modal-list">
        ${slice.map(({ c, origIdx }) => {
          const isCur = activeCh && c.id === activeCh.id;
          const rel = formatRelativeTime(c.createdAt);
          return `
            <button class="ch-modal-item ${isCur ? 'active' : ''}" data-pick-ch="${origIdx}" type="button">
              <strong>Ch.${esc(c.chapter || '?')}${c.title ? ` — ${esc(c.title)}` : ''}</strong>
              <span class="ch-modal-meta">${esc(c.group)}${rel ? ` · ${esc(rel)}` : ''} · ${c.pages}p</span>
            </button>
          `;
        }).join('') || `<div class="empty-state">No chapters match filter.</div>`}
      </div>

      ${totalPages > 1 ? `
      <div class="pager-row">
        ${Array.from({ length: Math.min(8, totalPages) }, (_, i) => {
          const pg = i + 1;
          return `<button class="pager-btn ${r.modalPage === pg ? 'active' : ''}" data-ch-pg="${pg}" type="button">${pg}</button>`;
        }).join('')}
        ${totalPages > 8 ? `<button class="pager-btn" data-ch-pg="${Math.min(totalPages, r.modalPage + 1)}" type="button">›</button>` : ''}
      </div>` : ''}
    `;

    document.getElementById('chModalSearch').addEventListener('input', (e) => {
      state.reader.modalSearch = e.target.value;
      state.reader.modalPage = 1;
      renderReaderChaptersModalBody();
      document.getElementById('chModalSearch')?.focus();
    });
    document.getElementById('chModalGroup').addEventListener('change', (e) => {
      state.reader.modalGroupFilter = e.target.value;
      state.reader.modalPage = 1;
      renderReaderChaptersModalBody();
    });
    readerChaptersBody.querySelectorAll('[data-ch-sort]').forEach((b) => {
      b.addEventListener('click', () => {
        if (state.reader.modalSort === b.dataset.chSort) state.reader.modalAsc = !state.reader.modalAsc;
        else { state.reader.modalSort = b.dataset.chSort; state.reader.modalAsc = false; }
        renderReaderChaptersModalBody();
      });
    });
    document.getElementById('modalRestartChBtn')?.addEventListener('click', () => {
      readerChaptersDialog.close();
      restartCurrentChapter();
    });
    document.getElementById('modalRestartSeriesBtn')?.addEventListener('click', () => {
      readerChaptersDialog.close();
      const firstReadable = state.mangaChapters.findIndex((c) => c.readable);
      if (firstReadable >= 0) {
        safeRun(() => openChapterReader(firstReadable, state.reader.mode, true));
      }
    });
    document.getElementById('lockGroupChk').addEventListener('change', (e) => {
      state.reader.lockGroup = e.target.checked;
      if (e.target.checked && activeCh) {
        state.reader.lockedGroupId = activeCh.scanId || activeCh.group || '';
        state.reader.lockedGroupName = activeCh.group || '';
      }
      renderReaderChaptersModalBody();
    });
    readerChaptersBody.querySelectorAll('[data-pick-ch]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const idx = Number(btn.dataset.pickCh);
        readerChaptersDialog.close();
        safeRun(() => openChapterReader(idx, state.reader.mode, true));
      });
    });
    readerChaptersBody.querySelectorAll('[data-ch-pg]').forEach((btn) => {
      btn.addEventListener('click', () => {
        state.reader.modalPage = Number(btn.dataset.chPg);
        renderReaderChaptersModalBody();
      });
    });
  }

  function openReaderSettingsModal() {
    renderReaderSettingsModalBody();
    readerSettingsDialog.showModal();
  }

  function renderReaderSettingsModalBody() {
    const p = state.reader.prefs;
    readerSettingsBody.innerHTML = `
      <div class="setting-block">
        <span class="setting-label">Reading Direction</span>
        <div class="seg-btn-row cols-3">
          <button class="seg-btn ${p.direction === 'ltr' ? 'active' : ''}" data-dir="ltr" type="button">→| LTR</button>
          <button class="seg-btn ${p.direction === 'rtl' ? 'active' : ''}" data-dir="rtl" type="button">|← RTL</button>
          <button class="seg-btn ${p.direction === 'strip' || p.direction === 'auto' ? 'active' : ''}" data-dir="strip" type="button">↓ Strip</button>
        </div>
      </div>

      <div class="setting-block">
        <span class="setting-label">Strip Margin &amp; Width</span>
        <div class="stepper-row">
          <div class="stepper-box">
            <button id="gapDecBtn" type="button">−</button>
            <span id="gapValText">${p.stripGap}</span>
            <button id="gapIncBtn" type="button">+</button>
          </div>
          <button class="btn btn-sm" id="gapResetBtn" type="button">Reset</button>
        </div>
        <div class="range-row">
          <input id="setWidthRange" type="range" min="440" max="1280" step="20" value="${p.widthPx}">
          <span style="font-family:var(--font-mono);font-size:12px" id="widthValText">${p.widthPx}px</span>
        </div>
      </div>

      <div class="setting-block">
        <span class="setting-label">Auto-Scroll Mode</span>
        <div class="seg-btn-row cols-2">
          <button class="seg-btn ${p.autoScrollMode === 'continuous' ? 'active' : ''}" data-as-mode="continuous" type="button">◉ Continuous</button>
          <button class="seg-btn ${p.autoScrollMode === 'step' ? 'active' : ''}" data-as-mode="step" type="button">○ Step</button>
        </div>
        <div class="range-row">
          <input id="autoSpeedRange" type="range" min="40" max="420" step="10" value="${p.autoScrollSpeed}">
          <span style="font-family:var(--font-mono);font-size:12px" id="autoSpeedText">${p.autoScrollSpeed} px/s</span>
        </div>
      </div>

      <div class="setting-block">
        <span class="setting-label">Progress Bar</span>
        <div class="seg-btn-row cols-5">
          ${[
            ['left', '|←'],
            ['top', '⊤'],
            ['bottom', '⊥'],
            ['right', '→|'],
            ['none', '⊘'],
          ].map(([pos, icon]) => `<button class="seg-btn ${p.progressPos === pos ? 'active' : ''}" data-prog-pos="${pos}" type="button">${icon}</button>`).join('')}
        </div>
      </div>

      <div class="setting-block">
        <span class="setting-label">Preload Images</span>
        <div class="seg-btn-row cols-2">
          <button class="seg-btn ${p.preloadMode === 'some' ? 'active' : ''}" data-preload="some" type="button">Preload some</button>
          <button class="seg-btn ${p.preloadMode === 'all' ? 'active' : ''}" data-preload="all" type="button">Preload all</button>
        </div>
      </div>

      <div class="setting-block">
        <span class="setting-label">Hide Controls</span>
        <div class="seg-btn-row cols-2">
          <button class="seg-btn ${p.hideMode === 'single' ? 'active' : ''}" data-hide="single" type="button">Single tap</button>
          <button class="seg-btn ${p.hideMode === 'double' ? 'active' : ''}" data-hide="double" type="button">Double tap</button>
        </div>
      </div>

      <div class="setting-block">
        <label class="lock-group-row" style="border-bottom:none;padding:4px 0">
          <input id="greyscaleChk" type="checkbox" ${p.greyscale ? 'checked' : ''}>
          <span>Greyscale pages</span>
        </label>
        <span class="setting-label" style="margin-top:8px">Dim Pages</span>
        <div class="range-row">
          <input id="dimRange" type="range" min="0" max="70" step="5" value="${p.dimPercent}">
          <span style="font-family:var(--font-mono);font-size:12px" id="dimValText">${p.dimPercent}%</span>
        </div>
      </div>
    `;

    readerSettingsBody.querySelectorAll('[data-dir]').forEach((b) => {
      b.addEventListener('click', () => {
        p.direction = b.dataset.dir;
        state.reader.mode = resolveReaderMode();
        saveReaderPrefs();
        renderReaderView();
        renderReaderSettingsModalBody();
      });
    });
    document.getElementById('gapDecBtn').addEventListener('click', () => {
      p.stripGap = Math.max(0, p.stripGap - 4);
      saveReaderPrefs();
      document.getElementById('gapValText').textContent = p.stripGap;
      root.querySelector('.reader-strip')?.style.setProperty('--strip-gap', `${p.stripGap}px`);
    });
    document.getElementById('gapIncBtn').addEventListener('click', () => {
      p.stripGap = Math.min(64, p.stripGap + 4);
      saveReaderPrefs();
      document.getElementById('gapValText').textContent = p.stripGap;
      root.querySelector('.reader-strip')?.style.setProperty('--strip-gap', `${p.stripGap}px`);
    });
    document.getElementById('gapResetBtn').addEventListener('click', () => {
      p.stripGap = 0;
      p.widthPx = 820;
      saveReaderPrefs();
      renderReaderView();
      renderReaderSettingsModalBody();
    });
    document.getElementById('setWidthRange').addEventListener('input', (e) => {
      p.widthPx = Number(e.target.value);
      saveReaderPrefs();
      document.getElementById('widthValText').textContent = `${p.widthPx}px`;
      root.querySelector('.reader-strip')?.style.setProperty('--reader-width', `${p.widthPx}px`);
    });
    readerSettingsBody.querySelectorAll('[data-as-mode]').forEach((b) => {
      b.addEventListener('click', () => {
        p.autoScrollMode = b.dataset.asMode;
        saveReaderPrefs();
        renderReaderSettingsModalBody();
      });
    });
    document.getElementById('autoSpeedRange').addEventListener('input', (e) => {
      p.autoScrollSpeed = Number(e.target.value);
      saveReaderPrefs();
      document.getElementById('autoSpeedText').textContent = `${p.autoScrollSpeed} px/s`;
    });
    readerSettingsBody.querySelectorAll('[data-prog-pos]').forEach((b) => {
      b.addEventListener('click', () => {
        p.progressPos = b.dataset.progPos;
        saveReaderPrefs();
        const bar = document.getElementById('readerProgressBar');
        if (bar) bar.className = `reader-progress-bar pos-${p.progressPos}`;
        renderReaderSettingsModalBody();
      });
    });
    readerSettingsBody.querySelectorAll('[data-preload]').forEach((b) => {
      b.addEventListener('click', () => {
        p.preloadMode = b.dataset.preload;
        saveReaderPrefs();
        renderReaderSettingsModalBody();
      });
    });
    readerSettingsBody.querySelectorAll('[data-hide]').forEach((b) => {
      b.addEventListener('click', () => {
        p.hideMode = b.dataset.hide;
        saveReaderPrefs();
        renderReaderView();
        renderReaderSettingsModalBody();
      });
    });
    document.getElementById('greyscaleChk').addEventListener('change', (e) => {
      p.greyscale = e.target.checked;
      saveReaderPrefs();
      applyReaderVisualFilters();
    });
    document.getElementById('dimRange').addEventListener('input', (e) => {
      p.dimPercent = Number(e.target.value);
      saveReaderPrefs();
      document.getElementById('dimValText').textContent = `${p.dimPercent}%`;
      applyReaderVisualFilters();
    });
  }

  function stepReaderPage(dir) {
    const r = state.reader;
    if (r.mode === 'strip') return;
    const step = r.mode === 'double' ? 2 : 1;
    const next = r.pageIndex + dir * step;
    if (next < 0) {
      stepChapter(-1);
    } else if (next >= r.pages.length) {
      stepChapter(1);
    } else {
      r.pageIndex = next;
      renderReaderView();
      flushActiveProgress(false);
    }
  }

  function stepChapter(dir) {
    const idx = getAdjacentChapterIndex(dir);
    if (idx >= 0) {
      safeRun(() => openChapterReader(idx, state.reader.mode, false));
    } else if (state.reader.lockGroup && state.reader.lockedGroupName) {
      toast(`No ${dir > 0 ? 'next' : 'previous'} chapter for ${state.reader.lockedGroupName}`);
    } else {
      toast(dir > 0 ? 'No newer in-app chapter' : 'Already at first chapter');
    }
  }

  // ---------- Tracking Controls (AniList / MyAnimeList / Google / Local Statuses) ----------
  function getTrackStatusOptions(mediaType) {
    const isAnime = String(mediaType || '').toLowerCase() === 'anime';
    return [
      ['', 'Track: Not Added'],
      [isAnime ? 'watching' : 'reading', isAnime ? 'Watching' : 'Reading'],
      [isAnime ? 'plan_to_watch' : 'plan_to_read', isAnime ? 'Plan to Watch' : 'Plan to Read'],
      ['completed', 'Completed'],
      ['on_hold', 'On Hold'],
      ['dropped', 'Dropped'],
    ];
  }

  function formatTrackStatusLabel(status, mediaType) {
    const norm = String(status || '').toLowerCase();
    const match = getTrackStatusOptions(mediaType).find(([k]) => k === norm);
    return match ? match[1] : (norm || 'Tracked');
  }

  function getConnectedTrackerNames() {
    const t = state.trackers || {};
    const names = [];
    if (t.anilist?.connected) names.push('AniList');
    if (t.mal?.connected) names.push('MAL');
    if (t.google?.connected) names.push('Google');
    return names;
  }

  async function saveTrackedEntry(entry) {
    state.library = await api('/api/library/track', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(entry),
    });
    return state.library;
  }

  function clampTrackedProgress(progress, totalCount) {
    const p = Math.max(0, Math.floor(Number(progress || 0)));
    const tc = Math.max(0, Math.floor(Number(totalCount || 0)));
    return tc > 0 ? Math.min(p, tc) : p;
  }

  function renderAndBindInlineTracker(mountId, meta) {
    const mount = document.getElementById(mountId);
    if (!mount || !meta?.key) return;
    const isAnime = meta.mediaType === 'anime';
    const trackedMap = state.library?.trackedItems || {};
    const cur = trackedMap[meta.key] || {};
    const status = cur.status || '';
    const score = Math.round(Number(cur.score || 0));
    const totalCount = Math.max(0, Number(meta.totalCount || cur.totalCount || 0));
    const progress = clampTrackedProgress(cur.progress ?? (status ? meta.currentProgress : 0), totalCount);
    const atMax = totalCount > 0 && progress >= totalCount;
    const unit = isAnime ? 'Ep' : 'Ch';
    const connectedNames = getConnectedTrackerNames();
    const opts = getTrackStatusOptions(meta.mediaType);

    mount.innerHTML = `
      <div class="tracker-bar">
        <select class="select-pill" data-trk-status aria-label="Tracking Status">
          ${opts.map(([val, lbl]) => `<option value="${val}" ${status === val ? 'selected' : ''}>${esc(lbl)}</option>`).join('')}
        </select>
        <select class="select-pill" data-trk-score style="max-width:110px" aria-label="Score">
          <option value="0" ${score === 0 ? 'selected' : ''}>Score: —</option>
          ${[10, 9, 8, 7, 6, 5, 4, 3, 2, 1].map((n) => `<option value="${n}" ${score === n ? 'selected' : ''}>★ ${n}/10</option>`).join('')}
        </select>
        <button class="btn btn-sm" data-trk-inc type="button" ${atMax ? 'disabled' : ''} title="${atMax ? `At maximum (${progress}/${totalCount})` : `Increment tracked ${unit}`}">
          ${unit} ${progress}${totalCount ? `/${totalCount}` : ''}${atMax ? ' · Max' : ' (+1)'}
        </button>
        <button class="tracker-pill-tag ${connectedNames.length ? 'linked' : ''}" data-open-trackers type="button" title="Configure AniList / MyAnimeList / Google Sync">
          ${connectedNames.length ? `Synced: ${esc(connectedNames.join(' · '))}` : '+ Link AniList / MAL'}
        </button>
      </div>
    `;

    const buildPayload = (overrides = {}) => ({
      key: meta.key,
      mediaType: meta.mediaType,
      anilistId: Number(meta.anilistId || 0),
      malId: Number(meta.malId || 0),
      mangadexId: meta.mangadexId || '',
      title: meta.title || '',
      coverUrl: meta.coverUrl || '',
      totalCount,
      status: status || (isAnime ? 'watching' : 'reading'),
      progress,
      score,
      ...overrides,
    });

    mount.querySelector('[data-trk-status]').addEventListener('change', async (e) => {
      const nextStatus = e.target.value;
      const safeInitProg = clampTrackedProgress(progress || meta.currentProgress || 1, totalCount);
      await saveTrackedEntry(buildPayload({ status: nextStatus || 'remove', progress: safeInitProg }));
      toast(nextStatus ? `List updated: ${formatTrackStatusLabel(nextStatus, meta.mediaType)}` : 'Removed from tracked list');
      renderAndBindInlineTracker(mountId, meta);
    });
    mount.querySelector('[data-trk-score]').addEventListener('change', async (e) => {
      const nextScore = Number(e.target.value || 0);
      await saveTrackedEntry(buildPayload({ score: nextScore, status: status || (isAnime ? 'watching' : 'reading') }));
      toast(nextScore ? `Rated ★ ${nextScore}/10` : 'Cleared score');
      renderAndBindInlineTracker(mountId, meta);
    });
    mount.querySelector('[data-trk-inc]').addEventListener('click', async () => {
      if (totalCount > 0 && progress >= totalCount) {
        toast(`Already at limit (${progress}/${totalCount})`);
        return;
      }
      const nextProg = clampTrackedProgress(Math.max(1, progress + 1), totalCount);
      const nextStatus = (totalCount && nextProg >= totalCount) ? 'completed' : (status || (isAnime ? 'watching' : 'reading'));
      await saveTrackedEntry(buildPayload({ progress: nextProg, status: nextStatus }));
      toast(`Updated progress: ${unit} ${nextProg}`);
      renderAndBindInlineTracker(mountId, meta);
    });
    mount.querySelector('[data-open-trackers]').addEventListener('click', () => openTrackersModal());
  }

  // ---------- Release Schedule (Home Countdowns + Weekly Estimated Schedule) ----------
  function localDayKeyFromMs(ms) {
    const d = new Date(ms);
    return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
  }

  function getMondayStart(dateObj) {
    const d = new Date(dateObj.getFullYear(), dateObj.getMonth(), dateObj.getDate());
    const day = d.getDay(); // 0 Sun .. 6 Sat
    const diff = day === 0 ? -6 : (1 - day);
    d.setDate(d.getDate() + diff);
    return d;
  }

  function renderScheduleCard(item) {
    const airingMs = Number(item.airingAt || 0) > 0 ? Number(item.airingAt) * 1000 : Date.parse(item.airingIso || item.subTime || item.jpnTime || '');
    const validMs = Number.isFinite(airingMs) && airingMs > 0;
    const countdown = validMs ? formatCountdown(airingMs) : 'Check schedule';
    const d = validMs ? new Date(airingMs) : null;
    const dayStr = d ? d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false }) : '';
    const dowStr = d ? d.toLocaleDateString([], { weekday: 'short' }) : '';
    const openEp = validMs && airingMs <= Date.now() ? String(item.episode || 1) : '';
    return `
      <button class="schedule-card" type="button"
        data-sched-open="1"
        data-sched-id="${esc(item.anilistId || '')}"
        data-sched-title="${esc(item.title || '')}"
        data-sched-ep="${esc(openEp)}"
        data-sched-cover="${esc(item.imageUrl || item.coverUrl || '')}">
        ${(item.imageUrl || item.coverUrl) ? `<img src="${esc(item.imageUrl || item.coverUrl)}" alt="${esc(item.title)}" loading="lazy">` : '<img>'}
        <div style="min-width:0;flex:1">
          <div style="font-weight:700;font-size:14px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">${esc(item.title)}</div>
          <div style="font-size:12px;color:var(--text-muted);margin:4px 0">
            ${item.episode ? `EP ${esc(item.episode)}` : 'Upcoming'} ${dowStr ? `· ${esc(dowStr)} ${esc(dayStr)}` : ''}
          </div>
          <div style="font-family:var(--font-mono);font-size:12px;color:var(--cyan)">${esc(countdown)}</div>
        </div>
      </button>
    `;
  }

  function bindScheduleCardClicks(container) {
    container.querySelectorAll('[data-sched-open]').forEach((btn) => {
      btn.addEventListener('click', () => {
        safeRun(() => openAnimeWatch({
          kind: 'anime',
          anilistId: Number(btn.dataset.schedId || 0),
          title: btn.dataset.schedTitle || '',
          episode: btn.dataset.schedEp || '',
          coverUrl: btn.dataset.schedCover || '',
        }));
      });
    });
  }

  function formatCountdown(tsOrIso) {
    const targetMs = typeof tsOrIso === 'number' ? tsOrIso : Date.parse(tsOrIso);
    if (!Number.isFinite(targetMs) || targetMs <= 0) return 'TBA';
    const ms = targetMs - Date.now();
    if (ms <= 0) {
      const agoMins = Math.floor(Math.abs(ms) / 60000);
      if (agoMins < 60) return agoMins <= 2 ? 'Airing now' : `Aired ${agoMins}m ago`;
      const agoHrs = Math.floor(agoMins / 60);
      return agoHrs < 24 ? `Aired ${agoHrs}h ago` : 'Aired';
    }
    const totalMins = Math.floor(ms / 60000);
    const hrs = Math.floor(totalMins / 60);
    const days = Math.floor(hrs / 24);
    const remH = hrs % 24;
    const mins = totalMins % 60;
    if (days > 0) return `Next in ${days}d ${remH}h`;
    if (remH > 0) return `Next in ${remH}h ${mins}m`;
    return `Next in ${Math.max(1, mins)}m`;
  }

  async function renderScheduleView(query = '') {
    state.route = 'schedule';
    setNavActive('schedule');
    topbar.classList.remove('reader-hidden');
    destroyPlayer();

    const sState = state.schedule;
    sState.query = query;
    const today = new Date();
    const todayKey = localDayKeyFromMs(today.getTime());
    const monday = getMondayStart(today);
    monday.setDate(monday.getDate() + sState.weekOffset * 7);
    const days = Array.from({ length: 7 }, (_, i) => {
      const d = new Date(monday);
      d.setDate(monday.getDate() + i);
      return {
        dateObj: d,
        key: localDayKeyFromMs(d.getTime()),
        monthDay: d.toLocaleDateString('en-US', { month: 'short', day: '2-digit' }).toUpperCase(),
        dow: d.toLocaleDateString('en-US', { weekday: 'short' }).toUpperCase(),
      };
    });
    if (!sState.selectedDayKey || !days.some((x) => x.key === sState.selectedDayKey)) {
      sState.selectedDayKey = days.some((x) => x.key === todayKey) ? todayKey : days[0].key;
    }

    const weekStartSec = Math.floor(monday.getTime() / 1000) - 3600;
    const weekEndSec = Math.floor(monday.getTime() / 1000) + 7 * 86400 + 3600;
    const cacheKey = `${weekStartSec}|${weekEndSec}`;

    if (!query && !sState.weekCache.has(cacheKey)) {
      root.innerHTML = `<div class="loading-screen"><div class="spinner"></div><p>Loading weekly airing schedule...</p></div>`;
    }

    let items = [];
    if (query) {
      const res = await api(`/api/anime/nextep?q=${encodeURIComponent(query)}`);
      items = res.items || [];
    } else if (sState.weekCache.has(cacheKey)) {
      items = sState.weekCache.get(cacheKey);
    } else {
      const res = await api(`/api/schedule/week?start=${weekStartSec}&end=${weekEndSec}`);
      items = res.items || [];
      sState.weekCache.set(cacheKey, items);
    }

    const visibleRows = query
      ? items
      : items
          .filter((it) => localDayKeyFromMs(Number(it.airingAt || 0) * 1000) === sState.selectedDayKey)
          .sort((a, b) => Number(a.airingAt || 0) - Number(b.airingAt || 0));

    const nowClockStr = () => new Date().toLocaleString();

    root.innerHTML = `
      <section class="sched-board">
        <div class="sched-header">
          <div class="sched-title-row">
            <div class="sched-title-group">
              <h2>Estimated Schedule</h2>
              <span class="sched-clock" id="schedLiveClock">- Now: ${esc(nowClockStr())}</span>
            </div>
            <form id="schedSearchForm" class="sched-search-form">
              <input id="schedInput" class="select-pill" style="width:auto;min-width:175px" value="${esc(query)}" placeholder="Search anime countdown...">
              <button class="btn btn-sm btn-primary" type="submit">Find</button>
              ${(query || sState.weekOffset !== 0 || sState.selectedDayKey !== todayKey)
                ? `<button class="btn btn-sm" id="schedTodayBtn" type="button">Today</button>`
                : ''}
            </form>
          </div>

          ${!query ? `
          <div class="sched-week-bar" role="tablist" aria-label="Week days">
            <button class="sched-nav-btn" id="schedPrevWeekBtn" type="button" aria-label="Previous week">‹</button>
            ${days.map((d) => `
              <button class="sched-day-btn ${d.key === sState.selectedDayKey ? 'is-active' : ''} ${d.key === todayKey ? 'is-today' : ''}"
                data-sched-day="${esc(d.key)}" type="button" role="tab" aria-selected="${d.key === sState.selectedDayKey}">
                <span class="sched-date">${esc(d.monthDay)}</span>
                <span class="sched-dow">${esc(d.dow)}</span>
              </button>`).join('')}
            <button class="sched-nav-btn" id="schedNextWeekBtn" type="button" aria-label="Next week">›</button>
          </div>` : ''}
        </div>

        <div class="sched-list">
          ${visibleRows.length ? visibleRows.map((it) => {
            const ms = Number(it.airingAt || 0) * 1000;
            const d = new Date(ms);
            const timeTxt = d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false });
            const datePrefix = query ? `${d.toLocaleDateString([], { weekday: 'short', month: 'short', day: 'numeric' })} ` : '';
            const relTxt = formatCountdown(ms);
            const isFuture = ms > Date.now();
            const openEp = !isFuture ? String(it.episode || 1) : '';
            return `
              <div class="sched-row">
                <span class="sched-time">${esc(timeTxt)}</span>
                <div class="sched-main">
                  <div class="sched-title">${esc(it.title)}</div>
                  <div class="sched-subline ${isFuture ? 'upcoming' : ''}">
                    ${esc(datePrefix)}${esc(it.format || 'TV')} · ${esc(relTxt)}
                  </div>
                </div>
                <button class="sched-ep-btn" type="button"
                  data-sched-open="1"
                  data-sched-id="${esc(it.anilistId || '')}"
                  data-sched-title="${esc(it.title || '')}"
                  data-sched-ep="${esc(openEp)}"
                  data-sched-cover="${esc(it.coverUrl || '')}">
                  ▶ Episode ${esc(it.episode || 1)}
                </button>
              </div>`;
          }).join('') : `<div class="empty-state" style="margin:18px">No scheduled broadcasts found for this ${query ? 'search' : 'day'}.</div>`}
        </div>
      </section>
    `;

    stopScheduleClock();
    sState.clockTimer = setInterval(() => {
      if (state.route !== 'schedule') { stopScheduleClock(); return; }
      const el = document.getElementById('schedLiveClock');
      if (el) el.textContent = `- Now: ${nowClockStr()}`;
    }, 1000);

    bindScheduleCardClicks(root);
    document.getElementById('schedSearchForm').addEventListener('submit', (e) => {
      e.preventDefault();
      renderScheduleView(document.getElementById('schedInput').value.trim());
    });
    document.getElementById('schedTodayBtn')?.addEventListener('click', () => {
      sState.weekOffset = 0;
      sState.selectedDayKey = todayKey;
      renderScheduleView('');
    });
    document.getElementById('schedPrevWeekBtn')?.addEventListener('click', () => {
      sState.weekOffset -= 1;
      sState.selectedDayKey = '';
      renderScheduleView('');
    });
    document.getElementById('schedNextWeekBtn')?.addEventListener('click', () => {
      sState.weekOffset += 1;
      sState.selectedDayKey = '';
      renderScheduleView('');
    });
    root.querySelectorAll('[data-sched-day]').forEach((btn) => {
      btn.addEventListener('click', () => {
        sState.selectedDayKey = btn.dataset.schedDay;
        renderScheduleView('');
      });
    });
  }

  async function downloadCurrentEpisode() {
    const w = state.watch;
    const data = w.streamData;
    const stream = data?.streams?.[w.selectedStreamIdx];
    if (!stream) {
      toast('Wait for the episode stream to load before downloading');
      return;
    }
    const sub = (data.subtitles || []).find((s) => s.isDefault) || (data.subtitles || [])[0];
    const btn = document.getElementById('downloadEpBtn');
    if (btn) { btn.disabled = true; btn.textContent = '⬇ Starting...'; }
    try {
      await api('/api/downloads/start', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          miruroId: w.miruroId,
          anilistId: String(w.anilistId || ''),
          title: w.title,
          episode: w.currentEp,
          mode: w.mode,
          quality: stream.quality,
          coverUrl: w.detail?.coverUrl || '',
          directUrl: stream.directUrl,
          format: stream.format,
          referer: stream.referer || '',
          origin: stream.origin || '',
          subUrl: sub?.directUrl || '',
        }),
      });
      toast(`Downloading ${w.title} EP ${w.currentEp} locally...`);
      refreshDownloadButtonState();
    } catch (e) {
      toast(`Download failed: ${e.message}`);
      if (btn) { btn.disabled = false; btn.textContent = '⬇ Download'; }
    }
  }

  async function refreshDownloadButtonState() {
    const btn = document.getElementById('downloadEpBtn');
    if (!btn || state.route !== 'watch') return;
    try {
      const res = await api('/api/downloads');
      const items = res.items || [];
      const w = state.watch;
      const match = items.find((d) =>
        d.title === w.title && String(d.episode) === String(w.currentEp) && d.mode === w.mode
      );
      if (!match) {
        btn.disabled = false;
        btn.textContent = '⬇ Download';
        return;
      }
      if (match.status === 'completed') {
        btn.disabled = false;
        btn.textContent = '✓ Downloaded';
      } else if (match.status === 'downloading') {
        btn.disabled = true;
        btn.textContent = `⬇ ${match.percent || 0}%`;
        setTimeout(refreshDownloadButtonState, 1200);
      } else {
        btn.disabled = false;
        btn.textContent = '↻ Retry Download';
      }
    } catch (_) {}
  }

  function formatBytes(bytes) {
    const b = Number(bytes || 0);
    if (b < 1024) return `${b} B`;
    if (b < 1024 * 1024) return `${(b / 1024).toFixed(1)} KB`;
    return `${(b / (1024 * 1024)).toFixed(1)} MB`;
  }

  function renderDownloadsCards(items) {
    return `<div class="download-grid">${items.map((dl) => `
      <div class="download-card">
        ${dl.coverUrl ? `<img src="${esc(dl.coverUrl)}" alt="${esc(dl.title)}">` : '<img>'}
        <div style="min-width:0;flex:1">
          <div style="font-weight:700;font-size:14px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">${esc(dl.title)}</div>
          <div style="font-size:12px;color:var(--text-muted);margin-top:2px">
            EP ${esc(dl.episode)} · ${esc(String(dl.mode || 'sub').toUpperCase())} · ${esc(dl.quality || '')} · ${formatBytes(dl.bytes)}
          </div>
          ${dl.status === 'downloading' ? `
            <div class="progress-track"><div class="progress-fill" style="width:${dl.percent || 0}%"></div></div>
            <div style="font-family:var(--font-mono);font-size:11px;color:var(--cyan)">Downloading ${dl.doneSegments || 0}/${dl.totalSegments || '?'} (${dl.percent || 0}%)</div>
          ` : dl.status === 'failed' ? `
            <div style="font-size:11px;color:var(--crimson);margin:6px 0">Failed: ${esc(dl.error || 'Unknown error')}</div>
          ` : `
            <div style="font-family:var(--font-mono);font-size:11px;color:var(--emerald);margin:6px 0">● READY OFFLINE (${esc(String(dl.format || '').toUpperCase())})</div>
          `}
          <div class="btn-row" style="margin-top:8px">
            ${dl.status === 'completed' ? `<button class="btn btn-sm btn-primary" data-play-local="${esc(dl.id)}" type="button">▶ Watch Locally</button>` : ''}
            <button class="btn btn-sm" data-del-local="${esc(dl.id)}" type="button">Delete</button>
          </div>
        </div>
      </div>
    `).join('')}</div>`;
  }

  function bindDownloadCardActions(container, items, refreshFn) {
    container.querySelectorAll('[data-play-local]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const dl = items.find((x) => x.id === btn.dataset.playLocal);
        if (dl) openOfflineDownload(dl);
      });
    });
    container.querySelectorAll('[data-del-local]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        await api(`/api/downloads/delete?id=${encodeURIComponent(btn.dataset.delLocal)}`, { method: 'DELETE' });
        toast('Removed local download');
        refreshFn();
      });
    });
  }

  function openOfflineDownload(dl) {
    state.route = 'watch';
    state.routeSeq++;
    setNavActive('downloaded');
    topbar.classList.remove('reader-hidden');
    destroyPlayer();

    state.watch = {
      ...state.watch,
      loadSeq: state.watch.loadSeq + 1,
      triedServers: new Set(),
      resumeTime: 0,
      duration: 0,
      detail: { title: dl.title, coverUrl: dl.coverUrl, format: 'OFFLINE', status: 'LOCAL', genres: [], relations: [] },
      miruroId: dl.miruroId || '',
      anilistId: Number(dl.anilistId || 0),
      title: dl.title,
      searchIndex: 1,
      episodes: [String(dl.episode)],
      epRangeIdx: 0,
      currentEp: String(dl.episode),
      mode: dl.mode || 'sub',
      quality: dl.quality || 'best',
      streamData: {
        selected: { proxyUrl: dl.localUrl },
        streams: [{
          provider: 'local',
          server: 'offline-disk',
          quality: dl.quality || 'local',
          format: dl.format || 'hls',
          proxyUrl: dl.localUrl,
          directUrl: dl.localUrl,
        }],
        subtitles: dl.localSubUrl ? [{
          language: 'en',
          label: 'English (Offline)',
          proxyUrl: dl.localSubUrl,
          isDefault: true,
        }] : [],
      },
      selectedStreamIdx: 0,
    };

    renderWatchSkeleton();
    applyStreamDataToUi(state.watch.streamData);
  }

  async function renderDownloadedView() {
    state.route = 'downloaded';
    setNavActive('downloaded');
    topbar.classList.remove('reader-hidden');
    destroyPlayer();
    const res = await api('/api/downloads');
    const items = res.items || [];
    const hasActive = items.some((d) => d.status === 'downloading');

    root.innerHTML = `
      <div class="filter-bar">
        <div>
          <span class="eyebrow">Saved Locally for Offline Playback</span>
          <h2 style="margin:4px 0 0;font-family:var(--font-display)">Offline Downloads (${items.length})</h2>
        </div>
        <button class="btn btn-sm" id="refreshDlBtn" type="button">↻ Refresh</button>
      </div>
      ${items.length
        ? renderDownloadsCards(items)
        : `<div class="empty-state">No downloaded episodes yet. Open any anime in the Watch Room and click <strong>⬇ Download</strong> to save it locally.</div>`}
    `;
    bindDownloadCardActions(root, items, renderDownloadedView);
    document.getElementById('refreshDlBtn').addEventListener('click', renderDownloadedView);
    if (hasActive) {
      setTimeout(() => {
        if (state.route === 'downloaded') renderDownloadedView();
      }, 1500);
    }
  }

  // ---------- Library, Trackers & Sync Hub ----------
  async function renderLibraryView() {
    state.route = 'library';
    setNavActive('library');
    topbar.classList.remove('reader-hidden');
    destroyPlayer();
    const [, dlRes] = await Promise.all([
      refreshSystemAndLibrary(),
      api('/api/downloads').catch(() => ({ items: [] })),
    ]);
    const downloads = dlRes.items || [];
    const cont = state.library.continueItems || [];
    const marks = state.library.bookmarks || [];
    const trkStatus = state.trackers || { anilist: {}, mal: {}, google: {} };
    const allTracked = Object.values(state.library.trackedItems || {})
      .sort((a, b) => Number(b.updatedAt || 0) - Number(a.updatedAt || 0));

    const filterMap = {
      all: () => true,
      active: (t) => t.status === 'watching' || t.status === 'reading',
      plan: (t) => t.status === 'plan_to_watch' || t.status === 'plan_to_read',
      completed: (t) => t.status === 'completed',
      on_hold: (t) => t.status === 'on_hold',
      dropped: (t) => t.status === 'dropped',
    };
    const activeFilter = state.libraryFilter || 'all';
    const filteredTracked = allTracked.filter(filterMap[activeFilter] || filterMap.all);
    const anyConnected = Boolean(trkStatus.anilist?.connected || trkStatus.mal?.connected || trkStatus.google?.connected);

    root.innerHTML = `
      <div class="filter-bar">
        <div>
          <span class="eyebrow">Trackers, Watchlists, Progress &amp; Offline Media</span>
          <h2 style="margin:4px 0 0;font-family:var(--font-display)">Your Library &amp; Sync Hub</h2>
        </div>
        <div class="btn-row">
          <button class="btn btn-sm btn-primary" id="openTrackersBtn" type="button">🔗 Trackers &amp; Sync</button>
          ${anyConnected ? `<button class="btn btn-sm" id="syncAllTrackersBtn" type="button">↻ Sync All</button>` : ''}
          <button class="btn btn-sm" id="exportLibBtn" type="button">⬇ Export JSON</button>
          <button class="btn btn-sm" id="importLibBtn" type="button">⬆ Import JSON</button>
          <input type="file" id="importLibFile" accept=".json,application/json" hidden>
          <button class="btn btn-sm" id="clearHistBtn" type="button">Clear History</button>
        </div>
      </div>

      <div class="account-pills">
        <button class="account-pill-btn ${trkStatus.anilist?.connected ? 'connected' : ''}" data-open-trk-modal type="button">
          <span class="dot"></span>
          <span>AniList: ${esc(trkStatus.anilist?.connected ? (trkStatus.anilist.username || 'Connected') : 'Not linked')}</span>
        </button>
        <button class="account-pill-btn ${trkStatus.mal?.connected ? 'connected' : ''}" data-open-trk-modal type="button">
          <span class="dot"></span>
          <span>MyAnimeList: ${esc(trkStatus.mal?.connected ? (trkStatus.mal.username || 'Connected') : 'Not linked')}</span>
        </button>
        <button class="account-pill-btn ${trkStatus.google?.connected ? 'connected' : ''}" data-open-trk-modal type="button">
          <span class="dot"></span>
          <span>Google Drive: ${esc(trkStatus.google?.connected ? (trkStatus.google.email || 'Connected') : 'Not linked')}</span>
        </button>
      </div>

      <section class="section-block">
        <div class="section-header" style="flex-wrap:wrap">
          <h2>Tracked Lists (${allTracked.length})</h2>
          <div class="chip-group">
            ${[
              ['all', `All (${allTracked.length})`],
              ['active', 'Watching / Reading'],
              ['plan', 'Plan to'],
              ['completed', 'Completed'],
              ['on_hold', 'On Hold'],
              ['dropped', 'Dropped'],
            ].map(([k, lbl]) => `<button class="chip ${activeFilter === k ? 'active' : ''}" data-lib-filter="${k}" type="button">${esc(lbl)}</button>`).join('')}
          </div>
        </div>
        ${filteredTracked.length ? `
        <div class="tracked-grid">
          ${filteredTracked.map((t) => {
            const isAnime = String(t.mediaType || '').toLowerCase() === 'anime';
            const unit = isAnime ? 'Ep' : 'Ch';
            const sc = Math.round(Number(t.score || 0));
            const totalCount = Math.max(0, Number(t.totalCount || 0));
            const curProg = clampTrackedProgress(t.progress, totalCount);
            const atMax = totalCount > 0 && curProg >= totalCount;
            const opts = getTrackStatusOptions(t.mediaType);
            return `
              <div class="tracked-card" data-tracked-key="${esc(t.key)}">
                <img src="${esc(t.coverUrl || '/logo.png')}" alt="${esc(t.title)}" data-trk-open="${esc(t.key)}" loading="lazy">
                <div class="tracked-body">
                  <div class="tracked-title" data-trk-open="${esc(t.key)}">${esc(t.title || t.key)}</div>
                  <div style="font-size:11.5px;color:var(--text-muted);font-family:var(--font-mono)">
                    ${esc((t.mediaType || 'anime').toUpperCase())} · ${unit} ${curProg}${totalCount ? `/${totalCount}` : ''}${sc ? ` · ★ ${sc}` : ''}
                  </div>
                  <div class="tracked-controls">
                    <select class="select-pill" data-card-trk-status="${esc(t.key)}" aria-label="Status">
                      ${opts.map(([v, l]) => `<option value="${v}" ${t.status === v ? 'selected' : ''}>${esc(l)}</option>`).join('')}
                    </select>
                    <button class="btn btn-sm" data-card-trk-inc="${esc(t.key)}" type="button" ${atMax ? 'disabled' : ''} title="${atMax ? `At maximum (${curProg}/${totalCount})` : `Add 1 ${unit}`}">${atMax ? 'Max' : `+1 ${unit}`}</button>
                    <button class="btn btn-sm" data-lib-remove="${esc(t.key)}" data-lib-list="tracked" data-lib-title="${esc(t.title || 'item')}" type="button" title="Remove">✕</button>
                  </div>
                </div>
              </div>`;
          }).join('')}
        </div>` : `<div class="empty-state">No titles in this list yet. Watch or read any series, pick a status on its page, or click <strong>Trackers &amp; Sync</strong> to import from AniList / MyAnimeList.</div>`}
      </section>

      <section class="section-block">
        <div class="section-header">
          <h2>Downloaded for Offline Viewing (${downloads.length})</h2>
          <button class="btn btn-sm" type="button" id="goDownloadedBtn">Open Offline Tab →</button>
        </div>
        ${downloads.length
          ? renderDownloadsCards(downloads)
          : `<div class="empty-state">No local downloads yet. Click <strong>⬇ Download</strong> while watching any episode.</div>`}
      </section>

      <section class="section-block">
        <div class="section-header"><h2>Continue Watching &amp; Reading (${cont.length})</h2></div>
        ${cont.length
          ? `<div class="grid-catalog">${cont.map((c) => renderMediaCard(c, c.mediaType, { removableList: 'continue', isContinue: true })).join('')}</div>`
          : `<div class="empty-state">Start watching an anime or reading a manga/manhwa to populate history.</div>`}
      </section>

      <section class="section-block">
        <div class="section-header"><h2>Saved Bookmarks (${marks.length})</h2></div>
        ${marks.length
          ? `<div class="grid-catalog">${marks.map((b) => renderMediaCard(b, b.mediaType, { removableList: 'bookmark' })).join('')}</div>`
          : `<div class="empty-state">No bookmarks saved yet.</div>`}
      </section>
    `;
    bindMediaCardClicks(root);
    document.getElementById('openTrackersBtn')?.addEventListener('click', openTrackersModal);
    root.querySelectorAll('[data-open-trk-modal]').forEach((b) => b.addEventListener('click', openTrackersModal));
    document.getElementById('syncAllTrackersBtn')?.addEventListener('click', async (e) => {
      const btn = e.currentTarget;
      btn.disabled = true;
      btn.textContent = 'Syncing...';
      try {
        const res = await api('/api/trackers/sync', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ service: 'all' }),
        });
        state.trackers = res.status || state.trackers;
        state.library = res.library || state.library;
        toast(`Synced ${res.syncedCount || 0} entries from ${(res.syncedServices || []).join(', ') || 'accounts'}`);
        renderLibraryView();
      } catch (err) {
        toast(`Sync error: ${err.message}`);
        btn.disabled = false;
        btn.textContent = '↻ Sync All';
      }
    });
    root.querySelectorAll('[data-lib-filter]').forEach((btn) => {
      btn.addEventListener('click', () => {
        state.libraryFilter = btn.dataset.libFilter;
        renderLibraryView();
      });
    });
    root.querySelectorAll('[data-trk-open]').forEach((el) => {
      el.addEventListener('click', () => {
        const key = el.dataset.trkOpen;
        const t = (state.library.trackedItems || {})[key];
        if (!t) return;
        const isAnime = String(t.mediaType || '').toLowerCase() === 'anime';
        if (isAnime) {
          safeRun(() => openAnimeWatch({ kind: 'anime', anilistId: Number(t.anilistId || 0), title: t.title || '', episode: String(Math.max(1, Number(t.progress || 1))), coverUrl: t.coverUrl || '' }));
        } else if (t.mangadexId) {
          safeRun(() => openMangaDetail(t.mangadexId, { kind: t.mediaType, title: t.title }));
        } else {
          safeRun(() => runOmniSearch(t.title || '', t.mediaType || 'all'));
        }
      });
    });
    root.querySelectorAll('[data-card-trk-status]').forEach((sel) => {
      sel.addEventListener('change', async () => {
        const key = sel.dataset.cardTrkStatus;
        const cur = (state.library.trackedItems || {})[key];
        if (!cur) return;
        await saveTrackedEntry({ ...cur, status: sel.value || 'remove' });
        toast(sel.value ? `Updated status: ${formatTrackStatusLabel(sel.value, cur.mediaType)}` : 'Removed from tracked list');
        renderLibraryView();
      });
    });
    root.querySelectorAll('[data-card-trk-inc]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const key = btn.dataset.cardTrkInc;
        const cur = (state.library.trackedItems || {})[key];
        if (!cur) return;
        const tc = Math.max(0, Number(cur.totalCount || 0));
        const cp = clampTrackedProgress(cur.progress, tc);
        if (tc > 0 && cp >= tc) {
          toast(`Already at limit (${cp}/${tc})`);
          return;
        }
        const nextProg = clampTrackedProgress(Math.max(1, cp + 1), tc);
        const nextStatus = (tc && nextProg >= tc) ? 'completed' : cur.status;
        await saveTrackedEntry({ ...cur, progress: nextProg, status: nextStatus });
        toast(`Updated ${cur.title}: ${nextProg}`);
        renderLibraryView();
      });
    });
    root.querySelectorAll('[data-lib-remove]').forEach((btn) => {
      btn.addEventListener('click', async (e) => {
        e.stopPropagation();
        const key = btn.dataset.libRemove;
        const list = btn.dataset.libList || 'all';
        const title = btn.dataset.libTitle || 'item';
        state.library = await api('/api/library/remove', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ key, list }),
        });
        toast(`Removed "${title}" from Library`);
        renderLibraryView();
      });
    });
    bindDownloadCardActions(root, downloads, renderLibraryView);
    document.getElementById('goDownloadedBtn')?.addEventListener('click', () => navigate('downloaded'));
    document.getElementById('exportLibBtn')?.addEventListener('click', async () => {
      try {
        const res = await fetch('/api/library/export');
        const jsonText = await res.text();
        if (window.PsiAndroid?.exportJsonFile) {
          window.PsiAndroid.exportJsonFile('psi-library-backup.json', jsonText);
          toast('Library backup ready');
        } else {
          const blob = new Blob([jsonText], { type: 'application/json' });
          const url = URL.createObjectURL(blob);
          const a = document.createElement('a');
          a.href = url;
          a.download = `psi-library-backup-${new Date().toISOString().slice(0, 10)}.json`;
          document.body.appendChild(a);
          a.click();
          a.remove();
          setTimeout(() => URL.revokeObjectURL(url), 1500);
          toast('Exported library backup JSON');
        }
      } catch (err) {
        toast(`Export failed: ${err.message}`);
      }
    });
    const importInput = document.getElementById('importLibFile');
    document.getElementById('importLibBtn')?.addEventListener('click', () => importInput?.click());
    importInput?.addEventListener('change', async (e) => {
      const file = e.target.files?.[0];
      if (!file) return;
      try {
        const text = await file.text();
        const parsed = JSON.parse(text);
        const res = await api('/api/library/import', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ ...parsed, mode: 'merge' }),
        });
        state.library = res.library || state.library;
        toast(`Imported ${res.importedContinue || 0} continue & ${res.importedBookmarks || 0} bookmarks`);
        renderLibraryView();
      } catch (err) {
        toast(`Import failed: ${err.message}`);
      } finally {
        e.target.value = '';
      }
    });
    document.getElementById('clearHistBtn').addEventListener('click', async () => {
      state.library = await api('/api/library', { method: 'DELETE' });
      toast('Watch & reading history cleared');
      renderLibraryView();
    });
  }

  async function openTrackersModal() {
    const hdr = settingsDialog.querySelector('.modal-header');
    if (hdr) {
      const eb = hdr.querySelector('.eyebrow');
      const h2 = hdr.querySelector('h2');
      if (eb) eb.textContent = 'AniList · MyAnimeList · Google';
      if (h2) h2.textContent = 'Trackers & Cloud Sync';
    }
    state.trackers = await api('/api/trackers/status').catch(() => state.trackers || {});
    const t = state.trackers || {};
    const al = t.anilist || {};
    const mal = t.mal || {};
    const gg = t.google || {};
    const origin = window.location.origin;

    settingsModalBody.innerHTML = `
      <div class="tracker-connect-grid">
        <div class="tracker-connect-card">
          <h3>
            <span>AniList Sync</span>
            <span class="tracker-pill-tag ${al.connected ? 'linked' : ''}">${esc(al.connected ? (al.username || 'Connected') : 'Disconnected')}</span>
          </h3>
          <div style="font-size:12px;color:var(--text-muted);line-height:1.45">
            Two-way anime &amp; manga tracking via GraphQL. Enter an AniList OAuth Access Token (or open AniList implicit grant with your Client ID).
          </div>
          <div class="btn-row">
            <input id="alClientIdInput" style="flex:1;min-width:120px" placeholder="Optional AniList Client ID" value="">
            <button class="btn btn-sm" id="alAuthLaunchBtn" type="button">Authorize AniList</button>
          </div>
          <input id="alTokenInput" placeholder="Paste AniList Access Token or #access_token=... URL">
          <div class="btn-row">
            <button class="btn btn-sm btn-primary" id="alConnectBtn" type="button">Connect AniList</button>
            ${al.connected ? `<button class="btn btn-sm" id="alSyncBtn" type="button">↻ Sync Lists</button>` : ''}
            ${al.connected ? `<button class="btn btn-sm" id="alDiscBtn" type="button">Disconnect</button>` : ''}
          </div>
        </div>

        <div class="tracker-connect-card">
          <h3>
            <span>MyAnimeList (PKCE v2)</span>
            <span class="tracker-pill-tag ${mal.connected ? 'linked' : ''}">${esc(mal.connected ? (mal.username || 'Connected') : 'Disconnected')}</span>
          </h3>
          <div style="font-size:12px;color:var(--text-muted);line-height:1.45">
            Register an app on myanimelist.net/apiconfig (Redirect URI: <code>${esc(origin)}/api/trackers/mal/callback</code>) or paste a valid Bearer token.
          </div>
          <div class="btn-row">
            <input id="malClientIdInput" style="flex:1;min-width:120px" placeholder="MAL Client ID" value="${esc(mal.clientId || '')}">
            <button class="btn btn-sm" id="malPkceBtn" type="button">Start PKCE Sign-In</button>
          </div>
          <input id="malTokenOrCodeInput" placeholder="Paste Bearer Token or redirected ?code=... URL (for Android/manual)">
          <div class="btn-row">
            <button class="btn btn-sm btn-primary" id="malConnectBtn" type="button">Connect MAL</button>
            ${mal.connected ? `<button class="btn btn-sm" id="malSyncBtn" type="button">↻ Sync Lists</button>` : ''}
            ${mal.connected ? `<button class="btn btn-sm" id="malDiscBtn" type="button">Disconnect</button>` : ''}
          </div>
        </div>

        <div class="tracker-connect-card">
          <h3>
            <span>Google Account / Drive Cloud Sync</span>
            <span class="tracker-pill-tag ${gg.connected ? 'linked' : ''}">${esc(gg.connected ? (gg.email || 'Connected') : 'Disconnected')}</span>
          </h3>
          <div style="font-size:12px;color:var(--text-muted);line-height:1.45">
            Back up &amp; sync your full Psi library to Google Drive AppData using a Google OAuth token (<code>drive.appdata</code>), or use <strong>Export / Import JSON</strong> in Library to save directly to Drive on Android.
          </div>
          <input id="ggTokenInput" placeholder="Paste Google OAuth Access Token (drive.appdata + userinfo.email)">
          <div class="btn-row">
            <button class="btn btn-sm btn-primary" id="ggConnectBtn" type="button">Connect Google</button>
            ${gg.connected ? `<button class="btn btn-sm" id="ggSyncBtn" type="button">☁ Sync Drive Now</button>` : ''}
            ${gg.connected ? `<button class="btn btn-sm" id="ggDiscBtn" type="button">Disconnect</button>` : ''}
          </div>
        </div>
      </div>
    `;

    document.getElementById('alAuthLaunchBtn').addEventListener('click', () => {
      const cid = document.getElementById('alClientIdInput').value.trim();
      if (!cid) { toast('Enter your AniList Client ID first'); return; }
      window.open(`https://anilist.co/api/v2/oauth/authorize?client_id=${encodeURIComponent(cid)}&response_type=token`, '_blank', 'noopener,noreferrer');
    });
    document.getElementById('alConnectBtn').addEventListener('click', async () => {
      const token = document.getElementById('alTokenInput').value.trim();
      if (!token) { toast('Paste an AniList access token first'); return; }
      try {
        state.trackers = await api('/api/trackers/connect', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ service: 'anilist', token }),
        });
        toast(`Connected AniList: ${state.trackers.anilist?.username}`);
        await openTrackersModal();
        if (state.route === 'library') renderLibraryView();
      } catch (err) { toast(`AniList error: ${err.message}`); }
    });
    document.getElementById('alSyncBtn')?.addEventListener('click', async (e) => {
      e.currentTarget.disabled = true;
      try {
        const res = await api('/api/trackers/sync', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ service: 'anilist' }),
        });
        state.library = res.library || state.library;
        toast(`Synced ${res.syncedCount || 0} AniList entries`);
        if (state.route === 'library') renderLibraryView();
      } catch (err) { toast(`Sync error: ${err.message}`); }
    });
    document.getElementById('alDiscBtn')?.addEventListener('click', async () => {
      state.trackers = await api('/api/trackers/disconnect', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ service: 'anilist' }),
      });
      toast('Disconnected AniList');
      await openTrackersModal();
      if (state.route === 'library') renderLibraryView();
    });

    document.getElementById('malPkceBtn').addEventListener('click', async () => {
      const cid = document.getElementById('malClientIdInput').value.trim();
      if (!cid) { toast('Enter your MAL Client ID first'); return; }
      try {
        const res = await api('/api/trackers/connect', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ service: 'mal', action: 'start-pkce', clientId: cid, redirectUri: `${origin}/api/trackers/mal/callback` }),
        });
        if (res.authUrl) window.open(res.authUrl, '_blank', 'noopener,noreferrer');
      } catch (err) { toast(`MAL PKCE error: ${err.message}`); }
    });
    document.getElementById('malConnectBtn').addEventListener('click', async () => {
      const raw = document.getElementById('malTokenOrCodeInput').value.trim();
      if (!raw) { toast('Paste MAL authorization code URL or Bearer token'); return; }
      try {
        const payload = raw.includes('code=')
          ? { service: 'mal', code: raw, redirectUri: `${origin}/api/trackers/mal/callback` }
          : { service: 'mal', token: raw };
        state.trackers = await api('/api/trackers/connect', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(payload),
        });
        toast(`Connected MAL: ${state.trackers.mal?.username}`);
        await openTrackersModal();
        if (state.route === 'library') renderLibraryView();
      } catch (err) { toast(`MAL error: ${err.message}`); }
    });
    document.getElementById('malSyncBtn')?.addEventListener('click', async (e) => {
      e.currentTarget.disabled = true;
      try {
        const res = await api('/api/trackers/sync', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ service: 'mal' }),
        });
        state.library = res.library || state.library;
        toast(`Synced ${res.syncedCount || 0} MyAnimeList entries`);
        if (state.route === 'library') renderLibraryView();
      } catch (err) { toast(`MAL sync error: ${err.message}`); }
    });
    document.getElementById('malDiscBtn')?.addEventListener('click', async () => {
      state.trackers = await api('/api/trackers/disconnect', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ service: 'mal' }),
      });
      toast('Disconnected MyAnimeList');
      await openTrackersModal();
      if (state.route === 'library') renderLibraryView();
    });

    document.getElementById('ggConnectBtn').addEventListener('click', async () => {
      const token = document.getElementById('ggTokenInput').value.trim();
      if (!token) { toast('Paste a Google OAuth Access Token first'); return; }
      try {
        state.trackers = await api('/api/trackers/connect', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ service: 'google', token }),
        });
        toast(`Connected Google: ${state.trackers.google?.email}`);
        await openTrackersModal();
        if (state.route === 'library') renderLibraryView();
      } catch (err) { toast(`Google auth error: ${err.message}`); }
    });
    document.getElementById('ggSyncBtn')?.addEventListener('click', async (e) => {
      e.currentTarget.disabled = true;
      try {
        const res = await api('/api/trackers/sync', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ service: 'google', mode: 'sync' }),
        });
        state.library = res.library || state.library;
        toast('Synced library backup with Google Drive');
        if (state.route === 'library') renderLibraryView();
      } catch (err) { toast(`Drive sync error: ${err.message}`); }
    });
    document.getElementById('ggDiscBtn')?.addEventListener('click', async () => {
      state.trackers = await api('/api/trackers/disconnect', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ service: 'google' }),
      });
      toast('Disconnected Google');
      await openTrackersModal();
      if (state.route === 'library') renderLibraryView();
    });

    if (!settingsDialog.open) settingsDialog.showModal();
  }

  // ---------- Psi Settings Modal ----------
  async function openSettingsModal() {
    const hdr = settingsDialog.querySelector('.modal-header');
    if (hdr) {
      const eb = hdr.querySelector('.eyebrow');
      const h2 = hdr.querySelector('h2');
      if (eb) eb.textContent = 'Playback & Reader';
      if (h2) h2.textContent = 'Psi Settings';
    }
    await refreshSystemAndLibrary();
    const s = state.system || {};
    const c = s.config || {};
    const linked = getConnectedTrackerNames();
    settingsModalBody.innerHTML = `
      <form id="settingsConfigForm">
        <div class="form-grid">
          <div class="field">
            <label>Default Stream Quality</label>
            <select name="defaultQuality">
              ${['best', '1080p', '720p', '480p', 'worst'].map((q) => `<option value="${q}" ${c.defaultQuality === q ? 'selected' : ''}>${q === 'best' ? 'Best Available' : q}</option>`).join('')}
            </select>
          </div>
          <div class="field">
            <label>Default Audio Track</label>
            <select name="defaultAudio">
              <option value="sub" ${c.defaultAudio === 'sub' ? 'selected' : ''}>Subtitled</option>
              <option value="dub" ${c.defaultAudio === 'dub' ? 'selected' : ''}>Dubbed</option>
            </select>
          </div>
          <div class="field">
            <label>Comic Reader Mode</label>
            <select name="readerMode">
              <option value="auto" ${c.readerMode === 'auto' ? 'selected' : ''}>Auto (Long-Strip / Paged)</option>
              <option value="strip" ${c.readerMode === 'strip' ? 'selected' : ''}>Always Long-Strip</option>
              <option value="single" ${c.readerMode === 'single' ? 'selected' : ''}>Always Single Page</option>
            </select>
          </div>
          <div class="field">
            <label>Image Compression (Data Saver)</label>
            <select name="dataSaver">
              <option value="false" ${!c.dataSaver ? 'selected' : ''}>High Quality (Original)</option>
              <option value="true" ${c.dataSaver ? 'selected' : ''}>Data Saver (Faster on Mobile)</option>
            </select>
          </div>
        </div>
        <div class="btn-row" style="justify-content:space-between;margin-top:16px">
          <button class="btn btn-sm" id="settingsTrackersBtn" type="button">
            🔗 Trackers (${linked.length ? esc(linked.join(' · ')) : 'AniList / MAL / Google'})
          </button>
          <button class="btn btn-primary" type="submit">Save Preferences</button>
        </div>
      </form>
    `;
    document.getElementById('settingsTrackersBtn').addEventListener('click', openTrackersModal);

    document.getElementById('settingsConfigForm').addEventListener('submit', async (e) => {
      e.preventDefault();
      const fd = new FormData(e.target);
      const raw = Object.fromEntries(fd.entries());
      const payload = {
        ...raw,
        dataSaver: raw.dataSaver === 'true',
      };
      const res = await api('/api/system/config', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      state.system = res;
      state.watch.quality = res.config.defaultQuality;
      state.watch.mode = res.config.defaultAudio;
      state.reader.dataSaver = Boolean(res.config.dataSaver);
      updateEngineBadge();
      settingsDialog.close();
      toast('Saved Psi preferences');
    });

    settingsDialog.showModal();
  }

  // ---------- Routing & Global Events ----------
  async function safeRun(fn) {
    try {
      await fn();
    } catch (err) {
      const rawMsg = err?.message || String(err);
      const isNet = /UnknownHost|ConnectException|SocketTimeout|Failed to fetch|NetworkError/i.test(rawMsg);
      root.innerHTML = `
        <div class="empty-state">
          <h3>${isNet ? 'Connection Unavailable' : 'Unable to Load'}</h3>
          <p>${isNet ? 'Check your internet connection and try again, or watch your saved offline episodes.' : esc(rawMsg)}</p>
          <div class="btn-row" style="justify-content:center;margin-top:12px">
            <button class="btn btn-sm btn-primary" id="errRetryBtn" type="button">↻ Retry</button>
            <button class="btn btn-sm" id="errOfflineBtn" type="button">Offline Downloads</button>
          </div>
        </div>
      `;
      document.getElementById('errRetryBtn')?.addEventListener('click', () => safeRun(fn));
      document.getElementById('errOfflineBtn')?.addEventListener('click', () => navigate('downloaded'));
    }
  }

  function navigate(route) {
    if (state.route === 'watch' || state.route === 'reader') {
      flushActiveProgress(true);
    }
    state.routeSeq++;
    if (route === 'home') safeRun(() => renderHome());
    else if (route === 'anime') safeRun(() => renderAnimeCatalog());
    else if (route === 'manhwa') safeRun(() => renderMangaCatalog('manhwa'));
    else if (route === 'manga') safeRun(() => renderMangaCatalog('manga'));
    else if (route === 'schedule') safeRun(() => renderScheduleView(''));
    else if (route === 'downloaded') safeRun(() => renderDownloadedView());
    else if (route === 'library') safeRun(() => renderLibraryView());
  }

  function applyTheme(theme) {
    state.theme = theme === 'yotsuba-light' ? 'yotsuba-light' : 'yotsuba-dark';
    document.documentElement.setAttribute('data-theme', state.theme);
    localStorage.setItem('psi_theme', state.theme);
    const lbl = document.getElementById('themeToggleLabel');
    const icon = document.getElementById('themeIcon');
    if (icon) icon.textContent = state.theme === 'yotsuba-light' ? '☾' : '☀';
    if (lbl) lbl.textContent = 'Yotsuba';
  }

  document.getElementById('themeToggleBtn')?.addEventListener('click', () => {
    applyTheme(state.theme === 'yotsuba-light' ? 'yotsuba-dark' : 'yotsuba-light');
  });

  mainNav?.querySelectorAll('.nav-pill').forEach((btn) => {
    btn.addEventListener('click', () => navigate(btn.dataset.route));
  });
  mobileNav?.querySelectorAll('.mb-nav-btn').forEach((btn) => {
    btn.addEventListener('click', () => navigate(btn.dataset.route));
  });
  document.getElementById('mobileScheduleBtn')?.addEventListener('click', () => navigate('schedule'));
  document.getElementById('brandBtn').addEventListener('click', () => navigate('home'));

  // ---------- Live Search Suggestions ----------
  const suggestClientCache = new Map();
  let suggestDebounceTimer = null;
  let suggestAbort = null;
  let suggestFocusIdx = -1;
  let lastSuggestItems = [];

  function hideSuggestions() {
    if (searchSuggestions) searchSuggestions.hidden = true;
    suggestFocusIdx = -1;
  }

  function renderSuggestions(items, q, loading = false) {
    if (!searchSuggestions) return;
    if (loading) {
      searchSuggestions.innerHTML = `<div class="suggest-status">Finding matches for "${esc(q)}"...</div>`;
      searchSuggestions.hidden = false;
      return;
    }
    lastSuggestItems = items || [];
    suggestFocusIdx = -1;
    if (!lastSuggestItems.length) {
      searchSuggestions.innerHTML = `
        <div class="suggest-status">No instant matches for "${esc(q)}". Press Enter to search all catalogs.</div>
      `;
      searchSuggestions.hidden = false;
      return;
    }
    searchSuggestions.innerHTML = lastSuggestItems.map((it, idx) => {
      const kind = (it.mediaType || (it.episodeCount || it.episodes ? 'anime' : 'manhwa')).toLowerCase();
      const score = it.averageScore ? `★ ${(it.averageScore / 10).toFixed(1)}` : '';
      const sub = kind === 'anime'
        ? (it.episodeCount ? `${it.episodeCount} eps` : (it.format || 'Anime'))
        : (it.lastChapter ? `Ch. ${it.lastChapter}` : (it.seasonYear ? `${it.seasonYear}` : 'Series'));
      return `
        <button class="suggest-item" type="button" data-suggest-idx="${idx}" role="option">
          ${it.coverUrl ? `<img class="suggest-thumb" src="${esc(it.coverUrl)}" alt="" loading="lazy">` : '<div class="suggest-thumb"></div>'}
          <div class="suggest-info">
            <div class="suggest-title">${esc(it.title)}</div>
            <div class="suggest-meta">
              <span class="suggest-badge ${esc(kind)}">${esc(kind)}</span>
              ${sub ? `<span>${esc(sub)}</span>` : ''}
              ${score ? `<span>${esc(score)}</span>` : ''}
            </div>
          </div>
        </button>
      `;
    }).join('') + `
      <button class="suggest-footer" type="button" id="suggestSeeAllBtn">
        Search all results for "${esc(q)}" →
      </button>
    `;
    searchSuggestions.hidden = false;

    searchSuggestions.querySelectorAll('[data-suggest-idx]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const picked = lastSuggestItems[Number(btn.dataset.suggestIdx)];
        hideSuggestions();
        if (!picked) return;
        const kind = (picked.mediaType || 'manhwa').toLowerCase();
        if (kind === 'anime') {
          safeRun(() => openAnimeWatch({
            miruroId: picked.miruroId || '',
            anilistId: picked.anilistId || 0,
            title: picked.title || '',
            searchIndex: picked.searchIndex || 1,
            coverUrl: picked.coverUrl || '',
          }));
        } else {
          safeRun(() => openMangaDetail(picked.mangadexId || '', {
            mangadexId: picked.mangadexId || '',
            anilistId: picked.anilistId || 0,
            title: picked.title || '',
            coverUrl: picked.coverUrl || '',
          }));
        }
      });
    });
    document.getElementById('suggestSeeAllBtn')?.addEventListener('click', () => {
      hideSuggestions();
      safeRun(() => runOmniSearch(q, searchScope.value));
    });
  }

  async function fetchLiveSuggestions() {
    const q = (omniInput.value || '').trim();
    if (q.length < 2) {
      hideSuggestions();
      return;
    }
    const scope = searchScope.value || 'all';
    const src = state.mangaSource || 'atsu';
    const cKey = `${scope}|${src}|${q.toLowerCase()}`;
    if (suggestClientCache.has(cKey)) {
      renderSuggestions(suggestClientCache.get(cKey), q, false);
      return;
    }
    if (suggestAbort) suggestAbort.abort();
    suggestAbort = new AbortController();
    renderSuggestions([], q, true);
    try {
      const res = await fetch(
        `/api/search/suggest?q=${encodeURIComponent(q)}&scope=${encodeURIComponent(scope)}&source=${encodeURIComponent(src)}`,
        { signal: suggestAbort.signal }
      );
      if (!res.ok) return;
      const data = await res.json();
      if ((omniInput.value || '').trim() !== q) return;
      const items = data.items || [];
      suggestClientCache.set(cKey, items);
      renderSuggestions(items, q, false);
    } catch (err) {
      if (err?.name !== 'AbortError') hideSuggestions();
    }
  }

  function scheduleSuggestions() {
    clearTimeout(suggestDebounceTimer);
    const q = (omniInput.value || '').trim();
    if (q.length < 2) {
      hideSuggestions();
      return;
    }
    suggestDebounceTimer = setTimeout(fetchLiveSuggestions, 210);
  }

  omniInput.addEventListener('input', scheduleSuggestions);
  omniInput.addEventListener('focus', () => {
    if ((omniInput.value || '').trim().length >= 2) fetchLiveSuggestions();
  });
  omniInput.addEventListener('keydown', (e) => {
    if (searchSuggestions.hidden) return;
    const rows = [...searchSuggestions.querySelectorAll('.suggest-item')];
    if (e.key === 'ArrowDown' && rows.length) {
      e.preventDefault();
      suggestFocusIdx = (suggestFocusIdx + 1) % rows.length;
      rows.forEach((r, i) => r.classList.toggle('is-focused', i === suggestFocusIdx));
    } else if (e.key === 'ArrowUp' && rows.length) {
      e.preventDefault();
      suggestFocusIdx = (suggestFocusIdx - 1 + rows.length) % rows.length;
      rows.forEach((r, i) => r.classList.toggle('is-focused', i === suggestFocusIdx));
    } else if (e.key === 'Enter' && suggestFocusIdx >= 0 && rows[suggestFocusIdx]) {
      e.preventDefault();
      rows[suggestFocusIdx].click();
    } else if (e.key === 'Escape') {
      hideSuggestions();
    }
  });
  searchScope.addEventListener('change', () => {
    if ((omniInput.value || '').trim().length >= 2) fetchLiveSuggestions();
  });
  document.addEventListener('click', (e) => {
    if (searchWrap && !searchWrap.contains(e.target)) hideSuggestions();
  });

  omniForm.addEventListener('submit', (e) => {
    e.preventDefault();
    hideSuggestions();
    safeRun(() => runOmniSearch(omniInput.value, searchScope.value));
  });
  document.getElementById('openSettingsBtn').addEventListener('click', openSettingsModal);
  document.getElementById('closeSettingsBtn').addEventListener('click', () => settingsDialog.close());
  document.getElementById('closeReaderChaptersBtn').addEventListener('click', () => readerChaptersDialog.close());
  document.getElementById('closeReaderSettingsBtn').addEventListener('click', () => readerSettingsDialog.close());
  window.addEventListener('scroll', () => {
    if (state.route === 'reader') {
      updateReaderProgressBar();
      if (!state.reader.restorePending && state.reader.mode === 'strip') {
        clearTimeout(readerSaveTimer);
        readerSaveTimer = setTimeout(() => {
          if (state.route === 'reader' && Math.abs((window.scrollY || 0) - state.reader.lastSavedScrollY) >= 80) {
            state.reader.lastSavedScrollY = window.scrollY || 0;
            flushActiveProgress(false);
          }
        }, 1600);
      }
    }
  }, { passive: true });

  window.__psiFlushProgress = () => flushActiveProgress(true);
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'hidden') {
      flushActiveProgress(true);
    }
  });
  window.addEventListener('pagehide', () => flushActiveProgress(true));

  document.addEventListener('keydown', (e) => {
    const tag = document.activeElement?.tagName;
    if (tag === 'INPUT' || tag === 'SELECT' || tag === 'TEXTAREA') return;

    if (state.route === 'watch') {
      const video = document.getElementById('animeVideo');
      if (!video) return;
      if (e.key === ' ') { e.preventDefault(); video.paused ? video.play() : video.pause(); }
      else if (e.key === 'ArrowRight') video.currentTime += 10;
      else if (e.key === 'ArrowLeft') video.currentTime = Math.max(0, video.currentTime - 10);
      else if (e.key.toLowerCase() === 'n') stepEpisode(1);
      else if (e.key.toLowerCase() === 'f') video.requestFullscreen?.().catch(() => {});
    } else if (state.route === 'reader') {
      if (e.key === 'ArrowRight' || e.key.toLowerCase() === 'j') {
        if (state.reader.mode === 'strip') stepChapter(1);
        else stepReaderPage(state.reader.rtl ? -1 : 1);
      } else if (e.key === 'ArrowLeft' || e.key.toLowerCase() === 'k') {
        if (state.reader.mode === 'strip') stepChapter(-1);
        else stepReaderPage(state.reader.rtl ? 1 : -1);
      } else if (e.key.toLowerCase() === 'h') {
        state.reader.hudVisible = !state.reader.hudVisible;
        document.getElementById('readerHud')?.classList.toggle('is-hidden', !state.reader.hudVisible);
      } else if (e.key.toLowerCase() === 'p' || (e.key === ' ' && state.reader.mode === 'strip')) {
        e.preventDefault();
        toggleAutoScroll();
      }
    }
  });

  window.__psiHandleBack = () => {
    const chDlg = document.getElementById('readerChaptersDialog');
    if (chDlg?.open) { chDlg.close(); return true; }
    const rsDlg = document.getElementById('readerSettingsDialog');
    if (rsDlg?.open) { rsDlg.close(); return true; }
    if (settingsDialog?.open) { settingsDialog.close(); return true; }
    if (searchSuggestions && !searchSuggestions.hidden) { hideSuggestions(); return true; }
    if (state.route === 'reader') {
      flushActiveProgress(true);
      safeRun(() => renderMangaDetailView({}));
      return true;
    }
    if (state.route !== 'home') {
      navigate('home');
      return true;
    }
    return false;
  };

  window.__psiOnAppResume = () => {
    if (state.route === 'home' && state.homeData?.offline) {
      renderHome(true).catch(() => {});
    }
  };
  window.addEventListener('online', () => {
    if (state.route === 'home' && state.homeData?.offline) {
      renderHome(true).catch(() => {});
    }
  });

  (async function init() {
    applyTheme(state.theme);
    try {
      const hash = window.location.hash || '';
      if (hash.includes('access_token=')) {
        const hp = new URLSearchParams(hash.replace(/^#/, ''));
        const alTok = hp.get('access_token');
        if (alTok) {
          history.replaceState(null, '', window.location.pathname + window.location.search);
          api('/api/trackers/connect', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ service: 'anilist', token: alTok }),
          }).then((st) => {
            state.trackers = st;
            toast(`Connected AniList: ${st.anilist?.username || 'OK'}`);
          }).catch(() => {});
        }
      }
      refreshSystemAndLibrary().catch(() => {});
      await renderHome();
    } catch (err) {
      root.innerHTML = `<div class="empty-state"><h3>Startup Error</h3><p>${esc(err.message)}</p></div>`;
    }
  })();
})();
