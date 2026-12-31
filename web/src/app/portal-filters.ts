import type { operations } from '@/api/schema'
import type { ConsoleAuditQuery } from '@/api/client'

export type MerchantAuditFilters = Pick<
  NonNullable<operations['get_api_v1_merchant_audit_logs']['parameters']['query']>, 'start' | 'end' | 'action' | 'result'
>
export type AuditFilters = MerchantAuditFilters & Pick<ConsoleAuditQuery, 'merchant_id' | 'actor_role'>

export type OrderFilters = Pick<NonNullable<operations['get_api_v1_merchant_orders']['parameters']['query']>, 'status' | 'channel' | 'start' | 'end' | 'query'>
export type ReceiptFilters = Pick<NonNullable<operations['get_api_v1_merchant_receipts']['parameters']['query']>, 'start' | 'end' | 'channel' | 'match_state'>
export type MerchantFilters = Pick<NonNullable<operations['get_api_v1_console_merchants']['parameters']['query']>, 'query' | 'banned' | 'subscription_active' | 'approval_state'>
export type PurchaseFilters = Pick<NonNullable<operations['get_api_v1_console_purchases']['parameters']['query']>, 'start' | 'end' | 'state' | 'merchant_id' | 'plan_id'>
