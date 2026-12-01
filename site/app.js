/* Buildless, local-only demos. The release lookup is the page's only API request. */
const $ = (selector) => document.querySelector(selector);
const $$ = (selector) => [...document.querySelectorAll(selector)];
const repo = 'https://github.com/ZGMFX01A/OrigRead';
const releasesUrl = `${repo}/releases/latest`;
const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)');
const siteRoot = new URL('./', $('script[src$="app.js"]').src);
const seo = JSON.parse($('#site-seo').textContent);
// Pin resources before an in-place language switch changes the document URL.
$$('img[src]').forEach((node) => { node.src = new URL(node.getAttribute('src'), location.href).href; });
$$('link[rel="icon"], link[rel="stylesheet"]').forEach((node) => { node.href = new URL(node.getAttribute('href'), location.href).href; });

function readPreference(key) {
  try { return localStorage.getItem(`origread-${key}`); } catch { return null; }
}

function savePreference(key, value) {
  try { localStorage.setItem(`origread-${key}`, value); } catch { /* Private browsing can disable storage. */ }
}

const requestedLanguage = new URLSearchParams(location.search).get('lang');
let language = requestedLanguage === 'en' || requestedLanguage === 'zh-CN'
  ? requestedLanguage
  : document.documentElement.lang;
let phoneMode = false;
let heroView = 'demo';
let galleryIndex = 0;
let lightboxIndex = 0;
let aiEnabled = false;
let sourceType = 'blog';
let discoveryRun = 0;
let release = null;
let releaseState = 'loading';
let currentCitation = null;

const text = (zh, en) => language === 'en' ? en : zh;
const shots = [
  { file: 'source-discovery.png', zh: '发现来源', en: 'Discover sources', zhDescription: '在内置源目录里，寻找下一个值得关注的声音。', enDescription: 'Find the next voice worth following in the built-in source directory.' },
  { file: 'reading.png', zh: '沉浸阅读', en: 'Full-text reader', zhDescription: '留白、全文与清晰排版，把注意力交还给文章。', enDescription: 'Full articles, considered spacing and a clear hierarchy put the text first.' },
  { file: 'x-assistant.png', zh: 'AI 问答', en: 'AI conversations', zhDescription: '带着文章提问，沿着引用核对，再继续你的思考。', enDescription: 'Ask with the article attached, follow the evidence, and keep thinking.' },
  { file: 'reading-ai-placeholder.jpg', zh: '平板大屏', en: 'Tablet reading', zhDescription: '原文与回答并排，来回核对不必离开阅读现场。', enDescription: 'Keep the article and answer side by side, with context always in view.' },
];

function shotUrl(index) {
  return new URL(`assets/${language === 'en' ? 'en-US' : 'zh-CN'}/${shots[index].file}`, siteRoot).href;
}

function languageUrl(nextLanguage) {
  const url = new URL(nextLanguage === 'en' ? 'en/' : './', siteRoot);
  url.search = location.search;
  url.searchParams.delete('lang');
  url.hash = location.hash;
  return url;
}

function updateSeo() {
  const info = seo[language];
  document.title = info.title;
  $('meta[name="description"]').content = info.description;
  $('link[rel="canonical"]').href = info.url;
  for (const [property, key] of Object.entries({
    title: 'title', description: 'description', url: 'url', locale: 'locale',
    'locale:alternate': 'alternateLocale', image: 'image', 'image:secure_url': 'image', 'image:alt': 'imageAlt',
  })) {
    $(`meta[property="og:${property}"]`).content = info[key];
  }
  for (const [name, key] of Object.entries({ title: 'title', description: 'description', image: 'image', 'image:alt': 'imageAlt' })) {
    $(`meta[name="twitter:${name}"]`).content = info[key];
  }
}

function pressedGroup(selector, key, value) {
  $$(selector).forEach((button) => button.setAttribute('aria-pressed', String(button.dataset[key] === String(value))));
}

function setColor(color) {
  document.documentElement.dataset.color = color;
  pressedGroup('.swatch', 'color', color);
  savePreference('color', color);
}

function setTheme(theme) {
  document.documentElement.dataset.theme = theme;
  const dark = theme === 'dark';
  $('#theme').setAttribute('aria-pressed', String(dark));
  $('#theme').setAttribute('aria-label', dark ? text('切换浅色模式', 'Switch to light mode') : text('切换深色模式', 'Switch to dark mode'));
  $('#theme use').setAttribute('href', dark ? '#i-sun' : '#i-moon');
  $('meta[name="theme-color"]').content = dark ? '#171b18' : '#f7f8f2';
}

