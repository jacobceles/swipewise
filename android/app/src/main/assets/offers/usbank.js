// Runs in U.S. Bank's own signed-in deals page (OfferBankPlugin injects it
// there only). Same rules as chase.js: reads what the page holds, presses the
// bank's own button inside the tile it read, sends nothing itself.
(() => {
  const port = window.swipewiseOffers;
  if (!port || window.__swipewiseOffers) return;
  window.__swipewiseOffers = true;

  let ids = {};
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  const propsOf = (n) => {
    let f = n[Object.keys(n).find((k) => k.startsWith('__reactFiber'))];
    for (let i = 0; f && i < 14; i++, f = f.return) {
      if (f.memoizedProps?.offer && 'isActivated' in f.memoizedProps) return f.memoizedProps;
    }
    return null;
  };
  const buttons = () => [...document.querySelectorAll('button[aria-label^="Offer from "]')];
  // "Featured" repeats deals of the list, so by id.
  const deals = () => {
    const found = new Map();
    for (const button of buttons()) {
      const p = propsOf(button);
      const was = p && found.get(p.offer.offerId);
      if (p && (!was || p.isActivated)) found.set(p.offer.offerId, { button, offer: p.offer, added: p.isActivated });
    }
    return found;
  };

  const record = ({ offer, added }) => {
    const ad = offer.ad ?? {};
    const reward = ad.reward ?? {};
    const need = reward.purchaseRequirement ?? {};
    const copy = ad.assets?.copy?.value ?? {};
    return {
      id: offer.offerId,
      store: ad.merchantName,
      added,
      kind: { PERCENT_AMOUNT_PURCHASE: 'percent', FIXED_AMOUNT_PURCHASE: 'dollars' }[reward.rewardType],
      amount: reward.rewardAmount,
      max: reward.maxRewardAmount,
      min: need.minSpendAmount,
      multi: reward.isMultiRedemption,
      channels: need.purchaseChannels,
      types: need.purchaseTypes,
      reward: copy.rewardCopy,
      terms: copy.termsAndConditions,
      starts: ad.startDate,
      ends: ad.endDate,
      category: ad.categoryName,
    };
  };

  const ops = {
    // One list for every eligible card; the bank doesn't say which those are.
    async cards() {
      return { cards: [{ key: 0, label: '' }] };
    },

    async list({ fresh }) {
      if (fresh) return { reload: true };
      let count = -1;
      for (let i = 0; i < 50; i++) {
        const now = buttons().length;
        if (now && now === count) break;
        count = now;
        if (!now && i > 12 && /no (?:current |available |new )?(?:deals|offers)|check back/i.test(document.body.innerText)) {
          return { card: '*', complete: true, offers: [] };
        }
        await wait(500);
      }
      const all = buttons();
      return {
        card: '*',
        complete: all.length > 0 && all.every(propsOf),
        offers: [...deals().values()].map(record),
      };
    },

    // One at a time: of ten pressed together the bank kept two, without a word.
    async add({ offers }) {
      const added = [];
      for (const id of offers) {
        const deal = deals().get(id);
        if (!deal) continue;
        if (!deal.added) {
          const icon = deal.button.closest('.vicinityCard__wrapper')?.querySelector(`[data-testid="${ids.add}"]`);
          if (!icon) continue;
          icon.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
          for (let i = 0; i < 80 && !deals().get(id)?.added; i++) await wait(100);
        }
        if (deals().get(id)?.added) added.push(id);
      }
      return { added };
    },

    // The page doesn't show used deals.
    async used() {
      return { used: [] };
    },
  };

  port.onmessage = async (e) => {
    let c;
    try { c = JSON.parse(e.data); } catch { return; }
    // The app lost sight of the page, and it is still the same one.
    if (c.op === 'hello') { port.postMessage('{"here":true}'); return; }
    ids = c.ids;
    let r;
    try { r = await ops[c.op](c); } catch { r = { error: 'script' }; }
    port.postMessage(JSON.stringify({ n: c.n, ...r }));
  };
  port.postMessage('{"ready":true}');
})();
