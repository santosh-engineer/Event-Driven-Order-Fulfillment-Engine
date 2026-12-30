export type OrderStatus =
  | 'CREATED'
  | 'STOCK_RESERVED'
  | 'PAYMENT_PENDING'
  | 'PAID'
  | 'SHIPPED'
  | 'FAILED'
  | 'CANCELLED';

export type JobStatus = 'PENDING' | 'RUNNING' | 'SUCCEEDED' | 'DEAD';
export type JobType = 'CREATE_SHIPPING_LABEL' | 'SEND_NOTIFICATION' | 'REFUND_PAYMENT';

export interface OrderSummary {
  id: string;
  customerId: string;
  status: OrderStatus;
  totalPaise: number;
  paymentRefMasked: string | null;
  failureReason: string | null;
  expiresAt: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface OrderItemRecord {
  sku: string;
  quantity: number;
  unitPricePaise: number;
}

export interface OrderReservationRecord {
  orderId: string;
  sku: string;
  quantity: number;
  status: 'ACTIVE' | 'CONFIRMED' | 'RELEASED' | 'CONSUMED';
  createdAt: string;
  updatedAt: string;
}

export interface ShipmentSummary {
  id: string;
  carrier: string;
  trackingNumber: string;
  labelUrl: string;
  createdAt: string;
}

export interface OrderDetailResponse {
  id: string;
  customerId: string;
  idempotencyKeyMasked: string | null;
  status: OrderStatus;
  totalPaise: number;
  paymentRef: string | null;
  failureReason: string | null;
  expiresAt: string | null;
  createdAt: string;
  updatedAt: string;
  items: OrderItemRecord[];
  reservations: OrderReservationRecord[];
  shipment: ShipmentSummary | null;
}

export interface OrderEventLogEntry {
  id: number;
  orderId: string;
  eventType: string;
  fromStatus: OrderStatus | null;
  toStatus: OrderStatus;
  actor: string;
  detailsJson: string;
  createdAt: string;
}

export interface InventoryItemResponse {
  sku: string;
  name: string;
  unitPricePaise: number;
  onHand: number;
  reserved: number;
  available: number;
  updatedAt: string;
}

export interface JobRecord {
  id: string;
  orderId: string;
  jobType: JobType;
  status: JobStatus;
  attempts: number;
  nextRunAt: string;
  leaseUntil: string | null;
  lastError: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface AdminCredentials {
  username: string;
  password: string;
}

export interface ProblemDetail {
  title?: string;
  status?: number;
  detail?: string;
  orderId?: string;
}