function setPanel(panel) {
  $('.reading-layout').dataset.panel = panel;
  pressedGroup('.mobile-panel-tabs [data-panel]', 'panel', panel);
}

function updateViewLabel() {
  const adaptiveColumn = !phoneMode && $('#citation-device').clientWidth <= 600;
  $('#view-label').textContent = phoneMode
    ? text('手机单栏', 'Phone view')
    : adaptiveColumn ? text('自适应单栏', 'Adaptive view') : text('平板分屏', 'Tablet view');
}

function updateCitationStatus() {
  if (!currentCitation) {
    $('#citation-status').textContent = text('点击回答中的 [1] / [2]，再试试原文旁的标记。', 'Click [1] or [2] in an answer. Then try the markers beside the original.');
    return;
  }
  const { id, forward } = currentCitation;
  $('#citation-status').textContent = forward
    ? text(`来自原文第 ${id === '1' ? 2 : 4} 段 · 点击原文旁 [${id}] 可返回回答。`, `Original paragraph ${id === '1' ? 2 : 4} · Click its [${id}] marker to return to the answer.`)
    : text(`已返回引用 [${id}] 的回答段落 · 原文始终在手边。`, `Returned to the answer citing [${id}] · The source stays within reach.`);
}

function navigateCitation(button) {
  const id = button.dataset.cite;
  const forward = button.dataset.direction === 'forward';
  const target = $(forward ? `#source-${id === '1' ? 2 : 4}` : `#answer-${id}`);
  currentCitation = { id, forward };
  setPanel(forward ? 'article' : 'assistant');
  $$('.is-highlighted').forEach((node) => node.classList.remove('is-highlighted'));
  target.classList.add('is-highlighted');
  // Scroll the reading pane, not the visitor's page. The same path works in single-column mode.
  requestAnimationFrame(() => {
    const pane = target.closest('.pane-scroll');
    const top = target.getBoundingClientRect().top - pane.getBoundingClientRect().top + pane.scrollTop - 18;
    pane.scrollTo({ top, behavior: reducedMotion.matches ? 'instant' : 'smooth' });
    target.focus({ preventScroll: true });
  });
  updateCitationStatus();
}

function updateHero() {
  const demo = heroView === 'demo';
  $('#demo-stage').hidden = !demo;
  $('#hero-photo').hidden = demo;
  pressedGroup('[data-hero]', 'hero', heroView);
  if (demo) return;
  const tablet = heroView === 'tablet';
  const index = tablet ? 3 : 1;
  $('#hero-photo').classList.toggle('is-tablet', tablet);
  const image = $('#hero-photo-image');
  image.src = shotUrl(index);
  image.width = tablet ? 3392 : 1282;
  image.height = tablet ? 2400 : 2681;
  image.alt = text(`原读${shots[index].zh}实机截图`, `OrigRead ${shots[index].en} screenshot`);
  $('#hero-photo-title').textContent = tablet ? text('展开屏幕，也展开思路。', 'More room for your thoughts.') : text('把阅读，放回中心。', 'Put the reading first.');
  $('#hero-photo-description').textContent = text(shots[index].zhDescription, shots[index].enDescription);
}

function updateGallery() {
  const shot = shots[galleryIndex];
  const image = $('#gallery-image');
  image.src = shotUrl(galleryIndex);
  image.width = galleryIndex === 3 ? 3392 : 1282;
  image.height = galleryIndex === 3 ? 2400 : 2681;
  image.alt = text(`原读${shot.zh}实机截图`, `OrigRead ${shot.en} screenshot`);
  $('#gallery-description').textContent = text(shot.zhDescription, shot.enDescription);
  $('#gallery-open').classList.toggle('is-tablet', galleryIndex === 3);
  pressedGroup('[data-shot]', 'shot', galleryIndex);
}

function updateLightbox() {
  const shot = shots[lightboxIndex];
  $('#lightbox-image').src = shotUrl(lightboxIndex);
  $('#lightbox-image').alt = text(`原读${shot.zh}实机截图`, `OrigRead ${shot.en} screenshot`);
  $('#lightbox-caption').textContent = `OrigRead · ${text(shot.zh, shot.en)}`;
}

function openLightbox(index) {
  lightboxIndex = index;
  updateLightbox();
  $('#lightbox').showModal();
  document.body.style.overflow = 'hidden';
}

