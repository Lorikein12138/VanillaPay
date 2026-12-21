import { createFileRoute } from '@tanstack/react-router'
import { settingsQuery } from '@/app/portal-queries'
import { preparePortalRoute } from '@/app/portal-preload'

export const Route = createFileRoute('/console/seo')({
  loader: ({ context: { queryClient, hasMountedPortal }, cause }) => preparePortalRoute(queryClient, hasMountedPortal, cause, ({ query }) => [query(settingsQuery())]),
})
