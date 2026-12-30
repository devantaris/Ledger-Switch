(() => {
  'use strict';

  // Stateful browser-only sandbox powering dashboard.html when no Java/Postgres backend
  // is running on the same origin (e.g. static GitHub/Vercel demo deployments).
  const PSPS = ['PSP_A', 'PSP_B', 'PSP_C'];
  const nowMs = () => Date.now();
  const iso = (ms) => new Date(ms).toISOString();

  function makeId(seed) {
    const h = Math.abs(Math.imul(seed, 2654435761) >>> 0).toString(16).padStart(8, '0');
    return `${h}-4a2e-891c-b3f0-9042${h}`;
  }

  function createInitialState() {
    const t0 = nowMs();
    const payments = [
      {
        id: makeId(409), amount: 100000, currency: 'INR', capture_mode: 'AUTO',
        merchant_id: 'merch_0042', merchant_reference: 'ORD-2026-0409',
        status: 'CAPTURED', psp: 'PSP_A', psp_reference: 'PA-3f81c2',
        captured_amount: 100000, fee_amount: 2000, refunded_amount: 30000, failure_code: null,
        created_at: iso(t0 - 28000), updated_at: iso(t0 - 20000),
        attempts: [
          { attempt_no: 1, psp: 'PSP_A', status: 'SUCCEEDED', psp_reference: 'PA-3f81c2', latency_ms: 194, poll_count: 1, error_code: null },
        ],
        refunds: [
          { created_at: iso(t0 - 11000), status: 'CAPTURED', amount: 30000, reason: 'partial_return', error_code: null },
        ],
      },
      {
        id: makeId(410), amount: 24900, currency: 'INR', capture_mode: 'AUTO',
        merchant_id: 'merch_0042', merchant_reference: 'ORD-2026-0410',
        status: 'UNKNOWN', psp: 'PSP_A', psp_reference: null,
        captured_amount: 0, fee_amount: 0, refunded_amount: 0, failure_code: 'PSP_TIMEOUT_2000MS',
        created_at: iso(t0 - 42000), updated_at: iso(t0 - 40000),
        poll_count: 2, next_poll_at: iso(t0 + 18000), reason: 'Read timed out after 2,000 ms', manual_review: false,
        attempts: [
          { attempt_no: 1, psp: 'PSP_A', status: 'UNKNOWN', psp_reference: null, latency_ms: 2004, poll_count: 2, next_poll_at: iso(t0 + 18000), error_code: 'SOCKET_TIMEOUT' },
        ],
        refunds: [],
      },
      {
        id: makeId(411), amount: 1250000, currency: 'INR', capture_mode: 'AUTO',
        merchant_id: 'merch_0019', merchant_reference: 'ORD-2026-0411',
        status: 'CAPTURED', psp: 'PSP_B', psp_reference: 'PB-7a08d1',
        captured_amount: 1250000, fee_amount: 25000, refunded_amount: 0, failure_code: null,
        created_at: iso(t0 - 54000), updated_at: iso(t0 - 53000),
        attempts: [
          { attempt_no: 1, psp: 'PSP_A', status: 'DECLINED', psp_reference: 'PA-dec-90', latency_ms: 176, error_code: 'ISSUER_DO_NOT_HONOR' },
          { attempt_no: 2, psp: 'PSP_B', status: 'SUCCEEDED', psp_reference: 'PB-7a08d1', latency_ms: 164, error_code: null },
        ],
        refunds: [],
      },
      {
        id: makeId(412), amount: 79900, currency: 'INR', capture_mode: 'AUTO',
        merchant_id: 'merch_0042', merchant_reference: 'ORD-2026-0412',
        status: 'UNKNOWN', psp: 'PSP_C', psp_reference: null,
        captured_amount: 0, fee_amount: 0, refunded_amount: 0, failure_code: 'CONNECTION_RESET',
        created_at: iso(t0 - 26000), updated_at: iso(t0 - 24000),
        poll_count: 1, next_poll_at: iso(t0 + 25000), reason: 'Upstream EOF before HTTP status', manual_review: false,
        attempts: [
          { attempt_no: 1, psp: 'PSP_C', status: 'UNKNOWN', psp_reference: null, latency_ms: 1412, poll_count: 1, next_poll_at: iso(t0 + 25000), error_code: 'CONNECTION_RESET' },
        ],
        refunds: [],
      },
      {
        id: makeId(413), amount: 320000, currency: 'INR', capture_mode: 'AUTO',
        merchant_id: 'merch_0088', merchant_reference: 'ORD-2026-0413',
        status: 'FAILED', psp: 'PSP_B', psp_reference: 'PB-dec-14',
        captured_amount: 0, fee_amount: 0, refunded_amount: 0, failure_code: 'INSUFFICIENT_FUNDS',
        created_at: iso(t0 - 75000), updated_at: iso(t0 - 74000),
        attempts: [
          { attempt_no: 1, psp: 'PSP_B', status: 'DECLINED', psp_reference: 'PB-dec-14', latency_ms: 148, error_code: 'INSUFFICIENT_FUNDS' },
        ],
        refunds: [],
      },
      {
        id: makeId(414), amount: 149900, currency: 'INR', capture_mode: 'AUTO',
        merchant_id: 'merch_0042', merchant_reference: 'ORD-2026-0414',
        status: 'CAPTURED', psp: 'PSP_B', psp_reference: 'PB-2d8f4c',
        captured_amount: 149900, fee_amount: 2998, refunded_amount: 0, failure_code: null,
        created_at: iso(t0 - 92000), updated_at: iso(t0 - 91000),
        attempts: [
          { attempt_no: 1, psp: 'PSP_B', status: 'SUCCEEDED', psp_reference: 'PB-2d8f4c', latency_ms: 152, error_code: null },
        ],
        refunds: [],
      },
      {
        id: makeId(415), amount: 56000, currency: 'INR', capture_mode: 'AUTO',
        merchant_id: 'merch_0019', merchant_reference: 'ORD-2026-0415',
        status: 'REFUNDED', psp: 'PSP_A', psp_reference: 'PA-c47e2b',
        captured_amount: 56000, fee_amount: 1120, refunded_amount: 56000, failure_code: null,
        created_at: iso(t0 - 125000), updated_at: iso(t0 - 68000),
        attempts: [
          { attempt_no: 1, psp: 'PSP_A', status: 'SUCCEEDED', psp_reference: 'PA-c47e2b', latency_ms: 171, error_code: null },
        ],
        refunds: [
          { created_at: iso(t0 - 68000), status: 'CAPTURED', amount: 56000, reason: 'customer_cancelled', error_code: null },
        ],
      },
      {
        id: makeId(416), amount: 1800000, currency: 'INR', capture_mode: 'MANUAL',
        merchant_id: 'merch_0088', merchant_reference: 'ORD-2026-0416',
        status: 'CAPTURED', psp: 'PSP_B', psp_reference: 'PB-61aa0f',
        captured_amount: 1800000, fee_amount: 36000, refunded_amount: 0, failure_code: null,
        created_at: iso(t0 - 160000), updated_at: iso(t0 - 155000),
        attempts: [
          { attempt_no: 1, psp: 'PSP_B', status: 'SUCCEEDED', psp_reference: 'PB-61aa0f', latency_ms: 160, error_code: null },
        ],
        refunds: [],
      },
    ];

    const yday = iso(t0 - 86400000).slice(0, 10);
    const reconRuns = [
      {
        id: 'rec-psp-a-01', psp: 'PSP_A', settlement_date: yday, status: 'COMPLETED',
        started_at: iso(t0 - 3600000), file_rows: 4898, matched: 4863,
        missing_in_ledger: 2, auto_resolved: 2, missing_in_psp: 96, amount_mismatch: 38,
        error: null,
        breaks: [
          { bucket: 'MISSING_IN_PSP', psp_reference: 'PA-9910a2', payment_id: makeId(409), ledger_amount: 100000, psp_amount: null, details: 'Pending T+1 batch cutoff' },
          { bucket: 'AMOUNT_MISMATCH', psp_reference: 'PA-83c41e', payment_id: makeId(415), ledger_amount: 56000, psp_amount: 54880, details: 'Net vs gross fee difference' },
          { bucket: 'MISSING_IN_LEDGER', psp_reference: 'PA-77b10c', payment_id: makeId(410), ledger_amount: null, psp_amount: 24900, resolution: 'AUTO_RESOLVED', details: 'Recovered via poll + late journal' },
        ],
      },
      {
        id: 'rec-psp-b-01', psp: 'PSP_B', settlement_date: yday, status: 'COMPLETED',
        started_at: iso(t0 - 3540000), file_rows: 203, matched: 202,
        missing_in_ledger: 0, auto_resolved: 0, missing_in_psp: 1, amount_mismatch: 0,
        error: null,
        breaks: [
          { bucket: 'MISSING_IN_PSP', psp_reference: 'PB-61aa0f', payment_id: makeId(416), ledger_amount: 1800000, psp_amount: null, details: 'Captured after UTC settlement cutoff' },
        ],
      },
      {
        id: 'rec-psp-c-01', psp: 'PSP_C', settlement_date: yday, status: 'COMPLETED',
        started_at: iso(t0 - 3480000), file_rows: 199, matched: 196,
        missing_in_ledger: 0, auto_resolved: 0, missing_in_psp: 3, amount_mismatch: 0,
        error: null,
        breaks: [],
      },
    ];

    const buckets = [];
    for (let i = 29; i >= 0; i--) {
      const bt = t0 - i * 15000;
      const degraded = i <= 18;
      buckets.push({
        t: iso(bt),
        attempts: degraded ? { PSP_A: 2 + (i % 2), PSP_B: 28 + (i % 5), PSP_C: 3 + (i % 2) } : { PSP_A: 26 + (i % 4), PSP_B: 4, PSP_C: 2 },
        approved: degraded ? { PSP_A: 1, PSP_B: 26 + (i % 4), PSP_C: 3 } : { PSP_A: 25 + (i % 4), PSP_B: 4, PSP_C: 2 },
      });
    }

    return {
      strategy: 'THOMPSON',
      pspBreakerReset: false,
      nextSeq: 417,
      payments,
      reconRuns,
      buckets,
      baseStats: {
        totalCaptured: 482193000,
        totalMerchPayable: 472549140,
        totalFeeRev: 9643860,
        totalCreated: 5300,
        totalCapturedCount: 5112,
        totalFailed: 185,
        journals: 10224,
      },
    };
  }

  let db = createInitialState();

  function journalLinesFor(p) {
    if (!p.captured_amount) return [];
    const lines = [];
    const pspAcct = `${p.psp || 'PSP_A'}_RECEIVABLE_INR`;
    const mAcct = `MERCHANT_${(p.merchant_id || '0042').replace(/^merch_/, '')}_PAYABLE_INR`;
    const refCap = `cap-${p.id.slice(-8)}`;
    lines.push({ reference: refCap, kind: 'CAPTURE', currency: p.currency, account: pspAcct, amount: p.captured_amount });
    lines.push({ reference: refCap, kind: 'CAPTURE', currency: p.currency, account: mAcct, amount: -(p.captured_amount - p.fee_amount) });
    if (p.fee_amount) {
      lines.push({ reference: refCap, kind: 'CAPTURE', currency: p.currency, account: 'PLATFORM_FEE_REVENUE_INR', amount: -p.fee_amount });
    }
    if (p.refunded_amount) {
      const refRef = `ref-${p.id.slice(-8)}`;
      lines.push({ reference: refRef, kind: 'REFUND', currency: p.currency, account: mAcct, amount: p.refunded_amount });
      lines.push({ reference: refRef, kind: 'REFUND', currency: p.currency, account: pspAcct, amount: -p.refunded_amount });
    }
    return lines;
  }

  function advanceTick() {
    const t = nowMs();
    // Simulate organic live traffic in sandbox mode
    const seq = db.nextSeq++;
    const usePspB = !db.pspBreakerReset && (seq % 10 !== 0);
    const chosen = usePspB ? 'PSP_B' : (seq % 7 === 0 ? 'PSP_C' : 'PSP_A');
    const amounts = [100000, 24900, 49900, 149900, 325000, 79900];
    const amt = amounts[seq % amounts.length];
    const fee = Math.round(amt * 0.02);
    const p = {
      id: makeId(seq), amount: amt, currency: 'INR', capture_mode: 'AUTO',
      merchant_id: 'merch_0042', merchant_reference: `ORD-2026-0${seq}`,
      status: 'CAPTURED', psp: chosen, psp_reference: `${chosen === 'PSP_B' ? 'PB' : chosen === 'PSP_C' ? 'PC' : 'PA'}-${seq}a`,
      captured_amount: amt, fee_amount: fee, refunded_amount: 0, failure_code: null,
      created_at: iso(t), updated_at: iso(t),
      attempts: [{ attempt_no: 1, psp: chosen, status: 'SUCCEEDED', psp_reference: `REF-${seq}`, latency_ms: 145 + (seq % 45), error_code: null }],
      refunds: [],
    };
    db.payments.unshift(p);
    if (db.payments.length > 60) db.payments.pop();

    db.baseStats.totalCreated += 1;
    db.baseStats.totalCapturedCount += 1;
    db.baseStats.totalCaptured += amt;
    db.baseStats.totalMerchPayable += (amt - fee);
    db.baseStats.totalFeeRev += fee;
    db.baseStats.journals += 1;

    const lastB = db.buckets[db.buckets.length - 1];
    lastB.attempts[chosen] = (lastB.attempts[chosen] || 0) + 1;
    lastB.approved[chosen] = (lastB.approved[chosen] || 0) + 1;
  }

  function buildOverview(url) {
    const mins = +(url.searchParams.get('minutes') || 15);
    const bSec = +(url.searchParams.get('bucketSeconds') || 15);
    const unknowns = db.payments.filter((p) => p.status === 'UNKNOWN');
    const openBreaks = db.reconRuns.reduce((s, r) => s + r.missing_in_psp + r.amount_mismatch + (r.missing_in_ledger - r.auto_resolved), 0);

    const psps = db.pspBreakerReset
      ? [
          { psp: 'PSP_A', breaker: 'CLOSED', successes: 142, failures: 4, success_rate: 0.972, avg_latency_ms: 168, traffic_share: 0.56 },
          { psp: 'PSP_B', breaker: 'CLOSED', successes: 94, failures: 6, success_rate: 0.940, avg_latency_ms: 175, traffic_share: 0.36 },
          { psp: 'PSP_C', breaker: 'CLOSED', successes: 20, failures: 2, success_rate: 0.909, avg_latency_ms: 192, traffic_share: 0.08 },
        ]
      : [
          { psp: 'PSP_A', breaker: 'OPEN', successes: 41, failures: 21, success_rate: 0.661, avg_latency_ms: 612, traffic_share: 0.066 },
          { psp: 'PSP_B', breaker: 'CLOSED', successes: 814, failures: 30, success_rate: 0.964, avg_latency_ms: 158, traffic_share: 0.898 },
          { psp: 'PSP_C', breaker: 'CLOSED', successes: 32, failures: 4, success_rate: 0.889, avg_latency_ms: 184, traffic_share: 0.036 },
        ];

    return {
      window_minutes: mins,
      bucket_seconds: bSec,
      routing_strategy: db.strategy,
      outbox_backlog: 0,
      books: {
        balanced: true,
        checks_run: 8,
        journals: db.baseStats.journals,
        checked_at: iso(nowMs()),
        totals: [{ currency: 'INR', debits: db.baseStats.totalCaptured, credits: db.baseStats.totalCaptured }],
        violations: [],
      },
      volume: {
        total: db.baseStats.totalCreated,
        captured: db.baseStats.totalCapturedCount,
        failed: db.baseStats.totalFailed,
        capture_rate: db.baseStats.totalCapturedCount / (db.baseStats.totalCapturedCount + db.baseStats.totalFailed),
        captured_amount: db.baseStats.totalCaptured,
      },
      psps,
      traffic: db.buckets,
      attention: {
        unknown_count: unknowns.length,
        unknown_refund_count: 0,
        stuck_capture_count: 0,
        review_count: 0,
        open_recon_breaks: openBreaks,
        items: unknowns.map((p) => ({
          payment_id: p.id, kind: 'payment', since: p.created_at, amount: p.amount,
          currency: p.currency, psp: p.psp, poll_count: p.poll_count ?? 1,
          next_poll_at: p.next_poll_at ?? iso(nowMs() + 15000), manual_review: false,
          reason: p.reason || p.failure_code || 'Awaiting authoritative PSP poll',
        })),
      },
    };
  }

  function handle(path, opts = {}) {
    const method = (opts.method || 'GET').toUpperCase();
    const url = new URL(path, 'https://sandbox.local');
    const p = url.pathname;

    if (p === '/admin/overview' && method === 'GET') {
      advanceTick();
      return buildOverview(url);
    }

    if (p === '/admin/routing' && method === 'GET') {
      return { psps: PSPS.map((id) => ({ psp: id })) };
    }

    if (p === '/admin/routing/strategy' && method === 'PUT') {
      const body = opts.body ? JSON.parse(opts.body) : {};
      if (body.strategy) db.strategy = body.strategy;
      return { routing_strategy: db.strategy };
    }

    if (p === '/admin/routing/reset' && method === 'POST') {
      db.pspBreakerReset = true;
      return { reset: true };
    }

    if (p === '/admin/resolver/run' && method === 'POST') {
      const unknowns = db.payments.filter((x) => x.status === 'UNKNOWN');
      for (const u of unknowns) {
        u.status = 'CAPTURED';
        u.psp_reference = `${u.psp === 'PSP_C' ? 'PC' : 'PA'}-poll-${u.id.slice(-4)}`;
        u.captured_amount = u.amount;
        u.fee_amount = Math.round(u.amount * 0.02);
        u.failure_code = null;
        u.updated_at = iso(nowMs());
        u.attempts[0] = { ...u.attempts[0], status: 'SUCCEEDED', psp_reference: u.psp_reference, poll_count: (u.attempts[0].poll_count || 1) + 1, error_code: null };
        db.baseStats.totalCapturedCount += 1;
        db.baseStats.totalCaptured += u.captured_amount;
        db.baseStats.totalMerchPayable += (u.captured_amount - u.fee_amount);
        db.baseStats.totalFeeRev += u.fee_amount;
        db.baseStats.journals += 1;
      }
      return { examined: unknowns.length };
    }

    if (p === '/admin/payments/counts' && method === 'GET') {
      const c = {
        CAPTURED: db.baseStats.totalCapturedCount - 2,
        UNKNOWN: db.payments.filter((x) => x.status === 'UNKNOWN').length,
        FAILED: db.baseStats.totalFailed,
        REFUNDED: 1,
        PARTIALLY_REFUNDED: 1,
        AUTHORIZED: 0,
        PROCESSING: 0,
      };
      return c;
    }

    if (p === '/admin/payments' && method === 'GET') {
      const st = url.searchParams.get('status') || '';
      const q = (url.searchParams.get('q') || '').trim().toLowerCase();
      const lim = +(url.searchParams.get('limit') || 50);
      let rows = db.payments;
      if (st) rows = rows.filter((x) => x.status === st);
      if (q) rows = rows.filter((x) => x.id.toLowerCase().includes(q) || (x.psp_reference || '').toLowerCase().includes(q) || (x.merchant_reference || '').toLowerCase().includes(q));
      return rows.slice(0, lim);
    }

    if (p.startsWith('/admin/payments/') && method === 'GET') {
      const id = decodeURIComponent(p.slice('/admin/payments/'.length));
      const found = db.payments.find((x) => x.id === id) || db.payments[0];
      return {
        payment: found,
        ledger: journalLinesFor(found),
        refunds: found.refunds || [],
      };
    }

    if (p === '/admin/ledger/balances' && method === 'GET') {
      const a = Math.round(db.baseStats.totalCaptured * 0.14);
      const b = Math.round(db.baseStats.totalCaptured * 0.78);
      const c = db.baseStats.totalCaptured - a - b;
      return [
        { code: 'PSP_A_RECEIVABLE_INR', type: 'ASSET', currency: 'INR', balance: a },
        { code: 'PSP_B_RECEIVABLE_INR', type: 'ASSET', currency: 'INR', balance: b },
        { code: 'PSP_C_RECEIVABLE_INR', type: 'ASSET', currency: 'INR', balance: c },
        { code: 'MERCHANT_0042_PAYABLE_INR', type: 'LIABILITY', currency: 'INR', balance: -db.baseStats.totalMerchPayable },
        { code: 'PLATFORM_FEE_REVENUE_INR', type: 'REVENUE', currency: 'INR', balance: -db.baseStats.totalFeeRev },
      ];
    }

    if (p === '/admin/recon/runs' && method === 'GET') {
      return db.reconRuns;
    }

    if (p === '/admin/recon/runs' && method === 'POST') {
      const body = opts.body ? JSON.parse(opts.body) : {};
      const list = body.psp ? [body.psp] : PSPS;
      const created = list.map((psp, i) => ({
        id: `rec-${psp.toLowerCase()}-${nowMs()}-${i}`,
        psp,
        settlement_date: body.date || iso(nowMs() - 86400000).slice(0, 10),
        status: 'COMPLETED',
        started_at: iso(nowMs()),
        file_rows: psp === 'PSP_B' ? 840 : 120,
        matched: psp === 'PSP_B' ? 840 : 119,
        missing_in_ledger: 0,
        auto_resolved: 0,
        missing_in_psp: psp === 'PSP_B' ? 0 : 1,
        amount_mismatch: 0,
        error: null,
        breaks: psp === 'PSP_B' ? [] : [{ bucket: 'MISSING_IN_PSP', psp_reference: `${psp.slice(-1)}-new-01`, payment_id: db.payments[0]?.id, ledger_amount: 100000, psp_amount: null, details: 'In-flight cutoff window' }],
      }));
      db.reconRuns = created.concat(db.reconRuns).slice(0, 20);
      return created;
    }

    if (p.startsWith('/admin/recon/runs/') && method === 'GET') {
      const runId = decodeURIComponent(p.slice('/admin/recon/runs/'.length));
      const bucket = url.searchParams.get('bucket') || '';
      const offset = +(url.searchParams.get('offset') || 0);
      const limit = +(url.searchParams.get('limit') || 200);
      const run = db.reconRuns.find((r) => r.id === runId) || db.reconRuns[0];
      const all = run.breaks || [];
      const items = bucket ? all.filter((b) => b.bucket === bucket) : all;
      return { run, offset, limit, total: items.length, items: items.slice(offset, offset + limit) };
    }

    return {};
  }

  window.LedgerSandbox = { handle };
})();