function updateAi() {
  $('#ai-toggle').setAttribute('aria-checked', String(aiEnabled));
  $('#ai-visual').classList.toggle('enabled', aiEnabled);
  $('.ai-state-icon use').setAttribute('href', aiEnabled ? '#i-spark' : '#i-book');
  $('#ai-title').textContent = aiEnabled ? text('按你的方式，多想一步。', 'Take your thinking further.') : text('只管阅读。', 'Just read.');
  $('#ai-description').textContent = aiEnabled
    ? text('选择云端、自托管或本地模型服务，让总结、划词提问和多篇对比接上阅读。', 'Choose a cloud, self-hosted or local model service for summaries, selection questions and multi-article comparisons.')
    : text('订阅、全文阅读和常规解析，无需配置 AI。', 'Feeds, full-text reading and routine parsing work without any AI setup.');
  $('#ai-chips').hidden = !aiEnabled;
}

const discoveryScenarios = {
  blog: { url: 'journal.example/blog', steps: ['rss', 'json', 'hub', 'html', 'dynamic'], match: 'rss', method: 'RSS / Atom', zh: ['留一段时间，给真正想读的', '在慢阅读中找回自己的节奏'], en: ['Make time for what matters', 'Finding your pace in slow reading'] },
  website: { url: 'essays.example/notes', steps: ['rss', 'json', 'hub', 'html', 'dynamic'], match: 'html', method: 'Website Rule', zh: ['一座城市里的独立书店', '从一次散步开始的观察'], en: ['An independent bookshop in the city', 'Observations from a long walk'] },
  json: { url: 'journal.example/wp-json/wp/v2/posts', steps: ['json', 'rss', 'hub', 'html', 'dynamic'], match: 'json', method: 'JSON / API', zh: ['公开文章接口里的新故事', '把零散灵感，写成一篇文章'], en: ['New stories from a public article API', 'From scattered ideas to an essay'] },
  dynamic: { url: 'stories.example/explore', steps: ['rss', 'json', 'hub', 'html', 'dynamic'], match: 'dynamic', method: 'Browser rendering', zh: ['页面加载后，故事才刚开始', '给好奇心多一次机会'], en: ['A story that appears after the page loads', 'Give curiosity another chance'] },
};

function showDiscoveryResult(scenario) {
  const result = $('#discovery-result');
  result.replaceChildren();
  const title = document.createElement('div');
  title.className = 'result-title';
  title.append(document.createTextNode(text('已检查并选出可用来源', 'Usable source checked and selected')));
  const method = document.createElement('span');
  method.textContent = scenario.method;
  title.append(method);
  result.append(title);
  scenario[language === 'en' ? 'en' : 'zh'].forEach((article, index) => {
    const row = document.createElement('div');
    row.className = 'result-article';
    row.textContent = `${article} · ${text(index ? '昨天' : '今天', index ? 'Yesterday' : 'Today')}`;
    result.append(row);
  });
}

async function runDiscovery(animate = true) {
  const run = ++discoveryRun;
  const scenario = discoveryScenarios[sourceType];
  pressedGroup('[data-source]', 'source', sourceType);
  $('#source-url').textContent = scenario.url;
  const list = $('.probe-steps');
  scenario.steps.forEach((step) => list.append($(`[data-step="${step}"]`)));
  $$('.probe-steps li').forEach((node) => {
    node.className = '';
    node.querySelector('.step-state').textContent = text('待探测', 'Queued');
  });
  $('#discovery-result').textContent = text('正在寻找可用来源，检查文章标题、链接与时间…', 'Looking for a usable source; checking titles, links and dates…');
  const end = scenario.steps.indexOf(scenario.match);
  for (let index = 0; index <= end; index++) {
    if (run !== discoveryRun) return;
    const node = $(`[data-step="${scenario.steps[index]}"]`);
    node.classList.add('is-active');
    node.querySelector('.step-state').textContent = text('探测中', 'Checking');
    if (animate && !reducedMotion.matches) await new Promise((resolve) => setTimeout(resolve, 260));
    if (run !== discoveryRun) return;
    node.classList.remove('is-active');
    node.classList.add(index === end ? 'is-active' : 'is-done');
    node.querySelector('.step-state').textContent = index === end ? text('已选用 ✓', 'Selected ✓') : text('无可靠结果', 'No reliable result');
  }
  scenario.steps.slice(end + 1).forEach((step) => {
    $(`[data-step="${step}"] .step-state`).textContent = text('无需继续', 'Not needed');
  });
  showDiscoveryResult(scenario);
}

