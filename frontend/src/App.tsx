import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ApiError, api } from './api';
import {
  formatDateTimeUtc,
  formatExpiryCountdown,
  formatInr,
  formatRelative,
  formatTime,
  prettyJson,
  shortId,
} from './format';
import type {
  AdminCredentials,
  InventoryItemResponse,
  JobRecord,
  OrderDetailResponse,
  OrderEventLogEntry,
  OrderStatus,
  OrderSummary,
} from './types';

type Tab = 'orders' | 'inventory' | 'dlq' | 'demo';
type PollInterval = 2000 | 5000 | 15000 | 0;

const STATUS_FILTERS: Array<OrderStatus | 'ALL'> = [
  'ALL',
  'STOCK_RESERVED',
  'PAYMENT_PENDING',
  'PAID',
  'SHIPPED',
  'FAILED',
  'CANCELLED',
];

export function App() {
  const [activeTab, setActiveTab] = useState<Tab>('orders');
  const [pollMs, setPollMs] = useState<PollInterval>(5000);
  const [lastSync, setLastSync] = useState<string | null>(null);
  const [syncError, setSyncError] = useState<string | null>(null);
  const [isColdStarting, setIsColdStarting] = useState(false);
  const [isTabVisible, setIsTabVisible] = useState(() =>
    typeof document !== 'undefined' ? !document.hidden : true,
  );

  const [orders, setOrders] = useState<OrderSummary[]>([]);
  const [inventory, setInventory] = useState<InventoryItemResponse[]>([]);
  const [deadJobs, setDeadJobs] = useState<JobRecord[]>([]);
  const [carrierFailMode, setCarrierFailMode] = useState<boolean>(false);

  const [statusFilter, setStatusFilter] = useState<OrderStatus | 'ALL'>('ALL');
  const [searchQuery, setSearchQuery] = useState('');
  const [selectedOrderId, setSelectedOrderId] = useState<string | null>(null);
  const [selectedDetail, setSelectedDetail] = useState<OrderDetailResponse | null>(null);
  const [selectedEvents, setSelectedEvents] = useState<OrderEventLogEntry[]>([]);
  const [inspectorLoading, setInspectorLoading] = useState(false);
  const [inspectorError, setInspectorError] = useState<string | null>(null);
  const [copiedId, setCopiedId] = useState<string | null>(null);

  // Admin credentials stay strictly in React memory (never persisted to Web Storage).
  const [creds, setCreds] = useState<AdminCredentials | null>(null);
  const [showAuthModal, setShowAuthModal] = useState(false);
  const [authUser, setAuthUser] = useState('');
  const [authPass, setAuthPass] = useState('');

  const [notice, setNotice] = useState<{ kind: 'success' | 'error' | 'info'; text: string } | null>(null);
  const [busy, setBusy] = useState(false);

  // Order composer state (Demo tab)
  const [newCustomerId, setNewCustomerId] = useState('cust-ops-1');
  const [newSku, setNewSku] = useState('');
  const [newQty, setNewQty] = useState(1);
  const [newIdemKey, setNewIdemKey] = useState(() => `demo-${crypto.randomUUID().slice(0, 8)}`);

  const [restockSku, setRestockSku] = useState('');
  const [restockQty, setRestockQty] = useState(10);

  const timerRef = useRef<number | null>(null);
  const coldStartTimerRef = useRef<number | null>(null);
  const copyTimerRef = useRef<number | null>(null);
  const hasLoadedOnceRef = useRef(false);
  const inspectorReqIdRef = useRef(0);
  const selectedOrderIdRef = useRef<string | null>(null);
  const loadedOrderIdRef = useRef<string | null>(null);

  useEffect(() => {
    selectedOrderIdRef.current = selectedOrderId;
  }, [selectedOrderId]);

  const showNotice = useCallback((kind: 'success' | 'error' | 'info', text: string) => {
    setNotice({ kind, text });
  }, []);

  const refreshData = useCallback(async () => {
    // Show calm cold-start indicator if initial wake-up takes > 3s.
    if (!hasLoadedOnceRef.current && coldStartTimerRef.current === null) {
      coldStartTimerRef.current = window.setTimeout(() => {
        if (!hasLoadedOnceRef.current) {
          setIsColdStarting(true);
        }
      }, 3000);
    }

    try {
      const [orderList, invList] = await Promise.all([
        api.listOrders(),
        api.listInventory(),
      ]);
      hasLoadedOnceRef.current = true;
      if (coldStartTimerRef.current !== null) {
        window.clearTimeout(coldStartTimerRef.current);
        coldStartTimerRef.current = null;
      }
      setIsColdStarting(false);
      setOrders(orderList);
      setInventory(invList);
      setNewSku((prev) => prev || invList[0]?.sku || '');
      setRestockSku((prev) => prev || invList[0]?.sku || '');
      // Auto-select the first order on initial load so the Inspector isn't empty.
      setSelectedOrderId((prev) => {
        if (prev && orderList.some((o) => o.id === prev)) {
          return prev;
        }
        return orderList[0]?.id ?? null;
      });

      if (creds) {
        try {
          const [jobs, carrier] = await Promise.all([
            api.listDeadJobs(creds),
            api.getCarrierState(creds),
          ]);
          setDeadJobs(jobs);
          setCarrierFailMode(carrier.failMode);
        } catch (err) {
          if (err instanceof ApiError && err.status === 401) {
            setCreds(null);
            setDeadJobs([]);
            showNotice('error', 'Invalid admin credentials. Please sign in again.');
          }
        }
      }

      setSyncError(null);
      setLastSync(new Date().toISOString());
    } catch (err) {
      if (coldStartTimerRef.current !== null) {
        window.clearTimeout(coldStartTimerRef.current);
        coldStartTimerRef.current = null;
      }
      const isColdWakeError =
        !hasLoadedOnceRef.current ||
        !(err instanceof ApiError) ||
        err.status === 502 ||
        err.status === 503 ||
        err.status === 504;
      if (isColdWakeError) {
        setIsColdStarting(true);
        setSyncError(null);
      } else {
        setIsColdStarting(false);
        setSyncError(err instanceof Error ? err.message : 'Backend unreachable');
      }
    }
  }, [creds, showNotice]);

  const refreshSelectedOrder = useCallback(async (orderId: string | null) => {
    const reqId = ++inspectorReqIdRef.current;
    if (!orderId) {
      loadedOrderIdRef.current = null;
      setSelectedDetail(null);
      setSelectedEvents([]);
      setInspectorLoading(false);
      setInspectorError(null);
      return;
    }

    const isSwitchingOrder = loadedOrderIdRef.current !== orderId;
    if (isSwitchingOrder) {
      setSelectedDetail(null);
      setSelectedEvents([]);
      setInspectorLoading(true);
      setInspectorError(null);
    }

    try {
      const [detail, events] = await Promise.all([
        api.getOrder(orderId),
        api.getOrderEvents(orderId),
      ]);
      // Ignore stale responses if the user selected another order while in flight.
      if (reqId !== inspectorReqIdRef.current || selectedOrderIdRef.current !== orderId) {
        return;
      }
      loadedOrderIdRef.current = orderId;
      setSelectedDetail(detail);
      setSelectedEvents(events);
      setInspectorError(null);
    } catch (err) {
      if (reqId !== inspectorReqIdRef.current || selectedOrderIdRef.current !== orderId) {
        return;
      }
      if (isSwitchingOrder) {
        setInspectorError(err instanceof Error ? err.message : 'Failed to load order details');
      }
    } finally {
      if (reqId === inspectorReqIdRef.current) {
        setInspectorLoading(false);
      }
    }
  }, []);

  useEffect(() => {
    void refreshData();
  }, [refreshData]);

  useEffect(() => {
    void refreshSelectedOrder(selectedOrderId);
  }, [selectedOrderId, refreshSelectedOrder]);

  useEffect(() => {
    function handleVisibilityChange() {
      const visible = !document.hidden;
      setIsTabVisible(visible);
      if (visible) {
        void refreshData();
        if (selectedOrderIdRef.current) {
          void refreshSelectedOrder(selectedOrderIdRef.current);
        }
      }
    }
    document.addEventListener('visibilitychange', handleVisibilityChange);
    return () => {
      document.removeEventListener('visibilitychange', handleVisibilityChange);
    };
  }, [refreshData, refreshSelectedOrder]);

  useEffect(() => {
    if (timerRef.current) {
      window.clearInterval(timerRef.current);
      timerRef.current = null;
    }
    if (pollMs > 0 && isTabVisible) {
      timerRef.current = window.setInterval(() => {
        void refreshData();
        if (selectedOrderIdRef.current) {
          void refreshSelectedOrder(selectedOrderIdRef.current);
        }
      }, pollMs);
    }
    return () => {
      if (timerRef.current) window.clearInterval(timerRef.current);
    };
  }, [pollMs, isTabVisible, refreshData, refreshSelectedOrder]);

  useEffect(() => {
    return () => {
      if (coldStartTimerRef.current !== null) window.clearTimeout(coldStartTimerRef.current);
      if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current);
    };
  }, []);

  const statusCounts = useMemo(() => {
    const counts: Record<OrderStatus | 'ALL', number> = {
      ALL: orders.length,
      CREATED: 0,
      STOCK_RESERVED: 0,
      PAYMENT_PENDING: 0,
      PAID: 0,
      SHIPPED: 0,
      FAILED: 0,
      CANCELLED: 0,
    };
    for (const o of orders) {
      counts[o.status] += 1;
    }
    return counts;
  }, [orders]);

  async function handleCopyId(id: string, e: React.MouseEvent) {
    e.stopPropagation();
    try {
      await navigator.clipboard.writeText(id);
      setCopiedId(id);
      if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current);
      copyTimerRef.current = window.setTimeout(() => setCopiedId(null), 1500);
    } catch {
      showNotice('info', `Order ID: ${id}`);
    }
  }

  const filteredOrders = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    return orders.filter((o) => {
      if (statusFilter !== 'ALL' && o.status !== statusFilter) {
        return false;
      }
      if (!q) return true;
      return (
        o.id.toLowerCase().includes(q) ||
        o.customerId.toLowerCase().includes(q) ||
        (o.paymentRefMasked ?? '').toLowerCase().includes(q)
      );
    });
  }, [orders, statusFilter, searchQuery]);

  const metrics = useMemo(() => {
    const active = orders.filter(
      (o) => o.status === 'CREATED' || o.status === 'STOCK_RESERVED' || o.status === 'PAYMENT_PENDING',
    ).length;
    const shipped = orders.filter((o) => o.status === 'SHIPPED').length;
    const reservedUnits = inventory.reduce((sum, item) => sum + item.reserved, 0);
    return { active, reservedUnits, shipped, dead: deadJobs.length };
  }, [orders, inventory, deadJobs]);

  function requireCreds(): AdminCredentials | null {
    if (creds) return creds;
    setShowAuthModal(true);
    showNotice('info', 'Enter Admin Basic Auth credentials to access protected job and demo endpoints.');
    return null;
  }

  function handleSaveCreds(e: React.FormEvent) {
    e.preventDefault();
    const next: AdminCredentials = { username: authUser.trim(), password: authPass };
    setCreds(next);
    setAuthPass('');
    setShowAuthModal(false);
    showNotice('info', 'Verifying admin credentials…');
  }

  function handleClearCreds() {
    setCreds(null);
    setDeadJobs([]);
    setAuthUser('');
    setAuthPass('');
    setShowAuthModal(false);
    showNotice('info', 'Admin credentials cleared.');
  }

  async function handleStartPayment(orderId: string) {
    setBusy(true);
    try {
      const res = await api.startPayment(orderId);
      showNotice('success', `Payment started — ref ${res.paymentRef}`);
      await Promise.all([refreshData(), refreshSelectedOrder(orderId)]);
    } catch (err) {
      showNotice('error', err instanceof Error ? err.message : 'Failed to start payment');
    } finally {
      setBusy(false);
    }
  }

  async function handleCancelOrder(orderId: string) {
    setBusy(true);
    try {
      await api.cancelOrder(orderId);
      showNotice('success', `Order ${shortId(orderId)} cancelled and stock released.`);
      await Promise.all([refreshData(), refreshSelectedOrder(orderId)]);
    } catch (err) {
      showNotice('error', err instanceof Error ? err.message : 'Failed to cancel order');
    } finally {
      setBusy(false);
    }
  }

  async function handleCreateOrder(e: React.FormEvent) {
    e.preventDefault();
    if (!newSku) return;
    setBusy(true);
    try {
      const created = await api.createOrder(
        newCustomerId.trim(),
        [{ sku: newSku, quantity: Number(newQty) }],
        newIdemKey.trim(),
      );
      showNotice('success', `Order ${shortId(created.id)} reserved (${created.status}).`);
      setSelectedOrderId(created.id);
      setActiveTab('orders');
      setNewIdemKey(`demo-${crypto.randomUUID().slice(0, 8)}`);
      await Promise.all([refreshData(), refreshSelectedOrder(created.id)]);
    } catch (err) {
      if (err instanceof ApiError && err.status === 409 && err.problem?.orderId) {
        setSelectedOrderId(err.problem.orderId);
        await Promise.all([refreshData(), refreshSelectedOrder(err.problem.orderId)]);
      }
      showNotice('error', err instanceof Error ? err.message : 'Failed to create order');
    } finally {
      setBusy(false);
    }
  }

  async function handleDemoWebhook(kind: 'succeed' | 'fail' | 'duplicate') {
    const auth = requireCreds();
    if (!auth) return;
    if (!selectedOrderId) {
      showNotice('info', 'Select an order in the Orders tab first.');
      return;
    }
    setBusy(true);
    try {
      const res = await api.sendDemoWebhook(selectedOrderId, kind, auth);
      showNotice('success', `Webhook (${kind}) → ${res.outcome} (${res.orderStatus})`);
      await Promise.all([refreshData(), refreshSelectedOrder(selectedOrderId)]);
    } catch (err) {
      showNotice('error', err instanceof Error ? err.message : 'Webhook trigger failed');
    } finally {
      setBusy(false);
    }
  }

  async function handleToggleCarrier(fail: boolean) {
    const auth = requireCreds();
    if (!auth) return;
    setBusy(true);
    try {
      const res = await api.setCarrierFailMode(fail, auth);
      setCarrierFailMode(res.failMode);
      showNotice(
        res.failMode ? 'info' : 'success',
        res.failMode
          ? 'Fake carrier set to FAIL mode — label jobs will retry 5× and move to DLQ.'
          : 'Fake carrier restored to HEALTHY mode.',
      );
    } catch (err) {
      showNotice('error', err instanceof Error ? err.message : 'Failed to toggle carrier');
    } finally {
      setBusy(false);
    }
  }

  async function handleRetryJob(jobId: string) {
    const auth = requireCreds();
    if (!auth) return;
    setBusy(true);
    try {
      await api.retryJob(jobId, auth);
      showNotice('success', `Job ${shortId(jobId)} re-queued (PENDING).`);
      await refreshData();
    } catch (err) {
      showNotice('error', err instanceof Error ? err.message : 'Retry failed');
    } finally {
      setBusy(false);
    }
  }

  async function handleRestock(sku: string, qty: number) {
    const auth = requireCreds();
    if (!auth) return;
    setBusy(true);
    try {
      await api.restock(sku, qty, auth);
      showNotice('success', `Added ${qty} units to ${sku}.`);
      await refreshData();
    } catch (err) {
      showNotice('error', err instanceof Error ? err.message : 'Restock failed');
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="app-shell">
      <header className="topbar">
        <div className="topbar-inner">
          <div className="brand">
            <div className="brand-mark" aria-hidden="true">
              <svg width="14" height="14" viewBox="0 0 16 16" fill="none">
                <path d="M2 5.5L8 2L14 5.5V10.5L8 14L2 10.5V5.5Z" stroke="#FFFFFF" strokeWidth="1.6" />
                <path d="M2 5.5L8 9L14 5.5" stroke="#93C5FD" strokeWidth="1.4" />
                <path d="M8 9V14" stroke="#FFFFFF" strokeWidth="1.4" />
              </svg>
            </div>
            <span className="brand-title">Fulfillment Engine</span>
            <span className="brand-env">OPS CONSOLE</span>
          </div>

          <div className="topbar-controls">
            <span className="live-indicator">
              <span
                className={`live-dot ${
                  syncError ? 'error' : isColdStarting ? '' : pollMs > 0 && isTabVisible ? 'active' : ''
                }`}
              />
              {syncError
                ? 'Offline'
                : isColdStarting
                  ? 'Waking…'
                  : pollMs === 0
                    ? 'Manual'
                    : !isTabVisible
                      ? 'Paused'
                      : `Live · ${pollMs / 1000}s`}
            </span>

            <select
              className="select"
              aria-label="Polling interval"
              value={pollMs}
              onChange={(e) => setPollMs(Number(e.target.value) as PollInterval)}
            >
              <option value={2000}>Poll: 2s</option>
              <option value={5000}>Poll: 5s</option>
              <option value={15000}>Poll: 15s</option>
              <option value={0}>Poll: Manual</option>
            </select>

            <button className="btn btn-sm" onClick={() => void refreshData()}>
              Refresh
            </button>

            <button
              className={`btn btn-sm ${creds ? 'btn-success' : ''}`}
              onClick={() => setShowAuthModal(true)}
            >
              {creds ? `Admin: ${creds.username}` : 'Admin Auth'}
            </button>
          </div>
        </div>
      </header>

      <nav className="nav-bar" aria-label="Primary sections">
        <div className="nav-inner">
          <div className="tabs">
            <button
              className={`tab-btn ${activeTab === 'orders' ? 'active' : ''}`}
              onClick={() => setActiveTab('orders')}
            >
              Orders
            </button>
            <button
              className={`tab-btn ${activeTab === 'inventory' ? 'active' : ''}`}
              onClick={() => setActiveTab('inventory')}
            >
              Inventory
            </button>
            <button
              className={`tab-btn ${activeTab === 'dlq' ? 'active' : ''}`}
              onClick={() => setActiveTab('dlq')}
            >
              Dead Jobs (DLQ)
              {deadJobs.length > 0 && <span className="count-pill">{deadJobs.length}</span>}
            </button>
            <button
              className={`tab-btn ${activeTab === 'demo' ? 'active' : ''}`}
              onClick={() => setActiveTab('demo')}
            >
              Demo Controls
            </button>
          </div>
          <span className="sync-meta">
            {lastSync ? `Synced ${formatTime(lastSync)} UTC` : 'Syncing…'}
          </span>
        </div>
      </nav>

      <main className="main">
        {isColdStarting && (
          <div className="banner info">
            <span>Connecting to backend (free-tier cold start may take ~60s)…</span>
            <button className="btn btn-sm" onClick={() => void refreshData()}>
              Retry
            </button>
          </div>
        )}

        {syncError && !isColdStarting && (
          <div className="banner error">
            <span>Unable to reach backend API: {syncError}</span>
            <button className="btn btn-sm" onClick={() => void refreshData()}>
              Retry
            </button>
          </div>
        )}

        {notice && (
          <div className={`banner ${notice.kind}`}>
            <span>{notice.text}</span>
            <button className="btn btn-sm" onClick={() => setNotice(null)}>
              Dismiss
            </button>
          </div>
        )}

        {/* Compact 4-Metric KPI Strip */}
        <section className="kpi-strip" aria-label="Summary metrics">
          <div className="kpi-card kpi-active">
            <span className="kpi-label">
              <span className="kpi-label-left">
                <span className="kpi-dot dot-active" aria-hidden="true" />
                Active Orders
              </span>
            </span>
            <span className="kpi-value">{metrics.active}</span>
            <span className="kpi-sub">CREATED / RESERVED / PAYMENT_PENDING</span>
          </div>
          <div className="kpi-card kpi-reserved">
            <span className="kpi-label">
              <span className="kpi-label-left">
                <span className="kpi-dot dot-reserved" aria-hidden="true" />
                Reserved Units
              </span>
            </span>
            <span className="kpi-value">{metrics.reservedUnits}</span>
            <span className="kpi-sub">Held across {inventory.length} SKUs</span>
          </div>
          <div className="kpi-card kpi-shipped">
            <span className="kpi-label">
              <span className="kpi-label-left">
                <span className="kpi-dot dot-shipped" aria-hidden="true" />
                Shipped
              </span>
            </span>
            <span className="kpi-value">{metrics.shipped}</span>
            <span className="kpi-sub">Completed label + stock consumed</span>
          </div>
          {creds ? (
            <div className={`kpi-card ${metrics.dead > 0 ? 'kpi-dlq-alert' : 'kpi-dlq'}`}>
              <span className="kpi-label">
                <span className="kpi-label-left">
                  <span
                    className={`kpi-dot ${metrics.dead > 0 ? 'dot-dlq-alert' : 'dot-dlq'}`}
                    aria-hidden="true"
                  />
                  Dead Jobs (DLQ)
                </span>
              </span>
              <span className={`kpi-value ${metrics.dead > 0 ? 'danger' : ''}`}>{metrics.dead}</span>
              <span className="kpi-sub">Exhausted 5 retries</span>
            </div>
          ) : (
            <button
              type="button"
              className="kpi-card kpi-dlq kpi-clickable"
              onClick={() => setShowAuthModal(true)}
              aria-label="Sign in with Admin Basic Auth to view Dead Jobs"
            >
              <span className="kpi-label">
                <span className="kpi-label-left">
                  <span className="kpi-dot dot-dlq" aria-hidden="true" />
                  Dead Jobs (DLQ)
                </span>
                <span className="kpi-lock" aria-hidden="true">
                  <svg width="13" height="13" viewBox="0 0 16 16" fill="none">
                    <rect x="3" y="7" width="10" height="7" rx="1.5" stroke="currentColor" strokeWidth="1.4" />
                    <path d="M5.25 7V5a2.75 2.75 0 115.5 0v2" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" />
                  </svg>
                </span>
              </span>
              <span className="kpi-value">—</span>
              <span className="kpi-sub">Admin auth required · Click to sign in</span>
            </button>
          )}
        </section>

        {/* TAB 1: ORDERS & LIVE EVENT TIMELINE */}
        {activeTab === 'orders' && (
          <div className="split-pane">
            <section className="card">
              <div className="card-header">
                <h2 className="card-title">Orders</h2>
                <button className="btn btn-primary btn-sm" onClick={() => setActiveTab('demo')}>
                  + New Order
                </button>
              </div>

              <div className="toolbar">
                <div className="chip-row">
                  {STATUS_FILTERS.map((st) => (
                    <button
                      key={st}
                      className={`chip ${statusFilter === st ? 'active' : ''}`}
                      onClick={() => setStatusFilter(st)}
                    >
                      {st === 'ALL' ? 'All' : st} ({statusCounts[st]})
                    </button>
                  ))}
                </div>
                <input
                  className="input"
                  style={{ width: 200 }}
                  placeholder="Filter ID, customer, ref…"
                  value={searchQuery}
                  onChange={(e) => setSearchQuery(e.target.value)}
                />
              </div>

              <div className="table-wrap">
                {filteredOrders.length === 0 ? (
                  <div className="empty-state">
                    No orders match this view. Create one in <strong>Demo Controls</strong>.
                  </div>
                ) : (
                  <table>
                    <thead>
                      <tr>
                        <th>Order ID</th>
                        <th>Customer</th>
                        <th>Status</th>
                        <th className="num">Total</th>
                        <th>Updated</th>
                      </tr>
                    </thead>
                    <tbody>
                      {filteredOrders.map((order) => (
                        <tr
                          key={order.id}
                          className={`clickable ${selectedOrderId === order.id ? 'selected' : ''}`}
                          onClick={() => setSelectedOrderId(order.id)}
                        >
                          <td className="mono">
                            <span className="id-cell">
                              <span title={order.id}>{shortId(order.id)}</span>
                              <button
                                type="button"
                                className={`copy-btn ${copiedId === order.id ? 'copied' : ''}`}
                                title="Copy full Order ID"
                                aria-label={`Copy order ID ${order.id}`}
                                onClick={(e) => void handleCopyId(order.id, e)}
                              >
                                {copiedId === order.id ? (
                                  'Copied!'
                                ) : (
                                  <svg width="12" height="12" viewBox="0 0 16 16" fill="none" aria-hidden="true">
                                    <rect x="5" y="5" width="8.5" height="8.5" rx="1.2" stroke="currentColor" strokeWidth="1.4" />
                                    <path d="M10.5 5V3.7A1.2 1.2 0 009.3 2.5H3.7a1.2 1.2 0 00-1.2 1.2v5.6a1.2 1.2 0 001.2 1.2H5" stroke="currentColor" strokeWidth="1.4" />
                                  </svg>
                                )}
                              </button>
                            </span>
                          </td>
                          <td>{order.customerId}</td>
                          <td>
                            <span className={`status-badge status-${order.status}`}>{order.status}</span>
                          </td>
                          <td className="num mono">{formatInr(order.totalPaise)}</td>
                          <td
                            className="mono"
                            style={{ color: 'var(--ink-secondary)' }}
                            title={formatDateTimeUtc(order.updatedAt)}
                          >
                            <div className="updated-stack">
                              <span>{formatRelative(order.updatedAt)}</span>
                              <span className="updated-sub">{formatTime(order.updatedAt)} UTC</span>
                            </div>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                )}
              </div>
            </section>

            {/* Right Inspector */}
            <aside className="card inspector">
              <div className="card-header">
                <h2 className="card-title">Order Inspector</h2>
                {selectedDetail && (
                  <span className={`status-badge status-${selectedDetail.status}`}>
                    {selectedDetail.status}
                  </span>
                )}
              </div>

              <div className="card-body">
                {inspectorLoading && !selectedDetail ? (
                  <div className="empty-state">Loading order details…</div>
                ) : inspectorError && !selectedDetail ? (
                  <div className="banner error">
                    <span>{inspectorError}</span>
                    <button
                      className="btn btn-sm"
                      onClick={() => void refreshSelectedOrder(selectedOrderId)}
                    >
                      Retry
                    </button>
                  </div>
                ) : !selectedDetail ? (
                  <div className="empty-state">Select an order row to inspect state and timeline.</div>
                ) : (
                  <>
                    <div className="meta-grid">
                      <div className="meta-item">
                        <span className="meta-label">Order ID</span>
                        <span className="meta-val mono id-cell">
                          <span>{selectedDetail.id}</span>
                          <button
                            type="button"
                            className={`copy-btn ${copiedId === selectedDetail.id ? 'copied' : ''}`}
                            title="Copy full Order ID"
                            aria-label={`Copy order ID ${selectedDetail.id}`}
                            onClick={(e) => void handleCopyId(selectedDetail.id, e)}
                          >
                            {copiedId === selectedDetail.id ? (
                              'Copied!'
                            ) : (
                              <svg width="12" height="12" viewBox="0 0 16 16" fill="none" aria-hidden="true">
                                <rect x="5" y="5" width="8.5" height="8.5" rx="1.2" stroke="currentColor" strokeWidth="1.4" />
                                <path d="M10.5 5V3.7A1.2 1.2 0 009.3 2.5H3.7a1.2 1.2 0 00-1.2 1.2v5.6a1.2 1.2 0 001.2 1.2H5" stroke="currentColor" strokeWidth="1.4" />
                              </svg>
                            )}
                          </button>
                        </span>
                      </div>
                      <div className="meta-item">
                        <span className="meta-label">Customer</span>
                        <span className="meta-val">{selectedDetail.customerId}</span>
                      </div>
                      <div className="meta-item">
                        <span className="meta-label">Total</span>
                        <span className="meta-val mono">{formatInr(selectedDetail.totalPaise)}</span>
                      </div>
                      <div className="meta-item">
                        <span className="meta-label">Payment Ref</span>
                        <span className="meta-val mono">{selectedDetail.paymentRef ?? '—'}</span>
                      </div>
                      <div className="meta-item">
                        <span className="meta-label">Idempotency Key</span>
                        <span className="meta-val mono">{selectedDetail.idempotencyKeyMasked ?? '—'}</span>
                      </div>
                      <div className="meta-item">
                        <span className="meta-label">Reservation Expiry</span>
                        <span className="meta-val mono">
                          {selectedDetail.status === 'STOCK_RESERVED' || selectedDetail.status === 'PAYMENT_PENDING'
                            ? formatExpiryCountdown(selectedDetail.expiresAt) ?? '—'
                            : '—'}
                        </span>
                      </div>
                    </div>

                    {selectedDetail.failureReason && (
                      <div className="banner error" style={{ marginBottom: 10 }}>
                        <span>{selectedDetail.failureReason}</span>
                      </div>
                    )}

                    <div className="action-row">
                      {selectedDetail.status === 'STOCK_RESERVED' && (
                        <button
                          className="btn btn-primary btn-sm"
                          disabled={busy}
                          onClick={() => void handleStartPayment(selectedDetail.id)}
                        >
                          Start Payment
                        </button>
                      )}
                      {(selectedDetail.status === 'CREATED' ||
                        selectedDetail.status === 'STOCK_RESERVED' ||
                        selectedDetail.status === 'PAYMENT_PENDING') && (
                        <button
                          className="btn btn-danger btn-sm"
                          disabled={busy}
                          onClick={() => void handleCancelOrder(selectedDetail.id)}
                        >
                          Cancel Order
                        </button>
                      )}
                      {selectedDetail.status === 'PAYMENT_PENDING' && (
                        <>
                          <button
                            className="btn btn-success btn-sm"
                            disabled={busy}
                            onClick={() => void handleDemoWebhook('succeed')}
                          >
                            Webhook: Paid
                          </button>
                          <button
                            className="btn btn-sm"
                            disabled={busy}
                            onClick={() => void handleDemoWebhook('fail')}
                          >
                            Webhook: Fail
                          </button>
                        </>
                      )}
                    </div>

                    {selectedDetail.shipment && (
                      <div className="shipment-box">
                        <strong>Shipment Created ({selectedDetail.shipment.carrier})</strong>
                        <span className="mono">{selectedDetail.shipment.trackingNumber}</span>
                        <div className="label-pill-row">
                          <span className="sim-tag">Simulated Label</span>
                          <span className="label-pill" title="Generated by internal fake carrier">
                            {selectedDetail.shipment.labelUrl}
                          </span>
                        </div>
                      </div>
                    )}

                    <div className="section-heading">Line Items &amp; Reservations</div>
                    <table>
                      <thead>
                        <tr>
                          <th>SKU</th>
                          <th className="num">Qty</th>
                          <th className="num">Unit Price</th>
                          <th>Res.</th>
                        </tr>
                      </thead>
                      <tbody>
                        {selectedDetail.items.map((item) => {
                          const res = selectedDetail.reservations.find((r) => r.sku === item.sku);
                          return (
                            <tr key={item.sku}>
                              <td className="mono">{item.sku}</td>
                              <td className="num mono">{item.quantity}</td>
                              <td className="num mono">{formatInr(item.unitPricePaise)}</td>
                              <td>
                                {res ? (
                                  <span className={`status-badge status-${res.status}`}>{res.status}</span>
                                ) : (
                                  '—'
                                )}
                              </td>
                            </tr>
                          );
                        })}
                      </tbody>
                    </table>

                    <div className="section-heading">Append-Only Event Timeline</div>
                    <div className="timeline">
                      {selectedEvents.length === 0 ? (
                        <div className="empty-state" style={{ padding: 12 }}>
                          No events logged yet.
                        </div>
                      ) : (
                        selectedEvents.map((ev) => (
                          <div key={ev.id} className="timeline-item">
                            <div className="timeline-top">
                              <span className="timeline-seq">
                                #{ev.id} · {formatTime(ev.createdAt)} UTC
                              </span>
                              <span className="timeline-actor">{ev.actor}</span>
                            </div>
                            <div className="timeline-transition">
                              <strong>{ev.eventType}</strong>{' '}
                              <span style={{ color: 'var(--ink-secondary)' }}>
                                ({ev.fromStatus ?? '∅'} → {ev.toStatus})
                              </span>
                            </div>
                            {ev.detailsJson && ev.detailsJson !== '{}' && (
                              <div className="timeline-json">{prettyJson(ev.detailsJson)}</div>
                            )}
                          </div>
                        ))
                      )}
                    </div>
                  </>
                )}
              </div>
            </aside>
          </div>
        )}

        {/* TAB 2: INVENTORY LEVELS */}
        {activeTab === 'inventory' && (
          <section className="card">
            <div className="card-header">
              <h2 className="card-title">Inventory Levels</h2>
              <span className="sync-meta">Invariant: 0 ≤ reserved ≤ on_hand</span>
            </div>
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>SKU</th>
                    <th>Name</th>
                    <th className="num">Unit Price</th>
                    <th className="num">On Hand</th>
                    <th className="num">Reserved</th>
                    <th className="num">Available</th>
                    <th className="num">Action</th>
                  </tr>
                </thead>
                <tbody>
                  {inventory.map((item) => {
                    const pct = item.onHand > 0 ? Math.round((item.available / item.onHand) * 100) : 0;
                    const barClass = item.available === 0 ? 'empty' : item.available < 5 ? 'low' : '';
                    return (
                      <tr key={item.sku}>
                        <td className="mono">{item.sku}</td>
                        <td>{item.name}</td>
                        <td className="num mono">{formatInr(item.unitPricePaise)}</td>
                        <td className="num mono">{item.onHand}</td>
                        <td className="num mono">{item.reserved}</td>
                        <td className="num">
                          <div className="avail-bar-wrap">
                            <span className="mono">{item.available}</span>
                            <div className="avail-track">
                              <div className={`avail-fill ${barClass}`} style={{ width: `${pct}%` }} />
                            </div>
                          </div>
                        </td>
                        <td className="num">
                          <button
                            className="btn btn-sm"
                            disabled={busy}
                            onClick={() => void handleRestock(item.sku, 10)}
                          >
                            +10 Stock
                          </button>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          </section>
        )}

        {/* TAB 3: DEAD JOBS (DLQ) */}
        {activeTab === 'dlq' && (
          <section className="card">
            <div className="card-header">
              <h2 className="card-title">Dead-Letter Queue (DEAD Jobs)</h2>
              {!creds && (
                <button className="btn btn-primary btn-sm" onClick={() => setShowAuthModal(true)}>
                  Unlock with Admin Auth
                </button>
              )}
            </div>
            <div className="table-wrap">
              {!creds ? (
                <div className="empty-state">
                  Admin sign-in is required to view and retry dead-letter jobs.
                </div>
              ) : deadJobs.length === 0 ? (
                <div className="empty-state">
                  No dead jobs. Toggle <strong>Simulate Carrier Outage</strong> in Demo Controls to test 5× retry → DLQ.
                </div>
              ) : (
                <table>
                  <thead>
                    <tr>
                      <th>Job ID</th>
                      <th>Order ID</th>
                      <th>Type</th>
                      <th className="num">Attempts</th>
                      <th>Last Error</th>
                      <th>Updated</th>
                      <th className="num">Action</th>
                    </tr>
                  </thead>
                  <tbody>
                    {deadJobs.map((job) => (
                      <tr key={job.id}>
                        <td className="mono">{shortId(job.id)}</td>
                        <td className="mono">{shortId(job.orderId)}</td>
                        <td>
                          <span className="status-badge status-DEAD">{job.jobType}</span>
                        </td>
                        <td className="num mono">{job.attempts}/5</td>
                        <td className="mono" style={{ maxWidth: 320, color: 'var(--error-ink)' }}>
                          {job.lastError ?? '—'}
                        </td>
                        <td className="mono">{formatRelative(job.updatedAt)}</td>
                        <td className="num">
                          <button
                            className="btn btn-primary btn-sm"
                            disabled={busy}
                            onClick={() => void handleRetryJob(job.id)}
                          >
                            Retry Job
                          </button>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
            </div>
          </section>
        )}

        {/* TAB 4: DEMO CONTROLS */}
        {activeTab === 'demo' && (
          <div className="demo-grid">
            <section className="card">
              <div className="card-header">
                <h2 className="card-title">Create Test Order</h2>
                <span className="sync-meta">Idempotent Reservation</span>
              </div>
              <form className="card-body form-grid" onSubmit={(e) => void handleCreateOrder(e)}>
                <div className="field">
                  <label htmlFor="customerId">Customer ID</label>
                  <input
                    id="customerId"
                    className="input"
                    value={newCustomerId}
                    onChange={(e) => setNewCustomerId(e.target.value)}
                    required
                  />
                </div>
                <div className="inline-row">
                  <div className="field" style={{ flex: 2 }}>
                    <label htmlFor="skuSelect">SKU</label>
                    <select
                      id="skuSelect"
                      className="select"
                      value={newSku}
                      onChange={(e) => setNewSku(e.target.value)}
                    >
                      {inventory.map((i) => (
                        <option key={i.sku} value={i.sku}>
                          {i.sku} — {i.name} ({i.available} avail)
                        </option>
                      ))}
                    </select>
                  </div>
                  <div className="field" style={{ width: 90 }}>
                    <label htmlFor="qtyInput">Qty</label>
                    <input
                      id="qtyInput"
                      type="number"
                      min={1}
                      className="input mono"
                      value={newQty}
                      onChange={(e) => setNewQty(Number(e.target.value))}
                      required
                    />
                  </div>
                </div>
                <div className="field">
                  <label htmlFor="idemInput">Idempotency-Key</label>
                  <div className="inline-row">
                    <input
                      id="idemInput"
                      className="input mono"
                      style={{ flex: 1 }}
                      value={newIdemKey}
                      onChange={(e) => setNewIdemKey(e.target.value)}
                      required
                    />
                    <button
                      type="button"
                      className="btn btn-sm"
                      onClick={() => setNewIdemKey(`demo-${crypto.randomUUID().slice(0, 8)}`)}
                    >
                      Regenerate
                    </button>
                  </div>
                </div>
                <button className="btn btn-primary" type="submit" disabled={busy || !newSku}>
                  Create &amp; Reserve Order
                </button>
              </form>
            </section>

            <section className="card">
              <div className="card-header">
                <h2 className="card-title">Fault Injection &amp; Webhook Triggers</h2>
                <span className="sync-meta">Protected (Basic Auth)</span>
              </div>
              <div className="card-body form-grid">
                <div className="toggle-row">
                  <div>
                    <div style={{ fontWeight: 600 }}>Fake Carrier Status</div>
                    <div style={{ fontSize: 12, color: 'var(--ink-secondary)' }}>
                      {carrierFailMode
                        ? 'Failing — label jobs will retry 5× then enter DLQ'
                        : 'Healthy — label jobs succeed idempotently'}
                    </div>
                  </div>
                  <button
                    className={`btn btn-sm ${carrierFailMode ? 'btn-success' : 'btn-danger'}`}
                    disabled={busy}
                    onClick={() => void handleToggleCarrier(!carrierFailMode)}
                  >
                    {carrierFailMode ? 'Restore Carrier' : 'Simulate Failure'}
                  </button>
                </div>

                <div className="field">
                  <label>Selected Order Webhooks</label>
                  <div className="mono" style={{ fontSize: 11.5, color: 'var(--ink-secondary)' }}>
                    {selectedOrderId ? selectedOrderId : 'None selected — pick an order in the Orders tab'}
                  </div>
                  <div className="action-row" style={{ marginTop: 6, marginBottom: 0 }}>
                    <button
                      className="btn btn-success btn-sm"
                      disabled={busy || !selectedOrderId}
                      onClick={() => void handleDemoWebhook('succeed')}
                    >
                      Send Succeeded
                    </button>
                    <button
                      className="btn btn-danger btn-sm"
                      disabled={busy || !selectedOrderId}
                      onClick={() => void handleDemoWebhook('fail')}
                    >
                      Send Failed
                    </button>
                    <button
                      className="btn btn-sm"
                      disabled={busy || !selectedOrderId}
                      onClick={() => void handleDemoWebhook('duplicate')}
                    >
                      Replay Duplicate
                    </button>
                  </div>
                </div>

                <div className="field" style={{ paddingTop: 10, borderTop: '1px solid var(--border)' }}>
                  <label>Manual Restock</label>
                  <div className="inline-row">
                    <select
                      className="select"
                      style={{ flex: 1 }}
                      value={restockSku}
                      onChange={(e) => setRestockSku(e.target.value)}
                    >
                      {inventory.map((i) => (
                        <option key={i.sku} value={i.sku}>
                          {i.sku}
                        </option>
                      ))}
                    </select>
                    <input
                      type="number"
                      min={1}
                      className="input mono"
                      style={{ width: 80 }}
                      value={restockQty}
                      onChange={(e) => setRestockQty(Number(e.target.value))}
                    />
                    <button
                      className="btn btn-sm"
                      disabled={busy || !restockSku}
                      onClick={() => void handleRestock(restockSku, Number(restockQty))}
                    >
                      Restock
                    </button>
                  </div>
                </div>
              </div>
            </section>
          </div>
        )}
      </main>

      {/* Admin Basic Auth Modal */}
      {showAuthModal && (
        <div className="modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="auth-modal-title">
          <div className="modal">
            <div className="card-header">
              <h2 id="auth-modal-title" className="card-title">
                Admin Basic Auth
              </h2>
              <button className="btn btn-sm" onClick={() => setShowAuthModal(false)}>
                Close
              </button>
            </div>
            <form className="card-body form-grid" onSubmit={handleSaveCreds}>
              <div style={{ fontSize: 12, color: 'var(--ink-secondary)' }}>
                Credentials are kept in memory for this tab only and cleared on refresh. Required for dead-letter job
                retries and demo fault injection.
              </div>
              <div className="field">
                <label htmlFor="auth-user">Username</label>
                <input
                  id="auth-user"
                  className="input"
                  value={authUser}
                  onChange={(e) => setAuthUser(e.target.value)}
                  required
                />
              </div>
              <div className="field">
                <label htmlFor="auth-pass">Password</label>
                <input
                  id="auth-pass"
                  type="password"
                  className="input"
                  value={authPass}
                  onChange={(e) => setAuthPass(e.target.value)}
                  required
                />
              </div>
              <div className="inline-row" style={{ justifyContent: 'space-between', marginTop: 4 }}>
                {creds ? (
                  <button type="button" className="btn btn-danger btn-sm" onClick={handleClearCreds}>
                    Clear Session
                  </button>
                ) : (
                  <span />
                )}
                <button type="submit" className="btn btn-primary btn-sm">
                  Save Credentials
                </button>
              </div>
            </form>
          </div>
        </div>
      )}
    </div>
  );
}
