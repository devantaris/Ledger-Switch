(() => {
  'use strict';

  const root = document.getElementById('lsSim');
  if (!root) return;

  const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

  const SCENARIOS = {
    timeout: {
      badge: ['warn', 'UNKNOWN → CAPTURED'],
      title: '2.0s PSP_A Timeout + Active Poll',
      charges: 1,
      retriesBlocked: 0,
      summary: 'PSP_A timed out at 2.0s. Failover is blocked while outcome is UNKNOWN. Poller resolves CAPTURED without a second charge.',
      steps: [
        ['route', 'Routed payment pay_409 (₹1,000.00) to PSP_A with key ikey_409', '0 ms'],
        ['warn', 'PSP_A network dropped at 2,000 ms — outcome UNKNOWN (NO failover)', '2,000 ms'],
        ['ok', 'Active poller queried PSP_A GET /charges/ikey_409 → CAPTURED (ref PA-91c2)', '4,120 ms'],
        ['ok', 'Double-entry journal committed once (Dr = Cr = ₹1,000.00)', '4,128 ms'],
      ],
      journal: [
        ['PSP_A_RECEIVABLE_INR', '1,000.00', ''],
        ['MERCHANT_0042_PAYABLE_INR', '', '980.00'],
        ['PLATFORM_FEE_REVENUE_INR', '', '20.00'],
      ],
      total: '1,000.00',
      balanced: true,
    },
    retries: {
      badge: ['good', '10 REQUESTS → 1 CHARGE'],
      title: 'Idempotency Shield Deflects 9 Retries',
      charges: 1,
      retriesBlocked: 9,
      summary: '10 identical POST /payments calls arrived with ikey_409 during mobile retry storms. Attempt 1 executed; retries 2–10 replayed from lock.',
      steps: [
        ['ok', 'Attempt #1 acquired idempotency lock ikey_409 and charged PSP_A once', '142 ms'],
        ['warn', 'Retries #2–#6 matched payload SHA-256 → cached 201 replay returned', '190 ms'],
        ['warn', 'Retries #7–#10 matched lock → blocked before any PSP network call', '310 ms'],
        ['ok', 'Result: 1 PSP charge settled, 0 duplicate customer debits', '312 ms'],
      ],
      journal: [
        ['PSP_A_RECEIVABLE_INR', '1,000.00', ''],
        ['MERCHANT_0042_PAYABLE_INR', '', '980.00'],
        ['PLATFORM_FEE_REVENUE_INR', '', '20.00'],
      ],
      total: '1,000.00',
      balanced: true,
    },
    failover: {
      badge: ['good', 'PSP_A DECLINE → PSP_B OK'],
      title: 'Deterministic Failover (Declines Only)',
      charges: 1,
      retriesBlocked: 0,
      summary: 'PSP_A returned a hard issuer_declined (safe — zero charge possible). Router triggered Thompson failover to PSP_B and captured.',
      steps: [
        ['route', 'Routed payment pay_410 (₹1,000.00) to PSP_A (primary)', '0 ms'],
        ['crit', 'PSP_A returned hard DECLINED (do_not_honor · NO CHARGE guaranteed)', '215 ms'],
        ['route', 'Thompson sampler shifted odds (+84% → PSP_B) and rerouted', '218 ms'],
        ['ok', 'PSP_B captured ₹1,000.00 (ref PB-7a08) and posted balanced journal', '460 ms'],
      ],
      journal: [
        ['PSP_B_RECEIVABLE_INR', '1,000.00', ''],
        ['MERCHANT_0042_PAYABLE_INR', '', '980.00'],
        ['PLATFORM_FEE_REVENUE_INR', '', '20.00'],
      ],
      total: '1,000.00',
      balanced: true,
    },
    unbalanced: {
      badge: ['crit', 'DB TRIGGER REJECTED'],
      title: 'Postgres Constraint Rejects Unbalanced Write',
      charges: 0,
      retriesBlocked: 0,
      summary: 'Attempted to post Dr ₹1,000.00 with Cr ₹980.00 (missing ₹20.00 fee leg). Deferred trigger aborted COMMIT — books untouched.',
      steps: [
        ['route', 'BEGIN TX; INSERT ledger_lines (+₹1,000.00 Dr, −₹980.00 Cr)', '0 ms'],
        ['crit', 'COMMIT → ERROR: enforce_journal_balance() sum = +2,000 paise (≠ 0)', '3 ms'],
        ['ok', 'PostgreSQL rolled back full transaction atomically', '4 ms'],
        ['ok', 'Global trial balance invariant Dr = Cr remains intact', '4 ms'],
      ],
      journal: [
        ['PSP_A_RECEIVABLE_INR (rejected)', '1,000.00', ''],
        ['MERCHANT_0042_PAYABLE_INR (rejected)', '', '980.00'],
        ['[MISSING LEG: −₹20.00 FEE]', '', '0.00'],
      ],
      total: '1,000.00 ≠ 980.00',
      balanced: false,
    },
  };

  let active = 'timeout';
  let timer = null;

  function renderScenario(key, animate = true) {
    active = key;
    clearTimeout(timer);
    const s = SCENARIOS[key];

    for (const btn of root.querySelectorAll('[data-sim]')) {
      btn.setAttribute('aria-pressed', String(btn.dataset.sim === key));
    }

    const badge = root.querySelector('#simBadge');
    badge.className = 'sim-badge sim-badge--' + s.badge[0];
    badge.textContent = s.badge[1];

    root.querySelector('#simTitle').textContent = s.title;
    root.querySelector('#simSummary').textContent = s.summary;
    root.querySelector('#simCharges').textContent = String(s.charges);
    root.querySelector('#simBlocked').textContent = String(s.retriesBlocked);

    const listEl = root.querySelector('#simSteps');
    listEl.innerHTML = s.steps.map(([tone, text, time], idx) => `
      <li class="sim-step${animate ? ' is-pending' : ''}" data-step="${idx}">
        <span class="sim-dot sim-dot--${tone}"></span>
        <span>${esc(text)}</span>
        <time class="mono">${esc(time)}</time>
      </li>`).join('');

    const tbody = root.querySelector('#simJournalBody');
    tbody.innerHTML = s.journal.map(([acct, dr, cr]) => `
      <tr>
        <td class="pay__acct">${esc(acct)}</td>
        <td class="num">${dr ? '₹' + esc(dr) : ''}</td>
        <td class="num">${cr ? '₹' + esc(cr) : ''}</td>
      </tr>`).join('') + `
      <tr class="sum">
        <td>${s.balanced ? 'COMMIT ✓ · Zero-sum proved' : 'ABORTED ✕ · Rolled back'}</td>
        <td colspan="2" class="num ${s.balanced ? 'sim-ok' : 'sim-crit'}">${s.balanced ? 'SUM = ₹0.00' : esc(s.total)}</td>
      </tr>`;

    if (!animate) return;
    const rows = [...listEl.querySelectorAll('.sim-step')];
    rows.forEach((row, i) => {
      timer = setTimeout(() => {
        row.classList.remove('is-pending');
      }, i * 190);
    });
  }

  root.addEventListener('click', (e) => {
    const btn = e.target.closest('[data-sim]');
    if (!btn) return;
    renderScenario(btn.dataset.sim, true);
  });

  renderScenario('timeout', false);
})();
