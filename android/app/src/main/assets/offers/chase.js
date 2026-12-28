// Runs in Chase's dashboard page (OfferBankPlugin injects it there only). A
// sign-in form there is in a frame of its own: this sees that it shows, never
// what is in it.
//
// Reads the offers the page already holds and presses Chase's own "add"
// button inside the tile it just read. It sends no request of its own, changes
// nothing in the page's code and passes on no account number: a card is a
// hash. What an offer's words mean is decided in the app (OfferNormalizer).
(() => {
  const port = window.swipewiseOffers;
  if (!port || window.__swipewiseOffers) return;
  window.__swipewiseOffers = true;

  let ids = {};
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  const until = async (fn, ms = 25000) => {
    const end = Date.now() + ms;
    do {
      const v = fn();
      if (v) return v;
      await wait(150);
    } while (Date.now() < end);
    return null;
  };
  const q = (id) => document.querySelector(`[data-testid="${id}"]`);
  // Without a sign-in, Chase lays its sign-in form over the dashboard, in a
  // frame and at the same address: only the page itself can tell.
  const signIn = () => (document.getElementById(ids.signIn)?.offsetHeight ?? 0) > 0;
  // Signed out midway, nothing may lead away from the sign-in.
  const go = (page) => {
    if (signIn() || !location.hash.startsWith('#/dashboard/')) throw new Error('left');
    location.hash = `#/dashboard/merchantOffers/${page}`;
  };
  const accountId = () => location.hash.match(/accountId=(\d+)/)?.[1];
  const hash = async (s) => {
    const bytes = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(`chase:${s}`));
    return [...new Uint8Array(bytes)].slice(0, 12).map((b) => b.toString(16).padStart(2, '0')).join('');
  };
  // The page is built with React, which keeps a tile's data beside its element.
  const fiber = (n) => n[Object.keys(n).find((k) => k.startsWith('__reactFiber'))];
  const propsOf = (n) => {
    let f = fiber(n);
    while (f && !f.memoizedProps?.moipMerchantOffer) f = f.return;
    return f?.memoizedProps;
  };
  const text = () => document.querySelector('main,#content')?.innerText ?? document.body.innerText;
  const trouble = () => /trouble with chase offers|having trouble/i.test(text());
  const tiles = () => [...document.querySelectorAll(`[data-testid="${ids.tile}"]`)];

  // Chase's offers page needs an account in its address, and a fresh sign-in
  // lands on the overview. Any account will do: the page has its own picker.
  const accounts = () => {
    const found = new Set();
    const take = (s) => {
      for (const m of s.matchAll(/(?:accountId=|\/summary\/|account[\w-]*-)(\d{6,12})\b/gi)) found.add(m[1]);
    };
    take(location.hash);
    for (const e of performance.getEntriesByType('resource')) take(e.name);
    const roots = [document];
    for (let i = 0; i < roots.length; i++) {
      for (const n of roots[i].querySelectorAll('*')) if (n.shadowRoot) roots.push(n.shadowRoot);
      take((roots[i].body ?? roots[i]).innerHTML);
    }
    return [...found];
  };
  const hub = async () => {
    if (q(ids.trigger)) return true;
    const id = accountId();
    if (id) {
      go(`offer-hub?accountId=${id}`);
      if (await until(() => q(ids.trigger), 12000)) return true;
    }
    const tried = new Set([id]);
    const end = Date.now() + 25000;
    while (Date.now() < end && tried.size < 7) {
      const next = accounts().find((a) => !tried.has(a));
      if (!next) { await wait(500); continue; }
      tried.add(next);
      go(`offer-hub?accountId=${next}`);
      if (await until(() => q(ids.trigger), 8000)) return true;
    }
    return false;
  };

  const last4 = (label) => label.match(/(\d{4})\)?$/)?.[1];
  const options = async () => {
    if (!await hub()) return null;
    if (!q(ids.sheet)) q(ids.trigger).click();
    if (!await until(() => q(`${ids.option}0`), 10000)) return null;
    return [...document.querySelectorAll(`[data-testid^="${ids.option}"][role=option]`)].map((n) => n.innerText.trim());
  };
  const idOf = {};
  const pick = async (key, label) => {
    const shown = q(ids.trigger)?.innerText ?? '';
    const all = await options();
    if (!all || all[key] !== label) return null;
    const four = last4(label);
    const before = accountId();
    const already = shown.includes(four) && all.filter((l) => last4(l) === four).length === 1;
    q(`${ids.option}${key}`).click();
    if (!await until(() => !q(ids.sheet) && q(ids.trigger)?.innerText.includes(four))) return null;
    if (idOf[key]) await until(() => accountId() === idOf[key], 6000);
    else if (!already) await until(() => accountId() !== before, 6000);
    const id = accountId();
    if (id) idOf[key] = id;
    return id ?? null;
  };

  const record = (n) => {
    const o = propsOf(n).moipMerchantOffer;
    const d = o.offerDetails ?? {};
    const x = o.offerDisplayDetails ?? {};
    const option = d.offerOptions?.[0] ?? {};
    return {
      id: o.offerIdentifier,
      store: o.merchantDetails?.merchantName,
      added: o.offerStatusName === 'ACTIVATED',
      kind: { PERCENTAGE: 'percent', DOLLAR: 'dollars' }[option.offerRewardTypeCode],
      amount: option.offerAmount,
      max: option.maximumRewardOfferAmount,
      min: option.minimumSpendingAmount,
      reward: x.rewardDescriptionText,
      terms: x.termsAndConditionsText,
      starts: d.offerStartTimestamp,
      ends: d.offerEndTimestamp,
      category: o.offerCategories?.[0]?.offerCategoryName,
    };
  };

  const ops = {
    async cards() {
      const all = await options();
      if (!all) return { error: trouble() ? 'trouble' : 'cards' };
      return {
        cards: all
          .map((label, key) => ({ key, label, last4: last4(label) }))
          .filter((c) => c.last4 && !/checking|savings|debit/i.test(c.label)),
      };
    },

    // `fresh`: leave the card first, so that Chase has to send its list again.
    async list({ key, label, fresh }) {
      if (fresh) {
        const all = await options();
        const other = all?.findIndex((l, i) => i !== key && last4(l));
        if (!all) return { error: trouble() ? 'trouble' : 'cards' };
        if (other < 0) return { reload: true };
        if (!await pick(other, all[other])) return { error: 'card' };
        await wait(1000);
      }
      const id = await pick(key, label);
      if (!id) return { error: trouble() ? 'trouble' : 'card' };
      go(`offerCategoriesPage?accountId=${id}&offerCategoryName=ALL`);
      const four = last4(label);
      const saysNone = () => !tiles().length && /no (?:new |available |current )?offers|check back/i.test(text());
      const opened = Date.now();
      const ready = await until(() => {
        // A list that is still loading can look empty for a moment.
        if (Date.now() - opened > 5000 && saysNone()) return [];
        const t = tiles();
        // "1 of 96 ...": every tile is here, and they are this card's.
        const said = Number(t[0]?.getAttribute('aria-label')?.match(/of (\d+)/)?.[1]);
        return t.length && said === t.length && String(propsOf(t[0])?.maskedAccountNumber).endsWith(four) ? t : null;
      });
      if (trouble()) return { error: 'trouble' };
      return { card: await hash(id), complete: !!ready, offers: (ready ?? []).map(record) };
    },

    async add({ offers }) {
      const wanted = new Set(offers);
      const buttons = [];
      for (const n of tiles()) {
        const o = propsOf(n)?.moipMerchantOffer;
        if (!wanted.has(o?.offerIdentifier) || o.offerStatusName === 'ACTIVATED') continue;
        const b = n.querySelector(`[data-testid="${ids.add}"]`);
        if (b && /add offer$/i.test(n.getAttribute('aria-label') ?? '')) buttons.push(b);
      }
      let answered = 0;
      const watch = new PerformanceObserver((l) => {
        answered += l.getEntries().filter((e) => e.name.includes('customer-interaction')).length;
      });
      watch.observe({ type: 'resource' });
      for (const b of buttons) b.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
      if (buttons.length) await until(() => answered >= buttons.length, 6000);
      watch.disconnect();
      await wait(1000);
      return { pressed: buttons.length, ...(trouble() && { error: 'trouble' }) };
    },

    // The list never says that an offer was used. Only the wallet does.
    async used({ key, label }) {
      if (!await pick(key, label)) return { error: 'card' };
      q(ids.wallet)?.click();
      const tab = await until(() => [...document.querySelectorAll('button,a,[role=tab],[role=button]')]
        .find((n) => /^redeemed$/i.test((n.innerText || n.getAttribute('aria-label') || '').trim())), 8000);
      if (!tab) return { error: 'used' };
      tab.click();
      await wait(2500);
      const seen = new Map();
      for (const n of document.querySelectorAll('main [data-testid],#content [data-testid]')) {
        let f = fiber(n);
        for (let i = 0; f && i < 20; i++, f = f.return) {
          for (const v of Object.values(f.memoizedProps ?? {})) {
            if (v && typeof v === 'object' && v.offerIdentifier && v.redemptions) {
              seen.set(v.offerIdentifier, { id: v.offerIdentifier, exhausted: v.offerStatusName === 'REDEEMED', uses: v.redemptions });
            }
          }
        }
      }
      return { used: [...seen.values()] };
    },
  };

  port.onmessage = async (e) => {
    let c;
    try { c = JSON.parse(e.data); } catch { return; }
    const met = 'signIn' in ids;
    ids = c.ids;
    if (c.op === 'hello') {
      if (!met) start();
      // The app lost sight of the page, and it is still the same one.
      else if (said) { said = ''; say(); }
      return;
    }
    let r;
    try { r = await ops[c.op](c); } catch { r = { error: 'script' }; }
    port.postMessage(JSON.stringify({ n: c.n, ...r }));
  };

  // Tells the app when the page is ready, and whenever a sign-in comes or goes.
  // Outside the dashboard, say where Chase asks for a code, it is neither.
  let said = '';
  const place = () => (signIn() ? 'signin' : location.hash.startsWith('#/dashboard/') ? 'here' : 'away');
  const say = () => {
    const now = place();
    if (now !== said && now !== 'away') port.postMessage(`{"${now}":true}`);
    said = now;
  };
  // The sign-in form takes a few seconds to show up. An account anywhere in
  // the page means that there won't be one.
  let looks = 0;
  const start = () => {
    const now = place();
    if (now === 'away' || (now === 'here' && !accounts().length && ++looks < 12)) { setTimeout(start, 500); return; }
    if (now === 'here') { said = now; port.postMessage('{"ready":true}'); }
    say();
    setInterval(say, 500);
  };
  // The app answers with the names of the page's elements, which it can correct.
  const greet = () => {
    if ('signIn' in ids) return;
    port.postMessage('{"hello":true}');
    setTimeout(greet, 1000);
  };
  greet();
})();