function updateRelease() {
  $('#release-version').textContent = release ? release.version : 'GitHub Releases';
  $('#release-notes').href = release ? release.url : releasesUrl;
  $$('[data-apk]').forEach((link) => { link.href = release?.assets[link.dataset.apk]?.url || releasesUrl; });
  $$('[data-filename]').forEach((node) => {
    const edition = node.dataset.filename;
    node.textContent = release?.assets[edition]?.name || `${edition === 'x' ? 'OrigRead-X' : 'OrigRead'}-${release?.version || 'vX.Y.Z'}.apk`;
  });
  $('#release-status').textContent = releaseState === 'loading'
    ? text('正在获取最新版本；下载入口始终可用。', 'Checking the latest release. Download links are always available.')
    : releaseState === 'ready'
      ? text('版本信息来自 GitHub Releases；缺少对应安装包时将打开发布页。', 'Version from GitHub Releases. Missing APKs open the release page instead.')
      : text('暂时无法获取版本信息，请在 GitHub Releases 查看并下载最新版本。', 'Version lookup is unavailable. Open GitHub Releases for the latest download.');
}

function releaseLink(value, asset = false) {
  try {
    const url = new URL(value);
    const prefix = asset ? '/ZGMFX01A/OrigRead/releases/download/' : '/ZGMFX01A/OrigRead/releases/tag/';
    return url.protocol === 'https:' && url.hostname === 'github.com' && !url.username && !url.password && url.pathname.startsWith(prefix) ? url.href : null;
  } catch { return null; }
}

async function loadRelease() {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 6500);
  try {
    const response = await fetch('https://api.github.com/repos/ZGMFX01A/OrigRead/releases/latest', {
      headers: { Accept: 'application/vnd.github+json' }, signal: controller.signal,
    });
    if (!response.ok) throw new Error('Release lookup unavailable');
    const data = await response.json();
    if (typeof data.tag_name !== 'string' || !/^v?\d+\.\d+\.\d+(?:[-+][\w.-]+)?$/.test(data.tag_name) || !Array.isArray(data.assets)) throw new Error('Invalid release metadata');
    const version = data.tag_name.startsWith('v') ? data.tag_name : `v${data.tag_name}`;
    const assets = {};
    for (const [edition, name] of [['standard', `OrigRead-${version}.apk`], ['x', `OrigRead-X-${version}.apk`]]) {
      const asset = data.assets.find((item) => item.name === name);
      const url = asset && releaseLink(asset.browser_download_url, true);
      if (url) assets[edition] = { name, url };
    }
    release = { version, assets, url: releaseLink(data.html_url) || releasesUrl };
    releaseState = 'ready';
  } catch { releaseState = 'unavailable'; }
  finally { clearTimeout(timeout); updateRelease(); }
}

// Keep all authored copy in the HTML, including an immediately readable no-JS Chinese page.
$$('[data-en]').forEach((node) => { node.dataset.zh ??= node.innerHTML; });
$$('[data-en-label]').forEach((node) => { node.dataset.zhLabel ??= node.getAttribute('aria-label'); });

function setLanguage(nextLanguage) {
  language = nextLanguage;
  document.documentElement.lang = language;
  $$('[data-en]').forEach((node) => {
    if (language === 'en') node.innerHTML = node.dataset.en;
    else node.innerHTML = node.dataset.zh;
  });
  $$('[data-en-label]').forEach((node) => node.setAttribute('aria-label', language === 'en' ? node.dataset.enLabel : node.dataset.zhLabel));
  $('#language').textContent = language === 'en' ? '中' : 'EN';
  $('#language').setAttribute('aria-label', text('Switch to English', '切换到简体中文'));
  $('#language').href = languageUrl(language === 'en' ? 'zh-CN' : 'en').href;
  $('#language').hreflang = language === 'en' ? 'zh-CN' : 'en';
  $$('[data-guide]').forEach((link) => { link.href = `${repo}/blob/main/USER_GUIDE${language === 'en' ? '' : '-zh-CN'}.md`; });
  updateSeo();
  setTheme(document.documentElement.dataset.theme);
  updateViewLabel();
  updateHero();
  updateGallery();
  if ($('#lightbox').open) updateLightbox();
  updateAi();
  updateCitationStatus();
  updateRelease();
  runDiscovery(false);
}

