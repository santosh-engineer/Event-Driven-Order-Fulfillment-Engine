import type {
  AdminCredentials,
  InventoryItemResponse,
  JobRecord,
  OrderDetailResponse,
  OrderEventLogEntry,
  OrderRecord,
  OrderStatus,
  ProblemDetail,
} from './types';

export class ApiError extends Error {
  status: number;
  problem?: ProblemDetail;

  constructor(status: number, message: string, problem?: ProblemDetail) {
    super(message);
    this.status = status;
    this.problem = problem;
  }
}

function authHeader(creds: AdminCredentials | null): Record<string, string> {
  if (!creds || !creds.username || !creds.password) return {};
  return {
    Authorization: `Basic ${btoa(`${creds.username}:${creds.password}`)}`,
  };
}

async function request<T>(
  path: string,
  init: RequestInit = {},
  creds: AdminCredentials | null = null,
): Promise<T> {
  const headers: Record<string, string> = {
    ...(init.body ? { 'Content-Type': 'application/json' } : {}),
    ...authHeader(creds),
    ...(init.headers as Record<string, string> | undefined),
  };

  const res = await fetch(path, { ...init, headers });
  const text = await res.text();
  const parsed = text ? safeJson(text) : undefined;

  if (!res.ok) {
    const pd = parsed as ProblemDetail | undefined;
    const msg = pd?.detail || pd?.title || `HTTP ${res.status}`;
    throw new ApiError(res.status, msg, pd);
  }

  return parsed as T;
}

function safeJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return undefined;
  }
}

export const api = {
  listOrders(status?: OrderStatus | 'ALL'): Promise<OrderRecord[]> {
    const qs = status && status !== 'ALL' ? `?status=${status}&limit=100` : '?limit=100';
    return request<OrderRecord[]>(`/api/v1/orders${qs}`);
  },

  getOrder(id: string): Promise<OrderDetailResponse> {
    return request<OrderDetailResponse>(`/api/v1/orders/${id}`);
  },

  getOrderEvents(id: string): Promise<OrderEventLogEntry[]> {
    return request<OrderEventLogEntry[]>(`/api/v1/orders/${id}/events`);
  },

  listInventory(): Promise<InventoryItemResponse[]> {
    return request<InventoryItemResponse[]>('/api/v1/inventory');
  },

  createOrder(
    customerId: string,
    items: { sku: string; quantity: number }[],
    idempotencyKey: string,
  ): Promise<OrderDetailResponse> {
    return request<OrderDetailResponse>('/api/v1/orders', {
      method: 'POST',
      headers: { 'Idempotency-Key': idempotencyKey },
      body: JSON.stringify({ customerId, items }),
    });
  },

  startPayment(orderId: string): Promise<{ orderId: string; status: OrderStatus; paymentRef: string; totalPaise: number }> {
    return request(`/api/v1/orders/${orderId}/payment`, { method: 'POST' });
  },

  cancelOrder(orderId: string): Promise<OrderRecord> {
    return request(`/api/v1/orders/${orderId}/cancel`, { method: 'POST' });
  },

  listDeadJobs(creds: AdminCredentials): Promise<JobRecord[]> {
    return request<JobRecord[]>('/api/v1/jobs?status=DEAD&limit=100', {}, creds);
  },

  retryJob(jobId: string, creds: AdminCredentials): Promise<{ jobId: string; status: string }> {
    return request(`/api/v1/jobs/${jobId}/retry`, { method: 'POST' }, creds);
  },

  getCarrierState(creds: AdminCredentials): Promise<{ failMode: boolean }> {
    return request('/api/v1/demo/carrier', {}, creds);
  },

  setCarrierFailMode(fail: boolean, creds: AdminCredentials): Promise<{ failMode: boolean }> {
    return request('/api/v1/demo/carrier', { method: 'POST', body: JSON.stringify({ fail }) }, creds);
  },

  sendDemoWebhook(
    orderId: string,
    kind: 'succeed' | 'fail' | 'duplicate',
    creds: AdminCredentials,
  ): Promise<{ outcome: string; orderId: string; orderStatus: string }> {
    return request(`/api/v1/demo/orders/${orderId}/webhook/${kind}`, { method: 'POST' }, creds);
  },

  restock(sku: string, quantity: number, creds: AdminCredentials): Promise<{ sku: string; added: number }> {
    return request('/api/v1/demo/restock', { method: 'POST', body: JSON.stringify({ sku, quantity }) }, creds);
  },
};
