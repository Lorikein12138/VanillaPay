import { createFileRoute, lazyRouteComponent } from '@tanstack/react-router'

export const Route = createFileRoute('/')({
  validateSearch: (search: Record<string, unknown>): { lang?: 'en' } => search.lang === 'en' ? { lang: 'en' } : {},
  component: lazyRouteComponent(() => import('@/features/home/HomePage'), 'HomePage'),
})
