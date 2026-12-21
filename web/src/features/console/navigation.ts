import { Bell, ChartNoAxesCombined, ClipboardList, CreditCard, Layers, Search, Settings, ShoppingBag, Store } from 'lucide-react'

export const consoleNavigation = [
  { key: 'overview', path: '/console', icon: ChartNoAxesCombined, enabled: true },
  { key: 'merchants', path: '/console/merchants', icon: Store, enabled: true },
  { key: 'orders', path: '/console/orders', icon: ShoppingBag, enabled: true },
  { key: 'plans', path: '/console/plans', icon: Layers, enabled: true },
  { key: 'announcements', path: '/console/announcements', icon: Bell, enabled: true },
  { key: 'purchases', path: '/console/purchases', icon: CreditCard, enabled: true },
  { key: 'settings', path: '/console/settings', icon: Settings, enabled: true },
  { key: 'seo', path: '/console/seo', icon: Search, enabled: true },
  { key: 'auditLogs', path: '/console/audit-logs', icon: ClipboardList, enabled: true },
] as const