$$('.swatch').forEach((button) => button.addEventListener('click', () => setColor(button.dataset.color)));
function closeMenu() {
  $('.nav').classList.remove('menu-open');
  $('#menu-toggle').setAttribute('aria-expanded', 'false');
}
$('#menu-toggle').addEventListener('click', () => {
  const open = $('.nav').classList.toggle('menu-open');
  $('#menu-toggle').setAttribute('aria-expanded', String(open));
});
$$('.nav-links a').forEach((link) => link.addEventListener('click', closeMenu));
document.addEventListener('click', (event) => { if (!event.target.closest('.nav')) closeMenu(); });
document.addEventListener('keydown', (event) => {
  if (event.key === 'Escape' && $('.nav').classList.contains('menu-open')) {
    closeMenu();
    $('#menu-toggle').focus();
  }
});
$('#theme').addEventListener('click', () => {
  const theme = document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark';
  setTheme(theme);
  savePreference('theme', theme);
});
$('#language').addEventListener('click', (event) => {
  if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || event.button !== 0) return;
  event.preventDefault();
  const next = language === 'en' ? 'zh-CN' : 'en';
  history.pushState(null, '', languageUrl(next));
  setLanguage(next);
});
window.addEventListener('popstate', () => {
  const englishPath = new URL('en/', siteRoot).pathname;
  setLanguage(location.pathname.startsWith(englishPath) ? 'en' : 'zh-CN');
});
$('#translation').addEventListener('click', () => {
  const enabled = $('#translation').getAttribute('aria-checked') !== 'true';
  $('#translation').setAttribute('aria-checked', String(enabled));
  $('#citation-device').classList.toggle('translations-on', enabled);
  $$('.translation').forEach((node) => node.setAttribute('aria-hidden', String(!enabled)));
});
$('#view-toggle').addEventListener('click', () => {
  phoneMode = !phoneMode;
  $('#citation-device').classList.toggle('phone-mode', phoneMode);
  $('#view-toggle').setAttribute('aria-pressed', String(phoneMode));
  updateViewLabel();
});
$$('.citation').forEach((button) => button.addEventListener('click', () => navigateCitation(button)));
$$('.mobile-panel-tabs [data-panel]').forEach((button) => button.addEventListener('click', () => setPanel(button.dataset.panel)));
$$('[data-hero]').forEach((button) => button.addEventListener('click', () => { heroView = button.dataset.hero; updateHero(); }));
$$('[data-shot]').forEach((button) => button.addEventListener('click', () => { galleryIndex = Number(button.dataset.shot); updateGallery(); }));
$('#gallery-open').addEventListener('click', () => openLightbox(galleryIndex));
['#hero-photo-open', '#hero-photo-zoom'].forEach((selector) => $(selector).addEventListener('click', () => openLightbox(heroView === 'tablet' ? 3 : 1)));
$('#lightbox-close').addEventListener('click', () => $('#lightbox').close());
$('#lightbox').addEventListener('click', (event) => { if (event.target === $('#lightbox')) $('#lightbox').close(); });
$('#lightbox').addEventListener('close', () => { document.body.style.overflow = ''; });
function moveLightbox(delta) { lightboxIndex = (lightboxIndex + delta + shots.length) % shots.length; updateLightbox(); }
$('#shot-prev').addEventListener('click', () => moveLightbox(-1));
$('#shot-next').addEventListener('click', () => moveLightbox(1));
$('#lightbox').addEventListener('keydown', (event) => {
  if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
    event.preventDefault();
    moveLightbox(event.key === 'ArrowLeft' ? -1 : 1);
  }
});
$('#ai-toggle').addEventListener('click', () => { aiEnabled = !aiEnabled; updateAi(); });
$$('[data-source]').forEach((button) => button.addEventListener('click', () => { sourceType = button.dataset.source; runDiscovery(); }));

const savedColor = readPreference('color');
setColor(['sage', 'indigo', 'clay', 'violet'].includes(savedColor) ? savedColor : 'sage');
const savedTheme = readPreference('theme');
setTheme(['light', 'dark'].includes(savedTheme) ? savedTheme : window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light');
$$('.translation').forEach((node) => node.setAttribute('aria-hidden', 'true'));
setLanguage(language);
if (requestedLanguage === 'en' || requestedLanguage === 'zh-CN') history.replaceState(null, '', languageUrl(language));
new ResizeObserver(updateViewLabel).observe($('#citation-device'));
loadRelease();
